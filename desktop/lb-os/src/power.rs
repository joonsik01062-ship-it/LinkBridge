//! 창이 숨겨진 뒤에도 화면 보내기가 느려지지 않게 하는 전원·타이머 설정(Windows만 실제 동작).
//!
//! Windows 11 은 보이는 창이 없는 프로세스를 '효율 모드(EcoQoS)'로 보내 스레드를 낮은 클록·효율 코어에 몰고,
//! 타이머 해상도 요청(`timeBeginPeriod`)도 무시한다. 창을 닫아 트레이로 숨기면 3ms 간격 커서 스레드·캡처 스레드가
//! 15ms 이상으로 늘어져 폰의 마우스가 뚝뚝 끊기거나 멈춘 것처럼 보인다.
//! 그래서 (1) 앱 시작에 제한을 끄고([`disable_throttle`]), (2) 화면 세션 동안 타이머 1ms·우선순위 한 단계 올림([`boost`])을 건다.

/// 겹쳐 쓰는 세션 수를 세어 '처음 켤 때'와 '마지막으로 끌 때'만 알려 준다(순수 로직).
#[derive(Debug, Default)]
pub struct Refs {
    n: u32,
}

impl Refs {
    pub const fn new() -> Self {
        Refs { n: 0 }
    }
    /// 하나 늘린다. 처음이면 `true`(이때 실제로 켠다).
    pub fn acquire(&mut self) -> bool {
        self.n += 1;
        self.n == 1
    }
    /// 하나 줄인다. 마지막이면 `true`(이때 실제로 되돌린다). 짝 없는 호출은 무시(`false`).
    pub fn release(&mut self) -> bool {
        if self.n == 0 {
            return false;
        }
        self.n -= 1;
        self.n == 0
    }
    pub fn count(&self) -> u32 {
        self.n
    }
}

/// 보통 우선순위일 때만 한 단계 올린다(이미 높거나 낮게 정해 둔 것은 건드리지 않는다). 올릴 값을 돌려준다.
pub fn raised_priority(current: u32) -> Option<u32> {
    const NORMAL: u32 = 0x20;
    const ABOVE_NORMAL: u32 = 0x8000;
    (current == NORMAL).then_some(ABOVE_NORMAL)
}

/// 전원 제한 해제용 구조체 값: (ControlMask, StateMask). 실행 속도·타이머 해상도 두 항목을 우리가 제어하고, 상태는 0(= 제한 안 함).
pub const fn throttle_off_masks() -> (u32, u32) {
    const EXECUTION_SPEED: u32 = 0x1;
    const IGNORE_TIMER_RESOLUTION: u32 = 0x4;
    (EXECUTION_SPEED | IGNORE_TIMER_RESOLUTION, 0)
}

#[cfg(windows)]
mod imp {
    use super::{raised_priority, throttle_off_masks, Refs};
    use std::ffi::c_void;
    use std::sync::Mutex;

    #[repr(C)]
    struct PowerThrottlingState {
        version: u32,
        control_mask: u32,
        state_mask: u32,
    }

    #[link(name = "kernel32")]
    extern "system" {
        fn GetCurrentProcess() -> *mut c_void;
        fn SetProcessInformation(
            process: *mut c_void,
            class: i32,
            info: *const c_void,
            size: u32,
        ) -> i32;
        fn GetPriorityClass(process: *mut c_void) -> u32;
        fn SetPriorityClass(process: *mut c_void, class: u32) -> i32;
    }
    #[link(name = "winmm")]
    extern "system" {
        fn timeBeginPeriod(ms: u32) -> u32;
        fn timeEndPeriod(ms: u32) -> u32;
    }

    const PROCESS_POWER_THROTTLING: i32 = 4;
    const POWER_THROTTLING_VERSION: u32 = 1;

    /// 이 프로세스의 전원 제한(EcoQoS)·타이머 해상도 무시를 끈다. 성공하면 `true`(Windows 10 1709 이전 등은 `false`).
    pub fn disable_throttle() -> bool {
        let (control_mask, state_mask) = throttle_off_masks();
        let st = PowerThrottlingState {
            version: POWER_THROTTLING_VERSION,
            control_mask,
            state_mask,
        };
        // SAFETY: GetCurrentProcess 는 해제가 필요 없는 가짜 핸들을 돌려준다. st 는 이 호출 동안 살아 있는 지역 구조체이고
        // 크기는 구조체 실제 크기와 같다. 시스템은 값을 읽기만 한다.
        unsafe {
            SetProcessInformation(
                GetCurrentProcess(),
                PROCESS_POWER_THROTTLING,
                std::ptr::addr_of!(st).cast::<c_void>(),
                std::mem::size_of::<PowerThrottlingState>() as u32,
            ) != 0
        }
    }

    struct State {
        refs: Refs,
        prev_priority: Option<u32>,
    }
    static STATE: Mutex<State> = Mutex::new(State {
        refs: Refs::new(),
        prev_priority: None,
    });

    /// 화면 세션 동안 쥐고 있는 손잡이. 놓으면(Drop) 타이머·우선순위를 되돌린다(겹치면 마지막이 놓을 때).
    #[derive(Debug)]
    pub struct Boost(());

    /// 전원 제한을 끄고, 타이머 1ms, 보통 우선순위면 ABOVE_NORMAL 로 올린다.
    pub fn boost() -> Boost {
        let mut g = STATE.lock().unwrap_or_else(|e| e.into_inner());
        if g.refs.acquire() {
            disable_throttle();
            // SAFETY: 단순 호출. 짝이 되는 timeEndPeriod(1)은 마지막 손잡이의 Drop 에서.
            unsafe {
                timeBeginPeriod(1);
            }
            // SAFETY: 가짜 핸들(현재 프로세스)에 대한 조회·설정뿐이다.
            unsafe {
                let cur = GetPriorityClass(GetCurrentProcess());
                if let Some(up) = raised_priority(cur) {
                    if SetPriorityClass(GetCurrentProcess(), up) != 0 {
                        g.prev_priority = Some(cur);
                    }
                }
            }
        }
        Boost(())
    }

    impl Drop for Boost {
        fn drop(&mut self) {
            let mut g = STATE.lock().unwrap_or_else(|e| e.into_inner());
            if g.refs.release() {
                // SAFETY: 위 timeBeginPeriod(1)과 같은 값.
                unsafe {
                    timeEndPeriod(1);
                }
                if let Some(prev) = g.prev_priority.take() {
                    // SAFETY: 가짜 핸들에 우리가 바꾸기 전 값을 되돌리는 호출이다.
                    unsafe {
                        SetPriorityClass(GetCurrentProcess(), prev);
                    }
                }
            }
        }
    }
}

#[cfg(windows)]
pub use imp::{boost, disable_throttle, Boost};

/// 화면·절전 유지 요청(`SetThreadExecutionState`). 영상을 틀던 창까지 전부 내리면 모니터가 꺼지거나 절전에 들 수 있어,
/// 폰이 화면을 보는 동안은 켜 둔다. 덮개 닫기·직접 잠금은 막지 않는다.
#[cfg(windows)]
mod awake {
    #[link(name = "kernel32")]
    extern "system" {
        fn SetThreadExecutionState(flags: u32) -> u32;
    }
    const SYSTEM: u32 = 0x1;
    const DISPLAY: u32 = 0x2;
    const CONTINUOUS: u32 = 0x8000_0000;

    /// 만든 스레드에서 버려야 한다(요청이 스레드에 묶인다): 그래서 `Send` 가 아니다.
    pub struct KeepAwake(std::marker::PhantomData<*const ()>);

    impl KeepAwake {
        #[allow(clippy::new_without_default)]
        pub fn new() -> Self {
            // SAFETY: 플래그 값만 넘긴다.
            unsafe {
                SetThreadExecutionState(CONTINUOUS | SYSTEM | DISPLAY);
            }
            KeepAwake(std::marker::PhantomData)
        }
    }

    impl Drop for KeepAwake {
        fn drop(&mut self) {
            // SAFETY: 위 요청을 같은 스레드에서 거둔다.
            unsafe {
                SetThreadExecutionState(CONTINUOUS);
            }
        }
    }

    /// 조작이 들어왔을 때 한 번: 화면·절전 대기 시간을 다시 센다(영상 없는 조작 세션용).
    pub fn poke_display() {
        // SAFETY: 플래그 값만 넘긴다.
        unsafe {
            SetThreadExecutionState(SYSTEM | DISPLAY);
        }
    }
}
#[cfg(windows)]
pub use awake::{poke_display, KeepAwake};

#[cfg(not(windows))]
pub struct KeepAwake(std::marker::PhantomData<*const ()>);
#[cfg(not(windows))]
impl KeepAwake {
    #[allow(clippy::new_without_default)]
    pub fn new() -> Self {
        KeepAwake(std::marker::PhantomData)
    }
}
#[cfg(not(windows))]
pub fn poke_display() {}

/// Windows 가 아니면 할 일이 없다.
#[cfg(not(windows))]
#[derive(Debug)]
pub struct Boost(());
#[cfg(not(windows))]
impl Drop for Boost {
    fn drop(&mut self) {}
}
#[cfg(not(windows))]
pub fn boost() -> Boost {
    Boost(())
}
#[cfg(not(windows))]
pub fn disable_throttle() -> bool {
    false
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn refs_fire_only_on_first_and_last() {
        let mut r = Refs::new();
        assert!(r.acquire());
        assert!(!r.acquire());
        assert!(!r.release());
        assert!(r.release());
        assert!(!r.release(), "짝 없는 release 는 무시");
        assert_eq!(r.count(), 0);
        assert!(r.acquire(), "다시 처음부터");
    }

    #[test]
    fn priority_only_raised_from_normal() {
        assert_eq!(raised_priority(0x20), Some(0x8000));
        assert_eq!(raised_priority(0x8000), None);
        assert_eq!(raised_priority(0x80), None); // HIGH
        assert_eq!(raised_priority(0x40), None); // IDLE
    }

    #[test]
    fn throttle_masks_turn_both_limits_off() {
        let (control, state) = throttle_off_masks();
        assert_eq!(control & 0x1, 0x1);
        assert_eq!(control & 0x4, 0x4);
        assert_eq!(state, 0, "상태 0 = 제한 끔");
    }

    #[test]
    fn boost_guard_is_harmless_off_windows() {
        let a = boost();
        let b = boost();
        drop(a);
        drop(b);
    }
}
