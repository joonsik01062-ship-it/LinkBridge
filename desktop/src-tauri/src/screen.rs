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
    fn set_input_fast(&self, on: bool) {
        if let Some(e) = self.0.try_state::<PairApp>().and_then(|p| p.link.engine()) {
            e.set_input_fast(on);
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
    /// 마지막으로 살펴본 앞 창: (번호, 살핀 때 ms, 관리자 권한인가, 프로그램 이름).
    fg_seen: Mutex<(usize, u64, Option<bool>, String)>,
    /// 앞 창을 다른 스레드에서 알아보는 중인가([`OsBackend::sample_foreground`]).
    fg_busy: lb_os::held::BusySlot,
    /// 영상 없는 세션에서 모니터 영역이 바뀌었나 보는 눈.
    mon_watch: Mutex<lb_os::held::AreaWatch>,
    /// 이어지는 이동(절대 좌표·상대)이 먹히는지 기다리지 않고 보는 눈.
    moves: Mutex<lb_os::held::MoveWatch>,
    unstick_ms: std::sync::atomic::AtomicU64,
    /// '막힘 풀기'와 '내려간 창 넘기기'를 다시 시도해도 되는 때(거듭 흔들면 깜빡이고 끊긴다).
    escape_backoff: Mutex<lb_os::held::Backoff>,
    unstick_backoff: Mutex<lb_os::held::Backoff>,
    /// 커서 도착 확인을 마지막으로 한 때(이동마다 확인하면 입력이 끊긴다).
    reach_ms: std::sync::atomic::AtomicU64,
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
            fg_seen: Mutex::new((0, 0, None, String::new())),
            fg_busy: lb_os::held::BusySlot::default(),
            mon_watch: Mutex::new(lb_os::held::AreaWatch::new()),
            moves: Mutex::new(lb_os::held::MoveWatch::new()),
            video: std::sync::atomic::AtomicBool::new(false),
            unstick_ms: std::sync::atomic::AtomicU64::new(0),
            escape_backoff: Mutex::new(lb_os::held::Backoff::new(300, 2_000, 2_000, 10_000)),
            unstick_backoff: Mutex::new(lb_os::held::Backoff::new(300, 2_000, 1_000, 8_000)),
            reach_ms: std::sync::atomic::AtomicU64::new(0),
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
        let old = self.0.area();
        let got = self.0.grab_changed(timeout_ms);
        // 보는 도중 해상도·회전·도킹이 바뀌었다: 커서·터치 좌표도 그림과 같은 영역으로 맞춘다.
        if self.0.area() != old {
            if let Some(b) = BACKEND.get() {
                b.set_mon(self.0.area());
            }
        }
        match got {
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
    fn recycle(&mut self, buf: Vec<u8>) {
        self.0.recycle(buf)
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
        force_key: bool,
    ) -> Result<Vec<lb_net::screen_source::VideoUnit>, String> {
        Ok(self
            .0
            .encode(nv12, force_key)?
            .into_iter()
            .map(|u| lb_net::screen_source::VideoUnit {
                data: u.data,
                key: u.key,
            })
            .collect())
    }
    fn set_bitrate(&mut self, bps: u32) {
        self.0.set_bitrate(bps)
    }
    fn hardware(&self) -> bool {
        self.0.is_hardware()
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
        self.set_mon(cap.area());
        self.video.store(true, std::sync::atomic::Ordering::Relaxed);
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

    /// 화면을 열기 전·잠금 화면에서는 표본이 비지만 할 줄은 안다(폰에 커서가 없는 세션이 되지 않게).
    fn has_cursor(&self) -> bool {
        true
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

    fn note_batch(&self, rel: u64, abs: u64, passed: u64) {
        let state = app_window_state();
        diag(|d, now| {
            d.timeline.batch(now, rel, abs, passed);
            d.timeline.app(now, state);
        });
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
                let press = matches!(ev.get("a").and_then(Value::as_str), Some("down" | "up"));
                self.move_abs(x, y, virt, !press);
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
                    // 먹히는지는 절대 좌표처럼 다음 이동 때 본다([`lb_os::held::MoveWatch`]). 전에는 0.08초마다 멈춰 확인해 빠른 이동이 뭉쳤다.
                    let at = (!dragging).then(lb_os::grab::cursor_pos).flatten();
                    let want = at.zip(area).map(|(at, area)| {
                        (at, lb_os::keys::offset_clamped(at, (dx, dy), area), area)
                    });
                    let stuck = want.is_some_and(|(at, want, _)| {
                        self.watch_move(Some(at), want) == lb_os::held::MoveSeen::Stuck
                    });
                    let ok = if dragging {
                        lb_os::mouse_move_rel_in(dx, dy, area)
                    } else {
                        lb_os::mouse_move_by(dx, dy, area)
                    };
                    self.note(ok);
                    let check = stuck || (!ok && self.reach_due());
                    if let Some((at, want, area)) = want.filter(|_| check) {
                        self.check_reach(ok, at, want, "커서가 안 움직임", &|| {
                            let now = lb_os::grab::cursor_pos().unwrap_or(at);
                            lb_os::mouse_move_by(want.0 - now.0, want.1 - now.1, Some(area));
                        });
                    }
                }
            }
            // 폰 [가운데] 버튼: 눌린 입력을 전부 놓고 커서를 보고 있는 모니터 가운데로(포인터 상태 초기화).
            Some("center") => {
                self.release_all();
                lb_os::center_cursor(mon);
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
                self.move_abs(x, y, virt, false);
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
                    // Ctrl+휠(확대·축소). 폰이 이미 Ctrl 을 누르고 있으면 그대로 두고, 우리가 누른 것만 반드시 뗀다.
                    let ctrl = scroll_with_ctrl(ev)
                        && !self.input.lock().is_ok_and(|t| t.key_held(VK_CONTROL));
                    if ctrl {
                        self.key(VK_CONTROL, true);
                    }
                    self.note(lb_os::mouse_wheel(dy));
                    if ctrl {
                        self.key(VK_CONTROL, false);
                    }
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
            if let Some(ctx) = self.quick_context() {
                let desk = lb_os::input_desktop();
                diag(|d, now| d.context(ctx, desk, now));
            }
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
    /// 찍는 영역을 좌표 셈과 화면 크기 안내에 쓴다.
    fn set_mon(&self, m: Mon) {
        if let Ok(mut g) = self.mon.lock() {
            *g = m;
        }
        CAPTURE_SIZE.store(
            (m.2.max(0) as u64) << 32 | m.3.max(0) as u64,
            std::sync::atomic::Ordering::Relaxed,
        );
    }

    /// 조종할 모니터 영역. 모르면(영상 없는 세션 등) 지금 마우스가 있는 모니터로 채운다([`lb_os::held::ensure_mon`]).
    fn ensure_mon(&self) -> Mon {
        let Ok(mut m) = self.mon.lock() else {
            return (0, 0, 0, 0);
        };
        let cur = lb_os::held::ensure_mon(&mut m, probe_mon);
        // 화면 보기는 찍는 쪽이 바뀐 영역을 알려 준다([`Self::set_mon`]). 영상 없는 세션은 여기서 1초에 한 번 본다.
        if !self.video.load(std::sync::atomic::Ordering::Relaxed) {
            let now = lb_os::grab::now_ms();
            if let Some(new) = self
                .mon_watch
                .lock()
                .ok()
                .and_then(|mut w| w.changed(now, cur, || lb_os::monitor_area(cur)))
            {
                *m = new;
            }
        }
        *m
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
        if self.unstick_backoff.lock().is_ok_and(|b| !b.ready(now)) {
            return;
        }
        let (front, minimized) = lb_os::front_state();
        if !lb_os::held::foreground_is_stuck(front != 0, minimized) {
            return;
        }
        let before = lb_os::input_context();
        if let Some(ok) = lb_os::focus_desktop_if_stuck() {
            if let Ok(mut b) = self.unstick_backoff.lock() {
                b.done(ok, now);
            }
            diag(|d, now| {
                d.unstick(ok);
                if !ok {
                    d.remember(
                        "내려간 창에서 바탕화면으로 넘기기가 거절됨",
                        before.clone(),
                        now,
                    );
                }
            });
        }
    }

    /// 절대 좌표 이동. 커서가 안 갔으면 진단에 적는다.
    /// `streaming`(이어지는 이동)이면 멈춰서 확인하지 않는다([`lb_os::held::MoveWatch`]): 확인을 기다리는 0.015초 동안
    /// 온 위치가 하나로 합쳐져 커서가 툭툭 건너뛰었다. 누르기·떼기·클릭은 자리가 맞아야 하므로 그대로 확인한다.
    fn move_abs(&self, x: i32, y: i32, virt: (i32, i32, i32, i32), streaming: bool) {
        let px = virt.0 + (x as i64 * virt.2 as i64 / 65536) as i32;
        let py = virt.1 + (y as i64 * virt.3 as i64 / 65536) as i32;
        let cursor = lb_os::grab::cursor_pos();
        let stuck = self.watch_move(cursor, (px, py)) == lb_os::held::MoveSeen::Stuck;
        let ok = lb_os::mouse_move_abs(x, y);
        self.note(ok);
        // 이어지는 이동은 실패가 잇달아도 매번 멈춰 확인하지 않는다(0.08초에 한 번).
        let check = if streaming {
            stuck || (!ok && self.reach_due())
        } else {
            !ok || self.reach_due()
        };
        if !check {
            return;
        }
        self.check_reach(
            ok,
            cursor.unwrap_or((px, py)),
            (px, py),
            "커서가 지정한 곳으로 안 감",
            &|| {
                lb_os::mouse_move_abs(x, y);
            },
        );
    }

    /// 이동을 넣기 직전에 앞의 이동이 먹혔는지 본다(기다리지 않는다). 먹혔으면 막힘 안내를 거둔다.
    fn watch_move(&self, cursor: Option<(i32, i32)>, want: (i32, i32)) -> lb_os::held::MoveSeen {
        use lb_os::held::MoveSeen;
        let now = lb_os::grab::now_ms();
        let seen = self
            .moves
            .lock()
            .map_or(MoveSeen::Unsure, |mut m| m.next(cursor, want, now));
        if seen == MoveSeen::Arrived {
            if let Ok(mut b) = BLOCKER.lock() {
                *b = None;
            }
            if let Ok(mut t) = self.input.lock() {
                t.note_reach(false, now);
            }
        }
        seen
    }

    /// 이번 이동에서 도착을 확인할 차례인가(0.08초에 한 번). 확인은 창·데스크톱을 물어봐 느려서 이동마다 하지 않는다.
    fn reach_due(&self) -> bool {
        use std::sync::atomic::Ordering::Relaxed;
        let now = lb_os::grab::now_ms();
        if now.saturating_sub(self.reach_ms.load(Relaxed)) < 80 {
            return false;
        }
        self.reach_ms.store(now, Relaxed);
        true
    }

    /// 커서가 `want` 에 갔는지 보고, 안 갔고 앞 창이 입력을 받지 않는 창이면 풀어 본 뒤(`retry` 로 다시 옮김) 결과를 남긴다.
    fn check_reach(
        &self,
        ok: bool,
        at: (i32, i32),
        want: (i32, i32),
        what: &'static str,
        retry: &dyn Fn(),
    ) {
        let there = || {
            let at = lb_os::cursor_state().map(|c| (c.x, c.y));
            lb_os::held::cursor_arrived(at, want)
        };
        let mut arrived = ok && there();
        if !arrived {
            // 커서 반영이 한 박자 늦을 수 있다.
            std::thread::sleep(std::time::Duration::from_millis(15));
            arrived = there();
        }
        let now = lb_os::grab::now_ms();
        // 잠금 화면·UAC(보안 데스크톱)는 원래 입력이 안 들어간다: 막힌 창으로 세거나 탈출을 시도하지 않는다.
        if lb_os::input_desktop().is_some_and(|d| d != "Default") {
            return;
        }
        if arrived {
            // 원래 그 자리였으면 '갔다'는 증거가 아니다(막힘 안내를 지우지도, 연속 기록을 끊지도 않는다).
            if !lb_os::held::cursor_arrived(Some(at), want) {
                if let Ok(mut b) = BLOCKER.lock() {
                    *b = None;
                }
                if let Ok(mut t) = self.input.lock() {
                    t.note_reach(false, now);
                }
            }
            return;
        }
        let before = lb_os::input_context();
        let front = lb_os::front_info();
        let own = lb_os::own_integrity();
        let blocked = front
            .as_ref()
            .is_none_or(|f| f.blocks(own) || f.minimized || !f.visible);
        if !blocked {
            diag(|d, now| d.failed(what, before.clone(), now));
            return;
        }
        let who = front
            .as_ref()
            .map_or("앞 창 없음".to_string(), |f| f.describe());
        let mut escaped = None;
        // 거듭 흔들지 않게 간격을 둔다([`lb_os::held::Backoff`]): 풀렸으면 0.3초(곧바로 또 막히면 2초까지), 못 풀었으면 2~10초 뒤에 다시.
        // 사용자가 그 창을 쓰는 중(커서가 그 위)이면 안내만 하고 앞 창을 바꾸지 않는다.
        if self.escape_backoff.lock().is_ok_and(|b| b.ready(now)) && !lb_os::front_in_use() {
            let e = lb_os::escape_blocker(&mut || {
                retry();
                there()
            });
            if let Ok(mut b) = self.escape_backoff.lock() {
                b.done(e.worked.is_some(), lb_os::grab::now_ms());
            }
            escaped = Some(e);
        }
        let solved = escaped.as_ref().is_some_and(|e| e.worked.is_some());
        let product = front.as_ref().and_then(|f| f.security());
        if let Ok(mut t) = self.input.lock() {
            t.note_security(product.map(|p| {
                if p == lb_os::selfdiag::AHNLAB {
                    "ahnlab"
                } else {
                    "security"
                }
            }));
            t.note_reach(!solved, lb_os::grab::now_ms());
        }
        let line = escaped.as_ref().map(|e| e.line());
        diag(|d, now| {
            d.failed(what, before.clone(), now);
            if let Some(line) = &line {
                d.remember(format!("막은 창 {who} → {line}"), before.clone(), now);
                d.escaped(line.clone());
            }
        });
        if let (false, Some(f)) = (solved, front.as_ref().filter(|f| f.blocks(own))) {
            blocked_by(match f.security() {
                Some(p) => lb_os::selfdiag::security_advice(p),
                None => {
                    let mut text = format!("'{}' 프로그램 때문에 폰 마우스가 막혔어요.", f.name());
                    if let Some(p) = lb_os::running_security() {
                        text.push_str(&format!(" 실행 중인 {p} 때문일 수 있어요."));
                    }
                    text
                }
            });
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
        // 앞 창이 그대로면 앞서 알아낸 것을 쓴다. 새로 알아보는 일(2초에 한 번·앞 창이 바뀐 때)은 다른 스레드에 맡긴다:
        // 프로그램을 열어 보는 일은 보안 프로그램이 있으면 느려서, 입력 스레드에서 하면 커서가 끊긴다.
        let (id, _) = lb_os::front_state();
        let known = self
            .fg_seen
            .lock()
            .ok()
            .and_then(|s| (s.0 == id && s.1 != 0).then(|| (s.1, s.2, s.3.clone())));
        let old = known
            .as_ref()
            .is_none_or(|(at, ..)| now.saturating_sub(*at) >= 2_000);
        if let Some((_, elevated, front)) = known {
            self.note_front(elevated, front);
        } else if let Ok(mut t) = self.input.lock() {
            // 아직 모르는 창이다: 앞 창에서 센 '막힘'이 이어지지 않게 끊는다.
            t.note_foreground(None, now);
        }
        if let Some(ticket) = old.then(|| self.fg_busy.take(now)).flatten() {
            let spawned = BACKEND.get().cloned().is_some_and(|b| {
                std::thread::Builder::new()
                    .name("lb-front".into())
                    .spawn(move || {
                        b.look_at_front();
                        b.fg_busy.done(ticket);
                    })
                    .is_ok()
            });
            if !spawned {
                self.look_at_front();
                self.fg_busy.done(ticket);
            }
        }
    }

    fn note_front(&self, elevated: Option<bool>, front: String) {
        diag(|d, now| {
            d.timeline.front(now, front);
            d.elevated(elevated);
        });
        if let Ok(mut t) = self.input.lock() {
            t.note_foreground(elevated, lb_os::grab::now_ms());
        }
    }

    /// 앞 창의 권한과 이름을 새로 알아본다(느릴 수 있다: 입력 스레드에서 부르지 않는다).
    fn look_at_front(&self) {
        lb_os::dpi::make_thread_aware();
        let (id, _) = lb_os::front_state();
        let elevated = lb_os::grab::foreground_elevation();
        let ctx = lb_os::input_context();
        // 알아보는 사이 앞 창이 바뀌었으면 두 창이 섞였을 수 있다: 버리고 다음 차례에 다시 본다.
        if lb_os::front_state().0 != id {
            return;
        }
        let front = ctx
            .window
            .as_ref()
            .and_then(|w| w.exe.clone())
            .unwrap_or_else(|| "없음".into());
        if let Ok(mut s) = self.fg_seen.lock() {
            *s = (id, lb_os::grab::now_ms(), elevated, front.clone());
        }
        self.note_front(elevated, front);
        let desk = lb_os::input_desktop();
        diag(|d, now| {
            // 새로 알아냈을 때만(2초에 한 번) 적는다: 같은 기록은 어차피 2초에 하나만 남는다.
            if elevated == Some(true) {
                d.remember("앞 창이 관리자 권한(입력이 버려짐)", ctx.clone(), now);
            }
            d.context(ctx, desk, now);
        });
    }

    /// 지금 커서와 앞 창. 앞 창 이름은 `sample_foreground` 가 알아 둔 것을 쓴다(프로그램을 다시 열어 보면 이동이 끊긴다).
    /// 앞 창이 바뀌어 아직 모르면 `None`: 알아보는 스레드([`Self::look_at_front`])가 대신 적는다. 창 종류(class)는 이 글에 쓰이지 않아 비운다.
    fn quick_context(&self) -> Option<lb_os::held::InputContext> {
        let (id, minimized) = lb_os::front_state();
        let exe = match self.fg_seen.lock() {
            Ok(s) if s.0 == id && s.1 != 0 => Some(s.3.clone()).filter(|n| n != "없음"),
            _ => return None,
        };
        Some(lb_os::held::InputContext {
            cursor: lb_os::grab::cursor_pos(),
            window: (id != 0).then_some(lb_os::held::FrontWindow {
                exe,
                class: None,
                minimized,
            }),
        })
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
            &self.fg_busy,
            &self.mon_watch,
            &self.unstick_ms,
            &self.escape_backoff,
            &self.unstick_backoff,
            &self.reach_ms,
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
    #[cfg(windows)]
    let _ = APP.set(handle.clone());
    // 입력 주입·앞 창 전환은 전용 스레드에서: 한 번의 주입이 멈춰도 폰 연결(화면·커서·핑)은 계속 돈다.
    let backend = Arc::new(OsBackend::new());
    #[cfg(windows)]
    let _ = BACKEND.set(backend.clone());
    let queued = Arc::new(QueuedBackend::new(backend));
    let _ = INPUT_QUEUE.set(queued.clone());
    let watch_app = handle.clone();
    let svc = ScreenSourceService::new(queued, Arc::new(EngineSink(handle)), enabled);
    // 화면 열기(최대 1.5초 넘게)가 폰 연결 스레드의 입력·핑·송신을 멈추지 않게.
    svc.start_in_background();
    // 폰과 연결이 끊겼는데 세션이 남아 다음 시작이 '사용 중'으로 막히거나 버튼이 눌린 채 남는 일을 막는다(창이 숨겨져 있어도 도는 스레드).
    let weak = Arc::downgrade(&svc);
    let _ = std::thread::Builder::new()
        .name("lb-screen-watch".into())
        .spawn(move || loop {
            std::thread::sleep(std::time::Duration::from_secs(1));
            let Some(s) = weak.upgrade() else { return };
            s.check_link();
            note_app_window(&watch_app);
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

/// 자가 진단이 모니터 영역을 읽는 곳.
#[cfg(windows)]
static BACKEND: std::sync::OnceLock<Arc<OsBackend>> = std::sync::OnceLock::new();

/// 마지막으로 폰 마우스를 막은 것의 안내 글, 시각 ms, 알림을 띄운 시각.
static BLOCKER: std::sync::Mutex<Option<(String, u64, u64)>> = std::sync::Mutex::new(None);
#[cfg(windows)]
static APP: std::sync::OnceLock<AppHandle> = std::sync::OnceLock::new();

/// 안내 글을 기억하고, 창을 내려 둔 상태에서도 보이게 알림 창을 띄운다(같은 글은 1분에 한 번).
#[cfg(windows)]
fn blocked_by(message: String) {
    let now = diag_now();
    let Ok(mut b) = BLOCKER.lock() else { return };
    let shown = b
        .as_ref()
        .filter(|(n, _, at)| *n == message && now.saturating_sub(*at) < 60_000)
        .map(|x| x.2);
    *b = Some((message.clone(), now, shown.unwrap_or(now)));
    drop(b);
    if shown.is_some() {
        return;
    }
    let Some(app) = APP.get().cloned() else {
        return;
    };
    let _ = std::thread::Builder::new()
        .name("lb-blocked-toast".into())
        .spawn(move || {
            if let Some(p) = app.try_state::<PairApp>() {
                p.toasts.try_show(lb_net::notify_mirror::Incoming {
                    device_id: String::new(),
                    app_name: "LinkBridge".into(),
                    title: "폰 마우스가 막혔어요".into(),
                    text: format!(
                        "{message} 지금은 터치패드로 바탕화면 빈 곳을 한 번 누르면 풀려요."
                    ),
                    app_only: false,
                });
            }
        });
}

/// 폰 마우스를 막은 프로그램이 있었으면 한 줄(노트북 [조종 허용] 화면에 크게 보인다).
#[tauri::command]
pub fn screen_blocker() -> Option<String> {
    let b = BLOCKER.lock().ok()?;
    let (message, at, _) = b.as_ref()?;
    Some(format!(
        "{message} ({}초 전)",
        diag_now().saturating_sub(*at) / 1000
    ))
}

/// LinkBridge 창 상태(0 보임, 1 내려감, 2 트레이). 감시 스레드가 1초마다 적는다(연결 스레드에서 창에 묻지 않게).
static APP_WINDOW: std::sync::atomic::AtomicU8 = std::sync::atomic::AtomicU8::new(0);

#[cfg_attr(not(windows), allow(dead_code))]
fn app_window_state() -> &'static str {
    match APP_WINDOW.load(std::sync::atomic::Ordering::Relaxed) {
        1 => "내려감",
        2 => "트레이",
        _ => "보임",
    }
}

fn note_app_window(app: &AppHandle) {
    let Some(w) = app.get_webview_window("main") else {
        return;
    };
    let state = if !w.is_visible().unwrap_or(true) {
        2
    } else {
        u8::from(w.is_minimized().unwrap_or(false))
    };
    APP_WINDOW.store(state, std::sync::atomic::Ordering::Relaxed);
}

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
    input_diag_text(&app)
}

fn input_diag_text(app: &PairApp) -> String {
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
    let lines = DIAG
        .lock()
        .map(|d| d.timeline.lines(diag_now()))
        .unwrap_or_default();
    out.push_str("\n최근 2분(5초 칸)\n  ");
    out.push_str(&lines.join("\n  "));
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

#[cfg(any(windows, test))]
const VK_CONTROL: u16 = 0x11;

/// 스크롤 이벤트의 `mods` 에 `ctrl` 이 있는가. 다른 보조 키는 스크롤에 붙이지 않는다.
#[cfg(any(windows, test))]
fn scroll_with_ctrl(ev: &Value) -> bool {
    ev.get("mods")
        .and_then(Value::as_array)
        .is_some_and(|a| a.iter().any(|m| m.as_str() == Some("ctrl")))
}

/// 마우스 자가 진단: 3초 뒤 모든 창(이 앱 포함)을 내리고 폰 입력과 같은 길로 마우스를 움직여 보고, 창을 되돌린 뒤 결과 글을 돌려준다.
#[tauri::command]
pub async fn mouse_selfdiag(app: AppHandle) -> SelfDiag {
    tauri::async_runtime::spawn_blocking(move || run_selfdiag(&app))
        .await
        .unwrap_or_else(|_| SelfDiag {
            text: "진단을 끝내지 못했어요. 앱을 껐다 켜고 다시 눌러 주세요.".into(),
            need_admin: false,
        })
}

#[derive(serde::Serialize)]
pub struct SelfDiag {
    text: String,
    need_admin: bool,
}

#[cfg(not(windows))]
fn run_selfdiag(_app: &AppHandle) -> SelfDiag {
    SelfDiag {
        text: "마우스 자가 진단은 Windows에서만 돼요.".into(),
        need_admin: false,
    }
}

#[cfg(windows)]
fn run_selfdiag(app: &AppHandle) -> SelfDiag {
    use lb_os::selfdiag::{Report, Step};
    use std::time::{Duration, Instant};
    let sleep = |ms| std::thread::sleep(Duration::from_millis(ms));
    lb_os::dpi::make_thread_aware();
    let Some(queue) = INPUT_QUEUE.get() else {
        return SelfDiag {
            text: "입력 준비가 아직 안 됐어요. 잠시 뒤 다시 눌러 주세요.".into(),
            need_admin: false,
        };
    };
    sleep(3000);
    let mut r = Report {
        before: lb_os::front_info(),
        self_elevated: lb_os::cmdrun::self_is_elevated(),
        own_integrity: lb_os::own_integrity(),
        security_running: lb_os::running_security(),
        ..Report::default()
    };
    // 실패 기록은 시험 입력이 섞이기 전의 것.
    if let Ok(d) = DIAG.lock() {
        (r.history, r.history_elevated) = d.history(diag_now());
    }
    let window = app.get_webview_window("main");
    let all = lb_os::shell_minimize_all(false);
    sleep(700);
    if let Some(w) = &window {
        let _ = w.minimize();
    }
    sleep(1000);
    r.minimized = lb_os::front_info();
    r.under = lb_os::under_cursor_info();
    // 시험 중에는 곧바로 '막힘 풀기'를 시도하게 하고, 그 결과만 읽는다.
    if let Some(b) = BACKEND.get() {
        if let Ok(mut b) = b.escape_backoff.lock() {
            b.reset();
        }
    }
    let _ = DIAG.lock().map(|mut d| d.take_escape());
    r.desktop = lb_os::input_desktop();

    // 폰이 보내는 것과 같은 이벤트를 같은 입력 스레드에 넣고, 끝날 때까지 기다린다.
    let send = |ev: Value| -> bool {
        queue.inject(&ev);
        let end = Instant::now() + Duration::from_secs(3);
        while queue.pending() > 0 && Instant::now() < end {
            sleep(20);
        }
        sleep(150);
        queue.pending() == 0
    };
    let cursor = || lb_os::input_context().cursor;
    let show = |c: Option<(i32, i32)>| {
        c.map_or("읽을 수 없음".to_string(), |(x, y)| format!("{x},{y}"))
    };
    let screen = probe_mon();
    r.screen = screen.unwrap_or_else(lb_os::virtual_desktop);

    let start = cursor();
    let done = send(serde_json::json!({"k": "ptr", "a": "move", "x": 5000, "y": 5000}));
    let at = cursor();
    let mon = BACKEND.get().map_or(r.screen, |b| b.ensure_mon());
    let center = (mon.0 + mon.2 / 2, mon.1 + mon.3 / 2);
    r.steps.push(Step {
        name: "마우스를 화면 가운데로(절대 이동)",
        ok: done && lb_os::held::cursor_arrived(at, center),
        detail: format!(
            "{} → {} (가야 할 곳 {},{})",
            show(start),
            show(at),
            center.0,
            center.1
        ),
    });

    let done = send(serde_json::json!({"k": "rel", "dx": 60, "dy": 40}));
    let moved = cursor();
    r.steps.push(Step {
        name: "마우스 조금 움직이기(상대 이동)",
        ok: done && at.is_some_and(|a| lb_os::held::cursor_arrived(moved, (a.0 + 60, a.1 + 40))),
        detail: format!("{} → {}", show(at), show(moved)),
    });

    let sent = lb_os::mouse_move_rel(-30, -20);
    sleep(200);
    let after = cursor();
    r.steps.push(Step {
        name: "윈도 입력 보내기(SendInput)",
        ok: sent && after.is_some() && after != moved,
        detail: format!(
            "{} · {} → {}",
            if sent { "받아들임" } else { "거절됨" },
            show(moved),
            show(after)
        ),
    });

    // 누르기 시험은 커서 밑이 바탕화면일 때만 한다(그 자리에 버튼이 있으면 눌리므로).
    let on_desktop = lb_os::under_cursor_info()
        .and_then(|f| f.class)
        .is_some_and(|c| c == "Progman" || c == "WorkerW");
    if on_desktop {
        let done = send(serde_json::json!({"k": "btn", "b": "l", "a": "down"}));
        let down = lb_os::key_down(0x01);
        send(serde_json::json!({"k": "btn", "b": "l", "a": "up"}));
        let up = !lb_os::key_down(0x01);
        r.steps.push(Step {
            name: "왼쪽 버튼 누르고 떼기",
            ok: done && down && up,
            detail: format!(
                "누름 {} · 뗌 {}",
                if down { "보임" } else { "안 보임" },
                if up { "보임" } else { "안 보임" }
            ),
        });
    } else {
        r.steps.push(Step {
            name: "왼쪽 버튼 누르고 떼기",
            ok: true,
            detail: "커서 밑이 바탕화면이 아니라서 누르지 않음(시험 안 함)".into(),
        });
    }

    r.after = lb_os::front_info();
    r.escape = DIAG.lock().ok().and_then(|mut d| d.take_escape());
    r.clip = lb_os::clip_rect();
    if all {
        lb_os::shell_minimize_all(true);
        sleep(500);
    }
    crate::show_main(app);
    let (_, need_admin) = r.verdict();
    let mut text = r.render();
    text.push_str(&format!(
        "\n앱이 모은 진단 줄\n  {}\n",
        input_diag_text(&app.state::<PairApp>()).replace('\n', "\n  ")
    ));
    SelfDiag { text, need_admin }
}

/// 지금 LinkBridge 가 관리자 권한인가(그러면 버튼을 숨긴다).
#[tauri::command]
pub fn app_is_elevated() -> bool {
    cfg!(windows) && lb_os::cmdrun::self_is_elevated()
}

/// 관리자 권한으로 다시 시작: UAC 를 통과해 새 앱이 켜지면 이 앱은 끝낸다(새 앱은 이 앱이 끝날 때까지 기다린 뒤 뜬다).
#[tauri::command]
pub async fn restart_as_admin(app: AppHandle) -> Result<(), String> {
    let args = format!("{} {}", crate::WAIT_PID_ARG, std::process::id());
    tauri::async_runtime::spawn_blocking(move || lb_os::elevate::run_as_admin(&args))
        .await
        .map_err(|_| "다시 시작하지 못했어요.".to_string())??;
    crate::shutdown_all(&app);
    app.exit(0);
    Ok(())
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

    #[test]
    fn only_ctrl_is_attached_to_a_scroll() {
        use serde_json::json;
        assert!(super::scroll_with_ctrl(
            &json!({"k":"scroll","dy":1,"mods":["ctrl"]})
        ));
        for mods in [json!([]), json!(["alt", "shift", "win"]), json!("ctrl")] {
            assert!(!super::scroll_with_ctrl(&json!({"k":"scroll","mods":mods})));
        }
        assert_eq!(super::VK_CONTROL, 0x11);
    }
}
