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
    /// 30장·60장 사이를 마지막으로 옮긴 때와, 30장에 머물 시간.
    turned: u64,
    hold: u64,
}

/// 처음 이만큼은 인코더·메모리가 데워지는 중이라 느린 것이 정상이다: 판단에 넣지 않는다.
const STEADY_WARMUP: u32 = 10;
/// 30장으로 내려가면 적어도 이만큼 머문다. 60장으로 올렸다가 이 안에 또 내려오면 머무는 시간을 두 배로(최대 8배).
const STEADY_HOLD_MS: u64 = 10_000;

impl SteadyPace {
    fn mix(avg: u64, x: u64) -> u64 {
        if avg == 0 {
            x
        } else {
            (avg * 15 + x) / 16
        }
    }

    /// 한 장을 바꾸는 데(`convert_us`)와 압축하는 데(`encode_us`) 걸린 시간. 두 일은 나란히 돌아 각각 한 박자(16.7ms) 안이면 된다.
    pub fn observe(&mut self, now_ms: u64, convert_us: u64, encode_us: u64) {
        if self.seen < STEADY_WARMUP {
            self.seen += u32::from(encode_us > 0);
            return;
        }
        self.convert_us = Self::mix(self.convert_us, convert_us);
        self.encode_us = Self::mix(self.encode_us, encode_us);
        let since = now_ms.saturating_sub(self.turned);
        // 바꾸기 앞에 화면을 읽어 오는 시간(몇 ms)이 더 있어 기준을 낮게 잡는다. 오르내림이 잦지 않게 되돌리는 기준은 더 낮다.
        if !self.slow && (self.convert_us > 10_000 || self.encode_us > 14_500) {
            self.hold = if self.hold > 0 && since < STEADY_HOLD_MS {
                (self.hold * 2).min(STEADY_HOLD_MS * 8)
            } else {
                STEADY_HOLD_MS
            };
            self.slow = true;
            self.turned = now_ms;
        } else if self.slow
            && since >= self.hold
            && self.convert_us < 8_000
            && self.encode_us < 12_500
        {
            self.slow = false;
            self.turned = now_ms;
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

/// H.264 한 장에 쓸 비트 수. 화질은 초당 비트가 아니라 **한 장의 비트**가 정하므로 이것을 기준으로 삼는다.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FrameBits {
    /// 60장/초일 때(1440p 400k, 1080p 311k).
    pub at60: u32,
    /// 30장/초일 때(1440p 533k, 1080p 415k): 장 사이의 변화가 커서 더 준다.
    pub at30: u32,
    /// 아무리 막혀도 이보다 낮추지 않는다(글자가 뭉개진다): 1440p 330k, 1080p 220k. 그래도 안 되면 장을 건너뛴다.
    pub floor: u32,
}

impl FrameBits {
    pub fn new(w: u32, h: u32) -> Self {
        const FHD: u64 = 1920 * 1080;
        const QHD: u64 = 2560 * 1440;
        let px = u64::from(w) * u64::from(h);
        // 1080p까지는 점 수에 비례, 1080p~1440p 사이는 1080p 값 아래로 내려가지 않게, 4K는 1440p의 4/3에서 멈춘다.
        let f = |fhd: u64, qhd: u64, min: u64| {
            (px * fhd / FHD)
                .min(fhd)
                .max(px * qhd / QHD)
                .clamp(min, qhd * 4 / 3) as u32
        };
        FrameBits {
            at60: f(311_040, 400_000, 133_334),
            at30: f(414_720, 533_334, 177_778),
            floor: f(220_000, 330_000, 100_000),
        }
    }

    /// 막힘이 없을 때 인코더에 알릴 초당 비트. 인코더는 늘 `fps`장/초인 줄 알므로 한 장의 비트에 `fps`를 곱한다.
    pub fn start_bps(&self, fps: u32) -> u32 {
        fps * if fps > 30 { self.at60 } else { self.at30 }
    }
}

/// 영상이 실제로 몇 장씩 나가는지 본다: 24·30장짜리 영상이면 60장 세션이어도 한 장에 30장짜리 비트를 준다.
#[derive(Debug, Default)]
pub struct FrameGaps {
    last_us: u64,
    avg_us: u64,
    sparse: bool,
}

impl FrameGaps {
    /// 한 장을 압축하려 한다. 30장/초 안팎으로 드문드문 나가고 있으면 `true`.
    pub fn observe(&mut self, now_us: u64) -> bool {
        let gap = now_us.saturating_sub(self.last_us);
        self.last_us = now_us;
        if gap > 100_000 {
            // 멎어 있던 화면이 다시 움직인다: 앞의 쉰 시간은 장 수와 상관없다. 처음부터 다시 잰다.
            self.avg_us = 16_667;
            self.sparse = false;
            return false;
        }
        self.avg_us = (self.avg_us * 7 + gap) / 8;
        if self.avg_us > 28_000 {
            self.sparse = true;
        } else if self.avg_us < 22_000 {
            self.sparse = false;
        }
        self.sparse
    }
}

/// 길이 막히면 **먼저 고른 30장**으로, 그래도 막히면 한 장의 비트를 바닥까지 줄인다. 더 막히면 보내기 문이 장을 건너뛴다.
/// 한동안 잘 나가면 거꾸로 되돌린다: 비트 먼저, 그다음 60장.
#[derive(Debug)]
pub struct RateAdapt {
    full: FrameBits,
    max_fps: u32,
    /// 30장/초일 때 한 장의 비트(막히면 `full.at30`보다 작다).
    bits: u32,
    slow: bool,
    /// 이어진 막힘을 모은 시간.
    debt_us: u64,
    /// 최근 막힘을 세기 시작한 때와 그 뒤의 막힘 수.
    window: u64,
    blocks: u32,
    last_cut: Option<u64>,
    last_raise: Option<u64>,
    clean_since: u64,
    /// 올렸다가 곧 다시 막히면 다음에는 이 배수만큼 더 기다린다(오르내림 방지).
    wait: u64,
}

/// 막힌 시간이 이만큼 모이면 '막힘' 하나. 아무리 길게 막혀도 한 번은 하나로 센다(와이파이가 어쩌다 한 번 튄 것).
const RATE_BLOCK_US: u64 = 50_000;
/// 이보다 짧은 기다림은 막힌 것이 아니다.
const RATE_WAIT_US: u64 = 2_000;
/// 1초 안에 막힘이 이만큼이어야 낮춘다.
const RATE_BLOCKS: u32 = 4;
const RATE_CLEAN_MS: u64 = 2_000;
const RATE_CLEAN_60_MS: u64 = 10_000;
/// 올린 뒤 이 안에 또 막히면 '너무 일찍 올렸다'로 본다.
const RATE_REGRET_MS: u64 = 5_000;
/// 60장으로 이만큼 잘 가면 기다림 배수를 처음으로 되돌린다.
const RATE_CALM_MS: u64 = 30_000;

impl RateAdapt {
    pub fn new(full: FrameBits, max_fps: u32) -> Self {
        RateAdapt {
            full,
            max_fps,
            bits: full.at30,
            slow: false,
            debt_us: 0,
            window: 0,
            blocks: 0,
            last_cut: None,
            last_raise: None,
            clean_since: 0,
            wait: 1,
        }
    }

    /// 길이 받아 주는 초당 장 수.
    pub fn fps(&self) -> u32 {
        if self.slow {
            self.max_fps.min(30)
        } else {
            self.max_fps
        }
    }

    /// 지금 한 장에 쓸 비트. `sparse`는 [`FrameGaps::observe`]의 답.
    pub fn bits(&self, sparse: bool) -> u32 {
        if sparse || self.fps() <= 30 {
            self.bits
        } else {
            self.full.at60
        }
    }

    /// 한 장을 압축하기 전에 `blocked_us` 동안 보내기 문에서 막혀 있었다. `queued`는 보낸 영상이 길에 밀려 있는가
    /// ([`crate::screen_ack::FlowLimiter::queued`]): 기다렸어도 밀린 것이 없으면 길이 먼 것뿐이라 줄여도 나아지지 않는다.
    pub fn observe(&mut self, now_ms: u64, blocked_us: u64, queued: bool) {
        // 시작 직후에는 폰이 데워지는 중이라 확인이 늦다: 길이 느린 것이 아니다.
        if !queued || blocked_us < RATE_WAIT_US || now_ms < crate::screen_quality::STARTUP_MS {
            self.debt_us = 0;
        } else {
            // 느린 길에서는 장마다 20~40ms씩 이어서 막힌다: 짧은 것도 이어지면 모아서 센다.
            self.debt_us += blocked_us.min(RATE_BLOCK_US);
        }
        if self.debt_us < RATE_BLOCK_US {
            return self.recover(now_ms);
        }
        self.debt_us = 0;
        if self.blocks == 0 || now_ms.saturating_sub(self.window) > 1_000 {
            self.window = now_ms;
            self.blocks = 0;
        }
        self.blocks += 1;
        // 어쩌다 한 번 막힌 것은 회복을 미루지 않는다(와이파이는 몇 초마다 한 번쯤 튄다: 그때마다 미루면 영영 낮은 화질에 머문다).
        if self.blocks >= 2 {
            self.clean_since = now_ms;
        }
        let since = |t: Option<u64>| t.map_or(u64::MAX, |t| now_ms.saturating_sub(t));
        if self.blocks < RATE_BLOCKS || since(self.last_cut) < 1_000 {
            return;
        }
        if since(self.last_raise) < RATE_REGRET_MS {
            self.wait = (self.wait * 2).min(8);
        }
        if self.fps() > 30 {
            self.slow = true;
        } else {
            self.bits = (self.bits / 4 * 3).max(self.full.floor);
        }
        self.last_cut = Some(now_ms);
        self.last_raise = None;
        self.blocks = 0;
    }

    fn recover(&mut self, now_ms: u64) {
        let clean = now_ms.saturating_sub(self.clean_since);
        let raised = self
            .last_raise
            .map_or(u64::MAX, |t| now_ms.saturating_sub(t));
        if self.bits < self.full.at30 {
            if clean.min(raised) >= RATE_CLEAN_MS * self.wait {
                self.bits = (self.bits + self.bits / 4).min(self.full.at30);
                self.last_raise = Some(now_ms);
            }
        } else if self.slow {
            if clean >= RATE_CLEAN_60_MS * self.wait && raised >= RATE_CLEAN_MS {
                self.slow = false;
                self.last_raise = Some(now_ms);
            }
        } else if clean.min(raised) >= RATE_CALM_MS {
            self.wait = 1;
        }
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
    fn steady_pace_falls_to_an_even_30_only_when_the_laptop_cannot_keep_up() {
        let mut p = SteadyPace::default();
        let mut now = 0;
        let mut run = |p: &mut SteadyPace, n: u32, convert, encode| {
            for _ in 0..n {
                now += 17;
                p.observe(now, convert, encode);
            }
        };
        run(&mut p, 10, 30_000, 60_000); // 처음 몇 장은 느린 것이 정상
        assert_eq!(p.cap(60), 60);
        run(&mut p, 50, 4_000, 7_000);
        assert_eq!(p.cap(60), 60);
        run(&mut p, 1, 4_000, 40_000); // 한 장만 튄 것은 봐준다
        assert_eq!(p.cap(60), 60);
        run(&mut p, 50, 4_000, 20_000);
        assert_eq!((p.cap(60), p.cap(20)), (30, 20));
        run(&mut p, 1_000, 4_000, 13_500);
        assert_eq!(p.cap(60), 30, "어중간하면 그대로 둔다");
        run(&mut p, 80, 4_000, 7_000);
        assert_eq!(p.cap(60), 60);
        run(&mut p, 30, 30_000, 7_000);
        assert_eq!(p.cap(60), 30, "바꾸기만 느려도 30장");
        // 60장으로 올리자마자 또 내려왔으니 이번에는 두 배(20초)를 머문다.
        run(&mut p, 1_100, 4_000, 7_000);
        assert_eq!(p.cap(60), 30);
        run(&mut p, 100, 4_000, 7_000);
        assert_eq!(p.cap(60), 60);
    }

    #[test]
    fn at_30_fps_a_frame_gets_at_least_the_bits_the_old_version_gave_it() {
        for (w, h) in [
            (640, 360),
            (1280, 720),
            (1920, 1080),
            (1920, 1200),
            (2560, 1440),
            (3840, 2160),
        ] {
            let b = FrameBits::new(w, h);
            // 60장으로 올리기 전(30장/초)의 한 장.
            let old = (w * h * 30 / 100 * 15).clamp(4_000_000, 16_000_000) / 30;
            assert!(b.at30 >= old, "{w}x{h}: {b:?} {old}");
            assert!(b.floor < b.at60 && b.at60 < b.at30, "{b:?}");
            // 실제로 나가는 양: 60장이면 한 장이 at60, 30장이면 at30.
            assert!(b.at60 * 60 <= 32_000_000 && b.at30 * 30 <= 21_400_000);
        }
        let q = FrameBits::new(2560, 1440);
        assert_eq!((q.at60, q.at30, q.floor), (400_000, 533_334, 330_000));
        let f = FrameBits::new(1920, 1080);
        assert_eq!((f.at60, f.at30, f.floor), (311_040, 414_720, 220_000));
        assert_eq!((q.start_bps(60), q.start_bps(30)), (24_000_000, 16_000_020));
    }

    #[test]
    fn a_30_fps_video_in_a_60_fps_session_is_noticed() {
        let mut g = FrameGaps::default();
        let mut now = 0;
        let mut run = |us: u64, n: u32| {
            let mut last = false;
            for _ in 0..n {
                now += us;
                last = g.observe(now);
            }
            last
        };
        assert!(!run(16_667, 60));
        assert!(run(33_333, 30));
        assert!(run(25_000, 100), "어중간하면 그대로 둔다");
        assert!(!run(16_667, 30));
        assert!(run(41_667, 30));
        // 멎었다가 60장으로 다시 움직이면 첫 장부터 60장짜리다.
        assert!(!run(1_000_000, 1));
        assert!((0..30).all(|_| !run(16_667, 1)));
    }

    #[test]
    fn a_laptop_that_needs_20ms_per_frame_settles_at_30_and_stays() {
        // 1440p에서 잰 값: 가운데 19.8ms, 느린 5% 24~27ms. 화면이 잠깐 쉬워져 빨라질 때도 있다.
        let mut p = SteadyPace::default();
        let (mut now, mut turns, mut rnd, mut last) = (0u64, 0, 7u32, 60);
        while now < 300_000 {
            rnd = rnd.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
            let easy = now % 20_000 < 1_000;
            let us = if easy { 9_000 } else { 13_500 } + u64::from(rnd >> 16) * 13_000 / 65_536;
            p.observe(now, 4_000, us);
            now += 1_000 / u64::from(p.cap(60));
            turns += u32::from(p.cap(60) != last);
            last = p.cap(60);
        }
        assert_eq!((turns, last), (1, 30));
    }

    /// 길 하나를 흉내 낸다: `mbps`로 흘러가고, 확인은 `rtt`(가장 짧은 값, 흔들림) µs 뒤에 온다. `stall_every`마다 150ms씩 아무것도 못 지나간다.
    struct Link {
        mbps: u64,
        rtt: (u64, u64),
        stall_every: u64,
        /// 이 장 수마다 한 장이 목표의 9배로 크다(장면 바뀜: 윈도우에서 잰 가장 큰 장).
        big_every: u32,
        /// 모든 장이 목표의 몇 %인가(인코더가 넘치게 쓰는 경우).
        over: u64,
        busy: u64,
        rnd: u32,
        acks: std::collections::VecDeque<(u64, u32)>,
        flow: crate::screen_ack::FlowLimiter,
        now: u64,
        seq: u32,
        /// (때 ms, 장/초 한도, 한 장의 비트)가 바뀐 기록.
        log: Vec<(u64, u32, u32)>,
        sent: Vec<u64>,
        /// (때, 그때 커서 소식을 보내면 길에 밀린 영상 뒤에서 기다릴 µs).
        cursor: Vec<(u64, u64)>,
    }

    impl Link {
        fn new(mbps: u64, stall_every: u64) -> Self {
            let mut flow = crate::screen_ack::FlowLimiter::new();
            flow.set_video(true);
            Link {
                mbps,
                rtt: (3_000, 15_000),
                stall_every,
                big_every: u32::MAX,
                over: 100,
                busy: 0,
                rnd: 7,
                acks: Default::default(),
                flow,
                now: 0,
                seq: 0,
                log: vec![],
                sent: vec![],
                cursor: vec![],
            }
        }

        fn clear(&self, t: u64) -> u64 {
            match self.stall_every {
                0 => t,
                e if t >= e && t % e < 150_000 => t - t % e + 150_000,
                _ => t,
            }
        }

        fn pass(&mut self, us: u64) {
            for _ in 0..us / 1_000 {
                self.now += 1_000;
                self.cursor
                    .push((self.now, self.busy.saturating_sub(self.now)));
            }
            self.now += us % 1_000;
        }

        /// `secs`초 동안 60장/초 화면을 실제 보내기 문과 같은 순서로 보낸다.
        fn run(&mut self, r: &mut RateAdapt, secs: u64) {
            let end = self.now + secs * 1_000_000;
            let mut next = self.now;
            while self.now < end {
                let from = self.now;
                loop {
                    while self.acks.front().is_some_and(|a| a.0 <= self.now) {
                        let (t, s) = self.acks.pop_front().unwrap();
                        self.flow.on_ack(s, t / 1_000);
                    }
                    if self.flow.can_send(self.now / 1_000) {
                        break;
                    }
                    self.pass(1_000);
                }
                let blocked = self.now.saturating_sub(from.max(next));
                self.pass(next.saturating_sub(self.now));
                next = self.now.max(next + 1_000_000 / u64::from(r.fps()));
                r.observe(self.now / 1_000, blocked, self.flow.queued());
                let st = (r.fps(), r.bits(false));
                if self.log.last().map(|l| (l.1, l.2)) != Some(st) {
                    self.log.push((self.now / 1_000, st.0, st.1));
                }
                self.pass(8_000); // 압축
                self.rnd = self.rnd.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
                let big = self.seq % self.big_every == self.big_every - 1;
                let bits = u64::from(st.1) * if big { 900 } else { self.over } / 100;
                let start = self.clear(self.now.max(self.busy));
                self.busy = self.clear(start + bits / self.mbps);
                let away = self.rtt.0 + u64::from(self.rnd >> 16) * self.rtt.1 / 65_536;
                let ack = self.clear(self.busy + away);
                let ack = ack.max(self.acks.back().map_or(0, |a| a.0));
                self.acks.push_back((ack, self.seq));
                self.flow
                    .on_sent_sized(self.seq, self.now / 1_000, bits as usize / 8);
                self.sent.push(self.now);
                self.seq += 1;
            }
        }

        fn fps_after(&self, from_s: u64) -> f64 {
            let n = self.sent.iter().filter(|t| **t >= from_s * 1_000_000);
            n.count() as f64 * 1e6 / (self.now - from_s * 1_000_000) as f64
        }

        /// `from_s`초 뒤 커서 소식이 밀린 시간(ms): (가운데, 느린 5%).
        fn cursor_ms(&self, from_s: u64) -> (u64, u64) {
            let late = self.cursor.iter().filter(|c| c.0 >= from_s * 1_000_000);
            let mut v: Vec<u64> = late.map(|c| c.1 / 1_000).collect();
            v.sort_unstable();
            (v[v.len() / 2], v[v.len() * 95 / 100])
        }

        /// 60장으로 있던 시간의 몫(%).
        fn at_60(&self) -> u64 {
            let end = (self.now / 1_000, 0, 0);
            let next = self.log.iter().skip(1).chain([&end]);
            let ms = self.log.iter().zip(next).filter(|(a, _)| a.1 == 60);
            ms.map(|(a, b)| b.0 - a.0).sum::<u64>() * 100 / end.0
        }
    }

    fn qhd() -> RateAdapt {
        RateAdapt::new(FrameBits::new(2560, 1440), 60)
    }

    #[test]
    fn healthy_wifi_with_a_stall_every_five_seconds_keeps_full_quality() {
        for mbps in [60, 100, 200] {
            let mut r = qhd();
            let mut l = Link::new(mbps, 5_000_000);
            l.run(&mut r, 120);
            assert_eq!(l.log, [(0, 60, 400_000)], "{mbps}Mbps");
            assert!(l.fps_after(0) > 57.0, "{mbps}: {}", l.fps_after(0));
        }
    }

    #[test]
    fn a_long_but_fast_road_is_not_taken_for_a_slow_one() {
        for (rtt, jitter) in [
            (40_000, 15_000),
            (57_000, 3_000),
            (60_000, 20_000),
            (80_000, 10_000),
        ] {
            let mut r = qhd();
            let mut l = Link::new(200, 0);
            l.rtt = (rtt, jitter);
            l.run(&mut r, 120);
            assert_eq!(l.log, [(0, 60, 400_000)], "{rtt} {jitter}");
            assert!(l.fps_after(5) > 55.0, "{rtt}: {}", l.fps_after(5));
        }
    }

    #[test]
    fn big_scene_cuts_overshoot_and_wild_jitter_do_not_leave_60_for_long() {
        // 1.5초마다 목표의 9배짜리 장, 와이파이 흔들림 최대 45ms, 5초마다 150ms 멈춤.
        for mbps in [60, 100] {
            let mut r = qhd();
            let mut l = Link::new(mbps, 5_000_000);
            l.big_every = 90;
            l.rtt = (3_000, 45_000);
            l.run(&mut r, 120);
            assert!(l.at_60() >= 95, "{mbps}: {}% {:?}", l.at_60(), l.log);
            assert!(l.cursor_ms(5).1 <= 60, "{:?}", l.cursor_ms(5));
        }
        // 인코더가 목표의 1.5배를 계속 써도(36Mbps) 길이 받아 주면 그대로 간다.
        let mut r = qhd();
        let mut l = Link::new(60, 0);
        l.over = 150;
        l.run(&mut r, 60);
        assert_eq!(l.log.len(), 1, "{:?}", l.log);
        // 길보다 많이 쓰면 줄인다.
        let mut l = Link::new(30, 0);
        l.over = 150;
        l.run(&mut r, 60);
        assert!(l.at_60() < 50, "{:?}", l.log);
        assert!(l.cursor_ms(10).1 <= 80, "{:?}", l.cursor_ms(10));
    }

    #[test]
    fn a_slow_road_does_not_pile_video_in_front_of_the_cursor() {
        // 바닥 화질의 한 장이 5Mbps에서 66ms, 10Mbps에서 33ms 걸린다: 그 한두 장보다 더 밀리면 안 된다.
        for (mbps, half, worst) in [(5, 35, 70), (10, 30, 60), (20, 20, 40)] {
            let mut r = qhd();
            let mut l = Link::new(mbps, 0);
            l.run(&mut r, 120);
            let (mid, slow) = l.cursor_ms(10);
            assert!(mid <= half && slow <= worst, "{mbps}: {mid} {slow}");
        }
    }

    #[test]
    fn a_road_that_suddenly_gets_longer_recovers() {
        let mut r = qhd();
        let mut l = Link::new(100, 0);
        l.run(&mut r, 20);
        l.rtt = (90_000, 5_000);
        l.run(&mut r, 90);
        assert_eq!((r.fps(), r.bits(false)), (60, 400_000), "{:?}", l.log);
        assert!(l.fps_after(90) > 45.0, "{}", l.fps_after(90));
    }

    #[test]
    fn a_slow_link_goes_to_30_first_and_then_cuts_bits_down_to_the_floor() {
        // 60장(24Mbps)은 못 가고 30장(16Mbps)은 가는 길: 화질은 그대로, 30장만.
        let mut r = qhd();
        let mut l = Link::new(20, 0);
        l.run(&mut r, 120);
        assert_eq!(l.log[1].1, 30);
        assert!(l.log.iter().all(|s| s.2 == 400_000 || s.2 == 533_334));
        // 60장을 다시 해 보는 것은 갈수록 드물게: 2분에 몇 번뿐이고 거의 내내 30장이다.
        assert!(l.log.len() <= 10, "{:?}", l.log);
        // 5Mbps: 30장 → 비트 줄이기 → 바닥. 바닥에서는 장을 건너뛴다.
        let mut r = qhd();
        let mut l = Link::new(5, 0);
        l.run(&mut r, 20);
        let steps: Vec<_> = l.log.iter().map(|s| (s.1, s.2)).collect();
        let want = [(60, 400_000), (30, 533_334), (30, 399_999), (30, 330_000)];
        assert_eq!(steps, want);
        assert!(
            (11.0..16.0).contains(&l.fps_after(10)),
            "{}",
            l.fps_after(10)
        );
    }

    #[test]
    fn a_link_that_gets_better_comes_back_to_full_quality_within_twenty_seconds() {
        let mut r = qhd();
        let mut l = Link::new(5, 5_000_000);
        l.run(&mut r, 20);
        assert_eq!((r.fps(), r.bits(false)), (30, 330_000));
        l.mbps = 100;
        let n = l.log.len();
        l.run(&mut r, 60);
        let steps: Vec<_> = l.log[n..].iter().map(|s| (s.1, s.2)).collect();
        let want = [(30, 412_500), (30, 515_625), (30, 533_334), (60, 400_000)];
        assert_eq!(steps, want, "{:?}", l.log);
        assert!(l.log.last().unwrap().0 < 40_000, "{:?}", l.log);
    }

    #[test]
    fn a_link_on_the_edge_does_not_flap() {
        // 14Mbps: 30장의 온전한 화질(16Mbps)이 살짝 넘친다.
        let mut r = qhd();
        let mut l = Link::new(14, 0);
        l.run(&mut r, 180);
        let late = l.log.iter().filter(|s| s.0 > 60_000).count();
        assert!(late <= 16, "2분에 {late}번 {:?}", l.log);
        assert!(l.log.iter().skip(1).all(|s| s.1 == 30), "{:?}", l.log);
    }

    #[test]
    fn the_first_seconds_do_not_count_as_a_slow_link() {
        let mut r = qhd();
        for t in (0..2_900).step_by(100) {
            r.observe(t, 90_000, true);
        }
        assert_eq!(r.fps(), 60);
        // 30장 이하 세션은 장 수를 건드리지 않고 비트만 줄인다.
        let mut low = RateAdapt::new(FrameBits::new(1920, 1080), 20);
        for t in (3_000..9_000).step_by(100) {
            low.observe(t, 90_000, true);
        }
        assert_eq!((low.fps(), low.bits(false)), (20, 220_000));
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
