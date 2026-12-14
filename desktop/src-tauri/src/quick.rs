//! 폰이 보낸 글·서명 그림 받기(빠른 전달)의 노트북 쪽 연결부. 로직은 `lb-net::quick`, OS 일은 `lb-os`(Windows만).
//! Windows가 아니면 클립보드·커서 입력은 광고하지 않고(파일 저장만 광고), 해당 요청에는 `unsupported`로 답한다.
use lb_net::link::FrameHandler;
use lb_net::quick::{QuickBackend, QuickHandler, QuickService, QuickView};
use serde::Serialize;
use std::path::PathBuf;
use std::sync::Arc;
use tauri::AppHandle;

use crate::PairApp;

struct OsQuick;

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
        let dir = save_dir().ok_or("폴더를 찾지 못했어요.")?;
        std::fs::create_dir_all(&dir).map_err(|_| "폴더를 만들지 못했어요.".to_string())?;
        // 새 파일만 만든다(같은 이름이 있으면 실패: 덮어쓰지 않는다).
        let mut f = std::fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(dir.join(file_name))
            .map_err(|_| "파일을 만들지 못했어요.".to_string())?;
        std::io::Write::write_all(&mut f, png).map_err(|_| "저장하지 못했어요.".to_string())?;
        Ok("다운로드\\LinkBridge".to_string())
    }
}

pub fn new_service(handle: AppHandle, enabled: bool) -> Arc<QuickService> {
    QuickService::new(
        Arc::new(OsQuick),
        Arc::new(crate::screen::EngineSink(handle)),
        enabled,
    )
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
