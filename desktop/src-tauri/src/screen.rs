//! 노트북이 화면을 보여 주고 폰의 조작을 받는 쪽(5단계). 캡처·입력 주입은 `lb-os`(Windows만), 로직은 `lb-net::screen_source`.
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
use lb_net::input_queue::QueuedBackend;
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
    fn audio_active(&self) -> bool {
        self.0
            .try_state::<PairApp>()
            .and_then(|p| p.link.engine())
            .is_some_and(|e| e.audio_active())
    }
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
    /// 폰이 눌러 둔 버튼·키와 입력 막힘 기록(끊기면 전부 놓는다; 앞 창이 관리자 권한이거나 SendInput이 계속 실패하면 폰에 알린다).
    input: Mutex<lb_os::held::InputTracker>,
    /// 앞 창이 관리자 권한인지 마지막으로 본 시각(ms; 너무 자주 묻지 않는다).
    fg_checked_ms: std::sync::atomic::AtomicU64,
    unstick_ms: std::sync::atomic::AtomicU64,
    /// 떼기가 실패해 다시 시도해야 하는가.
    release_pending: std::sync::atomic::AtomicBool,
    /// 지금 세션이 화면 보기(영상 있음)인가. 영상 없는 세션(핸드폰 마우스)은 가두기를 적용하지 않는다(`open` 이 켜고 `begin_input` 이 끈다).
    video: std::sync::atomic::AtomicBool,
}

/// 폰 마우스를 '화면을 보내는 모니터' 안에 가둘지(기본 켜짐). 끄면 가상 데스크톱 전체(여러 모니터)를 오간다.
static CONFINE: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(true);

pub fn set_confine(on: bool) {
    CONFINE.store(on, std::sync::atomic::Ordering::Relaxed);
}

#[cfg_attr(not(windows), allow(dead_code))]
pub fn confine() -> bool {
    CONFINE.load(std::sync::atomic::Ordering::Relaxed)
}

impl OsBackend {
    pub fn new() -> Self {
        OsBackend {
            mon: Mutex::new((0, 0, 0, 0)),
            input: Mutex::new(lb_os::held::InputTracker::new()),
            fg_checked_ms: std::sync::atomic::AtomicU64::new(0),
            video: std::sync::atomic::AtomicBool::new(false),
            unstick_ms: std::sync::atomic::AtomicU64::new(0),
            release_pending: std::sync::atomic::AtomicBool::new(false),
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
    fn stale_hits(&self) -> u32 {
        self.0.stale_hits()
    }
}

/// `lb-os`의 H.264 인코더를 `lb-net`이 쓰는 모양으로 감싼다.
#[cfg(windows)]
struct WinEncoder(lb_os::h264::H264Encoder);

#[cfg(windows)]
impl lb_net::screen_source::VideoEncoder for WinEncoder {
    fn encode(
        &mut self,
        nv12: &[u8],
        pts_us: u64,
        force_key: bool,
    ) -> Result<Vec<lb_net::screen_source::VideoUnit>, String> {
        Ok(self
            .0
            .encode(nv12, pts_us, force_key)?
            .into_iter()
            .map(|u| lb_net::screen_source::VideoUnit {
                data: u.data,
                key: u.key,
            })
            .collect())
    }
}

#[cfg(windows)]
impl Backend for OsBackend {
    fn video_encoder(
        &self,
        w: u32,
        h: u32,
        fps: u32,
        bitrate: u32,
    ) -> Result<Box<dyn lb_net::screen_source::VideoEncoder>, String> {
        let e = lb_os::h264::H264Encoder::new(w, h, fps, bitrate)?;
        Ok(Box::new(WinEncoder(e)))
    }

    fn open(&self) -> Result<(Box<dyn Grabber>, u32), String> {
        lb_os::dpi::make_thread_aware();
        let p = lb_os::probe().ok_or("화면 정보를 읽지 못했어요.")?;
        let cap = lb_os::Capturer::new(p.screen).ok_or("화면 캡처를 시작하지 못했어요.")?;
        let s = p.screen;
        if let Ok(mut m) = self.mon.lock() {
            *m = (s.left, s.top, s.right - s.left, s.bottom - s.top);
        }
        self.video.store(true, std::sync::atomic::Ordering::Relaxed);
        CAPTURE_SIZE.store(
            ((s.right - s.left).max(0) as u64) << 32 | (s.bottom - s.top).max(0) as u64,
            std::sync::atomic::Ordering::Relaxed,
        );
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

    fn begin_input(&self) {
        lb_os::dpi::make_thread_aware();
        // 영상 없는 세션: 상대 이동을 모니터에 가두지 않는다(전에는 가상 데스크톱 전체). 절대 좌표(ptr)용 mon 은 아래에서 유지한다.
        self.video
            .store(false, std::sync::atomic::Ordering::Relaxed);
        // 영상 없는 세션(핸드폰 마우스·지휘봉)은 open()을 안 부른다: 좌표계(모니터)를 여기서 '새로' 읽는다
        // (앞 세션이 남긴 낡은 영역을 쓰지 않게 비우고 다시 probe).
        if let Ok(mut m) = self.mon.lock() {
            lb_os::held::refresh_mon(&mut m, probe_mon);
        }
    }

    fn release_all(&self) {
        // 눌려 있던 버튼·키를 놓는다. **떼기에 성공한 것만** 잊는다(잠금 화면 등에서 실패하면 1초마다 다시 시도).
        let list = self.input.lock().map(|t| t.held()).unwrap_or_default();
        for r in list {
            let ok = match r {
                lb_os::held::Release::Button(b) => lb_os::mouse_button(b, false),
                lb_os::held::Release::Key(vk) => lb_os::key_vk(vk, false),
            };
            if ok {
                if let Ok(mut t) = self.input.lock() {
                    t.released(r);
                }
            } else {
                self.release_pending
                    .store(true, std::sync::atomic::Ordering::Relaxed);
            }
        }
        if self.input.lock().map(|t| !t.any_held()).unwrap_or(true) {
            self.release_pending
                .store(false, std::sync::atomic::Ordering::Relaxed);
        }
    }

    fn retry_release(&self) {
        if self
            .release_pending
            .load(std::sync::atomic::Ordering::Relaxed)
        {
            self.release_all();
        }
    }

    fn input_blocked(&self) -> Option<&'static str> {
        let now = lb_os::grab::now_ms();
        self.input.lock().ok().and_then(|t| t.blocked(now))
    }

    fn inject(&self, ev: &Value) {
        use lb_os::keys::{abs_from_norm, vk_for, vk_for_mod};
        lb_os::dpi::make_thread_aware();
        // 영상 없는 세션에서도 절대 좌표가 버려지지 않게: 모니터를 모르면 지금 채운다.
        let mon = self.ensure_mon();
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
        let kind = ev.get("k").and_then(Value::as_str);
        if matches!(
            kind,
            Some("ptr" | "rel" | "btn" | "click" | "scroll" | "key" | "text")
        ) {
            self.sample_foreground();
            // 캡처기가 '입력이 있었나'를 알도록(DXGI 조용한 정지 보험).
            lb_os::capwatch::mark_input(lb_os::grab::now_ms());
        }
        // 창을 모두 내린 뒤 내려간 창이 앞 창으로 남으면 입력이 안 먹을 수 있다: 움직이거나 누르기 전에 바탕화면으로 넘긴다.
        if matches!(
            kind,
            Some("ptr" | "rel" | "btn" | "click" | "scroll" | "key" | "text")
        ) {
            diag(|d, now| d.received(now));
            lb_os::power::poke_display();
            self.unstick();
        }
        match kind {
            Some("ptr") => {
                let Some((x, y)) = pos(ev) else {
                    // 위치를 못 쓰더라도 '떼기'는 놓아야 버튼이 눌린 채 남지 않는다.
                    if ev.get("a").and_then(Value::as_str) == Some("up") {
                        self.button(btn(ev), false);
                    }
                    return;
                };
                self.move_abs(x, y, virt);
                let b = btn(ev);
                match ev.get("a").and_then(Value::as_str) {
                    Some("down") => self.button(b, true),
                    Some("up") => self.button(b, false),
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
                    // 화면 보기 세션만 폰이 보는 모니터 안에 가둔다(설정으로 끄면 가상 데스크톱 전체). 폰 커서 위치(normalize_cursor)가 모니터 밖을 못 나타내기 때문이다.
                    // 영상 없는 세션(핸드폰 마우스)은 늘 가상 데스크톱 전체.
                    let video = self.video.load(std::sync::atomic::Ordering::Relaxed);
                    let area = Some(lb_os::held::move_area(mon, virt, confine() && video));
                    // 끌기(왼쪽 버튼을 누른 채)에는 진짜 입력 이동(SendInput)이 낫다: 끌어 놓기 루프가 SetCursorPos만으로는 따라오지 않는 프로그램이 있다.
                    let dragging = self.input.lock().map(|t| t.left_down()).unwrap_or(false);
                    let before = lb_os::input_context();
                    let ok = if dragging {
                        lb_os::mouse_move_rel_in(dx, dy, area)
                    } else {
                        lb_os::mouse_move_by(dx, dy, area)
                    };
                    self.note(ok);
                    if let (false, Some(at), Some(area)) = (dragging, before.cursor, area) {
                        let want = lb_os::keys::offset_clamped(at, (dx, dy), area);
                        let after = lb_os::input_context().cursor;
                        if !ok || !lb_os::held::cursor_arrived(after, want) {
                            diag(|d, now| d.failed("커서가 안 움직임", before.clone(), now));
                        }
                    }
                }
            }
            // 폰 [가운데] 버튼: 눌린 입력을 전부 놓고 커서를 주 모니터 가운데로(포인터 상태 초기화).
            Some("center") => {
                self.release_all();
                lb_os::center_cursor();
            }
            Some("btn") => {
                let b = btn(ev);
                match ev.get("a").and_then(Value::as_str) {
                    Some("down") => self.button(b, true),
                    Some("up") => self.button(b, false),
                    Some("click") => {
                        if b == 'l' && self.left_down() {
                            self.button('l', false);
                        }
                        self.button(b, true);
                        self.button(b, false);
                    }
                    _ => {}
                }
            }
            Some("click") => {
                let Some((x, y)) = pos(ev) else { return };
                let b = if btn(ev) == 'r' { 'r' } else { 'l' };
                // 이전 끌기의 "놓기"가 유실돼 왼쪽 버튼이 눌린 채 남았으면 먼저 놓아야 새 클릭이 먹는다.
                if self.left_down() {
                    self.button('l', false);
                }
                self.move_abs(x, y, virt);
                self.button(b, true);
                self.button(b, false);
            }
            Some("scroll") => {
                if let Some((x, y)) = pos(ev) {
                    self.note(lb_os::mouse_move_abs(x, y));
                }
                let dy = ev
                    .get("dy")
                    .and_then(Value::as_i64)
                    .unwrap_or(0)
                    .clamp(-50, 50) as i32;
                if dy != 0 {
                    self.note(lb_os::mouse_wheel(dy));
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
                    self.key(*m, true);
                }
                match action {
                    "down" => self.key(vk, true),
                    "up" => self.key(vk, false),
                    _ => {
                        self.key(vk, true);
                        self.key(vk, false);
                    }
                }
                for m in mods.iter().rev() {
                    self.key(*m, false);
                }
            }
            Some("text") => {
                if let Some(t) = ev.get("text").and_then(Value::as_str) {
                    let t: String = t.chars().filter(|c| !c.is_control()).take(256).collect();
                    self.note(lb_os::type_text(&t));
                }
            }
            _ => {}
        }
        // 조작하던 때의 커서·앞 창·데스크톱을 남긴다(나중에 진단 줄을 읽을 때는 상태가 이미 달라져 있다).
        if DIAG.lock().is_ok_and(|d| d.ctx_due(diag_now())) {
            let (ctx, desk) = (lb_os::input_context(), lb_os::input_desktop());
            diag(|d, now| d.context(ctx, desk, now));
        }
    }
}

#[cfg(windows)]
fn probe_mon() -> Option<Mon> {
    lb_os::probe().map(|p| {
        (
            p.screen.left,
            p.screen.top,
            p.screen.right - p.screen.left,
            p.screen.bottom - p.screen.top,
        )
    })
}

#[cfg(windows)]
impl OsBackend {
    /// 조종할 모니터 영역. 모르면(영상 없는 세션 등) 지금 마우스가 있는 모니터로 채운다([`lb_os::held::ensure_mon`]).
    fn ensure_mon(&self) -> Mon {
        let Ok(mut m) = self.mon.lock() else {
            return (0, 0, 0, 0);
        };
        lb_os::held::ensure_mon(&mut m, probe_mon)
    }

    fn left_down(&self) -> bool {
        self.input.lock().map(|t| t.left_down()).unwrap_or(false)
    }

    /// 앞 창이 없거나 내려간 창이면 바탕화면을 앞으로(0.3초에 한 번만 확인).
    fn unstick(&self) {
        use std::sync::atomic::Ordering::Relaxed;
        let now = lb_os::grab::now_ms();
        if now.saturating_sub(self.unstick_ms.load(Relaxed)) < 300 {
            return;
        }
        self.unstick_ms.store(now, Relaxed);
        if let Some(ok) = lb_os::focus_desktop_if_stuck() {
            diag(|d, _| d.unstick(ok));
        }
    }

    /// 절대 좌표 이동. 커서가 안 갔으면 진단에 적는다.
    fn move_abs(&self, x: i32, y: i32, virt: (i32, i32, i32, i32)) {
        let before = lb_os::input_context();
        let ok = lb_os::mouse_move_abs(x, y);
        self.note(ok);
        let px = virt.0 + (x as i64 * virt.2 as i64 / 65536) as i32;
        let py = virt.1 + (y as i64 * virt.3 as i64 / 65536) as i32;
        if !ok || !lb_os::held::cursor_arrived(lb_os::input_context().cursor, (px, py)) {
            diag(|d, now| d.failed("커서가 지정한 곳으로 안 감", before.clone(), now));
        }
    }

    /// SendInput 한 번의 결과를 적는다(연속 실패 = 입력이 막힘).
    fn note(&self, ok: bool) {
        diag(|d, _| d.injected(ok));
        if let Ok(mut t) = self.input.lock() {
            t.note_send(ok, lb_os::grab::now_ms());
        }
    }

    /// 앞 창이 관리자 권한(UIPI)인지 0.2초에 한 번만 확인해 적는다.
    fn sample_foreground(&self) {
        use std::sync::atomic::Ordering::Relaxed;
        let now = lb_os::grab::now_ms();
        if now.saturating_sub(self.fg_checked_ms.load(Relaxed)) < 200 {
            return;
        }
        self.fg_checked_ms.store(now, Relaxed);
        // 읽지 못함(None)은 '관리자'로 알리지 않는다(오탐 방지).
        let elevated = lb_os::grab::foreground_elevation();
        diag(|d, _| d.elevated(elevated));
        if let Ok(mut t) = self.input.lock() {
            t.note_foreground(elevated, now);
        }
    }

    /// 버튼을 누르거나 떼고 기록한다(누르기가 실패했으면 눌린 것으로 적지 않는다).
    fn button(&self, b: char, down: bool) {
        let ok = lb_os::mouse_button(b, down);
        if !ok {
            let ctx = lb_os::input_context();
            diag(|d, now| d.failed("누르기가 거절됨", ctx.clone(), now));
        }
        diag(|d, _| d.injected(ok));
        if let Ok(mut t) = self.input.lock() {
            if ok {
                t.button(b, down);
            } else if !down {
                self.release_pending
                    .store(true, std::sync::atomic::Ordering::Relaxed);
            }
            t.note_send(ok, lb_os::grab::now_ms());
        }
    }

    /// 키를 누르거나 떼고 기록한다.
    fn key(&self, vk: u16, down: bool) {
        let ok = lb_os::key_vk(vk, down);
        diag(|d, _| d.injected(ok));
        if let Ok(mut t) = self.input.lock() {
            if ok {
                t.key(vk, down);
            } else if !down {
                self.release_pending
                    .store(true, std::sync::atomic::Ordering::Relaxed);
            }
            t.note_send(ok, lb_os::grab::now_ms());
        }
    }
}

#[cfg(not(windows))]
impl Backend for OsBackend {
    fn open(&self) -> Result<(Box<dyn Grabber>, u32), String> {
        let _ = (
            &self.mon,
            &self.input,
            &self.fg_checked_ms,
            &self.unstick_ms,
            &self.release_pending,
            &self.video,
        );
        Err("이 컴퓨터(맥)에서는 아직 화면 공유를 지원하지 않아요.".into())
    }
    fn can_inject(&self) -> bool {
        false
    }
    fn inject(&self, _ev: &Value) {}
}

pub fn new_service(handle: AppHandle, enabled: bool, confine: bool) -> Arc<ScreenSourceService> {
    set_confine(confine);
    // 입력 주입·앞 창 전환은 전용 스레드에서: 한 번의 주입이 멈춰도 폰 연결(화면·커서·핑)은 계속 돈다.
    let queued = Arc::new(QueuedBackend::new(Arc::new(OsBackend::new())));
    let _ = INPUT_QUEUE.set(queued.clone());
    let svc = ScreenSourceService::new(queued, Arc::new(EngineSink(handle)), enabled);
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

/// 마지막으로 캡처한 노트북 화면 크기(위 32비트 너비, 아래 32비트 높이; 0 = 아직 없음). 화질은 이보다 커질 수 없다.
static CAPTURE_SIZE: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);

/// 진단 줄에서 '아직 못 넣은 입력' 수를 읽는다.
static INPUT_QUEUE: std::sync::OnceLock<Arc<QueuedBackend>> = std::sync::OnceLock::new();

static DIAG: std::sync::Mutex<lb_os::held::InputDiag> =
    std::sync::Mutex::new(lb_os::held::InputDiag::new());

#[cfg_attr(not(windows), allow(dead_code))]
fn diag(f: impl FnOnce(&mut lb_os::held::InputDiag, u64)) {
    if let Ok(mut d) = DIAG.lock() {
        f(&mut d, diag_now());
    }
}

fn diag_now() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

/// 폰 입력·화면 보내기가 노트북에서 어떻게 됐는지(설정 화면 아래에 여러 줄로 보여 준다).
#[tauri::command]
pub fn screen_input_diag(app: tauri::State<PairApp>) -> String {
    let (line, detail) = DIAG
        .lock()
        .map(|d| (d.line(diag_now()), d.detail()))
        .unwrap_or_default();
    let v = CAPTURE_SIZE.load(std::sync::atomic::Ordering::Relaxed);
    let mut out = format!("{line} · {detail}\n{}", app.screen.diag_line());
    let waiting = INPUT_QUEUE.get().map_or(0, |q| q.pending());
    out.push_str(&format!("\n아직 못 넣은 입력 {waiting}"));
    if v != 0 {
        out.push_str(&format!("\n노트북 화면 {}×{}", v >> 32, v & 0xffff_ffff));
    }
    let dpi = lb_os::dpi::describe();
    if !dpi.is_empty() {
        out.push_str(&format!(" · {dpi}"));
    }
    out
}

/// 폰 마우스를 화면 보내는 모니터 안에 가두는 설정(기본 켜짐).
#[tauri::command]
pub fn screen_confine_state(app: tauri::State<PairApp>) -> bool {
    app.link.settings().screen_confine
}

#[tauri::command]
pub fn screen_set_confine(app: tauri::State<PairApp>, on: bool) {
    set_confine(on);
    app.link.update_settings(|s| s.screen_confine = on);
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
