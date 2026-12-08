//! 폴더 전송 검증(규격 5.8). 폴더 1개 = 여러 FILE_OFFER(파트)의 묶음이다.
//!
//! [`FolderAssembly`]는 같은 `folder_id`의 파트를 모아 파트 간 일관성(`part`·`part_count`·
//! `total_files`·`folder.total_size`·합계·`dirs`와 `files` 겹침·같은 경로 이름 충돌)을 본다.
//! 파트는 순서 없이 도착할 수 있으므로 이름 충돌의 `(2)` 번호는 **도착 순서**로 정해진다(한 파트 안에서는
//! `files` 순서 -> `dirs` 순서).
//!
//! 검사 순서(한 파트): 3011(offer 일관성) -> 4003(중계 2 GB, `folder.total_size` 포함) -> 3011/3012(폴더
//! 숫자 필드) -> 3008(경로 구성요소) -> 3011(`name`≠마지막 구성요소) -> 3012(깊이·원문 길이) -> 3012(빈 폴더 수)
//! -> 3011(`dirs` 겹침·파트 일관성·합계) -> 3012(최종 경로 길이).

use crate::error::ErrorCode;
use crate::filename::{collision_key, sanitize_filename, with_suffix, with_suffix_no_ext};
use crate::message::{FileOffer, FolderInfo, Route};
use crate::offer::{check_base, ValidatedFolderPart, ValidatedOffer, RELAY_MAX_TOTAL};
use crate::util::uuid_to_bytes;
use std::collections::{BTreeMap, HashMap, HashSet};
use unicode_normalization::UnicodeNormalization;

/// 파일의 부모 폴더 단계 수 상한(`dirs[]` 항목은 구성요소 수). `root`는 세지 않는다.
pub const MAX_DEPTH: usize = 16;
/// `rel_path`·`dirs[]` 항목 전체 상한(UTF-8 바이트). 받은 원문과 최종 경로 둘 다 검사한다.
pub const MAX_REL_PATH_BYTES: usize = 512;
/// 폴더 전체 파일 수 상한(중계는 [`MAX_RELAY_FILES`]).
pub const MAX_TOTAL_FILES: u64 = 5_000;
pub const MAX_RELAY_FILES: u64 = 1_000;
/// 빈 폴더(`dirs`) 합계 상한.
pub const MAX_DIRS: usize = 1_000;
/// 중계 폴더 전송의 파트 수 상한.
pub const MAX_RELAY_PARTS: u64 = 20;
/// 파트 본문(제어 JSON) 권장 상한(56 KiB, 64 KiB에 여유). 보내는 쪽이 파트를 나눌 때 쓴다.
pub const PART_BODY_TARGET_BYTES: usize = 56 * 1024;
/// Windows 기본 경로 한계(UTF-16 코드 단위, 긴 경로 설정 전, **[검증 필요]**).
pub const WINDOWS_MAX_PATH_UTF16: usize = 260;
/// macOS 경로 한계(바이트, **[검증 필요]**).
pub const MACOS_MAX_PATH_BYTES: usize = 1024;

/// 저장 폴더 + `root` + 최종 상대 경로를 이은 전체 경로가 OS 한계 안인지(5.8 "실제 저장 경로").
/// `limit_utf16`이 `Some(n)`이면 UTF-16 코드 단위 수, `limit_bytes`가 `Some(n)`이면 UTF-8 바이트
/// 수를 본다. 넘으면 `FolderLimit`(3012).
pub fn check_full_path_limit(
    full_path: &str,
    limit_utf16: Option<usize>,
    limit_bytes: Option<usize>,
) -> Result<(), ErrorCode> {
    if limit_utf16.is_some_and(|n| full_path.encode_utf16().count() > n)
        || limit_bytes.is_some_and(|n| full_path.len() > n)
    {
        return Err(ErrorCode::FolderLimit);
    }
    Ok(())
}

/// 한 폴더 안의 이름 공간(같은 부모 아래 파일·폴더가 함께 쓴다).
#[derive(Clone, Default)]
struct DirNode {
    /// 보낸 쪽 폴더(NFC 원문 구성요소) -> (최종 이름, 자식 노드).
    dirs: HashMap<String, (String, usize)>,
    /// 최종 이름의 비교 키(NFC + 전체 대소문자 접기).
    used: HashSet<String>,
    /// (파일 여부, 정리된 이름) -> 다음에 시도할 `(n)` 번호.
    next: HashMap<(bool, String), u32>,
}

impl DirNode {
    /// 같은 이름이 이미 있으면 `이름 (2)`, `(3)`...을 붙여 유일한 최종 이름을 돌려준다.
    /// 파일은 확장자 앞, 폴더는 이름 끝에 붙인다.
    fn unique(&mut self, node: usize, san: &str, is_file: bool, log: &mut Undo) -> String {
        let key = collision_key(san);
        if self.used.insert(key.clone()) {
            log.ops.push(NodeOp::Used(node, key));
            return san.to_string();
        }
        let nk = (is_file, san.to_string());
        log.ops
            .push(NodeOp::Next(node, nk.clone(), self.next.get(&nk).copied()));
        let slot = self.next.entry(nk).or_insert(2);
        loop {
            let cand = if is_file {
                with_suffix(san, *slot)
            } else {
                with_suffix_no_ext(san, *slot)
            };
            *slot += 1;
            let key = collision_key(&cand);
            if self.used.insert(key.clone()) {
                log.ops.push(NodeOp::Used(node, key));
                return cand;
            }
        }
    }
}

/// 이름 공간 변경 하나(되돌리기용).
enum NodeOp {
    /// `used`에 새로 넣은 키.
    Used(usize, String),
    /// `next`의 이전 값(없었으면 `None`).
    Next(usize, (bool, String), Option<u32>),
    /// `dirs`에 새로 넣은 키.
    Dir(usize, String),
}

/// 한 파트를 추가하는 동안의 변경 기록. 실패하면 이것만 거꾸로 되돌린다(전체 복제 없음).
struct Undo {
    ops: Vec<NodeOp>,
    arena_len: usize,
    files_seen: u64,
    size_seen: u64,
    file_anc: Vec<String>,
    dirs_raw: Vec<String>,
    dirs_anc: Vec<String>,
}

#[derive(Clone)]
struct PartRecord {
    transfer_id: [u8; 16],
    offer: FileOffer,
    result: ValidatedOffer,
}

/// 같은 `folder_id`의 파트를 모아 검증한다. 실패한 파트는 상태를 바꾸지 않는다.
#[derive(Clone)]
pub struct FolderAssembly {
    folder_id: [u8; 16],
    root_raw: String,
    root: String,
    part_count: u64,
    total_files: u64,
    total_size: u64,
    arena: Vec<DirNode>,
    /// 파일의 조상 폴더(NFC 원문 경로 접두).
    file_anc: HashSet<String>,
    /// `dirs[]` 항목(NFC 원문 경로).
    dirs_raw: HashSet<String>,
    /// `dirs[]` 항목의 진짜 조상.
    dirs_anc: HashSet<String>,
    files_seen: u64,
    size_seen: u64,
    parts: BTreeMap<u64, PartRecord>,
}

fn nfc(s: &str) -> String {
    s.nfc().collect()
}

/// 검사를 통과한 경로의 구성요소.
struct Comps {
    /// NFC 원문 구성요소(보낸 쪽 폴더의 정체성).
    raw: Vec<String>,
    /// 5.7로 정리한 구성요소.
    san: Vec<String>,
}

/// `/`로 쪼개 모든 구성요소에 5.7 파일명 규칙을 적용한다. 빈 구성요소(`a//b`, 앞뒤 `/`, UNC),
/// `.`, `..`, `\`, 드라이브 표기, 제어·서식 문자는 3008. 깊이·원문 길이는 3012.
fn split_path(path: &str, is_dir_entry: bool) -> Result<Comps, ErrorCode> {
    let mut raw = Vec::new();
    let mut san = Vec::new();
    for c in path.split('/') {
        san.push(sanitize_filename(c)?);
        raw.push(nfc(c));
    }
    let depth = if is_dir_entry {
        raw.len()
    } else {
        raw.len() - 1
    };
    if depth > MAX_DEPTH || path.len() > MAX_REL_PATH_BYTES {
        return Err(ErrorCode::FolderLimit);
    }
    Ok(Comps { raw, san })
}

/// 경로 접두(진짜 조상)들: `a/b/c` -> `a`, `a/b`.
fn proper_prefixes(raw: &[String]) -> Vec<String> {
    (1..raw.len()).map(|i| raw[..i].join("/")).collect()
}

impl FolderAssembly {
    /// 첫 파트의 `folder` 객체로 시작한다. `folder_id`가 UUID가 아니면 `Malformed`, `root`가 5.7
    /// 파일명 규칙에 어긋나면 3008.
    pub fn new(info: &FolderInfo) -> Result<Self, ErrorCode> {
        let folder_id = uuid_to_bytes(&info.folder_id).ok_or(ErrorCode::Malformed)?;
        let root = sanitize_filename(&info.root)?;
        Ok(FolderAssembly {
            folder_id,
            root_raw: info.root.clone(),
            root,
            part_count: info.part_count,
            total_files: info.total_files,
            total_size: info.total_size,
            arena: vec![DirNode::default()],
            file_anc: HashSet::new(),
            dirs_raw: HashSet::new(),
            dirs_anc: HashSet::new(),
            files_seen: 0,
            size_seen: 0,
            parts: BTreeMap::new(),
        })
    }

    pub fn folder_id(&self) -> [u8; 16] {
        self.folder_id
    }

    /// 지금까지 받은 파트 수.
    pub fn parts_received(&self) -> usize {
        self.parts.len()
    }

    /// `part_count`개 파트가 모두 모였는지.
    pub fn is_complete(&self) -> bool {
        self.parts.len() as u64 == self.part_count
    }

    /// 파트 하나를 일반 offer 검사(3011/4003)부터 폴더 검사까지 전부 수행해 추가한다.
    pub fn add_part(
        &mut self,
        offer: &FileOffer,
        chunk_size_max: u32,
    ) -> Result<ValidatedOffer, ErrorCode> {
        if crate::offer::is_folder_offer(offer) && offer.folder.is_none() {
            return Err(ErrorCode::InconsistentOffer);
        }
        let tid = check_base(offer, chunk_size_max)?;
        self.add_part_after_base(offer, tid)
    }

    /// 일반 offer 검사를 이미 마친 파트를 추가한다(`validate_offer` 내부용).
    pub(crate) fn add_part_after_base(
        &mut self,
        offer: &FileOffer,
        transfer_id: [u8; 16],
    ) -> Result<ValidatedOffer, ErrorCode> {
        let mut log = Undo {
            ops: Vec::new(),
            arena_len: self.arena.len(),
            files_seen: self.files_seen,
            size_seen: self.size_seen,
            file_anc: Vec::new(),
            dirs_raw: Vec::new(),
            dirs_anc: Vec::new(),
        };
        let r = self.add_inner(offer, transfer_id, &mut log);
        if r.is_err() {
            self.rollback(log);
        }
        r
    }

    /// `add_inner`가 실패하기 전까지의 변경을 되돌린다.
    fn rollback(&mut self, log: Undo) {
        for op in log.ops.into_iter().rev() {
            // 새로 만든 노드(`arena_len` 이후)는 아래에서 통째로 잘라 낸다.
            match op {
                NodeOp::Used(n, k) => {
                    if n < log.arena_len {
                        self.arena[n].used.remove(&k);
                    }
                }
                NodeOp::Next(n, k, old) => {
                    if n < log.arena_len {
                        match old {
                            Some(v) => self.arena[n].next.insert(k, v),
                            None => self.arena[n].next.remove(&k),
                        };
                    }
                }
                NodeOp::Dir(n, k) => {
                    if n < log.arena_len {
                        self.arena[n].dirs.remove(&k);
                    }
                }
            }
        }
        self.arena.truncate(log.arena_len);
        self.files_seen = log.files_seen;
        self.size_seen = log.size_seen;
        for k in &log.file_anc {
            self.file_anc.remove(k);
        }
        for k in &log.dirs_raw {
            self.dirs_raw.remove(k);
        }
        for k in &log.dirs_anc {
            self.dirs_anc.remove(k);
        }
    }

    fn add_inner(
        &mut self,
        offer: &FileOffer,
        transfer_id: [u8; 16],
        log: &mut Undo,
    ) -> Result<ValidatedOffer, ErrorCode> {
        let bad = ErrorCode::InconsistentOffer;
        let info = offer.folder.as_ref().ok_or(bad)?;
        let is_relay = offer.route == Route::Relay;

        // 같은 폴더의 파트인지(②): folder_id·root·part_count·total_files·folder.total_size가 같아야 한다.
        if uuid_to_bytes(&info.folder_id).ok_or(ErrorCode::Malformed)? != self.folder_id
            || info.root != self.root_raw
            || info.part_count != self.part_count
            || info.total_files != self.total_files
            || info.total_size != self.total_size
        {
            return Err(bad);
        }

        // 폴더 숫자 필드: part < part_count <= total_files, 파트마다 파일 1개 이상(①).
        let n_files = offer.files.len() as u64;
        if self.part_count == 0
            || info.part >= self.part_count
            || self.part_count > self.total_files
            || n_files > self.total_files
            || offer.total_size > self.total_size
        {
            return Err(bad);
        }
        if self.part_count == 1
            && (n_files != self.total_files || offer.total_size != self.total_size)
        {
            return Err(bad);
        }
        // 중계: 폴더 합계 2 GB(4003), 파일 1,000개·파트 20개(3012).
        if is_relay && self.total_size > RELAY_MAX_TOTAL {
            return Err(ErrorCode::RelaySizeLimit);
        }
        if self.total_files > MAX_TOTAL_FILES
            || (is_relay
                && (self.total_files > MAX_RELAY_FILES || self.part_count > MAX_RELAY_PARTS))
        {
            return Err(ErrorCode::FolderLimit);
        }

        // 같은 파트의 재제안(5.4: 같은 transfer_id)은 처음 결과를 그대로 돌려준다. 내용이 다르면 3011.
        if let Some(prev) = self.parts.get(&info.part) {
            return if prev.transfer_id == transfer_id && prev.offer == *offer {
                let mut r = prev.result.clone();
                if let Some(f) = r.folder.as_mut() {
                    f.complete = self.is_complete();
                }
                Ok(r)
            } else {
                Err(bad) // ③ 같은 part 번호가 다른 transfer_id(또는 다른 내용)로 옴
            };
        }
        if self.parts.values().any(|p| p.transfer_id == transfer_id) {
            return Err(bad); // 같은 transfer_id를 다른 파트에 재사용
        }

        // 경로 구성요소 검사(3008), name 일치(3011), 깊이·원문 길이(3012).
        let mut files: Vec<Comps> = Vec::with_capacity(offer.files.len());
        for f in &offer.files {
            let rp = f.rel_path.as_deref().ok_or(bad)?;
            let c = split_path(rp, false)?;
            if c.raw.last().map(String::as_str) != Some(nfc(&f.name).as_str()) {
                return Err(bad);
            }
            files.push(c);
        }
        let dir_list: &[String] = offer.dirs.as_deref().unwrap_or(&[]);
        let mut dirs: Vec<Comps> = Vec::with_capacity(dir_list.len());
        for d in dir_list {
            dirs.push(split_path(d, true)?);
        }
        let dirs_total = self.dirs_raw.len() + dirs.len();
        if dirs_total > MAX_DIRS {
            return Err(ErrorCode::FolderLimit);
        }

        // 빈 폴더 정의 위반(3011): 중복, 파일의 부모·조상, 다른 빈 폴더의 조상.
        for c in &files {
            for a in proper_prefixes(&c.raw) {
                if self.dirs_raw.contains(&a) {
                    return Err(bad);
                }
                if self.file_anc.insert(a.clone()) {
                    log.file_anc.push(a);
                }
            }
        }
        for c in &dirs {
            let p = c.raw.join("/");
            if self.dirs_raw.contains(&p)
                || self.file_anc.contains(&p)
                || self.dirs_anc.contains(&p)
            {
                return Err(bad);
            }
            let anc = proper_prefixes(&c.raw);
            if anc.iter().any(|a| self.dirs_raw.contains(a)) {
                return Err(bad);
            }
            self.dirs_raw.insert(p.clone());
            log.dirs_raw.push(p);
            for a in anc {
                if self.dirs_anc.insert(a.clone()) {
                    log.dirs_anc.push(a);
                }
            }
        }

        // 합계(④): 즉시 초과 또는 마지막 파트에서 불일치.
        self.files_seen += n_files;
        self.size_seen = self.size_seen.checked_add(offer.total_size).ok_or(bad)?;
        if self.files_seen > self.total_files || self.size_seen > self.total_size {
            return Err(bad);
        }
        let complete = self.parts.len() as u64 + 1 == self.part_count;
        if complete && (self.files_seen != self.total_files || self.size_seen != self.total_size) {
            return Err(bad);
        }

        // 이름 배치: files 순서 -> dirs 순서. 최종 경로 512바이트 초과는 3012(자르지 않는다).
        let mut saved_paths = Vec::with_capacity(files.len());
        let mut renamed = Vec::with_capacity(files.len());
        for (f, c) in offer.files.iter().zip(&files) {
            let fin = self.place(c, false, log);
            let p = fin.join("/");
            if p.len() > MAX_REL_PATH_BYTES {
                return Err(ErrorCode::FolderLimit);
            }
            renamed.push(p != nfc(f.rel_path.as_deref().unwrap_or("")));
            saved_paths.push(p);
        }
        let mut saved_dirs = Vec::with_capacity(dirs.len());
        for c in &dirs {
            let p = self.place(c, true, log).join("/");
            if p.len() > MAX_REL_PATH_BYTES {
                return Err(ErrorCode::FolderLimit);
            }
            saved_dirs.push(p);
        }

        let saved_names = saved_paths
            .iter()
            .map(|p| p.rsplit('/').next().unwrap_or(p).to_string())
            .collect();
        let result = ValidatedOffer {
            transfer_id,
            saved_names,
            folder: Some(ValidatedFolderPart {
                folder_id: self.folder_id,
                root: self.root.clone(),
                part: info.part,
                part_count: self.part_count,
                saved_paths,
                renamed,
                saved_dirs,
                complete,
            }),
        };
        self.parts.insert(
            info.part,
            PartRecord {
                transfer_id,
                offer: offer.clone(),
                result: result.clone(),
            },
        );
        Ok(result)
    }

    /// 경로를 트리에 놓고 최종 구성요소를 돌려준다. 폴더 이름이 바뀌면 그 아래도 같이 바뀐다.
    fn place(&mut self, c: &Comps, leaf_is_dir: bool, log: &mut Undo) -> Vec<String> {
        let mut node = 0usize;
        let mut out = Vec::with_capacity(c.san.len());
        let last = c.san.len() - 1;
        for (i, (raw, san)) in c.raw.iter().zip(&c.san).enumerate() {
            if i == last && !leaf_is_dir {
                out.push(self.arena[node].unique(node, san, true, log));
                break;
            }
            if let Some((name, child)) = self.arena[node].dirs.get(raw).cloned() {
                out.push(name);
                node = child;
            } else {
                let name = self.arena[node].unique(node, san, false, log);
                let child = self.arena.len();
                self.arena.push(DirNode::default());
                self.arena[node]
                    .dirs
                    .insert(raw.clone(), (name.clone(), child));
                log.ops.push(NodeOp::Dir(node, raw.clone()));
                out.push(name);
                node = child;
            }
        }
        out
    }
}
