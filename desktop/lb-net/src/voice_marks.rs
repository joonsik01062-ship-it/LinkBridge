//! 말로 조작의 번호표와 '무엇 옆'·'무슨 색'으로 찾기. 누르는 것은 모두 [`Ctx::press_item`]의 막기를 거친다.
//! 하나로 정해지지 않으면 짐작하지 않고 그것들에만 번호를 붙여 묻는다.
use super::*;
use base64::Engine as _;

/// 한 번에 붙이는 번호의 수.
pub(super) const MAX_MARKS: usize = 200;
/// 번호표가 사라진 뒤에도 말하던 번호를 받아 주는 시간까지.
const MARK_TTL_MS: u64 = 60_000;
/// 이보다 작은 것에는 번호를 붙이지 않는다(화면 읽기 프로그램만 보는 1픽셀 링크 등).
const TINY: i32 = 6;
/// 이만큼은 움직여도 같은 자리로 본다.
const STILL: i32 = 3;

/// 띄운 번호표.
pub(super) struct Marks {
    at: u64,
    win: Win,
    list: Vec<Item>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Side {
    Left,
    Right,
    Up,
    Down,
    /// 왼쪽이나 오른쪽.
    Next,
}

impl Side {
    pub(super) fn named(s: &str) -> Option<Side> {
        Some(match s {
            "left" => Side::Left,
            "right" => Side::Right,
            "up" => Side::Up,
            "down" => Side::Down,
            "next" => Side::Next,
            _ => return None,
        })
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Color {
    Red,
    Orange,
    Yellow,
    Green,
    Blue,
    Purple,
    Pink,
}

impl Color {
    pub(super) fn named(s: &str) -> Option<Color> {
        Some(match s {
            "red" => Color::Red,
            "orange" => Color::Orange,
            "yellow" => Color::Yellow,
            "green" => Color::Green,
            "blue" => Color::Blue,
            "purple" => Color::Purple,
            "pink" => Color::Pink,
            _ => return None,
        })
    }

    fn korean(self) -> &'static str {
        match self {
            Color::Red => "빨간색",
            Color::Orange => "주황색",
            Color::Yellow => "노란색",
            Color::Green => "초록색",
            Color::Blue => "파란색",
            Color::Purple => "보라색",
            Color::Pink => "분홍색",
        }
    }

    /// 이 색으로 부를 수 있는 점인가. 경계의 색(청록·다홍 등)은 양쪽 모두로 친다: 못 찾은 척하지 않고 묻게 된다.
    fn has(self, h: f32, s: f32, v: f32) -> bool {
        let within = |a: f32, b: f32| a <= h && h < b;
        // 연한 빨강은 분홍, 어두운 주황은 갈색이다.
        let pale = s < 0.5 && v > 0.8;
        let red = |lo: f32| h < 16.0 || h >= lo;
        match self {
            Color::Red => !pale && red(342.0),
            Color::Orange => within(12.0, 45.0) && v > 0.6,
            Color::Yellow => within(41.0, 70.0),
            Color::Green => within(66.0, 180.0),
            Color::Blue => within(168.0, 258.0),
            Color::Purple => within(250.0, 312.0),
            // 어두운 자홍은 보라색으로 부른다.
            Color::Pink => {
                (within(292.0, 348.0) && (h >= 320.0 || v > 0.6)) || (pale && red(342.0))
            }
        }
    }
}

/// 색(0~360)·진하기·밝기.
fn hsv(p: [u8; 3]) -> (f32, f32, f32) {
    let [r, g, b] = p.map(|c| f32::from(c) / 255.0);
    let (max, min) = (r.max(g).max(b), r.min(g).min(b));
    let d = max - min;
    let h = if d == 0.0 {
        0.0
    } else if max == r {
        60.0 * ((g - b) / d).rem_euclid(6.0)
    } else if max == g {
        60.0 * ((b - r) / d + 2.0)
    } else {
        60.0 * ((r - g) / d + 4.0)
    };
    (h, if max > 0.0 { d / max } else { 0.0 }, max)
}

/// 얼마나 그 색인가.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
pub(super) enum Tint {
    No,
    /// 글자나 작은 그림만.
    Thin,
    /// 바탕까지.
    Full,
}

/// 그 자리의 점들(빨강·초록·파랑)이 그 색인가. 흰색·검정·회색은 세지 않고, 나머지의 대부분이 그 색일 때만.
pub(super) fn tint(px: &[[u8; 3]], c: Color) -> Tint {
    let vivid: Vec<_> = px
        .iter()
        .map(|p| hsv(*p))
        .filter(|(_, s, v)| *s >= 0.2 && *v >= 0.25)
        .collect();
    let hit = vivid.iter().filter(|(h, s, v)| c.has(*h, *s, *v)).count();
    if vivid.is_empty() || hit * 10 < vivid.len() * 7 || hit * 100 < px.len() * 4 {
        Tint::No
    } else if hit * 100 >= px.len() * 35 {
        Tint::Full
    } else {
        Tint::Thin
    }
}

/// 두 네모의 자리와 크기가 거의 같은가.
fn at_same(a: R, b: R) -> bool {
    let near = |x: i32, y: i32| x.abs_diff(y) <= STILL as u32;
    near(a.0, b.0) && near(a.1, b.1) && near(a.2, b.2) && near(a.3, b.3)
}

/// 겹친 넓이가 둘을 합친 넓이의 6할이 넘나(링크와 그 안의 그림처럼 사실상 하나).
fn as_one(a: R, b: R) -> bool {
    let area = |r: R| i64::from((r.2 - r.0).max(0)) * i64::from((r.3 - r.1).max(0));
    let both = area((a.0.max(b.0), a.1.max(b.1), a.2.min(b.2), a.3.min(b.3)));
    both * 10 > (area(a) + area(b) - both) * 6
}

/// 번호를 붙일 것만 남긴다: 보이고 누를 수 있는 것. 겹쳐 하나로 보이는 것은 이름 있는 쪽 하나만.
pub(super) fn markable(items: Vec<Item>) -> Vec<Item> {
    let mut out: Vec<Item> = Vec::new();
    for it in items {
        let (w, h) = (it.rect.2 - it.rect.0, it.rect.3 - it.rect.1);
        if !it.visible || !it.enabled || w < TINY || h < TINY {
            continue;
        }
        let n = words::norm(&it.name);
        let twin = out.iter().position(|o| {
            as_one(o.rect, it.rect)
                || (!n.is_empty() && overlaps(o.rect, it.rect) && words::norm(&o.name) == n)
        });
        match twin {
            None => out.push(it),
            Some(i) if words::norm(&out[i].name).is_empty() && !n.is_empty() => out[i] = it,
            Some(_) => {}
        }
    }
    out
}

/// 기준에서 그쪽으로 나란히 가장 가까운 것들. 거의 같은 거리에 둘이 있으면 둘 다 준다.
fn side(all: &[Item], base: usize, to: Side) -> Vec<usize> {
    let a = all[base].rect;
    // 가로로 볼 때는 (왼쪽, 오른쪽, 위, 아래), 세로로 볼 때는 바꿔 놓는다.
    let turn = |r: R| match to {
        Side::Up | Side::Down => (r.1, r.3, r.0, r.2),
        _ => (r.0, r.2, r.1, r.3),
    };
    let (lo, hi, t, b) = turn(a);
    let reach = ((a.3 - a.1) * 8).max(120);
    let mut hit: Vec<(i32, usize)> = Vec::new();
    for (i, it) in all.iter().enumerate() {
        let r = turn(it.rect);
        // 나란한가: 겹친 길이가 짧은 쪽의 절반이 넘는다.
        let line = b.min(r.3) - t.max(r.2);
        if i == base || line * 2 <= (b - t).min(r.3 - r.2) {
            continue;
        }
        let gap = match to {
            Side::Left | Side::Up => lo - r.1,
            _ => r.0 - hi,
        };
        if (-STILL..=reach).contains(&gap) {
            hit.push((gap, i));
        }
    }
    let Some(min) = hit.iter().map(|h| h.0).min() else {
        return Vec::new();
    };
    hit.retain(|h| h.0 <= min + 8);
    hit.into_iter().map(|h| h.1).collect()
}

/// `bases`(기준으로 볼 수 있는 것들) 옆의 것들. 겹치지 않게, 화면 차례로.
pub(super) fn near(all: &[Item], bases: &[usize], to: Side) -> Vec<usize> {
    let mut out: Vec<usize> = bases
        .iter()
        .flat_map(|b| match to {
            Side::Next => [side(all, *b, Side::Left), side(all, *b, Side::Right)].concat(),
            _ => side(all, *b, to),
        })
        .collect();
    out.sort_unstable();
    out.dedup();
    out
}

/// 색으로 고른다. 글자만 그 색인 링크는 다른 것이 하나도 없을 때만 친다("파란색 버튼"은 파란 글자가 아니다).
pub(super) fn colored(all: &[Item], tints: &[Tint]) -> Vec<usize> {
    let pick = |f: &dyn Fn(&Item, Tint) -> bool| -> Vec<usize> {
        let one = |(i, (it, t)): (usize, (&Item, &Tint))| f(it, *t).then_some(i);
        all.iter().zip(tints).enumerate().filter_map(one).collect()
    };
    let text = |i: &Item| i.role == Role::Link && !words::norm(&i.name).is_empty();
    let main = pick(&|i, t| t == Tint::Full || (t == Tint::Thin && !text(i)));
    if main.is_empty() {
        pick(&|_, t| t == Tint::Thin)
    } else {
        main
    }
}

/// 폰의 AI에게 보일 그림 단추: 이름이 없거나, 작고 네모반듯한 것. 많으면 이름 없는 것부터.
pub(super) fn icons(all: Vec<Item>) -> Vec<Item> {
    let mut out: Vec<Item> = all
        .into_iter()
        .filter(|i| {
            let (w, h) = (i.rect.2 - i.rect.0, i.rect.3 - i.rect.1);
            let (long, short) = (w.max(h), w.min(h));
            if words::norm(&i.name).is_empty() {
                long <= 160
            } else {
                long <= 96 && long <= short * 2
            }
        })
        .collect();
    if out.len() > MAX_ICONS {
        out.sort_by_key(|i| !words::norm(&i.name).is_empty());
        out.truncate(MAX_ICONS);
    }
    out
}

/// 정사각형 그림들(`cell`×`cell` RGB)을 한 줄에 `cols`칸씩 모은 JPEG.
pub(super) fn sheet(crops: &[Vec<u8>], cell: usize, cols: usize) -> Option<Vec<u8>> {
    let rows = crops.len().div_ceil(cols);
    let (w, h) = (cols * cell, rows * cell);
    let mut px = vec![255u8; w * h * 3];
    for (i, c) in crops.iter().enumerate() {
        if c.len() != cell * cell * 3 {
            return None;
        }
        for y in 0..cell {
            let at = ((i / cols * cell + y) * w + i % cols * cell) * 3;
            px[at..at + cell * 3].copy_from_slice(&c[y * cell * 3..(y + 1) * cell * 3]);
        }
    }
    // 한 프레임(64KB)에 들어가게, 크면 화질을 낮춘다.
    [90, 70, 45].iter().find_map(|q| {
        let mut out = Vec::new();
        jpeg_encoder::Encoder::new(&mut out, *q)
            .encode(&px, w as u16, h as u16, jpeg_encoder::ColorType::Rgb)
            .ok()?;
        (out.len() <= MAX_SHEET).then_some(out)
    })
}

/// 이 단계가 화면을 바꾸지 않아 번호표를 그대로 두어도 되나.
pub(super) fn leaves_marks(op: &Op) -> bool {
    matches!(
        op,
        Op::Mark(_)
            | Op::Marks(_)
            | Op::Vol(..)
            | Op::Bright(..)
            | Op::Media(_)
            | Op::Battery
            | Op::Time
            | Op::Wifi
            | Op::Window
            | Op::Ask(_)
            | Op::Timer(..)
            | Op::TimerCancel
            | Op::Screenshot
    )
}

const NO_ICON: &str = "이 창에서 그림 단추를 찾지 못했어요.";
/// 폰의 `VoiceLook.MAX_ICONS`와 같다.
const MAX_ICONS: usize = 25;
const COLS: usize = 5;
const CELL: usize = 64;
const MAX_SHEET: usize = 40 * 1024;
const GONE: &str = "먼저 '번호 보여 줘'라고 말해 주세요.";
const NOTHING: &str = "이 창에서 누를 수 있는 것을 찾지 못했어요.";
const CHANGED: &str =
    "화면이 바뀌어서 누르지 않았어요. 번호를 새로 붙였으니 다시 보고 말해 주세요.";
const NOT_SHOWN: &str = "번호를 화면에 띄우지 못했어요.";
pub(super) const NAMELESS: &str =
    "이름이 없는 버튼이라 여기서는 무엇인지 확인하지 못해 누르지 않았어요. 노트북에서 직접 해 주세요.";

impl Ctx<'_> {
    /// 앞 창에서 번호를 붙일 수 있는 것들. 페이지가 뜨는 중이면 두 번 읽어 같을 때까지 기다린다.
    fn seen(&self, w: &Win) -> Result<Vec<Item>, Stop> {
        let os = self.os;
        let look = |v: &[Item]| -> Vec<(String, R)> {
            v.iter().map(|i| (i.name.clone(), i.rect)).collect()
        };
        let mut old: Vec<Item> = Vec::new();
        let still = self.until(self.patience(), || {
            let (all, page) = os.mark_items(w.id);
            let now = markable(all);
            let ready = page.unwrap_or(!os.is_browser(&w.exe));
            let same = ready && !now.is_empty() && look(&now) == look(&old);
            old = now;
            same.then_some(())
        })?;
        let _ = still; // 계속 움직이는 화면이면 마지막에 본 것을 쓴다(누르기 전에 다시 확인한다)
        Ok(old)
    }

    /// 이것들에 1번부터 번호를 붙여 띄운다.
    fn label(&mut self, w: &Win, mut list: Vec<Item>) -> Result<usize, Stop> {
        list.truncate(MAX_MARKS);
        self.on(w)?;
        self.os
            .keep_marks(&list.iter().map(|i| i.key).collect::<Vec<_>>());
        let rects: Vec<R> = list.iter().map(|i| i.rect).collect();
        if !self.os.show_marks(w.id, &rects) {
            *self.marks = None;
            return fail(NOT_SHOWN);
        }
        if self.cancelled() {
            self.os.hide_marks(); // 띄우는 사이에 취소됐다
            return Err(Stop::Cancelled);
        }
        let n = list.len();
        *self.marks = Some(Marks {
            at: self.os.now_ms(),
            win: w.clone(),
            list,
        });
        Ok(n)
    }

    pub(super) fn marks(&mut self, show: bool) -> Done {
        if !show {
            *self.marks = None;
            return ok(if self.os.hide_marks() {
                "번호를 지웠어요."
            } else {
                "화면에 띄운 번호가 없어요."
            });
        }
        let w = self.hands()?;
        let all = self.seen(&w)?;
        if all.is_empty() {
            return fail(NOTHING);
        }
        let many = all.len() > MAX_MARKS;
        let n = self.label(&w, all)?;
        Ok(if many {
            format!("누를 것이 많아서 {n}개까지만 번호를 붙였어요. 누를 번호를 말해 주세요.")
        } else {
            format!("{n}개에 번호를 붙였어요. 누를 번호를 말해 주세요.")
        })
    }

    pub(super) fn mark(&mut self, n: usize) -> Done {
        let now = self.os.now_ms();
        let Some(m) = self
            .marks
            .take()
            .filter(|m| now.saturating_sub(m.at) <= MARK_TTL_MS)
        else {
            return fail(GONE);
        };
        let Some(want) = n.checked_sub(1).and_then(|i| m.list.get(i)).cloned() else {
            let msg = format!("번호는 1번부터 {}번까지예요.", m.list.len());
            *self.marks = Some(m);
            return Err(Stop::Fail(msg, Vec::new()));
        };
        let w = self.hands()?;
        if !same(&w, &m.win) {
            self.os.hide_marks();
            return fail("앞 창이 바뀌어서 누르지 않았어요. 번호를 다시 보여 달라고 말해 주세요.");
        }
        // 누르기 바로 앞에서 다시 읽어, 그 자리에 정말 그것이 있을 때만 누른다.
        let os = self.os;
        let all = os.mark_items(w.id).0;
        let there = |i: &&Item| {
            i.visible
                && i.enabled
                && i.role == want.role
                && i.name == want.name
                && at_same(i.rect, want.rect)
        };
        // 이름이 없거나 같은 이름이 여럿이면(줄마다 있는 '더보기' 등) 정말 같은 것인지까지 본다:
        // 꼭 한 줄만큼 넘어간 화면에서는 자리와 이름이 같은 다른 것이 와 있을 수 있다.
        let mut hit: Vec<&Item> = all.iter().filter(there).collect();
        let twins = all.iter().filter(|i| i.name == want.name).count();
        if twins > 1 || words::norm(&want.name).is_empty() {
            hit.retain(|i| os.same_mark(want.key, i.key));
        }
        if let [one] = hit[..] {
            os.hide_marks();
            return self.press_item(&w, one.key, &one.name);
        }
        os.hide_marks();
        let again = self.seen(&w)?;
        if again.is_empty() {
            return fail("화면이 바뀌어서 누르지 않았어요. 다시 말해 주세요.");
        }
        self.label(&w, again)?;
        fail(CHANGED)
    }

    /// 찾은 것이 하나면 누르고, 여럿이거나 되돌리기 어려운 이름이면 그것들에만 번호를 붙여 묻는다.
    fn settle(&mut self, w: &Win, hit: Vec<Item>, none: &str) -> Done {
        match &hit[..] {
            [] => fail(none),
            [one] if !words::weighty(&one.name) => {
                // 읽은 뒤에 화면이 바뀌었을 수 있어 번호를 누를 때와 같이 다시 확인하고 누른다.
                self.os.keep_marks(&[one.key]);
                *self.marks = Some(Marks {
                    at: self.os.now_ms(),
                    win: w.clone(),
                    list: hit.clone(),
                });
                self.mark(1)
            }
            _ => {
                let one = hit.len() == 1;
                let list = hit
                    .iter()
                    .zip(1..)
                    .map(|(i, n)| {
                        let name = if i.name.trim().is_empty() {
                            "이름 없는 버튼".to_string()
                        } else {
                            i.name.clone()
                        };
                        (name, Target::Mark(n))
                    })
                    .collect();
                let n = self.label(w, hit)?;
                let msg = if one {
                    "되돌리기 어려운 버튼일 수 있어서 누르지 않았어요. 맞으면 1번이라고 말해 주세요."
                        .to_string()
                } else {
                    format!("{n}개가 있어서 번호를 붙였어요. 몇 번인지 말해 주세요.")
                };
                self.ask(Some(w.id), list, &msg)
            }
        }
    }

    pub(super) fn click_near(&mut self, to: Side, name: &str) -> Done {
        let w = self.hands()?;
        let all = self.seen(&w)?;
        let names: Vec<&str> = all.iter().map(|i| i.name.as_str()).collect();
        let bases = match words::pick_button(name, &names) {
            Pick::One(i) => vec![i],
            Pick::Many(m) => m,
            Pick::None => return fail("그 글자의 버튼이나 링크를 찾지 못했어요."),
        };
        let hit = near(&all, &bases, to)
            .into_iter()
            .map(|i| all[i].clone())
            .collect();
        self.settle(&w, hit, "그 옆에는 누를 것이 없어요.")
    }

    pub(super) fn click_color(&mut self, c: Color) -> Done {
        let w = self.hands()?;
        let all = self.seen(&w)?;
        self.on(&w)?;
        self.os.hide_marks();
        let rects: Vec<R> = all.iter().map(|i| i.rect).collect();
        let Some(px) = self.os.sample(&rects) else {
            return fail("화면의 색을 읽지 못했어요.");
        };
        let tints: Vec<Tint> = px.iter().map(|p| tint(p, c)).collect();
        let hit = colored(&all, &tints)
            .into_iter()
            .map(|i| all[i].clone())
            .collect();
        let none = format!("{} 버튼을 찾지 못했어요.", c.korean());
        self.settle(&w, hit, &none)
    }

    /// 그림 단추들에 번호를 붙이고, 그 단추 그림만 한 장에 모아 폰에 보낼 것을 만든다.
    pub(super) fn look(&mut self) -> Done {
        let w = self.hands()?;
        let all = self.seen(&w)?;
        let area = all.iter().fold(None::<R>, |a, i| {
            let r = i.rect;
            Some(a.map_or(r, |a| {
                (a.0.min(r.0), a.1.min(r.1), a.2.max(r.2), a.3.max(r.3))
            }))
        });
        let list = icons(all);
        let Some(area) = area.filter(|_| !list.is_empty()) else {
            return fail(NO_ICON);
        };
        self.on(&w)?;
        // 번호표가 그림에 찍히지 않게 먼저 지운다.
        self.os.hide_marks();
        let rects: Vec<R> = list.iter().map(|i| i.rect).collect();
        let Some(jpg) = self
            .os
            .crops(&rects, CELL)
            .and_then(|c| sheet(&c, CELL, COLS))
        else {
            return fail("화면의 그림을 읽지 못했어요.");
        };
        // 창의 누를 것들이 펼쳐진 넓이 안에서의 자리(0~100).
        let part = |v: i32, lo: i32, hi: i32| {
            (i64::from(v - lo) * 100 / i64::from((hi - lo).max(1))).clamp(0, 100)
        };
        let at: Vec<[i64; 2]> = rects
            .iter()
            .map(|r| {
                [
                    part((r.0 + r.2) / 2, area.0, area.2),
                    part((r.1 + r.3) / 2, area.1, area.3),
                ]
            })
            .collect();
        let heavy: Vec<usize> = (1..)
            .zip(&list)
            .filter(|(_, i)| words::weighty(&i.name))
            .map(|(n, _)| n)
            .collect();
        self.label(&w, list)?;
        self.pic = Some(serde_json::json!({
            "at": at, "w": heavy, "cols": COLS, "cell": CELL,
            "jpg": base64::engine::general_purpose::STANDARD.encode(jpg),
        }));
        ok("그림 단추에 번호를 붙였어요.")
    }

    /// 이름 없는 것은 이름으로 막을 수 없으니, 지우거나 실행하는 단추가 있을 만한 곳에서는 누르지 않는다.
    pub(super) fn may_nameless(&self, w: &Win, key: u64, dialog: bool) -> Result<(), Stop> {
        let web = self.os.is_browser(&w.exe);
        let inner = || {
            let a = self.os.address(w.id).unwrap_or_default().to_lowercase();
            inner_page(&a) || !self.os.in_page(key)
        };
        if dialog
            || is_runner(&w.exe)
            || is_shell(&w.exe, &self.os.class(w.id))
            || self.in_settings(w.id, &w.exe)
            || (web && inner())
        {
            return fail(NAMELESS);
        }
        Ok(())
    }
}
