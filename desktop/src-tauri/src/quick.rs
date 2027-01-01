//! 폰이 보낸 글·서명 그림 받기(빠른 전달)의 노트북 쪽 연결부. 로직은 `lb-net::quick`, OS 일은 `lb-os`(Windows만).
//! Windows가 아니면 클립보드·커서 입력은 광고하지 않고(파일 저장만 광고), 해당 요청에는 `unsupported`로 답한다.
use lb_net::link::FrameHandler;
#[cfg(windows)]
use lb_net::quick::Pick;
use lb_net::quick::{QuickBackend, QuickHandler, QuickService, QuickView};
use serde::Serialize;
use std::path::PathBuf;
#[cfg(windows)]
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
#[cfg(windows)]
use std::time::{Duration, Instant};
use tauri::AppHandle;

use crate::PairApp;

struct OsQuick(#[cfg_attr(not(windows), allow(dead_code))] AppHandle);

/// 다운로드 폴더 아래 LinkBridge. 홈 위치는 환경 변수로만 찾는다(새 의존성 없음).
fn save_dir() -> Option<PathBuf> {
    let home = std::env::var_os("USERPROFILE").or_else(|| std::env::var_os("HOME"))?;
    Some(PathBuf::from(home).join("Downloads").join("LinkBridge"))
}

impl QuickBackend for OsQuick {
    fn clip_supported(&self) -> bool {
        cfg!(windows)
    }
    #[cfg(windows)]
    fn clip_text(&self, text: &str) -> bool {
        let _own = lb_net::clip_push::OwnWrite::begin();
        lb_os::set_clipboard_text(Some(text))
    }
    #[cfg(not(windows))]
    fn clip_text(&self, _text: &str) -> bool {
        false
    }
    #[cfg(windows)]
    fn type_text(&self, text: &str) -> bool {
        // 줄바꿈은 글자가 아니라 Enter 키로 보낸다.
        let mut ok = true;
        for (i, line) in text.split('\n').enumerate() {
            if i > 0 {
                ok &= lb_os::key_vk(0x0D, true);
                ok &= lb_os::key_vk(0x0D, false);
            }
            if !line.is_empty() {
                ok &= lb_os::type_text(line);
            }
        }
        ok
    }
    #[cfg(not(windows))]
    fn type_text(&self, _text: &str) -> bool {
        false
    }
    #[cfg(windows)]
    fn clip_png(&self, png: &[u8]) -> bool {
        lb_os::set_clipboard_png(png)
    }
    #[cfg(not(windows))]
    fn clip_png(&self, _png: &[u8]) -> bool {
        false
    }
    fn save_png(&self, file_name: &str, png: &[u8]) -> Result<String, String> {
        write_new(file_name, png, false)
    }
    fn save_file(&self, file_name: &str, data: &[u8]) -> Result<String, String> {
        write_new(file_name, data, true)
    }
    fn paste_supported(&self) -> bool {
        cfg!(windows)
    }
    fn pick_supported(&self) -> bool {
        cfg!(windows)
    }
    #[cfg(windows)]
    fn pick_click(&self, _label: &str, cancel: &AtomicBool, timeout: Duration) -> Pick {
        // 십자 커서로 바꾸고, 눌려 있던 버튼이 떼어진 뒤 처음 눌리는 왼쪽 버튼을 클릭으로 본다. ESC는 취소.
        // 클릭 자체는 가로채지 않는다(대상 프로그램에 그대로 전달되어 그 자리에 커서가 놓인다).
        let _cur = lb_os::fin::crosshair_begin();
        let end = Instant::now() + timeout;
        let mut was_down = lb_os::key_down(0x01);
        let res = loop {
            if cancel.load(Ordering::SeqCst) {
                break Pick::Cancelled;
            }
            if lb_os::key_down(0x1B) {
                break Pick::Esc;
            }
            let down = lb_os::key_down(0x01);
            if down && !was_down {
                // 클릭이 대상 창에 닿고 캐럿이 자리 잡을 시간을 준다.
                std::thread::sleep(Duration::from_millis(250));
                break Pick::Clicked;
            }
            was_down = down;
            if Instant::now() >= end {
                break Pick::Timeout;
            }
            std::thread::sleep(Duration::from_millis(15));
        };
        lb_os::fin::crosshair_end();
        res
    }
    #[cfg(windows)]
    fn countdown_paste(&self, secs: u32, label: &str, cancel: &AtomicBool) -> bool {
        // 카운트다운 창(항상 위, 포커스를 가져가지 않음)을 보이고, 취소하지 않았으면 Ctrl+V.
        let win = show_countdown(&self.0, secs, label);
        let end = Instant::now() + Duration::from_secs(u64::from(secs));
        while Instant::now() < end && !cancel.load(Ordering::SeqCst) {
            std::thread::sleep(Duration::from_millis(50));
        }
        if let Some(w) = win {
            let _ = w.close();
        }
        if cancel.load(Ordering::SeqCst) {
            return false;
        }
        let mut ok = lb_os::key_vk(0x11, true); // Ctrl
        ok &= lb_os::key_vk(0x56, true); // V
        ok &= lb_os::key_vk(0x56, false);
        ok &= lb_os::key_vk(0x11, false);
        ok
    }
}

/// 다운로드\LinkBridge 안에 새 파일로만 쓴다. 같은 이름이 있으면 `이름 (2).확장자`처럼 번호를 붙이고 덮어쓰지 않는다.
/// 폴더가 바로 가기(링크)면 거절한다. 이름은 이미 노트북이 평탄화한 것이다.
fn write_new(file_name: &str, data: &[u8], numbered: bool) -> Result<String, String> {
    let dir = save_dir().ok_or("폴더를 찾지 못했어요.")?;
    std::fs::create_dir_all(&dir).map_err(|_| "폴더를 만들지 못했어요.".to_string())?;
    if std::fs::symlink_metadata(&dir)
        .map(|m| m.file_type().is_symlink())
        .unwrap_or(true)
    {
        return Err("폴더를 쓸 수 없어요.".into());
    }
    if file_name.contains(['/', '\\']) || file_name.starts_with('.') {
        return Err("파일 이름이 올바르지 않아요.".into());
    }
    let (stem, ext) = match file_name.rfind('.') {
        Some(i) if i > 0 => (&file_name[..i], &file_name[i..]),
        _ => (file_name, ""),
    };
    let tries = if numbered { 99 } else { 1 };
    for n in 1..=tries {
        let name = if n == 1 {
            file_name.to_string()
        } else {
            format!("{stem} ({n}){ext}")
        };
        match std::fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(dir.join(&name))
        {
            Ok(mut f) => {
                return std::io::Write::write_all(&mut f, data)
                    .map(|_| "다운로드\\LinkBridge".to_string())
                    .map_err(|_| {
                        let _ = std::fs::remove_file(dir.join(&name));
                        "저장하지 못했어요.".to_string()
                    });
            }
            Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => continue,
            Err(_) => return Err("파일을 만들지 못했어요.".into()),
        }
    }
    Err("파일을 만들지 못했어요.".into())
}

#[cfg(windows)]
fn show_countdown(h: &AppHandle, secs: u32, label: &str) -> Option<tauri::WebviewWindow> {
    use tauri::{WebviewUrl, WebviewWindowBuilder};
    let mut enc = String::new();
    for b in label.bytes() {
        if b.is_ascii_alphanumeric() {
            enc.push(b as char);
        } else {
            enc.push_str(&format!("%{b:02X}"));
        }
    }
    let url = format!("paste.html?secs={secs}&label={enc}");
    WebviewWindowBuilder::new(h, "paste-countdown", WebviewUrl::App(url.into()))
        .inner_size(340.0, 130.0)
        .decorations(false)
        .always_on_top(true)
        .skip_taskbar(true)
        .focused(false)
        .resizable(false)
        .shadow(true)
        .build()
        .ok()
}

pub fn new_service(handle: AppHandle, enabled: bool, paste: bool) -> Arc<QuickService> {
    let svc = QuickService::new(
        Arc::new(OsQuick(handle.clone())),
        Arc::new(crate::screen::EngineSink(handle)),
        enabled,
    );
    svc.set_paste_enabled(paste);
    svc
}

pub fn handler(s: &Arc<QuickService>) -> Arc<dyn FrameHandler> {
    Arc::new(QuickHandler(s.clone()))
}

#[derive(Serialize)]
pub struct QuickState {
    #[serde(flatten)]
    pub view: QuickView,
}

#[tauri::command]
pub fn quick_state(app: tauri::State<PairApp>) -> QuickState {
    QuickState {
        view: app.quick.view(),
    }
}

#[tauri::command]
pub fn quick_set_enabled(app: tauri::State<PairApp>, enabled: bool) {
    app.quick.set_enabled(enabled);
    app.link.update_settings(|s| s.quick_enabled = enabled);
}

#[tauri::command]
pub fn quick_set_paste_enabled(app: tauri::State<PairApp>, enabled: bool) {
    app.quick.set_paste_enabled(enabled);
    app.link
        .update_settings(|s| s.quick_paste_enabled = enabled);
}

/// 카운트다운 창의 [취소] 버튼.
#[tauri::command]
pub fn quick_paste_cancel(app: tauri::State<PairApp>) {
    app.quick.cancel_paste();
}
