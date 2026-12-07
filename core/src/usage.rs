//! 중계 사용량 계산(규격 6.5): KST 월 키, 예약 방식 한도 판정, +10% 가산. 시계 주입 가능.
//!
//! 단위는 십진(1 GB = 1,000,000,000 바이트). 한도 판정은 정수 연산만 쓴다.

use crate::clock::Clock;
use crate::message::ErrorDetails;

pub const FILE_LIMIT_BYTES: u64 = 9_000_000_000;
/// 80% 경고 지점(7.2 GB).
pub const WARN_BYTES: u64 = 7_200_000_000;
/// 예약 단위 5 MB(십진).
pub const RESERVE_BLOCK_BYTES: u64 = 5_000_000;
/// 가산 계수 +10% = 110%.
pub const SURCHARGE_PERCENT: u128 = 110;
/// 소형 메시지 월 상한(초기값): 100 MB 또는 30,000건 중 먼저 닿는 쪽.
pub const SMALL_LIMIT_BYTES: u64 = 100_000_000;
pub const SMALL_LIMIT_COUNT: u64 = 30_000;
/// 한도 판정에 쓰는 월은 한국 시간(UTC+9, 서머타임 없음).
pub const KST_OFFSET_MS: i64 = 9 * 3600 * 1000;
const DAY_MS: i64 = 86_400_000;

/// `bytes x 1.10`, 올림.
pub fn with_surcharge(bytes: u64) -> u64 {
    let v = (u128::from(bytes) * SURCHARGE_PERCENT).div_ceil(100);
    v.min(u128::from(u64::MAX)) as u64
}

/// 에포크 일수 -> (년, 월, 일) (Howard Hinnant 알고리즘).
fn civil_from_days(z: i64) -> (i64, u32, u32) {
    let z = z + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z.rem_euclid(146_097);
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let m = if mp < 10 { mp + 3 } else { mp - 9 } as u32;
    (if m <= 2 { y + 1 } else { y }, m, d)
}

fn days_from_civil(y: i64, m: u32, d: u32) -> i64 {
    let y = if m <= 2 { y - 1 } else { y };
    let era = y.div_euclid(400);
    let yoe = y.rem_euclid(400);
    let mp = if m > 2 { m - 3 } else { m + 9 } as i64;
    let doy = (153 * mp + 2) / 5 + i64::from(d) - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

/// 에포크 ms -> KST 기준 `yyyy-mm`.
pub fn kst_month_key(epoch_ms: u64) -> String {
    let kst = epoch_ms as i64 + KST_OFFSET_MS;
    let (y, m, _) = civil_from_days(kst.div_euclid(DAY_MS));
    format!("{y:04}-{m:02}")
}

/// 다음 달 1일 00:00 KST의 에포크 ms(`reset_at`).
pub fn next_reset_at_ms(epoch_ms: u64) -> u64 {
    let kst = epoch_ms as i64 + KST_OFFSET_MS;
    let (y, m, _) = civil_from_days(kst.div_euclid(DAY_MS));
    let (ny, nm) = if m == 12 { (y + 1, 1) } else { (y, m + 1) };
    (days_from_civil(ny, nm, 1) * DAY_MS - KST_OFFSET_MS) as u64
}

/// 초기화까지 남은 일수(올림, UI의 "N일 뒤").
pub fn days_until_reset(epoch_ms: u64) -> u64 {
    (next_reset_at_ms(epoch_ms) - epoch_ms).div_ceil(DAY_MS as u64)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum QuotaScope {
    File,
    Small,
}

/// 한도 초과(`ERR_RELAY_QUOTA`로 이어짐).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct QuotaExceeded {
    pub scope: QuotaScope,
    pub remaining_bytes: u64,
    pub reset_at: u64,
}

impl QuotaExceeded {
    /// `ERROR.details`로 변환.
    pub fn to_details(&self) -> ErrorDetails {
        ErrorDetails {
            remaining_bytes: Some(self.remaining_bytes),
            reset_at: Some(self.reset_at),
            scope: Some(
                match self.scope {
                    QuotaScope::File => "file",
                    QuotaScope::Small => "small",
                }
                .to_string(),
            ),
            retry_after_s: None,
        }
    }
}

/// 한 달 사용량. 월이 바뀌면(KST) 자동으로 새로 시작한다.
pub struct MonthlyUsage<C: Clock> {
    clock: C,
    month: String,
    reserved_bytes: u64,
    down_bytes: u64,
    small_bytes: u64,
    small_count: u64,
    warned: bool,
}

impl<C: Clock> MonthlyUsage<C> {
    pub fn new(clock: C) -> Self {
        let month = kst_month_key(clock.now_ms());
        MonthlyUsage {
            clock,
            month,
            reserved_bytes: 0,
            down_bytes: 0,
            small_bytes: 0,
            small_count: 0,
            warned: false,
        }
    }

    /// 저장된 값에서 복원(월 키가 현재 달이 아니면 다음 호출에서 초기화된다).
    pub fn restore(clock: C, month: &str, reserved_bytes: u64, down_bytes: u64) -> Self {
        let mut u = Self::new(clock);
        u.month = month.to_string();
        u.reserved_bytes = reserved_bytes;
        u.down_bytes = down_bytes;
        u
    }

    fn roll(&mut self) {
        let key = kst_month_key(self.clock.now_ms());
        if key != self.month {
            self.month = key;
            self.reserved_bytes = 0;
            self.down_bytes = 0;
            self.small_bytes = 0;
            self.small_count = 0;
            self.warned = false;
        }
    }

    pub fn month(&mut self) -> &str {
        self.roll();
        &self.month
    }

    pub fn reserved_bytes(&mut self) -> u64 {
        self.roll();
        self.reserved_bytes
    }

    pub fn down_bytes(&mut self) -> u64 {
        self.roll();
        self.down_bytes
    }

    /// 이번 달 남은 파일 중계 용량.
    pub fn remaining_bytes(&mut self) -> u64 {
        self.roll();
        FILE_LIMIT_BYTES.saturating_sub(self.reserved_bytes)
    }

    pub fn reset_at(&self) -> u64 {
        next_reset_at_ms(self.clock.now_ms())
    }

    /// 청크를 올리기 전에 원본 `raw_bytes`(보통 5 MB 블록)를 예약한다. 가산 후 `reserved_bytes`가
    /// 한도(9,000,000,000)를 **넘으면**(초과) 실패, 딱 같으면 허용. 성공 시 가산된 예약량을 돌려준다.
    pub fn try_reserve(&mut self, raw_bytes: u64) -> Result<u64, QuotaExceeded> {
        self.roll();
        let cost = with_surcharge(raw_bytes);
        match self.reserved_bytes.checked_add(cost) {
            Some(t) if t <= FILE_LIMIT_BYTES => {
                self.reserved_bytes = t;
                Ok(cost)
            }
            _ => Err(QuotaExceeded {
                scope: QuotaScope::File,
                remaining_bytes: FILE_LIMIT_BYTES.saturating_sub(self.reserved_bytes),
                reset_at: self.reset_at(),
            }),
        }
    }

    /// 5 MB 블록 하나 예약.
    pub fn try_reserve_block(&mut self) -> Result<u64, QuotaExceeded> {
        self.try_reserve(RESERVE_BLOCK_BYTES)
    }

    /// 쓰지 않은 예약분(원본 바이트 기준)을 반환한다(가산 포함해 되돌림).
    pub fn release(&mut self, unused_raw_bytes: u64) {
        self.roll();
        self.reserved_bytes = self
            .reserved_bytes
            .saturating_sub(with_surcharge(unused_raw_bytes));
    }

    /// 받는 기기의 다운로드 바이트(원본)를 기록한다(가산 계수 적용, 참고용 카운터).
    pub fn record_download(&mut self, raw_bytes: u64) {
        self.roll();
        self.down_bytes = self.down_bytes.saturating_add(with_surcharge(raw_bytes));
    }

    /// 80% 경고를 낼 때가 됐는지(월당 1회). `true`를 돌려주면 이미 경고한 것으로 표시한다.
    pub fn take_warning(&mut self) -> bool {
        self.roll();
        if !self.warned && self.reserved_bytes >= WARN_BYTES {
            self.warned = true;
            true
        } else {
            false
        }
    }

    /// 소형 메시지 1건(`bytes`) 계수. 건수 30,000 또는 100 MB를 **넘게** 되면 실패(`scope = small`).
    pub fn try_count_small(&mut self, bytes: u64) -> Result<(), QuotaExceeded> {
        self.roll();
        let nb = self.small_bytes.saturating_add(bytes);
        let nc = self.small_count + 1;
        if nb > SMALL_LIMIT_BYTES || nc > SMALL_LIMIT_COUNT {
            return Err(QuotaExceeded {
                scope: QuotaScope::Small,
                remaining_bytes: SMALL_LIMIT_BYTES.saturating_sub(self.small_bytes),
                reset_at: self.reset_at(),
            });
        }
        self.small_bytes = nb;
        self.small_count = nc;
        Ok(())
    }
}
