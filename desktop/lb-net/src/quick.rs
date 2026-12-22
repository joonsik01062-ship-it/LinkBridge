//! 빠른 전달 받기(규격 2.11, 메시지 0x0901 QUICK_SEND·0x0902 QUICK_RESULT): 폰이 글·서명 그림을 노트북으로 보낸다.
//!
//! 종류(`kind`): `clip_text`(노트북 클립보드에 글 넣기), `type_text`(노트북 커서 위치에 글 입력: 받아쓰기·작업 주머니),
//! `image_clip`(PNG를 클립보드에), `image_file`(PNG를 노트북 "다운로드/LinkBridge" 폴더에 저장).
//!
//! 안전: 사용자가 켠 때만(기본 꺼짐, 꺼져 있으면 `disabled`), 등록된 기기의 직접 연결 요청만(`FrameHandler`가 등록 기기에서만 불린다),
//! 분당 60개, 글 4000자(제어문자는 줄바꿈만 허용), PNG는 원본 48,000바이트·가로세로 4000픽셀 이하·PNG 머리말 검사.
//! 파일 이름은 노트북이 직접 만든다(폰이 정한 이름·경로는 쓰지 않는다). 같은 `req`가 다시 오면 다시 하지 않고 이전 결과를 돌려준다.
//! 글·그림 내용은 로그에 남기지 않는다.
use crate::link::FrameHandler;
use crate::place;
use crate::screen_source::Sink;
use base64::{engine::general_purpose::STANDARD, Engine};
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

pub const MAX_PER_MIN: usize = 60;
pub const MAX_TEXT_CHARS: usize = 4000;
pub const MAX_PNG_BYTES: usize = 48_000;
pub const MAX_PNG_SIDE: u32 = 4000;
const SEEN_MAX: usize = 64;
/// 청크 전송(image_*/file_* begin·chunk·end) 한도. 제어 프레임이 64 KiB라 청크는 base64로 늘어나도 들어가야 한다(40 KiB -> 약 54.6 KB).
pub const MAX_IMAGE_BYTES: usize = 8 * 1024 * 1024;
pub const MAX_FILE_BYTES: usize = 20 * 1024 * 1024;
pub const CHUNK_MIN: usize = 8 * 1024;
pub const CHUNK_MAX: usize = 40 * 1024;
pub const MAX_IMAGE_SIDE: u32 = 8000;
pub const MAX_XFER_PER_MIN: usize = 10;
pub const XFER_IDLE: Duration = Duration::from_secs(30);
pub const XFER_TOTAL: Duration = Duration::from_secs(300);
/// 붙여넣기 카운트다운(초).
pub const PASTE_SECS: u32 = 3;
/// 파일로 받을 수 있는 확장자(실행 파일·스크립트·바로 가기는 받지 않는다).
pub const FILE_EXTS: [&str; 17] = [
    ".txt", ".md", ".csv", ".rtf", ".doc", ".docx", ".hwp", ".hwpx", ".pdf", ".ppt", ".pptx",
    ".xls", ".xlsx", ".odt", ".png", ".jpg", ".jpeg",
];

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

/// OS에 닿는 일(시험에서는 가짜).
pub trait QuickBackend: Send + Sync {
    /// 클립보드·커서 입력이 되는 OS인가(Windows만). 아니면 파일 저장만 광고한다.
    fn clip_supported(&self) -> bool;
    fn clip_text(&self, text: &str) -> bool;
    fn type_text(&self, text: &str) -> bool;
    fn clip_png(&self, png: &[u8]) -> bool;
    /// 다운로드/LinkBridge 폴더에 저장하고 사람이 읽을 폴더 이름을 돌려준다.
    fn save_png(&self, file_name: &str, png: &[u8]) -> Result<String, String>;
    /// 다운로드/LinkBridge 폴더에 새 파일로만 저장한다(같은 이름이 있으면 번호를 붙인다). 보여 줄 폴더 이름을 돌려준다.
    fn save_file(&self, file_name: &str, data: &[u8]) -> Result<String, String>;
    /// 붙여넣기(Ctrl+V)까지 할 수 있는 OS인가(Windows만).
    fn paste_supported(&self) -> bool {
        false
    }
    /// 화면에 카운트다운을 보이고 `secs`초 뒤 Ctrl+V를 보낸다. `cancel`이 켜지면 아무것도 보내지 않고 false. 보냈으면 true.
    fn countdown_paste(&self, _secs: u32, _label: &str, _cancel: &AtomicBool) -> bool {
        false
    }
    /// 놓을 곳 고르기를 할 수 있는 OS인가(Windows만). 십자 커서로 바꾸고 클릭·ESC를 읽는다.
    fn pick_supported(&self) -> bool {
        false
    }
    /// 십자 커서와 안내를 보이고 사용자의 다음 클릭(또는 ESC)을 기다린다. `cancel`이 켜지면 Cancelled.
    fn pick_click(&self, _label: &str, _cancel: &AtomicBool, _timeout: Duration) -> Pick {
        Pick::Unsupported
    }
}

/// 놓을 곳 고르기 결과.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Pick {
    Clicked,
    Esc,
    Timeout,
    Cancelled,
    Unsupported,
}

/// 한 곳을 고르기까지 기다리는 시간.
pub const PLACE_CLICK_WAIT: Duration = Duration::from_secs(60);

/// 화면에 보일 상태.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
pub struct QuickView {
    pub enabled: bool,
    pub clip_supported: bool,
    pub handled: u64,
    pub last: String,
    pub paste_enabled: bool,
    pub paste_supported: bool,
    pub xfer_active: bool,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Dest {
    Clip,
    File,
}

struct Xfer {
    device: String,
    id: String,
    is_file: bool,
    dest: Dest,
    name: String,
    size: usize,
    count: u32,
    chunk: usize,
    sha: String,
    next: u32,
    buf: Vec<u8>,
    hasher: Sha256,
    started: Instant,
    touched: Instant,
}

pub struct QuickService {
    backend: Arc<dyn QuickBackend>,
    sink: Arc<dyn Sink>,
    enabled: AtomicBool,
    recent: Mutex<VecDeque<Instant>>,
    seen: Mutex<VecDeque<(String, String, Value)>>,
    handled: AtomicU64,
    last: Mutex<String>,
    file_seq: AtomicU64,
    paste_enabled: AtomicBool,
    paste_busy: AtomicBool,
    paste_cancel: AtomicBool,
    /// 지금 처리 중인 (기기, req). 같은 요청이 겹쳐 오면(재전송) 두 번 실행하지 않는다.
    inflight: Mutex<Vec<(String, String)>>,
    xfer: Mutex<Option<Xfer>>,
    xfer_recent: Mutex<VecDeque<Instant>>,
}

/// 만들어지면 플래그를 켜고, 사라질 때(패닉 포함) 반드시 끈다.
struct FlagGuard<'a>(&'a AtomicBool);
impl Drop for FlagGuard<'_> {
    fn drop(&mut self) {
        self.0.store(false, Ordering::SeqCst);
    }
}

/// 처리 중 표시: 사라질 때(패닉 포함) 목록에서 뺀다.
struct InflightGuard<'a> {
    list: &'a Mutex<Vec<(String, String)>>,
    key: (String, String),
}
impl Drop for InflightGuard<'_> {
    fn drop(&mut self) {
        let mut l = lock(self.list);
        if let Some(i) = l.iter().position(|k| *k == self.key) {
            l.remove(i);
        }
    }
}

/// 본문 글 검사: 줄바꿈 외 제어문자·보이지 않는 방향 문자는 거절, 길이 제한.
pub fn valid_text(t: &str) -> bool {
    let n = t.chars().count();
    n > 0
        && n <= MAX_TEXT_CHARS
        && !t.chars().any(|c| {
            (c.is_control() && c != '\n')
                || matches!(c, '\u{202A}'..='\u{202E}' | '\u{2066}'..='\u{2069}')
        })
}

/// PNG 머리말(8바이트 서명 + IHDR)과 크기를 본다. 그림 해석은 하지 않는다.
pub fn valid_png(b: &[u8]) -> bool {
    const SIG: [u8; 8] = [0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A];
    if b.len() < 33 || b.len() > MAX_PNG_BYTES || b[..8] != SIG || &b[12..16] != b"IHDR" {
        return false;
    }
    let w = u32::from_be_bytes([b[16], b[17], b[18], b[19]]);
    let h = u32::from_be_bytes([b[20], b[21], b[22], b[23]]);
    (1..=MAX_PNG_SIDE).contains(&w) && (1..=MAX_PNG_SIDE).contains(&h)
}

fn result(req: &str, status: &str, msg: &str) -> Value {
    json!({"req": req, "status": status, "message": msg})
}

impl QuickService {
    pub fn new(backend: Arc<dyn QuickBackend>, sink: Arc<dyn Sink>, enabled: bool) -> Arc<Self> {
        Arc::new(QuickService {
            backend,
            sink,
            enabled: AtomicBool::new(enabled),
            recent: Mutex::new(VecDeque::new()),
            seen: Mutex::new(VecDeque::new()),
            handled: AtomicU64::new(0),
            last: Mutex::new(String::new()),
            file_seq: AtomicU64::new(0),
            paste_enabled: AtomicBool::new(false),
            paste_busy: AtomicBool::new(false),
            paste_cancel: AtomicBool::new(false),
            inflight: Mutex::new(Vec::new()),
            xfer: Mutex::new(None),
            xfer_recent: Mutex::new(VecDeque::new()),
        })
    }

    pub fn set_enabled(&self, on: bool) {
        self.enabled.store(on, Ordering::Relaxed);
    }
    pub fn enabled(&self) -> bool {
        self.enabled.load(Ordering::Relaxed)
    }
    pub fn set_paste_enabled(&self, on: bool) {
        self.paste_enabled.store(on, Ordering::Relaxed);
    }
    pub fn paste_enabled(&self) -> bool {
        self.paste_enabled.load(Ordering::Relaxed)
    }
    /// 카운트다운 중인 붙여넣기를 취소한다(화면의 [취소] 버튼).
    pub fn cancel_paste(&self) {
        self.paste_cancel.store(true, Ordering::SeqCst);
    }
    /// 시간이 지난 청크 전송을 지운다(화면 상태를 읽을 때와 요청이 올 때마다 부른다).
    pub fn sweep(&self) {
        let mut x = lock(&self.xfer);
        if x.as_ref()
            .is_some_and(|t| t.touched.elapsed() > XFER_IDLE || t.started.elapsed() > XFER_TOTAL)
        {
            *x = None;
        }
    }
    pub fn view(&self) -> QuickView {
        self.sweep();
        QuickView {
            paste_enabled: self.paste_enabled(),
            paste_supported: self.backend.paste_supported(),
            xfer_active: lock(&self.xfer).is_some(),
            enabled: self.enabled(),
            clip_supported: self.backend.clip_supported(),
            handled: self.handled.load(Ordering::Relaxed),
            last: lock(&self.last).clone(),
        }
    }

    fn rate_ok(&self) -> bool {
        let now = Instant::now();
        let mut r = lock(&self.recent);
        while r
            .front()
            .is_some_and(|t| now.duration_since(*t) > Duration::from_secs(60))
        {
            r.pop_front();
        }
        if r.len() >= MAX_PER_MIN {
            return false;
        }
        r.push_back(now);
        true
    }

    /// 요청 하나를 처리해 결과 본문을 만든다(`req`가 올바르지 않으면 None: 돌려줄 곳이 없다).
    pub fn process(&self, device_id: &str, v: &Value) -> Option<Value> {
        let req = v.get("req").and_then(Value::as_str)?;
        if req.is_empty()
            || req.len() > 64
            || !req
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
        {
            return None;
        }
        let kind0 = v.get("kind").and_then(Value::as_str).unwrap_or("");
        let cacheable = !matches!(
            kind0,
            "image_begin" | "file_begin" | "image_chunk" | "file_chunk"
        );
        if let Some((_, _, r)) = lock(&self.seen)
            .iter()
            .find(|(d, q, _)| d == device_id && q == req)
        {
            return Some(r.clone());
        }
        // 같은 (기기, req)가 아직 처리 중이면(폰의 재전송) 다시 실행하지 않고 바쁨으로 답한다.
        let _inflight = {
            let mut l = lock(&self.inflight);
            let key = (device_id.to_string(), req.to_string());
            if l.contains(&key) {
                return Some(result(req, "busy", "같은 요청을 처리하는 중이에요."));
            }
            l.push(key.clone());
            InflightGuard {
                list: &self.inflight,
                key,
            }
        };
        let out = self.run(device_id, req, v);
        if cacheable
            && out["status"] != "rate"
            && out["status"] != "disabled"
            && out["status"] != "busy"
        {
            let mut s = lock(&self.seen);
            s.push_back((device_id.to_string(), req.to_string(), out.clone()));
            while s.len() > SEEN_MAX {
                s.pop_front();
            }
        }
        self.handled.fetch_add(1, Ordering::Relaxed);
        *lock(&self.last) = out["message"].as_str().unwrap_or("").to_string();
        Some(out)
    }

    fn run(&self, device: &str, req: &str, v: &Value) -> Value {
        self.sweep();
        if !self.enabled() {
            *lock(&self.xfer) = None;
            return result(
                req,
                "disabled",
                "노트북에서 '폰이 보낸 글·그림 받기'가 꺼져 있어요.",
            );
        }
        let kind = v.get("kind").and_then(Value::as_str).unwrap_or("");
        // 청크는 분당 개수 제한에서 빼고(전송 시작 횟수와 크기 상한으로 제한한다), 나머지는 분당 60개.
        if kind == "place_cancel" {
            self.paste_cancel.store(true, Ordering::SeqCst);
            return result(req, "ok", "취소했어요.");
        }
        if !matches!(kind, "image_chunk" | "file_chunk") && !self.rate_ok() {
            return result(req, "rate", "너무 자주 보냈어요. 잠시 뒤에 다시 해 주세요.");
        }
        match kind {
            "image_begin" | "file_begin" => self.xfer_begin(device, req, v, kind == "file_begin"),
            "image_chunk" | "file_chunk" => self.xfer_chunk(device, req, v),
            "image_end" | "file_end" => self.xfer_end(device, req, v),
            "image_paste" => self.paste(req, v),
            "image_place" => self.place(device, req, v),
            "clip_text" | "type_text" => {
                if !self.backend.clip_supported() {
                    return result(
                        req,
                        "unsupported",
                        "이 노트북은 클립보드·입력을 지원하지 않아요.",
                    );
                }
                let t = v.get("text").and_then(Value::as_str).unwrap_or("");
                if !valid_text(t) {
                    return result(req, "invalid", "보낼 수 없는 글이에요.");
                }
                let ok = if kind == "clip_text" {
                    self.backend.clip_text(t)
                } else {
                    self.backend.type_text(t)
                };
                if ok {
                    let m = if kind == "clip_text" {
                        "노트북 클립보드에 넣었어요."
                    } else {
                        "노트북에 입력했어요."
                    };
                    result(req, "ok", m)
                } else {
                    result(req, "failed", "노트북이 받지 못했어요.")
                }
            }
            "image_clip" | "image_file" => {
                if kind == "image_clip" && !self.backend.clip_supported() {
                    return result(
                        req,
                        "unsupported",
                        "이 노트북은 그림 클립보드를 지원하지 않아요.",
                    );
                }
                let Some(png) = v
                    .get("png")
                    .and_then(Value::as_str)
                    .filter(|s| s.len() <= MAX_PNG_BYTES * 2)
                    .and_then(|s| STANDARD.decode(s).ok())
                    .filter(|b| valid_png(b))
                else {
                    return result(req, "invalid", "보낼 수 없는 그림이에요.");
                };
                if kind == "image_clip" {
                    if self.backend.clip_png(&png) {
                        result(req, "ok", "노트북 클립보드에 그림을 넣었어요.")
                    } else {
                        result(req, "failed", "노트북이 받지 못했어요.")
                    }
                } else {
                    let seq = self.file_seq.fetch_add(1, Ordering::Relaxed);
                    let ms = std::time::SystemTime::now()
                        .duration_since(std::time::UNIX_EPOCH)
                        .map(|d| d.as_millis())
                        .unwrap_or(0);
                    let name = format!("linkbridge-{ms}-{seq}.png");
                    match self.backend.save_png(&name, &png) {
                        Ok(folder) => result(
                            req,
                            "ok",
                            &format!("노트북의 '{folder}' 폴더에 저장했어요."),
                        ),
                        Err(_) => result(req, "failed", "노트북에 저장하지 못했어요."),
                    }
                }
            }
            _ => result(req, "invalid", "알 수 없는 요청이에요."),
        }
    }
}

/// 큰 그림·파일: PNG(가로세로 [`MAX_IMAGE_SIDE`] 이하) 또는 JPEG 머리말을 본다. PNG면 true, JPEG면 false.
pub fn image_kind(b: &[u8]) -> Option<bool> {
    const SIG: [u8; 8] = [0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A];
    if b.len() >= 33 && b[..8] == SIG && &b[12..16] == b"IHDR" {
        let w = u32::from_be_bytes([b[16], b[17], b[18], b[19]]);
        let h = u32::from_be_bytes([b[20], b[21], b[22], b[23]]);
        return ((1..=MAX_IMAGE_SIDE).contains(&w) && (1..=MAX_IMAGE_SIDE).contains(&h))
            .then_some(true);
    }
    (b.len() >= 4 && b[..3] == [0xFF, 0xD8, 0xFF]).then_some(false)
}

fn hex_ok(s: &str) -> bool {
    s.len() == 64
        && s.bytes()
            .all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c))
}

fn hex_of(d: &[u8]) -> String {
    d.iter().map(|b| format!("{b:02x}")).collect()
}

fn with_next(mut v: Value, next: u32) -> Value {
    v["next"] = json!(next);
    v
}

impl QuickService {
    fn xfer_rate_ok(&self) -> bool {
        let now = Instant::now();
        let mut r = lock(&self.xfer_recent);
        while r
            .front()
            .is_some_and(|t| now.duration_since(*t) > Duration::from_secs(60))
        {
            r.pop_front();
        }
        if r.len() >= MAX_XFER_PER_MIN {
            return false;
        }
        r.push_back(now);
        true
    }

    fn xfer_begin(&self, device: &str, req: &str, v: &Value, is_file: bool) -> Value {
        let id = v.get("xfer").and_then(Value::as_str).unwrap_or("");
        let id_ok = !id.is_empty()
            && id.len() <= 64
            && id
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_');
        let size = v.get("size").and_then(Value::as_u64).unwrap_or(0) as usize;
        let count = v.get("count").and_then(Value::as_u64).unwrap_or(0);
        let chunk = v.get("chunk").and_then(Value::as_u64).unwrap_or(0) as usize;
        let sha = v.get("sha").and_then(Value::as_str).unwrap_or("");
        let cap = if is_file {
            MAX_FILE_BYTES
        } else {
            MAX_IMAGE_BYTES
        };
        if !id_ok
            || size == 0
            || size > cap
            || !(CHUNK_MIN..=CHUNK_MAX).contains(&chunk)
            || count != size.div_ceil(chunk) as u64
            || !hex_ok(sha)
        {
            return result(
                req,
                "invalid",
                "보낼 수 없는 파일이에요(크기·청크 정보가 맞지 않아요).",
            );
        }
        let mut name = String::new();
        let dest;
        if is_file {
            dest = Dest::File;
            let raw = v.get("name").and_then(Value::as_str).unwrap_or("");
            // 폰이 준 이름은 파일 이름 부분만 쓴다(폴더 구분·금지 글자·예약 이름 처리). 경로는 노트북이 정한다.
            let Some((stem, ext)) = crate::vault::sanitize_name(raw) else {
                return result(req, "invalid", "파일 이름을 쓸 수 없어요.");
            };
            if !FILE_EXTS.contains(&ext.to_lowercase().as_str()) {
                return result(
                    req,
                    "invalid",
                    "받을 수 없는 파일 종류예요(문서·그림 파일만 받아요).",
                );
            }
            name = format!("{stem}{ext}");
        } else {
            dest = match v.get("dest").and_then(Value::as_str) {
                Some("clip") => Dest::Clip,
                Some("file") => Dest::File,
                _ => return result(req, "invalid", "알 수 없는 요청이에요."),
            };
            if dest == Dest::Clip && !self.backend.clip_supported() {
                return result(
                    req,
                    "unsupported",
                    "이 노트북은 그림 클립보드를 지원하지 않아요.",
                );
            }
        }
        if !self.xfer_rate_ok() {
            return result(req, "rate", "너무 자주 보냈어요. 잠시 뒤에 다시 해 주세요.");
        }
        let mut x = lock(&self.xfer);
        if x.as_ref().is_some_and(|t| t.device != device) {
            return result(req, "busy", "노트북이 다른 폰의 전송을 받는 중이에요.");
        }
        let now = Instant::now();
        *x = Some(Xfer {
            device: device.to_string(),
            id: id.to_string(),
            is_file,
            dest,
            name,
            size,
            count: count as u32,
            chunk,
            sha: sha.to_string(),
            next: 0,
            buf: Vec::with_capacity(size),
            hasher: Sha256::new(),
            started: now,
            touched: now,
        });
        with_next(result(req, "ok", "받을 준비를 했어요."), 0)
    }

    fn xfer_chunk(&self, device: &str, req: &str, v: &Value) -> Value {
        let id = v.get("xfer").and_then(Value::as_str).unwrap_or("");
        let mut g = lock(&self.xfer);
        let Some(x) = g.as_mut().filter(|t| t.device == device && t.id == id) else {
            return result(
                req,
                "unknown",
                "전송이 끝났거나 시간이 지났어요. 처음부터 다시 보내 주세요.",
            );
        };
        let Some(idx) = v
            .get("idx")
            .and_then(Value::as_u64)
            .filter(|i| *i < x.count as u64)
        else {
            return result(req, "invalid", "청크 번호가 맞지 않아요.");
        };
        let idx = idx as u32;
        if idx < x.next {
            // 중복: 다시 쓰지 않고 정상으로 답한다.
            x.touched = Instant::now();
            return with_next(result(req, "ok", "이미 받았어요."), x.next);
        }
        if idx > x.next {
            return with_next(result(req, "missing", "빠진 청크가 있어요."), x.next);
        }
        let want = if idx + 1 == x.count {
            x.size - (x.count as usize - 1) * x.chunk
        } else {
            x.chunk
        };
        let data = v
            .get("data")
            .and_then(Value::as_str)
            .filter(|s| s.len() <= CHUNK_MAX * 4 / 3 + 8)
            .and_then(|s| STANDARD.decode(s).ok());
        let Some(data) = data.filter(|d| d.len() == want) else {
            return with_next(result(req, "invalid", "청크 크기가 맞지 않아요."), x.next);
        };
        let csha = v.get("csha").and_then(Value::as_str).unwrap_or("");
        if hex_of(&Sha256::digest(&data)) != csha {
            return with_next(
                result(req, "bad_hash", "청크가 전달 중에 달라졌어요."),
                x.next,
            );
        }
        x.hasher.update(&data);
        x.buf.extend_from_slice(&data);
        x.next += 1;
        x.touched = Instant::now();
        with_next(result(req, "ok", "받았어요."), x.next)
    }

    fn xfer_end(&self, device: &str, req: &str, v: &Value) -> Value {
        let id = v.get("xfer").and_then(Value::as_str).unwrap_or("");
        let x = {
            let mut g = lock(&self.xfer);
            match g.as_ref() {
                Some(t) if t.device == device && t.id == id => {
                    if t.next != t.count {
                        return with_next(result(req, "missing", "빠진 청크가 있어요."), t.next);
                    }
                    g.take()
                }
                _ => None,
            }
        };
        let Some(x) = x else {
            return result(
                req,
                "unknown",
                "전송이 끝났거나 시간이 지났어요. 처음부터 다시 보내 주세요.",
            );
        };
        if x.buf.len() != x.size || hex_of(&x.hasher.finalize()) != x.sha {
            return result(
                req,
                "bad_hash",
                "내용이 전달 중에 달라졌어요. 다시 보내 주세요.",
            );
        }
        let kind = image_kind(&x.buf);
        if !x.is_file && kind.is_none() {
            return result(req, "invalid", "보낼 수 없는 그림이에요.");
        }
        if x.is_file {
            return match self.backend.save_file(&x.name, &x.buf) {
                Ok(folder) => result(
                    req,
                    "ok",
                    &format!("노트북의 '{folder}' 폴더에 저장했어요."),
                ),
                Err(_) => result(req, "failed", "노트북에 저장하지 못했어요."),
            };
        }
        match x.dest {
            Dest::Clip => {
                if kind != Some(true) {
                    return result(req, "invalid", "클립보드에는 PNG 그림만 넣을 수 있어요.");
                }
                if self.backend.clip_png(&x.buf) {
                    result(req, "ok", "노트북 클립보드에 그림을 넣었어요.")
                } else {
                    result(req, "failed", "노트북이 받지 못했어요.")
                }
            }
            Dest::File => {
                let seq = self.file_seq.fetch_add(1, Ordering::Relaxed);
                let ms = std::time::SystemTime::now()
                    .duration_since(std::time::UNIX_EPOCH)
                    .map(|d| d.as_millis())
                    .unwrap_or(0);
                let ext = if kind == Some(true) { "png" } else { "jpg" };
                match self
                    .backend
                    .save_png(&format!("linkbridge-{ms}-{seq}.{ext}"), &x.buf)
                {
                    Ok(folder) => result(
                        req,
                        "ok",
                        &format!("노트북의 '{folder}' 폴더에 저장했어요."),
                    ),
                    Err(_) => result(req, "failed", "노트북에 저장하지 못했어요."),
                }
            }
        }
    }

    /// 서명 PNG를 클립보드에 넣고 카운트다운(화면 표시, 취소 가능) 뒤 Ctrl+V를 보낸다. 별도 허용 스위치가 필요하다.
    fn paste(&self, req: &str, v: &Value) -> Value {
        if !self.backend.paste_supported() || !self.backend.clip_supported() {
            return result(
                req,
                "unsupported",
                "이 노트북은 붙여넣기까지 하기를 지원하지 않아요.",
            );
        }
        if !self.paste_enabled() {
            return result(
                req,
                "disabled",
                "노트북에서 '폰이 붙여넣기(Ctrl+V)까지 누르도록 허용'이 꺼져 있어요.",
            );
        }
        let Some(png) = v
            .get("png")
            .and_then(Value::as_str)
            .filter(|s| s.len() <= MAX_PNG_BYTES * 2)
            .and_then(|s| STANDARD.decode(s).ok())
            .filter(|b| valid_png(b))
        else {
            return result(req, "invalid", "보낼 수 없는 그림이에요.");
        };
        let pos = v
            .get("pos")
            .and_then(Value::as_u64)
            .unwrap_or(1)
            .clamp(1, 20);
        let of = v
            .get("of")
            .and_then(Value::as_u64)
            .unwrap_or(1)
            .clamp(pos, 20);
        if self.paste_busy.swap(true, Ordering::SeqCst) {
            return result(req, "busy", "이미 붙여넣기를 준비하는 중이에요.");
        }
        let _busy = FlagGuard(&self.paste_busy);
        self.paste_cancel.store(false, Ordering::SeqCst);
        let out = if !self.backend.clip_png(&png) {
            result(req, "failed", "노트북이 받지 못했어요.")
        } else if self.backend.countdown_paste(
            PASTE_SECS,
            &format!("서명 붙여넣기 {pos}/{of}"),
            &self.paste_cancel,
        ) {
            result(req, "ok", "붙여넣었어요.")
        } else {
            result(
                req,
                "cancelled",
                "노트북에서 취소했어요. 그림은 클립보드에 있어요.",
            )
        };
        out
    }
}

impl QuickService {
    /// 서명 자동 위치: 클립보드에 그림 → 십자 커서로 클릭 기다림 → 카운트다운 → Ctrl+V, `of`번 되풀이.
    /// 기존 붙여넣기 스위치와 3초 카운트다운을 그대로 쓴다. 단계마다 폰에 진행 상태(`place_click`/`place_count`, next=번호)를 보낸다.
    fn place(&self, device: &str, req: &str, v: &Value) -> Value {
        if !self.backend.paste_supported()
            || !self.backend.clip_supported()
            || !self.backend.pick_supported()
        {
            return result(
                req,
                "unsupported",
                "이 노트북은 놓을 곳 고르기를 지원하지 않아요(Windows만).",
            );
        }
        if !self.paste_enabled() {
            return result(
                req,
                "disabled",
                "노트북에서 '폰이 붙여넣기(Ctrl+V)까지 누르도록 허용'이 꺼져 있어요.",
            );
        }
        let Some(png) = v
            .get("png")
            .and_then(Value::as_str)
            .filter(|s| s.len() <= MAX_PNG_BYTES * 2)
            .and_then(|s| STANDARD.decode(s).ok())
            .filter(|b| valid_png(b))
        else {
            return result(req, "invalid", "보낼 수 없는 그림이에요.");
        };
        let of = v
            .get("of")
            .and_then(Value::as_u64)
            .unwrap_or(1)
            .clamp(1, u64::from(place::MAX_PLACES)) as u32;
        if self.paste_busy.swap(true, Ordering::SeqCst) {
            return result(req, "busy", "이미 붙여넣기를 준비하는 중이에요.");
        }
        let _busy = FlagGuard(&self.paste_busy);
        self.paste_cancel.store(false, Ordering::SeqCst);
        let progress = |status: &str, pos: u32, msg: &str| {
            let mut r = result(req, status, msg);
            r["next"] = json!(pos);
            r["of"] = json!(of);
            self.sink.send_ctl(
                device,
                MsgType::QuickResult,
                Message::Other(MsgType::QuickResult, r),
            );
        };
        let mut m = place::PlaceMachine::new(of);
        let mut act = m.step(place::Event::Start);
        while !m.finished() {
            let ev = match act {
                place::Action::ShowCrosshair { pos } => {
                    if !self.backend.clip_png(&png) {
                        return result(req, "failed", "노트북이 받지 못했어요.");
                    }
                    progress(
                        "place_click",
                        pos,
                        &format!(
                            "노트북 화면에서 {pos}/{of}번째 놓을 곳을 클릭하세요(ESC로 취소)."
                        ),
                    );
                    match self.backend.pick_click(
                        &format!("서명 놓을 곳 클릭 {pos}/{of}"),
                        &self.paste_cancel,
                        PLACE_CLICK_WAIT,
                    ) {
                        Pick::Clicked => place::Event::Clicked,
                        Pick::Esc => place::Event::Esc,
                        Pick::Timeout => place::Event::ClickTimeout,
                        Pick::Cancelled | Pick::Unsupported => place::Event::PhoneCancel,
                    }
                }
                place::Action::StartCountdown { pos } => {
                    progress(
                        "place_count",
                        pos,
                        &format!("{pos}/{of}번째: {PASTE_SECS}초 뒤 붙여넣어요."),
                    );
                    if self.backend.countdown_paste(
                        PASTE_SECS,
                        &format!("서명 붙여넣기 {pos}/{of}"),
                        &self.paste_cancel,
                    ) {
                        // countdown_paste가 Ctrl+V까지 보냈다.
                        place::Event::CountdownDone
                    } else {
                        place::Event::CountdownCancelled
                    }
                }
                place::Action::Paste { .. } => place::Event::Pasted,
                place::Action::Finish | place::Action::None => break,
            };
            act = m.step(ev);
            // 카운트다운이 이미 붙여넣었으므로 Paste 동작은 곧바로 완료로 이어 준다.
            if let place::Action::Paste { .. } = act {
                act = m.step(place::Event::Pasted);
            }
        }
        let n = m.pasted();
        match m.phase() {
            place::Phase::Done => result(req, "ok", &format!("{n}곳에 붙여넣었어요.")),
            place::Phase::TimedOut => result(
                req,
                "cancelled",
                &format!("클릭이 없어 멈췄어요. {n}곳에 붙여넣었어요."),
            ),
            _ => result(
                req,
                "cancelled",
                &format!("취소했어요. {n}곳에 붙여넣었어요."),
            ),
        }
    }
}

/// 연결 스레드를 막지 않는 처리기(OS 호출이 오래 걸릴 수 있어 요청마다 스레드 하나).
pub struct QuickHandler(pub Arc<QuickService>);

impl FrameHandler for QuickHandler {
    fn on_frame(&self, device_id: &str, t: MsgType, f: Flags, _rid: u64, m: &Message) -> bool {
        if t != MsgType::QuickSend {
            return false;
        }
        let Message::Other(_, v) = m else {
            return true;
        };
        if f.is_response() {
            return true;
        }
        let svc = self.0.clone();
        let (d, v) = (device_id.to_string(), v.clone());
        let _ = std::thread::Builder::new()
            .name("lb-quick".into())
            .spawn(move || {
                if let Some(r) = svc.process(&d, &v) {
                    svc.sink.send_ctl(
                        &d,
                        MsgType::QuickResult,
                        Message::Other(MsgType::QuickResult, r),
                    );
                }
            });
        true
    }

    fn features(&self) -> Vec<String> {
        let mut v = vec!["quick_file".to_string(), "quick_image".to_string()];
        if self.0.backend.pick_supported() && self.0.backend.paste_supported() {
            v.push("quick_place".to_string());
        }
        if self.0.backend.clip_supported() {
            v.push("quick_clip".to_string());
        }
        if self.0.backend.paste_supported() {
            v.push("quick_paste".to_string());
        }
        v
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[derive(Default)]
    struct Fake {
        calls: Mutex<Vec<String>>,
        clip: bool,
        cancel_paste: bool,
        pick: bool,
        picks: Mutex<Vec<Pick>>,
    }
    impl QuickBackend for Fake {
        fn pick_supported(&self) -> bool {
            self.pick
        }
        fn pick_click(&self, label: &str, _c: &AtomicBool, _t: Duration) -> Pick {
            lock(&self.calls).push(format!("pick:{label}"));
            let mut p = lock(&self.picks);
            if p.is_empty() {
                Pick::Timeout
            } else {
                p.remove(0)
            }
        }
        fn clip_supported(&self) -> bool {
            self.clip
        }
        fn clip_text(&self, t: &str) -> bool {
            lock(&self.calls).push(format!("clip:{t}"));
            true
        }
        fn type_text(&self, t: &str) -> bool {
            lock(&self.calls).push(format!("type:{t}"));
            true
        }
        fn clip_png(&self, p: &[u8]) -> bool {
            lock(&self.calls).push(format!("png:{}", p.len()));
            true
        }
        fn save_png(&self, n: &str, p: &[u8]) -> Result<String, String> {
            lock(&self.calls).push(format!("save:{}:{}", n.starts_with("linkbridge-"), p.len()));
            Ok("LinkBridge".into())
        }
        fn save_file(&self, n: &str, p: &[u8]) -> Result<String, String> {
            lock(&self.calls).push(format!("file:{n}:{}", p.len()));
            Ok("LinkBridge".into())
        }
        fn paste_supported(&self) -> bool {
            self.clip
        }
        fn countdown_paste(&self, _s: u32, label: &str, cancel: &AtomicBool) -> bool {
            lock(&self.calls).push(format!("paste:{label}"));
            !cancel.load(Ordering::SeqCst) && !self.cancel_paste
        }
    }
    struct NoSink;
    impl Sink for NoSink {
        fn send_ctl(&self, _d: &str, _t: MsgType, _m: Message) -> bool {
            true
        }
        fn send_data(&self, _d: &str, _b: Vec<u8>) -> bool {
            true
        }
        fn set_fast(&self, _on: bool) {}
    }

    fn svc(on: bool, clip: bool) -> (Arc<QuickService>, Arc<Fake>) {
        let f = Arc::new(Fake {
            clip,
            ..Default::default()
        });
        (QuickService::new(f.clone(), Arc::new(NoSink), on), f)
    }

    fn png(w: u32, h: u32, extra: usize) -> Vec<u8> {
        let mut b = vec![0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13];
        b.extend_from_slice(b"IHDR");
        b.extend_from_slice(&w.to_be_bytes());
        b.extend_from_slice(&h.to_be_bytes());
        b.extend_from_slice(&[8, 6, 0, 0, 0, 0, 0, 0, 0]);
        b.extend(vec![0u8; extra]);
        b
    }

    fn status(s: &QuickService, v: Value) -> String {
        s.process("d1", &v).unwrap()["status"]
            .as_str()
            .unwrap()
            .to_string()
    }

    #[test]
    fn same_request_in_flight_is_not_run_twice() {
        let (s, f) = svc(true, true);
        lock(&s.inflight).push(("d1".into(), "a".into()));
        assert_eq!(
            status(&s, json!({"req":"a","kind":"clip_text","text":"x"})),
            "busy"
        );
        assert!(lock(&f.calls).is_empty());
        lock(&s.inflight).clear();
        assert_eq!(
            status(&s, json!({"req":"a","kind":"clip_text","text":"x"})),
            "ok"
        );
        assert!(lock(&s.inflight).is_empty(), "끝나면 표시가 지워진다");
    }

    #[test]
    fn paste_busy_flag_is_released_on_panic() {
        let flag = AtomicBool::new(true);
        let r = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            let _g = FlagGuard(&flag);
            panic!("boom");
        }));
        assert!(r.is_err());
        assert!(!flag.load(Ordering::SeqCst));
    }

    #[test]
    fn off_by_default_touches_nothing() {
        let (s, f) = svc(false, true);
        assert_eq!(
            status(&s, json!({"req":"a","kind":"type_text","text":"hi"})),
            "disabled"
        );
        assert!(lock(&f.calls).is_empty());
    }

    #[test]
    fn text_kinds_and_validation() {
        let (s, f) = svc(true, true);
        assert_eq!(
            status(&s, json!({"req":"a","kind":"clip_text","text":"안녕"})),
            "ok"
        );
        assert_eq!(
            status(&s, json!({"req":"b","kind":"type_text","text":"줄\n바꿈"})),
            "ok"
        );
        assert_eq!(
            status(&s, json!({"req":"c","kind":"type_text","text":"a\u{7}b"})),
            "invalid"
        );
        assert_eq!(
            status(&s, json!({"req":"d","kind":"type_text","text":""})),
            "invalid"
        );
        let long = "가".repeat(MAX_TEXT_CHARS + 1);
        assert_eq!(
            status(&s, json!({"req":"e","kind":"clip_text","text":long})),
            "invalid"
        );
        assert_eq!(status(&s, json!({"req":"f","kind":"zzz"})), "invalid");
        assert_eq!(lock(&f.calls).len(), 2);
    }

    #[test]
    fn same_req_runs_once() {
        let (s, f) = svc(true, true);
        let v = json!({"req":"a","kind":"type_text","text":"x"});
        assert_eq!(status(&s, v.clone()), "ok");
        assert_eq!(status(&s, v), "ok");
        assert_eq!(lock(&f.calls).len(), 1);
    }

    #[test]
    fn bad_req_gets_no_answer() {
        let (s, _) = svc(true, true);
        assert!(s
            .process("d", &json!({"kind":"clip_text","text":"x"}))
            .is_none());
        assert!(s
            .process("d", &json!({"req":"a b","kind":"clip_text","text":"x"}))
            .is_none());
    }

    #[test]
    fn unsupported_os_still_saves_files() {
        let (s, f) = svc(true, false);
        assert_eq!(
            status(&s, json!({"req":"a","kind":"type_text","text":"x"})),
            "unsupported"
        );
        assert_eq!(
            status(
                &s,
                json!({"req":"b","kind":"image_clip","png":STANDARD.encode(png(10,10,0))})
            ),
            "unsupported"
        );
        assert_eq!(
            status(
                &s,
                json!({"req":"c","kind":"image_file","png":STANDARD.encode(png(10,10,0))})
            ),
            "ok"
        );
        assert_eq!(lock(&f.calls).len(), 1);
    }

    #[test]
    fn png_checks() {
        assert!(valid_png(&png(300, 100, 10)));
        assert!(!valid_png(&png(0, 100, 0)));
        assert!(!valid_png(&png(4001, 10, 0)));
        assert!(!valid_png(&png(10, 10, MAX_PNG_BYTES)));
        let mut bad = png(10, 10, 0);
        bad[1] = b'X';
        assert!(!valid_png(&bad));
        assert!(!valid_png(b"\x89PNG"));
        let (s, _) = svc(true, true);
        assert_eq!(
            status(&s, json!({"req":"a","kind":"image_file","png":"!!!"})),
            "invalid"
        );
    }

    #[test]
    fn rate_limit_per_minute() {
        let (s, _) = svc(true, true);
        for i in 0..MAX_PER_MIN {
            assert_eq!(
                status(
                    &s,
                    json!({"req":format!("r{i}"),"kind":"clip_text","text":"x"})
                ),
                "ok"
            );
        }
        assert_eq!(
            status(&s, json!({"req":"zz","kind":"clip_text","text":"x"})),
            "rate"
        );
    }

    #[test]
    fn features_depend_on_os_support() {
        let (s, _) = svc(true, false);
        assert_eq!(
            QuickHandler(s).features(),
            vec!["quick_file".to_string(), "quick_image".to_string()]
        );
        let (s, _) = svc(true, true);
        assert_eq!(QuickHandler(s).features().len(), 4);
    }

    fn real_png(total: usize) -> Vec<u8> {
        png(100, 100, total.saturating_sub(33))
    }

    fn sha_of(b: &[u8]) -> String {
        hex_of(&Sha256::digest(b))
    }

    fn st(s: &QuickService, v: Value) -> Value {
        s.process("d1", &v).unwrap()
    }

    fn begin(s: &QuickService, req: &str, kind: &str, data: &[u8], extra: Value) -> Value {
        let chunk = 10_000usize;
        let mut v = json!({"req":req,"kind":kind,"xfer":"x1","size":data.len(),
            "count":data.len().div_ceil(chunk),"chunk":chunk,"sha":sha_of(data)});
        for (k, val) in extra.as_object().unwrap() {
            v[k] = val.clone();
        }
        st(s, v)
    }

    fn send_chunk(s: &QuickService, req: &str, data: &[u8], idx: usize) -> Value {
        let chunk = 10_000usize;
        let part = &data[idx * chunk..data.len().min((idx + 1) * chunk)];
        st(
            s,
            json!({"req":req,"kind":"image_chunk","xfer":"x1","idx":idx,
                "data":STANDARD.encode(part),"csha":sha_of(part)}),
        )
    }

    #[test]
    fn chunked_image_to_file_and_clip() {
        let (s, f) = svc(true, true);
        let data = real_png(25_000);
        assert_eq!(
            begin(&s, "b", "image_begin", &data, json!({"dest":"file"}))["status"],
            "ok"
        );
        for i in 0..3 {
            let r = send_chunk(&s, &format!("c{i}"), &data, i);
            assert_eq!(r["status"], "ok");
            assert_eq!(r["next"], i as u64 + 1);
        }
        assert_eq!(
            st(&s, json!({"req":"e","kind":"image_end","xfer":"x1"}))["status"],
            "ok"
        );
        assert!(lock(&f.calls)[0].starts_with("save:true:25000"));
        // 같은 end 요청이 다시 와도 한 번만 저장
        assert_eq!(
            st(&s, json!({"req":"e","kind":"image_end","xfer":"x1"}))["status"],
            "ok"
        );
        assert_eq!(lock(&f.calls).len(), 1);
        // 클립보드
        assert_eq!(
            begin(&s, "b2", "image_begin", &data, json!({"dest":"clip"}))["status"],
            "ok"
        );
        for i in 0..3 {
            send_chunk(&s, &format!("d{i}"), &data, i);
        }
        assert_eq!(
            st(&s, json!({"req":"e2","kind":"image_end","xfer":"x1"}))["status"],
            "ok"
        );
        assert_eq!(lock(&f.calls)[1], "png:25000");
    }

    #[test]
    fn chunk_order_duplicate_hash_and_missing() {
        let (s, f) = svc(true, true);
        let data = real_png(25_000);
        begin(&s, "b", "image_begin", &data, json!({"dest":"file"}));
        assert_eq!(send_chunk(&s, "c2", &data, 2)["status"], "missing");
        assert_eq!(send_chunk(&s, "c0", &data, 0)["status"], "ok");
        let dup = send_chunk(&s, "c0b", &data, 0);
        assert_eq!(
            (dup["status"].as_str(), dup["next"].as_u64()),
            (Some("ok"), Some(1))
        );
        // 해시가 틀린 청크
        let bad = st(
            &s,
            json!({"req":"cb","kind":"image_chunk","xfer":"x1","idx":1,
            "data":STANDARD.encode(&data[10_000..20_000]),"csha":sha_of(b"x")}),
        );
        assert_eq!(bad["status"], "bad_hash");
        // 끝내기는 청크가 다 오기 전엔 거절
        assert_eq!(
            st(&s, json!({"req":"e","kind":"image_end","xfer":"x1"}))["status"],
            "missing"
        );
        assert_eq!(send_chunk(&s, "c1", &data, 1)["status"], "ok");
        assert_eq!(send_chunk(&s, "c2b", &data, 2)["status"], "ok");
        assert_eq!(
            st(&s, json!({"req":"e2","kind":"image_end","xfer":"x1"}))["status"],
            "ok"
        );
        assert_eq!(lock(&f.calls).len(), 1);
    }

    #[test]
    fn whole_hash_mismatch_and_bad_header_rejected() {
        let (s, f) = svc(true, true);
        let data = real_png(12_000);
        let mut wrong = data.clone();
        wrong[100] ^= 1;
        // 선언한 해시(wrong)와 다른 내용을 보냄
        begin(&s, "b", "image_begin", &wrong, json!({"dest":"file"}));
        for i in 0..2 {
            send_chunk(&s, &format!("c{i}"), &data, i);
        }
        assert_eq!(
            st(&s, json!({"req":"e","kind":"image_end","xfer":"x1"}))["status"],
            "bad_hash"
        );
        // PNG가 아닌 내용
        let junk = vec![7u8; 12_000];
        begin(&s, "b2", "image_begin", &junk, json!({"dest":"file"}));
        for i in 0..2 {
            send_chunk(&s, &format!("k{i}"), &junk, i);
        }
        assert_eq!(
            st(&s, json!({"req":"e2","kind":"image_end","xfer":"x1"}))["status"],
            "invalid"
        );
        assert!(lock(&f.calls).is_empty());
    }

    #[test]
    fn begin_limits_and_unknown_xfer() {
        let (s, _) = svc(true, true);
        let big = vec![0u8; MAX_IMAGE_BYTES + 1];
        let mut v = json!({"req":"a","kind":"image_begin","xfer":"x","dest":"file","size":big.len(),
            "count":big.len().div_ceil(10_000),"chunk":10_000,"sha":sha_of(&big)});
        assert_eq!(st(&s, v.clone())["status"], "invalid");
        v["size"] = json!(100);
        v["count"] = json!(5);
        assert_eq!(st(&s, v.clone())["status"], "invalid");
        v["chunk"] = json!(100);
        v["count"] = json!(1);
        assert_eq!(st(&s, v)["status"], "invalid");
        assert_eq!(
            st(
                &s,
                json!({"req":"z","kind":"image_chunk","xfer":"nope","idx":0})
            )["status"],
            "unknown"
        );
    }

    #[test]
    fn file_transfer_flattens_name_and_limits_extension() {
        let (s, f) = svc(true, false);
        let data = b"hello docx".to_vec();
        let r = begin(
            &s,
            "a",
            "file_begin",
            &data,
            json!({"name":"..\\..\\evil.exe"}),
        );
        assert_eq!(r["status"], "invalid");
        let r = begin(
            &s,
            "b",
            "file_begin",
            &data,
            json!({"name":"../../report.docx"}),
        );
        assert_eq!(r["status"], "ok");
        let r = st(
            &s,
            json!({"req":"c","kind":"image_chunk","xfer":"x1","idx":0,
            "data":STANDARD.encode(&data),"csha":sha_of(&data)}),
        );
        assert_eq!(r["status"], "ok");
        assert_eq!(
            st(&s, json!({"req":"e","kind":"file_end","xfer":"x1"}))["status"],
            "ok"
        );
        assert_eq!(lock(&f.calls)[0], "file:report.docx:10");
    }

    #[test]
    fn transfer_off_when_disabled_and_idle_cleanup() {
        let (s, _) = svc(false, true);
        let data = real_png(12_000);
        assert_eq!(
            begin(&s, "b", "image_begin", &data, json!({"dest":"file"}))["status"],
            "disabled"
        );
        s.set_enabled(true);
        begin(&s, "b2", "image_begin", &data, json!({"dest":"file"}));
        assert!(s.view().xfer_active);
        lock(&s.xfer).as_mut().unwrap().touched =
            Instant::now() - XFER_IDLE - Duration::from_secs(1);
        assert!(!s.view().xfer_active);
        assert_eq!(send_chunk(&s, "c", &data, 0)["status"], "unknown");
    }

    #[test]
    fn paste_needs_its_own_switch_and_can_cancel() {
        let (s, f) = svc(true, true);
        let p = STANDARD.encode(png(50, 20, 10));
        let v = json!({"req":"p1","kind":"image_paste","png":p,"pos":2,"of":3});
        assert_eq!(st(&s, v)["status"], "disabled");
        assert!(lock(&f.calls).is_empty());
        s.set_paste_enabled(true);
        let r = st(
            &s,
            json!({"req":"p2","kind":"image_paste","png":p,"pos":2,"of":3}),
        );
        assert_eq!(r["status"], "ok");
        assert_eq!(lock(&f.calls)[1], "paste:서명 붙여넣기 2/3");
        let (s2, _) = svc(true, false);
        s2.set_paste_enabled(true);
        assert_eq!(
            st(&s2, json!({"req":"p3","kind":"image_paste","png":p}))["status"],
            "unsupported"
        );
        let f3 = Arc::new(Fake {
            clip: true,
            cancel_paste: true,
            ..Default::default()
        });
        let s3 = QuickService::new(f3, Arc::new(NoSink), true);
        s3.set_paste_enabled(true);
        assert_eq!(
            st(&s3, json!({"req":"p4","kind":"image_paste","png":p}))["status"],
            "cancelled"
        );
        assert_eq!(
            st(&s3, json!({"req":"p5","kind":"image_paste","png":"!!"}))["status"],
            "invalid"
        );
    }

    fn place_svc(picks: Vec<Pick>, paste_on: bool) -> (Arc<QuickService>, Arc<Fake>) {
        let f = Arc::new(Fake {
            clip: true,
            pick: true,
            picks: Mutex::new(picks),
            ..Default::default()
        });
        let s = QuickService::new(f.clone(), Arc::new(NoSink), true);
        s.set_paste_enabled(paste_on);
        (s, f)
    }

    fn place_req(id: &str, of: u32) -> Value {
        use base64::engine::general_purpose::STANDARD;
        json!({"req":id,"kind":"image_place","png":STANDARD.encode(png(10, 10, 0)),"of":of})
    }

    #[test]
    fn place_needs_paste_switch_and_pastes_each_click() {
        let (s, f) = place_svc(vec![Pick::Clicked, Pick::Clicked], false);
        let r = s.process("d", &place_req("a1", 2)).unwrap();
        assert_eq!(r["status"], "disabled");
        assert!(lock(&f.calls).iter().all(|c| !c.starts_with("pick:")));
        s.set_paste_enabled(true);
        let r = s.process("d", &place_req("a2", 2)).unwrap();
        assert_eq!(r["status"], "ok", "{r}");
        let c = lock(&f.calls).clone();
        assert_eq!(c.iter().filter(|x| x.starts_with("png:")).count(), 2);
        assert_eq!(c.iter().filter(|x| x.starts_with("paste:")).count(), 2);
        assert!(c.iter().any(|x| x.contains("1/2")) && c.iter().any(|x| x.contains("2/2")));
    }

    #[test]
    fn place_esc_and_timeout_stop_and_report_partial() {
        let (s, f) = place_svc(vec![Pick::Clicked, Pick::Esc], true);
        let r = s.process("d", &place_req("b1", 3)).unwrap();
        assert_eq!(r["status"], "cancelled");
        assert!(r["message"].as_str().unwrap().contains("1곳"));
        assert_eq!(
            lock(&f.calls)
                .iter()
                .filter(|x| x.starts_with("paste:"))
                .count(),
            1
        );
        let (s, _) = place_svc(vec![], true);
        let r = s.process("d", &place_req("b2", 1)).unwrap();
        assert_eq!(r["status"], "cancelled");
        assert!(r["message"].as_str().unwrap().contains("클릭이 없어"));
    }

    #[test]
    fn place_rejects_bad_png_and_unsupported_backend() {
        let (s, _) = place_svc(vec![], true);
        let r = s
            .process("d", &json!({"req":"c1","kind":"image_place","png":"!!"}))
            .unwrap();
        assert_eq!(r["status"], "invalid");
        let (s2, _) = svc(true, true);
        s2.set_paste_enabled(true);
        let r = s2.process("d", &place_req("c2", 1)).unwrap();
        assert_eq!(r["status"], "unsupported");
        let h = QuickHandler(s2);
        assert!(!h.features().contains(&"quick_place".to_string()));
    }
}
