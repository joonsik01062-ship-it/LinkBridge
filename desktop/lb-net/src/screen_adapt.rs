//! 화면 보내기 적응형 크기 목표(순수 로직): 수신확인(ack)이 돌아오는 시간으로 링크 처리량을 어림해
//! 여유로우면 한 장 목표·선명한 장 한도·화질을 올리고, 막히면 내린다.
//!
//! 기준은 [`crate::screen_quality::Quality::params`](B팀이 끊김 때문에 낮춘 값 = 실효 20Mbps에서 쓰는 시간 25ms/128ms)이다.
//! 목표 = 기준 × (어림 처리량 / 20Mbps), 즉 **한 장을 쓰는 시간은 처리량이 얼마든 기준(예: 균형 25ms)을 넘지 않는다**.
//! 그래서 화질을 올려도 지연 상한은 그대로다(시험 `write_time_never_exceeds_baseline_budget`).
//!
//! 처리량 어림: 장 하나가 `bytes`, 확인이 `rtt`ms 만에 돌아왔다면 쓰기+전송에 걸린 시간 ≈ `rtt - 기준왕복`(기준왕복 = 지금까지 본 가장 짧은 왕복,
//! 폰의 해독·와이파이 왕복 몫). 큰 장([`MIN_SAMPLE_BYTES`] 이상)만 표본으로 쓴다. 표본이 모자라거나 링크가 막히는 중이면 기준값 그대로(올리지 않음).
//! 실기기 와이파이에서의 값 분포는 확인하지 못했다.
use crate::screen_quality::Params;

/// 기준 처리량(Mbit/s): `Quality::params`의 크기는 이 값에서 25ms/128ms(균형)로 정했다.
pub const BASE_MBPS: f64 = 20.0;
/// 이 크기(바이트) 이상인 장만 처리량 표본으로 쓴다(작은 장은 왕복 시간에 묻힌다).
pub const MIN_SAMPLE_BYTES: usize = 12_000;
/// 올리기 전에 필요한 표본 수(우연히 빠른 한두 장에 속지 않게).
pub const MIN_SAMPLES_TO_RAISE: u32 = 6;
/// 한 표본이 말할 수 있는 처리량 상한(Mbit/s; 왕복이 기준에 닿으면 무한대로 튀는 것 방지).
pub const SAMPLE_CAP_MBPS: f64 = 80.0;
/// 움직이는 장 배율 범위(기준 대비).
pub const MOVE_MIN: f64 = 0.45;
pub const MOVE_MAX: f64 = 1.8;
/// 선명한 장 배율 범위.
pub const STILL_MIN: f64 = 0.6;
pub const STILL_MAX: f64 = 2.0;

#[derive(Debug, Clone)]
pub struct LinkBudget {
    base_rtt_ms: Option<u64>,
    /// 처리량 어림(Mbit/s, 지수 평균). 표본이 없으면 `None`.
    est_mbps: Option<f64>,
    samples: u32,
    /// 링크가 막히는 중(느린 왕복·잃은 장): 올리지 않고 기준 아래로 내린다.
    congested: bool,
}

impl Default for LinkBudget {
    fn default() -> Self {
        Self::new()
    }
}

impl LinkBudget {
    pub fn new() -> Self {
        LinkBudget {
            base_rtt_ms: None,
            est_mbps: None,
            samples: 0,
            congested: false,
        }
    }

    pub fn est_mbps(&self) -> Option<f64> {
        self.est_mbps
    }

    /// 확인이 돌아왔다: 장 크기와 왕복 시간.
    pub fn on_ack(&mut self, bytes: usize, rtt_ms: u64, congested: bool) {
        self.congested = congested;
        // 기준 왕복: 짧은 값은 바로 따르고, 긴 값은 아주 천천히(링크가 느려진 것을 놓치지 않게).
        self.base_rtt_ms = Some(match self.base_rtt_ms {
            None => rtt_ms,
            Some(b) if rtt_ms < b => rtt_ms,
            Some(b) => b + (rtt_ms - b) / 64,
        });
        if bytes < MIN_SAMPLE_BYTES {
            return;
        }
        let base = self.base_rtt_ms.unwrap_or(rtt_ms);
        let serial_ms = rtt_ms.saturating_sub(base).max(2) as f64;
        let sample = (bytes as f64 * 8.0 / (serial_ms * 1000.0)).min(SAMPLE_CAP_MBPS);
        self.samples = self.samples.saturating_add(1);
        self.est_mbps = Some(match self.est_mbps {
            None => sample,
            // 내려가는 건 빠르게(막힘에 바로 반응), 올라가는 건 천천히.
            Some(e) if sample < e => e + (sample - e) * 0.5,
            Some(e) => e + (sample - e) * 0.15,
        });
    }

    /// 보낸 장을 잃었다(확인 시간 초과): 어림값을 반으로 깎고 막힘으로 본다.
    pub fn on_loss(&mut self) {
        self.congested = true;
        if let Some(e) = self.est_mbps {
            self.est_mbps = Some(e * 0.5);
        }
    }

    /// 기준 대비 배율의 원값(처리량 / 20Mbps). 표본이 모자라면 1.0, 막히는 중이면 1.0 이하.
    fn ratio(&self) -> f64 {
        let Some(e) = self.est_mbps else { return 1.0 };
        let r = e / BASE_MBPS;
        if self.samples < MIN_SAMPLES_TO_RAISE {
            return r.min(1.0);
        }
        if self.congested {
            return r.min(1.0);
        }
        r
    }

    /// 움직이는 장 배율(0.1 단위로 맞춰 자잘한 흔들림을 없앤다).
    pub fn move_scale(&self) -> f64 {
        quant(self.ratio().clamp(MOVE_MIN, MOVE_MAX))
    }

    /// 선명한 장 배율.
    pub fn still_scale(&self) -> f64 {
        quant(self.ratio().clamp(STILL_MIN, STILL_MAX))
    }

    /// 기준 압축 값에 배율을 적용한다. 화질 숫자는 여유가 클 때만 조금 올린다(최대 +4, 상한 90/96).
    pub fn apply(&self, base: Params) -> Params {
        let ms = self.move_scale();
        let ss = self.still_scale();
        let mut p = base;
        p.target = ((base.target as f64) * ms) as usize;
        p.still_limit =
            (((base.still_limit as f64) * ss) as usize).min(crate::screen_codec::MAX_BODY - 4096);
        let bump = if ms >= 1.5 {
            4
        } else if ms >= 1.2 {
            2
        } else {
            0
        };
        p.q_move = (base.q_move + bump).min(90).max(base.q_move.min(90));
        p.q_slow = (base.q_slow + bump).min(94).max(base.q_slow.min(94));
        p
    }
}

fn quant(x: f64) -> f64 {
    (x * 10.0).round() / 10.0
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::screen_quality::{write_ms, Quality};

    fn fed(bytes: usize, rtt: u64, n: u32) -> LinkBudget {
        let mut b = LinkBudget::new();
        b.on_ack(1_000, 20, false); // 작은 장: 기준 왕복 20ms
        for _ in 0..n {
            b.on_ack(bytes, rtt, false);
        }
        b
    }

    #[test]
    fn no_samples_means_baseline_unchanged() {
        let b = LinkBudget::new();
        for q in [Quality::Fast, Quality::Balanced, Quality::Sharp] {
            assert_eq!(b.apply(q.params()), q.params());
        }
    }

    #[test]
    fn few_samples_never_raise() {
        let b = fed(60_000, 22, MIN_SAMPLES_TO_RAISE - 2);
        assert!(b.move_scale() <= 1.0 && b.still_scale() <= 1.0);
    }

    #[test]
    fn roomy_link_raises_targets_and_quality() {
        // 60KB가 기준 왕복(20ms)+8ms에 도착 = 60Mbps 급
        let b = fed(60_000, 28, 20);
        assert!(b.est_mbps().unwrap() > 40.0);
        let base = Quality::Balanced.params();
        let p = b.apply(base);
        assert!(p.target > base.target && p.target <= (base.target as f64 * MOVE_MAX) as usize);
        assert!(p.still_limit > base.still_limit);
        assert!(p.q_move > base.q_move && p.q_move <= 90);
        assert!(p.still_limit < crate::screen_codec::MAX_BODY - 4096);
    }

    #[test]
    fn choked_link_lowers_targets_below_baseline() {
        // 60KB가 기준+150ms = 3.2Mbps
        let b = fed(60_000, 170, 20);
        let base = Quality::Balanced.params();
        let p = b.apply(base);
        assert!(p.target < base.target);
        assert!(p.target as f64 >= base.target as f64 * MOVE_MIN - 1.0);
        assert_eq!(
            p.q_move, base.q_move,
            "막힌 링크에서 화질 숫자는 올리지 않는다"
        );
    }

    #[test]
    fn loss_halves_estimate_and_blocks_raising() {
        let mut b = fed(60_000, 28, 20);
        let before = b.move_scale();
        b.on_loss();
        assert!(b.move_scale() < before);
        assert!(b.move_scale() <= 1.0 || b.est_mbps().unwrap() > 40.0);
        // 막힘 표시가 있으면 다시 빨라져도 확인이 정상으로 돌아오기 전엔 1.0 이하
        let mut c = fed(60_000, 28, 20);
        c.on_loss();
        c.on_ack(60_000, 28, true);
        assert!(c.move_scale() <= 1.0);
    }

    #[test]
    fn recovers_when_acks_get_quick_again() {
        let mut b = fed(60_000, 170, 20);
        assert!(b.move_scale() < 1.0);
        for _ in 0..60 {
            b.on_ack(60_000, 22, false);
        }
        assert!(b.move_scale() >= 1.0, "{}", b.move_scale());
    }

    /// 지연 상한 회귀: 어떤 처리량 어림에서도 한 장을 쓰는 시간은 기준(20Mbps에서의 시간)을 넘지 않는다(배율 하한에 걸린 느린 링크 제외).
    #[test]
    fn write_time_never_exceeds_baseline_budget() {
        for q in [Quality::Fast, Quality::Balanced, Quality::Sharp] {
            let base = q.params();
            let budget_move = write_ms(base.target, 20);
            let budget_still = write_ms(base.still_limit, 20);
            for est in [1.0, 2.0, 5.0, 8.0, 10.0, 15.0, 20.0, 30.0, 50.0, 80.0] {
                let mut b = LinkBudget::new();
                b.samples = 100;
                b.est_mbps = Some(est);
                let p = b.apply(base);
                // 배율 하한(움직임 0.45 → 9Mbps, 선명 0.6 → 12Mbps)에 걸리지 않는 구간에서는 기준 시간 이내(0.1 단위 양자화 오차 여유 8%).
                if est >= 9.0 {
                    let w = write_ms(p.target, est as u32);
                    assert!(
                        w <= budget_move * 1.08,
                        "{q:?} est {est}: {w} ms > {budget_move}"
                    );
                }
                if est >= 12.0 {
                    let w = write_ms(p.still_limit, est as u32);
                    assert!(
                        w <= budget_still * 1.08,
                        "{q:?} est {est}: {w} ms > {budget_still}"
                    );
                }
                // 어떤 경우에도 절대 상한: 기준의 2배 크기를 넘지 않고 프레임 한도보다 작다.
                assert!(p.target <= base.target * 2 && p.still_limit <= base.still_limit * 2);
                assert!(p.still_limit <= crate::screen_codec::MAX_BODY - 4096);
                assert!(p.target < p.still_limit);
            }
        }
    }

    #[test]
    fn scale_is_monotonic_in_throughput() {
        let base = Quality::Balanced.params();
        let mut last = 0usize;
        for est in [1.0, 4.0, 8.0, 12.0, 20.0, 28.0, 40.0, 80.0] {
            let mut b = LinkBudget::new();
            b.samples = 50;
            b.est_mbps = Some(est);
            let t = b.apply(base).target;
            assert!(t >= last, "est {est}");
            last = t;
        }
    }
}
