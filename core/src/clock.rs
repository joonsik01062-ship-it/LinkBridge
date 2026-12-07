//! 주입 가능한 시계. 모든 시간은 에포크 밀리초.

pub trait Clock {
    fn now_ms(&self) -> u64;
}

/// 테스트용 수동 시계.
#[derive(Debug, Default)]
pub struct ManualClock {
    now: std::cell::Cell<u64>,
}

impl ManualClock {
    pub fn new(now_ms: u64) -> Self {
        Self {
            now: std::cell::Cell::new(now_ms),
        }
    }
    pub fn set(&self, now_ms: u64) {
        self.now.set(now_ms);
    }
    pub fn advance(&self, ms: u64) {
        self.now.set(self.now.get().saturating_add(ms));
    }
}

impl Clock for ManualClock {
    fn now_ms(&self) -> u64 {
        self.now.get()
    }
}

impl<T: Clock + ?Sized> Clock for &T {
    fn now_ms(&self) -> u64 {
        (**self).now_ms()
    }
}

/// 시스템 시계(기기 시각). 중계 월 판정에는 서버 시각 보정을 호출 측이 더한 시계를 쓴다.
#[derive(Debug, Default, Clone, Copy)]
pub struct SystemClock;

impl Clock for SystemClock {
    fn now_ms(&self) -> u64 {
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_millis() as u64)
            .unwrap_or(0)
    }
}
