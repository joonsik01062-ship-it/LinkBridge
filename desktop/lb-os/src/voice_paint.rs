//! 말로 조작의 번호표 그리기: 자리 잡기와 그림 만들기(운영체제 호출 없음, 어디서나 시험할 수 있다).
use crate::Rect;

/// 번호표 하나: 이 자리에 있는 것의 번호.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Mark {
    pub n: u32,
    pub rect: Rect,
}

/// 그린 그림. 색 차례는 파랑·초록·빨강·불투명, 글자판이 아닌 곳은 완전히 투명하다.
pub struct Sheet {
    pub area: Rect,
    pub w: usize,
    pub h: usize,
    pub px: Vec<u8>,
}

/// 100%일 때의 글자 높이·사이·둘레(픽셀).
const TEXT_H: f32 = 11.0;
const PAD: f32 = 3.5;
const BOX: [u8; 4] = [0x3D, 0xDE, 0xFF, 0xFF];
const INK: [u8; 4] = [0x18, 0x14, 0x14, 0xFF];

type P = (f32, f32);
/// 숫자 모양: 너비 10, 높이 16 칸에 그은 꺾은선들.
const DIGITS: [&[&[P]]; 9] = [
    &[&[
        (5.0, 0.0),
        (8.0, 1.0),
        (10.0, 4.5),
        (10.0, 11.5),
        (8.0, 15.0),
        (5.0, 16.0),
        (2.0, 15.0),
        (0.0, 11.5),
        (0.0, 4.5),
        (2.0, 1.0),
        (5.0, 0.0),
    ]],
    &[&[(1.5, 3.5), (6.0, 0.0), (6.0, 16.0)]],
    &[&[
        (0.5, 4.0),
        (1.5, 1.2),
        (5.0, 0.0),
        (8.5, 1.2),
        (9.5, 4.2),
        (8.5, 7.2),
        (0.0, 16.0),
        (10.0, 16.0),
    ]],
    &[
        &[
            (0.5, 2.5),
            (2.5, 0.5),
            (5.0, 0.0),
            (8.3, 1.0),
            (9.3, 4.0),
            (8.0, 7.0),
            (4.5, 7.8),
        ],
        &[
            (4.5, 7.8),
            (8.5, 8.7),
            (10.0, 11.8),
            (8.6, 15.0),
            (5.0, 16.0),
            (2.0, 15.3),
            (0.0, 13.0),
        ],
    ],
    &[&[(7.5, 16.0), (7.5, 0.0), (0.0, 11.5), (10.0, 11.5)]],
    &[&[
        (9.0, 0.0),
        (1.5, 0.0),
        (0.8, 7.0),
        (4.5, 6.0),
        (8.5, 7.0),
        (10.0, 10.8),
        (8.5, 14.8),
        (4.8, 16.0),
        (1.8, 15.3),
        (0.0, 13.2),
    ]],
    &[&[
        (8.0, 0.0),
        (3.0, 4.5),
        (0.3, 9.0),
        (0.0, 11.5),
        (1.5, 15.0),
        (5.0, 16.0),
        (8.5, 15.0),
        (10.0, 11.2),
        (8.5, 7.6),
        (5.0, 6.6),
        (1.5, 8.0),
        (0.0, 11.5),
    ]],
    &[&[(0.0, 0.0), (10.0, 0.0), (4.0, 16.0)]],
    &[
        &[
            (5.0, 0.0),
            (8.4, 1.0),
            (9.2, 4.0),
            (8.0, 7.0),
            (5.0, 7.7),
            (2.0, 7.0),
            (0.8, 4.0),
            (1.6, 1.0),
            (5.0, 0.0),
        ],
        &[
            (5.0, 7.7),
            (8.6, 8.7),
            (10.0, 11.8),
            (8.6, 15.0),
            (5.0, 16.0),
            (1.4, 15.0),
            (0.0, 11.8),
            (1.4, 8.7),
            (5.0, 7.7),
        ],
    ],
];

/// 점에서 선분까지의 거리.
fn gap(p: P, a: P, b: P) -> f32 {
    let (dx, dy) = (b.0 - a.0, b.1 - a.1);
    let len = dx * dx + dy * dy;
    let t = if len > 0.0 {
        (((p.0 - a.0) * dx + (p.1 - a.1) * dy) / len).clamp(0.0, 1.0)
    } else {
        0.0
    };
    (p.0 - a.0 - t * dx).hypot(p.1 - a.1 - t * dy)
}

/// 그 숫자의 획에서 떨어진 거리(칸 단위). 9는 6을 뒤집은 것이다.
fn far(d: u8, p: P) -> f32 {
    let (d, p) = if d == 9 {
        (6, (10.0 - p.0, 16.0 - p.1))
    } else {
        (d, p)
    };
    DIGITS[usize::from(d)]
        .iter()
        .flat_map(|line| line.windows(2))
        .map(|s| gap(p, s[0], s[1]))
        .fold(f32::MAX, f32::min)
}

fn digits(n: u32) -> Vec<u8> {
    n.to_string().bytes().map(|b| b - b'0').collect()
}

/// 번호표의 크기(너비, 높이). `k` = 화면 배율(1.0 = 100%).
fn size(n: u32, k: f32) -> (i32, i32) {
    let c = digits(n).len() as f32;
    let one = TEXT_H * 10.0 / 16.0;
    let w = c * one + (c - 1.0) * 2.5 + PAD * 2.0;
    (
        (w * k).ceil() as i32,
        ((TEXT_H + PAD * 2.0) * k).ceil() as i32,
    )
}

fn hit(a: Rect, b: Rect) -> bool {
    a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom
}

/// 번호표를 놓을 자리들. 그림을 덜 가리게 모서리에 걸치고, 다른 번호표와 겹치면 다른 쪽을 써 본다.
pub fn places(marks: &[Mark], area: Rect, k: f32) -> Vec<Rect> {
    let mut out: Vec<Rect> = Vec::with_capacity(marks.len());
    for m in marks {
        let (w, h) = size(m.n, k);
        let r = m.rect;
        let mid = (r.top + r.bottom - h) / 2;
        let at = |(x, y): (i32, i32)| {
            let left = x.min(area.right - w).max(area.left);
            let top = y.min(area.bottom - h).max(area.top);
            Rect {
                left,
                top,
                right: left + w,
                bottom: top + h,
            }
        };
        let tries = [
            (r.left - w / 2, r.top - h / 2),
            (r.left - w, mid),
            (r.right - w / 2, r.top - h / 2),
            (r.left - w / 2, r.bottom - h / 2),
            (r.right - w / 2, r.bottom - h / 2),
            (r.right, mid),
            ((r.left + r.right - w) / 2, r.top - h / 2),
            ((r.left + r.right - w) / 2, mid),
        ]
        .map(at);
        let free = tries.iter().find(|t| !out.iter().any(|o| hit(*o, **t)));
        out.push(*free.unwrap_or(&tries[0]));
    }
    out
}

/// `area`를 덮는 그림 한 장에 번호표를 모두 그린다.
pub fn paint(marks: &[Mark], area: Rect, k: f32) -> Option<Sheet> {
    let w = usize::try_from(area.right - area.left).ok()?;
    let h = usize::try_from(area.bottom - area.top).ok()?;
    if w == 0 || h == 0 || w.checked_mul(h)? > 100_000_000 {
        return None;
    }
    let mut px = vec![0u8; w * h * 4];
    // 앞 번호가 위에 보이게 뒤에서부터 그린다.
    for (m, b) in marks.iter().zip(places(marks, area, k)).rev() {
        let ds = digits(m.n);
        let one = TEXT_H * 10.0 / 16.0;
        let edge = k.max(1.0);
        for y in b.top.max(area.top)..b.bottom.min(area.bottom) {
            for x in b.left.max(area.left)..b.right.min(area.right) {
                let (dx, dy) = ((x - b.left) as f32 + 0.5, (y - b.top) as f32 + 0.5);
                let rim = dx
                    .min(dy)
                    .min((b.right - b.left) as f32 - dx)
                    .min((b.bottom - b.top) as f32 - dy);
                let mut ink = if rim < edge { 1.0 } else { 0.0 };
                for (i, d) in ds.iter().enumerate() {
                    // 픽셀 → 숫자 칸.
                    let u = 16.0 / TEXT_H;
                    let gx = (dx / k - PAD - i as f32 * (one + 2.5)) * u;
                    let gy = (dy / k - PAD) * u;
                    if (-3.0..13.0).contains(&gx) {
                        let off = (far(*d, (gx, gy)) - 1.25) * k / u;
                        ink = f32::max(ink, (0.5 - off).clamp(0.0, 1.0));
                    }
                }
                let at = ((y - area.top) as usize * w + (x - area.left) as usize) * 4;
                for c in 0..4 {
                    let mix = f32::from(BOX[c]) * (1.0 - ink) + f32::from(INK[c]) * ink;
                    px[at + c] = mix.round() as u8;
                }
            }
        }
    }
    Some(Sheet { area, w, h, px })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn r(left: i32, top: i32, right: i32, bottom: i32) -> Rect {
        Rect {
            left,
            top,
            right,
            bottom,
        }
    }

    #[test]
    fn labels_stay_inside_and_apart() {
        let area = r(-1920, 0, 0, 1080); // 왼쪽 화면
        let marks: Vec<Mark> = (0..30)
            .map(|i| Mark {
                n: i + 1,
                rect: r(-1920 + 40 * i as i32, 0, -1920 + 40 * i as i32 + 32, 32),
            })
            .collect();
        for k in [1.0, 1.5, 2.0] {
            let at = places(&marks, area, k);
            for (i, a) in at.iter().enumerate() {
                assert!(a.left >= area.left && a.top >= area.top && a.right <= area.right);
                if k < 2.0 {
                    assert!(!at[..i].iter().any(|b| hit(*a, *b)), "{k} {i}");
                }
            }
        }
    }

    #[test]
    fn only_the_labels_are_painted() {
        let area = r(100, 100, 300, 200);
        let m = [Mark {
            n: 7,
            rect: r(180, 140, 220, 170),
        }];
        let s = paint(&m, area, 1.0).unwrap();
        let b = places(&m, area, 1.0)[0];
        let (mut full, mut ink) = (0, 0);
        for (i, p) in s.px.as_chunks::<4>().0.iter().enumerate() {
            let (x, y) = (100 + (i % s.w) as i32, 100 + (i / s.w) as i32);
            let on = b.left <= x && x < b.right && b.top <= y && y < b.bottom;
            assert_eq!(p[3] == 255, on, "{x} {y}");
            assert!(p[3] == 0 || p[3] == 255);
            full += usize::from(on);
            ink += usize::from(on && p[2] < 100);
        }
        assert_eq!(full as i32, (b.right - b.left) * (b.bottom - b.top));
        assert!(ink * 5 > full && ink * 5 < full * 4, "{ink}/{full}");
        assert!(paint(&m, r(5, 5, 5, 5), 1.0).is_none());
    }

    /// 모든 숫자가 서로 다르게 보인다.
    #[test]
    fn digits_do_not_look_alike() {
        let shape = |d: u8| -> Vec<bool> {
            (0..16 * 10)
                .map(|i| far(d, ((i % 10) as f32 + 0.5, (i / 10) as f32 + 0.5)) < 1.3)
                .collect()
        };
        for a in 0..10 {
            for b in 0..a {
                let (x, y) = (shape(a), shape(b));
                let diff = x.iter().zip(&y).filter(|(p, q)| p != q).count();
                assert!(diff >= 14, "{a} {b} {diff}");
            }
        }
    }
}
