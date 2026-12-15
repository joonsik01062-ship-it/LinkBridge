//! 과제 안전 금고(폰이 고른 폴더의 저장 기록을 보관). 로직은 `lb-net::vault`, 여기는 서비스 생성·설정 저장·화면 명령·주기 훑기 스레드.
//! 스위치는 기본 꺼짐이고, 지킬 폴더는 사용자가 앱에서 직접 입력한 경로(검사 통과)만 쓴다.
use lb_net::vault::{VaultHandler, VaultService, VaultView};
use std::sync::Arc;
use tauri::AppHandle;

use crate::PairApp;

pub fn new_service(
    handle: AppHandle,
    enabled: bool,
    root: &str,
    store_base: Option<std::path::PathBuf>,
) -> Arc<VaultService> {
    let svc = VaultService::new(
        Arc::new(crate::screen::EngineSink(handle)),
        enabled,
        Some(root),
    );
    // 노트북 로컬 버전 보관소: 지킬 폴더가 아니라 앱 데이터 폴더 안 `vault`.
    if let Some(b) = store_base {
        svc.set_store_base(&b);
    }
    let s2 = svc.clone();
    let _ = std::thread::Builder::new()
        .name("lb-vault".into())
        .spawn(move || loop {
            std::thread::sleep(std::time::Duration::from_secs(3));
            s2.tick();
        });
    svc
}

pub fn handler(s: &Arc<VaultService>) -> Arc<dyn lb_net::link::FrameHandler> {
    Arc::new(VaultHandler(s.clone()))
}

#[tauri::command]
pub fn vault_state(app: tauri::State<PairApp>) -> VaultView {
    app.vault.view()
}

#[tauri::command]
pub fn vault_set_enabled(app: tauri::State<PairApp>, enabled: bool) -> Result<(), String> {
    if enabled && app.vault.view().folder.is_empty() {
        return Err("먼저 지킬 폴더를 골라 주세요.".into());
    }
    app.vault.set_enabled(enabled);
    app.link.update_settings(|s| s.vault_enabled = enabled);
    Ok(())
}

/// 지킬 폴더를 정한다(경로를 직접 입력). 검사에 실패하면 이유를 돌려주고 아무것도 바꾸지 않는다.
#[tauri::command]
pub fn vault_set_root(app: tauri::State<PairApp>, path: String) -> Result<String, String> {
    let p = app.vault.set_root(&path)?;
    app.link.update_settings(|s| s.vault_root = p.clone());
    Ok(p)
}

#[tauri::command]
pub fn vault_clear_root(app: tauri::State<PairApp>) {
    app.vault.clear_root();
    app.vault.set_enabled(false);
    app.link.update_settings(|s| {
        s.vault_root = String::new();
        s.vault_enabled = false;
    });
}
