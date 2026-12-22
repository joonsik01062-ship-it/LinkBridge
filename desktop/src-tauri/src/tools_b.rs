//! 제작팀 B "노트북 지킴이·상태"의 노트북 쪽 연결부. 로직은 `lb-net::tools_b`, OS 호출은 `lb-os`(Windows만).
//! 허용 스위치는 8개(지킴이·끝나면 알림·느린 노트북 진단·진단 종료·배터리 상태·배터리 구조대·집중 모드·지문 열쇠)이고 모두 기본 꺼짐이다.
//! 다운로드 폴더 감시·집중 모드·지문 열쇠는 Windows가 아니어도 동작하고, 나머지는 Windows 전용이다(맥은 미구현).
use lb_net::link::{FrameHandler, LinkState};
use lb_net::screen_source::Sink;
use lb_net::tab_bridge::TabBridge;
use lb_net::tools_b::{
    Allow, ApprovalAction, FileEntry, GatedHandler, Outcome, Power, ProcSample, ToolsHandler,
    ToolsOs, ToolsService, ToolsStore, ToolsUi, ToolsView,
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
    fn local_minute(&self) -> Option<u16> {
        lb_os::local_time().map(|t| u16::from(t.hour) * 60 + u16::from(t.minute))
    }
    fn cpu_times(&self) -> Option<(u64, u64)> {
        lb_os::cpu_times().map(|c| (c.idle, c.total))
    }
    fn toast_supported(&self) -> bool {
        lb_os::TOAST_SUPPORTED
    }
    fn toast_read(&self) -> Option<Option<u32>> {
        lb_os::toast_read()
    }
    fn toast_write(&self, v: Option<u32>) -> bool {
        lb_os::toast_write(v)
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

/// 앱 데이터 폴더의 작은 파일 저장소(조건 예약 목록, 집중 중 알림 설정의 원래 값). 비밀은 넣지 않는다.
/// 파일은 임시 파일에 쓴 뒤 바꿔치기로 저장해 중간에 꺼져도 반쯤 쓴 파일이 남지 않는다.
struct FileStore {
    dir: PathBuf,
}

impl FileStore {
    fn path(&self, key: &str) -> Option<PathBuf> {
        key.chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '_')
            .then(|| self.dir.join(format!("tools_b_{key}.json")))
    }
}

impl ToolsStore for FileStore {
    fn load(&self, key: &str) -> Option<String> {
        std::fs::read_to_string(self.path(key)?).ok()
    }
    fn save(&self, key: &str, text: Option<&str>) -> bool {
        let Some(p) = self.path(key) else {
            return false;
        };
        match text {
            None => !p.exists() || std::fs::remove_file(&p).is_ok(),
            Some(t) => {
                let tmp = p.with_extension("json.tmp");
                let ok = std::fs::create_dir_all(&self.dir).is_ok()
                    && std::fs::write(&tmp, t).is_ok()
                    && std::fs::rename(&tmp, &p).is_ok();
                if !ok {
                    let _ = std::fs::remove_file(&tmp);
                }
                ok
            }
        }
    }
}

/// 서비스를 만들고 0.25초 주기 일을 도는 스레드를 켠다. `data_dir`이 있으면 조건 예약을 저장·복원하고,
/// 지난번 비정상 종료로 되돌리지 못한 운영체제 알림 설정이 있으면 지금 되돌린다.
pub fn start(
    handle: AppHandle,
    allow: Allow,
    bridge: Option<TabBridge>,
    data_dir: Option<PathBuf>,
) -> Arc<ToolsService> {
    let svc = ToolsService::new(
        Arc::new(OsTools { bridge }),
        Arc::new(EngineSink(handle.clone())) as Arc<dyn Sink>,
        Arc::new(AppUi(handle.clone())),
        allow,
    );
    if let Some(dir) = data_dir {
        svc.attach_store(Arc::new(FileStore { dir }));
    }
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

/// 폰이 보낸 글·서명 받기(빠른 전달) 앞의 지문 승인 문. 이 동작을 "승인 필요"로 고르지 않았으면 그대로 통과한다.
pub fn gate_quick(
    s: &Arc<ToolsService>,
    inner: Arc<dyn FrameHandler>,
    q: &Arc<lb_net::quick::QuickService>,
) -> Arc<dyn FrameHandler> {
    let q = q.clone();
    Arc::new(GatedHandler::new(
        s.clone(),
        inner,
        ApprovalAction::QuickReceive,
        &[lb_core::frame::MsgType::QuickSend],
        Box::new(move || q.enabled()),
    ))
}

/// 큰 파일 받기(BIG_REQ) 앞의 지문 승인 문. 빠른 전달과 같은 "승인 필요" 선택을 따른다(`big_begin`에서 한 번만 묻는다).
pub fn gate_big(
    s: &Arc<ToolsService>,
    inner: Arc<dyn FrameHandler>,
    q: &Arc<lb_net::quick::QuickService>,
) -> Arc<dyn FrameHandler> {
    let q = q.clone();
    Arc::new(GatedHandler::new(
        s.clone(),
        inner,
        ApprovalAction::QuickReceive,
        &[lb_core::frame::MsgType::BigReq],
        Box::new(move || q.enabled()),
    ))
}

/// 안전 금고 복원 앞의 지문 승인 문.
pub fn gate_vault(
    s: &Arc<ToolsService>,
    inner: Arc<dyn FrameHandler>,
    v: &Arc<lb_net::vault::VaultService>,
) -> Arc<dyn FrameHandler> {
    let v = v.clone();
    Arc::new(GatedHandler::new(
        s.clone(),
        inner,
        ApprovalAction::VaultRestore,
        &[
            lb_core::frame::MsgType::VaultRestore,
            lb_core::frame::MsgType::VaultAdmin,
        ],
        Box::new(move || v.enabled()),
    ))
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
            "disabled" => "지문으로 승인 허용을 먼저 켜 주세요.".to_string(),
            "too_many" => "대기 중인 요청이 너무 많아요.".to_string(),
            _ => "폰에 요청을 보내지 못했어요.".to_string(),
        })
}

#[tauri::command]
pub fn tools_b_approval_cancel(app: tauri::State<PairApp>, id: String) -> bool {
    app.tools_b.cancel_approval(&id)
}

/// 통합 입력 시작 앞의 지문 승인 문. "승인 필요"로 고르지 않았으면 바로 `start`를 부른다. 골랐으면 폰 승인을 기다렸다가 **승인됐을 때만** `start`를 부른다
/// (이때 반환 `Err`는 "기다리는 중" 안내 또는 실행하지 않는 이유이고, 승인 뒤 시작 실패는 "최근 동작"에 남긴다).
pub fn gate_uni_start(
    svc: &Arc<ToolsService>,
    device: &str,
    start: impl FnOnce() -> Result<(), String> + Send + 'static,
) -> Result<(), String> {
    if !svc.allow().needs(ApprovalAction::UniStart) {
        return start();
    }
    let s2 = svc.clone();
    match svc.try_require(
        device,
        ApprovalAction::UniStart,
        "노트북 키보드·마우스로 폰 조종 시작",
        Box::new(move |o| {
            if o == Outcome::Approved {
                if let Err(e) = start() {
                    s2.log_line(&format!("통합 입력을 시작하지 못했어요: {e}"));
                }
            }
        }),
    ) {
        Ok(_) => Err("폰에서 지문으로 승인하면 시작돼요. 30초 안에 폰을 확인하세요.".to_string()),
        Err((Outcome::Approved, done)) => {
            done(Outcome::Approved);
            Ok(())
        }
        Err((o, _)) => Err(o.text().to_string()),
    }
}
