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
#[cfg(target_os = "macos")]
pub const ERR_SECRETS: &str = "키체인을 쓰지 못했어요. 키체인 팝업이 뜨면 암호를 넣고 '항상 허용'을 눌러 주세요. 팝업을 놓쳤다면 [다시 시도]를 눌러 보세요. 계속되면 맥을 다시 시작해 주세요.";
#[cfg(not(target_os = "macos"))]
pub const ERR_SECRETS: &str = "보안 저장소(Windows 자격 증명 관리자)를 쓰지 못했어요. [다시 시도]를 눌러 보고, 계속되면 컴퓨터를 다시 시작해 주세요.";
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

/// 내가 해제한 기기에 아직 전하지 못한 UNPAIR(규격 4.7 "보류"). 상대가 확인(ACK)하거나 30일이
/// 지나면 지운다. 비밀(중계 키)은 담지 않는다.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PendingUnpair {
    pub device_id: String,
    pub name: String,
    /// 해제한 기기의 인증서 지문(hex 64자). 이 지문의 연결에는 첫 프레임으로 UNPAIR만 보낸다.
    pub fp: String,
    pub unpair_id: String,
    /// 해제할 때 쓰던 key_epoch(상대의 현재 epoch보다 작으면 상대가 무시한다, 4.7-8).
    pub key_epoch: u32,
    pub created_at: u64,
    /// 해제 직전에 알던 상대 주소(`ip:포트`). 상대가 다시 보이지 않아도 직접 걸어 전달해 본다(규격 4.7-10).
    #[serde(default)]
    pub last_addr: Option<String>,
}

/// 상대가 먼저 해제해 내가 지운 기기. 상대가 ACK를 못 받고 UNPAIR를 다시 보낼 때 접속해서 ACK만
/// 받을 수 있게 30일 동안 지문을 기억한다(규격 4.7-7: 같은 `unpair_id`는 ACK만 다시).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AckOnlyPeer {
    pub device_id: String,
    pub name: String,
    pub fp: String,
    pub at: u64,
}

/// 보류·기록 보관 기간(30일, 규격 4.7).
pub const UNPAIR_KEEP_MS: u64 = lb_core::unpair::UNPAIR_RETENTION_MS;
const MAX_PENDING: usize = 32;

#[derive(Serialize, Deserialize, Default)]
struct DeviceFile {
    version: u32,
    devices: Vec<DeviceRecord>,
    #[serde(default)]
    revoked: Vec<RevokedRecord>,
    #[serde(default)]
    pending_unpair: Vec<PendingUnpair>,
    #[serde(default)]
    ack_only: Vec<AckOnlyPeer>,
    /// 처리한 `unpair_id`(hex 32자, 처음 본 시각 ms). 30일 보관(4.7-7).
    #[serde(default)]
    unpair_seen: Vec<(String, u64)>,
    /// 목록에서는 지웠지만 보안 저장소의 비밀 삭제가 실패한 기기 ID. 다음 기회에 다시 지운다(내부 기록).
    #[serde(default)]
    orphan_secrets: Vec<String>,
}

/// 마지막 연결 정보(비밀 아님). 화면에 "마지막 연결 시각·상대 앱 버전"을 보이고 재연결 주소로 쓴다.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct LinkMeta {
    #[serde(default)]
    pub last_connected_ms: Option<u64>,
    #[serde(default)]
    pub app_version: Option<String>,
    /// 마지막으로 연결에 성공했거나 mDNS로 본 상대 서버 주소(`ip:포트`). 보조 시도용.
    #[serde(default)]
    pub last_addr: Option<String>,
    /// 이 기기에서 마지막으로 받아들인 request_id(연결 시작 시에만 비교하는 영속 하한, 규격 1.2).
    #[serde(default)]
    pub last_rid: Option<u64>,
}

#[derive(Serialize, Deserialize, Default)]
struct LinkMetaFile {
    #[serde(default)]
    peers: std::collections::BTreeMap<String, LinkMeta>,
}

/// 받은 지문이 무엇인지(`lb/1` 연결의 첫 판정).
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum FpClass {
    Registered(Box<DeviceRecord>),
    /// 내가 해제했고 UNPAIR가 아직 전달되지 않은 기기.
    PendingUnpair(Box<PendingUnpair>),
    /// 상대가 먼저 해제한 기기(재전송 ACK 전용).
    AckOnly(Box<AckOnlyPeer>),
    Unknown,
}

/// 받은 UNPAIR 처리 결과.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PeerUnpairOutcome {
    /// 새 해제: 기기를 지웠다(지운 기록).
    Removed(Box<DeviceRecord>),
    /// 같은 `unpair_id` 재전송: ACK만.
    Duplicate,
    /// 현재 epoch보다 오래된 해제: 아무것도 지우지 않고 ACK만.
    Stale,
}

fn id16_hex(id: &[u8; 16]) -> String {
    lb_core::util::hex_encode(id)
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
                ..DeviceFile::default()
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
        // 다시 등록했으면 옛 해제 보류·ACK 전용 기록은 의미가 없다(새 epoch가 더 크다).
        f.pending_unpair
            .retain(|r| normalize_device_id(&r.device_id) != rec.device_id);
        f.ack_only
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
    /// 상대에게 해제를 알려야 하는 일반 삭제는 [`remove_device_with_unpair`](Self::remove_device_with_unpair).
    pub fn remove_device(&self, device_id: &str) -> Result<bool, String> {
        let _g = self.guard()?;
        Ok(self.remove_inner(device_id, None)?.is_some())
    }

    /// 삭제하고 상대에게 전할 UNPAIR를 보류로 남긴다(규격 4.7-1·3). 반환: 보류 기록(없는 기기면 None).
    /// 상대가 온라인이면 호출 측이 바로 보내고 ACK를 받으면 [`ack_pending_unpair`](Self::ack_pending_unpair)로 지운다.
    pub fn remove_device_with_unpair(
        &self,
        device_id: &str,
        now_ms: u64,
    ) -> Result<Option<PendingUnpair>, String> {
        let _g = self.guard()?;
        Ok(self
            .remove_inner(device_id, Some(now_ms))?
            .and_then(|(_, p)| p))
    }

    fn remove_inner(
        &self,
        device_id: &str,
        pending_at: Option<u64>,
    ) -> Result<Option<(DeviceRecord, Option<PendingUnpair>)>, String> {
        let id = normalize_device_id(device_id);
        let mut f = self.read_devices()?;
        let Some(pos) = f
            .devices
            .iter()
            .position(|d| normalize_device_id(&d.device_id) == id)
        else {
            return Ok(None);
        };
        let removed = f.devices.remove(pos);
        let mut pending_out = None;
        if let Some(now) = pending_at {
            let p = PendingUnpair {
                device_id: id.clone(),
                name: removed.name.clone(),
                fp: removed.fp.to_ascii_lowercase(),
                unpair_id: random_uuid()?,
                key_epoch: removed.key_epoch,
                created_at: now,
                last_addr: self
                    .read_link_meta()
                    .peers
                    .get(&id)
                    .and_then(|m| m.last_addr.clone()),
            };
            f.pending_unpair
                .retain(|x| normalize_device_id(&x.device_id) != id);
            f.pending_unpair.push(p.clone());
            if f.pending_unpair.len() > MAX_PENDING {
                let extra = f.pending_unpair.len() - MAX_PENDING;
                f.pending_unpair.drain(..extra);
            }
            f.ack_only
                .retain(|x| normalize_device_id(&x.device_id) != id);
            pending_out = Some(p);
        }
        let floor = Self::epoch_floor(
            &DeviceFile {
                version: 1,
                revoked: f.revoked.clone(),
                ..DeviceFile::default()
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
        // 목록에서는 이미 지웠다. 비밀 삭제가 실패해도 오류로 올리지 않고(해제 알림을 막지 않도록) 내부에 기록해 둔다.
        self.delete_secret_or_note(&id);
        Ok(Some((removed, pending_out)))
    }

    /// 지문이 무엇인지. 등록 기기 > 보류 UNPAIR 대상 > ACK 전용 순서로 찾는다(만료된 보류는 제외).
    pub fn classify_fp(&self, fp: &[u8; 32], now_ms: u64) -> Result<FpClass, String> {
        let _g = self.guard()?;
        let hex = lb_core::util::hex_encode(fp);
        let f = self.read_devices()?;
        if let Some(d) = f.devices.iter().find(|d| d.fp.eq_ignore_ascii_case(&hex)) {
            return Ok(FpClass::Registered(Box::new(d.clone())));
        }
        if let Some(p) = f.pending_unpair.iter().find(|p| {
            p.fp.eq_ignore_ascii_case(&hex) && now_ms.saturating_sub(p.created_at) < UNPAIR_KEEP_MS
        }) {
            return Ok(FpClass::PendingUnpair(Box::new(p.clone())));
        }
        if let Some(a) = f.ack_only.iter().find(|a| {
            a.fp.eq_ignore_ascii_case(&hex) && now_ms.saturating_sub(a.at) < UNPAIR_KEEP_MS
        }) {
            return Ok(FpClass::AckOnly(Box::new(a.clone())));
        }
        Ok(FpClass::Unknown)
    }

    /// 만료되지 않은 보류 UNPAIR 목록.
    pub fn pending_unpairs(&self, now_ms: u64) -> Result<Vec<PendingUnpair>, String> {
        let _g = self.guard()?;
        Ok(self
            .read_devices()?
            .pending_unpair
            .into_iter()
            .filter(|p| now_ms.saturating_sub(p.created_at) < UNPAIR_KEEP_MS)
            .collect())
    }

    /// 기기 비밀을 지운다. 실패해도 오류로 올리지 않고 `orphan_secrets`에 적어 둔다(다음 정리 때 재시도).
    /// 호출 시점에 `lock`을 쥐고 있어야 한다.
    fn delete_secret_or_note(&self, id: &str) {
        if self.secrets.delete(&relay_secret_name(id)).is_ok() {
            return;
        }
        if let Ok(mut f) = self.read_devices() {
            if !f.orphan_secrets.iter().any(|x| x == id) && f.orphan_secrets.len() < 64 {
                f.orphan_secrets.push(id.to_string());
                let _ = self.write_devices(&f);
            }
        }
    }

    /// 지우지 못한 기기 비밀이 남아 있으면 다시 지워 본다(시험·진단용 개수 반환).
    pub fn orphan_secret_count(&self) -> usize {
        self.guard()
            .ok()
            .and_then(|_g| self.read_devices().ok())
            .map_or(0, |f| f.orphan_secrets.len())
    }

    /// 상대가 ACK한 UNPAIR의 보류 기록을 지운다. 지웠으면 true.
    pub fn ack_pending_unpair(&self, unpair_id: &str) -> Result<bool, String> {
        let _g = self.guard()?;
        let mut f = self.read_devices()?;
        let before = f.pending_unpair.len();
        f.pending_unpair
            .retain(|p| !p.unpair_id.eq_ignore_ascii_case(unpair_id));
        if f.pending_unpair.len() == before {
            return Ok(false);
        }
        self.write_devices(&f)?;
        Ok(true)
    }

    /// 30일 지난 보류·ACK 전용·`unpair_id` 기록을 정리한다. 지운 개수를 돌려준다.
    pub fn purge_expired(&self, now_ms: u64) -> Result<usize, String> {
        let _g = self.guard()?;
        let mut f = self.read_devices()?;
        let before_orphans = f.orphan_secrets.len();
        let still: Vec<String> = f
            .orphan_secrets
            .iter()
            .filter(|id| {
                // 그 사이 다시 등록된 기기의 비밀은 지우지 않는다.
                let registered = f
                    .devices
                    .iter()
                    .any(|d| normalize_device_id(&d.device_id) == **id);
                !registered && self.secrets.delete(&relay_secret_name(id)).is_err()
            })
            .cloned()
            .collect();
        let orphans_changed = still.len() != before_orphans;
        f.orphan_secrets = still;
        let n = f.pending_unpair.len() + f.ack_only.len() + f.unpair_seen.len();
        f.pending_unpair
            .retain(|p| now_ms.saturating_sub(p.created_at) < UNPAIR_KEEP_MS);
        f.ack_only
            .retain(|a| now_ms.saturating_sub(a.at) < UNPAIR_KEEP_MS);
        f.unpair_seen
            .retain(|(_, t)| now_ms.saturating_sub(*t) < UNPAIR_KEEP_MS);
        let left = f.pending_unpair.len() + f.ack_only.len() + f.unpair_seen.len();
        if left != n || orphans_changed {
            self.write_devices(&f)?;
        }
        Ok(n - left)
    }

    /// 상대가 보낸 UNPAIR를 규격 4.7의 규칙(`unpair_id` 중복 제거, `key_epoch` 바인딩)으로 처리한다.
    /// `device_id`는 이 연결의 지문이 가리키는 기기. 새 해제면 기기를 지우고(중계 키 포함, epoch 하한은 남김)
    /// 재전송 ACK용으로 지문을 30일 보관한다. 보류 UNPAIR는 만들지 않는다(상대가 이미 안다).
    pub fn apply_peer_unpair(
        &self,
        device_id: &str,
        msg: &lb_core::message::Unpair,
        now_ms: u64,
    ) -> Result<PeerUnpairOutcome, String> {
        let id = normalize_device_id(device_id);
        let out = self.apply_peer_unpair_locked(&id, msg, now_ms)?;
        if matches!(out, PeerUnpairOutcome::Removed(_)) {
            let _ = self.set_link_meta(&id, |m| *m = LinkMeta::default());
        }
        Ok(out)
    }

    fn apply_peer_unpair_locked(
        &self,
        id: &str,
        msg: &lb_core::message::Unpair,
        now_ms: u64,
    ) -> Result<PeerUnpairOutcome, String> {
        let _g = self.guard()?;
        let id = id.to_string();
        let mut f = self.read_devices()?;
        let cur = f
            .devices
            .iter()
            .find(|d| normalize_device_id(&d.device_id) == id)
            .cloned();
        let mut log = lb_core::unpair::UnpairLog::restore(
            &f.unpair_seen
                .iter()
                .filter_map(|(h, t)| {
                    lb_core::util::hex_decode(h)
                        .and_then(|b| <[u8; 16]>::try_from(b).ok())
                        .map(|b| (b, *t))
                })
                .collect::<Vec<_>>(),
        );
        let decision = log
            .on_receive(msg, cur.as_ref().map_or(0, |d| d.key_epoch), now_ms)
            .map_err(|_| "상대가 보낸 해제 요청의 형식이 올바르지 않아요.".to_string())?;
        let new_seen: Vec<(String, u64)> = log
            .entries()
            .iter()
            .map(|(k, t)| (id16_hex(k), *t))
            .collect();
        // 오래된·반복된 UNPAIR로 파일을 계속 다시 쓰지 않는다: 기록이 바뀐 때만 쓴다.
        let unseen_changed = new_seen != f.unpair_seen;
        f.unpair_seen = new_seen;
        use lb_core::unpair::UnpairDecision as D;
        let out = match (decision, cur) {
            (D::Process, Some(rec)) => {
                let pos = f
                    .devices
                    .iter()
                    .position(|d| normalize_device_id(&d.device_id) == id);
                if let Some(pos) = pos {
                    f.devices.remove(pos);
                }
                let floor = Self::epoch_floor(&f, &id).max(rec.key_epoch);
                f.revoked
                    .retain(|r| normalize_device_id(&r.device_id) != id);
                f.revoked.push(RevokedRecord {
                    device_id: id.clone(),
                    key_epoch: floor,
                    revoked_at: now_ms,
                });
                if f.revoked.len() > MAX_REVOKED {
                    let extra = f.revoked.len() - MAX_REVOKED;
                    f.revoked.drain(..extra);
                }
                f.pending_unpair
                    .retain(|p| normalize_device_id(&p.device_id) != id);
                f.ack_only
                    .retain(|a| normalize_device_id(&a.device_id) != id);
                f.ack_only.push(AckOnlyPeer {
                    device_id: id.clone(),
                    name: rec.name.clone(),
                    fp: rec.fp.to_ascii_lowercase(),
                    at: now_ms,
                });
                PeerUnpairOutcome::Removed(Box::new(rec))
            }
            // 등록 기록이 없는데 처음 보는 UNPAIR(ACK 전용 연결 등): 지울 것이 없다. ACK만.
            (D::Process, None) | (D::DuplicateAckOnly, _) => PeerUnpairOutcome::Duplicate,
            (D::StaleAckOnly, _) => PeerUnpairOutcome::Stale,
        };
        if matches!(out, PeerUnpairOutcome::Removed(_)) || unseen_changed {
            self.write_devices(&f)?;
        }
        if matches!(out, PeerUnpairOutcome::Removed(_)) {
            self.delete_secret_or_note(&id);
        }
        Ok(out)
    }

    fn read_link_meta(&self) -> LinkMetaFile {
        std::fs::read(self.dir.join("links.json"))
            .ok()
            .and_then(|b| serde_json::from_slice(&b).ok())
            .unwrap_or_default()
    }

    /// 기기의 마지막 연결 정보(없으면 비어 있음).
    pub fn link_meta(&self, device_id: &str) -> LinkMeta {
        let Ok(_g) = self.guard() else {
            return LinkMeta::default();
        };
        self.read_link_meta()
            .peers
            .get(&normalize_device_id(device_id))
            .cloned()
            .unwrap_or_default()
    }

    /// 마지막 연결 정보를 고친다. 바뀐 게 없으면 파일을 쓰지 않는다.
    pub fn set_link_meta(
        &self,
        device_id: &str,
        f: impl FnOnce(&mut LinkMeta),
    ) -> Result<(), String> {
        let _g = self.guard()?;
        let id = normalize_device_id(device_id);
        let mut file = self.read_link_meta();
        let old = file.peers.get(&id).cloned().unwrap_or_default();
        let mut new = old.clone();
        f(&mut new);
        if new == old {
            return Ok(());
        }
        // 등록되지 않은 기기의 정보는 쌓지 않는다(상한 겸용).
        if file.peers.len() >= 64 && !file.peers.contains_key(&id) {
            return Ok(());
        }
        file.peers.insert(id, new);
        let bytes = serde_json::to_vec_pretty(&file).map_err(|_| ERR_STORE.to_string())?;
        write_atomic(&self.dir.join("links.json"), &bytes, false)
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
        Self::reserve_locked(&self.path, &mut g)
    }

    fn reserve_locked(path: &Path, g: &mut (u64, u64)) -> Result<(), String> {
        let new_reserved = g.0.saturating_add(RESERVE_BLOCK);
        let bytes = serde_json::to_vec(&CounterFile {
            reserved: new_reserved,
        })
        .map_err(|_| ERR_STORE.to_string())?;
        write_atomic(path, &bytes, false)?;
        g.1 = new_reserved;
        Ok(())
    }

    /// 다음 번호를 발급한다. 예약 확인과 발급을 한 잠금 안에서 해서 여러 스레드가 같은 번호를 받지 않는다.
    pub fn next(&self) -> Result<u64, String> {
        let mut g = self.st.lock().map_err(|_| ERR_LOCK.to_string())?;
        if g.0 >= g.1 {
            Self::reserve_locked(&self.path, &mut g)?;
        }
        let v = g.0;
        g.0 += 1;
        Ok(v)
    }

    /// 다음 번호를 `min_next` 이상으로 올린다(내려가지는 않는다). 상대가 "요청 번호가 이미 쓰였다"(1007)로
    /// 계속 거절할 때(백업 복원 등으로 우리 카운터가 되돌아간 경우) 크게 건너뛰어 다시 시도하는 데 쓴다.
    pub fn bump_to(&self, min_next: u64) -> Result<(), String> {
        let mut g = self.st.lock().map_err(|_| ERR_LOCK.to_string())?;
        if min_next > g.0 {
            g.0 = min_next;
        }
        if g.0 >= g.1 {
            Self::reserve_locked(&self.path, &mut g)?;
        }
        Ok(())
    }

    /// 다음에 줄 번호(시험·진단용).
    pub fn peek(&self) -> u64 {
        self.st.lock().map(|g| g.0).unwrap_or(0)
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

    const ID1: &str = "11111111-1111-4111-8111-111111111111";
    const MONTH: u64 = 30 * 24 * 3600 * 1000;

    fn fp_bytes() -> [u8; 32] {
        [0xab; 32]
    }

    #[test]
    fn unpair_is_held_for_30_days_and_survives_reopen() {
        let d = tmp("pend");
        let s = open(&d);
        s.add_device(rec(ID1), &[1u8; 32]).unwrap();
        let p = s.remove_device_with_unpair(ID1, 1000).unwrap().unwrap();
        assert_eq!((p.key_epoch, p.created_at), (1, 1000));
        assert!(!s.has_device(ID1).unwrap());
        assert!(s.remove_device_with_unpair(ID1, 1000).unwrap().is_none());
        let s2 = open(&d);
        assert_eq!(s2.pending_unpairs(2000).unwrap().len(), 1);
        assert!(matches!(
            s2.classify_fp(&fp_bytes(), 2000).unwrap(),
            FpClass::PendingUnpair(_)
        ));
        // 30일이 지나면 목록에서 빠지고 지문도 모르는 것이 된다.
        assert!(s2.pending_unpairs(1000 + MONTH + 1).unwrap().is_empty());
        assert!(matches!(
            s2.classify_fp(&fp_bytes(), 1000 + MONTH + 1).unwrap(),
            FpClass::Unknown
        ));
        assert_eq!(s2.purge_expired(1000 + MONTH + 1).unwrap(), 1);
        assert!(!s2.ack_pending_unpair(&p.unpair_id).unwrap());
    }

    #[test]
    fn ack_clears_the_pending_and_registering_again_drops_it() {
        let d = tmp("ack");
        let s = open(&d);
        s.add_device(rec(ID1), &[1u8; 32]).unwrap();
        let p = s.remove_device_with_unpair(ID1, 5).unwrap().unwrap();
        assert!(s.ack_pending_unpair(&p.unpair_id).unwrap());
        assert!(s.pending_unpairs(6).unwrap().is_empty());
        // 다시 등록하면 옛 보류가 새 등록을 지우지 못하게 사라진다.
        let mut r2 = rec(ID1);
        r2.key_epoch = 2;
        s.add_device(r2, &[1u8; 32]).unwrap();
        let p2 = s.remove_device_with_unpair(ID1, 7).unwrap().unwrap();
        let mut r3 = rec(ID1);
        r3.key_epoch = 3;
        s.add_device(r3, &[1u8; 32]).unwrap();
        assert!(s.pending_unpairs(8).unwrap().is_empty());
        assert!(matches!(
            s.classify_fp(&fp_bytes(), 8).unwrap(),
            FpClass::Registered(_)
        ));
        let _ = p2;
    }

    #[test]
    fn peer_unpair_removes_dedupes_and_ignores_stale_epochs() {
        use lb_core::message::Unpair;
        let d = tmp("peer");
        let s = open(&d);
        let mut r = rec(ID1);
        r.key_epoch = 4;
        s.add_device(r, &[1u8; 32]).unwrap();
        let uid = random_uuid().unwrap();
        let msg = |id: &str, e: u32| Unpair {
            reason: None,
            unpair_id: id.into(),
            key_epoch: e,
        };
        // 낮은 epoch: 무시(ACK는 호출 측이 한다).
        assert!(matches!(
            s.apply_peer_unpair(ID1, &msg(&uid, 3), 10).unwrap(),
            PeerUnpairOutcome::Stale
        ));
        assert!(s.has_device(ID1).unwrap());
        // 같은 id의 재전송: 이미 본 것이다.
        assert!(matches!(
            s.apply_peer_unpair(ID1, &msg(&uid, 4), 11).unwrap(),
            PeerUnpairOutcome::Duplicate
        ));
        assert!(s.has_device(ID1).unwrap());
        let uid2 = random_uuid().unwrap();
        assert!(matches!(
            s.apply_peer_unpair(ID1, &msg(&uid2, 4), 12).unwrap(),
            PeerUnpairOutcome::Removed(_)
        ));
        assert!(!s.has_device(ID1).unwrap());
        assert!(s.relay_key(ID1).unwrap().is_none());
        assert_eq!(s.next_key_epoch(ID1).unwrap(), 5);
        // 상대가 이미 아는 해제라 보류는 만들지 않고, ACK 전용으로 30일 기억한다.
        assert!(s.pending_unpairs(13).unwrap().is_empty());
        assert!(matches!(
            s.classify_fp(&fp_bytes(), 13).unwrap(),
            FpClass::AckOnly(_)
        ));
        assert!(matches!(
            s.classify_fp(&fp_bytes(), 13 + MONTH + 1).unwrap(),
            FpClass::Unknown
        ));
        // 형식이 틀린 id는 오류.
        assert!(s.apply_peer_unpair(ID1, &msg("nope", 1), 14).is_err());
    }

    #[test]
    fn link_meta_is_stored_per_device_with_a_cap() {
        let d = tmp("meta");
        let s = open(&d);
        assert_eq!(s.link_meta(ID1), LinkMeta::default());
        s.set_link_meta(ID1, |m| {
            m.last_connected_ms = Some(9);
            m.app_version = Some("1.2".into());
        })
        .unwrap();
        let m = open(&d).link_meta(ID1);
        assert_eq!(
            (m.last_connected_ms, m.app_version.as_deref()),
            (Some(9), Some("1.2"))
        );
        for i in 0..80u8 {
            let id = format!("00000000-0000-4000-8000-0000000000{i:02x}");
            let _ = s.set_link_meta(&id, |m| m.last_connected_ms = Some(1));
        }
        assert!(s.read_link_meta().peers.len() <= 64);
    }

    /// 삭제만 실패하는 보안 저장소(시험).
    struct FailDelete {
        inner: DirSecrets,
        fail: std::sync::atomic::AtomicBool,
    }
    impl SecretBackend for FailDelete {
        fn get(&self, n: &str) -> Result<Option<String>, String> {
            self.inner.get(n)
        }
        fn set(&self, n: &str, v: &str) -> Result<(), String> {
            self.inner.set(n, v)
        }
        fn delete(&self, n: &str) -> Result<(), String> {
            if self.fail.load(std::sync::atomic::Ordering::SeqCst) && n.starts_with("relay-key") {
                return Err(ERR_SECRETS.into());
            }
            self.inner.delete(n)
        }
    }

    fn open_failing(dir: &Path) -> (AppStore, Arc<FailDelete>) {
        let b = Arc::new(FailDelete {
            inner: DirSecrets::new(dir.join("sec")).unwrap(),
            fail: std::sync::atomic::AtomicBool::new(false),
        });
        (AppStore::open(dir, b.clone()).unwrap(), b)
    }

    #[test]
    fn secret_delete_failure_does_not_block_unpair_and_is_retried_later() {
        use std::sync::atomic::Ordering::SeqCst;
        let d = tmp("faildel");
        let (s, b) = open_failing(&d);
        s.add_device(rec(ID1), &[1u8; 32]).unwrap();
        b.fail.store(true, SeqCst);
        // 보안 저장소 삭제가 실패해도 해제는 성공하고 보류가 만들어진다.
        let p = s.remove_device_with_unpair(ID1, 10).unwrap().unwrap();
        assert_eq!(p.device_id, ID1);
        assert!(!s.has_device(ID1).unwrap());
        assert_eq!(s.orphan_secret_count(), 1);
        // 나중에 저장소가 살아나면 정리 때 다시 지운다.
        b.fail.store(false, SeqCst);
        s.purge_expired(11).unwrap();
        assert_eq!(s.orphan_secret_count(), 0);
        assert_eq!(s.relay_key(ID1).unwrap(), None);
    }

    #[test]
    fn peer_unpair_with_failing_secret_delete_still_reports_removed() {
        use std::sync::atomic::Ordering::SeqCst;
        let d = tmp("faildel2");
        let (s, b) = open_failing(&d);
        s.add_device(rec(ID1), &[1u8; 32]).unwrap();
        b.fail.store(true, SeqCst);
        let msg = lb_core::message::Unpair {
            reason: None,
            unpair_id: random_uuid().unwrap(),
            key_epoch: 1,
        };
        assert!(matches!(
            s.apply_peer_unpair(ID1, &msg, 5).unwrap(),
            PeerUnpairOutcome::Removed(_)
        ));
        assert!(!s.has_device(ID1).unwrap());
        assert_eq!(s.orphan_secret_count(), 1);
    }

    #[test]
    fn pending_unpair_remembers_the_last_address() {
        let d = tmp("pendaddr");
        let s = open(&d);
        s.add_device(rec(ID1), &[1u8; 32]).unwrap();
        s.set_link_meta(ID1, |m| m.last_addr = Some("192.168.0.9:47810".into()))
            .unwrap();
        let p = s.remove_device_with_unpair(ID1, 7).unwrap().unwrap();
        assert_eq!(p.last_addr.as_deref(), Some("192.168.0.9:47810"));
        assert_eq!(
            open(&d).pending_unpairs(8).unwrap()[0].last_addr.as_deref(),
            Some("192.168.0.9:47810")
        );
    }

    #[test]
    fn repeated_old_unpair_does_not_rewrite_the_file() {
        use lb_core::message::Unpair;
        let d = tmp("norewrite");
        let s = open(&d);
        s.add_device(rec(ID1), &[1u8; 32]).unwrap();
        let uid = random_uuid().unwrap();
        let msg = Unpair {
            reason: None,
            unpair_id: uid,
            key_epoch: 1,
        };
        assert!(matches!(
            s.apply_peer_unpair(ID1, &msg, 10).unwrap(),
            PeerUnpairOutcome::Removed(_)
        ));
        let path = d.join("devices.json");
        let before = (
            std::fs::read(&path).unwrap(),
            std::fs::metadata(&path).unwrap().modified().unwrap(),
        );
        std::thread::sleep(std::time::Duration::from_millis(30));
        for t in 11..20 {
            assert!(matches!(
                s.apply_peer_unpair(ID1, &msg, t).unwrap(),
                PeerUnpairOutcome::Duplicate
            ));
        }
        let after = (
            std::fs::read(&path).unwrap(),
            std::fs::metadata(&path).unwrap().modified().unwrap(),
        );
        assert_eq!(before, after, "같은 UNPAIR 반복은 파일을 다시 쓰지 않는다");
    }

    #[test]
    fn request_ids_are_unique_across_threads_and_can_be_bumped() {
        let d = tmp("ridthr");
        let s = open(&d);
        let ids = Arc::new(s.request_ids().unwrap());
        let mut hs = Vec::new();
        for _ in 0..8 {
            let ids = ids.clone();
            hs.push(std::thread::spawn(move || {
                (0..400).map(|_| ids.next().unwrap()).collect::<Vec<_>>()
            }));
        }
        let mut all: Vec<u64> = hs.into_iter().flat_map(|h| h.join().unwrap()).collect();
        let n = all.len();
        all.sort_unstable();
        all.dedup();
        assert_eq!(all.len(), n, "발급 번호가 겹치면 안 된다");
        let cur = ids.peek();
        ids.bump_to(cur + 5_000_000).unwrap();
        assert!(ids.next().unwrap() >= cur + 5_000_000);
        // 내려가지는 않는다.
        ids.bump_to(1).unwrap();
        assert!(ids.next().unwrap() > cur + 5_000_000);
        // 재시작 뒤에도 되돌아가지 않는다.
        let top = ids.peek();
        assert!(s.request_ids().unwrap().next().unwrap() >= top);
    }
}
