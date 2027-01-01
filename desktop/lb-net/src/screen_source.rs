//! 노트북이 "보여 주는 쪽(source)"일 때(5단계, 규격 2.7): 폰이 보낸 화면 공유 시작 요청을 받아 화면을 JPEG로 보내고, 폰이 보낸 입력(INPUT_EVENT)을 노트북에 넣는다.
//! 화면 캡처·입력 주입은 [`Backend`]로 분리해 OS 없이 시험한다(Windows 구현은 `src-tauri`가 `lb-os`로 만든다).
//!
//! 규칙: 한 번에 세션 하나(`busy`), 내 등록 기기의 요청만(`FrameHandler`가 등록된 기기에서만 불린다), 사용자가 기능을 끄면 `disabled`.
//! 입력은 `control_granted`일 때만, 초당 240개 이하, 한 번에 32개 이하. 영상·입력 내용은 로그에 남기지 않는다.
use crate::input_gate::{self, StaleGate};
use crate::link::FrameHandler;
use crate::screen_ack::{self, hash_frame, FlowLimiter, StaticFilter};
use crate::screen_codec as codec;
use crate::screen_perf::{self, CursorSample, CursorThrottle, FrameBits, MotionScale};
use crate::screen_quality::{self, Mode, Params, Quality};
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
use lb_core::util::{uuid_to_bytes, uuid_to_string};
use serde_json::{json, Value};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{mpsc, Arc, Condvar, Mutex, MutexGuard, OnceLock};
use std::time::{Duration, Instant};

pub const MAX_EVENTS: usize = 32;
pub const MAX_EVENTS_PER_SEC: usize = 240;
pub const START_W: u32 = 1920;
pub const START_H: u32 = 1080;
pub const START_FPS: u32 = 30;
/// 화질·한 장 목표 크기·해상도는 폰이 고른 화질 단계가 정한다([`screen_quality`], 규격 2.40.3). 영상처럼 움직임이 많은 화면은 한 장이 수백 KB가 되어
/// 와이파이가 막히므로, 단계의 목표 크기에 맞춰 화질을 자동으로 낮춘다.
const BODY_LIMIT: usize = codec::MAX_BODY - 4096;

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

/// 한 모니터를 계속 캡처하는 객체(스레드 하나가 쓴다).
pub trait Grabber: Send {
    /// 캡처 영역 크기(픽셀).
    fn size(&self) -> (u32, u32);
    /// BGRA(한 줄 = 너비 x 4바이트) 한 장.
    fn grab(&mut self) -> Option<Vec<u8>>;
    /// 새 화면을 최대 `timeout_ms` 기다려 읽는다(DXGI처럼 화면이 안 바뀌면 `Unchanged`). 기본은 [`Grabber::grab`] 그대로(항상 새 장).
    fn grab_changed(&mut self, _timeout_ms: u32) -> GrabResult {
        self.grab().map_or(GrabResult::Failed, GrabResult::New)
    }
    /// 화면이 바뀔 때까지 기다리는 방식인가(그러면 박자 잠을 줄이고 바뀌는 즉시 읽는다).
    fn event_driven(&self) -> bool {
        false
    }
    /// 캡처 방식 이름(`dxgi`·`gdi`; 폰 지연 표시줄에 보인다).
    fn kind(&self) -> &'static str {
        "gdi"
    }
    /// 캡처가 조용히 멈춘 것을 잡아 되살린 횟수(진단용).
    fn stale_hits(&self) -> u32 {
        0
    }
    /// 다 쓴 화면 버퍼를 돌려준다: 다음 장에 다시 쓰면 매 장 수 MB를 새로 잡지 않는다.
    fn recycle(&mut self, _buf: Vec<u8>) {}
}

/// [`Grabber::grab_changed`]의 결과.
pub enum GrabResult {
    New(Vec<u8>),
    Unchanged,
    Failed,
}

/// 커서 메시지 보내기가 연달아 이만큼 실패하면 재시도 박자를 늦춘다(연결이 영구히 끊긴 채 3ms마다 CPU를 쓰지 않게).
const CURSOR_BACKOFF_AFTER: u32 = 20;

/// 커서 반복문의 다음 잠(ms): 평소 3, 연속 실패가 [`CURSOR_BACKOFF_AFTER`]회 이상이면 250(연결이 돌아오면 첫 성공에 바로 3으로 복귀).
fn cursor_retry_sleep_ms(consecutive_fails: u32) -> u64 {
    if consecutive_fails >= CURSOR_BACKOFF_AFTER {
        250
    } else {
        3
    }
}

/// 입력 주입과 캡처 열기. 시험에서는 가짜.
pub trait Backend: Send + Sync {
    /// 지금 마우스가 있는 모니터를 열어 캡처 객체와 모니터 번호(1부터)를 돌려준다. 이 OS에서 안 되면 `Err`.
    fn open(&self) -> Result<(Box<dyn Grabber>, u32), String>;
    /// 입력 이벤트 하나를 노트북에 넣는다(`ev`는 규격 2.7 events 항목 그대로).
    fn inject(&self, ev: &Value);
    /// 조작을 넣을 수 있는가.
    fn can_inject(&self) -> bool;
    /// 세션이 끝날 때 눌려 있던 마우스 버튼(왼쪽·오른쪽·가운데)과 키를 전부 놓는다(끌기·키 누름 도중 연결이 끊겨도 눌린 채 남지 않게). 눌린 게 없으면 아무것도 보내지 않는다.
    fn release_all(&self) {}
    /// 앞서 떼기에 실패한 것이 있으면 다시 시도한다(1초마다 불린다). 없으면 아무것도 하지 않는다.
    fn retry_release(&self) {}
    /// 영상 없이 조작만 받는 세션이 시작될 때 불린다(`open`을 안 부르므로 좌표계 같은 입력 준비를 여기서 한다).
    fn begin_input(&self) {}
    /// 입력이 막혀 있나(앞 창이 관리자 권한 `"elevated"`, 입력 주입이 계속 실패 `"failed"`). 모르면·정상이면 `None`.
    /// 커서 메시지에 선택 필드 `blocked`로 실려 폰이 한 줄 안내를 띄운다(규격 2.40.6).
    fn input_blocked(&self) -> Option<&'static str> {
        None
    }
    /// 폰의 조작 묶음이 도착했다(진단 이력용): 상대 이동·절대 좌표 수와, 거른 뒤 넣기로 한 이벤트 수.
    fn note_batch(&self, _rel: u64, _abs: u64, _passed: u64) {}
    /// 지금 커서(캡처 중인 모니터 안의 정규화 위치·모양). 모르면 `None`(그러면 커서 메시지를 보내지 않는다).
    fn cursor(&self) -> Option<CursorSample> {
        None
    }
    /// 커서를 따로 보낼 줄 아는가. 표본([`Backend::cursor`])은 화면을 열기 전이나 잠금 화면에서 잠깐 비므로,
    /// 할 줄 아는 백엔드는 표본과 상관없이 `true` 를 돌려줄 것(안 그러면 그 세션 내내 폰에 커서가 없다).
    fn has_cursor(&self) -> bool {
        self.cursor().is_some()
    }
    /// H.264 인코더를 만든다. 쓸 수 없으면 `Err`(그러면 JPEG로 보낸다).
    fn video_encoder(
        &self,
        _w: u32,
        _h: u32,
        _fps: u32,
        _bitrate: u32,
    ) -> Result<Box<dyn VideoEncoder>, String> {
        Err("H.264를 지원하지 않아요.".into())
    }
}

/// 압축된 H.264 접근 단위 하나(Annex B).
pub struct VideoUnit {
    pub data: Vec<u8>,
    pub key: bool,
}

/// H.264 인코더(Windows 구현은 `src-tauri`가 `lb-os`로 만든다). 만든 스레드에서만 쓴다.
pub trait VideoEncoder {
    /// NV12 한 장을 넣고 나온 장들을 돌려준다. `force_key`면 키프레임. 시각은 넣지 않는다: 폰에 보내는 시각은 장의 앞머리에 따로 적는다.
    fn encode(&mut self, nv12: &[u8], force_key: bool) -> Result<Vec<VideoUnit>, String>;
    /// 비트레이트를 도중에 바꾼다. 못 하는 인코더는 무시한다.
    fn set_bitrate(&mut self, _bps: u32) {}
    /// 그래픽 칩(하드웨어) 인코더를 쓰는 중인가(진단·지연 표시용).
    fn hardware(&self) -> bool {
        false
    }
}

/// 폰과 협상된 H.264 상태: 켜져 있는가, 폰이 키프레임을 달라고 했는가.
#[derive(Default)]
struct VideoCtl {
    h264: AtomicBool,
    need_key: AtomicBool,
}

impl VideoCtl {
    /// H.264를 그만두고 JPEG로 돌아간다. JPEG는 한 장이 커서 확인 없이 보내 두는 장 수도 원래대로 줄여야 늦어지지 않는다.
    fn fall_back(&self, flow: Option<&Arc<Mutex<FlowLimiter>>>) {
        self.h264.store(false, Ordering::Relaxed);
        if let Some(f) = flow {
            lock(f).set_video(false);
        }
    }
}

const H264_MAX_FPS: u32 = 60;
/// 화면이 멎은 뒤 이만큼 더 압축해 보낸다(같은 화면을 거듭 넣으면 인코더가 글자를 또렷하게 다듬는다).
const H264_REFINE: u32 = 8;
/// 마지막 변화 뒤 이만큼 조용해야 같은 화면을 다시 넣는다: 영상 도중 마우스만 움직여도 옛 장이 끼어들어 새 장의 자리를 뺏지 않게.
const H264_SETTLE: Duration = Duration::from_millis(50);
/// 인코더가 연달아 이만큼 아무것도 안 내면 고장으로 보고 JPEG로 되돌아간다.
const H264_MAX_EMPTY: u32 = 15;
/// 한 번에 장이 둘 나왔을 때 앞 장이 나가기를 기다리는 시간.
const H264_UNIT_WAIT: Duration = Duration::from_millis(50);
/// 소리를 같이 보내는 동안의 JPEG 한 장 상한: 큰 장이 소켓을 오래 잡으면 그 뒤의 소리 조각이 밀린다.
const AUDIO_MOVE_LIMIT: usize = 300_000;
const AUDIO_SHARP_LIMIT: usize = 400_000;

/// 폰으로 메시지·영상을 보내는 길(연결 엔진).
pub trait Sink: Send + Sync {
    fn send_ctl(&self, device_id: &str, t: MsgType, m: Message) -> bool;
    fn send_data(&self, device_id: &str, body: Vec<u8>) -> bool;
    /// 화면 공유 중 연결 스레드를 짧게 읽게 한다.
    fn set_fast(&self, on: bool);
    /// 통합 입력 중 연결 스레드를 짧게 읽게 한다([`Sink::set_fast`]와 따로 세어, 화면 세션이 끝나도 꺼지지 않는다).
    fn set_input_fast(&self, _on: bool) {}
    /// 아직 못 나간 영상 장 수(밀리면 화질을 낮춰 지연이 쌓이지 않게 한다). 모르면 0.
    fn backlog(&self) -> usize {
        0
    }
    /// 같은 연결로 소리도 보내는 중인가(그러면 영상 한 장 크기를 더 작게 잡는다).
    fn audio_active(&self) -> bool {
        false
    }
    /// 그 기기와 지금 연결돼 있는가(끊긴 기기의 세션을 정리하는 데 쓴다). 모르면 참.
    fn connected(&self, _device_id: &str) -> bool {
        true
    }
}

#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
pub struct ScreenView {
    pub enabled: bool,
    pub active: bool,
    pub device_id: Option<String>,
    pub control: bool,
    pub frames: u64,
}

struct Session {
    id: [u8; 16],
    device_id: String,
    control: bool,
    stop: Arc<AtomicBool>,
    frames: Arc<Mutex<u64>>,
    /// 입력 속도 제한(최근 1초의 시각).
    recent: Vec<Instant>,
    /// `screen_ack` 협상이 된 세션의 전송 장 수 제한(옛 상대면 None: 지금까지의 동작 그대로).
    flow: Option<Arc<Mutex<FlowLimiter>>>,
    t0: Instant,
    /// 마지막으로 조작 입력을 받은 시각(세션 시작 후 ms + 1, 0이면 없음). 입력 직후에는 정지 화면 생략을 하지 않는다(커서·작은 변화가 줄인 화면에서 묻히지 않게).
    touched: Arc<AtomicU64>,
    /// 폰이 보낸 조작 묶음의 늦음·순서 판정.
    gate: StaleGate,
    /// 마지막으로 노트북에 넣어 끝낸 조작 묶음 번호 + 1(0이면 없음). 커서 메시지에 실어 폰이 '입력 왕복'을 어림한다(규격 2.40.4).
    in_ack: Arc<AtomicU64>,
    /// 폰이 시계 핑을 보낸 횟수: 오르면 커서 스레드가 현재 위치를 한 번 강제로 보낸다(커서 재요청).
    poke: Arc<AtomicU64>,
    /// 폰이 이 세션에 마지막으로 무언가(조작·수신확인·시계 핑)를 보낸 때.
    heard: Instant,
    /// 폰이 주기적으로 시계 핑을 보내는 세션인가(커서 따로 보내기): 그때만 '조용하면 버튼 놓기'를 적용한다.
    pings: bool,
    /// 마지막으로 0 이 아닌 상대 이동을 받은 때.
    last_rel: Option<Instant>,
    /// 폰이 절대 좌표로 버튼을 누른 채인가(끄는 중의 이동은 버리지 않는다).
    ptr_held: bool,
    video: Arc<VideoCtl>,
}

impl Session {
    /// 넣을 이벤트를 고른다: 상대 이동 직후의 '그냥 절대 이동'은 버린다. 반환은 (넣기, 상대 수, 절대 수, 버린 수).
    fn yield_abs(&mut self, events: Vec<Value>, now: Instant) -> (Vec<Value>, u64, u64, u64) {
        let (mut rel, mut abs, mut dropped) = (0, 0, 0);
        let keep = events
            .into_iter()
            .filter(|ev| {
                let a = ev.get("a").and_then(Value::as_str);
                match ev.get("k").and_then(Value::as_str) {
                    Some("rel") => {
                        rel += 1;
                        if ["dx", "dy"]
                            .iter()
                            .any(|k| ev.get(*k).and_then(Value::as_i64).unwrap_or(0) != 0)
                        {
                            self.last_rel = Some(now);
                        }
                        true
                    }
                    Some("ptr") => {
                        abs += 1;
                        match a {
                            Some("down") => self.ptr_held = true,
                            Some("up") => self.ptr_held = false,
                            _ => {}
                        }
                        let plain = a == Some("move") && ev.get("hold").is_none() && !self.ptr_held;
                        let yields = plain
                            && self
                                .last_rel
                                .is_some_and(|t| now.duration_since(t) < ABS_YIELD);
                        dropped += u64::from(yields);
                        !yields
                    }
                    // 검은 띠에서 끌기를 놓으면 `ptr up` 대신 버튼 놓기가 온다.
                    Some("btn") if matches!(a, Some("up" | "click")) => {
                        self.ptr_held = false;
                        true
                    }
                    Some("center") => {
                        self.ptr_held = false;
                        true
                    }
                    _ => true,
                }
            })
            .collect();
        (keep, rel, abs, dropped)
    }
}

/// 폰이 이만큼 아무 소식이 없으면(핑은 5초마다) 눌린 버튼·키를 놓는다: 화면이 꺼지거나 폰이 멈춰 '떼기'가 못 온 경우.
pub const SILENT_RELEASE: Duration = Duration::from_secs(12);

/// 상대 이동(핸드폰 마우스·공중 마우스)을 쓰는 동안 이 시간 안에 온 '누르지 않은 절대 좌표 이동'은 버린다:
/// 지휘봉 같은 다른 출처가 옛 자리를 계속 보내 커서가 되돌아가는 것을 막는다.
pub const ABS_YIELD: Duration = Duration::from_millis(700);
/// 새 세션을 열기 전에 옛 캡처 스레드가 끝나기를 기다리는 한도(DXGI 복제가 살아 있으면 새로 못 만들어 GDI 로 떨어진다).
const OLD_CAPTURE_WAIT: Duration = Duration::from_millis(1500);

/// 진단 줄용 기록(세션이 끝난 뒤에도 읽을 수 있게 서비스가 들고, 새 세션에서 비운다).
#[derive(Debug, Default)]
struct Diag {
    /// 받은 조작 묶음·이벤트 수, 늦거나 너무 많아 버리거나 합친 수, 넣기로 넘긴 수.
    batches: u64,
    events: u64,
    passed: u64,
    /// 상대 이동·절대 좌표 이벤트 수, 상대 이동 중이라 버린 절대 이동 수(커서가 되돌아가는 원인 가르기).
    rel: u64,
    abs: u64,
    abs_dropped: u64,
    /// 다른 세션·조작 불허로 무시한 묶음 수.
    ignored: u64,
    last_input: Option<Instant>,
    /// 화면 읽기: 새 장·안 바뀜·실패.
    cap_new: u64,
    cap_same: u64,
    cap_fail: u64,
    last_new: Option<Instant>,
    capture: &'static str,
    stale_hits: u32,
    frames: u64,
    last_frame: Option<Instant>,
    sent_size: (u32, u32),
    /// 마지막 H.264 장을 만든 인코더: 참이면 하드웨어. H.264를 안 썼으면 None.
    hw: Option<bool>,
    cursor_sent: u64,
    cursor_failed: u64,
}

/// 협상된 지연 줄이기 기능(규격 2.40).
#[derive(Clone, Copy, Default)]
struct PerfOpts {
    /// 커서를 따로 보낸다.
    cursor: bool,
    /// 영상 한 장마다 단계별 시간(SCREEN_FRAME_TIMING)을 보낸다.
    timing: bool,
}

/// 마지막으로 보낸 선명한 장: (JPEG, 크기, 화면 번호, 줄인 화면의 해시).
type SharpCache = (Vec<u8>, (u32, u32), u64, Option<u64>);

/// 캡처 스레드 → 압축 스레드로 넘기는 한 장.
/// 캡처 → 압축 사이의 한 칸짜리 자리. 압축이 아직 바쁘면 장을 버리지 않고 **가장 새 장으로 바꿔 둔다**
/// (전에는 압축이 조금만 늦어도 그 장이 통째로 빠져 영상이 끊겼다). 쌓이지 않으므로 늦어지지도 않는다.
#[derive(Default)]
struct Latest {
    slot: Mutex<(Option<Staged>, bool)>,
    wake: Condvar,
}

impl Latest {
    /// 넣는다. 받는 쪽이 끝났으면 `false`.
    fn put(&self, st: Staged) -> bool {
        let mut g = lock(&self.slot);
        if g.1 {
            return false;
        }
        // 빈 되보내기(그림이 안 들어 있다)가 아직 안 나간 진짜 장을 지우지 않게 한다.
        if g.0.is_none() || !st.rgb.is_empty() {
            g.0 = Some(st);
        }
        self.wake.notify_one();
        true
    }

    /// 다음 장을 기다린다. 닫히면 `None`.
    fn take(&self) -> Option<Staged> {
        let mut g = lock(&self.slot);
        loop {
            if g.1 {
                return None;
            }
            if let Some(st) = g.0.take() {
                return Some(st);
            }
            g = self.wake.wait(g).unwrap_or_else(|e| e.into_inner());
        }
    }

    /// 꺼내 가기를 기다리는 장이 있는가.
    fn waiting(&self) -> bool {
        lock(&self.slot).0.is_some()
    }

    fn closed(&self) -> bool {
        lock(&self.slot).1
    }

    fn close(&self) {
        lock(&self.slot).1 = true;
        self.wake.notify_all();
    }
}

/// 키프레임을 부탁한 채 이만큼 압축해도 안 나오면 인코더를 새로 만든다.
const H264_KEY_TRIES: u32 = 30;

/// 인코더를 새로 만들어도 되는가: 30초에 한 번까지(거듭 고장 나면 JPEG로 되돌아가야 한다).
#[derive(Default)]
struct Rebuild(Option<Instant>);
impl Rebuild {
    fn allow(&mut self) -> bool {
        let ok = self
            .0
            .is_none_or(|t| t.elapsed() >= Duration::from_secs(30));
        if ok {
            self.0 = Some(Instant::now());
        }
        ok
    }
}

/// 어느 쪽이 먼저 끝나든(오류로 끝나도) 자리를 닫아 상대가 영원히 기다리지 않게 한다.
struct CloseOnDrop<'a>(&'a Latest);
impl Drop for CloseOnDrop<'_> {
    fn drop(&mut self) {
        self.0.close();
    }
}

struct Staged {
    rgb: Vec<u8>,
    dims: (u32, u32),
    /// 화면을 읽고 줄이는 데 걸린 시간(마이크로초).
    cap_us: u64,
    /// 직전과 다른 화면임이 이미 확인됐는가(DXGI) / 모름(None: 해시로 판단) / 안 바뀐 되보내기(Some(false)).
    changed: Option<bool>,
    /// 이번 장을 어떻게 만들지(움직이는 중·드문 변화·멎은 뒤 선명한 한 장·되보내기).
    mode: Mode,
    /// 화면을 새로 읽을 때마다 늘어나는 번호(선명한 장이 최신 화면인지 가린다).
    gen: u64,
    /// `rgb`가 RGB가 아니라 H.264 인코더에 넣을 NV12인가.
    yuv: bool,
}

impl Staged {
    /// 멎은 뒤 선명한 한 장이거나 1초 되보내기라 정지 화면 생략을 건너뛴다.
    fn force(&self) -> bool {
        matches!(self.mode, Mode::Sharp | Mode::Keepalive)
    }
}

pub struct ScreenSourceService {
    backend: Arc<dyn Backend>,
    sink: Arc<dyn Sink>,
    enabled: AtomicBool,
    cur: Mutex<Option<Session>>,
    diag: Mutex<Diag>,
    /// 지금(또는 막 멈춘) 캡처 스레드.
    capture: Mutex<Option<std::thread::JoinHandle<()>>>,
    /// 화면을 여는 시작 요청을 처리하는 스레드([`ScreenSourceService::start_in_background`]). 없으면 부른 스레드에서 한다.
    starter: OnceLock<mpsc::Sender<StartJob>>,
    /// 준비 중인 시작을 취소하는 표시: 노트북 쪽 종료 횟수, 폰이 (아직 없는 세션에) 정지를 보낸 마지막 세션 번호.
    stop_gen: AtomicU64,
    stop_early: Mutex<Option<[u8; 16]>>,
}

struct StartJob {
    device: String,
    request: Value,
    stop_gen: u64,
}

impl ScreenSourceService {
    pub fn new(backend: Arc<dyn Backend>, sink: Arc<dyn Sink>, enabled: bool) -> Arc<Self> {
        Arc::new(ScreenSourceService {
            backend,
            sink,
            enabled: AtomicBool::new(enabled),
            cur: Mutex::new(None),
            diag: Mutex::new(Diag::default()),
            capture: Mutex::new(None),
            starter: OnceLock::new(),
            stop_gen: AtomicU64::new(0),
            stop_early: Mutex::new(None),
        })
    }

    /// 화면을 여는 시작(옛 캡처 기다리기·캡처 열기·인코더 시험, 최대 1.5초 넘게)을 전용 스레드에서 한다:
    /// 부른 연결 스레드가 그동안 입력·핑·송신을 멈추지 않게. 영상 없는 세션은 가벼워 그대로 바로 한다.
    pub fn start_in_background(self: &Arc<Self>) {
        let (tx, rx) = mpsc::channel::<StartJob>();
        if self.starter.set(tx).is_err() {
            return;
        }
        let me = Arc::downgrade(self);
        let _ = std::thread::Builder::new()
            .name("lb-screen-start".into())
            .spawn(move || {
                while let Ok(job) = rx.recv() {
                    let Some(me) = me.upgrade() else { break };
                    // 연결 스레드가 수락 답장을 바로 내보내게 먼저 빠른 읽기를 켠다.
                    me.sink.set_fast(true);
                    me.start(&job.device, &job.request, job.stop_gen);
                    if lock(&me.cur).is_none() {
                        me.sink.set_fast(false);
                    }
                }
            });
    }

    fn request_start(self: &Arc<Self>, device: &str, v: &Value) {
        let stop_gen = self.stop_gen.load(Ordering::SeqCst);
        let video = v.get("video").and_then(Value::as_bool).unwrap_or(true);
        match self.starter.get().filter(|_| video) {
            Some(tx) => {
                let _ = tx.send(StartJob {
                    device: device.to_string(),
                    request: v.clone(),
                    stop_gen,
                });
            }
            None => self.start(device, v, stop_gen),
        }
    }

    /// 화면 보내기·조작 받기 상태 두 줄(개인 정보 없음: 수와 시각만).
    pub fn diag_line(&self) -> String {
        let waiting = lock(&self.cur)
            .as_ref()
            .and_then(|s| s.flow.as_ref().map(|f| lock(f).in_flight()));
        let active = lock(&self.cur).is_some();
        let d = lock(&self.diag);
        let ago = |t: Option<Instant>| {
            t.map_or("없음".to_string(), |t| {
                format!("{}초 전", t.elapsed().as_secs())
            })
        };
        format!(
            "세션 {} · 폰 조작 묶음 {}(이벤트 {}, 넣음 {}, 무시 묶음 {}) · 마지막 {}\n\
             상대 이동 {} · 절대 좌표 {}(되돌림 막음 {})\n\
             화면 읽기({}) 새 장 {} · 그대로 {} · 실패 {} · 마지막 새 장 {} · 멈춤 복구 {}\n\
             보낸 장 {}({}×{}, H.264 압축 {}) · 마지막 {} · 확인 대기 {} · 커서 보냄 {} · 실패 {}",
            if active { "켜짐" } else { "꺼짐" },
            d.batches,
            d.events,
            d.passed,
            d.ignored,
            ago(d.last_input),
            d.rel,
            d.abs,
            d.abs_dropped,
            if d.capture.is_empty() { "-" } else { d.capture },
            d.cap_new,
            d.cap_same,
            d.cap_fail,
            ago(d.last_new),
            d.stale_hits,
            d.frames,
            d.sent_size.0,
            d.sent_size.1,
            d.hw.map_or("-", |hw| if hw {
                "하드웨어"
            } else {
                "소프트웨어"
            }),
            ago(d.last_frame),
            waiting.map_or("-".to_string(), |n| n.to_string()),
            d.cursor_sent,
            d.cursor_failed,
        )
    }

    pub fn set_enabled(&self, on: bool) {
        self.enabled.store(on, Ordering::Relaxed);
        if !on {
            self.stop_current("user");
        }
    }

    pub fn view(&self) -> ScreenView {
        let g = lock(&self.cur);
        ScreenView {
            enabled: self.enabled.load(Ordering::Relaxed),
            active: g.is_some(),
            device_id: g.as_ref().map(|s| s.device_id.clone()),
            control: g.as_ref().is_some_and(|s| s.control),
            frames: g.as_ref().map(|s| *lock(&s.frames)).unwrap_or(0),
        }
    }

    /// 사용자(트레이·창의 종료 버튼)나 끄기 스위치로 세션을 끝낸다. 폰에 `SCREEN_STOP`을 보낸다.
    pub fn stop_current(&self, reason: &str) {
        self.stop_gen.fetch_add(1, Ordering::SeqCst);
        let taken = lock(&self.cur).take();
        if let Some(s) = taken {
            s.stop.store(true, Ordering::Relaxed);
            self.backend.release_all();
            self.sink.set_fast(false);
            self.sink.send_ctl(
                &s.device_id,
                MsgType::ScreenStop,
                Message::Other(
                    MsgType::ScreenStop,
                    json!({"session_id": uuid_to_string(&s.id), "reason": reason}),
                ),
            );
        }
    }

    /// 연결이 끊긴 기기의 세션을 정리한다(연결 엔진이 끊김을 알릴 때).
    pub fn device_gone(&self, device_id: &str) {
        let mut g = lock(&self.cur);
        if g.as_ref()
            .is_some_and(|s| s.device_id.eq_ignore_ascii_case(device_id))
        {
            if let Some(s) = g.take() {
                s.stop.store(true, Ordering::Relaxed);
            }
            self.backend.release_all();
            self.sink.set_fast(false);
        }
    }

    /// 화면을 보내던 스레드가 연결 끊김을 만났다: **자기 세션이 아직 현재 세션일 때만** 정리한다
    /// (같은 기기가 이어받아 새 세션을 시작한 직후에 옛 세션 스레드의 실패가 새 세션을 지우지 않게).
    fn session_gone(&self, device_id: &str, id: &[u8; 16]) {
        let mut g = lock(&self.cur);
        if g.as_ref()
            .is_some_and(|s| s.id == *id && s.device_id.eq_ignore_ascii_case(device_id))
        {
            if let Some(s) = g.take() {
                s.stop.store(true, Ordering::Relaxed);
            }
            drop(g);
            self.backend.release_all();
            self.sink.set_fast(false);
        }
    }

    fn reject(&self, device: &str, sid: &str, reason: &str) {
        self.sink.send_ctl(
            device,
            MsgType::ScreenStartAccept,
            Message::Other(
                MsgType::ScreenStartAccept,
                json!({"session_id": sid, "accept": false, "reason": reason}),
            ),
        );
    }

    fn start(self: &Arc<Self>, device: &str, v: &Value, stop_gen: u64) {
        let sid_s = v
            .get("session_id")
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_string();
        let Some(id) = uuid_to_bytes(&sid_s) else {
            return;
        };
        if !self.enabled.load(Ordering::Relaxed) {
            return self.reject(device, &sid_s, "disabled");
        }
        let codecs: Vec<&str> = v
            .get("codecs")
            .and_then(Value::as_array)
            .map(|a| a.iter().filter_map(Value::as_str).collect())
            .unwrap_or_default();
        if !codecs.is_empty() && !codecs.contains(&"mjpeg") {
            return self.reject(device, &sid_s, "unsupported");
        }
        let (max_w, max_h, max_fps) = (
            v.get("max_width")
                .and_then(Value::as_u64)
                .unwrap_or(START_W as u64)
                .clamp(160, 3840) as u32,
            v.get("max_height")
                .and_then(Value::as_u64)
                .unwrap_or(START_H as u64)
                .clamp(90, 2160) as u32,
            v.get("max_fps")
                .and_then(Value::as_u64)
                .unwrap_or(START_FPS as u64)
                .clamp(1, 60) as u32,
        );
        let want_control = v.get("control").and_then(Value::as_bool).unwrap_or(false);
        // 화질 단계(규격 2.40.3): 없거나 모르는 값이면 균형.
        let quality = Quality::parse(v.get("quality").and_then(Value::as_str));
        let params = quality.params();
        // 연결 상태는 `cur` 잠금 밖에서 묻는다(연결 엔진의 잠금과 `cur` 잠금이 서로 기다리지 않게).
        let old_seen = lock(&self.cur).as_ref().map(|s| s.device_id.clone());
        let old_gone = old_seen
            .as_deref()
            .is_some_and(|d| !d.eq_ignore_ascii_case(device) && !self.sink.connected(d));
        let mut g = lock(&self.cur);
        // 같은 폰이 다시 시작을 요청했거나 앞 세션의 폰과 연결이 끊겼으면 앞 세션을 정리하고 이어받는다
        // (연결이 끊겼다 이어진 뒤 '이미 사용 중'에 갇혀 조작이 안 되는 것 방지).
        if let Some(old_dev) = g.as_ref().map(|s| s.device_id.clone()) {
            if old_dev.eq_ignore_ascii_case(device)
                || (old_gone && old_seen.as_deref() == Some(old_dev.as_str()))
            {
                if let Some(old) = g.take() {
                    old.stop.store(true, Ordering::Relaxed);
                }
                self.backend.release_all();
                self.sink.set_fast(false);
            }
        }
        if g.is_some() {
            drop(g);
            return self.reject(device, &sid_s, "busy");
        }
        // 화면을 여는 동안에는 `cur`를 잡지 않는다(입력·수신확인이 이 잠금을 쓴다).
        drop(g);
        // 영상 없이 조작만 받는 세션(핸드폰 마우스): 화면을 캡처하지 않는다.
        let video = v.get("video").and_then(Value::as_bool).unwrap_or(true);
        let opened = if video {
            self.wait_old_capture();
            match self.backend.open() {
                Ok(x) => Some(x),
                Err(_) => {
                    return self.reject(device, &sid_s, "unsupported");
                }
            }
        } else {
            self.backend.begin_input();
            None
        };
        // 커서 따로 보내기·장별 시간(규격 2.40): 폰이 요청에 싣고, 노트북이 할 줄 알 때만.
        // 화면을 연 **뒤에** 정한다: 열기 전에는 모니터를 몰라 커서 표본이 비고, 그때 정하면 첫 세션 내내 커서가 없다.
        let cursor_ok =
            v.get("cursor").and_then(Value::as_bool) == Some(true) && self.backend.has_cursor();
        let perf = PerfOpts {
            cursor: cursor_ok,
            timing: cursor_ok && v.get("perf").and_then(Value::as_bool) == Some(true),
        };
        let (sw, sh) = opened.as_ref().map_or((0, 0), |(gr, _)| gr.size());
        let monitor = opened.as_ref().map_or(0, |(_, m)| *m);
        let capture_kind = opened.as_ref().map_or("none", |(gr, _)| gr.kind());
        let grabber = opened.map(|(gr, _)| gr);
        // 시작은 1080p·20fps(글자가 읽히게): 요청 한도와 시작값 중 작은 쪽.
        let (w, h) = if grabber.is_some() {
            codec::fit(sw, sh, max_w.min(params.max_w), max_h.min(params.max_h))
        } else {
            (0, 0)
        };
        // 요청한 박자까지(60 한도). 화면이 안 바뀌면 박자를 낮춰 쉰다([`screen_perf::pace_fps`]).
        let fps = max_fps.min(if v.get("max_fps").is_some() {
            60
        } else {
            START_FPS
        });
        // H.264: 폰이 원하고 수신확인을 쓰며(장을 버리지 않고 흐름을 조절할 수 있어야 한다) 인코더가 실제로 만들어질 때만.
        let want_h264 = codecs.contains(&"h264")
            && v.get("screen_ack").and_then(Value::as_bool) == Some(true)
            && grabber.is_some();
        let h264 = want_h264 && {
            let f = fps.min(H264_MAX_FPS);
            self.backend
                .video_encoder(w, h, f, FrameBits::new(w, h).start_bps(f))
                .is_ok()
        };
        let fps = if h264 { fps.min(H264_MAX_FPS) } else { fps };
        let video_ctl = Arc::new(VideoCtl::default());
        video_ctl.h264.store(h264, Ordering::Relaxed);
        let control = want_control && self.backend.can_inject();
        let stop = Arc::new(AtomicBool::new(false));
        let frames = Arc::new(Mutex::new(0u64));
        // 상대가 요청에 `screen_ack: true`를 실었을 때만 수신확인 방식을 쓴다(옛 상대는 이 필드가 없다).
        let ack = v.get("screen_ack").and_then(Value::as_bool) == Some(true);
        let flow = ack.then(|| {
            let mut f = FlowLimiter::new();
            if h264 {
                f.set_video(true);
            }
            Arc::new(Mutex::new(f))
        });
        let t0 = Instant::now();
        let touched = Arc::new(AtomicU64::new(0));
        let in_ack = Arc::new(AtomicU64::new(0));
        let poke = Arc::new(AtomicU64::new(0));
        let connected = self.sink.connected(device);
        let mut g = lock(&self.cur);
        // 여는 동안 생긴 일: 폰이 정지를 보냈거나 끊겼으면 조용히, 노트북에서 껐으면 거절로 알린다.
        if *lock(&self.stop_early) == Some(id) || !connected {
            return;
        }
        if !self.enabled.load(Ordering::Relaxed) || self.stop_gen.load(Ordering::SeqCst) != stop_gen
        {
            drop(g);
            return self.reject(device, &sid_s, "disabled");
        }
        if g.is_some() {
            drop(g);
            return self.reject(device, &sid_s, "busy");
        }
        *g = Some(Session {
            id,
            device_id: device.to_string(),
            control,
            stop: stop.clone(),
            frames: frames.clone(),
            recent: Vec::new(),
            flow: flow.clone(),
            t0,
            touched: touched.clone(),
            gate: StaleGate::new(),
            in_ack: in_ack.clone(),
            poke: poke.clone(),
            heard: Instant::now(),
            pings: perf.cursor,
            last_rel: None,
            ptr_held: false,
            video: video_ctl.clone(),
        });
        drop(g);
        *lock(&self.diag) = Diag {
            capture: capture_kind,
            ..Diag::default()
        };
        self.sink.send_ctl(
            device,
            MsgType::ScreenStartAccept,
            Message::Other(
                MsgType::ScreenStartAccept,
                json!({"session_id": sid_s, "accept": true, "codec": if h264 { "h264" } else { "mjpeg" }, "width": w, "height": h, "fps": fps,
                       "control_granted": control, "source_os": crate::screen_source::os_name(), "monitor": monitor, "screen_ack": ack,
                       "cursor": perf.cursor, "perf": perf.timing, "capture": capture_kind, "quality": quality.name()}),
            ),
        );
        let Some(grabber) = grabber else {
            return; // 영상 없는 세션: 캡처 스레드를 만들지 않는다.
        };
        self.sink.set_fast(true);
        if perf.cursor {
            let me = self.clone();
            let (dev, stop, sid) = (device.to_string(), stop.clone(), sid_s.clone());
            let ia = in_ack.clone();
            let pk = poke.clone();
            std::thread::Builder::new()
                .name("lb-cursor".into())
                .spawn(move || me.cursor_loop(&dev, &sid, &stop, (&ia, &pk)))
                .ok();
        }
        let me = self.clone();
        let dev = device.to_string();
        let handle = std::thread::Builder::new()
            .name("lb-screen".into())
            .spawn(move || {
                me.capture_loop(
                    grabber,
                    id,
                    dev,
                    (sw, sh),
                    (w, h),
                    fps,
                    stop,
                    frames,
                    (flow, t0, touched),
                    perf,
                    params,
                    video_ctl,
                )
            })
            .ok();
        *lock(&self.capture) = handle;
    }

    /// 멈춘 캡처 스레드가 화면 읽기 장치를 놓을 때까지 잠깐 기다린다.
    fn wait_old_capture(&self) {
        let Some(h) = lock(&self.capture).take() else {
            return;
        };
        let until = Instant::now() + OLD_CAPTURE_WAIT;
        while !h.is_finished() && Instant::now() < until {
            std::thread::sleep(Duration::from_millis(5));
        }
    }

    /// 커서 위치·모양을 영상과 따로 초당 최대 120번 보낸다(바뀔 때만). 영상 압축·전송에 막히지 않는 별도 스레드다.
    fn cursor_loop(
        &self,
        device: &str,
        sid: &str,
        stop: &AtomicBool,
        (in_ack, poke): (&AtomicU64, &AtomicU64),
    ) {
        let _timer = lb_os::TimerRes::begin();
        let mut th = CursorThrottle::new();
        let mut sent_ack = 0u64;
        let mut seen_poke = 0u64;
        let mut send_fails = 0u32;
        while !stop.load(Ordering::Relaxed) {
            if let Some(cur) = self.backend.cursor() {
                let now = screen_perf::now_us();
                // 조작을 넣은 뒤라면(번호가 새로 올랐으면) 커서가 안 변했어도 한 번 알린다(폰의 '입력 왕복' 어림, 규격 2.40.4).
                let ia = in_ack.load(Ordering::Acquire);
                // 폰이 시계 핑으로 '커서 다시 보내 줘'를 요청했어도 같다(폰이 한동안 커서를 못 받았을 때의 복구).
                let pk = poke.load(Ordering::Acquire);
                let out = th.poll(cur, now).or_else(|| {
                    if ia != sent_ack || pk != seen_poke {
                        th.force(cur, now)
                    } else {
                        None
                    }
                });
                if let Some((n, c)) = out {
                    let mut body = screen_perf::cursor_json(sid, n, &c, now);
                    if ia != sent_ack {
                        body["ia"] = json!(ia);
                    }
                    if let Some(b) = self.backend.input_blocked() {
                        body["blocked"] = json!(b);
                    }
                    let m = Message::Other(MsgType::ScreenCursor, body);
                    if self.sink.send_ctl(device, MsgType::ScreenCursor, m) {
                        lock(&self.diag).cursor_sent += 1;
                        send_fails = 0;
                        sent_ack = ia;
                        seen_poke = pk;
                    } else {
                        // 순간 끊김·재연결 중이라도 스레드를 끝내지 않는다(끝내면 폰의 노트북 커서가 영영 그 자리에 박힌다).
                        // 이 표본은 안 나간 것으로 치고, 연결이 돌아오면 같은 위치라도 곧바로 다시 보낸다.
                        lock(&self.diag).cursor_failed += 1;
                        th.unsent();
                        send_fails = send_fails.saturating_add(1);
                    }
                }
            }
            std::thread::sleep(Duration::from_millis(cursor_retry_sleep_ms(send_fails)));
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn capture_loop(
        &self,
        mut grabber: Box<dyn Grabber>,
        id: [u8; 16],
        device: String,
        mut src: (u32, u32),
        dst: (u32, u32),
        max_fps: u32,
        stop: Arc<AtomicBool>,
        frames: Arc<Mutex<u64>>,
        (flow, t0, touched): (Option<Arc<Mutex<FlowLimiter>>>, Instant, Arc<AtomicU64>),
        perf: PerfOpts,
        params: Params,
        video: Arc<VideoCtl>,
    ) {
        let sid = uuid_to_string(&id);
        // 윈도 타이머 해상도를 1ms로(기본 15.6ms면 캡처 박자가 계단처럼 끊긴다). 이 함수가 끝나면 원래대로.
        let _timer = lb_os::TimerRes::begin();
        // 창을 전부 내려 화면이 멈춰도 모니터가 꺼지거나 절전에 들지 않게(이 스레드가 끝나면 거둔다).
        let _awake = lb_os::power::KeepAwake::new();
        // 와이파이가 주변 공유기를 찾느라 수십 ms씩 멈추지 않게(따로 도는 스레드가 켜므로 시작이 늦어지지 않는다).
        let _wifi = lb_os::wifi::StreamingMode::new();
        // 두 단계로 나눠 동시에 돌린다: (1) 캡처·축소 (2) 압축·전송. 한 장을 압축하는 동안 다음 장을 찍어 두어 실제 초당 장수가 거의 두 배가 된다.
        // 사이에는 가장 새 장 하나만 둔다([`Latest`]): 밀려도 쌓이지 않고, 조금 늦었다고 장이 빠지지도 않는다.
        let latest = Latest::default();
        // 한 장을 압축하는 데 걸린 시간(마이크로초): 캡처 쪽이 박자를 정할 때 쓴다.
        let encode_us = AtomicU64::new(0);
        // 길이 받아 주는 초당 장 수(막히면 30): 압축 쪽이 정하고 캡처 쪽이 박자에 쓴다.
        let link_fps = AtomicU64::new(u64::from(max_fps));
        // 압축 단계가 정한 해상도(%): 계속 움직여 한 장이 커지면 낮추고, 멎으면 100으로 되돌린다.
        let scale_pct = AtomicU64::new(100);
        // 멎은 뒤 선명한 장을 마지막으로 보낸 때의 화면 번호(캡처 스레드가 최신 화면과 비교한다). 없으면 u64::MAX.
        let sharp_gen = AtomicU64::new(u64::MAX);
        // 캡처 쪽이 가장 최근에 읽은 화면의 번호: 선명한 한 장을 압축하는 사이 화면이 또 바뀌었으면 그 장은 보내지 않는다(큰 장이 커서 메시지를 막는 것 방지).
        let cur_gen = AtomicU64::new(0);
        // H.264로 마지막으로 보낸 화면 번호(캡처 스레드가 '최신 화면을 아직 못 보냄'을 안다).
        let video_gen = AtomicU64::new(u64::MAX);
        std::thread::scope(|sc| {
            let (stop, device, frames, id) = (&stop, &device, &frames, &id);
            let (scale_pct, sid, sharp_gen, cur_gen) = (&scale_pct, &sid, &sharp_gen, &cur_gen);
            let (video, video_gen) = (&video, &video_gen);
            let (latest, encode_us, link_fps) = (&latest, &encode_us, &link_fps);
            let _close = CloseOnDrop(latest);
            let touched2 = touched.clone();
            sc.spawn(move || {
                let touched = touched2;
                let _close = CloseOnDrop(latest);
                // 화질 자동 조절: 보내는 길이 밀리면 바로 낮추고, 한동안 한가하면 조금씩 올린다(와이파이가 나빠져도 몇 초씩 멈추지 않게).
                let mut q = params.q_move;
                let mut calm = 0u32;
                let mut seq = 0u32;
                let mut still = StaticFilter::new();
                let mut cur_hash_of: Option<u64> = None;
                let mut motion = MotionScale::new();
                // 마지막으로 보낸 장이 선명한 한 장이었는가 / 그 JPEG(되보내기에 그대로 쓴다) / 마지막으로 보낸 시각.
                let mut last_was_sharp = false;
                let mut cache: Option<SharpCache> = None;
                let mut last_sent_at = Instant::now();
                // H.264 인코더는 이 스레드에서 만들고 쓴다. 못 만들면 JPEG로 보낸다(폰은 장의 앞머리로 가린다).
                let full = FrameBits::new(dst.0, dst.1);
                let start = full.start_bps(max_fps);
                let make_encoder = |bps: u32| {
                    let mut e = self
                        .backend
                        .video_encoder(dst.0, dst.1, max_fps, start)
                        .ok()?;
                    if bps != start {
                        e.set_bitrate(bps);
                    }
                    Some(e)
                };
                let mut rate = screen_perf::RateAdapt::new(full, max_fps);
                let mut gaps = screen_perf::FrameGaps::default();
                // 인코더에 지금 알려 둔 비트레이트(한 장의 비트 × `max_fps`).
                let mut bps = start;
                let mut encoder = if video.h264.load(Ordering::Relaxed) {
                    let e = make_encoder(bps);
                    if e.is_none() {
                        video.fall_back(flow.as_ref());
                    }
                    e
                } else {
                    None
                };
                let mut empty = 0u32;
                let mut key_tries = 0u32;
                let mut rebuild = Rebuild::default();
                let mut refine = 0u32;
                loop {
                    // 보낼 새 장이 있는데도 못 보낸 시간만 막힌 것으로 센다.
                    let mut held: Option<Instant> = None;
                    // 폰이 아직 못 받은 장이 많으면 여기서 기다렸다가 **그때의 가장 새 장**을 압축한다(먼저 꺼내 놓고 버리면 그 장이 빠진다).
                    while !stop.load(Ordering::Relaxed)
                        && !latest.closed()
                        && (self.sink.backlog() >= 1
                            || flow.as_ref().is_some_and(|f| {
                                !lock(f).can_send(t0.elapsed().as_millis() as u64)
                            }))
                    {
                        if held.is_none() && latest.waiting() {
                            held = Some(Instant::now());
                        }
                        std::thread::sleep(Duration::from_millis(1));
                    }
                    let blocked_us = held.map_or(0, |t| t.elapsed().as_micros() as u64);
                    let Some(st) = latest.take() else {
                        return;
                    };
                    if stop.load(Ordering::Relaxed) {
                        return;
                    }
                    if st.yuv {
                        if !video.h264.load(Ordering::Relaxed) {
                            continue; // 되돌아가기 직전에 만든 NV12 장
                        }
                        let Some(enc) = encoder.as_mut() else {
                            continue;
                        };
                        // 압축한 장은 버리면 뒤 장이 깨진다: 보낼 수 있는지 압축 **전에** 가린다.
                        let now = t0.elapsed().as_millis() as u64;
                        let queued = flow.as_ref().is_some_and(|f| lock(f).queued());
                        rate.observe(now, blocked_us, queued);
                        link_fps.store(u64::from(rate.fps()), Ordering::Relaxed);
                        if flow.as_ref().is_some_and(|f| !lock(f).can_send(now))
                            || self.sink.backlog() >= 1
                        {
                            continue;
                        }
                        let want_key = video.need_key.load(Ordering::Relaxed);
                        // 화면이 바뀌었는지 모르는 캡처 방식(GDI·맥)은 해시로 가린다. 멎은 뒤 몇 장은 더 보내 또렷하게 한다.
                        if st.changed.is_none() {
                            let last_in = touched.load(Ordering::Relaxed);
                            let active = last_in != 0
                                && now.saturating_sub(last_in - 1) < screen_ack::INPUT_ACTIVE_MS;
                            let hash = hash_frame(&st.rgb);
                            let new = cur_hash_of != Some(hash);
                            cur_hash_of = Some(hash);
                            if new || active {
                                refine = H264_REFINE;
                            }
                            if !still.should_send_with(hash, now, active) && !want_key {
                                if refine == 0 {
                                    continue;
                                }
                                refine -= 1;
                            }
                        }
                        // 부탁은 키프레임이 **실제로 나간 뒤에** 지운다: 먼저 지우면 한 번 어긋났을 때 폰이 까만 화면에 갇힌다.
                        let key = video.need_key.load(Ordering::Relaxed);
                        if !key {
                            key_tries = 0;
                        } else {
                            key_tries += 1;
                            if key_tries > H264_KEY_TRIES && rebuild.allow() {
                                // 인코더가 부탁을 듣지 않는다: 새로 만들면 첫 장이 키프레임이다.
                                key_tries = 0;
                                if let Some(e) = make_encoder(bps) {
                                    *enc = e;
                                }
                            }
                        }
                        let sparse = gaps.observe(t0.elapsed().as_micros() as u64);
                        let want = rate.bits(sparse) * max_fps;
                        if want != bps {
                            bps = want;
                            enc.set_bitrate(bps);
                        }
                        let enc_t = Instant::now();
                        let units = enc.encode(&st.rgb, key);
                        let enc_us = enc_t.elapsed().as_micros() as u64;
                        encode_us.store(enc_us, Ordering::Relaxed);
                        let units = match units {
                            Ok(u) => u,
                            Err(_) => {
                                // 한 번은 새로 만들어 이어 간다. 곧 또 나면 JPEG로 되돌아간다.
                                encoder = if rebuild.allow() { make_encoder(bps) } else { None };
                                if encoder.is_none() {
                                    video.fall_back(flow.as_ref());
                                }
                                continue;
                            }
                        };
                        if units.is_empty() {
                            empty += 1;
                            if empty >= H264_MAX_EMPTY {
                                empty = 0;
                                encoder = if rebuild.allow() { make_encoder(bps) } else { None };
                                if encoder.is_none() {
                                    video.fall_back(flow.as_ref());
                                }
                            }
                            continue;
                        }
                        empty = 0;
                        let hw = enc.hardware();
                        lock(&self.diag).hw = Some(hw);
                        for u in units {
                            // 앞 장이 아직 줄에 있으면 연결 엔진이 이 장을 말없이 버린다. 버려지면 뒤 장이 모두 깨지므로 잠깐 기다리고,
                            // 그래도 안 되면 여기서 그만두고 다음 장을 키프레임으로 만든다.
                            let wait_t = Instant::now();
                            while self.sink.backlog() >= 1 && wait_t.elapsed() < H264_UNIT_WAIT {
                                std::thread::sleep(Duration::from_millis(1));
                            }
                            if self.sink.backlog() >= 1 {
                                video.need_key.store(true, Ordering::Relaxed);
                                break;
                            }
                            let flags = if u.key { codec::FLAG_KEY } else { 0 };
                            let pts = t0.elapsed().as_millis() as u32;
                            let Some(body) = codec::pack(id, seq, pts, flags, &u.data) else {
                                video.fall_back(flow.as_ref());
                                break;
                            };
                            let tx_us = screen_perf::now_us();
                            if !self.sink.send_data(device, body) {
                                self.session_gone(device, id);
                                return;
                            }
                            if perf.timing {
                                let j = json!({"session_id": sid, "seq": seq, "cap_us": st.cap_us, "enc_us": enc_us,
                                               "tx_us": tx_us, "bytes": u.data.len(), "w": st.dims.0, "h": st.dims.1, "q": 0,
                                               "hw": hw});
                                self.sink.send_ctl(
                                    device,
                                    MsgType::ScreenFrameTiming,
                                    Message::Other(MsgType::ScreenFrameTiming, j),
                                );
                            }
                            if u.key {
                                video.need_key.store(false, Ordering::Relaxed);
                            }
                            if let Some(fl) = &flow {
                                lock(fl).on_sent_sized(
                                    seq,
                                    t0.elapsed().as_millis() as u64,
                                    u.data.len(),
                                );
                            }
                            seq = seq.wrapping_add(1);
                            *lock(frames) += 1;
                            let mut d = lock(&self.diag);
                            d.frames += 1;
                            d.last_frame = Some(Instant::now());
                            d.sent_size = st.dims;
                        }
                        video_gen.store(st.gen, Ordering::Release);
                        continue;
                    }
                    // 적응형 크기 목표: 수신확인 왕복으로 어림한 링크 여유에 따라 기준값을 올리고 내린다(수신확인이 없는 옛 상대는 기준값 그대로).
                    let eff = flow
                        .as_ref()
                        .map_or(params, |f| lock(f).budget.apply(params));
                    // 소리를 같이 보내는 동안은 한 장 크기를 묶는다(큰 장 뒤에 소리가 밀리지 않게).
                    let audio = self.sink.audio_active();
                    let move_limit = if audio { AUDIO_MOVE_LIMIT } else { BODY_LIMIT };
                    let target = eff.target.min(move_limit);
                    let mut mode = st.mode;
                    let force = st.force();
                    let rgb = st.rgb;
                    let mut changed = st.changed;
                    // 줄인 화면의 해시(수신확인 방식에서 화면이 바뀌었는지 모를 때만 구한다).
                    let mut cur_hash: Option<u64> = None;
                    if let Some(fl) = &flow {
                        let now = t0.elapsed().as_millis() as u64;
                        // 받는 쪽이 아직 확인하지 않은 장이 한도면 이번 장은 버린다(다음 박자의 최신 장을 쓴다).
                        if !lock(fl).can_send(now) {
                            continue;
                        }
                        if !force && changed.is_none() {
                            // 줄인 화면이 직전과 같으면 보내지 않는다(1초마다 한 장은 보낸다).
                            let last_in = touched.load(Ordering::Relaxed);
                            let active = last_in != 0
                                && now.saturating_sub(last_in - 1) < screen_ack::INPUT_ACTIVE_MS;
                            let hash = hash_frame(&rgb);
                            cur_hash = Some(hash);
                            let send = still.should_send_with(hash, now, active);
                            changed = Some(send);
                            if send
                                && last_was_sharp
                                && cache.as_ref().is_some_and(|c| c.1 == st.dims && c.3 == Some(hash))
                            {
                                // 1초 유지 신호: 화면이 그대로이고 마지막으로 보낸 장이 선명한 한 장이면 그 장을 다시 보낸다(선명도가 1초마다 오르내리지 않게).
                                mode = Mode::Keepalive;
                            }
                            if !send {
                                // 캡처 방식이 '안 바뀜'을 못 알려 주는 경우(GDI·맥): 같은 화면이 멎었는데 마지막으로 보낸 장이 선명하지 않으면 선명한 한 장으로 다시 보낸다.
                                if !last_was_sharp
                                    && st.dims == dst
                                    && last_sent_at.elapsed()
                                        >= Duration::from_millis(screen_quality::still_ms(
                                            t0.elapsed().as_millis() as u64
                                        ))
                                {
                                    mode = Mode::Sharp;
                                } else {
                                    motion.set_pct(scale_pct.load(Ordering::Relaxed) as u32);
                                    motion.observe(false, 0, target);
                                    scale_pct.store(u64::from(motion.pct()), Ordering::Relaxed);
                                    continue;
                                }
                            }
                        }
                    }
                    let enc_t = Instant::now();
                    let (jpeg, q_used) = match mode {
                        Mode::Keepalive => match &cache {
                            // 앞서 보낸 선명한 장이 아직 최신 화면이면 압축 없이 그대로 다시 보낸다.
                            Some((j, d, g, h))
                                if *d == st.dims
                                    && (*g == st.gen || (h.is_some() && *h == cur_hash)) =>
                            {
                                (j.clone(), eff.q_still)
                            }
                            _ => continue,
                        },
                        Mode::Sharp => {
                            let lim = eff.still_limit.min(if audio {
                                AUDIO_SHARP_LIMIT
                            } else {
                                BODY_LIMIT
                            });
                            let Ok(j) = codec::encode_within_c(
                                &rgb,
                                st.dims.0,
                                st.dims.1,
                                eff.q_still,
                                lim,
                                codec::Chroma::C444,
                            ) else {
                                continue;
                            };
                            (j, eff.q_still)
                        }
                        Mode::Sparse => {
                            let lim = (target * 2).min(move_limit);
                            let Ok(j) = codec::encode_within_c(
                                &rgb,
                                st.dims.0,
                                st.dims.1,
                                eff.q_slow,
                                lim,
                                params.move_chroma,
                            ) else {
                                continue;
                            };
                            (j, eff.q_slow)
                        }
                        Mode::Moving => {
                            if self.sink.backlog() >= 1 {
                                q = q.saturating_sub(4).max(screen_quality::Q_FLOOR);
                                calm = 0;
                            } else {
                                calm += 1;
                                if calm >= 20 && q < eff.q_move {
                                    q = (q + 3).min(eff.q_move);
                                    calm = 0;
                                }
                            }
                            let Ok(mut j) = codec::encode_within_c(
                                &rgb,
                                st.dims.0,
                                st.dims.1,
                                q,
                                move_limit,
                                params.move_chroma,
                            ) else {
                                continue;
                            };
                            // 목표의 3배를 넘는 장은 그대로 쓰면 그 뒤의 커서·조작 응답이 수십 ms 막힌다: 한 번만 낮춰 다시 압축한다(압축은 1080p에서 ~15ms).
                            if j.len() >= target * 3 {
                                q = screen_quality::adapt_quality(q, j.len(), target, eff.q_move);
                                if let Ok(j2) = codec::encode_within_c(
                                    &rgb,
                                    st.dims.0,
                                    st.dims.1,
                                    q,
                                    move_limit,
                                    params.move_chroma,
                                ) {
                                    j = j2;
                                }
                            }
                            // 크기 기준 조절: 목표보다 크면 크기 비율만큼 바로 낮추고, 많이 작으면 천천히 올린다.
                            let nq = screen_quality::adapt_quality(q, j.len(), target, eff.q_move);
                            if nq < q {
                                calm = 0;
                            }
                            q = nq;
                            (j, q)
                        }
                    };
                    let enc_us = if mode == Mode::Keepalive {
                        0
                    } else {
                        enc_t.elapsed().as_micros() as u64
                    };
                    if mode == Mode::Moving {
                        motion.set_pct(scale_pct.load(Ordering::Relaxed) as u32);
                        motion.observe(changed != Some(false), jpeg.len(), target);
                        scale_pct.store(u64::from(motion.pct()), Ordering::Relaxed);
                    }
                    if mode == Mode::Sharp && cur_gen.load(Ordering::Acquire) != st.gen {
                        continue;
                    }
                    let Some(body) = codec::pack(
                        id,
                        seq,
                        t0.elapsed().as_millis() as u32,
                        codec::FLAG_KEY,
                        &jpeg,
                    ) else {
                        continue;
                    };
                    // 앞 장이 아직 소켓에 못 나갔으면 이 장은 버린다(최신 장만 보낸다; 보내기 대기열에 쌓지 않는다).
                    if self.sink.backlog() >= 1 {
                        continue;
                    }
                    let tx_us = screen_perf::now_us();
                    if !self.sink.send_data(device, body) {
                        // 연결이 끊겼다: 세션을 정리한다.
                        self.session_gone(device, id);
                        return;
                    }
                    last_sent_at = Instant::now();
                    last_was_sharp = matches!(mode, Mode::Sharp | Mode::Keepalive);
                    match mode {
                        Mode::Sharp => {
                            sharp_gen.store(st.gen, Ordering::Release);
                            cache = Some((jpeg.clone(), st.dims, st.gen, cur_hash));
                        }
                        Mode::Keepalive => {}
                        _ => cache = None,
                    }
                    if perf.timing {
                        let j = json!({"session_id": sid, "seq": seq, "cap_us": st.cap_us, "enc_us": enc_us,
                                       "tx_us": tx_us, "bytes": jpeg.len(), "w": st.dims.0, "h": st.dims.1, "q": q_used});
                        self.sink.send_ctl(
                            device,
                            MsgType::ScreenFrameTiming,
                            Message::Other(MsgType::ScreenFrameTiming, j),
                        );
                    }
                    if let Some(fl) = &flow {
                        lock(fl).on_sent_sized(seq, t0.elapsed().as_millis() as u64, jpeg.len());
                    }
                    seq = seq.wrapping_add(1);
                    *lock(frames) += 1;
                    let mut d = lock(&self.diag);
                    d.frames += 1;
                    d.last_frame = Some(Instant::now());
                    d.sent_size = st.dims;
                }
            });
            let mut next = Instant::now();
            let mut last_change = Instant::now();
            let mut last_sent = Instant::now();
            let mut gen = 0u64;
            // 선명한 한 장·1초 되보내기를 위해 마지막 화면(BGRA)과, 마지막으로 보낸 해상도(%)를 들고 있는다.
            let mut last_bgra: Option<Vec<u8>> = None;
            let mut last_pct = 100u32;
            let loop_t0 = Instant::now();
            let mut refine_left = 0u32;
            let mut last_first_try: Option<Instant> = None;
            let mut steady = screen_perf::SteadyPace::default();
            let mut pacer = screen_perf::FramePacer::default();
            let mut diff = screen_perf::FrameDiff::default();
            while !stop.load(Ordering::Relaxed) {
                let now = Instant::now();
                if now < next {
                    std::thread::sleep((next - now).min(Duration::from_millis(20)));
                    continue;
                }
                if !video.h264.load(Ordering::Relaxed) && self.sink.backlog() >= 1 {
                    // 보내는 길이 꽉 찼다: 이번 박자는 건너뛴다. H.264는 압축 스레드가 기다렸다 가장 새 장을 쓰므로 여기서 거르지 않는다(거르면 장이 빠진다).
                    next = now + Duration::from_millis(2);
                    continue;
                }
                let cap_t = Instant::now();
                // 캡처 방식은 도중에 바뀔 수 있다(DXGI → GDI): 매번 다시 묻는다(GDI 장을 '새 화면'으로만 치면 같은 화면을 끝없이 보낸다).
                let event = grabber.event_driven();
                // 화면이 바뀔 때까지 기다리는 방식이면 바뀌는 즉시(최대 100ms) 읽고, 아니면 바로 읽는다.
                let mut got = grabber.grab_changed(if event { 100 } else { 0 });
                // 첫 장 보험: 캡처가 한동안 한 장도 못 줬으면(정지 데스크톱·모든 창 최소화·화면 전환 직후) 즉시 한 장을 직접 찍어 폰이 까만 채로 남지 않게 한다.
                if gen == 0
                    && !matches!(got, GrabResult::New(_))
                    && screen_quality::first_frame_retry_due(
                        loop_t0.elapsed().as_millis() as u64,
                        last_first_try.map(|t| t.elapsed().as_millis() as u64),
                    )
                {
                    last_first_try = Some(Instant::now());
                    if let Some(b) = grabber.grab() {
                        got = GrabResult::New(b);
                    }
                }
                let got_t = Instant::now();
                // 보는 도중 해상도·회전이 바뀌면 장의 크기도 바뀐다: 옛 크기의 장은 버리고 새 크기로 읽는다.
                if grabber.size() != src {
                    src = grabber.size();
                    last_bgra = None;
                }
                // 방식이 방금 바뀌었으면 바뀐 방식 기준으로 판단한다(GDI 장은 해시로 같음을 가린다).
                let event = grabber.event_driven();
                // 화면 복제는 그림이 같아도(포인터만 움직임 등) '새 장'을 줄 수 있다: 똑같으면 안 바뀐 것으로 쳐야 선명한 장이 제때 간다.
                got = match (got, last_bgra.as_deref()) {
                    (GrabResult::New(b), Some(prev))
                        if event && diff.same(prev, &b, src.0 as usize * 4) =>
                    {
                        grabber.recycle(b);
                        GrabResult::Unchanged
                    }
                    (g, _) => g,
                };
                {
                    let mut d = lock(&self.diag);
                    d.capture = grabber.kind();
                    d.stale_hits = grabber.stale_hits();
                    match &got {
                        GrabResult::New(_) => {
                            d.cap_new += 1;
                            d.last_new = Some(Instant::now());
                        }
                        GrabResult::Unchanged => d.cap_same += 1,
                        GrabResult::Failed => d.cap_fail += 1,
                    }
                }
                let (bgra, changed) = match got {
                    GrabResult::New(b) => (Some(b), if event { Some(true) } else { None }),
                    GrabResult::Unchanged => (None, None),
                    GrabResult::Failed => {
                        // 일시적인 실패(화면 전환 등)는 건너뛴다.
                        std::thread::sleep(Duration::from_millis(50));
                        continue;
                    }
                };
                let pct = scale_pct.load(Ordering::Relaxed) as u32;
                let (bgra, changed, mode) = match bgra {
                    Some(b) => {
                        // 앞 변화와 떨어져 온 장(타자·클릭 결과)은 조금 더 선명하게.
                        let gap = last_change.elapsed().as_millis() as u64;
                        last_change = Instant::now();
                        gen += 1;
                        cur_gen.store(gen, Ordering::Release);
                        refine_left = H264_REFINE;
                        (b, changed, screen_quality::classify_new(gap))
                    }
                    None => {
                        // 안 바뀜: 멎은 뒤 최신 화면을 아직 선명하게 못 보냈으면 선명한 한 장, 아니면 1초마다 되보내기만 한다.
                        let Some(prev) = last_bgra.take() else {
                            continue;
                        };
                        let h264 = video.h264.load(Ordering::Relaxed);
                        // H.264: 최신 화면을 아직 못 보냈거나, 다듬는 중이거나, 폰이 키프레임을 달라고 하면 앞 화면을 다시 넣는다.
                        // 키프레임 요청이 아니면 화면이 잠깐이라도 멎은 뒤에만([`H264_SETTLE`]).
                        let video_due = h264
                            && (video.need_key.load(Ordering::Relaxed)
                                || (last_change.elapsed() >= H264_SETTLE
                                    && (refine_left > 0
                                        || video_gen.load(Ordering::Acquire) != gen)));
                        let sharp_due = !h264
                            && (last_pct < 100 || sharp_gen.load(Ordering::Acquire) != gen)
                            && last_change.elapsed()
                                >= Duration::from_millis(screen_quality::still_ms(
                                    t0.elapsed().as_millis() as u64,
                                ));
                        if !(sharp_due
                            || video_due
                            || last_sent.elapsed() >= Duration::from_millis(1000))
                        {
                            last_bgra = Some(prev);
                            continue;
                        }
                        if sharp_due {
                            scale_pct.store(100, Ordering::Relaxed);
                        }
                        refine_left = refine_left.saturating_sub(1);
                        (
                            prev,
                            Some(false),
                            if sharp_due {
                                Mode::Sharp
                            } else {
                                Mode::Keepalive
                            },
                        )
                    }
                };
                let force = matches!(mode, Mode::Sharp | Mode::Keepalive);
                // 해상도는 줄이지 않는다(사용자 요구: 1080p 이상). 크기는 JPEG 화질([`screen_quality::Q_FLOOR`] 이상)과 장수(수신확인)로 맞춘다.
                let _ = (force, pct);
                let use_pct = 100u32;
                let (dw, dh) = if use_pct >= 100 {
                    dst
                } else {
                    screen_perf::scaled_size(dst.0, dst.1, use_pct)
                };
                let yuv = video.h264.load(Ordering::Relaxed);
                let conv_t = Instant::now();
                let rgb = match mode {
                    _ if yuv => {
                        codec::bgra_to_nv12(&bgra, src.0, src.1, src.0 as usize * 4, dw, dh)
                    }
                    // 앞서 보낸 선명한 JPEG를 그대로 다시 보내므로 변환이 필요 없다(압축 스레드가 없으면 건너뛴다).
                    Mode::Keepalive => Vec::new(),
                    // 줄여야 하는 화면은 움직이는 장도 부드럽게 줄인다(가까운 점 뽑기는 글자가 깨진다).
                    _ => {
                        codec::scale_to_rgb_smooth(&bgra, src.0, src.1, src.0 as usize * 4, dw, dh)
                    }
                };
                if yuv {
                    steady.observe(
                        loop_t0.elapsed().as_millis() as u64,
                        conv_t.elapsed().as_micros() as u64,
                        encode_us.load(Ordering::Relaxed),
                    );
                }
                if let Some(old) = last_bgra.replace(bgra) {
                    grabber.recycle(old);
                }
                last_pct = use_pct;
                let cap_us = cap_t.elapsed().as_micros() as u64;
                let st = Staged {
                    rgb,
                    dims: (dw, dh),
                    cap_us,
                    changed,
                    mode,
                    gen,
                    yuv,
                };
                last_sent = Instant::now();
                if !latest.put(st) {
                    break;
                }
                // 다음 박자: 방금 읽은 때부터 한 박자 뒤. 최근에 바뀌었거나 조작 중이면 최대 박자, 한동안 안 바뀌면 5fps로 쉰다.
                let last_in = touched.load(Ordering::Relaxed);
                let input_recent = last_in != 0
                    && (t0.elapsed().as_millis() as u64).saturating_sub(last_in - 1)
                        < screen_ack::INPUT_ACTIVE_MS;
                let since = if input_recent {
                    0
                } else {
                    last_change.elapsed().as_millis() as u64
                };
                let mut fps = steady.cap(screen_perf::pace_fps(max_fps, since));
                if yuv {
                    fps = fps.min(link_fps.load(Ordering::Relaxed) as u32);
                }
                let us = |t: Instant| t.duration_since(loop_t0).as_micros() as u64;
                next =
                    loop_t0 + Duration::from_micros(pacer.after(us(cap_t), us(got_t), fps, event));
            }
        });
    }

    fn input(&self, device_id: &str, v: &Value) {
        let Some(id) = v
            .get("session_id")
            .and_then(Value::as_str)
            .and_then(uuid_to_bytes)
        else {
            return;
        };
        let Some(events) = v.get("events").and_then(Value::as_array) else {
            return;
        };
        let mut g = lock(&self.cur);
        let Some(s) = g.as_mut() else {
            lock(&self.diag).ignored += 1;
            return;
        };
        if s.id != id || !s.control || !s.device_id.eq_ignore_ascii_case(device_id) {
            lock(&self.diag).ignored += 1;
            return; // 조작을 허용하지 않은 세션이거나 세션을 연 기기가 아닌 다른 기기의 입력: 오류도 보내지 않고 무시
        }
        let now = Instant::now();
        s.heard = now;
        let arrival = s.t0.elapsed().as_millis() as u64;
        let ts = v.get("ts").and_then(Value::as_u64);
        let seq = v.get("seq").and_then(Value::as_u64);
        let verdict = s.gate.admit(arrival, ts, seq);
        // 늦은 묶음의 이동·스크롤은 버리고(커서가 뒤늦게 튀지 않게), 남은 상대 이동은 합쳐 한도 안으로 자른다.
        let all: Vec<Value> = events.iter().take(MAX_EVENTS).cloned().collect();
        // 늦어서 버려지는 상대 이동도 '마우스를 쓰는 중'이라는 증거다: 안 적으면 같이 밀려온 지휘봉의 옛 자리로 커서가 튄다.
        if all.iter().any(|e| {
            e["k"] == "rel"
                && ["dx", "dy"]
                    .iter()
                    .any(|k| e[*k].as_i64().unwrap_or(0) != 0)
        }) {
            s.last_rel = Some(now);
        }
        let events = input_gate::filter_batch(&all, verdict);
        s.recent
            .retain(|t| now.duration_since(*t) < Duration::from_secs(1));
        let mut room = MAX_EVENTS_PER_SEC.saturating_sub(s.recent.len());
        // 버튼·키를 놓는 이벤트와 버튼 이벤트는 속도 제한에 걸려도 버리지 않는다(눌린 채 남는 것 방지).
        let mut pass: Vec<Value> = Vec::new();
        for ev in events {
            if input_gate::critical(&ev) {
                pass.push(ev);
            } else if room > 0 {
                room -= 1;
                s.recent.push(now);
                pass.push(ev);
            }
        }
        let (pass, rel, abs, abs_dropped) = s.yield_abs(pass, now);
        if !pass.is_empty() {
            s.touched
                .store(s.t0.elapsed().as_millis() as u64 + 1, Ordering::Relaxed);
        }
        {
            let mut d = lock(&self.diag);
            d.batches += 1;
            d.events += all.len() as u64;
            d.passed += pass.len() as u64;
            d.rel += rel;
            d.abs += abs;
            d.abs_dropped += abs_dropped;
            d.last_input = Some(now);
        }
        self.backend.note_batch(rel, abs, pass.len() as u64);
        let in_ack = s.in_ack.clone();
        let stop = s.stop.clone();
        let my_id = s.id;
        drop(g);
        for ev in &pass {
            // 세션이 이미 끝났으면(release_all 뒤) 남은 입력은 넣지 않는다: 눌린 채 남는 버튼·키를 막는다.
            if stop.load(Ordering::Relaxed) {
                break;
            }
            self.backend.inject(ev);
        }
        // 넣는 도중에 세션이 끝났다면 방금 넣은 입력이 release_all 뒤에 눌림을 남겼을 수 있다: 한 번 더 놓는다.
        // 단, 그 사이 같은 폰이 새 세션을 열었다면 놓지 않는다(새 세션의 눌림까지 놓는 것 방지; 한계: 이때 끝난 세션이 남긴 눌림은
        // 새 세션이 끝나거나 [가운데] 때 놓인다).
        if stop.load(Ordering::Relaxed) && lock(&self.cur).as_ref().is_none_or(|c| c.id == my_id) {
            self.backend.release_all();
        }
        // 넣기를 마친 묶음 번호를 알린다(커서 메시지가 실어 폰이 '입력 왕복'을 어림한다). 늦은 묶음도 번호는 올린다.
        if let Some(sq) = seq {
            in_ack.fetch_max(sq.saturating_add(1), Ordering::Release);
        }
    }

    /// 앞 세션의 폰과 연결이 끊겼으면 세션을 정리하고 눌린 버튼을 놓는다(주기적으로 불러 준다). 정리했으면 `true`.
    pub fn check_link(&self) -> bool {
        self.backend.retry_release();
        let dev = lock(&self.cur).as_ref().map(|s| s.device_id.clone());
        match dev {
            Some(d) if !self.sink.connected(&d) => {
                self.device_gone(&d);
                true
            }
            _ => {
                self.release_if_silent(Instant::now());
                false
            }
        }
    }

    /// 연결은 살아 있는데 폰이 [`SILENT_RELEASE`] 넘게 조용하면 눌린 것을 놓는다(세션은 두고; 눌린 게 없으면 아무것도 안 보낸다).
    fn release_if_silent(&self, now: Instant) {
        let silent = lock(&self.cur)
            .as_ref()
            .is_some_and(|s| s.pings && now.saturating_duration_since(s.heard) >= SILENT_RELEASE);
        if silent {
            self.backend.release_all();
        }
    }
}

pub fn os_name() -> &'static str {
    if cfg!(target_os = "macos") {
        "mac"
    } else {
        "windows"
    }
}

impl FrameHandler for ScreenSourceService {
    fn on_frame(&self, device_id: &str, t: MsgType, _f: Flags, _rid: u64, m: &Message) -> bool {
        let Message::Other(_, v) = m else {
            return false;
        };
        match t {
            // `start`는 Arc<Self>가 필요해 `ScreenSourceHandler`가 받는다.
            MsgType::ScreenStop => {
                if let Some(id) = v
                    .get("session_id")
                    .and_then(Value::as_str)
                    .and_then(uuid_to_bytes)
                {
                    let mut g = lock(&self.cur);
                    if g.as_ref()
                        .is_some_and(|s| s.id == id && s.device_id.eq_ignore_ascii_case(device_id))
                    {
                        if let Some(s) = g.take() {
                            s.stop.store(true, Ordering::Relaxed);
                        }
                        drop(g);
                        self.backend.release_all();
                        self.sink.set_fast(false);
                    } else {
                        // 아직 여는 중인 세션의 정지일 수 있다.
                        *lock(&self.stop_early) = Some(id);
                    }
                }
                true
            }
            MsgType::InputEvent => {
                self.input(device_id, v);
                true
            }
            MsgType::ScreenAck => {
                // H.264 요청(선택 필드): `need_key` = 키프레임이 필요하다, `codec: "mjpeg"` = 풀 수 없으니 JPEG로 바꿔 달라.
                if let Some(id) = v
                    .get("session_id")
                    .and_then(Value::as_str)
                    .and_then(uuid_to_bytes)
                {
                    let g = lock(&self.cur);
                    if let Some(s) = g
                        .as_ref()
                        .filter(|s| s.id == id && s.device_id.eq_ignore_ascii_case(device_id))
                    {
                        if v.get("codec").and_then(Value::as_str) == Some("mjpeg") {
                            s.video.fall_back(s.flow.as_ref());
                        }
                        if v.get("need_key").and_then(Value::as_bool) == Some(true) {
                            s.video.need_key.store(true, Ordering::Relaxed);
                        }
                    }
                }
                // 받는 쪽의 수신확인: 이 세션의 보낸 장 수 제한을 푼다. 다른 세션·기기의 확인은 무시.
                if let (Some(id), Some(seq)) = (
                    v.get("session_id")
                        .and_then(Value::as_str)
                        .and_then(uuid_to_bytes),
                    v.get("seq").and_then(Value::as_u64),
                ) {
                    let mut g = lock(&self.cur);
                    if let Some(s) = g
                        .as_mut()
                        .filter(|s| s.id == id && s.device_id.eq_ignore_ascii_case(device_id))
                    {
                        s.heard = Instant::now();
                        if let (Some(fl), Ok(seq)) = (&s.flow, u32::try_from(seq)) {
                            lock(fl).on_ack(seq, s.t0.elapsed().as_millis() as u64);
                        }
                    }
                }
                true
            }
            MsgType::ScreenClockPing => {
                // 시계 맞춤(규격 2.40): 받은 때(s1)와 답하는 때(s2)를 노트북 시계로 돌려준다. 폰이 NTP 방식으로 차이를 구한다.
                let s1 = screen_perf::now_us();
                if let (Some(c0), Some(sid)) = (
                    v.get("c0").and_then(Value::as_u64),
                    v.get("session_id").and_then(Value::as_str),
                ) {
                    let ok = lock(&self.cur).as_mut().is_some_and(|s| {
                        let mine = s.device_id.eq_ignore_ascii_case(device_id)
                            && uuid_to_bytes(sid) == Some(s.id);
                        if mine {
                            s.poke.fetch_add(1, Ordering::Release);
                            s.heard = Instant::now();
                        }
                        mine
                    });
                    if ok {
                        let body = json!({"session_id": sid, "c0": c0, "s1": s1, "s2": screen_perf::now_us()});
                        self.sink.send_ctl(
                            device_id,
                            MsgType::ScreenClockPong,
                            Message::Other(MsgType::ScreenClockPong, body),
                        );
                    }
                }
                true
            }
            MsgType::ScreenStatus => true, // 수신 상태(화질 조절)는 다음 버전
            _ => false,
        }
    }

    fn features(&self) -> Vec<String> {
        if !self.enabled.load(Ordering::Relaxed) {
            return Vec::new();
        }
        let mut f = vec!["screen_view".to_string()];
        if self.backend.can_inject() {
            f.push("remote_control".to_string());
        }
        f.push(crate::screen_ack::FEATURE.to_string());
        if self.backend.has_cursor() {
            f.push(screen_perf::FEATURE.to_string());
        }
        f
    }
}

/// `ScreenStartRequest`는 스레드를 시작하려고 `Arc<ScreenSourceService>`가 필요하다: 이 얇은 처리기가 받아 위임한다.
pub struct ScreenSourceHandler(pub Arc<ScreenSourceService>);

impl FrameHandler for ScreenSourceHandler {
    fn on_frame(&self, device_id: &str, t: MsgType, f: Flags, rid: u64, m: &Message) -> bool {
        if t == MsgType::ScreenStartRequest {
            if let Message::Other(_, v) = m {
                self.0.request_start(device_id, v);
            }
            return true;
        }
        self.0.on_frame(device_id, t, f, rid, m)
    }
    fn features(&self) -> Vec<String> {
        self.0.features()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 시험이 끝나면(실패해도) 화면 보기를 끈다: 켜 둔 채 끝나면 뒤에서 계속 돌아 다음 시험들이 굶는다.
    impl Drop for ScreenSourceHandler {
        fn drop(&mut self) {
            self.0.stop_current("test");
        }
    }

    struct FakeGrab(Arc<Mutex<u32>>);
    impl Grabber for FakeGrab {
        fn size(&self) -> (u32, u32) {
            (1920, 1080)
        }
        fn grab(&mut self) -> Option<Vec<u8>> {
            *lock(&self.0) += 1;
            Some(vec![90u8; 1920 * 1080 * 4])
        }
    }
    struct FakeBackend {
        grabs: Arc<Mutex<u32>>,
        injected: Mutex<Vec<Value>>,
        released: Mutex<Vec<()>>,
        began: Mutex<u32>,
        blocked: Mutex<Option<&'static str>>,
        inject_ok: bool,
        open_ok: bool,
        /// 시험용: 첫 inject 안에서 세션을 끝낸다(입력 도중 세션 종료 경합).
        stop_in_inject: Mutex<Option<Arc<ScreenSourceService>>>,
        /// 시험용: 세션을 끝낸 직후 같은 폰이 새 세션(SID2)을 연다.
        restart_in_inject: Mutex<Option<Arc<ScreenSourceService>>>,
    }
    impl Backend for FakeBackend {
        fn open(&self) -> Result<(Box<dyn Grabber>, u32), String> {
            if self.open_ok {
                Ok((Box::new(FakeGrab(self.grabs.clone())), 1))
            } else {
                Err("no".into())
            }
        }
        fn inject(&self, ev: &Value) {
            lock(&self.injected).push(ev.clone());
            let svc = lock(&self.stop_in_inject).take();
            if let Some(svc) = svc {
                svc.stop_current("test");
                if let Some(svc2) = lock(&self.restart_in_inject).take() {
                    svc2.request_start(
                        DEV,
                        &json!({"session_id": "1c7d2f1f-9b4c-4b63-8e1f-4d2a6b8e3c22", "control": true, "video": false}),
                    );
                }
            }
        }
        fn can_inject(&self) -> bool {
            self.inject_ok
        }
        fn release_all(&self) {
            lock(&self.released).push(());
        }
        fn begin_input(&self) {
            *lock(&self.began) += 1;
        }
        fn input_blocked(&self) -> Option<&'static str> {
            *lock(&self.blocked)
        }
    }
    #[derive(Default)]
    struct FakeSink {
        ctl: Mutex<Vec<(MsgType, Value)>>,
        data: Mutex<Vec<Vec<u8>>>,
        fast: Mutex<Vec<bool>>,
        fail_data: AtomicBool,
        /// 참이면 연결이 끊긴 것으로 답한다.
        gone: AtomicBool,
        /// 참이면 제어 메시지 보내기가 실패한다(순간 끊김·재연결 중).
        fail_ctl: AtomicBool,
        /// 참이면 영상 한 장을 받을 때마다 줄이 찬다(시험이 비워 줄 때까지).
        clog: AtomicBool,
        pending: std::sync::atomic::AtomicUsize,
    }
    impl Sink for FakeSink {
        fn connected(&self, _d: &str) -> bool {
            !self.gone.load(Ordering::Relaxed)
        }
        fn send_ctl(&self, _d: &str, t: MsgType, m: Message) -> bool {
            if self.fail_ctl.load(Ordering::Relaxed) {
                return false;
            }
            if let Message::Other(_, v) = m {
                lock(&self.ctl).push((t, v));
            }
            true
        }
        fn send_data(&self, _d: &str, body: Vec<u8>) -> bool {
            if self.fail_data.load(Ordering::Relaxed) {
                return false;
            }
            // 진짜 연결 엔진처럼, 줄이 차 있으면 말없이 버린다.
            if self.backlog() == 0 {
                lock(&self.data).push(body);
                let n = usize::from(self.clog.load(Ordering::SeqCst));
                self.pending.store(n, Ordering::SeqCst);
            }
            true
        }
        fn backlog(&self) -> usize {
            self.pending.load(Ordering::SeqCst)
        }
        fn set_fast(&self, on: bool) {
            lock(&self.fast).push(on);
        }
    }

    const DEV: &str = "11111111-2222-4333-8444-555555555555";
    const SID: &str = "0b6c1f0e-8a3b-4a52-9d0e-3c1f5a7d2b11";

    fn rig(
        inject_ok: bool,
        open_ok: bool,
    ) -> (ScreenSourceHandler, Arc<FakeBackend>, Arc<FakeSink>) {
        let b = Arc::new(FakeBackend {
            grabs: Arc::new(Mutex::new(0)),
            injected: Mutex::new(vec![]),
            released: Mutex::new(vec![]),
            began: Mutex::new(0),
            blocked: Mutex::new(None),
            inject_ok,
            open_ok,
            stop_in_inject: Mutex::new(None),
            restart_in_inject: Mutex::new(None),
        });
        let s = Arc::new(FakeSink::default());
        (
            ScreenSourceHandler(ScreenSourceService::new(b.clone(), s.clone(), true)),
            b,
            s,
        )
    }
    fn msg(t: MsgType, v: Value) -> Message {
        Message::Other(t, v)
    }
    fn send(h: &ScreenSourceHandler, t: MsgType, v: Value) -> bool {
        h.on_frame(DEV, t, Flags::control(), 1, &msg(t, v))
    }
    fn wait(mut f: impl FnMut() -> bool) {
        // 느린 CI(맥·윈도, 디버그 빌드 + 시험 병렬)에서도 안 흔들리게 넉넉히.
        let end = Instant::now() + Duration::from_secs(20);
        while !f() {
            assert!(Instant::now() < end, "시간 초과");
            std::thread::sleep(Duration::from_millis(10));
        }
    }
    fn start_req(control: bool) -> Value {
        json!({"session_id": SID, "max_width": 1280, "max_height": 720, "max_fps": 30, "codecs": ["h264", "mjpeg"], "control": control})
    }

    /// 화면 열기가 느려도 배경 시작이면 부른(연결) 스레드는 바로 돌아오고, 여는 중에 온 정지는 세션을 만들지 않는다.
    #[test]
    fn background_start_does_not_block_the_caller_and_honors_an_early_stop() {
        struct SlowOpen;
        impl Backend for SlowOpen {
            fn open(&self) -> Result<(Box<dyn Grabber>, u32), String> {
                std::thread::sleep(Duration::from_millis(1500));
                Ok((Box::new(FakeGrab(Arc::new(Mutex::new(0)))), 1))
            }
            fn inject(&self, _ev: &Value) {}
            fn can_inject(&self) -> bool {
                true
            }
        }
        let s = Arc::new(FakeSink::default());
        let svc = ScreenSourceService::new(Arc::new(SlowOpen), s.clone(), true);
        svc.start_in_background();
        let h = ScreenSourceHandler(svc);
        let accepted = |s: &FakeSink| {
            lock(&s.ctl)
                .iter()
                .any(|(t, _)| *t == MsgType::ScreenStartAccept)
        };
        let at = Instant::now();
        send(&h, MsgType::ScreenStartRequest, start_req(true));
        assert!(
            at.elapsed() < Duration::from_millis(1000),
            "{:?}",
            at.elapsed()
        );
        send(&h, MsgType::ScreenStop, json!({"session_id": SID}));
        std::thread::sleep(Duration::from_millis(2200));
        assert!(!accepted(&s) && !h.0.view().active);
        assert_eq!(lock(&s.fast).last(), Some(&false));
        // 정지가 없으면 평소대로 열린다.
        let mut req = start_req(true);
        req["session_id"] = json!("1c7d2f1f-9b4c-4b63-8e1f-4d2a6b8e3c22");
        send(&h, MsgType::ScreenStartRequest, req);
        wait(|| accepted(&s) && h.0.view().active);
        h.0.stop_current("user");
    }

    #[test]
    fn start_accepts_with_720p_and_streams_jpeg_frames_then_stops() {
        let (h, _b, s) = rig(true, true);
        assert!(send(&h, MsgType::ScreenStartRequest, start_req(true)));
        let (t, a) = lock(&s.ctl)[0].clone();
        assert_eq!(t, MsgType::ScreenStartAccept);
        assert_eq!(a["accept"], true);
        assert_eq!(
            (a["width"].as_u64(), a["height"].as_u64(), a["fps"].as_u64()),
            (Some(1280), Some(720), Some(30))
        );
        assert_eq!(a["codec"], "mjpeg");
        assert_eq!(a["control_granted"], true);
        assert_eq!(*lock(&s.fast), vec![true]);
        wait(|| lock(&s.data).len() >= 3);
        let body = lock(&s.data)[0].clone();
        let u = codec::unpack(&body).unwrap();
        assert_eq!(u.session, uuid_to_bytes(SID).unwrap());
        assert_eq!(&u.data[..2], &[0xFF, 0xD8]);
        assert!(h.0.view().active);
        h.0.stop_current("user");
        assert!(!h.0.view().active);
        assert_eq!(lock(&s.ctl).last().unwrap().0, MsgType::ScreenStop);
        assert_eq!(*lock(&s.fast), vec![true, false]);
        let n = lock(&s.data).len();
        std::thread::sleep(Duration::from_millis(150));
        assert!(
            lock(&s.data).len() <= n + 1,
            "멈춘 뒤에는 영상이 더 오지 않는다"
        );
    }

    #[test]
    fn legacy_request_gets_no_ack_mode_and_ack_request_skips_static_frames() {
        // 옛 상대: screen_ack 필드 없음 -> accept에 false, 정지 화면도 계속 보낸다(이전 동작).
        let (h, _b, s) = rig(true, true);
        send(&h, MsgType::ScreenStartRequest, start_req(false));
        assert_eq!(lock(&s.ctl)[0].1["screen_ack"], false);
        wait(|| lock(&s.data).len() >= 3);
        h.0.stop_current("user");
        // 새 상대: 정지 화면은 첫 장만 가고, 1초 유지 신호 때 한 장이 더 간다.
        let (h, b, s) = rig(true, true);
        let mut req = start_req(false);
        req["screen_ack"] = json!(true);
        let started = Instant::now();
        send(&h, MsgType::ScreenStartRequest, req);
        assert_eq!(lock(&s.ctl)[0].1["screen_ack"], true);
        // 첫 장(움직이는 중 화질) 뒤 같은 화면이 멎으면 선명한 한 장이 한 번 더 간다(4:4:4·높은 화질). 그 뒤로는 건너뛴다.
        wait(|| lock(&s.data).len() >= 2);
        // 같은 화면을 여러 번 더 읽는 동안 늘 수 있는 것은 1초 유지 신호뿐이다(느린 실행기에서도 맞도록 지난 시간만큼 허용).
        let grabbed = *lock(&b.grabs);
        wait(|| *lock(&b.grabs) >= grabbed + 8);
        let n = lock(&s.data).len();
        let keepalives = (started.elapsed().as_millis() as u64 / screen_ack::KEEPALIVE_MS) as usize;
        assert!(
            n <= 2 + keepalives,
            "멎은 뒤 선명한 한 장 뒤에는 같은 장을 건너뛴다: {n}장"
        );
        // (느린 실행기에서는 첫 장이 이미 멎은 뒤에 찍혀 같은 값일 수 있어 두 장의 같고 다름은 따지지 않는다.)
        // 1초 유지 신호: 정지 화면이어도 한 장이 더 간다.
        send(&h, MsgType::ScreenAck, json!({"session_id": SID, "seq": 1}));
        wait(|| lock(&s.data).len() >= 3);
        let third = lock(&s.data)[2].clone();
        // 처리량 어림에 따라 같은 장면이 다른 화질로 다시 압축될 수 있다(크기 비교는 하지 않는다).
        let third_data = codec::unpack(&third).unwrap().data.to_vec();
        assert_eq!(&third_data[..2], &[0xFF, 0xD8]);
        h.0.stop_current("user");
    }

    #[test]
    fn quality_step_is_negotiated_and_defaults_to_balanced() {
        for (req, want) in [
            (None, "balanced"),
            (Some("fast"), "fast"),
            (Some("sharp"), "sharp"),
            (Some("balanced"), "balanced"),
            (Some("???"), "balanced"),
        ] {
            let (h, _b, s) = rig(true, true);
            let mut r = start_req(false);
            if let Some(q) = req {
                r["quality"] = json!(q);
            }
            send(&h, MsgType::ScreenStartRequest, r);
            assert_eq!(lock(&s.ctl)[0].1["quality"], want, "{req:?}");
            assert_eq!(lock(&s.ctl)[0].1["accept"], true);
            h.0.stop_current("user");
        }
    }

    #[test]
    fn input_ack_number_is_reported_on_the_cursor_message() {
        // 조작 묶음을 넣고 나면 커서 메시지에 그 묶음 번호(+1)가 `ia`로 실린다(폰의 '입력 왕복' 어림). 커서가 안 변해도 한 번 온다.
        let (h, s) = cur_rig();
        let mut req = start_req(true);
        req["cursor"] = json!(true);
        send(&h, MsgType::ScreenStartRequest, req);
        wait(|| {
            lock(&s.ctl)
                .iter()
                .any(|(t, _)| *t == MsgType::ScreenCursor)
        });
        send(
            &h,
            MsgType::InputEvent,
            json!({"session_id": SID, "seq": 41, "events": [{"k": "rel", "dx": 1, "dy": 0}]}),
        );
        wait(|| {
            lock(&s.ctl)
                .iter()
                .any(|(t, v)| *t == MsgType::ScreenCursor && v["ia"] == 42)
        });
        h.0.stop_current("user");
    }

    #[test]
    fn ctrl_scroll_keeps_its_mods_with_and_without_a_position() {
        let (h, b, _s) = rig(true, true);
        let mut req = start_req(true);
        req["video"] = json!(false);
        send(&h, MsgType::ScreenStartRequest, req);
        let evs = json!([
            {"k": "scroll", "dy": 1, "mods": ["ctrl"]},
            {"k": "scroll", "dy": -1, "mods": ["ctrl"], "x": 5000, "y": 5000},
        ]);
        send(
            &h,
            MsgType::InputEvent,
            json!({"session_id": SID, "seq": 1, "events": evs}),
        );
        let got = lock(&b.injected).clone();
        assert_eq!(
            got,
            evs.as_array().unwrap().clone(),
            "mods 가 버려지면 안 된다"
        );
        h.0.stop_current("user");
    }

    #[test]
    fn video_less_session_prepares_input_and_injects_absolute_pointer_events() {
        // 회귀: 영상 없는 세션은 open()을 안 불러 좌표계가 비었고, 절대 좌표(ptr·click·scroll)가 조용히 버려졌다.
        // 이제 세션 시작 때 begin_input()이 불리고, ptr 이벤트가 백엔드까지 전달된다.
        let (h, b, _s) = rig(true, true);
        let mut req = start_req(true);
        req["video"] = json!(false);
        assert!(send(&h, MsgType::ScreenStartRequest, req));
        assert_eq!(*lock(&b.began), 1);
        let ev = json!({"k": "ptr", "a": "move", "x": 5000, "y": 5000});
        send(
            &h,
            MsgType::InputEvent,
            json!({"session_id": SID, "seq": 1, "events": [ev]}),
        );
        assert_eq!(lock(&b.injected).len(), 1);
        assert_eq!(lock(&b.injected)[0]["k"], "ptr");
        h.0.stop_current("user");
        // 영상 있는 세션에서는 begin_input을 부르지 않는다(open이 좌표계를 채운다).
        let (h, b, _s) = rig(true, true);
        send(&h, MsgType::ScreenStartRequest, start_req(true));
        assert_eq!(*lock(&b.began), 0);
        h.0.stop_current("user");
    }

    #[test]
    fn input_arriving_while_the_session_ends_is_not_left_pressed() {
        // 회귀: 입력 묶음을 넣는 도중(락 밖) 세션이 끝나 release_all 이 먼저 돌면, 뒤따라 넣은 버튼 누름이 눌린 채 남았다.
        let (h, b, _s) = rig(true, true);
        send(&h, MsgType::ScreenStartRequest, video_less(SID));
        *lock(&b.stop_in_inject) = Some(h.0.clone());
        let evs = json!([
            {"k": "btn", "a": "down", "b": "l"},
            {"k": "btn", "a": "down", "b": "r"},
        ]);
        send(
            &h,
            MsgType::InputEvent,
            json!({"session_id": SID, "seq": 1, "events": evs}),
        );
        assert_eq!(
            lock(&b.injected).len(),
            1,
            "끝난 세션의 나머지 입력은 넣지 않는다"
        );
        assert!(
            lock(&b.released).len() >= 2,
            "끝난 뒤 넣은 입력까지 다시 놓는다: {}",
            lock(&b.released).len()
        );
    }

    #[test]
    fn late_release_does_not_touch_a_new_session() {
        // 입력을 넣는 도중 세션이 끝나고 같은 폰이 새 세션을 열었으면, 옛 입력 스레드의 '한 번 더 놓기'는 하지 않는다.
        let (h, b, _s) = rig(true, true);
        send(&h, MsgType::ScreenStartRequest, video_less(SID));
        *lock(&b.stop_in_inject) = Some(h.0.clone());
        *lock(&b.restart_in_inject) = Some(h.0.clone());
        let evs = json!([{"k": "btn", "a": "down", "b": "l"}]);
        send(
            &h,
            MsgType::InputEvent,
            json!({"session_id": SID, "seq": 1, "events": evs}),
        );
        // 끝낼 때 1번(stop_current)만: 늦은 놓기는 없다.
        assert_eq!(
            lock(&b.released).len(),
            1,
            "새 세션이 있으면 늦은 놓기를 건너뛴다"
        );
        assert!(h.0.view().active);
    }

    #[test]
    fn every_session_end_path_releases_held_input() {
        // 멈춤 요청(폰)·화면 보내기 끄기·기기 끊김·감시 스레드 정리 모두 release_all을 부른다.
        let (h, b, _s) = rig(true, true);
        send(&h, MsgType::ScreenStartRequest, video_less(SID));
        h.0.set_enabled(false);
        assert_eq!(lock(&b.released).len(), 1, "끄기");
        h.0.set_enabled(true);
        send(&h, MsgType::ScreenStartRequest, video_less(SID));
        h.0.device_gone(DEV);
        assert_eq!(lock(&b.released).len(), 2, "기기 끊김");
        send(&h, MsgType::ScreenStartRequest, video_less(SID));
        send(&h, MsgType::ScreenStop, json!({"session_id": SID}));
        assert_eq!(lock(&b.released).len(), 3, "폰의 멈춤");
    }

    #[test]
    fn cursor_message_carries_blocked_only_when_the_backend_reports_it() {
        let (h, s, b) = cur_rig_with_backend();
        let mut req = start_req(true);
        req["cursor"] = json!(true);
        send(&h, MsgType::ScreenStartRequest, req);
        wait(|| {
            lock(&s.ctl)
                .iter()
                .any(|(t, _)| *t == MsgType::ScreenCursor)
        });
        assert!(lock(&s.ctl)
            .iter()
            .filter(|(t, _)| *t == MsgType::ScreenCursor)
            .all(|(_, v)| v.get("blocked").is_none()));
        *lock(&b.blocked) = Some("elevated");
        wait(|| {
            lock(&s.ctl)
                .iter()
                .any(|(t, v)| *t == MsgType::ScreenCursor && v["blocked"] == "elevated")
        });
        h.0.stop_current("user");
    }

    #[test]
    fn cursor_retry_backs_off_after_repeated_failures() {
        assert_eq!(cursor_retry_sleep_ms(0), 3);
        assert_eq!(cursor_retry_sleep_ms(CURSOR_BACKOFF_AFTER - 1), 3);
        assert_eq!(cursor_retry_sleep_ms(CURSOR_BACKOFF_AFTER), 250);
        assert_eq!(cursor_retry_sleep_ms(u32::MAX), 250);
    }

    #[test]
    fn video_less_session_accepts_input_without_capturing() {
        // 핸드폰 마우스: 영상 없이 조작만 받는다(캡처 스레드·빠른 읽기 없음, 영상 장도 없음).
        let (h, b, s) = rig(true, true);
        let mut req = start_req(true);
        req["video"] = json!(false);
        assert!(send(&h, MsgType::ScreenStartRequest, req));
        let (t, a) = lock(&s.ctl)[0].clone();
        assert_eq!(t, MsgType::ScreenStartAccept);
        assert_eq!(a["accept"], true);
        assert_eq!(a["control_granted"], true);
        assert!(lock(&s.fast).is_empty());
        std::thread::sleep(Duration::from_millis(150));
        assert!(lock(&s.data).is_empty());
        let ev = json!({"k": "rel", "dx": 5, "dy": -3});
        send(
            &h,
            MsgType::InputEvent,
            json!({"session_id": SID, "seq": 1, "events": [ev]}),
        );
        assert_eq!(lock(&b.injected).len(), 1);
        h.0.stop_current("user");
        assert!(!h.0.view().active);
    }

    const SID2: &str = "1c7d2f1f-9b4c-4b63-8e1f-4d2a6b8e3c22";

    fn video_less(sid: &str) -> Value {
        json!({"session_id": sid, "control": true, "video": false})
    }

    #[test]
    fn same_phone_restart_takes_over_a_stuck_session_and_releases_buttons() {
        let (h, b, s) = rig(true, true);
        send(&h, MsgType::ScreenStartRequest, video_less(SID));
        send(&h, MsgType::ScreenStartRequest, video_less(SID2));
        let last = lock(&s.ctl).last().unwrap().1.clone();
        assert_eq!(last["session_id"], SID2);
        assert_eq!(last["accept"], true, "같은 폰의 새 요청은 이어받는다");
        assert_eq!(lock(&b.released).len(), 1);
        // 옛 세션 번호의 조작은 무시, 새 세션 번호는 통과.
        let ev = json!({"k": "rel", "dx": 1, "dy": 1});
        send(
            &h,
            MsgType::InputEvent,
            json!({"session_id": SID, "seq": 1, "events": [ev]}),
        );
        assert!(lock(&b.injected).is_empty());
        send(
            &h,
            MsgType::InputEvent,
            json!({"session_id": SID2, "seq": 1, "events": [ev]}),
        );
        assert_eq!(lock(&b.injected).len(), 1);
    }

    #[test]
    fn other_phone_can_start_once_the_old_one_is_disconnected() {
        let (h, _b, s) = rig(true, true);
        send(&h, MsgType::ScreenStartRequest, video_less(SID));
        s.gone.store(true, Ordering::Relaxed);
        let other = "99999999-2222-4333-8444-555555555555";
        let m = msg(MsgType::ScreenStartRequest, video_less(SID2));
        h.on_frame(other, MsgType::ScreenStartRequest, Flags::control(), 2, &m);
        assert_eq!(lock(&s.ctl).last().unwrap().1["accept"], true);
    }

    #[test]
    fn check_link_ends_a_session_whose_phone_is_gone() {
        let (h, b, s) = rig(true, true);
        send(&h, MsgType::ScreenStartRequest, video_less(SID));
        assert!(!h.0.check_link());
        assert!(h.0.view().active);
        s.gone.store(true, Ordering::Relaxed);
        assert!(h.0.check_link());
        assert!(!h.0.view().active);
        assert_eq!(lock(&b.released).len(), 1);
    }

    #[test]
    fn late_move_batches_are_dropped_but_button_up_is_kept() {
        let (h, b, _s) = rig(true, true);
        send(&h, MsgType::ScreenStartRequest, video_less(SID));
        let mv = json!({"k": "rel", "dx": 9, "dy": 9});
        let up = json!({"k": "btn", "b": "l", "a": "up"});
        send(
            &h,
            MsgType::InputEvent,
            json!({"session_id": SID, "seq": 1, "ts": 1000, "events": [mv]}),
        );
        assert_eq!(lock(&b.injected).len(), 1);
        std::thread::sleep(Duration::from_millis(220));
        // 폰은 220ms 전 시각(ts 1000)으로 보냈는데 이제야 도착한 것처럼: ts를 그대로 두고 늦게 보낸다.
        send(
            &h,
            MsgType::InputEvent,
            json!({"session_id": SID, "seq": 2, "ts": 1001, "events": [mv, up]}),
        );
        let inj = lock(&b.injected).clone();
        assert_eq!(inj.len(), 2, "늦은 이동은 버리고 떼기만 넣는다: {inj:?}");
        assert_eq!(inj[1]["k"], "btn");
    }

    /// 마우스를 쓰는 중에 와이파이가 멈췄다 풀리면, 같이 밀려온 지휘봉의 옛 자리로 커서가 튀면 안 된다.
    #[test]
    fn a_late_batch_with_mouse_moves_still_blocks_the_old_wand_position() {
        let (h, b, _s) = rig(true, true);
        send(&h, MsgType::ScreenStartRequest, video_less(SID));
        let mv = json!({"k": "rel", "dx": 9, "dy": 9});
        let wand = json!({"k": "ptr", "a": "move", "x": 1, "y": 1});
        for (seq, evs) in [(1, json!([mv])), (2, json!([mv, wand]))] {
            send(
                &h,
                MsgType::InputEvent,
                json!({"session_id": SID, "seq": seq, "ts": 1000 + seq, "events": evs}),
            );
            std::thread::sleep(ABS_YIELD + Duration::from_millis(50));
        }
        let inj = lock(&b.injected).clone();
        assert!(inj.iter().all(|e| e["k"] == "rel"), "{inj:?}");
    }

    #[test]
    fn batch_rel_events_are_merged_and_clamped() {
        let (h, b, _s) = rig(true, true);
        send(&h, MsgType::ScreenStartRequest, video_less(SID));
        let evs: Vec<Value> = (0..10)
            .map(|_| json!({"k": "rel", "dx": 1000, "dy": 0}))
            .collect();
        send(
            &h,
            MsgType::InputEvent,
            json!({"session_id": SID, "seq": 1, "events": evs}),
        );
        let inj = lock(&b.injected).clone();
        assert_eq!(inj.len(), 1);
        assert_eq!(inj[0]["dx"], input_gate::MAX_REL_BATCH);
    }

    #[test]
    fn busy_disabled_unsupported_codec_and_no_capture_are_rejected_with_reasons() {
        let (h, _b, s) = rig(true, true);
        send(&h, MsgType::ScreenStartRequest, start_req(false));
        let sid2 = "1c7d2f1f-9b4c-4b63-8e1f-4d2a6b8e3c22";
        // 다른 폰이 요청하면 사용 중(같은 폰이 다시 요청하면 이어받는다: 아래 시험).
        let m2 = msg(
            MsgType::ScreenStartRequest,
            json!({"session_id": sid2, "codecs": ["mjpeg"]}),
        );
        h.on_frame(
            "99999999-2222-4333-8444-555555555555",
            MsgType::ScreenStartRequest,
            Flags::control(),
            2,
            &m2,
        );
        let rej = lock(&s.ctl)
            .iter()
            .find(|(_, v)| v["session_id"] == sid2)
            .unwrap()
            .1
            .clone();
        assert_eq!(
            (rej["accept"].clone(), rej["reason"].clone()),
            (json!(false), json!("busy"))
        );
        h.0.stop_current("user");
        send(
            &h,
            MsgType::ScreenStartRequest,
            json!({"session_id": sid2, "codecs": ["h264"]}),
        );
        assert_eq!(lock(&s.ctl).last().unwrap().1["reason"], "unsupported");
        h.0.set_enabled(false);
        send(&h, MsgType::ScreenStartRequest, start_req(true));
        assert_eq!(lock(&s.ctl).last().unwrap().1["reason"], "disabled");
        let (h2, _b2, s2) = rig(true, false);
        send(&h2, MsgType::ScreenStartRequest, start_req(true));
        assert_eq!(lock(&s2.ctl)[0].1["reason"], "unsupported");
    }

    #[test]
    fn input_is_applied_only_when_control_is_granted_and_rate_limited() {
        let (h, b, _s) = rig(true, true);
        send(&h, MsgType::ScreenStartRequest, start_req(true));
        let ev = json!({"k": "click", "x": 5000, "y": 5000});
        send(
            &h,
            MsgType::InputEvent,
            json!({"session_id": SID, "seq": 1, "events": [ev, ev]}),
        );
        assert_eq!(lock(&b.injected).len(), 2);
        // 다른 세션 번호는 무시
        send(
            &h,
            MsgType::InputEvent,
            json!({"session_id": "1c7d2f1f-9b4c-4b63-8e1f-4d2a6b8e3c22", "seq": 2, "events": [ev]}),
        );
        assert_eq!(lock(&b.injected).len(), 2);
        // 한 번에 32개까지만
        let many: Vec<Value> = (0..50).map(|_| ev.clone()).collect();
        send(
            &h,
            MsgType::InputEvent,
            json!({"session_id": SID, "seq": 3, "events": many}),
        );
        assert_eq!(lock(&b.injected).len(), 2 + 32);
        // 초당 240개 상한
        for i in 0..10 {
            let batch: Vec<Value> = (0..32).map(|_| ev.clone()).collect();
            send(
                &h,
                MsgType::InputEvent,
                json!({"session_id": SID, "seq": 10 + i, "events": batch}),
            );
        }
        assert_eq!(lock(&b.injected).len(), 240);
        h.0.stop_current("user");
        // 조작을 요청하지 않은 세션
        let (h2, b2, _) = rig(true, true);
        send(&h2, MsgType::ScreenStartRequest, start_req(false));
        send(
            &h2,
            MsgType::InputEvent,
            json!({"session_id": SID, "seq": 1, "events": [ev]}),
        );
        assert!(lock(&b2.injected).is_empty());
        // 입력을 넣을 수 없는 백엔드: control_granted=false
        let (h3, b3, s3) = rig(false, true);
        send(&h3, MsgType::ScreenStartRequest, start_req(true));
        assert_eq!(lock(&s3.ctl)[0].1["control_granted"], false);
        send(
            &h3,
            MsgType::InputEvent,
            json!({"session_id": SID, "seq": 1, "events": [ev]}),
        );
        assert!(lock(&b3.injected).is_empty());
    }

    #[test]
    fn input_from_another_device_is_refused_but_case_differences_are_fine() {
        let (h, b, _s) = rig(true, true);
        send(&h, MsgType::ScreenStartRequest, start_req(true));
        let ev = json!({"k": "click", "x": 5, "y": 5});
        let body = json!({"session_id": SID, "seq": 1, "events": [ev]});
        let other = "99999999-2222-4333-8444-555555555555";
        let m = msg(MsgType::InputEvent, body.clone());
        h.on_frame(other, MsgType::InputEvent, Flags::control(), 1, &m);
        assert!(lock(&b.injected).is_empty(), "다른 기기의 입력은 거절");
        let up = DEV.to_uppercase();
        h.on_frame(&up, MsgType::InputEvent, Flags::control(), 2, &m);
        assert_eq!(
            lock(&b.injected).len(),
            1,
            "대소문자만 다른 같은 기기는 허용"
        );
    }

    #[test]
    fn a_stale_session_thread_cannot_end_the_new_session_of_the_same_device() {
        let (h, _b, _s) = rig(true, true);
        send(&h, MsgType::ScreenStartRequest, start_req(false));
        let old_id = uuid_to_bytes(SID).unwrap();
        // 같은 기기가 새 세션(다른 번호)으로 이어받는다
        let new_sid = "1c7d2f1f-9b4c-4b63-8e1f-4d2a6b8e3c22";
        let mut req = start_req(false);
        req["session_id"] = json!(new_sid);
        send(&h, MsgType::ScreenStartRequest, req);
        assert!(h.0.view().active);
        // 옛 세션 스레드가 뒤늦게 연결 실패를 만났다
        h.0.session_gone(DEV, &old_id);
        assert!(h.0.view().active, "새 세션은 살아 있어야 한다");
        h.0.session_gone(DEV, &uuid_to_bytes(new_sid).unwrap());
        assert!(!h.0.view().active);
    }

    #[test]
    fn remote_stop_and_a_broken_link_end_the_session() {
        let (h, _b, s) = rig(true, true);
        send(&h, MsgType::ScreenStartRequest, start_req(false));
        assert!(send(
            &h,
            MsgType::ScreenStop,
            json!({"session_id": SID, "reason": "user"})
        ));
        assert!(!h.0.view().active);
        send(&h, MsgType::ScreenStartRequest, start_req(false));
        wait(|| !lock(&s.data).is_empty());
        s.fail_data.store(true, Ordering::Relaxed);
        wait(|| !h.0.view().active);
    }

    #[test]
    fn features_follow_the_enabled_switch_and_inject_support() {
        let (h, _, _) = rig(true, true);
        assert_eq!(
            h.features(),
            vec!["screen_view", "remote_control", "screen_ack"]
        );
        h.0.set_enabled(false);
        assert!(h.features().is_empty());
        let (h2, _, _) = rig(false, true);
        assert_eq!(h2.features(), vec!["screen_view", "screen_ack"]);
    }

    /// 커서를 보낼 수 있는 가짜 백엔드(규격 2.40).
    struct SmallGrab;
    impl Grabber for SmallGrab {
        fn size(&self) -> (u32, u32) {
            (320, 180)
        }
        fn grab(&mut self) -> Option<Vec<u8>> {
            Some(vec![60u8; 320 * 180 * 4])
        }
    }
    struct CurBackend(Arc<FakeBackend>);
    impl Backend for CurBackend {
        fn open(&self) -> Result<(Box<dyn Grabber>, u32), String> {
            Ok((Box::new(SmallGrab), 1))
        }
        fn inject(&self, ev: &Value) {
            self.0.inject(ev)
        }
        fn can_inject(&self) -> bool {
            true
        }
        fn input_blocked(&self) -> Option<&'static str> {
            self.0.input_blocked()
        }
        fn cursor(&self) -> Option<CursorSample> {
            let t = screen_perf::now_us() / 20_000; // 20ms마다 움직인다
            Some(CursorSample {
                x: (t % 60_000) as u16,
                y: 100,
                shape: 1,
                visible: true,
            })
        }
    }

    fn cur_rig() -> (ScreenSourceHandler, Arc<FakeSink>) {
        let (h, s, _b) = cur_rig_with_backend();
        (h, s)
    }

    fn cur_rig_with_backend() -> (ScreenSourceHandler, Arc<FakeSink>, Arc<FakeBackend>) {
        let b = Arc::new(FakeBackend {
            grabs: Arc::new(Mutex::new(0)),
            injected: Mutex::new(vec![]),
            inject_ok: true,
            open_ok: true,
            stop_in_inject: Mutex::new(None),
            restart_in_inject: Mutex::new(None),
            released: Mutex::new(vec![]),
            began: Mutex::new(0),
            blocked: Mutex::new(None),
        });
        let s = Arc::new(FakeSink::default());
        (
            ScreenSourceHandler(ScreenSourceService::new(
                Arc::new(CurBackend(b.clone())),
                s.clone(),
                true,
            )),
            s,
            b,
        )
    }

    #[test]
    fn cursor_and_timing_are_sent_only_when_negotiated() {
        let (h, s) = cur_rig();
        assert!(h.features().contains(&"screen_cursor".to_string()));
        let mut req = start_req(false);
        req["cursor"] = json!(true);
        req["perf"] = json!(true);
        send(&h, MsgType::ScreenStartRequest, req);
        let (_, a) = lock(&s.ctl)[0].clone();
        assert_eq!(
            (a["cursor"].as_bool(), a["perf"].as_bool()),
            (Some(true), Some(true))
        );
        assert!(a["capture"].is_string());
        wait(|| {
            let c = lock(&s.ctl);
            c.iter()
                .filter(|(t, _)| *t == MsgType::ScreenCursor)
                .count()
                >= 3
                && c.iter().any(|(t, _)| *t == MsgType::ScreenFrameTiming)
        });
        let c = lock(&s.ctl).clone();
        let cur = c.iter().find(|(t, _)| *t == MsgType::ScreenCursor).unwrap();
        assert_eq!(cur.1["session_id"], SID);
        assert_eq!(cur.1["sh"], 1);
        let tm = c
            .iter()
            .find(|(t, _)| *t == MsgType::ScreenFrameTiming)
            .unwrap();
        assert!(tm.1["bytes"].as_u64().unwrap() > 100);
        assert!(tm.1["enc_us"].is_u64() && tm.1["cap_us"].is_u64());
        drop(c);
        h.0.stop_current("user");
    }

    /// 몇 장 뒤 화면이 돌아가 장의 크기가 바뀌는 캡처기.
    struct TurningGrab(Arc<AtomicU64>);
    impl Grabber for TurningGrab {
        fn size(&self) -> (u32, u32) {
            if self.0.load(Ordering::SeqCst) < 5 {
                (320, 180)
            } else {
                (180, 400)
            }
        }
        fn grab(&mut self) -> Option<Vec<u8>> {
            let n = self.0.fetch_add(1, Ordering::SeqCst) as u8;
            let (w, h) = self.size();
            Some(vec![n.wrapping_mul(9); (w * h * 4) as usize])
        }
    }
    struct TurningBackend(Arc<AtomicU64>);
    impl Backend for TurningBackend {
        fn open(&self) -> Result<(Box<dyn Grabber>, u32), String> {
            Ok((Box::new(TurningGrab(self.0.clone())), 1))
        }
        fn inject(&self, _ev: &Value) {}
        fn can_inject(&self) -> bool {
            true
        }
    }

    #[test]
    fn a_monitor_that_turns_mid_session_keeps_streaming() {
        let n = Arc::new(AtomicU64::new(0));
        let s = Arc::new(FakeSink::default());
        let h = ScreenSourceHandler(ScreenSourceService::new(
            Arc::new(TurningBackend(n.clone())),
            s.clone(),
            true,
        ));
        send(&h, MsgType::ScreenStartRequest, start_req(false));
        wait(|| n.load(Ordering::SeqCst) >= 8);
        let sent = lock(&s.data).len();
        wait(|| lock(&s.data).len() >= sent + 3);
        h.0.stop_current("user");
    }

    /// 화면을 열기 전에는 커서 표본이 없고, 연 뒤에도 처음 몇 번은 못 읽는 백엔드(`able` 이면 할 줄은 안다).
    struct LateCursor {
        inner: CurBackend,
        opened: AtomicBool,
        misses: AtomicU64,
        able: bool,
    }
    impl Backend for LateCursor {
        fn open(&self) -> Result<(Box<dyn Grabber>, u32), String> {
            self.opened.store(true, Ordering::SeqCst);
            Ok((Box::new(SmallGrab), 1))
        }
        fn inject(&self, _ev: &Value) {}
        fn can_inject(&self) -> bool {
            true
        }
        fn has_cursor(&self) -> bool {
            self.able
        }
        fn cursor(&self) -> Option<CursorSample> {
            let ready = self.able
                && self.opened.load(Ordering::SeqCst)
                && self.misses.fetch_add(1, Ordering::SeqCst) >= 5;
            ready.then(|| self.inner.cursor()).flatten()
        }
    }

    #[test]
    fn cursor_is_accepted_even_when_no_sample_exists_before_open() {
        for able in [true, false] {
            let (_, _, b) = cur_rig_with_backend();
            let s = Arc::new(FakeSink::default());
            let h = ScreenSourceHandler(ScreenSourceService::new(
                Arc::new(LateCursor {
                    inner: CurBackend(b),
                    opened: AtomicBool::new(false),
                    misses: AtomicU64::new(0),
                    able,
                }),
                s.clone(),
                true,
            ));
            assert_eq!(h.features().contains(&"screen_cursor".to_string()), able);
            let mut req = start_req(false);
            req["cursor"] = json!(true);
            send(&h, MsgType::ScreenStartRequest, req);
            assert_eq!(lock(&s.ctl)[0].1["cursor"], able);
            if able {
                wait(|| {
                    lock(&s.ctl)
                        .iter()
                        .any(|(t, _)| *t == MsgType::ScreenCursor)
                });
            }
            h.0.stop_current("user");
        }
    }

    /// 바탕화면만 있을 때처럼 첫 장 뒤로는 계속 '안 바뀜'만 돌려주는 캡처기(DXGI 는 포인터만 움직인 프레임을 이렇게 알린다).
    struct FrozenGrab(bool);
    impl Grabber for FrozenGrab {
        fn size(&self) -> (u32, u32) {
            (320, 180)
        }
        fn grab(&mut self) -> Option<Vec<u8>> {
            Some(vec![60u8; 320 * 180 * 4])
        }
        fn grab_changed(&mut self, _t: u32) -> GrabResult {
            if std::mem::replace(&mut self.0, true) {
                std::thread::sleep(Duration::from_millis(5));
                GrabResult::Unchanged
            } else {
                GrabResult::New(vec![60u8; 320 * 180 * 4])
            }
        }
        fn event_driven(&self) -> bool {
            true
        }
    }
    struct FrozenBackend(CurBackend);
    impl Backend for FrozenBackend {
        fn open(&self) -> Result<(Box<dyn Grabber>, u32), String> {
            Ok((Box::new(FrozenGrab(false)), 1))
        }
        fn inject(&self, ev: &Value) {
            self.0.inject(ev)
        }
        fn can_inject(&self) -> bool {
            true
        }
        fn cursor(&self) -> Option<CursorSample> {
            self.0.cursor()
        }
    }

    /// 재발 방지(실기기 보고 "창을 닫으면 마우스가 고정"): 영상이 멎어도(그림이 안 바뀜) 커서 메시지는 영상과 상관없이 계속 가야 한다.
    #[test]
    fn cursor_keeps_flowing_while_video_is_frozen() {
        let b = Arc::new(FakeBackend {
            grabs: Arc::new(Mutex::new(0)),
            injected: Mutex::new(vec![]),
            inject_ok: true,
            open_ok: true,
            stop_in_inject: Mutex::new(None),
            restart_in_inject: Mutex::new(None),
            released: Mutex::new(vec![]),
            began: Mutex::new(0),
            blocked: Mutex::new(None),
        });
        let s = Arc::new(FakeSink::default());
        let h = ScreenSourceHandler(ScreenSourceService::new(
            Arc::new(FrozenBackend(CurBackend(b))),
            s.clone(),
            true,
        ));
        let mut req = start_req(false);
        req["cursor"] = json!(true);
        send(&h, MsgType::ScreenStartRequest, req);
        let count = || {
            lock(&s.ctl)
                .iter()
                .filter(|(t, _)| *t == MsgType::ScreenCursor)
                .count()
        };
        wait(|| count() >= 3 && !lock(&s.data).is_empty());
        std::thread::sleep(Duration::from_millis(300)); // 영상이 멎을 시간
        let (c0, d0) = (count(), lock(&s.data).len());
        wait(|| count() >= c0 + 5);
        assert!(
            lock(&s.data).len() <= d0 + 2,
            "영상은 멎어 있어야 이 시험이 뜻이 있다"
        );
        h.0.stop_current("user");
    }

    /// 커서가 안 움직이는(멈춘) 가짜 백엔드와, 밖에서 위치를 바꿀 수 있는 가짜 백엔드.
    struct PosBackend {
        inner: CurBackend,
        pos: Arc<AtomicU64>,
    }
    impl Backend for PosBackend {
        fn open(&self) -> Result<(Box<dyn Grabber>, u32), String> {
            Ok((Box::new(FrozenGrab(false)), 1))
        }
        fn inject(&self, ev: &Value) {
            self.inner.inject(ev)
        }
        fn can_inject(&self) -> bool {
            true
        }
        fn cursor(&self) -> Option<CursorSample> {
            Some(CursorSample {
                x: self.pos.load(Ordering::Relaxed) as u16,
                y: 7,
                shape: 0,
                visible: true,
            })
        }
    }
    fn pos_rig() -> (ScreenSourceHandler, Arc<FakeSink>, Arc<AtomicU64>) {
        let b = Arc::new(FakeBackend {
            grabs: Arc::new(Mutex::new(0)),
            injected: Mutex::new(vec![]),
            inject_ok: true,
            open_ok: true,
            stop_in_inject: Mutex::new(None),
            restart_in_inject: Mutex::new(None),
            released: Mutex::new(vec![]),
            began: Mutex::new(0),
            blocked: Mutex::new(None),
        });
        let s = Arc::new(FakeSink::default());
        let pos = Arc::new(AtomicU64::new(100));
        let be = PosBackend {
            inner: CurBackend(b),
            pos: pos.clone(),
        };
        (
            ScreenSourceHandler(ScreenSourceService::new(Arc::new(be), s.clone(), true)),
            s,
            pos,
        )
    }
    fn cursor_xs(s: &FakeSink) -> Vec<u64> {
        lock(&s.ctl)
            .iter()
            .filter(|(t, _)| *t == MsgType::ScreenCursor)
            .filter_map(|(_, v)| v["x"].as_u64())
            .collect()
    }

    /// 재현(실기기 "폰의 노트북 커서가 원래 자리에 고정"): 연결이 순간 끊겨 커서 메시지 보내기가 한 번 실패해도
    /// 커서 스레드가 죽지 않고, 연결이 돌아오면 멈춘 영상 위에서도 최신 위치를 다시 보내야 한다.
    #[test]
    fn cursor_loop_survives_a_failed_send_and_resumes_with_the_latest_position() {
        let (h, s, pos) = pos_rig();
        let mut req = start_req(false);
        req["cursor"] = json!(true);
        send(&h, MsgType::ScreenStartRequest, req);
        wait(|| !cursor_xs(&s).is_empty());
        // 연결이 끊긴 동안 커서가 움직인다.
        s.fail_ctl.store(true, Ordering::Relaxed);
        std::thread::sleep(Duration::from_millis(100));
        pos.store(4000, Ordering::Relaxed);
        std::thread::sleep(Duration::from_millis(300));
        s.fail_ctl.store(false, Ordering::Relaxed);
        wait(|| cursor_xs(&s).last() == Some(&4000));
        // 그 뒤로도 계속 움직임이 전해진다.
        pos.store(9000, Ordering::Relaxed);
        wait(|| cursor_xs(&s).last() == Some(&9000));
        h.0.stop_current("user");
    }

    /// 방어: 커서가 안 움직여도 짧은 간격(250ms)마다 최신 위치를 하트비트로 보낸다(한 번 어긋나도 곧 복구).
    #[test]
    fn cursor_heartbeat_repeats_even_when_the_cursor_is_still() {
        let (h, s, _pos) = pos_rig();
        let mut req = start_req(false);
        req["cursor"] = json!(true);
        send(&h, MsgType::ScreenStartRequest, req);
        let t0 = Instant::now();
        wait(|| cursor_xs(&s).len() >= 4);
        assert!(
            t0.elapsed() < Duration::from_millis(2_500),
            "하트비트가 너무 느리다: {:?}",
            t0.elapsed()
        );
        h.0.stop_current("user");
    }

    /// 방어: 폰의 시계 핑(커서 재요청)을 받으면 안 움직였어도 현재 위치를 한 번 바로 보낸다.
    #[test]
    fn clock_ping_forces_a_fresh_cursor_sample() {
        let (h, s, _pos) = pos_rig();
        let mut req = start_req(false);
        req["cursor"] = json!(true);
        send(&h, MsgType::ScreenStartRequest, req);
        wait(|| !cursor_xs(&s).is_empty());
        std::thread::sleep(Duration::from_millis(60)); // 첫 표본 직후의 조용한 구간(하트비트 전)
        let before = cursor_xs(&s).len();
        send(
            &h,
            MsgType::ScreenClockPing,
            json!({"session_id": SID, "c0": 1}),
        );
        wait(|| cursor_xs(&s).len() > before);
        h.0.stop_current("user");
    }

    #[test]
    fn no_cursor_without_request_or_backend_support() {
        let (h, s) = cur_rig();
        send(&h, MsgType::ScreenStartRequest, start_req(false)); // cursor 요청 없음
        let (_, a) = lock(&s.ctl)[0].clone();
        assert_eq!(a["cursor"], false);
        std::thread::sleep(Duration::from_millis(150));
        assert!(!lock(&s.ctl)
            .iter()
            .any(|(t, _)| *t == MsgType::ScreenCursor));
        h.0.stop_current("user");
        // 커서를 못 읽는 백엔드는 요청해도 켜지 않고 기능도 알리지 않는다
        let (h2, _b, s2) = rig(true, true);
        assert!(!h2.features().contains(&"screen_cursor".to_string()));
        let mut req = start_req(false);
        req["cursor"] = json!(true);
        send(&h2, MsgType::ScreenStartRequest, req);
        assert_eq!(lock(&s2.ctl)[0].1["cursor"], false);
        h2.0.stop_current("user");
    }

    #[test]
    fn clock_ping_is_answered_with_both_timestamps_only_for_the_session() {
        let (h, _b, s) = rig(true, true);
        send(&h, MsgType::ScreenStartRequest, start_req(false));
        send(
            &h,
            MsgType::ScreenClockPing,
            json!({"session_id": SID, "c0": 12345}),
        );
        send(
            &h,
            MsgType::ScreenClockPing,
            json!({"session_id": "ffffffff-2222-4333-8444-555555555555", "c0": 9}),
        );
        let c = lock(&s.ctl).clone();
        let pongs: Vec<_> = c
            .iter()
            .filter(|(t, _)| *t == MsgType::ScreenClockPong)
            .collect();
        assert_eq!(pongs.len(), 1);
        let p = &pongs[0].1;
        assert_eq!(p["c0"], 12345);
        assert!(p["s2"].as_u64().unwrap() >= p["s1"].as_u64().unwrap());
        drop(c);
        h.0.stop_current("user");
    }

    /// 화면이 안 바뀌는 캡처기(바탕화면만 보이는 정지 화면): 첫 장 뒤로 계속 `Unchanged`(DXGI의 시간 초과와 같다).
    struct StaticGrab {
        first: bool,
        send_first: bool,
    }
    impl Grabber for StaticGrab {
        fn size(&self) -> (u32, u32) {
            (1920, 1080)
        }
        fn grab(&mut self) -> Option<Vec<u8>> {
            Some(vec![60u8; 1920 * 1080 * 4])
        }
        fn grab_changed(&mut self, timeout_ms: u32) -> GrabResult {
            if self.first && self.send_first {
                self.first = false;
                return GrabResult::New(vec![60u8; 1920 * 1080 * 4]);
            }
            self.first = false;
            std::thread::sleep(Duration::from_millis(u64::from(timeout_ms.min(20))));
            GrabResult::Unchanged
        }
        fn event_driven(&self) -> bool {
            true
        }
        fn kind(&self) -> &'static str {
            "dxgi"
        }
    }
    struct StaticBackend {
        send_first: bool,
        injected: Mutex<Vec<Value>>,
    }
    impl Backend for StaticBackend {
        fn open(&self) -> Result<(Box<dyn Grabber>, u32), String> {
            Ok((
                Box::new(StaticGrab {
                    first: true,
                    send_first: self.send_first,
                }),
                1,
            ))
        }
        fn inject(&self, ev: &Value) {
            lock(&self.injected).push(ev.clone());
        }
        fn can_inject(&self) -> bool {
            true
        }
    }

    #[test]
    fn a_static_desktop_keeps_sending_frames_every_second_and_input_still_works() {
        let b = Arc::new(StaticBackend {
            send_first: true,
            injected: Mutex::new(vec![]),
        });
        let s = Arc::new(FakeSink::default());
        let h = ScreenSourceHandler(ScreenSourceService::new(b.clone(), s.clone(), true));
        assert!(send(&h, MsgType::ScreenStartRequest, start_req(true)));
        // 바뀐 게 없어도 첫 장 뒤 1초마다 같은 화면을 다시 보낸다(폰 화면이 '멈춘 빈 화면'으로 남지 않게). 느린 CI를 위해 넉넉히 기다린다.
        wait(|| lock(&s.data).len() >= 2);
        // 영상이 정지 상태여도 조작은 그대로 들어간다
        assert!(send(
            &h,
            MsgType::InputEvent,
            json!({"session_id": SID, "events": [{"k":"click","x":5000,"y":5000,"b":"l"}]})
        ));
        wait(|| !lock(&b.injected).is_empty());
        h.0.stop_current("user");
    }

    /// JPEG의 (너비, 높이)를 SOF 표지에서 읽는다(시험용).
    fn jpeg_dims(j: &[u8]) -> Option<(u32, u32)> {
        let mut i = 2;
        while i + 9 < j.len() {
            if j[i] != 0xFF {
                i += 1;
                continue;
            }
            let m = j[i + 1];
            if (0xC0..=0xC3).contains(&m) {
                let h = u32::from(j[i + 5]) << 8 | u32::from(j[i + 6]);
                let w = u32::from(j[i + 7]) << 8 | u32::from(j[i + 8]);
                return Some((w, h));
            }
            i += 2 + (usize::from(j[i + 2]) << 8 | usize::from(j[i + 3]));
        }
        None
    }

    #[test]
    fn capture_that_never_reports_a_frame_still_gets_a_first_frame_via_direct_grab() {
        // 정지 데스크톱에서 캡처가 계속 `Unchanged`여도(첫 장 없음) 직접 한 장 찍어 폰 화면이 까만 채로 남지 않는다.
        let b = Arc::new(StaticBackend {
            send_first: false,
            injected: Mutex::new(vec![]),
        });
        let s = Arc::new(FakeSink::default());
        let h = ScreenSourceHandler(ScreenSourceService::new(b, s.clone(), true));
        assert!(send(&h, MsgType::ScreenStartRequest, start_req(false)));
        wait(|| !lock(&s.data).is_empty());
        h.0.stop_current("user");
    }

    #[test]
    fn first_frames_keep_full_resolution() {
        let b = Arc::new(StaticBackend {
            send_first: true,
            injected: Mutex::new(vec![]),
        });
        let s = Arc::new(FakeSink::default());
        let h = ScreenSourceHandler(ScreenSourceService::new(b, s.clone(), true));
        let mut req = start_req(false);
        req["max_width"] = json!(1920);
        req["max_height"] = json!(1080);
        assert!(send(&h, MsgType::ScreenStartRequest, req));
        wait(|| lock(&s.data).len() >= 2);
        let d = lock(&s.data).clone();
        let first = codec::unpack(&d[0]).unwrap();
        let second = codec::unpack(&d[1]).unwrap();
        assert_eq!(
            jpeg_dims(first.data),
            Some((1920, 1080)),
            "첫 장부터 줄이지 않는다"
        );
        assert_eq!(jpeg_dims(second.data), Some((1920, 1080)));
        // (시간 상한은 걸지 않는다: 디버그 빌드의 1080p 4:4:4 압축은 수 초까지 걸린다. 시작 구간의 40ms 멎음 규칙은 `screen_quality` 시험이 맡는다.)
        h.0.stop_current("user");
    }

    #[test]
    fn input_does_not_depend_on_the_capture_ever_producing_a_frame() {
        // 캡처가 한 장도 못 줘도(계속 `Unchanged`) 조작 세션은 열려 있고 입력은 주입된다.
        let b = Arc::new(StaticBackend {
            send_first: false,
            injected: Mutex::new(vec![]),
        });
        let s = Arc::new(FakeSink::default());
        let h = ScreenSourceHandler(ScreenSourceService::new(b.clone(), s.clone(), true));
        assert!(send(&h, MsgType::ScreenStartRequest, start_req(true)));
        assert_eq!(lock(&s.ctl)[0].1["accept"], true);
        assert_eq!(lock(&s.ctl)[0].1["control_granted"], true);
        for _ in 0..3 {
            send(
                &h,
                MsgType::InputEvent,
                json!({"session_id": SID, "events": [{"k":"btn","a":"click","b":"l"}]}),
            );
        }
        wait(|| lock(&b.injected).len() >= 3);
        assert!(h.0.view().active);
        h.0.stop_current("user");
    }

    /// '창을 전부 내린 화면': 첫 장 뒤로는 캡처가 계속 `Unchanged`. 커서는 조작에 따라 움직인다.
    struct StillScreen {
        injected: Mutex<Vec<Value>>,
        released: Mutex<u32>,
    }
    struct StillGrab(bool);
    impl Grabber for StillGrab {
        fn size(&self) -> (u32, u32) {
            (64, 36)
        }
        fn grab(&mut self) -> Option<Vec<u8>> {
            Some(vec![90u8; 64 * 36 * 4])
        }
        fn grab_changed(&mut self, timeout_ms: u32) -> GrabResult {
            if !self.0 {
                self.0 = true;
                return self.grab().map_or(GrabResult::Failed, GrabResult::New);
            }
            std::thread::sleep(Duration::from_millis(u64::from(timeout_ms)));
            GrabResult::Unchanged
        }
        fn event_driven(&self) -> bool {
            true
        }
        fn kind(&self) -> &'static str {
            "dxgi"
        }
    }
    impl Backend for StillScreen {
        fn open(&self) -> Result<(Box<dyn Grabber>, u32), String> {
            Ok((Box::new(StillGrab(false)), 1))
        }
        fn inject(&self, ev: &Value) {
            lock(&self.injected).push(ev.clone());
        }
        fn can_inject(&self) -> bool {
            true
        }
        fn release_all(&self) {
            *lock(&self.released) += 1;
        }
        fn cursor(&self) -> Option<CursorSample> {
            Some(CursorSample {
                x: lock(&self.injected).len() as u16 * 100,
                y: 0,
                shape: 0,
                visible: true,
            })
        }
    }

    #[test]
    fn still_screen_keeps_input_cursor_and_frames_going() {
        let b = Arc::new(StillScreen {
            injected: Mutex::new(vec![]),
            released: Mutex::new(0),
        });
        let s = Arc::new(FakeSink::default());
        let h = ScreenSourceHandler(ScreenSourceService::new(b.clone(), s.clone(), true));
        let mut req = start_req(true);
        req["cursor"] = json!(true);
        req["screen_ack"] = json!(true);
        assert!(send(&h, MsgType::ScreenStartRequest, req));
        wait(|| !lock(&s.data).is_empty());
        let xs = || {
            lock(&s.ctl)
                .iter()
                .filter(|(t, _)| *t == MsgType::ScreenCursor)
                .filter_map(|(_, v)| v["x"].as_u64())
                .max()
                .unwrap_or(0)
        };
        // 수신확인을 돌려주며 2.5초 넘게: 조작은 바로 들어가고, 커서 소식과 화면(유지 장)이 계속 간다.
        let t0 = Instant::now();
        let mut n = 0u64;
        let mut acked = 0usize;
        while t0.elapsed() < Duration::from_millis(2_600) {
            n += 1;
            send(
                &h,
                MsgType::InputEvent,
                json!({"session_id": SID, "seq": n, "events": [{"k":"rel","dx":1,"dy":0}]}),
            );
            assert_eq!(
                lock(&b.injected).len() as u64,
                n,
                "조작은 화면과 상관없이 바로"
            );
            wait(|| xs() >= n * 100);
            let sent = lock(&s.data).len();
            while acked < sent {
                let seq = codec::unpack(&lock(&s.data)[acked]).unwrap().seq;
                send(
                    &h,
                    MsgType::ScreenAck,
                    json!({"session_id": SID, "seq": seq}),
                );
                acked += 1;
            }
            std::thread::sleep(Duration::from_millis(100));
        }
        let early = lock(&s.data).len();
        wait(|| lock(&s.data).len() > early);
        let line = h.0.diag_line();
        assert!(line.contains("화면 읽기(dxgi) 새 장 1"), "{line}");
        assert!(line.contains(&format!("넣음 {n}")), "{line}");
        assert!(line.contains("(64×36, H.264 압축 -)"), "{line}");
        h.0.stop_current("user");
        assert!(*lock(&b.released) >= 1, "끝나면 눌린 것을 놓는다");
        assert!(h.0.diag_line().contains("세션 꺼짐"));
    }

    #[test]
    fn silent_phone_releases_held_input_but_keeps_the_session() {
        let b = Arc::new(StillScreen {
            injected: Mutex::new(vec![]),
            released: Mutex::new(0),
        });
        let s = Arc::new(FakeSink::default());
        let h = ScreenSourceHandler(ScreenSourceService::new(b.clone(), s, true));
        let mut req = start_req(true);
        req["cursor"] = json!(true);
        assert!(send(&h, MsgType::ScreenStartRequest, req));
        h.0.release_if_silent(Instant::now());
        assert_eq!(*lock(&b.released), 0);
        h.0.release_if_silent(Instant::now() + SILENT_RELEASE);
        assert_eq!(*lock(&b.released), 1);
        assert!(h.0.view().active);
        h.0.stop_current("user");
    }

    #[test]
    fn cursor_never_goes_back_while_relative_moves_are_in_use() {
        // 보고: '귀소본능처럼 마지막 위치로 돌아감'. 상대 이동 사이에 다른 출처(지휘봉 등)의 옛 절대 좌표가 섞여도 되돌아가지 않는다.
        let b = Arc::new(StillScreen {
            injected: Mutex::new(vec![]),
            released: Mutex::new(0),
        });
        let s = Arc::new(FakeSink::default());
        for video in [true, false] {
            lock(&b.injected).clear();
            let h = ScreenSourceHandler(ScreenSourceService::new(b.clone(), s.clone(), true));
            assert!(send(&h, MsgType::ScreenStartRequest, {
                let mut r = start_req(true);
                r["video"] = json!(video);
                r
            }));
            let stale = json!({"k":"ptr","a":"move","x":100,"y":100});
            let mut n = 0u64;
            let mut input = |events: Value| {
                n += 1;
                send(
                    &h,
                    MsgType::InputEvent,
                    json!({"session_id": SID, "seq": n, "events": events}),
                );
            };
            input(json!([stale])); // 처음(상대 이동 전)은 들어간다
            for _ in 0..20 {
                input(json!([{"k":"rel","dx":5,"dy":0}]));
                input(json!([stale]));
            }
            // 버튼을 누른 채 끄는 절대 이동과 누르기·놓기는 그대로.
            input(json!([{"k":"ptr","a":"down","x":200,"y":200}]));
            input(json!([{"k":"ptr","a":"move","x":300,"y":300}]));
            input(json!([{"k":"ptr","a":"up","x":300,"y":300}]));
            let got = lock(&b.injected).clone();
            let first_rel = got.iter().position(|e| e["k"] == "rel").unwrap();
            assert_eq!(
                got[first_rel..].iter().filter(|e| e["x"] == 100).count(),
                0,
                "옛 자리로 되돌리는 이동이 들어감"
            );
            assert!(got.iter().any(|e| e["a"] == "move" && e["x"] == 300));
            assert!(
                h.0.diag_line().contains("되돌림 막음 20"),
                "{}",
                h.0.diag_line()
            );
            // 상대 이동을 멈추고 시간이 지나면 절대 이동이 다시 들어간다.
            std::thread::sleep(ABS_YIELD);
            input(json!([stale]));
            assert_eq!(lock(&b.injected).last().unwrap()["x"], 100);
            h.0.stop_current("user");
        }
    }

    /// 화면 읽기 장치가 하나뿐인 가짜: 앞 것이 살아 있을 때 또 열면 센다(DXGI 복제와 같은 성질).
    struct OneDevice {
        alive: Arc<std::sync::atomic::AtomicUsize>,
        clashes: Mutex<u32>,
    }
    struct OneGrab(Arc<std::sync::atomic::AtomicUsize>);
    impl Grabber for OneGrab {
        fn size(&self) -> (u32, u32) {
            (64, 36)
        }
        fn grab(&mut self) -> Option<Vec<u8>> {
            std::thread::sleep(Duration::from_millis(150));
            Some(vec![1u8; 64 * 36 * 4])
        }
    }
    impl Drop for OneGrab {
        fn drop(&mut self) {
            self.0.fetch_sub(1, Ordering::SeqCst);
        }
    }
    impl Backend for OneDevice {
        fn open(&self) -> Result<(Box<dyn Grabber>, u32), String> {
            if self.alive.fetch_add(1, Ordering::SeqCst) > 0 {
                *lock(&self.clashes) += 1;
            }
            Ok((Box::new(OneGrab(self.alive.clone())), 1))
        }
        fn inject(&self, _ev: &Value) {}
        fn can_inject(&self) -> bool {
            true
        }
    }

    #[test]
    fn restart_waits_for_the_old_capture_to_release_the_screen() {
        let b = Arc::new(OneDevice {
            alive: Arc::default(),
            clashes: Mutex::new(0),
        });
        let h = ScreenSourceHandler(ScreenSourceService::new(
            b.clone(),
            Arc::new(FakeSink::default()),
            true,
        ));
        for _ in 0..3 {
            assert!(send(&h, MsgType::ScreenStartRequest, start_req(true)));
            std::thread::sleep(Duration::from_millis(30));
            h.0.stop_current("user");
        }
        assert_eq!(*lock(&b.clashes), 0);
    }

    /// 가짜 H.264 인코더: 넣은 장마다 앞머리만 있는 접근 단위를 낸다(`fail_after`장 뒤에는 실패).
    struct FakeEnc {
        n: u32,
        fail_after: u32,
    }
    impl VideoEncoder for FakeEnc {
        fn encode(&mut self, nv12: &[u8], force_key: bool) -> Result<Vec<VideoUnit>, String> {
            assert_eq!(nv12.len() % 3, 0);
            self.n += 1;
            if self.n > self.fail_after {
                return Err("x".into());
            }
            let key = force_key || self.n == 1;
            Ok(vec![VideoUnit {
                data: vec![0, 0, 0, 1, if key { 0x65 } else { 0x41 }],
                key,
            }])
        }
    }
    struct VideoBackend {
        fail_after: u32,
    }
    impl Backend for VideoBackend {
        fn open(&self) -> Result<(Box<dyn Grabber>, u32), String> {
            Ok((Box::new(FakeGrab(Arc::new(Mutex::new(0)))), 1))
        }
        fn inject(&self, _ev: &Value) {}
        fn can_inject(&self) -> bool {
            false
        }
        fn video_encoder(
            &self,
            _w: u32,
            _h: u32,
            _fps: u32,
            _bitrate: u32,
        ) -> Result<Box<dyn VideoEncoder>, String> {
            Ok(Box::new(FakeEnc {
                n: 0,
                fail_after: self.fail_after,
            }))
        }
    }

    fn video_rig(fail_after: u32, ack: bool) -> (ScreenSourceHandler, Arc<FakeSink>, Value) {
        let s = Arc::new(FakeSink::default());
        let b = Arc::new(VideoBackend { fail_after });
        let h = ScreenSourceHandler(ScreenSourceService::new(b, s.clone(), true));
        let mut req = start_req(false);
        req["screen_ack"] = json!(ack);
        assert!(send(&h, MsgType::ScreenStartRequest, req));
        let accept = lock(&s.ctl)[0].1.clone();
        (h, s, accept)
    }

    /// 받은 장을 모두 확인해 주며 `n`장이 모일 때까지 기다린다.
    fn pump(h: &ScreenSourceHandler, s: &FakeSink, mut done: impl FnMut(&[Vec<u8>]) -> bool) {
        let mut acked = 0;
        wait(|| {
            let d = lock(&s.data).clone();
            for body in &d[acked..] {
                let u = codec::unpack(body).unwrap();
                send(
                    h,
                    MsgType::ScreenAck,
                    json!({"session_id": SID, "seq": u.seq}),
                );
            }
            acked = d.len();
            done(&d)
        });
    }

    fn is_jpeg(body: &[u8]) -> bool {
        codec::unpack(body).unwrap().data.starts_with(&[0xFF, 0xD8])
    }

    #[test]
    fn h264_is_used_only_when_requested_with_ack_and_keyframes_can_be_asked_for() {
        let (h, s, a) = video_rig(u32::MAX, true);
        assert_eq!(a["codec"], "h264");
        pump(&h, &s, |d| d.len() >= 3);
        let first = lock(&s.data)[0].clone();
        let u = codec::unpack(&first).unwrap();
        assert_eq!(u.flags, codec::FLAG_KEY);
        assert_eq!(u.data, [0, 0, 0, 1, 0x65]);
        let n = lock(&s.data).len();
        send(
            &h,
            MsgType::ScreenAck,
            json!({"session_id": SID, "seq": 0, "need_key": true}),
        );
        pump(&h, &s, |d| {
            d.iter()
                .skip(n)
                .any(|b| codec::unpack(b).unwrap().flags == codec::FLAG_KEY)
        });
        h.0.stop_current("user");

        // 수신확인이 없는 폰에는 H.264를 쓰지 않는다(장을 버리면 깨진다).
        let (h, s, a) = video_rig(u32::MAX, false);
        assert_eq!(a["codec"], "mjpeg");
        wait(|| !lock(&s.data).is_empty());
        assert!(is_jpeg(&lock(&s.data)[0]));
        h.0.stop_current("user");
    }

    #[test]
    fn h264_falls_back_to_jpeg_when_the_phone_or_the_encoder_gives_up() {
        // 폰이 풀 수 없다고 알린다.
        let (h, s, _) = video_rig(u32::MAX, true);
        pump(&h, &s, |d| !d.is_empty());
        send(
            &h,
            MsgType::ScreenAck,
            json!({"session_id": SID, "seq": 0, "codec": "mjpeg"}),
        );
        pump(&h, &s, |d| d.iter().any(|b| is_jpeg(b)));
        h.0.stop_current("user");
        // 인코더가 중간에 실패한다.
        let (h, s, _) = video_rig(2, true);
        pump(&h, &s, |d| d.iter().any(|b| is_jpeg(b)));
        assert!(!is_jpeg(&lock(&s.data)[0]));
        h.0.stop_current("user");
    }

    /// 첫 인코더만 말썽(키프레임 부탁을 못 듣거나, 두 장 뒤 실패)이고 새로 만든 것은 멀쩡한 노트북.
    struct FlakyBackend {
        made: std::sync::atomic::AtomicU32,
        deaf: bool,
    }
    struct DeafEnc(FakeEnc);
    impl VideoEncoder for DeafEnc {
        fn encode(&mut self, n: &[u8], _k: bool) -> Result<Vec<VideoUnit>, String> {
            self.0.encode(n, false)
        }
    }
    impl Backend for FlakyBackend {
        fn open(&self) -> Result<(Box<dyn Grabber>, u32), String> {
            Ok((Box::new(FakeGrab(Arc::new(Mutex::new(0)))), 1))
        }
        fn inject(&self, _ev: &Value) {}
        fn can_inject(&self) -> bool {
            false
        }
        fn video_encoder(
            &self,
            _w: u32,
            _h: u32,
            _fps: u32,
            _bitrate: u32,
        ) -> Result<Box<dyn VideoEncoder>, String> {
            let first = self.made.fetch_add(1, Ordering::SeqCst) == 0;
            let fail_after = if first && !self.deaf { 2 } else { u32::MAX };
            let e = FakeEnc { n: 0, fail_after };
            Ok(if first && self.deaf {
                Box::new(DeafEnc(e))
            } else {
                Box::new(e)
            })
        }
    }

    /// 인코더가 한 번 고장 나거나 부탁을 못 들어도, 새로 만들어 H.264로 이어 간다(폰이 까만 화면에 갇히지 않는다).
    #[test]
    fn a_flaky_encoder_is_rebuilt_once_and_the_phone_still_gets_its_keyframe() {
        for deaf in [true, false] {
            let s = Arc::new(FakeSink::default());
            let b = Arc::new(FlakyBackend {
                made: std::sync::atomic::AtomicU32::new(0),
                deaf,
            });
            let h = ScreenSourceHandler(ScreenSourceService::new(b.clone(), s.clone(), true));
            let mut req = start_req(false);
            req["screen_ack"] = json!(true);
            assert!(send(&h, MsgType::ScreenStartRequest, req));
            pump(&h, &s, |d| !d.is_empty());
            let n = lock(&s.data).len();
            send(
                &h,
                MsgType::ScreenAck,
                json!({"session_id": SID, "seq": 0, "need_key": true}),
            );
            pump(&h, &s, |d| {
                b.made.load(Ordering::SeqCst) == 2
                    && d.iter()
                        .skip(n)
                        .any(|x| codec::unpack(x).unwrap().flags == codec::FLAG_KEY)
            });
            assert!(lock(&s.data).iter().all(|x| !is_jpeg(x)), "deaf={deaf}");
            h.0.stop_current("user");
        }
    }

    #[test]
    fn falling_back_to_jpeg_also_shrinks_the_flow_window() {
        let ctl = VideoCtl::default();
        ctl.h264.store(true, Ordering::Relaxed);
        let mut f = FlowLimiter::new();
        f.set_video(true);
        let f = Arc::new(Mutex::new(f));
        ctl.fall_back(Some(&f));
        assert!(!ctl.h264.load(Ordering::Relaxed));
        assert_eq!(lock(&f).window(), screen_ack::MAX_IN_FLIGHT);
    }

    /// 30ms마다 새 그림이 오고 그 사이 마우스만 움직이는(=`Unchanged`가 거듭 오는) 화면. 12장 뒤에는 그림이 멎는다.
    struct PointerGrab {
        n: u8,
        at: Instant,
    }
    impl Grabber for PointerGrab {
        fn size(&self) -> (u32, u32) {
            (160, 90)
        }
        fn grab(&mut self) -> Option<Vec<u8>> {
            None
        }
        fn grab_changed(&mut self, _t: u32) -> GrabResult {
            if self.n < 12 && self.at.elapsed() >= Duration::from_millis(30) {
                self.at = Instant::now();
                self.n += 1;
                return GrabResult::New(vec![self.n * 20; 160 * 90 * 4]);
            }
            std::thread::sleep(Duration::from_millis(2));
            GrabResult::Unchanged
        }
        fn event_driven(&self) -> bool {
            true
        }
    }
    struct LogEnc(Arc<Mutex<Vec<u8>>>);
    impl VideoEncoder for LogEnc {
        fn encode(&mut self, nv12: &[u8], key: bool) -> Result<Vec<VideoUnit>, String> {
            lock(&self.0).push(nv12[0]);
            Ok(vec![VideoUnit { data: vec![1], key }])
        }
    }
    struct PointerBackend(Arc<Mutex<Vec<u8>>>);
    impl Backend for PointerBackend {
        fn open(&self) -> Result<(Box<dyn Grabber>, u32), String> {
            let at = Instant::now();
            Ok((Box::new(PointerGrab { n: 0, at }), 1))
        }
        fn inject(&self, _ev: &Value) {}
        fn can_inject(&self) -> bool {
            false
        }
        fn video_encoder(
            &self,
            _w: u32,
            _h: u32,
            _fps: u32,
            _bitrate: u32,
        ) -> Result<Box<dyn VideoEncoder>, String> {
            Ok(Box::new(LogEnc(self.0.clone())))
        }
    }

    #[test]
    fn pointer_moves_do_not_resend_the_old_picture_but_the_last_one_is_refined() {
        let (s, log) = (Arc::new(FakeSink::default()), Arc::default());
        let b = Arc::new(PointerBackend(Arc::clone(&log)));
        let h = ScreenSourceHandler(ScreenSourceService::new(b, s.clone(), true));
        let mut req = start_req(false);
        req["screen_ack"] = json!(true);
        assert!(send(&h, MsgType::ScreenStartRequest, req));
        // 멎은 마지막 그림은 한 번 보낸 뒤 여러 번 더 다듬어 보낸다.
        let want = H264_REFINE as usize;
        pump(&h, &s, |_| {
            let l = lock(&log);
            l.len() > want && l[l.len() - want..].iter().all(|v| *v == l[l.len() - 1])
        });
        h.0.stop_current("user");
        let l = lock(&log).clone();
        let last = l.iter().position(|v| *v == l[l.len() - 1]).unwrap();
        assert!(last >= 6, "{l:?}");
        // 컴퓨터가 바빠 50ms 넘게 멈칫하면 멎은 줄 알고 한두 번은 되넣을 수 있다.
        let again = l[..last].windows(2).filter(|w| w[0] == w[1]).count();
        assert!(again <= 2, "{l:?}");
    }

    /// 40ms마다 새 그림이 오는 화면(25장짜리 영상).
    struct SlowVideo(u8);
    impl Grabber for SlowVideo {
        fn size(&self) -> (u32, u32) {
            (160, 90)
        }
        fn grab(&mut self) -> Option<Vec<u8>> {
            None
        }
        fn grab_changed(&mut self, _t: u32) -> GrabResult {
            std::thread::sleep(Duration::from_millis(40));
            self.0 = self.0.wrapping_add(1);
            GrabResult::New(vec![self.0; 160 * 90 * 4])
        }
        fn event_driven(&self) -> bool {
            true
        }
    }
    /// 부른 비트레이트와 키프레임 부탁을 적어 두고, `twice`번째 장에서는 둘을 한꺼번에 내는 인코더.
    #[derive(Default)]
    struct Heard {
        bps: Mutex<Vec<u32>>,
        keys: Mutex<Vec<u32>>,
    }
    struct HeardEnc {
        n: u32,
        twice: u32,
        heard: Arc<Heard>,
    }
    impl VideoEncoder for HeardEnc {
        fn encode(&mut self, _nv12: &[u8], key: bool) -> Result<Vec<VideoUnit>, String> {
            self.n += 1;
            if key {
                lock(&self.heard.keys).push(self.n);
            }
            let unit = || VideoUnit { data: vec![1], key };
            Ok((0..=u32::from(self.n == self.twice))
                .map(|_| unit())
                .collect())
        }
        fn set_bitrate(&mut self, bps: u32) {
            lock(&self.heard.bps).push(bps);
        }
    }
    struct HeardBackend {
        heard: Arc<Heard>,
        twice: u32,
    }
    impl Backend for HeardBackend {
        fn open(&self) -> Result<(Box<dyn Grabber>, u32), String> {
            Ok((Box::new(SlowVideo(0)), 1))
        }
        fn inject(&self, _ev: &Value) {}
        fn can_inject(&self) -> bool {
            false
        }
        fn video_encoder(
            &self,
            w: u32,
            h: u32,
            fps: u32,
            bps: u32,
        ) -> Result<Box<dyn VideoEncoder>, String> {
            assert_eq!(bps, FrameBits::new(w, h).at60 * fps);
            Ok(Box::new(HeardEnc {
                n: 0,
                twice: self.twice,
                heard: self.heard.clone(),
            }))
        }
    }

    fn heard_rig(twice: u32) -> (ScreenSourceHandler, Arc<FakeSink>, Arc<Heard>) {
        let (s, heard) = (Arc::new(FakeSink::default()), Arc::<Heard>::default());
        let b = Arc::new(HeardBackend {
            heard: heard.clone(),
            twice,
        });
        let h = ScreenSourceHandler(ScreenSourceService::new(b, s.clone(), true));
        let mut req = start_req(false);
        req["screen_ack"] = json!(true);
        req["max_fps"] = json!(60);
        assert!(send(&h, MsgType::ScreenStartRequest, req));
        (h, s, heard)
    }

    #[test]
    fn the_encoder_is_told_the_new_bitrate_when_the_video_turns_out_to_be_25_fps() {
        let (h, s, heard) = heard_rig(0);
        pump(&h, &s, |_| !lock(&heard.bps).is_empty());
        h.0.stop_current("user");
        // 인코더는 60장/초인 줄 알므로 30장짜리 한 장의 비트 × 60.
        assert_eq!(lock(&heard.bps)[0], FrameBits::new(160, 90).at30 * 60);
    }

    /// 살아 있는 화면 읽기 수를 센다(버려지면 준다).
    struct Counted(Arc<AtomicU64>, u8);
    impl Drop for Counted {
        fn drop(&mut self) {
            self.0.fetch_sub(1, Ordering::SeqCst);
        }
    }
    impl Grabber for Counted {
        fn size(&self) -> (u32, u32) {
            (160, 90)
        }
        fn grab(&mut self) -> Option<Vec<u8>> {
            None
        }
        fn grab_changed(&mut self, _t: u32) -> GrabResult {
            std::thread::sleep(Duration::from_millis(5));
            self.1 = self.1.wrapping_add(1);
            GrabResult::New(vec![self.1; 160 * 90 * 4])
        }
        fn event_driven(&self) -> bool {
            true
        }
    }
    struct CountedBackend(Arc<AtomicU64>);
    impl Backend for CountedBackend {
        fn open(&self) -> Result<(Box<dyn Grabber>, u32), String> {
            self.0.fetch_add(1, Ordering::SeqCst);
            Ok((Box::new(Counted(self.0.clone(), 0)), 1))
        }
        fn inject(&self, _ev: &Value) {}
        fn can_inject(&self) -> bool {
            false
        }
    }

    /// 어떻게 끝내든 화면 읽기가 정말로 멈춘다: 남으면 화면을 볼 때마다 노트북이 점점 느려진다.
    #[test]
    fn every_way_of_ending_really_stops_the_capture() {
        let live = Arc::<AtomicU64>::default();
        let s = Arc::new(FakeSink::default());
        let b = Arc::new(CountedBackend(live.clone()));
        let h = ScreenSourceHandler(ScreenSourceService::new(b, s, true));
        let ends: [(&str, &dyn Fn()); 5] = [
            ("노트북에서 끄기", &|| h.0.stop_current("user")),
            ("연결 끊김", &|| h.0.device_gone(DEV)),
            ("기능 끄기", &|| {
                h.0.set_enabled(false);
                h.0.set_enabled(true);
            }),
            ("폰에서 끄기", &|| {
                send(
                    &h,
                    MsgType::ScreenStop,
                    json!({"session_id": SID, "reason": "user"}),
                );
            }),
            ("다시 시작이 이어받기", &|| {
                assert!(send(&h, MsgType::ScreenStartRequest, start_req(false)));
                std::thread::sleep(Duration::from_millis(100));
                h.0.stop_current("user");
            }),
        ];
        for round in 0..3 {
            for (name, end) in &ends {
                for ack in [false, true] {
                    let mut req = start_req(false);
                    req["screen_ack"] = json!(ack);
                    assert!(send(&h, MsgType::ScreenStartRequest, req));
                    wait(|| live.load(Ordering::SeqCst) == 1 && h.0.view().frames > 0);
                    end();
                    let t = Instant::now();
                    while live.load(Ordering::SeqCst) > 0 {
                        assert!(
                            t.elapsed() < Duration::from_secs(10),
                            "{round}번째 {name}(ack {ack}): 화면 읽기가 남았다"
                        );
                        std::thread::sleep(Duration::from_millis(5));
                    }
                }
            }
        }
    }

    #[test]
    fn a_dropped_second_unit_makes_the_next_frame_a_keyframe() {
        let (h, s, heard) = heard_rig(3);
        pump(&h, &s, |d| d.len() == 2);
        s.clog.store(true, Ordering::SeqCst);
        // 셋째 장은 둘로 나온다: 첫째가 줄을 채워 둘째는 못 나간다.
        pump(&h, &s, |d| d.len() == 3);
        std::thread::sleep(H264_UNIT_WAIT * 3);
        assert_eq!(lock(&s.data).len(), 3);
        s.clog.store(false, Ordering::SeqCst);
        s.pending.store(0, Ordering::SeqCst);
        pump(&h, &s, |d| d.len() >= 5);
        h.0.stop_current("user");
        assert_eq!(lock(&heard.keys)[..], [4]);
    }
}
