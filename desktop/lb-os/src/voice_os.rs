//! 말로 조작(`lb-net::voice`)이 쓰는 운영체제 일의 공개 모습. Windows만 실제로 동작하고 다른 곳은 빈 값/`false`다.
//! 셸 명령줄은 만들지 않는다. 화면에서 읽은 글과 적을 글은 기록하지 않는다.
//! UI Automation을 쓰는 함수(`ui_*`)는 늘 같은 스레드에서 불러야 한다(`ui_press`가 마지막 목록을 기억한다).

/// 시작 메뉴의 프로그램 하나.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct AppEntry {
    pub name: String,
    /// [`launch_app`]에 그대로 돌려줄 값(앱 번호 또는 바로 가기 경로).
    pub id: String,
    /// 실행 파일 이름(소문자, 알 수 있을 때만).
    pub exe: String,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum UiRole {
    Link,
    Heading,
    Other,
}

/// 화면의 누를 것 하나.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct UiItem {
    pub key: u64,
    pub name: String,
    pub role: UiRole,
    pub rect: crate::Rect,
    pub visible: bool,
}

/// 하라고 한 일이 어떻게 됐나.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Acted {
    /// 됐다고 확인했다(또는 그 프로그램이 받아들였다).
    Done,
    /// 보냈지만 모른다.
    Sent,
    Failed,
}

/// 글자를 받을 자리.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum UiFocus {
    Password,
    Edit,
    Other,
    Unknown,
}

/// 앞 창에 손대도 되는가.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FrontGate {
    Free,
    Locked,
    Admin,
    Security,
    Own,
}

/// 시작 메뉴에 있어도 말로 열지 않는 것: 지우기·안내 문서·웹 주소, 그리고 글이 곧 명령이 되는 '실행' 창.
#[cfg_attr(not(windows), allow(dead_code))]
pub(crate) fn openable(name: &str, id: &str) -> bool {
    let (n, i) = (name.to_lowercase(), id.to_lowercase());
    !n.trim().is_empty()
        && !i.is_empty()
        && !i.contains("://")
        && !i.contains("shell.rundialog")
        && ![
            ".chm", ".txt", ".html", ".htm", ".url", ".pdf", ".rtf", ".bat", ".cmd", ".ps1",
        ]
        .iter()
        .any(|e| i.ends_with(e))
        && ![
            "uninstall",
            "제거",
            "readme",
            "release notes",
            "웹 사이트",
            "website",
            "documentation",
        ]
        .iter()
        .any(|w| n.contains(w))
}

/// 앱 번호 끝의 실행 파일 이름.
#[cfg_attr(not(windows), allow(dead_code))]
pub(crate) fn exe_of_id(id: &str) -> String {
    let tail = id.rsplit(['\\', '/']).next().unwrap_or("").to_lowercase();
    if tail.ends_with(".exe") {
        tail
    } else if tail == "microsoft.windows.explorer" {
        "explorer.exe".into()
    } else {
        String::new()
    }
}

#[cfg(windows)]
pub use crate::voice_shell::{apps, launch_app, open_fixed, pictures_dir};
#[cfg(windows)]
pub use crate::voice_sys::{
    brightness, chord, front_gate, front_window, grab_desktop, media_playing, monitor_count,
    network, power_abort, power_off, set_brightness, set_volume, sleep_now, volume, wheel_on,
};
#[cfg(windows)]
pub use crate::voice_uia::{ui_focus, ui_items, ui_page_links, ui_press, ui_tabs, ui_text};

#[cfg(not(windows))]
pub use stub::*;

#[cfg(not(windows))]
mod stub {
    use super::*;

    pub fn apps() -> Vec<AppEntry> {
        Vec::new()
    }
    pub fn launch_app(_id: &str) -> bool {
        false
    }
    /// `shell:`·`ms-settings:`로 시작하는 고정 글만 연다.
    pub fn open_fixed(_target: &'static str) -> bool {
        false
    }
    pub fn pictures_dir() -> Option<std::path::PathBuf> {
        None
    }
    /// 앞 창(없거나 바탕화면·우리 창이면 `None`).
    pub fn front_window() -> Option<crate::WinInfo> {
        None
    }
    pub fn front_gate() -> FrontGate {
        FrontGate::Locked
    }
    pub fn monitor_count() -> usize {
        0
    }
    pub fn chord(_keys: &[u16]) -> bool {
        false
    }
    pub fn wheel_on(_win: Option<u64>, _notches: i32) -> bool {
        false
    }
    /// 화면 전체 한 장(너비, 높이, BGRA).
    pub fn grab_desktop() -> Option<(u32, u32, Vec<u8>)> {
        None
    }
    /// 재생(`true`)·멈춤(`false`)을 재생 중인 프로그램에 부탁한다.
    pub fn media_playing(_play: bool) -> Acted {
        Acted::Failed
    }
    pub fn volume() -> Option<(u8, bool)> {
        None
    }
    pub fn set_volume(_level: Option<u8>, _mute: Option<bool>) -> bool {
        false
    }
    pub fn brightness() -> Option<u8> {
        None
    }
    pub fn set_brightness(_level: u8) -> bool {
        false
    }
    pub fn sleep_now() -> bool {
        false
    }
    pub fn power_off(_restart: bool, _delay_s: u32) -> bool {
        false
    }
    pub fn power_abort() -> bool {
        false
    }
    /// (연결 이름, 인터넷이 되나).
    pub fn network() -> Option<(String, bool)> {
        None
    }
    pub fn ui_tabs(_win: u64) -> Vec<UiItem> {
        Vec::new()
    }
    pub fn ui_items(_win: u64) -> Vec<UiItem> {
        Vec::new()
    }
    pub fn ui_page_links(_win: u64) -> Vec<UiItem> {
        Vec::new()
    }
    pub fn ui_press(_key: u64) -> Acted {
        Acted::Failed
    }
    pub fn ui_focus() -> UiFocus {
        UiFocus::Unknown
    }
    /// 창의 글 칸에 적힌 글(시험용).
    pub fn ui_text(_win: u64) -> Option<String> {
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_programs_are_openable() {
        assert!(openable("Chrome", "Chrome"));
        assert!(openable("메모장", "Microsoft.WindowsNotepad_8wekyb!App"));
        assert!(!openable("Uninstall Foo", "x"));
        assert!(!openable("Foo 제거", "x"));
        assert!(!openable("Node.js website", "https://nodejs.org/"));
        assert!(!openable("Foo", "http://a"));
        assert!(!openable("실행", "Microsoft.Windows.Shell.RunDialog"));
        assert!(!openable("설치 도구", "C:\\x\\install_tools.bat"));
        assert!(!openable("", "x"));
    }

    #[test]
    fn exe_comes_from_the_app_id() {
        assert_eq!(exe_of_id("{6D80-..}\\Foo\\Notepad++.EXE"), "notepad++.exe");
        assert_eq!(exe_of_id("Microsoft.Windows.Explorer"), "explorer.exe");
        assert_eq!(exe_of_id("Chrome"), "");
    }
}
