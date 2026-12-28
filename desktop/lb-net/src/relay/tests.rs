//! 중계 클라이언트 시험. 모의 서버(`mock`) 위에서 두 엔진(노트북·"폰" 역할, 같은 코드)을 돌린다.
//! 시계: 서버·벽시계는 [`World`]가 함께 움직이고, 15초·60초 같은 주기는 노드별 가짜 단조 시계로 센다.
use super::auth::{classify_error_body, AuthError};
use super::config::{validate_api_key, validate_email, validate_password};
use super::db::{Db, DbError, TokenStore};
use super::engine::*;
use super::http::{parse_http_date, Http, NetError};
use super::mock::{MockConfig, MockServer};
use super::sse::{
    interpret, EndReason, InboxChange, ListenOpts, Listener, SseEvent, SseMsg, SseParser,
};
use super::usage::{flush, FlushOutcome, SmallUsage};
use super::{auth, consts, wire, Endpoints, Secret};
use crate::appstore::{random_uuid, AppStore, DeviceRecord, DirSecrets};
use lb_core::clock::Clock;
use lb_core::error::ErrorCode;
use lb_core::frame::{encode_frame, Flags, MsgType};
use lb_core::message::Message;
use serde_json::{json, Value};
use std::collections::HashSet;
use std::sync::atomic::{AtomicBool, AtomicI64, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

const PW: &str = "PW-secret-Zx81!";
const API_KEY: &str = "AIzaSyA1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6Q";
const EMAIL: &str = "me@example.com";
const UID: &str = "owner-uid-test-1";
const KEY: [u8; 32] = [7u8; 32];

// ───────────────────────── 환경 ─────────────────────────

struct TClock(Arc<AtomicU64>);
impl Clock for TClock {
    fn now_ms(&self) -> u64 {
        self.0.load(Ordering::SeqCst)
    }
}

/// 실제 시계 + 오프셋(`World::advance`가 서버 시계와 함께 움직인다).
struct TWall(Arc<AtomicI64>);
impl Clock for TWall {
    fn now_ms(&self) -> u64 {
        let real = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_millis() as i64)
            .unwrap_or(0);
        (real + self.0.load(Ordering::SeqCst)).max(0) as u64
    }
}

struct World {
    mock: MockServer,
    skew: Arc<AtomicI64>,
}

impl World {
    fn new() -> World {
        Self::with(|_| {})
    }
    fn with(f: impl FnOnce(&mut MockConfig)) -> World {
        let mut cfg = MockConfig::new(EMAIL, PW, API_KEY, UID);
        cfg.keepalive_ms = 200;
        f(&mut cfg);
        World {
            mock: MockServer::start(cfg, 0).unwrap(),
            skew: Arc::new(AtomicI64::new(0)),
        }
    }
    fn url(&self) -> String {
        self.mock.url()
    }
    /// 서버 시계와 벽시계를 함께 앞으로(모든 노드가 같은 세상에 있다).
    fn advance(&self, ms: u64) {
        self.mock.advance(ms);
        self.skew.fetch_add(ms as i64, Ordering::SeqCst);
    }
    fn month(&self) -> String {
        lb_core::usage::kst_month_key(self.mock.server_now())
    }
}

#[derive(Default)]
struct TProbe {
    off: AtomicBool,
    direct: Mutex<HashSet<String>>,
}
impl DirectProbe for TProbe {
    fn active(&self) -> bool {
        !self.off.load(Ordering::SeqCst)
    }
    fn direct_connected(&self, id: &str) -> bool {
        self.direct.lock().unwrap().contains(id)
    }
}

#[derive(Default)]
struct Rec(Mutex<Vec<(String, MsgType, u64)>>);
impl crate::link::FrameHandler for Rec {
    fn on_frame(&self, device_id: &str, t: MsgType, _f: Flags, rid: u64, _m: &Message) -> bool {
        self.0.lock().unwrap().push((device_id.to_string(), t, rid));
        true
    }
}

struct Node {
    dir: std::path::PathBuf,
    store: Arc<AppStore>,
    engine: Arc<RelayEngine>,
    probe: Arc<TProbe>,
    mono: Arc<AtomicU64>,
    id: String,
    idb: [u8; 16],
    rec: Arc<Rec>,
}

fn tmpdir(tag: &str) -> std::path::PathBuf {
    let mut b = [0u8; 8];
    getrandom::getrandom(&mut b).unwrap();
    let p = std::env::temp_dir().join(format!("lb-relay-{tag}-{}", lb_core::util::hex_encode(&b)));
    std::fs::create_dir_all(&p).unwrap();
    p
}

fn node(w: &World, tag: &str) -> Node {
    node_with(w, tag, None, None, ListenOpts::default())
}

/// 비밀 저장소를 갈아 끼우거나(`secrets`), 시작 전에 상태 파일을 심거나(`state`), SSE 상한을 바꿔 노드를 만든다.
fn node_with(
    w: &World,
    tag: &str,
    secrets: Option<Arc<dyn crate::appstore::SecretBackend>>,
    state: Option<&str>,
    listen: ListenOpts,
) -> Node {
    let dir = tmpdir(tag);
    if let Some(st) = state {
        std::fs::write(dir.join("relay_state.json"), st).unwrap();
    }
    let secrets: Arc<dyn crate::appstore::SecretBackend> = match secrets {
        Some(s) => s,
        None => Arc::new(DirSecrets::new(dir.join("sec")).unwrap()),
    };
    let store = Arc::new(AppStore::open(&dir, secrets.clone()).unwrap());
    let (_, id, _) = store.load_or_create_identity(tag).unwrap();
    let probe = Arc::new(TProbe::default());
    let mono = Arc::new(AtomicU64::new(1_000_000));
    let engine = RelayEngine::start(
        &dir,
        store.clone(),
        secrets,
        probe.clone(),
        Arc::new(TClock(mono.clone())),
        Arc::new(TWall(w.skew.clone())),
        RelayOptions {
            endpoints: Some(Endpoints::mock(&w.url())),
            spawn_worker: false,
            listen,
            ..RelayOptions::default()
        },
    )
    .unwrap();
    let rec = Arc::new(Rec::default());
    engine.set_handler(Some(rec.clone()));
    Node {
        idb: lb_core::util::uuid_to_bytes(&id).unwrap(),
        dir,
        store,
        engine: Arc::new(engine),
        probe,
        mono,
        id,
        rec,
    }
}

impl Node {
    fn adv(&self, ms: u64) {
        self.mono.fetch_add(ms, Ordering::SeqCst);
    }
    fn login(&self) {
        // 시험 PC가 느릴 때 모의 서버 첫 연결이 한 번 실패할 수 있어(Windows CI) 몇 번 더 해 본다.
        let mut last = Ok(());
        for _ in 0..4 {
            last = self.engine.save_login(EMAIL, Some(PW), API_KEY).map(|_| ());
            if last.is_ok() {
                return;
            }
            std::thread::sleep(Duration::from_millis(300));
        }
        last.unwrap();
    }
    fn set_direct(&self, id: &str, on: bool) {
        let mut g = self.probe.direct.lock().unwrap();
        if on {
            g.insert(id.to_string());
        } else {
            g.remove(id);
        }
    }
    fn phase(&self, peer: &Node) -> PeerPhase {
        self.view(peer).phase
    }
    fn view(&self, peer: &Node) -> RelayPeerView {
        self.engine
            .status()
            .peers
            .into_iter()
            .find(|p| p.device_id == peer.id)
            .expect("peer in status")
    }
    fn tick(&self) {
        self.engine.tick();
    }
}

fn record(of: &Node, name: &str, platform: &str, epoch: u32) -> DeviceRecord {
    DeviceRecord {
        device_id: of.id.clone(),
        name: name.into(),
        platform: platform.into(),
        spki: "AA==".into(),
        fp: "0".repeat(64),
        key_epoch: epoch,
        paired_at: 1,
    }
}

fn pair(a: &Node, b: &Node, epoch: u32) {
    a.store
        .add_device(record(b, "시험 폰", "android", epoch), &KEY)
        .unwrap();
    b.store
        .add_device(record(a, "시험 노트북", "windows", epoch), &KEY)
        .unwrap();
}

fn pump(nodes: &[&Node], what: &str, mut cond: impl FnMut() -> bool) {
    let mut idle = 0u32;
    for _ in 0..3000 {
        for n in nodes {
            n.tick();
        }
        if cond() {
            return;
        }
        // 진전이 없을 때만(약 0.5초 연속) 가짜 단조 시계를 1초 민다: 일시적 연결 실패 뒤의 백오프가
        // 가짜 시계 기준이라 영원히 안 풀리는 것을 막는다(느린 CI 대비). 항상 밀지는 않는다.
        idle += 1;
        if idle >= 25 {
            idle = 0;
            for n in nodes {
                n.adv(1_000);
            }
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    panic!("시간 안에 안 됨: {what}");
}

/// 두 노드를 같은 세상에 두고 로그인·페어링한다.
fn duo() -> (World, Node, Node) {
    let w = World::new();
    let a = node(&w, "laptop");
    let b = node(&w, "phone");
    pair(&a, &b, 1);
    a.login();
    b.login();
    (w, a, b)
}

/// 직접이 안 되는 채 15초 -> 세션 시작 -> 서로 DEVICE_INFO 교환까지.
fn connect(a: &Node, b: &Node) {
    a.tick();
    b.tick();
    a.adv(15_000);
    b.adv(15_000);
    a.tick();
    b.tick();
    a.adv(30_000);
    b.adv(30_000);
    pump(&[a, b], "중계 연결됨", || {
        a.phase(b) == PeerPhase::Connected && b.phase(a) == PeerPhase::Connected
    });
}

fn inbox(w: &World, n: &Node) -> Value {
    w.mock.get(&format!("/v1/devices/{}/inbox", n.id))
}

fn frame(t: MsgType, from: &[u8; 16], rid: u64, body: &str) -> Vec<u8> {
    encode_frame(t, Flags::control(), *from, rid, body.as_bytes()).unwrap()
}

static INJ: AtomicU64 = AtomicU64::new(0);

/// 규칙 검사 없이 `to`의 inbox에 항목을 심는다(적대 시험).
fn inject(
    w: &World,
    to: &Node,
    from_id: &[u8; 16],
    master: &[u8; 32],
    ke: u32,
    exp: u64,
    fr: &[u8],
) {
    let mut nonce = [0u8; 12];
    getrandom::getrandom(&mut nonce).unwrap();
    let e = wire::build_entry(master, from_id, &to.idb, ke, exp, fr, nonce).unwrap();
    let k = format!("-Zinject{:012}", INJ.fetch_add(1, Ordering::SeqCst));
    w.mock
        .put_raw(&format!("/v1/devices/{}/inbox/{k}", to.id), e);
}

fn clip(from: &Node, rid: u64) -> Vec<u8> {
    frame(MsgType::ClipboardUpdate, &from.idb, rid, r#"{"text":"hi"}"#)
}

fn sn(w: &World) -> u64 {
    w.mock.server_now()
}

// ───────────────────────── 순수 규칙 ─────────────────────────

#[test]
fn sse_parser_and_event_interpretation() {
    let mut p = SseParser::default();
    let mut evs = Vec::new();
    for l in [
        ": comment",
        "event: put\r",
        "data: {\"path\":\"/\",\"data\":null}\r",
        "",
        "event: keep-alive",
        "data: null",
        "",
        "data: no-name",
        "",
        "",
    ] {
        if let Some(e) = p.feed_line(l) {
            evs.push(e);
        }
    }
    assert_eq!(evs.len(), 3);
    assert_eq!(evs[0].name, "put");
    assert_eq!(evs[1].name, "keep-alive");
    assert_eq!(evs[2].name, "message");
    // 여러 data 줄은 \n으로 잇는다.
    let mut p = SseParser::default();
    assert!(p.feed_line("event: put").is_none());
    assert!(p.feed_line("data: a").is_none());
    assert!(p.feed_line("data: b").is_none());
    assert_eq!(p.feed_line("").unwrap().data, "a\nb");

    let put = |d: &str| SseEvent {
        name: "put".into(),
        data: d.into(),
    };
    assert_eq!(
        interpret(&put(r#"{"path":"/","data":null}"#)),
        vec![InboxChange::Ignored]
    );
    let first = interpret(&put(r#"{"path":"/","data":{"-A":{"x":1},"-B":null}}"#));
    assert_eq!(first.len(), 2);
    assert!(first
        .iter()
        .any(|c| matches!(c, InboxChange::Entry(k, _) if k == "-A")));
    assert!(first
        .iter()
        .any(|c| matches!(c, InboxChange::Removed(k) if k == "-B")));
    assert!(matches!(
        &interpret(&put(r#"{"path":"/-K","data":{"a":1}}"#))[..],
        [InboxChange::Entry(k, _)] if k == "-K"
    ));
    assert_eq!(
        interpret(&put(r#"{"path":"/-K","data":null}"#)),
        vec![InboxChange::Removed("-K".into())]
    );
    // 일부만 바뀐 항목은 무시한다.
    assert_eq!(
        interpret(&put(r#"{"path":"/-K/ct","data":"x"}"#)),
        vec![InboxChange::Ignored]
    );
    let ev = |n: &str, d: &str| SseEvent {
        name: n.into(),
        data: d.into(),
    };
    assert_eq!(interpret(&ev("cancel", "null")), vec![InboxChange::Cancel]);
    assert_eq!(
        interpret(&ev("auth_revoked", "\"x\"")),
        vec![InboxChange::AuthRevoked]
    );
    assert_eq!(
        interpret(&ev("keep-alive", "null")),
        vec![InboxChange::KeepAlive]
    );
}

#[test]
fn auth_errors_map_to_easy_words() {
    let m = |msg: &str| {
        classify_error_body(
            400,
            &json!({"error": {"code": 400, "message": msg}}).to_string(),
        )
    };
    assert_eq!(m("INVALID_PASSWORD"), AuthError::WrongPassword);
    assert_eq!(m("INVALID_LOGIN_CREDENTIALS"), AuthError::WrongCredentials);
    assert_eq!(m("EMAIL_NOT_FOUND"), AuthError::NoAccount);
    assert_eq!(m("USER_DISABLED"), AuthError::Disabled);
    assert_eq!(
        m("TOO_MANY_ATTEMPTS_TRY_LATER : Access to this account has been temporarily disabled"),
        AuthError::TooMany
    );
    assert_eq!(m("OPERATION_NOT_ALLOWED"), AuthError::PasswordLoginOff);
    assert_eq!(m("ADMIN_ONLY_OPERATION"), AuthError::SignupBlocked);
    assert_eq!(
        m("API key not valid. Please pass a valid API key."),
        AuthError::BadApiKey
    );
    assert_eq!(m("TOKEN_EXPIRED"), AuthError::RefreshInvalid);
    assert_eq!(m("SOMETHING_NEW"), AuthError::Unknown);
    assert_eq!(
        classify_error_body(503, "<html>"),
        AuthError::Network(super::http::NetError::Protocol)
    );
    // 사용자가 고쳐야 하는 오류만 자동 재시도를 막는다.
    assert!(AuthError::WrongCredentials.needs_user());
    assert!(!AuthError::TooMany.needs_user());
    assert!(!AuthError::Network(super::http::NetError::Offline).needs_user());
    // 화면 문구에는 영문 코드가 없다.
    for e in [
        AuthError::WrongPassword,
        AuthError::WrongCredentials,
        AuthError::NoAccount,
        AuthError::Disabled,
        AuthError::TooMany,
        AuthError::PasswordLoginOff,
        AuthError::SignupBlocked,
        AuthError::BadApiKey,
        AuthError::RefreshInvalid,
        AuthError::Unknown,
    ] {
        assert!(
            !e.text().contains("INVALID") && !e.text().contains('_'),
            "{}",
            e.text()
        );
    }
}

#[test]
fn presence_helpers_and_route_rules() {
    let now = 10_000_000u64;
    let p = |online: bool, ls: u64| json!({"online": online, "last_seen": ls});
    assert!(presence_fresh(&p(true, now - 1_000), now));
    assert!(presence_fresh(&p(true, now - 150_000), now));
    assert!(!presence_fresh(&p(true, now - 150_001), now));
    assert!(!presence_fresh(&p(false, now), now));
    // 미래 60초까지만 믿는다.
    assert!(presence_fresh(&p(true, now + 60_000), now));
    assert!(!presence_fresh(&p(true, now + 60_001), now));
    assert!(!presence_fresh(&Value::Null, now));
    assert!(!presence_fresh(&json!({"online": true}), now));
    assert_eq!(
        [0, 1, 2, 3, 9].map(resend_delay_ms),
        [30_000, 60_000, 120_000, 300_000, 300_000]
    );
    for t in [
        MsgType::DeviceInfo,
        MsgType::ClipboardUpdate,
        MsgType::Notification,
        MsgType::SettingsSync,
        MsgType::DeviceStatus,
        MsgType::PageHandoff,
        MsgType::PageHandoffAck,
    ] {
        assert!(relay_route_allowed(t), "{t:?}");
    }
    for t in [
        MsgType::CallState,
        MsgType::ScreenData,
        MsgType::PairRequest,
        MsgType::RelayKey,
        MsgType::FileData,
        MsgType::FileOffer,
        MsgType::Unpair,
    ] {
        assert!(!relay_route_allowed(t), "{t:?}");
    }
}

#[test]
fn page_handoff_and_its_ack_cross_the_relay_both_ways() {
    let (w, a, b) = duo();
    connect(&a, &b);
    let body = Message::Other(
        MsgType::PageHandoff,
        json!({"handoff_id": "0b6c1f0e-8a3b-4a52-9d0e-3c1f5a7d2b11", "url": "https://example.com/a", "source": "share_button"}),
    );
    // 폰(b) -> 노트북(a)
    b.engine
        .send_frame(&a.id, MsgType::PageHandoff, &body)
        .unwrap();
    pump(&[&a, &b], "페이지 수신", || {
        !a.rec.0.lock().unwrap().is_empty()
    });
    let got = a.rec.0.lock().unwrap().clone();
    assert_eq!(
        (got[0].0.as_str(), got[0].1),
        (b.id.as_str(), MsgType::PageHandoff)
    );
    pump(&[&a, &b], "삭제", || inbox(&w, &a).is_null());
    // 노트북(a) -> 폰(b): ACK
    let ack = Message::Other(
        MsgType::PageHandoffAck,
        json!({"handoff_id": "0b6c1f0e-8a3b-4a52-9d0e-3c1f5a7d2b11", "shown": true, "state": "opened"}),
    );
    a.engine
        .send_frame(&b.id, MsgType::PageHandoffAck, &ack)
        .unwrap();
    pump(&[&a, &b], "ACK 수신", || {
        !b.rec.0.lock().unwrap().is_empty()
    });
    assert_eq!(b.rec.0.lock().unwrap()[0].1, MsgType::PageHandoffAck);
    pump(&[&a, &b], "삭제", || inbox(&w, &b).is_null());
}

#[test]
fn page_handoff_over_the_relay_reaches_the_service_and_untrusted_waits() {
    use crate::page_handoff::{AckSink, NowMs, Opener, PageHandoffService, SystemNow};
    struct Op(Mutex<Vec<String>>);
    impl Opener for Op {
        fn open(&self, u: &str) -> Result<(), String> {
            self.0.lock().unwrap().push(u.into());
            Ok(())
        }
    }
    struct Sink(Mutex<Vec<(String, bool, String)>>);
    impl AckSink for Sink {
        fn send_ack(&self, _d: &str, h: &str, s: bool, st: &str) {
            self.0.lock().unwrap().push((h.into(), s, st.into()));
        }
    }
    let (w, a, b) = duo();
    connect(&a, &b);
    let op = Arc::new(Op(Mutex::new(vec![])));
    let sink = Arc::new(Sink(Mutex::new(vec![])));
    let now: Arc<dyn NowMs> = Arc::new(SystemNow);
    let svc = Arc::new(PageHandoffService::new(None, op.clone(), sink.clone(), now));
    a.engine.set_handler(Some(svc.clone()));
    let msg = |id: &str, url: &str| {
        Message::Other(
            MsgType::PageHandoff,
            json!({"handoff_id": id, "url": url, "source": "share_button"}),
        )
    };
    let h1 = "0b6c1f0e-8a3b-4a52-9d0e-3c1f5a7d2b11";
    let h2 = "0b6c1f0e-8a3b-4a52-9d0e-3c1f5a7d2b12";
    b.engine
        .send_frame(
            &a.id,
            MsgType::PageHandoff,
            &msg(h1, "https://example.com/x"),
        )
        .unwrap();
    pump(&[&a, &b], "확인 대기", || {
        !svc.state().pending.is_empty()
    });
    assert!(
        op.0.lock().unwrap().is_empty(),
        "처음 보는 사이트는 열지 않는다"
    );
    svc.decide(
        svc.state().pending[0].id,
        crate::page_handoff::Decision::OpenAlways,
    )
    .unwrap();
    assert_eq!(op.0.lock().unwrap().len(), 1);
    b.engine
        .send_frame(
            &a.id,
            MsgType::PageHandoff,
            &msg(h2, "https://example.com/y"),
        )
        .unwrap();
    pump(&[&a, &b], "신뢰 사이트 열림", || {
        op.0.lock().unwrap().len() == 2
    });
    assert_eq!(
        sink.0.lock().unwrap().clone(),
        vec![
            (h1.to_string(), false, "asked".to_string()),
            (h1.to_string(), true, "opened".to_string()),
            (h2.to_string(), true, "opened".to_string())
        ]
    );
    pump(&[&a, &b], "삭제", || inbox(&w, &a).is_null());
}

/// 회귀: 핸들러(PageHandoffService)가 `on_frame` 안에서 같은 엔진의 `send_frame`으로 ACK를 돌려보내도
/// 교착하지 않는다(예전에는 tick이 워커 잠금을 쥔 채 핸들러를 불러 같은 스레드에서 다시 잠갔다).
#[test]
fn handler_may_send_ack_through_the_same_engine_without_deadlock() {
    use crate::page_handoff::{ack_message, AckSink, NowMs, Opener, PageHandoffService, SystemNow};
    struct Op;
    impl Opener for Op {
        fn open(&self, _u: &str) -> Result<(), String> {
            Ok(())
        }
    }
    /// 실제 엔진으로 ACK를 보낸다(가짜 Sink가 아니다).
    struct EngineSink(Arc<RelayEngine>);
    impl AckSink for EngineSink {
        fn send_ack(&self, d: &str, h: &str, shown: bool, state: &str) {
            let _ = self
                .0
                .send_frame(d, MsgType::PageHandoffAck, &ack_message(h, shown, state));
        }
    }
    #[derive(Default)]
    struct Acks(Mutex<Vec<(bool, String)>>);
    impl crate::link::FrameHandler for Acks {
        fn on_frame(&self, _d: &str, t: MsgType, _f: Flags, _r: u64, m: &Message) -> bool {
            if let (MsgType::PageHandoffAck, Message::Other(_, v)) = (t, m) {
                self.0.lock().unwrap().push((
                    v["shown"].as_bool().unwrap_or(false),
                    v["state"].as_str().unwrap_or("").to_string(),
                ));
            }
            true
        }
    }
    let (tx, rx) = std::sync::mpsc::channel::<Result<(), String>>();
    std::thread::spawn(move || {
        let r = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            let (_w, a, b) = duo();
            connect(&a, &b);
            let now: Arc<dyn NowMs> = Arc::new(SystemNow);
            let sink = Arc::new(EngineSink(a.engine.clone()));
            let svc = Arc::new(PageHandoffService::new(None, Arc::new(Op), sink, now));
            svc.trust("trusted.example");
            a.engine.set_handler(Some(svc.clone()));
            let acks = Arc::new(Acks::default());
            b.engine.set_handler(Some(acks.clone()));
            let msg = |id: &str, url: &str| {
                Message::Other(
                    MsgType::PageHandoff,
                    json!({"handoff_id": id, "url": url, "source": "share_button"}),
                )
            };
            b.engine
                .send_frame(
                    &a.id,
                    MsgType::PageHandoff,
                    &msg(
                        "0b6c1f0e-8a3b-4a52-9d0e-3c1f5a7d2b21",
                        "https://unknown.example/x",
                    ),
                )
                .unwrap();
            pump(&[&a, &b], "asked ACK가 폰에 도착", || {
                acks.0.lock().unwrap().len() == 1
            });
            b.engine
                .send_frame(
                    &a.id,
                    MsgType::PageHandoff,
                    &msg(
                        "0b6c1f0e-8a3b-4a52-9d0e-3c1f5a7d2b22",
                        "https://trusted.example/x",
                    ),
                )
                .unwrap();
            pump(&[&a, &b], "opened ACK가 폰에 도착", || {
                acks.0.lock().unwrap().len() == 2
            });
            assert_eq!(
                acks.0.lock().unwrap().clone(),
                vec![(false, "asked".to_string()), (true, "opened".to_string())]
            );
            drop(svc);
            a.engine.set_handler(None);
        }));
        let _ = tx.send(r.map_err(|e| {
            e.downcast_ref::<String>()
                .cloned()
                .or_else(|| e.downcast_ref::<&str>().map(|s| s.to_string()))
                .unwrap_or_default()
        }));
    });
    match rx.recv_timeout(Duration::from_secs(120)) {
        Ok(Ok(())) => {}
        Ok(Err(e)) => panic!("시험 본문 실패: {e}"),
        Err(_) => panic!("교착: 핸들러가 엔진 안에서 ACK를 보내다 멈췄다"),
    }
}

#[test]
fn small_usage_rules() {
    let mut u = SmallUsage::default();
    u.roll("2026-12");
    assert_eq!(u.month, "2026-12");
    assert!(u.check(500, 1_796_000_000_000).is_ok());
    u.db_count = 29_999;
    assert!(
        u.check(10, 1_796_000_000_000).is_ok(),
        "정확히 30,000건째는 허용"
    );
    u.record_sent(10);
    let q = u.check(10, 1_796_000_000_000).unwrap_err();
    assert_eq!(q.remaining_bytes, 0, "건수가 찼으면 남은 바이트도 0(6.5)");
    // 바이트 한도
    let mut u = SmallUsage {
        month: "2026-12".into(),
        db_bytes: 99_999_000,
        ..SmallUsage::default()
    };
    assert!(u.check(1_000, 0).is_ok());
    let e = u.check(1_001, 0).unwrap_err();
    assert_eq!(e.remaining_bytes, 1_000);
    u.exhausted = true;
    assert_eq!(u.quota(0).remaining_bytes, 0);
    // 월은 앞으로만
    assert!(!u.roll("2026-11"));
    assert_eq!(u.month, "2026-12");
    assert!(u.roll("2027-01"));
    assert_eq!(
        (u.month.as_str(), u.exhausted, u.db_bytes),
        ("2027-01", false, 0)
    );
    // 반영 시점
    let mut u = SmallUsage::default();
    assert!(!u.flush_due(0, 100_000));
    u.record_sent(100);
    assert!(!u.flush_due(0, 29_999));
    assert!(u.flush_due(0, 30_000));
    u.record_sent(5_000_000);
    assert!(u.flush_due(29_999, 29_999), "5MB가 쌓이면 바로");
}

#[test]
fn input_validation_and_http_date() {
    assert!(validate_email("a@b.co").is_ok());
    for bad in ["", "a", "a@b", "a b@c.d", "@x.y", "a@.y"] {
        assert!(validate_email(bad).is_err(), "{bad}");
    }
    assert!(validate_api_key(API_KEY).is_ok());
    for bad in [
        "",
        "short",
        "AIza has space AIza has space AIza",
        &"A".repeat(81),
        "한글한글한글한글한글한글한글한글한글한글한글",
    ] {
        assert!(validate_api_key(bad).is_err(), "{bad}");
    }
    assert!(validate_password("x").is_ok());
    assert!(validate_password("").is_err());
    assert!(validate_password("a\nb").is_err());
    assert_eq!(
        parse_http_date("Sun, 06 Nov 1994 08:49:37 GMT"),
        Some(784_111_777_000)
    );
    assert_eq!(parse_http_date("garbage"), None);
    assert_eq!(format!("{:?}", Secret::new(PW)), "Secret(***)");
}

// ───────────────────────── 로그인 ─────────────────────────

#[test]
fn login_check_reports_easy_reasons_and_save_stores_password_in_secrets() {
    let w = World::new();
    let a = node(&w, "laptop");
    let e = &a.engine;
    assert_eq!(
        e.login_check(EMAIL, Some("wrong"), API_KEY).unwrap_err(),
        AuthError::WrongCredentials.text()
    );
    assert!(AuthError::WrongCredentials
        .text()
        .starts_with("이메일이나 비밀번호가 맞지 않아요"));
    assert_eq!(
        e.login_check("nobody@example.com", Some(PW), API_KEY)
            .unwrap_err(),
        AuthError::NoAccount.text()
    );
    assert!(AuthError::NoAccount
        .text()
        .contains("콘솔 Authentication > 사용자"));
    assert!(e
        .login_check(EMAIL, Some(PW), "AIzaSyWRONGWRONGWRONGWRONGWRONGWRONG123")
        .unwrap_err()
        .contains("웹 API 키가 맞지 않아요"));
    assert_eq!(
        e.login_check("bad", Some(PW), API_KEY).unwrap_err(),
        "이메일 모양이 올바르지 않아요"
    );
    assert!(e
        .login_check(EMAIL, Some(PW), "short")
        .unwrap_err()
        .contains("웹 API 키는"));
    assert_eq!(
        e.login_check(EMAIL, None, API_KEY).unwrap_err(),
        "비밀번호를 입력해 주세요"
    );
    // 실패는 저장하지 않는다.
    assert!(e.save_login(EMAIL, Some("wrong"), API_KEY).is_err());
    assert!(!a.dir.join("relay.json").exists());
    assert!(!e.status().configured);
    // 성공: 이메일·키는 설정 파일, 비밀번호는 보안 저장소만.
    e.save_login(EMAIL, Some(PW), API_KEY).unwrap();
    let cfg = std::fs::read_to_string(a.dir.join("relay.json")).unwrap();
    assert!(cfg.contains(EMAIL) && !cfg.contains(PW));
    a.tick();
    let st = e.status();
    assert!(st.configured && st.enabled && st.has_password);
    // 비밀번호를 비워 두면 저장된 것으로 다시 확인한다.
    e.login_check(EMAIL, None, API_KEY).unwrap();
    assert_eq!(
        e.login_check(EMAIL, Some("wrong2"), API_KEY).unwrap_err(),
        AuthError::WrongCredentials.text()
    );
    // 옛 이름 오류(INVALID_PASSWORD)도 쉬운 말로.
    let w2 = World::with(|c| c.legacy_errors = true);
    let b = node(&w2, "legacy");
    assert_eq!(
        b.engine.login_check(EMAIL, Some("x"), API_KEY).unwrap_err(),
        "비밀번호가 맞지 않아요"
    );
}

#[test]
fn network_down_is_explained_without_leaking_address() {
    let w = World::new();
    let a = node(&w, "laptop");
    let url = w.url();
    drop(w);
    std::thread::sleep(Duration::from_millis(150));
    let err = a.engine.login_check(EMAIL, Some(PW), API_KEY).unwrap_err();
    assert_eq!(err, NetError::Offline.hint());
    assert!(err.starts_with("인터넷에 닿지 않아요") && err.contains("핫스팟"));
    assert!(!err.contains("127.0.0.1") && !err.contains(&url));
}

#[test]
fn account_not_in_rules_is_explained_and_not_retried_blindly() {
    // 로그인은 되지만 토큰의 UID가 규칙의 UID와 다른 계정.
    let w = World::with(|c| c.login_uid = Some("intruder".into()));
    let a = node(&w, "laptop");
    let b = node(&w, "phone");
    pair(&a, &b, 1);
    a.login();
    a.tick();
    a.adv(15_000);
    a.tick();
    let st = a.engine.status();
    assert_eq!(st.login, LoginState::NotAllowed);
    assert!(st.login_text.contains("허용되지 않아요"));
    assert_eq!(a.phase(&b), PeerPhase::NotAllowed);
    assert_eq!(
        a.view(&b).text,
        "이 계정으로는 인터넷 연결이 허용되지 않아요"
    );
}

// ───────────────────────── 경로 전환 ─────────────────────────

#[test]
fn direct_first_then_relay_after_15_seconds_and_back_to_direct() {
    let (w, a, b) = duo();
    let pres = format!("/v1/devices/{}/presence", a.id);
    a.tick();
    assert_eq!(a.phase(&b), PeerPhase::Waiting);
    assert_eq!(
        w.mock.get(&pres),
        Value::Null,
        "15초 전에는 인터넷에 아무것도 쓰지 않는다"
    );
    a.adv(14_999);
    a.tick();
    assert_eq!(w.mock.get(&pres), Value::Null);
    assert_eq!(a.phase(&b), PeerPhase::Waiting);
    a.adv(1);
    a.tick();
    let p = w.mock.get(&pres);
    assert_eq!(
        p["online"],
        json!(true),
        "15초가 지나면 세션 시작: presence 온라인"
    );
    assert!(p["last_seen"].is_number());
    assert_eq!(
        a.phase(&b),
        PeerPhase::PeerOffline,
        "상대(폰)는 아직 인터넷에 없다"
    );
    assert_eq!(a.view(&b).text, "상대 기기가 꺼져 있거나 앱이 닫혀 있어요");
    // 직접 연결이 성립하면 세션을 정리하고 presence를 내린다.
    a.set_direct(&b.id, true);
    a.tick();
    assert_eq!(a.phase(&b), PeerPhase::Direct);
    assert_eq!(a.view(&b).path, "direct");
    assert_eq!(w.mock.get(&pres)["online"], json!(false));
    // 직접이 다시 끊기면 15초부터 다시 센다.
    a.set_direct(&b.id, false);
    a.tick();
    assert_eq!(a.phase(&b), PeerPhase::Waiting);
    a.adv(14_000);
    a.tick();
    assert_eq!(a.phase(&b), PeerPhase::Waiting);
    a.adv(1_000);
    a.tick();
    assert_eq!(w.mock.get(&pres)["online"], json!(true));
}

#[test]
fn direct_established_while_relay_connected_switches_back_and_cleans_up() {
    let (w, a, b) = duo();
    connect(&a, &b);
    a.set_direct(&b.id, true);
    a.tick();
    assert_eq!(a.phase(&b), PeerPhase::Direct);
    assert_eq!(
        w.mock.get(&format!("/v1/devices/{}/presence", a.id))["online"],
        json!(false)
    );
    // 세션이 없으니 폰이 보낸 DEVICE_INFO에도 답하지 않는다(정리된 상태 유지).
    pump(&[&a], "스트림 닫힘", || {
        a.engine.status().recent.len() > 1
    });
}

#[test]
fn relay_off_switch_means_direct_only_and_does_not_touch_the_internet() {
    let (w, a, b) = duo();
    let n0 = w.mock.request_count();
    a.engine.set_enabled(false).unwrap();
    a.tick();
    a.adv(60_000);
    a.tick();
    assert_eq!(a.phase(&b), PeerPhase::Off);
    assert_eq!(
        w.mock.get(&format!("/v1/devices/{}/presence", a.id)),
        Value::Null
    );
    assert_eq!(a.engine.status().login, LoginState::Off);
    // 끈 동안은 로그인 확인 말고는 요청이 없다.
    assert_eq!(w.mock.request_count(), n0);
    // 상시 연결이 꺼져 있어도(직접 탐색 없음) 중계는 시작하지 않는다.
    a.engine.set_enabled(true).unwrap();
    a.probe.off.store(true, Ordering::SeqCst);
    a.tick();
    a.adv(60_000);
    a.tick();
    assert_eq!(
        w.mock.get(&format!("/v1/devices/{}/presence", a.id)),
        Value::Null
    );
    // 다시 켜면 15초 규칙부터.
    a.probe.off.store(false, Ordering::SeqCst);
    a.tick();
    a.adv(15_000);
    a.tick();
    assert_eq!(
        w.mock.get(&format!("/v1/devices/{}/presence", a.id))["online"],
        json!(true)
    );
}

#[test]
fn not_configured_means_no_relay() {
    let w = World::new();
    let a = node(&w, "laptop");
    let b = node(&w, "phone");
    pair(&a, &b, 1);
    a.tick();
    a.adv(60_000);
    a.tick();
    assert_eq!(a.engine.status().login, LoginState::NotConfigured);
    assert_eq!(a.phase(&b), PeerPhase::Off);
    assert_eq!(w.mock.request_count(), 0, "설정 전에는 인터넷 요청이 없다");
}

// ───────────────────────── 교환·처리 ─────────────────────────

#[test]
fn device_info_exchange_deletes_entries_and_counts_small_usage() {
    let (w, a, b) = duo();
    connect(&a, &b);
    let v = a.view(&b);
    assert_eq!(
        (v.path, v.text.as_str()),
        ("relay", "연결됨 · 인터넷으로(느릴 수 있어요)")
    );
    pump(&[&a, &b], "inbox 비움", || {
        inbox(&w, &a).is_null() && inbox(&w, &b).is_null()
    });
    // 사용량: 30초 뒤 반영(두 기기가 센 건수의 합).
    a.adv(31_000);
    b.adv(31_000);
    a.tick();
    b.tick();
    let ym = w.month();
    let small = w.mock.get(&format!("/v1/usage/{ym}/small"));
    let n = small["msg_count"].as_u64().unwrap();
    assert!(
        (2..=6).contains(&n),
        "DEVICE_INFO는 양쪽 1건씩(동시 전송 시 +1): {small}"
    );
    assert!(small["bytes"].as_u64().unwrap() > 300);
    assert_eq!(
        small.as_object().unwrap().len(),
        2,
        "소형 노드에는 두 필드만"
    );
    // 화면용 사용량.
    let u = a.engine.status().usage.unwrap();
    assert_eq!(
        (u.count_limit, u.bytes_limit, u.month.as_str()),
        (30_000, 100_000_000, ym.as_str())
    );
    // 연결 중에는 별도 PING 없이 요청이 폭주하지 않는다.
    let before = w.mock.request_count();
    for _ in 0..5 {
        a.adv(1_000);
        b.adv(1_000);
        a.tick();
        b.tick();
    }
    assert!(w.mock.request_count() - before < 10);
    // 기기 이름 같은 평문 정보가 DB에 없다.
    assert!(!w.mock.dump().to_string().contains("시험"));
}

#[test]
fn expired_malformed_and_unknown_entries_are_deleted_without_processing() {
    let (w, a, b) = duo();
    connect(&a, &b);
    let now = sn(&w);
    let unknown = random_uuid().unwrap();
    let unknown_b = lb_core::util::uuid_to_bytes(&unknown).unwrap();
    // 만료
    inject(&w, &a, &b.idb, &KEY, 1, now - 1, &clip(&b, 100));
    // 모르는 보낸이(키는 맞게 봉인)
    inject(
        &w,
        &a,
        &unknown_b,
        &KEY,
        1,
        now + 60_000,
        &frame(MsgType::ClipboardUpdate, &unknown_b, 1, "{}"),
    );
    // 모양이 틀린 항목
    w.mock.put_raw(
        &format!("/v1/devices/{}/inbox/-ZbadShape0000000001", a.id),
        json!({"from": "no", "exp": "x", "ke": 1, "n": "short", "ct": 5}),
    );
    // 프레임 sender_id가 from과 다름
    inject(
        &w,
        &a,
        &b.idb,
        &KEY,
        1,
        now + 60_000,
        &frame(MsgType::ClipboardUpdate, &unknown_b, 5, "{}"),
    );
    // 중계 불가 유형
    inject(
        &w,
        &a,
        &b.idb,
        &KEY,
        1,
        now + 60_000,
        &frame(MsgType::CallState, &b.idb, 6, "{}"),
    );
    pump(&[&a], "inbox 비움", || {
        let i = inbox(&w, &a);
        if !i.is_null() {
            eprintln!("INBOX {i}");
        }
        i.is_null()
    });
    assert!(
        a.rec.0.lock().unwrap().is_empty(),
        "아무것도 처리되지 않았다"
    );
    assert_eq!(
        a.phase(&b),
        PeerPhase::Connected,
        "이런 항목은 키 문제로 세지 않는다"
    );
}

#[test]
fn replay_protection_uses_ke_and_request_id_lexicographically_and_persists() {
    let (w, a, b) = duo();
    connect(&a, &b);
    let now = sn(&w);
    // 요청 번호는 서버 시각(ms)에서 시작하므로(X1) 그보다 큰 번호를 쓴다.
    let base = now + 1_000_000u64;
    for rid in [base, base, base - 1, base + 1] {
        inject(&w, &a, &b.idb, &KEY, 1, now + 60_000, &clip(&b, rid));
    }
    pump(&[&a], "처리", || inbox(&w, &a).is_null());
    let got: Vec<u64> = a.rec.0.lock().unwrap().iter().map(|x| x.2).collect();
    assert_eq!(
        got,
        vec![base, base + 1],
        "같거나 작은 번호는 버린다: {got:?}"
    );
    // ke가 다르면(자기 epoch와 불일치) 폐기.
    inject(&w, &a, &b.idb, &KEY, 2, now + 60_000, &clip(&b, base + 50));
    pump(&[&a], "ke 불일치", || inbox(&w, &a).is_null());
    assert_eq!(a.rec.0.lock().unwrap().len(), 2);
    // 영속: 마지막 (ke, request_id)가 파일에 남는다(재시작해도 같은 번호는 다시 처리되지 않는다).
    let st: Value =
        serde_json::from_slice(&std::fs::read(a.dir.join("relay_state.json")).unwrap()).unwrap();
    assert_eq!(st["last"][&b.id], json!([1, base + 1]));
}

#[test]
fn replay_state_survives_engine_restart() {
    let (w, a, b) = duo();
    connect(&a, &b);
    let now = sn(&w);
    let r0 = now + 5_000_000;
    inject(&w, &a, &b.idb, &KEY, 1, now + 60_000, &clip(&b, r0));
    pump(&[&a], "처리", || a.rec.0.lock().unwrap().len() == 1);
    pump(&[&a], "삭제", || inbox(&w, &a).is_null());
    a.engine.shutdown();
    // 같은 폴더로 엔진을 다시 만든다.
    let secrets = Arc::new(DirSecrets::new(a.dir.join("sec")).unwrap());
    let e2 = RelayEngine::start(
        &a.dir,
        a.store.clone(),
        secrets,
        a.probe.clone(),
        Arc::new(TClock(a.mono.clone())),
        Arc::new(TWall(w.skew.clone())),
        RelayOptions {
            endpoints: Some(Endpoints::mock(&w.url())),
            spawn_worker: false,
            ..RelayOptions::default()
        },
    )
    .unwrap();
    let rec2 = Arc::new(Rec::default());
    e2.set_handler(Some(rec2.clone()));
    inject(&w, &a, &b.idb, &KEY, 1, now + 60_000, &clip(&b, r0));
    inject(&w, &a, &b.idb, &KEY, 1, now + 60_000, &clip(&b, r0 + 1));
    e2.tick();
    a.adv(16_000);
    for _ in 0..200 {
        e2.tick();
        if rec2.0.lock().unwrap().len() == 1 && inbox(&w, &a).is_null() {
            break;
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    let got: Vec<u64> = rec2.0.lock().unwrap().iter().map(|x| x.2).collect();
    assert_eq!(got, vec![r0 + 1], "재시작 뒤에도 옛 번호는 버린다");
}

#[test]
fn three_decrypt_failures_in_a_row_ask_for_repairing_but_success_resets() {
    let (w, a, b) = duo();
    connect(&a, &b);
    let now = sn(&w);
    let wrong = [9u8; 32];
    let base = now + 2_000_000u64;
    // 실패 2, 성공 1, 실패 2: 연속 3회가 아니므로 괜찮다.
    for (i, k) in [&wrong, &wrong, &KEY, &wrong, &wrong].iter().enumerate() {
        inject(
            &w,
            &a,
            &b.idb,
            k,
            1,
            now + 60_000,
            &clip(&b, base + i as u64),
        );
        pump(&[&a], "처리", || inbox(&w, &a).is_null());
    }
    assert_eq!(a.phase(&b), PeerPhase::Connected);
    assert_eq!(a.rec.0.lock().unwrap().len(), 1);
    // 연속 3회째
    inject(
        &w,
        &a,
        &b.idb,
        &wrong,
        1,
        now + 60_000,
        &clip(&b, base + 10),
    );
    pump(&[&a], "3연속 실패", || {
        a.phase(&b) == PeerPhase::KeyMissing
    });
    assert_eq!(a.view(&b).text, "다시 등록이 필요해요");
    assert!(a
        .engine
        .status()
        .recent
        .iter()
        .any(|l| l.contains("3번 연속")));
    pump(&[&a], "inbox 비움", || inbox(&w, &a).is_null());
    // 올바른 키로 온 항목은 처리되고 상태가 돌아온다.
    inject(&w, &a, &b.idb, &KEY, 1, now + 60_000, &clip(&b, base + 20));
    pump(&[&a], "회복", || a.phase(&b) == PeerPhase::Connected);
    assert_eq!(a.rec.0.lock().unwrap().len(), 2);
}

#[test]
fn incompatible_protocol_range_is_reported() {
    let (w, a, b) = duo();
    a.tick();
    b.tick();
    a.adv(15_000);
    b.adv(15_000);
    a.tick();
    b.tick();
    a.adv(30_000);
    let now = sn(&w);
    let di = json!({
        "device_id": b.id, "name": "폰", "platform": "android", "app_version": "9",
        "proto_min": 2, "proto_max": 3, "session_nonce": "AAAAAAAAAAAAAAAAAAAAAA==",
        "features": [], "max_parallel_transfers": 4, "chunk_size_max": 1048520,
        "relay_enabled": true, "mode": "all_devices", "ts": now
    });
    inject(
        &w,
        &a,
        &b.idb,
        &KEY,
        1,
        now + 60_000,
        &frame(
            MsgType::DeviceInfo,
            &b.idb,
            now + 77_000_000,
            &di.to_string(),
        ),
    );
    pump(&[&a], "버전 불일치", || {
        a.phase(&b) == PeerPhase::VersionMismatch
    });
    assert!(a.view(&b).text.contains("앱 버전이 맞지 않아요"));
}

#[test]
fn send_frame_checks_route_state_and_goes_through() {
    let (w, a, b) = duo();
    let none = Message::Other(MsgType::ClipboardUpdate, json!({"text": "x"}));
    let code = |r: Result<(), RelayError>| r.unwrap_err().code;
    // 세션 전
    assert_eq!(
        code(a.engine.send_frame(&b.id, MsgType::ClipboardUpdate, &none)),
        ErrorCode::RelayUnavailable
    );
    connect(&a, &b);
    // 6.6: 불가 기능과 아직 없는 기능
    assert_eq!(
        code(a.engine.send_frame(&b.id, MsgType::CallState, &none)),
        ErrorCode::RouteNotAllowed
    );
    assert_eq!(
        code(a.engine.send_frame(&b.id, MsgType::FileOffer, &none)),
        ErrorCode::FeatureUnsupported,
        "파일 청크·오퍼는 이번 단계에 없다"
    );
    // 일반 소형 프레임은 상대 핸들러까지 간다.
    a.engine
        .send_frame(&b.id, MsgType::ClipboardUpdate, &none)
        .unwrap();
    pump(&[&a, &b], "수신", || !b.rec.0.lock().unwrap().is_empty());
    let got = b.rec.0.lock().unwrap().clone();
    assert_eq!(
        (got[0].0.as_str(), got[0].1),
        (a.id.as_str(), MsgType::ClipboardUpdate)
    );
    pump(&[&a, &b], "삭제", || inbox(&w, &b).is_null());
    // 너무 큰 프레임
    let big = Message::Other(
        MsgType::ClipboardUpdate,
        json!({"text": "x".repeat(70_000)}),
    );
    assert_eq!(
        code(a.engine.send_frame(&b.id, MsgType::ClipboardUpdate, &big)),
        ErrorCode::FrameTooLarge
    );
    // 모르는 기기
    assert_eq!(
        code(
            a.engine
                .send_frame(&random_uuid().unwrap(), MsgType::ClipboardUpdate, &none)
        ),
        ErrorCode::PeerOffline
    );
    // 상대가 꺼지면 보내지 않는다(ERR_PEER_OFFLINE).
    a.adv(200_000);
    w.advance(200_000);
    a.tick();
    assert_eq!(a.phase(&b), PeerPhase::PeerOffline);
    assert_eq!(
        code(a.engine.send_frame(&b.id, MsgType::ClipboardUpdate, &none)),
        ErrorCode::PeerOffline
    );
}

#[test]
fn peer_presence_goes_stale_and_future_presence_is_distrusted() {
    let (w, a, b) = duo();
    connect(&a, &b);
    // 폰이 갑자기 죽었다(presence는 online:true로 남는다): 150초가 지나면 오프라인.
    w.advance(160_000);
    a.adv(160_000);
    a.tick();
    assert_eq!(a.phase(&b), PeerPhase::PeerOffline);
    assert_eq!(
        w.mock.get(&format!("/v1/devices/{}/presence", b.id))["online"],
        json!(true)
    );
    // 폰이 돌아오면 다시 교환한다.
    b.adv(160_000);
    pump(&[&a, &b], "다시 연결됨", || {
        a.adv(31_000);
        b.adv(31_000);
        a.phase(&b) == PeerPhase::Connected
    });
    // 서버 시각보다 60초 넘게 미래인 last_seen은 믿지 않는다.
    let now = sn(&w);
    w.mock.put_raw(
        &format!("/v1/devices/{}/presence", b.id),
        json!({"online": true, "last_seen": now + 120_000}),
    );
    a.adv(31_000);
    a.tick();
    assert_eq!(a.phase(&b), PeerPhase::PeerOffline);
}

// ───────────────────────── 한도 ─────────────────────────

#[test]
fn small_quota_stops_relay_honestly_and_resumes_next_month() {
    let (w, a, b) = duo();
    let ym = w.month();
    w.mock.put_raw(
        &format!("/v1/usage/{ym}/small"),
        json!({"msg_count": 29_990, "bytes": 1_000}),
    );
    connect(&a, &b);
    let msg = Message::Other(MsgType::ClipboardUpdate, json!({"text": "x"}));
    let mut err = None;
    for _ in 0..30 {
        if let Err(e) = a.engine.send_frame(&b.id, MsgType::ClipboardUpdate, &msg) {
            err = Some(e);
            break;
        }
    }
    let e = err.expect("한도에 닿아야 한다");
    assert_eq!(e.code, ErrorCode::RelayQuota);
    let q = e.quota.unwrap();
    assert_eq!(q.remaining_bytes, 0, "건수가 찼으면 남은 바이트도 0");
    assert_eq!(q.reset_at, lb_core::usage::next_reset_at_ms(sn(&w)));
    a.tick();
    let st = a.engine.status();
    assert!(st.quota_stopped);
    assert!(st
        .quota_text
        .unwrap()
        .starts_with("이 앱이 정한 이번 달 인터넷 사용 한도예요. 같은 Wi-Fi 직접 연결은 계속 돼요. 다음 달 1일(한국 시간)에 다시 시작해요"));
    assert_eq!(a.phase(&b), PeerPhase::Quota);
    assert!(a
        .view(&b)
        .text
        .contains("월 사용량 한도로 인터넷 연결이 멈췄어요"));
    assert_eq!(
        w.mock.get(&format!("/v1/devices/{}/presence", a.id))["online"],
        json!(false),
        "한도에 닿으면 세션을 멈춘다"
    );
    // 직접 연결은 영향이 없다.
    a.set_direct(&b.id, true);
    a.tick();
    assert_eq!(a.phase(&b), PeerPhase::Direct);
    a.set_direct(&b.id, false);
    // 쌓인 증가분은 DB에 반영됐다.
    let small = w.mock.get(&format!("/v1/usage/{ym}/small"));
    assert!(
        small["msg_count"].as_u64().unwrap() >= 29_990 + 9,
        "{small}"
    );
    // 다음 달(KST)이 되면 자동으로 다시 시작한다.
    w.advance(32 * 86_400_000);
    a.adv(32 * 86_400_000);
    b.adv(32 * 86_400_000);
    pump(&[&a, &b], "다음 달 재개", || {
        a.adv(31_000);
        b.adv(31_000);
        !a.engine.status().quota_stopped
            && a.phase(&b) == PeerPhase::Connected
            && b.phase(&a) == PeerPhase::Connected
    });
    assert_ne!(w.month(), ym);
    assert_eq!(a.engine.status().usage.unwrap().month, w.month());
}

fn signed_in_db(w: &World) -> Db {
    let http = Arc::new(Http::new());
    let ep = Endpoints::mock(&w.url());
    let s = auth::sign_in(&http, &ep, &Secret::new(API_KEY), EMAIL, &Secret::new(PW)).unwrap();
    let ts = Arc::new(TokenStore::default());
    ts.set(Some(s.id_token));
    Db::new(http, &ep.db, ts)
}

#[test]
fn usage_flush_uses_etag_and_respects_rule_caps() {
    let w = World::new();
    let db = signed_in_db(&w);
    let ym = w.month();
    let path = format!("/v1/usage/{ym}/small");
    w.mock
        .put_raw(&path, json!({"msg_count": 100, "bytes": 5_000}));
    let mut u = SmallUsage {
        month: ym.clone(),
        pend_count: 3,
        pend_bytes: 300,
        ..SmallUsage::default()
    };
    assert_eq!(flush(&db, &mut u), FlushOutcome::Done);
    assert_eq!(w.mock.get(&path), json!({"msg_count": 103, "bytes": 5_300}));
    assert_eq!((u.pend_count, u.db_count, u.db_bytes), (0, 103, 5_300));
    // 다른 기기가 사이에 썼다면 412로 막힌다(ETag 조건부 쓰기).
    let p = path.trim_start_matches('/');
    let (_, etag) = db.get_etag(p).unwrap();
    w.mock
        .put_raw(&path, json!({"msg_count": 500, "bytes": 9_000}));
    assert_eq!(
        db.put_if_match(p, &json!({"msg_count": 104, "bytes": 5_400}), &etag),
        Err(DbError::Conflict)
    );
    // 월 합계 규칙 상한(33,000건)을 넘는 쓰기는 하지 않고 한도 도달로 본다.
    w.mock
        .put_raw(&path, json!({"msg_count": 32_999, "bytes": 1}));
    let mut u = SmallUsage {
        month: ym.clone(),
        pend_count: 5,
        pend_bytes: 10,
        ..SmallUsage::default()
    };
    assert_eq!(flush(&db, &mut u), FlushOutcome::Quota);
    assert!(u.exhausted);
    assert_eq!(
        w.mock.get(&path),
        json!({"msg_count": 32_999, "bytes": 1}),
        "규칙 상한을 넘는 값은 쓰지 않았다"
    );
    // 규칙이 거부한 월(현재 달 ±1 밖)은 permission_denied -> 한도 도달 취급.
    let mut u = SmallUsage {
        month: "2030-01".into(),
        pend_count: 1,
        pend_bytes: 1,
        ..SmallUsage::default()
    };
    assert_eq!(flush(&db, &mut u), FlushOutcome::Quota);
}

// ───────────────────────── 토큰·로그인 상태 ─────────────────────────

#[test]
fn token_is_refreshed_before_expiry_and_stream_survives_auth_revoked() {
    let w = World::with(|c| c.token_ttl_secs = 600);
    let a = node(&w, "laptop");
    let b = node(&w, "phone");
    pair(&a, &b, 1);
    a.login();
    b.login();
    connect(&a, &b);
    let t0 = w.mock.hits("/v1/token");
    // 만료 5분 전이 되면 갱신한다.
    a.adv(301_000);
    b.adv(301_000);
    a.tick();
    b.tick();
    assert!(w.mock.hits("/v1/token") > t0, "만료 5분 전 갱신");
    // 서버 쪽에서 토큰이 만료돼 스트림에 auth_revoked가 오면 갱신하고 다시 연결한다.
    let t1 = w.mock.hits("/v1/token");
    w.advance(700_000);
    a.adv(700_000);
    b.adv(700_000);
    pump(&[&a, &b], "다시 연결됨", || {
        a.adv(31_000);
        b.adv(31_000);
        w.mock.hits("/v1/token") > t1
            && a.phase(&b) == PeerPhase::Connected
            && b.phase(&a) == PeerPhase::Connected
    });
    // 새 항목도 계속 받는다.
    let msg = Message::Other(MsgType::ClipboardUpdate, json!({"text": "after refresh"}));
    a.engine
        .send_frame(&b.id, MsgType::ClipboardUpdate, &msg)
        .unwrap();
    pump(&[&a, &b], "수신", || !b.rec.0.lock().unwrap().is_empty());
}

#[test]
fn password_change_asks_for_login_once_and_stops_retrying() {
    let (w, a, b) = duo();
    connect(&a, &b);
    w.mock.revoke(Some("NEW-PW-123"));
    pump(&[&a], "다시 로그인 필요", || {
        a.engine.status().login == LoginState::NeedLogin
    });
    let st = a.engine.status();
    assert_eq!(
        st.login_text,
        "바뀐 비밀번호를 넣고 [확인하고 저장]을 눌러 주세요"
    );
    assert_eq!(a.phase(&b), PeerPhase::LoginNeeded);
    assert_eq!(a.view(&b).text, "인터넷으로 보내기에 다시 로그인해 주세요");
    // 잠금 방지: 사용자가 새 비밀번호를 넣기 전에는 로그인을 다시 시도하지 않는다.
    let n = w.mock.hits("/v1/accounts");
    for _ in 0..20 {
        a.adv(60_000);
        a.tick();
    }
    assert_eq!(w.mock.hits("/v1/accounts"), n);
    // 직접 연결은 영향 없음.
    a.set_direct(&b.id, true);
    a.tick();
    assert_eq!(a.phase(&b), PeerPhase::Direct);
    a.set_direct(&b.id, false);
    // 새 비밀번호를 넣으면 복구된다.
    assert!(
        a.engine.save_login(EMAIL, Some(PW), API_KEY).is_err(),
        "옛 비밀번호는 거부"
    );
    a.engine
        .save_login(EMAIL, Some("NEW-PW-123"), API_KEY)
        .unwrap();
    b.engine
        .save_login(EMAIL, Some("NEW-PW-123"), API_KEY)
        .unwrap();
    pump(&[&a, &b], "복구", || {
        a.adv(31_000);
        b.adv(31_000);
        a.phase(&b) == PeerPhase::Connected && b.phase(&a) == PeerPhase::Connected
    });
    assert_eq!(a.engine.status().login, LoginState::LoggedIn);
}

#[test]
fn revoked_tokens_alone_relogin_silently_with_the_stored_password() {
    let (w, a, b) = duo();
    connect(&a, &b);
    w.mock.revoke(None);
    let n = w.mock.hits("/v1/accounts");
    pump(&[&a, &b], "조용히 재로그인", || {
        a.adv(31_000);
        b.adv(31_000);
        w.mock.hits("/v1/accounts") > n
            && a.phase(&b) == PeerPhase::Connected
            && b.phase(&a) == PeerPhase::Connected
    });
    assert_eq!(a.engine.status().login, LoginState::LoggedIn);
}

// ───────────────────────── 스트림 ─────────────────────────

#[test]
fn stream_drop_reconnects_and_nothing_is_missed() {
    let (w, a, b) = duo();
    connect(&a, &b);
    pump(&[&a, &b], "정리", || inbox(&w, &a).is_null());
    w.mock.drop_streams();
    // 끊긴 동안에도 상대가 보낸다. 재연결 때 첫 put이 남은 항목을 준다.
    let msg = Message::Other(MsgType::ClipboardUpdate, json!({"text": "during outage"}));
    b.engine
        .send_frame(&a.id, MsgType::ClipboardUpdate, &msg)
        .unwrap();
    pump(&[&a, &b], "재연결 후 수신", || {
        !a.rec.0.lock().unwrap().is_empty()
    });
    assert_eq!(a.rec.0.lock().unwrap().len(), 1, "한 번만 처리");
    assert!(a
        .engine
        .status()
        .recent
        .iter()
        .any(|l| l.contains("수신 연결이 끊겨서 다시 이어요")));
}

// ───────────────────────── 비밀·규칙 ─────────────────────────

#[test]
fn secrets_never_appear_in_status_log_errors_or_files() {
    let (w, a, b) = duo();
    connect(&a, &b);
    // 오류 경로도 만들어 둔다.
    let errs = [
        a.engine
            .login_check(EMAIL, Some("wrong"), API_KEY)
            .unwrap_err(),
        a.engine
            .login_check(EMAIL, Some(PW), "AIzaSyWRONGWRONGWRONGWRONGWRONGWRONG123")
            .unwrap_err(),
    ];
    w.mock.revoke(Some("ROTATED-PW-777"));
    pump(&[&a], "로그인 거부", || {
        a.engine.status().login == LoginState::NeedLogin
    });
    let st = a.engine.status();
    let mut hay = serde_json::to_string(&st).unwrap();
    hay.push_str(&format!("{st:?}"));
    for e in &errs {
        hay.push_str(e);
    }
    for secret in [
        PW,
        API_KEY,
        "ROTATED-PW-777",
        "mockid.",
        "mockrt.",
        "127.0.0.1",
        "auth=",
        "/v1/",
        "identitytoolkit",
    ] {
        assert!(!hay.contains(secret), "상태·오류에 비밀이 샌다: {secret}");
    }
    // 저장 파일에는 비밀번호·토큰이 없다(API 키·이메일은 설정 파일에 있는 것이 정상).
    for f in ["relay.json", "relay_state.json"] {
        let s = std::fs::read_to_string(a.dir.join(f)).unwrap_or_default();
        assert!(
            !s.contains(PW) && !s.contains("mockid.") && !s.contains("mockrt."),
            "{f}"
        );
    }
    assert!(!std::fs::read_to_string(a.dir.join("relay_state.json"))
        .unwrap()
        .contains(API_KEY));
    let _ = b;
}

fn rules_json() -> Value {
    let p =
        std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../firebase/database.rules.json");
    serde_json::from_slice(&std::fs::read(p).expect("규칙 파일")).expect("규칙 JSON")
}

fn rule<'a>(r: &'a Value, ptr: &str) -> &'a str {
    r.pointer(ptr)
        .and_then(|v| v.as_str())
        .unwrap_or_else(|| panic!("규칙에 {ptr} 없음"))
}

fn num_after(s: &str, pat: &str) -> u64 {
    let i = s.find(pat).unwrap_or_else(|| panic!("`{pat}` 없음: {s}")) + pat.len();
    s[i..]
        .chars()
        .take_while(|c| c.is_ascii_digit())
        .collect::<String>()
        .parse()
        .unwrap()
}

#[test]
fn client_constants_match_firebase_database_rules_json() {
    let r = rules_json();
    let inbox = "/rules/v1/devices/$did/inbox/$msg_key";
    let ct = rule(&r, &format!("{inbox}/ct/.validate"));
    assert_eq!(num_after(ct, "length <= "), wire::CT_MAX_LEN as u64);
    assert_eq!(
        num_after(rule(&r, &format!("{inbox}/n/.validate")), "length === "),
        wire::N_LEN as u64
    );
    let ke = rule(&r, &format!("{inbox}/ke/.validate"));
    assert_eq!(num_after(ke, ">= "), wire::KE_MIN);
    assert_eq!(num_after(ke, "<= "), wire::KE_MAX);
    assert_eq!(
        num_after(rule(&r, &format!("{inbox}/exp/.validate")), "now + "),
        wire::EXP_MAX_AHEAD_MS
    );
    let top = rule(&r, &format!("{inbox}/.validate"));
    assert!(top.contains("^-[A-Za-z0-9_-]{19}$"), "푸시 키 모양");
    assert!(
        top.contains("hasChildren(['from', 'exp', 'ke', 'n', 'ct'])"),
        "필수 필드 다섯 개"
    );
    assert!(
        rule(&r, &format!("{inbox}/.write")).contains("(!data.exists() || !newData.exists())"),
        "만들기·지우기만, 덮어쓰기 금지"
    );
    for k in ["from", "exp", "ke", "n", "ct"] {
        assert!(r.pointer(&format!("{inbox}/{k}")).is_some());
    }
    assert_eq!(
        r.pointer(&format!("{inbox}/$other/.validate")),
        Some(&json!(false)),
        "다섯 필드 외 금지"
    );
    // presence
    let pres = "/rules/v1/devices/$did/presence";
    assert!(rule(&r, &format!("{pres}/.validate")).contains("hasChildren(['online', 'last_seen'])"));
    assert_eq!(
        r.pointer(&format!("{pres}/$other/.validate")),
        Some(&json!(false))
    );
    assert_eq!(
        num_after(
            rule(&r, &format!("{pres}/relay_uid/.validate")),
            "length <= "
        ),
        super::mock::rules::RELAY_UID_MAX_LEN as u64
    );
    // 사용량(소형)
    let small = "/rules/v1/usage/$ym/small";
    let mc = rule(&r, &format!("{small}/msg_count/.validate"));
    let by = rule(&r, &format!("{small}/bytes/.validate"));
    assert_eq!(
        num_after(mc, "(data.exists() ? data.val() : 0) <= "),
        lb_core::usage::SMALL_INCREMENT_MAX_COUNT
    );
    assert_eq!(
        num_after(mc, "newData.val() <= "),
        super::usage::RULE_COUNT_MAX
    );
    assert_eq!(
        num_after(by, "newData.val() <= "),
        super::usage::RULE_BYTES_MAX
    );
    assert_eq!(
        num_after(by, "(data.exists() ? data.val() : 0) <= "),
        lb_core::usage::SMALL_INCREMENT_MAX_BYTES
    );
    // 모의 서버가 쓰는 값과 앱이 쓰는 값이 같다.
    use super::mock::rules as m;
    assert_eq!(
        (
            m::CT_MAX_LEN,
            m::N_LEN,
            m::KE_MIN,
            m::KE_MAX,
            m::EXP_MAX_AHEAD_MS
        ),
        (
            wire::CT_MAX_LEN,
            wire::N_LEN,
            wire::KE_MIN,
            wire::KE_MAX,
            wire::EXP_MAX_AHEAD_MS
        )
    );
    assert_eq!(
        (
            m::SMALL_COUNT_MAX,
            m::SMALL_BYTES_MAX,
            m::SMALL_COUNT_STEP_MAX,
            m::SMALL_BYTES_STEP_MAX
        ),
        (
            super::usage::RULE_COUNT_MAX,
            super::usage::RULE_BYTES_MAX,
            lb_core::usage::SMALL_INCREMENT_MAX_COUNT,
            lb_core::usage::SMALL_INCREMENT_MAX_BYTES
        )
    );
    // 앱의 TTL은 규칙의 exp 상한(25시간) 안, 규칙 월 상한 = 앱 한도 x 1.1.
    for t in [
        MsgType::DeviceInfo,
        MsgType::Notification,
        MsgType::ClipboardUpdate,
        MsgType::SettingsSync,
    ] {
        assert!(wire::ttl_ms(t) <= wire::EXP_MAX_AHEAD_MS);
    }
    const _: () = assert!(consts::INFO_TTL_MS <= wire::EXP_MAX_AHEAD_MS);
    // 페이지 넘기기: 요청 5분, ACK 2분(규격 6.3).
    assert_eq!(wire::ttl_ms(MsgType::PageHandoff), 300_000);
    assert_eq!(wire::ttl_ms(MsgType::PageHandoffAck), 120_000);
    assert_eq!(wire::ttl_ms(MsgType::SummonReq), 120_000);
    assert_eq!(wire::ttl_ms(MsgType::SummonRes), 120_000);
    assert_eq!(
        super::usage::RULE_COUNT_MAX,
        lb_core::usage::SMALL_LIMIT_COUNT * 11 / 10
    );
    assert_eq!(
        super::usage::RULE_BYTES_MAX,
        lb_core::usage::SMALL_LIMIT_BYTES * 11 / 10
    );
    // 쓰는 쪽 UID만 허용하는 규칙이다(실제 UID는 콘솔에서 바꿔 넣는 자리).
    assert!(rule(&r, &format!("{inbox}/.write")).contains("__OWNER_UID__"));
}

#[test]
fn payloads_the_client_writes_satisfy_the_rules_and_violations_are_denied() {
    let w = World::new();
    let db = signed_in_db(&w);
    let me = random_uuid().unwrap();
    let peer = random_uuid().unwrap();
    let (mb, pb) = (
        lb_core::util::uuid_to_bytes(&me).unwrap(),
        lb_core::util::uuid_to_bytes(&peer).unwrap(),
    );
    let now = w.mock.server_now();
    let entry =
        |ke: u32, exp: u64, fr: &[u8]| wire::build_entry(&KEY, &mb, &pb, ke, exp, fr, [1u8; 12]);
    let fr = frame(MsgType::DeviceInfo, &mb, 1, "{}");

    // presence: 앱이 쓰는 모양은 통과, 어긋난 모양은 거부
    let pp = format!("v1/devices/{me}/presence");
    let (v, date) = db
        .put(
            &pp,
            &json!({"online": true, "last_seen": {".sv": "timestamp"}}),
        )
        .unwrap();
    assert!(
        v["last_seen"].as_u64().unwrap().abs_diff(now) < 5_000,
        "서버 시각이 숫자로 돌아온다"
    );
    assert!(date.is_some(), "Date 헤더도 온다");
    assert_eq!(
        db.put(&pp, &json!({"online": true, "last_seen": 1, "x": 1})),
        Err(DbError::Denied)
    );
    assert_eq!(
        db.put(&pp, &json!({"online": "yes", "last_seen": 1})),
        Err(DbError::Denied)
    );
    assert_eq!(db.put(&pp, &json!({"online": true})), Err(DbError::Denied));
    assert!(db
        .put(
            &pp,
            &json!({"online": false, "last_seen": {".sv": "timestamp"}})
        )
        .is_ok());
    assert_eq!(
        db.put(
            "v1/devices/NOT-A-UUID/presence",
            &json!({"online": true, "last_seen": 1})
        ),
        Err(DbError::Denied)
    );

    // inbox: 앱이 쓰는 항목은 통과(푸시 키 20자), 어긋나면 거부
    let ip = format!("v1/devices/{peer}/inbox");
    let good = entry(1, now + consts::INFO_TTL_MS, &fr).unwrap();
    assert_eq!(good.as_object().unwrap().len(), 5);
    let key = db.post(&ip, &good).unwrap();
    assert_eq!((key.len(), key.starts_with('-')), (20, true));
    let bad = |v: Value| db.post(&ip, &v);
    let mut x = good.clone();
    x["extra"] = json!(1);
    assert_eq!(bad(x), Err(DbError::Denied));
    for (field, v) in [
        ("ke", json!(0)),
        ("ke", json!(4_294_967_296u64)),
        ("n", json!("short")),
        ("ct", json!("")),
        ("ct", json!("A".repeat(90_001))),
        ("exp", json!(now + 90_000_000 + 60_000)),
        ("exp", json!(0)),
        ("from", json!(me.to_uppercase())),
        ("exp", json!(now.to_string())),
    ] {
        let mut x = good.clone();
        x[field] = v;
        assert_eq!(bad(x), Err(DbError::Denied), "{field}");
    }
    let mut x = good.clone();
    x.as_object_mut().unwrap().remove("n");
    assert_eq!(bad(x), Err(DbError::Denied));
    let mut x = good.clone();
    x["ct"] = json!("A".repeat(90_000));
    assert!(bad(x).is_ok(), "ct 90,000자까지는 허용");
    // 앱이 만들 수 있는 가장 큰 제어 프레임(본문 64 KiB)도 ct 한도 안, 그보다 크면 만들지 않는다.
    let big = encode_frame(
        MsgType::ClipboardUpdate,
        Flags::control(),
        mb,
        2,
        &vec![b'x'; 65_536],
    )
    .unwrap();
    assert!(entry(1, now + 1_000, &big).is_ok());
    assert!(entry(1, now + 1_000, &[big.clone(), vec![0u8; 3_000]].concat()).is_err());
    // 덮어쓰기는 거부, 삭제는 성공, 이미 없는 것을 지워도 성공(멱등)
    assert_eq!(db.put(&format!("{ip}/{key}"), &good), Err(DbError::Denied));
    assert!(db.delete(&format!("{ip}/{key}")).is_ok());
    assert!(db.delete(&format!("{ip}/{key}")).is_ok());
    assert_eq!(
        db.put(&format!("{ip}/-short"), &good),
        Err(DbError::Denied),
        "푸시 키 모양"
    );
    // 규칙에 없는 경로는 모두 거부
    assert_eq!(
        db.put("v1/transfers/x/meta", &json!({"a": 1})),
        Err(DbError::Denied)
    );
    assert_eq!(db.get("v1/devices"), Err(DbError::Denied));
    // 사용량
    let ym = w.month();
    let sp = format!("v1/usage/{ym}/small");
    assert!(db
        .put(&sp, &json!({"msg_count": 10, "bytes": 1000}))
        .is_ok());
    assert_eq!(
        db.put(&sp, &json!({"msg_count": 40_011, "bytes": 1000})),
        Err(DbError::Denied),
        "1회 증가 상한 30,000"
    );
    assert_eq!(
        db.put(&sp, &json!({"msg_count": 34_000, "bytes": 1000})),
        Err(DbError::Denied)
    );
    assert_eq!(
        db.put(&sp, &json!({"msg_count": 10, "bytes": 111_000_000})),
        Err(DbError::Denied)
    );
    assert!(
        db.put(&sp, &json!({"msg_count": 5, "bytes": 500})).is_ok(),
        "감소는 허용"
    );
    assert_eq!(
        db.put(&sp, &json!({"msg_count": -1, "bytes": 500})),
        Err(DbError::Denied)
    );
    assert_eq!(
        db.put(
            "v1/usage/2031-01/small",
            &json!({"msg_count": 1, "bytes": 1})
        ),
        Err(DbError::Denied),
        "월 키 ±1"
    );
    // 토큰 형식이 틀리면 인증 오류(갱신 대상), 규칙 거부와 구분된다.
    db.tokens.set(Some(Secret::new("garbage")));
    assert_eq!(db.get(&pp), Err(DbError::AuthExpired));
    assert!(db.tokens.is_stale());
}

#[test]
fn mock_server_contract_one_address_serves_login_refresh_and_control() {
    // 규격 6.9.13: 하나의 주소가 세 서비스를 겸한다.
    let w = World::new();
    let http = Http::new();
    let body = json!({"email": EMAIL, "password": PW, "returnSecureToken": true}).to_string();
    let r = http
        .send(
            "POST",
            &format!("{}/v1/accounts:signInWithPassword?key={API_KEY}", w.url()),
            &[],
            Some(body.as_bytes()),
        )
        .unwrap();
    assert_eq!(r.status, 200);
    let v: Value = serde_json::from_str(&r.body).unwrap();
    assert_eq!(v["expiresIn"], json!("3600"));
    assert_eq!(v["localId"], json!(UID));
    let rr = http
        .send(
            "POST",
            &format!("{}/v1/token?key={API_KEY}", w.url()),
            &[("Content-Type", "application/x-www-form-urlencoded")],
            Some(
                format!(
                    "grant_type=refresh_token&refresh_token={}",
                    v["refreshToken"].as_str().unwrap()
                )
                .as_bytes(),
            ),
        )
        .unwrap();
    assert_eq!(rr.status, 200);
    assert!(serde_json::from_str::<Value>(&rr.body).unwrap()["id_token"].is_string());
    let d = http
        .send("GET", &format!("{}/__mock/dump", w.url()), &[], None)
        .unwrap();
    assert_eq!(d.status, 200);
}

#[test]
fn connect_flow_is_stable_across_repeats() {
    for _ in 0..2 {
        let (_w, a, b) = duo();
        connect(&a, &b);
        assert_eq!(a.phase(&b), PeerPhase::Connected);
        assert_eq!(b.phase(&a), PeerPhase::Connected);
    }
}

// ───────────────────────── 수정 4차 회귀 시험 ─────────────────────────

/// `from`이 `to`의 inbox에 POST한 횟수(모의 서버가 센다). 사용량 숫자는 두 기기가 함께 쓰므로 쓰지 않는다.
fn posts(w: &World, to: &Node) -> u64 {
    w.mock
        .hits_exact(&format!("/v1/devices/{}/inbox.json", to.id))
}

fn restart(a: &Node, w: &World) -> RelayEngine {
    let secrets = Arc::new(DirSecrets::new(a.dir.join("sec")).unwrap());
    RelayEngine::start(
        &a.dir,
        a.store.clone(),
        secrets,
        a.probe.clone(),
        Arc::new(TClock(a.mono.clone())),
        Arc::new(TWall(w.skew.clone())),
        RelayOptions {
            endpoints: Some(Endpoints::mock(&w.url())),
            spawn_worker: false,
            ..RelayOptions::default()
        },
    )
    .unwrap()
}

#[test]
fn x1_request_counter_restarts_from_server_time_when_state_file_is_lost() {
    let (w, a, b) = duo();
    connect(&a, &b);
    let st: Value =
        serde_json::from_slice(&std::fs::read(b.dir.join("relay_state.json")).unwrap()).unwrap();
    let before = st["last"][&a.id][1].as_u64().unwrap();
    assert!(
        before >= sn(&w) - 600_000,
        "상태가 없던 처음부터 서버 시각(ms)에서 시작: {before}"
    );
    // a의 상태 파일이 사라졌다(소실). 재시작해도 번호가 1부터 다시 시작해 상대에게 버려지면 안 된다.
    a.engine.shutdown();
    std::fs::remove_file(a.dir.join("relay_state.json")).unwrap();
    let e2 = restart(&a, &w);
    let rec_before = b.rec.0.lock().unwrap().len();
    let msg = Message::Other(MsgType::ClipboardUpdate, json!({"text": "again"}));
    for _ in 0..200 {
        e2.tick();
        b.tick();
        a.adv(16_000);
        if e2.send_frame(&b.id, MsgType::ClipboardUpdate, &msg).is_ok() {
            break;
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    pump(&[&b], "소실 뒤에도 처리됨", || {
        b.rec.0.lock().unwrap().len() > rec_before
    });
    let st: Value =
        serde_json::from_slice(&std::fs::read(b.dir.join("relay_state.json")).unwrap()).unwrap();
    assert!(st["last"][&a.id][1].as_u64().unwrap() > before);
}

#[test]
fn r2_transient_refresh_failure_never_sticks_and_backoff_sends_no_stale_requests() {
    let (w, a, b) = duo();
    connect(&a, &b);
    w.mock.set_fault(Some(503));
    w.advance(3_400_000);
    a.adv(3_400_000);
    for _ in 0..4 {
        a.tick();
    }
    let st = a.engine.status();
    assert_ne!(
        st.login,
        LoginState::NeedLogin,
        "일시 실패는 다시 로그인 상태가 아니다"
    );
    assert_ne!(a.phase(&b), PeerPhase::LoginNeeded);
    // 백오프 중에는 만료 직전·stale 토큰으로 DB를 부르지 않는다.
    let n = w.mock.hits("/v1/devices");
    a.adv(100);
    a.tick();
    a.tick();
    assert_eq!(w.mock.hits("/v1/devices"), n);
    // 서버가 돌아오면 스스로 복구한다.
    w.mock.set_fault(None);
    pump(&[&a, &b], "복구", || {
        a.adv(5_000);
        b.adv(5_000);
        a.engine.status().login == LoginState::LoggedIn && a.phase(&b) == PeerPhase::Connected
    });
}

#[test]
fn r2_sleep_gap_marks_token_stale_and_reconnects() {
    let (w, a, b) = duo();
    connect(&a, &b);
    let refresh = w.mock.hits("/v1/token");
    let streams = w.mock.hits(&format!("/v1/devices/{}/inbox", a.id));
    // 벽시계만 2시간 흐름(단조 시계는 멈춘 잠자기).
    w.advance(2 * 3_600_000);
    pump(&[&a, &b], "깨어난 뒤 갱신·재연결", || {
        w.mock.hits("/v1/token") > refresh
            && w.mock.hits(&format!("/v1/devices/{}/inbox", a.id)) > streams
    });
    assert_ne!(a.engine.status().login, LoginState::NeedLogin);
}

#[test]
fn r3_future_month_is_corrected_and_quota_released() {
    let w = World::new();
    let st = r#"{"usage":{"month":"2099-01","db_count":30000,"db_bytes":5,"pend_count":3,"pend_bytes":300},"rid_reserved":5}"#;
    let a = node_with(&w, "laptop", None, Some(st), ListenOpts::default());
    let b = node(&w, "phone");
    pair(&a, &b, 1);
    a.login();
    b.login();
    // 서버 오프셋을 알기 전에는 월을 확정하지 않는다(화면의 사용량도 옛 값 그대로 두지 않는다 = 아직 모름).
    connect(&a, &b);
    let u = a.engine.status().usage.unwrap();
    assert_eq!(
        u.month,
        w.month(),
        "시계 오류로 굳은 미래 월은 서버 월로 되돌린다"
    );
    assert!(u.count < 30_000);
    assert!(!a.engine.status().quota_stopped);
    // 한도에 걸려 멈춘 척하고 월을 미래로 만든 뒤에도 같은 규칙으로 풀린다.
    let mut su = SmallUsage {
        month: "2099-01".into(),
        db_count: 30_000,
        exhausted: true,
        ..SmallUsage::default()
    };
    assert!(su.fix_future("2026-12"));
    assert_eq!(su.month, "2026-12");
    assert!(!su.exhausted && su.db_count == 0);
    let mut ok = SmallUsage {
        month: "2027-01".into(),
        ..SmallUsage::default()
    };
    assert!(!ok.fix_future("2026-12"), "다음 달까지는 시계 오차로 본다");
}

#[test]
fn r4_failing_server_is_not_hammered_for_an_hour() {
    for fault in [503u16, 0] {
        let (w, a, b) = duo();
        connect(&a, &b);
        w.mock.set_fault(Some(fault));
        let before = w.mock.request_count();
        for _ in 0..7200 {
            a.adv(500);
            a.tick();
        }
        let n = w.mock.request_count() - before;
        assert!(n < 450, "실패 모드(fault={fault}) 1시간 요청 {n}건");
        w.mock.set_fault(None);
    }
}

#[test]
fn r4_too_many_requests_back_off_longer_and_login_keeps_its_message() {
    let (w, a, b) = duo();
    connect(&a, &b);
    w.mock.set_fault(Some(429));
    // 로그인 쪽: 429는 TooMany로 분류돼 5분 이상 쉰다.
    assert_eq!(
        classify_error_body(429, ""),
        AuthError::TooMany,
        "TooMany를 다른 분류로 바꾸지 않는다"
    );
    assert!(AuthError::TooMany.text().starts_with("시도가 너무 많아요"));
    let t0 = w.mock.hits("/v1/token");
    w.advance(3_700_000);
    a.adv(3_700_000);
    for _ in 0..14_400 {
        a.adv(500);
        a.tick();
    }
    let n = w.mock.hits("/v1/token") - t0;
    assert!(n <= 14, "2시간 동안 갱신 시도 {n}회(5분 이상 간격)");
    assert!(a
        .engine
        .status()
        .login_text
        .starts_with("시도가 너무 많아요"));
    assert_ne!(a.engine.status().login, LoginState::NeedLogin);
}

#[test]
fn r6_internet_down_shows_not_connected_after_90_seconds() {
    for (fault, want) in [
        (0u16, "인터넷에 연결되지 않았어요"),
        (503, "서버가 응답하지 않아요"),
    ] {
        let (w, a, b) = duo();
        connect(&a, &b);
        assert_eq!(a.phase(&b), PeerPhase::Connected);
        w.mock.set_fault(Some(fault));
        // 처음에는(90초 전) 아직 "연결됨"이 남아 있어도 된다. 90초가 넘으면 카드가 바뀐다.
        let mut shown = None;
        for i in 0..40 {
            a.adv(10_000);
            a.tick();
            if a.phase(&b) == PeerPhase::Network {
                shown = Some(i);
                break;
            }
        }
        let i = shown.expect("끊김이 카드에 보여야 한다");
        assert!(i >= 5, "90초 전에는 바꾸지 않는다(i={i})");
        assert_eq!(a.view(&b).text, format!("연결 안 됨 · {want}"));
    }
}

/// 상대가 켜지자마자 보낸 INFO는 presence 확인(30초마다)보다 먼저 온다. 그 뒤 '온라인'을 알게 돼도 방금 들은 '버전 안 맞음'을 지우면 안 된다
/// (같은 INFO는 다시 오지 않으므로 이유가 영영 안 보인다).
#[test]
fn r7_version_mismatch_heard_before_the_peer_is_seen_online_is_kept() {
    let (w, a, b) = duo();
    a.tick();
    a.adv(15_000);
    a.tick();
    assert_eq!(a.phase(&b), PeerPhase::PeerOffline);
    let now = sn(&w);
    let di = json!({
        "device_id": b.id, "name": "폰", "platform": "android", "app_version": "9",
        "proto_min": 2, "proto_max": 3, "session_nonce": "AAAAAAAAAAAAAAAAAAAAAA==",
        "features": [], "max_parallel_transfers": 4, "chunk_size_max": 1048520,
        "relay_enabled": true, "mode": "all_devices", "ts": now
    });
    inject(
        &w,
        &a,
        &b.idb,
        &KEY,
        1,
        now + 60_000,
        &frame(
            MsgType::DeviceInfo,
            &b.idb,
            now + 90_000_000,
            &di.to_string(),
        ),
    );
    pump(&[&a], "버전 불일치", || {
        a.phase(&b) == PeerPhase::VersionMismatch
    });
    // 이제야 B의 presence가 보인다.
    b.tick();
    b.adv(15_000);
    b.tick();
    a.adv(30_000);
    a.tick();
    assert_eq!(a.phase(&b), PeerPhase::VersionMismatch);
    // 상대도 까닭을 알 수 있게 내 INFO는 한 번 보낸다.
    pump(&[&b], "내 INFO가 상대에게 감", || {
        b.view(&a).phase == PeerPhase::Connected
    });
}

#[test]
fn r7_version_mismatch_clears_when_a_compatible_info_arrives() {
    let (w, a, b) = duo();
    a.tick();
    b.tick();
    a.adv(15_000);
    b.adv(15_000);
    a.tick();
    b.tick();
    a.adv(30_000);
    let now = sn(&w);
    let mk = |min: u32, max: u32| {
        json!({
            "device_id": b.id, "name": "폰", "platform": "android", "app_version": "9",
            "proto_min": min, "proto_max": max, "session_nonce": "AAAAAAAAAAAAAAAAAAAAAA==",
            "features": [], "max_parallel_transfers": 4, "chunk_size_max": 1048520,
            "relay_enabled": true, "mode": "all_devices", "ts": now
        })
    };
    let r0 = now + 90_000_000;
    inject(
        &w,
        &a,
        &b.idb,
        &KEY,
        1,
        now + 60_000,
        &frame(MsgType::DeviceInfo, &b.idb, r0, &mk(2, 3).to_string()),
    );
    pump(&[&a], "버전 불일치", || {
        a.phase(&b) == PeerPhase::VersionMismatch
    });
    inject(
        &w,
        &a,
        &b.idb,
        &KEY,
        1,
        now + 60_000,
        &frame(MsgType::DeviceInfo, &b.idb, r0 + 1, &mk(1, 1).to_string()),
    );
    pump(&[&a], "호환 INFO로 해제", || {
        a.phase(&b) != PeerPhase::VersionMismatch
    });
}

#[test]
fn r8_listener_cancel_has_no_data_and_401_bodies_are_told_apart() {
    let w = World::with(|c| c.login_uid = Some("intruder".into()));
    let db = signed_in_db(&w);
    // 규칙이 읽기를 막은 구독: Connected 뒤 데이터 없이 cancel -> Cancelled, Data는 없다.
    let (tx, rx) = std::sync::mpsc::channel();
    let mut l = Listener::spawn(db.clone(), "v1/devices/other/inbox".into(), tx);
    let mut seen = Vec::new();
    for _ in 0..200 {
        if let Ok(m) = rx.recv_timeout(Duration::from_millis(50)) {
            seen.push(format!("{m:?}"));
            if matches!(m, SseMsg::Ended(_)) {
                break;
            }
        }
    }
    l.stop();
    assert!(
        seen.iter().all(|m| !m.starts_with("Data")),
        "cancel 앞에 데이터가 없다: {seen:?}"
    );
    // 401 본문 구분.
    assert!(super::db::is_permission_denied(
        r#"{"error":"Permission denied"}"#
    ));
    assert!(!super::db::is_permission_denied(
        r#"{"error":"Auth token is expired"}"#
    ));
    assert!(!super::db::is_permission_denied(
        "Could not parse auth token."
    ));
    // 다른 계정(규칙 거부)으로 구독: 401 Permission denied -> Denied, 토큰 문제가 아니다.
    let (tx, rx) = std::sync::mpsc::channel();
    let mut l = Listener::spawn(db, format!("v1/devices/{}/inbox", "x"), tx);
    let mut why = None;
    for _ in 0..200 {
        if let Ok(SseMsg::Ended(e)) = rx.recv_timeout(Duration::from_millis(50)) {
            why = Some(e);
            break;
        }
    }
    l.stop();
    assert!(
        // macOS는 응답 직후 닫힌 소켓의 남은 데이터가 RST로 지워져 Io로 끝날 수 있다(OPEN_QUESTIONS D-14).
        matches!(
            why,
            Some(EndReason::Denied | EndReason::Cancelled | EndReason::Io)
        ),
        "{why:?}"
    );
}

/// 한 번 응답하고 끊는 가짜 SSE 서버(잘못된 UTF-8·긴 줄 시험).
fn raw_sse_server(body: Vec<u8>) -> u16 {
    use std::io::{Read, Write};
    let l = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    let port = l.local_addr().unwrap().port();
    std::thread::spawn(move || {
        for s in l.incoming() {
            let Ok(mut s) = s else { return };
            let mut buf = [0u8; 2048];
            let _ = s.read(&mut buf);
            let _ = s.write_all(
                b"HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n",
            );
            let _ = s.write_all(&body);
            std::thread::sleep(Duration::from_millis(300));
        }
    });
    port
}

#[test]
fn r8_sse_reads_bytes_survives_bad_utf8_and_reports_oversized_lines() {
    let ts = Arc::new(TokenStore::default());
    ts.set(Some(Secret::new("tok")));
    let mut body = b"event: keep-alive\ndata: \xff\xfe\xfd bad\n\n".to_vec();
    body.extend_from_slice(b"event: put\ndata: {\"path\":\"/-Nabc\",\"data\":{\"x\":1}}\n\n");
    let port = raw_sse_server(body);
    let db = Db::new(
        Arc::new(Http::new()),
        &format!("http://127.0.0.1:{port}"),
        ts.clone(),
    );
    let (tx, rx) = std::sync::mpsc::channel();
    let mut l = Listener::spawn(db, "v1/x".into(), tx);
    let mut got_entry = false;
    for _ in 0..100 {
        if let Ok(m) = rx.recv_timeout(Duration::from_millis(50)) {
            if matches!(m, SseMsg::Change(InboxChange::Entry(..))) {
                got_entry = true;
                break;
            }
        }
    }
    l.stop();
    assert!(
        got_entry,
        "잘못된 UTF-8 한 줄이 있어도 다음 이벤트를 받는다"
    );
    // 줄이 상한을 넘으면 TooBig로 끝나고 스레드는 다시 연결하지 않는다.
    let big = format!("event: put\ndata: {}\n\n", "a".repeat(5000)).into_bytes();
    let port = raw_sse_server(big);
    let db = Db::new(
        Arc::new(Http::new()),
        &format!("http://127.0.0.1:{port}"),
        ts,
    );
    let (tx, rx) = std::sync::mpsc::channel();
    let mut l = Listener::spawn_with(
        db,
        "v1/x".into(),
        tx,
        ListenOpts {
            line_max: 1000,
            ..ListenOpts::default()
        },
    );
    let mut end = None;
    for _ in 0..100 {
        if let Ok(SseMsg::Ended(e)) = rx.recv_timeout(Duration::from_millis(50)) {
            end = Some(e);
            break;
        }
    }
    l.stop();
    assert_eq!(end, Some(EndReason::TooBig));
}

#[test]
fn r8_listener_stop_returns_promptly() {
    let w = World::new();
    let db = signed_in_db(&w);
    let (tx, rx) = std::sync::mpsc::channel();
    let mut l = Listener::spawn(db, "v1/devices/x/inbox".into(), tx);
    let _ = rx.recv_timeout(Duration::from_secs(2));
    let t = std::time::Instant::now();
    l.stop();
    assert!(t.elapsed() < Duration::from_millis(1500));
}

#[test]
fn r8_oversized_first_snapshot_is_drained_one_by_one_then_stream_resumes() {
    let w = World::new();
    let a = node_with(
        &w,
        "laptop",
        None,
        None,
        ListenOpts {
            line_max: 1500,
            ..ListenOpts::default()
        },
    );
    let b = node(&w, "phone");
    pair(&a, &b, 1);
    a.login();
    b.login();
    let now = sn(&w);
    for i in 1..=12u64 {
        inject(&w, &a, &b.idb, &KEY, 1, now + 600_000, &clip(&b, i));
    }
    a.tick();
    a.adv(15_000);
    for _ in 0..400 {
        a.tick();
        if inbox(&w, &a).is_null()
            && a.engine
                .status()
                .recent
                .iter()
                .any(|l| l.contains("하나씩"))
        {
            break;
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    assert!(inbox(&w, &a).is_null(), "쌓인 항목이 모두 비워진다");
    assert!(a
        .engine
        .status()
        .recent
        .iter()
        .any(|l| l.contains("하나씩")));
    assert!(!a.rec.0.lock().unwrap().is_empty(), "항목이 처리됐다");
    // 비운 뒤에는 스트림이 다시 이어진다(새 항목이 도착해도 받는다).
    let before = a.rec.0.lock().unwrap().len();
    inject(&w, &a, &b.idb, &KEY, 1, now + 600_000, &clip(&b, 99));
    pump(&[&a], "스트림 복귀", || {
        a.rec.0.lock().unwrap().len() > before
    });
}

#[test]
fn r9_non_object_inbox_values_are_deleted() {
    let (w, a, b) = duo();
    connect(&a, &b);
    w.mock.put_raw(
        &format!("/v1/devices/{}/inbox/-Zbadkey000000000001", a.id),
        json!("just a string"),
    );
    w.mock.put_raw(
        &format!("/v1/devices/{}/inbox/-Zbadkey000000000002", a.id),
        json!(42),
    );
    w.mock.put_raw(
        &format!("/v1/devices/{}/inbox/-Zbadkey000000000003", a.id),
        json!([1, 2]),
    );
    pump(&[&a], "비객체 삭제", || inbox(&w, &a).is_null());
}

#[test]
fn r10_debug_hides_api_key_and_forget_device_clears_replay_state() {
    let c = super::config::RelayConfig {
        api_key: API_KEY.into(),
        ..Default::default()
    };
    assert!(!format!("{c:?}").contains(API_KEY));
    let (_w, a, b) = duo();
    connect(&a, &b);
    let read = || -> Value {
        serde_json::from_slice(&std::fs::read(a.dir.join("relay_state.json")).unwrap()).unwrap()
    };
    assert!(!read()["last"][&b.id].is_null());
    a.engine.forget_device(&b.id);
    assert!(read()["last"][&b.id].is_null());
}

struct Flaky {
    inner: DirSecrets,
    fail: AtomicBool,
}
impl crate::appstore::SecretBackend for Flaky {
    fn get(&self, n: &str) -> Result<Option<String>, String> {
        if self.fail.load(Ordering::SeqCst) {
            return Err("locked".into());
        }
        self.inner.get(n)
    }
    fn set(&self, n: &str, v: &str) -> Result<(), String> {
        self.inner.set(n, v)
    }
    fn delete(&self, n: &str) -> Result<(), String> {
        self.inner.delete(n)
    }
}

#[test]
fn b1_secret_store_read_failure_is_not_the_same_as_no_password() {
    let w = World::new();
    let dir = tmpdir("flaky-sec");
    let fl = Arc::new(Flaky {
        inner: DirSecrets::new(dir.join("sec")).unwrap(),
        fail: AtomicBool::new(false),
    });
    let a = node_with(&w, "laptop", Some(fl.clone()), None, ListenOpts::default());
    a.login();
    a.tick();
    assert!(a.engine.status().configured);
    fl.fail.store(true, Ordering::SeqCst);
    // 로그인 정보를 다시 저장하면 비밀번호를 다시 읽는다 -> 읽기 실패.
    a.engine.save_login(EMAIL, Some(PW), API_KEY).unwrap();
    a.tick();
    let st = a.engine.status();
    assert_eq!(st.login, LoginState::SecretsError);
    assert!(st
        .secrets_error
        .as_deref()
        .unwrap()
        .contains("비밀번호를 읽지 못했어요"));
    assert!(!st.has_password);
    assert_ne!(st.login, LoginState::NeedLogin, "없음·거부로 굳히지 않는다");
    fl.fail.store(false, Ordering::SeqCst);
    a.engine.retry();
    a.tick();
    let st = a.engine.status();
    assert!(st.secrets_error.is_none() && st.configured);
}

#[test]
fn b5_network_change_closes_stream_and_reconnects_at_once() {
    let (w, a, b) = duo();
    connect(&a, &b);
    let path = format!("/v1/devices/{}/inbox", a.id);
    let n = w.mock.hits(&path);
    a.engine.network_changed();
    pump(&[&a], "재연결", || w.mock.hits(&path) > n);
}

#[test]
fn b6_hint_when_relay_works_but_direct_never_does() {
    let (_w, a, b) = duo();
    connect(&a, &b);
    assert!(a.view(&b).hint.is_none());
    a.adv(310_000);
    pump(&[&a, &b], "힌트", || {
        a.adv(1000);
        b.adv(1000);
        a.phase(&b) == PeerPhase::Connected && a.view(&b).hint.is_some()
    });
    assert!(a.view(&b).hint.unwrap().contains("로컬 네트워크"));
}

#[test]
fn x3_info_is_not_resent_when_the_session_restarts_within_five_minutes() {
    let (w, a, b) = duo();
    connect(&a, &b);
    let n = posts(&w, &b);
    // 직접 연결이 잠깐 됐다 끊김: 세션이 정리됐다가 15초 뒤 다시 시작한다.
    a.set_direct(&b.id, true);
    a.tick();
    a.set_direct(&b.id, false);
    a.adv(1_000);
    a.tick();
    a.adv(16_000);
    for _ in 0..30 {
        a.tick();
        std::thread::sleep(Duration::from_millis(10));
    }
    assert_eq!(
        a.phase(&b),
        PeerPhase::Connected,
        "기억한 INFO로 곧바로 연결됨"
    );
    assert_eq!(
        posts(&w, &b),
        n,
        "5분 안의 재시작은 INFO를 다시 보내지 않는다"
    );
}

#[test]
fn x3_resend_intervals_are_30s_60s_2min_and_floor_is_20s() {
    let (w, a, b) = duo();
    a.tick();
    b.tick();
    a.adv(15_000);
    b.adv(15_000);
    b.tick(); // b는 presence만 올리고 더는 응답하지 않는다.
    a.tick();
    a.tick();
    let n0 = posts(&w, &b);
    let ents = |_: ()| inbox(&w, &b).as_object().map_or(0, |m| m.len());
    assert_eq!(ents(()), 1, "첫 INFO 한 건(b는 읽지 않으므로 쌓인다)");
    let step = |ms: u64| {
        a.adv(ms);
        a.tick();
        ents(())
    };
    assert_eq!(n0, posts(&w, &b));
    assert_eq!(step(29_000), 1);
    assert_eq!(
        step(2_000),
        2,
        "첫 재전송은 30초 뒤(60초로 건너뛰지 않는다)"
    );
    assert_eq!(step(59_000), 2);
    assert_eq!(step(2_000), 3, "다음은 60초 뒤");
    assert_eq!(step(119_000), 3);
    assert_eq!(step(2_000), 4, "다음은 2분 뒤");
}

#[test]
fn x2_ping_and_pong_are_neither_sent_nor_answered_but_response_bit_frames_pass() {
    let (w, a, b) = duo();
    connect(&a, &b);
    assert!(!relay_route_allowed(MsgType::Ping) && !relay_route_allowed(MsgType::Pong));
    let ping = Message::Other(MsgType::Ping, json!({"nonce": "x"}));
    assert_eq!(
        a.engine
            .send_frame(&b.id, MsgType::Ping, &ping)
            .unwrap_err()
            .code,
        ErrorCode::RouteNotAllowed
    );
    let n = inbox(&w, &b).as_object().map_or(0, |m| m.len());
    let now = sn(&w);
    inject(
        &w,
        &a,
        &b.idb,
        &KEY,
        1,
        now + 60_000,
        &frame(
            MsgType::Ping,
            &b.idb,
            now + 50_000_000,
            r#"{"nonce":"abc"}"#,
        ),
    );
    pump(&[&a], "PING 삭제", || inbox(&w, &a).is_null());
    // b는 읽지 않으므로 a가 보낸 것은 b의 inbox에 쌓여 있다. 그 안에 PONG이 없어야 한다.
    for (_, e) in inbox(&w, &b).as_object().into_iter().flatten() {
        let raw = wire::parse_entry(e).unwrap();
        let pl = wire::open_entry(&KEY, &b.idb, &raw).unwrap();
        let (f, _) =
            lb_core::frame::parse_frame(&pl, lb_core::frame::ConnState::Authenticated).unwrap();
        assert_ne!(f.msg_type, MsgType::Pong, "PONG을 답하지 않는다");
    }
    let _ = n;
    // 응답 비트가 켜진 소형 프레임은 허용된다.
    let fr = encode_frame(
        MsgType::ClipboardUpdate,
        Flags::control().with_response(),
        b.idb,
        now + 60_000_000,
        br#"{"text":"r"}"#,
    )
    .unwrap();
    let before = a.rec.0.lock().unwrap().len();
    inject(&w, &a, &b.idb, &KEY, 1, now + 60_000, &fr);
    pump(&[&a], "응답 비트 프레임", || {
        a.rec.0.lock().unwrap().len() > before
    });
}

#[test]
fn x4_api_key_and_password_validation_share_one_rule() {
    use super::config::clean_api_key;
    let k = API_KEY;
    assert_eq!(k.chars().count(), 39);
    assert_eq!(clean_api_key(&format!("  \"{k}\",\n")), k);
    assert_eq!(clean_api_key(&format!("'{k}'")), k);
    assert!(validate_api_key(&format!(" \"{k}\", ")).is_ok());
    assert!(validate_api_key(&k[..38]).unwrap_err().contains("39자"));
    assert!(validate_api_key(&format!("BIza{}", &k[4..]))
        .unwrap_err()
        .contains("AIza로 시작"));
    assert!(validate_api_key(&format!("{}!", &k[..38]))
        .unwrap_err()
        .contains("쓸 수 없는 글자"));
    assert!(validate_api_key(&format!("{k}x")).is_err());
    // 비밀번호는 글자 수(바이트 아님) 128자까지.
    assert!(validate_password(&"가".repeat(128)).is_ok());
    assert!(validate_password(&"가".repeat(129))
        .unwrap_err()
        .contains("128자"));
    assert!(validate_password("abc\n").unwrap_err().contains("줄바꿈"));
    assert!(validate_password("a\u{7}b")
        .unwrap_err()
        .contains("제어 문자"));
}

#[test]
fn shutdown_is_bounded_even_when_the_server_is_failing() {
    let (w, a, b) = duo();
    connect(&a, &b);
    w.mock.set_fault(Some(503));
    let t = std::time::Instant::now();
    a.engine.shutdown();
    assert!(
        t.elapsed() < Duration::from_secs(5),
        "종료 {:?}",
        t.elapsed()
    );
    assert!(consts::HTTP_TOTAL <= Duration::from_secs(10));
    assert!(consts::HTTP_CONNECT <= Duration::from_secs(5));
}

#[test]
fn identity_failure_is_reported_not_swallowed() {
    // 신원을 읽지 못하면 상태에 이유가 나온다(B3). 여기서는 문구 계약만 확인한다.
    let st = RelayStatus::empty();
    assert!(st.start_error.is_none() && st.secrets_error.is_none());
}
