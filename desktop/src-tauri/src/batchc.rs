//! 배치 C(노트북 서버·파일·검색)의 노트북 앱 쪽 연결부: 그거 어디 갔지(10)·내 자료에게 질문(30), 화면 조준(25), 임시 웹 공유(우편함 12·모둠판 23).
//! 로직은 모두 `lb-net`(`docsearch`·`find`·`snap`·`webshare`·`websrv`·`blobs`), 여기는 서비스 생성·설정 저장·화면 명령·OS 일(파일 열기·저장·캡처)이다.
//! 네 스위치(`find_enabled`·`snap_enabled`·`share_enabled`)는 모두 기본 꺼짐이다.
use lb_net::blobs::BlobStore;
use lb_net::find::{FindBackend, FindHandler, FindService, FindView};
use lb_net::link::FrameHandler;
use lb_net::snap::{Raw, SnapBackend, SnapHandler, SnapService, SnapView, SnapWin, Target};
use lb_net::webshare::{RoomInfo, ShareBackend, ShareService, ShareView};
use std::net::IpAddr;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use tauri::AppHandle;

use crate::PairApp;

pub struct BatchC {
    pub find: Arc<FindService>,
    pub snap: Arc<SnapService>,
    pub share: Arc<ShareService>,
}

struct OsFind;
impl FindBackend for OsFind {
    fn open_path(&self, p: &Path) -> bool {
        // 셸을 거치지 않고 인자로만 넘긴다(경로의 특수 문자가 명령으로 해석되지 않는다). 관리자 권한이면 낮춰서 연다.
        let prog = if cfg!(windows) {
            "explorer.exe"
        } else if cfg!(target_os = "macos") {
            "open"
        } else {
            "xdg-open"
        };
        lb_os::userproc::spawn_detached(prog, &[p])
    }
}

struct OsSnap;
impl SnapBackend for OsSnap {
    fn supported(&self) -> bool {
        cfg!(windows)
    }
    #[cfg(windows)]
    fn list_windows(&self) -> Vec<SnapWin> {
        lb_os::list_windows()
            .into_iter()
            .filter(|w| !w.elevated && !w.title.trim().is_empty())
            .map(|w| SnapWin {
                id: w.id,
                title: w.title,
                exe: w.exe,
                w: (w.rect.right - w.rect.left).max(0) as u32,
                h: (w.rect.bottom - w.rect.top).max(0) as u32,
                minimized: w.minimized,
            })
            .collect()
    }
    #[cfg(not(windows))]
    fn list_windows(&self) -> Vec<SnapWin> {
        vec![]
    }
    #[cfg(windows)]
    fn capture(&self, t: Target) -> Result<Raw, String> {
        match t {
            Target::Screen => {
                let p = lb_os::probe().ok_or("화면 정보를 읽지 못했어요.")?;
                let mut c = lb_os::Capturer::new(p.screen).ok_or("화면을 읽지 못했어요.")?;
                let (w, h) = c.size();
                let bgra = c.grab().ok_or("화면을 읽지 못했어요.")?;
                Ok(Raw { w, h, bgra })
            }
            Target::Window(id) => {
                let (w, h, bgra) = lb_os::capture_window(id)
                    .ok_or("그 창을 읽지 못했어요(최소화됐거나 닫혔을 수 있어요).")?;
                Ok(Raw { w, h, bgra })
            }
        }
    }
    #[cfg(not(windows))]
    fn capture(&self, _t: Target) -> Result<Raw, String> {
        Err("이 운영체제에서는 지원하지 않아요.".into())
    }
}

struct OsShare;

fn save_root() -> Option<PathBuf> {
    let home = std::env::var_os("USERPROFILE").or_else(|| std::env::var_os("HOME"))?;
    Some(PathBuf::from(home).join("Downloads").join("LinkBridge"))
}

impl ShareBackend for OsShare {
    /// `다운로드/LinkBridge/<folder>/<name>`에 새 파일로만 쓴다(같은 이름이면 `이름 (2).확장자`). 폴더 조각은 이미 평탄화된 이름이고, 링크 폴더는 거절한다.
    fn save(&self, folder: &str, name: &str, data: &[u8]) -> Result<String, String> {
        let mut dir = save_root().ok_or("폴더를 찾지 못했어요.")?;
        for part in folder.split('/').filter(|p| !p.is_empty()) {
            if part == ".." || part.contains(['\\', ':']) || part.starts_with('.') {
                return Err("폴더 이름이 올바르지 않아요.".into());
            }
            dir.push(part);
        }
        std::fs::create_dir_all(&dir).map_err(|_| "폴더를 만들지 못했어요.".to_string())?;
        // 받는 폴더 자체가 바로 가기(정션)면 아래 검사가 같은 곳을 가리켜 통과하므로 먼저 거절한다.
        if save_root()
            .and_then(|r| std::fs::symlink_metadata(r).ok())
            .is_none_or(|m| m.file_type().is_symlink())
        {
            return Err("폴더를 쓸 수 없어요.".into());
        }
        let real = std::fs::canonicalize(&dir).map_err(|_| "폴더를 열 수 없어요.".to_string())?;
        let base = std::fs::canonicalize(save_root().ok_or("폴더를 찾지 못했어요.")?)
            .map_err(|_| "폴더를 열 수 없어요.".to_string())?;
        if !real.starts_with(&base) {
            return Err("폴더를 쓸 수 없어요.".into());
        }
        if name.contains(['/', '\\']) || name.starts_with('.') || name.is_empty() {
            return Err("파일 이름이 올바르지 않아요.".into());
        }
        let (stem, ext) = match name.rfind('.') {
            Some(i) if i > 0 => (&name[..i], &name[i..]),
            _ => (name, ""),
        };
        for n in 1..=99 {
            let nm = if n == 1 {
                name.to_string()
            } else {
                format!("{stem} ({n}){ext}")
            };
            let p = real.join(&nm);
            match std::fs::OpenOptions::new()
                .write(true)
                .create_new(true)
                .open(&p)
            {
                Ok(mut f) => {
                    use std::io::Write;
                    f.write_all(data)
                        .map_err(|_| "파일을 쓰지 못했어요.".to_string())?;
                    return Ok(p.to_string_lossy().to_string());
                }
                Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => continue,
                Err(_) => return Err("파일을 저장하지 못했어요.".into()),
            }
        }
        Err("같은 이름의 파일이 너무 많아요.".into())
    }

    fn lan_ip(&self) -> Option<IpAddr> {
        lb_net::netsel::pick_lan_ip(&lb_net::netsel::list_ifaces(), None)
    }
}

pub fn new_services(handle: AppHandle, s: &crate::Settings) -> BatchC {
    let blobs = Arc::new(BlobStore::new());
    let sink = || Arc::new(crate::screen::EngineSink(handle.clone()));
    let roots: Vec<PathBuf> = s.find_roots.iter().map(PathBuf::from).collect();
    let excl: Vec<PathBuf> = s.find_excludes.iter().map(PathBuf::from).collect();
    let find = FindService::new(
        Arc::new(OsFind),
        sink(),
        blobs.clone(),
        s.find_enabled,
        roots,
        excl,
    );
    let snap = SnapService::new(Arc::new(OsSnap), sink(), blobs, s.snap_enabled);
    let share = ShareService::new(Arc::new(OsShare), s.share_enabled);
    let (f2, sh2) = (find.clone(), share.clone());
    let _ = std::thread::Builder::new()
        .name("lb-batchc".into())
        .spawn(move || {
            let mut n = 0u32;
            loop {
                std::thread::sleep(std::time::Duration::from_secs(1));
                sh2.tick();
                n += 1;
                if n.is_multiple_of(15) {
                    f2.tick();
                }
            }
        });
    BatchC { find, snap, share }
}

pub fn handlers(b: &BatchC) -> Vec<Arc<dyn FrameHandler>> {
    vec![
        Arc::new(FindHandler(b.find.clone())),
        Arc::new(SnapHandler(b.snap.clone())),
    ]
}

fn rebuild_async(f: Arc<FindService>) {
    let _ = std::thread::Builder::new()
        .name("lb-find-index".into())
        .spawn(move || {
            f.rebuild();
        });
}

fn persist_find(app: &PairApp) {
    let roots: Vec<String> = app
        .batchc
        .find
        .roots()
        .iter()
        .map(|p| p.to_string_lossy().to_string())
        .collect();
    let ex: Vec<String> = app
        .batchc
        .find
        .excludes()
        .iter()
        .map(|p| p.to_string_lossy().to_string())
        .collect();
    app.link.update_settings(|s| {
        s.find_roots = roots;
        s.find_excludes = ex;
    });
}

#[tauri::command]
pub fn find_state(app: tauri::State<PairApp>) -> FindView {
    app.batchc.find.view()
}

#[tauri::command]
pub fn find_set_enabled(app: tauri::State<PairApp>, enabled: bool) -> Result<(), String> {
    if enabled && app.batchc.find.roots().is_empty() {
        return Err("먼저 찾을 폴더를 하나 이상 골라 주세요.".into());
    }
    app.batchc.find.set_enabled(enabled);
    app.link.update_settings(|s| s.find_enabled = enabled);
    if enabled {
        rebuild_async(app.batchc.find.clone());
    }
    Ok(())
}

#[tauri::command]
pub fn find_add_root(app: tauri::State<PairApp>, path: String) -> Result<(), String> {
    app.batchc.find.add_root(&path)?;
    persist_find(&app);
    if app.batchc.find.enabled() {
        rebuild_async(app.batchc.find.clone());
    }
    Ok(())
}

#[tauri::command]
pub fn find_remove_root(app: tauri::State<PairApp>, path: String) {
    app.batchc.find.remove_root(&path);
    persist_find(&app);
    if app.batchc.find.roots().is_empty() {
        app.batchc.find.set_enabled(false);
        app.link.update_settings(|s| s.find_enabled = false);
    } else if app.batchc.find.enabled() {
        rebuild_async(app.batchc.find.clone());
    }
}

#[tauri::command]
pub fn find_add_exclude(app: tauri::State<PairApp>, path: String) -> Result<(), String> {
    app.batchc.find.add_exclude(&path)?;
    persist_find(&app);
    if app.batchc.find.enabled() {
        rebuild_async(app.batchc.find.clone());
    }
    Ok(())
}

#[tauri::command]
pub fn find_remove_exclude(app: tauri::State<PairApp>, path: String) {
    app.batchc.find.remove_exclude(&path);
    persist_find(&app);
    if app.batchc.find.enabled() {
        rebuild_async(app.batchc.find.clone());
    }
}

#[tauri::command]
pub fn find_rebuild(app: tauri::State<PairApp>) {
    rebuild_async(app.batchc.find.clone());
}

#[tauri::command]
pub fn snap_state(app: tauri::State<PairApp>) -> SnapView {
    app.batchc.snap.view()
}

#[tauri::command]
pub fn snap_set_enabled(app: tauri::State<PairApp>, enabled: bool) {
    app.batchc.snap.set_enabled(enabled);
    app.link.update_settings(|s| s.snap_enabled = enabled);
}

#[tauri::command]
pub fn share_state(app: tauri::State<PairApp>) -> ShareView {
    app.batchc.share.view()
}

#[tauri::command]
pub fn share_set_enabled(app: tauri::State<PairApp>, enabled: bool) {
    app.batchc.share.set_enabled(enabled);
    app.link.update_settings(|s| s.share_enabled = enabled);
}

#[tauri::command]
pub fn share_start_mailbox(
    app: tauri::State<PairApp>,
    expected: Vec<String>,
) -> Result<RoomInfo, String> {
    app.batchc.share.start_mailbox(&expected)
}

#[tauri::command]
pub fn share_start_board(
    app: tauri::State<PairApp>,
    anonymous: bool,
    moderate: bool,
) -> Result<RoomInfo, String> {
    app.batchc.share.start_board(anonymous, moderate)
}

#[tauri::command]
pub fn share_approve_upload(app: tauri::State<PairApp>, id: u32) -> Result<String, String> {
    app.batchc.share.approve_upload(id)
}

#[tauri::command]
pub fn share_reject_upload(app: tauri::State<PairApp>, id: u32) -> bool {
    app.batchc.share.reject_upload(id)
}

#[tauri::command]
pub fn share_close_mailbox(app: tauri::State<PairApp>) {
    app.batchc.share.close_mailbox();
}

#[tauri::command]
pub fn share_approve_card(app: tauri::State<PairApp>, id: u32, ok: bool) -> bool {
    app.batchc.share.approve_card(id, ok)
}

#[tauri::command]
pub fn share_close_board(app: tauri::State<PairApp>) {
    app.batchc.share.close_board();
}

#[tauri::command]
pub fn share_extend_board(app: tauri::State<PairApp>) -> bool {
    app.batchc.share.extend_board()
}

#[tauri::command]
pub fn share_save_result(app: tauri::State<PairApp>) -> Result<String, String> {
    let secs = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    app.batchc.share.save_board_result(&secs.to_string())
}
