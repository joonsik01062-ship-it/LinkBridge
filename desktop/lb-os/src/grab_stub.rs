//! Windows 가 아닌 곳의 자리표시: 가로채기는 지원하지 않는다(맥 CGEventTap 는 별도 단계, docs/CROSSPLATFORM-CHECKLIST.md).
use crate::grab_core::{EndReason, GrabConfig, GrabEvent};
use crate::grab_types::GrabError;
use std::sync::mpsc::SyncSender;
use std::sync::OnceLock;
use std::time::Instant;

pub fn now_ms() -> u64 {
    static BASE: OnceLock<Instant> = OnceLock::new();
    BASE.get_or_init(Instant::now).elapsed().as_millis() as u64 + 1
}

/// 만들 수 없는 손잡이(Windows 가 아니면 `grab_start` 는 항상 실패한다).
pub struct GrabHandle(());

#[derive(Clone)]
pub struct Renewer(());

impl Renewer {
    pub fn renew(&self) -> bool {
        false
    }
    pub fn reason(&self) -> EndReason {
        EndReason::Released
    }
}

impl GrabHandle {
    pub fn renewer(&self) -> Renewer {
        Renewer(())
    }
    pub fn renew_lease(&self) -> bool {
        false
    }
    pub fn release(&self) {}
    pub fn reason(&self) -> EndReason {
        EndReason::Released
    }
    pub fn is_active(&self) -> bool {
        false
    }
}

pub fn grab_start(
    _cfg: GrabConfig,
    _anchor: (i32, i32),
    _tx: SyncSender<GrabEvent>,
) -> Result<GrabHandle, GrabError> {
    Err(GrabError::Unsupported)
}

pub fn foreground_elevation() -> Option<bool> {
    Some(false)
}
pub fn foreground_is_elevated() -> bool {
    false
}
pub fn game_or_presentation_mode() -> bool {
    false
}
pub fn warp_cursor(_x: i32, _y: i32) -> bool {
    false
}
pub fn cursor_pos() -> Option<(i32, i32)> {
    None
}
