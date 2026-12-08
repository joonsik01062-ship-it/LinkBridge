//! 수정 부서(2026-12) 회귀 테스트: 규격 7장(3012), 2.1(0x0601·0x0602·0x0610), 5.8 폴더 전송,
//! 2.2 앱 모드, 3.2 TXT, 6.5 사용량 증가 상한. 기대값은 `tests/vectors/gen_vectors.py`가 계산한
//! JSON(tv19, tv23~tv27)이며 Android JVM 테스트도 같은 파일을 읽는다.

use lb_core::clock::ManualClock;
use lb_core::error::ErrorCode;
use lb_core::folder::{check_full_path_limit, FolderAssembly};
use lb_core::frame::{ConnState, Flags, Header, MsgType};
use lb_core::message::{AppMode, FileOffer, Message, PairAccept, PairRequest, TransferComplete};
use lb_core::offer::{validate_offer, validate_offer_with};
use lb_core::settings::DeviceStatus;
use lb_core::txt;
use lb_core::usage::*;
use lb_core::util::uuid_to_bytes;
use serde_json::{json, Value};
use std::result::Result as StdResult;

fn load(name: &str) -> Value {
    let p = format!("{}/tests/vectors/{}", env!("CARGO_MANIFEST_DIR"), name);
    serde_json::from_str(&std::fs::read_to_string(&p).unwrap_or_else(|e| panic!("{p}: {e}")))
        .unwrap()
}

fn code_of(r: Result<impl std::fmt::Debug, ErrorCode>) -> u16 {
    r.expect_err("오류여야 함").code()
}

// ------------------------------------------------------------------ 1. 오류 코드 3012

#[test]
fn folder_limit_error_is_in_the_table() {
    assert_eq!(ErrorCode::ALL.len(), 44);
    let e = ErrorCode::from_code(3012).unwrap();
    assert_eq!(e, ErrorCode::FolderLimit);
    assert_eq!(e.name(), "ERR_FOLDER_LIMIT");
    assert!(!e.is_fatal());
    assert!(e.user_message().starts_with("폴더가 너무 크거나 깊어서"));
    // ALL에 중복이 없고 모든 코드가 왕복된다.
    let mut seen = std::collections::HashSet::new();
    for c in ErrorCode::ALL {
        assert!(seen.insert(c.code()));
        assert_eq!(ErrorCode::from_code(c.code()), Some(c));
    }
}

// ------------------------------------------------------------------ 2. 새 메시지 유형

#[test]
fn tv27_new_types_and_preauth_whitelist() {
    let v = load("tv27_types_and_mode.json");
    for t in v["types"].as_array().unwrap() {
        let val = t["value"].as_u64().unwrap() as u16;
        let mt = MsgType::from_u16(val).unwrap_or_else(|| panic!("{val:#x} 미정의"));
        assert_eq!(mt.as_u16(), val);
        assert_eq!(mt.channel(), lb_core::frame::Channel::Control);
        for st in v["states"].as_array().unwrap() {
            let s = st.as_str().unwrap();
            let state = match s {
                "pairing_preauth" => ConnState::PairingPreAuth,
                "pairing_confirmed" => ConnState::PairingConfirmed,
                "normal_first_frame" => ConnState::NormalFirstFrame,
                "normal_pre_device_info" => ConnState::NormalPreDeviceInfo,
                "authenticated" => ConnState::Authenticated,
                other => panic!("{other}"),
            };
            let h = Header {
                flags: Flags::control(),
                msg_type: val,
                sender_id: [1; 16],
                request_id: 1,
                length: 10,
            };
            let allowed = v["allowed"][s].as_bool().unwrap();
            assert_eq!(state.allows(mt), allowed, "{} in {s}", t["name"]);
            match h.validate(state) {
                Ok(m) => {
                    assert!(allowed);
                    assert_eq!(m, mt);
                }
                Err(e) => {
                    assert!(!allowed);
                    assert_eq!(e, ErrorCode::PreAuthType, "{s}");
                }
            }
        }
    }
}

#[test]
fn new_types_with_data_channel_bit_are_malformed() {
    let h = Header {
        flags: Flags::data(),
        msg_type: 0x0610,
        sender_id: [1; 16],
        request_id: 1,
        length: 10,
    };
    assert_eq!(
        h.validate(ConnState::Authenticated),
        Err(ErrorCode::Malformed)
    );
}

#[test]
fn pre_auth_16kib_limit_applies_before_whitelist_to_new_types() {
    // 길이 검사가 먼저(1.4 3단계): 인증 전 16 KiB 초과는 유형과 상관없이 1003.
    let h = Header {
        flags: Flags::control(),
        msg_type: 0x0601,
        sender_id: [1; 16],
        request_id: 1,
        length: 16 * 1024 + 1,
    };
    assert_eq!(
        h.validate(ConnState::NormalPreDeviceInfo),
        Err(ErrorCode::FrameTooLarge)
    );
    // 인증 후에는 64 KiB까지.
    let ok = Header {
        length: 64 * 1024,
        ..h
    };
    assert_eq!(
        ok.validate(ConnState::Authenticated),
        Ok(MsgType::SettingsSync)
    );
    let big = Header {
        length: 64 * 1024 + 1,
        ..h
    };
    assert_eq!(
        big.validate(ConnState::Authenticated),
        Err(ErrorCode::FrameTooLarge)
    );
}

fn body_of(c: &Value) -> Vec<u8> {
    match c.get("body_raw") {
        Some(r) => r.as_str().unwrap().as_bytes().to_vec(),
        None => serde_json::to_vec(&c["body"]).unwrap(),
    }
}

#[test]
fn tv23_settings_messages() {
    let v = load("tv23_settings_msgs.json");
    for c in v["cases"].as_array().unwrap() {
        let name = c["name"].as_str().unwrap();
        let t = MsgType::from_u16(c["msg_type"].as_u64().unwrap() as u16).unwrap();
        let body = body_of(c);
        let r = Message::decode(t, &body);
        match &c["expect"] {
            Value::String(s) if s == "ok" => {
                let m = r.unwrap_or_else(|e| panic!("{name}: {e}"));
                // 왕복: 다시 직렬화해 디코드하면 같다.
                let again = Message::decode(t, &m.encode().unwrap()).unwrap();
                assert_eq!(m, again, "{name}");
                if let (Some(vk), Message::SettingsSync(s)) = (c.get("valid_keys"), &m) {
                    let (ok, bad) = s.partition();
                    let ok: Vec<&str> = ok.iter().map(|e| e.k.as_str()).collect();
                    let want: Vec<&str> = vk
                        .as_array()
                        .unwrap()
                        .iter()
                        .map(|x| x.as_str().unwrap())
                        .collect();
                    assert_eq!(ok, want, "{name}");
                    let wb: Vec<&str> = c["invalid_keys"]
                        .as_array()
                        .unwrap()
                        .iter()
                        .map(|x| x.as_str().unwrap())
                        .collect();
                    assert_eq!(
                        bad.iter().map(String::as_str).collect::<Vec<_>>(),
                        wb,
                        "{name}"
                    );
                }
            }
            e => {
                let want = e["error"].as_u64().unwrap() as u16;
                assert_eq!(code_of(r), want, "{name}");
            }
        }
    }
}

#[test]
fn settings_limits_and_helpers() {
    use lb_core::settings::*;
    assert!(is_valid_key("a"));
    assert!(is_valid_key(&"A".repeat(128)));
    assert!(!is_valid_key(&"A".repeat(129)));
    assert!(!is_valid_key(""));
    assert!(check_item_count(2000).is_ok());
    assert_eq!(check_item_count(2001), Err(ErrorCode::Malformed));
    assert!(value_within_limit(&Value::String("a".repeat(16382))));
    assert!(!value_within_limit(&Value::String("a".repeat(16383))));
    // SettingsSync 타입으로 직접 파싱해도 항목 100개 상한이 validate에 있다.
    let s: SettingsSync = serde_json::from_value(json!({
        "sync_id": "7a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d", "kind": "request",
        "entries": (0..101).map(|i| json!({"k": format!("k{i}")})).collect::<Vec<_>>()
    }))
    .unwrap();
    assert_eq!(s.validate(), Err(ErrorCode::Malformed));
}

#[test]
fn tv24_device_status_fieldwise() {
    let v = load("tv24_device_status.json");
    for c in v["cases"].as_array().unwrap() {
        let name = c["name"].as_str().unwrap();
        let body = body_of(c);
        let r = Message::decode(MsgType::DeviceStatus, &body);
        if let Some(e) = c.get("expect_error") {
            assert_eq!(code_of(r), e.as_u64().unwrap() as u16, "{name}");
            continue;
        }
        let Message::DeviceStatus(st) = r.unwrap_or_else(|e| panic!("{name}: {e}")) else {
            panic!("{name}")
        };
        let got: Value = serde_json::from_slice(&st.to_bytes().unwrap()).unwrap();
        assert_eq!(got, c["expect_fields"], "{name}");
        assert_eq!(
            st.network_unrecognized,
            c["expect_network_unrecognized"].as_bool().unwrap(),
            "{name}"
        );
        // 필드 단위 규칙: 어떤 잘못된 필드도 오류가 되지 않는다(위에서 Ok). 다시 읽어도 같다.
        let again = DeviceStatus::from_value(&got).unwrap();
        assert_eq!(again.battery_pct, st.battery_pct, "{name}");
    }
}

#[test]
fn device_status_is_not_rejected_for_size_of_valid_fields() {
    // 아주 긴 enabled 배열이어도 모르는 이름은 걸러지고 오류는 없다.
    let mut en: Vec<Value> = (0..2000).map(|i| json!(format!("x{i}"))).collect();
    en.push(json!("file"));
    let st = DeviceStatus::from_value(&json!({ "enabled": en })).unwrap();
    assert_eq!(st.enabled, Some(vec!["file".to_string()]));
}

// ------------------------------------------------------------------ 4. 앱 모드

fn device_info_with_mode(mode_json: &str) -> Vec<u8> {
    format!(
        r#"{{"device_id":"5f0c2a1e-8c52-4f6e-9a2b-1d3c4e5f6a7b","name":"n","platform":"macos","app_version":"0.1.0","proto_min":1,"proto_max":1,"session_nonce":"q83vF2kQ0m1x9Zs7bT4Wdg==","features":["file"],"max_parallel_transfers":4,"chunk_size_max":262144,"relay_enabled":true,"mode":{mode_json}}}"#
    )
    .into_bytes()
}

#[test]
fn tv27_unknown_mode_is_all_devices() {
    let v = load("tv27_types_and_mode.json");
    for c in v["mode_cases"].as_array().unwrap() {
        let name = c["name"].as_str().unwrap();
        let r = Message::decode(
            MsgType::DeviceInfo,
            &device_info_with_mode(c["mode_json"].as_str().unwrap()),
        );
        match &c["expect"] {
            Value::String(s) => {
                let Message::DeviceInfo(d) = r.unwrap_or_else(|e| panic!("{name}: {e}")) else {
                    panic!()
                };
                let want = if s == "mac_only" {
                    AppMode::MacOnly
                } else {
                    AppMode::AllDevices
                };
                assert_eq!(d.mode, want, "{name}");
                // 검증(validate)도 통과하며 다시 보낼 때는 규격 이름으로 나간다.
                d.validate(&uuid_to_bytes(&d.device_id).unwrap()).unwrap();
                let out: Value =
                    serde_json::from_slice(&Message::DeviceInfo(d).encode().unwrap()).unwrap();
                assert_eq!(
                    out["mode"],
                    if s == "mac_only" {
                        "mac_only"
                    } else {
                        "all_devices"
                    }
                );
            }
            e => assert_eq!(code_of(r), e["error"].as_u64().unwrap() as u16, "{name}"),
        }
    }
}

// ------------------------------------------------------------------ 3. 폴더 전송

fn parse_offer(v: &Value) -> FileOffer {
    serde_json::from_value(v.clone()).unwrap()
}

#[test]
fn tv19_folder_offers() {
    let v = load("tv19_folder.json");
    let mut n = 0;
    for c in v["cases"].as_array().unwrap() {
        let name = c["name"].as_str().unwrap();
        let max = c["chunk_size_max"].as_u64().unwrap() as u32;
        let mut asm: Option<StdResult<FolderAssembly, ErrorCode>> = None;
        for (si, step) in c["steps"].as_array().unwrap().iter().enumerate() {
            let offer = parse_offer(&step["offer"]);
            if asm.is_none() {
                if let Some(f) = &offer.folder {
                    asm = Some(FolderAssembly::new(f));
                }
            }
            let via_assembly = match asm.as_mut() {
                Some(Ok(a)) => a.add_part(&offer, max),
                Some(Err(e)) => Err(*e),
                None => Err(ErrorCode::Malformed),
            };
            // 첫 step은 단독 검증(validate_offer)과 같은 결과여야 한다.
            let solo = validate_offer(&offer, max);
            if si == 0 {
                match (&solo, &via_assembly) {
                    (Ok(a), Ok(b)) => assert_eq!(a, b, "{name}: solo != assembly"),
                    (Err(a), _) if offer.folder.is_none() => {
                        let _ = a;
                    }
                    (Err(a), Err(b)) => assert_eq!(a, b, "{name}: solo != assembly"),
                    (a, b) => panic!("{name}: solo {a:?} vs assembly {b:?}"),
                }
            }
            let result = if offer.folder.is_none() {
                solo
            } else {
                via_assembly
            };
            if let Some(e) = step.get("expect_error") {
                let want = e.as_u64().unwrap() as u16;
                assert_eq!(code_of(result), want, "{name} step {si}");
            } else {
                let got = result.unwrap_or_else(|e| panic!("{name} step {si}: {e}"));
                let f = got.folder.as_ref().expect("폴더 결과");
                let ex = &step["expect"];
                let strs = |k: &str| -> Vec<String> {
                    ex[k]
                        .as_array()
                        .unwrap()
                        .iter()
                        .map(|x| x.as_str().unwrap().to_string())
                        .collect()
                };
                assert_eq!(
                    f.root,
                    ex["root"].as_str().unwrap(),
                    "{name} step {si} root"
                );
                assert_eq!(f.saved_paths, strs("saved_paths"), "{name} step {si} paths");
                assert_eq!(f.saved_dirs, strs("saved_dirs"), "{name} step {si} dirs");
                let renamed: Vec<bool> = ex["renamed"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .map(|x| x.as_bool().unwrap())
                    .collect();
                assert_eq!(f.renamed, renamed, "{name} step {si} renamed");
                assert_eq!(
                    f.complete,
                    ex["complete"].as_bool().unwrap(),
                    "{name} step {si} complete"
                );
                let last: Vec<String> = f
                    .saved_paths
                    .iter()
                    .map(|p| p.rsplit('/').next().unwrap().to_string())
                    .collect();
                assert_eq!(got.saved_names, last, "{name} saved_names");
            }
            n += 1;
        }
    }
    assert!(n > 100, "벡터 단계 수 {n}");
}

#[test]
fn folder_offer_is_never_processed_as_plain_offer() {
    let v = load("tv19_folder.json");
    let case = v["cases"]
        .as_array()
        .unwrap()
        .iter()
        .find(|c| c["name"] == "basic_tree")
        .unwrap();
    let offer = parse_offer(&case["steps"][0]["offer"]);
    // folder 기능이 없는 쪽에서는 5003으로 거절한다(일반 offer로 받아 경로를 버리지 않는다).
    assert_eq!(code_of(validate_offer_with(&offer, 1 << 20, false)), 5003);
    assert!(validate_offer_with(&offer, 1 << 20, true)
        .unwrap()
        .folder
        .is_some());
    // 일부만 있어도 폴더 offer다: folder 없이 rel_path만, dirs만.
    let mut o = offer.clone();
    o.folder = None;
    assert_eq!(code_of(validate_offer_with(&o, 1 << 20, false)), 5003);
    assert_eq!(code_of(validate_offer(&o, 1 << 20)), 3011);
    let mut o = offer.clone();
    for f in &mut o.files {
        f.rel_path = None;
    }
    assert_eq!(code_of(validate_offer(&o, 1 << 20)), 3011);
    // 일반 offer는 folder 기능이 없어도 통과하고 folder 결과가 없다.
    let mut plain = offer;
    plain.folder = None;
    for f in &mut plain.files {
        f.rel_path = None;
    }
    let r = validate_offer_with(&plain, 1 << 20, false).unwrap();
    assert!(r.folder.is_none());
}

#[test]
fn folder_offer_json_roundtrip_keeps_new_fields() {
    let v = load("tv19_folder.json");
    let case = v["cases"]
        .as_array()
        .unwrap()
        .iter()
        .find(|c| c["name"] == "empty_dirs")
        .unwrap();
    let raw = &case["steps"][0]["offer"];
    let m = Message::decode(MsgType::FileOffer, &serde_json::to_vec(raw).unwrap()).unwrap();
    let again: Value = serde_json::from_slice(&m.encode().unwrap()).unwrap();
    assert_eq!(&again, raw);
    // 일반 offer를 직렬화하면 새 필드는 나오지 않는다(구버전 호환).
    let mut plain = parse_offer(raw);
    plain.folder = None;
    plain.dirs = None;
    plain.files.iter_mut().for_each(|f| f.rel_path = None);
    let s = String::from_utf8(Message::FileOffer(plain).encode().unwrap()).unwrap();
    assert!(!s.contains("folder") && !s.contains("dirs") && !s.contains("rel_path"));
}

#[test]
fn accept_and_complete_carry_saved_root_and_path() {
    let a = json!({"transfer_id": "00000000-0000-4000-8000-000000000001", "accept": true, "saved_root": "Photos (2)"});
    let Message::FileAccept(a) =
        Message::decode(MsgType::FileAccept, &serde_json::to_vec(&a).unwrap()).unwrap()
    else {
        panic!()
    };
    assert_eq!(a.saved_root.as_deref(), Some("Photos (2)"));
    let c = json!({"transfer_id": "00000000-0000-4000-8000-000000000001", "file_index": 0, "ok": true, "saved_path": "x (2)/a (2).txt"});
    let Message::TransferComplete(c) =
        Message::decode(MsgType::TransferComplete, &serde_json::to_vec(&c).unwrap()).unwrap()
    else {
        panic!()
    };
    assert_eq!(c.saved_path.as_deref(), Some("x (2)/a (2).txt"));
    // 없으면 직렬화에서도 빠진다.
    let none = TransferComplete {
        saved_path: None,
        ..c
    };
    assert!(
        !String::from_utf8(Message::TransferComplete(none).encode().unwrap())
            .unwrap()
            .contains("saved_path")
    );
}

#[test]
fn full_path_limits_are_checked() {
    assert!(check_full_path_limit(&"a".repeat(260), Some(260), None).is_ok());
    assert_eq!(
        check_full_path_limit(&"a".repeat(261), Some(260), None),
        Err(ErrorCode::FolderLimit)
    );
    // UTF-16 코드 단위로 센다: 이모지 하나가 2단위.
    assert_eq!(
        check_full_path_limit(&"😀".repeat(131), Some(260), None),
        Err(ErrorCode::FolderLimit)
    );
    assert!(check_full_path_limit(&"😀".repeat(130), Some(260), None).is_ok());
    assert_eq!(
        check_full_path_limit(&"한".repeat(342), None, Some(1024)),
        Err(ErrorCode::FolderLimit)
    );
    assert!(check_full_path_limit(&"한".repeat(341), None, Some(1024)).is_ok());
}

#[test]
fn many_same_name_files_across_parts_stay_fast_and_unique() {
    // 5,000개가 모두 같은 이름이어도 이름 충돌 처리가 이차 시간이 되지 않는다.
    let fid = "1a2b3c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d";
    let mut asm: Option<FolderAssembly> = None;
    let mut all = std::collections::HashSet::new();
    for part in 0..25u64 {
        let files: Vec<Value> = (0..200u64)
            .map(|i| json!({"file_index": i, "name": "a.txt", "size": "10", "chunk_count": 1, "rel_path": "a.txt"}))
            .collect();
        let o = parse_offer(&json!({
            "transfer_id": format!("00000000-0000-4000-8000-{:012}", part + 1), "files": files, "total_size": "2000",
            "chunk_size": 262144, "route": "direct", "origin": "manual",
            "folder": {"folder_id": fid, "root": "R", "part": part, "part_count": 25, "total_files": 5000, "total_size": "50000"}
        }));
        let a = asm.get_or_insert_with(|| FolderAssembly::new(o.folder.as_ref().unwrap()).unwrap());
        let r = a.add_part(&o, 1 << 20).unwrap();
        for p in r.folder.unwrap().saved_paths {
            assert!(all.insert(p.to_lowercase()));
        }
    }
    assert_eq!(all.len(), 5000);
}

// ------------------------------------------------------------------ 5. TXT

#[test]
fn tv25_txt_values() {
    let v = load("tv25_txt.json");
    for c in v["f_cases"].as_array().unwrap() {
        let feats: Vec<&str> = c["features"]
            .as_array()
            .unwrap()
            .iter()
            .map(|x| x.as_str().unwrap())
            .collect();
        let bits = txt::feature_bits(&feats, c["relay_enabled"].as_bool().unwrap());
        assert_eq!(
            u64::from(bits),
            c["bits"].as_u64().unwrap(),
            "{}",
            c["name"]
        );
        assert_eq!(
            txt::format_f(bits),
            c["f"].as_str().unwrap(),
            "{}",
            c["name"]
        );
    }
    for c in v["parse_f"].as_array().unwrap() {
        let want = c["expect"].as_u64().map(|x| x as u16);
        assert_eq!(txt::parse_f(c["f"].as_str().unwrap()), want, "{:?}", c["f"]);
    }
    for c in v["ids"].as_array().unwrap() {
        let d = c["device_id"].as_str().unwrap();
        assert_eq!(txt::id_prefix(d).as_deref(), c["id"].as_str(), "{d}");
        assert_eq!(
            txt::instance_name(d).as_deref(),
            c["instance"].as_str(),
            "{d}"
        );
    }
    assert_eq!(
        txt::mode_value(true),
        v["modes"]["pairing"].as_str().unwrap()
    );
    assert_eq!(
        txt::mode_value(false),
        v["modes"]["ready"].as_str().unwrap()
    );
}

// ------------------------------------------------------------------ 7. 사용량 분할

#[test]
fn tv26_usage_split() {
    let v = load("tv26_usage_split.json");
    let k = &v["constants"];
    assert_eq!(
        FILE_INCREMENT_MAX_BYTES,
        k["file_increment_max"].as_u64().unwrap()
    );
    assert_eq!(
        SMALL_INCREMENT_MAX_BYTES,
        k["small_bytes_increment_max"].as_u64().unwrap()
    );
    assert_eq!(
        SMALL_INCREMENT_MAX_COUNT,
        k["small_count_increment_max"].as_u64().unwrap()
    );
    assert_eq!(
        RESERVE_PIECE_MAX_RAW_BYTES,
        k["raw_piece_max"].as_u64().unwrap()
    );
    assert_eq!(FILE_LIMIT_BYTES, k["file_limit"].as_u64().unwrap());
    // 한 조각의 가산 예약량이 1회 증가 상한 안이다.
    assert!(with_surcharge(RESERVE_PIECE_MAX_RAW_BYTES) <= FILE_INCREMENT_MAX_BYTES);
    assert!(with_surcharge(RESERVE_PIECE_MAX_RAW_BYTES + 1) > FILE_INCREMENT_MAX_BYTES);

    for c in v["split"].as_array().unwrap() {
        let want: Vec<u64> = c["pieces"]
            .as_array()
            .unwrap()
            .iter()
            .map(|x| x.as_u64().unwrap())
            .collect();
        let got: Vec<u64> =
            split_increments(c["total"].as_u64().unwrap(), c["max"].as_u64().unwrap()).collect();
        assert_eq!(got, want, "{c}");
        assert!(got.iter().all(|p| *p <= c["max"].as_u64().unwrap()));
    }
    for c in v["reserve"].as_array().unwrap() {
        let name = c["name"].as_str().unwrap();
        let clock = ManualClock::new(1_800_000_000_000);
        let month = kst_month_key(1_800_000_000_000);
        let mut u = MonthlyUsage::restore(
            &clock,
            &month,
            c["reserved"].as_u64().unwrap(),
            c["down"].as_u64().unwrap(),
            0,
            0,
            false,
        );
        let before = u.reserved_bytes();
        let mut res = Reservation::new();
        let r = u.reserve_split(&mut res, c["raw"].as_u64().unwrap());
        if let Some(e) = c.get("expect_error") {
            let q = r.expect_err(name);
            assert_eq!(q.scope, QuotaScope::File);
            assert_eq!(
                q.remaining_bytes,
                e["remaining_bytes"].as_u64().unwrap(),
                "{name}"
            );
            // 실패하면 상태가 바뀌지 않는다.
            assert_eq!(u.reserved_bytes(), before, "{name}");
            assert_eq!(res.held(), 0, "{name}");
        } else {
            let pieces = r.unwrap_or_else(|e| panic!("{name}: {e:?}"));
            let want: Vec<u64> = c["expect_pieces"]
                .as_array()
                .unwrap()
                .iter()
                .map(|x| x.as_u64().unwrap())
                .collect();
            assert_eq!(pieces, want, "{name}");
            assert!(
                pieces.iter().all(|p| *p <= FILE_INCREMENT_MAX_BYTES),
                "{name}"
            );
            assert_eq!(
                u.reserved_bytes(),
                c["expect_reserved_after"].as_u64().unwrap(),
                "{name}"
            );
            // 전부 반환하면 이 전송의 보유량이 0이 되고 처음 상태로 돌아간다.
            let raw = c["raw"].as_u64().unwrap();
            u.release(&mut res, raw);
            assert_eq!(res.held(), 0, "{name}");
            assert_eq!(
                u.reserved_bytes(),
                c["reserved"]
                    .as_u64()
                    .unwrap()
                    .max(c["down"].as_u64().unwrap()),
                "{name}"
            );
        }
    }
}

#[test]
fn reserve_split_matches_single_reserve_decision() {
    // 한 번에 예약하나 나눠 예약하나 월 한도 판정(9,000,000,000, 가산 +10%)은 같다.
    for raw in [
        0u64,
        1,
        5_000_000,
        2_000_000_000,
        4_000_000_001,
        8_181_818_181,
        8_181_818_182,
    ] {
        let c1 = ManualClock::new(1_800_000_000_000);
        let c2 = ManualClock::new(1_800_000_000_000);
        let mut a = MonthlyUsage::new(&c1);
        let mut b = MonthlyUsage::new(&c2);
        let one = a.try_reserve(raw);
        let split = b.reserve_split(&mut Reservation::new(), raw);
        assert_eq!(one.is_ok(), split.is_ok(), "{raw}");
        assert_eq!(a.reserved_bytes(), b.reserved_bytes(), "{raw}");
        if let Ok(p) = split {
            assert_eq!(p.iter().sum::<u64>(), one.unwrap());
        }
    }
}

// ------------------------------------------------------------------ 6. relay_uid 호환(확인)

#[test]
fn relay_uid_is_optional_compat_field() {
    let spki = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA==";
    let base = |extra: Value| {
        let mut v = json!({"device_id": "5f0c2a1e-8c52-4f6e-9a2b-1d3c4e5f6a7b", "name": "n", "platform": "android", "public_key": spki, "key_alg": "p256"});
        v.as_object_mut()
            .unwrap()
            .extend(extra.as_object().unwrap().clone());
        serde_json::to_vec(&v).unwrap()
    };
    // 없어도, 있어도(무시) 받아진다.
    let Message::PairRequest(a) = Message::decode(MsgType::PairRequest, &base(json!({}))).unwrap()
    else {
        panic!()
    };
    let Message::PairRequest(b) =
        Message::decode(MsgType::PairRequest, &base(json!({"relay_uid": "uid"}))).unwrap()
    else {
        panic!()
    };
    assert_eq!(a.relay_uid, None);
    assert_eq!(b.relay_uid.as_deref(), Some("uid"));
    // None이면 직렬화에 나오지 않는다(보내지 않음).
    let s = String::from_utf8(Message::PairRequest(a).encode().unwrap()).unwrap();
    assert!(!s.contains("relay_uid"));
    let _ = (
        std::mem::size_of::<PairAccept>(),
        std::mem::size_of::<PairRequest>(),
    );
}
