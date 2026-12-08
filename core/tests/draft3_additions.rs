//! 규격 초안 3(테스터·오류·R&D 검토 반영)에서 새로 생긴 규칙의 회귀 테스트.
//! UNPAIR 중복 제거, RELAY_KEY 수락, 중계 재전송 판정, PAIR_REVEAL 방향, 응답 in_reply_to,
//! have 한도, 첫 프레임 UNPAIR 예외.

use lb_core::bitmap::{build_have, ChunkBitmap, MAX_RANGES_ON_WIRE};
use lb_core::error::ErrorCode;
use lb_core::frame::*;
use lb_core::message::*;
use lb_core::relay::*;
use lb_core::unpair::*;

const UID1: &str = "5f0c2a1e-8c52-4f6e-9a2b-1d3c4e5f6a7b";
const UID2: &str = "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d";
const DAY: u64 = 24 * 3600 * 1000;

fn unpair(id: &str, ke: u32) -> Unpair {
    Unpair {
        reason: None,
        unpair_id: id.into(),
        key_epoch: ke,
    }
}

#[test]
fn unpair_dedupe_and_epoch_binding() {
    let mut log = UnpairLog::new();
    assert_eq!(
        log.on_receive(&unpair(UID1, 3), 3, 1000).unwrap(),
        UnpairDecision::Process
    );
    assert_eq!(
        log.on_receive(&unpair(UID1, 3), 3, 2000).unwrap(),
        UnpairDecision::DuplicateAckOnly
    );
    // 재페어링 전의 오래된 해제(epoch가 현재보다 작음)는 무시하고 ACK만
    assert_eq!(
        log.on_receive(&unpair(UID2, 2), 3, 3000).unwrap(),
        UnpairDecision::StaleAckOnly
    );
    // epoch 0(키를 못 받은 쪽)도 현재 epoch 0 이면 처리
    let mut log2 = UnpairLog::new();
    assert_eq!(
        log2.on_receive(&unpair(UID1, 0), 0, 0).unwrap(),
        UnpairDecision::Process
    );
    assert_eq!(
        log.on_receive(&unpair("not-a-uuid", 0), 0, 0).unwrap_err(),
        ErrorCode::Malformed
    );
}

#[test]
fn unpair_log_retention_30_days_and_cap() {
    let mut log = UnpairLog::new();
    log.on_receive(&unpair(UID1, 1), 1, 0).unwrap();
    assert_eq!(
        log.on_receive(&unpair(UID1, 1), 1, 30 * DAY - 1).unwrap(),
        UnpairDecision::DuplicateAckOnly
    );
    // 30일이 지나면 잊는다
    assert_eq!(
        log.on_receive(&unpair(UID1, 1), 1, 30 * DAY).unwrap(),
        UnpairDecision::Process
    );
    // 상한을 넘겨도 패닉 없이 오래된 것부터 버린다
    let mut log = UnpairLog::new();
    for i in 0..3000u32 {
        let id = format!("00000000-0000-4000-8000-{:012x}", i);
        log.on_receive(&unpair(&id, 1), 1, u64::from(i)).unwrap();
    }
    assert!(log.len() <= 1024);
    let r = UnpairLog::restore(&log.entries());
    assert_eq!(r.len(), log.len());
}

#[test]
fn relay_key_acceptance_rules() {
    let k1 = [1u8; 32];
    let k2 = [2u8; 32];
    let msg = |e: u32, k: &[u8; 32]| RelayKey {
        key_epoch: e,
        relay_key: b64_encode(k),
    };
    // 기존 기기(페어링 모드를 켠 쪽)가 아니면 거부
    assert_eq!(
        accept_relay_key(None, &msg(1, &k1), false).unwrap_err(),
        ErrorCode::AuthFailed
    );
    assert_eq!(
        accept_relay_key(None, &msg(1, &k1), true).unwrap(),
        RelayKeyAction::Install
    );
    assert_eq!(
        accept_relay_key(None, &msg(0, &k1), true).unwrap_err(),
        ErrorCode::Malformed
    );
    // 같은 epoch·같은 키 = 재전송
    assert_eq!(
        accept_relay_key(Some((1, &k1)), &msg(1, &k1), true).unwrap(),
        RelayKeyAction::Duplicate
    );
    // 같은 epoch에 다른 키: 기존 키 유지(거부)
    assert_eq!(
        accept_relay_key(Some((1, &k1)), &msg(1, &k2), true).unwrap_err(),
        ErrorCode::AuthFailed
    );
    // epoch 롤백 거부, 증가는 설치
    assert_eq!(
        accept_relay_key(Some((5, &k1)), &msg(4, &k2), true).unwrap_err(),
        ErrorCode::AuthFailed
    );
    assert_eq!(
        accept_relay_key(Some((5, &k1)), &msg(6, &k2), true).unwrap(),
        RelayKeyAction::Install
    );
    // 키 길이가 32바이트가 아니면 Malformed
    let bad = RelayKey {
        key_epoch: 1,
        relay_key: b64_encode(&[1u8; 31]),
    };
    assert_eq!(
        accept_relay_key(None, &bad, true).unwrap_err(),
        ErrorCode::Malformed
    );
}

#[test]
fn relay_replay_is_lexicographic_on_epoch_then_request_id() {
    assert!(relay_is_fresh(None, 1, 0));
    assert!(relay_is_fresh(Some((1, 10)), 1, 11));
    assert!(!relay_is_fresh(Some((1, 10)), 1, 10));
    assert!(!relay_is_fresh(Some((1, 10)), 1, 9));
    // 새 epoch면 request_id 가 작아져도 새것(재페어링 후 카운터 초기화)
    assert!(relay_is_fresh(Some((1, 1_000_000)), 2, 1));
    assert!(!relay_is_fresh(Some((2, 1)), 1, u64::MAX));
}

#[test]
fn relay_resent_chunk_must_have_same_plaintext() {
    use sha2::{Digest, Sha256};
    let h: [u8; 32] = Sha256::digest(b"chunk").into();
    assert_eq!(check_resent_chunk(&h, b"chunk"), Ok(true));
    assert_eq!(check_resent_chunk(&h, b"other"), Err(ErrorCode::Integrity));
}

#[test]
fn relay_key_never_logged_in_debug() {
    let m = RelayKey {
        key_epoch: 7,
        relay_key: b64_encode(&[9u8; 32]),
    };
    let s = format!("{m:?}");
    assert!(!s.contains(&m.relay_key) && s.contains("key_epoch"));
}

#[test]
fn pair_reveal_directions() {
    let (na, nb, proof) = ([1u8; 16], [2u8; 16], [3u8; 32]);
    let a = PairReveal::from_new_device(&na, &proof);
    assert_eq!(a.decode_from_new().unwrap(), (na, proof));
    // 방향이 맞지 않는 필드가 섞이면 거부
    assert_eq!(a.decode_from_existing().unwrap_err(), ErrorCode::Malformed);
    let b = PairReveal::from_existing_device(&nb);
    assert_eq!(b.decode_from_existing().unwrap(), nb);
    assert_eq!(b.decode_from_new().unwrap_err(), ErrorCode::Malformed);
    let mixed = PairReveal {
        nonce_a: Some(b64_encode(&na)),
        nonce_b: Some(b64_encode(&nb)),
        pair_code_proof: Some(b64_encode(&proof)),
        ts: None,
    };
    assert!(mixed.decode_from_new().is_err());
    assert!(mixed.decode_from_existing().is_err());
    // 길이가 틀린 nonce·증거
    let short = PairReveal::from_new_device(&na, &proof);
    let short = PairReveal {
        nonce_a: Some(b64_encode(&[1u8; 15])),
        ..short
    };
    assert!(short.decode_from_new().is_err());
}

#[test]
fn pair_reveal_wire_roundtrip_and_whitelist() {
    let m = Message::PairReveal(PairReveal::from_existing_device(&[4u8; 16]));
    let body = m.encode().unwrap();
    assert!(matches!(
        Message::decode(MsgType::PairReveal, &body).unwrap(),
        Message::PairReveal(_)
    ));
    assert!(ConnState::PairingPreAuth.allows(MsgType::PairReveal));
    assert!(!ConnState::NormalPreDeviceInfo.allows(MsgType::PairReveal));
}

#[test]
fn unpair_first_frame_exception_only() {
    assert!(ConnState::NormalFirstFrame.allows(MsgType::Unpair));
    assert!(ConnState::NormalFirstFrame.allows(MsgType::DeviceInfo));
    assert!(!ConnState::NormalFirstFrame.allows(MsgType::Ping));
    assert!(!ConnState::NormalPreDeviceInfo.allows(MsgType::Unpair));
    assert!(!ConnState::PairingPreAuth.allows(MsgType::Unpair));
    // 인증 전 UNPAIR 도 16 KiB 한도
    let big = vec![b'x'; 20_000];
    assert_eq!(
        encode_frame(MsgType::Unpair, Flags::control(), [0; 16], 1, &big).unwrap_err(),
        ErrorCode::FrameTooLarge
    );
}

#[test]
fn reply_messages_require_in_reply_to() {
    // Pong, RELAY_KEY ACK, UNPAIR ACK 모두 in_reply_to 필수(2.1.1)
    let r = Message::decode(MsgType::Pong, br#"{"nonce":"a"}"#);
    assert!(r.is_err());
    let ok = Message::decode(MsgType::Pong, br#"{"nonce":"a","in_reply_to":"7"}"#).unwrap();
    assert!(matches!(ok, Message::Pong(p) if p.in_reply_to == 7));
    let ack = UnpairAck {
        unpair_id: UID1.into(),
        ok: true,
        in_reply_to: 12,
    };
    let body = Message::UnpairAck(ack).encode().unwrap();
    assert!(String::from_utf8_lossy(&body).contains(r#""in_reply_to":"12""#));
    assert!(
        Message::decode_frame(MsgType::Unpair, Flags::control().with_response(), &body).is_ok()
    );
    assert!(Message::decode_frame(
        MsgType::Unpair,
        Flags::control().with_response(),
        br#"{"unpair_id":"x","ok":true}"#
    )
    .is_err());
}

#[test]
fn have_limits_enforced_on_decode() {
    let tid = UID1;
    let ranges = |n: usize| {
        (0..n)
            .map(|i| format!("[{},{}]", i * 2, i * 2))
            .collect::<Vec<_>>()
            .join(",")
    };
    let j = |n: usize| {
        format!(
            r#"{{"transfer_id":"{tid}","accept":true,"have":[{{"file_index":0,"ranges":[{}]}}]}}"#,
            ranges(n)
        )
    };
    assert!(Message::decode(MsgType::FileAccept, j(2000).as_bytes()).is_ok());
    assert_eq!(
        Message::decode(MsgType::FileAccept, j(2001).as_bytes()).unwrap_err(),
        ErrorCode::Malformed
    );
    // 두 파일의 합계도 2000 한도
    let two = format!(
        r#"{{"transfer_id":"{tid}","accept":true,"have":[{{"file_index":0,"ranges":[{}]}},{{"file_index":1,"ranges":[{}]}}]}}"#,
        ranges(1500),
        ranges(1500)
    );
    assert!(Message::decode(MsgType::FileAccept, two.as_bytes()).is_err());
    // 같은 file_index 중복
    let dup = format!(
        r#"{{"transfer_id":"{tid}","accept":true,"have":[{{"file_index":0,"ranges":[[0,1]]}},{{"file_index":0,"ranges":[[3,4]]}}]}}"#
    );
    assert!(Message::decode(MsgType::FileAccept, dup.as_bytes()).is_err());
    // have_bitmap 키: {file_index, bitmap}
    let hb = format!(
        r#"{{"transfer_id":"{tid}","accept":true,"have_bitmap":[{{"file_index":0,"bitmap":"gA=="}}]}}"#
    );
    assert!(Message::decode(MsgType::FileAccept, hb.as_bytes()).is_ok());
}

#[test]
fn build_have_respects_message_wide_range_budget() {
    // 구간 1500개짜리 파일 둘: 첫 파일은 구간 목록, 둘째는 합계 한도 때문에 비트맵
    let mk = || {
        let mut b = ChunkBitmap::new(4000).unwrap();
        for i in (0..3000).step_by(2) {
            b.record(i).unwrap();
        }
        b
    };
    let (b0, b1) = (mk(), mk());
    let (have, maps) = build_have(&[(0, &b0), (1, &b1)]);
    assert_eq!(have.len(), 1);
    assert_eq!(maps.len(), 1);
    assert_eq!(maps[0].file_index, 1);
    let total: usize = have.iter().map(|h| h.ranges.len()).sum();
    assert!(total <= MAX_RANGES_ON_WIRE);
    assert_eq!(ChunkBitmap::from_base64(4000, &maps[0].bitmap).unwrap(), b1);
    // 만들어진 FILE_ACCEPT 는 자기 검증을 통과한다
    let m = Message::FileAccept(FileAccept {
        transfer_id: UID1.into(),
        accept: true,
        have,
        have_bitmap: maps,
        save_conflict: None,
        reason: None,
        error_code: None,
        saved_root: None,
    });
    let body = m.encode().unwrap();
    assert!(Message::decode(MsgType::FileAccept, &body).is_ok());
}

#[test]
fn bitmap_msb_first_wire_order() {
    // 청크 0 = 첫 바이트의 최상위 비트(0x80), 청크 7 = 0x01, 청크 8 = 둘째 바이트 0x80
    let b = ChunkBitmap::from_ranges(10, &[[0, 0], [7, 8]]).unwrap();
    assert_eq!(b.to_bytes(), vec![0x81, 0x80]);
}

#[test]
fn flags_last_fragment_bit_is_reserved() {
    // 초안 3: 비트 2는 예약. 보내지 않고, 받으면 무시한다.
    let h = Header {
        flags: Flags(0b111),
        msg_type: 0x0001,
        sender_id: [0; 16],
        request_id: 1,
        length: 0,
    };
    assert_eq!(h.encode()[3], 0b011);
    let mut raw = h.encode();
    raw[3] = 0b100;
    assert_eq!(Header::decode(&raw).unwrap().flags.0, 0);
}
