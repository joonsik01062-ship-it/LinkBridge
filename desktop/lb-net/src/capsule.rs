//! 제작팀 D "작업 바통·작업 타임캡슐·나만의 동작 녹화"(규격 2.24, 메시지 0x1101 CAPSULE_CMD / 0x1102 CAPSULE_STATE).
//! 세 기능이 **같은 저장 구조**([`Capsule`]: 사이트 주소 열기·창 위치 맞추기·확인받기 단계의 묶음)를 쓴다.
//!
//! - 작업 바통(33): 지금 열린 창 제목·사이트 주소 목록을 폰에 보여 준다(저장하지 않음, 메모는 폰이 한 줄 붙인다). 제외한 앱은 목록에 없다.
//! - 작업 타임캡슐: 같은 목록을 이름을 붙여 노트북에 저장해 두었다가 다음 날 복원한다.
//! - 동작 녹화(42): 같은 구조에 단계를 고치고(이름·삭제·주소 추가·확인받기 추가) 반복 실행한다. "녹화"는 사용자가 화면을 차려 둔 모습을 찍는 방식이다(키 입력·마우스 클릭은 기록하지 않는다).
//!
//! **복원은 기존 동작만 쓴다**: 사이트는 기본 브라우저로 새 탭을 열고([`crate::page_handoff::SystemOpener`]와 같은 규칙), 창은 이미 열려 있는 창을 찾아 위치만 맞춘다.
//! 프로그램을 새로 실행하지는 않는다(그래서 앱별 복원 범위가 다르다: 브라우저 주소는 확장 프로그램이 연결돼 있어야 알 수 있고, 일반 프로그램은 "열려 있으면 위치만" 맞춘다).
//! 화면이 저장할 때와 다르거나(모니터 구성·창을 찾지 못함) 확인받기 단계를 만나면 **멈추고 폰에 묻는다**. 언제든 폰·노트북에서 정지할 수 있다.
//!
//! 창 제목·주소를 읽는 기능이라 허용 스위치는 **기본 꺼짐**이고, 제외 앱 목록(실행 파일 이름)에 있는 앱은 읽은 결과에서 아예 뺀다.
//! 모든 내용은 같은 Wi-Fi 직접 연결로만 오가며(중계 금지) 인터넷으로 나가지 않는다.
use crate::link::FrameHandler;
use crate::screen_source::Sink;
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

/// 저장할 수 있는 묶음 수.
pub const MAX_CAPSULES: usize = 20;
/// 묶음 하나의 단계 수.
pub const MAX_STEPS: usize = 40;
/// 이름·메모 글자 수.
pub const MAX_NAME: usize = 30;
pub const MAX_TEXT: usize = 120;
const TITLE_MAX: usize = 80;
const EXCLUDE_MAX: usize = 30;
const ASK_TTL: Duration = Duration::from_secs(120);
const DRAFT_TTL: Duration = Duration::from_secs(600);
const PLACE_RETRIES: u8 = 6;
const MAX_CMD_PER_MIN: usize = 60;

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

// ───────────────────────── 설정 ─────────────────────────

/// 허용 스위치(기본 꺼짐)와 제외 앱(실행 파일 이름, 소문자).
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub struct CapsuleSettings {
    pub enabled: bool,
    pub exclude: Vec<String>,
    /// 참이면 시크릿·비공개 창과 은행·메신저로 보이는 창·주소도 읽는다. 기본 거짓(빼고 읽는다).
    pub allow_sensitive: bool,
}

/// 처음부터 제외해 두는 앱(비밀번호 관리자). 사용자가 목록에서 지울 수 있다.
pub fn default_exclude() -> Vec<String> {
    [
        "keepass.exe",
        "keepassxc.exe",
        "1password.exe",
        "bitwarden.exe",
    ]
    .iter()
    .map(|s| (*s).to_string())
    .collect()
}

impl Default for CapsuleSettings {
    fn default() -> Self {
        CapsuleSettings {
            enabled: false,
            exclude: default_exclude(),
            allow_sensitive: false,
        }
    }
}

/// 사용자가 쓴 제외 목록을 정리한다: 쉼표·줄바꿈 구분, 소문자, 경로 제거, `.exe` 붙이기, 중복·빈 칸 제거.
pub fn normalize_exclude(text: &str) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for part in text.split([',', '\n', ';']) {
        let p = part.trim().to_lowercase();
        let p = p
            .rsplit(['\\', '/'])
            .next()
            .unwrap_or("")
            .trim()
            .to_string();
        if p.is_empty() || p.chars().any(|c| c.is_control()) {
            continue;
        }
        let p = if p.contains('.') {
            p
        } else {
            format!("{p}.exe")
        };
        let p: String = p.chars().take(60).collect();
        if !out.contains(&p) {
            out.push(p);
        }
        if out.len() >= EXCLUDE_MAX {
            break;
        }
    }
    out
}

/// 창 제목·실행 파일·주소에 시크릿(비공개) 탐색, 은행, 메신저로 보이는 낱말이 있는가(기본으로 읽지 않는다. 완벽한 판별은 아니다).
pub fn looks_sensitive(title: &str, exe: &str, host: &str) -> bool {
    const PRIVATE: [&str; 9] = [
        "inprivate",
        "incognito",
        "private browsing",
        "private window",
        "시크릿",
        "비공개",
        "프라이빗",
        "개인 정보 보호 모드",
        "사생활 보호",
    ];
    const KEYWORDS: [&str; 17] = [
        "은행",
        "뱅킹",
        "bank",
        "banking",
        "카카오톡",
        "kakaotalk",
        "카톡",
        "telegram",
        "텔레그램",
        "whatsapp",
        "messenger",
        "메신저",
        "discord",
        "wechat",
        "paypal",
        "토스",
        "증권",
    ];
    const EXES: [&str; 8] = [
        "kakaotalk.exe",
        "telegram.exe",
        "whatsapp.exe",
        "signal.exe",
        "discord.exe",
        "wechat.exe",
        "line.exe",
        "slack.exe",
    ];
    const HOSTS: [&str; 10] = [
        "bank",
        "kbstar",
        "shinhan",
        "wooribank",
        "hanabank",
        "nonghyup",
        "toss.im",
        "paypal",
        "web.whatsapp",
        "web.telegram",
    ];
    let t = title.to_lowercase();
    let e = exe.to_lowercase();
    let h = host.to_lowercase();
    PRIVATE.iter().any(|k| t.contains(k))
        || KEYWORDS.iter().any(|k| t.contains(k))
        || EXES.contains(&e.as_str())
        || HOSTS.iter().any(|k| h.contains(k))
        || h.starts_with("login.")
        || h.starts_with("accounts.")
        || h.starts_with("auth.")
}

fn is_excluded(exe: &str, exclude: &[String]) -> bool {
    let e = exe.to_lowercase();
    exclude.contains(&e)
}

// ───────────────────────── 저장 구조 ─────────────────────────

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct R {
    pub l: i32,
    pub t: i32,
    pub r: i32,
    pub b: i32,
}

impl R {
    fn center(&self) -> (i32, i32) {
        ((self.l + self.r) / 2, (self.t + self.b) / 2)
    }
    fn contains(&self, p: (i32, i32)) -> bool {
        p.0 >= self.l && p.0 < self.r && p.1 >= self.t && p.1 < self.b
    }
}

/// 단계 하나. 사이트 열기·창 위치 맞추기·확인받기. 프로그램을 새로 실행하는 단계는 없다.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "t", rename_all = "snake_case")]
pub enum Step {
    Url {
        url: String,
    },
    Place {
        exe: String,
        /// 창 제목 일부(브라우저는 제목이 바뀌므로 비워 두고 실행 파일 이름만 본다).
        title: String,
        rect: R,
    },
    Confirm {
        text: String,
    },
}

impl Step {
    /// 폰 화면에 보이는 한 줄.
    pub fn label(&self) -> String {
        match self {
            Step::Url { url } => format!("사이트 열기: {}", url.trim_start_matches("https://")),
            Step::Place { exe, title, .. } => {
                if title.is_empty() {
                    format!("창 위치 맞추기: {exe}")
                } else {
                    format!("창 위치 맞추기: {exe} · {title}")
                }
            }
            Step::Confirm { text } => format!("확인받기: {text}"),
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Capsule {
    pub id: String,
    pub name: String,
    /// `capsule`(타임캡슐) 또는 `macro`(동작 녹화).
    pub kind: String,
    pub created_ms: u64,
    pub steps: Vec<Step>,
    /// 저장할 때의 모니터 작업 영역. 복원할 때 다르면 멈추고 묻는다.
    pub mons: Vec<R>,
}

/// 창 하나(OS에서 읽은 값).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct WinSnap {
    pub id: u64,
    pub title: String,
    pub exe: String,
    pub rect: R,
    pub minimized: bool,
    pub elevated: bool,
}

/// 이 OS에서 창·주소를 읽고 여는 일. 시험에서는 가짜.
pub trait CapsuleOs: Send + Sync {
    /// 창 열거·위치 맞추기가 되는 OS인가(Windows만).
    fn supported(&self) -> bool;
    fn windows(&self) -> Vec<WinSnap>;
    /// 모니터 작업 영역.
    fn monitors(&self) -> Vec<R>;
    /// 브라우저 확장이 알려 준 탭(제목, 주소 `host/path`). 확장이 없으면 `None`.
    fn tabs(&self) -> Option<Vec<(String, String)>>;
    fn open_url(&self, url: &str) -> Result<(), String>;
    fn place(&self, id: u64, r: R) -> bool;
    /// 노트북 앞 확인이 필요해졌다(창이 트레이에 숨어 있어도 앱이 창을 꺼내 보여 준다). 기본은 아무것도 안 한다.
    fn attention(&self) {}
}

/// 묶음 저장소(앱 데이터 폴더의 JSON 한 파일). 비밀은 넣지 않는다(창 제목·주소는 넣는다: 사용자가 켠 기능).
pub trait CapsuleStore: Send + Sync {
    fn load(&self) -> Option<String>;
    fn save(&self, text: &str) -> bool;
}

// ───────────────────────── 순수 규칙: 찍기 ─────────────────────────

fn clean(s: &str, max: usize) -> String {
    s.chars()
        .map(|c| if c.is_control() { ' ' } else { c })
        .collect::<String>()
        .trim()
        .chars()
        .take(max)
        .collect()
}

fn is_browser(exe: &str) -> bool {
    matches!(
        exe.to_ascii_lowercase().as_str(),
        "chrome.exe"
            | "msedge.exe"
            | "whale.exe"
            | "brave.exe"
            | "firefox.exe"
            | "opera.exe"
            | "vivaldi.exe"
    )
}

/// 폰에 보여 줄 항목 하나.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Item {
    /// `site`·`window`
    pub kind: &'static str,
    pub text: String,
    pub exe: String,
    /// 복원할 때 어떻게 되는지(앱별 범위를 솔직히).
    pub restore: &'static str,
}

#[derive(Clone, Debug, PartialEq, Eq, Default)]
pub struct Snapshot {
    pub items: Vec<Item>,
    pub steps: Vec<Step>,
    pub mons: Vec<R>,
    /// 제외 앱 때문에 뺀 창 수.
    pub excluded: usize,
    /// 시크릿·은행·메신저로 보여 뺀 수(창+주소).
    pub sensitive: usize,
    /// 관리자 권한 창이라 건드릴 수 없어 뺀 수.
    pub elevated: usize,
    /// 브라우저 창은 있는데 주소를 알 수 없어(확장 프로그램 없음) 복원하지 못하는 수.
    pub no_url: usize,
    pub tabs_known: bool,
}

/// 길고 뒤죽박죽인 조각(토큰·세션·문서 id)인가: 길이 20+ 영숫자/-/_ 에 글자·숫자가 섞임, 16+ 16진수, `=`로 끝나는 base64, 12+ 숫자.
fn token_like(seg: &str) -> bool {
    let n = seg.chars().count();
    if n >= 12 && seg.bytes().all(|b| b.is_ascii_digit()) {
        return true;
    }
    if n >= 16 && seg.bytes().all(|b| b.is_ascii_hexdigit()) {
        return true;
    }
    let body = seg.trim_end_matches('=');
    let ok = body
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'+'));
    if !ok {
        return false;
    }
    let has_d = body.bytes().any(|b| b.is_ascii_digit());
    let has_a = body.bytes().any(|b| b.is_ascii_alphabetic());
    (n >= 20 && has_d && has_a) || (seg.ends_with('=') && n >= 12)
}

/// `host/path`에서 토큰처럼 보이는 조각부터 뒤를 버린다(`?`·`#` 뒤는 처음부터 없다).
fn strip_token_path(hp: &str) -> String {
    let mut parts = hp.trim().split('/');
    let host = parts.next().unwrap_or("");
    let mut out = host.to_string();
    for seg in parts {
        if token_like(seg) {
            break;
        }
        out.push('/');
        out.push_str(seg);
    }
    out
}

/// 사이트 주소 정규화: `?`·`#`이 있으면 버리고, 토큰처럼 보이는 경로 조각은 그 뒤까지 잘라 낸다.
fn site_url(hostpath: &str) -> Option<String> {
    let h = hostpath.trim();
    if h.is_empty() || h.contains(['?', '#', ' ']) || h.chars().any(|c| c.is_control()) {
        return None;
    }
    let h = strip_token_path(h);
    let url = format!("https://{h}");
    lb_core::page_handoff::validate_url(&url).ok()?;
    Some(url)
}

/// 지금 화면을 찍는다. 제외 앱의 창은 목록·단계에서 모두 뺀다(브라우저가 제외 목록에 있으면 그 주소들도 뺀다).
pub fn build_snapshot(
    windows: &[WinSnap],
    tabs: Option<&[(String, String)]>,
    mons: &[R],
    exclude: &[String],
    allow_sensitive: bool,
) -> Snapshot {
    let mut s = Snapshot {
        mons: mons.to_vec(),
        tabs_known: tabs.is_some(),
        ..Snapshot::default()
    };
    let browser_excluded = windows
        .iter()
        .any(|w| is_browser(&w.exe) && is_excluded(&w.exe, exclude));
    let mut seen_browser: HashSet<String> = HashSet::new();
    let mut places: Vec<(Item, Step)> = Vec::new();
    for w in windows {
        if w.minimized || w.title.trim().is_empty() {
            continue;
        }
        if w.exe.to_lowercase().contains("linkbridge") {
            continue;
        }
        if is_excluded(&w.exe, exclude) {
            s.excluded += 1;
            continue;
        }
        if w.elevated {
            s.elevated += 1;
            continue;
        }
        if !allow_sensitive && looks_sensitive(&w.title, &w.exe, "") {
            s.sensitive += 1;
            continue;
        }
        let browser = is_browser(&w.exe);
        if browser && !seen_browser.insert(w.exe.to_lowercase()) {
            // 같은 브라우저의 여러 창은 첫 창 위치만 기억한다(제목이 탭마다 바뀌어 찾기 어렵다).
            continue;
        }
        let title = if browser {
            String::new()
        } else {
            clean(&w.title, TITLE_MAX)
        };
        if places.len() >= 20 {
            continue;
        }
        let text = clean(&w.title, TITLE_MAX);
        places.push((
            Item {
                kind: "window",
                text,
                exe: w.exe.to_lowercase(),
                restore: if browser {
                    "브라우저 창 위치만 맞춰요"
                } else {
                    "열려 있으면 위치만 맞춰요(프로그램은 직접 열어야 해요)"
                },
            },
            Step::Place {
                exe: w.exe.to_lowercase(),
                title,
                rect: w.rect,
            },
        ));
    }
    let any_browser_win = windows
        .iter()
        .any(|w| is_browser(&w.exe) && !w.minimized && !is_excluded(&w.exe, exclude));
    match tabs {
        Some(t) if !browser_excluded => {
            let mut seen: HashSet<String> = HashSet::new();
            for (title, hp) in t {
                let Some(url) = site_url(hp) else { continue };
                if !allow_sensitive
                    && looks_sensitive(title, "", url.trim_start_matches("https://"))
                {
                    s.sensitive += 1;
                    continue;
                }
                if !seen.insert(url.clone()) || s.steps.len() >= MAX_STEPS / 2 {
                    continue;
                }
                s.items.push(Item {
                    kind: "site",
                    text: format!(
                        "{} ({})",
                        clean(title, 60),
                        url.trim_start_matches("https://")
                    ),
                    exe: String::new(),
                    restore: "새 탭으로 다시 열어요(?뒤 주소·로그인 상태는 복원 안 돼요)",
                });
                s.steps.push(Step::Url { url });
            }
        }
        Some(_) => {}
        None => {
            if any_browser_win {
                s.no_url = 1;
            }
        }
    }
    for (item, step) in places {
        if s.steps.len() >= MAX_STEPS {
            break;
        }
        s.items.push(item);
        s.steps.push(step);
    }
    s
}

// ───────────────────────── 순수 규칙: 복원 ─────────────────────────

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Progress {
    /// 한 단계를 했다(폰에 보일 문구).
    Did(String),
    /// 창이 아직 안 보여 잠시 뒤 다시 본다.
    Wait,
    /// 멈추고 묻는다.
    Ask(String),
    Done(String),
    Stopped(String),
}

/// 복원 진행기. 한 번에 한 단계씩 [`Runner::step`]을 부른다(쉬는 시간·스레드는 서비스가 맡는다).
#[derive(Clone, Copy, PartialEq, Eq)]
enum AskKind {
    /// 모니터 구성이 다르다(계속하면 단계는 그대로 진행).
    Mons,
    /// 확인받기 단계(계속하면 그 단계를 지나감, 건너뜀으로 세지 않음).
    Confirm,
    /// 어긋난 단계(계속하면 그 단계를 건너뜀).
    Skip,
}

pub struct Runner {
    steps: Vec<Step>,
    mons: Vec<R>,
    idx: usize,
    retry: u8,
    mons_checked: bool,
    asking: Option<String>,
    ask_kind: AskKind,
    finished: bool,
    open_tabs: Option<HashSet<String>>,
    opened: u32,
    already: u32,
    placed: u32,
    skipped: u32,
}

impl Runner {
    pub fn new(c: &Capsule) -> Runner {
        Runner {
            steps: c.steps.clone(),
            mons: c.mons.clone(),
            idx: 0,
            retry: 0,
            mons_checked: false,
            asking: None,
            ask_kind: AskKind::Skip,
            finished: false,
            open_tabs: None,
            opened: 0,
            already: 0,
            placed: 0,
            skipped: 0,
        }
    }

    pub fn index(&self) -> usize {
        self.idx
    }
    pub fn total(&self) -> usize {
        self.steps.len()
    }
    pub fn asking(&self) -> Option<&str> {
        self.asking.as_deref()
    }

    fn summary(&self) -> String {
        format!(
            "사이트 {}개 열고(이미 열려 있던 {}개), 창 {}개 맞추고, {}개는 건너뛰었어요.",
            self.opened, self.already, self.placed, self.skipped
        )
    }

    /// 사용자가 "계속"(`go`)이나 "그만"을 골랐다. 계속이면 묻던 단계를 건너뛰고 이어간다.
    pub fn answer(&mut self, go: bool) {
        if self.asking.take().is_none() || self.finished {
            return;
        }
        if go {
            match self.ask_kind {
                AskKind::Mons => self.mons_checked = true,
                AskKind::Confirm => {
                    self.idx += 1;
                }
                AskKind::Skip => {
                    self.idx += 1;
                    self.skipped += 1;
                    self.retry = 0;
                }
            }
        } else {
            self.finished = true;
        }
        self.ask_kind = AskKind::Skip;
    }

    /// 사용자가 정지했다.
    pub fn stop(&mut self) {
        self.finished = true;
        self.asking = None;
    }

    pub fn step(&mut self, os: &dyn CapsuleOs) -> Progress {
        if self.finished {
            return Progress::Stopped(format!("멈췄어요. {}", self.summary()));
        }
        if let Some(a) = &self.asking {
            return Progress::Ask(a.clone());
        }
        if self.idx >= self.steps.len() {
            self.finished = true;
            return Progress::Done(format!("끝났어요. {}", self.summary()));
        }
        // 창 위치 단계 전에 한 번: 화면(모니터 구성)이 저장할 때와 같은가.
        if !self.mons_checked && matches!(self.steps[self.idx], Step::Place { .. }) {
            let now = os.monitors();
            let same = now.len() == self.mons.len() && self.mons.iter().all(|m| now.contains(m));
            if !same && !self.mons.is_empty() {
                let msg = format!(
                    "모니터 구성이 저장할 때({}개)와 달라요(지금 {}개). 창 위치가 어긋날 수 있어요. 계속할까요?",
                    self.mons.len(),
                    now.len()
                );
                self.asking = Some(msg.clone());
                self.ask_kind = AskKind::Mons;
                return Progress::Ask(msg);
            }
            self.mons_checked = true;
        }
        match self.steps[self.idx].clone() {
            Step::Confirm { text } => {
                let msg = if text.is_empty() {
                    "계속할까요?".to_string()
                } else {
                    text
                };
                let a = format!("확인: {msg}");
                self.asking = Some(a.clone());
                self.ask_kind = AskKind::Confirm;
                Progress::Ask(a)
            }
            Step::Url { url } => {
                let open = self.open_tabs.get_or_insert_with(|| {
                    os.tabs()
                        .unwrap_or_default()
                        .into_iter()
                        .filter_map(|(_, hp)| site_url(&hp))
                        .collect()
                });
                if open.contains(&url) {
                    self.idx += 1;
                    self.already += 1;
                    return Progress::Did(format!(
                        "이미 열려 있어서 건너뜀: {}",
                        url.trim_start_matches("https://")
                    ));
                }
                match os.open_url(&url) {
                    Ok(()) => {
                        self.idx += 1;
                        self.opened += 1;
                        Progress::Did(format!("열었어요: {}", url.trim_start_matches("https://")))
                    }
                    Err(e) => {
                        let a = format!("사이트를 열지 못했어요({e}). 건너뛰고 계속할까요?");
                        self.asking = Some(a.clone());
                        Progress::Ask(a)
                    }
                }
            }
            Step::Place { exe, title, rect } => {
                let wins = os.windows();
                let found = wins.iter().find(|w| {
                    w.exe.eq_ignore_ascii_case(&exe)
                        && !w.elevated
                        && (title.is_empty() || w.title.contains(&title))
                });
                let Some(w) = found else {
                    if self.retry < PLACE_RETRIES {
                        self.retry += 1;
                        return Progress::Wait;
                    }
                    let a = format!(
                        "{exe} 창을 찾지 못했어요. 프로그램을 직접 열어 주세요. 이 창은 건너뛰고 계속할까요?"
                    );
                    self.asking = Some(a.clone());
                    return Progress::Ask(a);
                };
                let inside = os.monitors().iter().any(|m| m.contains(rect.center()));
                if !inside {
                    let a = format!(
                        "{exe} 창의 저장된 위치가 지금 화면 밖이에요. 이 창은 건너뛰고 계속할까요?"
                    );
                    self.asking = Some(a.clone());
                    return Progress::Ask(a);
                }
                if os.place(w.id, rect) {
                    self.idx += 1;
                    self.retry = 0;
                    self.placed += 1;
                    Progress::Did(format!("창 위치를 맞췄어요: {exe}"))
                } else {
                    let a = format!("{exe} 창을 옮기지 못했어요. 건너뛰고 계속할까요?");
                    self.asking = Some(a.clone());
                    Progress::Ask(a)
                }
            }
        }
    }
}

// ───────────────────────── 서비스 ─────────────────────────

struct Draft {
    snap: Snapshot,
    at: Instant,
}

struct Run {
    runner: Runner,
    device: String,
    name: String,
    ask_since: Option<Instant>,
    ask_sent: bool,
    gen: u64,
    /// 사이트를 열기 전 노트북에서 받을 확인(열 주소 목록). `Some`이면 확인이 올 때까지 아무것도 열지 않는다.
    confirm: Option<Vec<String>>,
    confirm_since: Instant,
    confirm_sent: bool,
}

pub struct CapsuleService {
    os: Arc<dyn CapsuleOs>,
    sink: Arc<dyn Sink>,
    store: Mutex<Option<Arc<dyn CapsuleStore>>>,
    settings: Mutex<CapsuleSettings>,
    list: Mutex<Vec<Capsule>>,
    drafts: Mutex<HashMap<String, Draft>>,
    run: Mutex<Option<Run>>,
    cmds: Mutex<Vec<Instant>>,
    seq: AtomicU64,
    gen: AtomicU64,
    /// 시험: 복원을 같은 스레드에서 돌리고 쉬지 않는다.
    inline: AtomicBool,
    step_delay: Duration,
}

fn req_of(v: &Value) -> String {
    v.get("req")
        .and_then(Value::as_str)
        .map(|s| s.chars().take(64).collect())
        .unwrap_or_default()
}

fn now_ms() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_millis() as u64)
}

fn view_item(i: &Item) -> Value {
    json!({"kind": i.kind, "text": i.text, "exe": i.exe, "restore": i.restore})
}

fn coverage(s: &Snapshot) -> Vec<String> {
    let mut v = Vec::new();
    let sites = s
        .steps
        .iter()
        .filter(|x| matches!(x, Step::Url { .. }))
        .count();
    let wins = s
        .steps
        .iter()
        .filter(|x| matches!(x, Step::Place { .. }))
        .count();
    v.push(format!("다시 열 수 있는 사이트 {sites}개"));
    v.push(format!(
        "위치를 맞출 수 있는 창 {wins}개(프로그램이 열려 있어야 해요. 프로그램을 새로 실행하지는 않아요)"
    ));
    if !s.tabs_known {
        v.push(
            "브라우저 확장이 연결돼 있지 않아 사이트 주소는 알 수 없어요(주소는 저장·복원 안 돼요)"
                .into(),
        );
    }
    if s.excluded > 0 {
        v.push(format!("제외 앱 창 {}개는 뺐어요", s.excluded));
    }
    if s.sensitive > 0 {
        v.push(format!(
            "시크릿·비공개 창, 은행·메신저로 보이는 창·주소 {}개는 뺐어요",
            s.sensitive
        ));
    }
    if s.elevated > 0 {
        v.push(format!(
            "관리자 권한 창 {}개(접근할 수 없는 보호 창 포함)는 건드릴 수 없어 뺐어요",
            s.elevated
        ));
    }
    v.push("파일 위치·창 안의 작업 내용·로그인 상태는 저장하지 않아요".into());
    v
}

impl CapsuleService {
    pub fn new(
        os: Arc<dyn CapsuleOs>,
        sink: Arc<dyn Sink>,
        settings: CapsuleSettings,
    ) -> Arc<Self> {
        Self::build(os, sink, settings, false, Duration::from_millis(450))
    }

    fn build(
        os: Arc<dyn CapsuleOs>,
        sink: Arc<dyn Sink>,
        settings: CapsuleSettings,
        inline: bool,
        step_delay: Duration,
    ) -> Arc<Self> {
        Arc::new(CapsuleService {
            os,
            sink,
            store: Mutex::new(None),
            settings: Mutex::new(settings),
            list: Mutex::new(Vec::new()),
            drafts: Mutex::new(HashMap::new()),
            run: Mutex::new(None),
            cmds: Mutex::new(Vec::new()),
            seq: AtomicU64::new(0),
            gen: AtomicU64::new(0),
            inline: AtomicBool::new(inline),
            step_delay,
        })
    }

    /// 저장소를 붙이고 저장된 묶음을 읽는다.
    pub fn attach_store(&self, s: Arc<dyn CapsuleStore>) {
        if let Some(t) = s.load() {
            if let Ok(mut v) = serde_json::from_str::<Vec<Capsule>>(&t) {
                v.truncate(MAX_CAPSULES);
                for c in &mut v {
                    c.steps.truncate(MAX_STEPS);
                }
                *lock(&self.list) = v;
            }
        }
        *lock(&self.store) = Some(s);
    }

    fn persist(&self) -> bool {
        let Some(s) = lock(&self.store).clone() else {
            return true; // 저장소가 없으면(시험) 메모리에만 둔다
        };
        let text = serde_json::to_string(&*lock(&self.list)).unwrap_or_default();
        s.save(&text)
    }

    pub fn settings(&self) -> CapsuleSettings {
        lock(&self.settings).clone()
    }

    /// 화면용: 스위치·제외 앱·저장된 개수·복원 중인 이름.
    pub fn view(&self) -> Value {
        let s = self.settings();
        json!({
            "supported": self.os.supported(),
            "enabled": s.enabled,
            "exclude": s.exclude,
            "count": lock(&self.list).len(),
            "running": lock(&self.run).as_ref().map(|r| r.name.clone()),
            "confirm": lock(&self.run).as_ref().and_then(|r| {
                r.confirm.as_ref().map(|u| json!({"name": r.name, "urls": u}))
            }),
        })
    }

    pub fn set_enabled(&self, on: bool) {
        lock(&self.settings).enabled = on;
        if !on {
            self.stop_run("꺼서 멈췄어요.");
            lock(&self.drafts).clear();
        }
    }

    pub fn set_exclude(&self, list: Vec<String>) {
        lock(&self.settings).exclude = list;
        lock(&self.drafts).clear(); // 이미 찍어 둔 목록에 새로 제외한 앱이 남지 않게
    }

    fn send(&self, device: &str, body: Value) {
        self.sink.send_ctl(
            device,
            MsgType::CapsuleState,
            Message::Other(MsgType::CapsuleState, body),
        );
    }

    fn reply(&self, device: &str, req: &str, cmd: &str, mut body: Value) {
        body["req"] = json!(req);
        body["cmd"] = json!(cmd);
        body["ok"] = json!(true);
        self.send(device, body);
    }

    fn fail(&self, device: &str, req: &str, cmd: &str, error: &str) {
        self.send(
            device,
            json!({"req": req, "cmd": cmd, "ok": false, "error": error}),
        );
    }

    fn rate_ok(&self) -> bool {
        let mut c = lock(&self.cmds);
        let now = Instant::now();
        c.retain(|t| now.duration_since(*t) < Duration::from_secs(60));
        if c.len() >= MAX_CMD_PER_MIN {
            return false;
        }
        c.push(now);
        true
    }

    fn new_id(&self, p: &str) -> String {
        format!(
            "{p}{:x}{}",
            now_ms() & 0xFFFF_FFFF,
            self.seq.fetch_add(1, Ordering::SeqCst)
        )
    }

    fn views(&self) -> Vec<Value> {
        lock(&self.list)
            .iter()
            .map(|c| {
                json!({
                    "id": c.id, "name": c.name, "kind": c.kind, "created_ms": c.created_ms,
                    "steps": c.steps.iter().map(Step::label).collect::<Vec<_>>(),
                })
            })
            .collect()
    }

    /// 폰이 보낸 명령 하나.
    pub fn handle(self: &Arc<Self>, device: &str, v: &Value) {
        let req = req_of(v);
        let cmd = v.get("cmd").and_then(Value::as_str).unwrap_or("");
        if !self.os.supported() {
            return self.fail(device, &req, cmd, "unsupported");
        }
        if !lock(&self.settings).enabled {
            return self.fail(device, &req, cmd, "disabled");
        }
        if !self.rate_ok() {
            return self.fail(device, &req, cmd, "rate");
        }
        match cmd {
            "list" => self.reply(
                device,
                &req,
                cmd,
                json!({"capsules": self.views(), "max": MAX_CAPSULES}),
            ),
            "baton" | "snapshot" => self.do_snapshot(device, &req, cmd),
            "save" => self.do_save(device, &req, v),
            "edit" => self.do_edit(device, &req, v),
            "delete" => {
                let id = v.get("id").and_then(Value::as_str).unwrap_or("");
                let removed = {
                    let mut l = lock(&self.list);
                    let n = l.len();
                    l.retain(|c| c.id != id);
                    l.len() != n
                };
                if !removed {
                    return self.fail(device, &req, cmd, "not_found");
                }
                self.persist();
                self.reply(device, &req, cmd, json!({"capsules": self.views()}));
            }
            "restore" => self.do_restore(device, &req, v),
            "answer" => {
                let go = v.get("go").and_then(Value::as_bool).unwrap_or(false);
                let ok = {
                    let mut g = lock(&self.run);
                    match g.as_mut() {
                        Some(r) if r.device == device && r.runner.asking().is_some() => {
                            r.runner.answer(go);
                            r.ask_since = None;
                            r.ask_sent = false;
                            true
                        }
                        _ => false,
                    }
                };
                if !ok {
                    return self.fail(device, &req, cmd, "nothing_to_answer");
                }
                self.reply(device, &req, cmd, json!({}));
                if self.inline.load(Ordering::SeqCst) {
                    while self.pump() {}
                }
            }
            "stop" => {
                self.stop_run("폰에서 멈췄어요.");
                self.reply(device, &req, cmd, json!({}));
            }
            _ => self.fail(device, &req, cmd, "invalid"),
        }
    }

    fn take_snapshot(&self) -> Snapshot {
        let (ex, allow) = {
            let g = lock(&self.settings);
            (g.exclude.clone(), g.allow_sensitive)
        };
        let tabs = self.os.tabs();
        build_snapshot(
            &self.os.windows(),
            tabs.as_deref(),
            &self.os.monitors(),
            &ex,
            allow,
        )
    }

    fn do_snapshot(&self, device: &str, req: &str, cmd: &str) {
        let snap = self.take_snapshot();
        let draft = self.new_id("d");
        let items: Vec<Value> = snap.items.iter().map(view_item).collect();
        let cov = coverage(&snap);
        {
            let mut d = lock(&self.drafts);
            d.retain(|_, x| x.at.elapsed() < DRAFT_TTL);
            if d.len() >= 5 {
                d.clear();
            }
            d.insert(
                draft.clone(),
                Draft {
                    snap,
                    at: Instant::now(),
                },
            );
        }
        self.reply(
            device,
            req,
            cmd,
            json!({"draft": draft, "items": items, "coverage": cov}),
        );
    }

    fn do_save(&self, device: &str, req: &str, v: &Value) {
        let name = clean(
            v.get("name").and_then(Value::as_str).unwrap_or(""),
            MAX_NAME,
        );
        let kind = match v.get("kind").and_then(Value::as_str) {
            Some("macro") => "macro",
            _ => "capsule",
        };
        if name.is_empty() {
            return self.fail(device, req, "save", "invalid");
        }
        let draft = v.get("draft").and_then(Value::as_str).unwrap_or("");
        let snap = {
            let mut d = lock(&self.drafts);
            d.remove(draft)
                .filter(|x| x.at.elapsed() < DRAFT_TTL)
                .map(|x| x.snap)
        };
        let Some(snap) = snap else {
            return self.fail(device, req, "save", "draft_gone");
        };
        // 폰이 지우기로 한 단계 번호(0부터).
        let skip: HashSet<usize> = v
            .get("drop")
            .and_then(Value::as_array)
            .map(|a| {
                a.iter()
                    .filter_map(Value::as_u64)
                    .map(|n| n as usize)
                    .collect()
            })
            .unwrap_or_default();
        let steps: Vec<Step> = snap
            .steps
            .iter()
            .enumerate()
            .filter(|(i, _)| !skip.contains(i))
            .map(|(_, s)| s.clone())
            .collect();
        if steps.is_empty() {
            return self.fail(device, req, "save", "empty");
        }
        let c = Capsule {
            id: self.new_id("c"),
            name,
            kind: kind.into(),
            created_ms: now_ms(),
            steps,
            mons: snap.mons,
        };
        {
            let mut l = lock(&self.list);
            if l.len() >= MAX_CAPSULES {
                drop_lock(l);
                return self.fail(device, req, "save", "too_many");
            }
            l.push(c);
        }
        if !self.persist() {
            lock(&self.list).pop();
            return self.fail(device, req, "save", "store_failed");
        }
        self.reply(device, req, "save", json!({"capsules": self.views()}));
    }

    fn do_edit(&self, device: &str, req: &str, v: &Value) {
        let id = v.get("id").and_then(Value::as_str).unwrap_or("");
        let mut l = lock(&self.list);
        let Some(c) = l.iter_mut().find(|c| c.id == id) else {
            drop_lock(l);
            return self.fail(device, req, "edit", "not_found");
        };
        let mut next = c.clone();
        if let Some(n) = v.get("name").and_then(Value::as_str) {
            let n = clean(n, MAX_NAME);
            if n.is_empty() {
                drop_lock(l);
                return self.fail(device, req, "edit", "invalid");
            }
            next.name = n;
        }
        if let Some(a) = v.get("remove").and_then(Value::as_array) {
            let rm: HashSet<usize> = a
                .iter()
                .filter_map(Value::as_u64)
                .map(|n| n as usize)
                .collect();
            next.steps = next
                .steps
                .iter()
                .enumerate()
                .filter(|(i, _)| !rm.contains(i))
                .map(|(_, s)| s.clone())
                .collect();
        }
        if let Some(u) = v.get("add_url").and_then(Value::as_str) {
            if lb_core::page_handoff::validate_url(u.trim()).is_err() {
                drop_lock(l);
                return self.fail(device, req, "edit", "bad_url");
            }
            // 질문 문자열·조각은 버린다(타임캡슐에 개인 토큰이 남지 않게).
            let u = u.trim();
            let cut = u.find(['?', '#']).map_or(u, |i| &u[..i]);
            next.steps.push(Step::Url {
                url: cut.to_string(),
            });
        }
        if let Some(t) = v.get("add_confirm").and_then(Value::as_str) {
            next.steps.push(Step::Confirm {
                text: clean(t, MAX_TEXT),
            });
        }
        if next.steps.is_empty() {
            drop_lock(l);
            return self.fail(device, req, "edit", "empty");
        }
        if next.steps.len() > MAX_STEPS {
            drop_lock(l);
            return self.fail(device, req, "edit", "too_many");
        }
        *c = next;
        drop_lock(l);
        self.persist();
        self.reply(device, req, "edit", json!({"capsules": self.views()}));
    }

    fn do_restore(self: &Arc<Self>, device: &str, req: &str, v: &Value) {
        let id = v.get("id").and_then(Value::as_str).unwrap_or("");
        let c = lock(&self.list).iter().find(|c| c.id == id).cloned();
        let Some(c) = c else {
            return self.fail(device, req, "restore", "not_found");
        };
        let gen = self.gen.fetch_add(1, Ordering::SeqCst) + 1;
        {
            let mut g = lock(&self.run);
            if g.is_some() {
                drop_lock(g);
                return self.fail(device, req, "restore", "busy");
            }
            *g = Some(Run {
                runner: Runner::new(&c),
                device: device.to_string(),
                name: c.name.clone(),
                ask_since: None,
                ask_sent: false,
                gen,
                confirm: {
                    let urls: Vec<String> = c
                        .steps
                        .iter()
                        .filter_map(|s| match s {
                            Step::Url { url } => Some(url.clone()),
                            _ => None,
                        })
                        .collect();
                    (!urls.is_empty()).then_some(urls)
                },
                confirm_since: Instant::now(),
                confirm_sent: false,
            });
        }
        self.reply(
            device,
            req,
            "restore",
            json!({"name": c.name, "total": c.steps.len()}),
        );
        if self.inline.load(Ordering::SeqCst) {
            while self.pump() {}
        } else {
            let me = self.clone();
            let _ = std::thread::Builder::new()
                .name("lb-capsule".into())
                .spawn(move || {
                    while me.pump_gen(gen) {
                        std::thread::sleep(me.step_delay);
                    }
                });
        }
    }

    fn stop_run(&self, why: &str) {
        let r = lock(&self.run).take();
        if let Some(mut r) = r {
            r.runner.stop();
            self.send(
                &r.device,
                json!({"ev": "run", "state": "stopped", "name": r.name, "msg": why,
                       "idx": r.runner.index(), "total": r.runner.total()}),
            );
        }
    }

    /// 노트북 화면의 확인 창 답: 열 주소 목록을 보고 `allow`면 복원을 이어가고, 아니면 멈춘다.
    pub fn confirm_open(&self, allow: bool) -> bool {
        let known = {
            let mut g = lock(&self.run);
            match g.as_mut() {
                Some(r) if r.confirm.is_some() => {
                    if allow {
                        r.confirm = None;
                    }
                    true
                }
                _ => false,
            }
        };
        if !known {
            return false;
        }
        if !allow {
            self.stop_run("노트북에서 사이트 열기를 허락하지 않아 멈췄어요.");
        } else if self.inline.load(Ordering::SeqCst) {
            while self.pump() {}
        }
        true
    }

    /// 노트북 화면의 [정지] 버튼.
    pub fn stop(&self) {
        self.stop_run("노트북에서 멈췄어요.");
    }

    fn pump_gen(&self, gen: u64) -> bool {
        if lock(&self.run).as_ref().is_none_or(|r| r.gen != gen) {
            return false;
        }
        self.pump()
    }

    /// 한 단계를 진행한다. 계속 돌려야 하면 `true`.
    pub fn pump(&self) -> bool {
        let mut g = lock(&self.run);
        let Some(run) = g.as_mut() else {
            return false;
        };
        if run.confirm.is_some() {
            // 저장된 주소를 여는 일은 노트북 앞에서 한 번 확인받은 뒤에만 한다(폰 쪽 요청만으로는 열지 않는다).
            let (idx, total) = (run.runner.index(), run.runner.total());
            if run.confirm_since.elapsed() > ASK_TTL {
                let e = json!({"ev": "run", "state": "stopped", "name": run.name,
                    "msg": "노트북에서 확인하지 않아 멈췄어요.", "idx": idx, "total": total});
                let d = run.device.clone();
                *g = None;
                drop_lock(g);
                self.send(&d, e);
                return false;
            }
            if !run.confirm_sent {
                run.confirm_sent = true;
                let n = run.confirm.as_ref().map_or(0, Vec::len);
                let e = json!({"ev": "run", "state": "running", "name": run.name,
                    "msg": format!("노트북에서 사이트 {n}개를 열어도 되는지 확인을 기다려요."), "idx": idx, "total": total});
                let d = run.device.clone();
                drop_lock(g);
                // 숨은 창은 보지 못하므로 먼저 창을 꺼내 확인 상자를 보이게 한다(안 그러면 2분 뒤 저절로 멈춘다).
                self.os.attention();
                self.send(&d, e);
            }
            return !self.inline.load(Ordering::SeqCst);
        }
        let p = run.runner.step(&*self.os);
        let (idx, total) = (run.runner.index(), run.runner.total());
        let ev = |state: &str, msg: &str, name: &str| json!({"ev": "run", "state": state, "name": name, "msg": msg, "idx": idx, "total": total});
        match p {
            Progress::Did(m) => {
                let e = ev("running", &m, &run.name);
                let d = run.device.clone();
                drop_lock(g);
                self.send(&d, e);
                true
            }
            Progress::Wait => true,
            Progress::Ask(q) => {
                let since = *run.ask_since.get_or_insert_with(Instant::now);
                if since.elapsed() > ASK_TTL {
                    run.runner.stop();
                    let e = ev("stopped", "대답이 없어 멈췄어요.", &run.name);
                    let d = run.device.clone();
                    *g = None;
                    drop_lock(g);
                    self.send(&d, e);
                    return false;
                }
                if !run.ask_sent {
                    run.ask_sent = true;
                    let e = ev("asking", &q, &run.name);
                    let d = run.device.clone();
                    drop_lock(g);
                    self.send(&d, e);
                }
                // 시험(같은 스레드)에서는 대답이 올 때까지 돌지 않는다.
                !self.inline.load(Ordering::SeqCst)
            }
            Progress::Done(m) => {
                let e = ev("done", &m, &run.name);
                let d = run.device.clone();
                *g = None;
                drop_lock(g);
                self.send(&d, e);
                false
            }
            Progress::Stopped(m) => {
                let e = ev("stopped", &m, &run.name);
                let d = run.device.clone();
                *g = None;
                drop_lock(g);
                self.send(&d, e);
                false
            }
        }
    }
}

fn drop_lock<T>(g: MutexGuard<'_, T>) {
    drop(g);
}

/// 직접 연결 처리기.
pub struct CapsuleHandler(pub Arc<CapsuleService>);

impl FrameHandler for CapsuleHandler {
    fn on_frame(&self, device_id: &str, t: MsgType, f: Flags, _rid: u64, m: &Message) -> bool {
        if t != MsgType::CapsuleCmd {
            return false;
        }
        if f.is_response() {
            return true;
        }
        if let Message::Other(_, v) = m {
            self.0.handle(device_id, v);
        }
        true
    }

    fn features(&self) -> Vec<String> {
        // 스위치가 꺼져 있어도 Windows면 알려, 폰이 "노트북 앱에서 켜세요"라고 안내할 수 있게 한다.
        if self.0.os.supported() {
            vec!["capsule".to_string()]
        } else {
            Vec::new()
        }
    }
}

#[cfg(test)]
#[path = "capsule_tests.rs"]
mod tests;
