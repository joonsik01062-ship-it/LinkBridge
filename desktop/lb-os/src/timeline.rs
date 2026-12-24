//! 최근 2분의 폰 조작 이력(5초 칸). '노트북에 안 도착했다'와 '도착했는데 안 움직였다'를 한눈에 가르려는 것(순수 로직).
use std::collections::VecDeque;

const SLOT_MS: u64 = 5_000;
const SLOTS: u64 = 24;

#[derive(Debug, Default, Clone)]
struct Slot {
    n: u64,
    batches: u64,
    rel: u64,
    abs: u64,
    passed: u64,
    stuck: u64,
    front: Option<String>,
    app: &'static str,
}

#[derive(Debug, Default)]
pub struct Timeline {
    slots: VecDeque<Slot>,
}

impl Timeline {
    pub const fn new() -> Self {
        Timeline {
            slots: VecDeque::new(),
        }
    }

    fn slot(&mut self, now_ms: u64) -> &mut Slot {
        let n = now_ms / SLOT_MS;
        if self.slots.back().is_none_or(|s| s.n < n) {
            self.slots.push_back(Slot {
                n,
                ..Slot::default()
            });
        }
        while self.slots.front().is_some_and(|s| s.n + SLOTS <= n) {
            self.slots.pop_front();
        }
        let last = self.slots.len() - 1;
        &mut self.slots[last]
    }

    /// 폰에서 조작 묶음이 도착했다: 그 안의 상대 이동·절대 좌표 수와 거른 뒤 넣기로 한 수.
    pub fn batch(&mut self, now_ms: u64, rel: u64, abs: u64, passed: u64) {
        let s = self.slot(now_ms);
        s.batches += 1;
        s.rel += rel;
        s.abs += abs;
        s.passed += passed;
    }

    /// 커서가 가야 할 곳에 안 갔다.
    pub fn stuck(&mut self, now_ms: u64) {
        self.slot(now_ms).stuck += 1;
    }

    /// 조작이 있던 때의 앞 창.
    pub fn front(&mut self, now_ms: u64, exe: String) {
        self.slot(now_ms).front = Some(exe);
    }

    /// LinkBridge 창 상태(`"보임"`·`"내려감"`·`"트레이"`): 조작이 있는 칸에만 적는다.
    pub fn app(&mut self, now_ms: u64, state: &'static str) {
        let n = now_ms / SLOT_MS;
        if let Some(s) = self.slots.back_mut().filter(|s| s.n == n) {
            s.app = state;
        }
    }

    /// 최근 것부터. 아무것도 안 온 구간은 묶어서 한 줄로.
    pub fn lines(&self, now_ms: u64) -> Vec<String> {
        let now = now_ms / SLOT_MS;
        let Some(oldest) = self.slots.iter().map(|s| s.n).find(|n| n + SLOTS > now) else {
            return vec!["최근 2분 동안 폰에서 도착한 조작이 없어요.".into()];
        };
        let span = |from: u64, to: u64| format!("{}~{}초 전", (now - to) * 5, (now - from) * 5 + 5);
        let mut out = Vec::new();
        let mut gap: Option<(u64, u64)> = None;
        for n in (oldest..=now).rev() {
            match self.slots.iter().find(|s| s.n == n && s.batches > 0) {
                None => gap = Some(gap.map_or((n, n), |(_, to)| (n, to))),
                Some(s) => {
                    if let Some((from, to)) = gap.take() {
                        out.push(format!("{}: 폰에서 도착한 조작 없음", span(from, to)));
                    }
                    let mut line = format!(
                        "{}: 도착 {}묶음(상대 이동 {} · 위치 {}) · 넣음 {} · 커서 안 감 {}",
                        span(n, n),
                        s.batches,
                        s.rel,
                        s.abs,
                        s.passed,
                        s.stuck
                    );
                    if let Some(f) = &s.front {
                        line.push_str(&format!(" · 앞 창 {f}"));
                    }
                    if !s.app.is_empty() {
                        line.push_str(&format!(" · LinkBridge 창 {}", s.app));
                    }
                    out.push(line);
                }
            }
        }
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn gaps_and_failures_are_told_apart() {
        let mut t = Timeline::new();
        assert!(t.lines(1_000_000)[0].contains("없어요"));
        t.batch(1_000_000, 3, 0, 3);
        t.batch(1_030_000, 0, 1, 1);
        t.stuck(1_030_100);
        t.front(1_030_100, "lg.exe".into());
        t.app(1_030_200, "내려감");
        let l = t.lines(1_031_000);
        assert_eq!(l.len(), 3, "{l:?}");
        assert!(
            l[0].starts_with("0~5초 전") && l[0].contains("커서 안 감 1"),
            "{l:?}"
        );
        assert!(
            l[0].contains("lg.exe") && l[0].contains("창 내려감"),
            "{l:?}"
        );
        assert_eq!(l[1], "5~30초 전: 폰에서 도착한 조작 없음");
        assert!(l[2].contains("상대 이동 3"), "{l:?}");
        // 2분이 지나면 사라진다.
        assert!(t.lines(2_000_000)[0].contains("없어요"));
        for i in 0..100u64 {
            t.batch(3_000_000 + i * 5_000, 1, 0, 1);
        }
        assert_eq!(t.lines(3_000_000 + 99 * 5_000).len(), 24);
    }
}
