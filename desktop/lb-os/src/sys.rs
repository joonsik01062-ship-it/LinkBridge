//! 노트북 지킴이·상태 기능용 OS 조회(제작팀 B): 전원 상태, 화면 잠금, 실행 중인 프로그램 목록, 프로그램 닫기·종료.
//! Windows만 구현했다. 다른 OS는 빈 값/`None`/`false`(맥은 미구현; docs/제작-지킴이상태.md). `unsafe`는 이 크레이트 안에만 둔다.

/// 전원 상태.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct PowerStatus {
    /// 배터리 잔량 0~100. 배터리가 없거나 모르면 `None`.
    pub percent: Option<u8>,
    /// 전원선(AC)이 꽂혀 있는가. 모르면 `None`.
    pub ac: Option<bool>,
    /// 충전 중인가.
    pub charging: bool,
}

/// 실행 중인 프로세스 하나.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ProcInfo {
    pub pid: u32,
    /// 실행 파일 이름(원래 대소문자 그대로, 경로 없음).
    pub name: String,
    /// 작업 집합(메모리) KB. 못 읽으면 0.
    pub mem_kb: u64,
    /// 지금까지 쓴 CPU 시간(커널+사용자, 100나노초 단위). 못 읽으면 0.
    pub cpu_100ns: u64,
}

#[cfg(windows)]
pub use imp::{
    close_process_windows, list_processes, lock_workstation, power_status, terminate_process,
};

#[cfg(not(windows))]
pub fn power_status() -> Option<PowerStatus> {
    None
}
#[cfg(not(windows))]
pub fn lock_workstation() -> bool {
    false
}
#[cfg(not(windows))]
pub fn list_processes() -> Vec<ProcInfo> {
    Vec::new()
}
/// 그 프로세스의 보이는 창에 "닫기"를 요청한 창 수.
#[cfg(not(windows))]
pub fn close_process_windows(_pid: u32) -> usize {
    0
}
#[cfg(not(windows))]
pub fn terminate_process(_pid: u32) -> bool {
    false
}

#[cfg(windows)]
mod imp {
    use super::{PowerStatus, ProcInfo};
    use std::ffi::c_void;

    type Hwnd = *mut c_void;
    type Handle = *mut c_void;

    #[repr(C)]
    struct SysPower {
        ac_line: u8,
        battery_flag: u8,
        battery_percent: u8,
        system_flag: u8,
        life_time: u32,
        full_life_time: u32,
    }

    #[repr(C)]
    struct ProcEntry {
        size: u32,
        usage: u32,
        pid: u32,
        heap: usize,
        module: u32,
        threads: u32,
        parent: u32,
        pri: i32,
        flags: u32,
        exe: [u16; 260],
    }

    #[repr(C)]
    #[derive(Clone, Copy, Default)]
    struct FileTime {
        low: u32,
        high: u32,
    }

    #[repr(C)]
    struct MemCounters {
        cb: u32,
        page_faults: u32,
        peak_ws: usize,
        ws: usize,
        quota_peak_paged: usize,
        quota_paged: usize,
        quota_peak_nonpaged: usize,
        quota_nonpaged: usize,
        pagefile: usize,
        peak_pagefile: usize,
    }

    type EnumWindowsProc = unsafe extern "system" fn(Hwnd, isize) -> i32;

    #[link(name = "kernel32")]
    extern "system" {
        fn GetSystemPowerStatus(s: *mut SysPower) -> i32;
        fn CreateToolhelp32Snapshot(flags: u32, pid: u32) -> Handle;
        fn Process32FirstW(h: Handle, e: *mut ProcEntry) -> i32;
        fn Process32NextW(h: Handle, e: *mut ProcEntry) -> i32;
        fn OpenProcess(access: u32, inherit: i32, pid: u32) -> Handle;
        fn CloseHandle(h: Handle) -> i32;
        fn GetProcessTimes(
            h: Handle,
            create: *mut FileTime,
            exit: *mut FileTime,
            kernel: *mut FileTime,
            user: *mut FileTime,
        ) -> i32;
        fn K32GetProcessMemoryInfo(h: Handle, c: *mut MemCounters, cb: u32) -> i32;
        fn TerminateProcess(h: Handle, code: u32) -> i32;
    }
    #[link(name = "user32")]
    extern "system" {
        fn LockWorkStation() -> i32;
        fn EnumWindows(cb: EnumWindowsProc, lparam: isize) -> i32;
        fn GetWindowThreadProcessId(h: Hwnd, pid: *mut u32) -> u32;
        fn IsWindowVisible(h: Hwnd) -> i32;
        fn GetWindow(h: Hwnd, cmd: u32) -> Hwnd;
        fn PostMessageW(h: Hwnd, msg: u32, w: usize, l: isize) -> i32;
    }

    const TH32CS_SNAPPROCESS: u32 = 2;
    const PROCESS_TERMINATE: u32 = 0x0001;
    const PROCESS_QUERY_LIMITED_INFORMATION: u32 = 0x1000;
    const GW_OWNER: u32 = 4;
    const WM_CLOSE: u32 = 0x0010;
    const MAX_PROCS: usize = 3000;

    pub fn power_status() -> Option<PowerStatus> {
        let mut s = SysPower {
            ac_line: 255,
            battery_flag: 255,
            battery_percent: 255,
            system_flag: 0,
            life_time: 0,
            full_life_time: 0,
        };
        // SAFETY: 지역 구조체의 포인터만 넘긴다.
        if unsafe { GetSystemPowerStatus(&mut s) } == 0 {
            return None;
        }
        let no_battery = s.battery_flag != 255 && s.battery_flag & 128 != 0;
        let percent = if no_battery || s.battery_percent > 100 {
            None
        } else {
            Some(s.battery_percent)
        };
        let ac = match s.ac_line {
            0 => Some(false),
            1 => Some(true),
            _ => None,
        };
        Some(PowerStatus {
            percent,
            ac,
            charging: s.battery_flag != 255 && s.battery_flag & 8 != 0,
        })
    }

    pub fn lock_workstation() -> bool {
        // SAFETY: 인자 없는 호출.
        unsafe { LockWorkStation() != 0 }
    }

    fn ft(f: FileTime) -> u64 {
        (u64::from(f.high) << 32) | u64::from(f.low)
    }

    /// 보이는 프로세스의 메모리·CPU 시간을 읽는다(못 열면 0).
    fn usage_of(pid: u32) -> (u64, u64) {
        // SAFETY: 지역 구조체만 넘기고, 연 핸들은 반드시 닫는다.
        unsafe {
            let h = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, 0, pid);
            if h.is_null() {
                return (0, 0);
            }
            let (mut c, mut e, mut k, mut u) = (
                FileTime::default(),
                FileTime::default(),
                FileTime::default(),
                FileTime::default(),
            );
            let cpu = if GetProcessTimes(h, &mut c, &mut e, &mut k, &mut u) != 0 {
                ft(k).saturating_add(ft(u))
            } else {
                0
            };
            let mut m = MemCounters {
                cb: std::mem::size_of::<MemCounters>() as u32,
                page_faults: 0,
                peak_ws: 0,
                ws: 0,
                quota_peak_paged: 0,
                quota_paged: 0,
                quota_peak_nonpaged: 0,
                quota_nonpaged: 0,
                pagefile: 0,
                peak_pagefile: 0,
            };
            let mem = if K32GetProcessMemoryInfo(h, &mut m, m.cb) != 0 {
                (m.ws / 1024) as u64
            } else {
                0
            };
            CloseHandle(h);
            (mem, cpu)
        }
    }

    pub fn list_processes() -> Vec<ProcInfo> {
        let mut out = Vec::new();
        // SAFETY: 스냅샷 핸들은 끝에 닫고, 지역 구조체만 넘긴다.
        unsafe {
            let snap = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0);
            if snap.is_null() || snap as isize == -1 {
                return out;
            }
            let mut e = ProcEntry {
                size: std::mem::size_of::<ProcEntry>() as u32,
                usage: 0,
                pid: 0,
                heap: 0,
                module: 0,
                threads: 0,
                parent: 0,
                pri: 0,
                flags: 0,
                exe: [0; 260],
            };
            let mut ok = Process32FirstW(snap, &mut e) != 0;
            while ok && out.len() < MAX_PROCS {
                let n = e.exe.iter().position(|&c| c == 0).unwrap_or(e.exe.len());
                let name = String::from_utf16_lossy(&e.exe[..n]);
                if e.pid != 0 {
                    let (mem_kb, cpu_100ns) = usage_of(e.pid);
                    out.push(ProcInfo {
                        pid: e.pid,
                        name,
                        mem_kb,
                        cpu_100ns,
                    });
                }
                ok = Process32NextW(snap, &mut e) != 0;
            }
            CloseHandle(snap);
        }
        out
    }

    struct Closer {
        pid: u32,
        n: usize,
    }

    unsafe extern "system" fn on_close(h: Hwnd, lparam: isize) -> i32 {
        // SAFETY: lparam 은 `close_process_windows`가 넘긴 살아 있는 `Closer`의 주소다.
        let c = &mut *(lparam as *mut Closer);
        let mut pid = 0u32;
        GetWindowThreadProcessId(h, &mut pid);
        if pid == c.pid
            && IsWindowVisible(h) != 0
            && GetWindow(h, GW_OWNER).is_null()
            && PostMessageW(h, WM_CLOSE, 0, 0) != 0
        {
            c.n += 1;
        }
        1
    }

    pub fn close_process_windows(pid: u32) -> usize {
        if crate::winfo::beyond_user(pid) {
            return 0;
        }
        let mut c = Closer { pid, n: 0 };
        // SAFETY: `Closer`는 이 함수가 끝날 때까지 살아 있고, EnumWindows는 콜백을 동기로만 부른다.
        unsafe {
            EnumWindows(on_close, &mut c as *mut Closer as isize);
        }
        c.n
    }

    pub fn terminate_process(pid: u32) -> bool {
        if crate::winfo::beyond_user(pid) {
            return false;
        }
        // SAFETY: 연 핸들은 반드시 닫는다.
        unsafe {
            let h = OpenProcess(PROCESS_TERMINATE, 0, pid);
            if h.is_null() {
                return false;
            }
            let ok = TerminateProcess(h, 1) != 0;
            CloseHandle(h);
            ok
        }
    }
}
