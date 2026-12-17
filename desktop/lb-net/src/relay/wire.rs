//! inbox 항목의 봉인·개봉(규격 6.7, 6.9.7). 암호는 `lb_core::relay`를 그대로 쓴다.

use base64::{engine::general_purpose::STANDARD, Engine};
use lb_core::error::ErrorCode;
use lb_core::relay::{ctl_aad, derive_ctl_key, open, seal};
use serde_json::{json, Value};

/// `firebase/database.rules.json`의 inbox 값(시험이 규칙 파일과 같은지 대조한다).
pub const CT_MAX_LEN: usize = 90_000;
pub const N_LEN: usize = 16;
pub const KE_MIN: u64 = 1;
pub const KE_MAX: u64 = 4_294_967_295;
pub const EXP_MAX_AHEAD_MS: u64 = 90_000_000;

/// TTL(6.3): 알림 5분, 클립보드 10분, 페이지 넘기기 5분(ACK 2분), 소환 요청·응답 2분(도전값이 60초에 만료되므로 오래 남기지 않는다), 그 외 소형 1시간.
pub fn ttl_ms(t: lb_core::frame::MsgType) -> u64 {
    use lb_core::frame::MsgType::*;
    match t {
        Notification | NotificationDismiss | NotificationReply => 5 * 60_000,
        ClipboardUpdate => 10 * 60_000,
        PageHandoff => lb_core::page_handoff::RELAY_TTL_MS,
        PageHandoffAck => lb_core::page_handoff::RELAY_ACK_TTL_MS,
        SummonReq | SummonRes => 2 * 60_000,
        _ => super::consts::INFO_TTL_MS,
    }
}

/// 항목 JSON(다섯 필드만). 프레임이 너무 크면 `FrameTooLarge`.
pub fn build_entry(
    master: &[u8; 32],
    me: &[u8; 16],
    peer: &[u8; 16],
    ke: u32,
    exp_ms: u64,
    frame: &[u8],
    nonce: [u8; 12],
) -> Result<Value, ErrorCode> {
    if u64::from(ke) < KE_MIN || u64::from(ke) > KE_MAX {
        return Err(ErrorCode::Malformed);
    }
    let key = derive_ctl_key(master, me, peer);
    let sealed = seal(&key, &nonce, &ctl_aad(me, peer, exp_ms, ke), frame);
    let ct = STANDARD.encode(sealed);
    if ct.len() > CT_MAX_LEN {
        return Err(ErrorCode::FrameTooLarge);
    }
    Ok(json!({
        "from": lb_core::util::uuid_to_string(me),
        "exp": exp_ms,
        "ke": ke,
        "n": STANDARD.encode(nonce),
        "ct": ct,
    }))
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RawEntry {
    pub from: [u8; 16],
    pub exp: u64,
    pub ke: u32,
    pub nonce: [u8; 12],
    pub ct: Vec<u8>,
}

fn num(v: &Value) -> Option<u64> {
    v.as_u64().or_else(|| {
        v.as_f64()
            .filter(|f| *f >= 0.0 && f.fract() == 0.0 && *f < 9.0e15)
            .map(|f| f as u64)
    })
}

/// 모양 검사(수신 1단계). 다섯 필드의 형식이 아니면 `None`.
pub fn parse_entry(v: &Value) -> Option<RawEntry> {
    let m = v.as_object()?;
    let from = lb_core::util::uuid_to_bytes(m.get("from")?.as_str()?)?;
    let exp = num(m.get("exp")?)?;
    let ke = u32::try_from(num(m.get("ke")?)?).ok().filter(|k| *k >= 1)?;
    let n = m.get("n")?.as_str()?;
    if n.len() != N_LEN {
        return None;
    }
    let nonce: [u8; 12] = STANDARD.decode(n).ok()?.try_into().ok()?;
    let ct = m.get("ct")?.as_str()?;
    if ct.is_empty() || ct.len() > CT_MAX_LEN {
        return None;
    }
    let ct = STANDARD.decode(ct).ok()?;
    Some(RawEntry {
        from,
        exp,
        ke,
        nonce,
        ct,
    })
}

/// 복호화(`K_ctl(from -> me)`, AAD `from || me || exp || ke`). 실패는 `Integrity`.
pub fn open_entry(master: &[u8; 32], me: &[u8; 16], e: &RawEntry) -> Result<Vec<u8>, ErrorCode> {
    let key = derive_ctl_key(master, &e.from, me);
    open(&key, &e.nonce, &ctl_aad(&e.from, me, e.exp, e.ke), &e.ct)
}
