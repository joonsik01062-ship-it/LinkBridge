//! 노트북이 화면을 보여 주고 폰의 조작을 받는 쪽(5단계). 캡처·입력 주입은 `lb-os`(Windows만), 로직은 `lb-net::screen_source`.
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
use lb_net::link::FrameHandler;
#[cfg(windows)]
use lb_net::screen_perf::CursorSample;
#[cfg(windows)]
use lb_net::screen_source::GrabResult;
use lb_net::screen_source::{
    Backend, Grabber, ScreenSourceHandler, ScreenSourceService, ScreenView, Sink,
};
use serde_json::Value;
use std::sync::{Arc, Mutex};
use tauri::{AppHandle, Manager};

use crate::PairApp;

/// 직접 연결 처리기 여러 개를 하나로 묶는다: 처음 "처리했다"고 답하는 쪽이 받는다.
pub struct Multi(pub Vec<Arc<dyn FrameHandler>>);

impl FrameHandler for Multi {
    fn on_frame(&self, d: &str, t: MsgType, f: Flags, rid: u64, m: &Message) -> bool {
        self.0.iter().any(|h| h.on_frame(d, t, f, rid, m))
    }
    fn features(&self) -> Vec<String> {
        let mut v: Vec<String> = Vec::new();
        for h in &self.0 {
            for f in h.features() {
                if !v.contains(&f) {
                    v.push(f);
                }
            }
        }
        v
    }
    fn on_data(&self, d: &str, t: MsgType, p: &[u8]) {
        for h in &self.0 {
            h.on_data(d, t, p);
        }
    }
}

/// 폰으로 보내는 길: 직접 연결 엔진.
pub struct EngineSink(pub AppHandle);

impl Sink for EngineSink {
    fn send_ctl(&self, device_id: &str, t: MsgType, m: Message) -> bool {
        self.0
            .try_state::<PairApp>()
            .and_then(|p| p.link.engine())
            .is_some_and(|e| e.send(device_id, t, m).is_ok())
    }
    fn send_data(&self, device_id: &str, body: Vec<u8>) -> bool {
        self.0
            .try_state::<PairApp>()
            .and_then(|p| p.link.engine())
            .is_some_and(|e| e.send_data(device_id, MsgType::ScreenData, body).is_ok())
    }
    fn set_fast(&self, on: bool) {
        if let Some(e) = self.0.try_state::<PairApp>().and_then(|p| p.link.engine()) {
            e.set_fast_poll(on);
        }
    }
    fn backlog(&self) -> usize {
        self.0
            .try_state::<PairApp>()
            .and_then(|p| p.link.engine())
            .map_or(0, |e| e.data_backlog())
    }
    fn connected(&self, device_id: &str) -> bool {
        self.0
            .try_state::<PairApp>()
            .and_then(|p| p.link.engine())
            .is_some_and(|e| e.is_connected(device_id))
    }
}

/// 캡처하는 모니터(가상 데스크톱 좌표: 왼쪽·위·너비·높이).
type Mon = (i32, i32, i32, i32);

pub struct OsBackend {
    mon: Mutex<Mon>,
    held_left: Mutex<bool>,
}

impl OsBackend {
    pub fn new() -> Self {
        OsBackend {
            mon: Mutex::new((0, 0, 0, 0)),
            held_left: Mutex::new(false),
        }
    }
}

#[cfg(windows)]
/// 캡처기와, 세션 동안 쥐는 속도 손잡이(창이 숨겨져도 느려지지 않게; 세션이 끝나 이 값이 버려지면 되돌린다).
struct WinGrab(lb_os::Capturer, #[allow(dead_code)] lb_os::power::Boost);

#[cfg(windows)]
impl Grabber for WinGrab {
    fn size(&self) -> (u32, u32) {
        self.0.size()
    }
    fn grab(&mut self) -> Option<Vec<u8>> {
        self.0.grab()
    }
    fn grab_changed(&mut self, timeout_ms: u32) -> GrabResult {
        match self.0.grab_changed(timeout_ms) {
            lb_os::Grab::New(v) => GrabResult::New(v),
            lb_os::Grab::Unchanged => GrabResult::Unchanged,
            lb_os::Grab::Failed => GrabResult::Failed,
        }
    }
    fn event_driven(&self) -> bool {
        self.0.event_driven()
    }
    fn kind(&self) -> &'static str {
        self.0.kind()
    }
}

#[cfg(windows)]
impl Backend for OsBackend {
    fn open(&self) -> Result<(Box<dyn Grabber>, u32), String> {
        let p = lb_os::probe().ok_or("화면 정보를 읽지 못했어요.")?;
        let cap = lb_os::Capturer::new(p.screen).ok_or("화면 캡처를 시작하지 못했어요.")?;
        let s = p.screen;
        if let Ok(mut m) = self.mon.lock() {
            *m = (s.left, s.top, s.right - s.left, s.bottom - s.top);
        }
        Ok((Box::new(WinGrab(cap, lb_os::power::boost())), 1))
    }

    fn can_inject(&self) -> bool {
        true
    }

    fn cursor(&self) -> Option<CursorSample> {
        let c = lb_os::cursor_state()?;
        let mon = self.mon.lock().map(|m| *m).ok()?;
        let (x, y) = lb_net::screen_perf::normalize_cursor(c.x, c.y, mon)?;
        Some(CursorSample {
            x,
            y,
            shape: c.shape,
            visible: c.visible,
        })
    }

    fn release_all(&self) {
        if let Ok(mut h) = self.held_left.lock() {
            if *h {
                lb_os::mouse_button('l', false);
                *h = false;
            }
        }
    }

    fn inject(&self, ev: &Value) {
        use lb_os::keys::{abs_from_norm, vk_for, vk_for_mod};
        let mon = self.mon.lock().map(|m| *m).unwrap_or((0, 0, 0, 0));
        let virt = lb_os::virtual_desktop();
        let pos = |ev: &Value| -> Option<(i32, i32)> {
            let x = ev.get("x")?.as_i64()? as i32;
            let y = ev.get("y")?.as_i64()? as i32;
            abs_from_norm(x, y, mon, virt)
        };
        let btn = |ev: &Value| {
            ev.get("b")
                .and_then(Value::as_str)
                .and_then(|s| s.chars().next())
                .filter(|c| matches!(c, 'l' | 'r' | 'm'))
                .unwrap_or('l')
        };
        match ev.get("k").and_then(Value::as_str) {
            Some("ptr") => {
                let Some((x, y)) = pos(ev) else { return };
                lb_os::mouse_move_abs(x, y);
                let b = btn(ev);
                match ev.get("a").and_then(Value::as_str) {
                    Some("down") => {
                        lb_os::mouse_button(b, true);
                        if b == 'l' {
                            if let Ok(mut h) = self.held_left.lock() {
                                *h = true;
                            }
                        }
                    }
                    Some("up") => {
                        lb_os::mouse_button(b, false);
                        if b == 'l' {
                            if let Ok(mut h) = self.held_left.lock() {
                                *h = false;
                            }
                        }
                    }
                    _ => {}
                }
            }
            // 핸드폰 마우스: 상대 이동(픽셀)과 위치 없는 버튼.
            Some("rel") => {
                // 한 번에 크게 튀지 않게 한 축 600픽셀(lb-net `input_gate`와 같은 한도)로 자르고, 포인터 가속 없이 1:1로 옮긴다.
                let d = |k: &str| {
                    ev.get(k).and_then(Value::as_i64).unwrap_or(0).clamp(
                        -lb_net::input_gate::MAX_REL_BATCH,
                        lb_net::input_gate::MAX_REL_BATCH,
                    ) as i32
                };
                let (dx, dy) = (d("dx"), d("dy"));
                if dx != 0 || dy != 0 {
                    // 끌기(왼쪽 버튼을 누른 채)에는 진짜 입력 이동(SendInput)이 낫다: 끌어 놓기 루프가 SetCursorPos만으로는 따라오지 않는 프로그램이 있다.
                    let dragging = self.held_left.lock().map(|h| *h).unwrap_or(false);
                    if dragging {
                        lb_os::mouse_move_rel(dx, dy);
                    } else {
                        lb_os::mouse_move_by(dx, dy);
                    }
                }
            }
            // 폰 [가운데] 버튼: 눌린 왼쪽 버튼을 놓고 커서를 주 모니터 가운데로(포인터 상태 초기화).
            Some("center") => {
                self.release_all();
                lb_os::center_cursor();
            }
            Some("btn") => {
                let b = btn(ev);
                match ev.get("a").and_then(Value::as_str) {
                    Some("down") => {
                        lb_os::mouse_button(b, true);
                        if b == 'l' {
                            if let Ok(mut h) = self.held_left.lock() {
                                *h = true;
                            }
                        }
                    }
                    Some("up") => {
                        lb_os::mouse_button(b, false);
                        if b == 'l' {
                            if let Ok(mut h) = self.held_left.lock() {
                                *h = false;
                            }
                        }
                    }
                    Some("click") => {
                        if b == 'l' {
                            if let Ok(mut h) = self.held_left.lock() {
                                if *h {
                                    lb_os::mouse_button('l', false);
                                    *h = false;
                                }
                            }
                        }
                        lb_os::mouse_button(b, true);
                        lb_os::mouse_button(b, false);
                    }
                    _ => {}
                }
            }
            Some("click") => {
                let Some((x, y)) = pos(ev) else { return };
                let b = if btn(ev) == 'r' { 'r' } else { 'l' };
                // 이전 끌기의 "놓기"가 유실돼 왼쪽 버튼이 눌린 채 남았으면 먼저 놓아야 새 클릭이 먹는다.
                if let Ok(mut h) = self.held_left.lock() {
                    if *h {
                        lb_os::mouse_button('l', false);
                        *h = false;
                    }
                }
                lb_os::mouse_move_abs(x, y);
                lb_os::mouse_button(b, true);
                lb_os::mouse_button(b, false);
            }
            Some("scroll") => {
                if let Some((x, y)) = pos(ev) {
                    lb_os::mouse_move_abs(x, y);
                }
                let dy = ev
                    .get("dy")
                    .and_then(Value::as_i64)
                    .unwrap_or(0)
                    .clamp(-50, 50) as i32;
                if dy != 0 {
                    lb_os::mouse_wheel(dy);
                }
            }
            Some("key") => {
                let Some(vk) = ev.get("key").and_then(Value::as_str).and_then(vk_for) else {
                    return;
                };
                let mods: Vec<u16> = ev
                    .get("mods")
                    .and_then(Value::as_array)
                    .map(|a| {
                        a.iter()
                            .filter_map(Value::as_str)
                            .filter_map(vk_for_mod)
                            .collect()
                    })
                    .unwrap_or_default();
                // 보안: 프로그램 실행·작업 관리자·창 전환으로 이어지는 조합은 원격에서 받지 않는다.
                if key_blocked(vk, &mods) {
                    return;
                }
                let action = ev.get("a").and_then(Value::as_str).unwrap_or("press");
                for m in &mods {
                    lb_os::key_vk(*m, true);
                }
                match action {
                    "down" => {
                        lb_os::key_vk(vk, true);
                    }
                    "up" => {
                        lb_os::key_vk(vk, false);
                    }
                    _ => {
                        lb_os::key_vk(vk, true);
                        lb_os::key_vk(vk, false);
                    }
                }
                for m in mods.iter().rev() {
                    lb_os::key_vk(*m, false);
                }
            }
            Some("text") => {
                if let Some(t) = ev.get("text").and_then(Value::as_str) {
                    let t: String = t.chars().filter(|c| !c.is_control()).take(256).collect();
                    lb_os::type_text(&t);
                }
            }
            _ => {}
        }
    }
}

#[cfg(not(windows))]
impl Backend for OsBackend {
    fn open(&self) -> Result<(Box<dyn Grabber>, u32), String> {
        let _ = (&self.mon, &self.held_left);
        Err("이 컴퓨터(맥)에서는 아직 화면 공유를 지원하지 않아요.".into())
    }
    fn can_inject(&self) -> bool {
        false
    }
    fn inject(&self, _ev: &Value) {}
}

pub fn new_service(handle: AppHandle, enabled: bool) -> Arc<ScreenSourceService> {
    let svc = ScreenSourceService::new(
        Arc::new(OsBackend::new()),
        Arc::new(EngineSink(handle)),
        enabled,
    );
    // 폰과 연결이 끊겼는데 세션이 남아 다음 시작이 '사용 중'으로 막히거나 버튼이 눌린 채 남는 일을 막는다(창이 숨겨져 있어도 도는 스레드).
    let weak = Arc::downgrade(&svc);
    let _ = std::thread::Builder::new()
        .name("lb-screen-watch".into())
        .spawn(move || loop {
            std::thread::sleep(std::time::Duration::from_secs(1));
            let Some(s) = weak.upgrade() else { return };
            s.check_link();
        });
    svc
}

pub fn handler(svc: &Arc<ScreenSourceService>) -> Arc<dyn FrameHandler> {
    Arc::new(ScreenSourceHandler(svc.clone()))
}

#[tauri::command]
pub fn screen_state(app: tauri::State<PairApp>) -> ScreenView {
    app.screen.view()
}

#[tauri::command]
pub fn screen_stop(app: tauri::State<PairApp>) {
    app.screen.stop_current("user");
}

#[tauri::command]
pub fn screen_set_enabled(app: tauri::State<PairApp>, enabled: bool) {
    app.screen.set_enabled(enabled);
    app.link.update_settings(|s| s.screen_enabled = enabled);
}

/// 원격에서 넣지 않는 키 조합: Windows 키, Ctrl+Alt+아무 키, Ctrl+Esc(시작 메뉴), Ctrl+Shift+Esc(작업 관리자), Alt+F4, Alt+Tab.
#[cfg(any(windows, test))]
fn key_blocked(vk: u16, mods: &[u16]) -> bool {
    let has = |m: u16| mods.contains(&m);
    let ctrl = has(0x11);
    let alt = has(0x12);
    if has(0x5B) || has(0x5C) || vk == 0x5B || vk == 0x5C {
        return true;
    }
    if ctrl && alt {
        return true;
    }
    if ctrl && vk == 0x1B {
        return true;
    }
    alt && (vk == 0x73 || vk == 0x09)
}

#[cfg(test)]
mod key_tests {
    use super::key_blocked;

    #[test]
    fn dangerous_combos_are_blocked() {
        assert!(key_blocked(0x52, &[0x5B])); // Win+R
        assert!(key_blocked(0x2E, &[0x11, 0x12])); // Ctrl+Alt+Del
        assert!(key_blocked(0x1B, &[0x11])); // Ctrl+Esc
        assert!(key_blocked(0x1B, &[0x11, 0x10])); // Ctrl+Shift+Esc
        assert!(key_blocked(0x73, &[0x12])); // Alt+F4
        assert!(key_blocked(0x09, &[0x12])); // Alt+Tab
        assert!(!key_blocked(0x43, &[0x11])); // Ctrl+C
        assert!(!key_blocked(0x1B, &[])); // Esc
    }
}
