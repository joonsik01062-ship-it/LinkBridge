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

/// 노트북이 60장을 고르게 만들 힘이 있는지 보고 박자를 정한다. 힘이 모자란데 60장을 하려 들면 어떤 장은 되고 어떤 장은 빠져
/// 영상이 툭툭 끊긴다: 그럴 때는 **고른 30장**이 더 부드럽다.
#[derive(Debug, Default)]
pub struct SteadyPace {
    convert_us: u64,
    encode_us: u64,
    slow: bool,
    /// 지금까지 본 압축 횟수(처음 몇 장은 세지 않는다).
    seen: u32,
}

/// 처음 이만큼은 인코더·메모리가 데워지는 중이라 느린 것이 정상이다: 판단에 넣지 않는다.
const STEADY_WARMUP: u32 = 10;

impl SteadyPace {
    fn mix(avg: u64, x: u64) -> u64 {
        if avg == 0 {
            x
        } else {
            (avg * 15 + x) / 16
        }
    }

    /// 한 장을 바꾸는 데(`convert_us`)와 압축하는 데(`encode_us`) 걸린 시간. 두 일은 나란히 돌아 각각 한 박자(16.7ms) 안이면 된다.
    pub fn observe(&mut self, convert_us: u64, encode_us: u64) {
        if self.seen < STEADY_WARMUP {
            self.seen += u32::from(encode_us > 0);
            return;
        }
        self.convert_us = Self::mix(self.convert_us, convert_us);
        self.encode_us = Self::mix(self.encode_us, encode_us);
        // 바꾸기 앞에 화면을 읽어 오는 시간(몇 ms)이 더 있어 기준을 낮게 잡는다. 오르내림이 잦지 않게 되돌리는 기준은 더 낮다.
        if self.convert_us > 10_000 || self.encode_us > 14_500 {
            self.slow = true;
        } else if self.convert_us < 8_000 && self.encode_us < 12_500 {
            self.slow = false;
        }
    }

    pub fn cap(&self, fps: u32) -> u32 {
        if self.slow {
            fps.min(30)
        } else {
            fps
        }
    }
}

/// 다음 장을 언제 읽을지 정한다(시각은 모두 같은 기준의 마이크로초).
///
/// 화면이 바뀔 때까지 기다리는 방식(`event`)은 그사이 쌓인 새 장이 있으면 **곧바로** 내준다. 그래서 박자마다 방법이 다르다:
/// - 30장 이하: 고정된 눈금(한 박자씩)에 맞춘다. 한 박자보다 짧게 쉬면 16ms·50ms 간격이 섞여 영상이 툭툭 끊긴다.
/// - 30장 초과: 한 박자의 3/4만 쉬고 나머지는 화면이 정하게 둔다(꼭 한 박자를 쉬면 조금씩 늦어지다 한 장을 건너뛴다).
///   120·144Hz 화면에서는 이것만으로 80장까지 올라가므로 평균 장수도 따로 묶는다.
#[derive(Debug, Default)]
pub struct FramePacer {
    /// 다음에 읽을 때.
    next: u64,
    /// 평균 장수를 묶는 눈금: 이보다 먼저는 읽지 않는다.
    due: u64,
    /// 눈금을 화면이 바뀌는 순간에 맞춘 마지막 때.
    anchored: Option<u64>,
}

/// 이보다 오래 기다려 받은 장은 '방금 생긴 장'이다(읽어 오는 몇 ms와 헷갈리지 않게 넉넉히).
const FRESH_WAIT_US: u64 = 8_000;
/// 화면이 바뀌는 순간에서 이만큼 뒤에 읽는다. 딱 그 순간에 읽으면 잠에서 조금 늦고 빠른 것만으로 앞 장·뒤 장이 번갈아 잡힌다.
const GRID_MARGIN_US: u64 = 4_000;
const ANCHOR_EVERY_US: u64 = 2_000_000;

impl FramePacer {
    /// `cap_us`에 읽기 시작해 `got_us`에 받은 장 다음의 읽을 때.
    pub fn after(&mut self, cap_us: u64, got_us: u64, fps: u32, event: bool) -> u64 {
        let period = 1_000_000u64.div_ceil(u64::from(fps.max(1)));
        // 화면 주사율은 딱 60이 아니라 60.05 같기도 하다: 눈금을 아주 조금 짧게 잡아 그런 화면에서 장을 빠뜨리지 않는다.
        self.due = (self.due + period * 996 / 1000).max(cap_us);
        self.next = match (event, fps) {
            (false, _) => cap_us + period,
            // 5장(쉬는 박자)은 영상이 아니라 고를 필요가 없고, 짧게 쉬어야 다시 움직일 때 빨리 따라간다.
            (true, 6..=30) => {
                let grid = self.next + period;
                let fresh = got_us.saturating_sub(cap_us) >= FRESH_WAIT_US;
                let rested = self
                    .anchored
                    .is_none_or(|t| got_us.saturating_sub(t) >= ANCHOR_EVERY_US);
                if fresh && rested {
                    self.anchored = Some(got_us);
                    got_us + period + GRID_MARGIN_US
                } else if cap_us >= grid {
                    cap_us + period // 한 박자 넘게 늦었으면 눈금을 새로 잡는다(몰아서 읽지 않게)
                } else {
                    grid
                }
            }
            _ => (cap_us + period * 3 / 4).max(self.due),
        };
        self.next
    }
}

/// 두 화면이 똑같은가를 빨리 가린다: 영상은 대개 같은 자리가 계속 바뀌므로 지난번에 달랐던 줄부터 본다.
#[derive(Debug, Default)]
pub struct FrameDiff {
    row: usize,
}

impl FrameDiff {
    /// `row_bytes`는 한 줄의 바이트 수.
    pub fn same(&mut self, a: &[u8], b: &[u8], row_bytes: usize) -> bool {
        if a.len() != b.len() {
            return false;
        }
        let n = row_bytes.max(1);
        let hint = self.row * n..(self.row * n + n).min(a.len());
        if hint.start < hint.end && a[hint.clone()] != b[hint] {
            return false;
        }
        match a.chunks(n).zip(b.chunks(n)).position(|(x, y)| x != y) {
            Some(row) => {
                self.row = row;
                false
            }
            None => true,
        }
    }
}

/// H.264 비트레이트를 길에 맞춘다: 보내기 문이 자꾸 막히면 한 장의 크기를 줄여 장이 빠지지 않게 하고, 한동안 잘 나가면 되돌린다.
#[derive(Debug)]
pub struct RateAdapt {
    start: u32,
    cur: u32,
    /// 한 장의 시간(마이크로초): 이보다 오래 막히면 '막힘'으로 센다.
    frame_us: u64,
    /// 최근 막힘을 세기 시작한 때와 그 뒤의 막힘 수.
    window: u64,
    blocks: u32,
    last_cut: Option<u64>,
    clean_since: u64,
}

/// 아무리 막혀도 이보다 낮추지 않는다(글자가 뭉개진다).
const RATE_FLOOR: u32 = 4_000_000;
/// 1초 안에 이만큼 막혀야 낮춘다(한 번 튄 것은 봐준다).
const RATE_BLOCKS: u32 = 3;
const RATE_CLEAN_MS: u64 = 3_000;

impl RateAdapt {
    pub fn new(start: u32, fps: u32) -> Self {
        RateAdapt {
            start,
            cur: start,
            frame_us: 1_000_000 / u64::from(fps.max(1)),
            window: 0,
            blocks: 0,
            last_cut: None,
            clean_since: 0,
        }
    }

    pub fn current(&self) -> u32 {
        self.cur
    }

    /// 한 장을 압축하기 전에 `blocked_us` 동안 막혀 있었다. 비트레이트를 바꿔야 하면 새 값.
    pub fn observe(&mut self, now_ms: u64, blocked_us: u64) -> Option<u32> {
        let old = self.cur;
        if blocked_us > self.frame_us {
            if self.blocks == 0 || now_ms.saturating_sub(self.window) > 1_000 {
                self.window = now_ms;
                self.blocks = 0;
            }
            self.blocks += 1;
            // 어쩌다 한 번 막힌 것은 회복을 미루지 않는다(와이파이는 몇 초마다 한 번쯤 튄다: 그때마다 미루면 영영 낮은 화질에 머문다).
            if self.blocks >= 2 {
                self.clean_since = now_ms;
            }
            let rested = self
                .last_cut
                .is_none_or(|t| now_ms.saturating_sub(t) >= 1_000);
            if self.blocks >= RATE_BLOCKS && rested {
                self.cur = (self.cur / 4 * 3).max(RATE_FLOOR.min(self.start));
                self.last_cut = Some(now_ms);
                self.blocks = 0;
            }
        } else if self.cur < self.start && now_ms.saturating_sub(self.clean_since) >= RATE_CLEAN_MS
        {
            self.cur = (self.cur + self.cur / 10).min(self.start);
            self.clean_since = now_ms;
        }
        (self.cur != old).then_some(self.cur)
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

    #[test]
    fn bitrate_comes_back_even_when_wifi_blips_once_every_two_seconds() {
        let mut r = RateAdapt::new(16_000_000, 60);
        let mut now = 0;
        for _ in 0..20 {
            for _ in 0..4 {
                r.observe(now, 40_000);
                now += 50;
            }
            now += 1_000;
        }
        assert_eq!(r.current(), 4_000_000);
        for i in 0..90 * 60u64 {
            now += 17;
            r.observe(now, if i % 120 == 0 { 40_000 } else { 0 });
        }
        assert_eq!(r.current(), 16_000_000);
    }

    #[test]
    fn steady_pace_falls_to_an_even_30_only_when_the_laptop_cannot_keep_up() {
        let mut p = SteadyPace::default();
        for _ in 0..10 {
            p.observe(30_000, 60_000); // 처음 몇 장은 느린 것이 정상
        }
        assert_eq!(p.cap(60), 60);
        for _ in 0..50 {
            p.observe(4_000, 7_000);
        }
        assert_eq!(p.cap(60), 60);
        p.observe(4_000, 40_000); // 한 장만 튄 것은 봐준다
        assert_eq!(p.cap(60), 60);
        for _ in 0..50 {
            p.observe(4_000, 20_000);
        }
        assert_eq!((p.cap(60), p.cap(20)), (30, 20));
        for _ in 0..80 {
            p.observe(4_000, 13_500);
        }
        assert_eq!(p.cap(60), 30, "어중간하면 그대로 둔다");
        for _ in 0..80 {
            p.observe(4_000, 7_000);
        }
        assert_eq!(p.cap(60), 60);
        for _ in 0..80 {
            p.observe(10_500, 7_000);
        }
        assert_eq!(p.cap(60), 30, "바꾸기만 느려도 30장");
    }

    /// 화면 복제를 흉내 낸다: `k`번째 장은 `at(k)`(마이크로초)에 생기고, 읽을 때 쌓인 장이 있으면 그중 가장 새 장을 곧바로,
    /// 없으면 다음 장을 기다려 받는다(읽어 오는 데 2ms). 받은 장의 번호들을 돌려준다. 멎어 있던 화면에서 `phase`에 영상이 시작된다(60초).
    fn simulate(fps: u32, work_us: u64, phase: u64, at: impl Fn(u64) -> u64) -> Vec<u64> {
        let at = |k: u64| phase + at(k);
        let mut p = FramePacer::default();
        let mut got: Vec<u64> = Vec::new();
        let (mut free, mut next, mut rnd) = (0u64, 0u64, 7u32);
        let mut newest = 0u64; // 지금까지 생긴 가장 새 장
        while free < 60_000_000 {
            rnd = rnd.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
            // 잠에서 0.3~1.3ms 늦게 깬다.
            let cap = if free >= next {
                free
            } else {
                next + 300 + u64::from(rnd >> 22)
            };
            while at(newest + 1) <= cap {
                newest += 1;
            }
            let k = match got.last() {
                Some(&l) if newest <= l => l + 1,
                _ => newest,
            };
            got.push(k);
            let end = cap.max(at(k)) + 2_000;
            free = end + work_us;
            next = p.after(cap, end, fps, true);
        }
        got
    }

    fn steps(got: &[u64]) -> Vec<u64> {
        // 처음 몇 장은 자리를 잡는 중이라 뺀다.
        got.windows(2).skip(20).map(|w| w[1] - w[0]).collect()
    }

    #[test]
    fn event_pacing_is_even_at_30_and_misses_nothing_at_60() {
        let hz60 = |k: u64| k * 1_000_000 / 60;
        for work in [1_000, 6_000, 11_000] {
            for phase in (20_000..90_000).step_by(3_100) {
                let s = steps(&simulate(30, work, phase, hz60));
                assert!(s.iter().all(|&d| d == 2), "30장 {work} {phase}: {s:?}");
                let s = steps(&simulate(60, work, phase, hz60));
                assert!(s.iter().all(|&d| d == 1), "60장 {work} {phase}: {s:?}");
            }
        }
        // 딱 60이 아닌 화면에서도 60장이면 빠지지 않는다.
        for v in [16_683u64, 16_640] {
            let s = steps(&simulate(60, 6_000, 30_000, |k| k * v));
            assert!(s.iter().all(|&d| d == 1), "{v}: {s:?}");
        }
        // 24·30장 영상이 60Hz 화면에 맞춰 나타날 때 하나도 놓치지 않는다.
        for video in [24u64, 30] {
            let at = |k: u64| (k * 60).div_ceil(video) * 1_000_000 / 60;
            let s = steps(&simulate(60, 11_000, 30_000, at));
            assert!(s.iter().all(|&d| d == 1), "영상 {video}: {s:?}");
        }
    }

    #[test]
    fn fast_screens_do_not_push_the_rate_over_60() {
        for hz in [120u64, 144] {
            let n = simulate(60, 4_000, 30_000, |k| k * 1_000_000 / hz).len() as f64 / 60.0;
            assert!((55.0..=61.0).contains(&n), "{hz}Hz: {n}");
        }
    }

    #[test]
    fn pacer_starts_a_new_grid_after_a_stall_and_keeps_the_plain_gap_without_events() {
        let mut p = FramePacer::default();
        let mut after = |cap, fps, event| p.after(cap, cap + 2_000, fps, event);
        assert_eq!(after(1_000_000, 30, true), 1_033_334);
        assert_eq!(
            after(1_035_000, 30, true),
            1_066_668,
            "조금 늦어도 눈금 그대로"
        );
        assert_eq!(
            after(1_200_000, 30, true),
            1_233_334,
            "오래 멈췄으면 새 눈금"
        );
        assert_eq!(after(2_000_000, 20, false), 2_050_000);
        assert_eq!(after(3_000_000, 5, true), 3_150_000);
        // 오래 기다려 받은 장(방금 생긴 장)에는 눈금을 맞추되, 자주 옮기지는 않는다.
        assert_eq!(p.after(4_000_000, 4_050_000, 30, true), 4_087_334);
        assert_eq!(p.after(4_087_334, 4_100_000, 30, true), 4_120_668);
    }

    #[test]
    fn frame_diff_finds_changes_anywhere_and_remembers_the_row() {
        let a = vec![1u8; 40];
        let mut d = FrameDiff::default();
        assert!(d.same(&a, &a.clone(), 8));
        for i in [0, 19, 39, 5] {
            let mut b = a.clone();
            b[i] = 2;
            assert!(!d.same(&a, &b, 8), "{i}");
            assert_eq!(d.row, i / 8);
            assert!(d.same(&a, &a.clone(), 8));
        }
        assert!(!d.same(&a, &a[..32], 8));
        d.row = 4;
        assert!(d.same(&a[..8], &a[..8], 8), "화면이 작아져도 안전");
    }

    #[test]
    fn bitrate_drops_when_the_gate_keeps_blocking_and_comes_back_slowly() {
        let mut r = RateAdapt::new(16_000_000, 60);
        assert_eq!(r.observe(0, 5_000), None);
        // 가끔 한 번씩 막힌 것은 봐준다.
        for t in [1_000, 2_500, 4_000] {
            assert_eq!(r.observe(t, 40_000), None);
        }
        assert_eq!(r.observe(6_000, 40_000), None);
        assert_eq!(r.observe(6_050, 40_000), None);
        assert_eq!(r.observe(6_100, 40_000), Some(12_000_000));
        // 계속 막혀도 1초에 한 번만 낮춘다.
        let cuts = (1..=20)
            .filter(|i| r.observe(6_100 + i * 45, 40_000).is_some())
            .count();
        assert_eq!(cuts, 0);
        assert_eq!(r.observe(7_100, 40_000), Some(9_000_000));
        let mut t = 7_100;
        while t < 20_000 {
            t += 50;
            r.observe(t, 40_000);
        }
        assert_eq!(r.cur, 4_000_000, "바닥");
        // 3초 동안 깨끗할 때마다 10%씩, 처음 값까지만.
        assert_eq!(r.observe(t + 2_900, 0), None);
        assert_eq!(r.observe(t + 3_000, 0), Some(4_400_000));
        assert_eq!(r.observe(t + 3_050, 0), None);
        for i in 0..100 {
            r.observe(t + 6_000 + i * 3_000, 0);
        }
        assert_eq!(r.cur, 16_000_000);
        // 처음부터 바닥이면 바꿀 것이 없다.
        let mut low = RateAdapt::new(4_000_000, 30);
        assert!((0..50).all(|i| low.observe(i * 50, 90_000).is_none()));
    }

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
