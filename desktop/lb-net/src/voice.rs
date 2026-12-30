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
    Acted, AppEntry as App, FrontGate as Gate, OcrFail, PageNode, PageTree, Pointer,
    UiFocus as Focus, UiPlace as Place, UiRole as Role,
};
use marks::Marks;
pub use marks::{Color, Side};
pub use more::Ask;
pub use price::lowest;
use see::Spot;
use serde_json::{json, Value};
use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{mpsc, Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

#[path = "voice_flow.rs"]
mod flow;
pub use flow::SendFile;
#[path = "voice_marks.rs"]
mod marks;
#[path = "voice_more.rs"]
mod more;
#[path = "voice_note.rs"]
mod note;
#[path = "voice_price.rs"]
mod price;
#[path = "voice_see.rs"]
mod see;
#[path = "voice_site.rs"]
mod site;
#[path = "voice_timer.rs"]
mod timer;
use timer::Timers;
pub use timer::{Later, Notice, TimerView};

pub const FEATURE: &str = "voice";
/// 단추 그림을 보낼 수 있다(`look`).
const LOOK_FEATURE: &str = "voice_look";
/// 화면 글자로 누르고 읽는다(`read_screen`, `click`의 `at`).
const OCR_FEATURE: &str = "voice_ocr";
const NOTE_FEATURE: &str = "voice_note";
/// 확대·계속 넘기기·문제 저장·파일 폰으로.
const FLOW_FEATURE: &str = "voice_flow";
const MAX_BODY: usize = 4096;
const MAX_STEPS: usize = 8;
const MAX_TEXT: usize = 500;
const MAX_CHOICES: usize = 5;
/// 1초에 받는 요청 수.
const RATE: usize = 4;
/// 1초에 답해 주는 온갖 메시지 수. 넘으면 취소만 하고 답하지 않는다.
const FLOOD: usize = 20;
/// 한 단계가 이보다 오래 답이 없으면 실행 스레드를 새로 바꾼다.
const STUCK: Duration = Duration::from_secs(40);
/// 못 전한 마지막 답을 다시 연결될 때까지 들고 있는 시간.
const OWED: Duration = Duration::from_secs(60);
const WATCH: Duration = Duration::from_millis(200);
/// 새 창·새 페이지를 기다리는 한도.
const OPEN_WAIT_MS: u64 = 4_000;
/// 브라우저가 하나도 안 떠 있을 때(처음 켜는 데 오래 걸린다).
const COLD_WAIT_MS: u64 = 12_000;
/// 글자 칸에 커서가 갈 때까지 기다리는 한도.
const FOCUS_MS: u64 = 1_500;
/// 단추 하나를 찾는 한도.
const FIND_MS: u64 = 1_500;
const POLL_MS: u64 = 100;
/// 누르기 전에 마우스 커서가 그 자리까지 가는 시간, 걸음 사이, 닿은 뒤 눈에 보이게 쉬는 시간.
const GLIDE_MS: u64 = 400;
const GLIDE_STEP_MS: u64 = 10;
const GLIDE_REST_MS: u64 = 100;
/// 방금 옮겨 간 화면은 찾는 것이 이만큼 그대로여야 다 뜬 것으로 본다. 그때까지 기다리는 한도.
const SETTLE_MS: u64 = 1_000;
const LOAD_MS: u64 = 15_000;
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

/// 화면에서 읽은 글: 줄마다 (낱말, 왼쪽·위·오른쪽·아래).
pub type ScreenLines = Vec<Vec<(String, (i32, i32, i32, i32))>>;

/// 화면에 보이는 누를 것 하나.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Item {
    pub key: u64,
    pub name: String,
    pub role: Role,
    /// 왼쪽·위·오른쪽·아래.
    pub rect: (i32, i32, i32, i32),
    pub visible: bool,
    /// 흐리게 표시되어 누를 수 없으면 거짓.
    pub enabled: bool,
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
pub enum Mouse {
    Left,
    Right,
    Middle,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Arrange {
    Min,
    Max,
    Left,
    Right,
    OtherMonitor,
    /// 왼쪽부터 센 몇 번째 화면(1부터).
    Monitor(u8),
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
    /// 관리자 권한으로 켠 창인가(닫지 못한 까닭을 말할 때).
    fn admin_window(&self, win: u64) -> bool;
    fn arrange(&self, win: u64, how: Arrange) -> Acted;
    fn monitor_count(&self) -> usize;
    fn show_desktop(&self) -> bool;

    fn tabs(&self, win: u64) -> Vec<Item>;
    /// 창 안의 누를 것들.
    fn items(&self, win: u64) -> Vec<Item>;
    /// 웹 페이지 본문의 링크와 제목(문서 차례).
    fn page_links(&self, win: u64) -> Vec<Item>;
    /// 웹 페이지 본문을 나무째(최저가 찾기).
    fn page_tree(&self, _win: u64) -> Option<PageTree> {
        None
    }
    /// 최저가 찾기의 마지막 기록을 남긴다(한 번 것만, 덮어쓴다). 남긴 곳의 이름.
    fn price_record(&self, _text: &str) -> Option<String> {
        None
    }
    /// 번호를 붙일 것들(이름 없는 것까지)과, 웹 페이지가 안의 것을 알려 주기 시작했나(페이지가 없으면 `None`).
    fn mark_items(&self, win: u64) -> (Vec<Item>, Option<bool>);
    /// 마지막 `mark_items`의 이것들을 기억한다.
    fn keep_marks(&self, keys: &[u64]);
    /// 기억한 것(`old`)과 마지막 `mark_items`의 하나가 정말 같은 것인가.
    fn same_mark(&self, old: u64, new: u64) -> bool;
    /// 기억한 것들 위에 1번부터 번호표를 띄운다. 정말 보이면 참.
    fn show_marks(&self, win: u64, rects: &[(i32, i32, i32, i32)]) -> bool;
    /// 번호표를 없앤다(어느 스레드에서나). 떠 있었으면 참.
    fn hide_marks(&self) -> bool;
    /// 화면을 한 번 보고 각 네모 안의 점들(빨강·초록·파랑)을 준다. 사진은 저장하거나 보내지 않는다.
    fn sample(&self, rects: &[(i32, i32, i32, i32)]) -> Option<Vec<Vec<[u8; 3]>>>;
    /// 화면을 한 번 보고 각 네모를 가운데 둔 정사각형을 `size`×`size` 점(빨강·초록·파랑)으로 준다. 저장하지 않는다.
    fn crops(&self, _rects: &[(i32, i32, i32, i32)], _size: usize) -> Option<Vec<Vec<u8>>> {
        None
    }
    /// 마지막 `tabs`·`items`·`page_links`·`mark_items`가 준 것 하나를 누른다.
    fn press(&self, key: u64) -> Acted;
    /// 창(`page`면 그 안의 웹 페이지)에 보이는 글자를 줄마다 (낱말, 화면 자리)로 읽는다. 저장하지 않는다.
    fn screen_text(&self, _win: u64, _page: bool, _pass: u8) -> Result<ScreenLines, OcrFail> {
        Err(OcrFail::Failed)
    }
    /// 창의 자리(왼쪽·위·오른쪽·아래).
    fn window_rect(&self, _win: u64) -> Option<(i32, i32, i32, i32)> {
        None
    }
    /// 마우스가 그 자리에 있고 거기가 그 창일 때만 누른다.
    /// 바탕화면·작업 표시줄이 앞이면 그 창들(아니면 비어 있다).
    fn shell_windows(&self) -> Vec<u64> {
        Vec::new()
    }
    fn shell_items(&self, _ids: &[u64]) -> Vec<Item> {
        Vec::new()
    }
    fn shell_press(&self, _key: u64) -> Acted {
        Acted::Failed
    }
    /// 지금 노트북에서 소리가 나고 있나.
    fn sound_playing(&self) -> bool {
        false
    }
    fn click_point(&self, _win: u64, _x: i32, _y: i32) -> bool {
        false
    }
    /// 마지막 목록의 하나가 화면에서 있는 자리(한가운데). 화면 밖이면 보이게 넘긴 뒤의 자리.
    fn spot(&self, _key: u64) -> Option<(i32, i32)> {
        None
    }
    /// 마지막 목록의 링크 하나: (가는 주소, 바깥 것들의 이름표).
    fn link_info(&self, _key: u64) -> Option<(String, String)> {
        None
    }
    /// 그 브라우저 창의 페이지가 화면 전체를 덮었나(모르면 `None`).
    fn fills_screen(&self, _win: u64) -> Option<bool> {
        None
    }
    /// 확장이 아는 탭들(번호, 제목). 확장이 없으면 빈 목록.
    fn ext_tabs(&self) -> Vec<(i64, String)>;
    fn ext_select(&self, id: i64) -> bool;

    /// 그 항목이 웹 페이지 본문 안에 있나(브라우저의 다운로드 목록·도구 모음이면 거짓).
    fn in_page(&self, key: u64) -> bool;

    /// 켜고 끄는 단추가 지금 켜져 있나(마지막 `items`의 번호). 알 수 없으면 `None`.
    fn toggled(&self, key: u64) -> Option<bool>;
    /// 마우스 바로 밑에 있는 것.
    fn pointer(&self) -> Option<Pointer>;
    /// 마우스가 아직 그 창 그 자리에 있을 때만 `times`번 누른다.
    fn mouse(&self, button: Mouse, times: u8, at: &Pointer) -> bool;

    fn focus(&self) -> Focus;
    /// 커서가 있는 곳이 어떤 곳인가.
    fn place(&self) -> Place;
    /// 창의 종류 이름(윈도 클래스). 모르면 빈 글.
    fn class(&self, win: u64) -> String;
    /// `win`이 `parent`가 띄운 창(대화 상자)인가.
    fn belongs(&self, win: u64, parent: u64) -> bool;
    /// 가상 키 묶음을 함께 눌렀다 뗀다. 마지막이 본 키.
    fn chord(&self, keys: &[u16]) -> bool;
    fn type_text(&self, text: &str) -> bool;
    /// 그 창 위에서 휠을 돌린다(양수 = 위).
    fn wheel(&self, win: Option<u64>, notches: i32) -> bool;
    /// 커서(글쇠를 받는 자리)를 웹 페이지 본문으로 옮긴다.
    fn focus_page(&self, win: u64) -> bool;
    /// 그 창을 줄 수만큼 넘긴다(양수 = 위).
    fn wheel_lines(&self, win: u64, lines: i32) -> bool;
    /// 마우스 자리.
    fn cursor_at(&self) -> Option<(i32, i32)>;
    /// 마우스를 옮기고 정말 간 자리를 준다.
    fn cursor_to(&self, x: i32, y: i32) -> Option<(i32, i32)>;
    /// 주 화면의 (너비, 높이).
    fn main_screen(&self) -> Option<(i32, i32)>;

    fn media(&self, m: Media) -> Acted;
    /// 재생 중인 것을 그만큼(초) 넘긴다.
    fn media_seek(&self, delta_s: i32) -> Acted;
    /// (크기 0~100, 음소거).
    fn volume(&self) -> Option<(u8, bool)>;
    fn set_volume(&self, level: Option<u8>, mute: Option<bool>) -> bool;
    fn brightness(&self) -> Option<u8>;
    fn set_brightness(&self, level: u8) -> bool;
    fn lock_screen(&self) -> bool;
    fn sleep_now(&self) -> bool;
    fn screen_off(&self) -> bool;
    /// 저장한 폴더 이름.
    fn screenshot(&self) -> Option<String>;
    fn power_off(&self, restart: bool, delay_s: u32) -> bool;
    /// "작은 창 내려"가 내릴 창들: (번호, 우리 앱의 창인가). 우리 창은 크기와 상관없이 넣는다.
    fn small_windows(&self) -> Vec<(u64, bool)> {
        Vec::new()
    }
    fn power_abort(&self) -> bool;
    /// 문제 화면을 찍어 공부 폴더에. 저장한 폴더 이름.
    fn study_shot(&self) -> Option<String> {
        None
    }
    /// 그 탐색기 창에서 고른 파일들(알 수 없으면 `None`).
    fn selected_files(&self, _win: u64) -> Option<Vec<std::path::PathBuf>> {
        None
    }
    /// 화면 전체의 지문: 점 하나라도 바뀌면 달라진다. 저장하지 않는다.
    fn screen_mark(&self) -> Option<u64> {
        None
    }
    /// (남은 %, 전원선이 꽂혔나).
    fn battery(&self) -> Option<(u8, bool)>;
    fn clock(&self) -> Option<(u8, u8)>;
    /// (연결 이름, 인터넷이 되나). 연결이 없으면 `None`.
    fn network(&self) -> Option<(String, bool)>;
    /// 계산하는 부품을 얼마나 쓰나(%).
    fn cpu(&self) -> Option<u8>;
    /// (쓰는 바이트, 전체 바이트).
    fn memory(&self) -> Option<(u64, u64)>;
    /// 윈도가 깔린 디스크: (이름, 남은 바이트, 전체 바이트).
    fn disk(&self) -> Option<(String, u64, u64)>;
    fn uptime_s(&self) -> Option<u64>;
    fn os_name(&self) -> Option<String>;
    /// 집 안 주소. 짝지은 폰에만 답하고 기록하지 않는다.
    fn local_ip(&self) -> Option<String>;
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
    /// (단추, 몇 번).
    Mouse(Mouse, u8),
    /// 자막: 켜기·끄기, `None`은 바꾸기.
    Caption(Option<bool>),
    /// 영상 빠르기: 위·아래·`Set`은 보통.
    Speed(Dir),
    /// 브라우저 새 창(참이면 비공개 창).
    WinNew(bool),
    TabCloseAll,
    WinCloseAll,
    /// 슬라이드쇼 시작(참)·끝.
    Slide(bool),
    Find(String),
    WinGo(String),
    WinClose(Option<String>),
    WinArrange(Arrange, Option<String>),
    WinNext,
    Desktop,
    Click(String),
    /// (말한 자리, 글자).
    ClickAt(Spot, String),
    /// 맨 앞 창의 글을 읽어 준다.
    ReadScreen,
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
    /// (무엇을, 몇 분 뒤).
    Timer(Later, u32),
    TimerCancel,
    ScreenOff,
    /// (번역할 말, 글).
    Translate(&'static str, String),
    /// (앞으로, 초).
    SeekBy(bool, u32),
    /// 재생 속도(%).
    SpeedSet(u32),
    /// (위로, 줄).
    ScrollLines(bool, u32),
    /// (위로, 화면).
    ScrollPages(bool, u32),
    ZoomSet(u32),
    Ask(Ask),
    Settings(String),
    MouseMove(i32, i32),
    /// (가로 칸, 세로 칸).
    MouseCell(u32, u32),
    Hotkey(String, u32),
    /// 앞 창을 '중요'로 기억한다(거짓이면 푼다). 메모리에만.
    Important(bool),
    /// 번호표 보이기(참)·지우기.
    Marks(bool),
    /// 번호표의 그 번호를 누른다.
    Mark(u32),
    /// (어느 쪽, 기준이 되는 것의 이름).
    ClickNear(Side, String),
    ClickColor(Color),
    /// 그림 단추에 번호를 붙이고 그 그림만 모아 폰에 보낸다.
    Look,
    /// 최저가 찾기(물건 이름).
    Price(String),
    /// 윈도우 돋보기 켜기(참)·끄기.
    Magnify(bool),
    /// 천천히 계속 넘기기(참이면 위로).
    ScrollAuto(bool),
    StudyShot,
    SendFile,
}

#[derive(Debug, PartialEq, Eq)]
pub enum Req {
    Run {
        id: String,
        steps: Vec<Op>,
        /// "이지스"를 부르지 않고 한 말이다(옛 폰은 보내지 않는다).
        unnamed: bool,
    },
    Cancel {
        id: String,
    },
}

const CTRL: u16 = 0x11;
const SHIFT: u16 = 0x10;
const ALT: u16 = 0x12;
const TAB: u16 = 0x09;
const ENTER: u16 = 0x0D;
const V: u16 = b'V' as u16;
const ESC: u16 = 0x1B;
const SPACE: u16 = 0x20;
const DELETE: u16 = 0x2E;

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
    let unnamed = v.get("unnamed").and_then(Value::as_bool) == Some(true);
    Ok(Req::Run { id, steps, unnamed })
}

/// 제어 글자·보이지 않는 글자·방향 조작 글자(폰의 `VoiceMessages.badChar`와 같다).
fn bad_char(c: char) -> bool {
    c.is_control()
        || matches!(c, '\u{200B}'..='\u{200F}' | '\u{2028}'..='\u{202E}' | '\u{2066}'..='\u{2069}' | '\u{FEFF}')
}

/// 글(s)을 받는 op.
const TEXT_OPS: &str = " open url search search_on tab_go find win_go win_close win_min win_max win_left win_right win_next desktop win_other_mon click type key edit scroll zoom media vol bright info mouse caption speed slide timer translate seek scroll_lines scroll_pages settings mouse_move mouse_cell win_mon hotkey marks click_near click_color price important magnify scroll_auto ";
/// 숫자(n)를 받는 op.
const NUM_OPS: &str = " tab_new tab_close tab_reopen tab_next tab_prev tab_last tab_n click_n key scroll zoom vol bright timer seek speed_set scroll_lines scroll_pages zoom_set mouse_move win_mon hotkey mark ";

/// 폰(`VoiceMessages.kt`)과 같은 규칙: 모르는 칸, 그 op가 쓰지 않는 글·숫자도 거절한다.
fn parse_step(v: &Value) -> Option<Op> {
    let o = v.as_object()?;
    if o.keys()
        .any(|k| !matches!(k.as_str(), "op" | "s" | "n" | "at"))
    {
        return None;
    }
    let op = o.get("op")?.as_str()?;
    // 말한 자리는 `click`에만.
    let at = match o.get("at") {
        None => None,
        Some(x) if op == "click" => Some(Spot::named(x.as_str()?)?),
        Some(_) => return None,
    };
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
    // 두 낱말 가운데 앞의 것인가.
    let way = |yes: &str, no: &str| match s? {
        x if x == yes => Some(true),
        x if x == no => Some(false),
        _ => None,
    };
    // 설정 화면·단축키 이름의 모양(있는 이름인지는 할 때 본다).
    let name = || {
        let x = s?;
        let fine = |b: u8| b.is_ascii_lowercase() || b.is_ascii_digit() || b"+-".contains(&b);
        ((1..=48).contains(&x.len()) && x.bytes().all(fine)).then(|| x.to_string())
    };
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
        "mouse" => match s? {
            "left" => Op::Mouse(Mouse::Left, 1),
            "double" => Op::Mouse(Mouse::Left, 2),
            "right" => Op::Mouse(Mouse::Right, 1),
            "middle" => Op::Mouse(Mouse::Middle, 1),
            _ => return None,
        },
        "caption" => match s? {
            "on" => Op::Caption(Some(true)),
            "off" => Op::Caption(Some(false)),
            "toggle" => Op::Caption(None),
            _ => return None,
        },
        "speed" => match s? {
            "up" => Op::Speed(Dir::Up),
            "down" => Op::Speed(Dir::Down),
            "reset" => Op::Speed(Dir::Set),
            _ => return None,
        },
        "win_new" => Op::WinNew(false),
        "win_private" => Op::WinNew(true),
        "tab_close_all" => Op::TabCloseAll,
        "win_close_all" => Op::WinCloseAll,
        "slide" => match s? {
            "start" => Op::Slide(true),
            "stop" => Op::Slide(false),
            _ => return None,
        },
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
        "click" => match at {
            None => Op::Click(text()?),
            Some(at) => Op::ClickAt(at, text()?),
        },
        "read_screen" => Op::ReadScreen,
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
            "cpu" => Op::Ask(Ask::Cpu),
            "ram" => Op::Ask(Ask::Ram),
            "disk" => Op::Ask(Ask::Disk),
            "uptime" => Op::Ask(Ask::Uptime),
            "os" => Op::Ask(Ask::Os),
            "ip" => Op::Ask(Ask::Ip),
            "timer" => Op::Ask(Ask::Timer),
            _ => return None,
        },
        "timer" => Op::Timer(Later::named(s?)?, num(1, 1_440, None)?),
        "timer_cancel" => Op::TimerCancel,
        "screen_off" => Op::ScreenOff,
        "translate" => {
            let (to, t) = s?.split_once('\n')?;
            Op::Translate(more::LANGS.iter().find(|x| **x == to)?, line(t)?)
        }
        "seek" => Op::SeekBy(way("forward", "back")?, num(1, 1_800, None)?),
        "speed_set" => Op::SpeedSet(num(1, 1_600, None)?),
        "scroll_lines" => Op::ScrollLines(way("up", "down")?, num(1, 100, None)?),
        "scroll_pages" => Op::ScrollPages(way("up", "down")?, num(1, 20, None)?),
        "zoom_set" => Op::ZoomSet(num(10, 500, None)?),
        "settings" => Op::Settings(name()?),
        "mouse_move" => {
            let k = i32::try_from(num(1, 2_000, Some(100))?).ok()?;
            match s? {
                "left" => Op::MouseMove(-k, 0),
                "right" => Op::MouseMove(k, 0),
                "up" => Op::MouseMove(0, -k),
                "down" => Op::MouseMove(0, k),
                _ => return None,
            }
        }
        "mouse_cell" => {
            let (c, r) = more::cell(s?)?;
            Op::MouseCell(c, r)
        }
        "win_mon" => Op::WinArrange(
            Arrange::Monitor(u8::try_from(num(1, 9, None)?).ok()?),
            maybe()?,
        ),
        "hotkey" => Op::Hotkey(name()?, times()?),
        "important" => match s? {
            "on" => Op::Important(true),
            "off" => Op::Important(false),
            _ => return None,
        },
        "marks" => Op::Marks(way("show", "hide")?),
        "mark" => Op::Mark(num(1, marks::MAX_MARKS as i64, None)?),
        "click_near" => {
            let (to, t) = s?.split_once('\n')?;
            Op::ClickNear(Side::named(to)?, line(t)?)
        }
        "click_color" => Op::ClickColor(Color::named(s?)?),
        "look" => Op::Look,
        "price" => Op::Price(text()?),
        "magnify" => Op::Magnify(way("on", "off")?),
        "scroll_auto" => Op::ScrollAuto(way("up", "down")?),
        "study_shot" => Op::StudyShot,
        "send_file" => Op::SendFile,
        _ => return None,
    })
}

// ───────────────────────── 서비스 ─────────────────────────

struct Running {
    id: String,
    /// 몇 번째 일인가.
    gen: u64,
    device: String,
    cancel: Arc<AtomicBool>,
    /// 마지막으로 단계를 시작한 때.
    beat: Instant,
}

/// 예약해 둔 끄기.
struct Power {
    id: String,
    device: String,
    at: Instant,
}

#[derive(Default)]
struct State {
    running: Option<Running>,
    gen: u64,
    recent: VecDeque<u64>,
    /// 최근 1초의 모든 메시지.
    all: VecDeque<u64>,
    power: Option<Power>,
    /// (기기, 본문, 못 보낸 때).
    owed: Option<(String, Value, Instant)>,
    watching: bool,
}

struct Job {
    device: String,
    id: String,
    gen: u64,
    steps: Vec<Op>,
    unnamed: bool,
    cancel: Arc<AtomicBool>,
}

struct Inner {
    os: Arc<dyn VoiceOs>,
    sink: Arc<dyn Sink>,
    enabled: AtomicBool,
    st: Mutex<State>,
    /// 그 폰과 이어져 있나.
    linked: Linked,
    stuck: Duration,
    timers: Arc<Timers>,
    note: note::Note,
    /// '중요하다'고 한 창들. 저장하지 않는다.
    important: Mutex<Vec<u64>>,
    sender: std::sync::OnceLock<SendFile>,
}

pub type Linked = Box<dyn Fn(&str) -> bool + Send + Sync>;
type Jobs = Arc<Mutex<mpsc::Sender<Job>>>;

pub struct VoiceService {
    inner: Arc<Inner>,
    jobs: Jobs,
}

/// 실행 스레드 하나. 서비스가 사라지거나 새 스레드로 바뀌면 통로가 닫혀 끝난다.
fn worker(me: Arc<Inner>) -> mpsc::Sender<Job> {
    let (tx, rx) = mpsc::channel::<Job>();
    let _ = std::thread::Builder::new()
        .name("lb-voice".into())
        .spawn(move || {
            let (mut choices, mut marks) = (None, None);
            if me.enabled.load(Ordering::SeqCst) && me.os.supported() {
                let _ = me.os.apps(); // 첫 명령이 늦지 않게 미리 읽어 둔다
            }
            while let Ok(job) = rx.recv() {
                let run =
                    std::panic::AssertUnwindSafe(|| run_job(&me, &job, &mut choices, &mut marks));
                if std::panic::catch_unwind(run).is_err() {
                    (choices, marks) = (None, None);
                    me.os.hide_marks();
                    if job.cancel.load(Ordering::SeqCst) {
                        me.abort_power(Some(&job.id));
                    }
                    finish(&me, &job, state_body(&job.id, 0, "fail", BROKEN, &[]));
                }
            }
        });
    tx
}

/// 자리를 비우고 마지막 답을 보낸다. 이미 다른 스레드로 바뀐 일이면 조용히 끝낸다.
fn finish(me: &Inner, job: &Job, body: Value) {
    if me.leave(job.gen).is_some() {
        me.send_last(&job.device, body);
    }
}

/// 답이 없는 실행 스레드를 버리고 새로 만든다. 옛 스레드는 깨어나도 취소 표시를 보고 아무것도 하지 않는다.
fn replace_worker(me: &Arc<Inner>, jobs: &Jobs, gen: u64) {
    let Some(old) = me.leave(gen) else {
        return;
    };
    old.cancel.store(true, Ordering::SeqCst);
    me.abort_power(Some(&old.id));
    me.os.hide_marks();
    *lock(jobs) = worker(me.clone());
    me.send_last(&old.device, state_body(&old.id, 0, "fail", BROKEN, &[]));
}

/// 하는 일·예약된 끄기·못 전한 답이 있는 동안만 도는 지킴이: 연결이 끊기면 멈추고, 답이 없는 스레드는 바꾼다.
fn watch(me: &Arc<Inner>, jobs: &Jobs) {
    if std::mem::replace(&mut lock(&me.st).watching, true) {
        return;
    }
    let (me2, jobs) = (me.clone(), jobs.clone());
    let run = move || loop {
        std::thread::sleep(WATCH);
        // 연결을 묻는 동안에는 우리 자물쇠를 쥐지 않는다(서로 기다리다 멈추지 않게).
        let (run, power, owed) = {
            let mut st = lock(&me2.st);
            let past = Duration::from_secs(u64::from(POWER_DELAY_S) + 5);
            if st.power.as_ref().is_some_and(|p| p.at.elapsed() > past) {
                st.power = None;
            }
            if st.owed.as_ref().is_some_and(|o| o.2.elapsed() > OWED) {
                st.owed = None;
            }
            if st.running.is_none() && st.power.is_none() && st.owed.is_none() {
                st.watching = false;
                return;
            }
            (
                st.running
                    .as_ref()
                    .map(|r| (r.device.clone(), r.cancel.clone(), r.beat, r.gen)),
                st.power.as_ref().map(|p| (p.device.clone(), p.id.clone())),
                st.owed.as_ref().map(|o| o.0.clone()),
            )
        };
        let up = |d: &str| (me2.linked)(d);
        let mut stuck = None;
        if let Some((d, cancel, beat, gen)) = run {
            if !up(&d) {
                cancel.store(true, Ordering::SeqCst);
            }
            stuck = (beat.elapsed() > me2.stuck).then_some(gen);
        }
        let gone = power.filter(|p| !up(&p.0));
        let owed = owed
            .filter(|d| up(d))
            .and_then(|_| lock(&me2.st).owed.take());
        if let Some(gen) = stuck {
            replace_worker(&me2, &jobs, gen);
        }
        if let Some((d, id)) = gone {
            if me2.abort_power(Some(&id)) {
                me2.send_last(&d, state_body(&id, 0, "cancelled", CUT, &[]));
            }
        }
        if let Some((d, body, _)) = owed {
            me2.send(&d, body);
        }
    };
    let made = std::thread::Builder::new()
        .name("lb-voice-watch".into())
        .spawn(run);
    if made.is_err() {
        lock(&me.st).watching = false;
    }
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

    /// 아직 이 일이 맡은 일인가(멈춘 스레드가 늦게 깨어나면 거짓).
    fn mine(&self, gen: u64) -> bool {
        lock(&self.st)
            .running
            .as_ref()
            .is_some_and(|r| r.gen == gen)
    }

    /// 마지막 답. 연결이 끊겨 못 보내면 잠시 들고 있다가 다시 이어지면 보낸다.
    fn send_last(&self, device: &str, body: Value) {
        let m = Message::Other(MsgType::VoiceState, body.clone());
        if !self.sink.send_ctl(device, MsgType::VoiceState, m) {
            lock(&self.st).owed = Some((device.to_string(), body, Instant::now()));
        }
    }

    /// 아직 맡은 일이면 자리를 비운다.
    fn leave(&self, gen: u64) -> Option<Running> {
        lock(&self.st).running.take_if(|r| r.gen == gen)
    }

    /// 예약된 끄기를 되돌린다. `id`를 주면 그 명령이 예약한 것일 때만.
    fn abort_power(&self, id: Option<&str>) -> bool {
        let was = lock(&self.st)
            .power
            .take_if(|p| id.is_none_or(|x| x == p.id));
        was.is_some() && self.os.power_abort()
    }
}

/// 1초 지난 것을 지운다.
fn recent(q: &mut VecDeque<u64>, now: u64) {
    while q.front().is_some_and(|t| now.saturating_sub(*t) >= 1_000) {
        q.pop_front();
    }
}

impl VoiceService {
    /// `linked`는 그 폰과 직접 이어져 있는지 알려 준다(끊기면 하던 것과 예약된 끄기를 멈춘다).
    pub fn new(
        os: Arc<dyn VoiceOs>,
        sink: Arc<dyn Sink>,
        enabled: bool,
        linked: Linked,
    ) -> Arc<VoiceService> {
        Self::with_times(os, sink, enabled, linked, STUCK, Duration::from_secs(60))
    }

    fn with_times(
        os: Arc<dyn VoiceOs>,
        sink: Arc<dyn Sink>,
        enabled: bool,
        linked: Linked,
        stuck: Duration,
        minute: Duration,
    ) -> Arc<VoiceService> {
        let inner = Arc::new(Inner {
            timers: Timers::new(os.clone(), minute),
            note: note::Note::default(),
            important: Mutex::default(),
            sender: std::sync::OnceLock::new(),
            os,
            sink,
            enabled: AtomicBool::new(enabled),
            st: Mutex::default(),
            linked,
            stuck,
        });
        let jobs = Arc::new(Mutex::new(worker(inner.clone())));
        Arc::new(VoiceService { inner, jobs })
    }

    pub fn enabled(&self) -> bool {
        self.inner.enabled.load(Ordering::SeqCst)
    }

    pub fn supported(&self) -> bool {
        self.inner.os.supported()
    }

    /// 끄면 하던 것과 예약도 멈춘다. 껐다 켰는데 아직도 안 끝난 일이 있으면 실행 스레드를 새로 바꾼다.
    pub fn set_enabled(&self, on: bool) {
        self.inner.enabled.store(on, Ordering::SeqCst);
        if !on {
            self.inner.note.set(None);
            self.stop_all();
            return;
        }
        let left = lock(&self.inner.st)
            .running
            .as_ref()
            .filter(|r| r.cancel.load(Ordering::SeqCst))
            .map(|r| r.gen);
        if let Some(gen) = left {
            replace_worker(&self.inner, &self.jobs, gen);
        }
    }

    /// 하던 것과 예약된 끄기를 멈추고 번호표를 없앤다.
    pub fn stop(&self) -> bool {
        let marks = self.inner.os.hide_marks();
        let running = lock(&self.inner.st)
            .running
            .as_ref()
            .map(|r| r.cancel.store(true, Ordering::SeqCst))
            .is_some();
        self.inner.abort_power(None) | running | marks
    }

    /// 예약까지 모두 멈춘다(허용을 끌 때·앱을 끝낼 때).
    pub fn stop_all(&self) -> bool {
        self.inner.timers.cancel() | self.stop()
    }

    /// 걸어 둔 예약(노트북 화면의 알림 창이 묻는다).
    pub fn timer(&self) -> Option<TimerView> {
        self.inner.timers.view()
    }

    /// 노트북 화면에서 예약을 없앤다.
    pub fn cancel_timer(&self) -> bool {
        self.inner.timers.cancel()
    }

    /// 예약이 생기고 없어질 때 부를 것(한 번만 정한다).
    pub fn on_timer(&self, f: Notice) {
        let _ = self.inner.timers.notice.set(f);
    }

    /// 파일을 폰에 보내는 길(한 번만 정한다).
    pub fn on_send_file(&self, f: SendFile) {
        let _ = self.inner.sender.set(f);
    }

    /// 작은 답 창을 띄우고 치우는 곳(앱). `true` = 보일 글이 있다.
    pub fn on_note(&self, f: Notice) {
        self.inner.note.on_change(f);
    }

    /// 지금 보일 답 글.
    pub fn note(&self) -> Option<String> {
        self.inner.note.text()
    }

    /// 작은 창의 '닫기'.
    pub fn close_note(&self) {
        self.inner.note.set(None);
    }

    /// `VOICE_NOTE` 하나. 명령이 아니라서 하던 것에 끼어들지 않고 답도 하지 않는다. 스위치가 꺼져 있으면 버린다.
    pub fn handle_note(&self, body: &Value) {
        if !self.enabled() || !self.supported() {
            return;
        }
        match note::parse(body) {
            Some(note::Msg::Text(t)) => self.inner.note.set(t),
            Some(note::Msg::Listening(on)) => note::listening(&self.inner, on),
            None => {}
        }
    }

    /// 시험용: 살핌을 한 번.
    #[cfg(test)]
    fn look_for_video(&self) -> bool {
        note::look(&self.inner)
    }

    pub fn busy(&self) -> bool {
        lock(&self.inner.st).running.is_some()
    }

    /// `VOICE_RUN` 하나. 연결 스레드에서 불리므로 넘기기만 한다.
    pub fn handle(&self, device: &str, body: &Value) {
        let me = &self.inner;
        let say = |id: &str, st: &str, msg: &str| me.send(device, state_body(id, 0, st, msg, &[]));
        let now = me.os.now_ms();
        let full = {
            let mut st = lock(&me.st);
            recent(&mut st.all, now);
            st.all.len() >= FLOOD || {
                st.all.push_back(now);
                false
            }
        };
        if full {
            if body.get("cancel") == Some(&Value::Bool(true)) {
                self.stop();
            }
            return;
        }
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
                let did = self.stop() | me.timers.cancel_last();
                // 하던 명령의 취소 답은 실행 스레드가 보낸다. 같은 번호면 두 번 보내지 않는다.
                if running.as_ref() != Some(&id) {
                    say(
                        &id,
                        "cancelled",
                        if did {
                            "멈췄어요."
                        } else if me.timers.view().is_some() {
                            "하던 것은 없어요. 걸어 둔 예약을 없애려면 '예약 취소'라고 말해 주세요."
                        } else {
                            "멈출 것이 없어요."
                        },
                    );
                }
            }
            Ok(Req::Run { id, steps, unnamed }) => {
                let mut st = lock(&me.st);
                if st.running.as_ref().is_some_and(|r| r.id == id) {
                    return; // 같은 요청이 다시 온 것
                }
                recent(&mut st.recent, now);
                if st.running.is_some() || st.recent.len() >= RATE {
                    drop(st);
                    return say(&id, "busy", "앞의 명령을 하는 중이에요.");
                }
                st.recent.push_back(now);
                let cancel = Arc::new(AtomicBool::new(false));
                st.gen += 1;
                let gen = st.gen;
                st.owed = None;
                st.running = Some(Running {
                    id: id.clone(),
                    gen,
                    device: device.to_string(),
                    cancel: cancel.clone(),
                    beat: Instant::now(),
                });
                drop(st);
                watch(me, &self.jobs);
                let job = Job {
                    device: device.to_string(),
                    id: id.clone(),
                    gen,
                    steps,
                    unnamed,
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
            (MsgType::VoiceNote, Message::Other(_, v)) if !f.is_response() => {
                self.0.handle_note(v);
                true
            }
            (MsgType::VoiceRun | MsgType::VoiceState | MsgType::VoiceNote, _) => true,
            _ => false,
        }
    }

    fn features(&self) -> Vec<String> {
        // 스위치가 꺼져 있어도 알려, 폰이 "노트북 앱에서 켜세요"라고 말할 수 있게 한다.
        if self.0.supported() {
            [
                FEATURE,
                LOOK_FEATURE,
                OCR_FEATURE,
                NOTE_FEATURE,
                FLOW_FEATURE,
            ]
            .map(String::from)
            .to_vec()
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
    Item(u64, String),
    /// 화면 글자로 찾은 곳: (보인 글, 견줄 모양, 자리).
    Seen(String, String, (i32, i32, i32, i32)),
    Window(u64),
    Tab(u64, u64),
    ExtTab(i64),
    App(App),
    /// 번호표의 번호.
    Mark(usize),
    /// 중요한 창을 닫을지 물은 것의 대답.
    Close {
        win: u64,
        tab: bool,
        save: bool,
    },
    /// 중요한 창이 있는데 끌지 물은 것의 대답.
    Anyway(Box<Op>),
    /// 중요한 창의 글을 지우는 일: 물었던 창이 그대로 앞에 있을 때만 한다.
    Erase(u64, Box<Op>),
    Never,
    /// 이 파일을 폰에 보내자고 제안한다.
    Send(std::path::PathBuf),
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
    marks: &'a mut Option<Marks>,
    /// 앞 단계가 연(또는 처음 손댄) 창. 누르고 적는 것은 이 창에만 한다.
    target: Option<Win>,
    /// 방금 누른 것 때문에 창이 바뀌었을 수 있나.
    moved: Moved,
    /// 다른 창이 가려서 한 번 앞으로 꺼냈나.
    pulled: bool,
    /// 이 일에서 연 브라우저 새 창(번호, 아직 빈 창인가). 이 창이 앞에 있는 동안은 주소를 그 창에서 연다:
    /// 비공개 창에서 이어 말한 주소가 보통 창에 열리지 않게.
    here: Option<(u64, bool)>,
    /// 앞 단계가 연 사이트.
    site: Option<&'static Site>,
    /// 방금 연 페이지가 아직 다 안 떴을 수 있는 때까지.
    loading_until: u64,
    /// 방금 유튜브 영상을 눌렀다: 다음의 '전체 화면'은 그 영상 화면이 뜬 뒤에 한다.
    video_next: bool,
    /// 연 창이 앞에 오는 것을 확인하지 못했다: 엉뚱한 창에 누르거나 적지 않는다.
    lost: bool,
    last: bool,
    /// 바로 앞에서 새 탭·새 창을 시켰다.
    fresh: bool,
    power: bool,
    sleep_after: bool,
    timers: Arc<Timers>,
    /// 폰에 보낼 단추 그림.
    important: &'a Mutex<Vec<u64>>,
    /// 이 일에서 방금 닫으라고 한 창: 뒤의 '저장 안 함'은 이 창의 물음에만 누른다.
    closing: Option<Win>,
    pic: Option<Value>,
    device: &'a str,
    sender: &'a std::sync::OnceLock<SendFile>,
}

/// 우리가 한 일로 앞 창이 바뀌어도 되는 만큼.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Moved {
    No,
    /// 키를 눌렀다: 그 창이 띄운 대화 상자까지.
    Key,
    /// 단추·링크를 눌렀다: 같은 프로그램이나 브라우저까지.
    Click,
}

/// `open`이 열 사이트. 덧붙인 사이트는 같은 이름의 프로그램이 없을 때만.
fn site_to_open(os: &dyn VoiceOs, s: &str) -> Option<&'static Site> {
    if let Some(x) = words::site_named(s) {
        return Some(x);
    }
    let site = words::more_site(s).filter(|_| words::place_named(s).is_none())?;
    let names = words::also_known(s);
    // "Microsoft Teams (work or school)"처럼 뒤에 말이 더 붙은 이름도 그 프로그램이다.
    let app = |a: &App| {
        let have = words::norm(&a.name);
        names
            .iter()
            .any(|n| have == *n || (n.chars().count() >= 5 && have.starts_with(n.as_str())))
    };
    (!os.apps().iter().any(app)).then_some(site)
}

/// 주소를 새 탭에 여는 단계인가("새 탭 열고 유튜브 열어"에서 빈 탭을 남기지 않게).
fn opens_tab(os: &dyn VoiceOs, op: Option<&Op>) -> bool {
    match op {
        Some(Op::Open(s)) => site_to_open(os, s).is_some(),
        Some(Op::Url(_) | Op::Search(_) | Op::SearchOn(..) | Op::Translate(..) | Op::Price(_)) => {
            true
        }
        _ => false,
    }
}

const SOUNDING: &str = "노트북에서 소리가 나고 있어요. 닫거나 끄려면 “이지스”를 붙여 말해 주세요.";

/// 누르면 창이 닫히는 단추의 이름인가.
fn close_button(s: &str) -> bool {
    [
        "닫기",
        "창닫기",
        "탭닫기",
        "close",
        "x",
        "엑스",
        "끝내기",
        "종료",
    ]
    .contains(&words::norm(s).as_str())
}

/// 닫기·끄기인가. 화면의 '닫기'·'저장 안 함'을 누르는 것도 여기에 든다.
fn shuts(op: &Op) -> bool {
    match op {
        Op::Hotkey(k, _) => k == "alt+f4" || k == "ctrl+w" || k == "ctrl+win+f4",
        Op::Click(s) | Op::ClickAt(_, s) | Op::ClickNear(_, s) => {
            close_button(s) || words::norm(s) == words::norm("저장 안 함")
        }
        Op::TabClose(_)
        | Op::TabCloseAll
        | Op::WinClose(_)
        | Op::Power { .. }
        | Op::Sleep
        | Op::ScreenOff => true,
        Op::Timer(later, _) => !matches!(later, Later::Lock),
        _ => false,
    }
}

/// 창 이름이 아니라 '작은 창들'을 가리키는 말.
fn small_name(s: &str) -> bool {
    ["작은", "작은창", "작은화면"].contains(&words::norm(s).as_str())
}

fn run_job(me: &Inner, job: &Job, choices: &mut Option<Choices>, marks: &mut Option<Marks>) {
    let os = &*me.os;
    if !matches!(job.steps[0], Op::ClickN(_)) {
        *choices = None;
    }
    let mut cx = Ctx {
        os,
        cancel: &job.cancel,
        choices,
        marks,
        target: None,
        moved: Moved::No,
        pulled: false,
        here: None,
        site: None,
        loading_until: 0,
        video_next: false,
        lost: false,
        last: false,
        fresh: false,
        power: false,
        sleep_after: false,
        timers: me.timers.clone(),
        pic: None,
        important: &me.important,
        closing: None,
        device: &job.device,
        sender: &me.sender,
    };
    let mut end = ("done", String::new(), Vec::new());
    let mut at = job.steps.len() - 1;
    // 영상 속 말이 닫거나 끄지 않게. 하나라도 있으면 아무것도 하지 않는다(반만 하지 않게).
    let muted = job.unnamed && job.steps.iter().any(shuts) && os.sound_playing();
    for (i, op) in job.steps.iter().enumerate() {
        cx.last = i == at;
        if let Some(r) = lock(&me.st).running.as_mut().filter(|r| r.gen == job.gen) {
            r.beat = Instant::now();
        }
        if let Some(h) = &mut cx.here {
            h.1 &= matches!(
                op,
                Op::Open(_)
                    | Op::Url(_)
                    | Op::Search(_)
                    | Op::SearchOn(..)
                    | Op::Translate(..)
                    | Op::Price(_)
                    | Op::TabNew(1)
            );
        }
        // 새 탭·새 창을 열라고 한 뒤의 '열기'는 정말 새로 연다.
        cx.fresh = i > 0 && matches!(job.steps[i - 1], Op::TabNew(_) | Op::WinNew(_));
        // 화면을 바꿀 일을 하기 전에 번호표를 치운다("3번 눌러"의 번호는 `click_n`이 받을 수도 있어 기억은 둔다).
        if !marks::leaves_marks(op) {
            os.hide_marks();
            if !matches!(op, Op::ClickN(_)) {
                *cx.marks = None;
            }
        }
        let r = match (op, job.steps.get(i + 1)) {
            _ if !me.enabled.load(Ordering::SeqCst) => Err(Stop::Cancelled),
            _ if muted => fail(SOUNDING),
            // "유튜브 열고 고양이 검색"은 첫 화면을 거치지 않고 결과 화면을 바로 연다.
            (Op::Open(s), Some(Op::Search(_)))
                if words::site_named(s).is_some()
                    || site_to_open(os, s).is_some_and(|x| x.search.is_some()) =>
            {
                cx.site = site_to_open(os, s);
                cx.check().map(|()| String::new())
            }
            // 주소는 늘 새 탭에 열리므로 빈 탭을 따로 만들지 않는다.
            (Op::TabNew(n), next) if opens_tab(os, next) => {
                if matches!(next, Some(Op::Search(_))) {
                    cx.site = Some(&words::SITES[0]); // 새 탭에서 하는 검색은 보던 사이트와 상관없다
                }
                cx.check().and_then(|()| match n {
                    1 => Ok(String::new()),
                    n => cx.step(&Op::TabNew(n - 1)),
                })
            }
            // "작은 창 내려": 작은 답 창은 치우고, 크기를 줄여 둔 창과 우리 창을 내린다.
            (Op::WinArrange(Arrange::Min, s), _) if s.as_deref().is_some_and(small_name) => {
                let noted = me.note.text().is_some();
                cx.check().and_then(|()| {
                    me.note.set(None);
                    cx.minimize_small(os.small_windows(), noted)
                })
            }
            // 앞에 있는 것이 우리 창이면 그것을 내린다(창 목록에는 없다).
            (Op::WinArrange(Arrange::Min, None), _) if os.gate() == Gate::Own => {
                let ours = os.small_windows().into_iter().filter(|w| w.1).collect();
                cx.check().and_then(|()| cx.minimize_small(ours, false))
            }
            // 예약을 보고 없애는 것은 화면이 잠겨 있어도 된다.
            (Op::TimerCancel | Op::Ask(Ask::Timer), _) => cx.step(op),
            // 끄기·다시 시작·잠자기는 앞 창에 손대지 않으므로 관리자 창이 앞에 있어도 한다(보안 프로그램 창은 그대로 막는다).
            (Op::Power { .. } | Op::Sleep, _) if os.gate() == Gate::Admin && !cx.cancelled() => {
                cx.step(op)
            }
            _ => cx.check().and_then(|()| cx.step(op)),
        };
        // 거는 사이에 허용이 꺼졌으면 예약을 남기지 않는다.
        let r = if matches!(op, Op::Timer(..)) && !me.enabled.load(Ordering::SeqCst) {
            me.timers.cancel();
            Err(Stop::Cancelled)
        } else {
            r
        };
        if std::mem::take(&mut cx.power) {
            lock(&me.st).power = Some(Power {
                id: job.id.clone(),
                device: job.device.clone(),
                at: Instant::now(),
            });
        }
        // 그림은 그 단계의 답보다 먼저 보낸다. 멈춘 일의 것은 보내지 않는다.
        if let Some(mut pic) = cx.pic.take() {
            if me.mine(job.gen) && !job.cancel.load(Ordering::SeqCst) {
                pic["id"] = job.id.clone().into();
                me.sink.send_ctl(
                    &job.device,
                    MsgType::VoicePic,
                    Message::Other(MsgType::VoicePic, pic),
                );
            }
        }
        match r {
            Ok(msg) => {
                if me.mine(job.gen) {
                    me.send(&job.device, state_body(&job.id, i, "ok", &msg, &[]));
                }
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
    // 여러 일 가운데 어디서 멈췄는지 말한다.
    if end.0 == "fail" && job.steps.len() > 1 && end.2.is_empty() {
        end.1 = format!(
            "{}번째 일({})에서 멈췄어요. {}",
            at + 1,
            what(&job.steps[at]),
            end.1
        );
    }
    // 끄기를 예약하는 사이에 취소가 왔으면 여기서 되돌린다.
    if job.cancel.load(Ordering::SeqCst) && me.abort_power(Some(&job.id)) {
        end = ("cancelled", "멈췄어요.".into(), Vec::new());
    }
    let sleep = cx.sleep_after && end.0 == "done";
    let body = state_body(&job.id, at, end.0, &end.1, &end.2);
    if !sleep {
        return finish(me, job, body);
    }
    // 답이 먼저 나간 뒤에 잔다.
    if me.mine(job.gen) {
        me.send_last(&job.device, body);
    }
    if cx.pause(SLEEP_DELAY_MS).is_ok() {
        os.sleep_now();
    }
    me.leave(job.gen);
}

/// 멈춘 곳을 말할 때의 짧은 이름.
fn what(op: &Op) -> String {
    match op {
        Op::Open(_) | Op::Url(_) => "열기".into(),
        Op::Search(_) | Op::SearchOn(..) => "검색".into(),
        Op::ClickN(n) => format!("{n}번째 누르기"),
        Op::Click(_) | Op::ClickAt(..) | Op::ClickNear(..) | Op::ClickColor(_) | Op::Mark(_) => {
            "누르기".into()
        }
        Op::ReadScreen => "화면 읽기".into(),
        Op::Type(_) => "글 적기".into(),
        Op::Fullscreen => "전체 화면".into(),
        _ => "이어 하기".into(),
    }
}

/// 광고 링크인가(가는 주소나 바깥 칸의 이름표로 안다).
fn is_ad(url: &str, tags: &str) -> bool {
    let u = url.to_ascii_lowercase();
    [
        "googleadservices.",
        "doubleclick.net",
        "/aclk?",
        "/pagead/",
        "adcr.naver.com",
        "ader.naver.com",
        "/aclick?",
    ]
    .iter()
    .any(|x| u.contains(x))
        || tags
            .split_whitespace()
            .any(|t| ["tads", "tadsb", "bottomads", "tvcap"].contains(&t))
}

/// 같은 것이 [`SETTLE_MS`] 동안 그대로였나.
fn settled(seen: &mut Option<(Vec<String>, u64)>, now: Vec<String>, at: u64) -> bool {
    match seen {
        Some((was, since)) if *was == now => at >= *since + SETTLE_MS,
        _ => {
            *seen = Some((now, at));
            false
        }
    }
}

const NOT_READY: &str = "연 창이 앞에 나온 것을 확인하지 못해서 멈췄어요. 다시 말해 주세요.";
const NO_FRONT: &str = "앞에 열린 창이 없어요.";

/// 브라우저 창 제목에서 끝의 프로그램 이름을 뗀다: "뉴스 - Google Chrome" → "뉴스".
fn page_title(t: &str) -> &str {
    const APPS: [&str; 7] = [
        "Google Chrome",
        "Microsoft Edge",
        "Microsoft\u{200b} Edge",
        "Whale",
        "Mozilla Firefox",
        "Brave",
        "Opera",
    ];
    let t2 = t.trim_end();
    APPS.iter()
        .find_map(|a| t2.strip_suffix(a))
        .map_or(t, |rest| rest.trim_end_matches([' ', '-', '—', '–']))
}
const OWN: &str = "LinkBridge 창에는 말로 누르거나 적지 않아요. 다른 창을 앞으로 가져와 주세요.";
const MOVED: &str = "다른 창이 앞에 나와서 멈췄어요. 그 창에는 아무것도 하지 않았어요.";
const NO_BOX: &str = "글자 칸을 확인하지 못해서 적지 않았어요. 적을 곳을 먼저 눌러 주세요.";
const NOT_VIDEO: &str = "유튜브 영상이 앞에 있을 때만 할 수 있어요.";
const MAYBE_RUNS: &str =
    "실행되는 파일일 수 있어서 말로는 두 번 누르지 않아요. 노트북에서 직접 해 주세요.";
const RUNS: &str =
    "여기에 적거나 누르면 프로그램이 실행될 수 있어서 말로는 하지 않아요. 노트북에서 직접 해 주세요.";
const CODE: &str = "코드를 적는 칸인지 확인하지 못해서 하지 않았어요. 노트북에서 직접 해 주세요.";
const BROKEN: &str = "노트북이 대답하지 않아서 멈췄어요. 다시 말해 주세요.";
const CUT: &str = "폰과 연결이 끊겨서 취소했어요.";
const SHELL: &str = "명령 창(터미널)에는 말로 적거나 실행하지 않아요.";

/// 글이 곧 명령이 되는 창(명령 창·파이썬 같은 대화 창).
fn is_shell(exe: &str, class: &str) -> bool {
    const CLASSES: [&str; 6] = [
        "consolewindowclass",
        "cascadia_hosting_window_class",
        "pseudoconsolewindow",
        "mintty",
        "putty",
        "tktoplevel",
    ];
    const NAMES: &[&str] = &[
        "cmd",
        "powershell",
        "powershell_ise",
        "pwsh",
        "windowsterminal",
        "windowsterminalpreview",
        "wt",
        "openconsole",
        "conhost",
        "wsl",
        "wslhost",
        "bash",
        "git-bash",
        "sh",
        "mintty",
        "putty",
        "kitty",
        "alacritty",
        "wezterm-gui",
        "wezterm",
        "hyper",
        "tabby",
        "mobaxterm",
        "conemu",
        "conemu64",
        "cmder",
        "python",
        "pythonw",
        "py",
        "pyw",
        "ipython",
        "idle",
        "node",
        "deno",
        "bun",
        "ruby",
        "irb",
        "perl",
        "php",
        "lua",
        "rgui",
        "rterm",
        "rstudio",
        "spyder",
        "matlab",
        "ssh",
        "cscript",
        "wscript",
        "mshta",
    ];
    let stem = exe.strip_suffix(".exe").unwrap_or(exe);
    let class = class.to_lowercase();
    NAMES.contains(&stem)
        || (stem.starts_with("python") && stem[6..].chars().all(|c| c.is_ascii_digit() || c == '.'))
        || CLASSES.iter().any(|c| class == *c)
}

/// 적은 글로 프로그램을 띄울 수 있는 창(탐색기·실행 창·시작 메뉴 검색·관리 도구).
fn is_runner(exe: &str) -> bool {
    matches!(
        exe,
        "explorer.exe"
            | "searchhost.exe"
            | "searchapp.exe"
            | "searchui.exe"
            | "startmenuexperiencehost.exe"
            | "shellexperiencehost.exe"
            | "powertoys.powerlauncher.exe"
            | "microsoft.cmdpal.ui.exe"
            | "everything.exe"
            | "totalcmd64.exe"
            | "taskmgr.exe"
            | "regedit.exe"
            | "mmc.exe"
            | "control.exe"
    )
}

/// 안에 명령 창이 있는 코드 편집기: 코드를 적는 칸이 확실할 때만 적는다.
fn is_ide(exe: &str) -> bool {
    matches!(
        exe,
        "code.exe"
            | "code - insiders.exe"
            | "vscodium.exe"
            | "cursor.exe"
            | "windsurf.exe"
            | "antigravity.exe"
            | "zed.exe"
            | "fleet.exe"
            | "eclipse.exe"
            | "devenv.exe"
            | "studio64.exe"
            | "idea64.exe"
            | "pycharm64.exe"
            | "webstorm64.exe"
            | "clion64.exe"
            | "goland64.exe"
            | "rider64.exe"
            | "phpstorm64.exe"
            | "rubymine64.exe"
            | "datagrip64.exe"
            | "dataspell64.exe"
            | "rustrover64.exe"
    )
}

/// 파워포인트와 그 보기 프로그램.
fn is_slides(exe: &str) -> bool {
    matches!(exe, "powerpnt.exe" | "pptview.exe")
}

/// 글자 칸을 알려 주지 않아도 적어도 되는 글 프로그램.
fn is_writer(exe: &str) -> bool {
    matches!(
        exe,
        "notepad.exe"
            | "wordpad.exe"
            | "winword.exe"
            | "excel.exe"
            | "powerpnt.exe"
            | "onenote.exe"
            | "hwp.exe"
            | "hshow.exe"
            | "hcell.exe"
            | "kakaotalk.exe"
    )
}

/// 이름에 실행되는 파일이 들어 있나.
fn names_program(name: &str) -> bool {
    const EXT: &[&str] = &[
        "exe",
        "msi",
        "msix",
        "appx",
        "appinstaller",
        "bat",
        "cmd",
        "ps1",
        "vbs",
        "vbe",
        "js",
        "jse",
        "wsf",
        "hta",
        "scr",
        "lnk",
        "reg",
        "jar",
        "cpl",
        "url",
        "py",
        "pyw",
    ];
    let low = name.to_lowercase();
    low.split('.').skip(1).any(|p| {
        let e: String = p.chars().take_while(char::is_ascii_alphanumeric).collect();
        EXT.contains(&e.as_str())
    })
}

/// 받은 파일이나 고른 파일을 여는 단추인가.
fn opens_file(name: &str) -> bool {
    let n = words::norm(&words::plain(name));
    ["파일열기", "openfile", "관리자권한", "runasadmin"]
        .iter()
        .any(|x| n.starts_with(x))
        || matches!(
            n.as_str(),
            "열기"
                | "open"
                | "실행"
                | "run"
                | "유지"
                | "keep"
                | "계속"
                | "그래도계속"
                | "keepanyway"
        )
}

/// 탐색기의 '유형' 글로 보아 열어도 프로그램이 실행되지 않는 것인가(폴더·글·그림·소리·영상).
fn opens_quietly(kind: &str) -> bool {
    let k = words::norm(kind);
    let any = |v: &[&str]| v.iter().any(|x| k.contains(x));
    let bad = [
        "응용",
        "application",
        "프로그램",
        "바로가기",
        "shortcut",
        "스크립트",
        "script",
        "배치",
        "batch",
        "installer",
        "설치",
        "매크로",
        "macro",
        "html",
        "보호기",
        "saver",
        "명령",
        "command",
    ];
    let good = [
        "폴더",
        "folder",
        "텍스트문서",
        "textdocument",
        "pdf",
        "워크시트",
        "worksheet",
        "프레젠테이션",
        "presentation",
        "word문서",
        "worddocument",
        "한글문서",
        "한컴",
        "png",
        "jpg",
        "jpeg",
        "gif",
        "그림",
        "이미지",
        "image",
        "mp3",
        "mp4",
        "비디오",
        "video",
        "오디오",
        "audio",
    ];
    !any(&bad) && any(&good)
}

/// 주소창에서 엔터를 눌러도 되는 글인가: 웹 주소나 그냥 검색어만(`file:`·`javascript:` 같은 것은 안 됨).
fn safe_address(t: &str) -> bool {
    let t = t.trim().to_lowercase();
    if t.starts_with("http://") || t.starts_with("https://") {
        return true;
    }
    if t.is_empty() || t.contains("://") || t.starts_with(['\\', '/', '~']) {
        return false;
    }
    let Some((head, tail)) = t.split_once(':') else {
        return true;
    };
    let scheme = head.starts_with(|c: char| c.is_ascii_alphabetic())
        && head
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '+' | '-' | '.'));
    // "example.com:8080/x"는 주소다.
    let digits = tail.trim_start_matches(|c: char| c.is_ascii_digit());
    let port =
        digits.len() < tail.len() && (digits.is_empty() || digits.starts_with(['/', '?', '#']));
    !scheme || (port && (head.contains('.') || head == "localhost"))
}

/// 브라우저 자체의 화면(받은 파일 목록 등)이나 컴퓨터 안의 파일인가.
fn inner_page(addr: &str) -> bool {
    addr.starts_with("about:") || (addr.contains("://") && !addr.starts_with("http"))
}

/// 탭이 있는, 브라우저가 아닌 프로그램.
fn has_tabs(exe: &str) -> bool {
    matches!(exe, "explorer.exe" | "notepad.exe" | "code.exe") || is_shell(exe, "")
}

fn same(a: &Win, b: &Win) -> bool {
    a.id == b.id && a.exe == b.exe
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

    /// 누르거나 적을 창. 처음 손댄 창(또는 앞 단계가 연 창)이 정해지면 끝까지 그 창에만 한다.
    /// 다른 창이 끼어들면 한 번만 되가져오고, 안 되면 멈춘다.
    fn hands(&mut self) -> Result<Win, Stop> {
        let moved = std::mem::replace(&mut self.moved, Moved::No);
        self.check()?;
        if self.lost {
            return fail(NOT_READY);
        }
        let own = self.os.gate() == Gate::Own;
        let front = self.os.front().filter(|_| !own);
        let Some(t) = self.target.clone() else {
            if own {
                return fail(OWN);
            }
            self.target.clone_from(&front);
            return front.map_or_else(|| fail(NO_FRONT), Ok);
        };
        if let Some(w) = front {
            let ours = match moved {
                Moved::No => false,
                // 같은 프로그램이라도 상관없는 새 창(다른 대화방 등)에는 이어 하지 않는다.
                Moved::Key => {
                    w.exe == t.exe
                        && (self.os.belongs(w.id, t.id)
                            || !self.os.windows().iter().any(|x| same(x, &t)))
                }
                Moved::Click => w.exe == t.exe || self.os.is_browser(&w.exe),
            };
            if same(&w, &t) || ours {
                self.target = Some(w.clone());
                return Ok(w);
            }
        }
        let alive = self.os.windows().iter().any(|w| same(w, &t));
        if !alive || std::mem::replace(&mut self.pulled, true) {
            return fail(MOVED);
        }
        self.os.focus_window(t.id);
        let os = self.os;
        let back = self.until(600, || os.front().filter(|w| same(w, &t)))?;
        self.check()?;
        back.map_or_else(|| fail(MOVED), Ok)
    }

    /// 보내기 바로 앞에서 한 번 더: 정말 그 창이 앞에 있나.
    fn on(&self, w: &Win) -> Result<(), Stop> {
        if self.cancelled() {
            return Err(Stop::Cancelled);
        }
        if self.os.front().is_some_and(|f| same(&f, w)) {
            Ok(())
        } else {
            fail(MOVED)
        }
    }

    /// 그 창에 키를 보낸다.
    fn press_keys(&self, w: &Win, keys: &[u16], times: u32) -> Result<(), Stop> {
        for i in 0..times {
            if i > 0 {
                self.pause(30)?;
            }
            self.on(w)?;
            if !self.os.chord(keys) {
                return fail("키를 누르지 못했어요.");
            }
        }
        Ok(())
    }

    /// 탭이 있는 창을 앞에 둔다. 손대던 창(없으면 앞 창)에 탭이 없으면 가장 최근 브라우저를 꺼낸다.
    fn tab_window(&mut self) -> Result<Win, Stop> {
        if self.lost {
            return fail(NOT_READY);
        }
        let gone = |t: &Win| !self.os.windows().iter().any(|w| same(w, t));
        if self.target.as_ref().is_some_and(gone) {
            return self.browser_window();
        }
        let now = self.target.clone().or_else(|| self.os.front());
        if now.is_some_and(|w| self.os.is_browser(&w.exe) || has_tabs(&w.exe)) {
            return self.hands();
        }
        self.browser_window()
    }

    fn browser_window(&mut self) -> Result<Win, Stop> {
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

    /// 창을 앞으로 가져오고 정말 앞에 왔는지 본다. 이제부터 이 창에 손댄다.
    fn bring(&mut self, id: u64) -> Result<(), Stop> {
        let os = self.os;
        let front = || os.front().filter(|w| w.id == id);
        let mut seen = front();
        if seen.is_none() {
            os.focus_window(id);
            seen = self.until(500, front)?;
        }
        if seen.is_none() {
            return fail("윈도우가 그 창을 앞으로 가져오지 못하게 했어요.");
        }
        self.target = seen;
        self.moved = Moved::No;
        self.check()
    }

    /// 그 창에 글이나 엔터를 넣어도 되는가(명령이 되는 곳이면 거절).
    fn may_write(&self, w: &Win) -> Result<(), Stop> {
        let class = self.os.class(w.id);
        if is_shell(&w.exe, &class) {
            return fail(SHELL);
        }
        if is_runner(&w.exe) {
            return fail(RUNS);
        }
        match self.os.place() {
            Place::Terminal => fail(SHELL),
            Place::Code => Ok(()),
            _ if is_ide(&w.exe) => fail(CODE),
            _ => Ok(()),
        }
    }

    /// 이것을 눌러도 되는가: 프로그램을 실행하게 되는 것은 누르지 않는다.
    fn may_press(&self, w: &Win, key: u64, name: &str) -> Result<(), Stop> {
        let runs = names_program(name) || opens_file(name);
        let dialog = self.os.class(w.id) == more::DIALOG;
        self.may_name(w.id, &w.exe, dialog, name)?;
        if words::norm(name).is_empty() {
            self.may_nameless(w, key, dialog)?;
        }
        if w.exe == "explorer.exe" {
            // '실행' 창.
            if runs || dialog {
                return fail(RUNS);
            }
        }
        if runs && self.os.is_browser(&w.exe) {
            let inner = || {
                let a = self.os.address(w.id).unwrap_or_default().to_lowercase();
                inner_page(&a)
            };
            if !self.os.in_page(key) || inner() {
                return fail(RUNS);
            }
        }
        Ok(())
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
    fn tab_keys(&mut self, keys: &[u16], times: u32, did: &str, sent: &str) -> Done {
        let w = self.tab_window()?;
        self.press_keys(&w, keys, times)?;
        ok(if self.changed(&w, 600)? { did } else { sent })
    }

    fn step(&mut self, op: &Op) -> Done {
        self.keep_text(op)?;
        match op {
            Op::Open(s) => self.open(s),
            Op::Url(u) => {
                if more::program_url(u) {
                    return fail(more::PROGRAM_URL);
                }
                self.site = words::site_of_url(u);
                let host = validate_url(u).ok().map(|v| v.host);
                self.go(u, host.as_deref(), "열었어요.", "열어 달라고 보냈어요.")
            }
            Op::Search(q) => {
                let site = self.site.or_else(|| self.front_site());
                self.search(site, q)
            }
            Op::SearchOn(s, q) => {
                match words::site_named(s)
                    .or_else(|| words::more_site(s).filter(|x| x.search.is_some()))
                    .or_else(|| words::site_like(s))
                {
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
            Op::TabClose(n) => {
                if !lock(self.important).is_empty() {
                    let w = self.tab_window()?;
                    self.keep(w.id, true)?;
                }
                self.tab_keys(
                    &[CTRL, b'W' as u16],
                    *n,
                    "탭을 닫았어요.",
                    "탭을 닫아 달라고 보냈어요.",
                )
            }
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
                let mut w = self.tab_window()?;
                // F5는 편집기에서 프로그램 실행이다: 브라우저와 탐색기에서만 누른다.
                if !self.os.is_browser(&w.exe) && w.exe != "explorer.exe" {
                    w = self.browser_window()?;
                }
                self.press_keys(&w, &[0x74], 1)?;
                self.loading_until = self.os.now_ms() + OPEN_WAIT_MS;
                ok("새로 고쳐 달라고 보냈어요.")
            }
            Op::Fullscreen => self.fullscreen(),
            Op::Mouse(b, n) => self.mouse(*b, *n),
            Op::Caption(on) => self.caption(*on),
            Op::Speed(d) => self.speed(*d),
            Op::WinNew(private) => self.new_browser_window(*private),
            Op::TabCloseAll => {
                let w = self.hands()?;
                if !self.os.is_browser(&w.exe) {
                    return fail("브라우저가 앞에 있을 때만 탭을 모두 닫아요.");
                }
                self.keep(w.id, true)?;
                self.shut(&w, "그 브라우저 창의 탭을 모두 닫았어요.")
            }
            Op::WinCloseAll => fail(
                "창을 한꺼번에 닫지는 않아요. 저장 안 한 것이 사라질 수 있어요. 하나씩 닫아 달라고 말해 주세요.",
            ),
            Op::Slide(start) => self.slide(*start),
            Op::Find(s) => {
                let w = self.hands()?;
                let class = self.os.class(w.id);
                if is_shell(&w.exe, &class) {
                    return fail(SHELL);
                }
                if is_runner(&w.exe) || is_ide(&w.exe) {
                    return fail("이 창에서는 말로 찾기를 하지 않아요.");
                }
                self.press_keys(&w, &[CTRL, b'F' as u16], 1)?;
                self.pause(250)?;
                self.write(&w, s)?;
                ok("이 화면에서 찾아 달라고 보냈어요.")
            }
            Op::WinGo(s) => {
                let w = match self.window_named(s) {
                    Ok(w) => w,
                    // 창 제목에는 앞 탭만 보인다: 사이트 이름이면 뒤에 있는 탭도 본다.
                    Err(Stop::Fail(m, c)) if c.is_empty() => {
                        let site = words::site_named(s).or_else(|| words::more_site(s));
                        let went = match site {
                            Some(site) => self.open_tab_of(site, self.last)?,
                            None => None,
                        };
                        return went.ok_or(Stop::Fail(m, c));
                    }
                    Err(e) => return Err(e),
                };
                self.bring(w.id)?;
                self.lost = false;
                self.site = None;
                ok("창을 앞으로 가져왔어요.")
            }
            Op::WinClose(s) => {
                let w = self.window(s.as_deref())?;
                self.keep(w.id, false)?;
                self.closing = Some(w.clone());
                self.shut(&w, "창을 닫았어요.")
            }
            Op::Important(on) => self.mark_important(*on),
            Op::WinArrange(how, s) => {
                let screens = self.os.monitor_count();
                match how {
                    Arrange::OtherMonitor if screens < 2 => {
                        return fail("연결된 화면이 하나뿐이에요.")
                    }
                    Arrange::Monitor(n) if usize::from(*n) > screens => {
                        return Err(Stop::Fail(
                            format!("연결된 화면은 {screens}개예요."),
                            Vec::new(),
                        ))
                    }
                    _ => {}
                }
                let w = self.window(s.as_deref())?;
                if *how == Arrange::Min && self.target.as_ref().is_some_and(|t| same(t, &w)) {
                    self.target = None;
                }
                let (did, sent) = match how {
                    Arrange::Min => ("창을 내렸어요.", "창을 내려 달라고 보냈어요."),
                    Arrange::Max => ("창을 크게 했어요.", "창을 크게 해 달라고 보냈어요."),
                    Arrange::Left => ("창을 왼쪽에 놓았어요.", "창을 왼쪽으로 보냈어요."),
                    Arrange::Right => ("창을 오른쪽에 놓았어요.", "창을 오른쪽으로 보냈어요."),
                    Arrange::OtherMonitor => ("다른 화면으로 옮겼어요.", "다른 화면으로 보냈어요."),
                    Arrange::Monitor(_) => (
                        "왼쪽부터 세어 그 번호의 화면으로 옮겼어요.",
                        "그 화면으로 보냈어요.",
                    ),
                };
                self.acted(
                    self.os.arrange(w.id, *how),
                    did,
                    sent,
                    if *how == Arrange::Min {
                        "그 창은 내릴 수 없는 창이에요. 닫기 단추로 닫아 주세요."
                    } else {
                        "그 창을 옮기지 못했어요."
                    },
                )
            }
            Op::WinNext => {
                let front = self.os.front().map(|w| w.id);
                // 펼쳐진 창이 없으면 접어 둔 창을 꺼낸다.
                let mut others = self.os.windows();
                others.retain(|w| Some(w.id) != front);
                let shown = others.iter().position(|w| !w.minimized);
                let next = others.into_iter().nth(shown.unwrap_or(0));
                let Some(w) = next else {
                    return fail("바꿀 다른 창이 없어요.");
                };
                self.bring(w.id)?;
                self.lost = false;
                self.site = None;
                ok("다음 창으로 갔어요.")
            }
            Op::Desktop => {
                self.target = None;
                if self.os.show_desktop() {
                    ok("바탕화면을 보여 달라고 보냈어요.")
                } else {
                    fail("바탕화면을 보여 주지 못했어요.")
                }
            }
            Op::Click(s) if words::norm(s) == words::norm("저장 안 함") => self.discard(s),
            Op::Click(s) => self.click(s, None),
            Op::ClickAt(at, s) => self.click(s, Some(*at)),
            Op::ReadScreen => self.read_screen(),
            Op::ClickN(n) => self.click_n(*n as usize),
            Op::Type(s) => {
                let w = self.hands()?;
                self.write(&w, s)?;
                ok("글을 적어 달라고 보냈어요.")
            }
            Op::Key(vk, n) => {
                let w = self.hands()?;
                if matches!(*vk, ENTER | SPACE) {
                    self.may_push(&w, *vk == SPACE)?;
                }
                if *vk == DELETE && (w.exe == "explorer.exe" || self.on_files(&w)) {
                    return fail("파일은 말로 지우지 않아요.");
                }
                self.press_keys(&w, &[*vk], *n)?;
                if matches!(*vk, ENTER | ESC | SPACE) {
                    self.moved = Moved::Key;
                }
                ok("키를 보냈어요.")
            }
            Op::Edit(keys, puts) => {
                let w = self.hands()?;
                if *puts {
                    self.may_write(&w)?;
                    match self.os.focus() {
                        Focus::Password => return fail("비밀번호 칸에는 말로 붙여 넣지 않아요."),
                        Focus::Unknown if !is_writer(&w.exe) => return fail(NO_BOX),
                        _ => {}
                    }
                }
                self.press_keys(&w, keys, 1)?;
                if matches!(keys.last(), Some(k) if [u16::from(b'S'), u16::from(b'P')].contains(k))
                {
                    self.moved = Moved::Key; // 저장·인쇄 창이 뜬다
                }
                if keys.last() == Some(&u16::from(b'S')) && self.asks_name()? {
                    return fail(flow::NOT_SAVED);
                }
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
                let w = self.hands()?;
                self.press_keys(&w, &[CTRL, if *top { 0x24 } else { 0x23 }], 1)?;
                ok(if *top {
                    "맨 위로 보냈어요."
                } else {
                    "맨 아래로 보냈어요."
                })
            }
            Op::Zoom(vk, n) => {
                let w = self.hands()?;
                self.press_keys(&w, &[CTRL, *vk], *n)?;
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
                let w = self.hands()?;
                if self.os.focus() == Focus::Edit {
                    return fail(
                        "글자 칸에 커서가 있어서 영상을 넘기지 못했어요. 영상을 한 번 눌러 주세요.",
                    );
                }
                self.press_keys(&w, &[if *fwd { 0x27 } else { 0x25 }], 1)?;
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
                self.warn_important(op)?;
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
            Op::Timer(what, n) => {
                if matches!(what, Later::Shutdown | Later::Restart) {
                    self.warn_important(op)?;
                }
                self.timer(*what, *n)
            }
            Op::TimerCancel => self.timer_cancel(),
            Op::ScreenOff => {
                if self.os.screen_off() {
                    ok("화면을 꺼 달라고 보냈어요.")
                } else {
                    fail("화면을 끄지 못했어요.")
                }
            }
            Op::Translate(to, t) => self.translate(to, t),
            Op::SeekBy(fwd, n) => self.seek_by(*fwd, *n),
            Op::SpeedSet(p) => self.speed_set(*p),
            Op::ScrollLines(up, n) => self.scroll_lines(*up, *n),
            Op::ScrollPages(up, n) => self.scroll_pages(*up, *n),
            Op::ZoomSet(p) => self.zoom_set(*p),
            Op::Ask(what) => self.ask_pc(*what),
            Op::Settings(p) => self.settings(p),
            Op::MouseMove(dx, dy) => self.mouse_move(*dx, *dy),
            Op::MouseCell(c, r) => self.mouse_cell(*c, *r),
            Op::Hotkey(k, n) => self.hotkey(k, *n),
            Op::Marks(show) => self.marks(*show),
            Op::Mark(n) => self.mark(*n as usize),
            Op::ClickNear(to, s) => self.click_near(*to, s),
            Op::ClickColor(c) => self.click_color(*c),
            Op::Look => self.look(),
            Op::Price(q) => self.price(q),
            Op::Magnify(on) => self.magnify(*on),
            Op::ScrollAuto(up) => self.scroll_auto(*up),
            Op::StudyShot => self.study_shot(),
            Op::SendFile => self.send_file(),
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
            return self.go_to_site(site);
        }
        if let Some(p) = words::place_named(s) {
            return self.start(
                |os| os.open_place(p),
                |w| {
                    if p.starts_with("shell:") {
                        w.exe == "explorer.exe"
                    } else {
                        more::is_settings(&w.exe)
                    }
                },
                "열었어요.",
                "열어 달라고 보냈어요.",
            );
        }
        if let Some(site) = site_to_open(self.os, s) {
            return self.go_to_site(site);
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

    /// 열려 있는 탭이 있으면 그리로, 없으면 새로 연다.
    fn go_to_site(&mut self, site: &'static Site) -> Done {
        if !self.fresh && self.here.is_none() {
            if let Some(msg) = self.open_tab_of(site, self.last)? {
                return Ok(msg);
            }
        }
        self.open_site(site)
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
        // 앱 번호에 적힌 파일이 진짜 프로그램이 아니라 띄워 주는 것일 때가 있다(Update.exe 등).
        let helper = ["", "update.exe", "launcher.exe", "squirrel.exe"].contains(&app.exe.as_str());
        let exe = if helper {
            words::exe_named(&app.name).unwrap_or("").to_string()
        } else {
            app.exe.clone()
        };
        let names = words::also_known(&app.name);
        // 실행 파일을 알면 그 프로그램의 창만, 모르면 제목이나 파일 이름이 그 이름인 창만 연 것으로 본다.
        let mine = |w: &Win| {
            let (title, stem) = (
                words::norm(&w.title),
                words::norm(w.exe.trim_end_matches(".exe")),
            );
            let named = names
                .iter()
                .any(|n| n.chars().count() >= 2 && (title.contains(n) || stem == *n));
            if exe.is_empty() || w.exe == "applicationframehost.exe" {
                named
            } else {
                w.exe == exe
            }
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
        let front = self.os.front();
        if !go(self.os) {
            return fail("열지 못했어요.");
        }
        let os = self.os;
        let mut asked = 0u64;
        let seen = self.until(OPEN_WAIT_MS, || {
            let now = os.front();
            if let Some(w) = &now {
                // 그 프로그램의 창만 센다: 새 창이거나, 앞 창이 그 창으로 바뀌었거나, 있던 창을 다시 쓴 경우.
                let was = front
                    .as_ref()
                    .is_some_and(|f| f.id == w.id && f.title == w.title);
                if mine(w) && !was {
                    return now;
                }
            }
            // 뒤에 떴으면 앞으로 꺼낸다(0.5초에 한 번만).
            let t = os.now_ms();
            if t >= asked + 500 {
                if let Some(w) = os
                    .windows()
                    .into_iter()
                    .find(|w| !old.contains(&w.id) && mine(w))
                {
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
        self.target = seen;
        self.moved = Moved::No;
        if !self.last {
            // 창이 뜬 뒤 글자 칸이 준비될 틈.
            self.pause(300)?;
            self.until(1_200, || (os.focus() != Focus::Unknown).then_some(()))?;
        }
        ok(did)
    }

    /// 주소를 기본 브라우저로 열고 그 페이지가 앞에 나올 때까지 기다린다.
    fn go(&mut self, url: &str, host: Option<&str>, did: &str, sent: &str) -> Done {
        if let (Some((id, blank)), Some(t)) = (self.here, &self.target) {
            if id == t.id {
                self.here = Some((id, false));
                return self.go_here(!blank, url, host, did, sent);
            }
        }
        let os = self.os;
        let old = os.windows();
        if !os.open_url(url) {
            return fail("브라우저를 열지 못했어요.");
        }
        let want = host.map(|h| h.trim_start_matches("www.").to_string());
        let mut asked = 0u64;
        let begin = os.now_ms();
        let cold = !old.iter().any(|w| os.is_browser(&w.exe));
        let wait = if cold { COLD_WAIT_MS } else { OPEN_WAIT_MS };
        let mut came = None;
        let seen = self.until(wait, || {
            let fresh = |w: &Win| {
                !old.iter()
                    .any(|o| o.id == w.id && o.title == w.title && o.minimized == w.minimized)
            };
            if let Some(w) = os.front() {
                if (came.as_ref().is_some_and(|c| same(c, &w)) || fresh(&w))
                    && os.is_browser(&w.exe)
                {
                    came = Some(w.clone());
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
            if came.is_none() && t >= asked + 500 {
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
            (x == *h || x.ends_with(&format!(".{h}"))).then_some(w)
        };
        self.target = came.or_else(there);
        self.moved = Moved::No;
        self.lost = self.target.is_none();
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

    fn tab_n(&mut self, n: u32) -> Done {
        let w = self.tab_window()?;
        if n <= 8 {
            self.press_keys(&w, &[CTRL, b'0' as u16 + n as u16], 1)?;
            return ok(if self.changed(&w, 500)? {
                "그 탭으로 갔어요."
            } else {
                "그 탭으로 보냈어요."
            });
        }
        match self.os.tabs(w.id).get(n as usize - 1) {
            Some(t) => self.acted(
                self.press_shown(t.key)?,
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
            Pick::None => {
                let site = words::site_named(s).or_else(|| words::more_site(s));
                let went = match site {
                    Some(site) => self.open_tab_of(site, true)?,
                    None => None,
                };
                went.map_or_else(|| fail("그 이름의 탭을 찾지 못했어요."), Ok)
            }
        }
    }

    /// 브라우저는 처음 물을 때 비워 답할 수 있어 잠깐 다시 묻는다.
    fn tabs_ready(&self, win: u64) -> Result<Vec<Item>, Stop> {
        let seen = self.until(800, || Some(self.os.tabs(win)).filter(|t| !t.is_empty()))?;
        Ok(seen.unwrap_or_default())
    }

    fn tab_press(&mut self, win: u64, key: u64) -> Done {
        let r = self.press_shown(key)?;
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
            // 어느 창인지는 모르니, 앞에 나온 브라우저를 다시 정한다.
            let os = self.os;
            self.target = self.until(600, || os.front().filter(|w| os.is_browser(&w.exe)))?;
            self.lost = self.target.is_none();
            ok("그 탭으로 갔어요.")
        } else {
            fail("그 탭으로 가지 못했어요.")
        }
    }

    // ── 중요 창·작은 창 ──

    fn mark_important(&mut self, on: bool) -> Done {
        let w = self.window(None)?;
        let mut kept = lock(self.important);
        kept.retain(|x| *x != w.id);
        if on {
            kept.push(w.id);
            return ok("이 창은 중요하다고 기억했어요. 닫기 전에 물어볼게요.");
        }
        ok("중요 표시를 풀었어요.")
    }

    /// 중요한 창이면 닫지 않고 묻는다.
    fn keep(&mut self, win: u64, tab: bool) -> Result<(), Stop> {
        if !lock(self.important).contains(&win) {
            return Ok(());
        }
        let to = |save| Target::Close { win, tab, save };
        self.ask(
            None,
            vec![
                ("저장하고 닫기".into(), to(true)),
                ("그냥 닫기".into(), to(false)),
                ("취소".into(), Target::Never),
            ],
            "중요하다고 하신 창이에요. 어떻게 할까요?",
        )
    }

    fn close_kept(&mut self, win: u64, tab: bool, save: bool) -> Done {
        let Some(w) = self.os.windows().into_iter().find(|w| w.id == win) else {
            return fail("그 창이 이미 없어요.");
        };
        self.bring(win)?;
        self.lost = false;
        if save {
            self.press_keys(&w, &[CTRL, b'S' as u16], 1)?;
            self.pause(1_000)?;
            // 저장 창(다른 이름으로)이 뜨거나 저장 안 된 표시가 남으면 닫지 않는다.
            let saved = self.os.front().is_some_and(|f| {
                f.id == win
                    && self.os.class(f.id) != more::DIALOG
                    && !f.title.starts_with(['*', '●'])
            });
            if !saved {
                return fail("저장이 끝난 것을 확인하지 못해서 닫지 않았어요. 저장 창이 떠 있으면 저장한 뒤 다시 말해 주세요.");
            }
        }
        if tab {
            self.press_keys(&w, &[CTRL, b'W' as u16], 1)?;
            return ok("탭을 닫아 달라고 보냈어요.");
        }
        let r = self.shut(&w, "창을 닫았어요.")?;
        if !self.os.windows().iter().any(|x| x.id == win) {
            lock(self.important).retain(|x| *x != win);
        }
        Ok(r)
    }

    /// 중요한 창에서는 글을 지우는 키·버튼과 '닫기'라고 적힌 버튼도 먼저 묻는다(묻는 쪽이 안전).
    fn keep_text(&mut self, op: &Op) -> Result<(), Stop> {
        let erases = match op {
            Op::Key(vk, _) => *vk == DELETE || *vk == 0x08,
            Op::Edit(keys, _) => keys.last() == Some(&u16::from(b'X')),
            Op::Hotkey(k, _) => {
                let k = k.to_lowercase();
                k.ends_with("delete") || k.ends_with("backspace") || k.ends_with("ctrl+x")
            }
            Op::Click(s) | Op::ClickAt(_, s) | Op::ClickNear(_, s) => {
                let s = s.to_lowercase();
                ["삭제", "지우", "비우", "잘라", "delete"]
                    .iter()
                    .any(|w| s.contains(w))
            }
            _ => false,
        };
        // 화면의 '닫기'·'X'를 누르는 것도 창을 닫는 길이다.
        let closes = matches!(op, Op::Click(s) | Op::ClickAt(_, s) | Op::ClickNear(_, s)
            if close_button(s));
        if !(erases || closes) || lock(self.important).is_empty() {
            return Ok(());
        }
        let w = self.hands()?;
        if !lock(self.important).contains(&w.id) {
            return Ok(());
        }
        let (yes, question) = if closes {
            ("그냥 닫기", "중요하다고 하신 창이에요. 그래도 닫을까요?")
        } else {
            ("그냥 지우기", "중요하다고 하신 창이에요. 그래도 지울까요?")
        };
        self.ask(
            None,
            vec![
                (yes.into(), Target::Erase(w.id, Box::new(op.clone()))),
                ("취소".into(), Target::Never),
            ],
            question,
        )
    }

    fn warn_important(&mut self, op: &Op) -> Result<(), Stop> {
        let open = self.os.windows();
        let mut kept = lock(self.important);
        kept.retain(|k| open.iter().any(|w| w.id == *k));
        let none = kept.is_empty();
        drop(kept);
        if none {
            return Ok(());
        }
        self.ask(
            None,
            vec![
                ("그냥 끄기".into(), Target::Anyway(Box::new(op.clone()))),
                ("취소".into(), Target::Never),
            ],
            "중요하다고 하신 창이 열려 있어요. 그래도 끌까요?",
        )
    }

    /// '저장 안 함'은 되돌릴 수 없다: 같은 일에서 닫은 창이 물을 때만 누른다.
    fn discard(&mut self, s: &str) -> Done {
        let Some(w) = self.closing.take() else {
            return self.click(s, None);
        };
        if !self.os.windows().iter().any(|x| x.id == w.id) {
            return ok("저장할지 묻지 않고 닫혔어요.");
        }
        let asking = self
            .os
            .front()
            .is_some_and(|f| f.id == w.id || self.os.belongs(f.id, w.id));
        if !asking {
            return fail("저장을 묻는 창을 확인하지 못해서 누르지 않았어요.");
        }
        self.click(s, None)
    }

    fn minimize_small(&mut self, wins: Vec<(u64, bool)>, noted: bool) -> Done {
        let mut n = usize::from(noted);
        for (id, _) in wins {
            n += usize::from(self.os.arrange(id, Arrange::Min) != Acted::Failed);
        }
        if n == 0 {
            return fail(
                "내릴 작은 창을 찾지 못했어요. 닫기 단추만 있는 창은 닫아 달라고 말해 주세요.",
            );
        }
        self.target = None;
        ok("작은 창을 내렸어요.")
    }

    /// 창을 보통 방법으로 닫는다(저장 안 한 것은 그 프로그램이 묻는다).
    fn shut(&mut self, w: &Win, did: &str) -> Done {
        if self.target.as_ref().is_some_and(|t| same(t, w)) {
            self.target = None;
        }
        if !self.os.close_window(w.id) {
            return fail(if self.os.admin_window(w.id) {
                "관리자 권한으로 켠 창이라 닫지 않았어요."
            } else {
                "그 창을 닫지 못했어요."
            });
        }
        let gone = self.until(1_500, || {
            (!self.os.windows().iter().any(|x| x.id == w.id)).then_some(())
        })?;
        ok(if gone.is_some() {
            did
        } else {
            "닫아 달라고 보냈어요. 저장할지, 정말 닫을지 묻고 있을 수 있어요."
        })
    }

    /// 지금 마우스가 있는 자리를 누른다.
    fn mouse(&mut self, button: Mouse, times: u8) -> Done {
        let moved = std::mem::replace(&mut self.moved, Moved::No);
        if self.lost {
            return fail(NOT_READY);
        }
        let Some(p) = self.os.pointer() else {
            return fail("마우스가 어디 있는지 알 수 없어요.");
        };
        match p.gate {
            Gate::Free => {}
            Gate::Own => return fail(OWN),
            Gate::Locked => return Err(Stop::Locked),
            Gate::Admin | Gate::Security => {
                return fail("관리자 창이나 보안 프로그램에는 말로 누르지 않아요.")
            }
        }
        let w = Win {
            id: p.win,
            title: String::new(),
            exe: p.exe.clone(),
            minimized: false,
        };
        // 앞 단계에서 정한 창이 있으면 그 창(과 그 창이 띄운 메뉴) 위에서만 누른다.
        if let Some(t) = &self.target {
            let menu = w.exe == t.exe && (p.class == "#32768" || self.os.belongs(w.id, t.id));
            let next = moved == Moved::Click && w.exe == t.exe;
            if !same(&w, t) && !menu && !next {
                return fail("마우스가 그 창 위에 있지 않아서 누르지 않았어요.");
            }
        }
        self.may_mouse(&p, button, times)?;
        if self.cancelled() {
            return Err(Stop::Cancelled);
        }
        if !self.os.mouse(button, times, &p) {
            return fail("누르는 사이에 마우스나 창이 움직여서 누르지 않았어요.");
        }
        if button != Mouse::Right && self.target.is_some() {
            self.target = Some(w);
        }
        self.moved = Moved::Click;
        ok(match (button, times) {
            (Mouse::Right, _) => "오른쪽 단추를 눌러 달라고 보냈어요.",
            (Mouse::Middle, _) => "가운데 단추를 눌러 달라고 보냈어요.",
            (_, 2) => "두 번 눌러 달라고 보냈어요.",
            _ => "마우스 자리를 눌러 달라고 보냈어요.",
        })
    }

    /// 거기를 눌러도 되는가: 프로그램이 실행되거나(탐색기·받은 파일) 붙여 넣기가 되는 곳(명령 창의 오른쪽 단추)은 거절.
    fn may_mouse(&self, p: &Pointer, button: Mouse, times: u8) -> Result<(), Stop> {
        let typed = is_shell(&p.exe, &p.class) || p.place == Place::Terminal;
        if button != Mouse::Left {
            // 명령 창에서는 오른쪽·가운데 단추가 붙여 넣기일 때가 있다.
            if typed || (is_ide(&p.exe) && p.place == Place::Unknown) {
                return fail(SHELL);
            }
            return Ok(());
        }
        let runs = p.names.iter().any(|n| names_program(n) || opens_file(n));
        let front = self.os.front().map(|w| self.os.class(w.id));
        let dialog = p.class == more::DIALOG || front.as_deref() == Some(more::DIALOG);
        for n in &p.names {
            self.may_name(p.win, &p.exe, dialog, n)?;
        }
        if p.names.is_empty() && self.in_settings(p.win, &p.exe) {
            return fail(RUNS);
        }
        if self.os.is_browser(&p.exe) {
            let front = self.os.address(p.win).unwrap_or_default().to_lowercase();
            let inner = inner_page(&front);
            return if p.place == Place::Unknown || (runs && (p.place != Place::Page || inner)) {
                fail(RUNS)
            } else {
                Ok(())
            };
        }
        if !is_runner(&p.exe) {
            return Ok(());
        }
        let bar = p.class.ends_with("TrayWnd"); // 작업 표시줄은 늘 누르던 프로그램들이다
        let blind = p.names.is_empty() && !bar;
        if p.exe != "explorer.exe" || p.class == "#32770" || runs || blind {
            return fail(RUNS);
        }
        if p.file && (times == 2 || p.one_click) && !opens_quietly(&p.kind) {
            return fail(MAYBE_RUNS);
        }
        Ok(())
    }

    /// 유튜브 영상이 앞에 있고 단축키가 글자로 들어가지 않을 때만 그 창을 준다.
    fn video(&mut self) -> Result<Win, Stop> {
        let w = self.hands()?;
        let os = self.os;
        let watching = || {
            let u = omnibox_url(&os.address(w.id)?)?;
            let path = ["/watch", "/shorts/", "/live/"]
                .iter()
                .any(|p| u.contains(p));
            (words::site_of_url(&u)?.names[0] == "유튜브" && path).then_some(())
        };
        if !os.is_browser(&w.exe) || self.until(self.patience(), watching)?.is_none() {
            return fail(NOT_VIDEO);
        }
        // 페이지를 막 열면 커서가 도구 모음에 있고, 페이지가 아직 커서를 안 받을 때가 있다. 받을 때까지 조금 기다린다.
        if os.place() == Place::Bar {
            self.until(FOCUS_MS.max(self.patience()), || {
                // 그사이 다른 창으로 갔으면 커서를 빼앗지 않는다.
                os.front()
                    .is_some_and(|f| same(&f, &w) && os.focus_page(w.id))
                    .then(|| os.place() == Place::Page)
                    .filter(|b| *b)
            })?;
        }
        if os.place() != Place::Page {
            return fail("영상으로 커서를 옮기지 못해서 하지 않았어요. 영상을 한 번 눌러 주세요.");
        }
        if matches!(os.focus(), Focus::Edit | Focus::Password) {
            return fail("글자 칸에 커서가 있어서 하지 않았어요. 영상을 한 번 눌러 주세요.");
        }
        Ok(w)
    }

    /// 유튜브의 자막 단추: (켜져 있나, 누를 수 있나). 못 찾으면 `None`.
    fn caption_state(&self, w: &Win) -> Option<(Option<bool>, bool)> {
        // 이름은 "자막(c)"·"Subtitles/closed captions keyboard shortcut c"처럼 때마다 다르다. 켜고 끄는 단추인 것을 고른다.
        let all = self.os.items(w.id);
        let named = |i: &&Item| {
            let n = i.name.to_lowercase();
            ["자막", "subtitles", "captions"]
                .iter()
                .any(|x| n.contains(x))
        };
        let on = |i: &Item| self.os.toggled(i.key);
        if let Some(b) = all.iter().filter(named).find(|i| on(i).is_some()) {
            return Some((on(b), b.enabled));
        }
        let b = all.iter().filter(named).find(|i| i.name.contains("(c)"))?;
        Some((None, b.enabled))
    }

    fn caption(&mut self, want: Option<bool>) -> Done {
        let w = self.video()?;
        let before = self.caption_state(&w);
        if before.is_some_and(|b| !b.1) {
            return fail("이 영상에는 켤 자막이 없어요.");
        }
        let was = before.and_then(|b| b.0);
        if want.is_some() && want == was {
            return ok(if want == Some(true) {
                "자막이 이미 켜져 있어요."
            } else {
                "자막이 이미 꺼져 있어요."
            });
        }
        self.press_keys(&w, &[b'C' as u16], 1)?;
        let Some(was) = was else {
            return ok(if want.is_some() {
                "자막이 켜져 있는지 읽지 못해서, 켜고 끄는 키를 한 번 보냈어요."
            } else {
                "자막을 바꿔 달라고 보냈어요."
            });
        };
        let now = self.until(1_500, || {
            self.caption_state(&w).filter(|b| b.0 == Some(!was))
        })?;
        ok(match (now.is_some(), was) {
            (true, false) => "자막을 켰어요.",
            (true, true) => "자막을 껐어요.",
            _ => "자막을 바꿔 달라고 보냈어요.",
        })
    }

    fn speed(&mut self, d: Dir) -> Done {
        let w = self.video()?;
        let (faster, slower) = ([SHIFT, 0xBE], [SHIFT, 0xBC]);
        match d {
            Dir::Up => self.press_keys(&w, &faster, 1)?,
            Dir::Down => self.press_keys(&w, &slower, 1)?,
            // '보통'으로 가는 키는 없다: 가장 느린 0.25배까지 내린 뒤 세 칸(0.5·0.75·1) 올린다.
            _ => {
                self.press_keys(&w, &slower, 16)?;
                self.press_keys(&w, &faster, 3)?;
            }
        }
        ok(match d {
            Dir::Up => "더 빠르게 해 달라고 보냈어요.",
            Dir::Down => "더 느리게 해 달라고 보냈어요.",
            _ => "보통 빠르기로 해 달라고 보냈어요.",
        })
    }

    /// 브라우저 새 창. 새 창이 앞에 나온 것을 봐야 다음 단계를 한다.
    fn new_browser_window(&mut self, private: bool) -> Done {
        let front = self.target.clone().or_else(|| self.os.front());
        let w = if front.is_some_and(|f| self.os.is_browser(&f.exe)) {
            self.hands()?
        } else if self.os.windows().iter().any(|w| self.os.is_browser(&w.exe)) {
            self.browser_window()?
        } else if private {
            return fail("열린 브라우저가 없어요. 브라우저를 먼저 열어 주세요.");
        } else {
            return self.open_site(&words::SITES[0]); // 브라우저를 켜면 그것이 새 창이다
        };
        let old: Vec<u64> = self.os.windows().iter().map(|w| w.id).collect();
        let keys: &[u16] = match (private, w.exe.as_str()) {
            (false, _) => &[CTRL, b'N' as u16],
            (true, "firefox.exe") => &[CTRL, SHIFT, b'P' as u16],
            (true, _) => &[CTRL, SHIFT, b'N' as u16],
        };
        self.press_keys(&w, keys, 1)?;
        let os = self.os;
        let seen = self.until(OPEN_WAIT_MS, || {
            os.front()
                .filter(|f| f.exe == w.exe && !old.contains(&f.id))
        })?;
        self.site = None;
        self.lost = seen.is_none();
        if private && seen.is_none() {
            return fail("비공개 창이 열렸는지 확인하지 못했어요. 노트북을 봐 주세요.");
        }
        self.here = seen.as_ref().map(|w| (w.id, true));
        self.target = seen;
        ok(match (self.lost, private) {
            (false, false) => "새 창을 열었어요.",
            (false, true) => "비공개 창을 열었어요.",
            (true, _) => "새 창을 열어 달라고 보냈어요.",
        })
    }

    /// 방금 연 새 창의 주소창에 적어서 연다(비공개 창에서 이어 말한 주소가 보통 창에 열리지 않게).
    fn go_here(&mut self, tab: bool, url: &str, host: Option<&str>, did: &str, sent: &str) -> Done {
        let w = self.hands()?;
        let os = self.os;
        if tab {
            self.press_keys(&w, &[CTRL, b'T' as u16], 1)?;
            self.pause(300)?;
        }
        self.press_keys(&w, &[CTRL, b'L' as u16], 1)?;
        if self
            .until(FOCUS_MS, || (os.place() == Place::Bar).then_some(()))?
            .is_none()
        {
            return fail("새 창의 주소창을 찾지 못했어요.");
        }
        self.on(&w)?;
        if !os.type_text(url) {
            return fail("주소를 적지 못했어요.");
        }
        self.press_keys(&w, &[DELETE], 1)?; // 브라우저가 뒤에 저절로 붙인 글을 지운다
        self.may_push(&w, false)?;
        self.press_keys(&w, &[ENTER], 1)?;
        self.loading_until = os.now_ms() + OPEN_WAIT_MS;
        let want = host.map(|h| h.trim_start_matches("www.").to_string());
        let begin = &w.title;
        let came = self.until(OPEN_WAIT_MS, || {
            let f = os.front().filter(|f| same(f, &w) && f.title != *begin)?;
            let x = validate_url(&omnibox_url(&os.address(f.id)?)?).ok()?.host;
            let h = want.as_ref()?;
            (x == *h || x.ends_with(&format!(".{h}"))).then_some(())
        })?;
        ok(if came.is_some() { did } else { sent })
    }

    /// 파워포인트의 슬라이드쇼 창인가(발표자 화면도).
    fn showing(&self, w: &Win) -> bool {
        is_slides(&w.exe)
            && ["screenclass", "podiumparent"]
                .contains(&self.os.class(w.id).to_lowercase().as_str())
    }

    fn slide(&mut self, start: bool) -> Done {
        let w = self.hands()?;
        if !is_slides(&w.exe) {
            return fail("파워포인트가 앞에 있을 때만 할 수 있어요.");
        }
        let os = self.os;
        let show = |me: &Self| {
            let mut all = os.windows();
            all.extend(os.front());
            all.into_iter().find(|x| me.showing(x))
        };
        let now = show(self);
        if start {
            if now.is_some() {
                return ok("이미 슬라이드쇼를 하고 있어요.");
            }
            self.press_keys(&w, &[0x74], 1)?;
            let seen = self.until(OPEN_WAIT_MS, || os.front().filter(|f| self.showing(f)))?;
            self.moved = Moved::Click;
            if let Some(f) = seen {
                self.target = Some(f);
                return ok("슬라이드쇼를 시작했어요.");
            }
            return ok("슬라이드쇼를 시작해 달라고 보냈어요.");
        }
        let Some(s) = now else {
            return fail("슬라이드쇼를 하고 있지 않아요.");
        };
        if !same(&s, &w) {
            self.bring(s.id)?;
        }
        self.press_keys(&s, &[ESC], 1)?;
        self.moved = Moved::Click;
        let gone = self.until(2_000, || show(self).is_none().then_some(()))?;
        ok(if gone.is_some() {
            "슬라이드쇼를 끝냈어요."
        } else {
            "슬라이드쇼를 끝내 달라고 보냈어요."
        })
    }

    fn fullscreen(&mut self) -> Done {
        let w = self.hands()?;
        if std::mem::take(&mut self.video_next) {
            return self.video_full(&w);
        }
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
            self.press_keys(&w, &[b'F' as u16], 1)?;
        } else {
            self.press_keys(&w, &[0x7A], 1)?;
        }
        ok("전체 화면으로 보냈어요.")
    }

    /// 방금 누른 유튜브 영상이 뜨기를 기다려 영상만 크게 한다. 커진 것을 화면으로 확인한다.
    fn video_full(&mut self, w: &Win) -> Done {
        let os = self.os;
        let up = || {
            omnibox_url(&os.address(w.id)?)?
                .contains("/watch")
                .then_some(())
        };
        if self.until(LOAD_MS, up)?.is_none() {
            return fail("영상 화면이 뜨지 않아서 전체 화면을 하지 않았어요.");
        }
        let w = self.video()?;
        let full = || os.fills_screen(w.id);
        let before = full();
        if before == Some(true) {
            return ok("이미 전체 화면이에요.");
        }
        // 막 뜬 플레이어는 키를 안 받을 때가 있다: 안 커졌으면 다시 누른다.
        for _ in 0..4 {
            self.press_keys(&w, &[b'F' as u16], 1)?;
            if before.is_none() {
                return ok("전체 화면으로 보냈어요.");
            }
            if self
                .until(2_000, || full().filter(|f| *f).map(|_| ()))?
                .is_some()
            {
                return ok("전체 화면으로 했어요.");
            }
        }
        fail("영상은 틀었지만 전체 화면이 되지 않았어요.")
    }

    // ── 창 ──

    fn window(&mut self, s: Option<&str>) -> Result<Win, Stop> {
        match s {
            Some(s) => self.window_named(s),
            None if self.lost => fail(NOT_READY),
            // 앞 단계가 연 창이 있으면 그 창.
            None => {
                let all = self.os.windows();
                let t = self.target.as_ref();
                let t = t.and_then(|t| all.into_iter().find(|w| same(w, t)));
                t.or_else(|| self.os.front())
                    .map_or_else(|| fail(NO_FRONT), Ok)
            }
        }
    }

    fn window_named(&mut self, s: &str) -> Result<Win, Stop> {
        let mut wins = self.os.windows();
        // "인터넷 창"·"브라우저 창"은 어느 브라우저든 가장 최근 것.
        if ["인터넷", "브라우저", "인터넷브라우저", "웹브라우저"].contains(&words::norm(s).as_str())
        {
            return match wins.iter().position(|w| self.os.is_browser(&w.exe)) {
                Some(i) => Ok(wins.swap_remove(i)),
                None => fail("열려 있는 브라우저 창이 없어요."),
            };
        }
        // 프로그램 이름이면 그 프로그램의 가장 최근 창.
        if let Some(i) = words::exe_named(s).and_then(|e| wins.iter().position(|w| w.exe == e)) {
            return Ok(wins.swap_remove(i));
        }
        // 브라우저 제목 끝의 프로그램 이름은 빼고 견준다("구글 창"이 아무 'Google Chrome' 창이나 고르지 않게).
        let titles: Vec<&str> = wins
            .iter()
            .map(|w| {
                if self.os.is_browser(&w.exe) {
                    page_title(&w.title)
                } else {
                    &w.title
                }
            })
            .collect();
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

    /// 마우스 커서를 누를 자리로 눈에 보이게 옮긴다(자리를 모르면 그대로 둔다).
    fn glide(&self, key: u64) -> Result<(), Stop> {
        match self.os.spot(key) {
            Some(to) => self.glide_to(to),
            None => Ok(()),
        }
    }

    fn glide_to(&self, to: (i32, i32)) -> Result<(), Stop> {
        let os = self.os;
        let Some(from) = os.cursor_at() else {
            os.cursor_to(to.0, to.1);
            return Ok(());
        };
        let begin = os.now_ms();
        let all = i64::try_from(GLIDE_MS).unwrap_or(1);
        loop {
            let t = i64::try_from(os.now_ms().saturating_sub(begin).min(GLIDE_MS)).unwrap_or(all);
            // 천천히 떠나 천천히 닿는다.
            let at = |a: i32, b: i32| {
                let way = i64::from(b - a) * t * t * (3 * all - 2 * t) / (all * all * all);
                a + i32::try_from(way).unwrap_or(0)
            };
            os.cursor_to(at(from.0, to.0), at(from.1, to.1));
            if t >= all {
                break;
            }
            self.pause(GLIDE_STEP_MS)?;
        }
        self.pause(GLIDE_REST_MS)
    }

    /// 커서를 옮긴 뒤 누른다.
    fn press_shown(&self, key: u64) -> Result<Acted, Stop> {
        self.glide(key)?;
        Ok(self.os.press(key))
    }

    fn youtube(&self, w: &Win) -> bool {
        self.os.is_browser(&w.exe)
            && self
                .os
                .address(w.id)
                .and_then(|a| omnibox_url(&a))
                .and_then(|u| words::site_of_url(&u))
                .is_some_and(|s| s.names[0] == "유튜브")
    }

    /// 앞에서 n개까지의 검색 결과(광고를 빼고, 유튜브 검색 화면에서는 영상만).
    fn results(&self, w: &Win, links: &[Item], n: usize) -> Vec<usize> {
        let videos = self
            .os
            .address(w.id)
            .is_some_and(|a| a.contains("youtube.com/results"));
        main_links(links)
            .into_iter()
            .filter(|i| {
                self.os.link_info(links[*i].key).is_none_or(|(url, tags)| {
                    !is_ad(&url, &tags) && (!videos || url.is_empty() || url.contains("/watch?"))
                })
            })
            .take(n)
            .collect()
    }

    /// 바탕화면 아이콘·작업 표시줄(시작 등). 앞에 앱 창이 없을 때만 온다. 누르는 것만 하고 글쇠·닫기는 보내지 않는다.
    fn click_shell(&mut self, ids: &[u64], s: &str) -> Done {
        self.check()?;
        let os = self.os;
        let mut all = dedupe(os.shell_items(ids));
        all.retain(|i| i.visible && i.enabled);
        let names: Vec<&str> = all.iter().map(|i| i.name.as_str()).collect();
        let hit = match words::pick_button(s, &names) {
            Pick::One(i) => &all[i],
            Pick::Many(_) => {
                return fail(
                    "바탕화면·작업 표시줄에 비슷한 것이 여럿이에요. 이름을 끝까지 말해 주세요.",
                )
            }
            Pick::None => return fail("바탕화면·작업 표시줄에서 그 이름을 찾지 못했어요."),
        };
        if see::risky(&hit.name) {
            return fail(
                "지우거나 끄는 뜻이라 여기서는 누르지 않아요. 노트북에서 직접 눌러 주세요.",
            );
        }
        self.glide(hit.key)?;
        self.check()?;
        let r = os.shell_press(hit.key);
        self.moved = Moved::Click;
        self.acted(r, "눌렀어요.", "눌러 달라고 보냈어요.", "누르지 못했어요.")
    }

    fn click(&mut self, s: &str, at: Option<Spot>) -> Done {
        if self.target.is_none() && self.os.front().is_none() && self.os.gate() != Gate::Own {
            let ids = self.os.shell_windows();
            if !ids.is_empty() {
                return self.click_shell(&ids, s);
            }
        }
        let w = self.hands()?;
        let os = self.os;
        let mut faded = false;
        // 이 일에서 옮겨 간 화면이면 다 뜬 뒤에 누른다.
        let loading = self.loading_until != 0;
        let mut seen_before = None;
        let wait = self.patience() + if loading { SETTLE_MS } else { 0 };
        let found = self.until(wait, || {
            faded = false;
            // 화면에 보이는 것을 먼저, 없으면 화면 밖에 있는 것.
            let all = dedupe(os.items(w.id));
            let (seen, hidden): (Vec<Item>, Vec<Item>) = all.into_iter().partition(|i| i.visible);
            [seen, hidden]
                .into_iter()
                .find_map(|v| {
                    let names: Vec<&str> = v.iter().map(|i| i.name.as_str()).collect();
                    let mut hit: Vec<Item> = match words::pick_button(s, &names) {
                        Pick::One(i) => vec![v[i].clone()],
                        Pick::Many(m) => m.iter().map(|i| v[*i].clone()).collect(),
                        Pick::None => return None,
                    };
                    // 말한 단추가 흐리게 있으면 비슷한 이름의 다른 단추를 대신 누르지 않는다.
                    hit.retain(|i| i.enabled);
                    faded |= hit.is_empty();
                    (!hit.is_empty()).then_some(hit)
                })
                .filter(|hit| {
                    let names = hit.iter().map(|i| i.name.clone()).collect();
                    !loading || settled(&mut seen_before, names, os.now_ms())
                })
        })?;
        // 말한 자리가 있으면 그쪽 것만.
        let area = at.and_then(|at| Some((at, os.window_rect(w.id)?)));
        let found = found.map(|mut hit| {
            let mut aside = false;
            if let Some((at, area)) = area {
                if hit.iter().any(|i| at.holds(i.rect, area)) {
                    hit.retain(|i| at.holds(i.rect, area));
                } else {
                    aside = true;
                }
            }
            (hit, aside)
        });
        // 눈에 보이는 것을 이름으로 못 찾았으면 화면 글자에서 찾는다.
        // 브라우저의 도구 모음에서 비슷한 이름만 걸린 것은 페이지에 보이는 꼭 같은 글자에 양보한다.
        let browser = os.is_browser(&w.exe);
        let toolbar =
            |i: &Item| browser && words::norm(&i.name) != words::norm(s) && !os.in_page(i.key);
        let shown = found
            .as_ref()
            .is_some_and(|(hit, aside)| !aside && hit.iter().any(|i| i.visible && !toolbar(i)));
        if !shown && !(found.is_none() && faded) {
            if let Some(msg) = self.click_seen(&w, s, at, found.is_some())? {
                return Ok(msg);
            }
        }
        match found.as_ref().map(|(hit, aside)| (hit.as_slice(), *aside)) {
            None if faded => fail("그 버튼은 지금 흐리게 되어 있어서 누를 수 없어요."),
            None => fail("그 글자의 버튼이나 링크를 찾지 못했어요."),
            Some(([one], false)) if !see::risky(&one.name) => {
                self.press_item(&w, one.key, &one.name)
            }
            Some((many, _)) => {
                // 어차피 못 누르는 것은 묻지 않고 까닭을 말한다.
                if let [one] = many {
                    let dialog = self.os.class(w.id) == more::DIALOG;
                    self.may_name(w.id, &w.exe, dialog, &one.name)?;
                }
                let msg = match many {
                    [one] if see::risky(&one.name) => see::ASK_RISKY,
                    [_] => "말한 쪽에는 없어요. 다른 쪽에 있는 것이 맞으면 1번이라고 말해 주세요.",
                    _ => "비슷한 것이 여럿이에요. 몇 번째인지 말해 주세요.",
                };
                let rects: Vec<R> = many.iter().map(|i| i.rect).take(MAX_CHOICES).collect();
                let list = many
                    .iter()
                    .map(|i| (i.name.clone(), Target::Item(i.key, i.name.clone())))
                    .collect();
                self.number(&w, &rects);
                self.ask(Some(w.id), list, msg)
            }
        }
    }

    fn press_item(&mut self, w: &Win, key: u64, name: &str) -> Done {
        // 찾는 사이에 다른 창이 앞에 왔으면 누르지 않는다.
        if self.hands()?.id != w.id {
            return fail("앞 창이 바뀌어서 누르지 않았어요. 다시 말해 주세요.");
        }
        self.may_press(w, key, name)?;
        self.on(w)?;
        let video = self.youtube(w)
            && self
                .os
                .link_info(key)
                .is_some_and(|(u, _)| u.contains("/watch?"));
        self.glide(key)?;
        // 커서가 가는 사이에 다른 창이 앞에 왔으면 누르지 않는다.
        self.on(w)?;
        let before = self.before_press(Some(key), name);
        let r = self.os.press(key);
        self.video_next = video;
        self.moved = Moved::Click;
        if r != Acted::Failed && !self.last {
            if self.changed(w, 1_500)? {
                self.site = None;
                self.loading_until = self.os.now_ms() + OPEN_WAIT_MS;
            }
            self.check()?;
        }
        if r != Acted::Failed && self.unchanged(w, before)? {
            return ok(flow::NOT_PRESSED);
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
                Target::Item(key, name) => {
                    let w = self.hands()?;
                    if Some(w.id) != c.front {
                        return fail("앞 창이 바뀌어서 누르지 않았어요. 다시 말해 주세요.");
                    }
                    self.press_item(&w, key, &name)
                }
                Target::Seen(name, key, rect) => {
                    let w = self.hands()?;
                    if Some(w.id) != c.front {
                        return fail("앞 창이 바뀌어서 누르지 않았어요. 다시 말해 주세요.");
                    }
                    self.press_seen(&w, &name, &key, rect)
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
                Target::Mark(n) => self.mark(n),
                Target::Close { win, tab, save } => self.close_kept(win, tab, save),
                Target::Anyway(op) => {
                    // 묻고 받은 대답이다: 이 일에서는 다시 묻지 않는다.
                    let kept = std::mem::take(&mut *lock(self.important));
                    let r = self.step(&op);
                    *lock(self.important) = kept;
                    r
                }
                Target::Erase(win, op) => {
                    if self.hands()?.id != win {
                        return fail("앞 창이 바뀌어서 하지 않았어요. 다시 말해 주세요.");
                    }
                    let kept = std::mem::take(&mut *lock(self.important));
                    let r = self.step(&op);
                    *lock(self.important) = kept;
                    r
                }
                Target::Send(p) => self.send_now(&p),
                Target::Never => ok("그대로 뒀어요."),
            };
        }
        // 고를 목록이 없으면 웹 페이지의 n번째 큰 링크(검색 결과).
        let w = self.hands()?;
        if !self.os.is_browser(&w.exe) {
            return fail("몇 번째인지 고를 목록이 없어요.");
        }
        let os = self.os;
        let loading = self.loading_until != 0;
        let wait = if loading { LOAD_MS } else { self.patience() };
        let mut seen_before = None;
        let key = self.until(wait, || {
            let links = os.page_links(w.id);
            let found = self.results(&w, &links, n);
            let pick = found.get(n - 1)?;
            // 늦게 끼어드는 것이 있을 수 있다: 앞의 n개가 그대로일 때까지 기다린다.
            let names = found.iter().map(|i| links[*i].name.clone()).collect();
            (!loading || settled(&mut seen_before, names, os.now_ms()))
                .then(|| (links[*pick].key, links[*pick].name.clone()))
        })?;
        match key {
            Some((k, name)) => self.press_item(&w, k, &name),
            None => fail("이 화면에서는 몇 번째 결과인지 알 수 없어요. 제목을 말해 주세요."),
        }
    }

    /// 커서 자리에 적는다. 글자 칸이 확실할 때만 적고, 적는 동안 앞 창이 바뀌면 멈춘다.
    fn write(&mut self, w: &Win, s: &str) -> Result<(), Stop> {
        const SECRET: &str = "비밀번호 칸에는 말로 적지 않아요. 노트북에서 직접 적어 주세요.";
        self.may_write(w)?;
        let os = self.os;
        let boxed = || Some(os.focus()).filter(|f| matches!(f, Focus::Edit | Focus::Password));
        match self.until(FOCUS_MS, boxed)? {
            Some(Focus::Password) => return fail(SECRET),
            None if !is_writer(&w.exe) => return fail(NO_BOX),
            _ => {}
        }
        let chars: Vec<char> = s.chars().collect();
        for (i, part) in chars.chunks(40).enumerate() {
            if i > 0 {
                self.pause(20)?;
            }
            if self.hands()?.id != w.id {
                return fail(MOVED);
            }
            // 다른 창이 끼었다 돌아왔거나 커서가 옮겨 갔을 수 있어 매번 다시 본다.
            self.may_write(w)?;
            if os.focus() == Focus::Password {
                return fail(SECRET);
            }
            self.on(w)?;
            if !os.type_text(&part.iter().collect::<String>()) {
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
