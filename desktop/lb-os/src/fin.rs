//! 완성 라운드용 OS 조각: 남은 디스크 공간(큰 파일 받기 전 확인), 클릭 위치 고르기용 십자 커서(서명 자동 삽입).
//! Windows는 Win32 직접 호출, 그 밖의 OS는 `df`(공간)만 쓰고 커서 바꾸기는 지원하지 않는다.
use std::path::Path;

/// `path`가 놓인 디스크의 남은 바이트(현재 사용자가 쓸 수 있는 만큼). 모르면 `None`.
#[cfg(windows)]
pub fn free_bytes(path: &Path) -> Option<u64> {
    use std::os::windows::ffi::OsStrExt;
    #[link(name = "kernel32")]
    extern "system" {
        fn GetDiskFreeSpaceExW(
            dir: *const u16,
            avail: *mut u64,
            total: *mut u64,
            free: *mut u64,
        ) -> i32;
    }
    let mut wide: Vec<u16> = path.as_os_str().encode_wide().collect();
    wide.push(0);
    let (mut a, mut t, mut f) = (0u64, 0u64, 0u64);
    // SAFETY: wide는 NUL 종료 문자열이고 세 출력은 살아 있는 지역 변수다.
    let ok = unsafe { GetDiskFreeSpaceExW(wide.as_ptr(), &mut a, &mut t, &mut f) };
    (ok != 0).then_some(a)
}

#[cfg(not(windows))]
pub fn free_bytes(path: &Path) -> Option<u64> {
    let out = std::process::Command::new("df")
        .arg("-Pk")
        .arg(path)
        .output()
        .ok()?;
    parse_df(&String::from_utf8_lossy(&out.stdout))
}

/// `df -Pk` 출력의 둘째 줄 넷째 칸(사용 가능 KiB)을 바이트로.
pub fn parse_df(s: &str) -> Option<u64> {
    let line = s.lines().nth(1)?;
    let kib: u64 = line.split_whitespace().nth(3)?.parse().ok()?;
    kib.checked_mul(1024)
}

/// 시스템 커서(화살표·I빔·손)를 십자로 바꾼다. 반드시 [`crosshair_end`]로 되돌린다. Windows만 지원.
#[cfg(windows)]
pub fn crosshair_begin() -> bool {
    #[link(name = "user32")]
    extern "system" {
        fn LoadCursorW(inst: *mut std::ffi::c_void, name: usize) -> *mut std::ffi::c_void;
        fn CopyIcon(h: *mut std::ffi::c_void) -> *mut std::ffi::c_void;
        fn SetSystemCursor(h: *mut std::ffi::c_void, id: u32) -> i32;
    }
    const IDC_CROSS: usize = 32515;
    let mut ok = true;
    for id in [32512u32, 32513, 32649] {
        // SAFETY: 시스템 커서 핸들을 복사해 넘긴다(SetSystemCursor가 복사본의 소유권을 가져간다).
        unsafe {
            let c = LoadCursorW(std::ptr::null_mut(), IDC_CROSS);
            let copy = if c.is_null() { c } else { CopyIcon(c) };
            ok &= !copy.is_null() && SetSystemCursor(copy, id) != 0;
        }
    }
    ok
}

#[cfg(windows)]
pub fn crosshair_end() {
    #[link(name = "user32")]
    extern "system" {
        fn SystemParametersInfoW(action: u32, p1: u32, p2: *mut u8, win_ini: u32) -> i32;
    }
    // SAFETY: SPI_SETCURSORS는 포인터 인자를 쓰지 않는다. 사용자의 원래 커서 설정을 다시 읽어 들인다.
    unsafe {
        SystemParametersInfoW(0x0057, 0, std::ptr::null_mut(), 0);
    }
}

#[cfg(not(windows))]
pub fn crosshair_begin() -> bool {
    false
}

#[cfg(not(windows))]
pub fn crosshair_end() {}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_df_output() {
        let s = "Filesystem 1024-blocks Used Available Capacity Mounted on\n/dev/sda1 1000 400 600 40% /\n";
        assert_eq!(parse_df(s), Some(600 * 1024));
        assert_eq!(parse_df("garbage"), None);
    }

    #[cfg(not(windows))]
    #[test]
    fn free_bytes_of_tmp_is_known() {
        assert!(free_bytes(&std::env::temp_dir()).is_some());
    }
}
