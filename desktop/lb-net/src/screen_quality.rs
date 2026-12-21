//! 화면 보기 화질 단계(규격 2.40.3): 폰이 설정에서 고른 `quality`(`fast`·`balanced`·`sharp`)를 노트북이 받아 압축 값으로 바꾼다.
//! OS와 무관한 순수 계산이라 그대로 시험한다. 화질과 속도는 서로 당기므로 사용자가 고르게 한다(docs/제작-지연.md '2차').
//!
//! - **움직이는 중**: 4:2:0, 한 장 목표 크기에 맞춰 화질 자동 조절(목표를 크게 넘으면 해상도 75%→50% 강등, 기존 규칙).
//! - **드문 변화**(타자·마우스 올림처럼 앞 변화와 [`SPARSE_GAP_MS`] 이상 떨어진 장): 조금 더 높은 화질로 한 장.
//! - **멎은 뒤**([`STILL_MS`] 동안 변화 없음): 100% 해상도·4:4:4·높은 화질의 선명한 한 장을 한 번 더 보낸다. 이후 1초 되보내기는 그 장을 그대로 다시 보낸다(압축 안 함).
use crate::screen_codec::Chroma;

/// 화면이 이만큼(ms) 안 바뀌면 멎은 것으로 보고 선명한 한 장을 보낸다.
pub const STILL_MS: u64 = 120;
/// 세션 시작 후 이 시간(ms) 동안은 멎음 판정을 짧게 해 첫 선명한 장이 빨리 가게 한다('초반 정지 사진' 완화).
pub const STARTUP_MS: u64 = 3_000;
pub const STARTUP_STILL_MS: u64 = 40;
/// 첫 장의 해상도(%): 작게 빨리 보내고 곧바로 선명한 장이 뒤따른다.
pub const FIRST_PCT: u32 = 50;

/// 세션 시작 후 `since_start_ms`일 때 '멎었다'고 볼 변화 없음 시간(ms).
pub fn still_ms(since_start_ms: u64) -> u64 {
    if since_start_ms < STARTUP_MS {
        STARTUP_STILL_MS
    } else {
        STILL_MS
    }
}

/// 캡처가 한 장도 못 줬을 때 직접 한 장 찍어 볼 때인가: 시작 후 [`FIRST_TRY_MS`] 지났고, 앞 시도로부터 [`FIRST_RETRY_MS`] 지났다.
pub fn first_frame_retry_due(since_start_ms: u64, since_last_try_ms: Option<u64>) -> bool {
    since_start_ms >= FIRST_TRY_MS
        && match since_last_try_ms {
            Some(t) => t >= FIRST_RETRY_MS,
            None => true,
        }
}
pub const FIRST_TRY_MS: u64 = 500;
pub const FIRST_RETRY_MS: u64 = 800;

/// 앞 변화로부터 이만큼(ms) 이상 떨어져 온 장은 '드문 변화'(타자·클릭 결과)로 보고 화질을 조금 더 높인다.
pub const SPARSE_GAP_MS: u64 = 90;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Quality {
    Fast,
    Balanced,
    Sharp,
}

/// 화질 단계별 압축 값.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Params {
    /// 움직이는 중 화질 상한(처음 값; 자동 조절이 목표 크기에 맞춰 내렸다 올린다).
    pub q_move: u8,
    /// 드문 변화 장의 화질.
    pub q_slow: u8,
    /// 움직이는 중 한 장 목표 크기(바이트).
    pub target: usize,
    /// 멎은 뒤 선명한 한 장의 화질·크기 한도(바이트; 넘으면 화질을 낮춰 다시 압축).
    pub q_still: u8,
    pub still_limit: usize,
    /// 이 단계가 받아 주는 최대 해상도(폰 요청과 작은 쪽을 쓴다).
    pub max_w: u32,
    pub max_h: u32,
    /// 움직이는 장의 색 표본 방식(선명한 한 장은 항상 4:4:4).
    pub move_chroma: Chroma,
}

impl Quality {
    /// 요청 문자열. 없거나 모르는 값이면 균형(옛 폰은 이 필드가 없다).
    pub fn parse(s: Option<&str>) -> Quality {
        match s {
            Some("fast") => Quality::Fast,
            Some("sharp") => Quality::Sharp,
            _ => Quality::Balanced,
        }
    }

    pub fn name(self) -> &'static str {
        match self {
            Quality::Fast => "fast",
            Quality::Balanced => "balanced",
            Quality::Sharp => "sharp",
        }
    }

    pub fn params(self) -> Params {
        match self {
            // 한 장 크기는 '와이파이 실효 20Mbps에서 쓰는 데 걸리는 시간'으로 정한다(아래 [`write_ms`]):
            // 영상 장과 커서·조작 응답이 한 TCP 연결을 쓰므로, 큰 장을 쓰는 동안 커서 메시지는 그 뒤에서 기다린다.
            Quality::Fast => Params {
                q_move: 76,
                q_slow: 80,
                target: 40_000,
                q_still: 86,
                still_limit: 200_000,
                max_w: 1920,
                max_h: 1080,
                move_chroma: Chroma::C420,
            },
            Quality::Balanced => Params {
                q_move: 80,
                q_slow: 86,
                target: 60_000,
                q_still: 91,
                still_limit: 320_000,
                max_w: 1920,
                max_h: 1080,
                move_chroma: Chroma::C420,
            },
            Quality::Sharp => Params {
                q_move: 84,
                q_slow: 90,
                target: 100_000,
                q_still: 95,
                still_limit: 600_000,
                max_w: 2560,
                max_h: 1440,
                move_chroma: Chroma::C420,
            },
        }
    }
}

/// 실효 처리량 `mbps`(Mbit/s)에서 `bytes` 바이트를 한 연결로 쓰는 데 걸리는 시간(ms). 와이파이 실효는 표기 속도의 절반 이하인 일이 흔해 20Mbps를 기준으로 삼는다.
pub fn write_ms(bytes: usize, mbps: u32) -> f64 {
    bytes as f64 * 8.0 / (f64::from(mbps.max(1)) * 1000.0)
}

/// 움직이는 장의 화질 자동 조절 한 걸음: 목표보다 25% 넘게 크면 **크기 비율만큼 한꺼번에** 내리고(8·14·20), 절반 밑이면 조금 올린다.
/// 한 장이 목표의 몇 배인 순간(창을 끌 때 등)에 몇 장을 더 큰 채로 보내 커서·조작 응답을 막지 않게 한다.
pub fn adapt_quality(q: u8, len: usize, target: usize, q_max: u8) -> u8 {
    if len > target + target / 4 {
        let drop = if len >= target * 3 {
            20
        } else if len >= target * 2 {
            14
        } else {
            8
        };
        q.saturating_sub(drop).max(30)
    } else if len < target / 2 && q < q_max {
        (q + 2).min(q_max)
    } else {
        q
    }
}

/// 압축 스레드가 이번 장을 어떻게 만들지.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Mode {
    /// 움직이는 중(자동 조절 화질).
    Moving,
    /// 앞 변화와 떨어진 드문 변화.
    Sparse,
    /// 멎은 뒤 선명한 한 장.
    Sharp,
    /// 정지 화면의 1초 되보내기(앞서 보낸 선명한 장을 다시 보낸다).
    Keepalive,
}

/// 새로 읽은 장이 움직이는 중인지 드문 변화인지: 앞 변화로부터의 간격(ms)으로 가른다.
pub fn classify_new(gap_since_prev_change_ms: u64) -> Mode {
    if gap_since_prev_change_ms >= SPARSE_GAP_MS {
        Mode::Sparse
    } else {
        Mode::Moving
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_defaults_to_balanced_and_knows_three() {
        assert_eq!(Quality::parse(None), Quality::Balanced);
        assert_eq!(Quality::parse(Some("???")), Quality::Balanced);
        assert_eq!(Quality::parse(Some("fast")), Quality::Fast);
        assert_eq!(Quality::parse(Some("sharp")), Quality::Sharp);
        assert_eq!(Quality::parse(Some("balanced")), Quality::Balanced);
        for q in [Quality::Fast, Quality::Balanced, Quality::Sharp] {
            assert_eq!(Quality::parse(Some(q.name())), q);
        }
    }

    #[test]
    fn steps_are_ordered_and_balanced_is_sharper_than_old_default() {
        let (f, b, s) = (
            Quality::Fast.params(),
            Quality::Balanced.params(),
            Quality::Sharp.params(),
        );
        assert!(f.q_move < b.q_move && b.q_move < s.q_move);
        assert!(f.target < b.target && b.target < s.target);
        assert!(f.q_still < b.q_still && b.q_still < s.q_still);
        // 움직이는 중 한 장은 실효 20Mbps에서 40ms 안에 나가야 한다(커서·조작 응답이 그 뒤에서 기다리는 시간의 상한).
        for p in [f, b, s] {
            assert!(write_ms(p.target, 20) <= 40.0, "{} bytes", p.target);
        }
        // 균형(기본값)은 더 엄격하게 25ms 안.
        assert!(write_ms(b.target, 20) <= 25.0);
        // 멎은 뒤 선명한 한 장도 20Mbps에서 0.2초(균형 기준)를 넘기지 않는다.
        assert!(write_ms(b.still_limit, 20) <= 200.0);
        for p in [f, b, s] {
            assert!(p.q_move <= p.q_slow && p.q_slow < p.q_still);
            assert!(p.target < p.still_limit);
            // 한 장은 데이터 프레임 한도(1 MiB)보다 충분히 작아야 한다.
            assert!(p.still_limit < crate::screen_codec::MAX_BODY - 4096);
        }
        assert!(s.max_w >= b.max_w && s.max_h >= b.max_h);
    }

    #[test]
    fn adapt_drops_in_proportion_and_recovers_slowly() {
        let t = 60_000;
        assert_eq!(adapt_quality(80, 70_000, t, 80), 80); // 25% 이내는 그대로
        assert_eq!(adapt_quality(80, 80_000, t, 80), 72);
        assert_eq!(adapt_quality(80, 130_000, t, 80), 66);
        assert_eq!(adapt_quality(80, 400_000, t, 80), 60);
        assert_eq!(adapt_quality(35, 400_000, t, 80), 30); // 바닥
        assert_eq!(adapt_quality(70, 20_000, t, 80), 72);
        assert_eq!(adapt_quality(79, 20_000, t, 80), 80); // 상한 넘지 않음
        assert_eq!(adapt_quality(80, 20_000, t, 80), 80);
    }

    #[test]
    fn startup_is_quick_then_normal() {
        assert_eq!(still_ms(0), STARTUP_STILL_MS);
        assert_eq!(still_ms(STARTUP_MS - 1), STARTUP_STILL_MS);
        assert_eq!(still_ms(STARTUP_MS), STILL_MS);
        const { assert!(STARTUP_STILL_MS < STILL_MS && FIRST_PCT < 100 && FIRST_PCT >= 25) };
    }

    #[test]
    fn first_frame_retry_timing() {
        assert!(!first_frame_retry_due(499, None));
        assert!(first_frame_retry_due(500, None));
        assert!(!first_frame_retry_due(900, Some(799)));
        assert!(first_frame_retry_due(900, Some(800)));
    }

    #[test]
    fn classify_by_gap() {
        assert_eq!(classify_new(10), Mode::Moving);
        assert_eq!(classify_new(SPARSE_GAP_MS - 1), Mode::Moving);
        assert_eq!(classify_new(SPARSE_GAP_MS), Mode::Sparse);
        assert_eq!(classify_new(5_000), Mode::Sparse);
    }
}

/// 합성 1080p 화면으로 3단계의 장당 압축 시간·크기를 재는 수동 벤치(`cargo test -p lb-net --release bench_quality -- --ignored --nocapture`).
/// 실제 화면이 아니라 글자 같은 선 + 사진 같은 구역을 섞은 합성 장이라 크기는 어림이고, 시간은 이 기계 기준이다.
#[cfg(test)]
mod bench {
    use super::*;
    use crate::screen_codec as codec;
    use std::time::Instant;

    fn synth(w: u32, h: u32, shift: u32, dense: bool) -> Vec<u8> {
        let mut v = vec![255u8; (w * h * 3) as usize];
        let mut s = 12345u32 ^ shift;
        let mut rnd = move || {
            s ^= s << 13;
            s ^= s >> 17;
            s ^= s << 5;
            s
        };
        for y in 0..h {
            for x in 0..w {
                let i = ((y * w + x) * 3) as usize;
                let xs = x + shift;
                if xs > w * 2 / 3 && y > h / 3 && y < h * 2 / 3 {
                    // 사진·영상 같은 구역
                    let n = rnd() & 3;
                    v[i] = ((xs * 255 / w + n) & 255) as u8;
                    v[i + 1] = ((y * 255 / h + n) & 255) as u8;
                    v[i + 2] = (128 + n) as u8;
                } else if (y % 18) < 9 && (xs % 11) < 6 && (dense || (y / 18) % 6 == 0) {
                    // 글자 같은 획
                    v[i] = 20;
                    v[i + 1] = 20;
                    v[i + 2] = 30;
                }
            }
        }
        v
    }

    #[test]
    #[ignore]
    fn bench_quality() {
        let (w, h) = (1920, 1080);
        for dense in [false, true] {
            println!(
                "== {} 합성 1080p ==",
                if dense {
                    "글자 가득(최악 쪽)"
                } else {
                    "듬성한 데스크톱"
                }
            );
            let frame = synth(w, h, 0, dense);
            for q in [Quality::Fast, Quality::Balanced, Quality::Sharp] {
                let p = q.params();
                for (name, qual, chroma, lim) in [
                    ("moving", p.q_move, p.move_chroma, usize::MAX),
                    ("sharp ", p.q_still, Chroma::C444, p.still_limit),
                ] {
                    let n = 8;
                    let t = Instant::now();
                    let mut len = 0;
                    for _ in 0..n {
                        len = codec::encode_within_c(&frame, w, h, qual, lim, chroma)
                            .unwrap()
                            .len();
                    }
                    let ms = t.elapsed().as_secs_f64() * 1000.0 / n as f64;
                    println!(
                        "{:8} {} q{} {:?}: {:6} bytes, {:.1} ms/장 (목표 {} / 한도 {})",
                        q.name(),
                        name,
                        qual,
                        chroma,
                        len,
                        ms,
                        p.target,
                        p.still_limit
                    );
                }
            }
        }
        let rgb = vec![128u8; 1920 * 1080 * 4];
        let t = Instant::now();
        for _ in 0..8 {
            let _ = codec::scale_to_rgb(&rgb, 1920, 1080, 1920 * 4, 1440, 810);
        }
        println!(
            "scale 1920->1440 {:.1} ms",
            t.elapsed().as_secs_f64() * 125.0
        );
        let t = Instant::now();
        for _ in 0..8 {
            let _ = codec::scale_to_rgb_smooth(&rgb, 1920, 1080, 1920 * 4, 1920, 1080);
        }
        println!("smooth 1:1 {:.1} ms", t.elapsed().as_secs_f64() * 125.0);
    }
}
