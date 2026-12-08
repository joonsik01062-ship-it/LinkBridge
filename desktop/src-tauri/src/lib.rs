//! Tauri 명령. 실제 로직은 lb-net(실험)과 lb-core에 있다. 개인키는 UI로 보내지 않는다.
use lb_net::{
    appstore::{AppStore, IdentityState, OsSecrets},
    cert::Identity,
    link::{LinkEngine, LinkOptions, LinkState, LinkStatus},
    mdns::{build_txt, Advertiser, TxtParams},
    pair::{DeviceView, PairInfo, PairOptions, PairSession, PairStatus},
    peer::{self, PeerServer},
    store, tls,
};
use serde::{Deserialize, Serialize};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use tauri::menu::{Menu, MenuItem, PredefinedMenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{AppHandle, Manager, WindowEvent};
use tauri_plugin_autostart::{MacosLauncher, ManagerExt};

/// 기기 등록(페어링) 상태. 저장소는 앱 데이터 폴더(목록)와 OS 보안 저장소(키)를 쓴다.
struct PairApp {
    store: Result<Arc<AppStore>, String>,
    session: Mutex<Option<PairSession>>,
    link: LinkApp,
}

/// 앱 설정(앱 데이터 폴더의 settings.json). 비밀은 없다.
#[derive(Serialize, Deserialize, Clone)]
#[serde(default)]
struct Settings {
    /// 상시 연결(자동으로 폰을 찾고 연결). 기본 켜짐.
    link_enabled: bool,
    /// 로그인 때 자동 시작을 처음 한 번 켰는지(처음 실행 때만 기본값을 적용한다).
    autostart_initialized: bool,
}

impl Default for Settings {
    fn default() -> Self {
        Settings {
            link_enabled: true,
            autostart_initialized: false,
        }
    }
}

/// 상시 연결 엔진과 설정. 엔진은 앱이 켜져 있는 동안(창이 숨어 있어도) 계속 돈다.
struct LinkApp {
    engine: Mutex<Option<Arc<LinkEngine>>>,
    settings: Mutex<Settings>,
    settings_path: Option<PathBuf>,
    /// 엔진을 못 켰을 때의 쉬운 설명.
    error: Mutex<Option<String>>,
    /// 트레이 아이콘이 실제로 만들어졌는지. 없으면 창을 닫을 때 숨기지 않고 종료한다(앱이 안 보이게 남지 않도록).
    tray_ok: AtomicBool,
    quitting: AtomicBool,
}

impl LinkApp {
    fn new(settings_path: Option<PathBuf>) -> Self {
        let settings = settings_path
            .as_ref()
            .and_then(|p| std::fs::read(p).ok())
            .and_then(|b| serde_json::from_slice::<Settings>(&b).ok())
            .unwrap_or_default();
        LinkApp {
            engine: Mutex::new(None),
            settings: Mutex::new(settings),
            settings_path,
            error: Mutex::new(None),
            tray_ok: AtomicBool::new(false),
            quitting: AtomicBool::new(false),
        }
    }

    fn engine(&self) -> Option<Arc<LinkEngine>> {
        self.engine.lock().ok().and_then(|g| g.clone())
    }

    fn settings(&self) -> Settings {
        self.settings.lock().map(|g| g.clone()).unwrap_or_default()
    }

    fn update_settings(&self, f: impl FnOnce(&mut Settings)) {
        let Ok(mut g) = self.settings.lock() else {
            return;
        };
        f(&mut g);
        if let (Some(p), Ok(b)) = (&self.settings_path, serde_json::to_vec_pretty(&*g)) {
            let tmp = p.with_extension("json.tmp");
            if std::fs::write(&tmp, b).is_ok() {
                let _ = std::fs::rename(&tmp, p);
            }
        }
    }

    /// 켜져 있어야 하면 엔진을 켠다(이미 켜져 있으면 그대로).
    fn start(&self, store: &Result<Arc<AppStore>, String>) {
        if !self.settings().link_enabled {
            return;
        }
        let Ok(mut g) = self.engine.lock() else {
            return;
        };
        if g.is_some() {
            return;
        }
        let r = match store {
            Ok(s) => LinkEngine::start(s.clone(), LinkOptions::default()),
            Err(e) => Err(e.clone()),
        };
        match r {
            Ok(e) => {
                *g = Some(Arc::new(e));
                if let Ok(mut er) = self.error.lock() {
                    *er = None;
                }
            }
            Err(e) => {
                if let Ok(mut er) = self.error.lock() {
                    *er = Some(e);
                }
            }
        }
    }

    /// 엔진을 멈춘다(연결 중인 폰에는 BYE 사유를 알린다). 포트·광고·탐색이 모두 닫힌다.
    fn stop(&self, reason: &str) {
        let old = self.engine.lock().ok().and_then(|mut g| g.take());
        if let Some(e) = old {
            e.shutdown(reason);
        }
    }
}

impl PairApp {
    fn store(&self) -> Result<Arc<AppStore>, String> {
        self.store.clone()
    }
    /// 진행 중인 페어링 모드를 끈다(코드 폐기, 포트·광고 정리).
    fn cancel(&self) {
        let old = self.session.lock().ok().and_then(|mut g| g.take());
        if let Some(s) = old {
            s.cancel();
        }
        if let Some(e) = self.link.engine() {
            e.detach_pairing();
        }
    }
}

const ERR_INTERNAL: &str = "앱 안에서 문제가 생겼어요. 앱을 다시 켜 주세요.";

/// 페어링 모드를 켠다. 이미 켜져 있으면 새로 만들지 않는다(코드·시간 초기화 방지, 규격 4.3):
/// 끝난 모드만 새 코드로 다시 시작할 수 있다.
#[tauri::command]
async fn pair_start(app: tauri::State<'_, PairApp>) -> Result<PairInfo, String> {
    let store = app.store()?;
    {
        let mut g = app.session.lock().map_err(|_| ERR_INTERNAL.to_string())?;
        if let Some(s) = g.as_ref() {
            if !s.is_ended() {
                return Err(
                    "이미 등록이 진행 중이에요. 끝나거나 [그만하기]를 누른 뒤 다시 시작하세요"
                        .into(),
                );
            }
        }
        if let Some(old) = g.take() {
            old.cancel();
        }
    }
    // 상시 연결이 켜져 있으면 같은 포트를 쓴다(규격 3.1: 한 포트, ALPN으로 구분). 꺼져 있으면 등록용 포트를 따로 연다.
    let engine = app.link.engine();
    let eng2 = engine.clone();
    let (session, info) = tauri::async_runtime::spawn_blocking(move || match eng2 {
        Some(e) => {
            PairSession::start_attached(store, PairOptions::default(), e.port(), e.advertising())
        }
        None => PairSession::start(store, PairOptions::default()),
    })
    .await
    .map_err(|_| ERR_INTERNAL.to_string())??;
    if let Some(e) = &engine {
        e.attach_pairing(session.door());
    }
    *app.session.lock().map_err(|_| ERR_INTERNAL.to_string())? = Some(session);
    Ok(info)
}

#[tauri::command]
fn pair_status(app: tauri::State<PairApp>) -> Result<Option<PairStatus>, String> {
    Ok(app
        .session
        .lock()
        .map_err(|_| ERR_INTERNAL.to_string())?
        .as_ref()
        .map(|s| s.status()))
}

/// [같아요]/[달라요]. SAS 숫자가 나온 뒤에만 한 번 받는다.
#[tauri::command]
fn pair_decide(app: tauri::State<PairApp>, same: bool) -> Result<(), String> {
    app.session
        .lock()
        .map_err(|_| ERR_INTERNAL.to_string())?
        .as_ref()
        .ok_or_else(|| "등록이 진행 중이 아니에요".to_string())?
        .decide_sas(same)
}

#[tauri::command]
fn pair_cancel(app: tauri::State<PairApp>) -> Result<(), String> {
    app.cancel();
    Ok(())
}

#[tauri::command]
fn devices_list(app: tauri::State<PairApp>) -> Result<Vec<DeviceView>, String> {
    Ok(app
        .store()?
        .devices()?
        .iter()
        .map(DeviceView::from)
        .collect())
}

/// 이 노트북의 신원 상태: fresh(처음) / ready / broken(초기화해야 함).
#[tauri::command]
fn identity_status(app: tauri::State<PairApp>) -> Result<IdentityState, String> {
    app.store()?.identity_state()
}

/// 이 노트북의 신원과 등록된 기기를 모두 지운다(반쪽 상태 복구). 진행 중인 등록은 먼저 끈다.
#[tauri::command]
fn identity_reset(app: tauri::State<PairApp>) -> Result<(), String> {
    app.cancel();
    app.link.stop("shutdown");
    let r = app.store()?.reset_all();
    app.link.start(&app.store);
    r
}

/// 삭제 결과: `sent_now`면 폰에 해제를 바로 알렸고, 아니면 폰이 다시 연결될 때(최대 30일) 알려 준다.
#[derive(Serialize)]
struct RemoveResult {
    removed: bool,
    sent_now: bool,
}

/// 이 노트북의 목록에서 지우고 폰에 해제(UNPAIR)를 알린다. 폰이 꺼져 있으면 30일 동안 보류했다가 다시 연결될 때 알린다.
#[tauri::command]
fn device_remove(app: tauri::State<PairApp>, device_id: String) -> Result<RemoveResult, String> {
    if let Some(e) = app.link.engine() {
        let r = e.unpair(&device_id)?;
        return Ok(RemoveResult {
            removed: r.removed,
            sent_now: r.sent_now,
        });
    }
    // 상시 연결이 꺼져 있어도 지우는 것은 된다. 해제 알림은 보류로 남고 상시 연결을 켜면 전해진다.
    let held = app
        .store()?
        .remove_device_with_unpair(&device_id, now_ms())?
        .is_some();
    Ok(RemoveResult {
        removed: held,
        sent_now: false,
    })
}

fn now_ms() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

/// 화면에 보여 줄 상시 연결 전체 상태.
#[derive(Serialize)]
struct LinkInfo {
    /// 사용자가 켠 스위치.
    enabled: bool,
    /// 엔진이 실제로 돌고 있는지.
    running: bool,
    /// 켜지 못한 이유(쉬운 말).
    error: Option<String>,
    status: Option<LinkStatus>,
    /// 로그인 때 자동 시작(OS 설정을 직접 읽은 값).
    autostart: Option<bool>,
    /// 트레이 아이콘이 있는지(없으면 창을 닫으면 앱이 종료된다).
    tray: bool,
}

#[tauri::command]
fn link_status(app: tauri::State<PairApp>, handle: AppHandle) -> LinkInfo {
    LinkInfo {
        enabled: app.link.settings().link_enabled,
        running: app.link.engine().is_some(),
        error: app.link.error.lock().ok().and_then(|g| g.clone()),
        status: app.link.engine().map(|e| e.status()),
        autostart: handle.autolaunch().is_enabled().ok(),
        tray: app.link.tray_ok.load(Ordering::Relaxed),
    }
}

/// 상시 연결 스위치. 끄면 연결·탐색·광고를 모두 멈춘다(연결 중인 폰에는 종료 사유를 알린다).
#[tauri::command]
fn link_set_enabled(app: tauri::State<PairApp>, enabled: bool) -> Result<(), String> {
    app.link.update_settings(|s| s.link_enabled = enabled);
    if enabled {
        app.link.start(&app.store);
    } else {
        app.cancel();
        app.link.stop("bg_off");
    }
    Ok(())
}

#[tauri::command]
fn autostart_set(handle: AppHandle, enabled: bool) -> Result<bool, String> {
    let m = handle.autolaunch();
    let r = if enabled { m.enable() } else { m.disable() };
    r.map_err(|_| "로그인할 때 자동으로 켜는 설정을 바꾸지 못했어요.".to_string())?;
    m.is_enabled()
        .map_err(|_| "설정이 바뀌었는지 확인하지 못했어요.".to_string())
}

#[tauri::command]
fn link_dismiss_notice(app: tauri::State<PairApp>, id: u64) {
    if let Some(e) = app.link.engine() {
        e.dismiss_notice(id);
    }
}

/// 창을 다시 보여 준다(트레이 메뉴·두 번째 실행).
fn show_main(handle: &AppHandle) {
    if let Some(w) = handle.get_webview_window("main") {
        let _ = w.show();
        let _ = w.unminimize();
        let _ = w.set_focus();
    }
}

/// 트레이·툴팁에 보일 한 줄 상태.
fn tray_text(enabled: bool, status: Option<&LinkStatus>) -> String {
    if !enabled {
        return "상시 연결이 꺼져 있어요".into();
    }
    let Some(st) = status else {
        return "연결을 준비하지 못했어요".into();
    };
    if st.peers.is_empty() {
        return "등록된 폰이 없어요".into();
    }
    let n = st
        .peers
        .iter()
        .filter(|p| p.state == LinkState::Connected)
        .count();
    if n > 0 {
        format!("폰 {n}대 연결됨")
    } else {
        "폰을 찾는 중이에요".into()
    }
}

fn build_tray(app: &tauri::App) -> Result<MenuItem<tauri::Wry>, tauri::Error> {
    let open = MenuItem::with_id(app, "open", "LinkBridge 열기", true, None::<&str>)?;
    let status = MenuItem::with_id(
        app,
        "status",
        "연결 상태를 확인하는 중…",
        false,
        None::<&str>,
    )?;
    let quit = MenuItem::with_id(app, "quit", "끝내기", true, None::<&str>)?;
    let sep = PredefinedMenuItem::separator(app)?;
    let menu = Menu::with_items(app, &[&open, &status, &sep, &quit])?;
    let mut b = TrayIconBuilder::with_id("main")
        .tooltip("LinkBridge")
        .menu(&menu)
        .show_menu_on_left_click(false)
        .on_menu_event(|h, e| match e.id().as_ref() {
            "open" => show_main(h),
            "quit" => {
                if let Some(p) = h.try_state::<PairApp>() {
                    p.link.quitting.store(true, Ordering::SeqCst);
                }
                h.exit(0);
            }
            _ => {}
        })
        .on_tray_icon_event(|t, e| {
            if let TrayIconEvent::Click {
                button: MouseButton::Left,
                button_state: MouseButtonState::Up,
                ..
            } = e
            {
                show_main(t.app_handle());
            }
        });
    if let Some(icon) = app.default_window_icon() {
        b = b.icon(icon.clone());
    }
    b.build(app)?;
    Ok(status)
}

struct Exp {
    identity: Mutex<Option<Identity>>,
    adv: Mutex<Option<Advertiser>>,
    peer: Mutex<Option<PeerServer>>,
    /// 실험용 device_id: 앱 실행 시 한 번 만든 무작위 UUID v4. 메모리에만 두며 키와 무관하다.
    device_id: String,
    /// 광고·인증서에 쓰는 기기 이름. 기본값은 일반 이름(본명이 들어갈 수 있는 PC 이름은 쓰지 않는다).
    name: Mutex<String>,
}

impl Default for Exp {
    fn default() -> Self {
        Self {
            identity: Mutex::new(None),
            adv: Mutex::new(None),
            peer: Mutex::new(None),
            device_id: random_device_id(),
            name: Mutex::new(default_device_name()),
        }
    }
}

fn random_device_id() -> String {
    let mut b = [0u8; 16];
    getrandom::getrandom(&mut b).expect("OS 난수 사용 불가");
    b[6] = (b[6] & 0x0f) | 0x40;
    b[8] = (b[8] & 0x3f) | 0x80;
    lb_core::util::uuid_to_string(&b)
}

#[derive(Serialize)]
struct CertReport {
    fingerprint: String,
    keystore: String,
}

/// 일반 이름 + 무작위 2자리(예: LinkBridge-PC-47). 컴퓨터 이름(COMPUTERNAME 등)은 쓰지 않는다.
fn default_device_name() -> String {
    let mut b = [0u8; 1];
    getrandom::getrandom(&mut b).expect("OS 난수 사용 불가");
    format!("LinkBridge-PC-{:02}", b[0] % 100)
}

fn device_name(st: &Exp) -> String {
    st.name
        .lock()
        .map(|g| g.clone())
        .unwrap_or_else(|_| "LinkBridge-PC".into())
}

/// 사용자가 입력한 이름 정리: 제어 문자 제거, 앞뒤 공백 제거, 32바이트(UTF-8 경계) 이내. 비면 None.
fn clean_name(s: &str) -> Option<String> {
    let t: String = s.chars().filter(|c| !c.is_control()).collect();
    let t = lb_core::pairing::truncate_txt_name(t.trim()).to_string();
    (!t.is_empty()).then_some(t)
}

/// 이름 칸 입력을 적용한다(비우면 기본값). 실제로 쓰이는 이름을 돌려준다.
#[tauri::command]
fn exp_set_device_name(st: tauri::State<Exp>, name: String) -> Result<String, String> {
    let n = clean_name(&name).unwrap_or_else(default_device_name);
    *st.name.lock().map_err(|e| e.to_string())? = n.clone();
    Ok(n)
}

#[tauri::command]
fn exp_generate_cert(st: tauri::State<Exp>) -> Result<CertReport, String> {
    let name = device_name(&st);
    let id = Identity::generate(&name)?;
    // 저장만 성공으로 보지 않고 다시 읽어 같은 키(지문)인지 확인한다.
    let keystore = match store::try_store(&id) {
        Ok(()) => match store::try_load(&name) {
            Ok(back) if back.fingerprint_hex() == id.fingerprint_hex() => {
                "OS 보안 저장소에 저장하고 다시 읽어 지문 일치 확인 (맥 키체인/Windows 자격 증명 관리자, 실기기 첫 확인)".to_string()
            }
            Ok(_) => "보안 저장소에서 읽은 키의 지문이 다릅니다. 저장소를 믿을 수 없음".to_string(),
            Err(e) => format!("저장은 됐다고 하나 다시 읽기 실패: {e} (재시작하면 키가 사라질 수 있음)"),
        },
        Err(e) => format!("보안 저장소 저장 실패: {e} (키는 메모리에만 있고 앱을 닫으면 사라집니다)"),
    };
    let rep = CertReport {
        fingerprint: id.fingerprint_hex(),
        keystore,
    };
    *st.identity.lock().map_err(|e| e.to_string())? = Some(id);
    Ok(rep)
}

/// 같은 Wi-Fi에서 폰이 접속할 이 노트북의 주소(패킷은 보내지 않고 OS가 고르는 출발 주소만 본다).
fn local_ip() -> String {
    std::net::UdpSocket::bind("0.0.0.0:0")
        .and_then(|s| s.connect("192.0.2.1:9").map(|_| s))
        .and_then(|s| s.local_addr())
        .map(|a| a.ip().to_string())
        .unwrap_or_else(|_| "알 수 없음".into())
}

fn take_identity(st: &Exp) -> Result<Identity, String> {
    // (a)에서 만든 신원과 같은 키를 쓴다(지문이 mDNS 광고·서버·화면에서 모두 같게). 먼저 인증서를 만들어야 한다.
    let g = st.identity.lock().map_err(|e| e.to_string())?;
    g.as_ref()
        .ok_or("먼저 (a)에서 인증서를 생성하세요")?
        .duplicate(&device_name(st))
}

#[tauri::command]
fn exp_peer_serve_start(
    st: tauri::State<Exp>,
    port: String,
    allow_pin: String,
) -> Result<String, String> {
    let pin = peer::parse_pin_opt(&allow_pin)?;
    let port: u16 = if port.trim().is_empty() {
        0
    } else {
        port.trim().parse().map_err(|_| "포트는 숫자여야 합니다")?
    };
    let id = take_identity(&st)?;
    let fp = id.fingerprint_hex();
    // 같은 고정 포트로 다시 시작할 수 있게, 새로 bind하기 전에 이전 서버를 먼저 멈춘다(stop은 포트를 닫을 때까지 기다린다).
    if let Some(old) = st.peer.lock().map_err(|e| e.to_string())?.take() {
        old.stop();
    }
    let srv = PeerServer::start_opt(id, pin, port)?;
    let msg = format!(
        "접속 받기 시작: {}:{} (같은 Wi-Fi의 폰에서 접속). 이 서버 지문 앞 8자={}..., 허용 상대 지문={}",
        local_ip(),
        srv.port,
        &fp[..8],
        if pin.is_some() { "지정함" } else { "아무나(시험 전용)" }
    );
    *st.peer.lock().map_err(|e| e.to_string())? = Some(srv);
    Ok(msg)
}

/// 접속 받기가 켜져 있으면 "IP:포트"(폰에 입력할 내 주소), 아니면 None.
#[tauri::command]
fn exp_my_address(st: tauri::State<Exp>) -> Result<Option<String>, String> {
    Ok(st
        .peer
        .lock()
        .map_err(|e| e.to_string())?
        .as_ref()
        .map(|s| format!("{}:{}", local_ip(), s.port)))
}

#[tauri::command]
fn exp_peer_serve_stop(st: tauri::State<Exp>) -> Result<String, String> {
    if let Some(s) = st.peer.lock().map_err(|e| e.to_string())?.take() {
        s.stop();
    }
    Ok("접속 받기 중지".into())
}

#[tauri::command]
fn exp_peer_serve_log(st: tauri::State<Exp>) -> Result<Vec<String>, String> {
    Ok(st
        .peer
        .lock()
        .map_err(|e| e.to_string())?
        .as_ref()
        .map(|s| s.log())
        .unwrap_or_default())
}

#[tauri::command]
async fn exp_peer_connect(
    st: tauri::State<'_, Exp>,
    host: String,
    port: String,
    pin: String,
) -> Result<String, String> {
    let pin = peer::parse_pin_opt(&pin)?;
    let port: u16 = port.trim().parse().map_err(|_| "포트는 숫자여야 합니다")?;
    let addr: std::net::SocketAddr = format!("{}:{}", host.trim(), port)
        .parse()
        .map_err(|_| "주소 형식이 올바르지 않습니다(예: 192.168.0.12)")?;
    let id = take_identity(&st)?;
    tauri::async_runtime::spawn_blocking(move || peer::connect_opt(&id, addr, pin))
        .await
        .map_err(|e| e.to_string())?
}

#[tauri::command]
fn exp_mtls_demo() -> Vec<String> {
    tls::local_demo()
}

#[tauri::command]
fn exp_mdns_start(st: tauri::State<Exp>) -> Result<String, String> {
    let name = device_name(&st);
    let g = st.identity.lock().map_err(|e| e.to_string())?;
    let id = g.as_ref().ok_or("먼저 인증서를 생성하세요")?;
    let platform = if cfg!(target_os = "macos") {
        "macos"
    } else {
        "windows"
    };
    // 아직 구현되지 않은 기능 비트는 켜지 않는다(features 비움, relay 꺼짐). 실험 앱은 페어링 전이라 m=pairing.
    let params = TxtParams {
        device_id: &st.device_id,
        fp_hex: &id.fingerprint_hex(),
        name: &name,
        platform,
        pairing: true,
        features: &[],
        relay_enabled: false,
    };
    let txt = build_txt(&params)?;
    // 이전 광고는 새 광고를 등록하기 전에 먼저 정리한다(Drop이 unregister·shutdown).
    let old = st.adv.lock().map_err(|e| e.to_string())?.take();
    drop(old);
    let adv = Advertiser::start_with(&params, 47810)?;
    *st.adv.lock().map_err(|e| e.to_string())? = Some(adv);
    let t = |k: &str| txt.get(k).map(String::as_str).unwrap_or("-");
    Ok(format!(
        "광고 시작 (_linkbridge._tcp, 포트 47810 표시용: 이 실험은 해당 포트에서 접속을 받지 않습니다). 실기기 미검증\nTXT id(device_id 앞 8자)={} m={} f={} p={}",
        t("id"),
        t("m"),
        t("f"),
        t("p")
    ))
}

#[tauri::command]
fn exp_mdns_stop(st: tauri::State<Exp>) -> Result<String, String> {
    if let Some(a) = st.adv.lock().map_err(|e| e.to_string())?.take() {
        a.stop();
    }
    Ok("광고 중지".into())
}

#[tauri::command]
async fn exp_mdns_browse() -> Result<Vec<String>, String> {
    tauri::async_runtime::spawn_blocking(|| lb_net::mdns::browse(4))
        .await
        .map_err(|e| e.to_string())?
}

/// 로그인 때 자동 시작으로 켜졌는지(창을 숨긴 채 시작한다).
fn started_hidden() -> bool {
    std::env::args().any(|a| a == "--hidden")
}

pub fn run() {
    let app = tauri::Builder::default()
        // 같은 앱을 두 번 켜면 새로 뜨지 않고 기존 창을 보여 준다(포트·광고가 겹치지 않게 가장 먼저 등록).
        .plugin(tauri_plugin_single_instance::init(|app, _args, _cwd| {
            show_main(app);
        }))
        .plugin(tauri_plugin_autostart::init(
            MacosLauncher::LaunchAgent,
            Some(vec!["--hidden"]),
        ))
        .manage(Exp::default())
        .on_window_event(|window, event| {
            if window.label() != "main" {
                return;
            }
            if let WindowEvent::CloseRequested { api, .. } = event {
                let handle = window.app_handle();
                let Some(p) = handle.try_state::<PairApp>() else {
                    return;
                };
                // 창을 닫아도 앱은 트레이에 남아 연결을 유지한다. 열려 있던 등록 모드는 끝낸다(코드 폐기, 규격 4.3).
                // 트레이가 없으면(만들지 못함) 숨기면 다시 열 방법이 없으므로 그냥 종료한다.
                p.cancel();
                if p.link.tray_ok.load(Ordering::Relaxed) && !p.link.quitting.load(Ordering::SeqCst)
                {
                    api.prevent_close();
                    let _ = window.hide();
                }
            }
        })
        .setup(|app| {
            let data_dir = app.path().app_data_dir().ok();
            let store = data_dir
                .clone()
                .ok_or_else(|| "앱 데이터 폴더를 찾지 못했어요.".to_string())
                .and_then(|d| AppStore::open(d, Arc::new(OsSecrets)))
                .map(Arc::new);
            let link = LinkApp::new(data_dir.map(|d| d.join("settings.json")));
            // 처음 실행이면 로그인 때 자동 시작을 켠다(설정에서 끌 수 있고, 한 번 정한 뒤에는 바꾸지 않는다).
            if !link.settings().autostart_initialized {
                let _ = app.autolaunch().enable();
                link.update_settings(|s| s.autostart_initialized = true);
            }
            link.start(&store);
            app.manage(PairApp {
                store,
                session: Mutex::new(None),
                link,
            });
            let handle = app.handle().clone();
            match build_tray(app) {
                Ok(status_item) => {
                    if let Some(p) = handle.try_state::<PairApp>() {
                        p.link.tray_ok.store(true, Ordering::Relaxed);
                    }
                    // 트레이의 연결 상태 줄을 2초마다 갱신한다(앱이 끝나면 멈춘다).
                    std::thread::Builder::new()
                        .name("lb-tray".into())
                        .spawn(move || {
                            let mut last = String::new();
                            loop {
                                std::thread::sleep(std::time::Duration::from_secs(2));
                                let Some(p) = handle.try_state::<PairApp>() else {
                                    continue;
                                };
                                if p.link.quitting.load(Ordering::SeqCst) {
                                    return;
                                }
                                let st = p.link.engine().map(|e| e.status());
                                let text = tray_text(p.link.settings().link_enabled, st.as_ref());
                                if text != last {
                                    let _ = status_item.set_text(&text);
                                    if let Some(t) = handle.tray_by_id("main") {
                                        let _ = t.set_tooltip(Some(format!("LinkBridge: {text}")));
                                    }
                                    last = text;
                                }
                            }
                        })
                        .ok();
                }
                Err(_) => {
                    // 트레이를 못 만들면(예: 리눅스에 인디케이터 라이브러리가 없음) 창을 숨기지 않는다.
                }
            }
            let tray_ok = app
                .try_state::<PairApp>()
                .is_some_and(|p| p.link.tray_ok.load(Ordering::Relaxed));
            // 자동 시작(--hidden)이면 트레이에서만 보이게 시작한다. 트레이가 없으면 창을 보여 준다.
            if !(started_hidden() && tray_ok) {
                show_main(app.handle());
            }
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            pair_start,
            pair_status,
            pair_decide,
            pair_cancel,
            identity_status,
            identity_reset,
            devices_list,
            device_remove,
            link_status,
            link_set_enabled,
            link_dismiss_notice,
            autostart_set,
            exp_generate_cert,
            exp_mtls_demo,
            exp_peer_serve_start,
            exp_peer_serve_stop,
            exp_peer_serve_log,
            exp_my_address,
            exp_set_device_name,
            exp_peer_connect,
            exp_mdns_start,
            exp_mdns_stop,
            exp_mdns_browse
        ])
        .build(tauri::generate_context!())
        .expect("앱 실행 오류");
    app.run(|handle, event| match event {
        tauri::RunEvent::ExitRequested { api, code, .. } => {
            if let Some(p) = handle.try_state::<PairApp>() {
                // 창이 모두 닫혀 생기는 종료 요청(code 없음)은 막고 트레이에 남는다. 끝내기는 code가 있다.
                if code.is_none()
                    && p.link.tray_ok.load(Ordering::Relaxed)
                    && !p.link.quitting.load(Ordering::SeqCst)
                {
                    api.prevent_exit();
                    return;
                }
                p.link.quitting.store(true, Ordering::SeqCst);
                p.cancel();
                p.link.stop("shutdown");
            }
        }
        tauri::RunEvent::Exit => {
            if let Some(p) = handle.try_state::<PairApp>() {
                p.cancel();
                p.link.stop("shutdown");
            }
        }
        _ => {}
    });
}
