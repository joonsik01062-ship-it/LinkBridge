use super::*;
use crate::link::FrameHandler;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, AtomicUsize, Ordering};

#[derive(Default)]
struct Cap {
    msgs: Mutex<Vec<(MsgType, Value)>>,
    offline: AtomicBool,
}
impl Sink for Cap {
    fn send_ctl(&self, _d: &str, t: MsgType, m: Message) -> bool {
        if self.offline.load(Ordering::SeqCst) {
            return false;
        }
        if let Message::Other(_, v) = m {
            lock(&self.msgs).push((t, v));
        }
        true
    }
    fn send_data(&self, _d: &str, _b: Vec<u8>) -> bool {
        true
    }
    fn set_fast(&self, _on: bool) {}
}
impl Cap {
    fn last(&self) -> (MsgType, Value) {
        lock(&self.msgs).last().cloned().expect("응답 없음")
    }
    fn count(&self) -> usize {
        lock(&self.msgs).len()
    }
    fn of(&self, t: MsgType) -> Vec<Value> {
        lock(&self.msgs)
            .iter()
            .filter(|(x, _)| *x == t)
            .map(|(_, v)| v.clone())
            .collect()
    }
}

#[derive(Default)]
struct Ui {
    logs: Mutex<Vec<String>>,
    paused: Mutex<Vec<bool>>,
    attention: AtomicUsize,
}
impl ToolsUi for Ui {
    fn log(&self, t: &str) {
        lock(&self.logs).push(t.to_string());
    }
    fn attention(&self) {
        self.attention.fetch_add(1, Ordering::SeqCst);
    }
    fn mirror_paused(&self, p: bool) {
        lock(&self.paused).push(p);
    }
}

struct Os {
    supported: bool,
    cursor: Mutex<Option<(i32, i32)>>,
    power: Mutex<Option<Power>>,
    locked: AtomicU32,
    procs: Mutex<Vec<ProcSample>>,
    /// 호출마다 CPU 시간을 이만큼 늘린다(표본 차이를 만든다).
    cpu_step: AtomicU32,
    closed: Mutex<Vec<u32>>,
    killed: Mutex<Vec<u32>>,
    windows_of: Mutex<HashSet<u32>>,
    clip: Mutex<Option<String>>,
    tabs: Mutex<Vec<(String, String)>>,
    files: Mutex<Option<Vec<FileEntry>>>,
    minute: Mutex<Option<u16>>,
    cpu: Mutex<Option<(u64, u64)>>,
    wall: AtomicU64,
    toast_sup: AtomicBool,
    toast: Mutex<Option<u32>>,
    toast_write_ok: AtomicBool,
    toast_writes: Mutex<Vec<Option<u32>>>,
    /// 쓰기 직전에 이 저장소에 기록이 이미 있었는지 확인하기 위한 연결.
    guard_store: Mutex<Option<Arc<MemStore>>>,
    wrote_without_record: AtomicBool,
}
impl Os {
    fn new() -> Arc<Os> {
        Arc::new(Os {
            supported: true,
            cursor: Mutex::new(Some((100, 100))),
            power: Mutex::new(Some(Power {
                percent: Some(80),
                ac: Some(true),
                charging: true,
            })),
            locked: AtomicU32::new(0),
            procs: Mutex::new(vec![]),
            cpu_step: AtomicU32::new(0),
            closed: Mutex::new(vec![]),
            killed: Mutex::new(vec![]),
            windows_of: Mutex::new(HashSet::new()),
            clip: Mutex::new(None),
            tabs: Mutex::new(vec![]),
            files: Mutex::new(Some(vec![])),
            minute: Mutex::new(Some(600)),
            cpu: Mutex::new(Some((0, 0))),
            wall: AtomicU64::new(1_000_000),
            toast_sup: AtomicBool::new(true),
            toast: Mutex::new(Some(1)),
            toast_write_ok: AtomicBool::new(true),
            toast_writes: Mutex::new(vec![]),
            guard_store: Mutex::new(None),
            wrote_without_record: AtomicBool::new(false),
        })
    }
    fn set_cursor(&self, x: i32, y: i32) {
        *lock(&self.cursor) = Some((x, y));
    }
    fn set_power(&self, percent: u8, ac: bool) {
        *lock(&self.power) = Some(Power {
            percent: Some(percent),
            ac: Some(ac),
            charging: ac,
        });
    }
    fn add_proc(&self, pid: u32, name: &str, mem_kb: u64) {
        lock(&self.procs).push(ProcSample {
            pid,
            name: name.into(),
            mem_kb,
            cpu_100ns: 0,
        });
    }
}
impl ToolsOs for Os {
    fn supported(&self) -> bool {
        self.supported
    }
    fn cursor(&self) -> Option<(i32, i32)> {
        *lock(&self.cursor)
    }
    fn power(&self) -> Option<Power> {
        *lock(&self.power)
    }
    fn lock_screen(&self) -> bool {
        self.locked.fetch_add(1, Ordering::SeqCst);
        true
    }
    fn processes(&self) -> Vec<ProcSample> {
        let step = u64::from(self.cpu_step.load(Ordering::SeqCst));
        let mut g = lock(&self.procs);
        for p in g.iter_mut() {
            // 이름이 hog 인 프로그램만 CPU 를 쓴다.
            if p.name == "hog.exe" {
                p.cpu_100ns += step;
            }
        }
        g.clone()
    }
    fn close_windows(&self, pid: u32) -> usize {
        lock(&self.closed).push(pid);
        usize::from(lock(&self.windows_of).contains(&pid))
    }
    fn terminate(&self, pid: u32) -> bool {
        lock(&self.killed).push(pid);
        true
    }
    fn clipboard(&self) -> Option<String> {
        lock(&self.clip).clone()
    }
    fn browser_titles(&self) -> Vec<String> {
        vec!["공부 - Chrome".into()]
    }
    fn tabs(&self) -> Vec<(String, String)> {
        lock(&self.tabs).clone()
    }
    fn downloads(&self) -> Option<Vec<FileEntry>> {
        lock(&self.files).clone()
    }
    fn self_pid(&self) -> u32 {
        4242
    }
    fn local_minute(&self) -> Option<u16> {
        *lock(&self.minute)
    }
    fn cpu_times(&self) -> Option<(u64, u64)> {
        *lock(&self.cpu)
    }
    fn wall_ms(&self) -> u64 {
        self.wall.fetch_add(1000, Ordering::SeqCst)
    }
    fn toast_supported(&self) -> bool {
        self.toast_sup.load(Ordering::SeqCst)
    }
    fn toast_read(&self) -> Option<Option<u32>> {
        Some(*lock(&self.toast))
    }
    fn toast_write(&self, v: Option<u32>) -> bool {
        if !self.toast_write_ok.load(Ordering::SeqCst) {
            return false;
        }
        // 원래 값을 먼저 기록하지 않고 바꾸려 하면 표시한다(0으로 끄는 쓰기만 검사).
        if v == Some(0) {
            let rec = lock(&self.guard_store)
                .as_ref()
                .is_some_and(|st| st.load("toast").is_some());
            if !rec {
                self.wrote_without_record.store(true, Ordering::SeqCst);
            }
        }
        *lock(&self.toast) = v;
        lock(&self.toast_writes).push(v);
        true
    }
}

#[derive(Default)]
struct MemStore {
    map: Mutex<HashMap<String, String>>,
    fail_save: AtomicBool,
}
impl ToolsStore for MemStore {
    fn load(&self, k: &str) -> Option<String> {
        lock(&self.map).get(k).cloned()
    }
    fn save(&self, k: &str, t: Option<&str>) -> bool {
        if self.fail_save.load(Ordering::SeqCst) {
            return false;
        }
        match t {
            Some(t) => lock(&self.map).insert(k.to_string(), t.to_string()),
            None => lock(&self.map).remove(k),
        };
        true
    }
}

fn svc_with(allow: Allow, os: Arc<Os>) -> (Arc<ToolsService>, Arc<Cap>, Arc<Ui>) {
    let cap = Arc::new(Cap::default());
    let ui = Arc::new(Ui::default());
    let s = ToolsService::build(os, cap.clone(), ui.clone(), allow, Duration::ZERO, true);
    (s, cap, ui)
}

fn all_on() -> Allow {
    Allow {
        guard: true,
        watch: true,
        perf: true,
        kill: true,
        power: true,
        rescue: true,
        focus: true,
        approve: true,
        ..Allow::default()
    }
}

fn handle(s: &Arc<ToolsService>, t: MsgType, v: Value) {
    let h = ToolsHandler(s.clone());
    assert!(h.on_frame("dev1", t, Flags::control(), 1, &Message::Other(t, v)));
}

const DEV: &str = "dev1";

// ───────────────────── 공통 ─────────────────────

#[test]
fn everything_is_off_by_default_and_replies_disabled() {
    let os = Os::new();
    let (s, cap, _) = svc_with(Allow::default(), os.clone());
    assert_eq!(s.allow(), Allow::default());
    for (t, reply) in [
        (MsgType::GuardCmd, MsgType::GuardState),
        (MsgType::WatchCmd, MsgType::WatchState),
        (MsgType::PerfCmd, MsgType::PerfState),
        (MsgType::PowerCmd, MsgType::PowerState),
    ] {
        handle(&s, t, json!({"req": "r1", "cmd": "arm"}));
        let (rt, v) = cap.last();
        assert_eq!(rt, reply);
        assert_eq!(v["error"], "disabled", "{t:?}");
        assert_eq!(v["req"], "r1");
    }
    assert!(!s.view().guard_armed);
    assert_eq!(os.locked.load(Ordering::SeqCst), 0);
    // 집중 모드는 꺼져 있으면 알림 미러링을 건드리지 않는다.
    let (s2, cap2, ui2) = svc_with(Allow::default(), Os::new());
    handle(&s2, MsgType::FocusState, json!({"active": true}));
    assert_eq!(cap2.last().1["error"], "disabled");
    assert!(lock(&ui2.paused).is_empty());
    // 승인 요청도 꺼져 있으면 보내지 않는다.
    assert_eq!(s2.request_approval(DEV, "t", "d", None), Err("disabled"));
    assert_eq!(cap2.of(MsgType::ApprovalRequest).len(), 0);
}

#[test]
fn unsupported_os_reports_unsupported_and_hides_features() {
    let os = Arc::new(Os {
        supported: false,
        ..Arc::try_unwrap(Os::new()).ok().expect("unique")
    });
    let (s, cap, _) = svc_with(all_on(), os);
    handle(&s, MsgType::GuardCmd, json!({"cmd": "arm"}));
    assert_eq!(cap.last().1["error"], "unsupported");
    handle(&s, MsgType::PerfCmd, json!({"cmd": "list"}));
    assert_eq!(cap.last().1["error"], "unsupported");
    handle(&s, MsgType::WatchCmd, json!({"cmd": "list"}));
    assert_eq!(cap.last().1["error"], "unsupported");
    let f = ToolsHandler(s.clone()).features();
    assert!(f.contains(&"focus".to_string()) && f.contains(&"approve".to_string()));
    assert!(!f.contains(&"guard".to_string()) && !f.contains(&"perf".to_string()));
}

#[test]
fn handler_ignores_other_types_and_responses() {
    let (s, cap, _) = svc_with(all_on(), Os::new());
    let h = ToolsHandler(s.clone());
    let m = Message::Other(MsgType::LayoutUndo, json!({}));
    assert!(!h.on_frame(DEV, MsgType::LayoutUndo, Flags::control(), 1, &m));
    // 응답 비트가 붙은 요청은 처리한 것으로 치되 아무 일도 하지 않는다.
    let m = Message::Other(MsgType::GuardCmd, json!({"cmd": "arm"}));
    let mut f = Flags::control();
    f = Flags(f.0 | lb_core::frame::FLAG_RESPONSE);
    assert!(h.on_frame(DEV, MsgType::GuardCmd, f, 1, &m));
    assert_eq!(cap.count(), 0);
    assert!(!s.view().guard_armed);
}

#[test]
fn turning_a_switch_off_stops_what_it_started() {
    let os = Os::new();
    os.add_proc(10, "build.exe", 100);
    let (s, cap, ui) = svc_with(all_on(), os);
    handle(&s, MsgType::GuardCmd, json!({"cmd": "arm"}));
    handle(
        &s,
        MsgType::WatchCmd,
        json!({"cmd": "add_proc", "name": "build.exe"}),
    );
    handle(&s, MsgType::FocusState, json!({"active": true}));
    assert!(s.view().guard_armed && s.view().focus_active && s.view().watches.len() == 1);
    assert!(
        s.set_allow("guard", false) && s.set_allow("watch", false) && s.set_allow("focus", false)
    );
    let v = s.view();
    assert!(!v.guard_armed && !v.focus_active && v.watches.is_empty());
    assert_eq!(*lock(&ui.paused), vec![true, false]);
    assert!(!s.set_allow("nonsense", true));
    // 승인 대기 중에 스위치를 끄면 폰의 승인 창도 닫힌다.
    let id = s.request_approval(DEV, "파일 받기", "x", None).unwrap();
    assert!(s.set_allow("approve", false));
    assert_eq!(s.approval_state(&id), Some(ApprovalState::Cancelled));
    assert_eq!(cap.of(MsgType::ApprovalCancel).len(), 1);
}

// ───────────────────── 지킴이 ─────────────────────

fn arm(s: &Arc<ToolsService>, extra: Value) {
    let mut v = json!({"req": "g", "cmd": "arm"});
    for (k, x) in extra.as_object().unwrap() {
        v[k] = x.clone();
    }
    handle(s, MsgType::GuardCmd, v);
}

/// 켠 직후 2초 안정화 시간을 지나게 한다. 이후 시각의 기준을 돌려준다.
fn settle(s: &Arc<ToolsService>) -> Instant {
    let t0 = Instant::now();
    for i in 0..12 {
        s.tick_guard(t0 + Duration::from_millis(250 * i));
    }
    t0 + Duration::from_millis(250 * 12)
}

#[test]
fn guard_stays_quiet_when_nothing_happens() {
    let os = Os::new();
    let (s, cap, _) = svc_with(all_on(), os.clone());
    arm(&s, json!({}));
    assert_eq!(cap.last().1["armed"], true);
    let t = settle(&s);
    // 잘못 울린 횟수 0: 가만히 있거나 한계 안의 떨림은 울리지 않는다.
    for i in 0..400 {
        if i % 7 == 0 {
            os.set_cursor(100 + (i % 20) as i32, 100 - (i % 15) as i32);
        }
        s.tick_guard(t + Duration::from_millis(250 * i));
    }
    assert_eq!(s.view().guard_alarms, 0);
    assert_eq!(os.locked.load(Ordering::SeqCst), 0);
    assert_eq!(cap.count(), 1);
}

#[test]
fn guard_mouse_move_alarms_then_locks_after_three_seconds() {
    let os = Os::new();
    let (s, cap, ui) = svc_with(all_on(), os.clone());
    arm(&s, json!({}));
    let t = settle(&s);
    os.set_cursor(400, 300);
    s.tick_guard(t);
    let (ty, v) = cap.last();
    assert_eq!(ty, MsgType::GuardState);
    assert_eq!(v["alarm"]["kind"], "mouse");
    assert_eq!(v["alarm"]["locked"], false);
    assert!(v["alarm"]["lock_in_ms"].as_u64().unwrap() <= 3000);
    assert_eq!(
        os.locked.load(Ordering::SeqCst),
        0,
        "3초 전에는 잠그지 않는다"
    );
    assert!(ui.attention.load(Ordering::SeqCst) >= 1);
    s.tick_guard(t + Duration::from_millis(2900));
    assert_eq!(os.locked.load(Ordering::SeqCst), 0);
    s.tick_guard(t + Duration::from_millis(3100));
    assert_eq!(os.locked.load(Ordering::SeqCst), 1);
    assert_eq!(cap.last().1["alarm"]["locked"], true);
    // 한 번 울린 뒤 계속 움직여도 알림·잠금이 반복되지 않는다(한 번에 한 번).
    os.set_cursor(10, 10);
    for i in 0..30 {
        s.tick_guard(t + Duration::from_millis(3200 + 250 * i));
    }
    assert_eq!(os.locked.load(Ordering::SeqCst), 1);
    assert_eq!(s.view().guard_alarms, 1);
}

#[test]
fn guard_cancel_within_three_seconds_prevents_lock() {
    let os = Os::new();
    let (s, cap, _) = svc_with(all_on(), os.clone());
    arm(&s, json!({}));
    let t = settle(&s);
    os.set_cursor(500, 500);
    s.tick_guard(t);
    handle(&s, MsgType::GuardCmd, json!({"req": "c", "cmd": "cancel"}));
    assert_eq!(cap.last().1["alarm"]["lock_in_ms"], Value::Null);
    s.tick_guard(t + Duration::from_secs(5));
    assert_eq!(os.locked.load(Ordering::SeqCst), 0);
}

#[test]
fn guard_power_unplug_alarms_and_lock_option_off_never_locks() {
    let os = Os::new();
    let (s, cap, _) = svc_with(all_on(), os.clone());
    arm(&s, json!({"mouse": false, "lock": false}));
    let t = settle(&s);
    os.set_cursor(900, 900); // 마우스 감지는 껐다.
    s.tick_guard(t);
    assert_eq!(s.view().guard_alarms, 0);
    os.set_power(80, false);
    s.tick_guard(t + Duration::from_millis(250));
    assert_eq!(cap.last().1["alarm"]["kind"], "power");
    s.tick_guard(t + Duration::from_secs(9));
    assert_eq!(os.locked.load(Ordering::SeqCst), 0);
}

#[test]
fn guard_power_watch_off_when_started_on_battery() {
    let os = Os::new();
    os.set_power(60, false);
    let (s, cap, _) = svc_with(all_on(), os);
    arm(&s, json!({}));
    assert_eq!(cap.last().1["power_watch"], false);
}

#[test]
fn guard_locks_immediately_when_phone_is_unreachable() {
    let os = Os::new();
    let (s, cap, _) = svc_with(all_on(), os.clone());
    arm(&s, json!({}));
    let t = settle(&s);
    cap.offline.store(true, Ordering::SeqCst);
    os.set_cursor(700, 10);
    s.tick_guard(t);
    s.tick_guard(t + Duration::from_millis(250));
    assert_eq!(os.locked.load(Ordering::SeqCst), 1);
}

#[test]
fn guard_sensitivity_and_validation() {
    assert!(mouse_threshold(1) > mouse_threshold(2) && mouse_threshold(2) > mouse_threshold(3));
    let os = Os::new();
    let (s, cap, _) = svc_with(all_on(), os.clone());
    arm(&s, json!({"sens": 9}));
    assert_eq!(cap.last().1["error"], "invalid");
    arm(&s, json!({"mouse": false, "power": false}));
    assert_eq!(cap.last().1["error"], "invalid");
    assert!(!s.view().guard_armed);
    arm(&s, json!({"sens": 3}));
    let t = settle(&s);
    os.set_cursor(100 + 15, 100); // 예민(10px)일 때만 울리는 크기.
    s.tick_guard(t);
    assert_eq!(s.view().guard_alarms, 1);
    handle(&s, MsgType::GuardCmd, json!({"cmd": "disarm"}));
    assert!(!s.view().guard_armed);
    handle(&s, MsgType::GuardCmd, json!({"cmd": "weird"}));
    assert_eq!(cap.last().1["error"], "invalid");
}

// ───────────────────── 끝나면 알림 ─────────────────────

#[test]
fn watch_process_end_notifies_exactly_once() {
    let os = Os::new();
    os.add_proc(10, "cargo.exe", 500);
    os.add_proc(11, "svchost.exe", 100);
    let (s, cap, _) = svc_with(all_on(), os.clone());
    handle(&s, MsgType::WatchCmd, json!({"req": "l", "cmd": "list"}));
    let procs = cap.last().1["procs"].as_array().unwrap().clone();
    assert_eq!(procs.len(), 1, "시스템 프로그램은 목록에 없다");
    assert_eq!(procs[0]["name"], "cargo.exe");
    handle(
        &s,
        MsgType::WatchCmd,
        json!({"cmd": "add_proc", "name": "nothing.exe"}),
    );
    assert_eq!(cap.last().1["error"], "not_running");
    handle(
        &s,
        MsgType::WatchCmd,
        json!({"cmd": "add_proc", "name": "svchost.exe"}),
    );
    assert_eq!(cap.last().1["error"], "protected");
    handle(
        &s,
        MsgType::WatchCmd,
        json!({"cmd": "add_proc", "name": "Cargo.exe"}),
    );
    assert_eq!(cap.last().1["watches"].as_array().unwrap().len(), 1);
    handle(
        &s,
        MsgType::WatchCmd,
        json!({"cmd": "add_proc", "name": "cargo.exe"}),
    );
    assert_eq!(cap.last().1["error"], "already");
    let t = Instant::now();
    s.tick_watch(t);
    assert!(cap
        .of(MsgType::WatchState)
        .iter()
        .all(|v| v.get("event").is_none()));
    lock(&os.procs).retain(|p| p.name != "cargo.exe");
    s.tick_watch(t + Duration::from_secs(95));
    s.tick_watch(t + Duration::from_secs(97));
    let ev: Vec<Value> = cap
        .of(MsgType::WatchState)
        .into_iter()
        .filter(|v| v.get("event").is_some())
        .collect();
    assert_eq!(ev.len(), 1, "한 작업에 알림 한 번");
    assert_eq!(ev[0]["event"]["kind"], "proc");
    assert!(ev[0]["event"]["secs"].as_u64().unwrap() >= 95);
    assert!(s.view().watches.is_empty());
}

#[test]
fn watch_limit_and_remove() {
    let os = Os::new();
    for i in 0..7 {
        os.add_proc(10 + i, &format!("p{i}.exe"), 10);
    }
    let (s, cap, _) = svc_with(all_on(), os);
    for i in 0..5 {
        handle(
            &s,
            MsgType::WatchCmd,
            json!({"cmd": "add_proc", "name": format!("p{i}.exe")}),
        );
    }
    handle(
        &s,
        MsgType::WatchCmd,
        json!({"cmd": "add_proc", "name": "p5.exe"}),
    );
    assert_eq!(cap.last().1["error"], "too_many");
    handle(&s, MsgType::WatchCmd, json!({"cmd": "remove", "id": 1}));
    assert_eq!(cap.last().1["watches"].as_array().unwrap().len(), 4);
}

fn file(name: &str, len: u64, m: u64) -> FileEntry {
    FileEntry {
        name: name.into(),
        len,
        mtime_ms: m,
    }
}

#[test]
fn watch_downloads_notifies_once_for_completed_new_files_only() {
    let os = Os::new();
    *lock(&os.files) = Some(vec![file("old.pdf", 10, 1)]);
    let (s, cap, _) = svc_with(all_on(), os.clone());
    handle(&s, MsgType::WatchCmd, json!({"cmd": "add_downloads"}));
    assert_eq!(cap.last().1["watches"][0]["kind"], "downloads");
    handle(&s, MsgType::WatchCmd, json!({"cmd": "add_downloads"}));
    assert_eq!(cap.last().1["error"], "already");
    let t = Instant::now();
    // 받는 중: 임시 파일과 계속 커지는 파일은 알리지 않는다.
    *lock(&os.files) = Some(vec![
        file("old.pdf", 10, 1),
        file("a.zip.crdownload", 5, 2),
        file("a.zip", 5, 2),
    ]);
    s.tick_watch(t);
    *lock(&os.files) = Some(vec![
        file("old.pdf", 10, 1),
        file("a.zip.crdownload", 9, 3),
        file("a.zip", 9, 3),
    ]);
    s.tick_watch(t + Duration::from_secs(2));
    let n_ev = |c: &Cap| {
        c.of(MsgType::WatchState)
            .iter()
            .filter(|v| v.get("event").is_some())
            .count()
    };
    assert_eq!(n_ev(&cap), 0);
    // 크기가 두 번 연속 같으면 완성.
    s.tick_watch(t + Duration::from_secs(4));
    assert_eq!(n_ev(&cap), 0);
    s.tick_watch(t + Duration::from_secs(6));
    assert_eq!(n_ev(&cap), 1);
    for i in 0..5 {
        s.tick_watch(t + Duration::from_secs(8 + 2 * i));
    }
    assert_eq!(n_ev(&cap), 1, "같은 파일은 한 번만");
    let ev = cap
        .of(MsgType::WatchState)
        .into_iter()
        .find(|v| v.get("event").is_some())
        .unwrap();
    assert_eq!(ev["event"]["name"], "a.zip");
    assert_eq!(ev["event"]["size"], 9);
}

#[test]
fn watch_downloads_without_folder_is_reported() {
    let os = Os::new();
    *lock(&os.files) = None;
    let (s, cap, _) = svc_with(all_on(), os);
    handle(&s, MsgType::WatchCmd, json!({"cmd": "add_downloads"}));
    assert_eq!(cap.last().1["error"], "no_folder");
}

#[test]
fn partial_download_names() {
    for n in [
        "a.crdownload",
        "A.PART",
        "b.tmp",
        "c.download",
        ".hidden",
        "~$x.docx",
    ] {
        assert!(is_partial_download(n), "{n}");
    }
    assert!(!is_partial_download("report.pdf") && !is_partial_download("setup.exe"));
}

// ───────────────────── 느린 노트북 진단 ─────────────────────

#[test]
fn summarize_groups_by_name_and_computes_cpu_share() {
    let a = |pid, name: &str, cpu| ProcSample {
        pid,
        name: name.into(),
        mem_kb: 1024,
        cpu_100ns: cpu,
    };
    let first = vec![
        a(1, "Chrome.exe", 0),
        a(2, "chrome.exe", 0),
        a(3, "idle.exe", 0),
    ];
    // 1초(= 10_000_000 단위), 코어 2개 → 합계 20_000_000 중 5_000_000+5_000_000 = 50%.
    let second = vec![
        a(1, "Chrome.exe", 5_000_000),
        a(2, "chrome.exe", 5_000_000),
        a(3, "idle.exe", 0),
        a(4, "new.exe", 20_000_000),
    ];
    let g = summarize(&first, &second, Duration::from_secs(1), 2);
    let chrome = g
        .iter()
        .find(|x| x.name.eq_ignore_ascii_case("chrome.exe"))
        .unwrap();
    assert_eq!((chrome.count, chrome.cpu, chrome.mem_kb), (2, 50, 2048));
    // 처음 보는 프로세스는 이번 구간의 사용량으로 치지만 100%를 넘지 않는다.
    assert!(g.iter().find(|x| x.name == "new.exe").unwrap().cpu <= 100);
    let top = top_groups(g);
    assert_eq!(top[0].cpu, top.iter().map(|t| t.cpu).max().unwrap());
}

#[test]
fn perf_list_marks_protected_and_gates_kill_on_prior_list() {
    let os = Os::new();
    os.cpu_step.store(5_000_000, Ordering::SeqCst);
    os.add_proc(20, "hog.exe", 300_000);
    os.add_proc(21, "dwm.exe", 90_000);
    os.add_proc(4242, "LinkBridge.exe", 50_000);
    os.add_proc(22, "calm.exe", 1_000);
    let (s, cap, _) = svc_with(all_on(), os.clone());
    // 목록 없이 종료를 요청하면 거절.
    handle(
        &s,
        MsgType::PerfCmd,
        json!({"cmd": "kill", "name": "hog.exe"}),
    );
    assert_eq!(cap.last().1["error"], "list_first");
    handle(&s, MsgType::PerfCmd, json!({"req": "p", "cmd": "list"}));
    let v = cap.last().1;
    assert_eq!(v["ok"], true);
    let procs = v["procs"].as_array().unwrap();
    assert_eq!(procs[0]["name"], "hog.exe", "CPU 많은 순");
    assert!(procs[0]["cpu"].as_u64().unwrap() > 0);
    let prot = |n: &str| {
        procs
            .iter()
            .find(|p| p["name"] == n)
            .map(|p| p["protected"].clone())
    };
    assert_eq!(prot("dwm.exe"), Some(json!(true)));
    assert_eq!(prot("LinkBridge.exe"), Some(json!(true)));
    assert_eq!(prot("hog.exe"), Some(json!(false)));
    // 시스템·자기 자신·목록에 없는 이름은 종료할 수 없다.
    for (n, e) in [
        ("dwm.exe", "protected"),
        ("LinkBridge.exe", "protected"),
        ("other.exe", "list_first"),
    ] {
        handle(
            &s,
            MsgType::PerfCmd,
            json!({"cmd": "kill", "name": n, "force": true}),
        );
        assert_eq!(cap.last().1["error"], e, "{n}");
    }
    assert!(lock(&os.killed).is_empty() && lock(&os.closed).is_empty());
}

#[test]
fn perf_kill_close_then_force_and_switches() {
    let os = Os::new();
    os.add_proc(20, "hog.exe", 300_000);
    os.add_proc(21, "hog.exe", 300_000);
    os.add_proc(30, "quiet.exe", 5_000);
    lock(&os.windows_of).insert(20);
    let (s, cap, ui) = svc_with(all_on(), os.clone());
    handle(&s, MsgType::PerfCmd, json!({"cmd": "list"}));
    // 정상 종료: 창이 있는 프로세스만 닫기 요청, 창이 없으면 no_window 로 알린다.
    handle(
        &s,
        MsgType::PerfCmd,
        json!({"req": "k", "cmd": "kill", "name": "HOG.exe"}),
    );
    let v = cap.last().1;
    assert_eq!(
        (
            v["ok"].clone(),
            v["requested"].clone(),
            v["no_window"].clone()
        ),
        (json!(true), json!(1), json!(1))
    );
    assert!(
        lock(&os.killed).is_empty(),
        "정상 종료는 강제로 끝내지 않는다"
    );
    // 강제 종료는 이름이 같은 모든 프로세스.
    handle(
        &s,
        MsgType::PerfCmd,
        json!({"cmd": "kill", "name": "hog.exe", "force": true}),
    );
    assert_eq!(*lock(&os.killed), vec![20, 21]);
    // 노트북 화면에도 남는다.
    assert!(lock(&ui.logs).iter().any(|l| l.contains("hog.exe")));
    assert!(ui.attention.load(Ordering::SeqCst) >= 2);
    // 종료 스위치만 끄면 목록은 보이되 종료는 안 된다.
    s.set_allow("kill", false);
    handle(
        &s,
        MsgType::PerfCmd,
        json!({"cmd": "kill", "name": "quiet.exe", "force": true}),
    );
    assert_eq!(cap.last().1["error"], "kill_disabled");
    handle(&s, MsgType::PerfCmd, json!({"cmd": "list"}));
    assert_eq!(cap.last().1["can_kill"], false);
}

#[test]
fn perf_kill_is_rate_limited() {
    let os = Os::new();
    os.add_proc(30, "quiet.exe", 5_000);
    let (s, cap, _) = svc_with(all_on(), os);
    handle(&s, MsgType::PerfCmd, json!({"cmd": "list"}));
    for _ in 0..MAX_KILL_PER_MIN {
        handle(
            &s,
            MsgType::PerfCmd,
            json!({"cmd": "kill", "name": "quiet.exe"}),
        );
        assert_eq!(cap.last().1["ok"], true);
    }
    handle(
        &s,
        MsgType::PerfCmd,
        json!({"cmd": "kill", "name": "quiet.exe"}),
    );
    assert_eq!(cap.last().1["error"], "rate_limited");
}

#[test]
fn protected_list_covers_system_core() {
    for n in [
        "lsass.exe",
        "CSRSS.EXE",
        "winlogon.exe",
        "System",
        "explorer.exe",
        "LinkBridge",
        "linkbridge-desktop.exe",
        "",
        "services.exe",
    ] {
        assert!(is_protected(n), "{n}");
    }
    assert!(!is_protected("chrome.exe") && !is_protected("python.exe"));
}

// ───────────────────── 배터리·구조대·조건 ─────────────────────

fn sub(s: &Arc<ToolsService>, rescue: bool) {
    handle(
        s,
        MsgType::PowerCmd,
        json!({"req": "s", "cmd": "sub", "push": true, "rescue": rescue}),
    );
}

#[test]
fn power_get_sub_and_push_on_change() {
    let os = Os::new();
    let (s, cap, _) = svc_with(all_on(), os.clone());
    handle(&s, MsgType::PowerCmd, json!({"req": "g", "cmd": "get"}));
    let v = cap.last().1;
    assert_eq!(
        (v["percent"].clone(), v["charging"].clone(), v["ac"].clone()),
        (json!(80), json!(true), json!(true))
    );
    sub(&s, false);
    assert_eq!(cap.last().1["rescue"], false);
    let n = cap.count();
    let t = Instant::now();
    s.tick_power(t);
    assert_eq!(cap.count(), n + 1, "처음 한 번 보낸다");
    s.tick_power(t + Duration::from_secs(2));
    assert_eq!(cap.count(), n + 1, "바뀌지 않으면 보내지 않는다");
    os.set_power(79, true);
    s.tick_power(t + Duration::from_secs(4));
    assert_eq!(cap.count(), n + 2);
    assert_eq!(cap.last().1["percent"], 79);
    // 구독이 갱신되지 않으면 2분 30초 뒤 정리된다.
    s.tick_power(t + Duration::from_secs(200));
    assert_eq!(s.view().power_subscribers, 0);
}

#[test]
fn rescue_sends_clipboard_and_tabs_once_below_five_percent() {
    let os = Os::new();
    *lock(&os.clip) = Some("복사한 글".into());
    *lock(&os.tabs) = vec![("레시피".into(), "example.com/r/1".into())];
    let (s, cap, _) = svc_with(all_on(), os.clone());
    sub(&s, true);
    assert_eq!(cap.last().1["rescue"], true);
    let t = Instant::now();
    os.set_power(30, false);
    s.tick_power(t);
    assert!(
        cap.of(MsgType::RescueData).is_empty(),
        "5% 이상이면 보내지 않는다"
    );
    os.set_power(4, false);
    s.tick_power(t + Duration::from_secs(2));
    let r = cap.of(MsgType::RescueData);
    assert_eq!(r.len(), 1);
    assert_eq!(r[0]["clipboard"], "복사한 글");
    assert_eq!(r[0]["tabs"][0]["url"], "example.com/r/1");
    assert_eq!(r[0]["windows"][0], "공부 - Chrome");
    assert_eq!(r[0]["percent"], 4);
    s.tick_power(t + Duration::from_secs(4));
    os.set_power(3, false);
    s.tick_power(t + Duration::from_secs(6));
    assert_eq!(
        cap.of(MsgType::RescueData).len(),
        1,
        "5% 아래를 오가도 한 번만"
    );
    // 충전선을 꽂고 10% 이상이 되면 다시 무장한다.
    os.set_power(12, true);
    s.tick_power(t + Duration::from_secs(8));
    os.set_power(4, false);
    s.tick_power(t + Duration::from_secs(10));
    assert_eq!(cap.of(MsgType::RescueData).len(), 2);
}

#[test]
fn rescue_needs_both_switches_and_a_subscriber_and_no_battery_means_nothing() {
    let os = Os::new();
    os.set_power(2, false);
    let mut a = all_on();
    a.rescue = false;
    let (s, cap, _) = svc_with(a, os.clone());
    sub(&s, true);
    assert_eq!(
        cap.last().1["rescue"],
        false,
        "구조대 스위치가 꺼져 있으면 신청이 받아들여지지 않는다"
    );
    s.tick_power(Instant::now());
    assert!(cap.of(MsgType::RescueData).is_empty());
    // 배터리가 없는 노트북(percent 없음)은 아무것도 하지 않는다.
    let os2 = Os::new();
    *lock(&os2.power) = Some(Power {
        percent: None,
        ac: Some(true),
        charging: false,
    });
    let (s2, cap2, _) = svc_with(all_on(), os2);
    sub(&s2, true);
    s2.tick_power(Instant::now());
    assert!(cap2.of(MsgType::RescueData).is_empty());
}

#[test]
fn rescue_retries_when_phone_is_unreachable_then_sends_once() {
    let os = Os::new();
    *lock(&os.clip) = Some("x".into());
    os.set_power(4, false);
    let (s, cap, _) = svc_with(all_on(), os);
    sub(&s, true);
    cap.offline.store(true, Ordering::SeqCst);
    let t = Instant::now();
    s.tick_power(t);
    assert!(cap.of(MsgType::RescueData).is_empty());
    cap.offline.store(false, Ordering::SeqCst);
    s.tick_power(t + Duration::from_secs(2));
    assert!(
        cap.of(MsgType::RescueData).is_empty(),
        "10초 뒤에 다시 시도"
    );
    s.tick_power(t + Duration::from_secs(12));
    assert_eq!(cap.of(MsgType::RescueData).len(), 1);
    s.tick_power(t + Duration::from_secs(30));
    assert_eq!(cap.of(MsgType::RescueData).len(), 1);
}

// ───────────────────── 집중 모드 ─────────────────────

#[test]
fn focus_pauses_mirroring_and_releases_on_end_expiry_and_emergency() {
    let (s, cap, ui) = svc_with(all_on(), Os::new());
    handle(&s, MsgType::FocusState, json!({"active": true}));
    assert_eq!(cap.last().1["cmd"], "ack");
    assert!(s.view().focus_active);
    handle(&s, MsgType::FocusState, json!({"active": true}));
    assert_eq!(
        *lock(&ui.paused),
        vec![true],
        "하트비트가 와도 다시 멈추지 않는다"
    );
    handle(&s, MsgType::FocusState, json!({"active": false}));
    assert!(!s.view().focus_active);
    assert_eq!(*lock(&ui.paused), vec![true, false]);
    // 연결이 끊겨 하트비트가 30초 넘게 없으면 해제.
    handle(&s, MsgType::FocusState, json!({"active": true}));
    let t = Instant::now();
    s.tick_focus(t + Duration::from_secs(20));
    assert!(s.view().focus_active);
    s.tick_focus(t + Duration::from_secs(31));
    assert!(!s.view().focus_active);
    assert_eq!(lock(&ui.paused).last(), Some(&false));
    // 노트북에서 긴급 해제하면 폰에 알린다.
    handle(&s, MsgType::FocusState, json!({"active": true}));
    assert!(s.focus_end());
    assert_eq!(cap.last().1["cmd"], "end");
    assert!(!s.focus_end());
    // 잘못된 모양은 무시한다.
    handle(&s, MsgType::FocusState, json!({"active": "yes"}));
    assert_eq!(cap.last().1["error"], "invalid");
}

// ───────────────────── 지문 열쇠 ─────────────────────

#[test]
fn approval_runs_action_only_when_approved() {
    let (s, cap, _) = svc_with(all_on(), Os::new());
    let ran = Arc::new(AtomicUsize::new(0));
    let mk = |r: &Arc<AtomicUsize>| -> Option<Box<dyn FnOnce() + Send>> {
        let r = r.clone();
        Some(Box::new(move || {
            r.fetch_add(1, Ordering::SeqCst);
        }))
    };
    let id = s
        .request_approval(DEV, "파일 받기", "사진.zip", mk(&ran))
        .unwrap();
    let req = cap.of(MsgType::ApprovalRequest);
    assert_eq!(req[0]["id"], json!(id));
    assert_eq!(req[0]["expires_s"], 30);
    assert_eq!(s.approval_state(&id), Some(ApprovalState::Pending));
    // 다른 기기의 답, 모양이 틀린 답은 무시한다.
    let h = ToolsHandler(s.clone());
    let m = |v: Value| Message::Other(MsgType::ApprovalDecision, v);
    h.on_frame(
        "other",
        MsgType::ApprovalDecision,
        Flags::control(),
        1,
        &m(json!({"id": id, "decision": "approve"})),
    );
    h.on_frame(
        DEV,
        MsgType::ApprovalDecision,
        Flags::control(),
        1,
        &m(json!({"id": id, "decision": "maybe"})),
    );
    assert_eq!(ran.load(Ordering::SeqCst), 0);
    handle(
        &s,
        MsgType::ApprovalDecision,
        json!({"id": id, "decision": "approve"}),
    );
    assert_eq!(s.approval_state(&id), Some(ApprovalState::Approved));
    assert_eq!(ran.load(Ordering::SeqCst), 1);
    // 두 번째 답은 무시(한 번만 실행).
    handle(
        &s,
        MsgType::ApprovalDecision,
        json!({"id": id, "decision": "approve"}),
    );
    assert_eq!(ran.load(Ordering::SeqCst), 1);
    // 거절하면 실행되지 않는다.
    let id2 = s
        .request_approval(DEV, "삭제", "큰 파일", mk(&ran))
        .unwrap();
    handle(
        &s,
        MsgType::ApprovalDecision,
        json!({"id": id2, "decision": "deny"}),
    );
    assert_eq!(s.approval_state(&id2), Some(ApprovalState::Denied));
    assert_eq!(ran.load(Ordering::SeqCst), 1);
}

#[test]
fn approval_expires_after_thirty_seconds_and_cancel_never_runs() {
    let (s, cap, _) = svc_with(all_on(), Os::new());
    let ran = Arc::new(AtomicUsize::new(0));
    let r = ran.clone();
    let id = s
        .request_approval(
            DEV,
            "위험 동작",
            "d",
            Some(Box::new(move || {
                r.fetch_add(1, Ordering::SeqCst);
            })),
        )
        .unwrap();
    let t = Instant::now();
    s.tick_approvals(t + Duration::from_secs(29));
    assert_eq!(s.approval_state(&id), Some(ApprovalState::Pending));
    s.tick_approvals(t + Duration::from_secs(31));
    assert_eq!(s.approval_state(&id), Some(ApprovalState::Expired));
    assert_eq!(cap.of(MsgType::ApprovalCancel)[0]["reason"], "expired");
    // 만료된 요청에 승인이 늦게 와도 실행되지 않는다.
    handle(
        &s,
        MsgType::ApprovalDecision,
        json!({"id": id, "decision": "approve"}),
    );
    assert_eq!(ran.load(Ordering::SeqCst), 0);
    // 노트북에서 취소하면 폰 창도 닫히고, 이후 승인은 효과가 없다.
    let r2 = ran.clone();
    let id2 = s
        .request_approval(
            DEV,
            "x",
            "d",
            Some(Box::new(move || {
                r2.fetch_add(1, Ordering::SeqCst);
            })),
        )
        .unwrap();
    assert!(s.cancel_approval(&id2));
    assert!(!s.cancel_approval(&id2));
    handle(
        &s,
        MsgType::ApprovalDecision,
        json!({"id": id2, "decision": "approve"}),
    );
    assert_eq!(ran.load(Ordering::SeqCst), 0);
    assert_eq!(cap.of(MsgType::ApprovalCancel).len(), 2);
}

#[test]
fn approval_limits_pending_and_reports_unreachable_phone() {
    let (s, cap, _) = svc_with(all_on(), Os::new());
    for _ in 0..MAX_PENDING_APPROVALS {
        s.request_approval(DEV, "a", "d", None).unwrap();
    }
    assert_eq!(s.request_approval(DEV, "a", "d", None), Err("too_many"));
    let (s2, cap2, _) = svc_with(all_on(), Os::new());
    cap2.offline.store(true, Ordering::SeqCst);
    assert_eq!(
        s2.request_approval(DEV, "a", "d", None),
        Err("not_connected")
    );
    assert!(s2
        .view()
        .approvals
        .iter()
        .all(|a| a.state != ApprovalState::Pending));
    let _ = cap;
}

#[test]
fn view_log_never_contains_clipboard_or_file_names() {
    let os = Os::new();
    *lock(&os.clip) = Some("비밀번호1234".into());
    os.set_power(3, false);
    let (s, _cap, ui) = svc_with(all_on(), os);
    sub(&s, true);
    s.tick_power(Instant::now());
    let all = lock(&ui.logs).join("|") + &s.view().log.join("|");
    assert!(!all.contains("비밀번호1234"));
    assert!(all.contains("클립보드"));
}

// ───────────────────── 제작팀 Z: 지문 열쇠를 실제 동작에 연결 ─────────────────────

fn gated(f: impl FnOnce(&mut Allow)) -> Allow {
    let mut a = all_on();
    f(&mut a);
    a
}

fn pending_id(cap: &Cap) -> String {
    cap.of(MsgType::ApprovalRequest)
        .last()
        .expect("승인 요청 없음")["id"]
        .as_str()
        .unwrap()
        .to_string()
}

fn decide(s: &Arc<ToolsService>, id: &str, d: &str) {
    handle(
        s,
        MsgType::ApprovalDecision,
        json!({"id": id, "decision": d}),
    );
}

fn kill_setup(allow: Allow) -> (Arc<ToolsService>, Arc<Cap>, Arc<Os>) {
    let os = Os::new();
    os.add_proc(30, "quiet.exe", 5_000);
    let (s, cap, _) = svc_with(allow, os.clone());
    handle(&s, MsgType::PerfCmd, json!({"cmd": "list"}));
    (s, cap, os)
}

#[test]
fn kill_without_the_need_flag_runs_immediately() {
    let (s, cap, os) = kill_setup(all_on());
    handle(
        &s,
        MsgType::PerfCmd,
        json!({"req": "k", "cmd": "kill", "name": "quiet.exe", "force": true}),
    );
    assert_eq!(*lock(&os.killed), vec![30]);
    assert!(cap.of(MsgType::ApprovalRequest).is_empty());
}

#[test]
fn kill_needing_approval_runs_only_after_one_approval() {
    let (s, cap, os) = kill_setup(gated(|a| a.need_kill = true));
    let kill = json!({"req": "k", "cmd": "kill", "name": "quiet.exe", "force": true});
    handle(&s, MsgType::PerfCmd, kill.clone());
    assert!(lock(&os.killed).is_empty(), "승인 전에는 실행하지 않는다");
    let reqs = cap.of(MsgType::ApprovalRequest);
    assert_eq!(reqs.len(), 1);
    assert_eq!(reqs[0]["action"], "kill");
    assert!(reqs[0]["title"].as_str().unwrap().contains("프로그램 종료"));
    assert!(reqs[0]["at_ms"].as_u64().unwrap() > 0);
    let id = pending_id(&cap);
    assert!(
        !id.starts_with("a1") || id.len() > 8,
        "번호는 추측하기 어렵다: {id}"
    );
    // 다른 기기의 승인은 무시한다.
    let h = ToolsHandler(s.clone());
    h.on_frame(
        "other",
        MsgType::ApprovalDecision,
        Flags::control(),
        1,
        &Message::Other(
            MsgType::ApprovalDecision,
            json!({"id": id, "decision": "approve"}),
        ),
    );
    assert!(lock(&os.killed).is_empty());
    decide(&s, &id, "approve");
    assert_eq!(*lock(&os.killed), vec![30]);
    assert_eq!(cap.last().1["ok"], true);
    // 같은 번호의 승인을 다시 보내도(재전송) 한 번 더 실행되지 않는다.
    decide(&s, &id, "approve");
    assert_eq!(lock(&os.killed).len(), 1);
    // 새 요청은 새 승인이 필요하다(이전 승인을 재사용하지 못한다).
    handle(&s, MsgType::PerfCmd, kill);
    assert_eq!(lock(&os.killed).len(), 1);
    let id2 = pending_id(&cap);
    assert_ne!(id, id2);
    decide(&s, &id, "approve");
    assert_eq!(
        lock(&os.killed).len(),
        1,
        "옛 번호로는 새 요청을 승인할 수 없다"
    );
    decide(&s, &id2, "approve");
    assert_eq!(lock(&os.killed).len(), 2);
}

#[test]
fn kill_denied_expired_cancelled_offline_or_approve_off_never_runs() {
    let kill = json!({"req": "k", "cmd": "kill", "name": "quiet.exe", "force": true});
    // 거절
    let (s, cap, os) = kill_setup(gated(|a| a.need_kill = true));
    handle(&s, MsgType::PerfCmd, kill.clone());
    let id = pending_id(&cap);
    decide(&s, &id, "deny");
    assert!(lock(&os.killed).is_empty());
    assert_eq!(cap.last().1["error"], "denied");
    decide(&s, &id, "approve");
    assert!(
        lock(&os.killed).is_empty(),
        "거절 뒤 같은 번호의 승인은 소용없다"
    );
    // 만료(30초)
    handle(&s, MsgType::PerfCmd, kill.clone());
    let id = pending_id(&cap);
    s.tick_approvals(Instant::now() + Duration::from_secs(31));
    assert_eq!(cap.last().1["error"], "approval_expired");
    decide(&s, &id, "approve");
    assert!(
        lock(&os.killed).is_empty(),
        "만료된 요청은 승인해도 실행되지 않는다"
    );
    // 노트북에서 취소
    handle(&s, MsgType::PerfCmd, kill.clone());
    let id = pending_id(&cap);
    assert!(s.cancel_approval(&id));
    assert_eq!(cap.last().1["error"], "approval_cancelled");
    decide(&s, &id, "approve");
    assert!(lock(&os.killed).is_empty());
    // 승인 대기 중 지문 열쇠 허용을 끄면 취소
    handle(&s, MsgType::PerfCmd, kill.clone());
    let id = pending_id(&cap);
    s.set_allow("approve", false);
    decide(&s, &id, "approve");
    assert!(lock(&os.killed).is_empty());
    // 지문 열쇠가 꺼져 있으면 승인 필요 동작은 실행하지 않는다(안전한 쪽).
    handle(&s, MsgType::PerfCmd, kill.clone());
    assert_eq!(cap.last().1["error"], "approval_off");
    assert!(lock(&os.killed).is_empty());
    // 폰 연결 없음
    let (s, cap, os) = kill_setup(gated(|a| a.need_kill = true));
    cap.offline.store(true, Ordering::SeqCst);
    handle(&s, MsgType::PerfCmd, kill.clone());
    assert!(lock(&os.killed).is_empty());
    cap.offline.store(false, Ordering::SeqCst);
    assert!(s.view().log.iter().any(|l| l.contains("연결돼 있지 않아")));
    // 대기 중 중복 요청은 새 승인을 열지 않는다.
    handle(&s, MsgType::PerfCmd, kill.clone());
    handle(&s, MsgType::PerfCmd, kill);
    assert_eq!(cap.last().1["error"], "approval_busy");
    assert_eq!(cap.of(MsgType::ApprovalRequest).len(), 1);
    assert!(lock(&os.killed).is_empty());
}

#[test]
fn guard_disarm_needs_approval_when_selected() {
    let (s, cap, _) = svc_with(gated(|a| a.need_guard_off = true), Os::new());
    handle(&s, MsgType::GuardCmd, json!({"cmd": "arm"}));
    assert!(s.view().guard_armed);
    handle(&s, MsgType::GuardCmd, json!({"req": "d", "cmd": "disarm"}));
    assert!(s.view().guard_armed, "승인 전에는 해제되지 않는다");
    let id = pending_id(&cap);
    decide(&s, &id, "deny");
    assert!(s.view().guard_armed);
    assert_eq!(cap.last().1["error"], "denied");
    handle(&s, MsgType::GuardCmd, json!({"req": "d", "cmd": "disarm"}));
    let id = pending_id(&cap);
    decide(&s, &id, "approve");
    assert!(!s.view().guard_armed);
    assert_eq!(cap.last().1["armed"], false);
    // 켜져 있지 않을 때의 해제는 승인 없이 된다. 선택하지 않았으면 승인 없이 해제된다.
    let (s2, cap2, _) = svc_with(all_on(), Os::new());
    handle(&s2, MsgType::GuardCmd, json!({"cmd": "arm"}));
    handle(&s2, MsgType::GuardCmd, json!({"cmd": "disarm"}));
    assert!(!s2.view().guard_armed);
    assert!(cap2.of(MsgType::ApprovalRequest).is_empty());
}

struct Probe {
    got: Mutex<Vec<MsgType>>,
}
impl FrameHandler for Probe {
    fn on_frame(&self, _d: &str, t: MsgType, _f: Flags, _r: u64, _m: &Message) -> bool {
        if t == MsgType::QuickSend || t == MsgType::VaultRestore {
            lock(&self.got).push(t);
            true
        } else {
            false
        }
    }
}

#[test]
fn gated_handler_holds_frames_until_approved_and_replies_when_refused() {
    let (s, cap, _) = svc_with(gated(|a| a.need_quick = true), Os::new());
    let probe = Arc::new(Probe {
        got: Mutex::new(vec![]),
    });
    let on = Arc::new(AtomicBool::new(true));
    let on2 = on.clone();
    let g = GatedHandler::new(
        s.clone(),
        probe.clone(),
        ApprovalAction::QuickReceive,
        &[MsgType::QuickSend],
        Box::new(move || on2.load(Ordering::SeqCst)),
    );
    let send = |g: &GatedHandler, t: MsgType| {
        g.on_frame(
            "dev1",
            t,
            Flags::control(),
            1,
            &Message::Other(
                t,
                json!({"req": "q1", "kind": "clip_text", "text": "비밀글"}),
            ),
        )
    };
    assert!(send(&g, MsgType::QuickSend));
    assert!(lock(&probe.got).is_empty(), "승인 전에는 받지 않는다");
    // 폰에는 "기다리는 중"을 알린다. 요청 내용(글)은 승인 요청에 들어가지 않는다.
    assert_eq!(cap.of(MsgType::QuickResult)[0]["status"], "approval_wait");
    let reqs = cap.of(MsgType::ApprovalRequest);
    assert!(!reqs[0].to_string().contains("비밀글"));
    let id = pending_id(&cap);
    decide(&s, &id, "approve");
    assert_eq!(*lock(&probe.got), vec![MsgType::QuickSend]);
    decide(&s, &id, "approve");
    assert_eq!(lock(&probe.got).len(), 1, "재전송은 다시 실행되지 않는다");
    // 거절하면 폰에 이유를 답하고 버린다.
    assert!(send(&g, MsgType::QuickSend));
    let id = pending_id(&cap);
    decide(&s, &id, "deny");
    assert_eq!(lock(&probe.got).len(), 1);
    let last = cap.of(MsgType::QuickResult).last().unwrap().clone();
    assert_eq!(
        (last["status"].clone(), last["req"].clone()),
        (json!("denied"), json!("q1"))
    );
    // 다른 종류의 프레임은 그대로 통과(승인 요청 없음).
    let n = cap.of(MsgType::ApprovalRequest).len();
    assert!(send(&g, MsgType::VaultRestore));
    assert_eq!(cap.of(MsgType::ApprovalRequest).len(), n);
    // 모듈이 꺼져 있으면 승인을 묻지 않고 원래 처리기(거절)에 넘긴다.
    on.store(false, Ordering::SeqCst);
    assert!(send(&g, MsgType::QuickSend));
    assert_eq!(cap.of(MsgType::ApprovalRequest).len(), n);
    // 승인 필요를 고르지 않았으면 곧바로 통과.
    s.set_allow("need_quick", false);
    on.store(true, Ordering::SeqCst);
    assert!(send(&g, MsgType::QuickSend));
    assert_eq!(cap.of(MsgType::ApprovalRequest).len(), n);
}

#[test]
fn gated_quick_approves_begin_once_then_chunks_pass_and_orphans_are_rejected() {
    let (s, cap, _) = svc_with(gated(|a| a.need_quick = true), Os::new());
    let probe = Arc::new(Probe {
        got: Mutex::new(vec![]),
    });
    let g = GatedHandler::new(
        s.clone(),
        probe.clone(),
        ApprovalAction::QuickReceive,
        &[MsgType::QuickSend],
        Box::new(|| true),
    );
    let send = |kind: &str, xfer: &str, req: &str| {
        g.on_frame(
            "dev1",
            MsgType::QuickSend,
            Flags::control(),
            1,
            &Message::Other(
                MsgType::QuickSend,
                json!({"req": req, "kind": kind, "xfer": xfer}),
            ),
        )
    };
    // 승인 없는 청크는 거절(승인 요청도 만들지 않는다).
    send("file_chunk", "x1", "c0");
    assert!(lock(&probe.got).is_empty());
    assert!(cap.of(MsgType::ApprovalRequest).is_empty());
    assert_eq!(
        cap.of(MsgType::QuickResult).last().unwrap()["status"],
        "denied"
    );
    // begin은 승인을 묻는다.
    send("file_begin", "x1", "b1");
    assert!(lock(&probe.got).is_empty());
    let id = pending_id(&cap);
    decide(&s, &id, "approve");
    assert_eq!(lock(&probe.got).len(), 1);
    for i in 0..200 {
        send("file_chunk", "x1", &format!("c{i}"));
    }
    send("file_end", "x1", "e1");
    assert_eq!(lock(&probe.got).len(), 202);
    assert_eq!(
        cap.of(MsgType::ApprovalRequest).len(),
        1,
        "조각마다 승인하지 않는다"
    );
    // 끝난 전송, 다른 id의 청크는 다시 거절된다.
    send("file_chunk", "x1", "late");
    send("file_chunk", "other", "o1");
    assert_eq!(lock(&probe.got).len(), 202);
}

#[test]
fn type_text_approval_detail_shows_head_and_length() {
    let d = type_text_detail(&format!("안녕\n{}", "a".repeat(60)));
    assert!(d.contains("총 63자") && d.contains("안녕 aaa") && d.contains('…'));
}

#[test]
fn gated_frame_times_out_and_is_dropped_and_phone_gets_reason() {
    let (s, cap, _) = svc_with(gated(|a| a.need_vault = true), Os::new());
    let probe = Arc::new(Probe {
        got: Mutex::new(vec![]),
    });
    let g = GatedHandler::new(
        s.clone(),
        probe.clone(),
        ApprovalAction::VaultRestore,
        &[MsgType::VaultRestore],
        Box::new(|| true),
    );
    g.on_frame(
        "dev1",
        MsgType::VaultRestore,
        Flags::control(),
        1,
        &Message::Other(MsgType::VaultRestore, json!({"req": "v1", "name": "a.txt"})),
    );
    let id = pending_id(&cap);
    s.tick_approvals(Instant::now() + Duration::from_secs(31));
    decide(&s, &id, "approve");
    assert!(lock(&probe.got).is_empty());
    let last = cap.of(MsgType::VaultRestoreResult).last().unwrap().clone();
    assert_eq!(last["status"], "approval_expired");
    // 지문 열쇠가 꺼져 있으면 실행하지 않는다.
    s.set_allow("approve", false);
    g.on_frame(
        "dev1",
        MsgType::VaultRestore,
        Flags::control(),
        1,
        &Message::Other(MsgType::VaultRestore, json!({"req": "v2"})),
    );
    assert!(lock(&probe.got).is_empty());
    assert_eq!(
        cap.of(MsgType::VaultRestoreResult).last().unwrap()["status"],
        "approval_off"
    );
}

#[test]
fn uni_start_gate_uses_try_require() {
    let (s, cap, _) = svc_with(gated(|a| a.need_uni = true), Os::new());
    let ran = Arc::new(AtomicUsize::new(0));
    let mk = |r: &Arc<AtomicUsize>| -> Done {
        let r = r.clone();
        Box::new(move |o| {
            if o == Outcome::Approved {
                r.fetch_add(1, Ordering::SeqCst);
            }
        })
    };
    let r = s.try_require(DEV, ApprovalAction::UniStart, "", mk(&ran));
    assert!(r.is_ok());
    assert_eq!(ran.load(Ordering::SeqCst), 0);
    // 이미 하나를 기다리는 중이면 다른 동작은 Busy.
    let busy = s.try_require(DEV, ApprovalAction::UniStart, "", mk(&ran));
    assert_eq!(busy.err().map(|e| e.0), Some(Outcome::Busy));
    decide(&s, &pending_id(&cap), "approve");
    assert_eq!(ran.load(Ordering::SeqCst), 1);
    // 승인 필요를 고르지 않은 동작은 즉시 Approved 로 돌아온다(요청을 보내지 않는다).
    s.set_allow("need_uni", false);
    let n = cap.of(MsgType::ApprovalRequest).len();
    let r = s.try_require(DEV, ApprovalAction::UniStart, "", mk(&ran));
    assert_eq!(r.err().map(|e| e.0), Some(Outcome::Approved));
    assert_eq!(cap.of(MsgType::ApprovalRequest).len(), n);
}

#[test]
fn approval_log_keeps_fifty_without_content_and_ids_are_unique() {
    let (s, cap, _) = svc_with(all_on(), Os::new());
    let mut ids = HashSet::new();
    for i in 0..60 {
        let id = s
            .request_approval(DEV, "승인 시험", &format!("비밀내용{i}"), None)
            .unwrap();
        assert!(ids.insert(id.clone()));
        decide(&s, &id, if i % 2 == 0 { "approve" } else { "deny" });
    }
    let v = s.view();
    assert_eq!(v.approval_log.len(), APPROVAL_LOG_MAX);
    let dump = serde_json::to_string(&v.approval_log).unwrap();
    assert!(!dump.contains("비밀내용"));
    assert!(v.approval_log[0].at_ms >= v.approval_log[1].at_ms);
    let _ = cap;
}

// ───────────────────── 제작팀 Z: 조건 예약 ─────────────────────

fn sched(s: &Arc<ToolsService>, v: Value) {
    handle(s, MsgType::SchedCmd, v);
}

fn pct_rule(v: u8, join: &str, repeat: &str) -> Value {
    json!({"req": "s1", "cmd": "add", "join": join, "repeat": repeat,
           "conds": [{"k": "pct_ge", "v": v}]})
}

#[test]
fn sched_is_off_by_default_and_everything_checks_the_switch() {
    let (s, cap, _) = svc_with(Allow::default(), Os::new());
    sched(&s, pct_rule(80, "and", "once"));
    assert_eq!(cap.last().1["error"], "disabled");
    assert!(s.view().sched_rules.is_empty());
}

#[test]
fn sched_add_list_remove_limit_and_validation() {
    let os = Os::new();
    let (s, cap, _) = svc_with(gated(|a| a.sched = true), os);
    sched(&s, pct_rule(80, "and", "once"));
    let v = cap.last().1;
    assert_eq!(v["ok"], true);
    let id = v["added"].as_str().unwrap().to_string();
    assert_eq!(v["rules"][0]["id"], json!(id));
    assert!(v["rules"][0]["label"]
        .as_str()
        .unwrap()
        .contains("배터리 80% 이상"));
    assert_eq!(v["caps"]["time"], true);
    assert_eq!(v["max"], 8);
    // 잘못된 요청
    for bad in [
        json!({"cmd": "add", "conds": []}),
        json!({"cmd": "add", "conds": [{"k": "pct_ge", "v": 0}]}),
        json!({"cmd": "add", "conds": [{"k": "nope"}]}),
        json!({"cmd": "add", "join": "xor", "conds": [{"k": "plugged"}]}),
        json!({"cmd": "add", "conds": [{"k": "plugged"},{"k": "unplugged"},{"k": "pct_ge","v":5},{"k": "pct_le","v":9}]}),
        json!({"cmd": "bogus"}),
    ] {
        sched(&s, bad);
        assert_eq!(cap.last().1["error"], "invalid");
    }
    // 8개까지
    for i in 0..7 {
        sched(&s, pct_rule(10 + i, "and", "every"));
        assert_eq!(cap.last().1["ok"], true);
    }
    sched(&s, pct_rule(99, "and", "every"));
    assert_eq!(cap.last().1["error"], "too_many");
    // 삭제는 만든 기기만
    let h = ToolsHandler(s.clone());
    h.on_frame(
        "other",
        MsgType::SchedCmd,
        Flags::control(),
        1,
        &Message::Other(MsgType::SchedCmd, json!({"cmd": "remove", "id": id})),
    );
    assert_eq!(s.view().sched_rules.len(), 8);
    sched(&s, json!({"cmd": "remove", "id": id}));
    assert_eq!(cap.last().1["removed"], true);
    assert_eq!(s.view().sched_rules.len(), 7);
    // 이미 지난 시각의 한 번만 예약은 만들지 않는다.
    sched(
        &s,
        json!({"cmd": "add", "repeat": "once", "conds": [{"k": "time", "h": 9, "m": 0}]}),
    );
    assert_eq!(cap.last().1["error"], "time_passed");
    // 스위치를 끄면 예약이 모두 지워진다.
    s.set_allow("sched", false);
    assert!(s.view().sched_rules.is_empty());
}

#[test]
fn sched_unsupported_measurements_are_refused() {
    let os = Os::new();
    *lock(&os.cpu) = None;
    *lock(&os.minute) = None;
    let (s, cap, _) = svc_with(gated(|a| a.sched = true), os);
    sched(
        &s,
        json!({"cmd": "add", "conds": [{"k": "cpu", "v": 90, "mins": 5}]}),
    );
    assert_eq!(cap.last().1["error"], "unsupported");
    sched(
        &s,
        json!({"cmd": "add", "conds": [{"k": "time", "h": 23, "m": 0}]}),
    );
    assert_eq!(cap.last().1["error"], "unsupported");
    let mut os2 = Os::new();
    Arc::get_mut(&mut os2).unwrap().supported = false;
    let (s2, cap2, _) = svc_with(gated(|a| a.sched = true), os2);
    sched(&s2, pct_rule(50, "and", "once"));
    assert_eq!(cap2.last().1["error"], "unsupported");
}

#[test]
fn sched_fires_event_once_then_rearms_and_once_rules_disappear() {
    let os = Os::new();
    os.set_power(50, false);
    let (s, cap, _) = svc_with(gated(|a| a.sched = true), os.clone());
    sched(&s, pct_rule(80, "and", "once"));
    sched(
        &s,
        json!({"cmd": "add", "repeat": "every", "conds": [{"k": "plugged"}]}),
    );
    let t = Instant::now();
    s.tick_sched(t);
    assert!(cap
        .of(MsgType::SchedState)
        .iter()
        .all(|v| v["cmd"] != "event"));
    os.set_power(85, true);
    s.tick_sched(t + Duration::from_secs(2));
    let ev: Vec<Value> = cap
        .of(MsgType::SchedState)
        .into_iter()
        .filter(|v| v["cmd"] == "event")
        .collect();
    assert_eq!(ev.len(), 2);
    assert!(ev[0]["event"]["removed"].as_bool().unwrap());
    assert_eq!(s.view().sched_rules.len(), 1, "한 번만 예약은 지워진다");
    // 계속 같은 상태면 다시 알리지 않는다. 내려갔다 다시 올라오면 '매번' 예약만 다시 알린다.
    s.tick_sched(t + Duration::from_secs(4));
    os.set_power(85, false);
    s.tick_sched(t + Duration::from_secs(6));
    os.set_power(85, true);
    s.tick_sched(t + Duration::from_secs(8));
    let n = cap
        .of(MsgType::SchedState)
        .iter()
        .filter(|v| v["cmd"] == "event")
        .count();
    assert_eq!(n, 3);
}

#[test]
fn sched_cpu_is_measured_from_system_times_and_needs_sustained_minutes() {
    let os = Os::new();
    let (s, cap, _) = svc_with(gated(|a| a.sched = true), os.clone());
    sched(
        &s,
        json!({"cmd": "add", "repeat": "once", "conds": [{"k": "cpu", "v": 90, "mins": 1}]}),
    );
    let t = Instant::now();
    let mut idle = 0u64;
    let mut total = 0u64;
    let mut step = |secs: u64, busy_pct: u64| {
        total += 1000;
        idle += 1000 - busy_pct * 10;
        *lock(&os.cpu) = Some((idle, total));
        s.tick_sched(t + Duration::from_secs(secs));
    };
    step(0, 5);
    step(2, 96);
    step(40, 96);
    step(61, 20); // 중간에 내려가면 처음부터
    step(63, 96);
    step(110, 96);
    let events = |cap: &Cap| {
        cap.of(MsgType::SchedState)
            .iter()
            .filter(|v| v["cmd"] == "event")
            .count()
    };
    assert_eq!(events(&cap), 0);
    step(125, 96);
    assert_eq!(events(&cap), 1);
}

#[test]
fn sched_time_of_day_fires_when_minute_arrives() {
    let os = Os::new();
    *lock(&os.minute) = Some(17 * 60 + 59);
    let (s, cap, _) = svc_with(gated(|a| a.sched = true), os.clone());
    sched(
        &s,
        json!({"cmd": "add", "repeat": "once", "conds": [{"k": "time", "h": 18, "m": 0}]}),
    );
    let t = Instant::now();
    s.tick_sched(t);
    *lock(&os.minute) = Some(18 * 60);
    s.tick_sched(t + Duration::from_secs(2));
    let e = cap
        .of(MsgType::SchedState)
        .into_iter()
        .find(|v| v["cmd"] == "event")
        .unwrap();
    assert!(e["event"]["label"].as_str().unwrap().contains("18:00"));
}

#[test]
fn sched_missed_while_phone_offline_are_reported_once_on_reconnect_max_twenty() {
    let os = Os::new();
    os.set_power(10, false);
    let (s, cap, _) = svc_with(gated(|a| a.sched = true), os.clone());
    for i in 0..8 {
        sched(&s, pct_rule(50 + i, "and", "every"));
    }
    let t = Instant::now();
    s.tick_sched(t);
    cap.offline.store(true, Ordering::SeqCst);
    // 3번 오르내리며 총 24번 발동 -> 20개만 남는다.
    for k in 1..=3u64 {
        os.set_power(100, true);
        s.tick_sched(t + Duration::from_secs(k * 2));
        os.set_power(10, false);
        s.tick_sched(t + Duration::from_secs(k * 2 + 1));
    }
    cap.offline.store(false, Ordering::SeqCst);
    // 폰이 다시 연결돼 목록을 물으면 한 번에 알려 준다.
    sched(&s, json!({"req": "r", "cmd": "list"}));
    let v = cap.last().1;
    assert_eq!(v["missed"].as_array().unwrap().len(), 20);
    // 다시 물으면 같은 것을 또 알리지 않는다.
    sched(&s, json!({"req": "r", "cmd": "list"}));
    assert!(cap.last().1["missed"].as_array().unwrap().is_empty());
}

#[test]
fn sched_rules_persist_and_reload() {
    let store = Arc::new(MemStore::default());
    let (s, _cap, _) = svc_with(gated(|a| a.sched = true), Os::new());
    s.attach_store(store.clone());
    sched(&s, pct_rule(80, "and", "every"));
    assert!(store.load("sched").is_some());
    let (s2, _cap2, _) = svc_with(gated(|a| a.sched = true), Os::new());
    s2.attach_store(store.clone());
    assert_eq!(s2.view().sched_rules.len(), 1);
    // 허용이 꺼진 채로 시작하면 저장된 예약을 버린다.
    let (s3, _c, _) = svc_with(Allow::default(), Os::new());
    s3.attach_store(store.clone());
    assert!(s3.view().sched_rules.is_empty());
    assert!(store.load("sched").is_none());
}

// ───────────────────── 제작팀 Z: 집중 중 운영체제 알림 끄기 ─────────────────────

fn focus_os_setup(toast: Option<u32>) -> (Arc<ToolsService>, Arc<Os>, Arc<MemStore>, Arc<Ui>) {
    let os = Os::new();
    *lock(&os.toast) = toast;
    let (s, _cap, ui) = svc_with(gated(|a| a.focus_os = true), os.clone());
    let store = Arc::new(MemStore::default());
    *lock(&os.guard_store) = Some(store.clone());
    s.attach_store(store.clone());
    (s, os, store, ui)
}

#[test]
fn focus_os_notifications_are_recorded_first_turned_off_and_restored() {
    let (s, os, store, _) = focus_os_setup(Some(1));
    handle(&s, MsgType::FocusState, json!({"active": true}));
    assert_eq!(*lock(&os.toast), Some(0));
    assert!(
        !os.wrote_without_record.load(Ordering::SeqCst),
        "원래 값 기록이 먼저여야 한다"
    );
    assert!(store.load("toast").unwrap().contains("\"orig\":1"));
    assert!(s.view().os_notify_off);
    handle(&s, MsgType::FocusState, json!({"active": false}));
    assert_eq!(*lock(&os.toast), Some(1));
    assert!(store.load("toast").is_none());
    assert!(!s.view().os_notify_off);
}

#[test]
fn focus_os_restores_absent_value_by_deleting_it() {
    let (s, os, store, _) = focus_os_setup(None);
    handle(&s, MsgType::FocusState, json!({"active": true}));
    assert_eq!(*lock(&os.toast), Some(0));
    assert!(store.load("toast").unwrap().contains("null"));
    assert!(s.focus_end());
    assert_eq!(*lock(&os.toast), None);
}

#[test]
fn focus_os_restores_on_heartbeat_loss_switch_off_and_shutdown() {
    // 30초 신호 끊김
    let (s, os, _store, _) = focus_os_setup(Some(1));
    handle(&s, MsgType::FocusState, json!({"active": true}));
    s.tick_focus(Instant::now() + Duration::from_secs(31));
    assert_eq!(*lock(&os.toast), Some(1));
    // 집중 허용 끄기
    handle(&s, MsgType::FocusState, json!({"active": true}));
    assert_eq!(*lock(&os.toast), Some(0));
    s.set_allow("focus", false);
    assert_eq!(*lock(&os.toast), Some(1));
    // 이 기능 스위치만 끄기
    s.set_allow("focus", true);
    handle(&s, MsgType::FocusState, json!({"active": true}));
    assert_eq!(*lock(&os.toast), Some(0));
    s.set_allow("focus_os", false);
    assert_eq!(*lock(&os.toast), Some(1));
    // 앱 종료
    s.set_allow("focus_os", true);
    s.focus_end();
    handle(&s, MsgType::FocusState, json!({"active": true}));
    assert_eq!(*lock(&os.toast), Some(0));
    s.shutdown();
    assert_eq!(*lock(&os.toast), Some(1));
    assert!(!s.view().focus_active);
}

#[test]
fn focus_os_recovers_after_crash_from_saved_original() {
    let os = Os::new();
    *lock(&os.toast) = Some(0); // 비정상 종료로 0이 남아 있다.
    let store = Arc::new(MemStore::default());
    store.save("toast", Some(r#"{"orig":1}"#));
    let (s, _cap, _) = svc_with(Allow::default(), os.clone());
    s.attach_store(store.clone());
    assert_eq!(*lock(&os.toast), Some(1));
    assert!(store.load("toast").is_none());
    // 새 집중이 이전 기록을 덮어써 원래 값을 잃지 않는다.
    let os2 = Os::new();
    *lock(&os2.toast) = Some(0);
    let store2 = Arc::new(MemStore::default());
    store2.save("toast", Some(r#"{"orig":1}"#));
    let (s2, _c2, _) = svc_with(gated(|a| a.focus_os = true), os2.clone());
    *lock(&s2.store) = store2.clone(); // 복원 전 상태를 흉내 낸다(attach 없이).
    handle(&s2, MsgType::FocusState, json!({"active": true}));
    assert!(store2.load("toast").unwrap().contains("\"orig\":1"));
    s2.focus_end();
    assert_eq!(*lock(&os2.toast), Some(1));
}

#[test]
fn focus_os_failures_never_leave_things_half_changed_and_retry() {
    // 기록 저장 실패 -> 알림 설정을 건드리지 않는다.
    let (s, os, store, _) = focus_os_setup(Some(1));
    store.fail_save.store(true, Ordering::SeqCst);
    handle(&s, MsgType::FocusState, json!({"active": true}));
    assert_eq!(*lock(&os.toast), Some(1));
    assert!(lock(&os.toast_writes).is_empty());
    store.fail_save.store(false, Ordering::SeqCst);
    s.focus_end();
    // 되돌리기 실패 -> 기록을 남기고 5초 뒤 다시 시도한다.
    handle(&s, MsgType::FocusState, json!({"active": true}));
    assert_eq!(*lock(&os.toast), Some(0));
    os.toast_write_ok.store(false, Ordering::SeqCst);
    s.focus_end();
    assert_eq!(*lock(&os.toast), Some(0));
    assert!(store.load("toast").is_some());
    s.tick_focus(Instant::now() + Duration::from_secs(1));
    assert_eq!(*lock(&os.toast), Some(0));
    os.toast_write_ok.store(true, Ordering::SeqCst);
    s.tick_focus(Instant::now() + Duration::from_secs(6));
    assert_eq!(*lock(&os.toast), Some(1));
    assert!(store.load("toast").is_none());
}

#[test]
fn focus_os_is_off_by_default_and_ignored_on_unsupported_os() {
    // 허용 스위치가 꺼져 있으면(기본) 집중이 켜져도 운영체제 설정은 그대로.
    let os = Os::new();
    let (s, _c, _) = svc_with(all_on(), os.clone());
    s.attach_store(Arc::new(MemStore::default()));
    handle(&s, MsgType::FocusState, json!({"active": true}));
    assert!(lock(&os.toast_writes).is_empty());
    assert!(!Allow::default().focus_os);
    // 지원하지 않는 OS(맥)에서는 켜 두어도 아무것도 하지 않는다.
    let os2 = Os::new();
    os2.toast_sup.store(false, Ordering::SeqCst);
    let (s2, _c2, _) = svc_with(gated(|a| a.focus_os = true), os2.clone());
    s2.attach_store(Arc::new(MemStore::default()));
    handle(&s2, MsgType::FocusState, json!({"active": true}));
    assert!(lock(&os2.toast_writes).is_empty());
    assert!(!s2.view().os_notify_supported);
}

#[test]
fn focus_os_restore_keeps_retrying_when_record_cannot_be_cleared_and_respects_user_change() {
    let (s, os, store, _) = focus_os_setup(Some(1));
    handle(&s, MsgType::FocusState, json!({"active": true}));
    assert_eq!(*lock(&os.toast), Some(0));
    // 기록 지우기 실패 -> 기록이 남고 재시도가 예약된다.
    store.fail_save.store(true, Ordering::SeqCst);
    s.focus_end();
    assert!(store.load("toast").is_some());
    assert!(lock(&s.inner).toast_restore_due.is_some());
    store.fail_save.store(false, Ordering::SeqCst);
    s.tick_focus(Instant::now() + Duration::from_secs(6));
    assert!(store.load("toast").is_none());
    assert_eq!(*lock(&os.toast), Some(1));
    // 집중 중 사용자가 값을 직접 바꿨다면(0이 아님) 덮어쓰지 않는다.
    handle(&s, MsgType::FocusState, json!({"active": true}));
    *lock(&os.toast) = Some(1);
    lock(&os.toast_writes).clear();
    s.focus_end();
    assert!(lock(&os.toast_writes).is_empty());
    assert!(store.load("toast").is_none());
}

#[test]
fn tick_focus_restores_when_not_focused_but_toast_still_changed() {
    let (s, os, store, _) = focus_os_setup(Some(1));
    handle(&s, MsgType::FocusState, json!({"active": true}));
    assert_eq!(*lock(&os.toast), Some(0));
    lock(&s.inner).focus = None; // 어떤 경로로든 집중만 사라지고 되돌리기가 빠진 상태
    s.tick_focus(Instant::now());
    assert_eq!(*lock(&os.toast), Some(1));
    assert!(store.load("toast").is_none());
}

#[test]
fn gated_big_transfer_asks_once_at_begin_and_lets_cancel_and_pull_through() {
    struct BigProbe(Mutex<Vec<String>>);
    impl FrameHandler for BigProbe {
        fn on_frame(&self, _d: &str, t: MsgType, _f: Flags, _r: u64, m: &Message) -> bool {
            if let (MsgType::BigReq, Message::Other(_, v)) = (t, m) {
                lock(&self.0).push(v["kind"].as_str().unwrap_or("").to_string());
                return true;
            }
            false
        }
    }
    let (s, cap, _) = svc_with(gated(|a| a.need_quick = true), Os::new());
    let probe = Arc::new(BigProbe(Mutex::new(vec![])));
    let g = GatedHandler::new(
        s.clone(),
        probe.clone(),
        ApprovalAction::QuickReceive,
        &[MsgType::BigReq],
        Box::new(|| true),
    );
    let send = |kind: &str| {
        g.on_frame(
            "dev1",
            MsgType::BigReq,
            Flags::control(),
            1,
            &Message::Other(
                MsgType::BigReq,
                json!({"req": "q1", "kind": kind, "xfer": "x9", "push": "p1"}),
            ),
        )
    };
    // 승인 전 청크는 거절
    send("big_chunk");
    assert_eq!(cap.of(MsgType::BigRes)[0]["status"], "denied");
    send("big_begin");
    assert!(lock(&probe.0).is_empty());
    let id = pending_id(&cap);
    decide(&s, &id, "approve");
    assert_eq!(*lock(&probe.0), vec!["big_begin".to_string()]);
    send("big_chunk");
    send("big_end");
    assert_eq!(lock(&probe.0).len(), 3);
    // 끝이 지나간 뒤 같은 전송의 조각은 다시 거절된다
    send("big_chunk");
    assert_eq!(lock(&probe.0).len(), 3);
    // 취소·당겨 가기는 승인 없이 통과
    let n = cap.of(MsgType::ApprovalRequest).len();
    send("pull");
    send("push_reply");
    send("big_cancel");
    assert_eq!(lock(&probe.0).len(), 6);
    assert_eq!(cap.of(MsgType::ApprovalRequest).len(), n);
}
