//! 안전 금고의 노트북 쪽 로컬 버전 보관소. 폰이 끊겨 있는 동안 바뀐 중간 버전도 여기에 남아, 연결되면 폰이 전부 따라잡는다.
//!
//! 위치는 사용자가 고른 폴더 **밖**인 앱 데이터 폴더의 `vault/<폴더 해시>`다(지키는 폴더를 어지럽히지 않고, 스스로 다시 감지되지 않는다).
//! 구조: `index.json`(버전 목록) + `blobs/<sha256>`(내용, 같은 내용은 한 번만). **폰이 준 `rel`은 이름표로만 쓰고 파일 경로로는 쓰지 않는다**
//! (파일 이름은 검증된 소문자 hex 64자뿐이다).
//! 한도: 파일마다 [`MAX_PER_FILE`]개, 전체 [`MAX_VERSIONS`]개·[`MAX_BYTES`] 바이트. 넘으면 오래된 것부터 지우고 고정한 버전은 지우지 않는다(고정은 [`MAX_PINNED`]개까지).
use serde_json::{json, Value};
use std::collections::HashSet;
use std::fs;
use std::path::{Path, PathBuf};

pub const MAX_PER_FILE: usize = 30;
pub const MAX_VERSIONS: usize = 1500;
pub const MAX_BYTES: u64 = 512 * 1024 * 1024;
pub const MAX_PINNED: usize = 50;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Ver {
    pub seq: u64,
    pub rel: String,
    pub sha: String,
    pub size: u64,
    pub mtime_ms: u64,
    pub pinned: bool,
}

pub struct VersionStore {
    dir: PathBuf,
    vers: Vec<Ver>,
    next: u64,
}

pub fn valid_sha(s: &str) -> bool {
    s.len() == 64
        && s.bytes()
            .all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c))
}

impl VersionStore {
    /// 폴더를 열고(없으면 만든다) 목록을 읽는다. 깨진 목록은 빈 것으로 시작한다(내용 파일은 쓰이지 않으면 정리된다).
    pub fn open(dir: &Path) -> Option<VersionStore> {
        fs::create_dir_all(dir.join("blobs")).ok()?;
        let mut s = VersionStore {
            dir: dir.to_path_buf(),
            vers: Vec::new(),
            next: 1,
        };
        s.load();
        s.gc();
        Some(s)
    }

    fn blob(&self, sha: &str) -> PathBuf {
        self.dir.join("blobs").join(sha)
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
        self.vers
            .iter()
            .rev()
            .find(|v| v.rel == rel)
            .map(|v| v.sha.as_str())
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

    /// 새 버전을 보관한다. 해시가 안 맞거나 같은 파일의 직전 버전과 내용이 같으면 false.
    pub fn add(&mut self, rel: &str, sha: &str, mtime_ms: u64, data: &[u8]) -> bool {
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
        let f = self.blob(sha);
        if !f.is_file() {
            let tmp = self.dir.join("blobs").join(format!("{sha}.tmp"));
            if fs::write(&tmp, data).is_err() || fs::rename(&tmp, &f).is_err() {
                let _ = fs::remove_file(&tmp);
                return false;
            }
        }
        self.vers.push(Ver {
            seq: self.next,
            rel: rel.chars().take(200).collect(),
            sha: sha.to_string(),
            size: data.len() as u64,
            mtime_ms,
            pinned: false,
        });
        self.next += 1;
        self.prune();
        self.save();
        true
    }

    /// 내용을 읽는다(해시를 다시 확인한다: 깨졌으면 None).
    pub fn read(&self, sha: &str) -> Option<Vec<u8>> {
        if !valid_sha(sha) {
            return None;
        }
        let b = fs::read(self.blob(sha)).ok()?;
        (super::vault::sha_hex(&b) == sha).then_some(b)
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
        while self.vers.len() > MAX_VERSIONS || self.total_bytes() > MAX_BYTES {
            let Some(i) = self.vers.iter().position(|v| !v.pinned) else {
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
                json!({"seq":v.seq,"rel":v.rel,"sha":v.sha,"size":v.size,"mtime_ms":v.mtime_ms,"pin":v.pinned})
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
}
