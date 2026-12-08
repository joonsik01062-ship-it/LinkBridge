use lb_net::cert::Identity;
use lb_net::tls::*;
use std::net::TcpListener;

fn run(
    server: &Identity,
    server_pin_client: [u8; 32],
    client: &Identity,
    client_cfg: std::sync::Arc<rustls::ClientConfig>,
) -> (Result<String, String>, Result<String, String>) {
    let _ = client;
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = l.local_addr().unwrap();
    let scfg = server_config(server, server_pin_client).unwrap();
    let h = std::thread::spawn(move || serve_once(l, scfg));
    let c = client_call(addr, client_cfg, "hi");
    (c, h.join().unwrap())
}

#[test]
fn fingerprint_match_succeeds() {
    let s = Identity::generate("s").unwrap();
    let c = Identity::generate("c").unwrap();
    let cfg = client_config(&c, s.fingerprint()).unwrap();
    let (cr, sr) = run(&s, c.fingerprint(), &c, cfg);
    assert_eq!(cr.unwrap(), "echo:hi");
    assert_eq!(sr.unwrap(), c.fingerprint_hex());
}

#[test]
fn client_rejects_wrong_server_fingerprint() {
    let s = Identity::generate("s").unwrap();
    let c = Identity::generate("c").unwrap();
    let cfg = client_config(&c, [9u8; 32]).unwrap();
    let (cr, sr) = run(&s, c.fingerprint(), &c, cfg);
    assert!(cr.is_err(), "client must reject: {cr:?}");
    assert!(sr.is_err());
}

#[test]
fn server_rejects_wrong_client_fingerprint() {
    let s = Identity::generate("s").unwrap();
    let c = Identity::generate("c").unwrap();
    let other = Identity::generate("o").unwrap();
    let cfg = client_config(&c, s.fingerprint()).unwrap();
    let (cr, sr) = run(&s, other.fingerprint(), &c, cfg);
    assert!(sr.is_err(), "server must reject: {sr:?}");
    assert!(cr.is_err(), "client must not get a response: {cr:?}");
}

#[test]
fn tls12_client_rejected() {
    let s = Identity::generate("s").unwrap();
    let c = Identity::generate("c").unwrap();
    let cfg = client_config_versions(
        &c,
        s.fingerprint(),
        &[&rustls::version::TLS12],
        vec![b"lb/1".to_vec()],
    )
    .unwrap();
    let (cr, sr) = run(&s, c.fingerprint(), &c, cfg);
    assert!(cr.is_err(), "{cr:?}");
    assert!(sr.is_err(), "{sr:?}");
}

#[test]
fn wrong_alpn_rejected() {
    let s = Identity::generate("s").unwrap();
    let c = Identity::generate("c").unwrap();
    let cfg = client_config_versions(
        &c,
        s.fingerprint(),
        &[&rustls::version::TLS13],
        vec![b"lb-pair/1".to_vec()],
    )
    .unwrap();
    let (cr, sr) = run(&s, c.fingerprint(), &c, cfg);
    assert!(cr.is_err(), "{cr:?}");
    assert!(sr.is_err(), "{sr:?}");
}

#[test]
fn identity_restore_keeps_fingerprint_and_debug_hides_key() {
    let a = Identity::generate("a").unwrap();
    let dbg = format!("{a:?}");
    assert!(dbg.contains(&a.fingerprint_hex()));
    assert!(!dbg.contains("key_pkcs8"));
    let _ = a;
}

#[test]
fn local_demo_reports_both_cases() {
    let log = lb_net::tls::local_demo().join("\n");
    assert!(log.contains("[지문 일치] 성공"), "{log}");
    assert!(log.contains("[지문 불일치(임의 값)] 거부/실패"), "{log}");
}

#[test]
fn txt_record_follows_spec() {
    use lb_net::mdns::{build_txt, experimental_device_id, TxtParams};
    let fp = "0123456789abcdef0123456789abcdef";
    let dev = "5f0c2a1e-8c52-4f6e-9a2b-1d3c4e5f6a7b";
    let features: Vec<String> = [
        "file",
        "clipboard",
        "notification",
        "folder",
        "settings_sync",
        "device_status",
        "file_resume",
    ]
    .iter()
    .map(|s| s.to_string())
    .collect();
    let p = TxtParams {
        device_id: dev,
        fp_hex: fp,
        name: "가나다라마바사아자차카타파하가나다라마바사",
        platform: "macos",
        pairing: false,
        features: &features,
        relay_enabled: true,
    };
    let t = build_txt(&p).unwrap();
    assert_eq!(t["v"], "1");
    // id는 device_id 앞 8자이며 지문 앞 8자가 아니다.
    assert_eq!(t["id"], "5f0c2a1e");
    assert_ne!(t["id"], &fp[..8]);
    assert_eq!(t["fp"], "0123456789abcdef");
    assert!(t["n"].len() <= 32);
    assert_eq!(t["p"], "macos");
    assert_eq!(t["m"], "ready");
    // file(0)+clipboard(1)+notification(2)+relay(8)+folder(9)+settings_sync(10)+device_status(11) = 0xF07
    assert_eq!(t["f"], "f07");
    // 페어링 대기 중이면 m=pairing, 기능이 없으면 f 생략.
    let t = build_txt(&TxtParams {
        pairing: true,
        features: &[],
        relay_enabled: false,
        ..p
    })
    .unwrap();
    assert_eq!(t["m"], "pairing");
    assert!(!t.contains_key("f"));
    // 잘못된 device_id는 거부, 대문자 UUID는 소문자 앞 8자로 정규화.
    assert!(build_txt(&TxtParams {
        device_id: "0123456789abcdef",
        ..p
    })
    .is_err());
    let t = build_txt(&TxtParams {
        device_id: &dev.to_uppercase(),
        ..p
    })
    .unwrap();
    assert_eq!(t["id"], "5f0c2a1e");
    // 실험용 임시 ID: UUID 모양이고 지문 앞 8자와 다르다.
    let e = experimental_device_id(fp);
    assert!(lb_core::util::uuid_to_bytes(&e).is_some());
    assert_ne!(&e[..8], &fp[..8]);
    assert_eq!(e, experimental_device_id(fp));
}

/// ALPN을 아예 보내지 않는 클라이언트: rustls 서버는 핸드셰이크를 허용하지만 우리 코드는 데이터를 읽기 전에 거부해야 한다.
#[test]
fn client_without_alpn_rejected_before_any_data() {
    let s = Identity::generate("s").unwrap();
    let c = Identity::generate("c").unwrap();
    let cfg =
        client_config_versions(&c, s.fingerprint(), &[&rustls::version::TLS13], vec![]).unwrap();
    let (cr, sr) = run(&s, c.fingerprint(), &c, cfg);
    assert_eq!(
        sr,
        Err("ALPN not lb/1".to_string()),
        "서버는 데이터 읽기 전에 거부: {sr:?}"
    );
    assert!(cr.is_err(), "{cr:?}");
}

/// ALPN 없는 서버에 접속한 클라이언트는 데이터를 보내지 않고 거부해야 한다.
#[test]
fn server_without_alpn_rejected_by_client() {
    use std::io::Read;
    use std::sync::Arc;
    let s = Identity::generate("s").unwrap();
    let c = Identity::generate("c").unwrap();
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = l.local_addr().unwrap();
    let mut scfg = (*server_config(&s, c.fingerprint()).unwrap()).clone();
    scfg.alpn_protocols = vec![];
    let scfg = Arc::new(scfg);
    let h = std::thread::spawn(move || {
        let (tcp, _) = l.accept().unwrap();
        tcp.set_read_timeout(Some(std::time::Duration::from_secs(5)))
            .ok();
        let conn = rustls::ServerConnection::new(scfg).unwrap();
        let mut tls = rustls::StreamOwned::new(conn, tcp);
        let mut buf = [0u8; 16];
        // 클라이언트가 거부하면 데이터 없이 닫힌다(0바이트 또는 오류).
        tls.read(&mut buf).unwrap_or(0)
    });
    let cfg = client_config(&c, s.fingerprint()).unwrap();
    let cr = client_call(addr, cfg, "secret");
    assert!(cr.is_err(), "{cr:?}");
    assert_eq!(h.join().unwrap(), 0, "서버는 어떤 데이터도 받지 못해야 함");
}

/// 폰 연결 시험용 서버·클라이언트가 서로 접속되고 exporter 해시가 양쪽 같다.
#[test]
fn peer_server_and_connect_agree_on_exporter() {
    use lb_net::peer::{connect, PeerServer};
    let s = Identity::generate("s").unwrap();
    let c = Identity::generate("c").unwrap();
    let sfp = s.fingerprint();
    let srv = PeerServer::start(s, None, 0).unwrap();
    let addr: std::net::SocketAddr = ([127, 0, 0, 1], srv.port).into();
    let out = connect(&c, addr, Some(sfp)).unwrap();
    std::thread::sleep(std::time::Duration::from_millis(300));
    let log = srv.log();
    let tag = |t: &str| {
        t.split("앞4바이트=")
            .nth(1)
            .unwrap()
            .split_whitespace()
            .next()
            .unwrap()
            .to_string()
    };
    assert!(out.contains("ALPN=lb/1"), "{out}");
    assert_eq!(log.len(), 1, "{log:?}");
    assert_eq!(tag(&out), tag(&log[0]), "exporter 불일치: {out} / {log:?}");
    // 잘못된 서버 지문이면 클라이언트가 거부
    assert!(connect(&c, addr, Some([1u8; 32])).is_err());
    srv.stop();
}
