//! 평상시 상시 연결(ALPN `lb/1`)의 서버·클라이언트·재연결(규격 1.4, 2.2, 3장, 4.6~4.7, 8장, 11장).
//!
//! * **한 포트·ALPN 분기**(규격 3.1): 접속은 이 모듈의 서버 하나가 받고 TLS ClientHello의 ALPN을 보고
//!   `lb/1`은 여기서, `lb-pair/1`은 페어링 모드의 [`PairDoor`]로 넘긴다. 같은 포트·같은 mDNS 광고다.
//! * **지문 고정 = 등록된 기기 목록**: 핸드셰이크 단계에서 목록에 없는 지문은 끊고(프레임을 읽지 않는다),
//!   해제했고 UNPAIR가 아직 전달되지 않은(보류) 기기의 지문은 받아서 **첫 프레임으로 UNPAIR만** 보낸다.
//! * **누가 먼저 거는가**(규격 4.6 "연결 시작 규칙"): `device_id`(16바이트)가 **작은 쪽**이 상대를 발견하는
//!   즉시 건다. **큰 쪽은 상대를 알고도 [`LinkTiming::dial_grace`](10초) 동안 연결이 없을 때만** 건다.
//!   동시에 두 연결이 생기면 [`duplicate_winner`] 규칙으로 양쪽이 같은 연결을 남긴다.
//! * 연결마다 스레드 하나, 모든 소켓에 핸드셰이크·헤더·본문·유휴 시간 제한과 읽기 한도, 스레드 상한이 있다.
//!   시간 판단(PING 45초, 재연결 백오프 등)은 주입 가능한 시계([`Clock`])로 센다.
//! * 개인키·중계 키·세션 비밀은 로그·상태에 넣지 않는다.
use crate::appstore::{AppStore, DeviceRecord, FpClass, PeerUnpairOutcome, PendingUnpair};
use crate::cert::{spki_of_cert, Identity};
use crate::mdns::{Advertiser, TxtParams};
use crate::pair::{clean_peer_name, detect_local_ip, is_private_addr, MonotonicClock, PairDoor};
use crate::tls::{client_config, lb_server_config, pair_server_config};
use crate::{ALPN_LB, ALPN_PAIR, SERVICE_TYPE};
use lb_core::{
    clock::{Clock, SystemClock},
    error::ErrorCode,
    frame::{encode_frame, ConnState, Flags, FrameError, Header, MsgType, HEADER_LEN},
    message::{
        b64_encode, AppMode, Bye, DeviceInfo, ErrorMsg, Message, Ping, Platform, Pong, Unpair,
        UnpairAck,
    },
    util::uuid_to_bytes,
    version::negotiate,
};
use mdns_sd::{ServiceDaemon, ServiceEvent};
use rustls::pki_types::ServerName;
use rustls::server::Acceptor;
use rustls::{ClientConnection, ServerConnection, StreamOwned};
use serde::Serialize;
use std::collections::{HashMap, VecDeque};
use std::io::{Read, Write};
use std::net::{IpAddr, SocketAddr, TcpListener, TcpStream};
use std::sync::{
    atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering},
    mpsc, Arc, Mutex, MutexGuard,
};
use std::time::{Duration, Instant};

/// 평상시·페어링이 함께 쓰는 선호 포트(규격 3.1). 사용 중이면 임의 포트.
pub const PREFERRED_PORT: u16 = crate::pair::PREFERRED_PORT;
/// 연결 처리 스레드 상한(들어온 연결 + 우리가 건 연결 합계). 넘는 새 접속은 TLS 전에 끊는다.
pub const MAX_CONN_THREADS: usize = 24;
/// ClientHello·TLS 핸드셰이크가 진행 중인 접속 상한과 같은 IP 상한(규격 1.4: `lb/1` 최대 4개).
const MAX_HANDSHAKING: usize = 6;
const MAX_HANDSHAKING_PER_IP: usize = 2;
/// 같은 포트로 오는 `lb-pair/1` 핸드셰이크 상한(규격 1.4: 최대 2개·같은 IP 1개).
const MAX_PAIR_HANDSHAKING: usize = 2;
/// 동시에 우리가 걸고 있는 연결 상한.
const MAX_DIALS: usize = 8;
/// 읽기 버퍼 상한: 헤더 + 데이터 프레임 최대 1 MiB + 한 번 읽은 덩어리 여유.
const RBUF_CAP: usize = HEADER_LEN + 1024 * 1024 + 32 * 1024;
/// 한 연결에서 잘못된(비치명) 프레임이 이만큼 쌓이면 끊는다.
const MAX_BAD_FRAMES: u32 = 20;
/// 소켓 대기 조각. 중지·명령·PING 시각을 이 간격으로 확인한다.
const SLICE: Duration = Duration::from_millis(100);
/// 이벤트 기록 상한(오래된 것부터 버림).
const MAX_EVENTS: usize = 256;
const MAX_NOTICES: usize = 16;

// ───────────────────────── 시간·옵션 ─────────────────────────

/// 시간 제한과 주기(기본값은 규격 1.4 표, 2.2, 11.5). 시험에서만 줄인다.
#[derive(Clone, Copy, Debug)]
pub struct LinkTiming {
    /// TLS 핸드셰이크(ClientHello 포함) 완료 제한.
    pub handshake: Duration,
    /// 헤더 첫 바이트가 온 뒤 34바이트를 다 받는 제한.
    pub header: Duration,
    /// 헤더를 받은 뒤 본문을 다 받는 제한(인증 전).
    pub preauth_body: Duration,
    /// 인증 후 본문 완료 제한.
    pub body: Duration,
    /// 인증 전 프레임 없이 유휴(상대의 첫 프레임 DEVICE_INFO를 기다리는 시간).
    pub first_frame: Duration,
    /// 한 번 쓰기 제한.
    pub write: Duration,
    /// TCP 연결(건 쪽) 제한.
    pub connect: Duration,
    /// 평상시 PING 간격.
    pub ping_interval: Duration,
    /// PING·응답이 이만큼 없으면 끊김으로 판단.
    pub dead_after: Duration,
    /// 번호가 큰 쪽이 상대를 알고도 기다리는 시간(그 뒤에도 연결이 없으면 큰 쪽도 건다).
    pub dial_grace: Duration,
    /// 재연결 백오프 첫 값과 상한.
    pub backoff_base: Duration,
    pub backoff_max: Duration,
    /// 이 시간 이상 유지된 연결이 끝나면 백오프를 처음부터 다시 센다.
    pub stable_after: Duration,
    /// 내가 보낸 UNPAIR의 ACK를 기다리는 제한.
    pub unpair_ack: Duration,
    /// 같은 기기와 두 연결이 사실상 동시에 생겼다고 보는 시간(규격 4.6 연결 시작 규칙).
    pub duplicate_window: Duration,
    /// 이 노트북의 네트워크 주소가 바뀌었는지 보는 주기.
    pub net_check: Duration,
    /// 연결을 시도하기 시작하고 이 시간 동안은 "찾는 중", 지나면 "꺼져 있거나 못 찾음"(11.1: 약 15초).
    pub search_window: Duration,
}

impl Default for LinkTiming {
    fn default() -> Self {
        LinkTiming {
            handshake: Duration::from_secs(10),
            header: Duration::from_secs(5),
            preauth_body: Duration::from_secs(10),
            body: Duration::from_secs(30),
            first_frame: Duration::from_secs(15),
            write: Duration::from_secs(5),
            connect: Duration::from_secs(5),
            ping_interval: Duration::from_secs(15),
            dead_after: Duration::from_secs(45),
            dial_grace: Duration::from_secs(10),
            backoff_base: Duration::from_secs(1),
            backoff_max: Duration::from_secs(60),
            stable_after: Duration::from_secs(30),
            unpair_ack: Duration::from_secs(10),
            duplicate_window: Duration::from_secs(10),
            net_check: Duration::from_secs(5),
            search_window: Duration::from_secs(15),
        }
    }
}

#[derive(Clone, Debug)]
pub struct LinkOptions {
    /// 0이면 [`PREFERRED_PORT`]를 먼저 시도하고 안 되면 임의 포트. 0이 아니면 그 포트만.
    pub port: u16,
    /// mDNS 광고(`m=ready`, 페어링 모드면 `m=pairing`).
    pub advertise_mdns: bool,
    /// mDNS 탐색(등록된 기기가 연결돼 있지 않을 때만 켠다).
    pub browse_mdns: bool,
    pub timing: LinkTiming,
    /// DEVICE_INFO.app_version.
    pub app_version: String,
    /// 시험 전용: 루프백(127.0.0.1) 접속·주소도 쓴다. 제품(Tauri 앱)은 설정하지 않는다.
    #[cfg(any(test, feature = "open-pin-test"))]
    pub allow_loopback: bool,
}

impl Default for LinkOptions {
    fn default() -> Self {
        LinkOptions {
            port: 0,
            advertise_mdns: true,
            browse_mdns: true,
            timing: LinkTiming::default(),
            app_version: env!("CARGO_PKG_VERSION").to_string(),
            #[cfg(any(test, feature = "open-pin-test"))]
            allow_loopback: false,
        }
    }
}

// ───────────────────────── 순수 규칙(시험 대상) ─────────────────────────

/// 재연결 대기 시간(ms): `base * 2^attempt`를 `max`로 자르고 ±20%의 흔들림을 준다(`jitter` 0..=255).
/// 여러 기기가 동시에 다시 걸려 부딪히는 것을 줄이기 위함이다.
pub fn backoff_ms(attempt: u32, base_ms: u64, max_ms: u64, jitter: u8) -> u64 {
    let raw = base_ms.saturating_mul(1u64 << attempt.min(20)).min(max_ms);
    // jitter 0 -> -20%, 255 -> +20%.
    let pct = 80 + (jitter as u64 * 40) / 255;
    (raw * pct / 100).max(1)
}

/// PING 간격·끊김 판단. 화면이 꺼진 폰이 간격을 늘리면(상대가 보낸 PING 사이 간격이 30초 이상) 그 간격을
/// 존중해 우리 PING 간격도 같이 늘리고 끊김 판단도 비례해 늘린다(규격 2.2: 간격 60초 이상 + 판정 비례).
#[derive(Debug, Clone)]
pub struct Heartbeat {
    base_ms: u64,
    dead_ms: u64,
    last_rx_ms: u64,
    last_ping_ms: Option<u64>,
    outstanding: Option<Outstanding>,
    last_peer_ping_ms: Option<u64>,
    peer_gap_ms: Option<u64>,
}

#[derive(Debug, Clone)]
struct Outstanding {
    nonce: String,
    request_id: u64,
    sent_ms: u64,
}

/// 상대가 늘린 PING 간격으로 인정하는 최소 간격(이보다 짧으면 평상시로 본다)과 우리가 따라가는 상한.
const SLOW_GAP_MIN_MS: u64 = 30_000;
const SLOW_GAP_MAX_MS: u64 = 120_000;
/// 끊김 판단 상한(느린 간격의 3배, 최대 6분).
const DEAD_CAP_MS: u64 = 360_000;

impl Heartbeat {
    pub fn new(now_ms: u64, base: Duration, dead: Duration) -> Self {
        Heartbeat {
            base_ms: base.as_millis() as u64,
            dead_ms: dead.as_millis() as u64,
            last_rx_ms: now_ms,
            last_ping_ms: None,
            outstanding: None,
            last_peer_ping_ms: None,
            peer_gap_ms: None,
        }
    }

    /// 지금 쓰는 PING 간격.
    pub fn interval_ms(&self) -> u64 {
        match self.peer_gap_ms {
            Some(g) => g.clamp(self.base_ms, SLOW_GAP_MAX_MS.max(self.base_ms)),
            None => self.base_ms,
        }
    }

    /// 지금 쓰는 끊김 판단 시간.
    pub fn dead_after_ms(&self) -> u64 {
        match self.peer_gap_ms {
            Some(_) => (self.interval_ms() * 3)
                .max(self.dead_ms)
                .min(DEAD_CAP_MS.max(self.dead_ms)),
            None => self.dead_ms,
        }
    }

    /// 상대에게서 프레임(무엇이든)을 받았다.
    pub fn on_rx(&mut self, now_ms: u64) {
        self.last_rx_ms = now_ms;
    }

    /// 상대의 PING을 받았다(간격 관찰).
    pub fn on_peer_ping(&mut self, now_ms: u64) {
        if let Some(prev) = self.last_peer_ping_ms {
            let gap = now_ms.saturating_sub(prev);
            self.peer_gap_ms = (gap >= SLOW_GAP_MIN_MS).then_some(gap);
        }
        self.last_peer_ping_ms = Some(now_ms);
    }

    /// PING을 보낼 때가 됐는지(응답을 기다리는 PING이 없고 간격이 지났을 때). 첫 PING은 바로.
    pub fn ping_due(&self, now_ms: u64) -> bool {
        if self.outstanding.is_some() {
            return false;
        }
        match self.last_ping_ms {
            None => true,
            Some(t) => now_ms.saturating_sub(t) >= self.interval_ms(),
        }
    }

    pub fn on_ping_sent(&mut self, now_ms: u64, nonce: String, request_id: u64) {
        self.last_ping_ms = Some(now_ms);
        self.outstanding = Some(Outstanding {
            nonce,
            request_id,
            sent_ms: now_ms,
        });
    }

    /// PONG을 받았다. 우리가 보낸 PING에 대한 것이면 true.
    pub fn on_pong(&mut self, nonce: &str, in_reply_to: u64) -> bool {
        match &self.outstanding {
            Some(o) if o.nonce == nonce && o.request_id == in_reply_to => {
                self.outstanding = None;
                true
            }
            _ => false,
        }
    }

    /// 끊긴 것으로 봐야 하는지: 받은 것이 판단 시간 넘게 없거나, 보낸 PING의 응답이 판단 시간 넘게 없다.
    pub fn is_dead(&self, now_ms: u64) -> bool {
        let dead = self.dead_after_ms();
        if now_ms.saturating_sub(self.last_rx_ms) >= dead {
            return true;
        }
        matches!(&self.outstanding, Some(o) if now_ms.saturating_sub(o.sent_ms) >= dead)
    }
}

/// 같은 기기와 연결이 둘이 됐을 때 남길 쪽(규격 4.6 연결 시작 규칙).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Winner {
    Old,
    New,
}

/// 기본은 **새 연결 우선**(4.6-5). 단 두 연결이 사실상 동시에 만들어진 경우(오래된 연결이 만들어진 지
/// `window_ms` 안)이고 건 쪽이 서로 다르면, 양쪽이 같은 연결을 남기도록 **device_id가 작은 쪽이 건 연결**을
/// 남긴다. `*_dialer_low`는 그 연결을 건 쪽이 device_id가 작은 기기인지(양쪽이 같은 값을 계산한다).
pub fn duplicate_winner(
    old_age_ms: u64,
    old_dialer_low: bool,
    new_dialer_low: bool,
    window_ms: u64,
) -> Winner {
    if old_age_ms < window_ms && old_dialer_low != new_dialer_low {
        if old_dialer_low {
            Winner::Old
        } else {
            Winner::New
        }
    } else {
        Winner::New
    }
}

/// 내가 먼저 거는 쪽(device_id가 작은 쪽)인지.
pub fn i_dial_first(my_id: &[u8; 16], peer_id: &[u8; 16]) -> bool {
    my_id < peer_id
}

// ───────────────────────── 화면·상태 ─────────────────────────

/// 한 기기와의 연결 상태.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum LinkState {
    /// 찾는 중(시작·끊김 직후 짧은 동안).
    Searching,
    /// 연결하는 중(TCP·TLS·DEVICE_INFO 교환).
    Connecting,
    Connected,
    /// 연결이 없다: 꺼져 있거나 못 찾음, 또는 재시도 대기.
    Disconnected,
}

#[derive(Debug, Clone, Serialize)]
pub struct PeerView {
    pub device_id: String,
    pub name: String,
    /// searching / connecting / connected / disconnected
    pub state: LinkState,
    /// 한 줄 쉬운 설명.
    pub text: String,
    /// 더 자세한 설명(없을 수 있음).
    pub detail: Option<String>,
    pub last_connected_ms: Option<u64>,
    pub peer_app_version: Option<String>,
    /// 지금 연결이 시작된 시각(연결됨일 때).
    pub connected_since_ms: Option<u64>,
    /// 연속 실패 횟수와 다음 시도까지 남은 초(재시도 대기일 때).
    pub attempts: u32,
    pub retry_in_secs: Option<u64>,
}

#[derive(Debug, Clone, Serialize)]
pub struct PendingView {
    pub device_id: String,
    pub name: String,
    pub since_ms: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct Notice {
    pub id: u64,
    /// peer_unpaired / version_mismatch
    pub kind: &'static str,
    pub device_id: String,
    pub name: String,
    pub text: String,
    pub at_ms: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct LinkStatus {
    pub port: u16,
    pub advertising: bool,
    pub browsing: bool,
    pub peers: Vec<PeerView>,
    /// 내가 지웠지만 상대에게 해제를 아직 못 전한 기기.
    pub pending_unpair: Vec<PendingView>,
    pub notices: Vec<Notice>,
    pub active_threads: usize,
}

/// 시험·CLI·화면이 읽는 이벤트.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum LinkEvent {
    /// DEVICE_INFO 교환이 끝나 연결이 성립했다(`summary`는 상대 DEVICE_INFO 요약, 비밀 없음).
    Connected { device_id: String, summary: String },
    /// 우리가 보낸 PING에 PONG이 왔다.
    PongOk { device_id: String },
    /// 연결이 끝났다. `by_peer_bye`는 상대가 BYE로 끝냈는지.
    Closed {
        device_id: String,
        reason: String,
        by_peer_bye: bool,
    },
    /// 상대가 해제(UNPAIR)해서 기기를 지웠다.
    PeerUnpaired { device_id: String },
    /// 내 UNPAIR를 상대가 확인(ACK)했다.
    UnpairAcked { device_id: String },
}

/// 앞으로 기능(파일·화면 등)이 붙을 자리: 핵심이 모르는 메시지를 받으면 여기로 넘긴다.
/// 처리했으면 true. 처리하지 않은 요청에는 연결 쪽이 `ERR_FEATURE_UNSUPPORTED`(5003)를 돌려준다.
pub trait FrameHandler: Send + Sync {
    fn on_frame(
        &self,
        device_id: &str,
        msg_type: MsgType,
        flags: Flags,
        request_id: u64,
        message: &Message,
    ) -> bool;
}

// ───────────────────────── 내부 공용 ─────────────────────────

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

fn is_timeout(e: &std::io::Error) -> bool {
    matches!(
        e.kind(),
        std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut
    )
}

fn rand_bytes<const N: usize>() -> [u8; N] {
    let mut b = [0u8; N];
    let _ = getrandom::getrandom(&mut b);
    b
}

fn parse_fp(hex: &str) -> Option<[u8; 32]> {
    lb_core::util::hex_decode(hex).and_then(|v| <[u8; 32]>::try_from(v).ok())
}

fn platform_str(p: Platform) -> &'static str {
    match p {
        Platform::Android => "android",
        Platform::Macos => "macos",
        Platform::Windows => "windows",
    }
}

/// 연결이 끝난 이유.
#[derive(Debug, Clone)]
enum End {
    /// 규약 위반을 우리가 알아챘다(ERROR를 보내고 끊는다).
    Proto(ErrorCode),
    /// 소켓 오류·상대가 그냥 닫음.
    Io,
    PeerBye(Option<String>),
    PeerError(ErrorCode),
    /// 앱 종료·상시 연결 끄기.
    Stopped,
    /// 같은 기기와 더 나은 연결이 있어 정리됨.
    Replaced,
    PingTimeout,
    NetworkChanged,
    /// 상대가 해제해서 기기를 지웠다.
    UnpairedByPeer,
    /// 내가 보낸 UNPAIR가 확인됐다.
    UnpairDelivered,
    /// 내가 보낸 UNPAIR의 ACK를 기다리다 시간이 지났다(보류는 남는다).
    UnpairNoAck,
    /// 상대가 이미 해제된 기기로 재전송한 UNPAIR에 ACK만 했다.
    AckedOnly,
}

impl End {
    /// 화면·로그에 쓸 쉬운 말.
    fn text(&self) -> String {
        match self {
            End::Proto(c) => format!("규약에 맞지 않아 끊었어요({})", c.name()),
            End::Io => "연결이 끊겼어요".into(),
            End::PeerBye(Some(r)) => match r.as_str() {
                "user_quit" => "상대가 앱을 껐어요".into(),
                "shutdown" => "상대 기기가 꺼지거나 앱이 닫혔어요".into(),
                "bg_off" => "상대가 상시 연결을 껐어요".into(),
                "mode_changed" => "상대가 모드를 바꿨어요".into(),
                "unpair" => "상대가 연결을 해제했어요".into(),
                "duplicate" => "같은 기기와의 다른 연결로 바뀌었어요".into(),
                other => {
                    let o: String = other.chars().filter(|c| !c.is_control()).take(40).collect();
                    format!("상대가 연결을 마쳤어요({o})")
                }
            },
            End::PeerBye(None) => "상대가 연결을 마쳤어요".into(),
            End::PeerError(c) => format!("상대가 오류를 알렸어요({})", c.name()),
            End::Stopped => "이 노트북에서 연결을 멈췄어요".into(),
            End::Replaced => "같은 기기와의 다른 연결로 바뀌었어요".into(),
            End::PingTimeout => "상대가 응답하지 않아 끊었어요".into(),
            End::NetworkChanged => "네트워크가 바뀌어 다시 연결해요".into(),
            End::UnpairedByPeer => "상대가 연결을 해제했어요".into(),
            End::UnpairDelivered => "해제를 상대에게 알렸어요".into(),
            End::UnpairNoAck => "해제 알림의 확인을 받지 못했어요".into(),
            End::AckedOnly => "이미 해제된 기기의 요청에 확인만 했어요".into(),
        }
    }

    fn by_peer_bye(&self) -> bool {
        matches!(self, End::PeerBye(_))
    }
}

// ───────────────────────── TLS 스트림 포장 ─────────────────────────

enum Tls {
    Server(Box<StreamOwned<ServerConnection, TcpStream>>),
    Client(Box<StreamOwned<ClientConnection, TcpStream>>),
}

impl Tls {
    fn sock(&self) -> &TcpStream {
        match self {
            Tls::Server(s) => &s.sock,
            Tls::Client(s) => &s.sock,
        }
    }
    fn read(&mut self, b: &mut [u8]) -> std::io::Result<usize> {
        match self {
            Tls::Server(s) => s.read(b),
            Tls::Client(s) => s.read(b),
        }
    }
    fn write_all(&mut self, b: &[u8]) -> std::io::Result<()> {
        match self {
            Tls::Server(s) => {
                s.write_all(b)?;
                s.flush()
            }
            Tls::Client(s) => {
                s.write_all(b)?;
                s.flush()
            }
        }
    }
    fn close(&mut self) {
        match self {
            Tls::Server(s) => {
                s.conn.send_close_notify();
                let _ = s.flush();
            }
            Tls::Client(s) => {
                s.conn.send_close_notify();
                let _ = s.flush();
            }
        }
        let _ = self.sock().shutdown(std::net::Shutdown::Both);
    }
    fn peer_fp(&self) -> Option<[u8; 32]> {
        let certs = match self {
            Tls::Server(s) => s.conn.peer_certificates(),
            Tls::Client(s) => s.conn.peer_certificates(),
        }?;
        let spki = spki_of_cert(certs.first()?).ok()?;
        Some(lb_core::pairing::fingerprint(&spki))
    }
}

/// TLS 핸드셰이크를 마감까지 진행한다(소켓 대기는 짧은 조각으로 나눠 중지 신호를 본다).
fn drive_handshake<C, D>(
    tls: &mut StreamOwned<C, TcpStream>,
    deadline: Instant,
    stop: &AtomicBool,
) -> Result<(), String>
where
    C: std::ops::DerefMut<Target = rustls::ConnectionCommon<D>>,
{
    while tls.conn.is_handshaking() {
        if stop.load(Ordering::Relaxed) {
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
    Ok(())
}

// ───────────────────────── 프레임 읽기·쓰기 ─────────────────────────

enum Got {
    Frame(Header, Vec<u8>),
    /// 모르는 유형이라 본문까지 읽어서 버렸다(인증 후, 8장 4항).
    Skipped,
    Nothing,
}

struct FrameIo {
    tls: Tls,
    rbuf: Vec<u8>,
    frame_start: Option<Instant>,
    hdr_at: Option<Instant>,
    timing: LinkTiming,
    /// DEVICE_INFO 교환 뒤인지(본문 제한이 달라진다).
    authed: bool,
}

impl FrameIo {
    fn new(tls: Tls, timing: LinkTiming) -> Self {
        FrameIo {
            tls,
            rbuf: Vec::new(),
            frame_start: None,
            hdr_at: None,
            timing,
            authed: false,
        }
    }

    fn try_extract(&mut self, state: ConnState) -> Result<Got, End> {
        if self.rbuf.is_empty() {
            return Ok(Got::Nothing);
        }
        let h = match Header::decode(&self.rbuf) {
            Ok(h) => h,
            Err(FrameError::Incomplete { .. }) => return Ok(Got::Nothing),
            Err(FrameError::Protocol(c)) => return Err(End::Proto(c)),
        };
        if self.hdr_at.is_none() {
            self.hdr_at = Some(Instant::now());
        }
        let unknown = match h.validate(state) {
            Ok(_) => false,
            Err(ErrorCode::UnknownType) => true,
            Err(c) => return Err(End::Proto(c)),
        };
        let total = HEADER_LEN + h.length as usize;
        if self.rbuf.len() < total {
            return Ok(Got::Nothing);
        }
        let payload = self.rbuf[HEADER_LEN..total].to_vec();
        self.rbuf.drain(..total);
        self.hdr_at = None;
        self.frame_start = if self.rbuf.is_empty() {
            None
        } else {
            Some(Instant::now())
        };
        Ok(if unknown {
            Got::Skipped
        } else {
            Got::Frame(h, payload)
        })
    }

    /// 한 조각(최대 `SLICE`) 읽어 보고 프레임이 완성됐으면 돌려준다.
    fn poll(&mut self, state: ConnState) -> Result<Got, End> {
        loop {
            match self.try_extract(state)? {
                Got::Nothing => {}
                g => return Ok(g),
            }
            let now = Instant::now();
            if let Some(hdr_at) = self.hdr_at {
                let lim = if self.authed {
                    self.timing.body
                } else {
                    self.timing.preauth_body
                };
                if now.duration_since(hdr_at) > lim {
                    return Err(End::Proto(ErrorCode::Timeout));
                }
            } else if let Some(fs) = self.frame_start {
                if now.duration_since(fs) > self.timing.header {
                    return Err(End::Proto(ErrorCode::Timeout));
                }
            }
            self.tls
                .sock()
                .set_read_timeout(Some(SLICE))
                .map_err(|_| End::Io)?;
            let mut tmp = [0u8; 16 * 1024];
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
                Err(e) if is_timeout(&e) => return Ok(Got::Nothing),
                Err(_) => return Err(End::Io),
            }
        }
    }

    /// 프레임 하나를 보낸다.
    fn send(&mut self, sh: &Shared, t: MsgType, flags: Flags, msg: &Message) -> Result<u64, End> {
        let body = msg.encode().map_err(End::Proto)?;
        let rid = sh.ids.next().map_err(|_| End::Proto(ErrorCode::Internal))?;
        let frame = encode_frame(t, flags, sh.my_id, rid, &body).map_err(End::Proto)?;
        self.tls
            .sock()
            .set_write_timeout(Some(self.timing.write))
            .map_err(|_| End::Io)?;
        self.tls.write_all(&frame).map_err(|_| End::Io)?;
        Ok(rid)
    }

    fn send_error(&mut self, sh: &Shared, code: ErrorCode, in_reply_to: u64) {
        let m = Message::Error(ErrorMsg::new(code, in_reply_to, code.name()));
        let _ = self.send(sh, MsgType::Error, Flags::control(), &m);
    }

    fn send_bye(&mut self, sh: &Shared, reason: &str) {
        let m = Message::Bye(Bye {
            reason: Some(reason.into()),
        });
        let _ = self.send(sh, MsgType::Bye, Flags::control(), &m);
    }
}

// ───────────────────────── 공유 상태 ─────────────────────────

enum Cmd {
    Send(MsgType, Message),
    Unpair(PendingUnpair),
    Close(End),
}

struct ConnEntry {
    id: u64,
    device_id: String,
    /// 이 연결을 건 쪽이 device_id가 작은 기기인지(양쪽이 같은 값을 계산한다).
    dialer_low: bool,
    since_ms: u64,
    tx: mpsc::Sender<Cmd>,
    local_ip: Option<IpAddr>,
}

struct PeerRt {
    name: String,
    fp: [u8; 32],
    id_bytes: [u8; 16],
    /// 해제했고 UNPAIR만 전하려고 남아 있는 기기(목록에는 보이지 않는다).
    pending_only: bool,
    /// 연결이 없어진(또는 처음 알게 된) 시각. 큰 쪽의 유예와 "찾는 중" 표시의 기준.
    since_ms: u64,
    attempts: u32,
    next_attempt_ms: u64,
    dialing: bool,
    /// 연결을 만드는 중(들어온 연결 포함).
    connecting: u32,
    connected: Option<(u64, u64)>,
    detail: Option<String>,
    last_rid: Option<u64>,
    meta: crate::appstore::LinkMeta,
    /// 마지막으로 보낸 "버전이 맞지 않아요" 알림을 이미 냈는지(연결이 성립하면 다시 낼 수 있다).
    version_noticed: bool,
}

struct State {
    peers: HashMap<String, PeerRt>,
    conns: HashMap<u64, ConnEntry>,
    discovered: HashMap<String, Vec<SocketAddr>>,
    fullnames: HashMap<String, String>,
    handshaking: Vec<(IpAddr, HsKind)>,
    notices: VecDeque<Notice>,
    events: VecDeque<(u64, LinkEvent)>,
    next_event: u64,
    next_notice: u64,
    advertising: bool,
    browsing: bool,
    last_sync_ms: Option<u64>,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum HsKind {
    Unknown,
    Lb,
    Pair,
}

struct Shared {
    store: Arc<AppStore>,
    id: Arc<Identity>,
    my_id: [u8; 16],
    my_id_str: String,
    my_name: String,
    platform: Platform,
    opts: LinkOptions,
    /// 타이머(PING·백오프·유예)용 단조 시계와 사람에게 보이는 시각용 벽시계.
    clock: Arc<dyn Clock + Send + Sync>,
    wall: Arc<dyn Clock + Send + Sync>,
    stop: AtomicBool,
    stop_reason: Mutex<String>,
    ids: crate::appstore::RequestIds,
    lb_cfg: Arc<rustls::ServerConfig>,
    pair_cfg: Arc<rustls::ServerConfig>,
    port: u16,
    st: Mutex<State>,
    door: Mutex<Option<PairDoor>>,
    handler: Mutex<Option<Arc<dyn FrameHandler>>>,
    threads: AtomicUsize,
    dials: AtomicUsize,
    next_conn: AtomicU64,
    local_ip: Mutex<Option<IpAddr>>,
}

impl Shared {
    fn st(&self) -> MutexGuard<'_, State> {
        lock(&self.st)
    }
    fn now(&self) -> u64 {
        self.clock.now_ms()
    }
    fn wall_now(&self) -> u64 {
        self.wall.now_ms()
    }

    fn ip_ok(&self, ip: IpAddr) -> bool {
        #[cfg(any(test, feature = "open-pin-test"))]
        if self.opts.allow_loopback && ip.is_loopback() {
            return true;
        }
        is_private_addr(ip)
    }

    fn my_low(&self, peer: &[u8; 16]) -> bool {
        i_dial_first(&self.my_id, peer)
    }

    fn my_device_info(&self) -> DeviceInfo {
        DeviceInfo {
            device_id: self.my_id_str.clone(),
            name: self.my_name.clone(),
            platform: self.platform,
            os_version: Some(std::env::consts::OS.to_string()),
            app_version: self.opts.app_version.clone(),
            proto_min: 1,
            proto_max: 1,
            session_nonce: b64_encode(&rand_bytes::<16>()),
            // 아직 구현된 기능이 없다: 상대와 겹치는 기능이 없으니 아무것도 쓰지 않는다(규격 8장 5항).
            features: Vec::new(),
            max_parallel_transfers: 4,
            chunk_size_max: lb_core::frame::MAX_CHUNK_DATA as u32,
            relay_enabled: false,
            mode: AppMode::AllDevices,
            ts: Some(self.wall_now()),
        }
    }

    // ── 핸드셰이크 자리 ──
    fn begin_handshake(&self, ip: IpAddr) -> bool {
        let mut st = self.st();
        let same = st.handshaking.iter().filter(|(i, _)| *i == ip).count();
        if st.handshaking.len() >= MAX_HANDSHAKING || same >= MAX_HANDSHAKING_PER_IP {
            return false;
        }
        st.handshaking.push((ip, HsKind::Unknown));
        true
    }

    /// ALPN을 알게 된 뒤 종류별 상한을 적용한다(`lb-pair/1`: 최대 2개·같은 IP 1개, 규격 1.4).
    fn reclassify_handshake(&self, ip: IpAddr, kind: HsKind) -> bool {
        let mut st = self.st();
        if kind == HsKind::Pair {
            let pairs = st
                .handshaking
                .iter()
                .filter(|(_, k)| *k == HsKind::Pair)
                .count();
            let same = st
                .handshaking
                .iter()
                .filter(|(i, k)| *i == ip && *k == HsKind::Pair)
                .count();
            if pairs >= MAX_PAIR_HANDSHAKING || same >= 1 {
                return false;
            }
        }
        if let Some(e) = st
            .handshaking
            .iter_mut()
            .find(|(i, k)| *i == ip && *k == HsKind::Unknown)
        {
            e.1 = kind;
        }
        true
    }

    fn end_handshake(&self, ip: IpAddr) {
        let mut st = self.st();
        if let Some(i) = st.handshaking.iter().position(|(x, _)| *x == ip) {
            st.handshaking.swap_remove(i);
        }
    }

    // ── 이벤트·알림 ──
    fn push_event(&self, e: LinkEvent) {
        let mut st = self.st();
        let n = st.next_event;
        st.next_event += 1;
        st.events.push_back((n, e));
        while st.events.len() > MAX_EVENTS {
            st.events.pop_front();
        }
    }

    fn push_notice(&self, kind: &'static str, device_id: &str, name: &str, text: String) {
        let at = self.wall_now();
        let mut st = self.st();
        // 같은 기기·같은 종류의 알림은 하나만 둔다.
        st.notices
            .retain(|n| !(n.kind == kind && n.device_id == device_id));
        let id = st.next_notice;
        st.next_notice += 1;
        st.notices.push_back(Notice {
            id,
            kind,
            device_id: device_id.into(),
            name: name.into(),
            text,
            at_ms: at,
        });
        while st.notices.len() > MAX_NOTICES {
            st.notices.pop_front();
        }
    }

    // ── 대상 기기 동기화 ──
    /// 저장소의 등록 기기·보류 UNPAIR와 런타임 상태를 맞춘다.
    fn sync_targets(&self) {
        let now_wall = self.wall_now();
        let Ok(devices) = self.store.devices() else {
            return;
        };
        let pend = self.store.pending_unpairs(now_wall).unwrap_or_default();
        let now = self.now();
        // 디스크 읽기는 잠금 밖에서 한다.
        let mut metas: HashMap<String, crate::appstore::LinkMeta> = HashMap::new();
        {
            let st = self.st();
            for d in &devices {
                if !st.peers.contains_key(&d.device_id) {
                    metas.insert(d.device_id.clone(), self.store.link_meta(&d.device_id));
                }
            }
        }
        let mut st = self.st();
        let mut wanted: Vec<String> = Vec::new();
        for d in &devices {
            let (Some(fp), Some(idb)) = (parse_fp(&d.fp), uuid_to_bytes(&d.device_id)) else {
                continue;
            };
            wanted.push(d.device_id.clone());
            let e = st
                .peers
                .entry(d.device_id.clone())
                .or_insert_with(|| PeerRt {
                    name: d.name.clone(),
                    fp,
                    id_bytes: idb,
                    pending_only: false,
                    since_ms: now,
                    attempts: 0,
                    next_attempt_ms: now,
                    dialing: false,
                    connecting: 0,
                    connected: None,
                    detail: None,
                    last_rid: None,
                    meta: metas.remove(&d.device_id).unwrap_or_default(),
                    version_noticed: false,
                });
            e.name = d.name.clone();
            e.fp = fp;
            e.pending_only = false;
        }
        for p in &pend {
            if wanted.contains(&p.device_id) {
                continue;
            }
            let (Some(fp), Some(idb)) = (parse_fp(&p.fp), uuid_to_bytes(&p.device_id)) else {
                continue;
            };
            wanted.push(p.device_id.clone());
            let e = st
                .peers
                .entry(p.device_id.clone())
                .or_insert_with(|| PeerRt {
                    name: p.name.clone(),
                    fp,
                    id_bytes: idb,
                    pending_only: true,
                    since_ms: now,
                    attempts: 0,
                    next_attempt_ms: now,
                    dialing: false,
                    connecting: 0,
                    connected: None,
                    detail: None,
                    last_rid: None,
                    meta: crate::appstore::LinkMeta::default(),
                    version_noticed: false,
                });
            e.name = p.name.clone();
            e.fp = fp;
            e.pending_only = true;
        }
        let live: Vec<String> = st.conns.values().map(|c| c.device_id.clone()).collect();
        st.peers.retain(|id, p| {
            wanted.contains(id) || live.contains(id) || p.dialing || p.connecting > 0
        });
        st.discovered.retain(|id, _| wanted.contains(id));
        st.last_sync_ms = Some(now);
    }

    /// `request_id` 검사(규격 1.2): 기기별 마지막 처리값보다 큰 것만 받는다.
    fn rid_ok(&self, device_id: &str, rid: u64) -> bool {
        let mut st = self.st();
        match st.peers.get_mut(device_id) {
            Some(p) => {
                if p.last_rid.is_some_and(|l| rid <= l) {
                    false
                } else {
                    p.last_rid = Some(rid);
                    true
                }
            }
            None => true,
        }
    }

    /// 방금 등록된 기기라 아직 목록에 없을 수 있다: 목록을 먼저 맞춘다.
    fn ensure_peer(&self, device_id: &str) {
        if !self.st().peers.contains_key(device_id) {
            self.sync_targets();
        }
    }

    fn set_connecting(&self, device_id: &str, delta: i32) {
        if delta > 0 {
            self.ensure_peer(device_id);
        }
        let mut st = self.st();
        if let Some(p) = st.peers.get_mut(device_id) {
            p.connecting = if delta > 0 {
                p.connecting + 1
            } else {
                p.connecting.saturating_sub(1)
            };
        }
    }

    fn set_detail(&self, device_id: &str, detail: Option<String>) {
        if let Some(p) = self.st().peers.get_mut(device_id) {
            p.detail = detail;
        }
    }

    /// DEVICE_INFO 교환이 끝난 연결을 등록한다(규격 4.6-5). 같은 기기에 이미 연결이 있으면 규칙으로 남길 쪽을 정한다.
    fn register_conn(&self, e: ConnEntry) -> bool {
        let now = self.now();
        let window = self
            .opts
            .timing
            .duration_ms(self.opts.timing.duplicate_window);
        self.ensure_peer(&e.device_id);
        let mut st = self.st();
        let old = st
            .conns
            .values()
            .find(|c| c.device_id == e.device_id)
            .map(|c| (c.id, c.since_ms, c.dialer_low));
        if let Some((oid, osince, odl)) = old {
            match duplicate_winner(now.saturating_sub(osince), odl, e.dialer_low, window) {
                Winner::Old => return false,
                Winner::New => {
                    if let Some(o) = st.conns.get(&oid) {
                        let _ = o.tx.send(Cmd::Close(End::Replaced));
                    }
                    st.conns.remove(&oid);
                }
            }
        }
        let dev = e.device_id.clone();
        let id = e.id;
        st.conns.insert(id, e);
        if let Some(p) = st.peers.get_mut(&dev) {
            p.connected = Some((id, now));
            p.detail = None;
            p.version_noticed = false;
        }
        true
    }

    /// 연결이 끝났다. 백오프를 갱신한다.
    fn deregister_conn(&self, conn_id: u64, device_id: &str, lasted_ms: u64, was_up: bool) {
        let now = self.now();
        let t = self.opts.timing;
        let mut st = self.st();
        st.conns.remove(&conn_id);
        if let Some(p) = st.peers.get_mut(device_id) {
            if p.connected.map(|c| c.0) == Some(conn_id) {
                p.connected = None;
                p.since_ms = now;
                if was_up && lasted_ms >= t.duration_ms(t.stable_after) {
                    p.attempts = 0;
                } else {
                    p.attempts = p.attempts.saturating_add(1);
                }
                p.next_attempt_ms = now.saturating_add(backoff_ms(
                    if p.attempts == 0 { 0 } else { p.attempts - 1 },
                    t.duration_ms(t.backoff_base),
                    t.duration_ms(t.backoff_max),
                    rand_bytes::<1>()[0],
                ));
            }
        }
    }

    fn any_unconnected(&self) -> bool {
        let st = self.st();
        st.peers.values().any(|p| p.connected.is_none())
    }

    /// 상대가 해제해서 기기를 지웠을 때의 정리.
    fn peer_unpaired(&self, rec: &DeviceRecord) {
        let name = clean_peer_name(&rec.name);
        self.push_notice(
            "peer_unpaired",
            &rec.device_id,
            &name,
            format!("'{name}'이(가) 연결을 해제했어요. 다시 쓰려면 폰을 새로 등록해 주세요."),
        );
        self.push_event(LinkEvent::PeerUnpaired {
            device_id: rec.device_id.clone(),
        });
        let mut st = self.st();
        st.discovered.remove(&rec.device_id);
        let others: Vec<u64> = st
            .conns
            .values()
            .filter(|c| c.device_id == rec.device_id)
            .map(|c| c.id)
            .collect();
        for id in others {
            if let Some(c) = st.conns.get(&id) {
                let _ = c.tx.send(Cmd::Close(End::UnpairedByPeer));
            }
        }
    }
}

impl LinkTiming {
    fn duration_ms(&self, d: Duration) -> u64 {
        d.as_millis() as u64
    }
}

// ───────────────────────── 들어오는 접속 ─────────────────────────

/// ClientHello를 읽어 ALPN으로 어느 설정을 쓸지 정한다. 읽는 양은 rustls가 제한한다.
fn read_client_hello(
    tcp: &mut TcpStream,
    deadline: Instant,
    stop: &AtomicBool,
) -> Result<rustls::server::Accepted, String> {
    let mut acc = Acceptor::default();
    loop {
        if stop.load(Ordering::Relaxed) {
            return Err("중지".into());
        }
        let left = deadline
            .checked_duration_since(Instant::now())
            .filter(|d| !d.is_zero())
            .ok_or("핸드셰이크 시간 초과")?;
        tcp.set_read_timeout(Some(left.min(SLICE)))
            .map_err(|e| e.to_string())?;
        match acc.read_tls(tcp) {
            Ok(0) => return Err("상대가 먼저 닫음".into()),
            Ok(_) => match acc.accept() {
                Ok(Some(a)) => return Ok(a),
                Ok(None) => {}
                Err(_) => return Err("ClientHello 오류".into()),
            },
            Err(e) if is_timeout(&e) => {}
            Err(e) => return Err(e.to_string()),
        }
    }
}

fn inbound(sh: &Arc<Shared>, tcp: TcpStream, ip: IpAddr, remote: SocketAddr) {
    let r = inbound_handshake(sh, tcp, ip);
    match r {
        Ok((tls, kind)) => {
            sh.end_handshake(ip);
            match kind {
                HsKind::Pair => dispatch_pair(sh, tls),
                _ => {
                    let Some(fp) = tls.peer_fp() else { return };
                    let class = sh
                        .store
                        .classify_fp(&fp, sh.wall_now())
                        .unwrap_or(FpClass::Unknown);
                    run_conn(sh, tls, Role::Inbound, class, Some(remote), None);
                }
            }
        }
        Err(_) => sh.end_handshake(ip),
    }
}

fn inbound_handshake(
    sh: &Arc<Shared>,
    mut tcp: TcpStream,
    ip: IpAddr,
) -> Result<(Tls, HsKind), String> {
    tcp.set_nonblocking(false).map_err(|e| e.to_string())?;
    tcp.set_nodelay(true).ok();
    let deadline = Instant::now() + sh.opts.timing.handshake;
    let accepted = read_client_hello(&mut tcp, deadline, &sh.stop)?;
    let alpns: Vec<Vec<u8>> = accepted
        .client_hello()
        .alpn()
        .map(|it| it.map(|a| a.to_vec()).collect())
        .unwrap_or_default();
    let (cfg, kind, want): (_, _, &[u8]) = if alpns.iter().any(|a| a == ALPN_LB) {
        (sh.lb_cfg.clone(), HsKind::Lb, ALPN_LB)
    } else if alpns.iter().any(|a| a == ALPN_PAIR) {
        (sh.pair_cfg.clone(), HsKind::Pair, ALPN_PAIR)
    } else {
        return Err("지원하지 않는 ALPN".into());
    };
    if !sh.reclassify_handshake(ip, kind) {
        return Err("핸드셰이크 상한".into());
    }
    let conn = accepted
        .into_connection(cfg)
        .map_err(|_| "설정 오류".to_string())?;
    // ClientHello를 읽는 동안 쓴 소켓을 그대로 TLS 스트림으로 넘긴다.
    let mut tls = StreamOwned::new(conn, tcp);
    drive_handshake(&mut tls, deadline, &sh.stop)?;
    if tls.conn.alpn_protocol() != Some(want) {
        return Err("ALPN 불일치".into());
    }
    tls.sock
        .set_write_timeout(Some(sh.opts.timing.write))
        .map_err(|e| e.to_string())?;
    Ok((Tls::Server(Box::new(tls)), kind))
}

/// `lb-pair/1` 접속을 페어링 모드에 넘긴다. 모드가 없으면 2007로 거절한다(규격 4.5).
fn dispatch_pair(sh: &Arc<Shared>, tls: Tls) {
    let Tls::Server(s) = tls else { return };
    let door = lock(&sh.door).clone().filter(|d| d.is_active());
    match door {
        Some(d) => {
            let _ = d.offer(*s);
        }
        None => {
            let mut io = FrameIo::new(Tls::Server(s), sh.opts.timing);
            io.send_error(sh, ErrorCode::PairNotInMode, 0);
            io.tls.close();
        }
    }
}

fn accept_loop(sh: Arc<Shared>, listener: TcpListener) {
    while !sh.stop.load(Ordering::Relaxed) {
        match listener.accept() {
            Ok((tcp, from)) => {
                let ip = from.ip();
                if !sh.ip_ok(ip) {
                    continue; // 사설 주소가 아니면 TLS 전에 끊는다.
                }
                if sh.threads.fetch_add(1, Ordering::SeqCst) >= MAX_CONN_THREADS {
                    sh.threads.fetch_sub(1, Ordering::SeqCst);
                    continue;
                }
                if !sh.begin_handshake(ip) {
                    sh.threads.fetch_sub(1, Ordering::SeqCst);
                    continue;
                }
                let sh2 = sh.clone();
                let spawned =
                    std::thread::Builder::new()
                        .name("lb-link-in".into())
                        .spawn(move || {
                            inbound(&sh2, tcp, ip, from);
                            sh2.threads.fetch_sub(1, Ordering::SeqCst);
                        });
                if spawned.is_err() {
                    sh.end_handshake(ip);
                    sh.threads.fetch_sub(1, Ordering::SeqCst);
                }
            }
            Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                std::thread::sleep(Duration::from_millis(25));
            }
            Err(_) => std::thread::sleep(Duration::from_millis(100)),
        }
    }
}

// ───────────────────────── 연결 하나의 처리 ─────────────────────────

#[derive(Clone, Copy, PartialEq, Eq)]
enum Role {
    Inbound,
    Outbound,
}

/// 연결 하나가 끝난 결과.
struct ConnOutcome {
    /// DEVICE_INFO 교환까지 가서 연결이 성립했는지.
    established: bool,
}

/// 핸드셰이크가 끝난 `lb/1` 연결을 끝까지 처리한다. 지문 분류에 따라 일반 연결·UNPAIR 전달·ACK 전용으로 나뉜다.
fn run_conn(
    sh: &Arc<Shared>,
    tls: Tls,
    role: Role,
    class: FpClass,
    remote: Option<SocketAddr>,
    expect_fp: Option<[u8; 32]>,
) -> ConnOutcome {
    let mut io = FrameIo::new(tls, sh.opts.timing);
    // 건 쪽은 핀으로 고른 지문과 같은지 한 번 더 확인한다(핸드셰이크가 이미 검사했지만 분류 경쟁을 막는다).
    if let (Some(want), Some(got)) = (expect_fp, io.tls.peer_fp()) {
        if want != got {
            io.tls.close();
            return ConnOutcome { established: false };
        }
    }
    let conn_id = sh.next_conn.fetch_add(1, Ordering::SeqCst) + 1;
    let (tx, rx) = mpsc::channel::<Cmd>();
    let mut up: Option<(String, u64)> = None; // (device_id, 성립 시각)
    let end = match class {
        FpClass::Registered(rec) => {
            sh.set_connecting(&rec.device_id, 1);
            let end = session_normal(sh, &mut io, role, &rec, remote, &rx, tx, conn_id, &mut up);
            sh.set_connecting(&rec.device_id, -1);
            if up.is_none() {
                finish_unestablished(sh, &rec, &end);
            }
            end
        }
        FpClass::PendingUnpair(p) => {
            sh.set_connecting(&p.device_id, 1);
            let end = session_deliver(sh, &mut io, &p);
            sh.set_connecting(&p.device_id, -1);
            end
        }
        FpClass::AckOnly(a) => session_ack_only(sh, &mut io, &a),
        FpClass::Unknown => End::Io,
    };
    // 끝맺음: 보낼 수 있는 예의(ERROR/BYE)를 보내고 닫는다.
    match &end {
        End::Proto(c) => io.send_error(sh, *c, 0),
        End::Stopped => {
            let r = lock(&sh.stop_reason).clone();
            io.send_bye(sh, &r);
        }
        End::Replaced => io.send_bye(sh, "duplicate"),
        End::UnpairDelivered | End::UnpairNoAck => io.send_bye(sh, "unpair"),
        _ => {}
    }
    io.tls.close();
    let established = up.is_some();
    if let Some((dev, since)) = up {
        let lasted = sh.now().saturating_sub(since);
        sh.deregister_conn(conn_id, &dev, lasted, true);
        sh.push_event(LinkEvent::Closed {
            device_id: dev.clone(),
            reason: end.text(),
            by_peer_bye: end.by_peer_bye(),
        });
        sh.set_detail(&dev, Some(end.text()));
    }
    ConnOutcome { established }
}

/// 연결이 성립하기 전에 끝난 경우의 상태 문구(버전 불일치 등).
fn finish_unestablished(sh: &Shared, rec: &DeviceRecord, end: &End) {
    let detail = match end {
        End::Proto(ErrorCode::VersionUnsupported) => {
            Some("상대 앱과 버전이 맞지 않아요. 두 기기의 앱을 모두 최신으로 업데이트해 주세요.".to_string())
        }
        End::Proto(ErrorCode::AuthFailed) => Some(
            "상대 기기를 확인하지 못했어요. 폰에서 이 노트북을 지우고 다시 등록해 주세요.".to_string(),
        ),
        End::PeerError(ErrorCode::VersionUnsupported) => {
            Some("상대 앱이 우리 앱과 버전이 맞지 않는대요. 두 기기의 앱을 모두 최신으로 업데이트해 주세요.".to_string())
        }
        End::PeerBye(_) | End::Replaced | End::Stopped => None,
        _ => None,
    };
    if let Some(d) = detail {
        sh.set_detail(&rec.device_id, Some(d));
    }
}

/// 첫 프레임을 기다린다(인증 전 유휴 제한). 중지 신호와 명령도 본다.
fn wait_first(sh: &Shared, io: &mut FrameIo, state: ConnState) -> Result<(Header, Vec<u8>), End> {
    let start = Instant::now();
    loop {
        if sh.stop.load(Ordering::Relaxed) {
            return Err(End::Stopped);
        }
        match io.poll(state)? {
            Got::Frame(h, p) => return Ok((h, p)),
            Got::Skipped => {}
            Got::Nothing => {
                if io.frame_start.is_none() && start.elapsed() > sh.opts.timing.first_frame {
                    return Err(End::Proto(ErrorCode::Timeout));
                }
            }
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn session_normal(
    sh: &Arc<Shared>,
    io: &mut FrameIo,
    role: Role,
    rec: &DeviceRecord,
    remote: Option<SocketAddr>,
    rx: &mpsc::Receiver<Cmd>,
    tx: mpsc::Sender<Cmd>,
    conn_id: u64,
    up: &mut Option<(String, u64)>,
) -> End {
    let Some(peer_id) = uuid_to_bytes(&rec.device_id) else {
        return End::Proto(ErrorCode::AuthFailed);
    };
    let dev = rec.device_id.clone();
    if let Err(e) = io.send(
        sh,
        MsgType::DeviceInfo,
        Flags::control(),
        &Message::DeviceInfo(sh.my_device_info()),
    ) {
        return e;
    }
    // 첫 프레임: DEVICE_INFO / UNPAIR / ERROR / BYE만 허용(규격 1.4).
    let mut state = ConnState::NormalFirstFrame;
    let info = loop {
        let (h, payload) = match wait_first(sh, io, state) {
            Ok(x) => x,
            Err(e) => return e,
        };
        if h.sender_id != peer_id {
            return End::Proto(ErrorCode::AuthFailed);
        }
        if !sh.rid_ok(&dev, h.request_id) {
            io.send_error(sh, ErrorCode::RequestIdReused, h.request_id);
            continue;
        }
        let t = MsgType::from_u16(h.msg_type).unwrap_or(MsgType::Error);
        let msg = match Message::decode_frame(t, h.flags, &payload) {
            Ok(m) => m,
            Err(c) => return End::Proto(c),
        };
        match msg {
            Message::DeviceInfo(di) => break di,
            Message::Unpair(u) if !h.flags.is_response() => {
                match handle_peer_unpair(sh, io, rec, &u, h.request_id) {
                    Ok(true) => return End::UnpairedByPeer,
                    Ok(false) => state = ConnState::NormalPreDeviceInfo,
                    Err(e) => return e,
                }
            }
            Message::Bye(b) => return End::PeerBye(b.reason),
            Message::Error(e) => {
                let code = ErrorCode::from_code(e.code).unwrap_or(ErrorCode::Internal);
                if e.fatal || code.is_fatal() {
                    return End::PeerError(code);
                }
                state = ConnState::NormalPreDeviceInfo;
            }
            _ => return End::Proto(ErrorCode::PreAuthType),
        }
    };
    // DEVICE_INFO 검사: 발신자·기기 ID·버전.
    if let Err(c) = info.validate(&peer_id) {
        if c == ErrorCode::VersionUnsupported {
            version_notice(sh, rec);
        }
        return End::Proto(c);
    }
    if crate::appstore::normalize_device_id(&info.device_id) != rec.device_id {
        return End::Proto(ErrorCode::AuthFailed);
    }
    if negotiate((1, 1), (info.proto_min, info.proto_max)).is_err() {
        version_notice(sh, rec);
        return End::Proto(ErrorCode::VersionUnsupported);
    }
    io.authed = true;
    let peer_name = clean_peer_name(&info.name);
    let mut summary = format!(
        "{} {} app {} proto {}-{} features [{}]",
        platform_str(info.platform),
        peer_name.replace(' ', "_"),
        clean_peer_name(&info.app_version).replace(' ', "_"),
        info.proto_min,
        info.proto_max,
        info.features
            .iter()
            .take(32)
            .map(|f| clean_peer_name(f))
            .collect::<Vec<_>>()
            .join(",")
    );
    summary.truncate(300);
    let dialer_is_me = role == Role::Outbound;
    let my_low = sh.my_low(&peer_id);
    let local_ip = io.tls.sock().local_addr().ok().map(|a| a.ip());
    let since = sh.now();
    let entry = ConnEntry {
        id: conn_id,
        device_id: dev.clone(),
        dialer_low: dialer_is_me == my_low,
        since_ms: since,
        tx,
        local_ip,
    };
    if !sh.register_conn(entry) {
        return End::Replaced;
    }
    *up = Some((dev.clone(), since));
    // 마지막 연결 정보 저장(주소는 건 연결이 성공한 주소, 들어온 연결은 광고된 주소를 따로 안다).
    let wall = sh.wall_now();
    let addr_text = (role == Role::Outbound)
        .then(|| remote.map(|a| a.to_string()))
        .flatten();
    let app_version = clean_peer_name(&info.app_version);
    let meta_dev = dev.clone();
    let _ = sh.store.set_link_meta(&meta_dev, |m| {
        m.last_connected_ms = Some(wall);
        m.app_version = Some(app_version.clone());
        if let Some(a) = addr_text {
            m.last_addr = Some(a);
        }
    });
    if let Some(p) = sh.st().peers.get_mut(&dev) {
        p.meta = sh.store.link_meta(&dev);
    }
    sh.push_event(LinkEvent::Connected {
        device_id: dev.clone(),
        summary,
    });
    session_main(sh, io, rec, peer_id, rx, up)
}

fn version_notice(sh: &Shared, rec: &DeviceRecord) {
    let name = clean_peer_name(&rec.name);
    let first = {
        let mut st = sh.st();
        match st.peers.get_mut(&rec.device_id) {
            Some(p) if !p.version_noticed => {
                p.version_noticed = true;
                true
            }
            Some(_) => false,
            None => true,
        }
    };
    if first {
        sh.push_notice(
            "version_mismatch",
            &rec.device_id,
            &name,
            format!("'{name}'의 앱과 이 노트북 앱의 버전이 맞지 않아 연결하지 못했어요. 두 기기의 앱을 모두 최신으로 업데이트해 주세요."),
        );
    }
}

/// 상대가 보낸 UNPAIR를 처리하고 ACK한다(규격 4.7). 기기를 지웠으면 `Ok(true)`.
fn handle_peer_unpair(
    sh: &Arc<Shared>,
    io: &mut FrameIo,
    rec: &DeviceRecord,
    u: &Unpair,
    req_id: u64,
) -> Result<bool, End> {
    u.validate().map_err(End::Proto)?;
    let out = sh
        .store
        .apply_peer_unpair(&rec.device_id, u, sh.wall_now())
        .map_err(|_| End::Proto(ErrorCode::Internal))?;
    // 처리(저장)가 끝난 뒤에 ACK한다.
    let ack = Message::UnpairAck(UnpairAck {
        unpair_id: u.unpair_id.clone(),
        ok: true,
        in_reply_to: req_id,
    });
    io.send(sh, MsgType::Unpair, Flags::control().with_response(), &ack)?;
    match out {
        PeerUnpairOutcome::Removed(r) => {
            sh.peer_unpaired(&r);
            Ok(true)
        }
        PeerUnpairOutcome::Duplicate | PeerUnpairOutcome::Stale => Ok(false),
    }
}

fn session_main(
    sh: &Arc<Shared>,
    io: &mut FrameIo,
    rec: &DeviceRecord,
    peer_id: [u8; 16],
    rx: &mpsc::Receiver<Cmd>,
    _up: &Option<(String, u64)>,
) -> End {
    let t = sh.opts.timing;
    let dev = rec.device_id.clone();
    let mut hb = Heartbeat::new(sh.now(), t.ping_interval, t.dead_after);
    // (보낸 UNPAIR의 unpair_id, request_id, 기다리는 마감 시각 ms)
    let mut awaiting: Option<(String, u64, u64)> = None;
    let mut bad = 0u32;
    loop {
        if sh.stop.load(Ordering::Relaxed) {
            return End::Stopped;
        }
        while let Ok(cmd) = rx.try_recv() {
            match cmd {
                Cmd::Close(e) => return e,
                Cmd::Send(mt, m) => {
                    if let Err(e) = io.send(sh, mt, Flags::control(), &m) {
                        return e;
                    }
                }
                Cmd::Unpair(p) => {
                    let m = Message::Unpair(Unpair {
                        reason: Some("removed_by_user".into()),
                        unpair_id: p.unpair_id.clone(),
                        key_epoch: p.key_epoch,
                    });
                    let sent_at = sh.now();
                    match io.send(sh, MsgType::Unpair, Flags::control(), &m) {
                        Ok(rid) => {
                            awaiting = Some((
                                p.unpair_id,
                                rid,
                                sent_at.saturating_add(t.duration_ms(t.unpair_ack)),
                            ));
                        }
                        Err(e) => return e,
                    }
                }
            }
        }
        let now = sh.now();
        if hb.is_dead(now) {
            return End::PingTimeout;
        }
        if let Some((_, _, deadline)) = &awaiting {
            if now >= *deadline {
                return End::UnpairNoAck;
            }
        }
        if hb.ping_due(now) {
            let nonce = lb_core::util::hex_encode(&rand_bytes::<4>());
            let m = Message::Ping(Ping {
                nonce: nonce.clone(),
                ts: None,
            });
            match io.send(sh, MsgType::Ping, Flags::control(), &m) {
                Ok(rid) => hb.on_ping_sent(now, nonce, rid),
                Err(e) => return e,
            }
        }
        let (h, payload) = match io.poll(ConnState::Authenticated) {
            Err(e) => return e,
            Ok(Got::Nothing) => continue,
            Ok(Got::Skipped) => {
                hb.on_rx(sh.now());
                continue;
            }
            Ok(Got::Frame(h, p)) => (h, p),
        };
        hb.on_rx(sh.now());
        if h.sender_id != peer_id {
            return End::Proto(ErrorCode::AuthFailed);
        }
        if !sh.rid_ok(&dev, h.request_id) {
            io.send_error(sh, ErrorCode::RequestIdReused, h.request_id);
            bad += 1;
            if bad >= MAX_BAD_FRAMES {
                return End::Proto(ErrorCode::RateLimited);
            }
            continue;
        }
        let Some(mt) = MsgType::from_u16(h.msg_type) else {
            continue;
        };
        // 데이터 채널(파일·화면)은 아직 받는 기능이 없다: 본문은 이미 읽어서 버렸다.
        if mt.channel() == lb_core::frame::Channel::Data {
            continue;
        }
        let msg = match Message::decode_frame(mt, h.flags, &payload) {
            Ok(m) => m,
            Err(c) => {
                io.send_error(sh, c, h.request_id);
                bad += 1;
                if bad >= MAX_BAD_FRAMES {
                    return End::Proto(ErrorCode::RateLimited);
                }
                continue;
            }
        };
        match msg {
            Message::Ping(p) => {
                if p.validate().is_err() {
                    io.send_error(sh, ErrorCode::Malformed, h.request_id);
                    bad += 1;
                    continue;
                }
                hb.on_peer_ping(sh.now());
                let pong = Message::Pong(Pong {
                    nonce: p.nonce,
                    in_reply_to: h.request_id,
                    ts: None,
                });
                if let Err(e) = io.send(sh, MsgType::Pong, Flags::control().with_response(), &pong)
                {
                    return e;
                }
            }
            Message::Pong(p) => {
                if hb.on_pong(&p.nonce, p.in_reply_to) {
                    sh.push_event(LinkEvent::PongOk {
                        device_id: dev.clone(),
                    });
                }
            }
            Message::Bye(b) => return End::PeerBye(b.reason),
            Message::Error(e) => {
                let code = ErrorCode::from_code(e.code).unwrap_or(ErrorCode::Internal);
                if e.fatal || code.is_fatal() {
                    return End::PeerError(code);
                }
            }
            Message::DeviceInfo(_) => return End::Proto(ErrorCode::Malformed),
            Message::Unpair(u) => match handle_peer_unpair(sh, io, rec, &u, h.request_id) {
                Ok(true) => return End::UnpairedByPeer,
                Ok(false) => {}
                Err(e) => return e,
            },
            Message::UnpairAck(a) => {
                if let Some((id, rid, _)) = &awaiting {
                    if a.ok && a.unpair_id.eq_ignore_ascii_case(id) && a.in_reply_to == *rid {
                        let _ = sh.store.ack_pending_unpair(id);
                        sh.push_event(LinkEvent::UnpairAcked {
                            device_id: dev.clone(),
                        });
                        return End::UnpairDelivered;
                    }
                }
            }
            // lb/1 연결에서는 받을 수 없는 유형(페어링·중계 키): 4.8의 재전송은 하지 않는다.
            Message::PairRequest(_)
            | Message::PairAccept(_)
            | Message::PairReject(_)
            | Message::PairReveal(_)
            | Message::PairConfirm(_)
            | Message::RelayKey(_)
            | Message::RelayKeyAck(_) => {
                io.send_error(sh, ErrorCode::Malformed, h.request_id);
                bad += 1;
                if bad >= MAX_BAD_FRAMES {
                    return End::Proto(ErrorCode::RateLimited);
                }
            }
            other => {
                let handled = lock(&sh.handler)
                    .clone()
                    .is_some_and(|hd| hd.on_frame(&dev, mt, h.flags, h.request_id, &other));
                if !handled && !h.flags.is_response() {
                    io.send_error(sh, ErrorCode::FeatureUnsupported, h.request_id);
                }
            }
        }
    }
}

/// 내가 해제한 기기가 접속했을 때(또는 내가 걸었을 때): 첫 프레임으로 UNPAIR만 보내고 ACK를 기다린다.
fn session_deliver(sh: &Arc<Shared>, io: &mut FrameIo, p: &PendingUnpair) -> End {
    let Some(peer_id) = uuid_to_bytes(&p.device_id) else {
        return End::Io;
    };
    let m = Message::Unpair(Unpair {
        reason: Some("removed_by_user".into()),
        unpair_id: p.unpair_id.clone(),
        key_epoch: p.key_epoch,
    });
    let rid = match io.send(sh, MsgType::Unpair, Flags::control(), &m) {
        Ok(r) => r,
        Err(e) => return e,
    };
    let start = Instant::now();
    let mut skipped = 0;
    loop {
        if sh.stop.load(Ordering::Relaxed) {
            return End::Stopped;
        }
        if start.elapsed() > sh.opts.timing.unpair_ack {
            return End::UnpairNoAck;
        }
        // 이 연결에서는 DEVICE_INFO·UNPAIR·ERROR·BYE만 오가므로 항상 "첫 프레임" 규칙으로 검사한다.
        let (h, payload) = match io.poll(ConnState::NormalFirstFrame) {
            Err(e) => return e,
            Ok(Got::Frame(h, p)) => (h, p),
            Ok(_) => continue,
        };
        if h.sender_id != peer_id {
            return End::Proto(ErrorCode::AuthFailed);
        }
        let Some(mt) = MsgType::from_u16(h.msg_type) else {
            continue;
        };
        match Message::decode_frame(mt, h.flags, &payload) {
            Ok(Message::UnpairAck(a)) => {
                if a.ok && a.unpair_id.eq_ignore_ascii_case(&p.unpair_id) && a.in_reply_to == rid {
                    let _ = sh.store.ack_pending_unpair(&p.unpair_id);
                    sh.push_event(LinkEvent::UnpairAcked {
                        device_id: p.device_id.clone(),
                    });
                    return End::UnpairDelivered;
                }
            }
            Ok(Message::Bye(b)) => return End::PeerBye(b.reason),
            Ok(Message::Error(e)) => {
                return End::PeerError(ErrorCode::from_code(e.code).unwrap_or(ErrorCode::Internal))
            }
            Ok(Message::DeviceInfo(_)) => {
                // 상대는 우리가 해제한 줄 모르고 DEVICE_INFO부터 보낸다. 무시한다(몇 번까지만).
                skipped += 1;
                if skipped > 3 {
                    return End::Proto(ErrorCode::Malformed);
                }
            }
            Ok(Message::Unpair(u)) if !h.flags.is_response() => {
                // 서로 해제한 경우: 상대의 UNPAIR에도 ACK만 한다(기록·중복 제거는 저장소가 한다).
                if u.validate().is_err() {
                    return End::Proto(ErrorCode::Malformed);
                }
                let _ = sh.store.apply_peer_unpair(&p.device_id, &u, sh.wall_now());
                let ack = Message::UnpairAck(UnpairAck {
                    unpair_id: u.unpair_id.clone(),
                    ok: true,
                    in_reply_to: h.request_id,
                });
                if let Err(e) = io.send(sh, MsgType::Unpair, Flags::control().with_response(), &ack)
                {
                    return e;
                }
            }
            Ok(_) | Err(_) => return End::Proto(ErrorCode::Malformed),
        }
    }
}

/// 상대가 먼저 해제해서 내가 이미 지운 기기가 UNPAIR를 다시 보냈을 때: ACK만 한다(규격 4.7-7).
fn session_ack_only(sh: &Arc<Shared>, io: &mut FrameIo, a: &crate::appstore::AckOnlyPeer) -> End {
    let Some(peer_id) = uuid_to_bytes(&a.device_id) else {
        return End::Io;
    };
    let (h, payload) = match wait_first(sh, io, ConnState::NormalFirstFrame) {
        Ok(x) => x,
        Err(e) => return e,
    };
    if h.sender_id != peer_id {
        return End::Proto(ErrorCode::AuthFailed);
    }
    let Some(mt) = MsgType::from_u16(h.msg_type) else {
        return End::Proto(ErrorCode::NotPaired);
    };
    match Message::decode_frame(mt, h.flags, &payload) {
        Ok(Message::Unpair(u)) if !h.flags.is_response() => {
            if u.validate().is_err() {
                return End::Proto(ErrorCode::Malformed);
            }
            if sh
                .store
                .apply_peer_unpair(&a.device_id, &u, sh.wall_now())
                .is_err()
            {
                return End::Proto(ErrorCode::Internal);
            }
            let ack = Message::UnpairAck(UnpairAck {
                unpair_id: u.unpair_id,
                ok: true,
                in_reply_to: h.request_id,
            });
            match io.send(sh, MsgType::Unpair, Flags::control().with_response(), &ack) {
                Ok(_) => End::AckedOnly,
                Err(e) => e,
            }
        }
        // 이미 해제된 기기가 다른 것을 보내면 해제됐음을 알린다.
        _ => End::Proto(ErrorCode::NotPaired),
    }
}

// ───────────────────────── 거는 쪽(재연결) ─────────────────────────

struct Target {
    device_id: String,
    fp: [u8; 32],
    addrs: Vec<SocketAddr>,
}

impl Shared {
    /// 지금 걸어도 되는 기기 목록을 고르고 "거는 중"으로 표시한다. 규칙: 작은 쪽은 바로, 큰 쪽은 유예 뒤.
    fn take_due_targets(&self) -> Vec<Target> {
        let now = self.now();
        let t = self.opts.timing;
        let grace = t.duration_ms(t.dial_grace);
        let mut out = Vec::new();
        let mut st = self.st();
        let discovered = st.discovered.clone();
        for (id, p) in st.peers.iter_mut() {
            if p.connected.is_some() || p.dialing || p.connecting > 0 || now < p.next_attempt_ms {
                continue;
            }
            if !self.my_low(&p.id_bytes) && now.saturating_sub(p.since_ms) < grace {
                continue;
            }
            let mut addrs: Vec<SocketAddr> = discovered.get(id).cloned().unwrap_or_default();
            if let Some(a) = p
                .meta
                .last_addr
                .as_deref()
                .and_then(|a| a.parse::<SocketAddr>().ok())
            {
                if self.ip_ok(a.ip()) && !addrs.contains(&a) {
                    addrs.push(a);
                }
            }
            addrs.truncate(4);
            if addrs.is_empty() {
                continue;
            }
            p.dialing = true;
            out.push(Target {
                device_id: id.clone(),
                fp: p.fp,
                addrs,
            });
        }
        out
    }

    fn dial_done(&self, device_id: &str, established: bool, err: Option<String>) {
        let now = self.now();
        let t = self.opts.timing;
        let mut st = self.st();
        if let Some(p) = st.peers.get_mut(device_id) {
            p.dialing = false;
            if !established {
                p.attempts = p.attempts.saturating_add(1);
                p.next_attempt_ms = now.saturating_add(backoff_ms(
                    p.attempts - 1,
                    t.duration_ms(t.backoff_base),
                    t.duration_ms(t.backoff_max),
                    rand_bytes::<1>()[0],
                ));
                if p.detail.is_none() || err.is_some() {
                    p.detail = err;
                }
            }
        }
    }
}

/// 주소를 차례로 시도해 첫 TLS 연결에서 `run_conn`을 돌린다. 반환: (연결이 성립했는지, 실패 설명).
fn dial(sh: &Arc<Shared>, tg: &Target) -> (bool, Option<String>) {
    let t = sh.opts.timing;
    let mut last_err = None;
    for addr in &tg.addrs {
        if sh.stop.load(Ordering::Relaxed) {
            break;
        }
        let tcp = match TcpStream::connect_timeout(addr, t.connect) {
            Ok(s) => s,
            Err(_) => {
                last_err = Some(
                    "같은 Wi-Fi에서 상대의 응답이 없어요(꺼져 있거나 앱이 닫혀 있을 수 있어요)."
                        .to_string(),
                );
                continue;
            }
        };
        tcp.set_nodelay(true).ok();
        let cfg = match client_config(&sh.id, tg.fp) {
            Ok(c) => c,
            Err(_) => return (false, Some("보안 연결을 준비하지 못했어요.".into())),
        };
        let Ok(name) = ServerName::try_from("linkbridge.local") else {
            return (false, None);
        };
        let Ok(conn) = ClientConnection::new(cfg, name) else {
            return (false, None);
        };
        let mut tls = StreamOwned::new(conn, tcp);
        let deadline = Instant::now() + t.handshake;
        if drive_handshake(&mut tls, deadline, &sh.stop).is_err()
            || tls.conn.alpn_protocol() != Some(ALPN_LB)
        {
            last_err = Some("상대와 보안 연결을 맺지 못했어요. 폰에서 이 노트북을 지웠거나 다시 등록이 필요할 수 있어요.".to_string());
            continue;
        }
        let tls = Tls::Client(Box::new(tls));
        let Some(fp) = tls.peer_fp() else {
            continue;
        };
        if fp != tg.fp {
            continue;
        }
        let class = sh
            .store
            .classify_fp(&fp, sh.wall_now())
            .unwrap_or(FpClass::Unknown);
        let out = run_conn(sh, tls, Role::Outbound, class, Some(*addr), Some(tg.fp));
        return (out.established, None);
    }
    (false, last_err)
}

fn dialer_loop(sh: Arc<Shared>) {
    let mut last_ip_epoch_sync = Instant::now();
    sh.sync_targets();
    while !sh.stop.load(Ordering::Relaxed) {
        std::thread::sleep(Duration::from_millis(200));
        if last_ip_epoch_sync.elapsed() >= Duration::from_secs(1) {
            sh.sync_targets();
            last_ip_epoch_sync = Instant::now();
        }
        for tg in sh.take_due_targets() {
            if sh.dials.fetch_add(1, Ordering::SeqCst) >= MAX_DIALS
                || sh.threads.fetch_add(1, Ordering::SeqCst) >= MAX_CONN_THREADS
            {
                sh.dials.fetch_sub(1, Ordering::SeqCst);
                // threads는 조건 평가 순서상 증가하지 않았을 수 있다: 증가했을 때만 되돌린다.
                if sh.threads.load(Ordering::SeqCst) > MAX_CONN_THREADS {
                    sh.threads.fetch_sub(1, Ordering::SeqCst);
                }
                sh.dial_done(&tg.device_id, true, None);
                continue;
            }
            let sh2 = sh.clone();
            let id = tg.device_id.clone();
            let spawned = std::thread::Builder::new()
                .name("lb-link-out".into())
                .spawn(move || {
                    let (ok, err) = dial(&sh2, &tg);
                    sh2.dial_done(&tg.device_id, ok, err);
                    sh2.dials.fetch_sub(1, Ordering::SeqCst);
                    sh2.threads.fetch_sub(1, Ordering::SeqCst);
                });
            if spawned.is_err() {
                sh.dials.fetch_sub(1, Ordering::SeqCst);
                sh.threads.fetch_sub(1, Ordering::SeqCst);
                sh.dial_done(&id, false, None);
            }
        }
    }
}

// ───────────────────────── 탐색·광고(mDNS)와 주소 변경 ─────────────────────────

impl Shared {
    /// mDNS로 본 서비스가 등록된(또는 보류 중인) 기기인지 TXT `id`·`fp` 앞부분으로 후보를 고른다.
    /// 이 값은 보안 수단이 아니다(3.2): 실제 확인은 TLS 지문 고정이 한다.
    fn on_discovered(
        &self,
        fullname: &str,
        id8: &str,
        fp_prefix: &str,
        addrs: Vec<IpAddr>,
        port: u16,
    ) {
        if id8.len() < 8 || fp_prefix.len() < 8 {
            return;
        }
        let fp_prefix = fp_prefix.to_ascii_lowercase();
        let now = self.now();
        let found = {
            let mut st = self.st();
            let target = st
                .peers
                .iter()
                .find(|(id, p)| {
                    lb_core::txt::id_prefix(id).as_deref() == Some(&id8.to_ascii_lowercase())
                        && lb_core::util::hex_encode(&p.fp).starts_with(&fp_prefix)
                })
                .map(|(id, _)| id.clone());
            let Some(dev) = target else { return };
            let socks: Vec<SocketAddr> = addrs
                .into_iter()
                .filter(|ip| self.ip_ok(*ip))
                .map(|ip| SocketAddr::new(ip, port))
                .collect();
            if socks.is_empty() {
                return;
            }
            let changed = st.discovered.get(&dev) != Some(&socks);
            st.fullnames.insert(fullname.to_string(), dev.clone());
            st.discovered.insert(dev.clone(), socks.clone());
            if changed {
                // 새로 나타났거나 주소가 바뀌었다: 기다리던 재시도를 앞당긴다(IP 변경 대응).
                if let Some(p) = st.peers.get_mut(&dev) {
                    if p.connected.is_none() {
                        p.attempts = 0;
                        p.next_attempt_ms = now;
                    }
                }
            }
            (dev, socks[0], changed)
        };
        let (dev, first, changed) = found;
        if changed {
            let a = first.to_string();
            if self
                .store
                .set_link_meta(&dev, |m| m.last_addr = Some(a.clone()))
                .is_ok()
            {
                if let Some(p) = self.st().peers.get_mut(&dev) {
                    p.meta.last_addr = Some(a);
                }
            }
        }
    }

    fn on_service_removed(&self, fullname: &str) {
        let mut st = self.st();
        if let Some(dev) = st.fullnames.remove(fullname) {
            st.discovered.remove(&dev);
        }
    }

    /// 이 노트북의 네트워크 주소가 바뀌었는지 본다. 바뀌었으면 옛 주소로 묶인 연결을 정리하고 재시도를 앞당긴다.
    fn net_changed(&self, new_ip: Option<IpAddr>) -> bool {
        let mut cur = lock(&self.local_ip);
        if *cur == new_ip {
            return false;
        }
        *cur = new_ip;
        drop(cur);
        let now = self.now();
        let mut st = self.st();
        for c in st.conns.values() {
            if c.local_ip.is_some() && c.local_ip != new_ip {
                let _ = c.tx.send(Cmd::Close(End::NetworkChanged));
            }
        }
        st.discovered.clear();
        st.fullnames.clear();
        for p in st.peers.values_mut() {
            if p.connected.is_none() {
                p.attempts = 0;
                p.next_attempt_ms = now;
                p.since_ms = now;
            }
        }
        true
    }
}

fn discovery_loop(sh: Arc<Shared>) {
    let o = &sh.opts;
    let mut adv: Option<(Advertiser, bool)> = None; // (광고, 광고한 pairing 값)
    let mut browser: Option<(ServiceDaemon, mdns_sd::Receiver<ServiceEvent>)> = None;
    let mut next_adv_try = Instant::now();
    let mut next_browse_try = Instant::now();
    let mut next_net = Instant::now();
    *lock(&sh.local_ip) = detect_local_ip();
    let fp_hex = sh.id.fingerprint_hex();
    while !sh.stop.load(Ordering::Relaxed) {
        std::thread::sleep(Duration::from_millis(100));
        if Instant::now() >= next_net {
            next_net = Instant::now() + o.timing.net_check;
            if sh.net_changed(detect_local_ip()) {
                // 주소가 바뀌었다: 광고·탐색을 새 주소로 다시 시작한다.
                adv = None;
                if let Some((d, _)) = browser.take() {
                    let _ = d.shutdown();
                }
                next_adv_try = Instant::now();
                next_browse_try = Instant::now();
            }
        }
        // 광고: 페어링 모드 여부가 바뀌면 TXT `m`을 바꿔 다시 등록한다.
        if o.advertise_mdns {
            let pairing = lock(&sh.door).as_ref().is_some_and(|d| d.is_active());
            let stale = adv.as_ref().is_some_and(|(_, p)| *p != pairing);
            if stale {
                adv = None;
            }
            if adv.is_none() && Instant::now() >= next_adv_try {
                let params = TxtParams {
                    device_id: &sh.my_id_str,
                    fp_hex: &fp_hex,
                    name: &sh.my_name,
                    platform: platform_str(sh.platform),
                    pairing,
                    features: &[],
                    relay_enabled: false,
                };
                match Advertiser::start_with(&params, sh.port) {
                    Ok(a) => adv = Some((a, pairing)),
                    Err(_) => next_adv_try = Instant::now() + Duration::from_secs(5),
                }
            }
            sh.st().advertising = adv.is_some();
        }
        // 탐색: 연결되지 않은 기기가 있을 때만 켠다(규격 3.3: 연결이 성립하면 탐색을 멈춘다).
        if o.browse_mdns {
            let want = sh.any_unconnected();
            if want && browser.is_none() && Instant::now() >= next_browse_try {
                match ServiceDaemon::new().and_then(|d| d.browse(SERVICE_TYPE).map(|r| (d, r))) {
                    Ok(b) => browser = Some(b),
                    Err(_) => next_browse_try = Instant::now() + Duration::from_secs(5),
                }
            } else if !want {
                if let Some((d, _)) = browser.take() {
                    let _ = d.shutdown();
                }
            }
            sh.st().browsing = browser.is_some();
            if let Some((_, rx)) = &browser {
                for _ in 0..32 {
                    match rx.try_recv() {
                        Ok(ServiceEvent::ServiceResolved(info)) => {
                            let id = info.get_property_val_str("id").unwrap_or("").to_string();
                            let fp = info.get_property_val_str("fp").unwrap_or("").to_string();
                            if id == lb_core::txt::id_prefix(&sh.my_id_str).unwrap_or_default() {
                                continue; // 나 자신
                            }
                            let addrs: Vec<IpAddr> = info.get_addresses().iter().copied().collect();
                            sh.on_discovered(info.get_fullname(), &id, &fp, addrs, info.get_port());
                        }
                        Ok(ServiceEvent::ServiceRemoved(_, fullname)) => {
                            sh.on_service_removed(&fullname)
                        }
                        Ok(_) => {}
                        Err(_) => break,
                    }
                }
            }
        }
    }
    drop(adv);
    if let Some((d, _)) = browser.take() {
        let _ = d.shutdown();
    }
    let mut st = sh.st();
    st.advertising = false;
    st.browsing = false;
}

// ───────────────────────── 엔진(공개 API) ─────────────────────────

pub struct LinkEngine {
    sh: Arc<Shared>,
    threads: Mutex<Vec<std::thread::JoinHandle<()>>>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
pub struct UnpairReport {
    /// 등록 기기였고 이 노트북에서 지웠는지.
    pub removed: bool,
    /// 상대가 연결돼 있어 지금 UNPAIR를 보냈는지(아니면 상대가 다시 연결할 때 전한다).
    pub sent_now: bool,
}

fn bind_listener(port: u16) -> Result<TcpListener, String> {
    const ERR: &str = "폰이 접속할 네트워크 포트를 열지 못했어요. 보안 프로그램이나 다른 프로그램이 막고 있을 수 있어요.";
    if port != 0 {
        return TcpListener::bind(("0.0.0.0", port)).map_err(|_| ERR.to_string());
    }
    TcpListener::bind(("0.0.0.0", PREFERRED_PORT))
        .or_else(|_| TcpListener::bind(("0.0.0.0", 0)))
        .map_err(|_| ERR.to_string())
}

impl LinkEngine {
    /// 상시 연결을 시작한다: 포트 열기, mDNS 광고·탐색, 재연결 시작.
    pub fn start(store: Arc<AppStore>, opts: LinkOptions) -> Result<LinkEngine, String> {
        Self::start_with_clocks(
            store,
            opts,
            Arc::new(MonotonicClock::new()),
            Arc::new(SystemClock),
        )
    }

    /// 시험용: 한 시계를 타이머와 화면 시각에 함께 쓴다.
    pub fn start_with_clock(
        store: Arc<AppStore>,
        opts: LinkOptions,
        clock: Arc<dyn Clock + Send + Sync>,
    ) -> Result<LinkEngine, String> {
        Self::start_with_clocks(store, opts, clock.clone(), clock)
    }

    pub fn start_with_clocks(
        store: Arc<AppStore>,
        opts: LinkOptions,
        clock: Arc<dyn Clock + Send + Sync>,
        wall: Arc<dyn Clock + Send + Sync>,
    ) -> Result<LinkEngine, String> {
        let (id, my_id_str, my_name) =
            store.load_or_create_identity(&crate::appstore::default_device_name())?;
        let my_id = uuid_to_bytes(&my_id_str)
            .ok_or_else(|| crate::appstore::ERR_IDENTITY_BROKEN.to_string())?;
        let id = Arc::new(id);
        let sec_err = || "보안 연결을 준비하지 못했어요.".to_string();
        let store2 = store.clone();
        let wall2 = wall.clone();
        let allow: crate::tls::AllowFn = Arc::new(move |fp| {
            !matches!(
                store2.classify_fp(fp, wall2.now_ms()),
                Ok(FpClass::Unknown) | Err(_)
            )
        });
        let lb_cfg = lb_server_config(&id, allow).map_err(|_| sec_err())?;
        let pair_cfg = pair_server_config(&id).map_err(|_| sec_err())?;
        let listener = bind_listener(opts.port)?;
        let net_err = || "네트워크 포트를 준비하지 못했어요.".to_string();
        listener.set_nonblocking(true).map_err(|_| net_err())?;
        let port = listener.local_addr().map_err(|_| net_err())?.port();
        let ids = store.request_ids()?;
        let _ = store.purge_expired(wall.now_ms());
        let platform = if cfg!(target_os = "macos") {
            Platform::Macos
        } else {
            Platform::Windows
        };
        let sh = Arc::new(Shared {
            store,
            id,
            my_id,
            my_id_str,
            my_name,
            platform,
            opts,
            clock,
            wall,
            stop: AtomicBool::new(false),
            stop_reason: Mutex::new("shutdown".into()),
            ids,
            lb_cfg,
            pair_cfg,
            port,
            st: Mutex::new(State {
                peers: HashMap::new(),
                conns: HashMap::new(),
                discovered: HashMap::new(),
                fullnames: HashMap::new(),
                handshaking: Vec::new(),
                notices: VecDeque::new(),
                events: VecDeque::new(),
                next_event: 1,
                next_notice: 1,
                advertising: false,
                browsing: false,
                last_sync_ms: None,
            }),
            door: Mutex::new(None),
            handler: Mutex::new(None),
            threads: AtomicUsize::new(0),
            dials: AtomicUsize::new(0),
            next_conn: AtomicU64::new(0),
            local_ip: Mutex::new(None),
        });
        let mut handles = Vec::new();
        let spawn_err = || "연결 서버를 시작하지 못했어요.".to_string();
        {
            let sh2 = sh.clone();
            handles.push(
                std::thread::Builder::new()
                    .name("lb-link-accept".into())
                    .spawn(move || accept_loop(sh2, listener))
                    .map_err(|_| spawn_err())?,
            );
        }
        {
            let sh2 = sh.clone();
            handles.push(
                std::thread::Builder::new()
                    .name("lb-link-dial".into())
                    .spawn(move || dialer_loop(sh2))
                    .map_err(|_| spawn_err())?,
            );
        }
        {
            let sh2 = sh.clone();
            handles.push(
                std::thread::Builder::new()
                    .name("lb-link-disc".into())
                    .spawn(move || discovery_loop(sh2))
                    .map_err(|_| spawn_err())?,
            );
        }
        Ok(LinkEngine {
            sh,
            threads: Mutex::new(handles),
        })
    }

    /// 접속을 받는 포트(평상시 `lb/1`과 페어링 `lb-pair/1`이 같이 쓴다).
    pub fn port(&self) -> u16 {
        self.sh.port
    }

    /// mDNS 광고가 켜져 있는지.
    pub fn advertising(&self) -> bool {
        self.sh.st().advertising
    }

    /// 이 노트북 인증서 지문(hex 64자).
    pub fn fingerprint_hex(&self) -> String {
        self.sh.id.fingerprint_hex()
    }

    pub fn device_id(&self) -> String {
        self.sh.my_id_str.clone()
    }

    /// 페어링 모드가 켜지면 `lb-pair/1` 접속을 넘길 문을 단다(`PairSession::start_attached`의 [`door`](crate::pair::PairSession::door)).
    pub fn attach_pairing(&self, door: PairDoor) {
        *lock(&self.sh.door) = Some(door);
    }

    pub fn detach_pairing(&self) {
        *lock(&self.sh.door) = None;
    }

    /// 핵심이 모르는 메시지를 받으면 넘길 처리기(기능이 붙는 자리).
    pub fn set_handler(&self, h: Option<Arc<dyn FrameHandler>>) {
        *lock(&self.sh.handler) = h;
    }

    /// 저장소가 바뀐 뒤(등록·삭제) 대상 목록을 바로 맞춘다.
    pub fn refresh(&self) {
        self.sh.sync_targets();
    }

    /// 등록된 기기에게 메시지를 보낸다(연결돼 있을 때만). 반환 후 실제 전송은 연결 스레드가 한다.
    pub fn send(&self, device_id: &str, t: MsgType, msg: Message) -> Result<(), String> {
        let id = crate::appstore::normalize_device_id(device_id);
        let st = self.sh.st();
        let c = st
            .conns
            .values()
            .find(|c| c.device_id == id)
            .ok_or_else(|| "그 기기와 지금 연결돼 있지 않아요.".to_string())?;
        c.tx.send(Cmd::Send(t, msg))
            .map_err(|_| "연결이 방금 끊겼어요.".to_string())
    }

    /// 상대 서버 주소를 알려 준다(수동 입력·시험). 다음 재시도에 쓴다.
    pub fn set_peer_addr(&self, device_id: &str, addr: SocketAddr) -> Result<(), String> {
        let id = crate::appstore::normalize_device_id(device_id);
        if !self.sh.ip_ok(addr.ip()) {
            return Err("같은 Wi-Fi(사설) 주소만 쓸 수 있어요.".into());
        }
        if !self.sh.store.has_device(&id)? {
            return Err("등록되지 않은 기기예요.".into());
        }
        let a = addr.to_string();
        self.sh
            .store
            .set_link_meta(&id, |m| m.last_addr = Some(a.clone()))?;
        self.sh.sync_targets();
        let now = self.sh.now();
        if let Some(p) = self.sh.st().peers.get_mut(&id) {
            p.meta.last_addr = Some(a);
            p.attempts = 0;
            p.next_attempt_ms = now;
        }
        Ok(())
    }

    /// 기기를 지우고 상대에게 해제(UNPAIR)를 알린다(규격 4.7). 상대가 연결돼 있으면 바로 보내 ACK를 받고,
    /// 아니면 보류로 남겨 상대가 다시 연결할 때 첫 프레임으로 전한다(30일).
    pub fn unpair(&self, device_id: &str) -> Result<UnpairReport, String> {
        let id = crate::appstore::normalize_device_id(device_id);
        let Some(p) = self
            .sh
            .store
            .remove_device_with_unpair(&id, self.sh.wall_now())?
        else {
            return Ok(UnpairReport {
                removed: false,
                sent_now: false,
            });
        };
        let _ = self
            .sh
            .store
            .set_link_meta(&id, |m| *m = Default::default());
        let sent_now = {
            let st = self.sh.st();
            st.conns
                .values()
                .find(|c| c.device_id == id)
                .is_some_and(|c| c.tx.send(Cmd::Unpair(p.clone())).is_ok())
        };
        self.sh.sync_targets();
        Ok(UnpairReport {
            removed: true,
            sent_now,
        })
    }

    /// 화면용 상태.
    pub fn status(&self) -> LinkStatus {
        self.sh.sync_targets();
        let now = self.sh.now();
        let wall_now = self.sh.wall_now();
        let t = self.sh.opts.timing;
        let search = t.duration_ms(t.search_window);
        let st = self.sh.st();
        let mut peers: Vec<PeerView> = st
            .peers
            .iter()
            .filter(|(_, p)| !p.pending_only)
            .map(|(id, p)| peer_view(id, p, now, search))
            .collect();
        peers.sort_by(|a, b| a.name.cmp(&b.name).then(a.device_id.cmp(&b.device_id)));
        let mut pending: Vec<PendingView> = st
            .peers
            .iter()
            .filter(|(_, p)| p.pending_only)
            .map(|(id, p)| PendingView {
                device_id: id.clone(),
                name: p.name.clone(),
                since_ms: p.meta.last_connected_ms.unwrap_or(wall_now),
            })
            .collect();
        pending.sort_by(|a, b| a.device_id.cmp(&b.device_id));
        LinkStatus {
            port: self.sh.port,
            advertising: st.advertising,
            browsing: st.browsing,
            peers,
            pending_unpair: pending,
            notices: st.notices.iter().cloned().collect(),
            active_threads: self.sh.threads.load(Ordering::SeqCst),
        }
    }

    pub fn dismiss_notice(&self, id: u64) {
        self.sh.st().notices.retain(|n| n.id != id);
    }

    /// `seq` 이후의 이벤트와 다음에 물을 번호.
    pub fn events_since(&self, seq: u64) -> (Vec<LinkEvent>, u64) {
        let st = self.sh.st();
        let ev = st
            .events
            .iter()
            .filter(|(n, _)| *n >= seq)
            .map(|(_, e)| e.clone())
            .collect();
        (ev, st.next_event)
    }

    /// 연결 처리 스레드 수(시험·진단).
    pub fn active_threads(&self) -> usize {
        self.sh.threads.load(Ordering::SeqCst)
    }

    /// 멈춘다: 연결마다 BYE(`reason`)를 보내고, 포트·광고·탐색·스레드를 모두 정리한다.
    pub fn shutdown(&self, reason: &str) {
        *lock(&self.sh.stop_reason) = reason.to_string();
        self.sh.stop.store(true, Ordering::SeqCst);
        for h in std::mem::take(&mut *lock(&self.threads)) {
            let _ = h.join();
        }
        let end = Instant::now() + Duration::from_secs(5);
        while self.sh.threads.load(Ordering::SeqCst) > 0 && Instant::now() < end {
            std::thread::sleep(Duration::from_millis(20));
        }
    }
}

impl Drop for LinkEngine {
    fn drop(&mut self) {
        self.shutdown("shutdown");
    }
}

fn peer_view(id: &str, p: &PeerRt, now: u64, search_ms: u64) -> PeerView {
    let waiting_ms = now.saturating_sub(p.since_ms);
    let (state, text) = if p.connected.is_some() {
        (LinkState::Connected, "연결됨".to_string())
    } else if p.connecting > 0 || p.dialing {
        (LinkState::Connecting, "연결하는 중이에요".to_string())
    } else if waiting_ms < search_ms {
        (
            LinkState::Searching,
            "같은 Wi-Fi에서 찾는 중이에요".to_string(),
        )
    } else {
        (
            LinkState::Disconnected,
            "꺼져 있거나 같은 Wi-Fi에서 못 찾았어요".to_string(),
        )
    };
    let retry = (p.connected.is_none() && p.next_attempt_ms > now)
        .then(|| (p.next_attempt_ms - now).div_ceil(1000));
    PeerView {
        device_id: id.to_string(),
        name: p.name.clone(),
        state,
        text,
        detail: p.detail.clone(),
        last_connected_ms: p.meta.last_connected_ms,
        peer_app_version: p.meta.app_version.clone(),
        connected_since_ms: None,
        attempts: p.attempts,
        retry_in_secs: retry,
    }
}

#[cfg(test)]
#[path = "link_tests.rs"]
mod tests;
