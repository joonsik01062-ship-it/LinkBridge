//! 인터넷 중계(Firebase Realtime Database REST + SSE) 클라이언트. 규격 6.9가 계약이다.
//!
//! * SDK 없이 `ureq`(블로킹, rustls+ring)로 Identity Toolkit·Secure Token·DB REST와 SSE만 쓴다.
//! * 이번 단계의 범위는 **소형 제어 프레임**(DEVICE_INFO 교환·상태·일반 소형 프레임 송수신)이다. 파일 청크는 없다.
//! * 비밀(비밀번호·토큰·API 키·요청 URL)은 로그·상태·오류 문자열에 남기지 않는다([`Secret`], [`NetError`]).

pub mod auth;
pub mod config;
pub mod db;
pub mod engine;
pub mod http;
#[cfg(any(test, feature = "relay-mock"))]
pub mod mock;
pub mod sse;
pub mod usage;
pub mod wire;

#[cfg(test)]
mod tests;

pub use config::{RelayConfig, DEFAULT_DB_URL};
pub use engine::{
    DirectProbe, LoginState, PeerPhase, RelayEngine, RelayOptions, RelayPeerView, RelayStatus,
    UsageView,
};
pub use http::NetError;

use std::fmt;

/// 규격 6.9.1 상수(초기값).
pub mod consts {
    use std::time::Duration;
    pub const SEARCH_BEFORE_RELAY: Duration = Duration::from_secs(15);
    pub const TOKEN_REFRESH_BEFORE_MS: u64 = 300_000;
    pub const PRESENCE_WRITE_INTERVAL_MS: u64 = 60_000;
    pub const PRESENCE_FRESH_MAX_MS: u64 = 150_000;
    /// 상대 presence가 이보다 더 미래이면 믿지 않는다.
    pub const PRESENCE_FUTURE_MAX_MS: u64 = 60_000;
    pub const PEER_PRESENCE_POLL_MS: u64 = 30_000;
    pub const SSE_IDLE_MAX: Duration = Duration::from_secs(75);
    pub const BACKOFF_BASE_MS: u64 = 1_000;
    pub const BACKOFF_MAX_MS: u64 = 60_000;
    pub const BACKOFF_STABLE_MS: u64 = 30_000;
    pub const INFO_TTL_MS: u64 = 3_600_000;
    pub const INFO_REFRESH_MS: u64 = 30 * 60_000;
    /// 직전에 내가 보낸 DEVICE_INFO가 이보다 오래됐을 때만 상대 것에 답한다.
    pub const INFO_REPLY_GAP_MS: u64 = 20_000;
    pub const USAGE_FLUSH_MS: u64 = 30_000;
    pub const USAGE_FLUSH_BYTES: u64 = 5_000_000;
    /// 5분 안에 DEVICE_INFO를 교환했다고 기억하면 세션 재시작 때 즉시 재전송하지 않는다.
    pub const INFO_RECENT_MS: u64 = 300_000;
    pub const SSE_LINE_MAX: usize = 64 * 1024 * 1024;
    /// 로그인 시도 과다(TOO_MANY)는 이보다 길게 쉰다.
    pub const TOO_MANY_BASE_MS: u64 = 300_000;
    pub const TOO_MANY_MAX_MS: u64 = 1_800_000;
    /// 인터넷 끊김을 카드에 보이기까지(연속 실패가 이만큼 이어질 때).
    pub const NET_DOWN_SHOW_MS: u64 = 90_000;
    /// 잠자기·시계 점프 감지(벽시계가 단조 시계보다 이만큼 더 흐름).
    pub const SLEEP_GAP_MS: u64 = 30_000;
    pub const DELETE_RETRY_BASE_MS: u64 = 5_000;
    pub const DELETE_RETRY_MAX_MS: u64 = 300_000;
    pub const HTTP_CONNECT: Duration = Duration::from_secs(5);
    pub const HTTP_TOTAL: Duration = Duration::from_secs(10);
}

/// 로그·Debug에 값이 나가지 않는 비밀 문자열.
#[derive(Clone, Default)]
pub struct Secret(String);

impl Secret {
    pub fn new(s: impl Into<String>) -> Self {
        Secret(s.into())
    }
    pub fn expose(&self) -> &str {
        &self.0
    }
    pub fn is_empty(&self) -> bool {
        self.0.is_empty()
    }
}

impl fmt::Debug for Secret {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("Secret(***)")
    }
}

/// 서버 주소 묶음. 제품 기본값은 https이고 시험·모의 서버에서만 평문 http를 쓴다.
#[derive(Clone, Debug)]
pub struct Endpoints {
    pub identity: String,
    pub securetoken: String,
    pub db: String,
}

impl Endpoints {
    pub fn production(db_url: &str) -> Self {
        Endpoints {
            identity: "https://identitytoolkit.googleapis.com".into(),
            securetoken: "https://securetoken.googleapis.com".into(),
            db: db_url.trim_end_matches('/').to_string(),
        }
    }

    /// 하나의 주소가 세 서비스를 겸하는 모의 서버(규격 6.9.13).
    pub fn mock(base: &str) -> Self {
        let b = base.trim_end_matches('/').to_string();
        Endpoints {
            identity: b.clone(),
            securetoken: b.clone(),
            db: b,
        }
    }
}

/// 시각: 에포크 밀리초(기기 시계). 시험은 가짜 시계를 넘긴다.
pub type ClockRef = std::sync::Arc<dyn lb_core::clock::Clock + Send + Sync>;
