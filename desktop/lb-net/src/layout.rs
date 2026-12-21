//! 폰에서 그린 칸대로 노트북 창을 배치하는 "화면 나누기"(규격 2.9, 메시지 0x0603~0x0607). Windows 노트북만 동작한다.
//!
//! 폰이 `LAYOUT_LIST_REQUEST`로 열린 창 목록을 받고, 그린 칸(0~10000 정규화)과 칸마다 넣을 창을 `LAYOUT_APPLY`로 보낸다.
//! 노트북은 칸을 픽셀로 바꿔 창을 옮기고(`LAYOUT_RESULT`), 적용 전 창 상태를 최근 5개만 메모리에 두었다가 `LAYOUT_UNDO`로 되돌린다.
//!
//! 안전 규칙: 화면 허용 스위치("폰이 화면 보기·조작 허용")가 꺼져 있으면 거절, 내 등록 기기만(`FrameHandler`가 보장),
//! 칸 최대 12개·좌표 범위 검사, 분당 30회 제한, 직전 목록에 없던 창 번호는 거절(임의 창 조작 방지), 창 제목은 로그에 남기지 않는다.
//! OS 호출은 [`LayoutBackend`]로 분리해 시험한다(Windows 구현은 `src-tauri`가 `lb-os`로 만든다).
use crate::link::FrameHandler;
use crate::screen_source::Sink;
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet, VecDeque};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

/// 한 번에 나눌 수 있는 칸 수.
pub const MAX_SLOTS: usize = 12;
/// 분당 요청 상한.
pub const MAX_PER_MIN: usize = 30;
/// 되돌리기 정보를 두는 개수.
pub const MAX_UNDO: usize = 5;
/// 목록에 싣는 창 수의 상한.
pub const MAX_WINDOWS: usize = 60;
/// 칸의 최소 크기(픽셀). 이보다 작은 칸은 이 크기로 키운다.
pub const MIN_W: i32 = 240;
pub const MIN_H: i32 = 160;
/// 칸끼리 겹침을 허용하는 오차(정규화 단위, 0.3%).
const OVERLAP_TOL: i32 = 30;
/// 직전 목록을 믿는 시간.
const KNOWN_TTL: Duration = Duration::from_secs(10 * 60);

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

/// 화면 좌표(픽셀).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct PxRect {
    pub left: i32,
    pub top: i32,
    pub right: i32,
    pub bottom: i32,
}

impl PxRect {
    pub fn width(&self) -> i32 {
        self.right - self.left
    }
    pub fn height(&self) -> i32 {
        self.bottom - self.top
    }
}

/// 열린 창 하나.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct WinEntry {
    pub id: u64,
    pub title: String,
    pub exe: String,
    pub minimized: bool,
    /// 창의 화면 위치(가상 데스크톱 픽셀). 모르면 `None`(목록에 `rect`를 싣지 않는다).
    pub rect: Option<PxRect>,
    /// 관리자 권한 창인가. 실제로 읽어 알아낸 경우만 `Some`(모르면 `None`: 목록에 `elevated` 를 싣지 않는다 — 거짓으로 알리지 않는다).
    pub elevated: Option<bool>,
}

/// 폰이 닫지 못하게 막는 창인가(목록에 `closable:false` 로 표시하고 `close` 도 거절한다).
/// LinkBridge 자신·바탕화면·작업 표시줄은 목록에서 이미 빠져 있고, 여기서는 작업 관리자·프로세스 도구·보안 도구를 막는다.
/// 실행 파일 이름(소문자) 또는 창 제목(윈도 보안 앱은 `applicationframehost.exe` 안에서 떠서 제목으로 본다)으로 알아본다.
pub fn close_protected(exe: &str, title: &str) -> bool {
    const EXES: &[&str] = &[
        "taskmgr.exe",
        "procexp.exe",
        "procexp64.exe",
        "procmon.exe",
        "procmon64.exe",
        "securityhealthui.exe",
        "sechealthui.exe",
        "securityhealthsystray.exe",
        "msascui.exe",
        "windowsdefender.exe",
        "mbam.exe",
        "avastui.exe",
        "avgui.exe",
    ];
    const TITLES: &[&str] = &[
        "task manager",
        "작업 관리자",
        "windows security",
        "windows 보안",
    ];
    let exe = exe.to_ascii_lowercase();
    if EXES.contains(&exe.as_str()) {
        return true;
    }
    // 브라우저는 실행 파일 이름으로만 판단한다: 탭 제목이 "Windows Security - …" 로 시작해도(문서·검색 결과) 보호 창이 아니다.
    const BROWSERS: &[&str] = &[
        "chrome.exe",
        "msedge.exe",
        "firefox.exe",
        "brave.exe",
        "opera.exe",
        "vivaldi.exe",
        "iexplore.exe",
        "whale.exe",
        "chromium.exe",
    ];
    if BROWSERS.contains(&exe.as_str()) {
        return false;
    }
    let t = title.trim().to_lowercase();
    // 제목이 정확히 그 이름이거나 "<이름> - …" 꼴일 때만(제목 일부에 우연히 들어간 글자로 막지 않는다)
    TITLES.iter().any(|n| {
        t == *n
            || t.strip_prefix(n)
                .is_some_and(|r| r.starts_with(" -") || r.starts_with(" –") || r.starts_with(" ("))
    })
}

/// 모니터 하나(작업 영역).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct MonEntry {
    pub work: PxRect,
    pub primary: bool,
}

/// 되돌리기용 창 상태(OS가 해석하는 불투명한 숫자 열).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Saved(pub Vec<i64>);

/// 창·모니터 조회와 배치. 시험에서는 가짜.
pub trait LayoutBackend: Send + Sync {
    /// 이 OS에서 되는가(Windows만 참).
    fn supported(&self) -> bool;
    /// 모니터 목록(주 모니터가 맨 앞).
    fn monitors(&self) -> Vec<MonEntry>;
    /// 열린 창(위에 있는 것부터).
    fn windows(&self) -> Vec<WinEntry>;
    /// 창 상태 저장(되돌리기용). 없는 창이면 `None`.
    fn save(&self, id: u64) -> Option<Saved>;
    /// 창을 `r`에 맞춘다(최소화·최대화면 복원 후). 실패하면 `false`.
    fn place(&self, id: u64, r: PxRect) -> bool;
    /// 창을 최소화한다.
    fn minimize(&self, id: u64) -> bool;
    /// 저장해 둔 상태로 되돌린다.
    fn restore(&self, id: u64, s: &Saved) -> bool;
    /// 창을 맨 앞으로 가져온다(최소화돼 있으면 복원). 못 하면 `false`. 기본은 못 한다.
    /// 폰이 보고 있는(화면 보기·마우스가 쓰는) 모니터의 전체 영역. 창 위치를 폰 화면 좌표로 바꾸는 데 쓴다. 모르면 `None`.
    fn screen(&self) -> Option<PxRect> {
        None
    }
    /// 창을 "닫아 달라"고 정중히 요청한다(WM_CLOSE: 저장 안 한 내용이 있으면 프로그램이 직접 묻는다). 못 하면 `false`.
    fn close(&self, _id: u64) -> bool {
        false
    }
    fn focus(&self, _id: u64) -> bool {
        false
    }
}

// ───────────────────────── 순수 로직 ─────────────────────────

/// 폰이 보낸 칸 하나(0~10000 정규화).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Slot {
    pub x: i32,
    pub y: i32,
    pub w: i32,
    pub h: i32,
    pub window_id: Option<u64>,
}

/// 두 칸이 오차(`tol`)를 넘어 겹치는가.
pub fn overlaps(a: &Slot, b: &Slot, tol: i32) -> bool {
    let ox = (a.x + a.w).min(b.x + b.w) - a.x.max(b.x);
    let oy = (a.y + a.h).min(b.y + b.h) - a.y.max(b.y);
    ox > tol && oy > tol
}

/// 창 번호 문자열(10진수)을 읽는다.
fn parse_id(v: &Value) -> Option<u64> {
    match v {
        Value::String(s)
            if !s.is_empty() && s.len() <= 20 && s.bytes().all(|b| b.is_ascii_digit()) =>
        {
            s.parse().ok()
        }
        Value::Number(n) => n.as_u64(),
        _ => None,
    }
}

/// `slots` 배열을 검사해 읽는다. 오류는 규격 2.9의 `error` 코드 문자열.
pub fn parse_slots(v: &Value) -> Result<Vec<Slot>, &'static str> {
    let arr = v.as_array().ok_or("invalid")?;
    if arr.is_empty() {
        return Err("invalid");
    }
    if arr.len() > MAX_SLOTS {
        return Err("too_many_slots");
    }
    let mut out: Vec<Slot> = Vec::with_capacity(arr.len());
    let mut used: HashSet<u64> = HashSet::new();
    for s in arr {
        let n = |k: &str| s.get(k).and_then(Value::as_i64);
        let (Some(x), Some(y), Some(w), Some(h)) = (n("x"), n("y"), n("w"), n("h")) else {
            return Err("invalid");
        };
        if x < 0 || y < 0 || w <= 0 || h <= 0 || x > 10_000 - w || y > 10_000 - h {
            return Err("out_of_range");
        }
        let window_id = match s.get("window_id") {
            None | Some(Value::Null) => None,
            Some(v) => Some(parse_id(v).ok_or("invalid")?),
        };
        if let Some(id) = window_id {
            if !used.insert(id) {
                return Err("duplicate_window");
            }
        }
        out.push(Slot {
            x: x as i32,
            y: y as i32,
            w: w as i32,
            h: h as i32,
            window_id,
        });
    }
    for i in 0..out.len() {
        for j in (i + 1)..out.len() {
            if overlaps(&out[i], &out[j], OVERLAP_TOL) {
                return Err("overlap");
            }
        }
    }
    Ok(out)
}

fn edge(base: i32, size: i32, norm: i32) -> i32 {
    // 반올림으로 이웃 칸의 경계가 같은 픽셀에 떨어지게 한다.
    base + ((size as i64 * norm as i64 + 5_000) / 10_000) as i32
}

/// 정규화 칸을 모니터 작업 영역 안의 픽셀 칸으로 바꾼다. 너무 작으면 최소 크기로 키우고(작업 영역 안에 유지) `true`를 함께 돌려준다.
pub fn to_pixels(s: &Slot, work: PxRect) -> (PxRect, bool) {
    let (ww, wh) = (work.width().max(1), work.height().max(1));
    let mut r = PxRect {
        left: edge(work.left, ww, s.x),
        top: edge(work.top, wh, s.y),
        right: edge(work.left, ww, s.x + s.w),
        bottom: edge(work.top, wh, s.y + s.h),
    };
    let mut adjusted = false;
    let (min_w, min_h) = (MIN_W.min(ww), MIN_H.min(wh));
    if r.width() < min_w {
        adjusted = true;
        r.right = (r.left + min_w).min(work.right);
        r.left = r.right - min_w;
    }
    if r.height() < min_h {
        adjusted = true;
        r.bottom = (r.top + min_h).min(work.bottom);
        r.top = r.bottom - min_h;
    }
    (r, adjusted)
}

/// 되돌리기 정보 하나: 적용 전 창 상태.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct UndoEntry {
    pub id: String,
    pub windows: Vec<(u64, Saved)>,
}

/// 최근 [`MAX_UNDO`]개만 두는 되돌리기 보관함.
#[derive(Default)]
pub struct UndoStack {
    items: VecDeque<UndoEntry>,
}

impl UndoStack {
    pub fn push(&mut self, e: UndoEntry) {
        self.items.push_back(e);
        while self.items.len() > MAX_UNDO {
            self.items.pop_front();
        }
    }
    /// 번호로 꺼낸다(한 번 꺼내면 없어진다).
    pub fn take(&mut self, id: &str) -> Option<UndoEntry> {
        let pos = self.items.iter().position(|e| e.id == id)?;
        self.items.remove(pos)
    }
    pub fn len(&self) -> usize {
        self.items.len()
    }
    pub fn is_empty(&self) -> bool {
        self.items.is_empty()
    }
}

/// 분당 요청 수 제한.
#[derive(Default)]
struct Limiter {
    recent: VecDeque<Instant>,
}

impl Limiter {
    fn allow(&mut self, now: Instant) -> bool {
        while self
            .recent
            .front()
            .is_some_and(|t| now.duration_since(*t) > Duration::from_secs(60))
        {
            self.recent.pop_front();
        }
        if self.recent.len() >= MAX_PER_MIN {
            return false;
        }
        self.recent.push_back(now);
        true
    }
}

// ───────────────────────── 서비스 ─────────────────────────

struct Known {
    ids: HashSet<u64>,
    at: Instant,
}

pub struct LayoutService {
    backend: Arc<dyn LayoutBackend>,
    sink: Arc<dyn Sink>,
    /// 화면 허용 스위치(폰이 화면 보기·조작 허용). 켜져 있으면 `true`.
    allowed: Arc<dyn Fn() -> bool + Send + Sync>,
    limiter: Mutex<Limiter>,
    /// 기기별로 직전에 보낸 목록의 창 번호.
    known: Mutex<HashMap<String, Known>>,
    undo: Mutex<UndoStack>,
    busy: AtomicBool,
    seq: AtomicU64,
    /// 시험에서 적용을 같은 스레드에서 끝내게 한다.
    inline: bool,
}

fn req_id(v: &Value) -> String {
    v.get("request_id")
        .and_then(Value::as_str)
        .map(|s| s.chars().take(64).collect())
        .unwrap_or_default()
}

impl LayoutService {
    pub fn new(
        backend: Arc<dyn LayoutBackend>,
        sink: Arc<dyn Sink>,
        allowed: Arc<dyn Fn() -> bool + Send + Sync>,
    ) -> Arc<Self> {
        Self::build(backend, sink, allowed, false)
    }

    fn build(
        backend: Arc<dyn LayoutBackend>,
        sink: Arc<dyn Sink>,
        allowed: Arc<dyn Fn() -> bool + Send + Sync>,
        inline: bool,
    ) -> Arc<Self> {
        Arc::new(LayoutService {
            backend,
            sink,
            allowed,
            limiter: Mutex::new(Limiter::default()),
            known: Mutex::new(HashMap::new()),
            undo: Mutex::new(UndoStack::default()),
            busy: AtomicBool::new(false),
            seq: AtomicU64::new(0),
            inline,
        })
    }

    /// 되돌리기 보관 개수(시험·진단용).
    pub fn undo_len(&self) -> usize {
        lock(&self.undo).len()
    }

    fn send(&self, device: &str, t: MsgType, body: Value) {
        self.sink.send_ctl(device, t, Message::Other(t, body));
    }

    fn fail(&self, device: &str, t: MsgType, rid: &str, error: &str) {
        self.send(
            device,
            t,
            json!({"request_id": rid, "ok": false, "error": error}),
        );
    }

    /// 공통 검사. 통과하면 `true`, 아니면 오류 응답을 보내고 `false`.
    fn gate(&self, device: &str, reply: MsgType, rid: &str) -> bool {
        if !self.backend.supported() {
            self.fail(device, reply, rid, "unsupported");
            return false;
        }
        if !(self.allowed)() {
            self.fail(device, reply, rid, "disabled");
            return false;
        }
        if !lock(&self.limiter).allow(Instant::now()) {
            self.fail(device, reply, rid, "rate_limited");
            return false;
        }
        true
    }

    fn handle_list(&self, device: &str, v: &Value) {
        let rid = req_id(v);
        if !self.gate(device, MsgType::LayoutList, &rid) {
            return;
        }
        let mons = self.backend.monitors();
        let mut wins = self.backend.windows();
        let truncated = wins.len() > MAX_WINDOWS;
        wins.truncate(MAX_WINDOWS);
        {
            let mut k = lock(&self.known);
            k.insert(
                device.to_ascii_lowercase(),
                Known {
                    ids: wins.iter().map(|w| w.id).collect(),
                    at: Instant::now(),
                },
            );
        }
        let monitors: Vec<Value> = mons
            .iter()
            .enumerate()
            .map(|(i, m)| {
                json!({"index": i, "primary": m.primary, "w": m.work.width(), "h": m.work.height(),
                       "x": m.work.left, "y": m.work.top})
            })
            .collect();
        let windows: Vec<Value> = wins
            .iter()
            .map(|w| {
                let mut o = json!({"id": w.id.to_string(), "title": w.title, "exe": w.exe, "minimized": w.minimized});
                if let Some(r) = w.rect {
                    o["rect"] = json!([r.left, r.top, r.right, r.bottom]);
                }
                // 선택 필드(옛 폰은 무시): 읽어 알아낸 경우만 싣는다 / 닫기를 막는 창만 `closable:false`
                if let Some(e) = w.elevated {
                    o["elevated"] = e.into();
                }
                if close_protected(&w.exe, &w.title) {
                    o["closable"] = false.into();
                }
                o
            })
            .collect();
        let mut reply = json!({"request_id": rid, "ok": true, "monitors": monitors, "windows": windows, "truncated": truncated});
        if let Some(s) = self.backend.screen() {
            reply["screen"] = json!([s.left, s.top, s.right, s.bottom]);
        }
        self.send(device, MsgType::LayoutList, reply);
    }

    fn handle_window_action(&self, device: &str, v: &Value, rid: &str, act: &str) {
        if act != "focus" && act != "minimize" && act != "close" {
            return self.fail(device, MsgType::LayoutResult, rid, "invalid");
        }
        let Some(id) = v.get("window_id").and_then(parse_id) else {
            return self.fail(device, MsgType::LayoutResult, rid, "invalid");
        };
        let known_ok = {
            let k = lock(&self.known);
            matches!(k.get(&device.to_ascii_lowercase()), Some(k) if k.at.elapsed() <= KNOWN_TTL && k.ids.contains(&id))
        };
        if !known_ok {
            return self.fail(device, MsgType::LayoutResult, rid, "list_first");
        }
        // 닫기는 지금 그 창이 보호 대상(작업 관리자·보안 도구)이면 거절한다(목록을 받은 뒤 제목이 바뀌었어도 지금 값으로 본다).
        let mut blocked = false;
        if act == "close" {
            blocked = self
                .backend
                .windows()
                .iter()
                .any(|w| w.id == id && close_protected(&w.exe, &w.title));
        }
        let done = !blocked
            && match act {
                "focus" => self.backend.focus(id),
                "close" => self.backend.close(id),
                _ => self.backend.minimize(id),
            };
        let item_status = if done { "placed" } else { "failed" };
        let mut item = json!({"slot": 0, "window_id": id.to_string(), "status": item_status});
        if blocked {
            item["reason"] = "protected".into();
        }
        let mut reply = json!({"request_id": rid, "ok": true, "kind": "window", "action": act,
                   "placed": if done {1} else {0},
                   "items": [item],
                   "adjusted": [], "minimized": [], "minimize_failed": 0});
        if act == "close" && done {
            // 닫아 달라고 "요청만" 보냈다: 저장 확인 등으로 안 닫힐 수 있으니 폰은 잠시 뒤 목록을 다시 불러 확인한다.
            reply["requested"] = true.into();
        }
        self.send(device, MsgType::LayoutResult, reply);
    }

    fn handle_apply(self: &Arc<Self>, device: &str, v: &Value) {
        let rid = req_id(v);
        if !self.gate(device, MsgType::LayoutResult, &rid) {
            return;
        }
        // 창 하나만 앞으로 가져오거나 최소화한다(폰 [창 목록]). 목록을 받은 창 번호만 받는다.
        if let Some(act) = v.get("action").and_then(Value::as_str) {
            return self.handle_window_action(device, v, &rid, act);
        }
        let slots = match parse_slots(v.get("slots").unwrap_or(&Value::Null)) {
            Ok(s) => s,
            Err(e) => return self.fail(device, MsgType::LayoutResult, &rid, e),
        };
        let mons = self.backend.monitors();
        let mi = v.get("monitor").and_then(Value::as_u64).unwrap_or(0) as usize;
        let Some(mon) = mons.get(mi).copied() else {
            return self.fail(device, MsgType::LayoutResult, &rid, "bad_monitor");
        };
        let minimize_rest = v
            .get("minimize_rest")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let known: HashSet<u64> = {
            let k = lock(&self.known);
            match k.get(&device.to_ascii_lowercase()) {
                Some(k) if k.at.elapsed() <= KNOWN_TTL => k.ids.clone(),
                _ => HashSet::new(),
            }
        };
        if known.is_empty() {
            return self.fail(device, MsgType::LayoutResult, &rid, "list_first");
        }
        if self
            .busy
            .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
            .is_err()
        {
            return self.fail(device, MsgType::LayoutResult, &rid, "busy");
        }
        let me = self.clone();
        let dev = device.to_string();
        let job = move || {
            me.run_apply(&dev, &rid, &slots, mon.work, minimize_rest, &known);
            me.busy.store(false, Ordering::SeqCst);
        };
        if self.inline {
            job();
        } else if std::thread::Builder::new()
            .name("lb-layout".into())
            .spawn(job)
            .is_err()
        {
            self.busy.store(false, Ordering::SeqCst);
        }
    }

    fn run_apply(
        &self,
        device: &str,
        rid: &str,
        slots: &[Slot],
        work: PxRect,
        minimize_rest: bool,
        known: &HashSet<u64>,
    ) {
        let now_wins = self.backend.windows();
        let alive: HashMap<u64, &WinEntry> = now_wins.iter().map(|w| (w.id, w)).collect();
        let mut saved: Vec<(u64, Saved)> = Vec::new();
        let mut items: Vec<Value> = Vec::new();
        let mut adjusted: Vec<usize> = Vec::new();
        let mut assigned: HashSet<u64> = HashSet::new();
        let mut placed_ok = 0usize;
        for (i, s) in slots.iter().enumerate() {
            let Some(id) = s.window_id else {
                items.push(json!({"slot": i, "status": "empty"}));
                continue;
            };
            assigned.insert(id);
            let idstr = id.to_string();
            if !known.contains(&id) {
                items.push(json!({"slot": i, "window_id": idstr, "status": "failed", "reason": "unknown_window"}));
                continue;
            }
            if !alive.contains_key(&id) {
                items.push(
                    json!({"slot": i, "window_id": idstr, "status": "failed", "reason": "closed"}),
                );
                continue;
            }
            let (px, adj) = to_pixels(s, work);
            let before = self.backend.save(id);
            if self.backend.place(id, px) {
                if let Some(b) = before {
                    saved.push((id, b));
                }
                placed_ok += 1;
                if adj {
                    adjusted.push(i);
                }
                items.push(json!({"slot": i, "window_id": idstr, "status": "ok", "adjusted": adj}));
            } else {
                // 관리자 권한 창이거나 응답 없는 창이면 옮기지 못한다(우회하지 않는다).
                items.push(
                    json!({"slot": i, "window_id": idstr, "status": "failed", "reason": "denied"}),
                );
            }
        }
        let mut minimized: Vec<String> = Vec::new();
        let mut minimize_failed = 0usize;
        if minimize_rest {
            for w in &now_wins {
                if assigned.contains(&w.id) || w.minimized || !known.contains(&w.id) {
                    continue;
                }
                let before = self.backend.save(w.id);
                if self.backend.minimize(w.id) {
                    if let Some(b) = before {
                        saved.push((w.id, b));
                    }
                    minimized.push(w.id.to_string());
                } else {
                    minimize_failed += 1;
                }
            }
        }
        let undo_id = if saved.is_empty() {
            Value::Null
        } else {
            let n = self.seq.fetch_add(1, Ordering::Relaxed) + 1;
            let id = format!("u{n}");
            lock(&self.undo).push(UndoEntry {
                id: id.clone(),
                windows: saved,
            });
            Value::String(id)
        };
        self.send(
            device,
            MsgType::LayoutResult,
            json!({"request_id": rid, "ok": true, "kind": "apply", "placed": placed_ok,
                   "items": items, "adjusted": adjusted, "minimized": minimized,
                   "minimize_failed": minimize_failed, "undo_id": undo_id}),
        );
    }

    fn handle_undo(&self, device: &str, v: &Value) {
        let rid = req_id(v);
        if !self.gate(device, MsgType::LayoutResult, &rid) {
            return;
        }
        let id = v.get("undo_id").and_then(Value::as_str).unwrap_or("");
        let Some(entry) = lock(&self.undo).take(id) else {
            return self.fail(device, MsgType::LayoutResult, &rid, "no_undo");
        };
        let alive: HashSet<u64> = self.backend.windows().iter().map(|w| w.id).collect();
        let (mut restored, mut failed) = (0usize, 0usize);
        // 나중에 저장한 것부터 거꾸로 되돌린다.
        for (wid, s) in entry.windows.iter().rev() {
            if alive.contains(wid) && self.backend.restore(*wid, s) {
                restored += 1;
            } else {
                failed += 1;
            }
        }
        self.send(
            device,
            MsgType::LayoutResult,
            json!({"request_id": rid, "ok": true, "kind": "undo", "restored": restored, "failed": failed}),
        );
    }
}

/// `LayoutService`를 직접 연결 처리기에 연결하려면 `Arc<Self>`가 필요해 얇은 처리기로 받는다.
pub struct LayoutHandler(pub Arc<LayoutService>);

impl FrameHandler for LayoutHandler {
    fn on_frame(&self, device_id: &str, t: MsgType, f: Flags, _rid: u64, m: &Message) -> bool {
        if !matches!(
            t,
            MsgType::LayoutListRequest | MsgType::LayoutApply | MsgType::LayoutUndo
        ) {
            return false;
        }
        if f.is_response() {
            return true; // 응답 비트가 붙은 요청은 무시
        }
        let Message::Other(_, v) = m else {
            return true;
        };
        match t {
            MsgType::LayoutListRequest => self.0.handle_list(device_id, v),
            MsgType::LayoutApply => self.0.handle_apply(device_id, v),
            _ => self.0.handle_undo(device_id, v),
        }
        true
    }

    fn features(&self) -> Vec<String> {
        // 허용 스위치가 꺼져 있으면 요청마다 `disabled`로 답해 폰이 이유를 알려 줄 수 있게, 기능 자체는 Windows면 알린다.
        if self.0.backend.supported() {
            // `layout_rect`: 목록에 창 위치(`rect`·`screen`·모니터 x,y)가 실린다. `layout_close`: 창 동작 `close`를 받는다(옛 앱은 둘 다 모른다).
            vec![
                "layout".to_string(),
                "layout_rect".to_string(),
                "layout_close".to_string(),
            ]
        } else {
            Vec::new()
        }
    }
}

#[cfg(test)]
#[path = "layout_tests.rs"]
mod tests;
