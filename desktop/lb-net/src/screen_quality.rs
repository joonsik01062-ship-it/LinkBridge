//! 화면 보기 화질 단계(규격 2.40.3): 폰이 설정에서 고른 `quality`(`fast`·`balanced`·`sharp`)를 노트북이 받아 압축 값으로 바꾼다.
//! OS와 무관한 순수 계산이라 그대로 시험한다. 화질과 속도는 서로 당기므로 사용자가 고르게 한다(docs/제작-지연.md '2차').
//!
//! - **움직이는 중**: 4:2:0, 한 장 목표 크기에 맞춰 화질 자동 조절(목표를 크게 넘으면 해상도 75%→50% 강등, 기존 규칙).
//! - **드문 변화**(타자·마우스 올림처럼 앞 변화와 [`SPARSE_GAP_MS`] 이상 떨어진 장): 조금 더 높은 화질로 한 장.
//! - **멎은 뒤**([`STILL_MS`] 동안 변화 없음): 100% 해상도·4:4:4·높은 화질의 선명한 한 장을 한 번 더 보낸다. 이후 1초 되보내기는 그 장을 그대로 다시 보낸다(압축 안 함).
use crate::screen_codec::Chroma;

/// 화면이 이만큼(ms) 안 바뀌면 멎은 것으로 보고 선명한 한 장을 보낸다.
pub const STILL_MS: u64 = 120;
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
            // 이전 값(품질 80·90KB) 근처, 4:2:0이라 더 빠르다.
            Quality::Fast => Params {
                q_move: 80,
                q_slow: 82,
                target: 90_000,
                q_still: 86,
                still_limit: 250_000,
                max_w: 1920,
                max_h: 1080,
                move_chroma: Chroma::C420,
            },
            Quality::Balanced => Params {
                q_move: 84,
                q_slow: 88,
                target: 120_000,
                q_still: 92,
                still_limit: 450_000,
                max_w: 1920,
                max_h: 1080,
                move_chroma: Chroma::C420,
            },
            Quality::Sharp => Params {
                q_move: 88,
                q_slow: 92,
                target: 180_000,
                q_still: 95,
                still_limit: 700_000,
                max_w: 2560,
                max_h: 1440,
                move_chroma: Chroma::C420,
            },
        }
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
        // 이전 고정값(품질 80, 90KB)보다 균형이 눈에 띄게 높다.
        assert!(b.q_move > 80 && b.target > 90_000);
        for p in [f, b, s] {
            assert!(p.q_move <= p.q_slow && p.q_slow < p.q_still);
            assert!(p.target < p.still_limit);
            // 한 장은 데이터 프레임 한도(1 MiB)보다 충분히 작아야 한다.
            assert!(p.still_limit < crate::screen_codec::MAX_BODY - 4096);
        }
        assert!(s.max_w >= b.max_w && s.max_h >= b.max_h);
    }

    #[test]
    fn classify_by_gap() {
        assert_eq!(classify_new(10), Mode::Moving);
        assert_eq!(classify_new(SPARSE_GAP_MS - 1), Mode::Moving);
        assert_eq!(classify_new(SPARSE_GAP_MS), Mode::Sparse);
        assert_eq!(classify_new(5_000), Mode::Sparse);
    }
}
