//! 기존 기기(노트북) 쪽 페어링 서버: ALPN `lb-pair/1`(규격 4.1~4.5, 4.8).
//!
//! * 페어링 모드의 규칙(120초 코드 사용 시간, 모드 전체 코드 5회, 동시 연결 1개, 코드 1회용, SAS 60초,
//!   기기 8대)은 전부 `lb_core::pair_state::PairingMode`가 강제한다. 이 모듈은 네트워크·저장 연결만 한다.
//! * 상대 서명은 `lb_core::pairing::verify_peer_confirm` 한 곳에서만 검증한다. 검증을 통과한
//!   값(`VerifiedConfirm`)만 상태기계에 넘어가고, 상태기계가 "완료"를 말하기 전에는 아무것도 저장하지 않는다.
//! * 페어링 연결은 PAIR_*/RELAY_KEY/ERROR/BYE 외 어떤 프레임도 처리하지 않는다(1.4 화이트리스트).
//! * 모든 연결은 스레드 하나, 핸드셰이크·헤더·본문·유휴 시간 제한, 프레임 크기 한도(16 KiB)를 가진다.
//!   핸드셰이크 중인 연결은 따로(동시 [`MAX_HANDSHAKING`]개, 같은 IP 1개) 세고, 슬롯을 잡았지만 아직
//!   PAIR_REQUEST를 보내지 않은 연결은 새 연결이 밀어낼 수 있다(규격 4.3의 "동시 1개"는 PAIR_REQUEST를
//!   보낸 진행 중 연결에 대한 것). 슬롯 소유권은 토큰으로 가려 자기 연결만 모드에 "끊김"을 알린다.
//! * **저장 시점**: 양쪽 PAIR_CONFIRM 검증이 끝나도 아직 '대기' 상태이고, 폰이 RELAY_KEY에 `ok:true`로 응답한
//!   **뒤에만** 기기를 확정 저장한다(규격 4.1·4.8). 응답이 없거나 `ok:false`이거나 연결이 끊기면 아무것도
//!   남기지 않고(인터넷 중계 준비 값 포함) 실패로 끝낸다.
//! * 코드·중계 키·개인키는 로그나 상태(UI로 나가는 값)에 넣지 않는다. 코드는 화면에 보여 주려고
//!   [`PairInfo`]에만 한 번 담긴다. 화면에 나가는 오류 문구에는 OS·serde 원문이나 오류 숫자를 싣지 않는다.
use crate::appstore::{default_device_name, AppStore, DeviceRecord, ERR_IDENTITY_BROKEN};
use crate::cert::{spki_of_cert, verify_p256, Identity};
use crate::mdns::{Advertiser, TxtParams};
use crate::tls::pair_server_config;
use crate::ALPN_PAIR;
use base64::{
    engine::general_purpose::{STANDARD, URL_SAFE_NO_PAD},
    Engine,
};
use lb_core::{
    clock::{Clock, SystemClock},
    error::ErrorCode,
    frame::{encode_frame, ConnState, Flags, Header, MsgType},
    message::{
        b64_encode, ErrorMsg, KeyAlg, Message, PairAccept, PairConfirm, PairReveal, Platform,
        RelayKey,
    },
    pair_state::{
        EndReason, PairingMode, Progress, Stage, MAX_CODE_FAILURES, PAIR_MODE_MS, SAS_TIMEOUT_MS,
    },
    pairing::{
        bind_pair_key, commit_nonce_b, compute_sas, confirm_sign_target, encode_code, fingerprint,
        fingerprint_hex, verify_pair_code_proof, verify_peer_confirm, ProofInput, Role,
        SessionBinding, SigVerifier, EXPORTER_LABEL, EXPORTER_LEN,
    },
    util::{uuid_to_bytes, uuid_to_string},
};
use rustls::{ServerConfig, ServerConnection, StreamOwned};
use serde::Serialize;
use std::io::{Read, Write};
use std::net::{IpAddr, SocketAddr, TcpListener, TcpStream};
use std::sync::{
    atomic::{AtomicBool, AtomicU32, AtomicU64, AtomicUsize, Ordering},
    Arc, Mutex,
};
use std::time::{Duration, Instant};

/// 평상시 연결과 같은 포트를 쓰고 싶을 때의 기본 선호 포트(규격 3.1). 사용 중이면 임의 포트.
pub const PREFERRED_PORT: u16 = 47810;
/// 동시에 열어 두는 TCP 연결 상한(진행 중 1개 + 즉시 거절용 몇 개). 넘으면 그냥 끊는다.
const MAX_CONNS: usize = 4;
/// TLS 핸드셰이크가 끝나지 않은 연결 상한(슬롯과 별도). 같은 IP는 1개만.
pub const MAX_HANDSHAKING: usize = 2;
/// 제어 프레임 읽기 버퍼 상한(인증 전 본문 16 KiB + 헤더 + 여유).
const RBUF_CAP: usize = 34 + 16 * 1024 + 4096;
/// 소켓 읽기·쓰기 대기 조각. 중지 신호·모드 만료·사용자 결정을 이 간격으로 확인한다.
const SLICE: Duration = Duration::from_millis(100);

// ───────────────────────── 시간 제한(규격 1.4 표) ─────────────────────────

/// 인증 전 시간 제한(기본값은 규격 1.4 표). 시험에서만 줄인다.
#[derive(Clone, Copy, Debug)]
pub struct Timing {
    /// TLS 핸드셰이크 완료 제한.
    pub handshake: Duration,
    /// 첫 바이트가 온 뒤 헤더 34바이트를 다 받는 제한.
    pub header: Duration,
    /// 헤더를 받은 뒤 본문을 다 받는 제한.
    pub body: Duration,
    /// PAIR_REQUEST(첫 프레임)가 올 때까지의 유휴. 규격 1.4 표의 30초보다 짧게 5초로 둬서, 연결만 열고
    /// 가만히 있는 기기가 슬롯을 오래 잡지 못하게 한다.
    pub first_request: Duration,
    /// 첫 프레임 뒤 프레임 없이 유휴(사람이 기다리는 SAS 단계는 제외).
    pub idle: Duration,
    /// RELAY_KEY 응답을 기다리는 제한.
    pub ack: Duration,
    /// 한 번 쓰기 제한.
    pub write: Duration,
}

impl Default for Timing {
    fn default() -> Self {
        Timing {
            handshake: Duration::from_secs(10),
            header: Duration::from_secs(5),
            body: Duration::from_secs(10),
            first_request: Duration::from_secs(5),
            idle: Duration::from_secs(30),
            ack: Duration::from_secs(10),
            write: Duration::from_secs(5),
        }
    }
}

// ───────────────────────── 옵션·정보·상태 ─────────────────────────

#[derive(Clone, Debug)]
pub struct PairOptions {
    /// 0이면 [`PREFERRED_PORT`]를 먼저 시도하고 안 되면 임의 포트. 0이 아니면 그 포트만.
    pub port: u16,
    /// 모드 동안 mDNS `m=pairing`을 광고할지.
    pub advertise_mdns: bool,
    /// 화면·QR에 쓸 이 노트북 주소. 없으면 자동 감지.
    pub host: Option<IpAddr>,
    pub timing: Timing,
    /// 시험 전용: 루프백(127.0.0.1)에서 온 연결도 받는다. 제품(Tauri 앱)은 설정하지 않는다.
    #[cfg(any(test, feature = "open-pin-test"))]
    pub allow_loopback: bool,
}

impl Default for PairOptions {
    fn default() -> Self {
        PairOptions {
            port: 0,
            advertise_mdns: true,
            host: None,
            timing: Timing::default(),
            #[cfg(any(test, feature = "open-pin-test"))]
            allow_loopback: false,
        }
    }
}

/// 모드를 시작할 때 한 번 화면에 줄 정보. **코드가 들어 있으니 로그에 남기지 않는다.**
#[derive(Clone, Serialize)]
pub struct PairInfo {
    /// `XXXX-XXXX-XXXX-XXXX`
    pub code_display: String,
    /// `ip:포트`
    pub addr: String,
    pub host: String,
    pub port: u16,
    pub device_id: String,
    /// 이 노트북 인증서 지문(hex 64자).
    pub fp: String,
    /// 코드를 쓸 수 있는 마지막 시각(에포크 초).
    pub expires_at: u64,
    pub qr_svg: String,
    /// 자동 찾기(mDNS) 광고가 켜졌는지(꺼져도 QR·주소 입력으로 등록할 수 있다).
    pub mdns: bool,
    /// 이미 8대가 등록돼 있는지. 이때는 새 폰은 거절되고 이미 등록한 폰을 다시 등록하는 것만 된다.
    pub at_limit: bool,
}

impl std::fmt::Debug for PairInfo {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("PairInfo")
            .field("addr", &self.addr)
            .finish_non_exhaustive()
    }
}

#[derive(Clone, Debug, Serialize)]
pub struct DeviceView {
    pub device_id: String,
    pub name: String,
    pub platform: String,
    pub fp: String,
    pub key_epoch: u32,
    pub paired_at: u64,
}

impl From<&DeviceRecord> for DeviceView {
    fn from(d: &DeviceRecord) -> Self {
        DeviceView {
            device_id: d.device_id.clone(),
            name: d.name.clone(),
            platform: d.platform.clone(),
            fp: d.fp.clone(),
            key_epoch: d.key_epoch,
            paired_at: d.paired_at,
        }
    }
}

#[derive(Clone, Debug, Serialize)]
pub struct PairResult {
    pub ok: bool,
    pub message: String,
    /// 실패했을 때 규격 오류 코드(화면에는 숫자를 보이지 않는다, 상세용).
    pub code: Option<u16>,
    /// 실패 원인의 내부 설명(시험·진단용). UI로 나가는 JSON에는 싣지 않는다.
    #[serde(skip)]
    pub detail: Option<String>,
    pub device: Option<DeviceView>,
}

/// 화면이 주기적으로 읽는 동적 상태.
#[derive(Clone, Debug, Serialize)]
pub struct PairStatus {
    /// idle / listening / connected / checking / sas / finishing / done / failed
    pub state: &'static str,
    /// 코드를 쓸 수 있는 남은 초(코드를 쓴 뒤에는 0).
    pub mode_remaining_secs: u32,
    pub sas: Option<String>,
    pub sas_remaining_secs: u32,
    /// 지금 [같아요][달라요]를 누를 수 있는지.
    pub can_decide: bool,
    /// 이미 눌렀다면 어느 쪽인지(상대 확인을 기다리는 중).
    pub decided: Option<bool>,
    /// 모드 전체에서 틀린 코드 횟수.
    pub failures: u32,
    pub max_failures: u32,
    pub peer_name: Option<String>,
    /// 연결 하나가 실패했지만 모드는 계속될 때의 안내.
    pub notice: Option<String>,
    /// 다른 기기가 접속을 시도해 거절(이미 진행 중)되거나 아직 요청 안 한 연결을 밀어낸 횟수.
    pub other_attempts: u32,
    pub result: Option<PairResult>,
}

// ───────────────────────── 보조 ─────────────────────────

/// 주입 가능한 시계를 `PairingMode`에 넘기는 포장.
#[derive(Clone)]
struct SharedClock(Arc<dyn Clock + Send + Sync>);

impl Clock for SharedClock {
    fn now_ms(&self) -> u64 {
        self.0.now_ms()
    }
}

/// 단조 시계: 시스템 시각을 바꾸거나 시각 동기화가 일어나도 뒤로 가거나 건너뛰지 않는다.
/// 페어링 모드의 120초·SAS 60초는 이 시계로 센다(화면·QR의 만료 시각처럼 사람에게 보이는 시각만 벽시계).
pub struct MonotonicClock {
    origin: Instant,
}

impl MonotonicClock {
    pub fn new() -> Self {
        MonotonicClock {
            origin: Instant::now(),
        }
    }
}

impl Default for MonotonicClock {
    fn default() -> Self {
        Self::new()
    }
}

impl Clock for MonotonicClock {
    fn now_ms(&self) -> u64 {
        self.origin.elapsed().as_millis() as u64
    }
}

/// 페어링 연결로 받아도 되는 주소인지(규격 4.3): 10/8, 172.16/12, 192.168/16, 169.254/16,
/// IPv6 ULA(fc00::/7)·링크로컬(fe80::/10). IPv4-매핑 IPv6는 IPv4로 본다.
pub fn is_private_addr(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(a) => a.is_private() || a.is_link_local(),
        IpAddr::V6(a) => {
            if let Some(m) = a.to_ipv4_mapped() {
                return is_private_addr(IpAddr::V4(m));
            }
            let s = a.segments()[0];
            (s & 0xfe00) == 0xfc00 || (s & 0xffc0) == 0xfe80
        }
    }
}

/// 이 노트북의 LAN 주소. OS가 경로로 고른 출발 주소(패킷은 보내지 않는다)를 보되, 그 주소가 VPN·도커 같은
/// 가상 인터페이스에 있으면 버리고 Wi-Fi/이더넷의 사설 IPv4를 고른다([`crate::netsel::pick_lan_ip`]).
pub fn detect_local_ip() -> Option<IpAddr> {
    let route = std::net::UdpSocket::bind("0.0.0.0:0")
        .and_then(|s| s.connect("192.0.2.1:9").map(|_| s))
        .and_then(|s| s.local_addr())
        .ok()
        .map(|a| a.ip())
        .filter(|ip| is_private_addr(*ip));
    crate::netsel::pick_lan_ip(&crate::netsel::list_ifaces(), route)
}

struct RingVerifier;

impl SigVerifier for RingVerifier {
    fn verify_p256_sha256(&self, spki_der: &[u8], message: &[u8], sig_rs: &[u8; 64]) -> bool {
        verify_p256(spki_der, message, sig_rs)
    }
}

fn rand_bytes<const N: usize>() -> Result<[u8; N], String> {
    let mut b = [0u8; N];
    getrandom::getrandom(&mut b)
        .map_err(|_| "이 컴퓨터에서 무작위 값을 만들지 못했어요.".to_string())?;
    Ok(b)
}

fn is_timeout(e: &std::io::Error) -> bool {
    matches!(
        e.kind(),
        std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut
    )
}

/// 이름에서 지울 문자: 제어 문자(Cc), 방향 제어(U+202A~202E, 2066~2069), 제로폭(200B~200F, FEFF),
/// 줄·문단 구분(2028, 2029). 화면에서 글자 순서를 뒤집거나 보이지 않는 글자로 속이는 것을 막는다.
fn is_hidden_name_char(c: char) -> bool {
    c.is_control()
        || matches!(
            c,
            '\u{202A}'..='\u{202E}'
                | '\u{2066}'..='\u{2069}'
                | '\u{200B}'..='\u{200F}'
                | '\u{FEFF}'
                | '\u{2028}'
                | '\u{2029}'
        )
}

/// 새 기기가 보낸 이름 정리: 위 숨은 문자 제거, 앞뒤 공백 제거, 64바이트 이내(문자 경계에서 자름).
pub fn clean_peer_name(s: &str) -> String {
    let t: String = s.chars().filter(|c| !is_hidden_name_char(*c)).collect();
    let t = t.trim();
    let mut end = t.len().min(64);
    while !t.is_char_boundary(end) {
        end -= 1;
    }
    let t = t[..end].trim();
    if t.is_empty() {
        "이름 없는 기기".into()
    } else {
        t.to_string()
    }
}

/// QR 안에 넣는 페어링 정보(규격 4.3): JSON을 Base64url(패딩 없음)로 인코딩한다.
pub fn qr_payload(
    device_id: &str,
    fp_hex: &str,
    host: &str,
    port: u16,
    code: &str,
    exp_secs: u64,
) -> String {
    let v = serde_json::json!({
        "lb": 1,
        "id": device_id,
        "fp": fp_hex,
        "host": host,
        "port": port,
        "code": code,
        "exp": exp_secs,
    });
    URL_SAFE_NO_PAD.encode(v.to_string())
}

fn qr_svg(payload: &str) -> Result<String, String> {
    let qr = qrcode::QrCode::new(payload.as_bytes())
        .map_err(|_| "QR 그림을 만들지 못했어요.".to_string())?;
    let svg = qr
        .render::<qrcode::render::svg::Color<'_>>()
        .min_dimensions(240, 240)
        .quiet_zone(true)
        .dark_color(qrcode::render::svg::Color("#000000"))
        .light_color(qrcode::render::svg::Color("#ffffff"))
        .build();
    // XML 선언은 HTML 안에 끼워 넣을 때 필요 없다.
    Ok(svg
        .find("<svg")
        .map(|i| svg[i..].to_string())
        .unwrap_or(svg))
}

fn notice_for(code: ErrorCode, failures: u32) -> Option<String> {
    Some(match code {
        ErrorCode::PairCodeInvalid => format!(
            "코드가 맞지 않았어요 ({failures}/{MAX_CODE_FAILURES}번 틀림). 폰에서 코드를 다시 확인해 주세요. 다른 기기가 틀린 코드를 보냈을 수도 있어요."
        ),
        ErrorCode::AuthFailed => {
            "폰의 보안 정보가 맞지 않아 연결을 거부했어요. 처음부터 다시 시도해 주세요.".into()
        }
        ErrorCode::Timeout => "폰이 너무 느려서 연결을 끊었어요. Wi-Fi를 확인해 주세요.".into(),
        ErrorCode::Malformed
        | ErrorCode::MissingField
        | ErrorCode::BadMagic
        | ErrorCode::FrameTooLarge
        | ErrorCode::PreAuthType
        | ErrorCode::RequestIdReused => {
            "폰 앱과 통신 형식이 맞지 않아 연결을 끊었어요. 두 앱이 모두 최신인지 확인해 주세요."
                .into()
        }
        // 이미 연결 중이라 거절한 다른 기기, 모드 종료 경합 등은 화면에 띄우지 않는다.
        _ => return None,
    })
}

/// 종료 사유에 대응하는 규격 오류 코드(상세용).
fn reason_code(r: EndReason) -> Option<ErrorCode> {
    match r {
        EndReason::CodeAttemptsExceeded => Some(ErrorCode::PairCodeInvalid),
        EndReason::Expired | EndReason::SasTimeout => Some(ErrorCode::PairTimeout),
        EndReason::SasMismatch => Some(ErrorCode::PairSasMismatch),
        EndReason::UserRejected => Some(ErrorCode::PairRejected),
        EndReason::DeviceLimit => Some(ErrorCode::DeviceLimit),
        EndReason::AuthFailed => Some(ErrorCode::AuthFailed),
        EndReason::Completed | EndReason::UserCancelled | EndReason::ConnectionLost => None,
    }
}

fn end_message(reason: EndReason) -> &'static str {
    match reason {
        EndReason::Completed => "등록이 끝났어요.",
        EndReason::UserCancelled => "취소했어요.",
        EndReason::CodeAttemptsExceeded => {
            "코드가 5번 틀려서 안전을 위해 멈췄어요. 다른 기기가 틀린 코드를 보냈을 수도 있어요. [다시 등록하기]로 새 코드를 만들어 주세요."
        }
        EndReason::Expired => {
            "시간(2분)이 지나서 끝났어요. [다시 등록하기]를 눌러 새 코드로 다시 해 주세요."
        }
        EndReason::SasMismatch => {
            "숫자가 달라서 취소했어요. 주변에 낯선 기기가 없는지 확인하고 처음부터 다시 해 주세요."
        }
        EndReason::UserRejected => "연결을 거절해서 끝났어요.",
        EndReason::SasTimeout => {
            "1분 안에 숫자를 확인하지 못해서 끝났어요. [다시 등록하기]로 새 코드를 만들어 주세요."
        }
        EndReason::DeviceLimit => {
            "기기는 8대까지 등록할 수 있어요. 새 폰을 등록하려면 안 쓰는 기기를 삭제한 뒤 [다시 등록하기]를 눌러 주세요. 이미 등록한 폰을 다시 등록하는 것은 8대여도 돼요."
        }
        EndReason::ConnectionLost => "폰과 연결이 끊겨서 멈췄어요. [다시 등록하기]로 새 코드를 만들어 주세요.",
        EndReason::AuthFailed => "상대 기기를 확인하지 못해서 취소했어요. 처음부터 다시 해 주세요.",
    }
}

// ───────────────────────── 연결 ─────────────────────────

/// 연결 처리가 끝난 이유.
#[derive(Debug)]
enum End {
    /// 우리가 상대에게 ERROR를 보내고 끝낸다.
    Proto(ErrorCode),
    /// 상대가 보낸 오류·거절, 또는 우리 사용자의 "달라요": ERROR를 보내지 않고 끝낸다.
    Quiet(ErrorCode),
    /// 연결이 끊김(상대가 닫음, 입출력 오류).
    Io,
    /// 중지·취소.
    Stopped,
    /// 아직 PAIR_REQUEST를 보내지 않았는데 새 연결이 슬롯을 가져갔다.
    Evicted,
}

impl End {
    fn code(&self) -> Option<ErrorCode> {
        match self {
            End::Proto(c) | End::Quiet(c) => Some(*c),
            _ => None,
        }
    }
}

struct Conn {
    tls: StreamOwned<ServerConnection, TcpStream>,
    rbuf: Vec<u8>,
    /// 현재 프레임의 첫 바이트가 온 시각.
    frame_start: Option<Instant>,
    /// 헤더를 다 읽은 시각(본문 제한 시작).
    hdr_at: Option<Instant>,
    last_rid: Option<u64>,
    /// PAIR_REQUEST로 알게 된 새 기기 ID(이후 프레임의 sender_id가 같아야 한다).
    peer_id: Option<[u8; 16]>,
    peer_spki: Vec<u8>,
    exporter: [u8; EXPORTER_LEN],
    /// 이 연결이 가진 슬롯 토큰(0이면 없음). 모드에 "끊김"을 알릴 수 있는 것은 소유자뿐이다.
    token: u64,
}

/// 페어링 슬롯: 한 번에 한 연결만 가진다.
#[derive(Default)]
struct Slot {
    token: u64,
    /// PAIR_REQUEST를 보냈는지(보냈다면 "진행 중"이라 밀어낼 수 없다).
    requested: bool,
}

struct UiState {
    sas: Option<String>,
    sas_since: u64,
    finishing: bool,
    decided: Option<bool>,
    peer_name: Option<String>,
    notice: Option<String>,
    last_error: Option<ErrorCode>,
    result: Option<PairResult>,
}

struct Shared {
    mode: Mutex<PairingMode<SharedClock>>,
    clock: SharedClock,
    started_ms: u64,
    /// 정규화된 코드(16자). 비밀: 로그·상태에 넣지 않는다.
    code: String,
    id: Arc<Identity>,
    my_id: [u8; 16],
    my_id_str: String,
    my_name: String,
    my_platform: Platform,
    store: Arc<AppStore>,
    ids: crate::appstore::RequestIds,
    timing: Timing,
    tls_cfg: Arc<ServerConfig>,
    #[cfg(any(test, feature = "open-pin-test"))]
    allow_loopback: bool,
    ui: Mutex<UiState>,
    /// 사용자가 누른 결정(처리 전).
    decision: Mutex<Option<bool>>,
    stop: AtomicBool,
    conns: AtomicUsize,
    /// 슬롯(잠금 순서: slot -> mode -> ui).
    slot: Mutex<Slot>,
    /// 현재 슬롯 토큰(잠금 없이 읽는 사본).
    owner: AtomicU64,
    next_token: AtomicU64,
    other_attempts: AtomicU32,
    /// TLS 핸드셰이크 중인 연결의 상대 IP.
    handshaking: Mutex<Vec<IpAddr>>,
    /// 사람에게 보이는 시각(등록 시각)용 벽시계. 모드 시간은 `clock`(단조)으로 센다.
    wall: SharedClock,
}

impl Shared {
    fn slot(&self) -> std::sync::MutexGuard<'_, Slot> {
        self.slot.lock().unwrap_or_else(|e| e.into_inner())
    }

    /// 핸드셰이크 시작 자리를 얻는다: 동시 [`MAX_HANDSHAKING`]개, 같은 IP는 1개.
    fn begin_handshake(&self, ip: IpAddr) -> bool {
        let mut v = self.handshaking.lock().unwrap_or_else(|e| e.into_inner());
        if v.len() >= MAX_HANDSHAKING || v.contains(&ip) {
            return false;
        }
        v.push(ip);
        true
    }

    fn end_handshake(&self, ip: IpAddr) {
        let mut v = self.handshaking.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(i) = v.iter().position(|x| *x == ip) {
            v.swap_remove(i);
        }
    }

    /// 핸드셰이크를 마친 연결이 슬롯을 얻는다. 아직 PAIR_REQUEST를 안 보낸 연결은 밀어낸다.
    fn claim_slot(&self) -> Result<u64, ErrorCode> {
        let mut slot = self.slot();
        let mut m = self.mode();
        let _ = m.poll();
        let evict = m.stage() == Stage::Connected && slot.token != 0 && !slot.requested;
        if evict {
            self.other_attempts.fetch_add(1, Ordering::SeqCst);
        } else if let Err(code) = m.open_connection() {
            if code == ErrorCode::PairBusy {
                self.other_attempts.fetch_add(1, Ordering::SeqCst);
            }
            return Err(code);
        }
        let t = self.next_token.fetch_add(1, Ordering::SeqCst) + 1;
        slot.token = t;
        slot.requested = false;
        self.owner.store(t, Ordering::SeqCst);
        Ok(t)
    }

    /// PAIR_REQUEST를 보냈음을 표시한다. 그 사이 밀려났으면 `Evicted`.
    fn mark_requested(&self, token: u64) -> Result<(), End> {
        let mut slot = self.slot();
        if slot.token != token {
            return Err(End::Evicted);
        }
        slot.requested = true;
        Ok(())
    }

    /// 슬롯을 놓는다. 소유자일 때만 모드에 연결 끊김을 알린다(남의 연결 상태를 건드리지 않는다).
    fn release_slot(&self, token: u64) {
        let mut slot = self.slot();
        if token != 0 && slot.token == token {
            slot.token = 0;
            slot.requested = false;
            self.owner.store(0, Ordering::SeqCst);
            self.mode().on_connection_closed();
        }
    }

    fn mode(&self) -> std::sync::MutexGuard<'_, PairingMode<SharedClock>> {
        self.mode.lock().unwrap_or_else(|e| e.into_inner())
    }
    fn ui(&self) -> std::sync::MutexGuard<'_, UiState> {
        self.ui.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn peer_allowed(&self, ip: IpAddr) -> bool {
        #[cfg(any(test, feature = "open-pin-test"))]
        if self.allow_loopback && ip.is_loopback() {
            return true;
        }
        is_private_addr(ip)
    }

    /// 모드가 살아 있는지 확인한다. 시간 초과면 그 오류, 이미 끝났으면(취소 등) `Stopped`.
    fn mode_alive(&self) -> Result<(), End> {
        if self.stop.load(Ordering::Relaxed) {
            return Err(End::Stopped);
        }
        let mut m = self.mode();
        if let Some(e) = m.poll() {
            return Err(End::Proto(e));
        }
        if matches!(m.stage(), Stage::Ended | Stage::Idle) {
            // 시간 때문에 이미 끝난 모드(접속 수락 루프가 먼저 알아챈 경우 포함)는 2006으로 알린다.
            return Err(match m.end_reason() {
                Some(EndReason::Expired | EndReason::SasTimeout) => {
                    End::Proto(ErrorCode::PairTimeout)
                }
                _ => End::Stopped,
            });
        }
        Ok(())
    }
}

impl Conn {
    /// TLS 핸드셰이크, ALPN·피어 인증서·exporter 확인. 실패하면 모드에는 영향이 없다.
    fn handshake(sh: &Shared, tcp: TcpStream) -> Result<Conn, String> {
        tcp.set_nonblocking(false).map_err(|e| e.to_string())?;
        tcp.set_nodelay(true).ok();
        let conn = ServerConnection::new(sh.tls_cfg.clone()).map_err(|e| e.to_string())?;
        let mut tls = StreamOwned::new(conn, tcp);
        let deadline = Instant::now() + sh.timing.handshake;
        while tls.conn.is_handshaking() {
            if sh.stop.load(Ordering::Relaxed) {
                return Err("중지".into());
            }
            let left = deadline
                .checked_duration_since(Instant::now())
                .filter(|d| !d.is_zero())
                .ok_or("핸드셰이크 시간 초과")?;
            let t = left.min(SLICE);
            tls.sock
                .set_read_timeout(Some(t))
                .map_err(|e| e.to_string())?;
            tls.sock
                .set_write_timeout(Some(t))
                .map_err(|e| e.to_string())?;
            match tls.conn.complete_io(&mut tls.sock) {
                Ok(_) => {}
                Err(e) if is_timeout(&e) => {}
                Err(e) => return Err(format!("핸드셰이크 실패: {e}")),
            }
        }
        Conn::from_handshaken(sh, tls)
    }

    /// 핸드셰이크가 끝난 연결에서 ALPN·피어 인증서·exporter를 확인하고 연결을 만든다.
    /// (같은 포트의 `lb/1` 서버가 ALPN으로 나눠 넘긴 연결도 여기로 온다.)
    fn from_handshaken(
        sh: &Shared,
        tls: StreamOwned<ServerConnection, TcpStream>,
    ) -> Result<Conn, String> {
        if tls.conn.alpn_protocol() != Some(ALPN_PAIR) {
            return Err("ALPN lb-pair/1 아님".into());
        }
        let cert = tls
            .conn
            .peer_certificates()
            .and_then(|c| c.first())
            .ok_or("상대 인증서 없음")?;
        let peer_spki = spki_of_cert(cert)?;
        let mut exporter = [0u8; EXPORTER_LEN];
        tls.conn
            .export_keying_material(&mut exporter, EXPORTER_LABEL.as_bytes(), None)
            .map_err(|e| format!("exporter 실패: {e}"))?;
        tls.sock
            .set_write_timeout(Some(sh.timing.write))
            .map_err(|e| e.to_string())?;
        Ok(Conn {
            tls,
            rbuf: Vec::new(),
            frame_start: None,
            hdr_at: None,
            last_rid: None,
            peer_id: None,
            peer_spki,
            exporter,
            token: 0,
        })
    }

    /// 프레임 하나를 보낸다. 반환: 쓴 request_id.
    fn send(&mut self, sh: &Shared, t: MsgType, flags: Flags, msg: &Message) -> Result<u64, End> {
        let body = msg.encode().map_err(End::Proto)?;
        let rid = sh.ids.next().map_err(|_| End::Proto(ErrorCode::Internal))?;
        let frame = encode_frame(t, flags, sh.my_id, rid, &body).map_err(End::Proto)?;
        self.tls.write_all(&frame).map_err(|_| End::Io)?;
        self.tls.flush().map_err(|_| End::Io)?;
        Ok(rid)
    }

    /// 오류를 알리고(가능하면) 닫는다. 실패는 무시한다.
    fn send_error(&mut self, sh: &Shared, code: ErrorCode, in_reply_to: u64) {
        let m = Message::Error(ErrorMsg::new(code, in_reply_to, code.name()));
        let _ = self.send(sh, MsgType::Error, Flags::control(), &m);
    }

    fn close(&mut self) {
        self.tls.conn.send_close_notify();
        let _ = self.tls.flush();
        let _ = self.tls.sock.shutdown(std::net::Shutdown::Both);
    }

    /// 버퍼에서 프레임 하나를 꺼낸다(헤더 검사는 본문을 읽기 전에, 규격 1.4).
    fn try_extract(&mut self, state: ConnState) -> Result<Option<(Header, Message)>, End> {
        if self.rbuf.is_empty() {
            return Ok(None);
        }
        let h = match Header::decode(&self.rbuf) {
            Ok(h) => h,
            Err(lb_core::frame::FrameError::Incomplete { .. }) => return Ok(None),
            Err(lb_core::frame::FrameError::Protocol(c)) => return Err(End::Proto(c)),
        };
        if self.hdr_at.is_none() {
            self.hdr_at = Some(Instant::now());
        }
        let t = h.validate(state).map_err(End::Proto)?;
        let total = lb_core::frame::HEADER_LEN + h.length as usize;
        if self.rbuf.len() < total {
            return Ok(None);
        }
        let payload: Vec<u8> = self.rbuf[lb_core::frame::HEADER_LEN..total].to_vec();
        self.rbuf.drain(..total);
        self.hdr_at = None;
        self.frame_start = if self.rbuf.is_empty() {
            None
        } else {
            Some(Instant::now())
        };
        if let Some(l) = self.last_rid {
            if h.request_id <= l {
                return Err(End::Proto(ErrorCode::RequestIdReused));
            }
        }
        self.last_rid = Some(h.request_id);
        if let Some(pid) = self.peer_id {
            if h.sender_id != pid {
                return Err(End::Proto(ErrorCode::Malformed));
            }
        }
        let m = Message::decode_frame(t, h.flags, &payload).map_err(End::Proto)?;
        Ok(Some((h, m)))
    }

    /// 한 조각(최대 `SLICE`) 읽어 보고 프레임이 완성됐으면 돌려준다. 프레임 도중의 시간 제한
    /// (헤더 5초, 본문 10초)도 여기서 본다. 유휴 시간은 호출 측이 본다.
    fn poll_frame(
        &mut self,
        sh: &Shared,
        state: ConnState,
    ) -> Result<Option<(Header, Message)>, End> {
        loop {
            if let Some(f) = self.try_extract(state)? {
                return Ok(Some(f));
            }
            let now = Instant::now();
            if let Some(hdr_at) = self.hdr_at {
                if now.duration_since(hdr_at) > sh.timing.body {
                    return Err(End::Proto(ErrorCode::Timeout));
                }
            } else if let Some(fs) = self.frame_start {
                if now.duration_since(fs) > sh.timing.header {
                    return Err(End::Proto(ErrorCode::Timeout));
                }
            }
            self.tls
                .sock
                .set_read_timeout(Some(SLICE))
                .map_err(|_| End::Io)?;
            let mut tmp = [0u8; 2048];
            match self.tls.read(&mut tmp) {
                Ok(0) => return Err(End::Io),
                Ok(n) => {
                    if self.rbuf.is_empty() {
                        self.frame_start = Some(Instant::now());
                    }
                    if self.rbuf.len() + n > RBUF_CAP {
                        return Err(End::Proto(ErrorCode::FrameTooLarge));
                    }
                    self.rbuf.extend_from_slice(&tmp[..n]);
                }
                Err(e) if is_timeout(&e) => return Ok(None),
                Err(_) => return Err(End::Io),
            }
        }
    }

    /// 프레임을 기다린다. `idle` 안에 첫 바이트가 안 오면 `ERR_TIMEOUT`. `watch_mode`면 기다리는
    /// 동안 모드 만료·취소도 확인한다.
    fn read_frame(
        &mut self,
        sh: &Shared,
        state: ConnState,
        idle: Duration,
        watch_mode: bool,
    ) -> Result<(Header, Message), End> {
        let start = Instant::now();
        loop {
            if watch_mode {
                sh.mode_alive()?;
            } else if sh.stop.load(Ordering::Relaxed) {
                return Err(End::Stopped);
            }
            if sh.owner.load(Ordering::SeqCst) != self.token {
                return Err(End::Evicted);
            }
            if let Some(f) = self.poll_frame(sh, state)? {
                return Ok(f);
            }
            if self.frame_start.is_none() && start.elapsed() > idle {
                return Err(End::Proto(ErrorCode::Timeout));
            }
        }
    }
}

/// 예상 밖의 메시지가 왔을 때 끝내는 방식.
fn unexpected(m: &Message) -> End {
    match m {
        Message::Bye(_) => End::Io,
        Message::Error(e) => {
            End::Quiet(ErrorCode::from_code(e.code).unwrap_or(ErrorCode::Internal))
        }
        Message::PairReject(_) => End::Quiet(ErrorCode::PairRejected),
        // 순서가 틀린 PAIR_*, 같은 유형 반복 등.
        _ => End::Proto(ErrorCode::Malformed),
    }
}

/// 양쪽 확인이 끝났지만 아직 **저장하지 않은** 등록 대기분. 폰의 RELAY_KEY 응답(`ok:true`) 뒤에만 저장한다.
struct Pending {
    rec: DeviceRecord,
    relay_key: [u8; 32],
}

/// PAIR_REQUEST부터 양쪽 확인·저장까지.
fn pair_flow(sh: &Shared, c: &mut Conn) -> Result<Pending, End> {
    let idle = sh.timing.idle;
    // 1. PAIR_REQUEST(첫 프레임은 짧은 유휴 제한)
    let (h, msg) = c.read_frame(sh, ConnState::PairingPreAuth, sh.timing.first_request, true)?;
    let Message::PairRequest(req) = msg else {
        return Err(unexpected(&msg));
    };
    let new_id = uuid_to_bytes(&req.device_id).ok_or(End::Proto(ErrorCode::Malformed))?;
    if h.sender_id != new_id || new_id == sh.my_id {
        return Err(End::Proto(ErrorCode::Malformed));
    }
    c.peer_id = Some(new_id);
    let spki_new = req.decode_fields().map_err(End::Proto)?;
    // PAIR 공개키 == 이 연결의 TLS 인증서 공개키(4.2). 다르면 2001, 코드 실패 횟수에는 세지 않는다.
    let bound = bind_pair_key(&spki_new, &c.peer_spki).map_err(End::Proto)?;
    let peer_name = clean_peer_name(&req.name);
    let peer_platform = match req.platform {
        Platform::Android => "android",
        Platform::Macos => "macos",
        Platform::Windows => "windows",
    };
    // 이미 등록된 기기의 다시 등록(교체)은 8대여도 허용한다. 새 기기가 8대째를 넘으면 2008.
    let known = sh
        .store
        .has_device(&uuid_to_string(&new_id))
        .map_err(|_| End::Proto(ErrorCode::Internal))?;
    sh.mark_requested(c.token)?;
    sh.mode()
        .on_pair_request_for(&bound, known)
        .map_err(End::Proto)?;
    sh.ui().peer_name = Some(peer_name.clone());

    // 2. PAIR_ACCEPT(커밋만 싣는다)
    let spki_me = sh.id.spki_der.clone();
    let nonce_b: [u8; 16] = rand_bytes().map_err(|_| End::Proto(ErrorCode::Internal))?;
    let commit_b = commit_nonce_b(&nonce_b, &spki_me);
    let accept = Message::PairAccept(PairAccept {
        device_id: sh.my_id_str.clone(),
        name: sh.my_name.clone(),
        platform: sh.my_platform,
        public_key: STANDARD.encode(&spki_me),
        key_alg: KeyAlg::P256,
        commit_b: b64_encode(&commit_b),
        relay_uid: None,
        ts: None,
    });
    c.send(sh, MsgType::PairAccept, Flags::control(), &accept)?;

    // 3. PAIR_REVEAL(nonce_a + 코드 증거)
    let (_h, msg) = c.read_frame(sh, ConnState::PairingPreAuth, idle, true)?;
    let Message::PairReveal(rv) = msg else {
        return Err(unexpected(&msg));
    };
    let (nonce_a, proof) = rv.decode_from_new().map_err(End::Proto)?;
    let exporter = c.exporter;
    let fp_me = fingerprint(&spki_me);
    let valid = verify_pair_code_proof(
        &sh.code,
        &ProofInput {
            device_id_new: &new_id,
            commit_b: &commit_b,
            nonce_a: &nonce_a,
            spki_new: &spki_new,
            fp_existing: &fp_me,
            tls_exporter: &exporter,
        },
        &proof,
    );
    let binding = SessionBinding {
        spki_new: &spki_new,
        spki_existing: &spki_me,
        nonce_a: &nonce_a,
        nonce_b: &nonce_b,
        device_id_new: &new_id,
        device_id_existing: &sh.my_id,
        tls_exporter: &exporter,
    };
    // SAS는 상태기계가 SAS 단계로 넘어가기 전에 준비해 둔다(화면이 단계만 보고 숫자를 못 읽는 틈이
    // 없도록). 증거가 틀리면 바로 버린다. 화면에는 SAS 단계에서만 나간다.
    {
        let mut ui = sh.ui();
        ui.sas = valid.then(|| compute_sas(&binding).digits());
        ui.sas_since = sh.clock.now_ms();
    }
    {
        let mut m = sh.mode();
        let r = m.on_code_proof(valid);
        let failures = m.code_failures();
        drop(m);
        if let Err(e) = r {
            let mut ui = sh.ui();
            ui.sas = None;
            ui.notice = notice_for(e, failures);
            return Err(End::Proto(e));
        }
    }
    // 코드는 이 시점에 소진됐다. nonce_b를 공개한다.
    c.send(
        sh,
        MsgType::PairReveal,
        Flags::control(),
        &Message::PairReveal(PairReveal::from_existing_device(&nonce_b)),
    )?;
    let my_sig = sh
        .id
        .sign_p256(&confirm_sign_target(Role::Existing, &binding))
        .map_err(|_| End::Proto(ErrorCode::Internal))?;
    sh.ui().notice = None;

    // 4. 사람이 숫자를 비교하는 동안: 사용자 결정과 상대 PAIR_CONFIRM을 함께 기다린다.
    let mut local_sent = false;
    let mut peer_seen = false;
    loop {
        sh.mode_alive()?;
        let dec = if local_sent {
            None
        } else {
            sh.decision.lock().unwrap_or_else(|e| e.into_inner()).take()
        };
        if let Some(same) = dec {
            let r = sh.mode().on_local_sas_decision(same);
            match r {
                Err(ErrorCode::PairSasMismatch) => {
                    // "달라요": sas_ok:false를 보내고 즉시 중단한다(서명 없음).
                    let m = Message::PairConfirm(PairConfirm {
                        sas_ok: false,
                        signature: String::new(),
                    });
                    let _ = c.send(sh, MsgType::PairConfirm, Flags::control(), &m);
                    return Err(End::Quiet(ErrorCode::PairSasMismatch));
                }
                Err(e) => return Err(End::Proto(e)),
                Ok(p) => {
                    let m = Message::PairConfirm(PairConfirm {
                        sas_ok: true,
                        signature: b64_encode(&my_sig),
                    });
                    c.send(sh, MsgType::PairConfirm, Flags::control(), &m)?;
                    local_sent = true;
                    sh.ui().decided = Some(true);
                    if p == Progress::Completed {
                        break;
                    }
                }
            }
        }
        match c.poll_frame(sh, ConnState::PairingPreAuth)? {
            None => {}
            Some((_h, Message::PairConfirm(pc))) => {
                if peer_seen {
                    return Err(End::Proto(ErrorCode::Malformed));
                }
                let verified = verify_peer_confirm(&RingVerifier, Role::New, &binding, &pc);
                let r = sh.mode().on_peer_confirm(verified);
                match r {
                    Err(ErrorCode::PairSasMismatch) => {
                        return Err(End::Quiet(ErrorCode::PairSasMismatch))
                    }
                    Err(e) => return Err(End::Proto(e)),
                    Ok(p) => {
                        peer_seen = true;
                        if p == Progress::Completed {
                            break;
                        }
                    }
                }
            }
            Some((_h, other)) => return Err(unexpected(&other)),
        }
    }

    // 5. 양쪽 확인 완료. 아직 저장하지 않는다: 폰이 RELAY_KEY를 받았다고 응답한 뒤에만 저장한다.
    sh.ui().finishing = true;
    let relay_key: [u8; 32] = rand_bytes().map_err(|_| End::Proto(ErrorCode::Internal))?;
    let device_id = uuid_to_string(&new_id);
    let key_epoch = sh
        .store
        .next_key_epoch(&device_id)
        .map_err(|_| End::Proto(ErrorCode::Internal))?;
    let rec = DeviceRecord {
        device_id,
        name: peer_name,
        platform: peer_platform.into(),
        spki: STANDARD.encode(&spki_new),
        fp: fingerprint_hex(&spki_new),
        key_epoch,
        paired_at: sh.wall.now_ms(),
    };
    Ok(Pending { rec, relay_key })
}

/// RELAY_KEY 응답을 못 받은 이유.
enum AckFail {
    /// 응답 없음·시간 초과·연결 끊김.
    NoAnswer(String),
    /// 폰이 받지 않았다고 응답함(`ok:false`, ERROR 등).
    Refused(String),
    Stopped,
}

/// RELAY_KEY를 보내고 응답을 확인한다(4.8). `ok:true`(in_reply_to 일치)일 때만 `Ok`.
fn deliver_relay_key(sh: &Shared, c: &mut Conn, p: &Pending) -> Result<(), AckFail> {
    let msg = Message::RelayKey(RelayKey {
        key_epoch: p.rec.key_epoch,
        relay_key: b64_encode(&p.relay_key),
    });
    let rid = c
        .send(sh, MsgType::RelayKey, Flags::control(), &msg)
        .map_err(|_| AckFail::NoAnswer("RELAY_KEY를 보내지 못함".into()))?;
    let (_h, reply) = c
        .read_frame(sh, ConnState::PairingConfirmed, sh.timing.ack, false)
        .map_err(|e| match e {
            End::Quiet(c) | End::Proto(c) => {
                AckFail::NoAnswer(format!("응답 대기 중 오류 {}", c.code()))
            }
            End::Io => AckFail::NoAnswer("상대가 응답 없이 연결을 닫음".into()),
            End::Stopped | End::Evicted => AckFail::Stopped,
        })?;
    match reply {
        Message::RelayKeyAck(a) if a.ok && a.in_reply_to == rid => Ok(()),
        Message::RelayKeyAck(a) if a.ok => Err(AckFail::Refused("in_reply_to 불일치".into())),
        Message::RelayKeyAck(_) => Err(AckFail::Refused("ok:false".into())),
        Message::Error(e) => Err(AckFail::Refused(format!("상대 ERROR {}", e.code))),
        _ => Err(AckFail::Refused("예상과 다른 응답".into())),
    }
}

fn fail_result(message: &str, code: Option<ErrorCode>, detail: Option<String>) -> PairResult {
    PairResult {
        ok: false,
        message: message.into(),
        code: code.map(|c| c.code()),
        detail,
        device: None,
    }
}

const MSG_NO_ACK: &str = "폰이 등록의 마지막 단계(인터넷 중계 준비)를 확인해 주지 않아서 등록하지 않았어요. 아무것도 저장하지 않았어요. 폰에 이 노트북이 남아 있으면 폰에서 지운 뒤 [다시 등록하기]를 눌러 주세요.";
const MSG_REFUSED: &str = "폰이 인터넷 중계 준비를 받지 못했다고 알려 와서 등록하지 않았어요. 아무것도 저장하지 않았어요. 폰에 이 노트북이 남아 있으면 폰에서 지운 뒤 [다시 등록하기]를 눌러 주세요.";
const MSG_SAVE_FAILED: &str = "폰은 확인했지만 이 노트북에 등록 정보를 저장하지 못했어요. 폰의 기기 목록에 이 노트북이 남아 있으면 폰에서 지운 뒤 [다시 등록하기]를 눌러 주세요.";

fn serve(sh: &Arc<Shared>, tcp: TcpStream, ip: IpAddr) {
    let hs = Conn::handshake(sh, tcp);
    sh.end_handshake(ip);
    let Ok(c) = hs else {
        return;
    };
    serve_conn(sh, c);
}

fn serve_conn(sh: &Arc<Shared>, mut c: Conn) {
    // 슬롯 확인: 모드가 아니면 2007, 이미 진행 중이면 2009. 아직 요청 안 한 연결은 밀어낸다.
    match sh.claim_slot() {
        Ok(t) => c.token = t,
        Err(code) => {
            c.send_error(sh, code, 0);
            c.close();
            return;
        }
    }
    let flow = pair_flow(sh, &mut c);
    match flow {
        Ok(p) => {
            let result = match deliver_relay_key(sh, &mut c, &p) {
                Ok(()) => match sh.store.add_device(p.rec.clone(), &p.relay_key) {
                    Ok(()) => {
                        let _ = c.send(
                            sh,
                            MsgType::Bye,
                            Flags::control(),
                            &Message::Bye(lb_core::message::Bye {
                                reason: Some("paired".into()),
                            }),
                        );
                        PairResult {
                            ok: true,
                            message: format!("'{}'을(를) 등록했어요.", p.rec.name),
                            code: None,
                            detail: None,
                            device: Some(DeviceView::from(&p.rec)),
                        }
                    }
                    Err(e) => fail_result(MSG_SAVE_FAILED, Some(ErrorCode::Internal), Some(e)),
                },
                Err(AckFail::NoAnswer(d)) => {
                    fail_result(MSG_NO_ACK, Some(ErrorCode::Timeout), Some(d))
                }
                Err(AckFail::Refused(d)) => {
                    fail_result(MSG_REFUSED, Some(ErrorCode::AuthFailed), Some(d))
                }
                Err(AckFail::Stopped) => {
                    fail_result(end_message(EndReason::UserCancelled), None, None)
                }
            };
            sh.ui().result = Some(result);
        }
        Err(end) => {
            match &end {
                End::Proto(code) => c.send_error(sh, *code, 0),
                End::Evicted => c.send_error(sh, ErrorCode::PairBusy, 0),
                End::Stopped => {
                    let _ = c.send(
                        sh,
                        MsgType::Bye,
                        Flags::control(),
                        &Message::Bye(lb_core::message::Bye {
                            reason: Some("cancelled".into()),
                        }),
                    );
                }
                _ => {}
            }
            if let Some(code) = end.code() {
                sh.ui().last_error = Some(code);
            }
        }
    }
    // 코드 증거 통과 전에 끊기면 모드는 계속(대기), 통과 뒤면 모드가 끝난다(상태기계가 판단).
    // 슬롯 소유자일 때만 알린다.
    sh.release_slot(c.token);
    c.close();
}

// ───────────────────────── 세션(모드 하나) ─────────────────────────

/// 같은 포트에 얹는 모드(`lb/1` 서버가 접속을 ALPN으로 나눠 넘긴다).
struct Attach {
    port: u16,
    mdns_on: bool,
}

/// 연결 서버가 `lb-pair/1` 접속을 넘겨 주는 문. 세션을 살려 두지 않고(약한 참조처럼 쓰지 않고)
/// 상태만 공유한다. 모드가 끝난 뒤에 넘어온 접속은 슬롯 확인에서 2007로 거절된다.
#[derive(Clone)]
pub struct PairDoor(Arc<Shared>);

impl PairDoor {
    /// 모드가 아직 켜져 있는지(`m=pairing` 광고 판단용).
    pub fn is_active(&self) -> bool {
        self.0.mode().is_active()
    }

    /// 핸드셰이크를 마친 `lb-pair/1` 연결을 받아 처리 스레드를 띄운다. 동시 TCP 연결 상한을 넘으면
    /// 그냥 끊는다. 반환: 받았는지.
    pub(crate) fn offer(&self, tls: StreamOwned<ServerConnection, TcpStream>) -> bool {
        let sh = &self.0;
        if sh.stop.load(Ordering::Relaxed) {
            return false;
        }
        if sh.conns.fetch_add(1, Ordering::SeqCst) >= MAX_CONNS {
            sh.conns.fetch_sub(1, Ordering::SeqCst);
            return false;
        }
        let sh2 = sh.clone();
        let spawned = std::thread::Builder::new()
            .name("lb-pair-conn".into())
            .spawn(move || {
                if let Ok(c) = Conn::from_handshaken(&sh2, tls) {
                    serve_conn(&sh2, c);
                }
                sh2.conns.fetch_sub(1, Ordering::SeqCst);
            });
        if spawned.is_err() {
            sh.conns.fetch_sub(1, Ordering::SeqCst);
            return false;
        }
        true
    }
}

/// 페어링 모드 하나. 만들면 모드가 켜지고(코드 생성·포트 열기·mDNS 광고), 끝나거나 [`cancel`](Self::cancel)·
/// 드롭하면 모두 정리된다. 같은 값으로 다시 시작할 수 없다(새 코드는 새 세션).
pub struct PairSession {
    sh: Arc<Shared>,
    accept: Mutex<Option<std::thread::JoinHandle<()>>>,
}

impl PairSession {
    /// 모드 시간은 단조 시계, 화면에 보이는 시각은 시스템 시계로 시작.
    pub fn start(store: Arc<AppStore>, opts: PairOptions) -> Result<(Self, PairInfo), String> {
        Self::start_with_clocks(
            store,
            opts,
            Arc::new(MonotonicClock::new()),
            Arc::new(SystemClock),
        )
    }

    /// 시험용: 한 시계를 모드 시간과 화면 시각에 함께 쓴다.
    pub fn start_with_clock(
        store: Arc<AppStore>,
        opts: PairOptions,
        clock: Arc<dyn Clock + Send + Sync>,
    ) -> Result<(Self, PairInfo), String> {
        Self::start_with_clocks(store, opts, clock.clone(), clock)
    }

    /// `mode_clock`: 120초·SAS 60초를 세는 시계(단조여야 한다). `wall_clock`: QR 만료·등록 시각.
    pub fn start_with_clocks(
        store: Arc<AppStore>,
        opts: PairOptions,
        mode_clock: Arc<dyn Clock + Send + Sync>,
        wall_clock: Arc<dyn Clock + Send + Sync>,
    ) -> Result<(Self, PairInfo), String> {
        Self::start_inner(store, opts, mode_clock, wall_clock, None)
    }

    /// 평상시 연결(`lb/1`) 서버가 이미 열어 둔 같은 포트에 얹어 모드를 켠다(규격 3.1: 같은 포트, ALPN으로 구분).
    /// 이 세션은 포트를 직접 열거나 mDNS를 광고하지 않는다: 접속은 [`PairSession::door`]로 넘겨받고,
    /// 광고(`m=pairing`)는 연결 서버가 바꾼다. `opts.port`·`advertise_mdns`는 무시한다.
    pub fn start_attached(
        store: Arc<AppStore>,
        opts: PairOptions,
        port: u16,
        mdns_on: bool,
    ) -> Result<(Self, PairInfo), String> {
        Self::start_inner(
            store,
            opts,
            Arc::new(MonotonicClock::new()),
            Arc::new(SystemClock),
            Some(Attach { port, mdns_on }),
        )
    }

    /// 시험용: [`start_attached`](Self::start_attached)에 가짜 시계를 쓴다.
    pub fn start_attached_with_clock(
        store: Arc<AppStore>,
        opts: PairOptions,
        port: u16,
        mdns_on: bool,
        clock: Arc<dyn Clock + Send + Sync>,
    ) -> Result<(Self, PairInfo), String> {
        Self::start_inner(
            store,
            opts,
            clock.clone(),
            clock,
            Some(Attach { port, mdns_on }),
        )
    }

    fn start_inner(
        store: Arc<AppStore>,
        opts: PairOptions,
        mode_clock: Arc<dyn Clock + Send + Sync>,
        wall_clock: Arc<dyn Clock + Send + Sync>,
        attach: Option<Attach>,
    ) -> Result<(Self, PairInfo), String> {
        let (id, my_id_str, my_name) = store.load_or_create_identity(&default_device_name())?;
        let id = Arc::new(id);
        // 8대여도 모드는 시작할 수 있다(이미 등록한 폰의 다시 등록은 허용). 새 폰은 PAIR_REQUEST에서 2008.
        let count = store.device_count()?;
        let my_id = uuid_to_bytes(&my_id_str).ok_or_else(|| ERR_IDENTITY_BROKEN.to_string())?;
        let host = opts.host.or_else(detect_local_ip).ok_or(
            "같은 Wi-Fi 주소를 찾지 못했어요. 노트북이 Wi-Fi(또는 같은 공유기)에 연결돼 있는지 확인해 주세요.",
        )?;

        let code = encode_code(&rand_bytes::<10>()?);
        let tls_cfg =
            pair_server_config(&id).map_err(|_| "보안 연결을 준비하지 못했어요.".to_string())?;
        let net_err = || "네트워크 포트를 준비하지 못했어요.".to_string();
        let (listener, port) = match &attach {
            Some(a) => (None, a.port),
            None => {
                let l = bind_listener(opts.port)?;
                l.set_nonblocking(true).map_err(|_| net_err())?;
                let port = l.local_addr().map_err(|_| net_err())?.port();
                (Some(l), port)
            }
        };

        let shared_clock = SharedClock(mode_clock);
        let wall = SharedClock(wall_clock);
        let mut mode = PairingMode::new(shared_clock.clone(), count);
        mode.start()
            .map_err(|_| "등록 모드를 시작하지 못했어요.".to_string())?;
        let started_ms = shared_clock.now_ms();
        let fp_hex = id.fingerprint_hex();

        let platform = if cfg!(target_os = "macos") {
            Platform::Macos
        } else {
            Platform::Windows
        };
        let adv = if attach.is_none() && opts.advertise_mdns {
            let params = TxtParams {
                device_id: &my_id_str,
                fp_hex: &fp_hex,
                name: &my_name,
                platform: if platform == Platform::Macos {
                    "macos"
                } else {
                    "windows"
                },
                pairing: true,
                features: &[],
                relay_enabled: false,
            };
            Advertiser::start_with(&params, port).ok()
        } else {
            None
        };

        let exp_secs = wall.now_ms() / 1000 + PAIR_MODE_MS / 1000;
        let host_s = host.to_string();
        let payload = qr_payload(&my_id_str, &fp_hex, &host_s, port, &code, exp_secs);
        let info = PairInfo {
            code_display: lb_core::pairing::display_code(&code)
                .ok_or_else(|| "코드를 만들지 못했어요.".to_string())?,
            addr: SocketAddr::new(host, port).to_string(),
            host: host_s,
            port,
            device_id: my_id_str.clone(),
            fp: fp_hex,
            expires_at: exp_secs,
            qr_svg: qr_svg(&payload)?,
            mdns: adv.is_some() || attach.as_ref().is_some_and(|a| a.mdns_on),
            at_limit: count >= lb_core::pair_state::MAX_DEVICES,
        };

        let ids = store.request_ids()?;
        let sh = Arc::new(Shared {
            mode: Mutex::new(mode),
            clock: shared_clock,
            started_ms,
            code,
            id,
            my_id,
            my_id_str,
            my_name,
            my_platform: platform,
            store,
            ids,
            timing: opts.timing,
            tls_cfg,
            #[cfg(any(test, feature = "open-pin-test"))]
            allow_loopback: opts.allow_loopback,
            ui: Mutex::new(UiState {
                sas: None,
                sas_since: 0,
                finishing: false,
                decided: None,
                peer_name: None,
                notice: None,
                last_error: None,
                result: None,
            }),
            decision: Mutex::new(None),
            stop: AtomicBool::new(false),
            conns: AtomicUsize::new(0),
            slot: Mutex::new(Slot::default()),
            owner: AtomicU64::new(0),
            next_token: AtomicU64::new(0),
            other_attempts: AtomicU32::new(0),
            handshaking: Mutex::new(Vec::new()),
            wall,
        });
        let handle = match listener {
            Some(listener) => {
                let sh2 = sh.clone();
                Some(
                    std::thread::Builder::new()
                        .name("lb-pair-accept".into())
                        .spawn(move || accept_loop(sh2, listener, adv))
                        .map_err(|_| "등록 서버를 시작하지 못했어요.".to_string())?,
                )
            }
            None => None,
        };
        Ok((
            PairSession {
                sh,
                accept: Mutex::new(handle),
            },
            info,
        ))
    }

    /// 지금 상태(시간 경과 반영).
    pub fn status(&self) -> PairStatus {
        let sh = &self.sh;
        let (stage, reason, failures) = {
            let mut m = sh.mode();
            let _ = m.poll();
            (m.stage(), m.end_reason(), m.code_failures())
        };
        let now = sh.clock.now_ms();
        let ui = sh.ui();
        let decided_pending = sh.decision.lock().map(|d| d.is_some()).unwrap_or(false);
        let mode_remaining = match stage {
            Stage::Listening | Stage::Connected | Stage::AwaitingReveal => {
                let el = now.saturating_sub(sh.started_ms);
                (PAIR_MODE_MS.saturating_sub(el) as f64 / 1000.0).ceil() as u32
            }
            _ => 0,
        };
        let sas_remaining = if stage == Stage::AwaitingSas {
            let el = now.saturating_sub(ui.sas_since);
            (SAS_TIMEOUT_MS.saturating_sub(el) as f64 / 1000.0).ceil() as u32
        } else {
            0
        };
        let (state, result): (&'static str, Option<PairResult>) = match stage {
            Stage::Idle => ("idle", None),
            Stage::Listening => ("listening", None),
            Stage::Connected => ("connected", None),
            Stage::AwaitingReveal => ("checking", None),
            Stage::AwaitingSas => ("sas", None),
            Stage::Ended => match (reason, &ui.result) {
                (_, Some(r)) => (if r.ok { "done" } else { "failed" }, Some(r.clone())),
                (Some(EndReason::Completed), None) => ("finishing", None),
                (r, None) => {
                    let r = r.unwrap_or(EndReason::ConnectionLost);
                    (
                        "failed",
                        Some(PairResult {
                            ok: false,
                            message: end_message(r).into(),
                            code: reason_code(r).or(ui.last_error).map(|c| c.code()),
                            detail: None,
                            device: None,
                        }),
                    )
                }
            },
        };
        let can_decide = stage == Stage::AwaitingSas && ui.decided.is_none() && !decided_pending;
        PairStatus {
            state,
            mode_remaining_secs: mode_remaining,
            sas: if stage == Stage::AwaitingSas || state == "finishing" {
                ui.sas.clone()
            } else {
                None
            },
            sas_remaining_secs: sas_remaining,
            can_decide,
            decided: ui.decided,
            failures,
            max_failures: MAX_CODE_FAILURES,
            peer_name: ui.peer_name.clone(),
            notice: ui.notice.clone(),
            other_attempts: sh.other_attempts.load(Ordering::SeqCst),
            result,
        }
    }

    /// 사용자의 "같아요(true)/달라요(false)". SAS 단계에서만, 한 번만 받는다.
    pub fn decide_sas(&self, same: bool) -> Result<(), String> {
        let sh = &self.sh;
        {
            let mut m = sh.mode();
            let _ = m.poll();
            if m.stage() != Stage::AwaitingSas {
                return Err("지금은 누를 수 없어요".into());
            }
        }
        let mut ui = sh.ui();
        if ui.decided.is_some() {
            return Err("이미 눌렀어요".into());
        }
        let mut d = sh.decision.lock().unwrap_or_else(|e| e.into_inner());
        if d.is_some() {
            return Err("이미 눌렀어요".into());
        }
        *d = Some(same);
        // 누른 즉시 표시한다: 작업 스레드가 결정을 가져간 뒤 `decided`를 채우기 전의 틈에 두 번째 누름이 통과하지 않게.
        ui.decided = Some(same);
        Ok(())
    }

    /// 모드를 끈다: 코드 폐기, 포트·광고 정리, 진행 중 연결 중단. 끝날 때까지 잠깐 기다린다.
    pub fn cancel(&self) {
        self.sh.mode().cancel();
        self.stop_threads();
    }

    fn stop_threads(&self) {
        self.sh.stop.store(true, Ordering::Relaxed);
        if let Some(h) = self.accept.lock().ok().and_then(|mut g| g.take()) {
            let _ = h.join();
        }
        let end = Instant::now() + Duration::from_secs(3);
        while self.sh.conns.load(Ordering::SeqCst) > 0 && Instant::now() < end {
            std::thread::sleep(Duration::from_millis(20));
        }
    }

    /// 같은 포트 방식(`start_attached`)에서 연결 서버에 넘겨 줄 문.
    pub fn door(&self) -> PairDoor {
        PairDoor(self.sh.clone())
    }

    /// 지금 처리 중인 TCP 연결 수(시험용 관찰).
    pub fn active_connections(&self) -> usize {
        self.sh.conns.load(Ordering::SeqCst)
    }

    /// 모드가 끝났는지(성공·실패·취소 모두).
    pub fn is_ended(&self) -> bool {
        let mut m = self.sh.mode();
        !m.is_active()
    }
}

impl Drop for PairSession {
    fn drop(&mut self) {
        // 앱 종료·화면 이탈: 모드를 즉시 끝낸다(코드 폐기, 4.3).
        self.cancel();
    }
}

const PORT_ERR: &str = "폰이 접속할 네트워크 포트를 열지 못했어요. 보안 프로그램이나 다른 프로그램이 막고 있을 수 있어요.";

fn bind_listener(port: u16) -> Result<TcpListener, String> {
    if port != 0 {
        return TcpListener::bind(("0.0.0.0", port)).map_err(|_| PORT_ERR.to_string());
    }
    // 시험(cfg(test))은 고정 포트를 시도하지 않는다: 병렬 시험이 같은 47810을 두고 다투면 간헐 실패가 난다.
    if cfg!(test) {
        return TcpListener::bind(("0.0.0.0", 0)).map_err(|_| PORT_ERR.to_string());
    }
    TcpListener::bind(("0.0.0.0", PREFERRED_PORT))
        .or_else(|_| TcpListener::bind(("0.0.0.0", 0)))
        .map_err(|_| PORT_ERR.to_string())
}

fn accept_loop(sh: Arc<Shared>, listener: TcpListener, adv: Option<Advertiser>) {
    while !sh.stop.load(Ordering::Relaxed) {
        // 모드가 끝나면(만료·코드 5회·완료·취소) 더 받지 않는다.
        if !sh.mode().is_active() {
            break;
        }
        match listener.accept() {
            Ok((tcp, from)) => {
                if !sh.peer_allowed(from.ip()) {
                    // 사설 주소가 아니면 TLS 전에 그냥 끊는다(규격 4.3).
                    drop(tcp);
                    continue;
                }
                let ip = from.ip();
                // 핸드셰이크 중인 연결은 슬롯과 따로 센다(동시 2개, 같은 IP 1개).
                if !sh.begin_handshake(ip) {
                    drop(tcp);
                    continue;
                }
                if sh.conns.fetch_add(1, Ordering::SeqCst) >= MAX_CONNS {
                    sh.conns.fetch_sub(1, Ordering::SeqCst);
                    sh.end_handshake(ip);
                    drop(tcp);
                    continue;
                }
                let sh2 = sh.clone();
                let spawned = std::thread::Builder::new()
                    .name("lb-pair-conn".into())
                    .spawn(move || {
                        serve(&sh2, tcp, ip);
                        sh2.conns.fetch_sub(1, Ordering::SeqCst);
                    });
                if spawned.is_err() {
                    sh.conns.fetch_sub(1, Ordering::SeqCst);
                    sh.end_handshake(ip);
                }
            }
            Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                std::thread::sleep(Duration::from_millis(25));
            }
            Err(_) => std::thread::sleep(Duration::from_millis(100)),
        }
    }
    drop(listener);
    drop(adv);
}

#[cfg(test)]
#[path = "pair_tests.rs"]
mod tests;
