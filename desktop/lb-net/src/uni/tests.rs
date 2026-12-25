use super::*;
use std::sync::atomic::AtomicUsize;

#[derive(Default)]
struct FakeSink {
    ctl: Mutex<Vec<(MsgType, Value)>>,
}
impl Sink for FakeSink {
    fn send_ctl(&self, _d: &str, t: MsgType, m: Message) -> bool {
        if let Message::Other(_, v) = m {
            lock(&self.ctl).push((t, v));
        }
        true
    }
    fn send_data(&self, _d: &str, _b: Vec<u8>) -> bool {
        true
    }
    fn set_fast(&self, _on: bool) {}
}
impl FakeSink {
    fn of(&self, t: MsgType) -> Vec<Value> {
        lock(&self.ctl)
            .iter()
            .filter(|(x, _)| *x == t)
            .map(|(_, v)| v.clone())
            .collect()
    }
    fn input_events(&self) -> Vec<Value> {
        self.of(MsgType::InputEvent)
            .iter()
            .flat_map(|v| v["events"].as_array().cloned().unwrap_or_default())
            .collect()
    }
}

struct FakeCtl {
    renews: Arc<AtomicUsize>,
    released: Arc<AtomicBool>,
    end_tx: SyncSender<GrabEvent>,
}
impl GrabCtl for FakeCtl {
    fn renew(&self) -> bool {
        self.renews.fetch_add(1, Ordering::SeqCst);
        !self.released.load(Ordering::SeqCst)
    }
    fn release(&self) {
        if !self.released.swap(true, Ordering::SeqCst) {
            // 실제 구현처럼 훅 스레드가 끝나며 Ended 를 올려 보낸다.
            let _ = self.end_tx.try_send(GrabEvent::Ended {
                reason: EndReason::Released,
                pending_keys: vec![0x41],
                pending_buttons: vec![],
            });
        }
    }
}

struct FakeOs {
    supported: bool,
    cursor: Mutex<(i32, i32)>,
    blocked: Mutex<Option<String>>,
    tx: Mutex<Option<SyncSender<GrabEvent>>>,
    renews: Arc<AtomicUsize>,
    released: Arc<AtomicBool>,
    grabs: AtomicUsize,
    warps: Mutex<Vec<(i32, i32)>>,
    clip: Mutex<Option<String>>,
    pasted: Mutex<Vec<String>>,
    badges: Mutex<Vec<Option<String>>>,
}
impl FakeOs {
    fn new() -> Arc<FakeOs> {
        Arc::new(FakeOs {
            supported: true,
            cursor: Mutex::new((500, 500)),
            blocked: Mutex::new(None),
            tx: Mutex::new(None),
            renews: Arc::new(AtomicUsize::new(0)),
            released: Arc::new(AtomicBool::new(false)),
            grabs: AtomicUsize::new(0),
            warps: Mutex::new(Vec::new()),
            clip: Mutex::new(None),
            pasted: Mutex::new(Vec::new()),
            badges: Mutex::new(Vec::new()),
        })
    }
    fn push(&self, e: GrabEvent) {
        let tx = lock(&self.tx).clone().expect("grab 시작 전");
        tx.send(e).unwrap();
    }
}
impl UniOs for FakeOs {
    fn supported(&self) -> bool {
        self.supported
    }
    fn cursor_pos(&self) -> Option<(i32, i32)> {
        Some(*lock(&self.cursor))
    }
    fn bounds(&self) -> Bounds {
        Bounds {
            left: 0,
            top: 0,
            right: 1920,
            bottom: 1080,
        }
    }
    fn blocked_reason(&self) -> Option<String> {
        lock(&self.blocked).clone()
    }
    fn grab(
        &self,
        _anchor: (i32, i32),
        _chord: Chord,
        tx: SyncSender<GrabEvent>,
    ) -> Result<Box<dyn GrabCtl>, String> {
        self.grabs.fetch_add(1, Ordering::SeqCst);
        self.released.store(false, Ordering::SeqCst);
        *lock(&self.tx) = Some(tx.clone());
        Ok(Box::new(FakeCtl {
            renews: self.renews.clone(),
            released: self.released.clone(),
            end_tx: tx,
        }))
    }
    fn warp(&self, x: i32, y: i32) {
        lock(&self.warps).push((x, y));
    }
    fn clipboard_text(&self) -> Option<String> {
        lock(&self.clip).clone()
    }
    fn set_clipboard_text(&self, text: &str) -> bool {
        lock(&self.pasted).push(text.to_string());
        true
    }
    fn badge(&self, phase: Option<&str>, emergency: &str) {
        if phase.is_some() {
            assert!(
                !emergency.is_empty(),
                "표시 창에는 중단 단축키 안내가 들어간다"
            );
        }
        lock(&self.badges).push(phase.map(str::to_string));
    }
}

/// 기본 시험 시간: 만료류(허용 대기·신호 끊김·다시 넘김 대기)는 부하가 커도 저절로 일어나지 않게 아주 길게 둔다.
/// 만료 자체를 보는 시험만 [`silent`]·[`unanswered`]를 쓴다.
fn fast() -> UniTiming {
    UniTiming {
        accept_wait_ms: 60_000,
        beat_ms: 20,
        dead_ms: 60_000,
        renew_stale_ms: 60_000,
        dwell_ms: 40,
        poll_ms: 2,
        cooldown_ms: 60_000,
        frame_ms: 2,
    }
}

/// 폰 신호 끊김을 보는 시험: 넘기기까지(수십 ms) 여유가 충분한 만료 시간.
fn silent() -> UniTiming {
    UniTiming {
        renew_stale_ms: 2_000,
        dead_ms: 2_500,
        ..fast()
    }
}

/// 폰이 허용에 답하지 않는 시험.
fn unanswered() -> UniTiming {
    UniTiming {
        accept_wait_ms: 100,
        ..fast()
    }
}

const DEV: &str = "dev-1";

struct Rig {
    svc: Arc<UniService>,
    sink: Arc<FakeSink>,
    os: Arc<FakeOs>,
}

fn rig(enabled: bool) -> Rig {
    rig_with(enabled, fast())
}

fn rig_with(enabled: bool, timing: UniTiming) -> Rig {
    let sink = Arc::new(FakeSink::default());
    let os = FakeOs::new();
    let svc = Arc::new(UniService::with_timing(
        sink.clone(),
        os.clone(),
        enabled,
        timing,
    ));
    Rig { svc, sink, os }
}

impl Rig {
    fn uni_id(&self) -> String {
        for _ in 0..200 {
            if let Some(v) = self.sink.of(MsgType::UniStart).first() {
                return v["uni_id"].as_str().unwrap().to_string();
            }
            std::thread::sleep(Duration::from_millis(5));
        }
        panic!("UNI_START 없음");
    }
    fn phone(&self, t: MsgType, mut v: Value) {
        v["uni_id"] = Value::String(self.uni_id());
        self.svc
            .on_frame(DEV, t, Flags::control(), 1, &Message::Other(t, v));
    }
    fn accept(&self) {
        self.phone(
            MsgType::UniAccept,
            json!({"accept": true, "caps": {"clip": true}, "width": 1080, "height": 2400}),
        );
    }
    /// 폰이 살아 있는 것처럼 하트비트를 계속 보낸다(스레드). 반환 플래그를 true 로 하면 멈춘다.
    fn keep_beating(&self) -> Arc<AtomicBool> {
        let stop = Arc::new(AtomicBool::new(false));
        let (svc, s2, id) = (self.svc.clone(), stop.clone(), self.uni_id());
        std::thread::spawn(move || {
            while !s2.load(Ordering::SeqCst) {
                svc.on_frame(
                    DEV,
                    MsgType::UniBeat,
                    Flags::control(),
                    1,
                    &Message::Other(MsgType::UniBeat, json!({"uni_id": id, "t": 1})),
                );
                std::thread::sleep(Duration::from_millis(20));
            }
        });
        stop
    }
    fn phase(&self) -> String {
        self.svc.view().phase
    }
}

fn wait(mut f: impl FnMut() -> bool) -> bool {
    for _ in 0..12000 {
        if f() {
            return true;
        }
        std::thread::sleep(Duration::from_millis(5));
    }
    false
}

fn go_to_edge(r: &Rig) {
    *lock(&r.os.cursor) = (1919, 540);
}

#[test]
fn start_requires_switch_and_support_and_sends_start() {
    let r = rig(false);
    assert!(
        r.svc.start(DEV, Side::Right).is_err(),
        "스위치 꺼짐이면 시작 불가"
    );
    assert!(r.sink.of(MsgType::UniStart).is_empty());
    r.svc.set_enabled(true);
    r.svc.start(DEV, Side::Right).unwrap();
    let v = &r.sink.of(MsgType::UniStart)[0];
    assert_eq!(v["layout"]["peer_side"], "right");
    assert_eq!(v["emergency"], "Ctrl+Alt+Shift+F12");
    assert_eq!(v["v"], 1);
    assert!(r.svc.start(DEV, Side::Left).is_err(), "동시에 하나만");
    r.svc.stop("user");
    assert!(wait(|| r.phase() == "idle"));
    assert_eq!(r.sink.of(MsgType::UniStop)[0]["reason"], "user");
}

#[test]
fn unsupported_os_refuses_and_advertises_nothing() {
    let sink = Arc::new(FakeSink::default());
    let os = Arc::new(FakeOs {
        supported: false,
        ..Arc::try_unwrap(FakeOs::new()).ok().unwrap()
    });
    let svc = UniService::new(sink.clone(), os, true);
    assert!(svc.start(DEV, Side::Right).is_err());
    assert!(svc.features().is_empty());
    assert!(sink.of(MsgType::UniStart).is_empty());
}

#[test]
fn phone_denial_ends_session_with_reason_and_never_grabs() {
    let r = rig(true);
    r.svc.start(DEV, Side::Right).unwrap();
    r.phone(
        MsgType::UniAccept,
        json!({"accept": false, "reason": "denied"}),
    );
    assert!(wait(|| r.phase() == "idle"));
    assert!(r.svc.view().message.contains("허용하지 않았"));
    go_to_edge(&r);
    std::thread::sleep(Duration::from_millis(100));
    assert_eq!(r.os.grabs.load(Ordering::SeqCst), 0);
    assert!(
        r.sink.of(MsgType::UniStop).is_empty(),
        "상대가 거절했으면 STOP 을 되돌리지 않는다"
    );
}

#[test]
fn no_answer_times_out_and_stops() {
    let r = rig_with(true, unanswered());
    r.svc.start(DEV, Side::Right).unwrap();
    assert!(wait(|| r.phase() == "idle"));
    assert!(r.svc.view().message.contains("응답하지"));
    assert_eq!(r.os.grabs.load(Ordering::SeqCst), 0);
}

#[test]
fn messages_from_other_device_or_session_are_ignored() {
    let r = rig(true);
    r.svc.start(DEV, Side::Right).unwrap();
    let id = r.uni_id();
    let ok = json!({"uni_id": id, "accept": true});
    // 다른 기기
    r.svc.on_frame(
        "other",
        MsgType::UniAccept,
        Flags::control(),
        1,
        &Message::Other(MsgType::UniAccept, ok.clone()),
    );
    // 다른 세션 번호
    r.svc.on_frame(
        DEV,
        MsgType::UniAccept,
        Flags::control(),
        1,
        &Message::Other(MsgType::UniAccept, json!({"uni_id": "x", "accept": true})),
    );
    std::thread::sleep(Duration::from_millis(60));
    assert_eq!(r.phase(), "starting");
    r.svc.stop("user");
    assert!(wait(|| r.phase() == "idle"));
}

#[test]
fn edge_dwell_grabs_sends_focus_and_forwards_inputs_then_phone_returns() {
    let r = rig(true);
    *lock(&r.os.clip) = Some("복사한 글".to_string());
    r.svc.start(DEV, Side::Right).unwrap();
    r.accept();
    let beat = r.keep_beating();
    assert!(wait(|| r.phase() == "armed"));
    // 가장자리에 닿기 전에는 가로채지 않는다
    std::thread::sleep(Duration::from_millis(80));
    assert_eq!(r.os.grabs.load(Ordering::SeqCst), 0);
    go_to_edge(&r);
    assert!(wait(|| r.phase() == "grabbing"));
    let f = &r.sink.of(MsgType::UniFocus)[0];
    assert_eq!(
        (f["to"].as_str(), f["edge"].as_str(), f["pos"].as_u64()),
        (Some("peer"), Some("left"), Some(5000))
    );
    // 공용 클립보드(글자)가 들어갈 때 한 번 전달된다
    assert!(wait(|| !r.sink.of(MsgType::UniClip).is_empty()));
    assert_eq!(r.sink.of(MsgType::UniClip)[0]["text"], "복사한 글");
    // 입력 전달
    r.os.push(GrabEvent::MouseRel { dx: 5, dy: -2 });
    r.os.push(GrabEvent::Button { b: 'l', down: true });
    r.os.push(GrabEvent::Key {
        vk: 0x47,
        scan: 34,
        down: true,
        repeat: false,
    });
    assert!(wait(|| r.sink.input_events().len() >= 3));
    let ev = r.sink.input_events();
    assert_eq!(ev[0], json!({"k":"rel","dx":5,"dy":-2}));
    assert_eq!(ev[1], json!({"k":"btn","b":"l","a":"down","hold_ms":450}));
    assert_eq!(ev[2], json!({"k":"key","code":"KeyG","a":"down"}));
    // 임대 갱신이 폰 하트비트가 있는 동안 계속된다
    let n0 = r.os.renews.load(Ordering::SeqCst);
    assert!(wait(|| r.os.renews.load(Ordering::SeqCst) > n0));
    // 폰이 돌아가라고 한다 → 해제 + 노트북 커서를 맞는 높이에 놓는다
    r.phone(MsgType::UniFocus, json!({"to": "local", "pos": 2500}));
    assert!(wait(|| r.phase() == "armed"));
    assert!(r.os.released.load(Ordering::SeqCst));
    let w = lock(&r.os.warps).clone();
    assert_eq!(w.last().copied(), Some((1919 - layout::RETURN_INSET, 270)));
    // 눌려 있던 키의 뗌이 폰으로 갔다
    assert!(r
        .sink
        .input_events()
        .iter()
        .any(|e| e["a"] == "up" && e["code"] == "KeyA"));
    beat.store(true, Ordering::SeqCst);
    r.svc.stop("user");
    assert!(wait(|| r.phase() == "idle"));
}

#[test]
fn phone_silence_releases_grab_quickly_and_stops_session() {
    let r = rig_with(true, silent());
    r.svc.start(DEV, Side::Right).unwrap();
    r.accept();
    let beat = r.keep_beating();
    assert!(wait(|| r.phase() == "armed"));
    go_to_edge(&r);
    assert!(wait(|| r.phase() == "grabbing"));
    beat.store(true, Ordering::SeqCst); // 폰 하트비트 끊김(Wi-Fi 꺼짐 등)
    assert!(
        wait(|| r.os.released.load(Ordering::SeqCst)),
        "폰 신호가 끊기면 즉시 해제 요청"
    );
    assert!(wait(|| r.phase() == "idle"));
    // 갱신이 멈춘다: 해제 뒤에는 renew 가 더 늘지 않는다
    let n = r.os.renews.load(Ordering::SeqCst);
    std::thread::sleep(Duration::from_millis(300));
    assert!(r.os.renews.load(Ordering::SeqCst) <= n + 1);
}

#[test]
fn lease_renewal_stops_when_beats_stop_even_if_session_thread_is_alive() {
    // 갱신 스레드는 세션 스레드와 따로 폰의 마지막 신호만 본다.
    let r = rig_with(true, silent());
    r.svc.start(DEV, Side::Right).unwrap();
    r.accept();
    let beat = r.keep_beating();
    assert!(wait(|| r.phase() == "armed"));
    go_to_edge(&r);
    assert!(wait(|| r.phase() == "grabbing"));
    beat.store(true, Ordering::SeqCst);
    std::thread::sleep(Duration::from_millis(2_300));
    let a = r.os.renews.load(Ordering::SeqCst);
    std::thread::sleep(Duration::from_millis(250));
    let b = r.os.renews.load(Ordering::SeqCst);
    assert_eq!(a, b, "폰 신호가 없으면 임대를 늘리지 않는다");
}

#[test]
fn emergency_hotkey_stops_whole_session() {
    let r = rig(true);
    r.svc.start(DEV, Side::Right).unwrap();
    r.accept();
    let beat = r.keep_beating();
    assert!(wait(|| r.phase() == "armed"));
    go_to_edge(&r);
    assert!(wait(|| r.phase() == "grabbing"));
    r.os.push(GrabEvent::EmergencyHotkey);
    r.os.push(GrabEvent::Ended {
        reason: EndReason::Emergency,
        pending_keys: vec![0xA2, 0xA4, 0xA0],
        pending_buttons: vec![],
    });
    assert!(wait(|| r.phase() == "idle"));
    assert!(r.svc.view().message.contains("긴급"));
    let stop = &r.sink.of(MsgType::UniStop)[0];
    assert_eq!(stop["reason"], "emergency");
    // 폰에는 눌린 modifier 의 뗌이 갔다
    let ups = r
        .sink
        .input_events()
        .iter()
        .filter(|e| e["a"] == "up")
        .count();
    assert_eq!(ups, 3);
    beat.store(true, Ordering::SeqCst);
}

#[test]
fn switch_off_during_grab_releases_input() {
    let r = rig(true);
    r.svc.start(DEV, Side::Right).unwrap();
    r.accept();
    let beat = r.keep_beating();
    assert!(wait(|| r.phase() == "armed"));
    go_to_edge(&r);
    assert!(wait(|| r.phase() == "grabbing"));
    r.svc.set_enabled(false);
    assert!(wait(|| r.os.released.load(Ordering::SeqCst)));
    assert!(wait(|| r.phase() == "idle"));
    beat.store(true, Ordering::SeqCst);
}

#[test]
fn blocked_foreground_prevents_grab_and_explains() {
    let r = rig(true);
    *lock(&r.os.blocked) = Some("앞 창이 관리자 권한이라 넘길 수 없어요.".into());
    r.svc.start(DEV, Side::Right).unwrap();
    r.accept();
    let beat = r.keep_beating();
    assert!(wait(|| r.phase() == "armed"));
    go_to_edge(&r);
    assert!(wait(|| r.svc.view().message.contains("관리자")));
    assert_eq!(r.os.grabs.load(Ordering::SeqCst), 0);
    beat.store(true, Ordering::SeqCst);
    r.svc.stop("user");
}

#[test]
fn phone_password_field_blocks_keys_but_not_mouse() {
    let r = rig(true);
    r.svc.start(DEV, Side::Right).unwrap();
    r.accept();
    let beat = r.keep_beating();
    assert!(wait(|| r.phase() == "armed"));
    r.phone(
        MsgType::UniState,
        json!({"sensitive": true, "screen": "on"}),
    );
    go_to_edge(&r);
    assert!(wait(|| r.phase() == "grabbing"));
    r.os.push(GrabEvent::Key {
        vk: 0x41,
        scan: 30,
        down: true,
        repeat: false,
    });
    r.os.push(GrabEvent::MouseRel { dx: 1, dy: 1 });
    // 키를 마우스보다 먼저 넣었으므로, 마우스가 도착했으면 키는 이미 처리(버림)됐다.
    assert!(wait(|| r
        .sink
        .input_events()
        .iter()
        .any(|e| e["k"] == "rel")));
    let ev = r.sink.input_events();
    assert!(
        ev.iter().all(|e| e["k"] != "key"),
        "비밀번호 칸에는 키를 보내지 않는다"
    );
    beat.store(true, Ordering::SeqCst);
    r.svc.stop("user");
}

#[test]
fn phone_screen_off_while_armed_refuses_grab() {
    let r = rig(true);
    r.svc.start(DEV, Side::Right).unwrap();
    r.accept();
    let beat = r.keep_beating();
    assert!(wait(|| r.phase() == "armed"));
    r.phone(MsgType::UniState, json!({"screen": "locked"}));
    go_to_edge(&r);
    assert!(wait(|| r.svc.view().message.contains("잠겨")));
    assert_eq!(r.os.grabs.load(Ordering::SeqCst), 0);
    beat.store(true, Ordering::SeqCst);
    r.svc.stop("user");
}

#[test]
fn phone_stop_ends_session_without_echo() {
    let r = rig(true);
    r.svc.start(DEV, Side::Right).unwrap();
    r.accept();
    let beat = r.keep_beating();
    assert!(wait(|| r.phase() == "armed"));
    r.phone(MsgType::UniStop, json!({"reason": "user"}));
    assert!(wait(|| r.phase() == "idle"));
    assert!(r.sink.of(MsgType::UniStop).is_empty());
    beat.store(true, Ordering::SeqCst);
}

#[test]
fn unrelated_types_are_not_handled_and_features_are_advertised_only_when_supported() {
    let r = rig(false);
    assert!(!r.svc.on_frame(
        DEV,
        MsgType::WebCmd,
        Flags::control(),
        1,
        &Message::Other(MsgType::WebCmd, json!({}))
    ));
    assert_eq!(r.svc.features(), vec![FEATURE.to_string()]);
}

#[test]
fn uni_messages_are_never_relayable() {
    for t in [
        MsgType::UniStart,
        MsgType::UniAccept,
        MsgType::UniFocus,
        MsgType::UniState,
        MsgType::UniBeat,
        MsgType::UniStop,
        MsgType::UniClip,
    ] {
        assert!(
            !crate::relay::engine::relay_route_allowed(t),
            "{t:?} 은 중계 금지"
        );
        assert!((0x0800..=0x08FF).contains(&t.as_u16()));
        assert_eq!(MsgType::from_u16(t.as_u16()), Some(t));
    }
}

fn badge_open(r: &Rig) -> bool {
    lock(&r.os.badges).last().is_some_and(|b| b.is_some())
}

#[test]
fn badge_opens_at_start_and_always_closes_on_every_exit() {
    // 폰이 거절
    let r = rig(true);
    r.svc.start(DEV, Side::Right).unwrap();
    assert!(badge_open(&r), "시작 때 만든다");
    r.phone(
        MsgType::UniAccept,
        json!({"accept": false, "reason": "denied"}),
    );
    assert!(wait(|| r.phase() == "idle"));
    assert!(!badge_open(&r));
    // 응답 없음(시간 초과)
    let r = rig_with(true, unanswered());
    r.svc.start(DEV, Side::Right).unwrap();
    assert!(wait(|| r.phase() == "idle"));
    assert!(!badge_open(&r));
    // 폰이 중단
    let r = rig(true);
    r.svc.start(DEV, Side::Right).unwrap();
    r.accept();
    let beat = r.keep_beating();
    assert!(wait(|| r.phase() == "armed"));
    assert_eq!(
        lock(&r.os.badges).last().cloned().flatten().as_deref(),
        Some("armed")
    );
    r.phone(MsgType::UniStop, json!({"reason": "user"}));
    assert!(wait(|| r.phase() == "idle"));
    assert!(!badge_open(&r));
    beat.store(true, Ordering::SeqCst);
}

#[test]
fn badge_shows_grabbing_and_closes_on_emergency_silence_and_switch_off() {
    for how in ["emergency", "silence", "switch", "user"] {
        let r = rig_with(true, if how == "silence" { silent() } else { fast() });
        r.svc.start(DEV, Side::Right).unwrap();
        r.accept();
        let beat = r.keep_beating();
        assert!(wait(|| r.phase() == "armed"));
        go_to_edge(&r);
        assert!(wait(|| r.phase() == "grabbing"));
        assert_eq!(
            lock(&r.os.badges).last().cloned().flatten().as_deref(),
            Some("grabbing")
        );
        match how {
            "emergency" => {
                r.os.push(GrabEvent::Ended {
                    reason: EndReason::Emergency,
                    pending_keys: vec![],
                    pending_buttons: vec![],
                });
            }
            "silence" => beat.store(true, Ordering::SeqCst),
            "switch" => r.svc.set_enabled(false),
            _ => r.svc.stop("user"),
        }
        assert!(wait(|| r.phase() == "idle"), "{how}");
        assert!(!badge_open(&r), "{how}: 표시 창이 닫혀야 한다");
        beat.store(true, Ordering::SeqCst);
    }
}

#[test]
fn dropping_the_service_closes_badge_and_stops_the_session() {
    let r = rig(true);
    r.svc.start(DEV, Side::Right).unwrap();
    r.accept();
    assert!(wait(|| r.phase() == "armed"));
    assert!(badge_open(&r));
    let Rig { svc, sink, os } = r;
    drop(svc); // 앱 종료
    assert!(
        !lock(&os.badges).last().cloned().flatten().is_some(),
        "Drop 이 표시 창을 닫는다"
    );
    assert!(
        wait(|| sink.of(MsgType::UniStop).len() == 1),
        "폰에도 중단을 알린다"
    );
}

/// 길게 눌러 끌기: 왼쪽 버튼이 눌린 채 연결이 끊기거나 끝나면 폰에 반드시 '뗌'이 간다.
#[test]
fn held_left_button_and_nav_keys_are_released_on_every_end() {
    for how in ["emergency", "silence", "switch"] {
        let r = rig_with(true, if how == "silence" { silent() } else { fast() });
        r.svc.start(DEV, Side::Right).unwrap();
        r.accept();
        let beat = r.keep_beating();
        assert!(wait(|| r.phase() == "armed"));
        go_to_edge(&r);
        assert!(wait(|| r.phase() == "grabbing"));
        r.os.push(GrabEvent::Button { b: 'l', down: true });
        r.os.push(GrabEvent::Key {
            vk: 0x2E,
            down: true,
            repeat: false,
            scan: 0,
        });
        let end = |reason| GrabEvent::Ended {
            reason,
            pending_keys: vec![0x2E],
            pending_buttons: vec!['l'],
        };
        match how {
            "emergency" => r.os.push(end(EndReason::Emergency)),
            "silence" => beat.store(true, Ordering::SeqCst),
            _ => r.svc.set_enabled(false),
        }
        assert!(wait(|| r.phase() == "idle"), "{how}");
        let ev = r.sink.input_events();
        let btn_up = ev
            .iter()
            .any(|e| e["k"] == "btn" && e["b"] == "l" && e["a"] == "up");
        let key_up = ev
            .iter()
            .any(|e| e["k"] == "key" && e["code"] == "Delete" && e["a"] == "up");
        // 무음·스위치 끔은 FakeCtl 이 pending_keys=[0x41] 만 올린다: 버튼 뗌은 emergency 에서 확인하고,
        // 나머지에서는 세션이 끝났고 눌린 키 뗌 전송 경로(release_inputs)가 동작했는지만 본다.
        if how == "emergency" {
            assert!(btn_up && key_up, "눌린 버튼·키는 폰에서 뗀다");
        } else {
            assert!(ev.iter().any(|e| e["a"] == "up"), "{how}: 뗌이 전송됨");
        }
        beat.store(true, Ordering::SeqCst);
    }
}

#[test]
fn nav_keys_wheel_and_hold_are_forwarded_but_function_keys_are_not() {
    let r = rig(true);
    r.svc.start(DEV, Side::Right).unwrap();
    r.accept();
    let beat = r.keep_beating();
    assert!(wait(|| r.phase() == "armed"));
    go_to_edge(&r);
    assert!(wait(|| r.phase() == "grabbing"));
    r.os.push(GrabEvent::Button { b: 'l', down: true });
    for vk in [0x25u16, 0x2E, 0x09, 0x22, 0x70] {
        r.os.push(GrabEvent::Key {
            vk,
            down: true,
            repeat: false,
            scan: 0,
        });
    }
    r.os.push(GrabEvent::Wheel {
        notches: 2,
        horizontal: true,
    });
    assert!(wait(|| r.sink.input_events().len() >= 6));
    let ev = r.sink.input_events();
    let codes: Vec<String> = ev
        .iter()
        .filter(|e| e["k"] == "key")
        .map(|e| e["code"].as_str().unwrap().to_string())
        .collect();
    assert_eq!(codes, ["ArrowLeft", "Delete", "Tab", "PageDown"]);
    assert!(ev.iter().any(|e| e["k"] == "btn" && e["hold_ms"] == 450));
    assert!(ev.iter().any(|e| e["k"] == "scroll" && e["dx"] == 2));
    r.svc.stop("user");
    assert!(wait(|| r.phase() == "idle"));
    beat.store(true, Ordering::SeqCst);
}

#[test]
fn phone_clipboard_arrives_only_when_armed_with_clip_cap_and_valid() {
    let r = rig(true);
    r.svc.start(DEV, Side::Right).unwrap();
    // 허용 전: 무시
    r.phone(MsgType::UniClip, json!({"kind": "text", "text": "일찍"}));
    assert!(lock(&r.os.pasted).is_empty());
    r.accept();
    let beat = r.keep_beating();
    assert!(wait(|| r.phase() == "armed"));
    r.phone(MsgType::UniClip, json!({"kind": "text", "text": "안녕"}));
    assert_eq!(lock(&r.os.pasted).as_slice(), ["안녕"]);
    // 잘못된 것: 종류 다름·빈 글자·너무 큼
    r.phone(MsgType::UniClip, json!({"kind": "image", "text": "x"}));
    r.phone(MsgType::UniClip, json!({"kind": "text", "text": ""}));
    r.phone(
        MsgType::UniClip,
        json!({"kind": "text", "text": "a".repeat(32 * 1024 + 1)}),
    );
    assert_eq!(lock(&r.os.pasted).len(), 1);
    // 다른 세션 번호는 무시
    r.svc.on_frame(
        DEV,
        MsgType::UniClip,
        Flags::control(),
        1,
        &Message::Other(
            MsgType::UniClip,
            json!({"uni_id": "other", "kind": "text", "text": "x"}),
        ),
    );
    assert_eq!(lock(&r.os.pasted).len(), 1);
    // 로그/표시 문구에 내용이 들어가지 않는다
    assert!(!r.svc.view().message.contains("안녕"));
    r.svc.stop("user");
    assert!(wait(|| r.phase() == "idle"));
    // 끝난 뒤: 무시
    beat.store(true, Ordering::SeqCst);
}
