//! 웹 페이지 넘기기(PAGE_HANDOFF 0x0302) 받는 쪽(폰 -> 노트북). 직접(lb/1)과 중계 양쪽이 같은
//! [`PageHandoffService`]를 `FrameHandler`로 쓴다.
//!
//! 정책(STATE 10차 결정):
//! * 같은 `handoff_id`는 한 번만 처리한다(다시 오면 이전 ACK를 되풀이한다).
//! * 같은 URL: 앞선 것이 확인 대기·여는 중이면 60초 동안 한 번으로 합치고, 이미 끝났으면 5초(연타)까지만 한 번으로 친다.
//! * 검증 실패(스킴·길이·제어 문자·`user:pass@` 등)는 ACK `{shown:false, state:"rejected"}`만 보내고 열지 않는다.
//! * 신뢰 목록(호스트 소문자·`www.` 제거 키)에 있으면 바로 연다. 없으면 확인 대기(최대 10개)로 두고
//!   화면에서 [이번만 열기]/[이 사이트는 항상 열기]/[열지 않기]를 받는다. 대기는 앱이 꺼지면 사라진다.
//! * ACK `state`(규격 2.5): 처음 보는 사이트는 확인 카드를 만들 때 **즉시** `{false, asked}`, 사용자가 고르면
//!   `{true, opened}` 또는 `{false, dismissed}`(열기 실패는 `{false, rejected}`). 신뢰 사이트는 열고 나서
//!   `{true, opened}`. 기능이 꺼져 있으면 `{false, disabled}`. 같은 id가 다시 오면 이전 ACK를 그대로 되풀이,
//!   위 규칙 안의 같은 URL은 `{true, duplicate}`(대기 중이면 asked).
//!
//! **URL 검증**: 공용 규칙 `lb_core::page_handoff::validate_url`을 그대로 쓴다(여기에 따로 두지 않는다).
use crate::link::FrameHandler;
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
use lb_core::page_handoff::{ack_state, is_trusted, MAX_URL_BYTES, URL_DEDUP_WINDOW_MS};
pub use lb_core::page_handoff::{registrable_key as trust_key, validate_url, UrlReject, ValidUrl};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::{HashMap, VecDeque};
use std::path::PathBuf;
use std::sync::{Arc, Mutex, MutexGuard};

/// URL 최대 길이(바이트, 규격 PAGE_HANDOFF, core와 같은 값).
pub const URL_MAX: usize = MAX_URL_BYTES;
/// 확인 대기 상한(넘으면 오래된 것부터 버린다).
pub const PENDING_MAX: usize = 10;
/// 화면에 보이는 "최근 받은 주소" 개수.
pub const RECENT_MAX: usize = 5;
/// 같은 URL을 한 번으로 치는 시간.
pub const URL_DEDUP_MS: u64 = URL_DEDUP_WINDOW_MS;
/// 이미 끝난(열림·거절·실패) 같은 주소는 연타(5초)만 막는다. 그 뒤의 같은 주소는 일부러 다시 보낸 것이다.
pub const URL_RESOLVED_DEDUP_MS: u64 = 5_000;
/// 신뢰 사이트 상한.
pub const TRUST_MAX: usize = 500;
const SEEN_MAX: usize = 256;
const RATE_WINDOW_MS: u64 = 60_000;
const RATE_MAX: usize = 60;
const TITLE_MAX_CHARS: usize = 300;
const APP_MAX_CHARS: usize = 100;

// ───────────────────────── 보이지 않는 글자(표시용 문자열 정리) ─────────────────────────

/// 제목·앱 이름에서 지우는 글자(제어·공백류·방향 제어·제로폭). URL 검사는 core가 한다.
fn is_hidden_char(c: char) -> bool {
    c.is_control()
        || c.is_whitespace()
        || matches!(c,
            '\u{200B}'..='\u{200F}' | '\u{202A}'..='\u{202E}' | '\u{2060}'..='\u{2064}'
            | '\u{2066}'..='\u{2069}' | '\u{FEFF}' | '\u{00AD}')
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
/// `state`는 [`lb_core::page_handoff::ack_state`]의 값(`opened`·`asked`·`dismissed`·`rejected`·`duplicate`·`disabled`).
pub trait AckSink: Send + Sync {
    fn send_ack(&self, device_id: &str, handoff_id: &str, shown: bool, state: &str);
}

/// 보낼 ACK 한 건: (shown, state).
type AckVal = (bool, &'static str);
const ACK_OPENED: AckVal = (true, ack_state::OPENED);
const ACK_ASKED: AckVal = (false, ack_state::ASKED);
const ACK_DISMISSED: AckVal = (false, ack_state::DISMISSED);
const ACK_REJECTED: AckVal = (false, ack_state::REJECTED);
const ACK_DUPLICATE: AckVal = (true, ack_state::DUPLICATE);
const ACK_DISABLED: AckVal = (false, ack_state::DISABLED);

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
pub fn ack_message(handoff_id: &str, shown: bool, state: &str) -> Message {
    Message::Other(
        MsgType::PageHandoffAck,
        json!({"handoff_id": handoff_id, "shown": shown, "state": state}),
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
    /// 호스트에 영문이 아닌 글자가 있다(비슷하게 생긴 가짜 사이트일 수 있음). 화면은 경고하고
    /// [이 사이트는 항상 열기]를 막는다.
    pub non_ascii: bool,
    /// 보낸 기기 번호. 화면 쪽(앱 계층)이 등록 기기 이름으로 바꿔 `from_name`에 채운다.
    pub device_id: String,
    pub from_name: Option<String>,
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
    /// 처음 보는 사이트도 확인 없이 바로 연다(https 기본 포트·영문 호스트만. 기본 꺼짐).
    pub open_all: bool,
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
    #[serde(default)]
    open_all: bool,
}

fn yes() -> bool {
    true
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Status {
    /// 사용자가 골라서 지금 여는 중(같은 카드를 두 번 처리하지 않게 하는 표시).
    Opening,
    Opened,
    Waiting,
    Declined,
    Failed,
}

impl Status {
    fn text(self) -> &'static str {
        match self {
            Status::Opening => "waiting",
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
    non_ascii: bool,
    title: Option<String>,
    app: Option<String>,
    status: Status,
    at: u64,
}

struct State {
    enabled: bool,
    open_all: bool,
    trusted: Vec<String>,
    /// 번호 -> 마지막으로 보낸 ACK(아직 없으면 None). 같은 번호가 다시 오면 이것을 되풀이한다.
    seen: HashMap<String, Option<AckVal>>,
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
    Ack(String, String, AckVal),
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
    /// 내가 보낸 PAGE_HANDOFF의 결과(상대가 돌려준 PAGE_HANDOFF_ACK 본문)를 받는 곳: (보낸 기기 번호, 본문).
    ack_observer: Mutex<Option<AckObserver>>,
}

/// 상대가 돌려준 PAGE_HANDOFF_ACK를 받아 보는 함수(노트북 -> 폰 넘기기가 끝났는지 알려는 용도).
pub type AckObserver = Arc<dyn Fn(&str, &Value) + Send + Sync>;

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
                open_all: false,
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
            ack_observer: Mutex::new(None),
            st: Mutex::new(State {
                enabled: p.enabled,
                open_all: p.open_all,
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

    pub fn set_ack_observer(&self, f: Option<AckObserver>) {
        *lock(&self.ack_observer) = f;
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
            open_all: st.open_all,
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
            open_all: st.open_all,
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
                    non_ascii: i.non_ascii,
                    device_id: i.device_id.clone(),
                    from_name: None,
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
                    if let Some(a) = Self::close_item(&mut st, id, Status::Declined, ACK_DISABLED) {
                        acks.push(a);
                    }
                }
            }
            self.save(&mut st);
        }
        self.run(acks);
    }

    /// "처음 보는 사이트도 바로 열기"를 켜거나 끈다(기본 꺼짐). 켜도 http·다른 포트·영문이 아닌 호스트는 계속 묻는다.
    pub fn set_open_all(&self, on: bool) {
        let mut st = lock(&self.st);
        st.open_all = on;
        self.save(&mut st);
    }

    /// 신뢰 목록에 넣는다(시험·명령줄 도구용. 화면은 [이 사이트는 항상 열기]를 쓴다). 새로 넣었으면 true.
    pub fn trust(&self, host: &str) -> bool {
        let key = trust_key(host);
        let mut st = lock(&self.st);
        if key.is_empty()
            || !key.is_ascii()
            || st.trusted.contains(&key)
            || st.trusted.len() >= TRUST_MAX
        {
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
            let Some(pos) = st
                .items
                .iter()
                .position(|i| i.local_id == local_id && i.status == Status::Waiting)
            else {
                return Err("이미 처리됐거나 사라진 항목이에요.".into());
            };
            let (device_id, handoff_id, url, host, non_ascii) = {
                let i = &st.items[pos];
                (
                    i.device_id.clone(),
                    i.handoff_id.clone(),
                    i.url.clone(),
                    i.host.clone(),
                    i.non_ascii,
                )
            };
            match d {
                Decision::Dismiss => {
                    let a = Self::close_item(&mut st, local_id, Status::Declined, ACK_DISMISSED);
                    drop(st);
                    self.run(a.into_iter().collect());
                    return Ok(());
                }
                Decision::OpenAlways => {
                    // 영문이 아닌 글자가 든 호스트는 목록에 넣지 않고 이번만 연다(비슷한 가짜 사이트 방어).
                    if !non_ascii && !st.trusted.contains(&host) && st.trusted.len() < TRUST_MAX {
                        st.trusted.push(host);
                        self.save(&mut st);
                    }
                }
                Decision::OpenOnce => {}
            }
            // 잠금 안에서 "여는 중"으로 바꾼다: 더블클릭·두 창이 동시에 불러도 한 번만 열린다.
            st.items[pos].status = Status::Opening;
            (device_id, handoff_id, url)
        };
        let r = self.opener.open(&url);
        self.finish_open(&device_id, &handoff_id, local_id, r.is_ok());
        r
    }

    fn close_item(st: &mut State, local_id: u64, status: Status, ack: AckVal) -> Option<Act> {
        let i = st.items.iter_mut().find(|i| i.local_id == local_id)?;
        i.status = status;
        let (d, h) = (i.device_id.clone(), i.handoff_id.clone());
        if let Some(s) = st.seen.get_mut(&h) {
            *s = Some(ack);
        }
        Some(Act::Ack(d, h, ack))
    }

    fn finish_open(&self, device_id: &str, handoff_id: &str, local_id: u64, ok: bool) {
        let act = {
            let mut st = lock(&self.st);
            let (status, ack) = if ok {
                (Status::Opened, ACK_OPENED)
            } else {
                (Status::Failed, ACK_REJECTED)
            };
            Self::close_item(&mut st, local_id, status, ack)
        };
        if act.is_none() {
            // 항목이 이미 밀려났어도 결과는 알린다.
            let (shown, state) = if ok { ACK_OPENED } else { ACK_REJECTED };
            self.sink.send_ack(device_id, handoff_id, shown, state);
        }
        self.run(act.into_iter().collect());
    }

    fn run(&self, acts: Vec<Act>) {
        for a in acts {
            match a {
                Act::Ack(d, h, (shown, state)) => self.sink.send_ack(&d, &h, shown, state),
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

    /// 이 번호의 결과를 기록하고 ACK를 내보낸다(같은 번호가 다시 오면 같은 ACK를 되풀이하기 위해).
    fn reply(st: &mut State, acts: &mut Vec<Act>, device_id: &str, hid: &str, ack: AckVal) {
        Self::remember(st, hid, Some(ack));
        acts.push(Act::Ack(device_id.into(), hid.into(), ack));
    }

    fn remember(st: &mut State, hid: &str, ack: Option<AckVal>) {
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
            // 같은 번호는 한 번만(이전 ACK가 있으면 그 값 그대로 되풀이, duplicate로 바꾸지 않는다).
            if let Some(prev) = st.seen.get(&hid).copied() {
                if let Some(b) = prev {
                    acts.push(Act::Ack(device_id.into(), hid, b));
                }
                drop(st);
                self.run(acts);
                return;
            }
            Self::remember(&mut st, &hid, None);
            if !st.enabled {
                Self::reply(&mut st, &mut acts, device_id, &hid, ACK_DISABLED);
                drop(st);
                self.run(acts);
                return;
            }
            let valid = obj
                .get("url")
                .and_then(Value::as_str)
                .ok_or(UrlReject::Empty)
                .and_then(validate_url);
            let Ok(v) = valid else {
                Self::reply(&mut st, &mut acts, device_id, &hid, ACK_REJECTED);
                drop(st);
                self.run(acts);
                return;
            };
            let key = v.trust_key();
            // 60초 안 같은 URL.
            st.urls
                .retain(|_, (t, _)| now.saturating_sub(*t) < URL_DEDUP_MS);
            if let Some((_, prior)) = st.urls.get(&v.url).copied() {
                let status = st
                    .items
                    .iter()
                    .find(|i| i.local_id == prior)
                    .map(|i| i.status);
                let finished = matches!(
                    status,
                    Some(Status::Opened | Status::Declined | Status::Failed)
                );
                let recent = now.saturating_sub(st.urls[&v.url].0) < URL_RESOLVED_DEDUP_MS;
                let status = if finished && !recent { None } else { status };
                let ack = match status {
                    // 먼저 온 것이 확인 대기(또는 여는 중): 이 번호에도 "묻는 중"만 알린다(결과는 그쪽 번호로 간다).
                    Some(Status::Waiting | Status::Opening) => Some(ACK_ASKED),
                    Some(Status::Opened) => Some(ACK_DUPLICATE),
                    Some(Status::Declined) => Some(ACK_DISMISSED),
                    Some(Status::Failed) => Some(ACK_REJECTED),
                    // 기록이 15개 상한 때문에 밀려났다: 오표시(rejected) 대신 새 건으로 처리한다.
                    None => None,
                };
                if let Some(ack) = ack {
                    Self::reply(&mut st, &mut acts, device_id, &hid, ack);
                    drop(st);
                    self.run(acts);
                    return;
                }
                st.urls.remove(&v.url);
            }
            let local_id = st.next_id;
            st.next_id += 1;
            let secure = v.scheme == lb_core::page_handoff::Scheme::Https
                && matches!(v.port, None | Some(443));
            let trusted =
                !v.host_non_ascii && (is_trusted(&v, &st.trusted) || (st.open_all && secure));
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
                host: key,
                non_ascii: v.host_non_ascii,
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
                // 카드를 만들자마자 "묻는 중"을 알린다(사용자가 고를 때까지 폰이 "확인 못 받음"으로 끝나지 않게).
                Self::reply(&mut st, &mut acts, device_id, &hid, ACK_ASKED);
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
                    if let Some(a) =
                        Self::close_item(&mut st, waiting[0], Status::Declined, ACK_DISMISSED)
                    {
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
            // 폰이 돌려주는 ACK: 노트북 -> 폰으로 넘긴 결과(열렸는지). 관찰자가 있으면 넘겨 준다.
            MsgType::PageHandoffAck => {
                if let Message::Other(_, v) = message {
                    let f = lock(&self.ack_observer).clone();
                    if let Some(f) = f {
                        f(device_id, v);
                    }
                }
                true
            }
            _ => false,
        }
    }

    /// 기능이 켜져 있으면 `page_handoff`를 DEVICE_INFO에 싣고 꺼져 있으면 뺀다(연결을 맺을 때 읽는다).
    fn features(&self) -> Vec<String> {
        if lock(&self.st).enabled {
            vec!["page_handoff".to_string()]
        } else {
            Vec::new()
        }
    }
}

#[cfg(test)]
#[path = "page_handoff_tests.rs"]
mod tests;
