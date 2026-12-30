//! 말로 조작: 시작 메뉴에 있는 프로그램·폴더·설정 화면 열기(Windows).
//! 목록에 있는 것만 바로 가기로 연다. 명령줄·인자는 만들지 않고, 관리자 확인(UAC)은 건드리지 않는다.
use crate::voice_os::{exe_of_id, openable, AppEntry};
use std::path::{Path, PathBuf};
use std::sync::{mpsc, Mutex};
use std::time::{Duration, Instant};
use windows::core::{w, Interface, GUID, HSTRING, PCWSTR, PWSTR, VARIANT};
use windows::Win32::Foundation::HWND;
use windows::Win32::System::Com::{
    CoCreateInstance, CoInitializeEx, CoTaskMemFree, CoUninitialize, IServiceProvider, CLSCTX_ALL,
    COINIT_APARTMENTTHREADED,
};
use windows::Win32::UI::Shell::{
    BHID_EnumItems, FOLDERID_AppsFolder, FOLDERID_CommonPrograms, FOLDERID_Documents,
    FOLDERID_Pictures, FOLDERID_Programs, IEnumShellItems, IShellItem, SHGetKnownFolderItem,
    SHGetKnownFolderPath, ShellExecuteW, KF_FLAG_DEFAULT, SIGDN, SIGDN_NORMALDISPLAY,
    SIGDN_PARENTRELATIVEPARSING,
};
use windows::Win32::UI::Shell::{
    IShellBrowser, IShellItemArray, IShellWindows, SID_STopLevelBrowser, ShellWindows,
    SIGDN_FILESYSPATH, SVGIO_SELECTION,
};
use windows::Win32::UI::WindowsAndMessaging::FindWindowExW;
use windows::Win32::UI::WindowsAndMessaging::SW_SHOWNORMAL;

const MAX_APPS: usize = 2_000;
/// 목록을 다시 읽기까지.
const FRESH: Duration = Duration::from_secs(300);

/// 셸 일은 따로 만든 스레드(STA)에서 하고 `ms`까지만 기다린다: 관리자 확인 창이 떠도 명령 줄이 멈추지 않는다.
fn apart<T: Send + 'static>(ms: u64, f: impl FnOnce() -> T + Send + 'static) -> Option<T> {
    let (tx, rx) = mpsc::channel();
    std::thread::Builder::new()
        .name("lb-voice-shell".into())
        .spawn(move || {
            // SAFETY: 이 스레드의 COM을 열고, 열렸을 때만 같은 스레드에서 닫는다. `f`의 객체는 그 전에 사라진다.
            let com = unsafe { CoInitializeEx(None, COINIT_APARTMENTTHREADED).is_ok() };
            let out = f();
            if com {
                // SAFETY: 위에서 연 것의 짝.
                unsafe { CoUninitialize() };
            }
            let _ = tx.send(out);
        })
        .ok()?;
    rx.recv_timeout(Duration::from_millis(ms)).ok()
}

/// 셸이 준 글을 옮기고 놓아준다.
///
/// # Safety
/// `p`는 셸이 `CoTaskMemAlloc`으로 준 NUL 종료 글이어야 하고 다시 쓰지 않는다.
unsafe fn take(p: PWSTR) -> Option<String> {
    let s = p.to_string().ok();
    CoTaskMemFree(Some(p.0.cast_const().cast()));
    s
}

fn known(id: &GUID) -> Option<PathBuf> {
    // SAFETY: 폴더 번호 상수의 주소를 넘기고, 받은 글은 `take`가 한 번 놓는다.
    unsafe {
        let p = SHGetKnownFolderPath(id, KF_FLAG_DEFAULT, None).ok()?;
        take(p).map(PathBuf::from)
    }
}

pub fn pictures_dir() -> Option<PathBuf> {
    known(&FOLDERID_Pictures)
}

pub fn documents_dir() -> Option<PathBuf> {
    known(&FOLDERID_Documents)
}

fn apps_folder() -> Vec<AppEntry> {
    let name = |it: &IShellItem, kind: SIGDN| {
        // SAFETY: 살아 있는 항목에 물은 글을 `take`가 한 번 놓는다.
        unsafe { it.GetDisplayName(kind).ok().and_then(|p| take(p)) }
    };
    let mut out = Vec::new();
    // SAFETY: (STA 스레드) 형이 있는 COM 호출뿐이고, 받은 개수가 1일 때만 항목을 쓴다.
    unsafe {
        let Ok(dir) =
            SHGetKnownFolderItem::<_, IShellItem>(&FOLDERID_AppsFolder, KF_FLAG_DEFAULT, None)
        else {
            return out;
        };
        let Ok(list) = dir.BindToHandler::<_, IEnumShellItems>(None, &BHID_EnumItems) else {
            return out;
        };
        while out.len() < MAX_APPS {
            let mut one = [None];
            let mut n = 0u32;
            if list.Next(&mut one, Some(&mut n)).is_err() || n == 0 {
                break;
            }
            let Some(it) = one[0].take() else { break };
            if let (Some(name), Some(id)) = (
                name(&it, SIGDN_NORMALDISPLAY),
                name(&it, SIGDN_PARENTRELATIVEPARSING),
            ) {
                let exe = exe_of_id(&id);
                out.push(AppEntry { name, id, exe });
            }
        }
    }
    out
}

/// 시작 메뉴 폴더의 바로 가기(앱 목록을 못 읽을 때만).
fn start_menu() -> Vec<AppEntry> {
    fn walk(dir: &Path, depth: u32, out: &mut Vec<AppEntry>) {
        let Ok(list) = std::fs::read_dir(dir) else {
            return;
        };
        for e in list.flatten() {
            let p = e.path();
            if p.is_dir() {
                if depth < 4 {
                    walk(&p, depth + 1, out);
                }
            } else if p.extension().is_some_and(|x| x.eq_ignore_ascii_case("lnk"))
                && out.len() < MAX_APPS
            {
                if let (Some(name), Some(id)) = (p.file_stem(), p.to_str()) {
                    out.push(AppEntry {
                        name: name.to_string_lossy().into_owned(),
                        id: id.to_string(),
                        exe: String::new(),
                    });
                }
            }
        }
    }
    let mut out = Vec::new();
    for id in [&FOLDERID_Programs, &FOLDERID_CommonPrograms] {
        if let Some(d) = known(id) {
            walk(&d, 0, &mut out);
        }
    }
    out
}

/// 시작 메뉴에 있는 프로그램들.
pub fn apps() -> Vec<AppEntry> {
    static CACHE: Mutex<Option<(Instant, Vec<AppEntry>)>> = Mutex::new(None);
    let mut c = CACHE.lock().unwrap_or_else(|e| e.into_inner());
    if let Some((at, list)) = c.as_ref() {
        if at.elapsed() < FRESH {
            return list.clone();
        }
    }
    let list = apart(8_000, || {
        let mut v = apps_folder();
        if v.is_empty() {
            v = start_menu();
        }
        v.retain(|a| openable(&a.name, &a.id));
        v
    })
    .unwrap_or_default();
    if !list.is_empty() {
        *c = Some((Instant::now(), list.clone()));
    }
    list
}

/// 셸에 "열기"를 부탁한다. 앱이 관리자 권한이면 탐색기를 거쳐 보통 권한으로 연다.
fn shell_open(target: String) -> bool {
    if crate::cmdrun::self_is_elevated() {
        return crate::userproc::spawn_detached("explorer.exe", &[target]);
    }
    let run = move || {
        let t = HSTRING::from(target);
        // SAFETY: 호출 동안 살아 있는 NUL 종료 글만 넘긴다. 인자(parameters)는 늘 비운다.
        let r = unsafe {
            ShellExecuteW(
                HWND::default(),
                w!("open"),
                &t,
                PCWSTR::null(),
                PCWSTR::null(),
                SW_SHOWNORMAL,
            )
        };
        r.0 as isize > 32
    };
    // 시간이 넘으면 관리자 확인 창을 기다리는 중일 수 있다: 보낸 것으로 본다.
    apart(3_000, run).unwrap_or(true)
}

/// [`apps`]가 준 것만 연다(그 밖의 글은 거절).
pub fn launch_app(id: &str) -> bool {
    if !apps().iter().any(|a| a.id == id) {
        return false;
    }
    let link = Path::new(id);
    if link.is_absolute() && id.to_lowercase().ends_with(".lnk") {
        return shell_open(id.to_string());
    }
    shell_open(format!("shell:AppsFolder\\{id}"))
}

/// `shell:`·`ms-settings:`로 시작하는 고정 글만 연다.
pub fn open_fixed(target: &'static str) -> bool {
    (target.starts_with("shell:") || target.starts_with("ms-settings:"))
        && shell_open(target.to_string())
}

/// 그 탐색기 창(지금 보이는 탭)에서 고른 파일·폴더의 길. 창을 찾지 못하면 `None`.
pub fn selected_files(win: u64) -> Option<Vec<PathBuf>> {
    apart(3_000, move || {
        // SAFETY: 셸이 준 살아 있는 COM 객체만 부르고, 받은 글은 `take`가 한 번 놓는다. 창 번호는 값으로만 견준다.
        unsafe {
            let all: IShellWindows = CoCreateInstance(&ShellWindows, None, CLSCTX_ALL).ok()?;
            let top = HWND(win as usize as *mut core::ffi::c_void);
            // 윈도 11의 탭: 지금 보이는 탭이 첫 번째 자식이다. 없으면(윈도 10) 창 자체.
            let shown =
                FindWindowExW(top, HWND::default(), w!("ShellTabWindowClass"), None).unwrap_or(top);
            for i in 0..all.Count().ok()? {
                let Ok(one) = all.Item(&VARIANT::from(i)) else {
                    continue;
                };
                let Ok(sp) = one.cast::<IServiceProvider>() else {
                    continue;
                };
                let Ok(browser) = sp.QueryService::<IShellBrowser>(&SID_STopLevelBrowser) else {
                    continue;
                };
                if browser.GetWindow().ok() != Some(shown) {
                    continue;
                }
                let view = browser.QueryActiveShellView().ok()?;
                // 고른 것이 없으면 실패로 온다.
                let Ok(items) = view.GetItemObject::<IShellItemArray>(SVGIO_SELECTION) else {
                    return Some(Vec::new());
                };
                let mut out = Vec::new();
                for k in 0..items.GetCount().ok()?.min(16) {
                    let it = items.GetItemAt(k).ok()?;
                    let p = it.GetDisplayName(SIGDN_FILESYSPATH).ok()?;
                    out.push(PathBuf::from(take(p)?));
                }
                return Some(out);
            }
            None
        }
    })
    .flatten()
}
