//! 고정 시드 무작위 입력으로 파서·검증 함수가 패닉하지 않고 불변식을 지키는지 확인한다.

use lb_core::bitmap::ChunkBitmap;
use lb_core::clock::ManualClock;
use lb_core::error::ErrorCode;
use lb_core::filename::{dedupe_names, sanitize_filename, sanitize_filename_bytes};
use lb_core::frame::*;
use lb_core::message::{FileOffer, Message, RelayKey};
use lb_core::offer::validate_offer;
use lb_core::pair_state::PairingMode;
use lb_core::pairing::{bind_pair_key, verify_peer_confirm, Role, SessionBinding, SigVerifier};
use lb_core::usage::*;
use lb_core::version::negotiate;

/// xorshift64*: 고정 시드, 외부 의존성 없음.
struct Rng(u64);
impl Rng {
    fn next(&mut self) -> u64 {
        self.0 ^= self.0 >> 12;
        self.0 ^= self.0 << 25;
        self.0 ^= self.0 >> 27;
        self.0.wrapping_mul(0x2545F4914F6CDD1D)
    }
    fn below(&mut self, n: u64) -> u64 {
        self.next() % n.max(1)
    }
    fn bytes(&mut self, n: usize) -> Vec<u8> {
        (0..n).map(|_| self.next() as u8).collect()
    }
}

const STATES: [ConnState; 4] = [
    ConnState::PairingPreAuth,
    ConnState::PairingConfirmed,
    ConnState::NormalPreDeviceInfo,
    ConnState::Authenticated,
];

#[test]
fn random_bytes_never_panic_in_frame_parser() {
    let mut r = Rng(0x1234_5678_9abc_def1);
    for i in 0..20_000 {
        let n = r.below(120) as usize;
        let mut buf = r.bytes(n);
        // 절반은 magic/version을 맞춰 더 깊은 경로를 탄다
        if i % 2 == 0 && buf.len() >= 3 {
            buf[0] = 0x4C;
            buf[1] = 0x42;
            buf[2] = 1;
        }
        for s in STATES {
            if let Ok((f, used)) = parse_frame(&buf, s) {
                assert!(used <= buf.len());
                assert_eq!(f.payload.len(), f.header.length as usize);
                // 인증 전 한도 불변식
                if s.is_pre_auth() {
                    assert!(f.header.length <= PREAUTH_MAX);
                }
                let _ = Message::decode(f.msg_type, f.payload);
            }
        }
        let _ = parse_data_body(&buf);
    }
}

#[test]
fn random_header_fields_obey_limits() {
    let mut r = Rng(42);
    for _ in 0..20_000 {
        let h = Header {
            flags: Flags(r.next() as u8),
            msg_type: r.next() as u16,
            sender_id: [0; 16],
            request_id: r.next(),
            length: if r.below(3) == 0 {
                r.next() as u32
            } else {
                r.below(70_000) as u32
            },
        };
        let bytes = h.encode();
        let dec = Header::decode(&bytes).unwrap();
        for s in STATES {
            if let Ok(t) = dec.validate(s) {
                let max = match dec.flags.channel() {
                    Channel::Control => CONTROL_MAX,
                    Channel::Data => DATA_MAX,
                };
                assert!(dec.length <= max);
                assert_eq!(t.channel(), dec.flags.channel());
                assert!(s.allows(t));
            }
        }
    }
}

#[test]
fn every_prefix_of_valid_frames_is_incomplete_not_error() {
    let payloads: [&[u8]; 3] = [b"{}", br#"{"nonce":"x"}"#, &[b' '; 300]];
    for p in payloads {
        let f = encode_frame(MsgType::Ping, Flags::control(), [1; 16], 9, p).unwrap();
        for n in 0..f.len() {
            assert!(matches!(
                parse_frame(&f[..n], ConnState::Authenticated),
                Err(FrameError::Incomplete { .. })
            ));
        }
    }
}

const TYPES: [MsgType; 20] = [
    MsgType::Ping,
    MsgType::Pong,
    MsgType::DeviceInfo,
    MsgType::Error,
    MsgType::Bye,
    MsgType::PairRequest,
    MsgType::PairAccept,
    MsgType::PairReject,
    MsgType::PairConfirm,
    MsgType::Unpair,
    MsgType::RelayKey,
    MsgType::FileOffer,
    MsgType::FileAccept,
    MsgType::ChunkAck,
    MsgType::FileEnd,
    MsgType::TransferComplete,
    MsgType::TransferCancel,
    MsgType::TransferPause,
    MsgType::TransferResume,
    MsgType::TransferStatus,
];

#[test]
fn mutated_json_never_panics() {
    let seeds: Vec<&[u8]> = vec![
        br#"{"nonce":"abc","ts":1}"#,
        br#"{"transfer_id":"0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d","files":[{"file_index":0,"name":"a.txt","size":"5","chunk_count":1}],"total_size":"5","chunk_size":262144,"route":"direct","origin":"manual"}"#,
        br#"{"transfer_id":"x","bytes_done":"1","bytes_total":"2","speed_bps":"3"}"#,
        br#"{"code":1004,"name":"ERR_MALFORMED","message":"m","in_reply_to":"7","fatal":false,"details":{"remaining_bytes":"5","reset_at":1}}"#,
        br#"{"sas_ok":true,"signature":"AAAA"}"#,
        br#"{"transfer_id":"x","accept":true,"have":[{"file_index":0,"ranges":[[0,5],[7,9]]}]}"#,
    ];
    let mut r = Rng(7);
    for _ in 0..30_000 {
        let mut b = seeds[r.below(seeds.len() as u64) as usize].to_vec();
        for _ in 0..r.below(6) {
            if b.is_empty() {
                break;
            }
            let i = r.below(b.len() as u64) as usize;
            match r.below(4) {
                0 => b[i] = r.next() as u8,
                1 => {
                    b.remove(i);
                }
                2 => b.insert(i, b"{}[]\":,0123456789-ux\\"[r.below(21) as usize]),
                _ => b.truncate(i),
            }
        }
        for t in TYPES {
            let _ = Message::decode(t, &b);
        }
    }
    // 아주 깊은 중첩도 패닉 대신 오류
    let deep = format!("{}{}", "[".repeat(10_000), "]".repeat(10_000));
    let body = format!("{{\"nonce\":{deep}}}");
    assert_eq!(
        Message::decode(MsgType::Ping, body.as_bytes()).err(),
        Some(ErrorCode::Malformed)
    );
}

#[test]
fn random_filenames_hold_invariants() {
    let pool: Vec<char> = "abcAB.. _-:*?\"<>|/\\\u{0}\u{7}\u{7f}\u{85}\u{202e}\u{2066}\u{200f}éé\u{301}한\u{1112}\u{1161}\u{11ab}😀con CON nul1"
        .chars()
        .collect();
    let mut r = Rng(99);
    let mut accepted = 0;
    for _ in 0..30_000 {
        let n = r.below(40) as usize;
        let s: String = (0..n)
            .map(|_| pool[r.below(pool.len() as u64) as usize])
            .collect();
        if let Ok(out) = sanitize_filename(&s) {
            accepted += 1;
            assert!(!out.is_empty() && out.len() <= 255, "{out:?}");
            assert!(
                !out.contains(['/', '\\', ':', '*', '?', '"', '<', '>', '|']),
                "{out:?}"
            );
            assert!(
                out.chars().all(|c| !c.is_control()
                    && !matches!(c as u32, 0x202A..=0x202E | 0x2066..=0x2069 | 0x200E | 0x200F)),
                "{out:?}"
            );
            assert!(
                !out.starts_with(' ') && !out.ends_with(' ') && !out.ends_with('.'),
                "{out:?}"
            );
            assert!(out != "." && out != "..");
            assert_eq!(
                sanitize_filename(&out).as_deref(),
                Ok(out.as_str()),
                "idempotent {out:?}"
            );
        }
    }
    assert!(accepted > 1000, "accepted={accepted}");
    // 긴 멀티바이트 이름도 255바이트 이하
    for k in 1..400 {
        let s = "한".repeat(k);
        match sanitize_filename(&s) {
            Ok(o) => assert!(o.len() <= 255),
            Err(e) => assert_eq!(e, ErrorCode::InvalidFilename),
        }
    }
    for _ in 0..5_000 {
        let n = r.below(30) as usize;
        let b = r.bytes(n);
        let _ = sanitize_filename_bytes(&b);
    }
}

#[test]
fn dedupe_output_is_unique_and_bounded() {
    let mut r = Rng(5);
    for _ in 0..2_000 {
        let n = 1 + r.below(12) as usize;
        let names: Vec<String> = (0..n)
            .map(|_| {
                let stem: String = (0..1 + r.below(3))
                    .map(|_| ["a", "A", "é", "e\u{301}"][r.below(4) as usize])
                    .collect();
                let ext = ["", ".txt", ".TXT"][r.below(3) as usize];
                sanitize_filename(&format!("{stem}{ext}")).unwrap()
            })
            .collect();
        let out = dedupe_names(&names);
        assert_eq!(out.len(), names.len());
        let mut keys: Vec<String> = out
            .iter()
            .map(|n| lb_core::filename::collision_key(n))
            .collect();
        keys.sort();
        keys.dedup();
        assert_eq!(keys.len(), out.len(), "{names:?} -> {out:?}");
        assert!(out.iter().all(|n| n.len() <= 255));
    }
}

#[test]
fn bitmap_random_ops_hold_invariants() {
    let mut r = Rng(1234);
    for _ in 0..500 {
        let count = r.below(300) as u32;
        let mut b = ChunkBitmap::new(count).unwrap();
        let mut model = vec![false; count as usize];
        for _ in 0..r.below(400) {
            let idx = r.below(count as u64 + 3) as u32;
            let res = b.record(idx);
            if idx >= count {
                assert_eq!(res, Err(ErrorCode::ChunkOutOfRange));
            } else {
                assert_eq!(res, Ok(!model[idx as usize]));
                model[idx as usize] = true;
            }
        }
        let got: u32 = model.iter().filter(|x| **x).count() as u32;
        assert_eq!(b.received(), got);
        let expect_ack = model
            .iter()
            .position(|x| !*x)
            .map_or(count as i64, |p| p as i64)
            - 1;
        assert_eq!(b.ack_through(), expect_ack);
        assert_eq!(ChunkBitmap::from_ranges(count, &b.ranges()).unwrap(), b);
        assert_eq!(ChunkBitmap::from_bytes(count, &b.to_bytes()).unwrap(), b);
        // 받은 구간과 빠진 구간은 서로소이며 합치면 전체
        let total: u64 = b
            .ranges()
            .iter()
            .chain(b.missing_ranges().iter())
            .map(|[s, e]| u64::from(e - s + 1))
            .sum();
        assert_eq!(total, u64::from(count));
    }
    // 임의 구간·비트맵 입력은 패닉하지 않는다
    for _ in 0..5_000 {
        let count = r.below(200) as u32;
        let rs: Vec<[u32; 2]> = (0..r.below(5))
            .map(|_| [r.below(250) as u32, r.below(250) as u32])
            .collect();
        let _ = ChunkBitmap::from_ranges(count, &rs);
        let n = r.below(40) as usize;
        let _ = ChunkBitmap::from_bytes(count, &r.bytes(n));
        let _ = ChunkBitmap::from_base64(count, &String::from_utf8_lossy(&r.bytes(n)));
    }
}

#[test]
fn usage_never_exceeds_limit_and_never_panics() {
    let mut r = Rng(31337);
    let clock = ManualClock::new(1_800_000_000_000);
    let mut u = MonthlyUsage::new(&clock);
    let mut res = lb_core::usage::Reservation::new();
    for _ in 0..20_000 {
        match r.below(6) {
            0 => {
                let raw = if r.below(10) == 0 {
                    r.next()
                } else {
                    r.below(50_000_000)
                };
                let before = u.reserved_bytes();
                let used = u.used_bytes();
                match u.reserve(&mut res, raw) {
                    // 성공하면 reserved는 보정값(used)에 가산량을 더한 값이 된다
                    Ok(c) => assert_eq!(u.reserved_bytes(), used + c),
                    Err(q) => {
                        assert_eq!(u.reserved_bytes(), before);
                        assert!(q.remaining_bytes <= FILE_LIMIT_BYTES);
                    }
                }
            }
            1 => {
                let before = u.reserved_bytes();
                u.release(
                    &mut res,
                    if r.below(10) == 0 {
                        r.next()
                    } else {
                        r.below(10_000_000)
                    },
                );
                assert!(u.reserved_bytes() <= before);
            }
            2 => u.record_download(r.next()),
            3 => clock.advance(r.below(3 * 86_400_000)),
            4 => {
                let _ = u.try_count_small(r.below(1_000_000));
            }
            _ => {
                let _ = u.take_warning();
            }
        }
        assert!(u.reserved_bytes() <= FILE_LIMIT_BYTES);
    }
    assert_eq!(with_surcharge(u64::MAX), u64::MAX);
    // 월 키는 임의의 시각에서 패닉하지 않는다
    for _ in 0..20_000 {
        let t = r.next() >> r.below(20);
        if t < (i64::MAX / 2) as u64 {
            let k = kst_month_key(t);
            assert!(k.len() >= 7);
            assert!(next_reset_at_ms(t) > t);
        }
    }
}

#[test]
fn offer_validation_random_mutations_do_not_panic() {
    let base = r#"{"transfer_id":"0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d","files":[{"file_index":0,"name":"a.txt","size":"1000000","chunk_count":4},{"file_index":1,"name":"b.txt","size":"0","chunk_count":0}],"total_size":"1000000","chunk_size":262144,"route":"direct","origin":"manual"}"#;
    let v: serde_json::Value = serde_json::from_str(base).unwrap();
    assert!(validate_offer(
        &serde_json::from_value::<FileOffer>(v.clone()).unwrap(),
        1_048_520
    )
    .is_ok());
    let mut r = Rng(2024);
    for _ in 0..20_000 {
        let mut v = v.clone();
        for _ in 0..1 + r.below(3) {
            let nums = [
                0u64,
                1,
                65535,
                65536,
                262144,
                524288,
                1_048_520,
                1_048_521,
                u32::MAX as u64,
                u64::MAX,
                1 << 53,
                999_999,
                1_000_001,
            ];
            let n = nums[r.below(nums.len() as u64) as usize];
            match r.below(6) {
                0 => v["chunk_size"] = n.into(),
                1 => v["total_size"] = n.to_string().into(),
                2 => v["files"][0]["size"] = n.to_string().into(),
                3 => v["files"][0]["chunk_count"] = n.into(),
                4 => v["files"][1]["size"] = n.to_string().into(),
                _ => {
                    v["route"] = if r.below(2) == 0 {
                        "relay".into()
                    } else {
                        "direct".into()
                    }
                }
            }
        }
        if let Ok(o) = serde_json::from_value::<FileOffer>(v) {
            let cs_max = r.below(2_000_000) as u32;
            let res = validate_offer(&o, cs_max);
            if res.is_ok() {
                // 통과한 offer는 반드시 규격 불변식을 만족한다
                assert!(o.chunk_size >= 65536 && o.chunk_size <= u64::from(cs_max).min(1_048_520));
                let sum: u64 = o.files.iter().map(|f| f.size).sum();
                assert_eq!(sum, o.total_size);
                for f in &o.files {
                    assert_eq!(f.chunk_count, f.size.div_ceil(o.chunk_size));
                }
            }
        }
    }
}

struct MockSig(bool);

impl SigVerifier for MockSig {
    fn verify_p256_sha256(&self, _: &[u8], _: &[u8], _: &[u8; 64]) -> bool {
        self.0
    }
}

fn p256_spki(seed: u8) -> Vec<u8> {
    let mut v = vec![
        0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x02, 0x01, 0x06, 0x08,
        0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x03, 0x01, 0x07, 0x03, 0x42, 0x00, 0x04,
    ];
    v.extend((0..64u8).map(|i| i.wrapping_add(seed)));
    v
}

#[test]
fn pairing_state_random_events_hold_invariants() {
    let mut r = Rng(777);
    for _ in 0..500 {
        let clock = ManualClock::new(0);
        let mut m = PairingMode::new(&clock, r.below(10) as usize);
        let _ = m.start();
        let spki = p256_spki(1);
        let spki_e = p256_spki(2);
        let ids = ([1u8; 16], [2u8; 16], [3u8; 16], [4u8; 16], [5u8; 32]);
        let binding = SessionBinding {
            spki_new: &spki,
            spki_existing: &spki_e,
            nonce_a: &ids.0,
            nonce_b: &ids.1,
            device_id_new: &ids.2,
            device_id_existing: &ids.3,
            tls_exporter: &ids.4,
        };
        let mut completed = false;
        for _ in 0..60 {
            match r.below(10) {
                0 => {
                    let _ = m.open_connection();
                }
                1 | 2 => {
                    let k = bind_pair_key(&spki, &spki).unwrap();
                    let _ = m.on_pair_request(&k);
                    let _ = m.on_code_proof(r.below(2) == 0);
                }
                3 => {
                    if let Ok(lb_core::pair_state::Progress::Completed) =
                        m.on_local_sas_decision(r.below(4) != 0)
                    {
                        completed = true;
                    }
                }
                4 => {
                    if let Ok(lb_core::pair_state::Progress::Completed) =
                        m.on_peer_confirm(verify_peer_confirm(
                            &MockSig(r.below(4) != 0),
                            if r.below(8) == 0 {
                                Role::Existing
                            } else {
                                Role::New
                            },
                            &binding,
                            &lb_core::message::PairConfirm {
                                sas_ok: r.below(4) != 0,
                                signature: lb_core::message::b64_encode(&[1u8; 64]),
                            },
                        ))
                    {
                        completed = true;
                    }
                }
                5 => m.on_connection_closed(),
                6 => clock.advance(r.below(40_000)),
                7 => {
                    let _ = m.poll();
                }
                8 => {
                    if r.below(8) == 0 {
                        m.cancel();
                    }
                }
                _ => {
                    if r.below(8) == 0 {
                        let _ = m.on_user_reject();
                    }
                }
            }
            assert!(m.code_failures() <= lb_core::pair_state::MAX_CODE_FAILURES);
            // 끝난 뒤에는 새 연결을 받지 않는다
            if m.stage() == lb_core::pair_state::Stage::Ended {
                assert_eq!(m.open_connection(), Err(ErrorCode::PairNotInMode));
            }
        }
        let _ = completed;
    }
}

#[test]
fn version_negotiation_is_symmetric_and_in_range() {
    for a in 0..5u32 {
        for b in 0..5u32 {
            for c in 0..5u32 {
                for d in 0..5u32 {
                    let x = negotiate((a, b), (c, d));
                    assert_eq!(x, negotiate((c, d), (a, b)));
                    if let Ok(v) = x {
                        assert!(a <= v && v <= b && c <= v && v <= d);
                    }
                }
            }
        }
    }
}

#[test]
fn secrets_are_not_printed_by_debug() {
    let k = RelayKey {
        key_epoch: 1,
        relay_key: "SECRETKEYMATERIAL==".into(),
    };
    let s = format!("{k:?} {:?}", Message::RelayKey(k.clone()));
    assert!(!s.contains("SECRETKEYMATERIAL"), "{s}");
}
