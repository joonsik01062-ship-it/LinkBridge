//! 화면 영상 수신확인(ack)과 정지 화면 생략의 순수 로직(제작팀 N, features `screen_ack`, 메시지 SCREEN_ACK 0x0E11).
//!
//! - [`FlowLimiter`]: 보내는 쪽이 "받는 쪽이 아직 확인하지 않은 영상 장 수"를 최대 2장(느려지면 1장)으로 묶는다.
//!   받는 쪽은 장을 해독해 그린 뒤 `{session_id, seq}`를 돌려 보낸다(누적 확인: 그 번호 이하는 모두 받은 것으로 친다).
//!   확인 왕복이 느리면(>250ms) 1장으로 줄이고, 빨라지면(<120ms) 2장으로 되돌린다. 확인이 2초 넘게 없으면 보낸 장을 잃은 것으로 보고 풀어 영원히 멈추지 않게 한다.
//! - [`StaticFilter`]: 줄인 화면 한 장의 해시가 직전에 보낸 것과 같으면 보내지 않는다. 다만 1초마다 한 장은 보낸다(살아 있다는 표시·새로 붙은 화면용).
//!
//! 옛 상대(이 기능을 모름)와는 시작 협상에서 `screen_ack`를 서로 말했을 때만 켠다: 아니면 지금까지의 동작 그대로다.
use crate::screen_adapt::LinkBudget;
use std::collections::VecDeque;

pub const FEATURE: &str = "screen_ack";
pub const MAX_IN_FLIGHT: usize = 2;
/// H.264(한 장이 작다)에서 확인을 기다리지 않고 보내 두는 장 수. 60장/초에서 2장이면 확인이 33ms만 늦어도 장이 빠져 영상이 끊긴다.
pub const VIDEO_IN_FLIGHT: usize = 4;
/// 확인이 이 시간(ms) 넘게 없으면 잃은 것으로 본다.
pub const LOSS_TIMEOUT_MS: u64 = 2_000;
pub const SLOW_RTT_MS: u64 = 250;
/// 시작 직후 이 시간(ms) 동안은 폰이 아직 데워지는 중(첫 해독·연결 느린 시작)이라 느린 확인으로 창을 줄이지 않고 창을 [`STARTUP_WINDOW`]장까지 넓힌다
/// ('초반 정지 사진' 완화; 잃은 장은 그대로 조심한다).
pub const STARTUP_MS: u64 = crate::screen_quality::STARTUP_MS;
pub const STARTUP_WINDOW: usize = 3;
pub const FAST_RTT_MS: u64 = 120;
pub const STEADY_ACKS: u8 = 3;
/// 정지 화면이어도 이 간격(ms)마다 한 장은 보낸다.
pub const KEEPALIVE_MS: u64 = 1_000;
/// 조작 입력을 받은 뒤 이 시간(ms) 동안은 정지 화면 생략을 쉬고 매 장을 보낸다(원격 조작이 즉각 보이게).
pub const INPUT_ACTIVE_MS: u64 = 700;

/// 같은 장을 두 번 세지 않도록 u32 순번의 앞뒤 비교(되감김 허용).
fn seq_le(a: u32, b: u32) -> bool {
    b.wrapping_sub(a) < 0x8000_0000
}

#[derive(Debug)]
pub struct FlowLimiter {
    /// (순번, 보낸 시각 ms, 장 크기 바이트; 크기를 모르면 0)
    in_flight: VecDeque<(u32, u64, usize)>,
    cur_max: usize,
    /// 링크가 좋을 때의 창.
    top: usize,
    /// 확인 왕복으로 어림한 링크 처리량과 그에 따른 크기 목표(적응형 화질).
    pub budget: LinkBudget,
    /// 확인을 한 번이라도 받았는가(모르는 상대가 확인을 안 보내면 `timeouts`로만 풀린다).
    pub acked: u64,
    pub lost: u64,
    /// 직전에 확인을 받은 시각(창이 2장일 때 둘째 장은 첫 장이 끝난 뒤에야 전송되므로 그만큼을 왕복에서 뺀다).
    last_ack_ms: Option<u64>,
    /// 느리지도 빠르지도 않은 확인이 연달아 온 수(창 1장에 갇히지 않게).
    steady: u8,
}

impl Default for FlowLimiter {
    fn default() -> Self {
        Self::new()
    }
}

impl FlowLimiter {
    pub fn new() -> Self {
        FlowLimiter {
            in_flight: VecDeque::new(),
            cur_max: MAX_IN_FLIGHT,
            top: MAX_IN_FLIGHT,
            budget: LinkBudget::new(),
            acked: 0,
            lost: 0,
            last_ack_ms: None,
            steady: 0,
        }
    }

    /// 링크가 좋을 때 확인 없이 보내 둘 장 수를 정한다.
    pub fn set_top(&mut self, n: usize) {
        self.top = n.max(1);
        if self.cur_max > 1 {
            self.cur_max = self.top;
        }
    }

    pub fn window(&self) -> usize {
        self.cur_max
    }

    pub fn in_flight(&self) -> usize {
        self.in_flight.len()
    }

    fn expire(&mut self, now_ms: u64) {
        while let Some((_, t, _)) = self.in_flight.front() {
            if now_ms.saturating_sub(*t) >= LOSS_TIMEOUT_MS {
                self.in_flight.pop_front();
                self.lost += 1;
                self.cur_max = 1; // 잃었으면 조심해서 한 장씩
                self.budget.on_loss();
            } else {
                break;
            }
        }
    }

    /// 지금 새 장을 보내도 되는가.
    pub fn can_send(&mut self, now_ms: u64) -> bool {
        self.expire(now_ms);
        let startup = now_ms < STARTUP_MS && self.lost == 0;
        let max = if startup {
            self.cur_max.max(STARTUP_WINDOW)
        } else {
            self.cur_max
        };
        self.in_flight.len() < max
    }

    pub fn on_sent(&mut self, seq: u32, now_ms: u64) {
        self.on_sent_sized(seq, now_ms, 0);
    }

    /// 장 크기(바이트)를 같이 기록한다: 확인이 돌아오면 처리량 어림에 쓴다.
    pub fn on_sent_sized(&mut self, seq: u32, now_ms: u64, bytes: usize) {
        self.in_flight.push_back((seq, now_ms, bytes));
    }

    /// 받는 쪽의 확인(누적). 모르는 번호(이미 풀린 것)는 무시한다.
    pub fn on_ack(&mut self, seq: u32, now_ms: u64) {
        let Some(pos) = self.in_flight.iter().position(|(s, _, _)| *s == seq) else {
            // 정확히 같은 번호는 없지만 그보다 뒤 번호 이전 것들이 있으면 같이 푼다(받는 쪽이 중간 장을 버린 경우).
            let before = self.in_flight.len();
            self.in_flight.retain(|(s, _, _)| !seq_le(*s, seq));
            if self.in_flight.len() != before {
                self.acked += 1;
            }
            return;
        };
        let (_, sent_at, bytes) = self.in_flight[pos];
        let rtt = now_ms.saturating_sub(sent_at);
        // 처리량 표본용 왕복: 앞 장의 확인이 오기 전에는 이 장이 (같은 링크에서) 전송을 시작하지 못했으므로,
        // 보낸 시각을 직전 확인 시각 이후로 보정한다(안 하면 첫 장의 전송 시간이 둘째 장 왕복에 섞여 처리량을 낮게 어림한다).
        let rtt_sample = now_ms.saturating_sub(sent_at.max(self.last_ack_ms.unwrap_or(0)));
        self.last_ack_ms = Some(now_ms);
        self.in_flight.drain(..=pos);
        self.in_flight.retain(|(s, _, _)| !seq_le(*s, seq));
        self.acked += 1;
        let mut sample_bytes = bytes;
        if rtt > SLOW_RTT_MS {
            self.steady = 0;
            // 시작 직후의 느린 확인은 폰이 데워지는 중일 가능성이 커서 창을 줄이지 않고, 처리량 표본에서도 뺀다
            // (bytes=0 → 표본 아님; 안 빼면 데워지는 3초가 처리량을 깎는다).
            if now_ms >= STARTUP_MS || self.lost > 0 {
                self.cur_max = 1;
            } else {
                sample_bytes = 0;
            }
        } else if rtt < FAST_RTT_MS {
            self.cur_max = self.top;
        } else {
            // 120~250ms가 계속되는 링크에서 한 번 느렸다고 영영 1장에 갇히면 장수가 반이 된다: 세 번 연달아면 되돌린다.
            self.steady = self.steady.saturating_add(1);
            if self.steady >= STEADY_ACKS {
                self.cur_max = self.top;
            }
        }
        self.budget
            .on_ack(sample_bytes, rtt_sample, self.cur_max == 1);
    }
}

/// 한 장(줄인 RGB 또는 BGRA 바이트)의 64비트 해시. 8바이트씩 섞는 빠른 해시라 1080p 한 장에 수 ms다. 암호용이 아니다.
pub fn hash_frame(bytes: &[u8]) -> u64 {
    const K: u64 = 0x9E37_79B9_7F4A_7C15;
    let mut h: u64 = 0xcbf2_9ce4_8422_2325 ^ bytes.len() as u64;
    let mut it = bytes.chunks(8);
    for c in &mut it {
        let mut w = [0u8; 8];
        w[..c.len()].copy_from_slice(c);
        h = (h ^ u64::from_le_bytes(w)).wrapping_mul(K);
        h ^= h >> 29;
    }
    h
}

#[derive(Debug, Default)]
pub struct StaticFilter {
    last: Option<(u64, u64)>, // (해시, 마지막으로 보낸 시각 ms)
    pub skipped: u64,
}

impl StaticFilter {
    pub fn new() -> Self {
        Self::default()
    }

    /// 이 장을 보내야 하는가. 보내기로 하면 기록한다. 해시가 같고 마지막 전송이 [`KEEPALIVE_MS`] 안이면 건너뛴다.
    pub fn should_send(&mut self, hash: u64, now_ms: u64) -> bool {
        self.should_send_with(hash, now_ms, false)
    }

    /// [`Self::should_send`]에 "방금 조작 입력이 있었다"(`input_active`)를 더한 것: 그 동안은 같은 화면이어도 보낸다.
    /// 줄인 화면에서는 커서 같은 작은 변화가 표본에 안 잡힐 수 있어, 해시 비교만으로는 조작이 굼뜨게 느껴지기 때문이다.
    pub fn should_send_with(&mut self, hash: u64, now_ms: u64, input_active: bool) -> bool {
        if input_active {
            self.last = Some((hash, now_ms));
            return true;
        }
        if let Some((h, t)) = self.last {
            if h == hash && now_ms.saturating_sub(t) < KEEPALIVE_MS {
                self.skipped += 1;
                return false;
            }
        }
        self.last = Some((hash, now_ms));
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 시작 직후 구간(STARTUP_MS)을 지난 시각을 만든다.
    const T: u64 = STARTUP_MS;

    #[test]
    fn at_most_two_in_flight() {
        let mut f = FlowLimiter::new();
        assert!(f.can_send(T));
        f.on_sent(0, T);
        assert!(f.can_send(T + 1));
        f.on_sent(1, T + 1);
        assert!(!f.can_send(T + 2));
        f.on_ack(0, T + 50);
        assert!(f.can_send(T + 51));
        assert_eq!(f.in_flight(), 1);
    }

    #[test]
    fn startup_allows_three_and_ignores_slow_acks() {
        let mut f = FlowLimiter::new();
        for i in 0..3 {
            assert!(f.can_send(i as u64), "{i}");
            f.on_sent(i, i as u64);
        }
        assert!(!f.can_send(10), "넷째는 안 된다");
        f.on_ack(0, 400); // 느린 첫 확인(폰 데우는 중)
        assert_eq!(
            f.window(),
            MAX_IN_FLIGHT,
            "시작 직후 느린 확인은 창을 줄이지 않는다"
        );
        // 시작 구간 뒤에는 3장 허용이 끝난다
        let mut g = FlowLimiter::new();
        g.on_sent(0, T);
        g.on_sent(1, T);
        assert!(!g.can_send(T + 1));
    }

    #[test]
    fn startup_slow_acks_do_not_pollute_the_budget() {
        // 회귀: 시작 3초의 느린 확인(폰 데우는 중)이 처리량 표본으로 들어가 예산을 깎았다.
        let mut f = FlowLimiter::new();
        for i in 0..8u32 {
            let t = u64::from(i) * 100;
            f.on_sent_sized(i, t, 60_000);
            f.on_ack(i, t + 400); // 느린 확인(400ms)
        }
        assert_eq!(
            f.budget.est_mbps(),
            None,
            "시작 구간의 느린 확인은 표본이 아니다"
        );
        // 시작 구간이 지난 뒤의 느린 확인은 (진짜 막힘이므로) 표본이다.
        f.on_sent_sized(100, T, 60_000);
        f.on_ack(100, T + 400);
        assert!(f.budget.est_mbps().is_some());
    }

    #[test]
    fn second_frame_rtt_excludes_the_first_frames_transfer_time() {
        // 창 2장: 둘째 장은 첫 장이 끝난 뒤에야 전송된다. 확인 간격 보정이 없으면 둘째 장 왕복에 첫 장 시간이 섞인다.
        let run = |pair: bool| {
            let mut f = FlowLimiter::new();
            let mut t = T;
            for i in 0..20u32 {
                f.on_sent_sized(2 * i, t, 60_000);
                if pair {
                    f.on_sent_sized(2 * i + 1, t, 60_000);
                }
                f.on_ack(2 * i, t + 60);
                if pair {
                    f.on_ack(2 * i + 1, t + 120); // 첫 장 확인 뒤 60ms 만에 둘째 확인
                }
                t += 200;
            }
            f.budget.est_mbps().unwrap()
        };
        let single = run(false);
        let paired = run(true);
        assert!(
            (paired - single).abs() / single < 0.2,
            "둘째 장 표본이 첫 장 시간에 오염됐다: single={single} paired={paired}"
        );
    }

    #[test]
    fn startup_window_ends_after_a_loss() {
        let mut f = FlowLimiter::new();
        f.on_sent(0, 0);
        f.on_sent(1, 0);
        assert!(f.can_send(1));
        assert!(f.can_send(LOSS_TIMEOUT_MS)); // 잃음 → 풀리고 한 장씩
        assert_eq!(f.window(), 1);
        f.on_sent(2, LOSS_TIMEOUT_MS);
        assert!(!f.can_send(LOSS_TIMEOUT_MS + 1));
    }

    #[test]
    fn slow_rtt_shrinks_to_one_and_fast_restores() {
        let mut f = FlowLimiter::new();
        f.on_sent(0, T);
        f.on_ack(0, T + 300);
        assert_eq!(f.window(), 1);
        f.on_sent(1, T + 400);
        assert!(!f.can_send(T + 401));
        f.on_ack(1, T + 500); // 100ms
        assert_eq!(f.window(), 2);
        f.on_sent(2, T + 600);
        f.on_ack(2, T + 700); // 100ms: 그대로
        assert_eq!(f.window(), 2);
        f.on_sent(3, T + 800);
        f.on_ack(3, T + 1000); // 200ms: 중간 구간은 유지
        assert_eq!(f.window(), 2);
    }

    #[test]
    fn sized_acks_feed_the_throughput_budget() {
        let mut f = FlowLimiter::new();
        for i in 0..12u32 {
            let t = T + u64::from(i) * 100;
            f.on_sent_sized(i, t, 60_000);
            f.on_ack(i, t + 25);
        }
        assert!(f.budget.est_mbps().is_some());
    }

    #[test]
    fn cumulative_ack_releases_older_frames() {
        let mut f = FlowLimiter::new();
        f.on_sent(5, 0);
        f.on_sent(6, 10);
        f.on_ack(6, 40);
        assert_eq!(f.in_flight(), 0);
        f.on_sent(7, 50);
        f.on_ack(6, 60); // 옛 확인: 새 장은 풀지 않는다
        assert_eq!(f.in_flight(), 1);
    }

    #[test]
    fn ack_for_skipped_middle_frame_still_releases() {
        let mut f = FlowLimiter::new();
        f.on_sent(1, 0);
        f.on_sent(2, 1);
        f.on_ack(3, 20); // 받는 쪽이 3번까지 봤다고 함(번호가 목록에 없음)
        assert_eq!(f.in_flight(), 0);
    }

    #[test]
    fn timeout_releases_and_goes_cautious() {
        let mut f = FlowLimiter::new();
        f.on_sent(0, T);
        f.on_sent(1, T);
        assert!(!f.can_send(T + 1_999));
        assert!(f.can_send(T + 2_000));
        assert_eq!(f.lost, 2);
        assert_eq!(f.window(), 1);
    }

    #[test]
    fn seq_wraparound() {
        let mut f = FlowLimiter::new();
        f.on_sent(u32::MAX, 0);
        f.on_sent(0, 1);
        f.on_ack(0, 30);
        assert_eq!(f.in_flight(), 0);
    }

    #[test]
    fn static_frames_skipped_with_keepalive() {
        let mut s = StaticFilter::new();
        let a = hash_frame(&[1, 2, 3, 4, 5, 6, 7, 8, 9]);
        assert!(s.should_send(a, 0));
        assert!(!s.should_send(a, 100));
        assert!(!s.should_send(a, 999));
        assert!(s.should_send(a, 1_000)); // 유지 신호
        assert!(!s.should_send(a, 1_500));
        assert_eq!(s.skipped, 3);
    }

    #[test]
    fn changed_frame_sent_immediately() {
        let mut s = StaticFilter::new();
        assert!(s.should_send(hash_frame(&[0; 100]), 0));
        let mut b = [0u8; 100];
        b[99] = 1; // 마지막 바이트 하나만 달라도(8의 배수가 아닌 꼬리) 다른 장이다
        assert!(s.should_send(hash_frame(&b), 10));
    }

    #[test]
    fn recent_input_disables_static_skip() {
        let mut s = StaticFilter::new();
        let h = hash_frame(&[7; 64]);
        assert!(s.should_send(h, 0));
        assert!(!s.should_send(h, 100), "정지 화면은 건너뛴다");
        // 조작 직후에는 같은 화면이어도 보낸다
        assert!(s.should_send_with(h, 150, true));
        assert!(s.should_send_with(h, 200, true));
        // 조작이 멈추면 다시 건너뛴다(마지막 전송 기준 KEEPALIVE)
        assert!(!s.should_send_with(h, 300, false));
        assert!(s.should_send_with(h, 200 + KEEPALIVE_MS, false));
    }

    #[test]
    fn hash_differs_on_any_byte_and_length() {
        let base = vec![7u8; 1000];
        let h = hash_frame(&base);
        for i in [0usize, 7, 8, 500, 999] {
            let mut b = base.clone();
            b[i] ^= 1;
            assert_ne!(h, hash_frame(&b), "byte {i}");
        }
        assert_ne!(hash_frame(&[0; 8]), hash_frame(&[0; 9]));
    }
}
