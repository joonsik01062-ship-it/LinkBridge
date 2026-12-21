//! 웹 조작의 두 번째 길: "전용 창"(Chrome DevTools Protocol, CDP).
//!
//! 브라우저 확장을 설치하지 않아도 되도록, 앱이 크롬·엣지(Chromium)를 **따로 띄운다**:
//! * 자기 프로필 폴더(`--user-data-dir=<앱 데이터>/cdp-profile`; 사용자의 평소 로그인·기록과 섞이지 않는다),
//! * `--remote-debugging-port=0`(운영체제가 고른 임의 포트, 127.0.0.1에만; 고른 포트는 프로필 폴더의 `DevToolsActivePort` 파일에서 읽는다),
//! * 창은 화면 밖(-32000,-32000)에 두되 숨기거나 최소화하지 않고, 백그라운드 절전 기능을 꺼서 **계속 활성 상태**로 둔다.
//!
//! 그리고 WebSocket(`ws://127.0.0.1:<포트>/devtools/browser/<id>`, 평문)으로 CDP를 말한다: 탭 목록 `Target.getTargets`, 이동 `Page.navigate`,
//! 요소 찾기 `Runtime.evaluate`(확장과 같은 `extension/chromium/page.js` 함수를 재사용), 누르기 `Input.dispatchMouseEvent`(브라우저가 만든 진짜 마우스 이벤트),
//! 글자 `Input.insertText`, 사진 `Page.captureScreenshot`. 결과는 확장과 같은 모양(`{status, message, data}`)이라 폰 화면이 두 길을 똑같이 쓴다.
//!
//! 안전: 127.0.0.1 외에는 접속하지 않는다(포트를 LAN에 열지 않는다). 포트는 **우리가 만든 프로필 폴더의 `DevToolsActivePort` 파일**에서만 읽고(다른 곳에서 받은 포트는 안 쓴다),
//! 우리가 띄운 자식 프로세스가 살아 있는 동안만 쓴다. 그 브라우저가 실제로 CDP 에 답하는지는 **무작위 표식**(`about:blank#lb-<무작위>`)으로 확인한다:
//! 시작 주소로 열린 탭이 보이거나, 우리가 표식 주소로 만든 탭이 목록에 보여야 한다. 정지하거나 앱이 끝나면 우리가 띄운 브라우저를 닫는다.
//! (한계: 같은 사용자 계정의 다른 프로그램이 프로필 폴더를 고쳐 쓰는 경우까지는 막지 못한다.)
//! 입력한 글자·페이지 내용은 로그에 남기지 않는다. 실제 크롬·엣지에서의 동작은 실기기 미확인.
use serde_json::{json, Map, Value};
use std::collections::HashMap;
use std::net::{Ipv4Addr, SocketAddrV4, TcpStream};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicU8, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};
use tungstenite::protocol::WebSocketConfig;
use tungstenite::{Message, WebSocket};

/// 탭 번호의 이름 공간 번호(확장 인스턴스는 1부터 쓰므로 겹치지 않는다).
pub const CDP_SLOT: u32 = 255;
/// 한 번 부르는 시간 상한.
const CALL_TIMEOUT: Duration = Duration::from_secs(10);
/// 브라우저 한 번 띄우는 데 기다리는 시간(느린 PC·백신 검사로 첫 실행이 오래 걸릴 수 있다).
const LAUNCH_TIMEOUT: Duration = Duration::from_secs(30);
/// 여러 방법을 차례로 시도할 때 새 시도를 시작하는 마지막 시각(처음부터의 경과).
const LAUNCH_BUDGET: Duration = Duration::from_secs(75);
const MAX_WS_MESSAGE: usize = 4 << 20;
const SHOT_B64_MAX: usize = 48_000;
/// 사진 줄이기 계획: (폭, JPEG 품질).
pub const SHOT_STEPS: [(u32, u32); 4] = [(480, 55), (400, 45), (320, 40), (240, 35)];

/// 페이지 안에서 실행하는 함수 모음(확장과 같은 원본 하나를 쓴다).
const PAGE_JS: &str = include_str!("../../../extension/chromium/page.js");

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

// ───────────── 순수 함수(시험 대상) ─────────────

/// 요청 한 줄(JSON 텍스트). `session`이 있으면 그 탭 세션에 보낸다(flatten 모드).
pub fn build_request(id: u64, method: &str, params: Value, session: Option<&str>) -> String {
    let mut m = Map::new();
    m.insert("id".into(), id.into());
    m.insert("method".into(), method.into());
    m.insert("params".into(), params);
    if let Some(s) = session {
        m.insert("sessionId".into(), s.into());
    }
    Value::Object(m).to_string()
}

/// 받은 한 줄을 갈라 본 것.
#[derive(Debug, PartialEq)]
pub enum Incoming {
    Response {
        id: u64,
        result: Result<Value, String>,
    },
    Event {
        method: String,
        session: Option<String>,
    },
    Other,
}

pub fn parse_incoming(text: &str) -> Incoming {
    let Ok(v) = serde_json::from_str::<Value>(text) else {
        return Incoming::Other;
    };
    if let Some(id) = v.get("id").and_then(Value::as_u64) {
        let result = match v.get("error") {
            Some(e) => Err(e
                .get("message")
                .and_then(Value::as_str)
                .unwrap_or("CDP error")
                .chars()
                .take(100)
                .collect()),
            None => Ok(v.get("result").cloned().unwrap_or_else(|| json!({}))),
        };
        return Incoming::Response { id, result };
    }
    if let Some(m) = v.get("method").and_then(Value::as_str) {
        return Incoming::Event {
            method: m.to_string(),
            session: v
                .get("sessionId")
                .and_then(Value::as_str)
                .map(str::to_string),
        };
    }
    Incoming::Other
}

/// `DevToolsActivePort` 파일: 첫 줄 포트, 둘째 줄 `/devtools/browser/<id>`. 모양이 이상하면 `None`.
pub fn parse_devtools_active_port(content: &str) -> Option<(u16, String)> {
    let mut it = content.lines();
    let port: u16 = it.next()?.trim().parse().ok().filter(|p| *p != 0)?;
    let path = it.next()?.trim();
    let id = path.strip_prefix("/devtools/browser/")?;
    let ok = !id.is_empty()
        && id.len() <= 80
        && id
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || c == b'-' || c == b'_');
    ok.then(|| (port, path.to_string()))
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Target {
    pub id: String,
    pub title: String,
    pub url: String,
}

/// `Target.getTargets`의 결과에서 조작할 수 있는 "페이지" 탭만 고른다(개발자 도구·확장·서비스 워커 등 제외).
pub fn page_targets(result: &Value) -> Vec<Target> {
    result
        .get("targetInfos")
        .and_then(Value::as_array)
        .map(Vec::as_slice)
        .unwrap_or(&[])
        .iter()
        .filter(|t| t.get("type").and_then(Value::as_str) == Some("page"))
        .filter_map(|t| {
            let id = t.get("targetId")?.as_str()?.to_string();
            let url = t.get("url").and_then(Value::as_str).unwrap_or("");
            if url.starts_with("devtools://") || url.starts_with("chrome-extension://") {
                return None;
            }
            let title = t.get("title").and_then(Value::as_str).unwrap_or("");
            Some(Target {
                id,
                title: title.to_string(),
                url: url.to_string(),
            })
        })
        .collect()
}

/// 우리가 띄운 브라우저인가: 시작 표식이 어느 탭 주소에 들어 있다.
pub fn nonce_present(targets: &[Target], nonce: &str) -> bool {
    !nonce.is_empty() && targets.iter().any(|t| t.url.contains(nonce))
}

/// 조작하면 안 되는 주소(`chrome://`, 확장, 웹 스토어, 빈 페이지 등 `http(s)`가 아닌 것).
pub fn is_protected_url(u: &str) -> bool {
    let low = u.to_ascii_lowercase();
    if !(low.starts_with("http://") || low.starts_with("https://")) {
        return true;
    }
    let host = describe_url(u).0;
    host == "chromewebstore.google.com"
        || (host == "chrome.google.com" && low.contains("/webstore"))
        || (host == "microsoftedge.microsoft.com" && low.contains("/addons"))
}

/// (도메인, 경로 일부): `?`·`#` 뒤는 폰에 보내지 않는다.
pub fn describe_url(u: &str) -> (String, String) {
    let clip = |s: &str, n: usize| -> String {
        s.chars()
            .map(|c| if c.is_control() { ' ' } else { c })
            .take(n)
            .collect()
    };
    let Some((scheme, rest)) = u.split_once("://") else {
        return (
            clip(u.split(['?', '#']).next().unwrap_or(""), 100),
            String::new(),
        );
    };
    let rest = rest.split(['?', '#']).next().unwrap_or("");
    let (host, path) = match rest.find('/') {
        Some(i) => (&rest[..i], &rest[i..]),
        None => (rest, ""),
    };
    let host = host.rsplit('@').next().unwrap_or(host);
    if scheme == "http" || scheme == "https" {
        (
            clip(host, 100),
            if path == "/" {
                String::new()
            } else {
                clip(path, 60)
            },
        )
    } else {
        (clip(&format!("{scheme}://{host}"), 100), String::new())
    }
}

/// 크롬·엣지가 있을 만한 경로(앞쪽이 우선). 윈도는 엣지 먼저. `env`는 환경 변수 읽기, `os`는 `std::env::consts::OS`.
pub fn browser_candidates(os: &str, env: &dyn Fn(&str) -> Option<String>) -> Vec<PathBuf> {
    let mut v: Vec<PathBuf> = Vec::new();
    match os {
        "windows" => {
            let rel_edge = r"Microsoft\Edge\Application\msedge.exe";
            let rel_chrome = r"Google\Chrome\Application\chrome.exe";
            for k in ["ProgramFiles(x86)", "ProgramFiles", "LOCALAPPDATA"] {
                if let Some(b) = env(k).filter(|s| !s.is_empty()) {
                    v.push(Path::new(&b).join(rel_edge));
                }
            }
            for k in ["ProgramFiles", "ProgramFiles(x86)", "LOCALAPPDATA"] {
                if let Some(b) = env(k).filter(|s| !s.is_empty()) {
                    v.push(Path::new(&b).join(rel_chrome));
                }
            }
        }
        "macos" => {
            for p in [
                "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge",
                "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
                "/Applications/Chromium.app/Contents/MacOS/Chromium",
            ] {
                v.push(PathBuf::from(p));
            }
        }
        _ => {
            let path = env("PATH").unwrap_or_default();
            for name in [
                "microsoft-edge",
                "microsoft-edge-stable",
                "google-chrome",
                "google-chrome-stable",
                "chromium",
                "chromium-browser",
            ] {
                for d in path.split(':').filter(|d| !d.is_empty()) {
                    v.push(Path::new(d).join(name));
                }
            }
        }
    }
    v
}

/// 경로의 파일 이름으로 브라우저 이름을 짐작한다(`edge`·`chrome`·`chromium`).
pub fn kind_of_path(p: &Path) -> &'static str {
    let n = p
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or("")
        .to_ascii_lowercase();
    if n.contains("edge") {
        "edge"
    } else if n.contains("chromium") {
        "chromium"
    } else {
        "chrome"
    }
}

/// 이 컴퓨터의 브라우저 파일. `kind`가 `edge`·`chrome`이면 그 종류만, 빈 문자열이면 앞 순위부터 아무거나.
pub fn find_browser(kind: &str) -> Option<PathBuf> {
    let env = |k: &str| std::env::var(k).ok();
    browser_candidates(std::env::consts::OS, &env)
        .into_iter()
        .filter(|p| kind.is_empty() || kind_of_path(p) == kind)
        .find(|p| p.is_file())
}

/// 사용자의 평소 브라우저 창에서 주소를 연다(`edge://extensions` 같은 안내용). 우리 전용 프로필이 아니다.
pub fn open_in_browser(kind: &str, url: &str) -> bool {
    let Some(exe) = find_browser(kind) else {
        return false;
    };
    Command::new(exe)
        .arg(url)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .is_ok()
}

/// 브라우저를 띄울 때 넘길 인자. 시작 주소는 마지막(표식 포함).
pub fn launch_args(profile: &Path, nonce: &str) -> Vec<String> {
    launch_args_for(profile, nonce, false)
}

/// [`launch_args`]의 일반형. `headless`면 창이 없는 모드(`--headless=new`)로 띄운다(창 위치 인자는 뺀다).
pub fn launch_args_for(profile: &Path, nonce: &str, headless: bool) -> Vec<String> {
    let mut v = vec![
        format!("--user-data-dir={}", profile.display()),
        "--remote-debugging-port=0".into(),
        "--remote-debugging-address=127.0.0.1".into(),
        "--no-first-run".into(),
        "--no-default-browser-check".into(),
        "--disable-background-timer-throttling".into(),
        "--disable-renderer-backgrounding".into(),
        "--disable-backgrounding-occluded-windows".into(),
        "--disable-features=CalculateNativeWinOcclusion".into(),
    ];
    if headless {
        v.push("--headless=new".into());
    } else {
        v.push("--window-position=-32000,-32000".into());
    }
    v.push("--window-size=1280,800".into());
    v.push(format!("about:blank#lb-{nonce}"));
    v
}

/// 띄우기 시도 한 번의 계획.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Step {
    /// 쓸 브라우저(후보 목록의 번호).
    pub exe: usize,
    /// 새 프로필 폴더를 쓰나(`false`면 지금 쓰던 폴더).
    pub new_profile: bool,
    /// 창이 없는 모드인가.
    pub headless: bool,
}

/// 순서: 같은 브라우저(지금 프로필) → 같은 브라우저(새 프로필) → 다른 브라우저(새 프로필) → 창 없는 모드(브라우저마다).
/// `n`은 쓸 수 있는 브라우저 종류 수(1 이상).
pub fn launch_plan(n: usize) -> Vec<Step> {
    let n = n.clamp(1, 2);
    let mut v = vec![
        Step {
            exe: 0,
            new_profile: false,
            headless: false,
        },
        Step {
            exe: 0,
            new_profile: true,
            headless: false,
        },
    ];
    for exe in 1..n {
        v.push(Step {
            exe,
            new_profile: true,
            headless: false,
        });
    }
    for exe in 0..n {
        v.push(Step {
            exe,
            new_profile: true,
            headless: true,
        });
    }
    v
}

/// 폴더 이름 `<기본>-<번호>`의 번호(기본 이름이 다르거나 번호가 숫자가 아니면 `None`).
pub fn profile_suffix(base_name: &str, entry: &str) -> Option<u32> {
    let rest = entry.strip_prefix(base_name)?.strip_prefix('-')?;
    if rest.is_empty() || rest.len() > 9 || !rest.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    rest.parse().ok()
}

/// 기본 프로필 옆의 번호 붙은 폴더들(번호 큰 것부터).
fn numbered_profiles(base: &Path) -> Vec<(u32, PathBuf)> {
    let (Some(parent), Some(name)) = (base.parent(), base.file_name().and_then(|s| s.to_str()))
    else {
        return Vec::new();
    };
    let mut v: Vec<(u32, PathBuf)> = std::fs::read_dir(parent)
        .into_iter()
        .flatten()
        .flatten()
        .filter_map(|e| {
            let n = profile_suffix(name, e.file_name().to_str()?)?;
            e.path().is_dir().then(|| (n, e.path()))
        })
        .collect();
    v.sort_by_key(|b| std::cmp::Reverse(b.0));
    v
}

/// 새 프로필 폴더 경로: 가장 큰 번호 + 1.
fn next_profile(base: &Path) -> PathBuf {
    let n = numbered_profiles(base).first().map_or(1, |(n, _)| n + 1);
    let name = base
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or("cdp-profile");
    base.with_file_name(format!("{name}-{n}"))
}

/// 시도 이름표(실패 이유 문장에 쓴다): "Edge", "Edge 새 프로필", "Chrome 창 없는 모드".
pub fn attempt_label(kind: &str, new_profile: bool, headless: bool) -> String {
    let k = match kind {
        "edge" => "Edge",
        "chromium" => "Chromium",
        _ => "Chrome",
    };
    let mut s = k.to_string();
    if headless {
        s.push_str(" 창 없는 모드");
    } else if new_profile {
        s.push_str(" 새 프로필");
    }
    s
}

/// 실패한 시도들을 한 문장으로(개인 경로 없음, 길면 자른다).
pub fn summarize_failures(log: &[String]) -> String {
    let s = log.join(" · ");
    if s.chars().count() > 200 {
        let mut t: String = s.chars().take(199).collect();
        t.push('…');
        t
    } else {
        s
    }
}

/// 전용 창을 화면에 보이게(`true`) 하거나 화면 밖으로 숨길(`false`) 때 `Browser.setWindowBounds`에 넘길 `bounds`.
/// 숨김은 띄울 때와 같은 좌표(-32000,-32000)로 돌려보내고, 보임은 평범한 데스크톱 위치와 크기다.
pub fn window_bounds(visible: bool) -> Value {
    if visible {
        json!({"left": 80, "top": 60, "width": 1280, "height": 800, "windowState": "normal"})
    } else {
        json!({"left": -32000, "top": -32000, "windowState": "normal"})
    }
}

/// 페이지 안에서 실행할 식: `page.js`의 함수 전체 + `함수이름(인자…)` 호출. 인자는 JSON으로만 들어가므로 글자가 코드로 해석되지 않는다.
pub fn page_expression(func: &str, args: &[Value]) -> String {
    let src = PAGE_JS.replace("export function ", "function ");
    let a: Vec<String> = args.iter().map(Value::to_string).collect();
    format!("(function(){{{src}\nreturn {func}({});}})()", a.join(","))
}

/// 사진 한 단계: 보이는 영역(css 픽셀) 폭 `vw`를 `target_w`로 줄이는 배율과 결과 크기.
pub fn shot_scale(vw: f64, vh: f64, target_w: u32) -> (f64, u32, u32) {
    let w = f64::from(target_w).min(vw.max(1.0));
    let scale = w / vw.max(1.0);
    (
        scale,
        w.round() as u32,
        (vh * scale).round().max(1.0) as u32,
    )
}

/// 이름 -> 번호 대응(탭 번호는 `u32`, CDP 탭 id는 문자열). 번호는 다시 쓰지 않는다.
#[derive(Default)]
pub struct IdMap {
    by_target: HashMap<String, u32>,
    by_id: HashMap<u32, String>,
    next: u32,
}

impl IdMap {
    pub fn id_for(&mut self, target: &str) -> u32 {
        if let Some(i) = self.by_target.get(target) {
            return *i;
        }
        self.next += 1;
        self.by_target.insert(target.to_string(), self.next);
        self.by_id.insert(self.next, target.to_string());
        self.next
    }
    pub fn target_of(&self, id: u32) -> Option<&str> {
        self.by_id.get(&id).map(String::as_str)
    }
}

fn res(status: &str, message: &str, data: Option<Value>) -> Value {
    let mut r = json!({"status": status});
    if !message.is_empty() {
        r["message"] = message.chars().take(100).collect::<String>().into();
    }
    if let Some(d) = data {
        r["data"] = d;
    }
    r
}
fn ok(data: Option<Value>) -> Value {
    res("ok", "", data)
}

/// 윈도 `tasklist /NH /FO CSV` 출력에서 돌고 있는 브라우저 종류를 찾는다.
pub fn parse_tasklist(out: &str) -> Vec<&'static str> {
    let low = out.to_ascii_lowercase();
    let mut v = Vec::new();
    if low.contains("\"msedge.exe\"") {
        v.push("edge");
    }
    if low.contains("\"chrome.exe\"") {
        v.push("chrome");
    }
    v
}

/// 지금 돌고 있는 브라우저 종류(`edge`·`chrome`). 알 수 없으면 `None`. 명령 실행이 막혀도 기능에는 영향 없다(안내 문구만 덜 정확해진다).
pub fn running_browsers() -> Option<Vec<&'static str>> {
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        let o = Command::new("tasklist")
            .args(["/NH", "/FO", "CSV"])
            .creation_flags(0x0800_0000)
            .output()
            .ok()?;
        Some(parse_tasklist(&String::from_utf8_lossy(&o.stdout)))
    }
    #[cfg(not(windows))]
    {
        None
    }
}

// ───────────── 연결 ─────────────

/// 브라우저 하나에 대한 WebSocket 한 줄(요청 하나씩 차례로).
struct Conn {
    ws: WebSocket<TcpStream>,
    next_id: u64,
}

impl Conn {
    fn connect(port: u16, path: &str) -> Result<Conn, String> {
        Conn::connect_within(port, path, Duration::from_secs(3))
    }

    fn connect_within(port: u16, path: &str, wait: Duration) -> Result<Conn, String> {
        let addr = SocketAddrV4::new(Ipv4Addr::LOCALHOST, port);
        let s = TcpStream::connect_timeout(&addr.into(), wait)
            .map_err(|e| format!("연결 실패: {e}"))?;
        let _ = s.set_read_timeout(Some(CALL_TIMEOUT));
        let _ = s.set_write_timeout(Some(CALL_TIMEOUT));
        let _ = s.set_nodelay(true);
        let url = format!("ws://127.0.0.1:{port}{path}");
        let cfg = WebSocketConfig::default().max_message_size(Some(MAX_WS_MESSAGE));
        let (ws, _) = tungstenite::client::client_with_config(url, s, Some(cfg))
            .map_err(|e| format!("핸드셰이크 실패: {e}"))?;
        Ok(Conn { ws, next_id: 0 })
    }

    fn call(
        &mut self,
        method: &str,
        params: Value,
        session: Option<&str>,
        timeout: Duration,
    ) -> Result<Value, String> {
        self.next_id += 1;
        let id = self.next_id;
        self.ws
            .send(Message::text(build_request(id, method, params, session)))
            .map_err(|e| format!("보내기 실패: {e}"))?;
        let end = Instant::now() + timeout;
        loop {
            let left = end.saturating_duration_since(Instant::now());
            if left.is_zero() {
                return Err("timeout".into());
            }
            let _ = self.ws.get_ref().set_read_timeout(Some(left));
            match self.ws.read() {
                Ok(Message::Text(t)) => match parse_incoming(t.as_str()) {
                    Incoming::Response { id: rid, result } if rid == id => return result,
                    _ => {}
                },
                Ok(Message::Close(_)) => return Err("closed".into()),
                Ok(_) => {}
                Err(tungstenite::Error::Io(e))
                    if matches!(
                        e.kind(),
                        std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut
                    ) =>
                {
                    return Err("timeout".into())
                }
                Err(e) => return Err(format!("읽기 실패: {e}")),
            }
        }
    }
}

struct Running {
    /// 우리가 띄운 자식. `None`이면 이전에 띄워 남아 있던 브라우저를 다시 이어 쓰는 것(프로세스를 우리가 들고 있지 않다).
    child: Option<Child>,
    port: u16,
    path: String,
    kind: &'static str,
    /// `normal`(창 있음) · `headless`(창 없는 모드).
    mode: &'static str,
    conn: Option<Conn>,
}

/// 그 프로필 폴더를 지금 브라우저가 쓰고 있는가(쓰고 있으면 지우지 않는다):
/// 남은 `DevToolsActivePort` 의 포트가 열려 있거나, 유닉스의 `SingletonLock`, 윈도의 잠긴 `lockfile` 이 있을 때.
fn profile_in_use(dir: &Path) -> bool {
    if let Some((port, _)) = std::fs::read_to_string(dir.join("DevToolsActivePort"))
        .ok()
        .and_then(|c| parse_devtools_active_port(&c))
    {
        if port_alive(port) {
            return true;
        }
    }
    let sl = dir.join("SingletonLock");
    if std::fs::symlink_metadata(&sl).is_ok() {
        // 유닉스의 SingletonLock 은 "호스트-PID" 를 가리키는 심볼릭 링크다. 브라우저가 비정상 종료하면 낡은 링크가 남으므로
        // 그 PID 가 확실히 죽어 있을 때만 '안 쓰는 중'으로 본다(읽거나 확인하지 못하면 보호한다).
        let pid = std::fs::read_link(&sl)
            .ok()
            .and_then(|t| singleton_lock_pid(&t.to_string_lossy()));
        return pid.is_none_or(pid_maybe_alive);
    }
    let lf = dir.join("lockfile");
    lf.exists() && std::fs::OpenOptions::new().append(true).open(&lf).is_err()
}

/// `SingletonLock` 링크 대상("호스트이름-PID")에서 PID 를 읽는다.
fn singleton_lock_pid(target: &str) -> Option<u32> {
    target
        .rsplit_once('-')?
        .1
        .trim()
        .parse()
        .ok()
        .filter(|p| *p > 0)
}

/// 그 PID 의 프로세스가 살아 있을 수 있는가(확인할 방법이 없는 곳에서는 살아 있다고 본다).
/// 리눅스는 `/proc`, 그 밖의 유닉스(맥)는 `kill -0`(시그널을 보내지 않는 존재 확인): **'No such process' 로 확실히 죽었을 때만** 거짓.
/// 윈도는 `SingletonLock` 을 쓰지 않아 늘 참.
fn pid_maybe_alive(pid: u32) -> bool {
    if cfg!(target_os = "linux") {
        Path::new(&format!("/proc/{pid}")).exists()
    } else if cfg!(unix) {
        match std::process::Command::new("kill")
            .arg("-0")
            .arg(pid.to_string())
            .output()
        {
            Ok(o) => !kill_says_dead(o.status.success(), &String::from_utf8_lossy(&o.stderr)),
            Err(_) => true,
        }
    } else {
        true
    }
}

/// `kill -0` 결과가 '그런 프로세스 없음'인가(권한 거부 등 다른 실패는 살아 있다고 본다).
#[cfg_attr(not(unix), allow(dead_code))]
fn kill_says_dead(success: bool, stderr: &str) -> bool {
    !success && stderr.to_ascii_lowercase().contains("no such process")
}

/// 127.0.0.1 의 그 포트가 아직 열려 있는가(이어 쓰는 브라우저가 살아 있는지).
fn port_alive(port: u16) -> bool {
    let addr = SocketAddrV4::new(Ipv4Addr::LOCALHOST, port);
    TcpStream::connect_timeout(&addr.into(), Duration::from_millis(500)).is_ok()
}

#[derive(Default)]
struct State {
    run: Option<Running>,
    ids: IdMap,
    last_err: Option<CdpError>,
}

/// 시작하지 못한 이유.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CdpError {
    NotAllowed,
    NoBrowser,
    Failed(String),
    /// 여는 도중 [`CdpBackend::stop`] 이 불러 중단했다(실패가 아니다: 이유 문장을 남기지 않는다).
    Cancelled,
}

/// 화면·폰에 알릴 상태.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
pub struct CdpView {
    /// `off`(허용 안 함) · `starting`(띄우는 중) · `stopped` · `running` · `no_browser` · `failed`
    pub state: &'static str,
    pub allowed: bool,
    /// 띄운 브라우저 종류(`edge`·`chrome`·`chromium`), 없으면 빈 문자열.
    pub browser: String,
    pub error: String,
    /// 띄우는 중일 때의 진행 안내(예: "새 프로필로 다시 여는 중"), 아니면 빈 문자열.
    pub note: String,
    /// 떠 있을 때 `normal`(창 있음) · `headless`(창 없는 모드), 아니면 빈 문자열.
    pub mode: &'static str,
    /// 띄우는 중일 때의 진행 단계(1부터; 0이면 아직 모르거나 띄우는 중이 아님). 선택 필드: 옛 상대는 모른다.
    pub step: u8,
    /// 띄우는 중일 때 시도할 수 있는 전체 단계 수(예: 4), 모르면 0.
    pub steps: u8,
    /// 직전 프로필을 못 써서 새 프로필로 바뀌었다(사이트에 다시 로그인해야 한다).
    pub profile_changed: bool,
}

/// 전용 창 하나를 관리한다(한 번에 한 개).
pub struct CdpBackend {
    profile_dir: PathBuf,
    allowed: AtomicBool,
    /// 지금 브라우저를 띄우는 중(시작에 최대 20초: 이 동안 `st`는 잠겨 있으니 상태 확인은 잠그지 않고 이 표시만 본다).
    starting: AtomicBool,
    /// 사용자가 노트북에서 [전용 창 닫기]를 눌렀다: 다시 열라는 요청이 올 때까지 자동 폴백이 창을 다시 띄우지 않는다.
    auto_off: AtomicBool,
    /// 전용 창을 화면에 보이게 해 둔 상태(띄우면 항상 화면 밖에서 시작한다).
    visible: AtomicBool,
    st: Mutex<State>,
    /// 띄우는 동안의 진행 안내.
    note: Mutex<String>,
    /// 띄우기 중단 세대: [`stop`](Self::stop) 이 올린다. 띄우던 쪽은 시작할 때의 값과 다르면 즉시 그만두고 띄운 것을 닫는다.
    cancel_gen: AtomicU64,
    /// 취소(stop) 뒤에 들어온 열기 요청을 기억한다: 띄우던 쪽이 끝나면 한 번 더 띄운다(그냥 무시하면 취소 직후 '다시 열기'가 사라진다).
    restart_wanted: AtomicBool,
    /// 지금 도는 `start_async` 가 시작할 때의 `cancel_gen`(그 뒤 stop 이 있었는지 알아내는 데 쓴다).
    async_gen: AtomicU64,
    /// 띄우기를 한 번에 하나만 하게 하는 문(`st` 는 띄우는 동안 잠그지 않는다: 상태 확인·명령·닫기가 막히지 않게).
    launch_gate: Mutex<()>,
    /// 진행 단계(1부터)·전체 단계 수.
    step: AtomicU8,
    steps: AtomicU8,
    /// 직전 프로필 대신 새 프로필로 열렸다.
    profile_changed: AtomicBool,
    /// 시험용: 브라우저 경로를 정해 주고 인자를 더한다(제품은 쓰지 않는다).
    exe_override: Option<PathBuf>,
    extra_args: Vec<String>,
}

impl CdpBackend {
    pub fn new(profile_dir: PathBuf) -> CdpBackend {
        CdpBackend {
            profile_dir,
            allowed: AtomicBool::new(false),
            starting: AtomicBool::new(false),
            auto_off: AtomicBool::new(false),
            visible: AtomicBool::new(false),
            st: Mutex::new(State::default()),
            note: Mutex::new(String::new()),
            cancel_gen: AtomicU64::new(0),
            restart_wanted: AtomicBool::new(false),
            async_gen: AtomicU64::new(0),
            launch_gate: Mutex::new(()),
            step: AtomicU8::new(0),
            steps: AtomicU8::new(0),
            profile_changed: AtomicBool::new(false),
            exe_override: None,
            extra_args: Vec::new(),
        }
    }

    /// 시험용: 브라우저 파일과 덧붙일 인자(예: `--headless=new`)를 정한다.
    pub fn with_test_browser(mut self, exe: PathBuf, extra: Vec<String>) -> CdpBackend {
        self.exe_override = Some(exe);
        self.extra_args = extra;
        self
    }

    pub fn allowed(&self) -> bool {
        self.allowed.load(Ordering::Relaxed)
    }

    /// 허용 스위치. 끄면 띄운 브라우저도 닫는다.
    pub fn set_allowed(&self, on: bool) {
        self.allowed.store(on, Ordering::Relaxed);
        self.auto_off.store(false, Ordering::Relaxed);
        if !on {
            self.stop();
        }
    }

    /// 확장이 없을 때 앱이 알아서 전용 창을 띄워도 되는가(허용이 켜져 있고 사용자가 직접 닫지 않았다).
    pub fn auto_allowed(&self) -> bool {
        self.allowed() && !self.auto_off.load(Ordering::Relaxed)
    }

    /// 사용자가 노트북에서 직접 닫았다: 창을 닫고, 다시 열라는 요청이 있을 때까지 자동으로 열지 않는다.
    pub fn stop_by_user(&self) {
        self.auto_off.store(true, Ordering::Relaxed);
        self.stop();
    }

    /// 자식이 스스로 끝났으면(브라우저 X로 닫음) 자동 폴백이 바로 다시 열지 않도록 표시한다.
    fn reap_note(&self, g: &mut State) {
        if reap(g) {
            self.auto_off.store(true, Ordering::Relaxed);
        }
    }

    /// 지금 띄우는 중인가.
    pub fn starting(&self) -> bool {
        self.starting.load(Ordering::Relaxed)
    }

    /// 다른 스레드에서 띄우기 시작한다(이미 띄우는 중이거나 떠 있으면 아무것도 안 한다).
    /// 단, 띄우는 중에 [`stop`](Self::stop) 으로 취소된 뒤 들어온 요청이면 잊지 않고, 취소가 끝나면 바로 다시 띄운다.
    pub fn start_async(self: &Arc<Self>) {
        if self.starting.swap(true, Ordering::SeqCst) {
            if self.cancel_gen.load(Ordering::SeqCst) != self.async_gen.load(Ordering::SeqCst) {
                self.restart_wanted.store(true, Ordering::SeqCst);
                // 그 사이 띄우던 쪽이 이미 끝났으면 우리가 이어받는다.
                if !self.starting.load(Ordering::SeqCst)
                    && self.restart_wanted.swap(false, Ordering::SeqCst)
                {
                    self.start_async();
                }
            }
            return;
        }
        self.async_gen
            .store(self.cancel_gen.load(Ordering::SeqCst), Ordering::SeqCst);
        let me = self.clone();
        std::thread::spawn(move || {
            let _ = me.start_inner();
            me.starting.store(false, Ordering::SeqCst);
            if me.restart_wanted.swap(false, Ordering::SeqCst) {
                me.start_async();
            }
        });
    }

    pub fn view(&self) -> CdpView {
        if self.starting() {
            return CdpView {
                state: "starting",
                allowed: self.allowed(),
                browser: String::new(),
                error: String::new(),
                note: lock(&self.note).clone(),
                mode: "",
                step: self.step.load(Ordering::Relaxed),
                steps: self.steps.load(Ordering::Relaxed),
                profile_changed: self.profile_changed.load(Ordering::Relaxed),
            };
        }
        let mut g = lock(&self.st);
        self.reap_note(&mut g);
        let allowed = self.allowed();
        let (state, browser, error) = match (&g.run, &g.last_err) {
            (Some(r), _) => ("running", r.kind.to_string(), String::new()),
            (None, _) if !allowed => ("off", String::new(), String::new()),
            (None, Some(CdpError::NoBrowser)) => ("no_browser", String::new(), String::new()),
            (None, Some(CdpError::Failed(m))) => ("failed", String::new(), m.clone()),
            _ => ("stopped", String::new(), String::new()),
        };
        CdpView {
            state,
            allowed,
            browser,
            error,
            note: String::new(),
            mode: g.run.as_ref().map_or("", |r| r.mode),
            step: 0,
            steps: 0,
            profile_changed: self.profile_changed.load(Ordering::Relaxed) && g.run.is_some(),
        }
    }

    pub fn running(&self) -> bool {
        self.view().state == "running"
    }

    /// 브라우저를 띄운다(이미 떠 있으면 그대로). 시간이 걸리므로(최대 20초) 연결 스레드를 막지 않는 곳에서 부른다.
    pub fn start(&self) -> Result<(), CdpError> {
        let owner = !self.starting.swap(true, Ordering::SeqCst);
        let r = self.start_inner();
        if owner {
            self.starting.store(false, Ordering::SeqCst);
        }
        r
    }

    fn start_inner(&self) -> Result<(), CdpError> {
        if !self.allowed() {
            return Err(CdpError::NotAllowed);
        }
        {
            let mut g = lock(&self.st);
            reap(&mut g);
            // 여는 요청(폰의 명시 요청·노트북 버튼·허용 재토글)만 여기까지 온다: 자동 재오픈 금지를 푼다.
            self.auto_off.store(false, Ordering::Relaxed);
            if g.run.is_some() {
                return Ok(());
            }
        }
        // 오래 걸리는 띄우기는 `st` 락 밖에서 한다(최대 약 105초): 그동안 view·run·stop·창 보이기가 막히지 않는다.
        // 띄우기끼리만 이 문에서 줄을 선다.
        let _gate = lock(&self.launch_gate);
        {
            let mut g = lock(&self.st);
            reap(&mut g);
            if g.run.is_some() {
                return Ok(());
            }
        }
        let my_gen = self.cancel_gen.load(Ordering::SeqCst);
        let out = self.launch(my_gen);
        self.step.store(0, Ordering::Relaxed);
        self.steps.store(0, Ordering::Relaxed);
        let mut g = lock(&self.st);
        match out {
            Ok(r) => {
                if self.cancelled(my_gen) || g.run.is_some() {
                    // 취소는 실패가 아니다: 앞 실패 문장을 남기지 않는다.
                    if self.cancelled(my_gen) {
                        g.last_err = None;
                    }
                    drop(g);
                    shutdown(r);
                    return Err(CdpError::Cancelled);
                }
                g.run = Some(r);
                g.last_err = None;
                self.visible.store(false, Ordering::Relaxed);
                Ok(())
            }
            Err(CdpError::Cancelled) => {
                g.last_err = None;
                Err(CdpError::Cancelled)
            }
            Err(e) => {
                g.last_err = Some(e.clone());
                Err(e)
            }
        }
    }

    fn cancelled(&self, my_gen: u64) -> bool {
        self.cancel_gen.load(Ordering::SeqCst) != my_gen
    }

    /// 전용 창을 화면에 보이게/숨기게 한다. 떠 있지 않으면 `tab_not_found` 응답. 성공하면 [`window_visible`](Self::window_visible)이 따라간다.
    pub fn set_window_visible(&self, visible: bool) -> Value {
        if lock(&self.st)
            .run
            .as_ref()
            .is_some_and(|r| r.mode == "headless")
        {
            return res(
                "unsupported",
                "창 없는 모드로 열려 있어서 창을 보일 수 없어요. 화면 사진은 폰에서 볼 수 있어요.",
                None,
            );
        }
        let r = self.run(&json!({"cmd": if visible {"window_show"} else {"window_hide"}}));
        if r.get("status").and_then(Value::as_str) == Some("ok") {
            self.visible.store(visible, Ordering::Relaxed);
        }
        r
    }

    /// 전용 창을 보이게 해 둔 상태인가(띄울 때마다 숨김으로 시작한다).
    pub fn window_visible(&self) -> bool {
        self.visible.load(Ordering::Relaxed)
    }

    /// 띄운 브라우저를 닫는다. 안 떠 있으면 아무 일도 안 한다.
    pub fn stop(&self) {
        // 띄우는 중이면 그 시도를 끊는다(띄우던 쪽이 곧 알아채고 띄운 것을 닫는다).
        self.cancel_gen.fetch_add(1, Ordering::SeqCst);
        let mut g = lock(&self.st);
        if let Some(r) = g.run.take() {
            shutdown(r);
        }
    }

    fn set_note(&self, t: &str) {
        *lock(&self.note) = t.to_string();
    }

    /// 쓸 수 있는 브라우저 파일(종류마다 하나, 앞 순위부터: 윈도는 엣지 → 크롬).
    fn browsers(&self) -> Result<Vec<PathBuf>, CdpError> {
        if let Some(p) = &self.exe_override {
            return Ok(vec![p.clone()]);
        }
        let env = |k: &str| std::env::var(k).ok();
        let mut kinds: Vec<&'static str> = Vec::new();
        let mut v = Vec::new();
        for p in browser_candidates(std::env::consts::OS, &env) {
            let k = kind_of_path(&p);
            if p.is_file() && !kinds.contains(&k) {
                kinds.push(k);
                v.push(p);
            }
        }
        if v.is_empty() {
            Err(CdpError::NoBrowser)
        } else {
            Ok(v)
        }
    }

    /// 앱이 강제 종료됐거나 창만 닫혀 프로세스가 남은 전용 브라우저를 다시 이어 쓴다.
    /// 우리 프로필 폴더(기본·번호 붙은 것)의 `DevToolsActivePort` 가 가리키는 127.0.0.1 포트에 실제로 CDP 가 답하면 그 브라우저를 쓴다
    /// (그 폴더는 우리가 만든 것이라, 표식 확인 대신 그 사실을 믿는다).
    fn try_reuse(&self) -> Option<Running> {
        let mut dirs: Vec<PathBuf> = numbered_profiles(&self.profile_dir)
            .into_iter()
            .map(|(_, p)| p)
            .collect();
        dirs.push(self.profile_dir.clone());
        for d in dirs {
            let Some((port, path)) = std::fs::read_to_string(d.join("DevToolsActivePort"))
                .ok()
                .and_then(|c| parse_devtools_active_port(&c))
            else {
                continue;
            };
            let Ok(mut c) = Conn::connect_within(port, &path, Duration::from_secs(1)) else {
                continue;
            };
            let Ok(v) = c.call(
                "Browser.getVersion",
                json!({}),
                None,
                Duration::from_secs(3),
            ) else {
                continue;
            };
            if c.call("Target.getTargets", json!({}), None, Duration::from_secs(3))
                .is_err()
            {
                continue;
            }
            let product = v.get("product").and_then(Value::as_str).unwrap_or("");
            let kind = if product.starts_with("Edg/") {
                "edge"
            } else if product.contains("Chromium") {
                "chromium"
            } else {
                "chrome"
            };
            let mode = if product.contains("Headless") {
                "headless"
            } else {
                "normal"
            };
            return Some(Running {
                child: None,
                port,
                path,
                kind,
                mode,
                conn: Some(c),
            });
        }
        None
    }

    /// 오래된 번호 붙은 프로필 폴더를 지운다. 전용 창에 로그인해 둔 세션이 한꺼번에 사라지지 않게
    /// 방금 성공한 프로필(`keep`)·직전에 쓰던 프로필(`prev`)과, 번호 순으로 성공한 것 바로 아래 하나는 남기고,
    /// 지금 브라우저가 쓰고 있어 잠긴 폴더는 건드리지 않는다.
    fn clean_profiles(&self, keep: &Path, prev: &Path) {
        let list = numbered_profiles(&self.profile_dir);
        let pos = list.iter().position(|(_, p)| p == keep);
        // 번호 큰 것부터: 성공한 것과 그 다음 하나(성공한 것이 번호 없는 기본 프로필이면 가장 큰 둘).
        let (from, to) = pos.map_or((0, 2), |i| (i, i + 2));
        for (idx, (_, p)) in list.iter().enumerate() {
            let protected = (from..to).contains(&idx) || p == keep || p == prev;
            if !protected && !profile_in_use(p) {
                let _ = std::fs::remove_dir_all(p);
            }
        }
    }

    /// 전용 브라우저를 띄운다. 이전에 남은 브라우저가 있으면 이어 쓰고, 안 되면 차례로 다른 방법을 시도한다:
    /// 같은 브라우저(지금 프로필) → 새 프로필 → 다른 브라우저 → 창 없는 모드. 모두 실패하면 시도마다의 이유를 한 문장으로 돌려준다.
    /// `my_gen` 이 바뀌면(stop 이 불렀다) 바로 그만두고 [`CdpError::Cancelled`] 를 돌려준다.
    fn launch(&self, my_gen: u64) -> Result<Running, CdpError> {
        self.set_note("");
        self.step.store(0, Ordering::Relaxed);
        let exes = self.browsers()?;
        let plan = launch_plan(exes.len());
        self.steps
            .store(plan.len().min(255) as u8, Ordering::Relaxed);
        if self.cancelled(my_gen) {
            return Err(CdpError::Cancelled);
        }
        if let Some(r) = self.try_reuse() {
            return Ok(r);
        }
        if self.cancelled(my_gen) {
            return Err(CdpError::Cancelled);
        }
        // 지난번에 잘 됐던(가장 큰 번호의) 프로필이 있으면 그것부터, 없으면 기본 프로필.
        let preferred = numbered_profiles(&self.profile_dir)
            .into_iter()
            .next()
            .map_or_else(|| self.profile_dir.clone(), |(_, p)| p);
        // 로그인해 둔 세션이 있을 만한(이미 있는) 프로필인가: 그것을 못 쓰게 되면 사용자에게 알린다.
        let preferred_existed = preferred.is_dir();
        let t0 = Instant::now();
        let mut log: Vec<String> = Vec::new();
        for (i, s) in plan.into_iter().enumerate() {
            if self.cancelled(my_gen) {
                self.set_note("");
                return Err(CdpError::Cancelled);
            }
            if i > 0 && t0.elapsed() > LAUNCH_BUDGET {
                log.push("시간이 너무 걸려 그만 시도".into());
                break;
            }
            self.step.store((i + 1).min(255) as u8, Ordering::Relaxed);
            let exe = &exes[s.exe.min(exes.len() - 1)];
            let kind = kind_of_path(exe);
            let profile = if s.new_profile {
                next_profile(&self.profile_dir)
            } else {
                preferred.clone()
            };
            if i > 0 {
                let what = if s.headless {
                    "창 없는 모드로 다시 여는 중이에요.".to_string()
                } else if s.exe > 0 {
                    format!(
                        "{}(으)로 다시 여는 중이에요.",
                        attempt_label(kind, false, false)
                    )
                } else {
                    "프로필이 잠긴 듯해 새 프로필로 다시 여는 중이에요.".to_string()
                };
                self.set_note(&what);
            }
            let tried = self.attempt(exe, &profile, s.headless, my_gen);
            if self.cancelled(my_gen) {
                if let Ok(r) = tried {
                    shutdown(r);
                }
                if s.new_profile {
                    let _ = std::fs::remove_dir_all(&profile);
                }
                self.set_note("");
                return Err(CdpError::Cancelled);
            }
            match tried {
                Ok(r) => {
                    self.set_note("");
                    self.profile_changed
                        .store(preferred_existed && profile != preferred, Ordering::Relaxed);
                    self.clean_profiles(&profile, &preferred);
                    return Ok(r);
                }
                Err(why) => {
                    log.push(format!(
                        "{}: {why}",
                        attempt_label(kind, s.new_profile, s.headless)
                    ));
                    if s.new_profile {
                        let _ = std::fs::remove_dir_all(&profile);
                    }
                }
            }
        }
        self.set_note("");
        Err(CdpError::Failed(summarize_failures(&log)))
    }

    /// 브라우저를 한 번 띄워 본다. 실패하면 이유(짧은 문장, 경로 없음).
    fn attempt(
        &self,
        exe: &Path,
        profile: &Path,
        headless: bool,
        my_gen: u64,
    ) -> Result<Running, String> {
        std::fs::create_dir_all(profile).map_err(|_| "프로필 폴더를 못 만듦".to_string())?;
        let port_file = profile.join("DevToolsActivePort");
        let _ = std::fs::remove_file(&port_file);
        let mut nb = [0u8; 12];
        getrandom::getrandom(&mut nb).map_err(|_| "무작위 값을 못 만듦".to_string())?;
        let nonce: String = nb.iter().map(|b| format!("{b:02x}")).collect();
        let mut child = Command::new(exe)
            .args(
                launch_args_for(profile, &nonce, headless)
                    .into_iter()
                    .chain(self.extra_args.iter().cloned()),
            )
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .map_err(|e| match e.raw_os_error() {
                Some(c) => format!("실행 안 됨(오류 {c})"),
                None => "실행 안 됨".to_string(),
            })?;
        let kind = kind_of_path(exe);
        let end = Instant::now() + LAUNCH_TIMEOUT;
        let (port, path) = loop {
            if let Ok(Some(st)) = child.try_wait() {
                // 같은 프로필을 쓰는 브라우저가 이미 떠 있으면 새 프로세스는 그쪽에 일을 넘기고 바로 끝난다.
                return Err(match st.code() {
                    Some(c) => format!("바로 꺼짐(코드 {c})"),
                    None => "바로 꺼짐".to_string(),
                });
            }
            if let Some(p) = std::fs::read_to_string(&port_file)
                .ok()
                .and_then(|c| parse_devtools_active_port(&c))
            {
                break p;
            }
            if self.cancelled(my_gen) {
                let _ = child.kill();
                let _ = child.wait();
                return Err("취소됨".to_string());
            }
            if Instant::now() >= end {
                let _ = child.kill();
                let _ = child.wait();
                return Err("준비 시간 초과".to_string());
            }
            std::thread::sleep(Duration::from_millis(100));
        };
        let mut r = Running {
            child: Some(child),
            port,
            path,
            kind,
            mode: if headless { "headless" } else { "normal" },
            conn: None,
        };
        match verify_browser(r.port, &r.path, &nonce) {
            Some(c) => {
                r.conn = Some(c);
                Ok(r)
            }
            None => {
                shutdown(r);
                Err("브라우저 확인 못 함".to_string())
            }
        }
    }

    /// 명령 하나를 실행한다(확장과 같은 결과 모양). 탭 번호는 이 백엔드의 지역 번호.
    pub fn run(&self, cmd: &Value) -> Value {
        let mut g = lock(&self.st);
        self.reap_note(&mut g);
        let State { run, ids, .. } = &mut *g;
        let Some(r) = run.as_mut() else {
            return res(
                "tab_not_found",
                "전용 창이 꺼져 있어요. 전용 창을 먼저 열어 주세요.",
                None,
            );
        };
        if r.conn.is_none() {
            match Conn::connect(r.port, &r.path) {
                Ok(c) => r.conn = Some(c),
                Err(_) => return res("error", "전용 창에 연결하지 못했어요.", None),
            }
        }
        let Some(conn) = r.conn.as_mut() else {
            return res("error", "전용 창에 연결하지 못했어요.", None);
        };
        let out = exec(conn, ids, cmd);
        if out.get("status").and_then(Value::as_str) == Some("error")
            && out.get("message").and_then(Value::as_str) == Some("연결이 끊겼어요.")
        {
            r.conn = None; // 다음 명령이 다시 연결한다
        }
        out
    }
}

impl Drop for CdpBackend {
    fn drop(&mut self) {
        self.stop();
    }
}

/// 띄운 브라우저가 실제로 CDP 에 답하는지 표식으로 확인한다(연결이 늦게 열려도 몇 번 다시 해 본다).
fn verify_browser(port: u16, path: &str, nonce: &str) -> Option<Conn> {
    let mut conn: Option<Conn> = None;
    for i in 0..30 {
        if conn.is_none() {
            conn = Conn::connect(port, path).ok();
        }
        if let Some(c) = conn.as_mut() {
            match c.call("Target.getTargets", json!({}), None, CALL_TIMEOUT) {
                Ok(t) => {
                    if nonce_present(&page_targets(&t), nonce) {
                        return conn;
                    }
                    // 시작 주소가 열리지 않는 모드(헤드리스 등)도 있으니, 표식 주소의 탭을 우리가 직접 만들어 보이는지 본다.
                    if i % 8 == 3 {
                        let made = c.call(
                            "Target.createTarget",
                            json!({"url": format!("about:blank#lb-{nonce}")}),
                            None,
                            CALL_TIMEOUT,
                        );
                        if let Some(tid) = made.ok().and_then(|m| {
                            m.get("targetId")
                                .and_then(Value::as_str)
                                .map(str::to_string)
                        }) {
                            let seen = c
                                .call("Target.getTargets", json!({}), None, CALL_TIMEOUT)
                                .map(|t2| page_targets(&t2).iter().any(|x| x.id == tid))
                                .unwrap_or(false);
                            let _ = c.call(
                                "Target.closeTarget",
                                json!({"targetId": tid}),
                                None,
                                CALL_TIMEOUT,
                            );
                            if seen {
                                return conn;
                            }
                        }
                    }
                }
                Err(_) => conn = None,
            }
        }
        std::thread::sleep(Duration::from_millis(200));
    }
    None
}

/// 브라우저가 이미 끝났으면 정리한다.
/// 스스로 끝난 것을 찾았으면 `true`(사용자가 창을 X로 닫은 경우 등: 부른 쪽이 자동 재오픈을 막는다).
fn reap(g: &mut State) -> bool {
    if let Some(r) = g.run.as_mut() {
        let gone = match r.child.as_mut() {
            Some(c) => matches!(c.try_wait(), Ok(Some(_))),
            None => !port_alive(r.port),
        };
        if gone {
            g.run = None;
            return true;
        }
    }
    false
}

/// 브라우저를 부드럽게 닫고(`Browser.close`), 안 되면 강제로 끝낸다.
fn shutdown(mut r: Running) {
    if let Some(c) = r.conn.as_mut() {
        let _ = c.call("Browser.close", json!({}), None, Duration::from_secs(2));
    } else if let Ok(mut c) = Conn::connect(r.port, &r.path) {
        let _ = c.call("Browser.close", json!({}), None, Duration::from_secs(2));
    }
    let end = Instant::now() + Duration::from_secs(3);
    while Instant::now() < end {
        match r.child.as_mut() {
            Some(c) => {
                if let Ok(Some(_)) = c.try_wait() {
                    return;
                }
            }
            None => {
                if !port_alive(r.port) {
                    return;
                }
            }
        }
        std::thread::sleep(Duration::from_millis(100));
    }
    if let Some(c) = r.child.as_mut() {
        let _ = c.kill();
        let _ = c.wait();
    }
}

// ───────────── 명령 실행 ─────────────

type Fail = Value;

fn lost(e: &str) -> Fail {
    if e == "timeout" {
        res("error", "브라우저가 답하지 않았어요.", None)
    } else if e == "closed" || e.starts_with("읽기") || e.starts_with("보내기") {
        res("error", "연결이 끊겼어요.", None)
    } else {
        res("error", e, None)
    }
}

fn int_arg(v: &Value, k: &str) -> Option<i64> {
    v.get(k).and_then(Value::as_i64)
}

fn exec(c: &mut Conn, ids: &mut IdMap, cmd: &Value) -> Value {
    match exec_inner(c, ids, cmd) {
        Ok(v) | Err(v) => v,
    }
}

fn exec_inner(c: &mut Conn, ids: &mut IdMap, cmd: &Value) -> Result<Value, Fail> {
    let name = cmd.get("cmd").and_then(Value::as_str).unwrap_or("");
    let empty = json!({});
    let a = cmd.get("args").unwrap_or(&empty);
    let t = CALL_TIMEOUT;
    match name {
        "tabs" => {
            let r = c
                .call("Target.getTargets", json!({}), None, t)
                .map_err(|e| lost(&e))?;
            let list: Vec<Value> = page_targets(&r)
                .iter()
                .take(50)
                .enumerate()
                .map(|(i, tg)| {
                    let (host, path) = describe_url(&tg.url);
                    json!({
                        "id": ids.id_for(&tg.id), "window_id": 1,
                        "title": tg.title.chars().filter(|c| !c.is_control()).take(120).collect::<String>(),
                        "host": host, "path": path, "active": i == 0, "minimized": false,
                    })
                })
                .collect();
            return Ok(ok(Some(json!({"tabs": list}))));
        }
        // 전용 창을 보이게/숨기게(로그인이 필요한 사이트에서 사용자가 직접 로그인할 수 있도록).
        "window_show" | "window_hide" => {
            let visible = name == "window_show";
            let r = c
                .call("Target.getTargets", json!({}), None, t)
                .map_err(|e| lost(&e))?;
            let Some(tg) = page_targets(&r).into_iter().next() else {
                return Err(res("tab_not_found", "전용 창에 열린 탭이 없어요.", None));
            };
            let w = c
                .call(
                    "Browser.getWindowForTarget",
                    json!({"targetId": tg.id}),
                    None,
                    t,
                )
                .map_err(|e| lost(&e))?;
            let Some(wid) = w.get("windowId").and_then(Value::as_i64) else {
                return Err(res("error", "창을 찾지 못했어요.", None));
            };
            c.call(
                "Browser.setWindowBounds",
                json!({"windowId": wid, "bounds": window_bounds(visible)}),
                None,
                t,
            )
            .map_err(|e| lost(&e))?;
            return Ok(ok(Some(json!({"visible": visible}))));
        }
        "new_tab" => {
            let url = a
                .get("url")
                .and_then(Value::as_str)
                .unwrap_or("about:blank");
            let r = c
                .call("Target.createTarget", json!({"url": url}), None, t)
                .map_err(|e| lost(&e))?;
            let tid = r.get("targetId").and_then(Value::as_str).unwrap_or("");
            if tid.is_empty() {
                return Err(res("error", "탭을 만들지 못했어요.", None));
            }
            return Ok(ok(Some(json!({"tab_id": ids.id_for(tid)}))));
        }
        _ => {}
    }
    let local = int_arg(cmd, "tab_id")
        .and_then(|v| u32::try_from(v).ok())
        .ok_or_else(|| res("invalid", "대상 탭이 올바르지 않아요.", None))?;
    let tid = ids
        .target_of(local)
        .ok_or_else(|| res("tab_not_found", "탭을 찾지 못했어요.", None))?
        .to_string();
    // 탭이 아직 있는지 확인
    let info = c
        .call("Target.getTargetInfo", json!({"targetId": tid}), None, t)
        .map_err(|e| {
            if e.contains("No target") || e.contains("not found") {
                res(
                    "tab_not_found",
                    "탭을 찾지 못했어요. 탭이 닫혔을 수 있어요.",
                    None,
                )
            } else {
                lost(&e)
            }
        })?;
    let url = info
        .pointer("/targetInfo/url")
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string();
    match name {
        "close_tab" => {
            c.call("Target.closeTarget", json!({"targetId": tid}), None, t)
                .map_err(|e| lost(&e))?;
            return Ok(ok(None));
        }
        "activate_tab" => {
            c.call("Target.activateTarget", json!({"targetId": tid}), None, t)
                .map_err(|e| lost(&e))?;
            return Ok(ok(None));
        }
        _ => {}
    }
    let sid = c
        .call(
            "Target.attachToTarget",
            json!({"targetId": tid, "flatten": true}),
            None,
            t,
        )
        .map_err(|e| lost(&e))?
        .get("sessionId")
        .and_then(Value::as_str)
        .map(str::to_string)
        .ok_or_else(|| res("error", "탭에 연결하지 못했어요.", None))?;
    let out = in_session(c, &sid, name, a, &url);
    let _ = c.call(
        "Target.detachFromTarget",
        json!({"sessionId": sid}),
        None,
        Duration::from_secs(2),
    );
    out
}

fn call_s(c: &mut Conn, sid: &str, m: &str, p: Value) -> Result<Value, Fail> {
    c.call(m, p, Some(sid), CALL_TIMEOUT).map_err(|e| lost(&e))
}

/// 페이지 안에서 `page.js` 함수를 실행해 `{status,...}`를 받는다. 값이 없으면 페이지가 바뀐 것(stale).
fn eval_page(c: &mut Conn, sid: &str, func: &str, args: &[Value]) -> Result<Value, Fail> {
    let r = call_s(
        c,
        sid,
        "Runtime.evaluate",
        json!({"expression": page_expression(func, args), "returnByValue": true}),
    )?;
    if r.get("exceptionDetails").is_some() {
        return Err(res(
            "stale",
            "페이지가 바뀌었어요. 요소를 다시 불러와 주세요.",
            None,
        ));
    }
    let v = r.pointer("/result/value").cloned().unwrap_or(Value::Null);
    if v.get("status").and_then(Value::as_str).is_none() {
        return Err(res(
            "stale",
            "페이지가 바뀌었어요. 요소를 다시 불러와 주세요.",
            None,
        ));
    }
    Ok(v)
}

fn wait_ready(c: &mut Conn, sid: &str) -> Result<(), Fail> {
    let end = Instant::now() + Duration::from_secs(5);
    loop {
        let r = call_s(
            c,
            sid,
            "Runtime.evaluate",
            json!({"expression": "document.readyState", "returnByValue": true}),
        )?;
        if r.pointer("/result/value").and_then(Value::as_str) == Some("complete") {
            return Ok(());
        }
        if Instant::now() >= end {
            return Err(res(
                "loading",
                "페이지가 아직 로딩 중이에요. 잠시 뒤에 다시 해 보세요.",
                None,
            ));
        }
        std::thread::sleep(Duration::from_millis(150));
    }
}

fn in_session(c: &mut Conn, sid: &str, name: &str, a: &Value, url: &str) -> Result<Value, Fail> {
    let snap = a.get("snap").and_then(Value::as_u64).unwrap_or(0);
    let el = a.get("el").and_then(Value::as_u64).unwrap_or(0);
    match name {
        "navigate" => {
            let u = a.get("url").and_then(Value::as_str).unwrap_or("");
            let r = call_s(c, sid, "Page.navigate", json!({"url": u}))?;
            if let Some(e) = r.get("errorText").and_then(Value::as_str) {
                return Err(res("error", &format!("열지 못했어요: {e}"), None));
            }
            Ok(ok(None))
        }
        "reload" => {
            call_s(c, sid, "Page.reload", json!({}))?;
            Ok(ok(None))
        }
        "back" | "forward" => {
            let h = call_s(c, sid, "Page.getNavigationHistory", json!({}))?;
            let cur = h.get("currentIndex").and_then(Value::as_i64).unwrap_or(0);
            let entries = h
                .get("entries")
                .and_then(Value::as_array)
                .map(Vec::as_slice)
                .unwrap_or(&[]);
            let want = if name == "back" { cur - 1 } else { cur + 1 };
            let Some(e) = usize::try_from(want).ok().and_then(|i| entries.get(i)) else {
                return Err(res(
                    "error",
                    if name == "back" {
                        "더 이상 뒤로 갈 곳이 없어요."
                    } else {
                        "더 이상 앞으로 갈 곳이 없어요."
                    },
                    None,
                ));
            };
            let eid = e.get("id").and_then(Value::as_i64).unwrap_or(0);
            call_s(
                c,
                sid,
                "Page.navigateToHistoryEntry",
                json!({"entryId": eid}),
            )?;
            Ok(ok(None))
        }
        "snapshot" | "click" | "type" | "scroll" | "screenshot" => {
            if is_protected_url(url) {
                return Err(res("blocked", "이 페이지는 보호돼 조작할 수 없어요.", None));
            }
            wait_ready(c, sid)?;
            // 창이 가려져 있어도 포커스·hover 가 있는 것처럼 동작하게 한다.
            let _ = call_s(
                c,
                sid,
                "Emulation.setFocusEmulationEnabled",
                json!({"enabled": true}),
            );
            match name {
                "snapshot" => {
                    let id = std::time::SystemTime::now()
                        .duration_since(std::time::UNIX_EPOCH)
                        .map(|d| d.as_secs() % 1_000_000)
                        .unwrap_or(1);
                    eval_page(c, sid, "pageSnapshot", &[json!(id)])
                }
                "click" => {
                    let p = eval_page(c, sid, "pageClickPoint", &[json!(snap), json!(el)])?;
                    if p.get("status").and_then(Value::as_str) != Some("ok") {
                        return Ok(p);
                    }
                    let x = p.pointer("/data/x").and_then(Value::as_f64).unwrap_or(1.0);
                    let y = p.pointer("/data/y").and_then(Value::as_f64).unwrap_or(1.0);
                    let m = |ty: &str, buttons: u32, count: u32| json!({"type": ty, "x": x, "y": y, "button": "left", "buttons": buttons, "clickCount": count});
                    call_s(
                        c,
                        sid,
                        "Input.dispatchMouseEvent",
                        json!({"type":"mouseMoved","x":x,"y":y}),
                    )?;
                    call_s(c, sid, "Input.dispatchMouseEvent", m("mousePressed", 1, 1))?;
                    call_s(c, sid, "Input.dispatchMouseEvent", m("mouseReleased", 0, 1))?;
                    Ok(ok(None))
                }
                "type" => {
                    let text = a.get("text").and_then(Value::as_str).unwrap_or("");
                    let append = a.get("append").and_then(Value::as_bool).unwrap_or(false);
                    let enter = a.get("enter").and_then(Value::as_bool).unwrap_or(false);
                    let p = eval_page(
                        c,
                        sid,
                        "pageFocusField",
                        &[json!(snap), json!(el), json!(append)],
                    )?;
                    if p.get("status").and_then(Value::as_str) != Some("ok") {
                        return Ok(p);
                    }
                    if !text.is_empty() {
                        call_s(c, sid, "Input.insertText", json!({"text": text}))?;
                    }
                    if enter {
                        let k = |ty: &str| json!({"type": ty, "key": "Enter", "code": "Enter", "windowsVirtualKeyCode": 13, "nativeVirtualKeyCode": 13, "text": if ty == "keyDown" { "\r" } else { "" }});
                        call_s(c, sid, "Input.dispatchKeyEvent", k("keyDown"))?;
                        call_s(c, sid, "Input.dispatchKeyEvent", k("keyUp"))?;
                    }
                    Ok(ok(None))
                }
                "scroll" => {
                    let dir = a.get("dir").and_then(Value::as_str).unwrap_or("down");
                    let px = a.get("px").and_then(Value::as_u64).unwrap_or(0);
                    eval_page(c, sid, "pageScroll", &[json!(dir), json!(px)])
                }
                _ => screenshot(c, sid),
            }
        }
        _ => Err(res("invalid", "알 수 없는 명령이에요.", None)),
    }
}

fn screenshot(c: &mut Conn, sid: &str) -> Result<Value, Fail> {
    let m = call_s(c, sid, "Page.getLayoutMetrics", json!({}))?;
    let vp = m
        .get("cssVisualViewport")
        .or_else(|| m.get("cssLayoutViewport"));
    let vw = vp
        .and_then(|v| v.get("clientWidth"))
        .and_then(Value::as_f64)
        .unwrap_or(0.0);
    let vh = vp
        .and_then(|v| v.get("clientHeight"))
        .and_then(Value::as_f64)
        .unwrap_or(0.0);
    if vw < 1.0 || vh < 1.0 {
        return Err(res("unsupported", "이 탭은 사진을 찍을 수 없어요.", None));
    }
    for (w, q) in SHOT_STEPS {
        let (scale, ow, oh) = shot_scale(vw, vh, w);
        let r = call_s(
            c,
            sid,
            "Page.captureScreenshot",
            json!({"format":"jpeg","quality":q,"clip":{"x":0,"y":0,"width":vw,"height":vh,"scale":scale}}),
        )?;
        let b = r.get("data").and_then(Value::as_str).unwrap_or("");
        if !b.is_empty() && b.len() <= SHOT_B64_MAX {
            return Ok(ok(Some(json!({"mime":"image/jpeg","b64":b,"w":ow,"h":oh}))));
        }
    }
    Err(res("error", "사진이 너무 커서 보낼 수 없어요.", None))
}

#[cfg(test)]
mod tests {
    #[test]
    fn singleton_lock_pid_is_parsed_from_the_link_target() {
        assert_eq!(singleton_lock_pid("myhost-1234"), Some(1234));
        assert_eq!(singleton_lock_pid("my-host-name-77"), Some(77));
        assert_eq!(singleton_lock_pid("nopid"), None);
        assert_eq!(singleton_lock_pid("host-abc"), None);
        assert_eq!(singleton_lock_pid("host-0"), None);
    }

    /// 낡은 SingletonLock(죽은 PID 를 가리키는 링크)은 프로필을 영구히 보호하지 않는다. 살아 있는 PID 나 읽을 수 없는 잠금은 보호한다.
    #[cfg(target_os = "linux")]
    #[test]
    fn stale_singleton_lock_symlink_does_not_protect_the_profile_forever() {
        let dir = std::env::temp_dir().join(format!("lb-singleton-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let lock = dir.join("SingletonLock");
        std::os::unix::fs::symlink("host-2000000000", &lock).unwrap();
        assert!(!profile_in_use(&dir), "죽은 PID 의 낡은 링크");
        std::fs::remove_file(&lock).unwrap();
        std::os::unix::fs::symlink(format!("host-{}", std::process::id()), &lock).unwrap();
        assert!(profile_in_use(&dir), "살아 있는 PID");
        std::fs::remove_file(&lock).unwrap();
        std::os::unix::fs::symlink("garbage", &lock).unwrap();
        assert!(profile_in_use(&dir), "PID 를 모르면 보호");
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// 시험용: 곧 스스로 끝나는 자식 프로세스(시험 실행 파일 자신에게 목록만 찍게 한다).
    #[test]
    fn window_bounds_show_is_on_screen_and_hide_matches_the_launch_position() {
        let show = window_bounds(true);
        assert!(show["left"].as_i64().unwrap() >= 0 && show["top"].as_i64().unwrap() >= 0);
        assert_eq!(show["windowState"], "normal");
        let hide = window_bounds(false);
        assert_eq!(
            (hide["left"].as_i64(), hide["top"].as_i64()),
            (Some(-32000), Some(-32000))
        );
        // 띄울 때의 창 위치 인자와 같은 좌표여야 한다
        assert!(launch_args(Path::new("p"), "n")
            .iter()
            .any(|a| a == "--window-position=-32000,-32000"));
    }

    #[test]
    fn showing_the_window_without_a_running_browser_is_a_clear_answer() {
        let b = CdpBackend::new(std::env::temp_dir().join("lb-cdp-show-test"));
        let r = b.set_window_visible(true);
        assert_eq!(r["status"], "tab_not_found");
        assert!(!b.window_visible());
    }

    fn short_lived_child() -> Child {
        Command::new(std::env::current_exe().unwrap())
            .args(["--list", "--quiet"])
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .unwrap()
    }

    /// 회귀: 사용자가 전용 창을 브라우저 X로 닫으면(자식이 스스로 끝남) 자동 폴백이 바로 다시 열지 않는다.
    #[test]
    fn child_exit_on_its_own_blocks_auto_reopen() {
        let b = CdpBackend::new(std::env::temp_dir().join("lb-cdp-autooff-test"));
        b.set_allowed(true);
        let mut child = short_lived_child();
        let _ = child.wait();
        lock(&b.st).run = Some(Running {
            child: Some(child),
            port: 1,
            path: String::new(),
            kind: "chrome",
            mode: "normal",
            conn: None,
        });
        assert!(b.auto_allowed(), "닫히기 전에는 자동 허용");
        assert_ne!(b.view().state, "running");
        assert!(
            !b.auto_allowed(),
            "스스로 끝났으면 자동으로 다시 열지 않는다"
        );
        // 폰이 tabs를 다시 물어도(running 확인) 계속 막혀 있다
        assert!(!b.running());
        assert!(!b.auto_allowed());
        // 허용 스위치 재토글로 풀린다
        b.set_allowed(false);
        b.set_allowed(true);
        assert!(b.auto_allowed());
    }

    /// 앱이 직접 닫은 경우(stop)는 reap가 보지 못하므로 자동 재오픈 금지가 걸리지 않는다.
    #[test]
    fn explicit_start_clears_auto_off_after_exit() {
        let b = CdpBackend::new(std::env::temp_dir().join("lb-cdp-autooff-test2"))
            .with_test_browser(std::env::temp_dir().join("lb-no-such-browser-exe"), vec![]);
        b.set_allowed(true);
        let mut child = short_lived_child();
        let _ = child.wait();
        lock(&b.st).run = Some(Running {
            child: Some(child),
            port: 1,
            path: String::new(),
            kind: "chrome",
            mode: "normal",
            conn: None,
        });
        let _ = b.view();
        assert!(!b.auto_allowed());
        let _ = b.start(); // 명시 요청(브라우저 파일이 없어 실패해도 금지는 풀린다)
        assert!(b.auto_allowed());
    }
    use super::*;

    #[test]
    fn request_framing_includes_session_only_when_given() {
        let s = build_request(7, "Page.navigate", json!({"url":"https://a.com"}), None);
        let v: Value = serde_json::from_str(&s).unwrap();
        assert_eq!(v["id"], 7);
        assert_eq!(v["method"], "Page.navigate");
        assert_eq!(v["params"]["url"], "https://a.com");
        assert!(v.get("sessionId").is_none());
        let s = build_request(8, "Runtime.evaluate", json!({}), Some("S1"));
        assert_eq!(
            serde_json::from_str::<Value>(&s).unwrap()["sessionId"],
            "S1"
        );
    }

    #[test]
    fn incoming_messages_are_classified() {
        assert_eq!(
            parse_incoming(r#"{"id":3,"result":{"a":1}}"#),
            Incoming::Response {
                id: 3,
                result: Ok(json!({"a":1}))
            }
        );
        assert_eq!(
            parse_incoming(
                r#"{"id":4,"error":{"code":-32000,"message":"No target with given id"}}"#
            ),
            Incoming::Response {
                id: 4,
                result: Err("No target with given id".into())
            }
        );
        assert_eq!(
            parse_incoming(r#"{"method":"Page.loadEventFired","params":{},"sessionId":"S"}"#),
            Incoming::Event {
                method: "Page.loadEventFired".into(),
                session: Some("S".into())
            }
        );
        assert_eq!(parse_incoming("not json"), Incoming::Other);
        assert_eq!(parse_incoming("{}"), Incoming::Other);
        // id 없는 응답 모양, 결과 없는 응답
        assert_eq!(
            parse_incoming(r#"{"id":5}"#),
            Incoming::Response {
                id: 5,
                result: Ok(json!({}))
            }
        );
    }

    #[test]
    fn devtools_active_port_is_parsed_strictly() {
        assert_eq!(
            parse_devtools_active_port("51234\n/devtools/browser/3f2a-bc_91\n"),
            Some((51234, "/devtools/browser/3f2a-bc_91".into()))
        );
        assert_eq!(parse_devtools_active_port("51234"), None);
        assert_eq!(parse_devtools_active_port("0\n/devtools/browser/x"), None);
        assert_eq!(
            parse_devtools_active_port("99999\n/devtools/browser/x"),
            None
        );
        assert_eq!(parse_devtools_active_port("80\n/other/path"), None);
        assert_eq!(parse_devtools_active_port("80\n/devtools/browser/"), None);
        assert_eq!(
            parse_devtools_active_port("80\n/devtools/browser/a b"),
            None
        );
        assert_eq!(
            parse_devtools_active_port("80\n/devtools/browser/../x"),
            None
        );
        assert_eq!(parse_devtools_active_port(""), None);
    }

    #[test]
    fn target_selection_keeps_only_real_pages() {
        let r = json!({"targetInfos":[
            {"targetId":"A","type":"page","title":"메일","url":"https://mail.example.com/inbox?x=1"},
            {"targetId":"B","type":"service_worker","title":"","url":"https://example.com/sw.js"},
            {"targetId":"C","type":"page","title":"DevTools","url":"devtools://devtools/bundled/x.html"},
            {"targetId":"D","type":"page","title":"ext","url":"chrome-extension://abc/x.html"},
            {"targetId":"E","type":"page","title":"","url":"about:blank#lb-abc123"},
            {"type":"page","url":"https://no-id.example/"}
        ]});
        let t = page_targets(&r);
        assert_eq!(
            t.iter().map(|x| x.id.as_str()).collect::<Vec<_>>(),
            ["A", "E"]
        );
        assert!(nonce_present(&t, "abc123"));
        assert!(!nonce_present(&t, "zzz"));
        assert!(!nonce_present(&t, ""));
        assert!(page_targets(&json!({})).is_empty());
    }

    #[test]
    fn urls_are_described_without_query_and_protected_ones_detected() {
        assert_eq!(
            describe_url("https://a.example.com/x/y?token=1#h"),
            ("a.example.com".into(), "/x/y".into())
        );
        assert_eq!(
            describe_url("https://user:pw@a.example.com/"),
            ("a.example.com".into(), String::new())
        );
        assert_eq!(
            describe_url("about:blank#lb-1"),
            ("about:blank".into(), String::new())
        );
        assert!(is_protected_url("about:blank"));
        assert!(is_protected_url("chrome://settings"));
        assert!(is_protected_url("edge://extensions"));
        assert!(is_protected_url(
            "https://chromewebstore.google.com/detail/x"
        ));
        assert!(!is_protected_url("https://example.com/"));
        assert!(!is_protected_url("HTTP://example.com/"));
    }

    #[test]
    fn browser_candidates_prefer_edge_on_windows() {
        let env = |k: &str| match k {
            "ProgramFiles" => Some(r"C:\Program Files".to_string()),
            "ProgramFiles(x86)" => Some(r"C:\Program Files (x86)".to_string()),
            _ => None,
        };
        let v = browser_candidates("windows", &env);
        assert!(v[0].to_string_lossy().contains("msedge.exe"));
        assert!(v.iter().any(|p| p.to_string_lossy().contains("chrome.exe")));
        let first_chrome = v
            .iter()
            .position(|p| p.to_string_lossy().contains("chrome.exe"))
            .unwrap();
        assert!(v[..first_chrome]
            .iter()
            .all(|p| p.to_string_lossy().contains("msedge.exe")));
        let env2 = |k: &str| (k == "PATH").then(|| "/usr/bin:/opt/bin".to_string());
        let l = browser_candidates("linux", &env2);
        assert!(l.contains(&PathBuf::from("/usr/bin/google-chrome")));
        assert_eq!(kind_of_path(Path::new(r"C:\x\msedge.exe")), "edge");
        assert_eq!(kind_of_path(Path::new("/usr/bin/chromium")), "chromium");
        assert_eq!(kind_of_path(Path::new("/usr/bin/google-chrome")), "chrome");
    }

    #[test]
    fn launch_args_are_safe_and_complete() {
        let a = launch_args(Path::new("/data/cdp-profile"), "n0nce");
        assert!(a.contains(&"--user-data-dir=/data/cdp-profile".to_string()));
        assert!(a.contains(&"--remote-debugging-port=0".to_string()));
        for f in [
            "--disable-background-timer-throttling",
            "--disable-renderer-backgrounding",
            "--disable-backgrounding-occluded-windows",
        ] {
            assert!(a.contains(&f.to_string()), "{f}");
        }
        assert!(!a
            .iter()
            .any(|x| x.contains("0.0.0.0") || x.contains("remote-allow-origins")));
        assert_eq!(a.last().unwrap(), "about:blank#lb-n0nce");
    }

    #[test]
    fn page_expression_embeds_args_as_json_only() {
        let e = page_expression("pageType", &[json!(1), json!("\"); alert(1); (\"")]);
        assert!(e.contains("function pageType("));
        assert!(!e.contains("export function"));
        assert!(e.contains(r#"return pageType(1,"\"); alert(1); (\"");"#));
        assert!(e.starts_with("(function(){"));
    }

    #[test]
    fn screenshot_scale_never_upscales() {
        assert_eq!(shot_scale(1280.0, 800.0, 480), (0.375, 480, 300));
        let (s, w, h) = shot_scale(300.0, 600.0, 480);
        assert_eq!((s, w, h), (1.0, 300, 600));
    }

    #[test]
    fn id_map_is_stable_and_never_reuses() {
        let mut m = IdMap::default();
        let a = m.id_for("T1");
        let b = m.id_for("T2");
        assert_ne!(a, b);
        assert_eq!(m.id_for("T1"), a);
        assert_eq!(m.target_of(b), Some("T2"));
        assert_eq!(m.target_of(99), None);
    }

    #[test]
    fn tasklist_output_is_read() {
        let o = "\"msedge.exe\",\"1234\",\"Console\",\"1\",\"80,000 K\"\r\n\"explorer.exe\",\"5\",\"Console\",\"1\",\"1 K\"";
        assert_eq!(parse_tasklist(o), vec!["edge"]);
        assert!(parse_tasklist("").is_empty());
    }

    #[test]
    fn backend_refuses_when_not_allowed_and_reports_state() {
        let b = CdpBackend::new(std::env::temp_dir().join("lb-cdp-test-never"));
        assert_eq!(b.start(), Err(CdpError::NotAllowed));
        assert_eq!(b.view().state, "off");
        b.set_allowed(true);
        assert_eq!(b.view().state, "stopped");
        let r = b.run(&json!({"cmd":"tabs"}));
        assert_eq!(r["status"], "tab_not_found");
    }

    /// 가짜 CDP 서버(WebSocket)와 실제로 말해 본다: 요청-응답 짝짓기, 사이에 낀 이벤트 무시, 오류 변환.
    #[test]
    fn conn_talks_to_a_fake_devtools_server() {
        let l = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let port = l.local_addr().unwrap().port();
        let h = std::thread::spawn(move || {
            let (s, _) = l.accept().unwrap();
            let mut ws = tungstenite::accept(s).unwrap();
            for _ in 0..2 {
                let m = ws.read().unwrap();
                let v: Value = serde_json::from_str(m.to_text().unwrap()).unwrap();
                let id = v["id"].as_u64().unwrap();
                ws.send(Message::text(
                    r#"{"method":"Target.targetCreated","params":{}}"#,
                ))
                .unwrap();
                let reply = if v["method"] == "Boom" {
                    json!({"id": id, "error": {"message": "nope"}})
                } else {
                    json!({"id": id, "result": {"echo": v["params"]["x"], "sid": v["sessionId"]}})
                };
                ws.send(Message::text(reply.to_string())).unwrap();
            }
        });
        let mut c = Conn::connect(port, "/devtools/browser/abc").unwrap();
        let r = c
            .call("Echo", json!({"x": 5}), Some("S9"), Duration::from_secs(3))
            .unwrap();
        assert_eq!(r["echo"], 5);
        assert_eq!(r["sid"], "S9");
        assert_eq!(
            c.call("Boom", json!({}), None, Duration::from_secs(3)),
            Err("nope".to_string())
        );
        h.join().unwrap();
    }

    // ───────────── 띄우기 재시도·재사용 시험(가짜 브라우저) ─────────────

    #[test]
    fn launch_plan_goes_same_profile_then_new_then_other_browser_then_headless() {
        let one = launch_plan(1);
        assert_eq!(
            one.iter()
                .map(|s| (s.exe, s.new_profile, s.headless))
                .collect::<Vec<_>>(),
            vec![(0, false, false), (0, true, false), (0, true, true)]
        );
        let two = launch_plan(2);
        assert_eq!(
            two.iter()
                .map(|s| (s.exe, s.new_profile, s.headless))
                .collect::<Vec<_>>(),
            vec![
                (0, false, false),
                (0, true, false),
                (1, true, false),
                (0, true, true),
                (1, true, true)
            ]
        );
        assert_eq!(launch_plan(0).len(), 3, "0개여도 한 개로 본다");
    }

    #[test]
    fn profile_names_and_failure_sentence_are_plain() {
        assert_eq!(profile_suffix("cdp-profile", "cdp-profile-3"), Some(3));
        assert_eq!(profile_suffix("cdp-profile", "cdp-profile"), None);
        assert_eq!(profile_suffix("cdp-profile", "cdp-profile-x"), None);
        assert_eq!(profile_suffix("cdp-profile", "cdp-profile-"), None);
        assert_eq!(profile_suffix("cdp-profile", "other-3"), None);
        assert_eq!(attempt_label("edge", false, false), "Edge");
        assert_eq!(attempt_label("chrome", true, false), "Chrome 새 프로필");
        assert_eq!(attempt_label("edge", true, true), "Edge 창 없는 모드");
        let long: Vec<String> = (0..30)
            .map(|i| format!("Edge: 바로 꺼짐(코드 {i})"))
            .collect();
        let s = summarize_failures(&long);
        assert!(s.chars().count() <= 200 && s.ends_with('…'));
        assert_eq!(summarize_failures(&["a".into(), "b".into()]), "a · b");
        let h = launch_args_for(Path::new("p"), "n", true);
        assert!(h.iter().any(|a| a == "--headless=new"));
        assert!(!h.iter().any(|a| a.starts_with("--window-position")));
        assert_eq!(h.last().unwrap(), "about:blank#lb-n");
        assert!(!launch_args(Path::new("p"), "n")
            .iter()
            .any(|a| a == "--headless=new"));
    }

    #[cfg(unix)]
    mod fake {
        use super::*;
        use std::os::unix::fs::PermissionsExt;
        use std::sync::atomic::AtomicBool;
        use std::sync::OnceLock;

        /// 가짜 브라우저(셸 스크립트): 인자에 따라 바로 끝나거나, 가짜 DevToolsActivePort 를 쓰고 멈춤 파일이 생길 때까지 떠 있는다.
        pub fn script() -> PathBuf {
            static P: OnceLock<PathBuf> = OnceLock::new();
            P.get_or_init(|| {
                let p =
                    std::env::temp_dir().join(format!("lb-fake-browser-{}.sh", std::process::id()));
                let body = r#"#!/bin/sh
dir=""; port=""; stop=""; log=""; need=""; failbase=""; failall=""; headless=""; hang=""
for a in "$@"; do
  case "$a" in
    --user-data-dir=*) dir="${a#--user-data-dir=}";;
    --fake-port=*) port="${a#--fake-port=}";;
    --fake-stop=*) stop="${a#--fake-stop=}";;
    --fake-log=*) log="${a#--fake-log=}";;
    --fake-need-headless) need=1;;
    --fake-fail-all) failall=1;;
    --fake-hang-file=*) hang="${a#--fake-hang-file=}";;
    --fake-fail-basename=*) failbase="${a#--fake-fail-basename=}";;
    --headless=new) headless=1;;
  esac
done
[ -n "$log" ] && echo "$(basename "$dir") h=${headless:-0}" >> "$log"
[ -n "$failall" ] && exit 7
if [ -n "$hang" ] && [ -f "$hang" ]; then
  while [ -f "$hang" ]; do sleep 0.1; done
  exit 0
fi
[ -n "$need" ] && [ -z "$headless" ] && exit 3
[ -n "$failbase" ] && [ "$(basename "$dir")" = "$failbase" ] && exit 0
printf '%s\n/devtools/browser/fake\n' "$port" > "$dir/DevToolsActivePort"
while [ ! -f "$stop" ]; do sleep 0.1; done
"#;
                std::fs::write(&p, body).unwrap();
                std::fs::set_permissions(&p, std::fs::Permissions::from_mode(0o755)).unwrap();
                p
            })
            .clone()
        }

        /// 가짜 DevTools 서버: `Browser.getVersion`·`Target.getTargets/createTarget/closeTarget`·`Browser.close` 에 답한다.
        /// `Browser.close` 를 받으면 멈춤 파일을 만들고 문을 닫는다.
        pub struct Server {
            pub port: u16,
        }

        pub fn serve(stop_file: PathBuf) -> Server {
            let l = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
            let port = l.local_addr().unwrap().port();
            l.set_nonblocking(true).unwrap();
            let done = Arc::new(AtomicBool::new(false));
            let pages: Arc<Mutex<Vec<(String, String)>>> = Arc::new(Mutex::new(Vec::new()));
            std::thread::spawn(move || {
                while !done.load(Ordering::Relaxed) {
                    let Ok((s, _)) = l.accept() else {
                        std::thread::sleep(Duration::from_millis(10));
                        continue;
                    };
                    let _ = s.set_nonblocking(false);
                    let (done, pages, stop_file) = (done.clone(), pages.clone(), stop_file.clone());
                    std::thread::spawn(move || {
                        let Ok(mut ws) = tungstenite::accept(s) else {
                            return;
                        };
                        while let Ok(m) = ws.read() {
                            let Ok(t) = m.to_text() else { continue };
                            let Ok(v) = serde_json::from_str::<Value>(t) else {
                                continue;
                            };
                            let id = v["id"].as_u64().unwrap_or(0);
                            let result = match v["method"].as_str().unwrap_or("") {
                                "Browser.getVersion" => json!({"product": "Chrome/1.0"}),
                                "Target.getTargets" => json!({"targetInfos": lock(&pages)
                                    .iter()
                                    .map(|(i, u)| json!({"targetId": i, "type": "page", "title": "", "url": u}))
                                    .collect::<Vec<_>>()}),
                                "Target.createTarget" => {
                                    let mut g = lock(&pages);
                                    let tid = format!("T{}", g.len() + 1);
                                    g.push((
                                        tid.clone(),
                                        v["params"]["url"].as_str().unwrap_or("").to_string(),
                                    ));
                                    json!({"targetId": tid})
                                }
                                "Target.closeTarget" => {
                                    let tid = v["params"]["targetId"].as_str().unwrap_or("");
                                    lock(&pages).retain(|(i, _)| i != tid);
                                    json!({"success": true})
                                }
                                "Browser.close" => {
                                    let _ = std::fs::write(&stop_file, "x");
                                    done.store(true, Ordering::Relaxed);
                                    json!({})
                                }
                                _ => json!({}),
                            };
                            let _ = ws.send(Message::text(
                                json!({"id": id, "result": result}).to_string(),
                            ));
                        }
                    });
                }
            });
            Server { port }
        }

        pub struct Env {
            pub dir: PathBuf,
            pub base: PathBuf,
            pub stop: PathBuf,
            pub log: PathBuf,
        }

        pub fn env(name: &str) -> Env {
            let dir = std::env::temp_dir().join(format!("lb-cdp-{name}-{}", std::process::id()));
            let _ = std::fs::remove_dir_all(&dir);
            std::fs::create_dir_all(&dir).unwrap();
            Env {
                base: dir.join("cdp-profile"),
                stop: dir.join("stop"),
                log: dir.join("log"),
                dir,
            }
        }

        impl Env {
            pub fn backend(&self, port: u16, extra: &[&str]) -> CdpBackend {
                let mut a: Vec<String> = vec![
                    format!("--fake-port={port}"),
                    format!("--fake-stop={}", self.stop.display()),
                    format!("--fake-log={}", self.log.display()),
                ];
                a.extend(extra.iter().map(|s| s.to_string()));
                let b = CdpBackend::new(self.base.clone()).with_test_browser(script(), a);
                b.set_allowed(true);
                b
            }
            pub fn log(&self) -> Vec<String> {
                std::fs::read_to_string(&self.log)
                    .unwrap_or_default()
                    .lines()
                    .map(str::to_string)
                    .collect()
            }
        }

        /// 새로 쓴 실행 파일을 곧바로 실행할 때 드물게 나는 "Text file busy"(오류 26)는 한 번 더 해 본다.
        pub fn start_retrying(b: &CdpBackend, e: &Env) -> Result<(), CdpError> {
            let mut r = b.start();
            for _ in 0..5 {
                match &r {
                    Err(CdpError::Failed(m)) if m.contains("오류 26") => {
                        let _ = std::fs::remove_file(&e.log);
                        std::thread::sleep(Duration::from_millis(200));
                        r = b.start();
                    }
                    _ => break,
                }
            }
            r
        }
    }

    /// 첫 시도(기본 프로필)가 바로 꺼져도 새 프로필로 다시 시도해 연다. 다음에 다시 열 때는 잘 됐던 프로필부터 쓴다. 죽은 포트의 낡은 파일은 건너뛴다.
    #[cfg(unix)]
    #[test]
    fn locked_profile_falls_back_to_a_new_profile_and_remembers_it() {
        let e = fake::env("newprof");
        let srv = fake::serve(e.stop.clone());
        // 낡은 포트 파일(이미 닫힌 포트): 이어 쓰기가 건너뛰어야 한다
        let dead = {
            let l = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
            l.local_addr().unwrap().port()
        };
        std::fs::create_dir_all(&e.base).unwrap();
        std::fs::write(
            e.base.join("DevToolsActivePort"),
            format!("{dead}\n/devtools/browser/old\n"),
        )
        .unwrap();
        let b = e.backend(srv.port, &["--fake-fail-basename=cdp-profile"]);
        fake::start_retrying(&b, &e).expect("두 번째 시도(새 프로필)에서 열려야 해요");
        let v = b.view();
        assert_eq!(v.state, "running");
        assert_eq!(v.mode, "normal");
        assert_eq!(e.log(), vec!["cdp-profile h=0", "cdp-profile-1 h=0"]);
        assert!(v.profile_changed, "기본 프로필 대신 새 프로필로 열렸다");
        b.stop();
        assert!(
            e.dir.join("cdp-profile-1").is_dir(),
            "잘 된 프로필은 남긴다"
        );
        // 다시 열면 잘 됐던 프로필(번호 붙은 것)부터
        let _ = std::fs::remove_file(&e.stop);
        let _ = std::fs::remove_file(&e.log);
        let srv2 = fake::serve(e.stop.clone());
        let b2 = e.backend(srv2.port, &["--fake-fail-basename=cdp-profile"]);
        fake::start_retrying(&b2, &e).expect("start 2");
        assert_eq!(e.log(), vec!["cdp-profile-1 h=0"]);
        b2.stop();
        let _ = std::fs::remove_dir_all(&e.dir);
    }

    /// 띄우기가 느려도(여기서는 브라우저가 준비 신호를 안 줌) 상태 확인·명령·닫기는 즉시 돌아오고, 닫으면 진행 중 시도가 끊긴다. 취소한 뒤 새로 열기는 정상.
    #[cfg(unix)]
    #[test]
    fn slow_launch_never_blocks_view_run_or_stop_and_stop_cancels_it() {
        let e = fake::env("slow");
        let hang = e.dir.join("hang");
        std::fs::write(&hang, "x").unwrap();
        let srv = fake::serve(e.stop.clone());
        let b = Arc::new(e.backend(srv.port, &[&format!("--fake-hang-file={}", hang.display())]));
        b.start_async();
        assert!(b.starting());
        // 첫 시도가 시작해 단계가 보일 때까지(느린 CI 에서도 넉넉히)
        let t0 = Instant::now();
        while b.view().step == 0 {
            assert!(t0.elapsed() < Duration::from_secs(20), "단계가 안 보임");
            std::thread::sleep(Duration::from_millis(20));
        }
        // 띄우는 도중에도 즉시 돌아온다(락을 쥔 채 기다리지 않는다)
        let t = Instant::now();
        let v = b.view();
        assert_eq!(v.state, "starting");
        assert!(v.step >= 1 && v.steps >= v.step, "{v:?}");
        let r = b.run(&json!({"cmd": "tabs"}));
        assert_eq!(r["status"], "tab_not_found");
        assert!(b.set_window_visible(true)["status"] != "ok");
        assert!(
            t.elapsed() < Duration::from_secs(3),
            "view/run 이 막혔다: {:?}",
            t.elapsed()
        );
        // 닫기: 즉시 돌아오고, 띄우던 쪽이 곧 그만둔다
        let t = Instant::now();
        b.stop();
        assert!(t.elapsed() < Duration::from_secs(3), "stop 이 막혔다");
        let t = Instant::now();
        while b.starting() {
            assert!(t.elapsed() < Duration::from_secs(20), "취소가 안 먹음");
            std::thread::sleep(Duration::from_millis(20));
        }
        let v = b.view();
        assert_eq!(
            v.state, "stopped",
            "취소는 실패 문장을 남기지 않는다: {v:?}"
        );
        assert_eq!(v.step, 0);
        // 취소한 뒤 새로 열기: 이번에는 멈추지 않게 하고 연다
        std::fs::remove_file(&hang).unwrap();
        let _ = std::fs::remove_file(&e.stop);
        let _ = std::fs::remove_file(&e.log);
        let srv2 = fake::serve(e.stop.clone());
        let b2 = e.backend(srv2.port, &[]);
        fake::start_retrying(&b2, &e).expect("취소 뒤 새로 열기");
        assert_eq!(b2.view().state, "running");
        b2.stop();
        let _ = std::fs::remove_dir_all(&e.dir);
    }

    /// 같은 백엔드로 취소 직후 바로 다시 열어도 정상(옛 시도가 새 시도의 결과를 망치지 않는다).
    #[test]
    fn kill_zero_only_counts_no_such_process_as_dead() {
        assert!(kill_says_dead(false, "kill: (123): No such process\n"));
        assert!(!kill_says_dead(false, "kill: (1): Operation not permitted"));
        assert!(!kill_says_dead(true, ""));
    }

    #[cfg(unix)]
    #[test]
    fn restart_right_after_cancel_works_on_the_same_backend() {
        let e = fake::env("recancel");
        let hang = e.dir.join("hang");
        std::fs::write(&hang, "x").unwrap();
        let srv = fake::serve(e.stop.clone());
        let b = Arc::new(e.backend(srv.port, &[&format!("--fake-hang-file={}", hang.display())]));
        b.start_async();
        let t0 = Instant::now();
        while b.view().step == 0 {
            assert!(t0.elapsed() < Duration::from_secs(20));
            std::thread::sleep(Duration::from_millis(20));
        }
        b.stop();
        // 결정적으로: 가짜 브라우저가 hang 파일 때문에 아직 매달려 있는 동안(옛 시도가 끝날 수 없다) 다시 요청한다.
        // 조용히 무시되면 안 된다(기억했다가 옛 시도가 끝나면 이어서 연다).
        assert!(
            b.starting(),
            "옛 시도가 아직 진행 중이어야 이 시험이 뜻이 있다"
        );
        b.start_async();
        assert!(
            b.restart_wanted.load(Ordering::SeqCst),
            "취소된 시도 중의 재요청은 기억돼야 한다"
        );
        assert_ne!(b.view().state, "running");
        // 이제 매달림을 풀어 옛 시도가 끝나게 한다.
        std::fs::remove_file(&hang).unwrap();
        let t0 = Instant::now();
        loop {
            let v = b.view();
            if v.state == "running" {
                break;
            }
            assert!(
                t0.elapsed() < Duration::from_secs(120),
                "취소 뒤 재요청이 무시됐다: {v:?}"
            );
            std::thread::sleep(Duration::from_millis(50));
        }
        b.stop();
        let _ = std::fs::remove_dir_all(&e.dir);
    }

    /// 새 프로필이 성공해도 직전에 쓰던 프로필(로그인 세션)은 남기고 오래된 것만 지운다. 쓰고 있어 잠긴 폴더는 건너뛰고,
    /// 프로필이 바뀌면 알린다(같은 프로필로 열면 알림이 사라진다).
    #[cfg(unix)]
    #[test]
    fn newest_two_profiles_are_kept_locked_ones_skipped_and_change_is_reported() {
        let e = fake::env("keep");
        let srv = fake::serve(e.stop.clone());
        for n in 1..=4 {
            std::fs::create_dir_all(e.dir.join(format!("cdp-profile-{n}"))).unwrap();
        }
        // 가장 큰 번호(4)가 안 열리면 새 프로필(5)로: 5(성공)·4(직전)는 남고 3·2 는 지워진다. 1 은 잠겨 있어 남는다.
        std::fs::write(e.dir.join("cdp-profile-1").join("SingletonLock"), "x").unwrap();
        let b = e.backend(srv.port, &["--fake-fail-basename=cdp-profile-4"]);
        fake::start_retrying(&b, &e).expect("새 프로필로 열려야 해요");
        let v = b.view();
        assert_eq!(v.state, "running");
        assert!(v.profile_changed, "프로필이 바뀌었다고 알려야 해요");
        let has = |n: u32| e.dir.join(format!("cdp-profile-{n}")).is_dir();
        assert!(has(5) && has(4), "성공한 것과 직전 것은 남는다");
        assert!(!has(3) && !has(2), "그보다 오래된 폴더는 지운다");
        assert!(has(1), "잠긴 폴더는 건드리지 않는다");
        b.stop();
        // 이번에는 잘 됐던 5 로 다시 열린다: 같은 프로필이라 알림이 없다
        let _ = std::fs::remove_file(&e.stop);
        let srv2 = fake::serve(e.stop.clone());
        let b2 = e.backend(srv2.port, &["--fake-fail-basename=cdp-profile-4"]);
        fake::start_retrying(&b2, &e).expect("start 2");
        assert!(!b2.view().profile_changed);
        b2.stop();
        let _ = std::fs::remove_dir_all(&e.dir);
    }

    /// 일반 모드가 모두 실패하면 창 없는 모드로 마지막 시도: 상태에 방식을 기록하고, 창 보이기는 알아듣게 거절한다.
    #[cfg(unix)]
    #[test]
    fn headless_is_the_last_resort_and_is_recorded() {
        let e = fake::env("headless");
        let srv = fake::serve(e.stop.clone());
        let b = e.backend(srv.port, &["--fake-need-headless"]);
        fake::start_retrying(&b, &e).expect("창 없는 모드로 열려야 해요");
        assert_eq!(
            e.log(),
            vec!["cdp-profile h=0", "cdp-profile-1 h=0", "cdp-profile-1 h=1"]
        );
        let v = b.view();
        assert_eq!((v.state, v.mode), ("running", "headless"));
        assert!(v.note.is_empty());
        let r = b.set_window_visible(true);
        assert_eq!(r["status"], "unsupported");
        assert!(!b.window_visible());
        b.stop();
        let _ = std::fs::remove_dir_all(&e.dir);
    }

    /// 모든 길이 실패하면 시도마다의 이유가 한 문장으로 남는다(개인 경로 없음). 만들었던 새 프로필 폴더는 정리된다.
    #[cfg(unix)]
    #[test]
    fn all_attempts_failing_leaves_one_plain_reason_sentence() {
        let e = fake::env("allfail");
        let b = e.backend(1, &["--fake-fail-all"]);
        let r = fake::start_retrying(&b, &e);
        let Err(CdpError::Failed(m)) = r else {
            panic!("실패해야 해요: {r:?}");
        };
        assert!(m.contains("Chrome: 바로 꺼짐(코드 7)"), "{m}");
        assert!(m.contains("Chrome 새 프로필: 바로 꺼짐(코드 7)"), "{m}");
        assert!(m.contains("Chrome 창 없는 모드: 바로 꺼짐(코드 7)"), "{m}");
        assert!(
            !m.contains(&e.dir.display().to_string()),
            "경로가 들어가면 안 돼요: {m}"
        );
        assert!(m.chars().count() <= 200);
        let v = b.view();
        assert_eq!((v.state, v.error.as_str()), ("failed", m.as_str()));
        assert!(v.note.is_empty());
        assert!(
            !e.dir.join("cdp-profile-1").exists(),
            "실패한 새 프로필은 지운다"
        );
        let _ = std::fs::remove_dir_all(&e.dir);
    }

    /// 앱이 강제 종료돼 남은 브라우저(포트 파일이 살아 있음)는 새로 띄우지 않고 이어 쓴다. 닫으면 그 브라우저도 닫힌다.
    #[cfg(unix)]
    #[test]
    fn leftover_browser_is_reused_instead_of_launching_a_second_one() {
        let e = fake::env("reuse");
        let srv = fake::serve(e.stop.clone());
        std::fs::create_dir_all(&e.base).unwrap();
        std::fs::write(
            e.base.join("DevToolsActivePort"),
            format!("{}\n/devtools/browser/left\n", srv.port),
        )
        .unwrap();
        // 실행하면 로그가 남으니, 로그가 없으면 새 프로세스를 띄우지 않았다는 뜻이다
        let b = e.backend(1, &["--fake-fail-all"]);
        b.start().expect("이어 써야 해요");
        assert!(
            e.log().is_empty(),
            "새 브라우저를 띄우면 안 돼요: {:?}",
            e.log()
        );
        let v = b.view();
        assert_eq!(
            (v.state, v.browser.as_str(), v.mode),
            ("running", "chrome", "normal")
        );
        let t = b.run(&json!({"cmd":"tabs"}));
        assert_eq!(t["status"], "ok", "{t}");
        b.stop();
        assert_eq!(b.view().state, "stopped");
        assert!(e.stop.exists(), "Browser.close 가 전달돼야 해요");
        let _ = std::fs::remove_dir_all(&e.dir);
    }

    /// 진짜 크롬이 있고 화면(DISPLAY)이 없는 리눅스에서만(`-- --ignored real_chromium_falls_back`): 일반 모드는 못 뜨니 저절로 창 없는 모드로 열리고,
    /// 앱이 강제 종료돼 브라우저만 남은 상황(새 백엔드가 같은 폴더로 시작)에서는 그 브라우저를 이어 쓴다.
    #[test]
    #[ignore]
    fn real_chromium_falls_back_to_headless_and_reuses_leftover() {
        let Some(exe) = find_browser("") else {
            eprintln!("브라우저 없음: 건너뜀");
            return;
        };
        let prof = std::env::temp_dir()
            .join(format!("lb-cdp-fb-{}", std::process::id()))
            .join("cdp-profile");
        let _ = std::fs::remove_dir_all(prof.parent().unwrap());
        let extra = vec!["--no-sandbox".to_string(), "--disable-gpu".to_string()];
        let b = CdpBackend::new(prof.clone()).with_test_browser(exe.clone(), extra.clone());
        b.set_allowed(true);
        b.start().expect("start");
        let v = b.view();
        assert_eq!(v.state, "running");
        eprintln!("방식: {}", v.mode);
        assert!(b.run(&json!({"cmd":"tabs"}))["status"] == "ok");
        // 앱 강제 종료 흉내: 백엔드를 닫지 않고 버린다(Drop 이 브라우저를 닫지 못하게 잊어 버린다)
        let leftover_port = lock(&b.st).run.as_ref().map(|r| r.port).unwrap();
        std::mem::forget(b);
        let b2 = CdpBackend::new(prof.clone()).with_test_browser(exe, extra);
        b2.set_allowed(true);
        b2.start().expect("reuse");
        let again = lock(&b2.st)
            .run
            .as_ref()
            .map(|r| (r.port, r.child.is_none()));
        assert_eq!(
            again,
            Some((leftover_port, true)),
            "남은 브라우저를 이어 써야 해요"
        );
        assert!(b2.run(&json!({"cmd":"tabs"}))["status"] == "ok");
        b2.stop();
        let _ = std::fs::remove_dir_all(prof.parent().unwrap());
    }

    /// 진짜 크롬/엣지가 있는 컴퓨터에서만(`cargo test -p lb-net --lib real_chromium -- --ignored`): 전용 창을 헤드리스로 띄워 끝까지 돌려 본다.
    #[test]
    #[ignore]
    fn real_chromium_end_to_end() {
        use std::io::{Read, Write as _};
        let Some(exe) = find_browser("") else {
            eprintln!("브라우저 없음: 건너뜀");
            return;
        };
        // 1) 시험용 웹 페이지(127.0.0.1)
        let l = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let web_port = l.local_addr().unwrap().port();
        std::thread::spawn(move || {
            for s in l.incoming().flatten() {
                let mut s = s;
                let mut b = [0u8; 2048];
                let _ = s.read(&mut b);
                let html = r##"<html><head><title>시험</title></head><body style="height:3000px">
                <button id=b onclick="document.title='clicked:'+event.isTrusted">누르기</button>
                <input id=i placeholder="이름" onkeydown="if(event.key==='Enter')document.title='enter:'+this.value">
                <a href="#x">링크</a></body></html>"##;
                let _ = write!(s, "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{html}", html.len());
            }
        });
        let prof = std::env::temp_dir().join(format!("lb-cdp-real-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&prof);
        let b = CdpBackend::new(prof.clone()).with_test_browser(
            exe,
            vec![
                "--headless=new".into(),
                "--no-sandbox".into(),
                "--disable-gpu".into(),
            ],
        );
        b.set_allowed(true);
        b.start().expect("start");
        assert_eq!(b.view().state, "running");
        let url = format!("http://127.0.0.1:{web_port}/");
        let r = b.run(&json!({"cmd":"new_tab","args":{"url":url}}));
        assert_eq!(r["status"], "ok", "{r}");
        let tab = r["data"]["tab_id"].as_i64().unwrap();
        std::thread::sleep(Duration::from_millis(800));
        let tabs = b.run(&json!({"cmd":"tabs"}));
        assert!(
            tabs["data"]["tabs"].as_array().unwrap().len() >= 2,
            "{tabs}"
        );
        let snap = b.run(&json!({"cmd":"snapshot","tab_id":tab}));
        assert_eq!(snap["status"], "ok", "{snap}");
        let els = snap["data"]["elements"].as_array().unwrap();
        assert!(els.iter().any(|e| e["label"] == "누르기"), "{snap}");
        let sid = snap["data"]["snap"].as_u64().unwrap();
        let bn = els.iter().find(|e| e["label"] == "누르기").unwrap()["n"]
            .as_u64()
            .unwrap();
        let inp = els.iter().find(|e| e["label"] == "이름").unwrap()["n"]
            .as_u64()
            .unwrap();
        let c = b.run(&json!({"cmd":"click","tab_id":tab,"args":{"snap":sid,"el":bn}}));
        assert_eq!(c["status"], "ok", "{c}");
        let t = b.run(&json!({"cmd":"type","tab_id":tab,"args":{"snap":sid,"el":inp,"text":"안녕","enter":true,"append":false}}));
        assert_eq!(t["status"], "ok", "{t}");
        let title = b.run(&json!({"cmd":"tabs"}));
        let titles: Vec<String> = title["data"]["tabs"]
            .as_array()
            .unwrap()
            .iter()
            .map(|t| t["title"].as_str().unwrap_or("").to_string())
            .collect();
        assert!(
            titles.iter().any(|t| t == "enter:안녕"),
            "진짜 클릭·입력·엔터: {titles:?}"
        );
        let sc = b.run(&json!({"cmd":"scroll","tab_id":tab,"args":{"dir":"bottom"}}));
        assert_eq!(sc["status"], "ok", "{sc}");
        let shot = b.run(&json!({"cmd":"screenshot","tab_id":tab}));
        assert_eq!(shot["status"], "ok", "{shot}");
        assert!(shot["data"]["b64"].as_str().unwrap().len() < 48_000);
        let nav = b.run(&json!({"cmd":"navigate","tab_id":tab,"args":{"url":format!("http://127.0.0.1:{web_port}/?z=1")}}));
        assert_eq!(nav["status"], "ok", "{nav}");
        let st = b.run(&json!({"cmd":"snapshot","tab_id":999}));
        assert_eq!(st["status"], "tab_not_found");
        assert_eq!(
            b.run(&json!({"cmd":"close_tab","tab_id":tab}))["status"],
            "ok"
        );
        b.stop();
        assert_eq!(b.view().state, "stopped");
        let _ = std::fs::remove_dir_all(prof);
    }
}
