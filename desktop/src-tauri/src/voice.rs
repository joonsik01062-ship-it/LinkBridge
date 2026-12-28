//! 말로 조작의 노트북 쪽 연결부: 허용 스위치(처음엔 꺼짐)와 서비스 만들기. 로직은 `lb-net::voice`, 윈도 일은 `lb-os::voice_os`.
use lb_net::link::FrameHandler;
use lb_net::tab_bridge::TabBridge;
use lb_net::voice::{VoiceHandler, VoiceService};
use lb_net::voice_real::RealOs;
use std::sync::Arc;
use tauri::{AppHandle, Manager};

use crate::PairApp;

pub fn new_service(
    handle: AppHandle,
    enabled: bool,
    bridge: Option<TabBridge>,
) -> Arc<VoiceService> {
    let h = handle.clone();
    // 연결이 끊기면(짝 해제 포함) 하던 것과 예약된 끄기를 멈춘다.
    let linked = move |id: &str| {
        h.try_state::<PairApp>()
            .and_then(|p| p.link.engine())
            .is_some_and(|e| e.is_connected(id))
    };
    VoiceService::new(
        Arc::new(RealOs::new(bridge)),
        Arc::new(crate::screen::EngineSink(handle)),
        enabled,
        Box::new(linked),
    )
}

pub fn handler(s: &Arc<VoiceService>) -> Arc<dyn FrameHandler> {
    Arc::new(VoiceHandler(s.clone()))
}

#[derive(serde::Serialize)]
pub struct VoiceView {
    enabled: bool,
    supported: bool,
}

#[tauri::command]
pub fn voice_state(app: tauri::State<PairApp>) -> VoiceView {
    VoiceView {
        enabled: app.voice.enabled(),
        supported: app.voice.supported(),
    }
}

/// 끄면 하던 것과 예약된 끄기도 멈춘다.
#[tauri::command]
pub fn voice_set_enabled(app: tauri::State<PairApp>, enabled: bool) {
    app.voice.set_enabled(enabled);
    app.link.update_settings(|s| s.voice_enabled = enabled);
}
