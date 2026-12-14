//! 폰에서 노트북 브라우저 "안쪽"을 조작한다(웹 조작, 규격 2.10, 메시지 0x0701~0x0704).
//! 화면 좌표를 쓰지 않는다: 브라우저 확장([`crate::tab_bridge`]의 `/cmd`·`/result`)이 페이지의 요소를 직접 찾아 누르고, 글자를 넣고, 스크롤한다.
//! 그래서 브라우저 창이 최소화돼 있어도, 다른 프로그램을 쓰는 중에도 동작한다(실제 크롬·엣지에서의 동작은 실기기 미확인).
//!
//! 규칙(모두 시험으로 확인): 사용자가 스위치를 켠 때만(기본 꺼짐, 꺼져 있으면 `disabled`), 등록된 기기의 요청만(`FrameHandler`가 등록 기기에서만 불린다),
//! 분당 120개까지, 글자 500자·주소 2000자 이하(http/https만), 확장이 없으면 `no_extension`, 10초 안에 결과가 없으면 `timeout`.
//! 요청마다 반드시 결과 하나가 폰으로 돌아간다(성공·실패·시간 초과 모두). 입력한 글자·페이지 내용은 로그에 남기지 않는다.
//! 확장이 돌려준 값은 그대로 믿지 않고 모양·길이를 다시 검사해(`sanitize_*`) 폰으로 보낸다.
use crate::link::FrameHandler;
use crate::screen_source::Sink;
use crate::tab_bridge::{BridgeError, TabBridge};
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
pub const MAX_TABS: usize = 50;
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
    fn connected(&self) -> bool;
    fn request(&self, cmd: Value, timeout: Duration) -> Result<Value, BridgeError>;
}

impl WebBridge for TabBridge {
    fn connected(&self) -> bool {
        self.extension_connected()
    }
    fn request(&self, cmd: Value, timeout: Duration) -> Result<Value, BridgeError> {
        TabBridge::request(self, cmd, timeout)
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
}

pub struct WebControlService {
    bridge: Arc<dyn WebBridge>,
    sink: Arc<dyn Sink>,
    enabled: AtomicBool,
    recent: Mutex<VecDeque<Instant>>,
    inflight: AtomicUsize,
    handled: AtomicU64,
    last: Mutex<String>,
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
    let needs_tab = !matches!(cmd.as_str(), "new_tab");
    match cmd.as_str() {
        "snapshot" | "reload" | "back" | "forward" | "close_tab" | "screenshot" | "new_tab" => {}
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
    if cmd == "new_tab" {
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
                .filter(|w| (0..=i64::from(i32::MAX)).contains(w))
                .ok_or("window_id 값이 올바르지 않아요.")?;
            args.insert("window_id".into(), w.into());
        }
    }
    let mut wire = json!({"cmd": cmd, "args": Value::Object(args)});
    if needs_tab {
        let t = v
            .get("tab_id")
            .and_then(Value::as_i64)
            .filter(|t| (0..=i64::from(i32::MAX)).contains(t))
            .ok_or("대상 탭이 없어요.")?;
        wire["tab_id"] = t.into();
    }
    Ok((cmd, wire))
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

const EXT_STATUSES: [&str; 9] = [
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
        })
    }

    pub fn set_enabled(&self, on: bool) {
        self.enabled.store(on, Ordering::Relaxed);
    }

    pub fn enabled(&self) -> bool {
        self.enabled.load(Ordering::Relaxed)
    }

    pub fn view(&self) -> WebView {
        WebView {
            enabled: self.enabled(),
            extension_connected: self.bridge.connected(),
            handled: self.handled.load(Ordering::Relaxed),
            last: lock(&self.last).clone(),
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
            let mut m = json!({"req": req, "status": status, "message": msg,
                "enabled": self.enabled(), "extension": self.bridge.connected()});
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
        let mut m = json!({"req": req, "status": status, "enabled": true, "extension": true});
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
        vec!["web".to_string()]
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
        let many: Vec<Value> = (0..70)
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
}
