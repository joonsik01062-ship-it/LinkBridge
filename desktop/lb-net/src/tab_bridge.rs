//! 브라우저 확장 ↔ 앱 로컬 통신(127.0.0.1 전용).
//!
//! 1. 탭 주소 알리미: 확장이 "지금 앞 탭의 주소"를 `POST /tab`으로 알려 주면 앱이 가장 최근 값을 들고 있다가,
//!    가장자리 밀기가 일어났을 때 [`TabBridge::current`]로 읽어 폰으로 보낸다. 방문 기록은 모으지 않는다(마지막 한 개만, 메모리에만).
//! 2. 웹 조작(폰 -> 노트북): 앱이 [`TabBridge::request`]로 명령을 큐에 넣으면 확장이 `GET /cmd?wait=25`(긴 폴링)로 가져가
//!    브라우저 안에서 실행하고 `POST /result`로 결과를 돌려준다. 요청마다 결과를 기다리고(시간 제한), 확장이 마지막으로 폴링한 시각으로 "확장 연결됨"을 판단한다.
//!
//! 보안(웹 페이지가 이 포트로 거짓 주소를 밀어 넣거나 값을 읽는 것을 막는다):
//! * 127.0.0.1에만 묶는다.
//! * `Origin`이 `chrome-extension://`·`moz-extension://`로 시작해야 한다(웹 페이지는 이 출처를 만들 수 없다). `Host`는 `127.0.0.1:<포트>`여야 한다(DNS 재바인딩 방지).
//! * `/cmd`·`/result`는 추가로 설치 토큰(`X-LB-Token` 헤더)이 맞아야 한다(앱이 만든 임의 값, 확장 옵션에 붙여 넣는다). 토큰이 없으면 모든 요청을 거절한다.
//! * 본문 ≤ 8 KiB(`/result`만 ≤ 256 KiB), 연결당 한 요청, 읽기 시간 제한 2초, 동시에 처리하는 연결 ≤ 16. 주소는 `lb_core::page_handoff::validate_url`을 통과해야 저장한다.
//! * `/tab` 값은 읽기 API가 없다(`GET`은 404): 앱 안에서만 [`TabBridge::current`]로 읽는다.
//!
//! 한계: 같은 PC의 다른 프로그램은 `Origin` 헤더를 흉내 낼 수 있다(로컬 신뢰 경계는 같은 사용자 계정까지). 토큰은 설정 파일에 저장되므로 같은 계정의 프로그램은 읽을 수 있다.
use lb_core::page_handoff::validate_url;
use serde_json::Value;
use std::collections::{HashMap, VecDeque};
use std::io::{Read, Write};
use std::net::{Ipv4Addr, SocketAddr, SocketAddrV4, TcpListener, TcpStream};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Condvar, Mutex, MutexGuard};
use std::time::{Duration, Instant};

/// 확장이 시도하는 포트(앞에서부터 쓸 수 있는 첫 포트).
pub const PORTS: [u16; 3] = [47615, 47616, 47617];
const BODY_MAX: usize = 8 * 1024;
/// 확장이 돌려주는 결과(작은 사진 포함)의 본문 상한.
const RESULT_MAX: usize = 256 * 1024;
/// 알려 준 뒤 이 시간이 지나면 낡은 값으로 본다(확장이 30초마다·탭이 바뀔 때마다 다시 알린다).
pub const FRESH: Duration = Duration::from_secs(90);
/// 확장이 이 시간 안에 `/cmd`를 불렀으면 "연결됨"(긴 폴링은 25초 + 곧바로 다시 부른다).
pub const CONNECTED_WITHIN: Duration = Duration::from_secs(45);
/// 잘못된 암호·출처로 들어온 요청을 "최근"으로 보는 시간(진단용).
pub const DIAG_RECENT: Duration = Duration::from_secs(300);
/// 동시에 알아 두는 확장 인스턴스(브라우저 프로필)의 최대 개수.
const MAX_INSTANCES: usize = 8;
/// 한 번에 기다릴 수 있는 폴링 시간 상한(초).
const WAIT_MAX_SECS: u64 = 20;
/// 큐에 있거나 결과를 기다리는 요청의 최대 개수.
pub const MAX_PENDING: usize = 8;
/// 동시에 처리하는 연결(긴 폴링 포함)의 최대 개수.
const MAX_CONNS: usize = 16;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TabInfo {
    pub url: String,
    pub title: Option<String>,
    /// 확장이 알려 준 탭 번호(옛 확장은 없음). 넘기기 뒤 원래 탭을 닫을 때 쓴다.
    pub tab_id: Option<u32>,
    /// 그 탭이 있는 창의 탭 개수(옛 확장은 없음).
    pub win_tabs: Option<u32>,
    /// 알려 준 확장 인스턴스(브라우저 프로필) 번호표: `/cmd`의 `i=`와 같은 값(옛 확장은 없음).
    pub iid: Option<String>,
}

/// [`TabBridge::request`]가 실패한 이유.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum BridgeError {
    /// 확장이 연결돼 있지 않다.
    NoExtension,
    /// 처리 중인 요청이 너무 많다.
    Busy,
    /// 시간 안에 결과가 오지 않았다.
    Timeout,
}

/// 확장이 "나는 누구"라고 밝힌 정보(브라우저 종류 + 프로필마다 다른 임의 번호).
#[derive(Clone, Debug)]
struct Instance {
    iid: String,
    browser: String,
    slot: u32,
    last_poll: Instant,
}

/// 앱 밖에서 보는 확장 인스턴스 한 개.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ExtInstance {
    /// 탭 번호에 붙는 이름 공간(1부터). 같은 앱을 켜 둔 동안 바뀌지 않는다.
    pub slot: u32,
    /// `edge`·`chrome`·`brave`·`opera`·`vivaldi` 등(확장이 알려 준 값).
    pub browser: String,
    /// 최근 [`CONNECTED_WITHIN`] 안에 명령을 가지러 왔는가.
    pub connected: bool,
}

/// 확장 연결이 안 될 때 이유(폰에 정확한 안내를 하려고 앱이 가려낸다).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ExtDiag {
    /// 연결돼 있다.
    Connected,
    /// 앱을 켠 뒤 확장이 한 번도 오지 않았다(설치 안 함 · 암호 안 넣음 · 브라우저 꺼짐).
    NeverSeen,
    /// 연결된 적이 있으나 지금은 조용하다(브라우저 종료 · 잠듦).
    Lost,
    /// 확장이 암호 없이 왔다.
    NoToken,
    /// 확장이 틀린 암호로 왔다.
    BadToken,
}

#[derive(Default)]
struct Inner {
    last: Option<(Instant, TabInfo)>,
    token: Option<String>,
    queue: VecDeque<(u64, Option<u32>, Value)>,
    instances: Vec<Instance>,
    next_slot: u32,
    bad_token_at: Option<Instant>,
    no_token_at: Option<Instant>,
    /// 요청 id -> 결과(아직 없으면 `None`).
    pending: HashMap<u64, Option<Value>>,
    next_id: u64,
    last_poll: Option<Instant>,
}

struct Shared {
    inner: Mutex<Inner>,
    cv: Condvar,
    conns: AtomicUsize,
}

#[derive(Clone)]
pub struct TabBridge {
    shared: Arc<Shared>,
    pub port: u16,
}

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

/// 시간이 입력에 의존하지 않게 비교한다(토큰 길이가 다르면 바로 거짓).
fn ct_eq(a: &str, b: &str) -> bool {
    if a.len() != b.len() {
        return false;
    }
    a.bytes().zip(b.bytes()).fold(0u8, |d, (x, y)| d | (x ^ y)) == 0
}

/// 설치 토큰으로 쓸 임의 문자열(영문 소문자·숫자 32자)을 만든다.
pub fn new_token() -> Option<String> {
    let mut b = [0u8; 32];
    getrandom::getrandom(&mut b).ok()?;
    const A: &[u8] = b"abcdefghjkmnpqrstuvwxyz23456789";
    Some(
        b.iter()
            .map(|x| A[usize::from(*x) % A.len()] as char)
            .collect(),
    )
}

/// 접속 수를 세는 보호 장치(범위를 벗어나면 줄인다).
struct ConnGuard(Arc<Shared>);
impl Drop for ConnGuard {
    fn drop(&mut self) {
        self.0.conns.fetch_sub(1, Ordering::SeqCst);
    }
}

impl TabBridge {
    /// 쓸 수 있는 첫 포트에 묶고 받는 스레드를 시작한다. 모두 못 열면 `None`.
    pub fn start() -> Option<TabBridge> {
        for p in PORTS {
            if let Ok(l) = TcpListener::bind(SocketAddrV4::new(Ipv4Addr::LOCALHOST, p)) {
                return Some(Self::serve(l));
            }
        }
        None
    }

    /// 시험용: 임의 포트.
    pub fn start_ephemeral() -> std::io::Result<TabBridge> {
        Ok(Self::serve(TcpListener::bind(SocketAddrV4::new(
            Ipv4Addr::LOCALHOST,
            0,
        ))?))
    }

    fn serve(l: TcpListener) -> TabBridge {
        let port = l.local_addr().map(|a| a.port()).unwrap_or(0);
        let me = TabBridge {
            shared: Arc::new(Shared {
                inner: Mutex::new(Inner::default()),
                cv: Condvar::new(),
                conns: AtomicUsize::new(0),
            }),
            port,
        };
        let worker = me.clone();
        std::thread::spawn(move || {
            for s in l.incoming().flatten() {
                // 동시 연결 상한: 넘으면 바로 닫는다(확장은 다음에 다시 시도한다).
                if worker.shared.conns.fetch_add(1, Ordering::SeqCst) >= MAX_CONNS {
                    worker.shared.conns.fetch_sub(1, Ordering::SeqCst);
                    continue;
                }
                let guard = ConnGuard(worker.shared.clone());
                let w = worker.clone();
                std::thread::spawn(move || {
                    let _g = guard;
                    w.handle(s)
                });
            }
        });
        me
    }

    /// 가장 최근에 확장이 알려 준 앞 탭(90초 안). 없거나 낡았으면 `None`.
    pub fn current(&self) -> Option<TabInfo> {
        let g = lock(&self.shared.inner);
        g.last
            .as_ref()
            .filter(|(t, _)| t.elapsed() <= FRESH)
            .map(|(_, i)| i.clone())
    }

    /// 확장 인스턴스 번호표(`iid`)에 해당하는 명령 대상 번호(`slot`). 처음 보는 번호표면 `None`.
    pub fn slot_of(&self, iid: &str) -> Option<u32> {
        lock(&self.shared.inner)
            .instances
            .iter()
            .find(|i| i.iid == iid)
            .map(|i| i.slot)
    }

    /// 확장이 `/cmd`·`/result`를 쓸 때 보여야 하는 설치 토큰. 비어 있으면 웹 조작이 꺼진다(모든 요청 거절).
    pub fn set_token(&self, token: &str) {
        lock(&self.shared.inner).token = (!token.is_empty()).then(|| token.to_string());
    }

    /// 확장이 최근 `CONNECTED_WITHIN` 안에 명령을 가지러 왔는가.
    pub fn extension_connected(&self) -> bool {
        lock(&self.shared.inner)
            .last_poll
            .is_some_and(|t| t.elapsed() <= CONNECTED_WITHIN)
    }

    /// 지금까지 본 확장 인스턴스(브라우저 프로필)들. 연결이 끊긴 것도 `connected: false`로 남는다.
    pub fn instances(&self) -> Vec<ExtInstance> {
        lock(&self.shared.inner)
            .instances
            .iter()
            .map(|i| ExtInstance {
                slot: i.slot,
                browser: i.browser.clone(),
                connected: i.last_poll.elapsed() <= CONNECTED_WITHIN,
            })
            .collect()
    }

    /// 확장이 왜 연결돼 있지 않은지(연결돼 있으면 `Connected`).
    pub fn diagnose(&self) -> ExtDiag {
        let g = lock(&self.shared.inner);
        diagnose_at(
            g.instances
                .iter()
                .any(|i| i.last_poll.elapsed() <= CONNECTED_WITHIN),
            !g.instances.is_empty() || g.last_poll.is_some(),
            g.bad_token_at.map(|t| t.elapsed()),
            g.no_token_at.map(|t| t.elapsed()),
        )
    }

    /// 확장에게 명령을 시키고 결과(확장이 `/result`로 보낸 JSON 전체)를 `timeout`까지 기다린다.
    /// `cmd`에는 `id`가 덧붙는다. 확장이 없으면 바로 `NoExtension`.
    pub fn request(&self, cmd: Value, timeout: Duration) -> Result<Value, BridgeError> {
        self.request_to(None, cmd, timeout)
    }

    /// [`TabBridge::request`]인데 특정 확장 인스턴스(`slot`)에게만 보낸다. `None`이면 아무 인스턴스나 가져간다.
    pub fn request_to(
        &self,
        slot: Option<u32>,
        mut cmd: Value,
        timeout: Duration,
    ) -> Result<Value, BridgeError> {
        let deadline = Instant::now() + timeout;
        let mut g = lock(&self.shared.inner);
        let alive = match slot {
            None => g.last_poll.is_some_and(|t| t.elapsed() <= CONNECTED_WITHIN),
            Some(sl) => g
                .instances
                .iter()
                .any(|i| i.slot == sl && i.last_poll.elapsed() <= CONNECTED_WITHIN),
        };
        if !alive {
            return Err(BridgeError::NoExtension);
        }
        if g.pending.len() >= MAX_PENDING {
            return Err(BridgeError::Busy);
        }
        g.next_id += 1;
        let id = g.next_id;
        if let Some(o) = cmd.as_object_mut() {
            o.insert("id".into(), Value::from(id));
        }
        g.queue.push_back((id, slot, cmd));
        g.pending.insert(id, None);
        self.shared.cv.notify_all();
        loop {
            if let Some(Some(_)) = g.pending.get(&id) {
                return Ok(g.pending.remove(&id).flatten().unwrap_or(Value::Null));
            }
            let now = Instant::now();
            if now >= deadline {
                g.pending.remove(&id);
                g.queue.retain(|(i, _, _)| *i != id);
                return Err(BridgeError::Timeout);
            }
            g = self
                .shared
                .cv
                .wait_timeout(g, deadline - now)
                .unwrap_or_else(|e| e.into_inner())
                .0;
        }
    }

    fn handle(&self, mut s: TcpStream) {
        let _ = s.set_read_timeout(Some(Duration::from_secs(2)));
        let (status, body) = match read_request(&mut s) {
            Some(req) => self.route(&req, s.local_addr().ok()),
            None => (400, String::new()),
        };
        let cors = if status == 204 || status == 200 {
            "Access-Control-Allow-Origin: *\r\nAccess-Control-Allow-Headers: content-type, x-lb-token\r\nAccess-Control-Allow-Methods: GET, POST, OPTIONS\r\n"
        } else {
            ""
        };
        let ct = if body.is_empty() {
            ""
        } else {
            "Content-Type: application/json\r\n"
        };
        let _ = write!(
            s,
            "HTTP/1.1 {status} X\r\n{cors}{ct}Content-Length: {}\r\nConnection: close\r\n\r\n{body}",
            body.len()
        );
    }

    /// 암호가 맞는가. 틀리면(진단용으로) 언제 틀렸는지 기록한다.
    fn token_ok(&self, given: &str) -> bool {
        let mut g = lock(&self.shared.inner);
        let ok = g.token.as_deref().is_some_and(|t| ct_eq(t, given));
        if !ok && g.token.is_some() {
            if given.is_empty() {
                g.no_token_at = Some(Instant::now());
            } else {
                g.bad_token_at = Some(Instant::now());
            }
        }
        ok
    }

    fn route(&self, r: &Request, local: Option<SocketAddr>) -> (u16, String) {
        let port = local.map(|a| a.port()).unwrap_or(self.port);
        if r.host != format!("127.0.0.1:{port}") {
            return (403, String::new());
        }
        let ext =
            r.origin.starts_with("chrome-extension://") || r.origin.starts_with("moz-extension://");
        if !ext {
            return (403, String::new());
        }
        let (path, query) = r.path.split_once('?').unwrap_or((r.path.as_str(), ""));
        match (r.method.as_str(), path) {
            ("OPTIONS", "/tab" | "/cmd" | "/result") => (204, String::new()),
            ("POST", "/tab") => match parse_tab(&r.body) {
                Some(info) => {
                    lock(&self.shared.inner).last = Some((Instant::now(), info));
                    (204, String::new())
                }
                None => (400, String::new()),
            },
            ("GET", "/cmd") => {
                if !self.token_ok(&r.token) {
                    return (401, String::new());
                }
                let wait = query
                    .split('&')
                    .find_map(|kv| kv.strip_prefix("wait="))
                    .and_then(|v| v.parse::<u64>().ok())
                    .unwrap_or(0)
                    .min(WAIT_MAX_SECS);
                let who = Who::from_query(query);
                self.poll(Duration::from_secs(wait), &who)
            }
            ("POST", "/result") => {
                if !self.token_ok(&r.token) {
                    return (401, String::new());
                }
                let Ok(v) = serde_json::from_slice::<Value>(&r.body) else {
                    return (400, String::new());
                };
                let Some(id) = v.get("id").and_then(Value::as_u64) else {
                    return (400, String::new());
                };
                if !v.get("status").is_some_and(Value::is_string) {
                    return (400, String::new());
                }
                let mut g = lock(&self.shared.inner);
                g.last_poll = Some(Instant::now());
                // 이미 시간이 지나 사라진 요청의 늦은 결과는 조용히 버린다.
                if let Some(slot) = g.pending.get_mut(&id) {
                    *slot = Some(v);
                    self.shared.cv.notify_all();
                }
                (204, String::new())
            }
            _ => (404, String::new()),
        }
    }

    /// 확장이 가져갈 명령을 `wait`까지 기다린다. 없으면 204.
    fn poll(&self, wait: Duration, who: &Who) -> (u16, String) {
        let deadline = Instant::now() + wait;
        let mut g = lock(&self.shared.inner);
        let slot = g.touch(who);
        loop {
            if let Some(pos) = g
                .queue
                .iter()
                .position(|(_, t, _)| t.is_none() || *t == Some(slot))
            {
                let (_, _, cmd) = g.queue.remove(pos).unwrap_or((0, None, Value::Null));
                g.touch(who);
                return (200, cmd.to_string());
            }
            let now = Instant::now();
            if now >= deadline {
                g.touch(who);
                return (204, String::new());
            }
            g = self
                .shared
                .cv
                .wait_timeout(g, deadline - now)
                .unwrap_or_else(|e| e.into_inner())
                .0;
        }
    }
}

/// `/cmd`를 부른 확장이 밝힌 신원(`b=브라우저&i=인스턴스`). 없으면 옛 확장으로 본다.
struct Who {
    iid: String,
    browser: String,
}

impl Who {
    fn from_query(q: &str) -> Who {
        let get = |k: &str| {
            q.split('&')
                .find_map(|kv| kv.strip_prefix(k).and_then(|v| v.strip_prefix('=')))
                .unwrap_or("")
        };
        let ok = |s: &str, max: usize| {
            !s.is_empty()
                && s.len() <= max
                && s.bytes()
                    .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == b'-')
        };
        let b = get("b");
        let i = get("i");
        Who {
            iid: if ok(i, 40) { i } else { "legacy" }.to_string(),
            browser: if ok(b, 16) { b } else { "chrome" }.to_string(),
        }
    }
}

impl Inner {
    /// 이 확장 인스턴스가 방금 왔다고 적고 이름 공간 번호를 돌려준다(처음 보면 새로 준다; 한도를 넘으면 가장 오래 조용한 것을 밀어낸다).
    fn touch(&mut self, who: &Who) -> u32 {
        let now = Instant::now();
        self.last_poll = Some(now);
        if let Some(i) = self.instances.iter_mut().find(|i| i.iid == who.iid) {
            i.last_poll = now;
            i.browser.clone_from(&who.browser);
            return i.slot;
        }
        if self.instances.len() >= MAX_INSTANCES {
            if let Some(old) = self
                .instances
                .iter()
                .enumerate()
                .min_by_key(|(_, i)| i.last_poll)
                .map(|(k, _)| k)
            {
                self.instances.remove(old);
            }
        }
        self.next_slot += 1;
        let slot = self.next_slot;
        self.instances.push(Instance {
            iid: who.iid.clone(),
            browser: who.browser.clone(),
            slot,
            last_poll: now,
        });
        slot
    }
}

/// 진단 규칙(순수 함수, 시험 대상). 최근에 틀린 암호가 왔으면 그것이 가장 알려 줄 만한 이유다.
pub fn diagnose_at(
    any_connected: bool,
    ever_seen: bool,
    bad_token_ago: Option<Duration>,
    no_token_ago: Option<Duration>,
) -> ExtDiag {
    if any_connected {
        return ExtDiag::Connected;
    }
    if bad_token_ago.is_some_and(|d| d <= DIAG_RECENT) {
        return ExtDiag::BadToken;
    }
    if no_token_ago.is_some_and(|d| d <= DIAG_RECENT) {
        return ExtDiag::NoToken;
    }
    if ever_seen {
        ExtDiag::Lost
    } else {
        ExtDiag::NeverSeen
    }
}

fn parse_tab(body: &[u8]) -> Option<TabInfo> {
    let v: Value = serde_json::from_slice(body).ok()?;
    let url = v.get("url")?.as_str()?.to_string();
    validate_url(&url).ok()?;
    let title = v
        .get("title")
        .and_then(Value::as_str)
        .map(|t| {
            t.chars()
                .filter(|c| !c.is_control())
                .take(300)
                .collect::<String>()
        })
        .filter(|t| !t.is_empty());
    let num = |k: &str| {
        v.get(k)
            .and_then(Value::as_u64)
            .and_then(|n| u32::try_from(n).ok())
            .filter(|n| *n <= 2_147_483_647)
    };
    let iid = v
        .get("iid")
        .and_then(Value::as_str)
        .filter(|s| {
            !s.is_empty()
                && s.len() <= 40
                && s.bytes()
                    .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == b'-')
        })
        .map(str::to_string);
    Some(TabInfo {
        url,
        title,
        tab_id: num("tab_id"),
        win_tabs: num("win_tabs"),
        iid,
    })
}

struct Request {
    method: String,
    path: String,
    host: String,
    origin: String,
    token: String,
    body: Vec<u8>,
}

fn read_request(s: &mut TcpStream) -> Option<Request> {
    let mut buf = Vec::new();
    let mut tmp = [0u8; 2048];
    let head_end = loop {
        if let Some(p) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
            break p;
        }
        if buf.len() > 16 * 1024 {
            return None;
        }
        let n = s.read(&mut tmp).ok()?;
        if n == 0 {
            return None;
        }
        buf.extend_from_slice(&tmp[..n]);
    };
    let head = std::str::from_utf8(&buf[..head_end]).ok()?.to_string();
    let mut lines = head.split("\r\n");
    let mut first = lines.next()?.split(' ');
    let method = first.next()?.to_string();
    let path = first.next()?.to_string();
    let (mut host, mut origin, mut token, mut len) =
        (String::new(), String::new(), String::new(), 0usize);
    for l in lines {
        let (k, v) = l.split_once(':')?;
        let v = v.trim();
        match k.to_ascii_lowercase().as_str() {
            "host" => host = v.to_string(),
            "origin" => origin = v.to_string(),
            "x-lb-token" => token = v.to_string(),
            "content-length" => len = v.parse().ok()?,
            _ => {}
        }
    }
    let max = if path.split('?').next() == Some("/result") {
        RESULT_MAX
    } else {
        BODY_MAX
    };
    if len > max {
        return None;
    }
    let mut body = buf[head_end + 4..].to_vec();
    while body.len() < len {
        let n = s.read(&mut tmp).ok()?;
        if n == 0 {
            return None;
        }
        body.extend_from_slice(&tmp[..n]);
        if body.len() > max {
            return None;
        }
    }
    body.truncate(len);
    Some(Request {
        method,
        path,
        host,
        origin,
        token,
        body,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn req(
        b: &TabBridge,
        method: &str,
        path: &str,
        host: Option<&str>,
        origin: Option<&str>,
        body: &str,
    ) -> String {
        let mut s = TcpStream::connect(("127.0.0.1", b.port)).unwrap();
        s.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
        let host = host
            .map(String::from)
            .unwrap_or_else(|| format!("127.0.0.1:{}", b.port));
        let o = origin
            .map(|o| format!("Origin: {o}\r\n"))
            .unwrap_or_default();
        write!(
            s,
            "{method} {path} HTTP/1.1\r\nHost: {host}\r\n{o}Content-Length: {}\r\n\r\n{body}",
            body.len()
        )
        .unwrap();
        let mut out = String::new();
        let _ = s.read_to_string(&mut out);
        out.lines().next().unwrap_or("").to_string()
    }
    const EXT: Option<&str> = Some("chrome-extension://abcdef");

    #[test]
    fn extension_post_is_stored_and_read_back() {
        let b = TabBridge::start_ephemeral().unwrap();
        assert!(b.current().is_none());
        assert!(req(
            &b,
            "POST",
            "/tab",
            None,
            EXT,
            r#"{"url":"https://example.com/a?b=1","title":"제목"}"#
        )
        .contains("204"));
        assert_eq!(
            b.current(),
            Some(TabInfo {
                url: "https://example.com/a?b=1".into(),
                title: Some("제목".into()),
                tab_id: None,
                win_tabs: None,
                iid: None,
            })
        );
        req(
            &b,
            "POST",
            "/tab",
            None,
            EXT,
            r#"{"url":"https://example.org/"}"#,
        );
        assert_eq!(b.current().unwrap().url, "https://example.org/");
    }
    #[test]
    fn tab_report_carries_optional_ids_and_slot_lookup() {
        let b = TabBridge::start_ephemeral().unwrap();
        b.set_token("tok");
        reqx(&b, "GET", "/cmd?wait=0&b=edge&i=abc12345", Some("tok"), "");
        let body = r#"{"url":"https://example.com/","tab_id":7,"win_tabs":3,"iid":"abc12345"}"#;
        assert!(req(&b, "POST", "/tab", None, EXT, body).contains("204"));
        let t = b.current().unwrap();
        assert_eq!((t.tab_id, t.win_tabs), (Some(7), Some(3)));
        assert_eq!(b.slot_of("abc12345"), b.instances().first().map(|i| i.slot));
        assert_eq!(b.slot_of("zzz"), None);
        // 이상한 값은 버리고(주소는 받는다) 옛 확장처럼 취급한다.
        let bad =
            r#"{"url":"https://example.com/","tab_id":-1,"win_tabs":99999999999,"iid":"BAD id!"}"#;
        assert!(req(&b, "POST", "/tab", None, EXT, bad).contains("204"));
        let t = b.current().unwrap();
        assert_eq!((t.tab_id, t.win_tabs, t.iid), (None, None, None));
    }

    #[test]
    fn web_pages_and_wrong_hosts_are_rejected() {
        let b = TabBridge::start_ephemeral().unwrap();
        let body = r#"{"url":"https://evil.example/"}"#;
        assert!(req(&b, "POST", "/tab", None, Some("https://evil.example"), body).contains("403"));
        assert!(req(&b, "POST", "/tab", None, None, body).contains("403"));
        assert!(req(&b, "POST", "/tab", Some("evil.example:80"), EXT, body).contains("403"));
        assert!(b.current().is_none());
    }
    #[test]
    fn bad_urls_methods_and_paths_are_refused() {
        let b = TabBridge::start_ephemeral().unwrap();
        for u in [
            r#"{"url":"javascript:alert(1)"}"#,
            r#"{"url":"file:///etc/passwd"}"#,
            r#"{"url":42}"#,
            "not json",
            r#"{"url":"https://a.com/ b"}"#,
        ] {
            assert!(req(&b, "POST", "/tab", None, EXT, u).contains("400"), "{u}");
        }
        assert!(
            req(&b, "GET", "/tab", None, EXT, "").contains("404"),
            "읽기 API 없음"
        );
        assert!(req(&b, "POST", "/x", None, EXT, "{}").contains("404"));
        assert!(req(&b, "OPTIONS", "/tab", None, EXT, "").contains("204"));
        assert!(b.current().is_none());
    }
    #[test]
    fn oversized_body_is_refused() {
        let b = TabBridge::start_ephemeral().unwrap();
        let big = format!(r#"{{"url":"https://example.com/{}"}}"#, "a".repeat(9000));
        // 서버가 본문을 다 읽기 전에 닫으면 일부 OS에서는 응답 대신 연결 재설정(RST)이 와 빈 응답이 된다. 어느 쪽이든 저장되면 안 된다.
        let r = req(&b, "POST", "/tab", None, EXT, &big);
        // 응답이 잘려 "HTTP/1.1 "만 올 수도 있다. 성공(2xx)으로 답하지만 않으면 된다.
        assert!(!r.contains(" 200") && !r.contains(" 204"), "{r}");
        assert!(b.current().is_none());
    }

    /// 헤더·본문까지 돌려주는 시험 도우미: (첫 줄, 본문).
    fn reqx(
        b: &TabBridge,
        method: &str,
        path: &str,
        token: Option<&str>,
        body: &str,
    ) -> (String, String) {
        let mut s = TcpStream::connect(("127.0.0.1", b.port)).unwrap();
        s.set_read_timeout(Some(Duration::from_secs(8))).unwrap();
        let t = token
            .map(|t| format!("X-LB-Token: {t}\r\n"))
            .unwrap_or_default();
        let _ = write!(
            s,
            "{method} {path} HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nOrigin: chrome-extension://abc\r\n{t}Content-Length: {}\r\n\r\n{body}",
            b.port,
            body.len()
        );
        let mut out = String::new();
        let _ = s.read_to_string(&mut out);
        let first = out.lines().next().unwrap_or("").to_string();
        let body = out.split("\r\n\r\n").nth(1).unwrap_or("").to_string();
        (first, body)
    }

    /// 가짜 확장: 명령 하나를 가져와 `f(명령)`의 결과를 돌려준다.
    fn fake_ext(
        b: &TabBridge,
        f: impl Fn(&Value) -> Value + Send + 'static,
    ) -> std::thread::JoinHandle<()> {
        let b = b.clone();
        std::thread::spawn(move || {
            let (st, body) = reqx(&b, "GET", "/cmd?wait=5", Some("tok"), "");
            assert!(st.contains("200"), "{st}");
            let cmd: Value = serde_json::from_str(&body).unwrap();
            let mut res = f(&cmd);
            res["id"] = cmd["id"].clone();
            let (st, _) = reqx(&b, "POST", "/result", Some("tok"), &res.to_string());
            assert!(st.contains("204"), "{st}");
        })
    }

    fn connect_ext(b: &TabBridge) {
        assert!(reqx(b, "GET", "/cmd?wait=0", Some("tok"), "")
            .0
            .contains("204"));
    }

    #[test]
    fn cmd_and_result_need_the_token() {
        let b = TabBridge::start_ephemeral().unwrap();
        // 토큰을 정하기 전에는 무엇을 보내도 거절
        assert!(reqx(&b, "GET", "/cmd?wait=0", Some("tok"), "")
            .0
            .contains("401"));
        b.set_token("tok");
        assert!(reqx(&b, "GET", "/cmd?wait=0", None, "").0.contains("401"));
        assert!(reqx(&b, "GET", "/cmd?wait=0", Some("tox"), "")
            .0
            .contains("401"));
        assert!(reqx(
            &b,
            "POST",
            "/result",
            Some("t"),
            r#"{"id":1,"status":"ok"}"#
        )
        .0
        .contains("401"));
        assert!(
            !b.extension_connected(),
            "거절된 요청은 연결됨으로 치지 않는다"
        );
        assert!(reqx(&b, "GET", "/cmd?wait=0", Some("tok"), "")
            .0
            .contains("204"));
        assert!(b.extension_connected());
        // 웹 페이지 출처는 토큰이 맞아도 거절
        let mut s = TcpStream::connect(("127.0.0.1", b.port)).unwrap();
        write!(
            s,
            "GET /cmd?wait=0 HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nOrigin: https://evil.example\r\nX-LB-Token: tok\r\n\r\n",
            b.port
        )
        .unwrap();
        let mut o = String::new();
        let _ = s.read_to_string(&mut o);
        assert!(o.contains("403"));
    }

    #[test]
    fn request_round_trip_through_extension() {
        let b = TabBridge::start_ephemeral().unwrap();
        b.set_token("tok");
        assert_eq!(
            b.request(serde_json::json!({"cmd":"tabs"}), Duration::from_secs(1)),
            Err(BridgeError::NoExtension)
        );
        connect_ext(&b);
        let h = fake_ext(&b, |c| {
            assert_eq!(c["cmd"], "reload");
            serde_json::json!({"status":"ok","data":{"x":1}})
        });
        std::thread::sleep(Duration::from_millis(100));
        let r = b
            .request(serde_json::json!({"cmd":"reload"}), Duration::from_secs(5))
            .unwrap();
        assert_eq!(r["status"], "ok");
        assert_eq!(r["data"]["x"], 1);
        h.join().unwrap();
    }

    #[test]
    fn request_times_out_and_cleans_up() {
        let b = TabBridge::start_ephemeral().unwrap();
        b.set_token("tok");
        connect_ext(&b);
        let t0 = Instant::now();
        assert_eq!(
            b.request(serde_json::json!({"cmd":"x"}), Duration::from_millis(300)),
            Err(BridgeError::Timeout)
        );
        assert!(t0.elapsed() < Duration::from_secs(3));
        // 늦게 온 명령 수거는 비어 있고, 늦은 결과는 조용히 버려진다
        assert!(reqx(&b, "GET", "/cmd?wait=0", Some("tok"), "")
            .0
            .contains("204"));
        assert!(reqx(
            &b,
            "POST",
            "/result",
            Some("tok"),
            r#"{"id":1,"status":"ok"}"#
        )
        .0
        .contains("204"));
    }

    #[test]
    fn too_many_pending_requests_are_busy() {
        let b = TabBridge::start_ephemeral().unwrap();
        b.set_token("tok");
        connect_ext(&b);
        let mut hs = Vec::new();
        for _ in 0..MAX_PENDING {
            let b2 = b.clone();
            hs.push(std::thread::spawn(move || {
                b2.request(serde_json::json!({"cmd":"x"}), Duration::from_millis(4000))
            }));
        }
        std::thread::sleep(Duration::from_millis(1000));
        assert_eq!(
            b.request(serde_json::json!({"cmd":"x"}), Duration::from_millis(100)),
            Err(BridgeError::Busy)
        );
        for h in hs {
            assert_eq!(h.join().unwrap(), Err(BridgeError::Timeout));
        }
    }

    #[test]
    fn result_body_limits() {
        let b = TabBridge::start_ephemeral().unwrap();
        b.set_token("tok");
        let ok = format!(
            r#"{{"id":9,"status":"ok","data":"{}"}}"#,
            "a".repeat(100_000)
        );
        assert!(reqx(&b, "POST", "/result", Some("tok"), &ok)
            .0
            .contains("204"));
        let big = format!(
            r#"{{"id":9,"status":"ok","data":"{}"}}"#,
            "a".repeat(300_000)
        );
        let r = reqx(&b, "POST", "/result", Some("tok"), &big).0;
        assert!(!r.contains(" 204"), "{r}");
        assert!(reqx(&b, "POST", "/result", Some("tok"), "not json")
            .0
            .contains("400"));
        assert!(
            reqx(&b, "POST", "/result", Some("tok"), r#"{"status":"ok"}"#)
                .0
                .contains("400")
        );
    }

    #[test]
    fn tokens_are_random_and_compare_exactly() {
        let (a, b) = (new_token().unwrap(), new_token().unwrap());
        assert_eq!(a.len(), 32);
        assert_ne!(a, b);
        assert!(ct_eq(&a, &a) && !ct_eq(&a, &b) && !ct_eq("ab", "abc"));
    }

    #[test]
    fn who_parsing_accepts_only_safe_values() {
        let w = Who::from_query("wait=5&b=edge&i=abc-123");
        assert_eq!((w.browser.as_str(), w.iid.as_str()), ("edge", "abc-123"));
        let w = Who::from_query("wait=5&b=Edge%20x&i=");
        assert_eq!((w.browser.as_str(), w.iid.as_str()), ("chrome", "legacy"));
        let w = Who::from_query("b=waytoolongbrowsername1&i=ok1");
        assert_eq!(w.browser, "chrome");
    }

    #[test]
    fn diagnosis_prefers_the_most_actionable_reason() {
        let s = Duration::from_secs;
        assert_eq!(
            diagnose_at(true, true, Some(s(1)), None),
            ExtDiag::Connected
        );
        assert_eq!(diagnose_at(false, false, None, None), ExtDiag::NeverSeen);
        assert_eq!(diagnose_at(false, true, None, None), ExtDiag::Lost);
        assert_eq!(
            diagnose_at(false, false, Some(s(10)), None),
            ExtDiag::BadToken
        );
        assert_eq!(
            diagnose_at(false, false, None, Some(s(10))),
            ExtDiag::NoToken
        );
        // 아주 오래전의 틀린 암호는 지금 이유가 아니다.
        assert_eq!(diagnose_at(false, true, Some(s(9999)), None), ExtDiag::Lost);
    }

    #[test]
    fn wrong_token_is_remembered_for_diagnosis() {
        let b = TabBridge::start_ephemeral().unwrap();
        b.set_token("tok");
        assert_eq!(b.diagnose(), ExtDiag::NeverSeen);
        assert!(reqx(&b, "GET", "/cmd?wait=0", Some("nope"), "")
            .0
            .contains("401"));
        assert_eq!(b.diagnose(), ExtDiag::BadToken);
        connect_ext(&b);
        assert_eq!(b.diagnose(), ExtDiag::Connected);
    }

    #[test]
    fn commands_go_only_to_the_targeted_browser() {
        let b = TabBridge::start_ephemeral().unwrap();
        b.set_token("tok");
        let poll = |q: &str| reqx(&b, "GET", &format!("/cmd?wait=0&{q}"), Some("tok"), "");
        assert!(poll("b=edge&i=e1").0.contains("204"));
        assert!(poll("b=chrome&i=c1").0.contains("204"));
        let ins = b.instances();
        assert_eq!(ins.len(), 2);
        assert!(ins.iter().all(|i| i.connected));
        let edge = ins.iter().find(|i| i.browser == "edge").unwrap().slot;
        let chrome = ins.iter().find(|i| i.browser == "chrome").unwrap().slot;
        assert_ne!(edge, chrome);
        // 크롬에게 보낸 명령은 엣지가 가져가지 못한다.
        let b2 = b.clone();
        let h = std::thread::spawn(move || {
            b2.request_to(
                Some(chrome),
                serde_json::json!({"cmd":"x"}),
                Duration::from_secs(4),
            )
        });
        std::thread::sleep(Duration::from_millis(150));
        assert!(
            poll("b=edge&i=e1").0.contains("204"),
            "엣지는 받으면 안 된다"
        );
        let (st, body) = poll("b=chrome&i=c1");
        assert!(st.contains("200"), "{st}");
        let id = serde_json::from_str::<Value>(&body).unwrap()["id"].clone();
        let res = serde_json::json!({"id": id, "status": "ok"});
        assert!(reqx(&b, "POST", "/result", Some("tok"), &res.to_string())
            .0
            .contains("204"));
        assert!(h.join().unwrap().is_ok());
        // 모르는 슬롯은 연결 안 됨
        assert_eq!(
            b.request_to(
                Some(99),
                serde_json::json!({"cmd":"x"}),
                Duration::from_millis(50)
            ),
            Err(BridgeError::NoExtension)
        );
    }
}
