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
            return crate::winfo::process_name(pid);
        }
        let mut buf = [0u16; 520];
        let mut len = buf.len() as u32;
        let ok = QueryFullProcessImageNameW(h, 0, buf.as_mut_ptr(), &mut len);
        CloseHandle(h);
        if ok == 0 {
            return crate::winfo::process_name(pid);
        }
        let path = String::from_utf16_lossy(&buf[..len as usize]);
        path.rsplit(['\\', '/'])
            .next()
            .map(|s| s.to_ascii_lowercase())
    }
}

/// 키(가상 키 코드)가 지금 눌려 있는가.
pub fn key_down(vk: i32) -> bool {
    // SAFETY: 값 하나를 조회할 뿐이다.
    unsafe { (GetAsyncKeyState(vk) as u16 & 0x8000) != 0 }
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

/// `area` 가운데를 품은(없어졌으면 가장 가까운) 모니터의 **지금** 영역. 창·프로그램은 묻지 않아 가볍다.
pub fn monitor_area(area: (i32, i32, i32, i32)) -> Option<(i32, i32, i32, i32)> {
    // 이 스레드가 배율을 모르면 줄어든 크기를 받아 '바뀌었다'고 잘못 안다.
    crate::dpi::make_thread_aware();
    let (x, y) = crate::held::center_of(area);
    let mut mi = MonitorInfo {
        cb_size: std::mem::size_of::<MonitorInfo>() as u32,
        monitor: WinRect::default(),
        work: WinRect::default(),
        flags: 0,
    };
    // SAFETY: 값과, cb_size를 채운 지역 구조체의 포인터만 넘긴다.
    unsafe {
        let mon = MonitorFromPoint(Point { x, y }, MONITOR_DEFAULTTONEAREST);
        if mon.is_null() || GetMonitorInfoW(mon, &mut mi) == 0 {
            return None;
        }
    }
    Some(tuple(rect(mi.monitor)))
}

fn tuple(r: Rect) -> (i32, i32, i32, i32) {
    (r.left, r.top, r.right - r.left, r.bottom - r.top)
}

// ───────────────────────── 커서 모양·위치(화면 지연 줄이기, 규격 2.40) ─────────────────────────

#[repr(C)]
struct CursorInfoRaw {
    cb_size: u32,
    flags: u32,
    cursor: *mut c_void,
    pt: Point,
}

#[link(name = "user32")]
extern "system" {
    fn GetCursorInfo(info: *mut CursorInfoRaw) -> i32;
    fn LoadCursorW(inst: *mut c_void, name: usize) -> *mut c_void;
}

/// 지금 커서의 화면 위치·모양 번호(규격 2.40 표)·보이는지.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct CursorState {
    pub x: i32,
    pub y: i32,
    pub shape: u8,
    pub visible: bool,
}

/// 표준 커서(IDC_*) 핸들 → 모양 번호. 처음 부를 때 한 번 만든다(공유 커서라 핸들이 같다).
fn standard_cursors() -> &'static [(usize, u8)] {
    use std::sync::OnceLock;
    static TABLE: OnceLock<Vec<(usize, u8)>> = OnceLock::new();
    TABLE.get_or_init(|| {
        // (IDC 번호, 모양 번호): 화살표0 I빔1 기다림3 십자4 위화살표0 NWSE7 NESW8 WE6 NS5 ALL9 NO10 손2 앱시작11
        const IDC: [(usize, u8); 13] = [
            (32512, 0),
            (32513, 1),
            (32514, 3),
            (32515, 4),
            (32516, 0),
            (32642, 7),
            (32643, 8),
            (32644, 6),
            (32645, 5),
            (32646, 9),
            (32648, 10),
            (32649, 2),
            (32650, 11),
        ];
        IDC.iter()
            .filter_map(|(id, shape)| {
                // SAFETY: 표준 커서 번호를 MAKEINTRESOURCE 형태로 넘기는 조회이고, 돌려받은 공유 핸들은 해제하지 않는다.
                let h = unsafe { LoadCursorW(std::ptr::null_mut(), *id) };
                (!h.is_null()).then_some((h as usize, *shape))
            })
            .collect()
    })
}

/// 지금 커서 상태. 읽지 못하면 `None`.
pub fn cursor_state() -> Option<CursorState> {
    let mut ci = CursorInfoRaw {
        cb_size: std::mem::size_of::<CursorInfoRaw>() as u32,
        flags: 0,
        cursor: std::ptr::null_mut(),
        pt: Point::default(),
    };
    // SAFETY: cb_size를 채운 지역 구조체의 포인터만 넘긴다.
    if unsafe { GetCursorInfo(&mut ci) } == 0 {
        return None;
    }
    let h = ci.cursor as usize;
    let shape = standard_cursors()
        .iter()
        .find(|(k, _)| *k == h)
        .map_or(255, |(_, s)| *s);
    Some(CursorState {
        x: ci.pt.x,
        y: ci.pt.y,
        shape,
        visible: crate::held::cursor_shown(ci.flags),
    })
}

// ───────────────────────── 화면 캡처(GDI) ─────────────────────────

#[repr(C)]
struct BitmapInfoHeader {
    size: u32,
    width: i32,
    height: i32,
    planes: u16,
    bit_count: u16,
    compression: u32,
    size_image: u32,
    x_ppm: i32,
    y_ppm: i32,
    clr_used: u32,
    clr_important: u32,
}
#[repr(C)]
struct BitmapInfo {
    header: BitmapInfoHeader,
    colors: [u32; 1],
}

type Hdc = *mut c_void;
type Hbitmap = *mut c_void;
type Hgdiobj = *mut c_void;

#[link(name = "gdi32")]
extern "system" {
    fn CreateCompatibleDC(dc: Hdc) -> Hdc;
    fn CreateCompatibleBitmap(dc: Hdc, w: i32, h: i32) -> Hbitmap;
    fn SelectObject(dc: Hdc, obj: Hgdiobj) -> Hgdiobj;
    fn BitBlt(
        dst: Hdc,
        x: i32,
        y: i32,
        w: i32,
        h: i32,
        src: Hdc,
        sx: i32,
        sy: i32,
        rop: u32,
    ) -> i32;
    fn GetDIBits(
        dc: Hdc,
        bmp: Hbitmap,
        start: u32,
        lines: u32,
        bits: *mut c_void,
        info: *mut BitmapInfo,
        usage: u32,
    ) -> i32;
    fn DeleteObject(obj: Hgdiobj) -> i32;
    fn DeleteDC(dc: Hdc) -> i32;
}
#[link(name = "user32")]
extern "system" {
    fn GetDC(h: Hwnd) -> Hdc;
    fn ReleaseDC(h: Hwnd, dc: Hdc) -> i32;
    fn PrintWindow(h: Hwnd, dc: Hdc, flags: u32) -> i32;
    fn IsIconic(h: Hwnd) -> i32;
    fn IsWindow(h: Hwnd) -> i32;
}

const SRCCOPY: u32 = 0x00CC_0020;
const CAPTUREBLT: u32 = 0x4000_0000;
const DIB_RGB_COLORS: u32 = 0;

/// GDI 캡처기(`BitBlt`). 만들 때 DC·비트맵을 잡아 두고 매 프레임 재사용한다(Drop에서 해제). DXGI가 안 될 때의 안전판이다.
struct GdiCapturer {
    screen: Hdc,
    mem: Hdc,
    bmp: Hbitmap,
    old: Hgdiobj,
    area: Rect,
}

// SAFETY: 이 핸들들은 만든 스레드 하나에서만 쓴다(감시 스레드가 소유한다).
unsafe impl Send for GdiCapturer {}

impl GdiCapturer {
    fn new(area: Rect) -> Option<GdiCapturer> {
        let (w, h) = (area.right - area.left, area.bottom - area.top);
        if w <= 0 || h <= 0 {
            return None;
        }
        // SAFETY: GDI 객체를 만들고 실패하면 지금까지 만든 것을 모두 해제한다.
        unsafe {
            let screen = GetDC(std::ptr::null_mut());
            if screen.is_null() {
                return None;
            }
            let mem = CreateCompatibleDC(screen);
            if mem.is_null() {
                ReleaseDC(std::ptr::null_mut(), screen);
                return None;
            }
            let bmp = CreateCompatibleBitmap(screen, w, h);
            if bmp.is_null() {
                DeleteDC(mem);
                ReleaseDC(std::ptr::null_mut(), screen);
                return None;
            }
            let old = SelectObject(mem, bmp);
            Some(GdiCapturer {
                screen,
                mem,
                bmp,
                old,
                area,
            })
        }
    }

    fn size(&self) -> (u32, u32) {
        (
            (self.area.right - self.area.left) as u32,
            (self.area.bottom - self.area.top) as u32,
        )
    }

    /// 지금 화면을 BGRA(위에서 아래, 한 줄 = 너비 x 4바이트)로 돌려준다. 실패하면 `None`.
    fn grab(&mut self) -> Option<Vec<u8>> {
        self.grab_rop(SRCCOPY | CAPTUREBLT)
    }

    fn grab_rop(&mut self, rop: u32) -> Option<Vec<u8>> {
        let (w, h) = self.size();
        // SAFETY: 버퍼는 w*h*4바이트로 확보하고 GetDIBits가 그 크기만 채운다.
        unsafe {
            if BitBlt(
                self.mem,
                0,
                0,
                w as i32,
                h as i32,
                self.screen,
                self.area.left,
                self.area.top,
                rop,
            ) == 0
            {
                return None;
            }
            let mut info = BitmapInfo {
                header: BitmapInfoHeader {
                    size: std::mem::size_of::<BitmapInfoHeader>() as u32,
                    width: w as i32,
                    height: -(h as i32), // 음수: 위에서 아래
                    planes: 1,
                    bit_count: 32,
                    compression: 0,
                    size_image: 0,
                    x_ppm: 0,
                    y_ppm: 0,
                    clr_used: 0,
                    clr_important: 0,
                },
                colors: [0],
            };
            let mut buf = vec![0u8; w as usize * h as usize * 4];
            // 비트맵이 DC에 선택된 채로는 GetDIBits가 실패할 수 있어 잠깐 뺀다.
            SelectObject(self.mem, self.old);
            let lines = GetDIBits(
                self.mem,
                self.bmp,
                0,
                h,
                buf.as_mut_ptr() as *mut c_void,
                &mut info,
                DIB_RGB_COLORS,
            );
            SelectObject(self.mem, self.bmp);
            if lines == 0 {
                return None;
            }
            Some(buf)
        }
    }
}

impl Drop for GdiCapturer {
    fn drop(&mut self) {
        // SAFETY: new()에서 만든 핸들을 한 번만 해제한다.
        unsafe {
            SelectObject(self.mem, self.old);
            DeleteObject(self.bmp);
            DeleteDC(self.mem);
            ReleaseDC(std::ptr::null_mut(), self.screen);
        }
    }
}

/// 새 장을 한 번도 못 받은 채 DXGI 를 다시 만드는 한도.
const MAX_RECREATES: u32 = 3;

/// 한 모니터 영역 캡처기: 가능하면 DXGI Desktop Duplication, 안 되면(또는 환경 변수 `LB_CAPTURE=gdi`) GDI.
/// DXGI가 연달아 실패하면 복제 객체를 다시 만들어 보고, 그것도 안 되면 GDI로 영구히 물러난다.
pub struct Capturer {
    area: Rect,
    gdi: GdiCapturer,
    dxgi: Option<crate::dxgi::DxgiCapturer>,
    /// 새 화면이 안 올 때 GDI로 강제 한 장을 찍을 때를 정한다(첫 장 반복 시도·정지 후 재확인; 순수 로직은 [`crate::capwatch`]).
    watch: crate::capwatch::CaptureWatch,
    /// DXGI는 '안 바뀜'이라는데 화면은 바뀐 상태(복제가 조용히 멈춤)를 GDI로 잡는다.
    probe: crate::capwatch::StaleProbe,
    stale_hits: u32,
    failures: u32,
    /// 새 장 없이 DXGI 를 다시 만든 횟수.
    recreates: u32,
    /// 보는 도중 모니터 영역(해상도·회전·도킹)이 바뀌었나.
    area_watch: crate::held::AreaWatch,
}

// SAFETY: 캡처 스레드 하나에서만 쓴다(감시 스레드가 소유한다).
unsafe impl Send for Capturer {}

pub use crate::dxgi::Grab;

impl Capturer {
    pub fn new(area: Rect) -> Option<Capturer> {
        let gdi = GdiCapturer::new(area)?;
        let dxgi = if Self::want_dxgi() {
            crate::dxgi::DxgiCapturer::new(area)
        } else {
            None
        };
        Some(Capturer {
            area,
            gdi,
            dxgi,
            watch: crate::capwatch::CaptureWatch::new(crate::grab::now_ms()),
            probe: crate::capwatch::StaleProbe::default(),
            stale_hits: 0,
            failures: 0,
            recreates: 0,
            area_watch: crate::held::AreaWatch::new(),
        })
    }

    fn want_dxgi() -> bool {
        std::env::var("LB_CAPTURE").map_or(true, |v| !v.eq_ignore_ascii_case("gdi"))
    }

    /// 지금 찍는 영역(왼쪽·위·너비·높이).
    pub fn area(&self) -> (i32, i32, i32, i32) {
        tuple(self.area)
    }

    /// 모니터 영역이 바뀌었으면 새 영역으로 다시 연다(DXGI 는 [`Self::recreate_dxgi`] 길 그대로). 못 열면 옛 영역으로 두고 1초 뒤 다시.
    fn follow_monitor(&mut self) {
        let (now, cur) = (self.now_ms(), self.area());
        let Some((l, t, w, h)) = self.area_watch.changed(now, cur, || monitor_area(cur)) else {
            return;
        };
        let area = Rect {
            left: l,
            top: t,
            right: l + w,
            bottom: t + h,
        };
        let Some(gdi) = GdiCapturer::new(area) else {
            return;
        };
        self.gdi = gdi;
        self.area = area;
        self.failures = 0;
        self.recreates = 0;
        if Self::want_dxgi() {
            self.recreate_dxgi();
        }
        self.watch.reset(now);
        self.probe.on_new(now);
    }

    fn now_ms(&self) -> u64 {
        // 입력 시각(`capwatch::mark_input`)과 같은 시계(`grab::now_ms`)를 쓴다.
        crate::grab::now_ms()
    }

    pub fn size(&self) -> (u32, u32) {
        self.gdi.size()
    }

    /// 지금 쓰는 방식 이름(`dxgi` 또는 `gdi`; 지연 표시줄에 보인다).
    pub fn kind(&self) -> &'static str {
        if self.dxgi.is_some() {
            "dxgi"
        } else {
            "gdi"
        }
    }

    /// 화면이 바뀔 때까지 기다리는 방식인가(DXGI). GDI는 부를 때마다 그 순간의 화면이다.
    pub fn event_driven(&self) -> bool {
        self.dxgi.is_some()
    }

    /// DXGI 복제를 다시 만든다. **옛 복제를 먼저 버려야 한다**: 살아 있는 채로 `DuplicateOutput` 을 다시 부르면
    /// 거절돼 GDI 로 영영 물러난다.
    pub fn recreate_dxgi(&mut self) {
        // 성공한 장 없이 거듭 다시 만들면(회전된 화면 등) GDI 에 고정한다: 끝없이 '실패 → 재생성'이 돌지 않게.
        self.recreates += 1;
        self.dxgi = None;
        if self.recreates > MAX_RECREATES {
            return;
        }
        self.dxgi = crate::dxgi::DxgiCapturer::new(self.area);
    }

    /// DXGI가 조용히 멈춘 것을 잡은 횟수(진단 줄).
    pub fn stale_hits(&self) -> u32 {
        self.stale_hits
    }

    /// 지금 화면 한 장(BGRA). DXGI가 새 화면을 못 주거나 실패하면 GDI로 대신한다(호환용·첫 장 보험).
    pub fn grab(&mut self) -> Option<Vec<u8>> {
        match self.grab_changed(0) {
            Grab::New(v) => Some(v),
            Grab::Unchanged | Grab::Failed => self.gdi.grab(),
        }
    }

    /// 새 화면을 최대 `timeout_ms` 기다려 읽는다. GDI 방식은 기다리지 않고 바로 그 순간의 화면을 `New`로 돌려준다.
    /// 모니터가 바뀌면 이때부터 장의 크기([`Self::size`])도 바뀐다.
    pub fn grab_changed(&mut self, timeout_ms: u32) -> Grab {
        self.follow_monitor();
        let Some(d) = self.dxgi.as_mut() else {
            return self.gdi.grab().map_or(Grab::Failed, Grab::New);
        };
        let r = d.grab(timeout_ms);
        let now = self.now_ms();
        match r {
            Grab::New(v) => {
                self.watch.on_new(now);
                self.probe.on_new(now);
                self.failures = 0;
                self.recreates = 0;
                Grab::New(v)
            }
            Grab::Unchanged => {
                // 정지 데스크톱(모든 창 최소화 등)에서는 DXGI가 첫 장도 안 줄 수 있다: GDI로 한 장 강제로 찍는다.
                // 첫 장만 성공할 때까지 반복한다. 받은 뒤에는 GDI로 재확인하지 않는다(DXGI 장과 달라 오버레이가 번쩍이고 비용이 든다).
                if self.watch.should_force(now) {
                    let got = self.gdi.grab();
                    self.watch.forced(now, got.is_some());
                    if let Some(v) = got {
                        return Grab::New(v);
                    }
                }
                // 받은 뒤 DXGI가 오류 없이 조용히 멈춘 경우의 가벼운 보험: 오래 새 장이 없는데 그 뒤 입력이 있었으면 복제를 한 번 다시 만든다
                // (최소 간격·늘어나는 간격은 `capwatch`). 기존 `Failed` 경로를 그대로 탄다(실패 횟수를 올려).
                let input = crate::capwatch::last_input();
                if self.probe.due(now, input) {
                    // CAPTUREBLT 없이 찍는다(자주 찍을 때 노트북 커서가 깜박이지 않게).
                    if let Some(v) = self.gdi.grab_rop(SRCCOPY) {
                        if self.probe.observe(crate::capwatch::sample_hash(&v)) {
                            self.stale_hits += 1;
                            // 처음엔 복제를 다시 만들고, 또 멈추면 GDI 방식으로 완전히 바꾼다.
                            if self.stale_hits >= 2 {
                                self.dxgi = None;
                            } else {
                                self.recreate_dxgi();
                            }
                            self.watch.reset(now);
                            self.probe.on_new(now);
                            return Grab::New(v);
                        }
                    }
                }
                if self.watch.should_recover(now, input) {
                    self.failures = self.failures.max(1);
                    return self.on_failed(now);
                }
                Grab::Unchanged
            }
            Grab::Failed => self.on_failed(now),
        }
    }

    /// DXGI 실패 처리: 연달아 실패하면 복제를 다시 만들어 보고, 안 되면 GDI로 물러난다.
    fn on_failed(&mut self, now: u64) -> Grab {
        self.failures += 1;
        // 화면 전환·잠금 등으로 복제가 끊겼다: 다시 만들어 보고, 안 되면 GDI로 물러난다.
        if self.failures >= 2 {
            self.recreate_dxgi();
            self.watch.reset(now);
            if self.dxgi.is_none() {
                return self.gdi.grab().map_or(Grab::Failed, Grab::New);
            }
            self.failures = 0;
        }
        Grab::Failed
    }
}

/// 창 하나만 그려 BGRA(위에서 아래)로 돌려준다(겹친 다른 창은 들어가지 않는다). 최소화됐거나 없는 창·너무 큰 창은 `None`.
/// `PrintWindow(PW_RENDERFULLCONTENT)`를 쓰므로 일부 프로그램(보호된 영상·일부 게임)은 검은 화면이 될 수 있다.
pub fn capture_window(id: u64) -> Option<(u32, u32, Vec<u8>)> {
    let r = crate::wins::window_rect(id)?;
    let (w, h) = (r.right - r.left, r.bottom - r.top);
    if w <= 0 || h <= 0 || i64::from(w) * i64::from(h) > 48_000_000 {
        return None;
    }
    let hwnd = id as usize as Hwnd;
    // SAFETY: 만든 GDI 객체는 모두 아래에서 해제하고, 버퍼는 w*h*4바이트로 확보한 뒤 GetDIBits가 그 크기만 채운다.
    unsafe {
        if IsWindow(hwnd) == 0 || IsIconic(hwnd) != 0 {
            return None;
        }
        let screen = GetDC(std::ptr::null_mut());
        if screen.is_null() {
            return None;
        }
        let mem = CreateCompatibleDC(screen);
        let bmp = if mem.is_null() {
            std::ptr::null_mut()
        } else {
            CreateCompatibleBitmap(screen, w, h)
        };
        let mut out = None;
        if !bmp.is_null() {
            let old = SelectObject(mem, bmp);
            let ok = PrintWindow(hwnd, mem, 2);
            SelectObject(mem, old);
            if ok != 0 {
                let mut info = BitmapInfo {
                    header: BitmapInfoHeader {
                        size: std::mem::size_of::<BitmapInfoHeader>() as u32,
                        width: w,
                        height: -h,
                        planes: 1,
                        bit_count: 32,
                        compression: 0,
                        size_image: 0,
                        x_ppm: 0,
                        y_ppm: 0,
                        clr_used: 0,
                        clr_important: 0,
                    },
                    colors: [0],
                };
                let mut buf = vec![0u8; w as usize * h as usize * 4];
                let lines = GetDIBits(
                    mem,
                    bmp,
                    0,
                    h as u32,
                    buf.as_mut_ptr() as *mut c_void,
                    &mut info,
                    DIB_RGB_COLORS,
                );
                if lines != 0 {
                    out = Some((w as u32, h as u32, buf));
                }
            }
            DeleteObject(bmp);
        }
        if !mem.is_null() {
            DeleteDC(mem);
        }
        ReleaseDC(std::ptr::null_mut(), screen);
        out
    }
}

/// 가상 데스크톱 전체(모든 모니터)의 왼쪽·위·너비·높이.
pub fn virtual_desktop() -> (i32, i32, i32, i32) {
    #[link(name = "user32")]
    extern "system" {
        fn GetSystemMetrics(i: i32) -> i32;
    }
    // SAFETY: 값만 읽는 시스템 호출.
    unsafe {
        (
            GetSystemMetrics(76),
            GetSystemMetrics(77),
            GetSystemMetrics(78),
            GetSystemMetrics(79),
        )
    }
}

// ───────────────────────── 앞 창 상태(창을 모두 내린 뒤 입력이 막히는 문제) ─────────────────────────

#[link(name = "user32")]
extern "system" {
    fn GetShellWindow() -> Hwnd;
    fn SetForegroundWindow(h: Hwnd) -> i32;
    fn AttachThreadInput(from: u32, to: u32, attach: i32) -> i32;
    fn IsHungAppWindow(h: Hwnd) -> i32;
    fn OpenInputDesktop(flags: u32, inherit: i32, access: u32) -> Handle;
    fn GetUserObjectInformationW(
        h: Handle,
        index: i32,
        info: *mut c_void,
        len: u32,
        needed: *mut u32,
    ) -> i32;
    fn CloseDesktop(h: Handle) -> i32;
}

/// 지금 키보드·마우스를 받는 데스크톱 이름(평소 `Default`; 잠금·관리자 확인 화면은 `Winlogon`). 못 열면 `None`
/// (보통 잠금·관리자 확인 화면이라 원격 입력이 들어갈 수 없는 상태).
pub fn input_desktop() -> Option<String> {
    const DESKTOP_READOBJECTS: u32 = 1;
    const UOI_NAME: i32 = 2;
    // SAFETY: 연 핸들은 닫고, 버퍼 크기를 바이트로 함께 넘긴다.
    unsafe {
        let h = OpenInputDesktop(0, 0, DESKTOP_READOBJECTS);
        if h.is_null() {
            return None;
        }
        let mut buf = [0u16; 128];
        let mut needed = 0u32;
        let ok = GetUserObjectInformationW(
            h,
            UOI_NAME,
            buf.as_mut_ptr().cast(),
            std::mem::size_of_val(&buf) as u32,
            &mut needed,
        );
        CloseDesktop(h);
        let n = buf.iter().position(|c| *c == 0).unwrap_or(buf.len());
        (ok != 0).then(|| String::from_utf16_lossy(&buf[..n]))
    }
}
#[link(name = "kernel32")]
extern "system" {
    fn GetCurrentThreadId() -> u32;
}

/// 입력을 넣는 순간의 앞 창과 커서(진단용). `window`가 `None`이면 앞 창이 없다.
pub fn input_context() -> crate::held::InputContext {
    let mut p = Point::default();
    // SAFETY: 조회 호출뿐이고 포인터는 지역 변수다.
    unsafe {
        let cursor = (GetCursorPos(&mut p) != 0).then_some((p.x, p.y));
        let fg = GetForegroundWindow();
        let window = (!fg.is_null()).then(|| crate::held::FrontWindow {
            exe: exe_name(fg),
            class: class_name(fg),
            minimized: IsIconic(fg) != 0,
        });
        crate::held::InputContext { cursor, window }
    }
}

/// 앞 창의 번호(없으면 0)와 내려가 있는지. 프로그램을 열어 보지 않아 이동마다 물어도 될 만큼 가볍다.
pub fn front_state() -> (usize, bool) {
    // SAFETY: 조회 호출뿐이다.
    unsafe {
        let fg = GetForegroundWindow();
        (fg as usize, !fg.is_null() && IsIconic(fg) != 0)
    }
}

/// 앞 창이 없거나 **내려간(최소화) 창이 앞 창으로 남아 있으면** 바탕화면을 앞으로 보낸다.
/// 막힌 상태가 아니면 `None`, 시도했으면 `Some(윈도가 받아들였는가)`. 관리자 권한 창이면 거절될 수 있다.
pub fn focus_desktop_if_stuck() -> Option<bool> {
    // SAFETY: 창 핸들과 스레드 id 값만 넘긴다. 붙인 입력 큐는 같은 함수에서 반드시 뗀다.
    unsafe {
        let fg = GetForegroundWindow();
        // 숨은 창은 여기서 보지 않는다: 트레이 우클릭 메뉴는 숨은 창을 앞 창으로 두고 띄워서, 손대면 메뉴가 닫힌다.
        // 숨은 창이 입력을 막는 경우는 커서가 실제로 안 움직였을 때(screen.rs check_reach)만 푼다.
        if !crate::held::foreground_is_stuck(!fg.is_null(), !fg.is_null() && IsIconic(fg) != 0) {
            return None;
        }
        let shell = GetShellWindow();
        if shell.is_null() {
            return Some(false);
        }
        let me = GetCurrentThreadId();
        // 응답 없는 창(내려가 일시 중지된 앱 등)에 입력 큐를 붙이면 이 스레드(폰 연결)까지 멈출 수 있다: 붙이지 않는다.
        let other = if fg.is_null() || IsHungAppWindow(fg) != 0 {
            0
        } else {
            let mut pid = 0u32;
            GetWindowThreadProcessId(fg, &mut pid)
        };
        // 금융 보안 프로그램의 창에는 손대지 않는다: 입력 큐를 붙이거나 우리 창으로 우회하지 않고 평범한 요청만 한다.
        let guarded = security_front(fg);
        let attached =
            !guarded && other != 0 && other != me && AttachThreadInput(me, other, 1) != 0;
        let mut ok = SetForegroundWindow(shell) != 0;
        if attached {
            AttachThreadInput(me, other, 0);
        }
        // 윈도는 뒤에 있는 프로그램의 '앞 창 바꾸기'를 거절할 수 있다(포그라운드 잠금). 특히 내려간 창이 관리자 권한이면
        // 우리 입력이 버려져 '마지막 입력을 받은 프로그램' 자격도 못 얻는다. 그때는 우리 창을 잠깐 만들어 앞으로 가져온 뒤 넘긴다.
        if !guarded && (!ok || GetForegroundWindow() == fg) {
            ok = take_foreground_then(shell, fg);
        }
        Some(ok)
    }
}

/// 보이지 않게 작은 창을 만들어 '내렸다 올리기'와 `SwitchToThisWindow`로 앞 창 자격을 얻은 뒤 `shell`로 넘긴다.
/// 앞 창이 `stuck`에서 바뀌었으면 `true`. 윈도 버전·설정에 따라 거절될 수 있다(그때는 `false`).
///
/// # Safety
/// `shell`·`stuck`은 창 핸들 값(없으면 null)이어야 한다. 만든 창은 같은 스레드에서 없앤다.
unsafe fn take_foreground_then(shell: Hwnd, stuck: Hwnd) -> bool {
    let class: Vec<u16> = "STATIC\0".encode_utf16().collect();
    const WS_EX_TOOLWINDOW: u32 = 0x80;
    const WS_POPUP_VISIBLE: u32 = 0x9000_0000;
    let own = CreateWindowExW(
        WS_EX_TOOLWINDOW,
        class.as_ptr(),
        std::ptr::null(),
        WS_POPUP_VISIBLE,
        0,
        0,
        1,
        1,
        std::ptr::null_mut(),
        std::ptr::null_mut(),
        std::ptr::null_mut(),
        std::ptr::null_mut(),
    );
    if own.is_null() {
        return false;
    }
    ShowWindow(own, 6); // SW_MINIMIZE
    ShowWindow(own, 9); // SW_RESTORE
    SetForegroundWindow(own);
    if GetForegroundWindow() != own {
        SwitchToThisWindow(own, 1);
    }
    SetForegroundWindow(shell);
    DestroyWindow(own);
    let now = GetForegroundWindow();
    !now.is_null() && now != stuck && IsIconic(now) == 0
}

#[link(name = "user32")]
extern "system" {
    fn IsWindowVisible(h: Hwnd) -> i32;
    fn CreateWindowExW(
        ex: u32,
        class: *const u16,
        name: *const u16,
        style: u32,
        x: i32,
        y: i32,
        w: i32,
        h: i32,
        parent: Hwnd,
        menu: Handle,
        inst: Handle,
        param: *mut c_void,
    ) -> Hwnd;
    fn DestroyWindow(h: Hwnd) -> i32;
    fn ShowWindow(h: Hwnd, cmd: i32) -> i32;
    fn SwitchToThisWindow(h: Hwnd, alt_tab: i32);
    fn GetClipCursor(r: *mut WinRect) -> i32;
    fn GetClassNameW(h: Hwnd, buf: *mut u16, len: i32) -> i32;
    fn FindWindowW(class: *const u16, name: *const u16) -> Hwnd;
    fn PostMessageW(h: Hwnd, msg: u32, wp: usize, lp: isize) -> i32;
    fn GetWindowTextW(h: Hwnd, buf: *mut u16, len: i32) -> i32;
    fn WindowFromPoint(p: Point) -> Hwnd;
    fn GetAncestor(h: Hwnd, flags: u32) -> Hwnd;
}

fn class_name(h: Hwnd) -> Option<String> {
    let mut buf = [0u16; 128];
    // SAFETY: 버퍼 길이를 함께 넘긴다.
    let n = unsafe { GetClassNameW(h, buf.as_mut_ptr(), buf.len() as i32) };
    (n > 0).then(|| String::from_utf16_lossy(&buf[..n as usize]))
}

/// 창 하나의 정보(진단용). 프로세스를 못 여는 창(시스템·보호 프로세스)도 이름·PID 는 읽는다.
fn window_info(h: Hwnd) -> Option<crate::selfdiag::Front> {
    if h.is_null() {
        return None;
    }
    // SAFETY: 조회 호출뿐이고 포인터는 지역 변수다. 다른 프로세스의 제목 읽기는 메시지를 보내지 않는다.
    unsafe {
        let mut pid = 0u32;
        GetWindowThreadProcessId(h, &mut pid);
        let mut title = [0u16; 64];
        let n = GetWindowTextW(h, title.as_mut_ptr(), title.len() as i32).max(0) as usize;
        let (integrity, denied) = crate::winfo::integrity_of(pid);
        Some(crate::selfdiag::Front {
            exe: exe_name(h),
            class: class_name(h),
            title: String::from_utf16_lossy(&title[..n])
                .chars()
                .take(20)
                .collect(),
            pid,
            integrity,
            denied,
            minimized: IsIconic(h) != 0,
            visible: IsWindowVisible(h) != 0,
            ours: pid == std::process::id(),
        })
    }
}

/// 지금 앞 창. 앞 창이 없으면 `None`.
pub fn front_info() -> Option<crate::selfdiag::Front> {
    // SAFETY: 조회 호출.
    window_info(unsafe { GetForegroundWindow() })
}

/// 커서 바로 밑 창(가장 바깥 창).
pub fn under_cursor_info() -> Option<crate::selfdiag::Front> {
    let mut p = Point::default();
    // SAFETY: 지역 변수 포인터와 값만 넘긴다.
    unsafe {
        if GetCursorPos(&mut p) == 0 {
            return None;
        }
        let h = WindowFromPoint(p);
        if h.is_null() {
            return None;
        }
        window_info(GetAncestor(h, 2))
    }
}

/// 사용자가 앞 창을 **지금 쓰고 있나**: 보이고 내려가지 않았고 충분히 크며 커서가 그 창 위에 있다.
/// 이럴 때(관리자 권한 게임·작업 관리자 등)는 포커스를 뺏지 않는다.
pub fn front_in_use() -> bool {
    let mut p = Point::default();
    // SAFETY: 지역 변수 포인터와 창 핸들 값만 넘기는 조회(WinRect 는 0 으로 채워도 유효한 정수 4개).
    let mut r: WinRect = unsafe { std::mem::zeroed() };
    // SAFETY: 위와 같다.
    unsafe {
        let fg = GetForegroundWindow();
        if fg.is_null() || IsIconic(fg) != 0 || IsWindowVisible(fg) == 0 {
            return false;
        }
        if GetWindowRect(fg, &mut r) == 0 || r.right - r.left < 200 || r.bottom - r.top < 150 {
            return false;
        }
        if GetCursorPos(&mut p) == 0 {
            return false;
        }
        let h = WindowFromPoint(p);
        !h.is_null() && GetAncestor(h, 2) == fg
    }
}

fn security_front(h: Hwnd) -> bool {
    !h.is_null()
        && exe_name(h)
            .as_deref()
            .and_then(crate::selfdiag::security_product)
            .is_some()
}

/// 앞 창이 입력을 막고 있을 때, 평범한 '바탕화면을 앞으로' 방법만 차례로 시도한다. 방법마다 `arrived`(커서를 다시 옮겨
/// 도착했는지 확인)를 부르고, 처음으로 참이 된 방법에서 멈춘다. 윈도가 어느 것도 허락하지 않을 수 있다(`worked` 는 `None`).
/// 막는 창을 숨기거나 내리지 않고, 그 프로세스를 건드리지 않고, 시스템 설정도 바꾸지 않는다.
/// 금융 보안 프로그램이 앞 창이면 표준 요청 두 가지에서 그친다.
pub fn escape_blocker(arrived: &mut dyn FnMut() -> bool) -> crate::selfdiag::Escape {
    let mut out = crate::selfdiag::Escape::default();
    // SAFETY: 창 핸들·값만 넘긴다.
    unsafe {
        let culprit = GetForegroundWindow();
        let shell = GetShellWindow();
        if shell.is_null() {
            return out;
        }
        let mut attempt = |name: &'static str, act: &mut dyn FnMut()| -> bool {
            act();
            std::thread::sleep(std::time::Duration::from_millis(60));
            let ok = arrived();
            out.tries.push((name, ok));
            if ok {
                out.worked = Some(name);
            }
            ok
        };
        if attempt("바탕화면을 앞으로", &mut || {
            SetForegroundWindow(shell);
        }) {
            return out;
        }
        if attempt("SwitchToThisWindow", &mut || SwitchToThisWindow(shell, 1)) {
            return out;
        }
        if !security_front(culprit) {
            attempt("LinkBridge 작은 창을 거쳐 바탕화면", &mut || {
                take_foreground_then(shell, culprit);
            });
        }
    }
    out
}

/// 마우스가 갇힌 영역(ClipCursor): 왼쪽·위·너비·높이.
pub fn clip_rect() -> Option<(i32, i32, i32, i32)> {
    let mut r = WinRect::default();
    // SAFETY: 지역 변수 포인터 하나를 넘긴다.
    (unsafe { GetClipCursor(&mut r) } != 0)
        .then(|| (r.left, r.top, r.right - r.left, r.bottom - r.top))
}

/// 작업 표시줄에 '모두 최소화'(`undo = false`) 또는 '되돌리기'를 요청한다. 작업 표시줄이 없으면 `false`.
pub fn shell_minimize_all(undo: bool) -> bool {
    let class: Vec<u16> = "Shell_TrayWnd\0".encode_utf16().collect();
    // SAFETY: NUL 로 끝나는 이름으로 창을 찾아 값만 보낸다.
    unsafe {
        let tray = FindWindowW(class.as_ptr(), std::ptr::null());
        // WM_COMMAND 419 = 모두 최소화, 416 = 되돌리기.
        !tray.is_null() && PostMessageW(tray, 0x0111, if undo { 416 } else { 419 }, 0) != 0
    }
}

// ───────────────────────── 입력 주입(SendInput) ─────────────────────────

#[repr(C)]
#[derive(Clone, Copy)]
struct MouseInput {
    dx: i32,
    dy: i32,
    data: u32,
    flags: u32,
    time: u32,
    extra: usize,
}
#[repr(C)]
#[derive(Clone, Copy)]
struct KeybdInput {
    vk: u16,
    scan: u16,
    flags: u32,
    time: u32,
    extra: usize,
}
#[repr(C)]
union InputUnion {
    mi: MouseInput,
    ki: KeybdInput,
}
#[repr(C)]
struct Input {
    typ: u32,
    u: InputUnion,
}

#[link(name = "user32")]
extern "system" {
    fn SendInput(n: u32, inputs: *const Input, size: i32) -> u32;
}

const INPUT_MOUSE: u32 = 0;
const INPUT_KEYBOARD: u32 = 1;
const MOUSEEVENTF_MOVE: u32 = 0x0001;
const MOUSEEVENTF_LEFTDOWN: u32 = 0x0002;
const MOUSEEVENTF_LEFTUP: u32 = 0x0004;
const MOUSEEVENTF_RIGHTDOWN: u32 = 0x0008;
const MOUSEEVENTF_RIGHTUP: u32 = 0x0010;
const MOUSEEVENTF_MIDDLEDOWN: u32 = 0x0020;
const MOUSEEVENTF_MIDDLEUP: u32 = 0x0040;
const MOUSEEVENTF_WHEEL: u32 = 0x0800;
const MOUSEEVENTF_VIRTUALDESK: u32 = 0x4000;
const MOUSEEVENTF_ABSOLUTE: u32 = 0x8000;
const KEYEVENTF_KEYUP: u32 = 0x0002;
const KEYEVENTF_UNICODE: u32 = 0x0004;

fn send(inputs: &[Input]) -> bool {
    if inputs.is_empty() {
        return true;
    }
    // SAFETY: inputs는 올바른 레이아웃(repr(C))의 슬라이스이고 크기를 함께 넘긴다.
    unsafe {
        SendInput(
            inputs.len() as u32,
            inputs.as_ptr(),
            std::mem::size_of::<Input>() as i32,
        ) == inputs.len() as u32
    }
}

fn mouse(flags: u32, dx: i32, dy: i32, data: u32) -> Input {
    Input {
        typ: INPUT_MOUSE,
        u: InputUnion {
            mi: MouseInput {
                dx,
                dy,
                data,
                flags,
                time: 0,
                extra: 0,
            },
        },
    }
}

fn key(vk: u16, scan: u16, flags: u32) -> Input {
    Input {
        typ: INPUT_KEYBOARD,
        u: InputUnion {
            ki: KeybdInput {
                vk,
                scan,
                flags,
                time: 0,
                extra: 0,
            },
        },
    }
}

/// 절대 좌표(0~65535, 가상 데스크톱 기준)로 마우스를 옮긴다.
pub fn mouse_move_abs(ax: i32, ay: i32) -> bool {
    send(&[mouse(
        MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK,
        ax,
        ay,
        0,
    )])
}

#[link(name = "user32")]
extern "system" {
    fn SetCursorPos(x: i32, y: i32) -> i32;
    fn GetSystemMetrics(i: i32) -> i32;
}

/// 지금 커서에서 (dx, dy)픽셀만큼 1:1로 옮긴다. `area`(왼쪽·위·너비·높이) 안으로 자르고, `None`이면 가상 데스크톱 전체 안으로 자른다.
/// 윈도 포인터 가속을 거치지 않아 이동이 한꺼번에 몰려 들어와도 커서가 몇 배로 튀지 않는다.
/// 읽기·쓰기가 안 되면(보안 화면 등) 상대 이동으로 대신한다(이때는 영역 밖으로 나갈 수 있다).
pub fn mouse_move_by(dx: i32, dy: i32, area: Option<(i32, i32, i32, i32)>) -> bool {
    let mut p = Point::default();
    // SAFETY: 지역 변수 포인터 하나를 넘기는 조회.
    if unsafe { GetCursorPos(&mut p) } == 0 {
        return mouse_move_rel(dx, dy);
    }
    let area = area.unwrap_or_else(virtual_desktop);
    let (x, y) = crate::keys::offset_clamped((p.x, p.y), (dx, dy), area);
    // SAFETY: 값 두 개만 넘긴다.
    if unsafe { SetCursorPos(x, y) } != 0 {
        // SetCursorPos 는 '입력'으로 치지 않아 꺼진 화면·화면 보호기를 깨우지 못하고, 터치 뒤 숨은 커서도 안 나타난다:
        // 0 만큼의 진짜 마우스 입력을 함께 넣는다(위치는 그대로).
        mouse_move_rel(0, 0);
        true
    } else {
        mouse_move_rel(dx, dy)
    }
}

/// 끌기 중 상대 이동(SendInput)을 `area` 안으로 가둔다: 지금 위치에서 영역 안에 남는 만큼만 보낸다(`None`이면 자르지 않음).
pub fn mouse_move_rel_in(dx: i32, dy: i32, area: Option<(i32, i32, i32, i32)>) -> bool {
    let Some(area) = area else {
        return mouse_move_rel(dx, dy);
    };
    let mut p = Point::default();
    // SAFETY: 지역 변수 포인터 하나를 넘기는 조회.
    if unsafe { GetCursorPos(&mut p) } == 0 {
        return mouse_move_rel(dx, dy);
    }
    let (x, y) = crate::keys::offset_clamped((p.x, p.y), (dx, dy), area);
    let (cx, cy) = (x - p.x, y - p.y);
    if cx == 0 && cy == 0 {
        return true;
    }
    mouse_move_rel(cx, cy)
}

/// 커서를 조종 중인 모니터(`area`) 가운데로 옮긴다(폰 [가운데] 버튼). 영역을 모르면 주 모니터.
pub fn center_cursor(area: (i32, i32, i32, i32)) -> bool {
    // SAFETY: 값만 읽고 쓰는 시스템 호출.
    unsafe {
        let area = if area.2 > 0 && area.3 > 0 {
            area
        } else {
            (0, 0, GetSystemMetrics(0), GetSystemMetrics(1))
        };
        let (x, y) = crate::held::center_of(area);
        area.2 > 0 && area.3 > 0 && SetCursorPos(x, y) != 0
    }
}

/// 지금 커서에서 (dx, dy)픽셀만큼 상대 이동(윈도우 포인터 속도 설정이 적용된다).
pub fn mouse_move_rel(dx: i32, dy: i32) -> bool {
    send(&[mouse(MOUSEEVENTF_MOVE, dx, dy, 0)])
}

/// 버튼 누름/뗌. `button`: 'l'·'r'·'m'.
pub fn mouse_button(button: char, down: bool) -> bool {
    let f = match (button, down) {
        ('l', true) => MOUSEEVENTF_LEFTDOWN,
        ('l', false) => MOUSEEVENTF_LEFTUP,
        ('r', true) => MOUSEEVENTF_RIGHTDOWN,
        ('r', false) => MOUSEEVENTF_RIGHTUP,
        ('m', true) => MOUSEEVENTF_MIDDLEDOWN,
        ('m', false) => MOUSEEVENTF_MIDDLEUP,
        _ => return false,
    };
    send(&[mouse(f, 0, 0, 0)])
}

/// 휠(노치 단위, 위로 = 양수).
pub fn mouse_wheel(notches: i32) -> bool {
    mouse_wheel_by(notches * 120)
}

/// 휠을 잘게 돌린다(120이 한 칸, 양수 = 위).
pub fn mouse_wheel_by(delta: i32) -> bool {
    send(&[mouse(MOUSEEVENTF_WHEEL, 0, 0, delta as u32)])
}

/// 가상 키를 누르거나 뗀다.
pub fn key_vk(vk: u16, down: bool) -> bool {
    send(&[key(vk, 0, if down { 0 } else { KEYEVENTF_KEYUP })])
}

/// 글자 그대로 입력(유니코드): UTF-16 단위마다 누름+뗌.
pub fn type_text(text: &str) -> bool {
    let mut v = Vec::new();
    for u in text.encode_utf16() {
        v.push(key(0, u, KEYEVENTF_UNICODE));
        v.push(key(0, u, KEYEVENTF_UNICODE | KEYEVENTF_KEYUP));
    }
    send(&v)
}

// ───────── 클립보드(글자만) ─────────
#[link(name = "user32")]
extern "system" {
    fn OpenClipboard(h: Hwnd) -> i32;
    fn CloseClipboard() -> i32;
    fn EmptyClipboard() -> i32;
    fn GetClipboardData(fmt: u32) -> Handle;
    fn SetClipboardData(fmt: u32, h: Handle) -> Handle;
    fn RegisterClipboardFormatW(name: *const u16) -> u32;
}
#[link(name = "kernel32")]
extern "system" {
    fn GlobalAlloc(flags: u32, bytes: usize) -> Handle;
    fn GlobalLock(h: Handle) -> *mut c_void;
    fn GlobalUnlock(h: Handle) -> i32;
    fn GlobalSize(h: Handle) -> usize;
}
const CF_UNICODETEXT: u32 = 13;
const GMEM_MOVEABLE: u32 = 0x0002;

fn open_clipboard() -> bool {
    for _ in 0..10 {
        // SAFETY: 인자 없는 창 핸들(null)로 현재 작업에 연결한다.
        if unsafe { OpenClipboard(std::ptr::null_mut()) } != 0 {
            return true;
        }
        std::thread::sleep(std::time::Duration::from_millis(10));
    }
    false
}

/// 클립보드의 글자(없으면 None).
pub fn clipboard_text() -> Option<String> {
    if !open_clipboard() {
        return None;
    }
    // SAFETY: 클립보드를 연 동안만 핸들을 쓰고, 잠근 메모리는 NUL로 끝나는 UTF-16이다.
    let out = unsafe {
        let h = GetClipboardData(CF_UNICODETEXT);
        if h.is_null() {
            None
        } else {
            let p = GlobalLock(h) as *const u16;
            if p.is_null() {
                None
            } else {
                let mut n = 0usize;
                while *p.add(n) != 0 && n < 1 << 20 {
                    n += 1;
                }
                let s = String::from_utf16_lossy(std::slice::from_raw_parts(p, n));
                GlobalUnlock(h);
                Some(s)
            }
        }
    };
    // SAFETY: 위에서 연 클립보드를 닫는다.
    unsafe { CloseClipboard() };
    out
}

#[link(name = "user32")]
extern "system" {
    fn IsClipboardFormatAvailable(fmt: u32) -> i32;
    fn GetClipboardSequenceNumber() -> u32;
}

/// 클립보드에 그림·파일·도형이 있는가(글자만 백업해 비우면 잃는 내용). 표준 형식과 등록 형식("PNG"·파일 그룹·셸 목록)을 본다.
pub fn clipboard_has_non_text() -> bool {
    // SAFETY: 형식 번호만 조회한다.
    unsafe {
        for id in (0u32..=0xBF).filter(|i| crate::is_non_text_clipboard_format(*i)) {
            if IsClipboardFormatAvailable(id) != 0 {
                return true;
            }
        }
        for name in [
            "PNG",
            "FileGroupDescriptorW",
            "FileGroupDescriptor",
            "Shell IDList Array",
        ] {
            let w: Vec<u16> = name.encode_utf16().chain(std::iter::once(0)).collect();
            let f = RegisterClipboardFormatW(w.as_ptr());
            if f != 0 && IsClipboardFormatAvailable(f) != 0 {
                return true;
            }
        }
    }
    false
}

/// 비밀번호 관리자 등이 "복사한 내용을 감시·기록·동기화하지 마세요"라고 표시한 클립보드인가.
/// `Exclude…`는 있기만 하면 보호다. `CanInclude…`·`CanUpload…`는 DWORD 값 0이 "하지 마"이고 1은 "해도 돼"라서
/// 값을 읽는다(못 읽으면 보호로 본다 = 안전한 쪽).
pub fn clipboard_is_protected() -> bool {
    let format = |name: &str| {
        let w: Vec<u16> = name.encode_utf16().chain(std::iter::once(0)).collect();
        // SAFETY: NUL 로 끝나는 UTF-16 문자열을 넘기고, 형식 번호만 조회한다.
        unsafe {
            let f = RegisterClipboardFormatW(w.as_ptr());
            (f != 0 && IsClipboardFormatAvailable(f) != 0).then_some(f)
        }
    };
    if format("ExcludeClipboardContentFromMonitorProcessing").is_some() {
        return true;
    }
    let valued: Vec<u32> = ["CanIncludeInClipboardHistory", "CanUploadToCloudClipboard"]
        .into_iter()
        .filter_map(format)
        .collect();
    if valued.is_empty() {
        return false;
    }
    if !open_clipboard() {
        return true;
    }
    // SAFETY: 클립보드를 연 동안만 핸들을 쓰고, 4바이트 이상일 때만 앞의 4바이트를 읽는다.
    let refused = valued.into_iter().any(|f| unsafe {
        let h = GetClipboardData(f);
        if h.is_null() || GlobalSize(h) < 4 {
            return true;
        }
        let p = GlobalLock(h) as *const u32;
        if p.is_null() {
            return true;
        }
        let v = p.read_unaligned();
        GlobalUnlock(h);
        v == 0
    });
    // SAFETY: 위에서 연 클립보드를 닫는다.
    unsafe { CloseClipboard() };
    refused
}

/// 클립보드가 바뀔 때마다 커지는 번호.
pub fn clipboard_seq() -> u32 {
    // SAFETY: 인자가 없고 번호만 돌려준다.
    unsafe { GetClipboardSequenceNumber() }
}

/// 클립보드에 글자를 넣는다(None이면 비운다).
pub fn set_clipboard_text(text: Option<&str>) -> bool {
    if !open_clipboard() {
        return false;
    }
    let mut ok = true;
    // SAFETY: 클립보드를 연 동안, 직접 만든 이동식 메모리를 넘기면 소유권이 시스템으로 간다.
    unsafe {
        EmptyClipboard();
        if let Some(t) = text {
            let w: Vec<u16> = t.encode_utf16().chain(std::iter::once(0)).collect();
            let h = GlobalAlloc(GMEM_MOVEABLE, w.len() * 2);
            if h.is_null() {
                ok = false;
            } else {
                let p = GlobalLock(h) as *mut u16;
                if p.is_null() {
                    ok = false;
                } else {
                    std::ptr::copy_nonoverlapping(w.as_ptr(), p, w.len());
                    GlobalUnlock(h);
                    ok = !SetClipboardData(CF_UNICODETEXT, h).is_null();
                }
            }
        }
        CloseClipboard();
    }
    ok
}

/// 클립보드에 PNG 그림을 넣는다("PNG" 등록 형식: 워드·크롬·카카오톡·그림판 3D 등은 받지만, 아주 오래된 프로그램은 못 받을 수 있다).
/// 이전 내용은 비워진다. 호출하는 쪽이 PNG 모양·크기를 이미 검사했어야 한다.
pub fn set_clipboard_png(png: &[u8]) -> bool {
    if png.is_empty() {
        return false;
    }
    let name: Vec<u16> = "PNG".encode_utf16().chain(std::iter::once(0)).collect();
    // SAFETY: NUL로 끝나는 UTF-16 이름을 넘긴다.
    let fmt = unsafe { RegisterClipboardFormatW(name.as_ptr()) };
    if fmt == 0 || !open_clipboard() {
        return false;
    }
    let mut ok = false;
    // SAFETY: 클립보드를 연 동안, 직접 만든 이동식 메모리를 넘기면 소유권이 시스템으로 간다.
    unsafe {
        EmptyClipboard();
        let h = GlobalAlloc(GMEM_MOVEABLE, png.len());
        if !h.is_null() {
            let p = GlobalLock(h) as *mut u8;
            if !p.is_null() {
                std::ptr::copy_nonoverlapping(png.as_ptr(), p, png.len());
                GlobalUnlock(h);
                ok = !SetClipboardData(fmt, h).is_null();
            }
        }
        CloseClipboard();
    }
    ok
}
