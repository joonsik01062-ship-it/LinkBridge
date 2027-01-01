//! 폰 알림을 노트북 화면 오른쪽 아래에 작은 알림 창(토스트)으로 띄운다. 로직은 `lb-net::notify_mirror`, 여기는 창과 설정만.
//! 창은 마우스를 통과시키고(일에 방해되지 않게) 7초 뒤 저절로 닫힌다. 여러 개가 오면 위로 쌓는다.
use lb_net::notify_mirror::{Incoming, NotifyEvents, NotifyService};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tauri::{AppHandle, Manager, PhysicalPosition, WebviewUrl, WebviewWindowBuilder};

use crate::PairApp;

const W: i32 = 360;
const H: i32 = 96;
const GAP: i32 = 10;
const MAX_ON_SCREEN: usize = 4;

pub struct Toasts {
    handle: AppHandle,
    live: Mutex<Vec<String>>,
    next: AtomicU64,
}

fn enc(s: &str) -> String {
    let mut o = String::new();
    for b in s.bytes() {
        if b.is_ascii_alphanumeric() || b"-_.~".contains(&b) {
            o.push(b as char);
        } else {
            o.push_str(&format!("%{b:02X}"));
        }
    }
    o
}

impl Toasts {
    /// 새 알림 창이 생길 자리(맨 아래 칸, 논리 좌표).
    fn newest_spot(&self) -> Option<(f64, f64)> {
        let m = self.handle.primary_monitor().ok()??;
        let (pos, size, scale) = (m.position(), m.size(), m.scale_factor());
        let x = (pos.x as f64 + size.width as f64) / scale - (W + GAP) as f64;
        let y = (pos.y as f64 + size.height as f64) / scale - (H + GAP) as f64 - 48.0;
        Some((x, y))
    }

    fn place(&self) {
        let Ok(live) = self.live.lock() else { return };
        let Ok(Some(m)) = self.handle.primary_monitor() else {
            return;
        };
        let pos = m.position();
        let size = m.size();
        let scale = m.scale_factor();
        let (w, h, gap) = (
            (W as f64 * scale) as i32,
            (H as f64 * scale) as i32,
            (GAP as f64 * scale) as i32,
        );
        for (i, label) in live.iter().rev().enumerate() {
            if let Some(win) = self.handle.get_webview_window(label) {
                let x = pos.x + size.width as i32 - w - gap;
                // 작업 표시줄에 가리지 않게 아래에서 조금 띄운다.
                let y =
                    pos.y + size.height as i32 - (h + gap) * (i as i32 + 1) - (48.0 * scale) as i32;
                let _ = win.set_position(PhysicalPosition::new(x, y));
            }
        }
    }
}

impl NotifyEvents for Toasts {
    fn show(&self, n: Incoming) {
        let _ = self.try_show(n);
    }
}

impl Toasts {
    /// 토스트 창을 띄운다. 창을 만들었으면 `true`, 못 만들었으면 `false`(한 번만 알리는 안내가 실패를 알아채게).
    pub fn try_show(&self, n: Incoming) -> bool {
        let id = self.next.fetch_add(1, Ordering::Relaxed);
        let label = format!("toast-{id}");
        let title = if n.app_only {
            format!("{} 알림", n.app_name)
        } else {
            n.title.clone()
        };
        let url = format!(
            "toast.html?app={}&title={}&text={}",
            enc(&n.app_name),
            enc(&title),
            enc(&n.text)
        );
        if let Ok(mut live) = self.live.lock() {
            if live.len() >= MAX_ON_SCREEN {
                let old = live.remove(0);
                if let Some(w) = self.handle.get_webview_window(&old) {
                    let _ = w.close();
                }
            }
            live.push(label.clone());
        }
        // 처음부터 제자리에, 어두운 바탕으로 만든다: 안 그러면 흰 창이 먼저 보였다가 오른쪽 아래로 옮겨 간다.
        let mut builder =
            WebviewWindowBuilder::new(&self.handle, &label, WebviewUrl::App(url.into()));
        if let Some((x, y)) = self.newest_spot() {
            builder = builder.position(x, y);
        }
        let built = builder
            .background_color(tauri::window::Color(32, 33, 36, 255))
            .inner_size(W as f64, H as f64)
            .decorations(false)
            .always_on_top(true)
            .skip_taskbar(true)
            .focused(false)
            .resizable(false)
            .shadow(true)
            .build();
        match built {
            Ok(w) => {
                let _ = w.set_ignore_cursor_events(true);
                self.place();
                let handle = self.handle.clone();
                std::thread::spawn(move || {
                    std::thread::sleep(Duration::from_secs(7));
                    if let Some(w) = handle.get_webview_window(&label) {
                        let _ = w.close();
                    }
                    if let Some(p) = handle.try_state::<PairApp>() {
                        if let Ok(mut live) = p.toasts.live.lock() {
                            live.retain(|l| *l != label);
                        }
                        p.toasts.place();
                    }
                });
                true
            }
            Err(_) => {
                if let Ok(mut live) = self.live.lock() {
                    live.retain(|l| *l != label);
                }
                false
            }
        }
    }
}

pub fn new(handle: AppHandle, enabled: bool) -> (Arc<NotifyService>, Arc<Toasts>) {
    let toasts = Arc::new(Toasts {
        handle,
        live: Mutex::new(Vec::new()),
        next: AtomicU64::new(1),
    });
    (NotifyService::new(enabled, toasts.clone()), toasts)
}

#[derive(serde::Serialize)]
pub struct NotifyView {
    pub enabled: bool,
    pub shown: u64,
}

#[tauri::command]
pub async fn notify_state(app: tauri::State<'_, PairApp>) -> Result<NotifyView, String> {
    Ok(NotifyView {
        enabled: app.notify.enabled(),
        shown: app.notify.shown(),
    })
}

#[tauri::command]
pub async fn notify_set_enabled(
    app: tauri::State<'_, PairApp>,
    enabled: bool,
) -> Result<(), String> {
    app.notify.set_enabled(enabled);
    app.link.update_settings(|s| s.notify_enabled = enabled);
    Ok(())
}

/// 폰으로 닫기·답장을 보내는 길: 직접 연결이 있으면 직접, 아니면 인터넷 중계.
pub struct NotifySinkImpl(pub AppHandle);

impl lb_net::notify_mirror::NotifySink for NotifySinkImpl {
    fn send(&self, device_id: &str, t: lb_core::frame::MsgType, body: serde_json::Value) -> bool {
        let Some(p) = self.0.try_state::<PairApp>() else {
            return false;
        };
        let msg = lb_core::message::Message::Other(t, body);
        if let Some(e) = p.link.engine().filter(|e| e.is_connected(device_id)) {
            if e.send(device_id, t, msg.clone()).is_ok() {
                return true;
            }
        }
        p.relay()
            .is_some_and(|r| r.send_frame(device_id, t, &msg).is_ok())
    }
}

#[derive(serde::Serialize)]
pub struct ItemView {
    device_id: String,
    notif_id: String,
    app_name: String,
    title: String,
    text: String,
    can_reply: bool,
}

#[derive(serde::Serialize)]
pub struct ItemsView {
    items: Vec<ItemView>,
    last_reply: Option<String>,
}

#[tauri::command]
pub fn notify_items(app: tauri::State<PairApp>) -> ItemsView {
    ItemsView {
        items: app
            .notify
            .items()
            .into_iter()
            .map(|i| ItemView {
                device_id: i.device_id,
                notif_id: i.notif_id,
                app_name: i.app_name,
                title: i.title,
                text: i.text,
                can_reply: i.can_reply,
            })
            .collect(),
        last_reply: app.notify.last_reply(),
    }
}

#[tauri::command]
pub fn notify_dismiss(app: tauri::State<PairApp>, device_id: String, notif_id: String) {
    app.notify.dismiss(&device_id, &notif_id);
}

#[tauri::command]
pub fn notify_reply(
    app: tauri::State<PairApp>,
    device_id: String,
    notif_id: String,
    text: String,
) -> Result<(), String> {
    app.notify.reply(&device_id, &notif_id, &text)
}
