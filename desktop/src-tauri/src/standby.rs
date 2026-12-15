//! 필요할 때만 켜기: "대기 모드(배터리 아끼기)" 설정과 상태. 로직은 `lb-net::standby`, 여기는 설정·엔진 연결만.
//! 스위치 `standby_enabled`는 기본 꺼짐이다(끄면 평소처럼 계속 찾고 연결한다).
use lb_core::frame::MsgType;
use lb_core::message::Message;
use lb_net::standby::{Mode, StandbyHost, StandbyService};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tauri::{AppHandle, Manager};

use crate::PairApp;

struct Host {
    handle: AppHandle,
    /// MAC 조회는 프로그램을 실행하므로 5분 동안 기억한다.
    mac: Mutex<Option<(Instant, Option<[u8; 6]>)>>,
}

impl StandbyHost for Host {
    fn send(&self, device_id: &str, t: MsgType, m: Message) -> bool {
        self.handle
            .try_state::<PairApp>()
            .and_then(|p| p.link.engine())
            .is_some_and(|e| e.send(device_id, t, m).is_ok())
    }
    fn phone_connected(&self) -> bool {
        self.handle
            .try_state::<PairApp>()
            .and_then(|p| p.link.engine())
            .is_some_and(|e| {
                e.status()
                    .peers
                    .iter()
                    .any(|p| p.state == lb_net::link::LinkState::Connected)
            })
    }
    fn mac(&self) -> Option<[u8; 6]> {
        let mut g = self.mac.lock().ok()?;
        if let Some((t, m)) = *g {
            if t.elapsed() < Duration::from_secs(300) {
                return m;
            }
        }
        let m = lb_net::standby::local_mac(lb_net::pair::detect_local_ip());
        *g = Some((Instant::now(), m));
        m
    }
}

pub fn new_service(handle: AppHandle, enabled: bool) -> Arc<StandbyService> {
    StandbyService::new(
        enabled,
        Arc::new(Host {
            handle,
            mac: Mutex::new(None),
        }),
    )
}

#[derive(serde::Serialize)]
pub struct StandbyView {
    pub enabled: bool,
    pub mode: &'static str,
    pub label: &'static str,
    /// 폰에 알려 줄 MAC(없으면 깨우기 시도가 불가능하다고 화면에 알린다).
    pub mac: Option<String>,
}

#[tauri::command]
pub async fn standby_state(app: tauri::State<'_, PairApp>) -> Result<StandbyView, String> {
    let mode: Mode = app.standby.mode();
    let mac = tauri::async_runtime::spawn_blocking(|| {
        lb_net::standby::local_mac(lb_net::pair::detect_local_ip())
    })
    .await
    .map_err(|e| e.to_string())?;
    Ok(StandbyView {
        enabled: app.standby.enabled(),
        mode: mode.as_str(),
        label: mode.label(),
        mac: mac.map(|m| lb_net::standby::format_mac(&m)),
    })
}

#[tauri::command]
pub async fn standby_set_enabled(
    app: tauri::State<'_, PairApp>,
    enabled: bool,
) -> Result<(), String> {
    app.standby.set_enabled(enabled);
    app.link.update_settings(|s| s.standby_enabled = enabled);
    if let Some(e) = app.link.engine() {
        e.set_standby(enabled);
    }
    Ok(())
}
