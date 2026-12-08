//! 파일명 검증·정규화(규격 5.7).

use crate::error::ErrorCode;
use std::collections::{HashMap, HashSet};
use unicode_normalization::UnicodeNormalization;

pub const MAX_NAME_BYTES: usize = 255;

/// 숫자 없는 Windows 장치 이름(ASCII 대소문자 무관).
const RESERVED_PLAIN: [&str; 6] = ["CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$"];

/// 첫 `.` 앞부분(끝 공백 제거)이 Windows 예약 장치 이름인지: `CON PRN AUX NUL CONIN$ CONOUT$`,
/// `COM`/`LPT` + (`1`~`9` 또는 위첨자 `¹ ² ³`). ASCII 대소문자만 무시한다.
fn is_reserved_stem(stem: &str) -> bool {
    if RESERVED_PLAIN.iter().any(|r| stem.eq_ignore_ascii_case(r)) {
        return true;
    }
    let mut it = stem.chars();
    let (a, b, c, d) = (it.next(), it.next(), it.next(), it.next());
    if it.next().is_some() {
        return false;
    }
    let (Some(a), Some(b), Some(c), Some(d)) = (a, b, c, d) else {
        return false;
    };
    let prefix: String = [a, b, c].iter().collect();
    (prefix.eq_ignore_ascii_case("COM") || prefix.eq_ignore_ascii_case("LPT"))
        && matches!(d, '1'..='9' | '\u{00B9}' | '\u{00B2}' | '\u{00B3}')
}

fn stem_of(name: &str) -> &str {
    name.split('.').next().unwrap_or("").trim_end_matches(' ')
}

fn is_forbidden_char(c: char) -> bool {
    let u = c as u32;
    u <= 0x1F
        || (0x7F..=0x9F).contains(&u)
        || (0x202A..=0x202E).contains(&u)
        || (0x2066..=0x2069).contains(&u)
        || u == 0x200E
        || u == 0x200F
        || u == 0x061C
        || (0x206A..=0x206F).contains(&u)
}

/// 바이트열 입력 버전: 잘못된 UTF-8은 `InvalidFilename`(3008).
pub fn sanitize_filename_bytes(raw: &[u8]) -> Result<String, ErrorCode> {
    let s = std::str::from_utf8(raw).map_err(|_| ErrorCode::InvalidFilename)?;
    sanitize_filename(s)
}

/// 받은 파일명을 검사하고 저장용 이름으로 정리한다.
///
/// 순서: 길이(1~255 바이트) -> 금지 문자(제어·양방향/보이지 않는 서식, `/`, `\`, 드라이브 표기
/// `^[A-Za-z]:`)는 거절 ->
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
    let mut out = if is_reserved_stem(stem_of(trimmed)) {
        format!("_{trimmed}")
    } else {
        trimmed.to_string()
    };
    if out.len() > MAX_NAME_BYTES {
        out = shorten(&out, MAX_NAME_BYTES);
        // 줄이다가 stem이 예약 이름이 될 수 있다(예: `conx.<긴 확장자>` -> `con.<...>`).
        if is_reserved_stem(stem_of(&out)) {
            out = shorten(&format!("_{out}"), MAX_NAME_BYTES);
        }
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

/// 확장자 없이 이름 끝에 ` (n)`을 붙인다(폴더 이름용, 5.8). 결과는 255바이트 이하.
pub fn with_suffix_no_ext(name: &str, n: u32) -> String {
    let suffix = format!(" ({n})");
    let budget = MAX_NAME_BYTES.saturating_sub(suffix.len());
    format!("{}{suffix}", cut(name, budget))
}

/// 전체 대소문자 접기(full case folding) 근사: 문자마다 `소문자 -> 대문자 -> 소문자`를 적용한다
/// (문맥 없는 문자 단위 변환이라 어말 시그마 규칙이 끼지 않는다). `ß`/`ẞ`->`ss`, `ﬁ`->`fi`,
/// `İ`->`i̇`, `ſ`->`s`, 켈빈 기호->`k`, `ς`->`σ` 등 한 글자가 여러 글자가 되는 접기를 포함한다. `ı`는 접지 않는다.
/// 결과는 다시 NFC로 정규화한다.
pub fn case_fold_full(s: &str) -> String {
    // ASCII는 접기 결과가 ASCII 소문자이고 이미 NFC다(빠른 경로, 결과 동일).
    if s.is_ascii() {
        return s.to_ascii_lowercase();
    }
    // 점 없는 `ı`(U+0131)는 대문자 `I`로 올라갔다 `i`로 내려오므로 따로 둔다(CaseFolding.txt의
    // `ı`는 T 항목뿐이라 접히지 않는다). 이것을 빼면 모든 코드포인트의 접기 동치류가 Python
    // `str.casefold()`와 같다(Unicode 15.1 기준으로 검증).
    s.chars()
        .flat_map(|c| {
            let v: Vec<char> = if c == '\u{131}' {
                vec![c]
            } else {
                c.to_lowercase()
                    .flat_map(char::to_uppercase)
                    .flat_map(char::to_lowercase)
                    .collect()
            };
            v
        })
        .nfc()
        .collect()
}

/// 비교용 키: NFC -> 전체 대소문자 접기 -> NFC.
pub fn collision_key(name: &str) -> String {
    if name.is_ascii() {
        return name.to_ascii_lowercase();
    }
    case_fold_full(&name.nfc().collect::<String>())
}

/// 같은 offer 안에서 NFC+대소문자 접기 결과가 같은 이름을 `이름 (2)`, `(3)`...으로 바꾼다.
/// 입력은 이미 [`sanitize_filename`]을 통과한 이름이어야 한다. 순서대로 앞 이름이 우선.
///
/// 사용된 키는 늘기만 하므로, 같은 원본 이름이 다시 나오면 지난번에 쓴 접미사 번호부터
/// 이어서 찾아도 결과가 같다(번호별 접미사 이름의 키를 매번 다시 계산하지 않는다).
pub fn dedupe_names(names: &[String]) -> Vec<String> {
    let mut used: HashSet<String> = HashSet::with_capacity(names.len());
    // 원본 이름 -> 다음에 시도할 접미사 번호(그보다 작은 번호는 이미 쓰였음).
    let mut next: HashMap<&str, u32> = HashMap::new();
    let mut out = Vec::with_capacity(names.len());
    for n in names {
        let key = collision_key(n);
        if used.insert(key) {
            out.push(n.clone());
            continue;
        }
        let i = next.entry(n.as_str()).or_insert(2);
        loop {
            let cand = with_suffix(n, *i);
            *i += 1;
            if used.insert(collision_key(&cand)) {
                out.push(cand);
                break;
            }
        }
    }
    out
}
