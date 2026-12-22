//! 화면 캡처의 '새 화면이 안 올 때' 판단(순수 로직, OS 호출 없음 → 어디서나 시험).
//!
//! DXGI Desktop Duplication은 화면이 안 바뀌면 시간 초과(`Unchanged`)만 돌려준다. 모든 창을 최소화한 정지 데스크톱이나
//! 잠금·UAC 전환 직후처럼 첫 장이 안 오면 폰은 까만 화면을 보게 된다(사용자 보고: "마우스를 한 번 클릭하면 나온다").
//! 이 상태기계는 "지금 GDI로 강제 한 장을 찍어야 하는가"만 정한다:
//! - 아직 한 장도 못 받았으면 [`FIRST_MS`] 뒤부터 [`RETRY_MS`]마다 계속(예전엔 한 번만 시도해, 그 한 번이 실패하면 영영 없었다).
//! - 한 장이라도 받은 뒤에는 GDI로 강제하지 않는다. 예전엔 2초 조용하면 GDI 재확인을 했는데, GDI 장은 DXGI 장과
//!   (커서·오버레이·검은 보호 창 등) 달라 폰에 검은 오버레이가 번쩍이고 매 2초 대용량 비교·복제 비용이 들었다.
//!   DXGI가 끊기면 `Failed` 경로에서 복제를 다시 만든다.
//! - 단, '받은 뒤 DXGI가 조용히 멈추는' 경우(오류 없이 계속 `Unchanged`)를 위한 가벼운 보험이 있다: [`STALL_MS`] 넘게 새 장이 없는데
//!   그 뒤에 입력이 있었다면(정말 화면이 멈춘 게 아니라 복제가 죽었을 가능성) 복제 객체를 **한 번** 다시 만든다([`CaptureWatch::should_recover`]).
//!   정지 데스크톱에서 무한 재생성하지 않게 최소 간격([`RECOVER_GAP_MS`])을 두고, 회복이 안 통하면 간격을 두 배씩 늘린다(상한 [`RECOVER_GAP_MAX_MS`]).
//!
//! 실기기(Windows)에서는 확인하지 못했다: 시각 판단만 시험한다.

/// 첫 장이 이 시간(ms) 안에 안 오면 GDI로 채운다.
pub const FIRST_MS: u64 = 300;
/// 첫 장을 못 찍었을 때 다시 시도하는 간격(ms).
pub const RETRY_MS: u64 = 700;

/// 새 장 없이 이만큼(ms) 지나고 그 뒤 입력이 있었으면 복제가 조용히 죽은 것으로 의심한다.
pub const STALL_MS: u64 = 8_000;
/// 입력이 이 시간(ms) 안에 있었을 때만 의심한다(오래전 입력으로는 안 부른다).
pub const INPUT_WINDOW_MS: u64 = 15_000;
/// 복제를 다시 만든 뒤 다음 재생성까지의 최소 간격(ms).
pub const RECOVER_GAP_MS: u64 = 30_000;
/// 재생성이 안 통하면 간격을 두 배씩 늘리되 이 값(ms)을 넘기지 않는다.
pub const RECOVER_GAP_MAX_MS: u64 = 300_000;

use std::sync::atomic::{AtomicU64, Ordering};

/// 마지막 입력 주입 시각(`lb_os::grab::now_ms` 시계; 0 = 없음). 캡처기가 '입력이 있었나'를 알려고 읽는다.
static LAST_INPUT_MS: AtomicU64 = AtomicU64::new(0);

/// 입력(마우스·키)을 넣었다고 적는다.
pub fn mark_input(now_ms: u64) {
    LAST_INPUT_MS.store(now_ms.max(1), Ordering::Relaxed);
}

/// 마지막 입력 시각(없으면 `None`).
pub fn last_input() -> Option<u64> {
    match LAST_INPUT_MS.load(Ordering::Relaxed) {
        0 => None,
        t => Some(t),
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CaptureWatch {
    /// 마지막으로 새 장(DXGI든 강제든)을 얻은 시각(없으면 감시 시작 시각).
    anchor: u64,
    got_any: bool,
    last_force: Option<u64>,
    /// 마지막으로 복제를 다시 만든 시각.
    last_recover: Option<u64>,
    /// 지금 요구하는 재생성 최소 간격(ms).
    gap: u64,
}

impl CaptureWatch {
    pub fn new(now_ms: u64) -> Self {
        CaptureWatch {
            anchor: now_ms,
            got_any: false,
            last_force: None,
            last_recover: None,
            gap: RECOVER_GAP_MS,
        }
    }

    /// 복제 객체를 다시 만들었을 때: 처음부터 다시 센다(첫 장 규칙이 다시 적용). 재생성 기록(간격)은 이어 간다.
    pub fn reset(&mut self, now_ms: u64) {
        let (lr, gap) = (self.last_recover, self.gap);
        *self = CaptureWatch::new(now_ms);
        self.last_recover = lr;
        self.gap = gap;
    }

    /// DXGI가 새 장을 줬다.
    pub fn on_new(&mut self, now_ms: u64) {
        self.anchor = now_ms;
        self.got_any = true;
        self.last_force = None;
        // 재생성 직후 곧바로 오는 첫 장은 '회복 성공'의 증거가 아니다(정지 화면이면 새 복제는 늘 첫 장을 준다): 한참 뒤의 장일 때만 간격을 되돌린다.
        if self
            .last_recover
            .is_none_or(|t| now_ms.saturating_sub(t) >= 4 * RECOVER_GAP_MS)
        {
            self.gap = RECOVER_GAP_MS;
        }
    }

    /// 시간 초과(`Unchanged`)가 났다. '받은 뒤 DXGI가 조용히 멈췄을 가능성'으로 복제를 다시 만들어야 하면 `true`
    /// (부른 쪽이 실제로 다시 만들고 [`Self::reset`] 한다). `last_input`: 마지막 입력 시각.
    /// 조건: 한 장은 받았고, 새 장 없이 [`STALL_MS`] 넘었고, 그 새 장 이후 [`INPUT_WINDOW_MS`] 안에 입력이 있었고, 지난 재생성에서 간격이 지났을 때.
    pub fn should_recover(&mut self, now_ms: u64, last_input: Option<u64>) -> bool {
        if !self.got_any || now_ms.saturating_sub(self.anchor) < STALL_MS {
            return false;
        }
        let Some(inp) = last_input else {
            return false;
        };
        if inp < self.anchor || now_ms.saturating_sub(inp) > INPUT_WINDOW_MS {
            return false;
        }
        if let Some(t) = self.last_recover {
            if now_ms.saturating_sub(t) < self.gap {
                return false;
            }
            // 앞 재생성이 안 통했다(또 멎음): 간격을 늘린다.
            self.gap = (self.gap * 2).min(RECOVER_GAP_MAX_MS);
            if now_ms.saturating_sub(t) < self.gap {
                return false;
            }
        }
        self.last_recover = Some(now_ms);
        true
    }

    /// 아직 한 장도 못 받았는가.
    pub fn needs_first(&self) -> bool {
        !self.got_any
    }

    /// 시간 초과(`Unchanged`)가 났다. 지금 GDI로 한 장 강제로 찍어야 하면 `true`(찍은 결과는 [`Self::forced`]로 알린다).
    pub fn should_force(&self, now_ms: u64) -> bool {
        let since_last = self.last_force.map(|t| now_ms.saturating_sub(t));
        if !self.got_any {
            return now_ms.saturating_sub(self.anchor) >= FIRST_MS
                && match since_last {
                    Some(s) => s >= RETRY_MS,
                    None => true,
                };
        }
        false
    }

    /// 강제로 찍어 봤다. `got`: 쓸 수 있는 장을 얻었는가. 얻었으면 첫 장 규칙은 끝나고, 못 얻었으면 곧 다시 시도한다.
    pub fn forced(&mut self, now_ms: u64, got: bool) {
        if got {
            self.got_any = true;
            self.anchor = now_ms;
            self.last_force = None;
        } else {
            self.last_force = Some(now_ms);
        }
    }
}

/// 마지막 조작이 이 시간(ms) 안일 때만 GDI로 대조한다.
pub const PROBE_INPUT_MS: u64 = 3_000;
/// 새 장이 이만큼(ms) 없어야 대조하고, 대조 사이도 이만큼 띄운다.
pub const PROBE_GAP_MS: u64 = 600;

/// 'DXGI는 안 바뀌었다는데 GDI로 찍으면 바뀌어 있다'를 잡는 상태기계(모든 창을 내리는 등 화면 합성 방식이 바뀐 뒤 복제가 조용히 멈추는 경우).
/// DXGI 장과 GDI 장은 서로 달라 비교할 수 없으므로 **GDI끼리** 비교한다. 새 DXGI 장 없이 처음 본 GDI 모습을 기준으로 두고,
/// 두 번 연달아 기준과 다르면 멈춘 것으로 본다(한 번은 DXGI가 곧 따라올 수 있는 순간 차이).
#[derive(Debug, Default)]
pub struct StaleProbe {
    base: Option<u64>,
    differed: bool,
    /// 마지막 새 장 또는 대조 시각.
    at: u64,
}

impl StaleProbe {
    /// DXGI가 새 장을 줬다(기준을 버린다).
    pub fn on_new(&mut self, now_ms: u64) {
        *self = StaleProbe {
            at: now_ms,
            ..StaleProbe::default()
        };
    }

    /// 지금 GDI로 대조할 때인가.
    pub fn due(&mut self, now_ms: u64, last_input: Option<u64>) -> bool {
        let due = last_input.is_some_and(|i| now_ms.saturating_sub(i) <= PROBE_INPUT_MS)
            && now_ms.saturating_sub(self.at) >= PROBE_GAP_MS;
        if due {
            self.at = now_ms;
        }
        due
    }

    /// 대조한 GDI 장의 해시. 멈춘 것으로 판단하면 `true`.
    pub fn observe(&mut self, hash: u64) -> bool {
        match self.base {
            None => {
                self.base = Some(hash);
                false
            }
            Some(b) if b == hash => {
                self.differed = false;
                false
            }
            Some(_) if !self.differed => {
                self.differed = true;
                false
            }
            Some(_) => true,
        }
    }
}

/// 화면 한 장의 간단한 해시(8바이트씩 섞기; 암호용 아님).
pub fn sample_hash(bytes: &[u8]) -> u64 {
    let mut h: u64 = 0xcbf2_9ce4_8422_2325 ^ bytes.len() as u64;
    for c in bytes.chunks(8) {
        let mut w = [0u8; 8];
        w[..c.len()].copy_from_slice(c);
        h = (h ^ u64::from_le_bytes(w)).wrapping_mul(0x9E37_79B9_7F4A_7C15);
        h ^= h >> 29;
    }
    h
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn silent_dxgi_is_detected_only_when_gdi_keeps_differing() {
        let mut p = StaleProbe::default();
        p.on_new(1_000);
        assert!(!p.due(1_200, Some(1_200)), "방금 새 장");
        assert!(!p.due(60_000, Some(1_200)), "조작이 오래전");
        assert!(p.due(2_000, Some(1_900)));
        assert!(!p.observe(1), "첫 모습은 기준");
        assert!(!p.due(2_100, Some(2_100)), "대조 간격");
        assert!(p.due(2_700, Some(2_700)));
        assert!(!p.observe(1), "그대로면 정지 화면");
        assert!(!p.observe(2), "한 번 다른 것은 아직");
        assert!(p.observe(2), "계속 다르면 멈춘 것");
        p.on_new(3_000);
        assert!(!p.observe(5), "새 장이 오면 처음부터");
        assert_ne!(sample_hash(&[1; 16]), sample_hash(&[2; 16]));
    }

    #[test]
    fn first_frame_is_forced_after_300ms_of_nothing() {
        let w = CaptureWatch::new(1_000);
        assert!(!w.should_force(1_100));
        assert!(!w.should_force(1_299));
        assert!(w.should_force(1_300));
    }

    #[test]
    fn failed_first_force_retries_instead_of_giving_up() {
        let mut w = CaptureWatch::new(0);
        assert!(w.should_force(300));
        w.forced(300, false);
        assert!(w.needs_first());
        assert!(!w.should_force(600));
        assert!(w.should_force(300 + RETRY_MS));
        w.forced(300 + RETRY_MS, false);
        assert!(!w.should_force(300 + RETRY_MS + 100));
        assert!(w.should_force(300 + 2 * RETRY_MS));
        w.forced(300 + 2 * RETRY_MS, true);
        assert!(!w.needs_first());
    }

    #[test]
    fn once_a_frame_arrived_gdi_is_never_forced_again() {
        // 회귀: 받은 뒤 2초마다 GDI로 재확인하면 DXGI 장과 달라 검은 오버레이가 번쩍이고 비용이 든다.
        let mut w = CaptureWatch::new(0);
        w.on_new(50);
        assert!(!w.needs_first());
        for t in [300, 2_050, 10_000, 600_000] {
            assert!(!w.should_force(t), "t={t}");
        }
        // 강제로 첫 장을 얻은 경우도 마찬가지.
        let mut w = CaptureWatch::new(0);
        assert!(w.should_force(300));
        w.forced(300, true);
        assert!(!w.should_force(1_000_000));
    }

    #[test]
    fn new_frames_and_reset_restart_first_rule() {
        let mut w = CaptureWatch::new(0);
        for t in (0..10_000).step_by(100) {
            w.on_new(t);
            assert!(!w.should_force(t + 100));
        }
        w.reset(20_000);
        assert!(w.needs_first());
        assert!(!w.should_force(20_100));
        assert!(w.should_force(20_300));
    }

    #[test]
    fn silent_stall_with_recent_input_recovers_once() {
        let mut w = CaptureWatch::new(0);
        w.on_new(1_000);
        // 입력 없이 오래 멈춘 건 정지 화면일 뿐: 안 부른다.
        assert!(!w.should_recover(60_000, None));
        // 입력이 있어도 아직 STALL_MS 전.
        assert!(!w.should_recover(1_000 + STALL_MS - 1, Some(5_000)));
        // 새 장 이전의 입력은 증거가 아니다.
        assert!(!w.should_recover(1_000 + STALL_MS, Some(500)));
        // 너무 오래전 입력도 아니다.
        assert!(!w.should_recover(40_000, Some(5_000)));
        // 새 장 뒤 입력 + 8초 이상 멈춤 → 한 번.
        assert!(w.should_recover(1_000 + STALL_MS, Some(5_000)));
        w.reset(1_000 + STALL_MS);
        assert!(w.needs_first(), "재생성 뒤 첫 장 규칙 재적용");
        // 받기 전에는 부르지 않는다.
        assert!(!w.should_recover(100_000, Some(99_000)));
    }

    #[test]
    fn recovery_is_rate_limited_and_backs_off_on_a_static_desktop() {
        let mut w = CaptureWatch::new(0);
        let mut t = 0u64;
        let mut times = vec![];
        // 정지 데스크톱 + 2초마다 입력, 재생성 직후 첫 장은 오지만 이후 변화 없음.
        w.on_new(t);
        while t < 1_800_000 {
            t += 1_000;
            let inp = Some(t - t % 2_000);
            if w.should_recover(t, inp) {
                times.push(t);
                w.reset(t);
                w.on_new(t); // 새 복제의 첫 장
            }
        }
        assert!(times.len() >= 3);
        for pair in times.windows(2) {
            assert!(pair[1] - pair[0] >= RECOVER_GAP_MS, "{times:?}");
        }
        // 간격이 늘어 30분에 30초 간격(60번)보다 훨씬 적다.
        assert!(times.len() <= 15, "무한 재생성 방지: {}번", times.len());
        let last_gap = times[times.len() - 1] - times[times.len() - 2];
        assert!(last_gap <= RECOVER_GAP_MAX_MS + STALL_MS + 2_000);
    }

    #[test]
    fn real_frames_long_after_a_recovery_reset_the_backoff() {
        let mut w = CaptureWatch::new(0);
        w.on_new(0);
        assert!(w.should_recover(10_000, Some(9_000)));
        w.reset(10_000);
        w.on_new(10_000);
        // 한참 뒤 정상 장이 오면 기본 간격으로 돌아간다.
        w.on_new(10_000 + 4 * RECOVER_GAP_MS);
        assert_eq!(w.gap, RECOVER_GAP_MS);
    }
}
