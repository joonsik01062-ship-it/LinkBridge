//! 설정 동기화(규격 13장: SETTINGS_SYNC 0x0601, SETTINGS_SYNC_RESULT 0x0602)와
//! 기기 상태(14.2: DEVICE_STATUS 0x0610)의 메시지 본문과 검증.
//!
//! * 설정 동기화: 구조 위반(쪽 번호, 항목 수, 종류별 필수 필드, rev/ts/dev 형식)은 메시지 전체를
//!   `Malformed`/`MissingField`로 거절한다. **키·값의 형식 위반**(키 문자 집합·128자, 값 16 KiB)은
//!   메시지를 버리지 않고 그 항목만 `rejected: invalid`로 돌린다(13.2) — [`SettingsSync::partition`].
//! * 기기 상태: 표시 보조 정보라 **필드 단위로** 검사한다. 잘못된 필드는 그 필드만 무시하고
//!   `ERROR`도 보내지 않는다(14.2) — [`DeviceStatus::from_value`]. JSON 자체가 깨졌거나 중복 키이면
//!   일반 규칙대로 `Malformed`.

use crate::error::ErrorCode;
use crate::util::uuid_to_bytes;
use serde::{Deserialize, Serialize};
use serde_json::Value;

/// 설정 키 최대 길이(바이트, 문자 집합이 ASCII라 글자 수와 같다).
pub const MAX_KEY_LEN: usize = 128;
/// 설정 값 하나(직렬화한 JSON)의 최대 크기: 16 KiB.
pub const MAX_VALUE_BYTES: usize = 16 * 1024;
/// `SETTINGS_SYNC` 한 쪽의 최대 항목 수.
pub const MAX_ENTRIES_PER_PAGE: usize = 100;
/// 한 기기가 가질 수 있는 설정 항목 수.
pub const MAX_ITEMS: usize = 2000;
/// JSON 숫자로 안전하게 쓰는 정수의 상한(2^53, 1.6).
const MAX_JSON_INT: u64 = 1 << 53;

fn is_none<T>(v: &Option<T>) -> bool {
    v.is_none()
}

/// 키 규칙(13.2): `[A-Za-z0-9._-]`, 1~128자, 대소문자 구분.
pub fn is_valid_key(k: &str) -> bool {
    !k.is_empty()
        && k.len() <= MAX_KEY_LEN
        && k.bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-'))
}

/// 한 기기의 설정 항목 수 한도(2,000). 넘으면 `Malformed`.
pub fn check_item_count(count: usize) -> Result<(), ErrorCode> {
    if count > MAX_ITEMS {
        Err(ErrorCode::Malformed)
    } else {
        Ok(())
    }
}

/// 값의 직렬화 크기가 16 KiB 이하인지.
pub fn value_within_limit(v: &Value) -> bool {
    serde_json::to_vec(v).is_ok_and(|b| b.len() <= MAX_VALUE_BYTES)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum SyncKind {
    Digest,
    Delta,
    Request,
}

/// `v`가 있으면(`null` 포함) `Some`. 없으면 `default`가 `None`을 준다.
fn present<'de, D: serde::Deserializer<'de>>(d: D) -> Result<Option<Value>, D::Error> {
    Value::deserialize(d).map(Some)
}

/// `entries[]` 항목. `request`에서는 `k`만 쓴다.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct SettingEntry {
    pub k: String,
    #[serde(default, skip_serializing_if = "is_none")]
    pub rev: Option<u64>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub ts: Option<u64>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub dev: Option<String>,
    #[serde(default, deserialize_with = "present", skip_serializing_if = "is_none")]
    pub v: Option<Value>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub del: Option<bool>,
}

impl SettingEntry {
    pub fn is_delete(&self) -> bool {
        self.del == Some(true)
    }

    /// 키·값 형식(13.2)이 맞는지. 틀리면 그 항목만 `rejected: invalid`.
    pub fn format_ok(&self) -> bool {
        is_valid_key(&self.k) && self.v.as_ref().is_none_or(value_within_limit)
    }
}

/// SETTINGS_SYNC(0x0601).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct SettingsSync {
    pub sync_id: String,
    pub kind: SyncKind,
    /// 0부터. 없으면 0(한 쪽짜리 메시지).
    #[serde(default)]
    pub page: u32,
    /// 전체 쪽수. 없으면 1.
    #[serde(default = "one")]
    pub pages: u32,
    #[serde(default)]
    pub entries: Vec<SettingEntry>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub ts: Option<u64>,
}

fn one() -> u32 {
    1
}

impl SettingsSync {
    /// 구조 검사. 쪽 번호(`page < pages`, `pages >= 1`), 항목 100개 이하, `sync_id` UUID, 종류별
    /// 필수 필드(`digest`/`delta`: `rev`(1 이상)·`ts`·`dev`, `delta`: `v` 또는 `del:true`)를 본다.
    /// 필수 누락은 `MissingField`, 그 밖은 `Malformed`. 키·값 형식은 여기서 보지 않는다
    /// ([`SettingsSync::partition`]).
    pub fn validate(&self) -> Result<(), ErrorCode> {
        uuid_to_bytes(&self.sync_id).ok_or(ErrorCode::Malformed)?;
        if self.pages == 0 || self.page >= self.pages {
            return Err(ErrorCode::Malformed);
        }
        if self.entries.len() > MAX_ENTRIES_PER_PAGE {
            return Err(ErrorCode::Malformed);
        }
        for e in &self.entries {
            if self.kind == SyncKind::Request {
                continue;
            }
            let rev = e.rev.ok_or(ErrorCode::MissingField)?;
            let ts = e.ts.ok_or(ErrorCode::MissingField)?;
            let dev = e.dev.as_ref().ok_or(ErrorCode::MissingField)?;
            if rev == 0 || ts >= MAX_JSON_INT || uuid_to_bytes(dev).is_none() {
                return Err(ErrorCode::Malformed);
            }
            if self.kind == SyncKind::Delta && e.v.is_none() && !e.is_delete() {
                return Err(ErrorCode::MissingField);
            }
        }
        Ok(())
    }

    /// 키·값 형식이 맞는 항목과 틀린 항목의 키로 나눈다(틀린 키는 `rejected: invalid`).
    /// `digest`·`request`에 값 `v`가 실려 있어도 쓰지 않는다(값을 적용하는 것은 `delta`뿐).
    pub fn partition(&self) -> (Vec<&SettingEntry>, Vec<String>) {
        let mut ok = Vec::new();
        let mut bad = Vec::new();
        for e in &self.entries {
            if e.format_ok() {
                ok.push(e);
            } else {
                bad.push(e.k.clone());
            }
        }
        (ok, bad)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum RejectReason {
    User,
    Invalid,
    Protected,
    Limit,
    /// 모르는 이유(앞으로 추가될 수 있음). 보내지 않는다.
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum InfoReason {
    UnknownKey,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Resolution {
    KeptLocal,
    TookRemote,
    NeedsUser,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct Rejected {
    pub k: String,
    pub reason: RejectReason,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct Info {
    pub k: String,
    pub reason: InfoReason,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct Conflict {
    pub k: String,
    pub resolution: Resolution,
}

/// SETTINGS_SYNC_RESULT(0x0602). 응답 비트·`in_reply_to`는 쓰지 않고 `sync_id`로 상관한다(2.1.1).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SettingsSyncResult {
    pub sync_id: String,
    #[serde(default)]
    pub applied: Vec<String>,
    #[serde(default)]
    pub pending: Vec<String>,
    #[serde(default)]
    pub rejected: Vec<Rejected>,
    #[serde(default)]
    pub info: Vec<Info>,
    #[serde(default)]
    pub conflicts: Vec<Conflict>,
    #[serde(default, skip_serializing_if = "is_none")]
    pub ts: Option<u64>,
}

impl SettingsSyncResult {
    pub fn validate(&self) -> Result<(), ErrorCode> {
        uuid_to_bytes(&self.sync_id).ok_or(ErrorCode::Malformed)?;
        Ok(())
    }
}

// ---------------------------------------------------------------- DEVICE_STATUS (14.2)

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum Network {
    Wifi,
    Cellular,
    Ethernet,
    None,
    Unknown,
}

impl Network {
    fn parse(s: &str) -> Option<Network> {
        Some(match s {
            "wifi" => Network::Wifi,
            "cellular" => Network::Cellular,
            "ethernet" => Network::Ethernet,
            "none" => Network::None,
            "unknown" => Network::Unknown,
            _ => return None,
        })
    }
}

/// `enabled`/`needs_permission`에 올 수 있는 기능 이름(2.2 `features` + 16.2의 `mac_` 접두).
pub fn is_known_feature(name: &str) -> bool {
    matches!(
        name,
        "file"
            | "file_resume"
            | "clipboard"
            | "page_handoff"
            | "notification"
            | "notification_reply"
            | "call"
            | "sms"
            | "screen_view"
            | "photo_sync"
            | "ext"
            | "folder"
            | "settings_sync"
            | "device_status"
            | "mac_browser_url"
    ) || (name.starts_with("mac_") && name.len() > 4)
}

/// DEVICE_STATUS(0x0610). 모든 필드는 "이 메시지에서 유효하게 받은 값"이다.
///
/// * `None` = 필드가 없거나 **잘못되어 무시됨**(받는 쪽은 이전 값을 유지한다).
/// * `Some(None)` = 값이 JSON `null`(예: 배터리가 없는 기기의 `battery_pct`).
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
pub struct DeviceStatus {
    #[serde(skip_serializing_if = "is_none")]
    pub battery_pct: Option<Option<u8>>,
    #[serde(skip_serializing_if = "is_none")]
    pub charging: Option<Option<bool>>,
    #[serde(skip_serializing_if = "is_none")]
    pub low_power: Option<Option<bool>>,
    #[serde(skip_serializing_if = "is_none")]
    pub network: Option<Network>,
    #[serde(skip_serializing_if = "is_none")]
    pub wifi_level: Option<Option<u8>>,
    #[serde(skip_serializing_if = "is_none")]
    pub lan_hint: Option<String>,
    #[serde(skip_serializing_if = "is_none")]
    pub bg_connection: Option<Option<bool>>,
    #[serde(skip_serializing_if = "is_none")]
    pub enabled: Option<Vec<String>>,
    #[serde(skip_serializing_if = "is_none")]
    pub needs_permission: Option<Vec<String>>,
    #[serde(skip_serializing_if = "is_none")]
    pub want_reply: Option<bool>,
    #[serde(skip_serializing_if = "is_none")]
    pub ts: Option<u64>,
    /// `network`가 있었지만 모르는 값이라 무시했다(화면에는 `unknown`으로 표시, 14.2).
    #[serde(skip)]
    pub network_unrecognized: bool,
}

/// `null` 또는 `0..=max` 정수만 받는다. 그 밖(범위 밖·소수·문자열 등)은 `None`(무시).
fn small_int_or_null(v: Option<&Value>, max: u64) -> Option<Option<u8>> {
    match v? {
        Value::Null => Some(None),
        Value::Number(n) => n.as_u64().filter(|x| *x <= max).map(|x| Some(x as u8)),
        _ => None,
    }
}

fn bool_or_null(v: Option<&Value>) -> Option<Option<bool>> {
    match v? {
        Value::Null => Some(None),
        Value::Bool(b) => Some(Some(*b)),
        _ => None,
    }
}

/// 문자열 배열에서 모르는 기능 이름·문자열이 아닌 항목만 걸러 낸다. 배열이 아니면 필드 전체 무시.
fn feature_list(v: Option<&Value>) -> Option<Vec<String>> {
    let a = v?.as_array()?;
    let mut out: Vec<String> = Vec::new();
    for x in a {
        if let Some(s) = x.as_str().filter(|s| is_known_feature(s)) {
            if !out.iter().any(|o| o == s) {
                out.push(s.to_string());
            }
        }
    }
    Some(out)
}

impl DeviceStatus {
    /// 파싱된 JSON 객체에서 유효한 필드만 뽑는다. 본문이 객체가 아니면 `Malformed`.
    pub fn from_value(v: &Value) -> Result<DeviceStatus, ErrorCode> {
        let o = v.as_object().ok_or(ErrorCode::Malformed)?;
        let network_raw = o.get("network");
        let network = network_raw.and_then(Value::as_str).and_then(Network::parse);
        Ok(DeviceStatus {
            battery_pct: small_int_or_null(o.get("battery_pct"), 100),
            charging: bool_or_null(o.get("charging")),
            low_power: bool_or_null(o.get("low_power")),
            network,
            wifi_level: small_int_or_null(o.get("wifi_level"), 4),
            lan_hint: o
                .get("lan_hint")
                .and_then(Value::as_str)
                .filter(|s| {
                    s.len() == 8 && s.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
                })
                .map(str::to_string),
            bg_connection: bool_or_null(o.get("bg_connection")),
            enabled: feature_list(o.get("enabled")),
            needs_permission: feature_list(o.get("needs_permission")),
            want_reply: o.get("want_reply").and_then(Value::as_bool),
            ts: o.get("ts").and_then(Value::as_u64),
            network_unrecognized: network_raw.is_some() && network.is_none(),
        })
    }

    /// 보낼 본문 JSON 바이트.
    pub fn to_bytes(&self) -> Result<Vec<u8>, ErrorCode> {
        serde_json::to_vec(self).map_err(|_| ErrorCode::Internal)
    }
}
