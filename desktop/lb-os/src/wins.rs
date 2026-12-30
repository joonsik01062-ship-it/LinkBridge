//! 창 나누기용 창·모니터 조회와 배치(Windows만 동작, 다른 OS는 빈 목록/`false`).
//! `unsafe`는 이 크레이트의 Windows 구현 안에만 둔다.
use crate::Rect;

/// 열려 있는 최상위 창 하나.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct WinInfo {
    /// 창 번호(HWND 숫자).
    pub id: u64,
    /// 창 제목(최대 120자, 제어 문자는 공백).
    pub title: String,
    /// 실행 파일 이름(소문자, 경로 없이).
    pub exe: String,
    pub rect: Rect,
    pub minimized: bool,
    /// 건드리면 안 되는 관리자급 창인가. 토큰을 읽어 상승이 **확인됐거나**, 토큰을 열 때 접근 거부(관리자 프로세스일 수도, 비관리자 보호 프로세스일 수도 있음)면 `true`
    /// (안전한 쪽: 일괄 저장·배치 복원은 `!elevated` 로 거르므로 이런 창을 건드리지 않는다). 알 수 없으면 `false`.
    pub elevated: bool,
    /// `elevated` 를 토큰으로 **확인했는가**. `false` 면 `elevated` 값은 추측(접근 거부·모름)이므로 폰에 '관리자 창'이라고 알리지 않는다.
    pub elevated_known: bool,
}

/// 모니터 하나의 작업 영역(작업 표시줄을 뺀 영역).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct MonitorArea {
    pub work: Rect,
    pub primary: bool,
}

/// 되돌리기용으로 저장해 두는 창 상태(Windows `WINDOWPLACEMENT`).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Placement {
    pub flags: u32,
    pub show_cmd: u32,
    pub min_pos: (i32, i32),
    pub max_pos: (i32, i32),
    pub normal: Rect,
}

impl Placement {
    /// 숫자 열로 바꾼다(`lb-net`은 이 크레이트를 몰라서 불투명한 숫자 열로 주고받는다).
    pub fn to_vec(&self) -> Vec<i64> {
        vec![
            self.flags as i64,
            self.show_cmd as i64,
            self.min_pos.0 as i64,
            self.min_pos.1 as i64,
            self.max_pos.0 as i64,
            self.max_pos.1 as i64,
            self.normal.left as i64,
            self.normal.top as i64,
            self.normal.right as i64,
            self.normal.bottom as i64,
        ]
    }

    pub fn from_slice(v: &[i64]) -> Option<Placement> {
        if v.len() != 10 {
            return None;
        }
        let i = |k: usize| i32::try_from(v[k]).ok();
        Some(Placement {
            flags: u32::try_from(v[0]).ok()?,
            show_cmd: u32::try_from(v[1]).ok()?,
            min_pos: (i(2)?, i(3)?),
            max_pos: (i(4)?, i(5)?),
            normal: Rect {
                left: i(6)?,
                top: i(7)?,
                right: i(8)?,
                bottom: i(9)?,
            },
        })
    }
}

#[cfg(windows)]
pub use imp::{
    admin_window, close_window, focus_window, get_placement, list_windows, minimize_window,
    monitors, place_window, set_placement, small_windows, window_rect,
};

#[cfg(not(windows))]
pub fn list_windows() -> Vec<WinInfo> {
    Vec::new()
}
#[cfg(not(windows))]
pub fn monitors() -> Vec<MonitorArea> {
    Vec::new()
}
#[cfg(not(windows))]
pub fn place_window(_id: u64, _r: Rect) -> bool {
    false
}
#[cfg(not(windows))]
pub fn small_windows() -> Vec<(u64, bool)> {
    Vec::new()
}
#[cfg(not(windows))]
pub fn minimize_window(_id: u64) -> bool {
    false
}
#[cfg(not(windows))]
pub fn close_window(_id: u64) -> bool {
    false
}
#[cfg(not(windows))]
pub fn admin_window(_id: u64) -> bool {
    false
}
#[cfg(not(windows))]
pub fn focus_window(_id: u64) -> bool {
    false
}
#[cfg(not(windows))]
pub fn window_rect(_id: u64) -> Option<Rect> {
    None
}
#[cfg(not(windows))]
pub fn get_placement(_id: u64) -> Option<Placement> {
    None
}
#[cfg(not(windows))]
pub fn set_placement(_id: u64, _p: &Placement) -> bool {
    false
}

/// 프로세스 권한 확인 결과.
#[cfg(any(windows, test))]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Elev {
    /// 토큰을 읽어 확인했다(참/거짓).
    Confirmed(bool),
    /// 토큰을 열 때 접근 거부: 관리자 프로세스일 수도, 비관리자 보호 프로세스일 수도 있다(확인 못 함).
    Denied,
}

/// 프로세스는 열렸는데 토큰을 못 열었을 때의 판정. 일반 권한이 관리자 프로세스의 토큰을 열면 `ERROR_ACCESS_DENIED`(5)가 흔하다:
/// 상승으로 **확인한 것은 아니므로** [`Elev::Denied`](건드리지 않는 쪽으로만 쓰고 폰에는 '관리자'라고 알리지 않는다). 그 밖의 실패는 알 수 없음(`None`).
#[cfg(any(windows, test))]
fn elevation_from_open_error(err: u32) -> Option<Elev> {
    const ERROR_ACCESS_DENIED: u32 = 5;
    (err == ERROR_ACCESS_DENIED).then_some(Elev::Denied)
}

/// (`elevated`, `elevated_known`) 로 바꾼다.
#[cfg(any(windows, test))]
fn elev_flags(e: Option<Elev>) -> (bool, bool) {
    match e {
        Some(Elev::Confirmed(b)) => (b, true),
        Some(Elev::Denied) => (true, false),
        None => (false, false),
    }
}

#[cfg(windows)]
mod imp {
    use super::{MonitorArea, Placement, WinInfo};
    use crate::Rect;
    use std::ffi::c_void;

    type Hwnd = *mut c_void;
    type Hmonitor = *mut c_void;
    type Hdc = *mut c_void;
    type Handle = *mut c_void;

    #[repr(C)]
    #[derive(Clone, Copy, Default)]
    struct WRect {
        left: i32,
        top: i32,
        right: i32,
        bottom: i32,
    }
    #[repr(C)]
    #[derive(Clone, Copy, Default)]
    struct Pt {
        x: i32,
        y: i32,
    }
    #[repr(C)]
    struct MonInfo {
        cb_size: u32,
        monitor: WRect,
        work: WRect,
        flags: u32,
    }
    #[repr(C)]
    struct WinPlacement {
        length: u32,
        flags: u32,
        show_cmd: u32,
        min_pos: Pt,
        max_pos: Pt,
        normal: WRect,
    }

    type EnumWindowsProc = unsafe extern "system" fn(Hwnd, isize) -> i32;
    type EnumMonitorsProc = unsafe extern "system" fn(Hmonitor, Hdc, *mut WRect, isize) -> i32;

    #[link(name = "user32")]
    extern "system" {
        fn EnumWindows(cb: EnumWindowsProc, lparam: isize) -> i32;
        fn EnumDisplayMonitors(
            hdc: Hdc,
            clip: *const WRect,
            cb: EnumMonitorsProc,
            lparam: isize,
        ) -> i32;
        fn GetMonitorInfoW(m: Hmonitor, info: *mut MonInfo) -> i32;
        fn IsWindow(h: Hwnd) -> i32;
        fn IsWindowVisible(h: Hwnd) -> i32;
        fn IsIconic(h: Hwnd) -> i32;
        fn IsZoomed(h: Hwnd) -> i32;
        fn GetWindow(h: Hwnd, cmd: u32) -> Hwnd;
        fn GetWindowLongW(h: Hwnd, index: i32) -> i32;
        fn GetWindowTextLengthW(h: Hwnd) -> i32;
        fn GetWindowTextW(h: Hwnd, buf: *mut u16, max: i32) -> i32;
        fn GetClassNameW(h: Hwnd, buf: *mut u16, max: i32) -> i32;
        fn GetWindowRect(h: Hwnd, r: *mut WRect) -> i32;
        fn GetWindowThreadProcessId(h: Hwnd, pid: *mut u32) -> u32;
        fn GetWindowPlacement(h: Hwnd, p: *mut WinPlacement) -> i32;
        fn SetWindowPlacement(h: Hwnd, p: *const WinPlacement) -> i32;
        fn SetWindowPos(h: Hwnd, after: Hwnd, x: i32, y: i32, cx: i32, cy: i32, flags: u32) -> i32;
        fn ShowWindow(h: Hwnd, cmd: i32) -> i32;
        fn PostMessageW(h: Hwnd, msg: u32, wparam: usize, lparam: isize) -> i32;
        fn SetForegroundWindow(h: Hwnd) -> i32;
        fn GetForegroundWindow() -> Hwnd;
        fn BringWindowToTop(h: Hwnd) -> i32;
        fn AttachThreadInput(id_attach: u32, id_attach_to: u32, attach: i32) -> i32;
        fn keybd_event(vk: u8, scan: u8, flags: u32, extra: usize);
    }
    #[link(name = "kernel32")]
    extern "system" {
        fn OpenProcess(access: u32, inherit: i32, pid: u32) -> Handle;
        fn QueryFullProcessImageNameW(h: Handle, flags: u32, buf: *mut u16, size: *mut u32) -> i32;
        fn CloseHandle(h: Handle) -> i32;
        fn GetLastError() -> u32;
        fn GetCurrentProcessId() -> u32;
        fn GetCurrentThreadId() -> u32;
    }
    #[link(name = "advapi32")]
    extern "system" {
        fn OpenProcessToken(process: Handle, access: u32, token: *mut Handle) -> i32;
        fn GetTokenInformation(
            token: Handle,
            class: u32,
            info: *mut c_void,
            len: u32,
            ret_len: *mut u32,
        ) -> i32;
    }
    #[repr(C)]
    struct TokenElevation {
        elevated: u32,
    }
    #[link(name = "dwmapi")]
    extern "system" {
        fn DwmGetWindowAttribute(h: Hwnd, attr: u32, out: *mut c_void, size: u32) -> i32;
    }

    const GW_OWNER: u32 = 4;
    const GWL_EXSTYLE: i32 = -20;
    const WS_EX_TOOLWINDOW: i32 = 0x0000_0080;
    const WS_EX_APPWINDOW: i32 = 0x0004_0000;
    const WS_EX_NOACTIVATE: i32 = 0x0800_0000;
    const DWMWA_EXTENDED_FRAME_BOUNDS: u32 = 9;
    const DWMWA_CLOAKED: u32 = 14;
    const VK_MENU: u8 = 0x12;
    const KEYEVENTF_KEYUP: u32 = 0x0002;
    const WM_CLOSE: u32 = 0x0010;
    const SW_MINIMIZE: i32 = 6;
    const SW_RESTORE: i32 = 9;
    const SWP_NOACTIVATE: u32 = 0x0010;
    const PROCESS_QUERY_LIMITED_INFORMATION: u32 = 0x1000;
    const TOKEN_QUERY: u32 = 0x0008;
    const TOKEN_ELEVATION_CLASS: u32 = 20;
    const MONITORINFOF_PRIMARY: u32 = 1;
    /// 한 번에 모으는 창 수의 안전 상한.
    const MAX_ENUM: usize = 400;

    fn hwnd(id: u64) -> Hwnd {
        id as usize as Hwnd
    }

    fn to_rect(r: WRect) -> Rect {
        Rect {
            left: r.left,
            top: r.top,
            right: r.right,
            bottom: r.bottom,
        }
    }

    fn to_wrect(r: Rect) -> WRect {
        WRect {
            left: r.left,
            top: r.top,
            right: r.right,
            bottom: r.bottom,
        }
    }

    fn wide(buf: &[u16], len: usize) -> String {
        String::from_utf16_lossy(&buf[..len.min(buf.len())])
    }

    fn clean_title(s: &str) -> String {
        s.chars()
            .map(|c| if c.is_control() { ' ' } else { c })
            .take(120)
            .collect()
    }

    fn class_name(h: Hwnd) -> String {
        let mut buf = [0u16; 128];
        // SAFETY: 지역 버퍼와 그 길이만 넘긴다.
        let n = unsafe { GetClassNameW(h, buf.as_mut_ptr(), buf.len() as i32) };
        if n <= 0 {
            String::new()
        } else {
            wide(&buf, n as usize)
        }
    }

    fn title_of(h: Hwnd) -> String {
        // SAFETY: 지역 버퍼와 그 길이만 넘긴다.
        unsafe {
            let len = GetWindowTextLengthW(h);
            if len <= 0 {
                return String::new();
            }
            let mut buf = vec![0u16; (len as usize).min(1000) + 1];
            let n = GetWindowTextW(h, buf.as_mut_ptr(), buf.len() as i32);
            if n <= 0 {
                String::new()
            } else {
                clean_title(&wide(&buf, n as usize))
            }
        }
    }

    fn pid_of(h: Hwnd) -> u32 {
        let mut pid = 0u32;
        // SAFETY: 지역 변수 포인터만 넘긴다.
        unsafe {
            GetWindowThreadProcessId(h, &mut pid);
        }
        pid
    }

    fn exe_of(pid: u32) -> String {
        if pid == 0 {
            return String::new();
        }
        // SAFETY: 지역 버퍼만 넘기고, 연 핸들은 반드시 닫는다.
        unsafe {
            let p = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, 0, pid);
            if p.is_null() {
                return String::new();
            }
            let mut buf = [0u16; 520];
            let mut len = buf.len() as u32;
            let ok = QueryFullProcessImageNameW(p, 0, buf.as_mut_ptr(), &mut len);
            CloseHandle(p);
            if ok == 0 {
                return String::new();
            }
            let path = wide(&buf, len as usize);
            path.rsplit(['\\', '/'])
                .next()
                .map(|s| s.to_ascii_lowercase())
                .unwrap_or_default()
        }
    }

    /// 그 프로세스의 토큰이 상승(관리자)인가. 프로세스를 못 열면 `None`, 토큰 접근 거부면 `Denied`.
    fn process_elevated(pid: u32) -> Option<super::Elev> {
        if pid == 0 {
            return None;
        }
        // SAFETY: 지역 변수 포인터만 넘기고, 연 핸들은 모두 닫는다.
        unsafe {
            let p = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, 0, pid);
            if p.is_null() {
                return None;
            }
            let mut tok: Handle = std::ptr::null_mut();
            if OpenProcessToken(p, TOKEN_QUERY, &mut tok) == 0 {
                let err = GetLastError();
                CloseHandle(p);
                return super::elevation_from_open_error(err);
            }
            let mut e = TokenElevation { elevated: 0 };
            let mut ret = 0u32;
            let ok = GetTokenInformation(
                tok,
                TOKEN_ELEVATION_CLASS,
                &mut e as *mut TokenElevation as *mut c_void,
                std::mem::size_of::<TokenElevation>() as u32,
                &mut ret,
            );
            CloseHandle(tok);
            CloseHandle(p);
            (ok != 0).then_some(super::Elev::Confirmed(e.elevated != 0))
        }
    }

    fn cloaked(h: Hwnd) -> bool {
        let mut v: u32 = 0;
        // SAFETY: 4바이트 지역 변수에 쓴다.
        let hr = unsafe {
            DwmGetWindowAttribute(h, DWMWA_CLOAKED, &mut v as *mut u32 as *mut c_void, 4)
        };
        hr == 0 && v != 0
    }

    struct Collect {
        out: Vec<WinInfo>,
        me: u32,
    }

    unsafe extern "system" fn on_window(h: Hwnd, lparam: isize) -> i32 {
        // SAFETY: lparam 은 `list_windows`가 넘긴 살아 있는 `Collect`의 주소다.
        let c = &mut *(lparam as *mut Collect);
        if c.out.len() >= MAX_ENUM {
            return 0;
        }
        if IsWindowVisible(h) == 0 {
            return 1;
        }
        let ex = GetWindowLongW(h, GWL_EXSTYLE);
        if ex & (WS_EX_TOOLWINDOW | WS_EX_NOACTIVATE) != 0 {
            return 1;
        }
        // 다른 창에 딸린 창(대화상자 등)은 제외한다(작업 표시줄에 따로 뜨는 `APPWINDOW`는 허용).
        if !GetWindow(h, GW_OWNER).is_null() && ex & WS_EX_APPWINDOW == 0 {
            return 1;
        }
        if cloaked(h) {
            return 1; // 다른 가상 데스크톱·정지된 UWP 창
        }
        let class = class_name(h);
        if matches!(
            class.as_str(),
            "Progman"
                | "WorkerW"
                | "Shell_TrayWnd"
                | "Shell_SecondaryTrayWnd"
                | "Windows.UI.Core.CoreWindow"
        ) {
            return 1;
        }
        let title = title_of(h);
        if title.trim().is_empty() {
            return 1;
        }
        let pid = pid_of(h);
        if pid == c.me {
            return 1; // LinkBridge 자기 자신
        }
        let minimized = IsIconic(h) != 0;
        let mut wr = WRect::default();
        if GetWindowRect(h, &mut wr) == 0 {
            return 1;
        }
        if !minimized && (wr.right - wr.left <= 0 || wr.bottom - wr.top <= 0) {
            return 1;
        }
        let rect = if minimized {
            let mut pl = new_placement();
            if GetWindowPlacement(h, &mut pl) != 0 {
                to_rect(pl.normal)
            } else {
                to_rect(wr)
            }
        } else {
            to_rect(wr)
        };
        let (elevated, elevated_known) = super::elev_flags(process_elevated(pid));
        c.out.push(WinInfo {
            id: h as usize as u64,
            title,
            exe: exe_of(pid),
            rect,
            minimized,
            elevated,
            elevated_known,
        });
        1
    }

    const GWL_STYLE: i32 = -16;
    const WS_MINIMIZEBOX: i32 = 0x0002_0000;

    unsafe extern "system" fn on_small(h: Hwnd, lparam: isize) -> i32 {
        // SAFETY: lparam 은 `small_windows`가 넘긴 살아 있는 Vec 의 주소다.
        let out = &mut *(lparam as *mut Vec<(u64, bool, Rect)>);
        if out.len() >= MAX_ENUM
            || IsWindowVisible(h) == 0
            || IsIconic(h) != 0
            || IsZoomed(h) != 0
            || cloaked(h)
            || GetWindowLongW(h, GWL_EXSTYLE) & WS_EX_TOOLWINDOW != 0
            || GetWindowLongW(h, GWL_STYLE) & WS_MINIMIZEBOX == 0
        {
            return 1;
        }
        // 우리 창은 본 창만(답 창·알림은 내리는 것이 아니라 닫힌다).
        let ours = pid_of(h) == GetCurrentProcessId();
        if ours && title_of(h) != "LinkBridge" {
            return 1;
        }
        let mut wr = WRect::default();
        if GetWindowRect(h, &mut wr) != 0 && wr.right > wr.left && wr.bottom > wr.top {
            out.push((h as usize as u64, ours, to_rect(wr)));
        }
        1
    }

    /// 크기를 줄여 둔 작은 창(화면의 1/3 아래)과 우리 본 창: (번호, 우리 것인가).
    pub fn small_windows() -> Vec<(u64, bool)> {
        let mut all: Vec<(u64, bool, Rect)> = Vec::new();
        // SAFETY: Vec 은 이 함수가 끝날 때까지 살아 있고, 콜백은 동기로만 불린다.
        unsafe {
            EnumWindows(on_small, &mut all as *mut Vec<(u64, bool, Rect)> as isize);
        }
        let area = |r: &Rect| i64::from(r.right - r.left) * i64::from(r.bottom - r.top);
        let screens = monitors();
        all.into_iter()
            .filter(|(_, ours, r)| {
                let (x, y) = ((r.left + r.right) / 2, (r.top + r.bottom) / 2);
                let on = screens.iter().find(|m| {
                    x >= m.work.left && x < m.work.right && y >= m.work.top && y < m.work.bottom
                });
                *ours || on.is_some_and(|m| area(r) * 3 < area(&m.work))
            })
            .map(|(id, ours, _)| (id, ours))
            .collect()
    }

    fn new_placement() -> WinPlacement {
        WinPlacement {
            length: std::mem::size_of::<WinPlacement>() as u32,
            flags: 0,
            show_cmd: 0,
            min_pos: Pt::default(),
            max_pos: Pt::default(),
            normal: WRect::default(),
        }
    }

    /// 보이는 최상위 창(위에 있는 것부터). 도구창·숨김·크기 0·LinkBridge·바탕화면/작업 표시줄은 뺀다.
    pub fn list_windows() -> Vec<WinInfo> {
        // SAFETY: `Collect`는 이 함수가 끝날 때까지 살아 있고, EnumWindows는 콜백을 동기로만 부른다.
        unsafe {
            let mut c = Collect {
                out: Vec::new(),
                me: GetCurrentProcessId(),
            };
            EnumWindows(on_window, &mut c as *mut Collect as isize);
            c.out
        }
    }

    unsafe extern "system" fn on_monitor(
        m: Hmonitor,
        _dc: Hdc,
        _r: *mut WRect,
        lparam: isize,
    ) -> i32 {
        // SAFETY: lparam 은 `monitors`가 넘긴 살아 있는 Vec 의 주소다.
        let v = &mut *(lparam as *mut Vec<MonitorArea>);
        let mut mi = MonInfo {
            cb_size: std::mem::size_of::<MonInfo>() as u32,
            monitor: WRect::default(),
            work: WRect::default(),
            flags: 0,
        };
        if GetMonitorInfoW(m, &mut mi) != 0 {
            v.push(MonitorArea {
                work: to_rect(mi.work),
                primary: mi.flags & MONITORINFOF_PRIMARY != 0,
            });
        }
        1
    }

    /// 모니터별 작업 영역. 주 모니터가 맨 앞, 나머지는 왼쪽부터.
    pub fn monitors() -> Vec<MonitorArea> {
        let mut v: Vec<MonitorArea> = Vec::new();
        // SAFETY: `v`는 호출이 끝날 때까지 살아 있고 콜백은 동기로만 불린다.
        unsafe {
            EnumDisplayMonitors(
                std::ptr::null_mut(),
                std::ptr::null(),
                on_monitor,
                &mut v as *mut Vec<MonitorArea> as isize,
            );
        }
        v.sort_by_key(|m| (!m.primary, m.work.left, m.work.top));
        v
    }

    /// 창의 현재(보통 상태) 위치. 없는 창이면 `None`.
    pub fn window_rect(id: u64) -> Option<Rect> {
        let h = hwnd(id);
        // SAFETY: 지역 변수 포인터만 넘긴다.
        unsafe {
            if IsWindow(h) == 0 {
                return None;
            }
            let mut wr = WRect::default();
            if IsIconic(h) != 0 {
                let mut pl = new_placement();
                if GetWindowPlacement(h, &mut pl) == 0 {
                    return None;
                }
                return Some(to_rect(pl.normal));
            }
            if GetWindowRect(h, &mut wr) == 0 {
                return None;
            }
            Some(to_rect(wr))
        }
    }

    /// 창을 `r`(눈에 보이는 테두리 기준)에 맞춘다. 최소화·최대화 상태면 먼저 원래 크기로 복원한다. 실패하면 `false`.
    pub fn place_window(id: u64, r: Rect) -> bool {
        let h = hwnd(id);
        // SAFETY: 지역 변수 포인터만 넘긴다. 없는 창이면 먼저 걸러 낸다.
        unsafe {
            if IsWindow(h) == 0 {
                return false;
            }
            if IsIconic(h) != 0 || IsZoomed(h) != 0 {
                ShowWindow(h, SW_RESTORE);
            }
            // 보이지 않는 그림자 테두리(Windows 10·11)만큼 넓혀서 눈에 보이는 면이 `r`에 맞게 한다.
            let (mut dl, mut dt, mut dr, mut db) = (0, 0, 0, 0);
            let mut win = WRect::default();
            let mut frame = WRect::default();
            if GetWindowRect(h, &mut win) != 0
                && DwmGetWindowAttribute(
                    h,
                    DWMWA_EXTENDED_FRAME_BOUNDS,
                    &mut frame as *mut WRect as *mut c_void,
                    std::mem::size_of::<WRect>() as u32,
                ) == 0
            {
                dl = (frame.left - win.left).clamp(0, 64);
                dt = (frame.top - win.top).clamp(0, 64);
                dr = (win.right - frame.right).clamp(0, 64);
                db = (win.bottom - frame.bottom).clamp(0, 64);
            }
            let x = r.left - dl;
            let y = r.top - dt;
            let w = (r.right - r.left) + dl + dr;
            let hh = (r.bottom - r.top) + dt + db;
            if w <= 0 || hh <= 0 {
                return false;
            }
            SetWindowPos(h, std::ptr::null_mut(), x, y, w, hh, SWP_NOACTIVATE) != 0
        }
    }

    /// 창에 "닫아 달라"(WM_CLOSE)고 정중히 요청한다. 프로그램이 저장 확인을 띄우거나 거절할 수 있고, 강제 종료는 하지 않는다.
    /// 요청을 보냈으면 `true`(실제로 닫혔는지는 알 수 없다). 없는 창이면 `false`.
    pub fn close_window(id: u64) -> bool {
        let h = hwnd(id);
        // SAFETY: 창 번호만 넘긴다. 없는 창이면 먼저 걸러 낸다.
        unsafe {
            let mut pid = 0u32;
            IsWindow(h) != 0
                && GetWindowThreadProcessId(h, &mut pid) != 0
                && !crate::winfo::beyond_user(pid)
                && PostMessageW(h, WM_CLOSE, 0, 0) != 0
        }
    }

    /// 관리자 권한으로 켠(또는 권한을 읽을 수 없는) 프로그램의 창인가. 닫지 못한 까닭을 말할 때 쓴다.
    pub fn admin_window(id: u64) -> bool {
        let h = hwnd(id);
        let mut pid = 0u32;
        // SAFETY: 창 번호와 지역 변수 주소만 넘긴다.
        let found = unsafe { IsWindow(h) != 0 && GetWindowThreadProcessId(h, &mut pid) != 0 };
        found
            && crate::winfo::integrity_of(pid)
                .0
                .is_none_or(|r| r >= 0x3000)
    }

    /// 창을 최소화한다. 실패하면 `false`.
    pub fn minimize_window(id: u64) -> bool {
        let h = hwnd(id);
        // SAFETY: 창 번호만 넘긴다. 없는 창이면 먼저 걸러 낸다.
        unsafe {
            if IsWindow(h) == 0 {
                return false;
            }
            ShowWindow(h, SW_MINIMIZE);
            IsIconic(h) != 0
        }
    }

    /// 창을 맨 앞으로 가져온다(최소화돼 있으면 먼저 복원). 윈도가 다른 프로그램의 앞으로 가져오기를 막으면 `false`.
    pub fn focus_window(id: u64) -> bool {
        let h = hwnd(id);
        // SAFETY: 창 번호만 넘긴다. 없는 창이면 먼저 걸러 낸다.
        unsafe {
            if IsWindow(h) == 0 {
                return false;
            }
            if IsIconic(h) != 0 {
                ShowWindow(h, SW_RESTORE);
            }
            SetForegroundWindow(h);
            if GetForegroundWindow() == h {
                return true;
            }
            // 윈도가 앞으로 가져오기를 막았다: 흔한 우회를 순서대로 시도한다(둘 다 실패하면 false, 부른 쪽이 기존 안내를 보인다).
            // (1) 지금 앞 창의 입력 스레드에 잠깐 붙어서 요청한다.
            let fg = GetForegroundWindow();
            if !fg.is_null() {
                let fg_thread = GetWindowThreadProcessId(fg, std::ptr::null_mut());
                let me = GetCurrentThreadId();
                if fg_thread != 0 && fg_thread != me && AttachThreadInput(me, fg_thread, 1) != 0 {
                    BringWindowToTop(h);
                    SetForegroundWindow(h);
                    AttachThreadInput(me, fg_thread, 0);
                }
            }
            if GetForegroundWindow() == h {
                return true;
            }
            // (2) ALT 키를 한 번 눌렀다 떼면(가짜 입력) 윈도가 "방금 사용자가 입력했다"고 보고 허용하는 경우가 있다.
            keybd_event(VK_MENU, 0, 0, 0);
            keybd_event(VK_MENU, 0, KEYEVENTF_KEYUP, 0);
            SetForegroundWindow(h);
            GetForegroundWindow() == h
        }
    }

    /// 되돌리기용으로 창 상태(위치·최소화·최대화)를 읽는다.
    pub fn get_placement(id: u64) -> Option<Placement> {
        let h = hwnd(id);
        // SAFETY: 지역 변수 포인터만 넘긴다.
        unsafe {
            if IsWindow(h) == 0 {
                return None;
            }
            let mut p = new_placement();
            if GetWindowPlacement(h, &mut p) == 0 {
                return None;
            }
            Some(Placement {
                flags: p.flags,
                show_cmd: p.show_cmd,
                min_pos: (p.min_pos.x, p.min_pos.y),
                max_pos: (p.max_pos.x, p.max_pos.y),
                normal: to_rect(p.normal),
            })
        }
    }

    /// 저장해 둔 창 상태로 되돌린다. 실패하면 `false`.
    pub fn set_placement(id: u64, p: &Placement) -> bool {
        let h = hwnd(id);
        let wp = WinPlacement {
            length: std::mem::size_of::<WinPlacement>() as u32,
            flags: p.flags,
            show_cmd: p.show_cmd,
            min_pos: Pt {
                x: p.min_pos.0,
                y: p.min_pos.1,
            },
            max_pos: Pt {
                x: p.max_pos.0,
                y: p.max_pos.1,
            },
            normal: to_wrect(p.normal),
        };
        // SAFETY: 지역 변수 포인터만 넘긴다. 없는 창이면 먼저 걸러 낸다.
        unsafe { IsWindow(h) != 0 && SetWindowPlacement(h, &wp) != 0 }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn placement_round_trips() {
        let p = Placement {
            flags: 2,
            show_cmd: 3,
            min_pos: (-1, -1),
            max_pos: (-8, -8),
            normal: Rect {
                left: 10,
                top: 20,
                right: 300,
                bottom: 400,
            },
        };
        assert_eq!(Placement::from_slice(&p.to_vec()), Some(p));
        assert_eq!(Placement::from_slice(&[1, 2, 3]), None);
    }

    #[test]
    fn token_access_denied_is_excluded_but_not_reported_as_confirmed() {
        assert_eq!(elevation_from_open_error(5), Some(Elev::Denied));
        // 접근 거부: 거르기용 elevated=true, 폰에 알리는 known=false
        assert_eq!(elev_flags(Some(Elev::Denied)), (true, false));
        assert_eq!(elev_flags(Some(Elev::Confirmed(true))), (true, true));
        assert_eq!(elev_flags(Some(Elev::Confirmed(false))), (false, true));
        assert_eq!(elev_flags(None), (false, false));
        assert_eq!(elevation_from_open_error(87), None);
        assert_eq!(elevation_from_open_error(0), None);
    }

    #[cfg(not(windows))]
    #[test]
    fn stubs_are_empty_off_windows() {
        assert!(list_windows().is_empty() && monitors().is_empty());
        assert!(!place_window(
            1,
            Rect {
                left: 0,
                top: 0,
                right: 1,
                bottom: 1
            }
        ));
        assert!(
            !close_window(1)
                && !minimize_window(1)
                && window_rect(1).is_none()
                && get_placement(1).is_none()
        );
    }
}
