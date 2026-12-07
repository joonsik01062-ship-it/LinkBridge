//! FILE_OFFER 검증(규격 5.7): 크기·청크 일관성, 파일명, 중계 한도.

use crate::error::ErrorCode;
use crate::filename;
use crate::frame::MAX_CHUNK_DATA;
use crate::message::{FileOffer, Route};
use crate::util::{hex_decode, uuid_to_bytes};
use sha2::{Digest, Sha256};

pub const MIN_CHUNK_SIZE: u64 = 64 * 1024;
pub const RELAY_MAX_CHUNK_SIZE: u64 = 512 * 1024;
pub const MAX_FILES: usize = 200;
pub const RELAY_MAX_TOTAL: u64 = 2_000_000_000;

/// 검증 통과 결과.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ValidatedOffer {
    pub transfer_id: [u8; 16],
    /// 파일별 최종 저장 이름(정리 + offer 내 충돌 해소). `files`와 같은 순서.
    pub saved_names: Vec<String>,
}

/// `ceil(size / chunk_size)`. `chunk_size == 0`이면 `None`.
pub fn expected_chunk_count(size: u64, chunk_size: u64) -> Option<u64> {
    if chunk_size == 0 {
        return None;
    }
    Some(size / chunk_size + u64::from(!size.is_multiple_of(chunk_size)))
}

/// `chunk_index`번째 청크의 기대 크기. 범위 밖이면 `None`.
pub fn expected_chunk_len(size: u64, chunk_size: u64, chunk_index: u64) -> Option<u64> {
    let count = expected_chunk_count(size, chunk_size)?;
    if chunk_index >= count {
        return None;
    }
    if chunk_index + 1 == count {
        Some(size - (count - 1) * chunk_size)
    } else {
        Some(chunk_size)
    }
}

/// 받은 청크의 위치·크기 검사(5.7 "청크 수신 규칙").
/// 범위 밖 -> `ChunkOutOfRange`(3009), 크기 불일치(마지막 청크 포함) -> `InconsistentOffer`(3011).
pub fn check_chunk(
    size: u64,
    chunk_size: u64,
    chunk_index: u32,
    data_len: usize,
) -> Result<(), ErrorCode> {
    match expected_chunk_len(size, chunk_size, u64::from(chunk_index)) {
        None => Err(ErrorCode::ChunkOutOfRange),
        Some(n) if n == data_len as u64 => Ok(()),
        Some(_) => Err(ErrorCode::InconsistentOffer),
    }
}

/// 받는 쪽이 FILE_ACCEPT 전에 수행하는 offer 검증(한 파일의 chunk_count는 4,194,304 이하).
/// `chunk_size_max`는 받는 쪽 DEVICE_INFO 값.
/// 검사 순서: 파일 수/청크 크기/파일별 일관성/합계(3011) -> 중계 2 GB(4003) -> 파일명(3008).
pub fn validate_offer(offer: &FileOffer, chunk_size_max: u32) -> Result<ValidatedOffer, ErrorCode> {
    let bad = ErrorCode::InconsistentOffer;
    let transfer_id = uuid_to_bytes(&offer.transfer_id).ok_or(ErrorCode::Malformed)?;
    if offer.files.is_empty() || offer.files.len() > MAX_FILES {
        return Err(bad);
    }
    let mut upper = u64::from(chunk_size_max).min(MAX_CHUNK_DATA as u64);
    if offer.route == Route::Relay {
        upper = upper.min(RELAY_MAX_CHUNK_SIZE);
    }
    if offer.chunk_size == 0 || offer.chunk_size < MIN_CHUNK_SIZE || offer.chunk_size > upper {
        return Err(bad);
    }
    let empty_hash: [u8; 32] = Sha256::digest([]).into();
    let mut sum: u64 = 0;
    for (i, f) in offer.files.iter().enumerate() {
        if f.file_index != i as u64 {
            return Err(bad);
        }
        let want = expected_chunk_count(f.size, offer.chunk_size).ok_or(bad)?;
        if f.chunk_count != want || want > u64::from(crate::bitmap::MAX_CHUNK_COUNT) {
            return Err(bad);
        }
        if let Some(h) = &f.sha256 {
            let b = hex_decode(h).filter(|b| b.len() == 32).ok_or(bad)?;
            if f.size == 0 && b != empty_hash {
                return Err(bad);
            }
        }
        sum = sum.checked_add(f.size).ok_or(bad)?;
    }
    if sum != offer.total_size {
        return Err(bad);
    }
    if offer.route == Route::Relay && offer.total_size > RELAY_MAX_TOTAL {
        return Err(ErrorCode::RelaySizeLimit);
    }
    let mut names = Vec::with_capacity(offer.files.len());
    for f in &offer.files {
        names.push(filename::sanitize_filename(&f.name)?);
    }
    Ok(ValidatedOffer {
        transfer_id,
        saved_names: filename::dedupe_names(&names),
    })
}
