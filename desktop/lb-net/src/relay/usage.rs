//! 소형 메시지 월 사용량(규격 6.5, 6.9.8). 순수 계산(시험 쉬움) + DB 반영(ETag 조건부 쓰기).

use super::db::{Db, DbError};
use lb_core::usage::{
    next_reset_at_ms, split_increments, SMALL_INCREMENT_MAX_BYTES, SMALL_INCREMENT_MAX_COUNT,
    SMALL_LIMIT_BYTES, SMALL_LIMIT_COUNT,
};
use serde_json::{json, Value};

/// 규칙의 월 합계 상한(소형 건수 33,000 = 30,000 x 1.1, 바이트 110,000,000).
pub const RULE_COUNT_MAX: u64 = 33_000;
pub const RULE_BYTES_MAX: u64 = 110_000_000;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct QuotaInfo {
    /// 6.5: 건수가 찼거나 바이트가 찼으면 0.
    pub remaining_bytes: u64,
    pub reset_at: u64,
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct SmallUsage {
    /// KST `yyyy-mm`. 앞으로만 간다.
    pub month: String,
    pub db_count: u64,
    pub db_bytes: u64,
    pub pend_count: u64,
    pub pend_bytes: u64,
    /// 규칙 상한·앱 한도에 닿았다고 확인된 달(그 달 동안 계속 한도).
    pub exhausted: bool,
}

impl SmallUsage {
    pub fn total_count(&self) -> u64 {
        self.db_count.saturating_add(self.pend_count)
    }
    pub fn total_bytes(&self) -> u64 {
        self.db_bytes.saturating_add(self.pend_bytes)
    }

    pub fn quota(&self, now_ms: u64) -> QuotaInfo {
        let remaining = if self.exhausted || self.total_count() >= SMALL_LIMIT_COUNT {
            0
        } else {
            SMALL_LIMIT_BYTES.saturating_sub(self.total_bytes())
        };
        QuotaInfo {
            remaining_bytes: remaining,
            reset_at: next_reset_at_ms(now_ms),
        }
    }

    /// 월이 앞으로 갔으면 처음부터. 이전 월로 계산되면 무시한다. 바뀌었으면 `true`.
    pub fn roll(&mut self, month_now: &str) -> bool {
        if self.month.is_empty() || month_now > self.month.as_str() {
            let changed = !self.month.is_empty();
            *self = SmallUsage {
                month: month_now.to_string(),
                ..SmallUsage::default()
            };
            return changed;
        }
        false
    }

    /// 저장된 월이 서버 월 + 1보다 크면(시계 오류로 굳은 경우) 서버 월로 되돌린다. 바뀌었으면 `true`.
    pub fn fix_future(&mut self, server_month: &str) -> bool {
        match (month_index(&self.month), month_index(server_month)) {
            (Some(m), Some(sv)) if m > sv + 1 => {
                *self = SmallUsage {
                    month: server_month.to_string(),
                    ..SmallUsage::default()
                };
                true
            }
            _ => false,
        }
    }

    /// 1건(`bytes`)을 보낼 수 있는지. 넘게 되면 한도 도달.
    pub fn check(&self, bytes: u64, now_ms: u64) -> Result<(), QuotaInfo> {
        if self.exhausted
            || self.total_count() + 1 > SMALL_LIMIT_COUNT
            || self.total_bytes() + bytes > SMALL_LIMIT_BYTES
        {
            return Err(self.quota(now_ms));
        }
        Ok(())
    }

    pub fn record_sent(&mut self, bytes: u64) {
        self.pend_count += 1;
        self.pend_bytes += bytes;
    }

    pub fn flush_due(&self, last_flush_ms: u64, now_ms: u64) -> bool {
        (self.pend_count > 0 || self.pend_bytes > 0)
            && (now_ms.saturating_sub(last_flush_ms) >= super::consts::USAGE_FLUSH_MS
                || self.pend_bytes >= super::consts::USAGE_FLUSH_BYTES)
    }
}

/// `yyyy-mm` -> 달 번호(연 x 12 + 월).
pub fn month_index(m: &str) -> Option<i64> {
    let (y, mo) = m.split_once('-')?;
    let (y, mo): (i64, i64) = (y.parse().ok()?, mo.parse().ok()?);
    (1..=12).contains(&mo).then_some(y * 12 + mo)
}

#[derive(Debug, PartialEq, Eq)]
pub enum FlushOutcome {
    Done,
    /// 규칙 상한·앱 한도에 닿았다(정상 한도 도달).
    Quota,
    /// 네트워크·서버 문제: 증가분은 그대로 두고 나중에 다시.
    Retry(DbError),
}

fn read_counts(v: &Value) -> (u64, u64) {
    let g = |k: &str| {
        v.get(k)
            .and_then(|x| x.as_u64().or_else(|| x.as_f64().map(|f| f.max(0.0) as u64)))
            .unwrap_or(0)
    };
    (g("msg_count"), g("bytes"))
}

/// 쌓인 증가분을 DB에 올린다(ETag 조건부 쓰기, 412면 다시 읽음, 최대 5회). 규칙의 1회 증가 상한은 조각으로 나눈다.
pub fn flush(db: &Db, u: &mut SmallUsage) -> FlushOutcome {
    let path = format!("v1/usage/{}/small", u.month);
    let mut tries = 0;
    loop {
        let (cur, etag) = match db.get_etag(&path) {
            Ok(x) => x,
            Err(DbError::Denied) => return FlushOutcome::Quota,
            Err(e) => return FlushOutcome::Retry(e),
        };
        let (cc, cb) = read_counts(&cur);
        u.db_count = cc;
        u.db_bytes = cb;
        if u.pend_count == 0 && u.pend_bytes == 0 {
            return FlushOutcome::Done;
        }
        let dc = split_increments(u.pend_count, SMALL_INCREMENT_MAX_COUNT)
            .next()
            .unwrap_or(0);
        let dbts = split_increments(u.pend_bytes, SMALL_INCREMENT_MAX_BYTES)
            .next()
            .unwrap_or(0);
        let (nc, nb) = (cc + dc, cb + dbts);
        if nc > RULE_COUNT_MAX || nb > RULE_BYTES_MAX {
            // 규칙 상한을 넘는 쓰기는 하지 않는다: 한도 도달. 쌓인 증가분은 버린다(이미 한도).
            u.pend_count = 0;
            u.pend_bytes = 0;
            u.exhausted = true;
            return FlushOutcome::Quota;
        }
        match db.put_if_match(&path, &json!({"msg_count": nc, "bytes": nb}), &etag) {
            Ok(()) => {
                u.db_count = nc;
                u.db_bytes = nb;
                u.pend_count -= dc;
                u.pend_bytes -= dbts;
                if u.pend_count == 0 && u.pend_bytes == 0 {
                    return FlushOutcome::Done;
                }
                tries = 0;
            }
            Err(DbError::Conflict) => {
                tries += 1;
                if tries >= 5 {
                    return FlushOutcome::Retry(DbError::Conflict);
                }
            }
            Err(DbError::Denied) => {
                u.pend_count = 0;
                u.pend_bytes = 0;
                u.exhausted = true;
                return FlushOutcome::Quota;
            }
            Err(e) => return FlushOutcome::Retry(e),
        }
    }
}

/// DB의 이번 달 소형 값(건수, 바이트).
pub fn fetch(db: &Db, month: &str) -> Result<(u64, u64), DbError> {
    let v = db.get(&format!("v1/usage/{month}/small"))?;
    Ok(read_counts(&v))
}
