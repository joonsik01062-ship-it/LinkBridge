//! SSE 파서와 inbox 구독 스레드(규격 6.9.5).

use super::consts;
use super::db::Db;
use serde_json::Value;
use std::io::Read;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{RecvTimeoutError, Sender};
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
    /// inbox 노드 자체가 객체가 아니다(삭제 대상).
    BadRoot,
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
                ([], Value::Null) => vec![InboxChange::Ignored],
                // inbox 자체가 객체가 아닌 값이면 통째로 지워야 한다.
                ([], _) => vec![InboxChange::BadRoot],
                ([k], Value::Null) => vec![InboxChange::Removed((*k).to_string())],
                ([k], d @ Value::Object(_)) => vec![InboxChange::Entry((*k).to_string(), d)],
                // 객체가 아닌 값(문자열·숫자 등)은 엔진이 모양 검사에서 지운다(규격 6.9.7-1).
                ([k], d) => vec![InboxChange::Entry((*k).to_string(), d)],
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
    /// `put`/`patch` 데이터 이벤트를 받았다(연속 `cancel` 횟수를 0으로 되돌리는 근거).
    Data,
    Change(InboxChange),
    /// 연결이 끝났다(이유는 분류만).
    Ended(EndReason),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EndReason {
    Io,
    Idle,
    AuthRevoked,
    /// 서버가 구독을 거절(`cancel` 이벤트).
    Cancelled,
    /// 연결 응답이 401 `Permission denied`(규칙 거부).
    Denied,
    HttpError(u16),
    NoToken,
    Stopped,
    /// 한 줄이 상한을 넘었다: 엔진이 `shallow` 절차로 inbox를 비운 뒤 다시 연결한다(규격 6.9.5).
    TooBig,
}

/// 구독 설정(시험은 작은 값을 쓴다).
#[derive(Clone, Copy)]
pub struct ListenOpts {
    pub line_max: usize,
    pub idle_max: Duration,
}

impl Default for ListenOpts {
    fn default() -> Self {
        ListenOpts {
            line_max: consts::SSE_LINE_MAX,
            idle_max: consts::SSE_IDLE_MAX,
        }
    }
}

/// 끊기고 다시 이어 붙는 SSE 구독 스레드. 이 핸들을 드롭하거나 `stop`하면 멈춘다.
pub struct Listener {
    stop: Arc<AtomicBool>,
    join: Option<std::thread::JoinHandle<()>>,
}

impl Listener {
    /// `path`(예: `v1/devices/{id}/inbox`)를 구독한다. 재연결 백오프는 이 스레드가 맡는다.
    pub fn spawn(db: Db, path: String, tx: Sender<SseMsg>) -> Listener {
        Self::spawn_with(db, path, tx, ListenOpts::default())
    }

    pub fn spawn_with(db: Db, path: String, tx: Sender<SseMsg>, o: ListenOpts) -> Listener {
        let stop = Arc::new(AtomicBool::new(false));
        let st = stop.clone();
        let join = std::thread::Builder::new()
            .name("lb-relay-sse".into())
            .spawn(move || run(db, path, tx, st, o))
            .ok();
        Listener { stop, join }
    }

    /// 멈추고 스레드를 정리한다. 이 스레드는 읽기를 별도 스레드에 맡기므로 짧게(0.2초 안팎) 끝난다.
    /// 읽기 스레드는 소켓이 닫히거나 다음 읽기가 끝날 때 스스로 사라진다.
    pub fn stop(&mut self) {
        self.stop.store(true, Ordering::SeqCst);
        if let Some(j) = self.join.take() {
            let end = Instant::now() + Duration::from_secs(1);
            while !j.is_finished() && Instant::now() < end {
                std::thread::sleep(Duration::from_millis(10));
            }
            if j.is_finished() {
                let _ = j.join();
            }
        }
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

fn run(db: Db, path: String, tx: Sender<SseMsg>, stop: Arc<AtomicBool>, o: ListenOpts) {
    let mut attempt: u32 = 0;
    while !stop.load(Ordering::SeqCst) {
        let started = Instant::now();
        let reason = connect_once(&db, &path, &tx, &stop, o);
        if stop.load(Ordering::SeqCst) {
            return;
        }
        if tx.send(SseMsg::Ended(reason)).is_err() {
            return;
        }
        if reason == EndReason::TooBig {
            return; // 엔진이 inbox를 비우고 새로 시작한다.
        }
        // 연결에 성공했어도 30초 안에 끝나면 백오프를 유지한다(규격 6.9.5).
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
        sleep_stoppable(&stop, ms);
    }
}

fn connect_once(
    db: &Db,
    path: &str,
    tx: &Sender<SseMsg>,
    stop: &AtomicBool,
    o: ListenOpts,
) -> EndReason {
    let Some(url) = db.stream_url(path) else {
        return EndReason::NoToken;
    };
    let (status, mut body) = match db
        .http()
        .open_stream(&url, &[("Accept", "text/event-stream")])
    {
        Ok(x) => x,
        Err(_) => return EndReason::Io,
    };
    if status == 401 {
        // 본문으로 구분: 규칙 거부는 토큰 갱신으로 풀리지 않는다.
        let mut buf = Vec::new();
        let _ = body.by_ref().take(4096).read_to_end(&mut buf);
        if super::db::is_permission_denied(&String::from_utf8_lossy(&buf)) {
            return EndReason::Denied;
        }
        db.tokens.mark_stale();
        return EndReason::AuthRevoked;
    }
    if status != 200 {
        return EndReason::HttpError(status);
    }
    let _ = tx.send(SseMsg::Connected);
    read_events(body, tx, stop, db, o)
}

enum Chunk {
    Data(Vec<u8>),
    Eof,
    Err(bool),
}

/// 본문을 바이트 단위로 읽어 줄로 자르고 이벤트를 보낸다. 실제 읽기는 별도 스레드가 하고(멈춤 요청에
/// 바로 응답하려고) 이 함수는 짧은 간격으로 멈춤·무응답 시간을 본다.
fn read_events(
    body: Box<dyn Read + Send>,
    tx: &Sender<SseMsg>,
    stop: &AtomicBool,
    db: &Db,
    o: ListenOpts,
) -> EndReason {
    let (ctx, crx) = std::sync::mpsc::sync_channel::<Chunk>(16);
    let _ = std::thread::Builder::new()
        .name("lb-relay-sse-read".into())
        .spawn(move || {
            let mut body = body;
            let mut buf = vec![0u8; 8192];
            loop {
                match body.read(&mut buf) {
                    Ok(0) => {
                        let _ = ctx.send(Chunk::Eof);
                        return;
                    }
                    Ok(n) => {
                        if ctx.send(Chunk::Data(buf[..n].to_vec())).is_err() {
                            return;
                        }
                    }
                    Err(e) => {
                        let idle = matches!(
                            e.kind(),
                            std::io::ErrorKind::TimedOut | std::io::ErrorKind::WouldBlock
                        );
                        let _ = ctx.send(Chunk::Err(idle));
                        return;
                    }
                }
            }
        });
    let mut p = SseParser::default();
    let mut cur: Vec<u8> = Vec::new();
    let mut last_rx = Instant::now();
    loop {
        if stop.load(Ordering::SeqCst) {
            return EndReason::Stopped;
        }
        let chunk = match crx.recv_timeout(Duration::from_millis(100)) {
            Ok(c) => c,
            Err(RecvTimeoutError::Timeout) => {
                if last_rx.elapsed() >= o.idle_max {
                    return EndReason::Idle;
                }
                continue;
            }
            Err(RecvTimeoutError::Disconnected) => return EndReason::Io,
        };
        let data = match chunk {
            Chunk::Eof => return EndReason::Io,
            Chunk::Err(idle) => return if idle { EndReason::Idle } else { EndReason::Io },
            Chunk::Data(d) => d,
        };
        last_rx = Instant::now();
        for b in data {
            if b != b'\n' {
                cur.push(b);
                if cur.len() > o.line_max {
                    return EndReason::TooBig;
                }
                continue;
            }
            let line = String::from_utf8_lossy(&cur).into_owned();
            cur.clear();
            if let Some(ev) = p.feed_line(&line) {
                if matches!(ev.name.as_str(), "put" | "patch") && tx.send(SseMsg::Data).is_err() {
                    return EndReason::Stopped;
                }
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
}
