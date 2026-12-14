//! 노트북 -> 폰 "가장자리로 밀어 넘기기". 25ms마다 마우스·앞 창을 보고([`lb_os::probe`], Windows만) 판정([`lb_net::edge_drag`])해,
//! 브라우저 창을 끌어 화면 오른쪽 끝에 닿은 채 놓으면 확장이 알려 준 앞 탭 주소([`TabBridge`])를 연결된 폰으로 보낸다.
//! 끝에 닿은 동안은 화면 오른쪽 끝에 얇은 파란 띠를 잠깐 보여 준다(보내질 거라는 표시). 맥은 아직 관측이 없어 아무 일도 하지 않는다.
use lb_core::frame::MsgType;
use lb_core::message::Message;
use lb_net::appstore::random_uuid;
use lb_net::edge_drag::{Config, Detector, Event, Rect, Sample};
use lb_net::tab_bridge::TabBridge;
use serde::Serialize;
use serde_json::json;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tauri::{AppHandle, Manager, PhysicalPosition, PhysicalSize, WebviewUrl, WebviewWindowBuilder};

use crate::PairApp;

pub struct EdgeState {
    pub enabled: AtomicBool,
    pub bridge: Option<TabBridge>,
    pub last: Mutex<String>,
}

#[derive(Serialize)]
pub struct EdgeView {
    pub supported: bool,
    pub enabled: bool,
    /// 확장 연결용 로컬 다리가 켜졌는가.
    pub bridge_ok: bool,
    /// 확장이 최근(90초 안) 알려 준 탭의 사이트 이름(주소 전체는 화면에 내지 않는다).
    pub tab_host: Option<String>,
    pub last: String,
}

impl EdgeState {
    pub fn new(enabled: bool) -> Arc<Self> {
        let bridge = if lb_os::SUPPORTED {
            TabBridge::start()
        } else {
            None
        };
        Arc::new(EdgeState {
            enabled: AtomicBool::new(enabled),
            bridge,
            last: Mutex::new(String::new()),
        })
    }

    pub fn view(&self) -> EdgeView {
        let tab_host = self
            .bridge
            .as_ref()
            .and_then(|b| b.current())
            .and_then(|t| lb_net::page_handoff::validate_url(&t.url).ok())
            .map(|v| v.trust_key());
        EdgeView {
            supported: lb_os::SUPPORTED,
            enabled: self.enabled.load(Ordering::Relaxed),
            bridge_ok: self.bridge.is_some(),
            tab_host,
            last: self.last.lock().map(|g| g.clone()).unwrap_or_default(),
        }
    }

    fn say(&self, s: &str) {
        if let Ok(mut g) = self.last.lock() {
            *g = s.to_string();
        }
    }
}

fn conv(r: lb_os::Rect) -> Rect {
    Rect {
        left: r.left,
        top: r.top,
        right: r.right,
        bottom: r.bottom,
    }
}

/// 감시 스레드를 시작한다(지원하지 않는 OS면 아무것도 안 한다).
pub fn start(handle: AppHandle, st: Arc<EdgeState>) {
    if !lb_os::SUPPORTED {
        return;
    }
    std::thread::Builder::new()
        .name("lb-edge".into())
        .spawn(move || run(handle, st))
        .ok();
}

fn run(handle: AppHandle, st: Arc<EdgeState>) {
    let mut det = Detector::new(Config::default());
    let mut strip_shown = false;
    let mut hot_was = false;
    let mut mons: Vec<lb_os::MonitorArea> = Vec::new();
    let mut mons_at = std::time::Instant::now() - Duration::from_secs(10);
    loop {
        std::thread::sleep(Duration::from_millis(25));
        // 단축키 Ctrl+Alt+P: 끌기가 안 먹는 환경에서도 지금 보는 브라우저 탭을 폰으로 보낸다.
        let hot = lb_os::key_down(0x11) && lb_os::key_down(0x12) && lb_os::key_down(0x50);
        if hot && !hot_was {
            let t0 = std::time::Instant::now();
            while (lb_os::key_down(0x11) || lb_os::key_down(0x12) || lb_os::key_down(0x50))
                && t0.elapsed() < Duration::from_secs(2)
            {
                std::thread::sleep(Duration::from_millis(20));
            }
            let in_browser = lb_os::probe()
                .and_then(|p| p.window)
                .is_some_and(|(_, exe)| lb_os::is_browser_exe(&exe));
            let msg = if in_browser {
                send_current_tab(&handle, &st)
            } else {
                "브라우저 창을 앞에 두고 눌러 주세요.".to_string()
            };
            st.say(&msg);
        }
        hot_was = hot;
        if let Some(p) = handle.try_state::<PairApp>() {
            if p.link.quitting.load(Ordering::SeqCst) {
                return;
            }
        }
        if !st.enabled.load(Ordering::Relaxed) {
            if strip_shown {
                set_strip(&handle, None, false);
                strip_shown = false;
            }
            continue;
        }
        let Some(pr) = lb_os::probe() else { continue };
        let browser = pr
            .window
            .as_ref()
            .filter(|(_, exe)| lb_os::is_browser_exe(exe))
            .map(|(r, _)| conv(*r));
        // 모니터가 여럿이면 다른 모니터와 맞닿은 쪽은 '화면 끝'이 아니다(모니터 사이로 창을 옮기다 폰으로 가는 것 방지).
        if mons_at.elapsed() > Duration::from_secs(2) {
            mons = lb_os::monitors();
            mons_at = std::time::Instant::now();
        }
        let mut scr = conv(pr.screen);
        if mons.iter().any(|m| m.work.left >= pr.screen.right - 2) {
            scr.right = i32::MAX / 2;
        }
        if mons.iter().any(|m| m.work.right <= pr.screen.left + 2) {
            scr.left = i32::MIN / 2;
        }
        let ev = det.feed(Sample {
            button_down: pr.button_down,
            cursor_x: pr.cursor_x,
            cursor_y: pr.cursor_y,
            browser_window: browser,
            screen: scr,
        });
        match ev {
            Event::Armed(_) => {
                st.say("화면 끝에 닿았어요. 지금 마우스를 놓으면 폰으로 보내요.");
                set_strip(&handle, Some(pr.screen), true);
                strip_shown = true;
            }
            Event::Disarmed => {
                if det.dragging() {
                    set_strip(&handle, Some(pr.screen), false);
                } else {
                    set_strip(&handle, None, false);
                    strip_shown = false;
                }
            }
            Event::Fire(_) => {
                set_strip(&handle, None, false);
                strip_shown = false;
                let msg = send_current_tab(&handle, &st);
                st.say(&msg);
            }
            Event::None => {
                // 끌기가 시작되면 오른쪽 끝에 "여기에 놓기" 띠를 미리 보여 준다(놓는 곳이 어딘지 알 수 있게).
                if det.dragging() {
                    if !strip_shown {
                        set_strip(&handle, Some(pr.screen), false);
                        strip_shown = true;
                    }
                } else if strip_shown {
                    set_strip(&handle, None, false);
                    strip_shown = false;
                }
            }
        }
    }
}

/// 확장이 알려 준 앞 탭을 폰으로 보내고 결과 문장을 돌려준다.
fn send_current_tab(handle: &AppHandle, st: &EdgeState) -> String {
    // 확장이 알려 준 탭이 있으면 그것을, 없으면 주소창을 직접 복사해서 읽는다(확장 없이도 동작).
    let (tab_url, tab_title) = match st.bridge.as_ref().and_then(|b| b.current()) {
        Some(t) => (t.url.clone(), t.title.clone()),
        None => match read_url_by_keys() {
            Some(u) => (u, None),
            None => return "탭 주소를 못 읽었어요. 브라우저 창을 앞에 두고 다시 시도하거나 탭 알리미 확장을 설치하세요.".into(),
        },
    };
    let Some(app) = handle.try_state::<PairApp>() else {
        return "앱이 아직 준비되지 않았어요.".into();
    };
    let Ok(store) = app.store.as_ref() else {
        return "기기 저장소를 열지 못했어요.".into();
    };
    let Ok(devs) = store.devices() else {
        return "기기 목록을 읽지 못했어요.".into();
    };
    let engine = app.link.engine();
    // 직접 연결된 폰이 있으면 그쪽, 없으면 첫 등록 기기에게 인터넷 중계로.
    let direct = engine
        .as_ref()
        .and_then(|e| devs.iter().find(|d| e.is_connected(&d.device_id)));
    let Some(target) = direct.or(devs.first()) else {
        return "등록된 폰이 없어요.".into();
    };
    let Ok(id) = random_uuid() else {
        return "보내지 못했어요.".into();
    };
    let mut body = json!({"handoff_id": id, "url": tab_url, "source": "auto_browser_read", "app": "LinkBridge 노트북"});
    if let Some(t) = &tab_title {
        body["title"] = json!(t);
    }
    let msg = Message::Other(MsgType::PageHandoff, body);
    let name = target.name.clone();
    if let Some(e) = engine.filter(|e| e.is_connected(&target.device_id)) {
        if e.send(&target.device_id, MsgType::PageHandoff, msg.clone())
            .is_ok()
        {
            return format!("{name}(으)로 보냈어요(같은 Wi-Fi).");
        }
    }
    match app.relay() {
        Some(r) => match r.send_frame(&target.device_id, MsgType::PageHandoff, &msg) {
            Ok(()) => format!("{name}(으)로 보냈어요(인터넷). 폰 앱이 켜져 있어야 받아요."),
            Err(_) => format!("{name}에게 보내지 못했어요. 연결을 확인하세요."),
        },
        None => format!("{name}에게 보내지 못했어요. 연결되어 있지 않아요."),
    }
}

/// 앞 브라우저의 주소창을 Ctrl+L → Ctrl+C로 복사해 읽고, 클립보드는 원래대로 돌려 놓는다. 주소(http/https)가 아니면 None.
#[cfg(windows)]
fn read_url_by_keys() -> Option<String> {
    let prev = lb_os::clipboard_text();
    lb_os::set_clipboard_text(None);
    let chord = |vk: u16| {
        lb_os::key_vk(0x11, true);
        lb_os::key_vk(vk, true);
        lb_os::key_vk(vk, false);
        lb_os::key_vk(0x11, false);
    };
    chord(0x4C); // Ctrl+L: 주소창 선택
    std::thread::sleep(Duration::from_millis(150));
    chord(0x43); // Ctrl+C
    std::thread::sleep(Duration::from_millis(150));
    let got = lb_os::clipboard_text();
    for _ in 0..2 {
        lb_os::key_vk(0x1B, true); // Esc: 주소창에서 나가기
        lb_os::key_vk(0x1B, false);
    }
    lb_os::set_clipboard_text(prev.as_deref());
    let t = got?.trim().to_string();
    lb_net::page_handoff::validate_url(&t).ok().map(|_| t)
}

#[cfg(not(windows))]
fn read_url_by_keys() -> Option<String> {
    None
}

/// 화면 오른쪽 끝의 파란 띠를 보이거나(`Some(화면)`) 숨긴다. 클릭은 통과시킨다.
fn set_strip(handle: &AppHandle, screen: Option<lb_os::Rect>, hot: bool) {
    let win = match handle.get_webview_window("edge") {
        Some(w) => w,
        None => {
            let Some(_) = screen else { return };
            match WebviewWindowBuilder::new(handle, "edge", WebviewUrl::App("edge.html".into()))
                .decorations(false)
                .always_on_top(true)
                .skip_taskbar(true)
                .focused(false)
                // 띠가 뜰 때 앞 창(브라우저)의 활성 상태를 빼앗으면 끌기가 끊긴다: 활성화되지 않는 창으로 만든다.
                .focusable(false)
                .visible(false)
                .resizable(false)
                .build()
            {
                Ok(w) => {
                    let _ = w.set_ignore_cursor_events(true);
                    w
                }
                Err(_) => return,
            }
        }
    };
    match screen {
        Some(s) => {
            let w = lb_net::edge_drag::EDGE_PX;
            let _ = win.set_size(PhysicalSize::new(
                w as u32,
                (s.bottom - s.top).max(1) as u32,
            ));
            let _ = win.set_position(PhysicalPosition::new(s.right - w, s.top));
            let _ = win.eval(if hot {
                "document.body.className='hot'"
            } else {
                "document.body.className=''"
            });
            let _ = win.show();
        }
        None => {
            let _ = win.hide();
        }
    }
}

#[tauri::command]
pub fn edge_state(app: tauri::State<PairApp>) -> EdgeView {
    app.edge.view()
}

#[tauri::command]
pub fn edge_set_enabled(app: tauri::State<PairApp>, enabled: bool) {
    app.edge.enabled.store(enabled, Ordering::Relaxed);
    app.link.update_settings(|s| s.edge_enabled = enabled);
}
