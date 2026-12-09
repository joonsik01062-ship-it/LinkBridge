//! 지문 고정 mTLS: TLS 1.3 전용, ALPN `lb/1`. 인증서 체인/이름은 보지 않고 SPKI 지문만 본다.
use crate::{
    cert::{spki_of_cert, Identity},
    ALPN_LB, ALPN_PAIR,
};
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::crypto::{ring, CryptoProvider, WebPkiSupportedAlgorithms};
use rustls::pki_types::{CertificateDer, ServerName, UnixTime};
use rustls::server::danger::{ClientCertVerified, ClientCertVerifier};
use rustls::{
    ClientConfig, ClientConnection, DigitallySignedStruct, DistinguishedName, Error, ServerConfig,
    ServerConnection, SignatureScheme, StreamOwned,
};
use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::Arc;

#[allow(deprecated)] // 구형 키교환 그룹만 쓰는 provider(Android 상호운용·PQ 미사용 결정)
fn provider() -> Arc<CryptoProvider> {
    Arc::new(ring::default_provider())
}

/// 다른 모듈(인터넷 중계 HTTP 클라이언트)이 같은 ring 공급자를 쓰게 한다.
pub fn ring_provider() -> CryptoProvider {
    #[allow(deprecated)]
    ring::default_provider()
}

fn check_pin(end_entity: &CertificateDer<'_>, pin: &Option<[u8; 32]>) -> Result<(), Error> {
    let Some(pin) = pin else {
        // 지문을 지정하지 않으면 인증서가 올바른 P-256 키인지만 보고 통과(시험 전용, 상대 지문은 로그로 확인).
        return spki_of_cert(end_entity)
            .map(|_| ())
            .map_err(|e| Error::General(format!("cert parse: {e}")));
    };
    let spki = spki_of_cert(end_entity).map_err(|e| Error::General(format!("cert parse: {e}")))?;
    let fp = lb_core::pairing::fingerprint(&spki);
    // 상수 시간 비교까지는 불필요(공개값)이나 단순 비교로 충분.
    if &fp == pin {
        Ok(())
    } else {
        // 알림 종류가 "알 수 없는 인증 기관"(unknown_ca)이 되도록 인증서 오류로 돌려준다:
        // 상대가 우리를 지웠을 때 받는 쪽이 이 알림으로 "해제됨"을 알아볼 수 있다(규격 4.7-5).
        Err(Error::InvalidCertificate(
            rustls::CertificateError::UnknownIssuer,
        ))
    }
}

#[derive(Debug)]
struct PinVerifier {
    pin: Option<[u8; 32]>,
    algs: WebPkiSupportedAlgorithms,
}

impl ServerCertVerifier for PinVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, Error> {
        check_pin(end_entity, &self.pin)?;
        Ok(ServerCertVerified::assertion())
    }
    fn verify_tls12_signature(
        &self,
        _m: &[u8],
        _c: &CertificateDer<'_>,
        _d: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
        Err(Error::General("TLS 1.2 not allowed".into()))
    }
    fn verify_tls13_signature(
        &self,
        m: &[u8],
        c: &CertificateDer<'_>,
        d: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
        rustls::crypto::verify_tls13_signature(m, c, d, &self.algs)
    }
    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.algs.supported_schemes()
    }
}

#[derive(Debug)]
struct PinClientVerifier {
    pin: Option<[u8; 32]>,
    algs: WebPkiSupportedAlgorithms,
}

impl ClientCertVerifier for PinClientVerifier {
    fn root_hint_subjects(&self) -> &[DistinguishedName] {
        &[]
    }
    fn verify_client_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _i: &[CertificateDer<'_>],
        _now: UnixTime,
    ) -> Result<ClientCertVerified, Error> {
        check_pin(end_entity, &self.pin)?;
        Ok(ClientCertVerified::assertion())
    }
    fn verify_tls12_signature(
        &self,
        _m: &[u8],
        _c: &CertificateDer<'_>,
        _d: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
        Err(Error::General("TLS 1.2 not allowed".into()))
    }
    fn verify_tls13_signature(
        &self,
        m: &[u8],
        c: &CertificateDer<'_>,
        d: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
        rustls::crypto::verify_tls13_signature(m, c, d, &self.algs)
    }
    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.algs.supported_schemes()
    }
    fn client_auth_mandatory(&self) -> bool {
        true
    }
}

/// `pinned_client_fp`: 접속을 허용할 상대(클라이언트) 지문.
pub fn server_config(
    id: &Identity,
    pinned_client_fp: [u8; 32],
) -> Result<Arc<ServerConfig>, String> {
    server_config_inner(id, Some(pinned_client_fp))
}

/// `None`이면 어떤 클라이언트 지문이든 받는다(폰 연결 시험 전용, feature `open-pin-test`).
#[cfg(feature = "open-pin-test")]
pub fn server_config_opt(
    id: &Identity,
    pinned_client_fp: Option<[u8; 32]>,
) -> Result<Arc<ServerConfig>, String> {
    server_config_inner(id, pinned_client_fp)
}

pub(crate) fn server_config_inner(
    id: &Identity,
    pinned_client_fp: Option<[u8; 32]>,
) -> Result<Arc<ServerConfig>, String> {
    build_server_config(id, pinned_client_fp, ALPN_LB)
}

/// 페어링 연결(ALPN `lb-pair/1`)용 서버 설정(규격 4.5). 이 ALPN에서는 상대(새 기기) 지문을
/// **미리 고정하지 않는다**(코드 증거 + SAS로 확인, 4.3). 그래서 클라이언트 인증서는 필수이고 P-256
/// 키인지만 보며, ALPN은 `lb-pair/1` 하나뿐이라 이 설정으로는 `lb/1` 연결이 성립하지 않는다.
/// 세션 재개·티켓은 끈다(매 연결마다 클라이언트 인증서와 exporter가 새로 정해지도록).
pub(crate) fn pair_server_config(id: &Identity) -> Result<Arc<ServerConfig>, String> {
    let mut c = Arc::try_unwrap(build_server_config(id, None, ALPN_PAIR)?)
        .map_err(|_| "내부 오류: 설정 공유".to_string())?;
    c.send_tls13_tickets = 0;
    c.session_storage = Arc::new(rustls::server::NoServerSessionStorage {});
    Ok(Arc::new(c))
}

/// 상대 지문이 "허용 목록"(등록된 기기 등)에 있는지를 그때그때 묻는 클라이언트 인증서 검사(규격 1.4·4.5).
/// 목록에 없는 지문은 핸드셰이크 단계에서 끊긴다(그 뒤 프레임을 읽지 않는다).
pub(crate) type AllowFn = Arc<dyn Fn(&[u8; 32]) -> bool + Send + Sync>;

struct AllowClientVerifier {
    allow: AllowFn,
    algs: WebPkiSupportedAlgorithms,
}

impl std::fmt::Debug for AllowClientVerifier {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("AllowClientVerifier")
    }
}

impl ClientCertVerifier for AllowClientVerifier {
    fn root_hint_subjects(&self) -> &[DistinguishedName] {
        &[]
    }
    fn verify_client_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _i: &[CertificateDer<'_>],
        _now: UnixTime,
    ) -> Result<ClientCertVerified, Error> {
        let spki =
            spki_of_cert(end_entity).map_err(|e| Error::General(format!("cert parse: {e}")))?;
        let fp = lb_core::pairing::fingerprint(&spki);
        if (self.allow)(&fp) {
            Ok(ClientCertVerified::assertion())
        } else {
            // 등록되지 않은(지운) 지문: TLS 알림 unknown_ca로 끊는다(규격 4.7-5, 11.1).
            Err(Error::InvalidCertificate(
                rustls::CertificateError::UnknownIssuer,
            ))
        }
    }
    fn verify_tls12_signature(
        &self,
        _m: &[u8],
        _c: &CertificateDer<'_>,
        _d: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
        Err(Error::General("TLS 1.2 not allowed".into()))
    }
    fn verify_tls13_signature(
        &self,
        m: &[u8],
        c: &CertificateDer<'_>,
        d: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
        rustls::crypto::verify_tls13_signature(m, c, d, &self.algs)
    }
    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.algs.supported_schemes()
    }
    fn client_auth_mandatory(&self) -> bool {
        true
    }
}

/// 평상시 연결(ALPN `lb/1`) 서버 설정: 클라이언트 지문이 `allow`를 통과해야 한다. 세션 재개·티켓은 끈다
/// (해제한 기기가 이전 세션으로 검사 없이 다시 들어오지 못하게).
pub(crate) fn lb_server_config(id: &Identity, allow: AllowFn) -> Result<Arc<ServerConfig>, String> {
    let p = provider();
    let v = Arc::new(AllowClientVerifier {
        allow,
        algs: p.signature_verification_algorithms,
    });
    let mut c = ServerConfig::builder_with_provider(p)
        .with_protocol_versions(&[&rustls::version::TLS13])
        .map_err(|e| e.to_string())?
        .with_client_cert_verifier(v)
        .with_single_cert(id.rustls_chain(), id.rustls_key())
        .map_err(|e| e.to_string())?;
    c.alpn_protocols = vec![ALPN_LB.to_vec()];
    c.send_tls13_tickets = 0;
    c.session_storage = Arc::new(rustls::server::NoServerSessionStorage {});
    Ok(Arc::new(c))
}

fn build_server_config(
    id: &Identity,
    pinned_client_fp: Option<[u8; 32]>,
    alpn: &[u8],
) -> Result<Arc<ServerConfig>, String> {
    let p = provider();
    let v = Arc::new(PinClientVerifier {
        pin: pinned_client_fp,
        algs: p.signature_verification_algorithms,
    });
    let mut c = ServerConfig::builder_with_provider(p)
        .with_protocol_versions(&[&rustls::version::TLS13])
        .map_err(|e| e.to_string())?
        .with_client_cert_verifier(v)
        .with_single_cert(id.rustls_chain(), id.rustls_key())
        .map_err(|e| e.to_string())?;
    c.alpn_protocols = vec![alpn.to_vec()];
    Ok(Arc::new(c))
}

pub fn client_config(
    id: &Identity,
    pinned_server_fp: [u8; 32],
) -> Result<Arc<ClientConfig>, String> {
    client_config_versions(
        id,
        pinned_server_fp,
        &[&rustls::version::TLS13],
        vec![ALPN_LB.to_vec()],
    )
}

/// 시험용: 버전·ALPN을 바꿔 서버가 거부하는지 확인.
pub fn client_config_versions(
    id: &Identity,
    pinned_server_fp: [u8; 32],
    versions: &[&'static rustls::SupportedProtocolVersion],
    alpn: Vec<Vec<u8>>,
) -> Result<Arc<ClientConfig>, String> {
    client_config_inner(id, Some(pinned_server_fp), versions, alpn)
}

/// `None`이면 어떤 서버 지문이든 받는다(폰 연결 시험 전용, feature `open-pin-test`).
#[cfg(feature = "open-pin-test")]
pub fn client_config_opt(
    id: &Identity,
    pinned_server_fp: Option<[u8; 32]>,
    versions: &[&'static rustls::SupportedProtocolVersion],
    alpn: Vec<Vec<u8>>,
) -> Result<Arc<ClientConfig>, String> {
    client_config_inner(id, pinned_server_fp, versions, alpn)
}

pub(crate) fn client_config_inner(
    id: &Identity,
    pinned_server_fp: Option<[u8; 32]>,
    versions: &[&'static rustls::SupportedProtocolVersion],
    alpn: Vec<Vec<u8>>,
) -> Result<Arc<ClientConfig>, String> {
    let p = provider();
    let v = Arc::new(PinVerifier {
        pin: pinned_server_fp,
        algs: p.signature_verification_algorithms,
    });
    let mut c = ClientConfig::builder_with_provider(p)
        .with_protocol_versions(versions)
        .map_err(|e| e.to_string())?
        .dangerous()
        .with_custom_certificate_verifier(v)
        .with_client_auth_cert(id.rustls_chain(), id.rustls_key())
        .map_err(|e| e.to_string())?;
    c.alpn_protocols = alpn;
    Ok(Arc::new(c))
}

/// 서버 1회 수락: 핸드셰이크 후 한 줄을 읽어 "echo:<줄>"로 답한다.
/// 반환: 접속한 상대 지문(성공 시) 또는 오류 문구.
pub fn serve_once(listener: TcpListener, cfg: Arc<ServerConfig>) -> Result<String, String> {
    let (tcp, _) = listener.accept().map_err(|e| e.to_string())?;
    tcp.set_read_timeout(Some(std::time::Duration::from_secs(5)))
        .ok();
    let conn = ServerConnection::new(cfg).map_err(|e| e.to_string())?;
    let mut tls = StreamOwned::new(conn, tcp);
    // 핸드셰이크를 먼저 끝내고 ALPN 합의를 확인한 뒤에야 데이터를 읽는다(합의 안 된 연결은 1바이트도 안 읽음).
    while tls.conn.is_handshaking() {
        tls.conn
            .complete_io(&mut tls.sock)
            .map_err(|e| e.to_string())?;
    }
    if tls.conn.alpn_protocol() != Some(ALPN_LB) {
        return Err("ALPN not lb/1".into());
    }
    let mut buf = [0u8; 256];
    let n = tls.read(&mut buf).map_err(|e| e.to_string())?;
    let peer = tls
        .conn
        .peer_certificates()
        .and_then(|c| c.first())
        .and_then(|c| spki_of_cert(c).ok())
        .map(|s| lb_core::pairing::fingerprint_hex(&s))
        .ok_or("no peer cert")?;
    let msg = String::from_utf8_lossy(&buf[..n]).to_string();
    tls.write_all(format!("echo:{msg}").as_bytes())
        .map_err(|e| e.to_string())?;
    tls.flush().ok();
    tls.conn.send_close_notify();
    tls.flush().ok();
    Ok(peer)
}

/// 클라이언트: 접속해 문자열 전송, 서버 응답 반환.
pub fn client_call(
    addr: std::net::SocketAddr,
    cfg: Arc<ClientConfig>,
    msg: &str,
) -> Result<String, String> {
    let tcp = TcpStream::connect_timeout(&addr, std::time::Duration::from_secs(5))
        .map_err(|e| e.to_string())?;
    tcp.set_read_timeout(Some(std::time::Duration::from_secs(5)))
        .ok();
    let name = ServerName::try_from("linkbridge.local").map_err(|e| e.to_string())?;
    let conn = ClientConnection::new(cfg, name).map_err(|e| e.to_string())?;
    let mut tls = StreamOwned::new(conn, tcp);
    // 서버가 ALPN lb/1에 합의했는지 확인한 뒤에야 데이터를 보낸다.
    while tls.conn.is_handshaking() {
        tls.conn
            .complete_io(&mut tls.sock)
            .map_err(|e| e.to_string())?;
    }
    if tls.conn.alpn_protocol() != Some(ALPN_LB) {
        return Err("ALPN not lb/1".into());
    }
    tls.write_all(msg.as_bytes()).map_err(|e| e.to_string())?;
    tls.flush().map_err(|e| e.to_string())?;
    let mut out = Vec::new();
    let mut buf = [0u8; 256];
    loop {
        match tls.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => out.extend_from_slice(&buf[..n]),
            Err(e) if e.kind() == std::io::ErrorKind::UnexpectedEof => break,
            Err(e) => {
                if out.is_empty() {
                    return Err(e.to_string());
                }
                break;
            }
        }
    }
    if out.is_empty() {
        return Err("no response (connection refused by peer?)".into());
    }
    Ok(String::from_utf8_lossy(&out).to_string())
}

/// 같은 프로세스 로컬호스트 시연. 결과를 한국어 줄 목록으로.
pub fn local_demo() -> Vec<String> {
    let mut log = Vec::new();
    let (a, b) = match (
        Identity::generate("LB-server"),
        Identity::generate("LB-client"),
    ) {
        (Ok(a), Ok(b)) => (a, b),
        _ => return vec!["인증서 생성 실패".into()],
    };
    log.push(format!("서버 지문 {}", a.fingerprint_hex()));
    log.push(format!("클라이언트 지문 {}", b.fingerprint_hex()));
    let cases: [(&str, [u8; 32]); 2] = [
        ("지문 일치", a.fingerprint()),
        ("지문 불일치(임의 값)", [7u8; 32]),
    ];
    for (label, pin) in cases {
        let res = (|| -> Result<String, String> {
            let l = TcpListener::bind("127.0.0.1:0").map_err(|e| e.to_string())?;
            let addr = l.local_addr().map_err(|e| e.to_string())?;
            let scfg = server_config(&a, b.fingerprint())?;
            let h = std::thread::spawn(move || serve_once(l, scfg));
            let r = client_call(addr, client_config(&b, pin)?, "hello");
            let s = h.join().map_err(|_| "thread panic".to_string())?;
            r.map(|x| {
                format!(
                    "{x} (서버가 본 상대: {})",
                    s.unwrap_or_else(|e| format!("오류 {e}"))
                )
            })
        })();
        match res {
            Ok(x) => log.push(format!("[{label}] 성공: {x}")),
            Err(e) => log.push(format!("[{label}] 거부/실패: {e}")),
        }
    }
    log.push("로컬호스트 한정 시험. 방화벽·실제 네트워크는 실기기 미검증".into());
    log
}
