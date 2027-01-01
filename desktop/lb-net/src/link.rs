//! 평상시 상시 연결(ALPN `lb/1`)의 서버·클라이언트·재연결(규격 1.4, 2.2, 3장, 4.6~4.7, 8장, 11장).
//!
//! * **한 포트·ALPN 분기**(규격 3.1): 접속은 이 모듈의 서버 하나가 받고 TLS ClientHello의 ALPN을 보고
//!   `lb/1`은 여기서, `lb-pair/1`은 페어링 모드의 [`PairDoor`]로 넘긴다. 같은 포트·같은 mDNS 광고다.
//! * **지문 고정 = 등록된 기기 목록**: 핸드셰이크 단계에서 목록에 없는 지문은 끊고(프레임을 읽지 않는다),
//!   해제했고 UNPAIR가 아직 전달되지 않은(보류) 기기의 지문은 받아서 **첫 프레임으로 UNPAIR만** 보낸다.
//! * **누가 먼저 거는가**(규격 3.3 "누가 먼저 거는가"): `device_id`(16바이트)가 **작은 쪽**이 상대를 발견하는
//!   즉시 건다. **큰 쪽은 상대를 알고도 [`LinkTiming::dial_grace`](10초) 동안 연결이 없을 때만** 건다.
//!   동시에 두 연결이 생기면 [`duplicate_winner`] 규칙으로 양쪽이 같은 연결을 남긴다.
//! * 연결마다 스레드 하나, 모든 소켓에 핸드셰이크·헤더·본문·유휴 시간 제한과 읽기 한도, 스레드 상한이 있다.
//!   시간 판단(PING 45초, 재연결 백오프 등)은 주입 가능한 시계([`Clock`])로 센다.
//! * 개인키·중계 키·세션 비밀은 로그·상태에 넣지 않는다.
use crate::appstore::{AppStore, DeviceRecord, FpClass, PeerUnpairOutcome, PendingUnpair};
use crate::cert::{spki_of_cert, Identity};
use crate::mdns::{Advertiser, TxtParams};
use crate::netsel;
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
use lb_os::sockwait::Waker;
use mdns_sd::{DaemonEvent, ServiceDaemon, ServiceEvent};
use rustls::pki_types::ServerName;
use rustls::server::Acceptor;
use rustls::{ClientConnection, ServerConnection, StreamOwned};
use serde::Serialize;
use std::collections::{HashMap, VecDeque};
use std::io::{Read, Write};
use std::net::{IpAddr, SocketAddr, TcpListener, TcpStream};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::{
    atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering},
    mpsc, Arc, Mutex, MutexGuard,
};
use std::time::{Duration, Instant};

/// 평상시·페어링이 함께 쓰는 선호 포트(규격 3.1). 사용 중이면 임의 포트.
pub const PREFERRED_PORT: u16 = crate::pair::PREFERRED_PORT;
/// 연결 처리 스레드 상한(들어온 연결 + 우리가 건 연결 합계). 넘는 새 접속은 TLS 전에 끊는다.
pub const MAX_CONN_THREADS: usize = 24;
/// ClientHello·TLS 핸드셰이크가 진행 중인 접속 상한(종류를 가리기 전의 전체)과 같은 IP 상한.
/// 규격 1.4 표와 같은 값(6개·같은 IP 2개)이다. 근거: 등록 기기가 최대 8대이고 각자 재연결·중복 연결이
/// 겹칠 수 있으며, 슬롯을 오래 쥐는 접속은 첫 바이트 3초·핸드셰이크 10초 제한이 끊는다.
const MAX_HANDSHAKING: usize = 6;
const MAX_HANDSHAKING_PER_IP: usize = 2;
/// 같은 포트로 오는 `lb-pair/1` 핸드셰이크 상한(규격 1.4: 최대 2개·같은 IP 1개).
const MAX_PAIR_HANDSHAKING: usize = 2;
/// ClientHello로 읽는 바이트 상한(규격 1.4). 정상 ClientHello는 1 KiB 안팎이며 이보다 크면 끊는다.
pub const MAX_CLIENT_HELLO_BYTES: usize = 16 * 1024;
/// 상대가 request_id를 거절했을 때 우리 카운터를 건너뛰는 크기.
const RID_JUMP: u64 = 1 << 20;
/// 정상 PING을 받아 주는 속도: 이 시간 안에 이 개수까지. 넘는 PING은 응답하지 않고 잘못된 프레임으로 센다.
const PING_WINDOW_MS: u64 = 5_000;
const PING_MAX_IN_WINDOW: usize = 10;
/// 잘못된 프레임을 세는 창(이 시간이 지나면 처음부터 다시 센다).
const BAD_WINDOW_MS: u64 = 60_000;
/// 인증 전(DEVICE_INFO 이전)에 받아 줄 수 있는 비치명 프레임 수(그 이상이면 끊는다).
const MAX_PREAUTH_FRAMES: u32 = 4;
/// 벽시계와 단조시계의 차이가 이만큼 벌어지면 잠자기에서 깬 것으로 본다.
const RESUME_GAP_MS: u64 = 5_000;
/// 동시에 우리가 걸고 있는 연결 상한.
const MAX_DIALS: usize = 8;
/// 읽기 버퍼 상한: 헤더 + 데이터 프레임 최대 1 MiB + 한 번 읽은 덩어리 여유.
const RBUF_CAP: usize = HEADER_LEN + 1024 * 1024 + 32 * 1024;
/// 한 연결에서 잘못된(비치명) 프레임이 이만큼 쌓이면 끊는다.
const MAX_BAD_FRAMES: u32 = 20;
/// 소켓 대기 조각. 중지·명령·PING 시각을 이 간격으로 확인한다.
const SLICE: Duration = Duration::from_millis(100);
/// 화면 공유 중 읽기 조각(보낼 영상이 기다리는 시간을 줄인다).
/// 보내기 버퍼를 작게 묶는다. 운영체제가 영상 몇 장을 통째로 쌓아 두면 화면이 0.5초씩 늦다가 한꺼번에 몰려 온다.
/// 작게 묶으면 와이파이가 못 따라갈 때 쓰기가 바로 막히고, 화면 보내는 쪽이 오래된 장을 건너뛰고 최신 장만 보낸다.
const SEND_BUF: usize = 128 * 1024;

fn limit_send_buffer(tcp: &TcpStream) {
    let _ = socket2::SockRef::from(tcp).set_send_buffer_size(SEND_BUF);
}

/// 소리를 보내는 동안의 보내기 버퍼. 소리 조각 앞에 줄 설 수 있는 영상이 이 버퍼와 조각 하나([`SCREEN_PART`])를 넘지 않는다.
const AUDIO_SEND_BUF: usize = 64 * 1024;
/// 소리를 보내는 동안 영상 한 장을 나눠 보내는 조각 크기(`SCREEN_PART`).
const SCREEN_PART: usize = 16 * 1024;
/// 폰이 `SCREEN_PART`를 이어 붙일 수 있다는 기능 이름.
pub const SCREEN_PARTS_FEATURE: &str = "screen_parts";

/// 영상 본문을 `SCREEN_PART` 본문들로 나눈다. 첫 바이트: 1 = 첫 조각, 2 = 마지막 조각.
fn screen_parts(body: &[u8]) -> impl Iterator<Item = Vec<u8>> + '_ {
    let n = body.len().div_ceil(SCREEN_PART);
    body.chunks(SCREEN_PART).enumerate().map(move |(i, c)| {
        let mut v = Vec::with_capacity(c.len() + 1);
        v.push(u8::from(i == 0) | (u8::from(i + 1 == n) << 1));
        v.extend_from_slice(c);
        v
    })
}

/// 밀린 조각 수를 하나 줄인다. 0 아래로 내려가 거대한 값이 되지 않게 한다.
fn release(counter: &AtomicUsize) {
    let mut v = counter.load(Ordering::SeqCst);
    while v > 0 {
        match counter.compare_exchange_weak(v, v - 1, Ordering::SeqCst, Ordering::SeqCst) {
            Ok(_) => return,
            Err(now) => v = now,
        }
    }
}

const FAST_SLICE: Duration = Duration::from_millis(2);
/// 영상 한 장을 이 크기 조각으로 나눠 쓰고, 조각 사이마다 앞에 도착한 조작을 먼저 처리한다(규격 2.40.5).
const WRITE_CHUNK: usize = 16 * 1024;
/// 쓰는 도중 미리 읽어 두는 양의 상한. 넘으면 본 루프가 처리할 때까지 더 읽지 않는다.
const SERVE_RBUF_MAX: usize = 256 * 1024;
/// 이벤트 기록 상한(오래된 것부터 버림).
const MAX_EVENTS: usize = 256;
const MAX_NOTICES: usize = 16;

// ───────────────────────── 시간·옵션 ─────────────────────────

/// 시간 제한과 주기(기본값은 규격 1.4 표, 2.2, 11.5). 시험에서만 줄인다.
#[derive(Clone, Copy, Debug)]
pub struct LinkTiming {
    /// TLS 핸드셰이크(ClientHello 포함) 완료 제한.
    pub handshake: Duration,
    /// 접속한 뒤 ClientHello의 첫 바이트가 오기까지의 제한(슬롯을 빈손으로 쥐는 접속을 빨리 끊는다).
    pub first_byte: Duration,
    /// 인증 전: 프레임 첫 바이트가 온 뒤 34바이트 헤더를 다 받는 제한. 인증 후에는 적용하지 않고
    /// 프레임 하나 전체에 `body`(30초)만 적용한다(느린 폰 허용, 규격 1.4).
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
    /// 같은 기기와 두 연결이 사실상 동시에 생겼다고 보는 시간(규격 4.6-5 중복 연결 규칙, 3.3).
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
            first_byte: Duration::from_secs(3),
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
    /// 시험 전용: `port`가 0이어도 고정 포트(47810)를 시도하지 않고 빈 임의 포트를 쓴다(병렬 시험 간 경합 방지).
    #[cfg(any(test, feature = "open-pin-test"))]
    pub skip_preferred_port: bool,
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
            #[cfg(any(test, feature = "open-pin-test"))]
            skip_preferred_port: false,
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

/// 정상 PING 속도 제한(창 안에 최대 N개). 순수 규칙이라 시계 값만 받는다.
#[derive(Debug, Default)]
pub struct PingLimiter {
    times: VecDeque<u64>,
}

impl PingLimiter {
    /// 이 PING을 받아 줄지. 못 받으면 false(응답하지 않고 잘못된 프레임으로 센다).
    pub fn allow(&mut self, now_ms: u64) -> bool {
        while self
            .times
            .front()
            .is_some_and(|t| now_ms.saturating_sub(*t) >= PING_WINDOW_MS)
        {
            self.times.pop_front();
        }
        if self.times.len() >= PING_MAX_IN_WINDOW {
            return false;
        }
        self.times.push_back(now_ms);
        true
    }
}

/// 한 연결의 잘못된(비치명) 프레임 누적 정책: 60초 창 안에서 20개가 쌓이면 끊는다. 창이 지나면 다시 센다
/// (오래 켜 둔 연결이 드문 오류로 언젠가 끊기지 않게, 폭주는 짧은 시간에 잡는다).
#[derive(Debug, Default)]
pub struct BadCounter {
    count: u32,
    window_start: u64,
}

impl BadCounter {
    /// 잘못된 프레임 하나를 센다. 한도를 넘었으면 true(끊어야 함).
    pub fn record(&mut self, now_ms: u64) -> bool {
        if self.count == 0 || now_ms.saturating_sub(self.window_start) >= BAD_WINDOW_MS {
            self.count = 0;
            self.window_start = now_ms;
        }
        self.count += 1;
        self.count >= MAX_BAD_FRAMES
    }
}

/// 잠자기 복귀 판단: 벽시계가 흐른 시간과 단조시계가 흐른 시간의 차이가 `RESUME_GAP_MS`를 넘으면 true.
#[derive(Debug)]
pub struct ResumeDetector {
    last_wall: u64,
    last_mono: u64,
}

impl ResumeDetector {
    pub fn new(wall_ms: u64, mono_ms: u64) -> Self {
        ResumeDetector {
            last_wall: wall_ms,
            last_mono: mono_ms,
        }
    }

    pub fn check(&mut self, wall_ms: u64, mono_ms: u64) -> bool {
        // 벽시계가 뒤로 가도(시각 보정) 차이로 본다.
        let dw = wall_ms as i128 - self.last_wall as i128;
        let dm = mono_ms as i128 - self.last_mono as i128;
        self.last_wall = wall_ms;
        self.last_mono = mono_ms;
        (dw - dm).unsigned_abs() > RESUME_GAP_MS as u128
    }
}

/// 바이트 수 `max` 이내로 문자 경계에서 자른다(문자 중간을 자르면 패닉이 나는 `String::truncate` 대신).
pub fn truncate_bytes(s: &mut String, max: usize) {
    if s.len() <= max {
        return;
    }
    let mut end = max;
    while end > 0 && !s.is_char_boundary(end) {
        end -= 1;
    }
    s.truncate(end);
}

/// 인증서 거절을 이 횟수만큼 연속으로 받아야 '상대가 해제했어요'로 표시한다.
pub const REJECT_CONFIRM_COUNT: u32 = 3;

/// 상대가 우리 인증서를 거절했다는 TLS 알림인지(상대가 우리를 지웠을 때): 문자열이 아니라 오류 형식으로 본다.
pub fn is_cert_rejection(e: &std::io::Error) -> bool {
    use rustls::AlertDescription as A;
    let Some(inner) = e.get_ref() else {
        return false;
    };
    matches!(
        inner.downcast_ref::<rustls::Error>(),
        Some(rustls::Error::AlertReceived(
            A::CertificateRequired
                | A::BadCertificate
                | A::UnknownCA
                | A::CertificateUnknown
                | A::AccessDenied
        ))
    )
}

/// 같은 기기와 연결이 둘이 됐을 때 남길 쪽(규격 4.6-5 중복 연결 규칙, 3.3).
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
    /// 상대가 우리 인증서를 거절했다(상대가 이 노트북을 지웠을 가능성이 크다). 다시 등록해야 한다.
    AuthFailed,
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
    /// peer_unpaired / version_mismatch / peer_rejected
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
    /// 맥: 한참 찾았는데 등록한 폰이 하나도 안 보이거나 mDNS 오류가 났다. "로컬 네트워크" 허용을 안내한다.
    pub local_network_hint: bool,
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

    /// 지금 이 처리기가 받을 수 있는 기능 이름(DEVICE_INFO `features`에 싣는다, 규격 8장 5항).
    /// 연결을 맺을 때 한 번 읽는다(연결 중 설정이 바뀌어도 DEVICE_INFO를 다시 보내지는 않는다).
    fn features(&self) -> Vec<String> {
        Vec::new()
    }

    /// 데이터 채널 프레임(화면 영상 `SCREEN_DATA`)의 본문을 받았다. 기본은 버린다. 프레임이 올 때마다 연결 스레드에서 불리므로 오래 걸리면 안 된다.
    fn on_data(&self, _device_id: &str, _msg_type: MsgType, _payload: &[u8]) {}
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
    /// 상대가 TLS 단계에서 우리 인증서를 거절했다(상대가 이 노트북을 지웠을 수 있다).
    PeerRejected,
    /// 잠자기에서 깨어나 모든 연결을 닫고 다시 시작한다.
    Resumed,
    /// 우리가 상대의 연결 시작 전에 해제했다(경합): 연결을 접는다.
    RemovedMeanwhile,
    /// 상대가 우리 요청 번호를 계속 거절한다(카운터를 건너뛰어도): 다시 등록해야 한다.
    RidRejected,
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
            End::PeerRejected => "상대가 연결을 해제했어요. 다시 등록이 필요해요".into(),
            End::Resumed => "잠자기에서 깨어나 다시 연결해요".into(),
            End::RemovedMeanwhile => "이 기기를 지워서 연결을 닫았어요".into(),
            End::RidRejected => "상대가 이 노트북의 요청 번호를 계속 거절해요. 폰에서 이 노트북을 지우고 다시 등록해 주세요.".into(),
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
    fn wants_write(&self) -> bool {
        match self {
            Tls::Server(s) => s.conn.wants_write(),
            Tls::Client(s) => s.conn.wants_write(),
        }
    }
    /// 평문 한 조각을 암호화해 보낼 줄에 세운다(소켓에는 아직 쓰지 않는다).
    fn queue(&mut self, b: &[u8]) -> std::io::Result<()> {
        match self {
            Tls::Server(s) => s.conn.writer().write_all(b),
            Tls::Client(s) => s.conn.writer().write_all(b),
        }
    }
    /// 줄에 선 암호문을 소켓이 받는 만큼 쓴다.
    fn write_tls(&mut self) -> std::io::Result<usize> {
        match self {
            Tls::Server(s) => s.conn.write_tls(&mut s.sock),
            Tls::Client(s) => s.conn.write_tls(&mut s.sock),
        }
    }
    /// 쓰기가 밀려 있어도 읽는다(`read`는 밀린 쓰기부터 끝내려 해서 쓰기가 막히면 읽지 못한다).
    fn read_now(&mut self, b: &mut [u8]) -> std::io::Result<usize> {
        fn go<S>(
            conn: &mut rustls::ConnectionCommon<S>,
            sock: &mut TcpStream,
            b: &mut [u8],
        ) -> std::io::Result<usize> {
            match conn.reader().read(b) {
                Err(e) if is_timeout(&e) => {}
                r => return r,
            }
            if conn.read_tls(sock)? > 0 {
                conn.process_new_packets()
                    .map_err(|e| std::io::Error::new(std::io::ErrorKind::InvalidData, e))?;
            }
            conn.reader().read(b)
        }
        match self {
            Tls::Server(s) => go(&mut s.conn, &mut s.sock, b),
            Tls::Client(s) => go(&mut s.conn, &mut s.sock, b),
        }
    }
    fn close(&mut self) {
        // 앞선 쓰기가 끝나지 못했으면 인사 없이 닫는다(막힌 소켓에서 다시 기다리지 않는다).
        if self.wants_write() {
            let _ = self.sock().shutdown(std::net::Shutdown::Both);
            return;
        }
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

/// 핸드셰이크 실패 종류.
#[derive(Debug)]
enum HsErr {
    /// 상대가 우리 인증서를 거절하는 TLS 알림을 보냈다(상대가 우리를 지웠을 수 있다).
    Rejected,
    Other(#[allow(dead_code)] String),
}

impl From<String> for HsErr {
    fn from(s: String) -> Self {
        HsErr::Other(s)
    }
}

impl From<&str> for HsErr {
    fn from(s: &str) -> Self {
        HsErr::Other(s.to_string())
    }
}

/// TLS 핸드셰이크를 마감까지 진행한다(소켓 대기는 짧은 조각으로 나눠 중지 신호를 본다).
fn drive_handshake<C, D>(
    tls: &mut StreamOwned<C, TcpStream>,
    deadline: Instant,
    stop: &AtomicBool,
) -> Result<(), HsErr>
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
            .map_err(|e| HsErr::Other(e.to_string()))?;
        tls.sock
            .set_write_timeout(Some(t))
            .map_err(|e| HsErr::Other(e.to_string()))?;
        match tls.conn.complete_io(&mut tls.sock) {
            Ok(_) => {}
            Err(e) if is_timeout(&e) => {}
            Err(e) if is_cert_rejection(&e) => return Err(HsErr::Rejected),
            Err(e) => return Err(HsErr::Other(format!("핸드셰이크 실패: {e}"))),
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
    /// 폰이 마우스 버튼을 누르고 있는가(이동을 건너뛸지 정한다).
    btn_held: bool,
    timing: LinkTiming,
    /// DEVICE_INFO 교환 뒤인지(본문 제한이 달라진다).
    authed: bool,
    /// 이 연결에서 마지막으로 받아들인 request_id(연결 단위 단조 증가 검사, 규격 1.2). 연결 시작 때
    /// 기기별 영속 하한으로 채운다.
    rid_last: Option<u64>,
    /// 소켓 읽기 한 조각의 길이(화면 공유 중에는 짧게: 보낼 영상이 기다리는 시간이 이만큼 늘어난다).
    slice: Duration,
    /// 보낼 것이 생기면 읽기 대기를 바로 끝내는 초인종(없으면 `slice`마다 확인한다).
    waker: Option<Arc<Waker>>,
    /// 지금 소켓에 건 보내기 버퍼 크기.
    send_buf: usize,
}

impl FrameIo {
    fn new(tls: Tls, timing: LinkTiming) -> Self {
        FrameIo {
            tls,
            rbuf: Vec::new(),
            frame_start: None,
            hdr_at: None,
            btn_held: false,
            timing,
            authed: false,
            rid_last: None,
            slice: SLICE,
            waker: None,
            send_buf: SEND_BUF,
        }
    }

    /// 연결 단위 request_id 검사: 이 연결에서 앞서 받은 값(없으면 영속 하한)보다 커야 받아들인다.
    fn rid_accept(&mut self, rid: u64) -> bool {
        if self.rid_last.is_some_and(|l| rid <= l) {
            return false;
        }
        self.rid_last = Some(rid);
        true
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

    /// 한 조각(최대 `slice`) 읽어 보고 프레임이 완성됐으면 돌려준다. 보낼 것이 생기면(초인종) 그 전에 돌아온다.
    /// 소켓에 제한 시간을 걸고 막혀서 읽으면 보낼 영상이 그 시간이 다 될 때까지 기다린다(Windows는 이 시간이 부풀기도 한다).
    fn poll(&mut self, state: ConnState) -> Result<Got, End> {
        self.tls.sock().set_nonblocking(true).map_err(|_| End::Io)?;
        let res = self.poll_inner(state);
        let back = self.tls.sock().set_nonblocking(false).map_err(|_| End::Io);
        let got = res?;
        back?;
        Ok(got)
    }

    fn poll_inner(&mut self, state: ConnState) -> Result<Got, End> {
        let mut waited = false;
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
                // 인증 전에는 헤더 34바이트를 5초 안에. 인증 후에는 헤더 한도 없이 프레임 하나에 30초만(규격 1.4).
                let lim = if self.authed {
                    self.timing.body
                } else {
                    self.timing.header
                };
                if now.duration_since(fs) > lim {
                    return Err(End::Proto(ErrorCode::Timeout));
                }
            }
            // 암호화 계층이 스스로 보낼 것(열쇠 갱신 등)이 남아 있으면 되는 만큼 내보낸다. 남은 것은 다음 쓰기가 이어서 보낸다.
            while self.tls.wants_write() {
                if !matches!(self.tls.write_tls(), Ok(n) if n > 0) {
                    break;
                }
            }
            let mut tmp = [0u8; 16 * 1024];
            match self.tls.read_now(&mut tmp) {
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
                Err(e) if is_timeout(&e) => {
                    if waited {
                        return Ok(Got::Nothing);
                    }
                    waited = true;
                    lb_os::sockwait::wait_readable(
                        self.tls.sock(),
                        self.waker.as_deref(),
                        self.slice,
                    );
                }
                Err(e) if is_cert_rejection(&e) => return Err(End::PeerRejected),
                Err(_) => {
                    // 암호화 계층이 줄에 세운 알림(왜 끊는지)을 한 번만, 막히지 않게 내보낸다. 안 그러면 상대는 이유를 모른 채 끊긴다.
                    if self.tls.wants_write() {
                        let _ = self.tls.write_tls();
                    }
                    return Err(End::Io);
                }
            }
        }
    }

    /// 프레임 하나를 보낸다.
    fn send(&mut self, sh: &Shared, t: MsgType, flags: Flags, msg: &Message) -> Result<u64, End> {
        let body = msg.encode().map_err(End::Proto)?;
        let rid = sh.ids.next().map_err(|_| End::Proto(ErrorCode::Internal))?;
        let frame = encode_frame(t, flags, sh.my_id, rid, &body).map_err(End::Proto)?;
        self.write_frame(&frame, None)?;
        Ok(rid)
    }

    /// [`FrameIo::send`]와 같지만 소켓이 가득 차 기다리는 동안 도착한 조작을 처리한다([`FrameIo::send_raw_serving`]). 돌려주는 값은 처리한 프레임이 있었는지.
    fn send_serving(
        &mut self,
        sh: &Shared,
        t: MsgType,
        flags: Flags,
        msg: &Message,
        dev: &str,
        peer_id: [u8; 16],
    ) -> Result<bool, End> {
        let body = msg.encode().map_err(End::Proto)?;
        self.send_raw_serving(sh, t, flags, &body, dev, peer_id)
            .map(|(_, seen)| seen)
    }

    /// 영상처럼 큰 데이터 프레임을 [`WRITE_CHUNK`] 조각으로 쓰면서, 조각 사이마다 이미 도착해 있는 **조작(INPUT_EVENT)·수신확인·시계 질문**만 먼저 처리한다
    /// (큰 장 하나를 쓰는 동안 폰이 보낸 터치가 그 장이 끝날 때까지 읽히지 못하던 것을 줄인다; 규격 2.40.5). 답장이 필요한 프레임(PING 등)은 건드리지 않아
    /// 프레임이 중간에 끼어들지 않는다. 처리한 프레임이 있으면 두 번째 값이 참(하트비트 갱신용).
    fn send_raw_serving(
        &mut self,
        sh: &Shared,
        t: MsgType,
        flags: Flags,
        body: &[u8],
        dev: &str,
        peer_id: [u8; 16],
    ) -> Result<(u64, bool), End> {
        let rid = sh.ids.next().map_err(|_| End::Proto(ErrorCode::Internal))?;
        let frame = encode_frame(t, flags, sh.my_id, rid, body).map_err(End::Proto)?;
        let seen = self.write_frame(&frame, Some((sh, dev, peer_id)))?;
        Ok((rid, seen))
    }

    fn set_send_buf(&mut self, size: usize) {
        if self.send_buf != size {
            self.send_buf = size;
            let _ = socket2::SockRef::from(self.tls.sock()).set_send_buffer_size(size);
        }
    }

    /// 영상 한 장을 `SCREEN_PART`로 나눠 보내고, 조각 사이마다 새로 온 소리 조각을 바로 끼워 보낸다.
    /// 다른 명령은 순서대로 남겨 두어 다음 차례에 처리한다.
    #[allow(clippy::too_many_arguments)]
    fn send_screen_split(
        &mut self,
        sh: &Shared,
        body: &[u8],
        dev: &str,
        peer_id: [u8; 16],
        rx: &mpsc::Receiver<Cmd>,
        held: &mut std::collections::VecDeque<Cmd>,
        deferred: &mut std::collections::VecDeque<Cmd>,
    ) -> Result<bool, End> {
        let mut seen = false;
        for part in screen_parts(body) {
            while let Ok(c) = rx.try_recv() {
                match c {
                    Cmd::SendData(MsgType::AudioData, audio) => {
                        let r = self.send_raw_serving(
                            sh,
                            MsgType::AudioData,
                            Flags::data(),
                            &audio,
                            dev,
                            peer_id,
                        );
                        release(&sh.audio_pending);
                        seen |= r?.1;
                    }
                    c @ Cmd::SendData(..) => held.push_back(c),
                    c => deferred.push_back(c),
                }
            }
            seen |= self
                .send_raw_serving(sh, MsgType::ScreenPart, Flags::data(), &part, dev, peer_id)?
                .1;
        }
        Ok(seen)
    }

    /// 프레임 바이트를 모두 쓴다. 소켓은 막히지 않게 두고 기다림은 따로 한다: 제한 시간이 걸린 막히는 쓰기는 Windows에서 시간이 다 됐을 때
    /// 얼마나 보냈는지 알 수 없어, 이어 쓰면 암호화 흐름이 깨졌다. `serve`가 있으면 조각 사이뿐 아니라 **쓰기가 막혀 있는 동안에도** 도착한 조작을 처리한다.
    /// `timing.write` 동안 한 바이트도 못 보내면 끊는다. 돌려주는 값은 처리한 프레임이 있었는지.
    fn write_frame(
        &mut self,
        frame: &[u8],
        serve: Option<(&Shared, &str, [u8; 16])>,
    ) -> Result<bool, End> {
        self.tls.sock().set_nonblocking(true).map_err(|_| End::Io)?;
        let res = self.write_frame_inner(frame, serve);
        let back = self.tls.sock().set_nonblocking(false).map_err(|_| End::Io);
        let seen = res?;
        back?;
        Ok(seen)
    }

    fn write_frame_inner(
        &mut self,
        frame: &[u8],
        serve: Option<(&Shared, &str, [u8; 16])>,
    ) -> Result<bool, End> {
        let mut rest = frame;
        let mut seen = false;
        let mut moved = Instant::now();
        loop {
            while self.tls.wants_write() {
                match self.tls.write_tls() {
                    Ok(0) => return Err(End::Io),
                    Ok(_) => moved = Instant::now(),
                    Err(e) if e.kind() == std::io::ErrorKind::Interrupted => {}
                    Err(e) if is_timeout(&e) => {
                        if moved.elapsed() >= self.timing.write {
                            return Err(End::Io);
                        }
                        let mut listen = false;
                        if let Some((sh, dev, peer_id)) = serve {
                            seen |= self.serve_early(sh, dev, peer_id)?;
                            // 처리하지 못하는 프레임이 앞에 쌓이면 더 읽지 않는다(버퍼가 넘치지 않게).
                            listen = self.rbuf.len() < SERVE_RBUF_MAX;
                        }
                        lb_os::sockwait::wait_writable(
                            self.tls.sock(),
                            listen,
                            Duration::from_millis(20),
                        );
                    }
                    Err(_) => return Err(End::Io),
                }
            }
            if rest.is_empty() {
                return Ok(seen);
            }
            if let (true, Some((sh, dev, peer_id))) = (rest.len() < frame.len(), serve) {
                seen |= self.serve_early(sh, dev, peer_id)?;
            }
            let (now, later) = rest.split_at(rest.len().min(WRITE_CHUNK));
            self.tls.queue(now).map_err(|_| End::Io)?;
            rest = later;
        }
    }

    /// 막히지 않고 읽을 수 있는 만큼 읽어 `rbuf`에 쌓는다(소켓이 막히지 않는 상태일 때만 부른다). 읽은 것이 있으면 true.
    fn fill_nonblocking(&mut self) -> Result<bool, End> {
        let mut got = false;
        let mut tmp = [0u8; 16 * 1024];
        for _ in 0..4 {
            if self.rbuf.len() >= SERVE_RBUF_MAX {
                break;
            }
            match self.tls.read_now(&mut tmp) {
                Ok(0) => {
                    return Err(End::Io);
                }
                Ok(n) => {
                    if self.rbuf.is_empty() {
                        self.frame_start = Some(Instant::now());
                    }
                    self.rbuf.extend_from_slice(&tmp[..n]);
                    got = true;
                    if n < tmp.len() {
                        break;
                    }
                }
                Err(e) if is_timeout(&e) => break,
                Err(e) if is_cert_rejection(&e) => {
                    return Err(End::PeerRejected);
                }
                Err(_) => {
                    return Err(End::Io);
                }
            }
        }
        Ok(got)
    }

    /// 멈췄다 풀려 이동 묶음이 밀려 왔으면, 옛 자리를 하나씩 되밟지 않고 **이미 통째로 도착한** 가장 새 이동만 돌려준다.
    /// 바로 뒤가 이동뿐인 묶음일 때만 건너뛴다: 버튼·상대 이동과의 순서와 마지막 자리는 그대로다([`input_gate::supersedes`]).
    /// 버튼을 누른 채면 건너뛰지 않는다(펜 획이 직선이 되지 않게).
    fn newest_move(&mut self, peer_id: [u8; 16], h: Header, msg: Message) -> (Header, Message) {
        let (mut h, mut msg) = (h, msg);
        if let Message::Other(MsgType::InputEvent, v) = &msg {
            for ev in v["events"].as_array().into_iter().flatten() {
                self.btn_held = crate::input_gate::holds(ev, self.btn_held);
            }
        }
        while let (false, Message::Other(MsgType::InputEvent, old)) = (self.btn_held, &msg) {
            let Ok(nh) = Header::decode(&self.rbuf) else {
                break;
            };
            let total = HEADER_LEN + nh.length as usize;
            if nh.msg_type != MsgType::InputEvent as u16
                || nh.sender_id != peer_id
                || self.rid_last.is_some_and(|l| nh.request_id <= l)
                || self.rbuf.len() < total
            {
                break;
            }
            let body = &self.rbuf[HEADER_LEN..total];
            let Ok(next) = Message::decode_frame(MsgType::InputEvent, nh.flags, body) else {
                break;
            };
            let Message::Other(_, new) = &next else {
                break;
            };
            if !crate::input_gate::supersedes(new, old) {
                break;
            }
            // 꺼내기는 평소 길로 한다(번호·시각 기록이 어긋나지 않게).
            if !matches!(
                self.try_extract(ConnState::Authenticated),
                Ok(Got::Frame(..))
            ) || !self.rid_accept(nh.request_id)
            {
                break;
            }
            (h, msg) = (nh, next);
        }
        (h, msg)
    }

    /// 영상 쓰기 도중: 앞에 도착한 조작·수신확인·시계 질문 프레임을 (맨 앞부터 순서대로) 처리한다. 그 밖의 종류가 맨 앞에 오면 멈추고 본 루프에 맡긴다.
    fn serve_early(&mut self, sh: &Shared, dev: &str, peer_id: [u8; 16]) -> Result<bool, End> {
        let mut seen = self.fill_nonblocking()?;
        for _ in 0..8 {
            let Ok(h) = Header::decode(&self.rbuf) else {
                break;
            };
            let Some(mt) = MsgType::from_u16(h.msg_type) else {
                break;
            };
            if !matches!(
                mt,
                MsgType::InputEvent | MsgType::ScreenAck | MsgType::ScreenClockPing
            ) || self.rbuf.len() < HEADER_LEN + h.length as usize
            {
                break;
            }
            let Got::Frame(h, payload) = self.try_extract(ConnState::Authenticated)? else {
                break;
            };
            if h.sender_id != peer_id {
                return Err(End::Proto(ErrorCode::AuthFailed));
            }
            // 이미 쓴 번호는 조용히 버린다(오류 답장은 영상 한가운데에 쓸 수 없다).
            if !self.rid_accept(h.request_id) {
                continue;
            }
            seen = true;
            let Ok(msg) = Message::decode_frame(mt, h.flags, &payload) else {
                continue;
            };
            let (h, msg) = self.newest_move(peer_id, h, msg);
            let hd = lock(&sh.handler).clone();
            if let Some(hd) = hd {
                hd.on_frame(dev, mt, h.flags, h.request_id, &msg);
            }
        }
        Ok(seen)
    }

    /// ERROR는 응답 비트를 켜고 `in_reply_to`를 담는다(대상 요청이 없으면 0, 규격 2.1.1).
    fn send_error(&mut self, sh: &Shared, code: ErrorCode, in_reply_to: u64) {
        let m = Message::Error(ErrorMsg::new(code, in_reply_to, code.name()));
        let _ = self.send(sh, MsgType::Error, Flags::control().with_response(), &m);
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
    /// 한 칸짜리 커서 자리([`CmdTx::send_cursor`])에 있는 것을 보낸다(쓸 차례가 왔을 때 가장 새 것).
    Cursor(CursorSlot),
    /// 데이터 채널 프레임(본문은 이미 완성된 바이트).
    SendData(MsgType, Vec<u8>),
    Unpair(PendingUnpair),
    Close(End),
}

/// 아직 안 나간 커서 메시지 본문 하나.
type CursorSlot = Arc<Mutex<Option<serde_json::Value>>>;

/// 안 나간 `old` 를 새 커서 `new` 로 바꾼다. `old` 에만 실린 '조작을 넣었다'(`ia`)와 '막혔다'(`blocked`)는 옮겨 담는다
/// (둘 다 한 번만 실려, 버리면 폰이 못 받는다).
fn replace_cursor(old: &mut serde_json::Value, mut new: serde_json::Value) {
    for k in ["ia", "blocked"] {
        if new.get(k).is_none() {
            if let Some(v) = old.get(k) {
                new[k] = v.clone();
            }
        }
    }
    *old = new;
}

/// 연결 스레드에 할 일을 넣는 쪽. 넣자마자 읽기 대기를 깨워 바로 나가게 한다.
#[derive(Clone)]
struct CmdTx {
    tx: mpsc::Sender<Cmd>,
    waker: Option<Arc<Waker>>,
    cursor: CursorSlot,
}

impl CmdTx {
    /// 커서 메시지는 줄을 세우지 않는다: 큰 영상 장을 쓰는 동안 쌓이면 옛 자리가 줄줄이 나가 커서가 늦는다.
    /// 앞의 것이 아직 안 나갔으면 그 자리에 바꿔 넣는다. 다른 세션 것이면 섞지 않고 그 뒤에 줄 세운다.
    fn send_cursor(&self, v: serde_json::Value) -> Result<(), ()> {
        let mut g = lock(&self.cursor);
        if let Some(old) = g.as_mut() {
            if v["session_id"].is_string() && v["session_id"] == old["session_id"] {
                replace_cursor(old, v);
                return Ok(());
            }
            let m = Message::Other(MsgType::ScreenCursor, v);
            return self.send(Cmd::Send(MsgType::ScreenCursor, m));
        }
        *g = Some(v);
        let sent = self.send(Cmd::Cursor(self.cursor.clone()));
        if sent.is_err() {
            *g = None;
        }
        sent
    }

    /// 연결 스레드가 끝났으면 `Err`.
    fn send(&self, c: Cmd) -> Result<(), ()> {
        self.tx.send(c).map_err(|_| ())?;
        if let Some(w) = &self.waker {
            w.wake();
        }
        Ok(())
    }
}

struct ConnEntry {
    id: u64,
    device_id: String,
    /// 이 연결을 건 쪽이 device_id가 작은 기기인지(양쪽이 같은 값을 계산한다).
    dialer_low: bool,
    since_ms: u64,
    tx: CmdTx,
    local_ip: Option<IpAddr>,
    /// 상대 DEVICE_INFO의 session_nonce(로그 상관용, 화면에는 나가지 않는다).
    #[allow(dead_code)]
    session_nonce: String,
    /// 상대 DEVICE_INFO의 `features`.
    features: Vec<String>,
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
    /// 마지막으로 mDNS로 이 기기를 본 시각. 큰 쪽의 10초 유예는 "마지막으로 발견된 시각"부터 센다.
    discovered_at: Option<u64>,
    /// 마지막 연결 시도에서 상대가 우리 인증서를 거절했다(상대가 지웠을 수 있음). 연결이 성립하면 풀린다.
    rejected: bool,
    rejected_noticed: bool,
    /// 연속으로 인증서 거절을 받은 횟수(연결이 성립하면 0). 상대 앱이 꺼지는 순간의 일시적인 끊김을
    /// '해제함'으로 오해하지 않도록 `REJECT_CONFIRM_COUNT`번 이상 연속일 때만 해제로 본다.
    reject_count: u32,
    meta: crate::appstore::LinkMeta,
    /// 마지막으로 보낸 "버전이 맞지 않아요" 알림을 이미 냈는지(연결이 성립하면 다시 낼 수 있다).
    version_noticed: bool,
}

struct State {
    peers: HashMap<String, PeerRt>,
    conns: HashMap<u64, ConnEntry>,
    discovered: HashMap<String, Vec<SocketAddr>>,
    fullnames: HashMap<String, String>,
    handshaking: Vec<(u64, IpAddr, HsKind)>,
    next_hs: u64,
    notices: VecDeque<Notice>,
    events: VecDeque<(u64, LinkEvent)>,
    next_event: u64,
    next_notice: u64,
    advertising: bool,
    browsing: bool,
    last_sync_ms: Option<u64>,
    /// 탐색을 시작한 시각(단조 ms)과 그 뒤로 등록 기기가 한 번이라도 보였는지, mDNS 데몬 오류가 있었는지.
    browse_since_ms: Option<u64>,
    found_since_browse: bool,
    mdns_error: bool,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum HsKind {
    Unknown,
    Lb,
    Pair,
}

struct Shared {
    /// 대기 모드(필요할 때만 켜기): 켜져 있으면 먼저 걸지도, mDNS로 찾지도 않고 폰이 걸어 오기만 기다린다(`standby.rs`).
    standby: AtomicBool,
    /// 화면 공유 중이면 true: 연결 스레드가 짧게 읽어 보낼 영상이 오래 기다리지 않게 한다.
    fast_poll: AtomicBool,
    /// 보내려고 줄 선 영상 프레임 수. 너무 쌓이면(느린 상대·Wi-Fi) 새 프레임을 버려 지연이 커지지 않게 한다.
    data_pending: AtomicUsize,
    /// 소리(`AUDIO_DATA`) 조각 전용 줄. 화면 영상과 따로 세어, 영상이 밀려도 소리가 덩달아 버려지지 않게 한다.
    audio_pending: AtomicUsize,
    /// 소리 보내기 중이면 true(영상과 같이 연결 스레드가 짧게 읽는다).
    audio_fast: AtomicBool,
    /// 통합 입력(노트북 마우스→폰) 중. 화면·소리와 따로 둔다(한쪽이 끝나며 끄는 것에 영향받지 않게).
    input_fast: AtomicBool,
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
    /// 잠자기 복귀·주소 바뀜이 일어날 때마다 올라가는 번호(인터넷 중계가 스트림을 새로 연결하는 근거).
    net_epoch: std::sync::atomic::AtomicU64,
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

    fn peer_has(&self, device_id: &str, feature: &str) -> bool {
        self.st()
            .conns
            .values()
            .any(|c| c.device_id == device_id && c.features.iter().any(|f| f == feature))
    }

    fn my_low(&self, peer: &[u8; 16]) -> bool {
        i_dial_first(&self.my_id, peer)
    }

    /// 처리기가 지금 받을 수 있는 기능 이름. 처리기 안에서 다른 잠금을 잡을 수 있으니 잠금을 풀고 부른다.
    fn current_features(&self) -> Vec<String> {
        let handler = lock(&self.handler).clone();
        handler.map(|h| h.features()).unwrap_or_default()
    }

    fn my_device_info(&self) -> DeviceInfo {
        // 처리기(웹 페이지 넘기기 등)가 지금 받을 수 있는 기능만 싣는다. 처리기가 없으면 빈 목록.
        let features = self.current_features();
        DeviceInfo {
            device_id: self.my_id_str.clone(),
            name: self.my_name.clone(),
            platform: self.platform,
            os_version: Some(std::env::consts::OS.to_string()),
            app_version: self.opts.app_version.clone(),
            proto_min: 1,
            proto_max: 1,
            session_nonce: b64_encode(&rand_bytes::<16>()),
            features,
            max_parallel_transfers: 4,
            chunk_size_max: lb_core::frame::MAX_CHUNK_DATA as u32,
            relay_enabled: false,
            mode: AppMode::AllDevices,
            ts: Some(self.wall_now()),
        }
    }

    // ── 핸드셰이크 자리 ──
    /// 핸드셰이크 자리를 얻는다(전체 상한·같은 IP 상한). 반환한 번호로 종류 지정·반납을 한다.
    fn begin_handshake(&self, ip: IpAddr) -> Option<u64> {
        let mut st = self.st();
        let same = st.handshaking.iter().filter(|(_, i, _)| *i == ip).count();
        if st.handshaking.len() >= MAX_HANDSHAKING || same >= MAX_HANDSHAKING_PER_IP {
            return None;
        }
        let n = st.next_hs;
        st.next_hs += 1;
        st.handshaking.push((n, ip, HsKind::Unknown));
        Some(n)
    }

    /// ALPN을 알게 된 뒤 종류별 상한을 적용한다(`lb-pair/1`: 최대 2개·같은 IP 1개, 규격 1.4).
    fn reclassify_handshake(&self, token: u64, ip: IpAddr, kind: HsKind) -> bool {
        let mut st = self.st();
        if kind == HsKind::Pair {
            let pairs = st
                .handshaking
                .iter()
                .filter(|(_, _, k)| *k == HsKind::Pair)
                .count();
            let same = st
                .handshaking
                .iter()
                .filter(|(_, i, k)| *i == ip && *k == HsKind::Pair)
                .count();
            if pairs >= MAX_PAIR_HANDSHAKING || same >= 1 {
                return false;
            }
        }
        if let Some(e) = st.handshaking.iter_mut().find(|(t, _, _)| *t == token) {
            e.2 = kind;
        }
        true
    }

    /// 번호로 자리를 반납한다(종류가 달라도 다른 접속의 자리를 지우지 않는다).
    fn end_handshake(&self, token: u64) {
        let mut st = self.st();
        if let Some(i) = st.handshaking.iter().position(|(t, _, _)| *t == token) {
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
                    discovered_at: None,
                    rejected: false,
                    rejected_noticed: false,
                    reject_count: 0,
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
                    discovered_at: None,
                    rejected: false,
                    rejected_noticed: false,
                    reject_count: 0,
                    meta: crate::appstore::LinkMeta {
                        last_addr: p.last_addr.clone(),
                        ..Default::default()
                    },
                    version_noticed: false,
                });
            e.name = p.name.clone();
            e.fp = fp;
            if !e.pending_only {
                // 방금 해제했다: 보류 전달은 유예·백오프 없이 바로 시도한다(규격 4.7-10).
                e.pending_only = true;
                e.attempts = 0;
                e.next_attempt_ms = now;
                e.rejected = false;
                if e.meta.last_addr.is_none() {
                    e.meta.last_addr = p.last_addr.clone();
                }
            }
        }
        let live: Vec<String> = st.conns.values().map(|c| c.device_id.clone()).collect();
        st.peers.retain(|id, p| {
            wanted.contains(id) || live.contains(id) || p.dialing || p.connecting > 0
        });
        st.discovered.retain(|id, _| wanted.contains(id));
        st.last_sync_ms = Some(now);
    }

    /// 연결 시작 때 쓰는 기기별 영속 하한(마지막으로 받아들인 request_id, 규격 1.2).
    fn rid_floor(&self, device_id: &str) -> Option<u64> {
        self.st().peers.get(device_id).and_then(|p| p.meta.last_rid)
    }

    /// 연결이 끝날 때 그 연결에서 받아들인 마지막 request_id를 기기별 하한에 올린다(내려가지 않는다).
    fn commit_rid(&self, device_id: &str, last: Option<u64>) {
        let Some(last) = last else { return };
        let newer = {
            let mut st = self.st();
            match st.peers.get_mut(device_id) {
                Some(p) if p.meta.last_rid.is_none_or(|l| last > l) => {
                    p.meta.last_rid = Some(last);
                    true
                }
                _ => false,
            }
        };
        if newer {
            let _ = self.store.set_link_meta(device_id, |m| {
                if m.last_rid.is_none_or(|l| last > l) {
                    m.last_rid = Some(last);
                }
            });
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
    /// 반환: 이 연결을 남기면 true, 기존 연결을 남기려고 이 연결을 접어야 하면 false.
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
            p.rejected = false;
            p.rejected_noticed = false;
            p.reject_count = 0;
        }
        // 연결이 성립했으니 '해제했어요' 알림은 사실이 아니다: 남아 있으면 지운다.
        st.notices
            .retain(|n| !(n.kind == "peer_rejected" && n.device_id == dev));
        true
    }

    /// 연결 등록 직후 저장소를 다시 확인한다(UNPAIR와 연결 성립의 경합). 그 사이 기기가 지워졌으면:
    /// 보류가 있으면 이 연결로 UNPAIR를 보내 ACK를 받고, 없으면(상대가 먼저 해제 등) 연결을 접는다.
    /// `LinkEngine::unpair`는 저장소를 먼저 고친 뒤 연결 목록을 보므로, 어느 순서로 겹쳐도 둘 중 하나는 이 사실을 본다.
    fn recheck_registered(&self, device_id: &str, tx: &CmdTx) {
        if !matches!(self.store.has_device(device_id), Ok(false)) {
            return;
        }
        let pending = self
            .store
            .pending_unpairs(self.wall_now())
            .unwrap_or_default()
            .into_iter()
            .find(|p| p.device_id == device_id);
        let _ = match pending {
            Some(p) => tx.send(Cmd::Unpair(p)),
            None => tx.send(Cmd::Close(End::RemovedMeanwhile)),
        };
    }

    /// 연결이 끝났다. 백오프를 갱신하고, 이 연결이 **지금의 연결**일 때만 끝난 이유(`detail`)를 남긴다
    /// (중복 정리로 닫히는 옛 연결이 새 연결의 상태를 덮어쓰지 않게).
    fn deregister_conn(
        &self,
        conn_id: u64,
        device_id: &str,
        lasted_ms: u64,
        was_up: bool,
        end: &End,
    ) {
        let now = self.now();
        let t = self.opts.timing;
        let mut st = self.st();
        st.conns.remove(&conn_id);
        if let Some(p) = st.peers.get_mut(device_id) {
            if p.connected.map(|c| c.0) == Some(conn_id) {
                p.connected = None;
                p.since_ms = now;
                p.detail = Some(end.text());
                if matches!(end, End::Resumed | End::NetworkChanged) {
                    // 잠자기·네트워크 전환으로 닫은 것은 실패가 아니다: 바로 다시 시도한다.
                    p.attempts = 0;
                    p.next_attempt_ms = now;
                    return;
                }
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

    /// 상대가 TLS 단계에서 우리 인증서를 거절했다: 상태를 "인증 실패(상대가 해제함)"로 바꾸고 알림을 한 번 낸다.
    fn mark_rejected(&self, device_id: &str) {
        let (first, name) = {
            let mut st = self.st();
            match st.peers.get_mut(device_id) {
                Some(p) if !p.pending_only => {
                    p.reject_count += 1;
                    if p.reject_count < REJECT_CONFIRM_COUNT {
                        return;
                    }
                    p.rejected = true;
                    let first = !p.rejected_noticed;
                    p.rejected_noticed = true;
                    (first, p.name.clone())
                }
                _ => (false, String::new()),
            }
        };
        if first {
            let name = clean_peer_name(&name);
            self.push_notice(
                "peer_rejected",
                device_id,
                &name,
                format!("'{name}'이(가) 연결을 해제했어요. 다시 등록이 필요해요."),
            );
        }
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

/// 연결 처리 스레드 자리: 얻으면 `threads`를 하나 올리고, 놓으면(스레드가 끝나거나 패닉으로 풀려도) 반드시 내린다.
struct ThreadGuard(Arc<Shared>);

impl ThreadGuard {
    fn acquire(sh: &Arc<Shared>) -> Option<ThreadGuard> {
        if sh.threads.fetch_add(1, Ordering::SeqCst) >= MAX_CONN_THREADS {
            sh.threads.fetch_sub(1, Ordering::SeqCst);
            return None;
        }
        Some(ThreadGuard(sh.clone()))
    }
}

impl Drop for ThreadGuard {
    fn drop(&mut self) {
        self.0.threads.fetch_sub(1, Ordering::SeqCst);
    }
}

/// 거는 중인 연결 자리(`dials`). 놓으면 반드시 내린다.
struct DialGuard(Arc<Shared>);

impl DialGuard {
    fn acquire(sh: &Arc<Shared>) -> Option<DialGuard> {
        if sh.dials.fetch_add(1, Ordering::SeqCst) >= MAX_DIALS {
            sh.dials.fetch_sub(1, Ordering::SeqCst);
            return None;
        }
        Some(DialGuard(sh.clone()))
    }
}

impl Drop for DialGuard {
    fn drop(&mut self) {
        self.0.dials.fetch_sub(1, Ordering::SeqCst);
    }
}

/// 핸드셰이크 자리 반납 가드.
struct HsGuard {
    sh: Arc<Shared>,
    token: u64,
}

impl Drop for HsGuard {
    fn drop(&mut self) {
        self.sh.end_handshake(self.token);
    }
}

/// "연결하는 중" 표시 가드: 패닉으로 풀려도 표시가 남지 않는다.
struct ConnectingGuard<'a> {
    sh: &'a Shared,
    dev: String,
}

impl<'a> ConnectingGuard<'a> {
    fn new(sh: &'a Shared, dev: &str) -> Self {
        sh.set_connecting(dev, 1);
        ConnectingGuard {
            sh,
            dev: dev.to_string(),
        }
    }
}

impl Drop for ConnectingGuard<'_> {
    fn drop(&mut self) {
        self.sh.set_connecting(&self.dev, -1);
    }
}

/// ClientHello를 읽어 ALPN으로 어느 설정을 쓸지 정한다. 읽는 양은 [`MAX_CLIENT_HELLO_BYTES`]로 제한하고,
/// 첫 바이트는 `first_byte`(짧게) 안에 와야 한다.
fn read_client_hello(
    tcp: &mut TcpStream,
    deadline: Instant,
    first_byte: Duration,
    stop: &AtomicBool,
) -> Result<rustls::server::Accepted, String> {
    let mut acc = Acceptor::default();
    let start = Instant::now();
    let mut total = 0usize;
    loop {
        if stop.load(Ordering::Relaxed) {
            return Err("중지".into());
        }
        if total == 0 && start.elapsed() > first_byte {
            return Err("첫 바이트 시간 초과".into());
        }
        let left = deadline
            .checked_duration_since(Instant::now())
            .filter(|d| !d.is_zero())
            .ok_or("핸드셰이크 시간 초과")?;
        tcp.set_read_timeout(Some(left.min(SLICE)))
            .map_err(|e| e.to_string())?;
        match acc.read_tls(tcp) {
            Ok(0) => return Err("상대가 먼저 닫음".into()),
            Ok(n) => {
                total += n;
                if total > MAX_CLIENT_HELLO_BYTES {
                    return Err("ClientHello가 너무 커요".into());
                }
                match acc.accept() {
                    Ok(Some(a)) => return Ok(a),
                    Ok(None) => {}
                    Err(_) => return Err("ClientHello 오류".into()),
                }
            }
            Err(e) if is_timeout(&e) => {}
            Err(e) => return Err(e.to_string()),
        }
    }
}

fn inbound(sh: &Arc<Shared>, tcp: TcpStream, token: u64, ip: IpAddr, remote: SocketAddr) {
    // 자리는 핸드셰이크가 끝나면(성공이든 실패든, 패닉이든) 반납한다.
    let guard = HsGuard {
        sh: sh.clone(),
        token,
    };
    let r = inbound_handshake(sh, tcp, token, ip);
    drop(guard);
    let Ok((tls, kind)) = r else { return };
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

fn inbound_handshake(
    sh: &Arc<Shared>,
    mut tcp: TcpStream,
    token: u64,
    ip: IpAddr,
) -> Result<(Tls, HsKind), HsErr> {
    tcp.set_nonblocking(false)
        .map_err(|e| HsErr::Other(e.to_string()))?;
    tcp.set_nodelay(true).ok();
    limit_send_buffer(&tcp);
    let t = sh.opts.timing;
    let deadline = Instant::now() + t.handshake;
    let accepted = read_client_hello(&mut tcp, deadline, t.first_byte, &sh.stop)?;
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
    if !sh.reclassify_handshake(token, ip, kind) {
        return Err("핸드셰이크 상한".into());
    }
    let conn = accepted
        .into_connection(cfg)
        .map_err(|_| HsErr::from("설정 오류"))?;
    // ClientHello를 읽는 동안 쓴 소켓을 그대로 TLS 스트림으로 넘긴다.
    let mut tls = StreamOwned::new(conn, tcp);
    drive_handshake(&mut tls, deadline, &sh.stop)?;
    if tls.conn.alpn_protocol() != Some(want) {
        return Err("ALPN 불일치".into());
    }
    tls.sock
        .set_write_timeout(Some(t.write))
        .map_err(|e| HsErr::Other(e.to_string()))?;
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
                let Some(tg) = ThreadGuard::acquire(&sh) else {
                    continue;
                };
                let Some(token) = sh.begin_handshake(ip) else {
                    continue; // tg가 놓이며 자리를 돌려준다.
                };
                let sh2 = sh.clone();
                // 가드는 스레드로 옮겨 가 스레드가 끝나거나 패닉으로 풀릴 때 반드시 내려간다.
                // 스레드를 못 만들면 클로저(와 가드)가 버려져 같은 효과다.
                let r = std::thread::Builder::new()
                    .name("lb-link-in".into())
                    .spawn(move || {
                        let _tg = tg;
                        let _ = catch_unwind(AssertUnwindSafe(|| {
                            inbound(&sh2, tcp, token, ip, from);
                        }));
                        sh2.end_handshake(token);
                    });
                if r.is_err() {
                    sh.end_handshake(token);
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
/// 본문은 `catch_unwind`로 감싸 패닉이 나도 정리(등록 해제·카운터·표시)가 반드시 돈다.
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
    let waker = Waker::new().map(Arc::new);
    io.waker = waker.clone();
    let tx = CmdTx {
        tx,
        waker,
        cursor: CursorSlot::default(),
    };
    let mut up: Option<(String, u64)> = None; // (device_id, 성립 시각)
    let mut dev_for_cleanup: Option<String> = None;
    let body = catch_unwind(AssertUnwindSafe(|| match &class {
        FpClass::Registered(rec) => {
            dev_for_cleanup = Some(rec.device_id.clone());
            let _g = ConnectingGuard::new(sh, &rec.device_id);
            let end = session_normal(sh, &mut io, role, rec, remote, &rx, tx, conn_id, &mut up);
            if up.is_none() {
                finish_unestablished(sh, rec, &end);
            }
            end
        }
        FpClass::PendingUnpair(p) => {
            let _g = ConnectingGuard::new(sh, &p.device_id);
            session_deliver(sh, &mut io, p)
        }
        FpClass::AckOnly(a) => session_ack_only(sh, &mut io, a),
        FpClass::Unknown => End::Io,
    }));
    // 패닉이 났다면 연결을 비정상 종료로 정리한다(스레드 카운터·등록은 아래·가드가 처리).
    let end = body.unwrap_or(End::Io);
    // 끝맺음: 보낼 수 있는 예의(ERROR/BYE)를 보내고 닫는다.
    match &end {
        End::Proto(c) => io.send_error(sh, *c, 0),
        End::Stopped => {
            let r = lock(&sh.stop_reason).clone();
            io.send_bye(sh, &r);
        }
        End::Replaced => io.send_bye(sh, "duplicate"),
        End::UnpairDelivered | End::UnpairNoAck => io.send_bye(sh, "unpair"),
        End::Resumed | End::NetworkChanged => io.send_bye(sh, "shutdown"),
        _ => {}
    }
    io.tls.close();
    let established = up.is_some();
    if let Some((dev, since)) = up {
        let lasted = sh.now().saturating_sub(since);
        sh.commit_rid(&dev, io.rid_last);
        sh.deregister_conn(conn_id, &dev, lasted, true, &end);
        sh.push_event(LinkEvent::Closed {
            device_id: dev.clone(),
            reason: end.text(),
            by_peer_bye: end.by_peer_bye(),
        });
    } else if let Some(dev) = dev_for_cleanup {
        // 성립하지 못했어도 이 연결에서 받아들인 request_id는 하한에 올린다.
        sh.commit_rid(&dev, io.rid_last);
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
        End::PeerRejected => {
            sh.mark_rejected(&rec.device_id);
            None
        }
        End::PeerBye(_) | End::Replaced | End::Stopped => None,
        _ => None,
    };
    if let Some(d) = detail {
        sh.set_detail(&rec.device_id, Some(d));
    }
}

/// 첫 프레임을 기다린다(인증 전 유휴 제한). `deadline`은 인증 전 전체(여러 번 불려도 합계)의 마감이다.
fn wait_first(
    sh: &Shared,
    io: &mut FrameIo,
    state: ConnState,
    deadline: Instant,
) -> Result<(Header, Vec<u8>), End> {
    loop {
        if sh.stop.load(Ordering::Relaxed) {
            return Err(End::Stopped);
        }
        match io.poll(state)? {
            Got::Frame(h, p) => return Ok((h, p)),
            Got::Skipped | Got::Nothing => {
                if io.frame_start.is_none() && Instant::now() > deadline {
                    return Err(End::Proto(ErrorCode::Timeout));
                }
                if Instant::now() > deadline + sh.opts.timing.preauth_body {
                    // 프레임을 조금씩 흘려 마감을 넘기려는 접속.
                    return Err(End::Proto(ErrorCode::Timeout));
                }
            }
        }
    }
}

/// 연결 중 기능 목록이 바뀌었는지 보는 간격과 재전송 최소 간격(ms).
const FEATURE_RECHECK_MS: u64 = 1_000;

#[allow(clippy::too_many_arguments)]
fn session_normal(
    sh: &Arc<Shared>,
    io: &mut FrameIo,
    role: Role,
    rec: &DeviceRecord,
    remote: Option<SocketAddr>,
    rx: &mpsc::Receiver<Cmd>,
    tx: CmdTx,
    conn_id: u64,
    up: &mut Option<(String, u64)>,
) -> End {
    let Some(peer_id) = uuid_to_bytes(&rec.device_id) else {
        return End::Proto(ErrorCode::AuthFailed);
    };
    let dev = rec.device_id.clone();
    let my_info = sh.my_device_info();
    if let Err(e) = io.send(
        sh,
        MsgType::DeviceInfo,
        Flags::control(),
        &Message::DeviceInfo(my_info.clone()),
    ) {
        return e;
    }
    // 연결 단위 request_id 검사: 연결이 시작될 때만 기기별 영속 하한과 비교한다(규격 1.2).
    io.rid_last = sh.rid_floor(&dev);
    // 첫 프레임: DEVICE_INFO / UNPAIR / ERROR / BYE만 허용(규격 1.4).
    // 인증 전 전체에 유휴 마감 하나와 비치명 프레임 수 한도를 둔다(비치명 프레임으로 무한히 끌 수 없다).
    let pre_deadline = Instant::now() + sh.opts.timing.first_frame;
    let mut pre_frames = 0u32;
    let mut state = ConnState::NormalFirstFrame;
    let info = loop {
        let (h, payload) = match wait_first(sh, io, state, pre_deadline) {
            Ok(x) => x,
            Err(e) => return e,
        };
        if h.sender_id != peer_id {
            return End::Proto(ErrorCode::AuthFailed);
        }
        if !io.rid_accept(h.request_id) {
            io.send_error(sh, ErrorCode::RequestIdReused, h.request_id);
            pre_frames += 1;
            if pre_frames > MAX_PREAUTH_FRAMES {
                return End::Proto(ErrorCode::RateLimited);
            }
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
                pre_frames += 1;
            }
            Message::Bye(b) => return End::PeerBye(b.reason),
            Message::Error(e) => {
                let code = ErrorCode::from_code(e.code).unwrap_or(ErrorCode::Internal);
                if e.fatal || code.is_fatal() {
                    return End::PeerError(code);
                }
                state = ConnState::NormalPreDeviceInfo;
                pre_frames += 1;
            }
            _ => return End::Proto(ErrorCode::PreAuthType),
        }
        if pre_frames > MAX_PREAUTH_FRAMES {
            return End::Proto(ErrorCode::RateLimited);
        }
    };
    // DEVICE_INFO 검사. 본문 device_id가 지문이 가리키는 기기와 다르면 형식 오류가 아니라 인증 실패(2001)다
    // (규격 4.6-2). 그다음 형식·버전.
    if crate::appstore::normalize_device_id(&info.device_id) != rec.device_id {
        return End::Proto(ErrorCode::AuthFailed);
    }
    if let Err(c) = info.validate(&peer_id) {
        if c == ErrorCode::VersionUnsupported {
            version_notice(sh, rec);
        }
        return End::Proto(c);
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
    truncate_bytes(&mut summary, 300);
    let dialer_is_me = role == Role::Outbound;
    let my_low = sh.my_low(&peer_id);
    let local_ip = io.tls.sock().local_addr().ok().map(|a| a.ip());
    let since = sh.now();
    let tx2 = tx.clone();
    let entry = ConnEntry {
        id: conn_id,
        device_id: dev.clone(),
        dialer_low: dialer_is_me == my_low,
        since_ms: since,
        tx,
        local_ip,
        session_nonce: info.session_nonce.clone(),
        features: info.features.clone(),
    };
    if !sh.register_conn(entry) {
        return End::Replaced;
    }
    *up = Some((dev.clone(), since));
    // 등록 직후 다시 확인: 그 사이 우리가 이 기기를 지웠다면(경합) 이 연결로 UNPAIR를 보내거나 연결을 접는다.
    sh.recheck_registered(&dev, &tx2);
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
        let last_rid = p.meta.last_rid;
        p.meta = sh.store.link_meta(&dev);
        p.meta.last_rid = p.meta.last_rid.max(last_rid);
    }
    sh.push_event(LinkEvent::Connected {
        device_id: dev.clone(),
        summary,
    });
    session_main(sh, io, rec, peer_id, rx, up, my_info)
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
/// 순서: 저장 -> 알림·이벤트(사용자가 먼저 알게) -> ACK 전송. ACK 전송이 실패해도(연결이 이미 끊김 등)
/// 처리 결과는 그대로다: 상대가 같은 `unpair_id`를 다시 보내면 ACK만 다시 한다(4.7-7).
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
    let removed = match &out {
        PeerUnpairOutcome::Removed(r) => {
            sh.peer_unpaired(r);
            true
        }
        PeerUnpairOutcome::Duplicate | PeerUnpairOutcome::Stale => false,
    };
    let ack = Message::UnpairAck(UnpairAck {
        unpair_id: u.unpair_id.clone(),
        ok: true,
        in_reply_to: req_id,
    });
    let _ = io.send(sh, MsgType::Unpair, Flags::control().with_response(), &ack);
    Ok(removed)
}

/// 이번 차례에 쓸 데이터 명령을 고른다: 밀린 소리 조각은 모두(작고 시간이 급하다), 영상 등 큰 데이터는 하나만.
/// 소리를 영상보다 앞에 두어 큰 영상 장 뒤에 소리가 줄 서지 않게 한다. 각 종류 안의 순서는 들어온 순서를 지킨다.
fn take_data_turn(held: &mut std::collections::VecDeque<Cmd>, batch: &mut Vec<Cmd>) {
    let mut rest = std::collections::VecDeque::with_capacity(held.len());
    while let Some(c) = held.pop_front() {
        if matches!(c, Cmd::SendData(MsgType::AudioData, _)) {
            batch.push(c);
        } else {
            rest.push_back(c);
        }
    }
    if let Some(d) = rest.pop_front() {
        batch.push(d);
    }
    *held = rest;
}

fn session_main(
    sh: &Arc<Shared>,
    io: &mut FrameIo,
    rec: &DeviceRecord,
    peer_id: [u8; 16],
    rx: &mpsc::Receiver<Cmd>,
    _up: &Option<(String, u64)>,
    my_info: DeviceInfo,
) -> End {
    let t = sh.opts.timing;
    // 연결 중 허용 스위치가 바뀌면 `features`를 고쳐 DEVICE_INFO를 다시 보낸다(규격 2.2 "연결 중 재전송"). 기기 번호·이름·nonce는 그대로.
    let mut last_features = my_info.features.clone();
    let mut next_feat_check = sh.now().saturating_add(FEATURE_RECHECK_MS);
    let dev = rec.device_id.clone();
    let mut hb = Heartbeat::new(sh.now(), t.ping_interval, t.dead_after);
    // (보낸 UNPAIR의 unpair_id, request_id, 기다리는 마감 시각 ms)
    let mut awaiting: Option<(String, u64, u64)> = None;
    let mut bad = BadCounter::default();
    let mut pings = PingLimiter::default();
    // 상대가 "요청 번호가 이미 쓰였다"(1007)로 우리 프레임을 거절한 횟수(이 연결).
    let mut rid_rejected = 0u32;
    // 차례를 미룬 영상·소리 데이터 명령(들어온 순서).
    let mut held_data: std::collections::VecDeque<Cmd> = std::collections::VecDeque::new();
    let mut deferred: std::collections::VecDeque<Cmd> = std::collections::VecDeque::new();
    loop {
        if sh.stop.load(Ordering::Relaxed) {
            return End::Stopped;
        }
        io.set_send_buf(if sh.audio_fast.load(Ordering::Relaxed) {
            AUDIO_SEND_BUF
        } else {
            SEND_BUF
        });
        // 영상 장은 같은 차례에 온 커서·제어 메시지보다 뒤로 미룬다(큰 장을 쓰는 동안 그 메시지가 기다리지 않게). 차례마다 영상 장은 하나만 쓴다.
        // 목록을 보기 전에 초인종부터 되돌린다(순서가 바뀌면 그 사이 온 것을 다음 대기까지 놓친다).
        if let Some(w) = &io.waker {
            w.reset();
        }
        // 영상을 나눠 보내는 동안 받아 둔 명령이 먼저다.
        let mut batch: Vec<Cmd> = deferred.drain(..).collect();
        while let Ok(c) = rx.try_recv() {
            if matches!(c, Cmd::SendData(..)) {
                held_data.push_back(c);
            } else {
                batch.push(c);
            }
        }
        take_data_turn(&mut held_data, &mut batch);
        for cmd in batch {
            let cmd = match cmd {
                Cmd::Cursor(slot) => {
                    let Some(v) = lock(&slot).take() else {
                        continue;
                    };
                    Cmd::Send(
                        MsgType::ScreenCursor,
                        Message::Other(MsgType::ScreenCursor, v),
                    )
                }
                c => c,
            };
            match cmd {
                Cmd::Cursor(_) => {}
                Cmd::Close(e) => return e,
                Cmd::Send(mt, m) => {
                    // 커서처럼 작은 메시지도 소켓이 가득 차 있으면 기다린다: 그동안 폰의 조작을 처리한다(답은 할 일 목록에 넣을 뿐이라 겹쳐 쓰지 않는다).
                    match io.send_serving(sh, mt, Flags::control(), &m, &dev, peer_id) {
                        Ok(true) => hb.on_rx(sh.now()),
                        Ok(false) => {}
                        Err(e) => return e,
                    }
                }
                Cmd::SendData(mt, body) => {
                    // 큰 영상 장은 조각 사이에, 작은 장·소리는 소켓이 가득 차 기다리는 동안 폰의 조작을 먼저 처리한다(입력이 쓰기가 끝날 때까지 기다리지 않게).
                    let split = mt == MsgType::ScreenData
                        && body.len() > SCREEN_PART
                        && sh.audio_fast.load(Ordering::Relaxed)
                        && sh.peer_has(&dev, SCREEN_PARTS_FEATURE);
                    let r = if split {
                        io.send_screen_split(
                            sh,
                            &body,
                            &dev,
                            peer_id,
                            rx,
                            &mut held_data,
                            &mut deferred,
                        )
                    } else {
                        io.send_raw_serving(sh, mt, Flags::data(), &body, &dev, peer_id)
                            .map(|(_, seen)| seen)
                    }
                    .map(|seen| {
                        if seen {
                            hb.on_rx(sh.now());
                        }
                    });
                    release(if mt == MsgType::AudioData {
                        &sh.audio_pending
                    } else {
                        &sh.data_pending
                    });
                    if let Err(e) = r {
                        return e;
                    }
                    // 영상 한 장을 보낸 뒤에는 바로 받는 쪽(폰이 보낸 조작·핑)을 먼저 살핀다. 영상이 연달아 밀려도 조작이 굶지 않게.
                    // 소리 조각은 작아서 연달아 보내도 되고, 여기서 끊으면 뒤에 남은 소리 조각이 사라지므로 끊지 않는다.
                    if mt != MsgType::AudioData {
                        break;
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
        if now >= next_feat_check {
            next_feat_check = now.saturating_add(FEATURE_RECHECK_MS);
            let f = sh.current_features();
            if f != last_features {
                let mut di = my_info.clone();
                di.features = f.clone();
                di.ts = Some(sh.wall_now());
                if let Err(e) = io.send(
                    sh,
                    MsgType::DeviceInfo,
                    Flags::control(),
                    &Message::DeviceInfo(di),
                ) {
                    return e;
                }
                last_features = f;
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
        let fast = sh.fast_poll.load(Ordering::Relaxed)
            || sh.audio_fast.load(Ordering::Relaxed)
            || sh.input_fast.load(Ordering::Relaxed);
        io.slice = if fast { FAST_SLICE } else { SLICE };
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
        if !io.rid_accept(h.request_id) {
            io.send_error(sh, ErrorCode::RequestIdReused, h.request_id);
            if bad.record(sh.now()) {
                return End::Proto(ErrorCode::RateLimited);
            }
            continue;
        }
        let Some(mt) = MsgType::from_u16(h.msg_type) else {
            continue;
        };
        // 데이터 채널: 화면 영상만 핸들러에 넘기고(5단계), 파일 등 나머지는 아직 받는 기능이 없어 버린다.
        if mt.channel() == lb_core::frame::Channel::Data {
            if mt == MsgType::ScreenData {
                let hd = lock(&sh.handler).clone();
                if let Some(hd) = hd {
                    hd.on_data(&dev, mt, &payload);
                }
            }
            continue;
        }
        let msg = match Message::decode_frame(mt, h.flags, &payload) {
            Ok(m) => m,
            Err(c) => {
                io.send_error(sh, c, h.request_id);
                if bad.record(sh.now()) {
                    return End::Proto(ErrorCode::RateLimited);
                }
                continue;
            }
        };
        let (h, msg) = io.newest_move(peer_id, h, msg);
        match msg {
            Message::Ping(p) => {
                if p.validate().is_err() {
                    io.send_error(sh, ErrorCode::Malformed, h.request_id);
                    if bad.record(sh.now()) {
                        return End::Proto(ErrorCode::RateLimited);
                    }
                    continue;
                }
                // 정상 PING도 속도 제한: 창 안에 너무 많으면 응답하지 않고 잘못된 프레임으로 센다.
                if !pings.allow(sh.now()) {
                    if bad.record(sh.now()) {
                        return End::Proto(ErrorCode::RateLimited);
                    }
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
                if code == ErrorCode::RequestIdReused {
                    // 상대가 우리 번호를 이미 쓴 값으로 본다(백업 복원 등으로 우리 카운터가 되돌아갔을 수 있다):
                    // 카운터를 크게 건너뛰어 다시 시도한다. 한 연결에서 두 번째면 다시 등록하도록 안내하고 끊는다.
                    rid_rejected += 1;
                    if rid_rejected >= 2 {
                        return End::RidRejected;
                    }
                    let _ = sh.ids.bump_to(sh.ids.peek().saturating_add(RID_JUMP));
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
                if bad.record(sh.now()) {
                    return End::Proto(ErrorCode::RateLimited);
                }
            }
            other => {
                // 핸들러 잠금은 복제한 뒤 바로 푼다(핸들러가 `send`·`set_handler`를 불러도 안전하게).
                let hd = lock(&sh.handler).clone();
                let handled =
                    hd.is_some_and(|hd| hd.on_frame(&dev, mt, h.flags, h.request_id, &other));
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
    let deadline = Instant::now() + sh.opts.timing.first_frame;
    let (h, payload) = match wait_first(sh, io, ConnState::NormalFirstFrame, deadline) {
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
    /// 지금 걸어도 되는 기기 목록을 고르고 "거는 중"으로 표시한다.
    /// 규칙: 작은 쪽은 바로, 큰 쪽은 **마지막으로 발견된(또는 연결이 끊긴) 시각**부터 유예(10초) 뒤.
    /// 마지막 주소(`last_addr`)로 직접 거는 것도 큰 쪽은 유예 뒤다. **해제 보류(UNPAIR 전달) 대상은 유예 없이**
    /// 양쪽 모두 즉시 시도한다(규격 4.7-10).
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
            if !p.pending_only && !self.my_low(&p.id_bytes) {
                let base = p.since_ms.max(p.discovered_at.unwrap_or(0));
                if now.saturating_sub(base) < grace {
                    continue;
                }
            }
            let local = *lock(&self.local_ip);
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
            // IPv4·우리 LAN과 가까운 주소를 먼저(도커·VPN 대역은 뒤로).
            addrs.sort_by_key(|a| (netsel::rank_addr(a.ip(), local), a.ip(), a.port()));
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

    /// 걸기를 접는다(자리 부족): "거는 중" 표시만 푼다.
    fn undial(&self, device_id: &str) {
        if let Some(p) = self.st().peers.get_mut(device_id) {
            p.dialing = false;
        }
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
        limit_send_buffer(&tcp);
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
        match drive_handshake(&mut tls, deadline, &sh.stop) {
            Err(HsErr::Rejected) => {
                sh.mark_rejected(&tg.device_id);
                return (false, None);
            }
            Err(HsErr::Other(_)) => {
                last_err = Some("상대와 보안 연결을 맺지 못했어요. 폰에서 이 노트북을 지웠거나 다시 등록이 필요할 수 있어요.".to_string());
                continue;
            }
            Ok(()) => {}
        }
        if tls.conn.alpn_protocol() != Some(ALPN_LB) {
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
        let standby = sh.standby.load(Ordering::Relaxed);
        std::thread::sleep(Duration::from_millis(
            crate::standby::loop_sleep_ms(standby).0,
        ));
        if standby {
            continue; // 대기 모드: 먼저 걸지 않는다(폰이 걸어 오면 받는다). 디스크 읽기·걸기·재시도 없음.
        }
        if last_ip_epoch_sync.elapsed() >= Duration::from_secs(1) {
            sh.sync_targets();
            last_ip_epoch_sync = Instant::now();
        }
        for tg in sh.take_due_targets() {
            // 자리를 못 얻으면(상한) 이번 시도는 접고 표시를 푼다(성공으로 치지 않고 백오프도 올리지 않는다).
            let (Some(dg), Some(tgd)) = (DialGuard::acquire(&sh), ThreadGuard::acquire(&sh)) else {
                sh.undial(&tg.device_id);
                continue;
            };
            let sh2 = sh.clone();
            let id = tg.device_id.clone();
            let spawned = std::thread::Builder::new()
                .name("lb-link-out".into())
                .spawn(move || {
                    // 가드는 패닉으로 풀려도 내려간다. 패닉이면 실패로 처리해 "거는 중" 표시를 푼다.
                    let _g = (dg, tgd);
                    let r = catch_unwind(AssertUnwindSafe(|| dial(&sh2, &tg)));
                    let (ok, err) = r.unwrap_or((false, None));
                    sh2.dial_done(&tg.device_id, ok, err);
                });
            if spawned.is_err() {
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
            // 주소 순서는 광고마다 달라질 수 있다: 우선순위·값으로 정렬한 "집합"으로 비교한다.
            let local = *lock(&self.local_ip);
            let ips: Vec<IpAddr> = addrs.into_iter().filter(|ip| self.ip_ok(*ip)).collect();
            let socks: Vec<SocketAddr> = netsel::sort_addrs(ips, local)
                .into_iter()
                .map(|ip| SocketAddr::new(ip, port))
                .collect();
            if socks.is_empty() {
                return;
            }
            let changed = {
                let old: Option<std::collections::BTreeSet<&SocketAddr>> =
                    st.discovered.get(&dev).map(|v| v.iter().collect());
                let new: std::collections::BTreeSet<&SocketAddr> = socks.iter().collect();
                old.as_ref() != Some(&new)
            };
            st.fullnames.insert(fullname.to_string(), dev.clone());
            st.discovered.insert(dev.clone(), socks.clone());
            st.found_since_browse = true;
            if let Some(p) = st.peers.get_mut(&dev) {
                // 큰 쪽의 유예는 "마지막으로 발견된 시각"부터 센다.
                p.discovered_at = Some(now);
                // 주소 집합이 실제로 바뀌었을 때만 대기 중인 재시도를 앞당긴다(순서만 다르면 백오프를 우회하지 않는다).
                if changed && p.connected.is_none() {
                    p.attempts = 0;
                    p.next_attempt_ms = now;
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
            if let Some(p) = st.peers.get_mut(&dev) {
                p.discovered_at = None;
            }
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
        self.net_epoch.fetch_add(1, Ordering::SeqCst);
        self.reset_connections(Some(new_ip), End::NetworkChanged);
        true
    }

    /// 잠자기에서 깨어났다: 모든 연결을 닫고 탐색 상태·재시도 횟수를 처음으로 돌린다(호출 뒤 광고·탐색은
    /// 탐색 스레드가 다시 시작한다).
    fn resumed(&self) {
        self.net_epoch.fetch_add(1, Ordering::SeqCst);
        self.reset_connections(None, End::Resumed);
    }

    /// `only_not_on`이 `Some(ip)`이면 로컬 주소가 `ip`와 다른 연결만, `None`이면 모든 연결을 닫는다.
    fn reset_connections(&self, only_not_on: Option<Option<IpAddr>>, why: End) {
        let now = self.now();
        let mut st = self.st();
        for c in st.conns.values() {
            let close = match only_not_on {
                Some(ip) => c.local_ip.is_some() && c.local_ip != ip,
                None => true,
            };
            if close {
                let _ = c.tx.send(Cmd::Close(why.clone()));
            }
        }
        st.discovered.clear();
        st.fullnames.clear();
        st.found_since_browse = false;
        st.browse_since_ms = None;
        for p in st.peers.values_mut() {
            p.discovered_at = None;
            // 닫히는 연결이 있는 기기도 곧 끊기므로 처음부터 센다. 연결이 남는 기기(주소가 같은 쪽)는 건드리지 않는다.
            let closing = match only_not_on {
                Some(_) => p.connected.is_none(),
                None => true,
            };
            if closing {
                p.attempts = 0;
                p.next_attempt_ms = now;
                p.since_ms = now;
            }
        }
    }
}

/// 한 번도 못 찾은 채 이만큼 탐색하면 맥에서 "로컬 네트워크" 허용 안내를 띄운다.
const LOCAL_NET_HINT_AFTER_MS: u64 = 45_000;

/// 맥의 "로컬 네트워크" 허용 안내를 보일지(순수 규칙).
pub fn needs_local_network_hint(
    is_macos: bool,
    browsing_ms: Option<u64>,
    found_any: bool,
    any_connected: bool,
    has_registered: bool,
    daemon_error: bool,
) -> bool {
    if any_connected || !has_registered {
        return false;
    }
    if daemon_error {
        return true;
    }
    is_macos && !found_any && browsing_ms.is_some_and(|ms| ms >= LOCAL_NET_HINT_AFTER_MS)
}

fn discovery_loop(sh: Arc<Shared>) {
    let o = &sh.opts;
    let mut adv: Option<(Advertiser, bool)> = None; // (광고, 광고한 pairing 값)
    type Browser = (
        ServiceDaemon,
        mdns_sd::Receiver<ServiceEvent>,
        mdns_sd::Receiver<DaemonEvent>,
    );
    let mut browser: Option<Browser> = None;
    let mut next_adv_try = Instant::now();
    let mut next_browse_try = Instant::now();
    let mut next_net = Instant::now();
    *lock(&sh.local_ip) = detect_local_ip();
    let fp_hex = sh.id.fingerprint_hex();
    // 잠자기 복귀 감지: 벽시계는 흐르고 단조시계는 서는(또는 반대) 차이를 본다. 시험의 가짜 시계와 무관하게 실제 시계를 쓴다.
    let real_wall = |_: ()| {
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_millis() as u64)
            .unwrap_or(0)
    };
    let origin = Instant::now();
    let mut resume = ResumeDetector::new(real_wall(()), 0);
    while !sh.stop.load(Ordering::Relaxed) {
        let standby = sh.standby.load(Ordering::Relaxed);
        std::thread::sleep(Duration::from_millis(
            crate::standby::loop_sleep_ms(standby).1,
        ));
        let resumed = resume.check(real_wall(()), origin.elapsed().as_millis() as u64);
        if resumed {
            sh.resumed();
        }
        if resumed || Instant::now() >= next_net {
            next_net =
                Instant::now() + crate::standby::net_check_every(standby, o.timing.net_check);
            let changed = sh.net_changed(detect_local_ip());
            if changed || resumed {
                // 주소가 바뀌었거나 잠자기에서 깼다: 광고·탐색을 새로 시작한다.
                adv = None;
                if let Some((d, _, _)) = browser.take() {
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
            let want = sh.any_unconnected() && !standby;
            if want && browser.is_none() && Instant::now() >= next_browse_try {
                let started = netsel::lan_daemon().and_then(|d| {
                    let r = d.browse(SERVICE_TYPE).map_err(|e| e.to_string())?;
                    let m = d.monitor().map_err(|e| e.to_string())?;
                    Ok((d, r, m))
                });
                match started {
                    Ok(b) => {
                        let now = sh.now();
                        let mut st = sh.st();
                        st.browse_since_ms = Some(now);
                        st.found_since_browse = false;
                        st.mdns_error = false;
                        drop(st);
                        browser = Some(b);
                    }
                    Err(_) => next_browse_try = Instant::now() + Duration::from_secs(5),
                }
            } else if !want {
                if let Some((d, _, _)) = browser.take() {
                    let _ = d.shutdown();
                }
                sh.st().browse_since_ms = None;
            }
            sh.st().browsing = browser.is_some();
            if let Some((_, rx, mon)) = &browser {
                for _ in 0..32 {
                    match mon.try_recv() {
                        Ok(DaemonEvent::Error(_)) => sh.st().mdns_error = true,
                        Ok(_) => {}
                        Err(_) => break,
                    }
                }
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
    if let Some((d, _, _)) = browser.take() {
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

fn bind_listener(port: u16, skip_preferred: bool) -> Result<TcpListener, String> {
    const ERR: &str = "폰이 접속할 네트워크 포트를 열지 못했어요. 보안 프로그램이나 다른 프로그램이 막고 있을 수 있어요.";
    if port != 0 {
        return TcpListener::bind(("0.0.0.0", port)).map_err(|_| ERR.to_string());
    }
    if skip_preferred {
        return TcpListener::bind(("0.0.0.0", 0)).map_err(|_| ERR.to_string());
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
        #[cfg(any(test, feature = "open-pin-test"))]
        let skip_preferred = opts.skip_preferred_port;
        #[cfg(not(any(test, feature = "open-pin-test")))]
        let skip_preferred = false;
        let listener = bind_listener(opts.port, skip_preferred)?;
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
            standby: AtomicBool::new(false),
            fast_poll: AtomicBool::new(false),
            data_pending: AtomicUsize::new(0),
            audio_pending: AtomicUsize::new(0),
            audio_fast: AtomicBool::new(false),
            input_fast: AtomicBool::new(false),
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
                next_hs: 1,
                notices: VecDeque::new(),
                events: VecDeque::new(),
                next_event: 1,
                next_notice: 1,
                advertising: false,
                browsing: false,
                last_sync_ms: None,
                browse_since_ms: None,
                found_since_browse: false,
                mdns_error: false,
            }),
            door: Mutex::new(None),
            handler: Mutex::new(None),
            threads: AtomicUsize::new(0),
            dials: AtomicUsize::new(0),
            next_conn: AtomicU64::new(0),
            local_ip: Mutex::new(None),
            net_epoch: std::sync::atomic::AtomicU64::new(0),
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

    /// 잠자기 복귀·네트워크 주소 바뀜 횟수(인터넷 중계가 바뀌면 스트림을 새로 연다).
    pub fn net_epoch(&self) -> u64 {
        self.sh.net_epoch.load(Ordering::SeqCst)
    }

    /// 그 기기와 지금 직접(`lb/1`) 연결돼 있는지(인터넷 중계의 경로 선택용, 가볍다).
    pub fn is_connected(&self, device_id: &str) -> bool {
        let id = crate::appstore::normalize_device_id(device_id);
        self.sh
            .st()
            .peers
            .get(&id)
            .is_some_and(|p| p.connected.is_some())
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
        match msg {
            Message::Other(MsgType::ScreenCursor, v) if t == MsgType::ScreenCursor => {
                c.tx.send_cursor(v)
            }
            msg => c.tx.send(Cmd::Send(t, msg)),
        }
        .map_err(|_| "연결이 방금 끊겼어요.".to_string())
    }

    /// 지금 연결돼 있고 이 기능을 알린 등록 기기들.
    pub fn connected_with_feature(&self, feature: &str) -> Vec<String> {
        let st = self.sh.st();
        st.conns
            .values()
            .filter(|c| c.features.iter().any(|f| f == feature))
            .filter(|c| st.peers.get(&c.device_id).is_some_and(|p| !p.pending_only))
            .map(|c| c.device_id.clone())
            .collect()
    }

    /// 데이터 채널 프레임(화면 영상)을 보낸다. `body`는 규격 2.7 `SCREEN_DATA` 본문이다.
    pub fn send_data(&self, device_id: &str, t: MsgType, body: Vec<u8>) -> Result<(), String> {
        let id = crate::appstore::normalize_device_id(device_id);
        let st = self.sh.st();
        let c = st
            .conns
            .values()
            .find(|c| c.device_id == id)
            .ok_or_else(|| "그 기기와 지금 연결돼 있지 않아요.".to_string())?;
        // 앞 장이 아직 안 나갔으면 이 장은 버린다(영상은 최신 장이 중요하고, 한 장이라도 쌓아 두면 그만큼 화면이 늦다).
        // 소리 조각은 영상과 따로 세고, 한 조각만 허용하면 영상 장을 쓰는 동안 오는 조각이 줄줄이 버려져 소리가 끊기므로
        // 짧은 대기(AUDIO_BACKLOG_MAX 조각)까지 쌓게 한다. 그보다 밀리면 그때 버린다.
        let counter = if t == MsgType::AudioData {
            &self.sh.audio_pending
        } else {
            &self.sh.data_pending
        };
        let limit = if t == MsgType::AudioData {
            crate::audio_cast::AUDIO_BACKLOG_MAX
        } else {
            1
        };
        if counter.load(Ordering::SeqCst) >= limit {
            return Ok(());
        }
        counter.fetch_add(1, Ordering::SeqCst);
        c.tx.send(Cmd::SendData(t, body)).map_err(|_| {
            counter.fetch_sub(1, Ordering::SeqCst);
            "연결이 방금 끊겼어요.".to_string()
        })
    }

    /// 아직 소켓으로 못 나간 영상 장 수.
    pub fn data_backlog(&self) -> usize {
        self.sh.data_pending.load(Ordering::SeqCst)
    }

    /// 아직 소켓으로 못 나간 소리 조각 수.
    pub fn audio_backlog(&self) -> usize {
        self.sh.audio_pending.load(Ordering::SeqCst)
    }

    /// 소리를 보내는 중인가.
    pub fn audio_active(&self) -> bool {
        self.sh.audio_fast.load(Ordering::Relaxed)
    }

    /// 소리 보내는 중에 켠다(영상과 같이 연결 스레드가 소켓을 짧게 읽는다). 끌 때 밀린 조각 수도 비운다.
    pub fn set_audio_fast(&self, on: bool) {
        self.sh.audio_pending.store(0, Ordering::SeqCst);
        self.sh.audio_fast.store(on, Ordering::Relaxed);
    }

    /// 통합 입력 중에 켠다: 노트북이 폰으로 보내는 입력이 읽기 대기(최대 `SLICE`)에 묶이지 않게.
    pub fn set_input_fast(&self, on: bool) {
        self.sh.input_fast.store(on, Ordering::Relaxed);
    }

    /// 대기 모드를 켜고 끈다. 켜면 탐색(mDNS browse)·먼저 걸기·재시도가 멈추고(광고와 받기는 그대로),
    /// 끄면 곧바로 평소처럼 찾고 건다. 이미 연결된 폰과의 연결은 건드리지 않는다.
    pub fn set_standby(&self, on: bool) {
        let was = self.sh.standby.swap(on, Ordering::SeqCst);
        if was && !on {
            self.sh.sync_targets();
        }
    }

    pub fn standby(&self) -> bool {
        self.sh.standby.load(Ordering::Relaxed)
    }

    /// 화면 공유 중에 켠다(연결 스레드가 소켓을 4ms 조각으로 읽어 영상 지연을 줄인다).
    pub fn set_fast_poll(&self, on: bool) {
        self.sh.data_pending.store(0, Ordering::SeqCst); // 세션이 시작·끝날 때 밀린 장 수를 비운다
        self.sh.fast_poll.store(on, Ordering::Relaxed);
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
        // 연결돼 있으면 바로 UNPAIR를 보낸다. (연결이 성립하는 중이면 그 연결이 등록 직후 저장소를 다시 보고
        // 스스로 UNPAIR를 보낸다: `Shared::recheck_registered`.)
        let sent_now = {
            let st = self.sh.st();
            st.conns
                .values()
                .find(|c| c.device_id == id)
                .is_some_and(|c| c.tx.send(Cmd::Unpair(p.clone())).is_ok())
        };
        self.sh.sync_targets();
        // 보류 전달은 유예 없이 양쪽 모두 즉시 시도한다(규격 4.7-10): 대기·백오프를 처음으로.
        let now = self.sh.now();
        if let Some(pr) = self.sh.st().peers.get_mut(&id) {
            if !sent_now {
                pr.attempts = 0;
                pr.next_attempt_ms = now;
            }
            if pr.meta.last_addr.is_none() {
                pr.meta.last_addr = p.last_addr.clone();
            }
        }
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
        let any_connected = st.peers.values().any(|p| p.connected.is_some());
        let has_registered = st.peers.values().any(|p| !p.pending_only);
        let local_network_hint = needs_local_network_hint(
            cfg!(target_os = "macos"),
            st.browse_since_ms.map(|s| now.saturating_sub(s)),
            st.found_since_browse,
            any_connected,
            has_registered,
            st.mdns_error,
        );
        LinkStatus {
            local_network_hint,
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
        // 스레드가 멈춰 있어도 끝없이 기다리지 않는다(3초 안에 안 끝난 스레드는 놓아 둔다).
        let join_end = Instant::now() + Duration::from_secs(3);
        for h in std::mem::take(&mut *lock(&self.threads)) {
            while !h.is_finished() && Instant::now() < join_end {
                std::thread::sleep(Duration::from_millis(10));
            }
            if h.is_finished() {
                let _ = h.join();
            }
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
    } else if p.rejected && !(p.connecting > 0 || p.dialing) {
        (
            LinkState::AuthFailed,
            "상대가 연결을 해제했어요. 다시 등록이 필요해요".to_string(),
        )
    } else if (p.connecting > 0 || p.dialing) && waiting_ms < search_ms {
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
