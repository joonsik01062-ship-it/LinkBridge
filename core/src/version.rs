//! 버전 협상(규격 8장 1~2항).

use crate::error::ErrorCode;

/// 두 기기의 `proto_min..=proto_max` 범위로 연결의 주 버전을 정한다.
/// 겹치는 가장 높은 값 = `min(max_a, max_b)`(단 `max(min_a, min_b)` 이상). 어느 한쪽이라도
/// `min > max`이거나 범위가 안 겹치면 `VersionUnsupported`(1002).
pub fn negotiate(local: (u32, u32), peer: (u32, u32)) -> Result<u32, ErrorCode> {
    if local.0 > local.1 || peer.0 > peer.1 {
        return Err(ErrorCode::VersionUnsupported);
    }
    let hi = local.1.min(peer.1);
    let lo = local.0.max(peer.0);
    if hi >= lo {
        Ok(hi)
    } else {
        Err(ErrorCode::VersionUnsupported)
    }
}
