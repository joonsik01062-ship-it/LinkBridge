//! 폰에서 노트북 브라우저 "안쪽"을 조작한다(웹 조작, 규격 2.10, 메시지 0x0701~0x0704).
//! 화면 좌표를 쓰지 않는다: 브라우저 확장([`crate::tab_bridge`]의 `/cmd`·`/result`)이 페이지의 요소를 직접 찾아 누르고, 글자를 넣고, 스크롤한다.
//! 그래서 브라우저 창이 최소화돼 있어도, 다른 프로그램을 쓰는 중에도 동작한다(실제 크롬·엣지에서의 동작은 실기기 미확인).
//!
//! 규칙(모두 시험으로 확인): 사용자가 스위치를 켠 때만(기본 꺼짐, 꺼져 있으면 `disabled`), 등록된 기기의 요청만(`FrameHandler`가 등록 기기에서만 불린다),
//! 분당 120개까지, 글자 500자·주소 2000자 이하(http/https만), 확장이 없으면 `no_extension`, 10초 안에 결과가 없으면 `timeout`.
//! 요청마다 반드시 결과 하나가 폰으로 돌아간다(성공·실패·시간 초과 모두). 입력한 글자·페이지 내용은 로그에 남기지 않는다.
//! 확장이 돌려준 값은 그대로 믿지 않고 모양·길이를 다시 검사해(`sanitize_*`) 폰으로 보낸다.
use crate::cdp::CdpView;
use crate::link::FrameHandler;
use crate::screen_source::Sink;
use crate::tab_bridge::{BridgeError, ExtDiag, TabBridge};
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
use lb_core::page_handoff::validate_url;
use serde_json::{json, Map, Value};
use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

pub const MAX_PER_MIN: usize = 120;
pub const MAX_TEXT_CHARS: usize = 500;
pub const MAX_URL_CHARS: usize = 2000;
pub const MAX_ELEMENTS: usize = 80;
pub const MAX_TABS: usize = 80;
/// 탭 번호(이름 공간 포함)의 상한: 슬롯(≤255) << 32 | 지역 번호.
const MAX_TAB_ID: i64 = (256i64 << 32) - 1;
pub const REQUEST_TIMEOUT: Duration = Duration::from_secs(10);
/// 동시에 처리하는 요청 수(넘으면 `busy`).
const MAX_INFLIGHT: usize = 6;
/// 폰으로 보내는 한 메시지의 본문 상한(제어 프레임 64 KiB보다 작게).
const BODY_LIMIT: usize = 60_000;
const SHOT_B64_MAX: usize = 52_000;

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

/// 브라우저 확장으로 가는 길(시험에서는 가짜).
pub trait WebBridge: Send + Sync {
    /// 쓸 수 있는 길(확장 또는 전용 창)이 하나라도 있는가.
    fn connected(&self) -> bool;
    fn request(&self, cmd: Value, timeout: Duration) -> Result<Value, BridgeError>;
    /// 길별 상태(폰·화면에 정확한 이유를 말하려고). 기본은 `connected()`만으로 만든 단순한 값.
    fn status(&self) -> BridgeStatus {
        let c = self.connected();
        BridgeStatus {
            browsers: if c {
                vec![BrowserEntry {
                    slot: 1,
                    id: "chrome".into(),
                    name: "Chrome".into(),
                    connected: true,
                }]
            } else {
                Vec::new()
            },
            diag: if c {
                ExtDiag::Connected
            } else {
                ExtDiag::NeverSeen
            },
            running: None,
            cdp: None,
        }
    }
}

/// 확장 인스턴스(브라우저 프로필) 한 개.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
pub struct BrowserEntry {
    pub slot: u32,
    /// `edge`·`chrome` 등.
    pub id: String,
    /// 화면에 보일 이름("Edge", 같은 브라우저가 둘이면 "Edge 1").
    pub name: String,
    pub connected: bool,
}

/// 두 길의 현재 상태.
#[derive(Debug, Clone)]
pub struct BridgeStatus {
    pub browsers: Vec<BrowserEntry>,
    pub diag: ExtDiag,
    /// 지금 돌고 있는 브라우저 종류(알 수 있을 때만; 연결이 안 될 때만 채운다).
    pub running: Option<Vec<String>>,
    pub cdp: Option<CdpView>,
}

impl BridgeStatus {
    pub fn ext_connected(&self) -> usize {
        self.browsers.iter().filter(|b| b.connected).count()
    }
    pub fn cdp_running(&self) -> bool {
        self.cdp.as_ref().is_some_and(|c| c.state == "running")
    }
}

impl WebBridge for TabBridge {
    fn connected(&self) -> bool {
        self.extension_connected()
    }
    fn request(&self, cmd: Value, timeout: Duration) -> Result<Value, BridgeError> {
        TabBridge::request(self, cmd, timeout)
    }
}

/// 연결이 안 되는 이유 코드(규격 2.10 `why`). 폰이 이 코드로 정확한 안내를 고른다.
/// 허용 스위치가 꺼져 있으면 항상 `switch_off`. 성공이면 빈 문자열.
pub fn why_code(enabled: bool, status: &str, st: &BridgeStatus) -> &'static str {
    if !enabled {
        return "switch_off";
    }
    match status {
        "ok" => "",
        "no_extension" => none_why(st),
        "timeout" if st.ext_connected() == 0 && !st.cdp_running() => none_why(st),
        "loading" if st.cdp.as_ref().is_some_and(|c| c.state == "starting") => "cdp_starting",
        "timeout" => "browser_slow",
        "tab_not_found" => "no_tab",
        "stale" => "page_changed",
        "loading" => "page_loading",
        "blocked" => "protected_page",
        "no_extension_permission" => "no_site_permission",
        "cdp_off" => "cdp_off",
        "cdp_no_browser" => "cdp_no_browser",
        "cdp_failed" => "cdp_failed",
        _ => "",
    }
}

/// 확장도 전용 창도 못 쓸 때의 이유: 전용 창을 자동으로 열려다 실패했다면 그 이유가 먼저(그게 진짜 막힌 이유), 아니면 확장 쪽 진단.
fn none_why(st: &BridgeStatus) -> &'static str {
    match st.cdp.as_ref().map(|c| c.state) {
        Some("no_browser") => "cdp_no_browser",
        Some("failed") => "cdp_failed",
        _ => ext_why(st),
    }
}

fn ext_why(st: &BridgeStatus) -> &'static str {
    match st.diag {
        ExtDiag::Connected => "",
        ExtDiag::NoToken => "ext_no_token",
        ExtDiag::BadToken => "ext_bad_token",
        ExtDiag::NeverSeen | ExtDiag::Lost => {
            let closed = st.running.as_ref().is_some_and(|r| r.is_empty());
            match (closed, st.diag) {
                (true, _) => "browser_closed",
                (false, ExtDiag::Lost) => "ext_lost",
                _ => "ext_never",
            }
        }
    }
}

/// 이유 코드 -> 쉬운 말 한 문장(옛 폰도 볼 수 있게 `message`에 넣는다). 화면 이름은 노트북 앱 기준.
pub fn why_message(why: &str) -> &'static str {
    match why {
        "switch_off" => "노트북 앱의 웹 조작 카드에서 '폰이 브라우저 페이지를 조작하게 허용' 스위치를 켜 주세요.",
        "browser_closed" => "노트북의 브라우저가 꺼져 있어요. 크롬이나 엣지를 켜 주세요(창은 최소화해도 돼요).",
        "ext_never" => "확장이 연결돼 있지 않고 전용 창도 꺼져 있어요. 폰의 [전용 창에서 열기]나 노트북 앱 웹 조작 카드의 [전용 창 열기]를 눌러 주세요.",
        "ext_lost" => "확장 연결이 잠시 끊겼어요. 브라우저를 다시 켜거나 잠시 뒤 다시 해 보세요.",
        "ext_no_token" => "확장에 연결 암호가 없어요. 노트북 앱의 [연결 암호 복사]를 눌러 확장 설정에 붙여 넣어 주세요.",
        "ext_bad_token" => "확장의 연결 암호가 앱과 달라요. 노트북 앱의 [연결 암호 복사]를 눌러 확장 설정에 다시 붙여 넣어 주세요.",
        "browser_slow" => "브라우저가 10초 안에 답하지 않았어요. 다시 해 보세요.",
        "no_tab" => "그 탭을 찾지 못했어요. 탭 목록을 새로 불러와 주세요.",
        "page_changed" => "페이지가 바뀌었어요. 요소를 다시 불러와 주세요.",
        "page_loading" => "페이지가 아직 로딩 중이에요. 잠시 뒤 다시 해 보세요.",
        "protected_page" => "이 페이지는 보호돼 조작할 수 없어요.",
        "no_site_permission" => "확장에 이 사이트를 조작할 권한이 없어요.",
        "cdp_off" => "노트북 앱 웹 조작 카드에서 '폰이 웹 페이지 조작 허용'을 켜 주세요.",
        "cdp_starting" => "노트북이 전용 창을 여는 중이에요. 몇 초 뒤 자동으로 다시 확인해요.",
        "cdp_no_browser" => "노트북에서 크롬이나 엣지를 찾지 못했어요.",
        "cdp_failed" => "전용 창을 열지 못했어요.",
        _ => "",
    }
}

/// 노트북 화면의 한 줄 상태(예: "확장 연결됨: Edge 1개 · 전용 창 꺼짐").
pub fn status_line(st: &BridgeStatus, enabled: bool) -> String {
    let n = st.ext_connected();
    let ext = if n == 0 {
        let why = ext_why(st);
        let hint = match why {
            "browser_closed" => "브라우저가 꺼져 있어요",
            "ext_no_token" => "연결 암호가 없어요",
            "ext_bad_token" => "연결 암호가 달라요",
            "ext_lost" => "연결이 끊겼어요",
            _ => "아직 연결된 적이 없어요",
        };
        format!("확장 연결 안 됨 ({hint})")
    } else {
        let mut names: Vec<String> = Vec::new();
        for b in st.browsers.iter().filter(|b| b.connected) {
            let base = b
                .name
                .trim_end_matches(|c: char| c.is_ascii_digit() || c == ' ');
            if !names.iter().any(|x| x.starts_with(base)) {
                let k = st
                    .browsers
                    .iter()
                    .filter(|x| x.connected && x.name.starts_with(base))
                    .count();
                names.push(format!("{base} {k}개"));
            }
        }
        format!("확장 연결됨: {}", names.join(", "))
    };
    let cdp = match st.cdp.as_ref().map(|c| c.state) {
        Some("running") => "전용 창 켜짐(확장이 없어 자동으로 열었어요)",
        Some("starting") => "전용 창 여는 중",
        Some("off") | None => "전용 창 꺼짐",
        Some("no_browser") => "전용 창: 크롬·엣지를 못 찾음",
        Some("failed") => "전용 창: 열지 못함",
        _ => "전용 창 대기",
    };
    if enabled {
        format!("{ext} · {cdp}")
    } else {
        format!("허용 스위치 꺼짐 · {ext} · {cdp}")
    }
}

/// 로컬 다리를 못 연 환경(확장과 이야기할 수 없음).
pub struct NoBridge;
impl WebBridge for NoBridge {
    fn connected(&self) -> bool {
        false
    }
    fn request(&self, _c: Value, _t: Duration) -> Result<Value, BridgeError> {
        Err(BridgeError::NoExtension)
    }
}

/// 화면(설정 카드·홈 줄)에 보여 줄 상태.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
pub struct WebView {
    pub enabled: bool,
    pub extension_connected: bool,
    pub handled: u64,
    /// 마지막 결과(쉬운 말, 없으면 빈 문자열).
    pub last: String,
    /// 지금 연결된 확장 인스턴스(브라우저·프로필).
    pub browsers: Vec<BrowserEntry>,
    /// 전용 창(CDP) 상태(`off`·`stopped`·`running`·`no_browser`·`failed`).
    pub dedicated: String,
    /// 전용 창으로 띄운 브라우저 종류(없으면 빈 문자열).
    pub dedicated_browser: String,
    /// 화면에 그대로 보일 한 줄 상태.
    pub status_line: String,
    /// 연결이 안 될 때의 이유 코드(`why_code`), 연결돼 있으면 빈 문자열.
    pub why: String,
    /// 전용 창을 못 열었거나 여는 중일 때의 구체적 이유·진행 안내(한 문장, 없으면 빈 문자열).
    pub dedicated_detail: String,
    /// 전용 창이 떠 있을 때 `normal`(창 있음)·`headless`(창 없는 모드), 아니면 빈 문자열.
    pub dedicated_mode: String,
    /// 전용 창을 여는 중일 때의 진행 단계 `n/4`(모르면 빈 문자열).
    pub dedicated_step: String,
    /// 직전 프로필을 못 써서 새 프로필로 바뀌었다(사이트에 다시 로그인해야 한다).
    pub dedicated_profile_changed: bool,
}

pub struct WebControlService {
    bridge: Arc<dyn WebBridge>,
    sink: Arc<dyn Sink>,
    enabled: AtomicBool,
    recent: Mutex<VecDeque<Instant>>,
    inflight: AtomicUsize,
    handled: AtomicU64,
    last: Mutex<String>,
    /// 확장 없이 주소를 읽는 길(Windows). 있으면 `web_pull` 을 알리고 `pull_url` 명령을 받는다.
    reader: std::sync::OnceLock<Arc<dyn crate::page_pull::PageReader>>,
}

/// 읽은 요청 한 건(검사 전).
#[derive(Debug, PartialEq)]
enum Parsed {
    Tabs,
    Cmd { cmd: String, wire: Value },
}

fn clip(s: &str, max: usize) -> String {
    s.chars()
        .map(|c| if c.is_control() { ' ' } else { c })
        .take(max)
        .collect()
}

fn valid_req(v: &Value) -> Option<String> {
    let r = v.get("req")?.as_str()?;
    let ok = !r.is_empty()
        && r.chars().count() <= 64
        && r.chars()
            .all(|c| c.is_ascii_alphanumeric() || "-_:.".contains(c));
    ok.then(|| r.to_string())
}

fn get_u(v: &Value, k: &str, min: u64, max: u64) -> Result<u64, String> {
    v.get(k)
        .and_then(Value::as_u64)
        .filter(|n| (min..=max).contains(n))
        .ok_or_else(|| format!("{k} 값이 올바르지 않아요."))
}

/// 폰이 보낸 명령을 검사해 확장으로 보낼 모양(`{cmd, tab_id, args}`)으로 만든다. 모르는 필드는 버린다.
fn parse_cmd(v: &Value) -> Result<(String, Value), String> {
    let cmd = v
        .get("cmd")
        .and_then(Value::as_str)
        .ok_or("명령 이름이 없어요.")?
        .to_string();
    let a = v.get("args").cloned().unwrap_or_else(|| json!({}));
    if !a.is_object() {
        return Err("args 모양이 올바르지 않아요.".into());
    }
    let mut args = Map::new();
    let needs_tab = !matches!(cmd.as_str(), "new_tab" | "open_dedicated");
    match cmd.as_str() {
        "snapshot" | "reload" | "back" | "forward" | "close_tab" | "screenshot" | "new_tab"
        | "open_dedicated" => {}
        "activate_tab" => {
            args.insert(
                "restore".into(),
                Value::Bool(a.get("restore").and_then(Value::as_bool).unwrap_or(false)),
            );
        }
        "click" => {
            args.insert(
                "snap".into(),
                get_u(&a, "snap", 0, u64::from(u32::MAX))?.into(),
            );
            args.insert("el".into(), get_u(&a, "el", 1, MAX_ELEMENTS as u64)?.into());
            // 진짜 마우스 클릭으로 누르기(확장은 디버거 권한이 있을 때만; 전용 창은 항상 진짜 클릭).
            if a.get("trusted").and_then(Value::as_bool) == Some(true) {
                args.insert("trusted".into(), Value::Bool(true));
            }
        }
        "type" => {
            args.insert(
                "snap".into(),
                get_u(&a, "snap", 0, u64::from(u32::MAX))?.into(),
            );
            args.insert("el".into(), get_u(&a, "el", 1, MAX_ELEMENTS as u64)?.into());
            let t = a
                .get("text")
                .and_then(Value::as_str)
                .ok_or("보낼 글자가 없어요.")?;
            if t.chars().count() > MAX_TEXT_CHARS {
                return Err(format!("글자는 {MAX_TEXT_CHARS}자까지 보낼 수 있어요."));
            }
            if t.chars().any(|c| c.is_control() && c != '\n') {
                return Err("보낼 수 없는 글자가 들어 있어요.".into());
            }
            args.insert("text".into(), t.into());
            args.insert(
                "enter".into(),
                Value::Bool(a.get("enter").and_then(Value::as_bool).unwrap_or(false)),
            );
            args.insert(
                "append".into(),
                Value::Bool(a.get("append").and_then(Value::as_bool).unwrap_or(false)),
            );
        }
        "scroll" => {
            let dir = a.get("dir").and_then(Value::as_str).unwrap_or("");
            if !matches!(dir, "up" | "down" | "top" | "bottom") {
                return Err("스크롤 방향이 올바르지 않아요.".into());
            }
            args.insert("dir".into(), dir.into());
            if let Some(px) = a.get("px") {
                let n = px
                    .as_u64()
                    .filter(|n| (1..=10_000).contains(n))
                    .ok_or("스크롤 크기가 올바르지 않아요.")?;
                args.insert("px".into(), n.into());
            }
        }
        "navigate" => {
            let u = a
                .get("url")
                .and_then(Value::as_str)
                .ok_or("주소가 없어요.")?;
            if u.chars().count() > MAX_URL_CHARS {
                return Err("주소가 너무 길어요.".into());
            }
            validate_url(u).map_err(|_| "http나 https로 시작하는 올바른 주소만 열 수 있어요.")?;
            args.insert("url".into(), u.into());
        }
        _ => return Err("알 수 없는 명령이에요.".into()),
    }
    if cmd == "new_tab" || cmd == "open_dedicated" {
        if let Some(u) = a.get("url").filter(|u| !u.is_null()) {
            let u = u.as_str().ok_or("주소 모양이 올바르지 않아요.")?;
            if u.chars().count() > MAX_URL_CHARS {
                return Err("주소가 너무 길어요.".into());
            }
            validate_url(u).map_err(|_| "http나 https로 시작하는 올바른 주소만 열 수 있어요.")?;
            args.insert("url".into(), u.into());
        }
        if let Some(w) = a.get("window_id").filter(|w| !w.is_null()) {
            let w = w
                .as_i64()
                .filter(|w| (0..=MAX_TAB_ID).contains(w))
                .ok_or("window_id 값이 올바르지 않아요.")?;
            args.insert("window_id".into(), w.into());
        }
    }
    let mut wire = json!({"cmd": cmd, "args": Value::Object(args)});
    if needs_tab {
        let t = v
            .get("tab_id")
            .and_then(Value::as_i64)
            .filter(|t| (0..=MAX_TAB_ID).contains(t))
            .ok_or("대상 탭이 없어요.")?;
        wire["tab_id"] = t.into();
    }
    Ok((cmd, wire))
}

/// 소문자·숫자·`-`만 남긴 짧은 이름(브라우저 종류 표시용).
fn safe_id(s: &str, max: usize) -> String {
    s.chars()
        .filter(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || *c == '-')
        .take(max)
        .collect()
}

fn s_field(v: &Value, k: &str, max: usize) -> String {
    clip(v.get(k).and_then(Value::as_str).unwrap_or(""), max)
}

/// 탭 목록: 최대 50개, 각 필드 길이 제한. 전체 주소는 폰에 보내지 않는다(도메인 + 경로 일부).
pub fn sanitize_tabs(data: &Value) -> Value {
    let list = data
        .get("tabs")
        .and_then(Value::as_array)
        .map(Vec::as_slice)
        .unwrap_or(&[]);
    let tabs: Vec<Value> = list
        .iter()
        .filter_map(|t| {
            let id = t.get("id").and_then(Value::as_i64)?;
            Some(json!({
                "id": id,
                "window_id": t.get("window_id").and_then(Value::as_i64).unwrap_or(0),
                "title": s_field(t, "title", 120),
                "host": s_field(t, "host", 100),
                "path": s_field(t, "path", 60),
                "active": t.get("active").and_then(Value::as_bool).unwrap_or(false),
                "minimized": t.get("minimized").and_then(Value::as_bool).unwrap_or(false),
                "browser": safe_id(t.get("browser").and_then(Value::as_str).unwrap_or(""), 16),
                "browser_name": s_field(t, "browser_name", 30),
                "backend": if t.get("backend").and_then(Value::as_str) == Some("cdp") { "cdp" } else { "ext" },
            }))
        })
        .take(MAX_TABS)
        .collect();
    Value::Array(tabs)
}

const ROLES: [&str; 9] = [
    "button", "link", "input", "textarea", "select", "checkbox", "radio", "tab", "other",
];

/// 요소 목록: 최대 80개, 글자 60자. **값(입력창에 적힌 글)은 필드로 아예 받지 않는다**(비밀번호 보호).
pub fn sanitize_snapshot(data: &Value) -> Value {
    let els: Vec<Value> = data
        .get("elements")
        .and_then(Value::as_array)
        .map(Vec::as_slice)
        .unwrap_or(&[])
        .iter()
        .filter_map(|e| {
            let n = e
                .get("n")
                .and_then(Value::as_u64)
                .filter(|n| (1..=MAX_ELEMENTS as u64).contains(n))?;
            let role = e.get("role").and_then(Value::as_str).unwrap_or("other");
            let role = if ROLES.contains(&role) { role } else { "other" };
            Some(json!({
                "n": n,
                "role": role,
                "label": s_field(e, "label", 60),
                "kind": s_field(e, "kind", 20),
            }))
        })
        .take(MAX_ELEMENTS)
        .collect();
    json!({
        "snap": data.get("snap").and_then(Value::as_u64).unwrap_or(0),
        "title": s_field(data, "title", 120),
        "host": s_field(data, "host", 100),
        "truncated": data.get("truncated").and_then(Value::as_bool).unwrap_or(false),
        "elements": els,
    })
}

fn sanitize_data(cmd: &str, data: &Value) -> Value {
    match cmd {
        "snapshot" => sanitize_snapshot(data),
        "new_tab" => {
            json!({"tab_id": data.get("tab_id").and_then(Value::as_i64).unwrap_or(-1)})
        }
        "screenshot" => {
            let b = data.get("b64").and_then(Value::as_str).unwrap_or("");
            let ok = !b.is_empty()
                && b.len() <= SHOT_B64_MAX
                && data.get("mime").and_then(Value::as_str) == Some("image/jpeg")
                && b.bytes()
                    .all(|c| c.is_ascii_alphanumeric() || c == b'+' || c == b'/' || c == b'=');
            if ok {
                json!({"mime":"image/jpeg","b64":b,
                    "w": data.get("w").and_then(Value::as_u64).unwrap_or(0).min(4000),
                    "h": data.get("h").and_then(Value::as_u64).unwrap_or(0).min(4000)})
            } else {
                Value::Null
            }
        }
        _ => Value::Null,
    }
}

const EXT_STATUSES: [&str; 12] = [
    "cdp_off",
    "cdp_no_browser",
    "cdp_failed",
    "ok",
    "tab_not_found",
    "stale",
    "loading",
    "blocked",
    "no_extension_permission",
    "unsupported",
    "invalid",
    "error",
];

impl WebControlService {
    pub fn new(bridge: Arc<dyn WebBridge>, sink: Arc<dyn Sink>, enabled: bool) -> Arc<Self> {
        Arc::new(WebControlService {
            bridge,
            sink,
            enabled: AtomicBool::new(enabled),
            recent: Mutex::new(VecDeque::new()),
            inflight: AtomicUsize::new(0),
            handled: AtomicU64::new(0),
            last: Mutex::new(String::new()),
            reader: std::sync::OnceLock::new(),
        })
    }

    /// 확장 없이 읽는 길을 붙인다(시작할 때 한 번).
    pub fn set_reader(&self, r: Arc<dyn crate::page_pull::PageReader>) {
        let _ = self.reader.set(r);
    }

    fn feature_names(&self) -> Vec<String> {
        let mut f = vec!["web".to_string()];
        if self.reader.get().is_some() {
            f.push("web_pull".to_string());
        }
        f
    }

    pub fn set_enabled(&self, on: bool) {
        self.enabled.store(on, Ordering::Relaxed);
    }

    pub fn enabled(&self) -> bool {
        self.enabled.load(Ordering::Relaxed)
    }

    pub fn view(&self) -> WebView {
        let st = self.bridge.status();
        let enabled = self.enabled();
        let any = st.ext_connected() > 0 || st.cdp_running();
        let why = if !enabled {
            "switch_off"
        } else if any {
            ""
        } else {
            why_code(true, "no_extension", &st)
        };
        WebView {
            enabled,
            extension_connected: st.ext_connected() > 0,
            handled: self.handled.load(Ordering::Relaxed),
            last: lock(&self.last).clone(),
            status_line: status_line(&st, enabled),
            dedicated: st.cdp.as_ref().map_or("off", |c| c.state).to_string(),
            dedicated_browser: st
                .cdp
                .as_ref()
                .map(|c| c.browser.clone())
                .unwrap_or_default(),
            dedicated_detail: cdp_detail(&st),
            dedicated_mode: st.cdp.as_ref().map_or("", |c| c.mode).to_string(),
            dedicated_step: st.cdp.as_ref().map(cdp_step).unwrap_or_default(),
            dedicated_profile_changed: st.cdp.as_ref().is_some_and(|c| c.profile_changed),
            browsers: st.browsers,
            why: why.to_string(),
        }
    }

    fn rate_ok(&self) -> bool {
        let mut r = lock(&self.recent);
        let t = Instant::now();
        while r
            .front()
            .is_some_and(|x| t.duration_since(*x) > Duration::from_secs(60))
        {
            r.pop_front();
        }
        if r.len() >= MAX_PER_MIN {
            return false;
        }
        r.push_back(t);
        true
    }

    fn parse(t: MsgType, v: &Value) -> Result<Parsed, String> {
        match t {
            MsgType::WebTabsRequest => Ok(Parsed::Tabs),
            _ => parse_cmd(v).map(|(cmd, wire)| Parsed::Cmd { cmd, wire }),
        }
    }

    /// 요청 하나를 처리해 폰에 돌려줄 (유형, 본문)을 만든다. 막히는 일(확장 응답 기다리기)은 여기서 한다.
    fn process(&self, t: MsgType, v: &Value, req: &str) -> (MsgType, Value) {
        let is_tabs = t == MsgType::WebTabsRequest;
        let reply_type = if is_tabs {
            MsgType::WebTabs
        } else {
            MsgType::WebResult
        };
        let fail = |status: &str, msg: &str| {
            let st = self.bridge.status();
            let why = why_code(self.enabled(), status, &st);
            let msg =
                if matches!(status, "no_extension" | "timeout") && !why_message(why).is_empty() {
                    why_message(why)
                } else {
                    msg
                };
            let mut m = json!({"req": req, "status": status, "message": msg,
                "enabled": self.enabled(), "extension": st.ext_connected() > 0});
            decorate(&mut m, why, &st);
            if is_tabs {
                m["tabs"] = json!([]);
            } else {
                m["cmd"] = v.get("cmd").cloned().unwrap_or(Value::Null);
            }
            (reply_type, m)
        };
        if !self.enabled() {
            return fail(
                "disabled",
                "노트북 앱에서 '폰이 웹 페이지 조작 허용'을 켜 주세요.",
            );
        }
        if !self.rate_ok() {
            return fail(
                "rate_limited",
                "너무 빨리 눌렀어요. 잠시 뒤에 다시 해 보세요.",
            );
        }
        // 확장·전용 창 없이 노트북의 주소(없으면 클립보드 글)를 가져온다. 브라우저 다리를 거치지 않는다.
        if t == MsgType::WebCmd && v.get("cmd").and_then(Value::as_str) == Some("pull_url") {
            let Some(reader) = self.reader.get() else {
                return fail("unsupported", "이 노트북에서는 지원하지 않아요.");
            };
            let (status, msg, data) = crate::page_pull::reply(reader.pull());
            let mut m = json!({"req": req, "status": status, "message": msg, "cmd": "pull_url",
                "enabled": true, "extension": false});
            if !data.is_null() {
                m["data"] = data;
            }
            return (reply_type, m);
        }
        let parsed = match Self::parse(t, v) {
            Ok(p) => p,
            Err(m) => return fail("invalid", &m),
        };
        if self.inflight.fetch_add(1, Ordering::SeqCst) >= MAX_INFLIGHT {
            self.inflight.fetch_sub(1, Ordering::SeqCst);
            return fail(
                "busy",
                "아직 처리 중인 명령이 많아요. 잠시 뒤에 다시 해 보세요.",
            );
        }
        let (cmd, wire) = match parsed {
            Parsed::Tabs => ("tabs".to_string(), json!({"cmd":"tabs","args":{}})),
            Parsed::Cmd { cmd, wire } => (cmd, wire),
        };
        let res = self.bridge.request(wire, REQUEST_TIMEOUT);
        self.inflight.fetch_sub(1, Ordering::SeqCst);
        let r = match res {
            Ok(r) => r,
            Err(BridgeError::NoExtension) => {
                return fail(
                    "no_extension",
                    "브라우저 확장이 연결돼 있지 않아요. 브라우저를 켜고 확장을 설치했는지 확인해 주세요.",
                )
            }
            Err(BridgeError::Timeout) if cmd == "open_dedicated" => {
                return fail("timeout", "전용 창이 10초 안에 답하지 않았어요.")
            }
            Err(BridgeError::Busy) => {
                return fail("busy", "아직 처리 중인 명령이 많아요. 잠시 뒤에 다시 해 보세요.")
            }
            Err(BridgeError::Timeout) => {
                return fail("timeout", "브라우저가 10초 안에 답하지 않았어요.")
            }
        };
        let status = r
            .get("status")
            .and_then(Value::as_str)
            .filter(|s| EXT_STATUSES.contains(s))
            .unwrap_or("error");
        let message = clip(r.get("message").and_then(Value::as_str).unwrap_or(""), 100);
        let data = r.get("data").cloned().unwrap_or(Value::Null);
        let st = self.bridge.status();
        let mut m = json!({"req": req, "status": status, "enabled": true, "extension": st.ext_connected() > 0});
        decorate(&mut m, why_code(true, status, &st), &st);
        if !message.is_empty() {
            m["message"] = message.into();
        }
        if is_tabs {
            m["tabs"] = if status == "ok" {
                sanitize_tabs(&data)
            } else {
                json!([])
            };
        } else {
            m["cmd"] = cmd.as_str().into();
            if status == "ok" {
                let d = sanitize_data(&cmd, &data);
                if cmd == "screenshot" && d.is_null() {
                    m["status"] = "error".into();
                    m["message"] = "사진을 받지 못했어요.".into();
                } else if !d.is_null() {
                    m["data"] = d;
                }
            }
        }
        if m.to_string().len() > BODY_LIMIT {
            if is_tabs {
                m["tabs"] = json!([]);
            }
            m.as_object_mut().map(|o| o.remove("data"));
            m["status"] = "too_large".into();
            m["message"] = "결과가 너무 커서 보내지 못했어요.".into();
        }
        (reply_type, m)
    }

    /// 요청을 처리하고 폰에 돌려준다(스레드에서 부른다).
    fn run(&self, device_id: &str, t: MsgType, v: &Value, req: &str) {
        let (rt, body) = self.process(t, v, req);
        self.handled.fetch_add(1, Ordering::Relaxed);
        let status = body.get("status").and_then(Value::as_str).unwrap_or("");
        *lock(&self.last) = status_text(status).to_string();
        self.sink.send_ctl(device_id, rt, Message::Other(rt, body));
    }
}

/// 여는 중일 때의 진행 단계 문자열 `n/4`(여는 중이 아니거나 모르면 빈 문자열).
pub fn cdp_step(c: &CdpView) -> String {
    if c.state == "starting" && c.step > 0 && c.steps >= c.step {
        format!("{}/{}", c.step, c.steps)
    } else {
        String::new()
    }
}

/// 전용 창의 구체적 이유(실패 사유) 또는 진행 안내(재시도 중). 한 문장, 200자까지.
fn cdp_detail(st: &BridgeStatus) -> String {
    let Some(c) = st.cdp.as_ref() else {
        return String::new();
    };
    let t = match c.state {
        "failed" => &c.error,
        "starting" => &c.note,
        _ => return String::new(),
    };
    clip(
        &t.chars().filter(|ch| !ch.is_control()).collect::<String>(),
        200,
    )
}

/// 응답에 이유 코드(`why`)·길별 상태(`dedicated`, `backends`)를 덧붙인다(모두 추가 필드: 모르는 폰은 무시한다).
fn decorate(m: &mut Value, why: &str, st: &BridgeStatus) {
    if !why.is_empty() {
        m["why"] = why.into();
    }
    // 전용 창을 못 열었거나 여는 중이면 구체적 이유(선택 필드: 옛 폰은 무시한다)
    if matches!(why, "cdp_failed" | "cdp_starting") {
        let d = cdp_detail(st);
        if !d.is_empty() {
            m["why_detail"] = d.into();
        }
    }
    // 여는 중이면 진행 단계 `n/4`, 새 프로필로 바뀌었으면 알림(모두 선택 필드: 옛 폰은 무시한다)
    if let Some(c) = st.cdp.as_ref() {
        if why == "cdp_starting" {
            let s = cdp_step(c);
            if !s.is_empty() {
                m["why_step"] = s.into();
            }
        }
        if c.profile_changed {
            m["profile_changed"] = true.into();
        }
    }
    if let Some(c) = st.cdp.as_ref().filter(|c| !c.mode.is_empty()) {
        m["dedicated_mode"] = c.mode.into();
    }
    m["dedicated"] = st.cdp_running().into();
    m["backends"] = json!({
        "ext": st.browsers.iter().map(|b| json!({"browser": b.id, "name": b.name, "connected": b.connected})).collect::<Vec<_>>(),
        "cdp": st.cdp.as_ref().map_or("off", |c| c.state),
        "cdp_allowed": st.cdp.as_ref().is_some_and(|c| c.allowed),
    });
}

/// 상태 이름 -> 설정 화면에 보일 쉬운 말.
pub fn status_text(s: &str) -> &'static str {
    match s {
        "ok" => "마지막 명령: 성공",
        "disabled" => "마지막 명령: 허용이 꺼져 있어 거절했어요",
        "no_extension" => "마지막 명령: 브라우저 확장이 연결돼 있지 않았어요",
        "timeout" => "마지막 명령: 브라우저가 답하지 않았어요",
        "rate_limited" => "마지막 명령: 너무 빨라 잠시 막았어요",
        "invalid" => "마지막 명령: 올바르지 않은 요청이라 거절했어요",
        "busy" => "마지막 명령: 처리 중인 명령이 많았어요",
        "blocked" => "마지막 명령: 보호된 페이지라 조작하지 않았어요",
        "loading" => "마지막 명령: 페이지가 아직 로딩 중이었어요",
        "stale" => "마지막 명령: 페이지가 바뀌어 다시 불러와야 했어요",
        "tab_not_found" => "마지막 명령: 탭을 찾지 못했어요",
        "cdp_off" => "마지막 명령: 전용 창 허용이 꺼져 있어요",
        "cdp_no_browser" => "마지막 명령: 크롬·엣지를 찾지 못했어요",
        "cdp_failed" => "마지막 명령: 전용 창을 열지 못했어요",
        _ => "마지막 명령: 실패했어요",
    }
}

impl FrameHandler for WebControlService {
    fn on_frame(&self, device_id: &str, t: MsgType, f: Flags, _rid: u64, m: &Message) -> bool {
        if !matches!(t, MsgType::WebTabsRequest | MsgType::WebCmd) {
            return false;
        }
        let Message::Other(_, v) = m else {
            return true;
        };
        if f.is_response() {
            return true;
        }
        // 요청 번호가 없으면 돌려줄 곳을 알 수 없다: 버린다.
        let Some(req) = valid_req(v) else {
            return true;
        };
        // 확장 응답을 최대 10초 기다리므로 연결 스레드를 막지 않게 따로 처리한다.
        // `&self`만 있어 스레드로 넘길 수 없으니, 처리기를 `Arc`로 감싼 [`WebControlHandler`]가 쓰이는 것이 정상 경로다.
        // 여기서는(단독 사용) 직접 처리한다.
        self.run(device_id, t, v, &req);
        true
    }

    fn features(&self) -> Vec<String> {
        self.feature_names()
    }
}

/// 연결 스레드를 막지 않는 처리기: 요청마다 스레드를 하나 띄워 처리한다.
pub struct WebControlHandler(pub Arc<WebControlService>);

impl FrameHandler for WebControlHandler {
    fn on_frame(&self, device_id: &str, t: MsgType, f: Flags, _rid: u64, m: &Message) -> bool {
        if !matches!(t, MsgType::WebTabsRequest | MsgType::WebCmd) {
            return false;
        }
        let Message::Other(_, v) = m else {
            return true;
        };
        if f.is_response() {
            return true;
        }
        let Some(req) = valid_req(v) else {
            return true;
        };
        let svc = self.0.clone();
        let req2 = req.clone();
        let (d, v) = (device_id.to_string(), v.clone());
        let spawned = std::thread::Builder::new()
            .name("lb-web".into())
            .spawn(move || svc.run(&d, t, &v, &req));
        if spawned.is_err() {
            // 스레드를 못 만들면 폰이 기다리지 않게 바로 실패를 알린다.
            {
                let body = json!({"req": req2, "status": "busy", "message": "지금은 처리할 수 없어요.",
                    "enabled": self.0.enabled(), "extension": self.0.bridge.connected()});
                let (rt, body) = if t == MsgType::WebTabsRequest {
                    let mut b = body;
                    b["tabs"] = json!([]);
                    (MsgType::WebTabs, b)
                } else {
                    (MsgType::WebResult, body)
                };
                self.0
                    .sink
                    .send_ctl(device_id, rt, Message::Other(rt, body));
            }
        }
        true
    }

    fn features(&self) -> Vec<String> {
        self.0.features()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[derive(Default)]
    struct FakeSink(Mutex<Vec<(MsgType, Value)>>);
    impl Sink for FakeSink {
        fn send_ctl(&self, _d: &str, t: MsgType, m: Message) -> bool {
            if let Message::Other(_, v) = m {
                lock(&self.0).push((t, v));
            }
            true
        }
        fn send_data(&self, _d: &str, _b: Vec<u8>) -> bool {
            true
        }
        fn set_fast(&self, _on: bool) {}
    }

    struct FakeBridge {
        connected: bool,
        reply: Mutex<Result<Value, BridgeError>>,
        seen: Mutex<Vec<Value>>,
    }
    impl WebBridge for FakeBridge {
        fn connected(&self) -> bool {
            self.connected
        }
        fn request(&self, cmd: Value, _t: Duration) -> Result<Value, BridgeError> {
            lock(&self.seen).push(cmd);
            lock(&self.reply).clone()
        }
    }

    fn svc(
        on: bool,
        connected: bool,
        reply: Result<Value, BridgeError>,
    ) -> (Arc<WebControlService>, Arc<FakeBridge>, Arc<FakeSink>) {
        let b = Arc::new(FakeBridge {
            connected,
            reply: Mutex::new(reply),
            seen: Mutex::new(Vec::new()),
        });
        let s = Arc::new(FakeSink::default());
        (WebControlService::new(b.clone(), s.clone(), on), b, s)
    }

    fn cmd(s: &WebControlService, v: Value) -> Value {
        s.process(MsgType::WebCmd, &v, "r1").1
    }

    #[test]
    fn disabled_refuses_everything_and_never_reaches_the_browser() {
        let (s, b, _) = svc(false, true, Ok(json!({"status":"ok"})));
        let r = cmd(&s, json!({"req":"r1","cmd":"reload","tab_id":3}));
        assert_eq!(r["status"], "disabled");
        let (t, r) = s.process(MsgType::WebTabsRequest, &json!({"req":"r1"}), "r1");
        assert_eq!(
            (t, r["status"].as_str(), r["tabs"].as_array().map(Vec::len)),
            (MsgType::WebTabs, Some("disabled"), Some(0))
        );
        assert!(lock(&b.seen).is_empty());
    }

    #[test]
    fn pull_url_needs_the_switch_and_a_reader_and_skips_the_browser_bridge() {
        use crate::page_pull::{PageReader, Pulled};
        struct R;
        impl PageReader for R {
            fn pull(&self) -> Pulled {
                Pulled::Address {
                    address: "a.com/x".into(),
                    title: "t".into(),
                }
            }
        }
        let req = json!({"req":"r1","cmd":"pull_url","args":{}});
        let (s, b, _) = svc(true, true, Ok(json!({"status":"ok"})));
        assert_eq!(cmd(&s, req.clone())["status"], "unsupported");
        s.set_reader(Arc::new(R));
        let r = cmd(&s, req.clone());
        assert_eq!(
            (r["status"].as_str(), r["data"]["url"].as_str()),
            (Some("ok"), Some("https://a.com/x"))
        );
        assert!(lock(&b.seen).is_empty());
        let (off, _, _) = svc(false, true, Ok(json!({"status":"ok"})));
        off.set_reader(Arc::new(R));
        assert_eq!(cmd(&off, req)["status"], "disabled");
    }

    #[test]
    fn works_when_enabled_and_forwards_a_clean_command() {
        let (s, b, _) = svc(true, true, Ok(json!({"status":"ok"})));
        let r = cmd(
            &s,
            json!({"req":"r1","cmd":"click","tab_id":7,"args":{"snap":4,"el":2,"evil":"x"},"extra":1}),
        );
        assert_eq!(r["status"], "ok");
        assert_eq!(r["req"], "r1");
        assert_eq!(
            lock(&b.seen)[0],
            json!({"cmd":"click","tab_id":7,"args":{"snap":4,"el":2}})
        );
    }

    #[test]
    fn invalid_inputs_are_refused_before_the_browser() {
        let (s, b, _) = svc(true, true, Ok(json!({"status":"ok"})));
        let long = "가".repeat(501);
        let bad = [
            json!({"cmd":"nope","tab_id":1}),
            json!({"cmd":"click","tab_id":1,"args":{"snap":1,"el":0}}),
            json!({"cmd":"click","tab_id":1,"args":{"snap":1,"el":81}}),
            json!({"cmd":"click","args":{"snap":1,"el":1}}),
            json!({"cmd":"click","tab_id":-1,"args":{"snap":1,"el":1}}),
            json!({"cmd":"type","tab_id":1,"args":{"snap":1,"el":1,"text":long}}),
            json!({"cmd":"type","tab_id":1,"args":{"snap":1,"el":1,"text":"a\u{0}b"}}),
            json!({"cmd":"type","tab_id":1,"args":{"snap":1,"el":1}}),
            json!({"cmd":"scroll","tab_id":1,"args":{"dir":"left"}}),
            json!({"cmd":"scroll","tab_id":1,"args":{"dir":"down","px":0}}),
            json!({"cmd":"scroll","tab_id":1,"args":{"dir":"down","px":10001}}),
            json!({"cmd":"navigate","tab_id":1,"args":{"url":"javascript:alert(1)"}}),
            json!({"cmd":"navigate","tab_id":1,"args":{"url":"file:///c:/x"}}),
            json!({"cmd":"navigate","tab_id":1,"args":{"url":"chrome://settings"}}),
            json!({"cmd":"navigate","tab_id":1,"args":{"url":"https://a.com/ b"}}),
            json!({"cmd":"navigate","tab_id":1,"args":{"url":format!("https://a.com/{}", "a".repeat(2000))}}),
            json!({"cmd":"new_tab","args":{"url":"data:text/html,x"}}),
            json!({"cmd":"tabs","tab_id":1}),
            json!({"cmd":"reload","tab_id":1,"args":5}),
        ];
        for v in bad {
            let r = cmd(&s, v.clone());
            assert_eq!(r["status"], "invalid", "{v}");
        }
        assert!(lock(&b.seen).is_empty());
        // 경계값은 통과
        let ok500 = "가".repeat(500);
        assert_eq!(
            cmd(
                &s,
                json!({"cmd":"type","tab_id":1,"args":{"snap":1,"el":80,"text":ok500,"enter":true}})
            )["status"],
            "ok"
        );
        assert_eq!(cmd(&s, json!({"cmd":"new_tab"}))["status"], "ok");
        assert_eq!(
            cmd(
                &s,
                json!({"cmd":"new_tab","args":{"url":"https://example.com/a?b=1","window_id":2}})
            )["status"],
            "ok"
        );
        assert_eq!(
            cmd(
                &s,
                json!({"cmd":"scroll","tab_id":1,"args":{"dir":"down","px":10000}})
            )["status"],
            "ok"
        );
    }

    #[test]
    fn bridge_failures_become_results() {
        for (e, want) in [
            (BridgeError::NoExtension, "no_extension"),
            (BridgeError::Busy, "busy"),
            (BridgeError::Timeout, "timeout"),
        ] {
            let (s, _, _) = svc(true, false, Err(e));
            assert_eq!(cmd(&s, json!({"cmd":"reload","tab_id":1}))["status"], want);
        }
    }

    #[test]
    fn extension_statuses_pass_through_and_unknown_become_error() {
        for st in EXT_STATUSES {
            let (s, _, _) = svc(true, true, Ok(json!({"status":st,"message":"이유"})));
            assert_eq!(cmd(&s, json!({"cmd":"reload","tab_id":1}))["status"], st);
        }
        let (s, _, _) = svc(true, true, Ok(json!({"status":"weird"})));
        assert_eq!(
            cmd(&s, json!({"cmd":"reload","tab_id":1}))["status"],
            "error"
        );
        let (s, _, _) = svc(true, true, Ok(json!({"nostatus":1})));
        assert_eq!(
            cmd(&s, json!({"cmd":"reload","tab_id":1}))["status"],
            "error"
        );
    }

    #[test]
    fn rate_limit_120_per_minute() {
        let (s, _, _) = svc(true, true, Ok(json!({"status":"ok"})));
        let mut ok = 0;
        for _ in 0..130 {
            if cmd(&s, json!({"cmd":"reload","tab_id":1}))["status"] == "ok" {
                ok += 1;
            }
        }
        assert_eq!(ok, MAX_PER_MIN);
        assert_eq!(
            cmd(&s, json!({"cmd":"reload","tab_id":1}))["status"],
            "rate_limited"
        );
    }

    #[test]
    fn tabs_are_sanitized() {
        let many: Vec<Value> = (0..100)
            .map(|i| json!({"id":i,"window_id":1,"title":"가".repeat(300),"host":"example.com","path":"/".repeat(200),"active":i==0,"minimized":true,"url":"https://secret.example/full?token=1"}))
            .collect();
        let (s, _, _) = svc(true, true, Ok(json!({"status":"ok","data":{"tabs":many}})));
        let (t, r) = s.process(MsgType::WebTabsRequest, &json!({"req":"r1"}), "r1");
        assert_eq!(t, MsgType::WebTabs);
        let tabs = r["tabs"].as_array().unwrap();
        assert_eq!(tabs.len(), MAX_TABS);
        assert_eq!(tabs[0]["title"].as_str().unwrap().chars().count(), 120);
        assert_eq!(tabs[0]["path"].as_str().unwrap().len(), 60);
        assert!(tabs[0].get("url").is_none());
        assert_eq!(tabs[0]["minimized"], true);
    }

    #[test]
    fn snapshot_is_sanitized_and_never_carries_values() {
        let els: Vec<Value> = (1..=100)
            .map(|n| json!({"n":n,"role":if n==1 {"hacker"} else {"button"},"label":"가".repeat(100),"kind":"password","value":"비밀번호1234"}))
            .collect();
        let (s, _, _) = svc(
            true,
            true,
            Ok(
                json!({"status":"ok","data":{"snap":9,"title":"T","host":"a.com","elements":els,"value":"x"}}),
            ),
        );
        let r = cmd(&s, json!({"cmd":"snapshot","tab_id":1}));
        assert_eq!(r["status"], "ok");
        let e = r["data"]["elements"].as_array().unwrap();
        assert_eq!(e.len(), MAX_ELEMENTS);
        assert_eq!(e[0]["role"], "other");
        assert_eq!(e[1]["label"].as_str().unwrap().chars().count(), 60);
        assert!(!r.to_string().contains("비밀번호1234"));
        assert_eq!(r["data"]["snap"], 9);
    }

    #[test]
    fn screenshot_accepts_small_jpeg_only() {
        let good = json!({"status":"ok","data":{"mime":"image/jpeg","b64":"QUJD","w":300,"h":200}});
        let (s, _, _) = svc(true, true, Ok(good));
        let r = cmd(&s, json!({"cmd":"screenshot","tab_id":1}));
        assert_eq!(r["status"], "ok");
        assert_eq!(r["data"]["b64"], "QUJD");
        for bad in [
            json!({"mime":"image/png","b64":"QUJD"}),
            json!({"mime":"image/jpeg","b64":"a".repeat(60_000)}),
            json!({"mime":"image/jpeg","b64":"<script>"}),
            json!({}),
        ] {
            let (s, _, _) = svc(true, true, Ok(json!({"status":"ok","data":bad})));
            assert_eq!(
                cmd(&s, json!({"cmd":"screenshot","tab_id":1}))["status"],
                "error"
            );
        }
        // 확장이 "못 찍음"이라고 답하면 그대로 전달
        let (s, _, _) = svc(
            true,
            true,
            Ok(json!({"status":"unsupported","message":"이 상태에서는 사진을 못 찍어요"})),
        );
        let r = cmd(&s, json!({"cmd":"screenshot","tab_id":1}));
        assert_eq!(r["status"], "unsupported");
    }

    #[test]
    fn frame_handler_replies_exactly_once_and_ignores_garbage() {
        let (s, _, sink) = svc(true, true, Ok(json!({"status":"ok"})));
        let h = WebControlHandler(s.clone());
        let m = Message::Other(
            MsgType::WebCmd,
            json!({"req":"abc-1","cmd":"reload","tab_id":2}),
        );
        assert!(h.on_frame("dev", MsgType::WebCmd, Flags(0), 1, &m));
        for _ in 0..100 {
            if !lock(&sink.0).is_empty() {
                break;
            }
            std::thread::sleep(Duration::from_millis(20));
        }
        let got = lock(&sink.0).clone();
        assert_eq!(got.len(), 1);
        assert_eq!(got[0].0, MsgType::WebResult);
        assert_eq!(got[0].1["req"], "abc-1");
        // 요청 번호 없음·이상함·응답 프레임: 조용히 무시
        for v in [
            json!({"cmd":"reload","tab_id":1}),
            json!({"req":"a b","cmd":"reload"}),
            json!({"req":"x".repeat(65)}),
        ] {
            assert!(h.on_frame(
                "dev",
                MsgType::WebCmd,
                Flags(0),
                1,
                &Message::Other(MsgType::WebCmd, v)
            ));
        }
        assert!(h.on_frame("dev", MsgType::WebCmd, Flags(2), 1, &m));
        std::thread::sleep(Duration::from_millis(100));
        assert_eq!(lock(&sink.0).len(), 1);
        // 다른 유형은 처리하지 않는다
        assert!(!h.on_frame("dev", MsgType::Ping, Flags(0), 1, &m));
        assert_eq!(h.features(), vec!["web".to_string()]);
        assert_eq!(s.view().handled, 1);
    }

    #[test]
    fn largest_snapshot_and_tab_list_fit_in_one_frame() {
        let els: Vec<Value> = (1..=80)
            .map(|n| json!({"n":n,"role":"button","label":"가".repeat(60),"kind":"a".repeat(20)}))
            .collect();
        let (s, _, _) = svc(
            true,
            true,
            Ok(
                json!({"status":"ok","data":{"elements":els,"title":"가".repeat(120),"host":"a".repeat(100)}}),
            ),
        );
        let r = cmd(&s, json!({"cmd":"snapshot","tab_id":1}));
        assert_eq!(r["status"], "ok");
        assert!(
            r.to_string().len() < BODY_LIMIT / 2,
            "{}",
            r.to_string().len()
        );
        let tabs: Vec<Value> = (0..60)
            .map(|i| json!({"id":i,"title":"가".repeat(120),"host":"a".repeat(100),"path":"가".repeat(60)}))
            .collect();
        let (s, _, _) = svc(true, true, Ok(json!({"status":"ok","data":{"tabs":tabs}})));
        let (_, r) = s.process(MsgType::WebTabsRequest, &json!({"req":"r"}), "r");
        assert_eq!(r["status"], "ok");
        assert!(r.to_string().len() < BODY_LIMIT, "{}", r.to_string().len());
    }

    #[test]
    fn real_bridge_without_extension_reports_no_extension() {
        let b = TabBridge::start_ephemeral().unwrap();
        let sink = Arc::new(FakeSink::default());
        let s = WebControlService::new(Arc::new(b), sink, true);
        assert_eq!(
            cmd(&s, json!({"cmd":"reload","tab_id":1}))["status"],
            "no_extension"
        );
        assert!(!s.view().extension_connected);
    }

    fn status(diag: ExtDiag, running: Option<Vec<&str>>, n_ext: usize) -> BridgeStatus {
        BridgeStatus {
            browsers: (0..n_ext)
                .map(|i| BrowserEntry {
                    slot: i as u32 + 1,
                    id: "edge".into(),
                    name: if n_ext > 1 {
                        format!("Edge {}", i + 1)
                    } else {
                        "Edge".into()
                    },
                    connected: true,
                })
                .collect(),
            diag,
            running: running.map(|v| v.into_iter().map(String::from).collect()),
            cdp: None,
        }
    }

    #[test]
    fn why_codes_name_the_exact_next_step() {
        use ExtDiag::*;
        let w = |en: bool, stt: &str, st: &BridgeStatus| why_code(en, stt, st);
        // 스위치가 꺼져 있으면 무엇이든 그것이 이유
        assert_eq!(
            w(false, "no_extension", &status(NeverSeen, None, 0)),
            "switch_off"
        );
        assert_eq!(w(false, "ok", &status(Connected, None, 1)), "switch_off");
        // 켜져 있고 확장이 없을 때: 브라우저가 꺼짐 / 확장 미설치 / 연결이 끊김 / 암호
        assert_eq!(
            w(true, "no_extension", &status(NeverSeen, Some(vec![]), 0)),
            "browser_closed"
        );
        assert_eq!(
            w(
                true,
                "no_extension",
                &status(NeverSeen, Some(vec!["edge"]), 0)
            ),
            "ext_never"
        );
        assert_eq!(
            w(true, "no_extension", &status(NeverSeen, None, 0)),
            "ext_never"
        );
        assert_eq!(
            w(true, "no_extension", &status(Lost, Some(vec!["edge"]), 0)),
            "ext_lost"
        );
        assert_eq!(
            w(true, "no_extension", &status(Lost, Some(vec![]), 0)),
            "browser_closed"
        );
        assert_eq!(
            w(true, "no_extension", &status(BadToken, Some(vec![]), 0)),
            "ext_bad_token"
        );
        assert_eq!(
            w(true, "no_extension", &status(NoToken, None, 0)),
            "ext_no_token"
        );
        // 연결돼 있는데 탭이 없음 / 시간 초과
        assert_eq!(
            w(true, "tab_not_found", &status(Connected, None, 1)),
            "no_tab"
        );
        assert_eq!(
            w(true, "timeout", &status(Connected, None, 1)),
            "browser_slow"
        );
        assert_eq!(
            w(true, "timeout", &status(Lost, Some(vec![]), 0)),
            "browser_closed"
        );
        assert_eq!(w(true, "ok", &status(Connected, None, 1)), "");
        assert_eq!(w(true, "cdp_off", &status(Connected, None, 1)), "cdp_off");
        // 모든 코드에 쉬운 말이 있다
        for c in [
            "switch_off",
            "browser_closed",
            "ext_never",
            "ext_lost",
            "ext_no_token",
            "ext_bad_token",
            "browser_slow",
            "no_tab",
            "page_changed",
            "page_loading",
            "protected_page",
            "no_site_permission",
            "cdp_off",
            "cdp_no_browser",
            "cdp_failed",
            "cdp_starting",
        ] {
            assert!(!why_message(c).is_empty(), "{c}");
        }
    }

    #[test]
    fn fallback_failure_reasons_win_over_extension_diagnosis() {
        use ExtDiag::*;
        let with_cdp = |state: &'static str| {
            let mut st = status(NeverSeen, Some(vec!["edge"]), 0);
            st.cdp = Some(CdpView {
                state,
                allowed: true,
                browser: String::new(),
                error: String::new(),
                note: String::new(),
                mode: "",
                step: 0,
                steps: 0,
                profile_changed: false,
            });
            st
        };
        // 자동으로 전용 창을 열려다 크롬·엣지가 없다 / 실패했다 = 진짜 막힌 이유
        assert_eq!(
            why_code(true, "no_extension", &with_cdp("no_browser")),
            "cdp_no_browser"
        );
        assert_eq!(
            why_code(true, "no_extension", &with_cdp("failed")),
            "cdp_failed"
        );
        // 아직 열지 않았으면(꺼 둠·대기) 확장 쪽 진단
        assert_eq!(
            why_code(true, "no_extension", &with_cdp("stopped")),
            "ext_never"
        );
        // 여는 중이면 `loading`은 "전용 창 여는 중"
        assert_eq!(
            why_code(true, "loading", &with_cdp("starting")),
            "cdp_starting"
        );
        assert_eq!(
            why_code(true, "loading", &with_cdp("running")),
            "page_loading"
        );
    }

    #[test]
    fn status_line_reads_like_the_card_spec() {
        use ExtDiag::*;
        assert_eq!(
            status_line(&status(Connected, None, 1), true),
            "확장 연결됨: Edge 1개 · 전용 창 꺼짐"
        );
        assert!(status_line(&status(Connected, None, 2), true).contains("Edge 2개"));
        let l = status_line(&status(NeverSeen, Some(vec![]), 0), true);
        assert!(
            l.starts_with("확장 연결 안 됨") && l.contains("브라우저가 꺼져 있어요"),
            "{l}"
        );
        assert!(status_line(&status(BadToken, None, 0), true).contains("연결 암호가 달라요"));
        assert!(status_line(&status(Connected, None, 1), false).starts_with("허용 스위치 꺼짐"));
    }

    #[test]
    fn replies_carry_why_and_backends_additively() {
        let (s, _, _) = svc(true, false, Err(BridgeError::NoExtension));
        let r = s
            .process(MsgType::WebTabsRequest, &json!({"req":"r1"}), "r1")
            .1;
        assert_eq!(r["status"], "no_extension");
        assert_eq!(r["why"], "ext_never");
        assert_eq!(r["extension"], false);
        assert_eq!(r["backends"]["cdp"], "off");
        assert!(r["message"].as_str().unwrap().contains("확장"));
        let (s, _, _) = svc(false, true, Ok(json!({"status":"ok"})));
        let r = s
            .process(MsgType::WebTabsRequest, &json!({"req":"r1"}), "r1")
            .1;
        assert_eq!(r["status"], "disabled");
        assert_eq!(r["why"], "switch_off");
        // 성공에는 why 가 없다
        let (s, _, _) = svc(true, true, Ok(json!({"status":"ok","data":{"tabs":[]}})));
        let r = s
            .process(MsgType::WebTabsRequest, &json!({"req":"r1"}), "r1")
            .1;
        assert_eq!(r["status"], "ok");
        assert!(r.get("why").is_none());
        assert_eq!(r["backends"]["ext"][0]["browser"], "chrome");
    }

    /// 전용 창을 못 열면 그 구체적 이유 문장이, 재시도 중이면 진행 안내가, 창 없는 모드면 방식이 추가 필드로 간다(없던 값은 안 붙는다).
    #[test]
    fn dedicated_failure_reason_and_mode_ride_along_as_optional_fields() {
        let with = |state: &'static str, error: &str, note: &str, mode: &'static str| {
            let mut st = status(ExtDiag::NeverSeen, Some(vec!["edge"]), 0);
            st.cdp = Some(CdpView {
                state,
                allowed: true,
                browser: String::new(),
                error: error.into(),
                note: note.into(),
                mode,
                step: if state == "starting" { 2 } else { 0 },
                steps: if state == "starting" { 4 } else { 0 },
                profile_changed: state == "running",
            });
            st
        };
        let st = with(
            "failed",
            "Edge: 바로 꺼짐(코드 0) · Edge 새 프로필: 준비 시간 초과",
            "",
            "",
        );
        let mut m = json!({});
        decorate(&mut m, "cdp_failed", &st);
        assert_eq!(
            m["why_detail"],
            "Edge: 바로 꺼짐(코드 0) · Edge 새 프로필: 준비 시간 초과"
        );
        assert!(m.get("dedicated_mode").is_none());
        // 재시도 중
        let st = with("starting", "", "새 프로필로 다시 여는 중이에요.", "");
        let mut m = json!({});
        decorate(&mut m, "cdp_starting", &st);
        assert_eq!(m["why_detail"], "새 프로필로 다시 여는 중이에요.");
        assert_eq!(m["why_step"], "2/4");
        assert!(m.get("profile_changed").is_none());
        // 다른 이유에는 붙이지 않는다
        let mut m = json!({});
        decorate(&mut m, "no_tab", &with("failed", "x", "", ""));
        assert!(m.get("why_detail").is_none());
        // 창 없는 모드로 떠 있음
        let st = with("running", "", "", "headless");
        let mut m = json!({});
        decorate(&mut m, "", &st);
        assert_eq!(m["dedicated_mode"], "headless");
        assert!(m.get("why_detail").is_none());
        // 새 프로필로 바뀐 뒤 떠 있으면 알림, 단계는 안 붙는다
        assert_eq!(m["profile_changed"], true);
        assert!(m.get("why_step").is_none());
        // 아주 긴 이유는 잘린다
        let long = "가".repeat(500);
        let st = with("failed", &long, "", "");
        assert!(cdp_detail(&st).chars().count() <= 200);
        // 노트북 화면용 상태에도 같은 문장
        let (s, _, _) = svc(true, false, Err(BridgeError::NoExtension));
        let v = s.view();
        assert_eq!(
            (v.dedicated_detail.as_str(), v.dedicated_mode.as_str()),
            ("", "")
        );
    }

    #[test]
    fn namespaced_tab_ids_and_dedicated_command_are_accepted() {
        let big = (255i64 << 32) | 7;
        let (_, w) = parse_cmd(&json!({"cmd":"reload","tab_id":big})).unwrap();
        assert_eq!(w["tab_id"], big);
        assert!(parse_cmd(&json!({"cmd":"reload","tab_id": 1i64 << 41})).is_err());
        let (c, w) =
            parse_cmd(&json!({"cmd":"open_dedicated","args":{"url":"https://example.com/"}}))
                .unwrap();
        assert_eq!(c, "open_dedicated");
        assert!(w.get("tab_id").is_none());
        assert_eq!(w["args"]["url"], "https://example.com/");
        assert!(parse_cmd(&json!({"cmd":"open_dedicated","args":{"url":"javascript:1"}})).is_err());
        // trusted 클릭 옵션은 불리언만 전달
        let (_, w) =
            parse_cmd(&json!({"cmd":"click","tab_id":1,"args":{"snap":3,"el":2,"trusted":true}}))
                .unwrap();
        assert_eq!(w["args"]["trusted"], true);
    }

    #[test]
    fn tab_list_keeps_browser_grouping_fields_only_in_safe_form() {
        let t = sanitize_tabs(&json!({"tabs":[
            {"id": 4294967297i64, "browser":"Edge<script>", "browser_name":"Edge 1", "backend":"cdp", "title":"a"},
            {"id": 2, "title":"b"}
        ]}));
        assert!(!t[0]["browser"].as_str().unwrap().contains('<'));
        assert_eq!(t[0]["backend"], "cdp");
        assert_eq!(t[0]["browser_name"], "Edge 1");
        assert_eq!(t[1]["backend"], "ext");
        assert_eq!(t[1]["browser"], "");
    }
}
