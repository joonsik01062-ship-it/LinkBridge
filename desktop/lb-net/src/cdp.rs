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
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};
use tungstenite::protocol::WebSocketConfig;
use tungstenite::{Message, WebSocket};

/// 탭 번호의 이름 공간 번호(확장 인스턴스는 1부터 쓰므로 겹치지 않는다).
pub const CDP_SLOT: u32 = 255;
/// 한 번 부르는 시간 상한.
const CALL_TIMEOUT: Duration = Duration::from_secs(10);
const LAUNCH_TIMEOUT: Duration = Duration::from_secs(20);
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
    vec![
        format!("--user-data-dir={}", profile.display()),
        "--remote-debugging-port=0".into(),
        "--remote-debugging-address=127.0.0.1".into(),
        "--no-first-run".into(),
        "--no-default-browser-check".into(),
        "--disable-background-timer-throttling".into(),
        "--disable-renderer-backgrounding".into(),
        "--disable-backgrounding-occluded-windows".into(),
        "--disable-features=CalculateNativeWinOcclusion".into(),
        "--window-position=-32000,-32000".into(),
        "--window-size=1280,800".into(),
        format!("about:blank#lb-{nonce}"),
    ]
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
        let addr = SocketAddrV4::new(Ipv4Addr::LOCALHOST, port);
        let s = TcpStream::connect_timeout(&addr.into(), Duration::from_secs(3))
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
    child: Child,
    port: u16,
    path: String,
    kind: &'static str,
    conn: Option<Conn>,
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
    pub fn start_async(self: &Arc<Self>) {
        if self.starting.swap(true, Ordering::SeqCst) {
            return;
        }
        let me = self.clone();
        std::thread::spawn(move || {
            let _ = me.start_inner();
            me.starting.store(false, Ordering::SeqCst);
        });
    }

    pub fn view(&self) -> CdpView {
        if self.starting() {
            return CdpView {
                state: "starting",
                allowed: self.allowed(),
                browser: String::new(),
                error: String::new(),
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
        let mut g = lock(&self.st);
        reap(&mut g);
        // 여는 요청(폰의 명시 요청·노트북 버튼·허용 재토글)만 여기까지 온다: 자동 재오픈 금지를 푼다.
        self.auto_off.store(false, Ordering::Relaxed);
        if g.run.is_some() {
            return Ok(());
        }
        match self.launch() {
            Ok(r) => {
                g.run = Some(r);
                g.last_err = None;
                self.visible.store(false, Ordering::Relaxed);
                Ok(())
            }
            Err(e) => {
                g.last_err = Some(e.clone());
                Err(e)
            }
        }
    }

    /// 전용 창을 화면에 보이게/숨기게 한다. 떠 있지 않으면 `tab_not_found` 응답. 성공하면 [`window_visible`](Self::window_visible)이 따라간다.
    pub fn set_window_visible(&self, visible: bool) -> Value {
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
        let mut g = lock(&self.st);
        if let Some(r) = g.run.take() {
            shutdown(r);
        }
    }

    fn launch(&self) -> Result<Running, CdpError> {
        let exe = match &self.exe_override {
            Some(p) => p.clone(),
            None => find_browser("").ok_or(CdpError::NoBrowser)?,
        };
        let fail = |m: &str| CdpError::Failed(m.to_string());
        std::fs::create_dir_all(&self.profile_dir)
            .map_err(|_| fail("프로필 폴더를 만들지 못했어요."))?;
        let port_file = self.profile_dir.join("DevToolsActivePort");
        let _ = std::fs::remove_file(&port_file);
        let mut nb = [0u8; 12];
        getrandom::getrandom(&mut nb).map_err(|_| fail("무작위 값을 만들지 못했어요."))?;
        let nonce: String = nb.iter().map(|b| format!("{b:02x}")).collect();
        let mut child = Command::new(&exe)
            .args(
                launch_args(&self.profile_dir, &nonce)
                    .into_iter()
                    .chain(self.extra_args.iter().cloned()),
            )
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .map_err(|_| fail("브라우저를 실행하지 못했어요."))?;
        let kind = kind_of_path(&exe);
        let end = Instant::now() + LAUNCH_TIMEOUT;
        let (port, path) = loop {
            if let Ok(Some(_)) = child.try_wait() {
                return Err(fail(
                    "브라우저가 바로 꺼졌어요. 전용 창 프로필을 쓰는 브라우저가 이미 떠 있는지 확인해 주세요.",
                ));
            }
            if let Some(p) = std::fs::read_to_string(&port_file)
                .ok()
                .and_then(|c| parse_devtools_active_port(&c))
            {
                break p;
            }
            if Instant::now() >= end {
                let _ = child.kill();
                let _ = child.wait();
                return Err(fail("브라우저가 제때 준비되지 않았어요."));
            }
            std::thread::sleep(Duration::from_millis(100));
        };
        let mut r = Running {
            child,
            port,
            path,
            kind,
            conn: None,
        };
        // 우리가 띄운 브라우저가 맞는지: 시작 표식이 탭에 보여야 한다.
        let verified = (|| {
            let mut c = Conn::connect(r.port, &r.path).ok()?;
            for i in 0..25 {
                let t = c
                    .call("Target.getTargets", json!({}), None, CALL_TIMEOUT)
                    .ok()?;
                if nonce_present(&page_targets(&t), &nonce) {
                    return Some(c);
                }
                // 시작 주소가 열리지 않는 모드(헤드리스 등)도 있으니, 표식 주소의 탭을 우리가 직접 만들어 보이는지 본다.
                if i == 3 {
                    let made = c
                        .call(
                            "Target.createTarget",
                            json!({"url": format!("about:blank#lb-{nonce}")}),
                            None,
                            CALL_TIMEOUT,
                        )
                        .ok()?;
                    let tid = made.get("targetId").and_then(Value::as_str)?.to_string();
                    let t2 = c
                        .call("Target.getTargets", json!({}), None, CALL_TIMEOUT)
                        .ok()?;
                    let seen = page_targets(&t2).iter().any(|x| x.id == tid);
                    let _ = c.call(
                        "Target.closeTarget",
                        json!({"targetId": tid}),
                        None,
                        CALL_TIMEOUT,
                    );
                    if seen {
                        return Some(c);
                    }
                }
                std::thread::sleep(Duration::from_millis(200));
            }
            None
        })();
        match verified {
            Some(c) => {
                r.conn = Some(c);
                Ok(r)
            }
            None => {
                shutdown(r);
                Err(fail("전용 창 브라우저를 확인하지 못했어요."))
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

/// 브라우저가 이미 끝났으면 정리한다.
/// 스스로 끝난 것을 찾았으면 `true`(사용자가 창을 X로 닫은 경우 등: 부른 쪽이 자동 재오픈을 막는다).
fn reap(g: &mut State) -> bool {
    if let Some(r) = g.run.as_mut() {
        if let Ok(Some(_)) = r.child.try_wait() {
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
        if let Ok(Some(_)) = r.child.try_wait() {
            return;
        }
        std::thread::sleep(Duration::from_millis(100));
    }
    let _ = r.child.kill();
    let _ = r.child.wait();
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
            child,
            port: 1,
            path: String::new(),
            kind: "chrome",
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
            child,
            port: 1,
            path: String::new(),
            kind: "chrome",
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
