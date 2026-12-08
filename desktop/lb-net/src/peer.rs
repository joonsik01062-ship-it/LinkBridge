//! 폰 연결 시험: 노트북이 서버로 접속을 받거나 폰 서버에 접속한다(같은 Wi-Fi).
//! 시험 프로토콜은 안드로이드 `LbTls`와 같다: 클라이언트가 "LB-TLS-TEST\n"을 보내면 서버가 "OK <상대 지문 앞 8자>\n"로 답한다.
//! 핸드셰이크 직후, 데이터를 주고받기 전에 ALPN `lb/1` 합의를 확인한다. 개인키는 로그에 남기지 않는다.
use crate::{
    cert::{spki_of_cert, Identity},
    tls::{client_config_inner, server_config_inner},
    ALPN_LB,
};
use rustls::{ClientConnection, ServerConnection, StreamOwned};
use sha2::{Digest, Sha256};
use std::collections::VecDeque;
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::sync::{
    atomic::{AtomicBool, AtomicUsize, Ordering},
    Arc, Mutex,
};
use std::time::{Duration, Instant};

const HELLO: &str = "LB-TLS-TEST";
/// 규격 4.4: label, context 없음, 길이 32.
const EXPORTER_LABEL: &[u8] = b"EXPORTER-LinkBridge-pair-v1";

fn exporter_tag(out: [u8; 32]) -> String {
    Sha256::digest(out)[..4]
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}

fn peer_fp(cert: Option<&[rustls::pki_types::CertificateDer<'static>]>) -> Result<String, String> {
    let c = cert.and_then(|c| c.first()).ok_or("상대 인증서 없음")?;
    let spki = spki_of_cert(c)?;
    Ok(lb_core::pairing::fingerprint_hex(&spki))
}

/// 64자 hex 지문 → 바이트. 형식이 틀리거나 비어 있으면 오류.
pub fn parse_pin(s: &str) -> Result<[u8; 32], String> {
    let s = s.trim().to_ascii_lowercase();
    if s.len() != 64 || !s.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err("지문은 hex 64자여야 합니다".into());
    }
    let mut out = [0u8; 32];
    for (i, o) in out.iter_mut().enumerate() {
        *o = u8::from_str_radix(&s[2 * i..2 * i + 2], 16).map_err(|e| e.to_string())?;
    }
    Ok(out)
}

/// 시험 전용: 빈 문자열이면 None(아무 상대나 허용).
#[cfg(feature = "open-pin-test")]
pub fn parse_pin_opt(s: &str) -> Result<Option<[u8; 32]>, String> {
    if s.trim().is_empty() {
        return Ok(None);
    }
    parse_pin(s)
        .map(Some)
        .map_err(|_| "지문은 hex 64자여야 합니다(비우면 아무 상대나 허용)".into())
}

/// 한 줄(최대 128바이트)을 읽는다. `before_read`는 읽기 직전마다 불리며(시간 제한 갱신용) 오류를 돌려주면 중단한다.
fn read_line_with<R: Read>(
    r: &mut R,
    mut before_read: impl FnMut(&mut R) -> Result<(), String>,
) -> Result<String, String> {
    let mut line = Vec::new();
    let mut b = [0u8; 1];
    while line.len() < 128 {
        before_read(r)?;
        match r.read(&mut b) {
            Ok(0) => break,
            Ok(_) if b[0] == b'\n' => return Ok(String::from_utf8_lossy(&line).to_string()),
            Ok(_) => line.push(b[0]),
            Err(e) if is_timeout(&e) => {}
            Err(e) => return Err(e.to_string()),
        }
    }
    Err("한 줄을 못 읽음".into())
}

fn is_timeout(e: &std::io::Error) -> bool {
    matches!(
        e.kind(),
        std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut
    )
}

/// 서버 동작 한도.
#[derive(Clone, Copy, Debug)]
pub struct Limits {
    /// 동시에 처리하는 접속 수 상한(초과하면 즉시 닫고 로그).
    pub max_conns: usize,
    /// 접속 하나가 핸드셰이크부터 응답까지 쓸 수 있는 전체 시간.
    pub conn_timeout: Duration,
    /// 로그 줄 상한(넘으면 오래된 줄부터 버림).
    pub log_cap: usize,
}

impl Default for Limits {
    fn default() -> Self {
        Self {
            max_conns: 8,
            conn_timeout: Duration::from_secs(5),
            log_cap: 200,
        }
    }
}

/// 소켓 읽기·쓰기 대기를 짧은 조각(250ms)으로 나눠, 전체 마감과 중지 신호를 자주 확인한다.
const SLICE: Duration = Duration::from_millis(250);

fn arm(tcp: &TcpStream, deadline: Instant, stop: &AtomicBool) -> Result<(), String> {
    if stop.load(Ordering::Relaxed) {
        return Err("서버 중지".into());
    }
    let left = deadline
        .checked_duration_since(Instant::now())
        .filter(|d| !d.is_zero())
        .ok_or("시간 초과(핸드셰이크·응답 전체 제한)")?;
    let t = left.min(SLICE);
    tcp.set_read_timeout(Some(t)).map_err(|e| e.to_string())?;
    tcp.set_write_timeout(Some(t)).map_err(|e| e.to_string())?;
    Ok(())
}

fn serve_conn(
    tcp: TcpStream,
    id: &Identity,
    pin: Option<[u8; 32]>,
    deadline: Instant,
    stop: &AtomicBool,
) -> Result<String, String> {
    tcp.set_nonblocking(false).ok();
    let cfg = server_config_inner(id, pin)?;
    let conn = ServerConnection::new(cfg).map_err(|e| e.to_string())?;
    let mut tls = StreamOwned::new(conn, tcp);
    while tls.conn.is_handshaking() {
        arm(&tls.sock, deadline, stop)?;
        match tls.conn.complete_io(&mut tls.sock) {
            Ok(_) => {}
            Err(e) if is_timeout(&e) => {}
            Err(e) => return Err(format!("핸드셰이크 실패: {e}")),
        }
    }
    if tls.conn.alpn_protocol() != Some(ALPN_LB) {
        return Err("ALPN lb/1 협상 안 됨, 데이터 교환 전에 중단".into());
    }
    let fp = peer_fp(tls.conn.peer_certificates())?;
    let mut ex = [0u8; 32];
    tls.conn
        .export_keying_material(&mut ex, EXPORTER_LABEL, None)
        .map_err(|e| format!("exporter 실패: {e}"))?;
    let hello = read_line_with(&mut tls, |t| arm(&t.sock, deadline, stop))?;
    if hello != HELLO {
        return Err("예상과 다른 첫 줄".into());
    }
    arm(&tls.sock, deadline, stop)?;
    tls.write_all(format!("OK {}\n", &fp[..8]).as_bytes())
        .map_err(|e| e.to_string())?;
    tls.flush().ok();
    tls.conn.send_close_notify();
    tls.flush().ok();
    Ok(format!(
        "성공: TLSv1.3, ALPN=lb/1, 상대 지문 {}..., exporter 해시 앞4바이트={}",
        &fp[..8],
        exporter_tag(ex)
    ))
}

type Log = Arc<Mutex<VecDeque<String>>>;

fn push_log(log: &Log, cap: usize, line: String) {
    if let Ok(mut g) = log.lock() {
        while g.len() >= cap.max(1) {
            g.pop_front();
        }
        g.push_back(line);
    }
}

/// 접속을 계속 받는 시험 서버. 접속마다 스레드를 쓰고(동시 상한 있음), 결과는 [`PeerServer::log`]에 줄로 쌓인다(상한 있는 링 버퍼).
pub struct PeerServer {
    stop: Arc<AtomicBool>,
    log: Log,
    active: Arc<AtomicUsize>,
    accept: Mutex<Option<std::thread::JoinHandle<()>>>,
    pub port: u16,
}

impl PeerServer {
    /// `pin`: 접속을 허용할 상대(클라이언트) 지문. `port` 0이면 자동.
    pub fn start(id: Identity, pin: [u8; 32], port: u16) -> Result<Self, String> {
        Self::start_with(id, pin, port, Limits::default())
    }

    pub fn start_with(
        id: Identity,
        pin: [u8; 32],
        port: u16,
        limits: Limits,
    ) -> Result<Self, String> {
        Self::start_inner(id, Some(pin), port, limits)
    }

    /// 시험 전용: `pin`이 None이면 아무 상대나 허용한다(feature `open-pin-test`).
    #[cfg(feature = "open-pin-test")]
    pub fn start_opt(id: Identity, pin: Option<[u8; 32]>, port: u16) -> Result<Self, String> {
        Self::start_inner(id, pin, port, Limits::default())
    }

    fn start_inner(
        id: Identity,
        pin: Option<[u8; 32]>,
        port: u16,
        limits: Limits,
    ) -> Result<Self, String> {
        let listener =
            TcpListener::bind(("0.0.0.0", port)).map_err(|e| format!("포트 열기 실패: {e}"))?;
        listener.set_nonblocking(true).map_err(|e| e.to_string())?;
        let port = listener.local_addr().map_err(|e| e.to_string())?.port();
        let stop = Arc::new(AtomicBool::new(false));
        let log: Log = Arc::new(Mutex::new(VecDeque::new()));
        let active = Arc::new(AtomicUsize::new(0));
        let id = Arc::new(id);
        let (s2, l2, a2) = (stop.clone(), log.clone(), active.clone());
        let handle = std::thread::spawn(move || {
            while !s2.load(Ordering::Relaxed) {
                match listener.accept() {
                    Ok((tcp, from)) => {
                        if a2.fetch_add(1, Ordering::SeqCst) >= limits.max_conns {
                            a2.fetch_sub(1, Ordering::SeqCst);
                            drop(tcp);
                            push_log(
                                &l2,
                                limits.log_cap,
                                format!(
                                    "[접속 받음 {from}] 거절: 동시 접속 상한 {}개 초과",
                                    limits.max_conns
                                ),
                            );
                            continue;
                        }
                        let (id, l3, a3, s3) = (id.clone(), l2.clone(), a2.clone(), s2.clone());
                        let spawned = std::thread::Builder::new().spawn(move || {
                            let deadline = Instant::now() + limits.conn_timeout;
                            let line = match serve_conn(tcp, &id, pin, deadline, &s3) {
                                Ok(x) => format!("[접속 받음 {from}] {x}"),
                                Err(e) => format!("[접속 받음 {from}] 실패: {e}"),
                            };
                            push_log(&l3, limits.log_cap, line);
                            a3.fetch_sub(1, Ordering::SeqCst);
                        });
                        if spawned.is_err() {
                            a2.fetch_sub(1, Ordering::SeqCst);
                            push_log(
                                &l2,
                                limits.log_cap,
                                format!("[접속 받음 {from}] 거절: 스레드 생성 실패"),
                            );
                        }
                    }
                    Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                        std::thread::sleep(Duration::from_millis(50));
                    }
                    Err(_) => std::thread::sleep(Duration::from_millis(300)),
                }
            }
        });
        Ok(Self {
            stop,
            log,
            active,
            accept: Mutex::new(Some(handle)),
            port,
        })
    }

    pub fn log(&self) -> Vec<String> {
        self.log
            .lock()
            .map(|g| g.iter().cloned().collect())
            .unwrap_or_default()
    }

    /// 지금 처리 중인 접속 수.
    pub fn active_connections(&self) -> usize {
        self.active.load(Ordering::SeqCst)
    }

    /// 서버를 멈춘다: 새 접속을 받지 않고 포트를 닫고, 처리 중이던 접속이 끝나기를 잠깐(최대 2초) 기다린다.
    /// 이 함수가 돌아오면 같은 포트를 다시 열 수 있다.
    pub fn stop(&self) {
        self.stop.store(true, Ordering::Relaxed);
        if let Some(h) = self.accept.lock().ok().and_then(|mut g| g.take()) {
            let _ = h.join();
        }
        let end = Instant::now() + Duration::from_secs(2);
        while self.active.load(Ordering::SeqCst) > 0 && Instant::now() < end {
            std::thread::sleep(Duration::from_millis(20));
        }
    }
}

impl Drop for PeerServer {
    fn drop(&mut self) {
        self.stop();
    }
}

/// 폰(또는 다른 기기) 시험 서버에 접속한다. `pin`은 서버의 지문이며 다르면 거부한다.
pub fn connect(id: &Identity, addr: SocketAddr, pin: [u8; 32]) -> Result<String, String> {
    connect_inner(id, addr, Some(pin))
}

/// 시험 전용: `pin`이 None이면 서버 지문을 확인하지 않는다(feature `open-pin-test`).
#[cfg(feature = "open-pin-test")]
pub fn connect_opt(
    id: &Identity,
    addr: SocketAddr,
    pin: Option<[u8; 32]>,
) -> Result<String, String> {
    connect_inner(id, addr, pin)
}

fn connect_inner(id: &Identity, addr: SocketAddr, pin: Option<[u8; 32]>) -> Result<String, String> {
    let tcp = TcpStream::connect_timeout(&addr, Duration::from_secs(5))
        .map_err(|e| format!("연결 실패: {e}"))?;
    tcp.set_read_timeout(Some(Duration::from_secs(10))).ok();
    tcp.set_write_timeout(Some(Duration::from_secs(10))).ok();
    let cfg = client_config_inner(id, pin, &[&rustls::version::TLS13], vec![ALPN_LB.to_vec()])?;
    let name =
        rustls::pki_types::ServerName::try_from("linkbridge.local").map_err(|e| e.to_string())?;
    let conn = ClientConnection::new(cfg, name).map_err(|e| e.to_string())?;
    let mut tls = StreamOwned::new(conn, tcp);
    while tls.conn.is_handshaking() {
        tls.conn
            .complete_io(&mut tls.sock)
            .map_err(|e| format!("핸드셰이크 실패: {e}"))?;
    }
    if tls.conn.alpn_protocol() != Some(ALPN_LB) {
        return Err("ALPN lb/1 협상 안 됨, 데이터 교환 전에 중단".into());
    }
    let fp = peer_fp(tls.conn.peer_certificates())?;
    let mut ex = [0u8; 32];
    tls.conn
        .export_keying_material(&mut ex, EXPORTER_LABEL, None)
        .map_err(|e| format!("exporter 실패: {e}"))?;
    tls.write_all(format!("{HELLO}\n").as_bytes())
        .map_err(|e| e.to_string())?;
    tls.flush().map_err(|e| e.to_string())?;
    let reply = read_line_with(&mut tls, |_| Ok(()))
        .map_err(|e| format!("서버 응답 없음(상대가 거부했을 수 있음): {e}"))?;
    if !reply.starts_with("OK") {
        return Err("예상과 다른 응답".into());
    }
    Ok(format!(
        "성공: TLSv1.3, ALPN=lb/1, 상대 지문 {}..., exporter 해시 앞4바이트={} (서버가 본 내 지문 앞8자: {})",
        &fp[..8],
        exporter_tag(ex),
        reply.trim_start_matches("OK").trim()
    ))
}
