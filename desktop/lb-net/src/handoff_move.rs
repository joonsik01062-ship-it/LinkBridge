//! 노트북 -> 폰 "이사 가듯 넘기기": 폰이 페이지를 **열었다고 알린(ACK) 뒤에만** 노트북의 원래 탭을 닫는다.
//!
//! * 보낼 때 [`Outbox::register`]로 "이 `handoff_id`는 이 탭에서 왔다"를 적어 둔다(메모리만, 5분 뒤 만료).
//! * 폰이 돌려준 `PAGE_HANDOFF_ACK`는 [`Outbox::on_ack`]가 읽어 닫아도 되는지 정한다: `opened`(또는 옛 폰처럼 `state`가 없이 `shown=true`)만 닫는다.
//!   `asked`(폰이 확인·알림 중)는 계속 기다리고, `dismissed`·`rejected`·`disabled`·`duplicate`는 닫지 않는다.
//! * 실제 닫기는 확장의 `handoff_close` 명령이 한다(주소가 그대로인지·창의 마지막 탭이 아닌지·고정 탭이 아닌지·쓰다 만 입력이 없는지를 **확장이** 다시 확인).
//!   확장이 없거나 옛 확장이면 닫지 않고 "직접 닫아 주세요"만 알린다. 화면 좌표·키 입력으로 다른 창을 닫는 일은 하지 않는다.
use crate::tab_bridge::{BridgeError, TabBridge, TabInfo};
use serde_json::{json, Value};
use std::collections::VecDeque;
use std::sync::{Mutex, MutexGuard};
use std::time::Duration;

/// 보낸 뒤 이 시간 안에 온 ACK만 본다(중계 TTL과 같은 5분).
pub const OUTBOX_TTL_MS: u64 = 5 * 60_000;
/// 동시에 기억하는 보낸 건 수(넘으면 오래된 것부터 버린다).
pub const OUTBOX_MAX: usize = 16;
/// 열렸다는 알림을 받은 뒤 닫기까지 두는 짧은 틈(사용자가 "닫는다"는 한 줄을 읽을 시간).
pub const CLOSE_DELAY: Duration = Duration::from_millis(2500);
/// 확장에 닫기를 시키고 기다리는 시간.
pub const CLOSE_TIMEOUT: Duration = Duration::from_secs(8);

/// 닫을 탭: 확장 인스턴스(`slot`)가 알려 준 탭 번호와, 보냈을 때의 주소(그 사이 탭이 다른 곳으로 이동했으면 닫지 않는다).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ClosePlan {
    pub slot: u32,
    pub tab_id: u32,
    pub url: String,
}

/// 확장이 알려 준 탭에서 닫기 계획을 만든다(옛 확장이라 탭 번호가 없거나 인스턴스를 모르면 `None`).
pub fn plan_for(bridge: &TabBridge, tab: &TabInfo) -> Option<ClosePlan> {
    let (id, iid) = (tab.tab_id?, tab.iid.as_deref()?);
    Some(ClosePlan {
        slot: bridge.slot_of(iid)?,
        tab_id: id,
        url: tab.url.clone(),
    })
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum AckAction {
    /// 관계없는 ACK(모르는 번호·다른 기기·만료·이미 끝난 건).
    Ignore,
    /// 폰이 아직 묻는 중이거나 알림만 띄웠다: 열렸다는 소식을 더 기다린다(원래 탭은 그대로).
    Wait,
    /// 폰이 열었다. 계획이 있으면 닫고, 없으면 "직접 닫아 주세요".
    Opened(Option<ClosePlan>),
    /// 폰이 열지 않았다(`state` 값을 그대로 담는다: `dismissed`·`rejected`·`disabled`·`duplicate`·…). 원래 탭은 그대로.
    NotOpened(String),
}

struct Entry {
    handoff_id: String,
    device_id: String,
    plan: Option<ClosePlan>,
    at: u64,
}

#[derive(Default)]
pub struct Outbox {
    items: Mutex<VecDeque<Entry>>,
}

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

impl Outbox {
    pub fn new() -> Self {
        Self::default()
    }

    /// 보낸 건을 적어 둔다. `plan`이 없으면 열렸을 때 "직접 닫아 주세요"만 알린다.
    pub fn register(&self, handoff_id: &str, device_id: &str, plan: Option<ClosePlan>, now: u64) {
        let mut g = lock(&self.items);
        g.retain(|e| now.saturating_sub(e.at) < OUTBOX_TTL_MS);
        g.push_back(Entry {
            handoff_id: handoff_id.to_string(),
            device_id: device_id.to_string(),
            plan,
            at: now,
        });
        while g.len() > OUTBOX_MAX {
            g.pop_front();
        }
    }

    /// 보낸 기록을 지운다(보내기 자체가 실패했을 때).
    pub fn forget(&self, handoff_id: &str) {
        lock(&self.items).retain(|e| e.handoff_id != handoff_id);
    }

    /// 폰이 돌려준 ACK 본문(`handoff_id`·`shown`·선택 `state`)을 읽는다. 열린 것만 계획을 꺼내 주고 기록을 지운다(두 번 닫지 않는다).
    pub fn on_ack(&self, device_id: &str, body: &Value, now: u64) -> AckAction {
        let Some(hid) = body.get("handoff_id").and_then(Value::as_str) else {
            return AckAction::Ignore;
        };
        let shown = body.get("shown").and_then(Value::as_bool).unwrap_or(false);
        let state = body.get("state").and_then(Value::as_str);
        let mut g = lock(&self.items);
        g.retain(|e| now.saturating_sub(e.at) < OUTBOX_TTL_MS);
        let Some(pos) = g
            .iter()
            .position(|e| e.handoff_id == hid && e.device_id == device_id)
        else {
            return AckAction::Ignore;
        };
        match (state, shown) {
            (Some("asked"), _) => AckAction::Wait,
            (Some("opened") | None, true) => {
                let e = g.remove(pos);
                AckAction::Opened(e.and_then(|e| e.plan))
            }
            // 규격: 모르는 state는 무시하고 shown으로 본다. 단 "열었다"로 보려면 shown=true여야 한다.
            (Some(s), true) if s != "duplicate" => {
                let e = g.remove(pos);
                AckAction::Opened(e.and_then(|e| e.plan))
            }
            (Some(s), _) => {
                g.remove(pos);
                AckAction::NotOpened(s.to_string())
            }
            (None, false) => {
                g.remove(pos);
                AckAction::NotOpened("unknown".into())
            }
        }
    }
}

/// 확장에게 원래 탭을 닫게 시킨다. 돌려주는 값은 (닫았는가, 사용자에게 보여 줄 한 줄).
pub fn close_original(bridge: &TabBridge, plan: &ClosePlan) -> (bool, String) {
    let cmd = json!({"cmd": "handoff_close", "tab_id": plan.tab_id, "args": {"url": plan.url}});
    outcome_text(bridge.request_to(Some(plan.slot), cmd, CLOSE_TIMEOUT))
}

/// 확장의 대답을 사용자 문장으로 바꾼다(순수 함수).
pub fn outcome_text(r: Result<Value, BridgeError>) -> (bool, String) {
    const OPENED: &str = "폰에서 열렸어요.";
    let v = match r {
        Ok(v) => v,
        Err(BridgeError::NoExtension) => {
            return (
                false,
                format!("{OPENED} 확장과 연결이 끊겨 원래 탭은 닫지 못했어요. 직접 닫아 주세요."),
            )
        }
        Err(_) => {
            return (
                false,
                format!("{OPENED} 확장이 대답하지 않아 원래 탭은 그대로예요. 직접 닫아 주세요."),
            )
        }
    };
    let status = v.get("status").and_then(Value::as_str).unwrap_or("");
    let data = v.get("data");
    let closed = data
        .and_then(|d| d.get("closed"))
        .and_then(Value::as_bool)
        .unwrap_or(false);
    if status == "ok" && closed {
        return (
            true,
            format!(
                "{OPENED} 이 노트북의 원래 탭을 닫았어요. 되돌리려면 브라우저에서 Ctrl+Shift+T."
            ),
        );
    }
    let reason = data
        .and_then(|d| d.get("reason"))
        .and_then(Value::as_str)
        .unwrap_or("");
    let why = match (status, reason) {
        ("ok", "last_tab") => "창에 탭이 이것 하나뿐이라(닫으면 창이 사라져요)",
        ("ok", "pinned") => "고정된 탭이라",
        ("ok", "changed") => "그 사이 탭의 주소가 바뀌어서",
        ("ok", "form") => "쓰다 만 입력이 있을 수 있어서",
        ("ok", "unchecked") => "이 사이트를 확장이 확인할 수 없어서",
        ("tab_not_found", _) => "이미 닫혀 있어서",
        _ => "확장이 닫지 못해서",
    };
    if status == "tab_not_found" {
        return (
            false,
            format!("{OPENED} 원래 탭은 {why} 그대로 둘 게 없어요."),
        );
    }
    (
        false,
        format!("{OPENED} {why} 원래 탭은 닫지 않았어요. 직접 닫아 주세요."),
    )
}

/// 폰이 열지 않았을 때의 한 줄(원래 탭은 그대로 둔다).
pub fn not_opened_text(state: &str) -> String {
    let why = match state {
        "dismissed" => "폰에서 [열지 않기]를 골랐어요",
        "rejected" => "폰이 주소를 열지 못했어요",
        "disabled" => "폰의 '넘어온 페이지 열기'가 꺼져 있어요",
        "duplicate" => "같은 주소가 방금 이미 열렸어요",
        _ => "폰이 열었다고 알려 오지 않았어요",
    };
    format!("{why}. 원래 탭은 그대로 뒀어요.")
}

#[cfg(test)]
mod tests {
    use super::*;

    fn plan() -> ClosePlan {
        ClosePlan {
            slot: 1,
            tab_id: 7,
            url: "https://example.com/a".into(),
        }
    }
    fn ack(id: &str, shown: bool, state: Option<&str>) -> Value {
        match state {
            Some(s) => json!({"handoff_id": id, "shown": shown, "state": s}),
            None => json!({"handoff_id": id, "shown": shown}),
        }
    }

    #[test]
    fn closes_only_after_opened_ack_and_only_once() {
        let o = Outbox::new();
        o.register("h1", "dev", Some(plan()), 1000);
        // 아직 ACK가 없으면 아무 일도 없다 / 모르는 번호·다른 기기는 무시
        assert_eq!(
            o.on_ack("dev", &ack("zz", true, Some("opened")), 1100),
            AckAction::Ignore
        );
        assert_eq!(
            o.on_ack("other", &ack("h1", true, Some("opened")), 1100),
            AckAction::Ignore
        );
        assert_eq!(
            o.on_ack("dev", &ack("h1", true, Some("opened")), 1200),
            AckAction::Opened(Some(plan()))
        );
        // 같은 ACK가 또 와도(중계 재전달) 두 번 닫지 않는다.
        assert_eq!(
            o.on_ack("dev", &ack("h1", true, Some("opened")), 1300),
            AckAction::Ignore
        );
    }

    #[test]
    fn asked_waits_then_opened_closes() {
        let o = Outbox::new();
        o.register("h1", "dev", Some(plan()), 0);
        assert_eq!(
            o.on_ack("dev", &ack("h1", false, Some("asked")), 10),
            AckAction::Wait
        );
        assert_eq!(
            o.on_ack("dev", &ack("h1", false, Some("asked")), 20),
            AckAction::Wait
        );
        assert_eq!(
            o.on_ack("dev", &ack("h1", true, Some("opened")), 30),
            AckAction::Opened(Some(plan()))
        );
    }

    #[test]
    fn failures_never_close() {
        for st in ["dismissed", "rejected", "disabled", "duplicate", "weird"] {
            let o = Outbox::new();
            o.register("h1", "dev", Some(plan()), 0);
            let shown = st == "duplicate";
            assert_eq!(
                o.on_ack("dev", &ack("h1", shown, Some(st)), 10),
                AckAction::NotOpened(st.into()),
                "{st}"
            );
        }
        let o = Outbox::new();
        o.register("h1", "dev", Some(plan()), 0);
        assert_eq!(
            o.on_ack("dev", &ack("h1", false, None), 10),
            AckAction::NotOpened("unknown".into())
        );
    }

    #[test]
    fn old_phone_without_state_uses_shown_and_unknown_state_follows_shown() {
        let o = Outbox::new();
        o.register("h1", "dev", Some(plan()), 0);
        assert_eq!(
            o.on_ack("dev", &ack("h1", true, None), 10),
            AckAction::Opened(Some(plan()))
        );
        o.register("h2", "dev", Some(plan()), 0);
        assert_eq!(
            o.on_ack("dev", &ack("h2", true, Some("future_state")), 10),
            AckAction::Opened(Some(plan()))
        );
        o.register("h3", "dev", Some(plan()), 0);
        assert_eq!(
            o.on_ack("dev", &ack("h3", false, Some("future_state")), 10),
            AckAction::NotOpened("future_state".into())
        );
    }

    #[test]
    fn no_plan_means_tell_user_to_close_manually() {
        let o = Outbox::new();
        o.register("h1", "dev", None, 0);
        assert_eq!(
            o.on_ack("dev", &ack("h1", true, Some("opened")), 1),
            AckAction::Opened(None)
        );
    }

    #[test]
    fn entries_expire_and_are_bounded() {
        let o = Outbox::new();
        o.register("old", "dev", Some(plan()), 0);
        assert_eq!(
            o.on_ack("dev", &ack("old", true, Some("opened")), OUTBOX_TTL_MS + 1),
            AckAction::Ignore
        );
        for i in 0..(OUTBOX_MAX + 4) {
            o.register(&format!("h{i}"), "dev", None, 5);
        }
        assert_eq!(
            o.on_ack("dev", &ack("h0", true, None), 6),
            AckAction::Ignore
        );
        assert_eq!(
            o.on_ack("dev", &ack(&format!("h{}", OUTBOX_MAX + 3), true, None), 6),
            AckAction::Opened(None)
        );
        o.register("x", "dev", None, 7);
        o.forget("x");
        assert_eq!(o.on_ack("dev", &ack("x", true, None), 8), AckAction::Ignore);
    }

    #[test]
    fn malformed_ack_is_ignored() {
        let o = Outbox::new();
        o.register("h1", "dev", Some(plan()), 0);
        assert_eq!(
            o.on_ack("dev", &json!({"shown": true}), 1),
            AckAction::Ignore
        );
        assert_eq!(o.on_ack("dev", &json!("x"), 1), AckAction::Ignore);
    }

    #[test]
    fn extension_answers_become_plain_sentences() {
        let ok = json!({"status":"ok","data":{"closed":true}});
        let (c, t) = outcome_text(Ok(ok));
        assert!(c && t.contains("Ctrl+Shift+T"));
        for (reason, frag) in [
            ("last_tab", "하나뿐"),
            ("pinned", "고정"),
            ("changed", "주소가 바뀌"),
            ("form", "입력"),
            ("unchecked", "확인할 수 없"),
        ] {
            let (c, t) = outcome_text(Ok(
                json!({"status":"ok","data":{"closed":false,"reason":reason}}),
            ));
            assert!(
                !c && t.contains(frag) && t.contains("직접 닫아"),
                "{reason}: {t}"
            );
        }
        let (c, t) = outcome_text(Ok(json!({"status":"tab_not_found"})));
        assert!(!c && t.contains("이미 닫혀"));
        let (c, t) = outcome_text(Ok(json!({"status":"error"})));
        assert!(!c && t.contains("직접 닫아"));
        assert!(!outcome_text(Err(BridgeError::NoExtension)).0);
        assert!(!outcome_text(Err(BridgeError::Timeout)).0);
        assert!(not_opened_text("dismissed").contains("그대로"));
        assert!(not_opened_text("???").contains("그대로"));
    }

    #[test]
    fn plan_needs_tab_id_and_known_instance() {
        let b = TabBridge::start_ephemeral().unwrap();
        let t = TabInfo {
            url: "https://example.com/".into(),
            title: None,
            tab_id: Some(3),
            win_tabs: Some(2),
            iid: Some("abc12345".into()),
        };
        // 인스턴스를 아직 모르면(확장이 /cmd를 한 번도 안 불렀다) 계획이 없다.
        assert_eq!(plan_for(&b, &t), None);
        let old = TabInfo {
            tab_id: None,
            ..t.clone()
        };
        assert_eq!(plan_for(&b, &old), None);
        // 확장이 /cmd를 한 번 부르면 인스턴스를 알게 되어 계획이 생긴다.
        b.set_token("tok");
        {
            use std::io::{Read, Write};
            let mut s = std::net::TcpStream::connect(("127.0.0.1", b.port)).unwrap();
            let _ = write!(
                s,
                "GET /cmd?wait=0&b=edge&i=abc12345 HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nOrigin: chrome-extension://x\r\nX-LB-Token: tok\r\n\r\n",
                b.port
            );
            let mut out = String::new();
            let _ = s.read_to_string(&mut out);
            assert!(out.starts_with("HTTP/1.1 204"), "{out}");
        }
        let p = plan_for(&b, &t).unwrap();
        assert_eq!((p.tab_id, p.url.as_str()), (3, "https://example.com/"));
        assert_eq!(Some(p.slot), b.slot_of("abc12345"));
    }
}
