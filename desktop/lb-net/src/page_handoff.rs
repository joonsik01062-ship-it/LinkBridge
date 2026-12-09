//! 웹 페이지 넘기기(PAGE_HANDOFF 0x0302) 받는 쪽(폰 -> 노트북). 직접(lb/1)과 중계 양쪽이 같은
//! [`PageHandoffService`]를 `FrameHandler`로 쓴다.
//!
//! 정책(STATE 10차 결정):
//! * 같은 `handoff_id`는 한 번만 처리한다(다시 오면 이전 ACK를 되풀이한다).
//! * 60초 안에 같은 URL이 다시 오면 한 번으로 친다.
//! * 검증 실패(스킴·길이·제어 문자·`user:pass@` 등)는 ACK `shown=false`만 보내고 열지 않는다.
//! * 신뢰 목록(호스트 소문자·`www.` 제거 키)에 있으면 바로 연다. 없으면 확인 대기(최대 10개)로 두고
//!   화면에서 [이번만 열기]/[이 사이트는 항상 열기]/[열지 않기]를 받는다. 대기는 앱이 꺼지면 사라진다.
//! * 열기 직후 ACK `shown=true`.
//!
//! **URL 검증 위치**: 공용 규칙은 core의 `page_handoff::validate_url`이 맡을 예정이다. 아직 없어
//! 같은 이름·비슷한 시그니처의 [`validate_url`]을 여기 임시로 둔다. core가 생기면 이 함수 본문만
//! core 호출로 바꾸면 된다(호출부는 이 함수만 쓴다).
use crate::link::FrameHandler;
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::{HashMap, VecDeque};
use std::path::PathBuf;
use std::sync::{Arc, Mutex, MutexGuard};

/// URL 최대 길이(바이트, 규격 PAGE_HANDOFF).
pub const URL_MAX: usize = 4096;
/// 확인 대기 상한(넘으면 오래된 것부터 버린다).
pub const PENDING_MAX: usize = 10;
/// 화면에 보이는 "최근 받은 주소" 개수.
pub const RECENT_MAX: usize = 5;
/// 같은 URL을 한 번으로 치는 시간.
pub const URL_DEDUP_MS: u64 = 60_000;
/// 신뢰 사이트 상한.
pub const TRUST_MAX: usize = 500;
const SEEN_MAX: usize = 256;
const RATE_WINDOW_MS: u64 = 60_000;
const RATE_MAX: usize = 60;
const TITLE_MAX_CHARS: usize = 300;
const APP_MAX_CHARS: usize = 100;

// ───────────────────────── URL 검증 ─────────────────────────

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum UrlReject {
    Empty,
    TooLong,
    Scheme,
    Control,
    UserInfo,
    NoHost,
    BadHost,
}

/// 검증을 통과한 주소. `trust_key`는 신뢰 목록 키(호스트 소문자, 끝 점 없음, `www.` 없음).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ValidUrl {
    pub url: String,
    pub trust_key: String,
}

fn is_hidden_char(c: char) -> bool {
    c.is_control()
        || c.is_whitespace()
        || matches!(c,
            '\u{200B}'..='\u{200F}' | '\u{202A}'..='\u{202E}' | '\u{2066}'..='\u{2069}'
            | '\u{FEFF}' | '\u{2028}' | '\u{2029}' | '\u{00AD}')
}

/// 신뢰 목록 키로 만든다: 소문자, 끝 점 제거, 앞의 `www.` 제거.
pub fn trust_key(host: &str) -> String {
    let h = host.to_lowercase();
    let h = h.trim_end_matches('.');
    let h = match h.strip_prefix("www.") {
        Some(rest) if !rest.is_empty() => rest,
        _ => h,
    };
    h.to_string()
}

/// http/https 주소만 통과시킨다. (core `page_handoff::validate_url`이 생기면 본문을 그쪽으로 바꾼다.)
pub fn validate_url(url: &str) -> Result<ValidUrl, UrlReject> {
    if url.is_empty() {
        return Err(UrlReject::Empty);
    }
    if url.len() > URL_MAX {
        return Err(UrlReject::TooLong);
    }
    if url.chars().any(is_hidden_char) || url.contains('\\') {
        return Err(UrlReject::Control);
    }
    let lower_prefix: String = url.chars().take(8).collect::<String>().to_ascii_lowercase();
    let rest = if lower_prefix.starts_with("https://") {
        &url[8..]
    } else if lower_prefix.starts_with("http://") {
        &url[7..]
    } else {
        return Err(UrlReject::Scheme);
    };
    let end = rest.find(['/', '?', '#']).unwrap_or(rest.len());
    let authority = &rest[..end];
    if authority.contains('@') {
        return Err(UrlReject::UserInfo);
    }
    let (host, port) = if let Some(after) = authority.strip_prefix('[') {
        let Some(close) = after.find(']') else {
            return Err(UrlReject::BadHost);
        };
        let inner = &after[..close];
        if inner.is_empty()
            || !inner
                .chars()
                .all(|c| c.is_ascii_hexdigit() || c == ':' || c == '.')
        {
            return Err(UrlReject::BadHost);
        }
        let tail = &after[close + 1..];
        let port = match tail {
            "" => None,
            t => Some(t.strip_prefix(':').ok_or(UrlReject::BadHost)?),
        };
        (format!("[{inner}]"), port)
    } else {
        match authority.rsplit_once(':') {
            Some((h, p)) => (h.to_string(), Some(p)),
            None => (authority.to_string(), None),
        }
    };
    if let Some(p) = port {
        if !p.is_empty() && (p.len() > 5 || !p.chars().all(|c| c.is_ascii_digit())) {
            return Err(UrlReject::BadHost);
        }
        if p.parse::<u32>().is_ok_and(|n| n > 65_535) {
            return Err(UrlReject::BadHost);
        }
    }
    if host.is_empty() || host == "." {
        return Err(UrlReject::NoHost);
    }
    if !host.starts_with('[')
        && !host
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '.' | '_') || !c.is_ascii())
    {
        return Err(UrlReject::BadHost);
    }
    let key = trust_key(&host);
    if key.is_empty() {
        return Err(UrlReject::NoHost);
    }
    Ok(ValidUrl {
        url: url.to_string(),
        trust_key: key,
    })
}

// ───────────────────────── 브라우저 열기 ─────────────────────────

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum OsKind {
    Windows,
    Mac,
    Linux,
}

pub fn current_os() -> OsKind {
    if cfg!(target_os = "windows") {
        OsKind::Windows
    } else if cfg!(target_os = "macos") {
        OsKind::Mac
    } else {
        OsKind::Linux
    }
}

/// 기본 브라우저를 여는 명령(프로그램, 인자). 셸을 거치지 않으므로 URL은 인자 하나로만 넘어간다.
/// Windows는 `cmd /c start`를 쓰지 않는다(`&`·`^`를 해석한다).
pub fn open_command(os: OsKind, url: &str) -> (&'static str, Vec<String>) {
    match os {
        OsKind::Windows => (
            "rundll32",
            vec!["url.dll,FileProtocolHandler".into(), url.into()],
        ),
        OsKind::Mac => ("open", vec![url.into()]),
        OsKind::Linux => ("xdg-open", vec![url.into()]),
    }
}

/// 브라우저 열기. 시험은 가짜를 넣는다.
pub trait Opener: Send + Sync {
    fn open(&self, url: &str) -> Result<(), String>;
}

/// OS 기본 브라우저로 연다(`std::process::Command`, 새 의존성 없음).
pub struct SystemOpener;

impl Opener for SystemOpener {
    fn open(&self, url: &str) -> Result<(), String> {
        // 마지막 방어선: 어떤 경로로 와도 검증을 통과한 http/https만 연다.
        validate_url(url).map_err(|_| "열 수 없는 주소예요.".to_string())?;
        let (prog, args) = open_command(current_os(), url);
        let mut child = std::process::Command::new(prog)
            .args(&args)
            .stdin(std::process::Stdio::null())
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null())
            .spawn()
            .map_err(|_| "기본 브라우저를 열지 못했어요.".to_string())?;
        // 좀비 프로세스가 남지 않게 기다리는 일은 따로 맡긴다(브라우저가 오래 걸려도 막히지 않는다).
        let _ = std::thread::Builder::new()
            .name("lb-open-wait".into())
            .spawn(move || {
                let _ = child.wait();
            });
        Ok(())
    }
}

/// 받은 결과를 보낸 기기에 돌려준다(PAGE_HANDOFF_ACK). 직접이면 직접으로, 아니면 중계로 보낸다.
pub trait AckSink: Send + Sync {
    fn send_ack(&self, device_id: &str, handoff_id: &str, shown: bool);
}

/// 에포크 밀리초 시계.
pub trait NowMs: Send + Sync {
    fn now_ms(&self) -> u64;
}

pub struct SystemNow;

impl NowMs for SystemNow {
    fn now_ms(&self) -> u64 {
        lb_core::clock::Clock::now_ms(&lb_core::clock::SystemClock)
    }
}

/// PAGE_HANDOFF_ACK 메시지 본문.
pub fn ack_message(handoff_id: &str, shown: bool) -> Message {
    Message::Other(
        MsgType::PageHandoffAck,
        json!({"handoff_id": handoff_id, "shown": shown}),
    )
}

// ───────────────────────── 화면용 값 ─────────────────────────

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
pub struct PendingView {
    pub id: u64,
    pub host: String,
    pub url: String,
    pub title: Option<String>,
    pub app: Option<String>,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
pub struct RecentView {
    pub host: String,
    pub url: String,
    /// opened | waiting | declined | failed
    pub status: String,
    pub at: u64,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
pub struct HandoffState {
    pub enabled: bool,
    pub trusted: Vec<String>,
    pub pending: Vec<PendingView>,
    pub recent: Vec<RecentView>,
    /// 신뢰 목록 파일을 저장하지 못했다(이번 실행에서만 유효).
    pub save_error: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Decision {
    OpenOnce,
    OpenAlways,
    Dismiss,
}

// ───────────────────────── 서비스 ─────────────────────────

#[derive(Serialize, Deserialize)]
struct Persist {
    #[serde(default = "yes")]
    enabled: bool,
    #[serde(default)]
    trusted: Vec<String>,
}

fn yes() -> bool {
    true
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Status {
    Opened,
    Waiting,
    Declined,
    Failed,
}

impl Status {
    fn text(self) -> &'static str {
        match self {
            Status::Opened => "opened",
            Status::Waiting => "waiting",
            Status::Declined => "declined",
            Status::Failed => "failed",
        }
    }
}

struct Item {
    local_id: u64,
    device_id: String,
    handoff_id: String,
    url: String,
    host: String,
    title: Option<String>,
    app: Option<String>,
    status: Status,
    at: u64,
}

struct State {
    enabled: bool,
    trusted: Vec<String>,
    seen: HashMap<String, Option<bool>>,
    seen_order: VecDeque<String>,
    /// URL -> (처음 도착한 시각, 그 항목의 local_id)
    urls: HashMap<String, (u64, u64)>,
    /// 최근 항목(최신이 뒤). 확인 대기도 여기 있다.
    items: VecDeque<Item>,
    rate: VecDeque<u64>,
    next_id: u64,
    save_error: bool,
}

enum Act {
    Ack(String, String, bool),
    Open {
        device_id: String,
        handoff_id: String,
        local_id: u64,
        url: String,
    },
}

pub struct PageHandoffService {
    path: Option<PathBuf>,
    opener: Arc<dyn Opener>,
    sink: Arc<dyn AckSink>,
    now: Arc<dyn NowMs>,
    st: Mutex<State>,
    /// 확인 대기가 새로 생겼을 때 부른다(트레이에 숨은 창을 보여 주는 용도).
    notify: Mutex<Option<Arc<dyn Fn() + Send + Sync>>>,
}

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

fn clean_text(s: &str, max_chars: usize) -> String {
    s.chars()
        .filter(|c| *c == ' ' || !is_hidden_char(*c))
        .take(max_chars)
        .collect::<String>()
        .trim()
        .to_string()
}

impl PageHandoffService {
    /// `path`는 설정·신뢰 목록 파일(JSON). 없거나 손상됐으면 기본값(켜짐, 신뢰 없음)으로 시작한다.
    pub fn new(
        path: Option<PathBuf>,
        opener: Arc<dyn Opener>,
        sink: Arc<dyn AckSink>,
        now: Arc<dyn NowMs>,
    ) -> Self {
        let p: Persist = path
            .as_ref()
            .and_then(|p| std::fs::read(p).ok())
            .and_then(|b| serde_json::from_slice(&b).ok())
            .unwrap_or(Persist {
                enabled: true,
                trusted: Vec::new(),
            });
        let mut trusted: Vec<String> = Vec::new();
        for t in p.trusted {
            let k = trust_key(&t);
            if !k.is_empty() && !trusted.contains(&k) && trusted.len() < TRUST_MAX {
                trusted.push(k);
            }
        }
        PageHandoffService {
            path,
            opener,
            sink,
            now,
            notify: Mutex::new(None),
            st: Mutex::new(State {
                enabled: p.enabled,
                trusted,
                seen: HashMap::new(),
                seen_order: VecDeque::new(),
                urls: HashMap::new(),
                items: VecDeque::new(),
                rate: VecDeque::new(),
                next_id: 1,
                save_error: false,
            }),
        }
    }

    pub fn set_notifier(&self, f: Option<Arc<dyn Fn() + Send + Sync>>) {
        *lock(&self.notify) = f;
    }

    fn save(&self, st: &mut State) {
        let Some(p) = &self.path else {
            return;
        };
        let body = serde_json::to_vec_pretty(&Persist {
            enabled: st.enabled,
            trusted: st.trusted.clone(),
        });
        let ok = body.is_ok_and(|b| {
            let tmp = p.with_extension("json.tmp");
            std::fs::write(&tmp, b).is_ok() && std::fs::rename(&tmp, p).is_ok()
        });
        st.save_error = !ok;
    }

    pub fn state(&self) -> HandoffState {
        let st = lock(&self.st);
        let mut recent: Vec<RecentView> = st
            .items
            .iter()
            .rev()
            .take(RECENT_MAX)
            .map(|i| RecentView {
                host: i.host.clone(),
                url: i.url.clone(),
                status: i.status.text().into(),
                at: i.at,
            })
            .collect();
        recent.truncate(RECENT_MAX);
        HandoffState {
            enabled: st.enabled,
            trusted: st.trusted.clone(),
            pending: st
                .items
                .iter()
                .rev()
                .filter(|i| i.status == Status::Waiting)
                .map(|i| PendingView {
                    id: i.local_id,
                    host: i.host.clone(),
                    url: i.url.clone(),
                    title: i.title.clone(),
                    app: i.app.clone(),
                })
                .collect(),
            recent,
            save_error: st.save_error,
        }
    }

    /// 기능 켜기/끄기. 끄면 확인 대기는 모두 "열지 않음"으로 닫고 보낸 기기에 알린다.
    pub fn set_enabled(&self, on: bool) {
        let mut acks = Vec::new();
        {
            let mut st = lock(&self.st);
            st.enabled = on;
            if !on {
                let ids: Vec<u64> = st
                    .items
                    .iter()
                    .filter(|i| i.status == Status::Waiting)
                    .map(|i| i.local_id)
                    .collect();
                for id in ids {
                    if let Some(a) = Self::close_item(&mut st, id, Status::Declined) {
                        acks.push(a);
                    }
                }
            }
            self.save(&mut st);
        }
        self.run(acks);
    }

    /// 신뢰 목록에 넣는다(시험·명령줄 도구용. 화면은 [이 사이트는 항상 열기]를 쓴다). 새로 넣었으면 true.
    pub fn trust(&self, host: &str) -> bool {
        let key = trust_key(host);
        let mut st = lock(&self.st);
        if key.is_empty() || st.trusted.contains(&key) || st.trusted.len() >= TRUST_MAX {
            return false;
        }
        st.trusted.push(key);
        self.save(&mut st);
        true
    }

    /// 신뢰 목록에서 지운다(키는 [`trust_key`]로 다듬는다). 지웠으면 true.
    pub fn untrust(&self, host: &str) -> bool {
        let key = trust_key(host);
        let mut st = lock(&self.st);
        let before = st.trusted.len();
        st.trusted.retain(|t| *t != key);
        let removed = st.trusted.len() != before;
        if removed {
            self.save(&mut st);
        }
        removed
    }

    /// 확인 대기 항목을 처리한다(화면 버튼).
    pub fn decide(&self, local_id: u64, d: Decision) -> Result<(), String> {
        let (device_id, handoff_id, url) = {
            let mut st = lock(&self.st);
            let Some(i) = st
                .items
                .iter()
                .find(|i| i.local_id == local_id && i.status == Status::Waiting)
            else {
                return Err("이미 처리됐거나 사라진 항목이에요.".into());
            };
            let info = (i.device_id.clone(), i.handoff_id.clone(), i.url.clone());
            let host = i.host.clone();
            match d {
                Decision::Dismiss => {
                    let a = Self::close_item(&mut st, local_id, Status::Declined);
                    drop(st);
                    self.run(a.into_iter().collect());
                    return Ok(());
                }
                Decision::OpenAlways => {
                    if !st.trusted.contains(&host) && st.trusted.len() < TRUST_MAX {
                        st.trusted.push(host);
                        self.save(&mut st);
                    }
                }
                Decision::OpenOnce => {}
            }
            info
        };
        let r = self.opener.open(&url);
        self.finish_open(&device_id, &handoff_id, local_id, r.is_ok());
        r
    }

    fn close_item(st: &mut State, local_id: u64, status: Status) -> Option<Act> {
        let i = st.items.iter_mut().find(|i| i.local_id == local_id)?;
        i.status = status;
        let (d, h) = (i.device_id.clone(), i.handoff_id.clone());
        let shown = status == Status::Opened;
        if let Some(s) = st.seen.get_mut(&h) {
            *s = Some(shown);
        }
        Some(Act::Ack(d, h, shown))
    }

    fn finish_open(&self, device_id: &str, handoff_id: &str, local_id: u64, ok: bool) {
        let act = {
            let mut st = lock(&self.st);
            Self::close_item(
                &mut st,
                local_id,
                if ok { Status::Opened } else { Status::Failed },
            )
        };
        if act.is_none() {
            // 항목이 이미 밀려났어도 결과는 알린다.
            self.sink.send_ack(device_id, handoff_id, ok);
        }
        self.run(act.into_iter().collect());
    }

    fn run(&self, acts: Vec<Act>) {
        for a in acts {
            match a {
                Act::Ack(d, h, s) => self.sink.send_ack(&d, &h, s),
                Act::Open {
                    device_id,
                    handoff_id,
                    local_id,
                    url,
                } => {
                    let ok = self.opener.open(&url).is_ok();
                    self.finish_open(&device_id, &handoff_id, local_id, ok);
                }
            }
        }
    }

    fn deny(st: &mut State, acts: &mut Vec<Act>, device_id: &str, hid: &str) {
        Self::remember(st, hid, Some(false));
        acts.push(Act::Ack(device_id.into(), hid.into(), false));
    }

    fn remember(st: &mut State, hid: &str, ack: Option<bool>) {
        if !st.seen.contains_key(hid) {
            st.seen_order.push_back(hid.to_string());
            while st.seen_order.len() > SEEN_MAX {
                if let Some(old) = st.seen_order.pop_front() {
                    st.seen.remove(&old);
                }
            }
        }
        st.seen.insert(hid.to_string(), ack);
    }

    /// 받은 PAGE_HANDOFF 본문을 처리한다. 잘못된 본문은 조용히 버리거나(번호 없음) ACK false로 닫는다.
    pub fn handle(&self, device_id: &str, body: &Value) {
        let Some(obj) = body.as_object() else {
            return;
        };
        let Some(hid) = obj
            .get("handoff_id")
            .and_then(Value::as_str)
            .and_then(lb_core::util::uuid_to_bytes)
            .map(|b| lb_core::util::uuid_to_string(&b))
        else {
            return;
        };
        let now = self.now.now_ms();
        let mut acts: Vec<Act> = Vec::new();
        let mut waiting_added = false;
        {
            let mut st = lock(&self.st);
            // 속도 제한: 폭주하는 기기가 확인 창·메모리를 채우지 못하게 한다.
            while st
                .rate
                .front()
                .is_some_and(|t| now.saturating_sub(*t) >= RATE_WINDOW_MS)
            {
                st.rate.pop_front();
            }
            if st.rate.len() >= RATE_MAX {
                return;
            }
            st.rate.push_back(now);
            // 같은 번호는 한 번만(이전 결과가 있으면 ACK만 되풀이).
            if let Some(prev) = st.seen.get(&hid).copied() {
                if let Some(b) = prev {
                    acts.push(Act::Ack(device_id.into(), hid, b));
                }
                drop(st);
                self.run(acts);
                return;
            }
            Self::remember(&mut st, &hid, None);
            let valid = if st.enabled {
                obj.get("url")
                    .and_then(Value::as_str)
                    .ok_or(UrlReject::Empty)
                    .and_then(validate_url)
            } else {
                Err(UrlReject::Empty)
            };
            let Ok(v) = valid else {
                Self::deny(&mut st, &mut acts, device_id, &hid);
                drop(st);
                self.run(acts);
                return;
            };
            // 60초 안 같은 URL.
            st.urls
                .retain(|_, (t, _)| now.saturating_sub(*t) < URL_DEDUP_MS);
            if let Some((_, prior)) = st.urls.get(&v.url).copied() {
                let status = st
                    .items
                    .iter()
                    .find(|i| i.local_id == prior)
                    .map(|i| i.status);
                match status {
                    Some(Status::Waiting) => {} // 먼저 온 것이 대기 중: 결과는 그쪽 번호로 간다.
                    Some(Status::Opened) => {
                        Self::remember(&mut st, &hid, Some(true));
                        acts.push(Act::Ack(device_id.into(), hid, true));
                    }
                    _ => Self::deny(&mut st, &mut acts, device_id, &hid),
                }
                drop(st);
                self.run(acts);
                return;
            }
            let local_id = st.next_id;
            st.next_id += 1;
            let trusted = st.trusted.contains(&v.trust_key);
            st.urls.insert(v.url.clone(), (now, local_id));
            let title = obj
                .get("title")
                .and_then(Value::as_str)
                .map(|t| clean_text(t, TITLE_MAX_CHARS))
                .filter(|t| !t.is_empty());
            let app = obj
                .get("app")
                .and_then(Value::as_str)
                .map(|t| clean_text(t, APP_MAX_CHARS))
                .filter(|t| !t.is_empty());
            st.items.push_back(Item {
                local_id,
                device_id: device_id.into(),
                handoff_id: hid.clone(),
                url: v.url.clone(),
                host: v.trust_key,
                title,
                app,
                status: if trusted {
                    Status::Opened
                } else {
                    Status::Waiting
                },
                at: now,
            });
            if trusted {
                acts.push(Act::Open {
                    device_id: device_id.into(),
                    handoff_id: hid,
                    local_id,
                    url: v.url,
                });
            } else {
                waiting_added = true;
                // 대기는 최대 10개: 오래된 것부터 "열지 않음"으로 버린다.
                loop {
                    let waiting: Vec<u64> = st
                        .items
                        .iter()
                        .filter(|i| i.status == Status::Waiting)
                        .map(|i| i.local_id)
                        .collect();
                    if waiting.len() <= PENDING_MAX {
                        break;
                    }
                    if let Some(a) = Self::close_item(&mut st, waiting[0], Status::Declined) {
                        acts.push(a);
                    }
                }
            }
            // 기록은 대기 + 최근 몇 개만 둔다.
            while st.items.len() > PENDING_MAX + RECENT_MAX {
                match st.items.iter().position(|i| i.status != Status::Waiting) {
                    Some(p) => {
                        st.items.remove(p);
                    }
                    None => break,
                }
            }
        }
        self.run(acts);
        if waiting_added {
            let f = lock(&self.notify).clone();
            if let Some(f) = f {
                f();
            }
        }
    }
}

impl FrameHandler for PageHandoffService {
    fn on_frame(
        &self,
        device_id: &str,
        msg_type: MsgType,
        flags: Flags,
        _request_id: u64,
        message: &Message,
    ) -> bool {
        match msg_type {
            MsgType::PageHandoff => {
                // 응답 비트가 켜진 프레임은 요청이 아니므로 받아도 처리하지 않는다.
                if let (false, Message::Other(_, v)) = (flags.is_response(), message) {
                    self.handle(device_id, v);
                }
                true
            }
            // 폰이 보내는 ACK는 노트북 -> 폰 방향(다음 조각)에서 쓴다. 지금은 받아도 무시한다.
            MsgType::PageHandoffAck => true,
            _ => false,
        }
    }
}

#[cfg(test)]
#[path = "page_handoff_tests.rs"]
mod tests;
