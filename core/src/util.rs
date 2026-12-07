//! 작은 보조 함수: hex, UUID, 길이 접두 직렬화(규격 4.3).

/// 소문자 hex.
pub fn hex_encode(bytes: &[u8]) -> String {
    const T: &[u8; 16] = b"0123456789abcdef";
    let mut s = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        s.push(T[(b >> 4) as usize] as char);
        s.push(T[(b & 15) as usize] as char);
    }
    s
}

/// hex 디코드(대소문자 허용). 홀수 길이나 비 hex 문자는 `None`.
pub fn hex_decode(s: &str) -> Option<Vec<u8>> {
    let b = s.as_bytes();
    if !b.len().is_multiple_of(2) {
        return None;
    }
    fn nib(c: u8) -> Option<u8> {
        match c {
            b'0'..=b'9' => Some(c - b'0'),
            b'a'..=b'f' => Some(c - b'a' + 10),
            b'A'..=b'F' => Some(c - b'A' + 10),
            _ => None,
        }
    }
    b.chunks(2)
        .map(|p| Some(nib(p[0])? << 4 | nib(p[1])?))
        .collect()
}

/// UUID 문자열(8-4-4-4-12, 대소문자 허용) -> 원시 16바이트.
pub fn uuid_to_bytes(s: &str) -> Option<[u8; 16]> {
    let b = s.as_bytes();
    if b.len() != 36 || b[8] != b'-' || b[13] != b'-' || b[18] != b'-' || b[23] != b'-' {
        return None;
    }
    let compact: String = s.chars().filter(|c| *c != '-').collect();
    let v = hex_decode(&compact)?;
    v.try_into().ok()
}

/// 원시 16바이트 -> 소문자 UUID 문자열.
pub fn uuid_to_string(b: &[u8; 16]) -> String {
    let h = hex_encode(b);
    format!(
        "{}-{}-{}-{}-{}",
        &h[0..8],
        &h[8..12],
        &h[12..16],
        &h[16..20],
        &h[20..32]
    )
}

/// 길이 접두 직렬화 한 필드: `uint32 BE 길이 || 바이트`.
pub fn lp(out: &mut Vec<u8>, field: &[u8]) {
    out.extend_from_slice(&(field.len() as u32).to_be_bytes());
    out.extend_from_slice(field);
}

/// 여러 필드를 길이 접두로 이어 붙인다.
pub fn lp_concat(fields: &[&[u8]]) -> Vec<u8> {
    let mut v = Vec::new();
    for f in fields {
        lp(&mut v, f);
    }
    v
}
