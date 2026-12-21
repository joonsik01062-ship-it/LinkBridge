use super::*;

#[derive(Default)]
struct Cap(Mutex<Vec<(MsgType, Value)>>);
impl Sink for Cap {
    fn send_ctl(&self, _d: &str, t: MsgType, m: Message) -> bool {
        if let Message::Other(_, v) = m {
            lock(&self.0).push((t, v));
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
        lock(&self.0).last().cloned().expect("응답 없음")
    }
    fn count(&self) -> usize {
        lock(&self.0).len()
    }
}

struct Fake {
    wins: Mutex<Vec<WinEntry>>,
    placed: Mutex<Vec<(u64, PxRect)>>,
    minimized: Mutex<Vec<u64>>,
    closed: Mutex<Vec<u64>>,
    restored: Mutex<Vec<u64>>,
    deny: Mutex<HashSet<u64>>,
    supported: bool,
}
impl Fake {
    fn new(n: u64) -> Arc<Self> {
        Arc::new(Fake {
            wins: Mutex::new(
                (1..=n)
                    .map(|i| WinEntry {
                        id: i,
                        title: format!("창{i}"),
                        exe: "x.exe".into(),
                        minimized: false,
                        rect: Some(PxRect {
                            left: 100 * i as i32,
                            top: 50,
                            right: 100 * i as i32 + 400,
                            bottom: 450,
                        }),
                        elevated: None,
                    })
                    .collect(),
            ),
            placed: Mutex::new(vec![]),
            minimized: Mutex::new(vec![]),
            closed: Mutex::new(vec![]),
            restored: Mutex::new(vec![]),
            deny: Mutex::new(HashSet::new()),
            supported: true,
        })
    }
}
impl LayoutBackend for Fake {
    fn supported(&self) -> bool {
        self.supported
    }
    fn monitors(&self) -> Vec<MonEntry> {
        vec![
            MonEntry {
                work: PxRect {
                    left: 0,
                    top: 0,
                    right: 1920,
                    bottom: 1040,
                },
                primary: true,
            },
            MonEntry {
                work: PxRect {
                    left: 1920,
                    top: 0,
                    right: 3840,
                    bottom: 1080,
                },
                primary: false,
            },
        ]
    }
    fn windows(&self) -> Vec<WinEntry> {
        lock(&self.wins).clone()
    }
    fn save(&self, id: u64) -> Option<Saved> {
        Some(Saved(vec![id as i64]))
    }
    fn place(&self, id: u64, r: PxRect) -> bool {
        if lock(&self.deny).contains(&id) {
            return false;
        }
        lock(&self.placed).push((id, r));
        true
    }
    fn minimize(&self, id: u64) -> bool {
        lock(&self.minimized).push(id);
        true
    }
    fn screen(&self) -> Option<PxRect> {
        Some(PxRect {
            left: 0,
            top: 0,
            right: 1920,
            bottom: 1080,
        })
    }
    fn close(&self, id: u64) -> bool {
        lock(&self.closed).push(id);
        true
    }
    fn restore(&self, id: u64, _s: &Saved) -> bool {
        lock(&self.restored).push(id);
        true
    }
}

fn rig(n: u64, allowed: bool) -> (Arc<LayoutService>, Arc<Fake>, Arc<Cap>, Arc<AtomicBool>) {
    let fake = Fake::new(n);
    let cap = Arc::new(Cap::default());
    let flag = Arc::new(AtomicBool::new(allowed));
    let f2 = flag.clone();
    let svc = LayoutService::build(
        fake.clone(),
        cap.clone(),
        Arc::new(move || f2.load(Ordering::Relaxed)),
        true,
    );
    (svc, fake, cap, flag)
}

fn send(svc: &Arc<LayoutService>, t: MsgType, v: Value) -> bool {
    LayoutHandler(svc.clone()).on_frame("dev", t, Flags::control(), 1, &Message::Other(t, v))
}

fn two_slots() -> Value {
    json!([
        {"x":0,"y":0,"w":5000,"h":10000,"window_id":"1"},
        {"x":5000,"y":0,"w":5000,"h":10000,"window_id":"2"}
    ])
}

#[test]
fn slots_validation() {
    assert_eq!(parse_slots(&two_slots()).unwrap().len(), 2);
    assert_eq!(parse_slots(&json!([])), Err("invalid"));
    assert_eq!(parse_slots(&json!("x")), Err("invalid"));
    assert_eq!(
        parse_slots(&json!([{"x":0,"y":0,"w":10001,"h":10}])),
        Err("out_of_range")
    );
    assert_eq!(
        parse_slots(&json!([{"x":-1,"y":0,"w":10,"h":10}])),
        Err("out_of_range")
    );
    assert_eq!(
        parse_slots(&json!([{"x":0,"y":0,"w":0,"h":10}])),
        Err("out_of_range")
    );
    assert_eq!(parse_slots(&json!([{"x":0,"y":0,"w":10}])), Err("invalid"));
    assert_eq!(
        parse_slots(&json!([{"x":0,"y":0,"w":10,"h":10,"window_id":"abc"}])),
        Err("invalid")
    );
    let dup = json!([
        {"x":0,"y":0,"w":100,"h":100,"window_id":"1"},
        {"x":200,"y":0,"w":100,"h":100,"window_id":"1"}
    ]);
    assert_eq!(parse_slots(&dup), Err("duplicate_window"));
    let ov = json!([
        {"x":0,"y":0,"w":6000,"h":10000},
        {"x":5000,"y":0,"w":5000,"h":10000}
    ]);
    assert_eq!(parse_slots(&ov), Err("overlap"));
    let many: Vec<Value> = (0..13)
        .map(|i| json!({"x": i * 700, "y": 0, "w": 700, "h": 100}))
        .collect();
    assert_eq!(parse_slots(&Value::Array(many)), Err("too_many_slots"));
}

#[test]
fn touching_slots_are_not_overlap() {
    let a = Slot {
        x: 0,
        y: 0,
        w: 5000,
        h: 10000,
        window_id: None,
    };
    let b = Slot {
        x: 5000,
        y: 0,
        w: 5000,
        h: 10000,
        window_id: None,
    };
    assert!(!overlaps(&a, &b, 0));
    let c = Slot {
        x: 4990,
        y: 0,
        w: 5000,
        h: 10000,
        window_id: None,
    };
    assert!(!overlaps(&a, &c, OVERLAP_TOL) && overlaps(&a, &c, 5));
}

#[test]
fn pixel_edges_meet_without_gap() {
    let work = PxRect {
        left: 100,
        top: 50,
        right: 1101,
        bottom: 851,
    };
    let a = Slot {
        x: 0,
        y: 0,
        w: 3333,
        h: 10000,
        window_id: None,
    };
    let b = Slot {
        x: 3333,
        y: 0,
        w: 6667,
        h: 10000,
        window_id: None,
    };
    let (ra, _) = to_pixels(&a, work);
    let (rb, _) = to_pixels(&b, work);
    assert_eq!(ra.right, rb.left);
    assert_eq!((ra.left, rb.right), (work.left, work.right));
    assert_eq!((ra.top, ra.bottom), (work.top, work.bottom));
}

#[test]
fn tiny_slot_grows_to_min_inside_work_area() {
    let work = PxRect {
        left: 0,
        top: 0,
        right: 1920,
        bottom: 1080,
    };
    let s = Slot {
        x: 9900,
        y: 9900,
        w: 100,
        h: 100,
        window_id: None,
    };
    let (r, adj) = to_pixels(&s, work);
    assert!(adj);
    assert!(r.width() >= MIN_W && r.height() >= MIN_H);
    assert!(r.right <= work.right && r.bottom <= work.bottom && r.left >= 0 && r.top >= 0);
    let big = Slot {
        x: 0,
        y: 0,
        w: 10000,
        h: 10000,
        window_id: None,
    };
    assert!(!to_pixels(&big, work).1);
}

#[test]
fn undo_stack_keeps_last_five() {
    let mut u = UndoStack::default();
    for i in 0..8 {
        u.push(UndoEntry {
            id: format!("u{i}"),
            windows: vec![],
        });
    }
    assert_eq!(u.len(), MAX_UNDO);
    assert!(u.take("u0").is_none() && u.take("u2").is_none());
    assert!(u.take("u3").is_some() && u.take("u3").is_none());
    assert_eq!(u.len(), 4);
}

#[test]
fn limiter_caps_per_minute() {
    let mut l = Limiter::default();
    let t = Instant::now();
    for _ in 0..MAX_PER_MIN {
        assert!(l.allow(t));
    }
    assert!(!l.allow(t));
    assert!(l.allow(t + Duration::from_secs(61)));
}

#[test]
fn list_returns_windows_and_monitors() {
    let (svc, _f, cap, _) = rig(3, true);
    assert!(send(
        &svc,
        MsgType::LayoutListRequest,
        json!({"request_id": "r1"})
    ));
    let (t, v) = cap.last();
    assert_eq!(t, MsgType::LayoutList);
    assert_eq!(v["ok"], true);
    assert_eq!(v["request_id"], "r1");
    assert_eq!(v["windows"].as_array().unwrap().len(), 3);
    assert_eq!(v["windows"][0]["id"], "1");
    assert_eq!(v["monitors"].as_array().unwrap().len(), 2);
    assert_eq!(v["monitors"][0]["primary"], true);
}

#[test]
fn disabled_switch_and_unsupported_are_refused() {
    let (svc, _f, cap, flag) = rig(2, false);
    send(&svc, MsgType::LayoutListRequest, json!({"request_id": "a"}));
    assert_eq!(cap.last().1["error"], "disabled");
    flag.store(true, Ordering::Relaxed);
    send(&svc, MsgType::LayoutListRequest, json!({"request_id": "a"}));
    assert_eq!(cap.last().1["ok"], true);
    flag.store(false, Ordering::Relaxed);
    send(
        &svc,
        MsgType::LayoutApply,
        json!({"request_id":"b","monitor":0,"slots":two_slots()}),
    );
    assert_eq!(cap.last().1["error"], "disabled");

    let fake = Arc::new(Fake {
        supported: false,
        ..Arc::try_unwrap(Fake::new(1)).ok().unwrap()
    });
    let cap2 = Arc::new(Cap::default());
    let svc2 = LayoutService::build(fake, cap2.clone(), Arc::new(|| true), true);
    send(
        &svc2,
        MsgType::LayoutListRequest,
        json!({"request_id": "z"}),
    );
    assert_eq!(cap2.last().1["error"], "unsupported");
    assert!(LayoutHandler(svc2).features().is_empty());
}

#[test]
fn features_advertise_layout_when_supported() {
    let (svc, ..) = rig(1, false);
    assert_eq!(
        LayoutHandler(svc).features(),
        vec!["layout", "layout_rect", "layout_close"]
    );
}

#[test]
fn apply_places_windows_in_order_and_undo_restores() {
    let (svc, fake, cap, _) = rig(3, true);
    send(&svc, MsgType::LayoutListRequest, json!({"request_id": "l"}));
    send(
        &svc,
        MsgType::LayoutApply,
        json!({"request_id":"r","monitor":0,"slots":two_slots(),"minimize_rest":true}),
    );
    let (t, v) = cap.last();
    assert_eq!(t, MsgType::LayoutResult);
    assert_eq!(v["ok"], true);
    assert_eq!(v["placed"], 2);
    assert_eq!(v["items"][0]["status"], "ok");
    assert_eq!(v["minimized"], json!(["3"]));
    let placed = lock(&fake.placed).clone();
    assert_eq!(placed[0].0, 1);
    assert_eq!(
        placed[0].1,
        PxRect {
            left: 0,
            top: 0,
            right: 960,
            bottom: 1040
        }
    );
    assert_eq!(
        placed[1].1,
        PxRect {
            left: 960,
            top: 0,
            right: 1920,
            bottom: 1040
        }
    );
    let undo_id = v["undo_id"].as_str().unwrap().to_string();
    assert_eq!(svc.undo_len(), 1);

    send(
        &svc,
        MsgType::LayoutUndo,
        json!({"request_id":"u","undo_id":undo_id}),
    );
    let (_, u) = cap.last();
    assert_eq!(u["kind"], "undo");
    assert_eq!(u["restored"], 3);
    assert_eq!(u["failed"], 0);
    assert_eq!(svc.undo_len(), 0);
    // 같은 번호로 두 번 되돌릴 수 없다.
    send(
        &svc,
        MsgType::LayoutUndo,
        json!({"request_id":"u2","undo_id":undo_id}),
    );
    assert_eq!(cap.last().1["error"], "no_undo");
}

#[test]
fn rest_stays_when_not_asked_to_minimize() {
    let (svc, fake, cap, _) = rig(3, true);
    send(&svc, MsgType::LayoutListRequest, json!({"request_id": "l"}));
    send(
        &svc,
        MsgType::LayoutApply,
        json!({"request_id":"r","monitor":0,"slots":two_slots()}),
    );
    assert_eq!(cap.last().1["ok"], true);
    assert!(lock(&fake.minimized).is_empty());
}

#[test]
fn empty_slot_is_left_empty() {
    let (svc, fake, cap, _) = rig(1, true);
    send(&svc, MsgType::LayoutListRequest, json!({"request_id": "l"}));
    let slots = json!([
        {"x":0,"y":0,"w":5000,"h":10000,"window_id":"1"},
        {"x":5000,"y":0,"w":5000,"h":10000,"window_id":null}
    ]);
    send(
        &svc,
        MsgType::LayoutApply,
        json!({"request_id":"r","monitor":0,"slots":slots}),
    );
    let (_, v) = cap.last();
    assert_eq!(v["items"][1]["status"], "empty");
    assert_eq!(lock(&fake.placed).len(), 1);
}

#[test]
fn unknown_window_is_refused() {
    let (svc, fake, cap, _) = rig(2, true);
    send(&svc, MsgType::LayoutListRequest, json!({"request_id": "l"}));
    // 새로 열린 창(목록에 없던 것)과 처음부터 없던 번호
    lock(&fake.wins).push(WinEntry {
        id: 99,
        title: "새".into(),
        exe: "n.exe".into(),
        minimized: false,
        rect: None,
        elevated: None,
    });
    let slots = json!([
        {"x":0,"y":0,"w":5000,"h":10000,"window_id":"99"},
        {"x":5000,"y":0,"w":5000,"h":10000,"window_id":"12345"}
    ]);
    send(
        &svc,
        MsgType::LayoutApply,
        json!({"request_id":"r","monitor":0,"slots":slots,"minimize_rest":true}),
    );
    let (_, v) = cap.last();
    assert_eq!(v["items"][0]["reason"], "unknown_window");
    assert_eq!(v["items"][1]["reason"], "unknown_window");
    assert!(lock(&fake.placed).is_empty());
    // 새 창 99는 목록에 없었으므로 남은 창 최소화에서도 건드리지 않는다.
    assert!(lock(&fake.minimized).iter().all(|i| *i != 99));
}

#[test]
fn apply_without_list_is_refused() {
    let (svc, _f, cap, _) = rig(2, true);
    send(
        &svc,
        MsgType::LayoutApply,
        json!({"request_id":"r","monitor":0,"slots":two_slots()}),
    );
    assert_eq!(cap.last().1["error"], "list_first");
}

#[test]
fn closed_window_and_denied_window_are_reported() {
    let (svc, fake, cap, _) = rig(2, true);
    send(&svc, MsgType::LayoutListRequest, json!({"request_id": "l"}));
    lock(&fake.wins).retain(|w| w.id != 2); // 목록을 받은 뒤 2번 창이 닫힘
    lock(&fake.deny).insert(1);
    send(
        &svc,
        MsgType::LayoutApply,
        json!({"request_id":"r","monitor":0,"slots":two_slots()}),
    );
    let (_, v) = cap.last();
    assert_eq!(v["items"][0]["reason"], "denied");
    assert_eq!(v["items"][1]["reason"], "closed");
    assert_eq!(v["placed"], 0);
    assert!(v["undo_id"].is_null());
}

#[test]
fn bad_monitor_and_bad_slots_are_refused() {
    let (svc, _f, cap, _) = rig(2, true);
    send(&svc, MsgType::LayoutListRequest, json!({"request_id": "l"}));
    send(
        &svc,
        MsgType::LayoutApply,
        json!({"request_id":"r","monitor":5,"slots":two_slots()}),
    );
    assert_eq!(cap.last().1["error"], "bad_monitor");
    send(
        &svc,
        MsgType::LayoutApply,
        json!({"request_id":"r","monitor":0,"slots":[{"x":0,"y":0,"w":20000,"h":5}]}),
    );
    assert_eq!(cap.last().1["error"], "out_of_range");
}

#[test]
fn second_monitor_uses_its_own_work_area() {
    let (svc, fake, _cap, _) = rig(1, true);
    send(&svc, MsgType::LayoutListRequest, json!({"request_id": "l"}));
    let slots = json!([{"x":0,"y":0,"w":10000,"h":10000,"window_id":"1"}]);
    send(
        &svc,
        MsgType::LayoutApply,
        json!({"request_id":"r","monitor":1,"slots":slots}),
    );
    assert_eq!(
        lock(&fake.placed)[0].1,
        PxRect {
            left: 1920,
            top: 0,
            right: 3840,
            bottom: 1080
        }
    );
}

#[test]
fn rate_limit_applies_across_requests() {
    let (svc, _f, cap, _) = rig(1, true);
    for _ in 0..MAX_PER_MIN {
        send(&svc, MsgType::LayoutListRequest, json!({"request_id": "x"}));
    }
    assert_eq!(cap.count(), MAX_PER_MIN);
    send(&svc, MsgType::LayoutListRequest, json!({"request_id": "x"}));
    assert_eq!(cap.last().1["error"], "rate_limited");
}

#[test]
fn only_layout_types_are_handled() {
    let (svc, ..) = rig(1, true);
    let h = LayoutHandler(svc);
    assert!(!h.on_frame(
        "d",
        MsgType::Ping,
        Flags::control(),
        1,
        &Message::Other(MsgType::Ping, json!({}))
    ));
    // 폰이 받는 쪽 유형(RESULT)은 노트북이 처리하지 않는다.
    assert!(!h.on_frame(
        "d",
        MsgType::LayoutResult,
        Flags::control(),
        1,
        &Message::Other(MsgType::LayoutResult, json!({}))
    ));
}

#[test]
fn window_action_needs_list_first_and_known_id() {
    let (svc, f, cap, _) = rig(3, true);
    // 목록 없이는 거절
    send(
        &svc,
        MsgType::LayoutApply,
        json!({"request_id":"a","action":"minimize","window_id":"2"}),
    );
    assert_eq!(cap.last().1["error"], "list_first");
    send(&svc, MsgType::LayoutListRequest, json!({"request_id": "l"}));
    // 목록에 없는 창·모르는 동작은 거절
    send(
        &svc,
        MsgType::LayoutApply,
        json!({"request_id":"b","action":"minimize","window_id":"99"}),
    );
    assert_eq!(cap.last().1["error"], "list_first");
    send(
        &svc,
        MsgType::LayoutApply,
        json!({"request_id":"c","action":"kill","window_id":"2"}),
    );
    assert_eq!(cap.last().1["error"], "invalid");
    // 최소화는 성공, 앞으로 가져오기는 기본 백엔드가 못 하므로 failed 로 알린다
    send(
        &svc,
        MsgType::LayoutApply,
        json!({"request_id":"d","action":"minimize","window_id":"2"}),
    );
    let v = cap.last().1;
    assert_eq!(v["ok"], true);
    assert_eq!(v["kind"], "window");
    assert_eq!(v["items"][0]["status"], "placed");
    assert_eq!(*lock(&f.minimized), vec![2]);
    send(
        &svc,
        MsgType::LayoutApply,
        json!({"request_id":"e","action":"focus","window_id":"2"}),
    );
    assert_eq!(cap.last().1["items"][0]["status"], "failed");
}

#[test]
fn list_carries_window_rects_screen_and_monitor_origin() {
    let (svc, _f, cap, _) = rig(2, true);
    send(&svc, MsgType::LayoutListRequest, json!({"request_id": "l"}));
    let v = cap.last().1;
    assert_eq!(v["screen"], json!([0, 0, 1920, 1080]));
    assert_eq!(v["windows"][0]["rect"], json!([100, 50, 500, 450]));
    assert_eq!(v["monitors"][1]["x"], 1920);
    assert_eq!(v["monitors"][0]["y"], 0);
}

#[test]
fn window_close_needs_known_id_and_is_gated() {
    let (svc, f, cap, flag) = rig(2, true);
    // 목록 없이는 거절, 목록에 없는 번호도 거절
    send(
        &svc,
        MsgType::LayoutApply,
        json!({"request_id":"a","action":"close","window_id":"1"}),
    );
    assert_eq!(cap.last().1["error"], "list_first");
    send(&svc, MsgType::LayoutListRequest, json!({"request_id": "l"}));
    send(
        &svc,
        MsgType::LayoutApply,
        json!({"request_id":"b","action":"close","window_id":"77"}),
    );
    assert_eq!(cap.last().1["error"], "list_first");
    assert!(lock(&f.closed).is_empty());
    send(
        &svc,
        MsgType::LayoutApply,
        json!({"request_id":"c","action":"close","window_id":"1"}),
    );
    let v = cap.last().1;
    assert_eq!(v["ok"], true);
    assert_eq!(v["action"], "close");
    assert_eq!(v["items"][0]["status"], "placed");
    assert_eq!(*lock(&f.closed), vec![1]);
    // 허용 스위치가 꺼지면 닫기도 거절
    flag.store(false, Ordering::SeqCst);
    send(
        &svc,
        MsgType::LayoutApply,
        json!({"request_id":"d","action":"close","window_id":"1"}),
    );
    assert_eq!(cap.last().1["error"], "disabled");
    assert_eq!(lock(&f.closed).len(), 1);
}

/// 작업 관리자·보안 도구는 목록에 `closable:false` 로 표시되고 `close` 도 거절된다. `elevated` 는 아는 창에만 싣는다(모르면 생략).
#[test]
fn protected_windows_are_marked_unclosable_and_close_is_refused() {
    let (svc, f, cap, _) = rig(1, true);
    {
        let mut w = lock(&f.wins);
        w.push(WinEntry {
            id: 50,
            title: "작업 관리자".into(),
            exe: "taskmgr.exe".into(),
            minimized: false,
            rect: None,
            elevated: Some(true),
        });
        w.push(WinEntry {
            id: 51,
            title: "Windows Security".into(),
            exe: "applicationframehost.exe".into(),
            minimized: false,
            rect: None,
            elevated: Some(false),
        });
    }
    send(&svc, MsgType::LayoutListRequest, json!({"request_id": "l"}));
    let v = cap.last().1;
    let wins = v["windows"].as_array().unwrap();
    let by = |id: &str| wins.iter().find(|w| w["id"] == id).unwrap();
    // 일반 창: closable·elevated 둘 다 없다(옛 목록과 같은 모양)
    assert!(by("1").get("closable").is_none() && by("1").get("elevated").is_none());
    assert_eq!(by("50")["closable"], false);
    assert_eq!(by("50")["elevated"], true);
    assert_eq!(by("51")["closable"], false);
    assert_eq!(by("51")["elevated"], false);
    // 보호 창 닫기는 거절(OS 에 보내지 않는다), 일반 창은 요청만 보냈다고 알린다
    send(
        &svc,
        MsgType::LayoutApply,
        json!({"request_id":"c","action":"close","window_id":"50"}),
    );
    let v = cap.last().1;
    assert_eq!(v["items"][0]["status"], "failed");
    assert_eq!(v["items"][0]["reason"], "protected");
    assert_eq!(v["placed"], 0);
    assert!(lock(&f.closed).is_empty());
    send(
        &svc,
        MsgType::LayoutApply,
        json!({"request_id":"d","action":"close","window_id":"1"}),
    );
    let v = cap.last().1;
    assert_eq!(v["items"][0]["status"], "placed");
    assert_eq!(v["requested"], true);
    assert_eq!(*lock(&f.closed), vec![1]);
}

#[test]
fn close_protection_matches_exact_names_not_substrings() {
    use crate::layout::close_protected;
    assert!(close_protected("TaskMgr.exe", ""));
    assert!(close_protected("x.exe", "Task Manager"));
    assert!(close_protected("x.exe", "Windows 보안"));
    assert!(close_protected(
        "x.exe",
        "Windows Security - 바이러스 및 위협 방지"
    ));
    assert!(!close_protected(
        "notepad.exe",
        "task manager 사용법.txt - 메모장"
    ));
    assert!(!close_protected("notepad.exe", "메모"));
}

#[test]
fn browser_tabs_titled_like_protected_windows_are_not_protected() {
    use crate::layout::close_protected;
    // 브라우저는 탭 제목이 아니라 실행 파일 이름으로 본다(오탐 방지).
    assert!(!close_protected(
        "chrome.exe",
        "Windows Security - Google Chrome"
    ));
    assert!(!close_protected(
        "msedge.exe",
        "Task Manager - Microsoft Edge"
    ));
    assert!(!close_protected("Firefox.exe", "작업 관리자"));
    // 진짜 보호 창은 그대로 막는다.
    assert!(close_protected("SecHealthUI.exe", "아무 제목"));
    assert!(close_protected("SecurityHealthUI.exe", ""));
    assert!(close_protected(
        "ApplicationFrameHost.exe",
        "Windows Security"
    ));
    assert!(close_protected("taskmgr.exe", "x"));
}
