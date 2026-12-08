//! 앱 저장소: 기기 신원(키·device_id), 등록된 기기 목록, 중계 키, request_id 카운터.
//!
//! * 비밀(개인키 PKCS#8, 기기별 `relay_key`)은 [`SecretBackend`]에 둔다. 제품은 OS 보안
//!   저장소([`OsSecrets`]: 맥 키체인/Windows 자격 증명 관리자, 규격 4.2·4.8)를 쓴다.
//!   [`DirSecrets`]는 시험·`pair_cli` 전용(폴더 안 파일, OS 보호 없음)이다.
//! * 비밀이 아닌 것(목록, 이름, 지문, 공개키, key_epoch, 등록 시각)은 앱 데이터 폴더의
//!   JSON 파일에 둔다. 파일은 임시 파일에 쓴 뒤 이름을 바꿔 원자적으로 교체한다.
//! * 개인키·중계 키는 로그·Debug·UI로 나가지 않는다.
use crate::cert::Identity;
use base64::{engine::general_purpose::STANDARD, Engine};
use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

/// 등록 기기 상한(규격 4.7).
pub const MAX_DEVICES: usize = lb_core::pair_state::MAX_DEVICES;

// ───────────────────────── 비밀 저장소 ─────────────────────────

pub trait SecretBackend: Send + Sync {
    fn get(&self, name: &str) -> Result<Option<String>, String>;
    fn set(&self, name: &str, value: &str) -> Result<(), String>;
    fn delete(&self, name: &str) -> Result<(), String>;
}

/// OS 보안 저장소(keyring). 맥 키체인/Windows 자격 증명 관리자는 실기기에서만 확인할 수 있다.
pub struct OsSecrets;

const KEYRING_SERVICE: &str = "LinkBridge";

impl SecretBackend for OsSecrets {
    fn get(&self, name: &str) -> Result<Option<String>, String> {
        let e = keyring::Entry::new(KEYRING_SERVICE, name).map_err(|e| e.to_string())?;
        match e.get_password() {
            Ok(v) => Ok(Some(v)),
            Err(keyring::Error::NoEntry) => Ok(None),
            Err(e) => Err(e.to_string()),
        }
    }
    fn set(&self, name: &str, value: &str) -> Result<(), String> {
        keyring::Entry::new(KEYRING_SERVICE, name)
            .and_then(|e| e.set_password(value))
            .map_err(|e| e.to_string())
    }
    fn delete(&self, name: &str) -> Result<(), String> {
        match keyring::Entry::new(KEYRING_SERVICE, name).and_then(|e| e.delete_credential()) {
            Ok(()) | Err(keyring::Error::NoEntry) => Ok(()),
            Err(e) => Err(e.to_string()),
        }
    }
}

/// 폴더 안 파일로 비밀을 보관한다(**시험 전용**: OS 보호 없음, 유닉스에서는 0600).
pub struct DirSecrets {
    dir: PathBuf,
}

impl DirSecrets {
    pub fn new(dir: impl Into<PathBuf>) -> Result<Self, String> {
        let dir = dir.into();
        std::fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
        Ok(Self { dir })
    }
    fn path(&self, name: &str) -> PathBuf {
        // 이름은 우리가 정하는 값(영문·숫자·-·:)뿐이지만 파일 이름으로 안전하게 바꾼다.
        let safe: String = name
            .chars()
            .map(|c| {
                if c.is_ascii_alphanumeric() || c == '-' {
                    c
                } else {
                    '_'
                }
            })
            .collect();
        self.dir.join(format!("secret-{safe}"))
    }
}

impl SecretBackend for DirSecrets {
    fn get(&self, name: &str) -> Result<Option<String>, String> {
        match std::fs::read_to_string(self.path(name)) {
            Ok(s) => Ok(Some(s)),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(None),
            Err(e) => Err(e.to_string()),
        }
    }
    fn set(&self, name: &str, value: &str) -> Result<(), String> {
        write_atomic(&self.path(name), value.as_bytes(), true)
    }
    fn delete(&self, name: &str) -> Result<(), String> {
        match std::fs::remove_file(self.path(name)) {
            Ok(()) => Ok(()),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(()),
            Err(e) => Err(e.to_string()),
        }
    }
}

/// 임시 파일에 쓰고 이름을 바꿔 교체한다.
fn write_atomic(path: &Path, data: &[u8], private: bool) -> Result<(), String> {
    use std::io::Write;
    let tmp = path.with_extension("tmp");
    {
        let mut opts = std::fs::OpenOptions::new();
        opts.write(true).create(true).truncate(true);
        #[cfg(unix)]
        if private {
            use std::os::unix::fs::OpenOptionsExt;
            opts.mode(0o600);
        }
        let _ = private;
        let mut f = opts.open(&tmp).map_err(|e| e.to_string())?;
        f.write_all(data).map_err(|e| e.to_string())?;
        f.sync_all().map_err(|e| e.to_string())?;
    }
    std::fs::rename(&tmp, path).map_err(|e| e.to_string())
}

// ───────────────────────── 등록 기기 ─────────────────────────

/// 등록된 기기 한 대(비밀 제외). `relay_key`는 [`AppStore::relay_key`]로만 읽는다.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct DeviceRecord {
    pub device_id: String,
    pub name: String,
    pub platform: String,
    /// 상대 공개키(SPKI DER)의 Base64.
    pub spki: String,
    /// SHA-256(SPKI DER) hex 소문자 64자.
    pub fp: String,
    pub key_epoch: u32,
    /// 등록 시각(에포크 밀리초).
    pub paired_at: u64,
    /// 상대가 RELAY_KEY를 받았다고 응답했는지(4.8). false면 다시 보내야 하지만 그 재전송은
    /// 아직 구현되지 않았다.
    pub relay_key_acked: bool,
}

#[derive(Serialize, Deserialize, Default)]
struct DeviceFile {
    version: u32,
    devices: Vec<DeviceRecord>,
}

#[derive(Serialize, Deserialize)]
struct SelfFile {
    version: u32,
    device_id: String,
    name: String,
}

#[derive(Serialize, Deserialize)]
struct CounterFile {
    reserved: u64,
}

const SECRET_IDENTITY: &str = "identity-pkcs8-v1";

fn relay_secret_name(device_id: &str) -> String {
    format!("relay-key-{device_id}")
}

pub struct AppStore {
    dir: PathBuf,
    secrets: Arc<dyn SecretBackend>,
    /// 파일 읽기-수정-쓰기를 한 번에 하나만.
    lock: Mutex<()>,
}

impl AppStore {
    pub fn open(dir: impl Into<PathBuf>, secrets: Arc<dyn SecretBackend>) -> Result<Self, String> {
        let dir = dir.into();
        std::fs::create_dir_all(&dir).map_err(|e| format!("앱 폴더를 만들지 못함: {e}"))?;
        Ok(Self {
            dir,
            secrets,
            lock: Mutex::new(()),
        })
    }

    fn guard(&self) -> Result<std::sync::MutexGuard<'_, ()>, String> {
        self.lock.lock().map_err(|_| "저장소 잠금 오류".to_string())
    }

    /// 이 기기의 신원(개인키·device_id·이름). 없으면 새로 만들어 저장한다.
    /// 반환: (신원, device_id UUID 문자열, 이름).
    pub fn load_or_create_identity(
        &self,
        default_name: &str,
    ) -> Result<(Identity, String, String), String> {
        let _g = self.guard()?;
        let self_path = self.dir.join("self.json");
        let existing_file = match std::fs::read(&self_path) {
            Ok(b) => Some(serde_json::from_slice::<SelfFile>(&b).map_err(|e| e.to_string())?),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => None,
            Err(e) => return Err(e.to_string()),
        };
        let key = self.secrets.get(SECRET_IDENTITY)?;
        match (existing_file, key) {
            (Some(f), Some(k)) => {
                let der = STANDARD.decode(k).map_err(|e| e.to_string())?;
                let id = Identity::from_pkcs8(&f.name, &der)?;
                Ok((id, f.device_id, f.name))
            }
            (None, None) => {
                let id = Identity::generate(default_name)?;
                let device_id = random_uuid()?;
                // 키를 먼저 저장하고(실패하면 아무것도 남기지 않음) 그다음 파일을 쓴다.
                self.secrets
                    .set(SECRET_IDENTITY, &STANDARD.encode(id.key_bytes()))?;
                let f = SelfFile {
                    version: 1,
                    device_id: device_id.clone(),
                    name: default_name.to_string(),
                };
                let bytes = serde_json::to_vec_pretty(&f).map_err(|e| e.to_string())?;
                if let Err(e) = write_atomic(&self_path, &bytes, false) {
                    let _ = self.secrets.delete(SECRET_IDENTITY);
                    return Err(e);
                }
                Ok((id, device_id, default_name.to_string()))
            }
            // 한쪽만 남은 상태(보안 저장소 초기화·백업 복원 등)는 조용히 새로 만들지 않는다.
            // 새 키로 바꾸면 기존에 등록된 기기가 모두 맞지 않게 되기 때문이다(규격 1.2: 복원 시 재페어링).
            (Some(_), None) => Err(
                "이 기기의 키를 보안 저장소에서 찾지 못했어요. 등록된 기기를 모두 지우고 다시 등록해야 해요".into(),
            ),
            (None, Some(_)) => Err("기기 정보 파일이 없어요. 앱 데이터 폴더를 확인하세요".into()),
        }
    }

    fn read_devices(&self) -> Result<DeviceFile, String> {
        match std::fs::read(self.dir.join("devices.json")) {
            Ok(b) => serde_json::from_slice(&b).map_err(|e| format!("기기 목록 파일 오류: {e}")),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(DeviceFile {
                version: 1,
                devices: vec![],
            }),
            Err(e) => Err(e.to_string()),
        }
    }

    fn write_devices(&self, f: &DeviceFile) -> Result<(), String> {
        let bytes = serde_json::to_vec_pretty(f).map_err(|e| e.to_string())?;
        write_atomic(&self.dir.join("devices.json"), &bytes, false)
    }

    pub fn devices(&self) -> Result<Vec<DeviceRecord>, String> {
        let _g = self.guard()?;
        Ok(self.read_devices()?.devices)
    }

    pub fn device_count(&self) -> Result<usize, String> {
        Ok(self.devices()?.len())
    }

    /// 새 기기를 저장한다(중계 키 포함). 비밀을 먼저 저장하고 목록을 쓴다. 목록 쓰기가 실패하면
    /// 방금 쓴 비밀을 지운다. 같은 `device_id`가 이미 있으면 교체한다(다시 페어링).
    /// 8대를 넘기는 추가는 거부한다.
    pub fn add_device(&self, rec: DeviceRecord, relay_key: &[u8; 32]) -> Result<(), String> {
        let _g = self.guard()?;
        let mut f = self.read_devices()?;
        let replacing = f.devices.iter().any(|d| d.device_id == rec.device_id);
        if !replacing && f.devices.len() >= MAX_DEVICES {
            return Err("기기는 8대까지 등록할 수 있어요".into());
        }
        let name = relay_secret_name(&rec.device_id);
        let old_secret = self.secrets.get(&name).ok().flatten();
        self.secrets.set(&name, &STANDARD.encode(relay_key))?;
        f.devices.retain(|d| d.device_id != rec.device_id);
        f.devices.push(rec);
        if let Err(e) = self.write_devices(&f) {
            match old_secret {
                Some(o) => {
                    let _ = self.secrets.set(&name, &o);
                }
                None => {
                    let _ = self.secrets.delete(&name);
                }
            }
            return Err(e);
        }
        Ok(())
    }

    /// 상대가 RELAY_KEY를 받았다고 응답했음을 기록한다.
    pub fn mark_relay_key_acked(&self, device_id: &str) -> Result<(), String> {
        let _g = self.guard()?;
        let mut f = self.read_devices()?;
        let d = f
            .devices
            .iter_mut()
            .find(|d| d.device_id == device_id)
            .ok_or("등록된 기기를 찾지 못함")?;
        d.relay_key_acked = true;
        self.write_devices(&f)
    }

    /// 로컬에서만 삭제한다(UNPAIR 프레임은 보내지 않는다). 목록에서 먼저 빼고 중계 키를 지운다.
    pub fn remove_device(&self, device_id: &str) -> Result<bool, String> {
        let _g = self.guard()?;
        let mut f = self.read_devices()?;
        let before = f.devices.len();
        f.devices.retain(|d| d.device_id != device_id);
        if f.devices.len() == before {
            return Ok(false);
        }
        self.write_devices(&f)?;
        self.secrets.delete(&relay_secret_name(device_id))?;
        Ok(true)
    }

    /// 기기의 중계 마스터 키(32바이트). 호출 측은 로그에 남기지 않는다.
    pub fn relay_key(&self, device_id: &str) -> Result<Option<[u8; 32]>, String> {
        let _g = self.guard()?;
        let Some(s) = self.secrets.get(&relay_secret_name(device_id))? else {
            return Ok(None);
        };
        let v = STANDARD.decode(s).map_err(|e| e.to_string())?;
        v.try_into()
            .map(Some)
            .map_err(|_| "저장된 중계 키 길이 오류".to_string())
    }

    /// 영속 request_id 카운터(규격 1.2): 1000개 앞까지 예약해 저장하고, 재시작하면 예약분 뒤부터
    /// 쓴다(건너뜀 허용). 카운터가 줄어드는 일이 없다.
    pub fn request_ids(&self) -> Result<RequestIds, String> {
        let _g = self.guard()?;
        let path = self.dir.join("request_ids.json");
        let start = match std::fs::read(&path) {
            Ok(b) => {
                serde_json::from_slice::<CounterFile>(&b)
                    .map_err(|e| e.to_string())?
                    .reserved
            }
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => 0,
            Err(e) => return Err(e.to_string()),
        };
        let first = start.max(1);
        let ids = RequestIds {
            path,
            st: Mutex::new((first, first)),
        };
        ids.reserve_more()?;
        Ok(ids)
    }
}

const RESERVE_BLOCK: u64 = 1000;

/// 단조 증가 request_id 발급기.
pub struct RequestIds {
    path: PathBuf,
    /// (다음에 줄 값, 저장된 예약 상한: 이 값 미만만 쓸 수 있음)
    st: Mutex<(u64, u64)>,
}

impl RequestIds {
    fn reserve_more(&self) -> Result<(), String> {
        let mut g = self.st.lock().map_err(|_| "잠금 오류".to_string())?;
        let new_reserved = g.0.saturating_add(RESERVE_BLOCK);
        let bytes = serde_json::to_vec(&CounterFile {
            reserved: new_reserved,
        })
        .map_err(|e| e.to_string())?;
        write_atomic(&self.path, &bytes, false)?;
        g.1 = new_reserved;
        Ok(())
    }

    pub fn next(&self) -> Result<u64, String> {
        let need_reserve = {
            let g = self.st.lock().map_err(|_| "잠금 오류".to_string())?;
            g.0 >= g.1
        };
        if need_reserve {
            self.reserve_more()?;
        }
        let mut g = self.st.lock().map_err(|_| "잠금 오류".to_string())?;
        let v = g.0;
        g.0 += 1;
        Ok(v)
    }
}

/// 일반 이름 + 무작위 2자리(예: LinkBridge-PC-47). 컴퓨터 이름(본명이 들어갈 수 있음)은 쓰지 않는다.
pub fn default_device_name() -> String {
    let mut b = [0u8; 1];
    let _ = getrandom::getrandom(&mut b);
    format!("LinkBridge-PC-{:02}", b[0] % 100)
}

/// 무작위 UUID v4 문자열.
pub fn random_uuid() -> Result<String, String> {
    let mut b = [0u8; 16];
    getrandom::getrandom(&mut b).map_err(|e| e.to_string())?;
    b[6] = (b[6] & 0x0f) | 0x40;
    b[8] = (b[8] & 0x3f) | 0x80;
    Ok(lb_core::util::uuid_to_string(&b))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tmp(tag: &str) -> PathBuf {
        let mut b = [0u8; 8];
        getrandom::getrandom(&mut b).unwrap();
        let p = std::env::temp_dir().join(format!(
            "lb-appstore-{tag}-{}",
            lb_core::util::hex_encode(&b)
        ));
        std::fs::create_dir_all(&p).unwrap();
        p
    }

    fn open(dir: &Path) -> AppStore {
        AppStore::open(dir, Arc::new(DirSecrets::new(dir.join("sec")).unwrap())).unwrap()
    }

    fn rec(id: &str) -> DeviceRecord {
        DeviceRecord {
            device_id: id.into(),
            name: "폰".into(),
            platform: "android".into(),
            spki: "AAAA".into(),
            fp: "ab".repeat(32),
            key_epoch: 1,
            paired_at: 1,
            relay_key_acked: false,
        }
    }

    #[test]
    fn identity_persists_across_reopen() {
        let d = tmp("id");
        let (a, ida, _) = open(&d).load_or_create_identity("PC").unwrap();
        let (b, idb, name) = open(&d).load_or_create_identity("다른이름").unwrap();
        assert_eq!(a.fingerprint_hex(), b.fingerprint_hex());
        assert_eq!(ida, idb);
        assert_eq!(name, "PC");
    }

    #[test]
    fn missing_key_with_existing_file_is_an_error_not_a_silent_new_identity() {
        let d = tmp("half");
        open(&d).load_or_create_identity("PC").unwrap();
        std::fs::remove_dir_all(d.join("sec")).unwrap();
        assert!(open(&d).load_or_create_identity("PC").is_err());
    }

    #[test]
    fn add_list_remove_and_relay_key() {
        let d = tmp("dev");
        let s = open(&d);
        let id = random_uuid().unwrap();
        s.add_device(rec(&id), &[7u8; 32]).unwrap();
        assert_eq!(s.devices().unwrap().len(), 1);
        assert_eq!(s.relay_key(&id).unwrap(), Some([7u8; 32]));
        // 목록 파일에 키가 들어가지 않는다.
        let json = std::fs::read_to_string(d.join("devices.json")).unwrap();
        assert!(!json.contains(&STANDARD.encode([7u8; 32])));
        s.mark_relay_key_acked(&id).unwrap();
        assert!(s.devices().unwrap()[0].relay_key_acked);
        assert!(s.remove_device(&id).unwrap());
        assert!(!s.remove_device(&id).unwrap());
        assert_eq!(s.relay_key(&id).unwrap(), None);
    }

    #[test]
    fn device_limit_is_enforced_but_replace_is_allowed() {
        let d = tmp("lim");
        let s = open(&d);
        let ids: Vec<String> = (0..MAX_DEVICES).map(|_| random_uuid().unwrap()).collect();
        for i in &ids {
            s.add_device(rec(i), &[1u8; 32]).unwrap();
        }
        assert!(s
            .add_device(rec(&random_uuid().unwrap()), &[1u8; 32])
            .is_err());
        let mut r = rec(&ids[0]);
        r.key_epoch = 2;
        s.add_device(r, &[2u8; 32]).unwrap();
        assert_eq!(s.device_count().unwrap(), MAX_DEVICES);
        assert_eq!(s.relay_key(&ids[0]).unwrap(), Some([2u8; 32]));
    }

    #[test]
    fn request_ids_never_go_back_after_restart() {
        let d = tmp("rid");
        let s = open(&d);
        let a = s.request_ids().unwrap();
        let first = a.next().unwrap();
        let mut last = first;
        for _ in 0..1500 {
            let n = a.next().unwrap();
            assert!(n > last);
            last = n;
        }
        // 재시작(저장된 예약 상한 뒤부터)
        let b = s.request_ids().unwrap();
        assert!(b.next().unwrap() > last);
    }
}
