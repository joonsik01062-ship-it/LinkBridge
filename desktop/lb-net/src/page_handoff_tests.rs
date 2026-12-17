//! 페이지 넘기기 시험: 검증 표, 중복 제거, 신뢰/비신뢰 분기, 신뢰 목록 저장, 쓰레기 입력, 열기 인자 구성.
//! 브라우저는 실제로 열지 않는다(`Opener`에 가짜를 넣는다). 시계는 가짜 시계를 직접 민다.
use super::*;
use std::sync::atomic::{AtomicU64, Ordering};

const H1: &str = "0b6c1f0e-8a3b-4a52-9d0e-3c1f5a7d2b11";
const DEV: &str = "11111111-2222-4333-8444-555555555555";

#[derive(Default)]
struct FakeOpener {
    opened: Mutex<Vec<String>>,
    fail: Mutex<bool>,
}

impl Opener for FakeOpener {
    fn open(&self, url: &str) -> Result<(), String> {
        if *lock(&self.fail) {
            return Err("실패".into());
        }
        lock(&self.opened).push(url.to_string());
        Ok(())
    }
}

#[derive(Default)]
struct FakeSink {
    acks: Mutex<Vec<(String, bool, String)>>,
}

impl AckSink for FakeSink {
    fn send_ack(&self, _device_id: &str, handoff_id: &str, shown: bool, state: &str) {
        lock(&self.acks).push((handoff_id.to_string(), shown, state.to_string()));
    }
}

struct FakeNow(AtomicU64);

impl NowMs for FakeNow {
    fn now_ms(&self) -> u64 {
        self.0.load(Ordering::SeqCst)
    }
}

struct Rig {
    svc: Arc<PageHandoffService>,
    opener: Arc<FakeOpener>,
    sink: Arc<FakeSink>,
    now: Arc<FakeNow>,
}

fn rig_at(path: Option<PathBuf>) -> Rig {
    let opener = Arc::new(FakeOpener::default());
    let sink = Arc::new(FakeSink::default());
    let now = Arc::new(FakeNow(AtomicU64::new(1_000_000)));
    let svc = Arc::new(PageHandoffService::new(
        path,
        opener.clone(),
        sink.clone(),
        now.clone(),
    ));
    Rig {
        svc,
        opener,
        sink,
        now,
    }
}

fn rig() -> Rig {
    rig_at(None)
}

fn tmp(tag: &str) -> PathBuf {
    let mut b = [0u8; 8];
    getrandom::getrandom(&mut b).unwrap();
    let d = std::env::temp_dir().join(format!("lb-ph-{tag}-{}", lb_core::util::hex_encode(&b)));
    std::fs::create_dir_all(&d).unwrap();
    d.join("page_handoff.json")
}

fn uid(n: u32) -> String {
    format!("0b6c1f0e-8a3b-4a52-9d0e-{n:012x}")
}

fn send(r: &Rig, id: &str, url: &str) {
    r.svc.handle(
        DEV,
        &json!({"handoff_id": id, "url": url, "source": "share_button"}),
    );
}

impl Rig {
    fn advance(&self, ms: u64) {
        self.now.0.fetch_add(ms, Ordering::SeqCst);
    }
    fn opened(&self) -> Vec<String> {
        lock(&self.opener.opened).clone()
    }
    fn acks(&self) -> Vec<(String, bool, String)> {
        lock(&self.sink.acks).clone()
    }
    /// 그 state로 나간 ACK의 번호들(순서대로).
    fn acked(&self, state: &str) -> Vec<String> {
        self.acks()
            .into_iter()
            .filter(|(_, _, s)| s == state)
            .map(|(h, _, _)| h)
            .collect()
    }
}

fn a(id: &str, shown: bool, state: &str) -> (String, bool, String) {
    (id.to_string(), shown, state.to_string())
}

// ───────────────────────── 검증 ─────────────────────────

#[test]
fn url_validation_is_the_shared_core_rule() {
    // 승인 10·거부 33건 표는 core(`shared_validation_table`)가 기준이다. 여기서는 노트북이 같은 함수를 쓰는지,
    // 노트북 쪽에 따로 있던 거부(방향 제어·제로폭·역슬래시)가 core 코드로 나오는지만 확인한다.
    let v = validate_url("HTTPS://WWW.Example.com./a").unwrap();
    assert_eq!(
        (v.trust_key().as_str(), v.url.as_str()),
        ("example.com", "HTTPS://WWW.Example.com./a")
    );
    for (u, code) in [
        ("https://example.com/\u{202e}evil", "control_char"),
        ("https://exa\u{200b}mple.com/", "control_char"),
        ("https://example.com/\u{2060}", "control_char"),
        ("https://example.com/\u{feff}", "control_char"),
        ("https://example.com/\\x", "control_char"),
        ("https://example.com\\@evil.com/", "bad_host"),
        ("https://exa mple.com/", "whitespace"),
        ("javascript:alert(1)", "bad_scheme"),
    ] {
        assert_eq!(validate_url(u).unwrap_err().code(), code, "{u}");
    }
    assert_eq!(
        validate_url(&format!("https://example.com/{}", "a".repeat(URL_MAX)))
            .unwrap_err()
            .code(),
        "too_long"
    );
}

#[test]
fn trust_key_normalizes_case_trailing_dot_and_www() {
    assert_eq!(trust_key("WWW.Example.COM."), "example.com");
    assert_eq!(trust_key("www.www.example.com"), "www.example.com");
    assert_eq!(trust_key("www."), "www");
    assert_eq!(trust_key("m.example.com"), "m.example.com");
}

#[test]
fn open_command_is_built_without_a_shell() {
    let url = "https://example.com/a?x=1&y=2^3%26 \"q\"";
    let (p, a) = open_command(OsKind::Windows, url);
    assert_eq!(p, "rundll32");
    assert_eq!(
        a,
        vec!["url.dll,FileProtocolHandler".to_string(), url.to_string()]
    );
    let (p, a) = open_command(OsKind::Mac, url);
    assert_eq!((p, a), ("open", vec![url.to_string()]));
    let (p, a) = open_command(OsKind::Linux, url);
    assert_eq!((p, a), ("xdg-open", vec![url.to_string()]));
    // 어느 OS든 URL은 인자 하나로만 들어가고 cmd/sh를 쓰지 않는다.
    for os in [OsKind::Windows, OsKind::Mac, OsKind::Linux] {
        let (p, a) = open_command(os, "https://example.com/&calc");
        assert!(!["cmd", "sh", "bash", "powershell"].contains(&p));
        assert_eq!(a.iter().filter(|x| x.contains("&calc")).count(), 1);
    }
}

#[test]
fn system_opener_refuses_unvalidated_urls_before_spawning() {
    for u in [
        "file:///etc/passwd",
        "javascript:alert(1)",
        "https://u:p@example.com/",
        "-flag",
    ] {
        assert!(SystemOpener.open(u).is_err(), "{u}");
    }
}

#[test]
fn ack_message_shape() {
    match ack_message(H1, true, "opened") {
        Message::Other(MsgType::PageHandoffAck, v) => {
            assert_eq!(
                v,
                json!({"handoff_id": H1, "shown": true, "state": "opened"})
            );
        }
        _ => panic!(),
    }
}

// ───────────────────────── 정책 ─────────────────────────

#[test]
fn untrusted_site_waits_for_the_user_and_open_once_opens_and_acks() {
    let r = rig();
    send(&r, H1, "https://News.Example.com/a?b=1");
    assert!(r.opened().is_empty(), "처음 보는 사이트는 열지 않는다");
    // 확인 카드를 만들 때 즉시 "묻는 중" ACK(폰이 15초 뒤 "확인 못 받음"으로 끝나지 않게).
    assert_eq!(r.acks(), vec![a(H1, false, "asked")]);
    let st = r.svc.state();
    assert_eq!(st.pending.len(), 1);
    assert_eq!(st.pending[0].host, "news.example.com");
    assert_eq!(st.recent[0].status, "waiting");
    r.svc.decide(st.pending[0].id, Decision::OpenOnce).unwrap();
    assert_eq!(r.opened(), vec!["https://News.Example.com/a?b=1"]);
    assert_eq!(r.acks(), vec![a(H1, false, "asked"), a(H1, true, "opened")]);
    let st = r.svc.state();
    assert!(st.pending.is_empty() && st.trusted.is_empty());
    assert_eq!(st.recent[0].status, "opened");
    // 이미 처리된 항목을 또 처리하면 오류.
    assert!(r.svc.decide(1, Decision::OpenOnce).is_err());
}

#[test]
fn dismiss_acks_false_and_never_opens() {
    let r = rig();
    send(&r, H1, "https://example.com/");
    r.svc.decide(1, Decision::Dismiss).unwrap();
    assert!(r.opened().is_empty());
    assert_eq!(
        r.acks(),
        vec![a(H1, false, "asked"), a(H1, false, "dismissed")]
    );
    assert_eq!(r.svc.state().recent[0].status, "declined");
}

#[test]
fn open_always_trusts_the_host_so_the_next_page_opens_immediately() {
    let r = rig();
    send(&r, H1, "https://www.Example.com/a");
    r.svc.decide(1, Decision::OpenAlways).unwrap();
    assert_eq!(r.svc.state().trusted, vec!["example.com"]);
    // 다른 주소·다른 서브도메인 표기(www 유무·대소문자)도 같은 키.
    send(&r, &uid(2), "https://EXAMPLE.com/b");
    assert_eq!(r.opened().len(), 2);
    assert_eq!(r.acks().last().unwrap(), &a(&uid(2), true, "opened"));
    assert!(r.svc.state().pending.is_empty());
    // 다른 호스트는 여전히 확인.
    send(&r, &uid(3), "https://sub.example.com/");
    send(&r, &uid(4), "https://example.org/");
    assert_eq!(r.svc.state().pending.len(), 2);
    assert_eq!(r.opened().len(), 2);
}

#[test]
fn trust_list_is_saved_reloaded_and_removable() {
    let path = tmp("trust");
    {
        let r = rig_at(Some(path.clone()));
        send(&r, H1, "https://www.example.com/a");
        r.svc.decide(1, Decision::OpenAlways).unwrap();
        send(&r, &uid(2), "https://other.net/");
        r.svc.decide(2, Decision::OpenAlways).unwrap();
        assert!(!r.svc.state().save_error);
    }
    let r = rig_at(Some(path.clone()));
    assert_eq!(r.svc.state().trusted, vec!["example.com", "other.net"]);
    assert!(r.svc.state().enabled);
    send(&r, &uid(3), "https://example.com/x");
    assert_eq!(r.opened().len(), 1, "다시 켠 뒤에도 신뢰가 남아 있다");
    assert!(r.svc.untrust("WWW.Other.net"));
    assert!(!r.svc.untrust("other.net"));
    let r2 = rig_at(Some(path.clone()));
    assert_eq!(r2.svc.state().trusted, vec!["example.com"]);
    // 끄기도 저장된다.
    r2.svc.set_enabled(false);
    assert!(!rig_at(Some(path)).svc.state().enabled);
}

#[test]
fn corrupt_or_hostile_settings_file_falls_back_to_defaults_and_cleans_keys() {
    let path = tmp("corrupt");
    std::fs::write(&path, b"{ not json").unwrap();
    let r = rig_at(Some(path.clone()));
    let st = r.svc.state();
    assert!(st.enabled && st.trusted.is_empty());
    std::fs::write(
        &path,
        br#"{"enabled": true, "trusted": ["WWW.A.com", "a.com", "", "b.com."]}"#,
    )
    .unwrap();
    assert_eq!(
        rig_at(Some(path)).svc.state().trusted,
        vec!["a.com", "b.com"]
    );
}

#[test]
fn invalid_urls_get_ack_false_and_are_never_opened_even_for_trusted_hosts() {
    let r = rig();
    send(&r, H1, "https://example.com/");
    r.svc.decide(1, Decision::OpenAlways).unwrap();
    let before = r.acks().len();
    for (i, u) in [
        "javascript:alert(1)",
        "https://user:pw@example.com/",
        "https://example.com/\u{7}",
        "file:///c:/windows",
        "",
    ]
    .iter()
    .enumerate()
    {
        send(&r, &uid(10 + i as u32), u);
    }
    assert_eq!(r.opened().len(), 1);
    let acks = r.acks();
    assert_eq!(acks.len(), before + 5);
    assert!(acks[before..]
        .iter()
        .all(|(_, shown, st)| !*shown && st == "rejected"));
    assert!(r.svc.state().pending.is_empty());
}

#[test]
fn same_handoff_id_is_processed_once_and_resends_the_earlier_ack() {
    let r = rig();
    send(&r, H1, "https://example.com/");
    send(&r, H1, "https://example.com/"); // 대기 중에 같은 번호: 카드는 하나, "묻는 중"만 되풀이
    assert_eq!(r.svc.state().pending.len(), 1);
    assert_eq!(r.acks(), vec![a(H1, false, "asked"); 2]);
    r.svc.decide(1, Decision::OpenOnce).unwrap();
    // ACK가 유실돼 폰이 다시 보낸 경우: 다시 열지 않고 같은 ACK만 되풀이한다.
    send(&r, H1, "https://example.com/");
    send(&r, H1, "https://other.example.org/"); // 같은 번호에 다른 URL이어도 새로 열지 않는다.
    assert_eq!(r.opened().len(), 1);
    // 되풀이는 이전 ACK 그대로(duplicate로 바꾸지 않는다).
    assert_eq!(r.acked("opened"), vec![H1.to_string(); 3]);
    assert!(r.acked("duplicate").is_empty());
    assert!(r.svc.state().pending.is_empty());
    // 번호 대소문자 차이도 같은 번호.
    send(&r, &H1.to_uppercase(), "https://example.com/");
    assert_eq!(r.opened().len(), 1);
}

#[test]
fn finished_same_url_only_blocks_a_quick_double_tap_then_opens_again() {
    let r = rig();
    send(&r, H1, "https://example.com/");
    r.svc.decide(1, Decision::OpenAlways).unwrap();
    send(&r, &uid(2), "https://example.com/p");
    assert_eq!(r.opened().len(), 2);
    r.advance(2_000);
    send(&r, &uid(3), "https://example.com/p");
    assert_eq!(r.opened().len(), 2, "5초 안 연타는 한 번");
    assert_eq!(r.acks().last().unwrap(), &a(&uid(3), true, "duplicate"));
    r.advance(10_000); // 처음 도착에서 12초: 일부러 다시 보낸 것
    send(&r, &uid(4), "https://example.com/p");
    assert_eq!(r.opened().len(), 3, "끝난 건 5초 뒤 다시 보내면 새로 연다");
    assert_eq!(r.acks().last().unwrap(), &a(&uid(4), true, "opened"));
}

#[test]
fn duplicate_of_a_waiting_url_does_not_add_a_second_card() {
    let r = rig();
    send(&r, H1, "https://example.com/p");
    send(&r, &uid(2), "https://example.com/p");
    assert_eq!(r.svc.state().pending.len(), 1);
    assert_eq!(
        r.acks(),
        vec![a(H1, false, "asked"), a(&uid(2), false, "asked")]
    );
    // 거절된 URL이 5초 안에 다시 오면(연타) 열지 않음으로만 답한다.
    r.svc.decide(1, Decision::Dismiss).unwrap();
    send(&r, &uid(3), "https://example.com/p");
    assert!(r.svc.state().pending.is_empty());
    assert_eq!(r.acks().last().unwrap(), &a(&uid(3), false, "dismissed"));
    // 5초 뒤에 다시 보내면 새 확인 카드가 뜬다.
    r.advance(6_000);
    send(&r, &uid(4), "https://example.com/p");
    assert_eq!(r.svc.state().pending.len(), 1);
}

#[test]
fn pending_is_capped_at_ten_dropping_the_oldest_with_ack_false() {
    let r = rig();
    for i in 0..12u32 {
        send(&r, &uid(100 + i), &format!("https://site{i}.example.com/"));
    }
    let st = r.svc.state();
    assert_eq!(st.pending.len(), PENDING_MAX);
    // 가장 최근 것이 위. 가장 오래된 두 개(0, 1)는 버려졌다.
    assert_eq!(st.pending[0].host, "site11.example.com");
    assert_eq!(st.pending.last().unwrap().host, "site2.example.com");
    assert_eq!(
        r.acked("dismissed"),
        vec![uid(100), uid(101)],
        "버려진 것은 열지 않음으로 알린다"
    );
    assert_eq!(r.acked("asked").len(), 12);
    assert!(r.opened().is_empty());
    assert_eq!(st.recent.len(), RECENT_MAX);
}

#[test]
fn disabled_feature_acks_false_and_turning_it_off_clears_waiting_cards() {
    let r = rig();
    send(&r, H1, "https://example.com/a");
    send(&r, &uid(2), "https://example.org/b");
    r.svc.set_enabled(false);
    assert!(r.svc.state().pending.is_empty());
    assert_eq!(r.acked("disabled"), vec![H1.to_string(), uid(2)]);
    send(&r, &uid(3), "https://example.net/");
    assert_eq!(r.acks().last().unwrap(), &a(&uid(3), false, "disabled"));
    // 꺼진 동안 같은 번호가 다시 와도 이전 값 그대로.
    send(&r, &uid(3), "https://example.net/");
    assert_eq!(r.acks().last().unwrap(), &a(&uid(3), false, "disabled"));
    assert!(r.opened().is_empty() && r.svc.state().pending.is_empty());
    r.svc.set_enabled(true);
    send(&r, &uid(4), "https://example.net/");
    assert_eq!(r.svc.state().pending.len(), 1);
}

#[test]
fn opener_failure_acks_false_and_marks_failed() {
    let r = rig();
    send(&r, H1, "https://example.com/");
    *lock(&r.opener.fail) = true;
    assert!(r.svc.decide(1, Decision::OpenOnce).is_err());
    assert_eq!(
        r.acks(),
        vec![a(H1, false, "asked"), a(H1, false, "rejected")]
    );
    assert_eq!(r.svc.state().recent[0].status, "failed");
    // 신뢰 사이트가 열기 실패해도 ACK false.
    *lock(&r.opener.fail) = false;
    send(&r, &uid(2), "https://example.org/");
    r.svc.decide(2, Decision::OpenAlways).unwrap();
    *lock(&r.opener.fail) = true;
    send(&r, &uid(3), "https://example.org/other");
    assert_eq!(r.acks().last().unwrap(), &a(&uid(3), false, "rejected"));
}

#[test]
fn garbage_bodies_are_dropped_without_panic_or_state() {
    let r = rig();
    let huge = "a".repeat(5_000_000);
    let bodies = vec![
        json!(null),
        json!([]),
        json!("str"),
        json!(42),
        json!({}),
        json!({"url": "https://example.com/"}),
        json!({"handoff_id": 5, "url": "https://example.com/"}),
        json!({"handoff_id": "not-a-uuid", "url": "https://example.com/"}),
        json!({"handoff_id": H1}),
        json!({"handoff_id": H1, "url": 7}),
        json!({"handoff_id": H1, "url": ["https://example.com/"]}),
        json!({"handoff_id": H1, "url": huge}),
    ];
    for b in &bodies {
        r.svc.handle(DEV, b);
    }
    assert!(r.opened().is_empty());
    assert!(r.svc.state().pending.is_empty());
    // 번호를 읽을 수 있는 것(H1) 네 개는 모두 ACK false. 번호를 못 읽는 것은 답하지 않는다.
    assert_eq!(r.acks(), vec![a(H1, false, "rejected"); 4]);
}

#[test]
fn title_and_app_are_cleaned_and_limited() {
    let r = rig();
    r.svc.handle(
        DEV,
        &json!({
            "handoff_id": H1,
            "url": "https://example.com/",
            "title": format!("제목\u{202e}\n{}", "가".repeat(1000)),
            "app": "Chrome\u{0}\u{200b}",
            "source": 7,
        }),
    );
    let p = &r.svc.state().pending[0];
    let t = p.title.clone().unwrap();
    assert_eq!(t.chars().count(), TITLE_MAX_CHARS);
    assert!(t.starts_with("제목가"));
    assert_eq!(p.app.as_deref(), Some("Chrome"));
}

#[test]
fn flood_is_rate_limited_and_memory_stays_bounded() {
    let r = rig();
    for i in 0..1000u32 {
        send(
            &r,
            &uid(1000 + i),
            &format!("https://flood{i}.example.com/"),
        );
    }
    let st = r.svc.state();
    assert_eq!(st.pending.len(), PENDING_MAX);
    assert!(r.opened().is_empty());
    assert_eq!(lock(&r.svc.st).rate.len(), RATE_MAX);
    assert_eq!(lock(&r.svc.st).seen.len(), RATE_MAX);
    // 60초 뒤에는 다시 받는다.
    r.advance(RATE_WINDOW_MS + 1);
    send(&r, &uid(99_999), "https://after.example.com/");
    assert_eq!(r.svc.state().pending[0].host, "after.example.com");
    // 오래 쓰는 동안 본 번호 기록은 상한을 넘지 않는다.
    for i in 0..400u32 {
        if i % 50 == 49 {
            r.advance(RATE_WINDOW_MS + 1);
        }
        send(&r, &uid(5000 + i), &format!("https://long{i}.example.com/"));
    }
    assert_eq!(lock(&r.svc.st).seen.len(), SEEN_MAX);
}

// ───────────────────────── FrameHandler ─────────────────────────

#[test]
fn frame_handler_claims_handoff_frames_and_only_those() {
    let r = rig();
    let body = Message::Other(
        MsgType::PageHandoff,
        json!({"handoff_id": H1, "url": "https://example.com/", "source": "share_button"}),
    );
    assert!(r
        .svc
        .on_frame(DEV, MsgType::PageHandoff, Flags::control(), 7, &body));
    assert_eq!(r.svc.state().pending.len(), 1);
    // 응답 비트가 켜진 PAGE_HANDOFF는 요청이 아니다.
    let other = Message::Other(
        MsgType::PageHandoff,
        json!({"handoff_id": uid(2), "url": "https://example.org/"}),
    );
    assert!(r.svc.on_frame(
        DEV,
        MsgType::PageHandoff,
        Flags::control().with_response(),
        8,
        &other
    ));
    assert_eq!(r.svc.state().pending.len(), 1);
    assert!(r.svc.on_frame(
        DEV,
        MsgType::PageHandoffAck,
        Flags::control(),
        9,
        &ack_message(H1, true, "opened")
    ));
    let clip = Message::Other(MsgType::ClipboardUpdate, json!({}));
    assert!(!r
        .svc
        .on_frame(DEV, MsgType::ClipboardUpdate, Flags::control(), 10, &clip));
}

#[test]
fn notifier_fires_only_for_new_waiting_cards_and_trust_helper_works() {
    let r = rig();
    let n = Arc::new(AtomicU64::new(0));
    let n2 = n.clone();
    r.svc.set_notifier(Some(Arc::new(move || {
        n2.fetch_add(1, Ordering::SeqCst);
    })));
    assert!(r.svc.trust("WWW.Trusted.com"));
    assert!(!r.svc.trust("trusted.com"));
    send(&r, H1, "https://trusted.com/a"); // 신뢰: 카드 없음
    send(&r, &uid(2), "javascript:alert(1)"); // 거부: 카드 없음
    send(&r, &uid(3), "https://new.example.com/"); // 카드
    send(&r, &uid(3), "https://new.example.com/"); // 같은 번호: 카드 없음
    assert_eq!(n.load(Ordering::SeqCst), 1);
    assert_eq!(r.opened().len(), 1);
}

#[test]
fn concurrent_decide_opens_once_and_acks_once() {
    struct Slow(Mutex<Vec<String>>);
    impl Opener for Slow {
        fn open(&self, u: &str) -> Result<(), String> {
            std::thread::sleep(std::time::Duration::from_millis(300));
            lock(&self.0).push(u.into());
            Ok(())
        }
    }
    let op = Arc::new(Slow(Mutex::new(vec![])));
    let sink = Arc::new(FakeSink::default());
    let now = Arc::new(FakeNow(AtomicU64::new(1_000_000)));
    let svc = Arc::new(PageHandoffService::new(None, op.clone(), sink.clone(), now));
    svc.handle(
        DEV,
        &json!({"handoff_id": H1, "url": "https://example.com/a", "source": "share_button"}),
    );
    let ts: Vec<_> = (0..2)
        .map(|_| {
            let s = svc.clone();
            std::thread::spawn(move || s.decide(1, Decision::OpenOnce))
        })
        .collect();
    let res: Vec<_> = ts.into_iter().map(|t| t.join().unwrap()).collect();
    assert_eq!(res.iter().filter(|r| r.is_ok()).count(), 1, "{res:?}");
    assert_eq!(lock(&op.0).len(), 1, "한 번만 열린다");
    let opened: Vec<_> = lock(&sink.acks)
        .iter()
        .filter(|(_, _, s)| s == "opened")
        .cloned()
        .collect();
    assert_eq!(opened.len(), 1, "opened ACK도 한 번");
}

#[test]
fn non_ascii_host_is_flagged_and_never_added_to_the_trust_list() {
    let r = rig();
    send(&r, H1, "https://exаmple.com/a"); // 키릴 a
    let st = r.svc.state();
    assert_eq!(st.pending.len(), 1);
    assert!(st.pending[0].non_ascii);
    // 서버 쪽 방어: "항상 열기"를 눌러도(막힌 버튼을 우회해도) 이번만 열고 목록에는 넣지 않는다.
    r.svc.decide(1, Decision::OpenAlways).unwrap();
    assert_eq!(r.opened().len(), 1);
    assert!(r.svc.state().trusted.is_empty());
    assert_eq!(r.acks().last().unwrap(), &a(H1, true, "opened"));
    send(&r, &uid(2), "https://exаmple.com/b");
    assert_eq!(r.svc.state().pending.len(), 1, "다음에도 다시 묻는다");
    // 목록 도우미도 비ASCII는 받지 않고, 들어 있어도 자동으로 열지 않는다.
    assert!(!r.svc.trust("exаmple.com"));
    let ascii = rig();
    send(&ascii, H1, "https://example.com/a");
    assert!(!ascii.svc.state().pending[0].non_ascii);
}

#[test]
fn trusted_host_opens_automatically_only_for_https_default_port() {
    let r = rig();
    assert!(r.svc.trust("example.com"));
    send(&r, H1, "https://example.com/a");
    send(&r, &uid(2), "https://example.com:443/b");
    assert_eq!(r.opened().len(), 2);
    for (i, u) in [
        "http://example.com/c",
        "https://example.com:8443/d",
        "http://example.com:443/e",
    ]
    .iter()
    .enumerate()
    {
        send(&r, &uid(10 + i as u32), u);
    }
    assert_eq!(r.opened().len(), 2, "http나 다른 포트는 확인 카드");
    assert_eq!(r.svc.state().pending.len(), 3);
}

#[test]
fn rearrival_of_a_url_whose_item_was_evicted_is_handled_as_new() {
    let r = rig();
    send(&r, H1, "https://first.example.com/");
    for i in 0..15u32 {
        send(&r, &uid(100 + i), &format!("https://s{i}.example.com/"));
    }
    // 15개 기록 상한 때문에 첫 항목은 밀려났다(60초 안이라 URL 기억은 남아 있다).
    send(&r, &uid(999), "https://first.example.com/");
    assert!(r.acks().iter().all(|(_, _, s)| s != "rejected"));
    assert!(r.acks().contains(&a(&uid(999), false, "asked")));
    assert!(r
        .svc
        .state()
        .pending
        .iter()
        .any(|p| p.url == "https://first.example.com/"));
}

#[test]
fn pending_card_carries_the_sender_device_id() {
    let r = rig();
    send(&r, H1, "https://example.com/a");
    assert_eq!(r.svc.state().pending[0].device_id, DEV);
}

// ───────────────────────── 바로 열기·ACK 관찰자 ─────────────────────────

#[test]
fn open_all_is_off_by_default_and_opens_only_safe_unknown_sites() {
    let r = rig();
    assert!(!r.svc.state().open_all);
    send(&r, H1, "https://new.example.com/");
    assert!(r.opened().is_empty(), "기본은 처음 보는 사이트를 묻는다");
    r.svc.set_open_all(true);
    assert!(r.svc.state().open_all);
    send(&r, &uid(2), "https://other.example.org/x");
    assert_eq!(r.opened(), vec!["https://other.example.org/x".to_string()]);
    assert_eq!(r.acked("opened"), vec![uid(2)]);
    // http·다른 포트·영문이 아닌 호스트는 켜 둬도 계속 묻는다(보안 규칙 유지).
    for (i, u) in [
        "http://plain.example.net/",
        "https://port.example.net:8443/",
        "https://exаmple.com/",
        "javascript:alert(1)",
    ]
    .iter()
    .enumerate()
    {
        send(&r, &uid(10 + i as u32), u);
    }
    assert_eq!(r.opened().len(), 1);
    assert_eq!(r.svc.state().pending.len(), 1 + 3);
    r.svc.set_open_all(false);
    send(&r, &uid(30), "https://again.example.org/");
    assert_eq!(r.opened().len(), 1);
}

#[test]
fn open_all_is_saved_and_reloaded_and_old_files_default_to_off() {
    let p = tmp("openall");
    let a = rig_at(Some(p.clone()));
    a.svc.set_open_all(true);
    let b = rig_at(Some(p.clone()));
    assert!(b.svc.state().open_all);
    std::fs::write(&p, br#"{"enabled":true,"trusted":["a.com"]}"#).unwrap();
    let c = rig_at(Some(p));
    assert!(!c.svc.state().open_all);
    assert_eq!(c.svc.state().trusted, vec!["a.com".to_string()]);
}

#[test]
fn phone_ack_reaches_the_observer_with_device_and_body() {
    let r = rig();
    let seen: Arc<Mutex<Vec<(String, String)>>> = Arc::new(Mutex::new(Vec::new()));
    let s2 = seen.clone();
    r.svc.set_ack_observer(Some(Arc::new(move |dev, body| {
        lock(&s2).push((
            dev.to_string(),
            body["state"].as_str().unwrap_or("").to_string(),
        ));
    })));
    assert!(r.svc.on_frame(
        DEV,
        MsgType::PageHandoffAck,
        Flags::control(),
        9,
        &ack_message(H1, true, "opened")
    ));
    assert_eq!(*lock(&seen), vec![(DEV.to_string(), "opened".to_string())]);
    // 관찰자를 빼면 받아도 아무 일 없다.
    r.svc.set_ack_observer(None);
    assert!(r.svc.on_frame(
        DEV,
        MsgType::PageHandoffAck,
        Flags::control(),
        10,
        &ack_message(H1, true, "opened")
    ));
    assert_eq!(lock(&seen).len(), 1);
}
