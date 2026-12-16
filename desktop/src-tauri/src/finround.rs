//! 완성 라운드(제작팀 R)의 노트북 앱 쪽 연결부: 큰 파일 전송·폰으로 보내기, (이후 항목) 금고 관리·동작 묶음·잊은 파일 소환.
//! 로직은 모두 `lb-net`(`bigxfer` 등)에 있고 여기는 서비스 생성·설정·화면 명령·OS 일만 한다.
//! 상태는 기존 `PairApp`을 건드리지 않으려고 별도 `FinApp`으로 `app.manage`한다.
use lb_net::bigxfer::{BigBackend, BigHandler, BigService, BigView};
use lb_net::capsule::R;
use lb_net::link::{FrameHandler, LinkState};
use lb_net::macro_safe::{MacroHandler, MacroOs, MacroService, MacroStore, MacroView};
use lb_net::page_handoff::{Opener, SystemOpener};
use lb_net::quick::QuickService;
use serde::Serialize;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use tauri::AppHandle;

use crate::PairApp;

pub struct FinApp {
    pub big: Arc<BigService>,
    pub macros: Arc<MacroService>,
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
        // 인자 없이, 셸을 거치지 않고 실행한다.
        std::process::Command::new(p)
            .stdin(std::process::Stdio::null())
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null())
            .spawn()
            .map(|mut c| {
                let _ = std::thread::Builder::new()
                    .name("lb-macro-wait".into())
                    .spawn(move || {
                        let _ = c.wait();
                    });
            })
            .map_err(|_| "프로그램을 실행하지 못했어요.".to_string())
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
    FinApp { big, macros }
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
