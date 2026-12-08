use crate::cert::Identity;
use base64::{engine::general_purpose::STANDARD, Engine};

const SERVICE: &str = "LinkBridge";
const USER: &str = "desktop-identity-key-experiment";

/// 개인키를 OS 보안 저장소에 저장 시도. 성공/실패 문구만 반환(키는 반환·로그 금지).
/// 실기기(맥 키체인/Windows 자격 증명 관리자) 동작은 리눅스에서 검증 불가.
pub fn try_store(id: &Identity) -> Result<(), String> {
    let entry = keyring::Entry::new(SERVICE, USER).map_err(|e| e.to_string())?;
    entry
        .set_password(&STANDARD.encode(id.key_bytes()))
        .map_err(|e| e.to_string())
}

pub fn try_load(name: &str) -> Result<Identity, String> {
    let entry = keyring::Entry::new(SERVICE, USER).map_err(|e| e.to_string())?;
    let b64 = entry.get_password().map_err(|e| e.to_string())?;
    let der = STANDARD.decode(b64).map_err(|e| e.to_string())?;
    Identity::from_pkcs8(name, &der)
}
