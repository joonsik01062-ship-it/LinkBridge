//! 페어링 계산(규격 4장): 지문, 길이 접두 직렬화 기반 HMAC/SAS/서명 대상.

use crate::util::{hex_encode, lp_concat};
use hmac::{Hmac, Mac};
use sha2::{Digest, Sha256};

type HmacSha256 = Hmac<Sha256>;

pub const LABEL_PAIR: &str = "LB-PAIR-v1";
pub const LABEL_SAS: &str = "LB-SAS-v1";
pub const LABEL_CONFIRM: &str = "LB-CONFIRM-v1";

/// 인증서 지문 = SHA-256(SPKI DER) (4.2).
pub fn fingerprint(spki_der: &[u8]) -> [u8; 32] {
    Sha256::digest(spki_der).into()
}

/// 지문 hex 소문자 64자.
pub fn fingerprint_hex(spki_der: &[u8]) -> String {
    hex_encode(&fingerprint(spki_der))
}

/// TXT 등에 쓰는 앞 `n`자(hex 문자 수).
pub fn fingerprint_prefix(spki_der: &[u8], n: usize) -> String {
    let h = fingerprint_hex(spki_der);
    h[..n.min(h.len())].to_string()
}

/// 일회용 코드 정규화(4.3): 하이픈·공백 제거, 대문자. 그 외 문자 변환(예: Crockford의 O->0)은
/// 규격에 없으므로 하지 않는다.
pub fn normalize_code(code: &str) -> String {
    code.chars()
        .filter(|c| *c != '-' && !c.is_whitespace())
        .flat_map(|c| c.to_uppercase())
        .collect()
}

/// 정규화 후 Crockford Base32 10자인지.
pub fn is_valid_code_format(code: &str) -> bool {
    let n = normalize_code(code);
    n.len() == 10
        && n.bytes()
            .all(|b| matches!(b, b'0'..=b'9' | b'A'..=b'H' | b'J' | b'K' | b'M' | b'N' | b'P'..=b'T' | b'V'..=b'Z'))
}

fn proof_data(nonce_a: &[u8], spki_new: &[u8], fp_existing: &[u8]) -> Vec<u8> {
    lp_concat(&[LABEL_PAIR.as_bytes(), nonce_a, spki_new, fp_existing])
}

/// `pair_code_proof` = HMAC-SHA-256(key=정규화된 code, data=lp(label)||lp(nonce_a)||lp(spki_new)||lp(fp)).
/// `fp_existing`은 새 기기가 TLS에서 실제로 본 기존 기기 지문 32바이트.
pub fn pair_code_proof(
    code: &str,
    nonce_a: &[u8],
    spki_new: &[u8],
    fp_existing: &[u8],
) -> [u8; 32] {
    let key = normalize_code(code);
    let mut mac = HmacSha256::new_from_slice(key.as_bytes()).expect("HMAC accepts any key length");
    mac.update(&proof_data(nonce_a, spki_new, fp_existing));
    mac.finalize().into_bytes().into()
}

/// 상수 시간 비교로 증거를 검증한다.
pub fn verify_pair_code_proof(
    code: &str,
    nonce_a: &[u8],
    spki_new: &[u8],
    fp_existing: &[u8],
    proof: &[u8],
) -> bool {
    let key = normalize_code(code);
    let mut mac = HmacSha256::new_from_slice(key.as_bytes()).expect("HMAC accepts any key length");
    mac.update(&proof_data(nonce_a, spki_new, fp_existing));
    mac.verify_slice(proof).is_ok()
}

/// SAS 중간값.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Sas {
    /// SHA-256 해시 전체.
    pub hash: [u8; 32],
    /// 앞 20비트 값(0..=1,048,575).
    pub value20: u32,
    /// `value20 mod 1,000,000`.
    pub sas: u32,
}

impl Sas {
    /// 앞을 0으로 채운 6자리 문자열.
    pub fn digits(&self) -> String {
        format!("{:06}", self.sas)
    }
}

/// SAS 계산(4.4). 모든 입력은 디코드된 원시 바이트(nonce 16바이트, device_id 16바이트).
pub fn compute_sas(
    spki_new: &[u8],
    spki_existing: &[u8],
    nonce_a: &[u8],
    nonce_b: &[u8],
    device_id_new: &[u8; 16],
    device_id_existing: &[u8; 16],
) -> Sas {
    let data = lp_concat(&[
        LABEL_SAS.as_bytes(),
        spki_new,
        spki_existing,
        nonce_a,
        nonce_b,
        device_id_new,
        device_id_existing,
    ]);
    let h: [u8; 32] = Sha256::digest(&data).into();
    let v = ((h[0] as u32) << 12) | ((h[1] as u32) << 4) | ((h[2] as u32) >> 4);
    Sas {
        hash: h,
        value20: v,
        sas: v % 1_000_000,
    }
}

/// PAIR_CONFIRM 서명자 역할.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Role {
    New,
    Existing,
}

impl Role {
    pub fn as_str(self) -> &'static str {
        match self {
            Role::New => "new",
            Role::Existing => "existing",
        }
    }
}

/// PAIR_CONFIRM 서명 대상 바이트(4.4). 서명 자체(ECDSA)는 이 크레이트 밖에서 한다.
pub fn confirm_sign_target(
    role: Role,
    spki_new: &[u8],
    spki_existing: &[u8],
    nonce_a: &[u8],
    nonce_b: &[u8],
    device_id_new: &[u8; 16],
    device_id_existing: &[u8; 16],
) -> Vec<u8> {
    lp_concat(&[
        LABEL_CONFIRM.as_bytes(),
        role.as_str().as_bytes(),
        spki_new,
        spki_existing,
        nonce_a,
        nonce_b,
        device_id_new,
        device_id_existing,
    ])
}

/// TXT `n` 값: UTF-8 최대 32바이트, 문자 경계에서 자름(3.2). 걸치는 마지막 문자는 통째로 뺀다.
pub fn truncate_txt_name(name: &str) -> &str {
    let mut end = name.len().min(32);
    while !name.is_char_boundary(end) {
        end -= 1;
    }
    &name[..end]
}
