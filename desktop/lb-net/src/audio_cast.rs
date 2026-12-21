//! 소리 넘겨받기: 노트북 소리를 같은 Wi-Fi 직접 연결로 폰에 보낸다(메시지 0x0C01~0x0C05, features `audio_cast`).
//! 소리는 무손실 PCM(48kHz·16비트·스테레오, 약 1.5Mbps)을 짧은 조각(10ms 또는 20ms)으로 보낸다. 새 코덱은 쓰지 않는다.
//! 노트북 소리를 읽는 일(WASAPI loopback)은 `lb-os`, 이 파일은 순수 로직(형식 바꾸기·조각 만들기·메시지·서비스)이다.
//!
//! 규칙(시험으로 확인): 허용 스위치가 켜져 있고(기본 꺼짐) 등록된 기기의 요청만 받는다. 중계(인터넷)로는 가지 않는다(직접 연결 전용).
//! 지연 정책: 소켓으로 못 나간 조각이 `AUDIO_BACKLOG_MAX`(약 200ms)에 이를 때까지는 쌓고, 넘으면 새 조각을 버린다.
//! (한 조각만 허용하면 영상 큰 장을 쓰는 동안 조각이 줄줄이 버려져 "끊김·지직"이 된다. 폰의 지터 버퍼가 이 정도 흔들림을 흡수한다.)
//! 노트북 스피커 소리는 줄이거나 끄지 않는다(읽기만 한다). 폰이 "재생 안 함"(전화·이어폰 빠짐 등)을 알리면 읽은 소리를 버리고 보내지 않는다.
use crate::link::FrameHandler;
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
use serde_json::{json, Value};
use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

pub const FEATURE: &str = "audio_cast";
pub const RATE: u32 = 48_000;
pub const CHANNELS: usize = 2;
/// 프레임(왼쪽·오른쪽 한 쌍) 하나의 바이트 수(16비트 x 2채널).
pub const FRAME_BYTES: usize = 4;
pub const DEFAULT_CHUNK_MS: u32 = 20;
/// 1분에 받아 주는 시작 요청 수.
pub const MAX_STARTS_PER_MIN: usize = 10;
/// 소리 조각을 소켓에 못 내보내고 쌓아 둘 수 있는 최대 수(20ms 조각 기준 약 200ms). 영상 큰 장을 쓰는 동안 오는 조각이
/// 한 개만 허용하면 줄줄이 버려져 소리가 끊긴다. 이 한도를 넘으면 그때서야 새 조각을 버린다(지연이 끝없이 쌓이지 않게).
pub const AUDIO_BACKLOG_MAX: usize = 10;
/// 읽기가 이만큼(ms) 끊겼다 다시 오면 앞에 남은 조각 꼬리·변환 상태는 낡은 소리이므로 버린다(무음 뒤 이음매 튐 방지).
pub const IDLE_RESET_MS: u64 = 100;
/// 데이터 본문 앞머리: 세션(4바이트) + 조각 번호(4바이트), 둘 다 빅엔디언.
pub const DATA_HEADER: usize = 8;

/// 쌓인 소리 조각 수 `pending`일 때 새 조각을 더 받아 줄 수 있는가.
pub fn backlog_allows(pending: usize) -> bool {
    pending < AUDIO_BACKLOG_MAX
}

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

/// 조각 길이(ms)가 허용값(10 또는 20)인가.
pub fn chunk_ms_ok(ms: u32) -> bool {
    ms == 10 || ms == 20
}

/// 조각 하나의 프레임 수.
pub fn chunk_frames(ms: u32) -> usize {
    (RATE as usize * ms as usize) / 1000
}

// ───────────────────────── 형식 바꾸기 ─────────────────────────

/// 장치 소리(실수 샘플, 임의 채널·표본 속도)를 48kHz 16비트 스테레오 PCM으로 바꾼다.
/// 표본 속도가 다르면 4점 3차(Catmull-Rom) 보간으로 맞춘다(선형 보간보다 고음이 덜 깎이고 일그러짐이 적다. 긴 필터는 쓰지 않는다).
/// 입력 블록 사이의 이음매는 앞뒤 표본을 이어 받아 계산하므로 블록을 어떻게 나눠 넣어도 결과가 같다(이음매에서 튀지 않는다).
/// 3채널 이상은 앞 왼쪽·오른쪽에 가운데·뒤쪽 채널을 낮춰 섞는다(5.1 표준 배열을 가정).
pub struct Converter {
    src_rate: u32,
    channels: usize,
    /// 아직 쓰고 있는 입력 스테레오 프레임(보간에 앞 1개·뒤 2개가 필요해 블록 끝을 남겨 둔다).
    buf: Vec<[f32; 2]>,
    /// 다음 출력 표본이 놓일 `buf` 위치(소수).
    pos: f64,
    /// 맨 앞 '앞 점'을 이미 넣었는가.
    started: bool,
}

impl Converter {
    pub fn new(src_rate: u32, channels: u16) -> Option<Converter> {
        if !(8_000..=384_000).contains(&src_rate) || channels == 0 || channels > 8 {
            return None;
        }
        Some(Converter {
            src_rate,
            channels: usize::from(channels),
            buf: Vec::new(),
            pos: 1.0,
            started: false,
        })
    }

    pub fn matches(&self, src_rate: u32, channels: u16) -> bool {
        self.src_rate == src_rate && self.channels == usize::from(channels)
    }

    fn stereo(channels: usize, f: &[f32]) -> [f32; 2] {
        match channels {
            1 => [f[0], f[0]],
            2 => [f[0], f[1]],
            n => {
                let c = if n > 2 { f[2] * 0.707 } else { 0.0 };
                let (sl, sr) = if n >= 6 {
                    (f[4] * 0.707, f[5] * 0.707)
                } else {
                    (0.0, 0.0)
                };
                let scale = if n >= 6 { 1.0 / 2.414 } else { 1.0 / 1.707 };
                [(f[0] + c + sl) * scale, (f[1] + c + sr) * scale]
            }
        }
    }

    /// 네 점 `p0 p1 p2 p3`에서 `p1`~`p2` 사이 `t`(0..1) 위치의 Catmull-Rom 값.
    fn cubic(p0: f32, p1: f32, p2: f32, p3: f32, t: f32) -> f32 {
        let a = -0.5 * p0 + 1.5 * p1 - 1.5 * p2 + 0.5 * p3;
        let b = p0 - 2.5 * p1 + 2.0 * p2 - 0.5 * p3;
        let c = -0.5 * p0 + 0.5 * p2;
        ((a * t + b) * t + c) * t + p1
    }

    /// `input`(인터리브된 실수 샘플)을 바꿔 `out`(16비트 리틀엔디언 스테레오 바이트) 뒤에 붙인다. 모자란 끝 프레임은 버린다.
    pub fn push(&mut self, input: &[f32], out: &mut Vec<u8>) {
        let n = input.len() / self.channels;
        if n == 0 {
            return;
        }
        let ch = self.channels;
        if self.src_rate == RATE {
            for i in 0..n {
                let s = Self::stereo(ch, &input[i * ch..(i + 1) * ch]);
                put(out, s[0]);
                put(out, s[1]);
            }
            return;
        }
        if !self.started {
            // 맨 앞 표본을 한 번 더 둬서 첫 보간에 쓸 '앞 점'이 생기게 한다(일정한 소리는 일정하게 남는다).
            let first = Self::stereo(ch, &input[0..ch]);
            self.buf.push(first);
            self.started = true;
        }
        for i in 0..n {
            self.buf
                .push(Self::stereo(ch, &input[i * ch..(i + 1) * ch]));
        }
        let step = f64::from(self.src_rate) / f64::from(RATE);
        loop {
            let i = self.pos.floor() as usize;
            // 보간에는 i-1..=i+2가 필요하다.
            if i + 2 >= self.buf.len() {
                break;
            }
            let t = (self.pos - i as f64) as f32;
            let (p0, p1, p2, p3) = (
                self.buf[i - 1],
                self.buf[i],
                self.buf[i + 1],
                self.buf[i + 2],
            );
            put(out, Self::cubic(p0[0], p1[0], p2[0], p3[0], t));
            put(out, Self::cubic(p0[1], p1[1], p2[1], p3[1], t));
            self.pos += step;
        }
        // 쓴 앞부분은 버리되 보간용 앞 점 하나는 남긴다.
        let keep_from = (self.pos.floor() as usize).saturating_sub(1);
        if keep_from > 0 {
            self.buf.drain(..keep_from);
            self.pos -= keep_from as f64;
        }
    }
}

fn put(out: &mut Vec<u8>, v: f32) {
    let s = if v.is_nan() {
        0
    } else {
        (v.clamp(-1.0, 1.0) * 32767.0).round() as i16
    };
    out.extend_from_slice(&s.to_le_bytes());
}

// ───────────────────────── 조각 만들기 ─────────────────────────

/// 바이트를 일정한 길이의 조각으로 자른다. 모자란 끝은 다음 입력과 이어 붙인다.
pub struct Chunker {
    chunk: usize,
    buf: Vec<u8>,
}

impl Chunker {
    pub fn new(chunk_bytes: usize) -> Chunker {
        Chunker {
            chunk: chunk_bytes.max(FRAME_BYTES),
            buf: Vec::new(),
        }
    }

    /// 입력을 넣고 완성된 조각들을 돌려준다.
    pub fn push(&mut self, bytes: &[u8]) -> Vec<Vec<u8>> {
        self.buf.extend_from_slice(bytes);
        let mut out = Vec::new();
        let mut start = 0;
        while self.buf.len() - start >= self.chunk {
            out.push(self.buf[start..start + self.chunk].to_vec());
            start += self.chunk;
        }
        self.buf.drain(..start);
        out
    }

    pub fn clear(&mut self) {
        self.buf.clear();
    }

    pub fn pending(&self) -> usize {
        self.buf.len()
    }
}

/// 데이터 채널 본문(AUDIO_DATA): 세션 u32 + 조각 번호 u32 + PCM.
pub fn pack_data(session: u32, seq: u32, pcm: &[u8]) -> Vec<u8> {
    let mut v = Vec::with_capacity(DATA_HEADER + pcm.len());
    v.extend_from_slice(&session.to_be_bytes());
    v.extend_from_slice(&seq.to_be_bytes());
    v.extend_from_slice(pcm);
    v
}

/// `pack_data`의 반대. 앞머리만 있거나 PCM 길이가 프레임 단위가 아니면 `None`.
pub fn unpack_data(body: &[u8]) -> Option<(u32, u32, &[u8])> {
    if body.len() <= DATA_HEADER {
        return None;
    }
    let n = body.len() - DATA_HEADER;
    if n / FRAME_BYTES * FRAME_BYTES != n {
        return None;
    }
    let s = u32::from_be_bytes([body[0], body[1], body[2], body[3]]);
    let q = u32::from_be_bytes([body[4], body[5], body[6], body[7]]);
    Some((s, q, &body[DATA_HEADER..]))
}

// ───────────────────────── 메시지 ─────────────────────────

fn valid_req(v: &Value) -> Option<String> {
    let r = v.get("req")?.as_str()?;
    let ok = !r.is_empty()
        && r.chars().count() <= 64
        && r.chars()
            .all(|c| c.is_ascii_alphanumeric() || "-_:.".contains(c));
    ok.then(|| r.to_string())
}

/// 폰의 시작 요청을 읽는다: `{req, chunk_ms?}`. 조각 길이가 없으면 20ms, 허용값이 아니면 거절.
pub fn parse_start(v: &Value) -> Result<(String, u32), String> {
    let req = valid_req(v).ok_or("요청 번호가 올바르지 않아요.")?;
    let ms = match v.get("chunk_ms") {
        None => DEFAULT_CHUNK_MS,
        Some(x) => x
            .as_u64()
            .and_then(|n| u32::try_from(n).ok())
            .filter(|n| chunk_ms_ok(*n))
            .ok_or("조각 길이는 10 또는 20(ms)만 쓸 수 있어요.")?,
    };
    Ok((req, ms))
}

fn reject_body(req: &str, status: &str, message: &str) -> Value {
    json!({"req": req, "ok": false, "status": status, "message": message})
}

// ───────────────────────── 서비스 ─────────────────────────

/// 장치에서 읽은 소리의 형식(`lb-net`은 OS 크레이트를 모르므로 여기서 따로 정의하고 앱 쪽에서 옮긴다).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct LoopFormat {
    pub rate: u32,
    pub channels: u16,
}

/// 노트북 소리를 읽는 길(시험에서는 가짜). 돌려준 값을 버리면 읽기가 멈춘다.
pub trait Capture: Send {}

pub type OnSamples = Box<dyn FnMut(LoopFormat, &[f32]) + Send>;
pub type OnEnd = Box<dyn FnOnce(String) + Send>;

pub trait AudioBackend: Send + Sync {
    /// 이 컴퓨터에서 소리를 가져올 수 있는가(Windows만).
    fn supported(&self) -> bool;
    fn start(&self, on: OnSamples, end: OnEnd) -> Result<Box<dyn Capture>, String>;
}

/// 조각 하나를 보낸 결과.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SendResult {
    Sent,
    /// 밀린 조각이 한도에 이르러 이 조각은 버렸다(지연이 끝없이 쌓이지 않게).
    Dropped,
    /// 그 기기와 연결돼 있지 않다.
    Gone,
}

/// 폰으로 가는 길(직접 연결 엔진).
pub trait AudioSink: Send + Sync {
    fn send_ctl(&self, device_id: &str, t: MsgType, m: Message) -> bool;
    fn send_audio(&self, device_id: &str, body: Vec<u8>) -> SendResult;
    /// 연결 스레드가 소켓을 짧게 읽게 한다(조각이 오래 기다리지 않도록).
    fn set_fast(&self, on: bool);
    fn connected(&self, device_id: &str) -> bool;
}

/// 화면(설정 카드)에 보일 상태.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
pub struct AudioView {
    pub supported: bool,
    pub enabled: bool,
    pub active: bool,
    pub device_id: Option<String>,
    /// 폰이 지금 재생 중인가(전화·이어폰 빠짐 등으로 멈추면 false).
    pub playing: bool,
    pub sent: u64,
    pub dropped: u64,
    /// 마지막 안내(쉬운 말, 없으면 빈 문자열).
    pub last: String,
}

struct Session {
    id: u32,
    device_id: String,
    stop: Arc<AtomicBool>,
    playing: Arc<AtomicBool>,
    sent: Arc<AtomicU64>,
    dropped: Arc<AtomicU64>,
    capture: Option<Box<dyn Capture>>,
}

pub struct AudioCastService {
    backend: Arc<dyn AudioBackend>,
    sink: Arc<dyn AudioSink>,
    enabled: AtomicBool,
    cur: Mutex<Option<Session>>,
    recent: Mutex<VecDeque<Instant>>,
    next_session: AtomicU32,
    last: Mutex<String>,
}

impl AudioCastService {
    pub fn new(
        backend: Arc<dyn AudioBackend>,
        sink: Arc<dyn AudioSink>,
        enabled: bool,
    ) -> Arc<Self> {
        let seed = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_or(1, |d| d.subsec_nanos() | 1);
        Arc::new(AudioCastService {
            backend,
            sink,
            enabled: AtomicBool::new(enabled),
            cur: Mutex::new(None),
            recent: Mutex::new(VecDeque::new()),
            next_session: AtomicU32::new(seed),
            last: Mutex::new(String::new()),
        })
    }

    pub fn enabled(&self) -> bool {
        self.enabled.load(Ordering::Relaxed)
    }

    /// 허용 스위치. 끄면 보내던 소리도 바로 멈춘다.
    pub fn set_enabled(&self, on: bool) {
        self.enabled.store(on, Ordering::Relaxed);
        if !on {
            self.stop_current("disabled", true);
        }
    }

    pub fn view(&self) -> AudioView {
        let g = lock(&self.cur);
        AudioView {
            supported: self.backend.supported(),
            enabled: self.enabled(),
            active: g.is_some(),
            device_id: g.as_ref().map(|s| s.device_id.clone()),
            playing: g
                .as_ref()
                .is_some_and(|s| s.playing.load(Ordering::Relaxed)),
            sent: g.as_ref().map_or(0, |s| s.sent.load(Ordering::Relaxed)),
            dropped: g.as_ref().map_or(0, |s| s.dropped.load(Ordering::Relaxed)),
            last: lock(&self.last).clone(),
        }
    }

    pub fn features(&self) -> Vec<String> {
        if self.backend.supported() {
            vec![FEATURE.to_string()]
        } else {
            Vec::new()
        }
    }

    fn note(&self, s: &str) {
        *lock(&self.last) = s.to_string();
    }

    /// 보내기를 끝낸다. `notify`가 참이면 폰에 `AUDIO_STOP`을 알린다(폰이 먼저 멈춘 경우·연결이 끊긴 경우는 알리지 않는다).
    pub fn stop_current(&self, reason: &str, notify: bool) {
        let taken = lock(&self.cur).take();
        if let Some(mut s) = taken {
            s.stop.store(true, Ordering::SeqCst);
            // 읽기 스레드를 먼저 멈춘다(잠금 밖에서: 읽는 쪽이 이 서비스를 기다리지 않게).
            drop(s.capture.take());
            self.sink.set_fast(false);
            if notify {
                self.sink.send_ctl(
                    &s.device_id,
                    MsgType::AudioStop,
                    Message::Other(
                        MsgType::AudioStop,
                        json!({"session": s.id, "reason": reason}),
                    ),
                );
            }
            self.note(match reason {
                "disabled" => "허용 스위치를 꺼서 소리 보내기를 멈췄어요.",
                "user" => "사용자가 소리 보내기를 멈췄어요.",
                "peer" => "폰이 소리 받기를 멈췄어요.",
                "disconnected" => "폰과 연결이 끊겨 소리 보내기를 멈췄어요.",
                "capture_error" => "노트북 소리를 읽다가 문제가 생겨 멈췄어요.",
                _ => "소리 보내기를 멈췄어요.",
            });
        }
    }

    fn allow_start(&self) -> bool {
        let now = Instant::now();
        let mut r = lock(&self.recent);
        while r
            .front()
            .is_some_and(|t| now.duration_since(*t) > Duration::from_secs(60))
        {
            r.pop_front();
        }
        if r.len() >= MAX_STARTS_PER_MIN {
            return false;
        }
        r.push_back(now);
        true
    }

    fn reply(&self, device_id: &str, body: Value) {
        self.sink.send_ctl(
            device_id,
            MsgType::AudioStartAccept,
            Message::Other(MsgType::AudioStartAccept, body),
        );
    }

    /// 폰의 시작 요청 처리(동기: 소리 장치를 열고 나서 답한다).
    fn start(self: &Arc<Self>, device_id: &str, v: &Value) {
        let Some(req) = valid_req(v) else {
            return;
        };
        let (req, chunk_ms) = match parse_start(v) {
            Ok(x) => x,
            Err(m) => {
                self.reply(device_id, reject_body(&req, "invalid", &m));
                return;
            }
        };
        if !self.allow_start() {
            self.reply(
                device_id,
                reject_body(&req, "busy", "잠시 뒤에 다시 시도해 주세요."),
            );
            return;
        }
        if !self.enabled() {
            self.reply(
                device_id,
                reject_body(
                    &req,
                    "disabled",
                    "노트북에서 '폰의 소리 넘겨받기 허용'이 꺼져 있어요(조종 허용 탭).",
                ),
            );
            return;
        }
        if !self.backend.supported() {
            self.reply(
                device_id,
                reject_body(
                    &req,
                    "unsupported",
                    "이 노트북은 소리 보내기를 지원하지 않아요.",
                ),
            );
            return;
        }
        let other = lock(&self.cur)
            .as_ref()
            .is_some_and(|s| s.device_id != device_id);
        if other {
            self.reply(
                device_id,
                reject_body(&req, "busy", "다른 기기로 소리를 보내는 중이에요."),
            );
            return;
        }
        // 같은 기기가 다시 요청하면 앞 세션을 정리하고 새로 시작한다.
        self.stop_current("restart", false);

        let id = self.next_session.fetch_add(1, Ordering::Relaxed);
        let stop = Arc::new(AtomicBool::new(false));
        let playing = Arc::new(AtomicBool::new(true));
        let sent = Arc::new(AtomicU64::new(0));
        let dropped = Arc::new(AtomicU64::new(0));
        let on = self.pipeline(
            device_id,
            id,
            chunk_ms,
            stop.clone(),
            playing.clone(),
            sent.clone(),
            dropped.clone(),
        );
        let me = Arc::downgrade(self);
        let dev = device_id.to_string();
        let end: OnEnd = Box::new(move |why| {
            // 읽기 스레드 안에서 자기 자신을 기다리지 않도록 다른 스레드에서 정리한다.
            let _ = std::thread::Builder::new()
                .name("lb-audio-end".into())
                .spawn(move || {
                    if let Some(s) = me.upgrade() {
                        let same = lock(&s.cur).as_ref().is_some_and(|c| c.id == id);
                        if same {
                            s.stop_current("capture_error", true);
                            s.note(&format!("소리 읽기가 끝났어요: {why}"));
                        }
                    }
                });
        });
        let cap = match self.backend.start(on, end) {
            Ok(c) => c,
            Err(e) => {
                self.note(&e);
                self.reply(device_id, reject_body(&req, "no_device", &e));
                return;
            }
        };
        {
            let mut g = lock(&self.cur);
            if g.is_some() {
                // 거의 동시에 온 다른 요청이 먼저 시작했다.
                drop(g);
                drop(cap);
                self.reply(
                    device_id,
                    reject_body(&req, "busy", "다른 기기로 소리를 보내는 중이에요."),
                );
                return;
            }
            *g = Some(Session {
                id,
                device_id: dev.clone(),
                stop: stop.clone(),
                playing,
                sent,
                dropped,
                capture: Some(cap),
            });
        }
        self.sink.set_fast(true);
        self.note("폰으로 소리를 보내는 중이에요.");
        self.reply(
            device_id,
            json!({"req": req, "ok": true, "status": "ok", "session": id,
                "fmt": "pcm_s16le", "rate": RATE, "channels": CHANNELS, "bits": 16, "chunk_ms": chunk_ms}),
        );
        // 연결이 끊기면(소리가 안 나는 동안은 보내는 쪽이 알 수 없으므로) 주기적으로 확인해 멈춘다.
        let me = Arc::downgrade(self);
        let _ = std::thread::Builder::new()
            .name("lb-audio-watch".into())
            .spawn(move || loop {
                std::thread::sleep(Duration::from_millis(500));
                if stop.load(Ordering::SeqCst) {
                    return;
                }
                let Some(s) = me.upgrade() else {
                    return;
                };
                if !s.sink.connected(&dev) {
                    let same = lock(&s.cur).as_ref().is_some_and(|c| c.id == id);
                    if same {
                        s.stop_current("disconnected", false);
                    }
                    return;
                }
            });
    }

    /// 읽은 소리를 조각으로 만들어 폰에 보내는 함수를 만든다(읽기 스레드에서 불린다).
    #[allow(clippy::too_many_arguments)]
    fn pipeline(
        &self,
        device_id: &str,
        session: u32,
        chunk_ms: u32,
        stop: Arc<AtomicBool>,
        playing: Arc<AtomicBool>,
        sent: Arc<AtomicU64>,
        dropped: Arc<AtomicU64>,
    ) -> OnSamples {
        let sink = self.sink.clone();
        let dev = device_id.to_string();
        let mut conv: Option<Converter> = None;
        let mut chunker = Chunker::new(chunk_frames(chunk_ms) * FRAME_BYTES);
        let mut seq: u32 = 0;
        let mut pcm: Vec<u8> = Vec::new();
        let mut last_in: Option<Instant> = None;
        Box::new(move |fmt: LoopFormat, samples: &[f32]| {
            if stop.load(Ordering::SeqCst) {
                return;
            }
            // WASAPI loopback은 소리가 없으면 조각을 주지 않는다. 한참 쉬었다 오면 앞에 남은 반쪽 조각·보간 상태는
            // 낡은 소리라서 새 소리 앞에 붙으면 이음매가 튄다. 새로 시작한다.
            let now = Instant::now();
            if last_in.is_some_and(|t| now.duration_since(t) > Duration::from_millis(IDLE_RESET_MS))
            {
                conv = None;
                chunker.clear();
            }
            last_in = Some(now);
            if !playing.load(Ordering::Relaxed) {
                // 폰이 재생을 멈췄다: 읽은 소리는 버리고 쌓아 두지 않는다(다시 시작하면 지금 소리부터).
                conv = None;
                chunker.clear();
                return;
            }
            if conv
                .as_ref()
                .is_none_or(|c| !c.matches(fmt.rate, fmt.channels))
            {
                conv = Converter::new(fmt.rate, fmt.channels);
                chunker.clear();
            }
            let Some(c) = conv.as_mut() else {
                return;
            };
            pcm.clear();
            c.push(samples, &mut pcm);
            for chunk in chunker.push(&pcm) {
                seq = seq.wrapping_add(1);
                match sink.send_audio(&dev, pack_data(session, seq, &chunk)) {
                    SendResult::Sent => {
                        sent.fetch_add(1, Ordering::Relaxed);
                    }
                    SendResult::Dropped => {
                        dropped.fetch_add(1, Ordering::Relaxed);
                    }
                    SendResult::Gone => return,
                }
            }
        })
    }

    fn on_state(&self, device_id: &str, v: &Value) {
        let g = lock(&self.cur);
        let Some(s) = g.as_ref().filter(|s| s.device_id == device_id) else {
            return;
        };
        if v.get("session").and_then(Value::as_u64) != Some(u64::from(s.id)) {
            return;
        }
        if let Some(p) = v.get("playing").and_then(Value::as_bool) {
            s.playing.store(p, Ordering::Relaxed);
        }
    }

    fn on_stop(&self, device_id: &str, v: &Value) {
        let mine = {
            let g = lock(&self.cur);
            g.as_ref().is_some_and(|s| {
                s.device_id == device_id
                    && v.get("session").and_then(Value::as_u64) == Some(u64::from(s.id))
            })
        };
        if mine {
            self.stop_current("peer", false);
        }
    }
}

/// 연결 스레드에서 불리는 처리기.
pub struct AudioCastHandler(pub Arc<AudioCastService>);

impl FrameHandler for AudioCastHandler {
    fn on_frame(&self, device_id: &str, t: MsgType, f: Flags, _rid: u64, m: &Message) -> bool {
        if !matches!(
            t,
            MsgType::AudioStartRequest | MsgType::AudioStop | MsgType::AudioState
        ) {
            return false;
        }
        let Message::Other(_, v) = m else {
            return true;
        };
        if f.is_response() {
            return true;
        }
        match t {
            MsgType::AudioStartRequest => self.0.start(device_id, v),
            MsgType::AudioStop => self.0.on_stop(device_id, v),
            _ => self.0.on_state(device_id, v),
        }
        true
    }

    fn features(&self) -> Vec<String> {
        self.0.features()
    }
}

#[cfg(test)]
#[path = "audio_cast_tests.rs"]
mod tests;
