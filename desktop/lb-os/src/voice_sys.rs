//! 말로 조작: 앞 창 확인, 단축키, 소리 크기, 화면 밝기, 재생, 잠자기·끄기, 네트워크 이름(Windows).
use crate::voice_os::{Acted, FrontGate, Pointer, UiPlace};
use crate::Rect;
use std::sync::mpsc;
use std::time::Duration;
use windows::core::{w, BSTR, HSTRING, PCWSTR, VARIANT};
use windows::Media::Control::{
    GlobalSystemMediaTransportControlsSession as Session,
    GlobalSystemMediaTransportControlsSessionManager as Sessions,
    GlobalSystemMediaTransportControlsSessionPlaybackStatus as Status,
};
use windows::Win32::Foundation::{
    CloseHandle, GetLastError, ERROR_SUCCESS, HANDLE, HWND, LUID, POINT,
};
use windows::Win32::Media::Audio::Endpoints::{IAudioEndpointVolume, IAudioMeterInformation};
use windows::Win32::Media::Audio::{eMultimedia, eRender, IMMDeviceEnumerator, MMDeviceEnumerator};
use windows::Win32::Networking::NetworkListManager::{
    INetworkListManager, NetworkListManager, NLM_ENUM_NETWORK_CONNECTED,
};
use windows::Win32::Security::{
    AdjustTokenPrivileges, LookupPrivilegeValueW, LUID_AND_ATTRIBUTES, SE_PRIVILEGE_ENABLED,
    TOKEN_ADJUST_PRIVILEGES, TOKEN_PRIVILEGES, TOKEN_QUERY,
};
use windows::Win32::System::Com::{
    CoCreateInstance, CoInitializeEx, CoSetProxyBlanket, CLSCTX_ALL, CLSCTX_INPROC_SERVER,
    COINIT_MULTITHREADED, EOAC_NONE, RPC_C_AUTHN_LEVEL_CALL, RPC_C_IMP_LEVEL_IMPERSONATE,
};
use windows::Win32::System::Power::{
    GetPwrCapabilities, SetSuspendState, SYSTEM_POWER_CAPABILITIES,
};
use windows::Win32::System::Rpc::{RPC_C_AUTHN_WINNT, RPC_C_AUTHZ_NONE};
use windows::Win32::System::Shutdown::{
    AbortSystemShutdownW, InitiateSystemShutdownExW, SHTDN_REASON_FLAG_PLANNED,
    SHTDN_REASON_MAJOR_OTHER,
};
use windows::Win32::System::SystemInformation::GetSystemTimeAsFileTime;
use windows::Win32::System::Threading::{GetCurrentProcess, OpenProcessToken};
use windows::Win32::System::Wmi::{
    IWbemClassObject, IWbemLocator, IWbemServices, WbemLocator, WBEM_FLAG_FORWARD_ONLY,
    WBEM_FLAG_RETURN_IMMEDIATELY, WBEM_FLAG_RETURN_WBEM_COMPLETE,
};
use windows::Win32::UI::Input::KeyboardAndMouse::{
    MapVirtualKeyW, SendInput, INPUT, INPUT_0, INPUT_KEYBOARD, KEYBDINPUT, KEYBD_EVENT_FLAGS,
    KEYEVENTF_EXTENDEDKEY, KEYEVENTF_KEYUP, MAPVK_VK_TO_VSC_EX, VIRTUAL_KEY,
};
use windows::Win32::UI::Shell::{SHGetSetSettings, SHELLSTATEA, SSF_DOUBLECLICKINWEBVIEW};
use windows::Win32::UI::WindowsAndMessaging::{
    GetAncestor, GetClassNameW, GetCursorPos, GetForegroundWindow, GetSystemMetrics, GetWindow,
    PostMessageW, SetCursorPos, SystemParametersInfoW, WindowFromPoint, GA_ROOT, GW_OWNER,
    HWND_BROADCAST, SC_MONITORPOWER, SM_CXSCREEN, SM_CYSCREEN, SM_SWAPBUTTON,
    SPI_GETWHEELSCROLLLINES, SYSTEM_PARAMETERS_INFO_UPDATE_FLAGS, WM_SYSCOMMAND,
};

fn com() {
    // SAFETY: 이 스레드의 COM을 연다. 부르는 스레드(말로 조작 실행)는 앱과 함께 살아서 닫지 않는다. 이미 열렸으면 해가 없다.
    unsafe {
        let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
    }
}

// ── 앞 창 ──

/// 윈도우 보안(백신 설정)과 윈도우 비밀번호를 묻는 창.
fn guards(f: &crate::selfdiag::Front) -> bool {
    let exe = f.exe.as_deref().unwrap_or_default().to_ascii_lowercase();
    matches!(
        exe.as_str(),
        "sechealthui.exe" | "securityhealthhost.exe" | "credentialuibroker.exe"
    ) || (exe == "applicationframehost.exe"
        && ["Windows 보안", "Windows Security"].contains(&f.title.trim()))
}

/// `win`이 `parent`가 띄운(소유한) 창인가. 대화 상자 위의 대화 상자까지 본다.
pub fn owned_by(win: u64, parent: u64) -> bool {
    let mut h = HWND(win as usize as *mut core::ffi::c_void);
    for _ in 0..8 {
        // SAFETY: 창 번호 값만 넘긴다. 주인이 없으면 오류를 돌려준다.
        match unsafe { GetWindow(h, GW_OWNER) } {
            Ok(o) if o.0 as usize as u64 == parent => return true,
            Ok(o) if !o.is_invalid() => h = o,
            _ => return false,
        }
    }
    false
}

/// 창의 종류 이름.
pub fn window_class(id: u64) -> String {
    let mut b = [0u16; 128];
    // SAFETY: 지역 배열에 받는다. 닫힌 창이면 0을 돌려준다.
    let n = unsafe { GetClassNameW(HWND(id as usize as *mut core::ffi::c_void), &mut b) };
    String::from_utf16_lossy(&b[..usize::try_from(n).unwrap_or(0).min(b.len())])
}

/// 앞 창이 잠금 화면·관리자·보안 프로그램·우리 창인가.
pub fn front_gate() -> FrontGate {
    if crate::input_desktop().as_deref() != Some("Default") {
        return FrontGate::Locked;
    }
    crate::front_info().map_or(FrontGate::Free, |f| gate_of(&f))
}

fn gate_of(f: &crate::selfdiag::Front) -> FrontGate {
    if f.exe
        .as_deref()
        .is_some_and(|e| e.eq_ignore_ascii_case("lockapp.exe"))
    {
        FrontGate::Locked
    } else if f.ours {
        FrontGate::Own
    } else if f.security().is_some() || guards(f) {
        FrontGate::Security
    } else if f.denied || f.integrity.is_some_and(|r| r >= 0x3000) {
        FrontGate::Admin
    } else {
        FrontGate::Free
    }
}

/// 앞 창. 바탕화면·작업 표시줄·우리 창이면 `None`. 창 목록에 없는 대화 상자도 돌려준다.
pub fn front_window() -> Option<crate::WinInfo> {
    // SAFETY: 값 하나를 읽는다.
    let id = unsafe { GetForegroundWindow() }.0 as usize as u64;
    if id == 0 {
        return None;
    }
    if let Some(w) = crate::list_windows().into_iter().find(|w| w.id == id) {
        return Some(w);
    }
    let f = crate::front_info()?;
    let shell = matches!(
        f.class.as_deref(),
        Some("Progman" | "WorkerW" | "Shell_TrayWnd" | "Shell_SecondaryTrayWnd")
    );
    if f.ours || shell || f.minimized || !f.visible {
        return None;
    }
    Some(crate::WinInfo {
        id,
        title: f.title,
        exe: f.exe.unwrap_or_default().to_ascii_lowercase(),
        rect: crate::window_rect(id)?,
        minimized: false,
        elevated: false,
        elevated_known: false,
    })
}

pub fn monitor_count() -> usize {
    crate::monitors().len()
}

// ── 키·휠 ──

/// 오른쪽 숫자판이 아닌 쪽 키(확장 키)인가. 표시가 빠지면 숫자판 키로 읽힌다.
fn extended(vk: u16) -> bool {
    matches!(vk, 0x21..=0x28 | 0x2D | 0x2E | 0x5B | 0x5C | 0xA6..=0xB7)
}

fn key(vk: u16, up: bool) -> INPUT {
    // SAFETY: 값 변환 조회.
    let scan = unsafe { MapVirtualKeyW(u32::from(vk), MAPVK_VK_TO_VSC_EX) };
    let mut flags = KEYBD_EVENT_FLAGS(0);
    if extended(vk) || scan >> 8 == 0xE0 {
        flags |= KEYEVENTF_EXTENDEDKEY;
    }
    if up {
        flags |= KEYEVENTF_KEYUP;
    }
    INPUT {
        r#type: INPUT_KEYBOARD,
        Anonymous: INPUT_0 {
            ki: KEYBDINPUT {
                wVk: VIRTUAL_KEY(vk),
                wScan: (scan & 0xFF) as u16,
                dwFlags: flags,
                time: 0,
                dwExtraInfo: 0,
            },
        },
    }
}

/// 차례로 누르고 거꾸로 뗀다(한 번에 넣어 사이에 다른 입력이 끼지 않는다). 다 못 넣었으면 뗌을 다시 보낸다.
pub fn chord(keys: &[u16]) -> bool {
    let mut v: Vec<INPUT> = keys.iter().map(|k| key(*k, false)).collect();
    let ups: Vec<INPUT> = keys.iter().rev().map(|k| key(*k, true)).collect();
    v.extend_from_slice(&ups);
    let size = std::mem::size_of::<INPUT>() as i32;
    // SAFETY: 올바른 모양의 목록과 한 칸의 크기를 넘긴다.
    unsafe {
        let ok = SendInput(&v, size) as usize == v.len();
        if !ok {
            SendInput(&ups, size);
        }
        ok
    }
}

/// 그 창 위에서 휠을 돌린다. 마우스가 다른 곳에 있을 때만 창 가운데로 옮긴다.
pub fn wheel_on(win: Option<u64>, notches: i32) -> bool {
    over_window(win) && crate::mouse_wheel(notches)
}

/// 그 창을 줄 수만큼 넘긴다(양수 = 위). 한 칸에 몇 줄인지는 윈도 설정을 따른다.
pub fn wheel_lines(win: Option<u64>, lines: i32) -> bool {
    let mut per = 3u32;
    // SAFETY: 지역 변수에 값 하나를 받는다.
    let known = unsafe {
        SystemParametersInfoW(
            SPI_GETWHEELSCROLLLINES,
            0,
            Some((&raw mut per).cast()),
            SYSTEM_PARAMETERS_INFO_UPDATE_FLAGS(0),
        )
    };
    // '한 화면씩'(u32::MAX)이나 0으로 해 둔 컴퓨터에서는 줄로 셀 수 없다.
    if known.is_err() || !(1..=100).contains(&per) {
        return false;
    }
    over_window(win) && crate::mouse_wheel_by(lines * 120 / per as i32)
}

/// 휠이 그 창에 가게 마우스를 놓는다. 브라우저에서는 페이지 위여야 한다(탭 줄·주소창 위에서는 넘어가지 않는다).
fn over_window(win: Option<u64>) -> bool {
    let Some(id) = win else {
        return true;
    };
    let class = window_class(id);
    let web = class.starts_with("Chrome_WidgetWin") || class.starts_with("MozillaWindow");
    let mut page = web.then(|| crate::voice_uia::ui_page_rect(id)).flatten();
    // 브라우저는 처음 물으면 본문 자리를 아직 모를 때가 있다. 잠깐 다시 묻는다.
    for _ in 0..3 {
        if !web || page.is_some() {
            break;
        }
        std::thread::sleep(Duration::from_millis(120));
        page = crate::voice_uia::ui_page_rect(id);
    }
    // 그래도 모르면 창 가운데로 간다(탭 줄 위에 그대로 두지 않는다).
    let lost = web && page.is_none();
    // SAFETY: 지역 변수 주소와 값만 넘긴다.
    unsafe {
        let mut p = POINT::default();
        let over = !lost
            && GetCursorPos(&mut p).is_ok()
            && GetAncestor(WindowFromPoint(p), GA_ROOT).0 as usize as u64 == id
            && page.is_none_or(|r| {
                (r.left..r.right).contains(&p.x) && (r.top..r.bottom).contains(&p.y)
            });
        if over {
            return true;
        }
        let Some(r) = page.or_else(|| crate::window_rect(id)) else {
            return false;
        };
        let moved = SetCursorPos((r.left + r.right) / 2, (r.top + r.bottom) / 2).is_ok();
        // 프로그램이 마우스가 온 것을 알 틈.
        std::thread::sleep(Duration::from_millis(60));
        moved
    }
}

/// 마우스를 그 자리로 옮기고 정말 간 자리를 준다(화면 밖이면 가장자리에서 멈춘다).
pub fn cursor_to(x: i32, y: i32) -> Option<(i32, i32)> {
    let mut p = POINT::default();
    // SAFETY: 지역 변수 주소와 값만 넘긴다.
    unsafe {
        SetCursorPos(x, y).ok()?;
        GetCursorPos(&mut p).ok()?;
    }
    Some((p.x, p.y))
}

pub fn cursor_at() -> Option<(i32, i32)> {
    let mut p = POINT::default();
    // SAFETY: 지역 변수 주소만 넘긴다.
    unsafe { GetCursorPos(&mut p) }.ok()?;
    Some((p.x, p.y))
}

/// 주 화면의 (너비, 높이). 왼쪽 위가 (0, 0)이다.
pub fn main_screen() -> Option<(i32, i32)> {
    // SAFETY: 값을 읽는다.
    let (w, h) = unsafe { (GetSystemMetrics(SM_CXSCREEN), GetSystemMetrics(SM_CYSCREEN)) };
    (w > 0 && h > 0).then_some((w, h))
}

/// 마우스 자리와 그 밑의 가장 바깥 창.
fn cursor() -> Option<((i32, i32), u64)> {
    let mut p = POINT::default();
    // SAFETY: 지역 변수 주소와 값만 넘긴다.
    let w = unsafe {
        GetCursorPos(&mut p).ok()?;
        GetAncestor(WindowFromPoint(p), GA_ROOT)
    };
    (!w.is_invalid()).then_some(((p.x, p.y), w.0 as usize as u64))
}

/// 마우스 바로 밑에 있는 것.
pub fn pointer() -> Option<Pointer> {
    if crate::input_desktop().as_deref() != Some("Default") {
        return None;
    }
    let (at, win) = cursor()?;
    let f = crate::under_cursor_info()?;
    let ui = crate::voice_uia::ui_at(at.0, at.1);
    // SAFETY: 지역 구조체에 값을 받기만 한다(`false` = 바꾸지 않고 읽기).
    let one_click = unsafe {
        let mut s = SHELLSTATEA::default();
        SHGetSetSettings(Some(&mut s), SSF_DOUBLECLICKINWEBVIEW, false);
        s._bitfield1 & (1 << 5) == 0
    };
    let (place, names, file, kind) = ui.map_or_else(
        || (UiPlace::Unknown, Vec::new(), false, String::new()),
        |a| (a.place, a.names, a.file, a.kind),
    );
    Some(Pointer {
        at,
        win,
        exe: f.exe.as_deref().unwrap_or_default().to_ascii_lowercase(),
        class: window_class(win),
        gate: gate_of(&f),
        place,
        names,
        file,
        kind,
        one_click,
    })
}

/// 마우스가 아직 그 자리 그 창 위에 있을 때만 `times`번 누른다(`l`·`r`·`m`). 왼손잡이 설정이면 좌우를 맞춘다.
pub fn click_at(button: char, times: u8, at: &Pointer) -> bool {
    if cursor() != Some((at.at, at.win)) {
        return false;
    }
    // SAFETY: 값 하나를 읽는다.
    let swapped = unsafe { GetSystemMetrics(SM_SWAPBUTTON) } != 0;
    let b = match button {
        'l' if swapped => 'r',
        'r' if swapped => 'l',
        b => b,
    };
    (0..times).all(|_| crate::mouse_button(b, true) & crate::mouse_button(b, false))
}

/// 마우스가 그 자리에 있고 거기가 `win` 창일 때만 왼쪽 단추를 누른다(화면 글자 인식으로 찾은 곳).
pub fn click_point(win: u64, x: i32, y: i32) -> bool {
    if cursor() != Some(((x, y), win)) {
        return false;
    }
    // SAFETY: 값 하나를 읽는다.
    let b = if unsafe { GetSystemMetrics(SM_SWAPBUTTON) } != 0 {
        'r'
    } else {
        'l'
    };
    crate::mouse_button(b, true) & crate::mouse_button(b, false)
}

/// 화면 전체 한 장(너비, 높이, BGRA).
pub fn grab_desktop() -> Option<(u32, u32, Vec<u8>)> {
    let r: Rect = crate::desktop_bounds()?;
    let mut c = crate::Capturer::new(r)?;
    let (w, h) = c.size();
    let px = c.grab()?;
    (px.len() >= w as usize * h as usize * 4).then_some((w, h, px))
}

// ── 소리 ──

fn endpoint() -> Option<IAudioEndpointVolume> {
    com();
    // SAFETY: 형이 있는 COM 호출뿐이다.
    unsafe {
        let e: IMMDeviceEnumerator =
            CoCreateInstance(&MMDeviceEnumerator, None, CLSCTX_ALL).ok()?;
        e.GetDefaultAudioEndpoint(eRender, eMultimedia)
            .ok()?
            .Activate(CLSCTX_ALL, None)
            .ok()
    }
}

/// 지금 기본 출력 장치에서 소리가 나고 있나(크기만 보고 내용은 읽지 않는다).
pub fn sound_playing() -> bool {
    com();
    // SAFETY: 형이 있는 COM 호출뿐이다.
    unsafe {
        let peak = || -> Option<f32> {
            let e: IMMDeviceEnumerator =
                CoCreateInstance(&MMDeviceEnumerator, None, CLSCTX_ALL).ok()?;
            let m: IAudioMeterInformation = e
                .GetDefaultAudioEndpoint(eRender, eMultimedia)
                .ok()?
                .Activate(CLSCTX_ALL, None)
                .ok()?;
            m.GetPeakValue().ok()
        };
        peak().is_some_and(|p| p > 0.001)
    }
}

/// (크기 0~100, 음소거).
pub fn volume() -> Option<(u8, bool)> {
    let v = endpoint()?;
    // SAFETY: 살아 있는 COM 객체의 값을 읽는다.
    unsafe {
        let x = v.GetMasterVolumeLevelScalar().ok()?;
        let m = v.GetMute().ok()?.as_bool();
        Some(((x.clamp(0.0, 1.0) * 100.0).round() as u8, m))
    }
}

pub fn set_volume(level: Option<u8>, mute: Option<bool>) -> bool {
    let Some(v) = endpoint() else { return false };
    // SAFETY: 살아 있는 COM 객체에 값을 넘긴다. 이벤트 구분 번호는 비운다.
    unsafe {
        level.is_none_or(|l| {
            v.SetMasterVolumeLevelScalar(f32::from(l.min(100)) / 100.0, std::ptr::null())
                .is_ok()
        }) && mute.is_none_or(|m| v.SetMute(m, std::ptr::null()).is_ok())
    }
}

// ── 밝기(노트북 화면만: WMI) ──

fn wmi() -> Option<IWbemServices> {
    com();
    let none = BSTR::new();
    // SAFETY: 형이 있는 COM 호출뿐이다. 연결 보안은 이 연결에만 건다.
    unsafe {
        let loc: IWbemLocator = CoCreateInstance(&WbemLocator, None, CLSCTX_INPROC_SERVER).ok()?;
        // 0x80 = 답이 없으면 2분 안에 포기(WBEM_FLAG_CONNECT_USE_MAX_WAIT).
        let s = loc
            .ConnectServer(
                &BSTR::from("ROOT\\WMI"),
                &none,
                &none,
                &none,
                0x80,
                &none,
                None,
            )
            .ok()?;
        CoSetProxyBlanket(
            &s,
            RPC_C_AUTHN_WINNT,
            RPC_C_AUTHZ_NONE,
            PCWSTR::null(),
            RPC_C_AUTHN_LEVEL_CALL,
            RPC_C_IMP_LEVEL_IMPERSONATE,
            None,
            EOAC_NONE,
        )
        .ok()?;
        Some(s)
    }
}

fn first(s: &IWbemServices, query: &str) -> Option<IWbemClassObject> {
    // SAFETY: 고정된 질문만 보내고 1.5초까지만 기다린다.
    unsafe {
        let e = s
            .ExecQuery(
                &BSTR::from("WQL"),
                &BSTR::from(query),
                WBEM_FLAG_FORWARD_ONLY | WBEM_FLAG_RETURN_IMMEDIATELY,
                None,
            )
            .ok()?;
        let mut one = [None];
        let mut n = 0u32;
        let _ = e.Next(1_500, &mut one, &mut n);
        one[0].take().filter(|_| n == 1)
    }
}

fn prop(o: &IWbemClassObject, name: PCWSTR) -> Option<VARIANT> {
    let mut v = VARIANT::default();
    // SAFETY: 비어 있는 지역 변수에 값을 받는다.
    unsafe { o.Get(name, 0, &mut v, None, None).ok()? };
    Some(v)
}

pub fn brightness() -> Option<u8> {
    let o = first(
        &wmi()?,
        "SELECT CurrentBrightness FROM WmiMonitorBrightness WHERE Active=TRUE",
    )?;
    let v = prop(&o, w!("CurrentBrightness"))?;
    u8::try_from(i32::try_from(&v).ok()?).ok()
}

pub fn set_brightness(level: u8) -> bool {
    let go = || -> Option<()> {
        let s = wmi()?;
        let o = first(
            &s,
            "SELECT * FROM WmiMonitorBrightnessMethods WHERE Active=TRUE",
        )?;
        let path = BSTR::try_from(&prop(&o, w!("__PATH"))?).ok()?;
        // SAFETY: 형이 있는 COM 호출뿐이고 받은 객체가 있을 때만 쓴다.
        unsafe {
            let mut class = None;
            s.GetObject(
                &BSTR::from("WmiMonitorBrightnessMethods"),
                WBEM_FLAG_RETURN_WBEM_COMPLETE,
                None,
                Some(&mut class),
                None,
            )
            .ok()?;
            let (mut sig, mut out) = (None, None);
            class?
                .GetMethod(w!("WmiSetBrightness"), 0, &mut sig, &mut out)
                .ok()?;
            let args = sig?.SpawnInstance(0).ok()?;
            args.Put(w!("Timeout"), 0, &VARIANT::from(0i32), 0).ok()?;
            args.Put(w!("Brightness"), 0, &VARIANT::from(level.min(100)), 0)
                .ok()?;
            s.ExecMethod(
                &path,
                &BSTR::from("WmiSetBrightness"),
                WBEM_FLAG_RETURN_WBEM_COMPLETE,
                None,
                &args,
                None,
                None,
            )
            .ok()
        }
    };
    go().is_some()
}

// ── 재생 ──

/// 재생 중인 프로그램(브라우저·음악 앱)에 부탁한다. 답이 없는 프로그램 때문에 명령 줄이 멈추지 않게 따로 돌린다.
fn on_media(f: impl FnOnce(Session) -> windows::core::Result<Acted> + Send + 'static) -> Acted {
    let (tx, rx) = mpsc::channel();
    let job = move || {
        com();
        let now = || Sessions::RequestAsync()?.get()?.GetCurrentSession();
        let _ = tx.send(now().and_then(f).unwrap_or(Acted::Failed));
    };
    let started = std::thread::Builder::new()
        .name("lb-voice-media".into())
        .spawn(job)
        .is_ok();
    if !started {
        return Acted::Failed;
    }
    rx.recv_timeout(Duration::from_secs(3))
        .unwrap_or(Acted::Sent)
}

/// 재생/멈춤을 부탁하고 그렇게 됐는지 본다.
pub fn media_playing(play: bool) -> Acted {
    on_media(move |s| {
        let want = if play {
            Status::Playing
        } else {
            Status::Paused
        };
        let now = || s.GetPlaybackInfo().and_then(|i| i.PlaybackStatus());
        if now()? == want {
            return Ok(Acted::Done);
        }
        let took = if play {
            s.TryPlayAsync()?.get()?
        } else {
            s.TryPauseAsync()?.get()?
        };
        if !took {
            return Ok(Acted::Failed);
        }
        for _ in 0..8 {
            if now()? == want {
                return Ok(Acted::Done);
            }
            std::thread::sleep(Duration::from_millis(100));
        }
        Ok(Acted::Sent)
    })
}

/// 1초를 100나노초로 센 것.
const SECOND: i64 = 10_000_000;

/// 재생 중인 것의 지금 자리(100나노초). 프로그램이 마지막으로 알린 뒤 흐른 만큼을 더한다.
fn media_now(s: &Session) -> windows::core::Result<i64> {
    let t = s.GetTimelineProperties()?;
    let at = t.Position()?.Duration;
    if s.GetPlaybackInfo()?.PlaybackStatus()? != Status::Playing {
        return Ok(at);
    }
    // SAFETY: 값 하나를 읽는다.
    let f = unsafe { GetSystemTimeAsFileTime() };
    let now = (i64::from(f.dwHighDateTime) << 32) | i64::from(f.dwLowDateTime);
    let gone = now - t.LastUpdatedTime()?.UniversalTime;
    // 알린 때를 안 적는 프로그램이면 알 수 없다(하루가 넘으면 틀린 값으로 본다).
    Ok(if (0..86_400 * SECOND).contains(&gone) {
        at + gone
    } else {
        at
    })
}

/// 재생 중인 것을 `delta_s`초 넘긴다. 자리를 정할 수 있게 해 둔 프로그램에서만 되고, 간 자리를 다시 읽어 본다.
pub fn media_seek(delta_s: i32) -> Acted {
    on_media(move |s| {
        if !s
            .GetPlaybackInfo()?
            .Controls()?
            .IsPlaybackPositionEnabled()?
        {
            return Ok(Acted::Failed);
        }
        let t = s.GetTimelineProperties()?;
        let (lo, hi) = (t.MinSeekTime()?.Duration, t.MaxSeekTime()?.Duration);
        if hi <= lo {
            return Ok(Acted::Failed);
        }
        let to = (media_now(&s)? + i64::from(delta_s) * SECOND).clamp(lo, hi);
        if !s.TryChangePlaybackPositionAsync(to)?.get()? {
            return Ok(Acted::Failed);
        }
        for _ in 0..10 {
            std::thread::sleep(Duration::from_millis(100));
            if (media_now(&s)? - to).abs() <= 2 * SECOND {
                return Ok(Acted::Done);
            }
        }
        Ok(Acted::Sent)
    })
}

// ── 전원 ──

/// 끄기·잠자기에 필요한 권한을 켠다(보통 사용자에게 있는 권한이다).
fn power_right() -> bool {
    // SAFETY: 지역 변수 주소만 넘기고 연 핸들은 닫는다.
    unsafe {
        let mut t = HANDLE::default();
        if OpenProcessToken(
            GetCurrentProcess(),
            TOKEN_ADJUST_PRIVILEGES | TOKEN_QUERY,
            &mut t,
        )
        .is_err()
        {
            return false;
        }
        let mut id = LUID::default();
        let ok = LookupPrivilegeValueW(PCWSTR::null(), w!("SeShutdownPrivilege"), &mut id).is_ok()
            && {
                let p = TOKEN_PRIVILEGES {
                    PrivilegeCount: 1,
                    Privileges: [LUID_AND_ATTRIBUTES {
                        Luid: id,
                        Attributes: SE_PRIVILEGE_ENABLED,
                    }],
                };
                // 권한이 없으면 성공으로 답하면서 마지막 오류에만 남긴다.
                AdjustTokenPrivileges(t, false, Some(&p), 0, None, None).is_ok()
                    && GetLastError() == ERROR_SUCCESS
            };
        let _ = CloseHandle(t);
        ok
    }
}

/// `delay_s`초 뒤 끄거나 다시 시작한다. 윈도가 노트북 화면에도 알린다. 저장 안 한 프로그램을 억지로 닫지 않는다.
pub fn power_off(restart: bool, delay_s: u32) -> bool {
    let msg = HSTRING::from(if restart {
        "폰에서 말로 시켜서 곧 다시 시작해요. 폰에서 '취소'라고 하면 멈춰요."
    } else {
        "폰에서 말로 시켜서 곧 꺼요. 폰에서 '취소'라고 하면 멈춰요."
    });
    power_right()
        // SAFETY: 호출 동안 살아 있는 글과 값만 넘긴다.
        && unsafe {
            InitiateSystemShutdownExW(
                PCWSTR::null(),
                &msg,
                delay_s,
                false,
                restart,
                SHTDN_REASON_MAJOR_OTHER | SHTDN_REASON_FLAG_PLANNED,
            )
            .is_ok()
        }
}

pub fn power_abort() -> bool {
    // SAFETY: 이 컴퓨터(빈 이름)의 예약된 끄기를 멈춘다.
    power_right() && unsafe { AbortSystemShutdownW(PCWSTR::null()).is_ok() }
}

/// 화면을 끈다(마우스나 자판을 건드리면 다시 켜진다).
pub fn screen_off() -> bool {
    // SAFETY: 값만 넘긴다.
    unsafe {
        PostMessageW(
            HWND_BROADCAST,
            WM_SYSCOMMAND,
            windows::Win32::Foundation::WPARAM(SC_MONITORPOWER as usize),
            windows::Win32::Foundation::LPARAM(2),
        )
        .is_ok()
    }
}

/// 잠자기. 요즘 노트북(모던 대기)은 화면을 끄면 스스로 잔다.
pub fn sleep_now() -> bool {
    // SAFETY: 지역 구조체에 값을 받고, 나머지는 값만 넘긴다.
    unsafe {
        let mut c = SYSTEM_POWER_CAPABILITIES::default();
        let known = GetPwrCapabilities(&mut c).as_bool();
        if known && c.AoAc.as_bool() && !c.SystemS3.as_bool() {
            return screen_off();
        }
        power_right() && SetSuspendState(false, false, false).as_bool()
    }
}

// ── 네트워크 ──

/// 지금 연결된 네트워크 이름과 인터넷이 되는지. 인터넷이 되는 쪽을 먼저.
pub fn network() -> Option<(String, bool)> {
    com();
    // SAFETY: 형이 있는 COM 호출뿐이고 받은 개수가 1일 때만 쓴다.
    unsafe {
        let m: INetworkListManager =
            CoCreateInstance(&NetworkListManager, None, CLSCTX_ALL).ok()?;
        let list = m.GetNetworks(NLM_ENUM_NETWORK_CONNECTED).ok()?;
        let mut best: Option<(String, bool)> = None;
        for _ in 0..16 {
            let mut one = [None];
            let mut n = 0u32;
            if list.Next(&mut one, Some(&mut n)).is_err() || n == 0 {
                break;
            }
            let Some(x) = one[0].take() else { break };
            let net = x.IsConnectedToInternet().is_ok_and(|b| b.as_bool());
            let Ok(name) = x.GetName() else { continue };
            if best.is_none() || (net && !best.as_ref().is_some_and(|b| b.1)) {
                best = Some((name.to_string(), net));
            }
        }
        best
    }
}
