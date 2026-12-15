//! 노트북이 "조종 주인(controller)"일 때(5단계 방향 ②, 규격 2.7): 폰에 화면 공유를 요청해 받은 JPEG를 창에 보여 주고, 마우스·키 입력을 폰에 보낸다.
//! 한 번에 세션 하나. 영상·입력 내용은 로그에 남기지 않는다.
use crate::appstore::random_uuid;
use crate::link::FrameHandler;
use crate::screen_codec as codec;
use crate::screen_source::Sink;
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
use lb_core::util::{uuid_to_bytes, uuid_to_string};
use serde_json::{json, Value};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

/// 화면 쪽(창)으로 알리는 길.
pub trait ViewerEvents: Send + Sync {
    /// 폰이 시작을 받아들였다(화면 크기, 조작 허용 여부).
    fn accepted(&self, width: u32, height: u32, control: bool);
    /// 영상 한 장(JPEG).
    fn frame(&self, jpeg: &[u8]);
    /// 세션이 끝났다(이유: user, busy, disabled, unsupported, permission_lost, peer_gone, timeout, error …).
    fn ended(&self, reason: &str);
}

#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
pub struct ViewerView {
    pub active: bool,
    pub accepted: bool,
    pub device_id: Option<String>,
    pub control: bool,
    pub frames: u64,
}

struct Session {
    id: [u8; 16],
    device_id: String,
    accepted: bool,
    control: bool,
    frames: u64,
    seq: u64,
    /// 폰이 `screen_ack`를 받아들였다: 영상 한 장을 화면에 넘길 때마다 SCREEN_ACK를 돌려준다.
    ack: bool,
    started: Instant,
    recent: Vec<Instant>,
}

pub struct ScreenViewerService {
    sink: Arc<dyn Sink>,
    events: Arc<dyn ViewerEvents>,
    cur: Mutex<Option<Session>>,
}

/// 시작 요청에 답이 없을 때 기다리는 시간(폰에서 허용 창을 누를 시간까지 넉넉히).
pub const ACCEPT_TIMEOUT: Duration = Duration::from_secs(45);

impl ScreenViewerService {
    pub fn new(sink: Arc<dyn Sink>, events: Arc<dyn ViewerEvents>) -> Arc<Self> {
        Arc::new(ScreenViewerService {
            sink,
            events,
            cur: Mutex::new(None),
        })
    }

    pub fn view(&self) -> ViewerView {
        let g = lock(&self.cur);
        ViewerView {
            active: g.is_some(),
            accepted: g.as_ref().is_some_and(|s| s.accepted),
            device_id: g.as_ref().map(|s| s.device_id.clone()),
            control: g.as_ref().is_some_and(|s| s.control),
            frames: g.as_ref().map(|s| s.frames).unwrap_or(0),
        }
    }

    /// 폰에 화면 공유를 요청한다. 이미 세션이 있으면 `Err("busy")`.
    pub fn start(self: &Arc<Self>, device_id: &str, want_control: bool) -> Result<(), String> {
        let sid = random_uuid().map_err(|_| "error".to_string())?;
        let Some(id) = uuid_to_bytes(&sid) else {
            return Err("error".into());
        };
        {
            let mut g = lock(&self.cur);
            if g.is_some() {
                return Err("busy".into());
            }
            *g = Some(Session {
                id,
                device_id: device_id.to_string(),
                accepted: false,
                control: false,
                frames: 0,
                seq: 0,
                ack: false,
                started: Instant::now(),
                recent: Vec::new(),
            });
        }
        let ok = self.sink.send_ctl(
            device_id,
            MsgType::ScreenStartRequest,
            Message::Other(
                MsgType::ScreenStartRequest,
                json!({"session_id": sid, "max_width": 1440, "max_height": 2560, "max_fps": 30,
                       "codecs": ["mjpeg"], "control": want_control, "orientation": "auto", "screen_ack": true}),
            ),
        );
        if !ok {
            lock(&self.cur).take();
            return Err("send_failed".into());
        }
        // 답이 없으면 끝낸다.
        let me = self.clone();
        std::thread::Builder::new()
            .name("lb-viewer-wait".into())
            .spawn(move || {
                std::thread::sleep(ACCEPT_TIMEOUT);
                let timed_out = lock(&me.cur)
                    .as_ref()
                    .is_some_and(|s| s.id == id && !s.accepted);
                if timed_out {
                    me.finish("timeout", true);
                }
            })
            .ok();
        Ok(())
    }

    /// 사용자가 종료를 눌렀다(우측 상단 버튼·창 닫기).
    pub fn stop(&self, reason: &str) {
        self.finish(reason, true);
    }

    fn finish(&self, reason: &str, notify_peer: bool) {
        let taken = lock(&self.cur).take();
        if let Some(s) = taken {
            if notify_peer {
                self.sink.send_ctl(
                    &s.device_id,
                    MsgType::ScreenStop,
                    Message::Other(
                        MsgType::ScreenStop,
                        json!({"session_id": uuid_to_string(&s.id), "reason": reason}),
                    ),
                );
            }
            self.sink.set_fast(false);
            self.events.ended(reason);
        }
    }

    pub fn device_gone(&self, device_id: &str) {
        let hit = lock(&self.cur)
            .as_ref()
            .is_some_and(|s| s.device_id.eq_ignore_ascii_case(device_id));
        if hit {
            self.finish("peer_gone", false);
        }
    }

    /// 입력 이벤트들을 폰에 보낸다(조작이 허용된 세션에서만, 한 번에 32개·초당 120개 이하).
    pub fn send_input(&self, events: Vec<Value>) {
        let mut g = lock(&self.cur);
        let Some(s) = g.as_mut() else { return };
        if !s.accepted || !s.control || events.is_empty() {
            return;
        }
        let now = Instant::now();
        s.recent
            .retain(|t| now.duration_since(*t) < Duration::from_secs(1));
        let room = crate::screen_source::MAX_EVENTS_PER_SEC.saturating_sub(s.recent.len());
        let take = events.len().min(crate::screen_source::MAX_EVENTS).min(room);
        if take == 0 {
            return;
        }
        for _ in 0..take {
            s.recent.push(now);
        }
        s.seq += 1;
        let body = json!({"session_id": uuid_to_string(&s.id), "seq": s.seq,
                          "events": events.into_iter().take(take).collect::<Vec<_>>()});
        let dev = s.device_id.clone();
        drop(g);
        self.sink.send_ctl(
            &dev,
            MsgType::InputEvent,
            Message::Other(MsgType::InputEvent, body),
        );
    }

    fn matches(&self, device_id: &str, sid: Option<&str>) -> bool {
        let g = lock(&self.cur);
        match (g.as_ref(), sid.and_then(uuid_to_bytes)) {
            (Some(s), Some(id)) => s.id == id && s.device_id.eq_ignore_ascii_case(device_id),
            _ => false,
        }
    }

    pub fn session_started_at(&self) -> Option<Instant> {
        lock(&self.cur).as_ref().map(|s| s.started)
    }
}

impl FrameHandler for ScreenViewerService {
    fn on_frame(&self, device_id: &str, t: MsgType, _f: Flags, _rid: u64, m: &Message) -> bool {
        let Message::Other(_, v) = m else {
            return false;
        };
        let sid = v.get("session_id").and_then(Value::as_str);
        match t {
            MsgType::ScreenStartAccept => {
                if !self.matches(device_id, sid) {
                    return false;
                }
                if v.get("accept").and_then(Value::as_bool) != Some(true) {
                    let r = v.get("reason").and_then(Value::as_str).unwrap_or("error");
                    self.finish(r, false);
                    return true;
                }
                let w = v.get("width").and_then(Value::as_u64).unwrap_or(0) as u32;
                let h = v.get("height").and_then(Value::as_u64).unwrap_or(0) as u32;
                let control = v
                    .get("control_granted")
                    .and_then(Value::as_bool)
                    .unwrap_or(false);
                {
                    let mut g = lock(&self.cur);
                    if let Some(s) = g.as_mut() {
                        s.accepted = true;
                        s.control = control;
                        s.ack = v.get("screen_ack").and_then(Value::as_bool) == Some(true);
                    }
                }
                self.sink.set_fast(true);
                self.events.accepted(w, h, control);
                true
            }
            MsgType::ScreenStop => {
                if !self.matches(device_id, sid) {
                    return false;
                }
                let r = v
                    .get("reason")
                    .and_then(Value::as_str)
                    .unwrap_or("peer_gone");
                self.finish(r, false);
                true
            }
            _ => false,
        }
    }

    fn on_data(&self, device_id: &str, t: MsgType, payload: &[u8]) {
        if t != MsgType::ScreenData {
            return;
        }
        let Some(u) = codec::unpack(payload) else {
            return;
        };
        {
            let mut g = lock(&self.cur);
            let Some(s) = g.as_mut() else { return };
            if s.id != u.session || !s.accepted || !s.device_id.eq_ignore_ascii_case(device_id) {
                return;
            }
            s.frames += 1;
        }
        let (seq, session) = (u.seq, u.session);
        self.events.frame(u.data);
        // 화면에 넘겼다: 보낸 쪽이 다음 장을 보내도 된다고 알린다(옛 폰은 협상하지 않아 보내지 않는다).
        let ack = lock(&self.cur).as_ref().is_some_and(|s| s.ack);
        if ack {
            self.sink.send_ctl(
                device_id,
                MsgType::ScreenAck,
                Message::Other(
                    MsgType::ScreenAck,
                    json!({"session_id": uuid_to_string(&session), "seq": seq}),
                ),
            );
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[derive(Default)]
    struct Ctl(Mutex<Vec<(MsgType, Value)>>);
    impl Sink for Ctl {
        fn send_ctl(&self, _d: &str, t: MsgType, m: Message) -> bool {
            if let Message::Other(_, v) = m {
                lock(&self.0).push((t, v));
            }
            true
        }
        fn send_data(&self, _d: &str, _b: Vec<u8>) -> bool {
            true
        }
        fn set_fast(&self, _on: bool) {}
    }
    #[derive(Default)]
    struct Ev {
        accepted: Mutex<Vec<(u32, u32, bool)>>,
        frames: Mutex<usize>,
        ended: Mutex<Vec<String>>,
    }
    impl ViewerEvents for Ev {
        fn accepted(&self, w: u32, h: u32, c: bool) {
            lock(&self.accepted).push((w, h, c));
        }
        fn frame(&self, _j: &[u8]) {
            *lock(&self.frames) += 1;
        }
        fn ended(&self, r: &str) {
            lock(&self.ended).push(r.to_string());
        }
    }

    fn setup() -> (Arc<ScreenViewerService>, Arc<Ctl>, Arc<Ev>, String) {
        let c = Arc::new(Ctl::default());
        let e = Arc::new(Ev::default());
        let s = ScreenViewerService::new(c.clone(), e.clone());
        s.start("dev", true).unwrap();
        let sid = lock(&c.0)[0].1["session_id"].as_str().unwrap().to_string();
        (s, c, e, sid)
    }
    fn msg(t: MsgType, v: Value) -> Message {
        Message::Other(t, v)
    }
    fn feed(s: &ScreenViewerService, t: MsgType, v: Value) -> bool {
        s.on_frame("dev", t, Flags::control(), 1, &msg(t, v))
    }

    #[test]
    fn accept_frames_input_and_stop_flow() {
        let (s, c, e, sid) = setup();
        assert!(!s.view().accepted);
        // 다른 세션의 답은 무시
        assert!(!feed(
            &s,
            MsgType::ScreenStartAccept,
            json!({"session_id": "00000000-0000-4000-8000-000000000000", "accept": true})
        ));
        // 받아들이기 전 입력은 나가지 않는다
        s.send_input(vec![json!({"k": "click", "x": 1, "y": 1})]);
        assert_eq!(lock(&c.0).len(), 1);
        assert!(feed(
            &s,
            MsgType::ScreenStartAccept,
            json!({"session_id": sid, "accept": true, "width": 1080, "height": 2340, "control_granted": true})
        ));
        assert_eq!(lock(&e.accepted)[0], (1080, 2340, true));
        let id = uuid_to_bytes(&sid).unwrap();
        let body = codec::pack(&id, 0, 0, codec::FLAG_KEY, &[1, 2, 3]).unwrap();
        s.on_data("dev", MsgType::ScreenData, &body);
        s.on_data("other", MsgType::ScreenData, &body);
        assert_eq!(*lock(&e.frames), 1);
        s.send_input(vec![json!({"k": "click", "x": 5000, "y": 5000, "b": "l"})]);
        let sent = lock(&c.0).last().unwrap().clone();
        assert_eq!(sent.0, MsgType::InputEvent);
        assert_eq!(sent.1["events"].as_array().unwrap().len(), 1);
        s.stop("user");
        assert_eq!(lock(&c.0).last().unwrap().0, MsgType::ScreenStop);
        assert_eq!(lock(&e.ended)[0], "user");
        assert!(!s.view().active);
    }

    #[test]
    fn acks_frames_only_when_the_phone_negotiated_screen_ack() {
        // 요청에는 항상 screen_ack: true를 싣는다.
        let (s, c, _e, sid) = setup();
        assert_eq!(lock(&c.0)[0].1["screen_ack"], true);
        let id = uuid_to_bytes(&sid).unwrap();
        // 옛 폰: 협상 없음 -> 확인을 보내지 않는다.
        feed(
            &s,
            MsgType::ScreenStartAccept,
            json!({"session_id": sid, "accept": true, "width": 10, "height": 10}),
        );
        let n = lock(&c.0).len();
        s.on_data(
            "dev",
            MsgType::ScreenData,
            &codec::pack(&id, 7, 0, codec::FLAG_KEY, &[1]).unwrap(),
        );
        assert_eq!(lock(&c.0).len(), n);
        // 새 폰: 장마다 확인(누적 번호).
        let (s, c, _e, sid) = setup();
        let id = uuid_to_bytes(&sid).unwrap();
        feed(
            &s,
            MsgType::ScreenStartAccept,
            json!({"session_id": sid, "accept": true, "width": 10, "height": 10, "screen_ack": true}),
        );
        s.on_data(
            "dev",
            MsgType::ScreenData,
            &codec::pack(&id, 7, 0, codec::FLAG_KEY, &[1]).unwrap(),
        );
        let last = lock(&c.0).last().unwrap().clone();
        assert_eq!(last.0, MsgType::ScreenAck);
        assert_eq!(
            (last.1["seq"].as_u64(), last.1["session_id"].as_str()),
            (Some(7), Some(sid.as_str()))
        );
    }

    #[test]
    fn reject_view_only_busy_and_gone() {
        let (s, _c, e, sid) = setup();
        assert_eq!(s.start("dev", true), Err("busy".into()));
        assert!(feed(
            &s,
            MsgType::ScreenStartAccept,
            json!({"session_id": sid, "accept": false, "reason": "disabled"})
        ));
        assert_eq!(lock(&e.ended)[0], "disabled");
        let (s, c, e, sid) = setup();
        feed(
            &s,
            MsgType::ScreenStartAccept,
            json!({"session_id": sid, "accept": true, "width": 100, "height": 200, "control_granted": false}),
        );
        s.send_input(vec![json!({"k": "click", "x": 1, "y": 1})]);
        assert_eq!(lock(&c.0).len(), 1); // 보기 전용이면 입력은 안 나간다
        s.device_gone("dev");
        assert_eq!(lock(&e.ended)[0], "peer_gone");
        assert_eq!(lock(&c.0).len(), 1); // 끊긴 경우 STOP은 보내지 않는다
    }

    #[test]
    fn peer_stop_ends_session() {
        let (s, _c, e, sid) = setup();
        feed(
            &s,
            MsgType::ScreenStartAccept,
            json!({"session_id": sid, "accept": true, "width": 1, "height": 1}),
        );
        assert!(feed(
            &s,
            MsgType::ScreenStop,
            json!({"session_id": sid, "reason": "permission_lost"})
        ));
        assert_eq!(lock(&e.ended)[0], "permission_lost");
    }
}
