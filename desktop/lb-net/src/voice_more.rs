//! 말로 조작의 나머지 동작: 예약·번역·몇 초/몇 줄/몇 %·컴퓨터 사정·설정 화면·마우스 옮기기·단축키.
//! 안전 규칙은 `voice.rs`와 같다(정한 창에만, 명령 창·탐색기·비밀번호 칸은 피한다).
use super::timer::span;
use super::*;

/// 컴퓨터에 대해 물을 수 있는 것.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Ask {
    Cpu,
    Ram,
    Disk,
    Uptime,
    Os,
    Ip,
    Timer,
}

/// 번역할 말(구글 번역의 이름).
pub(super) const LANGS: &[&str] = &[
    "ko", "en", "ja", "zh-CN", "zh-TW", "es", "fr", "de", "ru", "vi", "th", "it", "pt", "ar", "id",
];

/// 열 수 있는 설정 화면(`ms-settings:` 뒤의 이름). 마이크로소프트 문서에 있는 것만.
macro_rules! pages {
    ($($n:literal),* $(,)?) => { &[$(concat!("ms-settings:", $n)),*] };
}
#[rustfmt::skip]
const SETTINGS: &[&str] = pages![
    "about", "activation", "apps-volume", "appsfeatures", "appsforwebsites", "autoplay",
    "batterysaver", "bluetooth", "camera", "clipboard", "colors", "dateandtime", "defaultapps",
    "delivery-optimization", "devices-touchpad", "deviceusage", "display",
    "display-advanced", "easeofaccess-closedcaptioning", "easeofaccess-colorfilter",
    "easeofaccess-display", "easeofaccess-highcontrast", "easeofaccess-magnifier",
    "easeofaccess-mousepointer", "easeofaccess-narrator", "easeofaccess-speechrecognition",
    "emailandaccounts", "family-group", "findmydevice", "fonts", "gaming-gamebar",
    "gaming-gamemode", "keyboard", "lockscreen", "mobile-devices", "mousetouchpad",
    "multitasking", "network-airplanemode", "network-ethernet", "network-mobilehotspot",
    "network-proxy", "network-status", "network-vpn", "network-wifi", "nightlight",
    "notifications", "optionalfeatures", "pen", "personalization", "personalization-background",
    "personalization-start", "powersleep", "printers", "privacy", "privacy-accountinfo",
    "privacy-activityhistory", "privacy-contacts", "privacy-feedback", "privacy-location",
    "privacy-microphone", "privacy-notifications", "privacy-webcam", "quiethours",
    "regionformatting", "regionlanguage", "search", "search-permissions",
    "signinoptions", "sound", "speech", "startupapps", "storagesense", "taskbar", "themes",
    "troubleshoot", "typing", "usb", "videoplayback", "windowsdefender", "windowsinsider",
    "windowsupdate", "windowsupdate-history", "windowsupdate-options", "workplace", "yourinfo",
];

/// 어디서 눌러도 되나.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum On {
    /// 윈도 자체의 단축키.
    Windows,
    /// 보통 프로그램에서만.
    App,
    /// 코드 편집기에서도.
    Code,
    /// 탐색기에서도.
    Files,
    /// 둘 다에서도.
    Any,
}

/// 말로 눌러도 되는 단축키: (이름, 키, 어디서, 되풀이해도 되나). 여기 없는 것은 누르지 않는다.
#[rustfmt::skip]
const HOTKEYS: &[(&str, &[u16], On, bool)] = &[
    ("win+a", &[WIN, 0x41], On::Windows, false),
    ("win+e", &[WIN, 0x45], On::Windows, false),
    ("win+g", &[WIN, 0x47], On::Windows, false),
    ("win+i", &[WIN, 0x49], On::Windows, false),
    ("win+k", &[WIN, 0x4B], On::Windows, false),
    ("win+m", &[WIN, 0x4D], On::Windows, false),
    ("win+n", &[WIN, 0x4E], On::Windows, false),
    ("win+p", &[WIN, 0x50], On::Windows, false),
    ("win+s", &[WIN, 0x53], On::Windows, false),
    ("win+u", &[WIN, 0x55], On::Windows, false),
    ("win+v", &[WIN, 0x56], On::Windows, false),
    ("win+w", &[WIN, 0x57], On::Windows, false),
    ("win+z", &[WIN, 0x5A], On::Windows, false),
    ("win+tab", &[WIN, TAB], On::Windows, false),
    ("win+period", &[WIN, 0xBE], On::Windows, false),
    ("win+plus", &[WIN, 0xBB], On::Windows, true),
    ("win+minus", &[WIN, 0xBD], On::Windows, true),
    ("win+esc", &[WIN, ESC], On::Windows, false),
    ("shift+win+m", &[WIN, SHIFT, 0x4D], On::Windows, false),
    ("shift+win+s", &[WIN, SHIFT, 0x53], On::Windows, false),
    ("alt+win+r", &[WIN, ALT, 0x52], On::Windows, false),
    ("ctrl+win+d", &[WIN, CTRL, 0x44], On::Windows, false),
    ("ctrl+win+f4", &[WIN, CTRL, 0x73], On::Windows, false),
    ("ctrl+win+left", &[WIN, CTRL, 0x25], On::Windows, true),
    ("ctrl+win+right", &[WIN, CTRL, 0x27], On::Windows, true),
    ("pageup", &[0x21], On::Any, true),
    ("pagedown", &[0x22], On::Any, true),
    ("f2", &[0x71], On::Any, false),
    ("f3", &[0x72], On::Any, true),
    ("f6", &[0x75], On::App, true),
    ("f7", &[0x76], On::App, false),
    ("alt+up", &[ALT, 0x26], On::Files, true),
    ("ctrl+d", &[CTRL, 0x44], On::Code, false),
    ("ctrl+e", &[CTRL, 0x45], On::App, false),
    ("ctrl+g", &[CTRL, 0x47], On::Code, false),
    ("ctrl+h", &[CTRL, 0x48], On::Code, false),
    ("ctrl+i", &[CTRL, 0x49], On::App, false),
    ("ctrl+k", &[CTRL, 0x4B], On::App, false),
    ("ctrl+l", &[CTRL, 0x4C], On::App, false),
    ("ctrl+n", &[CTRL, 0x4E], On::Any, false),
    ("ctrl+o", &[CTRL, 0x4F], On::App, false),
    ("ctrl+u", &[CTRL, 0x55], On::App, false),
    ("ctrl+slash", &[CTRL, 0xBF], On::Code, false),
    ("ctrl+backspace", &[CTRL, 0x08], On::Code, true),
    ("ctrl+delete", &[CTRL, DELETE], On::Code, true),
    ("ctrl+left", &[CTRL, 0x25], On::Code, true),
    ("ctrl+right", &[CTRL, 0x27], On::Code, true),
    ("ctrl+up", &[CTRL, 0x26], On::App, true),
    ("ctrl+down", &[CTRL, 0x28], On::App, true),
    ("ctrl+home", &[CTRL, 0x24], On::Any, false),
    ("ctrl+end", &[CTRL, 0x23], On::Any, false),
    ("ctrl+pageup", &[CTRL, 0x21], On::Code, true),
    ("ctrl+pagedown", &[CTRL, 0x22], On::Code, true),
    ("shift+tab", &[SHIFT, TAB], On::Any, true),
    ("shift+left", &[SHIFT, 0x25], On::Any, true),
    ("shift+right", &[SHIFT, 0x27], On::Any, true),
    ("shift+up", &[SHIFT, 0x26], On::Any, true),
    ("shift+down", &[SHIFT, 0x28], On::Any, true),
    ("shift+home", &[SHIFT, 0x24], On::Any, false),
    ("shift+end", &[SHIFT, 0x23], On::Any, false),
    ("shift+pageup", &[SHIFT, 0x21], On::Any, true),
    ("shift+pagedown", &[SHIFT, 0x22], On::Any, true),
    ("ctrl+shift+b", &[CTRL, SHIFT, 0x42], On::App, false),
    ("ctrl+shift+o", &[CTRL, SHIFT, 0x4F], On::App, false),
    ("ctrl+shift+s", &[CTRL, SHIFT, 0x53], On::App, false),
    ("ctrl+shift+z", &[CTRL, SHIFT, 0x5A], On::Code, true),
    ("ctrl+shift+left", &[CTRL, SHIFT, 0x25], On::Code, true),
    ("ctrl+shift+right", &[CTRL, SHIFT, 0x27], On::Code, true),
    ("ctrl+shift+home", &[CTRL, SHIFT, 0x24], On::Code, false),
    ("ctrl+shift+end", &[CTRL, SHIFT, 0x23], On::Code, false),
];

const WIN: u16 = 0x5B;

/// 누르는 차례와 상관없이 같은 이름으로("win+shift+s" → "shift+win+s").
fn tidy(s: &str) -> String {
    let mut v: Vec<&str> = s.split('+').collect();
    let key = v.pop().unwrap_or("");
    v.sort_unstable();
    v.push(key);
    v.join("+")
}

/// "열둘,셋"이 아니라 "12,3"만: 가로 1~40, 세로 1~25.
pub(super) fn cell(s: &str) -> Option<(u32, u32)> {
    let (c, r) = s.split_once(',')?;
    let n = |x: &str| {
        let digits = (1..=2).contains(&x.len()) && x.bytes().all(|b| b.is_ascii_digit());
        digits.then(|| x.parse::<u32>().ok()).flatten()
    };
    let (c, r) = (n(c)?, n(r)?);
    ((1..=40).contains(&c) && (1..=25).contains(&r)).then_some((c, r))
}

/// 브라우저가 멈추는 확대 칸.
fn zoom_steps(exe: &str) -> &'static [u32] {
    if exe == "firefox.exe" {
        &[
            30, 50, 67, 80, 90, 100, 110, 120, 133, 150, 170, 200, 240, 300, 400, 500,
        ]
    } else {
        &[
            25, 33, 50, 67, 75, 80, 90, 100, 110, 125, 150, 175, 200, 250, 300, 400, 500,
        ]
    }
}

fn gb(b: u64) -> String {
    format!("{:.1}GB", b as f64 / 1_073_741_824.0)
}

fn percent(part: u64, all: u64) -> u64 {
    part.saturating_mul(100).checked_div(all).unwrap_or(0)
}

/// 윈도우의 물음 창·파일을 고르는 창.
pub(super) const DIALOG: &str = "#32770";
pub(super) const NO_DELETE: &str =
    "파일이나 프로그램을 지우는 것은 말로 하지 않아요. 노트북에서 직접 해 주세요.";
const SETTING: &str =
    "지우거나 처음으로 되돌리는 설정은 말로 누르지 않아요. 노트북에서 직접 해 주세요.";
const SETTING_KEY: &str =
    "설정 화면에서는 무엇이 눌릴지 몰라서 키로 누르지 않아요. 단추 이름을 말해 주세요.";
const NOT_WEB: &str =
    "커서가 웹 페이지 안에 있는지 확인하지 못해서 누르지 않았어요. 페이지를 한 번 눌러 주세요.";
pub(super) const PROGRAM_URL: &str =
    "프로그램 파일을 받는 주소라서 말로는 열지 않아요. 노트북에서 직접 열어 주세요.";

/// 주소의 길이 프로그램 파일로 끝나나(물음표 뒤는 검색어일 수 있어 보지 않는다).
pub(super) fn program_url(url: &str) -> bool {
    const EXT: &[&str] = &[
        "exe",
        "msi",
        "msix",
        "msixbundle",
        "appx",
        "appxbundle",
        "appinstaller",
        "application",
        "bat",
        "cmd",
        "scr",
        "pif",
        "ps1",
        "psm1",
        "vbs",
        "vbe",
        "jse",
        "wsf",
        "wsh",
        "hta",
        "lnk",
        "reg",
        "jar",
        "cpl",
        "msc",
        "chm",
        "iso",
        "vhd",
        "vhdx",
    ];
    let t = url.trim();
    let t = t.split_once("://").map_or(t, |x| x.1);
    let Some((_, path)) = t.split(['?', '#']).next().unwrap_or("").split_once('/') else {
        return false;
    };
    // %2E 같은 표시를 푼다.
    let mut b = Vec::new();
    let raw = path.as_bytes();
    let mut i = 0;
    while i < raw.len() {
        let hex = raw
            .get(i + 1..i + 3)
            .filter(|_| raw[i] == b'%')
            .and_then(|h| std::str::from_utf8(h).ok())
            .and_then(|h| u8::from_str_radix(h, 16).ok());
        b.push(hex.unwrap_or(raw[i]));
        i += if hex.is_some() { 3 } else { 1 };
    }
    let low = String::from_utf8_lossy(&b).to_lowercase();
    let end = |c: char| c.is_whitespace() || c == '.' || c == '/';
    let last = low.trim_end_matches(end).rsplit('/').next().unwrap_or("");
    last.split(';').any(|x| {
        let ext = x.trim_end_matches(end).rsplit_once('.').map(|e| e.1);
        ext.is_some_and(|e| EXT.contains(&e))
    })
}

const SECRET: &str = "비밀번호 칸이 앞에 있어서 하지 않았어요. 노트북에서 직접 해 주세요.";

impl Ctx<'_> {
    pub(super) fn timer(&mut self, what: Later, minutes: u32) -> Done {
        let Some(had) = self.timers.set(what, minutes) else {
            return fail("예약하지 못했어요. 다시 말해 주세요.");
        };
        Ok(format!(
            "{}{} 뒤에 {}. '예약 취소'라고 하면 없애요. 앱이나 노트북을 껐다 켜면 예약은 사라져요.",
            if had {
                "앞의 예약은 없앴어요. "
            } else {
                ""
            },
            span(u64::from(minutes) * 60),
            what.text()
        ))
    }

    pub(super) fn timer_cancel(&mut self) -> Done {
        ok(if self.timers.cancel() {
            "예약을 없앴어요."
        } else {
            "걸어 둔 예약이 없어요."
        })
    }

    pub(super) fn ask_pc(&mut self, what: Ask) -> Done {
        const NO: &str = "그것을 읽지 못했어요.";
        let os = self.os;
        let said = match what {
            Ask::Timer => Some(match self.timers.view() {
                Some(t) => format!("{} 뒤에 {}.", span(t.left_s), t.text),
                None => "걸어 둔 예약이 없어요. 앱이나 노트북을 껐다 켜면 예약은 사라져요.".into(),
            }),
            Ask::Cpu => os
                .cpu()
                .map(|p| format!("CPU(계산하는 부품)는 지금 {p}% 쓰고 있어요.")),
            Ask::Ram => os.memory().map(|(used, all)| {
                format!(
                    "메모리는 {} 가운데 {}를 쓰고 있어요({}%).",
                    gb(all),
                    gb(used),
                    percent(used, all)
                )
            }),
            Ask::Disk => os.disk().map(|(name, left, all)| {
                format!(
                    "{name} 디스크는 {} 가운데 {}가 남았어요({}%).",
                    gb(all),
                    gb(left),
                    percent(left, all)
                )
            }),
            Ask::Uptime => os
                .uptime_s()
                .map(|s| format!("마지막으로 다시 시작한 지 {} 됐어요.", span(s))),
            Ask::Os => os.os_name().map(|n| format!("{n}이에요.")),
            Ask::Ip => os.local_ip().map(|ip| {
                format!("집 안(공유기 안) 주소는 {ip}예요. 바깥 인터넷 주소는 아니에요.")
            }),
        };
        said.map_or_else(|| fail(NO), Ok)
    }

    pub(super) fn translate(&mut self, to: &str, text: &str) -> Done {
        let url = format!(
            "https://translate.google.com/?sl=auto&tl={to}&text={}&op=translate",
            words::encode(text)
        );
        let Ok(v) = validate_url(&url) else {
            return fail("글이 너무 길어서 번역 화면을 열지 못했어요. 짧게 나눠 말해 주세요.");
        };
        self.site = None;
        self.go(
            &url,
            Some(&v.host),
            "번역 화면을 열었어요.",
            "번역 화면을 열어 달라고 보냈어요.",
        )
    }

    /// 유튜브면 단축키(10초·5초)로, 아니면 재생 중인 프로그램에 부탁한다.
    pub(super) fn seek_by(&mut self, fwd: bool, s: u32) -> Done {
        if s.is_multiple_of(5) {
            match self.video() {
                Ok(w) => {
                    let (ten, five) = if fwd { (b'L', 0x27) } else { (b'J', 0x25) };
                    self.press_keys(&w, &[u16::from(ten)], s / 10)?;
                    self.press_keys(&w, &[five], s % 10 / 5)?;
                    return Ok(format!(
                        "{} {}로 넘겨 달라고 보냈어요.",
                        span(u64::from(s)),
                        if fwd { "앞으" } else { "뒤" }
                    ));
                }
                Err(Stop::Fail(..)) => {}
                Err(e) => return Err(e),
            }
        }
        let n = i32::try_from(s).unwrap_or(0);
        let sent = self.os.media_seek(if fwd { n } else { -n });
        // "10초"를 초 단위로 못 넘기는 재생기: 예전처럼 화살표를 한 번 누른다(글자 칸에서는 누르지 않는다).
        if sent == Acted::Failed && s == 10 && self.os.focus() != Focus::Edit {
            let w = self.hands()?;
            self.press_keys(&w, &[if fwd { 0x27 } else { 0x25 }], 1)?;
            return Ok("영상을 넘겨 달라고 보냈어요. 이 재생기는 한 칸만 넘겨요.".into());
        }
        self.acted(
            sent,
            if fwd {
                "앞으로 넘겼어요."
            } else {
                "뒤로 넘겼어요."
            },
            "넘겨 달라고 보냈어요.",
            "지금 재생 중인 것은 그만큼 넘길 수 없어요. 유튜브는 5초씩 넘길 수 있어요.",
        )
    }

    /// 재생 속도(%). 가장 느린 칸까지 내린 뒤 올린다.
    pub(super) fn speed_set(&mut self, p: u32) -> Done {
        if !p.is_multiple_of(25) || !(25..=200).contains(&p) {
            return fail("재생 속도는 0.25배부터 2배까지, 0.25배씩만 바꿀 수 있어요.");
        }
        let w = self.video()?;
        self.press_keys(&w, &[SHIFT, 0xBC], 16)?;
        self.press_keys(&w, &[SHIFT, 0xBE], p / 25 - 1)?;
        Ok(format!(
            "재생 속도를 {}배로 해 달라고 보냈어요.",
            f64::from(p) / 100.0
        ))
    }

    pub(super) fn scroll_lines(&mut self, up: bool, n: u32) -> Done {
        let w = self.hands()?;
        let k = i32::try_from(n).unwrap_or(0);
        if self.os.wheel_lines(w.id, if up { k } else { -k }) {
            Ok(format!("{n}줄쯤 넘겨 달라고 보냈어요."))
        } else {
            fail("화면을 넘기지 못했어요.")
        }
    }

    pub(super) fn scroll_pages(&mut self, up: bool, n: u32) -> Done {
        let w = self.hands()?;
        self.press_keys(&w, &[if up { 0x21 } else { 0x22 }], n)?;
        Ok(format!("{n}화면 넘겨 달라고 보냈어요."))
    }

    /// 브라우저 확대: 원래 크기로 돌린 뒤 가장 가까운 칸까지 간다.
    pub(super) fn zoom_set(&mut self, p: u32) -> Done {
        let w = self.hands()?;
        if !self.os.is_browser(&w.exe) {
            return fail(
                "몇 %로 맞추기는 브라우저에서만 할 수 있어요. '확대'나 '축소'라고 말해 주세요.",
            );
        }
        let steps = zoom_steps(&w.exe);
        let base = steps.iter().position(|x| *x == 100).unwrap_or(0);
        let (i, near) = steps
            .iter()
            .enumerate()
            .min_by_key(|(_, x)| x.abs_diff(p))
            .map_or((base, 100), |(i, x)| (i, *x));
        self.press_keys(&w, &[CTRL, u16::from(b'0')], 1)?;
        let key = if i > base { 0xBB } else { 0xBD };
        self.press_keys(
            &w,
            &[CTRL, key],
            u32::try_from(i.abs_diff(base)).unwrap_or(0),
        )?;
        Ok(if near == p {
            format!("{p}%로 해 달라고 보냈어요.")
        } else {
            format!("{p}% 칸이 없어서 가장 가까운 {near}%로 해 달라고 보냈어요.")
        })
    }

    pub(super) fn settings(&mut self, page: &str) -> Done {
        let Some(target) = settings_target(page) else {
            return fail("그 설정 화면은 몰라요.");
        };
        self.site = None;
        self.start(
            |os| os.open_place(target),
            |w| is_settings(&w.exe),
            "설정 화면을 열었어요.",
            "설정 화면을 열어 달라고 보냈어요.",
        )
    }

    /// 파일을 고르는 창(열기·저장)에서 글자 칸이 아닌 곳에 커서가 있나.
    pub(super) fn on_files(&self, w: &Win) -> bool {
        self.os.class(w.id) == DIALOG && self.os.focus() != Focus::Edit
    }

    /// 윈도우 설정 창인가. 겉 창(`applicationframehost.exe`)은 다른 앱도 쓰므로 제목까지 본다.
    pub(super) fn in_settings(&self, id: u64, exe: &str) -> bool {
        let named = || {
            let all = self.os.windows();
            let w = all.iter().find(|w| w.id == id);
            w.is_none_or(|w| ["설정", "Settings"].contains(&w.title.trim()))
        };
        exe == "systemsettings.exe" || (exe == "applicationframehost.exe" && named())
    }

    /// 지우거나 되돌리는 단추면 거절한다. `dialog` = 파일을 고르는 창이나 물음 창.
    pub(super) fn may_name(
        &self,
        id: u64,
        exe: &str,
        dialog: bool,
        name: &str,
    ) -> Result<(), Stop> {
        if self.in_settings(id, exe) && words::resets(name) {
            return fail(SETTING);
        }
        if (dialog || is_runner(exe)) && words::deletes(name) {
            return fail(NO_DELETE);
        }
        Ok(())
    }

    /// 엔터나 스페이스를 눌러도 되는가. 둘 다 커서가 있는 단추를 누르는 키다.
    pub(super) fn may_push(&self, w: &Win, space: bool) -> Result<(), Stop> {
        self.may_write(w)?;
        let os = self.os;
        if self.in_settings(w.id, &w.exe) && os.focus() != Focus::Edit {
            return fail(SETTING_KEY);
        }
        if !os.is_browser(&w.exe) {
            return Ok(());
        }
        let addr = os.address(w.id).unwrap_or_default();
        let web = omnibox_url(&addr).is_some();
        let mut place = os.place();
        if place == Place::Bar && os.focus() == Focus::Edit {
            // 주소창이나 찾기 칸: 스페이스는 글자다.
            return if space || (safe_address(&addr) && !program_url(&addr)) {
                Ok(())
            } else {
                fail("주소창에는 웹 주소나 검색어일 때만 엔터를 눌러요.")
            };
        }
        // 페이지를 막 열면 커서가 도구 모음에 있을 때가 있다. 스페이스(영상 멈추기)는 페이지로 옮긴 뒤 누른다.
        if space && web && place == Place::Bar && os.focus_page(w.id) {
            self.until(FOCUS_MS, || (os.place() == Place::Page).then_some(()))?;
            place = os.place();
        }
        if place == Place::Page && web {
            Ok(())
        } else {
            fail(NOT_WEB)
        }
    }

    fn no_secret(&self) -> Result<(), Stop> {
        if self.os.focus() == Focus::Password {
            return fail(SECRET);
        }
        Ok(())
    }

    fn put_cursor(&mut self, x: i32, y: i32, did: &str) -> Done {
        self.no_secret()?;
        self.check()?;
        match self.os.cursor_to(x, y) {
            Some(p) if p.0.abs_diff(x) <= 1 && p.1.abs_diff(y) <= 1 => ok(did),
            Some(_) => ok("화면 끝까지 옮겼어요."),
            None => fail("마우스를 옮기지 못했어요."),
        }
    }

    pub(super) fn mouse_move(&mut self, dx: i32, dy: i32) -> Done {
        let Some((x, y)) = self.os.cursor_at() else {
            return fail("마우스가 어디 있는지 알 수 없어요.");
        };
        self.put_cursor(x + dx, y + dy, "마우스를 옮겼어요.")
    }

    /// 주 화면을 가로 40칸, 세로 25칸으로 나눈 자리의 한가운데로.
    pub(super) fn mouse_cell(&mut self, c: u32, r: u32) -> Done {
        let Some((w, h)) = self.os.main_screen() else {
            return fail("화면 크기를 알 수 없어요.");
        };
        let mid =
            |size: i32, i: u32, n: i32| (2 * i32::try_from(i).unwrap_or(1) - 1) * size / (2 * n);
        self.put_cursor(mid(w, c, 40), mid(h, r, 25), "마우스를 그 자리로 옮겼어요.")
    }

    pub(super) fn hotkey(&mut self, s: &str, n: u32) -> Done {
        const NO: &str = "이 창에서는 그 단축키를 말로 누르지 않아요.";
        let name = tidy(s);
        let Some((_, keys, on, many)) = HOTKEYS.iter().find(|h| h.0 == name) else {
            return fail("그 단축키는 말로 누르지 않아요.");
        };
        if n > 1 && !many {
            return fail("그 단축키는 한 번씩만 눌러요.");
        }
        if *on == On::Windows {
            for i in 0..n {
                if i > 0 {
                    self.pause(150)?;
                }
                self.check()?;
                if !self.os.chord(keys) {
                    return fail("키를 누르지 못했어요.");
                }
            }
            // 앞 창이 바뀌는 단축키들이다: 다음 단계는 그때 앞에 있는 창에 한다.
            self.target = None;
            self.site = None;
            return ok("단축키를 보냈어요.");
        }
        let w = self.hands()?;
        let class = self.os.class(w.id);
        let place = self.os.place();
        if is_shell(&w.exe, &class) || place == Place::Terminal {
            return fail(SHELL);
        }
        let files = is_runner(&w.exe);
        if files && (w.exe != "explorer.exe" || !matches!(on, On::Files | On::Any)) {
            return fail(NO);
        }
        if is_ide(&w.exe) && (place != Place::Code || !matches!(on, On::Code | On::Any)) {
            return fail(NO);
        }
        self.no_secret()?;
        // 파일을 고르는 창에서는 파일이 지워지거나 이름이 바뀐다.
        let edits = matches!(
            name.as_str(),
            "ctrl+d" | "ctrl+delete" | "ctrl+backspace" | "f2"
        );
        if edits && self.on_files(&w) {
            return fail(NO_DELETE);
        }
        self.press_keys(&w, keys, n)?;
        self.moved = Moved::Key;
        ok("단축키를 보냈어요.")
    }
}

/// 설정 화면의 창인가.
pub(super) fn is_settings(exe: &str) -> bool {
    matches!(exe, "systemsettings.exe" | "applicationframehost.exe")
}

/// 설정 화면을 여는 고정 글(목록에 있는 것만).
fn settings_target(page: &str) -> Option<&'static str> {
    let same = |x: &&&str| x.strip_prefix("ms-settings:") == Some(page);
    SETTINGS.iter().find(same).copied()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hotkeys_are_a_tidy_closed_list_without_the_dangerous_ones() {
        let mut seen = Vec::new();
        for (name, keys, on, _) in HOTKEYS {
            assert_eq!(tidy(name), *name, "이름 차례");
            assert!(!seen.contains(name), "{name} 겹침");
            seen.push(name);
            assert_eq!(keys.len(), name.split('+').count(), "{name}");
            assert_eq!(keys.contains(&WIN), *on == On::Windows, "{name}");
        }
        for no in [
            "win+r",
            "win+x",
            "win+l",
            "ctrl+alt+delete",
            "alt+f4",
            "ctrl+v",
            "ctrl+enter",
            "enter",
            "ctrl+shift+esc",
            "ctrl+shift+i",
            "ctrl+shift+j",
            "f5",
            "f12",
            "ctrl+f5",
            "shift+delete",
            "ctrl+w",
            "ctrl+f4",
            "ctrl+shift+enter",
            "ctrl+backtick",
            "ctrl+shift+p",
            "win+1",
            "win+h",
            "ctrl+j",
        ] {
            assert!(!seen.iter().any(|x| **x == tidy(no)), "{no}");
        }
        assert_eq!(tidy("win+shift+s"), "shift+win+s");
        // 탐색기에서 파일을 지우는 키는 탐색기에서 안 된다.
        for del in ["ctrl+d", "ctrl+delete"] {
            let h = HOTKEYS.iter().find(|h| h.0 == del).unwrap();
            assert!(!matches!(h.2, On::Files | On::Any), "{del}");
        }
    }

    #[test]
    fn cells_and_settings_are_strict() {
        assert_eq!(cell("40,25"), Some((40, 25)));
        for bad in [
            "", "1", "0,1", "41,1", "1,26", "+1,1", "1, 1", "1,1,1", "001,1",
        ] {
            assert_eq!(cell(bad), None, "{bad}");
        }
        assert_eq!(settings_target("display"), Some("ms-settings:display"));
        assert_eq!(settings_target("display?x=1"), None);
        let mut v = SETTINGS.to_vec();
        v.dedup();
        assert!(v.is_sorted() && v.len() == SETTINGS.len());
    }

    #[test]
    fn spans_read_naturally() {
        assert_eq!(span(20), "20초");
        assert_eq!(span(3_900), "1시간 5분");
        assert_eq!(span(90_000), "1일 1시간");
        assert_eq!(gb(1_610_612_736), "1.5GB");
        assert_eq!(percent(1, 0), 0);
    }
}
