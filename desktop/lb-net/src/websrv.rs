//! 임시 웹 서버의 바닥(친구 파일 우편함·즉석 모둠판이 같이 쓴다): 엄격한 HTTP/1.1 요청 해석, 주소(IP)별 한도, 접속 수 한도, 작은 서버 반복문.
//! `std`의 `TcpListener`만 쓴다(새 의존성 없음). **HTTP는 암호화되지 않는다**: 같은 Wi-Fi 안의 다른 사람이 오가는 내용을 볼 수 있다.
//!
//! 해석 규칙(모두 시험으로 확인): 머리 8 KiB·머리줄 40개·요청줄 2 KiB 상한, 메서드는 GET·POST만, 머리는 ASCII만, `Transfer-Encoding`(청크)·`Expect` 거절,
//! `Content-Length`는 숫자만·중복이 다르면 거절·상한 초과 거절, 경로는 퍼센트 해제 뒤 UTF-8·제어문자·역슬래시·`.`/`..`·빈 조각 거절, 쿼리 8개 이하.
//! 서버는 사설·루프백 주소의 접속만 받고(공인 주소는 즉시 끊는다), 접속당 5초 읽기 제한·`Connection: close`·동시 접속 24개·IP당 분당 120번.
use std::collections::HashMap;
use std::io::{Read, Write};
use std::net::{IpAddr, SocketAddr, TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

pub const MAX_HEAD: usize = 8 * 1024;
pub const MAX_REQ_LINE: usize = 2 * 1024;
pub const MAX_HEADERS: usize = 40;
pub const MAX_PATH: usize = 200;
pub const MAX_QUERY: usize = 8;
pub const MAX_CONN: usize = 24;
pub const PER_IP_PER_MIN: usize = 120;
pub const IO_TIMEOUT: Duration = Duration::from_secs(5);
/// 한 접속이 요청 전체(머리+몸)를 끝내야 하는 시간.
pub const REQ_DEADLINE: Duration = Duration::from_secs(20);
/// 머리는 이 안에 다 와야 한다(몸과 별개로 짧게).
pub const HEAD_DEADLINE: Duration = Duration::from_secs(10);
/// 몸의 최소 속도(바이트/초). 이보다 느리게 보내면 시간 안에 못 끝내 끊긴다.
pub const MIN_BODY_BPS: u64 = 64 * 1024;
/// 거절 응답을 쓰는 데 허용하는 시간(받지 않는 상대에게 붙잡히지 않도록).
pub const REFUSE_WRITE_TIMEOUT: Duration = Duration::from_secs(2);

/// 몸 `len`바이트를 받는 데 주는 시간: 기본 20 s에 최소 속도로 계산한 시간을 더한다(큰 파일은 길게, 느림보는 끊김).
pub fn body_deadline_for(len: usize) -> Duration {
    REQ_DEADLINE + Duration::from_secs(len as u64 / MIN_BODY_BPS)
}

fn refuse(s: &mut TcpStream, status: u16, msg: &str) {
    let _ = s.set_write_timeout(Some(REFUSE_WRITE_TIMEOUT));
    let _ = s.write_all(&Response::text(status, msg).to_bytes());
    let _ = s.flush();
}

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

#[derive(Debug, PartialEq, Eq, Clone, Copy)]
pub enum HttpErr {
    /// 400
    Bad,
    /// 405
    Method,
    /// 413
    TooLarge,
    /// 431
    HeadTooLarge,
    /// 501
    Unsupported,
    /// 연결이 끊김·시간 초과(응답 없이 닫는다)
    Closed,
}

impl HttpErr {
    pub fn status(self) -> u16 {
        match self {
            HttpErr::Bad => 400,
            HttpErr::Method => 405,
            HttpErr::TooLarge => 413,
            HttpErr::HeadTooLarge => 431,
            HttpErr::Unsupported => 501,
            HttpErr::Closed => 0,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Head {
    pub method: String,
    pub path: String,
    pub query: Vec<(String, String)>,
    pub headers: HashMap<String, String>,
    pub content_length: usize,
}

impl Head {
    pub fn header(&self, k: &str) -> Option<&str> {
        self.headers.get(k).map(String::as_str)
    }
    pub fn q(&self, k: &str) -> Option<&str> {
        self.query
            .iter()
            .find(|(a, _)| a == k)
            .map(|(_, v)| v.as_str())
    }
}

/// 퍼센트 해제(`%XX`). 잘못된 `%`는 `None`. `+`는 그대로 둔다(공백으로 바꾸지 않는다).
pub fn pct_decode(s: &str) -> Option<String> {
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%' {
            let h = b.get(i + 1..i + 3)?;
            let v = u8::from_str_radix(std::str::from_utf8(h).ok()?, 16).ok()?;
            out.push(v);
            i += 3;
        } else {
            out.push(b[i]);
            i += 1;
        }
    }
    String::from_utf8(out).ok()
}

fn valid_path(p: &str) -> bool {
    if p.is_empty() || p.len() > MAX_PATH || !p.starts_with('/') {
        return false;
    }
    if p.chars()
        .any(|c| c.is_control() || c == '\\' || c == '\u{7f}')
    {
        return false;
    }
    let body = &p[1..];
    if body.is_empty() {
        return true;
    }
    let body = body.strip_suffix('/').unwrap_or(body);
    body.split('/')
        .all(|seg| !seg.is_empty() && seg != "." && seg != "..")
}

/// 머리 바이트(`\r\n\r\n` 앞까지)를 해석한다.
pub fn parse_head(head: &[u8]) -> Result<Head, HttpErr> {
    if head.len() > MAX_HEAD {
        return Err(HttpErr::HeadTooLarge);
    }
    if !head.is_ascii() || head.contains(&0) {
        return Err(HttpErr::Bad);
    }
    let text = std::str::from_utf8(head).map_err(|_| HttpErr::Bad)?;
    let mut lines = text.split("\r\n");
    let line = lines.next().ok_or(HttpErr::Bad)?;
    if line.len() > MAX_REQ_LINE {
        return Err(HttpErr::HeadTooLarge);
    }
    let parts: Vec<&str> = line.split(' ').collect();
    if parts.len() != 3 || !matches!(parts[2], "HTTP/1.1" | "HTTP/1.0") {
        return Err(HttpErr::Bad);
    }
    let method = parts[0];
    if !method.chars().all(|c| c.is_ascii_uppercase()) || method.is_empty() {
        return Err(HttpErr::Bad);
    }
    if !matches!(method, "GET" | "POST") {
        return Err(HttpErr::Method);
    }
    let target = parts[1];
    if target.contains('#') || !target.starts_with('/') {
        return Err(HttpErr::Bad);
    }
    let (raw_path, raw_q) = match target.split_once('?') {
        Some((p, q)) => (p, Some(q)),
        None => (target, None),
    };
    let path = pct_decode(raw_path).ok_or(HttpErr::Bad)?;
    if !valid_path(&path) {
        return Err(HttpErr::Bad);
    }
    let mut query = Vec::new();
    if let Some(q) = raw_q {
        for pair in q.split('&').filter(|s| !s.is_empty()) {
            if query.len() >= MAX_QUERY || pair.len() > 120 {
                return Err(HttpErr::Bad);
            }
            let (k, v) = pair.split_once('=').unwrap_or((pair, ""));
            let (k, v) = (
                pct_decode(k).ok_or(HttpErr::Bad)?,
                pct_decode(v).ok_or(HttpErr::Bad)?,
            );
            if k.chars().any(char::is_control) || v.chars().any(char::is_control) {
                return Err(HttpErr::Bad);
            }
            query.push((k, v));
        }
    }
    let mut headers: HashMap<String, String> = HashMap::new();
    let mut content_length: Option<usize> = None;
    for (n, l) in lines.enumerate() {
        if n >= MAX_HEADERS {
            return Err(HttpErr::HeadTooLarge);
        }
        let (k, v) = l.split_once(':').ok_or(HttpErr::Bad)?;
        if k.is_empty()
            || !k
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
        {
            return Err(HttpErr::Bad);
        }
        let k = k.to_ascii_lowercase();
        let v = v.trim();
        if v.chars().any(char::is_control) {
            return Err(HttpErr::Bad);
        }
        match k.as_str() {
            "transfer-encoding" | "expect" | "upgrade" => return Err(HttpErr::Unsupported),
            "content-length" => {
                if v.is_empty() || v.len() > 12 || !v.bytes().all(|c| c.is_ascii_digit()) {
                    return Err(HttpErr::Bad);
                }
                let n: usize = v.parse().map_err(|_| HttpErr::Bad)?;
                if content_length.is_some_and(|o| o != n) {
                    return Err(HttpErr::Bad);
                }
                content_length = Some(n);
            }
            _ => {}
        }
        if headers.len() < MAX_HEADERS {
            headers.insert(k, v.to_string());
        }
    }
    if method == "GET" && content_length.unwrap_or(0) != 0 {
        return Err(HttpErr::Bad);
    }
    if method == "POST" && content_length.is_none() {
        return Err(HttpErr::Bad);
    }
    Ok(Head {
        method: method.to_string(),
        path,
        query,
        headers,
        content_length: content_length.unwrap_or(0),
    })
}

/// 스트림에서 머리 끝(`\r\n\r\n`)까지 읽는다. 돌려주는 것: (머리 바이트, 머리 뒤에 이미 읽힌 몸 바이트).
/// `deadline`을 넘으면(한 바이트씩 천천히 보내는 slowloris) 읽기를 접는다.
pub fn read_head<R: Read>(r: &mut R, deadline: Instant) -> Result<(Vec<u8>, Vec<u8>), HttpErr> {
    let mut buf: Vec<u8> = Vec::with_capacity(1024);
    let mut tmp = [0u8; 1024];
    loop {
        if Instant::now() > deadline {
            return Err(HttpErr::Closed);
        }
        if let Some(i) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
            let rest = buf[i + 4..].to_vec();
            buf.truncate(i);
            return Ok((buf, rest));
        }
        if buf.len() > MAX_HEAD {
            return Err(HttpErr::HeadTooLarge);
        }
        match r.read(&mut tmp) {
            Ok(0) => return Err(HttpErr::Closed),
            Ok(n) => buf.extend_from_slice(&tmp[..n]),
            Err(_) => return Err(HttpErr::Closed),
        }
    }
}

/// 몸을 `len`바이트 읽는다(`already`는 머리와 함께 읽힌 부분). `len`이 `cap`을 넘으면 읽지 않고 거절한다.
pub fn read_body<R: Read>(
    r: &mut R,
    already: Vec<u8>,
    len: usize,
    cap: usize,
    deadline: Instant,
) -> Result<Vec<u8>, HttpErr> {
    if len > cap {
        return Err(HttpErr::TooLarge);
    }
    let mut body = already;
    if body.len() > len {
        return Err(HttpErr::Bad); // 파이프라인으로 더 보낸 요청은 받지 않는다
    }
    let mut tmp = vec![0u8; 16 * 1024];
    while body.len() < len {
        if Instant::now() > deadline {
            return Err(HttpErr::Closed);
        }
        let want = (len - body.len()).min(tmp.len());
        match r.read(&mut tmp[..want]) {
            Ok(0) | Err(_) => return Err(HttpErr::Closed),
            Ok(n) => body.extend_from_slice(&tmp[..n]),
        }
    }
    Ok(body)
}

#[derive(Debug)]
pub struct Response {
    pub status: u16,
    pub ctype: &'static str,
    pub body: Vec<u8>,
}

impl Response {
    pub fn json(status: u16, v: &serde_json::Value) -> Response {
        Response {
            status,
            ctype: "application/json; charset=utf-8",
            body: v.to_string().into_bytes(),
        }
    }
    pub fn html(body: String) -> Response {
        Response {
            status: 200,
            ctype: "text/html; charset=utf-8",
            body: body.into_bytes(),
        }
    }
    pub fn text(status: u16, s: &str) -> Response {
        Response {
            status,
            ctype: "text/plain; charset=utf-8",
            body: s.as_bytes().to_vec(),
        }
    }
    pub fn not_found() -> Response {
        Response::text(404, "없는 주소예요.")
    }

    pub fn to_bytes(&self) -> Vec<u8> {
        let reason = match self.status {
            200 => "OK",
            400 => "Bad Request",
            403 => "Forbidden",
            404 => "Not Found",
            405 => "Method Not Allowed",
            410 => "Gone",
            413 => "Payload Too Large",
            429 => "Too Many Requests",
            431 => "Request Header Fields Too Large",
            501 => "Not Implemented",
            503 => "Service Unavailable",
            _ => "Error",
        };
        let mut h = format!(
            "HTTP/1.1 {} {}\r\nContent-Type: {}\r\nContent-Length: {}\r\nConnection: close\r\nCache-Control: no-store\r\n\
             X-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\nX-Frame-Options: DENY\r\n\
             Content-Security-Policy: default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; base-uri 'none'; form-action 'none'\r\n\r\n",
            self.status, reason, self.ctype, self.body.len()
        )
        .into_bytes();
        h.extend_from_slice(&self.body);
        h
    }
}

/// 주소(IP)별 분당 요청 한도와 "잘못된 방 코드" 연속 실패 잠금.
#[derive(Default)]
pub struct IpLimiter {
    hits: HashMap<IpAddr, Vec<Instant>>,
    fails: HashMap<IpAddr, (u32, Instant)>,
}

pub const FAIL_LIMIT: u32 = 12;
pub const FAIL_WINDOW: Duration = Duration::from_secs(300);

impl IpLimiter {
    /// 요청 하나를 센다. 한도 안이면 true.
    pub fn allow(&mut self, ip: IpAddr, now: Instant) -> bool {
        if let Some((n, t)) = self.fails.get(&ip) {
            if *n >= FAIL_LIMIT && now.duration_since(*t) < FAIL_WINDOW {
                return false;
            }
        }
        if self.hits.len() > 2000 {
            self.hits.retain(|_, v| {
                v.last()
                    .is_some_and(|t| now.duration_since(*t) < Duration::from_secs(60))
            });
        }
        let v = self.hits.entry(ip).or_default();
        v.retain(|t| now.duration_since(*t) < Duration::from_secs(60));
        if v.len() >= PER_IP_PER_MIN {
            return false;
        }
        v.push(now);
        true
    }

    pub fn fail(&mut self, ip: IpAddr, now: Instant) {
        let e = self.fails.entry(ip).or_insert((0, now));
        if now.duration_since(e.1) >= FAIL_WINDOW {
            *e = (0, now);
        }
        e.0 += 1;
        if self.fails.len() > 2000 {
            self.fails
                .retain(|_, (_, t)| now.duration_since(*t) < FAIL_WINDOW);
        }
    }
}

/// 같은 사설망(LAN)에서 온 접속인가(공인 주소·IPv6 전역 주소는 거절).
pub fn peer_allowed(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(a) => a.is_private() || a.is_loopback() || a.is_link_local(),
        IpAddr::V6(a) => {
            a.is_loopback()
                || (a.segments()[0] & 0xfe00) == 0xfc00
                || (a.segments()[0] & 0xffc0) == 0xfe80
        }
    }
}

/// 한 요청을 처리하는 쪽. `body`는 이미 상한을 지켜 읽은 몸.
pub trait Router: Send + Sync + 'static {
    /// 이 요청의 몸 상한(바이트). 라우트를 모르면 0.
    fn body_cap(&self, head: &Head) -> usize;
    fn handle(&self, peer: IpAddr, head: &Head, body: Vec<u8>) -> Response;
    /// 몸을 읽기 **전에** 용량을 예약한다(큐 한도 검사). 거절하면 그 응답을 그대로 보낸다. `Ok(n)`의 n은 `release`에 돌려준다.
    fn reserve(&self, _head: &Head) -> Result<usize, Response> {
        Ok(0)
    }
    /// `reserve`로 잡은 용량을 돌려놓는다(처리가 끝나거나 읽기에 실패했을 때).
    fn release(&self, _head: &Head, _reserved: usize) {}
    /// 잘못된 방 코드 같은 실패를 셀지 판단하려고 응답을 본다(404면 실패로 센다).
    fn counts_as_fail(&self, resp: &Response) -> bool {
        resp.status == 404
    }
}

pub struct ServerHandle {
    pub addr: SocketAddr,
    stop: Arc<AtomicBool>,
}

impl ServerHandle {
    pub fn stop(&self) {
        self.stop.store(true, Ordering::SeqCst);
    }
}

impl Drop for ServerHandle {
    fn drop(&mut self) {
        self.stop();
    }
}

fn serve_one(mut s: TcpStream, peer: IpAddr, router: &dyn Router, limiter: &Mutex<IpLimiter>) {
    let _ = s.set_read_timeout(Some(IO_TIMEOUT));
    let _ = s.set_write_timeout(Some(IO_TIMEOUT));
    let _ = s.set_nodelay(true);
    if !lock(limiter).allow(peer, Instant::now()) {
        refuse(&mut s, 429, "요청이 너무 많아요. 잠시 뒤 다시 해 주세요.");
        return;
    }
    let (head_bytes, rest) = match read_head(&mut s, Instant::now() + HEAD_DEADLINE) {
        Ok(x) => x,
        Err(HttpErr::Closed) => return,
        Err(e) => {
            refuse(&mut s, e.status(), "잘못된 요청이에요.");
            return;
        }
    };
    let head = match parse_head(&head_bytes) {
        Ok(h) => h,
        Err(e) => {
            refuse(&mut s, e.status(), "잘못된 요청이에요.");
            return;
        }
    };
    let cap = router.body_cap(&head);
    if head.content_length > cap {
        refuse(&mut s, 413, "보낸 내용이 너무 크거나 잘못됐어요.");
        return;
    }
    let reserved = match router.reserve(&head) {
        Ok(n) => n,
        Err(resp) => {
            let _ = s.set_write_timeout(Some(REFUSE_WRITE_TIMEOUT));
            let _ = s.write_all(&resp.to_bytes());
            return;
        }
    };
    let deadline = Instant::now() + body_deadline_for(head.content_length);
    let body = match read_body(&mut s, rest, head.content_length, cap, deadline) {
        Ok(b) => b,
        Err(HttpErr::Closed) => {
            router.release(&head, reserved);
            return;
        }
        Err(e) => {
            router.release(&head, reserved);
            refuse(&mut s, e.status(), "보낸 내용이 너무 크거나 잘못됐어요.");
            return;
        }
    };
    let resp = router.handle(peer, &head, body);
    router.release(&head, reserved);
    if router.counts_as_fail(&resp) {
        lock(limiter).fail(peer, Instant::now());
    }
    let _ = s.write_all(&resp.to_bytes());
    let _ = s.flush();
}

/// `ip`의 빈 포트에 서버를 연다(모든 주소가 아니라 이 노트북의 LAN 주소 하나에만 묶는다). `Drop`되거나 `stop()`하면 멈춘다.
pub fn start(ip: IpAddr, router: Arc<dyn Router>) -> Result<ServerHandle, String> {
    let l = TcpListener::bind(SocketAddr::new(ip, 0))
        .map_err(|_| "서버를 열지 못했어요.".to_string())?;
    l.set_nonblocking(true)
        .map_err(|_| "서버를 열지 못했어요.".to_string())?;
    let addr = l
        .local_addr()
        .map_err(|_| "서버를 열지 못했어요.".to_string())?;
    let stop = Arc::new(AtomicBool::new(false));
    let st = stop.clone();
    let conns = Arc::new(AtomicUsize::new(0));
    let limiter = Arc::new(Mutex::new(IpLimiter::default()));
    std::thread::Builder::new()
        .name("lb-websrv".into())
        .spawn(move || {
            while !st.load(Ordering::SeqCst) {
                match l.accept() {
                    Ok((s, p)) => {
                        let _ = s.set_nonblocking(false);
                        if !peer_allowed(p.ip()) || conns.load(Ordering::SeqCst) >= MAX_CONN {
                            let _ = (&s).write_all(
                                &Response::text(503, "지금은 받을 수 없어요.").to_bytes(),
                            );
                            continue;
                        }
                        conns.fetch_add(1, Ordering::SeqCst);
                        let (r, lim, c) = (router.clone(), limiter.clone(), conns.clone());
                        let ok = std::thread::Builder::new()
                            .name("lb-web-conn".into())
                            .spawn(move || {
                                serve_one(s, p.ip(), r.as_ref(), &lim);
                                c.fetch_sub(1, Ordering::SeqCst);
                            });
                        if ok.is_err() {
                            conns.fetch_sub(1, Ordering::SeqCst);
                        }
                    }
                    Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                        std::thread::sleep(Duration::from_millis(40));
                    }
                    Err(_) => std::thread::sleep(Duration::from_millis(100)),
                }
            }
        })
        .map_err(|_| "서버를 열지 못했어요.".to_string())?;
    Ok(ServerHandle { addr, stop })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn p(s: &str) -> Result<Head, HttpErr> {
        parse_head(s.replace('\n', "\r\n").as_bytes())
    }

    #[test]
    fn parses_good_requests() {
        let h = p("GET /b/abc?x=1&y=%ED%95%9C HTTP/1.1\nHost: a\nX-Token: t1").unwrap();
        assert_eq!((h.method.as_str(), h.path.as_str()), ("GET", "/b/abc"));
        assert_eq!(h.q("y"), Some("한"));
        assert_eq!(h.header("x-token"), Some("t1"));
        let h = p("POST /m/a/up HTTP/1.1\nContent-Length: 12\nX-Name: %EA%B3%BC.txt").unwrap();
        assert_eq!(h.content_length, 12);
        assert_eq!(
            pct_decode(h.header("x-name").unwrap()).as_deref(),
            Some("과.txt")
        );
        assert!(p("GET / HTTP/1.0").is_ok());
        assert!(p("GET /m/abc/ HTTP/1.1").is_ok());
    }

    #[test]
    fn rejects_malicious_or_odd_requests() {
        for bad in [
            "GET /a/../b HTTP/1.1",
            "GET /a/%2e%2e/b HTTP/1.1",
            "GET /a/%2E%2E%2Fb HTTP/1.1",
            "GET /a%00b HTTP/1.1",
            "GET /a\\b HTTP/1.1",
            "GET /a%5Cb HTTP/1.1",
            "GET //a HTTP/1.1",
            "GET /a//b HTTP/1.1",
            "GET /a/./b HTTP/1.1",
            "GET /a%ZZ HTTP/1.1",
            "GET /a%C3 HTTP/1.1",
            "GET http://x/ HTTP/1.1",
            "GET *  HTTP/1.1",
            "GET /a#b HTTP/1.1",
            "GET /a HTTP/2",
            "GET /a",
            "GET  /a HTTP/1.1",
            "get /a HTTP/1.1",
            "GET /a HTTP/1.1\nBad Header: x",
            "GET /a HTTP/1.1\nNoColon",
            "GET /한 HTTP/1.1",
            "GET /a HTTP/1.1\nX: 한",
            "POST /a HTTP/1.1",
            "POST /a HTTP/1.1\nContent-Length: -1",
            "POST /a HTTP/1.1\nContent-Length: 1e3",
            "POST /a HTTP/1.1\nContent-Length: 1\nContent-Length: 2",
            "POST /a HTTP/1.1\nContent-Length: 99999999999999",
            "GET /a HTTP/1.1\nContent-Length: 5",
        ] {
            assert!(p(bad).is_err(), "{bad:?} 는 거절돼야 해요");
        }
        assert_eq!(p("PUT /a HTTP/1.1").unwrap_err(), HttpErr::Method);
        assert_eq!(p("DELETE /a HTTP/1.1").unwrap_err(), HttpErr::Method);
        assert_eq!(
            p("POST /a HTTP/1.1\nTransfer-Encoding: chunked").unwrap_err(),
            HttpErr::Unsupported
        );
        assert_eq!(
            p("POST /a HTTP/1.1\nContent-Length: 1\nExpect: 100-continue").unwrap_err(),
            HttpErr::Unsupported
        );
        let long = format!("GET /{} HTTP/1.1", "a".repeat(300));
        assert!(p(&long).is_err());
        let many: String = (0..50).map(|i| format!("\nX{i}: 1")).collect();
        assert!(p(&format!("GET /a HTTP/1.1{many}")).is_err());
        let many_q: String = (0..12).map(|i| format!("k{i}=1&")).collect();
        assert!(p(&format!("GET /a?{many_q} HTTP/1.1")).is_err());
        assert_eq!(
            parse_head(&vec![b'a'; MAX_HEAD + 1]).unwrap_err(),
            HttpErr::HeadTooLarge
        );
    }

    #[test]
    fn head_and_body_reading_with_caps() {
        let data = b"POST /x HTTP/1.1\r\nContent-Length: 5\r\n\r\nabcde".to_vec();
        let (h, rest) = read_head(&mut &data[..], Instant::now() + Duration::from_secs(1)).unwrap();
        let head = parse_head(&h).unwrap();
        let b = read_body(
            &mut &b""[..],
            rest.clone(),
            head.content_length,
            10,
            Instant::now() + Duration::from_secs(1),
        )
        .unwrap();
        assert_eq!(b, b"abcde");
        // 상한 초과는 읽기 전에 거절
        assert_eq!(
            read_body(
                &mut &b""[..],
                rest.clone(),
                5,
                4,
                Instant::now() + Duration::from_secs(1)
            )
            .unwrap_err(),
            HttpErr::TooLarge
        );
        // 몸이 모자라면 닫힘, 넘치면(파이프라인) 거절
        assert_eq!(
            read_body(
                &mut &b""[..],
                b"ab".to_vec(),
                5,
                10,
                Instant::now() + Duration::from_secs(1)
            )
            .unwrap_err(),
            HttpErr::Closed
        );
        assert_eq!(
            read_body(
                &mut &b""[..],
                b"abcdefg".to_vec(),
                5,
                10,
                Instant::now() + Duration::from_secs(1)
            )
            .unwrap_err(),
            HttpErr::Bad
        );
        // 머리가 끝나지 않으면 거절
        let endless = vec![b'a'; MAX_HEAD * 2];
        assert_eq!(
            read_head(&mut &endless[..], Instant::now() + Duration::from_secs(1)).unwrap_err(),
            HttpErr::HeadTooLarge
        );
        assert_eq!(
            read_head(
                &mut &b"GET / HTTP/1.1\r\n"[..],
                Instant::now() + Duration::from_secs(1)
            )
            .unwrap_err(),
            HttpErr::Closed
        );
    }

    #[test]
    fn limiter_blocks_floods_and_guessers() {
        let mut l = IpLimiter::default();
        let ip: IpAddr = "192.168.0.9".parse().unwrap();
        let t = Instant::now();
        for _ in 0..PER_IP_PER_MIN {
            assert!(l.allow(ip, t));
        }
        assert!(!l.allow(ip, t));
        assert!(l.allow(ip, t + Duration::from_secs(61)));
        let ip2: IpAddr = "192.168.0.10".parse().unwrap();
        for _ in 0..FAIL_LIMIT {
            l.fail(ip2, t);
        }
        assert!(!l.allow(ip2, t + Duration::from_secs(10)));
        assert!(l.allow(ip2, t + FAIL_WINDOW + Duration::from_secs(1)));
        assert!(l.allow("10.0.0.1".parse().unwrap(), t));
    }

    #[test]
    fn only_lan_peers_are_allowed() {
        for ok in [
            "192.168.1.5",
            "10.1.2.3",
            "172.16.0.4",
            "127.0.0.1",
            "169.254.1.1",
            "fd00::1",
            "fe80::1",
        ] {
            assert!(peer_allowed(ok.parse().unwrap()), "{ok}");
        }
        for bad in ["8.8.8.8", "1.1.1.1", "2001:4860::1", "172.32.0.1"] {
            assert!(!peer_allowed(bad.parse().unwrap()), "{bad}");
        }
    }

    /// 한 번에 한 바이트씩, 사이마다 조금 쉬며 주는 읽기(slowloris 흉내).
    struct Drip(Vec<u8>, usize);
    impl Read for Drip {
        fn read(&mut self, out: &mut [u8]) -> std::io::Result<usize> {
            std::thread::sleep(Duration::from_millis(15));
            if self.1 >= self.0.len() || out.is_empty() {
                return Ok(0);
            }
            out[0] = self.0[self.1];
            self.1 += 1;
            Ok(1)
        }
    }

    #[test]
    fn slow_head_hits_the_deadline_and_body_time_scales() {
        let req =
            b"GET /x HTTP/1.1\r\nA: bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\r\n\r\n".to_vec();
        let mut slow = Drip(req.clone(), 0);
        let t0 = Instant::now();
        let r = read_head(&mut slow, Instant::now() + Duration::from_millis(150));
        assert_eq!(r.unwrap_err(), HttpErr::Closed);
        assert!(t0.elapsed() < Duration::from_secs(2));
        // 충분한 시간이 있으면 같은 요청도 읽힌다
        let mut ok = Drip(req, 0);
        assert!(read_head(&mut ok, Instant::now() + Duration::from_secs(30)).is_ok());
        // 큰 몸일수록 시간이 늘지만 한도는 있다
        assert_eq!(body_deadline_for(0), REQ_DEADLINE);
        assert!(body_deadline_for(25 * 1024 * 1024) > Duration::from_secs(300));
        assert!(body_deadline_for(25 * 1024 * 1024) < Duration::from_secs(600));
    }

    struct Echo;
    impl Router for Echo {
        fn body_cap(&self, h: &Head) -> usize {
            if h.path == "/up" {
                100
            } else {
                0
            }
        }
        fn handle(&self, _p: IpAddr, h: &Head, body: Vec<u8>) -> Response {
            if h.path == "/up" {
                Response::json(200, &serde_json::json!({"n": body.len()}))
            } else {
                Response::not_found()
            }
        }
    }

    fn roundtrip(addr: SocketAddr, raw: &[u8]) -> String {
        let mut s = TcpStream::connect(addr).unwrap();
        s.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
        s.write_all(raw).unwrap();
        let mut out = Vec::new();
        let _ = s.read_to_end(&mut out);
        String::from_utf8_lossy(&out).to_string()
    }

    #[test]
    fn live_server_end_to_end_and_hardening() {
        let h = start("127.0.0.1".parse().unwrap(), Arc::new(Echo)).unwrap();
        let a = h.addr;
        let r = roundtrip(a, b"POST /up HTTP/1.1\r\nContent-Length: 4\r\n\r\nabcd");
        assert!(
            r.starts_with("HTTP/1.1 200")
                && r.contains("{\"n\":4}")
                && r.contains("Connection: close")
        );
        assert!(r.contains("Content-Security-Policy") && r.contains("nosniff"));
        // 목록을 보여 주지 않는다: 어디든 없는 주소는 404, 루트도 404
        assert!(roundtrip(a, b"GET / HTTP/1.1\r\n\r\n").starts_with("HTTP/1.1 404"));
        assert!(roundtrip(a, b"GET /../etc/passwd HTTP/1.1\r\n\r\n").starts_with("HTTP/1.1 400"));
        assert!(
            roundtrip(a, b"POST /up HTTP/1.1\r\nContent-Length: 101\r\n\r\n")
                .starts_with("HTTP/1.1 413")
        );
        assert!(roundtrip(
            a,
            b"POST /up HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n"
        )
        .starts_with("HTTP/1.1 501"));
        assert!(roundtrip(a, b"DELETE /up HTTP/1.1\r\n\r\n").starts_with("HTTP/1.1 405"));
        // 반쯤 보내다 끊어도 서버는 멀쩡하다
        {
            let mut s = TcpStream::connect(a).unwrap();
            s.write_all(b"POST /up HTT").unwrap();
        }
        assert!(
            roundtrip(a, b"POST /up HTTP/1.1\r\nContent-Length: 1\r\n\r\nx")
                .starts_with("HTTP/1.1 200")
        );
        h.stop();
    }
}
