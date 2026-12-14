//! 제작팀 B "노트북 지킴이·상태"의 노트북 쪽 연결부. 로직은 `lb-net::tools_b`, OS 호출은 `lb-os`(Windows만).
//! 허용 스위치는 8개(지킴이·끝나면 알림·느린 노트북 진단·진단 종료·배터리 상태·배터리 구조대·집중 모드·지문 열쇠)이고 모두 기본 꺼짐이다.
//! 다운로드 폴더 감시·집중 모드·지문 열쇠는 Windows가 아니어도 동작하고, 나머지는 Windows 전용이다(맥은 미구현).
use lb_net::link::{FrameHandler, LinkState};
use lb_net::screen_source::Sink;
use lb_net::tab_bridge::TabBridge;
use lb_net::tools_b::{
    Allow, FileEntry, Power, ProcSample, ToolsHandler, ToolsOs, ToolsService, ToolsUi, ToolsView,
};
use serde::Serialize;
use serde_json::json;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Duration, Instant};
use tauri::{AppHandle, Manager};

use crate::screen::EngineSink;
use crate::PairApp;

struct OsTools {
    bridge: Option<TabBridge>,
}

/// 다운로드 폴더(기본 위치만: 사용자 폴더 밑 `Downloads`). 위치를 옮겨 둔 경우는 찾지 못할 수 있다.
fn downloads_dir() -> Option<PathBuf> {
    let home = if cfg!(windows) {
        std::env::var_os("USERPROFILE")
    } else {
        std::env::var_os("HOME")
    }?;
    let p = PathBuf::from(home).join("Downloads");
    p.is_dir().then_some(p)
}

impl ToolsOs for OsTools {
    fn supported(&self) -> bool {
        lb_os::SUPPORTED
    }
    fn cursor(&self) -> Option<(i32, i32)> {
        lb_os::probe().map(|p| (p.cursor_x, p.cursor_y))
    }
    fn power(&self) -> Option<Power> {
        lb_os::power_status().map(|p| Power {
            percent: p.percent,
            ac: p.ac,
            charging: p.charging,
        })
    }
    fn lock_screen(&self) -> bool {
        lb_os::lock_workstation()
    }
    fn processes(&self) -> Vec<ProcSample> {
        lb_os::list_processes()
            .into_iter()
            .map(|p| ProcSample {
                pid: p.pid,
                name: p.name,
                mem_kb: p.mem_kb,
                cpu_100ns: p.cpu_100ns,
            })
            .collect()
    }
    fn close_windows(&self, pid: u32) -> usize {
        lb_os::close_process_windows(pid)
    }
    fn terminate(&self, pid: u32) -> bool {
        lb_os::terminate_process(pid)
    }
    #[cfg(windows)]
    fn clipboard(&self) -> Option<String> {
        lb_os::clipboard_text()
    }
    #[cfg(not(windows))]
    fn clipboard(&self) -> Option<String> {
        None
    }
    fn browser_titles(&self) -> Vec<String> {
        lb_os::list_windows()
            .into_iter()
            .filter(|w| lb_os::is_browser_exe(&w.exe))
            .map(|w| w.title)
            .collect()
    }
    fn tabs(&self) -> Vec<(String, String)> {
        let Some(b) = &self.bridge else {
            return Vec::new();
        };
        let Ok(r) = b.request(json!({"cmd": "tabs", "args": {}}), Duration::from_secs(3)) else {
            return Vec::new();
        };
        let tabs = lb_net::web_control::sanitize_tabs(&r["data"]);
        tabs.as_array()
            .map(|a| {
                a.iter()
                    .map(|t| {
                        let s = |k: &str| t[k].as_str().unwrap_or("").to_string();
                        (s("title"), format!("{}{}", s("host"), s("path")))
                    })
                    .collect()
            })
            .unwrap_or_default()
    }
    fn downloads(&self) -> Option<Vec<FileEntry>> {
        let dir = downloads_dir()?;
        let mut out = Vec::new();
        for e in std::fs::read_dir(dir).ok()?.flatten().take(5000) {
            let Ok(md) = e.metadata() else { continue };
            if !md.is_file() {
                continue;
            }
            let mtime_ms = md
                .modified()
                .ok()
                .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                .map_or(0, |d| d.as_millis() as u64);
            out.push(FileEntry {
                name: e.file_name().to_string_lossy().into_owned(),
                len: md.len(),
                mtime_ms,
            });
        }
        Some(out)
    }
    fn self_pid(&self) -> u32 {
        std::process::id()
    }
    fn cpu_count(&self) -> u32 {
        std::thread::available_parallelism().map_or(1, |n| n.get() as u32)
    }
}

struct AppUi(AppHandle);

impl ToolsUi for AppUi {
    fn log(&self, _text: &str) {
        // 서비스가 최근 동작 목록을 직접 들고 있어 화면이 읽어 간다.
    }
    fn attention(&self) {
        crate::show_main(&self.0);
    }
    fn mirror_paused(&self, paused: bool) {
        if let Some(p) = self.0.try_state::<PairApp>() {
            p.notify.set_paused(paused);
        }
    }
}

/// 서비스를 만들고 0.25초 주기 일을 도는 스레드를 켠다.
pub fn start(handle: AppHandle, allow: Allow, bridge: Option<TabBridge>) -> Arc<ToolsService> {
    let svc = ToolsService::new(
        Arc::new(OsTools { bridge }),
        Arc::new(EngineSink(handle.clone())) as Arc<dyn Sink>,
        Arc::new(AppUi(handle.clone())),
        allow,
    );
    let s = svc.clone();
    let _ = std::thread::Builder::new()
        .name("lb-tools-b".into())
        .spawn(move || loop {
            std::thread::sleep(Duration::from_millis(250));
            if let Some(p) = handle.try_state::<PairApp>() {
                if p.link.quitting.load(std::sync::atomic::Ordering::SeqCst) {
                    return;
                }
            }
            s.tick(Instant::now());
        });
    svc
}

pub fn handler(s: &Arc<ToolsService>) -> Arc<dyn FrameHandler> {
    Arc::new(ToolsHandler(s.clone()))
}

#[derive(Serialize)]
pub struct ToolsBState {
    #[serde(flatten)]
    pub view: ToolsView,
    /// 승인 시험을 보낼 수 있는 연결된 폰이 있는가.
    pub phone_connected: bool,
    pub downloads_folder: bool,
}

#[tauri::command]
pub fn tools_b_state(app: tauri::State<PairApp>) -> ToolsBState {
    let phone_connected = connected_phone(&app).is_some();
    ToolsBState {
        view: app.tools_b.view(),
        phone_connected,
        downloads_folder: downloads_dir().is_some(),
    }
}

/// 허용 스위치 하나를 켜고 끈다(설정 파일에도 저장).
#[tauri::command]
pub fn tools_b_set(app: tauri::State<PairApp>, name: String, on: bool) -> Result<(), String> {
    if !app.tools_b.set_allow(&name, on) {
        return Err("알 수 없는 항목이에요.".into());
    }
    let a = app.tools_b.allow();
    app.link.update_settings(|s| s.tools_b = a);
    Ok(())
}

/// 집중 모드를 노트북에서 끝낸다(긴급 해제).
#[tauri::command]
pub fn tools_b_focus_end(app: tauri::State<PairApp>) -> bool {
    app.tools_b.focus_end()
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

/// 폰에 시험 승인 요청을 보낸다. 승인되면 노트북 화면에 기록만 남긴다(다른 동작은 하지 않는다).
#[tauri::command]
pub fn tools_b_approval_test(app: tauri::State<PairApp>) -> Result<String, String> {
    let Some(dev) = connected_phone(&app) else {
        return Err("연결된 폰이 없어요.".into());
    };
    app.tools_b
        .request_approval(
            &dev,
            "승인 시험",
            "노트북이 보낸 시험 요청이에요. 지문으로 승인하거나 거절해 보세요.",
            None,
        )
        .map_err(|e| match e {
            "disabled" => "지문 열쇠 허용을 먼저 켜 주세요.".to_string(),
            "too_many" => "대기 중인 요청이 너무 많아요.".to_string(),
            _ => "폰에 요청을 보내지 못했어요.".to_string(),
        })
}

#[tauri::command]
pub fn tools_b_approval_cancel(app: tauri::State<PairApp>, id: String) -> bool {
    app.tools_b.cancel_approval(&id)
}
