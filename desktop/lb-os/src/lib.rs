//! 운영체제별 관측(마우스 위치·왼쪽 버튼·앞 창 위치/실행 파일 이름·화면 영역). 이 크레이트만 `unsafe`를 쓴다(Win32 직접 호출).
//! Windows만 구현했다. 맥은 아직 없어 항상 `None`(맥 단계에서 CGEvent·NSWorkspace로 채운다; docs/CROSSPLATFORM-CHECKLIST.md).
#![allow(unsafe_code)]

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Rect {
    pub left: i32,
    pub top: i32,
    pub right: i32,
    pub bottom: i32,
}

/// 한 번의 관측.
#[derive(Clone, Debug)]
pub struct Probe {
    pub button_down: bool,
    pub cursor_x: i32,
    pub cursor_y: i32,
    /// 앞 창의 위치와 실행 파일 이름(소문자, 경로 없이; 예 `chrome.exe`). 못 읽으면 `None`.
    pub window: Option<(Rect, String)>,
    /// 마우스가 있는 모니터의 영역.
    pub screen: Rect,
}

/// 폰 [지금 가져오기]: 브라우저 주소창을 UI Automation 으로 읽는다.
pub mod browser_url;
/// 캡처가 새 화면을 못 줄 때 GDI로 강제 한 장을 찍을 때를 정하는 순수 상태기계.
pub mod capwatch;
/// DPI 인식(모니터별 v2): 캡처·좌표가 실제 픽셀이 되게.
pub mod dpi;
/// 관리자 권한으로 다시 시작(UIPI 때문에 필요할 때).
pub mod elevate;
/// 완성 라운드용: 남은 디스크 공간·십자 커서.
pub mod fin;
pub mod held;
pub mod keys;
/// '마우스 자가 진단' 결과 글.
pub mod selfdiag;
pub mod send_menu;
/// 소켓이 쓸 수 있게 될 때까지 기다리기.
pub mod sockwait;
/// 최근 2분의 폰 조작 이력.
pub mod timeline;
/// 화면 공유 중 타이머 해상도 1ms(윈도만).
mod timer;
/// 폰 요청으로 띄우는 프로그램을 보통 권한으로(앱이 관리자일 때).
pub mod userproc;
pub use timer::TimerRes;

/// 노트북 소리 가로채기(WASAPI loopback, Windows만).
mod audio;
pub use audio::{
    start_loopback, to_f32, LoopFormat, Loopback, OnEnd, OnSamples, SampleKind, AUDIO_SUPPORTED,
};

/// 창이 숨겨져도 느려지지 않게: 전원 제한(EcoQoS) 끄기·세션 중 타이머 1ms·우선순위.
pub mod power;
/// 지킴이·상태 기능용 전원·잠금·프로세스(Windows만 동작).
mod sys;
/// 집중 모드의 운영체제 알림 끄기·되돌리기(HKCU 토스트 설정, Windows만).
mod toast;
/// 화면을 보내는 동안 노트북 와이파이가 다른 공유기를 찾느라 멈추지 않게.
pub mod wifi;
pub use toast::{toast_read, toast_write, TOAST_SUPPORTED};
/// 조건 예약용 지역 시각·전체 CPU 시간.
mod clock;
/// 글과 명령 실행(규격 2.21)용 프로세스 실행기: 시간 제한·출력 상한·취소·관리자 거절.
pub mod cmdrun;
pub use clock::{cpu_times, local_time, CpuTimes, LocalTime};
pub use sys::{
    close_process_windows, list_processes, lock_workstation, power_status, terminate_process,
    PowerStatus, ProcInfo,
};
/// 통합 입력 U1: 가로채기 안전 껍데기(임대·긴급 단축키·눌린 키 정리). 순수 로직은 어디서나 시험된다.
pub mod grab_core;
#[cfg(not(windows))]
mod grab_stub;
pub mod grab_types;
#[cfg(windows)]
mod grab_win;
/// 화면 영상 H.264 압축(Windows Media Foundation; 그 밖에는 항상 `Err`).
pub mod h264;
#[cfg(windows)]
mod h264_hw;
/// 가로채기 공개 인터페이스(Windows 만 실제 동작; 그 밖에는 `grab_start` 가 `Unsupported`).
pub mod grab {
    pub use crate::grab_core::{
        Chord, EndReason, GrabConfig, GrabEvent, DEFAULT_IDLE_MS, DEFAULT_LEASE_MS,
        DEFAULT_MAX_TOTAL_MS, RENEW_EVERY_MS,
    };
    #[cfg(not(windows))]
    pub use crate::grab_stub::*;
    pub use crate::grab_types::GrabError;
    #[cfg(windows)]
    pub use crate::grab_win::{
        cursor_pos, foreground_elevation, foreground_is_elevated, game_or_presentation_mode,
        grab_start, now_ms, warp_cursor, GrabHandle, Renewer,
    };
}

#[cfg(windows)]
mod voice_info;
#[cfg(windows)]
mod voice_marks;
#[cfg(windows)]
mod voice_ocr;
/// 말로 조작이 쓰는 운영체제 일(Windows만 동작, 그 밖에는 빈 값/`false`).
pub mod voice_os;
#[cfg_attr(not(windows), allow(dead_code))]
mod voice_paint;
#[cfg_attr(not(windows), allow(dead_code))]
mod voice_scale;
#[cfg(windows)]
mod voice_shell;
#[cfg(windows)]
mod voice_sys;
#[cfg(windows)]
mod voice_uia;

/// 창 나누기용 창·모니터 조회와 배치(Windows만 동작).
mod wins;
pub use wins::{
    admin_window, close_window, focus_window, get_placement, list_windows, minimize_window,
    monitors, place_window, set_placement, small_windows, window_rect, MonitorArea, Placement,
    WinInfo,
};

#[cfg(windows)]
mod dxgi;
#[cfg(windows)]
mod win;
#[cfg(windows)]
mod winfo;
#[cfg(windows)]
pub use win::{
    capture_window, center_cursor, clip_rect, clipboard_has_non_text, clipboard_is_protected,
    clipboard_text, cursor_state, escape_blocker, focus_desktop_if_stuck, front_in_use, front_info,
    front_state, input_context, input_desktop, key_down, key_vk, monitor_area, mouse_button,
    mouse_move_abs, mouse_move_by, mouse_move_rel, mouse_move_rel_in, mouse_wheel, mouse_wheel_by,
    probe, set_clipboard_png, set_clipboard_text, shell_minimize_all, type_text, under_cursor_info,
    virtual_desktop, Capturer, CursorState, Grab,
};
#[cfg(windows)]
pub use winfo::{own_integrity, running_security};

/// 클립보드에 글자 말고 그림·파일·도형 같은 내용이 들어 있는가(Windows만; 그 밖에는 읽을 수 없어 `false`).
/// 글자만 백업하고 비우는 일을 하기 전에 확인해, 그림·파일을 잃지 않게 한다.
#[cfg(not(windows))]
pub fn clipboard_has_non_text() -> bool {
    false
}

/// 표준 클립보드 형식 번호 중 "글자가 아닌 내용"(그림·파일·도형·소유자 그리기)인가. 글자 형식(1·7·13)과 로케일(16)은 아니다.
pub fn is_non_text_clipboard_format(id: u32) -> bool {
    matches!(
        id,
        2    // CF_BITMAP
        | 3  // CF_METAFILEPICT
        | 8  // CF_DIB
        | 14 // CF_ENHMETAFILE
        | 15 // CF_HDROP(파일 목록)
        | 17 // CF_DIBV5
        | 0x0080..=0x00BF // CF_OWNERDISPLAY·DSP*·GDIOBJ 범위(앱 소유 그리기·개체)
    )
}

#[cfg(not(windows))]
pub fn probe() -> Option<Probe> {
    None
}

/// 창 하나만 캡처(Windows만). 다른 OS는 `None`.
#[cfg(not(windows))]
pub fn capture_window(_id: u64) -> Option<(u32, u32, Vec<u8>)> {
    None
}

/// 클립보드가 "기록·동기화 금지" 표시(비밀번호 관리자 등)를 가졌는가(Windows만; 그 밖에는 읽을 수 없으므로 항상 보호된 것으로 본다).
#[cfg(not(windows))]
pub fn clipboard_is_protected() -> bool {
    true
}
#[cfg(not(windows))]
pub fn clipboard_text() -> Option<String> {
    None
}

/// 클립보드가 바뀔 때마다 커지는 번호(Windows). 다른 운영체제는 늘 0(바뀐 줄 모른다).
pub fn clipboard_seq() -> u32 {
    #[cfg(windows)]
    {
        win::clipboard_seq()
    }
    #[cfg(not(windows))]
    {
        0
    }
}

/// 가상 데스크톱(모든 모니터를 합친 영역). Windows가 아니면 `None`.
pub fn desktop_bounds() -> Option<Rect> {
    #[cfg(windows)]
    {
        let (l, t, w, h) = virtual_desktop();
        (w > 0 && h > 0).then_some(Rect {
            left: l,
            top: t,
            right: l + w,
            bottom: t + h,
        })
    }
    #[cfg(not(windows))]
    {
        None
    }
}

#[cfg(not(windows))]
pub fn key_down(_vk: i32) -> bool {
    false
}

/// Windows가 아닌 곳의 자리표시(화면 캡처·입력 주입은 아직 Windows만).
#[cfg(not(windows))]
pub mod stub {}

/// 이 OS에서 [`probe`]가 구현돼 있는가.
pub const SUPPORTED: bool = cfg!(windows);

/// 브라우저 실행 파일 이름인가(Chrome·Edge·Whale·Brave·Firefox·Opera·Vivaldi; 소문자 비교).
pub fn is_browser_exe(name: &str) -> bool {
    matches!(
        name.to_ascii_lowercase().as_str(),
        "chrome.exe"
            | "msedge.exe"
            | "whale.exe"
            | "brave.exe"
            | "firefox.exe"
            | "opera.exe"
            | "vivaldi.exe"
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn clipboard_formats_that_would_be_lost_are_recognised() {
        for id in [2u32, 8, 15, 17, 14, 3] {
            assert!(is_non_text_clipboard_format(id), "{id}");
        }
        for id in [1u32, 7, 13, 16] {
            assert!(!is_non_text_clipboard_format(id), "{id}는 글자 형식");
        }
        #[cfg(not(windows))]
        assert!(!clipboard_has_non_text());
    }

    #[test]
    fn browser_names() {
        assert!(is_browser_exe("Chrome.exe") && is_browser_exe("msedge.exe"));
        assert!(!is_browser_exe("notepad.exe") && is_browser_exe("Whale.exe"));
    }
}
