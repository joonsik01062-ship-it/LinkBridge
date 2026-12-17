//! 화면 지연 줄이기의 순수 로직(최적화팀, 규격 2.40, features `screen_cursor`): 커서 따로 보내기, 장별 시간 기록, 시계 맞춤, 움직임에 따른 해상도 조절.
//! OS·네트워크 없이 시험한다. 폰(Kotlin `lbcore/ScreenPerf.kt`)과 같은 규칙이다.
use serde_json::{json, Value};
use std::sync::OnceLock;
use std::time::Instant;

pub const FEATURE: &str = "screen_cursor";
/// 커서 메시지를 보내는 최소 간격(초당 120회).
pub const CURSOR_MIN_INTERVAL_US: u64 = 8_333;
/// 위치가 같아도 이 간격마다 한 번은 다시 알린다(놓친 메시지·늦게 붙은 폰 보정; 한 번 어긋나도 이 안에 복구된다).
pub const CURSOR_REFRESH_US: u64 = 250_000;

/// 이 프로세스가 시작된 뒤의 마이크로초(단조 시계). 폰이 시계 맞춤(NTP 방식)으로 이 시계와의 차이를 구한다.
pub fn now_us() -> u64 {
    static ORIGIN: OnceLock<Instant> = OnceLock::new();
    ORIGIN.get_or_init(Instant::now).elapsed().as_micros() as u64
}

// ───────────────────────── 커서 ─────────────────────────

/// 커서 모양 번호(규격 2.40).
pub mod shape {
    pub const ARROW: u8 = 0;
    pub const IBEAM: u8 = 1;
    pub const HAND: u8 = 2;
    pub const WAIT: u8 = 3;
    pub const CROSS: u8 = 4;
    pub const SIZE_NS: u8 = 5;
    pub const SIZE_WE: u8 = 6;
    pub const SIZE_NWSE: u8 = 7;
    pub const SIZE_NESW: u8 = 8;
    pub const MOVE: u8 = 9;
    pub const NO: u8 = 10;
    pub const APPSTARTING: u8 = 11;
    pub const UNKNOWN: u8 = 255;
}

/// 커서 한 번의 상태. 위치는 캡처 중인 모니터 안에서 0~65535로 정규화한 값이다.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CursorSample {
    pub x: u16,
    pub y: u16,
    pub shape: u8,
    pub visible: bool,
}

/// 화면 좌표(`cx`,`cy`)를 모니터(왼쪽·위·너비·높이) 안의 0~65535로 바꾼다. 밖이면 가장자리로 자른다. 모니터 크기가 0이면 `None`.
pub fn normalize_cursor(cx: i32, cy: i32, mon: (i32, i32, i32, i32)) -> Option<(u16, u16)> {
    let (l, t, w, h) = mon;
    if w <= 0 || h <= 0 {
        return None;
    }
    let f = |v: i32, o: i32, len: i32| -> u16 {
        let rel = (v as i64 - o as i64).clamp(0, len as i64 - 1);
        let denom = (len as i64 - 1).max(1);
        (rel * 65_535 / denom) as u16
    };
    Some((f(cx, l, w), f(cy, t, h)))
}

/// 커서 메시지를 보낼 때를 정한다: 120Hz 상한, 바뀐 것만, 1초마다는 다시. 늦춘 변화는 다음 박자에 최신 값으로 보낸다.
#[derive(Debug, Default)]
pub struct CursorThrottle {
    last: Option<CursorSample>,
    last_at_us: u64,
    seq: u32,
}

impl CursorThrottle {
    pub fn new() -> Self {
        Self::default()
    }

    /// 지금 보낼 것이면 (번호, 값)을 돌려준다. `now_us`는 [`now_us`]와 같은 시계.
    pub fn poll(&mut self, cur: CursorSample, now_us: u64) -> Option<(u32, CursorSample)> {
        let elapsed = now_us.saturating_sub(self.last_at_us);
        let changed = self.last != Some(cur);
        let due = match self.last {
            None => true,
            Some(_) if changed => elapsed >= CURSOR_MIN_INTERVAL_US,
            Some(_) => elapsed >= CURSOR_REFRESH_US,
        };
        if !due {
            return None;
        }
        self.last = Some(cur);
        self.last_at_us = now_us;
        self.seq = self.seq.wrapping_add(1);
        Some((self.seq, cur))
    }
}

impl CursorThrottle {
    /// 방금 낸 표본이 실제로는 나가지 못했다(보내기 실패): 보낸 적 없는 것으로 되돌려 다음 박자에 같은 위치라도 다시 낸다.
    /// 번호는 그대로 이어 간다(폰이 '늦게 온 옛 메시지'로 버리지 않게).
    pub fn unsent(&mut self) {
        self.last = None;
    }

    /// 커서가 안 바뀌었어도 새 번호로 한 번 보낸다(조작 확인용). 120Hz 상한은 지킨다(너무 이르면 `None`: 다음 박자에 다시 시도).
    pub fn force(&mut self, cur: CursorSample, now_us: u64) -> Option<(u32, CursorSample)> {
        if self.last.is_some() && now_us.saturating_sub(self.last_at_us) < CURSOR_MIN_INTERVAL_US {
            return None;
        }
        self.last = Some(cur);
        self.last_at_us = now_us;
        self.seq = self.seq.wrapping_add(1);
        Some((self.seq, cur))
    }
}

/// SCREEN_CURSOR 본문(규격 2.40).
pub fn cursor_json(session_id: &str, n: u32, s: &CursorSample, t_us: u64) -> Value {
    json!({"session_id": session_id, "n": n, "x": s.x, "y": s.y, "sh": s.shape, "v": u8::from(s.visible), "t": t_us})
}

// ───────────────────────── 시계 맞춤 ─────────────────────────

/// 노트북 시계와 폰 시계의 차이(NTP 방식). 표본 `(c0, s1, s2, c3)` = (폰이 보낸 때, 노트북이 받은 때, 노트북이 답한 때, 폰이 받은 때), 모두 마이크로초.
/// `offset = ((s1-c0) + (s2-c3)) / 2`(노트북 시계 - 폰 시계). 왕복이 가장 짧은 표본이 가장 정확하므로 최근 8개 중 그것을 쓴다.
#[derive(Debug, Default)]
pub struct ClockSync {
    samples: Vec<(i64, i64)>, // (rtt_us, offset_us)
}

impl ClockSync {
    pub fn new() -> Self {
        Self::default()
    }

    /// 표본 하나를 넣는다. 시간이 거꾸로 간 표본(음수 왕복)은 버린다.
    pub fn add(&mut self, c0: i64, s1: i64, s2: i64, c3: i64) -> bool {
        let rtt = (c3 - c0) - (s2 - s1);
        if rtt < 0 || s2 < s1 {
            return false;
        }
        let off = ((s1 - c0) + (s2 - c3)) / 2;
        self.samples.push((rtt, off));
        if self.samples.len() > 8 {
            self.samples.remove(0);
        }
        true
    }

    pub fn ready(&self) -> bool {
        !self.samples.is_empty()
    }

    /// 가장 믿을 만한 표본의 (차이, 왕복) 마이크로초.
    pub fn best(&self) -> Option<(i64, i64)> {
        self.samples
            .iter()
            .min_by_key(|(rtt, _)| *rtt)
            .map(|(rtt, off)| (*off, *rtt))
    }
}

// ───────────────────────── 장별 시간 ─────────────────────────

/// 영상 한 장의 단계별 시간(밀리초).
#[derive(Debug, Clone, Copy, Default, PartialEq)]
pub struct StageMs {
    pub capture: f64,
    pub encode: f64,
    pub transfer: f64,
    pub decode: f64,
    pub draw: f64,
}

impl StageMs {
    pub fn total(&self) -> f64 {
        self.capture + self.encode + self.transfer + self.decode + self.draw
    }
}

/// 단계별 이동 평균과 최근 N장의 합계 분포(p50·p95)를 모은다.
#[derive(Debug)]
pub struct LatencyStats {
    avg: StageMs,
    n: u64,
    totals: Vec<f64>,
    cap: usize,
}

impl LatencyStats {
    pub fn new(window: usize) -> Self {
        LatencyStats {
            avg: StageMs::default(),
            n: 0,
            totals: Vec::new(),
            cap: window.max(1),
        }
    }

    pub fn add(&mut self, s: StageMs) {
        // 지수 이동 평균(처음에는 값 그대로, 그다음부터 1/8씩 섞는다).
        let a = if self.n == 0 { 1.0 } else { 0.125 };
        let mix = |old: f64, new: f64| old + (new - old) * a;
        self.avg = StageMs {
            capture: mix(self.avg.capture, s.capture),
            encode: mix(self.avg.encode, s.encode),
            transfer: mix(self.avg.transfer, s.transfer),
            decode: mix(self.avg.decode, s.decode),
            draw: mix(self.avg.draw, s.draw),
        };
        self.n += 1;
        self.totals.push(s.total());
        if self.totals.len() > self.cap {
            self.totals.remove(0);
        }
    }

    pub fn avg(&self) -> StageMs {
        self.avg
    }

    pub fn count(&self) -> u64 {
        self.n
    }

    /// 최근 합계의 `p`(0~1) 분위수. 없으면 `None`.
    pub fn percentile(&self, p: f64) -> Option<f64> {
        if self.totals.is_empty() {
            return None;
        }
        let mut v = self.totals.clone();
        v.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
        let idx = ((v.len() - 1) as f64 * p.clamp(0.0, 1.0)).round() as usize;
        Some(v[idx])
    }
}

// ───────────────────────── 움직임에 따른 해상도 ─────────────────────────

/// 한 장의 크기 목표(바이트)에 맞춰 해상도(100·75·50 %)를 정한다: 계속 움직이는 화면이 목표보다 크면 낮추고(움직일 때는 낮은 해상도로 빠르게),
/// 움직임이 멎으면 100 %로 되돌리며 [`MotionScale::take_sharpen`]으로 선명한 한 장을 다시 보내라고 알린다.
#[derive(Debug)]
pub struct MotionScale {
    pct: u32,
    moving_run: u32,
    still_run: u32,
    sharpen_due: bool,
}

/// 움직임이 멎었다고 보는 연속 "변화 없음" 횟수.
const STILL_FRAMES: u32 = 3;

impl Default for MotionScale {
    fn default() -> Self {
        Self::new()
    }
}

impl MotionScale {
    pub fn new() -> Self {
        MotionScale {
            pct: 100,
            moving_run: 0,
            still_run: 0,
            sharpen_due: false,
        }
    }

    pub fn pct(&self) -> u32 {
        self.pct
    }

    /// 해상도(%)를 밖에서 맞춘다(선명한 한 장을 보낸 뒤 100으로 되돌릴 때). 연속 횟수는 다시 센다.
    pub fn set_pct(&mut self, pct: u32) {
        if pct != self.pct {
            self.pct = pct.clamp(50, 100);
            self.moving_run = 0;
            self.still_run = 0;
        }
    }

    /// 한 장을 처리했다. `changed`: 직전 장과 달랐는가, `bytes`: 압축 크기(변화 없음이면 0), `target`: 목표 크기.
    pub fn observe(&mut self, changed: bool, bytes: usize, target: usize) {
        if changed {
            self.still_run = 0;
            self.moving_run = self.moving_run.saturating_add(1);
            if self.moving_run >= 3 {
                if bytes > target + target / 2 && self.pct > 50 {
                    self.pct = if self.pct > 75 { 75 } else { 50 };
                    self.moving_run = 0;
                } else if bytes < target / 3 && self.pct < 100 {
                    self.pct = if self.pct < 75 { 75 } else { 100 };
                    self.moving_run = 0;
                }
            }
        } else {
            self.moving_run = 0;
            self.still_run = self.still_run.saturating_add(1);
            if self.still_run == STILL_FRAMES && self.pct < 100 {
                self.pct = 100;
                self.sharpen_due = true;
            }
        }
    }

    /// 멎은 뒤 선명한 한 장을 보내야 하는가(한 번만 true).
    pub fn take_sharpen(&mut self) -> bool {
        std::mem::take(&mut self.sharpen_due)
    }
}

/// 박자(fps) 정하기: 최근 변화가 있었으면 최대 fps(60 한도), 한동안 변화가 없으면 5fps로 쉰다.
pub fn pace_fps(max_fps: u32, ms_since_change: u64) -> u32 {
    let hi = max_fps.clamp(1, 60);
    if ms_since_change > 700 {
        hi.min(5)
    } else {
        hi
    }
}

/// 폭 `w`·높이 `h`를 `pct`%로 줄인 짝수 크기.
pub fn scaled_size(w: u32, h: u32, pct: u32) -> (u32, u32) {
    let f = |v: u32| (((v as u64 * pct.clamp(10, 100) as u64) / 100) as u32).max(2) & !1;
    (f(w), f(h))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cs(x: u16, y: u16) -> CursorSample {
        CursorSample {
            x,
            y,
            shape: 0,
            visible: true,
        }
    }

    #[test]
    fn normalize_maps_corners_and_clamps() {
        let mon = (100, 50, 1920, 1080);
        assert_eq!(normalize_cursor(100, 50, mon), Some((0, 0)));
        assert_eq!(
            normalize_cursor(100 + 1919, 50 + 1079, mon),
            Some((65535, 65535))
        );
        assert_eq!(normalize_cursor(-500, 9999, mon), Some((0, 65535)));
        let (x, _) = normalize_cursor(100 + 960, 50, mon).unwrap();
        assert!((x as i32 - 32_785).abs() < 40);
        assert_eq!(normalize_cursor(0, 0, (0, 0, 0, 100)), None);
        assert_eq!(normalize_cursor(0, 0, (0, 0, 1, 1)), Some((0, 0)));
    }

    #[test]
    fn throttle_limits_to_120hz_and_sends_latest() {
        let mut t = CursorThrottle::new();
        assert_eq!(t.poll(cs(1, 1), 0).map(|(n, _)| n), Some(1));
        // 4ms 뒤의 변화는 늦춘다
        assert!(t.poll(cs(2, 2), 4_000).is_none());
        // 박자가 되면 최신 값으로 보낸다
        let (n, s) = t.poll(cs(3, 3), 8_400).unwrap();
        assert_eq!((n, s.x), (2, 3));
        // 변화가 없으면 하트비트 간격(250ms) 전에는 안 보낸다
        assert!(t.poll(cs(3, 3), 100_000).is_none());
        assert!(t.poll(cs(3, 3), 8_400 + CURSOR_REFRESH_US + 1).is_some());
    }

    /// 폰(Kotlin ScreenPerfTest.parsesExactlyWhatTheHostEmits)이 먹는 줄과 필드 이름·단위(0..65535)·값이 같아야 한다.
    #[test]
    fn cursor_json_matches_the_line_the_phone_parser_is_tested_with() {
        let (x, y) = normalize_cursor(1919, 0, (0, 0, 1920, 1080)).unwrap();
        assert_eq!((x, y), (65_535, 0));
        let s = CursorSample {
            x,
            y,
            shape: shape::HAND,
            visible: true,
        };
        let mut v = cursor_json("0b6c1f0e-8a3b-4a52-9d0e-3c1f5a7d2b11", 7, &s, 123_456);
        v["ia"] = json!(3);
        let expect: Value = serde_json::from_str(
            r#"{"session_id":"0b6c1f0e-8a3b-4a52-9d0e-3c1f5a7d2b11","n":7,"x":65535,"y":0,"sh":2,"v":1,"t":123456,"ia":3}"#,
        )
        .unwrap();
        assert_eq!(v, expect);
    }

    /// 보내기가 실패했다고 알리면(`unsent`) 같은 위치라도 곧바로 다시 내고, 번호는 이어진다.
    #[test]
    fn unsent_makes_the_same_position_go_out_again_with_a_higher_number() {
        let mut t = CursorThrottle::new();
        let (n1, _) = t.poll(cs(9, 9), 0).unwrap();
        assert!(t.poll(cs(9, 9), 20_000).is_none());
        t.unsent();
        let (n2, _) = t.poll(cs(9, 9), 20_000).unwrap();
        assert!(n2 > n1);
    }

    #[test]
    fn force_sends_unchanged_cursor_with_new_number_but_obeys_120hz() {
        let mut t = CursorThrottle::new();
        let c = cs(5, 5);
        let (n1, _) = t.poll(c, 1_000_000).unwrap();
        assert!(t.poll(c, 1_001_000).is_none());
        assert!(t.force(c, 1_001_000).is_none(), "너무 이르다");
        let (n2, _) = t.force(c, 1_000_000 + CURSOR_MIN_INTERVAL_US).unwrap();
        assert_eq!(n2, n1 + 1);
        // 방금 보냈으니 일반 갱신은 다시 기다린다.
        assert!(t.poll(c, 1_000_000 + CURSOR_MIN_INTERVAL_US + 10).is_none());
    }

    #[test]
    fn throttle_shape_change_counts_as_change() {
        let mut t = CursorThrottle::new();
        t.poll(cs(5, 5), 0);
        let mut s = cs(5, 5);
        s.shape = shape::IBEAM;
        assert!(t.poll(s, 9_000).is_some());
    }

    #[test]
    fn cursor_json_has_fields() {
        let j = cursor_json("sid", 7, &cs(10, 20), 123);
        assert_eq!(j["n"], 7);
        assert_eq!(j["x"], 10);
        assert_eq!(j["v"], 1);
        assert_eq!(j["t"], 123);
    }

    #[test]
    fn clock_sync_symmetric_path_gives_exact_offset() {
        // 노트북 시계가 폰보다 1_000_000us 앞서고, 길은 한쪽 5ms씩, 노트북 처리 100us.
        let off = 1_000_000;
        let c0 = 10_000;
        let s1 = c0 + 5_000 + off;
        let s2 = s1 + 100;
        let c3 = c0 + 5_000 + 100 + 5_000;
        let mut cs = ClockSync::new();
        assert!(cs.add(c0, s1, s2, c3));
        let (o, rtt) = cs.best().unwrap();
        assert_eq!(o, off);
        assert_eq!(rtt, 10_000);
    }

    #[test]
    fn clock_sync_prefers_min_rtt_and_rejects_negative() {
        let mut cs = ClockSync::new();
        assert!(!cs.add(100, 50, 40, 200)); // s2 < s1
        assert!(!cs.add(100, 0, 0, 90)); // 음수 왕복
                                         // 한쪽 길이 느려 어긋난 표본(rtt 큼) vs 깨끗한 표본(rtt 작음)
        assert!(cs.add(0, 30_000 + 500, 30_000 + 500, 40_000));
        assert!(cs.add(0, 500 + 1_000, 500 + 1_000, 2_000));
        let (o, rtt) = cs.best().unwrap();
        assert_eq!(rtt, 2_000);
        assert_eq!(o, 500);
    }

    #[test]
    fn clock_sync_keeps_last_eight() {
        let mut cs = ClockSync::new();
        for i in 0..20i64 {
            cs.add(0, 100 * i, 100 * i, 10 + i);
        }
        assert!(cs.samples.len() <= 8);
        assert!(cs.ready());
    }

    #[test]
    fn stats_average_and_percentile() {
        let mut st = LatencyStats::new(100);
        assert!(st.percentile(0.5).is_none());
        for i in 1..=100 {
            st.add(StageMs {
                capture: 2.0,
                encode: 10.0,
                transfer: 5.0,
                decode: 3.0,
                draw: i as f64 % 2.0,
            });
        }
        assert_eq!(st.count(), 100);
        let a = st.avg();
        assert!((a.capture - 2.0).abs() < 1e-9 && (a.encode - 10.0).abs() < 1e-9);
        let p50 = st.percentile(0.5).unwrap();
        assert!((20.0..=21.0).contains(&p50));
        assert!(st.percentile(0.95).unwrap() >= p50);
        assert!((a.total() - 20.5).abs() < 1.0);
    }

    #[test]
    fn stats_window_drops_old() {
        let mut st = LatencyStats::new(3);
        for i in 0..10 {
            st.add(StageMs {
                capture: i as f64,
                ..Default::default()
            });
        }
        assert_eq!(st.percentile(0.0), Some(7.0));
        assert_eq!(st.percentile(1.0), Some(9.0));
    }

    #[test]
    fn motion_scale_drops_when_big_and_sharpens_when_still() {
        let mut m = MotionScale::new();
        for _ in 0..3 {
            m.observe(true, 200_000, 90_000);
        }
        assert_eq!(m.pct(), 75);
        for _ in 0..3 {
            m.observe(true, 200_000, 90_000);
        }
        assert_eq!(m.pct(), 50);
        // 더는 내려가지 않는다
        for _ in 0..6 {
            m.observe(true, 400_000, 90_000);
        }
        assert_eq!(m.pct(), 50);
        // 멎으면 100%로 돌아가고 선명한 한 장 요청은 한 번만
        m.observe(false, 0, 90_000);
        m.observe(false, 0, 90_000);
        assert!(!m.take_sharpen());
        m.observe(false, 0, 90_000);
        assert_eq!(m.pct(), 100);
        assert!(m.take_sharpen());
        assert!(!m.take_sharpen());
    }

    #[test]
    fn motion_scale_recovers_when_frames_get_small() {
        let mut m = MotionScale::new();
        for _ in 0..3 {
            m.observe(true, 200_000, 90_000);
        }
        assert_eq!(m.pct(), 75);
        for _ in 0..3 {
            m.observe(true, 10_000, 90_000);
        }
        assert_eq!(m.pct(), 100);
    }

    #[test]
    fn motion_scale_stays_100_for_small_frames() {
        let mut m = MotionScale::new();
        for _ in 0..30 {
            m.observe(true, 60_000, 90_000);
        }
        assert_eq!(m.pct(), 100);
        assert!(!m.take_sharpen());
    }

    #[test]
    fn pacing_and_sizes() {
        assert_eq!(pace_fps(60, 0), 60);
        assert_eq!(pace_fps(60, 800), 5);
        assert_eq!(pace_fps(3, 800), 3);
        assert_eq!(pace_fps(120, 0), 60);
        assert_eq!(scaled_size(1920, 1080, 75), (1440, 810));
        assert_eq!(scaled_size(1920, 1080, 50), (960, 540));
        assert_eq!(scaled_size(3, 3, 50), (2, 2));
    }
}
