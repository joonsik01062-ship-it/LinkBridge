//! PeerServer 견고성: 동시 접속, 접속 상한, 핸드셰이크 시간 제한, 느린 클라이언트, 중간 끊김, 로그 상한, 중지 정리.
use lb_net::cert::Identity;
use lb_net::peer::{connect, Limits, PeerServer};
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::time::{Duration, Instant};

fn lim(max_conns: usize, ms: u64, log_cap: usize) -> Limits {
    Limits {
        max_conns,
        conn_timeout: Duration::from_millis(ms),
        log_cap,
    }
}

fn setup(limits: Limits) -> (PeerServer, Identity, [u8; 32], SocketAddr) {
    let s = Identity::generate("s").unwrap();
    let c = Identity::generate("c").unwrap();
    let sfp = s.fingerprint();
    let srv = PeerServer::start_with(s, c.fingerprint(), 0, limits).unwrap();
    let addr: SocketAddr = ([127, 0, 0, 1], srv.port).into();
    (srv, c, sfp, addr)
}

fn wait_until(what: &str, secs: u64, mut f: impl FnMut() -> bool) {
    let end = Instant::now() + Duration::from_secs(secs);
    while Instant::now() < end {
        if f() {
            return;
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    panic!("시간 안에 안 됨: {what}");
}

/// 상대가 연결을 닫았는지(EOF 또는 오류) `secs`초 안에 확인.
fn closed_within(tcp: &mut TcpStream, secs: u64) -> bool {
    tcp.set_read_timeout(Some(Duration::from_millis(100))).ok();
    let end = Instant::now() + Duration::from_secs(secs);
    let mut b = [0u8; 256];
    while Instant::now() < end {
        match tcp.read(&mut b) {
            Ok(0) => return true,
            Ok(_) => {}
            Err(e)
                if matches!(
                    e.kind(),
                    std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut
                ) => {}
            Err(_) => return true,
        }
    }
    false
}

#[test]
fn slow_idle_clients_do_not_block_a_real_client() {
    let (srv, c, sfp, addr) = setup(lim(8, 5000, 200));
    let _idle: Vec<TcpStream> = (0..4).map(|_| TcpStream::connect(addr).unwrap()).collect();
    wait_until("idle 4개 처리 중", 3, || srv.active_connections() == 4);
    let t = Instant::now();
    let out = connect(&c, addr, sfp).unwrap();
    assert!(out.contains("ALPN=lb/1"), "{out}");
    assert!(t.elapsed() < Duration::from_secs(3), "직렬 처리처럼 막힘");
}

#[test]
fn concurrent_real_clients_all_succeed() {
    let (srv, c, sfp, addr) = setup(lim(8, 5000, 200));
    let c = std::sync::Arc::new(c);
    let hs: Vec<_> = (0..6)
        .map(|_| {
            let c = c.clone();
            std::thread::spawn(move || connect(&c, addr, sfp))
        })
        .collect();
    for h in hs {
        h.join().unwrap().unwrap();
    }
    wait_until("로그 6줄", 3, || srv.log().len() == 6);
    assert!(
        srv.log().iter().all(|l| l.contains("성공")),
        "{:?}",
        srv.log()
    );
}

#[test]
fn over_limit_is_closed_immediately_and_logged() {
    let (srv, c, sfp, addr) = setup(lim(2, 5000, 200));
    let _a = TcpStream::connect(addr).unwrap();
    let _b = TcpStream::connect(addr).unwrap();
    wait_until("2개 처리 중", 3, || srv.active_connections() == 2);
    let mut third = TcpStream::connect(addr).unwrap();
    assert!(
        closed_within(&mut third, 2),
        "상한 초과 접속은 즉시 닫혀야 함"
    );
    wait_until("상한 로그", 2, || {
        srv.log().iter().any(|l| l.contains("동시 접속 상한"))
    });
    // 상한이 찬 동안 진짜 클라이언트도 거절되고, 자리가 나면 다시 된다.
    drop(_a);
    drop(_b);
    wait_until("자리 비움", 8, || srv.active_connections() == 0);
    connect(&c, addr, sfp).unwrap();
}

#[test]
fn silent_client_is_cut_by_overall_deadline() {
    let (srv, _c, _sfp, addr) = setup(lim(8, 800, 200));
    let mut idle = TcpStream::connect(addr).unwrap();
    assert!(closed_within(&mut idle, 3), "시간 제한 뒤 서버가 닫아야 함");
    wait_until("처리 끝", 2, || srv.active_connections() == 0);
    assert!(
        srv.log().iter().any(|l| l.contains("시간 초과")),
        "{:?}",
        srv.log()
    );
}

#[test]
fn slowloris_drip_feed_is_cut_by_overall_deadline() {
    let (srv, _c, _sfp, addr) = setup(lim(8, 1000, 200));
    let mut t = TcpStream::connect(addr).unwrap();
    t.set_write_timeout(Some(Duration::from_millis(200))).ok();
    let start = Instant::now();
    // TLS 레코드 헤더 일부를 아주 천천히(300ms마다 1바이트) 보낸다. 바이트마다 시간 제한이 갱신되면 끊기지 않는다.
    let mut cut = false;
    for b in [0x16u8, 0x03, 0x01, 0x02, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00] {
        if t.write_all(&[b]).is_err() {
            cut = true;
            break;
        }
        std::thread::sleep(Duration::from_millis(300));
        if start.elapsed() > Duration::from_millis(1800) {
            break;
        }
    }
    assert!(
        cut || closed_within(&mut t, 2),
        "slowloris가 전체 제한을 넘겨 버팀"
    );
    assert!(start.elapsed() < Duration::from_millis(3500));
    wait_until("처리 끝", 2, || srv.active_connections() == 0);
}

#[test]
fn drop_during_handshake_is_logged_and_server_keeps_working() {
    let (srv, c, sfp, addr) = setup(lim(8, 5000, 200));
    {
        let mut t = TcpStream::connect(addr).unwrap();
        t.write_all(&[0x16, 0x03, 0x01, 0x00, 0x80, 0x01, 0x00])
            .unwrap();
    } // 도중에 끊김
    wait_until("실패 로그", 3, || {
        srv.log().iter().any(|l| l.contains("실패"))
    });
    wait_until("처리 끝", 3, || srv.active_connections() == 0);
    connect(&c, addr, sfp).unwrap();
}

#[test]
fn wrong_client_fingerprint_is_rejected() {
    let (srv, _c, sfp, addr) = setup(lim(8, 5000, 200));
    let other = Identity::generate("x").unwrap();
    // TLS 1.3에서는 클라이언트 쪽 핸드셰이크가 먼저 끝날 수 있어 연결 자체는 성공으로 보일 수 있다.
    // 서버가 접속을 받아 주지 않는다는 것은 서버 로그(실패)와 응답 없음으로 확인한다.
    let r = connect(&other, addr, sfp);
    assert!(r.is_err(), "{r:?}");
    wait_until("실패 로그", 3, || {
        srv.log().iter().any(|l| l.contains("실패"))
    });
}

#[test]
fn log_is_bounded_ring_buffer() {
    let (srv, _c, _sfp, addr) = setup(lim(8, 5000, 5));
    for _ in 0..12 {
        drop(TcpStream::connect(addr).unwrap());
        std::thread::sleep(Duration::from_millis(30));
    }
    wait_until("처리 끝", 5, || srv.active_connections() == 0);
    std::thread::sleep(Duration::from_millis(200));
    let l = srv.log();
    assert_eq!(l.len(), 5, "{l:?}");
}

#[test]
fn stop_cleans_up_and_port_can_be_reused() {
    let (srv, _c, _sfp, addr) = setup(lim(8, 5000, 200));
    let mut idle = TcpStream::connect(addr).unwrap();
    wait_until("처리 중", 3, || srv.active_connections() == 1);
    let t = Instant::now();
    srv.stop();
    assert!(t.elapsed() < Duration::from_secs(3));
    assert_eq!(srv.active_connections(), 0);
    assert!(closed_within(&mut idle, 2));
    // 같은 포트를 바로 다시 열 수 있다.
    let l = TcpListener::bind(("0.0.0.0", srv.port)).unwrap();
    drop(l);
    // 같은 고정 포트에 새 서버를 다시 시작할 수 있다.
    let s2 = Identity::generate("s2").unwrap();
    let again = PeerServer::start(s2, [1u8; 32], srv.port).unwrap();
    assert_eq!(again.port, srv.port);
}

#[cfg(feature = "open-pin-test")]
mod open_pin {
    use super::*;
    use lb_net::peer::{connect_opt, parse_pin, parse_pin_opt};

    #[test]
    fn open_pin_accepts_anyone_and_parse_rules() {
        let s = Identity::generate("s").unwrap();
        let c = Identity::generate("c").unwrap();
        let srv = PeerServer::start_opt(s, None, 0).unwrap();
        let addr: SocketAddr = ([127, 0, 0, 1], srv.port).into();
        let out = connect_opt(&c, addr, None).unwrap();
        assert!(out.contains("ALPN=lb/1"), "{out}");
        assert_eq!(parse_pin_opt("  ").unwrap(), None);
        assert!(parse_pin_opt(&"ab".repeat(32)).unwrap().is_some());
        assert!(parse_pin_opt("zz").is_err());
        assert!(parse_pin("").is_err(), "필수형은 빈 값을 거부");
    }
}

#[test]
fn strict_parse_pin_rejects_empty_and_bad() {
    use lb_net::peer::parse_pin;
    assert!(parse_pin("").is_err());
    assert!(parse_pin("abc").is_err());
    assert!(parse_pin(&"g".repeat(64)).is_err());
    assert_eq!(parse_pin(&"AB".repeat(32)).unwrap(), [0xab; 32]);
}
