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
use crate::vault_crypt::VaultCrypt;
use crate::vault_store::{AddKind, VersionStore, MAX_ONE};
use base64::Engine;
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, HashMap, HashSet, VecDeque};
use std::fs;
use std::io::{Read, Write};
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant, SystemTime};

pub const FEATURE: &str = "vault";
/// 큰 파일(청크 전송)·노트북 로컬 버전 보관소·고정을 지원한다는 기능 이름(`vault`와 함께 광고한다).
pub const FEATURE_BIG: &str = "vault_big";
/// 폰에서 보관 현황 보기·버전/폴더 삭제·무결성 검사(규격 2.31).
pub const FEATURE_ADMIN: &str = "vault_admin";
/// 큰 파일 상한(바이트). 청크 단위 해시를 확인하고, 실패하면 처음부터 다시 보낸다(이어받기 없음).
pub const MAX_BIG: usize = 20 * 1024 * 1024;
/// 큰 파일 한 청크의 원본 크기(base64로 늘어나도 제어 프레임 64 KiB 안).
pub const CHUNK_BYTES: usize = 32 * 1024;
/// 한 프레임에 통째로 담는 작은 파일의 상한(바이트). 이보다 크면 청크로 나눠 보낸다(상한 [`MAX_BIG`]).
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
    scan_with(root, MAX_BIG as u64)
}

/// [`scan`]과 같되 `max_len`까지의 큰 파일도 포함한다(로컬 보관소만 쓰는 큰 파일용).
pub fn scan_with(root: &Path, max_len: u64) -> Vec<Found> {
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
                if len == 0 || len > max_len {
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
/// 실제 경로가 `root` 안이어야 하고, 크기가 [`MAX_BIG`] 이하여야 한다. 읽은 내용을 돌려준다.
pub fn read_checked(root: &Path, rel: &str) -> Option<(Vec<u8>, SystemTime)> {
    let (canon, mt) = checked_path(root, rel, MAX_BIG as u64)?;
    let mut buf = Vec::new();
    fs::File::open(&canon)
        .ok()?
        .take(MAX_BIG as u64 + 1)
        .read_to_end(&mut buf)
        .ok()?;
    if buf.is_empty() || buf.len() > MAX_BIG {
        return None;
    }
    Some((buf, mt))
}

/// [`read_checked`]의 경로 검사만: 안전한 상대 경로, 링크 아님, 실제 경로가 `root` 안, 크기가 `max_len` 이하. 실제 경로와 수정 시각.
pub fn checked_path(root: &Path, rel: &str, max_len: u64) -> Option<(PathBuf, SystemTime)> {
    let rp = Path::new(rel);
    if rel.is_empty()
        || rel.contains('\\')
        || rp.components().any(|c| !matches!(c, Component::Normal(_)))
    {
        return None;
    }
    let p = root.join(rp);
    let md = fs::symlink_metadata(&p).ok()?;
    if md.file_type().is_symlink() || !md.is_file() || md.len() > max_len {
        return None;
    }
    let canon = fs::canonicalize(&p).ok()?;
    if !canon.starts_with(root) {
        return None;
    }
    Some((canon, md.modified().ok()?))
}

/// 복원·받기로 만들지 않는 실행·스크립트·바로가기 확장자(소문자, 점 없이).
const DANGEROUS_EXTS: &[&str] = &[
    "exe", "bat", "cmd", "com", "scr", "msi", "msp", "lnk", "pif", "ps1", "psm1", "vbs", "vbe",
    "js", "jse", "wsf", "wsh", "hta", "dll", "sys", "cpl", "reg", "jar", "sh", "app", "apk", "url",
    "scf", "inf", "gadget", "appx", "msix", "chm", "iso", "vhd", "rdp",
];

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
    // 실행·스크립트 파일은 복원본·받은 파일 폴더에 만들지 않는다(여러 점이 있는 이름도 모든 부분을 본다).
    if s.split('.')
        .skip(1)
        .any(|part| DANGEROUS_EXTS.contains(&part.trim().to_lowercase().as_str()))
    {
        return None;
    }
    let mut stem: String = stem.chars().take(80).collect();
    // 윈도 예약 이름은 첫 점 앞부분으로 판단한다(`CON.tar.gz`, `NUL.txt`도 예약).
    let first = stem.split('.').next().unwrap_or("").trim_end();
    let up = first.to_uppercase();
    let reserved = ["CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$"].contains(&up.as_str())
        || (up.chars().count() == 4
            && (up.starts_with("COM") || up.starts_with("LPT"))
            && up.chars().nth(3).is_some_and(|c| c.is_ascii_digit()));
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
    /// 노트북 보관소에 그 버전이 없다(한도로 지워졌거나 보관소를 쓰지 않는다).
    Gone,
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
            RestoreError::Gone => "gone",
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
            RestoreError::Gone => {
                "노트북에 그 버전이 남아 있지 않아요(오래되어 지워졌을 수 있어요)."
            }
        }
    }
}

/// `복원본` 폴더에 새 파일로 쓴다(`create_new`: 이미 있으면 번호를 올려 다른 이름으로). 쓴 파일 이름을 돌려준다.
pub fn write_restored(root: &Path, name: &str, data: &[u8]) -> Result<String, RestoreError> {
    if data.is_empty() {
        return Err(RestoreError::Invalid);
    }
    if data.len() > MAX_BIG {
        return Err(RestoreError::TooLarge);
    }
    let (mut f, path, fname) = restore_slot(root, name)?;
    match f.write_all(data).and_then(|_| f.flush()) {
        Ok(()) => Ok(fname),
        Err(_) => {
            let _ = fs::remove_file(&path);
            Err(RestoreError::Io)
        }
    }
}

/// 노트북 보관소의 버전을 스트림으로 복원 파일에 쓴다(큰 파일도 메모리에 올리지 않는다). 깨졌으면 파일을 지우고 `BadHash`.
pub fn write_restored_from_store(
    root: &Path,
    name: &str,
    store: &VersionStore,
    sha: &str,
) -> Result<String, RestoreError> {
    let (mut f, path, fname) = restore_slot(root, name)?;
    if store.read_to(sha, &mut f) && f.flush().is_ok() {
        return Ok(fname);
    }
    drop(f);
    let _ = fs::remove_file(&path);
    Err(RestoreError::BadHash)
}

/// `복원본` 폴더에 새 파일 자리를 만든다(`create_new`: 이미 있으면 번호를 올려 다른 이름으로).
fn restore_slot(root: &Path, name: &str) -> Result<(fs::File, PathBuf, String), RestoreError> {
    let (stem, ext) = sanitize_name(name).ok_or(RestoreError::Invalid)?;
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
            Ok(f) => return Ok((f, path, fname)),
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
    /// 앱 데이터 폴더의 `vault`(버전 보관소 상위 폴더). 없으면 로컬 보관소 없이 예전처럼 최신 한 개만 알린다.
    store_base: Option<PathBuf>,
    /// 보관소는 자기 자물쇠를 가진다: 파일을 읽고 쓰는 동안 `st`를 잡고 있지 않기 위해서다(순서: st -> store, 거꾸로는 금지).
    store: Option<Arc<Mutex<VersionStore>>>,
    /// 폰에 알린 보관소 버전 (rel, sha, mtime_ms).
    offered_v: HashSet<(String, String, u64)>,
    /// 켠 뒤 첫 훑기를 마쳤는가(첫 훑기에서 보관한 버전은 catch-up/baseline으로 표시한다).
    scanned_once: bool,
    /// 보관소 내용 암호화 열쇠. `crypt_required`면 열쇠가 없을 때 보관소를 켜지 않는다(평문으로 내려가지 않는다).
    crypt: Option<Arc<VaultCrypt>>,
    crypt_required: bool,
    admin_ops: VecDeque<Instant>,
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
    /// 노트북 로컬 보관소가 켜져 있는가, 보관 중인 버전 수·바이트.
    pub store_on: bool,
    pub stored_versions: usize,
    pub stored_bytes: u64,
    /// 보관소 내용이 암호화돼 있는가, 켜지 못했다면 이유.
    pub store_encrypted: bool,
    pub store_note: String,
}

/// 큰 파일 전송 자리 하나. 사라지면 자리를 돌려준다.
struct BigGuard(Arc<std::sync::atomic::AtomicUsize>);
impl BigGuard {
    fn take(c: &Arc<std::sync::atomic::AtomicUsize>, max: usize) -> Option<BigGuard> {
        if c.fetch_add(1, Ordering::SeqCst) >= max {
            c.fetch_sub(1, Ordering::SeqCst);
            return None;
        }
        Some(BigGuard(c.clone()))
    }
}
impl Drop for BigGuard {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::SeqCst);
    }
}

pub struct VaultService {
    sink: Arc<dyn Sink>,
    enabled: AtomicBool,
    st: Mutex<State>,
    offered_total: AtomicU64,
    restored_total: AtomicU64,
    big_pending: Arc<std::sync::atomic::AtomicUsize>,
    big_lock: Arc<Mutex<()>>,
}

/// 보관소 폴더 이름: 지키는 폴더의 실제 경로 해시(경로 문자는 쓰지 않는다).
fn store_key(root: &Path) -> String {
    sha_hex(root.to_string_lossy().as_bytes())[..16].to_string()
}

impl VaultService {
    pub fn new(sink: Arc<dyn Sink>, enabled: bool, root: Option<&str>) -> Arc<VaultService> {
        let s = Arc::new(VaultService {
            sink,
            enabled: AtomicBool::new(enabled),
            st: Mutex::new(State::default()),
            offered_total: AtomicU64::new(0),
            restored_total: AtomicU64::new(0),
            big_pending: Arc::new(std::sync::atomic::AtomicUsize::new(0)),
            big_lock: Arc::new(Mutex::new(())),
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
        st.offered_v.clear();
        st.scanned_once = false;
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
        st.scanned_once = false;
        st.offered.clear();
        st.offered_v.clear();
        Self::open_store(&mut st);
        Ok(s)
    }

    /// 로컬 버전 보관소의 상위 폴더(앱 데이터 폴더 안 `vault`)를 정한다. 지키는 폴더 안이면 거절한다.
    pub fn set_store_base(&self, base: &Path) {
        let mut st = lock(&self.st);
        st.store_base = Some(base.to_path_buf());
        st.scanned_once = false;
        st.known.clear();
        Self::open_store(&mut st);
    }

    fn open_store(st: &mut State) {
        st.store = None;
        st.offered_v.clear();
        let (Some(base), Some(root)) = (st.store_base.clone(), st.root.clone()) else {
            return;
        };
        let dir = base.join(store_key(&root));
        // 지키는 폴더 안에 보관소를 두면 스스로를 다시 감지하므로 쓰지 않는다.
        let inside = base.starts_with(&root)
            || fs::canonicalize(&base)
                .or_else(|_| fs::create_dir_all(&base).and_then(|_| fs::canonicalize(&base)))
                .map(|b| b.starts_with(&root))
                .unwrap_or(true);
        if st.crypt_required && st.crypt.is_none() {
            return; // 열쇠 없이 평문으로 보관하지 않는다
        }
        if !inside {
            st.store =
                VersionStore::open_with(&dir, st.crypt.clone()).map(|s| Arc::new(Mutex::new(s)));
        }
    }

    /// 보관소 암호화 열쇠를 정한다. `required`면(제품) 열쇠가 없을 때 보관소를 열지 않는다. 열린 보관소는 다시 연다.
    pub fn set_crypt(&self, c: Option<Arc<VaultCrypt>>, required: bool) {
        let mut st = lock(&self.st);
        st.crypt = c;
        st.crypt_required = required;
        st.scanned_once = false; // 보관소가 (다시) 열리면 다음 훑기가 catch-up 기준이 된다
        st.known.clear();
        Self::open_store(&mut st);
    }

    pub fn clear_root(&self) {
        let mut st = lock(&self.st);
        st.root = None;
        st.scanned_once = false;
        st.known.clear();
        st.offered.clear();
        st.offered_v.clear();
        st.store = None;
    }

    pub fn view(&self) -> VaultView {
        let st = lock(&self.st);
        let store = st.store.clone();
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
            store_on: st.store.is_some(),
            stored_versions: store
                .as_ref()
                .map(|s| lock(s).versions().len())
                .unwrap_or(0),
            stored_bytes: store.as_ref().map(|s| lock(s).total_bytes()).unwrap_or(0),
            store_encrypted: store.as_ref().is_some_and(|s| lock(s).encrypted()),
            store_note: if st.crypt_required && st.crypt.is_none() {
                "보안 저장소의 열쇠를 쓸 수 없어 버전 보관소를 켜지 않았어요.".into()
            } else {
                String::new()
            },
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
        let (store_now, first) = {
            let st = lock(&self.st);
            (st.store.clone(), !st.scanned_once)
        };
        // 보관소가 있으면 큰 파일(최대 2 GiB)도 본다: 내용은 노트북 보관소에만 두고 폰에는 보내지 않는다.
        let found = scan_with(
            &root,
            if store_now.is_some() {
                MAX_ONE
            } else {
                MAX_BIG as u64
            },
        );
        let kind = if first {
            AddKind::FirstScan
        } else {
            AddKind::Live
        };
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
            // 켠 뒤 첫 훑기: 보관소의 마지막 버전과 크기·수정 시각이 같으면 읽지 않고 같은 것으로 본다(꺼져 있는 동안 안 바뀐 파일).
            if first {
                let same_as_stored = store_now.as_ref().and_then(|s| {
                    let s = lock(s);
                    s.latest(&f.rel)
                        .filter(|v| v.size == f.len && v.mtime_ms == mtime_ms(f.mtime))
                        .map(|v| v.sha.clone())
                });
                if let Some(sha) = same_as_stored {
                    next.insert(
                        f.rel,
                        Known {
                            len: f.len,
                            mtime: f.mtime,
                            sha,
                        },
                    );
                    continue;
                }
            }
            if f.len > MAX_BIG as u64 {
                let Some(store) = store_now.as_ref() else {
                    continue;
                };
                let Some((path, mt)) = checked_path(&root, &f.rel, MAX_ONE) else {
                    continue;
                };
                let added = lock(store).add_path(&f.rel, mtime_ms(mt), &path, kind);
                if let Some((sha, _)) = added {
                    next.insert(
                        f.rel,
                        Known {
                            len: f.len,
                            mtime: mt,
                            sha,
                        },
                    );
                }
                continue;
            }
            if let Some((data, mt)) = read_checked(&root, &f.rel) {
                let sha = sha_hex(&data);
                // 내용이 바뀐 버전은 폰이 끊겨 있어도 노트북 로컬 보관소에 남긴다(연결되면 폰이 따라잡는다).
                if old.get(&f.rel).map(|k| k.sha.as_str()) != Some(sha.as_str()) {
                    // `st`는 놓고 보관소 자물쇠만 잡은 채 블롭을 쓴다(쓰기·정리 중에도 화면·폰 요청이 막히지 않는다).
                    let store = lock(&self.st).store.clone();
                    if let Some(store) = store {
                        lock(&store).add_kind(&f.rel, &sha, mtime_ms(mt), &data, kind);
                    }
                }
                next.insert(
                    f.rel,
                    Known {
                        len: data.len() as u64,
                        mtime: mt,
                        sha,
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
            st.scanned_once = true;
            let keys: Vec<String> = st.known.keys().cloned().collect();
            st.offered.retain(|k, _| keys.contains(k));
        }
        self.push_offers();
    }

    fn push_offers(&self) {
        if lock(&self.st).store.is_some() {
            return self.push_store_offers();
        }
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

    /// 보관소의 모든 버전(오래된 것부터) 중 폰에 아직 알리지 않은 것을 알린다. 폰이 이미 가진 것은 폰이 WANT하지 않는다.
    fn push_store_offers(&self) {
        let (sub, todo) = {
            let st = lock(&self.st);
            let (Some(sub), Some(store)) = (st.subscriber.clone(), st.store.clone()) else {
                return;
            };
            let store = lock(&store);
            let todo: Vec<_> = store
                .versions()
                .iter()
                .filter(|v| {
                    v.size <= MAX_BIG as u64 // 큰 파일 버전은 폰에 알리지 않는다(노트북 보관소에서만 복원)
                        && !st.offered_v
                        .contains(&(v.rel.clone(), v.sha.clone(), v.mtime_ms))
                })
                .take(OFFERS_PER_TICK)
                .cloned()
                .collect();
            (sub, todo)
        };
        for v in todo {
            let body = json!({"rel": v.rel, "sha": v.sha, "size": v.size, "mtime_ms": v.mtime_ms, "pinned": v.pinned});
            let t = MsgType::VaultOffer;
            if self.sink.send_ctl(&sub, t, Message::Other(t, body)) {
                lock(&self.st).offered_v.insert((v.rel, v.sha, v.mtime_ms));
                self.offered_total.fetch_add(1, Ordering::SeqCst);
            } else {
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
        let store_on;
        let folder_name;
        let tracked;
        {
            let mut st = lock(&self.st);
            ready = st.root.is_some();
            store_on = st.store.is_some();
            let en = self.enabled();
            if en && ready {
                if st.subscriber.as_deref() != Some(device) {
                    st.subscriber = Some(device.to_string());
                    st.offered.clear();
                    st.offered_v.clear();
                }
                if resync {
                    st.offered.clear();
                    st.offered_v.clear();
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
                   "tracked": tracked, "max_file": MAX_FILE, "restore_dir": RESTORE_DIR,
                   "max_big": MAX_BIG, "chunk": CHUNK_BYTES, "store": store_on}),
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
        let want_sha = v.get("sha").and_then(Value::as_str).unwrap_or("");
        let want_mt = v.get("mtime_ms").and_then(Value::as_u64);
        // 1) 노트북 로컬 보관소의 버전(rel은 이름표로만 쓰고 내용은 해시로 찾는다).
        let store = lock(&self.st).store.clone();
        let from_store = store.and_then(|s| {
            let s = lock(&s); // `st`는 이미 놓았다: 파일 읽기·해시 중에도 다른 요청이 막히지 않는다
            let ver = s.find(rel, want_sha, want_mt)?;
            Some((ver.mtime_ms, ver.sha.clone(), s.read(&ver.sha)?))
        });
        if let Some((mt, sha, data)) = from_store {
            self.send_data(device, rel, &sha, mt, data);
            return;
        }
        // 2) 보관소가 없으면 지금 폴더의 현재 파일(내가 훑어 둔 목록에 있는 열쇠만).
        let (root, known) = {
            let st = lock(&self.st);
            if st.store.is_some() {
                return; // 보관소에 없는 버전은 줄 수 없다
            }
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
        let mtm = mtime_ms(mt);
        self.send_data(device, rel, &sha, mtm, data);
        lock(&self.st).offered.insert(rel.to_string(), sha);
    }

    /// 내용을 폰에 보낸다. [`MAX_FILE`] 이하면 한 프레임, 크면 [`CHUNK_BYTES`] 단위로 나눠(청크마다 해시) 보낸다.
    fn send_data(&self, device: &str, rel: &str, sha: &str, mt: u64, data: Vec<u8>) {
        let b64 = base64::engine::general_purpose::STANDARD;
        if data.len() <= MAX_FILE {
            let body = json!({"rel": rel, "sha": sha, "size": data.len(), "mtime_ms": mt, "data": b64.encode(&data)});
            self.reply(device, MsgType::VaultData, body);
            return;
        }
        if data.len() > MAX_BIG {
            return;
        }
        // 가드가 사라질 때(스레드 시작 실패·패닉 포함) 자리를 반드시 돌려준다.
        let Some(guard) = BigGuard::take(&self.big_pending, 8) else {
            return;
        };
        let sink = self.sink.clone();
        let lockp = self.big_lock.clone();
        let (device, rel, sha) = (device.to_string(), rel.to_string(), sha.to_string());
        let _ = std::thread::Builder::new()
            .name("lb-vault-big".into())
            .spawn(move || {
                let _guard = guard;
                {
                    let _one = lock(&lockp); // 한 번에 하나만 보낸다(속도 제한)
                    let count = data.len().div_ceil(CHUNK_BYTES);
                    for (i, part) in data.chunks(CHUNK_BYTES).enumerate() {
                        let body = json!({"rel": rel, "sha": sha, "size": data.len(), "mtime_ms": mt,
                            "idx": i, "count": count, "csha": sha_hex(part), "data": b64.encode(part)});
                        let t = MsgType::VaultData;
                        if !sink.send_ctl(&device, t, Message::Other(t, body)) {
                            break;
                        }
                    }
                }
            });
    }

    /// 폰이 버전을 고정하거나 풀면 노트북 보관소에도 같게 한다(고정한 버전은 한도로 지워지지 않는다).
    fn on_pin(&self, v: &Value) {
        if !self.enabled() {
            return;
        }
        let (Some(rel), Some(sha), Some(on)) = (
            v.get("rel").and_then(Value::as_str),
            v.get("sha").and_then(Value::as_str),
            v.get("pinned").and_then(Value::as_bool),
        ) else {
            return;
        };
        let mt = v.get("mtime_ms").and_then(Value::as_u64);
        let store = lock(&self.st).store.clone();
        if let Some(store) = store {
            lock(&store).set_pinned(rel, sha, mt, on);
        }
    }

    /// 금고 관리(0x1411): 보관 현황(`list`·`versions`), 버전·파일·폴더 삭제(`delete_version`·`delete_rel`), 무결성 검사(`verify`).
    /// 보관소가 있어야 하고 금고가 켜져 있어야 한다. 삭제는 분당 30번까지, 고정한 버전은 지우지 않는다.
    fn on_admin(self: &Arc<Self>, device: &str, v: &Value) {
        let req = req_of(v);
        let op = v.get("op").and_then(Value::as_str).unwrap_or("");
        let body = self.admin(op, v, device, &req);
        if let Some(mut b) = body {
            b["req"] = json!(req);
            let t = MsgType::VaultAdminRes;
            self.sink.send_ctl(device, t, Message::Other(t, b));
        }
    }

    fn admin(self: &Arc<Self>, op: &str, v: &Value, device: &str, req: &str) -> Option<Value> {
        if !self.enabled() {
            return Some(
                json!({"status":"disabled","message":"노트북에서 안전 금고를 켜지 않았어요."}),
            );
        }
        let Some(store) = lock(&self.st).store.clone() else {
            return Some(
                json!({"status":"no_store","message":"노트북 버전 보관소가 꺼져 있어요(보안 저장소 열쇠를 쓸 수 없을 수 있어요)."}),
            );
        };
        let rel = v.get("rel").and_then(Value::as_str).unwrap_or("");
        if matches!(op, "delete_version" | "delete_rel") {
            let mut st = lock(&self.st);
            let now = Instant::now();
            while st
                .admin_ops
                .front()
                .is_some_and(|t| now.duration_since(*t) > Duration::from_secs(60))
            {
                st.admin_ops.pop_front();
            }
            if st.admin_ops.len() >= 30 {
                return Some(json!({"status":"rate","message":"잠시 후에 다시 시도해 주세요."}));
            }
            st.admin_ops.push_back(now);
        }
        match op {
            "list" => {
                let s = lock(&store);
                let files: Vec<_> = s.summary().into_iter().take(300).collect();
                let catchup: usize = files.iter().map(|f| f.catchup).sum();
                Some(
                    json!({"status":"ok","files":files,"versions":s.versions().len(),
                    "bytes":s.total_bytes(),"encrypted":s.encrypted(),"catchup":catchup,
                    "limits":{"per_file":crate::vault_store::MAX_PER_FILE,"versions":crate::vault_store::MAX_VERSIONS,
                              "bytes":crate::vault_store::MAX_BYTES,"pinned":crate::vault_store::MAX_PINNED,
                              "one":MAX_ONE}}),
                )
            }
            "versions" => {
                let s = lock(&store);
                let vs: Vec<Value> = s.versions().iter().rev().filter(|x| x.rel == rel).take(60)
                    .map(|x| json!({"sha":x.sha,"size":x.size,"mtime_ms":x.mtime_ms,"pinned":x.pinned,"origin":x.origin.code()}))
                    .collect();
                Some(json!({"status":"ok","rel":rel,"items":vs}))
            }
            "delete_version" => {
                let sha = v.get("sha").and_then(Value::as_str).unwrap_or("");
                let mt = v.get("mtime_ms").and_then(Value::as_u64);
                let r = lock(&store).delete_version(rel, sha, mt);
                Some(match r {
                    Ok(()) => {
                        lock(&self.st).last = "폰의 요청으로 보관된 버전 하나를 지웠어요.".into();
                        json!({"status":"ok","deleted":1})
                    }
                    Err("pinned") => {
                        json!({"status":"pinned","message":"고정한 버전은 먼저 고정을 풀어야 지울 수 있어요."})
                    }
                    Err(_) => json!({"status":"gone","message":"이미 없는 버전이에요."}),
                })
            }
            "delete_rel" => {
                if rel.is_empty() || rel.len() > 400 || rel.contains("..") || rel.contains('\\') {
                    return Some(json!({"status":"invalid","message":"이름이 올바르지 않아요."}));
                }
                let (n, kept) = lock(&store).delete_rel(rel);
                lock(&self.st).last = format!("폰의 요청으로 보관된 버전 {n}개를 지웠어요.");
                Some(json!({"status":"ok","deleted":n,"kept_pinned":kept}))
            }
            "verify" => {
                // 큰 파일이 있으면 오래 걸리므로 따로 돌리고 끝나면 답한다.
                let (me, dev, rq) = (self.clone(), device.to_string(), req.to_string());
                let _ = std::thread::Builder::new().name("lb-vault-verify".into()).spawn(move || {
                    // 보관소 잠금은 목록을 복사할 때와 결과를 거를 때만 잠깐 잡는다(큰 파일을 읽는 동안 다른 요청이 멎지 않게).
                    let job = lock(&store).verify_job();
                    let (checked, bad) = job.run();
                    let bad: Vec<(String, String)> = {
                        let g = lock(&store);
                        bad.into_iter().filter(|(r, s)| g.has_version(r, s)).collect()
                    };
                    let items: Vec<Value> = bad.iter().take(50).map(|(r, s)| json!({"rel":r,"sha":s})).collect();
                    me.reply(&dev, MsgType::VaultAdminRes, json!({"req":rq,"status":"ok","checked":checked,"bad":items.len(),"items":items}));
                });
                None
            }
            _ => Some(json!({"status":"invalid","message":"알 수 없는 요청이에요."})),
        }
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
        if v.get("data").is_none() {
            // 내용 없이 (rel, sha)만 온 요청: 노트북 로컬 보관소의 버전으로 복원한다(큰 파일).
            let rel = v
                .get("rel")
                .and_then(Value::as_str)
                .ok_or(RestoreError::Invalid)?;
            let sha = v
                .get("sha")
                .and_then(Value::as_str)
                .ok_or(RestoreError::Invalid)?;
            let mt = v.get("mtime_ms").and_then(Value::as_u64);
            let store = lock(&self.st).store.clone();
            let store = store.ok_or(RestoreError::Gone)?;
            let s = lock(&store);
            let ver_sha = s
                .find(rel, sha, mt)
                .map(|v| v.sha.clone())
                .ok_or(RestoreError::Gone)?;
            return write_restored_from_store(&root, name, &s, &ver_sha);
        }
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
        if data.len() > MAX_FILE {
            return Err(RestoreError::TooLarge); // 프레임에 담아 보낸 내용은 40 KiB까지(큰 파일은 노트북 보관소에서 복원)
        }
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
            MsgType::VaultStatusRequest
                | MsgType::VaultWant
                | MsgType::VaultRestore
                | MsgType::VaultPin
                | MsgType::VaultAdmin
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
            MsgType::VaultPin => self.0.on_pin(v),
            MsgType::VaultAdmin => self.0.on_admin(device_id, v),
            _ => self.0.on_restore(device_id, v),
        }
        true
    }

    fn features(&self) -> Vec<String> {
        vec![
            FEATURE.to_string(),
            FEATURE_BIG.to_string(),
            FEATURE_ADMIN.to_string(),
        ]
    }
}

#[cfg(test)]
#[path = "vault_tests.rs"]
mod tests;
