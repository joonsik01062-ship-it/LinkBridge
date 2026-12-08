//! mDNS TXT 레코드 값 계산(규격 3.1~3.2): `id`(device_id 앞 8자), 인스턴스 이름, `m`, `f` 기능 비트.
//! 네트워크 코드는 없다(광고·탐색은 플랫폼 몫). `fp`(지문 앞 8~16자)와 `n`(이름 자르기)은
//! [`crate::pairing`]에 있다.

use crate::util::{uuid_to_bytes, uuid_to_string};

/// `f` 비트 정의(3.2): 비트 번호와 `DEVICE_INFO.features` 이름. 비트 8(`relay_enabled`)은 `features`
/// 항목이 아니라 `DEVICE_INFO.relay_enabled`이므로 여기에 없다.
pub const FEATURE_BITS: [(&str, u16); 11] = [
    ("file", 0),
    ("clipboard", 1),
    ("notification", 2),
    ("sms", 3),
    ("call", 4),
    ("screen_view", 5),
    ("page_handoff", 6),
    ("photo_sync", 7),
    ("folder", 9),
    ("settings_sync", 10),
    ("device_status", 11),
];
/// 비트 8: `relay_enabled`.
pub const RELAY_ENABLED_BIT: u16 = 8;
/// 비트 12~15는 예약(0).
pub const RESERVED_MASK: u16 = 0xF000;

/// `features`와 `relay_enabled`로 `f` 비트를 만든다. 비트가 없는 기능(`file_resume`,
/// `notification_reply`, `ext`, `mac_*` 등)과 모르는 이름은 무시한다.
pub fn feature_bits<S: AsRef<str>>(features: &[S], relay_enabled: bool) -> u16 {
    let mut bits = 0u16;
    for f in features {
        if let Some((_, b)) = FEATURE_BITS.iter().find(|(n, _)| *n == f.as_ref()) {
            bits |= 1 << b;
        }
    }
    if relay_enabled {
        bits |= 1 << RELAY_ENABLED_BIT;
    }
    bits
}

/// `f` 값 문자열: 소문자 hex, 앞 0 생략(`7`, `303`). 비트가 하나도 없으면 `0`.
pub fn format_f(bits: u16) -> String {
    format!("{:x}", bits & !RESERVED_MASK)
}

/// `f` 값 파싱. hex 1~4자(대소문자 허용). 예약 비트(12~15)는 0으로 만든다. 형식이 틀리면 `None`
/// (`f`는 힌트일 뿐이라 호출 측은 무시하면 된다).
pub fn parse_f(s: &str) -> Option<u16> {
    if s.is_empty() || s.len() > 4 || !s.bytes().all(|b| b.is_ascii_hexdigit()) {
        return None;
    }
    u16::from_str_radix(s, 16).ok().map(|v| v & !RESERVED_MASK)
}

/// 광고에 쓰는 `id`: `device_id`(UUID)의 앞 8자(소문자). **지문 앞 8자가 아니다**(3.2).
/// UUID 형식이 아니면 `None`.
pub fn id_prefix(device_id: &str) -> Option<String> {
    let b = uuid_to_bytes(device_id)?;
    Some(uuid_to_string(&b)[..8].to_string())
}

/// 서비스 인스턴스 이름 `LB-` + device_id 앞 8자(3.1).
pub fn instance_name(device_id: &str) -> Option<String> {
    id_prefix(device_id).map(|p| format!("LB-{p}"))
}

/// `m` 값: 페어링 대기 중이면 `pairing`, 아니면 `ready`.
pub fn mode_value(pairing: bool) -> &'static str {
    if pairing {
        "pairing"
    } else {
        "ready"
    }
}
