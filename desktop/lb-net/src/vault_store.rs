//! 안전 금고의 노트북 쪽 로컬 버전 보관소. 폰이 끊겨 있는 동안 바뀐 중간 버전도 여기에 남아, 연결되면 폰이 전부 따라잡는다.
//!
//! 위치는 사용자가 고른 폴더 **밖**인 앱 데이터 폴더의 `vault/<폴더 해시>`다(지키는 폴더를 어지럽히지 않고, 스스로 다시 감지되지 않는다).
//! 구조: `index.json`(버전 목록) + `blobs/<평문 sha256>`(내용, 같은 내용은 한 번만). **폰이 준 `rel`은 이름표로만 쓰고 파일 경로로는 쓰지 않는다**
//! (파일 이름은 검증된 소문자 hex 64자뿐이다).
//! 암호화(규격 2.31): [`VaultCrypt`]가 있으면 내용 파일은 AES-256-GCM 조각 암호문이다(없던 예전 평문 파일은 열 때 한 번 암호화로 바꾼다).
//! 큰 파일(최대 2 GiB)은 조각 단위로 읽고 써서 메모리에 통째로 올리지 않는다([`VersionStore::add_path`]).
//! 한도: 파일마다 [`MAX_PER_FILE`]개, 전체 [`MAX_VERSIONS`]개·[`MAX_BYTES`] 바이트. 넘으면 오래된 것부터 지우고 고정한 버전은 지우지 않는다(고정은 [`MAX_PINNED`]개까지).
use crate::vault_crypt::{self, VaultCrypt};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, HashSet};
use std::fs;
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::sync::Arc;

pub const MAX_PER_FILE: usize = 30;
pub const MAX_VERSIONS: usize = 1500;
pub const MAX_BYTES: u64 = 4 * 1024 * 1024 * 1024;
pub const MAX_PINNED: usize = 50;
/// 보관할 수 있는 파일 하나의 최대 크기.
pub const MAX_ONE: u64 = 2 * 1024 * 1024 * 1024;
/// 한 번에 메모리로 읽어 주는 최대 크기([`VersionStore::read`]). 이보다 크면 스트림 함수를 쓴다.
pub const MAX_READ: u64 = 64 * 1024 * 1024;

/// 버전이 만들어진 경위. `Catchup`은 앱이 꺼져 있는 동안 바뀐 파일을 시작할 때 mtime으로 알아채고 보관한 것(그 사이의 중간 저장본은 존재하지 않는다).
#[derive(Debug, Clone, Copy, PartialEq, Eq, serde::Serialize)]
pub enum Origin {
    Live,
    Catchup,
    /// 보관소가 이 파일을 처음 본 시점의 내용(그 전 기록은 없다).
    Baseline,
}

impl Origin {
    pub fn code(self) -> &'static str {
        match self {
            Origin::Live => "live",
            Origin::Catchup => "catchup",
            Origin::Baseline => "baseline",
        }
    }
    fn from_code(s: &str) -> Origin {
        match s {
            "catchup" => Origin::Catchup,
            "baseline" => Origin::Baseline,
            _ => Origin::Live,
        }
    }
}

/// 보관 요청의 상황 힌트.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum AddKind {
    /// 앱이 켜져 있는 동안 본 변화.
    Live,
    /// 앱을 켠 뒤 첫 훑기: 보관소에 이전 버전이 있으면 catch-up, 없으면 baseline.
    FirstScan,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Ver {
    pub seq: u64,
    pub rel: String,
    pub sha: String,
    pub size: u64,
    pub mtime_ms: u64,
    pub pinned: bool,
    pub origin: Origin,
}

/// 파일 하나의 보관 현황(폰 화면용).
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
pub struct RelSummary {
    pub rel: String,
    pub versions: usize,
    pub pinned: usize,
    pub catchup: usize,
    pub bytes: u64,
    pub latest_mtime_ms: u64,
}

pub struct VersionStore {
    dir: PathBuf,
    vers: Vec<Ver>,
    next: u64,
    crypt: Option<Arc<VaultCrypt>>,
    max_bytes: u64,
}

/// 보관소 잠금 없이 돌리는 무결성 검사 작업표.
pub struct VerifyJob {
    dir: PathBuf,
    crypt: Option<Arc<VaultCrypt>>,
    entries: Vec<(String, String, u64)>,
}

impl VerifyJob {
    /// (확인한 내용 수, 깨진 버전의 (rel, sha) 목록). 같은 내용은 한 번만 확인한다.
    pub fn run(&self) -> (usize, Vec<(String, String)>) {
        let mut seen: BTreeMap<&str, bool> = BTreeMap::new();
        let mut bad = Vec::new();
        for (rel, sha, size) in &self.entries {
            let ok = *seen.entry(sha.as_str()).or_insert_with(|| {
                valid_sha(sha)
                    && read_blob(&self.dir, &self.crypt, sha, *size, &mut std::io::sink())
            });
            if !ok {
                bad.push((rel.clone(), sha.clone()));
            }
        }
        (seen.len(), bad)
    }
}

fn read_blob(
    dir: &Path,
    crypt: &Option<Arc<VaultCrypt>>,
    sha: &str,
    size: u64,
    w: &mut dyn Write,
) -> bool {
    let blob = dir.join("blobs").join(sha);
    let Ok(mut f) = fs::File::open(&blob) else {
        return false;
    };
    let mut hw = HashWrite {
        w,
        h: Sha256::new(),
        n: 0,
    };
    let ok = match crypt {
        Some(c) => {
            let mut head = [0u8; 4];
            let is_enc = f.read_exact(&mut head).is_ok() && vault_crypt::is_encrypted(&head);
            if !is_enc {
                return false; // 열 때 바뀌었어야 하는 평문 파일 → 신뢰하지 않는다
            }
            drop(f);
            let Ok(mut f2) = fs::File::open(&blob) else {
                return false;
            };
            c.decrypt_stream(sha, size, &mut f2, &mut hw).is_ok()
        }
        None => std::io::copy(&mut f, &mut hw).is_ok(),
    };
    ok && hw.n == size && hex(hw.h.finalize()) == sha
}

pub fn valid_sha(s: &str) -> bool {
    s.len() == 64
        && s.bytes()
            .all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c))
}

fn hex(d: impl AsRef<[u8]>) -> String {
    d.as_ref().iter().map(|b| format!("{b:02x}")).collect()
}

/// 해시를 계산하면서 읽은 만큼 세는 읽기 감싸개.
struct HashRead<'a, R: Read> {
    r: &'a mut R,
    h: Sha256,
    n: u64,
}
impl<R: Read> Read for HashRead<'_, R> {
    fn read(&mut self, b: &mut [u8]) -> std::io::Result<usize> {
        let k = self.r.read(b)?;
        self.h.update(&b[..k]);
        self.n += k as u64;
        Ok(k)
    }
}

/// 쓰면서 해시를 계산하는 감싸개.
struct HashWrite<W: Write> {
    w: W,
    h: Sha256,
    n: u64,
}
impl<W: Write> Write for HashWrite<W> {
    fn write(&mut self, b: &[u8]) -> std::io::Result<usize> {
        let k = self.w.write(b)?;
        self.h.update(&b[..k]);
        self.n += k as u64;
        Ok(k)
    }
    fn flush(&mut self) -> std::io::Result<()> {
        self.w.flush()
    }
}

impl VersionStore {
    /// 암호화 없이 연다(시험·예전 호환). 제품은 [`VersionStore::open_with`]를 쓴다.
    pub fn open(dir: &Path) -> Option<VersionStore> {
        Self::open_with(dir, None)
    }

    /// 폴더를 열고(없으면 만든다) 목록을 읽는다. 깨진 목록은 빈 것으로 시작한다(내용 파일은 쓰이지 않으면 정리된다).
    /// `crypt`가 있으면 예전 평문 내용 파일을 암호화 형식으로 바꾼다.
    pub fn open_with(dir: &Path, crypt: Option<Arc<VaultCrypt>>) -> Option<VersionStore> {
        fs::create_dir_all(dir.join("blobs")).ok()?;
        let mut s = VersionStore {
            dir: dir.to_path_buf(),
            vers: Vec::new(),
            next: 1,
            crypt,
            max_bytes: MAX_BYTES,
        };
        s.load();
        s.gc();
        s.migrate_plain();
        Some(s)
    }

    pub fn set_max_bytes(&mut self, b: u64) {
        self.max_bytes = b.max(64 * 1024 * 1024);
    }

    pub fn encrypted(&self) -> bool {
        self.crypt.is_some()
    }

    fn blob(&self, sha: &str) -> PathBuf {
        self.dir.join("blobs").join(sha)
    }

    fn size_of(&self, sha: &str) -> Option<u64> {
        self.vers.iter().find(|v| v.sha == sha).map(|v| v.size)
    }

    /// 예전 평문 내용 파일을 암호화 파일로 바꾼다(해시가 맞는 것만; 안 맞으면 그대로 두면 읽을 때 거절된다).
    fn migrate_plain(&mut self) {
        let Some(c) = self.crypt.clone() else {
            return;
        };
        let shas: Vec<(String, u64)> = self
            .vers
            .iter()
            .map(|v| (v.sha.clone(), v.size))
            .collect::<BTreeMap<_, _>>()
            .into_iter()
            .collect();
        for (sha, size) in shas {
            let p = self.blob(&sha);
            let mut head = [0u8; 4];
            let plain = fs::File::open(&p)
                .and_then(|mut f| f.read_exact(&mut head))
                .is_ok()
                && !vault_crypt::is_encrypted(&head);
            if !plain {
                continue;
            }
            let tmp = self.dir.join("blobs").join(format!("{sha}.tmp"));
            let ok = (|| -> std::io::Result<bool> {
                let mut f = fs::File::open(&p)?;
                let mut hr = HashRead {
                    r: &mut f,
                    h: Sha256::new(),
                    n: 0,
                };
                std::io::copy(&mut hr, &mut std::io::sink())?;
                if hex(hr.h.finalize()) != sha || hr.n != size {
                    return Ok(false);
                }
                let mut f = fs::File::open(&p)?;
                let mut o = fs::File::create(&tmp)?;
                c.encrypt_stream(&sha, size, &mut f, &mut o)?;
                o.sync_all()?;
                Ok(true)
            })()
            .unwrap_or(false);
            if ok && fs::rename(&tmp, &p).is_ok() {
                continue;
            }
            let _ = fs::remove_file(&tmp);
        }
    }

    /// 오래된 것부터(보관 순서).
    pub fn versions(&self) -> &[Ver] {
        &self.vers
    }

    pub fn total_bytes(&self) -> u64 {
        let mut seen = HashSet::new();
        self.vers
            .iter()
            .filter(|v| seen.insert(v.sha.clone()))
            .map(|v| v.size)
            .sum()
    }

    pub fn latest_sha(&self, rel: &str) -> Option<&str> {
        self.latest(rel).map(|v| v.sha.as_str())
    }

    pub fn latest(&self, rel: &str) -> Option<&Ver> {
        self.vers.iter().rev().find(|v| v.rel == rel)
    }

    /// (rel, sha[, mtime])에 맞는 버전. mtime이 있으면 정확히 같은 것을 먼저 찾는다.
    pub fn find(&self, rel: &str, sha: &str, mtime_ms: Option<u64>) -> Option<&Ver> {
        let mut it = self.vers.iter().filter(|v| v.rel == rel && v.sha == sha);
        if let Some(m) = mtime_ms {
            if let Some(v) = self
                .vers
                .iter()
                .find(|v| v.rel == rel && v.sha == sha && v.mtime_ms == m)
            {
                return Some(v);
            }
        }
        it.next()
    }

    fn origin_for(&self, rel: &str, kind: AddKind) -> Origin {
        match kind {
            AddKind::Live => Origin::Live,
            AddKind::FirstScan if self.latest(rel).is_some() => Origin::Catchup,
            AddKind::FirstScan => Origin::Baseline,
        }
    }

    /// 새 버전을 보관한다. 해시가 안 맞거나 같은 파일의 직전 버전과 내용이 같으면 false.
    pub fn add(&mut self, rel: &str, sha: &str, mtime_ms: u64, data: &[u8]) -> bool {
        self.add_kind(rel, sha, mtime_ms, data, AddKind::Live)
    }

    pub fn add_kind(
        &mut self,
        rel: &str,
        sha: &str,
        mtime_ms: u64,
        data: &[u8],
        kind: AddKind,
    ) -> bool {
        if rel.is_empty()
            || data.is_empty()
            || !valid_sha(sha)
            || super::vault::sha_hex(data) != sha
        {
            return false;
        }
        if self.latest_sha(rel) == Some(sha) {
            return false;
        }
        if !self.blob(sha).is_file()
            && self
                .write_blob(sha, data.len() as u64, &mut &data[..])
                .is_err()
        {
            return false;
        }
        self.push_ver(rel, sha, mtime_ms, data.len() as u64, kind);
        true
    }

    /// 파일을 조각 단위로 읽어 보관한다(최대 [`MAX_ONE`]). 해시는 읽으면서 계산한다. 다음 값을 돌려준다:
    /// `Some((sha, 새로 보관했는가))`, 읽지 못했거나 읽는 도중 파일이 바뀌었으면 `None`.
    pub fn add_path(
        &mut self,
        rel: &str,
        mtime_ms: u64,
        path: &Path,
        kind: AddKind,
    ) -> Option<(String, bool)> {
        if rel.is_empty() {
            return None;
        }
        let size = fs::metadata(path).ok()?.len();
        if size == 0 || size > MAX_ONE {
            return None;
        }
        let mut f = fs::File::open(path).ok()?;
        let mut hr = HashRead {
            r: &mut f,
            h: Sha256::new(),
            n: 0,
        };
        std::io::copy(&mut hr, &mut std::io::sink()).ok()?;
        if hr.n != size {
            return None;
        }
        let sha = hex(hr.h.finalize());
        if self.latest_sha(rel) == Some(sha.as_str()) {
            return Some((sha, false));
        }
        if !self.blob(&sha).is_file() {
            // 두 번째 읽기 중에 바뀌면 암호화가 해시와 달라진다 → 다시 확인해서 버린다.
            let mut f = fs::File::open(path).ok()?;
            let mut hr = HashRead {
                r: &mut f,
                h: Sha256::new(),
                n: 0,
            };
            self.write_blob(&sha, size, &mut hr).ok()?;
            if hex(hr.h.finalize()) != sha {
                let _ = fs::remove_file(self.blob(&sha));
                return None;
            }
        }
        self.push_ver(rel, &sha, mtime_ms, size, kind);
        Some((sha, true))
    }

    /// 임시 파일에 쓰고(암호화 포함) 이름을 바꿔 확정한다.
    fn write_blob(&self, sha: &str, size: u64, r: &mut dyn Read) -> std::io::Result<()> {
        let f = self.blob(sha);
        let tmp = self.dir.join("blobs").join(format!("{sha}.tmp"));
        let res = (|| -> std::io::Result<()> {
            let mut o = fs::File::create(&tmp)?;
            match &self.crypt {
                Some(c) => c.encrypt_stream(sha, size, r, &mut o)?,
                None => {
                    let n = std::io::copy(&mut r.take(size), &mut o)?;
                    if n != size {
                        return Err(std::io::ErrorKind::UnexpectedEof.into());
                    }
                }
            }
            o.sync_all()?;
            fs::rename(&tmp, &f)
        })();
        if res.is_err() {
            let _ = fs::remove_file(&tmp);
        }
        res
    }

    fn push_ver(&mut self, rel: &str, sha: &str, mtime_ms: u64, size: u64, kind: AddKind) {
        let origin = self.origin_for(rel, kind);
        self.vers.push(Ver {
            seq: self.next,
            rel: rel.chars().take(200).collect(),
            sha: sha.to_string(),
            size,
            mtime_ms,
            pinned: false,
            origin,
        });
        self.next += 1;
        self.prune();
        self.save();
    }

    /// 내용을 풀어 `w`에 쓴다. 암호문 태그와 평문 해시를 모두 확인한다(깨졌으면 false, 이미 쓴 부분은 호출자가 버린다).
    pub fn read_to(&self, sha: &str, w: &mut dyn Write) -> bool {
        let (true, Some(size)) = (valid_sha(sha), self.size_of(sha)) else {
            return false;
        };
        read_blob(&self.dir, &self.crypt, sha, size, w)
    }

    /// 무결성 검사에 쓸 작업표(보관소와 떨어진 복사본). 이것으로 검사하는 동안 보관소 잠금을 잡을 필요가 없다.
    pub fn verify_job(&self) -> VerifyJob {
        VerifyJob {
            dir: self.dir.clone(),
            crypt: self.crypt.clone(),
            entries: self
                .vers
                .iter()
                .map(|v| (v.rel.clone(), v.sha.clone(), v.size))
                .collect(),
        }
    }

    /// 이 내용(sha)을 쓰는 버전이 아직 있는가(검사 도중 정리된 것을 깨진 것으로 잘못 보지 않기 위해).
    pub fn has_version(&self, rel: &str, sha: &str) -> bool {
        self.vers.iter().any(|v| v.rel == rel && v.sha == sha)
    }

    /// 내용을 읽는다(복호화·해시 확인: 깨졌거나 [`MAX_READ`]보다 크면 None).
    pub fn read(&self, sha: &str) -> Option<Vec<u8>> {
        if !valid_sha(sha) || self.size_of(sha)? > MAX_READ {
            return None;
        }
        let mut out = Vec::new();
        self.read_to(sha, &mut out).then_some(out)
    }

    /// 보관된 내용이 멀쩡한가(복호화·해시). 시간이 걸린다.
    pub fn verify(&self, sha: &str) -> bool {
        self.read_to(sha, &mut std::io::sink())
    }

    /// 깨진 버전의 (rel, sha) 목록. 같은 내용은 한 번만 확인한다.
    pub fn verify_all(&self) -> (usize, Vec<(String, String)>) {
        self.verify_job().run()
    }

    /// 고정을 켜거나 끈다. 고정은 [`MAX_PINNED`]개까지. 없는 버전이면 false.
    pub fn set_pinned(&mut self, rel: &str, sha: &str, mtime_ms: Option<u64>, on: bool) -> bool {
        let Some(seq) = self.find(rel, sha, mtime_ms).map(|v| v.seq) else {
            return false;
        };
        if on && self.vers.iter().filter(|v| v.pinned).count() >= MAX_PINNED {
            return self.vers.iter().any(|v| v.seq == seq && v.pinned);
        }
        for v in &mut self.vers {
            if v.seq == seq {
                v.pinned = on;
            }
        }
        self.save();
        true
    }

    /// 버전 하나를 지운다. 고정한 버전은 지우지 않는다(`Err("pinned")`). 없으면 `Err("gone")`.
    pub fn delete_version(
        &mut self,
        rel: &str,
        sha: &str,
        mtime_ms: Option<u64>,
    ) -> Result<(), &'static str> {
        let Some(v) = self.find(rel, sha, mtime_ms).cloned() else {
            return Err("gone");
        };
        if v.pinned {
            return Err("pinned");
        }
        self.vers.retain(|x| x.seq != v.seq);
        self.gc();
        self.save();
        Ok(())
    }

    /// 파일(또는 `이름/`으로 끝나는 폴더)의 버전을 모두 지운다. 고정한 버전은 남긴다. (지운 개수, 남긴 고정 개수).
    pub fn delete_rel(&mut self, rel: &str) -> (usize, usize) {
        let folder = rel.ends_with('/');
        let hit = |v: &Ver| {
            if folder {
                v.rel.starts_with(rel)
            } else {
                v.rel == rel
            }
        };
        let kept = self.vers.iter().filter(|v| hit(v) && v.pinned).count();
        let before = self.vers.len();
        self.vers.retain(|v| !(hit(v) && !v.pinned));
        let n = before - self.vers.len();
        if n > 0 {
            self.gc();
            self.save();
        }
        (n, kept)
    }

    /// 파일별 현황(이름순).
    pub fn summary(&self) -> Vec<RelSummary> {
        let mut m: BTreeMap<&str, RelSummary> = BTreeMap::new();
        for v in &self.vers {
            let e = m.entry(v.rel.as_str()).or_insert_with(|| RelSummary {
                rel: v.rel.clone(),
                versions: 0,
                pinned: 0,
                catchup: 0,
                bytes: 0,
                latest_mtime_ms: 0,
            });
            e.versions += 1;
            e.pinned += usize::from(v.pinned);
            e.catchup += usize::from(v.origin == Origin::Catchup);
            e.bytes += v.size;
            e.latest_mtime_ms = e.latest_mtime_ms.max(v.mtime_ms);
        }
        m.into_values().collect()
    }

    fn prune(&mut self) {
        let rels: HashSet<String> = self.vers.iter().map(|v| v.rel.clone()).collect();
        for rel in rels {
            let loose: Vec<u64> = self
                .vers
                .iter()
                .filter(|v| v.rel == rel && !v.pinned)
                .map(|v| v.seq)
                .collect();
            if loose.len() > MAX_PER_FILE {
                let drop: HashSet<u64> = loose[..loose.len() - MAX_PER_FILE]
                    .iter()
                    .copied()
                    .collect();
                self.vers.retain(|v| !drop.contains(&v.seq));
            }
        }
        // 방금 보관한(맨 뒤) 버전 하나는 한도 때문에 곧바로 지우지 않는다.
        while self.vers.len() > MAX_VERSIONS || self.total_bytes() > self.max_bytes {
            let last = self.vers.len().saturating_sub(1);
            let Some(i) = self
                .vers
                .iter()
                .position(|v| !v.pinned)
                .filter(|i| *i < last)
            else {
                break;
            };
            self.vers.remove(i);
        }
        self.gc();
    }

    /// 어디서도 안 쓰는 내용 파일을 지운다.
    fn gc(&self) {
        let used: HashSet<&str> = self.vers.iter().map(|v| v.sha.as_str()).collect();
        if let Ok(rd) = fs::read_dir(self.dir.join("blobs")) {
            for e in rd.flatten() {
                let n = e.file_name().to_string_lossy().to_string();
                if !used.contains(n.as_str()) {
                    let _ = fs::remove_file(e.path());
                }
            }
        }
    }

    fn save(&self) {
        let arr: Vec<Value> = self
            .vers
            .iter()
            .map(|v| {
                json!({"seq":v.seq,"rel":v.rel,"sha":v.sha,"size":v.size,"mtime_ms":v.mtime_ms,"pin":v.pinned,"org":v.origin.code()})
            })
            .collect();
        let body = json!({"next": self.next, "versions": arr}).to_string();
        let tmp = self.dir.join("index.json.tmp");
        if fs::write(&tmp, body).is_ok() && fs::rename(&tmp, self.dir.join("index.json")).is_err() {
            let _ = fs::remove_file(&tmp);
        }
    }

    fn load(&mut self) {
        let Ok(b) = fs::read(self.dir.join("index.json")) else {
            return;
        };
        let Ok(v) = serde_json::from_slice::<Value>(&b) else {
            return;
        };
        let mut list = Vec::new();
        for e in v["versions"].as_array().into_iter().flatten() {
            let (Some(seq), Some(rel), Some(sha)) = (
                e["seq"].as_u64(),
                e["rel"].as_str(),
                e["sha"].as_str().filter(|s| valid_sha(s)),
            ) else {
                continue;
            };
            if !self.blob(sha).is_file() {
                continue;
            }
            list.push(Ver {
                seq,
                rel: rel.to_string(),
                sha: sha.to_string(),
                size: e["size"].as_u64().unwrap_or(0),
                mtime_ms: e["mtime_ms"].as_u64().unwrap_or(0),
                pinned: e["pin"].as_bool().unwrap_or(false),
                origin: Origin::from_code(e["org"].as_str().unwrap_or("live")),
            });
        }
        list.sort_by_key(|v| v.seq);
        self.next = list
            .last()
            .map(|v| v.seq + 1)
            .unwrap_or(1)
            .max(v["next"].as_u64().unwrap_or(1));
        self.vers = list;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::vault::sha_hex;
    use std::sync::atomic::{AtomicUsize, Ordering};

    static N: AtomicUsize = AtomicUsize::new(0);
    fn tmp() -> PathBuf {
        let p = std::env::temp_dir().join(format!(
            "lbvstore-{}-{}",
            std::process::id(),
            N.fetch_add(1, Ordering::SeqCst)
        ));
        let _ = fs::remove_dir_all(&p);
        p
    }

    fn put(s: &mut VersionStore, rel: &str, body: &str, t: u64) -> bool {
        s.add(rel, &sha_hex(body.as_bytes()), t, body.as_bytes())
    }

    #[test]
    fn keeps_every_version_not_just_latest_and_survives_restart() {
        let d = tmp();
        let mut s = VersionStore::open(&d).unwrap();
        assert!(put(&mut s, "a.txt", "v1", 1));
        assert!(put(&mut s, "a.txt", "v2", 2));
        assert!(!put(&mut s, "a.txt", "v2", 3), "same as latest is skipped");
        assert!(put(&mut s, "a.txt", "v1", 4), "revert is a new version");
        assert_eq!(s.versions().len(), 3);
        let s2 = VersionStore::open(&d).unwrap();
        assert_eq!(s2.versions().len(), 3);
        assert_eq!(s2.read(&sha_hex(b"v2")).unwrap(), b"v2");
        assert_eq!(s2.total_bytes(), 4);
        let _ = fs::remove_dir_all(&d);
    }

    #[test]
    fn per_file_limit_drops_oldest_but_keeps_pinned() {
        let d = tmp();
        let mut s = VersionStore::open(&d).unwrap();
        for i in 0..MAX_PER_FILE + 5 {
            assert!(put(&mut s, "a.txt", &format!("body{i}"), i as u64));
            if i == 0 {
                assert!(s.set_pinned("a.txt", &sha_hex(b"body0"), None, true));
            }
        }
        let v = s.versions();
        assert_eq!(v.len(), MAX_PER_FILE + 1);
        assert!(v.iter().any(|x| x.pinned && x.sha == sha_hex(b"body0")));
        assert!(!v.iter().any(|x| x.sha == sha_hex(b"body1")));
        assert!(
            s.read(&sha_hex(b"body1")).is_none(),
            "unused blob is deleted"
        );
        assert!(s.read(&sha_hex(b"body0")).is_some());
        let _ = fs::remove_dir_all(&d);
    }

    #[test]
    fn rejects_bad_hash_and_ignores_path_like_keys() {
        let d = tmp();
        let mut s = VersionStore::open(&d).unwrap();
        assert!(!s.add("a", &sha_hex(b"x"), 1, b"y"));
        assert!(!s.add("a", "../../etc/passwd", 1, b"y"));
        assert!(s.read("../index.json").is_none());
        // rel에 경로 탈출 문자가 있어도 파일 경로로 쓰지 않는다(이름표일 뿐).
        assert!(put(&mut s, "../../evil", "z", 1));
        let names: Vec<_> = fs::read_dir(d.join("blobs")).unwrap().flatten().collect();
        assert_eq!(names.len(), 1);
        let _ = fs::remove_dir_all(&d);
    }

    #[test]
    fn corrupt_index_starts_empty_and_cleans_blobs() {
        let d = tmp();
        let mut s = VersionStore::open(&d).unwrap();
        put(&mut s, "a", "one", 1);
        fs::write(d.join("index.json"), b"{not json").unwrap();
        let s2 = VersionStore::open(&d).unwrap();
        assert!(s2.versions().is_empty());
        assert_eq!(fs::read_dir(d.join("blobs")).unwrap().count(), 0);
        let _ = fs::remove_dir_all(&d);
    }

    #[test]
    fn find_prefers_exact_mtime() {
        let d = tmp();
        let mut s = VersionStore::open(&d).unwrap();
        put(&mut s, "a", "A", 10);
        put(&mut s, "a", "B", 20);
        put(&mut s, "a", "A", 30);
        let sa = sha_hex(b"A");
        assert_eq!(s.find("a", &sa, Some(30)).unwrap().mtime_ms, 30);
        assert_eq!(s.find("a", &sa, None).unwrap().mtime_ms, 10);
        assert!(s.find("a", &sha_hex(b"Q"), None).is_none());
        let _ = fs::remove_dir_all(&d);
    }

    fn crypt() -> Option<Arc<VaultCrypt>> {
        Some(Arc::new(VaultCrypt::from_key(&[7u8; 32])))
    }

    #[test]
    fn blobs_are_encrypted_at_rest_but_read_back_and_survive_restart() {
        let d = tmp();
        let mut s = VersionStore::open_with(&d, crypt()).unwrap();
        let body = "비밀 과제 내용 SECRET-TEXT-123 ".repeat(20);
        assert!(put(&mut s, "a.txt", &body, 1));
        let raw = fs::read(d.join("blobs").join(sha_hex(body.as_bytes()))).unwrap();
        assert!(vault_crypt::is_encrypted(&raw));
        assert!(!raw.windows(11).any(|w| w == b"SECRET-TEXT"));
        let s2 = VersionStore::open_with(&d, crypt()).unwrap();
        assert_eq!(s2.read(&sha_hex(body.as_bytes())).unwrap(), body.as_bytes());
        assert!(s2.verify(&sha_hex(body.as_bytes())));
        // 다른 키로는 못 연다
        let s3 =
            VersionStore::open_with(&d, Some(Arc::new(VaultCrypt::from_key(&[8u8; 32])))).unwrap();
        assert!(s3.read(&sha_hex(body.as_bytes())).is_none());
        let _ = fs::remove_dir_all(&d);
    }

    #[test]
    fn plaintext_blobs_from_older_versions_are_migrated_on_open() {
        let d = tmp();
        let mut old = VersionStore::open(&d).unwrap();
        assert!(put(&mut old, "a.txt", "legacy body", 1));
        let p = d.join("blobs").join(sha_hex(b"legacy body"));
        assert_eq!(fs::read(&p).unwrap(), b"legacy body");
        drop(old);
        let s = VersionStore::open_with(&d, crypt()).unwrap();
        assert!(vault_crypt::is_encrypted(&fs::read(&p).unwrap()));
        assert_eq!(s.read(&sha_hex(b"legacy body")).unwrap(), b"legacy body");
        let _ = fs::remove_dir_all(&d);
    }

    #[test]
    fn integrity_check_finds_corrupted_and_swapped_blobs() {
        let d = tmp();
        let mut s = VersionStore::open_with(&d, crypt()).unwrap();
        put(&mut s, "a.txt", "aaaa aaaa", 1);
        put(&mut s, "b.txt", "bbbb bbbb", 2);
        assert_eq!(s.verify_all().1.len(), 0);
        // 작업표는 보관소와 떨어져 있어, 검사 도중에도 보관소를 쓸 수 있다(잠금을 잡고 있지 않다)
        let job = s.verify_job();
        put(&mut s, "c.txt", "cccc cccc", 3);
        assert_eq!(job.run().0, 2);
        assert!(s.has_version("c.txt", &sha_hex(b"cccc cccc")));
        let pa = d.join("blobs").join(sha_hex(b"aaaa aaaa"));
        let mut raw = fs::read(&pa).unwrap();
        let k = raw.len() - 3;
        raw[k] ^= 0xFF;
        fs::write(&pa, raw).unwrap();
        // 다른 파일의 암호문으로 바꿔치기
        let pb = d.join("blobs").join(sha_hex(b"bbbb bbbb"));
        let s2 = VersionStore::open_with(&d, crypt()).unwrap();
        let (n, bad) = s2.verify_all();
        assert_eq!(n, 3); // a, b, c
        assert_eq!(bad, vec![("a.txt".to_string(), sha_hex(b"aaaa aaaa"))]);
        assert!(s2.read(&sha_hex(b"aaaa aaaa")).is_none());
        fs::copy(&pb, &pa).unwrap();
        assert!(
            !s2.verify(&sha_hex(b"aaaa aaaa")),
            "다른 내용의 암호문을 바꿔 끼워도 걸린다"
        );
        let _ = fs::remove_dir_all(&d);
    }

    #[test]
    fn big_file_is_streamed_encrypted_and_restored_without_memory_copy() {
        let d = tmp();
        let f = d.join("src.bin");
        fs::create_dir_all(&d).unwrap();
        let data: Vec<u8> = (0..3 * 1024 * 1024 + 11).map(|i| (i % 251) as u8).collect();
        fs::write(&f, &data).unwrap();
        let mut s = VersionStore::open_with(&d.join("st"), crypt()).unwrap();
        let (sha, added) = s.add_path("big.bin", 5, &f, AddKind::Live).unwrap();
        assert!(added);
        assert_eq!(sha, sha_hex(&data));
        assert!(!s.add_path("big.bin", 6, &f, AddKind::Live).unwrap().1);
        let mut out = Vec::new();
        assert!(s.read_to(&sha, &mut out));
        assert_eq!(out, data);
        assert!(s.verify(&sha));
        let _ = fs::remove_dir_all(&d);
    }

    #[test]
    fn origin_labels_baseline_catchup_and_live_and_persist() {
        let d = tmp();
        let mut s = VersionStore::open_with(&d, crypt()).unwrap();
        let sh = |b: &str| sha_hex(b.as_bytes());
        // 앱을 처음 켠 첫 훑기: 이전 기록이 없으니 baseline
        assert!(s.add_kind("a.txt", &sh("v1"), 1, b"v1", AddKind::FirstScan));
        assert!(s.add_kind("b.txt", &sh("b1"), 1, b"b1", AddKind::FirstScan));
        assert!(s.add("a.txt", &sh("v2"), 2, b"v2"));
        drop(s);
        // 앱이 꺼져 있는 동안 a.txt가 바뀐 채 다시 켬: 첫 훑기에서 catch-up
        let mut s = VersionStore::open_with(&d, crypt()).unwrap();
        assert!(s.add_kind("a.txt", &sh("v9"), 9, b"v9", AddKind::FirstScan));
        let o: Vec<_> = s
            .versions()
            .iter()
            .map(|v| (v.rel.as_str(), v.origin))
            .collect();
        assert_eq!(
            o,
            vec![
                ("a.txt", Origin::Baseline),
                ("b.txt", Origin::Baseline),
                ("a.txt", Origin::Live),
                ("a.txt", Origin::Catchup)
            ]
        );
        let sum = s.summary();
        assert_eq!(sum[0].rel, "a.txt");
        assert_eq!((sum[0].versions, sum[0].catchup), (3, 1));
        let s2 = VersionStore::open_with(&d, crypt()).unwrap();
        assert_eq!(s2.versions()[3].origin, Origin::Catchup);
        let _ = fs::remove_dir_all(&d);
    }

    #[test]
    fn delete_version_and_folder_respect_pins_and_remove_blobs() {
        let d = tmp();
        let mut s = VersionStore::open_with(&d, crypt()).unwrap();
        let sh = |b: &str| sha_hex(b.as_bytes());
        put(&mut s, "dir/a.txt", "a1", 1);
        put(&mut s, "dir/a.txt", "a2", 2);
        put(&mut s, "dir/b.txt", "b1", 3);
        put(&mut s, "other.txt", "o1", 4);
        s.set_pinned("dir/a.txt", &sh("a1"), None, true);
        assert_eq!(
            s.delete_version("dir/a.txt", &sh("a1"), None),
            Err("pinned")
        );
        assert_eq!(s.delete_version("dir/a.txt", &sh("zz"), None), Err("gone"));
        assert_eq!(s.delete_version("dir/a.txt", &sh("a2"), None), Ok(()));
        assert!(!d.join("blobs").join(sh("a2")).exists());
        assert_eq!(s.delete_rel("dir/"), (1, 1)); // b1 지움, 고정 a1 남김
        assert_eq!(s.versions().len(), 2);
        assert_eq!(s.delete_rel("other.txt"), (1, 0));
        assert_eq!(
            s.delete_rel("dir"),
            (0, 0),
            "슬래시 없는 이름은 폴더가 아니다"
        );
        let s2 = VersionStore::open_with(&d, crypt()).unwrap();
        assert_eq!(s2.versions().len(), 1);
        let _ = fs::remove_dir_all(&d);
    }
}
