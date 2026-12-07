//! 중계 종단 암호화(규격 4.8, 6.7): 방향별 키 파생(HKDF-SHA-256), nonce·AAD 조립,
//! AES-256-GCM 봉인/개봉, RELAY_KEY 수락 규칙, 재전송 판정.
//!
//! 난수는 이 크레이트가 만들지 않는다. 제어 프레임의 12바이트 nonce와 청크 시도별 `salt`(16바이트)는
//! 호출 측이 CSPRNG로 만들어 넘긴다.

use crate::error::ErrorCode;
use crate::message::RelayKey;
use aes_gcm::aead::{Aead, KeyInit, Payload};
use aes_gcm::{Aes256Gcm, Nonce};
use hkdf::Hkdf;
use sha2::{Digest, Sha256};

pub const INFO_CTL: &[u8] = b"lb-relay/1 ctl";
pub const INFO_CHUNK: &[u8] = b"lb-relay/1 chunk";

/// `K_ctl(a->b) = HKDF-SHA-256(IKM=master, salt 없음, info="lb-relay/1 ctl" || id_a || id_b, 32바이트)`.
pub fn derive_ctl_key(master: &[u8; 32], id_a: &[u8; 16], id_b: &[u8; 16]) -> [u8; 32] {
    let mut info = Vec::with_capacity(INFO_CTL.len() + 32);
    info.extend_from_slice(INFO_CTL);
    info.extend_from_slice(id_a);
    info.extend_from_slice(id_b);
    expand(master, &info)
}

/// `K_chunk(a->b, transfer_id, salt)` = HKDF(master, info="lb-relay/1 chunk" || id_a || id_b ||
/// transfer_id || salt). `salt`는 전송 **시도**마다 새로 뽑는 16바이트 난수다.
pub fn derive_chunk_key(
    master: &[u8; 32],
    id_a: &[u8; 16],
    id_b: &[u8; 16],
    transfer_id: &[u8; 16],
    salt: &[u8; 16],
) -> [u8; 32] {
    let mut info = Vec::with_capacity(INFO_CHUNK.len() + 64);
    info.extend_from_slice(INFO_CHUNK);
    info.extend_from_slice(id_a);
    info.extend_from_slice(id_b);
    info.extend_from_slice(transfer_id);
    info.extend_from_slice(salt);
    expand(master, &info)
}

fn expand(master: &[u8; 32], info: &[u8]) -> [u8; 32] {
    let hk = Hkdf::<Sha256>::new(None, master);
    let mut okm = [0u8; 32];
    hk.expand(info, &mut okm)
        .expect("32 bytes is a valid HKDF output length");
    okm
}

/// 청크 nonce: `file_index(4 BE) || chunk_index(4 BE) || 0x00000000`.
pub fn chunk_nonce(file_index: u32, chunk_index: u32) -> [u8; 12] {
    let mut n = [0u8; 12];
    n[0..4].copy_from_slice(&file_index.to_be_bytes());
    n[4..8].copy_from_slice(&chunk_index.to_be_bytes());
    n
}

/// 제어 프레임 AAD: `sender_id || receiver_id || exp(8 BE) || ke(4 BE)`.
pub fn ctl_aad(sender: &[u8; 16], receiver: &[u8; 16], exp_ms: u64, key_epoch: u32) -> Vec<u8> {
    let mut v = Vec::with_capacity(44);
    v.extend_from_slice(sender);
    v.extend_from_slice(receiver);
    v.extend_from_slice(&exp_ms.to_be_bytes());
    v.extend_from_slice(&key_epoch.to_be_bytes());
    v
}

/// 청크 AAD: `transfer_id || file_index(4 BE) || chunk_index(4 BE) || sender_id`.
pub fn chunk_aad(
    transfer_id: &[u8; 16],
    file_index: u32,
    chunk_index: u32,
    sender: &[u8; 16],
) -> Vec<u8> {
    let mut v = Vec::with_capacity(40);
    v.extend_from_slice(transfer_id);
    v.extend_from_slice(&file_index.to_be_bytes());
    v.extend_from_slice(&chunk_index.to_be_bytes());
    v.extend_from_slice(sender);
    v
}

/// AES-256-GCM 봉인. 결과 = 암호문 || 16바이트 태그. 같은 (키, nonce)로 두 번 부르지 말 것.
pub fn seal(key: &[u8; 32], nonce: &[u8; 12], aad: &[u8], plaintext: &[u8]) -> Vec<u8> {
    let c = Aes256Gcm::new_from_slice(key).expect("32-byte key");
    c.encrypt(
        Nonce::from_slice(nonce),
        Payload {
            msg: plaintext,
            aad,
        },
    )
    .expect("AES-GCM encryption of in-memory data cannot fail")
}

/// AES-256-GCM 개봉. 태그·AAD·키·nonce 불일치는 `Integrity`(3003).
pub fn open(
    key: &[u8; 32],
    nonce: &[u8; 12],
    aad: &[u8],
    sealed: &[u8],
) -> Result<Vec<u8>, ErrorCode> {
    let c = Aes256Gcm::new_from_slice(key).expect("32-byte key");
    c.decrypt(Nonce::from_slice(nonce), Payload { msg: sealed, aad })
        .map_err(|_| ErrorCode::Integrity)
}

/// 이미 저장한 청크와 같은 번호의 청크가 다시 왔을 때(6.7): 평문 SHA-256이 같으면
/// `Ok(true)`(중복, 버린다), 다르면 `Integrity`(3003, 전송 취소).
pub fn check_resent_chunk(
    stored_sha256: &[u8; 32],
    new_plaintext: &[u8],
) -> Result<bool, ErrorCode> {
    let h: [u8; 32] = Sha256::digest(new_plaintext).into();
    if &h == stored_sha256 {
        Ok(true)
    } else {
        Err(ErrorCode::Integrity)
    }
}

/// 중계 재전송 판정(6.7): `(ke, request_id)`를 사전식으로 비교해 마지막 처리값보다 **큰 것만**
/// 처리한다. `last`가 없으면(처음) 처리한다.
pub fn relay_is_fresh(last: Option<(u32, u64)>, ke: u32, request_id: u64) -> bool {
    match last {
        None => true,
        Some(l) => (ke, request_id) > l,
    }
}

/// RELAY_KEY 수락 결과.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RelayKeyAction {
    /// 새 키(또는 더 큰 epoch)로 저장하고 `ok:true`로 응답.
    Install,
    /// 같은 epoch에 같은 키(재전송): 저장은 그대로, `ok:true`로 다시 응답만.
    Duplicate,
}

/// 받은 RELAY_KEY를 어떻게 할지 정한다(4.8).
/// * 보낸 쪽이 기존 기기(페어링 모드를 켠 쪽)가 아니면 `AuthFailed`.
/// * `key_epoch == 0`이면 `Malformed`.
/// * 저장된 epoch보다 작으면 `AuthFailed`(롤백), 같은 epoch에 다른 키여도 `AuthFailed`(기존 키 유지).
/// * 같은 epoch·같은 키는 `Duplicate`, 더 큰 epoch는 `Install`.
pub fn accept_relay_key(
    current: Option<(u32, &[u8; 32])>,
    msg: &RelayKey,
    sender_is_existing_device: bool,
) -> Result<RelayKeyAction, ErrorCode> {
    if !sender_is_existing_device {
        return Err(ErrorCode::AuthFailed);
    }
    if msg.key_epoch == 0 {
        return Err(ErrorCode::Malformed);
    }
    let key = msg.key_bytes()?;
    match current {
        None => Ok(RelayKeyAction::Install),
        Some((e, _)) if msg.key_epoch < e => Err(ErrorCode::AuthFailed),
        Some((e, k)) if msg.key_epoch == e => {
            if *k == key {
                Ok(RelayKeyAction::Duplicate)
            } else {
                Err(ErrorCode::AuthFailed)
            }
        }
        Some(_) => Ok(RelayKeyAction::Install),
    }
}
