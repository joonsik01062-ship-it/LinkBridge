//! 노트북 -> 폰 "가장자리로 밀어 넘기기". 25ms마다 마우스·앞 창을 보고([`lb_os::probe`], Windows만) 판정([`lb_net::edge_drag`])해,
//! 브라우저 창을 끌어 화면 오른쪽 끝에 닿은 채 놓으면 확장이 알려 준 앞 탭 주소([`TabBridge`])를 연결된 폰으로 보낸다.
//! 끝에 닿은 동안은 화면 오른쪽 끝에 얇은 파란 띠를 잠깐 보여 준다(보내질 거라는 표시). 맥은 아직 관측이 없어 아무 일도 하지 않는다.
use lb_core::frame::MsgType;
use lb_core::message::Message;
use lb_net::appstore::random_uuid;
use lb_net::edge_drag::{Config, Detector, Event, Rect, Sample};
use lb_net::handoff_move::{self, AckAction, Outbox};
use lb_net::page_handoff::{NowMs, SystemNow};
use lb_net::tab_bridge::{TabBridge, TabInfo};
use serde::Serialize;
use serde_json::json;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tauri::{AppHandle, Manager, PhysicalPosition, PhysicalSize, WebviewUrl, WebviewWindowBuilder};

use crate::PairApp;

/// 알림 창을 띄우는 함수.
pub type AlertFn = Arc<dyn Fn(&str) + Send + Sync>;

pub struct EdgeState {
    pub enabled: AtomicBool,
    pub bridge: Option<TabBridge>,
    pub last: Mutex<String>,
    /// 폰이 열었다고 알린 뒤 원래 탭을 닫는다(확장이 연결돼 있을 때만 실제로 닫는다). 기본 켜짐.
    pub close_src: AtomicBool,
    /// 폰으로 보낸 건(어느 탭에서 보냈는지)을 ACK가 올 때까지 적어 둔다.
    pub outbox: Outbox,
    /// 중요한 문구(실패·직접 해야 하는 일)를 OS 알림 창(토스트)으로도 띄우는 길. 앱 창이 트레이에 있어도 보이게 한다.
    alert: Mutex<Option<AlertFn>>,
    last_alert: Mutex<Option<std::time::Instant>>,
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
    /// 넘기면 원래 탭 닫기 스위치.
    pub close_src: bool,
}

impl EdgeState {
    pub fn new(enabled: bool, close_src: bool) -> Arc<Self> {
        let bridge = if lb_os::SUPPORTED {
            TabBridge::start()
        } else {
            None
        };
        Arc::new(EdgeState {
            enabled: AtomicBool::new(enabled),
            bridge,
            last: Mutex::new(String::new()),
            close_src: AtomicBool::new(close_src),
            outbox: Outbox::new(),
            alert: Mutex::new(None),
            last_alert: Mutex::new(None),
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
            close_src: self.close_src.load(Ordering::Relaxed),
        }
    }

    fn say(&self, s: &str) {
        if let Ok(mut g) = self.last.lock() {
            *g = s.to_string();
        }
    }

    /// 알림 길을 연결한다(앱이 시작할 때 한 번).
    pub fn set_alert(&self, f: AlertFn) {
        if let Ok(mut g) = self.alert.lock() {
            *g = Some(f);
        }
    }

    /// 화면의 마지막 결과 줄에 적고, 실패·직접 해야 하는 일이면 OS 알림으로도 띄운다(과다하지 않게 3초에 한 번까지).
    fn say_alert(&self, s: &str) {
        self.say(s);
        let f = self.alert.lock().ok().and_then(|g| g.clone());
        let Some(f) = f else { return };
        if let Ok(mut t) = self.last_alert.lock() {
            if t.is_some_and(|x| x.elapsed() < Duration::from_secs(3)) {
                return;
            }
            *t = Some(std::time::Instant::now());
        }
        f(s);
    }

    /// 보내기 결과 문장을 적는다: 성공이면 줄에만, 실패면 알림으로도.
    fn say_send_result(&self, msg: &str) {
        if send_succeeded(msg) {
            self.say(msg);
        } else {
            self.say_alert(msg);
        }
    }
}

/// [`send_current_tab`]이 돌려준 문장이 "보냈어요"(성공)인가. 그 밖은 모두 실패·안내라 알림으로도 띄운다.
fn send_succeeded(msg: &str) -> bool {
    msg.contains("(으)로 보냈어요")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_real_failures_become_alerts() {
        assert!(send_succeeded(
            "내 폰(으)로 보냈어요(같은 Wi-Fi). 폰이 열면 알려 드려요."
        ));
        assert!(send_succeeded(
            "내 폰(으)로 보냈어요(인터넷). 폰 앱이 켜져 있어야 받아요."
        ));
        assert!(!send_succeeded("탭 주소를 못 읽었어요. 브라우저 창을 앞에 두고 다시 시도하거나 탭 알리미 확장을 설치하세요."));
        assert!(!send_succeeded("등록된 폰이 없어요."));
        assert!(!send_succeeded(
            "내 폰에게 보내지 못했어요. 연결을 확인하세요."
        ));
    }

    #[test]
    fn alerts_are_throttled_and_also_written_to_the_status_line() {
        let st = EdgeState::new(false, true);
        let n = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let n2 = n.clone();
        st.set_alert(Arc::new(move |_| {
            n2.fetch_add(1, Ordering::SeqCst);
        }));
        st.say_alert("첫 실패");
        st.say_alert("바로 이어진 실패");
        assert_eq!(n.load(Ordering::SeqCst), 1, "3초 안에는 한 번만 띄운다");
        assert_eq!(st.view().last, "바로 이어진 실패");
        // 성공 문장은 알림 없이 줄에만
        st.say_send_result("내 폰(으)로 보냈어요(같은 Wi-Fi). 폰이 열면 알려 드려요.");
        assert_eq!(n.load(Ordering::SeqCst), 1);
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
            if in_browser {
                st.say_send_result(&send_current_tab(&handle, &st));
            } else {
                st.say_alert("브라우저 창을 앞에 두고 눌러 주세요.");
            }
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
                st.say_send_result(&send_current_tab(&handle, &st));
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
    let tab: Option<TabInfo> = st.bridge.as_ref().and_then(|b| b.current());
    let (tab_url, tab_title) = match &tab {
        Some(t) => (t.url.clone(), t.title.clone()),
        None => match read_url_by_keys() {
            Some(u) => (u, None),
            None if lb_os::clipboard_has_non_text() => return "클립보드에 그림이나 파일이 있어 주소창을 복사해 읽지 않았어요(내용을 잃지 않으려고). 탭 알리미 확장을 연결하면 클립보드를 건드리지 않고 보낼 수 있어요.".into(),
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
    // 폰이 "열었다"고 답하면 원래 탭을 닫으려고, 어느 탭에서 보냈는지 미리 적어 둔다(ACK가 먼저 올 수 있어서 보내기 전에).
    // 닫기 스위치가 꺼져 있으면 계획 없이 적는다(열렸다는 알림만 받는다).
    let plan = match (&tab, &st.bridge) {
        (Some(t), Some(b)) if st.close_src.load(Ordering::Relaxed) => handoff_move::plan_for(b, t),
        _ => None,
    };
    st.outbox
        .register(&id, &target.device_id, plan, SystemNow.now_ms());
    if let Some(e) = engine.filter(|e| e.is_connected(&target.device_id)) {
        if e.send(&target.device_id, MsgType::PageHandoff, msg.clone())
            .is_ok()
        {
            return format!("{name}(으)로 보냈어요(같은 Wi-Fi). 폰이 열면 알려 드려요.");
        }
    }
    match app.relay() {
        Some(r) => match r.send_frame(&target.device_id, MsgType::PageHandoff, &msg) {
            Ok(()) => format!("{name}(으)로 보냈어요(인터넷). 폰 앱이 켜져 있어야 받아요."),
            Err(_) => {
                st.outbox.forget(&id);
                format!("{name}에게 보내지 못했어요. 연결을 확인하세요.")
            }
        },
        None => {
            st.outbox.forget(&id);
            format!("{name}에게 보내지 못했어요. 연결되어 있지 않아요.")
        }
    }
}

/// 폰이 돌려준 PAGE_HANDOFF_ACK를 받았을 때(직접·중계 공통). 열렸을 때만 원래 탭 닫기를 진행한다.
/// 프레임 처리 스레드를 막지 않으려고 기다림이 있는 부분은 따로 돌린다.
pub fn on_handoff_ack(st: &Arc<EdgeState>, device_id: &str, body: &serde_json::Value) {
    match st.outbox.on_ack(device_id, body, SystemNow.now_ms()) {
        AckAction::Ignore => {}
        AckAction::Wait => st.say_alert(
            "폰이 아직 열지 않았어요(화면이 꺼져 있거나 확인 중). 원래 탭은 그대로 뒀어요.",
        ),
        AckAction::NotOpened(state) => st.say_alert(&handoff_move::not_opened_text(&state)),
        AckAction::Opened(plan) => {
            let st = st.clone();
            std::thread::Builder::new()
                .name("lb-handoff-close".into())
                .spawn(move || finish_move(&st, plan))
                .ok();
        }
    }
}

fn finish_move(st: &EdgeState, plan: Option<handoff_move::ClosePlan>) {
    if !st.close_src.load(Ordering::Relaxed) {
        st.say("폰에서 열렸어요. (넘기면 원래 탭 닫기가 꺼져 있어서 그대로 뒀어요.)");
        return;
    }
    let (Some(plan), Some(bridge)) = (plan, st.bridge.as_ref()) else {
        st.say_alert("폰에서 열렸어요. 원래 탭은 직접 닫아 주세요(탭 알리미 확장을 최신으로 연결하면 자동으로 닫혀요).");
        return;
    };
    st.say("폰에서 열렸어요. 잠시 뒤 이 노트북의 원래 탭을 닫아요(되돌리기: 브라우저에서 Ctrl+Shift+T).");
    std::thread::sleep(handoff_move::CLOSE_DELAY);
    if !st.close_src.load(Ordering::Relaxed) {
        st.say("폰에서 열렸어요. 닫기를 껐으므로 원래 탭은 그대로 뒀어요.");
        return;
    }
    let (_, msg) = handoff_move::close_original(bridge, &plan);
    st.say(&msg);
}

/// 앞 브라우저의 주소창을 Ctrl+L → Ctrl+C로 복사해 읽고, 클립보드는 원래대로 돌려 놓는다. 주소(http/https)가 아니면 None.
#[cfg(windows)]
pub(crate) fn read_url_by_keys() -> Option<String> {
    // 이 방법은 클립보드를 비우고 글자만 되돌린다: 그림·파일이 들어 있으면 잃으므로 쓰지 않는다(확장 연결을 안내한다).
    if lb_os::clipboard_has_non_text() {
        return None;
    }
    // 비밀번호처럼 숨김 표시가 붙은 글은 건드리지 않는다: 되돌려 놓으면 표시가 사라진다.
    if lb_os::clipboard_is_protected() {
        return None;
    }
    let _own = lb_net::clip_push::OwnWrite::begin();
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
pub(crate) fn read_url_by_keys() -> Option<String> {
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
pub fn edge_set_close_src(app: tauri::State<PairApp>, enabled: bool) {
    app.edge.close_src.store(enabled, Ordering::Relaxed);
    app.link.update_settings(|s| s.edge_close_src = enabled);
}

#[tauri::command]
pub fn edge_set_enabled(app: tauri::State<PairApp>, enabled: bool) {
    app.edge.enabled.store(enabled, Ordering::Relaxed);
    app.link.update_settings(|s| s.edge_enabled = enabled);
}
