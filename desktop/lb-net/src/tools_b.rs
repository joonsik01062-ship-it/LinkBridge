//! 제작팀 B "노트북 지킴이·상태"(규격 2.20, 메시지 0x0A01~0x0A53): 지킴이, 끝나면 알림, 느린 노트북 진단, 배터리 구조대,
//! 뒤집기 집중 모드(노트북 쪽), 지문 열쇠(노트북 쪽 승인 요청).
//!
//! 모든 기능은 **허용 스위치(기본 꺼짐)** 가 켜져 있어야 반응하고, 같은 Wi-Fi 직접 연결로만 오간다(중계 금지).
//! OS 호출은 [`ToolsOs`]로, 화면 표시는 [`ToolsUi`]로 분리해 시험한다(Windows 구현은 `src-tauri`가 `lb-os`로 만든다).
//! 시간이 걸리는 일(진단 표본 1초, 구조대 모으기)은 별도 스레드에서 한다. 주기 일은 [`ToolsService::tick`]을 0.25초마다 부르면 된다.
use crate::link::FrameHandler;
use crate::screen_source::Sink;
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet, VecDeque};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

/// 승인 요청 유효 시간(초).
pub const APPROVAL_SECS: u64 = 30;
/// 지킴이가 울린 뒤 잠그기까지 기다리는 시간(폰에서 취소할 수 있는 시간).
pub const GUARD_LOCK_DELAY: Duration = Duration::from_secs(3);
/// 배터리 구조대가 동작하는 잔량(미만).
pub const RESCUE_BELOW: u8 = 5;
/// 구조대를 다시 무장시키는 잔량(이상) — 5%를 오르내려도 한 번만 보낸다.
pub const RESCUE_REARM: u8 = 10;
const SUB_TTL: Duration = Duration::from_secs(150);
const KNOWN_TTL: Duration = Duration::from_secs(600);
const FOCUS_TTL: Duration = Duration::from_secs(30);
const MAX_WATCHES: usize = 5;
const MAX_PENDING_APPROVALS: usize = 3;
const MAX_CMD_PER_MIN: usize = 120;
const MAX_KILL_PER_MIN: usize = 10;
const CLIP_MAX_CHARS: usize = 20_000;
const LOG_KEEP: usize = 14;

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

// ───────────────────────── 허용 스위치 ─────────────────────────

/// 기능별 허용 스위치. **모두 기본 꺼짐.** `kill`은 `perf`도 켜져 있어야 한다.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub struct Allow {
    pub guard: bool,
    pub watch: bool,
    pub perf: bool,
    pub kill: bool,
    pub power: bool,
    pub rescue: bool,
    pub focus: bool,
    pub approve: bool,
}

impl Allow {
    /// 이름으로 켜고 끈다. 모르는 이름이면 `false`.
    pub fn set(&mut self, name: &str, on: bool) -> bool {
        match name {
            "guard" => self.guard = on,
            "watch" => self.watch = on,
            "perf" => self.perf = on,
            "kill" => self.kill = on,
            "power" => self.power = on,
            "rescue" => self.rescue = on,
            "focus" => self.focus = on,
            "approve" => self.approve = on,
            _ => return false,
        }
        true
    }
}

// ───────────────────────── OS·화면 분리 ─────────────────────────

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Power {
    pub percent: Option<u8>,
    pub ac: Option<bool>,
    pub charging: bool,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ProcSample {
    pub pid: u32,
    pub name: String,
    pub mem_kb: u64,
    pub cpu_100ns: u64,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct FileEntry {
    pub name: String,
    pub len: u64,
    pub mtime_ms: u64,
}

/// 노트북 OS에 묻고 시키는 일. 시험에서는 가짜.
pub trait ToolsOs: Send + Sync {
    /// 지킴이·진단·전원 같은 Windows 전용 기능이 되는가.
    fn supported(&self) -> bool;
    fn cursor(&self) -> Option<(i32, i32)>;
    fn power(&self) -> Option<Power>;
    fn lock_screen(&self) -> bool;
    fn processes(&self) -> Vec<ProcSample>;
    /// 프로그램의 보이는 창에 "닫기"를 요청한 창 수.
    fn close_windows(&self, pid: u32) -> usize;
    fn terminate(&self, pid: u32) -> bool;
    fn clipboard(&self) -> Option<String>;
    /// 열린 브라우저 창 제목(주소가 아니다).
    fn browser_titles(&self) -> Vec<String>;
    /// 브라우저 확장이 알려 준 탭(제목, 도메인+경로). 확장이 없으면 빈 목록.
    fn tabs(&self) -> Vec<(String, String)>;
    /// 다운로드 폴더의 파일(하위 폴더 제외). 폴더를 못 찾으면 `None`.
    fn downloads(&self) -> Option<Vec<FileEntry>>;
    fn self_pid(&self) -> u32;
    fn cpu_count(&self) -> u32 {
        1
    }
}

/// 노트북 화면 쪽 알림.
pub trait ToolsUi: Send + Sync {
    /// 화면의 "최근 동작" 줄에 남긴다(비밀 내용은 넣지 않는다).
    fn log(&self, text: &str);
    /// 창을 앞으로 가져와 사용자가 보게 한다.
    fn attention(&self);
    /// 집중 모드 동안 노트북 앱 안의 폰 알림 미러링을 멈추거나 되살린다.
    fn mirror_paused(&self, paused: bool);
}

// ───────────────────────── 순수 규칙 ─────────────────────────

/// 종료할 수 없는 시스템 핵심 프로그램(소문자). 목록에 없어도 `LinkBridge` 자신은 막는다.
pub const PROTECTED: &[&str] = &[
    "system",
    "system idle process",
    "registry",
    "memory compression",
    "secure system",
    "smss.exe",
    "csrss.exe",
    "wininit.exe",
    "winlogon.exe",
    "services.exe",
    "lsass.exe",
    "lsm.exe",
    "svchost.exe",
    "dwm.exe",
    "explorer.exe",
    "fontdrvhost.exe",
    "sihost.exe",
    "taskhostw.exe",
    "ctfmon.exe",
    "spoolsv.exe",
    "audiodg.exe",
    "wmiprvse.exe",
    "msmpeng.exe",
    "nissrv.exe",
    "securityhealthservice.exe",
    "securityhealthsystray.exe",
    "smartscreen.exe",
    "runtimebroker.exe",
    "shellexperiencehost.exe",
    "startmenuexperiencehost.exe",
    "searchhost.exe",
    "searchindexer.exe",
    "textinputhost.exe",
    "applicationframehost.exe",
    "conhost.exe",
    "dllhost.exe",
    "taskmgr.exe",
    "logonui.exe",
    "userinit.exe",
    "lockapp.exe",
    "wudfhost.exe",
    "dashost.exe",
];

/// 종료 금지 프로그램인가(대소문자 무시). 이름이 `linkbridge`로 시작하면 자기 자신이라 막는다.
pub fn is_protected(name: &str) -> bool {
    let n = name.trim().to_ascii_lowercase();
    n.is_empty()
        || n.starts_with("linkbridge")
        || PROTECTED.iter().any(|p| p.eq_ignore_ascii_case(&n))
}

/// 지킴이 마우스 민감도(1 둔함~3 예민)의 움직임 한계(픽셀).
pub fn mouse_threshold(sens: u8) -> i32 {
    match sens {
        1 => 80,
        3 => 10,
        _ => 30,
    }
}

/// 다운로드가 아직 진행 중인 임시 파일 이름인가.
pub fn is_partial_download(name: &str) -> bool {
    let l = name.to_ascii_lowercase();
    l.starts_with('.')
        || l.starts_with('~')
        || [
            ".crdownload",
            ".part",
            ".partial",
            ".tmp",
            ".download",
            ".opdownload",
            ".aria2",
        ]
        .iter()
        .any(|e| l.ends_with(e))
}

/// 글자를 `max`자(문자 수)로 자른다. 제어 문자는 공백으로 바꾼다(줄바꿈 허용 시 `keep_nl`).
pub fn clip(s: &str, max: usize, keep_nl: bool) -> String {
    s.chars()
        .map(|c| {
            if c.is_control() && !(keep_nl && (c == '\n' || c == '\t')) {
                ' '
            } else {
                c
            }
        })
        .take(max)
        .collect()
}

/// 프로그램별 CPU·메모리 요약 한 줄(이름이 같은 프로세스는 합친다).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Group {
    pub name: String,
    pub count: u32,
    pub mem_kb: u64,
    /// 전체 CPU 중 비율(0~100, 반올림).
    pub cpu: u32,
}

/// 두 번 잰 표본으로 프로그램별 CPU%를 계산한다. `elapsed`는 표본 사이 시간, `cpus`는 논리 코어 수.
pub fn summarize(
    first: &[ProcSample],
    second: &[ProcSample],
    elapsed: Duration,
    cpus: u32,
) -> Vec<Group> {
    let prev: HashMap<u32, u64> = first.iter().map(|p| (p.pid, p.cpu_100ns)).collect();
    let span = (elapsed.as_nanos() / 100).max(1) as f64 * f64::from(cpus.max(1));
    let mut by: HashMap<String, (String, u32, u64, f64)> = HashMap::new();
    for p in second {
        let used = prev
            .get(&p.pid)
            .map_or(0, |a| p.cpu_100ns.saturating_sub(*a)) as f64;
        let e = by
            .entry(p.name.to_ascii_lowercase())
            .or_insert_with(|| (p.name.clone(), 0, 0, 0.0));
        e.1 += 1;
        e.2 += p.mem_kb;
        e.3 += used / span * 100.0;
    }
    by.into_values()
        .map(|(name, count, mem_kb, cpu)| Group {
            name,
            count,
            mem_kb,
            cpu: cpu.round().clamp(0.0, 100.0) as u32,
        })
        .collect()
}

/// CPU 상위 8개 + 메모리 상위 8개(겹치면 한 번만)를 CPU 많은 순으로.
pub fn top_groups(mut g: Vec<Group>) -> Vec<Group> {
    g.retain(|x| x.cpu > 0 || x.mem_kb > 0);
    let mut by_cpu = g.clone();
    by_cpu.sort_by(|a, b| b.cpu.cmp(&a.cpu).then(b.mem_kb.cmp(&a.mem_kb)));
    let mut by_mem = g;
    by_mem.sort_by_key(|b| std::cmp::Reverse(b.mem_kb));
    let mut seen: HashSet<String> = HashSet::new();
    let mut out: Vec<Group> = Vec::new();
    for x in by_cpu.into_iter().take(8).chain(by_mem.into_iter().take(8)) {
        if seen.insert(x.name.to_ascii_lowercase()) {
            out.push(x);
        }
    }
    out.sort_by(|a, b| b.cpu.cmp(&a.cpu).then(b.mem_kb.cmp(&a.mem_kb)));
    out
}

// ───────────────────────── 서비스 상태 ─────────────────────────

struct Alarm {
    kind: &'static str,
    at: Instant,
    lock_at: Option<Instant>,
    locked: bool,
}

struct Guard {
    armed: bool,
    device: String,
    mouse: bool,
    power: bool,
    lock: bool,
    sens: u8,
    base: Option<(i32, i32)>,
    base_ac: Option<bool>,
    settle_until: Instant,
    alarm: Option<Alarm>,
    alarms: u32,
}

struct ProcWatch {
    id: u32,
    device: String,
    name: String,
    since: Instant,
}

struct DlWatch {
    id: u32,
    device: String,
    since: Instant,
    /// 처음 보였을 때(또는 마지막으로 바뀐 것을 본) 크기·수정 시각.
    seen: HashMap<String, (u64, u64)>,
    /// 크기가 두 번 연속 같았던 파일 수(완성 판정).
    stable: HashMap<String, u8>,
    done: HashSet<String>,
}

struct Sub {
    at: Instant,
    push: bool,
    rescue: bool,
}

#[derive(Default)]
struct Rescue {
    fired: bool,
    /// 보내지 못해 다시 시도할 시각.
    retry_at: Option<Instant>,
    started: Option<Instant>,
    busy: bool,
}

struct Focus {
    device: String,
    since: Instant,
    last: Instant,
}

/// 승인 요청 한 건의 상태.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum ApprovalState {
    Pending,
    Approved,
    Denied,
    Expired,
    Cancelled,
}

struct Approval {
    id: String,
    device: String,
    title: String,
    created: Instant,
    state: ApprovalState,
    /// 승인됐을 때만 실행하는 일(거절·만료·취소면 버려진다).
    action: Option<Box<dyn FnOnce() + Send>>,
}

struct Inner {
    guard: Guard,
    procs: Vec<ProcWatch>,
    dl: Option<DlWatch>,
    next_watch: u32,
    known: HashMap<String, (Instant, HashSet<String>)>,
    cmd_limiter: VecDeque<Instant>,
    kill_limiter: VecDeque<Instant>,
    subs: HashMap<String, Sub>,
    last_power: Option<(Option<u8>, Option<bool>, bool)>,
    last_push: Option<Instant>,
    rescue: Rescue,
    focus: Option<Focus>,
    approvals: Vec<Approval>,
    next_approval: u64,
    log: VecDeque<String>,
    last_slow: Option<Instant>,
}

/// 화면에 보여 줄 요약.
#[derive(Clone, Debug, Serialize)]
pub struct ToolsView {
    pub allow: Allow,
    pub supported: bool,
    pub guard_armed: bool,
    pub guard_alarm: Option<String>,
    pub guard_alarms: u32,
    pub watches: Vec<String>,
    pub power_subscribers: usize,
    pub focus_active: bool,
    pub focus_secs: u64,
    pub approvals: Vec<ApprovalView>,
    pub log: Vec<String>,
}

#[derive(Clone, Debug, Serialize)]
pub struct ApprovalView {
    pub id: String,
    pub title: String,
    pub state: ApprovalState,
    pub secs_left: u64,
}

pub struct ToolsService {
    os: Arc<dyn ToolsOs>,
    sink: Arc<dyn Sink>,
    ui: Arc<dyn ToolsUi>,
    allow: Mutex<Allow>,
    inner: Mutex<Inner>,
    /// 진단 표본 사이 대기(시험에서는 0).
    sample_wait: Duration,
    /// 시험에서 별도 스레드 대신 같은 스레드에서 끝내게 한다.
    inline: bool,
}

fn now_wall_ms() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_millis() as u64)
}

fn req_of(v: &Value) -> Value {
    match v.get("req").and_then(Value::as_str) {
        Some(s) if !s.is_empty() && s.len() <= 64 => json!(s),
        _ => Value::Null,
    }
}

impl ToolsService {
    pub fn new(
        os: Arc<dyn ToolsOs>,
        sink: Arc<dyn Sink>,
        ui: Arc<dyn ToolsUi>,
        allow: Allow,
    ) -> Arc<Self> {
        Self::build(os, sink, ui, allow, Duration::from_millis(1000), false)
    }

    fn build(
        os: Arc<dyn ToolsOs>,
        sink: Arc<dyn Sink>,
        ui: Arc<dyn ToolsUi>,
        allow: Allow,
        sample_wait: Duration,
        inline: bool,
    ) -> Arc<Self> {
        let now = Instant::now();
        Arc::new(ToolsService {
            os,
            sink,
            ui,
            allow: Mutex::new(allow),
            sample_wait,
            inline,
            inner: Mutex::new(Inner {
                guard: Guard {
                    armed: false,
                    device: String::new(),
                    mouse: true,
                    power: true,
                    lock: true,
                    sens: 2,
                    base: None,
                    base_ac: None,
                    settle_until: now,
                    alarm: None,
                    alarms: 0,
                },
                procs: Vec::new(),
                dl: None,
                next_watch: 1,
                known: HashMap::new(),
                cmd_limiter: VecDeque::new(),
                kill_limiter: VecDeque::new(),
                subs: HashMap::new(),
                last_power: None,
                last_push: None,
                rescue: Rescue::default(),
                focus: None,
                approvals: Vec::new(),
                next_approval: 1,
                log: VecDeque::new(),
                last_slow: None,
            }),
        })
    }

    pub fn allow(&self) -> Allow {
        *lock(&self.allow)
    }

    /// 스위치를 바꾼다. 꺼지는 기능의 진행 중인 일은 모두 멈춘다(지킴이 해제, 감시 취소, 집중 해제, 승인 취소 등).
    pub fn set_allow(&self, name: &str, on: bool) -> bool {
        let known = lock(&self.allow).set(name, on);
        if !known || on {
            return known;
        }
        let mut resume = false;
        let mut cancels: Vec<(String, String)> = Vec::new();
        {
            let mut g = lock(&self.inner);
            match name {
                "guard" => {
                    g.guard.armed = false;
                    g.guard.alarm = None;
                }
                "watch" => {
                    g.procs.clear();
                    g.dl = None;
                }
                "power" => {
                    g.subs.values_mut().for_each(|s| s.push = false);
                }
                "rescue" => {
                    g.subs.values_mut().for_each(|s| s.rescue = false);
                    g.rescue = Rescue::default();
                }
                "focus" => resume = g.focus.take().is_some(),
                "approve" => {
                    for a in g
                        .approvals
                        .iter_mut()
                        .filter(|a| a.state == ApprovalState::Pending)
                    {
                        a.state = ApprovalState::Cancelled;
                        a.action = None;
                        cancels.push((a.device.clone(), a.id.clone()));
                    }
                }
                _ => {}
            }
        }
        if resume {
            self.ui.mirror_paused(false);
        }
        for (d, id) in cancels {
            self.send(
                &d,
                MsgType::ApprovalCancel,
                json!({"id": id, "reason": "cancelled"}),
            );
        }
        true
    }

    fn send(&self, device: &str, t: MsgType, body: Value) -> bool {
        self.sink.send_ctl(device, t, Message::Other(t, body))
    }

    fn note(&self, text: &str) {
        {
            let mut g = lock(&self.inner);
            g.log.push_back(text.to_string());
            while g.log.len() > LOG_KEEP {
                g.log.pop_front();
            }
        }
        self.ui.log(text);
    }

    fn reply_err(&self, device: &str, t: MsgType, req: Value, error: &str) {
        self.send(device, t, json!({"req": req, "ok": false, "error": error}));
    }

    /// 공통 검사: 기능이 되는 OS인가, 스위치가 켜졌는가, 분당 한도. 통과하면 `true`.
    fn gate(&self, device: &str, reply: MsgType, req: &Value, on: bool, needs_os: bool) -> bool {
        if needs_os && !self.os.supported() {
            self.reply_err(device, reply, req.clone(), "unsupported");
            return false;
        }
        if !on {
            self.reply_err(device, reply, req.clone(), "disabled");
            return false;
        }
        let now = Instant::now();
        let mut g = lock(&self.inner);
        while g
            .cmd_limiter
            .front()
            .is_some_and(|t| now.duration_since(*t) > Duration::from_secs(60))
        {
            g.cmd_limiter.pop_front();
        }
        if g.cmd_limiter.len() >= MAX_CMD_PER_MIN {
            drop(g);
            self.reply_err(device, reply, req.clone(), "rate_limited");
            return false;
        }
        g.cmd_limiter.push_back(now);
        true
    }

    // ───────────────────── 지킴이(⑪) ─────────────────────

    fn guard_json(g: &Guard, req: Value, now: Instant, power_watch: bool) -> Value {
        let alarm = g.alarm.as_ref().map(|a| {
            json!({
                "kind": a.kind,
                "locked": a.locked,
                "lock_in_ms": a.lock_at.filter(|_| !a.locked).map(|t| t.saturating_duration_since(now).as_millis() as u64),
            })
        });
        json!({"req": req, "ok": true, "armed": g.armed, "mouse": g.mouse, "power": g.power,
               "lock": g.lock, "sens": g.sens, "power_watch": power_watch, "alarms": g.alarms,
               "alarm": alarm})
    }

    fn handle_guard(&self, device: &str, v: &Value) {
        let req = req_of(v);
        let allowed = self.allow().guard;
        if !self.gate(device, MsgType::GuardState, &req, allowed, true) {
            return;
        }
        let cmd = v.get("cmd").and_then(Value::as_str).unwrap_or("");
        let now = Instant::now();
        let pw = self.os.power();
        let cur = self.os.cursor();
        let body = {
            let mut g = lock(&self.inner);
            match cmd {
                "arm" => {
                    let flag = |k: &str| v.get(k).and_then(Value::as_bool).unwrap_or(true);
                    let sens = v.get("sens").and_then(Value::as_u64).unwrap_or(2);
                    if !(1..=3).contains(&sens) {
                        drop(g);
                        return self.reply_err(device, MsgType::GuardState, req, "invalid");
                    }
                    let (mouse, power) = (flag("mouse"), flag("power"));
                    if !mouse && !power {
                        drop(g);
                        return self.reply_err(device, MsgType::GuardState, req, "invalid");
                    }
                    let was = g.guard.armed;
                    g.guard.armed = true;
                    g.guard.device = device.to_string();
                    g.guard.mouse = mouse;
                    g.guard.power = power;
                    g.guard.lock = flag("lock");
                    g.guard.sens = sens as u8;
                    g.guard.alarm = None;
                    // 켠 직후 2초는 손을 떼는 시간: 이 동안 기준 위치를 계속 새로 잡는다.
                    g.guard.settle_until = now + Duration::from_secs(2);
                    g.guard.base = cur;
                    g.guard.base_ac = pw.and_then(|p| p.ac);
                    if !was {
                        g.guard.alarms = 0;
                    }
                }
                "disarm" => {
                    g.guard.armed = false;
                    g.guard.alarm = None;
                }
                "cancel" => {
                    if let Some(a) = g.guard.alarm.as_mut() {
                        if !a.locked {
                            a.lock_at = None;
                        }
                    }
                }
                "status" => {}
                _ => {
                    drop(g);
                    return self.reply_err(device, MsgType::GuardState, req, "invalid");
                }
            }
            let power_watch = g.guard.power && g.guard.base_ac == Some(true);
            Self::guard_json(&g.guard, req, now, power_watch)
        };
        match cmd {
            "arm" => self.note("지킴이를 켰어요(폰에서 켬)."),
            "disarm" => self.note("지킴이를 껐어요(폰에서 끔)."),
            "cancel" => self.note("지킴이 잠금을 폰에서 취소했어요."),
            _ => {}
        }
        self.send(device, MsgType::GuardState, body);
    }

    fn tick_guard(&self, now: Instant) {
        {
            let g = lock(&self.inner);
            if !g.guard.armed {
                return;
            }
        }
        let cur = self.os.cursor();
        let ac = self.os.power().and_then(|p| p.ac);
        enum Act {
            None,
            Trigger(&'static str),
            Lock,
            Clear,
        }
        let act = {
            let mut g = lock(&self.inner);
            let gu = &mut g.guard;
            if now < gu.settle_until {
                gu.base = cur;
                gu.base_ac = ac;
                Act::None
            } else if let Some(a) = gu.alarm.as_ref() {
                if !a.locked && a.lock_at.is_some_and(|t| t <= now) {
                    Act::Lock
                } else if now.duration_since(a.at) > Duration::from_secs(10) {
                    Act::Clear
                } else {
                    Act::None
                }
            } else {
                let thr = mouse_threshold(gu.sens);
                let moved = match (gu.base, cur) {
                    (Some((bx, by)), Some((x, y))) => (x - bx).abs().max((y - by).abs()) > thr,
                    _ => false,
                };
                let unplugged = gu.power && gu.base_ac == Some(true) && ac == Some(false);
                if gu.mouse && moved {
                    Act::Trigger("mouse")
                } else if unplugged {
                    Act::Trigger("power")
                } else {
                    Act::None
                }
            }
        };
        match act {
            Act::None => {}
            Act::Clear => {
                let mut g = lock(&self.inner);
                g.guard.alarm = None;
                g.guard.base = cur;
                g.guard.base_ac = ac;
            }
            Act::Lock => {
                let ok = self.os.lock_screen();
                let (dev, body) = {
                    let mut g = lock(&self.inner);
                    if let Some(a) = g.guard.alarm.as_mut() {
                        a.locked = true;
                    }
                    let pw = g.guard.power && g.guard.base_ac == Some(true);
                    (
                        g.guard.device.clone(),
                        Self::guard_json(&g.guard, Value::Null, now, pw),
                    )
                };
                self.note(if ok {
                    "지킴이: 노트북을 잠갔어요."
                } else {
                    "지킴이: 잠그지 못했어요."
                });
                self.send(&dev, MsgType::GuardState, body);
            }
            Act::Trigger(kind) => {
                let dev = {
                    let mut g = lock(&self.inner);
                    g.guard.alarms += 1;
                    g.guard.device.clone()
                };
                // 폰에 닿지 않으면 취소할 사람이 없으니 바로 잠근다(연결이 끊기면 노트북만 잠금).
                let want_lock = lock(&self.inner).guard.lock;
                let body_for = |g: &Guard, at: Instant| {
                    let pw = g.power && g.base_ac == Some(true);
                    Self::guard_json(g, Value::Null, at, pw)
                };
                {
                    let mut g = lock(&self.inner);
                    g.guard.alarm = Some(Alarm {
                        kind,
                        at: now,
                        lock_at: want_lock.then_some(now + GUARD_LOCK_DELAY),
                        locked: false,
                    });
                }
                let body = body_for(&lock(&self.inner).guard, now);
                let delivered = self.send(&dev, MsgType::GuardState, body);
                if !delivered && want_lock {
                    let mut g = lock(&self.inner);
                    if let Some(a) = g.guard.alarm.as_mut() {
                        a.lock_at = Some(now);
                    }
                }
                self.note(if kind == "mouse" {
                    "지킴이: 마우스가 움직였어요!"
                } else {
                    "지킴이: 충전선이 빠졌어요!"
                });
                self.ui.attention();
            }
        }
    }

    // ───────────────────── 끝나면 알림(⑲) ─────────────────────

    fn names_now(&self) -> HashSet<String> {
        self.os
            .processes()
            .into_iter()
            .map(|p| p.name.to_ascii_lowercase())
            .collect()
    }

    fn watch_json(g: &Inner, req: Value, now: Instant) -> Value {
        let mut items: Vec<Value> = g
            .procs
            .iter()
            .map(|w| {
                json!({"id": w.id, "kind": "proc", "name": clip(&w.name, 60, false),
                       "secs": now.duration_since(w.since).as_secs()})
            })
            .collect();
        if let Some(d) = &g.dl {
            items.push(json!({"id": d.id, "kind": "downloads",
                              "secs": now.duration_since(d.since).as_secs()}));
        }
        json!({"req": req, "ok": true, "watches": items})
    }

    fn handle_watch(&self, device: &str, v: &Value) {
        let req = req_of(v);
        let allowed = self.allow().watch;
        // 다운로드 감시는 어느 OS에서나 되고, 프로그램 감시만 Windows 전용이다.
        if !self.gate(device, MsgType::WatchState, &req, allowed, false) {
            return;
        }
        let cmd = v.get("cmd").and_then(Value::as_str).unwrap_or("");
        let now = Instant::now();
        let needs_proc = matches!(cmd, "list" | "add_proc");
        if needs_proc && !self.os.supported() {
            return self.reply_err(device, MsgType::WatchState, req, "unsupported");
        }
        match cmd {
            "list" => {
                let me = self.os.self_pid();
                let mut by: HashMap<String, (String, u32, u64)> = HashMap::new();
                for p in self.os.processes() {
                    if p.pid == me || is_protected(&p.name) {
                        continue;
                    }
                    let e = by
                        .entry(p.name.to_ascii_lowercase())
                        .or_insert_with(|| (p.name.clone(), 0, 0));
                    e.1 += 1;
                    e.2 += p.mem_kb;
                }
                let mut l: Vec<_> = by.into_values().collect();
                l.sort_by(|a, b| b.2.cmp(&a.2).then(a.0.cmp(&b.0)));
                l.truncate(40);
                let procs: Vec<Value> = l
                    .iter()
                    .map(|(n, c, m)| json!({"name": clip(n, 60, false), "count": c, "mem_mb": m / 1024}))
                    .collect();
                let mut body = Self::watch_json(&lock(&self.inner), req, now);
                body["procs"] = json!(procs);
                self.send(device, MsgType::WatchState, body);
            }
            "add_proc" => {
                let name = v.get("name").and_then(Value::as_str).unwrap_or("").trim();
                if name.is_empty() || name.chars().count() > 60 {
                    return self.reply_err(device, MsgType::WatchState, req, "invalid");
                }
                let lname = name.to_ascii_lowercase();
                if is_protected(&lname) {
                    return self.reply_err(device, MsgType::WatchState, req, "protected");
                }
                if !self.names_now().contains(&lname) {
                    return self.reply_err(device, MsgType::WatchState, req, "not_running");
                }
                let body = {
                    let mut g = lock(&self.inner);
                    if g.procs.iter().any(|w| w.name.eq_ignore_ascii_case(&lname)) {
                        drop(g);
                        return self.reply_err(device, MsgType::WatchState, req, "already");
                    }
                    if g.procs.len() >= MAX_WATCHES {
                        drop(g);
                        return self.reply_err(device, MsgType::WatchState, req, "too_many");
                    }
                    let id = g.next_watch;
                    g.next_watch += 1;
                    g.procs.push(ProcWatch {
                        id,
                        device: device.to_string(),
                        name: lname,
                        since: now,
                    });
                    Self::watch_json(&g, req, now)
                };
                self.note("프로그램이 끝나면 폰에 알리도록 지정했어요.");
                self.send(device, MsgType::WatchState, body);
            }
            "add_downloads" => {
                let Some(files) = self.os.downloads() else {
                    return self.reply_err(device, MsgType::WatchState, req, "no_folder");
                };
                let body = {
                    let mut g = lock(&self.inner);
                    if g.dl.is_some() {
                        drop(g);
                        return self.reply_err(device, MsgType::WatchState, req, "already");
                    }
                    let id = g.next_watch;
                    g.next_watch += 1;
                    // 지금 있는 파일은 "이미 있던 것"이라 알리지 않는다.
                    let mut done = HashSet::new();
                    let mut seen = HashMap::new();
                    for f in &files {
                        done.insert(f.name.clone());
                        seen.insert(f.name.clone(), (f.len, f.mtime_ms));
                    }
                    g.dl = Some(DlWatch {
                        id,
                        device: device.to_string(),
                        since: now,
                        seen,
                        stable: HashMap::new(),
                        done,
                    });
                    Self::watch_json(&g, req, now)
                };
                self.note("다운로드 폴더에 새 파일이 완성되면 폰에 알리도록 지정했어요.");
                self.send(device, MsgType::WatchState, body);
            }
            "remove" => {
                let id = v.get("id").and_then(Value::as_u64).unwrap_or(0) as u32;
                let body = {
                    let mut g = lock(&self.inner);
                    g.procs.retain(|w| w.id != id);
                    if g.dl.as_ref().is_some_and(|d| d.id == id) {
                        g.dl = None;
                    }
                    Self::watch_json(&g, req, now)
                };
                self.send(device, MsgType::WatchState, body);
            }
            "status" => {
                let body = Self::watch_json(&lock(&self.inner), req, now);
                self.send(device, MsgType::WatchState, body);
            }
            _ => self.reply_err(device, MsgType::WatchState, req, "invalid"),
        }
    }

    fn tick_watch(&self, now: Instant) {
        let (has_proc, has_dl) = {
            let g = lock(&self.inner);
            (!g.procs.is_empty(), g.dl.is_some())
        };
        if has_proc {
            let names = self.names_now();
            let ended: Vec<ProcWatch> = {
                let mut g = lock(&self.inner);
                let (gone, keep): (Vec<_>, Vec<_>) = std::mem::take(&mut g.procs)
                    .into_iter()
                    .partition(|w| !names.contains(&w.name));
                g.procs = keep;
                gone
            };
            for w in ended {
                let secs = now.duration_since(w.since).as_secs();
                self.send(
                    &w.device,
                    MsgType::WatchState,
                    json!({"req": Value::Null, "ok": true,
                           "event": {"id": w.id, "kind": "proc", "name": clip(&w.name, 60, false), "secs": secs}}),
                );
                self.note("지정한 프로그램이 끝났어요. 폰에 알렸어요.");
            }
        }
        if has_dl {
            if let Some(files) = self.os.downloads() {
                let mut events: Vec<(String, u32, String, u64)> = Vec::new();
                {
                    let mut g = lock(&self.inner);
                    if let Some(d) = g.dl.as_mut() {
                        for f in files.iter().filter(|f| !is_partial_download(&f.name)) {
                            if d.done.contains(&f.name) {
                                continue;
                            }
                            let cur = (f.len, f.mtime_ms);
                            if d.seen.get(&f.name) == Some(&cur) {
                                let n = d.stable.entry(f.name.clone()).or_insert(0);
                                *n = n.saturating_add(1);
                                if *n >= 2 {
                                    d.done.insert(f.name.clone());
                                    events.push((d.device.clone(), d.id, f.name.clone(), f.len));
                                }
                            } else {
                                d.seen.insert(f.name.clone(), cur);
                                d.stable.insert(f.name.clone(), 0);
                            }
                        }
                        if d.done.len() > 2000 {
                            d.done.clear();
                            d.done.extend(files.iter().map(|f| f.name.clone()));
                        }
                    }
                }
                for (dev, id, name, len) in events {
                    self.send(
                        &dev,
                        MsgType::WatchState,
                        json!({"req": Value::Null, "ok": true,
                               "event": {"id": id, "kind": "downloads", "name": clip(&name, 100, false), "size": len}}),
                    );
                    self.note("다운로드가 끝난 파일을 폰에 알렸어요.");
                }
            }
        }
    }

    // ───────────────────── 느린 노트북 진단(㊳) ─────────────────────

    fn perf_run(&self, device: &str, req: Value) {
        let first = self.os.processes();
        let t0 = Instant::now();
        if !self.sample_wait.is_zero() {
            std::thread::sleep(self.sample_wait);
        }
        let second = self.os.processes();
        let elapsed = if self.sample_wait.is_zero() {
            Duration::from_secs(1)
        } else {
            t0.elapsed()
        };
        let me = self.os.self_pid();
        let groups = summarize(&first, &second, elapsed, self.os.cpu_count());
        let load: u32 = groups.iter().map(|g| g.cpu).sum::<u32>().min(100);
        let me_name: HashSet<String> = second
            .iter()
            .filter(|p| p.pid == me)
            .map(|p| p.name.to_ascii_lowercase())
            .collect();
        let top = top_groups(groups);
        let total_mb: u64 = second.iter().map(|p| p.mem_kb).sum::<u64>() / 1024;
        let mut known: HashSet<String> = HashSet::new();
        let list: Vec<Value> = top
            .iter()
            .map(|g| {
                let l = g.name.to_ascii_lowercase();
                let prot = is_protected(&l) || me_name.contains(&l);
                known.insert(l);
                json!({"name": clip(&g.name, 60, false), "count": g.count, "cpu": g.cpu,
                       "mem_mb": g.mem_kb / 1024, "protected": prot})
            })
            .collect();
        lock(&self.inner)
            .known
            .insert(device.to_ascii_lowercase(), (Instant::now(), known));
        self.send(
            device,
            MsgType::PerfState,
            json!({"req": req, "ok": true, "cmd": "list", "load": load, "mem_total_mb": total_mb,
                   "procs": list, "can_kill": self.allow().kill}),
        );
    }

    fn handle_perf(self: &Arc<Self>, device: &str, v: &Value) {
        let req = req_of(v);
        let allowed = self.allow().perf;
        if !self.gate(device, MsgType::PerfState, &req, allowed, true) {
            return;
        }
        match v.get("cmd").and_then(Value::as_str).unwrap_or("") {
            "list" => {
                let me = self.clone();
                let dev = device.to_string();
                if self.inline {
                    me.perf_run(&dev, req);
                } else {
                    let _ = std::thread::Builder::new()
                        .name("lb-perf".into())
                        .spawn(move || me.perf_run(&dev, req));
                }
            }
            "kill" => self.perf_kill(device, v, req),
            _ => self.reply_err(device, MsgType::PerfState, req, "invalid"),
        }
    }

    fn perf_kill(&self, device: &str, v: &Value, req: Value) {
        let fail = |e: &str| {
            self.send(
                device,
                MsgType::PerfState,
                json!({"req": req, "ok": false, "cmd": "kill", "error": e}),
            );
        };
        if !self.allow().kill {
            return fail("kill_disabled");
        }
        let name = v.get("name").and_then(Value::as_str).unwrap_or("").trim();
        let force = v.get("force").and_then(Value::as_bool).unwrap_or(false);
        if name.is_empty() || name.chars().count() > 60 {
            return fail("invalid");
        }
        let lname = name.to_ascii_lowercase();
        if is_protected(&lname) {
            return fail("protected");
        }
        {
            let now = Instant::now();
            let mut g = lock(&self.inner);
            while g
                .kill_limiter
                .front()
                .is_some_and(|t| now.duration_since(*t) > Duration::from_secs(60))
            {
                g.kill_limiter.pop_front();
            }
            if g.kill_limiter.len() >= MAX_KILL_PER_MIN {
                drop(g);
                return fail("rate_limited");
            }
            // 폰이 직전에 받은 목록에 있던 이름만(임의 이름 종료 방지).
            let listed = g
                .known
                .get(&device.to_ascii_lowercase())
                .is_some_and(|(at, set)| at.elapsed() <= KNOWN_TTL && set.contains(&lname));
            if !listed {
                drop(g);
                return fail("list_first");
            }
            g.kill_limiter.push_back(now);
        }
        let me = self.os.self_pid();
        let pids: Vec<u32> = self
            .os
            .processes()
            .into_iter()
            .filter(|p| p.pid != me && p.pid > 4 && p.name.eq_ignore_ascii_case(&lname))
            .map(|p| p.pid)
            .collect();
        if pids.is_empty() {
            return fail("not_running");
        }
        let (mut requested, mut no_window, mut failed) = (0u32, 0u32, 0u32);
        for pid in &pids {
            if force {
                if self.os.terminate(*pid) {
                    requested += 1;
                } else {
                    failed += 1;
                }
            } else if self.os.close_windows(*pid) > 0 {
                requested += 1;
            } else {
                no_window += 1;
            }
        }
        self.note(&format!(
            "폰에서 '{}' {}을(를) 요청했어요({}개 처리, 실패 {}).",
            clip(name, 40, false),
            if force { "강제 종료" } else { "닫기" },
            requested,
            failed + no_window
        ));
        self.ui.attention();
        self.send(
            device,
            MsgType::PerfState,
            json!({"req": req, "ok": true, "cmd": "kill", "name": clip(name, 60, false),
                   "mode": if force { "force" } else { "close" },
                   "requested": requested, "no_window": no_window, "failed": failed}),
        );
    }

    // ───────────────────── 배터리·조건 예약·구조대(⑨·㊸) ─────────────────────

    fn power_json(&self, req: Value, p: Option<Power>, sub: Option<&Sub>) -> Value {
        let a = self.allow();
        json!({"req": req, "ok": true,
               "percent": p.and_then(|x| x.percent), "ac": p.and_then(|x| x.ac),
               "charging": p.is_some_and(|x| x.charging), "battery": p.is_some_and(|x| x.percent.is_some()),
               "rescue_allowed": a.rescue, "rescue": sub.is_some_and(|s| s.rescue)})
    }

    fn handle_power(&self, device: &str, v: &Value) {
        let req = req_of(v);
        let allowed = self.allow().power;
        if !self.gate(device, MsgType::PowerState, &req, allowed, true) {
            return;
        }
        let p = self.os.power();
        let key = device.to_ascii_lowercase();
        match v.get("cmd").and_then(Value::as_str).unwrap_or("") {
            "get" => {
                let g = lock(&self.inner);
                let body = self.power_json(req, p, g.subs.get(&key));
                drop(g);
                self.send(device, MsgType::PowerState, body);
            }
            "sub" => {
                let want_rescue = v.get("rescue").and_then(Value::as_bool).unwrap_or(false);
                let rescue = want_rescue && self.allow().rescue;
                let push = v.get("push").and_then(Value::as_bool).unwrap_or(true);
                let body = {
                    let mut g = lock(&self.inner);
                    let s = g.subs.entry(key).or_insert(Sub {
                        at: Instant::now(),
                        push,
                        rescue,
                    });
                    s.at = Instant::now();
                    s.push = push;
                    s.rescue = rescue;
                    let s: &Sub = s;
                    self.power_json(req, p, Some(s))
                };
                self.send(device, MsgType::PowerState, body);
            }
            "unsub" => {
                lock(&self.inner).subs.remove(&key);
                let body = self.power_json(req, p, None);
                self.send(device, MsgType::PowerState, body);
            }
            _ => self.reply_err(device, MsgType::PowerState, req, "invalid"),
        }
    }

    fn tick_power(self: &Arc<Self>, now: Instant) {
        {
            let mut g = lock(&self.inner);
            g.subs.retain(|_, s| now.duration_since(s.at) <= SUB_TTL);
            if g.subs.is_empty() {
                g.last_power = None;
                g.rescue.fired = false;
                return;
            }
        }
        let Some(p) = self.os.power() else { return };
        let key = (p.percent, p.ac, p.charging);
        let (push_to, start_rescue): (Vec<String>, bool) = {
            let mut g = lock(&self.inner);
            let changed = g.last_power != Some(key);
            let stale = g
                .last_push
                .is_none_or(|t| now.duration_since(t) >= Duration::from_secs(60));
            g.last_power = Some(key);
            let to: Vec<String> = if changed || stale {
                g.last_push = Some(now);
                g.subs
                    .iter()
                    .filter(|(_, s)| s.push)
                    .map(|(d, _)| d.clone())
                    .collect()
            } else {
                Vec::new()
            };
            // 구조대: 잔량이 5% 미만이고 전원선이 없을 때 한 번. 10% 이상이 되거나 충전되면 다시 무장.
            let low =
                p.percent.is_some_and(|x| x < RESCUE_BELOW) && p.ac != Some(true) && !p.charging;
            let recovered =
                p.percent.is_none_or(|x| x >= RESCUE_REARM) || p.ac == Some(true) || p.charging;
            if recovered {
                g.rescue = Rescue::default();
            }
            let wanted = g.subs.values().any(|s| s.rescue) && self.allow().rescue;
            let retry_due = g.rescue.retry_at.is_none_or(|t| t <= now);
            let started_ok = g
                .rescue
                .started
                .is_none_or(|t| now.duration_since(t) < Duration::from_secs(600));
            let go = wanted
                && low
                && !g.rescue.busy
                && retry_due
                && started_ok
                && (!g.rescue.fired || g.rescue.retry_at.is_some());
            if go {
                g.rescue.busy = true;
                g.rescue.fired = true;
                g.rescue.started.get_or_insert(now);
            }
            (to, go)
        };
        let body = |req: Value| self.power_json(req, Some(p), None);
        for d in push_to {
            let sub_rescue = lock(&self.inner).subs.get(&d).is_some_and(|s| s.rescue);
            let mut b = body(Value::Null);
            b["rescue"] = json!(sub_rescue);
            self.send(&d, MsgType::PowerState, b);
        }
        if start_rescue {
            let me = self.clone();
            if self.inline {
                me.rescue_run(p);
            } else {
                let _ = std::thread::Builder::new()
                    .name("lb-rescue".into())
                    .spawn(move || me.rescue_run(p));
            }
        }
    }

    /// 클립보드와 열린 브라우저 주소를 모아 구조대를 신청한 폰에 보낸다. 내용은 로그에 남기지 않는다.
    fn rescue_run(&self, p: Power) {
        let clipboard = self
            .os
            .clipboard()
            .map(|c| clip(&c, CLIP_MAX_CHARS, true))
            .filter(|c| !c.trim().is_empty());
        let tabs: Vec<Value> = self
            .os
            .tabs()
            .into_iter()
            .take(30)
            .map(|(t, u)| json!({"title": clip(&t, 120, false), "url": clip(&u, 200, false)}))
            .collect();
        let windows: Vec<Value> = self
            .os
            .browser_titles()
            .into_iter()
            .take(20)
            .map(|t| json!(clip(&t, 120, false)))
            .collect();
        let targets: Vec<String> = lock(&self.inner)
            .subs
            .iter()
            .filter(|(_, s)| s.rescue)
            .map(|(d, _)| d.clone())
            .collect();
        let id = format!("r{}", now_wall_ms());
        let body = json!({"id": id, "at_ms": now_wall_ms(), "percent": p.percent,
                          "clipboard": clipboard, "tabs": tabs, "windows": windows});
        let sent = targets
            .iter()
            .filter(|d| self.send(d, MsgType::RescueData, body.clone()))
            .count();
        {
            let mut g = lock(&self.inner);
            g.rescue.busy = false;
            g.rescue.retry_at = if sent == 0 {
                Some(Instant::now() + Duration::from_secs(10))
            } else {
                None
            };
        }
        if sent > 0 {
            self.note("배터리가 거의 없어 클립보드와 열린 주소를 폰에 보냈어요.");
        }
    }

    // ───────────────────── 집중 모드(⑥, 노트북 쪽) ─────────────────────

    fn handle_focus(&self, device: &str, v: &Value) {
        let req = req_of(v);
        let on = v.get("active").and_then(Value::as_bool);
        let Some(on) = on else {
            return self.reply_err(device, MsgType::FocusCtl, req, "invalid");
        };
        if !self.allow().focus {
            // 꺼져 있으면 한 번씩만 알린다(하트비트마다 답하지 않는다).
            if on {
                self.send(
                    device,
                    MsgType::FocusCtl,
                    json!({"cmd": "ack", "ok": false, "error": "disabled"}),
                );
            }
            return;
        }
        let now = Instant::now();
        let mut start = false;
        let mut stop = false;
        {
            let mut g = lock(&self.inner);
            if on {
                match g.focus.as_mut() {
                    Some(f) if f.device.eq_ignore_ascii_case(device) => f.last = now,
                    Some(_) => {}
                    None => {
                        g.focus = Some(Focus {
                            device: device.to_string(),
                            since: now,
                            last: now,
                        });
                        start = true;
                    }
                }
            } else if g
                .focus
                .as_ref()
                .is_some_and(|f| f.device.eq_ignore_ascii_case(device))
            {
                g.focus = None;
                stop = true;
            }
        }
        if start {
            self.ui.mirror_paused(true);
            self.note("폰이 집중 모드를 시작했어요. 폰 알림 미러링을 잠시 멈춰요.");
            self.send(device, MsgType::FocusCtl, json!({"cmd": "ack", "ok": true}));
        }
        if stop {
            self.ui.mirror_paused(false);
            self.note("집중 모드가 끝났어요. 폰 알림 미러링을 다시 켰어요.");
        }
    }

    /// 노트북에서 집중 모드를 끝낸다(긴급 해제). 폰에도 알린다.
    pub fn focus_end(&self) -> bool {
        let dev = lock(&self.inner).focus.take().map(|f| f.device);
        let Some(dev) = dev else { return false };
        self.ui.mirror_paused(false);
        self.note("노트북에서 집중 모드를 끝냈어요.");
        self.send(&dev, MsgType::FocusCtl, json!({"cmd": "end"}));
        true
    }

    fn tick_focus(&self, now: Instant) {
        let expired = {
            let mut g = lock(&self.inner);
            if g.focus
                .as_ref()
                .is_some_and(|f| now.duration_since(f.last) > FOCUS_TTL)
            {
                g.focus = None;
                true
            } else {
                false
            }
        };
        if expired {
            self.ui.mirror_paused(false);
            self.note("폰과 연락이 끊겨 집중 모드를 풀었어요.");
        }
    }

    // ───────────────────── 지문 열쇠(⑦, 노트북 쪽) ─────────────────────

    /// 폰에 승인 요청을 보낸다. 반환은 요청 번호. `action`은 **승인됐을 때만** 실행된다(거절·만료·취소면 버려진다).
    pub fn request_approval(
        &self,
        device: &str,
        title: &str,
        detail: &str,
        action: Option<Box<dyn FnOnce() + Send>>,
    ) -> Result<String, &'static str> {
        if !self.allow().approve {
            return Err("disabled");
        }
        let now = Instant::now();
        let id = {
            let mut g = lock(&self.inner);
            if g.approvals
                .iter()
                .filter(|a| a.state == ApprovalState::Pending)
                .count()
                >= MAX_PENDING_APPROVALS
            {
                return Err("too_many");
            }
            let id = format!("a{}", g.next_approval);
            g.next_approval += 1;
            g.approvals.push(Approval {
                id: id.clone(),
                device: device.to_string(),
                title: clip(title, 60, false),
                created: now,
                state: ApprovalState::Pending,
                action,
            });
            // 오래된 기록은 5개만 남긴다.
            let pending = g
                .approvals
                .iter()
                .filter(|a| a.state == ApprovalState::Pending)
                .count();
            while g.approvals.len() > pending + 5 {
                if let Some(i) = g
                    .approvals
                    .iter()
                    .position(|a| a.state != ApprovalState::Pending)
                {
                    g.approvals.remove(i);
                } else {
                    break;
                }
            }
            id
        };
        let sent = self.send(
            device,
            MsgType::ApprovalRequest,
            json!({"id": id, "kind": "linkbridge", "title": clip(title, 60, false),
                   "detail": clip(detail, 200, false), "expires_s": APPROVAL_SECS}),
        );
        if !sent {
            let mut g = lock(&self.inner);
            if let Some(a) = g.approvals.iter_mut().find(|a| a.id == id) {
                a.state = ApprovalState::Cancelled;
                a.action = None;
            }
            return Err("not_connected");
        }
        self.note(&format!(
            "폰에 승인 요청을 보냈어요: {}",
            clip(title, 40, false)
        ));
        Ok(id)
    }

    pub fn approval_state(&self, id: &str) -> Option<ApprovalState> {
        lock(&self.inner)
            .approvals
            .iter()
            .find(|a| a.id == id)
            .map(|a| a.state)
    }

    /// 노트북에서 요청을 거둔다. 폰의 승인 창도 닫힌다.
    pub fn cancel_approval(&self, id: &str) -> bool {
        let dev = {
            let mut g = lock(&self.inner);
            let Some(a) = g
                .approvals
                .iter_mut()
                .find(|a| a.id == id && a.state == ApprovalState::Pending)
            else {
                return false;
            };
            a.state = ApprovalState::Cancelled;
            a.action = None;
            a.device.clone()
        };
        self.send(
            &dev,
            MsgType::ApprovalCancel,
            json!({"id": id, "reason": "cancelled"}),
        );
        self.note("승인 요청을 취소했어요.");
        true
    }

    fn handle_decision(&self, device: &str, v: &Value) {
        let id = v.get("id").and_then(Value::as_str).unwrap_or("");
        let approve = v.get("decision").and_then(Value::as_str) == Some("approve");
        let deny = v.get("decision").and_then(Value::as_str) == Some("deny");
        if !(approve || deny) {
            return;
        }
        let now = Instant::now();
        let mut run: Option<Box<dyn FnOnce() + Send>> = None;
        let title;
        {
            let mut g = lock(&self.inner);
            let Some(a) = g.approvals.iter_mut().find(|a| a.id == id) else {
                return;
            };
            // 요청을 받은 그 기기의 답만, 30초 안에, 한 번만 받는다.
            if a.state != ApprovalState::Pending
                || !a.device.eq_ignore_ascii_case(device)
                || now.duration_since(a.created) > Duration::from_secs(APPROVAL_SECS)
            {
                return;
            }
            title = a.title.clone();
            if approve {
                a.state = ApprovalState::Approved;
                run = a.action.take();
            } else {
                a.state = ApprovalState::Denied;
                a.action = None;
            }
        }
        self.note(&format!(
            "폰에서 {}했어요: {}",
            if approve { "승인" } else { "거절" },
            title
        ));
        if let Some(f) = run {
            f();
        }
    }

    fn tick_approvals(&self, now: Instant) {
        let mut cancels: Vec<(String, String)> = Vec::new();
        {
            let mut g = lock(&self.inner);
            for a in g.approvals.iter_mut() {
                if a.state == ApprovalState::Pending
                    && now.duration_since(a.created) > Duration::from_secs(APPROVAL_SECS)
                {
                    a.state = ApprovalState::Expired;
                    a.action = None;
                    cancels.push((a.device.clone(), a.id.clone()));
                }
            }
        }
        for (d, id) in cancels {
            self.send(
                &d,
                MsgType::ApprovalCancel,
                json!({"id": id, "reason": "expired"}),
            );
            self.note("승인 요청이 30초가 지나 만료됐어요.");
        }
    }

    // ───────────────────── 주기 일 · 화면 요약 ─────────────────────

    /// 0.25초마다 부른다. 켜진 기능이 없으면 거의 아무것도 하지 않는다.
    pub fn tick(self: &Arc<Self>, now: Instant) {
        self.tick_guard(now);
        self.tick_focus(now);
        self.tick_approvals(now);
        let slow = {
            let mut g = lock(&self.inner);
            let due = g
                .last_slow
                .is_none_or(|t| now.duration_since(t) >= Duration::from_secs(2));
            if due {
                g.last_slow = Some(now);
            }
            due
        };
        if slow {
            self.tick_watch(now);
            self.tick_power(now);
        }
    }

    pub fn view(&self) -> ToolsView {
        let now = Instant::now();
        let allow = self.allow();
        let g = lock(&self.inner);
        let mut watches: Vec<String> = g
            .procs
            .iter()
            .map(|w| format!("프로그램 {}", clip(&w.name, 40, false)))
            .collect();
        if g.dl.is_some() {
            watches.push("다운로드 폴더".to_string());
        }
        ToolsView {
            allow,
            supported: self.os.supported(),
            guard_armed: g.guard.armed,
            guard_alarm: g.guard.alarm.as_ref().map(|a| {
                if a.kind == "mouse" {
                    "마우스가 움직였어요".to_string()
                } else {
                    "충전선이 빠졌어요".to_string()
                }
            }),
            guard_alarms: g.guard.alarms,
            watches,
            power_subscribers: g.subs.len(),
            focus_active: g.focus.is_some(),
            focus_secs: g
                .focus
                .as_ref()
                .map_or(0, |f| now.duration_since(f.since).as_secs()),
            approvals: g
                .approvals
                .iter()
                .rev()
                .map(|a| ApprovalView {
                    id: a.id.clone(),
                    title: a.title.clone(),
                    state: a.state,
                    secs_left: APPROVAL_SECS
                        .saturating_sub(now.duration_since(a.created).as_secs()),
                })
                .collect(),
            log: g.log.iter().rev().cloned().collect(),
        }
    }
}

/// 직접 연결 처리기.
pub struct ToolsHandler(pub Arc<ToolsService>);

impl FrameHandler for ToolsHandler {
    fn on_frame(&self, device_id: &str, t: MsgType, f: Flags, _rid: u64, m: &Message) -> bool {
        if !matches!(
            t,
            MsgType::GuardCmd
                | MsgType::WatchCmd
                | MsgType::PerfCmd
                | MsgType::PowerCmd
                | MsgType::FocusState
                | MsgType::ApprovalDecision
        ) {
            return false;
        }
        if f.is_response() {
            return true;
        }
        let Message::Other(_, v) = m else {
            return true;
        };
        match t {
            MsgType::GuardCmd => self.0.handle_guard(device_id, v),
            MsgType::WatchCmd => self.0.handle_watch(device_id, v),
            MsgType::PerfCmd => self.0.handle_perf(device_id, v),
            MsgType::PowerCmd => self.0.handle_power(device_id, v),
            MsgType::FocusState => self.0.handle_focus(device_id, v),
            _ => self.0.handle_decision(device_id, v),
        }
        true
    }

    fn features(&self) -> Vec<String> {
        // 스위치가 꺼져 있어도 광고한다(폰이 "노트북에서 허용해 주세요"라고 이유를 알려 줄 수 있게).
        let mut v = vec![
            "watch".to_string(),
            "focus".to_string(),
            "approve".to_string(),
        ];
        if self.0.os.supported() {
            v.extend(["guard", "perf", "power"].map(String::from));
        }
        v
    }
}

#[cfg(test)]
#[path = "tools_b_tests.rs"]
mod tests;
