//! 안전한 동작 묶음(규격 2.33, MACRO_CMD 0x1421 / MACRO_STATE 0x1422, 기능 `macro_safe`).
//!
//! 키 입력을 몰래 기록하는 매크로가 아니다. 폰에서 **정해진 종류의 단계만** 고르거나 고쳐 만들고, 노트북은 그 단계만 실행한다.
//! 단계: 사이트 열기(http/https) · **노트북에서 미리 등록한 프로그램** 실행(이름으로만, 경로는 폰이 정하지 못함) ·
//! 창 위치 맞추기 · 허용 목록의 단축키 · 기다리기. 노트북의 스위치가 꺼져 있으면(기본) 아무것도 실행하지 않는다.
//! 단계마다 확인받기 옵션과 비상 정지(폰·노트북 화면)가 있다. 같은 Wi-Fi 직접 연결 전용(중계 불가).
use crate::capsule::R;
use crate::link::FrameHandler;
use crate::screen_source::Sink;
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex, MutexGuard};
use std::time::{Duration, Instant};

pub const FEATURE: &str = "macro_safe";
pub const MAX_MACROS: usize = 20;
pub const MAX_STEPS: usize = 30;
pub const MAX_NAME: usize = 40;
pub const MAX_WAIT_SECS: u32 = 60;
/// 한 번 실행의 최대 시간(넘으면 멈춘다).
pub const MAX_RUN: Duration = Duration::from_secs(300);
/// 확인받기에서 답을 기다리는 시간(넘으면 멈춘다).
pub const ASK_WAIT: Duration = Duration::from_secs(60);
pub const MAX_RUNS_PER_MIN: usize = 6;
pub const MAX_PROGRAMS: usize = 20;
/// 단계 사이에 두는 최소 간격(키 입력이 겹치지 않게).
const STEP_GAP_MS: u64 = 150;

/// 허용 단축키(소문자, 수정키 순서 ctrl+shift+alt+win). 엔터·Delete·Alt+F4·Win+R·Ctrl+W처럼 되돌리기 어려운 것은 없다.
pub const HOTKEYS: [&str; 20] = [
    "ctrl+c",
    "ctrl+v",
    "ctrl+x",
    "ctrl+z",
    "ctrl+y",
    "ctrl+a",
    "ctrl+f",
    "ctrl+s",
    "ctrl+t",
    "ctrl+n",
    "ctrl+tab",
    "ctrl+shift+tab",
    "win+d",
    "win+left",
    "win+right",
    "win+up",
    "win+down",
    "alt+tab",
    "f5",
    "esc",
];

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "t", rename_all = "snake_case")]
pub enum MStep {
    Url { url: String },
    Program { name: String },
    Layout { exe: String, title: String, rect: R },
    Hotkey { keys: String },
    Wait { secs: u32 },
}

impl MStep {
    pub fn label(&self) -> String {
        match self {
            MStep::Url { url } => format!("사이트 열기: {}", url.trim_start_matches("https://")),
            MStep::Program { name } => format!("프로그램 실행: {name}"),
            MStep::Layout { exe, .. } => format!("창 위치 맞추기: {exe}"),
            MStep::Hotkey { keys } => format!("단축키: {keys}"),
            MStep::Wait { secs } => format!("{secs}초 기다리기"),
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Macro {
    pub id: String,
    pub name: String,
    pub steps: Vec<MStep>,
}

/// 단축키 문구를 정리한다(소문자·공백 제거·수정키 순서). 허용 목록에 없으면 None.
pub fn norm_hotkey(s: &str) -> Option<String> {
    let low = s.to_lowercase().replace(' ', "");
    let mut mods = [false; 4];
    let mut key = None;
    for p in low.split('+') {
        match p {
            "ctrl" | "control" => mods[0] = true,
            "shift" => mods[1] = true,
            "alt" => mods[2] = true,
            "win" | "windows" | "meta" => mods[3] = true,
            "" => return None,
            k => {
                if key.replace(k).is_some() {
                    return None;
                }
            }
        }
    }
    let mut out = String::new();
    for (i, n) in ["ctrl", "shift", "alt", "win"].iter().enumerate() {
        if mods[i] {
            out.push_str(n);
            out.push('+');
        }
    }
    out.push_str(key?);
    HOTKEYS.contains(&out.as_str()).then_some(out)
}

/// 허용된 단축키의 가상 키 코드들(수정키 먼저).
pub fn hotkey_vks(norm: &str) -> Option<Vec<u16>> {
    if !HOTKEYS.contains(&norm) {
        return None;
    }
    let mut v = Vec::new();
    for p in norm.split('+') {
        v.push(match p {
            "ctrl" => 0x11,
            "shift" => 0x10,
            "alt" => 0x12,
            "win" => 0x5B,
            "left" => 0x25,
            "up" => 0x26,
            "right" => 0x27,
            "down" => 0x28,
            "tab" => 0x09,
            "esc" => 0x1B,
            "f5" => 0x74,
            k if k.len() == 1 && k.as_bytes()[0].is_ascii_lowercase() => {
                u16::from(k.as_bytes()[0].to_ascii_uppercase())
            }
            _ => return None,
        });
    }
    Some(v)
}

fn clean(s: &str, max: usize) -> String {
    s.chars()
        .map(|c| if c.is_control() { ' ' } else { c })
        .collect::<String>()
        .trim()
        .chars()
        .take(max)
        .collect()
}

fn plain_exe(s: &str) -> bool {
    let l = s.to_lowercase();
    l.len() <= 64
        && l.ends_with(".exe")
        && !l.contains(['/', '\\', ':', '"', '<', '>', '|', '*', '?'])
        && !l.starts_with('.')
}

fn rect_ok(r: &R) -> bool {
    r.r > r.l
        && r.b > r.t
        && r.r - r.l <= 20_000
        && r.b - r.t <= 20_000
        && [r.l, r.t, r.r, r.b].iter().all(|v| v.abs() <= 40_000)
}

/// 폰이 보낸 묶음을 검사해 정리한다. 이유는 쉬운 말.
pub fn validate(m: &Macro) -> Result<Macro, String> {
    let id = m.id.trim();
    if id.is_empty()
        || id.len() > 40
        || !id
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
    {
        return Err("묶음 번호가 올바르지 않아요.".into());
    }
    let name = clean(&m.name, MAX_NAME);
    if name.is_empty() {
        return Err("이름을 써 주세요.".into());
    }
    if m.steps.is_empty() || m.steps.len() > MAX_STEPS {
        return Err(format!("단계는 1~{MAX_STEPS}개예요."));
    }
    let mut steps = Vec::new();
    for (i, s) in m.steps.iter().enumerate() {
        let n = i + 1;
        steps.push(match s {
            MStep::Url { url } => {
                if !crate::cmd::valid_url(url.trim()) {
                    return Err(format!("{n}번째: http/https 주소만 쓸 수 있어요."));
                }
                MStep::Url {
                    url: url.trim().to_string(),
                }
            }
            MStep::Program { name } => {
                let nm = clean(name, 40);
                if nm.is_empty() {
                    return Err(format!("{n}번째: 프로그램 이름이 비었어요."));
                }
                MStep::Program { name: nm }
            }
            MStep::Layout { exe, title, rect } => {
                if !plain_exe(exe) || !rect_ok(rect) {
                    return Err(format!("{n}번째: 창 위치 값이 올바르지 않아요."));
                }
                MStep::Layout {
                    exe: exe.to_lowercase(),
                    title: clean(title, 80),
                    rect: *rect,
                }
            }
            MStep::Hotkey { keys } => {
                let Some(k) = norm_hotkey(keys) else {
                    return Err(format!("{n}번째: 허용되지 않은 단축키예요."));
                };
                MStep::Hotkey { keys: k }
            }
            MStep::Wait { secs } => {
                if !(1..=MAX_WAIT_SECS).contains(secs) {
                    return Err(format!("{n}번째: 기다리는 시간은 1~{MAX_WAIT_SECS}초예요."));
                }
                MStep::Wait { secs: *secs }
            }
        });
    }
    Ok(Macro {
        id: id.to_string(),
        name,
        steps,
    })
}

/// 노트북 OS 일(시험에서는 가짜).
pub trait MacroOs: Send + Sync {
    /// 실행할 수 있는 OS인가(Windows만: 단축키·창 맞추기 때문).
    fn supported(&self) -> bool;
    fn open_url(&self, url: &str) -> Result<(), String>;
    /// 노트북에서 등록한 프로그램을 실행한다(경로는 호출한 쪽이 등록 목록에서 찾은 것).
    fn launch(&self, path: &str) -> Result<(), String>;
    fn hotkey(&self, vks: &[u16]) -> bool;
    /// 창을 찾아 위치를 맞춘다. 창이 없으면 Ok(false).
    fn place(&self, exe: &str, title: &str, rect: R) -> Result<bool, String>;
    fn sleep_ms(&self, ms: u64) {
        std::thread::sleep(Duration::from_millis(ms));
    }
}

/// 묶음·등록 프로그램 저장소(JSON 한 파일).
pub trait MacroStore: Send + Sync {
    fn load(&self) -> Option<String>;
    fn save(&self, text: &str) -> bool;
}

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

#[derive(Serialize, Deserialize, Default)]
struct Saved {
    macros: Vec<Macro>,
    /// (이름, 실행 파일 전체 경로). 노트북 화면에서만 바꾼다.
    programs: Vec<(String, String)>,
}

#[derive(Default)]
struct RunCtl {
    /// 실행을 시작한 기기: 확인받기 답은 이 기기만 낼 수 있다(다른 폰이 대신 승인하지 못하게). 정지는 누구나 된다.
    device: String,
    stop: AtomicBool,
    /// 확인받기 답: None 대기, Some(true) 계속, Some(false) 건너뜀.
    answer: Mutex<Option<bool>>,
    cv: Condvar,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct MacroView {
    pub enabled: bool,
    pub supported: bool,
    pub macros: usize,
    pub programs: Vec<String>,
    pub running: Option<String>,
    pub last: String,
}

pub struct MacroService {
    os: Arc<dyn MacroOs>,
    sink: Arc<dyn Sink>,
    store: Mutex<Option<Arc<dyn MacroStore>>>,
    enabled: AtomicBool,
    data: Mutex<Saved>,
    run: Mutex<Option<(String, Arc<RunCtl>)>>,
    recent: Mutex<VecDeque<Instant>>,
    last: Mutex<String>,
}

impl MacroService {
    pub fn new(os: Arc<dyn MacroOs>, sink: Arc<dyn Sink>) -> Arc<Self> {
        Arc::new(MacroService {
            os,
            sink,
            store: Mutex::new(None),
            enabled: AtomicBool::new(false),
            data: Mutex::new(Saved::default()),
            run: Mutex::new(None),
            recent: Mutex::new(VecDeque::new()),
            last: Mutex::new(String::new()),
        })
    }

    pub fn attach_store(&self, s: Arc<dyn MacroStore>) {
        if let Some(t) = s.load() {
            if let Ok(d) = serde_json::from_str::<Saved>(&t) {
                *lock(&self.data) = d;
            }
        }
        *lock(&self.store) = Some(s);
    }
    pub fn enabled(&self) -> bool {
        self.enabled.load(Ordering::SeqCst)
    }
    /// 끄면 돌고 있는 묶음도 멈춘다.
    pub fn set_enabled(&self, on: bool) {
        self.enabled.store(on, Ordering::SeqCst);
        if !on {
            self.stop();
        }
    }
    /// 비상 정지(노트북 화면 버튼·폰의 정지).
    pub fn stop(&self) {
        if let Some((_, c)) = lock(&self.run).as_ref() {
            c.stop.store(true, Ordering::SeqCst);
            c.cv.notify_all();
        }
    }
    /// 노트북 화면에서 등록 프로그램을 정한다. 실행 파일(.exe)의 절대 경로만 받는다.
    pub fn set_programs(&self, list: Vec<(String, String)>) -> Result<(), String> {
        let mut out: Vec<(String, String)> = Vec::new();
        for (n, p) in list {
            let n = clean(&n, 40);
            let p = p.trim().to_string();
            if n.is_empty() || p.is_empty() {
                continue;
            }
            let lower = p.to_lowercase();
            if !lower.ends_with(".exe")
                || p.contains(['"', '<', '>', '|', '*', '?'])
                || !std::path::Path::new(&p).is_absolute()
            {
                return Err(format!(
                    "'{n}': 실행 파일(.exe)의 전체 경로만 등록할 수 있어요."
                ));
            }
            if out.iter().any(|(x, _)| x == &n) {
                return Err(format!("'{n}' 이름이 겹쳐요."));
            }
            out.push((n, p));
        }
        if out.len() > MAX_PROGRAMS {
            return Err(format!("프로그램은 {MAX_PROGRAMS}개까지예요."));
        }
        lock(&self.data).programs = out;
        self.persist();
        Ok(())
    }
    pub fn programs(&self) -> Vec<(String, String)> {
        lock(&self.data).programs.clone()
    }
    pub fn view(&self) -> MacroView {
        let d = lock(&self.data);
        MacroView {
            enabled: self.enabled(),
            supported: self.os.supported(),
            macros: d.macros.len(),
            programs: d.programs.iter().map(|(n, _)| n.clone()).collect(),
            running: lock(&self.run).as_ref().map(|(n, _)| n.clone()),
            last: lock(&self.last).clone(),
        }
    }
    fn persist(&self) {
        let s = lock(&self.store).clone();
        if let Some(s) = s {
            if let Ok(t) = serde_json::to_string(&*lock(&self.data)) {
                let _ = s.save(&t);
            }
        }
    }
    fn rate_ok(&self) -> bool {
        let now = Instant::now();
        let mut r = lock(&self.recent);
        while r
            .front()
            .is_some_and(|t| now.duration_since(*t) > Duration::from_secs(60))
        {
            r.pop_front();
        }
        if r.len() >= MAX_RUNS_PER_MIN {
            return false;
        }
        r.push_back(now);
        true
    }
    fn say(&self, s: &str) {
        *lock(&self.last) = s.to_string();
    }

    fn send(&self, device: &str, v: Value) {
        self.sink.send_ctl(
            device,
            MsgType::MacroState,
            Message::Other(MsgType::MacroState, v),
        );
    }

    fn list_body(&self, req: &str) -> Value {
        let d = lock(&self.data);
        json!({
            "req": req, "op": "list", "ok": true,
            "enabled": self.enabled(), "supported": self.os.supported(),
            "macros": d.macros,
            "programs": d.programs.iter().map(|(n, _)| n.clone()).collect::<Vec<_>>(),
            "hotkeys": HOTKEYS,
            "running": lock(&self.run).as_ref().map(|(n, _)| n.clone()),
        })
    }

    /// 폰의 요청 하나. 답은 `MacroState`로 보낸다(실행 중 진행도 같은 종류로 이어서 보낸다).
    pub fn handle(self: &Arc<Self>, device: &str, v: &Value) {
        let req = v.get("req").and_then(Value::as_str).unwrap_or("");
        if req.is_empty() || req.len() > 64 {
            return;
        }
        let op = v.get("op").and_then(Value::as_str).unwrap_or("");
        let fail = |why: &str| json!({"req": req, "op": op, "ok": false, "status": "invalid", "message": why});
        // 비상 정지는 스위치와 상관없이 항상 먹는다.
        if op == "stop" {
            self.stop();
            self.send(
                device,
                json!({"req": req, "op": "stop", "ok": true, "message": "멈췄어요."}),
            );
            return;
        }
        if !self.enabled() {
            self.send(
                device,
                json!({"req": req, "op": op, "ok": false, "status": "disabled",
                    "message": "노트북에서 '폰이 동작 묶음을 실행하도록 허용'이 꺼져 있어요(기본 꺼짐)."}),
            );
            return;
        }
        match op {
            "list" => self.send(device, self.list_body(req)),
            "put" => {
                let Some(m) = v
                    .get("macro")
                    .and_then(|m| serde_json::from_value::<Macro>(m.clone()).ok())
                else {
                    return self.send(device, fail("묶음 형식이 올바르지 않아요."));
                };
                let m = match validate(&m) {
                    Ok(m) => m,
                    Err(e) => return self.send(device, fail(&e)),
                };
                {
                    let mut d = lock(&self.data);
                    if let Some(x) = d.macros.iter_mut().find(|x| x.id == m.id) {
                        *x = m;
                    } else if d.macros.len() >= MAX_MACROS {
                        drop(d);
                        return self.send(device, fail(&format!("묶음은 {MAX_MACROS}개까지예요.")));
                    } else {
                        d.macros.push(m);
                    }
                }
                self.persist();
                self.send(device, self.list_body(req));
            }
            "delete" => {
                let id = v.get("id").and_then(Value::as_str).unwrap_or("");
                lock(&self.data).macros.retain(|m| m.id != id);
                self.persist();
                self.send(device, self.list_body(req));
            }
            "answer" => {
                let go = v.get("go").and_then(Value::as_bool).unwrap_or(false);
                let mut allowed = true;
                if let Some((_, c)) = lock(&self.run).as_ref() {
                    if c.device.eq_ignore_ascii_case(device) {
                        *lock(&c.answer) = Some(go);
                        c.cv.notify_all();
                    } else {
                        allowed = false;
                    }
                }
                if !allowed {
                    return self.send(device, fail("이 실행을 시작한 기기만 승인할 수 있어요."));
                }
                self.send(device, json!({"req": req, "op": "answer", "ok": true}));
            }
            "run" => self.start(device, req, v),
            _ => self.send(device, fail("알 수 없는 요청이에요.")),
        }
    }

    fn start(self: &Arc<Self>, device: &str, req: &str, v: &Value) {
        let id = v.get("id").and_then(Value::as_str).unwrap_or("");
        let ask = v.get("ask").and_then(Value::as_bool).unwrap_or(false);
        let deny = |status: &str, msg: &str| json!({"req": req, "op": "run", "ok": false, "status": status, "message": msg});
        if !self.os.supported() {
            return self.send(
                device,
                deny(
                    "unsupported",
                    "이 노트북은 동작 묶음을 지원하지 않아요(Windows만).",
                ),
            );
        }
        let Some(m) = lock(&self.data).macros.iter().find(|m| m.id == id).cloned() else {
            return self.send(device, deny("missing", "그 묶음이 없어요."));
        };
        if !self.rate_ok() {
            return self.send(
                device,
                deny("rate", "너무 자주 실행했어요. 잠시 뒤에 다시 해 주세요."),
            );
        }
        let ctl = Arc::new(RunCtl {
            device: device.to_string(),
            ..Default::default()
        });
        {
            let mut r = lock(&self.run);
            if r.is_some() {
                drop(r);
                return self.send(device, deny("busy", "다른 묶음을 실행 중이에요."));
            }
            *r = Some((m.name.clone(), ctl.clone()));
        }
        self.send(device, json!({"req": req, "op": "run", "ok": true, "state": "started", "total": m.steps.len()}));
        let me = self.clone();
        let (d, rq) = (device.to_string(), req.to_string());
        let _ = std::thread::Builder::new()
            .name("lb-macro".into())
            .spawn(move || {
                let end = me.exec(&d, &rq, &m, ask, &ctl);
                *lock(&me.run) = None;
                me.say(&end);
            });
    }

    /// 묶음을 실행한다(동기). 끝 문구를 돌려주고 폰에는 진행·끝을 보낸다.
    fn exec(&self, device: &str, req: &str, m: &Macro, ask: bool, ctl: &RunCtl) -> String {
        let started = Instant::now();
        let total = m.steps.len();
        let prog = |idx: usize, state: &str, text: &str| {
            self.send(
                device,
                json!({"req": req, "op": "state", "state": state, "idx": idx, "total": total, "message": text}),
            );
        };
        let mut done = 0usize;
        let mut skipped = 0usize;
        for (i, s) in m.steps.iter().enumerate() {
            let idx = i + 1;
            if ctl.stop.load(Ordering::SeqCst) || !self.enabled() {
                return self.finish(
                    device,
                    req,
                    "stopped",
                    &format!("멈췄어요({done}단계 실행)."),
                );
            }
            if started.elapsed() > MAX_RUN {
                return self.finish(device, req, "stopped", "너무 오래 걸려 멈췄어요.");
            }
            if ask {
                *lock(&ctl.answer) = None;
                prog(
                    idx,
                    "asking",
                    &format!("{idx}/{total} {} — 실행할까요?", s.label()),
                );
                match self.wait_answer(ctl) {
                    Some(true) => {}
                    Some(false) => {
                        skipped += 1;
                        continue;
                    }
                    None => {
                        return self.finish(device, req, "stopped", "답이 없거나 멈춰서 끝냈어요.");
                    }
                }
            }
            prog(idx, "running", &format!("{idx}/{total} {}", s.label()));
            match self.step(s, ctl) {
                Ok(true) => done += 1,
                Ok(false) => skipped += 1,
                Err(_) if ctl.stop.load(Ordering::SeqCst) => {
                    return self.finish(
                        device,
                        req,
                        "stopped",
                        &format!("멈췄어요({done}단계 실행)."),
                    );
                }
                Err(e) => {
                    return self.finish(
                        device,
                        req,
                        "failed",
                        &format!("{idx}번째 단계에서 멈췄어요: {e}"),
                    );
                }
            }
            self.os.sleep_ms(STEP_GAP_MS);
        }
        self.finish(
            device,
            req,
            "done",
            &format!("끝났어요. {done}단계 실행, {skipped}단계 건너뜀."),
        )
    }

    fn finish(&self, device: &str, req: &str, state: &str, text: &str) -> String {
        self.send(
            device,
            json!({"req": req, "op": "state", "state": state, "message": text, "final": true}),
        );
        text.to_string()
    }

    fn wait_answer(&self, ctl: &RunCtl) -> Option<bool> {
        let end = Instant::now() + ASK_WAIT;
        let mut a = lock(&ctl.answer);
        loop {
            if ctl.stop.load(Ordering::SeqCst) {
                return None;
            }
            if let Some(g) = a.take() {
                return Some(g);
            }
            let left = end.saturating_duration_since(Instant::now());
            if left.is_zero() {
                return None;
            }
            a = ctl
                .cv
                .wait_timeout(a, left.min(Duration::from_millis(500)))
                .unwrap_or_else(|e| e.into_inner())
                .0;
        }
    }

    /// 한 단계. Ok(true) 했다, Ok(false) 건너뜀(창 없음 등), Err 멈춤.
    fn step(&self, s: &MStep, ctl: &RunCtl) -> Result<bool, String> {
        match s {
            MStep::Url { url } => {
                if !crate::cmd::valid_url(url) {
                    return Err("열 수 없는 주소예요.".into());
                }
                self.os.open_url(url).map(|_| true)
            }
            MStep::Program { name } => {
                let path = lock(&self.data)
                    .programs
                    .iter()
                    .find(|(n, _)| n == name)
                    .map(|(_, p)| p.clone());
                let Some(p) = path else {
                    return Err(format!("'{name}'은 노트북에 등록되지 않은 프로그램이에요."));
                };
                self.os.launch(&p).map(|_| true)
            }
            MStep::Layout { exe, title, rect } => {
                // 창이 늦게 뜰 수 있어 몇 번 다시 본다(정지는 바로 먹는다).
                for _ in 0..6 {
                    if ctl.stop.load(Ordering::SeqCst) {
                        return Err("멈췄어요.".into());
                    }
                    if self.os.place(exe, title, *rect)? {
                        return Ok(true);
                    }
                    self.os.sleep_ms(500);
                }
                Ok(false)
            }
            MStep::Hotkey { keys } => {
                let Some(vks) = norm_hotkey(keys).and_then(|k| hotkey_vks(&k)) else {
                    return Err("허용되지 않은 단축키예요.".into());
                };
                if self.os.hotkey(&vks) {
                    Ok(true)
                } else {
                    Err("단축키를 보내지 못했어요.".into())
                }
            }
            MStep::Wait { secs } => {
                // 1초씩 쪼개 기다려 정지가 곧바로 먹게 한다.
                for _ in 0..*secs {
                    if ctl.stop.load(Ordering::SeqCst) {
                        return Err("멈췄어요.".into());
                    }
                    self.os.sleep_ms(1000);
                }
                Ok(true)
            }
        }
    }
}

pub struct MacroHandler(pub Arc<MacroService>);

impl FrameHandler for MacroHandler {
    fn on_frame(&self, device_id: &str, t: MsgType, f: Flags, _rid: u64, m: &Message) -> bool {
        if t != MsgType::MacroCmd {
            return false;
        }
        let Message::Other(_, v) = m else {
            return true;
        };
        if !f.is_response() {
            self.0.handle(device_id, v);
        }
        true
    }
    fn features(&self) -> Vec<String> {
        vec![FEATURE.to_string()]
    }
}

#[cfg(test)]
#[path = "macro_safe_tests.rs"]
mod tests;
