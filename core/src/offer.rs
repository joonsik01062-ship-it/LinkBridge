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
    /// 파일별 최종 저장 이름(정리 + offer 내 충돌 해소). `files`와 같은 순서. 폴더 전송이면 최종
    /// 상대 경로의 마지막 구성요소.
    pub saved_names: Vec<String>,
    /// 폴더 전송(5.8)의 검증 결과. 일반 offer이면 `None`.
    pub folder: Option<ValidatedFolderPart>,
}

/// 폴더 파트 하나의 검증 결과(5.8). 경로는 모두 `/` 구분, 정규화·치환·`(2)` 접미가 끝난 값이다.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ValidatedFolderPart {
    pub folder_id: [u8; 16],
    /// 5.7 규칙으로 정리한 루트 이름. 같은 이름의 폴더가 이미 있을 때 `root (2)`로 바꾸는 것은
    /// 파일 시스템을 보는 호출 측 몫이다(`FILE_ACCEPT.saved_root`).
    pub root: String,
    pub part: u64,
    pub part_count: u64,
    /// `files`와 같은 순서의 루트 기준 최종 상대 경로.
    pub saved_paths: Vec<String>,
    /// 받은 `rel_path`(NFC)에서 바뀌었는지. `true`이면 `TRANSFER_COMPLETE.saved_path`로 알린다.
    pub renamed: Vec<bool>,
    /// 만들 빈 폴더의 최종 상대 경로(`dirs` 순서).
    pub saved_dirs: Vec<String>,
    /// 이 파트로 `part_count`개 파트가 모두 모였는지.
    pub complete: bool,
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
///
/// **폴더 offer**(`folder`·`dirs`·`files[].rel_path` 중 하나라도 있음)는 5.8 규칙으로 검증하며 결과의
/// [`ValidatedOffer::folder`]에 경로가 담긴다. 일반 offer로 조용히 처리되는 일은 없다: `folder` 없이
/// `dirs`/`rel_path`만 있거나 `folder`가 있는데 `rel_path`가 빠진 offer는 3011이다. 파트 간 일관성
/// (같은 `folder_id`의 여러 offer)까지 보려면 [`crate::folder::FolderAssembly`]를 쓴다. 이 함수는
/// 파트 하나를 따로 검증한다(파트 간 검사는 `part_count == 1`일 때 완결된다).
pub fn validate_offer(offer: &FileOffer, chunk_size_max: u32) -> Result<ValidatedOffer, ErrorCode> {
    validate_offer_with(offer, chunk_size_max, true)
}

/// 폴더 offer인지(5.8): `folder`, `dirs`, `files[].rel_path` 중 하나라도 있으면 폴더 전송이다.
pub fn is_folder_offer(offer: &FileOffer) -> bool {
    offer.folder.is_some()
        || offer.dirs.is_some()
        || offer.files.iter().any(|f| f.rel_path.is_some())
}

/// [`validate_offer`]에 `folder` 기능 협상 결과를 더한 형태. `folder_supported == false`(내
/// `features`에 `folder`가 없음)인데 폴더 offer가 오면 일반 offer로 처리하지 않고
/// `FeatureUnsupported`(5003)로 거절한다.
pub fn validate_offer_with(
    offer: &FileOffer,
    chunk_size_max: u32,
    folder_supported: bool,
) -> Result<ValidatedOffer, ErrorCode> {
    let is_folder = is_folder_offer(offer);
    if is_folder && !folder_supported {
        return Err(ErrorCode::FeatureUnsupported);
    }
    let transfer_id = check_base(offer, chunk_size_max)?;
    if is_folder {
        let info = offer.folder.as_ref().ok_or(ErrorCode::InconsistentOffer)?;
        let mut asm = crate::folder::FolderAssembly::new(info)?;
        return asm.add_part_after_base(offer, transfer_id);
    }
    let mut names = Vec::with_capacity(offer.files.len());
    for f in &offer.files {
        names.push(filename::sanitize_filename(&f.name)?);
    }
    Ok(ValidatedOffer {
        transfer_id,
        saved_names: filename::dedupe_names(&names),
        folder: None,
    })
}

/// 일반·폴더 공통 검사(파일명 제외): 3011 -> 4003. 성공하면 `transfer_id`(16바이트).
pub(crate) fn check_base(offer: &FileOffer, chunk_size_max: u32) -> Result<[u8; 16], ErrorCode> {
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
    Ok(transfer_id)
}
