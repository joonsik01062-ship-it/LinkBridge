//! 화면 공유 중 윈도 타이머 해상도를 1ms로 올리는 깔개. 기본 15.6ms 간격이면 커서 표본·캡처 박자·입력 읽기가 계단처럼 끊겨 순간이동처럼 보인다.
//! 윈도 밖에서는 아무것도 하지 않는다. 값이 떨어질 때(Drop) 짝이 되는 `timeEndPeriod`를 부른다.

/// 살아 있는 동안 타이머 해상도를 1ms로 유지한다.
pub struct TimerRes {
    on: bool,
}

#[cfg(windows)]
mod sys_win {
    #[link(name = "winmm")]
    extern "system" {
        pub fn timeBeginPeriod(ms: u32) -> u32;
        pub fn timeEndPeriod(ms: u32) -> u32;
    }
}

impl TimerRes {
    pub fn begin() -> Self {
        #[cfg(windows)]
        {
            // SAFETY: 값 하나만 넘기는 호출. 짝이 되는 timeEndPeriod는 Drop에서 같은 값으로 부른다.
            let ok = unsafe { sys_win::timeBeginPeriod(1) } == 0;
            TimerRes { on: ok }
        }
        #[cfg(not(windows))]
        {
            TimerRes { on: false }
        }
    }

    /// 실제로 해상도를 올렸는가(윈도에서 성공했을 때만 참).
    pub fn active(&self) -> bool {
        self.on
    }
}

impl Drop for TimerRes {
    fn drop(&mut self) {
        #[cfg(windows)]
        if self.on {
            // SAFETY: begin 에서 성공한 timeBeginPeriod(1)과 같은 값.
            unsafe {
                sys_win::timeEndPeriod(1);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn begin_and_drop_do_not_panic() {
        let g = TimerRes::begin();
        // 윈도가 아니면 거짓, 윈도면 참: 어느 쪽이든 깨지지 않는다.
        assert_eq!(g.active(), cfg!(windows));
    }
}
