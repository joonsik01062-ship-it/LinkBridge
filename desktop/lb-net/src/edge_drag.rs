//! 노트북 "가장자리로 밀어 넘기기" 판정(OS와 무관한 순수 상태 기계; 창·마우스 읽기는 플랫폼 코드가 [`Sample`]로 넣는다).
//!
//! 규칙: 마우스 왼쪽 버튼을 누른 채 **브라우저 창이 움직이는** 중(창 위치가 바뀜)이고, 마우스가 화면 왼쪽/오른쪽 끝
//! [`EDGE_PX`] 안에 닿아 있고, 창이 그 끝으로 [`Config::min_outside`](창 너비 비율) 이상 화면 밖으로 나가 있는 채로
//! **버튼을 떼면** 그 쪽으로 보낸다([`Event::Fire`]). 끝에 닿은 동안은 [`Event::Armed`]를 한 번 알린다(진동·표시용).
//!
//! 창 끌 때 "내용 표시"가 꺼져 있으면(윤곽선만 움직임) 창 위치가 끝까지 바뀌지 않는다. 그때는 **제목줄을 잡고** 120px 이상 끌어서
//! 끝에 닿은 채 놓으면 보낸다(창이 얼마나 나갔는지는 알 수 없으므로 비율 조건은 보지 않는다).
//!
//! 기하 한계: 창을 제목줄에서 잡고 끌면 마우스는 화면 안에 있으므로 밖으로 나가는 비율의 최대값은 `1 - (잡은 위치 비율)`이다.
//! 창 너비의 60~80%를 밖으로 내려면 창의 바깥쪽 20~40% 부분을 잡아야 한다. 그래서 기본값은 낮게(20%) 둔다.

pub const EDGE_PX: i32 = 56;
/// 끌기를 "시작했다"고 보고 놓는 띠를 미리 보여 주는 거리(px).
const SHOW_TRAVEL: i32 = 40;
/// 제목줄(탭 줄 포함)로 보는 창 위쪽 높이(px). 여기서 잡고 끌어야 "창 끌기"로 본다.
const TITLE_H: i32 = 56;
/// 끌기를 시작한 곳에서 마우스가 이만큼(px) 이상 움직여야 한다(끝에서 그냥 누르는 것과 구분).
const MIN_TRAVEL: i32 = 120;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Rect {
    pub left: i32,
    pub top: i32,
    pub right: i32,
    pub bottom: i32,
}

impl Rect {
    pub fn width(&self) -> i32 {
        self.right - self.left
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Side {
    Left,
    Right,
}

/// 한 번의 관측.
#[derive(Clone, Copy, Debug)]
pub struct Sample {
    pub button_down: bool,
    pub cursor_x: i32,
    pub cursor_y: i32,
    /// 앞에 있는 창이 브라우저(Chrome·Edge)인가와 그 창의 위치. 브라우저가 아니면 `None`.
    pub browser_window: Option<Rect>,
    /// 마우스가 있는 화면의 영역.
    pub screen: Rect,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Event {
    None,
    Armed(Side),
    Disarmed,
    Fire(Side),
}

#[derive(Clone, Copy, Debug)]
pub struct Config {
    /// 창 너비 중 화면 밖으로 나간 비율의 최소값(0.0~1.0).
    pub min_outside: f32,
    /// 끝에 닿는 쪽(`None`이면 양쪽). 기본은 오른쪽만(10차 결정: 기본 오른쪽 끝).
    pub only_side: Option<Side>,
}

impl Default for Config {
    fn default() -> Self {
        Config {
            min_outside: 0.2,
            only_side: Some(Side::Right),
        }
    }
}

#[derive(Default)]
pub struct Detector {
    cfg: Option<Config>,
    prev_window: Option<Rect>,
    moving: bool,
    armed: Option<Side>,
    /// 버튼을 누른 순간 제목줄을 잡았는가, 그때의 마우스 x.
    grabbed: bool,
    down_x: i32,
    /// 제목줄을 잡고 [`SHOW_TRAVEL`] 이상 움직였다(띠를 보여 줄 때).
    far: bool,
}

impl Detector {
    pub fn new(cfg: Config) -> Self {
        Detector {
            cfg: Some(cfg),
            ..Default::default()
        }
    }

    fn cfg(&self) -> Config {
        self.cfg.unwrap_or_default()
    }

    pub fn feed(&mut self, s: Sample) -> Event {
        let cfg = self.cfg();
        let Some(win) = s.browser_window.filter(|_| s.button_down) else {
            // 버튼을 뗐거나 브라우저가 아니다: 떼는 순간 끝에 닿아 있었으면 보낸다.
            let fire = if s.button_down { None } else { self.armed };
            let was_armed = self.armed.is_some();
            self.reset();
            return match fire {
                Some(side) => Event::Fire(side),
                None if was_armed => Event::Disarmed,
                None => Event::None,
            };
        };
        match self.prev_window {
            Some(p) if p != win => self.moving = true,
            None => {
                // 버튼을 누른 첫 관측: 제목줄을 잡았는지와 시작 위치를 기억한다.
                self.grabbed = s.cursor_y >= win.top - 8 && s.cursor_y <= win.top + TITLE_H;
                self.down_x = s.cursor_x;
            }
            _ => {}
        }
        self.prev_window = Some(win);
        if self.grabbed && (s.cursor_x - self.down_x).abs() >= SHOW_TRAVEL {
            self.far = true;
        }
        // 윤곽선 끌기: 창은 안 움직이지만 제목줄을 잡고 충분히 끌었다.
        // 창이 실제로 움직였는지와 상관없이(스냅·DPI 배율·윤곽선 끌기로 창 위치가 어긋나도) 제목줄을 잡고 충분히 끌었으면 된다.
        let outline = self.grabbed && (s.cursor_x - self.down_x).abs() >= MIN_TRAVEL;
        if !self.moving && !outline {
            return Event::None;
        }
        let w = win.width().max(1) as f32;
        let out_left = (s.screen.left - win.left).max(0) as f32 / w;
        let out_right = (win.right - s.screen.right).max(0) as f32 / w;
        let at_left = s.cursor_x <= s.screen.left + EDGE_PX;
        let at_right = s.cursor_x >= s.screen.right - 1 - EDGE_PX;
        let side = if at_right && (outline || out_right >= cfg.min_outside) {
            Some(Side::Right)
        } else if at_left && (outline || out_left >= cfg.min_outside) {
            Some(Side::Left)
        } else {
            None
        };
        let side = side.filter(|d| cfg.only_side.is_none_or(|o| o == *d));
        match (self.armed, side) {
            (None, Some(d)) => {
                self.armed = Some(d);
                Event::Armed(d)
            }
            (Some(_), None) => {
                self.armed = None;
                Event::Disarmed
            }
            (Some(a), Some(d)) if a != d => {
                self.armed = Some(d);
                Event::Armed(d)
            }
            _ => Event::None,
        }
    }

    fn reset(&mut self) {
        self.prev_window = None;
        self.moving = false;
        self.armed = None;
        self.grabbed = false;
        self.down_x = 0;
        self.far = false;
    }

    /// 브라우저 창(제목줄)을 끌고 있는 중인가 — 놓는 띠를 미리 보여 줄 때 쓴다.
    pub fn dragging(&self) -> bool {
        self.moving || self.far
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    const SCREEN: Rect = Rect {
        left: 0,
        top: 0,
        right: 1920,
        bottom: 1080,
    };
    fn win(l: i32) -> Option<Rect> {
        Some(Rect {
            left: l,
            top: 100,
            right: l + 1000,
            bottom: 900,
        })
    }
    fn s(down: bool, x: i32, w: Option<Rect>) -> Sample {
        sy(down, x, 130, w) // 130 = 제목줄(창 위가 100)
    }
    fn sy(down: bool, x: i32, y: i32, w: Option<Rect>) -> Sample {
        Sample {
            button_down: down,
            cursor_x: x,
            cursor_y: y,
            browser_window: w,
            screen: SCREEN,
        }
    }

    #[test]
    fn drag_to_right_edge_then_release_fires() {
        let mut d = Detector::new(Config::default());
        assert_eq!(d.feed(s(true, 500, win(100))), Event::None); // 첫 관측: 아직 안 움직임
        assert_eq!(d.feed(s(true, 900, win(500))), Event::None);
        assert_eq!(d.feed(s(true, 1919, win(1500))), Event::Armed(Side::Right)); // 밖으로 580/1000
        assert_eq!(d.feed(s(true, 1919, win(1500))), Event::None);
        assert_eq!(d.feed(s(false, 1919, win(1500))), Event::Fire(Side::Right));
        assert_eq!(d.feed(s(false, 1919, win(1500))), Event::None);
    }
    #[test]
    fn leaving_the_edge_cancels() {
        let mut d = Detector::new(Config::default());
        d.feed(s(true, 500, win(100)));
        d.feed(s(true, 900, win(500)));
        assert_eq!(d.feed(s(true, 1919, win(1500))), Event::Armed(Side::Right));
        assert_eq!(d.feed(s(true, 1500, win(1100))), Event::Disarmed);
        assert_eq!(d.feed(s(false, 1500, win(1100))), Event::None);
    }
    #[test]
    fn clicking_inside_a_still_window_never_arms() {
        let mut d = Detector::new(Config::default());
        for _ in 0..5 {
            assert_eq!(d.feed(sy(true, 1919, 500, win(1200))), Event::None); // 본문(제목줄 아님)
        }
        assert_eq!(d.feed(sy(false, 1919, 500, win(1200))), Event::None);
    }
    #[test]
    fn outline_drag_from_the_title_bar_to_the_edge_fires() {
        let mut d = Detector::new(Config::default());
        // 창 윤곽만 움직이는 설정: 창 위치(win)는 그대로
        assert_eq!(d.feed(s(true, 500, win(100))), Event::None);
        assert_eq!(d.feed(s(true, 1200, win(100))), Event::None);
        assert_eq!(d.feed(s(true, 1919, win(100))), Event::Armed(Side::Right));
        assert_eq!(d.feed(s(false, 1919, win(100))), Event::Fire(Side::Right));
    }
    #[test]
    fn pressing_at_the_edge_or_dragging_a_scrollbar_does_not_fire() {
        let mut d = Detector::new(Config::default());
        // 가장자리에서 그냥 누름(예: 오른쪽 위 닫기 단추)
        assert_eq!(d.feed(s(true, 1919, win(920))), Event::None);
        assert_eq!(d.feed(s(false, 1919, win(920))), Event::None);
        // 본문(스크롤바)에서 잡고 끌기
        assert_eq!(d.feed(sy(true, 1500, 500, win(920))), Event::None);
        assert_eq!(d.feed(sy(true, 1919, 700, win(920))), Event::None);
        assert_eq!(d.feed(sy(false, 1919, 700, win(920))), Event::None);
    }
    #[test]
    fn title_bar_drag_to_the_edge_arms_even_if_the_window_barely_moved() {
        // 스냅·DPI 배율 때문에 창 위치가 거의 안 변해도, 제목줄을 잡고 충분히 끌어 끝에 닿으면 보낸다.
        let mut d = Detector::new(Config {
            min_outside: 0.6,
            only_side: None,
        });
        d.feed(s(true, 500, win(100)));
        assert_eq!(d.feed(s(true, 1919, win(1200))), Event::Armed(Side::Right));
        assert_eq!(d.feed(s(false, 1919, win(1200))), Event::Fire(Side::Right));
    }
    #[test]
    fn a_short_press_at_the_edge_does_not_arm() {
        let mut d = Detector::new(Config::default());
        d.feed(s(true, 1900, win(900)));
        assert_eq!(d.feed(s(true, 1919, win(900))), Event::None); // 120px 이상 끌지 않았다
        assert_eq!(d.feed(s(false, 1919, win(900))), Event::None);
    }
    #[test]
    fn default_ignores_the_left_edge_but_both_sides_works() {
        let mut d = Detector::new(Config::default());
        d.feed(s(true, 500, win(100)));
        assert_eq!(d.feed(s(true, 0, win(-600))), Event::None);
        let mut d = Detector::new(Config {
            min_outside: 0.2,
            only_side: None,
        });
        d.feed(s(true, 500, win(100)));
        assert_eq!(d.feed(s(true, 0, win(-600))), Event::Armed(Side::Left));
        assert_eq!(d.feed(s(false, 0, win(-600))), Event::Fire(Side::Left));
    }
    #[test]
    fn a_non_browser_window_is_ignored() {
        let mut d = Detector::new(Config::default());
        assert_eq!(d.feed(s(true, 1919, None)), Event::None);
        assert_eq!(d.feed(s(false, 1919, None)), Event::None);
    }
}
