//! 말로 조작의 노트북 쪽 연결부: 허용 스위치(처음엔 꺼짐)와 서비스 만들기. 로직은 `lb-net::voice`, 윈도 일은 `lb-os::voice_os`.
use lb_net::link::FrameHandler;
use lb_net::tab_bridge::TabBridge;
use lb_net::voice::{VoiceHandler, VoiceService};
use lb_net::voice_real::RealOs;
use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::Arc;
use tauri::{AppHandle, Manager};

use crate::PairApp;

pub fn new_service(
    handle: AppHandle,
    enabled: bool,
    bridge: Option<TabBridge>,
) -> Arc<VoiceService> {
    let h = handle.clone();
    // 연결이 끊기면(짝 해제 포함) 하던 것과 10초 뒤 끄기를 멈춘다. 몇 분 뒤 예약은 그대로 둔다.
    let linked = move |id: &str| {
        h.try_state::<PairApp>()
            .and_then(|p| p.link.engine())
            .is_some_and(|e| e.is_connected(id))
    };
    let svc = VoiceService::new(
        Arc::new(RealOs::new(bridge)),
        Arc::new(crate::screen::EngineSink(handle.clone())),
        enabled,
        Box::new(linked),
    );
    let note_h = handle.clone();
    svc.on_note(Box::new(move |on| {
        if on {
            show_note(&note_h);
        } else {
            hide_note(&note_h);
        }
    }));
    svc.on_timer(Box::new(move |on| {
        if on {
            show_timer(&handle);
        } else {
            hide_timer(&handle);
        }
    }));
    svc
}

/// 지금 떠 있는 예약 알림 창의 번호(0 = 없음). 닫히는 중인 창과 이름이 겹치지 않게 번호를 붙인다.
static TIMER_WINDOW: AtomicU32 = AtomicU32::new(0);

fn hide_timer(h: &AppHandle) {
    let n = TIMER_WINDOW.swap(0, Ordering::SeqCst);
    if let Some(w) = h.get_webview_window(&format!("voice-timer-{n}")) {
        let _ = w.close();
    }
}

/// 화면 오른쪽 위에 작은 알림 창(항상 위, 글 쓰던 자리를 뺏지 않는다)을 띄운다. 떠 있으면 그대로 둔다(1초마다 스스로 새로 읽는다).
fn show_timer(h: &AppHandle) {
    static NEXT: AtomicU32 = AtomicU32::new(1);
    let now = TIMER_WINDOW.load(Ordering::SeqCst);
    if now != 0
        && h.get_webview_window(&format!("voice-timer-{now}"))
            .is_some()
    {
        return;
    }
    let n = NEXT.fetch_add(1, Ordering::SeqCst);
    TIMER_WINDOW.store(n, Ordering::SeqCst);
    let (w, t) = (360.0, 130.0);
    let mut b = tauri::WebviewWindowBuilder::new(
        h,
        format!("voice-timer-{n}"),
        tauri::WebviewUrl::App("timer.html".into()),
    )
    .title("말로 건 예약")
    .inner_size(w, t)
    .decorations(false)
    .always_on_top(true)
    .skip_taskbar(true)
    .focused(false)
    .resizable(false);
    if let Ok(Some(m)) = h.primary_monitor() {
        let size = m.size().to_logical::<f64>(m.scale_factor());
        b = b.position((size.width - w - 16.0).max(0.0), 16.0);
    }
    let made = b.build();
    // 만드는 사이에 예약이 없어졌으면 바로 닫는다.
    if let Ok(w) = made {
        if TIMER_WINDOW.load(Ordering::SeqCst) != n {
            let _ = w.close();
        }
    }
}

/// 지금 떠 있는 답 창의 번호(0 = 없음).
static NOTE_WINDOW: AtomicU32 = AtomicU32::new(0);

fn hide_note(h: &AppHandle) {
    let n = NOTE_WINDOW.swap(0, Ordering::SeqCst);
    if let Some(w) = h.get_webview_window(&format!("voice-note-{n}")) {
        let _ = w.close();
    }
}

/// 주 화면 오른쪽 아래(작업 표시줄 위) 구석의 작은 답 창. 떠 있으면 그대로 둔다(스스로 새 글을 읽어 바꿔 쓴다).
/// 초점을 받지 않아 글을 넣던 창이 그대로이고, 마우스 포인터는 건드리지 않으며, 화면 글자 읽기에는 찍히지 않는다.
fn show_note(h: &AppHandle) {
    static NEXT: AtomicU32 = AtomicU32::new(1);
    let now = NOTE_WINDOW.load(Ordering::SeqCst);
    if now != 0 && h.get_webview_window(&format!("voice-note-{now}")).is_some() {
        return;
    }
    let n = NEXT.fetch_add(1, Ordering::SeqCst);
    NOTE_WINDOW.store(n, Ordering::SeqCst);
    // 들은 말·답·일마다의 결과가 다 보이게(넘치면 창 안에서 내려 본다).
    let (w, t) = (380.0, 280.0);
    let mut b = tauri::WebviewWindowBuilder::new(
        h,
        format!("voice-note-{n}"),
        tauri::WebviewUrl::App("note.html".into()),
    )
    .title("LinkBridge 답")
    .inner_size(w, t)
    .decorations(false)
    .always_on_top(true)
    .skip_taskbar(true)
    .focused(false)
    .focusable(false)
    .content_protected(true)
    .resizable(false);
    if let Ok(Some(m)) = h.primary_monitor() {
        let area = m.work_area();
        let s = m.scale_factor();
        let right = (f64::from(area.position.x) + f64::from(area.size.width)) / s;
        let bottom = (f64::from(area.position.y) + f64::from(area.size.height)) / s;
        b = b.position((right - w - 8.0).max(0.0), (bottom - t - 8.0).max(0.0));
    }
    if let Ok(win) = b.build() {
        // 만드는 사이에 치우라는 말이 왔으면 바로 닫는다.
        if NOTE_WINDOW.load(Ordering::SeqCst) != n {
            let _ = win.close();
        }
    }
}

/// 답 창에 보일 글(없으면 `null`).
#[tauri::command]
pub fn voice_note(app: tauri::State<PairApp>) -> Option<String> {
    app.voice.note()
}

#[tauri::command]
pub fn voice_note_close(app: tauri::State<PairApp>) {
    app.voice.close_note();
}

/// "이 파일 폰으로 보내": [파일 고르기]와 같은 길(폰이 [받기]를 눌러야 시작).
pub fn send_files_with(s: &VoiceService, big: Arc<lb_net::bigxfer::BigService>) {
    s.on_send_file(Box::new(move |device, path| {
        big.check_file(path)?;
        let (big, device, path) = (big.clone(), device.to_string(), path.to_path_buf());
        std::thread::Builder::new()
            .name("lb-push".into())
            .spawn(move || {
                if let Err(e) = big.offer_file(&device, &path) {
                    big.say(&e);
                }
            })
            .map(|_| ())
            .map_err(|_| "보내지 못했어요.".to_string())
    }));
}

pub fn handler(s: &Arc<VoiceService>) -> Arc<dyn FrameHandler> {
    Arc::new(VoiceHandler(s.clone()))
}

#[derive(serde::Serialize)]
pub struct VoiceView {
    enabled: bool,
    supported: bool,
}

#[tauri::command]
pub fn voice_state(app: tauri::State<PairApp>) -> VoiceView {
    VoiceView {
        enabled: app.voice.enabled(),
        supported: app.voice.supported(),
    }
}

/// 끄면 하던 것과 예약된 끄기도 멈춘다.
#[tauri::command]
pub fn voice_set_enabled(app: tauri::State<PairApp>, enabled: bool) {
    app.voice.set_enabled(enabled);
    app.link.update_settings(|s| s.voice_enabled = enabled);
}

#[derive(serde::Serialize)]
pub struct TimerInfo {
    text: &'static str,
    left_s: u64,
}

/// 걸어 둔 예약(없으면 `null`).
#[tauri::command]
pub fn voice_timer(app: tauri::State<PairApp>) -> Option<TimerInfo> {
    let t = app.voice.timer()?;
    Some(TimerInfo {
        text: t.text,
        left_s: t.left_s,
    })
}

#[tauri::command]
pub fn voice_timer_cancel(app: tauri::State<PairApp>) -> bool {
    app.voice.cancel_timer()
}

/// 알림 창만 치운다. 예약은 그대로 가고 1분 남았을 때 다시 뜬다.
#[tauri::command]
pub fn voice_timer_hide(handle: AppHandle) {
    hide_timer(&handle);
}
