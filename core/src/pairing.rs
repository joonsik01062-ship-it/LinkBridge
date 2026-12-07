//! 페어링 계산(규격 4장): 지문, 일회용 코드, 커밋-공개, 길이 접두 직렬화 기반 HMAC/SAS/서명 대상,
//! 서명 검증(Verified) 구조.

use crate::error::ErrorCode;
use crate::message::{b64_decode_exact, PairConfirm};
use crate::util::{hex_encode, lp_concat};
use hmac::{Hmac, Mac};
use sha2::{Digest, Sha256};

type HmacSha256 = Hmac<Sha256>;

pub const LABEL_PAIR: &str = "LB-PAIR-v1";
pub const LABEL_SAS: &str = "LB-SAS-v1";
pub const LABEL_CONFIRM: &str = "LB-CONFIRM-v1";
pub const LABEL_COMMIT: &str = "LB-COMMIT-v1";
/// TLS 1.3 exporter(RFC 8446 7.5) label. context는 비어 있고 길이는 32바이트다(4.4).
pub const EXPORTER_LABEL: &str = "EXPORTER-LinkBridge-pair-v1";
pub const EXPORTER_LEN: usize = 32;

/// 코드 길이(문자). Crockford Base32 16자 = 80비트(4.3).
pub const CODE_LEN: usize = 16;
const CROCKFORD: &[u8; 32] = b"0123456789ABCDEFGHJKMNPQRSTVWXYZ";

/// 인증서 지문 = SHA-256(SPKI DER) (4.2).
pub fn fingerprint(spki_der: &[u8]) -> [u8; 32] {
    Sha256::digest(spki_der).into()
}

/// 지문 hex 소문자 64자.
pub fn fingerprint_hex(spki_der: &[u8]) -> String {
    hex_encode(&fingerprint(spki_der))
}

/// TXT 등에 쓰는 앞 `n`자(hex 문자 수). **표시·후보 찾기용이며 보안 수단이 아니다**(3.2).
pub fn fingerprint_prefix(spki_der: &[u8], n: usize) -> String {
    let h = fingerprint_hex(spki_der);
    h[..n.min(h.len())].to_string()
}

// ───────────────────────── P-256 SPKI와 TLS 키 바인딩 ─────────────────────────

/// P-256 SPKI DER의 고정 접두 27바이트: SEQUENCE{SEQUENCE{id-ecPublicKey, prime256v1}, BIT STRING
/// (미사용 비트 0)}의 머리 26바이트 + 비압축 점 표지 `0x04`. 뒤에 X, Y 64바이트가 온다.
const P256_SPKI_PREFIX: [u8; 27] = [
    0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x02, 0x01, 0x06, 0x08, 0x2A,
    0x86, 0x48, 0xCE, 0x3D, 0x03, 0x01, 0x07, 0x03, 0x42, 0x00, 0x04,
];
pub const P256_SPKI_LEN: usize = 91;

/// P-256 SPKI DER 모양(91바이트, 고정 접두 + 비압축 점 표지 + 64바이트)인지. 점이 곡선 위에
/// 있는지는 검사하지 않는다(ECDSA 구현의 몫).
pub fn is_p256_spki(b: &[u8]) -> bool {
    b.len() == P256_SPKI_LEN && b[..P256_SPKI_PREFIX.len()] == P256_SPKI_PREFIX
}

/// "PAIR 공개키 == TLS 피어 인증서 공개키"가 확인된 키. 공개 생성자가 없고
/// [`bind_pair_key`]로만 만들 수 있다.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TlsBoundKey {
    spki: Vec<u8>,
}

impl TlsBoundKey {
    pub fn spki(&self) -> &[u8] {
        &self.spki
    }
}

/// 메시지의 `public_key`(SPKI DER)가 이 연결의 TLS 피어 인증서 공개키와 같은지 확인한다(4.2).
/// P-256 모양이 아니면(빈 값 포함) `Malformed`, 다르면 `AuthFailed`(2001).
pub fn bind_pair_key(pair_spki: &[u8], tls_peer_spki: &[u8]) -> Result<TlsBoundKey, ErrorCode> {
    if !is_p256_spki(pair_spki) {
        return Err(ErrorCode::Malformed);
    }
    if pair_spki != tls_peer_spki {
        return Err(ErrorCode::AuthFailed);
    }
    Ok(TlsBoundKey {
        spki: pair_spki.to_vec(),
    })
}

// ───────────────────────── 일회용 코드(80비트) ─────────────────────────

/// 일회용 코드 정규화(4.3): ASCII 소문자->대문자, 하이픈·ASCII 공백 제거, Crockford 별칭
/// (`O`->`0`, `I`/`L`->`1`). 결과가 Crockford 알파벳 16자가 아니거나 ASCII가 아닌 문자가 있으면
/// `None`(NBSP·전각 문자·유니코드 대문자 변환으로 ASCII가 되는 `ſ` 등 모두 거부; 유니코드
/// 대문자 변환을 쓰지 않는다).
pub fn normalize_code(code: &str) -> Option<String> {
    let mut out = String::with_capacity(CODE_LEN);
    for c in code.chars() {
        if !c.is_ascii() {
            return None;
        }
        let m = match c.to_ascii_uppercase() {
            '-' | ' ' => continue,
            'O' => '0',
            'I' | 'L' => '1',
            other => other,
        };
        if !CROCKFORD.contains(&(m as u8)) {
            return None;
        }
        out.push(m);
        if out.len() > CODE_LEN {
            return None;
        }
    }
    (out.len() == CODE_LEN).then_some(out)
}

/// 정규화 후 Crockford Base32 16자인지.
pub fn is_valid_code_format(code: &str) -> bool {
    normalize_code(code).is_some()
}

/// 80비트 난수(10바이트, 호출 측 CSPRNG)를 16자 코드로 인코딩한다(상위 비트부터 5비트씩).
pub fn encode_code(random: &[u8; 10]) -> String {
    let mut out = String::with_capacity(CODE_LEN);
    let mut acc: u32 = 0;
    let mut bits = 0u32;
    for b in random {
        acc = (acc << 8) | u32::from(*b);
        bits += 8;
        while bits >= 5 {
            bits -= 5;
            out.push(CROCKFORD[((acc >> bits) & 31) as usize] as char);
        }
        acc &= (1 << bits) - 1;
    }
    out
}

/// 화면 표기 `XXXX-XXXX-XXXX-XXXX`(4-4-4-4). 형식이 틀린 입력이면 `None`.
pub fn display_code(code: &str) -> Option<String> {
    let n = normalize_code(code)?;
    Some(
        n.as_bytes()
            .chunks(4)
            .map(|c| std::str::from_utf8(c).unwrap_or(""))
            .collect::<Vec<_>>()
            .join("-"),
    )
}

// ───────────────────────── 커밋-공개 ─────────────────────────

/// `commit_b = SHA-256( lp("LB-COMMIT-v1") || lp(nonce_b) || lp(spki_existing) )` (4.4).
pub fn commit_nonce_b(nonce_b: &[u8; 16], spki_existing: &[u8]) -> [u8; 32] {
    Sha256::digest(lp_concat(&[
        LABEL_COMMIT.as_bytes(),
        nonce_b,
        spki_existing,
    ]))
    .into()
}

/// 공개된 `nonce_b`가 PAIR_ACCEPT의 `commit_b`와 맞는지. 불일치는 `AuthFailed`(2001).
pub fn verify_commit(
    commit_b: &[u8; 32],
    nonce_b: &[u8; 16],
    spki_existing: &[u8],
) -> Result<(), ErrorCode> {
    if &commit_nonce_b(nonce_b, spki_existing) == commit_b {
        Ok(())
    } else {
        Err(ErrorCode::AuthFailed)
    }
}

// ───────────────────────── 코드 증거 ─────────────────────────

/// `pair_code_proof` 계산 입력(4.3). 모든 값은 디코드된 원시 바이트이며 길이는 타입으로 고정된다.
#[derive(Debug, Clone, Copy)]
pub struct ProofInput<'a> {
    pub device_id_new: &'a [u8; 16],
    pub commit_b: &'a [u8; 32],
    pub nonce_a: &'a [u8; 16],
    pub spki_new: &'a [u8],
    /// 새 기기가 TLS에서 실제로 본 기존 기기 지문(32바이트).
    pub fp_existing: &'a [u8; 32],
    pub tls_exporter: &'a [u8; EXPORTER_LEN],
}

fn proof_data(i: &ProofInput<'_>) -> Vec<u8> {
    lp_concat(&[
        LABEL_PAIR.as_bytes(),
        i.device_id_new,
        i.commit_b,
        i.nonce_a,
        i.spki_new,
        i.fp_existing,
        i.tls_exporter,
    ])
}

/// `pair_code_proof` = HMAC-SHA-256(key=정규화된 code(ASCII 16바이트), data=`proof_data`).
/// 코드 형식 오류는 `PairCodeInvalid`(입력한 기기 안에서 끝나는 오류이며 실패 횟수에 세지 않는다).
pub fn pair_code_proof(code: &str, i: &ProofInput<'_>) -> Result<[u8; 32], ErrorCode> {
    let key = normalize_code(code).ok_or(ErrorCode::PairCodeInvalid)?;
    let mut mac = HmacSha256::new_from_slice(key.as_bytes()).expect("HMAC accepts any key length");
    mac.update(&proof_data(i));
    Ok(mac.finalize().into_bytes().into())
}

/// 상수 시간 비교로 증거를 검증한다. 코드 형식이 틀리거나 증거 길이가 32바이트가 아니면 `false`.
pub fn verify_pair_code_proof(code: &str, i: &ProofInput<'_>, proof: &[u8]) -> bool {
    let Some(key) = normalize_code(code) else {
        return false;
    };
    let mut mac = HmacSha256::new_from_slice(key.as_bytes()).expect("HMAC accepts any key length");
    mac.update(&proof_data(i));
    mac.verify_slice(proof).is_ok()
}

// ───────────────────────── SAS ─────────────────────────

/// 한 페어링 세션을 묶는 값들(SAS와 서명 대상의 공통 입력). 모두 원시 바이트.
#[derive(Debug, Clone, Copy)]
pub struct SessionBinding<'a> {
    pub spki_new: &'a [u8],
    pub spki_existing: &'a [u8],
    pub nonce_a: &'a [u8; 16],
    pub nonce_b: &'a [u8; 16],
    pub device_id_new: &'a [u8; 16],
    pub device_id_existing: &'a [u8; 16],
    pub tls_exporter: &'a [u8; EXPORTER_LEN],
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

/// SAS 계산(4.4). TLS exporter 값(채널 바인딩)을 포함한다.
pub fn compute_sas(b: &SessionBinding<'_>) -> Sas {
    let data = lp_concat(&[
        LABEL_SAS.as_bytes(),
        b.spki_new,
        b.spki_existing,
        b.nonce_a,
        b.nonce_b,
        b.device_id_new,
        b.device_id_existing,
        b.tls_exporter,
    ]);
    let h: [u8; 32] = Sha256::digest(&data).into();
    let v = ((h[0] as u32) << 12) | ((h[1] as u32) << 4) | ((h[2] as u32) >> 4);
    Sas {
        hash: h,
        value20: v,
        sas: v % 1_000_000,
    }
}

// ───────────────────────── PAIR_CONFIRM 서명 ─────────────────────────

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
pub fn confirm_sign_target(role: Role, b: &SessionBinding<'_>) -> Vec<u8> {
    lp_concat(&[
        LABEL_CONFIRM.as_bytes(),
        role.as_str().as_bytes(),
        b.spki_new,
        b.spki_existing,
        b.nonce_a,
        b.nonce_b,
        b.device_id_new,
        b.device_id_existing,
        b.tls_exporter,
    ])
}

/// ECDSA P-256(SHA-256) 서명 검증기. 실제 구현은 플랫폼(Android JCA, Rust `p256` 등)이 제공한다.
/// `sig_rs`는 고정 64바이트 r||s.
pub trait SigVerifier {
    fn verify_p256_sha256(&self, spki_der: &[u8], message: &[u8], sig_rs: &[u8; 64]) -> bool;
}

/// 서명 검증을 통과한 상대의 PAIR_CONFIRM(`sas_ok:true`). **공개 생성자가 없고**
/// [`verify_peer_confirm`]이 성공했을 때만 만들어진다. 페어링 상태기계는 이 값(또는 검증 실패
/// 오류)만 받는다.
#[derive(Debug, PartialEq, Eq)]
pub struct VerifiedConfirm {
    signer: Role,
}

impl VerifiedConfirm {
    pub fn signer(&self) -> Role {
        self.signer
    }
}

/// 상대(`signer`)의 PAIR_CONFIRM을 검증하는 **유일한 곳**(4.4).
/// * `sas_ok:false` -> `PairSasMismatch`(서명은 보지 않는다. 중단 방향이라 안전)
/// * 서명 형식 오류 -> `Malformed`
/// * 서명 불일치 -> `AuthFailed`
///
/// 서명 대상은 이 함수가 직접 조립하므로 호출 측이 다른 바이트를 검증하게 만들 수 없다.
pub fn verify_peer_confirm(
    verifier: &dyn SigVerifier,
    signer: Role,
    binding: &SessionBinding<'_>,
    confirm: &PairConfirm,
) -> Result<VerifiedConfirm, ErrorCode> {
    if !confirm.sas_ok {
        return Err(ErrorCode::PairSasMismatch);
    }
    let sig = decode_signature(&confirm.signature)?;
    let spki = match signer {
        Role::New => binding.spki_new,
        Role::Existing => binding.spki_existing,
    };
    if !is_p256_spki(spki) {
        return Err(ErrorCode::Malformed);
    }
    let target = confirm_sign_target(signer, binding);
    if verifier.verify_p256_sha256(spki, &target, &sig) {
        Ok(VerifiedConfirm { signer })
    } else {
        Err(ErrorCode::AuthFailed)
    }
}

/// 서명 Base64 -> 64바이트(표준 Base64, 패딩 있음, 정확히 64바이트).
pub fn decode_signature(b64: &str) -> Result<[u8; 64], ErrorCode> {
    Ok(b64_decode_exact(b64, 64)?.try_into().expect("64"))
}

/// TXT `n` 값: UTF-8 최대 32바이트, 문자 경계에서 자름(3.2). 걸치는 마지막 문자는 통째로 뺀다.
pub fn truncate_txt_name(name: &str) -> &str {
    let mut end = name.len().min(32);
    while !name.is_char_boundary(end) {
        end -= 1;
    }
    &name[..end]
}
