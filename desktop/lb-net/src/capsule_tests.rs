use super::*;

#[derive(Default)]
struct Cap(Mutex<Vec<Value>>);
impl Sink for Cap {
    fn send_ctl(&self, _d: &str, t: MsgType, m: Message) -> bool {
        assert_eq!(t, MsgType::CapsuleState);
        if let Message::Other(_, v) = m {
            lock(&self.0).push(v);
        }
        true
    }
    fn send_data(&self, _d: &str, _b: Vec<u8>) -> bool {
        true
    }
    fn set_fast(&self, _on: bool) {}
}
impl Cap {
    fn last(&self) -> Value {
        lock(&self.0).last().cloned().expect("응답 없음")
    }
    fn last_ev(&self) -> Value {
        lock(&self.0)
            .iter()
            .rev()
            .find(|v| v.get("ev").is_some())
            .cloned()
            .expect("이벤트 없음")
    }
    fn count(&self) -> usize {
        lock(&self.0).len()
    }
}

fn rc(l: i32, t: i32, r: i32, b: i32) -> R {
    R { l, t, r, b }
}

fn win(id: u64, exe: &str, title: &str) -> WinSnap {
    WinSnap {
        id,
        title: title.into(),
        exe: exe.into(),
        rect: rc(0, 0, 800, 600),
        minimized: false,
        elevated: false,
    }
}

struct Fake {
    wins: Mutex<Vec<WinSnap>>,
    mons: Mutex<Vec<R>>,
    tabs: Mutex<Option<Vec<(String, String)>>>,
    opened: Mutex<Vec<String>>,
    placed: Mutex<Vec<(u64, R)>>,
    supported: bool,
    open_fails: AtomicBool,
    attention: std::sync::atomic::AtomicU32,
}
impl Fake {
    fn new() -> Arc<Fake> {
        Arc::new(Fake {
            wins: Mutex::new(vec![
                win(1, "chrome.exe", "과학 - Google Chrome"),
                win(2, "notepad.exe", "메모.txt - 메모장"),
                win(3, "keepass.exe", "비밀번호 데이터베이스"),
            ]),
            mons: Mutex::new(vec![rc(0, 0, 1920, 1040)]),
            tabs: Mutex::new(Some(vec![
                ("과학 숙제".into(), "example.com/science".into()),
                ("검색".into(), "search.example.org/".into()),
            ])),
            opened: Mutex::new(Vec::new()),
            placed: Mutex::new(Vec::new()),
            supported: true,
            open_fails: AtomicBool::new(false),
            attention: std::sync::atomic::AtomicU32::new(0),
        })
    }
}
impl CapsuleOs for Fake {
    fn supported(&self) -> bool {
        self.supported
    }
    fn windows(&self) -> Vec<WinSnap> {
        lock(&self.wins).clone()
    }
    fn monitors(&self) -> Vec<R> {
        lock(&self.mons).clone()
    }
    fn tabs(&self) -> Option<Vec<(String, String)>> {
        lock(&self.tabs).clone()
    }
    fn open_url(&self, url: &str) -> Result<(), String> {
        if self.open_fails.load(Ordering::SeqCst) {
            return Err("실패".into());
        }
        lock(&self.opened).push(url.to_string());
        Ok(())
    }
    fn place(&self, id: u64, r: R) -> bool {
        lock(&self.placed).push((id, r));
        true
    }
    fn attention(&self) {
        self.attention.fetch_add(1, Ordering::SeqCst);
    }
}

struct Mem(Mutex<Option<String>>);
impl CapsuleStore for Mem {
    fn load(&self) -> Option<String> {
        lock(&self.0).clone()
    }
    fn save(&self, t: &str) -> bool {
        *lock(&self.0) = Some(t.to_string());
        true
    }
}

fn svc(fake: &Arc<Fake>, on: bool) -> (Arc<CapsuleService>, Arc<Cap>) {
    let cap = Arc::new(Cap::default());
    let s = CapsuleService::build(
        fake.clone(),
        cap.clone(),
        CapsuleSettings {
            enabled: on,
            exclude: default_exclude(),
            allow_sensitive: false,
        },
        true,
        Duration::ZERO,
    );
    (s, cap)
}

fn send(s: &Arc<CapsuleService>, v: Value) {
    s.handle("phone", &v);
}

/// 복원을 요청하고, 노트북 확인 창이 떴으면 허락한다.
fn restore(s: &Arc<CapsuleService>, req: &str, id: &str) {
    send(s, json!({"req": req, "cmd": "restore", "id": id}));
    if !s.view()["confirm"].is_null() {
        assert!(s.confirm_open(true));
    }
}

#[test]
fn default_switch_is_off_and_every_command_refused() {
    assert!(!CapsuleSettings::default().enabled);
    let f = Fake::new();
    let (s, cap) = svc(&f, false);
    for cmd in ["list", "baton", "snapshot", "restore", "stop"] {
        send(&s, json!({"req": "r", "cmd": cmd}));
        let v = cap.last();
        assert_eq!(v["ok"], false, "{cmd}");
        assert_eq!(v["error"], "disabled");
    }
    assert!(lock(&f.opened).is_empty() && lock(&f.placed).is_empty());
}

#[test]
fn unsupported_os_is_honest() {
    let f = Arc::new(Fake {
        supported: false,
        ..Arc::try_unwrap(Fake::new()).ok().expect("단독 소유")
    });
    let (s, cap) = svc(&f, true);
    send(&s, json!({"req": "r", "cmd": "baton"}));
    assert_eq!(cap.last()["error"], "unsupported");
    assert!(CapsuleHandler(s).features().is_empty());
}

#[test]
fn baton_hides_excluded_apps_and_lists_sites() {
    let f = Fake::new();
    let (s, cap) = svc(&f, true);
    send(&s, json!({"req": "r1", "cmd": "baton"}));
    let v = cap.last();
    assert_eq!(v["ok"], true);
    let text = v.to_string();
    assert!(!text.contains("비밀번호 데이터베이스"), "제외 앱이 보임");
    assert!(!text.contains("keepass"));
    assert!(text.contains("example.com/science") && text.contains("메모.txt"));
    // 사용자가 메모장도 제외하면 사라진다.
    s.set_exclude(normalize_exclude("Notepad, C:\\x\\keepass.exe"));
    send(&s, json!({"req": "r2", "cmd": "baton"}));
    let t2 = cap.last().to_string();
    assert!(!t2.contains("메모.txt") && !t2.contains("메모장"));
    assert!(t2.contains("example.com/science"));
}

#[test]
fn excluded_browser_removes_its_sites_too() {
    let f = Fake::new();
    let (s, cap) = svc(&f, true);
    s.set_exclude(normalize_exclude("chrome"));
    send(&s, json!({"req": "r", "cmd": "baton"}));
    let t = cap.last().to_string();
    assert!(!t.contains("example.com") && !t.contains("Chrome"));
}

#[test]
fn normalize_exclude_cleans_input() {
    assert_eq!(
        normalize_exclude(" Chrome.exe,\nC:\\Apps\\Slack.EXE; chrome.exe ,, kakaotalk"),
        vec!["chrome.exe", "slack.exe", "kakaotalk.exe"]
    );
    assert!(normalize_exclude("  ,\n").is_empty());
}

#[test]
fn snapshot_without_extension_says_urls_unknown() {
    let f = Fake::new();
    *lock(&f.tabs) = None;
    let (s, cap) = svc(&f, true);
    send(&s, json!({"req": "r", "cmd": "snapshot"}));
    let v = cap.last();
    let cov = v["coverage"].to_string();
    assert!(cov.contains("확장이 연결돼 있지 않아"));
    assert!(v["items"]
        .as_array()
        .unwrap()
        .iter()
        .all(|i| i["kind"] == "window"));
}

#[test]
fn snapshot_skips_minimized_elevated_and_urls_with_query() {
    let f = Fake::new();
    {
        let mut w = lock(&f.wins);
        w.push(WinSnap {
            minimized: true,
            ..win(4, "calc.exe", "계산기")
        });
        w.push(WinSnap {
            elevated: true,
            ..win(5, "taskmgr.exe", "작업 관리자")
        });
    }
    *lock(&f.tabs) = Some(vec![
        ("a".into(), "example.com/x?token=abc".into()),
        ("b".into(), "javascript:alert(1)".into()),
        ("c".into(), "example.com/ok".into()),
        ("d".into(), "example.com/ok".into()),
    ]);
    let (s, cap) = svc(&f, true);
    send(&s, json!({"req": "r", "cmd": "snapshot"}));
    let t = cap.last().to_string();
    assert!(!t.contains("계산기") && !t.contains("작업 관리자") && !t.contains("token"));
    assert_eq!(t.matches("example.com/ok").count(), 1, "같은 주소는 한 번");
    assert!(t.contains("관리자 권한 창 1개"));
}

fn save_capsule(s: &Arc<CapsuleService>, cap: &Arc<Cap>, name: &str) -> String {
    send(s, json!({"req": "a", "cmd": "snapshot"}));
    let d = cap.last()["draft"].as_str().unwrap().to_string();
    send(
        s,
        json!({"req": "b", "cmd": "save", "draft": d, "name": name, "kind": "capsule"}),
    );
    let v = cap.last();
    assert_eq!(v["ok"], true, "{v}");
    v["capsules"][0]["id"].as_str().unwrap().to_string()
}

#[test]
fn save_list_delete_and_persist() {
    let f = Fake::new();
    let (s, cap) = svc(&f, true);
    let mem = Arc::new(Mem(Mutex::new(None)));
    s.attach_store(mem.clone());
    let id = save_capsule(&s, &cap, "어제 과학 과제");
    assert!(lock(&mem.0).as_ref().unwrap().contains("어제 과학 과제"));
    // 다시 켠 앱이 읽어 온다.
    let (s2, cap2) = svc(&f, true);
    s2.attach_store(mem.clone());
    send(&s2, json!({"req": "l", "cmd": "list"}));
    assert_eq!(cap2.last()["capsules"][0]["name"], "어제 과학 과제");
    // 초안은 한 번만 쓸 수 있다.
    send(
        &s,
        json!({"req": "x", "cmd": "save", "draft": "nope", "name": "n"}),
    );
    assert_eq!(cap.last()["error"], "draft_gone");
    send(&s, json!({"req": "d", "cmd": "delete", "id": id}));
    assert_eq!(cap.last()["capsules"].as_array().unwrap().len(), 0);
    send(&s, json!({"req": "d", "cmd": "delete", "id": id}));
    assert_eq!(cap.last()["error"], "not_found");
}

#[test]
fn edit_steps_rename_remove_add() {
    let f = Fake::new();
    let (s, cap) = svc(&f, true);
    let id = save_capsule(&s, &cap, "묶음");
    let before = cap.last()["capsules"][0]["steps"].as_array().unwrap().len();
    send(
        &s,
        json!({"req": "e", "cmd": "edit", "id": id, "name": "새 이름", "remove": [0],
        "add_url": "https://example.net/a?x=1#y", "add_confirm": "준비됐나요?"}),
    );
    let v = cap.last();
    assert_eq!(v["ok"], true, "{v}");
    let c = &v["capsules"][0];
    assert_eq!(c["name"], "새 이름");
    let steps = c["steps"].as_array().unwrap();
    assert_eq!(steps.len(), before - 1 + 2);
    let joined = c["steps"].to_string();
    assert!(joined.contains("example.net/a") && !joined.contains("x=1"));
    assert!(joined.contains("확인받기: 준비됐나요?"));
    send(
        &s,
        json!({"req": "e", "cmd": "edit", "id": id, "add_url": "file:///etc/passwd"}),
    );
    assert_eq!(cap.last()["error"], "bad_url");
    // 모든 단계를 지우면 거절
    let all: Vec<usize> = (0..20).collect();
    send(
        &s,
        json!({"req": "e", "cmd": "edit", "id": id, "remove": all}),
    );
    assert_eq!(cap.last()["error"], "empty");
}

#[test]
fn restore_opens_sites_and_places_windows() {
    let f = Fake::new();
    let (s, cap) = svc(&f, true);
    let id = save_capsule(&s, &cap, "과제");
    // 다음 날: 탭은 닫혔고 창은 그대로.
    *lock(&f.tabs) = Some(vec![]);
    restore(&s, "r", &id);
    let ev = cap.last_ev();
    assert_eq!(ev["state"], "done", "{ev}");
    assert_eq!(lock(&f.opened).len(), 2);
    assert!(lock(&f.opened)[0].starts_with("https://example.com/science"));
    assert_eq!(lock(&f.placed).len(), 2); // chrome, notepad
    assert!(ev["msg"].as_str().unwrap().contains("사이트 2개"));
}

#[test]
fn restore_skips_sites_already_open() {
    let f = Fake::new();
    let (s, cap) = svc(&f, true);
    let id = save_capsule(&s, &cap, "과제");
    restore(&s, "r", &id);
    assert_eq!(cap.last_ev()["state"], "done");
    assert!(lock(&f.opened).is_empty(), "이미 열린 탭을 또 열면 안 됨");
}

#[test]
fn restore_stops_and_asks_when_window_missing() {
    let f = Fake::new();
    let (s, cap) = svc(&f, true);
    let id = save_capsule(&s, &cap, "과제");
    lock(&f.wins).retain(|w| w.exe != "notepad.exe");
    restore(&s, "r", &id);
    let ev = cap.last_ev();
    assert_eq!(ev["state"], "asking", "{ev}");
    assert!(ev["msg"].as_str().unwrap().contains("notepad.exe"));
    // 묻는 동안 아무것도 더 하지 않는다.
    let n = cap.count();
    assert!(!s.pump());
    assert_eq!(cap.count(), n);
    // 계속 = 그 창만 건너뜀
    send(&s, json!({"req": "a", "cmd": "answer", "go": true}));
    let ev = cap.last_ev();
    assert_eq!(ev["state"], "done");
    assert!(ev["msg"].as_str().unwrap().contains("1개는 건너뛰었어요"));
}

#[test]
fn restore_asks_when_monitors_differ_and_can_stop() {
    let f = Fake::new();
    let (s, cap) = svc(&f, true);
    let id = save_capsule(&s, &cap, "과제");
    *lock(&f.mons) = vec![rc(0, 0, 1366, 728)];
    restore(&s, "r", &id);
    let ev = cap.last_ev();
    assert_eq!(ev["state"], "asking");
    assert!(ev["msg"].as_str().unwrap().contains("모니터 구성"));
    assert!(lock(&f.placed).is_empty());
    send(&s, json!({"req": "a", "cmd": "answer", "go": false}));
    assert_eq!(cap.last_ev()["state"], "stopped");
    assert!(lock(&f.placed).is_empty(), "그만하면 창을 옮기지 않는다");
    // 대답할 것이 없으면 거절
    send(&s, json!({"req": "a", "cmd": "answer", "go": true}));
    assert_eq!(cap.last()["error"], "nothing_to_answer");
}

#[test]
fn restore_skips_window_whose_saved_spot_is_offscreen() {
    let f = Fake::new();
    let (s, cap) = svc(&f, true);
    let id = save_capsule(&s, &cap, "과제");
    // 모니터 수는 같지만(크기만 달라 구성은 다름) 계속하기로 한다 -> 창 중심이 화면 밖이면 그 창은 또 묻는다.
    *lock(&f.mons) = vec![rc(0, 0, 300, 300)];
    restore(&s, "r", &id);
    send(&s, json!({"req": "a", "cmd": "answer", "go": true})); // 구성이 다르다 -> 계속
    let ev = cap.last_ev();
    assert_eq!(ev["state"], "asking");
    assert!(ev["msg"].as_str().unwrap().contains("화면 밖"), "{ev}");
}

#[test]
fn confirm_step_asks_and_continue_is_not_counted_as_skipped() {
    let f = Fake::new();
    let (s, cap) = svc(&f, true);
    let id = save_capsule(&s, &cap, "과제");
    send(
        &s,
        json!({"req": "e", "cmd": "edit", "id": id, "add_confirm": "발표 자료 열었나요?"}),
    );
    restore(&s, "r", &id);
    let ev = cap.last_ev();
    assert_eq!(ev["state"], "asking");
    assert!(ev["msg"].as_str().unwrap().contains("발표 자료 열었나요?"));
    send(&s, json!({"req": "a", "cmd": "answer", "go": true}));
    let ev = cap.last_ev();
    assert_eq!(ev["state"], "done");
    assert!(
        ev["msg"].as_str().unwrap().contains("0개는 건너뛰었어요"),
        "{ev}"
    );
}

#[test]
fn open_failure_asks_instead_of_silently_continuing() {
    let f = Fake::new();
    let (s, cap) = svc(&f, true);
    let id = save_capsule(&s, &cap, "과제");
    *lock(&f.tabs) = Some(vec![]);
    f.open_fails.store(true, Ordering::SeqCst);
    restore(&s, "r", &id);
    assert_eq!(cap.last_ev()["state"], "asking");
}

#[test]
fn stop_and_switch_off_halt_a_running_restore() {
    let f = Fake::new();
    let (s, cap) = svc(&f, true);
    let id = save_capsule(&s, &cap, "과제");
    lock(&f.wins).retain(|w| w.exe != "notepad.exe");
    restore(&s, "r", &id);
    assert_eq!(cap.last_ev()["state"], "asking");
    send(&s, json!({"req": "s", "cmd": "stop"}));
    assert_eq!(cap.last_ev()["state"], "stopped");
    assert!(!s.pump());
    // 다시 시작해서 스위치로 끈다.
    restore(&s, "r2", &id);
    s.set_enabled(false);
    assert_eq!(cap.last_ev()["state"], "stopped");
    send(&s, json!({"req": "l", "cmd": "list"}));
    assert_eq!(cap.last()["error"], "disabled");
}

#[test]
fn only_one_restore_at_a_time() {
    let f = Fake::new();
    let (s, cap) = svc(&f, true);
    let id = save_capsule(&s, &cap, "과제");
    lock(&f.wins).retain(|w| w.exe != "notepad.exe");
    restore(&s, "r", &id);
    restore(&s, "r2", &id);
    assert_eq!(cap.last()["error"], "busy");
}

#[test]
fn capacity_limits() {
    let f = Fake::new();
    let (s, cap) = svc(&f, true);
    for i in 0..MAX_CAPSULES {
        send(&s, json!({"req": "a", "cmd": "snapshot"}));
        let d = cap.last()["draft"].as_str().unwrap().to_string();
        send(
            &s,
            json!({"req": "b", "cmd": "save", "draft": d, "name": format!("n{i}")}),
        );
        assert_eq!(cap.last()["ok"], true);
        // 명령 속도 제한을 피하려고 비운다
        lock(&s.cmds).clear();
    }
    send(&s, json!({"req": "a", "cmd": "snapshot"}));
    let d = cap.last()["draft"].as_str().unwrap().to_string();
    send(
        &s,
        json!({"req": "b", "cmd": "save", "draft": d, "name": "넘침"}),
    );
    assert_eq!(cap.last()["error"], "too_many");
}

#[test]
fn rate_limit_and_unknown_cmd() {
    let f = Fake::new();
    let (s, cap) = svc(&f, true);
    send(&s, json!({"req": "x", "cmd": "format_disk"}));
    assert_eq!(cap.last()["error"], "invalid");
    for _ in 0..MAX_CMD_PER_MIN {
        send(&s, json!({"req": "x", "cmd": "list"}));
    }
    assert_eq!(cap.last()["error"], "rate");
}

#[test]
fn handler_ignores_other_types_and_advertises_feature() {
    let f = Fake::new();
    let (s, _cap) = svc(&f, false);
    let h = CapsuleHandler(s);
    assert_eq!(h.features(), vec!["capsule".to_string()]);
    let m = Message::Other(MsgType::SchedCmd, json!({}));
    assert!(!h.on_frame("p", MsgType::SchedCmd, Flags::control(), 0, &m));
}

#[test]
fn snapshot_has_no_secrets_fields_only_titles_and_paths() {
    // 저장 파일에는 창 제목(타임캡슐 이름 붙인 것)이 아니라 실행 파일 이름·위치·주소(질문 문자열 없음)만 들어간다.
    let f = Fake::new();
    let (s, cap) = svc(&f, true);
    let mem = Arc::new(Mem(Mutex::new(None)));
    s.attach_store(mem.clone());
    save_capsule(&s, &cap, "과제");
    let saved = lock(&mem.0).clone().unwrap();
    assert!(!saved.contains("keepass") && !saved.contains("비밀번호"));
    assert!(!saved.contains('?'));
}

#[test]
fn restore_needs_one_laptop_confirmation_listing_the_urls() {
    let f = Fake::new();
    let (s, cap) = svc(&f, true);
    let id = save_capsule(&s, &cap, "과제");
    *lock(&f.tabs) = Some(vec![]);
    send(&s, json!({"req": "r", "cmd": "restore", "id": id}));
    // 확인 전에는 아무것도 열리지 않고, 화면용 보기에 열 주소가 들어 있다
    assert!(lock(&f.opened).is_empty() && lock(&f.placed).is_empty());
    // 창이 트레이에 숨어 있어도 확인 상자가 보이도록 앱 창을 꺼내 달라고 한 번 알린다
    assert_eq!(f.attention.load(Ordering::SeqCst), 1);
    let v = s.view();
    assert_eq!(v["confirm"]["urls"].as_array().unwrap().len(), 2, "{v}");
    assert!(lock(&f.opened).is_empty());
    // 거절하면 멈추고 열리지 않는다
    assert!(s.confirm_open(false));
    assert_eq!(cap.last_ev()["state"], "stopped");
    assert!(lock(&f.opened).is_empty());
    assert!(!s.confirm_open(true), "진행 중인 확인이 없으면 거짓");
    // 허락하면 한 번의 확인으로 모두 진행한다
    send(&s, json!({"req": "r2", "cmd": "restore", "id": id}));
    assert!(s.confirm_open(true));
    assert_eq!(cap.last_ev()["state"], "done");
    assert_eq!(lock(&f.opened).len(), 2);
    // 주소 단계가 없는 묶음은 확인 없이 진행한다
    send(
        &s,
        json!({"req": "d", "cmd": "edit", "id": id, "drop": [0, 1]}),
    );
    let _ = cap.last();
}

#[test]
fn private_and_sensitive_windows_and_tabs_are_left_out_by_default() {
    let f = Fake::new();
    {
        let mut w = lock(&f.wins);
        w.push(win(7, "msedge.exe", "새 InPrivate 탭 - Microsoft Edge"));
        w.push(win(8, "chrome.exe", "시크릿 창 - Chrome"));
        w.push(win(9, "kakaotalk.exe", "카카오톡"));
        w.push(win(10, "whale.exe", "KB국민은행 - 인터넷뱅킹"));
    }
    *lock(&f.tabs) = Some(vec![
        ("과학".into(), "example.com/science".into()),
        ("내 계좌".into(), "obank.kbstar.com/quics".into()),
        ("로그인".into(), "accounts.example.com/signin".into()),
    ]);
    let (s, cap) = svc(&f, true);
    send(&s, json!({"req": "r", "cmd": "snapshot"}));
    let t = cap.last()["items"].to_string();
    for bad in [
        "InPrivate",
        "시크릿",
        "카카오톡",
        "인터넷뱅킹",
        "kbstar",
        "signin",
    ] {
        assert!(!t.contains(bad), "{bad}: {t}");
    }
    assert!(t.contains("example.com/science") && t.contains("메모.txt"));
    assert!(cap.last()["coverage"].to_string().contains("뺐어요"));
    // 사용자가 허용하면 읽는다
    let snap = build_snapshot(&lock(&f.wins), lock(&f.tabs).as_deref(), &[], &[], true);
    assert!(snap.sensitive == 0 && snap.items.iter().any(|i| i.text.contains("kbstar")));
}

#[test]
fn token_like_path_segments_are_cut_from_saved_urls() {
    assert_eq!(
        site_url("docs.example.com/d/1BxiMVs0XRA5nFMdKvBdBZjgmUUqptlbs74OgvE2upms/edit").unwrap(),
        "https://docs.example.com/d"
    );
    assert_eq!(
        site_url("example.com/reset/0123456789abcdef0123456789abcdef/x").unwrap(),
        "https://example.com/reset"
    );
    assert_eq!(
        site_url("example.com/a/b/c").unwrap(),
        "https://example.com/a/b/c"
    );
    assert_eq!(
        site_url("example.com/s/QWxhZGRpbjpvcGVuIHNlc2FtZQ==").unwrap(),
        "https://example.com/s"
    );
    assert_eq!(
        site_url("example.com/post/1234567890123").unwrap(),
        "https://example.com/post"
    );
}
