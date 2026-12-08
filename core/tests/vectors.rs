//! 테스트 벡터(tests/vectors/*.json) 기반 검증. 같은 파일을 Android JVM 테스트도 읽는다.
//! 기대값은 gen_vectors.py가 Rust와 독립적으로 계산했다.

use lb_core::bitmap::{check_window, ChunkBitmap, HaveWire};
use lb_core::clock::{Clock, ManualClock};
use lb_core::error::ErrorCode;
use lb_core::filename::{dedupe_names, sanitize_filename, sanitize_filename_bytes};
use lb_core::frame::*;
use lb_core::json;
use lb_core::message::{FileOffer, Message, TransferStatus};
use lb_core::offer::{check_chunk, validate_offer};
use lb_core::pair_state::{EndReason, PairingMode, Progress, Stage};
use lb_core::pairing::*;
use lb_core::usage::*;
use lb_core::util::*;
use lb_core::version::negotiate;
use serde_json::Value;

fn load(name: &str) -> Value {
    let p = format!("{}/tests/vectors/{}", env!("CARGO_MANIFEST_DIR"), name);
    let s = std::fs::read_to_string(&p).unwrap_or_else(|e| panic!("{p}: {e}"));
    serde_json::from_str(&s).unwrap()
}

fn hx(v: &Value) -> Vec<u8> {
    hex_decode(v.as_str().unwrap()).unwrap()
}

fn u(v: &Value) -> u64 {
    v.as_u64().unwrap()
}

fn id16(v: &Value) -> [u8; 16] {
    uuid_to_bytes(v.as_str().unwrap()).unwrap()
}

fn state_of(s: &str) -> ConnState {
    match s {
        "pairing_preauth" => ConnState::PairingPreAuth,
        "pairing_confirmed" => ConnState::PairingConfirmed,
        "normal_pre_device_info" => ConnState::NormalPreDeviceInfo,
        "normal_first_frame" => ConnState::NormalFirstFrame,
        "authenticated" => ConnState::Authenticated,
        other => panic!("unknown state {other}"),
    }
}

#[test]
fn tv01_headers() {
    let v = load("tv01_header.json");
    for c in v["cases"].as_array().unwrap() {
        let name = c["name"].as_str().unwrap();
        let h = Header {
            flags: Flags(u(&c["flags"]) as u8),
            msg_type: u(&c["msg_type"]) as u16,
            sender_id: id16(&c["sender_id"]),
            request_id: c["request_id"].as_str().unwrap().parse().unwrap(),
            length: u(&c["length"]) as u32,
        };
        let want = hx(&c["header_hex"]);
        assert_eq!(want.len(), 34, "{name}");
        assert_eq!(h.encode().to_vec(), want, "encode {name}");
        assert_eq!(Header::decode(&want).unwrap(), h, "decode {name}");
    }
}

#[test]
fn tv02_header_errors() {
    let v = load("tv02_header_errors.json");
    for c in v["cases"].as_array().unwrap() {
        let name = c["name"].as_str().unwrap();
        let bytes = hx(&c["header_hex"]);
        let state = state_of(c["state"].as_str().unwrap());
        let r = Header::decode(&bytes).map_err(|e| match e {
            FrameError::Incomplete { needed } => (None, needed as u64),
            FrameError::Protocol(c) => (Some(c), 0),
        });
        let exp = &c["expect"];
        let got = match r {
            Err((None, n)) => serde_json::json!({ "incomplete": n }),
            Err((Some(code), _)) => serde_json::json!({ "error": code.code() }),
            Ok(h) => match h.validate(state) {
                Ok(t) => serde_json::json!({ "ok": t.as_u16() }),
                Err(code) => serde_json::json!({ "error": code.code() }),
            },
        };
        assert_eq!(&got, exp, "{name}");
    }
}

#[test]
fn length_error_is_fatal_and_reports_before_body_arrives() {
    // 헤더만 있어도(본문 없음) 길이 위반이면 Incomplete가 아니라 바로 1003.
    let h = Header {
        flags: Flags::control(),
        msg_type: 1,
        sender_id: [0; 16],
        request_id: 1,
        length: CONTROL_MAX + 1,
    };
    let enc = h.encode();
    let r = parse_frame(&enc, ConnState::Authenticated);
    assert_eq!(
        r.err(),
        Some(FrameError::Protocol(ErrorCode::FrameTooLarge))
    );
    assert!(ErrorCode::FrameTooLarge.is_fatal());
}

#[test]
fn parse_frame_roundtrip_and_partial() {
    let payload = br#"{"nonce":"abc"}"#;
    let bytes = encode_frame(MsgType::Ping, Flags::control(), [7; 16], 42, payload).unwrap();
    // 모든 접두는 Incomplete
    for n in 0..bytes.len() {
        match parse_frame(&bytes[..n], ConnState::Authenticated) {
            Err(FrameError::Incomplete { needed }) => {
                let want = if n < HEADER_LEN {
                    HEADER_LEN - n
                } else {
                    bytes.len() - n
                };
                assert_eq!(needed, want, "prefix {n}");
            }
            other => panic!("prefix {n}: {other:?}"),
        }
    }
    let (f, used) = parse_frame(&bytes, ConnState::Authenticated).unwrap();
    assert_eq!(used, bytes.len());
    assert_eq!(f.payload, payload);
    assert_eq!(f.msg_type, MsgType::Ping);
    assert_eq!(f.header.request_id, 42);
    // 뒤에 다음 프레임이 붙어 있어도 첫 프레임만 소비
    let mut two = bytes.clone();
    two.extend_from_slice(&bytes);
    assert_eq!(
        parse_frame(&two, ConnState::Authenticated).unwrap().1,
        bytes.len()
    );
}

#[test]
fn encode_frame_refuses_oversize() {
    let big = vec![b' '; CONTROL_MAX as usize + 1];
    assert_eq!(
        encode_frame(MsgType::Ping, Flags::control(), [0; 16], 1, &big).err(),
        Some(ErrorCode::FrameTooLarge)
    );
    assert!(encode_frame(
        MsgType::Ping,
        Flags::control(),
        [0; 16],
        1,
        &big[..CONTROL_MAX as usize]
    )
    .is_ok());
    // 데이터 유형은 flags에 상관없이 데이터 채널 비트가 붙는다
    let f = encode_frame(MsgType::FileData, Flags::control(), [0; 16], 1, &[0; 56]).unwrap();
    assert_eq!(Header::decode(&f).unwrap().flags.channel(), Channel::Data);
}

#[test]
fn tv03_data_prelude() {
    let v = load("tv03_data_prelude.json");
    assert_eq!(u(&v["max_chunk_data"]) as usize, MAX_CHUNK_DATA);
    for c in v["cases"].as_array().unwrap() {
        let name = c["name"].as_str().unwrap();
        let body = hx(&c["body_hex"]);
        assert_eq!(body.len(), 56 + hx(&c["data_hex"]).len(), "{name}");
        let p = parse_data_body(&body).unwrap();
        assert_eq!(p.transfer_id, id16(&c["transfer_id"]), "{name}");
        assert_eq!(p.file_index as u64, u(&c["file_index"]));
        assert_eq!(p.chunk_index as u64, u(&c["chunk_index"]));
        assert_eq!(p.chunk_sha256.to_vec(), hx(&c["chunk_sha256_hex"]));
        assert_eq!(p.data, &hx(&c["data_hex"])[..]);
        assert_eq!(p.hash_omitted(), c["hash_omitted"].as_bool().unwrap());
        let re = encode_data_body(
            p.transfer_id,
            p.file_index,
            p.chunk_index,
            p.chunk_sha256,
            p.data,
        )
        .unwrap();
        assert_eq!(re, body, "{name}");
    }
    for c in v["errors"].as_array().unwrap() {
        let name = c["name"].as_str().unwrap();
        let body = vec![0u8; u(&c["body_len"]) as usize];
        match parse_data_body(&body) {
            Ok(p) => assert_eq!(p.data.len() as u64, u(&c["expect_ok_data_len"]), "{name}"),
            Err(e) => assert_eq!(e.code() as u64, u(&c["expect_error"]), "{name}"),
        }
    }
}

#[test]
fn tv04_uint64_json() {
    let v = load("tv04_uint64_json.json");
    for c in v["cases"].as_array().unwrap() {
        let name = c["name"].as_str().unwrap();
        let body: Vec<u8> = match c.get("body_hex") {
            Some(h) => hx(h),
            None => c["body"].as_str().unwrap().as_bytes().to_vec(),
        };
        let r = Message::decode(MsgType::TransferStatus, &body);
        match (c.get("expect_error"), c.get("expect")) {
            (Some(e), _) => assert_eq!(r.err().map(|x| x.code() as u64), Some(u(e)), "{name}"),
            (_, Some(exp)) => {
                let Message::TransferStatus(m) = r.unwrap_or_else(|e| panic!("{name}: {e}")) else {
                    panic!()
                };
                for (k, val) in exp.as_object().unwrap() {
                    let got = match k.as_str() {
                        "bytes_done" => m.bytes_done,
                        "bytes_total" => m.bytes_total,
                        _ => panic!(),
                    };
                    assert_eq!(got.to_string(), val.as_str().unwrap(), "{name}");
                }
            }
            _ => panic!("{name}: no expectation"),
        }
    }
}

#[test]
fn uint64_serializes_as_decimal_string() {
    let m = TransferStatus {
        transfer_id: "x".into(),
        bytes_done: 9007199254740993,
        bytes_total: u64::MAX,
        speed_bps: 0,
        eta_s: None,
        file_index: None,
    };
    let s = String::from_utf8(Message::TransferStatus(m.clone()).encode().unwrap()).unwrap();
    assert!(s.contains(r#""bytes_done":"9007199254740993""#), "{s}");
    assert!(s.contains(r#""bytes_total":"18446744073709551615""#), "{s}");
    let back = Message::decode(MsgType::TransferStatus, s.as_bytes()).unwrap();
    assert_eq!(back, Message::TransferStatus(m));
}

#[test]
fn tv05_length_prefix() {
    let v = load("tv05_length_prefix.json");
    for c in v["cases"].as_array().unwrap() {
        let fields: Vec<Vec<u8>> = c["fields_hex"].as_array().unwrap().iter().map(hx).collect();
        let refs: Vec<&[u8]> = fields.iter().map(|f| f.as_slice()).collect();
        assert_eq!(lp_concat(&refs), hx(&c["expect_hex"]), "{}", c["name"]);
    }
}

fn arr16(v: &Value) -> [u8; 16] {
    hx(v).try_into().unwrap()
}

fn arr32(v: &Value) -> [u8; 32] {
    hx(v).try_into().unwrap()
}

#[test]
fn tv06_sas() {
    let v = load("tv06_sas.json");
    let mut saw_leading_zero = false;
    let mut digits = Vec::new();
    for c in v["cases"].as_array().unwrap() {
        let name = c["name"].as_str().unwrap();
        let (sn, se) = (hx(&c["spki_new_hex"]), hx(&c["spki_existing_hex"]));
        let (na, nb) = (arr16(&c["nonce_a_hex"]), arr16(&c["nonce_b_hex"]));
        let (idn, ide) = (id16(&c["device_id_new"]), id16(&c["device_id_existing"]));
        let ex = arr32(&c["tls_exporter_hex"]);
        let s = compute_sas(&SessionBinding {
            spki_new: &sn,
            spki_existing: &se,
            nonce_a: &na,
            nonce_b: &nb,
            device_id_new: &idn,
            device_id_existing: &ide,
            tls_exporter: &ex,
        });
        assert_eq!(s.hash.to_vec(), hx(&c["hash_hex"]), "{name}");
        assert_eq!(&s.hash[..3], &hx(&c["hash_prefix3_hex"])[..], "{name}");
        assert_eq!(s.value20 as u64, u(&c["value20"]), "{name}");
        assert_eq!(s.digits(), c["sas"].as_str().unwrap(), "{name}");
        assert!(s.value20 < 1 << 20);
        saw_leading_zero |= s.digits().starts_with('0');
        digits.push(s.digits());
    }
    assert!(saw_leading_zero, "벡터에 앞 0 패딩 사례가 있어야 한다");
    assert_ne!(digits[0], digits[1], "exporter가 다르면 SAS가 달라야 한다");
    for c in v["commit_cases"].as_array().unwrap() {
        let name = c["name"].as_str().unwrap();
        let nb = arr16(&c["nonce_b_hex"]);
        let se = hx(&c["spki_existing_hex"]);
        if c["name"] == "commit_ok" {
            assert_eq!(commit_nonce_b(&nb, &se).to_vec(), hx(&c["commit_hex"]));
        }
        let reveal = arr16(&c["reveal_nonce_b_hex"]);
        let r = verify_commit(&arr32(&c["commit_hex"]), &reveal, &se);
        assert_eq!(r.is_ok(), c["expect_valid"].as_bool().unwrap(), "{name}");
        if let Err(e) = r {
            assert_eq!(e, ErrorCode::AuthFailed);
        }
    }
}

#[test]
fn tv07_pair_code_proof() {
    let v = load("tv07_pair_code_proof.json");
    let idn = id16(&v["device_id_new"]);
    let (cb, na) = (arr32(&v["commit_b_hex"]), arr16(&v["nonce_a_hex"]));
    let sn = hx(&v["spki_new_hex"]);
    let (fp, ex) = (arr32(&v["fp_existing_hex"]), arr32(&v["tls_exporter_hex"]));
    let input = ProofInput {
        device_id_new: &idn,
        commit_b: &cb,
        nonce_a: &na,
        spki_new: &sn,
        fp_existing: &fp,
        tls_exporter: &ex,
    };
    for c in v["cases"].as_array().unwrap() {
        let code = c["code"].as_str().unwrap();
        assert_eq!(
            normalize_code(code).as_deref(),
            Some(c["normalized"].as_str().unwrap()),
            "{}",
            c["name"]
        );
        let p = pair_code_proof(code, &input).unwrap();
        assert_eq!(p.to_vec(), hx(&c["proof_hex"]), "{}", c["name"]);
        assert!(verify_pair_code_proof(code, &input, &p));
    }
    for c in v["rejected_codes"].as_array().unwrap() {
        let code = c["code"].as_str().unwrap();
        assert_eq!(normalize_code(code), None, "{}", c["name"]);
        assert!(!is_valid_code_format(code), "{}", c["name"]);
        assert_eq!(
            pair_code_proof(code, &input).err(),
            Some(ErrorCode::PairCodeInvalid),
            "{}",
            c["name"]
        );
    }
    for c in v["mismatch_cases"].as_array().unwrap() {
        let ok = verify_pair_code_proof(
            c["code"].as_str().unwrap(),
            &input,
            &hx(&c["against_proof_hex"]),
        );
        assert_eq!(ok, c["expect_valid"].as_bool().unwrap(), "{}", c["name"]);
    }
}

#[test]
fn code_format() {
    assert!(is_valid_code_format("Q7K2-9XMD-4PHT-8WZ3"));
    assert!(is_valid_code_format("q7k29xmd4pht8wz3"));
    assert!(!is_valid_code_format("Q7K29XMD4"));
    assert!(!is_valid_code_format("Q7K29XMD4PHT8WZU")); // U는 Crockford 알파벳에 없음
}

#[test]
fn tv18_code_format() {
    let v = load("tv18_code_format.json");
    for c in v["cases"].as_array().unwrap() {
        let r: [u8; 10] = hx(&c["random_hex"]).try_into().unwrap();
        let code = encode_code(&r);
        assert_eq!(code, c["code"].as_str().unwrap(), "{}", c["name"]);
        assert_eq!(
            display_code(&code).unwrap(),
            c["display"].as_str().unwrap(),
            "{}",
            c["name"]
        );
        assert_eq!(
            normalize_code(c["display"].as_str().unwrap()).unwrap(),
            code
        );
    }
}

/// 서명 검증 목: 항상 `result`를 돌려주고 마지막으로 검증한 대상을 기록한다.
struct MockVerifier {
    result: bool,
    seen: std::cell::RefCell<Option<(Vec<u8>, Vec<u8>)>>,
}

impl SigVerifier for MockVerifier {
    fn verify_p256_sha256(&self, spki_der: &[u8], message: &[u8], _sig: &[u8; 64]) -> bool {
        *self.seen.borrow_mut() = Some((spki_der.to_vec(), message.to_vec()));
        self.result
    }
}

#[test]
fn tv08_confirm_target() {
    let v = load("tv08_confirm_target.json");
    let (sn, se) = (hx(&v["spki_new_hex"]), hx(&v["spki_existing_hex"]));
    let (na, nb) = (arr16(&v["nonce_a_hex"]), arr16(&v["nonce_b_hex"]));
    let (idn, ide) = (id16(&v["device_id_new"]), id16(&v["device_id_existing"]));
    let ex = arr32(&v["tls_exporter_hex"]);
    let b = SessionBinding {
        spki_new: &sn,
        spki_existing: &se,
        nonce_a: &na,
        nonce_b: &nb,
        device_id_new: &idn,
        device_id_existing: &ide,
        tls_exporter: &ex,
    };
    for c in v["cases"].as_array().unwrap() {
        let role = match c["role"].as_str().unwrap() {
            "new" => Role::New,
            _ => Role::Existing,
        };
        let t = confirm_sign_target(role, &b);
        assert_eq!(t, hx(&c["target_hex"]), "{}", c["role"]);
        // Verified 경로: verify_peer_confirm이 직접 조립한 대상을 검증기에 넘긴다.
        let m = MockVerifier {
            result: true,
            seen: Default::default(),
        };
        let confirm = lb_core::message::PairConfirm {
            sas_ok: true,
            signature: lb_core::message::b64_encode(&[7u8; 64]),
        };
        let vc = verify_peer_confirm(&m, role, &b, &confirm).unwrap();
        assert_eq!(vc.signer(), role);
        let (spki, msg) = m.seen.borrow().clone().unwrap();
        assert_eq!(msg, t);
        assert_eq!(
            spki,
            if role == Role::New {
                sn.clone()
            } else {
                se.clone()
            }
        );
    }
}

#[test]
fn tv09_fingerprint() {
    let v = load("tv09_fingerprint.json");
    for c in v["cases"].as_array().unwrap() {
        let der = hx(&c["spki_hex"]);
        assert_eq!(
            fingerprint_hex(&der),
            c["fingerprint_hex"].as_str().unwrap()
        );
        assert_eq!(fingerprint_prefix(&der, 8), c["prefix8"].as_str().unwrap());
        assert_eq!(
            fingerprint_prefix(&der, 16),
            c["prefix16"].as_str().unwrap()
        );
        assert_eq!(
            fingerprint(&der).to_vec(),
            hex_decode(c["fingerprint_hex"].as_str().unwrap()).unwrap()
        );
    }
}

#[test]
fn tv10_txt_name() {
    let v = load("tv10_txt_name.json");
    for c in v["cases"].as_array().unwrap() {
        let got = truncate_txt_name(c["name_utf8"].as_str().unwrap());
        assert_eq!(got, c["expect"].as_str().unwrap(), "{}", c["name"]);
        assert!(got.len() <= 32);
        assert_eq!(got.len() as u64, u(&c["expect_len_bytes"]));
    }
}

#[test]
fn tv12_filenames() {
    let v = load("tv12_filenames.json");
    for c in v["cases"].as_array().unwrap() {
        let name = c["name"].as_str().unwrap();
        let r = match c.get("input_hex") {
            Some(h) => sanitize_filename_bytes(&hx(h)),
            None => sanitize_filename(c["input"].as_str().unwrap()),
        };
        match c.get("expect_error") {
            Some(e) => assert_eq!(r.err().map(|x| x.code() as u64), Some(u(e)), "{name}"),
            None => {
                let got = r.unwrap_or_else(|e| panic!("{name}: {e}"));
                assert_eq!(got, c["expect"].as_str().unwrap(), "{name}");
                assert!(got.len() <= 255 && !got.is_empty(), "{name}");
                // 멱등: 이미 정리된 이름을 다시 정리해도 같다
                assert_eq!(sanitize_filename(&got).unwrap(), got, "idempotent {name}");
            }
        }
    }
    for c in v["dedupe_cases"].as_array().unwrap() {
        let names: Vec<String> = c["inputs"]
            .as_array()
            .unwrap()
            .iter()
            .map(|n| sanitize_filename(n.as_str().unwrap()).unwrap())
            .collect();
        let got = dedupe_names(&names);
        let want: Vec<String> = c["expect"]
            .as_array()
            .unwrap()
            .iter()
            .map(|x| x.as_str().unwrap().to_string())
            .collect();
        assert_eq!(got, want, "{}", c["name"]);
    }
}

#[test]
fn tv13_offer() {
    let v = load("tv13_offer.json");
    for c in v["cases"].as_array().unwrap() {
        let name = c["name"].as_str().unwrap();
        let body = serde_json::to_vec(&c["offer"]).unwrap();
        let r = match Message::decode(MsgType::FileOffer, &body) {
            Ok(Message::FileOffer(o)) => {
                validate_offer(&o, u(&c["chunk_size_max"]) as u32).map(|v| v.saved_names)
            }
            Ok(_) => unreachable!(),
            Err(e) => Err(e),
        };
        match c.get("expect_error") {
            Some(e) => assert_eq!(r.err().map(|x| x.code() as u64), Some(u(e)), "{name}"),
            None => {
                let want: Vec<String> = c["expect_saved_names"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .map(|x| x.as_str().unwrap().to_string())
                    .collect();
                assert_eq!(r.unwrap_or_else(|e| panic!("{name}: {e}")), want, "{name}");
            }
        }
    }
    for c in v["chunk_checks"].as_array().unwrap() {
        let size: u64 = c["file_size"].as_str().unwrap().parse().unwrap();
        let r = check_chunk(
            size,
            u(&c["chunk_size"]),
            u(&c["chunk_index"]) as u32,
            u(&c["data_len"]) as usize,
        );
        match c["expect"].get("error") {
            Some(e) => assert_eq!(r.err().map(|x| x.code() as u64), Some(u(e)), "{c}"),
            None => assert!(r.is_ok(), "{c}"),
        }
    }
}

#[test]
fn offer_roundtrip_serialization() {
    let v = load("tv13_offer.json");
    let o = &v["cases"][0]["offer"];
    let parsed: FileOffer = json::from_value(o.clone()).unwrap();
    let again: Value =
        serde_json::from_slice(&Message::FileOffer(parsed.clone()).encode().unwrap()).unwrap();
    let back: FileOffer = json::from_value(again).unwrap();
    assert_eq!(parsed, back);
}

#[test]
fn tv14_resume_bitmap() {
    let v = load("tv14_resume_bitmap.json");
    for c in v["cases"].as_array().unwrap() {
        let name = c["name"].as_str().unwrap();
        let count = u(&c["chunk_count"]) as u32;
        let mut b = ChunkBitmap::new(count).unwrap();
        for (idx, step) in c["record"]
            .as_array()
            .unwrap()
            .iter()
            .zip(c["steps"].as_array().unwrap())
        {
            let r = b.record(u(idx) as u32);
            let want = step["result"].as_str().unwrap();
            let got = match r {
                Ok(true) => "new".to_string(),
                Ok(false) => "duplicate".to_string(),
                Err(e) => format!("error_{}", e.code()),
            };
            assert_eq!(got, want, "{name} idx {idx}");
        }
        let rng = |k: &str| -> Vec<[u32; 2]> {
            c[k].as_array()
                .unwrap()
                .iter()
                .map(|p| [u(&p[0]) as u32, u(&p[1]) as u32])
                .collect()
        };
        assert_eq!(b.ranges(), rng("ranges"), "{name}");
        assert_eq!(b.missing_ranges(), rng("missing"), "{name}");
        assert_eq!(
            b.ack_through(),
            c["ack_through"].as_i64().unwrap(),
            "{name}"
        );
        assert_eq!(b.received() as u64, u(&c["received"]), "{name}");
        assert_eq!(b.is_complete(), c["complete"].as_bool().unwrap(), "{name}");
        assert_eq!(b.to_bytes(), hx(&c["bitmap_hex"]), "{name}");
        assert_eq!(
            ChunkBitmap::from_bytes(count, &b.to_bytes()).unwrap(),
            b,
            "{name}"
        );
        assert_eq!(
            ChunkBitmap::from_base64(count, c["bitmap_base64"].as_str().unwrap()).unwrap(),
            b,
            "{name}"
        );
        match (b.to_wire(), c["wire"].as_str().unwrap()) {
            (HaveWire::Ranges(r), "ranges") => assert_eq!(r, rng("ranges"), "{name}"),
            (HaveWire::Bitmap(s), "bitmap") => {
                assert_eq!(s, c["bitmap_base64"].as_str().unwrap(), "{name}")
            }
            (w, k) => panic!("{name}: wire {w:?} vs {k}"),
        }
        // 구간으로 복원해도 같다(구간 2,000개 이하일 때. 넘으면 비트맵으로만 보낸다)
        if b.ranges().len() <= 2000 {
            assert_eq!(
                ChunkBitmap::from_ranges(count, &b.ranges()).unwrap(),
                b,
                "{name}"
            );
        } else {
            assert_eq!(
                ChunkBitmap::from_ranges(count, &b.ranges()).err(),
                Some(ErrorCode::Malformed),
                "{name}"
            );
        }
    }
    for c in v["from_ranges_cases"].as_array().unwrap() {
        let rs: Vec<[u32; 2]> = c["ranges"]
            .as_array()
            .unwrap()
            .iter()
            .map(|p| [u(&p[0]) as u32, u(&p[1]) as u32])
            .collect();
        let r = ChunkBitmap::from_ranges(u(&c["chunk_count"]) as u32, &rs);
        match c.get("expect_error") {
            Some(e) => assert_eq!(
                r.err().map(|x| x.code() as u64),
                Some(u(e)),
                "{}",
                c["name"]
            ),
            None if c.get("expect_count").is_some() => {
                assert_eq!(
                    r.unwrap().ranges().len() as u64,
                    u(&c["expect_count"]),
                    "{}",
                    c["name"]
                );
            }
            None => {
                let want: Vec<[u32; 2]> = c["expect_ranges"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .map(|p| [u(&p[0]) as u32, u(&p[1]) as u32])
                    .collect();
                assert_eq!(r.unwrap().ranges(), want, "{}", c["name"]);
            }
        }
    }
    for c in v["from_bitmap_cases"].as_array().unwrap() {
        let r = ChunkBitmap::from_bytes(u(&c["chunk_count"]) as u32, &hx(&c["bitmap_hex"]));
        match c.get("expect_error") {
            Some(e) => assert_eq!(
                r.err().map(|x| x.code() as u64),
                Some(u(e)),
                "{}",
                c["name"]
            ),
            None => {
                let want: Vec<[u32; 2]> = c["expect_ranges"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .map(|p| [u(&p[0]) as u32, u(&p[1]) as u32])
                    .collect();
                assert_eq!(r.unwrap().ranges(), want, "{}", c["name"]);
            }
        }
    }
    for c in v["window_cases"].as_array().unwrap() {
        let r = check_window(
            u(&c["chunk_index"]) as u32,
            c["ack_through"].as_i64().unwrap(),
            u(&c["window"]) as u32,
        );
        let got = match r {
            Ok(()) => "ok".to_string(),
            Err(e) => format!("error_{}", e.code()),
        };
        assert_eq!(got, c["expect"].as_str().unwrap(), "{c}");
    }
}

#[test]
fn tv15_months() {
    let v = load("tv15_usage.json");
    for c in v["months"].as_array().unwrap() {
        let t = u(&c["epoch_ms"]);
        let name = c["name"].as_str().unwrap();
        assert_eq!(kst_month_key(t), c["month_key"].as_str().unwrap(), "{name}");
        assert_eq!(next_reset_at_ms(t), u(&c["reset_at"]), "{name}");
        assert_eq!(days_until_reset(t), u(&c["days_until_reset"]), "{name}");
    }
}

#[test]
fn tv15_scenarios() {
    let v = load("tv15_usage.json");
    assert_eq!(u(&v["limit_bytes"]), FILE_LIMIT_BYTES);
    assert_eq!(u(&v["block_bytes"]), RESERVE_BLOCK_BYTES);
    for sc in v["scenarios"].as_array().unwrap() {
        let name = sc["name"].as_str().unwrap();
        let clock = ManualClock::new(u(&sc["start_ms"]));
        let mut usage = MonthlyUsage::new(&clock);
        let mut handle = Reservation::new();
        for (i, (step, exp)) in sc["steps"]
            .as_array()
            .unwrap()
            .iter()
            .zip(sc["expect"].as_array().unwrap())
            .enumerate()
        {
            clock.set(u(&step["at_ms"]));
            let ctx = format!("{name} step {i}");
            match step["op"].as_str().unwrap() {
                "reserve" => match usage.reserve(&mut handle, u(&step["raw"])) {
                    Ok(cost) => assert_eq!(cost, u(&exp["cost"]), "{ctx}"),
                    Err(q) => {
                        assert_eq!(exp["error"].as_u64(), Some(4002), "{ctx}");
                        assert_eq!(q.scope, QuotaScope::File, "{ctx}");
                        assert_eq!(
                            q.remaining_bytes.to_string(),
                            exp["remaining_bytes"].as_str().unwrap(),
                            "{ctx}"
                        );
                        assert_eq!(q.reset_at, u(&exp["reset_at"]), "{ctx}");
                        let d = q.to_details();
                        assert_eq!(d.scope.as_deref(), Some("file"));
                    }
                },
                "release" => {
                    let refund = usage.release(&mut handle, u(&step["raw"]));
                    assert_eq!(refund, u(&exp["refund"]), "{ctx}");
                }
                "download" => usage.record_download(u(&step["raw"])),
                "warn" => assert_eq!(
                    usage.take_warning(),
                    exp["warn"].as_bool().unwrap(),
                    "{ctx}"
                ),
                "small" => match usage.try_count_small(u(&step["bytes"])) {
                    Ok(()) => assert!(exp.get("error").is_none(), "{ctx}"),
                    Err(q) => {
                        assert_eq!(exp["error"].as_u64(), Some(4002), "{ctx}");
                        assert_eq!(q.scope, QuotaScope::Small, "{ctx}");
                        assert_eq!(
                            q.remaining_bytes.to_string(),
                            exp["remaining_bytes"].as_str().unwrap(),
                            "{ctx}"
                        );
                        assert_eq!(q.reset_at, u(&exp["reset_at"]), "{ctx}");
                    }
                },
                op => panic!("{op}"),
            }
            let st = &exp["state"];
            assert_eq!(usage.month(), st["month"].as_str().unwrap(), "{ctx}");
            assert_eq!(
                usage.reserved_bytes().to_string(),
                st["reserved_bytes"].as_str().unwrap(),
                "{ctx}"
            );
            assert_eq!(
                usage.down_bytes().to_string(),
                st["down_bytes"].as_str().unwrap(),
                "{ctx}"
            );
            assert_eq!(
                usage.used_bytes().to_string(),
                st["used_bytes"].as_str().unwrap(),
                "{ctx}"
            );
            assert_eq!(
                usage.remaining_bytes().to_string(),
                st["remaining_bytes"].as_str().unwrap(),
                "{ctx}"
            );
        }
    }
}

#[test]
fn usage_restore_from_old_month_resets() {
    let clock = ManualClock::new(1_800_000_000_000);
    let key = kst_month_key(1_800_000_000_000);
    let mut u = MonthlyUsage::restore(&clock, &key, 1234, 99, 0, 0, false);
    assert_eq!(u.reserved_bytes(), 1234);
    let mut old = MonthlyUsage::restore(&clock, "2000-01", 8_000_000_000, 99, 0, 0, false);
    assert_eq!(old.reserved_bytes(), 0);
    assert_eq!(old.remaining_bytes(), FILE_LIMIT_BYTES);
}

#[test]
fn tv11_relay_crypto() {
    use lb_core::relay::*;
    let v = load("tv11_relay_crypto.json");
    let master = arr32(&v["master_key_hex"]);
    let (a, b, tid) = (id16(&v["id_a"]), id16(&v["id_b"]), id16(&v["transfer_id"]));
    let (s1, s2) = (arr16(&v["salt1_hex"]), arr16(&v["salt2_hex"]));
    let k_ctl = derive_ctl_key(&master, &a, &b);
    let k_ctl_rev = derive_ctl_key(&master, &b, &a);
    let k1 = derive_chunk_key(&master, &a, &b, &tid, &s1);
    let k2 = derive_chunk_key(&master, &a, &b, &tid, &s2);
    assert_eq!(k_ctl.to_vec(), hx(&v["k_ctl_hex"]));
    assert_eq!(k_ctl_rev.to_vec(), hx(&v["k_ctl_reverse_hex"]));
    assert_eq!(k1.to_vec(), hx(&v["k_chunk_salt1_hex"]));
    assert_eq!(k2.to_vec(), hx(&v["k_chunk_salt2_hex"]));
    let keys = |n: &str| match n {
        "ctl" => k_ctl,
        "ctl_reverse" => k_ctl_rev,
        "chunk1" => k1,
        "chunk2" => k2,
        o => panic!("{o}"),
    };

    let c = &v["control"];
    let nonce: [u8; 12] = hx(&c["nonce_hex"]).try_into().unwrap();
    let aad = ctl_aad(&a, &b, u(&c["exp_ms"]), u(&c["key_epoch"]) as u32);
    assert_eq!(aad, hx(&c["aad_hex"]));
    let plain = hx(&c["plaintext_hex"]);
    let sealed = seal(&k_ctl, &nonce, &aad, &plain);
    assert_eq!(sealed, hx(&c["sealed_hex"]));
    assert_eq!(open(&k_ctl, &nonce, &aad, &sealed).unwrap(), plain);
    for t in c["tamper"].as_array().unwrap() {
        let r = open(
            &keys(t["key"].as_str().unwrap()),
            &nonce,
            &hx(&t["aad_hex"]),
            &hx(&t["sealed_hex"]),
        );
        assert_eq!(r.err(), Some(ErrorCode::Integrity), "{}", t["name"]);
    }

    let c = &v["chunk"];
    let (fi, ci) = (u(&c["file_index"]) as u32, u(&c["chunk_index"]) as u32);
    let nonce = chunk_nonce(fi, ci);
    assert_eq!(nonce.to_vec(), hx(&c["nonce_hex"]));
    let aad = chunk_aad(&tid, fi, ci, &a);
    assert_eq!(aad, hx(&c["aad_hex"]));
    let plain = hx(&c["plaintext_hex"]);
    let sealed1 = seal(&k1, &nonce, &aad, &plain);
    assert_eq!(sealed1, hx(&c["sealed_salt1_hex"]));
    assert_eq!(seal(&k2, &nonce, &aad, &plain), hx(&c["sealed_salt2_hex"]));
    assert_ne!(
        sealed1,
        hx(&c["sealed_salt2_hex"]),
        "같은 nonce라도 salt가 다르면 키가 달라 암호문이 다르다"
    );
    assert_eq!(open(&k1, &nonce, &aad, &sealed1).unwrap(), plain);
    for t in c["tamper"].as_array().unwrap() {
        let r = open(
            &keys(t["key"].as_str().unwrap()),
            &nonce,
            &hx(&t["aad_hex"]),
            &hx(&t["sealed_hex"]),
        );
        assert_eq!(r.err(), Some(ErrorCode::Integrity), "{}", t["name"]);
    }
}

#[test]
fn tv16_version() {
    let v = load("tv16_version.json");
    for c in v["cases"].as_array().unwrap() {
        let p = |k: &str| (u(&c[k][0]) as u32, u(&c[k][1]) as u32);
        let r = negotiate(p("local"), p("peer"));
        match c["expect"].get("error") {
            Some(e) => assert_eq!(r.err().map(|x| x.code() as u64), Some(u(e)), "{c}"),
            None => assert_eq!(r.unwrap() as u64, u(&c["expect"]["version"]), "{c}"),
        }
    }
}

fn stage_name(s: Stage) -> &'static str {
    match s {
        Stage::Idle => "idle",
        Stage::Listening => "listening",
        Stage::Connected => "connected",
        Stage::AwaitingReveal => "awaiting_reveal",
        Stage::AwaitingSas => "awaiting_sas",
        Stage::Ended => "ended",
    }
}

fn end_name(r: EndReason) -> &'static str {
    match r {
        EndReason::Completed => "completed",
        EndReason::UserCancelled => "user_cancelled",
        EndReason::CodeAttemptsExceeded => "code_attempts_exceeded",
        EndReason::Expired => "expired",
        EndReason::SasMismatch => "sas_mismatch",
        EndReason::UserRejected => "user_rejected",
        EndReason::SasTimeout => "sas_timeout",
        EndReason::DeviceLimit => "device_limit",
        EndReason::ConnectionLost => "connection_lost",
        EndReason::AuthFailed => "auth_failed",
    }
}

#[test]
fn tv17_pairing_state_machine() {
    let v = load("tv17_pairing_state.json");
    assert_eq!(
        u(&v["constants"]["mode_ms"]),
        lb_core::pair_state::PAIR_MODE_MS
    );
    assert_eq!(
        u(&v["constants"]["sas_ms"]),
        lb_core::pair_state::SAS_TIMEOUT_MS
    );
    assert_eq!(
        u(&v["constants"]["max_code_failures"]),
        lb_core::pair_state::MAX_CODE_FAILURES as u64
    );
    assert_eq!(
        u(&v["constants"]["max_devices"]),
        lb_core::pair_state::MAX_DEVICES as u64
    );
    for sc in v["scenarios"].as_array().unwrap() {
        let name = sc["name"].as_str().unwrap();
        let clock = ManualClock::new(1_000_000);
        let mut m = PairingMode::new(&clock, u(&sc["paired_count"]) as usize);
        let spki = p256_spki(9);
        let key = bind_pair_key(&spki, &spki).unwrap();
        let (na, nb, idn, ide, ex) = ([1u8; 16], [2u8; 16], [3u8; 16], [4u8; 16], [5u8; 32]);
        let spki_e = p256_spki(10);
        let binding = SessionBinding {
            spki_new: &spki,
            spki_existing: &spki_e,
            nonce_a: &na,
            nonce_b: &nb,
            device_id_new: &idn,
            device_id_existing: &ide,
            tls_exporter: &ex,
        };
        for (i, e) in sc["events"].as_array().unwrap().iter().enumerate() {
            let ctx = format!("{name} #{i} {}", e["ev"]);
            let r: Result<&str, ErrorCode> = match e["ev"].as_str().unwrap() {
                "start" => m.start().map(|_| "ok"),
                "advance" => {
                    clock.advance(u(&e["ms"]));
                    Ok("ok")
                }
                "rewind" => {
                    clock.set(clock.now_ms() - u(&e["ms"]));
                    Ok("ok")
                }
                "open" => m.open_connection().map(|_| "ok"),
                "request" => m.on_pair_request(&key).map(|_| "ok"),
                "proof" => m.on_code_proof(e["valid"].as_bool().unwrap()).map(|_| "ok"),
                "local" => m
                    .on_local_sas_decision(e["same"].as_bool().unwrap())
                    .map(prog),
                "peer" => {
                    let signer = match e.get("signer").and_then(|x| x.as_str()) {
                        Some("existing") => Role::Existing,
                        _ => Role::New,
                    };
                    let mock = MockVerifier {
                        result: e["sig_valid"].as_bool().unwrap(),
                        seen: Default::default(),
                    };
                    let confirm = lb_core::message::PairConfirm {
                        sas_ok: e["sas_ok"].as_bool().unwrap(),
                        signature: lb_core::message::b64_encode(&[1u8; 64]),
                    };
                    m.on_peer_confirm(verify_peer_confirm(&mock, signer, &binding, &confirm))
                        .map(prog)
                }
                "closed" => {
                    m.on_connection_closed();
                    Ok("ok")
                }
                "cancel" => {
                    m.cancel();
                    Ok("ok")
                }
                "reject" => m.on_user_reject().map(|_| "ok"),
                "poll" => match m.poll() {
                    None => Ok("none"),
                    Some(c) => Err(c),
                },
                other => panic!("{other}"),
            };
            match &e["expect"] {
                Value::String(s) => assert_eq!(r, Ok(s.as_str()), "{ctx}"),
                o => assert_eq!(
                    r.err().map(|c| c.code() as u64),
                    Some(u(&o["error"])),
                    "{ctx}"
                ),
            }
            if let Some(s) = e.get("stage") {
                assert_eq!(stage_name(m.stage()), s.as_str().unwrap(), "{ctx}");
            }
            if let Some(f) = e.get("failures") {
                assert_eq!(m.code_failures() as u64, u(f), "{ctx}");
            }
            if let Some(f) = e.get("paired_count") {
                assert_eq!(m.paired_count() as u64, u(f), "{ctx}");
            }
        }
        if let Some(r) = sc.get("end_reason") {
            assert_eq!(m.end_reason().map(end_name), r.as_str(), "{name}");
        }
    }
}

fn p256_spki(seed: u8) -> Vec<u8> {
    let mut v = hex_decode("3059301306072a8648ce3d020106082a8648ce3d03010703420004").unwrap();
    v.extend((0..64u8).map(|i| i.wrapping_mul(3).wrapping_add(seed)));
    v
}

fn prog(p: Progress) -> &'static str {
    match p {
        Progress::Continue => "ok",
        Progress::Completed => "completed",
    }
}

#[test]
fn error_codes_match_spec_tables() {
    let v = load("error_codes.json");
    let codes = v["codes"].as_array().unwrap();
    assert_eq!(codes.len(), ErrorCode::ALL.len());
    for c in codes {
        let n = u(&c["code"]) as u16;
        let e = ErrorCode::from_code(n).unwrap_or_else(|| panic!("code {n} missing"));
        assert_eq!(e.name(), c["name"].as_str().unwrap());
        assert_eq!(e.is_fatal(), c["fatal"].as_bool().unwrap(), "{}", e.name());
        assert_eq!(
            e.user_message(),
            c["user_message"].as_str().unwrap(),
            "{}",
            e.name()
        );
        assert!(
            !e.user_message().contains(&n.to_string()),
            "사용자 문구에 코드 숫자를 보이지 않는다"
        );
    }
    assert_eq!(
        ErrorCode::user_message_relay_small(),
        v["relay_small_message"].as_str().unwrap()
    );
    assert_eq!(ErrorCode::from_code(9999), None);
}

#[test]
fn uuid_hex_helpers() {
    let id = "5f0c2a1e-8c52-4f6e-9a2b-1d3c4e5f6a7b";
    let b = uuid_to_bytes(id).unwrap();
    assert_eq!(uuid_to_string(&b), id);
    assert_eq!(uuid_to_bytes(&id.to_uppercase()).unwrap(), b);
    assert!(uuid_to_bytes("5f0c2a1e8c524f6e9a2b1d3c4e5f6a7b").is_none());
    assert!(uuid_to_bytes("zz0c2a1e-8c52-4f6e-9a2b-1d3c4e5f6a7b").is_none());
    assert!(hex_decode("abc").is_none());
    assert!(hex_decode("gg").is_none());
}
