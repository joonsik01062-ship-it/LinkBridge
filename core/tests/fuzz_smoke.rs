//! 무작위 입력 스모크 시험: 고정 시드(xorshift64)로 결정적이다. 패닉이 없어야 하고, 파일명 정제는
//! 멱등이며 결과가 1~255바이트·`/`·`\`·`.`·`..` 없음이어야 한다.

use lb_core::filename::{sanitize_filename, sanitize_filename_bytes};
use lb_core::frame::{parse_frame, ConnState};
use lb_core::json::parse_object;

const ITERATIONS: usize = 20_000;

struct Rng(u64);
impl Rng {
    fn next(&mut self) -> u64 {
        let mut x = self.0;
        x ^= x << 13;
        x ^= x >> 7;
        x ^= x << 17;
        self.0 = x;
        x
    }
}

#[test]
fn fuzz_frames_no_panic() {
    let mut r = Rng(0x9e37_79b9_7f4a_7c15);
    for _ in 0..ITERATIONS {
        let n = (r.next() % 80) as usize;
        let mut b: Vec<u8> = (0..n).map(|_| r.next() as u8).collect();
        if n > 4 && r.next().is_multiple_of(2) {
            b[0] = 0;
            b[1] = 0;
        }
        for st in [ConnState::PairingPreAuth, ConnState::NormalFirstFrame] {
            let _ = parse_frame(&b, st);
        }
    }
}

#[test]
fn fuzz_json_no_panic() {
    let mut r = Rng(0x1234_5678_9abc_def1);
    let alphabet = br#"{}[]",:0123456789.eE+-truefalsnl\ ua"#;
    for _ in 0..ITERATIONS {
        let n = (r.next() % 64) as usize;
        let b: Vec<u8> = (0..n)
            .map(|_| alphabet[(r.next() % alphabet.len() as u64) as usize])
            .collect();
        let _ = parse_object(&b);
    }
}

#[test]
fn fuzz_filenames_invariants() {
    let mut r = Rng(12345);
    let mut accepted = 0usize;
    for _ in 0..ITERATIONS {
        let n = (r.next() % 300) as usize;
        let b: Vec<u8> = (0..n).map(|_| r.next() as u8).collect();
        if let Ok(s) = sanitize_filename_bytes(&b) {
            accepted += 1;
            assert!(!s.is_empty() && s.len() <= 255, "{s:?}");
            assert!(!s.contains('/') && !s.contains('\\'), "{s:?}");
            assert!(s != "." && s != "..", "{s:?}");
            assert_eq!(
                sanitize_filename(&s).as_deref(),
                Ok(s.as_str()),
                "멱등이 아님: {s:?}"
            );
        }
    }
    // 무작위 바이트는 대부분 잘못된 UTF-8이라 거절된다. 통과한 입력이 하나도 없으면 시험이 무의미하다.
    // 그래서 유효한 UTF-8 무작위 문자열(위험 문자 포함)도 따로 돌린다.
    let pool: Vec<char> = "ab.CON /\\:*?\"<>|\u{202e}\u{200b}한é\u{0301}\t~ 0_"
        .chars()
        .collect();
    for _ in 0..ITERATIONS {
        let n = 1 + (r.next() % 20) as usize;
        let s: String = (0..n)
            .map(|_| pool[(r.next() % pool.len() as u64) as usize])
            .collect();
        if let Ok(o) = sanitize_filename(&s) {
            accepted += 1;
            assert!(!o.is_empty() && o.len() <= 255, "{o:?}");
            assert!(!o.contains('/') && !o.contains('\\'), "{o:?}");
            assert!(o != "." && o != "..", "{o:?}");
            assert_eq!(
                sanitize_filename(&o).as_deref(),
                Ok(o.as_str()),
                "{s:?} -> {o:?}"
            );
        }
    }
    assert!(accepted > 1_000, "통과한 입력이 너무 적다: {accepted}");
}
