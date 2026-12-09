use crate::{Probe, Rect};
use std::ffi::c_void;

#[repr(C)]
#[derive(Clone, Copy, Default)]
struct Point {
    x: i32,
    y: i32,
}
#[repr(C)]
#[derive(Clone, Copy, Default)]
struct WinRect {
    left: i32,
    top: i32,
    right: i32,
    bottom: i32,
}
#[repr(C)]
struct MonitorInfo {
    cb_size: u32,
    monitor: WinRect,
    work: WinRect,
    flags: u32,
}

type Hwnd = *mut c_void;
type Handle = *mut c_void;
type Hmonitor = *mut c_void;

#[link(name = "user32")]
extern "system" {
    fn GetCursorPos(p: *mut Point) -> i32;
    fn GetAsyncKeyState(vkey: i32) -> i16;
    fn GetForegroundWindow() -> Hwnd;
    fn GetWindowRect(h: Hwnd, r: *mut WinRect) -> i32;
    fn GetWindowThreadProcessId(h: Hwnd, pid: *mut u32) -> u32;
    fn MonitorFromPoint(p: Point, flags: u32) -> Hmonitor;
    fn GetMonitorInfoW(m: Hmonitor, info: *mut MonitorInfo) -> i32;
}
#[link(name = "kernel32")]
extern "system" {
    fn OpenProcess(access: u32, inherit: i32, pid: u32) -> Handle;
    fn QueryFullProcessImageNameW(h: Handle, flags: u32, buf: *mut u16, size: *mut u32) -> i32;
    fn CloseHandle(h: Handle) -> i32;
}

const VK_LBUTTON: i32 = 0x01;
const MONITOR_DEFAULTTONEAREST: u32 = 2;
const PROCESS_QUERY_LIMITED_INFORMATION: u32 = 0x1000;

fn rect(r: WinRect) -> Rect {
    Rect {
        left: r.left,
        top: r.top,
        right: r.right,
        bottom: r.bottom,
    }
}

fn exe_name(hwnd: Hwnd) -> Option<String> {
    // SAFETY: 모든 포인터는 이 함수 안의 지역 변수를 가리키고, 연 핸들은 반드시 닫는다.
    unsafe {
        let mut pid = 0u32;
        GetWindowThreadProcessId(hwnd, &mut pid);
        if pid == 0 {
            return None;
        }
        let h = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, 0, pid);
        if h.is_null() {
            return None;
        }
        let mut buf = [0u16; 520];
        let mut len = buf.len() as u32;
        let ok = QueryFullProcessImageNameW(h, 0, buf.as_mut_ptr(), &mut len);
        CloseHandle(h);
        if ok == 0 {
            return None;
        }
        let path = String::from_utf16_lossy(&buf[..len as usize]);
        path.rsplit(['\\', '/'])
            .next()
            .map(|s| s.to_ascii_lowercase())
    }
}

/// 지금의 마우스·앞 창·모니터. 어느 호출이 실패하면 `None`.
pub fn probe() -> Option<Probe> {
    // SAFETY: Win32 조회 함수에 지역 변수 포인터만 넘긴다.
    unsafe {
        let mut p = Point::default();
        if GetCursorPos(&mut p) == 0 {
            return None;
        }
        let down = (GetAsyncKeyState(VK_LBUTTON) as u16 & 0x8000) != 0;

        let mon = MonitorFromPoint(p, MONITOR_DEFAULTTONEAREST);
        let mut mi = MonitorInfo {
            cb_size: std::mem::size_of::<MonitorInfo>() as u32,
            monitor: WinRect::default(),
            work: WinRect::default(),
            flags: 0,
        };
        if mon.is_null() || GetMonitorInfoW(mon, &mut mi) == 0 {
            return None;
        }
        let fg = GetForegroundWindow();
        let window = if fg.is_null() {
            None
        } else {
            let mut wr = WinRect::default();
            if GetWindowRect(fg, &mut wr) == 0 {
                None
            } else {
                exe_name(fg).map(|n| (rect(wr), n))
            }
        };
        Some(Probe {
            button_down: down,
            cursor_x: p.x,
            cursor_y: p.y,
            window,
            screen: rect(mi.monitor),
        })
    }
}
