//! 통합 입력(노트북 키보드·마우스로 연결된 폰을 조작, 규격 2.11, 메시지 0x0801~0x0807)의 노트북 쪽 세션.
//!
//! 안전 원칙(docs/연구개발-통합입력-전용창.md A.2):
//! - 노트북 입력 가로채기는 `lb-os`의 임대(lease)다. 이 모듈은 폰의 하트비트가 살아 있는 동안에만 임대를 갱신한다
//!   (별도 스레드, 원자 변수만). 폰이 끊기거나 이 모듈의 스레드가 멈춰도 2초 안에 입력이 노트북으로 돌아온다.
//! - 세션은 노트북에서 스위치를 켜고(기본 꺼짐) [시작]을 눌렀고, **폰이 허용한 뒤에만** 가장자리 넘김이 켜진다.
//! - 직접 연결(같은 Wi-Fi)만. 중계 경로에는 연결하지 않는다.
//! - 입력 내용(키·글자)은 로그·기록에 남기지 않는다. 숫자 통계만 센다.
pub mod codec;
pub mod layout;

use crate::link::FrameHandler;
use crate::screen_source::Sink;
use codec::{release_inputs, to_event_batches, RawIn};
use layout::{edge_hit, entry_anchor, return_point, Bounds, EdgeDetector, Side};
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
use lb_os::grab::{Chord, EndReason, GrabEvent};
use serde_json::{json, Value};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicU8, Ordering};
use std::sync::mpsc::{sync_channel, Receiver, RecvTimeoutError, SyncSender, TryRecvError};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

pub const FEATURE: &str = "unified_input";

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

/// 가로채기 손잡이(운영체제 쪽 구현은 src-tauri, 시험에서는 가짜).
pub trait GrabCtl: Send + Sync {
    /// 임대를 늘린다(원자 변수만 만진다). 이미 끝났으면 `false`.
    fn renew(&self) -> bool;
    /// 풀어 달라고 요청한다(즉시 돌아온다).
    fn release(&self);
}

/// 운영체제 접근(시험에서는 가짜).
pub trait UniOs: Send + Sync {
    /// 이 컴퓨터에서 가로채기가 되는가(Windows만).
    fn supported(&self) -> bool;
    fn cursor_pos(&self) -> Option<(i32, i32)>;
    /// 가상 데스크톱 바깥 영역.
    fn bounds(&self) -> Bounds;
    /// 지금 가로채면 안 되는 이유(관리자 권한 창·전체화면 게임·발표·잠금). 쉬운 말.
    fn blocked_reason(&self) -> Option<String>;
    /// 입력 가로채기를 시작한다. 실패 이유는 쉬운 말.
    fn grab(
        &self,
        anchor: (i32, i32),
        chord: Chord,
        tx: SyncSender<GrabEvent>,
    ) -> Result<Box<dyn GrabCtl>, String>;
    fn warp(&self, x: i32, y: i32);
    /// 노트북 클립보드의 글자(없거나 비밀번호 관리자 등 보호 형식이면 `None`).
    fn clipboard_text(&self) -> Option<String>;
    /// 폰에서 받은 글자를 노트북 클립보드에 넣는다(폰 카드의 [노트북으로 복사 보내기]). 성공하면 `true`.
    fn set_clipboard_text(&self, _text: &str) -> bool {
        false
    }
    /// 노트북 화면의 "통합 입력 중" 표시 창. `Some(phase)`면 만들거나 갱신하고(`starting`·`armed`·`grabbing`), `None`이면 반드시 닫는다.
    /// 클릭 통과·포커스 안 받음·항상 위. `emergency`는 중단 단축키 안내 글자.
    fn badge(&self, _phase: Option<&str>, _emergency: &str) {}
}

/// 시간 설정(시험에서는 짧게).
#[derive(Clone, Debug)]
pub struct UniTiming {
    /// 폰의 허용을 기다리는 시간.
    pub accept_wait_ms: u64,
    pub beat_ms: u64,
    /// 이 시간 동안 폰에서 아무것도 안 오면 세션을 끝낸다.
    pub dead_ms: u64,
    /// 임대 갱신은 폰의 마지막 신호가 이 시간 안일 때만 한다.
    pub renew_stale_ms: u64,
    pub dwell_ms: u64,
    pub poll_ms: u64,
    pub cooldown_ms: u64,
    pub frame_ms: u64,
}

impl Default for UniTiming {
    fn default() -> Self {
        UniTiming {
            accept_wait_ms: 15_000,
            beat_ms: 250,
            dead_ms: 1_500,
            renew_stale_ms: 1_000,
            dwell_ms: 350,
            poll_ms: 8,
            cooldown_ms: 2_000,
            frame_ms: 8,
        }
    }
}

const PH_IDLE: u8 = 0;
const PH_STARTING: u8 = 1;
const PH_ARMED: u8 = 2;
const PH_GRABBING: u8 = 3;

fn phase_name(p: u8) -> &'static str {
    match p {
        PH_STARTING => "starting",
        PH_ARMED => "armed",
        PH_GRABBING => "grabbing",
        _ => "idle",
    }
}

/// 화면(노트북 앱 카드)에 보여 줄 상태. 입력 내용은 없다.
#[derive(Debug, Clone, PartialEq, serde::Serialize)]
pub struct UniView {
    pub supported: bool,
    pub enabled: bool,
    /// `idle`·`starting`·`armed`·`grabbing`.
    pub phase: String,
    pub device_id: String,
    pub side: String,
    /// 마지막 안내(쉬운 말, 없으면 빈 문자열).
    pub message: String,
    /// 긴급 복귀 단축키 표기.
    pub emergency: String,
    /// 폰이 알린 화면 상태: `on`·`off`·`locked`(모르면 빈 문자열).
    pub phone_screen: String,
    /// 폰의 비밀번호 칸에 포커스가 있다(이때는 키를 보내지 않는다).
    pub phone_sensitive: bool,
    pub phone_lang: String,
    /// 지금까지 보낸 입력 묶음 수(숫자만).
    pub frames_sent: u64,
}

struct Sess {
    uni_id: String,
    device: String,
    side: Side,
    phase: AtomicU8,
    stop: AtomicBool,
    peer_stop: AtomicBool,
    stop_reason: Mutex<String>,
    last_rx: AtomicU64,
    accepted: AtomicBool,
    clip_ok: AtomicBool,
    return_req: Mutex<Option<u16>>,
    sensitive: AtomicBool,
    screen: Mutex<String>,
    lang: Mutex<String>,
    seq: AtomicU64,
}

struct Inner {
    sink: Arc<dyn Sink>,
    os: Arc<dyn UniOs>,
    timing: UniTiming,
    enabled: AtomicBool,
    sess: Mutex<Option<Arc<Sess>>>,
    message: Mutex<String>,
    frames_sent: AtomicU64,
    base: Instant,
    chord: Chord,
}

pub struct UniService {
    inner: Arc<Inner>,
}

fn rand_hex(n: usize) -> String {
    let mut b = vec![0u8; n];
    if getrandom::getrandom(&mut b).is_err() {
        let t = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(1);
        for (i, x) in b.iter_mut().enumerate() {
            *x = (t >> ((i % 16) * 8)) as u8;
        }
    }
    b.iter().map(|x| format!("{x:02x}")).collect()
}

fn new_uuid() -> String {
    let h = rand_hex(16);
    format!(
        "{}-{}-4{}-a{}-{}",
        &h[0..8],
        &h[8..12],
        &h[13..16],
        &h[17..20],
        &h[20..32]
    )
}

impl UniService {
    pub fn new(sink: Arc<dyn Sink>, os: Arc<dyn UniOs>, enabled: bool) -> UniService {
        UniService::with_timing(sink, os, enabled, UniTiming::default())
    }

    pub fn with_timing(
        sink: Arc<dyn Sink>,
        os: Arc<dyn UniOs>,
        enabled: bool,
        timing: UniTiming,
    ) -> UniService {
        UniService {
            inner: Arc::new(Inner {
                sink,
                os,
                timing,
                enabled: AtomicBool::new(enabled),
                sess: Mutex::new(None),
                message: Mutex::new(String::new()),
                frames_sent: AtomicU64::new(0),
                base: Instant::now(),
                chord: Chord::default(),
            }),
        }
    }

    pub fn enabled(&self) -> bool {
        self.inner.enabled.load(Ordering::SeqCst)
    }

    /// 허용 스위치. 끄는 순간 진행 중인 세션을 끝내고 입력을 노트북으로 돌려준다.
    pub fn set_enabled(&self, on: bool) {
        self.inner.enabled.store(on, Ordering::SeqCst);
        if !on {
            self.stop("user");
        }
    }

    /// 세션을 시작한다(노트북 카드의 [시작]). 폰이 허용해야 가장자리 넘김이 켜진다.
    pub fn start(&self, device_id: &str, side: Side) -> Result<(), String> {
        let i = &self.inner;
        if !i.enabled.load(Ordering::SeqCst) {
            return Err("먼저 \"폰을 키보드·마우스로 조작\" 스위치를 켜 주세요.".into());
        }
        if !i.os.supported() {
            return Err("이 컴퓨터에서는 아직 지원하지 않아요(Windows만).".into());
        }
        let uni_id = new_uuid();
        let s = Arc::new(Sess {
            uni_id: uni_id.clone(),
            device: device_id.to_string(),
            side,
            phase: AtomicU8::new(PH_STARTING),
            stop: AtomicBool::new(false),
            peer_stop: AtomicBool::new(false),
            stop_reason: Mutex::new(String::new()),
            last_rx: AtomicU64::new(i.now()),
            accepted: AtomicBool::new(false),
            clip_ok: AtomicBool::new(false),
            return_req: Mutex::new(None),
            sensitive: AtomicBool::new(false),
            screen: Mutex::new(String::new()),
            lang: Mutex::new(String::new()),
            seq: AtomicU64::new(0),
        });
        {
            let mut g = lock(&i.sess);
            if g.is_some() {
                return Err("이미 진행 중이에요.".into());
            }
            *g = Some(s.clone());
        }
        *lock(&i.message) = String::new();
        let body = json!({
            "uni_id": uni_id, "v": 1,
            "layout": {"peer_side": side.as_str()},
            "emergency": i.chord.label(),
            "caps": {"ime": ["hangul2"], "clip": true},
        });
        if !i.sink.send_ctl(
            device_id,
            MsgType::UniStart,
            Message::Other(MsgType::UniStart, body),
        ) {
            *lock(&i.sess) = None;
            return Err("폰과 같은 Wi-Fi로 연결돼 있지 않아요.".into());
        }
        i.os.badge(Some("starting"), &i.chord.label());
        let inner = self.inner.clone();
        let spawned = std::thread::Builder::new()
            .name("lb-uni".into())
            .spawn(move || inner.run(s));
        if spawned.is_err() {
            *lock(&i.sess) = None;
            i.os.badge(None, "");
            return Err("시작하지 못했어요.".into());
        }
        Ok(())
    }

    /// 세션을 끝낸다(카드의 [중단]·스위치 끔). 입력이 즉시 노트북으로 돌아온다.
    pub fn stop(&self, reason: &str) {
        if let Some(s) = lock(&self.inner.sess).clone() {
            *lock(&s.stop_reason) = reason.to_string();
            s.stop.store(true, Ordering::SeqCst);
        }
    }

    pub fn view(&self) -> UniView {
        let i = &self.inner;
        let s = lock(&i.sess).clone();
        UniView {
            supported: i.os.supported(),
            enabled: i.enabled.load(Ordering::SeqCst),
            phase: s
                .as_ref()
                .map_or("idle", |s| phase_name(s.phase.load(Ordering::SeqCst)))
                .to_string(),
            device_id: s.as_ref().map(|s| s.device.clone()).unwrap_or_default(),
            side: s
                .as_ref()
                .map(|s| s.side.as_str().to_string())
                .unwrap_or_default(),
            message: lock(&i.message).clone(),
            emergency: i.chord.label(),
            phone_screen: s
                .as_ref()
                .map(|s| lock(&s.screen).clone())
                .unwrap_or_default(),
            phone_sensitive: s
                .as_ref()
                .is_some_and(|s| s.sensitive.load(Ordering::SeqCst)),
            phone_lang: s
                .as_ref()
                .map(|s| lock(&s.lang).clone())
                .unwrap_or_default(),
            frames_sent: i.frames_sent.load(Ordering::Relaxed),
        }
    }
}

impl Inner {
    fn now(&self) -> u64 {
        self.base.elapsed().as_millis() as u64 + 1
    }

    /// 단계를 바꾸고 화면 표시 창에 알린다.
    fn set_phase(&self, s: &Sess, p: u8) {
        s.phase.store(p, Ordering::SeqCst);
        self.os.badge(Some(phase_name(p)), &self.chord.label());
    }

    fn say(&self, m: &str) {
        *lock(&self.message) = m.to_string();
    }

    fn send(&self, s: &Sess, t: MsgType, mut body: Value) -> bool {
        body["uni_id"] = Value::String(s.uni_id.clone());
        self.sink.send_ctl(&s.device, t, Message::Other(t, body))
    }

    fn send_inputs(&self, s: &Sess, input: &[RawIn]) {
        for batch in to_event_batches(input) {
            let seq = s.seq.fetch_add(1, Ordering::SeqCst) + 1;
            let body = json!({"session_id": s.uni_id, "seq": seq, "events": batch});
            self.sink.send_ctl(
                &s.device,
                MsgType::InputEvent,
                Message::Other(MsgType::InputEvent, body),
            );
            self.frames_sent.fetch_add(1, Ordering::Relaxed);
        }
    }

    fn send_beat(&self, s: &Sess, ack: u64) {
        self.send(s, MsgType::UniBeat, json!({"t": self.now(), "ack": ack}));
    }

    /// 세션 스레드 본체.
    fn run(self: Arc<Self>, s: Arc<Sess>) {
        let t = self.timing.clone();
        let t0 = self.now();
        // 1) 폰의 허용을 기다린다.
        while !s.accepted.load(Ordering::SeqCst) {
            if s.stop.load(Ordering::SeqCst) {
                return self.finish(&s, "user");
            }
            if self.now() - t0 > t.accept_wait_ms {
                self.say("폰이 응답하지 않았어요. 폰에서 허용했는지 확인해 주세요.");
                return self.finish(&s, "error");
            }
            std::thread::sleep(Duration::from_millis(20));
        }
        self.set_phase(&s, PH_ARMED);
        s.last_rx.store(self.now(), Ordering::SeqCst);
        self.say("");
        // 2) 가장자리 넘김 대기.
        let mut det = EdgeDetector::new(t.dwell_ms);
        let mut next_beat = 0u64;
        // 가장자리에 닿아 있는 동안(머무름 시간)부터 빠른 읽기를 켜 둔다: 넘긴 첫 입력부터 안 늦게, 평소에는 노트북이 쉬게.
        let mut fast = false;
        loop {
            let now = self.now();
            if s.stop.load(Ordering::SeqCst) {
                return self.finish(&s, "user");
            }
            if now.saturating_sub(s.last_rx.load(Ordering::SeqCst)) > t.dead_ms {
                self.say("폰과 연결이 끊겨 조작을 끝냈어요.");
                return self.finish(&s, "peer_gone");
            }
            if now >= next_beat {
                next_beat = now + t.beat_ms;
                self.send_beat(&s, s.seq.load(Ordering::SeqCst));
            }
            let hit = self
                .os
                .cursor_pos()
                .and_then(|c| edge_hit(s.side, self.os.bounds(), c));
            if hit.is_some() != fast {
                fast = hit.is_some();
                self.sink.set_input_fast(fast);
            }
            if let Some(pos) = det.update(now, hit) {
                match self.grabbing(&s, pos, &mut det) {
                    Exit::Armed => {}
                    Exit::Stop(r) => return self.finish(&s, r),
                }
                self.set_phase(&s, PH_ARMED);
                next_beat = 0;
                fast = false;
                self.sink.set_input_fast(false);
            }
            std::thread::sleep(Duration::from_millis(t.poll_ms));
        }
    }

    /// 가로채기 중 루프. 끝나면 어디로 갈지 돌려준다.
    fn grabbing(&self, s: &Arc<Sess>, pos: u16, det: &mut EdgeDetector) -> Exit {
        let t = self.timing.clone();
        let b = self.os.bounds();
        if let Some(why) = self.os.blocked_reason() {
            self.say(&why);
            det.cooldown(self.now(), t.cooldown_ms);
            return Exit::Armed;
        }
        {
            let scr = lock(&s.screen).clone();
            if !scr.is_empty() && scr != "on" {
                self.say("폰 화면이 꺼져 있거나 잠겨 있어요.");
                det.cooldown(self.now(), t.cooldown_ms);
                return Exit::Armed;
            }
        }
        *lock(&s.return_req) = None;
        let anchor = entry_anchor(s.side, b, pos);
        let (tx, rx) = sync_channel::<GrabEvent>(256);
        let ctl: Arc<dyn GrabCtl> = match self.os.grab(anchor, self.chord, tx) {
            Ok(c) => Arc::from(c),
            Err(m) => {
                self.say(&m);
                det.cooldown(self.now(), t.cooldown_ms);
                return Exit::Armed;
            }
        };
        self.set_phase(s, PH_GRABBING);
        self.sink.set_input_fast(true);
        self.say(&format!(
            "폰을 조작하는 중이에요. 노트북으로 돌아오기: {}",
            self.chord.label()
        ));
        // 임대 갱신: 세션 스레드와 별개의 스레드. 폰의 마지막 신호가 최근일 때만 갱신한다.
        let done = Arc::new(AtomicBool::new(false));
        {
            let (ctl, done, s) = (ctl.clone(), done.clone(), s.clone());
            let (base, stale) = (self.base, t.renew_stale_ms);
            let _ = std::thread::Builder::new()
                .name("lb-uni-lease".into())
                .spawn(move || {
                    while !done.load(Ordering::SeqCst) {
                        let now = base.elapsed().as_millis() as u64 + 1;
                        if now.saturating_sub(s.last_rx.load(Ordering::SeqCst)) <= stale
                            && !s.stop.load(Ordering::SeqCst)
                            && !ctl.renew()
                        {
                            return;
                        }
                        std::thread::sleep(Duration::from_millis(100));
                    }
                });
        }
        let seq = s.seq.fetch_add(1, Ordering::SeqCst) + 1;
        self.send(
            s,
            MsgType::UniFocus,
            json!({"seq": seq, "to": "peer", "edge": s.side.opposite().as_str(), "pos": pos, "reason": "edge"}),
        );
        if s.clip_ok.load(Ordering::SeqCst) {
            if let Some(text) = self.os.clipboard_text() {
                if !text.is_empty() && text.len() <= 32 * 1024 {
                    self.send(
                        s,
                        MsgType::UniClip,
                        json!({"clip_id": new_uuid(), "kind": "text", "text": text, "sensitive": false}),
                    );
                }
            }
        }
        let exit = self.pump(s, &ctl, &rx, det);
        done.store(true, Ordering::SeqCst);
        ctl.release();
        exit
    }

    fn pump(
        &self,
        s: &Arc<Sess>,
        ctl: &Arc<dyn GrabCtl>,
        rx: &Receiver<GrabEvent>,
        det: &mut EdgeDetector,
    ) -> Exit {
        let t = self.timing.clone();
        let mut next_beat = 0u64;
        let mut want_release: Option<Exit> = None;
        let mut release_at = 0u64;
        let mut return_pos: Option<u16> = None;
        let mut buf: Vec<RawIn> = Vec::new();
        loop {
            let now = self.now();
            // 끝낼 이유(우리 쪽): 사용자·스위치·폰 끊김·폰이 돌아가라고 함.
            if want_release.is_none() {
                if s.stop.load(Ordering::SeqCst) {
                    want_release = Some(Exit::Stop("user"));
                } else if now.saturating_sub(s.last_rx.load(Ordering::SeqCst)) > t.renew_stale_ms {
                    self.say("폰과 연결이 끊겨 노트북으로 돌아왔어요.");
                    want_release = Some(Exit::Stop("peer_gone"));
                } else if let Some(p) = lock(&s.return_req).take() {
                    return_pos = Some(p);
                    want_release = Some(Exit::Armed);
                }
                if want_release.is_some() {
                    release_at = now;
                    ctl.release();
                }
            } else if now.saturating_sub(release_at) > 1_500 {
                // 훅 스레드가 끝났다는 알림이 안 와도 더는 기다리지 않는다(입력은 이미 돌아와 있다).
                return self.leave(s, want_release.unwrap_or(Exit::Armed), return_pos, det);
            }
            if now >= next_beat {
                next_beat = now + t.beat_ms;
                self.send_beat(s, s.seq.load(Ordering::SeqCst));
            }
            // 이벤트 모으기(최대 frame_ms)
            let mut ended: Option<(EndReason, Vec<u16>, Vec<char>)> = None;
            let deadline = Instant::now() + Duration::from_millis(t.frame_ms);
            let mut first = true;
            loop {
                let wait = if first {
                    deadline.saturating_duration_since(Instant::now())
                } else {
                    Duration::ZERO
                };
                first = false;
                let ev = if wait.is_zero() {
                    match rx.try_recv() {
                        Ok(e) => Some(e),
                        Err(TryRecvError::Empty) => None,
                        Err(TryRecvError::Disconnected) => {
                            if ended.is_none() && want_release.is_none() {
                                ended = Some((EndReason::HookLost, vec![], vec![]));
                            }
                            None
                        }
                    }
                } else {
                    match rx.recv_timeout(wait) {
                        Ok(e) => Some(e),
                        Err(RecvTimeoutError::Timeout) => None,
                        Err(RecvTimeoutError::Disconnected) => {
                            if ended.is_none() && want_release.is_none() {
                                ended = Some((EndReason::HookLost, vec![], vec![]));
                            }
                            None
                        }
                    }
                };
                let Some(ev) = ev else { break };
                match ev {
                    GrabEvent::MouseRel { dx, dy } => buf.push(RawIn::Rel { dx, dy }),
                    GrabEvent::Button { b, down } => buf.push(RawIn::Button { b, down }),
                    GrabEvent::Wheel {
                        notches,
                        horizontal,
                    } => buf.push(RawIn::Wheel {
                        notches,
                        horizontal,
                    }),
                    GrabEvent::Key {
                        vk, down, repeat, ..
                    } => {
                        // 폰의 비밀번호 칸에 포커스가 있으면 키는 보내지 않는다(삼키기만 한다).
                        if !s.sensitive.load(Ordering::SeqCst) {
                            buf.push(RawIn::Key { vk, down, repeat });
                        }
                    }
                    GrabEvent::EmergencyHotkey => {}
                    GrabEvent::Ended {
                        reason,
                        pending_keys,
                        pending_buttons,
                    } => {
                        ended = Some((reason, pending_keys, pending_buttons));
                        break;
                    }
                }
                if buf.len() >= 256 {
                    break;
                }
            }
            if !buf.is_empty() {
                self.send_inputs(s, &buf);
                buf.clear();
            }
            if let Some((reason, keys, buttons)) = ended {
                // 눌린 채인 키·버튼은 폰에서 모두 뗀다(노트북은 그 눌림을 받은 적이 없다).
                self.send_inputs(s, &release_inputs(&keys, &buttons));
                let seq = s.seq.fetch_add(1, Ordering::SeqCst) + 1;
                let user_side = matches!(reason, EndReason::Released);
                if !(user_side && return_pos.is_some()) {
                    self.send(
                        s,
                        MsgType::UniFocus,
                        json!({"seq": seq, "to": "local", "reason": reason.code()}),
                    );
                }
                let exit = match (&want_release, reason) {
                    (Some(e), _) => e.clone(),
                    (None, EndReason::Released) => Exit::Armed,
                    (None, EndReason::MaxTime) | (None, EndReason::Idle) => {
                        self.say("오래 써서(또는 입력이 없어서) 노트북으로 돌아왔어요.");
                        Exit::Armed
                    }
                    (None, EndReason::Emergency) => {
                        self.say("긴급 단축키로 노트북으로 돌아왔어요. 다시 쓰려면 [시작]을 눌러 주세요.");
                        Exit::Stop("emergency")
                    }
                    (None, EndReason::Elevated) => {
                        self.say("앞 창이 관리자 권한이라 노트북으로 돌아왔어요.");
                        Exit::Stop("error")
                    }
                    (None, EndReason::LeaseExpired) => {
                        self.say("폰 신호가 끊겨 노트북으로 돌아왔어요.");
                        Exit::Stop("lease")
                    }
                    (None, _) => {
                        self.say("입력 감시에 문제가 생겨 노트북으로 돌아왔어요.");
                        Exit::Stop("error")
                    }
                };
                return self.leave(s, exit, return_pos, det);
            }
        }
    }

    fn leave(&self, s: &Arc<Sess>, exit: Exit, ret: Option<u16>, det: &mut EdgeDetector) -> Exit {
        if matches!(exit, Exit::Armed) {
            let b = self.os.bounds();
            if let Some(p) = ret {
                let (x, y) = return_point(s.side, b, p);
                self.os.warp(x, y);
            }
            det.cooldown(self.now(), self.timing.cooldown_ms);
            self.say("");
        }
        exit
    }

    fn finish(&self, s: &Arc<Sess>, default_reason: &str) {
        let reason = {
            let r = lock(&s.stop_reason).clone();
            if r.is_empty() {
                default_reason.to_string()
            } else {
                r
            }
        };
        s.stop.store(true, Ordering::SeqCst);
        self.sink.set_input_fast(false);
        if !s.peer_stop.load(Ordering::SeqCst) {
            self.send(s, MsgType::UniStop, json!({"reason": reason}));
        }
        s.phase.store(PH_IDLE, Ordering::SeqCst);
        // 어떤 이유로 끝나든 표시 창은 반드시 닫는다.
        self.os.badge(None, "");
        let mut g = lock(&self.sess);
        if g.as_ref().is_some_and(|x| Arc::ptr_eq(x, s)) {
            *g = None;
        }
    }
}

#[derive(Clone, Debug)]
enum Exit {
    Armed,
    Stop(&'static str),
}

fn reject_words(reason: &str) -> &'static str {
    match reason {
        "busy" => "폰이 이미 다른 일을 하고 있어요.",
        "denied" => "폰에서 허용하지 않았어요.",
        "disabled" => "폰에서 이 기능이 꺼져 있어요(폰 앱 조종 탭에서 켜야 해요).",
        "no_accessibility" => "폰의 접근성 서비스가 꺼져 있어요.",
        "screen_off" => "폰 화면이 꺼져 있어요.",
        "locked" => "폰이 잠겨 있어요.",
        "unsupported" => "폰 앱이 이 기능을 지원하지 않아요.",
        _ => "폰이 거절했어요.",
    }
}

impl Drop for UniService {
    /// 앱이 끝날 때도 세션을 끝내고 표시 창을 닫는다.
    fn drop(&mut self) {
        self.stop("user");
        self.inner.os.badge(None, "");
    }
}

impl FrameHandler for UniService {
    fn on_frame(&self, device_id: &str, t: MsgType, _f: Flags, _rid: u64, m: &Message) -> bool {
        if !matches!(
            t,
            MsgType::UniStart
                | MsgType::UniAccept
                | MsgType::UniFocus
                | MsgType::UniState
                | MsgType::UniBeat
                | MsgType::UniStop
                | MsgType::UniClip
        ) {
            return false;
        }
        let Message::Other(_, v) = m else {
            return true;
        };
        let i = &self.inner;
        let Some(s) = lock(&i.sess).clone() else {
            return true;
        };
        // 다른 기기·다른 세션의 메시지는 무시한다.
        if s.device != device_id || v.get("uni_id").and_then(Value::as_str) != Some(&s.uni_id) {
            return true;
        }
        s.last_rx.store(i.now(), Ordering::SeqCst);
        match t {
            MsgType::UniAccept => {
                if v.get("accept").and_then(Value::as_bool) == Some(true) {
                    let caps = v.get("caps");
                    let clip = caps
                        .and_then(|c| c.get("clip"))
                        .and_then(Value::as_bool)
                        .unwrap_or(false);
                    s.clip_ok.store(clip, Ordering::SeqCst);
                    s.accepted.store(true, Ordering::SeqCst);
                } else {
                    let r = v.get("reason").and_then(Value::as_str).unwrap_or("");
                    i.say(reject_words(r));
                    s.peer_stop.store(true, Ordering::SeqCst);
                    s.stop.store(true, Ordering::SeqCst);
                }
            }
            MsgType::UniFocus => {
                if v.get("to").and_then(Value::as_str) == Some("local")
                    && s.phase.load(Ordering::SeqCst) == PH_GRABBING
                {
                    let pos = v
                        .get("pos")
                        .and_then(Value::as_u64)
                        .map_or(5000, |p| p.min(10_000) as u16);
                    *lock(&s.return_req) = Some(pos);
                }
            }
            MsgType::UniState => {
                s.sensitive.store(
                    v.get("sensitive").and_then(Value::as_bool).unwrap_or(false),
                    Ordering::SeqCst,
                );
                if let Some(x) = v.get("screen").and_then(Value::as_str) {
                    *lock(&s.screen) = x.chars().take(12).collect();
                    if x != "on" {
                        // 폰 화면이 꺼지거나 잠기면 가로채기 중이어도 노트북으로 돌려보낸다.
                        *lock(&s.return_req) = Some(5000);
                    }
                }
                if let Some(x) = v.get("lang").and_then(Value::as_str) {
                    *lock(&s.lang) = x.chars().take(4).collect();
                }
            }
            MsgType::UniClip => {
                // 폰 -> 노트북: 폰 앱 카드의 [노트북으로 복사 보내기]를 눌렀을 때만 온다(글자만, 32 KiB 이하).
                // 시작·허용이 끝난 세션에서만 받고, 내용은 기록하지 않는다.
                let ph = s.phase.load(Ordering::SeqCst);
                let text = v.get("text").and_then(Value::as_str).unwrap_or("");
                let ok = (ph == PH_ARMED || ph == PH_GRABBING)
                    && s.clip_ok.load(Ordering::SeqCst)
                    && v.get("kind").and_then(Value::as_str) == Some("text")
                    && !text.is_empty()
                    && text.len() <= 32 * 1024;
                if ok && i.os.set_clipboard_text(text) {
                    i.say(
                        "폰에서 보낸 글자를 노트북 클립보드에 넣었어요. 붙여넣기(Ctrl+V)로 쓰세요.",
                    );
                }
            }
            MsgType::UniStop => {
                let r = v.get("reason").and_then(Value::as_str).unwrap_or("");
                if r == "user" {
                    i.say("폰에서 조작을 중단했어요.");
                }
                s.peer_stop.store(true, Ordering::SeqCst);
                s.stop.store(true, Ordering::SeqCst);
            }
            _ => {}
        }
        true
    }

    fn features(&self) -> Vec<String> {
        if self.inner.os.supported() {
            vec![FEATURE.to_string()]
        } else {
            Vec::new()
        }
    }
}

#[cfg(test)]
mod tests;
