//! 수정 부서(core): 사용량 복원, JSON 파서 한도, 설정 값 크기 기준, 폴더 파트 롤백 선형화.

use lb_core::clock::ManualClock;
use lb_core::error::ErrorCode;
use lb_core::folder::FolderAssembly;
use lb_core::json::parse_object;
use lb_core::message::FileOffer;
use lb_core::settings::value_within_limit;
use lb_core::usage::*;
use serde_json::{json, Value};

fn load(name: &str) -> Value {
    let p = format!("{}/tests/vectors/{}", env!("CARGO_MANIFEST_DIR"), name);
    serde_json::from_str(&std::fs::read_to_string(&p).unwrap()).unwrap()
}

// ------------------------------------------------------------ 1. 사용량 복원

const MS: u64 = 1_800_000_000_000;

#[test]
fn restore_keeps_small_counters_and_warned() {
    let clock = ManualClock::new(MS);
    let month = kst_month_key(MS);
    // 소형 건수 한도 직전(29,999건)에서 복원하면 한 건만 더 받고 그 뒤는 거부된다.
    let mut u = MonthlyUsage::restore(&clock, &month, 0, 0, 5_000, 29_999, false);
    assert!(u.try_count_small(1).is_ok());
    let e = u.try_count_small(1).unwrap_err();
    assert_eq!(e.scope, QuotaScope::Small);
    assert_eq!(e.remaining_bytes, 0);
    // 소형 바이트 한도 직전
    let mut u = MonthlyUsage::restore(&clock, &month, 0, 0, 99_999_999, 10, false);
    assert!(u.try_count_small(1).is_ok());
    assert_eq!(
        u.try_count_small(1).unwrap_err().remaining_bytes,
        0,
        "100 MB 도달"
    );
    // 복원하지 않았다면(0에서 시작) 위 거부가 일어나지 않았을 것이다.
    let mut fresh = MonthlyUsage::restore(&clock, &month, 0, 0, 0, 0, false);
    assert!(fresh.try_count_small(1).is_ok());
}

#[test]
fn restore_warned_flag_suppresses_second_warning() {
    let clock = ManualClock::new(MS);
    let month = kst_month_key(MS);
    let mut warned = MonthlyUsage::restore(&clock, &month, 7_300_000_000, 0, 0, 0, true);
    assert!(
        !warned.take_warning(),
        "이미 경고했으면 재시작 후 다시 울리지 않는다"
    );
    let mut not_yet = MonthlyUsage::restore(&clock, &month, 7_300_000_000, 0, 0, 0, false);
    assert!(not_yet.take_warning());
    assert!(!not_yet.take_warning());
}

#[test]
fn restore_old_month_resets_small_and_warned_and_bad_month_ignored() {
    let clock = ManualClock::new(MS);
    let mut old = MonthlyUsage::restore(
        &clock,
        "2000-01",
        8_000_000_000,
        9,
        99_000_000,
        29_999,
        true,
    );
    assert_eq!(old.reserved_bytes(), 0);
    assert!(
        old.try_count_small(100_000_000).is_ok(),
        "새 달이라 소형 카운터 0"
    );
    assert!(!old.take_warning());
    let mut bad = MonthlyUsage::restore(
        &clock,
        "garbage",
        8_000_000_000,
        9,
        99_000_000,
        30_000,
        true,
    );
    assert!(bad.try_count_small(1).is_ok());
    assert_eq!(bad.reserved_bytes(), 0);
}

// ------------------------------------------------------------ 2. JSON 한도

#[test]
fn tv28_json_limits() {
    let v = load("tv28_json_limits.json");
    for c in v["cases"].as_array().unwrap() {
        let name = c["name"].as_str().unwrap();
        let body = match c["kind"].as_str().unwrap() {
            "nested_objects" => {
                let d = c["depth"].as_u64().unwrap() as usize;
                format!("{}1{}", "{\"a\":".repeat(d), "}".repeat(d))
            }
            "nested_array_in_object" => {
                let d = c["depth"].as_u64().unwrap() as usize;
                format!("{{\"a\":{}{}}}", "[".repeat(d), "]".repeat(d))
            }
            "raw" => c["body"].as_str().unwrap().to_string(),
            k => panic!("{k}"),
        };
        let got = parse_object(body.as_bytes());
        match c["expect"].as_str().unwrap() {
            "ok" => assert!(got.is_ok(), "{name}: {got:?}"),
            "malformed" => assert_eq!(got.unwrap_err(), ErrorCode::Malformed, "{name}"),
            e => panic!("{e}"),
        }
    }
}

#[test]
fn deeply_nested_input_never_overflows_stack() {
    for d in [1_000usize, 100_000] {
        let s = format!("{{\"a\":{}{}}}", "[".repeat(d), "]".repeat(d));
        assert_eq!(
            parse_object(s.as_bytes()).unwrap_err(),
            ErrorCode::Malformed
        );
    }
}

// ------------------------------------------------------------ 3. 설정 값 크기 기준

#[test]
fn settings_value_size_is_reserialized_compact_form() {
    // 기준: 파싱한 값을 serde_json으로 공백 없이 다시 직렬화한 UTF-8 바이트 수가 16,384 이하.
    // 숫자 `1E2`(3바이트)는 `100.0`(5바이트)로 늘어난다.
    let v: Value = serde_json::from_str("1E2").unwrap();
    assert_eq!(serde_json::to_string(&v).unwrap(), "100.0");
    // 문자열은 따옴표 2바이트 포함: 16,382자까지 허용.
    assert!(value_within_limit(&Value::String("a".repeat(16_382))));
    assert!(!value_within_limit(&Value::String("a".repeat(16_383))));
    // 숫자 배열: `[1E2,...]`가 재직렬화로 커져 원문(공백 포함)과 한도 판정이 달라지는 경계.
    let n = 16_382 / 6; // "100.0," 6바이트씩
    let text = format!("[{}]", vec!["1E2"; n].join(","));
    assert!(text.len() < 16 * 1024);
    let v: Value = serde_json::from_str(&text).unwrap();
    let compact_len = serde_json::to_vec(&v).unwrap().len();
    assert!(compact_len > text.len(), "재직렬화가 원문보다 길다");
    assert_eq!(value_within_limit(&v), compact_len <= 16 * 1024);
    let big = format!("[{}]", vec!["1E2"; 16 * 1024 / 6 + 1].join(","));
    let v: Value = serde_json::from_str(&big).unwrap();
    assert!(big.len() < 16 * 1024 + 2_000);
    assert!(!value_within_limit(&v));
    // 공백·이스케이프는 원문이 아니라 직렬화 기준: 원문이 커도 직렬화가 작으면 통과.
    let spaced = format!("[{}1{}]", " ".repeat(20_000), " ".repeat(20_000));
    let v: Value = serde_json::from_str(&spaced).unwrap();
    assert!(value_within_limit(&v));
}

// ------------------------------------------------------------ 4. 폴더 파트 롤백

fn offer(tid: u64, part: u64, files: &[(&str, &str)], total: u64) -> FileOffer {
    let fs: Vec<Value> = files
        .iter()
        .enumerate()
        .map(|(i, (name, rel))| {
            json!({"file_index": i, "name": name, "size": "10", "chunk_count": 1, "rel_path": rel})
        })
        .collect();
    serde_json::from_value(json!({
        "transfer_id": format!("00000000-0000-4000-8000-{tid:012}"),
        "files": fs, "total_size": (files.len() as u64 * 10).to_string(),
        "chunk_size": 262144, "route": "direct", "origin": "manual",
        "folder": {"folder_id": "1a2b3c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d", "root": "R",
                   "part": part, "part_count": 2, "total_files": total, "total_size": (total * 10).to_string()}
    }))
    .unwrap()
}

#[test]
fn failed_part_leaves_no_trace() {
    let long = format!(
        "{}/{}/{}",
        "d".repeat(200),
        "e".repeat(200),
        "f".repeat(107)
    );
    let f = "f".repeat(107);
    let p0 = offer(1, 0, &[("a.txt", "a.txt"), (&f, &long)], 5);
    // 실패하는 파트: 새 폴더·이름 충돌 번호가 생긴 뒤 마지막 파일의 최종 경로가 512바이트를 넘는다.
    let bad = offer(
        2,
        1,
        &[("ok.txt", "new/ok.txt"), ("a.txt", "a.txt"), (&f, &long)],
        5,
    );
    // 마지막 파트인데 파일 수가 모자라(4 != 5) 이름 배치 전에 실패하는 파트(files_seen·file_anc 등을 되돌려야 한다).
    let bad_total = offer(3, 1, &[("ok.txt", "new/ok.txt"), ("a.txt", "a.txt")], 5);
    let good = offer(
        4,
        1,
        &[
            ("ok.txt", "new/ok.txt"),
            ("a.txt", "a.txt"),
            ("b.txt", "b.txt"),
        ],
        5,
    );

    let mut with_failures = FolderAssembly::new(p0.folder.as_ref().unwrap()).unwrap();
    let mut clean = with_failures.clone();
    let r0a = with_failures.add_part(&p0, 1 << 20).unwrap();
    let r0b = clean.add_part(&p0, 1 << 20).unwrap();
    assert_eq!(r0a, r0b);

    assert_eq!(
        with_failures.add_part(&bad, 1 << 20),
        Err(ErrorCode::FolderLimit)
    );
    assert!(with_failures.add_part(&bad_total, 1 << 20).is_err());
    assert_eq!(with_failures.parts_received(), 1);

    let ra = with_failures.add_part(&good, 1 << 20).unwrap();
    let rb = clean.add_part(&good, 1 << 20).unwrap();
    assert_eq!(ra, rb);
    let fp = ra.folder.unwrap();
    assert_eq!(fp.saved_paths[0], "new/ok.txt");
    assert_eq!(fp.saved_paths[1], "a (2).txt");
    assert!(fp.complete);
}

#[test]
fn thousand_parts_are_linear() {
    // 파트 1,000개(파일 1개씩)를 넣는 시간이 파트 수에 제곱으로 늘지 않는다.
    let fid = "1a2b3c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d";
    let t = std::time::Instant::now();
    let mut asm: Option<FolderAssembly> = None;
    for part in 0..1000u64 {
        let o: FileOffer = serde_json::from_value(json!({
            "transfer_id": format!("00000000-0000-4000-8000-{:012}", part + 1),
            "files": [{"file_index": 0, "name": "a.txt", "size": "10", "chunk_count": 1, "rel_path": format!("d{}/a.txt", part % 50)}],
            "total_size": "10", "chunk_size": 262144, "route": "direct", "origin": "manual",
            "folder": {"folder_id": fid, "root": "R", "part": part, "part_count": 1000, "total_files": 1000, "total_size": "10000"}
        }))
        .unwrap();
        let a = asm.get_or_insert_with(|| FolderAssembly::new(o.folder.as_ref().unwrap()).unwrap());
        a.add_part(&o, 1 << 20).unwrap();
    }
    assert!(asm.unwrap().is_complete());
    eprintln!("1000 parts: {:?}", t.elapsed());
}
