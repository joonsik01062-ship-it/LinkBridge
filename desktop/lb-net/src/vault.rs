//! 과제 안전 금고·실수 되돌리기(규격 2.11, 메시지 0x0B01~0x0B07).
//! 사용자가 노트북 앱에서 직접 고른 폴더 하나를 지켜보다가, 작은 파일이 저장되어 내용이 바뀔 때마다 폰에 "이런 버전이 생겼다"(OFFER)고 알린다.
//! 폰이 없는 버전이면 달라고(WANT) 하고, 노트북이 내용(DATA)을 보낸다. 폰은 자기 안에 버전을 쌓는다(노트북에는 버전을 쌓지 않는다).
//! 복원은 폰이 고른 버전의 내용을 보내오면(RESTORE) 지정 폴더 안 `복원본` 폴더에 **새 파일**로만 쓴다(기존 파일을 덮어쓰지 않는다).
//!
//! 안전 규칙(모두 시험으로 확인):
//! - 사용자가 스위치를 켜고 폴더를 고른 때만 동작한다(기본 꺼짐). 등록된 기기의 요청만 처리된다(`FrameHandler`가 등록 기기에서만 불린다).
//! - 폴더는 사용자가 고른 하나뿐이다. 폰이 보낸 경로는 읽기에 **쓰지 않는다**: WANT의 `rel`은 노트북이 직접 찾아 둔 목록의 열쇠로만 쓴다.
//! - 심볼릭 링크(바로 가기)는 따라가지 않는다(훑을 때 건너뛰고, 읽기 직전에 다시 확인하고, 실제 경로가 폴더 밖이면 거절한다).
//! - 파일은 40 KiB 이하, 추적 파일 300개, 깊이 4, 훑는 항목 3000개까지. 숨김·임시 파일과 `복원본` 폴더는 건너뛴다.
//! - 복원은 파일 이름만(폴더 구분자 제거) 받아 `복원본` 안에 `create_new`로 만든다. 분당 20번, `복원본`에는 200개까지.
//! - 파일 내용·이름은 로그에 남기지 않는다.
use crate::link::FrameHandler;
use crate::screen_source::Sink;
use base64::Engine;
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, HashMap, VecDeque};
use std::fs;
use std::io::{Read, Write};
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant, SystemTime};

pub const FEATURE: &str = "vault";
/// 한 파일의 크기 상한(바이트). 제어 프레임 64 KiB 안에 base64로 들어가야 한다.
pub const MAX_FILE: usize = 40 * 1024;
pub const MAX_FILES: usize = 300;
pub const MAX_VISIT: usize = 3000;
pub const MAX_DEPTH: usize = 4;
pub const MAX_REL_CHARS: usize = 200;
pub const RESTORE_DIR: &str = "복원본";
pub const MAX_RESTORE_FILES: usize = 200;
pub const MAX_RESTORE_PER_MIN: usize = 20;
/// 한 번 훑을 때 폰에 보내는 알림(OFFER) 상한(한꺼번에 쏟아지지 않게).
const OFFERS_PER_TICK: usize = 40;
/// 마지막 수정이 이보다 최근이면 아직 저장 중일 수 있어 다음 훑기로 미룬다.
const SETTLE: Duration = Duration::from_millis(1200);

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

pub fn sha_hex(data: &[u8]) -> String {
    let d = Sha256::digest(data);
    let mut s = String::with_capacity(64);
    for b in d {
        s.push_str(&format!("{b:02x}"));
    }
    s
}

fn mtime_ms(t: SystemTime) -> u64 {
    t.duration_since(SystemTime::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

/// 사용자가 입력한 폴더가 지킬 수 있는 곳인지 검사해 실제 경로(정규화)를 돌려준다.
/// 거절: 절대 경로가 아님, 없음, 폴더가 아님, 바로 가기(심볼릭 링크), 드라이브·루트, 집 폴더 자체, 운영체제 폴더.
pub fn validate_root(input: &str) -> Result<PathBuf, String> {
    let t = input.trim().trim_matches('"');
    if t.is_empty() {
        return Err("폴더 경로를 입력해 주세요.".into());
    }
    let p = Path::new(t);
    if !p.is_absolute() {
        return Err("전체 경로(예: C:\\과제 또는 /Users/나/과제)를 입력해 주세요.".into());
    }
    let md = fs::symlink_metadata(p).map_err(|_| "그 폴더를 찾을 수 없어요.".to_string())?;
    if md.file_type().is_symlink() {
        return Err("바로 가기(링크) 폴더는 쓸 수 없어요. 실제 폴더를 골라 주세요.".into());
    }
    if !md.is_dir() {
        return Err("폴더가 아니에요.".into());
    }
    let canon = fs::canonicalize(p).map_err(|_| "그 폴더를 열 수 없어요.".to_string())?;
    let normals: Vec<String> = canon
        .components()
        .filter_map(|c| match c {
            Component::Normal(s) => Some(s.to_string_lossy().to_lowercase()),
            _ => None,
        })
        .collect();
    if canon.parent().is_none() || normals.is_empty() {
        return Err("드라이브나 최상위 폴더는 쓸 수 없어요. 과제 폴더를 골라 주세요.".into());
    }
    for var in ["HOME", "USERPROFILE"] {
        if let Some(h) = std::env::var_os(var) {
            if let Ok(hc) = fs::canonicalize(h) {
                if hc == canon {
                    return Err(
                        "집 폴더 전체는 쓸 수 없어요. 그 안의 과제 폴더를 골라 주세요.".into(),
                    );
                }
            }
        }
    }
    const SYSTEM: [&str; 16] = [
        "windows",
        "program files",
        "program files (x86)",
        "programdata",
        "system",
        "system volume information",
        "etc",
        "usr",
        "bin",
        "sbin",
        "var",
        "proc",
        "sys",
        "dev",
        "boot",
        "library",
    ];
    if SYSTEM.contains(&normals[0].as_str()) {
        return Err("운영체제 폴더는 쓸 수 없어요.".into());
    }
    Ok(canon)
}

fn skip_file_name(n: &str) -> bool {
    let l = n.to_lowercase();
    n.starts_with('.')
        || n.starts_with("~$")
        || n.starts_with('~')
        || l.ends_with(".tmp")
        || l.ends_with(".crdownload")
        || l.ends_with(".part")
        || l.ends_with(".swp")
        || l.ends_with(".lnk")
}

fn skip_dir_name(n: &str) -> bool {
    n.starts_with('.') || n == RESTORE_DIR || n == "node_modules" || n == "__pycache__"
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Found {
    pub rel: String,
    pub len: u64,
    pub mtime: SystemTime,
}

/// 폴더를 훑어 지킬 파일 목록(최근 수정 순, 최대 [`MAX_FILES`])을 만든다. 심볼릭 링크는 따라가지 않는다.
pub fn scan(root: &Path) -> Vec<Found> {
    let mut out = Vec::new();
    let mut visited = 0usize;
    let mut stack: Vec<(PathBuf, String, usize)> = vec![(root.to_path_buf(), String::new(), 0)];
    while let Some((dir, prefix, depth)) = stack.pop() {
        let Ok(rd) = fs::read_dir(&dir) else { continue };
        for e in rd.flatten() {
            visited += 1;
            if visited > MAX_VISIT {
                break;
            }
            let Ok(ft) = e.file_type() else { continue };
            if ft.is_symlink() {
                continue;
            }
            let Some(name) = e.file_name().to_str().map(str::to_string) else {
                continue;
            };
            let rel = if prefix.is_empty() {
                name.clone()
            } else {
                format!("{prefix}/{name}")
            };
            if rel.chars().count() > MAX_REL_CHARS {
                continue;
            }
            if ft.is_dir() {
                if depth < MAX_DEPTH && !skip_dir_name(&name) {
                    stack.push((e.path(), rel, depth + 1));
                }
            } else if ft.is_file() && !skip_file_name(&name) {
                let Ok(md) = e.metadata() else { continue };
                let len = md.len();
                if len == 0 || len > MAX_FILE as u64 {
                    continue;
                }
                let Ok(mtime) = md.modified() else { continue };
                out.push(Found { rel, len, mtime });
            }
        }
    }
    out.sort_by(|a, b| b.mtime.cmp(&a.mtime).then(a.rel.cmp(&b.rel)));
    out.truncate(MAX_FILES);
    out
}

/// `root` 밑의 `rel` 파일을 안전하게 읽는다: `rel`의 각 부분은 평범한 이름이어야 하고, 링크가 아니어야 하며,
/// 실제 경로가 `root` 안이어야 하고, 크기가 [`MAX_FILE`] 이하여야 한다. 읽은 내용을 돌려준다.
pub fn read_checked(root: &Path, rel: &str) -> Option<(Vec<u8>, SystemTime)> {
    let rp = Path::new(rel);
    if rel.is_empty()
        || rel.contains('\\')
        || rp.components().any(|c| !matches!(c, Component::Normal(_)))
    {
        return None;
    }
    let p = root.join(rp);
    let md = fs::symlink_metadata(&p).ok()?;
    if md.file_type().is_symlink() || !md.is_file() || md.len() > MAX_FILE as u64 {
        return None;
    }
    let canon = fs::canonicalize(&p).ok()?;
    if !canon.starts_with(root) {
        return None;
    }
    let mt = md.modified().ok()?;
    let mut buf = Vec::new();
    fs::File::open(&canon)
        .ok()?
        .take(MAX_FILE as u64 + 1)
        .read_to_end(&mut buf)
        .ok()?;
    if buf.is_empty() || buf.len() > MAX_FILE {
        return None;
    }
    Some((buf, mt))
}

/// 폰이 알려 준 이름에서 파일 이름만 안전하게 뽑는다(폴더 구분·금지 글자·윈도 예약 이름·점 처리). 쓸 수 없으면 None.
pub fn sanitize_name(raw: &str) -> Option<(String, String)> {
    let leaf = raw.rsplit(['/', '\\']).next().unwrap_or("");
    let mut s: String = leaf
        .chars()
        .map(|c| {
            if c.is_control() || "<>:\"/\\|?*".contains(c) {
                '_'
            } else {
                c
            }
        })
        .collect();
    s = s.trim().trim_end_matches(['.', ' ']).to_string();
    s = s.trim_start_matches('.').to_string();
    if s.is_empty() {
        return None;
    }
    let (stem, ext) = match s.rfind('.') {
        Some(i) if i > 0 => (s[..i].to_string(), s[i..].to_string()),
        _ => (s.clone(), String::new()),
    };
    if ext.chars().count() > 12 {
        return None;
    }
    let mut stem: String = stem.chars().take(80).collect();
    let up = stem.to_uppercase();
    let reserved = ["CON", "PRN", "AUX", "NUL"].contains(&up.as_str())
        || (up.len() == 4
            && (up.starts_with("COM") || up.starts_with("LPT"))
            && up.as_bytes()[3].is_ascii_digit());
    if reserved {
        stem.insert(0, '_');
    }
    if stem.is_empty() {
        return None;
    }
    Some((stem, ext))
}

/// `복원본` 폴더(없으면 만든다)의 경로. 링크이거나 폴더가 아니면 None.
fn restore_dir(root: &Path) -> Option<PathBuf> {
    let d = root.join(RESTORE_DIR);
    match fs::symlink_metadata(&d) {
        Ok(md) => {
            if md.file_type().is_symlink() || !md.is_dir() {
                return None;
            }
        }
        Err(_) => {
            fs::create_dir(&d).ok()?;
        }
    }
    let c = fs::canonicalize(&d).ok()?;
    c.starts_with(root).then_some(c)
}

/// 복원 결과 상태 코드.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RestoreError {
    Disabled,
    NoFolder,
    Invalid,
    TooLarge,
    BadHash,
    Rate,
    Busy,
    Io,
}

impl RestoreError {
    fn code(&self) -> &'static str {
        match self {
            RestoreError::Disabled => "disabled",
            RestoreError::NoFolder => "no_folder",
            RestoreError::Invalid => "invalid",
            RestoreError::TooLarge => "too_large",
            RestoreError::BadHash => "bad_hash",
            RestoreError::Rate => "rate",
            RestoreError::Busy => "busy",
            RestoreError::Io => "io",
        }
    }
    fn message(&self) -> &'static str {
        match self {
            RestoreError::Disabled => "노트북에서 안전 금고를 켜지 않았어요.",
            RestoreError::NoFolder => "노트북에서 지킬 폴더를 아직 고르지 않았어요.",
            RestoreError::Invalid => "복원할 파일 이름이나 내용이 올바르지 않아요.",
            RestoreError::TooLarge => "파일이 너무 커요.",
            RestoreError::BadHash => "내용이 전달 중에 달라졌어요. 다시 시도해 주세요.",
            RestoreError::Rate => "잠시 후에 다시 시도해 주세요.",
            RestoreError::Busy => "복원본 폴더에 파일이 너무 많아요. 정리한 뒤 다시 시도해 주세요.",
            RestoreError::Io => "파일을 쓰지 못했어요(폴더 권한이나 이름을 확인해 주세요).",
        }
    }
}

/// `복원본` 폴더에 새 파일로 쓴다(`create_new`: 이미 있으면 번호를 올려 다른 이름으로). 쓴 파일 이름을 돌려준다.
pub fn write_restored(root: &Path, name: &str, data: &[u8]) -> Result<String, RestoreError> {
    let (stem, ext) = sanitize_name(name).ok_or(RestoreError::Invalid)?;
    if data.is_empty() {
        return Err(RestoreError::Invalid);
    }
    if data.len() > MAX_FILE {
        return Err(RestoreError::TooLarge);
    }
    let dir = restore_dir(root).ok_or(RestoreError::Io)?;
    if fs::read_dir(&dir).map(|r| r.count()).unwrap_or(0) >= MAX_RESTORE_FILES {
        return Err(RestoreError::Busy);
    }
    for n in 1..=999u32 {
        let fname = if n == 1 {
            format!("{stem} (복원){ext}")
        } else {
            format!("{stem} (복원 {n}){ext}")
        };
        let path = dir.join(&fname);
        match fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&path)
        {
            Ok(mut f) => {
                return match f.write_all(data).and_then(|_| f.flush()) {
                    Ok(()) => Ok(fname),
                    Err(_) => {
                        let _ = fs::remove_file(&path);
                        Err(RestoreError::Io)
                    }
                };
            }
            Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => continue,
            Err(_) => return Err(RestoreError::Io),
        }
    }
    Err(RestoreError::Busy)
}

#[derive(Debug, Clone)]
struct Known {
    len: u64,
    mtime: SystemTime,
    sha: String,
}

#[derive(Default)]
struct State {
    root: Option<PathBuf>,
    subscriber: Option<String>,
    known: BTreeMap<String, Known>,
    /// 폰에 알린(rel -> sha) 것.
    offered: HashMap<String, String>,
    restores: VecDeque<Instant>,
    last: String,
}

/// 화면에 보여 줄 상태.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
pub struct VaultView {
    pub enabled: bool,
    pub folder: String,
    pub tracked: usize,
    pub phone_connected: bool,
    pub offered: u64,
    pub restored: u64,
    pub last: String,
}

pub struct VaultService {
    sink: Arc<dyn Sink>,
    enabled: AtomicBool,
    st: Mutex<State>,
    offered_total: AtomicU64,
    restored_total: AtomicU64,
}

impl VaultService {
    pub fn new(sink: Arc<dyn Sink>, enabled: bool, root: Option<&str>) -> Arc<VaultService> {
        let s = Arc::new(VaultService {
            sink,
            enabled: AtomicBool::new(enabled),
            st: Mutex::new(State::default()),
            offered_total: AtomicU64::new(0),
            restored_total: AtomicU64::new(0),
        });
        if let Some(r) = root.filter(|r| !r.is_empty()) {
            // 저장된 폴더가 사라졌거나 막힌 곳이면 조용히 비워 둔다(사용자가 다시 고른다).
            let _ = s.set_root(r);
        }
        s
    }

    pub fn enabled(&self) -> bool {
        self.enabled.load(Ordering::SeqCst)
    }

    pub fn set_enabled(&self, on: bool) {
        self.enabled.store(on, Ordering::SeqCst);
        let mut st = lock(&self.st);
        st.offered.clear();
        if !on {
            st.known.clear();
        }
    }

    /// 지킬 폴더를 고른다(검사 통과해야 한다). 실제 경로 문자열을 돌려준다.
    pub fn set_root(&self, input: &str) -> Result<String, String> {
        let p = validate_root(input)?;
        let s = p.to_string_lossy().to_string();
        let mut st = lock(&self.st);
        st.root = Some(p);
        st.known.clear();
        st.offered.clear();
        Ok(s)
    }

    pub fn clear_root(&self) {
        let mut st = lock(&self.st);
        st.root = None;
        st.known.clear();
        st.offered.clear();
    }

    pub fn view(&self) -> VaultView {
        let st = lock(&self.st);
        VaultView {
            enabled: self.enabled(),
            folder: st
                .root
                .as_ref()
                .map(|p| p.to_string_lossy().to_string())
                .unwrap_or_default(),
            tracked: st.known.len(),
            phone_connected: st.subscriber.is_some(),
            offered: self.offered_total.load(Ordering::SeqCst),
            restored: self.restored_total.load(Ordering::SeqCst),
            last: st.last.clone(),
        }
    }

    /// 주기적으로(몇 초마다) 부른다: 폴더를 훑어 바뀐 파일을 찾고 폰에 알린다.
    pub fn tick(&self) {
        if !self.enabled() {
            return;
        }
        let Some(root) = lock(&self.st).root.clone() else {
            return;
        };
        let found = scan(&root);
        let old: BTreeMap<String, Known> = lock(&self.st).known.clone();
        let now = SystemTime::now();
        let mut next: BTreeMap<String, Known> = BTreeMap::new();
        for f in found {
            let same = old
                .get(&f.rel)
                .filter(|k| k.len == f.len && k.mtime == f.mtime);
            if let Some(k) = same {
                next.insert(f.rel, k.clone());
                continue;
            }
            // 방금 수정된 파일은 저장 중일 수 있어 기존 기록을 유지하고 다음에 본다.
            if now
                .duration_since(f.mtime)
                .map(|d| d < SETTLE)
                .unwrap_or(true)
            {
                if let Some(k) = old.get(&f.rel) {
                    next.insert(f.rel, k.clone());
                }
                continue;
            }
            if let Some((data, mt)) = read_checked(&root, &f.rel) {
                next.insert(
                    f.rel,
                    Known {
                        len: data.len() as u64,
                        mtime: mt,
                        sha: sha_hex(&data),
                    },
                );
            }
        }
        {
            let mut st = lock(&self.st);
            if st.root.as_deref() != Some(root.as_path()) {
                return; // 훑는 동안 폴더가 바뀜
            }
            st.known = next;
            let keys: Vec<String> = st.known.keys().cloned().collect();
            st.offered.retain(|k, _| keys.contains(k));
        }
        self.push_offers();
    }

    fn push_offers(&self) {
        let (sub, todo) = {
            let st = lock(&self.st);
            let Some(sub) = st.subscriber.clone() else {
                return;
            };
            let todo: Vec<(String, Known)> = st
                .known
                .iter()
                .filter(|(rel, k)| st.offered.get(*rel) != Some(&k.sha))
                .take(OFFERS_PER_TICK)
                .map(|(r, k)| (r.clone(), k.clone()))
                .collect();
            (sub, todo)
        };
        for (rel, k) in todo {
            let body =
                json!({"rel": rel, "sha": k.sha, "size": k.len, "mtime_ms": mtime_ms(k.mtime)});
            let t = MsgType::VaultOffer;
            if self.sink.send_ctl(&sub, t, Message::Other(t, body)) {
                lock(&self.st).offered.insert(rel, k.sha);
                self.offered_total.fetch_add(1, Ordering::SeqCst);
            } else {
                // 폰이 안 보이면 알림은 쌓아 두고(known에 남아 있다) 다음 훑기에 다시 보낸다.
                lock(&self.st).last = "폰이 연결되면 보관을 이어 가요.".into();
                break;
            }
        }
    }

    fn reply(&self, device: &str, t: MsgType, body: Value) {
        self.sink.send_ctl(device, t, Message::Other(t, body));
    }

    fn on_status_request(&self, device: &str, v: &Value) {
        let req = req_of(v);
        let resync = v.get("resync").and_then(Value::as_bool).unwrap_or(false);
        let ready;
        let folder_name;
        let tracked;
        {
            let mut st = lock(&self.st);
            ready = st.root.is_some();
            let en = self.enabled();
            if en && ready {
                if st.subscriber.as_deref() != Some(device) {
                    st.subscriber = Some(device.to_string());
                    st.offered.clear();
                }
                if resync {
                    st.offered.clear();
                }
            }
            folder_name = st
                .root
                .as_ref()
                .and_then(|p| p.file_name())
                .map(|n| n.to_string_lossy().to_string())
                .unwrap_or_default();
            tracked = st.known.len();
        }
        self.reply(
            device,
            MsgType::VaultStatus,
            json!({"req": req, "enabled": self.enabled(), "ready": ready, "folder": folder_name,
                   "tracked": tracked, "max_file": MAX_FILE, "restore_dir": RESTORE_DIR}),
        );
        self.push_offers();
    }

    fn on_want(&self, device: &str, v: &Value) {
        if !self.enabled() {
            return;
        }
        let Some(rel) = v.get("rel").and_then(Value::as_str) else {
            return;
        };
        let (root, known) = {
            let st = lock(&self.st);
            // 내가 훑어 둔 목록에 있는 열쇠만 받는다(폰이 임의 경로를 읽게 하지 않는다).
            let (Some(root), Some(k)) = (st.root.clone(), st.known.get(rel).cloned()) else {
                return;
            };
            (root, k)
        };
        let Some((data, mt)) = read_checked(&root, rel) else {
            return;
        };
        let sha = sha_hex(&data);
        if sha != known.sha {
            let mut st = lock(&self.st);
            if let Some(k) = st.known.get_mut(rel) {
                *k = Known {
                    len: data.len() as u64,
                    mtime: mt,
                    sha: sha.clone(),
                };
            }
        }
        let body = json!({"rel": rel, "sha": sha, "size": data.len(), "mtime_ms": mtime_ms(mt),
            "data": base64::engine::general_purpose::STANDARD.encode(&data)});
        self.reply(device, MsgType::VaultData, body);
        lock(&self.st).offered.insert(rel.to_string(), sha);
    }

    fn on_restore(&self, device: &str, v: &Value) {
        let req = req_of(v);
        let res = self.restore(v);
        let body = match res {
            Ok(name) => {
                self.restored_total.fetch_add(1, Ordering::SeqCst);
                lock(&self.st).last = "폰에서 복원 요청을 받아 새 파일로 저장했어요.".into();
                json!({"req": req, "status": "ok", "saved_as": name, "folder": RESTORE_DIR,
                       "message": format!("'{RESTORE_DIR}' 폴더에 새 파일로 저장했어요.")})
            }
            Err(e) => json!({"req": req, "status": e.code(), "message": e.message()}),
        };
        self.reply(device, MsgType::VaultRestoreResult, body);
    }

    fn restore(&self, v: &Value) -> Result<String, RestoreError> {
        if !self.enabled() {
            return Err(RestoreError::Disabled);
        }
        let root = {
            let mut st = lock(&self.st);
            let Some(root) = st.root.clone() else {
                return Err(RestoreError::NoFolder);
            };
            let now = Instant::now();
            while st
                .restores
                .front()
                .is_some_and(|t| now.duration_since(*t) > Duration::from_secs(60))
            {
                st.restores.pop_front();
            }
            if st.restores.len() >= MAX_RESTORE_PER_MIN {
                return Err(RestoreError::Rate);
            }
            st.restores.push_back(now);
            root
        };
        let name = v
            .get("name")
            .and_then(Value::as_str)
            .ok_or(RestoreError::Invalid)?;
        let b64 = v
            .get("data")
            .and_then(Value::as_str)
            .ok_or(RestoreError::Invalid)?;
        if b64.len() > MAX_FILE * 4 / 3 + 8 {
            return Err(RestoreError::TooLarge);
        }
        let data = base64::engine::general_purpose::STANDARD
            .decode(b64)
            .map_err(|_| RestoreError::Invalid)?;
        if let Some(sha) = v.get("sha").and_then(Value::as_str) {
            if !sha.eq_ignore_ascii_case(&sha_hex(&data)) {
                return Err(RestoreError::BadHash);
            }
        } else {
            return Err(RestoreError::Invalid);
        }
        write_restored(&root, name, &data)
    }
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

pub struct VaultHandler(pub Arc<VaultService>);

impl FrameHandler for VaultHandler {
    fn on_frame(&self, device_id: &str, t: MsgType, f: Flags, _rid: u64, m: &Message) -> bool {
        if !matches!(
            t,
            MsgType::VaultStatusRequest | MsgType::VaultWant | MsgType::VaultRestore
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
            MsgType::VaultStatusRequest => self.0.on_status_request(device_id, v),
            MsgType::VaultWant => self.0.on_want(device_id, v),
            _ => self.0.on_restore(device_id, v),
        }
        true
    }

    fn features(&self) -> Vec<String> {
        vec![FEATURE.to_string()]
    }
}

#[cfg(test)]
#[path = "vault_tests.rs"]
mod tests;
