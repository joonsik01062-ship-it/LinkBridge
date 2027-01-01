//! 폰의 최근 사진·영상을 노트북에서 보고 가져오기(`MEDIA_REQ`/`MEDIA_RES`, 직접 연결 전용, 폰 features `media_browse`).
//! 노트북은 묻기만 하고, 파일은 폰이 큰 파일 보내기(`quick_big`)로 보내 "다운로드/LinkBridge"에 저장된다(파일 이름은 그쪽 규칙이 거른다).
//! 파일 이름·작은 그림은 저장·기록하지 않는다.

use crate::link::{FrameHandler, LinkEngine};
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc::{sync_channel, RecvTimeoutError, SyncSender};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

pub const FEATURE: &str = "media_browse";
pub const MAX_PAGE: u32 = 999;
pub const MAX_SEND: usize = 20;
const ASK: Duration = Duration::from_secs(15);
/// 큰 영상은 오래 걸린다. 그 사이 연결이 끊기면 바로 그만 기다린다.
const SEND: Duration = Duration::from_secs(30 * 60);

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

/// `i123`(사진) · `v45`(영상)만 받는다.
pub fn valid_id(id: &str) -> bool {
    let mut c = id.chars();
    matches!(c.next(), Some('i' | 'v'))
        && (2..=19).contains(&id.len())
        && c.all(|d| d.is_ascii_digit())
}

/// 화면에서 온 부탁을 폰에 보낼 꼴로. 값이 이상하면 `None`.
pub fn request(op: &str, page: u32, ids: &[String]) -> Option<Value> {
    match op {
        "list" if page <= MAX_PAGE => Some(json!({"op": "list", "page": page})),
        "thumb" if ids.len() == 1 && valid_id(&ids[0]) => {
            Some(json!({"op": "thumb", "id": ids[0]}))
        }
        "send" if (1..=MAX_SEND).contains(&ids.len()) && ids.iter().all(|i| valid_id(i)) => {
            Some(json!({"op": "send", "ids": ids}))
        }
        _ => None,
    }
}

/// 폰의 답 `status`를 사람 말로. `ok`면 `Ok`.
pub fn check(v: &Value) -> Result<(), String> {
    Err(match v.get("status").and_then(Value::as_str).unwrap_or("") {
        "ok" => return Ok(()),
        "off" => "폰에서 '노트북에서 내 사진 보기'가 꺼져 있어요. 폰 LinkBridge 설정에서 켜 주세요.",
        "permission" => "폰에서 사진 권한이 없어요. 폰 LinkBridge 설정에서 [사진 권한 허락하기]를 눌러 주세요.",
        "busy" => "폰이 다른 파일을 보내는 중이에요. 끝난 뒤에 다시 해 주세요.",
        _ => "폰에서 처리하지 못했어요. 다시 해 주세요.",
    }
    .to_string())
}

type Waiting = HashMap<String, (String, SyncSender<Value>)>;

#[derive(Default)]
pub struct MediaHub {
    waiting: Mutex<Waiting>,
    next: AtomicU64,
}

impl MediaHub {
    /// 지금 폰의 답을 받는다. 물었던 기기의 것만.
    pub fn answer(&self, device: &str, v: &Value) {
        let Some(req) = v.get("req").and_then(Value::as_str) else {
            return;
        };
        let mut w = lock(&self.waiting);
        if w.get(req).is_some_and(|(d, _)| d == device) {
            if let Some((_, tx)) = w.remove(req) {
                let _ = tx.try_send(v.clone());
            }
        }
    }

    /// 폰에 묻고 답을 기다린다(부르는 스레드가 막힌다).
    pub fn ask(&self, engine: &Arc<LinkEngine>, mut body: Value) -> Result<Value, String> {
        let device = engine
            .connected_with_feature(FEATURE)
            .into_iter()
            .next()
            .ok_or("연결된 폰이 없어요. 같은 Wi-Fi에서 폰 앱(최신)을 켜 주세요.")?;
        let req = format!("m{}", self.next.fetch_add(1, Ordering::Relaxed));
        let limit = if body["op"] == "send" { SEND } else { ASK };
        body["req"] = Value::String(req.clone());
        let (tx, rx) = sync_channel(1);
        lock(&self.waiting).insert(req.clone(), (device.clone(), tx));
        let sent = engine.send(
            &device,
            MsgType::MediaReq,
            Message::Other(MsgType::MediaReq, body),
        );
        let out = sent.and_then(|()| {
            let start = Instant::now();
            loop {
                match rx.recv_timeout(Duration::from_millis(500)) {
                    Ok(v) => return Ok(v),
                    Err(RecvTimeoutError::Timeout)
                        if start.elapsed() < limit
                            && engine.connected_with_feature(FEATURE).contains(&device) => {}
                    Err(_) => return Err("폰이 답이 없어요. 연결을 확인해 주세요.".to_string()),
                }
            }
        });
        lock(&self.waiting).remove(&req);
        out
    }
}

/// 폰의 답을 받는 처리기.
pub struct MediaHandler(pub Arc<MediaHub>);

impl FrameHandler for MediaHandler {
    fn on_frame(&self, device_id: &str, t: MsgType, _f: Flags, _rid: u64, m: &Message) -> bool {
        if t != MsgType::MediaRes {
            return false;
        }
        if let Message::Other(_, v) = m {
            self.0.answer(device_id, v);
        }
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_media_ids_and_small_requests_go_out() {
        assert!(valid_id("i1") && valid_id("v123456"));
        for bad in [
            "",
            "i",
            "x1",
            "i-1",
            "i1/..",
            "../a",
            "content://1",
            "i99999999999999999999",
        ] {
            assert!(!valid_id(bad), "{bad}");
        }
        assert!(request("list", 0, &[]).is_some());
        assert!(request("list", MAX_PAGE + 1, &[]).is_none());
        assert!(request("send", 0, &[]).is_none());
        assert!(request("send", 0, &vec!["i1".to_string(); MAX_SEND + 1]).is_none());
        assert!(request("delete", 0, &["i1".to_string()]).is_none());
    }

    #[test]
    fn only_the_asked_phone_can_answer() {
        let hub = MediaHub::default();
        let (tx, rx) = sync_channel(1);
        lock(&hub.waiting).insert("m0".into(), ("a".into(), tx));
        hub.answer("b", &json!({"req": "m0", "status": "ok"}));
        assert!(rx.try_recv().is_err());
        hub.answer("a", &json!({"req": "m0", "status": "ok"}));
        assert!(check(&rx.try_recv().unwrap()).is_ok());
    }

    #[test]
    fn phone_refusals_are_said_plainly() {
        assert!(check(&json!({"status": "off"}))
            .unwrap_err()
            .contains("꺼져"));
        assert!(check(&json!({"status": "permission"}))
            .unwrap_err()
            .contains("권한"));
        assert!(check(&json!({})).is_err());
    }
}
