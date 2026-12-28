//! 중계 엔진: 로그인·토큰 갱신, 기기별 세션(직접 안 될 때만), presence, inbox 구독·수신 처리,
//! DEVICE_INFO 교환, 소형 사용량. 규격 6.9가 계약이다.
//!
//! 구조: 상태는 [`Worker`] 하나에 모이고(`tick`이 잠금을 쥔 채 네트워크를 쓴다), 화면은 `tick`이 끝날 때
//! 만든 [`RelayStatus`] 사본만 읽는다(네트워크를 기다리지 않는다). 배경 스레드가 `tick`을 0.5초마다 부르고,
//! 시험은 가짜 시계를 쓰며 `tick`을 직접 부른다.

use super::auth::{self, AuthError, Session};
use super::config::{
    self, load_config, save_config, validate_api_key, validate_db_url, validate_email,
    validate_password, PersistState, RelayConfig, StateFile, PASSWORD_SECRET,
};
use super::db::{Db, DbError, TokenStore};
use super::http::{Http, NetError};
use super::sse::{EndReason, InboxChange, ListenOpts, Listener, SseMsg};
use super::usage::{self, FlushOutcome, QuotaInfo, SmallUsage};
use super::{consts, wire, ClockRef, Endpoints, Secret};
use crate::appstore::{AppStore, DeviceRecord, SecretBackend};
use crate::link::FrameHandler;
use lb_core::error::ErrorCode;
use lb_core::frame::{encode_frame, parse_frame, ConnState, Flags, MsgType};
use lb_core::message::{b64_encode, AppMode, DeviceInfo, Message, Platform};
use serde::Serialize;
use serde_json::Value;
use std::collections::{BTreeMap, HashMap, HashSet, VecDeque};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{channel, Receiver, TryRecvError};
use std::sync::{Arc, Condvar, Mutex, MutexGuard};
use std::time::{Duration, Instant};

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

/// 잠금을 `until`까지만 기다린다(종료가 오래 막히지 않게).
fn lock_until<T>(m: &Mutex<T>, until: Instant) -> Option<MutexGuard<'_, T>> {
    loop {
        match m.try_lock() {
            Ok(g) => return Some(g),
            Err(std::sync::TryLockError::Poisoned(e)) => return Some(e.into_inner()),
            Err(std::sync::TryLockError::WouldBlock) => {
                if Instant::now() >= until {
                    return None;
                }
                std::thread::sleep(Duration::from_millis(10));
            }
        }
    }
}

/// 보안 저장소를 읽지 못했을 때 화면 문구(없음과 구분한다).
fn secrets_read_error() -> String {
    if cfg!(target_os = "macos") {
        "키체인에서 비밀번호를 읽지 못했어요(팝업이 뜨면 [항상 허용])".into()
    } else {
        "이 컴퓨터의 보안 저장소에서 비밀번호를 읽지 못했어요".into()
    }
}

// ───────────────────────── 바깥과의 약속 ─────────────────────────

/// 직접 연결 쪽 정보를 알려 주는 손잡이(상시 연결 엔진이 구현한다).
pub trait DirectProbe: Send + Sync {
    /// 직접 연결을 찾고 있는지(상시 연결이 켜져 엔진이 돌고 있는지). 꺼져 있으면 중계도 시작하지 않는다.
    fn active(&self) -> bool;
    /// 그 기기와 직접(`lb/1`) 연결돼 있는지.
    fn direct_connected(&self, device_id: &str) -> bool;
    /// 잠자기 복귀·네트워크 주소 바뀜이 일어날 때마다 올라가는 번호. 바뀌면 중계도 스트림을 새로 연다.
    fn net_epoch(&self) -> u64 {
        0
    }
}

pub struct RelayOptions {
    /// `None`이면 설정의 `db_url`로 만든 제품(https) 주소. 시험은 모의 서버 주소를 넘긴다.
    pub endpoints: Option<Endpoints>,
    /// 직접이 안 된 채 이만큼 지나야 중계를 시작한다(규격 6.9.1: 15초).
    pub search_window: Duration,
    /// 배경 스레드를 둘지(시험은 끄고 `tick`을 직접 부른다).
    pub spawn_worker: bool,
    pub tick: Duration,
    pub app_version: String,
    /// SSE 줄 상한·무응답 시간(시험은 작게).
    pub listen: ListenOpts,
}

impl Default for RelayOptions {
    fn default() -> Self {
        RelayOptions {
            endpoints: None,
            search_window: consts::SEARCH_BEFORE_RELAY,
            spawn_worker: true,
            tick: Duration::from_millis(500),
            app_version: env!("CARGO_PKG_VERSION").to_string(),
            listen: ListenOpts::default(),
        }
    }
}

/// 소형 프레임을 보내다 실패한 이유(규격 7장 코드).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RelayError {
    pub code: ErrorCode,
    /// `ERR_RELAY_QUOTA`일 때만.
    pub quota: Option<QuotaInfo>,
}

impl RelayError {
    fn code(code: ErrorCode) -> Self {
        RelayError { code, quota: None }
    }
}

// ───────────────────────── 화면용 상태 ─────────────────────────

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum LoginState {
    /// 이메일·비밀번호·키 중 비어 있다.
    NotConfigured,
    /// 사용자가 중계를 껐다("항상 직접만").
    Off,
    /// 로그인했거나 필요 없는 동안(대기).
    Idle,
    Connecting,
    LoggedIn,
    /// 비밀번호가 바뀌었거나 거부됨: 다시 로그인해야 한다(6.2).
    NeedLogin,
    /// 인터넷이 안 된다.
    NetworkDown,
    /// 이 계정은 규칙이 허용하지 않는다(UID 불일치).
    NotAllowed,
    /// 보안 저장소(키체인 등)를 읽지 못했다(비밀번호가 없는 것과 다르다).
    SecretsError,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum PeerPhase {
    /// 중계를 쓰지 않는다(꺼짐·미설정·상시 연결 꺼짐).
    Off,
    /// 직접 연결돼 있다.
    Direct,
    /// 직접을 더 찾는 중(15초 안).
    Waiting,
    /// 세션을 시작하는 중(로그인·연결).
    Starting,
    /// 상대 presence가 없거나 오래됨.
    PeerOffline,
    /// 상대는 온라인인데 DEVICE_INFO를 아직 못 받음.
    Exchanging,
    Connected,
    KeyMissing,
    VersionMismatch,
    LoginNeeded,
    Quota,
    Network,
    NotAllowed,
}

#[derive(Debug, Clone, Serialize)]
pub struct RelayPeerView {
    pub device_id: String,
    pub name: String,
    pub phase: PeerPhase,
    /// "direct" | "relay" | "none"
    pub path: &'static str,
    /// 한 줄 쉬운 설명.
    pub text: String,
    /// 덧붙이는 힌트(예: 같은 Wi-Fi 직접 연결이 계속 안 될 때 맥 안내).
    pub hint: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
pub struct UsageView {
    pub month: String,
    pub count: u64,
    pub count_limit: u64,
    pub bytes: u64,
    pub bytes_limit: u64,
    pub days_until_reset: u64,
    pub reset_at: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct BigDataView {
    pub available: bool,
    pub text: &'static str,
}

#[derive(Debug, Clone, Serialize)]
pub struct RelayStatus {
    /// 이메일·비밀번호·키가 모두 저장돼 있다.
    pub configured: bool,
    /// 사용자 스위치.
    pub enabled: bool,
    pub email: String,
    pub has_api_key: bool,
    pub has_password: bool,
    pub login: LoginState,
    pub login_text: String,
    pub quota_stopped: bool,
    pub quota_text: Option<String>,
    pub usage: Option<UsageView>,
    pub peers: Vec<RelayPeerView>,
    pub recent: Vec<String>,
    /// 큰 데이터(파일) 허용: 이번 단계에서는 항상 준비 중이다.
    pub big_data: BigDataView,
    /// 보안 저장소를 읽지 못한 이유(없으면 `None`).
    pub secrets_error: Option<String>,
    /// 엔진을 시작하지 못한 이유(신원 읽기 실패 등).
    pub start_error: Option<String>,
}

impl RelayStatus {
    pub fn empty() -> Self {
        RelayStatus {
            configured: false,
            enabled: true,
            email: String::new(),
            has_api_key: false,
            has_password: false,
            login: LoginState::NotConfigured,
            login_text: "아직 설정하지 않았어요".into(),
            quota_stopped: false,
            quota_text: None,
            usage: None,
            peers: Vec::new(),
            recent: Vec::new(),
            big_data: BigDataView {
                available: false,
                text: "준비 중",
            },
            secrets_error: None,
            start_error: None,
        }
    }
}

// ───────────────────────── 순수 규칙 ─────────────────────────

/// 상대 presence가 "온라인"인지(규격 6.9.6).
pub fn presence_fresh(v: &Value, server_now_ms: u64) -> bool {
    let Some(m) = v.as_object() else {
        return false;
    };
    if m.get("online").and_then(|x| x.as_bool()) != Some(true) {
        return false;
    }
    let Some(ls) = m.get("last_seen").and_then(|x| x.as_f64()) else {
        return false;
    };
    let age = server_now_ms as f64 - ls;
    age <= consts::PRESENCE_FRESH_MAX_MS as f64 && age >= -(consts::PRESENCE_FUTURE_MAX_MS as f64)
}

/// 상대 DEVICE_INFO를 못 받았을 때 다시 보내기까지(ms): 30초, 60초, 2분, 5분(상한).
pub fn resend_delay_ms(step: u32) -> u64 {
    [30_000, 60_000, 120_000, 300_000][(step as usize).min(3)]
}

/// 중계로 보낼 수 있는 소형 유형(6.6)인지. 파일·폴더 전송은 아직 구현하지 않았다.
pub fn relay_route_allowed(t: MsgType) -> bool {
    use MsgType::*;
    matches!(
        t,
        DeviceInfo
            | Error
            | ClipboardUpdate
            | Notification
            | NotificationDismiss
            | NotificationReply
            | SmsListRequest
            | SmsList
            | SmsNew
            | SmsSend
            | SmsSendResult
            | SettingsSync
            | SettingsSyncResult
            | DeviceStatus
            | ExtMessage
            | PageHandoff
            | PageHandoffAck
            // 잊은 파일 소환(2.35): 지문 서명 + 작은 자료만. 큰 파일·폴더 전송 경로는 아니다.
            | SummonReq
            | SummonRes
    )
}

fn peer_text(p: PeerPhase) -> &'static str {
    match p {
        PeerPhase::Off => "인터넷으로 연결하지 않아요",
        PeerPhase::Direct => "같은 Wi-Fi로 연결됨",
        PeerPhase::Waiting => "같은 Wi-Fi에서 찾는 중",
        PeerPhase::Starting => "인터넷으로 연결하는 중",
        PeerPhase::PeerOffline => "상대 기기가 꺼져 있거나 앱이 닫혀 있어요",
        PeerPhase::Exchanging => "인터넷으로 연결하는 중",
        PeerPhase::Connected => "연결됨 · 인터넷으로(느릴 수 있어요)",
        PeerPhase::KeyMissing => "다시 등록이 필요해요",
        PeerPhase::VersionMismatch => "앱 버전이 맞지 않아요. 두 기기를 모두 최신으로 바꿔 주세요",
        PeerPhase::LoginNeeded => "인터넷으로 보내기에 다시 로그인해 주세요",
        PeerPhase::Quota => "월 사용량 한도로 인터넷 연결이 멈췄어요(다음 달 1일 한국 시간 초기화)",
        PeerPhase::Network => "인터넷 연결을 확인해 주세요",
        PeerPhase::NotAllowed => "이 계정으로는 인터넷 연결이 허용되지 않아요",
    }
}

// ───────────────────────── 작업 상태 ─────────────────────────

struct PeerSess {
    peer_online: bool,
    last_poll: Option<u64>,
    next_poll: u64,
    poll_fail: u32,
    /// 이번 "온라인 구간"에서 내가 마지막으로 DEVICE_INFO를 보낸 시각.
    info_sent_at: Option<u64>,
    info_rx_at: Option<u64>,
    resend_step: u32,
    version_bad: bool,
    peer_name: Option<String>,
}

impl PeerSess {
    fn new() -> Self {
        PeerSess {
            peer_online: false,
            last_poll: None,
            next_poll: 0,
            poll_fail: 0,
            info_sent_at: None,
            info_rx_at: None,
            resend_step: 0,
            version_bad: false,
            peer_name: None,
        }
    }

    fn have_info(&self, now: u64) -> bool {
        self.info_rx_at
            .is_some_and(|rx| now.saturating_sub(rx) < 2 * consts::INFO_REFRESH_MS)
    }

    /// 상대 presence가 오프라인 <-> 온라인으로 바뀔 때. 이미 받은 상대 INFO(`info_rx_at`)는 지우지 않는다(X3).
    fn reset_episode(&mut self) {
        self.info_sent_at = None;
        self.resend_step = 0;
        self.version_bad = false;
    }
}

struct DelItem {
    key: String,
    tries: u32,
    next_at: u64,
}

#[derive(Default)]
struct Gate {
    login: Option<LoginState>,
}

/// 핸들러에 넘길 프레임(워커 잠금을 푼 뒤에 부른다).
struct Deferred {
    from: String,
    mt: MsgType,
    flags: Flags,
    rid: u64,
    msg: Message,
}

struct Worker {
    /// 이번 tick에서 받은, 핸들러가 처리할 프레임. 핸들러가 `send_frame`으로 다시 엔진을 써도 교착하지
    /// 않도록 tick이 워커 잠금을 푼 다음에 비운다.
    deferred: Vec<Deferred>,
    me: Option<([u8; 16], String, String)>,
    session: Option<Session>,
    expires_at: u64,
    login_blocked: Option<AuthError>,
    next_login_try: u64,
    login_fail_streak: u32,
    net_down: Option<NetError>,
    not_allowed: bool,
    password: Option<Secret>,
    password_loaded: bool,

    server_offset: Option<i64>,
    presence_online: bool,
    last_presence_write: Option<u64>,
    next_presence_try: u64,

    sessions: BTreeMap<String, PeerSess>,
    nc_since: HashMap<String, u64>,

    listener: Option<Listener>,
    rx: Option<Receiver<SseMsg>>,
    sse_connected: bool,
    cancel_streak: u32,
    queue: BTreeMap<String, Value>,
    seen: HashSet<String>,
    del_queue: Vec<DelItem>,

    keys: HashMap<String, (u32, Option<[u8; 32]>, u64)>,
    fails: HashMap<String, u32>,
    key_missing: HashSet<String>,

    persist: PersistState,
    usage: SmallUsage,
    last_flush: u64,
    usage_synced: bool,
    quota: Option<QuotaInfo>,

    rid_next: u64,
    log: VecDeque<String>,
    gate: Gate,
    /// 요청 번호 카운터 상태가 없었다(최초·소실): 첫 사용 때 서버 시각으로 올린다(X1).
    rid_fresh: bool,
    bulk_drain: bool,
    bad_root: bool,
    net_fail_since: Option<u64>,
    net_fail_streak: u32,
    presence_fail: u32,
    usage_fail: u32,
    usage_next_try: u64,
    flush_fail: u32,
    flush_next: u64,
    /// 로그인이 일시적으로 안 되는 이유(비밀번호 문제는 아님): 시도 과다 등.
    login_soft: Option<AuthError>,
    secrets_error: Option<String>,
    secrets_next_try: u64,
    identity_error: Option<String>,
    identity_next_try: u64,
    last_wall: u64,
    last_mono: u64,
    net_epoch: u64,
    /// 기기별 (내가 마지막으로 보낸 INFO, 상대 INFO를 받은) 시각. 세션을 넘어 기억한다(X3).
    info_mem: HashMap<String, (Option<u64>, Option<u64>)>,
}

impl Worker {
    fn note_net_fail(&mut self, e: NetError, now: u64) {
        self.net_down = Some(e);
        self.net_fail_since.get_or_insert(now);
        self.net_fail_streak = self.net_fail_streak.saturating_add(1);
    }

    fn note_net_ok(&mut self) {
        self.net_down = None;
        self.net_fail_since = None;
        self.net_fail_streak = 0;
    }

    /// 연결 실패가 약 90초 이상 이어졌다(카드에 "연결 안 됨"을 보인다).
    fn outage_long(&self, now: u64) -> bool {
        self.net_down.is_some()
            && self.net_fail_streak >= 3
            && self
                .net_fail_since
                .is_some_and(|t| now.saturating_sub(t) >= consts::NET_DOWN_SHOW_MS)
    }

    fn log(&mut self, s: &str) {
        if self.log.len() >= 30 {
            self.log.pop_front();
        }
        self.log.push_back(s.to_string());
    }
}

struct Shared {
    dir: std::path::PathBuf,
    store: Arc<AppStore>,
    secrets: Arc<dyn SecretBackend>,
    probe: Arc<dyn DirectProbe>,
    mono: ClockRef,
    wall: ClockRef,
    opts: RelayOptions,
    http: Arc<Http>,
    cfg: Mutex<RelayConfig>,
    state_file: StateFile,
    worker: Mutex<Worker>,
    view: Mutex<RelayStatus>,
    reset: AtomicBool,
    /// 잠자기 복귀·네트워크 바뀜: 스트림을 닫고 바로 다시 연결.
    resume: AtomicBool,
    /// 보안 저장소·신원 읽기를 다시 시도.
    retry: AtomicBool,
    /// 종료 중: 요청을 짧게 끊는다.
    fast: AtomicBool,
    stop: AtomicBool,
    wake: (Mutex<bool>, Condvar),
    handler: Mutex<Option<Arc<dyn FrameHandler>>>,
    tokens: Arc<TokenStore>,
}

pub struct RelayEngine {
    sh: Arc<Shared>,
    join: Mutex<Option<std::thread::JoinHandle<()>>>,
}

impl RelayEngine {
    /// 설정을 읽고 엔진을 만든다. 보안 저장소는 첫 사용 때까지 건드리지 않는다.
    pub fn start(
        dir: impl Into<std::path::PathBuf>,
        store: Arc<AppStore>,
        secrets: Arc<dyn SecretBackend>,
        probe: Arc<dyn DirectProbe>,
        mono: ClockRef,
        wall: ClockRef,
        opts: RelayOptions,
    ) -> Result<RelayEngine, String> {
        let dir = dir.into();
        let cfg = load_config(&dir);
        let state_file = StateFile::new(&dir);
        let loaded = state_file.load_opt();
        let rid_fresh = loaded.as_ref().is_none_or(|p| p.rid_reserved == 0);
        let persist = loaded.unwrap_or_default();
        let usage = SmallUsage {
            month: persist.usage.month.clone(),
            db_count: persist.usage.db_count,
            db_bytes: persist.usage.db_bytes,
            pend_count: persist.usage.pend_count,
            pend_bytes: persist.usage.pend_bytes,
            exhausted: false,
        };
        let rid_next = persist.rid_reserved.max(1);
        let worker = Worker {
            deferred: Vec::new(),
            me: None,
            session: None,
            expires_at: 0,
            login_blocked: None,
            next_login_try: 0,
            login_fail_streak: 0,
            net_down: None,
            not_allowed: false,
            password: None,
            password_loaded: false,
            server_offset: None,
            presence_online: false,
            last_presence_write: None,
            next_presence_try: 0,
            sessions: BTreeMap::new(),
            nc_since: HashMap::new(),
            listener: None,
            rx: None,
            sse_connected: false,
            cancel_streak: 0,
            queue: BTreeMap::new(),
            seen: HashSet::new(),
            del_queue: Vec::new(),
            keys: HashMap::new(),
            fails: HashMap::new(),
            key_missing: HashSet::new(),
            persist,
            usage,
            last_flush: 0,
            usage_synced: false,
            quota: None,
            rid_next,
            log: VecDeque::new(),
            gate: Gate::default(),
            rid_fresh,
            bulk_drain: false,
            bad_root: false,
            net_fail_since: None,
            net_fail_streak: 0,
            presence_fail: 0,
            usage_fail: 0,
            usage_next_try: 0,
            flush_fail: 0,
            flush_next: 0,
            login_soft: None,
            secrets_error: None,
            secrets_next_try: 0,
            identity_error: None,
            identity_next_try: 0,
            last_wall: 0,
            last_mono: 0,
            net_epoch: 0,
            info_mem: HashMap::new(),
        };
        let sh = Arc::new(Shared {
            dir,
            store,
            secrets,
            probe,
            mono,
            wall,
            http: Arc::new(Http::new()),
            cfg: Mutex::new(cfg),
            state_file,
            worker: Mutex::new(worker),
            view: Mutex::new(RelayStatus::empty()),
            reset: AtomicBool::new(true),
            resume: AtomicBool::new(false),
            retry: AtomicBool::new(false),
            fast: AtomicBool::new(false),
            stop: AtomicBool::new(false),
            wake: (Mutex::new(false), Condvar::new()),
            handler: Mutex::new(None),
            tokens: Arc::new(TokenStore::default()),
            opts,
        });
        let eng = RelayEngine {
            sh: sh.clone(),
            join: Mutex::new(None),
        };
        if sh.opts.spawn_worker {
            let s2 = sh.clone();
            let j = std::thread::Builder::new()
                .name("lb-relay".into())
                .spawn(move || {
                    while !s2.stop.load(Ordering::SeqCst) {
                        s2.tick();
                        let (m, cv) = &s2.wake;
                        let g = lock(m);
                        let _ = cv
                            .wait_timeout_while(g, s2.opts.tick, |w| {
                                !*w && !s2.stop.load(Ordering::SeqCst)
                            })
                            .map(|(mut g, _)| *g = false);
                    }
                })
                .map_err(|_| "중계 스레드를 시작하지 못했어요.".to_string())?;
            *lock(&eng.join) = Some(j);
        }
        Ok(eng)
    }

    /// 한 번 일한다(시험에서 직접 부른다).
    pub fn tick(&self) {
        self.sh.tick();
    }

    pub fn status(&self) -> RelayStatus {
        lock(&self.sh.view).clone()
    }

    pub fn config(&self) -> RelayConfig {
        lock(&self.sh.cfg).clone()
    }

    pub fn set_handler(&self, h: Option<Arc<dyn FrameHandler>>) {
        *lock(&self.sh.handler) = h;
    }

    fn wake(&self) {
        let (m, cv) = &self.sh.wake;
        *lock(m) = true;
        cv.notify_all();
    }

    /// 입력값으로 로그인해 본다(저장하지 않는다). 실패하면 쉬운 말 이유를 돌려준다.
    pub fn login_check(
        &self,
        email: &str,
        password: Option<&str>,
        api_key: &str,
    ) -> Result<(), String> {
        let email = email.trim();
        let api_key = config::clean_api_key(api_key);
        let api_key = api_key.as_str();
        validate_email(email).map_err(|e| e.to_string())?;
        validate_api_key(api_key).map_err(|e| e.to_string())?;
        let pw = match password.filter(|p| !p.is_empty()) {
            Some(p) => {
                validate_password(p).map_err(|e| e.to_string())?;
                Secret::new(p)
            }
            None => self
                .sh
                .stored_password()?
                .ok_or_else(|| "비밀번호를 입력해 주세요".to_string())?,
        };
        let ep = self.sh.endpoints();
        let key = Secret::new(api_key);
        let mut r = auth::sign_in(&self.sh.http, &ep, &key, email, &pw);
        // 로그인 확인은 되풀이해도 안전하다: 연결이 한 번 끊겼다면(와이파이 순간 끊김, 느린 PC) 한 번 더 해 본다.
        if matches!(r, Err(auth::AuthError::Network(_))) {
            std::thread::sleep(std::time::Duration::from_millis(400));
            r = auth::sign_in(&self.sh.http, &ep, &key, email, &pw);
        }
        r.map(|_| ()).map_err(|e| e.text().to_string())
    }

    /// 로그인에 성공하면 설정을 저장한다(비밀번호는 보안 저장소). 처음 저장하면 중계 스위치가 켜진다.
    pub fn save_login(
        &self,
        email: &str,
        password: Option<&str>,
        api_key: &str,
    ) -> Result<(), String> {
        self.login_check(email, password, api_key)?;
        let had = {
            let c = lock(&self.sh.cfg);
            c.has_login_fields() && self.sh.stored_password().ok().flatten().is_some()
        };
        if let Some(p) = password.filter(|p| !p.is_empty()) {
            self.sh.secrets.set(PASSWORD_SECRET, p)?;
        }
        {
            let mut c = lock(&self.sh.cfg);
            c.email = email.trim().to_string();
            c.api_key = config::clean_api_key(api_key);
            if !had {
                c.enabled = true;
            }
            save_config(&self.sh.dir, &c)?;
        }
        self.sh.reset.store(true, Ordering::SeqCst);
        self.wake();
        Ok(())
    }

    /// 사용 스위치(꺼면 "항상 직접만").
    pub fn set_enabled(&self, on: bool) -> Result<(), String> {
        {
            let mut c = lock(&self.sh.cfg);
            c.enabled = on;
            save_config(&self.sh.dir, &c)?;
        }
        self.wake();
        Ok(())
    }

    /// 저장된 비밀번호를 지운다(이메일·키는 남긴다). 중계 세션이 멈춘다.
    pub fn forget_password(&self) -> Result<(), String> {
        self.sh.secrets.delete(PASSWORD_SECRET)?;
        self.sh.reset.store(true, Ordering::SeqCst);
        self.wake();
        Ok(())
    }

    /// 6.6의 소형 프레임을 중계로 보낸다(세션이 있고 상대가 온라인일 때).
    pub fn send_frame(&self, device_id: &str, t: MsgType, msg: &Message) -> Result<(), RelayError> {
        if !relay_route_allowed(t) {
            return Err(RelayError::code(
                if matches!(
                    t,
                    MsgType::FileOffer
                        | MsgType::FileAccept
                        | MsgType::FileData
                        | MsgType::ChunkAck
                        | MsgType::TransferComplete
                        | MsgType::TransferCancel
                        | MsgType::TransferPause
                        | MsgType::TransferResume
                        | MsgType::TransferStatus
                        | MsgType::FileEnd
                ) {
                    ErrorCode::FeatureUnsupported
                } else {
                    ErrorCode::RouteNotAllowed
                },
            ));
        }
        let id = crate::appstore::normalize_device_id(device_id);
        let mut w = lock(&self.sh.worker);
        self.sh.send_msg(&mut w, &id, t, Flags::control(), msg)
    }

    /// 잠자기에서 깼거나 Wi-Fi가 바뀌었다: 스트림을 닫고 기다리지 않고 다시 연결한다(B5).
    pub fn network_changed(&self) {
        self.sh.resume.store(true, Ordering::SeqCst);
        self.wake();
    }

    /// 보안 저장소·기기 정보 읽기를 다시 시도한다([다시 읽기]·[다시 시도], B1·B3).
    pub fn retry(&self) {
        self.sh.retry.store(true, Ordering::SeqCst);
        self.wake();
    }

    /// 기기를 지웠다: 그 기기의 중계 상태(마지막 처리 번호, 세션, 키 캐시)를 정리한다.
    pub fn forget_device(&self, device_id: &str) {
        let id = crate::appstore::normalize_device_id(device_id);
        let mut w = lock(&self.sh.worker);
        w.persist.last.remove(&id);
        w.sessions.remove(&id);
        w.nc_since.remove(&id);
        w.keys.remove(&id);
        w.fails.remove(&id);
        w.key_missing.remove(&id);
        w.info_mem.remove(&id);
        self.sh.save_persist(&mut w);
    }

    /// 끝낸다: presence를 내리고 사용량을 반영하고 스레드를 멈춘다. 전체 3~5초 안에 끝낸다(최선 노력).
    pub fn shutdown(&self) {
        if self.sh.stop.swap(true, Ordering::SeqCst) {
            return;
        }
        self.sh.fast.store(true, Ordering::SeqCst);
        self.wake();
        let t0 = Instant::now();
        if let Some(j) = lock(&self.join).take() {
            while !j.is_finished() && t0.elapsed() < Duration::from_secs(2) {
                std::thread::sleep(Duration::from_millis(10));
            }
            if j.is_finished() {
                let _ = j.join();
            }
        }
        if let Some(mut w) = lock_until(&self.sh.worker, t0 + Duration::from_secs(3)) {
            self.sh.end_all(&mut w, "앱을 끝내요");
        }
    }
}

impl Drop for RelayEngine {
    fn drop(&mut self) {
        self.shutdown();
    }
}

// ───────────────────────── 엔진 본체 ─────────────────────────

impl Shared {
    fn endpoints(&self) -> Endpoints {
        match &self.opts.endpoints {
            Some(e) => e.clone(),
            None => {
                let db = lock(&self.cfg).db_url.clone();
                Endpoints::production(if validate_db_url(&db) {
                    &db
                } else {
                    config::DEFAULT_DB_URL
                })
            }
        }
    }

    fn db(&self) -> Db {
        Db::new(self.http.clone(), &self.endpoints().db, self.tokens.clone()).with_timeout(
            self.fast
                .load(Ordering::SeqCst)
                .then_some(Duration::from_millis(1200)),
        )
    }

    /// 저장된 비밀번호. 읽기 실패(`Err`)와 없음(`Ok(None)`)을 구분한다.
    fn stored_password(&self) -> Result<Option<Secret>, String> {
        match self.secrets.get(PASSWORD_SECRET) {
            Ok(p) => Ok(p.filter(|p| !p.is_empty()).map(Secret::new)),
            Err(_) => Err(secrets_read_error()),
        }
    }

    fn jitter() -> u8 {
        let mut j = [0u8; 1];
        let _ = getrandom::getrandom(&mut j);
        j[0]
    }

    /// 실패 횟수에 따른 기다림(ms): 1~60초 ±20%.
    fn bo(streak: u32) -> u64 {
        crate::link::backoff_ms(
            streak.saturating_sub(1),
            consts::BACKOFF_BASE_MS,
            consts::BACKOFF_MAX_MS,
            Self::jitter(),
        )
    }

    /// 429처럼 더 길게 쉬어야 할 때: 30초부터 최대 5분.
    fn bo_long(streak: u32) -> u64 {
        crate::link::backoff_ms(streak.saturating_sub(1), 30_000, 300_000, Self::jitter())
    }

    /// DB 오류를 화면용 상태에 반영하고 다음 시도까지의 기다림(ms)을 돌려준다.
    fn db_fail(&self, w: &mut Worker, e: DbError, streak: u32, now: u64) -> u64 {
        match e {
            DbError::Net(n) => {
                w.note_net_fail(n, now);
                Self::bo(streak)
            }
            DbError::TooMany => {
                w.note_net_fail(NetError::Server, now);
                Self::bo_long(streak)
            }
            DbError::Server => {
                w.note_net_fail(NetError::Server, now);
                Self::bo(streak)
            }
            _ => Self::bo(streak),
        }
    }

    fn server_now(&self, w: &Worker) -> u64 {
        let local = self.wall.now_ms() as i64;
        (local + w.server_offset.unwrap_or(0)).max(0) as u64
    }

    fn save_persist(&self, w: &mut Worker) {
        w.persist.usage = config::UsagePersist {
            month: w.usage.month.clone(),
            db_count: w.usage.db_count,
            db_bytes: w.usage.db_bytes,
            pend_count: w.usage.pend_count,
            pend_bytes: w.usage.pend_bytes,
        };
        let _ = self.state_file.save(&w.persist);
    }

    fn next_rid(&self, w: &mut Worker) -> u64 {
        if w.rid_fresh {
            // 상태 파일이 없었다(최초·소실): 이전에 쓴 어떤 번호보다 크도록 서버 시각(ms)으로 시작한다(규격 6.9.7).
            w.rid_fresh = false;
            let t = self.server_now(w);
            w.rid_next = w.rid_next.max(w.persist.rid_reserved + 1).max(t);
        }
        if w.rid_next >= w.persist.rid_reserved {
            w.persist.rid_reserved = w.rid_next + 1000;
            self.save_persist(w);
        }
        let v = w.rid_next;
        w.rid_next += 1;
        v
    }

    // ── 로그인 ──

    fn load_password(&self, w: &mut Worker) {
        if w.password_loaded {
            return;
        }
        let now = self.mono.now_ms();
        if now < w.secrets_next_try {
            return;
        }
        match self.stored_password() {
            Ok(p) => {
                w.password = p;
                w.password_loaded = true;
                w.secrets_error = None;
            }
            Err(e) => {
                // 읽기 실패는 "없음"이 아니다: 로그인 필요로 굳히지 않고 나중에 다시 읽는다.
                w.password = None;
                w.secrets_error = Some(e);
                w.secrets_next_try = now + 30_000;
            }
        }
    }

    /// 토큰을 준비한다. 만료 임박·인증 오류 표시가 있으면 갱신하고, 안 되면 다시 로그인한다.
    /// 반환: 지금 DB를 쓸 수 있는지. 백오프 중에는 만료·stale 토큰으로 요청하지 않는다.
    /// "다시 로그인" 상태(`login_blocked`)는 서버가 인증 정보를 거부했을 때만 된다.
    fn ensure_login(&self, w: &mut Worker, cfg: &RelayConfig, now: u64) -> bool {
        self.load_password(w);
        let stale = self.tokens.is_stale();
        let need_refresh = w
            .session
            .as_ref()
            .is_some_and(|_| stale || now + consts::TOKEN_REFRESH_BEFORE_MS >= w.expires_at);
        if w.session.is_some() && !need_refresh {
            return true;
        }
        let usable = w.session.is_some() && !stale && now < w.expires_at;
        if w.login_blocked.is_some() {
            return false;
        }
        if now < w.next_login_try || self.fast.load(Ordering::SeqCst) {
            return usable;
        }
        let ep = self.endpoints();
        let key = Secret::new(cfg.api_key.clone());
        if let Some(s) = w.session.clone() {
            match auth::refresh(&self.http, &ep, &key, &s.refresh_token) {
                Ok(n) => {
                    self.set_session(w, n, now);
                    w.note_net_ok();
                    w.login_soft = None;
                    return true;
                }
                Err(AuthError::Network(e)) => {
                    w.note_net_fail(e, now);
                    self.backoff_login(w, now);
                    return usable;
                }
                Err(AuthError::RefreshInvalid) | Err(AuthError::Unknown) => {
                    w.log("로그인이 만료돼 다시 로그인해요");
                    w.session = None;
                    self.tokens.set(None);
                }
                Err(e) => {
                    let ok = self.login_failed(w, e, now);
                    return ok && usable;
                }
            }
        }
        let Some(pw) = w.password.clone() else {
            if w.secrets_error.is_none() {
                w.login_blocked = Some(AuthError::WrongPassword);
            }
            return false;
        };
        match auth::sign_in(&self.http, &ep, &key, &cfg.email, &pw) {
            Ok(n) => {
                self.set_session(w, n, now);
                w.note_net_ok();
                w.login_soft = None;
                w.login_fail_streak = 0;
                w.log("로그인했어요");
                true
            }
            Err(e) => {
                let ok = self.login_failed(w, e, now);
                ok && w.session.is_some()
            }
        }
    }

    fn login_failed(&self, w: &mut Worker, e: AuthError, now: u64) -> bool {
        if let AuthError::Network(n) = e {
            w.note_net_fail(n, now);
            self.backoff_login(w, now);
        } else if e.needs_user() {
            w.login_blocked = Some(e);
            w.log("로그인이 거부됐어요(다시 로그인 필요)");
        } else if e == AuthError::TooMany {
            // 시도 과다: 비밀번호 문제가 아니다. 5분 이상 쉰다.
            w.login_soft = Some(e);
            w.login_fail_streak = w.login_fail_streak.saturating_add(1);
            w.next_login_try = now
                + crate::link::backoff_ms(
                    w.login_fail_streak - 1,
                    consts::TOO_MANY_BASE_MS,
                    consts::TOO_MANY_MAX_MS,
                    Self::jitter(),
                );
            w.log("로그인 시도가 너무 많아 한참 쉬어요");
        } else {
            w.login_soft = Some(e);
            w.note_net_fail(NetError::Protocol, now);
            self.backoff_login(w, now);
        }
        w.session.is_some() && now < w.expires_at && !self.tokens.is_stale()
    }

    fn backoff_login(&self, w: &mut Worker, now: u64) {
        w.login_fail_streak = w.login_fail_streak.saturating_add(1);
        w.next_login_try = now
            + crate::link::backoff_ms(
                w.login_fail_streak - 1,
                consts::BACKOFF_BASE_MS,
                consts::BACKOFF_MAX_MS,
                Self::jitter(),
            );
    }

    fn set_session(&self, w: &mut Worker, s: Session, now: u64) {
        w.expires_at = now + s.expires_in_s.saturating_mul(1000);
        self.tokens.set(Some(s.id_token.clone()));
        w.session = Some(s);
        w.login_fail_streak = 0;
        w.next_login_try = 0;
    }

    /// 호출 한 번. 인증 오류면 토큰을 갱신하고 한 번 더 시도한다.
    fn call<T>(
        &self,
        w: &mut Worker,
        cfg: &RelayConfig,
        f: impl Fn(&Db) -> Result<T, DbError>,
    ) -> Result<T, DbError> {
        let now = self.mono.now_ms();
        // 토큰이 없거나 만료·stale이면 요청을 보내기 전에 갱신한다(백오프 중이면 요청하지 않고 보류).
        if (w.session.is_none() || self.tokens.is_stale() || now >= w.expires_at)
            && !self.ensure_login(w, cfg, now)
        {
            return Err(self.login_gate_error(w));
        }
        let db = self.db();
        match f(&db) {
            Err(DbError::AuthExpired) => {
                self.tokens.mark_stale();
                if self.ensure_login(w, cfg, now) {
                    match f(&db) {
                        // 새 토큰도 거부: 인증 정보 거부로 단정하지 않고 나중에 다시(고착 방지).
                        Err(DbError::AuthExpired) => Err(DbError::Server),
                        o => o,
                    }
                } else {
                    Err(self.login_gate_error(w))
                }
            }
            other => other,
        }
    }

    /// 로그인이 안 돼서 요청을 못 보낼 때의 오류: 서버가 인증을 거부한 경우만 `AuthExpired`.
    fn login_gate_error(&self, w: &Worker) -> DbError {
        if w.login_blocked.is_some() {
            DbError::AuthExpired
        } else {
            DbError::Net(w.net_down.unwrap_or(NetError::Offline))
        }
    }

    // ── 한 번 일하기 ──

    fn tick(&self) {
        let frames = {
            let mut w = lock(&self.worker);
            if self.stop.load(Ordering::SeqCst) {
                return;
            }
            self.tick_inner(&mut w);
            self.publish(&w);
            std::mem::take(&mut w.deferred)
        };
        // 워커 잠금 밖에서 핸들러를 부른다: 핸들러가 `send_frame`(ACK 등)을 불러도 교착하지 않는다.
        if frames.is_empty() {
            return;
        }
        let h = lock(&self.handler).clone();
        if let Some(h) = h {
            for f in frames {
                h.on_frame(&f.from, f.mt, f.flags, f.rid, &f.msg);
            }
        }
    }

    fn tick_inner(&self, w: &mut Worker) {
        let now = self.mono.now_ms();
        let cfg = lock(&self.cfg).clone();
        // 잠자기·시계 점프: 단조 시계가 멈춘 사이 벽시계가 더 흘렀다면 토큰 만료 판단을 그만큼 당기고 다시 연결.
        let wall = self.wall.now_ms();
        if w.last_wall != 0 {
            let dw = wall.saturating_sub(w.last_wall);
            let dm = now.saturating_sub(w.last_mono);
            if dw > dm + consts::SLEEP_GAP_MS {
                w.expires_at = w.expires_at.saturating_sub(dw - dm);
                self.tokens.mark_stale();
                self.resume_net(w, "잠자기에서 돌아와 다시 연결해요");
            }
        }
        w.last_wall = wall;
        w.last_mono = now;
        let ep = self.probe.net_epoch();
        if ep != w.net_epoch {
            if w.net_epoch != u64::MAX && w.last_wall != 0 {
                self.resume.store(true, Ordering::SeqCst);
            }
            w.net_epoch = ep;
        }
        if self.resume.swap(false, Ordering::SeqCst) {
            self.resume_net(w, "네트워크가 바뀌어 다시 연결해요");
        }
        if self.retry.swap(false, Ordering::SeqCst) {
            w.password_loaded = false;
            w.secrets_next_try = 0;
            w.identity_next_try = 0;
            w.identity_error = None;
        }
        if self.reset.swap(false, Ordering::SeqCst) {
            // 로그인 정보가 바뀌었다: 세션을 정리하고 처음부터.
            self.end_all(w, "로그인 정보가 바뀌었어요");
            w.session = None;
            self.tokens.set(None);
            w.login_blocked = None;
            w.net_down = None;
            w.not_allowed = false;
            w.next_login_try = 0;
            w.login_fail_streak = 0;
            w.password_loaded = false;
            w.secrets_next_try = 0;
            w.login_soft = None;
            w.nc_since.clear();
        }
        self.load_password(w);
        let configured = cfg.has_login_fields() && w.password.is_some();
        if !configured {
            w.gate.login = Some(if w.secrets_error.is_some() {
                LoginState::SecretsError
            } else {
                LoginState::NotConfigured
            });
            self.end_all(w, "");
            return;
        }
        if !cfg.enabled {
            w.gate.login = Some(LoginState::Off);
            self.end_all(w, "");
            return;
        }
        if !self.probe.active() {
            w.gate.login = Some(LoginState::Idle);
            self.end_all(w, "");
            return;
        }
        w.gate.login = None;

        // 0. 내 신원
        if w.me.is_none() {
            if now < w.identity_next_try {
                return;
            }
            match self
                .store
                .load_or_create_identity(&crate::appstore::default_device_name())
            {
                Ok((_, id, name)) => match lb_core::util::uuid_to_bytes(&id) {
                    Some(b) => {
                        w.me = Some((b, id, name));
                        w.identity_error = None;
                    }
                    None => {
                        w.identity_error = Some("이 컴퓨터의 기기 정보가 올바르지 않아요".into());
                        w.identity_next_try = now + 10_000;
                        return;
                    }
                },
                Err(_) => {
                    w.identity_error = Some(if cfg!(target_os = "macos") {
                        "이 컴퓨터의 기기 정보를 읽지 못했어요. 키체인 팝업이 뜨면 [항상 허용]을 누르고 [다시 시도]를 눌러 주세요".into()
                    } else {
                        "이 컴퓨터의 기기 정보를 읽지 못했어요. 잠시 뒤 [다시 시도]를 눌러 주세요"
                            .into()
                    });
                    w.identity_next_try = now + 10_000;
                    return;
                }
            }
        }

        // 1. 기기별로 세션이 필요한지
        let devices = self.store.devices().unwrap_or_default();
        let ids: HashSet<String> = devices.iter().map(|d| d.device_id.clone()).collect();
        w.sessions.retain(|id, _| ids.contains(id));
        w.nc_since.retain(|id, _| ids.contains(id));
        let window = self.opts.search_window.as_millis() as u64;
        let mut wanted: Vec<String> = Vec::new();
        for d in &devices {
            let direct = self.probe.direct_connected(&d.device_id);
            if direct {
                w.nc_since.remove(&d.device_id);
                if w.sessions.remove(&d.device_id).is_some() {
                    w.log(&format!(
                        "{}: 직접 연결이 돼서 인터넷 연결을 정리했어요",
                        d.name
                    ));
                }
                continue;
            }
            let since = *w.nc_since.entry(d.device_id.clone()).or_insert(now);
            if now.saturating_sub(since) >= window || w.sessions.contains_key(&d.device_id) {
                if self.key_for(w, d).is_none() {
                    w.key_missing.insert(d.device_id.clone());
                    continue;
                }
                if w.fails.get(&d.device_id).copied().unwrap_or(0) < 3 {
                    w.key_missing.remove(&d.device_id);
                }
                wanted.push(d.device_id.clone());
            }
        }

        // 2. 월·한도
        self.sync_month(w);
        if w.quota.is_some() {
            self.end_all(w, "");
            return;
        }

        // 3. 필요한 세션이 없으면 정리
        if wanted.is_empty() {
            if !w.sessions.is_empty() || w.presence_online || w.listener.is_some() {
                self.end_all(w, "");
            }
            return;
        }

        // 4. 로그인
        if !self.ensure_login(w, &cfg, now) {
            // 로그인 없이는 세션을 만들 수 없다. 이미 있는 세션은 그대로 둔다(토큰이 곧 돌아올 수 있다).
            for id in &wanted {
                if !w.sessions.contains_key(id) {
                    let s = Self::new_sess(w, id, now);
                    w.sessions.insert(id.clone(), s);
                }
            }
            return;
        }
        for id in &wanted {
            if !w.sessions.contains_key(id) {
                let s = Self::new_sess(w, id, now);
                w.sessions.insert(id.clone(), s);
                w.log("인터넷 연결을 시작해요");
            }
        }
        w.sessions.retain(|id, _| wanted.contains(id));

        // 5. presence
        if now >= w.next_presence_try
            && w.last_presence_write
                .is_none_or(|t| now.saturating_sub(t) >= consts::PRESENCE_WRITE_INTERVAL_MS)
            && !self.write_presence(w, &cfg, true, now)
        {
            return;
        }

        self.sync_month(w);

        // 5b. 이번 달 사용량(다른 기기가 쓴 것 포함)을 세션 시작 때 한 번 읽는다(월이 확정된 뒤, 실패하면 백오프)
        if !w.usage_synced && !w.usage.month.is_empty() && now >= w.usage_next_try {
            let month = w.usage.month.clone();
            match self.call(w, &cfg, |db| usage::fetch(db, &month)) {
                Ok((c, b)) => {
                    w.usage.db_count = c;
                    w.usage.db_bytes = b;
                    w.usage_synced = true;
                    w.usage_fail = 0;
                }
                Err(e) => {
                    w.usage_fail = w.usage_fail.saturating_add(1);
                    let d = self.db_fail(w, e, w.usage_fail, now);
                    w.usage_next_try = now + d;
                }
            }
        }
        if self.stop.load(Ordering::SeqCst) {
            return;
        }

        // 6. 구독과 수신
        if w.bulk_drain {
            self.bulk_drain(w, &cfg, &devices, now);
        }
        if !w.bulk_drain {
            self.ensure_listener(w);
        }
        self.drain_stream(w);
        if w.bad_root {
            w.bad_root = false;
            if let Some((_, me, _)) = w.me.clone() {
                let path = format!("v1/devices/{me}/inbox");
                let _ = self.call(w, &cfg, |db| db.delete(&path));
            }
        }
        self.process_queue(w, &cfg, &devices, now);

        // 7. 기기별: 상대 presence, DEVICE_INFO
        let ids: Vec<String> = w.sessions.keys().cloned().collect();
        for id in ids {
            if w.quota.is_some() || self.stop.load(Ordering::SeqCst) {
                break;
            }
            self.session_step(w, &cfg, &devices, &id, now);
        }

        // 8. 삭제 재시도, 사용량 반영
        self.retry_deletes(w, &cfg, now);
        if now >= w.flush_next && w.usage.flush_due(w.last_flush, now) {
            self.flush_usage(w, &cfg, now);
        }
    }

    /// 새 세션. 5분 안에 DEVICE_INFO를 교환했다고 기억하면 즉시 재전송하지 않도록 이어받는다(X3).
    fn new_sess(w: &Worker, id: &str, now: u64) -> PeerSess {
        let mut s = PeerSess::new();
        if let Some((sent, rx)) = w.info_mem.get(id) {
            if let Some(r) = rx.filter(|r| now.saturating_sub(*r) < consts::INFO_RECENT_MS) {
                s.info_rx_at = Some(r);
                s.info_sent_at = sent.or(Some(r));
            }
        }
        s
    }

    /// 서버 시각을 안 뒤에만 월을 확정한다. 시계 오류로 굳은 미래 월은 서버 월로 되돌린다(규격 6.9.8).
    fn sync_month(&self, w: &mut Worker) {
        if w.server_offset.is_none() {
            return;
        }
        let sn = self.server_now(w);
        let month = lb_core::usage::kst_month_key(sn);
        if w.usage.fix_future(&month) {
            w.quota = None;
            w.usage_synced = false;
            w.log("사용량 달이 서버 시각보다 앞서 있어 바로잡았어요");
            self.save_persist(w);
        }
        if w.usage.roll(&month) {
            let _ = w.quota.take();
            w.usage_synced = false;
            w.log("새 달이 시작돼서 사용량을 처음부터 세요");
            self.save_persist(w);
        }
    }

    /// 잠자기 복귀·네트워크 바뀜: 스트림을 닫고 기다림을 모두 0으로 하여 곧바로 다시 연결한다.
    fn resume_net(&self, w: &mut Worker, why: &str) {
        if let Some(mut l) = w.listener.take() {
            l.stop();
        }
        w.rx = None;
        w.sse_connected = false;
        w.next_login_try = 0;
        w.login_fail_streak = 0;
        w.next_presence_try = 0;
        w.presence_fail = 0;
        w.last_presence_write = None;
        w.usage_next_try = 0;
        w.usage_fail = 0;
        w.flush_next = 0;
        w.flush_fail = 0;
        for s in w.sessions.values_mut() {
            s.next_poll = 0;
            s.poll_fail = 0;
        }
        if !w.sessions.is_empty() {
            w.log(why);
        }
    }

    /// 큰 inbox를 비운다: 키 목록(`shallow`)만 받아 항목을 하나씩 가져와 처리·삭제한 뒤 스트림을 다시 연결한다.
    fn bulk_drain(&self, w: &mut Worker, cfg: &RelayConfig, devices: &[DeviceRecord], now: u64) {
        let Some((_, me, _)) = w.me.clone() else {
            return;
        };
        let path = format!("v1/devices/{me}/inbox");
        let t0 = Instant::now();
        while t0.elapsed() < Duration::from_secs(3) && !self.stop.load(Ordering::SeqCst) {
            let keys = match self.call(w, cfg, |db| db.get_shallow(&path)) {
                Ok(k) => k,
                Err(_) => return,
            };
            if keys.is_empty() {
                w.bulk_drain = false;
                w.log("쌓인 받은 메시지를 모두 비웠어요");
                return;
            }
            for k in keys.into_iter().take(20) {
                let ip = format!("{path}/{k}");
                match self.call(w, cfg, |db| db.get(&ip)) {
                    Ok(Value::Null) => {}
                    Ok(v) => self.process_entry(w, cfg, devices, &k, &v, now),
                    Err(DbError::Net(NetError::Protocol)) => {
                        // 너무 커서 읽을 수 없는 항목: 지운다.
                        self.delete_entry(w, cfg, &k, now);
                    }
                    Err(_) => return,
                }
            }
        }
    }

    fn key_for(&self, w: &mut Worker, d: &DeviceRecord) -> Option<[u8; 32]> {
        let now = self.mono.now_ms();
        if let Some((ep, k, at)) = w.keys.get(&d.device_id) {
            if *ep == d.key_epoch && (k.is_some() || now.saturating_sub(*at) < 30_000) {
                return *k;
            }
        }
        let k = self.store.relay_key(&d.device_id).ok().flatten();
        w.keys.insert(d.device_id.clone(), (d.key_epoch, k, now));
        k
    }

    // ── presence ──

    /// 내 presence를 쓴다. 성공하면 서버 시각 오프셋도 갱신한다. 반환: 계속해도 되는지.
    fn write_presence(&self, w: &mut Worker, cfg: &RelayConfig, online: bool, now: u64) -> bool {
        let Some((_, me, _)) = w.me.clone() else {
            return false;
        };
        let body = serde_json::json!({"online": online, "last_seen": {".sv": "timestamp"}});
        let t0 = self.wall.now_ms() as i64;
        let path = format!("v1/devices/{me}/presence");
        let r = self.call(w, cfg, |db| db.put(&path, &body));
        let t1 = self.wall.now_ms() as i64;
        match r {
            Ok((v, date)) => {
                if let Some(ls) = v.get("last_seen").and_then(|x| x.as_i64()) {
                    w.server_offset = Some(ls - (t0 + t1) / 2);
                } else if let Some(d) = date {
                    w.server_offset = Some(d as i64 + 500 - (t0 + t1) / 2);
                }
                w.presence_online = online;
                w.last_presence_write = Some(now);
                w.presence_fail = 0;
                w.note_net_ok();
                w.not_allowed = false;
                true
            }
            Err(DbError::Denied) => {
                if !w.not_allowed {
                    w.log("이 계정은 인터넷 연결이 허용되지 않아요");
                }
                w.not_allowed = true;
                w.next_presence_try = now + 60_000;
                false
            }
            Err(DbError::AuthExpired) => {
                w.log("로그인이 거부됐어요(다시 로그인 필요)");
                w.login_blocked.get_or_insert(AuthError::WrongPassword);
                false
            }
            Err(e) => {
                w.presence_fail = w.presence_fail.saturating_add(1);
                let d = self.db_fail(w, e, w.presence_fail, now);
                w.next_presence_try = now + d;
                false
            }
        }
    }

    // ── 구독 ──

    fn ensure_listener(&self, w: &mut Worker) {
        if w.listener.is_some() {
            return;
        }
        let Some((_, me, _)) = w.me.clone() else {
            return;
        };
        let (tx, rx) = channel();
        w.listener = Some(Listener::spawn_with(
            self.db(),
            format!("v1/devices/{me}/inbox"),
            tx,
            self.opts.listen,
        ));
        w.rx = Some(rx);
        w.sse_connected = false;
    }

    fn drain_stream(&self, w: &mut Worker) {
        loop {
            let Some(rx) = w.rx.as_ref() else {
                return;
            };
            let msg = match rx.try_recv() {
                Ok(m) => m,
                Err(TryRecvError::Empty) => return,
                Err(TryRecvError::Disconnected) => {
                    w.rx = None;
                    return;
                }
            };
            match msg {
                SseMsg::Connected => {
                    // 연속 `cancel` 횟수는 연결 성공만으로 지우지 않는다(데이터를 받아야 0).
                    w.sse_connected = true;
                    w.note_net_ok();
                }
                SseMsg::Data => {
                    w.cancel_streak = 0;
                }
                SseMsg::Ended(why) => {
                    w.sse_connected = false;
                    match why {
                        EndReason::Cancelled | EndReason::Denied => {
                            w.cancel_streak += 1;
                            if w.cancel_streak >= 2 {
                                w.not_allowed = true;
                            }
                        }
                        EndReason::TooBig => {
                            w.log("받은 메시지가 너무 많이 쌓여 하나씩 비워요");
                            if let Some(mut l) = w.listener.take() {
                                l.stop();
                            }
                            w.rx = None;
                            w.bulk_drain = true;
                            return;
                        }
                        EndReason::AuthRevoked => {}
                        EndReason::Io | EndReason::Idle | EndReason::HttpError(_) => {
                            w.log("수신 연결이 끊겨서 다시 이어요");
                        }
                        _ => {}
                    }
                }
                SseMsg::Change(InboxChange::Entry(k, v)) => {
                    if w.seen.insert(k.clone()) {
                        w.queue.insert(k, v);
                    }
                }
                SseMsg::Change(InboxChange::Removed(k)) => {
                    w.seen.remove(&k);
                    w.queue.remove(&k);
                }
                SseMsg::Change(InboxChange::BadRoot) => {
                    w.bad_root = true;
                }
                SseMsg::Change(_) => {}
            }
            if w.seen.len() > 4096 {
                w.seen.clear();
            }
        }
    }

    // ── 기기별 단계 ──

    fn session_step(
        &self,
        w: &mut Worker,
        cfg: &RelayConfig,
        devices: &[DeviceRecord],
        id: &str,
        now: u64,
    ) {
        if !devices.iter().any(|d| d.device_id == id) {
            return;
        }
        // 상대 presence
        let due = w.sessions.get(id).is_some_and(|s| now >= s.next_poll);
        if due {
            let path = format!("v1/devices/{id}/presence");
            let r = self.call(w, cfg, |db| db.get(&path));
            let sn = self.server_now(w);
            match r {
                Ok(v) => {
                    w.note_net_ok();
                    let fresh = presence_fresh(&v, sn);
                    if let Some(s) = w.sessions.get_mut(id) {
                        let first = s.last_poll.is_none();
                        s.last_poll = Some(now);
                        s.next_poll = now + consts::PEER_PRESENCE_POLL_MS;
                        s.poll_fail = 0;
                        if first {
                            s.peer_online = fresh;
                        } else if fresh && !s.peer_online {
                            s.peer_online = true;
                            // 꺼진 줄 알던 사이에 들은 '버전 안 맞음'은 방금 켜진 상대의 새 소식이다: 지우면 다시 듣지 못한다(재전송 방지).
                            // 옛 소식은 오프라인이 될 때 이미 지웠다.
                            let bad = s.version_bad;
                            s.reset_episode();
                            s.version_bad = bad;
                        } else if !fresh && s.peer_online {
                            s.peer_online = false;
                            s.reset_episode();
                        }
                    }
                }
                Err(e) => {
                    let fails = {
                        let s = w.sessions.get_mut(id);
                        match s {
                            Some(s) => {
                                s.last_poll = Some(now);
                                s.poll_fail = s.poll_fail.saturating_add(1);
                                s.poll_fail
                            }
                            None => 1,
                        }
                    };
                    let d = self.db_fail(w, e, fails, now);
                    if let Some(s) = w.sessions.get_mut(id) {
                        s.next_poll = now + d;
                    }
                }
            }
        }
        // DEVICE_INFO
        let (online, sent_at, have, step, version_bad) = match w.sessions.get(id) {
            Some(s) => (
                s.peer_online,
                s.info_sent_at,
                s.have_info(now),
                s.resend_step,
                s.version_bad,
            ),
            None => return,
        };
        // 버전이 안 맞아도 상대가 까닭을 알게 내 INFO를 한 번은 보낸다(그 뒤로는 되풀이하지 않는다).
        if !online || (version_bad && sent_at.is_some()) {
            return;
        }
        let send_now = match sent_at {
            None => true,
            Some(t) if have => now.saturating_sub(t) >= consts::INFO_REFRESH_MS,
            Some(t) => now.saturating_sub(t) >= resend_delay_ms(step.saturating_sub(1)),
        };
        // 어떤 경우에도 직전 전송 후 20초 안에는 다시 보내지 않는다(폭주 방지).
        let floor_ok = w
            .info_mem
            .get(id)
            .and_then(|m| m.0)
            .is_none_or(|t| now.saturating_sub(t) >= consts::INFO_REPLY_GAP_MS);
        if send_now && floor_ok {
            let info = self.my_device_info(w);
            match self.send_msg(
                w,
                id,
                MsgType::DeviceInfo,
                Flags::control(),
                &Message::DeviceInfo(info),
            ) {
                Ok(()) => {
                    w.info_mem.entry(id.to_string()).or_default().0 = Some(now);
                    if let Some(s) = w.sessions.get_mut(id) {
                        s.info_sent_at = Some(now);
                        if !have {
                            s.resend_step = s.resend_step.saturating_add(1);
                        }
                    }
                }
                Err(e) => {
                    if e.code == ErrorCode::RelayQuota {
                        self.hit_quota(w, e.quota);
                    } else if let Some(s) = w.sessions.get_mut(id) {
                        // 실패해도 곧바로 다시 하지 않는다.
                        s.info_sent_at = Some(now);
                    }
                }
            }
        }
    }

    fn my_device_info(&self, w: &Worker) -> DeviceInfo {
        let (_, id, name) = w.me.clone().unwrap_or_default_me();
        let mut nonce = [0u8; 16];
        let _ = getrandom::getrandom(&mut nonce);
        DeviceInfo {
            device_id: id,
            name,
            platform: if cfg!(target_os = "macos") {
                Platform::Macos
            } else {
                Platform::Windows
            },
            os_version: Some(std::env::consts::OS.to_string()),
            app_version: self.opts.app_version.clone(),
            proto_min: 1,
            proto_max: 1,
            session_nonce: b64_encode(&nonce),
            features: Vec::new(),
            max_parallel_transfers: 4,
            chunk_size_max: lb_core::frame::MAX_CHUNK_DATA as u32,
            relay_enabled: true,
            mode: AppMode::AllDevices,
            ts: Some(self.server_now(w)),
        }
    }

    // ── 보내기 ──

    fn hit_quota(&self, w: &mut Worker, q: Option<QuotaInfo>) {
        let sn = self.server_now(w);
        w.quota = Some(q.unwrap_or_else(|| w.usage.quota(sn)));
        w.log("월 사용량 한도에 닿아 인터넷 연결을 멈췄어요");
    }

    /// 메시지 하나를 프레임으로 만들어 보낸다.
    fn send_msg(
        &self,
        w: &mut Worker,
        id: &str,
        t: MsgType,
        flags: Flags,
        msg: &Message,
    ) -> Result<(), RelayError> {
        let cfg = lock(&self.cfg).clone();
        let Some((me_b, _, _)) = w.me.clone() else {
            return Err(RelayError::code(ErrorCode::RelayUnavailable));
        };
        if w.session.is_none() || w.server_offset.is_none() {
            return Err(RelayError::code(ErrorCode::RelayUnavailable));
        }
        if !w.sessions.get(id).is_some_and(|s| s.peer_online) && t != MsgType::DeviceInfo {
            return Err(RelayError::code(ErrorCode::PeerOffline));
        }
        let Some(rec) = self
            .store
            .devices()
            .ok()
            .and_then(|d| d.into_iter().find(|d| d.device_id == id))
        else {
            return Err(RelayError::code(ErrorCode::NotPaired));
        };
        let Some(master) = self.key_for(w, &rec) else {
            return Err(RelayError::code(ErrorCode::RelayKeyMissing));
        };
        let Some(peer_b) = lb_core::util::uuid_to_bytes(id) else {
            return Err(RelayError::code(ErrorCode::Malformed));
        };
        let body = msg.encode().map_err(RelayError::code)?;
        let rid = self.next_rid(w);
        let frame = encode_frame(t, flags, me_b, rid, &body).map_err(RelayError::code)?;
        let sn = self.server_now(w);
        let mut nonce = [0u8; 12];
        let _ = getrandom::getrandom(&mut nonce);
        let entry = wire::build_entry(
            &master,
            &me_b,
            &peer_b,
            rec.key_epoch,
            sn + wire::ttl_ms(t),
            &frame,
            nonce,
        )
        .map_err(RelayError::code)?;
        let bytes = entry.to_string().len() as u64;
        if let Err(q) = w.usage.check(bytes, sn) {
            self.hit_quota(w, Some(q));
            return Err(RelayError {
                code: ErrorCode::RelayQuota,
                quota: Some(q),
            });
        }
        let path = format!("v1/devices/{id}/inbox");
        match self.call(w, &cfg, |db| db.post(&path, &entry)) {
            Ok(_) => {
                w.usage.record_sent(bytes);
                self.save_persist(w);
                w.net_down = None;
                Ok(())
            }
            Err(DbError::Net(e)) => {
                w.net_down = Some(e);
                Err(RelayError::code(ErrorCode::RelayUnavailable))
            }
            Err(DbError::Denied) => {
                w.log("서버가 보내기를 거부했어요(규칙)");
                Err(RelayError::code(ErrorCode::RelayUnavailable))
            }
            Err(_) => Err(RelayError::code(ErrorCode::RelayUnavailable)),
        }
    }

    // ── 받기 ──

    fn process_queue(&self, w: &mut Worker, cfg: &RelayConfig, devices: &[DeviceRecord], now: u64) {
        let items: Vec<(String, Value)> = std::mem::take(&mut w.queue).into_iter().collect();
        let t0 = Instant::now();
        let mut it = items.into_iter();
        for (key, v) in it.by_ref() {
            self.process_entry(w, cfg, devices, &key, &v, now);
            // 한 번에 너무 오래 잡고 있지 않는다(나머지는 다음 틱).
            if t0.elapsed() > Duration::from_secs(3) || self.stop.load(Ordering::SeqCst) {
                break;
            }
        }
        for (k, v) in it {
            w.queue.insert(k, v);
        }
    }

    fn delete_entry(&self, w: &mut Worker, cfg: &RelayConfig, key: &str, now: u64) {
        let Some((_, me, _)) = w.me.clone() else {
            return;
        };
        let path = format!("v1/devices/{me}/inbox/{key}");
        match self.call(w, cfg, |db| db.delete(&path)) {
            Ok(()) | Err(DbError::Denied) => {}
            Err(_) => w.del_queue.push(DelItem {
                key: key.to_string(),
                tries: 0,
                next_at: now + consts::DELETE_RETRY_BASE_MS,
            }),
        }
    }

    fn retry_deletes(&self, w: &mut Worker, cfg: &RelayConfig, now: u64) {
        let items = std::mem::take(&mut w.del_queue);
        for mut it in items {
            if now < it.next_at {
                w.del_queue.push(it);
                continue;
            }
            let Some((_, me, _)) = w.me.clone() else {
                return;
            };
            let path = format!("v1/devices/{me}/inbox/{}", it.key);
            match self.call(w, cfg, |db| db.delete(&path)) {
                Ok(()) | Err(DbError::Denied) => {}
                Err(_) => {
                    it.tries += 1;
                    it.next_at = now
                        + (consts::DELETE_RETRY_BASE_MS << it.tries.min(6))
                            .min(consts::DELETE_RETRY_MAX_MS);
                    w.del_queue.push(it);
                }
            }
        }
    }

    fn process_entry(
        &self,
        w: &mut Worker,
        cfg: &RelayConfig,
        devices: &[DeviceRecord],
        key: &str,
        v: &Value,
        now: u64,
    ) {
        let Some((me_b, _, _)) = w.me.clone() else {
            return;
        };
        // 1. 모양
        let Some(raw) = wire::parse_entry(v) else {
            self.delete_entry(w, cfg, key, now);
            return;
        };
        // 2. 만료
        if raw.exp < self.server_now(w) {
            self.delete_entry(w, cfg, key, now);
            return;
        }
        // 3. 등록된 기기
        let from = lb_core::util::uuid_to_string(&raw.from);
        let Some(rec) = devices.iter().find(|d| d.device_id == from) else {
            self.delete_entry(w, cfg, key, now);
            return;
        };
        // 4. 키 epoch
        let Some(master) = self.key_for(w, rec) else {
            w.key_missing.insert(from.clone());
            self.delete_entry(w, cfg, key, now);
            return;
        };
        if raw.ke != rec.key_epoch {
            w.log("키 번호가 달라 버렸어요");
            self.delete_entry(w, cfg, key, now);
            return;
        }
        // 5. 복호화
        let plain = match wire::open_entry(&master, &me_b, &raw) {
            Ok(p) => {
                w.fails.insert(from.clone(), 0);
                w.key_missing.remove(&from);
                p
            }
            Err(_) => {
                let n = w.fails.entry(from.clone()).or_insert(0);
                *n += 1;
                if *n >= 3 {
                    w.key_missing.insert(from.clone());
                    w.log("복호화가 3번 연속 실패했어요(다시 페어링 필요)");
                }
                self.delete_entry(w, cfg, key, now);
                return;
            }
        };
        // 6. 프레임
        let (hdr, mt, payload) = match parse_frame(&plain, ConnState::Authenticated) {
            Ok((f, used)) if used == plain.len() => (f.header, f.msg_type, f.payload.to_vec()),
            _ => {
                self.delete_entry(w, cfg, key, now);
                return;
            }
        };
        if hdr.sender_id != raw.from || !relay_route_allowed(mt) {
            self.delete_entry(w, cfg, key, now);
            return;
        }
        // 7. 재전송 방지(처리하기로 한 순간 먼저 저장)
        let last = w.persist.last.get(&from).copied();
        if !lb_core::relay::relay_is_fresh(last, raw.ke, hdr.request_id) {
            self.delete_entry(w, cfg, key, now);
            return;
        }
        w.persist
            .last
            .insert(from.clone(), (raw.ke, hdr.request_id));
        self.save_persist(w);
        // 8. 처리
        if let Ok(msg) = Message::decode_frame(mt, hdr.flags, &payload) {
            self.handle_message(w, cfg, &from, mt, hdr.flags, hdr.request_id, msg, now);
        }
        // 9. 즉시 삭제
        self.delete_entry(w, cfg, key, now);
    }

    #[allow(clippy::too_many_arguments)]
    fn handle_message(
        &self,
        w: &mut Worker,
        _cfg: &RelayConfig,
        from: &str,
        mt: MsgType,
        flags: Flags,
        rid: u64,
        msg: Message,
        now: u64,
    ) {
        match &msg {
            Message::DeviceInfo(di) => {
                let Some((_, _, _)) = w.me.clone() else {
                    return;
                };
                let Some(sender) = lb_core::util::uuid_to_bytes(from) else {
                    return;
                };
                if !w.sessions.contains_key(from) {
                    return; // 직접 연결 중인 기기의 옛 항목: 답하지 않는다.
                }
                if di.validate(&sender).is_err() {
                    return;
                }
                if di.proto_min > 1 || di.proto_max < 1 {
                    if let Some(s) = w.sessions.get_mut(from) {
                        s.version_bad = true;
                    }
                    return;
                }
                w.info_mem.entry(from.to_string()).or_default().1 = Some(now);
                let mut reply = false;
                if let Some(s) = w.sessions.get_mut(from) {
                    // 호환되는 INFO를 받았으니 "버전 안 맞음"은 풀린다(R7).
                    s.version_bad = false;
                    s.info_rx_at = Some(now);
                    s.peer_name = Some(di.name.chars().take(60).collect());
                    s.resend_step = 0;
                    reply = s
                        .info_sent_at
                        .is_none_or(|t| now.saturating_sub(t) > consts::INFO_REPLY_GAP_MS);
                }
                w.log("상대와 인터넷으로 정보를 주고받았어요");
                if reply {
                    let info = self.my_device_info(w);
                    if self
                        .send_msg(
                            w,
                            from,
                            MsgType::DeviceInfo,
                            Flags::control(),
                            &Message::DeviceInfo(info),
                        )
                        .is_ok()
                    {
                        w.info_mem.entry(from.to_string()).or_default().0 = Some(now);
                        if let Some(s) = w.sessions.get_mut(from) {
                            s.info_sent_at = Some(now);
                        }
                    }
                }
            }
            _ => {
                // 핸들러는 tick이 워커 잠금을 푼 뒤에 부른다(재진입 교착 방지).
                w.deferred.push(Deferred {
                    from: from.to_string(),
                    mt,
                    flags,
                    rid,
                    msg,
                });
            }
        }
    }

    // ── 사용량 ──

    fn flush_usage(&self, w: &mut Worker, cfg: &RelayConfig, now: u64) {
        w.last_flush = now;
        if w.server_offset.is_none() {
            return;
        }
        let mut u = w.usage.clone();
        let mut out = FlushOutcome::Done;
        if !u.month.is_empty() {
            let db = self.db();
            let r = usage::flush(&db, &mut u);
            out = match r {
                FlushOutcome::Retry(DbError::AuthExpired) => {
                    self.tokens.mark_stale();
                    if self.ensure_login(w, cfg, now) {
                        usage::flush(&db, &mut u)
                    } else {
                        FlushOutcome::Retry(DbError::AuthExpired)
                    }
                }
                o => o,
            };
        }
        w.usage = u;
        self.save_persist(w);
        match out {
            FlushOutcome::Quota => self.hit_quota(w, None),
            FlushOutcome::Retry(e) => {
                w.flush_fail = w.flush_fail.saturating_add(1);
                let d = self.db_fail(w, e, w.flush_fail, now);
                w.flush_next = now + d;
            }
            FlushOutcome::Done => {
                w.flush_fail = 0;
            }
        }
    }

    // ── 정리 ──

    /// 모든 세션을 끝낸다: 사용량 반영, presence 내리기, 구독 닫기.
    fn end_all(&self, w: &mut Worker, why: &str) {
        if !why.is_empty() && !w.sessions.is_empty() {
            w.log(why);
        }
        let had_listener = w.listener.is_some();
        w.sessions.clear();
        w.queue.clear();
        if had_listener {
            if let Some(mut l) = w.listener.take() {
                l.stop();
            }
            w.rx = None;
            w.sse_connected = false;
        }
        let cfg = lock(&self.cfg).clone();
        let now = self.mono.now_ms();
        if w.session.is_some() && (w.usage.pend_count > 0 || w.usage.pend_bytes > 0) {
            self.flush_usage(w, &cfg, now);
        }
        if w.presence_online && w.session.is_some() && w.me.is_some() {
            let _ = self.write_presence(w, &cfg, false, now);
        }
        w.presence_online = false;
        w.last_presence_write = None;
        w.next_presence_try = 0;
        w.presence_fail = 0;
        w.usage_synced = false;
    }

    // ── 화면 상태 ──

    fn publish(&self, w: &Worker) {
        let cfg = lock(&self.cfg).clone();
        let now = self.mono.now_ms();
        let sn = self.server_now(w);
        let has_pw = w.password.is_some();
        let configured = cfg.has_login_fields() && has_pw;
        let (login, login_text) = self.login_view(w, &cfg, configured);
        let quota_stopped = w.quota.is_some();
        let quota_text = w.quota.map(|q| {
            format!(
                "이 앱이 정한 이번 달 인터넷 사용 한도예요. 같은 Wi-Fi 직접 연결은 계속 돼요. 다음 달 1일(한국 시간)에 다시 시작해요({}일 뒤).",
                lb_core::usage::days_until_reset(q.reset_at.saturating_sub(1))
            )
        });
        let usage = (!w.usage.month.is_empty()).then(|| UsageView {
            month: w.usage.month.clone(),
            count: w.usage.total_count(),
            count_limit: lb_core::usage::SMALL_LIMIT_COUNT,
            bytes: w.usage.total_bytes(),
            bytes_limit: lb_core::usage::SMALL_LIMIT_BYTES,
            days_until_reset: lb_core::usage::days_until_reset(sn),
            reset_at: lb_core::usage::next_reset_at_ms(sn),
        });
        let devices = self.store.devices().unwrap_or_default();
        let peers = devices
            .iter()
            .map(|d| {
                let phase = self.peer_phase(w, &cfg, d, configured, now);
                let path = match phase {
                    PeerPhase::Direct => "direct",
                    PeerPhase::Connected => "relay",
                    _ => "none",
                };
                let mut text = peer_text(phase).to_string();
                if phase == PeerPhase::Network {
                    text = w
                        .net_down
                        .map(|e| e.text().to_string())
                        .unwrap_or_else(|| peer_text(phase).to_string());
                    if w.outage_long(now) {
                        text = format!("연결 안 됨 · {text}");
                    }
                }
                // 중계로는 이어졌는데 같은 Wi-Fi 직접 연결이 5분 넘게 안 될 때의 힌트(B6).
                let hint = (phase == PeerPhase::Connected
                    && w.nc_since
                        .get(&d.device_id)
                        .is_some_and(|t| now.saturating_sub(*t) >= 300_000))
                .then(|| "같은 Wi-Fi 직접 연결이 계속 안 돼요. 맥의 로컬 네트워크 허용/방화벽을 확인해 보세요".to_string());
                RelayPeerView {
                    device_id: d.device_id.clone(),
                    name: d.name.clone(),
                    phase,
                    path,
                    text,
                    hint,
                }
            })
            .collect();
        let st = RelayStatus {
            configured,
            enabled: cfg.enabled,
            email: cfg.email.clone(),
            has_api_key: !cfg.api_key.is_empty(),
            has_password: has_pw,
            login,
            login_text,
            quota_stopped,
            quota_text,
            usage,
            peers,
            recent: w.log.iter().cloned().collect(),
            big_data: BigDataView {
                available: false,
                text: "준비 중",
            },
            secrets_error: w.secrets_error.clone(),
            start_error: w.identity_error.clone(),
        };
        *lock(&self.view) = st;
    }

    fn login_view(&self, w: &Worker, cfg: &RelayConfig, configured: bool) -> (LoginState, String) {
        if let Some(g) = w.gate.login {
            return match g {
                LoginState::NotConfigured => (g, "아직 설정하지 않았어요".into()),
                LoginState::Off => (g, "꺼져 있어요(항상 같은 Wi-Fi로만 연결해요)".into()),
                LoginState::SecretsError => (
                    g,
                    w.secrets_error.clone().unwrap_or_else(secrets_read_error),
                ),
                _ => (
                    if w.session.is_some() {
                        LoginState::LoggedIn
                    } else {
                        LoginState::Idle
                    },
                    if w.session.is_some() {
                        "로그인됨".into()
                    } else {
                        "필요할 때 로그인해요".into()
                    },
                ),
            };
        }
        let _ = (cfg, configured);
        if let Some(e) = w.login_blocked {
            let _ = e;
            return (
                LoginState::NeedLogin,
                "바뀐 비밀번호를 넣고 [확인하고 저장]을 눌러 주세요".into(),
            );
        }
        if w.not_allowed {
            return (
                LoginState::NotAllowed,
                "이 계정으로는 인터넷 연결이 허용되지 않아요. Firebase 규칙에 넣은 계정과 로그인한 계정이 같은지 확인해 주세요".into(),
            );
        }
        if let Some(e) = w.login_soft {
            return (LoginState::NetworkDown, e.text().to_string());
        }
        if let Some(e) = w.net_down {
            return (LoginState::NetworkDown, e.hint().to_string());
        }
        if w.session.is_some() {
            (LoginState::LoggedIn, "로그인됨".into())
        } else {
            (LoginState::Connecting, "로그인하는 중".into())
        }
    }

    fn peer_phase(
        &self,
        w: &Worker,
        cfg: &RelayConfig,
        d: &DeviceRecord,
        configured: bool,
        now: u64,
    ) -> PeerPhase {
        if self.probe.active() && self.probe.direct_connected(&d.device_id) {
            return PeerPhase::Direct;
        }
        if !configured || !cfg.enabled || !self.probe.active() {
            return PeerPhase::Off;
        }
        if w.quota.is_some() {
            return PeerPhase::Quota;
        }
        if w.key_missing.contains(&d.device_id) {
            return PeerPhase::KeyMissing;
        }
        let Some(s) = w.sessions.get(&d.device_id) else {
            return if w.login_blocked.is_some() {
                PeerPhase::LoginNeeded
            } else {
                PeerPhase::Waiting
            };
        };
        if w.login_blocked.is_some() {
            return PeerPhase::LoginNeeded;
        }
        if w.not_allowed {
            return PeerPhase::NotAllowed;
        }
        if s.version_bad {
            return PeerPhase::VersionMismatch;
        }
        if w.session.is_none() {
            return if w.net_down.is_some() {
                PeerPhase::Network
            } else {
                PeerPhase::Starting
            };
        }
        if w.net_down.is_some() && (!s.peer_online || w.outage_long(now)) {
            return PeerPhase::Network;
        }
        if s.last_poll.is_none() {
            return PeerPhase::Starting;
        }
        if !s.peer_online {
            return PeerPhase::PeerOffline;
        }
        if s.have_info(now) {
            PeerPhase::Connected
        } else {
            PeerPhase::Exchanging
        }
    }
}

trait DefaultMe {
    fn unwrap_or_default_me(self) -> ([u8; 16], String, String);
}

impl DefaultMe for Option<([u8; 16], String, String)> {
    fn unwrap_or_default_me(self) -> ([u8; 16], String, String) {
        self.unwrap_or(([0u8; 16], String::new(), String::new()))
    }
}
