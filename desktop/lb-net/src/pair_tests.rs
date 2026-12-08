//! 페어링 서버 시험: "새 기기" 역할 클라이언트를 이 파일 안에 직접 구현해 전체 흐름과 적대 시험을 한다.
//! 루프백 연결을 받는 시험 전용 옵션(`allow_loopback`)과 가짜 시계를 쓴다.
use super::*;
use crate::appstore::{random_uuid, DirSecrets};
use crate::tls::client_config_inner;
use lb_core::{
    frame::FrameError,
    message::{PairRequest, RelayKeyAck},
    pairing::{pair_code_proof, verify_commit},
    util::hex_decode,
};
use rustls::ClientConnection;
use std::sync::atomic::AtomicU64;

// ───────────────────────── 환경 ─────────────────────────

struct FakeClock(Arc<AtomicU64>);

impl Clock for FakeClock {
    fn now_ms(&self) -> u64 {
        self.0.load(Ordering::SeqCst)
    }
}

fn fast() -> Timing {
    Timing {
        handshake: Duration::from_secs(3),
        header: Duration::from_millis(800),
        body: Duration::from_secs(2),
        first_request: Duration::from_secs(3),
        idle: Duration::from_secs(3),
        ack: Duration::from_secs(2),
        write: Duration::from_secs(2),
    }
}

fn tmpdir(tag: &str) -> std::path::PathBuf {
    let mut b = [0u8; 8];
    getrandom::getrandom(&mut b).unwrap();
    let p = std::env::temp_dir().join(format!("lb-pair-{tag}-{}", lb_core::util::hex_encode(&b)));
    std::fs::create_dir_all(&p).unwrap();
    p
}

fn new_store(tag: &str) -> Arc<AppStore> {
    let dir = tmpdir(tag);
    Arc::new(AppStore::open(&dir, Arc::new(DirSecrets::new(dir.join("sec")).unwrap())).unwrap())
}

fn add_old_devices(store: &AppStore, n: usize) {
    for _ in 0..n {
        store
            .add_device(
                DeviceRecord {
                    device_id: random_uuid().unwrap(),
                    name: "old".into(),
                    platform: "android".into(),
                    spki: "AA==".into(),
                    fp: "00".repeat(32),
                    key_epoch: 1,
                    paired_at: 1,
                },
                &[9u8; 32],
            )
            .unwrap();
    }
}

struct Env {
    store: Arc<AppStore>,
    session: PairSession,
    info: PairInfo,
    now: Arc<AtomicU64>,
    addr: SocketAddr,
}

fn test_opts(timing: Timing, loopback: bool) -> PairOptions {
    PairOptions {
        advertise_mdns: false,
        host: Some("127.0.0.1".parse().unwrap()),
        timing,
        allow_loopback: loopback,
        ..PairOptions::default()
    }
}

fn start_env(store: Arc<AppStore>, timing: Timing, loopback: bool, t0: u64) -> Env {
    let now = Arc::new(AtomicU64::new(t0));
    let (session, info) = PairSession::start_with_clock(
        store.clone(),
        test_opts(timing, loopback),
        Arc::new(FakeClock(now.clone())),
    )
    .unwrap();
    let addr: SocketAddr = ([127, 0, 0, 1], info.port).into();
    Env {
        store,
        session,
        info,
        now,
        addr,
    }
}

fn env_with(preexisting: usize, timing: Timing, loopback: bool) -> Env {
    let store = new_store("env");
    add_old_devices(&store, preexisting);
    start_env(store, timing, loopback, 1_000_000)
}

fn env() -> Env {
    env_with(0, fast(), true)
}

impl Env {
    fn code(&self) -> String {
        self.info.code_display.clone()
    }
    fn advance(&self, ms: u64) {
        self.now.fetch_add(ms, Ordering::SeqCst);
    }
    fn wait_state(&self, state: &str, secs: u64) -> PairStatus {
        let end = Instant::now() + Duration::from_secs(secs);
        loop {
            let s = self.session.status();
            if s.state == state {
                return s;
            }
            assert!(
                Instant::now() < end,
                "상태 {state}를 기다렸지만 {} (notice {:?}, result {:?})",
                s.state,
                s.notice,
                s.result
            );
            std::thread::sleep(Duration::from_millis(20));
        }
    }
    fn wait_idle_conns(&self) {
        let end = Instant::now() + Duration::from_secs(5);
        while self.session.active_connections() > 0 {
            assert!(Instant::now() < end, "연결이 정리되지 않음");
            std::thread::sleep(Duration::from_millis(20));
        }
    }
    /// 포트가 닫혔는지(연결 거부) 기다린다.
    fn wait_closed(&self) {
        let end = Instant::now() + Duration::from_secs(5);
        loop {
            if TcpStream::connect_timeout(&self.addr, Duration::from_millis(300)).is_err() {
                return;
            }
            assert!(Instant::now() < end, "포트가 닫히지 않음");
            std::thread::sleep(Duration::from_millis(30));
        }
    }
}

// ───────────────────────── 새 기기 역할 클라이언트 ─────────────────────────

struct Dev {
    id: Identity,
    id_bytes: [u8; 16],
    id_str: String,
}

impl Dev {
    fn new() -> Dev {
        let id_str = random_uuid().unwrap();
        Dev {
            id: Identity::generate("dev").unwrap(),
            id_bytes: uuid_to_bytes(&id_str).unwrap(),
            id_str,
        }
    }
}

/// 연결이 상대 쪽 정리와 겹쳐 끊긴 경우의 오류 종류(OS마다 문구가 달라 종류로 판단한다).
fn is_transient_kind(k: std::io::ErrorKind) -> bool {
    use std::io::ErrorKind as K;
    matches!(
        k,
        K::ConnectionReset | K::ConnectionAborted | K::BrokenPipe | K::UnexpectedEof
    )
}

struct Cli {
    tls: StreamOwned<rustls::ClientConnection, TcpStream>,
    rbuf: Vec<u8>,
    rid: u64,
    sender: [u8; 16],
    /// TLS에서 실제로 본 기존 기기 SPKI.
    spki_existing: Vec<u8>,
    exporter: [u8; 32],
}

impl Cli {
    /// 서버는 같은 IP의 미완료 핸드셰이크를 1개만 받으므로, 바로 앞 연결의 정리와 겹쳐 끊기면
    /// (reset/EOF) 잠깐 뒤 다시 시도한다. 인증서·ALPN 거부 같은 다른 실패는 그대로 돌려준다.
    fn connect_alpn(
        addr: SocketAddr,
        id: &Identity,
        sender: [u8; 16],
        pin: Option<[u8; 32]>,
        alpn: &[u8],
    ) -> Result<Cli, String> {
        // 같은 IP의 미완료 핸드셰이크는 1개만 받으므로 앞 연결 정리와 겹쳐 끊기면 잠깐 뒤 다시 시도한다.
        // 판단은 오류 문자열(OS마다 다름)이 아니라 io::ErrorKind로 한다(리눅스·맥·Windows 공통).
        let mut last = String::new();
        for _ in 0..8 {
            match Self::connect_alpn_once(addr, id, sender, pin, alpn) {
                Err((Some(kind), e)) if is_transient_kind(kind) => {
                    last = e;
                    std::thread::sleep(Duration::from_millis(60));
                }
                Err((_, e)) => return Err(e),
                Ok(c) => return Ok(c),
            }
        }
        Err(last)
    }

    fn connect_alpn_once(
        addr: SocketAddr,
        id: &Identity,
        sender: [u8; 16],
        pin: Option<[u8; 32]>,
        alpn: &[u8],
    ) -> Result<Cli, (Option<std::io::ErrorKind>, String)> {
        let plain = |e: String| (None, e);
        let tcp = TcpStream::connect_timeout(&addr, Duration::from_secs(3))
            .map_err(|e| (Some(e.kind()), e.to_string()))?;
        tcp.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
        tcp.set_write_timeout(Some(Duration::from_secs(5))).unwrap();
        let cfg = client_config_inner(id, pin, &[&rustls::version::TLS13], vec![alpn.to_vec()])
            .map_err(plain)?;
        let name = rustls::pki_types::ServerName::try_from("linkbridge.local").unwrap();
        let conn = ClientConnection::new(cfg, name).map_err(|e| plain(e.to_string()))?;
        let mut tls = StreamOwned::new(conn, tcp);
        while tls.conn.is_handshaking() {
            tls.conn
                .complete_io(&mut tls.sock)
                .map_err(|e| (Some(e.kind()), format!("핸드셰이크 실패: {e}")))?;
        }
        if tls.conn.alpn_protocol() != Some(alpn) {
            return Err(plain("ALPN 불일치".into()));
        }
        let cert = tls.conn.peer_certificates().unwrap()[0].clone();
        let spki_existing = spki_of_cert(&cert).map_err(plain)?;
        let mut exporter = [0u8; 32];
        tls.conn
            .export_keying_material(&mut exporter, EXPORTER_LABEL.as_bytes(), None)
            .map_err(|e| plain(e.to_string()))?;
        Ok(Cli {
            tls,
            rbuf: vec![],
            rid: 100,
            sender,
            spki_existing,
            exporter,
        })
    }

    fn connect(addr: SocketAddr, dev: &Dev, pin: Option<[u8; 32]>) -> Result<Cli, String> {
        Self::connect_alpn(addr, &dev.id, dev.id_bytes, pin, ALPN_PAIR)
    }

    fn send_at(&mut self, rid: u64, t: MsgType, flags: Flags, m: &Message) {
        let body = m.encode().unwrap();
        let f = encode_frame(t, flags, self.sender, rid, &body).unwrap();
        self.tls.write_all(&f).unwrap();
        self.tls.flush().unwrap();
    }

    fn send(&mut self, t: MsgType, m: &Message) -> u64 {
        self.rid += 1;
        let rid = self.rid;
        self.send_at(rid, t, Flags::control(), m);
        rid
    }

    fn send_raw(&mut self, b: &[u8]) {
        self.tls.write_all(b).unwrap();
        self.tls.flush().unwrap();
    }

    fn recv(&mut self) -> Result<(Header, Message), String> {
        loop {
            if self.rbuf.len() >= 34 {
                let h = match Header::decode(&self.rbuf) {
                    Ok(h) => h,
                    Err(FrameError::Incomplete { .. }) => unreachable!(),
                    Err(e) => return Err(format!("{e:?}")),
                };
                let total = 34 + h.length as usize;
                if self.rbuf.len() >= total {
                    let payload = self.rbuf[34..total].to_vec();
                    self.rbuf.drain(..total);
                    let t = MsgType::from_u16(h.msg_type).ok_or("모르는 유형")?;
                    let m = Message::decode_frame(t, h.flags, &payload)
                        .map_err(|e| format!("디코드 {e}"))?;
                    return Ok((h, m));
                }
            }
            let mut tmp = [0u8; 4096];
            match self.tls.read(&mut tmp) {
                Ok(0) => return Err("closed".into()),
                Ok(n) => self.rbuf.extend_from_slice(&tmp[..n]),
                Err(e) => return Err(format!("io {e}")),
            }
        }
    }

    /// 서버가 ERROR를 보냈으면 그 코드.
    fn expect_error(&mut self) -> u16 {
        match self.recv() {
            Ok((_, Message::Error(e))) => e.code,
            other => panic!("ERROR를 기대했지만 {other:?}"),
        }
    }

    /// 연결이 닫힐 때까지 기다린다(남은 ERROR 등은 읽어 버린다).
    fn expect_closed(&mut self) {
        for _ in 0..5 {
            if self.recv().is_err() {
                return;
            }
        }
        panic!("연결이 닫히지 않음");
    }
}

/// 새 기기가 PAIR_REVEAL 교환까지 마친 상태.
struct Run {
    cli: Cli,
    dev: Dev,
    nonce_a: [u8; 16],
    nonce_b: [u8; 16],
    sas: String,
}

#[derive(Clone, Copy, Default)]
struct Fault {
    /// 코드 증거에 다른 exporter를 넣는다(세션 바인딩 위반).
    bad_exporter: bool,
    /// 코드 증거에 다른 commit_b를 넣는다.
    bad_commit: bool,
}

fn describe(r: &Result<(Header, Message), String>) -> String {
    match r {
        Ok((_, Message::Error(e))) => format!("ERR {}", e.code),
        Ok((h, _)) => format!("type {:04x}", h.msg_type),
        Err(e) => format!("closed:{e}"),
    }
}

fn request(cli: &mut Cli, dev: &Dev, public_key: &[u8]) {
    let req = Message::PairRequest(PairRequest {
        device_id: dev.id_str.clone(),
        name: "시험 폰".into(),
        platform: Platform::Android,
        public_key: STANDARD.encode(public_key),
        key_alg: KeyAlg::P256,
        relay_uid: None,
        ts: None,
    });
    cli.send(MsgType::PairRequest, &req);
}

/// PAIR_REQUEST -> PAIR_ACCEPT -> PAIR_REVEAL 교환. 실패하면 서버가 보낸 것을 설명 문자열로.
fn drive(
    addr: SocketAddr,
    dev: Dev,
    code: &str,
    pin: Option<[u8; 32]>,
    fault: Fault,
) -> Result<Run, String> {
    let mut cli = Cli::connect(addr, &dev, pin)?;
    request(&mut cli, &dev, &dev.id.spki_der);
    let r = cli.recv();
    let Ok((_, Message::PairAccept(acc))) = r else {
        return Err(describe(&r));
    };
    let (spki_e, commit_b) = acc.decode_fields().map_err(|e| e.to_string())?;
    // 규격 4.2: ACCEPT의 공개키는 TLS에서 본 인증서 공개키와 같아야 한다.
    assert_eq!(spki_e, cli.spki_existing, "PAIR_ACCEPT 공개키 != TLS 키");
    let nonce_a: [u8; 16] = rand_bytes().unwrap();
    let fp_e = fingerprint(&spki_e);
    let exporter = if fault.bad_exporter {
        [0x55u8; 32]
    } else {
        cli.exporter
    };
    let commit_in_proof = if fault.bad_commit {
        [0x66u8; 32]
    } else {
        commit_b
    };
    let proof = pair_code_proof(
        code,
        &ProofInput {
            device_id_new: &dev.id_bytes,
            commit_b: &commit_in_proof,
            nonce_a: &nonce_a,
            spki_new: &dev.id.spki_der,
            fp_existing: &fp_e,
            tls_exporter: &exporter,
        },
    )
    .map_err(|e| e.to_string())?;
    cli.send(
        MsgType::PairReveal,
        &Message::PairReveal(PairReveal::from_new_device(&nonce_a, &proof)),
    );
    let r = cli.recv();
    let Ok((_, Message::PairReveal(rv))) = r else {
        return Err(describe(&r));
    };
    let nonce_b = rv.decode_from_existing().map_err(|e| e.to_string())?;
    // 커밋 대조(4.4 ④): 불일치면 새 기기는 연결을 끊어야 한다.
    verify_commit(&commit_b, &nonce_b, &spki_e).map_err(|e| format!("commit {e}"))?;
    let sas = compute_sas(&SessionBinding {
        spki_new: &dev.id.spki_der,
        spki_existing: &spki_e,
        nonce_a: &nonce_a,
        nonce_b: &nonce_b,
        device_id_new: &dev.id_bytes,
        device_id_existing: &uuid_to_bytes(&acc.device_id).unwrap(),
        tls_exporter: &cli.exporter,
    })
    .digits();
    Ok(Run {
        cli,
        dev,
        nonce_a,
        nonce_b,
        sas,
    })
}

impl Run {
    fn binding_target(&self, role: Role, existing_id: &[u8; 16]) -> Vec<u8> {
        confirm_sign_target(
            role,
            &SessionBinding {
                spki_new: &self.dev.id.spki_der,
                spki_existing: &self.cli.spki_existing,
                nonce_a: &self.nonce_a,
                nonce_b: &self.nonce_b,
                device_id_new: &self.dev.id_bytes,
                device_id_existing: existing_id,
                tls_exporter: &self.cli.exporter,
            },
        )
    }

    fn send_confirm(&mut self, existing_id: &[u8; 16]) {
        let sig = self
            .dev
            .id
            .sign_p256(&self.binding_target(Role::New, existing_id))
            .unwrap();
        self.cli.send(
            MsgType::PairConfirm,
            &Message::PairConfirm(PairConfirm {
                sas_ok: true,
                signature: b64_encode(&sig),
            }),
        );
    }

    /// 서버의 PAIR_CONFIRM을 받아 서명을 검증한다.
    fn recv_server_confirm(&mut self, existing_id: &[u8; 16]) {
        let (_, m) = self.cli.recv().expect("서버 PAIR_CONFIRM");
        let Message::PairConfirm(pc) = m else {
            panic!("PAIR_CONFIRM 아님: {m:?}")
        };
        assert!(pc.sas_ok);
        let sig = pc.signature_bytes().unwrap();
        let target = self.binding_target(Role::Existing, existing_id);
        assert!(verify_p256(&self.cli.spki_existing, &target, &sig));
    }

    /// RELAY_KEY를 받아 (선택) 응답한다. 받은 (key_epoch, key).
    fn recv_relay_key(&mut self, ack: bool) -> (u32, [u8; 32]) {
        let (h, m) = self.cli.recv().expect("RELAY_KEY");
        let Message::RelayKey(rk) = m else {
            panic!("RELAY_KEY 아님: {m:?}")
        };
        let key = rk.key_bytes().unwrap();
        if ack {
            self.cli.rid += 1;
            let rid = self.cli.rid;
            self.cli.send_at(
                rid,
                MsgType::RelayKey,
                Flags::control().with_response(),
                &Message::RelayKeyAck(RelayKeyAck {
                    ok: true,
                    in_reply_to: h.request_id,
                }),
            );
        }
        (rk.key_epoch, key)
    }
}

fn existing_id(e: &Env) -> [u8; 16] {
    uuid_to_bytes(&e.info.device_id).unwrap()
}

fn full_success(e: &Env, pin: Option<[u8; 32]>) -> (Dev, [u8; 32]) {
    full_success_with(e, Dev::new(), pin).0
}

fn full_success_with(e: &Env, dev: Dev, pin: Option<[u8; 32]>) -> ((Dev, [u8; 32]), u32) {
    let mut run = drive(e.addr, dev, &e.code(), pin, Fault::default()).expect("페어링 교환");
    let st = e.wait_state("sas", 5);
    assert_eq!(
        st.sas.as_deref(),
        Some(run.sas.as_str()),
        "양쪽 SAS가 같아야 함"
    );
    assert!(st.can_decide);
    let eid = existing_id(e);
    e.session.decide_sas(true).unwrap();
    run.send_confirm(&eid);
    run.recv_server_confirm(&eid);
    let (epoch, key) = run.recv_relay_key(true);
    let st = e.wait_state("done", 5);
    let r = st.result.unwrap();
    assert!(r.ok, "{r:?}");
    ((run.dev, key), epoch)
}

// ───────────────────────── 성공 경로 ─────────────────────────

#[test]
fn full_flow_manual_path_without_pin() {
    let e = env();
    let (dev, key) = full_success(&e, None);
    let list = e.store.devices().unwrap();
    assert_eq!(list.len(), 1);
    let d = &list[0];
    assert_eq!(d.device_id, dev.id_str);
    assert_eq!(d.name, "시험 폰");
    assert_eq!(d.platform, "android");
    assert_eq!(d.fp, dev.id.fingerprint_hex());
    assert_eq!(STANDARD.decode(&d.spki).unwrap(), dev.id.spki_der);
    assert_eq!(d.key_epoch, 1);
    assert_eq!(e.store.relay_key(&d.device_id).unwrap(), Some(key));
    // 모드는 끝났고 포트는 닫힌다.
    assert!(e.session.is_ended());
    e.wait_closed();
}

#[test]
fn full_flow_qr_path_with_full_fingerprint_pin() {
    let e = env();
    let pin: [u8; 32] = hex_decode(&e.info.fp).unwrap().try_into().unwrap();
    full_success(&e, Some(pin));
    assert_eq!(e.store.devices().unwrap().len(), 1);
}

#[test]
fn qr_pin_mismatch_is_rejected_by_the_new_device_and_server_stays_in_mode() {
    let e = env();
    let r = Cli::connect(e.addr, &Dev::new(), Some([7u8; 32]));
    assert!(r.is_err(), "다른 지문이면 새 기기가 끊어야 함");
    e.wait_idle_conns();
    assert_eq!(e.session.status().state, "listening");
}

#[test]
fn repairing_same_device_replaces_record_and_raises_epoch() {
    let e = env();
    let (dev, _) = full_success(&e, None);
    // 같은 device_id로 다시(새 세션, 같은 저장소)
    let e2 = start_env(e.store.clone(), fast(), true, 5_000_000);
    let (_, epoch) = full_success_with(&e2, dev, None);
    assert_eq!(epoch, 2, "다시 페어링하면 key_epoch가 올라간다(4.8)");
    assert_eq!(e.store.devices().unwrap().len(), 1);
    assert_eq!(e.store.devices().unwrap()[0].key_epoch, 2);
}

#[test]
fn delete_then_reregister_keeps_epoch_rising_and_device_id_is_case_normalized() {
    let e = env();
    let (dev, _) = full_success(&e, None);
    let id = dev.id_str.clone();
    // 다시 등록 -> epoch 2
    let e2 = start_env(e.store.clone(), fast(), true, 5_000_000);
    let (dev, _) = full_success_with(&e2, dev, None).0;
    assert_eq!(e.store.devices().unwrap()[0].key_epoch, 2);
    // 대문자 ID로 지워도 지워지고 하한(2)이 남는다.
    assert!(e.store.remove_device(&id.to_uppercase()).unwrap());
    assert!(e.store.devices().unwrap().is_empty());
    assert_eq!(e.store.revoked().unwrap()[0].key_epoch, 2);
    // 다시 등록하면 3(하한+1): 폰이 옛 epoch를 기억해도 작아지지 않는다. PAIR_REQUEST는 대문자 ID로.
    let e3 = start_env(e.store.clone(), fast(), true, 9_000_000);
    let upper = Dev {
        id_str: id.to_uppercase(),
        id: dev.id,
        id_bytes: dev.id_bytes,
    };
    let (_, epoch) = full_success_with(&e3, upper, None);
    assert_eq!(epoch, 3);
    let l = e.store.devices().unwrap();
    assert_eq!(l.len(), 1);
    assert_eq!(l[0].key_epoch, 3);
    assert_eq!(l[0].device_id, id, "소문자로 저장");
    assert!(e.store.revoked().unwrap().is_empty());
}

/// SAS까지 마치고 서버의 RELAY_KEY를 받은 상태(아직 응답하지 않음).
fn to_relay_key(e: &Env) -> (Run, Header, u32, [u8; 32]) {
    let mut run = drive(e.addr, Dev::new(), &e.code(), None, Fault::default()).unwrap();
    e.wait_state("sas", 5);
    let eid = existing_id(e);
    e.session.decide_sas(true).unwrap();
    run.send_confirm(&eid);
    run.recv_server_confirm(&eid);
    let (h, m) = run.cli.recv().expect("RELAY_KEY");
    let Message::RelayKey(rk) = m else {
        panic!("RELAY_KEY 아님")
    };
    let key = rk.key_bytes().unwrap();
    (run, h, rk.key_epoch, key)
}

impl Run {
    fn send_ack(&mut self, in_reply_to: u64, ok: bool) {
        self.cli.rid += 1;
        let rid = self.cli.rid;
        self.cli.send_at(
            rid,
            MsgType::RelayKey,
            Flags::control().with_response(),
            &Message::RelayKeyAck(RelayKeyAck { ok, in_reply_to }),
        );
    }
}

/// 실패한 등록: 아무것도 저장하지 않았고(목록·인터넷 중계 준비 값·삭제 기록) 화면 문구에 원문이 없다.
fn assert_nothing_saved(e: &Env, dev_id: &str, key: &[u8; 32]) -> PairResult {
    let st = e.wait_state("failed", 8);
    let r = st.result.unwrap();
    assert!(!r.ok);
    assert!(r.device.is_none());
    assert!(e.store.devices().unwrap().is_empty(), "저장되면 안 됨");
    assert_eq!(
        e.store.relay_key(dev_id).unwrap(),
        None,
        "중계 비밀도 남기면 안 됨"
    );
    assert!(e.store.revoked().unwrap().is_empty());
    let json = serde_json::to_string(&e.session.status()).unwrap();
    assert!(!json.contains(&STANDARD.encode(key)));
    assert!(!json.contains("detail"), "내부 원인은 화면용 JSON에 없다");
    assert!(
        !r.message.chars().any(|c| c.is_ascii_digit()),
        "숫자 오류코드 없음: {}",
        r.message
    );
    assert!(
        r.message.contains("아무것도 저장하지 않았어요"),
        "{}",
        r.message
    );
    r
}

#[test]
fn nothing_is_saved_until_the_phone_acks_relay_key() {
    let e = env();
    let (mut run, h, epoch, key) = to_relay_key(&e);
    assert_eq!(epoch, 1);
    // 응답 전: 저장 없음, 화면은 마무리 대기 상태.
    std::thread::sleep(Duration::from_millis(300));
    assert!(e.store.devices().unwrap().is_empty());
    assert_eq!(e.store.relay_key(&run.dev.id_str).unwrap(), None);
    assert_eq!(e.session.status().state, "finishing");
    run.send_ack(h.request_id, true);
    let r = e.wait_state("done", 5).result.unwrap();
    assert!(r.ok);
    assert_eq!(e.store.devices().unwrap().len(), 1);
    assert_eq!(e.store.relay_key(&run.dev.id_str).unwrap(), Some(key));
}

#[test]
fn closing_without_relay_key_ack_saves_nothing() {
    let e = env();
    let (run, _h, _ep, key) = to_relay_key(&e);
    let id = run.dev.id_str.clone();
    drop(run);
    let r = assert_nothing_saved(&e, &id, &key);
    assert!(r.message.contains("확인해 주지 않아서"));
    assert!(r.detail.is_some());
}

#[test]
fn silence_after_relay_key_times_out_and_saves_nothing() {
    let e = env();
    let (run, _h, _ep, key) = to_relay_key(&e); // 연결은 열어 둔 채 가만히 있는다(ack 2초)
    let id = run.dev.id_str.clone();
    assert_nothing_saved(&e, &id, &key);
    drop(run);
}

#[test]
fn relay_key_ack_false_saves_nothing() {
    let e = env();
    let (mut run, h, _ep, key) = to_relay_key(&e);
    run.send_ack(h.request_id, false);
    let id = run.dev.id_str.clone();
    let r = assert_nothing_saved(&e, &id, &key);
    assert!(r.message.contains("받지 못했다고"));
}

#[test]
fn error_or_wrong_reply_to_relay_key_saves_nothing() {
    let e = env();
    let (mut run, h, _ep, key) = to_relay_key(&e);
    let id = run.dev.id_str.clone();
    run.send_ack(h.request_id + 999, true); // 다른 요청에 대한 응답
    assert_nothing_saved(&e, &id, &key);
    drop(run);
    let e = env();
    let (mut run, h, _ep, key) = to_relay_key(&e);
    let id = run.dev.id_str.clone();
    run.cli.send(
        MsgType::Error,
        &Message::Error(ErrorMsg::new(ErrorCode::AuthFailed, h.request_id, "x")),
    );
    assert_nothing_saved(&e, &id, &key);
}

#[test]
fn cancel_while_waiting_for_ack_saves_nothing() {
    let e = env();
    let (run, _h, _ep, _key) = to_relay_key(&e);
    e.session.cancel();
    assert!(e.store.devices().unwrap().is_empty());
    assert_eq!(e.store.relay_key(&run.dev.id_str).unwrap(), None);
}

// ───────────────────────── 코드 시도·만료 ─────────────────────────

fn wrong_code_attempt(e: &Env) -> String {
    match drive(
        e.addr,
        Dev::new(),
        "0000-0000-0000-0000",
        None,
        Fault::default(),
    ) {
        Err(m) => m,
        Ok(_) => panic!("틀린 코드가 통과함"),
    }
}

#[test]
fn five_wrong_codes_end_the_mode_even_across_connections() {
    let e = env();
    for i in 1..=5u32 {
        assert_eq!(wrong_code_attempt(&e), "ERR 2003", "{i}번째");
        e.wait_idle_conns();
        if i < 5 {
            let st = e.session.status();
            assert_eq!(st.state, "listening");
            assert_eq!(st.failures, i);
            assert!(st.notice.is_some());
        }
    }
    let st = e.wait_state("failed", 5);
    assert!(st.result.unwrap().message.contains("5번"));
    assert!(e.session.is_ended());
    e.wait_closed();
    assert!(e.store.devices().unwrap().is_empty());
}

#[test]
fn four_wrong_then_right_still_works_and_counter_is_global() {
    let e = env();
    for _ in 0..4 {
        assert_eq!(wrong_code_attempt(&e), "ERR 2003");
        e.wait_idle_conns();
    }
    assert_eq!(e.session.status().failures, 4);
    full_success(&e, None);
}

#[test]
fn proof_is_bound_to_this_tls_session_and_commit() {
    let e = env();
    // 다른 TLS 세션(exporter)에서 만든 증거를 옮겨 쓰는 중간자
    let r = drive(
        e.addr,
        Dev::new(),
        &e.code(),
        None,
        Fault {
            bad_exporter: true,
            ..Fault::default()
        },
    );
    assert_eq!(r.err().unwrap(), "ERR 2003");
    e.wait_idle_conns();
    // 다른 커밋(다른 PAIR_ACCEPT)에 대한 증거
    let r = drive(
        e.addr,
        Dev::new(),
        &e.code(),
        None,
        Fault {
            bad_commit: true,
            ..Fault::default()
        },
    );
    assert_eq!(r.err().unwrap(), "ERR 2003");
    e.wait_idle_conns();
    assert_eq!(e.session.status().failures, 2);
}

#[test]
fn mode_expires_after_120_seconds_by_fake_clock() {
    let e = env();
    e.advance(119_000);
    let st = e.session.status();
    assert_eq!(st.state, "listening");
    assert_eq!(st.mode_remaining_secs, 1);
    e.advance(1_000);
    let st = e.wait_state("failed", 5);
    assert!(st.result.unwrap().message.contains("2분"));
    e.wait_closed();
    assert!(e.store.devices().unwrap().is_empty());
}

#[test]
fn request_in_progress_at_120_seconds_gets_pair_timeout() {
    let e = env();
    let dev = Dev::new();
    let mut cli = Cli::connect(e.addr, &dev, None).unwrap();
    request(&mut cli, &dev, &dev.id.spki_der);
    let (_, Message::PairAccept(_)) = cli.recv().unwrap() else {
        panic!()
    };
    e.advance(120_000);
    // 코드 증거가 120초 안에 통과하지 못했으므로 서버가 ERROR 2006으로 끝낸다.
    assert_eq!(cli.expect_error(), 2006);
    e.wait_state("failed", 5);
}

#[test]
fn sas_stage_ends_after_60_seconds_without_saving() {
    let e = env();
    let _run = drive(e.addr, Dev::new(), &e.code(), None, Fault::default()).unwrap();
    e.wait_state("sas", 5);
    e.advance(59_000);
    assert_eq!(e.session.status().state, "sas");
    e.advance(1_000);
    let st = e.wait_state("failed", 5);
    assert!(st.result.unwrap().message.contains("1분"));
    assert!(e.store.devices().unwrap().is_empty());
    assert!(e.session.decide_sas(true).is_err());
}

#[test]
fn sas_still_allowed_at_59_seconds_even_after_120_second_mode_limit() {
    let e = env();
    e.advance(100_000); // 모드 100초 경과(코드 증거는 120초 안에 통과)
    let mut run = drive(e.addr, Dev::new(), &e.code(), None, Fault::default()).unwrap();
    e.wait_state("sas", 5);
    e.advance(59_000); // 모드로는 159초지만 SAS로는 59초
    let st = e.session.status();
    assert_eq!(st.state, "sas");
    assert_eq!(st.sas_remaining_secs, 1);
    let eid = existing_id(&e);
    e.session.decide_sas(true).unwrap();
    run.send_confirm(&eid);
    run.recv_server_confirm(&eid);
    run.recv_relay_key(true);
    assert!(e.wait_state("done", 5).result.unwrap().ok);
}

// ───────────────────────── 동시 연결·보안 검사 ─────────────────────────

#[test]
fn second_pairing_connection_gets_busy_and_first_still_completes() {
    let e = env();
    let d1 = Dev::new();
    let mut c1 = Cli::connect(e.addr, &d1, None).unwrap();
    request(&mut c1, &d1, &d1.id.spki_der);
    let (_, Message::PairAccept(_)) = c1.recv().unwrap() else {
        panic!()
    };
    let mut c2 = Cli::connect(e.addr, &Dev::new(), None).unwrap();
    assert_eq!(c2.expect_error(), 2009);
    c2.expect_closed();
    // 첫 연결은 영향 없이 계속 진행된다(코드 실패 횟수에도 안 세짐).
    assert_eq!(e.session.status().failures, 0);
    assert_eq!(e.session.status().state, "checking");
    drop(c1);
    e.wait_idle_conns();
    full_success(&e, None);
}

#[test]
fn pair_key_different_from_tls_key_is_rejected_without_counting() {
    let e = env();
    let dev = Dev::new();
    let other = Identity::generate("x").unwrap();
    let mut cli = Cli::connect(e.addr, &dev, None).unwrap();
    request(&mut cli, &dev, &other.spki_der);
    assert_eq!(cli.expect_error(), 2001);
    cli.expect_closed();
    e.wait_idle_conns();
    let st = e.session.status();
    assert_eq!(st.state, "listening");
    assert_eq!(st.failures, 0);
    // 모드는 계속이라 정상 기기는 이어서 등록할 수 있다.
    full_success(&e, None);
}

#[test]
fn malformed_public_key_is_rejected() {
    let e = env();
    let dev = Dev::new();
    let mut cli = Cli::connect(e.addr, &dev, None).unwrap();
    request(&mut cli, &dev, &[0u8; 10]);
    assert_eq!(cli.expect_error(), 1004);
    e.wait_idle_conns();
    let mut cli = Cli::connect(e.addr, &dev, None).unwrap();
    request(&mut cli, &dev, &[]);
    assert_eq!(cli.expect_error(), 1004);
    e.wait_idle_conns();
    assert_eq!(e.session.status().failures, 0);
}

#[test]
fn pair_request_sender_id_must_match_device_id() {
    let e = env();
    let dev = Dev::new();
    let mut cli = Cli::connect(e.addr, &dev, None).unwrap();
    cli.sender = [3u8; 16];
    request(&mut cli, &dev, &dev.id.spki_der);
    assert_eq!(cli.expect_error(), 1004);
}

#[test]
fn bad_signature_is_rejected_and_nothing_is_saved() {
    let e = env();
    let mut run = drive(e.addr, Dev::new(), &e.code(), None, Fault::default()).unwrap();
    e.wait_state("sas", 5);
    let eid = existing_id(&e);
    let mut sig = run
        .dev
        .id
        .sign_p256(&run.binding_target(Role::New, &eid))
        .unwrap();
    sig[5] ^= 1; // 한 비트만 바꾼다.
    run.cli.send(
        MsgType::PairConfirm,
        &Message::PairConfirm(PairConfirm {
            sas_ok: true,
            signature: b64_encode(&sig),
        }),
    );
    assert_eq!(run.cli.expect_error(), 2001);
    let st = e.wait_state("failed", 5);
    assert!(st.result.unwrap().message.contains("확인하지 못해서"));
    assert!(e.store.devices().unwrap().is_empty());
    // 이미 끝났으므로 "같아요"를 눌러도 저장되지 않는다.
    assert!(e.session.decide_sas(true).is_err());
    assert!(e.store.devices().unwrap().is_empty());
}

#[test]
fn signature_by_another_key_is_rejected() {
    let e = env();
    let mut run = drive(e.addr, Dev::new(), &e.code(), None, Fault::default()).unwrap();
    e.wait_state("sas", 5);
    let eid = existing_id(&e);
    let intruder = Identity::generate("m").unwrap();
    let sig = intruder
        .sign_p256(&run.binding_target(Role::New, &eid))
        .unwrap();
    run.cli.send(
        MsgType::PairConfirm,
        &Message::PairConfirm(PairConfirm {
            sas_ok: true,
            signature: b64_encode(&sig),
        }),
    );
    assert_eq!(run.cli.expect_error(), 2001);
    e.wait_state("failed", 5);
    assert!(e.store.devices().unwrap().is_empty());
}

#[test]
fn signature_over_existing_role_target_is_rejected() {
    // 역할 문자열이 서명 대상에 들어 있어 "existing"용 서명을 "new"로 재사용할 수 없다.
    let e = env();
    let mut run = drive(e.addr, Dev::new(), &e.code(), None, Fault::default()).unwrap();
    e.wait_state("sas", 5);
    let eid = existing_id(&e);
    let sig = run
        .dev
        .id
        .sign_p256(&run.binding_target(Role::Existing, &eid))
        .unwrap();
    run.cli.send(
        MsgType::PairConfirm,
        &Message::PairConfirm(PairConfirm {
            sas_ok: true,
            signature: b64_encode(&sig),
        }),
    );
    assert_eq!(run.cli.expect_error(), 2001);
    assert!(e.store.devices().unwrap().is_empty());
}

#[test]
fn missing_signature_with_sas_ok_true_is_rejected() {
    let e = env();
    let mut run = drive(e.addr, Dev::new(), &e.code(), None, Fault::default()).unwrap();
    e.wait_state("sas", 5);
    run.cli.send(
        MsgType::PairConfirm,
        &Message::PairConfirm(PairConfirm {
            sas_ok: true,
            signature: String::new(),
        }),
    );
    let code = run.cli.expect_error();
    assert!(code == 1004 || code == 2001, "{code}");
    assert!(e.store.devices().unwrap().is_empty());
}

#[test]
fn peer_says_numbers_differ_ends_mode_without_saving() {
    let e = env();
    let mut run = drive(e.addr, Dev::new(), &e.code(), None, Fault::default()).unwrap();
    e.wait_state("sas", 5);
    run.cli.send(
        MsgType::PairConfirm,
        &Message::PairConfirm(PairConfirm {
            sas_ok: false,
            signature: String::new(),
        }),
    );
    let st = e.wait_state("failed", 5);
    assert!(st.result.unwrap().message.contains("숫자가 달라서"));
    assert!(e.store.devices().unwrap().is_empty());
    e.wait_closed();
}

#[test]
fn local_user_says_numbers_differ_sends_sas_ok_false_and_saves_nothing() {
    let e = env();
    let mut run = drive(e.addr, Dev::new(), &e.code(), None, Fault::default()).unwrap();
    e.wait_state("sas", 5);
    e.session.decide_sas(false).unwrap();
    let (_, m) = run.cli.recv().unwrap();
    let Message::PairConfirm(pc) = m else {
        panic!("{m:?}")
    };
    assert!(!pc.sas_ok);
    let st = e.wait_state("failed", 5);
    assert_eq!(st.result.unwrap().code, Some(2005));
    assert!(e.store.devices().unwrap().is_empty());
    e.wait_closed();
}

#[test]
fn decision_buttons_only_work_in_sas_stage_and_only_once() {
    let e = env();
    assert!(e.session.decide_sas(true).is_err(), "SAS 전에는 못 누름");
    assert!(!e.session.status().can_decide);
    let mut run = drive(e.addr, Dev::new(), &e.code(), None, Fault::default()).unwrap();
    e.wait_state("sas", 5);
    e.session.decide_sas(true).unwrap();
    assert!(e.session.decide_sas(false).is_err(), "두 번째 누름은 거부");
    let eid = existing_id(&e);
    run.recv_server_confirm(&eid);
    assert!(
        e.store.devices().unwrap().is_empty(),
        "상대 확인 전에는 저장하지 않음"
    );
    run.send_confirm(&eid);
    run.recv_relay_key(true);
    e.wait_state("done", 5);
    assert_eq!(e.store.devices().unwrap().len(), 1);
}

#[test]
fn peer_confirm_before_local_decision_still_waits_for_the_user() {
    // 상대가 먼저 확인을 보내도 사용자가 누르기 전에는 저장하지 않는다.
    let e = env();
    let mut run = drive(e.addr, Dev::new(), &e.code(), None, Fault::default()).unwrap();
    e.wait_state("sas", 5);
    let eid = existing_id(&e);
    run.send_confirm(&eid);
    std::thread::sleep(Duration::from_millis(400));
    assert_eq!(e.session.status().state, "sas");
    assert!(e.store.devices().unwrap().is_empty());
    e.session.decide_sas(true).unwrap();
    run.recv_server_confirm(&eid);
    run.recv_relay_key(true);
    assert!(e.wait_state("done", 5).result.unwrap().ok);
}

#[test]
fn connection_drop_after_code_proof_ends_mode_and_code_is_single_use() {
    let e = env();
    let run = drive(e.addr, Dev::new(), &e.code(), None, Fault::default()).unwrap();
    e.wait_state("sas", 5);
    drop(run); // SAS 도중 연결 끊김
    let st = e.wait_state("failed", 5);
    assert!(st.result.unwrap().message.contains("연결이 끊겨"));
    e.wait_closed();
    assert!(e.store.devices().unwrap().is_empty());
}

#[test]
fn connection_drop_before_code_proof_keeps_mode_alive() {
    let e = env();
    let dev = Dev::new();
    let mut cli = Cli::connect(e.addr, &dev, None).unwrap();
    request(&mut cli, &dev, &dev.id.spki_der);
    let _ = cli.recv().unwrap();
    drop(cli);
    e.wait_idle_conns();
    assert_eq!(e.session.status().state, "listening");
    full_success(&e, None);
}

#[test]
fn cancel_closes_port_and_marks_mode_ended() {
    let e = env();
    e.session.cancel();
    assert!(e.session.is_ended());
    e.wait_closed();
    assert_eq!(e.session.status().state, "failed");
}

#[test]
fn cancel_during_sas_closes_the_connection_and_saves_nothing() {
    let e = env();
    let mut run = drive(e.addr, Dev::new(), &e.code(), None, Fault::default()).unwrap();
    e.wait_state("sas", 5);
    e.session.cancel();
    run.cli.expect_closed();
    assert!(e.store.devices().unwrap().is_empty());
    assert!(e.session.decide_sas(true).is_err());
}

#[test]
fn drop_of_session_releases_port() {
    let e = env();
    let addr = e.addr;
    drop(e.session);
    let end = Instant::now() + Duration::from_secs(3);
    loop {
        if TcpStream::connect_timeout(&addr, Duration::from_millis(200)).is_err() {
            break;
        }
        assert!(Instant::now() < end);
    }
}

#[test]
fn non_private_peer_is_dropped_before_tls() {
    // 루프백 허용을 끄면 127.0.0.1은 사설 주소가 아니므로 TLS 이전에 끊긴다.
    let e = env_with(0, fast(), false);
    let r = Cli::connect(e.addr, &Dev::new(), None);
    assert!(r.is_err(), "사설 주소가 아니면 핸드셰이크가 되면 안 됨");
    e.wait_idle_conns();
    let st = e.session.status();
    assert_eq!(st.state, "listening");
    assert_eq!(st.failures, 0);
}

#[test]
fn private_address_table() {
    let p = |s: &str| is_private_addr(s.parse().unwrap());
    for ok in [
        "10.0.0.1",
        "10.255.255.255",
        "172.16.0.1",
        "172.31.255.255",
        "192.168.0.12",
        "169.254.3.4",
        "fd00::1",
        "fc12::1",
        "fe80::1",
        "::ffff:192.168.1.5",
    ] {
        assert!(p(ok), "{ok}");
    }
    for no in [
        "8.8.8.8",
        "172.15.0.1",
        "172.32.0.1",
        "192.169.0.1",
        "127.0.0.1",
        "0.0.0.0",
        "100.64.0.1",
        "2001:db8::1",
        "::1",
        "::ffff:8.8.8.8",
        "fec0::1",
    ] {
        assert!(!p(no), "{no}");
    }
}

#[test]
fn wrong_alpn_is_refused_at_tls() {
    let e = env();
    let dev = Dev::new();
    let r = Cli::connect_alpn(e.addr, &dev.id, dev.id_bytes, None, b"lb/1");
    assert!(r.is_err());
    e.wait_idle_conns();
    assert_eq!(e.session.status().state, "listening");
}

#[test]
fn garbage_before_tls_does_not_disturb_the_mode() {
    let e = env();
    let mut tcp = TcpStream::connect(e.addr).unwrap();
    tcp.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
    tcp.write_all(&[0x16, 0x03, 0x01, 0x00, 0x05, 1, 2, 3, 4, 5])
        .unwrap();
    let mut b = [0u8; 64];
    let _ = tcp.read(&mut b);
    drop(tcp);
    e.wait_idle_conns();
    assert_eq!(e.session.status().state, "listening");
    assert_eq!(e.session.status().failures, 0);
}

#[test]
fn idle_tcp_connections_are_bounded_and_do_not_block_a_real_client() {
    let e = env();
    // TLS를 시작하지 않는 연결 여러 개(상한 4개를 넘으면 그냥 끊김)
    let idle: Vec<TcpStream> = (0..6)
        .filter_map(|_| TcpStream::connect(e.addr).ok())
        .collect();
    assert!(!idle.is_empty());
    std::thread::sleep(Duration::from_millis(200));
    assert!(e.session.active_connections() <= MAX_CONNS);
    drop(idle);
    // 아직 받지 못한 대기열 연결이 정리될 시간을 준다(같은 IP의 핸드셰이크는 1개씩만 처리한다).
    std::thread::sleep(Duration::from_millis(400));
    e.wait_idle_conns();
    full_success(&e, None);
}

// ───────────────────────── 프레임·시간 제한 ─────────────────────────

fn raw_header(t: u16, len: u32, flags: u8) -> Vec<u8> {
    Header {
        flags: Flags(flags),
        msg_type: t,
        sender_id: [1u8; 16],
        request_id: 1,
        length: len,
    }
    .encode()
    .to_vec()
}

#[test]
fn whitelist_blocks_non_pairing_types_on_pairing_connection() {
    let e = env();
    for t in [
        MsgType::FileOffer,
        MsgType::ClipboardUpdate,
        MsgType::DeviceInfo,
        MsgType::Unpair,
        MsgType::ExtMessage,
        MsgType::Ping,
        // RELAY_KEY는 PAIR_CONFIRM 검증 전에는 받지 않는다(1.4, 4.8).
        MsgType::RelayKey,
    ] {
        let dev = Dev::new();
        let mut cli = Cli::connect(e.addr, &dev, None).unwrap();
        cli.send_raw(&raw_header(t.as_u16(), 2, 0));
        cli.send_raw(b"{}");
        assert_eq!(cli.expect_error(), 1009, "{t:?}");
        cli.expect_closed();
        e.wait_idle_conns();
    }
    assert_eq!(e.session.status().failures, 0);
    assert_eq!(e.session.status().state, "listening");
}

#[test]
fn oversize_preauth_frame_is_refused_without_reading_body() {
    let e = env();
    let mut cli = Cli::connect(e.addr, &Dev::new(), None).unwrap();
    cli.send_raw(&raw_header(MsgType::PairRequest.as_u16(), 16 * 1024 + 1, 0));
    assert_eq!(cli.expect_error(), 1003);
    cli.expect_closed();
}

#[test]
fn bad_magic_and_version_close_the_connection() {
    let e = env();
    let mut cli = Cli::connect(e.addr, &Dev::new(), None).unwrap();
    cli.send_raw(&[0x58]);
    assert_eq!(cli.expect_error(), 1001);
    e.wait_idle_conns();
    let mut cli = Cli::connect(e.addr, &Dev::new(), None).unwrap();
    let mut h = raw_header(MsgType::PairRequest.as_u16(), 2, 0);
    h[2] = 9;
    cli.send_raw(&h);
    assert_eq!(cli.expect_error(), 1002);
}

#[test]
fn malformed_json_and_duplicate_keys_are_refused() {
    let e = env();
    let dev = Dev::new();
    let mut cli = Cli::connect(e.addr, &dev, None).unwrap();
    let mut h = raw_header(MsgType::PairRequest.as_u16(), 9, 0);
    h[6..22].copy_from_slice(&dev.id_bytes);
    cli.send_raw(&h);
    cli.send_raw(b"{not json");
    assert_eq!(cli.expect_error(), 1004);
    e.wait_idle_conns();
    let mut cli = Cli::connect(e.addr, &dev, None).unwrap();
    let body = br#"{"device_id":"a","device_id":"b"}"#;
    let mut h = raw_header(MsgType::PairRequest.as_u16(), body.len() as u32, 0);
    h[6..22].copy_from_slice(&dev.id_bytes);
    cli.send_raw(&h);
    cli.send_raw(body);
    assert_eq!(cli.expect_error(), 1004);
}

#[test]
fn slowloris_header_drip_is_cut_by_header_limit() {
    let e = env();
    let mut cli = Cli::connect(e.addr, &Dev::new(), None).unwrap();
    let t = Instant::now();
    let h = raw_header(MsgType::PairRequest.as_u16(), 2, 0);
    cli.send_raw(&h[..3]); // magic은 맞고 나머지는 오지 않는다
    assert_eq!(cli.expect_error(), 1010);
    assert!(
        t.elapsed() < Duration::from_secs(3),
        "헤더 제한이 작동해야 함"
    );
}

#[test]
fn slow_body_is_cut_by_body_limit() {
    let e = env();
    let dev = Dev::new();
    let mut cli = Cli::connect(e.addr, &dev, None).unwrap();
    let mut h = raw_header(MsgType::PairRequest.as_u16(), 200, 0);
    h[6..22].copy_from_slice(&dev.id_bytes);
    cli.send_raw(&h);
    cli.send_raw(b"{\"device");
    assert_eq!(cli.expect_error(), 1010);
}

#[test]
fn silent_connection_is_cut_by_idle_limit() {
    let mut t = fast();
    t.first_request = Duration::from_millis(700);
    let e = env_with(0, t, true);
    let mut cli = Cli::connect(e.addr, &Dev::new(), None).unwrap();
    assert_eq!(cli.expect_error(), 1010);
    e.wait_idle_conns();
    assert_eq!(e.session.status().state, "listening");
}

#[test]
fn request_id_must_increase() {
    let e = env();
    let dev = Dev::new();
    let mut cli = Cli::connect(e.addr, &dev, None).unwrap();
    let req = Message::PairRequest(PairRequest {
        device_id: dev.id_str.clone(),
        name: "x".into(),
        platform: Platform::Android,
        public_key: STANDARD.encode(&dev.id.spki_der),
        key_alg: KeyAlg::P256,
        relay_uid: None,
        ts: None,
    });
    cli.send_at(500, MsgType::PairRequest, Flags::control(), &req);
    let _accept = cli.recv().unwrap();
    // 같은 request_id를 다시 쓴다.
    cli.send_at(
        500,
        MsgType::PairReveal,
        Flags::control(),
        &Message::PairReveal(PairReveal::from_new_device(&[0; 16], &[0; 32])),
    );
    assert_eq!(cli.expect_error(), 1007);
    e.wait_idle_conns();
    assert_eq!(e.session.status().failures, 0);
}

#[test]
fn out_of_order_messages_are_refused() {
    let e = env();
    let confirm = Message::PairConfirm(PairConfirm {
        sas_ok: true,
        signature: b64_encode(&[0u8; 64]),
    });
    // PAIR_REQUEST 없이 PAIR_CONFIRM
    let dev = Dev::new();
    let mut cli = Cli::connect(e.addr, &dev, None).unwrap();
    cli.send(MsgType::PairConfirm, &confirm);
    assert_eq!(cli.expect_error(), 1004);
    e.wait_idle_conns();
    // ACCEPT 뒤에 REVEAL이 아니라 CONFIRM
    let mut cli = Cli::connect(e.addr, &dev, None).unwrap();
    request(&mut cli, &dev, &dev.id.spki_der);
    let _ = cli.recv().unwrap();
    cli.send(MsgType::PairConfirm, &confirm);
    assert_eq!(cli.expect_error(), 1004);
}

#[test]
fn reveal_with_wrong_direction_fields_is_malformed_and_not_counted() {
    let e = env();
    let dev = Dev::new();
    let mut cli = Cli::connect(e.addr, &dev, None).unwrap();
    request(&mut cli, &dev, &dev.id.spki_der);
    let _ = cli.recv().unwrap();
    cli.send(
        MsgType::PairReveal,
        &Message::PairReveal(PairReveal {
            nonce_a: Some(b64_encode(&[1u8; 16])),
            nonce_b: Some(b64_encode(&[2u8; 16])),
            pair_code_proof: Some(b64_encode(&[3u8; 32])),
            ts: None,
        }),
    );
    assert_eq!(cli.expect_error(), 1004);
    e.wait_idle_conns();
    assert_eq!(e.session.status().failures, 0);
}

// ───────────────────────── 기기 상한·정보 ─────────────────────────

#[test]
fn eight_devices_still_start_and_a_new_phone_gets_2008() {
    let store = new_store("lim");
    add_old_devices(&store, 8);
    let e = start_env(store, fast(), true, 1_000_000);
    assert!(e.info.at_limit);
    let r = drive(e.addr, Dev::new(), &e.code(), None, Fault::default());
    assert_eq!(r.err().unwrap(), "ERR 2008");
    let st = e.wait_state("failed", 5);
    let r = st.result.unwrap();
    assert!(r.message.contains("8대"));
    assert!(!r.message.contains("2008"));
    assert_eq!(e.store.devices().unwrap().len(), 8);
}

#[test]
fn eight_devices_allow_re_registering_the_same_device_id() {
    let store = new_store("lim2");
    add_old_devices(&store, 7);
    let dev = Dev::new();
    store
        .add_device(
            DeviceRecord {
                device_id: dev.id_str.to_uppercase(),
                name: "옛 이름".into(),
                platform: "android".into(),
                spki: "AA==".into(),
                fp: "00".repeat(32),
                key_epoch: 1,
                paired_at: 1,
            },
            &[9u8; 32],
        )
        .unwrap();
    assert_eq!(store.device_count().unwrap(), 8);
    let e = start_env(store, fast(), true, 1_000_000);
    let ((_, key), epoch) = full_success_with(&e, dev, None);
    assert_eq!(epoch, 2);
    assert_eq!(
        e.store.device_count().unwrap(),
        8,
        "교체는 기기 수를 늘리지 않는다"
    );
    let d = e
        .store
        .devices()
        .unwrap()
        .into_iter()
        .find(|d| d.name == "시험 폰")
        .unwrap();
    assert_eq!(e.store.relay_key(&d.device_id).unwrap(), Some(key));
}

#[test]
fn broken_identity_start_fails_with_plain_message() {
    let store = new_store("broken");
    store.load_or_create_identity("PC").unwrap();
    let dir = tmpdir("broken2");
    // 보안 저장소를 비운 같은 폴더를 새로 연다.
    let s2 = Arc::new(
        AppStore::open(&dir, Arc::new(DirSecrets::new(dir.join("sec")).unwrap())).unwrap(),
    );
    std::fs::write(
        dir.join("self.json"),
        br#"{"version":1,"device_id":"5f0c2a1e-8c52-4f6e-9a2b-1d3c4e5f6a7b","name":"PC"}"#,
    )
    .unwrap();
    let err = PairSession::start(s2, test_opts(fast(), true))
        .err()
        .unwrap();
    assert_eq!(err, ERR_IDENTITY_BROKEN);
}

// ───────────────────────── 점유·소유권·시계·이름 ─────────────────────────

#[test]
fn clean_peer_name_strips_hidden_characters_and_cuts_on_char_boundary() {
    assert_eq!(clean_peer_name("  철수\u{0007}의 폰\n "), "철수의 폰");
    // 방향 제어·제로폭·줄/문단 구분 제거
    let evil = "A\u{202E}B\u{202A}\u{202B}\u{202C}\u{202D}\u{2066}\u{2067}\u{2068}\u{2069}C\u{200B}\u{200C}\u{200D}\u{200E}\u{200F}D\u{FEFF}E\u{2028}F\u{2029}G";
    assert_eq!(clean_peer_name(evil), "ABCDEFG");
    assert_eq!(clean_peer_name("\u{200B}\u{202E} "), "이름 없는 기기");
    // 64바이트를 문자 경계에서 자른다(한글 3바이트 x 22 = 66 -> 21자 63바이트).
    let long = "가".repeat(22);
    let c = clean_peer_name(&long);
    assert_eq!(c.len(), 63);
    assert!(long.starts_with(&c));
    let emoji = "😀".repeat(20); // 4바이트 x 16 = 64
    assert_eq!(clean_peer_name(&emoji).len(), 64);
    // 자른 끝의 공백은 남기지 않는다.
    let sp = format!("{}{}", "a".repeat(63), " b");
    assert_eq!(clean_peer_name(&sp), "a".repeat(63));
}

#[test]
fn hostile_name_in_request_is_cleaned_in_status_and_store() {
    let e = env();
    let dev = Dev::new();
    let mut cli = Cli::connect(e.addr, &dev, None).unwrap();
    let req = Message::PairRequest(PairRequest {
        device_id: dev.id_str.clone(),
        name: "\u{202E}폰\u{200B}A".into(),
        platform: Platform::Android,
        public_key: STANDARD.encode(&dev.id.spki_der),
        key_alg: KeyAlg::P256,
        relay_uid: None,
        ts: None,
    });
    cli.send(MsgType::PairRequest, &req);
    let _ = cli.recv().unwrap();
    let st = e.wait_state("checking", 5);
    assert_eq!(st.peer_name.as_deref(), Some("폰A"));
}

#[test]
fn stale_connection_cannot_change_the_mode_of_a_newer_one() {
    let e = env();
    let sh = e.session.sh.clone();
    let a = sh.claim_slot().unwrap();
    // 아직 PAIR_REQUEST를 안 보낸 A는 새 연결 B에게 밀린다.
    let b = sh.claim_slot().unwrap();
    assert_ne!(a, b);
    assert_eq!(sh.mode().stage(), Stage::Connected);
    // 늦게 정리하는 A는 모드를 건드리지 못한다.
    sh.release_slot(a);
    assert_eq!(sh.mode().stage(), Stage::Connected, "남의 연결 상태를 바꿈");
    assert_eq!(sh.owner.load(Ordering::SeqCst), b);
    // 소유자 B가 닫으면 대기로 돌아간다.
    sh.release_slot(b);
    assert_eq!(sh.mode().stage(), Stage::Listening);
    // 요청을 보낸 연결은 밀리지 않는다(BUSY).
    let c = sh.claim_slot().unwrap();
    sh.mark_requested(c).unwrap();
    assert_eq!(sh.claim_slot().unwrap_err(), ErrorCode::PairBusy);
    assert_eq!(sh.owner.load(Ordering::SeqCst), c);
}

#[test]
fn connection_that_never_sends_a_request_is_evicted_by_a_real_phone() {
    let e = env();
    let mut stray = Cli::connect(e.addr, &Dev::new(), None).unwrap(); // TLS까지만, 요청 없음
    std::thread::sleep(Duration::from_millis(200));
    assert_eq!(e.session.status().state, "connected");
    full_success(&e, None); // 진짜 폰이 들어와 끝까지 등록된다.
    assert!(e.session.status().other_attempts >= 1);
    // 밀려난 연결은 닫혔다.
    stray.expect_closed();
}

#[test]
fn busy_and_eviction_are_counted_for_the_screen() {
    let e = env();
    let d1 = Dev::new();
    let mut c1 = Cli::connect(e.addr, &d1, None).unwrap();
    request(&mut c1, &d1, &d1.id.spki_der);
    let _ = c1.recv().unwrap();
    assert_eq!(e.session.status().other_attempts, 0);
    let mut c2 = Cli::connect(e.addr, &Dev::new(), None).unwrap();
    assert_eq!(c2.expect_error(), 2009);
    assert_eq!(e.session.status().other_attempts, 1);
}

#[test]
fn no_request_within_first_request_limit_is_cut_quickly_even_if_idle_is_long() {
    let mut t = fast();
    t.first_request = Duration::from_millis(500);
    t.idle = Duration::from_secs(30);
    let e = env_with(0, t, true);
    let start = Instant::now();
    let mut cli = Cli::connect(e.addr, &Dev::new(), None).unwrap();
    assert_eq!(cli.expect_error(), 1010);
    assert!(start.elapsed() < Duration::from_secs(3));
    assert_eq!(Timing::default().first_request, Duration::from_secs(5));
    e.wait_idle_conns();
    assert_eq!(e.session.status().state, "listening");
}

#[test]
fn only_one_unfinished_handshake_per_ip_and_a_real_client_gets_in_afterwards() {
    let e = env();
    let mut stall = TcpStream::connect(e.addr).unwrap(); // TLS를 시작하지 않는 연결
    let end = Instant::now() + Duration::from_secs(5);
    while e.session.active_connections() < 1 {
        assert!(Instant::now() < end, "연결이 받아지지 않음");
        std::thread::sleep(Duration::from_millis(10));
    }
    let mut second = TcpStream::connect(e.addr).unwrap();
    second
        .set_read_timeout(Some(Duration::from_secs(2)))
        .unwrap();
    let mut b = [0u8; 8];
    // 같은 IP의 두 번째 미완료 연결은 곧바로 끊긴다.
    assert!(matches!(second.read(&mut b), Ok(0) | Err(_)));
    std::thread::sleep(Duration::from_millis(100));
    assert_eq!(e.session.active_connections(), 1);
    drop(second);
    let _ = stall.write_all(&[0]);
    drop(stall);
    e.wait_idle_conns();
    full_success(&e, None);
}

#[test]
fn mode_time_uses_the_mode_clock_not_the_wall_clock() {
    let store = new_store("clk");
    let mode_now = Arc::new(AtomicU64::new(1_000));
    let wall_now = Arc::new(AtomicU64::new(5_000_000));
    let (session, info) = PairSession::start_with_clocks(
        store.clone(),
        test_opts(fast(), true),
        Arc::new(FakeClock(mode_now.clone())),
        Arc::new(FakeClock(wall_now.clone())),
    )
    .unwrap();
    assert_eq!(info.expires_at, 5_000 + 120, "만료 표시는 벽시계");
    // 벽시계가 크게 뒤로 가도 모드는 그대로.
    wall_now.store(0, Ordering::SeqCst);
    let st = session.status();
    assert_eq!(st.state, "listening");
    assert_eq!(st.mode_remaining_secs, 120);
    // 모드 시계가 120초 흐르면 만료.
    mode_now.fetch_add(120_000, Ordering::SeqCst);
    assert_eq!(session.status().state, "failed");
    let m = MonotonicClock::new();
    let a = m.now_ms();
    std::thread::sleep(Duration::from_millis(30));
    assert!(m.now_ms() >= a + 25);
}

#[test]
fn user_visible_notices_mention_other_devices_may_have_sent_wrong_codes() {
    let e = env();
    assert_eq!(wrong_code_attempt(&e), "ERR 2003");
    e.wait_idle_conns();
    let n = e.session.status().notice.unwrap();
    assert!(
        n.contains("다른 기기가 틀린 코드를 보냈을 수도 있어요"),
        "{n}"
    );
    for _ in 0..4 {
        wrong_code_attempt(&e);
        e.wait_idle_conns();
    }
    let m = e.wait_state("failed", 5).result.unwrap().message;
    assert!(
        m.contains("다른 기기가 틀린 코드를 보냈을 수도 있어요"),
        "{m}"
    );
    assert!(!m.contains("페어링"), "{m}");
}

#[test]
fn qr_payload_has_spec_fields_and_matches_info() {
    let e = env();
    let raw = qr_payload(
        &e.info.device_id,
        &e.info.fp,
        &e.info.host,
        e.info.port,
        &e.code().replace('-', ""),
        e.info.expires_at,
    );
    let v: serde_json::Value =
        serde_json::from_slice(&URL_SAFE_NO_PAD.decode(raw).unwrap()).unwrap();
    assert_eq!(v["lb"], 1);
    assert_eq!(v["id"], e.info.device_id);
    assert_eq!(v["fp"].as_str().unwrap().len(), 64);
    assert_eq!(v["host"], "127.0.0.1");
    assert_eq!(v["port"], e.info.port);
    assert_eq!(v["code"].as_str().unwrap().len(), 16);
    assert_eq!(v["exp"], 1_000_000 / 1000 + 120);
    assert_eq!(v.as_object().unwrap().len(), 7);
    assert!(e.info.qr_svg.starts_with("<svg"));
    assert!(!e.info.qr_svg.contains("<script"));
    assert_eq!(e.info.code_display.len(), 19);
    assert_eq!(e.info.code_display.matches('-').count(), 3);
    assert!(lb_core::pairing::is_valid_code_format(&e.info.code_display));
}

#[test]
fn status_json_never_contains_code_or_secrets() {
    let e = env();
    let (_dev, key) = full_success(&e, None);
    let json = serde_json::to_string(&e.session.status()).unwrap();
    let code = e.code().replace('-', "");
    assert!(!json.contains(&code));
    assert!(!json.contains(&STANDARD.encode(key)));
    assert!(!json.contains("relay_key\""));
}

#[test]
fn generated_codes_are_unique_and_well_formed() {
    let mut seen = std::collections::HashSet::new();
    for _ in 0..50 {
        let c = encode_code(&rand_bytes::<10>().unwrap());
        assert_eq!(c.len(), 16);
        assert!(lb_core::pairing::is_valid_code_format(&c));
        assert!(seen.insert(c));
    }
}

#[test]
fn nonce_commit_mismatch_is_detected_by_the_new_device_check() {
    // 새 기기 쪽 검증(4.4 ④): 공개된 nonce_b가 commit_b와 다르면 거부해야 한다.
    let spki = Identity::generate("e").unwrap().spki_der;
    let nonce_b = [4u8; 16];
    let commit = commit_nonce_b(&nonce_b, &spki);
    assert!(verify_commit(&commit, &nonce_b, &spki).is_ok());
    let mut other = nonce_b;
    other[0] ^= 1;
    assert_eq!(
        verify_commit(&commit, &other, &spki),
        Err(ErrorCode::AuthFailed)
    );
    let spki2 = Identity::generate("e2").unwrap().spki_der;
    assert_eq!(
        verify_commit(&commit, &nonce_b, &spki2),
        Err(ErrorCode::AuthFailed)
    );
}

#[test]
fn server_withholds_nonce_b_until_proof_is_valid() {
    let e = env();
    let dev = Dev::new();
    let mut cli = Cli::connect(e.addr, &dev, None).unwrap();
    request(&mut cli, &dev, &dev.id.spki_der);
    let _ = cli.recv().unwrap();
    cli.send(
        MsgType::PairReveal,
        &Message::PairReveal(PairReveal::from_new_device(&[1u8; 16], &[2u8; 32])),
    );
    let (_, m) = cli.recv().unwrap();
    assert!(
        matches!(m, Message::Error(ErrorMsg { code: 2003, .. })),
        "{m:?}"
    );
}

#[test]
fn mdns_txt_reports_pairing_only_in_mode() {
    use crate::mdns::{build_txt, experimental_device_id};
    let id = experimental_device_id(&"ab".repeat(32));
    let mk = |pairing| {
        build_txt(&TxtParams {
            device_id: &id,
            fp_hex: &"ab".repeat(32),
            name: "n",
            platform: "windows",
            pairing,
            features: &[],
            relay_enabled: false,
        })
        .unwrap()
    };
    assert_eq!(mk(true)["m"], "pairing");
    assert_eq!(mk(false)["m"], "ready");
}

#[test]
fn identity_is_stable_across_sessions_so_fp_stays_the_same() {
    let e = env();
    let fp1 = e.info.fp.clone();
    let code1 = e.info.code_display.clone();
    let store = e.store.clone();
    drop(e.session);
    let (_s2, info2) = PairSession::start(store, test_opts(fast(), true)).unwrap();
    assert_eq!(fp1, info2.fp);
    assert_ne!(code1, info2.code_display, "새 모드는 새 코드");
}
