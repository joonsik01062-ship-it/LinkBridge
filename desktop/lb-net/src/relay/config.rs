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

#[derive(Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(default)]
pub struct RelayConfig {
    /// 사용자 스위치("항상 직접만"이면 꺼짐). 로그인 설정을 마치면 켜진다.
    pub enabled: bool,
    pub email: String,
    /// Web API 키(공개 값이지만 저장소에 넣지 않고 사용자가 입력). 로그·상태에는 나가지 않는다.
    pub api_key: String,
    pub db_url: String,
}

/// Debug에는 API 키가 나가지 않는다.
impl std::fmt::Debug for RelayConfig {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("RelayConfig")
            .field("enabled", &self.enabled)
            .field("email", &self.email)
            .field("api_key", &"***")
            .field("db_url", &self.db_url)
            .finish()
    }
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

/// 붙여넣기 정리(규격 6.9.2, X4): 앞뒤 공백·따옴표·쉼표·줄바꿈을 지운다.
pub fn clean_api_key(k: &str) -> String {
    k.trim_matches(|c: char| {
        c.is_whitespace()
            || matches!(
                c,
                '"' | '\'' | ',' | '\u{201c}' | '\u{201d}' | '\u{2018}' | '\u{2019}'
            )
    })
    .to_string()
}

/// Web API 키 모양 검사: 정리한 뒤 `^AIza[0-9A-Za-z_-]{35}$`(39자)만 허용한다.
pub fn validate_api_key(k: &str) -> Result<(), &'static str> {
    let k = clean_api_key(k);
    if k.is_empty() {
        return Err("웹 API 키를 입력해 주세요");
    }
    if !k.starts_with("AIza") {
        return Err("웹 API 키는 AIza로 시작해요. 콘솔의 웹 API 키를 다시 복사해 주세요");
    }
    if k.chars().count() != 39 {
        return Err("웹 API 키는 39자예요. 일부만 복사됐거나 다른 글자가 섞였을 수 있어요");
    }
    if !k[4..]
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
    {
        return Err("웹 API 키에 쓸 수 없는 글자가 있어요(영문·숫자·-·_만 써요)");
    }
    Ok(())
}

/// 비밀번호: 글자 수(바이트 아님) 1~128, 제어 문자(줄바꿈 포함) 거부. 자동으로 지우지 않고 사유를 말한다.
pub fn validate_password(p: &str) -> Result<(), &'static str> {
    if p.is_empty() {
        return Err("비밀번호를 입력해 주세요");
    }
    if p.chars().any(|c| c == '\n' || c == '\r') {
        return Err("비밀번호에 줄바꿈이 들어 있어요. 붙여넣을 때 끝에 줄바꿈이 따라온 건 아닌지 확인해 주세요");
    }
    if p.chars().any(|c| c.is_control()) {
        return Err("비밀번호에 쓸 수 없는 제어 문자가 들어 있어요");
    }
    if p.chars().count() > 128 {
        return Err("비밀번호는 128자까지예요");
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
        self.load_opt().unwrap_or_default()
    }
    /// 파일이 없거나 읽을 수 없으면 `None`(요청 번호 카운터 소실 판단용).
    pub fn load_opt(&self) -> Option<PersistState> {
        std::fs::read(&self.path)
            .ok()
            .and_then(|b| serde_json::from_slice(&b).ok())
    }
    pub fn save(&self, s: &PersistState) -> Result<(), String> {
        let b = serde_json::to_vec(s).map_err(|_| ERR_STORE.to_string())?;
        write_atomic(&self.path, &b)
    }
}
