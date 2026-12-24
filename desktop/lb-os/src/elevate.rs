//! 관리자 권한으로 다시 시작(Windows만). 윈도는 낮은 권한 프로그램의 입력을 관리자 권한 창에 넣지 못하게 막는다(UIPI).

#[cfg(windows)]
mod imp {
    use std::ffi::c_void;

    #[link(name = "shell32")]
    extern "system" {
        fn ShellExecuteW(
            hwnd: *mut c_void,
            op: *const u16,
            file: *const u16,
            params: *const u16,
            dir: *const u16,
            show: i32,
        ) -> isize;
    }
    #[link(name = "ole32")]
    extern "system" {
        fn CoInitializeEx(reserved: *mut c_void, model: u32) -> i32;
        fn CoUninitialize();
    }
    #[link(name = "kernel32")]
    extern "system" {
        fn OpenProcess(access: u32, inherit: i32, pid: u32) -> *mut c_void;
        fn WaitForSingleObject(h: *mut c_void, ms: u32) -> u32;
        fn CloseHandle(h: *mut c_void) -> i32;
    }

    /// 지금 실행 파일을 관리자 권한(UAC 확인)으로 새로 켠다. 사용자가 거절하면 `Err`.
    pub fn run_as_admin(args: &str) -> Result<(), String> {
        use std::os::windows::ffi::OsStrExt;
        let exe = std::env::current_exe().map_err(|_| "실행 파일을 찾지 못했어요.".to_string())?;
        let file: Vec<u16> = exe.as_os_str().encode_wide().chain(Some(0)).collect();
        let op: Vec<u16> = "runas\0".encode_utf16().collect();
        let params: Vec<u16> = args.encode_utf16().chain(Some(0)).collect();
        // SAFETY: 모두 NUL 로 끝나는 문자열이고 호출 동안 살아 있다. COM 초기화는 성공했을 때만 되돌린다.
        let code = unsafe {
            let hr = CoInitializeEx(std::ptr::null_mut(), 0x2 | 0x4);
            let code = ShellExecuteW(
                std::ptr::null_mut(),
                op.as_ptr(),
                file.as_ptr(),
                params.as_ptr(),
                std::ptr::null(),
                1,
            );
            if hr >= 0 {
                CoUninitialize();
            }
            code
        };
        if code > 32 {
            Ok(())
        } else {
            Err("관리자 확인 창에서 [예]를 누르지 않았거나 윈도가 막았어요.".into())
        }
    }

    /// `pid` 프로세스가 끝날 때까지(최대 `ms`) 기다린다. 열 수 없으면(이미 끝남) 바로 돌아온다.
    pub fn wait_exit(pid: u32, ms: u32) {
        const SYNCHRONIZE: u32 = 0x0010_0000;
        // SAFETY: 연 핸들은 닫는다.
        unsafe {
            let h = OpenProcess(SYNCHRONIZE, 0, pid);
            if !h.is_null() {
                WaitForSingleObject(h, ms);
                CloseHandle(h);
            }
        }
    }
}

#[cfg(windows)]
pub use imp::{run_as_admin, wait_exit};

#[cfg(not(windows))]
pub fn run_as_admin(_args: &str) -> Result<(), String> {
    Err("Windows에서만 쓸 수 있어요.".into())
}
#[cfg(not(windows))]
pub fn wait_exit(_pid: u32, _ms: u32) {}
