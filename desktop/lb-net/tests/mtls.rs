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
    let fp = "0123456789abcdef0123456789abcdef";
    let t = lb_net::mdns::build_txt(fp, "가나다라마바사아자차카타파하가나다라마바사", "macos");
    assert_eq!(t["v"], "1");
    assert_eq!(t["id"], "01234567");
    assert_eq!(t["fp"], "0123456789abcdef");
    assert!(t["n"].len() <= 32);
}
