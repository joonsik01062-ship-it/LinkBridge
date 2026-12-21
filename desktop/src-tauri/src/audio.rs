//! 소리 넘겨받기(노트북 소리 -> 폰)의 앱 쪽 연결부. 로직은 `lb-net::audio_cast`, 소리 읽기는 `lb-os`(Windows만).
//! 허용 스위치 `audio_enabled`는 기본 꺼짐이다. 노트북 스피커 소리는 그대로 나온다(읽기만 하고 음소거하지 않는다).
use lb_core::frame::MsgType;
use lb_core::message::Message;
use lb_net::audio_cast::{
    AudioBackend, AudioCastHandler, AudioCastService, AudioSink, AudioView, Capture, LoopFormat,
    OnEnd, OnSamples, SendResult,
};
use lb_net::link::FrameHandler;
use std::sync::Arc;
use tauri::{AppHandle, Manager};

use crate::PairApp;

struct OsAudio;

struct OsCapture(#[allow(dead_code)] lb_os::Loopback);
impl Capture for OsCapture {}

impl AudioBackend for OsAudio {
    fn supported(&self) -> bool {
        lb_os::AUDIO_SUPPORTED
    }
    fn start(&self, mut on: OnSamples, end: OnEnd) -> Result<Box<dyn Capture>, String> {
        let l = lb_os::start_loopback(
            Box::new(move |f: lb_os::LoopFormat, s: &[f32]| {
                on(
                    LoopFormat {
                        rate: f.rate,
                        channels: f.channels,
                    },
                    s,
                )
            }),
            end,
        )?;
        Ok(Box::new(OsCapture(l)))
    }
}

/// 폰으로 가는 길: 직접 연결 엔진(인터넷 중계로는 보내지 않는다).
struct EngineAudioSink(AppHandle);

impl EngineAudioSink {
    fn engine(&self) -> Option<Arc<lb_net::link::LinkEngine>> {
        self.0.try_state::<PairApp>().and_then(|p| p.link.engine())
    }
}

impl AudioSink for EngineAudioSink {
    fn send_ctl(&self, device_id: &str, t: MsgType, m: Message) -> bool {
        self.engine()
            .is_some_and(|e| e.send(device_id, t, m).is_ok())
    }
    fn send_audio(&self, device_id: &str, body: Vec<u8>) -> SendResult {
        let Some(e) = self.engine() else {
            return SendResult::Gone;
        };
        if !e.is_connected(device_id) {
            return SendResult::Gone;
        }
        if !lb_net::audio_cast::backlog_allows(e.audio_backlog()) {
            return SendResult::Dropped;
        }
        match e.send_data(device_id, MsgType::AudioData, body) {
            Ok(()) => SendResult::Sent,
            Err(_) => SendResult::Gone,
        }
    }
    fn set_fast(&self, on: bool) {
        if let Some(e) = self.engine() {
            e.set_audio_fast(on);
        }
    }
    fn connected(&self, device_id: &str) -> bool {
        self.engine().is_some_and(|e| e.is_connected(device_id))
    }
}

pub fn new_service(handle: AppHandle, enabled: bool) -> Arc<AudioCastService> {
    AudioCastService::new(
        Arc::new(OsAudio),
        Arc::new(EngineAudioSink(handle)),
        enabled,
    )
}

pub fn handler(svc: &Arc<AudioCastService>) -> Arc<dyn FrameHandler> {
    Arc::new(AudioCastHandler(svc.clone()))
}

#[tauri::command]
pub fn audio_state(app: tauri::State<PairApp>) -> AudioView {
    app.audio.view()
}

#[tauri::command]
pub fn audio_set_enabled(app: tauri::State<PairApp>, enabled: bool) {
    app.audio.set_enabled(enabled);
    app.link.update_settings(|s| s.audio_enabled = enabled);
}

/// 지금 보내는 소리를 멈춘다(허용 스위치는 그대로).
#[tauri::command]
pub fn audio_stop(app: tauri::State<PairApp>) {
    app.audio.stop_current("user", true);
}
