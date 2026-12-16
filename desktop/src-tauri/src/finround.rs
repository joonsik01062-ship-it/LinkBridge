//! 완성 라운드(제작팀 R)의 노트북 앱 쪽 연결부: 큰 파일 전송·폰으로 보내기, (이후 항목) 금고 관리·동작 묶음·잊은 파일 소환.
//! 로직은 모두 `lb-net`(`bigxfer` 등)에 있고 여기는 서비스 생성·설정·화면 명령·OS 일만 한다.
//! 상태는 기존 `PairApp`을 건드리지 않으려고 별도 `FinApp`으로 `app.manage`한다.
use lb_net::bigxfer::{BigBackend, BigHandler, BigService, BigView};
use lb_net::link::{FrameHandler, LinkState};
use lb_net::quick::QuickService;
use serde::Serialize;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use tauri::AppHandle;

use crate::PairApp;

pub struct FinApp {
    pub big: Arc<BigService>,
}

struct OsBig {
    quick: Arc<QuickService>,
}

fn save_dir() -> Option<PathBuf> {
    let home = std::env::var_os("USERPROFILE").or_else(|| std::env::var_os("HOME"))?;
    Some(PathBuf::from(home).join("Downloads").join("LinkBridge"))
}

impl BigBackend for OsBig {
    fn enabled(&self) -> bool {
        self.quick.enabled()
    }
    fn dest_dir(&self) -> Option<PathBuf> {
        let d = save_dir()?;
        std::fs::create_dir_all(&d).ok()?;
        Some(d)
    }
    fn free_bytes(&self, dir: &Path) -> Option<u64> {
        lb_os::fin::free_bytes(dir)
    }
}

pub fn new_fin(handle: AppHandle, quick: &Arc<QuickService>) -> FinApp {
    let big = BigService::new(
        Arc::new(OsBig {
            quick: quick.clone(),
        }),
        Arc::new(crate::screen::EngineSink(handle)),
    );
    FinApp { big }
}

/// 직접 연결 처리기 목록에 더할 것들(지문 승인 문 포함).
pub fn handlers(
    fin: &FinApp,
    tools_b: &Arc<lb_net::tools_b::ToolsService>,
    quick: &Arc<QuickService>,
) -> Vec<Arc<dyn FrameHandler>> {
    vec![crate::tools_b::gate_big(
        tools_b,
        Arc::new(BigHandler(fin.big.clone())),
        quick,
    )]
}

fn connected_phone(app: &PairApp) -> Option<String> {
    app.link
        .engine()?
        .status()
        .peers
        .into_iter()
        .find(|p| p.state == LinkState::Connected)
        .map(|p| p.device_id)
}

#[derive(Serialize)]
pub struct FinBigState {
    #[serde(flatten)]
    pub view: BigView,
    pub phone_connected: bool,
}

#[tauri::command]
pub fn fin_big_state(app: tauri::State<PairApp>, fin: tauri::State<FinApp>) -> FinBigState {
    FinBigState {
        view: fin.big.view(),
        phone_connected: connected_phone(&app).is_some(),
    }
}

/// 파일을 폰으로 보내자고 제안한다(폰이 수락해야 전송이 시작된다). 끌어다 놓기와 [파일 고르기]가 함께 쓴다.
/// 해시 계산이 오래 걸릴 수 있어 파일마다 따로 스레드에서 한다. 한 번에 최대 4개.
#[tauri::command]
pub fn fin_push_files(
    app: tauri::State<PairApp>,
    fin: tauri::State<FinApp>,
    paths: Vec<String>,
) -> Result<String, String> {
    let Some(dev) = connected_phone(&app) else {
        return Err("연결된 폰이 없어요. 먼저 폰과 연결해 주세요.".into());
    };
    if paths.is_empty() || paths.len() > 4 {
        return Err("한 번에 1~4개까지 보낼 수 있어요.".into());
    }
    for p in paths {
        let big = fin.big.clone();
        let dev = dev.clone();
        let _ = std::thread::Builder::new()
            .name("lb-push".into())
            .spawn(move || {
                if let Err(e) = big.offer_file(&dev, Path::new(&p)) {
                    big.say(&e);
                }
            });
    }
    Ok("폰에 물어보고 있어요. 폰에서 [받기]를 눌러야 시작돼요.".into())
}
