//! 중계 사용량 계산(규격 6.5): KST 월 키, 예약 방식 한도 판정, +10% 가산. 시계 주입 가능.
//!
//! 단위는 십진(1 GB = 1,000,000,000 바이트). 한도 판정은 정수 연산만 쓰고 모든 계산은
//! checked/saturating이라 입력이 극단이어도 패닉하지 않는다.
//!
//! * **판정 기준은 `reserved_bytes`**(보내는 기기의 예약)이고, 받는 기기가 보고한 `down_bytes`가
//!   더 크면 그 값으로 보정한다: `used = max(reserved_bytes, down_bytes)`. 새 예약은 `reserved_bytes`를
//!   먼저 `used`로 끌어올린 뒤 더한다. 80% 경고와 `remaining_bytes`도 `used` 기준이다.
//! * **월 키는 앞으로만 간다**: 이미 본 가장 큰 월보다 이전 월로 계산되면(시계 역행) 무시한다.
//! * **환급은 전송별**([`Reservation`])로 하며 호출마다 올림이 쌓이지 않는다.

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
/// 사용량 노드 **1회 쓰기의 증가량 상한**(6.5·6.7, DB 규칙과 같은 수치): 파일 바이트.
pub const FILE_INCREMENT_MAX_BYTES: u64 = 2_200_000_000;
/// 소형 바이트 1회 증가 상한.
pub const SMALL_INCREMENT_MAX_BYTES: u64 = 100_000_000;
/// `msg_count` 1회 증가 상한.
pub const SMALL_INCREMENT_MAX_COUNT: u64 = 30_000;
/// 가산(+10%) 뒤에도 [`FILE_INCREMENT_MAX_BYTES`] 이하가 되는 원본 바이트의 최대치(2,000,000,000).
pub const RESERVE_PIECE_MAX_RAW_BYTES: u64 = FILE_INCREMENT_MAX_BYTES / 11 * 10;
/// 한도 판정에 쓰는 월은 한국 시간(UTC+9, 서머타임 없음).
pub const KST_OFFSET_MS: i64 = 9 * 3600 * 1000;
const DAY_MS: i64 = 86_400_000;

/// `bytes x 1.10`, 올림. `u64::MAX`를 넘으면 `u64::MAX`.
pub fn with_surcharge(bytes: u64) -> u64 {
    let v = (u128::from(bytes) * SURCHARGE_PERCENT).div_ceil(100);
    v.min(u128::from(u64::MAX)) as u64
}

/// 큰 증가량 `total`을 1회 상한 `max` 이하의 조각들로 나눈다(앞은 `max`, 마지막은 나머지). 합계는
/// `total`이다. `total == 0`이거나 `max == 0`이면 조각이 없다. 할당하지 않는 반복자라 극단 값에도
/// 안전하다(오프라인 중 쌓인 `down_bytes`·소형 카운터를 재접속 때 한꺼번에 반영할 때 쓴다).
pub fn split_increments(total: u64, max: u64) -> impl Iterator<Item = u64> {
    let mut left = if max == 0 { 0 } else { total };
    std::iter::from_fn(move || {
        if left == 0 {
            return None;
        }
        let piece = left.min(max);
        left -= piece;
        Some(piece)
    })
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

/// 에포크 ms -> KST 일수. `i64` 범위를 넘는 입력은 `i64::MAX`로 자른다.
fn kst_days(epoch_ms: u64) -> i64 {
    let ms = i64::try_from(epoch_ms)
        .unwrap_or(i64::MAX)
        .saturating_add(KST_OFFSET_MS);
    ms.div_euclid(DAY_MS)
}

type Month = (i64, u32);

fn month_of(epoch_ms: u64) -> Month {
    let (y, m, _) = civil_from_days(kst_days(epoch_ms));
    (y, m)
}

/// 그 달 다음 달 1일 00:00 KST의 에포크 ms(포화).
fn month_reset_ms((y, m): Month) -> u64 {
    let (ny, nm) = if m >= 12 { (y + 1, 1) } else { (y, m + 1) };
    let ms = days_from_civil(ny, nm, 1)
        .saturating_mul(DAY_MS)
        .saturating_sub(KST_OFFSET_MS);
    u64::try_from(ms).unwrap_or(0)
}

fn month_string((y, m): Month) -> String {
    format!("{y:04}-{m:02}")
}

/// `yyyy-mm`(연 4자리 이상, 월 01~12) 파싱.
fn parse_month(s: &str) -> Option<Month> {
    let (y, m) = s.rsplit_once('-')?;
    if y.len() < 4 || m.len() != 2 || !y.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let m: u32 = m.parse().ok().filter(|m| (1..=12).contains(m))?;
    Some((y.parse().ok()?, m))
}

/// 에포크 ms -> KST 기준 `yyyy-mm`.
pub fn kst_month_key(epoch_ms: u64) -> String {
    month_string(month_of(epoch_ms))
}

/// 다음 달 1일 00:00 KST의 에포크 ms(`reset_at`).
pub fn next_reset_at_ms(epoch_ms: u64) -> u64 {
    month_reset_ms(month_of(epoch_ms))
}

/// 초기화까지 남은 일수(올림, UI의 "N일 뒤").
pub fn days_until_reset(epoch_ms: u64) -> u64 {
    next_reset_at_ms(epoch_ms)
        .saturating_sub(epoch_ms)
        .div_ceil(DAY_MS as u64)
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
    /// `File`: 보정된 남은 파일 중계 용량. `Small`: 남은 소형 바이트, 남은 건수가 0이면 0.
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

/// 한 전송이 잡고 있는 예약. 환급은 전송별로 정확히 계산된다: 남은 원본 바이트 `r`에 대해
/// 이 전송이 보유하는 가산량은 `min(보유량, with_surcharge(r))`이고, 그보다 많은 보유분만
/// 돌려준다. 그래서 작게 나눠 여러 번 반환해도 올림이 누적되지 않고, 전부 반환하면 보유량이
/// 정확히 0이 된다.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Reservation {
    /// 아직 쓰지도 반환하지도 않은 원본 바이트.
    outstanding_raw: u64,
    /// 이 전송이 `reserved_bytes`에 보유 중인 가산량.
    held: u64,
}

impl Reservation {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn outstanding_raw(&self) -> u64 {
        self.outstanding_raw
    }

    pub fn held(&self) -> u64 {
        self.held
    }
}

/// 한 달 사용량. 월이 바뀌면(KST) 자동으로 새로 시작한다. 시계가 거꾸로 가도 이미 본 최대 월보다
/// 이전으로 되돌아가지 않는다.
pub struct MonthlyUsage<C: Clock> {
    clock: C,
    month: Month,
    reserved_bytes: u64,
    down_bytes: u64,
    small_bytes: u64,
    small_count: u64,
    warned: bool,
}

impl<C: Clock> MonthlyUsage<C> {
    pub fn new(clock: C) -> Self {
        let month = month_of(clock.now_ms());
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

    /// 저장된 값에서 복원. 월 키가 형식에 안 맞으면(`yyyy-mm`) 저장값을 버리고 새로 시작한다.
    /// 저장된 월이 현재 달보다 이전이면 다음 호출에서 초기화되고, 이후(미래)이면 그 월을 "이미
    /// 본 최대 월"로 유지한다.
    ///
    /// 파일 카운터(`reserved_bytes`·`down_bytes`, DB `usage/{월}/file`), 소형 카운터(`small_bytes` =
    /// `usage/{월}/small/bytes`, `small_count` = `.../small/msg_count`), 80% 경고를 이미 냈는지(`warned`,
    /// 로컬 저장)를 모두 복원한다. 월 키가 잘못되면 일곱 값 모두 버린다.
    pub fn restore(
        clock: C,
        month: &str,
        reserved_bytes: u64,
        down_bytes: u64,
        small_bytes: u64,
        small_count: u64,
        warned: bool,
    ) -> Self {
        let mut u = Self::new(clock);
        if let Some(m) = parse_month(month) {
            u.month = m;
            u.reserved_bytes = reserved_bytes;
            u.down_bytes = down_bytes;
            u.small_bytes = small_bytes;
            u.small_count = small_count;
            u.warned = warned;
        }
        u
    }

    /// 월이 앞으로 갔으면 카운터를 초기화한다. 이전 월로 계산되면 무시한다.
    fn roll(&mut self) {
        let cur = month_of(self.clock.now_ms());
        if cur > self.month {
            self.month = cur;
            self.reserved_bytes = 0;
            self.down_bytes = 0;
            self.small_bytes = 0;
            self.small_count = 0;
            self.warned = false;
        }
    }

    pub fn month(&mut self) -> String {
        self.roll();
        month_string(self.month)
    }

    pub fn reserved_bytes(&mut self) -> u64 {
        self.roll();
        self.reserved_bytes
    }

    pub fn down_bytes(&mut self) -> u64 {
        self.roll();
        self.down_bytes
    }

    /// 보정된 사용량 `max(reserved_bytes, down_bytes)`.
    pub fn used_bytes(&mut self) -> u64 {
        self.roll();
        self.reserved_bytes.max(self.down_bytes)
    }

    /// 이번 달 남은 파일 중계 용량(보정된 사용량 기준).
    pub fn remaining_bytes(&mut self) -> u64 {
        FILE_LIMIT_BYTES.saturating_sub(self.used_bytes())
    }

    /// 이번 달(이미 본 최대 월) 다음 초기화 시각.
    pub fn reset_at(&mut self) -> u64 {
        self.roll();
        month_reset_ms(self.month)
    }

    fn file_exceeded(&mut self) -> QuotaExceeded {
        QuotaExceeded {
            scope: QuotaScope::File,
            remaining_bytes: self.remaining_bytes(),
            reset_at: self.reset_at(),
        }
    }

    /// 전송 `res`에 원본 `raw_bytes`(보통 5 MB 블록)를 예약한다. `used`(보정값)에 가산량을 더한
    /// 값이 한도(9,000,000,000)를 **넘으면** 실패, 딱 같으면 허용. 성공 시 가산된 예약량을 돌려준다.
    pub fn reserve(&mut self, res: &mut Reservation, raw_bytes: u64) -> Result<u64, QuotaExceeded> {
        self.roll();
        let cost = with_surcharge(raw_bytes);
        let base = self.reserved_bytes.max(self.down_bytes);
        match base.checked_add(cost) {
            Some(t) if t <= FILE_LIMIT_BYTES => {
                self.reserved_bytes = t;
                res.outstanding_raw = res.outstanding_raw.saturating_add(raw_bytes);
                res.held = res.held.saturating_add(cost);
                Ok(cost)
            }
            _ => Err(self.file_exceeded()),
        }
    }

    /// 큰 예약(예: 폴더·파일 전체)을 **1회 쓰기 증가 상한**(가산 후 2,200,000,000 이하)에 맞게 조각으로
    /// 나눠 예약한다. 조각은 원본 2,000,000,000바이트 단위(가산 후 정확히 2,200,000,000)이고 마지막만
    /// 나머지다. 모두 예약되거나 하나도 예약되지 않는다(한도를 넘으면 `Err`, 상태 변화 없음).
    /// 돌려주는 값은 조각별 가산 예약량(= DB에 한 번씩 쓸 증가량)이며 합계는 `with_surcharge(raw_bytes)`와
    /// 같다. 월 한도 판정은 한 번 예약하는 것과 같다(6.5, 9,000,000,000 기준 유지).
    pub fn reserve_split(
        &mut self,
        res: &mut Reservation,
        raw_bytes: u64,
    ) -> Result<Vec<u64>, QuotaExceeded> {
        self.roll();
        // 한도를 넘는 요청은 조각을 만들기 전에 거절한다(큰 입력에도 할당하지 않음).
        let total = with_surcharge(raw_bytes);
        let base = self.reserved_bytes.max(self.down_bytes);
        if base.checked_add(total).is_none_or(|t| t > FILE_LIMIT_BYTES) {
            return Err(self.file_exceeded());
        }
        let costs: Vec<u64> = split_increments(raw_bytes, RESERVE_PIECE_MAX_RAW_BYTES)
            .map(with_surcharge)
            .collect();
        debug_assert_eq!(costs.iter().sum::<u64>(), total);
        res.outstanding_raw = res.outstanding_raw.saturating_add(raw_bytes);
        res.held = res.held.saturating_add(total);
        self.reserved_bytes = base + total;
        Ok(costs)
    }

    /// 환급할 필요가 없는 일회성 예약(핸들 없음). 성공 시 가산된 예약량.
    pub fn try_reserve(&mut self, raw_bytes: u64) -> Result<u64, QuotaExceeded> {
        self.reserve(&mut Reservation::new(), raw_bytes)
    }

    /// 5 MB 블록 하나 예약(핸들 없음).
    pub fn try_reserve_block(&mut self) -> Result<u64, QuotaExceeded> {
        self.try_reserve(RESERVE_BLOCK_BYTES)
    }

    /// 전송 `res`가 쓰지 않은 예약분(원본 바이트)을 반환한다. 돌려준 가산량을 반환한다.
    pub fn release(&mut self, res: &mut Reservation, unused_raw_bytes: u64) -> u64 {
        self.roll();
        res.outstanding_raw = res.outstanding_raw.saturating_sub(unused_raw_bytes);
        let keep = res.held.min(with_surcharge(res.outstanding_raw));
        let refund = res.held - keep;
        res.held = keep;
        self.reserved_bytes = self.reserved_bytes.saturating_sub(refund);
        refund
    }

    /// 받는 기기의 다운로드 바이트(원본)를 기록한다(가산 계수 적용). 판정 기준 `reserved_bytes`를
    /// 보정하는 값이다(`used = max(reserved, down)`).
    pub fn record_download(&mut self, raw_bytes: u64) {
        self.roll();
        self.down_bytes = self.down_bytes.saturating_add(with_surcharge(raw_bytes));
    }

    /// 80% 경고를 낼 때가 됐는지(월당 1회, 보정된 사용량 기준). `true`를 돌려주면 이미 경고한 것으로
    /// 표시한다.
    pub fn take_warning(&mut self) -> bool {
        let used = self.used_bytes();
        if !self.warned && used >= WARN_BYTES {
            self.warned = true;
            true
        } else {
            false
        }
    }

    /// 소형 메시지의 남은 바이트. 남은 건수가 0이면 0.
    fn small_remaining(&self) -> u64 {
        if self.small_count >= SMALL_LIMIT_COUNT {
            0
        } else {
            SMALL_LIMIT_BYTES.saturating_sub(self.small_bytes)
        }
    }

    /// 소형 메시지 1건(`bytes`) 계수. 건수 30,000 또는 100 MB를 **넘게** 되면 실패(`scope = small`).
    pub fn try_count_small(&mut self, bytes: u64) -> Result<(), QuotaExceeded> {
        self.roll();
        let nb = self.small_bytes.saturating_add(bytes);
        let nc = self.small_count.saturating_add(1);
        if nb > SMALL_LIMIT_BYTES || nc > SMALL_LIMIT_COUNT {
            return Err(QuotaExceeded {
                scope: QuotaScope::Small,
                remaining_bytes: self.small_remaining(),
                reset_at: self.reset_at(),
            });
        }
        self.small_bytes = nb;
        self.small_count = nc;
        Ok(())
    }
}
