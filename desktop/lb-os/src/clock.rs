//! 조건 예약(제작팀 Z)용 측정: 지역 시각(시·분)과 전체 CPU 시간. 이 크레이트만 `unsafe`를 쓴다.
//! CPU 시간은 Windows만(그 밖에는 `None`). 지역 시각은 Windows(GetLocalTime)와 유닉스(localtime_r)에서 된다.

/// 지역 시각 중 하루 안의 위치.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct LocalTime {
    pub hour: u8,
    pub minute: u8,
    pub second: u8,
}

/// CPU 누적 시간(100나노초 단위). `total`은 `idle`을 포함한 전체.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct CpuTimes {
    pub idle: u64,
    pub total: u64,
}

#[cfg(windows)]
pub fn local_time() -> Option<LocalTime> {
    #[repr(C)]
    #[derive(Default)]
    struct SystemTime {
        year: u16,
        month: u16,
        dow: u16,
        day: u16,
        hour: u16,
        minute: u16,
        second: u16,
        ms: u16,
    }
    #[link(name = "kernel32")]
    extern "system" {
        fn GetLocalTime(t: *mut SystemTime);
    }
    let mut t = SystemTime::default();
    // SAFETY: 지역 구조체의 포인터만 넘긴다.
    unsafe { GetLocalTime(&mut t) };
    (t.hour < 24 && t.minute < 60).then_some(LocalTime {
        hour: t.hour as u8,
        minute: t.minute as u8,
        second: t.second.min(59) as u8,
    })
}

#[cfg(all(unix, not(windows)))]
pub fn local_time() -> Option<LocalTime> {
    #[repr(C)]
    struct Tm {
        sec: i32,
        min: i32,
        hour: i32,
        mday: i32,
        mon: i32,
        year: i32,
        wday: i32,
        yday: i32,
        isdst: i32,
        gmtoff: std::ffi::c_long,
        zone: *const std::ffi::c_char,
    }
    extern "C" {
        fn time(t: *mut i64) -> i64;
        fn localtime_r(t: *const i64, out: *mut Tm) -> *mut Tm;
    }
    let mut tm = Tm {
        sec: 0,
        min: 0,
        hour: 0,
        mday: 0,
        mon: 0,
        year: 0,
        wday: 0,
        yday: 0,
        isdst: 0,
        gmtoff: 0,
        zone: std::ptr::null(),
    };
    // SAFETY: 지역 값의 포인터만 넘기고, localtime_r은 스레드 안전하다.
    let ok = unsafe {
        let t = time(std::ptr::null_mut());
        !localtime_r(&t, &mut tm).is_null()
    };
    ((0..24).contains(&tm.hour) && (0..60).contains(&tm.min) && ok).then_some(LocalTime {
        hour: tm.hour as u8,
        minute: tm.min as u8,
        second: tm.sec.clamp(0, 59) as u8,
    })
}

#[cfg(not(any(windows, unix)))]
pub fn local_time() -> Option<LocalTime> {
    None
}

#[cfg(windows)]
pub fn cpu_times() -> Option<CpuTimes> {
    #[repr(C)]
    #[derive(Default, Clone, Copy)]
    struct Ft {
        low: u32,
        high: u32,
    }
    #[link(name = "kernel32")]
    extern "system" {
        fn GetSystemTimes(idle: *mut Ft, kernel: *mut Ft, user: *mut Ft) -> i32;
    }
    let f = |x: Ft| (u64::from(x.high) << 32) | u64::from(x.low);
    let (mut i, mut k, mut u) = (Ft::default(), Ft::default(), Ft::default());
    // SAFETY: 지역 구조체의 포인터만 넘긴다.
    if unsafe { GetSystemTimes(&mut i, &mut k, &mut u) } == 0 {
        return None;
    }
    // 커널 시간에는 유휴 시간이 들어 있다.
    Some(CpuTimes {
        idle: f(i),
        total: f(k).saturating_add(f(u)),
    })
}

#[cfg(not(windows))]
pub fn cpu_times() -> Option<CpuTimes> {
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn local_time_is_in_range() {
        if let Some(t) = local_time() {
            assert!(t.hour < 24 && t.minute < 60 && t.second < 60);
        }
    }
}
