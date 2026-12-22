//! 실제 Windows 데스크톱에서 도는 시험: '창을 모두 내린 뒤' 실제 주입·캡처·DPI 가 되는가.
//! 대화형 데스크톱이 없는 곳(일부 CI 러너)에서는 `::warning::` 을 남기고 끝낸다(통과로 보이지만 **확인한 것이 아니다**).
//! 실행: `cargo test -p lb-os --test windows_live -- --nocapture`
//! 주의: 열려 있는 창을 모두 내리고 마우스를 움직인다(개인 PC 에서는 알고 실행할 것).
#![cfg(windows)]
#![allow(unsafe_code)]

use std::ffi::c_void;
use std::time::{Duration, Instant};

type Hwnd = *mut c_void;

#[repr(C)]
struct Msg {
    hwnd: Hwnd,
    message: u32,
    wparam: usize,
    lparam: isize,
    time: u32,
    pt: [i32; 2],
}

#[link(name = "user32")]
extern "system" {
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
        menu: Hwnd,
        inst: Hwnd,
        param: *mut c_void,
    ) -> Hwnd;
    fn DestroyWindow(h: Hwnd) -> i32;
    fn ShowWindow(h: Hwnd, cmd: i32) -> i32;
    fn IsIconic(h: Hwnd) -> i32;
    fn IsWindowVisible(h: Hwnd) -> i32;
    fn SetForegroundWindow(h: Hwnd) -> i32;
    fn FindWindowW(class: *const u16, name: *const u16) -> Hwnd;
    fn PostMessageW(h: Hwnd, msg: u32, wp: usize, lp: isize) -> i32;
    fn EnumWindows(f: unsafe extern "system" fn(Hwnd, isize) -> i32, lp: isize) -> i32;
    fn PeekMessageW(m: *mut Msg, h: Hwnd, min: u32, max: u32, remove: u32) -> i32;
    fn DispatchMessageW(m: *const Msg) -> isize;
    fn GetSystemMetrics(i: i32) -> i32;
}

fn wide(s: &str) -> Vec<u16> {
    s.encode_utf16().chain(std::iter::once(0)).collect()
}

fn pump(ms: u64) {
    let end = Instant::now() + Duration::from_millis(ms);
    while Instant::now() < end {
        // SAFETY: 지역 구조체에 이 스레드의 메시지를 받아 그대로 넘긴다.
        unsafe {
            let mut m: Msg = std::mem::zeroed();
            while PeekMessageW(&mut m, std::ptr::null_mut(), 0, 0, 1) != 0 {
                DispatchMessageW(&m);
            }
        }
        std::thread::sleep(Duration::from_millis(10));
    }
}

unsafe extern "system" fn minimize_each(h: Hwnd, _: isize) -> i32 {
    if IsWindowVisible(h) != 0 {
        ShowWindow(h, 6); // SW_MINIMIZE (바탕화면·작업 표시줄은 무시한다)
    }
    1
}

fn warn(what: &str) {
    println!("::warning::windows_live 확인 못 함: {what}");
}

fn cursor() -> Option<(i32, i32)> {
    lb_os::input_context().cursor
}

#[test]
fn input_and_capture_after_minimizing_every_window() {
    lb_os::dpi::make_process_aware();
    lb_os::dpi::make_thread_aware();
    let desktop = lb_os::input_desktop();
    let dpi = lb_os::dpi::describe();
    let probe = lb_os::probe();
    println!("입력 데스크톱: {desktop:?}");
    println!("{dpi}");
    println!("가상 데스크톱: {:?}", lb_os::virtual_desktop());
    println!("모니터: {:?}", probe.as_ref().map(|p| p.screen));
    assert!(dpi.contains("모니터별v2"), "DPI 인식: {dpi}");
    let Some(probe) = probe else {
        warn("마우스·모니터를 읽을 수 없음(대화형 데스크톱 없음)");
        return;
    };
    if desktop.as_deref() != Some("Default") {
        warn("입력 데스크톱이 Default 가 아님(대화형 데스크톱 없음)");
        return;
    }
    let s = probe.screen;
    let (w, h) = (s.right - s.left, s.bottom - s.top);

    // 창 하나를 띄웠다가 모두 내린다(사용자가 말한 상태).
    let (class, title) = (wide("STATIC"), wide("lb-live-test"));
    // SAFETY: 이 함수 안에서 살아 있는 NUL 종료 문자열을 넘기고, 창은 끝에서 없앤다.
    let win = unsafe {
        CreateWindowExW(
            0,
            class.as_ptr(),
            title.as_ptr(),
            0x10CF_0000, // WS_OVERLAPPEDWINDOW | WS_VISIBLE
            50,
            50,
            400,
            300,
            std::ptr::null_mut(),
            std::ptr::null_mut(),
            std::ptr::null_mut(),
            std::ptr::null_mut(),
        )
    };
    assert!(!win.is_null(), "시험 창을 만들지 못함");
    // SAFETY: 방금 만든 창과, 이름으로 찾은 작업 표시줄에 값만 보낸다.
    unsafe {
        SetForegroundWindow(win);
        pump(500);
        let tray = FindWindowW(wide("Shell_TrayWnd").as_ptr(), std::ptr::null());
        println!("작업 표시줄: {}", !tray.is_null());
        if !tray.is_null() {
            PostMessageW(tray, 0x0111, 419, 0); // WM_COMMAND '모두 최소화'
        }
        pump(1000);
        EnumWindows(minimize_each, 0);
        pump(1000);
        assert!(IsIconic(win) != 0, "시험 창이 내려가지 않음");
    }
    println!("내린 뒤: {:?}", lb_os::input_context());
    let switched = lb_os::focus_desktop_if_stuck();
    println!("바탕화면 전환(None=필요 없음, Some(윈도 수락)): {switched:?}");
    pump(300);
    let ctx = lb_os::input_context();
    println!(
        "전환 뒤: {ctx:?} · 앞 창 관리자 {:?}",
        lb_os::grab::foreground_elevation()
    );
    if switched == Some(true) {
        assert!(
            ctx.window.as_ref().is_none_or(|w| !w.minimized),
            "수락했는데도 내려간 창이 앞 창"
        );
    } else if switched == Some(false) {
        warn("바탕화면 전환을 윈도가 거절함");
    }
    warn("관리자 권한 창(UIPI)에 입력이 버려지는 경우는 이 시험이 만들지 못함");

    // 1) 절대 좌표 이동(SendInput)
    let virt = lb_os::virtual_desktop();
    let mon = (s.left, s.top, w, h);
    let (ax, ay) = lb_os::keys::abs_from_norm(2_500, 2_500, mon, virt).expect("좌표");
    let sent = lb_os::mouse_move_abs(ax, ay);
    pump(200);
    let at = cursor();
    println!("절대 이동: 보냄 {sent} · 커서 {at:?}");
    let want = (s.left + w / 4, s.top + h / 4);
    if !sent && at.is_none() {
        warn("SendInput 이 받아들여지지 않음");
        return;
    }
    assert!(sent, "SendInput(절대 이동) 실패");
    assert!(
        lb_os::held::cursor_arrived(at, want),
        "커서가 안 감: {at:?} 원함 {want:?}"
    );

    // 2) 상대 이동(폰 터치패드 경로)
    let before = cursor().expect("커서");
    assert!(lb_os::mouse_move_by(40, 30, Some(mon)), "상대 이동 실패");
    pump(200);
    let after = cursor();
    println!("상대 이동: {before:?} → {after:?}");
    assert!(lb_os::held::cursor_arrived(
        after,
        (before.0 + 40, before.1 + 30)
    ));

    // 3) 클릭: 누름·뗌이 시스템 버튼 상태에 반영되는가
    assert!(lb_os::mouse_button('l', true), "누름 실패");
    pump(100);
    let down = lb_os::key_down(0x01);
    assert!(lb_os::mouse_button('l', false), "뗌 실패");
    pump(100);
    let up = !lb_os::key_down(0x01);
    println!("클릭: 눌림 보임 {down} · 떼짐 보임 {up}");
    assert!(down && up);

    // 4) 정지 화면 캡처: 첫 장이 오고, 그 뒤에도 요청하면 장을 준다.
    let mut cap = lb_os::Capturer::new(s).expect("캡처기를 만들지 못함");
    let t0 = Instant::now();
    let mut first = None;
    while first.is_none() && t0.elapsed() < Duration::from_secs(5) {
        if let lb_os::Grab::New(v) = cap.grab_changed(100) {
            first = Some(v);
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    let Some(first) = first else {
        panic!("정지 화면에서 5초 동안 첫 장이 없음(방식 {})", cap.kind());
    };
    // SAFETY: 값만 읽는 시스템 호출.
    let (pw, ph) = unsafe { (GetSystemMetrics(0), GetSystemMetrics(1)) };
    println!(
        "첫 장: {}ms · 방식 {} · 크기 {:?} · 주 모니터 {pw}×{ph} · {} 바이트",
        t0.elapsed().as_millis(),
        cap.kind(),
        cap.size(),
        first.len()
    );
    assert_eq!(first.len(), (w * h * 4) as usize);
    assert_eq!(cap.size(), (w as u32, h as u32));
    let (mut new, mut same, mut fail) = (0, 0, 0);
    let t1 = Instant::now();
    while t1.elapsed() < Duration::from_secs(2) {
        match cap.grab_changed(100) {
            lb_os::Grab::New(_) => new += 1,
            lb_os::Grab::Unchanged => same += 1,
            lb_os::Grab::Failed => fail += 1,
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    println!(
        "정지 2초: 새 장 {new} · 그대로 {same} · 실패 {fail} · 방식 {}",
        cap.kind()
    );
    assert!(cap.grab().is_some(), "정지 화면에서 강제 한 장을 못 찍음");

    // 5) 복제 다시 만들기(멎음 회복 경로): DXGI 였다면 다시 만든 뒤에도 DXGI 여야 한다(옛 복제를 먼저 버리는지).
    if cap.kind() == "dxgi" {
        for i in 0..3 {
            cap.recreate_dxgi();
            assert_eq!(cap.kind(), "dxgi", "{i}번째 다시 만들기 뒤 GDI 로 물러남");
        }
        println!("DXGI 다시 만들기 3번: 유지");
    } else {
        warn("DXGI 를 못 써(GDI) 다시 만들기 경로를 확인 못 함");
    }

    // SAFETY: 위에서 만든 창.
    unsafe { DestroyWindow(win) };
}
