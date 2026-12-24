//! 폰이 노트북 브라우저 "안쪽"을 조작(웹 조작). 로직은 `lb-net::web_control`, 여기는 서비스 생성·설정 저장·화면 명령.
//! 스위치는 기본 꺼짐. 확장과 앱이 쓰는 설치 토큰(`web_token`)은 처음 한 번 만들어 설정 파일에 저장하고, 화면에서 복사해 확장 옵션에 붙여 넣는다.
use lb_net::cdp::CdpBackend;
#[cfg(windows)]
use lb_net::page_pull::{omnibox_url, PageReader, Pulled};
use lb_net::tab_bridge::{new_token, TabBridge};
use lb_net::web_control::{BrowserEntry, WebBridge, WebControlHandler, WebControlService};
use lb_net::web_router::Router;
use serde::Serialize;
use std::path::PathBuf;
use std::sync::Arc;
use tauri::{AppHandle, Manager};

use crate::PairApp;

/// 서비스를 만든다. 토큰이 없으면(처음 실행) 새로 만들어 `save_token`으로 저장하고, 로컬 다리에 알린다.
pub fn new_service(
    handle: AppHandle,
    enabled: bool,
    bridge: Option<TabBridge>,
    token: &str,
    save_token: impl FnOnce(&str),
) -> (Arc<WebControlService>, Arc<CdpBackend>) {
    let mut token = token.to_string();
    if token.len() < 16 {
        if let Some(t) = new_token() {
            save_token(&t);
            token = t;
        }
    }
    if let Some(b) = &bridge {
        b.set_token(&token);
        // 확장 폴더의 app_token.json 도 같은 암호로 맞춰 둔다(이미 풀어 둔 적이 있을 때만).
        let dir = ext_dir(&handle);
        if dir.join("manifest.json").is_file() {
            let _ = lb_net::ext_files::write_extension(&dir, &token);
        }
    }
    let profile = handle
        .path()
        .app_data_dir()
        .map(|d| d.join("cdp-profile"))
        .unwrap_or_else(|_| std::env::temp_dir().join("linkbridge-cdp-profile"));
    let cdp = Arc::new(CdpBackend::new(profile));
    // 전용 창은 별도 스위치 없이 '웹 조작 허용'을 따른다: 켜면 확장이 없을 때 자동으로 전용 창을 쓴다.
    cdp.set_allowed(enabled);
    let svc_bridge: Arc<dyn WebBridge> = Arc::new(Router::new(bridge, cdp.clone()));
    let svc = WebControlService::new(
        svc_bridge,
        Arc::new(crate::screen::EngineSink(handle)),
        enabled,
    );
    #[cfg(windows)]
    svc.set_reader(Arc::new(OsPageReader(std::sync::Mutex::new(()))));
    (svc, cdp)
}

/// 폰 [지금 가져오기](확장 없이): 앞 브라우저 주소창을 UI Automation 으로 읽고, 안 되면 그 창을 앞에 두고 Ctrl+L → Ctrl+C(클립보드 원복).
/// 브라우저 창이 없으면 클립보드 글. 키를 누르는 길이 겹치지 않게 한 번에 하나만.
#[cfg(windows)]
struct OsPageReader(std::sync::Mutex<()>);

#[cfg(windows)]
impl PageReader for OsPageReader {
    fn pull(&self) -> Pulled {
        let _one = self.0.lock().unwrap_or_else(|e| e.into_inner());
        let Some(win) = lb_os::browser_url::front_browser() else {
            if lb_os::clipboard_is_protected() {
                return Pulled::Protected;
            }
            return lb_os::clipboard_text()
                .filter(|t| !t.trim().is_empty())
                .map_or(Pulled::Nothing, Pulled::Clipboard);
        };
        let title = win.title.clone();
        let found = |address: String| Pulled::Address {
            address,
            title: title.clone(),
        };
        if let Some(a) =
            lb_os::browser_url::read_address_bar(win.id).filter(|a| omnibox_url(a).is_some())
        {
            return found(a);
        }
        // 보호 표시가 있는 클립보드는 비우고 되돌리면 표시를 잃는다: 키 방법을 쓰지 않는다.
        if lb_os::clipboard_is_protected() || !lb_os::focus_window(win.id) {
            return Pulled::Unreadable;
        }
        std::thread::sleep(std::time::Duration::from_millis(250));
        let front = lb_os::input_context().window.and_then(|w| w.exe);
        if !front.is_some_and(|e| lb_os::is_browser_exe(&e)) {
            return Pulled::Unreadable;
        }
        crate::edge::read_url_by_keys().map_or(Pulled::Unreadable, found)
    }
}

/// 확장 파일을 풀어 놓는 폴더(앱 데이터 안). 브라우저에서 "압축해제된 확장 프로그램을 로드합니다"로 이 폴더를 고른다.
fn ext_dir(h: &AppHandle) -> PathBuf {
    h.path()
        .app_data_dir()
        .map(|d| d.join("extension").join("chromium"))
        .unwrap_or_else(|_| std::env::temp_dir().join("linkbridge-extension"))
}

/// 직접 연결 처리기(연결 스레드를 막지 않는다).
pub fn handler(s: &Arc<WebControlService>) -> Arc<dyn lb_net::link::FrameHandler> {
    Arc::new(WebControlHandler(s.clone()))
}

#[derive(Serialize)]
pub struct WebState {
    pub supported: bool,
    pub bridge_ok: bool,
    pub enabled: bool,
    pub extension_connected: bool,
    pub handled: u64,
    pub last: String,
    /// 화면에 그대로 보일 한 줄 상태(예: "확장 연결됨: Edge 1개 · 전용 창 꺼짐").
    pub status_line: String,
    /// 연결된 확장(브라우저·프로필).
    pub browsers: Vec<BrowserEntry>,
    /// 전용 창(CDP): off · stopped · running · no_browser · failed.
    pub dedicated: String,
    pub dedicated_browser: String,
    /// 전용 창을 못 열었거나 여는 중일 때의 구체적 이유·진행 안내(한 문장).
    pub dedicated_detail: String,
    /// 떠 있을 때 `normal`(창 있음) · `headless`(창 없는 모드).
    pub dedicated_mode: String,
    /// 여는 중일 때의 진행 단계 `n/4`(없으면 빈 문자열).
    pub dedicated_step: String,
    /// 직전 프로필을 못 써서 새 프로필로 바뀌었다(사이트에 다시 로그인해야 한다).
    pub dedicated_profile_changed: bool,
    pub cdp_enabled: bool,
    /// 연결 안 될 때의 이유 코드(규격 2.10 `why`), 연결돼 있으면 빈 문자열.
    pub why: String,
    pub ext_folder: String,
}

#[tauri::command]
pub fn web_state(app: tauri::State<PairApp>) -> WebState {
    let v = app.web.view();
    WebState {
        supported: lb_os::SUPPORTED,
        bridge_ok: app.edge.bridge.is_some(),
        enabled: v.enabled,
        extension_connected: v.extension_connected,
        handled: v.handled,
        last: v.last,
        status_line: v.status_line,
        browsers: v.browsers,
        dedicated: v.dedicated,
        dedicated_browser: v.dedicated_browser,
        dedicated_detail: v.dedicated_detail,
        dedicated_mode: v.dedicated_mode,
        dedicated_step: v.dedicated_step,
        dedicated_profile_changed: v.dedicated_profile_changed,
        cdp_enabled: app.web_cdp.allowed(),
        why: v.why,
        ext_folder: ext_dir_of(&app).display().to_string(),
    }
}

fn ext_dir_of(app: &PairApp) -> PathBuf {
    app.web_ext_dir.clone()
}

/// 전용 창을 지금 띄운다(최대 20초 걸려서 별도 스레드에서; 결과는 상태 줄이 보여 준다).
#[tauri::command]
pub fn web_cdp_start(app: tauri::State<PairApp>) -> Result<(), String> {
    if !app.web_cdp.allowed() {
        return Err("먼저 '폰이 웹 페이지 조작 허용'을 켜 주세요.".into());
    }
    let c = app.web_cdp.clone();
    std::thread::spawn(move || {
        let _ = c.start();
    });
    Ok(())
}

#[tauri::command]
pub fn web_cdp_stop(app: tauri::State<PairApp>) {
    // 사용자가 직접 닫았다: 폰이나 [전용 창 열기]가 다시 열라고 하기 전에는 자동 폴백이 다시 열지 않는다.
    app.web_cdp.stop_by_user();
}

/// 전용 창을 화면에 보이게(`true`) 하거나 화면 밖으로 숨긴다(`false`). 로그인이 필요한 사이트에서 사용자가 직접 로그인하는 길.
#[tauri::command]
pub fn web_cdp_show(app: tauri::State<PairApp>, visible: bool) -> Result<(), String> {
    let r = app.web_cdp.set_window_visible(visible);
    if r.get("status").and_then(|s| s.as_str()) == Some("ok") {
        Ok(())
    } else if r.get("status").and_then(|s| s.as_str()) == Some("unsupported") {
        Err(
            "창 없는 모드로 열려 있어서 창을 보일 수 없어요. 화면 사진은 폰에서 볼 수 있어요."
                .into(),
        )
    } else {
        Err("전용 창이 떠 있지 않아요. 먼저 [전용 창 열기]를 눌러 주세요.".into())
    }
}

/// 전용 창이 지금 화면에 보이게 해 둔 상태인가.
#[tauri::command]
pub fn web_cdp_window_visible(app: tauri::State<PairApp>) -> bool {
    app.web_cdp.window_visible()
}

/// 확장 설치 도우미: 확장 파일(연결 암호 포함)을 폴더에 풀고, 그 폴더와 브라우저의 확장 관리 페이지를 연다.
/// `browser`: `edge`·`chrome`(없는 브라우저면 다른 쪽). 폴더 경로를 돌려준다.
#[tauri::command]
pub fn web_install_helper(app: tauri::State<PairApp>, browser: String) -> Result<String, String> {
    let dir = ext_dir_of(&app);
    let token = app.link.settings().web_token;
    lb_net::ext_files::write_extension(&dir, &token)
        .map_err(|_| "확장 파일을 폴더에 풀지 못했어요.".to_string())?;
    open_folder(&dir);
    let (first, second) = if browser == "chrome" {
        ("chrome", "edge")
    } else {
        ("edge", "chrome")
    };
    let page = |k: &str| {
        if k == "edge" {
            "edge://extensions"
        } else {
            "chrome://extensions"
        }
    };
    if !lb_net::cdp::open_in_browser(first, page(first))
        && !lb_net::cdp::open_in_browser(second, page(second))
    {
        return Err(format!(
            "크롬·엣지를 찾지 못했어요. 폴더는 열었어요: {}",
            dir.display()
        ));
    }
    Ok(dir.display().to_string())
}

fn open_folder(p: &std::path::Path) {
    // 셸을 거치지 않고 인자로만 넘긴다.
    let _ = if cfg!(windows) {
        std::process::Command::new("explorer.exe").arg(p).spawn()
    } else if cfg!(target_os = "macos") {
        std::process::Command::new("open").arg(p).spawn()
    } else {
        std::process::Command::new("xdg-open").arg(p).spawn()
    };
}

#[tauri::command]
pub fn web_set_enabled(app: tauri::State<PairApp>, enabled: bool) {
    app.web.set_enabled(enabled);
    // 전용 창(자동 폴백)도 같은 스위치: 끄면 띄운 전용 창도 닫는다.
    app.web_cdp.set_allowed(enabled);
    app.link.update_settings(|s| s.web_enabled = enabled);
}

/// 확장 옵션에 붙여 넣을 설치 토큰.
#[tauri::command]
pub fn web_token(app: tauri::State<PairApp>) -> String {
    app.link.settings().web_token
}

/// 토큰을 새로 만든다(예전 토큰을 쓰던 확장은 연결이 끊긴다). 새 토큰을 돌려준다.
#[tauri::command]
pub fn web_new_token(app: tauri::State<PairApp>) -> Result<String, String> {
    let t = new_token().ok_or("이 컴퓨터에서 무작위 값을 만들지 못했어요.")?;
    if let Some(b) = &app.edge.bridge {
        b.set_token(&t);
    }
    // 풀어 둔 확장 폴더의 암호 파일도 새 암호로(이미 푼 적이 있을 때만).
    let dir = ext_dir_of(&app);
    if dir.join("manifest.json").is_file() {
        let _ = lb_net::ext_files::write_extension(&dir, &t);
    }
    app.link.update_settings(|s| s.web_token = t.clone());
    Ok(t)
}
