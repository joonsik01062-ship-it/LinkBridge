//! UNPAIR 수신 처리 보조(규격 4.7): `unpair_id` 중복 제거와 `key_epoch` 바인딩.

use crate::error::ErrorCode;
use crate::message::Unpair;
use std::collections::HashMap;

/// 처리한 `unpair_id`를 기억하는 기간(30일, 보류 기록 보관 기간과 같다).
pub const UNPAIR_RETENTION_MS: u64 = 30 * 24 * 3600 * 1000;
/// 기억하는 `unpair_id` 수 상한(오래된 것부터 버린다).
const MAX_TRACKED: usize = 1024;

/// 받은 UNPAIR를 어떻게 할지.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum UnpairDecision {
    /// 새 해제: 폐기 동작(공개키·중계 키·UID)을 수행하고 ACK.
    Process,
    /// 이미 처리한 `unpair_id`: 폐기는 다시 하지 않고 **ACK만 다시** 보낸다.
    DuplicateAckOnly,
    /// 현재 key_epoch보다 오래된 해제(재페어링 전 것): 무시하고 ACK만 보낸다.
    StaleAckOnly,
}

/// `unpair_id` 기억 장치(영속 저장은 호출 측 몫: 필요하면 `entries`로 저장·`restore`로 복원).
#[derive(Debug, Default, Clone)]
pub struct UnpairLog {
    seen: HashMap<[u8; 16], u64>,
}

impl UnpairLog {
    pub fn new() -> Self {
        Self::default()
    }

    /// (unpair_id, 처음 본 시각 ms) 목록.
    pub fn entries(&self) -> Vec<([u8; 16], u64)> {
        self.seen.iter().map(|(k, v)| (*k, *v)).collect()
    }

    pub fn restore(entries: &[([u8; 16], u64)]) -> Self {
        UnpairLog {
            seen: entries.iter().copied().collect(),
        }
    }

    pub fn len(&self) -> usize {
        self.seen.len()
    }

    pub fn is_empty(&self) -> bool {
        self.seen.is_empty()
    }

    /// UNPAIR를 받았을 때 호출한다. `current_key_epoch`는 이 기기가 상대에 대해 가진 RELAY_KEY
    /// epoch(없으면 0). `unpair_id`가 UUID가 아니면 `Malformed`.
    pub fn on_receive(
        &mut self,
        msg: &Unpair,
        current_key_epoch: u32,
        now_ms: u64,
    ) -> Result<UnpairDecision, ErrorCode> {
        let id = msg.validate()?;
        self.seen
            .retain(|_, t| now_ms.saturating_sub(*t) < UNPAIR_RETENTION_MS);
        if self.seen.contains_key(&id) {
            return Ok(UnpairDecision::DuplicateAckOnly);
        }
        if self.seen.len() >= MAX_TRACKED {
            if let Some(oldest) = self.seen.iter().min_by_key(|(_, t)| **t).map(|(k, _)| *k) {
                self.seen.remove(&oldest);
            }
        }
        self.seen.insert(id, now_ms);
        if msg.key_epoch < current_key_epoch {
            Ok(UnpairDecision::StaleAckOnly)
        } else {
            Ok(UnpairDecision::Process)
        }
    }
}
