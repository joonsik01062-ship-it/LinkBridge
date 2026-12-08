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

// 화면에 나가는 오류는 쉬운 말로만 쓴다(OS·serde 원문은 싣지 않는다).
const ERR_STORE: &str =
    "앱 데이터 폴더를 읽거나 쓰지 못했어요. 폴더 권한과 남은 저장 공간을 확인해 주세요.";
const ERR_SECRETS: &str = "보안 저장소(맥 키체인/Windows 자격 증명 관리자)를 쓰지 못했어요. 앱을 다시 켜 보고, 계속되면 컴퓨터를 다시 시작해 주세요.";
const ERR_DEVICES_FILE: &str = "등록된 기기 목록 파일이 손상돼서 읽지 못했어요.";
/// 신원이 반쪽인 상태(키만 없거나 파일만 없거나 손상). 화면은 [초기화하고 다시 시작]을 보인다.
pub const ERR_IDENTITY_BROKEN: &str = "이 노트북의 기기 정보가 불완전해요(보안 저장소가 초기화됐거나 파일이 손상됐을 수 있어요). [초기화하고 다시 시작]을 눌러야 해요. 이때 등록한 기기도 모두 지워져요.";
const ERR_LOCK: &str = "저장소를 쓰지 못했어요. 앱을 다시 켜 주세요.";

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
        let e = keyring::Entry::new(KEYRING_SERVICE, name).map_err(|_| ERR_SECRETS.to_string())?;
        match e.get_password() {
            Ok(v) => Ok(Some(v)),
            Err(keyring::Error::NoEntry) => Ok(None),
            Err(_) => Err(ERR_SECRETS.into()),
        }
    }
    fn set(&self, name: &str, value: &str) -> Result<(), String> {
        keyring::Entry::new(KEYRING_SERVICE, name)
            .and_then(|e| e.set_password(value))
            .map_err(|_| ERR_SECRETS.to_string())
    }
    fn delete(&self, name: &str) -> Result<(), String> {
        match keyring::Entry::new(KEYRING_SERVICE, name).and_then(|e| e.delete_credential()) {
            Ok(()) | Err(keyring::Error::NoEntry) => Ok(()),
            Err(_) => Err(ERR_SECRETS.into()),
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
        std::fs::create_dir_all(&dir).map_err(|_| ERR_STORE.to_string())?;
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
            Err(_) => Err(ERR_SECRETS.into()),
        }
    }
    fn set(&self, name: &str, value: &str) -> Result<(), String> {
        write_atomic(&self.path(name), value.as_bytes(), true).map_err(|_| ERR_SECRETS.to_string())
    }
    fn delete(&self, name: &str) -> Result<(), String> {
        match std::fs::remove_file(self.path(name)) {
            Ok(()) => Ok(()),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(()),
            Err(_) => Err(ERR_SECRETS.into()),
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
        let mut f = opts.open(&tmp).map_err(|_| ERR_STORE.to_string())?;
        f.write_all(data).map_err(|_| ERR_STORE.to_string())?;
        f.sync_all().map_err(|_| ERR_STORE.to_string())?;
    }
    std::fs::rename(&tmp, path).map_err(|_| ERR_STORE.to_string())
}

// ───────────────────────── 등록 기기 ─────────────────────────

/// 등록된 기기 한 대(비밀 제외). `relay_key`는 [`AppStore::relay_key`]로만 읽는다.
/// (예전 파일의 `relay_key_acked` 값은 읽을 때 무시한다. 저장은 양쪽 RELAY_KEY 응답 뒤에만 하므로 필요 없다.)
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
}

/// 삭제한 기기의 기록(규격 4.7 revoked와 비슷). 다시 등록할 때 `key_epoch`가 되돌아가지 않게
/// 하한만 남긴다. 비밀(중계 키)은 남기지 않는다.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct RevokedRecord {
    pub device_id: String,
    /// 삭제할 때 쓰던 key_epoch. 다시 등록하면 이보다 커야 한다.
    pub key_epoch: u32,
    pub revoked_at: u64,
}

/// 삭제 기록 보관 상한(오래된 것부터 버림). 한 기기당 하나이고 아주 작다.
const MAX_REVOKED: usize = 64;

#[derive(Serialize, Deserialize, Default)]
struct DeviceFile {
    version: u32,
    devices: Vec<DeviceRecord>,
    #[serde(default)]
    revoked: Vec<RevokedRecord>,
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

/// 기기 ID를 소문자 UUID 문자열로 맞춘다(대소문자 달라서 못 찾는 일을 막는다). UUID가 아니면 소문자로만.
pub fn normalize_device_id(id: &str) -> String {
    match lb_core::util::uuid_to_bytes(id.trim()) {
        Some(b) => lb_core::util::uuid_to_string(&b),
        None => id.trim().to_ascii_lowercase(),
    }
}

fn relay_secret_name(device_id: &str) -> String {
    format!("relay-key-{}", normalize_device_id(device_id))
}

fn now_wall_ms() -> u64 {
    use lb_core::clock::{Clock, SystemClock};
    SystemClock.now_ms()
}

/// 이 기기 신원의 상태.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum IdentityState {
    /// 아직 없음(처음 쓸 때 자동으로 만든다).
    Fresh,
    /// 파일과 키가 모두 있고 읽힌다.
    Ready,
    /// 한쪽만 있거나 손상됨. 초기화(`reset_all`)해야 한다.
    Broken,
}

enum SelfRead {
    Missing,
    Corrupt,
    Found(SelfFile),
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
        std::fs::create_dir_all(&dir).map_err(|_| ERR_STORE.to_string())?;
        Ok(Self {
            dir,
            secrets,
            lock: Mutex::new(()),
        })
    }

    fn guard(&self) -> Result<std::sync::MutexGuard<'_, ()>, String> {
        self.lock.lock().map_err(|_| ERR_LOCK.to_string())
    }

    fn read_self(&self) -> Result<SelfRead, String> {
        match std::fs::read(self.dir.join("self.json")) {
            Ok(b) => Ok(match serde_json::from_slice::<SelfFile>(&b) {
                Ok(f) if lb_core::util::uuid_to_bytes(&f.device_id).is_some() => SelfRead::Found(f),
                _ => SelfRead::Corrupt,
            }),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(SelfRead::Missing),
            Err(_) => Err(ERR_STORE.into()),
        }
    }

    fn load_identity_from(f: &SelfFile, key_b64: &str) -> Option<Identity> {
        let der = STANDARD.decode(key_b64).ok()?;
        Identity::from_pkcs8(&f.name, &der).ok()
    }

    /// 신원 상태만 확인한다(만들지 않는다). 보안 저장소가 일시적으로 안 읽히면 `Err`.
    pub fn identity_state(&self) -> Result<IdentityState, String> {
        let _g = self.guard()?;
        let file = self.read_self()?;
        let key = self.secrets.get(SECRET_IDENTITY)?;
        Ok(match (file, key) {
            (SelfRead::Missing, None) => IdentityState::Fresh,
            (SelfRead::Found(f), Some(k)) => {
                if Self::load_identity_from(&f, &k).is_some() {
                    IdentityState::Ready
                } else {
                    IdentityState::Broken
                }
            }
            _ => IdentityState::Broken,
        })
    }

    /// 이 기기의 신원(개인키·device_id·이름). 없으면 새로 만들어 저장한다.
    /// 반환: (신원, device_id UUID 문자열, 이름). 반쪽·손상 상태면 [`ERR_IDENTITY_BROKEN`].
    pub fn load_or_create_identity(
        &self,
        default_name: &str,
    ) -> Result<(Identity, String, String), String> {
        let _g = self.guard()?;
        let self_path = self.dir.join("self.json");
        let file = self.read_self()?;
        let key = self.secrets.get(SECRET_IDENTITY)?;
        match (file, key) {
            (SelfRead::Found(f), Some(k)) => {
                let id = Self::load_identity_from(&f, &k).ok_or(ERR_IDENTITY_BROKEN)?;
                let device_id = normalize_device_id(&f.device_id);
                Ok((id, device_id, f.name))
            }
            (SelfRead::Missing, None) => {
                let id = Identity::generate(default_name).map_err(|_| ERR_SECRETS.to_string())?;
                let device_id = random_uuid()?;
                // 키를 먼저 저장하고(실패하면 아무것도 남기지 않음) 그다음 파일을 쓴다.
                self.secrets
                    .set(SECRET_IDENTITY, &STANDARD.encode(id.key_bytes()))?;
                let f = SelfFile {
                    version: 1,
                    device_id: device_id.clone(),
                    name: default_name.to_string(),
                };
                let bytes = serde_json::to_vec_pretty(&f).map_err(|_| ERR_STORE.to_string())?;
                if let Err(e) = write_atomic(&self_path, &bytes, false) {
                    let _ = self.secrets.delete(SECRET_IDENTITY);
                    return Err(e);
                }
                Ok((id, device_id, default_name.to_string()))
            }
            // 한쪽만 남은 상태(보안 저장소 초기화·백업 복원·파일 손상)는 조용히 새로 만들지 않는다.
            // 새 키로 바꾸면 기존에 등록된 기기가 모두 맞지 않게 되기 때문이다(규격 1.2: 복원 시 재페어링).
            _ => Err(ERR_IDENTITY_BROKEN.into()),
        }
    }

    /// 이 노트북의 신원과 등록된 기기를 모두 지운다(규격 1.2 "다시 등록"). 반쪽 상태에서도 된다.
    /// 순서: 기기별 비밀 -> 목록 -> 개인키 -> 기기 정보 파일. 중간에 끊겨도 다시 부르면 끝까지 간다.
    /// 요청 번호 카운터(`request_ids.json`)는 되돌리지 않는다.
    pub fn reset_all(&self) -> Result<(), String> {
        let _g = self.guard()?;
        if let Ok(f) = self.read_devices() {
            for d in &f.devices {
                self.secrets.delete(&relay_secret_name(&d.device_id))?;
            }
        }
        for name in ["devices.json", "self.json"] {
            if name == "self.json" {
                self.secrets.delete(SECRET_IDENTITY)?;
            }
            match std::fs::remove_file(self.dir.join(name)) {
                Ok(()) => {}
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
                Err(_) => return Err(ERR_STORE.into()),
            }
        }
        Ok(())
    }

    fn read_devices(&self) -> Result<DeviceFile, String> {
        match std::fs::read(self.dir.join("devices.json")) {
            Ok(b) => serde_json::from_slice(&b).map_err(|_| ERR_DEVICES_FILE.to_string()),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(DeviceFile {
                version: 1,
                devices: vec![],
                revoked: vec![],
            }),
            Err(_) => Err(ERR_STORE.into()),
        }
    }

    fn write_devices(&self, f: &DeviceFile) -> Result<(), String> {
        let bytes = serde_json::to_vec_pretty(f).map_err(|_| ERR_STORE.to_string())?;
        write_atomic(&self.dir.join("devices.json"), &bytes, false)
    }

    pub fn devices(&self) -> Result<Vec<DeviceRecord>, String> {
        let _g = self.guard()?;
        Ok(self.read_devices()?.devices)
    }

    pub fn device_count(&self) -> Result<usize, String> {
        Ok(self.devices()?.len())
    }

    /// 이 ID(대소문자 무관)의 기기가 등록돼 있는지.
    pub fn has_device(&self, device_id: &str) -> Result<bool, String> {
        let id = normalize_device_id(device_id);
        Ok(self
            .devices()?
            .iter()
            .any(|d| normalize_device_id(&d.device_id) == id))
    }

    /// 삭제 기록(시험·진단용).
    pub fn revoked(&self) -> Result<Vec<RevokedRecord>, String> {
        let _g = self.guard()?;
        Ok(self.read_devices()?.revoked)
    }

    fn epoch_floor(f: &DeviceFile, id: &str) -> u32 {
        let cur = f
            .devices
            .iter()
            .filter(|d| normalize_device_id(&d.device_id) == id)
            .map(|d| d.key_epoch)
            .max()
            .unwrap_or(0);
        let tomb = f
            .revoked
            .iter()
            .filter(|r| normalize_device_id(&r.device_id) == id)
            .map(|r| r.key_epoch)
            .max()
            .unwrap_or(0);
        cur.max(tomb)
    }

    /// 이 기기를 (다시) 등록할 때 쓸 `key_epoch`: 현재 기록과 삭제 기록 중 큰 값 + 1(4.8: 단조 증가).
    pub fn next_key_epoch(&self, device_id: &str) -> Result<u32, String> {
        let _g = self.guard()?;
        let f = self.read_devices()?;
        Ok(Self::epoch_floor(&f, &normalize_device_id(device_id)).saturating_add(1))
    }

    /// 새 기기를 저장한다(중계 키 포함). 비밀을 먼저 저장하고 목록을 쓴다. 목록 쓰기가 실패하면
    /// 방금 쓴 비밀을 지운다. 같은 `device_id`(대소문자 무관)가 이미 있으면 교체한다(다시 페어링).
    /// 8대를 넘기는 새 기기 추가와, 이전 `key_epoch`(현재 기록·삭제 기록)보다 크지 않은 값은 거부한다.
    pub fn add_device(&self, mut rec: DeviceRecord, relay_key: &[u8; 32]) -> Result<(), String> {
        let _g = self.guard()?;
        rec.device_id = normalize_device_id(&rec.device_id);
        let mut f = self.read_devices()?;
        let replacing = f
            .devices
            .iter()
            .any(|d| normalize_device_id(&d.device_id) == rec.device_id);
        if !replacing && f.devices.len() >= MAX_DEVICES {
            return Err("기기는 8대까지 등록할 수 있어요".into());
        }
        if rec.key_epoch <= Self::epoch_floor(&f, &rec.device_id) {
            return Err("이 기기의 이전 등록보다 새 번호가 커야 해서 저장하지 못했어요.".into());
        }
        let name = relay_secret_name(&rec.device_id);
        let old_secret = self.secrets.get(&name).ok().flatten();
        self.secrets.set(&name, &STANDARD.encode(relay_key))?;
        f.devices
            .retain(|d| normalize_device_id(&d.device_id) != rec.device_id);
        // 새 기록이 하한을 이어받으므로 삭제 기록은 정리한다.
        f.revoked
            .retain(|r| normalize_device_id(&r.device_id) != rec.device_id);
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

    /// 로컬에서만 삭제한다(UNPAIR 프레임은 보내지 않는다). 목록에서 먼저 빼며 `key_epoch` 하한을
    /// 삭제 기록으로 남기고(다시 등록해도 번호가 되돌아가지 않게), 그다음 중계 키를 지운다.
    pub fn remove_device(&self, device_id: &str) -> Result<bool, String> {
        let _g = self.guard()?;
        let id = normalize_device_id(device_id);
        let mut f = self.read_devices()?;
        let Some(pos) = f
            .devices
            .iter()
            .position(|d| normalize_device_id(&d.device_id) == id)
        else {
            return Ok(false);
        };
        let removed = f.devices.remove(pos);
        let floor = Self::epoch_floor(
            &DeviceFile {
                version: 1,
                devices: vec![],
                revoked: f.revoked.clone(),
            },
            &id,
        )
        .max(removed.key_epoch);
        f.revoked
            .retain(|r| normalize_device_id(&r.device_id) != id);
        f.revoked.push(RevokedRecord {
            device_id: id.clone(),
            key_epoch: floor,
            revoked_at: now_wall_ms(),
        });
        if f.revoked.len() > MAX_REVOKED {
            let extra = f.revoked.len() - MAX_REVOKED;
            f.revoked.drain(..extra);
        }
        self.write_devices(&f)?;
        self.secrets.delete(&relay_secret_name(&id))?;
        Ok(true)
    }

    /// 기기의 중계 마스터 키(32바이트). 호출 측은 로그에 남기지 않는다.
    pub fn relay_key(&self, device_id: &str) -> Result<Option<[u8; 32]>, String> {
        let _g = self.guard()?;
        let Some(s) = self.secrets.get(&relay_secret_name(device_id))? else {
            return Ok(None);
        };
        let v = STANDARD
            .decode(s)
            .map_err(|_| "저장된 인터넷 중계 준비 정보가 손상됐어요.".to_string())?;
        v.try_into()
            .map(Some)
            .map_err(|_| "저장된 인터넷 중계 준비 정보가 손상됐어요.".to_string())
    }

    /// 영속 request_id 카운터(규격 1.2): 1000개 앞까지 예약해 저장하고, 재시작하면 예약분 뒤부터
    /// 쓴다(건너뜀 허용). 카운터가 줄어드는 일이 없다.
    pub fn request_ids(&self) -> Result<RequestIds, String> {
        let _g = self.guard()?;
        let path = self.dir.join("request_ids.json");
        let start = match std::fs::read(&path) {
            Ok(b) => {
                serde_json::from_slice::<CounterFile>(&b)
                    .map_err(|_| ERR_STORE.to_string())?
                    .reserved
            }
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => 0,
            Err(_) => return Err(ERR_STORE.into()),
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
        let mut g = self.st.lock().map_err(|_| ERR_LOCK.to_string())?;
        let new_reserved = g.0.saturating_add(RESERVE_BLOCK);
        let bytes = serde_json::to_vec(&CounterFile {
            reserved: new_reserved,
        })
        .map_err(|_| ERR_STORE.to_string())?;
        write_atomic(&self.path, &bytes, false)?;
        g.1 = new_reserved;
        Ok(())
    }

    pub fn next(&self) -> Result<u64, String> {
        let need_reserve = {
            let g = self.st.lock().map_err(|_| ERR_LOCK.to_string())?;
            g.0 >= g.1
        };
        if need_reserve {
            self.reserve_more()?;
        }
        let mut g = self.st.lock().map_err(|_| ERR_LOCK.to_string())?;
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
    getrandom::getrandom(&mut b)
        .map_err(|_| "이 컴퓨터에서 무작위 값을 만들지 못했어요.".to_string())?;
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
        assert_eq!(open(&d).identity_state().unwrap(), IdentityState::Ready);
    }

    #[test]
    fn missing_key_with_existing_file_is_an_error_not_a_silent_new_identity() {
        let d = tmp("half");
        open(&d).load_or_create_identity("PC").unwrap();
        std::fs::remove_dir_all(d.join("sec")).unwrap();
        let e = open(&d).load_or_create_identity("PC").err().unwrap();
        assert_eq!(e, ERR_IDENTITY_BROKEN);
        assert_eq!(open(&d).identity_state().unwrap(), IdentityState::Broken);
    }

    #[test]
    fn half_identity_states_are_all_reported_as_broken_and_reset_recovers() {
        // (1) 파일만 있고 키 없음, (2) 키만 있고 파일 없음, (3) 파일 손상, (4) 키 손상
        for case in 1..=4 {
            let d = tmp("reset");
            let s = open(&d);
            s.load_or_create_identity("PC").unwrap();
            let old_id = normalize_device_id(&random_uuid().unwrap());
            s.add_device(rec(&old_id), &[3u8; 32]).unwrap();
            match case {
                1 => std::fs::remove_file(d.join("sec").join("secret-identity-pkcs8-v1")).unwrap(),
                2 => std::fs::remove_file(d.join("self.json")).unwrap(),
                3 => std::fs::write(d.join("self.json"), b"{not json").unwrap(),
                _ => {
                    std::fs::write(d.join("sec").join("secret-identity-pkcs8-v1"), b"!!!").unwrap()
                }
            }
            let s = open(&d);
            assert_eq!(s.identity_state().unwrap(), IdentityState::Broken, "{case}");
            let e = s.load_or_create_identity("PC").err().unwrap();
            // 화면에 나가는 문구에 serde/OS 원문이 없어야 한다.
            assert_eq!(e, ERR_IDENTITY_BROKEN, "{case}");
            s.reset_all().unwrap();
            assert_eq!(s.identity_state().unwrap(), IdentityState::Fresh, "{case}");
            assert!(
                s.devices().unwrap().is_empty(),
                "{case}: 등록 기기도 지워진다"
            );
            assert_eq!(
                s.relay_key(&old_id).unwrap(),
                None,
                "{case}: 기기 비밀도 지워진다"
            );
            let (_, new_id, _) = s.load_or_create_identity("PC2").unwrap();
            assert_ne!(new_id, "", "{case}");
            assert_eq!(s.identity_state().unwrap(), IdentityState::Ready, "{case}");
        }
    }

    #[test]
    fn reset_on_a_fresh_store_is_harmless_and_idempotent() {
        let d = tmp("reset0");
        let s = open(&d);
        s.reset_all().unwrap();
        s.reset_all().unwrap();
        assert_eq!(s.identity_state().unwrap(), IdentityState::Fresh);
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
        assert!(s.remove_device(&id).unwrap());
        assert!(!s.remove_device(&id).unwrap());
        assert_eq!(s.relay_key(&id).unwrap(), None);
    }

    #[test]
    fn old_devices_json_with_relay_key_acked_still_loads() {
        let d = tmp("compat");
        let s = open(&d);
        let id = random_uuid().unwrap();
        let old = format!(
            r#"{{"version":1,"devices":[{{"device_id":"{id}","name":"폰","platform":"android","spki":"AAAA","fp":"{}","key_epoch":3,"paired_at":5,"relay_key_acked":false}}]}}"#,
            "ab".repeat(32)
        );
        std::fs::write(d.join("devices.json"), old).unwrap();
        let l = s.devices().unwrap();
        assert_eq!(l.len(), 1);
        assert_eq!(l[0].key_epoch, 3);
        assert!(s.remove_device(&id).unwrap());
        assert_eq!(s.revoked().unwrap()[0].key_epoch, 3);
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
    fn device_id_case_is_normalized_for_lookup_store_and_compare() {
        let d = tmp("norm");
        let s = open(&d);
        let id = random_uuid().unwrap();
        let upper = id.to_uppercase();
        s.add_device(rec(&upper), &[5u8; 32]).unwrap();
        // 저장은 소문자 UUID, 대문자로 찾아도 소문자로 찾아도 같은 기기.
        assert_eq!(s.devices().unwrap()[0].device_id, id);
        assert!(s.has_device(&upper).unwrap() && s.has_device(&id).unwrap());
        assert_eq!(s.relay_key(&upper).unwrap(), Some([5u8; 32]));
        // 대문자로 다시 등록해도 교체(기기 수 그대로, epoch 하한 적용).
        let mut r = rec(&upper);
        r.key_epoch = 2;
        s.add_device(r, &[6u8; 32]).unwrap();
        assert_eq!(s.device_count().unwrap(), 1);
        assert_eq!(s.next_key_epoch(&upper).unwrap(), 3);
        assert!(s.remove_device(&upper).unwrap());
        assert_eq!(s.devices().unwrap().len(), 0);
        assert_eq!(normalize_device_id(&upper), id);
    }

    #[test]
    fn removing_leaves_an_epoch_floor_so_reregistering_never_goes_back() {
        let d = tmp("tomb");
        let s = open(&d);
        let id = random_uuid().unwrap();
        let mut r = rec(&id);
        r.key_epoch = 4;
        s.add_device(r, &[1u8; 32]).unwrap();
        assert!(s.remove_device(&id.to_uppercase()).unwrap());
        // 삭제 기록에는 번호만 있고 비밀은 없다.
        let rv = s.revoked().unwrap();
        assert_eq!(rv.len(), 1);
        assert_eq!(rv[0].device_id, id);
        assert_eq!(rv[0].key_epoch, 4);
        let json = std::fs::read_to_string(d.join("devices.json")).unwrap();
        assert!(!json.contains(&STANDARD.encode([1u8; 32])));
        assert_eq!(s.relay_key(&id).unwrap(), None);
        // 다시 등록하면 max(삭제 기록, 이전)+1.
        assert_eq!(s.next_key_epoch(&id).unwrap(), 5);
        // 하한 이하(1)로는 저장할 수 없다.
        assert!(s.add_device(rec(&id), &[2u8; 32]).is_err());
        assert!(s.devices().unwrap().is_empty());
        assert_eq!(
            s.relay_key(&id).unwrap(),
            None,
            "실패하면 비밀도 남기지 않는다"
        );
        let mut r5 = rec(&id);
        r5.key_epoch = 5;
        s.add_device(r5, &[2u8; 32]).unwrap();
        assert!(
            s.revoked().unwrap().is_empty(),
            "하한은 새 기록이 이어받는다"
        );
        // 다시 지워도 하한은 5로 올라간다. 지우기를 반복해도 줄지 않는다.
        s.remove_device(&id).unwrap();
        assert_eq!(s.next_key_epoch(&id).unwrap(), 6);
        // 재시작해도 남아 있다.
        assert_eq!(open(&d).next_key_epoch(&id).unwrap(), 6);
    }

    #[test]
    fn removing_unknown_device_leaves_no_tombstone() {
        let d = tmp("tomb0");
        let s = open(&d);
        assert!(!s.remove_device(&random_uuid().unwrap()).unwrap());
        assert!(s.revoked().unwrap().is_empty());
    }

    #[test]
    fn store_errors_shown_to_users_have_no_raw_text() {
        let d = tmp("raw");
        let s = open(&d);
        std::fs::write(d.join("devices.json"), b"{\"version\": oops").unwrap();
        let e = s.devices().err().unwrap();
        assert_eq!(e, ERR_DEVICES_FILE);
        assert!(!e.contains("expected") && !e.contains("line"));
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
