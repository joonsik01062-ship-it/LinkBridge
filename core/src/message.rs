//! 제어 메시지 구조체(규격 2장, 1단계 필요 분량). 모르는 필드는 무시하고,
//! uint64 필드는 십진 문자열로 읽고 쓴다(1.6).

use crate::error::ErrorCode;
use crate::frame::Flags;
use crate::frame::MsgType;
use crate::json::{self, opt_u64s, u64s};
use crate::pairing::is_p256_spki;
use crate::settings::{DeviceStatus, SettingsSync, SettingsSyncResult};
use base64::{engine::general_purpose::STANDARD, Engine};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::fmt;

fn is_none<T>(v: &Option<T>) -> bool {
    v.is_none()
}

/// 표준 Base64(패딩 있음)를 정확히 `n`바이트로 디코드.
pub fn b64_decode_exact(s: &str, n: usize) -> Result<Vec<u8>, ErrorCode> {
    let v = STANDARD.decode(s).map_err(|_| ErrorCode::Malformed)?;
    if v.len() == n {
        Ok(v)
    } else {
        Err(ErrorCode::Malformed)
    }
}

pub fn b64_encode(b: &[u8]) -> String {
    STANDARD.encode(b)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Platform {
    Android,
    Macos,
    Windows,
}

/// 앱 모드(2.2, 16장). **모르는 값은 `all_devices`로 취급**한다(표시용 필드이고 동작은 `features`로만
/// 판단). 그래서 역직렬화는 문자열이면 무엇이든 받아 `mac_only`만 `MacOnly`로 읽는다. 문자열이 아닌
/// 값(숫자·null 등)은 형식 오류(`Malformed`)다.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum AppMode {
    MacOnly,
    AllDevices,
}

impl<'de> Deserialize<'de> for AppMode {
    fn deserialize<D: serde::Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        let s = String::deserialize(d)?;
        Ok(if s == "mac_only" {
            AppMode::MacOnly
        } else {
            AppMode::AllDevices
        })
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Route {
    Direct,
    Relay,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Origin {
    Manual,
    PhotoSync,
    ClipboardFile,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum SaveConflict {
    Rename,
    Overwrite,
    Skip,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct Ping {
    pub nonce: String,
    #[serde(default, skip_serializing_if = "is_none")]
    pub ts: Option<u64>,
}

impl Ping {
    pub fn validate(&self) -> Result<(), ErrorCode> {
        if self.nonce.chars().count() > 16 {
            return Err(ErrorCode::Malformed);
        }
        Ok(())
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct Pong {
    pub nonce: String,
    /// 응답 프레임의 `in_reply_to`는 필수(2.1.1): 대상 PING의 request_id.
    #[serde(with = "u64s")]
    pub in_reply_to: u64,
    #[serde(default, skip_serializing_if = "is_none")]
    pub ts: Option<u64>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct DeviceInfo {
    pub device_id: String,
    pub name: String,
    pub platform: Platform,
    #[serde(default, skip_serializing_if = "is_none")]
    pub os_version: Option<String>,
    pub app_version: String,
    pub proto_min: u32,
    pub proto_max: u32,
    pub session_nonce: String,
    pub features: Vec<String>,
    pub max_parallel_transfers: u32,
    pub chunk_size_max: u32,
    pub relay_enabled: bool,
    pub mode: AppMode,
    #[serde(default, skip_serializing_if = "is_none")]
    pub ts: Option<u64>,
}

impl DeviceInfo {
    /// `sender_id`는 헤더의 발신 기기 ID. device_id와 달라도, `proto_min > proto_max`여도,
    /// `session_nonce`가 16바이트 Base64가 아니어도 거부한다.
    pub fn validate(&self, sender_id: &[u8; 16]) -> Result<(), ErrorCode> {
        match crate::util::uuid_to_bytes(&self.device_id) {
            Some(b) if &b == sender_id => {}
            _ => return Err(ErrorCode::Malformed),
        }
        if self.proto_min > self.proto_max {
            return Err(ErrorCode::VersionUnsupported);
        }
        b64_decode_exact(&self.session_nonce, 16)?;
        if self.chunk_size_max as usize > crate::frame::MAX_CHUNK_DATA {
            return Err(ErrorCode::Malformed);
        }
        Ok(())
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Default, Serialize, Deserialize)]
pub struct ErrorDetails {
    #[serde(default, skip_serializing_if = "is_none", with = "opt_u64s")]
    pub remaining_bytes: Option<u64>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub reset_at: Option<u64>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub scope: Option<String>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub retry_after_s: Option<u64>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ErrorMsg {
    pub code: u16,
    pub name: String,
    pub message: String,
    /// 어느 요청에 대한 오류인지. 없으면 0(`"0"`).
    #[serde(default, with = "u64s_default")]
    pub in_reply_to: u64,
    pub fatal: bool,
    #[serde(default, skip_serializing_if = "is_none")]
    pub details: Option<ErrorDetails>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub ts: Option<u64>,
}

mod u64s_default {
    use super::*;
    pub fn serialize<S: serde::Serializer>(v: &u64, s: S) -> Result<S::Ok, S::Error> {
        u64s::serialize(v, s)
    }
    pub fn deserialize<'de, D: serde::Deserializer<'de>>(d: D) -> Result<u64, D::Error> {
        Ok(opt_u64s::deserialize(d)?.unwrap_or(0))
    }
}

impl ErrorMsg {
    /// 코드로부터 표준 ERROR 메시지를 만든다. `message`에는 민감정보를 넣지 말 것.
    pub fn new(code: ErrorCode, in_reply_to: u64, message: &str) -> Self {
        ErrorMsg {
            code: code.code(),
            name: code.name().to_string(),
            message: message.to_string(),
            in_reply_to,
            fatal: code.is_fatal(),
            details: None,
            ts: None,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Default, Serialize, Deserialize)]
pub struct Bye {
    #[serde(default, skip_serializing_if = "is_none")]
    pub reason: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum KeyAlg {
    P256,
}

/// PAIR_REQUEST(새 기기 -> 기존 기기). nonce_a와 코드 증거는 PAIR_ACCEPT(커밋)를 받은 뒤
/// [`PairReveal`]로 보낸다(4.4 커밋-공개).
#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PairRequest {
    pub device_id: String,
    pub name: String,
    pub platform: Platform,
    pub public_key: String,
    pub key_alg: KeyAlg,
    #[serde(default, skip_serializing_if = "is_none")]
    pub relay_uid: Option<String>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub ts: Option<u64>,
}

impl fmt::Debug for PairRequest {
    // 공개키 값은 로그에 남기지 않는다(10.2).
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("PairRequest")
            .field("platform", &self.platform)
            .finish_non_exhaustive()
    }
}

/// SPKI DER를 Base64에서 디코드하고 P-256 모양(91바이트)인지 검사한다. 빈 값·다른 모양은
/// `Malformed`.
fn decode_spki(b64: &str) -> Result<Vec<u8>, ErrorCode> {
    let spki = STANDARD.decode(b64).map_err(|_| ErrorCode::Malformed)?;
    if is_p256_spki(&spki) {
        Ok(spki)
    } else {
        Err(ErrorCode::Malformed)
    }
}

impl PairRequest {
    /// 새 기기 공개키(SPKI DER). 빈 값이나 P-256 SPKI 모양이 아니면 `Malformed`.
    /// TLS 피어 인증서 키와 같은지는 [`crate::pairing::bind_pair_key`]로 따로 확인한다.
    pub fn decode_fields(&self) -> Result<Vec<u8>, ErrorCode> {
        decode_spki(&self.public_key)
    }
}

#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PairAccept {
    pub device_id: String,
    pub name: String,
    pub platform: Platform,
    pub public_key: String,
    pub key_alg: KeyAlg,
    /// `SHA-256(lp("LB-COMMIT-v1") || lp(nonce_b) || lp(spki_existing))`의 Base64(32바이트).
    pub commit_b: String,
    #[serde(default, skip_serializing_if = "is_none")]
    pub relay_uid: Option<String>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub ts: Option<u64>,
}

impl fmt::Debug for PairAccept {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("PairAccept")
            .field("platform", &self.platform)
            .finish_non_exhaustive()
    }
}

impl PairAccept {
    /// (기존 기기 SPKI DER, commit_b 32바이트).
    pub fn decode_fields(&self) -> Result<(Vec<u8>, [u8; 32]), ErrorCode> {
        let spki = decode_spki(&self.public_key)?;
        let commit = b64_decode_exact(&self.commit_b, 32)?;
        Ok((spki, commit.try_into().expect("32")))
    }
}

/// PAIR_REVEAL(양방향). 새 기기 -> 기존 기기는 `nonce_a` + `pair_code_proof`, 기존 기기 ->
/// 새 기기는 `nonce_b`만 담는다. 방향에 맞지 않는 필드가 있으면 `Malformed`.
#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PairReveal {
    #[serde(default, skip_serializing_if = "is_none")]
    pub nonce_a: Option<String>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub nonce_b: Option<String>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub pair_code_proof: Option<String>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub ts: Option<u64>,
}

impl fmt::Debug for PairReveal {
    // 증거 값은 로그에 남기지 않는다(10.2).
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("PairReveal").finish_non_exhaustive()
    }
}

impl PairReveal {
    /// 새 기기가 보내는 형태를 만든다.
    pub fn from_new_device(nonce_a: &[u8; 16], proof: &[u8; 32]) -> Self {
        PairReveal {
            nonce_a: Some(b64_encode(nonce_a)),
            nonce_b: None,
            pair_code_proof: Some(b64_encode(proof)),
            ts: None,
        }
    }

    /// 기존 기기가 보내는 형태를 만든다.
    pub fn from_existing_device(nonce_b: &[u8; 16]) -> Self {
        PairReveal {
            nonce_a: None,
            nonce_b: Some(b64_encode(nonce_b)),
            pair_code_proof: None,
            ts: None,
        }
    }

    /// 기존 기기가 새 기기에게서 받은 것: (nonce_a, proof). 필수 누락은 `MissingField`,
    /// 반대 방향 필드(`nonce_b`)가 있으면 `Malformed`.
    pub fn decode_from_new(&self) -> Result<([u8; 16], [u8; 32]), ErrorCode> {
        if self.nonce_b.is_some() {
            return Err(ErrorCode::Malformed);
        }
        let a = self.nonce_a.as_ref().ok_or(ErrorCode::MissingField)?;
        let p = self
            .pair_code_proof
            .as_ref()
            .ok_or(ErrorCode::MissingField)?;
        Ok((
            b64_decode_exact(a, 16)?.try_into().expect("16"),
            b64_decode_exact(p, 32)?.try_into().expect("32"),
        ))
    }

    /// 새 기기가 기존 기기에게서 받은 것: nonce_b.
    pub fn decode_from_existing(&self) -> Result<[u8; 16], ErrorCode> {
        if self.nonce_a.is_some() || self.pair_code_proof.is_some() {
            return Err(ErrorCode::Malformed);
        }
        let b = self.nonce_b.as_ref().ok_or(ErrorCode::MissingField)?;
        Ok(b64_decode_exact(b, 16)?.try_into().expect("16"))
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Default, Serialize, Deserialize)]
pub struct PairReject {
    #[serde(default, skip_serializing_if = "is_none")]
    pub reason: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PairConfirm {
    pub sas_ok: bool,
    /// 64바이트 r||s의 Base64. 거절(`sas_ok:false`)일 때는 비어 있어도 된다.
    #[serde(default)]
    pub signature: String,
}

impl PairConfirm {
    pub fn signature_bytes(&self) -> Result<[u8; 64], ErrorCode> {
        Ok(b64_decode_exact(&self.signature, 64)?
            .try_into()
            .expect("64"))
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct Unpair {
    #[serde(default, skip_serializing_if = "is_none")]
    pub reason: Option<String>,
    /// 중복 제거용 UUID(4.7). 같은 값이 다시 오면 ACK만 다시 보낸다.
    pub unpair_id: String,
    /// 해제하는 쪽이 쓰던 RELAY_KEY epoch(없었으면 0). 받는 쪽의 현재 epoch보다 작으면 오래된
    /// 해제로 무시한다(4.7).
    pub key_epoch: u32,
}

impl Unpair {
    /// `unpair_id`가 UUID 형식인지.
    pub fn validate(&self) -> Result<[u8; 16], ErrorCode> {
        crate::util::uuid_to_bytes(&self.unpair_id).ok_or(ErrorCode::Malformed)
    }
}

/// UNPAIR 응답(ACK, 응답 비트 + `in_reply_to` 필수).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct UnpairAck {
    pub unpair_id: String,
    pub ok: bool,
    #[serde(with = "u64s")]
    pub in_reply_to: u64,
}

#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct RelayKey {
    pub key_epoch: u32,
    pub relay_key: String,
}

impl fmt::Debug for RelayKey {
    // 키 값은 절대 출력하지 않는다.
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("RelayKey")
            .field("key_epoch", &self.key_epoch)
            .finish_non_exhaustive()
    }
}

impl RelayKey {
    pub fn key_bytes(&self) -> Result<[u8; 32], ErrorCode> {
        Ok(b64_decode_exact(&self.relay_key, 32)?
            .try_into()
            .expect("32"))
    }
}

/// RELAY_KEY 응답 프레임 본문.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct RelayKeyAck {
    pub ok: bool,
    #[serde(with = "u64s")]
    pub in_reply_to: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct FileEntry {
    pub file_index: u64,
    pub name: String,
    #[serde(with = "u64s")]
    pub size: u64,
    #[serde(default, skip_serializing_if = "is_none")]
    pub sha256: Option<String>,
    #[serde(default, skip_serializing_if = "is_none", with = "opt_u64s")]
    pub mtime: Option<u64>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub mime: Option<String>,
    pub chunk_count: u64,
    /// 폴더 전송(5.8)에서만: 폴더 안 상대 경로(`/` 구분, 루트 이름 제외). 마지막 구성요소는 `name`과
    /// 같아야 한다.
    #[serde(default, skip_serializing_if = "is_none")]
    pub rel_path: Option<String>,
}

/// 폴더 전송 `folder.skipped`(part=0, UI 안내용): 건너뛴 개수.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
pub struct FolderSkipped {
    #[serde(default)]
    pub symlinks: u64,
    #[serde(default)]
    pub special: u64,
    #[serde(default)]
    pub hidden: u64,
    #[serde(default)]
    pub unreadable: u64,
}

/// FILE_OFFER의 `folder` 객체(5.8). 폴더 1개는 파트(여러 FILE_OFFER)의 묶음이다.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct FolderInfo {
    pub folder_id: String,
    /// 최상위 폴더 이름(5.7 파일명 규칙으로 검증).
    pub root: String,
    pub part: u64,
    pub part_count: u64,
    /// 폴더 전체 파일 수.
    pub total_files: u64,
    /// 폴더 전체 바이트 합.
    #[serde(with = "u64s")]
    pub total_size: u64,
    #[serde(default, skip_serializing_if = "is_none")]
    pub skipped: Option<FolderSkipped>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct FileOffer {
    pub transfer_id: String,
    pub files: Vec<FileEntry>,
    #[serde(with = "u64s")]
    pub total_size: u64,
    pub chunk_size: u64,
    pub route: Route,
    pub origin: Origin,
    #[serde(default, skip_serializing_if = "is_none")]
    pub resume_token: Option<String>,
    /// 폴더 전송이면 있다(5.8). 있으면 일반 파일 전송으로 처리해서는 안 된다
    /// ([`crate::offer::validate_offer`]가 폴더 규칙으로 검증한다).
    #[serde(default, skip_serializing_if = "is_none")]
    pub folder: Option<FolderInfo>,
    /// 빈 폴더의 상대 경로 목록(5.8). `folder`가 있을 때만 의미가 있다.
    #[serde(default, skip_serializing_if = "is_none")]
    pub dirs: Option<Vec<String>>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub ts: Option<u64>,
}

/// 파일별 이미 가진 청크 닫힌 구간 `[시작, 끝]`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct HaveEntry {
    pub file_index: u32,
    pub ranges: Vec<[u32; 2]>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct HaveBitmapEntry {
    pub file_index: u32,
    /// Base64 비트맵(비트 순서는 `bitmap` 모듈 참고).
    pub bitmap: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct FileAccept {
    pub transfer_id: String,
    pub accept: bool,
    #[serde(default)]
    pub have: Vec<HaveEntry>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub have_bitmap: Vec<HaveBitmapEntry>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub save_conflict: Option<SaveConflict>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub reason: Option<String>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub error_code: Option<u16>,
    /// 폴더 전송 수락 때(5.8): 받는 쪽이 정한 최종 루트 폴더 이름. **표시용**이며 파일 시스템 경로로
    /// 쓰기 전에 5.7 규칙으로 다시 검증한다.
    #[serde(default, skip_serializing_if = "is_none")]
    pub saved_root: Option<String>,
}

impl FileAccept {
    /// `have`/`have_bitmap` 한도 검사(5.6): 구간 합계 <= 2,000, 구간 start <= end, 같은
    /// file_index 중복 금지. 어기면 `Malformed`.
    pub fn validate(&self) -> Result<(), ErrorCode> {
        validate_have(&self.have, &self.have_bitmap)
    }
}

/// 재개 `have`/`have_bitmap`의 메시지 단위 검사(5.6). chunk_count를 모르는 단계의 검사이며
/// 구간이 chunk_count 안인지·길이 합계는 [`crate::bitmap::ChunkBitmap::from_ranges`]가 본다.
pub fn validate_have(have: &[HaveEntry], bitmaps: &[HaveBitmapEntry]) -> Result<(), ErrorCode> {
    let mut total: usize = 0;
    let mut seen = std::collections::HashSet::new();
    for h in have {
        if !seen.insert(h.file_index) {
            return Err(ErrorCode::Malformed);
        }
        total = total.saturating_add(h.ranges.len());
        if total > crate::bitmap::MAX_RANGES_ON_WIRE {
            return Err(ErrorCode::Malformed);
        }
        if h.ranges.iter().any(|[s, e]| s > e) {
            return Err(ErrorCode::Malformed);
        }
    }
    for b in bitmaps {
        if !seen.insert(b.file_index) {
            return Err(ErrorCode::Malformed);
        }
    }
    Ok(())
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ChunkAck {
    pub transfer_id: String,
    pub file_index: u32,
    pub ok: bool,
    /// 0번부터 연속으로 받은 마지막 chunk_index. 하나도 없으면 -1.
    pub ack_through: i64,
    #[serde(default, skip_serializing_if = "is_none")]
    pub chunk_index: Option<u32>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub direct_window: Option<u32>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub relay_window: Option<u32>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct FileEnd {
    pub transfer_id: String,
    pub file_index: u32,
    pub sha256: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TransferComplete {
    pub transfer_id: String,
    pub file_index: u32,
    #[serde(default, skip_serializing_if = "is_none")]
    pub sha256: Option<String>,
    pub ok: bool,
    #[serde(default, skip_serializing_if = "is_none", with = "opt_u64s")]
    pub saved_size: Option<u64>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub saved_name: Option<String>,
    #[serde(default)]
    pub duplicate: bool,
    #[serde(default)]
    pub all_done: bool,
    /// 폴더 전송에서 자동 이름 변경이 일어난 경우(5.8): 루트 기준 최종 상대 경로. **표시용**.
    #[serde(default, skip_serializing_if = "is_none")]
    pub saved_path: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum CancelBy {
    Sender,
    Receiver,
    User,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TransferCancel {
    pub transfer_id: String,
    pub by: CancelBy,
    #[serde(default, skip_serializing_if = "is_none")]
    pub reason: Option<String>,
    #[serde(default)]
    pub delete_partial: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TransferPause {
    pub transfer_id: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TransferResume {
    pub transfer_id: String,
    #[serde(default, skip_serializing_if = "is_none")]
    pub have: Option<Vec<HaveEntry>>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub have_bitmap: Option<Vec<HaveBitmapEntry>>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub resume_token: Option<String>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub request_have: Option<bool>,
}

impl TransferResume {
    /// `have`/`have_bitmap` 한도 검사(5.6). 어기면 `Malformed`.
    pub fn validate(&self) -> Result<(), ErrorCode> {
        validate_have(
            self.have.as_deref().unwrap_or(&[]),
            self.have_bitmap.as_deref().unwrap_or(&[]),
        )
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TransferStatus {
    pub transfer_id: String,
    #[serde(with = "u64s")]
    pub bytes_done: u64,
    #[serde(with = "u64s")]
    pub bytes_total: u64,
    #[serde(with = "u64s")]
    pub speed_bps: u64,
    #[serde(default)]
    pub eta_s: Option<u64>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub file_index: Option<u32>,
}

/// 디코드된 제어 메시지. 1단계에서 모델링하지 않은 유형은 `Other`에 원본 JSON을 담는다.
#[derive(Debug, Clone, PartialEq)]
pub enum Message {
    Ping(Ping),
    Pong(Pong),
    DeviceInfo(DeviceInfo),
    Error(ErrorMsg),
    Bye(Bye),
    PairRequest(PairRequest),
    PairAccept(PairAccept),
    PairReject(PairReject),
    PairReveal(PairReveal),
    PairConfirm(PairConfirm),
    Unpair(Unpair),
    UnpairAck(UnpairAck),
    RelayKey(RelayKey),
    RelayKeyAck(RelayKeyAck),
    FileOffer(FileOffer),
    FileAccept(FileAccept),
    ChunkAck(ChunkAck),
    FileEnd(FileEnd),
    TransferComplete(TransferComplete),
    TransferCancel(TransferCancel),
    TransferPause(TransferPause),
    TransferResume(TransferResume),
    TransferStatus(TransferStatus),
    SettingsSync(SettingsSync),
    SettingsSyncResult(SettingsSyncResult),
    DeviceStatus(DeviceStatus),
    Other(MsgType, Value),
}

impl Message {
    /// 제어 프레임 본문을 유형에 맞게 디코드한다(요청 형태). 데이터 채널 유형은 `Malformed`.
    pub fn decode(t: MsgType, payload: &[u8]) -> Result<Message, ErrorCode> {
        Self::decode_frame(t, Flags::control(), payload)
    }

    /// 헤더 flags까지 보고 디코드한다. 응답 비트가 켜진 UNPAIR/RELAY_KEY는 ACK 형식
    /// (`UnpairAck`/`RelayKeyAck`, `in_reply_to` 필수)으로 읽는다(2.1.1).
    pub fn decode_frame(t: MsgType, flags: Flags, payload: &[u8]) -> Result<Message, ErrorCode> {
        use MsgType as T;
        if flags.is_response() {
            match t {
                T::Unpair => return Ok(Message::UnpairAck(json::decode(payload)?)),
                T::RelayKey => return Ok(Message::RelayKeyAck(json::decode(payload)?)),
                _ => {}
            }
        }
        Ok(match t {
            T::Ping => Message::Ping(json::decode(payload)?),
            T::Pong => Message::Pong(json::decode(payload)?),
            T::DeviceInfo => Message::DeviceInfo(json::decode(payload)?),
            T::Error => Message::Error(json::decode(payload)?),
            T::Bye => Message::Bye(json::decode(payload)?),
            T::PairRequest => Message::PairRequest(json::decode(payload)?),
            T::PairAccept => Message::PairAccept(json::decode(payload)?),
            T::PairReject => Message::PairReject(json::decode(payload)?),
            T::PairReveal => Message::PairReveal(json::decode(payload)?),
            T::PairConfirm => Message::PairConfirm(json::decode(payload)?),
            T::Unpair => Message::Unpair(json::decode(payload)?),
            T::RelayKey => Message::RelayKey(json::decode(payload)?),
            T::FileOffer => Message::FileOffer(json::decode(payload)?),
            T::FileAccept => {
                let m: FileAccept = json::decode(payload)?;
                m.validate()?;
                Message::FileAccept(m)
            }
            T::ChunkAck => Message::ChunkAck(json::decode(payload)?),
            T::FileEnd => Message::FileEnd(json::decode(payload)?),
            T::TransferComplete => Message::TransferComplete(json::decode(payload)?),
            T::TransferCancel => Message::TransferCancel(json::decode(payload)?),
            T::TransferPause => Message::TransferPause(json::decode(payload)?),
            T::TransferResume => {
                let m: TransferResume = json::decode(payload)?;
                m.validate()?;
                Message::TransferResume(m)
            }
            T::TransferStatus => Message::TransferStatus(json::decode(payload)?),
            T::SettingsSync => {
                let m: SettingsSync = json::decode(payload)?;
                m.validate()?;
                Message::SettingsSync(m)
            }
            T::SettingsSyncResult => {
                let m: SettingsSyncResult = json::decode(payload)?;
                m.validate()?;
                Message::SettingsSyncResult(m)
            }
            T::DeviceStatus => {
                Message::DeviceStatus(DeviceStatus::from_value(&json::parse_object(payload)?)?)
            }
            T::FileData | T::ScreenData | T::ScreenPart | T::AudioData => {
                return Err(ErrorCode::Malformed)
            }
            other => Message::Other(other, json::parse_object(payload)?),
        })
    }

    /// 본문(JSON 바이트)으로 직렬화.
    pub fn encode(&self) -> Result<Vec<u8>, ErrorCode> {
        let r = match self {
            Message::Ping(m) => serde_json::to_vec(m),
            Message::Pong(m) => serde_json::to_vec(m),
            Message::DeviceInfo(m) => serde_json::to_vec(m),
            Message::Error(m) => serde_json::to_vec(m),
            Message::Bye(m) => serde_json::to_vec(m),
            Message::PairRequest(m) => serde_json::to_vec(m),
            Message::PairAccept(m) => serde_json::to_vec(m),
            Message::PairReject(m) => serde_json::to_vec(m),
            Message::PairReveal(m) => serde_json::to_vec(m),
            Message::PairConfirm(m) => serde_json::to_vec(m),
            Message::Unpair(m) => serde_json::to_vec(m),
            Message::UnpairAck(m) => serde_json::to_vec(m),
            Message::RelayKey(m) => serde_json::to_vec(m),
            Message::RelayKeyAck(m) => serde_json::to_vec(m),
            Message::FileOffer(m) => serde_json::to_vec(m),
            Message::FileAccept(m) => serde_json::to_vec(m),
            Message::ChunkAck(m) => serde_json::to_vec(m),
            Message::FileEnd(m) => serde_json::to_vec(m),
            Message::TransferComplete(m) => serde_json::to_vec(m),
            Message::TransferCancel(m) => serde_json::to_vec(m),
            Message::TransferPause(m) => serde_json::to_vec(m),
            Message::TransferResume(m) => serde_json::to_vec(m),
            Message::TransferStatus(m) => serde_json::to_vec(m),
            Message::SettingsSync(m) => serde_json::to_vec(m),
            Message::SettingsSyncResult(m) => serde_json::to_vec(m),
            Message::DeviceStatus(m) => serde_json::to_vec(m),
            Message::Other(_, v) => serde_json::to_vec(v),
        };
        r.map_err(|_| ErrorCode::Internal)
    }
}
