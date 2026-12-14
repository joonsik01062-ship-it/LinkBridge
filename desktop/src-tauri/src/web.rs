//! 폰이 노트북 브라우저 "안쪽"을 조작(웹 조작). 로직은 `lb-net::web_control`, 여기는 서비스 생성·설정 저장·화면 명령.
//! 스위치는 기본 꺼짐. 확장과 앱이 쓰는 설치 토큰(`web_token`)은 처음 한 번 만들어 설정 파일에 저장하고, 화면에서 복사해 확장 옵션에 붙여 넣는다.
use lb_net::tab_bridge::{new_token, TabBridge};
use lb_net::web_control::{NoBridge, WebBridge, WebControlHandler, WebControlService};
use serde::Serialize;
use std::sync::Arc;
use tauri::AppHandle;

use crate::PairApp;

/// 서비스를 만든다. 토큰이 없으면(처음 실행) 새로 만들어 `save_token`으로 저장하고, 로컬 다리에 알린다.
pub fn new_service(
    handle: AppHandle,
    enabled: bool,
    bridge: Option<TabBridge>,
    token: &str,
    save_token: impl FnOnce(&str),
) -> Arc<WebControlService> {
    let mut token = token.to_string();
    if token.len() < 16 {
        if let Some(t) = new_token() {
            save_token(&t);
            token = t;
        }
    }
    let svc_bridge: Arc<dyn WebBridge> = match bridge {
        Some(b) => {
            b.set_token(&token);
            Arc::new(b)
        }
        None => Arc::new(NoBridge),
    };
    WebControlService::new(
        svc_bridge,
        Arc::new(crate::screen::EngineSink(handle)),
        enabled,
    )
}

/// 직접 연결 처리기(연결 스레드를 막지 않는다).
pub fn handler(s: &Arc<WebControlService>) -> Arc<dyn lb_net::link::FrameHandler> {
    Arc::new(WebControlHandler(s.clone()))
}

#[derive(Serialize)]
pub struct WebState {
    pub supported: bool,
    pub bridge_ok: bool,
    pub enabled: bool,
    pub extension_connected: bool,
    pub handled: u64,
    pub last: String,
}

#[tauri::command]
pub fn web_state(app: tauri::State<PairApp>) -> WebState {
    let v = app.web.view();
    WebState {
        supported: lb_os::SUPPORTED,
        bridge_ok: app.edge.bridge.is_some(),
        enabled: v.enabled,
        extension_connected: v.extension_connected,
        handled: v.handled,
        last: v.last,
    }
}

#[tauri::command]
pub fn web_set_enabled(app: tauri::State<PairApp>, enabled: bool) {
    app.web.set_enabled(enabled);
    app.link.update_settings(|s| s.web_enabled = enabled);
}

/// 확장 옵션에 붙여 넣을 설치 토큰.
#[tauri::command]
pub fn web_token(app: tauri::State<PairApp>) -> String {
    app.link.settings().web_token
}

/// 토큰을 새로 만든다(예전 토큰을 쓰던 확장은 연결이 끊긴다). 새 토큰을 돌려준다.
#[tauri::command]
pub fn web_new_token(app: tauri::State<PairApp>) -> Result<String, String> {
    let t = new_token().ok_or("이 컴퓨터에서 무작위 값을 만들지 못했어요.")?;
    if let Some(b) = &app.edge.bridge {
        b.set_token(&t);
    }
    app.link.update_settings(|s| s.web_token = t.clone());
    Ok(t)
}
