//! 통합 입력 U1 — Windows 저수준 훅(WH_KEYBOARD_LL / WH_MOUSE_LL) 껍데기. unsafe 는 이 파일에만 있다.
//!
//! 판정 로직은 전부 `grab_core`(순수, 시험됨)에 있고 여기는 구조체를 읽어 넘기기만 한다.
//! 훅은 `grab_start` 가 불린 동안(= 가로채기 중)에만 걸리고, 어떤 경로로든 끝나면 반드시 풀린다.
//! 실제 Windows 에서 돌려 본 적이 없다(이 환경은 Linux): 컴파일·clippy 만 확인했다. 수동 시험표는 docs/제작-통합입력.md.
use crate::grab_core::{
    bits_from_keys, Btn, EndReason, GrabConfig, GrabEvent, HookCore, Lease, Sink,
};
use crate::grab_types::GrabError;
use std::cell::RefCell;
use std::ffi::c_void;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::mpsc::{channel, Receiver, SyncSender};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

type Handle = *mut c_void;

#[repr(C)]
#[derive(Clone, Copy, Default)]
struct Point {
    x: i32,
    y: i32,
}

#[repr(C)]
struct Msg {
    hwnd: Handle,
    message: u32,
    wparam: usize,
    lparam: isize,
    time: u32,
    pt: Point,
}

#[repr(C)]
struct KbdLl {
    vk: u32,
    scan: u32,
    flags: u32,
    time: u32,
    extra: usize,
}

#[repr(C)]
struct MsLl {
    pt: Point,
    data: u32,
    flags: u32,
    time: u32,
    extra: usize,
}

#[repr(C)]
struct TokenElevation {
    elevated: u32,
}

type HookProc = unsafe extern "system" fn(i32, usize, isize) -> isize;

#[link(name = "user32")]
extern "system" {
    fn SetWindowsHookExW(id: i32, f: HookProc, module: Handle, thread: u32) -> Handle;
    fn UnhookWindowsHookEx(h: Handle) -> i32;
    fn CallNextHookEx(h: Handle, code: i32, wp: usize, lp: isize) -> isize;
    fn GetMessageW(msg: *mut Msg, hwnd: Handle, min: u32, max: u32) -> i32;
    fn SetTimer(hwnd: Handle, id: usize, ms: u32, f: *mut c_void) -> usize;
    fn KillTimer(hwnd: Handle, id: usize) -> i32;
    fn PostThreadMessageW(tid: u32, msg: u32, wp: usize, lp: isize) -> i32;
    fn GetAsyncKeyState(vk: i32) -> i16;
    fn SetCursorPos(x: i32, y: i32) -> i32;
    fn GetCursorPos(p: *mut Point) -> i32;
    fn GetForegroundWindow() -> Handle;
    fn GetWindowThreadProcessId(h: Handle, pid: *mut u32) -> u32;
}
#[link(name = "kernel32")]
extern "system" {
    fn GetCurrentThreadId() -> u32;
    fn GetModuleHandleW(name: *const u16) -> Handle;
    fn OpenProcess(access: u32, inherit: i32, pid: u32) -> Handle;
    fn CloseHandle(h: Handle) -> i32;
    fn GetCurrentProcess() -> Handle;
}
#[link(name = "advapi32")]
extern "system" {
    fn OpenProcessToken(process: Handle, access: u32, token: *mut Handle) -> i32;
    fn GetTokenInformation(
        token: Handle,
        class: u32,
        info: *mut c_void,
        len: u32,
        ret: *mut u32,
    ) -> i32;
}
#[link(name = "shell32")]
extern "system" {
    fn SHQueryUserNotificationState(state: *mut i32) -> i32;
}

const WH_KEYBOARD_LL: i32 = 13;
const WH_MOUSE_LL: i32 = 14;
const WM_QUIT: u32 = 0x0012;
const WM_TIMER: u32 = 0x0113;
const WM_KEYDOWN: u32 = 0x0100;
const WM_KEYUP: u32 = 0x0101;
const WM_SYSKEYDOWN: u32 = 0x0104;
const WM_SYSKEYUP: u32 = 0x0105;
const WM_MOUSEMOVE: u32 = 0x0200;
const WM_LBUTTONDOWN: u32 = 0x0201;
const WM_LBUTTONUP: u32 = 0x0202;
const WM_RBUTTONDOWN: u32 = 0x0204;
const WM_RBUTTONUP: u32 = 0x0205;
const WM_MBUTTONDOWN: u32 = 0x0207;
const WM_MBUTTONUP: u32 = 0x0208;
const WM_MOUSEWHEEL: u32 = 0x020A;
const WM_XBUTTONDOWN: u32 = 0x020B;
const WM_XBUTTONUP: u32 = 0x020C;
const WM_MOUSEHWHEEL: u32 = 0x020E;
const LLKHF_INJECTED: u32 = 0x10;
const LLKHF_LOWER_IL_INJECTED: u32 = 0x02;
const LLMHF_INJECTED: u32 = 0x01;
const LLMHF_LOWER_IL_INJECTED: u32 = 0x02;
const PROCESS_QUERY_LIMITED_INFORMATION: u32 = 0x1000;
const TOKEN_QUERY: u32 = 0x0008;
const TOKEN_ELEVATION_CLASS: u32 = 20;

/// 단조 시계(ms). 0 은 "아직 시작 안 함"으로 쓰지 않도록 1부터.
pub fn now_ms() -> u64 {
    static BASE: OnceLock<Instant> = OnceLock::new();
    BASE.get_or_init(Instant::now).elapsed().as_millis() as u64 + 1
}

// ── 전역: 한 번에 하나의 가로채기만 ──
static ACTIVE: AtomicBool = AtomicBool::new(false);
/// 콜백 안에서 오류가 났다 → 이후 모든 콜백은 즉시 통과.
static ABORT: AtomicBool = AtomicBool::new(false);
/// 훅 스레드가 마지막으로 살아 있음을 보인 시각(와치독이 본다).
static ALIVE_MS: AtomicU64 = AtomicU64::new(0);
static KB_HOOK: AtomicUsize = AtomicUsize::new(0);
static MS_HOOK: AtomicUsize = AtomicUsize::new(0);

struct ChanSink(SyncSender<GrabEvent>);
impl Sink for ChanSink {
    fn offer(&mut self, ev: GrabEvent) -> bool {
        self.0.try_send(ev).is_ok()
    }
}

thread_local! {
    static CTX: RefCell<Option<HookCore<ChanSink>>> = const { RefCell::new(None) };
}

fn with_core(f: impl FnOnce(&mut HookCore<ChanSink>) -> bool) -> bool {
    CTX.try_with(|c| match c.try_borrow_mut() {
        Ok(mut b) => match b.as_mut() {
            Some(core) => f(core),
            None => false,
        },
        Err(_) => false,
    })
    .unwrap_or(false)
}

fn kb_decide(wp: usize, lp: isize) -> bool {
    if lp == 0 {
        return false;
    }
    // SAFETY: WH_KEYBOARD_LL 은 lParam 에 유효한 KBDLLHOOKSTRUCT 를 넘긴다(콜백 동안만 유효, 여기서 복사만 한다).
    let (vk, scan, flags) = unsafe {
        let k = &*(lp as *const KbdLl);
        (k.vk, k.scan, k.flags)
    };
    let m = wp as u32;
    let down = m == WM_KEYDOWN || m == WM_SYSKEYDOWN;
    let up = m == WM_KEYUP || m == WM_SYSKEYUP;
    if !down && !up {
        return false;
    }
    let injected = flags & (LLKHF_INJECTED | LLKHF_LOWER_IL_INJECTED) != 0;
    with_core(|c| c.on_key(now_ms(), (vk & 0xFF) as u16, scan as u16, down, injected))
}

fn ms_decide(wp: usize, lp: isize) -> bool {
    if lp == 0 {
        return false;
    }
    // SAFETY: WH_MOUSE_LL 은 lParam 에 유효한 MSLLHOOKSTRUCT 를 넘긴다(복사만 한다).
    let (pt, data, flags) = unsafe {
        let m = &*(lp as *const MsLl);
        (m.pt, m.data, m.flags)
    };
    let injected = flags & (LLMHF_INJECTED | LLMHF_LOWER_IL_INJECTED) != 0;
    let now = now_ms();
    let hi = (data >> 16) as u16;
    with_core(|c| match wp as u32 {
        WM_MOUSEMOVE => c.on_mouse_move(now, (pt.x, pt.y), injected),
        WM_LBUTTONDOWN => c.on_mouse_button(now, Btn::L, true, injected),
        WM_LBUTTONUP => c.on_mouse_button(now, Btn::L, false, injected),
        WM_RBUTTONDOWN => c.on_mouse_button(now, Btn::R, true, injected),
        WM_RBUTTONUP => c.on_mouse_button(now, Btn::R, false, injected),
        WM_MBUTTONDOWN => c.on_mouse_button(now, Btn::M, true, injected),
        WM_MBUTTONUP => c.on_mouse_button(now, Btn::M, false, injected),
        WM_XBUTTONDOWN | WM_XBUTTONUP => {
            let b = if hi == 2 { Btn::X2 } else { Btn::X1 };
            c.on_mouse_button(now, b, wp as u32 == WM_XBUTTONDOWN, injected)
        }
        WM_MOUSEWHEEL => c.on_wheel(now, (hi as i16) as i32, false, injected),
        WM_MOUSEHWHEEL => c.on_wheel(now, (hi as i16) as i32, true, injected),
        _ => false,
    })
}

/// 콜백 공통: 어떤 오류든 "통과"로 끝난다. 절대 막히거나 패닉이 밖으로 새지 않는다.
unsafe extern "system" fn kb_proc(code: i32, wp: usize, lp: isize) -> isize {
    if code == 0 && !ABORT.load(Ordering::Relaxed) {
        match catch_unwind(AssertUnwindSafe(|| kb_decide(wp, lp))) {
            Ok(true) => return 1,
            Ok(false) => {}
            Err(_) => ABORT.store(true, Ordering::SeqCst),
        }
    }
    // SAFETY: 받은 인자를 그대로 다음 훅에 넘긴다.
    unsafe { CallNextHookEx(std::ptr::null_mut(), code, wp, lp) }
}

unsafe extern "system" fn ms_proc(code: i32, wp: usize, lp: isize) -> isize {
    if code == 0 && !ABORT.load(Ordering::Relaxed) {
        match catch_unwind(AssertUnwindSafe(|| ms_decide(wp, lp))) {
            Ok(true) => return 1,
            Ok(false) => {}
            Err(_) => ABORT.store(true, Ordering::SeqCst),
        }
    }
    // SAFETY: 받은 인자를 그대로 다음 훅에 넘긴다.
    unsafe { CallNextHookEx(std::ptr::null_mut(), code, wp, lp) }
}

/// 걸려 있는 훅을 푼다(두 번 불러도, 다른 스레드에서 불러도 안전).
fn unhook_all() {
    for slot in [&KB_HOOK, &MS_HOOK] {
        let h = slot.swap(0, Ordering::SeqCst);
        if h != 0 {
            // SAFETY: SetWindowsHookExW 가 돌려준 핸들을 한 번만(swap) 푼다.
            unsafe {
                UnhookWindowsHookEx(h as Handle);
            }
        }
    }
}

// ── 관측·보조 ──

fn self_elevated() -> bool {
    // SAFETY: 가짜 핸들(GetCurrentProcess)로 자기 토큰을 읽고 연 토큰은 닫는다.
    unsafe { token_elevated(GetCurrentProcess()).unwrap_or(false) }
}

/// 프로세스(핸들)의 토큰이 상승(관리자)인가. 못 읽으면 `None`.
unsafe fn token_elevated(process: Handle) -> Option<bool> {
    let mut tok: Handle = std::ptr::null_mut();
    if OpenProcessToken(process, TOKEN_QUERY, &mut tok) == 0 {
        return None;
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
    if ok == 0 {
        None
    } else {
        Some(e.elevated != 0)
    }
}

/// 앞 창이 관리자(상승) 권한 프로그램인가를 **확인**한다: `Some(true/false)`, 앞 창이 없으면 `Some(false)`,
/// 프로세스·토큰을 못 열어 **읽지 못하면 `None`**. 우리 앱이 이미 관리자면 항상 `Some(false)`.
pub fn foreground_elevation() -> Option<bool> {
    if self_elevated() {
        return Some(false);
    }
    // SAFETY: 모든 포인터는 지역 변수, 연 핸들은 닫는다.
    unsafe {
        let w = GetForegroundWindow();
        if w.is_null() {
            return Some(false);
        }
        let mut pid = 0u32;
        GetWindowThreadProcessId(w, &mut pid);
        if pid == 0 {
            return None;
        }
        let h = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, 0, pid);
        if h.is_null() {
            return None;
        }
        let r = token_elevated(h);
        CloseHandle(h);
        r
    }
}

/// 앞 창이 관리자(상승) 권한 프로그램인가. UIPI 때문에 훅이 그 창의 입력을 못 본다.
/// 앞 창이 없으면 `false`, **읽지 못하면 `true`(가로채기를 시작하지 않는 안전한 쪽)**. 알림에는 [`foreground_elevation`] 을 쓴다(읽지 못함을 '관리자'로 알리지 않게).
pub fn foreground_is_elevated() -> bool {
    foreground_elevation().unwrap_or(true)
}

/// 전체화면 게임·발표 모드·방해 금지 등으로 알림을 받지 않는 상태인가(이때는 가로채기를 시작하지 않는다).
pub fn game_or_presentation_mode() -> bool {
    let mut st = 0i32;
    // SAFETY: 지역 변수 포인터 하나를 넘긴다.
    let hr = unsafe { SHQueryUserNotificationState(&mut st) };
    if hr < 0 {
        return false;
    }
    // 1=화면 없음(잠금·화면 보호기) 2=바쁨 3=전체화면 D3D 4=발표 모드
    matches!(st, 1..=4)
}

/// 커서를 옮긴다(가로채기 시작·복귀 때 쓴다).
pub fn warp_cursor(x: i32, y: i32) -> bool {
    // SAFETY: 값 두 개만 넘긴다.
    unsafe { SetCursorPos(x, y) != 0 }
}

pub fn cursor_pos() -> Option<(i32, i32)> {
    let mut p = Point::default();
    // SAFETY: 지역 변수 포인터.
    if unsafe { GetCursorPos(&mut p) } != 0 {
        Some((p.x, p.y))
    } else {
        None
    }
}

fn snapshot_held() -> ([u64; 4], u8) {
    let mut keys = Vec::new();
    let mut buttons = 0u8;
    for vk in 1i32..255 {
        // SAFETY: 값 하나만 넘긴다.
        let down = unsafe { GetAsyncKeyState(vk) } as u16 & 0x8000 != 0;
        if !down {
            continue;
        }
        match vk {
            1 => buttons |= 1,
            2 => buttons |= 2,
            4 => buttons |= 4,
            5 => buttons |= 8,
            6 => buttons |= 16,
            _ => keys.push(vk as u16),
        }
    }
    (bits_from_keys(&keys), buttons)
}

fn send_ended(tx: &SyncSender<GrabEvent>, reason: EndReason, keys: Vec<u16>, buttons: Vec<char>) {
    let ev = GrabEvent::Ended {
        reason,
        pending_keys: keys,
        pending_buttons: buttons,
    };
    // 이 시점에는 훅이 없어 막혀도 시스템 입력에는 영향이 없다. 그래도 짧게만 기다린다.
    for _ in 0..50 {
        match tx.try_send(ev.clone()) {
            Ok(()) => return,
            Err(std::sync::mpsc::TrySendError::Disconnected(_)) => return,
            Err(std::sync::mpsc::TrySendError::Full(_)) => {
                std::thread::sleep(Duration::from_millis(4))
            }
        }
    }
}

/// 가로채기 손잡이. Drop 하면 훅이 풀리고 입력이 노트북으로 돌아온다.
pub struct GrabHandle {
    lease: Arc<Lease>,
    tid: u32,
    done: Mutex<Option<Receiver<()>>>,
    finished: Arc<AtomicBool>,
}

/// 임대 갱신 전용 손잡이(복제해 하트비트 스레드에 줄 수 있다). 원자 변수만 만진다.
#[derive(Clone)]
pub struct Renewer {
    lease: Arc<Lease>,
}

impl Renewer {
    /// 임대를 늘린다. 이미 끝났거나 상한이면 `false`.
    pub fn renew(&self) -> bool {
        self.lease.renew(now_ms())
    }
    pub fn reason(&self) -> EndReason {
        self.lease.reason()
    }
}

impl GrabHandle {
    pub fn renewer(&self) -> Renewer {
        Renewer {
            lease: self.lease.clone(),
        }
    }
    pub fn renew_lease(&self) -> bool {
        self.lease.renew(now_ms())
    }
    /// 풀어 달라고 요청한다(원자 변수만 만지고 즉시 돌아온다). 콜백은 이 순간부터 전부 통과시킨다.
    pub fn release(&self) {
        self.lease.end(EndReason::Released);
        // SAFETY: 값만 넘긴다. 스레드가 이미 끝났으면 그냥 실패한다.
        unsafe {
            PostThreadMessageW(self.tid, WM_QUIT, 0, 0);
        }
    }
    pub fn reason(&self) -> EndReason {
        self.lease.reason()
    }
    pub fn is_active(&self) -> bool {
        self.lease.is_active(now_ms())
    }
}

impl Drop for GrabHandle {
    fn drop(&mut self) {
        self.release();
        let rx = self.done.lock().ok().and_then(|mut g| g.take());
        if let Some(rx) = rx {
            // 훅 스레드가 멈춰 있어도 영원히 기다리지 않는다(콜백은 이미 전부 통과 상태).
            let _ = rx.recv_timeout(Duration::from_millis(1500));
        }
        if !self.finished.load(Ordering::SeqCst) {
            unhook_all();
            ACTIVE.store(false, Ordering::SeqCst);
        }
    }
}

/// 가로채기를 시작한다. 실패하면 아무것도 건드리지 않은 상태로 돌아온다.
/// `anchor`: 실제 커서를 멈춰 둘 화면 좌표(가장자리에서 안쪽으로 40픽셀쯤). 호출 직전에 커서를 거기로 옮긴다.
pub fn grab_start(
    cfg: GrabConfig,
    anchor: (i32, i32),
    tx: SyncSender<GrabEvent>,
) -> Result<GrabHandle, GrabError> {
    if ACTIVE
        .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
        .is_err()
    {
        return Err(GrabError::AlreadyActive);
    }
    // 이 아래에서 실패하면 ACTIVE 를 되돌린다.
    let fail = |e: GrabError| {
        ACTIVE.store(false, Ordering::SeqCst);
        Err(e)
    };
    if foreground_is_elevated() {
        return fail(GrabError::ForegroundElevated);
    }
    if game_or_presentation_mode() {
        return fail(GrabError::GameOrPresentation);
    }
    ABORT.store(false, Ordering::SeqCst);
    let now = now_ms();
    ALIVE_MS.store(now, Ordering::SeqCst);
    let (held_keys, held_buttons) = snapshot_held();
    let lease = Arc::new(Lease::new(&cfg, now));
    warp_cursor(anchor.0, anchor.1);
    let core = HookCore::new(
        lease.clone(),
        cfg.emergency,
        anchor,
        held_keys,
        held_buttons,
        ChanSink(tx.clone()),
    );
    let elevated_self = self_elevated();
    let (ready_tx, ready_rx) = channel::<Result<u32, GrabError>>();
    let (done_tx, done_rx) = channel::<()>();
    let finished = Arc::new(AtomicBool::new(false));
    let t_lease = lease.clone();
    let t_tx = tx.clone();
    let t_finished = finished.clone();
    let spawned = std::thread::Builder::new()
        .name("lb-input-hook".into())
        .spawn(move || {
            hook_thread(core, t_lease, ready_tx, t_tx, elevated_self);
            t_finished.store(true, Ordering::SeqCst);
            ACTIVE.store(false, Ordering::SeqCst);
            let _ = done_tx.send(());
        });
    if spawned.is_err() {
        return fail(GrabError::ThreadFailed);
    }
    let tid = match ready_rx.recv_timeout(Duration::from_secs(3)) {
        Ok(Ok(t)) => t,
        Ok(Err(e)) => {
            // 스레드가 끝나며 ACTIVE 를 끈다. 다시 시도해도 '이미 진행 중'이 되지 않게 그때까지 잠깐 기다린다.
            let _ = done_rx.recv_timeout(Duration::from_secs(1));
            return Err(e);
        }
        Err(_) => {
            lease.end(EndReason::Fault);
            unhook_all();
            return fail(GrabError::ThreadFailed);
        }
    };
    // 와치독: 훅 스레드가 1초 넘게 멈추면 훅을 풀고 알린다.
    let w_lease = lease.clone();
    let w_fin = finished.clone();
    let w_tx = tx;
    let _ = std::thread::Builder::new()
        .name("lb-input-watchdog".into())
        .spawn(move || {
            while !w_fin.load(Ordering::SeqCst) {
                std::thread::sleep(Duration::from_millis(250));
                let now = now_ms();
                if w_lease.reason() == EndReason::Active
                    && now.saturating_sub(ALIVE_MS.load(Ordering::SeqCst)) > 1000
                {
                    w_lease.end(EndReason::HookLost);
                    unhook_all();
                    send_ended(&w_tx, EndReason::HookLost, Vec::new(), Vec::new());
                    // 스레드가 풀려나면 스스로 끝낸다. 영원히 안 풀리면 ACTIVE 만 내려 다음 시작을 허용한다.
                    std::thread::sleep(Duration::from_secs(2));
                    ACTIVE.store(false, Ordering::SeqCst);
                    return;
                }
            }
        });
    Ok(GrabHandle {
        lease,
        tid,
        done: Mutex::new(Some(done_rx)),
        finished,
    })
}

fn hook_thread(
    core: HookCore<ChanSink>,
    lease: Arc<Lease>,
    ready: std::sync::mpsc::Sender<Result<u32, GrabError>>,
    tx: SyncSender<GrabEvent>,
    elevated_self: bool,
) {
    CTX.with(|c| *c.borrow_mut() = Some(core));
    // SAFETY: 이 스레드에서 훅을 걸고, 같은 스레드의 메시지 루프가 콜백을 부른다. 끝나면 반드시 푼다.
    unsafe {
        let module = GetModuleHandleW(std::ptr::null());
        let kb = SetWindowsHookExW(WH_KEYBOARD_LL, kb_proc, module, 0);
        let kb_err = std::io::Error::last_os_error().raw_os_error().unwrap_or(0);
        let ms = if kb.is_null() {
            std::ptr::null_mut()
        } else {
            SetWindowsHookExW(WH_MOUSE_LL, ms_proc, module, 0)
        };
        if kb.is_null() || ms.is_null() {
            let err = if kb.is_null() {
                kb_err
            } else {
                std::io::Error::last_os_error().raw_os_error().unwrap_or(0)
            };
            if !kb.is_null() {
                UnhookWindowsHookEx(kb);
            }
            CTX.with(|c| *c.borrow_mut() = None);
            let _ = ready.send(Err(GrabError::HookFailed(err)));
            return;
        }
        KB_HOOK.store(kb as usize, Ordering::SeqCst);
        MS_HOOK.store(ms as usize, Ordering::SeqCst);
        ALIVE_MS.store(now_ms(), Ordering::SeqCst);
        let _ = ready.send(Ok(GetCurrentThreadId()));
        SetTimer(std::ptr::null_mut(), 1, 8, std::ptr::null_mut());

        let mut msg = Msg {
            hwnd: std::ptr::null_mut(),
            message: 0,
            wparam: 0,
            lparam: 0,
            time: 0,
            pt: Point::default(),
        };
        let mut last_elev = now_ms();
        loop {
            if GetMessageW(&mut msg, std::ptr::null_mut(), 0, 0) <= 0 {
                break;
            }
            if msg.message != WM_TIMER {
                continue;
            }
            let now = now_ms();
            ALIVE_MS.store(now, Ordering::SeqCst);
            with_core(|c| {
                c.flush(now);
                false
            });
            if ABORT.load(Ordering::SeqCst) {
                lease.end(EndReason::Fault);
            }
            if !lease.is_active(now) {
                break;
            }
            if now.saturating_sub(last_elev) >= 500 {
                last_elev = now;
                if !elevated_self && foreground_is_elevated() {
                    lease.end(EndReason::Elevated);
                    break;
                }
            }
        }
        // 어떤 이유로 루프를 나왔든 먼저 "끝"으로 표시하고 훅을 푼다.
        lease.end(EndReason::Released);
        unhook_all();
        KillTimer(std::ptr::null_mut(), 1);
    }
    let (keys, buttons) = CTX
        .with(|c| c.borrow_mut().take())
        .map(|c| c.pending())
        .unwrap_or_default();
    send_ended(&tx, lease.reason(), keys, buttons);
}
