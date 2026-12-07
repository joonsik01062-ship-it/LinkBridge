//! 제어 메시지 구조체(규격 2장, 1단계 필요 분량). 모르는 필드는 무시하고,
//! uint64 필드는 십진 문자열로 읽고 쓴다(1.6).

use crate::error::ErrorCode;
use crate::frame::MsgType;
use crate::json::{self, opt_u64s, u64s};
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

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum AppMode {
    MacOnly,
    AllDevices,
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
    #[serde(default, skip_serializing_if = "is_none", with = "opt_u64s")]
    pub in_reply_to: Option<u64>,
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

#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PairRequest {
    pub device_id: String,
    pub name: String,
    pub platform: Platform,
    pub public_key: String,
    pub key_alg: KeyAlg,
    pub pair_code_proof: String,
    pub nonce_a: String,
    #[serde(default, skip_serializing_if = "is_none")]
    pub relay_uid: Option<String>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub ts: Option<u64>,
}

impl fmt::Debug for PairRequest {
    // 증거·공개키 값은 로그에 남기지 않는다(10.2).
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("PairRequest")
            .field("platform", &self.platform)
            .finish_non_exhaustive()
    }
}

/// PAIR_REQUEST 디코드 결과: (SPKI DER, nonce_a, pair_code_proof).
pub type PairRequestFields = (Vec<u8>, [u8; 16], [u8; 32]);

impl PairRequest {
    /// (SPKI DER, nonce_a 16바이트, proof 32바이트)로 디코드하며 형식을 검사한다.
    pub fn decode_fields(&self) -> Result<PairRequestFields, ErrorCode> {
        let spki = STANDARD
            .decode(&self.public_key)
            .map_err(|_| ErrorCode::Malformed)?;
        let nonce = b64_decode_exact(&self.nonce_a, 16)?;
        let proof = b64_decode_exact(&self.pair_code_proof, 32)?;
        Ok((
            spki,
            nonce.try_into().expect("16"),
            proof.try_into().expect("32"),
        ))
    }
}

#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PairAccept {
    pub device_id: String,
    pub name: String,
    pub platform: Platform,
    pub public_key: String,
    pub key_alg: KeyAlg,
    pub nonce_b: String,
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
    pub fn decode_fields(&self) -> Result<(Vec<u8>, [u8; 16]), ErrorCode> {
        let spki = STANDARD
            .decode(&self.public_key)
            .map_err(|_| ErrorCode::Malformed)?;
        let nonce = b64_decode_exact(&self.nonce_b, 16)?;
        Ok((spki, nonce.try_into().expect("16")))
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
    pub unpair_id: String,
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
    #[serde(default, skip_serializing_if = "is_none", with = "opt_u64s")]
    pub in_reply_to: Option<u64>,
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
    #[serde(default, skip_serializing_if = "is_none")]
    pub save_conflict: Option<SaveConflict>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub reason: Option<String>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub error_code: Option<u16>,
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
    PairConfirm(PairConfirm),
    Unpair(Unpair),
    RelayKey(RelayKey),
    FileOffer(FileOffer),
    FileAccept(FileAccept),
    ChunkAck(ChunkAck),
    FileEnd(FileEnd),
    TransferComplete(TransferComplete),
    TransferCancel(TransferCancel),
    TransferPause(TransferPause),
    TransferResume(TransferResume),
    TransferStatus(TransferStatus),
    Other(MsgType, Value),
}

impl Message {
    /// 제어 프레임 본문을 유형에 맞게 디코드한다. 데이터 채널 유형은 `Malformed`.
    pub fn decode(t: MsgType, payload: &[u8]) -> Result<Message, ErrorCode> {
        use MsgType as T;
        Ok(match t {
            T::Ping => Message::Ping(json::decode(payload)?),
            T::Pong => Message::Pong(json::decode(payload)?),
            T::DeviceInfo => Message::DeviceInfo(json::decode(payload)?),
            T::Error => Message::Error(json::decode(payload)?),
            T::Bye => Message::Bye(json::decode(payload)?),
            T::PairRequest => Message::PairRequest(json::decode(payload)?),
            T::PairAccept => Message::PairAccept(json::decode(payload)?),
            T::PairReject => Message::PairReject(json::decode(payload)?),
            T::PairConfirm => Message::PairConfirm(json::decode(payload)?),
            T::Unpair => Message::Unpair(json::decode(payload)?),
            T::RelayKey => Message::RelayKey(json::decode(payload)?),
            T::FileOffer => Message::FileOffer(json::decode(payload)?),
            T::FileAccept => Message::FileAccept(json::decode(payload)?),
            T::ChunkAck => Message::ChunkAck(json::decode(payload)?),
            T::FileEnd => Message::FileEnd(json::decode(payload)?),
            T::TransferComplete => Message::TransferComplete(json::decode(payload)?),
            T::TransferCancel => Message::TransferCancel(json::decode(payload)?),
            T::TransferPause => Message::TransferPause(json::decode(payload)?),
            T::TransferResume => Message::TransferResume(json::decode(payload)?),
            T::TransferStatus => Message::TransferStatus(json::decode(payload)?),
            T::FileData | T::ScreenData => return Err(ErrorCode::Malformed),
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
            Message::PairConfirm(m) => serde_json::to_vec(m),
            Message::Unpair(m) => serde_json::to_vec(m),
            Message::RelayKey(m) => serde_json::to_vec(m),
            Message::FileOffer(m) => serde_json::to_vec(m),
            Message::FileAccept(m) => serde_json::to_vec(m),
            Message::ChunkAck(m) => serde_json::to_vec(m),
            Message::FileEnd(m) => serde_json::to_vec(m),
            Message::TransferComplete(m) => serde_json::to_vec(m),
            Message::TransferCancel(m) => serde_json::to_vec(m),
            Message::TransferPause(m) => serde_json::to_vec(m),
            Message::TransferResume(m) => serde_json::to_vec(m),
            Message::TransferStatus(m) => serde_json::to_vec(m),
            Message::Other(_, v) => serde_json::to_vec(v),
        };
        r.map_err(|_| ErrorCode::Internal)
    }
}
