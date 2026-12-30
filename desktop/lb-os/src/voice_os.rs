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
    /// 흐리게 표시되어 누를 수 없으면 거짓.
    pub enabled: bool,
}

/// 화면 글자 인식이 읽은 낱말 하나(자리는 화면 좌표). 한글은 한 글자씩 따로 올 수 있다. 기록하지 않는다.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct OcrWord {
    pub text: String,
    pub rect: crate::Rect,
}

/// 화면 글자를 읽지 못한 까닭.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum OcrFail {
    /// 윈도우에 한국어 글자 인식 기능(언어 팩)이 없다.
    Korean,
    /// 화면 그림을 못 얻었거나 인식기가 실패했다.
    Failed,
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

/// 커서가 있는 곳.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum UiPlace {
    /// 웹 페이지(문서) 안.
    Page,
    /// 문서 밖: 브라우저라면 주소창·찾기 칸 같은 도구 모음.
    Bar,
    /// 프로그램 안의 명령 창(터미널)이나 개발자 도구.
    Terminal,
    /// 코드 편집기의 코드 칸.
    Code,
    Unknown,
}

/// 마우스 바로 밑에 있는 것.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Pointer {
    /// 화면 자리.
    pub at: (i32, i32),
    /// 가장 바깥 창.
    pub win: u64,
    /// 소문자 실행 파일 이름.
    pub exe: String,
    pub class: String,
    pub gate: FrontGate,
    pub place: UiPlace,
    /// 그 자리의 것부터 바깥으로의 이름들(창·문서·탭 제목은 뺀다).
    pub names: Vec<String>,
    /// 파일 목록의 항목 위인가.
    pub file: bool,
    /// 그 항목의 '유형' 글(탐색기를 '자세히'로 볼 때만 알 수 있다).
    pub kind: String,
    /// 한 번 눌러도 열리게 설정된 컴퓨터인가.
    pub one_click: bool,
}

/// 가장 바깥 문서가 웹 페이지가 아닌 브라우저 자체의 화면(받은 파일 목록·설정)인가. 앞에 보이는 주소와 다를 수 있다
/// (받은 파일 알림은 보통 페이지 위에 뜬다). 문서가 주소를 안 알려 주면 이름으로 본다.
#[cfg(any(windows, test))]
pub(crate) fn browser_own(url: &str, title: &str) -> bool {
    let u = url.trim().to_lowercase();
    let web = ["http://", "https://", "blob:http"]
        .iter()
        .any(|x| u.starts_with(x));
    let t = title.trim().to_lowercase();
    (u.contains("://") && !web)
        || (u.starts_with("about:") && u != "about:blank")
        || (!web && ["downloads", "다운로드"].contains(&t.as_str()))
}

/// 커서 자리의 이름표로 어떤 곳인지 가른다. `up`은 자신부터 바깥으로 (종류 이름+번호, 문서면 그 제목).
#[cfg_attr(not(windows), allow(dead_code))]
pub(crate) fn place_of(name: &str, up: &[(String, Option<String>)]) -> UiPlace {
    let (mut term, mut page) = (false, false);
    for (tag, doc) in up {
        let t = tag.to_lowercase();
        term |= [
            "xterm",
            "termcontrol",
            "terminal-",
            "repl-input",
            "webconsole",
        ]
        .iter()
        .any(|x| t.contains(x));
        if let Some(d) = doc {
            page = true;
            term |= d.starts_with("DevTools") || d.starts_with("개발자 도구");
        }
    }
    let own = up.first().map(|x| x.0.to_lowercase()).unwrap_or_default();
    let n = name.to_lowercase();
    let code = ["inputarea", "native-edit-context", "wpftextview"]
        .iter()
        .any(|x| own.contains(x));
    if term {
        UiPlace::Terminal
    } else if code
        && [
            "terminal",
            "터미널",
            "debug",
            "디버그",
            "repl",
            "console",
            "콘솔",
        ]
        .iter()
        .any(|x| n.contains(x))
    {
        // 편집기와 같은 부품으로 만든 명령 칸, 또는 이름만으로는 가를 수 없는 파일.
        UiPlace::Unknown
    } else if code {
        UiPlace::Code
    } else if up.is_empty() {
        UiPlace::Unknown
    } else if page {
        UiPlace::Page
    } else {
        UiPlace::Bar
    }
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
    } else if let Some(x) = tail
        .strip_prefix("microsoft.office.")
        .and_then(|t| t.split(".exe.").next().filter(|x| x.len() < t.len()))
    {
        format!("{x}.exe") // Microsoft.Office.WINWORD.EXE.15
    } else if tail == "microsoft.windows.explorer" {
        "explorer.exe".into()
    } else {
        String::new()
    }
}

/// 웹 페이지 본문의 나무 한 마디(최저가 찾기가 읽는다). 믿을 수 없는 글이다.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct PageNode {
    pub name: String,
    pub link: bool,
    pub kids: Vec<PageNode>,
}

/// 읽은 페이지. `cut`이면 너무 커서 다 읽지 못했다.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct PageTree {
    pub root: PageNode,
    pub cut: bool,
}

#[cfg(windows)]
pub use crate::voice_info::{memory, os_name, system_disk, uptime_s};
#[cfg(windows)]
pub use crate::voice_marks::{marks_hide, marks_show};
#[cfg(windows)]
pub use crate::voice_ocr::screen_text;
pub use crate::voice_paint::Mark;
#[cfg(windows)]
pub use crate::voice_shell::{
    apps, documents_dir, launch_app, open_fixed, pictures_dir, selected_files,
};
#[cfg(windows)]
pub use crate::voice_sys::{
    brightness, chord, click_at, click_point, cursor_at, cursor_to, front_gate, front_window,
    grab_desktop, main_screen, media_playing, media_seek, monitor_count, network, owned_by,
    pointer, power_abort, power_off, screen_off, set_brightness, set_volume, sleep_now,
    sound_playing, volume, wheel_lines, wheel_on, window_class,
};
#[cfg(windows)]
pub use crate::voice_uia::{
    shell_windows, ui_fills_screen, ui_focus, ui_focus_page, ui_in_page, ui_items, ui_keep,
    ui_link_info, ui_marks, ui_page_links, ui_page_tree, ui_place, ui_press, ui_report, ui_same,
    ui_shell_items, ui_shell_press, ui_spot, ui_tabs, ui_text, ui_toggled, FocusTry,
};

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
    pub fn documents_dir() -> Option<std::path::PathBuf> {
        None
    }
    /// 그 탐색기 창에서 고른 파일들.
    pub fn selected_files(_win: u64) -> Option<Vec<std::path::PathBuf>> {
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
    pub fn ui_focus_page(_win: u64) -> bool {
        false
    }
    pub fn wheel_lines(_win: Option<u64>, _lines: i32) -> bool {
        false
    }
    pub fn cursor_at() -> Option<(i32, i32)> {
        None
    }
    pub fn cursor_to(_x: i32, _y: i32) -> Option<(i32, i32)> {
        None
    }
    pub fn main_screen() -> Option<(i32, i32)> {
        None
    }
    /// 재생 중인 것을 그만큼(초) 넘긴다.
    pub fn media_seek(_delta_s: i32) -> Acted {
        Acted::Failed
    }
    pub fn screen_off() -> bool {
        false
    }
    /// (쓰는 바이트, 전체 바이트).
    pub fn memory() -> Option<(u64, u64)> {
        None
    }
    /// 윈도가 깔린 디스크: (이름, 남은 바이트, 전체 바이트).
    pub fn system_disk() -> Option<(String, u64, u64)> {
        None
    }
    pub fn uptime_s() -> Option<u64> {
        None
    }
    pub fn os_name() -> Option<String> {
        None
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
    /// 번호표를 붙일 것들과, 웹 페이지가 안의 것을 알려 주기 시작했나.
    pub fn ui_marks(_win: u64) -> (Vec<UiItem>, Option<bool>) {
        (Vec::new(), None)
    }
    pub fn ui_keep(_keys: &[u64]) {}
    pub fn ui_same(_old: u64, _new: u64) -> bool {
        false
    }
    pub fn marks_show(_win: u64, _marks: &[Mark]) -> bool {
        false
    }
    pub fn marks_hide() -> bool {
        false
    }
    pub fn ui_page_links(_win: u64) -> Vec<UiItem> {
        Vec::new()
    }
    pub fn ui_page_tree(_win: u64) -> Option<PageTree> {
        None
    }
    pub fn ui_press(_key: u64) -> Acted {
        Acted::Failed
    }
    /// 마지막 목록의 하나가 화면에서 있는 자리(안 보이면 보이게 넘긴 뒤).
    pub fn ui_spot(_key: u64) -> Option<(i32, i32)> {
        None
    }
    /// 마지막 목록의 링크: (가는 주소, 바깥 것들의 이름표).
    pub fn ui_link_info(_key: u64) -> Option<(String, String)> {
        None
    }
    /// 창의 웹 페이지가 화면 전체를 덮었나.
    pub fn ui_fills_screen(_win: u64) -> Option<bool> {
        None
    }
    pub fn ui_focus() -> UiFocus {
        UiFocus::Unknown
    }
    /// 마지막 목록의 하나가 웹 페이지 본문 안에 있나.
    pub fn ui_in_page(_key: u64) -> bool {
        false
    }
    pub fn ui_toggled(_key: u64) -> Option<bool> {
        None
    }
    pub fn pointer() -> Option<Pointer> {
        None
    }
    /// 마우스가 아직 그 자리 그 창 위에 있을 때만 `times`번 누른다(`l`·`r`·`m`).
    pub fn click_at(_button: char, _times: u8, _at: &Pointer) -> bool {
        false
    }
    /// 창(`page`면 그 안의 웹 페이지)에 보이는 글자를 줄마다 읽는다.
    pub fn screen_text(_win: u64, _page: bool, _pass: u8) -> Result<Vec<Vec<OcrWord>>, OcrFail> {
        Err(OcrFail::Failed)
    }
    /// 마우스가 그 자리에 있고 거기가 그 창일 때만 왼쪽 단추를 누른다.
    pub fn click_point(_win: u64, _x: i32, _y: i32) -> bool {
        false
    }
    pub fn sound_playing() -> bool {
        false
    }
    pub fn shell_windows() -> Vec<u64> {
        Vec::new()
    }
    pub fn ui_shell_items(_wins: &[u64]) -> Vec<UiItem> {
        Vec::new()
    }
    pub fn ui_shell_press(_key: u64) -> Acted {
        Acted::Failed
    }
    pub fn ui_place() -> UiPlace {
        UiPlace::Unknown
    }
    pub fn owned_by(_win: u64, _parent: u64) -> bool {
        false
    }
    pub fn window_class(_id: u64) -> String {
        String::new()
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
        assert_eq!(exe_of_id("Microsoft.Office.WINWORD.EXE.15"), "winword.exe");
    }

    #[test]
    fn places_are_told_apart_by_tags_not_by_page_titles() {
        let up = |v: &[(&str, Option<&str>)]| -> Vec<(String, Option<String>)> {
            v.iter()
                .map(|(t, d)| (t.to_string(), d.map(str::to_string)))
                .collect()
        };
        let p = |n: &str, v: &[(&str, Option<&str>)]| place_of(n, &up(v));
        assert_eq!(
            p("검색", &[("gLFyf", None), ("", Some("Google"))]),
            UiPlace::Page
        );
        assert_eq!(
            p(
                "주소창",
                &[("OmniboxViewViews", None), ("ToolbarView", None)]
            ),
            UiPlace::Bar
        );
        assert_eq!(p("", &[]), UiPlace::Unknown);
        let vs = ("", Some("main.py - Visual Studio Code"));
        assert_eq!(
            p("터미널 1, bash", &[("xterm-helper-textarea", None), vs]),
            UiPlace::Terminal
        );
        assert_eq!(
            p(
                "main.py, 편집기 그룹 1",
                &[("inputarea monaco-mouse-cursor-text", None), vs]
            ),
            UiPlace::Code
        );
        assert_eq!(
            p("Debug Console", &[("inputarea", None), vs]),
            UiPlace::Unknown
        );
        assert_eq!(
            p("", &[("cm-content", None), ("", Some("DevTools - a.com/"))]),
            UiPlace::Terminal
        );
        // 제목에 '터미널'이 든 보통 페이지.
        assert_eq!(
            p("", &[("q", None), ("", Some("고속버스 터미널"))]),
            UiPlace::Page
        );
    }

    #[test]
    fn the_browsers_own_pages_are_not_web_pages() {
        for (u, t) in [
            ("edge://downloads-hub/", "x"),
            ("chrome://downloads/", ""),
            ("about:downloads", ""),
            ("file:///C:/a", "a"),
            ("", "Downloads"),
            ("", "다운로드"),
        ] {
            assert!(browser_own(u, t), "{u} {t}");
        }
        for (u, t) in [
            ("https://a.com/", "Downloads"),
            ("http://a.com/", ""),
            ("about:blank", ""),
            ("", "고양이 - YouTube"),
        ] {
            assert!(!browser_own(u, t), "{u} {t}");
        }
    }
}
