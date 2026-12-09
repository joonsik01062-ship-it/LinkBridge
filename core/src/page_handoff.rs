//! 웹 페이지 넘기기(규격 2.5 PAGE_HANDOFF 0x0302 / PAGE_HANDOFF_ACK 0x0303, 10.1 5번, 4단계-1).
//!
//! 순수 규칙만 둔다(네트워크·UI·시계 의존 없음, 시각은 호출 측이 ms로 넘긴다).
//! * [`validate_url`]: 도착한 URL 검사. http/https만, 4,096바이트 이하, 제어문자·공백·사용자정보
//!   (`user:pass@`) 거부, 호스트 필수. 외부 크레이트 없이 직접 한 간단한 검사이며 완전한 URL 파서가
//!   아니다(IP 숫자 표기 변형, 사설 주소 구분 등은 하지 않는다).
//! * [`registrable_key`]: 신뢰 목록 키. 호스트 소문자 + 앞의 `www.` 하나 제거 + 끝 점 제거.
//!   **공개 접미사 목록(PSL)을 쓰지 않는다.** 그래서 "등록 가능한 도메인"으로 묶지 못하고
//!   호스트가 정확히 같을 때만 같은 사이트로 본다(`example.com` 과 `m.example.com`, `a.github.io` 와
//!   `b.github.io` 는 서로 다른 키). 안전한 쪽으로 틀리는 한계이고 불편하면 처음 보는 사이트로 물어볼 뿐이다.
//!   포트·스킴은 키에 넣지 않는다(`http://a.com` 과 `https://a.com:8443` 은 같은 키).
//! * 메시지 본문 파서/생성기와 중복 방지([`HandoffDedup`]), 위를 합친 [`evaluate`].

use crate::error::ErrorCode;
use crate::json;
use crate::util::uuid_to_bytes;
use serde::{Deserialize, Serialize};
use std::collections::VecDeque;

/// URL 최대 길이(바이트, 규격 2.5의 4 KiB).
pub const MAX_URL_BYTES: usize = 4096;
/// `title` 최대 글자 수. 넘으면 잘라낸다.
pub const MAX_TITLE_CHARS: usize = 300;
/// `app` 최대 글자 수(규격에 한도가 없어 정한 값, 넘으면 잘라냄).
pub const MAX_APP_CHARS: usize = 128;
/// 같은 URL이 다시 도착했을 때 한 번으로 보는 시간(ms).
pub const URL_DEDUP_WINDOW_MS: u64 = 60_000;
/// 기억하는 `handoff_id` 개수(넘으면 오래된 것부터 잊는다).
pub const ID_MEMORY: usize = 256;
/// 중계(inbox)에서 PAGE_HANDOFF의 만료까지 시간(ms): `exp` = 보낸 시각 + 5분(규격 6.3). ACK는 2분.
/// 받는 쪽은 `exp`가 지났으면 처리하지 않고 지운다.
pub const RELAY_TTL_MS: u64 = 300_000;
/// 중계에서 PAGE_HANDOFF_ACK의 만료까지 시간(ms).
pub const RELAY_ACK_TTL_MS: u64 = 120_000;

/// PAGE_HANDOFF_ACK의 `state` 값(규격 2.5). 필드가 없으면(옛 상대) `shown`만으로 해석한다.
pub mod ack_state {
    /// 열었다(`shown=true`).
    pub const OPENED: &str = "opened";
    /// 처음 보는 사이트라 확인 창을 띄우고 답을 기다린다(`shown=false`, 곧 `opened`/`dismissed`가 이어진다).
    pub const ASKED: &str = "asked";
    /// 사용자가 "열지 않기"를 골랐거나 대기에서 밀려났다(`shown=false`).
    pub const DISMISSED: &str = "dismissed";
    /// URL 검사 실패 또는 열기 실패(`shown=false`).
    pub const REJECTED: &str = "rejected";
    /// 60초 안 같은 URL이 다시 도착했다(`shown=true`).
    pub const DUPLICATE: &str = "duplicate";
    /// 받는 쪽이 이 기능을 꺼 두었다(`shown=false`).
    pub const DISABLED: &str = "disabled";
    pub const ALL: [&str; 6] = [OPENED, ASKED, DISMISSED, REJECTED, DUPLICATE, DISABLED];
}

/// URL 거부 사유. 코드 문자열은 세 플랫폼이 같이 쓴다.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum UrlReject {
    /// 빈 문자열.
    Empty,
    /// 4,096바이트 초과.
    TooLong,
    /// 제어문자(줄바꿈·탭·NUL 등), 눈에 안 보이는 서식 문자(제로폭·방향 전환), 경로·쿼리·프래그먼트의 역슬래시.
    ControlChar,
    /// 공백(스페이스, 유니코드 공백 포함). 앞뒤 공백도 거부하며 다듬지 않는다.
    Whitespace,
    /// http/https가 아니거나 `scheme://` 모양이 아님(`//evil`, `javascript:`, `file:`, `data:` 등).
    BadScheme,
    /// 호스트가 비어 있음(`http:///x`, `http://:80`).
    NoHost,
    /// `user:pass@` 같은 사용자정보 포함(권한부의 `@`).
    UserInfo,
    /// 호스트 모양이 잘못됨(허용 밖 문자, 빈 라벨, 길이 초과, 역슬래시, `%` 등).
    BadHost,
    /// 포트가 숫자 1~65535가 아님.
    BadPort,
}

impl UrlReject {
    /// 모든 사유.
    pub const ALL: [UrlReject; 9] = [
        UrlReject::Empty,
        UrlReject::TooLong,
        UrlReject::ControlChar,
        UrlReject::Whitespace,
        UrlReject::BadScheme,
        UrlReject::NoHost,
        UrlReject::UserInfo,
        UrlReject::BadHost,
        UrlReject::BadPort,
    ];

    /// 로그·시험용 안정 코드 문자열(URL 자체는 로그에 남기지 않는다, 10.2).
    pub fn code(self) -> &'static str {
        match self {
            UrlReject::Empty => "empty",
            UrlReject::TooLong => "too_long",
            UrlReject::ControlChar => "control_char",
            UrlReject::Whitespace => "whitespace",
            UrlReject::BadScheme => "bad_scheme",
            UrlReject::NoHost => "no_host",
            UrlReject::UserInfo => "user_info",
            UrlReject::BadHost => "bad_host",
            UrlReject::BadPort => "bad_port",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Scheme {
    Http,
    Https,
}

/// 검사를 통과한 URL.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ValidUrl {
    /// 받은 문자열 그대로(여는 쪽은 이 값을 연다. 다시 쓰거나 다듬지 않는다).
    pub url: String,
    pub scheme: Scheme,
    /// 소문자 호스트. 끝 점은 제거. IPv6는 대괄호 포함. IDN은 punycode로 바꾸지 않고 받은 그대로(소문자만).
    pub host: String,
    pub port: Option<u16>,
    /// 호스트에 ASCII가 아닌 글자가 있음. 비슷한 글자로 속이는 주소일 수 있으니 확인 창에서 호스트를
    /// 눈에 띄게 보여 주도록 알리는 표시다(규격 밖 보조 정보).
    pub host_non_ascii: bool,
}

impl ValidUrl {
    /// 신뢰 목록 키([`registrable_key`]).
    pub fn trust_key(&self) -> String {
        registrable_key(&self.host)
    }
}

fn is_invisible_format(c: char) -> bool {
    matches!(c,
        '\u{200B}'..='\u{200F}' | '\u{202A}'..='\u{202E}' | '\u{2060}'..='\u{2064}'
        | '\u{2066}'..='\u{2069}' | '\u{FEFF}' | '\u{00AD}')
}

/// 도착한 URL을 검사한다. 검사 순서(플랫폼이 같은 사유를 내도록 고정):
/// 길이 -> 빈 문자열 -> 제어문자 -> 공백 -> 스킴 -> 권한부(역슬래시·`@`·호스트·포트).
pub fn validate_url(input: &str) -> Result<ValidUrl, UrlReject> {
    if input.len() > MAX_URL_BYTES {
        return Err(UrlReject::TooLong);
    }
    if input.is_empty() {
        return Err(UrlReject::Empty);
    }
    if input
        .chars()
        .any(|c| c.is_control() || is_invisible_format(c))
    {
        return Err(UrlReject::ControlChar);
    }
    if input.chars().any(char::is_whitespace) {
        return Err(UrlReject::Whitespace);
    }
    let (scheme, rest) = split_scheme(input)?;
    let end = rest.find(['/', '?', '#']).unwrap_or(rest.len());
    let authority = &rest[..end];
    if authority.contains('\\') {
        return Err(UrlReject::BadHost);
    }
    // 경로·쿼리·프래그먼트의 역슬래시도 거부(브라우저가 `/`로 바꿔 읽어 호스트가 달라질 수 있다).
    if rest[end..].contains('\\') {
        return Err(UrlReject::ControlChar);
    }
    // 큰따옴표도 거부(Windows `rundll32` 인자 해석에서 인자가 갈라질 수 있다). 호스트 자리의 `"`는 bad_host.
    if rest[end..].contains('"') {
        return Err(UrlReject::ControlChar);
    }
    if authority.contains('@') {
        return Err(UrlReject::UserInfo);
    }
    let (host_raw, port_raw) = split_host_port(authority)?;
    if host_raw.is_empty() {
        return Err(UrlReject::NoHost);
    }
    let host = normalize_host(host_raw)?;
    let port = match port_raw {
        None => None,
        Some(p) => Some(parse_port(p)?),
    };
    let host_non_ascii = !host.is_ascii();
    Ok(ValidUrl {
        url: input.to_string(),
        scheme,
        host,
        port,
        host_non_ascii,
    })
}

fn split_scheme(s: &str) -> Result<(Scheme, &str), UrlReject> {
    let colon = s.find(':').ok_or(UrlReject::BadScheme)?;
    let scheme = if s[..colon].eq_ignore_ascii_case("http") {
        Scheme::Http
    } else if s[..colon].eq_ignore_ascii_case("https") {
        Scheme::Https
    } else {
        return Err(UrlReject::BadScheme);
    };
    let rest = s[colon + 1..]
        .strip_prefix("//")
        .ok_or(UrlReject::BadScheme)?;
    Ok((scheme, rest))
}

/// 권한부 -> (호스트, 포트 문자열). 대괄호 IPv6 지원.
fn split_host_port(a: &str) -> Result<(&str, Option<&str>), UrlReject> {
    if let Some(inner) = a.strip_prefix('[') {
        let close = inner.find(']').ok_or(UrlReject::BadHost)?;
        let host = &a[..close + 2]; // '[' + inner[..close] + ']'
        let after = &inner[close + 1..];
        return match after {
            "" => Ok((host, None)),
            _ => match after.strip_prefix(':') {
                Some(p) => Ok((host, Some(p))),
                None => Err(UrlReject::BadHost),
            },
        };
    }
    match a.find(':') {
        None => Ok((a, None)),
        Some(i) => Ok((&a[..i], Some(&a[i + 1..]))),
    }
}

fn parse_port(p: &str) -> Result<u16, UrlReject> {
    if p.is_empty() || p.len() > 5 || !p.bytes().all(|b| b.is_ascii_digit()) {
        return Err(UrlReject::BadPort);
    }
    match p.parse::<u32>() {
        Ok(n) if (1..=65535).contains(&n) => Ok(n as u16),
        _ => Err(UrlReject::BadPort),
    }
}

fn normalize_host(h: &str) -> Result<String, UrlReject> {
    if h.starts_with('[') {
        let inner = &h[1..h.len() - 1];
        let ok = !inner.is_empty()
            && inner.contains(':')
            && inner
                .bytes()
                .all(|b| b.is_ascii_hexdigit() || b == b':' || b == b'.');
        return if ok {
            Ok(h.to_ascii_lowercase())
        } else {
            Err(UrlReject::BadHost)
        };
    }
    let h = h.strip_suffix('.').unwrap_or(h);
    if h.is_empty() || h.len() > 253 {
        return Err(UrlReject::BadHost);
    }
    let lower = h.to_lowercase();
    for label in lower.split('.') {
        if label.is_empty()
            || label.chars().count() > 63
            || label.starts_with('-')
            || label.ends_with('-')
        {
            return Err(UrlReject::BadHost);
        }
        let ok = label.chars().all(|c| {
            if c.is_ascii() {
                c.is_ascii_alphanumeric() || c == '-' || c == '_'
            } else {
                c.is_alphanumeric()
            }
        });
        if !ok {
            return Err(UrlReject::BadHost);
        }
    }
    Ok(lower)
}

/// 신뢰 목록 키. 소문자, 끝 점 하나 제거, 앞의 `www.` 하나 제거(나머지가 비면 그대로). 공개 접미사
/// 목록은 쓰지 않는다(모듈 설명의 한계 참고). 이미 정규화된 호스트가 아니어도 안전하게 같은 규칙을 적용한다.
pub fn registrable_key(host: &str) -> String {
    let h = host.to_lowercase();
    let h = h.strip_suffix('.').unwrap_or(&h);
    match h.strip_prefix("www.") {
        Some(rest) if !rest.is_empty() => rest.to_string(),
        _ => h.to_string(),
    }
}

/// 신뢰 목록(받는 기기 로컬 전용, 동기화하지 않음)에 이 URL의 키가 있고, **https이며 기본 포트(생략
/// 또는 443)일 때만** true. http나 다른 포트는 목록에 있어도 false(확인 카드를 띄운다). 비ASCII 호스트는
/// 서버 쪽 방어로 "항상 열기" 대상이 되지 않지만, 목록에 이미 있어도 여기서는 키 비교만 한다.
pub fn is_trusted<S: AsRef<str>>(url: &ValidUrl, trusted: &[S]) -> bool {
    if url.scheme != Scheme::Https || !matches!(url.port, None | Some(443)) {
        return false;
    }
    let key = url.trust_key();
    trusted.iter().any(|t| registrable_key(t.as_ref()) == key)
}

// ---------------------------------------------------------------- 메시지 본문

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum HandoffSource {
    ShareButton,
    QuickTile,
    AutoAccessibility,
    AutoBrowserRead,
}

/// PAGE_HANDOFF 본문. `url`은 검사 전 문자열이다([`PageHandoff::validate`]).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PageHandoff {
    pub handoff_id: String,
    pub url: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub title: Option<String>,
    pub source: HandoffSource,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub app: Option<String>,
}

/// PAGE_HANDOFF_ACK 본문. `state`는 선택(없으면 `shown`으로만 해석). 모르는 문자열도 그대로 둔다.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PageHandoffAck {
    pub handoff_id: String,
    pub shown: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub state: Option<String>,
}

/// 글자 수로 자르고 제어문자는 공백으로 바꾼다(표시용 문자열).
fn clean_text(s: &str, max_chars: usize) -> String {
    s.chars()
        .take(max_chars)
        .map(|c| if c.is_control() { ' ' } else { c })
        .collect()
}

impl PageHandoff {
    /// 본문 바이트 -> 메시지. 중복 키·형식 오류 `Malformed`, 필수 필드 없음 `MissingField`,
    /// `handoff_id`가 UUID가 아니거나 `source`를 모르면 `Malformed`. `title`은 300자, `app`은 128자로 자르고
    /// 제어문자를 공백으로 바꾼다. **URL은 여기서 검사하지 않는다**(거부해도 ACK `shown=false`를 보내야 하므로).
    pub fn parse(payload: &[u8]) -> Result<PageHandoff, ErrorCode> {
        let mut m: PageHandoff = json::decode(payload)?;
        let id = uuid_to_bytes(&m.handoff_id).ok_or(ErrorCode::Malformed)?;
        m.handoff_id = crate::util::uuid_to_string(&id);
        m.title = m.title.map(|t| clean_text(&t, MAX_TITLE_CHARS));
        m.app = m.app.map(|a| clean_text(&a, MAX_APP_CHARS));
        Ok(m)
    }

    /// 보낼 본문. 보내기 전 URL 검사에 실패하면 `Malformed`(보내는 쪽이 먼저 걸러야 한다).
    pub fn encode(&self) -> Result<Vec<u8>, ErrorCode> {
        let id = uuid_to_bytes(&self.handoff_id).ok_or(ErrorCode::Malformed)?;
        validate_url(&self.url).map_err(|_| ErrorCode::Malformed)?;
        let m = PageHandoff {
            handoff_id: crate::util::uuid_to_string(&id),
            url: self.url.clone(),
            title: self
                .title
                .as_deref()
                .map(|t| clean_text(t, MAX_TITLE_CHARS)),
            source: self.source,
            app: self.app.as_deref().map(|a| clean_text(a, MAX_APP_CHARS)),
        };
        serde_json::to_vec(&m).map_err(|_| ErrorCode::Internal)
    }

    pub fn validate(&self) -> Result<ValidUrl, UrlReject> {
        validate_url(&self.url)
    }

    /// 이 도착에 대한 ACK. `state`는 [`ack_state`]의 값.
    pub fn ack(&self, shown: bool, state: &str) -> PageHandoffAck {
        PageHandoffAck {
            handoff_id: self.handoff_id.clone(),
            shown,
            state: Some(state.to_string()),
        }
    }
}

impl PageHandoffAck {
    pub fn parse(payload: &[u8]) -> Result<PageHandoffAck, ErrorCode> {
        let mut m: PageHandoffAck = json::decode(payload)?;
        let id = uuid_to_bytes(&m.handoff_id).ok_or(ErrorCode::Malformed)?;
        m.handoff_id = crate::util::uuid_to_string(&id);
        Ok(m)
    }

    pub fn encode(&self) -> Result<Vec<u8>, ErrorCode> {
        let id = uuid_to_bytes(&self.handoff_id).ok_or(ErrorCode::Malformed)?;
        let m = PageHandoffAck {
            handoff_id: crate::util::uuid_to_string(&id),
            shown: self.shown,
            state: self.state.clone(),
        };
        serde_json::to_vec(&m).map_err(|_| ErrorCode::Internal)
    }
}

// ---------------------------------------------------------------- 중복 방지

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DedupVerdict {
    New,
    /// 같은 `handoff_id`를 이미 처리함. 아무것도 하지 않는다(ACK도 다시 보내지 않는다).
    DuplicateId,
    /// 60초 안에 같은 URL이 (다른 id로) 다시 옴. 열지 않고 알리지 않는다.
    DuplicateUrl,
}

/// 받는 기기가 메모리에만 두는 중복 기록(재시작하면 비워짐).
#[derive(Debug, Default)]
pub struct HandoffDedup {
    ids: VecDeque<String>,
    urls: VecDeque<(String, u64)>,
}

impl HandoffDedup {
    pub fn new() -> Self {
        Self::default()
    }

    /// **URL 검사를 통과한 도착**에만 부른다(거부된 것은 기록하지 않는다). `now_ms`는 호출 측 단조
    /// 시각. 새 것이면 기록한다. URL 비교는 받은 문자열 그대로(대소문자·`#` 포함) 정확히 같을 때만 같다.
    pub fn check(&mut self, handoff_id: &str, url: &str, now_ms: u64) -> DedupVerdict {
        if self.ids.iter().any(|i| i == handoff_id) {
            return DedupVerdict::DuplicateId;
        }
        self.remember_id(handoff_id);
        self.urls
            .retain(|(_, t)| now_ms.saturating_sub(*t) < URL_DEDUP_WINDOW_MS);
        if self.urls.iter().any(|(u, _)| u == url) {
            return DedupVerdict::DuplicateUrl;
        }
        self.urls.push_back((url.to_string(), now_ms));
        DedupVerdict::New
    }

    fn remember_id(&mut self, id: &str) {
        if self.ids.len() >= ID_MEMORY {
            self.ids.pop_front();
        }
        self.ids.push_back(id.to_string());
    }
}

// ---------------------------------------------------------------- 종합 판단

/// 도착한 PAGE_HANDOFF에 대한 처리 결정.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum HandoffDecision {
    /// URL 거부. 열지 않고 `ack`(shown=false, state=rejected)를 보낸다.
    Reject {
        reason: UrlReject,
        ack: PageHandoffAck,
    },
    /// 같은 id 재도착. 아무것도 하지 않는다.
    DuplicateId,
    /// 60초 안 같은 URL. 열지 않고 `ack`(shown=true, state=duplicate)만 보낸다.
    DuplicateUrl { ack: PageHandoffAck },
    /// 신뢰 목록의 사이트: 바로 연다. 연 뒤 `ack(true, opened)`, 열기 실패면 `ack(false, rejected)`.
    OpenNow { url: ValidUrl },
    /// 처음 보는 사이트: 확인 창을 띄우고 **즉시** `ack`(shown=false, state=asked)를 보낸다. 사용자가
    /// 고르면 두 번째 ACK: 열었으면 (true, opened), "열지 않기"면 (false, dismissed), 열기 실패면
    /// (false, rejected).
    AskUser { url: ValidUrl, ack: PageHandoffAck },
}

/// 검사 -> 중복 -> 신뢰 순으로 판단한다. `trusted`는 이 기기 로컬 신뢰 목록(키 또는 호스트 문자열).
pub fn evaluate<S: AsRef<str>>(
    msg: &PageHandoff,
    trusted: &[S],
    dedup: &mut HandoffDedup,
    now_ms: u64,
) -> HandoffDecision {
    let url = match msg.validate() {
        Ok(u) => u,
        Err(reason) => {
            return HandoffDecision::Reject {
                reason,
                ack: msg.ack(false, ack_state::REJECTED),
            }
        }
    };
    match dedup.check(&msg.handoff_id, &msg.url, now_ms) {
        DedupVerdict::DuplicateId => HandoffDecision::DuplicateId,
        DedupVerdict::DuplicateUrl => HandoffDecision::DuplicateUrl {
            ack: msg.ack(true, ack_state::DUPLICATE),
        },
        DedupVerdict::New => {
            if is_trusted(&url, trusted) {
                HandoffDecision::OpenNow { url }
            } else {
                HandoffDecision::AskUser {
                    url,
                    ack: msg.ack(false, ack_state::ASKED),
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const ID: &str = "123e4567-e89b-42d3-a456-426614174000";
    const ID2: &str = "223e4567-e89b-42d3-a456-426614174000";

    fn rej(s: &str) -> UrlReject {
        validate_url(s).unwrap_err()
    }

    #[test]
    fn valid_basic() {
        let v = validate_url("https://Example.COM/a?b=1#c").unwrap();
        assert_eq!(v.host, "example.com");
        assert_eq!(v.scheme, Scheme::Https);
        assert_eq!(v.port, None);
        assert_eq!(v.url, "https://Example.COM/a?b=1#c");
        assert!(!v.host_non_ascii);
        let v = validate_url("HTTP://a.b:8080").unwrap();
        assert_eq!((v.scheme, v.port), (Scheme::Http, Some(8080)));
        assert!(validate_url("hTtPs://x.co?q=1").is_ok());
        assert!(validate_url("http://a.com#f").is_ok());
    }

    #[test]
    fn attack_schemes() {
        for s in [
            "javascript:alert(1)",
            "JAVASCRIPT://x",
            "file:///etc/passwd",
            "data:text/html,<b>",
            "ftp://a.com",
            "//evil.com/x",
            "evil.com",
            "http:evil.com",
            "http:/evil.com",
            "http//evil.com",
            "httpx://a.com",
            "ws://a.com",
            "intent://x#Intent;end",
            ":",
            "://a.com",
            "mailto:a@b.com",
        ] {
            assert_eq!(rej(s), UrlReject::BadScheme, "{s}");
        }
    }

    #[test]
    fn userinfo() {
        for s in [
            "http://a@b.com",
            "http://user:pass@b.com/",
            "https://good.com@evil.com",
            "http://:@b.com",
            "http://@b.com",
        ] {
            assert_eq!(rej(s), UrlReject::UserInfo, "{s}");
        }
        // 경로·쿼리의 @ 는 사용자정보가 아니다.
        assert!(validate_url("http://b.com/@x").is_ok());
        assert!(validate_url("http://b.com/?u=a@b").is_ok());
        assert!(validate_url("http://b.com#a@b").is_ok());
    }

    #[test]
    fn control_and_whitespace() {
        assert_eq!(rej("http://a.com/\n"), UrlReject::ControlChar);
        assert_eq!(rej("http://a.com/\r\nHost: x"), UrlReject::ControlChar);
        assert_eq!(rej("http://a.com/\t"), UrlReject::ControlChar);
        assert_eq!(rej("http://a.com/\0"), UrlReject::ControlChar);
        assert_eq!(rej("http://a.com/\u{7f}"), UrlReject::ControlChar);
        assert_eq!(rej("http://a.com/\u{85}"), UrlReject::ControlChar);
        assert_eq!(rej("http://a.com/\u{202e}x"), UrlReject::ControlChar);
        assert_eq!(rej("http://a.com/\u{200b}"), UrlReject::ControlChar);
        // 눈에 안 보이는 서식 문자 전체(규격 2.5 거부 목록)
        for c in ('\u{200B}'..='\u{200F}')
            .chain('\u{202A}'..='\u{202E}')
            .chain('\u{2060}'..='\u{2064}')
            .chain('\u{2066}'..='\u{2069}')
            .chain(['\u{FEFF}'])
        {
            assert_eq!(rej(&format!("http://a.com/{c}")), UrlReject::ControlChar);
            assert_eq!(rej(&format!("http://a{c}.com/")), UrlReject::ControlChar);
        }
        // 역슬래시: 호스트 쪽은 bad_host, 경로·쿼리·프래그먼트는 control_char
        assert_eq!(rej("http://a.com/\\evil"), UrlReject::ControlChar);
        assert_eq!(rej("http://a.com/?q=\\"), UrlReject::ControlChar);
        assert_eq!(rej("http://a.com#\\x"), UrlReject::ControlChar);
        assert_eq!(rej("http://a.com\\evil/"), UrlReject::BadHost);
        assert_eq!(rej("http://a.com/x y"), UrlReject::Whitespace);
        assert_eq!(rej(" http://a.com"), UrlReject::Whitespace);
        assert_eq!(rej("http://a.com "), UrlReject::Whitespace);
        assert_eq!(rej("http://a.com/\u{3000}"), UrlReject::Whitespace);
        assert_eq!(rej("http://a.com/\u{a0}"), UrlReject::Whitespace);
    }

    /// 세 플랫폼이 같이 쓰는 승인·거부 표(노트북 시험과 폰 시험이 같은 입력·같은 코드를 쓴다).
    #[test]
    fn shared_validation_table() {
        let long_ok = format!("https://example.com/{}", "a".repeat(MAX_URL_BYTES - 20));
        let too_long = format!("https://example.com/{}", "a".repeat(MAX_URL_BYTES));
        let ok: &[(&str, &str)] = &[
            ("https://example.com", "example.com"),
            ("http://Example.COM/path?q=1&r=2#x", "example.com"),
            ("HTTPS://WWW.Example.com./a", "example.com"),
            ("https://sub.example.com:8443/x", "sub.example.com"),
            ("https://192.168.0.5:3000/", "192.168.0.5"),
            ("https://[::1]:8080/x", "[::1]"),
            ("https://한글.example/경로", "한글.example"),
            ("https://example.com/a%20b", "example.com"),
            ("https://www/", "www"),
            (&long_ok, "example.com"),
        ];
        for (u, k) in ok {
            let v = validate_url(u).unwrap_or_else(|e| panic!("{u}: {e:?}"));
            assert_eq!(v.trust_key(), *k, "{u}");
            assert_eq!(v.url, *u);
        }
        let bad: &[(&str, &str)] = &[
            ("", "empty"),
            ("ftp://example.com", "bad_scheme"),
            ("javascript:alert(1)", "bad_scheme"),
            ("file:///etc/passwd", "bad_scheme"),
            ("data:text/html,hi", "bad_scheme"),
            ("intent://x#Intent;end", "bad_scheme"),
            ("//example.com", "bad_scheme"),
            ("example.com", "bad_scheme"),
            ("http:/example.com", "bad_scheme"),
            ("https://user:pw@example.com/", "user_info"),
            ("https://user@example.com/", "user_info"),
            ("https://example.com@evil.com/", "user_info"),
            ("https://", "no_host"),
            ("https:///path", "no_host"),
            ("https://:80/", "no_host"),
            ("https://exa mple.com/", "whitespace"),
            (" https://example.com", "whitespace"),
            ("https://example.com/\n", "control_char"),
            ("https://example.com/\t", "control_char"),
            ("https://example.com/\0", "control_char"),
            ("https://example.com/\u{7f}", "control_char"),
            ("https://example.com/\u{202e}evil", "control_char"),
            ("https://exa\u{200b}mple.com/", "control_char"),
            ("https://example.com\\@evil.com/", "bad_host"),
            ("https://example.com/\\x", "control_char"),
            ("https://example.com/a\\b", "control_char"),
            ("https://example.com/?q=a\\b", "control_char"),
            ("https://example.com/#a\\b", "control_char"),
            ("https://example.com/a\"b", "control_char"),
            ("https://example.com/?q=\"x\"", "control_char"),
            ("https://example.com/#\"", "control_char"),
            ("https://exa\"mple.com/", "bad_host"),
            ("https://exa%6Dple.com/", "bad_host"),
            ("https://exa_mple$.com/", "bad_host"),
            ("https://example.com:99999/", "bad_port"),
            ("https://example.com:80a/", "bad_port"),
            ("https://[::1/", "bad_host"),
            ("https://[zz]/", "bad_host"),
            ("https://[::1]x/", "bad_host"),
            (&too_long, "too_long"),
        ];
        for (u, code) in bad {
            let shown: String = u.chars().take(60).collect();
            assert_eq!(rej(u).code(), *code, "{shown}");
        }
    }

    #[test]
    fn length_limits() {
        assert_eq!(rej(""), UrlReject::Empty);
        let prefix = "http://a.com/";
        let ok = format!("{prefix}{}", "a".repeat(MAX_URL_BYTES - prefix.len()));
        assert_eq!(ok.len(), 4096);
        assert!(validate_url(&ok).is_ok());
        assert_eq!(rej(&format!("{ok}a")), UrlReject::TooLong);
        // 바이트 기준: 한글 3바이트
        let kr = format!("{prefix}{}", "가".repeat(1361)); // 13 + 4083 = 4096
        assert_eq!(kr.len(), 4096);
        assert!(validate_url(&kr).is_ok());
        let kr2 = format!("{prefix}{}", "가".repeat(1362));
        assert_eq!(rej(&kr2), UrlReject::TooLong);
        assert_eq!(rej(&"x".repeat(1_000_000)), UrlReject::TooLong);
    }

    #[test]
    fn hosts() {
        assert_eq!(rej("http://"), UrlReject::NoHost);
        assert_eq!(rej("http:///x"), UrlReject::NoHost);
        assert_eq!(rej("http://:80/"), UrlReject::NoHost);
        assert_eq!(rej("http://?a"), UrlReject::NoHost);
        assert_eq!(rej("http://a..com"), UrlReject::BadHost);
        assert_eq!(rej("http://.a.com"), UrlReject::BadHost);
        assert_eq!(rej("http://-a.com"), UrlReject::BadHost);
        assert_eq!(rej("http://a-.com"), UrlReject::BadHost);
        assert_eq!(rej("http://a.com.."), UrlReject::BadHost);
        assert_eq!(rej("http://a%2ecom"), UrlReject::BadHost);
        assert_eq!(rej("http://a.com\\@evil.com"), UrlReject::BadHost);
        assert_eq!(rej("http://a.com\\evil.com/"), UrlReject::BadHost);
        assert_eq!(rej("http://a<b>.com"), UrlReject::BadHost);
        assert_eq!(rej("http://a\"b.com"), UrlReject::BadHost);
        assert_eq!(rej("http://[::1"), UrlReject::BadHost);
        assert_eq!(rej("http://[zz]/"), UrlReject::BadHost);
        assert_eq!(rej("http://[]/"), UrlReject::BadHost);
        assert_eq!(rej("http://[::1]x/"), UrlReject::BadHost);
        assert_eq!(
            rej(&format!("http://{}.com", "a".repeat(64))),
            UrlReject::BadHost
        );
        assert!(validate_url(&format!("http://{}.com", "a".repeat(63))).is_ok());
        let long = format!("http://{}", vec!["a".repeat(60); 5].join("."));
        assert_eq!(rej(&long), UrlReject::BadHost);
        // 점 하나 끝은 허용하고 지운다.
        assert_eq!(validate_url("http://A.com./").unwrap().host, "a.com");
        assert_eq!(
            validate_url("http://localhost:3000/").unwrap().host,
            "localhost"
        );
        assert_eq!(
            validate_url("http://192.168.0.1/").unwrap().host,
            "192.168.0.1"
        );
        assert_eq!(validate_url("http://[::1]:8080/x").unwrap().host, "[::1]");
        assert_eq!(
            validate_url("http://[2001:DB8::1]/").unwrap().host,
            "[2001:db8::1]"
        );
        assert_eq!(
            validate_url("http://my_host.example/").unwrap().host,
            "my_host.example"
        );
    }

    #[test]
    fn ports() {
        assert_eq!(rej("http://a.com:/"), UrlReject::BadPort);
        assert_eq!(rej("http://a.com:0/"), UrlReject::BadPort);
        assert_eq!(rej("http://a.com:65536/"), UrlReject::BadPort);
        assert_eq!(rej("http://a.com:99999999999/"), UrlReject::BadPort);
        assert_eq!(rej("http://a.com:8o/"), UrlReject::BadPort);
        assert_eq!(rej("http://a.com:-1/"), UrlReject::BadPort);
        assert_eq!(rej("http://a.com:1:2/"), UrlReject::BadPort);
        assert_eq!(
            validate_url("http://a.com:65535").unwrap().port,
            Some(65535)
        );
        assert_eq!(validate_url("http://a.com:1").unwrap().port, Some(1));
        assert_eq!(validate_url("http://a.com:00080").unwrap().port, Some(80));
    }

    #[test]
    fn unicode_hosts() {
        let v = validate_url("https://한글.도메인/경로").unwrap();
        assert_eq!(v.host, "한글.도메인");
        assert!(v.host_non_ascii);
        // 대문자 유니코드는 소문자화
        assert_eq!(validate_url("http://ÄPFEL.de").unwrap().host, "äpfel.de");
        // punycode 형태는 그대로(변환하지 않음)
        let p = validate_url("http://xn--bcher-kva.example").unwrap();
        assert_eq!(p.host, "xn--bcher-kva.example");
        assert!(!p.host_non_ascii);
        // 유니코드 점·기호·이모지는 호스트에 못 쓴다
        assert_eq!(rej("http://a\u{3002}com"), UrlReject::BadHost);
        assert_eq!(rej("http://a\u{ff0f}b.com"), UrlReject::BadHost);
        assert_eq!(rej("http://😀.com"), UrlReject::BadHost);
        // 경로의 유니코드는 허용
        assert!(validate_url("http://a.com/한글?q=가").is_ok());
    }

    #[test]
    fn registrable_keys() {
        assert_eq!(registrable_key("WWW.Example.COM"), "example.com");
        assert_eq!(registrable_key("example.com."), "example.com");
        assert_eq!(registrable_key("www.www.example.com"), "www.example.com");
        assert_eq!(registrable_key("www."), "www");
        assert_eq!(registrable_key("www"), "www");
        assert_eq!(registrable_key("m.example.com"), "m.example.com");
        assert_eq!(registrable_key("[::1]"), "[::1]");
        assert_eq!(registrable_key(""), "");
        assert_eq!(
            validate_url("http://www.a.com:81/").unwrap().trust_key(),
            "a.com"
        );
    }

    #[test]
    fn trusted_matching() {
        let u = validate_url("https://www.Example.com/x").unwrap();
        assert!(is_trusted(&u, &["example.com"]));
        assert!(is_trusted(&u, &["WWW.EXAMPLE.COM".to_string()]));
        assert!(!is_trusted(
            &u,
            &["m.example.com", "evil-example.com", "example.com.evil.net"]
        ));
        assert!(!is_trusted::<&str>(&u, &[]));
        // 하위 도메인은 자동 신뢰되지 않는다(PSL 없음, 정확히 같은 호스트만)
        let sub = validate_url("https://a.example.com/").unwrap();
        assert!(!is_trusted(&sub, &["example.com"]));
        // https + 기본 포트(생략/443)일 때만 신뢰. http·다른 포트는 목록에 있어도 false.
        let t = ["example.com"];
        assert!(is_trusted(
            &validate_url("https://example.com:443/").unwrap(),
            &t
        ));
        assert!(!is_trusted(
            &validate_url("http://example.com/").unwrap(),
            &t
        ));
        assert!(!is_trusted(
            &validate_url("http://example.com:443/").unwrap(),
            &t
        ));
        assert!(!is_trusted(
            &validate_url("https://example.com:8443/").unwrap(),
            &t
        ));
        assert!(!is_trusted(
            &validate_url("https://example.com:80/").unwrap(),
            &t
        ));
    }

    #[test]
    fn double_quote_rejected_in_path_query_fragment() {
        assert_eq!(rej("https://a.com/x\"y"), UrlReject::ControlChar);
        assert_eq!(rej("https://a.com?q=\"1"), UrlReject::ControlChar);
        assert_eq!(rej("https://a.com#\""), UrlReject::ControlChar);
        assert_eq!(rej("https://a\".com/"), UrlReject::BadHost);
    }

    fn body(url: &str) -> String {
        format!(
            r#"{{"handoff_id":"{ID}","url":{},"source":"share_button"}}"#,
            serde_json::to_string(url).unwrap()
        )
    }

    #[test]
    fn parse_message() {
        let m = PageHandoff::parse(
            format!(
                r#"{{"handoff_id":"{}","url":"https://a.com","title":"제목","source":"auto_browser_read","app":"Chrome","extra":1}}"#,
                ID.to_uppercase()
            )
            .as_bytes(),
        )
        .unwrap();
        assert_eq!(m.handoff_id, ID);
        assert_eq!(m.title.as_deref(), Some("제목"));
        assert_eq!(m.source, HandoffSource::AutoBrowserRead);
        assert_eq!(m.app.as_deref(), Some("Chrome"));
        for (s, e) in [
            ("share_button", HandoffSource::ShareButton),
            ("quick_tile", HandoffSource::QuickTile),
            ("auto_accessibility", HandoffSource::AutoAccessibility),
        ] {
            let b = format!(r#"{{"handoff_id":"{ID}","url":"http://a.b","source":"{s}"}}"#);
            assert_eq!(PageHandoff::parse(b.as_bytes()).unwrap().source, e);
        }
    }

    #[test]
    fn parse_errors() {
        let p = |s: &str| PageHandoff::parse(s.as_bytes()).unwrap_err();
        assert_eq!(
            p(r#"{"url":"http://a.b","source":"quick_tile"}"#),
            ErrorCode::MissingField
        );
        assert_eq!(
            p(&format!(r#"{{"handoff_id":"{ID}","source":"quick_tile"}}"#)),
            ErrorCode::MissingField
        );
        assert_eq!(
            p(&format!(r#"{{"handoff_id":"{ID}","url":"http://a.b"}}"#)),
            ErrorCode::MissingField
        );
        assert_eq!(
            p(r#"{"handoff_id":"zz","url":"http://a.b","source":"quick_tile"}"#),
            ErrorCode::Malformed
        );
        assert_eq!(
            p(&format!(
                r#"{{"handoff_id":"{ID}","url":"http://a.b","source":"other"}}"#
            )),
            ErrorCode::Malformed
        );
        assert_eq!(
            p(&format!(
                r#"{{"handoff_id":"{ID}","url":5,"source":"quick_tile"}}"#
            )),
            ErrorCode::Malformed
        );
        assert_eq!(
            p(&format!(
                r#"{{"handoff_id":"{ID}","url":"a","url":"b","source":"quick_tile"}}"#
            )),
            ErrorCode::Malformed
        );
        assert_eq!(p("[]"), ErrorCode::Malformed);
        assert_eq!(p("not json"), ErrorCode::Malformed);
    }

    #[test]
    fn parse_keeps_bad_url_for_ack() {
        // URL이 나빠도 파싱은 성공해야 ACK shown=false를 보낼 수 있다.
        let m = PageHandoff::parse(body("javascript:alert(1)").as_bytes()).unwrap();
        assert_eq!(m.validate().unwrap_err(), UrlReject::BadScheme);
        let a = m.ack(false, ack_state::REJECTED);
        assert!(!a.shown);
        assert_eq!(a.state.as_deref(), Some("rejected"));
    }

    #[test]
    fn title_truncation() {
        let t = "가".repeat(301);
        let b = format!(
            r#"{{"handoff_id":"{ID}","url":"http://a.b","title":"{t}","source":"quick_tile"}}"#
        );
        let m = PageHandoff::parse(b.as_bytes()).unwrap();
        assert_eq!(m.title.unwrap().chars().count(), 300);
        let t = "x".repeat(300);
        let b = format!(
            r#"{{"handoff_id":"{ID}","url":"http://a.b","title":"{t}","source":"quick_tile"}}"#
        );
        assert_eq!(
            PageHandoff::parse(b.as_bytes())
                .unwrap()
                .title
                .unwrap()
                .len(),
            300
        );
        // 이모지(서로게이트 쌍 필요 글자)도 글자 단위로 자른다
        let t = "😀".repeat(400);
        let b = format!(
            r#"{{"handoff_id":"{ID}","url":"http://a.b","title":"{t}","source":"quick_tile"}}"#
        );
        assert_eq!(
            PageHandoff::parse(b.as_bytes())
                .unwrap()
                .title
                .unwrap()
                .chars()
                .count(),
            300
        );
        // 제어문자는 공백으로
        let b = format!(
            r#"{{"handoff_id":"{ID}","url":"http://a.b","title":"a\nb\u0000c","source":"quick_tile","app":"x\ty"}}"#
        );
        let m = PageHandoff::parse(b.as_bytes()).unwrap();
        assert_eq!(m.title.as_deref(), Some("a b c"));
        assert_eq!(m.app.as_deref(), Some("x y"));
    }

    #[test]
    fn encode_roundtrip() {
        let m = PageHandoff {
            handoff_id: ID.to_uppercase(),
            url: "https://a.com/x".into(),
            title: Some("t".repeat(400)),
            source: HandoffSource::QuickTile,
            app: None,
        };
        let bytes = m.encode().unwrap();
        let v: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(v["handoff_id"], ID);
        assert_eq!(v["source"], "quick_tile");
        assert!(v.get("app").is_none());
        let back = PageHandoff::parse(&bytes).unwrap();
        assert_eq!(back.title.unwrap().len(), 300);
        assert_eq!(back.url, "https://a.com/x");
        // 보내기 전 검사
        let bad = PageHandoff {
            url: "javascript:1".into(),
            ..m.clone()
        };
        assert_eq!(bad.encode().unwrap_err(), ErrorCode::Malformed);
        let bad = PageHandoff {
            handoff_id: "x".into(),
            ..m
        };
        assert_eq!(bad.encode().unwrap_err(), ErrorCode::Malformed);
    }

    #[test]
    fn ack_roundtrip() {
        let a = PageHandoffAck {
            handoff_id: ID.into(),
            shown: false,
            state: None,
        };
        let b = a.encode().unwrap();
        // state 없으면 필드를 싣지 않는다(옛 상대 호환).
        assert_eq!(
            String::from_utf8(b.clone()).unwrap(),
            format!(r#"{{"handoff_id":"{ID}","shown":false}}"#)
        );
        assert_eq!(PageHandoffAck::parse(&b).unwrap(), a);
        // state가 있으면 그대로 오간다. 모르는 문자열도 보존, 숫자 등 문자열이 아니면 Malformed.
        for st in ack_state::ALL.into_iter().chain(["future_state"]) {
            let a = PageHandoffAck {
                handoff_id: ID.into(),
                shown: st == "opened" || st == "duplicate",
                state: Some(st.into()),
            };
            let b = a.encode().unwrap();
            assert_eq!(PageHandoffAck::parse(&b).unwrap(), a, "{st}");
        }
        assert_eq!(
            PageHandoffAck::parse(
                format!(r#"{{"handoff_id":"{ID}","shown":true,"state":"opened"}}"#).as_bytes()
            )
            .unwrap()
            .state
            .as_deref(),
            Some("opened")
        );
        assert_eq!(
            PageHandoffAck::parse(
                format!(r#"{{"handoff_id":"{ID}","shown":true,"state":5}}"#).as_bytes()
            )
            .unwrap_err(),
            ErrorCode::Malformed
        );
        assert_eq!(
            PageHandoffAck::parse(
                format!(r#"{{"handoff_id":"{ID}","shown":true,"state":null}}"#).as_bytes()
            )
            .unwrap()
            .state,
            None
        );
        assert_eq!(
            PageHandoffAck::parse(br#"{"handoff_id":"x","shown":true}"#).unwrap_err(),
            ErrorCode::Malformed
        );
        assert_eq!(
            PageHandoffAck::parse(format!(r#"{{"handoff_id":"{ID}"}}"#).as_bytes()).unwrap_err(),
            ErrorCode::MissingField
        );
        assert_eq!(
            PageHandoffAck::parse(format!(r#"{{"handoff_id":"{ID}","shown":"yes"}}"#).as_bytes())
                .unwrap_err(),
            ErrorCode::Malformed
        );
    }

    #[test]
    fn dedup_rules() {
        let mut d = HandoffDedup::new();
        assert_eq!(d.check(ID, "http://a.com/", 1000), DedupVerdict::New);
        assert_eq!(
            d.check(ID, "http://other/", 1001),
            DedupVerdict::DuplicateId
        );
        assert_eq!(
            d.check(ID2, "http://a.com/", 60_999),
            DedupVerdict::DuplicateUrl
        );
        // 처음 도착 후 60초가 지나면 새 것
        let id3 = "323e4567-e89b-42d3-a456-426614174000";
        assert_eq!(d.check(id3, "http://a.com/", 61_000), DedupVerdict::New);
        // 중복 URL이었던 id도 기억한다
        assert_eq!(
            d.check(ID2, "http://zzz/", 61_001),
            DedupVerdict::DuplicateId
        );
        // URL 비교는 정확히 같을 때만
        let id4 = "423e4567-e89b-42d3-a456-426614174000";
        assert_eq!(d.check(id4, "http://a.com/#x", 61_002), DedupVerdict::New);
    }

    #[test]
    fn dedup_id_memory_is_bounded() {
        let mut d = HandoffDedup::new();
        for i in 0..(ID_MEMORY + 10) {
            let id = format!("00000000-0000-4000-8000-{i:012}");
            assert_eq!(
                d.check(&id, &format!("http://a.com/{i}"), i as u64 * 100_000),
                DedupVerdict::New
            );
        }
        assert!(d.ids.len() <= ID_MEMORY);
        // 가장 오래된 id는 잊혀 새 것으로 보이고, 최근 것은 기억한다
        let newest = format!("00000000-0000-4000-8000-{:012}", ID_MEMORY + 9);
        assert_eq!(
            d.check(&newest, "http://q/", 99_000_000_000),
            DedupVerdict::DuplicateId
        );
    }

    #[test]
    fn dedup_clock_backwards_is_safe() {
        let mut d = HandoffDedup::new();
        assert_eq!(d.check(ID, "http://a.com/", 10_000), DedupVerdict::New);
        assert_eq!(d.check(ID2, "http://a.com/", 5), DedupVerdict::DuplicateUrl);
    }

    fn msg(id: &str, url: &str) -> PageHandoff {
        PageHandoff {
            handoff_id: id.into(),
            url: url.into(),
            title: None,
            source: HandoffSource::ShareButton,
            app: None,
        }
    }

    #[test]
    fn evaluate_flow() {
        let mut d = HandoffDedup::new();
        let trusted = ["example.com"];
        match evaluate(&msg(ID, "https://www.example.com/p"), &trusted, &mut d, 0) {
            HandoffDecision::OpenNow { url } => assert_eq!(url.host, "www.example.com"),
            o => panic!("{o:?}"),
        }
        // 같은 id
        assert_eq!(
            evaluate(&msg(ID, "https://x.com/"), &trusted, &mut d, 1),
            HandoffDecision::DuplicateId
        );
        // 같은 URL, 다른 id
        match evaluate(&msg(ID2, "https://www.example.com/p"), &trusted, &mut d, 2) {
            HandoffDecision::DuplicateUrl { ack } => {
                assert!(ack.shown && ack.handoff_id == ID2);
                assert_eq!(ack.state.as_deref(), Some("duplicate"));
            }
            o => panic!("{o:?}"),
        }
        // 처음 보는 도메인
        let id3 = "323e4567-e89b-42d3-a456-426614174000";
        match evaluate(&msg(id3, "https://new.site/"), &trusted, &mut d, 3) {
            HandoffDecision::AskUser { url, ack } => {
                assert_eq!(url.host, "new.site");
                assert!(!ack.shown);
                assert_eq!(ack.state.as_deref(), Some("asked"));
                assert_eq!(ack.handoff_id, id3);
            }
            o => panic!("{o:?}"),
        }
        // 거부는 기록되지 않아 같은 id로 고쳐 보내면 처리된다
        let id4 = "423e4567-e89b-42d3-a456-426614174000";
        match evaluate(&msg(id4, "javascript:alert(1)"), &trusted, &mut d, 4) {
            HandoffDecision::Reject { reason, ack } => {
                assert_eq!(reason, UrlReject::BadScheme);
                assert!(!ack.shown);
                assert_eq!(ack.state.as_deref(), Some("rejected"));
                assert_eq!(ack.handoff_id, id4);
            }
            o => panic!("{o:?}"),
        }
        assert!(matches!(
            evaluate(&msg(id4, "https://example.com/"), &trusted, &mut d, 5),
            HandoffDecision::OpenNow { .. }
        ));
        // 빈 신뢰 목록
        let none: [&str; 0] = [];
        assert!(matches!(
            evaluate(
                &msg("523e4567-e89b-42d3-a456-426614174000", "http://a.b/"),
                &none,
                &mut d,
                6
            ),
            HandoffDecision::AskUser { .. }
        ));
    }

    #[test]
    fn reject_codes_are_unique() {
        let mut codes: Vec<_> = UrlReject::ALL.iter().map(|r| r.code()).collect();
        codes.sort_unstable();
        codes.dedup();
        assert_eq!(codes.len(), UrlReject::ALL.len());
    }

    #[test]
    fn never_panics_on_garbage() {
        let samples = [
            "http://[",
            "http://]",
            "http://[]:",
            "http://[::1]:",
            "http://[::1]:x",
            "https://:",
            "http://@",
            "http:////",
            "http://.",
            "http://..",
            "http://a:b:c",
            "http://\u{10ffff}",
            "http://é",
            "[",
            "http://[é]/",
            "http://é.com:é",
        ];
        for s in samples {
            let _ = validate_url(s);
        }
        for i in 0..2000u32 {
            let s: String = (0..(i % 20))
                .map(|k| char::from_u32(32 + (i * 31 + k * 17) % 3000).unwrap_or('x'))
                .collect();
            let _ = validate_url(&format!("http://{s}"));
        }
    }

    #[test]
    fn evaluate_trusted_http_or_port_asks() {
        let trusted = ["example.com"];
        for (n, u) in ["http://example.com/", "https://example.com:8443/"]
            .iter()
            .enumerate()
        {
            let id = format!("323e4567-e89b-42d3-a456-42661417400{n}");
            let mut d = HandoffDedup::new();
            assert!(matches!(
                evaluate(&msg(&id, u), &trusted, &mut d, 0),
                HandoffDecision::AskUser { .. }
            ));
        }
    }
}
