//! 웹 조작의 두 길(브라우저 확장 · 전용 창)을 하나로 묶는 길잡이.
//! * 탭 번호에 **이름 공간**을 붙인다: `번호 = (슬롯 << 32) | 그 길의 지역 탭 번호`. 슬롯 1~254는 확장 인스턴스(브라우저·프로필마다 하나),
//!   255는 전용 창([`crate::cdp::CDP_SLOT`]). 그래서 크롬과 엣지에 같은 탭 번호가 있어도 섞이지 않고, 명령은 그 탭이 속한 길로만 간다.
//! * 탭 목록은 모든 길에서 모아 `browser`(`edge`·`chrome`·`dedicated`)·`browser_name`·`backend`(`ext`·`cdp`)를 붙여 폰에 준다.
//! * `open_dedicated`: 전용 창을 (필요하면 띄워) 주소를 연다. 띄우는 데 오래 걸리면 `loading`으로 먼저 답하고 폰이 다시 본다.
use crate::cdp::{CdpBackend, CDP_SLOT};
use crate::tab_bridge::{BridgeError, ExtDiag, TabBridge};
use crate::web_control::{BridgeStatus, BrowserEntry, WebBridge};
use serde_json::{json, Value};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

/// 슬롯과 지역 번호를 한 수로.
pub fn ns(slot: u32, local: i64) -> i64 {
    (i64::from(slot) << 32) | (local & 0xffff_ffff)
}

/// 이름 공간 수 -> (슬롯, 지역 번호). 슬롯이 0이거나 너무 크면 `None`.
pub fn split(id: i64) -> Option<(u32, i64)> {
    if id < 0 {
        return None;
    }
    let slot = u32::try_from(id >> 32)
        .ok()
        .filter(|s| (1..=CDP_SLOT).contains(s))?;
    Some((slot, id & 0xffff_ffff))
}

/// 브라우저 이름(화면에 보일 말).
pub fn browser_name(id: &str) -> String {
    match id {
        "edge" => "Edge".into(),
        "chrome" => "Chrome".into(),
        "brave" => "Brave".into(),
        "opera" => "Opera".into(),
        "vivaldi" => "Vivaldi".into(),
        "chromium" => "Chromium".into(),
        other => {
            let mut c = other.chars();
            c.next()
                .map(|f| f.to_uppercase().collect::<String>() + c.as_str())
                .unwrap_or_default()
        }
    }
}

pub struct Router {
    ext: Option<TabBridge>,
    cdp: Arc<CdpBackend>,
    starting: Arc<AtomicBool>,
    procs: Mutex<Option<(Instant, Option<Vec<String>>)>>,
}

impl Router {
    pub fn new(ext: Option<TabBridge>, cdp: Arc<CdpBackend>) -> Router {
        Router {
            ext,
            cdp,
            starting: Arc::new(AtomicBool::new(false)),
            procs: Mutex::new(None),
        }
    }

    pub fn cdp(&self) -> &Arc<CdpBackend> {
        &self.cdp
    }

    /// 프로세스 목록은 비싸므로 5초 동안 기억한다.
    fn running(&self) -> Option<Vec<String>> {
        let mut g = self.procs.lock().unwrap_or_else(|e| e.into_inner());
        if let Some((t, v)) = g.as_ref() {
            if t.elapsed() < Duration::from_secs(5) {
                return v.clone();
            }
        }
        let v = crate::cdp::running_browsers()
            .map(|v| v.into_iter().map(String::from).collect::<Vec<_>>());
        *g = Some((Instant::now(), v.clone()));
        v
    }

    fn entries(&self) -> Vec<BrowserEntry> {
        let Some(b) = &self.ext else {
            return Vec::new();
        };
        let inst = b.instances();
        let pairs: Vec<(u32, String)> = inst.iter().map(|i| (i.slot, i.browser.clone())).collect();
        inst.iter()
            .map(|i| {
                let same: Vec<&(u32, String)> =
                    pairs.iter().filter(|(_, br)| *br == i.browser).collect();
                let name = if same.len() > 1 {
                    let n = same.iter().position(|(s, _)| *s == i.slot).unwrap_or(0) + 1;
                    format!("{} {n}", browser_name(&i.browser))
                } else {
                    browser_name(&i.browser)
                };
                BrowserEntry {
                    slot: i.slot,
                    id: i.browser.clone(),
                    name,
                    connected: i.connected,
                }
            })
            .collect()
    }

    fn ext_request(
        &self,
        slot: Option<u32>,
        cmd: Value,
        timeout: Duration,
    ) -> Result<Value, BridgeError> {
        match &self.ext {
            Some(b) => b.request_to(slot, cmd, timeout),
            None => Err(BridgeError::NoExtension),
        }
    }

    fn tabs(&self, timeout: Duration) -> Result<Value, BridgeError> {
        let entries: Vec<BrowserEntry> =
            self.entries().into_iter().filter(|e| e.connected).collect();
        let cdp_on = self.cdp.running();
        if entries.is_empty() && !cdp_on {
            return Err(BridgeError::NoExtension);
        }
        let cdp_name = {
            let k = self.cdp.view().browser;
            if k.is_empty() {
                "전용 창".to_string()
            } else {
                format!("전용 창 ({})", browser_name(&k))
            }
        };
        let mut parts: Vec<Result<Vec<Value>, BridgeError>> = Vec::new();
        std::thread::scope(|sc| {
            let hs: Vec<_> = entries
                .iter()
                .map(|e| {
                    sc.spawn(move || {
                        let r = self.ext_request(
                            Some(e.slot),
                            json!({"cmd":"tabs","args":{}}),
                            timeout,
                        )?;
                        let ok = r.get("status").and_then(Value::as_str) == Some("ok");
                        if !ok {
                            return Err(BridgeError::Timeout);
                        }
                        let list = r
                            .pointer("/data/tabs")
                            .and_then(Value::as_array)
                            .cloned()
                            .unwrap_or_default();
                        Ok(list
                            .into_iter()
                            .filter_map(|mut t| {
                                let id = t.get("id").and_then(Value::as_i64)?;
                                let w = t.get("window_id").and_then(Value::as_i64).unwrap_or(0);
                                t["id"] = ns(e.slot, id).into();
                                t["window_id"] = ns(e.slot, w).into();
                                t["browser"] = e.id.clone().into();
                                t["browser_name"] = e.name.clone().into();
                                t["backend"] = "ext".into();
                                Some(t)
                            })
                            .collect())
                    })
                })
                .collect();
            for h in hs {
                parts.push(h.join().unwrap_or(Err(BridgeError::Timeout)));
            }
        });
        if cdp_on {
            let r = self.cdp.run(&json!({"cmd":"tabs"}));
            if r.get("status").and_then(Value::as_str) == Some("ok") {
                let list = r
                    .pointer("/data/tabs")
                    .and_then(Value::as_array)
                    .cloned()
                    .unwrap_or_default();
                parts.push(Ok(list
                    .into_iter()
                    .filter_map(|mut t| {
                        let id = t.get("id").and_then(Value::as_i64)?;
                        t["id"] = ns(CDP_SLOT, id).into();
                        t["window_id"] = ns(CDP_SLOT, 1).into();
                        t["browser"] = "dedicated".into();
                        t["browser_name"] = cdp_name.clone().into();
                        t["backend"] = "cdp".into();
                        Some(t)
                    })
                    .collect()));
            }
        }
        let mut all = Vec::new();
        let mut first_err = None;
        for p in parts {
            match p {
                Ok(v) => all.extend(v),
                Err(e) => first_err = first_err.or(Some(e)),
            }
        }
        if all.is_empty() {
            if let Some(e) = first_err {
                return Err(e);
            }
        }
        Ok(json!({"status":"ok","data":{"tabs":all}}))
    }

    /// 전용 창을 띄우고 주소를 연다. 최대 8초 기다리고, 아직이면 `loading`.
    fn open_dedicated(&self, args: &Value) -> Result<Value, BridgeError> {
        if !self.cdp.allowed() {
            return Ok(
                json!({"status":"cdp_off","message":"노트북 앱에서 '전용 창 허용'을 켜 주세요."}),
            );
        }
        if !self.cdp.running() && !self.starting.swap(true, Ordering::SeqCst) {
            let cdp = self.cdp.clone();
            let flag = self.starting.clone();
            std::thread::spawn(move || {
                let _ = cdp.start();
                flag.store(false, Ordering::SeqCst);
            });
        }
        let end = Instant::now() + Duration::from_secs(8);
        while !self.cdp.running() {
            if !self.starting.load(Ordering::SeqCst) {
                break;
            }
            if Instant::now() >= end {
                return Ok(
                    json!({"status":"loading","message":"전용 창을 여는 중이에요. 잠시 뒤 다시 확인해 주세요."}),
                );
            }
            std::thread::sleep(Duration::from_millis(100));
        }
        if !self.cdp.running() {
            return Ok(match self.cdp.view().state {
                "no_browser" => {
                    json!({"status":"cdp_no_browser","message":"노트북에서 크롬이나 엣지를 찾지 못했어요."})
                }
                _ => json!({"status":"cdp_failed","message":self.cdp.view().error}),
            });
        }
        let mut a = serde_json::Map::new();
        if let Some(u) = args.get("url").filter(|u| u.is_string()) {
            a.insert("url".into(), u.clone());
        }
        let r = self
            .cdp
            .run(&json!({"cmd":"new_tab","args":Value::Object(a)}));
        Ok(namespace_new_tab(r, CDP_SLOT))
    }
}

fn namespace_new_tab(mut r: Value, slot: u32) -> Value {
    if let Some(id) = r.pointer("/data/tab_id").and_then(Value::as_i64) {
        r["data"]["tab_id"] = ns(slot, id).into();
    }
    r
}

impl WebBridge for Router {
    fn connected(&self) -> bool {
        self.ext
            .as_ref()
            .is_some_and(TabBridge::extension_connected)
            || self.cdp.running()
    }

    fn request(&self, mut cmd: Value, timeout: Duration) -> Result<Value, BridgeError> {
        let name = cmd
            .get("cmd")
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_string();
        match name.as_str() {
            "tabs" => return self.tabs(timeout),
            "open_dedicated" => {
                return self.open_dedicated(cmd.get("args").unwrap_or(&Value::Null))
            }
            _ => {}
        }
        // 이 명령이 갈 길: 탭 번호 > 창 번호 > (새 탭이면) 아무 확장 > 전용 창
        let tab = cmd.get("tab_id").and_then(Value::as_i64);
        let win = cmd.pointer("/args/window_id").and_then(Value::as_i64);
        let target = match (tab, win) {
            (Some(t), _) => Some(split(t).ok_or(BridgeError::NoExtension)?),
            (None, Some(w)) => Some(split(w).ok_or(BridgeError::NoExtension)?),
            (None, None) => None,
        };
        let (slot, via_cdp) = match target {
            Some((s, _)) if s == CDP_SLOT => (None, true),
            Some((s, _)) => (Some(s), false),
            None => {
                let first = self
                    .entries()
                    .into_iter()
                    .find(|e| e.connected)
                    .map(|e| e.slot);
                match first {
                    Some(s) => (Some(s), false),
                    None if self.cdp.running() => (None, true),
                    None => return Err(BridgeError::NoExtension),
                }
            }
        };
        if let Some((_, local)) = target {
            if tab.is_some() {
                cmd["tab_id"] = local.into();
            }
            if win.is_some() {
                cmd["args"]["window_id"] = local.into();
            }
        }
        if via_cdp {
            if !self.cdp.running() {
                return Ok(json!({"status":"tab_not_found","message":"전용 창이 꺼져 있어요."}));
            }
            return Ok(namespace_new_tab(self.cdp.run(&cmd), CDP_SLOT));
        }
        let slot_n = slot.unwrap_or(0);
        let r = self.ext_request(slot, cmd, timeout)?;
        Ok(namespace_new_tab(r, slot_n))
    }

    fn status(&self) -> BridgeStatus {
        let diag = self
            .ext
            .as_ref()
            .map_or(ExtDiag::NeverSeen, TabBridge::diagnose);
        let cdp = self.cdp.view();
        let running = if diag == ExtDiag::Connected {
            None
        } else {
            self.running()
        };
        BridgeStatus {
            browsers: self.entries(),
            diag,
            running,
            cdp: Some(cdp),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn namespaced_ids_round_trip_and_never_collide() {
        let a = ns(1, 77);
        let b = ns(2, 77);
        assert_ne!(a, b);
        assert_eq!(split(a), Some((1, 77)));
        assert_eq!(split(b), Some((2, 77)));
        assert_eq!(split(ns(CDP_SLOT, 5)), Some((CDP_SLOT, 5)));
        assert_eq!(split(77), None, "슬롯 0은 거절");
        assert_eq!(split(-1), None);
        assert_eq!(split(ns(300, 1)), None, "슬롯 한도 밖");
        // 자바스크립트 정수 한도(2^53) 안에 든다(폰은 double로 읽는다).
        assert!(ns(CDP_SLOT, 0x7fff_ffff) < (1i64 << 53));
    }

    #[test]
    fn browser_names_are_friendly() {
        assert_eq!(browser_name("edge"), "Edge");
        assert_eq!(browser_name("chrome"), "Chrome");
        assert_eq!(browser_name("foo"), "Foo");
    }

    #[test]
    fn without_any_backend_requests_fail_with_no_extension() {
        let cdp = Arc::new(CdpBackend::new(std::env::temp_dir().join("lb-router-test")));
        let r = Router::new(None, cdp);
        assert_eq!(
            r.request(json!({"cmd":"tabs"}), Duration::from_millis(50)),
            Err(BridgeError::NoExtension)
        );
        assert_eq!(
            r.request(
                json!({"cmd":"reload","tab_id": ns(1, 3)}),
                Duration::from_millis(50)
            ),
            Err(BridgeError::NoExtension)
        );
        // 전용 창 번호인데 꺼져 있으면 탭 없음
        let v = r
            .request(
                json!({"cmd":"reload","tab_id": ns(CDP_SLOT, 3)}),
                Duration::from_millis(50),
            )
            .unwrap();
        assert_eq!(v["status"], "tab_not_found");
        // 허용 안 하면 전용 창을 띄우지 않는다
        let v = r
            .request(
                json!({"cmd":"open_dedicated","args":{}}),
                Duration::from_millis(50),
            )
            .unwrap();
        assert_eq!(v["status"], "cdp_off");
        // 번호가 형식에 안 맞는 탭(슬롯 0)은 어느 길로도 안 간다
        assert_eq!(
            r.request(
                json!({"cmd":"reload","tab_id": 5}),
                Duration::from_millis(50)
            ),
            Err(BridgeError::NoExtension)
        );
    }
}
