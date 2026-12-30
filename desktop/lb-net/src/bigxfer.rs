//! 큰 파일 전송(규격 2.30): 빠른 전달·보내기 전 검사·금고의 20 MiB 한도를 없앤 이어받기 청크 전송(최대 2 GiB)과,
//! 노트북 -> 폰 "폰으로 보내기"(밀어 보내기, 폰이 수락하면 조각을 당겨 간다). 0x1401 BIG_REQ / 0x1402 BIG_RES / 0x1403 BIG_PUSH.
//!
//! 받는 쪽(폰 -> 노트북): `begin`(이름·크기·`xfer`) -> `chunk`(32 KiB, 오프셋 확인 응답 `next`) -> `end`(전체 SHA-256).
//! 임시 파일(`.partial/<해시>.part`)에 이어 쓰고, 끝에서 해시가 맞을 때만 새 이름으로 **이름 바꾸기(원자적)** 한다. 덮어쓰기 없음.
//! 같은 `xfer`로 다시 `begin`하면 받은 만큼(`next`)부터 이어 받는다(앱을 다시 켜도 임시 파일이 남아 있으면 이어진다, 24시간).
//! 안전: 노트북 허용 스위치(`BigBackend::enabled`)가 꺼져 있으면 아무것도 하지 않는다. 한 번에 하나(`busy`), 분당 10번, 남은 저장 공간 확인,
//! 실행 파일 확장자(이중 확장자 포함)·실행 파일 머리말 거절, 이름 평탄화.
use crate::blobs::{blocked_ext_message, looks_executable, safe_name, sha_hex};
use crate::link::FrameHandler;
use crate::screen_source::Sink;
use base64::{engine::general_purpose::STANDARD, Engine};
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::VecDeque;
use std::fs;
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant, SystemTime};

pub const FEATURE: &str = "quick_big";
pub const MAX_BIG: u64 = 2 * 1024 * 1024 * 1024;
pub const CHUNK: usize = 32 * 1024;
/// 남겨 둘 여유 공간(받을 크기에 더해서 확인한다).
pub const FREE_MARGIN: u64 = 256 * 1024 * 1024;
pub const MAX_BEGIN_PER_MIN: usize = 10;
/// 멈춘 전송이 "진행 중"으로 자리를 잡고 있는 시간(그 뒤에는 다른 전송이 시작할 수 있다).
pub const IDLE: Duration = Duration::from_secs(60);
pub const PART_KEEP: Duration = Duration::from_secs(24 * 3600);
pub const PUSH_TTL: Duration = Duration::from_secs(30 * 60);
pub const MAX_PUSH: usize = 4;

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

pub trait BigBackend: Send + Sync {
    /// 빠른 전달의 노트북 허용 스위치.
    fn enabled(&self) -> bool;
    /// 받은 파일을 놓는 폴더(다운로드\LinkBridge).
    fn dest_dir(&self) -> Option<PathBuf>;
    /// `dir`이 있는 디스크의 남은 바이트(모르면 None → 거절하지 않고 통과).
    fn free_bytes(&self, dir: &Path) -> Option<u64>;
}

struct Active {
    device: String,
    id: String,
    name: String,
    size: u64,
    part: PathBuf,
    written: u64,
    hasher: Sha256,
    touched: Instant,
}

struct PushItem {
    id: String,
    device: String,
    path: PathBuf,
    name: String,
    size: u64,
    mtime: Option<SystemTime>,
    sha: String,
    born: Instant,
}

#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
pub struct BigView {
    pub receiving: Option<(String, u64, u64)>,
    pub pushes: Vec<(String, String, u64)>,
    pub last: String,
}

pub struct BigService {
    backend: Arc<dyn BigBackend>,
    sink: Arc<dyn Sink>,
    active: Mutex<Option<Active>>,
    recent: Mutex<VecDeque<Instant>>,
    pushes: Mutex<Vec<PushItem>>,
    last: Mutex<String>,
}

fn req_of(v: &Value) -> String {
    v.get("req")
        .and_then(Value::as_str)
        .filter(|r| {
            !r.is_empty()
                && r.chars().count() <= 64
                && r.chars()
                    .all(|c| c.is_ascii_alphanumeric() || "-_:.".contains(c))
        })
        .unwrap_or("")
        .to_string()
}

fn id_ok(s: &str) -> bool {
    !s.is_empty()
        && s.len() <= 64
        && s.chars()
            .all(|c| c.is_ascii_alphanumeric() || "-_".contains(c))
}

fn new_id() -> String {
    let mut b = [0u8; 8];
    let _ = getrandom::getrandom(&mut b);
    b.iter().map(|x| format!("{x:02x}")).collect()
}

fn res(req: &str, status: &str, msg: &str) -> Value {
    json!({"req": req, "status": status, "message": msg})
}

fn part_key(device: &str, xfer: &str) -> String {
    sha_hex(format!("{device}|{xfer}").as_bytes())[..24].to_string()
}

impl BigService {
    pub fn new(backend: Arc<dyn BigBackend>, sink: Arc<dyn Sink>) -> Arc<Self> {
        Arc::new(BigService {
            backend,
            sink,
            active: Mutex::new(None),
            recent: Mutex::new(VecDeque::new()),
            pushes: Mutex::new(Vec::new()),
            last: Mutex::new(String::new()),
        })
    }

    pub fn view(&self) -> BigView {
        BigView {
            receiving: lock(&self.active)
                .as_ref()
                .map(|a| (a.name.clone(), a.written, a.size)),
            pushes: lock(&self.pushes)
                .iter()
                .map(|p| (p.id.clone(), p.name.clone(), p.size))
                .collect(),
            last: lock(&self.last).clone(),
        }
    }

    pub fn say(&self, s: &str) {
        *lock(&self.last) = s.to_string();
    }

    fn rate_ok(&self) -> bool {
        let now = Instant::now();
        let mut g = lock(&self.recent);
        while g
            .front()
            .is_some_and(|t| now.duration_since(*t) > Duration::from_secs(60))
        {
            g.pop_front();
        }
        if g.len() >= MAX_BEGIN_PER_MIN {
            return false;
        }
        g.push_back(now);
        true
    }

    /// 요청 하나를 처리하고 응답 본문을 돌려준다(응답이 필요 없으면 None).
    pub fn process(&self, device: &str, v: &Value) -> Option<Value> {
        let req = req_of(v);
        if req.is_empty() {
            return None;
        }
        let kind = v.get("kind").and_then(Value::as_str).unwrap_or("");
        if !self.backend.enabled()
            && matches!(kind, "big_begin" | "big_chunk" | "big_end" | "big_cancel")
        {
            return Some(res(
                &req,
                "disabled",
                "노트북에서 '폰이 보낸 글·그림 받기'가 꺼져 있어요. 노트북 앱에서 켜 주세요.",
            ));
        }
        Some(match kind {
            "big_begin" => self.begin(device, &req, v),
            "big_chunk" => self.chunk(device, &req, v),
            "big_end" => self.end(device, &req, v),
            "big_cancel" => self.cancel(device, &req, v),
            "pull" => self.pull(device, &req, v),
            "push_reply" => self.push_reply(device, &req, v),
            _ => res(&req, "invalid", "알 수 없는 요청이에요."),
        })
    }

    fn partial_dir(&self) -> Option<PathBuf> {
        Some(self.backend.dest_dir()?.join(".partial"))
    }

    fn sweep(&self, dir: &Path) {
        let Ok(rd) = fs::read_dir(dir) else {
            return;
        };
        for e in rd.flatten() {
            let old = e
                .metadata()
                .and_then(|m| m.modified())
                .ok()
                .and_then(|t| t.elapsed().ok())
                .is_some_and(|d| d > PART_KEEP);
            if old {
                let _ = fs::remove_file(e.path());
            }
        }
    }

    fn begin(&self, device: &str, req: &str, v: &Value) -> Value {
        let xfer = v.get("xfer").and_then(Value::as_str).unwrap_or("");
        let size = v.get("size").and_then(Value::as_u64).unwrap_or(0);
        let raw = v.get("name").and_then(Value::as_str).unwrap_or("");
        if !id_ok(xfer) || size == 0 || raw.is_empty() {
            return res(req, "invalid", "보낼 파일 정보가 올바르지 않아요.");
        }
        if size > MAX_BIG {
            return res(req, "too_large", "파일이 너무 커요(2 GB까지).");
        }
        let name = safe_name(raw, "받은파일");
        if let Some(m) = blocked_ext_message(&name, true) {
            return res(req, "blocked", &m);
        }
        let Some(dest) = self.backend.dest_dir() else {
            return res(req, "failed", "받을 폴더를 찾지 못했어요.");
        };
        let Some(pdir) = self.partial_dir() else {
            return res(req, "failed", "받을 폴더를 찾지 못했어요.");
        };
        {
            let g = lock(&self.active);
            if let Some(a) = g.as_ref() {
                let same = a.device == device && a.id == xfer;
                if !same && a.touched.elapsed() < IDLE {
                    return res(
                        req,
                        "busy",
                        "다른 파일을 받는 중이에요. 끝난 뒤 다시 보내 주세요.",
                    );
                }
            }
        }
        if !self.rate_ok() {
            return res(
                req,
                "rate_limited",
                "너무 자주 보냈어요. 잠시 뒤에 다시 해 주세요.",
            );
        }
        // 받는 폴더와 임시 폴더가 바로 가기(윈도 정션 포함)면 거절한다(다른 곳, 관리자 실행 때는 시스템 폴더에 쓰이지 않게).
        let linked = |p: &Path| {
            fs::symlink_metadata(p)
                .map(|m| m.file_type().is_symlink())
                .unwrap_or(true)
        };
        if fs::create_dir_all(&pdir).is_err() || linked(&dest) || linked(&pdir) {
            return res(req, "failed", "받을 폴더를 쓸 수 없어요.");
        }
        self.sweep(&pdir);
        let key = part_key(device, xfer);
        let part = pdir.join(format!("{key}.part"));
        let meta = pdir.join(format!("{key}.json"));
        // 이어받기: 이름·크기가 같은 임시 파일이 있으면 받은 만큼부터.
        let mut written = 0u64;
        let mut hasher = Sha256::new();
        let same_meta = fs::read(&meta)
            .ok()
            .and_then(|b| serde_json::from_slice::<Value>(&b).ok())
            .is_some_and(|m| {
                m.get("size").and_then(Value::as_u64) == Some(size)
                    && m.get("name").and_then(Value::as_str) == Some(name.as_str())
            });
        if same_meta {
            if let Ok(len) = fs::metadata(&part).map(|m| m.len()) {
                let keep = (len.min(size) / CHUNK as u64) * CHUNK as u64;
                if let Ok(f) = fs::OpenOptions::new().write(true).open(&part) {
                    let _ = f.set_len(keep);
                }
                if let Some(h) = hash_prefix(&part, keep) {
                    hasher = h;
                    written = keep;
                }
            }
        }
        if written == 0 {
            let free_need = size.saturating_add(FREE_MARGIN);
            if self
                .backend
                .free_bytes(&dest)
                .is_some_and(|free| free < free_need)
            {
                return res(
                    req,
                    "no_space",
                    "노트북의 저장 공간이 부족해요. 공간을 비운 뒤 다시 보내 주세요.",
                );
            }
            let _ = fs::remove_file(&part);
            if fs::File::create(&part).is_err() {
                return res(req, "failed", "임시 파일을 만들지 못했어요.");
            }
            let m = json!({"name": name, "size": size});
            let _ = fs::write(&meta, m.to_string());
        }
        *lock(&self.active) = Some(Active {
            device: device.to_string(),
            id: xfer.to_string(),
            name: name.clone(),
            size,
            part,
            written,
            hasher,
            touched: Instant::now(),
        });
        self.say(&format!("'{name}' 받는 중"));
        json!({"req": req, "status": "ok", "next": written, "chunk": CHUNK, "name": name})
    }

    fn chunk(&self, device: &str, req: &str, v: &Value) -> Value {
        let xfer = v.get("xfer").and_then(Value::as_str).unwrap_or("");
        let off = v.get("off").and_then(Value::as_u64);
        let Some(off) = off else {
            return res(req, "invalid", "위치가 없어요.");
        };
        let Some(data) = v
            .get("data")
            .and_then(Value::as_str)
            .filter(|s| s.len() <= CHUNK * 4 / 3 + 8)
            .and_then(|s| STANDARD.decode(s).ok())
        else {
            return res(req, "invalid", "조각을 읽지 못했어요.");
        };
        if data.is_empty() || data.len() > CHUNK {
            return res(req, "invalid", "조각 크기가 올바르지 않아요.");
        }
        if let Some(c) = v.get("csha").and_then(Value::as_str) {
            if !c.eq_ignore_ascii_case(&sha_hex(&data)) {
                return res(req, "bad_hash", "조각이 깨졌어요. 다시 보내 주세요.");
            }
        }
        let mut g = lock(&self.active);
        let Some(a) = g.as_mut().filter(|a| a.device == device && a.id == xfer) else {
            return res(req, "gone", "이 전송은 이미 끝났거나 취소됐어요.");
        };
        a.touched = Instant::now();
        if off != a.written {
            // 이미 받은 조각이 다시 오거나(응답 분실) 건너뛰면 지금 위치를 알려 준다.
            return json!({"req": req, "status": "offset", "next": a.written});
        }
        if a.written + data.len() as u64 > a.size {
            return res(req, "invalid", "크기를 넘었어요.");
        }
        let wr = fs::OpenOptions::new()
            .write(true)
            .open(&a.part)
            .and_then(|mut f| {
                f.seek(SeekFrom::Start(a.written))?;
                f.write_all(&data)
            });
        if wr.is_err() {
            return res(
                req,
                "failed",
                "파일에 쓰지 못했어요(저장 공간을 확인해 주세요).",
            );
        }
        a.hasher.update(&data);
        a.written += data.len() as u64;
        json!({"req": req, "status": "ok", "next": a.written})
    }

    fn end(&self, device: &str, req: &str, v: &Value) -> Value {
        let xfer = v.get("xfer").and_then(Value::as_str).unwrap_or("");
        let sha = v.get("sha").and_then(Value::as_str).unwrap_or("");
        let mut g = lock(&self.active);
        let Some(a) = g.as_mut().filter(|a| a.device == device && a.id == xfer) else {
            return res(req, "gone", "이 전송은 이미 끝났거나 취소됐어요.");
        };
        if a.written != a.size {
            return json!({"req": req, "status": "missing", "next": a.written});
        }
        let got: String = a
            .hasher
            .clone()
            .finalize()
            .iter()
            .map(|b| format!("{b:02x}"))
            .collect();
        let key = part_key(device, xfer);
        let meta = a.part.with_file_name(format!("{key}.json"));
        if !sha.eq_ignore_ascii_case(&got) {
            let _ = fs::remove_file(&a.part);
            let _ = fs::remove_file(&meta);
            *g = None;
            return res(
                req,
                "bad_hash",
                "받은 파일이 깨졌어요. 처음부터 다시 보내 주세요.",
            );
        }
        let mut head = [0u8; 1024];
        let n = fs::File::open(&a.part)
            .and_then(|mut f| f.read(&mut head))
            .unwrap_or(0);
        if looks_executable(&head[..n]) {
            let _ = fs::remove_file(&a.part);
            let _ = fs::remove_file(&meta);
            *g = None;
            return res(req, "blocked", "실행 파일처럼 보여서 받지 않았어요.");
        }
        let Some(dest) = self.backend.dest_dir() else {
            return res(req, "failed", "받을 폴더를 찾지 못했어요.");
        };
        match finalize_unique(&a.part, &dest, &a.name) {
            Ok(saved) => {
                let _ = fs::remove_file(&meta);
                self.say(&format!("'{saved}' 받기 완료"));
                *g = None;
                json!({"req": req, "status": "ok", "saved_as": saved, "folder": "다운로드\\LinkBridge"})
            }
            Err(_) => res(req, "failed", "저장하지 못했어요."),
        }
    }

    fn cancel(&self, device: &str, req: &str, v: &Value) -> Value {
        let xfer = v.get("xfer").and_then(Value::as_str).unwrap_or("");
        let mut g = lock(&self.active);
        if g.as_ref()
            .is_some_and(|a| a.device == device && a.id == xfer)
        {
            if let Some(a) = g.take() {
                let _ = fs::remove_file(&a.part);
                let _ = fs::remove_file(a.part.with_extension("json"));
            }
        } else if let Some(pdir) = self.partial_dir() {
            let key = part_key(device, xfer);
            let _ = fs::remove_file(pdir.join(format!("{key}.part")));
            let _ = fs::remove_file(pdir.join(format!("{key}.json")));
        }
        self.say("받기를 취소했어요");
        json!({"req": req, "status": "ok"})
    }

    // ── 노트북 -> 폰 ──

    /// 보낼 수 있는 파일인지만 본다(읽기 전, 바로 답한다).
    pub fn check_file(&self, path: &Path) -> Result<(fs::Metadata, String), String> {
        if !self.backend.enabled() {
            return Err("폰으로 보내기가 꺼져 있어요(폰이 보낸 글·그림 받기 스위치).".into());
        }
        let md = fs::symlink_metadata(path).map_err(|_| "파일을 찾지 못했어요.".to_string())?;
        if !md.is_file() {
            return Err("파일만 보낼 수 있어요(폴더·바로 가기는 안 돼요).".into());
        }
        if md.len() == 0 || md.len() > MAX_BIG {
            return Err("빈 파일이거나 2 GB를 넘어서 보낼 수 없어요.".into());
        }
        let name = safe_name(
            path.file_name().and_then(|n| n.to_str()).unwrap_or(""),
            "파일",
        );
        if let Some(m) = blocked_ext_message(&name, false) {
            return Err(m);
        }
        Ok((md, name))
    }

    /// 폰으로 보낼 파일을 등록하고 폰에 제안(BIG_PUSH)을 보낸다. 해시 계산 때문에 오래 걸릴 수 있어 UI 스레드에서 부르지 않는다.
    pub fn offer_file(&self, device: &str, path: &Path) -> Result<Value, String> {
        let (md, name) = self.check_file(path)?;
        let mut f = fs::File::open(path).map_err(|_| "파일을 열지 못했어요.".to_string())?;
        let mut head = [0u8; 1024];
        let n = f.read(&mut head).unwrap_or(0);
        if looks_executable(&head[..n]) {
            return Err("실행 파일처럼 보여서 보내지 않아요.".into());
        }
        f.seek(SeekFrom::Start(0))
            .map_err(|_| "읽기 실패".to_string())?;
        let mut h = Sha256::new();
        let mut buf = vec![0u8; 256 * 1024];
        loop {
            let n = f.read(&mut buf).map_err(|_| "읽기 실패".to_string())?;
            if n == 0 {
                break;
            }
            h.update(&buf[..n]);
        }
        let sha: String = h.finalize().iter().map(|b| format!("{b:02x}")).collect();
        let item = PushItem {
            id: new_id(),
            device: device.to_string(),
            path: path.to_path_buf(),
            name: name.clone(),
            size: md.len(),
            mtime: md.modified().ok(),
            sha: sha.clone(),
            born: Instant::now(),
        };
        let body = json!({"push": item.id, "name": name, "size": item.size, "sha256": sha, "chunk": CHUNK});
        {
            let mut g = lock(&self.pushes);
            g.retain(|p| p.born.elapsed() < PUSH_TTL);
            while g.len() >= MAX_PUSH {
                g.remove(0);
            }
            g.push(item);
        }
        let t = MsgType::BigPush;
        if !self
            .sink
            .send_ctl(device, t, Message::Other(t, body.clone()))
        {
            return Err("폰이 연결되어 있지 않아요.".into());
        }
        self.say(&format!("'{name}'을 폰에 보내려고 물어봤어요"));
        Ok(body)
    }

    fn pull(&self, device: &str, req: &str, v: &Value) -> Value {
        let id = v.get("push").and_then(Value::as_str).unwrap_or("");
        let Some(off) = v.get("off").and_then(Value::as_u64) else {
            return res(req, "invalid", "위치가 없어요.");
        };
        let g = lock(&self.pushes);
        let Some(p) = g
            .iter()
            .find(|p| p.id == id && p.device == device && p.born.elapsed() < PUSH_TTL)
        else {
            return res(
                req,
                "gone",
                "보내기가 사라졌어요. 노트북에서 다시 보내 주세요.",
            );
        };
        if off >= p.size || !off.is_multiple_of(CHUNK as u64) {
            return res(req, "invalid", "위치가 올바르지 않아요.");
        }
        let unchanged = fs::metadata(&p.path)
            .map(|m| m.len() == p.size && m.modified().ok() == p.mtime)
            .unwrap_or(false);
        if !unchanged {
            return res(req, "gone", "그 사이 파일이 바뀌었거나 사라졌어요.");
        }
        let take = ((p.size - off) as usize).min(CHUNK);
        let mut buf = vec![0u8; take];
        let rd = fs::File::open(&p.path).and_then(|mut f| {
            f.seek(SeekFrom::Start(off))?;
            f.read_exact(&mut buf)
        });
        if rd.is_err() {
            return res(req, "failed", "파일을 읽지 못했어요.");
        }
        json!({"req": req, "status": "ok", "push": id, "off": off, "data": STANDARD.encode(&buf),
               "done": off + take as u64 >= p.size, "size": p.size, "sha256": p.sha})
    }

    fn push_reply(&self, device: &str, req: &str, v: &Value) -> Value {
        let id = v.get("push").and_then(Value::as_str).unwrap_or("");
        let accept = v.get("accept").and_then(Value::as_bool).unwrap_or(false);
        let mut g = lock(&self.pushes);
        let found = g.iter().any(|p| p.id == id && p.device == device);
        if found && !accept {
            g.retain(|p| p.id != id);
            drop(g);
            self.say("폰에서 받지 않겠다고 했어요");
        } else if found {
            drop(g);
            self.say("폰이 받는 중이에요");
        }
        json!({"req": req, "status": if found {"ok"} else {"gone"}})
    }
}

/// 임시 파일의 앞 `n` 바이트로 해시 상태를 만든다. 읽지 못하면 None.
fn hash_prefix(p: &Path, n: u64) -> Option<Sha256> {
    let mut f = fs::File::open(p).ok()?;
    let mut h = Sha256::new();
    let mut left = n;
    let mut buf = vec![0u8; 256 * 1024];
    while left > 0 {
        let want = left.min(buf.len() as u64) as usize;
        f.read_exact(&mut buf[..want]).ok()?;
        h.update(&buf[..want]);
        left -= want as u64;
    }
    Some(h)
}

/// `part`를 `dest` 폴더의 새 이름으로 옮긴다. 같은 이름이 있으면 `이름 (2).확장자`. 이미 있는 파일은 절대 덮어쓰지 않는다
/// (빈 파일을 `create_new`로 먼저 차지한 뒤 그 위로 이름을 바꾼다).
pub fn finalize_unique(part: &Path, dest: &Path, name: &str) -> Result<String, String> {
    let (stem, ext) = match name.rfind('.') {
        Some(i) if i > 0 => (&name[..i], &name[i..]),
        _ => (name, ""),
    };
    for n in 1..=999 {
        let cand = if n == 1 {
            name.to_string()
        } else {
            format!("{stem} ({n}){ext}")
        };
        let target = dest.join(&cand);
        match fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&target)
        {
            Ok(f) => {
                f.sync_all().ok();
                drop(f);
                if fs::rename(part, &target).is_err() {
                    let _ = fs::remove_file(&target);
                    return Err("이름 바꾸기 실패".into());
                }
                return Ok(cand);
            }
            Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => continue,
            Err(_) => return Err("파일 만들기 실패".into()),
        }
    }
    Err("이름이 너무 많이 겹쳐요".into())
}

pub struct BigHandler(pub Arc<BigService>);

impl FrameHandler for BigHandler {
    fn on_frame(&self, device_id: &str, t: MsgType, f: Flags, _rid: u64, m: &Message) -> bool {
        if t != MsgType::BigReq {
            return false;
        }
        let Message::Other(_, v) = m else {
            return true;
        };
        if f.is_response() {
            return true;
        }
        if let Some(r) = self.0.process(device_id, v) {
            self.0.sink.send_ctl(
                device_id,
                MsgType::BigRes,
                Message::Other(MsgType::BigRes, r),
            );
        }
        true
    }

    fn features(&self) -> Vec<String> {
        vec![FEATURE.to_string()]
    }
}

#[cfg(test)]
#[path = "bigxfer_tests.rs"]
mod tests;
