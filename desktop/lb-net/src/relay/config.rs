//! 중계 설정(비밀 아님: 이메일·Web API 키·스위치)과 영속 상태(재전송 하한·사용량·요청 번호).
//! 비밀번호는 여기에 두지 않는다(보안 저장소, `engine`이 다룬다).

use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::path::{Path, PathBuf};

pub const DEFAULT_DB_URL: &str =
    "https://linkbridge-233ce-default-rtdb.asia-southeast1.firebasedatabase.app";
pub const PASSWORD_SECRET: &str = "firebase-relay-password";

const ERR_STORE: &str =
    "중계 설정 파일을 읽거나 쓰지 못했어요. 폴더 권한과 남은 저장 공간을 확인해 주세요.";

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(default)]
pub struct RelayConfig {
    /// 사용자 스위치("항상 직접만"이면 꺼짐). 로그인 설정을 마치면 켜진다.
    pub enabled: bool,
    pub email: String,
    /// Web API 키(공개 값이지만 저장소에 넣지 않고 사용자가 입력). 로그·상태에는 나가지 않는다.
    pub api_key: String,
    pub db_url: String,
}

impl Default for RelayConfig {
    fn default() -> Self {
        RelayConfig {
            enabled: true,
            email: String::new(),
            api_key: String::new(),
            db_url: DEFAULT_DB_URL.into(),
        }
    }
}

impl RelayConfig {
    pub fn has_login_fields(&self) -> bool {
        !self.email.is_empty() && !self.api_key.is_empty()
    }
}

/// 이메일 모양 검사(쉬운 말 오류).
pub fn validate_email(e: &str) -> Result<(), &'static str> {
    let e = e.trim();
    if e.is_empty() {
        return Err("이메일을 입력해 주세요");
    }
    if e.len() > 254 || e.chars().any(|c| c.is_whitespace() || c.is_control()) {
        return Err("이메일 모양이 올바르지 않아요");
    }
    match e.split_once('@') {
        Some((a, b))
            if !a.is_empty() && b.contains('.') && !b.starts_with('.') && !b.ends_with('.') =>
        {
            Ok(())
        }
        _ => Err("이메일 모양이 올바르지 않아요"),
    }
}

/// Web API 키 모양 검사: 영문·숫자·`-`·`_` 20~80자(보통 `AIza...` 39자).
pub fn validate_api_key(k: &str) -> Result<(), &'static str> {
    let k = k.trim();
    if k.is_empty() {
        return Err("웹 API 키를 입력해 주세요");
    }
    if !(20..=80).contains(&k.len())
        || !k
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
    {
        return Err("웹 API 키 모양이 올바르지 않아요(영문·숫자 39자쯤, AIza로 시작해요)");
    }
    Ok(())
}

pub fn validate_password(p: &str) -> Result<(), &'static str> {
    if p.is_empty() {
        return Err("비밀번호를 입력해 주세요");
    }
    if p.len() > 256 || p.chars().any(|c| c.is_control()) {
        return Err("비밀번호에 쓸 수 없는 글자가 있어요");
    }
    Ok(())
}

/// DB 주소 모양 검사(제품은 https만; 시험·모의 서버는 loopback http).
pub fn validate_db_url(u: &str) -> bool {
    if u.starts_with("https://") && u.len() > 12 && !u.contains(char::is_whitespace) {
        return true;
    }
    #[cfg(any(test, feature = "relay-mock"))]
    if u.starts_with("http://127.0.0.1") {
        return true;
    }
    false
}

pub(crate) fn write_atomic(path: &Path, bytes: &[u8]) -> Result<(), String> {
    let tmp = path.with_extension("json.tmp");
    std::fs::write(&tmp, bytes).map_err(|_| ERR_STORE.to_string())?;
    std::fs::rename(&tmp, path).map_err(|_| ERR_STORE.to_string())
}

pub fn load_config(dir: &Path) -> RelayConfig {
    std::fs::read(dir.join("relay.json"))
        .ok()
        .and_then(|b| serde_json::from_slice(&b).ok())
        .unwrap_or_default()
}

pub fn save_config(dir: &Path, c: &RelayConfig) -> Result<(), String> {
    let b = serde_json::to_vec_pretty(c).map_err(|_| ERR_STORE.to_string())?;
    write_atomic(&dir.join("relay.json"), &b)
}

/// 소형 사용량의 저장 형태.
#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(default)]
pub struct UsagePersist {
    pub month: String,
    pub db_count: u64,
    pub db_bytes: u64,
    pub pend_count: u64,
    pub pend_bytes: u64,
}

/// 영속 상태: 보낸 기기별 마지막 처리 `(ke, request_id)`, 사용량, 내 request_id 예약 상한.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(default)]
pub struct PersistState {
    pub last: BTreeMap<String, (u32, u64)>,
    pub usage: UsagePersist,
    /// 이 값 미만의 request_id만 발급한다(재시작하면 이 값부터).
    pub rid_reserved: u64,
}

pub struct StateFile {
    path: PathBuf,
}

impl StateFile {
    pub fn new(dir: &Path) -> Self {
        StateFile {
            path: dir.join("relay_state.json"),
        }
    }
    pub fn load(&self) -> PersistState {
        std::fs::read(&self.path)
            .ok()
            .and_then(|b| serde_json::from_slice(&b).ok())
            .unwrap_or_default()
    }
    pub fn save(&self, s: &PersistState) -> Result<(), String> {
        let b = serde_json::to_vec(s).map_err(|_| ERR_STORE.to_string())?;
        write_atomic(&self.path, &b)
    }
}
