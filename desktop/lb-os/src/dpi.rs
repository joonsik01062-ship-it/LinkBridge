//! DPI 인식(모니터별 v2). 인식이 없으면 윈도가 좌표·화면 크기를 배율만큼 줄여서 알려 준다
//! (1920×1080·125% → 1536×864): 캡처가 작아져 흐려지고 마우스 좌표도 어긋난다.
//! 창 라이브러리(tao)도 켜지만, 앱 시작에 먼저 직접 켜고 캡처·입력 스레드에도 건다. 실제 상태는 진단 줄에 보인다.

#[cfg(windows)]
mod imp {
    use std::ffi::c_void;

    type Ctx = *mut c_void;
    const PER_MONITOR_AWARE: isize = -3;
    const PER_MONITOR_AWARE_V2: isize = -4;

    #[link(name = "user32")]
    extern "system" {
        fn SetProcessDpiAwarenessContext(c: Ctx) -> i32;
        fn SetThreadDpiAwarenessContext(c: Ctx) -> Ctx;
        fn GetThreadDpiAwarenessContext() -> Ctx;
        fn AreDpiAwarenessContextsEqual(a: Ctx, b: Ctx) -> i32;
        fn GetDpiForSystem() -> u32;
        fn GetDpiForWindow(h: Ctx) -> u32;
    }

    /// 프로세스 전체를 모니터별 v2 인식으로. 이미 정해졌으면 윈도가 거절한다(해 없음).
    pub fn make_process_aware() -> bool {
        // SAFETY: 정해진 상수 값 하나를 넘긴다.
        unsafe { SetProcessDpiAwarenessContext(PER_MONITOR_AWARE_V2 as Ctx) != 0 }
    }

    /// 지금 스레드를 모니터별 v2 인식으로(프로세스 설정이 다르게 굳었어도 이 스레드의 좌표는 실제 픽셀이 된다).
    pub fn make_thread_aware() {
        // SAFETY: 정해진 상수 값 하나를 넘기고 이전 값은 쓰지 않는다.
        unsafe {
            SetThreadDpiAwarenessContext(PER_MONITOR_AWARE_V2 as Ctx);
        }
    }

    /// 그 창이 놓인 화면의 배율(96 = 100%).
    pub fn of_window(id: u64) -> u32 {
        // SAFETY: 창 번호 값만 넘긴다. 없는 창이면 0을 준다.
        match unsafe { GetDpiForWindow(id as usize as Ctx) } {
            0 => 96,
            d => d,
        }
    }

    /// 지금 스레드의 인식 상태와 시스템 배율(%)을 한 줄로.
    pub fn describe() -> String {
        // SAFETY: 조회 호출뿐이다.
        unsafe {
            let cur = GetThreadDpiAwarenessContext();
            let is = |v: isize| AreDpiAwarenessContextsEqual(cur, v as Ctx) != 0;
            let name = if is(PER_MONITOR_AWARE_V2) {
                "모니터별v2"
            } else if is(PER_MONITOR_AWARE) {
                "모니터별"
            } else if is(-2) {
                "시스템"
            } else {
                "없음(크기가 줄어 보임)"
            };
            format!("DPI 인식 {name} · 배율 {}%", GetDpiForSystem() * 100 / 96)
        }
    }
}

#[cfg(windows)]
pub use imp::{describe, make_process_aware, make_thread_aware, of_window};

#[cfg(not(windows))]
pub fn make_process_aware() -> bool {
    false
}
#[cfg(not(windows))]
pub fn make_thread_aware() {}
#[cfg(not(windows))]
pub fn describe() -> String {
    String::new()
}
