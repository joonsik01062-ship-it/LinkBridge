//! 작업 바통·작업 타임캡슐·동작 녹화의 노트북 쪽 연결부. 로직은 `lb-net::capsule`, 창·주소 읽기는 `lb-os`(Windows만; 다른 OS는 `supported()`가 거짓이라 기능이 광고되지 않는다).
use lb_net::capsule::{
    CapsuleHandler, CapsuleOs, CapsuleService, CapsuleSettings, CapsuleStore, WinSnap, R,
};
use lb_net::link::FrameHandler;
use lb_net::page_handoff::{Opener, SystemOpener};
use lb_net::tab_bridge::TabBridge;
use serde_json::json;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;
use tauri::AppHandle;

use crate::PairApp;

struct OsCapsule {
    bridge: Option<TabBridge>,
    handle: AppHandle,
}

fn r(x: lb_os::Rect) -> R {
    R {
        l: x.left,
        t: x.top,
        r: x.right,
        b: x.bottom,
    }
}

impl CapsuleOs for OsCapsule {
    fn supported(&self) -> bool {
        lb_os::SUPPORTED
    }
    fn attention(&self) {
        // 사이트 열기 확인은 창에서 받으므로, 트레이에 숨어 있으면 꺼내 보여 준다.
        crate::show_main(&self.handle);
    }
    fn windows(&self) -> Vec<WinSnap> {
        lb_os::list_windows()
            .into_iter()
            .map(|w| WinSnap {
                id: w.id,
                title: w.title,
                exe: w.exe,
                rect: r(w.rect),
                minimized: w.minimized,
                elevated: w.elevated,
            })
            .collect()
    }
    fn monitors(&self) -> Vec<R> {
        lb_os::monitors().into_iter().map(|m| r(m.work)).collect()
    }
    fn tabs(&self) -> Option<Vec<(String, String)>> {
        let b = self.bridge.as_ref()?;
        let resp = b
            .request(json!({"cmd": "tabs", "args": {}}), Duration::from_secs(3))
            .ok()?;
        let tabs = lb_net::web_control::sanitize_tabs(&resp["data"]);
        Some(
            tabs.as_array()?
                .iter()
                .map(|t| {
                    let s = |k: &str| t[k].as_str().unwrap_or("").to_string();
                    (s("title"), format!("{}{}", s("host"), s("path")))
                })
                .collect(),
        )
    }
    fn open_url(&self, url: &str) -> Result<(), String> {
        SystemOpener.open(url)
    }
    fn place(&self, id: u64, rect: R) -> bool {
        lb_os::place_window(
            id,
            lb_os::Rect {
                left: rect.l,
                top: rect.t,
                right: rect.r,
                bottom: rect.b,
            },
        )
    }
}

/// 소유자만 읽고 쓰게(가능한 OS에서) 파일을 쓴다. Windows는 사용자 폴더(AppData)의 기본 접근 권한을 따른다.
fn write_private(p: &std::path::Path, text: &str) -> std::io::Result<()> {
    use std::io::Write;
    let mut o = std::fs::OpenOptions::new();
    o.write(true).create(true).truncate(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        o.mode(0o600);
    }
    let mut f = o.open(p)?;
    f.write_all(text.as_bytes())?;
    f.sync_all()
}

/// 앱 데이터 폴더의 한 파일(`capsules.json`). 임시 파일에 쓴 뒤 바꿔치기해 중간에 꺼져도 깨지지 않는다.
struct FileStore(PathBuf);

impl CapsuleStore for FileStore {
    fn load(&self) -> Option<String> {
        std::fs::read_to_string(&self.0).ok()
    }
    fn save(&self, text: &str) -> bool {
        let tmp = self.0.with_extension("json.tmp");
        let ok = self
            .0
            .parent()
            .is_none_or(|d| std::fs::create_dir_all(d).is_ok())
            && write_private(&tmp, text).is_ok()
            && std::fs::rename(&tmp, &self.0).is_ok();
        if !ok {
            let _ = std::fs::remove_file(&tmp);
        }
        ok
    }
}

pub fn new_service(
    handle: AppHandle,
    settings: CapsuleSettings,
    bridge: Option<TabBridge>,
    data_dir: Option<PathBuf>,
) -> Arc<CapsuleService> {
    let svc = CapsuleService::new(
        Arc::new(OsCapsule {
            bridge,
            handle: handle.clone(),
        }),
        Arc::new(crate::screen::EngineSink(handle)),
        settings,
    );
    if let Some(d) = data_dir {
        svc.attach_store(Arc::new(FileStore(d.join("capsules.json"))));
    }
    svc
}

pub fn handler(s: &Arc<CapsuleService>) -> Arc<dyn FrameHandler> {
    Arc::new(CapsuleHandler(s.clone()))
}

#[tauri::command]
pub fn capsule_state(app: tauri::State<PairApp>) -> serde_json::Value {
    app.capsule.view()
}

#[tauri::command]
pub fn capsule_set_enabled(app: tauri::State<PairApp>, enabled: bool) {
    app.capsule.set_enabled(enabled);
    app.link.update_settings(|s| s.capsule.enabled = enabled);
}

/// 제외 앱 목록(쉼표·줄바꿈으로 구분한 실행 파일 이름).
#[tauri::command]
pub fn capsule_set_exclude(app: tauri::State<PairApp>, text: String) -> Vec<String> {
    let list = lb_net::capsule::normalize_exclude(&text);
    app.capsule.set_exclude(list.clone());
    app.link
        .update_settings(|s| s.capsule.exclude = list.clone());
    list
}

/// 노트북 화면의 [복원 정지].
#[tauri::command]
pub fn capsule_stop(app: tauri::State<PairApp>) {
    app.capsule.stop();
}

/// 노트북 화면의 복원 확인 창 답(열 사이트 목록을 보고 허락/거절).
#[tauri::command]
pub fn capsule_confirm(app: tauri::State<PairApp>, allow: bool) -> bool {
    app.capsule.confirm_open(allow)
}
