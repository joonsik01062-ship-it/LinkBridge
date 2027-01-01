//! 통합 입력(노트북 키보드·마우스로 폰 조작): 로직은 `lb-net::uni`, 여기는 운영체제 연결·설정 저장·화면 명령.
//! 스위치는 기본 꺼짐. 가로채기는 `lb-os::grab`(임대·긴급 단축키 Ctrl+Alt+Shift+F12)로만 한다.
use lb_net::link::LinkState;
use lb_net::uni::layout::{Bounds, Side};
use lb_net::uni::{GrabCtl, UniOs, UniService, UniView};
use lb_os::grab::{grab_start, Chord, GrabConfig, GrabEvent};
use serde::Serialize;
use std::sync::mpsc::SyncSender;
use std::sync::Arc;
use tauri::{Manager, PhysicalPosition, WebviewUrl, WebviewWindowBuilder};

use crate::PairApp;

struct RealCtl(lb_os::grab::GrabHandle);

impl GrabCtl for RealCtl {
    fn renew(&self) -> bool {
        self.0.renew_lease()
    }
    fn release(&self) {
        self.0.release();
    }
}

/// 실제 운영체제(Windows만 동작, 그 밖에는 `supported()`가 거짓).
pub struct RealOs {
    handle: tauri::AppHandle,
}

const BADGE_LABEL: &str = "uni-badge";
const BADGE_W: f64 = 460.0;
const BADGE_H: f64 = 40.0;

/// 화면 위쪽 가운데에 "통합 입력 중" 표시 창을 만들거나 갱신하고(`Some`), 닫는다(`None`).
/// 클릭을 통과시키고 포커스를 받지 않으며 항상 위에 있다. 창 만들기는 메인 스레드를 막지 않게 따로 한다.
fn show_badge(handle: tauri::AppHandle, text: Option<String>) {
    let _ = std::thread::Builder::new()
        .name("lb-uni-badge".into())
        .spawn(move || {
            let Some(text) = text else {
                if let Some(w) = handle.get_webview_window(BADGE_LABEL) {
                    let _ = w.close();
                }
                return;
            };
            let win = match handle.get_webview_window(BADGE_LABEL) {
                Some(w) => w,
                None => {
                    match WebviewWindowBuilder::new(
                        &handle,
                        BADGE_LABEL,
                        WebviewUrl::App("uni.html".into()),
                    )
                    .inner_size(BADGE_W, BADGE_H)
                    .decorations(false)
                    .always_on_top(true)
                    .skip_taskbar(true)
                    .focused(false)
                    .focusable(false)
                    .resizable(false)
                    .visible(false)
                    .build()
                    {
                        Ok(w) => {
                            let _ = w.set_ignore_cursor_events(true);
                            if let Ok(Some(m)) = handle.primary_monitor() {
                                let scale = m.scale_factor();
                                let x = m.position().x
                                    + ((m.size().width as f64 - BADGE_W * scale) / 2.0) as i32;
                                let _ = w.set_position(PhysicalPosition::new(
                                    x,
                                    m.position().y + (8.0 * scale) as i32,
                                ));
                            }
                            w
                        }
                        Err(_) => return,
                    }
                }
            };
            let js = format!(
                "document.getElementById('t').textContent={};",
                serde_json::to_string(&text).unwrap_or_else(|_| "\"\"".into())
            );
            let _ = win.eval(&js);
            let _ = win.show();
        });
}

impl UniOs for RealOs {
    fn supported(&self) -> bool {
        cfg!(windows)
    }
    fn cursor_pos(&self) -> Option<(i32, i32)> {
        lb_os::grab::cursor_pos()
    }
    fn bounds(&self) -> Bounds {
        lb_os::desktop_bounds().map_or(
            Bounds {
                left: 0,
                top: 0,
                right: 1,
                bottom: 1,
            },
            |r| Bounds {
                left: r.left,
                top: r.top,
                right: r.right,
                bottom: r.bottom,
            },
        )
    }
    fn blocked_reason(&self) -> Option<String> {
        if lb_os::grab::foreground_is_elevated() {
            return Some("앞 창이 관리자 권한이라 키보드·마우스를 넘길 수 없어요.".into());
        }
        if lb_os::grab::game_or_presentation_mode() {
            return Some("전체화면 게임·발표 중이거나 화면이 잠겨 있어 넘기지 않아요.".into());
        }
        None
    }
    fn grab(
        &self,
        anchor: (i32, i32),
        chord: Chord,
        tx: SyncSender<GrabEvent>,
    ) -> Result<Box<dyn GrabCtl>, String> {
        let cfg = GrabConfig {
            emergency: chord,
            ..GrabConfig::default()
        };
        grab_start(cfg, anchor, tx)
            .map(|h| Box::new(RealCtl(h)) as Box<dyn GrabCtl>)
            .map_err(|e| e.message().to_string())
    }
    fn warp(&self, x: i32, y: i32) {
        lb_os::grab::warp_cursor(x, y);
    }
    fn clipboard_text(&self) -> Option<String> {
        if lb_os::clipboard_is_protected() {
            return None; // 비밀번호 관리자 등이 보호 표시를 한 복사본은 보내지 않는다
        }
        lb_os::clipboard_text()
    }
    fn set_clipboard_text(&self, text: &str) -> bool {
        #[cfg(windows)]
        {
            let _own = lb_net::clip_push::OwnWrite::begin();
            lb_os::set_clipboard_text(Some(text))
        }
        #[cfg(not(windows))]
        {
            let _ = text;
            false
        }
    }
    fn badge(&self, phase: Option<&str>, emergency: &str) {
        let text = phase.map(|p| {
            let head = match p {
                "grabbing" => "폰을 조작하는 중",
                "armed" => "통합 입력 켜짐(마우스를 가장자리로 밀면 폰으로)",
                _ => "통합 입력: 폰의 허용을 기다리는 중",
            };
            format!("{head} · 중단: {emergency}")
        });
        show_badge(self.handle.clone(), text);
    }
}

pub fn new_service(handle: tauri::AppHandle, enabled: bool) -> Arc<UniService> {
    Arc::new(UniService::new(
        Arc::new(crate::screen::EngineSink(handle.clone())),
        Arc::new(RealOs { handle }),
        enabled,
    ))
}

#[derive(Serialize)]
pub struct PeerOpt {
    device_id: String,
    name: String,
}

#[derive(Serialize)]
pub struct UniState {
    #[serde(flatten)]
    view: UniView,
    /// 지금 같은 Wi-Fi로 직접 연결된 폰.
    peers: Vec<PeerOpt>,
    /// 저장된 폰 위치(`left`·`right`·`top`·`bottom`).
    side: String,
}

#[tauri::command]
pub fn uni_state(app: tauri::State<PairApp>) -> UniState {
    let view = app.uni.view();
    let peers = app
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
        .unwrap_or_default();
    let side = if view.side.is_empty() {
        let s = app.link.settings().uni_side;
        if Side::parse(&s).is_some() {
            s
        } else {
            "right".to_string()
        }
    } else {
        view.side.clone()
    };
    UniState { view, peers, side }
}

#[tauri::command]
pub fn uni_set_enabled(app: tauri::State<PairApp>, enabled: bool) {
    app.uni.set_enabled(enabled);
    app.link.update_settings(|s| s.uni_enabled = enabled);
}

#[tauri::command]
pub fn uni_start(
    app: tauri::State<PairApp>,
    device_id: String,
    side: String,
) -> Result<(), String> {
    let side_v = Side::parse(&side).ok_or("폰 위치가 올바르지 않아요.")?;
    if !app
        .link
        .engine()
        .is_some_and(|e| e.is_connected(&device_id))
    {
        return Err("폰이 같은 Wi-Fi로 연결돼 있지 않아요.".into());
    }
    app.link.update_settings(|s| s.uni_side = side.clone());
    let uni = app.uni.clone();
    let dev = device_id.clone();
    // 위험한 동작: "폰 지문 승인 필요"를 골라 두었으면 폰 승인이 와야만 시작한다.
    crate::tools_b::gate_uni_start(&app.tools_b, &device_id, move || uni.start(&dev, side_v))
}

#[tauri::command]
pub fn uni_stop(app: tauri::State<PairApp>) {
    app.uni.stop("user");
}
