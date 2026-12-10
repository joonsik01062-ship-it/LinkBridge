//! 노트북이 폰 화면을 보며 조종하는 창(5단계 방향 ②). 로직은 `lb-net::screen_viewer`, 여기서는 창과 화면(JS)을 잇는다.
//! 영상은 JS가 `viewer_frame`으로 가져간다(번호가 바뀐 장만). 입력은 `viewer_input`.
use lb_net::link::LinkState;
use lb_net::screen_viewer::{ScreenViewerService, ViewerEvents};
use serde::Serialize;
use serde_json::Value;
use std::sync::{Arc, Mutex, MutexGuard};
use tauri::{AppHandle, Manager, WebviewUrl, WebviewWindowBuilder, WindowEvent};

use crate::screen::EngineSink;
use crate::PairApp;

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

#[derive(Default, Clone, Serialize)]
pub struct Info {
    accepted: bool,
    width: u32,
    height: u32,
    control: bool,
    ended: Option<String>,
}

#[derive(Default)]
pub struct Shared {
    frame: Mutex<(u64, Vec<u8>)>,
    info: Mutex<Info>,
}

impl ViewerEvents for Shared {
    fn accepted(&self, width: u32, height: u32, control: bool) {
        let mut i = lock(&self.info);
        i.accepted = true;
        i.width = width;
        i.height = height;
        i.control = control;
    }
    fn frame(&self, jpeg: &[u8]) {
        let mut f = lock(&self.frame);
        f.0 += 1;
        f.1.clear();
        f.1.extend_from_slice(jpeg);
    }
    fn ended(&self, reason: &str) {
        lock(&self.info).ended = Some(reason.to_string());
    }
}

pub struct Viewer {
    pub svc: Arc<ScreenViewerService>,
    shared: Arc<Shared>,
}

pub fn new(handle: AppHandle) -> Viewer {
    let shared = Arc::new(Shared::default());
    let svc = ScreenViewerService::new(Arc::new(EngineSink(handle)), shared.clone());
    Viewer { svc, shared }
}

#[derive(Serialize)]
pub struct PeerOpt {
    device_id: String,
    name: String,
}

/// 지금 같은 Wi-Fi로 직접 연결된 폰들.
#[tauri::command]
pub async fn viewer_peers(app: tauri::State<'_, PairApp>) -> Result<Vec<PeerOpt>, String> {
    Ok(app
        .link
        .engine()
        .map(|e| {
            e.status()
                .peers
                .into_iter()
                .filter(|p| p.state == LinkState::Connected)
                .map(|p| PeerOpt {
                    device_id: p.device_id,
                    name: p.name,
                })
                .collect()
        })
        .unwrap_or_default())
}

// 창 만들기는 동기 명령(메인 스레드)에서 하면 Windows에서 멈출 수 있어 async로 둔다.
#[tauri::command]
pub async fn viewer_start(
    app: tauri::State<'_, PairApp>,
    handle: AppHandle,
    device_id: String,
) -> Result<(), String> {
    if let Some(w) = handle.get_webview_window("viewer") {
        let _ = w.set_focus();
        return Err("busy".into());
    }
    if app.screen.view().active {
        return Err("busy_other".into());
    }
    if !app
        .link
        .engine()
        .is_some_and(|e| e.is_connected(&device_id))
    {
        return Err("not_connected".into());
    }
    *lock(&app.viewer.shared.info) = Info::default();
    *lock(&app.viewer.shared.frame) = (0, Vec::new());
    app.viewer.svc.start(&device_id, true)?;
    let win = WebviewWindowBuilder::new(&handle, "viewer", WebviewUrl::App("viewer.html".into()))
        .title("폰 화면 — LinkBridge")
        .inner_size(420.0, 860.0)
        .min_inner_size(240.0, 320.0)
        .build();
    match win {
        Ok(w) => {
            let svc = app.viewer.svc.clone();
            w.on_window_event(move |e| {
                if matches!(e, WindowEvent::Destroyed) {
                    svc.stop("user");
                }
            });
            Ok(())
        }
        Err(_) => {
            app.viewer.svc.stop("user");
            Err("error".into())
        }
    }
}

#[derive(Serialize)]
pub struct ViewerState {
    active: bool,
    /// 지금까지 받은 영상 장 수(진단용).
    frames: u64,
    /// 마지막으로 받은 영상 크기(바이트, 진단용).
    last_bytes: usize,
    /// 이 프로그램을 만든 커밋(앞 7자리, CI 빌드만). 어느 빌드가 돌고 있는지 확인용.
    build: &'static str,
    #[serde(flatten)]
    info: Info,
}

#[tauri::command]
pub async fn viewer_state(app: tauri::State<'_, PairApp>) -> Result<ViewerState, String> {
    let v = app.viewer.svc.view();
    // 연결이 끊겼는데 알림을 못 받은 경우를 여기서 잡는다.
    if let Some(id) = v.device_id.as_deref() {
        if !app.link.engine().is_some_and(|e| e.is_connected(id)) {
            app.viewer.svc.device_gone(id);
        }
    }
    let v = app.viewer.svc.view();
    Ok(ViewerState {
        active: v.active,
        frames: v.frames,
        last_bytes: lock(&app.viewer.shared.frame).1.len(),
        build: match option_env!("GITHUB_SHA") {
            Some(s) if s.len() >= 7 => &s[..7],
            _ => "local",
        },
        info: lock(&app.viewer.shared.info).clone(),
    })
}

/// 번호(`last`)보다 새 영상이 있으면 앞 8바이트 번호(BE) + JPEG, 없으면 빈 응답.
#[tauri::command]
pub async fn viewer_frame(app: tauri::State<'_, PairApp>, last: u64) -> Result<String, String> {
    use base64::Engine;
    // 잠금은 복사하는 동안만 잡는다(base64 변환 중에 영상 받기를 막지 않는다).
    let (seq, bytes) = {
        let f = lock(&app.viewer.shared.frame);
        if f.0 <= last || f.1.is_empty() {
            return Ok(String::new());
        }
        (f.0, f.1.clone())
    };
    // 이진 응답 대신 글자(base64)로 넘긴다: 어떤 환경에서도 같은 모양으로 오고 화면 쪽에서 바로 풀 수 있다.
    Ok(format!(
        "{}:{}",
        seq,
        base64::engine::general_purpose::STANDARD.encode(&bytes)
    ))
}

#[tauri::command]
pub async fn viewer_input(
    app: tauri::State<'_, PairApp>,
    events: Vec<Value>,
) -> Result<(), String> {
    app.viewer.svc.send_input(events);
    Ok(())
}

#[tauri::command]
pub async fn viewer_stop(app: tauri::State<'_, PairApp>, handle: AppHandle) -> Result<(), String> {
    app.viewer.svc.stop("user");
    if let Some(w) = handle.get_webview_window("viewer") {
        let _ = w.close();
    }
    Ok(())
}
