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
        })
    }

    pub fn set_enabled(&self, on: bool) {
        self.enabled.store(on, Ordering::Relaxed);
    }

    pub fn enabled(&self) -> bool {
        self.enabled.load(Ordering::Relaxed)
    }

    /// 집중 모드가 노트북 앱 안의 알림 보여 주기를 멈추게/되살리게 한다(받은 알림은 버린다).
    pub fn set_paused(&self, on: bool) {
        self.paused.store(on, Ordering::Relaxed);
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
            MsgType::NotificationDismiss => true,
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
