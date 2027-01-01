//! Tauri 명령. 실제 로직은 lb-net(실험)과 lb-core에 있다. 개인키는 UI로 보내지 않는다.
use lb_net::{
    appstore::{AppStore, IdentityState, OsSecrets},
    link::{FrameHandler, LinkEngine, LinkOptions, LinkState, LinkStatus},
    page_handoff::{
        ack_message, AckSink, Decision, HandoffState, PageHandoffService, SystemNow, SystemOpener,
    },
    pair::{DeviceView, PairInfo, PairOptions, PairSession, PairStatus},
    relay::{DirectProbe, RelayEngine, RelayOptions, RelayStatus},
};
use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use tauri::menu::{Menu, MenuItem, PredefinedMenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{AppHandle, Manager, WindowEvent};
use tauri_plugin_autostart::{MacosLauncher, ManagerExt};

mod audio;
mod batchc;
mod capsule;
mod cmd;
#[cfg(feature = "dev-tools")]
mod devtools;
mod edge;
mod finround;
mod layout;
mod notify;
mod quick;
mod screen;
mod standby;
mod tools_b;
mod uni;
mod vault;
mod viewer;
mod voice;
mod web;

/// 기기 등록(페어링) 상태. 저장소는 앱 데이터 폴더(목록)와 OS 보안 저장소(키)를 쓴다.
struct PairApp {
    store: Result<Arc<AppStore>, String>,
    session: Mutex<Option<PairSession>>,
    link: LinkApp,
    /// 인터넷(Firebase) 중계 클라이언트. 설정 전에는 아무것도 하지 않는다.
    relay: Mutex<Option<Arc<RelayEngine>>>,
    /// 중계 엔진을 시작하지 못한 이유(화면에 보이고 [다시 시도]로 다시 켠다).
    relay_start_error: Mutex<Option<String>>,
    /// 웹 페이지 넘기기(폰 -> 노트북). 직접·중계 양쪽 엔진이 같은 서비스를 쓴다.
    handoff: Arc<PageHandoffService>,
    /// 노트북 -> 폰 가장자리 밀기(Windows만 동작).
    edge: Arc<edge::EdgeState>,
    /// 폰이 노트북 화면을 보며 조작하는 세션(노트북이 source).
    screen: Arc<lb_net::screen_source::ScreenSourceService>,
    viewer: viewer::Viewer,
    notify: Arc<lb_net::notify_mirror::NotifyService>,
    /// 폰이 브라우저 확장을 통해 웹 페이지를 조작(기본 꺼짐).
    web: Arc<lb_net::web_control::WebControlService>,
    /// 웹 조작의 두 번째 길: 앱이 따로 띄우는 전용 브라우저 창(CDP). 기본 꺼짐.
    web_cdp: Arc<lb_net::cdp::CdpBackend>,
    /// 풀어 둔 확장 폴더 경로.
    web_ext_dir: std::path::PathBuf,
    /// 폰이 보낸 글·서명 그림 받기(기본 꺼짐).
    quick: Arc<lb_net::quick::QuickService>,
    capsule: Arc<lb_net::capsule::CapsuleService>,
    /// 노트북 소리를 폰으로 보내기(기본 꺼짐, Windows만).
    audio: Arc<lb_net::audio_cast::AudioCastService>,
    /// 과제 안전 금고(기본 꺼짐).
    vault: Arc<lb_net::vault::VaultService>,
    /// 배치 C 서비스(내 자료 찾기·화면 조준·임시 웹 공유).
    batchc: batchc::BatchC,
    /// 노트북 지킴이·상태 기능(제작팀 B). 허용 스위치는 모두 기본 꺼짐.
    tools_b: Arc<lb_net::tools_b::ToolsService>,
    cmd: Arc<lb_net::cmd::CmdService>,
    /// 노트북 키보드·마우스로 폰 조작(통합 입력, 기본 꺼짐).
    uni: Arc<lb_net::uni::UniService>,
    /// 말로 조작(기본 꺼짐, Windows만).
    voice: Arc<lb_net::voice::VoiceService>,
    /// 필요할 때만 켜기: 대기 모드(기본 꺼짐).
    standby: Arc<lb_net::standby::StandbyService>,
    toasts: Arc<notify::Toasts>,
    /// 직접 연결 처리기(페이지 넘기기 + 화면 공유).
    direct_handler: Arc<dyn FrameHandler>,
}

/// PAGE_HANDOFF_ACK를 폰에 돌려준다: 직접 연결돼 있으면 직접, 아니면 인터넷 중계로.
struct HandoffAck(AppHandle);

impl AckSink for HandoffAck {
    fn send_ack(&self, device_id: &str, handoff_id: &str, shown: bool, state: &str) {
        let Some(p) = self.0.try_state::<PairApp>() else {
            return;
        };
        let msg = ack_message(handoff_id, shown, state);
        if let Some(e) = p.link.engine().filter(|e| e.is_connected(device_id)) {
            if e.send(
                device_id,
                lb_core::frame::MsgType::PageHandoffAck,
                msg.clone(),
            )
            .is_ok()
            {
                return;
            }
        }
        if let Some(r) = p.relay() {
            let _ = r.send_frame(device_id, lb_core::frame::MsgType::PageHandoffAck, &msg);
        }
    }
}

/// 직접(같은 Wi-Fi) 연결 상태를 중계 엔진에 알려 준다.
struct LinkProbe(AppHandle);

impl DirectProbe for LinkProbe {
    fn active(&self) -> bool {
        self.0
            .try_state::<PairApp>()
            .is_some_and(|p| p.link.engine().is_some())
    }
    fn direct_connected(&self, device_id: &str) -> bool {
        self.0
            .try_state::<PairApp>()
            .and_then(|p| p.link.engine())
            .is_some_and(|e| e.is_connected(device_id))
    }
    fn net_epoch(&self) -> u64 {
        self.0
            .try_state::<PairApp>()
            .and_then(|p| p.link.engine())
            .map_or(0, |e| e.net_epoch())
    }
}

/// 중계가 쓰는 단조 시계(ms).
struct MonoClock(std::time::Instant);

impl lb_core::clock::Clock for MonoClock {
    fn now_ms(&self) -> u64 {
        self.0.elapsed().as_millis() as u64 + 1_000_000
    }
}

/// 중계 엔진을 켠다(보안 저장소를 읽으므로 별도 스레드에서). 설정이 없어도 켜 두고, 아무것도 보내지 않는다.
fn spawn_relay_start(handle: &AppHandle) {
    let h = handle.clone();
    let _ = std::thread::Builder::new()
        .name("lb-relay-start".into())
        .spawn(move || {
            let Some(p) = h.try_state::<PairApp>() else {
                return;
            };
            let set_err = |m: String| {
                if let Ok(mut g) = p.relay_start_error.lock() {
                    *g = Some(m);
                }
            };
            let store = match p.store.clone() {
                Ok(s) => s,
                Err(e) => return set_err(e),
            };
            let Ok(dir) = h.path().app_data_dir() else {
                return set_err("앱 데이터 폴더를 찾지 못했어요.".into());
            };
            let r = RelayEngine::start(
                dir,
                store,
                Arc::new(OsSecrets),
                Arc::new(LinkProbe(h.clone())),
                Arc::new(MonoClock(std::time::Instant::now())),
                Arc::new(lb_core::clock::SystemClock),
                RelayOptions::default(),
            );
            let e = match r {
                Ok(e) => e,
                Err(m) => return set_err(m),
            };
            if let Ok(mut g) = p.relay_start_error.lock() {
                *g = None;
            }
            let handler: Arc<dyn FrameHandler> = Arc::new(screen::Multi(vec![
                p.handoff.clone(),
                p.notify.clone(),
                Arc::new(finround::LazySummon(h.clone())),
            ]));
            e.set_handler(Some(handler));
            if p.link.quitting.load(Ordering::SeqCst) {
                e.shutdown();
            } else if let Ok(mut g) = p.relay.lock() {
                *g = Some(Arc::new(e));
            }
        });
}

impl PairApp {
    fn relay(&self) -> Option<Arc<RelayEngine>> {
        self.relay.lock().ok().and_then(|g| g.clone())
    }
}

fn relay_of(app: &tauri::State<PairApp>) -> Result<Arc<RelayEngine>, String> {
    app.relay().ok_or_else(|| {
        "인터넷 연결 기능을 아직 준비하는 중이에요. 잠시 뒤에 다시 해 주세요.".to_string()
    })
}

/// 화면용 중계 상태. 비밀은 들어 있지 않다.
#[tauri::command]
fn relay_status(app: tauri::State<PairApp>) -> RelayStatus {
    match app.relay() {
        Some(e) => e.status(),
        None => {
            let mut s = RelayStatus::empty();
            s.start_error = app.relay_start_error.lock().ok().and_then(|g| g.clone());
            s
        }
    }
}

/// [다시 시도]: 엔진이 없으면 다시 켜고, 있으면 보안 저장소·기기 정보 읽기를 다시 한다.
#[tauri::command]
fn relay_retry(app: tauri::State<PairApp>, handle: AppHandle) {
    match app.relay() {
        Some(e) => e.retry(),
        None => spawn_relay_start(&handle),
    }
}

/// [로그인 확인]: 저장하지 않고 로그인만 시험한다. 비밀번호를 비우면 저장된 것으로 확인한다.
#[tauri::command]
async fn relay_login_check(
    app: tauri::State<'_, PairApp>,
    email: String,
    password: Option<String>,
    api_key: String,
) -> Result<(), String> {
    let e = relay_of(&app)?;
    tauri::async_runtime::spawn_blocking(move || {
        e.login_check(
            &email,
            password.as_deref().filter(|p| !p.is_empty()),
            &api_key,
        )
    })
    .await
    .map_err(|_| "확인하지 못했어요".to_string())?
}

/// 로그인을 확인한 뒤 저장한다(비밀번호는 OS 보안 저장소, 나머지는 설정 파일).
#[tauri::command]
async fn relay_save_login(
    app: tauri::State<'_, PairApp>,
    email: String,
    password: Option<String>,
    api_key: String,
) -> Result<(), String> {
    let e = relay_of(&app)?;
    tauri::async_runtime::spawn_blocking(move || {
        e.save_login(
            &email,
            password.as_deref().filter(|p| !p.is_empty()),
            &api_key,
        )
    })
    .await
    .map_err(|_| "저장하지 못했어요".to_string())?
}

#[tauri::command]
fn relay_set_enabled(app: tauri::State<PairApp>, enabled: bool) -> Result<(), String> {
    relay_of(&app)?.set_enabled(enabled)
}

#[tauri::command]
fn relay_forget_password(app: tauri::State<PairApp>) -> Result<(), String> {
    relay_of(&app)?.forget_password()
}

/// 앱 설정(앱 데이터 폴더의 settings.json). 비밀은 없다.
#[derive(Serialize, Deserialize, Clone)]
#[serde(default)]
struct Settings {
    /// 상시 연결(자동으로 폰을 찾고 연결). 기본 켜짐.
    link_enabled: bool,
    /// 로그인 때 자동 시작을 처음 한 번 켰는지(처음 실행 때만 기본값을 적용한다). 켜는 데 실패했거나
    /// (맥) 응용 프로그램 폴더 밖에서 실행 중이면 올리지 않는다: 나중에 다시 시도한다.
    autostart_initialized: bool,
    /// 창을 닫으면(X, 맥 빨간 버튼) 앱도 완전히 종료하는지. 기본 꺼짐: 창만 숨고 앱은 트레이/메뉴 막대에서
    /// 계속 켜져 있어 폰 조종이 이어진다(켜면 닫을 때 연결도 끊긴다). 최소화는 어느 쪽이든 창만 내린다.
    quit_on_close: bool,
    /// 기본값을 '닫아도 계속 켜 둠'으로 바꾼 일을 옛 설정 파일에 한 번 적용했는지(`LinkApp::new`가 처리).
    close_default_migrated: bool,
    /// 창을 처음 트레이로 숨길 때 "계속 켜져 있어요" 알림을 이미 띄웠는지.
    hide_hint_shown: bool,
    /// 브라우저 창을 화면 끝으로 밀어 폰으로 넘기기. 기본 켜짐.
    edge_enabled: bool,
    /// 폰이 열었다고 알리면 노트북의 원래 탭을 닫기(확장 연결 시). 기본 켜짐.
    edge_close_src: bool,
    /// 폰이 노트북 화면을 보고 조작하도록 허용(등록된 내 기기만). 기본 켜짐.
    screen_enabled: bool,
    /// 폰 마우스를 화면 보내는 모니터 밖으로 못 나가게 하기. 기본 켜짐(끄면 가상 데스크톱 전체). 옛 설정 파일에는 없어 기본값을 쓴다.
    screen_confine: bool,
    /// 폰 알림을 노트북에 띄우기. 기본 켜짐.
    notify_enabled: bool,
    /// 폰이 브라우저 확장을 통해 웹 페이지를 조작하도록 허용. 기본 꺼짐.
    web_enabled: bool,
    /// (옛 설정 이름 호환용, 지금은 쓰지 않는다: 전용 창은 `web_enabled`를 따른다.)
    web_cdp_enabled: bool,
    /// 확장과 앱이 맞춰 보는 설치 토큰(처음 실행 때 만든다).
    web_token: String,
    /// 폰이 보낸 글·서명 그림을 받기(클립보드·커서 입력·파일 저장). 기본 꺼짐.
    quick_enabled: bool,
    quick_paste_enabled: bool,
    /// 노트북 소리를 폰으로 보내도록 허용. 기본 꺼짐.
    audio_enabled: bool,
    /// 안전 금고: 켜짐 여부(기본 꺼짐)와 지킬 폴더(사용자가 입력해 검사를 통과한 경로).
    vault_enabled: bool,
    vault_root: String,
    /// 배치 C: 내 자료 찾기·질문(색인 폴더·제외 폴더), 화면 조준, 임시 웹 공유(우편함·모둠판). 스위치는 모두 기본 꺼짐.
    find_enabled: bool,
    find_roots: Vec<String>,
    find_excludes: Vec<String>,
    snap_enabled: bool,
    share_enabled: bool,
    /// 제작팀 B 도구 허용 스위치(지킴이·끝나면 알림·진단·배터리·집중·지문 열쇠). 기본 모두 꺼짐.
    tools_b: lb_net::tools_b::Allow,
    /// 글과 명령 실행(규격 2.21): 켜짐(기본 꺼짐)·방식·승인 방법·등록 명령.
    cmd: lb_net::cmd::CmdConfig,
    /// 작업 바통·타임캡슐·동작 녹화(창 제목·사이트 주소를 읽음): 기본 꺼짐, 제외 앱 목록.
    capsule: lb_net::capsule::CapsuleSettings,
    /// 노트북 키보드·마우스로 폰을 조작하도록 허용(통합 입력). 기본 꺼짐.
    uni_enabled: bool,
    /// 폰이 노트북의 어느 쪽에 놓여 있는지(`left`·`right`·`top`·`bottom`).
    uni_side: String,
    /// 대기 모드(배터리 아끼기): 먼저 폰을 찾거나 걸지 않고 폰이 부르면 받는다. 기본 꺼짐.
    standby_enabled: bool,
    /// 폰에서 말로 조작하도록 허용. 기본 꺼짐.
    voice_enabled: bool,
    /// 노트북에서 복사한 글을 폰 클립보드로 보내기. 기본 꺼짐.
    clip_push_enabled: bool,
    /// 탐색기 오른쪽 메뉴 "폰으로 보내기". 기본 꺼짐.
    send_menu_enabled: bool,
}

impl Default for Settings {
    fn default() -> Self {
        Settings {
            link_enabled: true,
            autostart_initialized: false,
            quit_on_close: false,
            close_default_migrated: false,
            hide_hint_shown: false,
            edge_enabled: true,
            edge_close_src: true,
            screen_enabled: false,
            screen_confine: true,
            notify_enabled: true,
            web_enabled: false,
            web_cdp_enabled: false,
            web_token: String::new(),
            quick_enabled: false,
            quick_paste_enabled: false,
            audio_enabled: false,
            vault_enabled: false,
            vault_root: String::new(),
            find_enabled: false,
            find_roots: Vec::new(),
            find_excludes: Vec::new(),
            snap_enabled: false,
            share_enabled: false,
            tools_b: lb_net::tools_b::Allow::default(),
            cmd: lb_net::cmd::CmdConfig::default(),
            capsule: lb_net::capsule::CapsuleSettings::default(),
            uni_enabled: false,
            uni_side: "right".to_string(),
            standby_enabled: false,
            voice_enabled: false,
            clip_push_enabled: false,
            send_menu_enabled: false,
        }
    }
}

/// '복사한 글 폰으로' 스위치. Windows에서만 쓸 수 있다.
#[derive(serde::Serialize)]
struct ClipPushView {
    enabled: bool,
    supported: bool,
    /// 마지막 복사본이 어떻게 됐는지(내용 없음).
    note: Option<&'static str>,
}

#[tauri::command]
fn clip_push_state(app: tauri::State<PairApp>) -> ClipPushView {
    ClipPushView {
        enabled: app.link.settings().clip_push_enabled,
        supported: cfg!(windows),
        note: lb_net::clip_push::last_note().map(lb_net::clip_push::Note::text),
    }
}

#[tauri::command]
fn clip_push_set_enabled(app: tauri::State<PairApp>, enabled: bool) {
    app.link.update_settings(|s| s.clip_push_enabled = enabled);
}

/// 탐색기 "폰으로 보내기" 스위치. Windows에서만 쓸 수 있다.
#[tauri::command]
fn send_menu_state(app: tauri::State<PairApp>) -> ClipPushView {
    ClipPushView {
        enabled: app.link.settings().send_menu_enabled,
        supported: cfg!(windows),
        note: None,
    }
}

#[tauri::command]
fn send_menu_set_enabled(app: tauri::State<PairApp>, enabled: bool) -> Result<(), String> {
    lb_os::send_menu::set(enabled)?;
    app.link.update_settings(|s| s.send_menu_enabled = enabled);
    Ok(())
}

/// 폰의 최근 사진·영상에 대한 부탁(`list`·`thumb`·`send`). 답을 기다리므로 화면 스레드 밖에서 한다.
#[tauri::command]
async fn media_ask(
    handle: tauri::AppHandle,
    op: String,
    page: u32,
    ids: Vec<String>,
) -> Result<serde_json::Value, String> {
    tauri::async_runtime::spawn_blocking(move || {
        let app = handle.try_state::<PairApp>().ok_or("준비 중이에요.")?;
        if op == "send" && !app.link.settings().quick_enabled {
            return Err(
                "노트북의 '빠른 전달 받기' 스위치를 먼저 켜 주세요. 파일이 그 길로 들어와요."
                    .to_string(),
            );
        }
        let body = lb_net::media_browse::request(&op, page, &ids).ok_or("잘못된 부탁이에요.")?;
        let engine = app.link.engine().ok_or("연결이 아직 준비되지 않았어요.")?;
        let hub = handle
            .try_state::<Arc<lb_net::media_browse::MediaHub>>()
            .ok_or("준비 중이에요.")?;
        let v = hub.ask(&engine, body)?;
        lb_net::media_browse::check(&v)?;
        Ok(v)
    })
    .await
    .map_err(|_| "처리하지 못했어요.".to_string())?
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
    /// 엔진을 켜는 중(맥 키체인 팝업 등을 기다릴 수 있다). 메인 스레드를 막지 않으려고 별도 스레드에서 켠다.
    starting: AtomicBool,
    /// 마지막으로 "창 숨김" 때문에 닫기를 막은 시각(ms). 이 직후의 종료 요청만 막는다.
    last_hide_ms: AtomicU64,
}

impl LinkApp {
    fn new(settings_path: Option<PathBuf>) -> Self {
        let mut settings = settings_path
            .as_ref()
            .and_then(|p| std::fs::read(p).ok())
            .and_then(|b| serde_json::from_slice::<Settings>(&b).ok())
            .unwrap_or_default();
        // 옛 기본값('닫으면 종료')이 저장돼 있어도 한 번만 새 기본값('계속 켜 둠')으로 옮긴다. 그 뒤의 선택은 존중한다.
        let migrate = !settings.close_default_migrated;
        if migrate {
            settings.quit_on_close = false;
            settings.close_default_migrated = true;
        }
        let app = LinkApp {
            engine: Mutex::new(None),
            settings: Mutex::new(settings),
            settings_path,
            error: Mutex::new(None),
            tray_ok: AtomicBool::new(false),
            quitting: AtomicBool::new(false),
            starting: AtomicBool::new(false),
            last_hide_ms: AtomicU64::new(0),
        };
        if migrate && app.settings_path.as_ref().is_some_and(|p| p.exists()) {
            app.update_settings(|_| {});
        }
        app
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

    /// 켜져 있어야 하면 엔진을 켠다(이미 켜져 있거나 켜는 중이면 그대로). 보안 저장소(맥 키체인)를 읽느라
    /// 오래 걸릴 수 있으므로 **잠금을 쥔 채로 기다리지 않는다**(화면 명령이 같이 멈추지 않게).
    /// 메인 스레드가 아니라 별도 스레드에서 부른다.
    fn start(&self, store: &Result<Arc<AppStore>, String>, handler: Arc<dyn FrameHandler>) {
        if !self.settings().link_enabled {
            return;
        }
        if self.engine().is_some() {
            return;
        }
        if self
            .starting
            .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
            .is_err()
        {
            return;
        }
        let r = match store {
            Ok(s) => LinkEngine::start(s.clone(), LinkOptions::default()),
            Err(e) => Err(e.clone()),
        };
        match r {
            Ok(e) => {
                // 기다리는 사이 끄기를 눌렀다면 바로 멈춘다.
                if self.settings().link_enabled && !self.quitting.load(Ordering::SeqCst) {
                    e.set_handler(Some(handler));
                    e.set_standby(self.settings().standby_enabled);
                    if let Ok(mut g) = self.engine.lock() {
                        *g = Some(Arc::new(e));
                    }
                    if let Ok(mut er) = self.error.lock() {
                        *er = None;
                    }
                } else {
                    e.shutdown("bg_off");
                }
            }
            Err(e) => {
                if let Ok(mut er) = self.error.lock() {
                    *er = Some(e);
                }
            }
        }
        self.starting.store(false, Ordering::SeqCst);
    }

    /// 엔진을 멈춘다(연결 중인 폰에는 BYE 사유를 알린다). 포트·광고·탐색이 모두 닫힌다.
    fn stop(&self, reason: &str) {
        let old = self.engine.lock().ok().and_then(|mut g| g.take());
        if let Some(e) = old {
            e.shutdown(reason);
        }
    }
}

/// 엔진 켜기를 별도 스레드에서 시작한다(메인 스레드가 키체인 팝업을 기다리며 멈추지 않게).
fn spawn_engine_start(handle: &AppHandle) {
    let h = handle.clone();
    let _ = std::thread::Builder::new()
        .name("lb-engine-start".into())
        .spawn(move || {
            if let Some(p) = h.try_state::<PairApp>() {
                p.link.start(&p.store, p.direct_handler.clone());
            }
        });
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
/// 보안 저장소(맥 키체인)를 읽을 수 있어 암호 팝업을 기다릴 수 있다: 화면 스레드를 막지 않게 별도 스레드에서 한다.
#[tauri::command]
async fn identity_status(app: tauri::State<'_, PairApp>) -> Result<IdentityState, String> {
    let store = app.store()?;
    tauri::async_runtime::spawn_blocking(move || store.identity_state())
        .await
        .map_err(|_| ERR_INTERNAL.to_string())?
}

/// 이 노트북의 신원과 등록된 기기를 모두 지운다(반쪽 상태 복구). 진행 중인 등록은 먼저 끈다.
/// 주의: 폰에 해제(UNPAIR)를 보낼 수 없다(키를 지우므로). 폰에서는 이 노트북이 계속 등록된 것으로 남으니
/// 폰에서도 이 노트북을 지워야 한다(화면에도 같은 안내가 있다).
#[tauri::command]
async fn identity_reset(app: tauri::State<'_, PairApp>, handle: AppHandle) -> Result<(), String> {
    app.cancel();
    app.link.stop("shutdown");
    let store = app.store()?;
    let r = tauri::async_runtime::spawn_blocking(move || store.reset_all())
        .await
        .map_err(|_| ERR_INTERNAL.to_string())?;
    spawn_engine_start(&handle);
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
async fn device_remove(
    app: tauri::State<'_, PairApp>,
    device_id: String,
) -> Result<RemoveResult, String> {
    let engine = app.link.engine();
    let store = app.store()?;
    let relay = app.relay();
    // 보안 저장소 삭제가 느릴 수 있어 별도 스레드에서 한다.
    tauri::async_runtime::spawn_blocking(move || {
        if let Some(r) = &relay {
            // 지운 기기의 중계 상태(마지막 처리 번호·세션)를 정리한다.
            r.forget_device(&device_id);
        }
        if let Some(e) = engine {
            let r = e.unpair(&device_id)?;
            return Ok(RemoveResult {
                removed: r.removed,
                sent_now: r.sent_now,
            });
        }
        // 상시 연결이 꺼져 있어도 지우는 것은 된다. 해제 알림은 보류로 남고 상시 연결을 켜면 전해진다.
        let held = store
            .remove_device_with_unpair(&device_id, now_ms())?
            .is_some();
        Ok(RemoveResult {
            removed: held,
            sent_now: false,
        })
    })
    .await
    .map_err(|_| ERR_INTERNAL.to_string())?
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
    /// 창을 닫으면 앱도 종료하는지(설정).
    quit_on_close: bool,
    /// 엔진을 켜는 중(맥 키체인 팝업을 기다리는 중일 수 있다).
    starting: bool,
    /// 로그인 때 자동 시작을 지금 켤 수 있는지. 맥에서 응용 프로그램 폴더 밖이면 false.
    autostart_ok: bool,
    /// 켤 수 없을 때 보여 줄 한 줄 안내.
    autostart_hint: Option<String>,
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
        quit_on_close: app.link.settings().quit_on_close,
        starting: app.link.starting.load(Ordering::SeqCst),
        autostart_ok: autostart_allowed(),
        autostart_hint: (!autostart_allowed()).then(|| MOVE_TO_APPS_HINT.to_string()),
    }
}

/// 페이지 넘기기 화면용 상태(확인 대기, 신뢰 사이트, 최근 받은 주소).
#[tauri::command]
fn handoff_state(app: tauri::State<PairApp>) -> HandoffState {
    let mut st = app.handoff.state();
    // 보낸 폰 이름: 등록된 기기 목록에서 찾는다(못 찾으면 비워 둔다).
    if let Some(devs) = app.store.as_ref().ok().and_then(|s| s.devices().ok()) {
        for p in &mut st.pending {
            p.from_name = devs
                .iter()
                .find(|d| d.device_id.eq_ignore_ascii_case(&p.device_id))
                .map(|d| d.name.clone());
        }
    }
    st
}

#[tauri::command]
fn handoff_set_enabled(app: tauri::State<PairApp>, enabled: bool) {
    app.handoff.set_enabled(enabled);
}

/// 확인 카드의 버튼: decision은 "open_once" | "open_always" | "dismiss".
#[tauri::command]
fn handoff_decide(app: tauri::State<PairApp>, id: u64, decision: Decision) -> Result<(), String> {
    app.handoff.decide(id, decision)
}

#[tauri::command]
fn handoff_set_open_all(app: tauri::State<PairApp>, enabled: bool) {
    app.handoff.set_open_all(enabled);
}

#[tauri::command]
fn handoff_untrust(app: tauri::State<PairApp>, host: String) -> bool {
    app.handoff.untrust(&host)
}

/// 화면 문구를 OS별로 고르기 위한 값: "mac" | "windows" | "other".
#[tauri::command]
fn app_os() -> &'static str {
    if cfg!(target_os = "macos") {
        "mac"
    } else if cfg!(target_os = "windows") {
        "windows"
    } else {
        "other"
    }
}

/// 개발자 실험 기능이 들어 있는 빌드인지(릴리스에서는 항상 false).
#[tauri::command]
fn dev_tools_enabled() -> bool {
    cfg!(feature = "dev-tools")
}

/// 엔진을 다시 켠다([다시 시도]). 켜는 중이면 아무것도 하지 않는다.
#[tauri::command]
fn link_retry(app: tauri::State<PairApp>, handle: AppHandle) -> Result<(), String> {
    if !app.link.settings().link_enabled {
        return Err("상시 연결이 꺼져 있어요. 먼저 켜 주세요.".into());
    }
    spawn_engine_start(&handle);
    Ok(())
}

/// 상시 연결 스위치. 끄면 연결·탐색·광고를 모두 멈춘다(연결 중인 폰에는 종료 사유를 알린다).
/// 켤 때도 진행 중인 등록 모드를 먼저 끈다(같은 광고 이름이 겹치지 않게).
#[tauri::command]
fn link_set_enabled(
    app: tauri::State<PairApp>,
    handle: AppHandle,
    enabled: bool,
) -> Result<(), String> {
    app.link.update_settings(|s| s.link_enabled = enabled);
    app.cancel();
    if enabled {
        spawn_engine_start(&handle);
    } else {
        // 끄기는 연결 정리(BYE·광고 해제)에 시간이 걸릴 수 있다. 화면 명령은 메인 스레드에서 도므로 따로 돌려 화면이 멈추지 않게 한다.
        // 엔진은 먼저 떼어 두므로(바로 다시 켜도 새로 켜진다) 정리만 따로 돈다.
        let old = app.link.engine.lock().ok().and_then(|mut g| g.take());
        if let Some(e) = old {
            let _ = std::thread::Builder::new()
                .name("lb-engine-stop".into())
                .spawn(move || e.shutdown("bg_off"));
        }
    }
    Ok(())
}

const MOVE_TO_APPS_HINT: &str = "응용 프로그램 폴더로 옮긴 뒤 켜 주세요";

/// 맥에서 로그인 항목은 앱이 응용 프로그램 폴더(/Applications 또는 ~/Applications)에 있어야 안정적이다.
/// (다운로드 폴더 등에서 실행하면 임시 격리 경로로 등록돼 나중에 안 켜진다.) 다른 OS는 항상 가능.
fn autostart_path_ok(exe: &Path, home: Option<&Path>, is_mac: bool) -> bool {
    if !is_mac {
        return true;
    }
    if exe.starts_with("/Applications") {
        return true;
    }
    home.is_some_and(|h| exe.starts_with(h.join("Applications")))
}

fn autostart_allowed() -> bool {
    let exe = std::env::current_exe().ok();
    let home = std::env::var_os("HOME").map(PathBuf::from);
    match exe {
        Some(e) => autostart_path_ok(&e, home.as_deref(), cfg!(target_os = "macos")),
        None => !cfg!(target_os = "macos"),
    }
}

#[tauri::command]
fn autostart_set(handle: AppHandle, enabled: bool) -> Result<bool, String> {
    if enabled && !autostart_allowed() {
        return Err(MOVE_TO_APPS_HINT.to_string());
    }
    let m = handle.autolaunch();
    let r = if enabled { m.enable() } else { m.disable() };
    r.map_err(|_| "로그인할 때 자동으로 켜는 설정을 바꾸지 못했어요.".to_string())?;
    m.is_enabled()
        .map_err(|_| "설정이 바뀌었는지 확인하지 못했어요.".to_string())
}

/// 처음 실행 때 로그인 자동 시작을 기본으로 켠다. 켜지 못했거나(맥: 응용 프로그램 폴더 밖) 실패하면
/// "처음 한 번 처리함" 표시를 올리지 않아 다음 실행 때 다시 시도한다.
fn init_autostart(app: &tauri::App, link: &LinkApp) {
    if link.settings().autostart_initialized || !autostart_allowed() {
        return;
    }
    if app.autolaunch().enable().is_ok() {
        link.update_settings(|s| s.autostart_initialized = true);
    }
}

/// "창을 닫으면 앱도 종료" 설정 읽기.
#[tauri::command]
fn quit_on_close_get(app: tauri::State<PairApp>) -> bool {
    app.link.settings().quit_on_close
}

/// "창을 닫으면 앱도 종료" 설정 쓰기(저장 뒤 실제 값을 돌려준다).
#[tauri::command]
fn quit_on_close_set(app: tauri::State<PairApp>, enabled: bool) -> bool {
    app.link.update_settings(|s| s.quit_on_close = enabled);
    app.link.settings().quit_on_close
}

fn hide_main(handle: &AppHandle) {
    if let Some(p) = handle.try_state::<PairApp>() {
        p.link.last_hide_ms.store(now_ms(), Ordering::SeqCst);
    }
    if let Some(w) = handle.get_webview_window("main") {
        let _ = w.hide();
    }
}

/// 처음 창을 트레이로 숨길 때 한 번, 앱이 계속 켜져 있다고 알림 창(토스트)으로 알린다(끝난 줄 알고 다시 켜지 않게).
fn hide_hint_once(handle: &AppHandle) {
    let Some(p) = handle.try_state::<PairApp>() else {
        return;
    };
    if p.link.settings().hide_hint_shown {
        return;
    }
    // 안내를 만드는 중이면(토스트가 뜨기 전에 또 숨겼다) 하나 더 띄우지 않는다.
    static BUSY: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);
    if BUSY.swap(true, Ordering::SeqCst) {
        return;
    }
    let t = p.toasts.clone();
    let handle = handle.clone();
    // 창 만들기는 이벤트 루프를 막지 않게 따로 한다. "봤다"는 표시는 토스트가 실제로 뜬 뒤에만 저장한다(실패하면 다음에 다시 알린다).
    let _ = std::thread::Builder::new()
        .name("lb-hide-hint".into())
        .spawn(move || {
            let shown = t.try_show(lb_net::notify_mirror::Incoming {
                device_id: String::new(),
                app_name: "LinkBridge".into(),
                title: "계속 켜져 있어요".into(),
                text: "창은 숨었지만 폰 연결은 그대로예요. 다시 열려면 트레이 아이콘을 누르세요."
                    .into(),
                app_only: false,
            });
            if shown {
                if let Some(p) = handle.try_state::<PairApp>() {
                    p.link.update_settings(|s| s.hide_hint_shown = true);
                }
            }
            BUSY.store(false, Ordering::SeqCst);
        });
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

/// 폰이 노트북을 '조종 중'인가: 세션이 있고 조작이 허용된 경우만(보기 전용 화면 공유는 아니다).
fn phone_controlling(v: &lb_net::screen_source::ScreenView) -> bool {
    v.active && v.control
}

/// 트레이·툴팁에 보일 한 줄 상태.
fn tray_text(
    enabled: bool,
    starting: bool,
    error: Option<&str>,
    status: Option<&LinkStatus>,
    controlling: bool,
) -> String {
    if !enabled {
        return "상시 연결이 꺼져 있어요".into();
    }
    if starting {
        return if cfg!(target_os = "macos") {
            "시작하는 중… (키체인 팝업이 뜨면 '항상 허용')".into()
        } else {
            "시작하는 중…".into()
        };
    }
    let Some(st) = status else {
        return if error.is_some() {
            "연결을 시작하지 못했어요 (창에서 [다시 시도])".into()
        } else {
            "연결을 준비하지 못했어요".into()
        };
    };
    if st.peers.is_empty() {
        return "등록된 폰이 없어요".into();
    }
    let n = st
        .peers
        .iter()
        .filter(|p| p.state == LinkState::Connected)
        .count();
    if n > 0 && controlling {
        format!("폰 {n}대 연결됨 · 폰 조종 중")
    } else if n > 0 {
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
            // 트레이 [끝내기]는 설정과 상관없이 항상 완전 종료.
            "quit" => {
                debug_assert_eq!(decide(true, true, UserEvent::TrayQuit), Action::ExitApp);
                shutdown_all(h);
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
    // 맥: 메뉴 막대는 단색 "템플릿" 아이콘이어야 밝은/어두운 막대에서 모두 보인다.
    #[cfg(target_os = "macos")]
    {
        match tauri::image::Image::from_bytes(include_bytes!("../icons/tray-template.png")) {
            Ok(img) => b = b.icon(img).icon_as_template(true),
            Err(_) => {
                if let Some(icon) = app.default_window_icon() {
                    b = b.icon(icon.clone());
                }
            }
        }
    }
    #[cfg(not(target_os = "macos"))]
    if let Some(icon) = app.default_window_icon() {
        b = b.icon(icon.clone());
    }
    b.build(app)?;
    Ok(status)
}

/// 로그인 때 자동 시작으로 켜졌는지(창을 숨긴 채 시작한다).
fn started_hidden() -> bool {
    std::env::args().any(|a| a == "--hidden")
}

/// 사용자가 한 동작(또는 OS가 보낸 이벤트).
// QuitShortcut·Minimize는 OS가 처리하고 Reopen은 맥에서만 쓰여, 플랫폼에 따라 안 쓰이는 값이 있다(시험에서 전부 확인).
#[allow(dead_code)]
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum UserEvent {
    /// 창 닫기(X, 맥 빨간 버튼).
    CloseWindow,
    /// 맥 Cmd+Q(앱 종료 메뉴).
    QuitShortcut,
    /// 트레이/메뉴 막대의 [끝내기].
    TrayQuit,
    /// 창 최소화.
    Minimize,
    /// 맥 독/Finder에서 앱을 다시 누름.
    Reopen,
}

/// 이벤트에 대한 처리.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum Action {
    /// 엔진을 멈추고(BYE) 앱을 완전히 끝낸다.
    ExitApp,
    /// 창만 숨기고 앱·연결은 유지한다.
    HideWindow,
    /// 트레이가 없어 숨기면 되찾을 수 없을 때: 숨기지 않고 작업 표시줄로 내린다(앱·연결은 유지).
    MinimizeWindow,
    /// 아무것도 하지 않는다(창만 내려가고 연결 유지 / 종료 모드의 Reopen).
    Nothing,
    /// 창을 다시 연다.
    ShowWindow,
}

/// 종료 판단(순수 함수). 모드(`quit_on_close`)와 트레이 유무에 따라:
/// - 창 닫기: 종료 모드면 종료, 유지 모드면 창 숨김(트레이가 없으면 되찾을 수 있게 숨기지 않고 최소화).
/// - Cmd+Q·트레이 끝내기: 항상 종료.
/// - 최소화: 항상 창만 내리고 연결 유지(OS가 처리하므로 우리는 아무것도 안 함).
/// - Reopen: 유지 모드에서만 창을 연다.
fn decide(quit_on_close: bool, tray_ok: bool, ev: UserEvent) -> Action {
    match ev {
        UserEvent::CloseWindow if quit_on_close => Action::ExitApp,
        UserEvent::CloseWindow if !tray_ok => Action::MinimizeWindow,
        UserEvent::CloseWindow => Action::HideWindow,
        UserEvent::QuitShortcut | UserEvent::TrayQuit => Action::ExitApp,
        UserEvent::Minimize => Action::Nothing,
        UserEvent::Reopen if quit_on_close => Action::Nothing,
        UserEvent::Reopen => Action::ShowWindow,
    }
}

/// 종료 요청을 막아야 하는지: **유지 모드에서** 창을 숨긴 직후(1.5초 이내)의 "창이 없어짐" 종료만 막는다.
/// 종료 모드에서는 막지 않는다. 사용자가 직접 고른 종료(맥 Cmd+Q, 트레이 끝내기, 시스템 종료)도 통과.
fn should_block_exit(
    code: Option<i32>,
    quit_on_close: bool,
    tray_ok: bool,
    quitting: bool,
    last_hide_ms: u64,
    now: u64,
) -> bool {
    code.is_none()
        && !quit_on_close
        && tray_ok
        && !quitting
        && last_hide_ms != 0
        && now.saturating_sub(last_hide_ms) < 1500
}

/// 앱을 끝내는 정리: 등록 모드를 닫고 엔진을 멈춘다(연결 중인 폰에 BYE). 여러 번 불려도 안전하다.
fn shutdown_all(handle: &AppHandle) {
    // 연결 정리(BYE 전송 등)가 어떤 이유로든 멈춰도 앱은 반드시 끝나게 하는 안전장치.
    std::thread::Builder::new()
        .name("lb-exit-guard".into())
        .spawn(|| {
            std::thread::sleep(std::time::Duration::from_secs(4));
            std::process::exit(0);
        })
        .ok();
    if let Some(p) = handle.try_state::<PairApp>() {
        p.link.quitting.store(true, Ordering::SeqCst);
        // 화면 공유 중이었다면 먼저 끝낸다(폰에 종료를 알리고 캡처 스레드를 멈춘다).
        p.screen.stop_current("user");
        p.audio.stop_current("user", true);
        p.viewer.svc.stop("user");
        // 집중 중이면 풀고, 운영체제 알림 설정을 원래대로 되돌린다.
        p.tools_b.shutdown();
        p.cmd.stop_all();
        p.capsule.stop();
        p.voice.stop_all();
        p.cancel();
        if let Some(r) = p.relay() {
            r.shutdown();
        }
        p.link.stop("shutdown");
    }
}

/// '관리자 권한으로 다시 시작'이 새 앱에 붙이는 인자: 뒤에 이전 앱의 프로세스 번호.
pub(crate) const WAIT_PID_ARG: &str = "--wait-pid";

fn wait_pid(args: impl Iterator<Item = String>) -> Option<u32> {
    let mut args = args.skip_while(|a| a != WAIT_PID_ARG);
    args.next()?;
    args.next()?.parse().ok()
}

pub fn run() {
    // 이전(보통 권한) 앱이 끝나기를 기다린다: 먼저 뜨면 단일 인스턴스 검사에 걸려 새 앱이 바로 꺼진다.
    if let Some(pid) = wait_pid(std::env::args()) {
        lb_os::elevate::wait_exit(pid, 15_000);
        // WebView2 보조 프로세스가 마저 끝날 시간.
        std::thread::sleep(std::time::Duration::from_secs(1));
    }
    // 화면 크기·마우스 좌표가 배율만큼 줄지 않게 어떤 창·화면 호출보다 먼저 켠다(1920×1080·125%가 1536×864로 보이는 것 방지).
    lb_os::dpi::make_process_aware();
    // 창을 닫아 트레이로 숨겨도 Windows 11 효율 모드(EcoQoS)로 느려지지 않게 한다.
    lb_os::power::disable_throttle();
    let builder = tauri::Builder::default()
        // 같은 앱을 두 번 켜면 새로 뜨지 않고 기존 창을 보여 준다(포트·광고가 겹치지 않게 가장 먼저 등록).
        .plugin(tauri_plugin_single_instance::init(|app, args, _cwd| {
            // 탐색기의 "폰으로 보내기"는 창을 띄우지 않고 알림으로만 알린다.
            match finround::send_arg(args) {
                Some(path) => finround::send_from_explorer(app, path),
                None => show_main(app),
            }
        }))
        .plugin(tauri_plugin_autostart::init(
            MacosLauncher::LaunchAgent,
            Some(vec!["--hidden"]),
        ));
    #[cfg(feature = "dev-tools")]
    let builder = builder.manage(devtools::Exp::default());
    let builder = builder
        .on_window_event(|window, event| {
            if window.label() != "main" {
                return;
            }
            if let WindowEvent::CloseRequested { api, .. } = event {
                let handle = window.app_handle();
                let Some(p) = handle.try_state::<PairApp>() else {
                    return;
                };
                // 열려 있던 등록 모드는 어느 쪽이든 끝낸다(코드 폐기, 규격 4.3).
                p.cancel();
                let s = p.link.settings();
                match decide(
                    s.quit_on_close,
                    p.link.tray_ok.load(Ordering::Relaxed),
                    UserEvent::CloseWindow,
                ) {
                    Action::ExitApp => {
                        // 엔진을 멈춰 폰에 BYE를 보낸 뒤 종료한다(shutdown_all은 BYE 전송을 기다린다).
                        // 먼저 닫기를 막아 두고 직접 끝내므로 "창 없음" 종료 요청과 겹치지 않는다.
                        api.prevent_close();
                        shutdown_all(handle);
                        handle.exit(0);
                    }
                    Action::HideWindow => {
                        api.prevent_close();
                        hide_main(handle);
                        hide_hint_once(handle);
                    }
                    Action::MinimizeWindow => {
                        api.prevent_close();
                        let _ = window.minimize();
                    }
                    _ => {}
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
            let handoff = Arc::new(PageHandoffService::new(
                data_dir.as_ref().map(|d| d.join("page_handoff.json")),
                Arc::new(SystemOpener),
                Arc::new(HandoffAck(app.handle().clone())),
                Arc::new(SystemNow),
            ));
            {
                // 새 확인 카드가 생기면 트레이에 숨은 창도 보여 준다(보지 못하면 열 수 없으므로).
                let h = app.handle().clone();
                handoff.set_notifier(Some(Arc::new(move || show_main(&h))));
            }
            let link = LinkApp::new(data_dir.map(|d| d.join("settings.json")));
            init_autostart(app, &link);
            // 켜 두었으면 지금 실행 파일을 가리키게 다시 쓰고, 꺼져 있으면 예전 설치가 만든 메뉴를 지운다.
            if cfg!(windows) {
                let _ = lb_os::send_menu::set(link.settings().send_menu_enabled);
            }
            let edge =
                edge::EdgeState::new(link.settings().edge_enabled, link.settings().edge_close_src);
            {
                // 폰이 "열었다"고 돌려준 ACK(직접·중계 공통)를 받아 원래 탭 닫기를 진행한다.
                let e = edge.clone();
                handoff.set_ack_observer(Some(Arc::new(move |dev, body| {
                    edge::on_handoff_ack(&e, dev, body)
                })));
            }
            edge::start(app.handle().clone(), edge.clone());
            let screen = screen::new_service(
                app.handle().clone(),
                link.settings().screen_enabled,
                link.settings().screen_confine,
            );
            let viewer = viewer::new(app.handle().clone());
            let (notify, toasts) =
                notify::new(app.handle().clone(), link.settings().notify_enabled);
            {
                // 넘기기 결과 중 실패·직접 해야 하는 일은 앱 창이 트레이에 있어도 보이게 알림 창(토스트)으로도 띄운다.
                let t = toasts.clone();
                edge.set_alert(Arc::new(move |text| {
                    use lb_net::notify_mirror::NotifyEvents;
                    t.show(lb_net::notify_mirror::Incoming {
                        device_id: String::new(),
                        app_name: "LinkBridge".into(),
                        title: "폰으로 넘기기".into(),
                        text: text.to_string(),
                        app_only: false,
                    });
                }));
            }
            let web_ext_dir = app
                .path()
                .app_data_dir()
                .map(|d| d.join("extension").join("chromium"))
                .unwrap_or_else(|_| std::env::temp_dir().join("linkbridge-extension"));
            let (web, web_cdp) = web::new_service(
                app.handle().clone(),
                link.settings().web_enabled,
                edge.bridge.clone(),
                &link.settings().web_token,
                |t| link.update_settings(|s| s.web_token = t.to_string()),
            );
            let quick = quick::new_service(
                app.handle().clone(),
                link.settings().quick_enabled,
                link.settings().quick_paste_enabled,
            );
            let audio = audio::new_service(app.handle().clone(), link.settings().audio_enabled);
            let vault = vault::new_service(
                app.handle().clone(),
                link.settings().vault_enabled,
                &link.settings().vault_root,
                app.path().app_data_dir().ok().map(|d| d.join("vault")),
            );
            let batchc = batchc::new_services(app.handle().clone(), &link.settings());
            if batchc.find.enabled() {
                let f = batchc.find.clone();
                std::thread::spawn(move || {
                    f.rebuild();
                });
            }
            let tools_b = tools_b::start(
                app.handle().clone(),
                link.settings().tools_b,
                edge.bridge.clone(),
                link.settings_path
                    .as_ref()
                    .and_then(|p| p.parent().map(|d| d.to_path_buf())),
            );
            let cmd = cmd::start(
                app.handle().clone(),
                link.settings().cmd,
                tools_b.clone(),
                link.settings_path
                    .as_ref()
                    .and_then(|p| p.parent().map(|d| d.to_path_buf())),
            );
            let capsule = capsule::new_service(
                app.handle().clone(),
                link.settings().capsule.clone(),
                edge.bridge.clone(),
                link.settings_path
                    .as_ref()
                    .and_then(|p| p.parent().map(|d| d.to_path_buf())),
            );
            let uni = uni::new_service(app.handle().clone(), link.settings().uni_enabled);
            let standby =
                standby::new_service(app.handle().clone(), link.settings().standby_enabled);
            let voice = voice::new_service(
                app.handle().clone(),
                link.settings().voice_enabled,
                edge.bridge.clone(),
            );
            let mut handlers: Vec<Arc<dyn FrameHandler>> = vec![
                tools_b::handler(&tools_b),
                cmd::handler(&cmd),
                capsule::handler(&capsule),
                web::handler(&web),
                // 지문 승인 문(허용 스위치 "폰 지문 승인 필요"를 고른 동작만 폰 승인을 기다린다).
                tools_b::gate_quick(&tools_b, quick::handler(&quick), &quick),
                tools_b::gate_vault(&tools_b, vault::handler(&vault), &vault),
                audio::handler(&audio),
                uni.clone(),
                standby.clone(),
                voice::handler(&voice),
                viewer.svc.clone(),
                handoff.clone(),
                notify.clone(),
                {
                    let hub = Arc::new(lb_net::media_browse::MediaHub::default());
                    app.manage(hub.clone());
                    Arc::new(lb_net::media_browse::MediaHandler(hub))
                },
                screen::handler(&screen),
                layout::handler(app.handle().clone(), &screen),
            ];
            handlers.extend(batchc::handlers(&batchc));
            let fin = finround::new_fin(
                app.handle().clone(),
                &quick,
                link.settings_path
                    .as_ref()
                    .and_then(|p| p.parent().map(|d| d.to_path_buf())),
            );
            handlers.extend(finround::handlers(&fin, &tools_b, &quick));
            voice::send_files_with(&voice, fin.big.clone());
            app.manage(fin);
            let direct_handler: Arc<dyn FrameHandler> = Arc::new(screen::Multi(handlers));
            app.manage(PairApp {
                store,
                session: Mutex::new(None),
                link,
                relay: Mutex::new(None),
                relay_start_error: Mutex::new(None),
                handoff,
                edge,
                screen,
                viewer,
                notify,
                web,
                web_cdp,
                web_ext_dir,
                quick,
                capsule,
                audio,
                vault,
                batchc,
                tools_b,
                cmd,
                uni,
                standby,
                voice,
                toasts,
                direct_handler,
            });
            let handle = app.handle().clone();
            lb_net::clip_push::spawn(move || {
                let app = handle.try_state::<PairApp>()?;
                let on = app.link.settings().clip_push_enabled;
                on.then(|| app.link.engine()).flatten()
            });
            if let Some(p) = app.try_state::<PairApp>() {
                p.notify
                    .set_sink(Some(Arc::new(notify::NotifySinkImpl(app.handle().clone()))));
            }
            spawn_relay_start(app.handle());
            // 엔진 켜기(신원 읽기: 맥은 키체인 팝업을 기다릴 수 있음)는 메인 스레드를 막지 않게 따로 한다.
            spawn_engine_start(app.handle());
            // 앱이 꺼져 있을 때 "폰으로 보내기"를 누른 경우.
            if let Some(path) = finround::send_arg(std::env::args()) {
                finround::send_from_explorer(app.handle(), path);
            }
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
                                let Some(p) = handle.try_state::<PairApp>() else {
                                    std::thread::sleep(std::time::Duration::from_secs(2));
                                    continue;
                                };
                                if p.link.quitting.load(Ordering::SeqCst) {
                                    return;
                                }
                                let st = p.link.engine().map(|e| e.status());
                                let err = p.link.error.lock().ok().and_then(|g| g.clone());
                                let text = tray_text(
                                    p.link.settings().link_enabled,
                                    p.link.starting.load(Ordering::SeqCst),
                                    err.as_deref(),
                                    st.as_ref(),
                                    phone_controlling(&p.screen.view()),
                                );
                                if text != last {
                                    let _ = status_item.set_text(&text);
                                    if let Some(t) = handle.tray_by_id("main") {
                                        let _ = t.set_tooltip(Some(format!("LinkBridge: {text}")));
                                    }
                                    last = text;
                                }
                                std::thread::sleep(std::time::Duration::from_secs(2));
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
        });
    #[cfg(not(feature = "dev-tools"))]
    let builder = builder.invoke_handler(tauri::generate_handler![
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
        link_retry,
        relay_status,
        relay_login_check,
        relay_save_login,
        relay_set_enabled,
        relay_forget_password,
        relay_retry,
        link_dismiss_notice,
        autostart_set,
        quit_on_close_get,
        quit_on_close_set,
        handoff_state,
        handoff_set_enabled,
        handoff_decide,
        handoff_untrust,
        handoff_set_open_all,
        edge::edge_state,
        edge::edge_set_enabled,
        edge::edge_set_close_src,
        screen::screen_state,
        screen::screen_stop,
        screen::screen_set_enabled,
        screen::screen_confine_state,
        screen::screen_set_confine,
        screen::screen_input_diag,
        screen::mouse_selfdiag,
        screen::screen_blocker,
        screen::app_is_elevated,
        screen::restart_as_admin,
        viewer::viewer_peers,
        viewer::viewer_start,
        viewer::viewer_state,
        viewer::viewer_frame,
        viewer::viewer_input,
        viewer::viewer_stop,
        notify::notify_state,
        notify::notify_set_enabled,
        notify::notify_items,
        notify::notify_dismiss,
        notify::notify_reply,
        web::web_state,
        web::web_set_enabled,
        web::web_token,
        web::web_new_token,
        web::web_cdp_start,
        web::web_cdp_stop,
        web::web_cdp_show,
        web::web_cdp_window_visible,
        web::web_install_helper,
        quick::quick_state,
        quick::quick_set_enabled,
        quick::quick_set_paste_enabled,
        quick::quick_paste_cancel,
        finround::fin_big_state,
        finround::fin_push_files,
        finround::fin_macro_state,
        finround::fin_macro_set_enabled,
        finround::fin_macro_stop,
        finround::fin_macro_set_programs,
        finround::fin_summon_state,
        finround::fin_summon_set_enabled,
        finround::fin_summon_set_roots,
        finround::fin_summon_open_enroll,
        finround::fin_summon_revoke,
        capsule::capsule_state,
        capsule::capsule_set_enabled,
        capsule::capsule_set_exclude,
        capsule::capsule_stop,
        capsule::capsule_confirm,
        audio::audio_state,
        audio::audio_set_enabled,
        audio::audio_stop,
        vault::vault_state,
        vault::vault_set_enabled,
        vault::vault_set_root,
        vault::vault_clear_root,
        batchc::find_state,
        batchc::find_set_enabled,
        batchc::find_add_root,
        batchc::find_remove_root,
        batchc::find_add_exclude,
        batchc::find_remove_exclude,
        batchc::find_rebuild,
        batchc::snap_state,
        batchc::snap_set_enabled,
        batchc::share_state,
        batchc::share_set_enabled,
        batchc::share_start_mailbox,
        batchc::share_start_board,
        batchc::share_approve_upload,
        batchc::share_reject_upload,
        batchc::share_close_mailbox,
        batchc::share_approve_card,
        batchc::share_close_board,
        batchc::share_extend_board,
        batchc::share_save_result,
        tools_b::tools_b_state,
        tools_b::tools_b_set,
        tools_b::tools_b_focus_end,
        tools_b::tools_b_approval_test,
        tools_b::tools_b_approval_cancel,
        cmd::cmd_state,
        cmd::cmd_set_enabled,
        cmd::cmd_set_mode,
        cmd::cmd_set_via,
        cmd::cmd_set_shell,
        cmd::cmd_set_timeout,
        cmd::cmd_set_registered,
        cmd::cmd_decide,
        cmd::cmd_stop,
        cmd::cmd_clear_audit,
        uni::uni_state,
        uni::uni_set_enabled,
        uni::uni_start,
        uni::uni_stop,
        standby::standby_state,
        standby::standby_set_enabled,
        voice::voice_state,
        voice::voice_set_enabled,
        clip_push_state,
        clip_push_set_enabled,
        send_menu_state,
        send_menu_set_enabled,
        media_ask,
        voice::voice_timer,
        voice::voice_timer_cancel,
        voice::voice_timer_hide,
        voice::voice_note,
        voice::voice_note_close,
        app_os,
        dev_tools_enabled
    ]);
    #[cfg(feature = "dev-tools")]
    let builder = builder.invoke_handler(tauri::generate_handler![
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
        link_retry,
        relay_status,
        relay_login_check,
        relay_save_login,
        relay_set_enabled,
        relay_forget_password,
        relay_retry,
        link_dismiss_notice,
        autostart_set,
        quit_on_close_get,
        quit_on_close_set,
        handoff_state,
        handoff_set_enabled,
        handoff_decide,
        handoff_untrust,
        handoff_set_open_all,
        edge::edge_state,
        edge::edge_set_enabled,
        edge::edge_set_close_src,
        screen::screen_state,
        screen::screen_stop,
        screen::screen_set_enabled,
        screen::screen_confine_state,
        screen::screen_set_confine,
        screen::screen_input_diag,
        screen::mouse_selfdiag,
        screen::screen_blocker,
        screen::app_is_elevated,
        screen::restart_as_admin,
        viewer::viewer_peers,
        viewer::viewer_start,
        viewer::viewer_state,
        viewer::viewer_frame,
        viewer::viewer_input,
        viewer::viewer_stop,
        notify::notify_state,
        notify::notify_set_enabled,
        notify::notify_items,
        notify::notify_dismiss,
        notify::notify_reply,
        web::web_state,
        web::web_set_enabled,
        web::web_token,
        web::web_new_token,
        web::web_cdp_start,
        web::web_cdp_stop,
        web::web_cdp_show,
        web::web_cdp_window_visible,
        web::web_install_helper,
        quick::quick_state,
        quick::quick_set_enabled,
        quick::quick_set_paste_enabled,
        quick::quick_paste_cancel,
        finround::fin_big_state,
        finround::fin_push_files,
        finround::fin_macro_state,
        finround::fin_macro_set_enabled,
        finround::fin_macro_stop,
        finround::fin_macro_set_programs,
        finround::fin_summon_state,
        finround::fin_summon_set_enabled,
        finround::fin_summon_set_roots,
        finround::fin_summon_open_enroll,
        finround::fin_summon_revoke,
        capsule::capsule_state,
        capsule::capsule_set_enabled,
        capsule::capsule_set_exclude,
        capsule::capsule_stop,
        capsule::capsule_confirm,
        audio::audio_state,
        audio::audio_set_enabled,
        audio::audio_stop,
        vault::vault_state,
        vault::vault_set_enabled,
        vault::vault_set_root,
        vault::vault_clear_root,
        batchc::find_state,
        batchc::find_set_enabled,
        batchc::find_add_root,
        batchc::find_remove_root,
        batchc::find_add_exclude,
        batchc::find_remove_exclude,
        batchc::find_rebuild,
        batchc::snap_state,
        batchc::snap_set_enabled,
        batchc::share_state,
        batchc::share_set_enabled,
        batchc::share_start_mailbox,
        batchc::share_start_board,
        batchc::share_approve_upload,
        batchc::share_reject_upload,
        batchc::share_close_mailbox,
        batchc::share_approve_card,
        batchc::share_close_board,
        batchc::share_extend_board,
        batchc::share_save_result,
        tools_b::tools_b_state,
        tools_b::tools_b_set,
        tools_b::tools_b_focus_end,
        tools_b::tools_b_approval_test,
        tools_b::tools_b_approval_cancel,
        cmd::cmd_state,
        cmd::cmd_set_enabled,
        cmd::cmd_set_mode,
        cmd::cmd_set_via,
        cmd::cmd_set_shell,
        cmd::cmd_set_timeout,
        cmd::cmd_set_registered,
        cmd::cmd_decide,
        cmd::cmd_stop,
        cmd::cmd_clear_audit,
        uni::uni_state,
        uni::uni_set_enabled,
        uni::uni_start,
        uni::uni_stop,
        standby::standby_state,
        standby::standby_set_enabled,
        voice::voice_state,
        voice::voice_set_enabled,
        clip_push_state,
        clip_push_set_enabled,
        send_menu_state,
        send_menu_set_enabled,
        media_ask,
        voice::voice_timer,
        voice::voice_timer_cancel,
        voice::voice_timer_hide,
        voice::voice_note,
        voice::voice_note_close,
        app_os,
        dev_tools_enabled,
        devtools::exp_generate_cert,
        devtools::exp_mtls_demo,
        devtools::exp_peer_serve_start,
        devtools::exp_peer_serve_stop,
        devtools::exp_peer_serve_log,
        devtools::exp_my_address,
        devtools::exp_set_device_name,
        devtools::exp_peer_connect,
        devtools::exp_mdns_start,
        devtools::exp_mdns_stop,
        devtools::exp_mdns_browse
    ]);
    let app = builder
        .build(tauri::generate_context!())
        .expect("앱 실행 오류");
    app.run(|handle, event| match event {
        tauri::RunEvent::ExitRequested { api, code, .. } => {
            if let Some(p) = handle.try_state::<PairApp>() {
                if should_block_exit(
                    code,
                    p.link.settings().quit_on_close,
                    p.link.tray_ok.load(Ordering::Relaxed),
                    p.link.quitting.load(Ordering::SeqCst),
                    p.link.last_hide_ms.load(Ordering::SeqCst),
                    now_ms(),
                ) {
                    api.prevent_exit();
                    return;
                }
            }
            shutdown_all(handle);
        }
        // 맥: 독(Dock)/Finder에서 앱을 다시 눌렀을 때(창이 숨어 있어도) 창을 연다.
        #[cfg(target_os = "macos")]
        tauri::RunEvent::Reopen { .. } => {
            let quit = handle
                .try_state::<PairApp>()
                .is_none_or(|p| p.link.settings().quit_on_close);
            if decide(quit, true, UserEvent::Reopen) == Action::ShowWindow {
                show_main(handle);
            }
        }
        tauri::RunEvent::Exit => shutdown_all(handle),
        _ => {}
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn wait_pid_is_read_only_after_its_flag() {
        let a = |v: &[&str]| wait_pid(v.iter().map(|s| s.to_string()));
        assert_eq!(a(&["app", "--wait-pid", "42"]), Some(42));
        assert_eq!(a(&["app", "--hidden"]), None);
        assert_eq!(a(&["app", "--wait-pid"]), None);
    }

    #[test]
    fn old_settings_files_default_to_confining_the_phone_mouse() {
        let old: Settings = serde_json::from_str(r#"{"screen_enabled": true}"#).unwrap();
        assert!(old.screen_enabled);
        assert!(old.screen_confine, "옛 설정에는 새 키가 없어도 기본 켜짐");
        let off: Settings = serde_json::from_str(r#"{"screen_confine": false}"#).unwrap();
        assert!(!off.screen_confine);
        assert!(Settings::default().screen_confine);
    }

    #[test]
    fn mac_autostart_only_under_applications_folders() {
        let home = Path::new("/Users/me");
        assert!(autostart_path_ok(
            Path::new("/Applications/LinkBridge.app/Contents/MacOS/lb"),
            Some(home),
            true
        ));
        assert!(autostart_path_ok(
            Path::new("/Users/me/Applications/LinkBridge.app/Contents/MacOS/lb"),
            Some(home),
            true
        ));
        assert!(!autostart_path_ok(
            Path::new("/Users/me/Downloads/LinkBridge.app/Contents/MacOS/lb"),
            Some(home),
            true
        ));
        assert!(!autostart_path_ok(
            Path::new("/Volumes/LinkBridge/LinkBridge.app/Contents/MacOS/lb"),
            Some(home),
            true
        ));
        // 다른 사람의 Applications나 이름만 비슷한 폴더는 안 된다.
        assert!(!autostart_path_ok(
            Path::new("/Users/other/Applications/x"),
            Some(home),
            true
        ));
        assert!(!autostart_path_ok(
            Path::new("/ApplicationsX/x"),
            None,
            true
        ));
        // 맥이 아니면 위치를 따지지 않는다.
        assert!(autostart_path_ok(
            Path::new("C:/Users/me/Downloads/x.exe"),
            None,
            false
        ));
    }

    #[test]
    fn exit_is_blocked_only_in_keep_mode_right_after_hiding() {
        let now = 100_000;
        // 유지 모드: 창을 방금 숨긴 직후의 "창 없음" 종료 요청은 막는다.
        assert!(should_block_exit(None, false, true, false, now - 100, now));
        // 종료 모드에서는 막지 않는다.
        assert!(!should_block_exit(None, true, true, false, now - 100, now));
        // Cmd+Q 같은 사용자가 고른 종료(숨긴 적 없거나 오래됨)는 통과.
        assert!(!should_block_exit(None, false, true, false, 0, now));
        assert!(!should_block_exit(
            None,
            false,
            true,
            false,
            now - 60_000,
            now
        ));
        // 끝내기(코드 있음)·종료 중·트레이 없음은 항상 통과.
        assert!(!should_block_exit(
            Some(0),
            false,
            true,
            false,
            now - 100,
            now
        ));
        assert!(!should_block_exit(None, false, true, true, now - 100, now));
        assert!(!should_block_exit(
            None,
            false,
            false,
            false,
            now - 100,
            now
        ));
    }

    #[test]
    fn decide_by_mode_and_event() {
        use Action::*;
        use UserEvent::*;
        // 종료 모드(기본)
        assert_eq!(decide(true, true, CloseWindow), ExitApp);
        assert_eq!(decide(true, true, QuitShortcut), ExitApp);
        assert_eq!(decide(true, true, TrayQuit), ExitApp);
        assert_eq!(decide(true, true, Minimize), Nothing);
        assert_eq!(decide(true, true, Reopen), Nothing);
        // 유지 모드
        assert_eq!(decide(false, true, CloseWindow), HideWindow);
        assert_eq!(decide(false, true, QuitShortcut), ExitApp);
        assert_eq!(decide(false, true, TrayQuit), ExitApp);
        assert_eq!(decide(false, true, Minimize), Nothing);
        assert_eq!(decide(false, true, Reopen), ShowWindow);
        // 트레이가 없으면 유지 모드의 창 닫기는 숨기지 않고 최소화(되찾을 수 없는 숨은 앱을 만들지 않고, 연결도 끊지 않는다).
        assert_eq!(decide(false, false, CloseWindow), MinimizeWindow);
        // 종료 모드는 트레이가 없어도 종료.
        assert_eq!(decide(true, false, CloseWindow), ExitApp);
        assert_eq!(decide(false, false, Minimize), Nothing);
    }

    #[test]
    fn quit_on_close_defaults_to_keep_running_and_persists() {
        let dir = std::env::temp_dir().join(format!("lb-settings-{}", std::process::id()));
        let _ = std::fs::create_dir_all(&dir);
        let path = dir.join("settings.json");
        let _ = std::fs::remove_file(&path);
        // 파일 없음 = 기본값: 창을 닫아도 앱·폰 연결은 계속(트레이).
        assert!(!LinkApp::new(Some(path.clone())).settings().quit_on_close);
        assert!(!Settings::default().quit_on_close);
        // 옛 파일(예전 기본값 true가 저장됨)은 한 번만 새 기본값으로 옮기고 파일에도 적는다.
        std::fs::write(&path, br#"{"link_enabled":true,"quit_on_close":true}"#).unwrap();
        assert!(!LinkApp::new(Some(path.clone())).settings().quit_on_close);
        assert!(std::fs::read_to_string(&path)
            .unwrap()
            .contains("\"close_default_migrated\": true"));
        // 쓰기 후 다시 읽으면 유지된다.
        let l = LinkApp::new(Some(path.clone()));
        l.update_settings(|s| s.quit_on_close = false);
        assert!(!LinkApp::new(Some(path.clone())).settings().quit_on_close);
        l.update_settings(|s| s.quit_on_close = true);
        // 옮김 뒤에 사용자가 고른 '종료'는 그대로 존중한다.
        assert!(LinkApp::new(Some(path)).settings().quit_on_close);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn view_only_screen_share_is_not_phone_controlling() {
        use lb_net::screen_source::ScreenView;
        let v = |active, control| ScreenView {
            enabled: true,
            active,
            device_id: None,
            control,
            frames: 0,
        };
        assert!(phone_controlling(&v(true, true)));
        assert!(!phone_controlling(&v(true, false)), "보기 전용");
        assert!(!phone_controlling(&v(false, true)));
    }

    #[test]
    fn tray_text_explains_waiting_and_failure() {
        assert_eq!(
            tray_text(false, false, None, None, false),
            "상시 연결이 꺼져 있어요"
        );
        assert!(tray_text(true, true, None, None, false).starts_with("시작하는 중"));
        assert!(tray_text(true, false, Some("x"), None, false).contains("다시 시도"));
    }
}
