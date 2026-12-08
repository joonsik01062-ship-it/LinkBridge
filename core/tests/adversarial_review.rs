//! 적대적 검토 회귀 테스트(테스터 부서가 찾은 결함 25건 등을 규격 초안 3 기준으로 고정). 규격 LB-PROTOCOL-v1 기준으로 공개 API를 깨뜨린다.
//! 이름 앞 접두: F_ = 프레임, J_ = JSON, H_ = HMAC/SAS, P_ = 페어링,
//! N_ = 파일명, O_ = offer, B_ = 비트맵, U_ = 사용량.

use lb_core::bitmap::*;
use lb_core::clock::{Clock, ManualClock};
use lb_core::error::ErrorCode;
use lb_core::filename::*;
use lb_core::frame::*;
use lb_core::json;
use lb_core::message::*;
use lb_core::offer::*;
use lb_core::pair_state::*;
use lb_core::pairing::*;
use lb_core::usage::*;
use lb_core::util::*;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::mpsc;
use std::time::{Duration, Instant};

/// 제한 시간 안에 끝나는지 본다(안 끝나면 None; 스레드는 남는다).
fn with_timeout<T: Send + 'static>(
    ms: u64,
    f: impl FnOnce() -> T + Send + 'static,
) -> Option<(T, Duration)> {
    let (tx, rx) = mpsc::channel();
    std::thread::spawn(move || {
        let t = Instant::now();
        let v = f();
        let _ = tx.send((v, t.elapsed()));
    });
    rx.recv_timeout(Duration::from_millis(ms)).ok()
}

fn hdr(flags: u8, t: u16, len: u32) -> [u8; 34] {
    let mut b = [0u8; 34];
    b[0] = 0x4C;
    b[1] = 0x42;
    b[2] = 1;
    b[3] = flags;
    b[4..6].copy_from_slice(&t.to_be_bytes());
    b[30..34].copy_from_slice(&len.to_be_bytes());
    b
}

// ───────────────────────── 1. 프레임 파서 ─────────────────────────

#[test]
fn f_length_boundaries_control() {
    let st = ConnState::Authenticated;
    // 64 KiB 정확히: 통과(본문 부족이라 Incomplete)
    let h = hdr(0, 0x0001, 65536);
    assert_eq!(
        parse_frame(&h, st).unwrap_err(),
        FrameError::Incomplete { needed: 65536 }
    );
    let h = hdr(0, 0x0001, 65537);
    assert_eq!(
        parse_frame(&h, st).unwrap_err(),
        FrameError::Protocol(ErrorCode::FrameTooLarge)
    );
}

#[test]
fn f_length_boundaries_preauth() {
    let st = ConnState::PairingPreAuth;
    let h = hdr(0, 0x0101, 16384);
    assert!(matches!(
        parse_frame(&h, st),
        Err(FrameError::Incomplete { needed: 16384 })
    ));
    let h = hdr(0, 0x0101, 16385);
    assert_eq!(
        parse_frame(&h, st).unwrap_err(),
        FrameError::Protocol(ErrorCode::FrameTooLarge)
    );
    // 인증 전 + 데이터 비트 + 허용 유형이라도 16 KiB
    let h = hdr(1, 0x0101, 20000);
    assert_eq!(
        parse_frame(&h, st).unwrap_err(),
        FrameError::Protocol(ErrorCode::FrameTooLarge)
    );
}

#[test]
fn f_u32_max_length_does_not_overflow_or_alloc() {
    for st in [ConnState::Authenticated, ConnState::PairingPreAuth] {
        let h = hdr(1, 0x0203, u32::MAX);
        assert_eq!(
            parse_frame(&h, st).unwrap_err(),
            FrameError::Protocol(ErrorCode::FrameTooLarge)
        );
    }
}

#[test]
fn f_data_frame_exact_max() {
    let st = ConnState::Authenticated;
    let h = hdr(1, 0x0203, 1024 * 1024);
    assert!(matches!(
        parse_frame(&h, st),
        Err(FrameError::Incomplete { .. })
    ));
    let h = hdr(1, 0x0203, 1024 * 1024 + 1);
    assert_eq!(
        parse_frame(&h, st).unwrap_err(),
        FrameError::Protocol(ErrorCode::FrameTooLarge)
    );
}

#[test]
fn f_control_type_with_data_bit_big_length_passes_length_check_then_malformed() {
    // PING + 데이터 비트 + 1 MiB: 길이 검사는 데이터 채널 기준으로 통과 -> Malformed.
    // (제어 유형인데 1 MiB 본문 읽기를 허용하는 창이 생기는지: 호출 측이 Malformed에서 본문을 안 읽으면 무해)
    let h = hdr(1, 0x0001, 1024 * 1024);
    let r = parse_frame(&h, ConnState::Authenticated);
    assert_eq!(r.unwrap_err(), FrameError::Protocol(ErrorCode::Malformed));
}

#[test]
fn f_bad_magic_with_short_buffer_should_reject_early() {
    // 규격 1.4: magic 확인. 잘못된 magic이면 34바이트를 기다리지 않고 거부하는 편이 안전(slowloris).
    let r = Header::decode(&[0x00, 0x00, 0x01]);
    assert_eq!(
        r.unwrap_err(),
        FrameError::Protocol(ErrorCode::BadMagic),
        "잘못된 magic인데 Incomplete로 계속 기다림"
    );
}

#[test]
fn f_reserved_flag_bits_roundtrip_and_ignored() {
    let mut h = hdr(0xF8 | 0b001, 0x0001, 0);
    h[3] = 0xF8;
    let hd = Header::decode(&h).unwrap();
    assert_eq!(hd.flags.0, 0);
    let mut h2 = hdr(0, 0x0001, 0);
    h2[3] = 0b1000_0010;
    let (f, _) = parse_frame(&h2, ConnState::Authenticated).unwrap();
    assert!(f.header.flags.is_response());
}

#[test]
fn f_preauth_unknown_type_with_valid_length_is_1009_not_1005() {
    let h = hdr(0, 0xBEEF, 10);
    assert_eq!(
        parse_frame(&h, ConnState::NormalPreDeviceInfo).unwrap_err(),
        FrameError::Protocol(ErrorCode::PreAuthType)
    );
    let h = hdr(0, 0xBEEF, 10);
    assert_eq!(
        parse_frame(&h, ConnState::Authenticated).unwrap_err(),
        FrameError::Protocol(ErrorCode::UnknownType)
    );
}

#[test]
fn f_preauth_data_type_rejected() {
    for st in [
        ConnState::PairingPreAuth,
        ConnState::PairingConfirmed,
        ConnState::NormalPreDeviceInfo,
    ] {
        let h = hdr(1, 0x0203, 100);
        assert_eq!(
            parse_frame(&h, st).unwrap_err(),
            FrameError::Protocol(ErrorCode::PreAuthType),
            "{st:?}"
        );
    }
}

#[test]
fn f_pairing_confirmed_allows_relaykey_but_pairpreauth_does_not() {
    assert!(!ConnState::PairingPreAuth.allows(MsgType::RelayKey));
    assert!(ConnState::PairingConfirmed.allows(MsgType::RelayKey));
    // 규격 1.4: 페어링 확정 후에도 DEVICE_INFO/PING 은 안 됨
    assert!(!ConnState::PairingConfirmed.allows(MsgType::Ping));
}

#[test]
fn f_data_body_boundaries() {
    assert_eq!(
        parse_data_body(&[0u8; 55]).unwrap_err(),
        ErrorCode::Malformed
    );
    let b = parse_data_body(&[0u8; 56]).unwrap();
    assert!(b.data.is_empty() && b.hash_omitted());
    assert!(parse_data_body(&vec![0u8; 56 + MAX_CHUNK_DATA]).is_ok());
    assert_eq!(
        parse_data_body(&vec![0u8; 56 + MAX_CHUNK_DATA + 1]).unwrap_err(),
        ErrorCode::FrameTooLarge
    );
}

#[test]
fn f_encode_frame_limits_and_flag_normalization() {
    assert!(encode_frame(MsgType::Ping, Flags::control(), [0; 16], 1, &vec![0; 65536]).is_ok());
    assert_eq!(
        encode_frame(MsgType::Ping, Flags::control(), [0; 16], 1, &vec![0; 65537]).unwrap_err(),
        ErrorCode::FrameTooLarge
    );
    // 호출자가 제어 유형에 DATA 비트를 켜 1 MiB 를 밀어 넣으려는 시도
    assert_eq!(
        encode_frame(MsgType::Ping, Flags::data(), [0; 16], 1, &vec![0; 70000]).unwrap_err(),
        ErrorCode::FrameTooLarge
    );
    // 인증 전 16 KiB 한도를 넘는 PAIR_REQUEST 를 만들 수 있는가(상대는 1003으로 끊는다)
    let big = encode_frame(
        MsgType::PairRequest,
        Flags::control(),
        [0; 16],
        1,
        &vec![0; 20000],
    );
    assert!(
        big.is_err(),
        "encode_frame 이 인증 전 16KiB 를 넘는 PAIR_REQUEST 를 만들어 버림(상대가 1003으로 거절)"
    );
}

#[test]
fn f_garbage_never_panics() {
    let mut x = 0x9E3779B97F4A7C15u64;
    for _ in 0..30000 {
        x ^= x << 13;
        x ^= x >> 7;
        x ^= x << 17;
        let n = (x % 90) as usize;
        let mut v: Vec<u8> = (0..n).map(|i| (x >> (i % 56)) as u8).collect();
        if v.len() > 3 {
            v[0] = 0x4C;
            v[1] = 0x42;
            v[2] = 1;
        }
        for st in [ConnState::Authenticated, ConnState::PairingPreAuth] {
            let _ = parse_frame(&v, st);
        }
    }
}

// ───────────────────────── 2. JSON ─────────────────────────

#[test]
fn j_duplicate_keys_all_forms() {
    let cases: &[&[u8]] = &[
        br#"{"nonce":"a","nonce":"b"}"#,
        br#"{"nonce":"a","\u006eonce":"b"}"#, // 이스케이프로 같은 키
        br#"{"nonce":"a","x":{"k":1,"k":2}}"#, // 중첩
        br#"{"nonce":"a","x":[{"k":1,"k":2}]}"#, // 배열 속
        br#"{"nonce":"a","ts":1,"ts":1}"#,    // 같은 값 중복
    ];
    for c in cases {
        assert_eq!(
            Message::decode(MsgType::Ping, c).unwrap_err(),
            ErrorCode::Malformed,
            "{}",
            String::from_utf8_lossy(c)
        );
    }
}

#[test]
fn j_duplicate_key_nfc_equivalent_not_required_but_noted() {
    // 서로 다른 유니코드 정규형의 키는 별개 키(규격은 바이트 비교로 해석). 참고용.
    let r = json::parse_object("{\"é\":1,\"e\u{301}\":2}".as_bytes());
    assert!(r.is_ok());
}

#[test]
fn j_depth_bomb() {
    for depth in [100usize, 129, 5000, 60000] {
        let mut s = String::from("{\"nonce\":\"a\",\"x\":");
        s.push_str(&"[".repeat(depth));
        s.push_str(&"]".repeat(depth));
        s.push('}');
        let b = s.into_bytes();
        let r = catch_unwind(|| Message::decode(MsgType::Ping, &b));
        assert!(r.is_ok(), "깊이 {depth} 에서 패닉/스택오버플로");
    }
}

#[test]
fn j_depth_bomb_in_other_type() {
    let depth = 100_000;
    let mut s = String::from("{\"a\":");
    s.push_str(&"[".repeat(depth));
    s.push_str(&"]".repeat(depth));
    s.push('}');
    // 제어 한도 64 KiB 밖이지만 decode 자체는 길이를 모른다 -> 스택 소진 확인
    let r = catch_unwind(|| json::parse_object(s.as_bytes()));
    assert!(r.is_ok());
    assert!(r.unwrap().is_err());
}

#[test]
fn j_huge_numbers() {
    let cases = [
        r#"{"nonce":"a","ts":18446744073709551616}"#,
        r#"{"nonce":"a","ts":1e400}"#,
        r#"{"nonce":"a","ts":-1}"#,
        r#"{"nonce":"a","ts":1.5}"#,
        r#"{"nonce":"a","ts":1.0}"#,
    ];
    for c in cases {
        let r = catch_unwind(|| Message::decode(MsgType::Ping, c.as_bytes()));
        assert!(r.is_ok(), "{c} 패닉");
        assert!(r.unwrap().is_err(), "{c} 가 통과");
    }
    // (관찰 전용 단언 삭제) ts=2^53+1 은 현재 수락된다. 규격 1.6은 ts 상한을 정하지 않아 판단 근거가
    // 없으므로 core/OPEN_QUESTIONS.md에 남기고 여기서는 단언하지 않는다.
}

#[test]
fn j_uint64_strings() {
    let mk = |s: &str| {
        format!(r#"{{"transfer_id":"x","bytes_done":{s},"bytes_total":"0","speed_bps":"0"}}"#)
    };
    for bad in [
        "\"01\"",
        "\"+1\"",
        "\" 1\"",
        "\"1 \"",
        "\"\"",
        "\"0x10\"",
        "\"-0\"",
        "\"18446744073709551616\"",
        "\"１\"",
        "1",
        "1.0",
        "null",
        "true",
        "[]",
    ] {
        let r = Message::decode(MsgType::TransferStatus, mk(bad).as_bytes());
        assert!(r.is_err(), "bytes_done={bad} 가 통과: {r:?}");
    }
    for ok in ["\"0\"", "\"18446744073709551615\""] {
        assert!(Message::decode(MsgType::TransferStatus, mk(ok).as_bytes()).is_ok());
    }
}

#[test]
fn j_invalid_utf8_and_surrogates() {
    let bad: &[&[u8]] = &[
        b"{\"nonce\":\"\xff\"}",
        b"{\"nonce\":\"\xc0\xaf\"}",     // overlong
        b"{\"nonce\":\"\xed\xa0\x80\"}", // CESU 서로게이트
        b"{\"nonce\":\"\\ud800\"}",
        b"{\"nonce\":\"\\udc00\\ud800\"}",
        b"\xef\xbb\xbf{\"nonce\":\"a\"}", // BOM
        b"{\"nonce\":\"a\"}\x00",
        b"{\"nonce\":\"a\"} x",
        b"{\"nonce\":\"a\",}",
        b"[]",
        b"\"str\"",
        b"",
        b"null",
    ];
    for c in bad {
        let r = Message::decode(MsgType::Ping, c);
        assert_eq!(
            r.unwrap_err(),
            ErrorCode::Malformed,
            "{:?}",
            String::from_utf8_lossy(c)
        );
    }
}

#[test]
fn j_missing_vs_malformed_classification() {
    assert_eq!(
        Message::decode(MsgType::Ping, b"{}").unwrap_err(),
        ErrorCode::MissingField
    );
    // 필드 값에 "missing field" 문자열이 들어간 형식 오류가 MissingField 로 오분류되는지
    let r = Message::decode(MsgType::Ping, br#"{"nonce":5}"#);
    assert_eq!(r.unwrap_err(), ErrorCode::Malformed);
    // 알 수 없는 enum 값
    let r = Message::decode(MsgType::Bye, br#"{"reason":5}"#);
    assert_eq!(r.unwrap_err(), ErrorCode::Malformed);
}

#[test]
fn j_unknown_fields_ignored_even_big() {
    let r = Message::decode(
        MsgType::Ping,
        br#"{"nonce":"a","future":{"a":[1,2,{"b":null}]},"x":18446744073709551616}"#,
    );
    assert!(r.is_ok(), "{r:?}");
}

#[test]
fn j_other_roundtrip_changes_big_ints() {
    // Other 로 보존된 JSON 이 64비트 정수를 f64 로 망가뜨리는지(확장 메시지 전달 시)
    let src = br#"{"id":18446744073709551615,"neg":-9223372036854775808}"#;
    let m = Message::decode(MsgType::ExtMessage, src).unwrap();
    let out = m.encode().unwrap();
    let a: serde_json::Value = serde_json::from_slice(&out).unwrap();
    assert_eq!(
        a["id"].as_u64(),
        Some(u64::MAX),
        "Other 재직렬화: {}",
        String::from_utf8_lossy(&out)
    );
}

#[test]
fn j_data_type_via_decode_is_malformed() {
    assert_eq!(
        Message::decode(MsgType::FileData, b"{}").unwrap_err(),
        ErrorCode::Malformed
    );
}

// ───────────────── 3. SAS / HMAC 직렬화 모호성 ─────────────────

fn p256(seed: u8) -> Vec<u8> {
    let mut v = vec![
        0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x02, 0x01, 0x06, 0x08,
        0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x03, 0x01, 0x07, 0x03, 0x42, 0x00, 0x04,
    ];
    v.extend((0..64u8).map(|i| i.wrapping_mul(5).wrapping_add(seed)));
    v
}

/// SAS 계산 입력 묶음(테스트용 짧은 이름).
#[allow(clippy::too_many_arguments)]
fn sas_of(
    sn: &[u8],
    se: &[u8],
    na: &[u8; 16],
    nb: &[u8; 16],
    dn: &[u8; 16],
    de: &[u8; 16],
    ex: &[u8; 32],
) -> Sas {
    compute_sas(&SessionBinding {
        spki_new: sn,
        spki_existing: se,
        nonce_a: na,
        nonce_b: nb,
        device_id_new: dn,
        device_id_existing: de,
        tls_exporter: ex,
    })
}

#[test]
fn h_lp_unambiguous_for_splits() {
    assert_ne!(lp_concat(&[b"ab", b"c"]), lp_concat(&[b"a", b"bc"]));
    assert_ne!(lp_concat(&[b"", b"a"]), lp_concat(&[b"a", b""]));
    assert_ne!(lp_concat(&[b"a"]), lp_concat(&[b"a", b""]));
    assert_ne!(lp_concat(&[]), lp_concat(&[b""]));
}

#[test]
fn h_sas_swap_new_existing_differs() {
    let (a, b) = (vec![1u8; 91], vec![2u8; 91]);
    let n1 = [3u8; 16];
    let n2 = [4u8; 16];
    let d1 = [5u8; 16];
    let d2 = [6u8; 16];
    let ex = [7u8; 32];
    let s1 = sas_of(&a, &b, &n1, &n2, &d1, &d2, &ex);
    let s2 = sas_of(&b, &a, &n1, &n2, &d1, &d2, &ex);
    assert_ne!(s1.hash, s2.hash);
    let s3 = sas_of(&a, &b, &n2, &n1, &d1, &d2, &ex);
    assert_ne!(s1.hash, s3.hash);
    // TLS exporter(채널 바인딩)도 SAS를 바꾼다.
    let s4 = sas_of(&a, &b, &n1, &n2, &d1, &d2, &[8u8; 32]);
    assert_ne!(s1.hash, s4.hash);
}

#[test]
fn h_sas_variable_length_shift_attack() {
    // spki_new 끝 바이트를 spki_existing 앞으로 옮겨도 같은 SAS 가 되면 안 된다.
    let n = [0u8; 16];
    let d = [1u8; 16];
    let ex = [2u8; 32];
    let s1 = sas_of(b"AAAB", b"CCC", &n, &n, &d, &d, &ex);
    let s2 = sas_of(b"AAA", b"BCCC", &n, &n, &d, &d, &ex);
    assert_ne!(s1.hash, s2.hash);
}

#[test]
fn h_sas_nonce_length_not_enforced() {
    // 이전 관찰("길이를 검사하지 않음")은 해소됐다: nonce·device_id·exporter는 `[u8; N]` 타입이라
    // 잘못된 길이를 넘길 수 없다(컴파일 시 보장). 같은 입력은 같은 SAS, 한 바이트만 달라도 다르다.
    let (a, b) = (p256(1), p256(2));
    let (n, d, ex) = ([0u8; 16], [0u8; 16], [0u8; 32]);
    let s = sas_of(&a, &b, &n, &n, &d, &d, &ex);
    assert_eq!(s, sas_of(&a, &b, &n, &n, &d, &d, &ex));
    let mut n2 = n;
    n2[15] = 1;
    assert_ne!(s.hash, sas_of(&a, &b, &n, &n2, &d, &d, &ex).hash);
}

#[test]
fn h_sas_modulo_bias_value20() {
    // value20(0..=1,048,575) mod 1,000,000: 0..=48,575 이 두 번 나오는 편향은 규격이 6자리 유지로
    // 정한 사항(회의 결정 A-1). 형식만 확인한다.
    let s = Sas {
        hash: [0; 32],
        value20: 1_000_000,
        sas: 1_000_000 % 1_000_000,
    };
    assert_eq!(s.digits(), "000000");
}

#[test]
fn h_confirm_role_and_label_domain_separation() {
    let (sn, se) = (b"x".to_vec(), b"y".to_vec());
    let (na, nb, d1, d2, ex) = ([1u8; 16], [2u8; 16], [1u8; 16], [2u8; 16], [3u8; 32]);
    let bind = SessionBinding {
        spki_new: &sn,
        spki_existing: &se,
        nonce_a: &na,
        nonce_b: &nb,
        device_id_new: &d1,
        device_id_existing: &d2,
        tls_exporter: &ex,
    };
    let a = confirm_sign_target(Role::New, &bind);
    let b = confirm_sign_target(Role::Existing, &bind);
    assert_ne!(a, b);
    // SAS 입력과 CONFIRM 서명 대상은 라벨이 첫 필드라 접두가 다름
    assert_ne!(&a[..13], &lp_concat(&[LABEL_SAS.as_bytes()])[..13]);
    // exporter가 다르면 서명 대상도 다르다
    let ex2 = [4u8; 32];
    let bind2 = SessionBinding {
        tls_exporter: &ex2,
        ..bind
    };
    assert_ne!(a, confirm_sign_target(Role::New, &bind2));
}

fn proof_input<'a>(
    idn: &'a [u8; 16],
    cb: &'a [u8; 32],
    na: &'a [u8; 16],
    sn: &'a [u8],
    fp: &'a [u8; 32],
    ex: &'a [u8; 32],
) -> ProofInput<'a> {
    ProofInput {
        device_id_new: idn,
        commit_b: cb,
        nonce_a: na,
        spki_new: sn,
        fp_existing: fp,
        tls_exporter: ex,
    }
}

const GOOD_CODE: &str = "Q7K29XMD4PHT8WZ3";

#[test]
fn h_code_normalization_collisions() {
    let (idn, cb, na, fp, ex) = ([1u8; 16], [2u8; 32], [7u8; 16], [9u8; 32], [3u8; 32]);
    let sn = p256(1);
    let input = proof_input(&idn, &cb, &na, &sn, &fp, &ex);
    let base = pair_code_proof(GOOD_CODE, &input).unwrap();
    // 규격상 같아야 하는 것(대소문자·하이픈·ASCII 공백·Crockford 별칭)
    assert_eq!(
        base,
        pair_code_proof("q7k2-9xmd-4pht-8wz3", &input).unwrap()
    );
    assert_eq!(
        base,
        pair_code_proof(" Q7K2 9XMD 4PHT 8WZ3 ", &input).unwrap()
    );
    // 규격에 없는데 같아지던 것(전각·NBSP·결합 문자·유니코드 대문자 변환으로 ASCII가 되는 문자)은
    // 이제 모두 거부된다(정규화는 ASCII 전용, 유니코드 변환을 쓰지 않음).
    for (w, why) in [
        ("Ｑ7K29XMD4PHT8WZ3", "전각 Q"),
        ("Q7K29XMD4PHT8WZ3\u{00A0}", "NBSP"),
        ("Q7K29XMD4PHT8W\u{0070}\u{0301}", "p+결합 acute"),
        ("Q7K29XMD4PHT8Wſ3", "긴 s(ſ)"),
        ("ı7K29XMD4PHT8WZ3", "점 없는 i"),
    ] {
        assert_eq!(normalize_code(w), None, "{why}");
        assert_eq!(
            pair_code_proof(w, &input).err(),
            Some(ErrorCode::PairCodeInvalid),
            "{why}"
        );
    }
    assert!(!is_valid_code_format("Q7K29XMD4PHT8WZſ"));
}

#[test]
fn h_code_format_accepts_non_ascii_alias_in_verify() {
    let (idn, cb, na, fp, ex) = ([1u8; 16], [2u8; 32], [7u8; 16], [0u8; 32], [3u8; 32]);
    let sn = p256(1);
    let input = proof_input(&idn, &cb, &na, &sn, &fp, &ex);
    let p = pair_code_proof("ABCDEFGHJKMNPQRS", &input).unwrap();
    assert!(verify_pair_code_proof("ABCDEFGHJKMNPQRS", &input, &p));
    assert!(
        !verify_pair_code_proof("ABCDEFGHJKMNPQRſ", &input, &p),
        "verify 가 형식 검증 없이 'ſ'==S 로 증거를 받아줌"
    );
}

#[test]
fn h_proof_wrong_len_rejected() {
    let (idn, cb, na, fp, ex) = ([1u8; 16], [2u8; 32], [7u8; 16], [0u8; 32], [3u8; 32]);
    let sn = p256(1);
    let input = proof_input(&idn, &cb, &na, &sn, &fp, &ex);
    let p = pair_code_proof("ABCDEFGHJKMNPQRS", &input).unwrap();
    for bad in [&p[..31], &[][..]] {
        assert!(!verify_pair_code_proof("ABCDEFGHJKMNPQRS", &input, bad));
    }
    let mut longer = p.to_vec();
    longer.push(0);
    assert!(!verify_pair_code_proof("ABCDEFGHJKMNPQRS", &input, &longer));
}

#[test]
fn h_proof_fp_length_not_enforced() {
    // 지문(32바이트)·commit_b·exporter·device_id의 길이는 이제 타입이 강제한다(컴파일 시 보장).
    // 입력 하나라도 다르면 증거가 달라지는지(바인딩)만 확인한다.
    let (idn, cb, na, fp, ex) = ([1u8; 16], [2u8; 32], [7u8; 16], [0u8; 32], [3u8; 32]);
    let sn = p256(1);
    let base = pair_code_proof(GOOD_CODE, &proof_input(&idn, &cb, &na, &sn, &fp, &ex)).unwrap();
    let mut fp2 = fp;
    fp2[31] = 1;
    let mut cb2 = cb;
    cb2[0] ^= 1;
    let mut ex2 = ex;
    ex2[5] ^= 1;
    let mut id2 = idn;
    id2[0] ^= 1;
    for other in [
        pair_code_proof(GOOD_CODE, &proof_input(&idn, &cb, &na, &sn, &fp2, &ex)).unwrap(),
        pair_code_proof(GOOD_CODE, &proof_input(&idn, &cb2, &na, &sn, &fp, &ex)).unwrap(),
        pair_code_proof(GOOD_CODE, &proof_input(&idn, &cb, &na, &sn, &fp, &ex2)).unwrap(),
        pair_code_proof(GOOD_CODE, &proof_input(&id2, &cb, &na, &sn, &fp, &ex)).unwrap(),
    ] {
        assert_ne!(base, other);
    }
}

#[test]
fn h_pair_request_accepts_empty_or_garbage_spki() {
    let mk = |pk: String| PairRequest {
        device_id: "5f0c2a1e-8c52-4f6e-9a2b-1d3c4e5f6a7b".into(),
        name: "x".into(),
        platform: Platform::Macos,
        public_key: pk,
        key_alg: KeyAlg::P256,
        relay_uid: None,
        ts: None,
    };
    assert!(mk("".into()).decode_fields().is_err(), "빈 SPKI");
    assert!(mk(b64_encode(b"abc")).decode_fields().is_err());
    assert!(mk(b64_encode(&[0u8; 91])).decode_fields().is_err());
    assert_eq!(mk(b64_encode(&p256(3))).decode_fields().unwrap(), p256(3));
}

#[test]
fn h_pair_key_must_equal_tls_key() {
    let (a, b) = (p256(1), p256(2));
    assert!(bind_pair_key(&a, &a).is_ok());
    assert_eq!(bind_pair_key(&a, &b).err(), Some(ErrorCode::AuthFailed));
    assert_eq!(bind_pair_key(b"", b"").err(), Some(ErrorCode::Malformed));
    assert_eq!(bind_pair_key(&a, b"").err(), Some(ErrorCode::AuthFailed));
}

#[test]
fn h_pair_confirm_signature_len_and_b64_variants() {
    let ok = PairConfirm {
        sas_ok: true,
        signature: b64_encode(&[1; 64]),
    };
    assert!(ok.signature_bytes().is_ok());
    let urlsafe = PairConfirm {
        sas_ok: true,
        signature: b64_encode(&[0xfb; 64]).replace('+', "-").replace('/', "_"),
    };
    assert!(urlsafe.signature_bytes().is_err());
    let nopad = PairConfirm {
        sas_ok: true,
        signature: b64_encode(&[1; 64]).trim_end_matches('=').to_string(),
    };
    assert!(nopad.signature_bytes().is_err());
    let ws = PairConfirm {
        sas_ok: true,
        signature: format!("{}\n", b64_encode(&[1; 64])),
    };
    assert!(ws.signature_bytes().is_err());
}

#[test]
fn h_txt_truncate_boundaries() {
    let s = "가".repeat(11); // 33바이트
    assert_eq!(truncate_txt_name(&s).len(), 30);
    assert_eq!(truncate_txt_name("").len(), 0);
    // ZWJ 가족 이모지(25바이트)는 코드포인트 경계에서 자른다(그래핀 클러스터 보존 안 함: 규격 3.2).
    let e = "👨‍👩‍👧‍👦";
    let t = "x".repeat(10) + &e.repeat(2);
    let cut = truncate_txt_name(&t);
    assert!(cut.len() <= 32 && t.starts_with(cut));
}

// ───────────────── 4. 페어링 상태기계 ─────────────────

fn mode(now: u64, devices: usize) -> (std::rc::Rc<ManualClock>, PairingMode<RcClock>) {
    let c = std::rc::Rc::new(ManualClock::new(now));
    (c.clone(), PairingMode::new(RcClock(c), devices))
}
struct RcClock(std::rc::Rc<ManualClock>);
impl Clock for RcClock {
    fn now_ms(&self) -> u64 {
        self.0.now_ms()
    }
}

fn bound() -> TlsBoundKey {
    let k = p256(9);
    bind_pair_key(&k, &k).unwrap()
}

/// 연결 + PAIR_REQUEST(+ TLS 키 바인딩 통과).
fn request(m: &mut PairingMode<RcClock>) -> Result<(), ErrorCode> {
    m.open_connection()?;
    m.on_pair_request(&bound())
}

/// 연결 + 요청 + 올바른 코드 증거 -> SAS 대조 단계.
fn to_sas(m: &mut PairingMode<RcClock>) {
    request(m).unwrap();
    m.on_code_proof(true).unwrap();
    assert_eq!(m.stage(), Stage::AwaitingSas);
}

struct Sig(bool);
impl SigVerifier for Sig {
    fn verify_p256_sha256(&self, _: &[u8], _: &[u8], _: &[u8; 64]) -> bool {
        self.0
    }
}

/// 상대(새 기기)의 PAIR_CONFIRM을 검증해 상태기계에 넘길 입력을 만든다.
fn peer(sas_ok: bool, sig_ok: bool, signer: Role) -> Result<VerifiedConfirm, ErrorCode> {
    let (sn, se) = (p256(1), p256(2));
    let (na, nb, d1, d2, ex) = ([1u8; 16], [2u8; 16], [3u8; 16], [4u8; 16], [5u8; 32]);
    let bind = SessionBinding {
        spki_new: &sn,
        spki_existing: &se,
        nonce_a: &na,
        nonce_b: &nb,
        device_id_new: &d1,
        device_id_existing: &d2,
        tls_exporter: &ex,
    };
    verify_peer_confirm(
        &Sig(sig_ok),
        signer,
        &bind,
        &PairConfirm {
            sas_ok,
            signature: b64_encode(&[1; 64]),
        },
    )
}

fn good_peer() -> Result<VerifiedConfirm, ErrorCode> {
    peer(true, true, Role::New)
}

#[test]
fn p_expiry_boundary_119999_vs_120000() {
    let (c, mut m) = mode(1_000, 0);
    m.start().unwrap();
    c.advance(119_999);
    assert!(m.open_connection().is_ok(), "119.999초에 닫힘");
    let (c, mut m) = mode(1_000, 0);
    m.start().unwrap();
    c.advance(120_000);
    // 규격: "120초 후 자동 종료"
    assert_eq!(m.open_connection().unwrap_err(), ErrorCode::PairNotInMode);
}

#[test]
fn p_five_failures_global_across_connections_and_off_by_one() {
    let (_c, mut m) = mode(0, 0);
    m.start().unwrap();
    for i in 1..=4 {
        request(&mut m).unwrap();
        assert_eq!(
            m.on_code_proof(false).unwrap_err(),
            ErrorCode::PairCodeInvalid,
            "{i}"
        );
    }
    // 4회 실패 후 5번째 시도가 정답이면 통과한다(5번 틀리면 종료).
    request(&mut m).unwrap();
    assert!(m.on_code_proof(true).is_ok());
}

#[test]
fn p_after_fifth_failure_correct_code_rejected() {
    // 5번째 실패에서 모드가 끝나고, 이후에는 올바른 코드도 받지 않는다.
    // (이전 판의 "5번째에도 정답이면" 관찰 단언은 규격 4.3의 5회 종료 규칙과 같은 것을 더 좁게 본다.)
    let (_c, mut m) = mode(0, 0);
    m.start().unwrap();
    for _ in 0..5 {
        request(&mut m).unwrap();
        let _ = m.on_code_proof(false);
    }
    assert_eq!(m.stage(), Stage::Ended);
    assert_eq!(m.end_reason(), Some(EndReason::CodeAttemptsExceeded));
    assert_eq!(m.open_connection().unwrap_err(), ErrorCode::PairNotInMode);
    assert_eq!(
        m.on_pair_request(&bound()).unwrap_err(),
        ErrorCode::PairNotInMode
    );
    assert_eq!(m.on_code_proof(true).unwrap_err(), ErrorCode::PairNotInMode);
}

#[test]
fn p_start_resets_failure_counter_mid_mode() {
    // 모드가 살아 있는 중 start() 를 다시 부르면 PairBusy(2009)이고 카운터는 그대로다.
    let (_c, mut m) = mode(0, 0);
    m.start().unwrap();
    for _ in 0..4 {
        request(&mut m).unwrap();
        let _ = m.on_code_proof(false);
    }
    assert_eq!(m.code_failures(), 4);
    assert_eq!(m.start().unwrap_err(), ErrorCode::PairBusy);
    assert_eq!(
        m.code_failures(),
        4,
        "start() 재호출이 전역 실패 카운트를 되돌림(우회)"
    );
}

#[test]
fn p_start_during_awaiting_sas_drops_session_silently() {
    let (_c, mut m) = mode(0, 0);
    m.start().unwrap();
    to_sas(&mut m);
    assert_eq!(m.start().unwrap_err(), ErrorCode::PairBusy);
    assert_eq!(m.stage(), Stage::AwaitingSas);
}

#[test]
fn p_device_limit_not_updated_after_completion() {
    let (_c, mut m) = mode(0, 7);
    m.start().unwrap();
    to_sas(&mut m);
    m.on_local_sas_decision(true).unwrap();
    assert_eq!(m.on_peer_confirm(good_peer()).unwrap(), Progress::Completed);
    assert_eq!(m.paired_count(), 8);
    // 8대가 됐다. 같은 객체로 다시 시작하면 9번째를 거부해야 한다.
    m.start().unwrap();
    m.open_connection().unwrap();
    assert_eq!(
        m.on_pair_request(&bound()).unwrap_err(),
        ErrorCode::DeviceLimit,
        "완료 후 기기 수가 갱신되지 않아 9번째 기기가 페어링 가능"
    );
}

#[test]
fn p_eight_devices_allow_replacing_an_existing_one_but_reject_a_new_one() {
    // 8대여도 모드는 시작할 수 있고, 이미 등록된 기기의 교체는 허용하며 기기 수를 늘리지 않는다(규격 4.7).
    let (_c, mut m) = mode(0, 8);
    m.start().unwrap();
    m.open_connection().unwrap();
    m.on_pair_request_for(&bound(), true).unwrap();
    m.on_code_proof(true).unwrap();
    m.on_local_sas_decision(true).unwrap();
    assert_eq!(m.on_peer_confirm(good_peer()).unwrap(), Progress::Completed);
    assert_eq!(m.paired_count(), 8, "교체는 기기 수를 늘리지 않는다");
    // 새 기기는 2008, 모드 종료.
    m.start().unwrap();
    m.open_connection().unwrap();
    assert_eq!(
        m.on_pair_request_for(&bound(), false).unwrap_err(),
        ErrorCode::DeviceLimit
    );
    assert_eq!(m.end_reason(), Some(EndReason::DeviceLimit));
    // 교체 표시는 다음 모드로 넘어가지 않는다: 새 모드의 일반 요청은 다시 8대 검사를 받는다.
    m.start().unwrap();
    m.open_connection().unwrap();
    assert_eq!(
        m.on_pair_request(&bound()).unwrap_err(),
        ErrorCode::DeviceLimit
    );
}

#[test]
fn p_confirm_before_sas_stage_and_replays() {
    let (_c, mut m) = mode(0, 0);
    m.start().unwrap();
    // 연결도 없이 PAIR_CONFIRM
    assert!(m.on_peer_confirm(good_peer()).is_err());
    assert!(m.on_local_sas_decision(true).is_err());
    m.open_connection().unwrap();
    // PAIR_REQUEST 전에 CONFIRM
    assert!(m.on_peer_confirm(good_peer()).is_err());
    // PAIR_REQUEST 를 두 번(재시도)
    m.on_pair_request(&bound()).unwrap();
    assert!(m.on_pair_request(&bound()).is_err(), "두 번째 PAIR_REQUEST");
    // 코드 증거 전의 CONFIRM
    assert!(m.on_peer_confirm(good_peer()).is_err());
    m.on_code_proof(true).unwrap();
    assert!(
        m.on_pair_request(&bound()).is_err(),
        "AwaitingSas 에서 PAIR_REQUEST"
    );
    assert!(m.on_code_proof(true).is_err(), "증거 재전송");
}

#[test]
fn p_double_peer_confirm_and_local_replay_no_extra_completion() {
    let (_c, mut m) = mode(0, 0);
    m.start().unwrap();
    to_sas(&mut m);
    assert_eq!(m.on_peer_confirm(good_peer()).unwrap(), Progress::Continue);
    assert_eq!(m.on_peer_confirm(good_peer()).unwrap(), Progress::Continue);
    assert_eq!(m.on_local_sas_decision(true).unwrap(), Progress::Completed);
    assert_eq!(m.paired_count(), 1, "완료는 한 번만 센다");
    // 완료 후 재생
    assert!(m.on_local_sas_decision(true).is_err());
    assert!(m.on_peer_confirm(good_peer()).is_err());
    assert_eq!(m.paired_count(), 1);
}

#[test]
fn p_sas_timeout_boundaries_and_mode_expiry_precedence() {
    // 규격 4.3(회의 결정): 120초는 "코드를 쓸 수 있는 시간"이다. 코드 증거가 통과해 시작된 SAS
    // 대조는 모드 만료 시각을 넘어서도 자기 60초 창이 끝날 때까지 이어진다.
    let (c, mut m) = mode(0, 0);
    m.start().unwrap();
    c.advance(100_000);
    to_sas(&mut m); // SAS 시작 100s; 모드 만료(120s)는 SAS에 적용되지 않는다
    c.advance(19_999);
    assert!(m.on_local_sas_decision(true).is_ok(), "모드 만료 전");
    c.advance(1); // 120s 도달: 모드 만료 시각이지만 SAS는 계속
    assert_eq!(m.poll(), None);
    assert_eq!(m.stage(), Stage::AwaitingSas);
    assert_eq!(m.on_peer_confirm(good_peer()).unwrap(), Progress::Completed);
    // SAS 60초 창은 그대로 적용된다.
    let (c, mut m) = mode(0, 0);
    m.start().unwrap();
    c.advance(100_000);
    to_sas(&mut m);
    c.advance(60_000);
    assert_eq!(
        m.on_peer_confirm(good_peer()).unwrap_err(),
        ErrorCode::PairTimeout
    );
    assert_eq!(m.end_reason(), Some(EndReason::SasTimeout));
}

#[test]
fn p_sas_exactly_60s() {
    let (c, mut m) = mode(0, 0);
    m.start().unwrap();
    to_sas(&mut m);
    c.advance(59_999);
    assert!(m.on_local_sas_decision(true).is_ok());
    c.advance(1);
    assert_eq!(
        m.on_peer_confirm(good_peer()).unwrap_err(),
        ErrorCode::PairTimeout
    );
}

#[test]
fn p_reject_in_wrong_stage_changes_state() {
    // 모드가 꺼진(Idle) 상태 / 이미 끝난 상태에서 on_user_reject 는 상태를 바꾸지 않고 오류를 돌려준다.
    let (_c, mut m) = mode(0, 0);
    assert_eq!(m.on_user_reject(), Err(ErrorCode::PairNotInMode));
    assert_eq!(
        m.stage(),
        Stage::Idle,
        "Idle 상태에서 on_user_reject 가 상태를 바꿈"
    );
    m.start().unwrap();
    assert_eq!(m.on_user_reject(), Err(ErrorCode::PairNotInMode));
    assert_eq!(m.stage(), Stage::Listening);
}

#[test]
fn p_reject_after_completed_overwrites_end_reason() {
    let (_c, mut m) = mode(0, 0);
    m.start().unwrap();
    to_sas(&mut m);
    m.on_local_sas_decision(true).unwrap();
    m.on_peer_confirm(good_peer()).unwrap();
    assert_eq!(m.end_reason(), Some(EndReason::Completed));
    assert!(m.on_user_reject().is_err());
    assert_eq!(
        m.end_reason(),
        Some(EndReason::Completed),
        "완료된 페어링의 종료 사유를 거절이 덮어씀"
    );
}

#[test]
fn p_clock_going_backwards_extends_mode() {
    // 시계가 되감기면 만료로 본다(fail-closed): 모드가 영원히 살아 있게 하지 않는다.
    let (c2, mut m2) = mode(1_000_000, 0);
    m2.start().unwrap();
    c2.set(500_000);
    assert!(!m2.is_active(), "시계 역행 중에도 모드가 계속 살아 있음");
    assert_eq!(m2.end_reason(), Some(EndReason::Expired));
    // 정상 흐름은 영향 없다.
    let (c3, mut m3) = mode(1_000_000, 0);
    m3.start().unwrap();
    c3.set(1_000_000 + 119_999);
    assert!(m3.is_active());
}

#[test]
fn p_busy_and_connection_closed_semantics() {
    let (_c, mut m) = mode(0, 0);
    m.start().unwrap();
    m.open_connection().unwrap();
    assert_eq!(m.open_connection().unwrap_err(), ErrorCode::PairBusy);
    m.on_connection_closed();
    assert!(m.open_connection().is_ok());
    // 연결만 열고 아무것도 안 보내면 120초 동안 다른 연결을 막는다(모드 만료가 상한)
    assert_eq!(m.open_connection().unwrap_err(), ErrorCode::PairBusy);
}

#[test]
fn p_idle_cancel_and_poll_noops() {
    let (_c, mut m) = mode(0, 0);
    m.cancel();
    assert_eq!(m.stage(), Stage::Idle);
    assert!(m.poll().is_none());
    assert_eq!(m.open_connection().unwrap_err(), ErrorCode::PairNotInMode);
    assert_eq!(
        m.on_pair_request(&bound()).unwrap_err(),
        ErrorCode::PairNotInMode
    );
}

#[test]
fn p_u64_clock_overflow_no_panic() {
    let (c, mut m) = mode(u64::MAX - 10, 0);
    m.start().unwrap();
    c.advance(5);
    let _ = m.is_active();
    c.advance(u64::MAX); // 포화 덧셈: 래핑으로 시계가 되감기지 않는다
    let _ = m.is_active();
    let (_c, mut m) = mode(u64::MAX, 0);
    m.start().unwrap();
    let _ = m.open_connection();
}

#[test]
fn p_peer_confirm_wrong_signer_role_rejected() {
    // 새 기기의 CONFIRM이어야 한다. 기존 기기 역할의 서명이 오면 거부한다.
    let (_c, mut m) = mode(0, 0);
    m.start().unwrap();
    to_sas(&mut m);
    assert_eq!(
        m.on_peer_confirm(peer(true, true, Role::Existing))
            .unwrap_err(),
        ErrorCode::AuthFailed
    );
    assert_eq!(m.stage(), Stage::Ended);
}

#[test]
fn p_verified_confirm_is_the_only_input() {
    // 서명 불일치·sas_ok:false는 Verified가 만들어지지 않고 오류가 상태기계에 전달된다.
    assert_eq!(
        peer(true, false, Role::New).unwrap_err(),
        ErrorCode::AuthFailed
    );
    assert_eq!(
        peer(false, true, Role::New).unwrap_err(),
        ErrorCode::PairSasMismatch
    );
    let (_c, mut m) = mode(0, 0);
    m.start().unwrap();
    to_sas(&mut m);
    assert_eq!(
        m.on_peer_confirm(peer(true, false, Role::New)).unwrap_err(),
        ErrorCode::AuthFailed
    );
    assert_eq!(m.end_reason(), Some(EndReason::AuthFailed));
}

// ───────────────── 5. 파일명 ─────────────────

#[test]
fn n_reserved_names_variants() {
    for (inp, want) in [
        ("con", "_con"),
        ("CON.txt", "_CON.txt"),
        ("con .txt", "_con .txt"),
        ("con.", "_con"),
        ("con ", "_con"),
        (" con", "_con"),
        ("Nul.tar.gz", "_Nul.tar.gz"),
        ("com1", "_com1"),
        ("LPT9.x", "_LPT9.x"),
        ("con:", "con_"),
        ("aux..", "_aux"),
    ] {
        assert_eq!(sanitize_filename(inp).as_deref(), Ok(want), "{inp:?}");
    }
}

#[test]
fn n_reserved_not_names() {
    for inp in ["com0", "com10", "lpt0", "conn", "co n", "xcon", ".con"] {
        assert_eq!(sanitize_filename(inp).as_deref(), Ok(inp), "{inp:?}");
    }
    // Windows 예약 장치 이름 CONIN$ / CONOUT$ ('$' 는 치환 안 됨)도 접두 `_` 를 붙인다.
    assert_eq!(sanitize_filename("CONIN$").as_deref(), Ok("_CONIN$"));
    assert_eq!(sanitize_filename("CONOUT$").as_deref(), Ok("_CONOUT$"));
}

#[test]
fn n_superscript_reserved() {
    // COM¹, COM², COM³, LPT¹.. : Windows 10+ 에서 예약(초안 3에서 처리).
    for inp in ["COM¹", "COM²", "LPT³", "com¹.txt"] {
        let r = sanitize_filename(inp).unwrap();
        assert!(r.starts_with('_'), "{inp} -> {r}");
    }
}

#[test]
fn n_trailing_dots_spaces() {
    assert_eq!(sanitize_filename("a. . ."), Ok("a".to_string()));
    assert_eq!(sanitize_filename("a.txt. "), Ok("a.txt".to_string()));
    assert!(sanitize_filename("...").is_err());
    assert!(sanitize_filename(" ").is_err());
    assert!(sanitize_filename(". .").is_err());
    assert!(sanitize_filename("..").is_err());
    assert!(sanitize_filename(".").is_err());
    assert!(sanitize_filename(".. ").is_err());
    assert!(sanitize_filename("").is_err());
    // 앞 마침표는 유지
    assert_eq!(sanitize_filename(".bashrc").as_deref(), Ok(".bashrc"));
    // 치환 결과가 끝 마침표/공백이 되는 경우
    assert_eq!(sanitize_filename("a. :").as_deref(), Ok("a. _"));
}

#[test]
fn n_unicode_trailing_space_like() {
    // Windows 는 ASCII 공백/마침표만 제거한다. U+00A0, U+3000, U+FF0E, 마침표+ZWSP 는 규격상 그대로
    // 남는다(끝 공백·마침표 제거는 ASCII 한정).
    for inp in ["a\u{00A0}", "a\u{3000}", "a\u{FF0E}", "a.\u{200B}"] {
        assert_eq!(sanitize_filename(inp).as_deref(), Ok(inp), "{inp:?}");
    }
}

#[test]
fn n_dotdot_component_and_slash_forms() {
    for inp in [
        "../x",
        "..\\x",
        "a/..",
        "/etc/passwd",
        "C:\\x",
        "C:x",
        "c:",
        "\\\\srv\\x",
        "a\0b",
        "a\u{85}b",
        "a\u{202E}b",
        "a\u{2066}b",
        "a\u{200F}b",
    ] {
        assert!(sanitize_filename(inp).is_err(), "{inp:?}");
    }
    // 유니코드 슬래시 닮은 문자는 허용돼도 경로 구분자는 아님
    for inp in ["a\u{2215}b", "a\u{FF0F}b", "a\u{29F8}b", "a\u{2044}b"] {
        let r = sanitize_filename(inp).unwrap();
        assert!(!r.contains('/') && !r.contains('\\'));
    }
}

#[test]
fn n_bidi_and_invisibles_beyond_spec_list() {
    // 초안 3에서 금지: U+061C(ALM), U+206A..206F(폐기된 서식).
    for cp in [0x061C_u32, 0x206A, 0x206B, 0x206C, 0x206D, 0x206E, 0x206F] {
        let s = format!("a{}b.txt", char::from_u32(cp).unwrap());
        assert_eq!(
            sanitize_filename(&s),
            Err(ErrorCode::InvalidFilename),
            "U+{cp:04X}"
        );
    }
    // 아직 통과하는 것(OPEN_QUESTIONS): U+2028/2029, U+FEFF, U+180E, U+FFF9, U+FFFC.
    for cp in [0x2028_u32, 0x2029, 0xFEFF, 0x180E, 0xFFF9, 0xFFFC] {
        let s = format!("a{}b.txt", char::from_u32(cp).unwrap());
        assert!(sanitize_filename(&s).is_ok(), "U+{cp:04X}");
    }
    // 가장 위험: U+061C (bidi mark)는 U+200E/F 와 같은 부류
    assert!(
        sanitize_filename("exe\u{061C}.txt").is_err(),
        "U+061C ARABIC LETTER MARK(양방향 서식)가 통과"
    );
}

#[test]
fn n_nfc_idempotent_and_equal() {
    let nfd = "e\u{0301}.txt";
    let nfc = "\u{00E9}.txt";
    assert_eq!(sanitize_filename(nfd), sanitize_filename(nfc));
    // 한글 자모 -> 음절
    assert_eq!(
        sanitize_filename("\u{1112}\u{1161}\u{11AB}.txt").unwrap(),
        "한.txt"
    );
    // 결과가 NFC 인지(멱등성): sanitize(sanitize(x)) == sanitize(x)
    for s in [
        "a\u{0344}",
        "\u{FB1D}x",
        "\u{1D15E}y",
        "\u{212B}",
        "\u{2126}",
        "\u{0958}",
    ] {
        let a = sanitize_filename(s).unwrap();
        let b = sanitize_filename(&a).unwrap();
        assert_eq!(a, b, "{s:?}");
    }
}

#[test]
fn n_idempotent_reserved() {
    let a = sanitize_filename("con").unwrap();
    assert_eq!(sanitize_filename(&a).unwrap(), a);
    // 치환 후 예약 이름이 되는 경우 ("con:" -> "con_" 은 아님). "con|" -> "con_" 는 안 걸림.
    // 이미 정리된 이름을 다시 정리해도 안정해야 함
    for s in ["a:b", "x.", "con.txt.", "  a  ", "a?.txt"] {
        if let Ok(a) = sanitize_filename(s) {
            assert_eq!(sanitize_filename(&a).as_deref(), Ok(a.as_str()), "{s:?}");
        }
    }
}

#[test]
fn n_length_expansion_by_nfc_and_reserved_prefix() {
    // NFC 가 길이를 늘리는 문자: U+1D15E(4B)->8B, U+FB1D(3B)->4B, U+0344(2B)->4B
    let s = format!("{}.txt", "\u{1D15E}".repeat(62)); // 248+4 = 252B
    assert!(s.len() <= 255);
    let r = sanitize_filename(&s).unwrap();
    assert!(r.len() <= 255, "len={}", r.len());
    assert!(r.ends_with(".txt"));
    // 255바이트 예약 이름 + '_' 접두
    let s = format!("con.{}", "x".repeat(251));
    let r = sanitize_filename(&s).unwrap();
    assert!(r.len() <= 255);
    assert!(r.starts_with('_'));
    // 잘린 결과가 NFC 인지 / 끝이 점·공백이 아닌지
    let s = format!("{}. .{}", "a".repeat(250), "bcd");
    let r = sanitize_filename(&s[..s.len().min(255)]).unwrap();
    assert!(!r.ends_with('.') && !r.ends_with(' '));
}

#[test]
fn n_shorten_leaves_reserved_or_trailing_after_cut() {
    // 확장자가 매우 길어 stem 이 짧게 잘리면 stem 이 예약 이름이나 빈 문자열이 될 수 있다
    let s = format!("con.{}", "e".repeat(251)); // 255B
    let r = sanitize_filename(&s).unwrap();
    assert_eq!(r.len(), 255);
    assert!(r.starts_with("_co."), "{}", &r[..8]);
    // 잘린 stem 이 비어 있지 않아야 함
    assert!(
        !r.starts_with('.'),
        "stem 이 비어 '.'+확장자만 남음: {}",
        &r[..10]
    );
}

#[test]
fn n_with_suffix_and_dedupe_length_and_collisions() {
    let long = "a".repeat(251) + ".txt";
    assert!(with_suffix(&long, 2).len() <= 255);
    assert!(with_suffix(&long, 4_000_000_000).len() <= 255);
    let names: Vec<String> = ["A.txt", "a.TXT", "a.txt", "a (2).txt", "A (2).TXT"]
        .iter()
        .map(|s| s.to_string())
        .collect();
    let out = dedupe_names(&names);
    let keys: std::collections::HashSet<_> = out.iter().map(|n| collision_key(n)).collect();
    assert_eq!(keys.len(), out.len(), "{out:?}");
}

#[test]
fn n_case_fold_beyond_to_lowercase() {
    // 규격: case-fold. to_lowercase 근사로 놓치는 쌍
    let pairs = [
        ("ß", "SS"),
        ("ΑΣ", "ασ"),
        ("İ", "i̇"),
        ("ﬁ", "FI"),
        ("ǅ", "ǆ"),
        ("K", "k"),
        ("ſ", "s"),
    ];
    let mut missed = vec![];
    for (a, b) in pairs {
        let out = dedupe_names(&[a.to_string(), b.to_string()]);
        if out[0] == a && out[1] == b {
            missed.push((a, b));
        }
    }
    assert!(
        missed.is_empty(),
        "case-fold 충돌을 못 잡음(대소문자 비구분 FS 에서 덮어쓰기): {missed:?}"
    );
}

#[test]
fn n_dedupe_many_same_names_perf() {
    let names: Vec<String> = (0..200).map(|_| "a".repeat(255)).collect();
    let r = with_timeout(5000, move || dedupe_names(&names).len());
    assert!(r.is_some(), "dedupe 200개 동일 이름이 5초 초과");
}

#[test]
fn n_bytes_api() {
    assert_eq!(
        sanitize_filename_bytes(b"\xff"),
        Err(ErrorCode::InvalidFilename)
    );
    assert_eq!(
        sanitize_filename_bytes(b"\xed\xa0\x80"),
        Err(ErrorCode::InvalidFilename)
    );
    assert_eq!(
        sanitize_filename_bytes(b"\xc0\xaf"),
        Err(ErrorCode::InvalidFilename)
    );
    assert_eq!(
        sanitize_filename_bytes(&[b'a'; 256]),
        Err(ErrorCode::InvalidFilename)
    );
    assert!(sanitize_filename_bytes(&[b'a'; 255]).is_ok());
}

// ───────────────── 6. offer ─────────────────

const TID: &str = "5f0c2a1e-8c52-4f6e-9a2b-1d3c4e5f6a7b";

fn offer(files: Vec<(u64, u64)>, chunk: u64, route: Route) -> FileOffer {
    let total = files
        .iter()
        .map(|f| f.0)
        .fold(0u64, |a, b| a.wrapping_add(b));
    FileOffer {
        transfer_id: TID.into(),
        files: files
            .iter()
            .enumerate()
            .map(|(i, (size, cc))| FileEntry {
                file_index: i as u64,
                name: format!("f{i}.bin"),
                size: *size,
                sha256: None,
                mtime: None,
                mime: None,
                chunk_count: *cc,
                rel_path: None,
            })
            .collect(),
        total_size: total,
        chunk_size: chunk,
        route,
        origin: Origin::Manual,
        resume_token: None,
        folder: None,
        dirs: None,
        ts: None,
    }
}

#[test]
fn o_basic_and_chunk_boundaries() {
    let cs = 65536u64;
    assert!(validate_offer(&offer(vec![(cs, 1)], cs, Route::Direct), 1 << 20).is_ok());
    assert!(validate_offer(&offer(vec![(cs + 1, 2)], cs, Route::Direct), 1 << 20).is_ok());
    assert!(validate_offer(&offer(vec![(cs + 1, 1)], cs, Route::Direct), 1 << 20).is_err());
    assert!(validate_offer(&offer(vec![(1, 0)], cs, Route::Direct), 1 << 20).is_err());
    assert!(validate_offer(&offer(vec![(0, 1)], cs, Route::Direct), 1 << 20).is_err());
    assert!(validate_offer(&offer(vec![(0, 0)], cs, Route::Direct), 1 << 20).is_ok());
    // chunk_size 경계
    for (c, max, route, ok) in [
        (65535u64, 1u32 << 20, Route::Direct, false),
        (65536, 1 << 20, Route::Direct, true),
        (1_048_520, 1 << 20, Route::Direct, true),
        (1_048_521, u32::MAX, Route::Direct, false),
        (524_288, 1 << 20, Route::Relay, true),
        (524_289, 1 << 20, Route::Relay, false),
        (0, 1 << 20, Route::Direct, false),
        (65536, 0, Route::Direct, false),
        (u64::MAX, u32::MAX, Route::Direct, false),
    ] {
        let o = offer(vec![(1, 1)], c, route);
        assert_eq!(
            validate_offer(&o, max).is_ok(),
            ok,
            "chunk={c} max={max} {route:?}"
        );
    }
}

#[test]
fn o_overflow_sizes() {
    let cs = 65536u64;
    // size 합 u64 오버플로(wrapping 으로 total_size 를 맞춰 보낸다)
    let o = offer(
        vec![(u64::MAX, u64::MAX / cs + 1), (2, 1)],
        cs,
        Route::Direct,
    );
    assert!(validate_offer(&o, 1 << 20).is_err());
    // 한 파일이 u32 청크 수를 넘음
    let size = (u32::MAX as u64 + 1) * cs;
    let o = offer(vec![(size, u32::MAX as u64 + 1)], cs, Route::Direct);
    assert!(validate_offer(&o, 1 << 20).is_err());
    // 정확히 u32::MAX 청크
    let size = u32::MAX as u64 * cs;
    let o = offer(vec![(size, u32::MAX as u64)], cs, Route::Direct);
    // chunk_count 상한(4,194,304)을 넘으므로 3011.
    assert_eq!(
        validate_offer(&o, 1 << 20).unwrap_err(),
        ErrorCode::InconsistentOffer
    );
    // expected_chunk_count 극단
    assert_eq!(expected_chunk_count(u64::MAX, 1), Some(u64::MAX));
    assert_eq!(expected_chunk_count(u64::MAX, u64::MAX), Some(1));
    assert_eq!(expected_chunk_count(0, 5), Some(0));
    assert_eq!(expected_chunk_len(u64::MAX, 65536, u64::MAX), None);
}

#[test]
fn o_expected_chunk_len_overflow() {
    let r = catch_unwind(|| {
        expected_chunk_len(u64::MAX, 1, u64::MAX - 1);
        expected_chunk_len(u64::MAX, 1, u64::MAX);
        let _ = check_chunk(u64::MAX, 65536, u32::MAX, 10);
        let _ = check_chunk(0, 65536, 0, 0);
    });
    assert!(r.is_ok(), "오버플로 패닉");
}

#[test]
fn o_total_size_mismatch_and_relay_limit_order() {
    let cs = 65536;
    let mut o = offer(vec![(10, 1)], cs, Route::Direct);
    o.total_size = 11;
    assert_eq!(
        validate_offer(&o, 1 << 20).unwrap_err(),
        ErrorCode::InconsistentOffer
    );
    // 중계 2 GB 경계
    let n = 2_000_000_000u64;
    let cc = n.div_ceil(524_288);
    let o = offer(vec![(n, cc)], 524_288, Route::Relay);
    assert!(validate_offer(&o, 1 << 20).is_ok());
    let o = offer(
        vec![(n + 1, (n + 1).div_ceil(524_288))],
        524_288,
        Route::Relay,
    );
    assert_eq!(
        validate_offer(&o, 1 << 20).unwrap_err(),
        ErrorCode::RelaySizeLimit
    );
    // 같은 크기 직접 경로는 허용
    let o = offer(
        vec![(n + 1, (n + 1).div_ceil(524_288))],
        524_288,
        Route::Direct,
    );
    assert!(validate_offer(&o, 1 << 20).is_ok());
}

#[test]
fn o_file_count_and_index() {
    let cs = 65536;
    let files: Vec<(u64, u64)> = (0..200).map(|_| (0, 0)).collect();
    assert!(validate_offer(&offer(files, cs, Route::Direct), 1 << 20).is_ok());
    let files: Vec<(u64, u64)> = (0..201).map(|_| (0, 0)).collect();
    assert!(validate_offer(&offer(files, cs, Route::Direct), 1 << 20).is_err());
    assert!(validate_offer(&offer(vec![], cs, Route::Direct), 1 << 20).is_err());
    let mut o = offer(vec![(0, 0), (0, 0)], cs, Route::Direct);
    o.files[1].file_index = 0;
    assert!(validate_offer(&o, 1 << 20).is_err());
    let mut o = offer(vec![(0, 0)], cs, Route::Direct);
    o.files[0].file_index = u64::from(u32::MAX) + 1; // 0 과 u32 절단 시 같아지는지
    assert!(validate_offer(&o, 1 << 20).is_err());
}

#[test]
fn o_sha256_variants() {
    let cs = 65536;
    let mut o = offer(vec![(5, 1)], cs, Route::Direct);
    for (h, ok) in [
        ("a".repeat(64), true),
        ("A".repeat(64), true),
        ("a".repeat(63), false),
        ("a".repeat(65), false),
        ("g".repeat(64), false),
        (String::new(), false),
        ("é".repeat(32), false),
    ] {
        o.files[0].sha256 = Some(h.clone());
        assert_eq!(validate_offer(&o, 1 << 20).is_ok(), ok, "{h:?}");
    }
    // 0바이트 + 틀린 해시, 올바른 해시(대문자)
    let mut o = offer(vec![(0, 0)], cs, Route::Direct);
    o.files[0].sha256 =
        Some("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855".to_uppercase());
    assert!(validate_offer(&o, 1 << 20).is_ok());
    o.files[0].sha256 = Some("0".repeat(64));
    assert!(validate_offer(&o, 1 << 20).is_err());
}

#[test]
fn o_transfer_id_forms() {
    let cs = 65536;
    let mut o = offer(vec![(0, 0)], cs, Route::Direct);
    for (id, ok) in [
        (TID.to_string(), true),
        (TID.to_uppercase(), true),
        (TID.replace('-', ""), false),
        (format!("{{{TID}}}"), false),
        (format!("{TID} "), false),
        ("0".repeat(36), false),
        ("éééééééé-éééé-éééé-éééé-éééééééééééé".to_string(), false),
    ] {
        o.transfer_id = id.clone();
        let r = catch_unwind(AssertUnwindSafe(|| validate_offer(&o, 1 << 20)));
        assert!(r.is_ok(), "패닉 {id:?}");
        assert_eq!(r.unwrap().is_ok(), ok, "{id:?}");
    }
}

#[test]
fn o_whole_offer_rejected_for_one_bad_name_and_dedupe_result() {
    let cs = 65536;
    let mut o = offer(vec![(0, 0), (0, 0)], cs, Route::Direct);
    o.files[0].name = "A.txt".into();
    o.files[1].name = "a.txt".into();
    let v = validate_offer(&o, 1 << 20).unwrap();
    assert_eq!(v.saved_names, vec!["A.txt", "a (2).txt"]);
    o.files[1].name = "../x".into();
    assert_eq!(
        validate_offer(&o, 1 << 20).unwrap_err(),
        ErrorCode::InvalidFilename
    );
}

#[test]
fn o_surrogate_name_in_json_maps_to_3008_per_spec() {
    // 규격 5.7(초안 3): JSON 경로의 단독 서로게이트는 JSON 파싱 단계에서 1004, 바이트 API는 3008.
    let j = format!(
        r#"{{"transfer_id":"{TID}","files":[{{"file_index":0,"name":"\ud800.txt","size":"0","chunk_count":0}}],"total_size":"0","chunk_size":65536,"route":"direct","origin":"manual"}}"#
    );
    let e = Message::decode(MsgType::FileOffer, j.as_bytes()).unwrap_err();
    assert_eq!(e, ErrorCode::Malformed, "JSON 경로에서는 {e:?}");
    assert_eq!(
        sanitize_filename_bytes(b"\xed\xa0\x80.txt"),
        Err(ErrorCode::InvalidFilename)
    );
}

#[test]
fn o_json_offer_numeric_pitfalls() {
    let base = |files: &str, cs: &str| {
        format!(
            r#"{{"transfer_id":"{TID}","files":[{files}],"total_size":"0","chunk_size":{cs},"route":"direct","origin":"manual"}}"#
        )
    };
    for (f, cs) in [
        (
            r#"{"file_index":0,"name":"a","size":"0","chunk_count":0.0}"#,
            "65536",
        ),
        (
            r#"{"file_index":0,"name":"a","size":"0","chunk_count":-0}"#,
            "65536",
        ),
        (
            r#"{"file_index":0,"name":"a","size":"0","chunk_count":1e0}"#,
            "65536",
        ),
        (
            r#"{"file_index":0,"name":"a","size":"0","chunk_count":0}"#,
            "65536.0",
        ),
        (
            r#"{"file_index":0,"name":"a","size":"0","chunk_count":0}"#,
            "\"65536\"",
        ),
    ] {
        let r = Message::decode(MsgType::FileOffer, base(f, cs).as_bytes());
        assert!(r.is_err(), "{f} cs={cs} 가 통과");
    }
}

// ───────────────── 7. 재개 비트맵 ─────────────────

#[test]
fn b_ranges_overlap_reverse_unsorted() {
    let b = ChunkBitmap::from_ranges(100, &[[50, 60], [0, 10], [5, 55], [99, 99]]).unwrap();
    assert_eq!(b.ranges(), vec![[0, 60], [99, 99]]);
    assert_eq!(b.received(), 62);
    assert_eq!(
        ChunkBitmap::from_ranges(10, &[[5, 4]]).unwrap_err(),
        ErrorCode::Malformed
    );
    assert_eq!(
        ChunkBitmap::from_ranges(10, &[[0, 10]]).unwrap_err(),
        ErrorCode::ChunkOutOfRange
    );
    assert_eq!(
        ChunkBitmap::from_ranges(0, &[[0, 0]]).unwrap_err(),
        ErrorCode::ChunkOutOfRange
    );
    assert!(ChunkBitmap::from_ranges(0, &[]).unwrap().is_complete());
    assert_eq!(
        ChunkBitmap::from_ranges(u32::MAX, &[[u32::MAX, u32::MAX]]).unwrap_err(),
        ErrorCode::InconsistentOffer // chunk_count 상한(4,194,304) 초과
    );
}

#[test]
fn b_ack_through_edges() {
    for n in [0u32, 1, 63, 64, 65, 127, 128, 129] {
        let mut b = ChunkBitmap::new(n).unwrap();
        assert_eq!(b.ack_through(), -1);
        for i in 0..n {
            b.record(i).unwrap();
            assert_eq!(b.ack_through(), i as i64, "n={n} i={i}");
        }
        assert!(b.is_complete());
        // 뒤에서부터 채우면 -1
        let mut r = ChunkBitmap::new(n).unwrap();
        for i in (1..n).rev() {
            r.record(i).unwrap();
        }
        assert_eq!(r.ack_through(), -1);
    }
}

#[test]
fn b_bytes_roundtrip_and_trailing_bits() {
    for n in [1u32, 7, 8, 9, 15, 16, 17, 64, 65] {
        let mut b = ChunkBitmap::new(n).unwrap();
        for i in (0..n).step_by(3) {
            b.record(i).unwrap();
        }
        let bytes = b.to_bytes();
        assert_eq!(ChunkBitmap::from_bytes(n, &bytes).unwrap(), b, "n={n}");
        if n % 8 != 0 {
            let mut bad = bytes.clone();
            *bad.last_mut().unwrap() |= 1;
            assert!(ChunkBitmap::from_bytes(n, &bad).is_err(), "n={n} 남는 비트");
        }
        let mut longer = bytes.clone();
        longer.push(0);
        assert!(ChunkBitmap::from_bytes(n, &longer).is_err());
    }
    assert!(ChunkBitmap::from_bytes(0, &[]).is_ok());
    assert!(ChunkBitmap::from_bytes(0, &[0]).is_err());
    // base64 변형
    assert!(ChunkBitmap::from_base64(8, "gA").is_err()); // 패딩 없음
    assert!(ChunkBitmap::from_base64(8, "gA==").is_ok());
    assert!(ChunkBitmap::from_base64(8, "gB==").is_err()); // 비정규 trailing bits
    assert!(ChunkBitmap::from_base64(8, "gA==\n").is_err());
}

#[test]
fn b_wire_threshold_and_roundtrip() {
    let n = 5000u32;
    let mut b = ChunkBitmap::new(n).unwrap();
    for i in (0..4000).step_by(2) {
        b.record(i).unwrap(); // 2000 구간
    }
    assert!(matches!(b.to_wire(), HaveWire::Ranges(r) if r.len() == 2000));
    b.record(4002).unwrap(); // 2001 구간
    match b.to_wire() {
        HaveWire::Bitmap(s) => assert_eq!(ChunkBitmap::from_base64(n, &s).unwrap(), b),
        w => panic!("2001 구간인데 {w:?}"),
    }
}

#[test]
fn b_to_have_entry_ignores_2000_range_cap() {
    // 규격 5.6: 범위가 2000개를 넘으면 have_bitmap. to_have_entry 는 무조건 ranges 를 만든다.
    let n = 40_000u32;
    let mut b = ChunkBitmap::new(n).unwrap();
    for i in (0..n).step_by(2) {
        b.record(i).unwrap();
    }
    // 구간이 2,000개를 넘으면 have_bitmap 항목으로 바뀐다.
    match b.to_have_entry(0) {
        HaveItem::Bitmap(e) => {
            assert_eq!(e.file_index, 0);
            assert_eq!(ChunkBitmap::from_base64(n, &e.bitmap).unwrap(), b);
        }
        HaveItem::Ranges(e) => panic!("to_have_entry 가 {} 구간을 만듦(>2000)", e.ranges.len()),
    }
}

#[test]
fn b_resume_with_many_ranges_exceeds_frame_limit() {
    let n = 40_000u32;
    let mut b = ChunkBitmap::new(n).unwrap();
    for i in (0..n).step_by(2) {
        b.record(i).unwrap();
    }
    let (have, maps) = build_have(&[(0, &b)]);
    assert!(have.is_empty() && maps.len() == 1);
    let m = Message::TransferResume(TransferResume {
        transfer_id: TID.into(),
        have: None,
        have_bitmap: Some(maps),
        resume_token: None,
        request_have: None,
    });
    let body = m.encode().unwrap();
    let r = encode_frame(MsgType::TransferResume, Flags::control(), [0; 16], 1, &body);
    assert!(
        r.is_ok(),
        "RESUME 가 64KiB 제어 프레임 한도를 넘음({}B). to_wire 를 쓰지 않으면 재개 불가",
        body.len()
    );
}

#[test]
fn b_decode_accepts_over_2000_ranges_and_both_forms() {
    let ranges: Vec<String> = (0..5000)
        .map(|i| format!("[{},{}]", i * 2, i * 2))
        .collect();
    let j = format!(
        r#"{{"transfer_id":"{TID}","have":[{{"file_index":0,"ranges":[{}]}}]}}"#,
        ranges.join(",")
    );
    assert!(j.len() < 65536);
    let r = Message::decode(MsgType::TransferResume, j.as_bytes());
    assert!(
        r.is_err(),
        "구간 5000개(>2000)를 have 로 받아줌(규격: have_bitmap 사용)"
    );
    // have 와 have_bitmap 동시 지정
    let j = format!(r#"{{"transfer_id":"{TID}","have":[],"have_bitmap":[]}}"#);
    let r = Message::decode(MsgType::TransferResume, j.as_bytes());
    // 한 메시지에 have 와 have_bitmap 을 함께 쓰는 것은 허용된다(파일마다 다른 표현, 규격 5.6).
    assert!(r.is_ok());
    // [[1,2,3]], [[-1,2]]
    for bad in [
        "[[1,2,3]]",
        "[[-1,2]]",
        "[[1]]",
        "[[1.5,2]]",
        "[[4294967296,4294967297]]",
    ] {
        let j = format!(r#"{{"transfer_id":"{TID}","have":[{{"file_index":0,"ranges":{bad}}}]}}"#);
        assert!(
            Message::decode(MsgType::TransferResume, j.as_bytes()).is_err(),
            "{bad}"
        );
    }
}

#[test]
fn b_huge_range_cpu_blowup() {
    // 상한(4,194,304) 크기의 비트맵에 구간 하나 [0, N-1]: 워드 단위 연산이라 즉시 끝난다.
    let n: u32 = MAX_CHUNK_COUNT;
    let r = with_timeout(3000, move || {
        ChunkBitmap::from_ranges(n, &[[0, n - 1]]).map(|b| b.received())
    });
    let (v, d) = r.expect("상한 크기 구간 하나가 3초 안에 끝나지 않음");
    assert_eq!(v, Ok(n));
    assert!(d < Duration::from_secs(1), "{d:?}");
    // 상한을 넘는 chunk_count 는 구간 계산 전에 거부된다(u32::MAX 포함).
    assert_eq!(
        ChunkBitmap::from_ranges(u32::MAX, &[[0, u32::MAX - 1]]).unwrap_err(),
        ErrorCode::InconsistentOffer
    );
}

#[test]
fn b_many_overlapping_ranges_cpu_blowup() {
    // 겹치는 큰 구간 수백 개: 길이 합계가 chunk_count 를 넘으면 곧바로 거부된다(곱셈적 반복 없음).
    let n: u32 = 4_000_000;
    let ranges: Vec<[u32; 2]> = (0..300).map(|_| [0, n - 1]).collect();
    let r = with_timeout(3000, move || ChunkBitmap::from_ranges(n, &ranges).err());
    assert_eq!(r.expect("3초 초과").0, Some(ErrorCode::Malformed));
    // 2,000개 초과 구간도 구간 수 한도로 거부
    let many: Vec<[u32; 2]> = (0..2001u32).map(|i| [i * 2, i * 2]).collect();
    assert_eq!(
        ChunkBitmap::from_ranges(10_000, &many).unwrap_err(),
        ErrorCode::Malformed
    );
}

#[test]
fn b_new_huge_count_alloc() {
    // 상한 초과 chunk_count 는 할당 없이 3011 로 거부된다(예전: u32::MAX -> 512 MiB 할당).
    assert_eq!(
        ChunkBitmap::new(u32::MAX).unwrap_err(),
        ErrorCode::InconsistentOffer
    );
    assert_eq!(
        ChunkBitmap::new(MAX_CHUNK_COUNT + 1).unwrap_err(),
        ErrorCode::InconsistentOffer
    );
    // 상한 크기의 빈 비트맵: 워드 단위로 건너뛰므로 즉시 끝난다.
    let r = with_timeout(3000, || {
        let b = ChunkBitmap::new(MAX_CHUNK_COUNT).unwrap();
        (b.missing_ranges().len(), b.ranges().len(), b.ack_through())
    });
    let (v, d) = r.expect("상한 크기 missing_ranges 가 3초 초과");
    assert_eq!(v, (1, 0, -1));
    assert!(d < Duration::from_secs(1), "{d:?}");
    // 번갈아 찍은 최악 입력도 구간 수에 비례한 시간에 끝난다.
    let r = with_timeout(5000, || {
        let mut b = ChunkBitmap::new(MAX_CHUNK_COUNT).unwrap();
        for i in (0..MAX_CHUNK_COUNT).step_by(2) {
            b.record(i).unwrap();
        }
        (b.ranges().len(), b.to_wire())
    });
    let ((n, w), _) = r.expect("교차 패턴이 5초 초과");
    assert_eq!(n, 2_097_152);
    assert!(matches!(w, HaveWire::Bitmap(_)));
}

#[test]
fn b_record_duplicate_and_oob() {
    let mut b = ChunkBitmap::new(3).unwrap();
    assert_eq!(b.record(1), Ok(true));
    assert_eq!(b.record(1), Ok(false));
    assert_eq!(b.record(3), Err(ErrorCode::ChunkOutOfRange));
    assert_eq!(b.record(u32::MAX), Err(ErrorCode::ChunkOutOfRange));
    assert!(!b.contains(u32::MAX));
    assert_eq!(b.received(), 1);
}

#[test]
fn b_window_check_edges() {
    assert_eq!(check_window(7, -1, 8), Ok(()));
    assert_eq!(check_window(8, -1, 8), Err(ErrorCode::WindowExceeded));
    assert_eq!(check_window(0, -1, 0), Err(ErrorCode::WindowExceeded)); // window 0 이면 아무것도 못 받음
    assert!(
        catch_unwind(|| check_window(u32::MAX, i64::MAX, u32::MAX)).is_ok(),
        "i64 오버플로 패닉"
    );
    assert!(catch_unwind(|| check_window(0, i64::MIN, 0)).is_ok());
    assert_eq!(check_window(u32::MAX, i64::MAX - 1, u32::MAX), Ok(()));
}

// ───────────────── 8. 사용량 ─────────────────

fn kst_ms(y: i64, m: u32, d: u32, hh: u64, mm: u64, ss: u64, ms: u64) -> u64 {
    // days_from_civil
    let yy = if m <= 2 { y - 1 } else { y };
    let era = yy.div_euclid(400);
    let yoe = yy.rem_euclid(400);
    let mp = if m > 2 { m - 3 } else { m + 9 } as i64;
    let doy = (153 * mp + 2) / 5 + d as i64 - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    let days = era * 146_097 + doe - 719_468;
    (days as u64) * 86_400_000 + hh * 3_600_000 + mm * 60_000 + ss * 1000 + ms - 9 * 3_600_000
}

#[test]
fn u_month_key_boundaries() {
    assert_eq!(
        kst_month_key(kst_ms(2026, 12, 31, 23, 59, 59, 999)),
        "2026-12"
    );
    assert_eq!(kst_month_key(kst_ms(2027, 1, 1, 0, 0, 0, 0)), "2027-01");
    assert_eq!(kst_month_key(kst_ms(2027, 1, 1, 0, 0, 0, 0) - 1), "2026-12");
    assert_eq!(
        kst_month_key(kst_ms(2028, 2, 29, 23, 59, 59, 999)),
        "2028-02"
    );
    assert_eq!(kst_month_key(kst_ms(2028, 3, 1, 0, 0, 0, 0)), "2028-03");
    assert_eq!(
        kst_month_key(kst_ms(2100, 2, 28, 23, 59, 59, 999)),
        "2100-02"
    ); // 2100 은 평년
    assert_eq!(kst_month_key(kst_ms(2100, 3, 1, 0, 0, 0, 0)), "2100-03");
    assert_eq!(kst_month_key(0), "1970-01");
    // UTC 로는 전달이지만 KST 로는 이번 달
    assert_eq!(kst_month_key(kst_ms(2026, 6, 1, 0, 0, 0, 0)), "2026-06");
    assert_eq!(
        next_reset_at_ms(kst_ms(2026, 12, 31, 23, 59, 59, 999)),
        kst_ms(2027, 1, 1, 0, 0, 0, 0)
    );
    assert_eq!(
        next_reset_at_ms(kst_ms(2028, 1, 31, 12, 0, 0, 0)),
        kst_ms(2028, 2, 1, 0, 0, 0, 0)
    );
    assert_eq!(
        next_reset_at_ms(kst_ms(2027, 1, 1, 0, 0, 0, 0)),
        kst_ms(2027, 2, 1, 0, 0, 0, 0)
    );
}

#[test]
fn u_days_until_reset_edges() {
    let first = kst_ms(2026, 12, 1, 0, 0, 0, 0);
    assert_eq!(days_until_reset(first), 31);
    assert_eq!(days_until_reset(kst_ms(2026, 12, 31, 23, 59, 59, 999)), 1);
    assert_eq!(days_until_reset(kst_ms(2026, 12, 30, 23, 59, 59, 999)), 2);
    assert_eq!(days_until_reset(kst_ms(2028, 2, 1, 0, 0, 0, 0)), 29);
}

#[test]
fn u_extreme_epoch_no_panic() {
    for t in [
        0u64,
        1,
        u64::MAX,
        u64::MAX - 1,
        i64::MAX as u64,
        i64::MAX as u64 + 1,
        i64::MAX as u64 - 1,
        9 * 3_600_000 - 1,
    ] {
        for (name, f) in [
            (
                "kst_month_key",
                (|t| {
                    let _ = kst_month_key(t);
                }) as fn(u64),
            ),
            ("next_reset_at_ms", |t| {
                let _ = next_reset_at_ms(t);
            }),
            ("days_until_reset", |t| {
                let _ = days_until_reset(t);
            }),
        ] {
            assert!(catch_unwind(|| f(t)).is_ok(), "{name}(epoch_ms={t}) 패닉");
        }
    }
}

#[test]
fn u_reservation_exact_limit() {
    let c = ManualClock::new(kst_ms(2026, 12, 7, 12, 0, 0, 0));
    let mut u = MonthlyUsage::new(&c);
    // 가산 후 정확히 9,000,000,000 이 되는 원본: 8,181,818,181 (x1.1 = 8,999,999,999.1 -> 올림 9,000,000,000)
    assert_eq!(with_surcharge(8_181_818_181), 9_000_000_000);
    assert_eq!(u.try_reserve(8_181_818_181), Ok(9_000_000_000));
    assert_eq!(u.remaining_bytes(), 0);
    assert!(
        u.try_reserve(0).is_ok(),
        "0 바이트 예약은 한도 도달 상태에서도 허용"
    );
    assert!(u.try_reserve(1).is_err());
    let mut u = MonthlyUsage::new(&c);
    assert!(u.try_reserve(8_181_818_182).is_err());
    assert_eq!(u.reserved_bytes(), 0, "실패한 예약이 상태를 바꿈");
}

#[test]
fn u_overflow_inputs() {
    let c = ManualClock::new(kst_ms(2026, 12, 7, 12, 0, 0, 0));
    let mut u = MonthlyUsage::new(&c);
    assert!(u.try_reserve(u64::MAX).is_err());
    assert_eq!(u.reserved_bytes(), 0);
    assert_eq!(with_surcharge(u64::MAX), u64::MAX);
    assert_eq!(with_surcharge(0), 0);
    assert_eq!(with_surcharge(1), 2); // 1.1 -> 올림 2: 1바이트가 2바이트로 과금(규격 확인)
    let mut u = MonthlyUsage::restore(&c, "2026-12", u64::MAX, u64::MAX, 0, 0, false);
    assert!(u.try_reserve(1).is_err());
    u.record_download(u64::MAX);
    // 이 전송이 잡은 적 없는 예약분은 환급하지 않는다(다른 전송의 예약을 깎지 않음).
    u.release(&mut Reservation::new(), u64::MAX);
    assert_eq!(u.reserved_bytes(), u64::MAX);
    assert_eq!(u.remaining_bytes(), 0);
    let mut u = MonthlyUsage::new(&c);
    assert!(u.try_count_small(u64::MAX).is_err());
    assert_eq!(u.remaining_bytes(), 9_000_000_000);
}

#[test]
fn u_small_limits_exact() {
    let c = ManualClock::new(kst_ms(2026, 12, 7, 12, 0, 0, 0));
    let mut u = MonthlyUsage::new(&c);
    assert!(
        u.try_count_small(100_000_000).is_ok(),
        "정확히 100 MB 는 허용"
    );
    assert!(u.try_count_small(0).is_ok(), "0바이트 건은 건수만 증가");
    assert!(u.try_count_small(1).is_err());
    let mut u = MonthlyUsage::new(&c);
    for i in 0..30_000 {
        assert!(u.try_count_small(0).is_ok(), "{i}");
    }
    assert!(u.try_count_small(0).is_err(), "30,001번째");
}

#[test]
fn u_small_error_remaining_when_count_binding() {
    let c = ManualClock::new(kst_ms(2026, 12, 7, 12, 0, 0, 0));
    let mut u = MonthlyUsage::new(&c);
    for _ in 0..30_000 {
        u.try_count_small(1).unwrap();
    }
    let e = u.try_count_small(1).unwrap_err();
    // 건수 한도로 막혔으면 남은 바이트가 있어도 더 보낼 수 없으므로 remaining_bytes 는 0(규격 6.5).
    assert_eq!(e.scope, QuotaScope::Small);
    assert_eq!(e.remaining_bytes, 0, "{e:?}");
}

#[test]
fn u_month_rollover_resets_everything() {
    let c = ManualClock::new(kst_ms(2026, 12, 31, 23, 59, 59, 999));
    let mut u = MonthlyUsage::new(&c);
    u.try_reserve(8_000_000_000).unwrap();
    assert!(u.take_warning());
    c.advance(1);
    assert_eq!(u.reserved_bytes(), 0);
    assert_eq!(u.month(), "2027-01");
    assert!(!u.take_warning());
    assert_eq!(u.reset_at(), kst_ms(2027, 2, 1, 0, 0, 0, 0));
}

#[test]
fn u_clock_regression_resets_quota() {
    // 월 키가 "다르기만 하면" 초기화한다. 시계를 지난달로 되돌렸다가 다시 돌리면 한도가 리셋된다.
    let c = ManualClock::new(kst_ms(2026, 12, 15, 12, 0, 0, 0));
    let mut u = MonthlyUsage::new(&c);
    u.try_reserve(8_000_000_000).unwrap();
    let used = u.reserved_bytes();
    c.set(kst_ms(2026, 11, 15, 12, 0, 0, 0)); // 지난달로 (기기 시계 조작 / serverTimeOffset 보정 오류)
    let _ = u.reserved_bytes();
    c.set(kst_ms(2026, 12, 15, 12, 0, 0, 0));
    assert_eq!(
        u.reserved_bytes(),
        used,
        "시계 역행 왕복으로 월 사용량이 0 으로 리셋됨(한도 우회)"
    );
}

#[test]
fn u_restore_future_month_and_garbage() {
    let c = ManualClock::new(kst_ms(2026, 12, 15, 12, 0, 0, 0));
    // 저장된 월이 미래면 그 월을 "이미 본 최대 월"로 유지하고 값도 보존한다(월은 되돌아가지 않음).
    let mut u = MonthlyUsage::restore(&c, "2027-01", 8_900_000_000, 0, 0, 0, false);
    assert_eq!(u.month(), "2027-01");
    assert_eq!(u.reserved_bytes(), 8_900_000_000);
    // 쓰레기 월 문자열은 무시하고 현재 월로 새로 시작한다.
    for bad in [
        "",
        "garbage",
        "2026-13",
        "2026-00",
        "２０２６-１２",
        "2026-1",
    ] {
        let mut g = MonthlyUsage::restore(&c, bad, 5, 5, 5, 5, true);
        assert_eq!(g.month(), "2026-12", "{bad:?}");
        assert_eq!(g.reserved_bytes(), 0, "{bad:?}");
    }
    // 과거 월은 첫 사용 시 초기화
    let mut old = MonthlyUsage::restore(&c, "2026-11", 8_000_000_000, 1, 1, 1, true);
    assert_eq!(old.reserved_bytes(), 0);
    let mut u = MonthlyUsage::restore(&c, "2026-12", 9_000_000_001, 0, 0, 0, false);
    assert_eq!(u.remaining_bytes(), 0);
}

#[test]
fn u_release_rounding_overrefund() {
    let c = ManualClock::new(kst_ms(2026, 12, 7, 12, 0, 0, 0));
    let mut u = MonthlyUsage::new(&c);
    let (mut h1, mut h2) = (Reservation::new(), Reservation::new());
    let a = u.reserve(&mut h1, 10).unwrap(); // 11
    let b = u.reserve(&mut h2, 10).unwrap(); // 11 (다른 전송이 잡은 예약)
    assert_eq!((a, b), (11, 11));
    // 첫 예약의 미사용분을 1바이트씩 10번 반환: 전송별 핸들이 정확히 환급한다(합계 11, 과환급 없음).
    let mut refunded = 0;
    for _ in 0..10 {
        refunded += u.release(&mut h1, 1);
    }
    assert_eq!(refunded, 11);
    assert_eq!(u.reserved_bytes(), 11);
    assert!(
        u.reserved_bytes() >= 11,
        "올림 누적으로 과환급: 남은 예약 {} (다른 전송의 예약 11 이상이어야 함)",
        u.reserved_bytes()
    );
}

#[test]
fn u_reserve_block_math() {
    let c = ManualClock::new(kst_ms(2026, 12, 7, 12, 0, 0, 0));
    let mut u = MonthlyUsage::new(&c);
    let mut n = 0u64;
    while u.try_reserve_block().is_ok() {
        n += 1;
    }
    // 9e9 / 5.5e6 = 1636.36 -> 1636 블록
    assert_eq!(n, 1636);
    assert_eq!(u.remaining_bytes(), 9_000_000_000 - 1636 * 5_500_000);
}

#[test]
fn u_warning_exact_threshold() {
    let c = ManualClock::new(kst_ms(2026, 12, 7, 12, 0, 0, 0));
    let mut u = MonthlyUsage::new(&c);
    u.try_reserve(6_545_454_544).unwrap(); // x1.1 = 7_199_999_998.4 -> 7_199_999_999
    assert!(!u.take_warning());
    u.try_reserve(1).unwrap(); // +2 -> 7_200_000_001
    assert!(u.take_warning());
    assert!(!u.take_warning());
    // 반환해서 임계 아래로 내려갔다가 다시 올라와도 월 1회
    let mut h = Reservation::new();
    u.reserve(&mut h, 1_000_000_000).unwrap();
    u.release(&mut h, 1_000_000_000);
    u.try_reserve(1_000_000_000).unwrap();
    assert!(!u.take_warning());
}

/// 수정 전 방식(매번 1부터 다시 시도, 키 재계산)의 기준 구현. 결과 동일성 확인용.
fn dedupe_reference(names: &[String]) -> Vec<String> {
    let mut used = std::collections::HashSet::new();
    let mut out = Vec::new();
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

#[test]
fn n_dedupe_matches_reference_on_mixed_names() {
    let base = [
        "a", "A", "ß", "SS", "ss", "e\u{301}", "\u{e9}", "a (2)", "a.txt", "A.TXT",
    ];
    let mut names: Vec<String> = Vec::new();
    for round in 0..6 {
        for b in base {
            names.push(b.to_string());
            if round % 2 == 0 {
                names.push("x".repeat(255));
            }
        }
    }
    names.push(format!("{}.{}", "k".repeat(250), "abcd"));
    names.push(format!("{}.{}", "K".repeat(250), "abcd"));
    assert_eq!(dedupe_names(&names), dedupe_reference(&names));
}

#[test]
fn n_dedupe_2000_same_names_perf() {
    for name in ["a".repeat(255), "é".repeat(127)] {
        let names: Vec<String> = (0..2000).map(|_| name.clone()).collect();
        let t = std::time::Instant::now();
        let r = dedupe_names(&names);
        let el = t.elapsed();
        assert_eq!(r.len(), 2000);
        let uniq: std::collections::HashSet<_> = r.iter().map(|s| collision_key(s)).collect();
        assert_eq!(uniq.len(), 2000);
        assert!(el.as_secs_f64() < 3.0, "2000개 dedupe {el:?} (3초 초과)");
    }
}
