//! 노트북이 "보여 주는 쪽(source)"일 때(5단계, 규격 2.7): 폰이 보낸 화면 공유 시작 요청을 받아 화면을 JPEG로 보내고, 폰이 보낸 입력(INPUT_EVENT)을 노트북에 넣는다.
//! 화면 캡처·입력 주입은 [`Backend`]로 분리해 OS 없이 시험한다(Windows 구현은 `src-tauri`가 `lb-os`로 만든다).
//!
//! 규칙: 한 번에 세션 하나(`busy`), 내 등록 기기의 요청만(`FrameHandler`가 등록된 기기에서만 불린다), 사용자가 기능을 끄면 `disabled`.
//! 입력은 `control_granted`일 때만, 초당 240개 이하, 한 번에 32개 이하. 영상·입력 내용은 로그에 남기지 않는다.
use crate::input_gate::{self, StaleGate};
use crate::link::FrameHandler;
use crate::screen_ack::{self, hash_frame, FlowLimiter, StaticFilter};
use crate::screen_codec as codec;
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
use lb_core::util::{uuid_to_bytes, uuid_to_string};
use serde_json::{json, Value};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

pub const MAX_EVENTS: usize = 32;
pub const MAX_EVENTS_PER_SEC: usize = 240;
pub const START_W: u32 = 1920;
pub const START_H: u32 = 1080;
pub const START_FPS: u32 = 30;
const QUALITY: u8 = 80;
/// 한 장의 목표 크기(바이트). 영상처럼 움직임이 많은 화면은 한 장이 수백 KB가 되어 와이파이가 막히므로, 이 크기에 맞춰 화질을 자동으로 낮춘다.
const FRAME_TARGET: usize = 90_000;
const BODY_LIMIT: usize = codec::MAX_BODY - 4096;

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

/// 한 모니터를 계속 캡처하는 객체(스레드 하나가 쓴다).
pub trait Grabber: Send {
    /// 캡처 영역 크기(픽셀).
    fn size(&self) -> (u32, u32);
    /// BGRA(한 줄 = 너비 x 4바이트) 한 장.
    fn grab(&mut self) -> Option<Vec<u8>>;
}

/// 입력 주입과 캡처 열기. 시험에서는 가짜.
pub trait Backend: Send + Sync {
    /// 지금 마우스가 있는 모니터를 열어 캡처 객체와 모니터 번호(1부터)를 돌려준다. 이 OS에서 안 되면 `Err`.
    fn open(&self) -> Result<(Box<dyn Grabber>, u32), String>;
    /// 입력 이벤트 하나를 노트북에 넣는다(`ev`는 규격 2.7 events 항목 그대로).
    fn inject(&self, ev: &Value);
    /// 조작을 넣을 수 있는가.
    fn can_inject(&self) -> bool;
    /// 세션이 끝날 때 눌려 있던 마우스 버튼을 놓는다(끌기 도중 연결이 끊겨도 버튼이 눌린 채 남지 않게).
    fn release_all(&self) {}
}

/// 폰으로 메시지·영상을 보내는 길(연결 엔진).
pub trait Sink: Send + Sync {
    fn send_ctl(&self, device_id: &str, t: MsgType, m: Message) -> bool;
    fn send_data(&self, device_id: &str, body: Vec<u8>) -> bool;
    /// 화면 공유 중 연결 스레드를 짧게 읽게 한다.
    fn set_fast(&self, on: bool);
    /// 아직 못 나간 영상 장 수(밀리면 화질을 낮춰 지연이 쌓이지 않게 한다). 모르면 0.
    fn backlog(&self) -> usize {
        0
    }
    /// 그 기기와 지금 연결돼 있는가(끊긴 기기의 세션을 정리하는 데 쓴다). 모르면 참.
    fn connected(&self, _device_id: &str) -> bool {
        true
    }
}

#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
pub struct ScreenView {
    pub enabled: bool,
    pub active: bool,
    pub device_id: Option<String>,
    pub control: bool,
    pub frames: u64,
}

struct Session {
    id: [u8; 16],
    device_id: String,
    control: bool,
    stop: Arc<AtomicBool>,
    frames: Arc<Mutex<u64>>,
    /// 입력 속도 제한(최근 1초의 시각).
    recent: Vec<Instant>,
    /// `screen_ack` 협상이 된 세션의 전송 장 수 제한(옛 상대면 None: 지금까지의 동작 그대로).
    flow: Option<Arc<Mutex<FlowLimiter>>>,
    t0: Instant,
    /// 마지막으로 조작 입력을 받은 시각(세션 시작 후 ms + 1, 0이면 없음). 입력 직후에는 정지 화면 생략을 하지 않는다(커서·작은 변화가 줄인 화면에서 묻히지 않게).
    touched: Arc<AtomicU64>,
    /// 폰이 보낸 조작 묶음의 늦음·순서 판정.
    gate: StaleGate,
}

pub struct ScreenSourceService {
    backend: Arc<dyn Backend>,
    sink: Arc<dyn Sink>,
    enabled: AtomicBool,
    cur: Mutex<Option<Session>>,
}

impl ScreenSourceService {
    pub fn new(backend: Arc<dyn Backend>, sink: Arc<dyn Sink>, enabled: bool) -> Arc<Self> {
        Arc::new(ScreenSourceService {
            backend,
            sink,
            enabled: AtomicBool::new(enabled),
            cur: Mutex::new(None),
        })
    }

    pub fn set_enabled(&self, on: bool) {
        self.enabled.store(on, Ordering::Relaxed);
        if !on {
            self.stop_current("user");
        }
    }

    pub fn view(&self) -> ScreenView {
        let g = lock(&self.cur);
        ScreenView {
            enabled: self.enabled.load(Ordering::Relaxed),
            active: g.is_some(),
            device_id: g.as_ref().map(|s| s.device_id.clone()),
            control: g.as_ref().is_some_and(|s| s.control),
            frames: g.as_ref().map(|s| *lock(&s.frames)).unwrap_or(0),
        }
    }

    /// 사용자(트레이·창의 종료 버튼)나 끄기 스위치로 세션을 끝낸다. 폰에 `SCREEN_STOP`을 보낸다.
    pub fn stop_current(&self, reason: &str) {
        let taken = lock(&self.cur).take();
        if let Some(s) = taken {
            s.stop.store(true, Ordering::Relaxed);
            self.backend.release_all();
            self.sink.set_fast(false);
            self.sink.send_ctl(
                &s.device_id,
                MsgType::ScreenStop,
                Message::Other(
                    MsgType::ScreenStop,
                    json!({"session_id": uuid_to_string(&s.id), "reason": reason}),
                ),
            );
        }
    }

    /// 연결이 끊긴 기기의 세션을 정리한다(연결 엔진이 끊김을 알릴 때).
    pub fn device_gone(&self, device_id: &str) {
        let mut g = lock(&self.cur);
        if g.as_ref()
            .is_some_and(|s| s.device_id.eq_ignore_ascii_case(device_id))
        {
            if let Some(s) = g.take() {
                s.stop.store(true, Ordering::Relaxed);
            }
            self.backend.release_all();
            self.sink.set_fast(false);
        }
    }

    fn reject(&self, device: &str, sid: &str, reason: &str) {
        self.sink.send_ctl(
            device,
            MsgType::ScreenStartAccept,
            Message::Other(
                MsgType::ScreenStartAccept,
                json!({"session_id": sid, "accept": false, "reason": reason}),
            ),
        );
    }

    fn start(self: &Arc<Self>, device: &str, v: &Value) {
        let sid_s = v
            .get("session_id")
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_string();
        let Some(id) = uuid_to_bytes(&sid_s) else {
            return;
        };
        if !self.enabled.load(Ordering::Relaxed) {
            return self.reject(device, &sid_s, "disabled");
        }
        let codecs: Vec<&str> = v
            .get("codecs")
            .and_then(Value::as_array)
            .map(|a| a.iter().filter_map(Value::as_str).collect())
            .unwrap_or_default();
        if !codecs.is_empty() && !codecs.contains(&"mjpeg") {
            return self.reject(device, &sid_s, "unsupported");
        }
        let (max_w, max_h, max_fps) = (
            v.get("max_width")
                .and_then(Value::as_u64)
                .unwrap_or(START_W as u64)
                .clamp(160, 3840) as u32,
            v.get("max_height")
                .and_then(Value::as_u64)
                .unwrap_or(START_H as u64)
                .clamp(90, 2160) as u32,
            v.get("max_fps")
                .and_then(Value::as_u64)
                .unwrap_or(START_FPS as u64)
                .clamp(1, 60) as u32,
        );
        let want_control = v.get("control").and_then(Value::as_bool).unwrap_or(false);
        let mut g = lock(&self.cur);
        // 같은 폰이 다시 시작을 요청했거나 앞 세션의 폰과 연결이 끊겼으면 앞 세션을 정리하고 이어받는다
        // (연결이 끊겼다 이어진 뒤 '이미 사용 중'에 갇혀 조작이 안 되는 것 방지).
        if let Some(old_dev) = g.as_ref().map(|s| s.device_id.clone()) {
            if old_dev.eq_ignore_ascii_case(device) || !self.sink.connected(&old_dev) {
                if let Some(old) = g.take() {
                    old.stop.store(true, Ordering::Relaxed);
                }
                self.backend.release_all();
                self.sink.set_fast(false);
            }
        }
        if g.is_some() {
            drop(g);
            return self.reject(device, &sid_s, "busy");
        }
        // 영상 없이 조작만 받는 세션(핸드폰 마우스): 화면을 캡처하지 않는다.
        let video = v.get("video").and_then(Value::as_bool).unwrap_or(true);
        let opened = if video {
            match self.backend.open() {
                Ok(x) => Some(x),
                Err(_) => {
                    drop(g);
                    return self.reject(device, &sid_s, "unsupported");
                }
            }
        } else {
            None
        };
        let (sw, sh) = opened.as_ref().map_or((0, 0), |(gr, _)| gr.size());
        let monitor = opened.as_ref().map_or(0, |(_, m)| *m);
        let grabber = opened.map(|(gr, _)| gr);
        // 시작은 1080p·20fps(글자가 읽히게): 요청 한도와 시작값 중 작은 쪽.
        let (w, h) = if grabber.is_some() {
            codec::fit(sw, sh, max_w.min(START_W), max_h.min(START_H))
        } else {
            (0, 0)
        };
        let fps = max_fps.min(START_FPS);
        let control = want_control && self.backend.can_inject();
        let stop = Arc::new(AtomicBool::new(false));
        let frames = Arc::new(Mutex::new(0u64));
        // 상대가 요청에 `screen_ack: true`를 실었을 때만 수신확인 방식을 쓴다(옛 상대는 이 필드가 없다).
        let ack = v.get("screen_ack").and_then(Value::as_bool) == Some(true);
        let flow = ack.then(|| Arc::new(Mutex::new(FlowLimiter::new())));
        let t0 = Instant::now();
        let touched = Arc::new(AtomicU64::new(0));
        *g = Some(Session {
            id,
            device_id: device.to_string(),
            control,
            stop: stop.clone(),
            frames: frames.clone(),
            recent: Vec::new(),
            flow: flow.clone(),
            t0,
            touched: touched.clone(),
            gate: StaleGate::new(),
        });
        drop(g);
        self.sink.send_ctl(
            device,
            MsgType::ScreenStartAccept,
            Message::Other(
                MsgType::ScreenStartAccept,
                json!({"session_id": sid_s, "accept": true, "codec": "mjpeg", "width": w, "height": h, "fps": fps,
                       "control_granted": control, "source_os": crate::screen_source::os_name(), "monitor": monitor, "screen_ack": ack}),
            ),
        );
        let Some(grabber) = grabber else {
            return; // 영상 없는 세션: 캡처 스레드를 만들지 않는다.
        };
        self.sink.set_fast(true);
        let me = self.clone();
        let dev = device.to_string();
        std::thread::Builder::new()
            .name("lb-screen".into())
            .spawn(move || {
                me.capture_loop(
                    grabber,
                    id,
                    dev,
                    (sw, sh),
                    (w, h),
                    fps,
                    stop,
                    frames,
                    (flow, t0, touched),
                )
            })
            .ok();
    }

    #[allow(clippy::too_many_arguments)]
    fn capture_loop(
        &self,
        mut grabber: Box<dyn Grabber>,
        id: [u8; 16],
        device: String,
        src: (u32, u32),
        dst: (u32, u32),
        fps: u32,
        stop: Arc<AtomicBool>,
        frames: Arc<Mutex<u64>>,
        (flow, t0, touched): (Option<Arc<Mutex<FlowLimiter>>>, Instant, Arc<AtomicU64>),
    ) {
        let interval = Duration::from_micros(1_000_000 / fps.max(1) as u64);
        // 두 단계로 나눠 동시에 돌린다: (1) 캡처·축소 (2) 압축·전송. 한 장을 압축하는 동안 다음 장을 찍어 두어 실제 초당 장수가 거의 두 배가 된다.
        // 사이 통로는 칸이 없어(받는 쪽이 놀고 있을 때만 건넨다) 밀리면 그 장은 버리고 다음 박자의 최신 장을 쓴다(지연이 쌓이지 않음).
        let (tx, rx) = std::sync::mpsc::sync_channel::<Vec<u8>>(0);
        std::thread::scope(|sc| {
            let (stop, device, frames, id) = (&stop, &device, &frames, &id);
            sc.spawn(move || {
                // 화질 자동 조절: 보내는 길이 밀리면 바로 낮추고, 한동안 한가하면 조금씩 올린다(와이파이가 나빠져도 몇 초씩 멈추지 않게).
                let mut q = QUALITY;
                let mut calm = 0u32;
                let mut seq = 0u32;
                let mut still = StaticFilter::new();
                while let Ok(rgb) = rx.recv() {
                    if stop.load(Ordering::Relaxed) {
                        return;
                    }
                    if let Some(fl) = &flow {
                        let now = t0.elapsed().as_millis() as u64;
                        // 받는 쪽이 아직 확인하지 않은 장이 한도면 이번 장은 버린다(다음 박자의 최신 장을 쓴다).
                        if !lock(fl).can_send(now) {
                            continue;
                        }
                        // 줄인 화면이 직전과 같으면 보내지 않는다(1초마다 한 장은 보낸다).
                        let last_in = touched.load(Ordering::Relaxed);
                        let active = last_in != 0
                            && now.saturating_sub(last_in - 1) < screen_ack::INPUT_ACTIVE_MS;
                        if !still.should_send_with(hash_frame(&rgb), now, active) {
                            continue;
                        }
                    }
                    if self.sink.backlog() >= 1 {
                        q = q.saturating_sub(4).max(40);
                        calm = 0;
                    } else {
                        calm += 1;
                        if calm >= 20 && q < QUALITY {
                            q = (q + 3).min(QUALITY);
                            calm = 0;
                        }
                    }
                    let Ok(jpeg) = codec::encode_within(&rgb, dst.0, dst.1, q, BODY_LIMIT) else {
                        continue;
                    };
                    // 크기 기준 조절: 목표보다 크면 바로 낮추고, 많이 작으면 천천히 올린다.
                    if jpeg.len() > FRAME_TARGET + FRAME_TARGET / 4 {
                        q = q.saturating_sub(8).max(30);
                        calm = 0;
                    } else if jpeg.len() < FRAME_TARGET / 2 && q < QUALITY {
                        q = (q + 2).min(QUALITY);
                    }
                    let Some(body) = codec::pack(
                        id,
                        seq,
                        t0.elapsed().as_millis() as u32,
                        codec::FLAG_KEY,
                        &jpeg,
                    ) else {
                        continue;
                    };
                    if !self.sink.send_data(device, body) {
                        // 연결이 끊겼다: 세션을 정리한다.
                        self.device_gone(device);
                        return;
                    }
                    if let Some(fl) = &flow {
                        lock(fl).on_sent(seq, t0.elapsed().as_millis() as u64);
                    }
                    seq = seq.wrapping_add(1);
                    *lock(frames) += 1;
                }
            });
            let mut next = Instant::now();
            while !stop.load(Ordering::Relaxed) {
                let now = Instant::now();
                if now < next {
                    std::thread::sleep((next - now).min(Duration::from_millis(20)));
                    continue;
                }
                // 박자는 이전 박자에 더해 맞추고(밀리면 한 박자 안으로만 따라잡는다), 보내는 길이 꽉 찼으면 캡처를 건너뛴다.
                next += interval;
                if next + interval < now {
                    next = now + interval;
                }
                if self.sink.backlog() >= 1 {
                    continue;
                }
                let Some(bgra) = grabber.grab() else {
                    // 일시적인 실패(화면 전환 등)는 건너뛴다.
                    std::thread::sleep(Duration::from_millis(50));
                    continue;
                };
                let rgb =
                    codec::scale_to_rgb(&bgra, src.0, src.1, src.0 as usize * 4, dst.0, dst.1);
                match tx.try_send(rgb) {
                    Ok(()) | Err(std::sync::mpsc::TrySendError::Full(_)) => {}
                    Err(std::sync::mpsc::TrySendError::Disconnected(_)) => break,
                }
            }
            drop(tx);
        });
    }

    fn input(&self, v: &Value) {
        let Some(id) = v
            .get("session_id")
            .and_then(Value::as_str)
            .and_then(uuid_to_bytes)
        else {
            return;
        };
        let Some(events) = v.get("events").and_then(Value::as_array) else {
            return;
        };
        let mut g = lock(&self.cur);
        let Some(s) = g.as_mut() else { return };
        if s.id != id || !s.control {
            return; // 조작을 허용하지 않은 세션: 오류도 보내지 않고 무시
        }
        let now = Instant::now();
        let arrival = s.t0.elapsed().as_millis() as u64;
        let ts = v.get("ts").and_then(Value::as_u64);
        let seq = v.get("seq").and_then(Value::as_u64);
        let verdict = s.gate.admit(arrival, ts, seq);
        // 늦은 묶음의 이동·스크롤은 버리고(커서가 뒤늦게 튀지 않게), 남은 상대 이동은 합쳐 한도 안으로 자른다.
        let all: Vec<Value> = events.iter().take(MAX_EVENTS).cloned().collect();
        let events = input_gate::filter_batch(&all, verdict);
        s.recent
            .retain(|t| now.duration_since(*t) < Duration::from_secs(1));
        let mut room = MAX_EVENTS_PER_SEC.saturating_sub(s.recent.len());
        // 버튼·키를 놓는 이벤트와 버튼 이벤트는 속도 제한에 걸려도 버리지 않는다(눌린 채 남는 것 방지).
        let mut pass: Vec<Value> = Vec::new();
        for ev in events {
            if input_gate::critical(&ev) {
                pass.push(ev);
            } else if room > 0 {
                room -= 1;
                s.recent.push(now);
                pass.push(ev);
            }
        }
        if !pass.is_empty() {
            s.touched
                .store(s.t0.elapsed().as_millis() as u64 + 1, Ordering::Relaxed);
        }
        drop(g);
        for ev in &pass {
            self.backend.inject(ev);
        }
    }

    /// 앞 세션의 폰과 연결이 끊겼으면 세션을 정리하고 눌린 버튼을 놓는다(주기적으로 불러 준다). 정리했으면 `true`.
    pub fn check_link(&self) -> bool {
        let dev = lock(&self.cur).as_ref().map(|s| s.device_id.clone());
        match dev {
            Some(d) if !self.sink.connected(&d) => {
                self.device_gone(&d);
                true
            }
            _ => false,
        }
    }
}

pub fn os_name() -> &'static str {
    if cfg!(target_os = "macos") {
        "mac"
    } else {
        "windows"
    }
}

impl FrameHandler for ScreenSourceService {
    fn on_frame(&self, device_id: &str, t: MsgType, _f: Flags, _rid: u64, m: &Message) -> bool {
        let Message::Other(_, v) = m else {
            return false;
        };
        match t {
            // `start`는 Arc<Self>가 필요해 `ScreenSourceHandler`가 받는다.
            MsgType::ScreenStop => {
                if let Some(id) = v
                    .get("session_id")
                    .and_then(Value::as_str)
                    .and_then(uuid_to_bytes)
                {
                    let mut g = lock(&self.cur);
                    if g.as_ref()
                        .is_some_and(|s| s.id == id && s.device_id.eq_ignore_ascii_case(device_id))
                    {
                        if let Some(s) = g.take() {
                            s.stop.store(true, Ordering::Relaxed);
                        }
                        drop(g);
                        self.backend.release_all();
                        self.sink.set_fast(false);
                    }
                }
                true
            }
            MsgType::InputEvent => {
                self.input(v);
                true
            }
            MsgType::ScreenAck => {
                // 받는 쪽의 수신확인: 이 세션의 보낸 장 수 제한을 푼다. 다른 세션·기기의 확인은 무시.
                if let (Some(id), Some(seq)) = (
                    v.get("session_id")
                        .and_then(Value::as_str)
                        .and_then(uuid_to_bytes),
                    v.get("seq").and_then(Value::as_u64),
                ) {
                    let g = lock(&self.cur);
                    if let Some(s) = g
                        .as_ref()
                        .filter(|s| s.id == id && s.device_id.eq_ignore_ascii_case(device_id))
                    {
                        if let (Some(fl), Ok(seq)) = (&s.flow, u32::try_from(seq)) {
                            lock(fl).on_ack(seq, s.t0.elapsed().as_millis() as u64);
                        }
                    }
                }
                true
            }
            MsgType::ScreenStatus => true, // 수신 상태(화질 조절)는 다음 버전
            _ => false,
        }
    }

    fn features(&self) -> Vec<String> {
        if !self.enabled.load(Ordering::Relaxed) {
            return Vec::new();
        }
        let mut f = vec!["screen_view".to_string()];
        if self.backend.can_inject() {
            f.push("remote_control".to_string());
        }
        f.push(crate::screen_ack::FEATURE.to_string());
        f
    }
}

/// `ScreenStartRequest`는 스레드를 시작하려고 `Arc<ScreenSourceService>`가 필요하다: 이 얇은 처리기가 받아 위임한다.
pub struct ScreenSourceHandler(pub Arc<ScreenSourceService>);

impl FrameHandler for ScreenSourceHandler {
    fn on_frame(&self, device_id: &str, t: MsgType, f: Flags, rid: u64, m: &Message) -> bool {
        if t == MsgType::ScreenStartRequest {
            if let Message::Other(_, v) = m {
                self.0.start(device_id, v);
            }
            return true;
        }
        self.0.on_frame(device_id, t, f, rid, m)
    }
    fn features(&self) -> Vec<String> {
        self.0.features()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    struct FakeGrab(Arc<Mutex<u32>>);
    impl Grabber for FakeGrab {
        fn size(&self) -> (u32, u32) {
            (1920, 1080)
        }
        fn grab(&mut self) -> Option<Vec<u8>> {
            *lock(&self.0) += 1;
            Some(vec![90u8; 1920 * 1080 * 4])
        }
    }
    struct FakeBackend {
        grabs: Arc<Mutex<u32>>,
        injected: Mutex<Vec<Value>>,
        released: Mutex<Vec<()>>,
        inject_ok: bool,
        open_ok: bool,
    }
    impl Backend for FakeBackend {
        fn open(&self) -> Result<(Box<dyn Grabber>, u32), String> {
            if self.open_ok {
                Ok((Box::new(FakeGrab(self.grabs.clone())), 1))
            } else {
                Err("no".into())
            }
        }
        fn inject(&self, ev: &Value) {
            lock(&self.injected).push(ev.clone());
        }
        fn can_inject(&self) -> bool {
            self.inject_ok
        }
        fn release_all(&self) {
            lock(&self.released).push(());
        }
    }
    #[derive(Default)]
    struct FakeSink {
        ctl: Mutex<Vec<(MsgType, Value)>>,
        data: Mutex<Vec<Vec<u8>>>,
        fast: Mutex<Vec<bool>>,
        fail_data: AtomicBool,
        /// 참이면 연결이 끊긴 것으로 답한다.
        gone: AtomicBool,
    }
    impl Sink for FakeSink {
        fn connected(&self, _d: &str) -> bool {
            !self.gone.load(Ordering::Relaxed)
        }
        fn send_ctl(&self, _d: &str, t: MsgType, m: Message) -> bool {
            if let Message::Other(_, v) = m {
                lock(&self.ctl).push((t, v));
            }
            true
        }
        fn send_data(&self, _d: &str, body: Vec<u8>) -> bool {
            if self.fail_data.load(Ordering::Relaxed) {
                return false;
            }
            lock(&self.data).push(body);
            true
        }
        fn set_fast(&self, on: bool) {
            lock(&self.fast).push(on);
        }
    }

    const DEV: &str = "11111111-2222-4333-8444-555555555555";
    const SID: &str = "0b6c1f0e-8a3b-4a52-9d0e-3c1f5a7d2b11";

    fn rig(
        inject_ok: bool,
        open_ok: bool,
    ) -> (ScreenSourceHandler, Arc<FakeBackend>, Arc<FakeSink>) {
        let b = Arc::new(FakeBackend {
            grabs: Arc::new(Mutex::new(0)),
            injected: Mutex::new(vec![]),
            released: Mutex::new(vec![]),
            inject_ok,
            open_ok,
        });
        let s = Arc::new(FakeSink::default());
        (
            ScreenSourceHandler(ScreenSourceService::new(b.clone(), s.clone(), true)),
            b,
            s,
        )
    }
    fn msg(t: MsgType, v: Value) -> Message {
        Message::Other(t, v)
    }
    fn send(h: &ScreenSourceHandler, t: MsgType, v: Value) -> bool {
        h.on_frame(DEV, t, Flags::control(), 1, &msg(t, v))
    }
    fn wait(mut f: impl FnMut() -> bool) {
        let end = Instant::now() + Duration::from_secs(5);
        while !f() {
            assert!(Instant::now() < end, "시간 초과");
            std::thread::sleep(Duration::from_millis(10));
        }
    }
    fn start_req(control: bool) -> Value {
        json!({"session_id": SID, "max_width": 1280, "max_height": 720, "max_fps": 30, "codecs": ["h264", "mjpeg"], "control": control})
    }

    #[test]
    fn start_accepts_with_720p_and_streams_jpeg_frames_then_stops() {
        let (h, _b, s) = rig(true, true);
        assert!(send(&h, MsgType::ScreenStartRequest, start_req(true)));
        let (t, a) = lock(&s.ctl)[0].clone();
        assert_eq!(t, MsgType::ScreenStartAccept);
        assert_eq!(a["accept"], true);
        assert_eq!(
            (a["width"].as_u64(), a["height"].as_u64(), a["fps"].as_u64()),
            (Some(1280), Some(720), Some(30))
        );
        assert_eq!(a["codec"], "mjpeg");
        assert_eq!(a["control_granted"], true);
        assert_eq!(*lock(&s.fast), vec![true]);
        wait(|| lock(&s.data).len() >= 3);
        let body = lock(&s.data)[0].clone();
        let u = codec::unpack(&body).unwrap();
        assert_eq!(u.session, uuid_to_bytes(SID).unwrap());
        assert_eq!(&u.data[..2], &[0xFF, 0xD8]);
        assert!(h.0.view().active);
        h.0.stop_current("user");
        assert!(!h.0.view().active);
        assert_eq!(lock(&s.ctl).last().unwrap().0, MsgType::ScreenStop);
        assert_eq!(*lock(&s.fast), vec![true, false]);
        let n = lock(&s.data).len();
        std::thread::sleep(Duration::from_millis(150));
        assert!(
            lock(&s.data).len() <= n + 1,
            "멈춘 뒤에는 영상이 더 오지 않는다"
        );
    }

    #[test]
    fn legacy_request_gets_no_ack_mode_and_ack_request_skips_static_frames() {
        // 옛 상대: screen_ack 필드 없음 -> accept에 false, 정지 화면도 계속 보낸다(이전 동작).
        let (h, _b, s) = rig(true, true);
        send(&h, MsgType::ScreenStartRequest, start_req(false));
        assert_eq!(lock(&s.ctl)[0].1["screen_ack"], false);
        wait(|| lock(&s.data).len() >= 3);
        h.0.stop_current("user");
        // 새 상대: 정지 화면은 첫 장만 가고, 1초 유지 신호 때 한 장이 더 간다.
        let (h, _b, s) = rig(true, true);
        let mut req = start_req(false);
        req["screen_ack"] = json!(true);
        send(&h, MsgType::ScreenStartRequest, req);
        assert_eq!(lock(&s.ctl)[0].1["screen_ack"], true);
        wait(|| !lock(&s.data).is_empty());
        std::thread::sleep(Duration::from_millis(400));
        assert_eq!(lock(&s.data).len(), 1, "같은 장은 건너뛴다");
        send(&h, MsgType::ScreenAck, json!({"session_id": SID, "seq": 0}));
        wait(|| lock(&s.data).len() >= 2);
        h.0.stop_current("user");
    }

    #[test]
    fn video_less_session_accepts_input_without_capturing() {
        // 핸드폰 마우스: 영상 없이 조작만 받는다(캡처 스레드·빠른 읽기 없음, 영상 장도 없음).
        let (h, b, s) = rig(true, true);
        let mut req = start_req(true);
        req["video"] = json!(false);
        assert!(send(&h, MsgType::ScreenStartRequest, req));
        let (t, a) = lock(&s.ctl)[0].clone();
        assert_eq!(t, MsgType::ScreenStartAccept);
        assert_eq!(a["accept"], true);
        assert_eq!(a["control_granted"], true);
        assert!(lock(&s.fast).is_empty());
        std::thread::sleep(Duration::from_millis(150));
        assert!(lock(&s.data).is_empty());
        let ev = json!({"k": "rel", "dx": 5, "dy": -3});
        send(
            &h,
            MsgType::InputEvent,
            json!({"session_id": SID, "seq": 1, "events": [ev]}),
        );
        assert_eq!(lock(&b.injected).len(), 1);
        h.0.stop_current("user");
        assert!(!h.0.view().active);
    }

    const SID2: &str = "1c7d2f1f-9b4c-4b63-8e1f-4d2a6b8e3c22";

    fn video_less(sid: &str) -> Value {
        json!({"session_id": sid, "control": true, "video": false})
    }

    #[test]
    fn same_phone_restart_takes_over_a_stuck_session_and_releases_buttons() {
        let (h, b, s) = rig(true, true);
        send(&h, MsgType::ScreenStartRequest, video_less(SID));
        send(&h, MsgType::ScreenStartRequest, video_less(SID2));
        let last = lock(&s.ctl).last().unwrap().1.clone();
        assert_eq!(last["session_id"], SID2);
        assert_eq!(last["accept"], true, "같은 폰의 새 요청은 이어받는다");
        assert_eq!(lock(&b.released).len(), 1);
        // 옛 세션 번호의 조작은 무시, 새 세션 번호는 통과.
        let ev = json!({"k": "rel", "dx": 1, "dy": 1});
        send(
            &h,
            MsgType::InputEvent,
            json!({"session_id": SID, "seq": 1, "events": [ev]}),
        );
        assert!(lock(&b.injected).is_empty());
        send(
            &h,
            MsgType::InputEvent,
            json!({"session_id": SID2, "seq": 1, "events": [ev]}),
        );
        assert_eq!(lock(&b.injected).len(), 1);
    }

    #[test]
    fn other_phone_can_start_once_the_old_one_is_disconnected() {
        let (h, _b, s) = rig(true, true);
        send(&h, MsgType::ScreenStartRequest, video_less(SID));
        s.gone.store(true, Ordering::Relaxed);
        let other = "99999999-2222-4333-8444-555555555555";
        let m = msg(MsgType::ScreenStartRequest, video_less(SID2));
        h.on_frame(other, MsgType::ScreenStartRequest, Flags::control(), 2, &m);
        assert_eq!(lock(&s.ctl).last().unwrap().1["accept"], true);
    }

    #[test]
    fn check_link_ends_a_session_whose_phone_is_gone() {
        let (h, b, s) = rig(true, true);
        send(&h, MsgType::ScreenStartRequest, video_less(SID));
        assert!(!h.0.check_link());
        assert!(h.0.view().active);
        s.gone.store(true, Ordering::Relaxed);
        assert!(h.0.check_link());
        assert!(!h.0.view().active);
        assert_eq!(lock(&b.released).len(), 1);
    }

    #[test]
    fn late_move_batches_are_dropped_but_button_up_is_kept() {
        let (h, b, _s) = rig(true, true);
        send(&h, MsgType::ScreenStartRequest, video_less(SID));
        let mv = json!({"k": "rel", "dx": 9, "dy": 9});
        let up = json!({"k": "btn", "b": "l", "a": "up"});
        send(
            &h,
            MsgType::InputEvent,
            json!({"session_id": SID, "seq": 1, "ts": 1000, "events": [mv]}),
        );
        assert_eq!(lock(&b.injected).len(), 1);
        std::thread::sleep(Duration::from_millis(220));
        // 폰은 220ms 전 시각(ts 1000)으로 보냈는데 이제야 도착한 것처럼: ts를 그대로 두고 늦게 보낸다.
        send(
            &h,
            MsgType::InputEvent,
            json!({"session_id": SID, "seq": 2, "ts": 1001, "events": [mv, up]}),
        );
        let inj = lock(&b.injected).clone();
        assert_eq!(inj.len(), 2, "늦은 이동은 버리고 떼기만 넣는다: {inj:?}");
        assert_eq!(inj[1]["k"], "btn");
    }

    #[test]
    fn batch_rel_events_are_merged_and_clamped() {
        let (h, b, _s) = rig(true, true);
        send(&h, MsgType::ScreenStartRequest, video_less(SID));
        let evs: Vec<Value> = (0..10)
            .map(|_| json!({"k": "rel", "dx": 1000, "dy": 0}))
            .collect();
        send(
            &h,
            MsgType::InputEvent,
            json!({"session_id": SID, "seq": 1, "events": evs}),
        );
        let inj = lock(&b.injected).clone();
        assert_eq!(inj.len(), 1);
        assert_eq!(inj[0]["dx"], input_gate::MAX_REL_BATCH);
    }

    #[test]
    fn busy_disabled_unsupported_codec_and_no_capture_are_rejected_with_reasons() {
        let (h, _b, s) = rig(true, true);
        send(&h, MsgType::ScreenStartRequest, start_req(false));
        let sid2 = "1c7d2f1f-9b4c-4b63-8e1f-4d2a6b8e3c22";
        // 다른 폰이 요청하면 사용 중(같은 폰이 다시 요청하면 이어받는다: 아래 시험).
        let m2 = msg(
            MsgType::ScreenStartRequest,
            json!({"session_id": sid2, "codecs": ["mjpeg"]}),
        );
        h.on_frame(
            "99999999-2222-4333-8444-555555555555",
            MsgType::ScreenStartRequest,
            Flags::control(),
            2,
            &m2,
        );
        let rej = lock(&s.ctl)
            .iter()
            .find(|(_, v)| v["session_id"] == sid2)
            .unwrap()
            .1
            .clone();
        assert_eq!(
            (rej["accept"].clone(), rej["reason"].clone()),
            (json!(false), json!("busy"))
        );
        h.0.stop_current("user");
        send(
            &h,
            MsgType::ScreenStartRequest,
            json!({"session_id": sid2, "codecs": ["h264"]}),
        );
        assert_eq!(lock(&s.ctl).last().unwrap().1["reason"], "unsupported");
        h.0.set_enabled(false);
        send(&h, MsgType::ScreenStartRequest, start_req(true));
        assert_eq!(lock(&s.ctl).last().unwrap().1["reason"], "disabled");
        let (h2, _b2, s2) = rig(true, false);
        send(&h2, MsgType::ScreenStartRequest, start_req(true));
        assert_eq!(lock(&s2.ctl)[0].1["reason"], "unsupported");
    }

    #[test]
    fn input_is_applied_only_when_control_is_granted_and_rate_limited() {
        let (h, b, _s) = rig(true, true);
        send(&h, MsgType::ScreenStartRequest, start_req(true));
        let ev = json!({"k": "click", "x": 5000, "y": 5000});
        send(
            &h,
            MsgType::InputEvent,
            json!({"session_id": SID, "seq": 1, "events": [ev, ev]}),
        );
        assert_eq!(lock(&b.injected).len(), 2);
        // 다른 세션 번호는 무시
        send(
            &h,
            MsgType::InputEvent,
            json!({"session_id": "1c7d2f1f-9b4c-4b63-8e1f-4d2a6b8e3c22", "seq": 2, "events": [ev]}),
        );
        assert_eq!(lock(&b.injected).len(), 2);
        // 한 번에 32개까지만
        let many: Vec<Value> = (0..50).map(|_| ev.clone()).collect();
        send(
            &h,
            MsgType::InputEvent,
            json!({"session_id": SID, "seq": 3, "events": many}),
        );
        assert_eq!(lock(&b.injected).len(), 2 + 32);
        // 초당 240개 상한
        for i in 0..10 {
            let batch: Vec<Value> = (0..32).map(|_| ev.clone()).collect();
            send(
                &h,
                MsgType::InputEvent,
                json!({"session_id": SID, "seq": 10 + i, "events": batch}),
            );
        }
        assert_eq!(lock(&b.injected).len(), 240);
        h.0.stop_current("user");
        // 조작을 요청하지 않은 세션
        let (h2, b2, _) = rig(true, true);
        send(&h2, MsgType::ScreenStartRequest, start_req(false));
        send(
            &h2,
            MsgType::InputEvent,
            json!({"session_id": SID, "seq": 1, "events": [ev]}),
        );
        assert!(lock(&b2.injected).is_empty());
        // 입력을 넣을 수 없는 백엔드: control_granted=false
        let (h3, b3, s3) = rig(false, true);
        send(&h3, MsgType::ScreenStartRequest, start_req(true));
        assert_eq!(lock(&s3.ctl)[0].1["control_granted"], false);
        send(
            &h3,
            MsgType::InputEvent,
            json!({"session_id": SID, "seq": 1, "events": [ev]}),
        );
        assert!(lock(&b3.injected).is_empty());
    }

    #[test]
    fn remote_stop_and_a_broken_link_end_the_session() {
        let (h, _b, s) = rig(true, true);
        send(&h, MsgType::ScreenStartRequest, start_req(false));
        assert!(send(
            &h,
            MsgType::ScreenStop,
            json!({"session_id": SID, "reason": "user"})
        ));
        assert!(!h.0.view().active);
        send(&h, MsgType::ScreenStartRequest, start_req(false));
        wait(|| !lock(&s.data).is_empty());
        s.fail_data.store(true, Ordering::Relaxed);
        wait(|| !h.0.view().active);
    }

    #[test]
    fn features_follow_the_enabled_switch_and_inject_support() {
        let (h, _, _) = rig(true, true);
        assert_eq!(
            h.features(),
            vec!["screen_view", "remote_control", "screen_ack"]
        );
        h.0.set_enabled(false);
        assert!(h.features().is_empty());
        let (h2, _, _) = rig(false, true);
        assert_eq!(h2.features(), vec!["screen_view", "screen_ack"]);
    }
}
