//! 말로 조작: 노트북 화면에 번호표를 띄운다(Windows). 마우스가 그대로 지나가고 글쇠를 빼앗지 않는 맨 위 창 하나다.
//! 20초가 지나거나, 앞 창이 바뀌거나, 창이나 안의 것이 움직이거나, 마우스를 누르면 스스로 사라진다.
use crate::voice_paint::{paint, Mark, Sheet};
use crate::voice_uia::{anchors, Anchors};
use crate::Rect;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{mpsc, Arc, Mutex, Once};
use std::thread::JoinHandle;
use std::time::{Duration, Instant};
use windows::core::w;
use windows::Win32::Foundation::{COLORREF, HWND, LPARAM, LRESULT, POINT, SIZE, WPARAM};
use windows::Win32::Graphics::Gdi::{
    CreateCompatibleDC, CreateDIBSection, DeleteDC, DeleteObject, SelectObject, AC_SRC_ALPHA,
    AC_SRC_OVER, BITMAPINFO, BITMAPINFOHEADER, BI_RGB, BLENDFUNCTION, DIB_RGB_COLORS,
};
use windows::Win32::System::LibraryLoader::GetModuleHandleW;
use windows::Win32::UI::Input::KeyboardAndMouse::GetAsyncKeyState;
use windows::Win32::UI::WindowsAndMessaging::{
    CreateWindowExW, DefWindowProcW, DestroyWindow, DispatchMessageW, GetForegroundWindow,
    IsWindowVisible, PeekMessageW, RegisterClassW, SetWindowPos, ShowWindow, UpdateLayeredWindow,
    HWND_TOPMOST, MSG, PM_REMOVE, SWP_NOACTIVATE, SWP_NOMOVE, SWP_NOSIZE, SW_SHOWNOACTIVATE,
    ULW_ALPHA, WNDCLASSW, WS_EX_LAYERED, WS_EX_NOACTIVATE, WS_EX_TOOLWINDOW, WS_EX_TOPMOST,
    WS_EX_TRANSPARENT, WS_POPUP,
};

const SHOW: Duration = Duration::from_secs(20);

struct Live {
    stop: Arc<AtomicBool>,
    thread: JoinHandle<()>,
}

static LIVE: Mutex<Option<Live>> = Mutex::new(None);

fn front() -> u64 {
    // SAFETY: 값 하나를 읽는다.
    unsafe { GetForegroundWindow() }.0 as usize as u64
}

/// 앞에 있는 창 `win` 위에 번호표를 띄운다. 정말 보이면 참. 말로 조작 실행 스레드에서 부른다.
pub fn marks_show(win: u64, marks: &[Mark]) -> bool {
    marks_hide();
    let (Some(r), Some(all)) = (crate::window_rect(win), crate::desktop_bounds()) else {
        return false;
    };
    let area = Rect {
        left: r.left.max(all.left),
        top: r.top.max(all.top),
        right: r.right.min(all.right),
        bottom: r.bottom.min(all.bottom),
    };
    let k = crate::dpi::of_window(win) as f32 / 96.0;
    let Some(sheet) = paint(marks, area, k.clamp(1.0, 4.0)) else {
        return false;
    };
    let stop = Arc::new(AtomicBool::new(false));
    let (tx, rx) = mpsc::channel();
    let end = stop.clone();
    let made = std::thread::Builder::new()
        .name("lb-voice-marks".into())
        .spawn(move || {
            crate::dpi::make_thread_aware();
            // SAFETY: 만들고 띄우고 없애는 일을 이 스레드에서만 한다.
            unsafe { stay(win, r, &sheet, &end, &tx) };
            end.store(true, Ordering::SeqCst);
        });
    let Ok(thread) = made else {
        return false;
    };
    *LIVE.lock().unwrap_or_else(|e| e.into_inner()) = Some(Live {
        stop: stop.clone(),
        thread,
    });
    let up = rx.recv_timeout(Duration::from_secs(2)).unwrap_or(false);
    if !up {
        marks_hide();
        return false;
    }
    watch(anchors(), stop);
    true
}

/// 번호표를 없앤다. 어느 스레드에서 불러도 된다. 띄운 것이 있었으면 참.
pub fn marks_hide() -> bool {
    let old = LIVE.lock().unwrap_or_else(|e| e.into_inner()).take();
    let Some(old) = old else {
        return false;
    };
    let was = !old.stop.swap(true, Ordering::SeqCst);
    let _ = old.thread.join();
    was
}

/// 안의 것이 움직이는지(넘기기) 따로 본다. 답이 늦은 프로그램 때문에 번호표를 못 없애는 일이 없게 스레드를 나눈다.
fn watch(them: Anchors, stop: Arc<AtomicBool>) {
    let _ = std::thread::Builder::new()
        .name("lb-voice-marks-watch".into())
        .spawn(move || {
            crate::dpi::make_thread_aware();
            them.ready();
            while !stop.load(Ordering::SeqCst) {
                if them.moved() {
                    stop.store(true, Ordering::SeqCst);
                }
                std::thread::sleep(Duration::from_millis(200));
            }
        });
}

// 마우스는 창의 WS_EX_LAYERED | WS_EX_TRANSPARENT 만으로 지나간다(HTTRANSPARENT 는 같은 스레드의 창 사이에서만 뜻이 있어 쓰지 않는다).
unsafe extern "system" fn proc(h: HWND, m: u32, a: WPARAM, b: LPARAM) -> LRESULT {
    DefWindowProcW(h, m, a, b)
}

/// 창을 만들어 그림을 올리고, 없앨 때까지 지킨다.
unsafe fn stay(win: u64, was: Rect, sheet: &Sheet, stop: &AtomicBool, tx: &mpsc::Sender<bool>) {
    static CLASS: Once = Once::new();
    let Ok(me) = GetModuleHandleW(None) else {
        return;
    };
    CLASS.call_once(|| {
        RegisterClassW(&WNDCLASSW {
            lpfnWndProc: Some(proc),
            hInstance: me.into(),
            lpszClassName: w!("LinkBridgeVoiceMarks"),
            ..Default::default()
        });
    });
    let a = sheet.area;
    let Ok(h) = CreateWindowExW(
        WS_EX_LAYERED | WS_EX_TRANSPARENT | WS_EX_TOPMOST | WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW,
        w!("LinkBridgeVoiceMarks"),
        w!(""),
        WS_POPUP,
        a.left,
        a.top,
        a.right - a.left,
        a.bottom - a.top,
        None,
        None,
        me,
        None,
    ) else {
        return;
    };
    let drawn = draw(h, sheet);
    if drawn {
        let _ = ShowWindow(h, SW_SHOWNOACTIVATE);
        let _ = SetWindowPos(
            h,
            HWND_TOPMOST,
            0,
            0,
            0,
            0,
            SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE,
        );
    }
    let _ = tx.send(drawn && IsWindowVisible(h).as_bool() && front() == win);
    let t = Instant::now();
    // 아랫자리는 "지난번 물은 뒤 눌린 적이 있다": 20ms 사이에 눌렀다 뗀 것(폰에서 온 누르기)도 놓치지 않는다.
    let held = || {
        [1, 2, 4]
            .iter()
            .fold(false, |was, b| GetAsyncKeyState(*b) != 0 || was)
    };
    held(); // 띄우기 전에 눌린 것은 잊는다
    let mut msg = MSG::default();
    while drawn && !stop.load(Ordering::SeqCst) && t.elapsed() < SHOW {
        while PeekMessageW(&mut msg, None, 0, 0, PM_REMOVE).as_bool() {
            DispatchMessageW(&msg);
        }
        if front() != win || crate::window_rect(win) != Some(was) || held() {
            break;
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    let _ = DestroyWindow(h);
}

unsafe fn draw(h: HWND, s: &Sheet) -> bool {
    let info = BITMAPINFO {
        bmiHeader: BITMAPINFOHEADER {
            biSize: std::mem::size_of::<BITMAPINFOHEADER>() as u32,
            biWidth: s.w as i32,
            biHeight: -(s.h as i32), // 위에서 아래로
            biPlanes: 1,
            biBitCount: 32,
            biCompression: BI_RGB.0,
            ..Default::default()
        },
        ..Default::default()
    };
    let dc = CreateCompatibleDC(None);
    if dc.is_invalid() {
        return false;
    }
    let mut bits = std::ptr::null_mut();
    let ok = match CreateDIBSection(dc, &info, DIB_RGB_COLORS, &mut bits, None, 0) {
        Ok(bmp) if !bits.is_null() => {
            // 방금 만든 그림 자리의 크기는 정확히 너비×높이×4다.
            std::ptr::copy_nonoverlapping(s.px.as_ptr(), bits.cast::<u8>(), s.w * s.h * 4);
            let old = SelectObject(dc, bmp);
            let blend = BLENDFUNCTION {
                BlendOp: AC_SRC_OVER as u8,
                BlendFlags: 0,
                SourceConstantAlpha: 255,
                AlphaFormat: AC_SRC_ALPHA as u8,
            };
            let to = POINT {
                x: s.area.left,
                y: s.area.top,
            };
            let size = SIZE {
                cx: s.w as i32,
                cy: s.h as i32,
            };
            let done = UpdateLayeredWindow(
                h,
                None,
                Some(&to),
                Some(&size),
                dc,
                Some(&POINT::default()),
                COLORREF(0),
                Some(&blend),
                ULW_ALPHA,
            );
            SelectObject(dc, old);
            let _ = DeleteObject(bmp);
            done.is_ok()
        }
        _ => false,
    };
    let _ = DeleteDC(dc);
    ok
}
