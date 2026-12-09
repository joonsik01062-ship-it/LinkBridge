//! 중계 모의 서버(시험·상호운용 전용). Identity Toolkit(로그인·토큰 갱신) + Realtime Database REST +
//! SSE 스트림을 평문 HTTP로 흉내 낸다. 규격 6.9.13이 출력·주소·제어 엔드포인트 계약이다.
//!
//! 실제 Firebase와 같다고 주장하지 않는다. 규칙은 `firebase/database.rules.json`의 `presence`·`inbox`·
//! `usage/{월}/small`만 흉내 내고(값은 시험이 규칙 JSON과 대조한다) 그 밖의 경로는 모두 거부한다.
//! 제품 빌드에는 들어가지 않는다(`relay-mock` 기능 또는 시험 빌드에서만).

use serde_json::{json, Value};
use std::collections::HashMap;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{Shutdown, TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::mpsc::{channel, RecvTimeoutError, Sender};
use std::sync::{Arc, Mutex};
use std::time::Duration;

/// 규칙에서 가져온 값(`firebase/database.rules.json`). 시험이 규칙 파일과 같은지 대조한다.
pub mod rules {
    pub const CT_MAX_LEN: usize = 90_000;
    pub const N_LEN: usize = 16;
    pub const KE_MIN: u64 = 1;
    pub const KE_MAX: u64 = 4_294_967_295;
    pub const EXP_MAX_AHEAD_MS: u64 = 90_000_000;
    pub const SMALL_COUNT_MAX: u64 = 33_000;
    pub const SMALL_BYTES_MAX: u64 = 110_000_000;
    pub const SMALL_COUNT_STEP_MAX: u64 = 30_000;
    pub const SMALL_BYTES_STEP_MAX: u64 = 100_000_000;
    pub const RELAY_UID_MAX_LEN: usize = 128;
}

#[derive(Clone)]
pub struct MockConfig {
    pub email: String,
    pub password: String,
    pub api_key: String,
    pub uid: String,
    pub keepalive_ms: u64,
    pub token_ttl_secs: u64,
    /// 틀린 비밀번호에 옛 이름(`INVALID_PASSWORD`)을 쓴다(기본은 `INVALID_LOGIN_CREDENTIALS`).
    pub legacy_errors: bool,
    /// 로그인 때 발급하는 UID(기본은 `uid`). 규칙이 허용하는 계정과 다른 계정 시험용.
    pub login_uid: Option<String>,
}

impl MockConfig {
    pub fn new(email: &str, password: &str, api_key: &str, uid: &str) -> Self {
        MockConfig {
            email: email.into(),
            password: password.into(),
            api_key: api_key.into(),
            uid: uid.into(),
            keepalive_ms: 30_000,
            token_ttl_secs: 3600,
            legacy_errors: false,
            login_uid: None,
        }
    }
}

struct Stream {
    path: Vec<String>,
    tx: Sender<Ev>,
}

enum Ev {
    Put(String, Value),
    Patch(String, Value),
    Close(&'static str),
}

struct St {
    db: Value,
    password: String,
    /// 서버 시계 = 실제 시계 + `clock_off`.
    clock_off: i64,
    /// 올라가면 이전 토큰이 모두 무효.
    gen: u64,
    streams: Vec<Stream>,
    push_last: u64,
    push_n: u64,
    requests: u64,
    hits: HashMap<String, u64>,
    /// 시험용 고장: `Some(0)`이면 응답 없이 연결을 끊고, 그 밖의 값은 그 상태 코드로 모든 요청에 답한다.
    fault: Option<u16>,
}

struct Shared {
    cfg: MockConfig,
    st: Mutex<St>,
    stop: AtomicBool,
    drop_gen: AtomicU64,
}

pub struct MockServer {
    port: u16,
    sh: Arc<Shared>,
}

fn real_now_ms() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

impl Shared {
    fn now(&self, st: &St) -> u64 {
        (real_now_ms() + st.clock_off).max(0) as u64
    }

    fn advance(&self, ms: u64) {
        lock(&self.st).clock_off += ms as i64;
    }

    fn revoke(&self, new_password: Option<&str>) {
        let mut st = lock(&self.st);
        st.gen += 1;
        if let Some(p) = new_password {
            st.password = p.to_string();
        }
        close_streams(&mut st, "auth_revoked");
    }

    fn drop_streams(&self) {
        self.drop_gen.fetch_add(1, Ordering::SeqCst);
        let mut st = lock(&self.st);
        close_streams(&mut st, "");
    }

    fn put_raw(&self, path: &str, v: Value) {
        let mut st = lock(&self.st);
        let now = self.now(&st);
        let p = split_path(path);
        let v = resolve_sv(v, now);
        set_at(&mut st.db, &p, v);
        notify(&mut st, &p);
    }
}

impl MockServer {
    /// `port` 0이면 빈 포트. 127.0.0.1에서만 받는다.
    pub fn start(cfg: MockConfig, port: u16) -> std::io::Result<MockServer> {
        let l = TcpListener::bind(("127.0.0.1", port))?;
        l.set_nonblocking(true)?;
        let port = l.local_addr()?.port();
        let sh = Arc::new(Shared {
            st: Mutex::new(St {
                db: Value::Null,
                password: cfg.password.clone(),
                clock_off: 0,
                gen: 0,
                streams: Vec::new(),
                push_last: 0,
                push_n: 0,
                requests: 0,
                fault: None,
                hits: HashMap::new(),
            }),
            cfg,
            stop: AtomicBool::new(false),
            drop_gen: AtomicU64::new(0),
        });
        let sh2 = sh.clone();
        std::thread::Builder::new()
            .name("relay-mock-accept".into())
            .spawn(move || {
                while !sh2.stop.load(Ordering::SeqCst) {
                    match l.accept() {
                        Ok((s, _)) => {
                            // 리스너가 non-blocking이면 macOS·Windows는 받은 소켓도 그 상태를 물려받아
                            // 읽기가 WouldBlock으로 끝나 연결이 끊긴다(Linux는 안 그렇다). 막힘 모드로 되돌린다.
                            let _ = s.set_nonblocking(false);
                            let sh3 = sh2.clone();
                            let _ = std::thread::Builder::new()
                                .name("relay-mock-conn".into())
                                .spawn(move || {
                                    let _ = handle(&sh3, s);
                                });
                        }
                        Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                            std::thread::sleep(Duration::from_millis(10));
                        }
                        Err(_) => std::thread::sleep(Duration::from_millis(10)),
                    }
                }
            })?;
        Ok(MockServer { port, sh })
    }

    pub fn port(&self) -> u16 {
        self.port
    }

    pub fn url(&self) -> String {
        format!("http://127.0.0.1:{}", self.port)
    }

    pub fn stopped(&self) -> bool {
        self.sh.stop.load(Ordering::SeqCst)
    }

    /// 서버 시계를 `ms`만큼 앞으로.
    pub fn advance(&self, ms: u64) {
        self.sh.advance(ms);
    }

    pub fn server_now(&self) -> u64 {
        let st = lock(&self.sh.st);
        self.sh.now(&st)
    }

    /// 발급된 토큰을 모두 무효화한다. `new_password`가 있으면 비밀번호도 바꾼다.
    pub fn revoke(&self, new_password: Option<&str>) {
        self.sh.revoke(new_password);
    }

    /// 열린 SSE 연결을 모두 끊는다(서버가 닫음).
    pub fn drop_streams(&self) {
        self.sh.drop_streams();
    }

    pub fn dump(&self) -> Value {
        lock(&self.sh.st).db.clone()
    }

    pub fn get(&self, path: &str) -> Value {
        let st = lock(&self.sh.st);
        get_at(&st.db, &split_path(path)).clone()
    }

    /// 규칙 검사 없이 값을 쓴다(시험이 만료·잘못된 항목을 심을 때).
    pub fn put_raw(&self, path: &str, v: Value) {
        self.sh.put_raw(path, v);
    }

    /// 경로가 `prefix`로 시작하는 요청의 누적 횟수(시험용).
    pub fn hits(&self, prefix: &str) -> u64 {
        lock(&self.sh.st)
            .hits
            .iter()
            .filter(|(k, _)| k.starts_with(prefix))
            .map(|(_, v)| *v)
            .sum()
    }

    /// 시험용: 모든 서비스 요청을 고장 낸다(`/__mock/*` 제외). `Some(0)`은 연결 끊기, `Some(503)` 등은 그 상태.
    pub fn set_fault(&self, f: Option<u16>) {
        lock(&self.sh.st).fault = f;
    }

    /// 경로가 정확히 `path`인 요청의 누적 횟수(시험용, `.json` 포함 전체 경로).
    pub fn hits_exact(&self, path: &str) -> u64 {
        lock(&self.sh.st).hits.get(path).copied().unwrap_or(0)
    }

    pub fn request_count(&self) -> u64 {
        lock(&self.sh.st).requests
    }

    pub fn open_streams(&self) -> usize {
        let mut st = lock(&self.sh.st);
        st.streams
            .retain(|s| !s.tx.send(Ev::Patch("/".into(), Value::Null)).is_err());
        st.streams.len()
    }

    pub fn shutdown(&self) {
        self.sh.stop.store(true, Ordering::SeqCst);
        let mut st = lock(&self.sh.st);
        close_streams(&mut st, "");
    }
}

impl Drop for MockServer {
    fn drop(&mut self) {
        self.shutdown();
    }
}

fn lock<T>(m: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

fn close_streams(st: &mut St, why: &'static str) {
    for s in st.streams.drain(..) {
        let _ = s.tx.send(Ev::Close(why));
    }
}

// ───────────────────────── JSON 트리 ─────────────────────────

fn split_path(p: &str) -> Vec<String> {
    p.split('/')
        .filter(|s| !s.is_empty())
        .map(|s| s.to_string())
        .collect()
}

fn get_at<'a>(v: &'a Value, p: &[String]) -> &'a Value {
    static NULL: Value = Value::Null;
    let mut cur = v;
    for k in p {
        match cur {
            Value::Object(m) => match m.get(k) {
                Some(x) => cur = x,
                None => return &NULL,
            },
            _ => return &NULL,
        }
    }
    cur
}

/// `Null`을 쓰면 지우고 빈 부모 객체도 없앤다(RTDB는 빈 노드를 두지 않는다).
fn set_at(root: &mut Value, p: &[String], v: Value) {
    if p.is_empty() {
        *root = prune(v);
        return;
    }
    if !root.is_object() {
        if v.is_null() {
            return;
        }
        *root = json!({});
    }
    let m = root.as_object_mut().expect("object");
    if p.len() == 1 {
        let v = prune(v);
        if v.is_null() {
            m.remove(&p[0]);
        } else {
            m.insert(p[0].clone(), v);
        }
    } else {
        let mut child = m.remove(&p[0]).unwrap_or(Value::Null);
        set_at(&mut child, &p[1..], v);
        if !child.is_null() {
            m.insert(p[0].clone(), child);
        }
    }
    if m.is_empty() {
        *root = Value::Null;
    }
}

fn prune(v: Value) -> Value {
    match v {
        Value::Object(m) => {
            let m: serde_json::Map<String, Value> = m
                .into_iter()
                .map(|(k, v)| (k, prune(v)))
                .filter(|(_, v)| !v.is_null())
                .collect();
            if m.is_empty() {
                Value::Null
            } else {
                Value::Object(m)
            }
        }
        o => o,
    }
}

fn resolve_sv(v: Value, now: u64) -> Value {
    match v {
        Value::Object(m) => {
            if m.len() == 1 && m.get(".sv") == Some(&json!("timestamp")) {
                return json!(now);
            }
            Value::Object(
                m.into_iter()
                    .map(|(k, v)| (k, resolve_sv(v, now)))
                    .collect(),
            )
        }
        o => o,
    }
}

fn etag_of(v: &Value) -> String {
    if v.is_null() {
        return "null_etag".into();
    }
    use base64::{engine::general_purpose::STANDARD, Engine};
    use sha2::{Digest, Sha256};
    let h = Sha256::digest(v.to_string().as_bytes());
    STANDARD.encode(&h[..9])
}

// ───────────────────────── 규칙 흉내 ─────────────────────────

fn is_uuid(s: &str) -> bool {
    let p: Vec<&str> = s.split('-').collect();
    p.len() == 5
        && [8, 4, 4, 4, 12].iter().zip(&p).all(|(n, x)| {
            x.len() == *n
                && x.bytes()
                    .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
        })
}

fn is_push_key(s: &str) -> bool {
    s.len() == 20
        && s.starts_with('-')
        && s[1..]
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

fn is_ym(s: &str) -> bool {
    let b = s.as_bytes();
    s.len() == 7
        && b[4] == b'-'
        && b[..4].iter().all(|c| c.is_ascii_digit())
        && matches!(
            &s[5..],
            "01" | "02" | "03" | "04" | "05" | "06" | "07" | "08" | "09" | "10" | "11" | "12"
        )
}

fn month_index(ym: &str) -> Option<i64> {
    let y: i64 = ym.get(0..4)?.parse().ok()?;
    let m: i64 = ym.get(5..7)?.parse().ok()?;
    Some(y * 12 + m - 1)
}

fn ym_ok(ym: &str, now: u64) -> bool {
    if !is_ym(ym) {
        return false;
    }
    match (
        month_index(ym),
        month_index(&lb_core::usage::kst_month_key(now)),
    ) {
        (Some(a), Some(b)) => (a - b).abs() <= 1,
        _ => false,
    }
}

fn can_read(p: &[String], owner: bool) -> bool {
    if !owner {
        return false;
    }
    match p {
        [v1, d, id, leaf, ..] if v1 == "v1" && d == "devices" => {
            is_uuid(id) && matches!(leaf.as_str(), "presence" | "peers" | "inbox")
        }
        [v1, u, ym, ..] if v1 == "v1" && u == "usage" => is_ym(ym),
        _ => false,
    }
}

/// `p`에 `new`를 쓰는 것이 규칙을 만족하는지. `old`는 현재 DB 전체.
fn can_write(db: &Value, p: &[String], new: &Value, now: u64, owner: bool) -> bool {
    if !owner {
        return false;
    }
    match p {
        [v1, d, id, leaf, rest @ ..] if v1 == "v1" && d == "devices" && is_uuid(id) => {
            match leaf.as_str() {
                "presence" => {
                    let mut cur = get_at(db, &p[..4]).clone();
                    set_at(&mut cur, rest, new.clone());
                    cur.is_null() || valid_presence(&cur)
                }
                "peers" => true,
                "inbox" => {
                    let [key, sub @ ..] = rest else {
                        return false;
                    };
                    if !is_push_key(key) {
                        return false;
                    }
                    let old = get_at(db, &p[..5]);
                    if !(old.is_null() || (sub.is_empty() && new.is_null())) {
                        return false;
                    }
                    if sub.is_empty() && new.is_null() {
                        return true;
                    }
                    let mut cur = old.clone();
                    set_at(&mut cur, sub, new.clone());
                    cur.is_null() || valid_inbox_entry(&cur, now)
                }
                _ => false,
            }
        }
        [v1, u, ym, leaf, rest @ ..] if v1 == "v1" && u == "usage" && leaf == "small" => {
            if !ym_ok(ym, now) {
                return false;
            }
            let old = get_at(db, &p[..4]).clone();
            let mut cur = old.clone();
            set_at(&mut cur, rest, new.clone());
            cur.is_null() || valid_small(&old, &cur)
        }
        _ => false,
    }
}

fn valid_presence(v: &Value) -> bool {
    let Some(m) = v.as_object() else {
        return false;
    };
    if !(m.get("online").is_some_and(|x| x.is_boolean())
        && m.get("last_seen").is_some_and(|x| x.is_number()))
    {
        return false;
    }
    m.iter().all(|(k, v)| match k.as_str() {
        "online" | "last_seen" => true,
        "relay_uid" => v
            .as_str()
            .is_some_and(|s| !s.is_empty() && s.chars().count() <= rules::RELAY_UID_MAX_LEN),
        _ => false,
    })
}

fn valid_inbox_entry(v: &Value, now: u64) -> bool {
    let Some(m) = v.as_object() else {
        return false;
    };
    for k in ["from", "exp", "ke", "n", "ct"] {
        if !m.contains_key(k) {
            return false;
        }
    }
    m.iter().all(|(k, v)| match k.as_str() {
        "from" => v.as_str().is_some_and(is_uuid),
        "exp" => v
            .as_f64()
            .is_some_and(|e| e > 0.0 && e <= now as f64 + rules::EXP_MAX_AHEAD_MS as f64),
        "ke" => v
            .as_f64()
            .is_some_and(|k| k >= rules::KE_MIN as f64 && k <= rules::KE_MAX as f64),
        "n" => v
            .as_str()
            .is_some_and(|s| s.chars().count() == rules::N_LEN),
        "ct" => v
            .as_str()
            .is_some_and(|s| !s.is_empty() && s.chars().count() <= rules::CT_MAX_LEN),
        _ => false,
    })
}

fn valid_small(old: &Value, new: &Value) -> bool {
    let Some(m) = new.as_object() else {
        return false;
    };
    for (k, v) in m {
        let (max, step) = match k.as_str() {
            "msg_count" => (rules::SMALL_COUNT_MAX, rules::SMALL_COUNT_STEP_MAX),
            "bytes" => (rules::SMALL_BYTES_MAX, rules::SMALL_BYTES_STEP_MAX),
            _ => return false,
        };
        let Some(n) = v.as_f64() else {
            return false;
        };
        let before = old.get(k).and_then(|x| x.as_f64()).unwrap_or(0.0);
        if n < 0.0 || n > max as f64 || n - before > step as f64 {
            return false;
        }
    }
    true
}

// ───────────────────────── 토큰 ─────────────────────────

enum Auth {
    None,
    Bad(&'static str),
    Ok { uid: String, exp_ms: u64 },
}

fn make_id_token(sh: &Shared, st: &St, uid: &str) -> (String, u64) {
    let exp = sh.now(st) + sh.cfg.token_ttl_secs * 1000;
    (format!("mockid.{uid}.{exp}.{}", st.gen), exp)
}

fn check_token(sh: &Shared, st: &St, tok: Option<&str>) -> Auth {
    let Some(t) = tok.filter(|t| !t.is_empty()) else {
        return Auth::None;
    };
    let p: Vec<&str> = t.split('.').collect();
    if p.len() != 4 || p[0] != "mockid" {
        return Auth::Bad("Could not parse auth token.");
    }
    let (Ok(exp), Ok(gen)) = (p[2].parse::<u64>(), p[3].parse::<u64>()) else {
        return Auth::Bad("Could not parse auth token.");
    };
    if gen != st.gen || exp <= sh.now(st) {
        return Auth::Bad("Auth token is expired");
    }
    Auth::Ok {
        uid: p[1].to_string(),
        exp_ms: exp,
    }
}

// ───────────────────────── 푸시 키 ─────────────────────────

const PUSH_CHARS: &[u8; 64] = b"-0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ_abcdefghijklmnopqrstuvwxyz";

fn push_key(st: &mut St, now: u64) -> String {
    // 앞 8자는 시간, 이어서 3자 무작위 + 8자 카운터(같은 ms 안의 순서 보장). 합쳐서 19자.
    if now > st.push_last {
        st.push_last = now;
        st.push_n = 0;
    } else {
        st.push_n += 1;
    }
    let mut out = String::from("-");
    let mut ts = [0u8; 8];
    let mut x = st.push_last;
    for i in (0..8).rev() {
        ts[i] = PUSH_CHARS[(x % 64) as usize];
        x /= 64;
    }
    out.extend(ts.iter().map(|b| *b as char));
    let mut rnd = [0u8; 3];
    let _ = getrandom::getrandom(&mut rnd);
    out.extend(rnd.iter().map(|b| PUSH_CHARS[(*b % 64) as usize] as char));
    let mut cnt = [0u8; 8];
    let mut n = st.push_n;
    for i in (0..8).rev() {
        cnt[i] = PUSH_CHARS[(n % 64) as usize];
        n /= 64;
    }
    out.extend(cnt.iter().map(|b| *b as char));
    out
}

// ───────────────────────── 알림(SSE) ─────────────────────────

/// `w`에 쓴 뒤 구독 중인 스트림에 알린다.
fn notify(st: &mut St, w: &[String]) {
    let db = st.db.clone();
    st.streams.retain(|s| {
        let p = &s.path;
        let ev = if w.len() >= p.len() && w[..p.len()] == p[..] {
            let rel = &w[p.len()..];
            let path = format!("/{}", rel.join("/"));
            Some(Ev::Put(path, get_at(&db, w).clone()))
        } else if p.len() > w.len() && p[..w.len()] == w[..] {
            Some(Ev::Put("/".into(), get_at(&db, p).clone()))
        } else {
            None
        };
        match ev {
            Some(e) => s.tx.send(e).is_ok(),
            None => true,
        }
    });
}

// ───────────────────────── HTTP ─────────────────────────

struct Req {
    method: String,
    path: String,
    query: HashMap<String, String>,
    headers: HashMap<String, String>,
    body: Vec<u8>,
}

fn pct_decode(s: &str) -> String {
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%' && i + 2 < b.len() {
            if let Ok(v) = u8::from_str_radix(&s[i + 1..i + 3], 16) {
                out.push(v);
                i += 3;
                continue;
            }
        }
        out.push(if b[i] == b'+' { b' ' } else { b[i] });
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn read_req(s: &TcpStream) -> std::io::Result<Option<Req>> {
    s.set_read_timeout(Some(Duration::from_secs(10)))?;
    let mut r = BufReader::new(s.try_clone()?);
    let mut line = String::new();
    if r.read_line(&mut line)? == 0 {
        return Ok(None);
    }
    let mut parts = line.split_whitespace();
    let method = parts.next().unwrap_or("").to_string();
    let target = parts.next().unwrap_or("/").to_string();
    let mut headers = HashMap::new();
    loop {
        let mut h = String::new();
        if r.read_line(&mut h)? == 0 {
            break;
        }
        let h = h.trim_end();
        if h.is_empty() {
            break;
        }
        if let Some((k, v)) = h.split_once(':') {
            headers.insert(k.trim().to_ascii_lowercase(), v.trim().to_string());
        }
    }
    let len: usize = headers
        .get("content-length")
        .and_then(|v| v.parse().ok())
        .unwrap_or(0)
        .min(4 << 20);
    let mut body = vec![0u8; len];
    r.read_exact(&mut body)?;
    let (path, q) = target.split_once('?').unwrap_or((&target, ""));
    let query = q
        .split('&')
        .filter(|x| !x.is_empty())
        .map(|kv| {
            let (k, v) = kv.split_once('=').unwrap_or((kv, ""));
            (pct_decode(k), pct_decode(v))
        })
        .collect();
    Ok(Some(Req {
        method,
        path: pct_decode(path),
        query,
        headers,
        body,
    }))
}

struct Resp {
    status: u16,
    body: String,
    headers: Vec<(String, String)>,
}

fn reason(c: u16) -> &'static str {
    match c {
        200 => "OK",
        204 => "No Content",
        400 => "Bad Request",
        401 => "Unauthorized",
        404 => "Not Found",
        412 => "Precondition Failed",
        _ => "Error",
    }
}

fn http_date(ms: u64) -> String {
    let secs = ms / 1000;
    let days = (secs / 86400) as i64;
    let rem = secs % 86400;
    let wd = ["Thu", "Fri", "Sat", "Sun", "Mon", "Tue", "Wed"][(days % 7) as usize];
    // civil_from_days
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z.rem_euclid(146_097);
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = if m <= 2 { y + 1 } else { y };
    let mon = [
        "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
    ][(m - 1) as usize];
    format!(
        "{wd}, {d:02} {mon} {y} {:02}:{:02}:{:02} GMT",
        rem / 3600,
        rem % 3600 / 60,
        rem % 60
    )
}

fn write_resp(s: &mut TcpStream, r: Resp, date: &str) -> std::io::Result<()> {
    let mut h = format!(
        "HTTP/1.1 {} {}\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: {}\r\nConnection: close\r\nDate: {}\r\n",
        r.status,
        reason(r.status),
        r.body.len(),
        date
    );
    for (k, v) in &r.headers {
        h.push_str(&format!("{k}: {v}\r\n"));
    }
    h.push_str("\r\n");
    s.write_all(h.as_bytes())?;
    s.write_all(r.body.as_bytes())?;
    s.flush()
}

fn jr(status: u16, v: Value) -> Resp {
    Resp {
        status,
        body: v.to_string(),
        headers: Vec::new(),
    }
}

fn denied() -> Resp {
    jr(401, json!({"error": "Permission denied"}))
}

fn handle(sh: &Arc<Shared>, mut s: TcpStream) -> std::io::Result<()> {
    let Some(req) = read_req(&s)? else {
        return Ok(());
    };
    let date = {
        let mut st = lock(&sh.st);
        st.requests += 1;
        *st.hits.entry(req.path.clone()).or_insert(0) += 1;
        http_date(sh.now(&st))
    };
    let p = req.path.clone();
    if p.starts_with("/__mock/") {
        let peer_ok = s.peer_addr().map(|a| a.ip().is_loopback()).unwrap_or(false);
        let r = if peer_ok { control(sh, &req) } else { denied() };
        return write_resp(&mut s, r, &date);
    }
    let fault = lock(&sh.st).fault;
    if let Some(code) = fault {
        if code == 0 {
            let _ = s.shutdown(Shutdown::Both);
            return Ok(());
        }
        return write_resp(&mut s, jr(code, json!({"error": "fault"})), &date);
    }
    if p == "/v1/accounts:signInWithPassword" {
        return write_resp(&mut s, sign_in(sh, &req), &date);
    }
    if p == "/v1/token" {
        return write_resp(&mut s, refresh(sh, &req), &date);
    }
    if let Some(dbp) = p.strip_suffix(".json") {
        return db_request(sh, s, &req, dbp, &date);
    }
    write_resp(&mut s, jr(404, json!({"error": "Not found"})), &date)
}

fn control(sh: &Arc<Shared>, req: &Req) -> Resp {
    match req.path.as_str() {
        "/__mock/advance" => {
            sh.advance(
                req.query
                    .get("ms")
                    .and_then(|v| v.parse().ok())
                    .unwrap_or(0),
            );
            jr(200, json!({"ok": true}))
        }
        "/__mock/revoke" => {
            sh.revoke(req.query.get("password").map(|s| s.as_str()));
            jr(200, json!({"ok": true}))
        }
        "/__mock/drop_streams" => {
            sh.drop_streams();
            jr(200, json!({"ok": true}))
        }
        "/__mock/dump" => jr(200, lock(&sh.st).db.clone()),
        "/__mock/put" => {
            let v: Value = serde_json::from_slice(&req.body).unwrap_or(Value::Null);
            sh.put_raw(req.query.get("path").map(|s| s.as_str()).unwrap_or("/"), v);
            jr(200, json!({"ok": true}))
        }
        "/__mock/quit" => {
            sh.stop.store(true, Ordering::SeqCst);
            jr(200, json!({"ok": true}))
        }
        _ => jr(404, json!({"error": "Not found"})),
    }
}

fn auth_err(code: u16, msg: &str) -> Resp {
    jr(
        400,
        json!({"error": {"code": code, "message": msg, "errors": [{"message": msg, "domain": "global", "reason": "invalid"}]}}),
    )
}

fn sign_in(sh: &Arc<Shared>, req: &Req) -> Resp {
    if req.query.get("key") != Some(&sh.cfg.api_key) {
        return jr(
            400,
            json!({"error": {"code": 400, "message": "API key not valid. Please pass a valid API key.", "status": "INVALID_ARGUMENT"}}),
        );
    }
    let v: Value = serde_json::from_slice(&req.body).unwrap_or(Value::Null);
    let email = v.get("email").and_then(|x| x.as_str()).unwrap_or("");
    let pw = v.get("password").and_then(|x| x.as_str()).unwrap_or("");
    if pw.is_empty() {
        return auth_err(400, "MISSING_PASSWORD");
    }
    if !email.eq_ignore_ascii_case(&sh.cfg.email) {
        return auth_err(400, "EMAIL_NOT_FOUND");
    }
    let st = lock(&sh.st);
    if pw != st.password {
        return auth_err(
            400,
            if sh.cfg.legacy_errors {
                "INVALID_PASSWORD"
            } else {
                "INVALID_LOGIN_CREDENTIALS"
            },
        );
    }
    let uid = sh.cfg.login_uid.as_deref().unwrap_or(&sh.cfg.uid);
    let (tok, _) = make_id_token(sh, &st, uid);
    jr(
        200,
        json!({"kind": "identitytoolkit#VerifyPasswordResponse", "idToken": tok,
               "refreshToken": format!("mockrt.{}.{}", uid, st.gen), "expiresIn": sh.cfg.token_ttl_secs.to_string(),
               "localId": uid, "email": sh.cfg.email, "registered": true}),
    )
}

fn refresh(sh: &Arc<Shared>, req: &Req) -> Resp {
    if req.query.get("key") != Some(&sh.cfg.api_key) {
        return jr(
            400,
            json!({"error": {"code": 400, "message": "API key not valid. Please pass a valid API key.", "status": "INVALID_ARGUMENT"}}),
        );
    }
    let form: HashMap<String, String> = String::from_utf8_lossy(&req.body)
        .split('&')
        .filter_map(|kv| kv.split_once('='))
        .map(|(k, v)| (pct_decode(k), pct_decode(v)))
        .collect();
    if form.get("grant_type").map(|s| s.as_str()) != Some("refresh_token") {
        return auth_err(400, "INVALID_GRANT_TYPE");
    }
    let st = lock(&sh.st);
    let rt = form.get("refresh_token").cloned().unwrap_or_default();
    let p: Vec<&str> = rt.split('.').collect();
    if p.len() != 3 || p[0] != "mockrt" {
        return auth_err(400, "INVALID_REFRESH_TOKEN");
    }
    if p[2].parse::<u64>().ok() != Some(st.gen) {
        return auth_err(400, "TOKEN_EXPIRED");
    }
    let (tok, _) = make_id_token(sh, &st, p[1]);
    let new_rt = format!("mockrt.{}.{}", p[1], st.gen);
    jr(
        200,
        json!({"access_token": tok, "id_token": tok, "expires_in": sh.cfg.token_ttl_secs.to_string(), "token_type": "Bearer",
               "refresh_token": new_rt, "user_id": p[1], "project_id": "mock"}),
    )
}

fn db_request(
    sh: &Arc<Shared>,
    mut s: TcpStream,
    req: &Req,
    dbp: &str,
    date: &str,
) -> std::io::Result<()> {
    let path = split_path(dbp);
    let tok = req.query.get("auth").cloned().or_else(|| {
        req.headers
            .get("authorization")
            .and_then(|h| h.strip_prefix("Bearer "))
            .map(|s| s.to_string())
    });
    let wants_stream = req
        .headers
        .get("accept")
        .is_some_and(|a| a.contains("text/event-stream"));
    let silent = req.query.get("print").is_some_and(|v| v == "silent");
    let want_etag = req
        .headers
        .get("x-firebase-etag")
        .is_some_and(|v| v.eq_ignore_ascii_case("true"));
    let if_match = req.headers.get("if-match").cloned();

    let mut st = lock(&sh.st);
    let now = sh.now(&st);
    let (owner, exp_ms) = match check_token(sh, &st, tok.as_deref()) {
        Auth::Bad(m) => {
            drop(st);
            return write_resp(&mut s, jr(401, json!({ "error": m })), date);
        }
        Auth::None => (false, 0),
        Auth::Ok { uid, exp_ms } => (uid == sh.cfg.uid, exp_ms),
    };
    match req.method.as_str() {
        "GET" => {
            if !can_read(&path, owner) {
                if wants_stream && owner {
                    // 규칙이 막은 구독은 cancel 이벤트를 받는다.
                    drop(st);
                    write_stream_head(&mut s)?;
                    chunk(&mut s, "event: cancel\ndata: null\n\n")?;
                    let _ = s.write_all(b"0\r\n\r\n");
                    return Ok(());
                }
                drop(st);
                return write_resp(&mut s, denied(), date);
            }
            if wants_stream {
                let (tx, rx) = channel();
                let first = get_at(&st.db, &path).clone();
                st.streams.push(Stream {
                    path: path.clone(),
                    tx,
                });
                let keep = Duration::from_millis(sh.cfg.keepalive_ms.max(10));
                let drop_gen = sh.drop_gen.load(Ordering::SeqCst);
                drop(st);
                return stream_loop(sh, s, rx, first, keep, exp_ms, drop_gen);
            }
            let mut v = get_at(&st.db, &path).clone();
            if req.query.get("shallow").is_some_and(|x| x == "true") {
                if let Some(m) = v.as_object() {
                    v = Value::Object(m.keys().map(|k| (k.clone(), Value::Bool(true))).collect());
                }
            }
            let mut r = jr(200, v.clone());
            if want_etag {
                r.headers.push(("ETag".into(), etag_of(&v)));
            }
            drop(st);
            write_resp(&mut s, r, date)
        }
        "PUT" | "PATCH" | "POST" | "DELETE" => {
            let body: Value = if req.method == "DELETE" {
                Value::Null
            } else {
                match serde_json::from_slice(&req.body) {
                    Ok(v) => v,
                    Err(_) => {
                        drop(st);
                        return write_resp(
                            &mut s,
                            jr(
                                400,
                                json!({"error": "Invalid data; couldn't parse JSON object, array, or value."}),
                            ),
                            date,
                        );
                    }
                }
            };
            let body = resolve_sv(body, now);
            let mut writes: Vec<(Vec<String>, Value)> = Vec::new();
            let mut reply = body.clone();
            match req.method.as_str() {
                "PUT" | "DELETE" => writes.push((path.clone(), body.clone())),
                "POST" => {
                    let key = push_key(&mut st, now);
                    let mut p = path.clone();
                    p.push(key.clone());
                    writes.push((p, body.clone()));
                    reply = json!({ "name": key });
                }
                _ => {
                    let Some(m) = body.as_object() else {
                        drop(st);
                        return write_resp(
                            &mut s,
                            jr(400, json!({"error": "PATCH needs an object"})),
                            date,
                        );
                    };
                    for (k, v) in m {
                        let mut p = path.clone();
                        p.extend(split_path(k));
                        writes.push((p, v.clone()));
                    }
                }
            }
            if let Some(im) = &if_match {
                let cur = get_at(&st.db, &path).clone();
                if etag_of(&cur) != *im {
                    let mut r = jr(412, cur.clone());
                    r.headers.push(("ETag".into(), etag_of(&cur)));
                    drop(st);
                    return write_resp(&mut s, r, date);
                }
            }
            // 모두 통과해야 하나도 안 쓴 것과 같은 효과(원자적).
            let mut trial = st.db.clone();
            for (p, v) in &writes {
                if !can_write(&trial, p, v, now, owner) {
                    drop(st);
                    return write_resp(&mut s, denied(), date);
                }
                set_at(&mut trial, p, v.clone());
            }
            for (p, v) in writes {
                set_at(&mut st.db, &p, v);
                notify(&mut st, &p);
            }
            let r = if silent {
                Resp {
                    status: 204,
                    body: String::new(),
                    headers: Vec::new(),
                }
            } else {
                let mut r = jr(200, reply);
                if want_etag || if_match.is_some() {
                    r.headers
                        .push(("ETag".into(), etag_of(get_at(&st.db, &path))));
                }
                r
            };
            drop(st);
            write_resp(&mut s, r, date)
        }
        _ => {
            drop(st);
            write_resp(
                &mut s,
                jr(400, json!({"error": "Unsupported method"})),
                date,
            )
        }
    }
}

fn write_stream_head(s: &mut TcpStream) -> std::io::Result<()> {
    s.write_all(
        b"HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-cache\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n",
    )?;
    s.flush()
}

fn chunk(s: &mut TcpStream, text: &str) -> std::io::Result<()> {
    s.write_all(format!("{:x}\r\n{}\r\n", text.len(), text).as_bytes())?;
    s.flush()
}

fn sse(name: &str, data: &Value) -> String {
    format!("event: {name}\ndata: {data}\n\n")
}

fn stream_loop(
    sh: &Arc<Shared>,
    mut s: TcpStream,
    rx: std::sync::mpsc::Receiver<Ev>,
    first: Value,
    keep: Duration,
    token_exp_ms: u64,
    drop_gen: u64,
) -> std::io::Result<()> {
    write_stream_head(&mut s)?;
    chunk(&mut s, &sse("put", &json!({"path": "/", "data": first})))?;
    let mut last = std::time::Instant::now();
    loop {
        if sh.stop.load(Ordering::SeqCst) || sh.drop_gen.load(Ordering::SeqCst) != drop_gen {
            let _ = s.shutdown(Shutdown::Both);
            return Ok(());
        }
        {
            let st = lock(&sh.st);
            if token_exp_ms != 0 && sh.now(&st) >= token_exp_ms {
                drop(st);
                chunk(
                    &mut s,
                    &sse("auth_revoked", &json!("credential is no longer valid")),
                )?;
                let _ = s.write_all(b"0\r\n\r\n");
                return Ok(());
            }
        }
        let wait = keep
            .saturating_sub(last.elapsed())
            .min(Duration::from_millis(100));
        match rx.recv_timeout(wait) {
            Ok(Ev::Put(path, data)) => {
                chunk(&mut s, &sse("put", &json!({"path": path, "data": data})))?;
                last = std::time::Instant::now();
            }
            Ok(Ev::Patch(path, data)) => {
                // 연결 확인용 신호(데이터 없음)는 아무것도 보내지 않는다.
                if !data.is_null() {
                    chunk(&mut s, &sse("patch", &json!({"path": path, "data": data})))?;
                    last = std::time::Instant::now();
                }
            }
            Ok(Ev::Close(why)) => {
                if why == "auth_revoked" {
                    chunk(
                        &mut s,
                        &sse("auth_revoked", &json!("credential is no longer valid")),
                    )?;
                    let _ = s.write_all(b"0\r\n\r\n");
                } else {
                    let _ = s.shutdown(Shutdown::Both);
                }
                return Ok(());
            }
            Err(RecvTimeoutError::Timeout) => {
                if last.elapsed() >= keep {
                    chunk(&mut s, &sse("keep-alive", &Value::Null))?;
                    last = std::time::Instant::now();
                }
            }
            Err(RecvTimeoutError::Disconnected) => return Ok(()),
        }
    }
}
