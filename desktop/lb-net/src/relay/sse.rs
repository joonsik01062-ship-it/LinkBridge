//! SSE 파서와 inbox 구독 스레드(규격 6.9.5).

use super::consts;
use super::db::Db;
use serde_json::Value;
use std::io::{BufRead, BufReader, Read};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::Sender;
use std::sync::Arc;
use std::time::{Duration, Instant};

/// 파싱된 SSE 이벤트.
#[derive(Debug, Clone, PartialEq)]
pub struct SseEvent {
    pub name: String,
    pub data: String,
}

/// 줄 단위 SSE 파서. `feed_line`에 줄(끝 줄바꿈 제외)을 넣으면 이벤트가 끝날 때 돌려준다.
#[derive(Default)]
pub struct SseParser {
    name: String,
    data: Vec<String>,
}

impl SseParser {
    pub fn feed_line(&mut self, line: &str) -> Option<SseEvent> {
        let line = line.trim_end_matches(['\r', '\n']);
        if line.is_empty() {
            if self.name.is_empty() && self.data.is_empty() {
                return None;
            }
            let ev = SseEvent {
                name: if self.name.is_empty() {
                    "message".into()
                } else {
                    std::mem::take(&mut self.name)
                },
                data: self.data.join("\n"),
            };
            self.name.clear();
            self.data.clear();
            return Some(ev);
        }
        if line.starts_with(':') {
            return None;
        }
        let (k, v) = line.split_once(':').unwrap_or((line, ""));
        let v = v.strip_prefix(' ').unwrap_or(v);
        match k {
            "event" => self.name = v.to_string(),
            "data" => self.data.push(v.to_string()),
            _ => {}
        }
        None
    }
}

/// 한 이벤트가 inbox에 뜻하는 것.
#[derive(Debug, Clone, PartialEq)]
pub enum InboxChange {
    /// (푸시 키, 항목 객체). 첫 `put /`나 새 항목.
    Entry(String, Value),
    /// 삭제 알림(무시해도 되지만 "처리 완료 키" 정리에 쓴다).
    Removed(String),
    KeepAlive,
    Cancel,
    AuthRevoked,
    /// 일부만 바뀐 항목·모르는 경로(무시).
    Ignored,
}

/// `put`/`patch`/기타 이벤트를 inbox 변화로 푼다.
pub fn interpret(ev: &SseEvent) -> Vec<InboxChange> {
    match ev.name.as_str() {
        "keep-alive" => vec![InboxChange::KeepAlive],
        "cancel" => vec![InboxChange::Cancel],
        "auth_revoked" => vec![InboxChange::AuthRevoked],
        "put" | "patch" => {
            let v: Value = match serde_json::from_str(&ev.data) {
                Ok(v) => v,
                Err(_) => return vec![InboxChange::Ignored],
            };
            let path = v.get("path").and_then(|p| p.as_str()).unwrap_or("");
            let data = v.get("data").cloned().unwrap_or(Value::Null);
            let segs: Vec<&str> = path.split('/').filter(|s| !s.is_empty()).collect();
            match (segs.as_slice(), data) {
                ([], Value::Object(m)) => m
                    .into_iter()
                    .map(|(k, v)| {
                        if v.is_null() {
                            InboxChange::Removed(k)
                        } else {
                            InboxChange::Entry(k, v)
                        }
                    })
                    .collect(),
                ([], _) => vec![InboxChange::Ignored],
                ([k], Value::Null) => vec![InboxChange::Removed((*k).to_string())],
                ([k], d @ Value::Object(_)) => vec![InboxChange::Entry((*k).to_string(), d)],
                _ => vec![InboxChange::Ignored],
            }
        }
        _ => vec![InboxChange::Ignored],
    }
}

/// 스레드 -> 엔진 메시지.
#[derive(Debug)]
pub enum SseMsg {
    Connected,
    Change(InboxChange),
    /// 연결이 끝났다(이유는 분류만).
    Ended(EndReason),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EndReason {
    Io,
    Idle,
    AuthRevoked,
    Cancelled,
    HttpError(u16),
    NoToken,
    Stopped,
}

/// 끊기고 다시 이어 붙는 SSE 구독 스레드. 이 핸들을 드롭하거나 `stop`하면 멈춘다.
pub struct Listener {
    stop: Arc<AtomicBool>,
    join: Option<std::thread::JoinHandle<()>>,
}

impl Listener {
    /// `path`(예: `v1/devices/{id}/inbox`)를 구독한다. 재연결 백오프는 이 스레드가 맡는다.
    pub fn spawn(db: Db, path: String, tx: Sender<SseMsg>) -> Listener {
        let stop = Arc::new(AtomicBool::new(false));
        let st = stop.clone();
        let join = std::thread::Builder::new()
            .name("lb-relay-sse".into())
            .spawn(move || run(db, path, tx, st))
            .ok();
        Listener { stop, join }
    }

    pub fn stop(&mut self) {
        self.stop.store(true, Ordering::SeqCst);
        // 읽기 중인 스레드는 다음 줄·타임아웃에서 끝난다(기다리지 않는다).
        self.join.take();
    }

    pub fn is_stopped(&self) -> bool {
        self.stop.load(Ordering::SeqCst)
    }
}

impl Drop for Listener {
    fn drop(&mut self) {
        self.stop();
    }
}

fn sleep_stoppable(stop: &AtomicBool, ms: u64) {
    let end = Instant::now() + Duration::from_millis(ms);
    while Instant::now() < end && !stop.load(Ordering::SeqCst) {
        std::thread::sleep(Duration::from_millis(20));
    }
}

fn run(db: Db, path: String, tx: Sender<SseMsg>, stop: Arc<AtomicBool>) {
    let mut attempt: u32 = 0;
    while !stop.load(Ordering::SeqCst) {
        let started = Instant::now();
        let reason = connect_once(&db, &path, &tx, &stop);
        if stop.load(Ordering::SeqCst) {
            return;
        }
        if tx.send(SseMsg::Ended(reason)).is_err() {
            return;
        }
        if started.elapsed() >= Duration::from_millis(consts::BACKOFF_STABLE_MS) {
            attempt = 0;
        }
        let jitter = {
            let mut b = [0u8; 1];
            let _ = getrandom::getrandom(&mut b);
            b[0]
        };
        let ms = crate::link::backoff_ms(
            attempt,
            consts::BACKOFF_BASE_MS,
            consts::BACKOFF_MAX_MS,
            jitter,
        );
        attempt = attempt.saturating_add(1);
        // 토큰 갱신이 필요한 이유로 끝났다면 갱신이 끝날 때까지 기다리는 것이 이득이다(엔진이 곧 갱신).
        sleep_stoppable(&stop, ms);
    }
}

fn connect_once(db: &Db, path: &str, tx: &Sender<SseMsg>, stop: &AtomicBool) -> EndReason {
    let Some(url) = db.stream_url(path) else {
        return EndReason::NoToken;
    };
    let (status, body) = match db
        .http()
        .open_stream(&url, &[("Accept", "text/event-stream")])
    {
        Ok(x) => x,
        Err(_) => return EndReason::Io,
    };
    if status == 401 {
        db.tokens.mark_stale();
        return EndReason::AuthRevoked;
    }
    if status != 200 {
        return EndReason::HttpError(status);
    }
    let _ = tx.send(SseMsg::Connected);
    read_events(body, tx, stop, db)
}

/// 본문을 줄 단위로 읽어 이벤트를 보낸다.
fn read_events(
    body: Box<dyn Read + Send>,
    tx: &Sender<SseMsg>,
    stop: &AtomicBool,
    db: &Db,
) -> EndReason {
    let mut r = BufReader::new(body);
    let mut p = SseParser::default();
    let mut line = String::new();
    loop {
        if stop.load(Ordering::SeqCst) {
            return EndReason::Stopped;
        }
        line.clear();
        match r.read_line(&mut line) {
            Ok(0) => return EndReason::Io,
            Ok(_) => {}
            Err(e) => {
                return if matches!(
                    e.kind(),
                    std::io::ErrorKind::TimedOut | std::io::ErrorKind::WouldBlock
                ) {
                    EndReason::Idle
                } else {
                    EndReason::Io
                }
            }
        }
        if let Some(ev) = p.feed_line(&line) {
            for ch in interpret(&ev) {
                match ch {
                    InboxChange::AuthRevoked => {
                        db.tokens.mark_stale();
                        return EndReason::AuthRevoked;
                    }
                    InboxChange::Cancel => {
                        db.tokens.mark_stale();
                        return EndReason::Cancelled;
                    }
                    other => {
                        if tx.send(SseMsg::Change(other)).is_err() {
                            return EndReason::Stopped;
                        }
                    }
                }
            }
        }
    }
}
