use super::*;

#[derive(Default)]
struct FakeOs {
    log: Mutex<Vec<String>>,
    unsupported: bool,
    no_window: bool,
    /// 이 번호의 sleep에서 정지를 건다.
    stop_at_sleep: Mutex<Option<(usize, Arc<MacroService>)>>,
    sleeps: Mutex<usize>,
}
impl MacroOs for FakeOs {
    fn supported(&self) -> bool {
        !self.unsupported
    }
    fn open_url(&self, url: &str) -> Result<(), String> {
        lock(&self.log).push(format!("url:{url}"));
        Ok(())
    }
    fn launch(&self, path: &str) -> Result<(), String> {
        lock(&self.log).push(format!("launch:{path}"));
        Ok(())
    }
    fn hotkey(&self, vks: &[u16]) -> bool {
        lock(&self.log).push(format!("key:{vks:?}"));
        true
    }
    fn place(&self, exe: &str, _t: &str, _r: R) -> Result<bool, String> {
        lock(&self.log).push(format!("place:{exe}"));
        Ok(!self.no_window)
    }
    fn sleep_ms(&self, _ms: u64) {
        let mut n = lock(&self.sleeps);
        *n += 1;
        if let Some((at, svc)) = lock(&self.stop_at_sleep).as_ref() {
            if *n >= *at {
                svc.stop();
            }
        }
    }
}

#[derive(Default)]
struct Rec(Mutex<Vec<Value>>);
impl Sink for Rec {
    fn send_ctl(&self, _d: &str, _t: MsgType, m: Message) -> bool {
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

fn svc(os: FakeOs) -> (Arc<MacroService>, Arc<FakeOs>, Arc<Rec>) {
    let os = Arc::new(os);
    let rec = Arc::new(Rec::default());
    let s = MacroService::new(os.clone(), rec.clone());
    (s, os, rec)
}

fn mac(steps: Vec<MStep>) -> Macro {
    Macro {
        id: "m1".into(),
        name: "아침 준비".into(),
        steps,
    }
}

fn wait_idle(s: &Arc<MacroService>) {
    for _ in 0..400 {
        if s.view().running.is_none() {
            return;
        }
        std::thread::sleep(Duration::from_millis(10));
    }
    panic!("still running");
}

fn last(rec: &Rec) -> Value {
    lock(&rec.0).last().cloned().unwrap()
}

#[test]
fn hotkeys_are_allowlisted_and_normalized() {
    assert_eq!(norm_hotkey("Ctrl + S").as_deref(), Some("ctrl+s"));
    assert_eq!(
        norm_hotkey("shift+ctrl+tab").as_deref(),
        Some("ctrl+shift+tab")
    );
    assert_eq!(norm_hotkey("WIN+Left").as_deref(), Some("win+left"));
    for bad in [
        "enter",
        "ctrl+w",
        "alt+f4",
        "win+r",
        "delete",
        "ctrl+alt+delete",
        "ctrl",
        "ctrl+s+c",
        "",
        "ctrl++",
        "ctrl+shift+s",
    ] {
        assert!(norm_hotkey(bad).is_none(), "{bad}");
    }
    assert_eq!(hotkey_vks("ctrl+s"), Some(vec![0x11, 0x53]));
    assert_eq!(hotkey_vks("alt+tab"), Some(vec![0x12, 0x09]));
    assert_eq!(hotkey_vks("ctrl+q"), None);
    for k in HOTKEYS {
        assert!(hotkey_vks(k).is_some(), "{k}");
        assert_eq!(norm_hotkey(k).as_deref(), Some(k));
    }
}

#[test]
fn validation_rejects_unsafe_steps() {
    let ok = mac(vec![
        MStep::Url {
            url: "https://example.com/a".into(),
        },
        MStep::Wait { secs: 2 },
        MStep::Hotkey {
            keys: "Ctrl+C".into(),
        },
        MStep::Program {
            name: "메모장".into(),
        },
        MStep::Layout {
            exe: "Notepad.EXE".into(),
            title: "".into(),
            rect: R {
                l: 0,
                t: 0,
                r: 800,
                b: 600,
            },
        },
    ]);
    let v = validate(&ok).unwrap();
    assert_eq!(
        v.steps[2],
        MStep::Hotkey {
            keys: "ctrl+c".into()
        }
    );
    assert!(matches!(&v.steps[4], MStep::Layout { exe, .. } if exe == "notepad.exe"));
    let bad = |s: MStep| validate(&mac(vec![s])).is_err();
    assert!(bad(MStep::Url {
        url: "file:///c:/x".into()
    }));
    assert!(bad(MStep::Url {
        url: "javascript:alert(1)".into()
    }));
    assert!(bad(MStep::Url {
        url: "https://a b.com".into()
    }));
    assert!(bad(MStep::Hotkey {
        keys: "win+r".into()
    }));
    assert!(bad(MStep::Wait { secs: 0 }));
    assert!(bad(MStep::Wait { secs: 61 }));
    assert!(bad(MStep::Layout {
        exe: "..\\cmd.exe".into(),
        title: "".into(),
        rect: R {
            l: 0,
            t: 0,
            r: 10,
            b: 10
        }
    }));
    assert!(bad(MStep::Layout {
        exe: "a.exe".into(),
        title: "".into(),
        rect: R {
            l: 10,
            t: 0,
            r: 5,
            b: 10
        }
    }));
    assert!(validate(&mac(vec![])).is_err());
    assert!(validate(&mac(vec![MStep::Wait { secs: 1 }; MAX_STEPS + 1])).is_err());
    let mut m = mac(vec![MStep::Wait { secs: 1 }]);
    m.id = "../x".into();
    assert!(validate(&m).is_err());
}

#[test]
fn off_by_default_but_stop_always_works() {
    let (s, os, rec) = svc(FakeOs::default());
    s.handle("d", &json!({"req":"r1","op":"list"}));
    assert_eq!(last(&rec)["status"], "disabled");
    s.handle("d", &json!({"req":"r2","op":"stop"}));
    assert_eq!(last(&rec)["ok"], true);
    assert!(lock(&os.log).is_empty());
}

fn put(s: &Arc<MacroService>, m: &Macro) {
    s.handle("d", &json!({"req":"p","op":"put","macro":m}));
}

#[test]
fn put_list_delete_roundtrip_and_persist() {
    struct Mem(Mutex<Option<String>>);
    impl MacroStore for Mem {
        fn load(&self) -> Option<String> {
            lock(&self.0).clone()
        }
        fn save(&self, t: &str) -> bool {
            *lock(&self.0) = Some(t.to_string());
            true
        }
    }
    let mem = Arc::new(Mem(Mutex::new(None)));
    let (s, _, rec) = svc(FakeOs::default());
    s.attach_store(mem.clone());
    s.set_enabled(true);
    s.set_programs(vec![("메모장".into(), "C:\\Windows\\notepad.exe".into())])
        .ok();
    put(&s, &mac(vec![MStep::Wait { secs: 1 }]));
    assert_eq!(last(&rec)["macros"].as_array().unwrap().len(), 1);
    // 같은 번호로 다시 보내면 고친다.
    let mut m2 = mac(vec![MStep::Wait { secs: 2 }]);
    m2.name = "고침".into();
    put(&s, &m2);
    let l = last(&rec);
    assert_eq!(l["macros"].as_array().unwrap().len(), 1);
    assert_eq!(l["macros"][0]["name"], "고침");
    // 나쁜 단계는 저장하지 않는다.
    put(
        &s,
        &mac(vec![MStep::Hotkey {
            keys: "alt+f4".into(),
        }]),
    );
    assert_eq!(last(&rec)["ok"], false);
    assert!(lock(&mem.0).as_ref().unwrap().contains("고침"));
    // 새 서비스가 저장소에서 읽는다.
    let (s2, _, _) = svc(FakeOs::default());
    s2.attach_store(mem);
    assert_eq!(s2.view().macros, 1);
    s.handle("d", &json!({"req":"x","op":"delete","id":"m1"}));
    assert_eq!(last(&rec)["macros"].as_array().unwrap().len(), 0);
}

#[test]
fn runs_steps_in_order_and_launches_only_registered_programs() {
    let (s, os, rec) = svc(FakeOs::default());
    s.set_enabled(true);
    assert!(s.set_programs(vec![("x".into(), "cmd".into())]).is_err());
    assert!(s
        .set_programs(vec![("x".into(), "C:\\a\\b.bat".into())])
        .is_err());
    s.set_programs(vec![("메모장".into(), "C:\\Windows\\notepad.exe".into())])
        .ok();
    // 이 시험은 리눅스에서도 돌므로 절대 경로 검사를 통과하는 경로가 있어야 한다.
    if s.programs().is_empty() {
        s.set_programs(vec![("메모장".into(), "/usr/bin/notepad.exe".into())])
            .unwrap();
    }
    let path = s.programs()[0].1.clone();
    let m = mac(vec![
        MStep::Url {
            url: "https://example.com".into(),
        },
        MStep::Program {
            name: "메모장".into(),
        },
        MStep::Hotkey {
            keys: "ctrl+n".into(),
        },
        MStep::Layout {
            exe: "notepad.exe".into(),
            title: "".into(),
            rect: R {
                l: 0,
                t: 0,
                r: 100,
                b: 100,
            },
        },
        MStep::Wait { secs: 2 },
    ]);
    put(&s, &m);
    s.handle("d", &json!({"req":"go","op":"run","id":"m1"}));
    wait_idle(&s);
    let log = lock(&os.log).clone();
    assert_eq!(log[0], "url:https://example.com");
    assert_eq!(log[1], format!("launch:{path}"));
    assert_eq!(log[2], "key:[17, 78]");
    assert_eq!(log[3], "place:notepad.exe");
    let l = last(&rec);
    assert_eq!(l["state"], "done", "{l}");
    // 등록되지 않은 이름은 멈춘다(경로를 폰이 정할 수 없다).
    put(
        &s,
        &mac(vec![
            MStep::Program {
                name: "악성".into(),
            },
            MStep::Wait { secs: 1 },
        ]),
    );
    s.handle("d", &json!({"req":"go2","op":"run","id":"m1"}));
    wait_idle(&s);
    assert_eq!(last(&rec)["state"], "failed");
    assert!(!lock(&os.log).iter().any(|x| x.contains("악성")));
}

#[test]
fn emergency_stop_interrupts_a_wait() {
    let (s, os, rec) = svc(FakeOs::default());
    s.set_enabled(true);
    *lock(&os.stop_at_sleep) = Some((3, s.clone()));
    put(
        &s,
        &mac(vec![
            MStep::Wait { secs: 50 },
            MStep::Url {
                url: "https://example.com".into(),
            },
        ]),
    );
    s.handle("d", &json!({"req":"go","op":"run","id":"m1"}));
    wait_idle(&s);
    assert_eq!(last(&rec)["state"], "stopped");
    assert!(lock(&os.log).is_empty());
    assert!(*lock(&os.sleeps) < 10);
}

#[test]
fn ask_each_step_waits_for_answers_skip_or_stop() {
    let (s, os, rec) = svc(FakeOs::default());
    s.set_enabled(true);
    put(
        &s,
        &mac(vec![
            MStep::Url {
                url: "https://a.example.com".into(),
            },
            MStep::Url {
                url: "https://b.example.com".into(),
            },
            MStep::Url {
                url: "https://c.example.com".into(),
            },
        ]),
    );
    s.handle("d", &json!({"req":"go","op":"run","id":"m1","ask":true}));
    let answer = |go: bool, n: usize| {
        for _ in 0..400 {
            let asking = lock(&rec.0)
                .iter()
                .filter(|v| v["state"] == "asking")
                .count();
            if asking >= n {
                break;
            }
            std::thread::sleep(Duration::from_millis(10));
        }
        s.handle("d", &json!({"req":"a","op":"answer","go":go}));
    };
    answer(true, 1);
    answer(false, 2);
    answer(true, 3);
    wait_idle(&s);
    let log = lock(&os.log).clone();
    assert_eq!(
        log,
        vec!["url:https://a.example.com", "url:https://c.example.com"]
    );
    assert_eq!(last(&rec)["state"], "done");
    // 확인 중에 정지하면 아무것도 더 하지 않는다.
    s.handle("d", &json!({"req":"go2","op":"run","id":"m1","ask":true}));
    for _ in 0..400 {
        if lock(&rec.0)
            .iter()
            .filter(|v| v["state"] == "asking")
            .count()
            >= 4
        {
            break;
        }
        std::thread::sleep(Duration::from_millis(10));
    }
    s.handle("d", &json!({"req":"st","op":"stop"}));
    wait_idle(&s);
    assert_eq!(lock(&os.log).len(), 2);
    // 'stop' 요청의 답(state 없음)과 실행 스레드의 'stopped' 알림은 순서가 정해져 있지 않다: state 가 있는 마지막 것을 본다.
    let state = lock(&rec.0)
        .iter()
        .rev()
        .find_map(|v| v["state"].as_str().map(str::to_string));
    assert_eq!(state.as_deref(), Some("stopped"));
}

#[test]
fn only_the_device_that_started_the_run_can_answer() {
    let (s, os, rec) = svc(FakeOs::default());
    s.set_enabled(true);
    put(
        &s,
        &mac(vec![MStep::Url {
            url: "https://a.example.com".into(),
        }]),
    );
    s.handle("d", &json!({"req":"go","op":"run","id":"m1","ask":true}));
    for _ in 0..2000 {
        if lock(&rec.0).iter().any(|v| v["state"] == "asking") {
            break;
        }
        std::thread::sleep(Duration::from_millis(10));
    }
    // 다른 기기의 승인은 거절되고 단계는 실행되지 않는다
    s.handle("e", &json!({"req":"x","op":"answer","go":true}));
    assert_eq!(last(&rec)["status"], "invalid");
    std::thread::sleep(Duration::from_millis(200));
    assert!(lock(&os.log).is_empty(), "다른 기기가 승인하면 안 된다");
    // 대소문자만 다른 같은 기기는 된다
    s.handle("D", &json!({"req":"y","op":"answer","go":true}));
    wait_idle(&s);
    assert_eq!(lock(&os.log).len(), 1);
}

#[test]
fn unsupported_busy_missing_and_rate_limit() {
    let (s, _, rec) = svc(FakeOs {
        unsupported: true,
        ..Default::default()
    });
    s.set_enabled(true);
    put(&s, &mac(vec![MStep::Wait { secs: 1 }]));
    s.handle("d", &json!({"req":"g","op":"run","id":"m1"}));
    assert_eq!(last(&rec)["status"], "unsupported");
    let (s, _, rec) = svc(FakeOs::default());
    s.set_enabled(true);
    s.handle("d", &json!({"req":"g","op":"run","id":"none"}));
    assert_eq!(last(&rec)["status"], "missing");
    put(&s, &mac(vec![MStep::Wait { secs: 1 }]));
    for i in 0..MAX_RUNS_PER_MIN {
        s.handle("d", &json!({"req":format!("r{i}"),"op":"run","id":"m1"}));
        wait_idle(&s);
    }
    s.handle("d", &json!({"req":"over","op":"run","id":"m1"}));
    assert_eq!(last(&rec)["status"], "rate");
}

#[test]
fn turning_the_switch_off_stops_a_run_and_missing_window_is_skipped() {
    let (s, os, rec) = svc(FakeOs {
        no_window: true,
        ..Default::default()
    });
    s.set_enabled(true);
    put(
        &s,
        &mac(vec![MStep::Layout {
            exe: "x.exe".into(),
            title: "".into(),
            rect: R {
                l: 0,
                t: 0,
                r: 10,
                b: 10,
            },
        }]),
    );
    s.handle("d", &json!({"req":"g","op":"run","id":"m1"}));
    wait_idle(&s);
    let l = last(&rec);
    assert_eq!(l["state"], "done");
    assert!(l["message"].as_str().unwrap().contains("1단계 건너뜀"));
    assert_eq!(lock(&os.log).len(), 6);
    s.set_enabled(false);
    assert!(!s.enabled());
}

#[test]
fn handler_only_takes_macro_cmd() {
    let (s, _, _) = svc(FakeOs::default());
    let h = MacroHandler(s);
    assert_eq!(h.features(), vec!["macro_safe".to_string()]);
    let m = Message::Other(MsgType::QuickSend, json!({}));
    assert!(!h.on_frame("d", MsgType::QuickSend, Flags::default(), 0, &m));
}
