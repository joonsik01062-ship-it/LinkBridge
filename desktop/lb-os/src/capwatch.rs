//! 화면 캡처의 '새 화면이 안 올 때' 판단(순수 로직, OS 호출 없음 → 어디서나 시험).
//!
//! DXGI Desktop Duplication은 화면이 안 바뀌면 시간 초과(`Unchanged`)만 돌려준다. 모든 창을 최소화한 정지 데스크톱이나
//! 잠금·UAC 전환 직후처럼 첫 장이 안 오면 폰은 까만 화면을 보게 된다(사용자 보고: "마우스를 한 번 클릭하면 나온다").
//! 이 상태기계는 "지금 GDI로 강제 한 장을 찍어야 하는가"만 정한다:
//! - 아직 한 장도 못 받았으면 [`FIRST_MS`] 뒤부터 [`RETRY_MS`]마다 계속(예전엔 한 번만 시도해, 그 한 번이 실패하면 영영 없었다).
//! - 한 장이라도 받은 뒤에는 GDI로 강제하지 않는다. 예전엔 2초 조용하면 GDI 재확인을 했는데, GDI 장은 DXGI 장과
//!   (커서·오버레이·검은 보호 창 등) 달라 폰에 검은 오버레이가 번쩍이고 매 2초 대용량 비교·복제 비용이 들었다.
//!   DXGI가 끊기면 `Failed` 경로에서 복제를 다시 만든다.
//!
//! 실기기(Windows)에서는 확인하지 못했다: 시각 판단만 시험한다.

/// 첫 장이 이 시간(ms) 안에 안 오면 GDI로 채운다.
pub const FIRST_MS: u64 = 300;
/// 첫 장을 못 찍었을 때 다시 시도하는 간격(ms).
pub const RETRY_MS: u64 = 700;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CaptureWatch {
    /// 마지막으로 새 장(DXGI든 강제든)을 얻은 시각(없으면 감시 시작 시각).
    anchor: u64,
    got_any: bool,
    last_force: Option<u64>,
}

impl CaptureWatch {
    pub fn new(now_ms: u64) -> Self {
        CaptureWatch {
            anchor: now_ms,
            got_any: false,
            last_force: None,
        }
    }

    /// 복제 객체를 다시 만들었을 때: 처음부터 다시 센다(첫 장 규칙이 다시 적용).
    pub fn reset(&mut self, now_ms: u64) {
        *self = CaptureWatch::new(now_ms);
    }

    /// DXGI가 새 장을 줬다.
    pub fn on_new(&mut self, now_ms: u64) {
        self.anchor = now_ms;
        self.got_any = true;
        self.last_force = None;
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

#[cfg(test)]
mod tests {
    use super::*;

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
}
