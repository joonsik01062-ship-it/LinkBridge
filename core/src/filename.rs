//! 파일명 검증·정규화(규격 5.7).

use crate::error::ErrorCode;
use std::collections::HashSet;
use unicode_normalization::UnicodeNormalization;

pub const MAX_NAME_BYTES: usize = 255;

const RESERVED: [&str; 22] = [
    "CON", "PRN", "AUX", "NUL", "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8",
    "COM9", "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
];

fn is_forbidden_char(c: char) -> bool {
    let u = c as u32;
    u <= 0x1F
        || (0x7F..=0x9F).contains(&u)
        || (0x202A..=0x202E).contains(&u)
        || (0x2066..=0x2069).contains(&u)
        || u == 0x200E
        || u == 0x200F
}

/// 바이트열 입력 버전: 잘못된 UTF-8은 `InvalidFilename`(3008).
pub fn sanitize_filename_bytes(raw: &[u8]) -> Result<String, ErrorCode> {
    let s = std::str::from_utf8(raw).map_err(|_| ErrorCode::InvalidFilename)?;
    sanitize_filename(s)
}

/// 받은 파일명을 검사하고 저장용 이름으로 정리한다.
///
/// 순서: 길이(1~255 바이트) -> 금지 문자(제어·양방향 서식, `/`, `\`, 드라이브 표기)는 거절 ->
/// NFC -> Windows 금지 문자 `_` 치환 -> 앞 공백·끝 공백/마침표 제거(비면 거절, `.`/`..` 거절) ->
/// Windows 예약 이름 앞에 `_` -> 255바이트 초과 시 확장자를 살려 줄임.
pub fn sanitize_filename(raw: &str) -> Result<String, ErrorCode> {
    let bad = ErrorCode::InvalidFilename;
    if raw.is_empty() || raw.len() > MAX_NAME_BYTES {
        return Err(bad);
    }
    if raw == "." || raw == ".." {
        return Err(bad);
    }
    if raw
        .chars()
        .any(|c| is_forbidden_char(c) || c == '/' || c == '\\')
    {
        return Err(bad);
    }
    let mut it = raw.chars();
    if let (Some(a), Some(':')) = (it.next(), it.next()) {
        if a.is_ascii_alphabetic() {
            return Err(bad);
        }
    }
    let nfc: String = raw.nfc().collect();
    let replaced: String = nfc
        .chars()
        .map(|c| {
            if matches!(c, ':' | '*' | '?' | '"' | '<' | '>' | '|') {
                '_'
            } else {
                c
            }
        })
        .collect();
    let trimmed = replaced
        .trim_start_matches(' ')
        .trim_end_matches([' ', '.']);
    if trimmed.is_empty() {
        return Err(bad);
    }
    let stem = trimmed
        .split('.')
        .next()
        .unwrap_or("")
        .trim_end_matches(' ');
    let mut out = if RESERVED.contains(&stem.to_uppercase().as_str()) {
        format!("_{trimmed}")
    } else {
        trimmed.to_string()
    };
    if out.len() > MAX_NAME_BYTES {
        out = shorten(&out, MAX_NAME_BYTES);
    }
    Ok(out)
}

/// `name`을 최대 `limit`바이트로 줄인다(확장자 보존, 문자 경계).
fn shorten(name: &str, limit: usize) -> String {
    if name.len() <= limit {
        return name.to_string();
    }
    let (stem, ext) = split_ext(name);
    let ext_len = ext.map_or(0, |e| e.len() + 1);
    if ext_len >= limit {
        // 확장자가 너무 길면 전체를 앞에서 자른다.
        return cut(name, limit).to_string();
    }
    let s = cut(stem, limit - ext_len).trim_end_matches([' ', '.']);
    match ext {
        Some(e) => format!("{s}.{e}"),
        None => s.to_string(),
    }
}

fn cut(s: &str, max: usize) -> &str {
    let mut e = max.min(s.len());
    while !s.is_char_boundary(e) {
        e -= 1;
    }
    &s[..e]
}

/// 마지막 `.`을 기준으로 (이름, 확장자). 맨 앞 점(숨김 파일)은 확장자로 보지 않는다.
fn split_ext(name: &str) -> (&str, Option<&str>) {
    match name.rfind('.') {
        Some(i) if i > 0 && i + 1 < name.len() => (&name[..i], Some(&name[i + 1..])),
        _ => (name, None),
    }
}

/// `이름 (n).확장자` 형태(5.4). 결과는 255바이트 이하.
pub fn with_suffix(name: &str, n: u32) -> String {
    let (stem, ext) = split_ext(name);
    let suffix = format!(" ({n})");
    let ext_len = ext.map_or(0, |e| e.len() + 1);
    let budget = MAX_NAME_BYTES.saturating_sub(suffix.len() + ext_len);
    let stem = cut(stem, budget);
    match ext {
        Some(e) => format!("{stem}{suffix}.{e}"),
        None => format!("{stem}{suffix}"),
    }
}

/// 비교용 키: NFC + 대소문자 접기(`to_lowercase`로 근사, 아래 OPEN_QUESTIONS 참고).
pub fn collision_key(name: &str) -> String {
    name.nfc().collect::<String>().to_lowercase()
}

/// 같은 offer 안에서 NFC+대소문자 접기 결과가 같은 이름을 `이름 (2)`, `(3)`...으로 바꾼다.
/// 입력은 이미 [`sanitize_filename`]을 통과한 이름이어야 한다. 순서대로 앞 이름이 우선.
pub fn dedupe_names(names: &[String]) -> Vec<String> {
    let mut used: HashSet<String> = HashSet::new();
    let mut out = Vec::with_capacity(names.len());
    for n in names {
        let mut cand = n.clone();
        let mut i = 2u32;
        while used.contains(&collision_key(&cand)) {
            cand = with_suffix(n, i);
            i += 1;
        }
        used.insert(collision_key(&cand));
        out.push(cand);
    }
    out
}
