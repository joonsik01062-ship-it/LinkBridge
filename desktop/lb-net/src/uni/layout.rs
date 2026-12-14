//! 통합 입력 U4: 가장자리 넘김의 순수 계산(운영체제 호출 없음, 단위 시험).
//! 폰이 노트북의 어느 쪽에 놓여 있는지(`Side`), 가상 데스크톱 바깥 변에서 커서가 머무는 시간, 들어갈 때·돌아올 때 위치 변환.
//! 위치는 변을 따라 0~10000(위→아래, 왼쪽→오른쪽).

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Side {
    Left,
    Right,
    Top,
    Bottom,
}

impl Side {
    pub fn parse(s: &str) -> Option<Side> {
        Some(match s {
            "left" => Side::Left,
            "right" => Side::Right,
            "top" => Side::Top,
            "bottom" => Side::Bottom,
            _ => return None,
        })
    }
    pub fn as_str(self) -> &'static str {
        match self {
            Side::Left => "left",
            Side::Right => "right",
            Side::Top => "top",
            Side::Bottom => "bottom",
        }
    }
    /// 폰 쪽에서 노트북을 마주 보는 변(폰이 오른쪽에 있으면 폰의 왼쪽 변).
    pub fn opposite(self) -> Side {
        match self {
            Side::Left => Side::Right,
            Side::Right => Side::Left,
            Side::Top => Side::Bottom,
            Side::Bottom => Side::Top,
        }
    }
}

/// 가상 데스크톱 전체의 바깥 영역(모니터가 여러 개면 모두 합친 사각형, 오른쪽·아래는 미포함).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Bounds {
    pub left: i32,
    pub top: i32,
    pub right: i32,
    pub bottom: i32,
}

impl Bounds {
    fn w(&self) -> i32 {
        (self.right - self.left).max(1)
    }
    fn h(&self) -> i32 {
        (self.bottom - self.top).max(1)
    }
}

/// 모서리(닫기 단추·창 크기 조절이 있는 곳) 근처에서는 넘기지 않는다: 변 길이의 앞뒤 8%.
pub const CORNER_MARGIN: u16 = 800;
/// 가장자리에서 안쪽으로 들어가 커서를 세워 두는 거리(px).
pub const ANCHOR_INSET: i32 = 40;
/// 돌아올 때 노트북 커서를 놓는 안쪽 거리(px): 바로 다시 넘어가지 않도록 앵커보다 크게.
pub const RETURN_INSET: i32 = 80;

fn along(v: i32, lo: i32, len: i32) -> u16 {
    (((v - lo).clamp(0, len) as i64) * 10000 / len as i64) as u16
}

/// 커서가 폰 쪽 바깥 변에 닿아 있으면 변을 따른 위치(모서리 근처면 `None`).
pub fn edge_hit(side: Side, b: Bounds, cursor: (i32, i32)) -> Option<u16> {
    let (x, y) = cursor;
    let (on_edge, pos) = match side {
        Side::Right => (x >= b.right - 1, along(y, b.top, b.h())),
        Side::Left => (x <= b.left, along(y, b.top, b.h())),
        Side::Top => (y <= b.top, along(x, b.left, b.w())),
        Side::Bottom => (y >= b.bottom - 1, along(x, b.left, b.w())),
    };
    if on_edge && (CORNER_MARGIN..=10000 - CORNER_MARGIN).contains(&pos) {
        Some(pos)
    } else {
        None
    }
}

fn at(side: Side, b: Bounds, pos: u16, inset: i32) -> (i32, i32) {
    let pos = i64::from(pos.min(10000));
    let px = b.left + (pos * i64::from(b.w()) / 10000) as i32;
    let py = b.top + (pos * i64::from(b.h()) / 10000) as i32;
    match side {
        Side::Right => (b.right - 1 - inset, py.clamp(b.top, b.bottom - 1)),
        Side::Left => (b.left + inset, py.clamp(b.top, b.bottom - 1)),
        Side::Top => (px.clamp(b.left, b.right - 1), b.top + inset),
        Side::Bottom => (px.clamp(b.left, b.right - 1), b.bottom - 1 - inset),
    }
}

/// 가로채기를 시작할 때 실제 커서를 멈춰 둘 곳(가장자리에서 안쪽으로 [`ANCHOR_INSET`]).
pub fn entry_anchor(side: Side, b: Bounds, pos: u16) -> (i32, i32) {
    at(side, b, pos, ANCHOR_INSET)
}

/// 폰에서 돌아올 때 노트북 커서를 놓을 곳.
pub fn return_point(side: Side, b: Bounds, pos: u16) -> (i32, i32) {
    at(side, b, pos, RETURN_INSET)
}

/// 가장자리에 일정 시간 머물렀는지 판단한다. 한 번 발동하면 가장자리를 떠났다 와야 다시 발동한다.
pub struct EdgeDetector {
    dwell_ms: u64,
    since: Option<u64>,
    fired: bool,
    cooldown_until: u64,
}

impl EdgeDetector {
    pub fn new(dwell_ms: u64) -> EdgeDetector {
        EdgeDetector {
            dwell_ms,
            since: None,
            fired: false,
            cooldown_until: 0,
        }
    }

    /// 한동안(ms) 발동하지 않는다(복귀 직후 되돌아가는 것 방지).
    pub fn cooldown(&mut self, now: u64, ms: u64) {
        self.cooldown_until = now + ms;
        self.since = None;
        self.fired = true; // 가장자리를 한 번 떠나야 풀린다
    }

    pub fn update(&mut self, now: u64, hit: Option<u16>) -> Option<u16> {
        let Some(pos) = hit else {
            self.since = None;
            self.fired = false;
            return None;
        };
        if self.fired || now < self.cooldown_until {
            return None;
        }
        let t0 = *self.since.get_or_insert(now);
        if now.saturating_sub(t0) >= self.dwell_ms {
            self.fired = true;
            self.since = None;
            return Some(pos);
        }
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const B: Bounds = Bounds {
        left: 0,
        top: 0,
        right: 1920,
        bottom: 1080,
    };

    #[test]
    fn right_edge_hit_and_position() {
        assert_eq!(edge_hit(Side::Right, B, (1919, 540)), Some(5000));
        assert_eq!(edge_hit(Side::Right, B, (1918, 540)), None);
        // 모서리 근처는 제외(닫기 단추 보호)
        assert_eq!(edge_hit(Side::Right, B, (1919, 3)), None);
        assert_eq!(edge_hit(Side::Right, B, (1919, 1077)), None);
        assert!(edge_hit(Side::Right, B, (1919, 200)).is_some());
    }

    #[test]
    fn other_sides() {
        assert_eq!(edge_hit(Side::Left, B, (0, 540)), Some(5000));
        assert_eq!(edge_hit(Side::Top, B, (960, 0)), Some(5000));
        assert_eq!(edge_hit(Side::Bottom, B, (960, 1079)), Some(5000));
        assert_eq!(edge_hit(Side::Left, B, (1, 540)), None);
    }

    #[test]
    fn negative_origin_secondary_monitor() {
        let b = Bounds {
            left: -1920,
            top: 0,
            right: 1920,
            bottom: 1080,
        };
        assert_eq!(edge_hit(Side::Left, b, (-1920, 540)), Some(5000));
        assert_eq!(edge_hit(Side::Right, b, (1919, 540)), Some(5000));
        assert_eq!(edge_hit(Side::Top, b, (0, 0)), Some(5000));
    }

    #[test]
    fn anchor_is_inside_and_return_is_further_inside() {
        let a = entry_anchor(Side::Right, B, 5000);
        assert_eq!(a, (1919 - ANCHOR_INSET, 540));
        let r = return_point(Side::Right, B, 2500);
        assert_eq!(r, (1919 - RETURN_INSET, 270));
        assert!(
            r.0 < a.0,
            "복귀 지점이 앵커보다 안쪽이어야 바로 다시 넘어가지 않는다"
        );
        assert_eq!(return_point(Side::Left, B, 0), (RETURN_INSET, 0));
        assert_eq!(entry_anchor(Side::Bottom, B, 10000).1, 1079 - ANCHOR_INSET);
    }

    #[test]
    fn return_position_round_trips_within_a_pixel() {
        for pos in [800u16, 2500, 5000, 9200] {
            let (_, y) = return_point(Side::Right, B, pos);
            let back = along(y, 0, 1080);
            assert!((back as i32 - pos as i32).abs() <= 10);
        }
    }

    #[test]
    fn dwell_fires_once_then_needs_leaving() {
        let mut d = EdgeDetector::new(300);
        assert_eq!(d.update(0, Some(5000)), None);
        assert_eq!(d.update(200, Some(5000)), None);
        assert_eq!(d.update(300, Some(5000)), Some(5000));
        assert_eq!(d.update(900, Some(5000)), None); // 계속 머물러도 다시 발동 안 함
        assert_eq!(d.update(1000, None), None);
        assert_eq!(d.update(1100, Some(4000)), None);
        assert_eq!(d.update(1400, Some(4000)), Some(4000));
    }

    #[test]
    fn leaving_resets_dwell_timer() {
        let mut d = EdgeDetector::new(300);
        d.update(0, Some(5000));
        d.update(200, None);
        assert_eq!(d.update(250, Some(5000)), None);
        assert_eq!(d.update(500, Some(5000)), None);
        assert_eq!(d.update(560, Some(5000)), Some(5000));
    }

    #[test]
    fn cooldown_blocks_until_edge_left() {
        let mut d = EdgeDetector::new(100);
        d.cooldown(0, 2000);
        assert_eq!(d.update(3000, Some(5000)), None); // 아직 가장자리를 떠난 적 없음
        d.update(3100, None);
        assert_eq!(d.update(3200, Some(5000)), None);
        assert_eq!(d.update(3300, Some(5000)), Some(5000));
    }

    #[test]
    fn side_strings() {
        for s in ["left", "right", "top", "bottom"] {
            assert_eq!(Side::parse(s).unwrap().as_str(), s);
        }
        assert!(Side::parse("x").is_none());
        assert_eq!(Side::Right.opposite(), Side::Left);
    }
}
