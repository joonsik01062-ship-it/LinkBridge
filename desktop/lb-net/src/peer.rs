//! 폰 연결 시험: 노트북이 서버로 접속을 받거나 폰 서버에 접속한다(같은 Wi-Fi).
//! 시험 프로토콜은 안드로이드 `LbTls`와 같다: 클라이언트가 "LB-TLS-TEST\n"을 보내면 서버가 "OK <상대 지문 앞 8자>\n"로 답한다.
//! 핸드셰이크 직후, 데이터를 주고받기 전에 ALPN `lb/1` 합의를 확인한다. 개인키는 로그에 남기지 않는다.
use crate::{
    cert::{spki_of_cert, Identity},
    tls::{client_config_opt, server_config_opt},
    ALPN_LB,
};
use rustls::{ClientConnection, ServerConnection, StreamOwned};
use sha2::{Digest, Sha256};
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc, Mutex,
};
use std::time::Duration;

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

/// 64자 hex 지문 → 바이트. 빈 문자열이면 None(아무 상대나 허용).
pub fn parse_pin(s: &str) -> Result<Option<[u8; 32]>, String> {
    let s = s.trim().to_ascii_lowercase();
    if s.is_empty() {
        return Ok(None);
    }
    if s.len() != 64 || !s.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err("지문은 hex 64자여야 합니다(비우면 아무 상대나 허용)".into());
    }
    let mut out = [0u8; 32];
    for (i, o) in out.iter_mut().enumerate() {
        *o = u8::from_str_radix(&s[2 * i..2 * i + 2], 16).map_err(|e| e.to_string())?;
    }
    Ok(Some(out))
}

fn read_line<R: Read>(r: &mut R) -> Result<String, String> {
    let mut line = Vec::new();
    let mut b = [0u8; 1];
    while line.len() < 128 {
        match r.read(&mut b) {
            Ok(0) => break,
            Ok(_) if b[0] == b'\n' => return Ok(String::from_utf8_lossy(&line).to_string()),
            Ok(_) => line.push(b[0]),
            Err(e) => return Err(e.to_string()),
        }
    }
    Err("한 줄을 못 읽음".into())
}

fn serve_conn(tcp: TcpStream, id: &Identity, pin: Option<[u8; 32]>) -> Result<String, String> {
    tcp.set_nonblocking(false).ok();
    tcp.set_read_timeout(Some(Duration::from_secs(10))).ok();
    tcp.set_write_timeout(Some(Duration::from_secs(10))).ok();
    let cfg = server_config_opt(id, pin)?;
    let conn = ServerConnection::new(cfg).map_err(|e| e.to_string())?;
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
    let hello = read_line(&mut tls)?;
    if hello != HELLO {
        return Err("예상과 다른 첫 줄".into());
    }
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

/// 접속을 계속 받는 시험 서버. 결과는 [`PeerServer::log`]에 줄로 쌓인다.
pub struct PeerServer {
    stop: Arc<AtomicBool>,
    log: Arc<Mutex<Vec<String>>>,
    pub port: u16,
}

impl PeerServer {
    pub fn start(id: Identity, pin: Option<[u8; 32]>, port: u16) -> Result<Self, String> {
        let listener =
            TcpListener::bind(("0.0.0.0", port)).map_err(|e| format!("포트 열기 실패: {e}"))?;
        listener.set_nonblocking(true).map_err(|e| e.to_string())?;
        let port = listener.local_addr().map_err(|e| e.to_string())?.port();
        let stop = Arc::new(AtomicBool::new(false));
        let log = Arc::new(Mutex::new(Vec::<String>::new()));
        let (s2, l2) = (stop.clone(), log.clone());
        std::thread::spawn(move || {
            while !s2.load(Ordering::Relaxed) {
                match listener.accept() {
                    Ok((tcp, from)) => {
                        let r = serve_conn(tcp, &id, pin);
                        let line = match r {
                            Ok(x) => format!("[접속 받음 {from}] {x}"),
                            Err(e) => format!("[접속 받음 {from}] 실패: {e}"),
                        };
                        if let Ok(mut g) = l2.lock() {
                            g.push(line);
                        }
                    }
                    Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                        std::thread::sleep(Duration::from_millis(100));
                    }
                    Err(_) => std::thread::sleep(Duration::from_millis(300)),
                }
            }
        });
        Ok(Self { stop, log, port })
    }

    pub fn log(&self) -> Vec<String> {
        self.log.lock().map(|g| g.clone()).unwrap_or_default()
    }

    pub fn stop(&self) {
        self.stop.store(true, Ordering::Relaxed);
    }
}

impl Drop for PeerServer {
    fn drop(&mut self) {
        self.stop();
    }
}

/// 폰(또는 다른 기기) 시험 서버에 접속한다. `pin`이 None이면 서버 지문을 확인하지 않는다(시험 전용).
pub fn connect(id: &Identity, addr: SocketAddr, pin: Option<[u8; 32]>) -> Result<String, String> {
    let tcp = TcpStream::connect_timeout(&addr, Duration::from_secs(5))
        .map_err(|e| format!("연결 실패: {e}"))?;
    tcp.set_read_timeout(Some(Duration::from_secs(10))).ok();
    tcp.set_write_timeout(Some(Duration::from_secs(10))).ok();
    let cfg = client_config_opt(id, pin, &[&rustls::version::TLS13], vec![ALPN_LB.to_vec()])?;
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
    let reply =
        read_line(&mut tls).map_err(|e| format!("서버 응답 없음(상대가 거부했을 수 있음): {e}"))?;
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
