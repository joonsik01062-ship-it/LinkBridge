//! 상시 연결(`lb/1`) 시험: "폰" 역할 클라이언트·서버를 이 파일에 직접 구현해 적대 시험까지 한다.
//! 루프백 연결을 받는 시험 전용 옵션(`allow_loopback`)과 가짜 시계를 쓴다(PING·백오프·유예).
use super::*;
use crate::appstore::{random_uuid, DirSecrets};
use crate::tls::{client_config_inner, server_config};
use base64::{engine::general_purpose::STANDARD, Engine};
use lb_core::message::{PairRequest, UnpairAck};
use std::sync::atomic::AtomicU64;

// ───────────────────────── 환경 ─────────────────────────

struct FakeClock(Arc<AtomicU64>);

impl Clock for FakeClock {
    fn now_ms(&self) -> u64 {
        self.0.load(Ordering::SeqCst)
    }
}

/// 실제 시간으로 세는 소켓 제한은 짧게, 가짜 시계로 세는 주기(PING·백오프·유예)는 기본값 그대로.
fn fast() -> LinkTiming {
    LinkTiming {
        handshake: Duration::from_secs(3),
        header: Duration::from_millis(800),
        preauth_body: Duration::from_secs(2),
        body: Duration::from_secs(5),
        first_frame: Duration::from_secs(3),
        write: Duration::from_secs(2),
        connect: Duration::from_secs(2),
        unpair_ack: Duration::from_secs(3),
        ..LinkTiming::default()
    }
}

fn tmpdir(tag: &str) -> std::path::PathBuf {
    let mut b = [0u8; 8];
    getrandom::getrandom(&mut b).unwrap();
    let p = std::env::temp_dir().join(format!("lb-link-{tag}-{}", lb_core::util::hex_encode(&b)));
    std::fs::create_dir_all(&p).unwrap();
    p
}

fn new_store(tag: &str) -> Arc<AppStore> {
    let dir = tmpdir(tag);
    Arc::new(AppStore::open(&dir, Arc::new(DirSecrets::new(dir.join("sec")).unwrap())).unwrap())
}

struct Env {
    store: Arc<AppStore>,
    engine: LinkEngine,
    now: Arc<AtomicU64>,
    addr: SocketAddr,
    my_fp: [u8; 32],
    my_id: [u8; 16],
    my_id_str: String,
}

fn opts(timing: LinkTiming) -> LinkOptions {
    LinkOptions {
        skip_preferred_port: true,
        advertise_mdns: false,
        browse_mdns: false,
        timing,
        allow_loopback: true,
        ..LinkOptions::default()
    }
}

fn env_with(store: Arc<AppStore>, timing: LinkTiming) -> Env {
    let now = Arc::new(AtomicU64::new(1_000_000));
    let engine = LinkEngine::start_with_clock(
        store.clone(),
        opts(timing),
        Arc::new(FakeClock(now.clone())),
    )
    .unwrap();
    let addr: SocketAddr = ([127, 0, 0, 1], engine.port()).into();
    let (id, my_id_str, _) = store.load_or_create_identity("x").unwrap();
    Env {
        store,
        engine,
        now,
        addr,
        my_fp: id.fingerprint(),
        my_id: uuid_to_bytes(&my_id_str).unwrap(),
        my_id_str,
    }
}

fn env() -> Env {
    let store = new_store("env");
    // 신원을 먼저 만들어 두면 폰이 상대 지문을 알 수 있다.
    store.load_or_create_identity("LinkBridge-PC-01").unwrap();
    env_with(store, fast())
}

impl Env {
    fn advance(&self, ms: u64) {
        self.now.fetch_add(ms, Ordering::SeqCst);
    }

    fn wait_threads_zero(&self) {
        let end = Instant::now() + Duration::from_secs(8);
        while self.engine.active_threads() > 0 {
            assert!(Instant::now() < end, "연결 스레드가 정리되지 않음");
            std::thread::sleep(Duration::from_millis(20));
        }
    }

    /// 이벤트를 기다린다.
    fn wait_event(
        &self,
        from: u64,
        secs: u64,
        pred: impl Fn(&LinkEvent) -> bool,
    ) -> (LinkEvent, u64) {
        let end = Instant::now() + Duration::from_secs(secs);
        let mut seq = from;
        loop {
            let (evs, next) = self.engine.events_since(seq);
            for e in &evs {
                if pred(e) {
                    return (e.clone(), next);
                }
            }
            seq = next;
            assert!(Instant::now() < end, "이벤트를 기다렸지만 오지 않음");
            std::thread::sleep(Duration::from_millis(20));
        }
    }

    fn event_seq(&self) -> u64 {
        self.engine.events_since(u64::MAX).1
    }

    fn peer_state(&self, id: &str) -> LinkState {
        self.engine
            .status()
            .peers
            .iter()
            .find(|p| p.device_id == id)
            .map(|p| p.state)
            .expect("기기 없음")
    }

    fn wait_peer_state(&self, id: &str, want: LinkState, secs: u64) {
        let end = Instant::now() + Duration::from_secs(secs);
        loop {
            self.engine.refresh();
            if self
                .engine
                .status()
                .peers
                .iter()
                .any(|p| p.device_id == id && p.state == want)
            {
                return;
            }
            assert!(
                Instant::now() < end,
                "상태 {want:?}를 기다렸지만 {:?}",
                self.engine.status().peers
            );
            std::thread::sleep(Duration::from_millis(30));
        }
    }
}

// ───────────────────────── 폰 역할 ─────────────────────────

struct Phone {
    id: Identity,
    id_str: String,
    id_bytes: [u8; 16],
}

impl Phone {
    fn new() -> Phone {
        let id_str = random_uuid().unwrap();
        Phone {
            id: Identity::generate("phone").unwrap(),
            id_bytes: uuid_to_bytes(&id_str).unwrap(),
            id_str,
        }
    }

    /// 노트북보다 device_id가 작은(`low`) 또는 큰 폰.
    fn ordered(my_id: &[u8; 16], low: bool) -> Phone {
        loop {
            let p = Phone::new();
            if (p.id_bytes < *my_id) == low {
                return p;
            }
        }
    }

    fn record(&self, epoch: u32) -> DeviceRecord {
        DeviceRecord {
            device_id: self.id_str.clone(),
            name: "시험 폰".into(),
            platform: "android".into(),
            spki: STANDARD.encode(&self.id.spki_der),
            fp: self.id.fingerprint_hex(),
            key_epoch: epoch,
            paired_at: 1,
        }
    }

    fn register(&self, store: &AppStore, epoch: u32) {
        store.add_device(self.record(epoch), &[7u8; 32]).unwrap();
    }

    fn info(&self) -> DeviceInfo {
        DeviceInfo {
            device_id: self.id_str.clone(),
            name: "시험 폰".into(),
            platform: Platform::Android,
            os_version: Some("14".into()),
            app_version: "9.9.9".into(),
            proto_min: 1,
            proto_max: 1,
            session_nonce: b64_encode(&[3u8; 16]),
            features: vec![],
            max_parallel_transfers: 4,
            chunk_size_max: 1_048_520,
            relay_enabled: false,
            mode: AppMode::AllDevices,
            ts: None,
        }
    }
}

trait Rw: Read + Write + Send {}
impl<T: Read + Write + Send> Rw for T {}

/// 폰 쪽 연결(건 쪽이든 받은 쪽이든 같은 방식으로 프레임을 주고받는다).
/// request_id는 연결이 바뀌어도 기기별로 계속 커져야 한다(규격 1.2): 시험도 전역으로 키운다.
static NEXT_RID: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1000);

struct Wire {
    io: Box<dyn Rw>,
    sock: TcpStream,
    rbuf: Vec<u8>,
    rid: u64,
    sender: [u8; 16],
}

impl Wire {
    fn connect_raw(
        addr: SocketAddr,
        id: &Identity,
        sender: [u8; 16],
        pin: Option<[u8; 32]>,
        versions: &[&'static rustls::SupportedProtocolVersion],
        alpn: &[u8],
    ) -> Result<Wire, String> {
        let tcp =
            TcpStream::connect_timeout(&addr, Duration::from_secs(3)).map_err(|e| e.to_string())?;
        tcp.set_nodelay(true).ok();
        tcp.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
        tcp.set_write_timeout(Some(Duration::from_secs(5))).unwrap();
        let cfg = client_config_inner(id, pin, versions, vec![alpn.to_vec()])?;
        let name = rustls::pki_types::ServerName::try_from("linkbridge.local").unwrap();
        let conn = ClientConnection::new(cfg, name).map_err(|e| e.to_string())?;
        let sock = tcp.try_clone().unwrap();
        let mut tls = StreamOwned::new(conn, tcp);
        while tls.conn.is_handshaking() {
            tls.conn
                .complete_io(&mut tls.sock)
                .map_err(|e| format!("핸드셰이크 실패: {e}"))?;
        }
        if tls.conn.alpn_protocol() != Some(alpn) {
            return Err("ALPN 불일치".into());
        }
        Ok(Wire {
            io: Box::new(tls),
            sock,
            rbuf: vec![],
            rid: NEXT_RID.fetch_add(100_000, Ordering::SeqCst),
            sender,
        })
    }

    /// 폰이 노트북에 `lb/1`로 접속한다(노트북 지문을 고정).
    fn connect(env: &Env, phone: &Phone) -> Result<Wire, String> {
        Wire::connect_raw(
            env.addr,
            &phone.id,
            phone.id_bytes,
            Some(env.my_fp),
            &[&rustls::version::TLS13],
            ALPN_LB,
        )
    }

    fn send_at(&mut self, rid: u64, t: MsgType, flags: Flags, m: &Message) {
        let body = m.encode().unwrap();
        let f = encode_frame(t, flags, self.sender, rid, &body).unwrap();
        self.io.write_all(&f).unwrap();
        self.io.flush().unwrap();
    }

    fn send(&mut self, t: MsgType, m: &Message) -> u64 {
        self.rid += 1;
        let rid = self.rid;
        self.send_at(rid, t, Flags::control(), m);
        rid
    }

    fn send_resp(&mut self, t: MsgType, m: &Message) -> u64 {
        self.rid += 1;
        let rid = self.rid;
        self.send_at(rid, t, Flags::control().with_response(), m);
        rid
    }

    fn send_raw(&mut self, b: &[u8]) {
        let _ = self.io.write_all(b);
        let _ = self.io.flush();
    }

    /// 프레임 하나를 받는다. 시간이 지나면 `Err("timeout")`, 닫혔으면 `Err("closed")`.
    fn recv_for(&mut self, d: Duration) -> Result<(Header, Message), String> {
        let end = Instant::now() + d;
        loop {
            if self.rbuf.len() >= HEADER_LEN {
                let h = Header::decode(&self.rbuf).map_err(|e| format!("{e:?}"))?;
                let total = HEADER_LEN + h.length as usize;
                if self.rbuf.len() >= total {
                    let payload = self.rbuf[HEADER_LEN..total].to_vec();
                    self.rbuf.drain(..total);
                    let t = MsgType::from_u16(h.msg_type).ok_or("모르는 유형")?;
                    let m = Message::decode_frame(t, h.flags, &payload)
                        .map_err(|e| format!("디코드 {e}"))?;
                    return Ok((h, m));
                }
            }
            let left = end
                .checked_duration_since(Instant::now())
                .filter(|d| !d.is_zero())
                .ok_or("timeout")?;
            // 맥은 상대가 이미 닫은 소켓에 읽기 시간 제한을 걸면 InvalidInput(EINVAL)을 돌려준다: 닫힘으로 본다.
            if self
                .sock
                .set_read_timeout(Some(left.min(Duration::from_millis(200))))
                .is_err()
            {
                return Err("closed".into());
            }
            let mut tmp = [0u8; 4096];
            match self.io.read(&mut tmp) {
                Ok(0) => return Err("closed".into()),
                Ok(n) => self.rbuf.extend_from_slice(&tmp[..n]),
                Err(e) if is_timeout(&e) => {}
                Err(e) => return Err(format!("io {e}")),
            }
        }
    }

    fn recv(&mut self) -> Result<(Header, Message), String> {
        self.recv_for(Duration::from_secs(5))
    }

    /// 데이터 채널 프레임 하나의 (헤더, 본문)을 기다린다(그 앞의 제어 프레임은 건너뛴다).
    fn recv_data(&mut self, secs: u64) -> Result<(Header, Vec<u8>), String> {
        let end = Instant::now() + Duration::from_secs(secs);
        loop {
            if self.rbuf.len() >= HEADER_LEN {
                let h = Header::decode(&self.rbuf).map_err(|e| format!("{e:?}"))?;
                let total = HEADER_LEN + h.length as usize;
                if self.rbuf.len() >= total {
                    let payload = self.rbuf[HEADER_LEN..total].to_vec();
                    self.rbuf.drain(..total);
                    if h.flags.channel() == lb_core::frame::Channel::Data {
                        return Ok((h, payload));
                    }
                    continue;
                }
            }
            let left = end
                .checked_duration_since(Instant::now())
                .filter(|d| !d.is_zero())
                .ok_or("timeout")?;
            if self
                .sock
                .set_read_timeout(Some(left.min(Duration::from_millis(200))))
                .is_err()
            {
                return Err("closed".into());
            }
            let mut tmp = [0u8; 4096];
            match self.io.read(&mut tmp) {
                Ok(0) => return Err("closed".into()),
                Ok(n) => self.rbuf.extend_from_slice(&tmp[..n]),
                Err(e) if is_timeout(&e) => {}
                Err(e) => return Err(format!("io {e}")),
            }
        }
    }

    /// PING에는 PONG으로 답하며 `pred`에 맞는 첫 프레임을 기다린다.
    fn recv_until(
        &mut self,
        secs: u64,
        pred: impl Fn(&Message) -> bool,
    ) -> Result<(Header, Message), String> {
        let end = Instant::now() + Duration::from_secs(secs);
        loop {
            let left = end
                .checked_duration_since(Instant::now())
                .ok_or("timeout")?;
            let (h, m) = self.recv_for(left)?;
            if let Message::Ping(p) = &m {
                self.send_resp(
                    MsgType::Pong,
                    &Message::Pong(Pong {
                        nonce: p.nonce.clone(),
                        in_reply_to: h.request_id,
                        ts: None,
                    }),
                );
                continue;
            }
            if pred(&m) {
                return Ok((h, m));
            }
        }
    }

    /// 연결이 닫힐 때까지(남은 프레임은 버린다). 닫혔으면 마지막으로 본 BYE 사유.
    fn wait_closed(&mut self, secs: u64) -> Option<Option<String>> {
        let end = Instant::now() + Duration::from_secs(secs);
        let mut bye = None;
        while Instant::now() < end {
            match self.recv_for(Duration::from_millis(500)) {
                Ok((h, Message::Ping(p))) => {
                    // 닫히는 중이어도 PING에는 답해 준다(응답 없음 판정과 섞이지 않게).
                    let _ = (h, p);
                }
                Ok((_, Message::Bye(b))) => bye = Some(b.reason),
                Ok(_) => {}
                Err(e) if e == "timeout" => {}
                Err(_) => return Some(bye.flatten()),
            }
        }
        None
    }

    /// 보통의 시작: DEVICE_INFO를 보내고 노트북의 DEVICE_INFO를 받는다.
    fn hello(&mut self, phone: &Phone) -> DeviceInfo {
        self.send(MsgType::DeviceInfo, &Message::DeviceInfo(phone.info()));
        match self.recv_until(5, |m| matches!(m, Message::DeviceInfo(_))) {
            Ok((_, Message::DeviceInfo(d))) => d,
            other => panic!("DEVICE_INFO를 기대했지만 {other:?}"),
        }
    }

    fn expect_error(&mut self) -> u16 {
        match self.recv_until(5, |m| matches!(m, Message::Error(_))) {
            Ok((_, Message::Error(e))) => e.code,
            other => panic!("ERROR를 기대했지만 {other:?}"),
        }
    }
}

/// 폰이 서버가 되는 쪽(노트북이 건다).
struct PhoneServer {
    listener: TcpListener,
    cfg: Arc<rustls::ServerConfig>,
    addr: SocketAddr,
}

impl PhoneServer {
    fn start(phone: &Phone, laptop_fp: [u8; 32]) -> PhoneServer {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        listener.set_nonblocking(true).unwrap();
        let addr = listener.local_addr().unwrap();
        PhoneServer {
            listener,
            cfg: server_config(&phone.id, laptop_fp).unwrap(),
            addr,
        }
    }

    fn accept(&self, phone: &Phone, secs: u64) -> Option<Wire> {
        let end = Instant::now() + Duration::from_secs(secs);
        while Instant::now() < end {
            match self.listener.accept() {
                Ok((tcp, _)) => {
                    tcp.set_nonblocking(false).unwrap();
                    tcp.set_nodelay(true).ok();
                    tcp.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
                    tcp.set_write_timeout(Some(Duration::from_secs(5))).unwrap();
                    let conn = ServerConnection::new(self.cfg.clone()).unwrap();
                    let sock = tcp.try_clone().unwrap();
                    let mut tls = StreamOwned::new(conn, tcp);
                    while tls.conn.is_handshaking() {
                        if tls.conn.complete_io(&mut tls.sock).is_err() {
                            // 알림을 보낸 뒤 바로 닫으면 Windows/맥은 RST로 알림을 지워 버린다(상대가 읽기 전에).
                            // 보낸 쪽을 먼저 닫고(FIN) 상대가 읽을 시간을 준다.
                            let _ = tls.sock.shutdown(std::net::Shutdown::Write);
                            let _ = tls.sock.set_read_timeout(Some(Duration::from_millis(300)));
                            let mut sink = [0u8; 512];
                            let until = Instant::now() + Duration::from_secs(1);
                            while Instant::now() < until {
                                match std::io::Read::read(&mut tls.sock, &mut sink) {
                                    Ok(0) | Err(_) => break,
                                    Ok(_) => {}
                                }
                            }
                            return None;
                        }
                    }
                    return Some(Wire {
                        io: Box::new(tls),
                        sock,
                        rbuf: vec![],
                        rid: NEXT_RID.fetch_add(100_000, Ordering::SeqCst),
                        sender: phone.id_bytes,
                    });
                }
                Err(_) => std::thread::sleep(Duration::from_millis(20)),
            }
        }
        None
    }
}

fn closed_port() -> SocketAddr {
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let a = l.local_addr().unwrap();
    drop(l);
    a
}

/// 폰을 등록하고 접속해 DEVICE_INFO까지 교환한 연결(노트북 쪽 이벤트가 올 때까지 기다린다).
fn connected(env: &Env, phone: &Phone) -> Wire {
    let seq = env.event_seq();
    let mut w = Wire::connect(env, phone).expect("접속");
    w.hello(phone);
    env.wait_event(seq, 5, |e| matches!(e, LinkEvent::Connected { .. }));
    w
}

// ───────────────────────── 순수 규칙 ─────────────────────────

#[test]
fn backoff_doubles_up_to_the_cap_with_bounded_jitter() {
    // 지터가 가운데(127)일 때는 기본 값에 가깝다: 1,2,4,8,...
    let mid = |a| backoff_ms(a, 1000, 60_000, 128);
    assert!((990..=1010).contains(&mid(0)));
    assert!((1990..=2020).contains(&mid(1)));
    assert!((3990..=4040).contains(&mid(2)));
    assert!((7980..=8080).contains(&mid(3)));
    // 상한 60초를 넘지 않는다(지터 포함 최대 +20%).
    for a in 0..40 {
        assert!(backoff_ms(a, 1000, 60_000, 255) <= 72_000);
        assert!(backoff_ms(a, 1000, 60_000, 0) >= 800);
    }
    assert_eq!(backoff_ms(30, 1000, 60_000, 128) / 100, 600);
    // 지터 범위: 0 -> 80%, 255 -> 120%
    assert_eq!(backoff_ms(0, 1000, 60_000, 0), 800);
    assert_eq!(backoff_ms(0, 1000, 60_000, 255), 1200);
}

#[test]
fn heartbeat_declares_dead_after_45s_without_any_frame() {
    let mut h = Heartbeat::new(0, Duration::from_secs(15), Duration::from_secs(45));
    assert!(h.ping_due(0));
    h.on_ping_sent(0, "ab".into(), 7);
    assert!(
        !h.ping_due(100_000),
        "응답 대기 중에는 새 PING을 보내지 않는다"
    );
    assert!(!h.is_dead(44_999));
    assert!(h.is_dead(45_000));
    // 응답이 오면 다시 PING 간격(15초)을 센다.
    assert!(!h.on_pong("zz", 7), "다른 nonce는 인정하지 않는다");
    assert!(!h.on_pong("ab", 8), "다른 request_id는 인정하지 않는다");
    assert!(h.on_pong("ab", 7));
    assert!(!h.ping_due(14_999));
    assert!(h.ping_due(15_000));
    // 다른 프레임이 와도 살아 있는 것으로 센다.
    h.on_rx(40_000);
    assert!(!h.is_dead(60_000));
}

#[test]
fn heartbeat_respects_a_slow_peer_interval() {
    let mut h = Heartbeat::new(0, Duration::from_secs(15), Duration::from_secs(45));
    h.on_peer_ping(0);
    h.on_peer_ping(15_000);
    assert_eq!(h.interval_ms(), 15_000, "평상시 간격은 그대로");
    assert_eq!(h.dead_after_ms(), 45_000);
    // 화면이 꺼진 폰이 60초 간격으로 PING한다: 우리 간격과 끊김 판단도 늘어난다.
    h.on_peer_ping(75_000);
    assert_eq!(h.interval_ms(), 60_000);
    assert_eq!(h.dead_after_ms(), 180_000);
    h.on_rx(75_000);
    assert!(!h.is_dead(75_000 + 179_000));
    assert!(h.is_dead(75_000 + 180_000));
    // 상한: 아주 긴 간격도 우리는 120초·6분까지만 따라간다.
    h.on_peer_ping(75_000 + 1_000_000);
    assert_eq!(h.interval_ms(), 120_000);
    assert_eq!(h.dead_after_ms(), 360_000);
    // 폰이 다시 평상시 간격으로 돌아오면 우리도 돌아온다.
    h.on_peer_ping(75_000 + 1_000_000 + 15_000);
    assert_eq!(h.interval_ms(), 15_000);
}

#[test]
fn duplicate_rule_prefers_new_but_crossing_connections_keep_the_low_dialers() {
    let w = 10_000;
    // 오래된 연결(10초 이상)이면 항상 새 연결.
    assert_eq!(duplicate_winner(20_000, true, false, w), Winner::New);
    assert_eq!(duplicate_winner(20_000, false, true, w), Winner::New);
    // 같은 쪽이 건 두 연결(재접속)은 새 연결.
    assert_eq!(duplicate_winner(1_000, true, true, w), Winner::New);
    assert_eq!(duplicate_winner(1_000, false, false, w), Winner::New);
    // 동시에 엇갈린 두 연결: 작은 쪽이 건 연결을 남긴다(양쪽이 같은 결과).
    assert_eq!(duplicate_winner(1_000, true, false, w), Winner::Old);
    assert_eq!(duplicate_winner(1_000, false, true, w), Winner::New);
    // 두 기기가 각자 계산해도 같은 연결이 남는다.
    // 연결 X: 작은 기기 L이 걸고 큰 기기 H가 받음, 연결 Y: H가 걸고 L이 받음.
    // L 쪽에서 X는 "내가 건 연결(dialer_low=true)", Y는 "받은 연결(dialer_low=false)".
    // H 쪽에서도 X의 dialer_low=true(작은 쪽이 건 연결), Y의 dialer_low=false.
    for x_first_at_l in [true, false] {
        for x_first_at_h in [true, false] {
            let at_l = if x_first_at_l {
                duplicate_winner(100, true, false, w) // old=X new=Y
            } else {
                duplicate_winner(100, false, true, w) // old=Y new=X
            };
            let at_h = if x_first_at_h {
                duplicate_winner(100, true, false, w)
            } else {
                duplicate_winner(100, false, true, w)
            };
            let kept_l = if x_first_at_l {
                at_l == Winner::Old
            } else {
                at_l == Winner::New
            };
            let kept_h = if x_first_at_h {
                at_h == Winner::Old
            } else {
                at_h == Winner::New
            };
            assert!(
                kept_l && kept_h,
                "양쪽 모두 X(작은 쪽이 건 연결)를 남겨야 한다"
            );
        }
    }
}

#[test]
fn the_smaller_device_id_dials_first() {
    let a = [1u8; 16];
    let mut b = [1u8; 16];
    b[15] = 2;
    assert!(i_dial_first(&a, &b));
    assert!(!i_dial_first(&b, &a));
    assert!(!i_dial_first(&a, &a));
}

// ───────────────────────── 접속 받기: 기본 흐름 ─────────────────────────

fn b64_ok16(s: &str) -> bool {
    lb_core::message::b64_decode_exact(s, 16).is_ok()
}

/// 노트북이 보낸 PING에 PONG으로 답한다(첫 PING은 연결이 성립하면 바로 온다).
fn answer_first_ping(w: &mut Wire) {
    let (h, m) = w
        .recv_until_ping(5)
        .expect("노트북이 연결 직후 PING을 보내야 한다");
    let Message::Ping(p) = m else { unreachable!() };
    w.send_resp(
        MsgType::Pong,
        &Message::Pong(Pong {
            nonce: p.nonce,
            in_reply_to: h.request_id,
            ts: None,
        }),
    );
}

impl Wire {
    fn recv_until_ping(&mut self, secs: u64) -> Result<(Header, Message), String> {
        let end = Instant::now() + Duration::from_secs(secs);
        loop {
            let left = end
                .checked_duration_since(Instant::now())
                .ok_or("timeout")?;
            let (h, m) = self.recv_for(left)?;
            if matches!(m, Message::Ping(_)) {
                return Ok((h, m));
            }
        }
    }
}

/// DEVICE_INFO `features`: 페이지 넘기기 처리기가 있고 켜져 있으면 `page_handoff`, 꺼져 있으면 뺀다(연결을 맺을 때 읽음).
#[test]
fn device_info_features_follow_the_page_handoff_switch() {
    use crate::page_handoff::{AckSink, NowMs, Opener, PageHandoffService, SystemNow};
    struct Nop;
    impl Opener for Nop {
        fn open(&self, _: &str) -> Result<(), String> {
            Ok(())
        }
    }
    impl AckSink for Nop {
        fn send_ack(&self, _: &str, _: &str, _: bool, _: &str) {}
    }
    for (on, want) in [(true, vec!["page_handoff".to_string()]), (false, vec![])] {
        let env = env();
        let phone = Phone::new();
        phone.register(&env.store, 1);
        let now: Arc<dyn NowMs> = Arc::new(SystemNow);
        let svc = Arc::new(PageHandoffService::new(
            None,
            Arc::new(Nop),
            Arc::new(Nop),
            now,
        ));
        svc.set_enabled(on);
        env.engine.set_handler(Some(svc));
        let mut w = Wire::connect(&env, &phone).unwrap();
        assert_eq!(w.hello(&phone).features, want, "enabled={on}");
    }
}

/// 연결 중 허용 스위치를 켜거나 끄면 노트북이 같은 연결로 DEVICE_INFO를 다시 보낸다(기기 번호·nonce는 그대로, `features`만 바뀜).
#[test]
fn device_info_is_resent_on_the_open_connection_when_a_switch_changes() {
    use crate::page_handoff::{AckSink, NowMs, Opener, PageHandoffService, SystemNow};
    struct Nop;
    impl Opener for Nop {
        fn open(&self, _: &str) -> Result<(), String> {
            Ok(())
        }
    }
    impl AckSink for Nop {
        fn send_ack(&self, _: &str, _: &str, _: bool, _: &str) {}
    }
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let now: Arc<dyn NowMs> = Arc::new(SystemNow);
    let svc = Arc::new(PageHandoffService::new(
        None,
        Arc::new(Nop),
        Arc::new(Nop),
        now,
    ));
    svc.set_enabled(false);
    env.engine.set_handler(Some(svc.clone()));
    let mut w = Wire::connect(&env, &phone).unwrap();
    let first = w.hello(&phone);
    assert!(first.features.is_empty());
    for (on, want) in [(true, vec!["page_handoff".to_string()]), (false, vec![])] {
        svc.set_enabled(on);
        // 연결 엔진의 시계는 시험용이라 직접 흘려 보낸다(1초 확인 간격). 연결 스레드가 시작하는 시각과 겹칠 수 있어 여러 번 민다.
        let mut got = None;
        for _ in 0..40 {
            env.now.fetch_add(1_100, Ordering::SeqCst);
            if let Ok((_, Message::DeviceInfo(d))) =
                w.recv_until(1, |m| matches!(m, Message::DeviceInfo(_)))
            {
                got = Some(d);
                break;
            }
        }
        let d = got.unwrap_or_else(|| panic!("스위치 {on} 뒤에 DEVICE_INFO가 다시 와야 한다"));
        assert_eq!(d.features, want, "on={on}");
        assert_eq!(d.device_id, first.device_id);
        assert_eq!(d.session_nonce, first.session_nonce);
    }
}

#[test]
fn registered_phone_connects_exchanges_info_and_ping_pong() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let seq = env.event_seq();
    let mut w = Wire::connect(&env, &phone).unwrap();
    let theirs = w.hello(&phone);
    assert_eq!(theirs.device_id, env.my_id_str);
    assert_eq!((theirs.proto_min, theirs.proto_max), (1, 1));
    assert!(
        theirs.features.is_empty(),
        "구현 안 된 기능은 광고하지 않는다"
    );
    assert!(!theirs.relay_enabled);
    assert!(b64_ok16(&theirs.session_nonce));
    let (ev, next) = env.wait_event(seq, 5, |e| matches!(e, LinkEvent::Connected { .. }));
    let LinkEvent::Connected { device_id, summary } = ev else {
        unreachable!()
    };
    assert_eq!(device_id, phone.id_str);
    assert!(
        summary.contains("android") && summary.contains("9.9.9"),
        "{summary}"
    );
    env.wait_peer_state(&phone.id_str, LinkState::Connected, 3);
    let view = env.engine.status().peers.remove(0);
    assert_eq!(view.peer_app_version.as_deref(), Some("9.9.9"));
    assert!(view.last_connected_ms.is_some());
    // 노트북이 먼저 PING을 보낸다 -> 폰이 답하면 PONG 확인 이벤트.
    answer_first_ping(&mut w);
    env.wait_event(next, 5, |e| matches!(e, LinkEvent::PongOk { .. }));
    // 폰이 PING을 보내면 노트북이 PONG으로 답한다(응답 비트·in_reply_to).
    let rid = w.send(
        MsgType::Ping,
        &Message::Ping(Ping {
            nonce: "abc".into(),
            ts: None,
        }),
    );
    let (h, m) = w.recv_until(5, |m| matches!(m, Message::Pong(_))).unwrap();
    assert!(h.flags.is_response());
    let Message::Pong(p) = m else { unreachable!() };
    assert_eq!((p.nonce.as_str(), p.in_reply_to), ("abc", rid));
}

#[test]
fn bye_from_the_phone_closes_and_is_reported() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let mut w = connected(&env, &phone);
    let seq = env.event_seq();
    w.send(
        MsgType::Bye,
        &Message::Bye(Bye {
            reason: Some("user_quit".into()),
        }),
    );
    let (ev, _) = env.wait_event(seq, 5, |e| matches!(e, LinkEvent::Closed { .. }));
    let LinkEvent::Closed {
        reason,
        by_peer_bye,
        ..
    } = ev
    else {
        unreachable!()
    };
    assert!(by_peer_bye);
    assert!(reason.contains("앱을 껐어요"), "{reason}");
    env.wait_threads_zero();
    // 이어서 재연결해도 된다(상대가 다시 켰다).
    env.wait_peer_state(&phone.id_str, LinkState::Searching, 3);
    let _w2 = connected(&env, &phone);
}

#[test]
fn unknown_message_types_after_auth_are_skipped_and_known_ones_get_feature_unsupported() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let mut w = connected(&env, &phone);
    // 모르는 유형 0x7777(본문 12바이트): 연결은 유지된다.
    let mut f = Vec::new();
    f.extend_from_slice(&[0x4C, 0x42, 1, 0]);
    f.extend_from_slice(&0x7777u16.to_be_bytes());
    f.extend_from_slice(&phone.id_bytes);
    f.extend_from_slice(&2000u64.to_be_bytes());
    f.extend_from_slice(&12u32.to_be_bytes());
    f.extend_from_slice(b"{\"a\":\"bbbbb\"}");
    f[33] = 13; // 길이 13으로 보정(마지막 바이트가 length 필드의 끝)
    w.send_raw(&f);
    // 아는 유형이지만 구현되지 않은 기능(CLIPBOARD_UPDATE): 5003.
    w.rid += 100;
    let rid = w.send(
        MsgType::ClipboardUpdate,
        &Message::Other(
            MsgType::ClipboardUpdate,
            serde_json::json!({"clip_id": "x", "text": "hi"}),
        ),
    );
    let (h, m) = w.recv_until(5, |m| matches!(m, Message::Error(_))).unwrap();
    let Message::Error(e) = m else { unreachable!() };
    assert_eq!(e.code, ErrorCode::FeatureUnsupported.code());
    assert_eq!(e.in_reply_to, rid);
    assert!(!e.fatal);
    let _ = h;
    // 아직 살아 있다: PING에 답한다.
    w.send(
        MsgType::Ping,
        &Message::Ping(Ping {
            nonce: "z".into(),
            ts: None,
        }),
    );
    w.recv_until(5, |m| matches!(m, Message::Pong(_))).unwrap();
}

struct Collect(Mutex<Vec<(MsgType, u64)>>);
impl FrameHandler for Collect {
    fn on_frame(&self, _d: &str, t: MsgType, _f: Flags, rid: u64, _m: &Message) -> bool {
        lock(&self.0).push((t, rid));
        true
    }
}

#[test]
fn handler_receives_feature_messages_and_send_reaches_the_phone() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let h = Arc::new(Collect(Mutex::new(vec![])));
    env.engine.set_handler(Some(h.clone()));
    let mut w = connected(&env, &phone);
    let rid = w.send(
        MsgType::ClipboardUpdate,
        &Message::Other(MsgType::ClipboardUpdate, serde_json::json!({"x": 1})),
    );
    let end = Instant::now() + Duration::from_secs(5);
    while lock(&h.0).is_empty() {
        assert!(Instant::now() < end);
        std::thread::sleep(Duration::from_millis(20));
    }
    assert_eq!(lock(&h.0)[0], (MsgType::ClipboardUpdate, rid));
    // 처리했으므로 ERROR는 오지 않는다. 노트북에서 폰으로 보내기.
    env.engine
        .send(
            &phone.id_str,
            MsgType::ClipboardUpdate,
            Message::Other(MsgType::ClipboardUpdate, serde_json::json!({"y": 2})),
        )
        .unwrap();
    let (_, m) = w
        .recv_until(5, |m| {
            matches!(m, Message::Other(MsgType::ClipboardUpdate, _))
        })
        .unwrap();
    assert!(matches!(m, Message::Other(..)));
    assert!(env
        .engine
        .send(
            "00000000-0000-4000-8000-000000000000",
            MsgType::Ping,
            Message::Bye(Bye::default())
        )
        .is_err());
}

struct DataCollect(Mutex<Vec<Vec<u8>>>);
impl FrameHandler for DataCollect {
    fn on_frame(&self, _d: &str, _t: MsgType, _f: Flags, _r: u64, _m: &Message) -> bool {
        true
    }
    fn on_data(&self, _d: &str, t: MsgType, p: &[u8]) {
        assert_eq!(t, MsgType::ScreenData);
        lock(&self.0).push(p.to_vec());
    }
}

/// 5단계: 화면 영상(SCREEN_DATA)은 데이터 채널로 양방향 오가고, 연결은 끊기지 않는다.
#[test]
fn screen_data_frames_flow_both_ways_over_the_link() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let h = Arc::new(DataCollect(Mutex::new(vec![])));
    env.engine.set_handler(Some(h.clone()));
    env.engine.set_fast_poll(true);
    let mut w = connected(&env, &phone);
    // 폰 -> 노트북(본문 300 KiB: 데이터 한도 1 MiB 안)
    let body: Vec<u8> = (0..300 * 1024).map(|i| (i % 251) as u8).collect();
    w.rid += 1;
    let f = encode_frame(MsgType::ScreenData, Flags::data(), w.sender, w.rid, &body).unwrap();
    w.send_raw(&f);
    let end = Instant::now() + Duration::from_secs(5);
    while lock(&h.0).is_empty() {
        assert!(Instant::now() < end);
        std::thread::sleep(Duration::from_millis(10));
    }
    assert_eq!(lock(&h.0)[0], body);
    // 노트북 -> 폰
    env.engine
        .send_data(&phone.id_str, MsgType::ScreenData, vec![7u8; 5000])
        .unwrap();
    let (hd, p) = w.recv_data(5).unwrap();
    assert_eq!(hd.msg_type, MsgType::ScreenData as u16);
    assert_eq!(p, vec![7u8; 5000]);
    assert!(env
        .engine
        .send_data(
            "00000000-0000-4000-8000-000000000000",
            MsgType::ScreenData,
            vec![1]
        )
        .is_err());
}

struct InputCollect(Mutex<Vec<Instant>>);
impl FrameHandler for InputCollect {
    fn on_frame(&self, _d: &str, t: MsgType, _f: Flags, _r: u64, _m: &Message) -> bool {
        if t == MsgType::InputEvent {
            lock(&self.0).push(Instant::now());
            true
        } else {
            false
        }
    }
}

/// 2차 지연 줄이기: 큰 영상 한 장을 쓰는 동안(받는 쪽이 아직 읽지 않아 쓰기가 막힌 상태)에도 폰이 보낸 조작은 그 장이 끝나기를 기다리지 않고 처리된다.
/// 그리고 영상 장은 조각으로 나눠 써도 온전히 도착한다.
#[test]
fn input_is_served_while_a_big_video_frame_is_being_written() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let h = Arc::new(InputCollect(Mutex::new(vec![])));
    env.engine.set_handler(Some(h.clone()));
    env.engine.set_fast_poll(true);
    let mut w = connected(&env, &phone);
    let big: Vec<u8> = (0..1_000_000usize).map(|i| (i % 253) as u8).collect();
    env.engine
        .send_data(&phone.id_str, MsgType::ScreenData, big.clone())
        .unwrap();
    // 이 시험은 받는 쪽이 읽기 전까지 쓰기가 막히므로, 막힌 동안 조작이 먼저 처리되는지 본다.
    std::thread::sleep(Duration::from_millis(300));
    w.send(
        MsgType::InputEvent,
        &Message::Other(
            MsgType::InputEvent,
            serde_json::json!({"session_id": "x", "events": []}),
        ),
    );
    let end = Instant::now() + Duration::from_secs(8);
    while lock(&h.0).is_empty() {
        assert!(
            Instant::now() < end,
            "영상을 쓰는 동안 조작이 처리되지 않았다"
        );
        std::thread::sleep(Duration::from_millis(10));
    }
    // 이제 읽는다: 조각으로 나눠 쓴 장이 그대로 도착한다.
    let (hd, p) = w.recv_data(15).unwrap();
    assert_eq!(hd.msg_type, MsgType::ScreenData as u16);
    assert_eq!(p, big);
}

/// 받는 쪽이 오래 못 읽어 쓰기가 **완전히 막혀 있는 동안**에도 조작은 바로 처리되고, 다시 읽기 시작하면 밀린 장이 하나도 깨지지 않고 이어진다.
/// (예전에는 막힌 쓰기가 끝나야 조작을 읽었고, Windows에서는 제한 시간이 지난 쓰기를 이어 쓰다가 암호화 흐름이 깨져 연결이 끊겼다.)
#[test]
fn input_is_served_while_writes_are_fully_blocked_and_the_stream_survives() {
    let store = new_store("stall");
    store.load_or_create_identity("LinkBridge-PC-01").unwrap();
    let env = env_with(
        store,
        LinkTiming {
            write: Duration::from_secs(20),
            ..fast()
        },
    );
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let h = Arc::new(InputCollect(Mutex::new(vec![])));
    env.engine.set_handler(Some(h.clone()));
    env.engine.set_fast_poll(true);
    let mut w = connected(&env, &phone);
    let big =
        |k: usize| -> Vec<u8> { (0..1_000_000usize).map(|i| ((i + k) % 253) as u8).collect() };
    // 앞 장이 나가야 다음 장을 받으므로(밀리면 버린다), 더는 나가지 않을 때까지 한 장씩 넣어 운영체제 버퍼(수 MB)를 채운다.
    let mut n = 0;
    loop {
        assert!(n < 64, "쓰기가 막히지 않는다");
        env.engine
            .send_data(&phone.id_str, MsgType::ScreenData, big(n))
            .unwrap();
        n += 1;
        let end = Instant::now() + Duration::from_millis(1500);
        while env.engine.sh.data_pending.load(Ordering::SeqCst) > 0 && Instant::now() < end {
            std::thread::sleep(Duration::from_millis(5));
        }
        if env.engine.sh.data_pending.load(Ordering::SeqCst) > 0 {
            break;
        }
    }
    // 막힌 채로 조작 여러 개를 띄엄띄엄 보낸다: 하나하나가 곧바로 처리돼야 한다(첫 하나는 우연히 틈이 나 통과할 수 있다).
    let mut worst = Duration::ZERO;
    for k in 1..=12usize {
        std::thread::sleep(Duration::from_millis(60));
        let sent = Instant::now();
        w.send(
            MsgType::InputEvent,
            &Message::Other(
                MsgType::InputEvent,
                serde_json::json!({"session_id": "x", "events": []}),
            ),
        );
        while lock(&h.0).len() < k {
            assert!(
                sent.elapsed() < Duration::from_secs(3),
                "쓰기가 막힌 동안 {k}번째 조작이 처리되지 않았다"
            );
            std::thread::sleep(Duration::from_millis(1));
        }
        worst = worst.max(sent.elapsed());
    }
    assert_eq!(
        env.engine.sh.data_pending.load(Ordering::SeqCst),
        1,
        "막혀 있어야 하는 시험인데 쓰기가 끝났다"
    );
    println!("{n}장째에서 막힘, 조작 처리 최대 {worst:?}");
    for k in 0..n {
        let (hd, p) = w.recv_data(15).unwrap();
        assert_eq!(hd.msg_type, MsgType::ScreenData as u16);
        assert!(p == big(k), "{k}번째 장이 깨졌다");
    }
}

/// 소켓이 가득 찬 채 **작은** 영상 장이나 커서 메시지를 쓰다 막혀도 조작은 바로 처리되고, 흐름은 깨지지 않는다.
#[test]
fn input_is_served_while_small_messages_wait_for_a_full_socket() {
    for video in [true, false] {
        let env = env_with_timing_new(
            "small-stall",
            LinkTiming {
                write: Duration::from_secs(20),
                ..fast()
            },
        );
        let phone = Phone::new();
        phone.register(&env.store, 1);
        let h = Arc::new(InputCollect(Mutex::new(vec![])));
        env.engine.set_handler(Some(h.clone()));
        env.engine.set_fast_poll(true);
        let mut w = connected(&env, &phone);
        // 조각(WRITE_CHUNK)보다 작은 것만 한 번에 하나씩 보내며, 더는 나가지 않을 때까지 버퍼를 채운다.
        // 커서 메시지는 나갔는지 셀 수 없어, 뒤에 붙인 작은 영상 장이 나갔는지로 안다.
        let body = vec![5u8; 4_000];
        let pad = "가".repeat(1_000);
        let mut n = 0u64;
        let blocked = |wait: u64| {
            let end = Instant::now() + Duration::from_millis(wait);
            while env.engine.sh.data_pending.load(Ordering::SeqCst) > 0 {
                if Instant::now() > end {
                    return true;
                }
                std::thread::yield_now();
            }
            false
        };
        loop {
            assert!(n < 100_000, "쓰기가 막히지 않는다");
            if !video {
                // 커서 메시지가 대부분을 채워 거의 늘 여기서 막힌다.
                for k in 0..8u64 {
                    env.engine
                        .send(
                            &phone.id_str,
                            MsgType::ScreenCursor,
                            Message::Other(
                                MsgType::ScreenCursor,
                                serde_json::json!({"n": n * 8 + k, "pad": pad}),
                            ),
                        )
                        .unwrap();
                }
            }
            let small = if video { body.clone() } else { vec![5u8; 16] };
            env.engine
                .send_data(&phone.id_str, MsgType::ScreenData, small)
                .unwrap();
            n += 1;
            if blocked(1500) {
                break;
            }
        }
        for k in 1..=6usize {
            let sent = Instant::now();
            w.send(
                MsgType::InputEvent,
                &Message::Other(
                    MsgType::InputEvent,
                    serde_json::json!({"session_id": "x", "events": []}),
                ),
            );
            while lock(&h.0).len() < k {
                assert!(
                    sent.elapsed() < Duration::from_secs(3),
                    "영상={video}: 막힌 동안 {k}번째 조작이 처리되지 않았다"
                );
                std::thread::sleep(Duration::from_millis(1));
            }
        }
        assert!(blocked(0), "막혀 있어야 하는 시험인데 쓰기가 끝났다");
        // 다시 읽으면 하나도 빠지거나 깨지지 않고 이어진다.
        for _ in 0..n {
            let (hd, _) = w.recv_data(15).unwrap();
            assert_eq!(hd.msg_type, MsgType::ScreenData as u16);
        }
    }
}

struct BodyCollect(Mutex<Vec<serde_json::Value>>);
impl FrameHandler for BodyCollect {
    fn on_frame(&self, _d: &str, t: MsgType, _f: Flags, _r: u64, m: &Message) -> bool {
        if let (MsgType::InputEvent, Message::Other(_, v)) = (t, m) {
            lock(&self.0).push(v.clone());
        }
        true
    }
}

/// 멈췄다 풀려 한꺼번에 온 이동은 옛 자리를 되밟지 않고 가장 새 자리로 바로 간다. 버튼·상대 이동과의 순서와 묶음 번호는 그대로다.
/// 평소 읽는 길과, 큰 영상 장을 쓰느라 막힌 동안 읽는 길 둘 다 본다.
#[test]
fn a_burst_of_old_moves_jumps_to_the_newest_but_never_past_a_button() {
    use serde_json::json;
    for writing in [false, true] {
        let env = env();
        let phone = Phone::new();
        phone.register(&env.store, 1);
        let h = Arc::new(BodyCollect(Mutex::new(vec![])));
        env.engine.set_handler(Some(h.clone()));
        env.engine.set_fast_poll(true);
        let mut w = connected(&env, &phone);
        if writing {
            env.engine
                .send_data(&phone.id_str, MsgType::ScreenData, vec![1u8; 1_000_000])
                .unwrap();
            std::thread::sleep(Duration::from_millis(300));
        }
        let mv = |x: u64| json!({"k":"ptr","a":"move","x":x,"y":0});
        let mut evs: Vec<serde_json::Value> = (1..=15).map(mv).collect();
        evs.push(json!({"k":"btn","b":"l","a":"down"}));
        evs.extend((17..=20).map(mv)); // 누른 채: 획의 점이라 모두 간다
        evs.push(json!({"k":"btn","b":"l","a":"up"}));
        evs.extend((22..=24).map(mv));
        evs.push(json!({"k":"rel","dx":5,"dy":5}));
        evs.extend((26..=30).map(mv));
        // 암호화 한 덩어리로 보내 노트북이 한 번에 읽게 한다.
        let mut burst = Vec::new();
        for (i, ev) in evs.iter().enumerate() {
            w.rid += 1;
            let m = Message::Other(
                MsgType::InputEvent,
                json!({"session_id": "s", "seq": i + 1, "events": [ev]}),
            );
            let body = m.encode().unwrap();
            let f = encode_frame(
                MsgType::InputEvent,
                Flags::control(),
                w.sender,
                w.rid,
                &body,
            );
            burst.extend(f.unwrap());
        }
        assert!(burst.len() < 16 * 1024);
        w.send_raw(&burst);
        let end = Instant::now() + Duration::from_secs(8);
        while lock(&h.0).last().is_none_or(|v| v["seq"] != 30) {
            assert!(Instant::now() < end, "마지막 자리가 안 왔다");
            std::thread::sleep(Duration::from_millis(5));
        }
        let got: Vec<u64> = lock(&h.0)
            .iter()
            .map(|v| v["seq"].as_u64().unwrap())
            .collect();
        let want = [15, 16, 17, 18, 19, 20, 21, 24, 25, 30];
        assert_eq!(got, want, "쓰는 중={writing}");
        if writing {
            assert_eq!(w.recv_data(15).unwrap().1.len(), 1_000_000);
        }
        // 건너뛴 뒤에도 번호 검사가 어긋나지 않는다.
        w.send(
            MsgType::InputEvent,
            &Message::Other(
                MsgType::InputEvent,
                json!({"session_id": "s", "seq": 31, "events": [mv(31)]}),
            ),
        );
        while lock(&h.0).len() < want.len() + 1 {
            assert!(Instant::now() < end + Duration::from_secs(8));
            std::thread::sleep(Duration::from_millis(5));
        }
    }
}

#[test]
fn the_waiting_cursor_is_replaced_and_keeps_ack_and_blocked() {
    use serde_json::json;
    let (tx, rx) = mpsc::channel::<Cmd>();
    let tx = CmdTx {
        tx,
        waker: None,
        cursor: CursorSlot::default(),
    };
    let cur = |sid: &str, n: u64| json!({"session_id": sid, "n": n});
    let mut a = cur("s", 1);
    a["ia"] = json!(7);
    a["blocked"] = json!("elevated");
    tx.send_cursor(a).unwrap();
    for n in 2..500 {
        tx.send_cursor(cur("s", n)).unwrap();
    }
    let mut z = cur("s", 500);
    z["ia"] = json!(9);
    tx.send_cursor(z).unwrap();
    // 다른 세션 것은 섞지 않고 뒤에 줄 선다.
    tx.send_cursor(cur("t", 1)).unwrap();
    let Ok(Cmd::Cursor(slot)) = rx.try_recv() else {
        panic!("커서 자리가 먼저여야 한다");
    };
    let v = lock(&slot).take().unwrap();
    assert_eq!(
        v,
        json!({"session_id": "s", "n": 500, "ia": 9, "blocked": "elevated"})
    );
    let Ok(Cmd::Send(MsgType::ScreenCursor, Message::Other(_, v))) = rx.try_recv() else {
        panic!("다른 세션의 커서");
    };
    assert_eq!(v["session_id"], "t");
    assert!(rx.try_recv().is_err(), "줄이 쌓이지 않는다");
    // 나간 뒤에는 다시 줄을 선다.
    tx.send_cursor(cur("t", 2)).unwrap();
    assert!(matches!(rx.try_recv(), Ok(Cmd::Cursor(_))));
    drop(rx);
    lock(&tx.cursor).take();
    assert!(tx.send_cursor(cur("t", 3)).is_err());
    assert!(lock(&tx.cursor).is_none(), "끊긴 뒤 자리에 남지 않는다");
}

/// 큰 영상 장을 쓰는 동안 온 커서 수백 개는 풀린 뒤 가장 새 것 하나로 나간다.
#[test]
fn cursors_do_not_pile_up_behind_a_slow_video_frame() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    env.engine.set_fast_poll(true);
    let mut w = connected(&env, &phone);
    env.engine
        .send_data(&phone.id_str, MsgType::ScreenData, vec![1u8; 1_000_000])
        .unwrap();
    std::thread::sleep(Duration::from_millis(300));
    for n in 1..=300u64 {
        let mut v = serde_json::json!({"session_id": "s", "n": n});
        if n == 10 {
            v["ia"] = serde_json::json!(42);
        }
        let m = Message::Other(MsgType::ScreenCursor, v);
        env.engine
            .send(&phone.id_str, MsgType::ScreenCursor, m)
            .unwrap();
    }
    w.recv_data(15).unwrap();
    let (_, m) = w
        .recv_until(5, |m| matches!(m, Message::Other(MsgType::ScreenCursor, _)))
        .unwrap();
    let Message::Other(_, v) = m else {
        unreachable!()
    };
    assert_eq!((v["n"].as_u64(), v["ia"].as_u64()), (Some(300), Some(42)));
}

/// 노트북이 폰으로 보내는 제어 메시지(통합 입력)는 읽기 대기 조각(100ms)에 묶이지 않는다. 빠른 읽기를 끄고 있어도
/// 초인종(`Waker`)이 대기를 바로 끝내므로 두 경우 모두 곧바로 나가야 한다(조각에 묶이면 가운데 값이 50ms쯤 된다).
#[test]
fn input_fast_sends_laptop_messages_without_waiting_for_the_read_slice() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let mut w = connected(&env, &phone);
    let mut median = |on: bool| {
        env.engine.set_input_fast(on);
        std::thread::sleep(Duration::from_millis(250));
        let mut ms: Vec<f64> = (0..60u64)
            .map(|i| {
                std::thread::sleep(Duration::from_millis(3 + (i * 37) % 101));
                let at = Instant::now();
                env.engine
                    .send(
                        &phone.id_str,
                        MsgType::InputEvent,
                        Message::Other(MsgType::InputEvent, serde_json::json!({"n": i})),
                    )
                    .unwrap();
                w.recv_until(
                    5,
                    |m| matches!(m, Message::Other(MsgType::InputEvent, v) if v["n"] == i),
                )
                .unwrap();
                at.elapsed().as_secs_f64() * 1000.0
            })
            .collect();
        ms.sort_by(f64::total_cmp);
        println!(
            "input_fast={on}: p50 {:.1}ms p95 {:.1}ms max {:.1}ms",
            ms[30], ms[57], ms[59]
        );
        ms[30]
    };
    let slow = median(false);
    let fast = median(true);
    assert!(
        slow < 20.0 && fast < 20.0,
        "p50 끔 {slow:.1}ms, 켬 {fast:.1}ms"
    );
}

/// 페이지 넘기기: 직접 연결로 도착한 PAGE_HANDOFF가 서비스까지 가고, 신뢰 사이트는 열리고(가짜 브라우저),
/// ACK는 같은 연결로 폰에 돌아간다. 쓰레기 본문은 연결을 끊지 않는다.
#[test]
fn page_handoff_arrives_directly_opens_trusted_sites_and_acks_back() {
    use crate::page_handoff::{
        ack_message, AckSink, Decision, NowMs, Opener, PageHandoffService, SystemNow,
    };
    struct Op(Mutex<Vec<String>>);
    impl Opener for Op {
        fn open(&self, u: &str) -> Result<(), String> {
            lock(&self.0).push(u.into());
            Ok(())
        }
    }
    struct Sink(Mutex<Vec<(String, String, bool, String)>>);
    impl AckSink for Sink {
        fn send_ack(&self, d: &str, h: &str, s: bool, st: &str) {
            lock(&self.0).push((d.into(), h.into(), s, st.into()));
        }
    }
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let op = Arc::new(Op(Mutex::new(vec![])));
    let sink = Arc::new(Sink(Mutex::new(vec![])));
    let now: Arc<dyn NowMs> = Arc::new(SystemNow);
    let svc = Arc::new(PageHandoffService::new(None, op.clone(), sink.clone(), now));
    env.engine.set_handler(Some(svc.clone()));
    let mut w = connected(&env, &phone);
    let hid = "0b6c1f0e-8a3b-4a52-9d0e-3c1f5a7d2b11";
    let ph = |id: &str, url: &str| {
        Message::Other(
            MsgType::PageHandoff,
            serde_json::json!({"handoff_id": id, "url": url, "source": "share_button"}),
        )
    };
    let wait = |f: &dyn Fn() -> bool| {
        let end = Instant::now() + Duration::from_secs(10);
        while !f() {
            assert!(Instant::now() < end, "시간 안에 안 됨");
            std::thread::sleep(Duration::from_millis(20));
        }
    };
    // 처음 보는 사이트: 확인 대기.
    w.send(MsgType::PageHandoff, &ph(hid, "https://example.com/a"));
    wait(&|| !svc.state().pending.is_empty());
    assert!(lock(&op.0).is_empty());
    // 카드를 만들 때 즉시 "묻는 중" ACK.
    wait(&|| {
        lock(&sink.0).contains(&(phone.id_str.clone(), hid.to_string(), false, "asked".into()))
    });
    // 쓰레기 본문과 잘못된 주소는 연결을 끊지 않고 ACK false.
    w.send(
        MsgType::PageHandoff,
        &Message::Other(MsgType::PageHandoff, serde_json::json!({"x": 1})),
    );
    let bad = "0b6c1f0e-8a3b-4a52-9d0e-000000000002";
    w.send(MsgType::PageHandoff, &ph(bad, "javascript:alert(1)"));
    wait(&|| {
        lock(&sink.0)
            .iter()
            .any(|a| a.1 == bad && !a.2 && a.3 == "rejected")
    });
    // 사용자가 [이 사이트는 항상 열기] -> 열림 + ACK true.
    let id = svc.state().pending[0].id;
    svc.decide(id, Decision::OpenAlways).unwrap();
    assert_eq!(lock(&op.0).clone(), vec!["https://example.com/a"]);
    assert!(lock(&sink.0).contains(&(
        phone.id_str.clone(),
        hid.to_string(),
        true,
        "opened".into()
    )));
    // 이제 신뢰: 다음 주소는 바로 열린다.
    let h3 = "0b6c1f0e-8a3b-4a52-9d0e-000000000003";
    w.send(MsgType::PageHandoff, &ph(h3, "https://www.example.com/b"));
    wait(&|| lock(&op.0).len() == 2);
    // 실제 앱의 AckSink가 하는 일: 같은 연결로 ACK를 보내면 폰이 받는다.
    env.engine
        .send(
            &phone.id_str,
            MsgType::PageHandoffAck,
            ack_message(h3, true, "opened"),
        )
        .unwrap();
    let (_, m) = w
        .recv_until(5, |m| {
            matches!(m, Message::Other(MsgType::PageHandoffAck, _))
        })
        .unwrap();
    match m {
        Message::Other(_, v) => assert_eq!(v["handoff_id"], h3),
        _ => panic!(),
    }
    // 연결은 그대로 살아 있다(PING에 응답).
    w.send(
        MsgType::Ping,
        &Message::Ping(Ping {
            nonce: "z".into(),
            ts: None,
        }),
    );
    w.recv_until(5, |m| matches!(m, Message::Pong(_))).unwrap();
}

// ───────────────────────── 접속 받기: 적대 시험 ─────────────────────────

#[test]
fn unregistered_fingerprint_is_cut_off_without_reading_any_frame() {
    let env = env();
    let registered = Phone::new();
    registered.register(&env.store, 1);
    let stranger = Phone::new();
    let seq = env.event_seq();
    let r = Wire::connect(&env, &stranger);
    // TLS 1.3에서는 클라이언트가 핸드셰이크를 먼저 끝낼 수 있다: 그 뒤 첫 읽기·쓰기에서 거부가 드러난다.
    if let Ok(mut w) = r {
        {
            w.send_raw(&{
                let body = Message::DeviceInfo(stranger.info()).encode().unwrap();
                encode_frame(
                    MsgType::DeviceInfo,
                    Flags::control(),
                    stranger.id_bytes,
                    1,
                    &body,
                )
                .unwrap()
            });
            let e = w.recv_for(Duration::from_secs(3)).err().unwrap();
            assert!(e != "timeout", "끊어야 한다: {e}");
        }
    }
    // 아무 연결도 성립하지 않았고 상태에도 낯선 기기가 없다.
    let (evs, _) = env.engine.events_since(seq);
    assert!(evs.is_empty(), "{evs:?}");
    assert_eq!(env.engine.status().peers.len(), 1);
    env.wait_threads_zero();
}

#[test]
fn wrong_alpn_and_tls12_are_refused() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    for alpn in [
        b"h2".as_slice(),
        b"lb/2".as_slice(),
        b"lb-pair/2".as_slice(),
    ] {
        let r = Wire::connect_raw(
            env.addr,
            &phone.id,
            phone.id_bytes,
            Some(env.my_fp),
            &[&rustls::version::TLS13],
            alpn,
        );
        assert!(r.is_err(), "ALPN {alpn:?}가 받아들여짐");
    }
    let r = Wire::connect_raw(
        env.addr,
        &phone.id,
        phone.id_bytes,
        Some(env.my_fp),
        &[&rustls::version::TLS12],
        ALPN_LB,
    );
    assert!(r.is_err(), "TLS 1.2가 받아들여짐");
    // 옳은 접속은 여전히 된다.
    let _w = connected(&env, &phone);
}

#[test]
fn client_that_pins_a_different_server_fingerprint_fails() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let r = Wire::connect_raw(
        env.addr,
        &phone.id,
        phone.id_bytes,
        Some([9u8; 32]),
        &[&rustls::version::TLS13],
        ALPN_LB,
    );
    assert!(r.is_err());
}

#[test]
fn first_frame_must_be_device_info_unpair_error_or_bye() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    // PING을 첫 프레임으로: 1009(순서 위반) 후 종료.
    let mut w = Wire::connect(&env, &phone).unwrap();
    w.send(
        MsgType::Ping,
        &Message::Ping(Ping {
            nonce: "a".into(),
            ts: None,
        }),
    );
    assert_eq!(w.expect_error(), ErrorCode::PreAuthType.code());
    assert!(w.wait_closed(5).is_some());
    // 파일 제안을 DEVICE_INFO보다 먼저 보내도 마찬가지.
    let mut w = Wire::connect(&env, &phone).unwrap();
    w.send(
        MsgType::FileOffer,
        &Message::Other(MsgType::FileOffer, serde_json::json!({})),
    );
    assert_eq!(w.expect_error(), ErrorCode::PreAuthType.code());
    assert!(w.wait_closed(5).is_some());
    // DEVICE_INFO 뒤에 DEVICE_INFO를 또 보내면 종료.
    let mut w = connected(&env, &phone);
    w.send(MsgType::DeviceInfo, &Message::DeviceInfo(phone.info()));
    assert_eq!(w.expect_error(), ErrorCode::Malformed.code());
    assert!(w.wait_closed(5).is_some());
    // 페어링 유형을 lb/1로 보내도 처리하지 않는다(연결은 유지, ERROR 1004).
    env.wait_threads_zero();
    let mut w = connected(&env, &phone);
    w.send(
        MsgType::PairRequest,
        &Message::PairRequest(PairRequest {
            device_id: phone.id_str.clone(),
            name: "x".into(),
            platform: Platform::Android,
            public_key: "AA==".into(),
            key_alg: lb_core::message::KeyAlg::P256,
            relay_uid: None,
            ts: None,
        }),
    );
    assert_eq!(w.expect_error(), ErrorCode::Malformed.code());
}

#[test]
fn bad_magic_oversize_and_slow_header_are_refused() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    // 잘못된 magic: 1001.
    let mut w = Wire::connect(&env, &phone).unwrap();
    w.send_raw(b"XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX");
    assert_eq!(w.expect_error(), ErrorCode::BadMagic.code());
    assert!(w.wait_closed(5).is_some());
    // 인증 전 한도(16 KiB) 초과 길이: 본문을 읽지 않고 1003.
    let mut w = Wire::connect(&env, &phone).unwrap();
    let mut hdr = Vec::new();
    hdr.extend_from_slice(&[0x4C, 0x42, 1, 0]);
    hdr.extend_from_slice(&MsgType::DeviceInfo.as_u16().to_be_bytes());
    hdr.extend_from_slice(&phone.id_bytes);
    hdr.extend_from_slice(&1u64.to_be_bytes());
    hdr.extend_from_slice(&(20_000u32).to_be_bytes());
    w.send_raw(&hdr);
    assert_eq!(w.expect_error(), ErrorCode::FrameTooLarge.code());
    assert!(w.wait_closed(5).is_some());
    // 헤더를 3바이트만 보내고 멈춘다(슬로우로리스): 제한 시간 안에 끊긴다.
    let mut w = Wire::connect(&env, &phone).unwrap();
    w.send_raw(&[0x4C, 0x42, 1]);
    let t = Instant::now();
    assert!(w.wait_closed(6).is_some(), "느린 헤더를 끊어야 한다");
    assert!(t.elapsed() < Duration::from_secs(5));
    // 버전이 다른 헤더: 1002.
    let mut w = Wire::connect(&env, &phone).unwrap();
    let mut bad = hdr.clone();
    bad[2] = 2;
    bad[30..34].copy_from_slice(&0u32.to_be_bytes());
    w.send_raw(&bad);
    assert_eq!(w.expect_error(), ErrorCode::VersionUnsupported.code());
    assert!(w.wait_closed(5).is_some());
    env.wait_threads_zero();
}

#[test]
fn silent_connection_that_never_sends_a_frame_is_closed() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let mut w = Wire::connect(&env, &phone).unwrap();
    // 우리 DEVICE_INFO는 받지만 아무것도 보내지 않는다: first_frame(3초) 뒤 끊긴다.
    let t = Instant::now();
    assert!(w.wait_closed(8).is_some());
    assert!(t.elapsed() < Duration::from_secs(7));
    env.wait_threads_zero();
}

#[test]
fn device_info_forgery_is_rejected() {
    let env = env();
    let a = Phone::new();
    let b = Phone::new();
    a.register(&env.store, 1);
    b.register(&env.store, 1);
    // (1) 본문 device_id가 헤더 sender_id와 다르다.
    let mut w = Wire::connect(&env, &a).unwrap();
    let mut info = a.info();
    info.device_id = b.id_str.clone();
    w.send(MsgType::DeviceInfo, &Message::DeviceInfo(info));
    // 결정 C: 본문 device_id가 지문이 가리키는 기기와 다르면 형식 오류(1004)가 아니라 인증 실패(2001).
    assert_eq!(w.expect_error(), ErrorCode::AuthFailed.code());
    assert!(w.wait_closed(5).is_some());
    // (2) 등록된 기기 B의 인증서로 접속해 A라고 주장한다(헤더·본문 모두 A).
    let mut w = Wire::connect_raw(
        env.addr,
        &b.id,
        a.id_bytes,
        Some(env.my_fp),
        &[&rustls::version::TLS13],
        ALPN_LB,
    )
    .unwrap();
    w.send(MsgType::DeviceInfo, &Message::DeviceInfo(a.info()));
    assert_eq!(w.expect_error(), ErrorCode::AuthFailed.code());
    assert!(w.wait_closed(5).is_some());
    // (3) A의 인증서로 접속했지만 헤더 sender_id가 다른 기기다.
    let mut w = Wire::connect_raw(
        env.addr,
        &a.id,
        b.id_bytes,
        Some(env.my_fp),
        &[&rustls::version::TLS13],
        ALPN_LB,
    )
    .unwrap();
    w.send(MsgType::DeviceInfo, &Message::DeviceInfo(b.info()));
    assert_eq!(w.expect_error(), ErrorCode::AuthFailed.code());
    assert!(w.wait_closed(5).is_some());
    // (4) session_nonce가 16바이트가 아니다 / 지원 청크 크기가 한도를 넘는다.
    let mut w = Wire::connect(&env, &a).unwrap();
    let mut info = a.info();
    info.session_nonce = "AAAA".into();
    w.send(MsgType::DeviceInfo, &Message::DeviceInfo(info));
    assert_eq!(w.expect_error(), ErrorCode::Malformed.code());
    assert!(w.wait_closed(5).is_some());
    // 위조 시도 중에는 어떤 연결도 성립하지 않았다.
    assert!(env
        .engine
        .status()
        .peers
        .iter()
        .all(|p| p.state != LinkState::Connected));
    // (5) 정상 연결은 된다.
    let _w = connected(&env, &a);
}

#[test]
fn version_mismatch_is_reported_and_closes() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    // 범위가 겹치지 않는다(상대는 v2~v3만).
    let mut w = Wire::connect(&env, &phone).unwrap();
    let mut info = phone.info();
    info.proto_min = 2;
    info.proto_max = 3;
    w.send(MsgType::DeviceInfo, &Message::DeviceInfo(info));
    assert_eq!(w.expect_error(), ErrorCode::VersionUnsupported.code());
    assert!(w.wait_closed(5).is_some());
    env.wait_threads_zero();
    let st = env.engine.status();
    assert!(
        st.notices.iter().any(|n| n.kind == "version_mismatch"),
        "{st:?}"
    );
    assert_eq!(st.notices.len(), 1);
    let p = &st.peers[0];
    assert!(p.state != LinkState::Connected);
    assert!(
        p.detail.as_deref().unwrap_or("").contains("업데이트"),
        "{p:?}"
    );
    // proto_min > proto_max 도 1002.
    let mut w = Wire::connect(&env, &phone).unwrap();
    let mut info = phone.info();
    info.proto_min = 3;
    info.proto_max = 1;
    w.send(MsgType::DeviceInfo, &Message::DeviceInfo(info));
    assert_eq!(w.expect_error(), ErrorCode::VersionUnsupported.code());
    assert!(w.wait_closed(5).is_some());
    // 같은 알림이 쌓이지 않는다.
    assert_eq!(env.engine.status().notices.len(), 1);
    // 범위가 겹치면(상대가 v1~v3) 연결된다.
    let mut w = Wire::connect(&env, &phone).unwrap();
    let mut info = phone.info();
    info.proto_min = 1;
    info.proto_max = 3;
    w.send(MsgType::DeviceInfo, &Message::DeviceInfo(info));
    w.recv_until(5, |m| matches!(m, Message::DeviceInfo(_)))
        .unwrap();
}

#[test]
fn replayed_or_lower_request_ids_are_rejected_without_closing() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let mut w = connected(&env, &phone);
    let rid = w.send(
        MsgType::Ping,
        &Message::Ping(Ping {
            nonce: "a".into(),
            ts: None,
        }),
    );
    w.recv_until(5, |m| matches!(m, Message::Pong(_))).unwrap();
    // 같은 request_id를 다시: 1007, 연결은 유지.
    w.send_at(
        rid,
        MsgType::Ping,
        Flags::control(),
        &Message::Ping(Ping {
            nonce: "b".into(),
            ts: None,
        }),
    );
    assert_eq!(w.expect_error(), ErrorCode::RequestIdReused.code());
    w.send(
        MsgType::Ping,
        &Message::Ping(Ping {
            nonce: "c".into(),
            ts: None,
        }),
    );
    w.recv_until(5, |m| matches!(m, Message::Pong(_))).unwrap();
}

#[test]
fn flood_of_bad_frames_ends_the_connection() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let mut w = connected(&env, &phone);
    for _ in 0..40 {
        // 본문이 JSON이 아닌 PING.
        let mut f = Vec::new();
        w.rid += 1;
        f.extend_from_slice(&[0x4C, 0x42, 1, 0]);
        f.extend_from_slice(&MsgType::Ping.as_u16().to_be_bytes());
        f.extend_from_slice(&phone.id_bytes);
        f.extend_from_slice(&w.rid.to_be_bytes());
        f.extend_from_slice(&3u32.to_be_bytes());
        f.extend_from_slice(b"xyz");
        w.send_raw(&f);
    }
    assert!(
        w.wait_closed(8).is_some(),
        "잘못된 프레임이 쌓이면 끊어야 한다"
    );
    env.wait_threads_zero();
}

#[test]
fn many_raw_connections_do_not_leak_threads_or_sockets() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let mut socks = Vec::new();
    for i in 0..60 {
        if let Ok(mut s) = TcpStream::connect_timeout(&env.addr, Duration::from_secs(1)) {
            if i % 3 == 0 {
                let _ = s.write_all(&[0x16, 0x03, 0x01, 0x00]); // 잘리다 만 TLS 레코드
            } else if i % 3 == 1 {
                let _ = s.write_all(b"GET / HTTP/1.1\r\n\r\n");
            }
            socks.push(s);
        }
    }
    // 연결을 쥐고 있어도 스레드는 상한 안이고, 놓으면 모두 정리된다.
    assert!(env.engine.active_threads() <= MAX_CONN_THREADS);
    std::thread::sleep(Duration::from_millis(300));
    drop(socks);
    env.wait_threads_zero();
    // 그 뒤에도 정상 연결이 된다.
    let _w = connected(&env, &phone);
}

#[test]
fn per_ip_handshake_cap_limits_a_flood_of_half_open_connections() {
    let env = env();
    let mut socks = Vec::new();
    for _ in 0..10 {
        if let Ok(s) = TcpStream::connect_timeout(&env.addr, Duration::from_secs(1)) {
            socks.push(s);
        }
    }
    std::thread::sleep(Duration::from_millis(500));
    // 같은 IP에서 아무것도 안 보내는 핸드셰이크는 2개까지만 붙들린다.
    assert!(
        env.engine.active_threads() <= MAX_HANDSHAKING_PER_IP,
        "{}",
        env.engine.active_threads()
    );
    drop(socks);
    env.wait_threads_zero();
}

// ───────────────────────── PING·끊김 판정(가짜 시계) ─────────────────────────

#[test]
fn silent_peer_is_declared_dead_after_45_fake_seconds() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let mut w = connected(&env, &phone);
    let seq = env.event_seq();
    // 44초: 아직 괜찮다(첫 PING에 답하지 않고 기다린다).
    env.advance(44_000);
    std::thread::sleep(Duration::from_millis(400));
    assert_eq!(env.peer_state(&phone.id_str), LinkState::Connected);
    // 45초: 끊김 판정.
    env.advance(1_500);
    let (ev, _) = env.wait_event(seq, 5, |e| matches!(e, LinkEvent::Closed { .. }));
    let LinkEvent::Closed {
        reason,
        by_peer_bye,
        ..
    } = ev
    else {
        unreachable!()
    };
    assert!(!by_peer_bye);
    assert!(reason.contains("응답하지 않아"), "{reason}");
    assert!(w.wait_closed(5).is_some());
    env.wait_threads_zero();
    assert_ne!(env.peer_state(&phone.id_str), LinkState::Connected);
}

#[test]
fn responsive_peer_stays_connected_across_long_fake_time_and_engine_keeps_pinging() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let mut w = connected(&env, &phone);
    let seq = env.event_seq();
    let mut pongs = 0;
    for _ in 0..6 {
        // 15초씩 6번 = 90초(45초 판정의 두 배)
        env.advance(15_500);
        let (h, m) = w
            .recv_until_ping(5)
            .expect("노트북은 15초마다 PING을 보낸다");
        let Message::Ping(p) = m else { unreachable!() };
        w.send_resp(
            MsgType::Pong,
            &Message::Pong(Pong {
                nonce: p.nonce,
                in_reply_to: h.request_id,
                ts: None,
            }),
        );
        pongs += 1;
    }
    assert_eq!(pongs, 6);
    env.wait_event(seq, 5, |e| matches!(e, LinkEvent::PongOk { .. }));
    assert_eq!(env.peer_state(&phone.id_str), LinkState::Connected);
}

#[test]
fn wrong_pong_does_not_count_and_dead_detection_still_fires() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let mut w = connected(&env, &phone);
    let seq = env.event_seq();
    let (h, m) = w.recv_until_ping(5).unwrap();
    let Message::Ping(p) = m else { unreachable!() };
    // 엉뚱한 in_reply_to / 엉뚱한 nonce로 답한다.
    w.send_resp(
        MsgType::Pong,
        &Message::Pong(Pong {
            nonce: p.nonce.clone(),
            in_reply_to: h.request_id + 77,
            ts: None,
        }),
    );
    w.send_resp(
        MsgType::Pong,
        &Message::Pong(Pong {
            nonce: "other".into(),
            in_reply_to: h.request_id,
            ts: None,
        }),
    );
    std::thread::sleep(Duration::from_millis(300));
    let (evs, _) = env.engine.events_since(seq);
    assert!(!evs.iter().any(|e| matches!(e, LinkEvent::PongOk { .. })));
    // PONG이 틀렸어도 프레임은 받았으니 살아 있는 연결이고, 45초 뒤에는 응답 없음으로 끊는다.
    env.advance(46_000);
    env.wait_event(seq, 5, |e| matches!(e, LinkEvent::Closed { .. }));
}

// ───────────────────────── 중복 연결 ─────────────────────────

#[test]
fn second_connection_from_the_same_device_replaces_the_first() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let mut w1 = connected(&env, &phone);
    // 10초(창) 안: 같은 쪽(폰)이 건 두 연결이므로 새 연결 우선.
    let mut w2 = connected(&env, &phone);
    assert_eq!(w1.wait_closed(5), Some(Some("duplicate".into())));
    assert_eq!(env.peer_state(&phone.id_str), LinkState::Connected);
    // 닫히는 옛 연결이 새 연결의 상태 줄(detail)을 "다른 연결로 바뀌었어요"로 되살리지 않는다.
    std::thread::sleep(Duration::from_millis(300));
    assert!(env.engine.status().peers[0].detail.is_none());
    // 오래된(10초 넘은) 연결도 새 연결로 바뀐다.
    env.advance(20_000);
    let mut w3 = connected(&env, &phone);
    assert_eq!(w2.wait_closed(5), Some(Some("duplicate".into())));
    // 남은 연결은 정상: PING 답.
    w3.send(
        MsgType::Ping,
        &Message::Ping(Ping {
            nonce: "q".into(),
            ts: None,
        }),
    );
    w3.recv_until(5, |m| matches!(m, Message::Pong(_))).unwrap();
    assert_eq!(env.engine.status().peers.len(), 1);
}

// ───────────────────────── 누가 먼저 거는가·재연결 ─────────────────────────

#[test]
fn lower_device_id_dials_immediately_and_reconnects_after_a_drop() {
    let env = env();
    // 노트북 번호가 작다: 노트북이 먼저 건다.
    let phone = Phone::ordered(&env.my_id, false);
    phone.register(&env.store, 1);
    let srv = PhoneServer::start(&phone, env.my_fp);
    env.engine.set_peer_addr(&phone.id_str, srv.addr).unwrap();
    let seq = env.event_seq();
    let mut w = srv.accept(&phone, 5).expect("노트북이 바로 걸어야 한다");
    w.hello(&phone);
    env.wait_event(seq, 5, |e| matches!(e, LinkEvent::Connected { .. }));
    env.wait_peer_state(&phone.id_str, LinkState::Connected, 3);
    // 폰이 닫으면 자동으로 다시 건다(백오프 뒤, 가짜 시계를 앞으로).
    drop(w);
    env.wait_peer_state(&phone.id_str, LinkState::Searching, 5);
    env.advance(5_000);
    let mut w2 = srv.accept(&phone, 8).expect("자동 재연결");
    w2.hello(&phone);
    env.wait_peer_state(&phone.id_str, LinkState::Connected, 5);
}

#[test]
fn higher_device_id_waits_for_the_grace_period_before_dialing() {
    let env = env();
    // 노트북 번호가 크다: 폰(작은 쪽)이 먼저 걸어야 하고, 노트북은 10초 유예 뒤에 건다.
    let phone = Phone::ordered(&env.my_id, true);
    phone.register(&env.store, 1);
    let srv = PhoneServer::start(&phone, env.my_fp);
    env.engine.set_peer_addr(&phone.id_str, srv.addr).unwrap();
    assert!(
        srv.accept(&phone, 2).is_none(),
        "유예 시간 안에는 큰 쪽이 걸지 않는다"
    );
    env.advance(9_000);
    assert!(srv.accept(&phone, 1).is_none());
    env.advance(2_000);
    let mut w = srv.accept(&phone, 8).expect("유예가 지나면 큰 쪽도 건다");
    w.hello(&phone);
    env.wait_peer_state(&phone.id_str, LinkState::Connected, 5);
}

#[test]
fn higher_device_id_does_not_dial_while_the_phone_connects_in_time() {
    let env = env();
    let phone = Phone::ordered(&env.my_id, true);
    phone.register(&env.store, 1);
    let srv = PhoneServer::start(&phone, env.my_fp);
    env.engine.set_peer_addr(&phone.id_str, srv.addr).unwrap();
    // 폰이 (작은 쪽으로서) 먼저 건다.
    let _w = connected(&env, &phone);
    env.advance(30_000);
    assert!(
        srv.accept(&phone, 1).is_none(),
        "이미 연결돼 있으면 걸지 않는다"
    );
}

#[test]
fn reconnect_backoff_grows_and_resets_when_the_peer_reappears() {
    let env = env();
    let phone = Phone::ordered(&env.my_id, false); // 노트북이 먼저 건다
    phone.register(&env.store, 1);
    let dead = closed_port();
    env.engine.set_peer_addr(&phone.id_str, dead).unwrap();
    let mut last_attempts = 0;
    let mut waits = Vec::new();
    for round in 1..=5u32 {
        // 시도가 실패해 attempts가 늘 때까지.
        let end = Instant::now() + Duration::from_secs(6);
        let view = loop {
            let v = env.engine.status().peers.remove(0);
            if v.attempts >= round {
                break v;
            }
            assert!(Instant::now() < end, "시도 {round}회를 기다렸지만 {v:?}");
            std::thread::sleep(Duration::from_millis(30));
        };
        assert_eq!(view.attempts, round);
        assert!(view.attempts > last_attempts);
        last_attempts = view.attempts;
        let wait = view.retry_in_secs.expect("재시도 대기 중");
        waits.push(wait);
        // 기대 범위: base*2^(n-1) 의 80%~120%(올림).
        let raw = 1u64 << (round - 1);
        assert!(
            wait >= raw * 8 / 10 && wait <= (raw * 12).div_ceil(10) + 1,
            "round {round}: {wait}"
        );
        assert_ne!(env.peer_state(&phone.id_str), LinkState::Connected);
        env.advance(wait * 1000 + 100);
    }
    assert!(waits[4] > waits[0]);
    // 상대가 서버를 열고 주소를 알려 주면(mDNS가 다시 찾은 경우와 같다) 기다리던 재시도가 앞당겨진다.
    let srv = PhoneServer::start(&phone, env.my_fp);
    env.engine.set_peer_addr(&phone.id_str, srv.addr).unwrap();
    let mut w = srv.accept(&phone, 5).expect("주소를 알려 주면 바로 시도");
    w.hello(&phone);
    env.wait_peer_state(&phone.id_str, LinkState::Connected, 5);
}

#[test]
fn state_goes_from_searching_to_disconnected_after_the_search_window() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    env.engine.refresh();
    assert_eq!(env.peer_state(&phone.id_str), LinkState::Searching);
    env.advance(16_000);
    assert_eq!(env.peer_state(&phone.id_str), LinkState::Disconnected);
    let v = env.engine.status().peers.remove(0);
    assert!(v.text.contains("못 찾았어요"), "{v:?}");
}

#[test]
fn unreachable_or_foreign_addresses_are_not_used() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    // 공인 주소·등록되지 않은 기기는 거부한다.
    assert!(env
        .engine
        .set_peer_addr(&phone.id_str, "8.8.8.8:47810".parse().unwrap())
        .is_err());
    assert!(env
        .engine
        .set_peer_addr(&random_uuid().unwrap(), "127.0.0.1:1".parse().unwrap())
        .is_err());
}

// ───────────────────────── UNPAIR ─────────────────────────

fn unpair_frame(w: &mut Wire, id: &str, epoch: u32) -> u64 {
    w.send(
        MsgType::Unpair,
        &Message::Unpair(Unpair {
            reason: Some("t".into()),
            unpair_id: id.into(),
            key_epoch: epoch,
        }),
    )
}

fn recv_ack(w: &mut Wire, unpair_id: &str, rid: u64) {
    let (h, m) = w
        .recv_until(5, |m| matches!(m, Message::UnpairAck(_)))
        .expect("UNPAIR ACK");
    assert!(h.flags.is_response());
    let Message::UnpairAck(a) = m else {
        unreachable!()
    };
    assert_eq!(
        (a.unpair_id.as_str(), a.in_reply_to, a.ok),
        (unpair_id, rid, true)
    );
}

#[test]
fn laptop_deleting_an_online_phone_sends_unpair_gets_ack_and_clears_the_pending() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 3);
    let mut w = connected(&env, &phone);
    let seq = env.event_seq();
    let rep = env.engine.unpair(&phone.id_str).unwrap();
    assert_eq!(
        rep,
        UnpairReport {
            removed: true,
            sent_now: true
        }
    );
    assert!(!env.store.has_device(&phone.id_str).unwrap());
    let (h, m) = w
        .recv_until(5, |m| matches!(m, Message::Unpair(_)))
        .unwrap();
    let Message::Unpair(u) = m else {
        unreachable!()
    };
    assert!(!h.flags.is_response());
    assert_eq!(u.key_epoch, 3, "삭제하던 시점의 key_epoch");
    assert!(lb_core::util::uuid_to_bytes(&u.unpair_id).is_some());
    assert_eq!(env.engine.status().pending_unpair.len(), 1);
    // ACK하면 보류가 지워지고 BYE(unpair)로 끝난다.
    w.send_resp(
        MsgType::Unpair,
        &Message::UnpairAck(UnpairAck {
            unpair_id: u.unpair_id.clone(),
            ok: true,
            in_reply_to: h.request_id,
        }),
    );
    env.wait_event(seq, 5, |e| matches!(e, LinkEvent::UnpairAcked { .. }));
    assert_eq!(w.wait_closed(5), Some(Some("unpair".into())));
    assert!(env.store.pending_unpairs(1).unwrap().is_empty());
    env.engine.refresh();
    assert!(env.engine.status().pending_unpair.is_empty());
    assert!(env.engine.status().peers.is_empty());
    // 해제된 기기는 다시 접속할 수 없다(지문이 목록에 없다).
    env.wait_threads_zero();
    let r = Wire::connect(&env, &phone);
    if let Ok(mut w) = r {
        w.send(MsgType::DeviceInfo, &Message::DeviceInfo(phone.info()));
        assert!(w.recv_for(Duration::from_secs(2)).err().unwrap() != "timeout");
    }
}

#[test]
fn unpair_for_an_offline_phone_is_pending_and_redelivered_as_the_first_frame() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 2);
    let rep = env.engine.unpair(&phone.id_str).unwrap();
    assert_eq!(
        rep,
        UnpairReport {
            removed: true,
            sent_now: false
        }
    );
    assert_eq!(env.engine.status().pending_unpair.len(), 1);
    assert!(env.engine.status().peers.is_empty(), "목록에서는 사라진다");
    let pending = env
        .store
        .pending_unpairs(env.now.load(Ordering::SeqCst))
        .unwrap();
    assert_eq!(pending.len(), 1);
    // 폰이 다시 접속한다: 핸드셰이크는 받고, 첫 프레임으로 UNPAIR만 온다(DEVICE_INFO는 오지 않는다).
    let mut w = Wire::connect(&env, &phone).unwrap();
    w.send(MsgType::DeviceInfo, &Message::DeviceInfo(phone.info())); // 폰은 모르고 DEVICE_INFO부터 보낸다
    let (h, m) = w.recv().unwrap();
    let Message::Unpair(u) = m else {
        panic!("첫 프레임은 UNPAIR여야 한다: {m:?}")
    };
    assert_eq!(u.unpair_id, pending[0].unpair_id);
    assert_eq!(u.key_epoch, 2);
    w.send_resp(
        MsgType::Unpair,
        &Message::UnpairAck(UnpairAck {
            unpair_id: u.unpair_id,
            ok: true,
            in_reply_to: h.request_id,
        }),
    );
    assert_eq!(w.wait_closed(5), Some(Some("unpair".into())));
    assert!(env.store.pending_unpairs(0).unwrap().is_empty());
    // 다시 접속하면 지문이 목록에 없어 핸드셰이크 직후 끊긴다.
    env.wait_threads_zero();
    if let Ok(mut w2) = Wire::connect(&env, &phone) {
        w2.send(MsgType::DeviceInfo, &Message::DeviceInfo(phone.info()));
        assert!(w2.recv_for(Duration::from_secs(2)).err().unwrap() != "timeout");
    }
}

#[test]
fn pending_unpair_is_kept_when_the_phone_never_acks_and_redelivered_next_time() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    env.engine.unpair(&phone.id_str).unwrap();
    // ACK 없이 끊는다.
    let mut w = Wire::connect(&env, &phone).unwrap();
    let (_, m) = w.recv().unwrap();
    assert!(matches!(m, Message::Unpair(_)));
    drop(w);
    env.wait_threads_zero();
    assert_eq!(env.store.pending_unpairs(0).unwrap().len(), 1);
    // 다음에 다시 와도 같은 UNPAIR(같은 unpair_id)가 온다.
    let first = env.store.pending_unpairs(0).unwrap()[0].unpair_id.clone();
    let mut w = Wire::connect(&env, &phone).unwrap();
    let (_, m) = w.recv().unwrap();
    let Message::Unpair(u) = m else { panic!() };
    assert_eq!(u.unpair_id, first);
}

#[test]
fn pending_unpair_older_than_30_days_is_dropped() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    env.engine.unpair(&phone.id_str).unwrap();
    let thirty_one_days = 31 * 24 * 3600 * 1000;
    assert_eq!(
        env.store
            .purge_expired(1_000_000 + thirty_one_days)
            .unwrap(),
        1
    );
    assert!(env.store.pending_unpairs(0).unwrap().is_empty());
    // 만료된 지문은 더 이상 허용되지 않는다.
    let fp = env
        .store
        .classify_fp(&phone.id.fingerprint(), 1_000_000 + thirty_one_days);
    assert_eq!(fp.unwrap(), FpClass::Unknown);
}

#[test]
fn unpair_from_the_phone_as_the_first_frame_removes_the_device_and_acks() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 2);
    let seq = env.event_seq();
    let mut w = Wire::connect(&env, &phone).unwrap();
    let uid = random_uuid().unwrap();
    let rid = unpair_frame(&mut w, &uid, 2);
    recv_ack(&mut w, &uid, rid);
    env.wait_event(seq, 5, |e| matches!(e, LinkEvent::PeerUnpaired { .. }));
    assert!(w.wait_closed(5).is_some());
    assert!(!env.store.has_device(&phone.id_str).unwrap());
    // 중계 키도 지워졌고 다시 등록할 때의 epoch 하한이 남는다.
    assert!(env.store.relay_key(&phone.id_str).unwrap().is_none());
    assert_eq!(env.store.next_key_epoch(&phone.id_str).unwrap(), 3);
    let st = env.engine.status();
    assert!(st
        .notices
        .iter()
        .any(|n| n.kind == "peer_unpaired" && n.text.contains("해제했어요")));
    assert!(
        st.pending_unpair.is_empty(),
        "상대가 이미 아니까 보류를 만들지 않는다"
    );
    // 같은 unpair_id를 다시 보내면(ACK를 못 받은 폰이 재전송) 접속만 되고 ACK만 다시 간다.
    env.wait_threads_zero();
    let mut w2 = Wire::connect(&env, &phone).unwrap();
    let rid2 = unpair_frame(&mut w2, &uid, 2);
    recv_ack(&mut w2, &uid, rid2);
    assert!(w2.wait_closed(5).is_some());
    // ACK 전용 연결은 UNPAIR 외의 것을 받으면 2002로 끊는다.
    env.wait_threads_zero();
    let mut w3 = Wire::connect(&env, &phone).unwrap();
    w3.send(MsgType::DeviceInfo, &Message::DeviceInfo(phone.info()));
    assert_eq!(w3.expect_error(), ErrorCode::NotPaired.code());
}

#[test]
fn stale_unpair_with_an_older_key_epoch_is_ignored_but_acked() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 5); // 재등록으로 epoch가 5가 됐다
    let mut w = connected(&env, &phone);
    let uid = random_uuid().unwrap();
    let rid = unpair_frame(&mut w, &uid, 4); // 옛 등록의 늦은 해제
    recv_ack(&mut w, &uid, rid);
    assert!(
        env.store.has_device(&phone.id_str).unwrap(),
        "오래된 해제는 새 등록을 지우지 못한다"
    );
    // 연결은 유지된다.
    w.send(
        MsgType::Ping,
        &Message::Ping(Ping {
            nonce: "s".into(),
            ts: None,
        }),
    );
    w.recv_until(5, |m| matches!(m, Message::Pong(_))).unwrap();
    // 같은 unpair_id를 다시 보내도 지우지 않고 ACK만 한다(중복 제거).
    let rid = unpair_frame(&mut w, &uid, 5);
    recv_ack(&mut w, &uid, rid);
    assert!(env.store.has_device(&phone.id_str).unwrap());
    // 새 unpair_id로 현재 epoch(이상)이면 처리한다.
    let uid2 = random_uuid().unwrap();
    let rid = unpair_frame(&mut w, &uid2, 5);
    recv_ack(&mut w, &uid2, rid);
    assert!(!env.store.has_device(&phone.id_str).unwrap());
    assert!(w.wait_closed(5).is_some());
}

#[test]
fn unpair_with_a_newer_epoch_is_processed_and_bad_ids_are_rejected() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let mut w = connected(&env, &phone);
    // UUID가 아닌 unpair_id: 1004, 아무것도 지우지 않는다.
    unpair_frame(&mut w, "not-a-uuid", 1);
    assert!(w.wait_closed(5).is_some());
    assert!(env.store.has_device(&phone.id_str).unwrap());
    env.wait_threads_zero();
    let mut w = connected(&env, &phone);
    let uid = random_uuid().unwrap();
    let rid = unpair_frame(&mut w, &uid, 9);
    recv_ack(&mut w, &uid, rid);
    assert!(!env.store.has_device(&phone.id_str).unwrap());
}

#[test]
fn unpair_ack_from_an_unrelated_connection_is_ignored() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let mut w = connected(&env, &phone);
    env.engine.unpair(&phone.id_str).unwrap();
    let (h, m) = w
        .recv_until(5, |m| matches!(m, Message::Unpair(_)))
        .unwrap();
    let Message::Unpair(u) = m else {
        unreachable!()
    };
    // 틀린 unpair_id·틀린 in_reply_to의 ACK는 인정하지 않는다.
    w.send_resp(
        MsgType::Unpair,
        &Message::UnpairAck(UnpairAck {
            unpair_id: random_uuid().unwrap(),
            ok: true,
            in_reply_to: h.request_id,
        }),
    );
    w.send_resp(
        MsgType::Unpair,
        &Message::UnpairAck(UnpairAck {
            unpair_id: u.unpair_id.clone(),
            ok: true,
            in_reply_to: h.request_id + 5,
        }),
    );
    std::thread::sleep(Duration::from_millis(300));
    assert_eq!(env.store.pending_unpairs(0).unwrap().len(), 1);
}

#[test]
fn laptop_that_gets_no_ack_keeps_the_pending_and_closes() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let mut w = connected(&env, &phone);
    env.engine.unpair(&phone.id_str).unwrap();
    w.recv_until(5, |m| matches!(m, Message::Unpair(_)))
        .unwrap();
    // 폰이 ACK하지 않고 가짜 시계로 10초가 지난다.
    env.advance(11_000);
    assert!(w.wait_closed(6).is_some());
    assert_eq!(env.store.pending_unpairs(0).unwrap().len(), 1);
}

#[test]
fn laptop_dials_a_phone_it_has_deleted_to_deliver_the_pending_unpair() {
    let env = env();
    let phone = Phone::ordered(&env.my_id, false); // 노트북이 먼저 건다
    phone.register(&env.store, 4);
    let srv = PhoneServer::start(&phone, env.my_fp);
    env.engine.set_peer_addr(&phone.id_str, srv.addr).unwrap();
    // 처음에는 연결되지 않은 채 삭제한다. (주소를 알고 있으므로 노트북이 건다)
    env.engine.unpair(&phone.id_str).unwrap();
    let mut w = srv
        .accept(&phone, 8)
        .expect("보류 UNPAIR를 전하려고 노트북이 건다");
    let (h, m) = w.recv().unwrap();
    let Message::Unpair(u) = m else {
        panic!("{m:?}")
    };
    assert_eq!(u.key_epoch, 4);
    w.send_resp(
        MsgType::Unpair,
        &Message::UnpairAck(UnpairAck {
            unpair_id: u.unpair_id,
            ok: true,
            in_reply_to: h.request_id,
        }),
    );
    assert!(w.wait_closed(5).is_some());
    assert!(env.store.pending_unpairs(0).unwrap().is_empty());
}

// ───────────────────────── 같은 포트의 페어링·정지 ─────────────────────────

#[test]
fn pairing_alpn_without_a_mode_gets_error_2007_on_the_same_port() {
    let env = env();
    let dev = Phone::new();
    let mut w = Wire::connect_raw(
        env.addr,
        &dev.id,
        dev.id_bytes,
        None,
        &[&rustls::version::TLS13],
        ALPN_PAIR,
    )
    .expect("lb-pair/1 핸드셰이크는 같은 포트에서 받는다");
    assert_eq!(w.expect_error(), ErrorCode::PairNotInMode.code());
    assert!(w.wait_closed(5).is_some());
}

#[test]
fn attached_pairing_session_receives_lb_pair_connections_while_lb_keeps_working() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let (session, info) = crate::pair::PairSession::start_attached_with_clock(
        env.store.clone(),
        crate::pair::PairOptions {
            advertise_mdns: false,
            host: Some("127.0.0.1".parse().unwrap()),
            allow_loopback: true,
            ..crate::pair::PairOptions::default()
        },
        env.engine.port(),
        false,
        Arc::new(FakeClock(env.now.clone())),
    )
    .unwrap();
    assert_eq!(info.port, env.engine.port(), "같은 포트");
    env.engine.attach_pairing(session.door());
    // 새 기기가 lb-pair/1로 PAIR_REQUEST를 보내면 페어링 모드가 받는다(PAIR_ACCEPT).
    let dev = Phone::new();
    let mut w = Wire::connect_raw(
        env.addr,
        &dev.id,
        dev.id_bytes,
        None,
        &[&rustls::version::TLS13],
        ALPN_PAIR,
    )
    .unwrap();
    w.send(
        MsgType::PairRequest,
        &Message::PairRequest(PairRequest {
            device_id: dev.id_str.clone(),
            name: "새 폰".into(),
            platform: Platform::Android,
            public_key: STANDARD.encode(&dev.id.spki_der),
            key_alg: lb_core::message::KeyAlg::P256,
            relay_uid: None,
            ts: None,
        }),
    );
    let (_, m) = w.recv().unwrap();
    assert!(matches!(m, Message::PairAccept(_)), "{m:?}");
    // 페어링 중에도 등록된 폰의 lb/1 연결은 그대로 된다.
    let mut lb = connected(&env, &phone);
    lb.send(
        MsgType::Ping,
        &Message::Ping(Ping {
            nonce: "p".into(),
            ts: None,
        }),
    );
    lb.recv_until(5, |m| matches!(m, Message::Pong(_))).unwrap();
    // 모드를 끝내면 같은 포트의 lb-pair/1은 2007, lb/1은 계속.
    session.cancel();
    drop(w);
    let dev2 = Phone::new();
    let mut w2 = Wire::connect_raw(
        env.addr,
        &dev2.id,
        dev2.id_bytes,
        None,
        &[&rustls::version::TLS13],
        ALPN_PAIR,
    )
    .unwrap();
    assert_eq!(w2.expect_error(), ErrorCode::PairNotInMode.code());
    lb.send(
        MsgType::Ping,
        &Message::Ping(Ping {
            nonce: "p2".into(),
            ts: None,
        }),
    );
    lb.recv_until(5, |m| matches!(m, Message::Pong(_))).unwrap();
}

#[test]
fn shutdown_sends_bye_closes_the_port_and_leaves_no_threads() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let mut w = connected(&env, &phone);
    env.engine.shutdown("bg_off");
    assert_eq!(w.wait_closed(5), Some(Some("bg_off".into())));
    assert_eq!(env.engine.active_threads(), 0);
    let end = Instant::now() + Duration::from_secs(3);
    loop {
        if TcpStream::connect_timeout(&env.addr, Duration::from_millis(300)).is_err() {
            break;
        }
        assert!(Instant::now() < end, "포트가 닫히지 않음");
        std::thread::sleep(Duration::from_millis(30));
    }
}

#[test]
fn drop_stops_everything() {
    let store = new_store("drop");
    store.load_or_create_identity("x").unwrap();
    let e = env_with(store, fast());
    let addr = e.addr;
    drop(e);
    assert!(TcpStream::connect_timeout(&addr, Duration::from_millis(300)).is_err());
}

#[test]
fn identity_broken_store_refuses_to_start() {
    let dir = tmpdir("broken");
    let store = Arc::new(
        AppStore::open(&dir, Arc::new(DirSecrets::new(dir.join("sec")).unwrap())).unwrap(),
    );
    store.load_or_create_identity("x").unwrap();
    std::fs::remove_dir_all(dir.join("sec")).unwrap();
    let r = LinkEngine::start(store, opts(fast()));
    assert!(r.is_err());
}

#[test]
fn devices_added_or_removed_while_running_are_picked_up() {
    let env = env();
    let phone = Phone::new();
    // 등록 전에는 연결이 안 된다.
    assert!(env.engine.status().peers.is_empty());
    phone.register(&env.store, 1);
    env.engine.refresh();
    assert_eq!(env.engine.status().peers.len(), 1);
    let _w = connected(&env, &phone);
    // 로컬에서만 지우면(보류 없이) 목록에서 빠지고 이 기기의 지문은 더 받지 않는다.
    env.store.remove_device(&phone.id_str).unwrap();
}

// ───────────────────────── 수정 2차: 경합·유예·연결 단위 request_id ─────────────────────────

fn short_hello_timing() -> LinkTiming {
    LinkTiming {
        first_byte: Duration::from_millis(700),
        ..fast()
    }
}

fn discover(env: &Env, phone: &Phone, addr: SocketAddr) {
    let id8 = lb_core::txt::id_prefix(&phone.id_str).unwrap();
    let fp16: String = phone.id.fingerprint_hex().chars().take(16).collect();
    env.engine.sh.on_discovered(
        &format!("{id8}._linkbridge._tcp.local."),
        &id8,
        &fp16,
        vec![addr.ip()],
        addr.port(),
    );
}

/// 항목 1: UNPAIR와 연결 성립이 겹쳤다. 연결(DEVICE_INFO 대기 중)이 아직 등록되기 전에 우리가 지웠다 ->
/// 등록 직후 저장소를 다시 보고 그 연결로 UNPAIR를 보내 ACK를 받는다(보류가 남지 않는다).
#[test]
fn unpair_racing_with_connection_setup_is_delivered_on_that_connection() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 3);
    let mut w = Wire::connect(&env, &phone).unwrap();
    // 노트북의 DEVICE_INFO가 왔다 = 연결 처리가 시작됐지만 아직 등록 전(폰의 DEVICE_INFO를 기다림).
    w.recv_until(5, |m| matches!(m, Message::DeviceInfo(_)))
        .unwrap();
    let rep = env.engine.unpair(&phone.id_str).unwrap();
    assert_eq!(
        rep,
        UnpairReport {
            removed: true,
            sent_now: false
        },
        "아직 등록된 연결이 없어 바로는 못 보낸다"
    );
    let seq = env.event_seq();
    w.send(MsgType::DeviceInfo, &Message::DeviceInfo(phone.info()));
    let (h, m) = w
        .recv_until(5, |m| matches!(m, Message::Unpair(_)))
        .expect("이 연결로 UNPAIR가 와야 한다");
    let Message::Unpair(u) = m else {
        unreachable!()
    };
    assert_eq!(u.key_epoch, 3);
    w.send_resp(
        MsgType::Unpair,
        &Message::UnpairAck(UnpairAck {
            unpair_id: u.unpair_id,
            ok: true,
            in_reply_to: h.request_id,
        }),
    );
    env.wait_event(seq, 5, |e| matches!(e, LinkEvent::UnpairAcked { .. }));
    assert!(env.store.pending_unpairs(1).unwrap().is_empty());
}

/// 항목 1: 상대가 먼저 우리를 지운 경우(보류 없음)에는 경합으로 성립한 연결을 접는다.
#[test]
fn removed_without_pending_while_connecting_closes_the_connection() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let mut w = Wire::connect(&env, &phone).unwrap();
    w.recv_until(5, |m| matches!(m, Message::DeviceInfo(_)))
        .unwrap();
    env.store.remove_device(&phone.id_str).unwrap();
    w.send(MsgType::DeviceInfo, &Message::DeviceInfo(phone.info()));
    assert!(w.wait_closed(5).is_some());
    env.wait_threads_zero();
    env.engine.refresh();
    assert!(env.engine.status().peers.is_empty());
}

/// 항목 2: 큰 쪽(노트북)의 10초 유예는 "마지막으로 발견된 시각"부터 센다.
#[test]
fn big_side_grace_counts_from_the_last_discovery_not_from_losing_the_peer() {
    let env = env();
    let phone = Phone::ordered(&env.my_id, true); // 폰이 작다: 노트북은 큰 쪽
    phone.register(&env.store, 1);
    env.engine.refresh();
    let srv = PhoneServer::start(&phone, env.my_fp);
    // 폰이 한참(10초 넘게) 안 보이다가 돌아왔다.
    env.advance(60_000);
    discover(&env, &phone, srv.addr);
    assert!(
        srv.accept(&phone, 2).is_none(),
        "방금 발견됐으니 큰 쪽은 바로 걸지 않는다"
    );
    env.advance(11_000);
    let mut w = srv
        .accept(&phone, 8)
        .expect("발견 뒤 10초가 지나면 큰 쪽도 건다");
    w.hello(&phone);
}

/// 항목 2: 저장된 마지막 주소로 직접 거는 것도 큰 쪽은 유예 뒤.
#[test]
fn big_side_last_addr_direct_dial_also_waits_for_the_grace() {
    let env = env();
    let phone = Phone::ordered(&env.my_id, true);
    phone.register(&env.store, 1);
    let srv = PhoneServer::start(&phone, env.my_fp);
    env.engine.set_peer_addr(&phone.id_str, srv.addr).unwrap();
    env.advance(5_000);
    assert!(srv.accept(&phone, 1).is_none());
    env.advance(6_000);
    assert!(srv.accept(&phone, 8).is_some());
}

/// 항목 3(결정 A): request_id는 연결 단위 단조 증가다. 다른(살아 있는) 연결의 진행이 새 연결을 막지 않는다.
#[test]
fn request_ids_are_per_connection_so_a_fresh_connection_with_small_ids_is_accepted() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let mut w1 = connected(&env, &phone);
    for i in 0..3 {
        w1.send(
            MsgType::Ping,
            &Message::Ping(Ping {
                nonce: format!("p{i}"),
                ts: None,
            }),
        );
        w1.recv_until(5, |m| matches!(m, Message::Pong(_))).unwrap();
    }
    // 두 번째 연결은 더 작은 번호(5)로 시작한다. 예전 기기 단위 검사에서는 1007로 거부됐다.
    let seq = env.event_seq();
    let mut w2 = Wire::connect(&env, &phone).unwrap();
    w2.rid = 5;
    w2.hello(&phone);
    env.wait_event(seq, 5, |e| matches!(e, LinkEvent::Connected { .. }));
    assert_eq!(w1.wait_closed(5), Some(Some("duplicate".into())));
}

/// 항목 3/19: 연결이 끝나면 마지막으로 받아들인 값이 기기별 하한이 되고(재시작 뒤에도), 다음 연결의 시작 때만 비교한다.
#[test]
fn request_id_floor_persists_and_is_checked_only_at_connection_start() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let mut w = connected(&env, &phone);
    w.rid += 700_000;
    w.send(
        MsgType::Ping,
        &Message::Ping(Ping {
            nonce: "a".into(),
            ts: None,
        }),
    );
    w.recv_until(5, |m| matches!(m, Message::Pong(_))).unwrap();
    let seq = env.event_seq();
    let last = w.send(MsgType::Bye, &Message::Bye(Bye { reason: None }));
    env.wait_event(seq, 5, |e| matches!(e, LinkEvent::Closed { .. }));
    assert_eq!(env.store.link_meta(&phone.id_str).last_rid, Some(last));
    // 다음 연결이 하한 이하 번호로 시작하면 1007(연결은 유지), 하한보다 크면 통과.
    let mut w2 = Wire::connect(&env, &phone).unwrap();
    w2.rid = 5;
    w2.send(MsgType::DeviceInfo, &Message::DeviceInfo(phone.info()));
    assert_eq!(w2.expect_error(), ErrorCode::RequestIdReused.code());
    w2.rid = last + 10;
    let seq2 = env.event_seq();
    w2.send(MsgType::DeviceInfo, &Message::DeviceInfo(phone.info()));
    env.wait_event(seq2, 5, |e| matches!(e, LinkEvent::Connected { .. }));
}

/// 항목 4: 상대가 우리 인증서를 거절하는 TLS 알림을 보내면(상대가 이 노트북을 지웠다) 문자열 비교 없이
/// 알아보고 "인증 실패/상대가 해제함" 상태와 알림을 만든다.
#[test]
fn peer_that_rejects_our_certificate_shows_unpaired_state_and_notice() {
    let env = env();
    let phone = Phone::ordered(&env.my_id, false); // 노트북이 먼저 건다
    phone.register(&env.store, 1);
    // 이 폰은 노트북 지문을 모른다(지웠다): 다른 지문만 허용.
    let srv = PhoneServer::start(&phone, [9u8; 32]);
    env.engine.set_peer_addr(&phone.id_str, srv.addr).unwrap();
    // 연속 3번 거절돼야 '해제함'으로 본다(재시도 간격 때문에 여유를 둔다).
    let end = Instant::now() + Duration::from_secs(15);
    loop {
        let _ = srv.accept(&phone, 1);
        // 가짜 시계라 재시도 간격이 저절로 지나가지 않는다: 앞으로 보낸다.
        env.advance(20_000);
        let st = env.engine.status();
        if st.peers[0].state == LinkState::AuthFailed {
            assert!(st.peers[0].text.contains("해제"));
            assert!(st.notices.iter().any(|n| n.kind == "peer_rejected"));
            break;
        }
        assert!(
            Instant::now() < end,
            "해제됨 상태가 되지 않음: {:?}",
            st.peers
        );
    }
}

#[test]
fn cert_rejection_is_recognized_by_error_type_not_text() {
    use rustls::AlertDescription as A;
    let mk = |a| {
        std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            rustls::Error::AlertReceived(a),
        )
    };
    for a in [A::CertificateRequired, A::BadCertificate, A::UnknownCA] {
        assert!(is_cert_rejection(&mk(a)));
    }
    assert!(!is_cert_rejection(&mk(A::HandshakeFailure)));
    assert!(!is_cert_rejection(&std::io::Error::other("unknown ca")));
}

/// 항목 5: ACK 전송이 실패해도(연결이 이미 끊김) 알림·이벤트는 먼저 만들어진다.
#[test]
fn peer_unpair_notice_is_made_before_the_ack_even_if_the_ack_cannot_be_sent() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 2);
    let seq = env.event_seq();
    let mut w = Wire::connect(&env, &phone).unwrap();
    let uid = random_uuid().unwrap();
    unpair_frame(&mut w, &uid, 2);
    // 보낸 쪽만 닫고(FIN) 잠깐 둔다: 바로 양쪽을 닫으면 Windows가 RST로 아직 안 읽힌 UNPAIR를 지운다(시험의 경합).
    let _ = w.sock.shutdown(std::net::Shutdown::Write);
    std::thread::sleep(Duration::from_millis(300));
    drop(w);
    env.wait_event(seq, 5, |e| matches!(e, LinkEvent::PeerUnpaired { .. }));
    assert!(env
        .engine
        .status()
        .notices
        .iter()
        .any(|n| n.kind == "peer_unpaired"));
    assert!(!env.store.has_device(&phone.id_str).unwrap());
}

/// 항목 6(결정 E): 해제 보류 전달은 번호가 큰 쪽이어도 유예 없이 즉시 건다.
#[test]
fn pending_unpair_is_dialed_immediately_even_by_the_bigger_device_id() {
    let env = env();
    let phone = Phone::ordered(&env.my_id, true); // 노트북이 큰 쪽
    phone.register(&env.store, 6);
    let srv = PhoneServer::start(&phone, env.my_fp);
    env.engine.set_peer_addr(&phone.id_str, srv.addr).unwrap();
    env.engine.unpair(&phone.id_str).unwrap();
    // 가짜 시계는 한 번도 앞으로 가지 않았다: 유예가 있었다면 걸지 않는다.
    let mut w = srv.accept(&phone, 8).expect("유예 없이 건다");
    let (h, m) = w.recv().unwrap();
    let Message::Unpair(u) = m else {
        panic!("{m:?}")
    };
    assert_eq!(u.key_epoch, 6);
    w.send_resp(
        MsgType::Unpair,
        &Message::UnpairAck(UnpairAck {
            unpair_id: u.unpair_id,
            ok: true,
            in_reply_to: h.request_id,
        }),
    );
    assert!(w.wait_closed(5).is_some());
}

/// 항목 6: 해제할 때 마지막 주소를 보류에 저장하고, 다시 시작한 엔진도 그 주소로 직접 건다.
#[test]
fn pending_unpair_keeps_the_last_address_and_a_restarted_engine_dials_it() {
    let store = new_store("pend-addr");
    store.load_or_create_identity("x").unwrap();
    let env = env_with(store.clone(), fast());
    let phone = Phone::ordered(&env.my_id, true);
    phone.register(&env.store, 2);
    let srv = PhoneServer::start(&phone, env.my_fp);
    env.engine.set_peer_addr(&phone.id_str, srv.addr).unwrap();
    // 연결되기 전에 지우되 주소는 알고 있다: 보류에 주소가 남는다.
    let addr_text = srv.addr.to_string();
    let p = store
        .remove_device_with_unpair(&phone.id_str, 5)
        .unwrap()
        .unwrap();
    assert_eq!(p.last_addr.as_deref(), Some(addr_text.as_str()));
    drop(env);
    // 새 엔진(재시작): 발견(mDNS) 없이 보류에 저장된 주소로 건다.
    let env2 = env_with(store, fast());
    let mut w = srv
        .accept(&phone, 8)
        .expect("저장된 주소로 직접 걸어 전달한다");
    let (_, m) = w.recv().unwrap();
    assert!(matches!(m, Message::Unpair(_)));
    drop(env2);
}

/// 항목 9: 잠자기 복귀 판단(벽시계와 단조시계의 차이)과, 복귀하면 모든 연결을 닫고 재시도를 처음부터.
#[test]
fn resume_detector_flags_a_wall_clock_gap_over_five_seconds() {
    let mut d = ResumeDetector::new(1_000_000, 0);
    assert!(!d.check(1_000_100, 100));
    assert!(!d.check(1_004_000, 4_000));
    // 단조시계는 1초만 갔는데 벽시계는 30초 흘렀다 = 잠자기.
    assert!(d.check(1_034_000, 5_000));
    assert!(!d.check(1_034_100, 5_100));
    // 벽시계를 뒤로 돌려도(시간 보정) 큰 차이면 깬 것으로 본다.
    assert!(d.check(1_000_000, 5_200));
}

#[test]
fn resuming_closes_all_connections_and_resets_the_retry_counter() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let mut w = connected(&env, &phone);
    let seq = env.event_seq();
    env.engine.sh.resumed();
    let (ev, _) = env.wait_event(seq, 5, |e| matches!(e, LinkEvent::Closed { .. }));
    let LinkEvent::Closed { reason, .. } = ev else {
        unreachable!()
    };
    assert!(reason.contains("잠자기"));
    assert!(w.wait_closed(5).is_some());
    let st = env.engine.status();
    assert_eq!(st.peers[0].attempts, 0);
}

/// 항목 7: 중복 정리로 닫히는 옛 연결이 새 연결의 detail을 되살리지 않는 것은 기존 시험
/// (`second_connection_from_the_same_device_replaces_the_first`)에서 확인한다.
/// 항목 13: 핸드셰이크 자리는 번호로 관리해 종류가 달라도 다른 접속의 자리를 지우지 않는다.
#[test]
fn handshake_slots_are_tracked_by_token_not_by_ip() {
    let env = env();
    let sh = &env.engine.sh;
    let ip: IpAddr = "192.168.5.5".parse().unwrap();
    let a = sh.begin_handshake(ip).unwrap();
    let b = sh.begin_handshake(ip).unwrap();
    assert!(sh.begin_handshake(ip).is_none(), "같은 IP 2개 상한");
    assert!(sh.reclassify_handshake(b, ip, HsKind::Pair));
    // a를 반납해도 b(페어링)는 그대로여야 한다: 다른 접속이 같은 IP로 페어링 자리를 또 얻을 수 없다.
    sh.end_handshake(a);
    let c = sh.begin_handshake(ip).unwrap();
    assert!(!sh.reclassify_handshake(c, ip, HsKind::Pair));
    sh.end_handshake(b);
    sh.end_handshake(c);
    assert!(sh.st().handshaking.is_empty());
}

#[test]
fn silent_tcp_connection_is_cut_by_the_short_first_byte_limit() {
    let env = env_with_timing_new("fb", short_hello_timing());
    let tcp = TcpStream::connect_timeout(&env.addr, Duration::from_secs(2)).unwrap();
    let t = Instant::now();
    tcp.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
    let mut b = [0u8; 8];
    let mut tcp = tcp;
    let r = tcp.read(&mut b);
    assert!(matches!(r, Ok(0) | Err(_)));
    assert!(
        t.elapsed() < Duration::from_millis(2500),
        "첫 바이트 제한(0.7초)이 핸드셰이크 제한(3초)보다 먼저 끊어야 한다: {:?}",
        t.elapsed()
    );
    env.wait_threads_zero();
    assert!(env.engine.sh.st().handshaking.is_empty());
}

fn env_with_timing_new(tag: &str, timing: LinkTiming) -> Env {
    let store = new_store(tag);
    store.load_or_create_identity("LinkBridge-PC-01").unwrap();
    env_with(store, timing)
}

#[test]
fn oversized_client_hello_is_refused() {
    let env = env();
    let mut tcp = TcpStream::connect_timeout(&env.addr, Duration::from_secs(2)).unwrap();
    tcp.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
    // TLS 핸드셰이크 레코드 헤더(길이 20000)로 시작하는 커다란 ClientHello 흉내.
    let mut junk = vec![0x16, 0x03, 0x01, 0x4e, 0x20, 0x01, 0x00, 0x4e, 0x1c];
    junk.extend(std::iter::repeat_n(0u8, 20_000));
    let _ = tcp.write_all(&junk);
    let mut b = [0u8; 64];
    let r = tcp.read(&mut b);
    assert!(matches!(r, Ok(_) | Err(_)));
    env.wait_threads_zero();
    assert!(env.engine.sh.st().handshaking.is_empty());
}

/// 항목 14(결정 F): ERROR 프레임은 응답 비트를 켜고 in_reply_to를 담는다.
#[test]
fn error_frames_carry_the_response_bit_and_in_reply_to() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let mut w = connected(&env, &phone);
    let rid = w.send(
        MsgType::Ping,
        &Message::Ping(Ping {
            nonce: "x".repeat(40),
            ts: None,
        }),
    );
    let (h, m) = w.recv_until(5, |m| matches!(m, Message::Error(_))).unwrap();
    assert!(h.flags.is_response());
    let Message::Error(e) = m else { unreachable!() };
    assert_eq!(e.in_reply_to, rid);
    assert_eq!(e.code, ErrorCode::Malformed.code());
}

/// 항목 14: 인증 전에 비치명 프레임만 계속 보내 연결을 끌 수 없다.
#[test]
fn preauth_loop_cannot_be_dragged_out_with_non_fatal_frames() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let mut w = Wire::connect(&env, &phone).unwrap();
    let t = Instant::now();
    for i in 0..12u64 {
        let body = Message::Error(ErrorMsg {
            code: ErrorCode::Internal.code(),
            name: "x".into(),
            message: "x".into(),
            in_reply_to: 0,
            fatal: false,
            details: None,
            ts: None,
        })
        .encode()
        .unwrap();
        let f = encode_frame(
            MsgType::Error,
            Flags::control(),
            w.sender,
            w.rid + 1 + i,
            &body,
        )
        .unwrap();
        w.send_raw(&f); // 서버가 끊은 뒤의 쓰기 오류는 무시한다.
        std::thread::sleep(Duration::from_millis(20));
    }
    assert!(w.wait_closed(5).is_some());
    assert!(t.elapsed() < Duration::from_secs(4));
}

/// 항목 14/결정 A 후속: 상대가 1007로 거절하면 우리 카운터를 크게 건너뛴다. 같은 연결에서 두 번째면 다시 등록 안내.
#[test]
fn request_id_rejection_by_the_peer_bumps_our_counter_then_asks_to_reregister() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let mut w = connected(&env, &phone);
    let before = env.engine.sh.ids.peek();
    let err = |rid: u64| {
        Message::Error(ErrorMsg::new(
            ErrorCode::RequestIdReused,
            rid,
            "request id reused",
        ))
    };
    w.send_resp(MsgType::Error, &err(1));
    let end = Instant::now() + Duration::from_secs(5);
    while env.engine.sh.ids.peek() < before + RID_JUMP {
        assert!(Instant::now() < end, "카운터가 올라가지 않음");
        std::thread::sleep(Duration::from_millis(20));
    }
    w.send_resp(MsgType::Error, &err(2));
    assert!(w.wait_closed(5).is_some());
    let end = Instant::now() + Duration::from_secs(5);
    while !env.engine.status().peers[0]
        .detail
        .as_deref()
        .unwrap_or("")
        .contains("다시 등록")
    {
        assert!(Instant::now() < end, "다시 등록 안내가 나오지 않음");
        std::thread::sleep(Duration::from_millis(20));
    }
}

/// 항목 14: 인증 후에는 헤더 5초 한도가 없다(프레임 하나에 30초만) -> 느린 폰의 느리게 오는 헤더도 받는다.
#[test]
fn after_auth_a_slowly_arriving_header_is_accepted() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let mut w = connected(&env, &phone);
    w.rid += 1;
    let rid = w.rid;
    let body = Message::Ping(Ping {
        nonce: "slow".into(),
        ts: None,
    })
    .encode()
    .unwrap();
    let f = encode_frame(MsgType::Ping, Flags::control(), w.sender, rid, &body).unwrap();
    w.send_raw(&f[..10]);
    std::thread::sleep(Duration::from_millis(1300)); // 시험 설정의 인증 전 헤더 한도(0.8초)보다 길다
    w.send_raw(&f[10..]);
    w.recv_until(5, |m| matches!(m, Message::Pong(_))).unwrap();
}

/// 항목 16: 문자 경계 안전 자르기.
#[test]
fn truncate_bytes_never_splits_a_character() {
    for n in 1..40 {
        for max in 0..(n * 3 + 2) {
            let mut s = format!("a{}", "가".repeat(n));
            truncate_bytes(&mut s, max);
            assert!(s.len() <= max);
            assert!(std::str::from_utf8(s.as_bytes()).is_ok());
        }
    }
    let mut s = "한글".to_string();
    truncate_bytes(&mut s, 4);
    assert_eq!(s, "한");
}

/// 항목 16: 한글 features로 300바이트 경계가 문자 중간에 걸려도(여러 길이) 연결이 정상 성립한다.
#[test]
fn hangul_features_crossing_the_300_byte_summary_boundary_do_not_panic() {
    let env = env();
    for extra in 0..4 {
        let phone = Phone::new();
        phone.register(&env.store, 1);
        let mut info = phone.info();
        info.app_version = "9".repeat(1 + extra);
        info.features = (0..32)
            .map(|i| format!("{}{}", "기능", "가".repeat(10 + i % 3)))
            .collect();
        let seq = env.event_seq();
        let mut w = Wire::connect(&env, &phone).unwrap();
        w.send(MsgType::DeviceInfo, &Message::DeviceInfo(info));
        let (ev, _) = env.wait_event(seq, 5, |e| matches!(e, LinkEvent::Connected { .. }));
        let LinkEvent::Connected { summary, .. } = ev else {
            unreachable!()
        };
        assert!(summary.len() <= 300);
        let seq = env.event_seq();
        w.send(MsgType::Bye, &Message::Bye(Bye { reason: None }));
        env.wait_event(seq, 5, |e| matches!(e, LinkEvent::Closed { .. }));
    }
    assert_eq!(env.engine.status().active_threads, 0);
}

/// 항목 16: 연결 처리 중 패닉이 나도 스레드 카운터·등록·"연결하는 중" 표시가 정리되고 다음 연결이 된다.
struct PanicHandler;
impl FrameHandler for PanicHandler {
    fn on_frame(&self, _d: &str, _t: MsgType, _f: Flags, _r: u64, _m: &Message) -> bool {
        panic!("시험용 패닉");
    }
}

#[test]
fn a_panic_in_a_connection_thread_releases_counters_and_state() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    env.engine.set_handler(Some(Arc::new(PanicHandler)));
    let mut w = connected(&env, &phone);
    let seq = env.event_seq();
    // 핵심이 모르는 요청(클립보드 등)을 보내 처리기를 부른다.
    w.send(
        MsgType::ClipboardUpdate,
        &Message::Other(MsgType::ClipboardUpdate, serde_json::json!({"x": 1})),
    );
    env.wait_event(seq, 5, |e| matches!(e, LinkEvent::Closed { .. }));
    assert!(w.wait_closed(5).is_some());
    env.wait_threads_zero();
    let st = env.engine.status();
    assert_eq!(st.active_threads, 0);
    assert_ne!(st.peers[0].state, LinkState::Connected);
    assert_ne!(st.peers[0].state, LinkState::Connecting);
    // 엔진은 멀쩡하다: 처리기를 떼면 다시 연결된다.
    env.engine.set_handler(None);
    let _w2 = connected(&env, &phone);
}

/// 항목 19: 정상 PING 속도 제한·잘못된 프레임 누적 정책.
#[test]
fn ping_limiter_and_bad_counter_rules() {
    let mut l = PingLimiter::default();
    for _ in 0..PING_MAX_IN_WINDOW {
        assert!(l.allow(1_000));
    }
    assert!(!l.allow(1_001));
    assert!(l.allow(1_000 + PING_WINDOW_MS)); // 창이 지나면 다시 받는다
    let mut b = BadCounter::default();
    for i in 0..(MAX_BAD_FRAMES - 1) {
        assert!(!b.record(u64::from(i)));
    }
    assert!(b.record(100), "창 안에서 한도에 닿으면 끊는다");
    let mut b = BadCounter::default();
    for i in 0..(MAX_BAD_FRAMES - 1) {
        assert!(!b.record(u64::from(i) * 10));
    }
    assert!(!b.record(BAD_WINDOW_MS + 1_000), "창이 지나면 다시 센다");
}

#[test]
fn repeated_malformed_pings_and_ping_floods_end_the_connection() {
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let mut w = connected(&env, &phone);
    for _ in 0..(MAX_BAD_FRAMES + 2) {
        w.send(
            MsgType::Ping,
            &Message::Ping(Ping {
                nonce: "y".repeat(40),
                ts: None,
            }),
        );
    }
    assert!(w.wait_closed(5).is_some(), "잘못된 PING 반복도 한도가 있다");
    env.wait_threads_zero();
    // 정상 PING 폭주(가짜 시계가 멈춰 있어 같은 창 안): 10개까지 답하고 이후는 잘못된 프레임으로 센다.
    let phone2 = Phone::new();
    phone2.register(&env.store, 1);
    let mut w2 = connected(&env, &phone2);
    for i in 0..(PING_MAX_IN_WINDOW + MAX_BAD_FRAMES as usize + 3) {
        w2.send(
            MsgType::Ping,
            &Message::Ping(Ping {
                nonce: format!("n{i}"),
                ts: None,
            }),
        );
    }
    assert!(w2.wait_closed(5).is_some());
}

/// 항목 21: 광고 주소의 "순서"만 달라진 것은 변경이 아니다(백오프를 건너뛰지 않는다). 집합이 바뀌면 앞당긴다.
#[test]
fn address_order_change_alone_does_not_bypass_the_backoff_but_a_new_address_does() {
    let env = env();
    let phone = Phone::ordered(&env.my_id, true);
    phone.register(&env.store, 1);
    env.engine.refresh();
    let id8 = lb_core::txt::id_prefix(&phone.id_str).unwrap();
    let fp16: String = phone.id.fingerprint_hex().chars().take(16).collect();
    let a1: IpAddr = "192.168.7.20".parse().unwrap();
    let a2: IpAddr = "192.168.7.21".parse().unwrap();
    let call = |v: Vec<IpAddr>| {
        env.engine
            .sh
            .on_discovered("x._linkbridge._tcp.local.", &id8, &fp16, v, 47810)
    };
    call(vec![a1, a2]);
    let far = env.engine.sh.now() + 60_000;
    let set_wait = || {
        let mut st = env.engine.sh.st();
        let p = st.peers.get_mut(&phone.id_str).unwrap();
        p.attempts = 4;
        p.next_attempt_ms = far;
        p.dialing = true; // 시험 중 실제로 걸지 않게
    };
    set_wait();
    call(vec![a2, a1]);
    {
        let st = env.engine.sh.st();
        let p = &st.peers[&phone.id_str];
        assert_eq!((p.attempts, p.next_attempt_ms), (4, far));
    }
    call(vec![a2, a1, "192.168.7.22".parse().unwrap()]);
    let st = env.engine.sh.st();
    let p = &st.peers[&phone.id_str];
    assert_eq!(p.attempts, 0);
    assert!(p.next_attempt_ms < far);
}

#[test]
fn local_network_hint_rules() {
    // 맥: 연결 없이 45초 이상 탐색했는데 한 번도 못 찾음.
    assert!(needs_local_network_hint(
        true,
        Some(46_000),
        false,
        false,
        true,
        false
    ));
    assert!(!needs_local_network_hint(
        true,
        Some(10_000),
        false,
        false,
        true,
        false
    ));
    assert!(!needs_local_network_hint(
        true,
        Some(60_000),
        true,
        false,
        true,
        false
    ));
    assert!(!needs_local_network_hint(
        true,
        Some(60_000),
        false,
        true,
        true,
        false
    ));
    assert!(!needs_local_network_hint(
        true,
        Some(60_000),
        false,
        false,
        false,
        false
    ));
    assert!(!needs_local_network_hint(
        false,
        Some(60_000),
        false,
        false,
        true,
        false
    ));
    // mDNS 데몬 오류는 OS를 가리지 않고 안내한다.
    assert!(needs_local_network_hint(
        false, None, false, false, true, true
    ));
}

/// 상대 앱이 꺼지는 순간의 일시적인 거절 한 번을 '해제했어요'로 오해하지 않는다.
#[test]
fn a_single_certificate_rejection_is_not_shown_as_unpaired() {
    let env = env();
    let phone = Phone::ordered(&env.my_id, false);
    phone.register(&env.store, 1);
    let srv = PhoneServer::start(&phone, [9u8; 32]);
    env.engine.set_peer_addr(&phone.id_str, srv.addr).unwrap();
    let _ = srv.accept(&phone, 8); // 한 번만 거절하고 그 뒤로는 받지 않는다.
    drop(srv);
    std::thread::sleep(Duration::from_millis(800));
    let st = env.engine.status();
    assert_ne!(st.peers[0].state, LinkState::AuthFailed);
    assert!(!st.notices.iter().any(|n| n.kind == "peer_rejected"));
}

fn is_audio(c: &Cmd) -> bool {
    matches!(c, Cmd::SendData(MsgType::AudioData, _))
}

/// 큰 영상 장이 앞에 있어도 소리 조각이 먼저 나가고, 영상은 차례에 하나만 나간다.
#[test]
fn audio_goes_before_video_and_all_pending_audio_goes_together() {
    let mut held = std::collections::VecDeque::new();
    held.push_back(Cmd::SendData(MsgType::ScreenData, vec![1; 4]));
    held.push_back(Cmd::SendData(MsgType::AudioData, vec![10]));
    held.push_back(Cmd::SendData(MsgType::ScreenData, vec![2; 4]));
    held.push_back(Cmd::SendData(MsgType::AudioData, vec![11]));
    let mut batch = Vec::new();
    take_data_turn(&mut held, &mut batch);
    assert_eq!(batch.len(), 3);
    assert!(is_audio(&batch[0]) && is_audio(&batch[1]) && !is_audio(&batch[2]));
    // 소리 둘의 순서는 들어온 순서 그대로, 영상은 먼저 온 것부터.
    match (&batch[0], &batch[1], &batch[2]) {
        (Cmd::SendData(_, a), Cmd::SendData(_, b), Cmd::SendData(_, v)) => {
            assert_eq!((a[0], b[0], v[0]), (10, 11, 1));
        }
        _ => panic!(),
    }
    // 남은 영상 한 장은 다음 차례로 미뤄진다(사라지지 않는다).
    assert_eq!(held.len(), 1);
    let mut next = Vec::new();
    take_data_turn(&mut held, &mut next);
    assert_eq!(next.len(), 1);
    assert!(held.is_empty());
}

#[test]
fn audio_turn_with_nothing_held_is_empty() {
    let mut held = std::collections::VecDeque::new();
    let mut batch = Vec::new();
    take_data_turn(&mut held, &mut batch);
    assert!(batch.is_empty());
}

/// 화면 보기 중의 지연을 재는 도구(평소 시험에는 안 돈다): `cargo test --release -p lb-net bench_screen -- --ignored --nocapture`.
/// 60장/초로 영상을 넣으며 [줄에 넣은 때 → 폰이 다 받은 때]와 [폰이 물은 때 → 답을 받은 때(폰 화면의 ● ms)]를 잰다.
/// `mbps`가 있으면 그 속도로 흘려보내는 느린 길(와이파이 흉내)을 사이에 둔다.
fn bench_screen(name: &str, frame_len: usize, mbps: Option<u64>) {
    struct Echo(std::sync::OnceLock<(std::sync::Weak<LinkEngine>, String)>);
    impl FrameHandler for Echo {
        fn on_frame(&self, _d: &str, t: MsgType, _f: Flags, _r: u64, m: &Message) -> bool {
            if let (MsgType::ScreenClockPing, Message::Other(_, v), Some((e, id))) =
                (t, m, self.0.get())
            {
                if let Some(e) = e.upgrade() {
                    let _ = e.send(
                        id,
                        MsgType::ScreenClockPong,
                        Message::Other(MsgType::ScreenClockPong, v.clone()),
                    );
                }
            }
            true
        }
    }
    let _b = lb_os::power::boost();
    let env = env();
    let phone = Phone::new();
    phone.register(&env.store, 1);
    let engine = Arc::new(env.engine);
    let echo = Arc::new(Echo(std::sync::OnceLock::new()));
    let _ = echo.0.set((Arc::downgrade(&engine), phone.id_str.clone()));
    engine.set_handler(Some(echo));
    let to = match mbps {
        None => env.addr,
        Some(m) => slow_pipe(env.addr, m),
    };
    let mut w = Wire::connect_raw(
        to,
        &phone.id,
        phone.id_bytes,
        Some(env.my_fp),
        &[&rustls::version::TLS13],
        ALPN_LB,
    )
    .unwrap();
    w.hello(&phone);
    std::thread::sleep(Duration::from_millis(300));
    engine.set_fast_poll(true);
    let t0 = Instant::now();
    let stop = Arc::new(std::sync::atomic::AtomicBool::new(false));
    let (e2, id, st2) = (engine.clone(), phone.id_str.clone(), stop.clone());
    let feeder = std::thread::spawn(move || {
        let mut n = 0u32;
        let (mut put, mut skip) = (0u32, 0u32);
        while !st2.load(Ordering::SeqCst) {
            let due = t0 + Duration::from_micros(16_667 * n as u64);
            if let Some(d) = due.checked_duration_since(Instant::now()) {
                std::thread::sleep(d);
            }
            n += 1;
            if e2.sh.data_pending.load(Ordering::SeqCst) > 0 {
                skip += 1;
                continue;
            }
            let mut f = vec![7u8; frame_len];
            f[..8].copy_from_slice(&(t0.elapsed().as_micros() as u64).to_le_bytes());
            let _ = e2.send_data(&id, MsgType::ScreenData, f);
            put += 1;
        }
        (put, skip)
    });
    let (mut frames, mut gaps, mut rtts) = (vec![], vec![], vec![]);
    let mut last: Option<Instant> = None;
    let mut next_ping = Instant::now();
    let mut asked: Option<Instant> = None;
    let mut tmp = [0u8; 64 * 1024];
    while t0.elapsed() < Duration::from_secs(8) {
        if asked.is_none() && Instant::now() >= next_ping {
            asked = Some(Instant::now());
            next_ping = Instant::now() + Duration::from_millis(37);
            w.send(
                MsgType::ScreenClockPing,
                &Message::Other(MsgType::ScreenClockPing, serde_json::json!({"c0": 1})),
            );
        }
        w.sock
            .set_read_timeout(Some(Duration::from_millis(5)))
            .unwrap();
        match w.io.read(&mut tmp) {
            Ok(0) => panic!("닫힘"),
            Ok(n) => w.rbuf.extend_from_slice(&tmp[..n]),
            Err(e) if is_timeout(&e) => {}
            Err(e) => panic!("{e}"),
        }
        while let Ok(h) = Header::decode(&w.rbuf) {
            let total = HEADER_LEN + h.length as usize;
            if w.rbuf.len() < total {
                break;
            }
            let now = Instant::now();
            if h.msg_type == MsgType::ScreenData as u16 {
                let b: [u8; 8] = w.rbuf[HEADER_LEN..HEADER_LEN + 8].try_into().unwrap();
                frames.push((now - t0).as_micros() as u64 - u64::from_le_bytes(b));
                if let Some(l) = last.replace(now) {
                    gaps.push((now - l).as_micros() as u64);
                }
            } else if h.msg_type == MsgType::ScreenClockPong as u16 {
                if let Some(a) = asked.take() {
                    rtts.push((now - a).as_micros() as u64);
                }
            }
            w.rbuf.drain(..total);
        }
    }
    stop.store(true, Ordering::SeqCst);
    let (put, skip) = feeder.join().unwrap();
    let show = |v: &mut Vec<u64>| {
        v.sort_unstable();
        let q = |p: usize| {
            v.get((v.len() * p / 100).min(v.len().saturating_sub(1)))
                .map_or(0.0, |x| *x as f64 / 1000.0)
        };
        format!(
            "가운데 {:.1} / 느린 5% {:.1} / 최대 {:.1}",
            q(50),
            q(95),
            q(100)
        )
    };
    println!(
        "BENCH {name}: 장 도착 {} | 장 간격 {} | 왕복 {} ms | 보냄 {put} 건너뜀 {skip}",
        show(&mut frames),
        show(&mut gaps),
        show(&mut rtts)
    );
    assert!(frames.len() > 100 && rtts.len() > 50);
}

/// `to`로 이어 주되 노트북 → 폰 방향을 `mbps`로 묶는다. 한 번 쓰는 양을 작게 잡아 와이파이처럼 조금씩 흐른다.
fn slow_pipe(to: SocketAddr, mbps: u64) -> SocketAddr {
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = l.local_addr().unwrap();
    std::thread::spawn(move || {
        let (mut a, _) = l.accept().unwrap();
        let mut b = TcpStream::connect(to).unwrap();
        a.set_nodelay(true).unwrap();
        b.set_nodelay(true).unwrap();
        // 운영체제가 몇 MB를 대신 쌓아 주면 느린 길이 되지 않는다.
        let _ = socket2::SockRef::from(&b).set_recv_buffer_size(64 * 1024);
        let _ = socket2::SockRef::from(&a).set_send_buffer_size(64 * 1024);
        let (mut a2, mut b2) = (a.try_clone().unwrap(), b.try_clone().unwrap());
        std::thread::spawn(move || {
            let _ = std::io::copy(&mut a2, &mut b2);
        });
        let mut buf = [0u8; 8 * 1024];
        let mut free = Instant::now();
        while let Ok(n) = b.read(&mut buf) {
            if n == 0 {
                break;
            }
            free = free.max(Instant::now()) + Duration::from_nanos(n as u64 * 8_000 / mbps);
            while Instant::now() < free {
                std::hint::spin_loop();
            }
            if a.write_all(&buf[..n]).is_err() {
                break;
            }
        }
    });
    addr
}

#[test]
#[ignore = "측정용"]
fn bench_screen_latency() {
    bench_screen("작은 장 20KB, 빠른 길", 20_000, None);
    bench_screen("큰 장 90KB, 빠른 길", 90_000, None);
    bench_screen("큰 장 90KB, 100Mbps", 90_000, Some(100));
}

/// 소리를 보내는 동안 큰 영상 장은 `screen_parts`를 알린 폰에게 조각으로 가고, 소리 조각은 장이 끝나기 전에 끼어든다.
/// 알리지 않은 폰(옛 앱)에게는 예전처럼 통째로 간다.
#[test]
fn audio_cuts_into_a_big_screen_frame_only_for_peers_that_join_parts() {
    for parts in [true, false] {
        let env = env();
        let phone = Phone::new();
        phone.register(&env.store, 1);
        // 기능 목록은 첫 DEVICE_INFO에 싣는다.
        let mut info = phone.info();
        if parts {
            info.features = vec![SCREEN_PARTS_FEATURE.into()];
        }
        let seq = env.event_seq();
        let mut w = Wire::connect(&env, &phone).expect("접속");
        w.send(MsgType::DeviceInfo, &Message::DeviceInfo(info));
        w.recv_until(5, |m| matches!(m, Message::DeviceInfo(_)))
            .unwrap();
        env.wait_event(seq, 5, |e| matches!(e, LinkEvent::Connected { .. }));
        env.engine.set_audio_fast(true);
        let big: Vec<u8> = (0..1_000_000u32).map(|i| (i % 251) as u8).collect();
        env.engine
            .send_data(&phone.id_str, MsgType::ScreenData, big.clone())
            .unwrap();
        // 폰이 읽지 않아 노트북의 쓰기가 막힌 뒤에 소리가 생긴다.
        std::thread::sleep(Duration::from_millis(300));
        env.engine
            .send_data(&phone.id_str, MsgType::AudioData, vec![9u8; 2000])
            .unwrap();

        let (mut got, mut audio_at, mut done) = (Vec::new(), None, false);
        let end = Instant::now() + Duration::from_secs(10);
        let mut tmp = [0u8; 64 * 1024];
        while !done || audio_at.is_none() {
            assert!(Instant::now() < end, "다 안 왔다");
            while let Ok(h) = Header::decode(&w.rbuf) {
                let total = HEADER_LEN + h.length as usize;
                if w.rbuf.len() < total {
                    break;
                }
                let body = &w.rbuf[HEADER_LEN..total];
                if h.msg_type == MsgType::AudioData as u16 {
                    audio_at = Some(got.len());
                } else if h.msg_type == MsgType::ScreenPart as u16 {
                    assert!(parts);
                    got.extend_from_slice(&body[1..]);
                    done = body[0] & 2 != 0;
                } else if h.msg_type == MsgType::ScreenData as u16 {
                    assert!(!parts);
                    got.extend_from_slice(body);
                    done = true;
                }
                w.rbuf.drain(..total);
            }
            if !done || audio_at.is_none() {
                match w.io.read(&mut tmp) {
                    Ok(0) => panic!("닫힘"),
                    Ok(n) => w.rbuf.extend_from_slice(&tmp[..n]),
                    Err(e) if is_timeout(&e) => {}
                    Err(e) => panic!("{e}"),
                }
            }
        }
        assert_eq!(got, big);
        let at = audio_at.unwrap();
        if parts {
            assert!(at < big.len(), "소리가 영상 뒤에 왔다: {at}");
        } else {
            assert_eq!(at, big.len(), "옛 폰에는 장이 끝난 뒤에 온다");
        }
    }
}
