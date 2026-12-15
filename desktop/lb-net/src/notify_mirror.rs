//! 폰 알림 받기(NOTIFICATION 0x0401, 규격 2.6). 연결된 내 폰이 보낸 알림을 검사해 화면 쪽([`NotifyEvents`])으로 넘긴다.
//! 검사: 응답이 아닌 프레임만, 필드 모양, 보낸 지 5분(+60초 오차) 넘으면 버림, 같은 `notif_id` 중복 무시, 1분에 30건 상한.
use crate::link::FrameHandler;
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
use serde_json::Value;
use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

/// 화면에 보여 줄 알림.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Incoming {
    pub device_id: String,
    pub app_name: String,
    pub title: String,
    pub text: String,
    /// 폰이 내용을 숨기고 앱 이름만 보냈는가.
    pub app_only: bool,
}

pub trait NotifyEvents: Send + Sync {
    fn show(&self, n: Incoming);
}

/// 폰으로 닫기·답장을 보내는 길(직접 연결이면 직접, 아니면 인터넷 중계; 두 경로 모두 종단 간 암호화).
pub trait NotifySink: Send + Sync {
    fn send(&self, device_id: &str, t: MsgType, body: Value) -> bool;
}

/// 알림 목록의 한 줄(닫기·답장용). 폰이 내용을 숨긴(app_only) 알림도 닫기는 된다.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Item {
    pub device_id: String,
    pub notif_id: String,
    pub app_name: String,
    pub title: String,
    pub text: String,
    pub can_reply: bool,
    /// 받은 시각(목록에 오래 남지 않게 TTL 계산용).
    pub at: Instant,
}

/// 목록에 알림을 남겨 두는 최대 시간. 폰 알림에는 인증 코드·메시지가 있어 오래 쥐고 있지 않는다.
pub const ITEM_TTL: Duration = Duration::from_secs(30 * 60);
const MAX_ITEMS: usize = 20;
/// 답장 글자 수 상한(UTF-8 4 KiB, 규격 2.6).
pub const MAX_REPLY_BYTES: usize = 4096;

const TTL_MS: i64 = 5 * 60_000 + 60_000;
const MAX_PER_MIN: usize = 30;

pub struct NotifyService {
    enabled: AtomicBool,
    /// 집중 모드(제작팀 B) 동안 잠시 멈춤. 켜짐·꺼짐 설정과 별개라 끝나면 원래대로 돌아온다.
    paused: AtomicBool,
    events: Arc<dyn NotifyEvents>,
    recent: Mutex<VecDeque<Instant>>,
    seen: Mutex<VecDeque<String>>,
    shown: Mutex<u64>,
    items: Mutex<VecDeque<Item>>,
    sink: Mutex<Option<Arc<dyn NotifySink>>>,
    /// 마지막 답장 결과(화면에 한 줄로 보인다).
    last_reply: Mutex<Option<String>>,
}

fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

fn clip(s: &str, max: usize) -> String {
    s.chars()
        .map(|c| if c.is_control() && c != '\n' { ' ' } else { c })
        .take(max)
        .collect()
}

impl NotifyService {
    pub fn new(enabled: bool, events: Arc<dyn NotifyEvents>) -> Arc<Self> {
        Arc::new(NotifyService {
            enabled: AtomicBool::new(enabled),
            paused: AtomicBool::new(false),
            events,
            recent: Mutex::new(VecDeque::new()),
            seen: Mutex::new(VecDeque::new()),
            shown: Mutex::new(0),
            items: Mutex::new(VecDeque::new()),
            sink: Mutex::new(None),
            last_reply: Mutex::new(None),
        })
    }

    pub fn set_sink(&self, s: Option<Arc<dyn NotifySink>>) {
        *lock(&self.sink) = s;
    }

    pub fn items(&self) -> Vec<Item> {
        self.items_at(Instant::now())
    }

    pub fn items_at(&self, now: Instant) -> Vec<Item> {
        self.purge_at(now);
        lock(&self.items).iter().rev().cloned().collect()
    }

    /// TTL이 지난 알림을 목록에서 뺀다.
    pub fn purge_at(&self, now: Instant) {
        lock(&self.items).retain(|i| now.saturating_duration_since(i.at) < ITEM_TTL);
    }

    pub fn last_reply(&self) -> Option<String> {
        lock(&self.last_reply).clone()
    }

    /// 노트북에서 닫는다: 목록에서 지우고 폰에 닫으라고 알린다(폰 설정이 꺼져 있으면 폰은 무시한다). 목록에 없으면 false.
    pub fn dismiss(&self, device_id: &str, notif_id: &str) -> bool {
        let removed = {
            let mut it = lock(&self.items);
            let n = it.len();
            it.retain(|i| !(i.device_id == device_id && i.notif_id == notif_id));
            it.len() != n
        };
        if removed {
            if let Some(s) = lock(&self.sink).clone() {
                s.send(
                    device_id,
                    MsgType::NotificationDismiss,
                    serde_json::json!({ "notif_id": notif_id }),
                );
            }
        }
        removed
    }

    /// 빠른 답장. 폰이 `can_reply`로 알린 알림에만, 글이 비어 있지 않고 4 KiB 이하일 때만 보낸다. 오류는 쉬운 말.
    pub fn reply(&self, device_id: &str, notif_id: &str, text: &str) -> Result<(), String> {
        let t = text.trim();
        if t.is_empty() {
            return Err("보낼 글을 입력해 주세요.".into());
        }
        if t.len() > MAX_REPLY_BYTES {
            return Err("글이 너무 길어요(4 KiB 이하).".into());
        }
        self.purge_at(Instant::now());
        let ok = lock(&self.items)
            .iter()
            .any(|i| i.device_id == device_id && i.notif_id == notif_id && i.can_reply);
        if !ok {
            return Err("이 알림은 답장할 수 없어요.".into());
        }
        let sink = lock(&self.sink)
            .clone()
            .ok_or("폰으로 보낼 길이 아직 준비되지 않았어요.")?;
        if sink.send(
            device_id,
            MsgType::NotificationReply,
            serde_json::json!({ "notif_id": notif_id, "reply_text": t }),
        ) {
            *lock(&self.last_reply) = Some("답장을 폰에 보냈어요(폰의 결과를 기다리는 중).".into());
            Ok(())
        } else {
            Err("폰에 보내지 못했어요. 연결을 확인해 주세요.".into())
        }
    }

    fn on_reply_result(&self, v: &Value) {
        let ok = v.get("ok").and_then(Value::as_bool).unwrap_or(false);
        let why = clip(v.get("reason").and_then(Value::as_str).unwrap_or(""), 120);
        *lock(&self.last_reply) = Some(if ok {
            "답장이 폰에서 전송됐어요.".to_string()
        } else {
            format!("답장하지 못했어요: {why}")
        });
    }

    pub fn set_enabled(&self, on: bool) {
        self.enabled.store(on, Ordering::Relaxed);
        if !on {
            lock(&self.items).clear();
        }
    }

    pub fn enabled(&self) -> bool {
        self.enabled.load(Ordering::Relaxed)
    }

    /// 집중 모드가 노트북 앱 안의 알림 보여 주기를 멈추게/되살리게 한다(받은 알림은 버린다).
    pub fn set_paused(&self, on: bool) {
        self.paused.store(on, Ordering::Relaxed);
        if on {
            lock(&self.items).clear();
        }
    }

    pub fn paused(&self) -> bool {
        self.paused.load(Ordering::Relaxed)
    }

    pub fn shown(&self) -> u64 {
        *lock(&self.shown)
    }

    fn handle(&self, device_id: &str, v: &Value, now: i64) {
        if !self.enabled() || self.paused() {
            return;
        }
        let s = |k: &str| v.get(k).and_then(Value::as_str);
        let (Some(id), Some(app)) = (s("notif_id"), s("app_name")) else {
            return;
        };
        let ts = v.get("ts_posted").and_then(Value::as_i64).unwrap_or(now);
        if now - ts > TTL_MS || ts - now > 60_000 {
            return; // 너무 오래됐거나 시계가 크게 어긋난 알림
        }
        {
            let mut seen = lock(&self.seen);
            let key = format!("{device_id}/{id}/{ts}");
            if seen.contains(&key) {
                return;
            }
            seen.push_back(key);
            while seen.len() > 128 {
                seen.pop_front();
            }
        }
        {
            let mut r = lock(&self.recent);
            let t = Instant::now();
            while r
                .front()
                .is_some_and(|x| t.duration_since(*x) > Duration::from_secs(60))
            {
                r.pop_front();
            }
            if r.len() >= MAX_PER_MIN {
                return;
            }
            r.push_back(t);
        }
        let app_only = s("redacted") == Some("app_only");
        {
            let mut it = lock(&self.items);
            it.retain(|i| !(i.device_id == device_id && i.notif_id == id));
            it.push_back(Item {
                device_id: device_id.to_string(),
                notif_id: id.to_string(),
                app_name: clip(app, 100),
                title: if app_only {
                    String::new()
                } else {
                    clip(s("title").unwrap_or(""), 200)
                },
                text: if app_only {
                    String::new()
                } else {
                    clip(s("text").unwrap_or(""), 600)
                },
                can_reply: !app_only && v.get("can_reply").and_then(Value::as_bool) == Some(true),
                at: Instant::now(),
            });
            while it.len() > MAX_ITEMS {
                it.pop_front();
            }
        }
        let n = Incoming {
            device_id: device_id.to_string(),
            app_name: clip(app, 100),
            title: if app_only {
                String::new()
            } else {
                clip(s("title").unwrap_or(""), 200)
            },
            text: if app_only {
                String::new()
            } else {
                clip(s("text").unwrap_or(""), 600)
            },
            app_only,
        };
        *lock(&self.shown) += 1;
        self.events.show(n);
    }
}

impl FrameHandler for NotifyService {
    fn on_frame(&self, device_id: &str, t: MsgType, f: Flags, _rid: u64, m: &Message) -> bool {
        match t {
            MsgType::Notification => {
                if let (false, Message::Other(_, v)) = (f.is_response(), m) {
                    self.handle(device_id, v, now_ms());
                }
                true
            }
            MsgType::NotificationDismiss => {
                // 폰에서 닫았다: 목록에서 지운다(되돌려 보내지 않는다).
                if let (false, Message::Other(_, v)) = (f.is_response(), m) {
                    if let Some(id) = v.get("notif_id").and_then(Value::as_str) {
                        lock(&self.items)
                            .retain(|i| !(i.device_id == device_id && i.notif_id == id));
                    }
                }
                true
            }
            MsgType::NotificationReply => {
                if let (true, Message::Other(_, v)) = (f.is_response(), m) {
                    self.on_reply_result(v);
                }
                true
            }
            _ => false,
        }
    }

    fn features(&self) -> Vec<String> {
        if self.enabled() {
            vec!["notification".to_string()]
        } else {
            Vec::new()
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[derive(Default)]
    struct Rec(Mutex<Vec<Incoming>>);
    impl NotifyEvents for Rec {
        fn show(&self, n: Incoming) {
            lock(&self.0).push(n);
        }
    }
    fn svc(on: bool) -> (Arc<NotifyService>, Arc<Rec>) {
        let r = Arc::new(Rec::default());
        (NotifyService::new(on, r.clone()), r)
    }
    fn body(id: &str, ts: i64) -> Value {
        json!({"notif_id": id, "app_name": "앱", "title": "제목", "text": "내용", "redacted": "none", "ts_posted": ts})
    }

    #[test]
    fn items_are_cleared_on_off_or_pause_and_expire_after_ttl() {
        let (s, _r) = svc(true);
        let now = now_ms();
        s.handle("d", &body("a", now), now);
        assert_eq!(s.items().len(), 1);
        s.set_paused(true);
        assert!(s.items().is_empty(), "집중 모드 시작에 목록을 비운다");
        s.set_paused(false);
        s.handle("d", &body("b", now), now);
        assert_eq!(s.items().len(), 1);
        s.set_enabled(false);
        assert!(s.items().is_empty(), "스위치를 끄면 목록을 비운다");
        s.set_enabled(true);
        s.handle("d", &body("c", now), now);
        let t0 = Instant::now();
        assert_eq!(s.items_at(t0 + ITEM_TTL - Duration::from_secs(5)).len(), 1);
        assert!(s
            .items_at(t0 + ITEM_TTL + Duration::from_secs(5))
            .is_empty());
        // 만료된 알림에는 답장할 수 없다
        s.handle("d", &body("e", now), now);
        s.purge_at(Instant::now() + ITEM_TTL + Duration::from_secs(1));
        assert!(s.reply("d", "e", "hi").is_err());
    }

    #[test]
    fn shows_valid_notification_once() {
        let (s, r) = svc(true);
        s.handle("d", &body("a", 1_000), 1_000);
        s.handle("d", &body("a", 1_000), 1_000);
        assert_eq!(lock(&r.0).len(), 1);
        assert_eq!(lock(&r.0)[0].title, "제목");
    }

    #[test]
    fn drops_old_disabled_and_app_only_hides_content() {
        let (s, r) = svc(true);
        s.handle("d", &body("old", 0), 10 * 60_000);
        assert!(lock(&r.0).is_empty());
        let mut b = body("m", 5);
        b["redacted"] = json!("app_only");
        s.handle("d", &b, 5);
        let got = lock(&r.0)[0].clone();
        assert!(got.app_only && got.title.is_empty() && got.text.is_empty());
        let (off, r2) = svc(false);
        off.handle("d", &body("x", 5), 5);
        assert!(lock(&r2.0).is_empty());
    }

    #[derive(Default)]
    struct Snd(Mutex<Vec<(MsgType, Value)>>);
    impl NotifySink for Snd {
        fn send(&self, _d: &str, t: MsgType, b: Value) -> bool {
            lock(&self.0).push((t, b));
            true
        }
    }

    #[test]
    fn dismiss_both_ways() {
        let (s, _r) = svc(true);
        let snd = Arc::new(Snd::default());
        s.set_sink(Some(snd.clone()));
        s.handle("d", &body("a", 1_000), 1_000);
        s.handle("d", &body("b", 1_000), 1_000);
        assert_eq!(s.items().len(), 2);
        // 폰이 닫음 -> 목록에서만 지움, 폰으로 되돌려 보내지 않음
        let m = Message::Other(MsgType::NotificationDismiss, json!({"notif_id": "a"}));
        assert!(s.on_frame("d", MsgType::NotificationDismiss, Flags::default(), 1, &m));
        assert_eq!(s.items().len(), 1);
        assert!(lock(&snd.0).is_empty());
        // 노트북이 닫음 -> 폰에 알림, 모르는 알림은 보내지 않음
        assert!(s.dismiss("d", "b"));
        assert!(!s.dismiss("d", "b"));
        assert_eq!(lock(&snd.0).len(), 1);
        assert_eq!(lock(&snd.0)[0].0, MsgType::NotificationDismiss);
    }

    #[test]
    fn reply_rules() {
        let (s, _r) = svc(true);
        let snd = Arc::new(Snd::default());
        s.set_sink(Some(snd.clone()));
        let mut b = body("r", 1_000);
        b["can_reply"] = json!(true);
        s.handle("d", &b, 1_000);
        s.handle("d", &body("n", 1_000), 1_000);
        assert!(s.reply("d", "n", "hi").is_err()); // 답장 불가 알림
        assert!(s.reply("d", "zz", "hi").is_err());
        assert!(s.reply("d", "r", "   ").is_err());
        assert!(s.reply("d", "r", &"가".repeat(1400)).is_err());
        assert!(s.reply("d", "r", " 안녕 ").is_ok());
        let sent = lock(&snd.0);
        assert_eq!(sent.len(), 1);
        assert_eq!(sent[0].1["reply_text"], "안녕");
        drop(sent);
        let res = Message::Other(
            MsgType::NotificationReply,
            json!({"notif_id": "r", "ok": false, "reason": "앱이 답장을 받지 않아요"}),
        );
        s.on_frame(
            "d",
            MsgType::NotificationReply,
            Flags::control().with_response(),
            2,
            &res,
        );
        assert!(s.last_reply().unwrap().contains("앱이 답장을 받지 않아요"));
    }

    #[test]
    fn app_only_never_replyable() {
        let (s, _r) = svc(true);
        let mut b = body("m", 5);
        b["redacted"] = json!("app_only");
        b["can_reply"] = json!(true);
        s.handle("d", &b, 5);
        assert!(!s.items()[0].can_reply);
    }

    #[test]
    fn rate_limited() {
        let (s, r) = svc(true);
        for i in 0..40 {
            s.handle("d", &body(&format!("n{i}"), i), i);
        }
        assert_eq!(lock(&r.0).len(), MAX_PER_MIN);
    }

    #[test]
    fn paused_drops_then_resumes() {
        let (s, r) = svc(true);
        s.set_paused(true);
        s.handle("d", &body("p1", 7), 7);
        assert!(lock(&r.0).is_empty());
        s.set_paused(false);
        s.handle("d", &body("p2", 8), 8);
        assert_eq!(lock(&r.0).len(), 1);
    }
}
