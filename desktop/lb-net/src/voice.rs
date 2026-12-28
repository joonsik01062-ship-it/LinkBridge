//! 말로 조작의 노트북 쪽(`VOICE_RUN` 0x0E21 → `VOICE_STATE` 0x0E22, 직접 연결 전용, features `voice`).
//! 폰이 보낸 단계 목록을 엄격히 검사하고, 묻지 않고 차례로 실행한다. 규격은 `docs/말로조작-설계.md`.
//! 운영체제 일은 [`VoiceOs`]가 하고 여기는 순서·기다리기·이름 고르기·답만 정한다. 말한 글은 기록하지도 저장하지도 않는다.
use crate::link::FrameHandler;
use crate::page_handoff::validate_url;
use crate::page_pull::omnibox_url;
use crate::screen_source::Sink;
use crate::voice_words::{self as words, Pick, Site};
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
pub use lb_os::voice_os::{
    Acted, AppEntry as App, FrontGate as Gate, UiFocus as Focus, UiRole as Role,
};
use serde_json::{json, Value};
use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{mpsc, Arc, Mutex, MutexGuard};

pub const FEATURE: &str = "voice";
const MAX_BODY: usize = 4096;
const MAX_STEPS: usize = 8;
const MAX_TEXT: usize = 500;
const MAX_CHOICES: usize = 5;
/// 1초에 받는 요청 수.
const RATE: usize = 4;
/// 새 창·새 페이지를 기다리는 한도.
const OPEN_WAIT_MS: u64 = 4_000;
/// 단추 하나를 찾는 한도.
const FIND_MS: u64 = 1_500;
const POLL_MS: u64 = 100;
/// 고를 목록을 기억하는 시간.
const CHOICE_TTL_MS: u64 = 90_000;
/// 끄기·다시 시작까지 남겨 두는 시간.
pub const POWER_DELAY_S: u32 = 10;
/// 잠자기 전에 "취소"를 들을 틈.
const SLEEP_DELAY_MS: u64 = 1_500;

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

// ───────────────────────── 운영체제 ─────────────────────────

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Win {
    pub id: u64,
    pub title: String,
    /// 소문자 실행 파일 이름.
    pub exe: String,
    pub minimized: bool,
}

/// 화면에 보이는 누를 것 하나.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Item {
    pub key: u64,
    pub name: String,
    pub role: Role,
    /// 왼쪽·위·오른쪽·아래.
    pub rect: (i32, i32, i32, i32),
    pub visible: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Media {
    Toggle,
    Play,
    Pause,
    Next,
    Prev,
    Stop,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Arrange {
    Min,
    Max,
    Left,
    Right,
    OtherMonitor,
}

/// 노트북에서 실제로 하는 일. 부르는 스레드는 늘 하나다.
pub trait VoiceOs: Send + Sync {
    fn supported(&self) -> bool;
    fn now_ms(&self) -> u64;
    fn sleep(&self, ms: u64);
    fn gate(&self) -> Gate;
    /// 앞 창(우리 창·바탕화면이면 `None`).
    fn front(&self) -> Option<Win>;
    /// 위에 있는 것부터.
    fn windows(&self) -> Vec<Win>;
    fn is_browser(&self, exe: &str) -> bool;
    /// 브라우저 주소창 글.
    fn address(&self, win: u64) -> Option<String>;

    fn open_url(&self, url: &str) -> bool;
    fn apps(&self) -> Vec<App>;
    fn launch(&self, app: &App) -> bool;
    /// [`words::PLACES`]의 고정 글만 받는다.
    fn open_place(&self, target: &'static str) -> bool;

    fn focus_window(&self, win: u64) -> bool;
    /// 닫아 달라고 부탁한다.
    fn close_window(&self, win: u64) -> bool;
    fn arrange(&self, win: u64, how: Arrange) -> Acted;
    fn monitor_count(&self) -> usize;
    fn show_desktop(&self) -> bool;

    fn tabs(&self, win: u64) -> Vec<Item>;
    /// 창 안의 누를 것들.
    fn items(&self, win: u64) -> Vec<Item>;
    /// 웹 페이지 본문의 링크와 제목(문서 차례).
    fn page_links(&self, win: u64) -> Vec<Item>;
    /// 마지막 `tabs`·`items`·`page_links`가 준 것 하나를 누른다.
    fn press(&self, key: u64) -> Acted;
    /// 확장이 아는 탭들(번호, 제목). 확장이 없으면 빈 목록.
    fn ext_tabs(&self) -> Vec<(i64, String)>;
    fn ext_select(&self, id: i64) -> bool;

    fn focus(&self) -> Focus;
    /// 가상 키 묶음을 함께 눌렀다 뗀다. 마지막이 본 키.
    fn chord(&self, keys: &[u16]) -> bool;
    fn type_text(&self, text: &str) -> bool;
    /// 그 창 위에서 휠을 돌린다(양수 = 위).
    fn wheel(&self, win: Option<u64>, notches: i32) -> bool;

    fn media(&self, m: Media) -> Acted;
    /// (크기 0~100, 음소거).
    fn volume(&self) -> Option<(u8, bool)>;
    fn set_volume(&self, level: Option<u8>, mute: Option<bool>) -> bool;
    fn brightness(&self) -> Option<u8>;
    fn set_brightness(&self, level: u8) -> bool;
    fn lock_screen(&self) -> bool;
    fn sleep_now(&self) -> bool;
    /// 저장한 폴더 이름.
    fn screenshot(&self) -> Option<String>;
    fn power_off(&self, restart: bool, delay_s: u32) -> bool;
    fn power_abort(&self) -> bool;
    /// (남은 %, 전원선이 꽂혔나).
    fn battery(&self) -> Option<(u8, bool)>;
    fn clock(&self) -> Option<(u8, u8)>;
    /// (연결 이름, 인터넷이 되나). 연결이 없으면 `None`.
    fn network(&self) -> Option<(String, bool)>;
}

// ───────────────────────── 검사 ─────────────────────────

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Dir {
    Up,
    Down,
    Set,
    Off,
    On,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Op {
    Open(String),
    Url(String),
    Search(String),
    SearchOn(String, String),
    TabNew(u32),
    TabClose(u32),
    TabReopen(u32),
    TabNext(u32),
    TabPrev(u32),
    TabLast,
    TabN(u32),
    TabGo(String),
    Back,
    Forward,
    Reload,
    Fullscreen,
    Find(String),
    WinGo(String),
    WinClose(Option<String>),
    WinArrange(Arrange, Option<String>),
    WinNext,
    Desktop,
    Click(String),
    ClickN(u32),
    Type(String),
    /// (키, 되풀이).
    Key(u16, u32),
    /// (단축키, 글이 들어가는가).
    Edit(&'static [u16], bool),
    Scroll(i32),
    ScrollEnd(bool),
    Zoom(u16, u32),
    Media(Media),
    Seek(bool),
    Vol(Dir, u8),
    Bright(Dir, u8),
    Lock,
    Sleep,
    Screenshot,
    Power {
        restart: bool,
    },
    Battery,
    Time,
    Wifi,
    Window,
}

#[derive(Debug, PartialEq, Eq)]
pub enum Req {
    Run { id: String, steps: Vec<Op> },
    Cancel { id: String },
}

const CTRL: u16 = 0x11;
const SHIFT: u16 = 0x10;
const ALT: u16 = 0x12;
const TAB: u16 = 0x09;
const ENTER: u16 = 0x0D;
const V: u16 = b'V' as u16;

/// 본문을 검사한다. 하나라도 이상하면 `Err`(알아볼 수 있으면 id를 담아).
pub fn parse(v: &Value) -> Result<Req, String> {
    let id = v
        .get("id")
        .and_then(Value::as_str)
        .filter(|s| {
            (1..=32).contains(&s.len())
                && s.bytes()
                    .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit())
        })
        .unwrap_or("")
        .to_string();
    let bad = || id.clone();
    if id.is_empty() || serde_json::to_vec(v).map_or(true, |b| b.len() > MAX_BODY) {
        return Err(bad());
    }
    match (v.get("cancel"), v.get("steps")) {
        (None, _) => {}
        (Some(Value::Bool(true)), None) => return Ok(Req::Cancel { id }),
        _ => return Err(bad()),
    }
    let list = v
        .get("steps")
        .and_then(Value::as_array)
        .filter(|a| (1..=MAX_STEPS).contains(&a.len()))
        .ok_or_else(bad)?;
    let steps = list
        .iter()
        .map(parse_step)
        .collect::<Option<Vec<_>>>()
        .ok_or_else(bad)?;
    Ok(Req::Run { id, steps })
}

/// 제어 글자·보이지 않는 글자·방향 조작 글자(폰의 `VoiceMessages.badChar`와 같다).
fn bad_char(c: char) -> bool {
    c.is_control()
        || matches!(c, '\u{200B}'..='\u{200F}' | '\u{2028}'..='\u{202E}' | '\u{2066}'..='\u{2069}' | '\u{FEFF}')
}

/// 글(s)을 받는 op.
const TEXT_OPS: &str = " open url search search_on tab_go find win_go win_close win_min win_max win_left win_right win_next desktop win_other_mon click type key edit scroll zoom media vol bright info ";
/// 숫자(n)를 받는 op.
const NUM_OPS: &str = " tab_new tab_close tab_reopen tab_next tab_prev tab_last tab_n click_n key scroll zoom vol bright ";

/// 폰(`VoiceMessages.kt`)과 같은 규칙: 모르는 칸, 그 op가 쓰지 않는 글·숫자도 거절한다.
fn parse_step(v: &Value) -> Option<Op> {
    let o = v.as_object()?;
    if o.keys().any(|k| !matches!(k.as_str(), "op" | "s" | "n")) {
        return None;
    }
    let op = o.get("op")?.as_str()?;
    let s = match o.get("s") {
        None => None,
        Some(x) => {
            let s = x.as_str()?;
            if s.chars().count() > MAX_TEXT {
                return None;
            }
            Some(s)
        }
    };
    let n = match o.get("n") {
        None => None,
        Some(x) => Some(x.as_i64()?),
    };
    let takes = |list: &str| list.split(' ').any(|x| x == op);
    if (s.is_some() && !takes(TEXT_OPS)) || (n.is_some() && !takes(NUM_OPS)) {
        return None;
    }
    // 한 줄 글(제어 문자 없음, 빈칸만은 안 됨).
    let line = |s: &str| {
        let t = s.trim();
        (!t.is_empty() && !s.chars().any(bad_char)).then(|| t.to_string())
    };
    let text = || line(s?);
    let maybe = || match s {
        None => Some(None),
        Some(t) => line(t).map(Some),
    };
    let num = |lo: i64, hi: i64, def: Option<i64>| -> Option<u32> {
        let x = n.or(def)?;
        (lo..=hi)
            .contains(&x)
            .then(|| u32::try_from(x).ok())
            .flatten()
    };
    let times = || num(1, 20, Some(1));
    // 올리기·내리기에 숫자가 없으면 10씩.
    let amount = |set: bool| num(0, 100, (!set).then_some(10)).and_then(|x| u8::try_from(x).ok());
    Some(match op {
        "open" => Op::Open(text()?),
        "url" => {
            let t = text()?;
            validate_url(&t).ok()?;
            Op::Url(t)
        }
        "search" => Op::Search(text()?),
        "search_on" => {
            let (site, q) = s?.split_once('\n')?;
            Op::SearchOn(line(site)?, line(q)?)
        }
        "tab_new" => Op::TabNew(times()?),
        "tab_close" => Op::TabClose(times()?),
        "tab_reopen" => Op::TabReopen(times()?),
        "tab_next" => Op::TabNext(times()?),
        "tab_prev" => Op::TabPrev(times()?),
        "tab_last" => times().map(|_| Op::TabLast)?,
        "tab_n" => Op::TabN(num(1, 20, None)?),
        "tab_go" => Op::TabGo(text()?),
        "back" => Op::Back,
        "forward" => Op::Forward,
        "reload" => Op::Reload,
        "fullscreen" => Op::Fullscreen,
        "find" => Op::Find(text()?),
        "win_go" => Op::WinGo(text()?),
        "win_close" => Op::WinClose(maybe()?),
        "win_min" => Op::WinArrange(Arrange::Min, maybe()?),
        "win_max" => Op::WinArrange(Arrange::Max, maybe()?),
        "win_left" => Op::WinArrange(Arrange::Left, maybe()?),
        "win_right" => Op::WinArrange(Arrange::Right, maybe()?),
        "win_other_mon" => Op::WinArrange(Arrange::OtherMonitor, maybe()?),
        "win_next" => maybe().map(|_| Op::WinNext)?,
        "desktop" => maybe().map(|_| Op::Desktop)?,
        "click" => Op::Click(text()?),
        "click_n" => Op::ClickN(num(1, 20, None)?),
        "type" => {
            // 앞뒤 빈칸도 말한 글이니 그대로 둔다. 줄바꿈은 받지 않는다(엔터는 key로 따로 온다).
            text()?;
            let t = s?.to_string();
            Op::Type(t)
        }
        "key" => {
            let vk = match s? {
                "enter" => ENTER,
                "esc" => 0x1B,
                "tab" => TAB,
                "space" => 0x20,
                "backspace" => 0x08,
                "delete" => 0x2E,
                "up" => 0x26,
                "down" => 0x28,
                "left" => 0x25,
                "right" => 0x27,
                "home" => 0x24,
                "end" => 0x23,
                _ => return None,
            };
            Op::Key(vk, times()?)
        }
        "edit" => {
            let (keys, puts): (&'static [u16], bool) = match s? {
                "copy" => (&[CTRL, b'C' as u16], false),
                "paste" => (&[CTRL, V], true),
                "cut" => (&[CTRL, b'X' as u16], false),
                "undo" => (&[CTRL, b'Z' as u16], false),
                "redo" => (&[CTRL, b'Y' as u16], false),
                "all" => (&[CTRL, b'A' as u16], false),
                "save" => (&[CTRL, b'S' as u16], false),
                "print" => (&[CTRL, b'P' as u16], false),
                "bold" => (&[CTRL, b'B' as u16], false),
                _ => return None,
            };
            Op::Edit(keys, puts)
        }
        "scroll" => {
            let k = i32::try_from(num(1, 20, Some(5))?).ok()?;
            match s? {
                "up" => Op::Scroll(k),
                "down" => Op::Scroll(-k),
                "top" => Op::ScrollEnd(true),
                "bottom" => Op::ScrollEnd(false),
                _ => return None,
            }
        }
        "zoom" => {
            let vk = match s? {
                "in" => 0xBB,
                "out" => 0xBD,
                "reset" => b'0' as u16,
                _ => return None,
            };
            Op::Zoom(vk, times()?)
        }
        "media" => match s? {
            "playpause" => Op::Media(Media::Toggle),
            "play" => Op::Media(Media::Play),
            "pause" => Op::Media(Media::Pause),
            "next" => Op::Media(Media::Next),
            "prev" => Op::Media(Media::Prev),
            "stop" => Op::Media(Media::Stop),
            "seekf" => Op::Seek(true),
            "seekb" => Op::Seek(false),
            _ => return None,
        },
        "vol" => match s? {
            "up" => Op::Vol(Dir::Up, amount(false)?),
            "down" => Op::Vol(Dir::Down, amount(false)?),
            "set" => Op::Vol(Dir::Set, amount(true)?),
            "mute" => Op::Vol(Dir::Off, 0),
            "unmute" => Op::Vol(Dir::On, 0),
            _ => return None,
        },
        "bright" => match s? {
            "up" => Op::Bright(Dir::Up, amount(false)?),
            "down" => Op::Bright(Dir::Down, amount(false)?),
            "set" => Op::Bright(Dir::Set, amount(true)?),
            _ => return None,
        },
        "lock" => Op::Lock,
        "sleep" => Op::Sleep,
        "screenshot" => Op::Screenshot,
        "shutdown" => Op::Power { restart: false },
        "restart" => Op::Power { restart: true },
        "info" => match s? {
            "battery" => Op::Battery,
            "time" => Op::Time,
            "wifi" => Op::Wifi,
            "window" => Op::Window,
            _ => return None,
        },
        _ => return None,
    })
}

// ───────────────────────── 서비스 ─────────────────────────

struct Running {
    id: String,
    cancel: Arc<AtomicBool>,
}

#[derive(Default)]
struct State {
    running: Option<Running>,
    recent: VecDeque<u64>,
    /// 끄기를 예약해 두었나.
    power: bool,
}

struct Job {
    device: String,
    id: String,
    steps: Vec<Op>,
    cancel: Arc<AtomicBool>,
}

struct Inner {
    os: Arc<dyn VoiceOs>,
    sink: Arc<dyn Sink>,
    enabled: AtomicBool,
    st: Mutex<State>,
}

pub struct VoiceService {
    inner: Arc<Inner>,
    jobs: Mutex<mpsc::Sender<Job>>,
}

fn state_body(id: &str, i: usize, st: &str, msg: &str, choices: &[String]) -> Value {
    let mut v = json!({"id": id, "i": i, "st": st});
    if !msg.is_empty() {
        v["msg"] = msg.into();
    }
    if !choices.is_empty() {
        v["choices"] = choices.into();
    }
    v
}

impl Inner {
    fn send(&self, device: &str, body: Value) {
        self.sink.send_ctl(
            device,
            MsgType::VoiceState,
            Message::Other(MsgType::VoiceState, body),
        );
    }

    fn abort_power(&self) -> bool {
        let was = std::mem::take(&mut lock(&self.st).power);
        was && self.os.power_abort()
    }
}

impl VoiceService {
    pub fn new(os: Arc<dyn VoiceOs>, sink: Arc<dyn Sink>, enabled: bool) -> Arc<VoiceService> {
        let inner = Arc::new(Inner {
            os,
            sink,
            enabled: AtomicBool::new(enabled),
            st: Mutex::default(),
        });
        let (tx, rx) = mpsc::channel::<Job>();
        let me = inner.clone();
        // 실행은 이 스레드 하나가 차례로 한다. 서비스가 사라지면 통로가 닫혀 끝난다.
        let _ = std::thread::Builder::new()
            .name("lb-voice".into())
            .spawn(move || {
                let mut choices = None;
                if me.enabled.load(Ordering::SeqCst) && me.os.supported() {
                    let _ = me.os.apps(); // 첫 명령이 늦지 않게 미리 읽어 둔다
                }
                while let Ok(job) = rx.recv() {
                    run_job(&me, &job, &mut choices);
                }
            });
        Arc::new(VoiceService {
            inner,
            jobs: Mutex::new(tx),
        })
    }

    pub fn enabled(&self) -> bool {
        self.inner.enabled.load(Ordering::SeqCst)
    }

    pub fn supported(&self) -> bool {
        self.inner.os.supported()
    }

    /// 끄면 하던 것과 예약된 끄기도 멈춘다.
    pub fn set_enabled(&self, on: bool) {
        self.inner.enabled.store(on, Ordering::SeqCst);
        if !on {
            self.stop();
        }
    }

    /// 하던 것과 예약된 끄기를 멈춘다.
    pub fn stop(&self) -> bool {
        let running = lock(&self.inner.st)
            .running
            .as_ref()
            .map(|r| r.cancel.store(true, Ordering::SeqCst))
            .is_some();
        self.inner.abort_power() | running
    }

    pub fn busy(&self) -> bool {
        lock(&self.inner.st).running.is_some()
    }

    /// `VOICE_RUN` 하나. 연결 스레드에서 불리므로 넘기기만 한다.
    pub fn handle(&self, device: &str, body: &Value) {
        let me = &self.inner;
        let say = |id: &str, st: &str, msg: &str| me.send(device, state_body(id, 0, st, msg, &[]));
        let req = parse(body);
        if !self.enabled() || !self.supported() {
            let id = match &req {
                Ok(Req::Run { id, .. } | Req::Cancel { id }) | Err(id) => id,
            };
            return say(id, "off", "노트북 앱에서 '말로 조작 허용'을 켜 주세요.");
        }
        match req {
            Err(id) => say(&id, "bad", "알아들을 수 없는 명령이에요."),
            Ok(Req::Cancel { id }) => {
                let running = lock(&me.st).running.as_ref().map(|r| r.id.clone());
                let did = self.stop();
                // 하던 명령의 취소 답은 실행 스레드가 보낸다. 같은 번호면 두 번 보내지 않는다.
                if running.as_ref() != Some(&id) {
                    say(
                        &id,
                        "cancelled",
                        if did {
                            "멈췄어요."
                        } else {
                            "멈출 것이 없어요."
                        },
                    );
                }
            }
            Ok(Req::Run { id, steps }) => {
                let now = me.os.now_ms();
                let mut st = lock(&me.st);
                if st.running.as_ref().is_some_and(|r| r.id == id) {
                    return; // 같은 요청이 다시 온 것
                }
                while st
                    .recent
                    .front()
                    .is_some_and(|t| now.saturating_sub(*t) >= 1_000)
                {
                    st.recent.pop_front();
                }
                if st.running.is_some() || st.recent.len() >= RATE {
                    drop(st);
                    return say(&id, "busy", "앞의 명령을 하는 중이에요.");
                }
                st.recent.push_back(now);
                let cancel = Arc::new(AtomicBool::new(false));
                st.running = Some(Running {
                    id: id.clone(),
                    cancel: cancel.clone(),
                });
                drop(st);
                let job = Job {
                    device: device.to_string(),
                    id: id.clone(),
                    steps,
                    cancel,
                };
                if lock(&self.jobs).send(job).is_err() {
                    lock(&me.st).running = None;
                    say(&id, "busy", "잠시 뒤 다시 말해 주세요.");
                }
            }
        }
    }
}

/// 직접 연결 처리기.
pub struct VoiceHandler(pub Arc<VoiceService>);

impl FrameHandler for VoiceHandler {
    fn on_frame(&self, device_id: &str, t: MsgType, f: Flags, _rid: u64, m: &Message) -> bool {
        match (t, m) {
            (MsgType::VoiceRun, Message::Other(_, v)) if !f.is_response() => {
                self.0.handle(device_id, v);
                true
            }
            (MsgType::VoiceRun | MsgType::VoiceState, _) => true,
            _ => false,
        }
    }

    fn features(&self) -> Vec<String> {
        // 스위치가 꺼져 있어도 알려, 폰이 "노트북 앱에서 켜세요"라고 말할 수 있게 한다.
        if self.0.supported() {
            vec![FEATURE.to_string()]
        } else {
            Vec::new()
        }
    }
}

// ───────────────────────── 실행 ─────────────────────────

/// 한 단계가 멈춘 까닭.
#[derive(Debug, PartialEq, Eq)]
enum Stop {
    Fail(String, Vec<String>),
    Locked,
    Cancelled,
}

fn fail<T>(msg: &str) -> Result<T, Stop> {
    Err(Stop::Fail(msg.to_string(), Vec::new()))
}

type Done = Result<String, Stop>;

fn ok(msg: &str) -> Done {
    Ok(msg.to_string())
}

/// 고를 것 하나.
#[derive(Debug, Clone, PartialEq, Eq)]
enum Target {
    Item(u64),
    Window(u64),
    Tab(u64, u64),
    ExtTab(i64),
    App(App),
}

struct Choices {
    at: u64,
    /// 단추 목록은 이 창이 앞에 있을 때만 쓴다.
    front: Option<u64>,
    list: Vec<Target>,
}

/// 한 요청을 실행하는 동안의 기억.
struct Ctx<'a> {
    os: &'a dyn VoiceOs,
    cancel: &'a AtomicBool,
    choices: &'a mut Option<Choices>,
    /// 앞 단계가 연 사이트.
    site: Option<&'static Site>,
    /// 방금 연 페이지가 아직 다 안 떴을 수 있는 때까지.
    loading_until: u64,
    /// 연 창이 앞에 오는 것을 확인하지 못했다: 엉뚱한 창에 누르거나 적지 않는다.
    lost: bool,
    last: bool,
    power: bool,
    sleep_after: bool,
}

fn run_job(me: &Inner, job: &Job, choices: &mut Option<Choices>) {
    let os = &*me.os;
    if !matches!(job.steps[0], Op::ClickN(_)) {
        *choices = None;
    }
    let mut cx = Ctx {
        os,
        cancel: &job.cancel,
        choices,
        site: None,
        loading_until: 0,
        lost: false,
        last: false,
        power: false,
        sleep_after: false,
    };
    let mut end = ("done", String::new(), Vec::new());
    let mut at = job.steps.len() - 1;
    for (i, op) in job.steps.iter().enumerate() {
        cx.last = i == at;
        let r = match (op, job.steps.get(i + 1)) {
            _ if !me.enabled.load(Ordering::SeqCst) => Err(Stop::Cancelled),
            // "유튜브 열고 고양이 검색"은 첫 화면을 거치지 않고 결과 화면을 바로 연다.
            (Op::Open(s), Some(Op::Search(_))) if words::site_named(s).is_some() => {
                cx.site = words::site_named(s);
                cx.check().map(|()| String::new())
            }
            _ => cx.check().and_then(|()| cx.step(op)),
        };
        if cx.power {
            lock(&me.st).power = true;
        }
        match r {
            Ok(msg) => {
                me.send(&job.device, state_body(&job.id, i, "ok", &msg, &[]));
                end.1 = msg; // 마지막 단계의 말을 끝났다는 답에도 싣는다
            }
            Err(stop) => {
                at = i;
                end = match stop {
                    Stop::Fail(m, c) => ("fail", m, c),
                    Stop::Locked => (
                        "locked",
                        "노트북이 잠겨 있거나 관리자 확인 창이 떠 있어요. 노트북에서 직접 풀어 주세요.".into(),
                        Vec::new(),
                    ),
                    Stop::Cancelled => ("cancelled", "멈췄어요.".into(), Vec::new()),
                };
                break;
            }
        }
    }
    // 끄기를 예약하는 사이에 취소가 왔으면 여기서 되돌린다.
    if job.cancel.load(Ordering::SeqCst) && me.abort_power() {
        end = ("cancelled", "멈췄어요.".into(), Vec::new());
    }
    let sleep = cx.sleep_after && end.0 == "done";
    if !sleep {
        lock(&me.st).running = None;
    }
    me.send(&job.device, state_body(&job.id, at, end.0, &end.1, &end.2));
    if sleep {
        // 답이 먼저 나간 뒤에 잔다.
        if cx.pause(SLEEP_DELAY_MS).is_ok() {
            os.sleep_now();
        }
        lock(&me.st).running = None;
    }
}

const NOT_READY: &str = "연 창이 앞에 나온 것을 확인하지 못해서 멈췄어요. 다시 말해 주세요.";
const NO_FRONT: &str = "앞에 열린 창이 없어요.";
const OWN: &str = "LinkBridge 창에는 말로 누르거나 적지 않아요. 다른 창을 앞으로 가져와 주세요.";
const SHELL: &str = "명령 창(터미널)에는 말로 적거나 실행하지 않아요.";

/// 글이 곧 명령이 되는 창.
fn is_shell(exe: &str) -> bool {
    matches!(
        exe,
        "cmd.exe"
            | "powershell.exe"
            | "powershell_ise.exe"
            | "pwsh.exe"
            | "windowsterminal.exe"
            | "wt.exe"
            | "openconsole.exe"
            | "conhost.exe"
            | "wsl.exe"
            | "bash.exe"
            | "mintty.exe"
            | "putty.exe"
            | "alacritty.exe"
            | "wezterm-gui.exe"
    )
}

/// 탭이 있는, 브라우저가 아닌 프로그램.
fn has_tabs(exe: &str) -> bool {
    matches!(exe, "explorer.exe" | "notepad.exe" | "code.exe") || is_shell(exe)
}

impl Ctx<'_> {
    fn cancelled(&self) -> bool {
        self.cancel.load(Ordering::SeqCst)
    }

    /// 취소를 들으며 쉰다.
    fn pause(&self, ms: u64) -> Result<(), Stop> {
        let end = self.os.now_ms() + ms;
        loop {
            if self.cancelled() {
                return Err(Stop::Cancelled);
            }
            let left = end.saturating_sub(self.os.now_ms());
            if left == 0 {
                return Ok(());
            }
            self.os.sleep(left.min(POLL_MS));
        }
    }

    /// `f`가 값을 줄 때까지 `ms`까지 기다린다.
    fn until<T>(&self, ms: u64, mut f: impl FnMut() -> Option<T>) -> Result<Option<T>, Stop> {
        let end = self.os.now_ms() + ms;
        loop {
            if self.cancelled() {
                return Err(Stop::Cancelled);
            }
            if let Some(x) = f() {
                return Ok(Some(x));
            }
            if self.os.now_ms() >= end {
                return Ok(None);
            }
            self.os.sleep(POLL_MS);
        }
    }

    /// 단계마다 먼저 본다: 취소·잠금·관리자 창.
    fn check(&self) -> Result<(), Stop> {
        if self.cancelled() {
            return Err(Stop::Cancelled);
        }
        match self.os.gate() {
            // 우리 창은 허용 스위치·승인 단추를 말로 누르지 못하게 `hands`가 따로 막는다.
            Gate::Free | Gate::Own => Ok(()),
            Gate::Locked => Err(Stop::Locked),
            Gate::Admin => {
                fail("관리자 권한 창이 앞에 있어서 할 수 없어요. 노트북에서 직접 해 주세요.")
            }
            Gate::Security => {
                fail("보안 프로그램 창이 앞에 있어서 할 수 없어요. 노트북에서 직접 해 주세요.")
            }
        }
    }

    /// 앞 창에 누르거나 적어도 되는가.
    fn hands(&self) -> Result<Win, Stop> {
        self.check()?;
        if self.lost {
            return fail(NOT_READY);
        }
        if self.os.gate() == Gate::Own {
            return fail(OWN);
        }
        self.os.front().map_or_else(|| fail(NO_FRONT), Ok)
    }

    /// 앞 창에 키를 보낸다.
    fn press_keys(&self, keys: &[u16], times: u32) -> Result<(), Stop> {
        for i in 0..times {
            if i > 0 {
                self.pause(30)?;
            }
            if !self.os.chord(keys) {
                return fail("키를 누르지 못했어요.");
            }
        }
        Ok(())
    }

    /// 탭이 있는 창을 앞에 둔다. 앞 창이 브라우저가 아니면 가장 최근 브라우저를 꺼낸다.
    fn tab_window(&self) -> Result<Win, Stop> {
        if self.lost {
            return fail(NOT_READY);
        }
        let front = self.os.front();
        if let Some(w) = front.filter(|w| self.os.is_browser(&w.exe) || has_tabs(&w.exe)) {
            return Ok(w);
        }
        self.browser_window()
    }

    fn browser_window(&self) -> Result<Win, Stop> {
        if self.lost {
            return fail(NOT_READY);
        }
        let mut all = self.os.windows();
        all.retain(|w| self.os.is_browser(&w.exe));
        let i = all.iter().position(|w| !w.minimized).unwrap_or(0);
        if all.is_empty() {
            return fail("열린 브라우저가 없어요.");
        }
        let w = all.swap_remove(i);
        self.bring(w.id)?;
        Ok(w)
    }

    /// 창을 앞으로 가져오고 정말 앞에 왔는지 본다.
    fn bring(&self, id: u64) -> Result<(), Stop> {
        let front = || self.os.front().is_some_and(|w| w.id == id).then_some(());
        if front().is_some() {
            return Ok(());
        }
        self.os.focus_window(id);
        if self.until(500, front)?.is_none() {
            return fail("윈도우가 그 창을 앞으로 가져오지 못하게 했어요.");
        }
        self.check()
    }

    /// 창 제목이 바뀌었거나 창이 사라졌는가(탭 바꾸기·뒤로 가기가 됐는지 보는 값싼 방법).
    fn changed(&self, before: &Win, ms: u64) -> Result<bool, Stop> {
        Ok(self
            .until(ms, || {
                // 대화 상자는 창 목록에 없을 수 있어 앞 창도 본다.
                let mut all = self.os.windows();
                all.extend(self.os.front());
                let now = all.into_iter().find(|w| w.id == before.id);
                now.is_none_or(|w| w.title != before.title).then_some(())
            })?
            .is_some())
    }

    /// 탭·페이지 단축키 하나를 보내고 바뀌었으면 `did`, 아니면 `sent`.
    fn tab_keys(&self, keys: &[u16], times: u32, did: &str, sent: &str) -> Done {
        let w = self.tab_window()?;
        self.press_keys(keys, times)?;
        ok(if self.changed(&w, 600)? { did } else { sent })
    }

    fn step(&mut self, op: &Op) -> Done {
        match op {
            Op::Open(s) => self.open(s),
            Op::Url(u) => {
                self.site = words::site_of_url(u);
                let host = validate_url(u).ok().map(|v| v.host);
                self.go(u, host.as_deref(), "열었어요.", "열어 달라고 보냈어요.")
            }
            Op::Search(q) => {
                let site = self.site.or_else(|| self.front_site());
                self.search(site, q)
            }
            Op::SearchOn(s, q) => {
                match words::site_named(s).or_else(|| words::site_like(s)) {
                    Some(site) => self.search(Some(site), q),
                    // 모르는 곳이면 그 이름과 함께 구글에서 찾는다.
                    None => self.search(None, &format!("{s} {q}")),
                }
            }
            Op::TabNew(n) => self.tab_keys(
                &[CTRL, b'T' as u16],
                *n,
                "새 탭을 열었어요.",
                "새 탭을 열어 달라고 보냈어요.",
            ),
            Op::TabClose(n) => self.tab_keys(
                &[CTRL, b'W' as u16],
                *n,
                "탭을 닫았어요.",
                "탭을 닫아 달라고 보냈어요.",
            ),
            Op::TabReopen(n) => {
                self.browser_window()?;
                self.tab_keys(
                    &[CTRL, SHIFT, b'T' as u16],
                    *n,
                    "닫은 탭을 다시 열었어요.",
                    "닫은 탭을 다시 열어 달라고 보냈어요.",
                )
            }
            Op::TabNext(n) => self.tab_keys(
                &[CTRL, TAB],
                *n,
                "다음 탭으로 갔어요.",
                "다음 탭으로 보냈어요.",
            ),
            Op::TabPrev(n) => self.tab_keys(
                &[CTRL, SHIFT, TAB],
                *n,
                "이전 탭으로 갔어요.",
                "이전 탭으로 보냈어요.",
            ),
            Op::TabLast => self.tab_keys(
                &[CTRL, b'9' as u16],
                1,
                "마지막 탭으로 갔어요.",
                "마지막 탭으로 보냈어요.",
            ),
            Op::TabN(n) => self.tab_n(*n),
            Op::TabGo(s) => self.tab_go(s),
            Op::Back => self.tab_keys(&[ALT, 0x25], 1, "뒤로 갔어요.", "뒤로 가 달라고 보냈어요."),
            Op::Forward => self.tab_keys(
                &[ALT, 0x27],
                1,
                "앞으로 갔어요.",
                "앞으로 가 달라고 보냈어요.",
            ),
            Op::Reload => {
                self.tab_window()?;
                self.press_keys(&[0x74], 1)?;
                self.loading_until = self.os.now_ms() + OPEN_WAIT_MS;
                ok("새로 고쳐 달라고 보냈어요.")
            }
            Op::Fullscreen => self.fullscreen(),
            Op::Find(s) => {
                let w = self.hands()?;
                if is_shell(&w.exe) {
                    return fail(SHELL);
                }
                self.press_keys(&[CTRL, b'F' as u16], 1)?;
                self.pause(250)?;
                self.write(&w, s)?;
                ok("이 화면에서 찾아 달라고 보냈어요.")
            }
            Op::WinGo(s) => {
                let w = self.window_named(s)?;
                self.bring(w.id)?;
                self.lost = false;
                self.site = None;
                ok("창을 앞으로 가져왔어요.")
            }
            Op::WinClose(s) => {
                let w = self.window(s.as_deref())?;
                if !self.os.close_window(w.id) {
                    return fail("그 창을 닫지 못했어요.");
                }
                let gone = self.until(1_500, || {
                    (!self.os.windows().iter().any(|x| x.id == w.id)).then_some(())
                })?;
                ok(if gone.is_some() {
                    "창을 닫았어요."
                } else {
                    "닫아 달라고 보냈어요. 저장할지 묻고 있을 수 있어요."
                })
            }
            Op::WinArrange(how, s) => {
                if *how == Arrange::OtherMonitor && self.os.monitor_count() < 2 {
                    return fail("연결된 화면이 하나뿐이에요.");
                }
                let w = self.window(s.as_deref())?;
                let (did, sent) = match how {
                    Arrange::Min => ("창을 내렸어요.", "창을 내려 달라고 보냈어요."),
                    Arrange::Max => ("창을 크게 했어요.", "창을 크게 해 달라고 보냈어요."),
                    Arrange::Left => ("창을 왼쪽에 놓았어요.", "창을 왼쪽으로 보냈어요."),
                    Arrange::Right => ("창을 오른쪽에 놓았어요.", "창을 오른쪽으로 보냈어요."),
                    Arrange::OtherMonitor => ("다른 화면으로 옮겼어요.", "다른 화면으로 보냈어요."),
                };
                self.acted(
                    self.os.arrange(w.id, *how),
                    did,
                    sent,
                    "그 창을 옮기지 못했어요.",
                )
            }
            Op::WinNext => {
                let front = self.os.front().map(|w| w.id);
                let next = self
                    .os
                    .windows()
                    .into_iter()
                    .find(|w| !w.minimized && Some(w.id) != front);
                let Some(w) = next else {
                    return fail("바꿀 다른 창이 없어요.");
                };
                self.bring(w.id)?;
                self.lost = false;
                self.site = None;
                ok("다음 창으로 갔어요.")
            }
            Op::Desktop => {
                if self.os.show_desktop() {
                    ok("바탕화면을 보여 달라고 보냈어요.")
                } else {
                    fail("바탕화면을 보여 주지 못했어요.")
                }
            }
            Op::Click(s) => self.click(s),
            Op::ClickN(n) => self.click_n(*n as usize),
            Op::Type(s) => {
                let w = self.hands()?;
                self.write(&w, s)?;
                ok("글을 적어 달라고 보냈어요.")
            }
            Op::Key(vk, n) => {
                let w = self.hands()?;
                if *vk == ENTER && is_shell(&w.exe) {
                    return fail(SHELL);
                }
                self.press_keys(&[*vk], *n)?;
                ok("키를 보냈어요.")
            }
            Op::Edit(keys, puts) => {
                let w = self.hands()?;
                if *puts && is_shell(&w.exe) {
                    return fail(SHELL);
                }
                if *puts && self.os.focus() == Focus::Password {
                    return fail("비밀번호 칸에는 말로 붙여 넣지 않아요.");
                }
                self.press_keys(keys, 1)?;
                ok("단축키를 보냈어요.")
            }
            Op::Scroll(k) => {
                let w = self.hands()?;
                if self.os.wheel(Some(w.id), *k) {
                    ok("화면을 넘겨 달라고 보냈어요.")
                } else {
                    fail("화면을 넘기지 못했어요.")
                }
            }
            Op::ScrollEnd(top) => {
                self.hands()?;
                self.press_keys(&[CTRL, if *top { 0x24 } else { 0x23 }], 1)?;
                ok(if *top {
                    "맨 위로 보냈어요."
                } else {
                    "맨 아래로 보냈어요."
                })
            }
            Op::Zoom(vk, n) => {
                self.hands()?;
                self.press_keys(&[CTRL, *vk], *n)?;
                ok("크기를 바꿔 달라고 보냈어요.")
            }
            Op::Media(m) => {
                let did = match m {
                    Media::Play => "재생했어요.",
                    Media::Pause => "멈췄어요.",
                    _ => "했어요.",
                };
                self.acted(
                    self.os.media(*m),
                    did,
                    "재생 단추를 보냈어요.",
                    "재생 중인 것을 찾지 못했어요.",
                )
            }
            Op::Seek(fwd) => {
                self.hands()?;
                if self.os.focus() == Focus::Edit {
                    return fail(
                        "글자 칸에 커서가 있어서 영상을 넘기지 못했어요. 영상을 한 번 눌러 주세요.",
                    );
                }
                self.press_keys(&[if *fwd { 0x27 } else { 0x25 }], 1)?;
                ok("영상을 넘겨 달라고 보냈어요.")
            }
            Op::Vol(d, n) => self.volume(*d, *n),
            Op::Bright(d, n) => {
                let Some(now) = self.os.brightness() else {
                    return fail("이 화면은 밝기를 바꿀 수 없어요.");
                };
                let to = level(now, *d, *n);
                if !self.os.set_brightness(to) {
                    return fail("밝기를 바꾸지 못했어요.");
                }
                let same = |b: u8| b.abs_diff(to) <= 5;
                let seen = self.until(600, || self.os.brightness().filter(|b| same(*b)))?;
                Ok(if seen.is_some() {
                    format!("밝기를 {to}%로 했어요.")
                } else {
                    format!("밝기를 {to}%로 해 달라고 보냈어요.")
                })
            }
            Op::Lock => {
                if !self.os.lock_screen() {
                    return fail("화면을 잠그지 못했어요.");
                }
                let seen = self.until(2_000, || (self.os.gate() == Gate::Locked).then_some(()))?;
                ok(if seen.is_some() {
                    "화면을 잠갔어요."
                } else {
                    "화면을 잠가 달라고 보냈어요."
                })
            }
            Op::Sleep => {
                self.sleep_after = true;
                ok("곧 잠자기로 들어가요.")
            }
            Op::Screenshot => match self.os.screenshot() {
                Some(dir) => Ok(format!("화면을 찍어서 {dir} 폴더에 저장했어요.")),
                None => fail("화면을 찍지 못했어요."),
            },
            Op::Power { restart } => {
                if !self.os.power_off(*restart, POWER_DELAY_S) {
                    return fail(if *restart {
                        "다시 시작하지 못했어요."
                    } else {
                        "끄지 못했어요."
                    });
                }
                self.power = true;
                Ok(format!(
                    "{POWER_DELAY_S}초 뒤에 {}. '취소'라고 하면 멈춰요.",
                    if *restart {
                        "다시 시작해요"
                    } else {
                        "꺼요"
                    }
                ))
            }
            Op::Battery => match self.os.battery() {
                Some((p, ac)) => Ok(format!(
                    "배터리는 {p}%예요. {}",
                    if ac {
                        "전원이 꽂혀 있어요."
                    } else {
                        "전원이 안 꽂혀 있어요."
                    }
                )),
                None => fail("배터리를 읽지 못했어요."),
            },
            Op::Time => match self.os.clock() {
                Some((h, m)) => {
                    let half = if h < 12 { "오전" } else { "오후" };
                    let h = if h % 12 == 0 { 12 } else { h % 12 };
                    Ok(format!("지금 {half} {h}시 {m}분이에요."))
                }
                None => fail("시간을 읽지 못했어요."),
            },
            Op::Wifi => match self.os.network() {
                Some((name, net)) => Ok(format!(
                    "지금 {}에 연결돼 있어요. {}",
                    short(&name),
                    if net {
                        "인터넷이 돼요."
                    } else {
                        "인터넷은 안 돼요."
                    }
                )),
                None => ok("연결된 네트워크가 없어요."),
            },
            Op::Window => match self.os.front() {
                Some(w) => Ok(format!("앞 창은 {}이에요.", short(&w.title))),
                None => ok(NO_FRONT),
            },
        }
    }

    fn acted(&self, a: Acted, did: &str, sent: &str, no: &str) -> Done {
        match a {
            Acted::Done => ok(did),
            Acted::Sent => ok(sent),
            Acted::Failed => fail(no),
        }
    }

    // ── 열기 ──

    fn open(&mut self, s: &str) -> Done {
        self.site = None;
        if let Some(site) = words::site_named(s) {
            return self.open_site(site);
        }
        if let Some(p) = words::place_named(s) {
            return self.start(
                |os| os.open_place(p),
                |_| false,
                "열었어요.",
                "열어 달라고 보냈어요.",
            );
        }
        let apps = self.os.apps();
        let names: Vec<&str> = apps.iter().map(|a| a.name.as_str()).collect();
        match words::pick(s, &names) {
            Pick::One(i) => return self.open_app(&apps[i].clone()),
            Pick::Many(v) => {
                // 같은 프로그램이 두 번 올라온 것이면 고를 것이 없다.
                let first = words::norm(&apps[v[0]].name);
                if v.iter().all(|i| words::norm(&apps[*i].name) == first) {
                    return self.open_app(&apps[v[0]].clone());
                }
                let list = v
                    .iter()
                    .map(|i| (apps[*i].name.clone(), Target::App(apps[*i].clone())))
                    .collect();
                return self.ask(
                    None,
                    list,
                    "비슷한 프로그램이 여럿이에요. 몇 번째인지 말해 주세요.",
                );
            }
            Pick::None => {}
        }
        // 시작 메뉴에 없지만 떠 있는 창.
        if let Ok(w) = self.window_named(s) {
            self.bring(w.id)?;
            self.lost = false;
            return ok("창을 앞으로 가져왔어요.");
        }
        match words::site_like(s) {
            Some(site) => self.open_site(site),
            None => fail("그 이름의 사이트나 프로그램을 찾지 못했어요."),
        }
    }

    fn open_site(&mut self, site: &'static Site) -> Done {
        self.site = Some(site);
        let host = validate_url(site.home).ok().map(|v| v.host);
        let name = site.names[0];
        self.go(
            site.home,
            host.as_deref(),
            &format!("{name} 열었어요."),
            &format!("{name} 열어 달라고 보냈어요."),
        )
    }

    fn open_app(&mut self, app: &App) -> Done {
        let exe = if app.exe.is_empty() {
            words::exe_named(&app.name).unwrap_or("").to_string()
        } else {
            app.exe.clone()
        };
        let name = words::norm(&app.name);
        let mine = |w: &Win| {
            (!exe.is_empty() && w.exe == exe)
                || (w.exe == "applicationframehost.exe" && words::norm(&w.title).contains(&name))
        };
        if let Some(w) = self.os.windows().into_iter().find(|w| mine(w)) {
            self.bring(w.id)?;
            self.lost = false;
            return ok("이미 열려 있어서 앞으로 가져왔어요.");
        }
        self.start(
            |os| os.launch(app),
            mine,
            "프로그램을 열었어요.",
            "프로그램을 열어 달라고 보냈어요.",
        )
    }

    /// 무언가를 띄우고 새 창이 앞에 나올 때까지 기다린다.
    fn start(
        &mut self,
        go: impl Fn(&dyn VoiceOs) -> bool,
        mine: impl Fn(&Win) -> bool,
        did: &str,
        sent: &str,
    ) -> Done {
        let old: Vec<u64> = self.os.windows().iter().map(|w| w.id).collect();
        let front = self.os.front().map(|w| w.id);
        if !go(self.os) {
            return fail("열지 못했어요.");
        }
        let os = self.os;
        let mut asked = 0u64;
        let seen = self.until(OPEN_WAIT_MS, || {
            let now = os.front();
            if let Some(w) = &now {
                // 새 창이거나, 다른 창으로 바뀌었는데 그 프로그램의 창이거나, 있던 폴더 창을 다시 쓴 경우.
                if !old.contains(&w.id)
                    || (Some(w.id) != front && (mine(w) || w.exe == "explorer.exe"))
                {
                    return Some(());
                }
            }
            // 뒤에 떴으면 앞으로 꺼낸다(0.5초에 한 번만).
            let t = os.now_ms();
            if t >= asked + 500 {
                if let Some(w) = os.windows().into_iter().find(|w| !old.contains(&w.id)) {
                    asked = t;
                    os.focus_window(w.id);
                }
            }
            None
        })?;
        self.lost = seen.is_none();
        if self.lost {
            return ok(sent);
        }
        if !self.last {
            // 창이 뜬 뒤 글자 칸이 준비될 틈.
            self.pause(300)?;
            self.until(1_200, || (os.focus() != Focus::Unknown).then_some(()))?;
        }
        ok(did)
    }

    /// 주소를 기본 브라우저로 열고 그 페이지가 앞에 나올 때까지 기다린다.
    fn go(&mut self, url: &str, host: Option<&str>, did: &str, sent: &str) -> Done {
        let os = self.os;
        let old = os.windows();
        if !os.open_url(url) {
            return fail("브라우저를 열지 못했어요.");
        }
        let want = host.map(|h| h.trim_start_matches("www.").to_string());
        let mut asked = 0u64;
        let mut arrived = false;
        let begin = os.now_ms();
        let seen = self.until(OPEN_WAIT_MS, || {
            let fresh = |w: &Win| {
                !old.iter()
                    .any(|o| o.id == w.id && o.title == w.title && o.minimized == w.minimized)
            };
            if let Some(w) = os.front() {
                let browser = os.is_browser(&w.exe);
                let new_window = !old.iter().any(|o| o.id == w.id);
                if (arrived || fresh(&w)) && (browser || new_window) {
                    arrived = true;
                    // 주소까지 맞아야 "열었어요"라고 한다. 주소를 못 읽는 브라우저면 확인하지 못한 것으로 끝낸다.
                    let here = os.address(w.id).and_then(|a| omnibox_url(&a));
                    let here = here.and_then(|u| validate_url(&u).ok()).map(|v| v.host);
                    return match (&want, here) {
                        (Some(h), Some(x)) => {
                            (x == *h || x.ends_with(&format!(".{h}"))).then_some(true)
                        }
                        _ => (os.now_ms() >= begin + 2_000).then_some(false),
                    };
                }
            }
            let t = os.now_ms();
            if !arrived && t >= asked + 500 {
                let back = os
                    .windows()
                    .into_iter()
                    .find(|w| os.is_browser(&w.exe) && fresh(w));
                if let Some(w) = back {
                    asked = t;
                    os.focus_window(w.id);
                }
            }
            None
        })?;
        // 이미 보던 페이지와 제목이 같으면 바뀐 티가 안 난다: 그 사이트가 앞에 있으면 온 것으로 본다.
        let there = || {
            let w = os.front().filter(|w| os.is_browser(&w.exe))?;
            let x = validate_url(&omnibox_url(&os.address(w.id)?)?).ok()?.host;
            let h = want.as_ref()?;
            (x == *h || x.ends_with(&format!(".{h}"))).then_some(())
        };
        self.lost = !arrived && there().is_none();
        self.loading_until = os.now_ms() + OPEN_WAIT_MS;
        ok(if seen == Some(true) { did } else { sent })
    }

    // ── 검색 ──

    /// 맨 앞 브라우저가 보고 있는 사이트.
    fn front_site(&self) -> Option<&'static Site> {
        let w = self.os.front().filter(|w| self.os.is_browser(&w.exe))?;
        words::site_of_url(&self.os.address(w.id)?)
    }

    fn search(&mut self, site: Option<&'static Site>, q: &str) -> Done {
        let google = &words::SITES[0];
        let site = site.filter(|s| s.search.is_some()).unwrap_or(google);
        let Some(url) = words::search_url(site, q) else {
            return fail("검색 주소를 만들지 못했어요.");
        };
        self.site = Some(site);
        let host = validate_url(&url).ok().map(|v| v.host);
        let name = site.names[0];
        self.go(
            &url,
            host.as_deref(),
            &format!("{name}에서 검색했어요."),
            &format!("{name}에 검색을 보냈어요."),
        )
    }

    // ── 탭 ──

    fn tab_n(&self, n: u32) -> Done {
        let w = self.tab_window()?;
        if n <= 8 {
            self.press_keys(&[CTRL, b'0' as u16 + n as u16], 1)?;
            return ok(if self.changed(&w, 500)? {
                "그 탭으로 갔어요."
            } else {
                "그 탭으로 보냈어요."
            });
        }
        match self.os.tabs(w.id).get(n as usize - 1) {
            Some(t) => self.acted(
                self.os.press(t.key),
                "그 탭으로 갔어요.",
                "그 탭으로 보냈어요.",
                "그 탭으로 가지 못했어요.",
            ),
            None => fail("그 번째 탭이 없어요."),
        }
    }

    fn tab_go(&mut self, s: &str) -> Done {
        const MANY: &str = "비슷한 탭이 여럿이에요. 몇 번째인지 말해 주세요.";
        self.site = None;
        let mut wins = self.os.windows();
        wins.retain(|w| self.os.is_browser(&w.exe));
        wins.sort_by_key(|w| w.minimized);
        wins.truncate(4);
        // 브라우저 창마다 따로 본다: 앞쪽 창에서 하나로 좁혀지면 그것으로 간다.
        let mut many = Vec::new();
        for w in &wins {
            self.check()?;
            let tabs = self.tabs_ready(w.id)?;
            let names: Vec<&str> = tabs.iter().map(|t| t.name.as_str()).collect();
            match words::pick(s, &names) {
                Pick::One(i) => return self.tab_press(w.id, tabs[i].key),
                Pick::Many(v) => {
                    for i in v {
                        many.push((tabs[i].name.clone(), Target::Tab(w.id, i as u64)));
                    }
                }
                Pick::None => {}
            }
            if !many.is_empty() {
                return self.ask(None, many, MANY);
            }
        }
        let ext = self.os.ext_tabs();
        let names: Vec<&str> = ext.iter().map(|t| t.1.as_str()).collect();
        match words::pick(s, &names) {
            Pick::One(i) => self.ext_go(ext[i].0),
            Pick::Many(v) => {
                let list = v
                    .iter()
                    .map(|i| (ext[*i].1.clone(), Target::ExtTab(ext[*i].0)))
                    .collect();
                self.ask(None, list, MANY)
            }
            Pick::None if wins.is_empty() => fail("열린 브라우저가 없어요."),
            Pick::None => fail("그 이름의 탭을 찾지 못했어요."),
        }
    }

    /// 브라우저는 처음 물을 때 비워 답할 수 있어 잠깐 다시 묻는다.
    fn tabs_ready(&self, win: u64) -> Result<Vec<Item>, Stop> {
        let seen = self.until(800, || Some(self.os.tabs(win)).filter(|t| !t.is_empty()))?;
        Ok(seen.unwrap_or_default())
    }

    fn tab_press(&mut self, win: u64, key: u64) -> Done {
        let r = self.os.press(key);
        self.bring(win)?;
        self.lost = false;
        self.acted(
            r,
            "그 탭으로 갔어요.",
            "그 탭으로 보냈어요.",
            "그 탭으로 가지 못했어요.",
        )
    }

    fn ext_go(&mut self, id: i64) -> Done {
        if self.os.ext_select(id) {
            self.lost = false;
            ok("그 탭으로 갔어요.")
        } else {
            fail("그 탭으로 가지 못했어요.")
        }
    }

    fn fullscreen(&self) -> Done {
        let w = self.hands()?;
        // 유튜브 영상을 볼 때는 영상만 크게(f). 글자 칸에 커서가 있으면 글자가 되므로 창을 크게 한다.
        let video = self.os.is_browser(&w.exe)
            && self
                .os
                .address(w.id)
                .and_then(|a| omnibox_url(&a))
                .is_some_and(|u| {
                    words::site_of_url(&u).is_some_and(|s| s.names[0] == "유튜브")
                        && u.contains("/watch")
                });
        if video && self.os.focus() == Focus::Other {
            self.press_keys(&[b'F' as u16], 1)?;
        } else {
            self.press_keys(&[0x7A], 1)?;
        }
        ok("전체 화면으로 보냈어요.")
    }

    // ── 창 ──

    fn window(&mut self, s: Option<&str>) -> Result<Win, Stop> {
        match s {
            Some(s) => self.window_named(s),
            None if self.lost => fail(NOT_READY),
            None => self.os.front().map_or_else(|| fail(NO_FRONT), Ok),
        }
    }

    fn window_named(&mut self, s: &str) -> Result<Win, Stop> {
        let mut wins = self.os.windows();
        // 프로그램 이름이면 그 프로그램의 가장 최근 창.
        if let Some(i) = words::exe_named(s).and_then(|e| wins.iter().position(|w| w.exe == e)) {
            return Ok(wins.swap_remove(i));
        }
        let titles: Vec<&str> = wins.iter().map(|w| w.title.as_str()).collect();
        match words::pick(s, &titles) {
            Pick::One(i) => Ok(wins.swap_remove(i)),
            Pick::Many(v) => {
                let list = v
                    .iter()
                    .map(|i| (wins[*i].title.clone(), Target::Window(wins[*i].id)))
                    .collect();
                self.ask(
                    None,
                    list,
                    "비슷한 창이 여럿이에요. 몇 번째인지 말해 주세요.",
                )
            }
            Pick::None => fail("그 이름의 창을 찾지 못했어요."),
        }
    }

    // ── 누르기·적기 ──

    /// 여럿이라 고르게 한다(늘 멈춤으로 끝난다).
    fn ask<T>(
        &mut self,
        front: Option<u64>,
        mut list: Vec<(String, Target)>,
        msg: &str,
    ) -> Result<T, Stop> {
        list.truncate(MAX_CHOICES);
        let names = list.iter().map(|(n, _)| short(n)).collect();
        *self.choices = Some(Choices {
            at: self.os.now_ms(),
            front,
            list: list.into_iter().map(|(_, t)| t).collect(),
        });
        Err(Stop::Fail(msg.to_string(), names))
    }

    /// 페이지가 뜨는 중이면 그때까지, 아니면 짧게만 찾는다.
    fn patience(&self) -> u64 {
        self.loading_until
            .saturating_sub(self.os.now_ms())
            .max(FIND_MS)
    }

    fn click(&mut self, s: &str) -> Done {
        let w = self.hands()?;
        let os = self.os;
        let found = self.until(self.patience(), || {
            // 화면에 보이는 것을 먼저, 없으면 화면 밖에 있는 것.
            let all = dedupe(os.items(w.id));
            let (seen, hidden): (Vec<Item>, Vec<Item>) = all.into_iter().partition(|i| i.visible);
            [seen, hidden].into_iter().find_map(|v| {
                let names: Vec<&str> = v.iter().map(|i| i.name.as_str()).collect();
                match words::pick(s, &names) {
                    Pick::One(i) => Some(vec![v[i].clone()]),
                    Pick::Many(m) => Some(m.iter().map(|i| v[*i].clone()).collect()),
                    Pick::None => None,
                }
            })
        })?;
        match found.as_deref() {
            None => fail("그 글자의 버튼이나 링크를 찾지 못했어요."),
            Some([one]) => self.press_item(&w, one.key),
            Some(many) => {
                let list = many
                    .iter()
                    .map(|i| (i.name.clone(), Target::Item(i.key)))
                    .collect();
                self.ask(
                    Some(w.id),
                    list,
                    "비슷한 것이 여럿이에요. 몇 번째인지 말해 주세요.",
                )
            }
        }
    }

    fn press_item(&mut self, w: &Win, key: u64) -> Done {
        // 찾는 사이에 다른 창이 앞에 왔으면 누르지 않는다.
        if self.hands()?.id != w.id {
            return fail("앞 창이 바뀌어서 누르지 않았어요. 다시 말해 주세요.");
        }
        let r = self.os.press(key);
        if r != Acted::Failed && !self.last {
            if self.changed(w, 1_500)? {
                self.site = None;
                self.loading_until = self.os.now_ms() + OPEN_WAIT_MS;
            }
            self.check()?;
        }
        self.acted(r, "눌렀어요.", "눌러 달라고 보냈어요.", "누르지 못했어요.")
    }

    fn click_n(&mut self, n: usize) -> Done {
        let now = self.os.now_ms();
        if let Some(c) = self
            .choices
            .take()
            .filter(|c| now.saturating_sub(c.at) <= CHOICE_TTL_MS)
        {
            let Some(t) = c.list.get(n - 1).cloned() else {
                let msg = format!("고를 것은 {}개예요.", c.list.len());
                *self.choices = Some(c);
                return Err(Stop::Fail(msg, Vec::new()));
            };
            return match t {
                Target::Item(key) => {
                    let w = self.hands()?;
                    if Some(w.id) != c.front {
                        return fail("앞 창이 바뀌어서 누르지 않았어요. 다시 말해 주세요.");
                    }
                    self.press_item(&w, key)
                }
                Target::Window(id) => {
                    self.bring(id)?;
                    ok("창을 앞으로 가져왔어요.")
                }
                Target::Tab(win, i) => match self.tabs_ready(win)?.get(i as usize) {
                    Some(t) => self.tab_press(win, t.key),
                    None => fail("그 탭이 닫혔어요."),
                },
                Target::ExtTab(id) => self.ext_go(id),
                Target::App(a) => self.open_app(&a),
            };
        }
        // 고를 목록이 없으면 웹 페이지의 n번째 큰 링크(검색 결과).
        let w = self.hands()?;
        if !self.os.is_browser(&w.exe) {
            return fail("몇 번째인지 고를 목록이 없어요.");
        }
        let os = self.os;
        let key = self.until(self.patience(), || {
            let links = os.page_links(w.id);
            main_links(&links).get(n - 1).map(|i| links[*i].key)
        })?;
        match key {
            Some(k) => self.press_item(&w, k),
            None => fail("이 화면에서는 몇 번째 결과인지 알 수 없어요. 제목을 말해 주세요."),
        }
    }

    /// 커서 자리에 적는다. 비밀번호 칸·명령 창이면 거절하고, 적는 동안 앞 창이 바뀌면 멈춘다.
    fn write(&self, w: &Win, s: &str) -> Result<(), Stop> {
        if is_shell(&w.exe) {
            return fail(SHELL);
        }
        match self.os.focus() {
            Focus::Password => {
                return fail("비밀번호 칸에는 말로 적지 않아요. 노트북에서 직접 적어 주세요.")
            }
            Focus::Unknown => {
                return fail("글자 칸을 확인하지 못해서 적지 않았어요. 적을 곳을 먼저 눌러 주세요.")
            }
            Focus::Edit | Focus::Other => {}
        }
        let chars: Vec<char> = s.chars().collect();
        for (i, part) in chars.chunks(40).enumerate() {
            if i > 0 {
                self.pause(20)?;
                if self.hands()?.id != w.id || self.os.focus() == Focus::Password {
                    return fail("적는 동안 앞 창이 바뀌어서 멈췄어요.");
                }
            }
            if !self.os.type_text(&part.iter().collect::<String>()) {
                return fail("글을 적지 못했어요.");
            }
        }
        Ok(())
    }

    // ── 소리 ──

    fn volume(&self, d: Dir, n: u8) -> Done {
        let Some((now, _)) = self.os.volume() else {
            return fail("소리 장치를 찾지 못했어요.");
        };
        let mute = match d {
            Dir::Off => Some(true),
            Dir::Down => None,
            Dir::On | Dir::Up | Dir::Set => Some(false),
        };
        let to = matches!(d, Dir::Up | Dir::Down | Dir::Set).then(|| level(now, d, n));
        if !self.os.set_volume(to, mute) {
            return fail("소리를 바꾸지 못했어요.");
        }
        let after = self.os.volume();
        let good = after.is_some_and(|(v, m)| {
            to.is_none_or(|t| v.abs_diff(t) <= 1) && mute.is_none_or(|x| x == m)
        });
        let what = match (d, to) {
            (Dir::Off, _) => "소리를 껐어요.".to_string(),
            (_, Some(t)) => format!("소리를 {t}%로 했어요."),
            _ => "소리를 다시 켰어요.".to_string(),
        };
        if good {
            Ok(what)
        } else {
            ok("소리를 바꿔 달라고 보냈어요.")
        }
    }
}

fn level(now: u8, d: Dir, n: u8) -> u8 {
    match d {
        Dir::Up => now.saturating_add(n).min(100),
        Dir::Down => now.saturating_sub(n),
        _ => n.min(100),
    }
}

/// 폰에 보일 짧은 한 줄.
fn short(s: &str) -> String {
    let t: String = s
        .chars()
        .map(|c| if c.is_control() { ' ' } else { c })
        .filter(|c| !bad_char(*c))
        .collect();
    let t = t.trim();
    if t.is_empty() {
        "이름 없음".to_string()
    } else if t.chars().count() <= 60 {
        t.to_string()
    } else {
        t.chars().take(59).chain(Some('…')).collect()
    }
}

/// 같은 이름이 겹쳐 있으면(단추 안의 글자 등) 바깥 것 하나만 남긴다.
fn dedupe(items: Vec<Item>) -> Vec<Item> {
    let mut out: Vec<Item> = Vec::new();
    for it in items {
        let n = words::norm(&it.name);
        if n.is_empty() {
            continue;
        }
        let twin = out
            .iter()
            .any(|o| overlaps(o.rect, it.rect) && words::norm(&o.name) == n);
        if !twin {
            out.push(it);
        }
    }
    out
}

type R = (i32, i32, i32, i32);

/// 한쪽의 가운데가 다른 쪽 안에 있는가.
fn overlaps(a: R, b: R) -> bool {
    let inside = |p: R, q: R| {
        let (x, y) = ((p.0 + p.2) / 2, (p.1 + p.3) / 2);
        q.0 <= x && x < q.2 && q.1 <= y && y < q.3
    };
    inside(a, b) || inside(b, a)
}

/// 검색 결과처럼 본문에서 큰 줄기가 되는 링크의 자리(문서 차례).
/// 제목과 겹치는 링크를 먼저 믿고, 그런 것이 없으면 왼쪽 줄이 맞는 긴 링크를 본다. 확실하지 않으면 비운다.
fn main_links(all: &[Item]) -> Vec<usize> {
    let size = |r: R| r.2 - r.0 >= 40 && r.3 - r.1 >= 10;
    let links: Vec<usize> = (0..all.len())
        .filter(|i| all[*i].role == Role::Link && size(all[*i].rect))
        .collect();
    let heads: Vec<&Item> = all
        .iter()
        .filter(|i| i.role == Role::Heading && size(i.rect))
        .collect();
    let mut out: Vec<usize> = Vec::new();
    for &i in &links {
        let head = heads.iter().any(|h| overlaps(h.rect, all[i].rect));
        // 한 결과에 링크가 둘(그림·제목)이면 하나로 친다.
        let again = out.iter().any(|j| overlaps(all[*j].rect, all[i].rect));
        if head && !again && words::norm(&all[i].name).chars().count() >= 2 {
            out.push(i);
        }
    }
    if out.len() >= 2 {
        return out;
    }
    let long: Vec<usize> = links
        .into_iter()
        .filter(|i| {
            all[*i].name.trim().chars().count() >= 12 && all[*i].rect.3 - all[*i].rect.1 >= 18
        })
        .collect();
    let lined = |i: usize| {
        long.iter()
            .filter(|j| all[**j].rect.0.abs_diff(all[i].rect.0) <= 4)
            .count()
    };
    let Some(best) = long.iter().map(|i| lined(*i)).max().filter(|n| *n >= 3) else {
        return out;
    };
    let Some(left) = long
        .iter()
        .find(|i| lined(**i) == best)
        .map(|i| all[*i].rect.0)
    else {
        return out;
    };
    long.into_iter()
        .filter(|i| all[*i].rect.0.abs_diff(left) <= 4)
        .collect()
}

#[cfg(test)]
#[path = "voice_tests.rs"]
mod tests;
