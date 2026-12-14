//! 빠른 전달 받기(규격 2.11, 메시지 0x0901 QUICK_SEND·0x0902 QUICK_RESULT): 폰이 글·서명 그림을 노트북으로 보낸다.
//!
//! 종류(`kind`): `clip_text`(노트북 클립보드에 글 넣기), `type_text`(노트북 커서 위치에 글 입력: 받아쓰기·작업 주머니),
//! `image_clip`(PNG를 클립보드에), `image_file`(PNG를 노트북 "다운로드/LinkBridge" 폴더에 저장).
//!
//! 안전: 사용자가 켠 때만(기본 꺼짐, 꺼져 있으면 `disabled`), 등록된 기기의 직접 연결 요청만(`FrameHandler`가 등록 기기에서만 불린다),
//! 분당 60개, 글 4000자(제어문자는 줄바꿈만 허용), PNG는 원본 48,000바이트·가로세로 4000픽셀 이하·PNG 머리말 검사.
//! 파일 이름은 노트북이 직접 만든다(폰이 정한 이름·경로는 쓰지 않는다). 같은 `req`가 다시 오면 다시 하지 않고 이전 결과를 돌려준다.
//! 글·그림 내용은 로그에 남기지 않는다.
use crate::link::FrameHandler;
use crate::screen_source::Sink;
use base64::{engine::general_purpose::STANDARD, Engine};
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
use serde_json::{json, Value};
use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

pub const MAX_PER_MIN: usize = 60;
pub const MAX_TEXT_CHARS: usize = 4000;
pub const MAX_PNG_BYTES: usize = 48_000;
pub const MAX_PNG_SIDE: u32 = 4000;
const SEEN_MAX: usize = 64;

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

/// OS에 닿는 일(시험에서는 가짜).
pub trait QuickBackend: Send + Sync {
    /// 클립보드·커서 입력이 되는 OS인가(Windows만). 아니면 파일 저장만 광고한다.
    fn clip_supported(&self) -> bool;
    fn clip_text(&self, text: &str) -> bool;
    fn type_text(&self, text: &str) -> bool;
    fn clip_png(&self, png: &[u8]) -> bool;
    /// 다운로드/LinkBridge 폴더에 저장하고 사람이 읽을 폴더 이름을 돌려준다.
    fn save_png(&self, file_name: &str, png: &[u8]) -> Result<String, String>;
}

/// 화면에 보일 상태.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
pub struct QuickView {
    pub enabled: bool,
    pub clip_supported: bool,
    pub handled: u64,
    pub last: String,
}

pub struct QuickService {
    backend: Arc<dyn QuickBackend>,
    sink: Arc<dyn Sink>,
    enabled: AtomicBool,
    recent: Mutex<VecDeque<Instant>>,
    seen: Mutex<VecDeque<(String, String, Value)>>,
    handled: AtomicU64,
    last: Mutex<String>,
    file_seq: AtomicU64,
}

/// 본문 글 검사: 줄바꿈 외 제어문자·보이지 않는 방향 문자는 거절, 길이 제한.
pub fn valid_text(t: &str) -> bool {
    let n = t.chars().count();
    n > 0
        && n <= MAX_TEXT_CHARS
        && !t.chars().any(|c| {
            (c.is_control() && c != '\n')
                || matches!(c, '\u{202A}'..='\u{202E}' | '\u{2066}'..='\u{2069}')
        })
}

/// PNG 머리말(8바이트 서명 + IHDR)과 크기를 본다. 그림 해석은 하지 않는다.
pub fn valid_png(b: &[u8]) -> bool {
    const SIG: [u8; 8] = [0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A];
    if b.len() < 33 || b.len() > MAX_PNG_BYTES || b[..8] != SIG || &b[12..16] != b"IHDR" {
        return false;
    }
    let w = u32::from_be_bytes([b[16], b[17], b[18], b[19]]);
    let h = u32::from_be_bytes([b[20], b[21], b[22], b[23]]);
    (1..=MAX_PNG_SIDE).contains(&w) && (1..=MAX_PNG_SIDE).contains(&h)
}

fn result(req: &str, status: &str, msg: &str) -> Value {
    json!({"req": req, "status": status, "message": msg})
}

impl QuickService {
    pub fn new(backend: Arc<dyn QuickBackend>, sink: Arc<dyn Sink>, enabled: bool) -> Arc<Self> {
        Arc::new(QuickService {
            backend,
            sink,
            enabled: AtomicBool::new(enabled),
            recent: Mutex::new(VecDeque::new()),
            seen: Mutex::new(VecDeque::new()),
            handled: AtomicU64::new(0),
            last: Mutex::new(String::new()),
            file_seq: AtomicU64::new(0),
        })
    }

    pub fn set_enabled(&self, on: bool) {
        self.enabled.store(on, Ordering::Relaxed);
    }
    pub fn enabled(&self) -> bool {
        self.enabled.load(Ordering::Relaxed)
    }
    pub fn view(&self) -> QuickView {
        QuickView {
            enabled: self.enabled(),
            clip_supported: self.backend.clip_supported(),
            handled: self.handled.load(Ordering::Relaxed),
            last: lock(&self.last).clone(),
        }
    }

    fn rate_ok(&self) -> bool {
        let now = Instant::now();
        let mut r = lock(&self.recent);
        while r
            .front()
            .is_some_and(|t| now.duration_since(*t) > Duration::from_secs(60))
        {
            r.pop_front();
        }
        if r.len() >= MAX_PER_MIN {
            return false;
        }
        r.push_back(now);
        true
    }

    /// 요청 하나를 처리해 결과 본문을 만든다(`req`가 올바르지 않으면 None: 돌려줄 곳이 없다).
    pub fn process(&self, device_id: &str, v: &Value) -> Option<Value> {
        let req = v.get("req").and_then(Value::as_str)?;
        if req.is_empty()
            || req.len() > 64
            || !req
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
        {
            return None;
        }
        if let Some((_, _, r)) = lock(&self.seen)
            .iter()
            .find(|(d, q, _)| d == device_id && q == req)
        {
            return Some(r.clone());
        }
        let out = self.run(req, v);
        if out["status"] != "rate" && out["status"] != "disabled" {
            let mut s = lock(&self.seen);
            s.push_back((device_id.to_string(), req.to_string(), out.clone()));
            while s.len() > SEEN_MAX {
                s.pop_front();
            }
        }
        self.handled.fetch_add(1, Ordering::Relaxed);
        *lock(&self.last) = out["message"].as_str().unwrap_or("").to_string();
        Some(out)
    }

    fn run(&self, req: &str, v: &Value) -> Value {
        if !self.enabled() {
            return result(
                req,
                "disabled",
                "노트북에서 '폰이 보낸 글·그림 받기'가 꺼져 있어요.",
            );
        }
        if !self.rate_ok() {
            return result(req, "rate", "너무 자주 보냈어요. 잠시 뒤에 다시 해 주세요.");
        }
        let kind = v.get("kind").and_then(Value::as_str).unwrap_or("");
        match kind {
            "clip_text" | "type_text" => {
                if !self.backend.clip_supported() {
                    return result(
                        req,
                        "unsupported",
                        "이 노트북은 클립보드·입력을 지원하지 않아요.",
                    );
                }
                let t = v.get("text").and_then(Value::as_str).unwrap_or("");
                if !valid_text(t) {
                    return result(req, "invalid", "보낼 수 없는 글이에요.");
                }
                let ok = if kind == "clip_text" {
                    self.backend.clip_text(t)
                } else {
                    self.backend.type_text(t)
                };
                if ok {
                    let m = if kind == "clip_text" {
                        "노트북 클립보드에 넣었어요."
                    } else {
                        "노트북에 입력했어요."
                    };
                    result(req, "ok", m)
                } else {
                    result(req, "failed", "노트북이 받지 못했어요.")
                }
            }
            "image_clip" | "image_file" => {
                if kind == "image_clip" && !self.backend.clip_supported() {
                    return result(
                        req,
                        "unsupported",
                        "이 노트북은 그림 클립보드를 지원하지 않아요.",
                    );
                }
                let Some(png) = v
                    .get("png")
                    .and_then(Value::as_str)
                    .filter(|s| s.len() <= MAX_PNG_BYTES * 2)
                    .and_then(|s| STANDARD.decode(s).ok())
                    .filter(|b| valid_png(b))
                else {
                    return result(req, "invalid", "보낼 수 없는 그림이에요.");
                };
                if kind == "image_clip" {
                    if self.backend.clip_png(&png) {
                        result(req, "ok", "노트북 클립보드에 그림을 넣었어요.")
                    } else {
                        result(req, "failed", "노트북이 받지 못했어요.")
                    }
                } else {
                    let seq = self.file_seq.fetch_add(1, Ordering::Relaxed);
                    let ms = std::time::SystemTime::now()
                        .duration_since(std::time::UNIX_EPOCH)
                        .map(|d| d.as_millis())
                        .unwrap_or(0);
                    let name = format!("linkbridge-{ms}-{seq}.png");
                    match self.backend.save_png(&name, &png) {
                        Ok(folder) => result(
                            req,
                            "ok",
                            &format!("노트북의 '{folder}' 폴더에 저장했어요."),
                        ),
                        Err(_) => result(req, "failed", "노트북에 저장하지 못했어요."),
                    }
                }
            }
            _ => result(req, "invalid", "알 수 없는 요청이에요."),
        }
    }
}

/// 연결 스레드를 막지 않는 처리기(OS 호출이 오래 걸릴 수 있어 요청마다 스레드 하나).
pub struct QuickHandler(pub Arc<QuickService>);

impl FrameHandler for QuickHandler {
    fn on_frame(&self, device_id: &str, t: MsgType, f: Flags, _rid: u64, m: &Message) -> bool {
        if t != MsgType::QuickSend {
            return false;
        }
        let Message::Other(_, v) = m else {
            return true;
        };
        if f.is_response() {
            return true;
        }
        let svc = self.0.clone();
        let (d, v) = (device_id.to_string(), v.clone());
        let _ = std::thread::Builder::new()
            .name("lb-quick".into())
            .spawn(move || {
                if let Some(r) = svc.process(&d, &v) {
                    svc.sink.send_ctl(
                        &d,
                        MsgType::QuickResult,
                        Message::Other(MsgType::QuickResult, r),
                    );
                }
            });
        true
    }

    fn features(&self) -> Vec<String> {
        let mut v = vec!["quick_file".to_string()];
        if self.0.backend.clip_supported() {
            v.push("quick_clip".to_string());
        }
        v
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[derive(Default)]
    struct Fake {
        calls: Mutex<Vec<String>>,
        clip: bool,
    }
    impl QuickBackend for Fake {
        fn clip_supported(&self) -> bool {
            self.clip
        }
        fn clip_text(&self, t: &str) -> bool {
            lock(&self.calls).push(format!("clip:{t}"));
            true
        }
        fn type_text(&self, t: &str) -> bool {
            lock(&self.calls).push(format!("type:{t}"));
            true
        }
        fn clip_png(&self, p: &[u8]) -> bool {
            lock(&self.calls).push(format!("png:{}", p.len()));
            true
        }
        fn save_png(&self, n: &str, p: &[u8]) -> Result<String, String> {
            lock(&self.calls).push(format!("save:{}:{}", n.starts_with("linkbridge-"), p.len()));
            Ok("LinkBridge".into())
        }
    }
    struct NoSink;
    impl Sink for NoSink {
        fn send_ctl(&self, _d: &str, _t: MsgType, _m: Message) -> bool {
            true
        }
        fn send_data(&self, _d: &str, _b: Vec<u8>) -> bool {
            true
        }
        fn set_fast(&self, _on: bool) {}
    }

    fn svc(on: bool, clip: bool) -> (Arc<QuickService>, Arc<Fake>) {
        let f = Arc::new(Fake {
            clip,
            ..Default::default()
        });
        (QuickService::new(f.clone(), Arc::new(NoSink), on), f)
    }

    fn png(w: u32, h: u32, extra: usize) -> Vec<u8> {
        let mut b = vec![0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13];
        b.extend_from_slice(b"IHDR");
        b.extend_from_slice(&w.to_be_bytes());
        b.extend_from_slice(&h.to_be_bytes());
        b.extend_from_slice(&[8, 6, 0, 0, 0, 0, 0, 0, 0]);
        b.extend(vec![0u8; extra]);
        b
    }

    fn status(s: &QuickService, v: Value) -> String {
        s.process("d1", &v).unwrap()["status"]
            .as_str()
            .unwrap()
            .to_string()
    }

    #[test]
    fn off_by_default_touches_nothing() {
        let (s, f) = svc(false, true);
        assert_eq!(
            status(&s, json!({"req":"a","kind":"type_text","text":"hi"})),
            "disabled"
        );
        assert!(lock(&f.calls).is_empty());
    }

    #[test]
    fn text_kinds_and_validation() {
        let (s, f) = svc(true, true);
        assert_eq!(
            status(&s, json!({"req":"a","kind":"clip_text","text":"안녕"})),
            "ok"
        );
        assert_eq!(
            status(&s, json!({"req":"b","kind":"type_text","text":"줄\n바꿈"})),
            "ok"
        );
        assert_eq!(
            status(&s, json!({"req":"c","kind":"type_text","text":"a\u{7}b"})),
            "invalid"
        );
        assert_eq!(
            status(&s, json!({"req":"d","kind":"type_text","text":""})),
            "invalid"
        );
        let long = "가".repeat(MAX_TEXT_CHARS + 1);
        assert_eq!(
            status(&s, json!({"req":"e","kind":"clip_text","text":long})),
            "invalid"
        );
        assert_eq!(status(&s, json!({"req":"f","kind":"zzz"})), "invalid");
        assert_eq!(lock(&f.calls).len(), 2);
    }

    #[test]
    fn same_req_runs_once() {
        let (s, f) = svc(true, true);
        let v = json!({"req":"a","kind":"type_text","text":"x"});
        assert_eq!(status(&s, v.clone()), "ok");
        assert_eq!(status(&s, v), "ok");
        assert_eq!(lock(&f.calls).len(), 1);
    }

    #[test]
    fn bad_req_gets_no_answer() {
        let (s, _) = svc(true, true);
        assert!(s
            .process("d", &json!({"kind":"clip_text","text":"x"}))
            .is_none());
        assert!(s
            .process("d", &json!({"req":"a b","kind":"clip_text","text":"x"}))
            .is_none());
    }

    #[test]
    fn unsupported_os_still_saves_files() {
        let (s, f) = svc(true, false);
        assert_eq!(
            status(&s, json!({"req":"a","kind":"type_text","text":"x"})),
            "unsupported"
        );
        assert_eq!(
            status(
                &s,
                json!({"req":"b","kind":"image_clip","png":STANDARD.encode(png(10,10,0))})
            ),
            "unsupported"
        );
        assert_eq!(
            status(
                &s,
                json!({"req":"c","kind":"image_file","png":STANDARD.encode(png(10,10,0))})
            ),
            "ok"
        );
        assert_eq!(lock(&f.calls).len(), 1);
    }

    #[test]
    fn png_checks() {
        assert!(valid_png(&png(300, 100, 10)));
        assert!(!valid_png(&png(0, 100, 0)));
        assert!(!valid_png(&png(4001, 10, 0)));
        assert!(!valid_png(&png(10, 10, MAX_PNG_BYTES)));
        let mut bad = png(10, 10, 0);
        bad[1] = b'X';
        assert!(!valid_png(&bad));
        assert!(!valid_png(b"\x89PNG"));
        let (s, _) = svc(true, true);
        assert_eq!(
            status(&s, json!({"req":"a","kind":"image_file","png":"!!!"})),
            "invalid"
        );
    }

    #[test]
    fn rate_limit_per_minute() {
        let (s, _) = svc(true, true);
        for i in 0..MAX_PER_MIN {
            assert_eq!(
                status(
                    &s,
                    json!({"req":format!("r{i}"),"kind":"clip_text","text":"x"})
                ),
                "ok"
            );
        }
        assert_eq!(
            status(&s, json!({"req":"zz","kind":"clip_text","text":"x"})),
            "rate"
        );
    }

    #[test]
    fn features_depend_on_os_support() {
        let (s, _) = svc(true, false);
        assert_eq!(QuickHandler(s).features(), vec!["quick_file".to_string()]);
        let (s, _) = svc(true, true);
        assert_eq!(QuickHandler(s).features().len(), 2);
    }
}
