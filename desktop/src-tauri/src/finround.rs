//! 완성 라운드(제작팀 R)의 노트북 앱 쪽 연결부: 큰 파일 전송·폰으로 보내기, (이후 항목) 금고 관리·동작 묶음·잊은 파일 소환.
//! 로직은 모두 `lb-net`(`bigxfer` 등)에 있고 여기는 서비스 생성·설정·화면 명령·OS 일만 한다.
//! 상태는 기존 `PairApp`을 건드리지 않으려고 별도 `FinApp`으로 `app.manage`한다.
use lb_net::bigxfer::{BigBackend, BigHandler, BigService, BigView};
use lb_net::capsule::R;
use lb_net::link::{FrameHandler, LinkState};
use lb_net::macro_safe::{MacroHandler, MacroOs, MacroService, MacroStore, MacroView};
use lb_net::page_handoff::{Opener, SystemOpener};
use lb_net::quick::QuickService;
use lb_net::screen_source::Sink;
use lb_net::summon::{SummonBackend, SummonHandler, SummonService, SummonView};
use serde::Serialize;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use tauri::AppHandle;
use tauri::Manager;

use crate::PairApp;

pub struct FinApp {
    pub big: Arc<BigService>,
    pub macros: Arc<MacroService>,
    pub summon: Arc<SummonService>,
}

/// 소환 답을 보낸다: 직접 연결이 있으면 직접, 없으면 인터넷 중계(허용된 유형이라 작은 자료만 간다).
struct SummonSink(AppHandle);

impl Sink for SummonSink {
    fn send_ctl(
        &self,
        device_id: &str,
        t: lb_core::frame::MsgType,
        m: lb_core::message::Message,
    ) -> bool {
        let Some(p) = self.0.try_state::<PairApp>() else {
            return false;
        };
        if let Some(e) = p.link.engine().filter(|e| e.is_connected(device_id)) {
            if e.send(device_id, t, m.clone()).is_ok() {
                return true;
            }
        }
        p.relay()
            .is_some_and(|r| r.send_frame(device_id, t, &m).is_ok())
    }
    fn send_data(&self, _d: &str, _b: Vec<u8>) -> bool {
        false
    }
    fn set_fast(&self, _on: bool) {}
}

/// 소환 저장소: 설정(스위치·허용 폴더·등록 키)은 `summon.json`, 감사 기록은 `summon-audit.log`(256 KB를 넘으면 한 번 돌려 쓴다).
struct SummonFiles(Option<PathBuf>);

impl SummonBackend for SummonFiles {
    fn load(&self) -> Option<String> {
        std::fs::read_to_string(self.0.as_ref()?.join("summon.json")).ok()
    }
    fn save(&self, text: &str) -> bool {
        let Some(d) = &self.0 else { return false };
        let f = d.join("summon.json");
        let tmp = d.join("summon.json.tmp");
        std::fs::create_dir_all(d).is_ok()
            && std::fs::write(&tmp, text).is_ok()
            && std::fs::rename(&tmp, &f).is_ok()
    }
    fn audit(&self, line: &str) {
        use std::io::Write;
        let Some(d) = &self.0 else { return };
        let f = d.join("summon-audit.log");
        if std::fs::metadata(&f).is_ok_and(|m| m.len() > 256 * 1024) {
            let _ = std::fs::rename(&f, d.join("summon-audit.old.log"));
        }
        if let Ok(mut o) = std::fs::OpenOptions::new()
            .create(true)
            .append(true)
            .open(&f)
        {
            let _ = writeln!(o, "{line}");
        }
    }
}

/// 중계로 온 소환 요청도 같은 서비스가 받게 하는 처리기(중계 엔진이 먼저 만들어져도 괜찮도록 앱 상태를 그때 찾는다).
pub struct LazySummon(pub AppHandle);

impl FrameHandler for LazySummon {
    fn on_frame(
        &self,
        device_id: &str,
        t: lb_core::frame::MsgType,
        f: lb_core::frame::Flags,
        rid: u64,
        m: &lb_core::message::Message,
    ) -> bool {
        match self.0.try_state::<FinApp>() {
            Some(fin) => SummonHandler(fin.summon.clone()).on_frame(device_id, t, f, rid, m),
            None => false,
        }
    }
}

/// 동작 묶음의 OS 일(Windows만 지원). 프로그램은 노트북에서 등록한 경로만, 단축키는 허용 목록의 가상 키만 보낸다.
struct OsMacro;

impl MacroOs for OsMacro {
    fn supported(&self) -> bool {
        lb_os::SUPPORTED
    }
    fn open_url(&self, url: &str) -> Result<(), String> {
        SystemOpener.open(url)
    }
    fn launch(&self, path: &str) -> Result<(), String> {
        let p = Path::new(path);
        if !p.is_absolute() || !p.is_file() {
            return Err("등록된 프로그램 파일을 찾지 못했어요.".into());
        }
        // 인자 없이, 셸을 거치지 않고 실행한다. 앱이 관리자 권한이어도 등록 프로그램은 보통 권한으로 띄운다.
        if lb_os::userproc::spawn_detached(p, &[] as &[&str]) {
            Ok(())
        } else {
            Err("프로그램을 실행하지 못했어요.".to_string())
        }
    }
    #[cfg(windows)]
    fn hotkey(&self, vks: &[u16]) -> bool {
        let mut ok = true;
        for &v in vks {
            ok &= lb_os::key_vk(v, true);
        }
        for &v in vks.iter().rev() {
            ok &= lb_os::key_vk(v, false);
        }
        ok
    }
    #[cfg(not(windows))]
    fn hotkey(&self, _vks: &[u16]) -> bool {
        false
    }
    fn place(&self, exe: &str, title: &str, rect: R) -> Result<bool, String> {
        let Some(w) = lb_os::list_windows().into_iter().find(|w| {
            w.exe.eq_ignore_ascii_case(exe)
                && !w.elevated
                && (title.is_empty() || w.title.contains(title))
        }) else {
            return Ok(false);
        };
        let inside = lb_os::monitors().iter().any(|m| {
            let c = ((rect.l + rect.r) / 2, (rect.t + rect.b) / 2);
            c.0 >= m.work.left && c.0 < m.work.right && c.1 >= m.work.top && c.1 < m.work.bottom
        });
        if !inside {
            return Err("저장된 창 위치가 지금 화면 밖이에요.".into());
        }
        Ok(lb_os::place_window(
            w.id,
            lb_os::Rect {
                left: rect.l,
                top: rect.t,
                right: rect.r,
                bottom: rect.b,
            },
        ))
    }
}

/// 앱 데이터 폴더의 `macros.json`. 임시 파일에 쓴 뒤 바꿔치기한다.
struct MacroFile(PathBuf);

impl MacroStore for MacroFile {
    fn load(&self) -> Option<String> {
        std::fs::read_to_string(&self.0).ok()
    }
    fn save(&self, text: &str) -> bool {
        let tmp = self.0.with_extension("json.tmp");
        let ok = self
            .0
            .parent()
            .is_none_or(|d| std::fs::create_dir_all(d).is_ok())
            && std::fs::write(&tmp, text).is_ok()
            && std::fs::rename(&tmp, &self.0).is_ok();
        if !ok {
            let _ = std::fs::remove_file(&tmp);
        }
        ok
    }
}

struct OsBig {
    quick: Arc<QuickService>,
}

fn save_dir() -> Option<PathBuf> {
    let home = std::env::var_os("USERPROFILE").or_else(|| std::env::var_os("HOME"))?;
    Some(PathBuf::from(home).join("Downloads").join("LinkBridge"))
}

impl BigBackend for OsBig {
    fn enabled(&self) -> bool {
        self.quick.enabled()
    }
    fn dest_dir(&self) -> Option<PathBuf> {
        let d = save_dir()?;
        std::fs::create_dir_all(&d).ok()?;
        Some(d)
    }
    fn free_bytes(&self, dir: &Path) -> Option<u64> {
        lb_os::fin::free_bytes(dir)
    }
}

pub fn new_fin(handle: AppHandle, quick: &Arc<QuickService>, data_dir: Option<PathBuf>) -> FinApp {
    let handle2 = handle.clone();
    let big = BigService::new(
        Arc::new(OsBig {
            quick: quick.clone(),
        }),
        Arc::new(crate::screen::EngineSink(handle.clone())),
    );
    let macros = MacroService::new(
        Arc::new(OsMacro),
        Arc::new(crate::screen::EngineSink(handle)),
    );
    if let Some(d) = &data_dir {
        macros.attach_store(Arc::new(MacroFile(d.join("macros.json"))));
    }
    let summon = SummonService::new(
        Arc::new(SummonFiles(data_dir)),
        Arc::new(SummonSink(handle2)),
    );
    FinApp {
        big,
        macros,
        summon,
    }
}

/// 직접 연결 처리기 목록에 더할 것들(지문 승인 문 포함).
pub fn handlers(
    fin: &FinApp,
    tools_b: &Arc<lb_net::tools_b::ToolsService>,
    quick: &Arc<QuickService>,
) -> Vec<Arc<dyn FrameHandler>> {
    vec![
        crate::tools_b::gate_big(tools_b, Arc::new(BigHandler(fin.big.clone())), quick),
        Arc::new(MacroHandler(fin.macros.clone())),
        Arc::new(SummonHandler(fin.summon.clone())),
    ]
}

fn connected_phone(app: &PairApp) -> Option<String> {
    app.link
        .engine()?
        .status()
        .peers
        .into_iter()
        .find(|p| p.state == LinkState::Connected)
        .map(|p| p.device_id)
}

#[derive(Serialize)]
pub struct FinBigState {
    #[serde(flatten)]
    pub view: BigView,
    pub phone_connected: bool,
}

#[tauri::command]
pub fn fin_big_state(app: tauri::State<PairApp>, fin: tauri::State<FinApp>) -> FinBigState {
    FinBigState {
        view: fin.big.view(),
        phone_connected: connected_phone(&app).is_some(),
    }
}

/// 파일을 폰으로 보내자고 제안한다(폰이 수락해야 전송이 시작된다). 끌어다 놓기와 [파일 고르기]가 함께 쓴다.
/// 해시 계산이 오래 걸릴 수 있어 파일마다 따로 스레드에서 한다. 한 번에 최대 4개.
#[tauri::command]
pub fn fin_push_files(
    app: tauri::State<PairApp>,
    fin: tauri::State<FinApp>,
    paths: Vec<String>,
) -> Result<String, String> {
    let Some(dev) = connected_phone(&app) else {
        return Err("연결된 폰이 없어요. 먼저 폰과 연결해 주세요.".into());
    };
    if paths.is_empty() || paths.len() > 4 {
        return Err("한 번에 1~4개까지 보낼 수 있어요.".into());
    }
    for p in paths {
        let big = fin.big.clone();
        let dev = dev.clone();
        let _ = std::thread::Builder::new()
            .name("lb-push".into())
            .spawn(move || {
                if let Err(e) = big.offer_file(&dev, Path::new(&p)) {
                    big.say(&e);
                }
            });
    }
    Ok("폰에 물어보고 있어요. 폰에서 [받기]를 눌러야 시작돼요.".into())
}

/// 실행 인수의 `--send <파일>`(탐색기 오른쪽 메뉴 "폰으로 보내기").
pub fn send_arg(args: impl IntoIterator<Item = String>) -> Option<String> {
    args.into_iter().skip_while(|a| a != "--send").nth(1)
}

/// 탐색기에서 고른 파일을 폰에 제안한다. 앱을 막 켠 때를 위해 연결을 20초까지 기다리고, 결과는 알림 창으로 알린다.
pub fn send_from_explorer(app: &AppHandle, path: String) {
    let app = app.clone();
    let _ = std::thread::Builder::new()
        .name("lb-push".into())
        .spawn(move || {
            let mut dev = None;
            for _ in 0..40 {
                dev = app.try_state::<PairApp>().and_then(|p| connected_phone(&p));
                if dev.is_some() {
                    break;
                }
                std::thread::sleep(std::time::Duration::from_millis(500));
            }
            let Some(fin) = app.try_state::<FinApp>() else {
                return;
            };
            let say = |text: &str| {
                fin.big.say(text);
                if let Some(p) = app.try_state::<PairApp>() {
                    use lb_net::notify_mirror::NotifyEvents;
                    p.toasts.show(lb_net::notify_mirror::Incoming {
                        device_id: String::new(),
                        app_name: "LinkBridge".into(),
                        title: "폰으로 보내기".into(),
                        text: text.to_string(),
                        app_only: false,
                    });
                }
            };
            let Some(dev) = dev else {
                say("연결된 폰이 없어요. 폰과 연결한 뒤 다시 보내 주세요.");
                return;
            };
            let path = Path::new(&path);
            if let Err(e) = fin.big.check_file(path) {
                say(&e);
                return;
            }
            say("폰에서 [받기]를 눌러 주세요.");
            if let Err(e) = fin.big.offer_file(&dev, path) {
                say(&e);
            }
        });
}

/// 동작 묶음 화면 상태(스위치·등록 프로그램·실행 중인 묶음).
#[derive(Serialize)]
pub struct FinMacroState {
    #[serde(flatten)]
    pub view: MacroView,
    /// 등록 프로그램을 `이름 = 경로` 줄로 보인 것(고치기 편하게).
    pub programs_text: String,
}

#[tauri::command]
pub fn fin_macro_state(fin: tauri::State<FinApp>) -> FinMacroState {
    FinMacroState {
        view: fin.macros.view(),
        programs_text: fin
            .macros
            .programs()
            .iter()
            .map(|(n, p)| format!("{n} = {p}"))
            .collect::<Vec<_>>()
            .join("\n"),
    }
}

/// 켜는 것은 노트북 화면에서만 할 수 있다(폰이 켤 수 없다). 저장하지 않아 앱을 다시 켜면 꺼진다.
#[tauri::command]
pub fn fin_macro_set_enabled(fin: tauri::State<FinApp>, enabled: bool) {
    fin.macros.set_enabled(enabled);
}

/// 비상 정지(노트북 화면 버튼).
#[tauri::command]
pub fn fin_macro_stop(fin: tauri::State<FinApp>) {
    fin.macros.stop();
}

/// `이름 = 실행 파일 전체 경로` 줄들을 등록 프로그램으로 저장한다.
#[tauri::command]
pub fn fin_macro_set_programs(fin: tauri::State<FinApp>, text: String) -> Result<(), String> {
    let list = text
        .lines()
        .filter(|l| !l.trim().is_empty())
        .map(|l| {
            l.split_once('=')
                .map(|(n, p)| (n.trim().to_string(), p.trim().to_string()))
                .ok_or_else(|| "각 줄은 '이름 = 경로' 모양이어야 해요.".to_string())
        })
        .collect::<Result<Vec<_>, _>>()?;
    fin.macros.set_programs(list)
}

/// 잊은 파일 소환 화면 상태. 키 값은 보이지 않고 기기 이름만 보인다.
#[derive(Serialize)]
pub struct FinSummonState {
    #[serde(flatten)]
    pub view: SummonView,
    pub roots_text: String,
}

#[tauri::command]
pub fn fin_summon_state(fin: tauri::State<FinApp>) -> FinSummonState {
    let view = fin.summon.view();
    FinSummonState {
        roots_text: view.roots.join("\n"),
        view,
    }
}

#[tauri::command]
pub fn fin_summon_set_enabled(fin: tauri::State<FinApp>, enabled: bool) {
    fin.summon.set_enabled(enabled);
}

/// 허용 폴더(한 줄에 하나). 너무 넓거나 시스템·비밀 폴더면 거절한다.
#[tauri::command]
pub fn fin_summon_set_roots(
    fin: tauri::State<FinApp>,
    text: String,
) -> Result<Vec<String>, String> {
    let list: Vec<String> = text.lines().map(|l| l.trim().to_string()).collect();
    fin.summon.set_roots(&list)
}

/// [폰 등록 시작]: 2분 동안만 폰이 공개 키를 등록할 수 있다.
#[tauri::command]
pub fn fin_summon_open_enroll(fin: tauri::State<FinApp>) -> Result<(), String> {
    fin.summon.open_enroll()
}

#[tauri::command]
pub fn fin_summon_revoke(fin: tauri::State<FinApp>, device: String) {
    fin.summon.revoke(&device);
}
