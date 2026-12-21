//! 폰에서 그린 칸대로 노트북 창을 나누는 기능의 Windows 연결부. 로직은 `lb-net::layout`, 창 조작은 `lb-os`.
//! Windows가 아니면 `supported()`가 거짓이라 기능이 광고되지 않고(폰이 "지원 안 함"으로 보인다) 모든 요청은 `unsupported`로 답한다.
use lb_net::layout::{
    LayoutBackend, LayoutHandler, LayoutService, MonEntry, PxRect, Saved, WinEntry,
};
use lb_net::link::FrameHandler;
use lb_net::screen_source::ScreenSourceService;
use std::sync::Arc;
use tauri::AppHandle;

use crate::screen::EngineSink;

struct OsLayout;

fn px(r: lb_os::Rect) -> PxRect {
    PxRect {
        left: r.left,
        top: r.top,
        right: r.right,
        bottom: r.bottom,
    }
}

fn os_rect(r: PxRect) -> lb_os::Rect {
    lb_os::Rect {
        left: r.left,
        top: r.top,
        right: r.right,
        bottom: r.bottom,
    }
}

impl LayoutBackend for OsLayout {
    fn supported(&self) -> bool {
        lb_os::SUPPORTED
    }
    fn monitors(&self) -> Vec<MonEntry> {
        lb_os::monitors()
            .into_iter()
            .map(|m| MonEntry {
                work: px(m.work),
                primary: m.primary,
            })
            .collect()
    }
    fn windows(&self) -> Vec<WinEntry> {
        lb_os::list_windows()
            .into_iter()
            .map(|w| WinEntry {
                id: w.id,
                title: w.title,
                exe: w.exe,
                minimized: w.minimized,
                rect: Some(px(w.rect)),
                elevated: w.elevated_known.then_some(w.elevated),
            })
            .collect()
    }
    fn save(&self, id: u64) -> Option<Saved> {
        lb_os::get_placement(id).map(|p| Saved(p.to_vec()))
    }
    fn place(&self, id: u64, r: PxRect) -> bool {
        lb_os::place_window(id, os_rect(r))
    }
    fn minimize(&self, id: u64) -> bool {
        lb_os::minimize_window(id)
    }
    fn focus(&self, id: u64) -> bool {
        lb_os::focus_window(id)
    }
    fn close(&self, id: u64) -> bool {
        lb_os::close_window(id)
    }
    fn screen(&self) -> Option<PxRect> {
        // 폰 화면 보기·마우스가 쓰는 모니터(커서가 있는 모니터)의 전체 영역. 창 위치를 폰이 같은 좌표로 바꾸는 기준이다.
        lb_os::probe().map(|p| px(p.screen))
    }
    fn restore(&self, id: u64, s: &Saved) -> bool {
        lb_os::Placement::from_slice(&s.0).is_some_and(|p| lb_os::set_placement(id, &p))
    }
}

/// 화면 나누기 처리기. 허용 여부는 "폰이 화면 보기·조작 허용" 스위치를 그대로 따른다.
pub fn handler(handle: AppHandle, screen: &Arc<ScreenSourceService>) -> Arc<dyn FrameHandler> {
    let sc = screen.clone();
    let svc = LayoutService::new(
        Arc::new(OsLayout),
        Arc::new(EngineSink(handle)),
        Arc::new(move || sc.view().enabled),
    );
    Arc::new(LayoutHandler(svc))
}
