//! 폰이 보낸 조작 묶음(INPUT_EVENT)을 노트북에 넣기 전에 거르는 순수 계산(시계·OS 없음, 그대로 시험한다).
//!
//! 왜 필요한가: 와이파이가 잠깐 멈췄다 풀리면 밀린 이동 묶음이 한꺼번에 도착해 커서가 순간이동처럼 튄다.
//! - **오래된 묶음 버리기**: 묶음에 폰이 보낸 시각(`ts`, 폰 단조 시계 ms)이 있으면 "도착 시각 - ts"의 최소값(=지연 없는 상태의 차이)을
//!   기준으로 얼마나 늦게 왔는지 잰다. [`STALE_MS`]보다 늦은 상대 이동·스크롤은 버린다. 버튼·키·글자·떼기는 절대 버리지 않는다(눌린 채 남는 것 방지).
//!   절대 좌표 이동은 **가장 새 자리**를 남긴다: 다 버리면 큰 영상에 밀린 동안 커서가 멈췄다가 한 번에 건너뛴다.
//! - **번호 순서**: 이미 처리한 번호 이하의 묶음은 이동·스크롤을 버린다.
//! - **이동 합치기·제한**: 이어진 상대 이동(`rel`)은 하나로 합치고, 한 이벤트 [`MAX_REL_EVENT`], 한 묶음 합계 [`MAX_REL_BATCH`] 픽셀로 자른다.
use serde_json::{json, Value};

/// 이보다 늦게 도착한 묶음은 상대 이동·스크롤과 지난 자리를 버린다(ms).
pub const STALE_MS: i64 = 150;
/// 상대 이동 한 이벤트의 한 축 상한(픽셀). 폰은 한 이벤트에 600까지 합쳐 보낸다: 전에는 300으로 잘라 빠른 이동의 절반이 사라졌다.
/// 튐 방지는 묶음 합계 [`MAX_REL_BATCH`]가 그대로 맡는다.
pub const MAX_REL_EVENT: i64 = MAX_REL_BATCH;
/// 합친 상대 이동의 한 축 상한(픽셀).
pub const MAX_REL_BATCH: i64 = 600;

/// 묶음 하나의 판정 결과.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Verdict {
    /// 새 묶음.
    Fresh,
    /// 순서는 맞지만 늦게 온 묶음: 상대 이동·스크롤은 버리고 절대 좌표는 가장 새 자리를 남긴다.
    Late,
    /// 이미 처리한 번호의 묶음: 이동·스크롤은 버린다(옛 자리로 되돌아가지 않게).
    Stale,
}

/// 세션마다 하나. 폰-노트북 시계 차이를 최소값으로 배운다.
#[derive(Debug, Default)]
pub struct StaleGate {
    /// 지금까지 본 "도착 시각 - ts"의 (천천히 올라가는) 최소값(ms).
    min_off: Option<i64>,
    /// 최소값을 마지막으로 올린 때(올린 만큼만 앞으로 간다: 묶음이 1초보다 자주 와도 올라가게).
    raised_ms: u64,
    last_seq: Option<u64>,
}

impl StaleGate {
    pub fn new() -> Self {
        Self::default()
    }

    /// `arrival_ms`: 세션 시작 후 도착 시각. `ts`: 폰이 적은 시각(없으면 옛 폰: 시간 판정을 건너뜀). `seq`: 묶음 번호.
    pub fn admit(&mut self, arrival_ms: u64, ts: Option<u64>, seq: Option<u64>) -> Verdict {
        let mut v = Verdict::Fresh;
        if let Some(s) = seq {
            match self.last_seq {
                Some(l) if s <= l => v = Verdict::Stale,
                _ => self.last_seq = Some(s),
            }
        }
        if let Some(ts) = ts {
            let off = arrival_ms as i64 - ts as i64;
            // 시계가 서로 조금씩 어긋나는 것(드리프트)을 따라가도록 최소값을 초당 1ms씩 올린다.
            // (전에는 '직전 묶음과의 간격'을 초로 잘라, 묶음이 계속 오는 동안에는 한 번도 안 올랐다 → 시간이 지나면 이동이 모두 버려졌다.)
            let secs = (arrival_ms.saturating_sub(self.raised_ms) / 1000) as i64;
            self.raised_ms += secs as u64 * 1000;
            let base = self.min_off.map(|m| m + secs);
            let m = base.map_or(off, |b| b.min(off));
            self.min_off = Some(m);
            if off - m > STALE_MS && v == Verdict::Fresh {
                v = Verdict::Late;
            }
        }
        v
    }
}

/// 누르기·붙잡기가 없는 절대 좌표 이동인가(더 새 자리가 있으면 건너뛰어도 되는 것).
pub fn plain_move(ev: &Value) -> bool {
    ev["k"] == "ptr" && ev["a"] == "move" && ev.get("hold").is_none()
}

/// 이 이벤트 뒤에 마우스 버튼이 눌려 있나. 누른 채의 이동은 획(펜 그림·끌기)이라 중간 자리를 건너뛰면 곡선이 직선이 된다.
pub fn holds(ev: &Value, held: bool) -> bool {
    match (ev["k"].as_str(), ev["a"].as_str()) {
        (Some("ptr" | "btn"), Some("down")) => true,
        (Some("ptr"), Some("up")) | (Some("btn"), Some("up" | "click")) => false,
        (Some("click" | "center"), _) => false,
        _ => held,
    }
}

/// 조작 묶음의 본문 `new` 가 바로 앞 묶음 `old` 를 대신해도 되는가: 둘 다 같은 세션의 이동뿐이고 번호가 뒤일 때만.
/// 넣었다는 알림(`ia`)은 '이 번호까지'라는 뜻이라 새 번호 하나가 건너뛴 것까지 알린다.
pub fn supersedes(new: &Value, old: &Value) -> bool {
    let moves = |v: &Value| {
        v["events"]
            .as_array()
            .is_some_and(|a| !a.is_empty() && a.iter().all(plain_move))
    };
    let later = match (new["seq"].as_u64(), old["seq"].as_u64()) {
        (Some(n), Some(o)) => n > o,
        (None, None) => true,
        _ => false,
    };
    later
        && new["session_id"].is_string()
        && new["session_id"] == old["session_id"]
        && moves(old)
        && moves(new)
}

/// 버려도 되는(위치 변화뿐인) 이벤트인가. 버튼·키·글자·클릭·떼기는 아니다.
pub fn droppable(ev: &Value) -> bool {
    match ev.get("k").and_then(Value::as_str) {
        Some("rel") | Some("scroll") => true,
        Some("ptr") => ev.get("a").and_then(Value::as_str) == Some("move"),
        _ => false,
    }
}

/// 규칙을 지키는 이벤트인가(속도 제한에서 버리지 않는 것): 버튼 이벤트와 떼기.
pub fn critical(ev: &Value) -> bool {
    ev.get("k").and_then(Value::as_str) == Some("btn")
        || ev.get("a").and_then(Value::as_str) == Some("up")
}

fn axis(ev: &Value, k: &str) -> i64 {
    ev.get(k)
        .and_then(Value::as_i64)
        .unwrap_or(0)
        .clamp(-MAX_REL_EVENT, MAX_REL_EVENT)
}

/// 이어진 `rel` 이벤트를 하나로 합친다(이벤트마다 한계로 자른 뒤 합계를 다시 자른다). 다른 이벤트의 순서는 그대로.
pub fn coalesce_rel(events: &[Value]) -> Vec<Value> {
    let mut out: Vec<Value> = Vec::with_capacity(events.len());
    let mut acc: Option<(i64, i64)> = None;
    let flush = |acc: &mut Option<(i64, i64)>, out: &mut Vec<Value>| {
        if let Some((x, y)) = acc.take() {
            let (x, y) = (
                x.clamp(-MAX_REL_BATCH, MAX_REL_BATCH),
                y.clamp(-MAX_REL_BATCH, MAX_REL_BATCH),
            );
            if x != 0 || y != 0 {
                out.push(json!({"k": "rel", "dx": x, "dy": y}));
            }
        }
    };
    for ev in events {
        if ev.get("k").and_then(Value::as_str) == Some("rel") {
            let a = acc.get_or_insert((0, 0));
            a.0 += axis(ev, "dx");
            a.1 += axis(ev, "dy");
        } else {
            flush(&mut acc, &mut out);
            out.push(ev.clone());
        }
    }
    flush(&mut acc, &mut out);
    out
}

/// 늦은 묶음에서 남길 절대 좌표 이동의 자리(번째): 가장 새 것과, 자리를 스스로 적지 않는 `btn` 바로 앞의 것(없애면 엉뚱한 데를 누른다).
fn late_moves(events: &[Value]) -> Vec<usize> {
    let mut keep = Vec::new();
    let mut last = None;
    for (i, ev) in events.iter().enumerate() {
        match ev.get("k").and_then(Value::as_str) {
            Some("ptr") if droppable(ev) => last = Some(i),
            Some("btn") => keep.extend(last.take()),
            _ => {}
        }
    }
    keep.extend(last);
    keep
}

/// 묶음을 걸러 넣을 이벤트 목록으로 만든다: 판정([`Verdict`])대로 이동·스크롤을 버리고, 남은 것은 상대 이동을 합친다. 순서는 그대로다.
pub fn filter_batch(events: &[Value], verdict: Verdict) -> Vec<Value> {
    let moves = match verdict {
        Verdict::Fresh => return coalesce_rel(events),
        Verdict::Late => late_moves(events),
        Verdict::Stale => Vec::new(),
    };
    events
        .iter()
        .enumerate()
        .filter(|(i, e)| !droppable(e) || moves.contains(i))
        .map(|(_, e)| e.clone())
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn rel(dx: i64, dy: i64) -> Value {
        json!({"k":"rel","dx":dx,"dy":dy})
    }

    #[test]
    fn fresh_batches_pass_and_clock_offset_is_learned() {
        let mut g = StaleGate::new();
        // 폰 시계가 노트북보다 한참 앞서 있어도(차이 -5000) 지연이 없으면 새 묶음.
        assert_eq!(g.admit(1000, Some(6000), Some(1)), Verdict::Fresh);
        assert_eq!(g.admit(1016, Some(6016), Some(2)), Verdict::Fresh);
        assert_eq!(g.admit(1040, Some(6030), Some(3)), Verdict::Fresh); // 10ms 늦음
    }

    #[test]
    fn late_batches_are_late_after_the_burst_threshold() {
        let mut g = StaleGate::new();
        assert_eq!(g.admit(1000, Some(1000), Some(1)), Verdict::Fresh);
        // 500ms 멈췄다가 밀린 묶음이 도착: ts는 옛날 값.
        assert_eq!(g.admit(1600, Some(1100), Some(2)), Verdict::Late);
        // 같은 순간 도착한 다음 묶음(ts 1500, 도착 1600): 100ms 늦음 -> 아직 통과.
        assert_eq!(g.admit(1600, Some(1500), Some(3)), Verdict::Fresh);
        assert_eq!(g.admit(1620, Some(1620), Some(4)), Verdict::Fresh);
    }

    #[test]
    fn exactly_at_the_limit_is_fresh_and_over_is_late() {
        let mut g = StaleGate::new();
        g.admit(0, Some(0), Some(1));
        assert_eq!(g.admit(150, Some(0), Some(2)), Verdict::Fresh);
        assert_eq!(g.admit(151, Some(0), Some(3)), Verdict::Late);
        // 늦은 데다 이미 처리한 번호면 옛 묶음이다(자리를 되돌리지 않는다).
        assert_eq!(g.admit(400, Some(0), Some(3)), Verdict::Stale);
    }

    #[test]
    fn old_phone_without_timestamp_is_never_stale_by_time() {
        let mut g = StaleGate::new();
        for i in 0..5u64 {
            assert_eq!(g.admit(i * 1000, None, Some(i + 1)), Verdict::Fresh);
        }
        assert_eq!(g.admit(10_000, None, None), Verdict::Fresh);
    }

    #[test]
    fn out_of_order_or_repeated_seq_is_stale() {
        let mut g = StaleGate::new();
        assert_eq!(g.admit(0, None, Some(5)), Verdict::Fresh);
        assert_eq!(g.admit(1, None, Some(5)), Verdict::Stale);
        assert_eq!(g.admit(2, None, Some(4)), Verdict::Stale);
        assert_eq!(g.admit(3, None, Some(6)), Verdict::Fresh);
    }

    #[test]
    fn clock_drift_is_followed_slowly() {
        let mut g = StaleGate::new();
        g.admit(0, Some(0), None);
        // 노트북 시계가 폰보다 빨라져(차이가 늘어) 한 시간 뒤 400ms 벌어졌어도 최소값이 따라 올라 오래된 판정이 되지 않는다.
        let mut t = 0u64;
        let mut stale = false;
        for _ in 0..3600 {
            t += 1000;
            if g.admit(t, Some(t - t / 9000), None) != Verdict::Fresh {
                stale = true;
            }
        }
        assert!(!stale);
    }

    #[test]
    fn clock_drift_is_followed_while_batches_stream_continuously() {
        let mut g = StaleGate::new();
        // 8ms 마다 계속 오는 지휘봉, 시계가 1000ms 에 0.4ms 씩 벌어진다(30분이면 720ms).
        let mut stale = 0;
        for i in 0..(30 * 60 * 125u64) {
            let t = i * 8;
            if g.admit(t + t / 2500, Some(t), Some(i + 1)) != Verdict::Fresh {
                stale += 1;
            }
        }
        assert_eq!(stale, 0);
    }

    #[test]
    fn stale_batch_drops_moves_but_keeps_buttons_keys_and_up() {
        let evs = vec![
            rel(50, 0),
            json!({"k":"btn","b":"l","a":"down"}),
            json!({"k":"ptr","a":"move","x":1,"y":2}),
            json!({"k":"scroll","dy":3}),
            json!({"k":"ptr","a":"up","x":1,"y":2}),
            json!({"k":"key","key":"a"}),
            json!({"k":"text","text":"hi"}),
            json!({"k":"click","x":1,"y":1}),
            json!({"k":"btn","b":"l","a":"up"}),
        ];
        let out = filter_batch(&evs, Verdict::Stale);
        let kinds: Vec<_> = out.iter().map(|e| e["k"].as_str().unwrap()).collect();
        assert_eq!(kinds, ["btn", "ptr", "key", "text", "click", "btn"]);
        assert_eq!(out[1]["a"], "up");
    }

    #[test]
    fn late_batch_keeps_only_the_newest_position() {
        let mv = |x: i64| json!({"k":"ptr","a":"move","x":x,"y":0});
        let scroll = json!({"k":"scroll","dy":3});
        let out = filter_batch(
            &[mv(1), rel(50, 0), mv(2), scroll.clone(), mv(3), rel(9, 9)],
            Verdict::Late,
        );
        assert_eq!(out, [mv(3)]);
        assert!(filter_batch(&[rel(5, 5), scroll], Verdict::Late).is_empty());
        assert!(filter_batch(&[mv(1), mv(2)], Verdict::Stale).is_empty());
    }

    #[test]
    fn late_batch_keeps_positions_in_order_around_buttons() {
        let mv = |x: i64| json!({"k":"ptr","a":"move","x":x,"y":0});
        let btn = |a: &str| json!({"k":"btn","b":"l","a":a});
        // 자리 없는 버튼은 바로 앞 자리에서 눌리고 떼져야 한다.
        let evs = [mv(1), mv(2), btn("down"), mv(3), mv(4), btn("up"), mv(5)];
        assert_eq!(
            filter_batch(&evs, Verdict::Late),
            [mv(2), btn("down"), mv(4), btn("up"), mv(5)]
        );
        // 자리를 적은 누르기·떼기는 가장 새 이동 하나면 된다. 떼기 뒤로 밀려 나지 않는다.
        let ptr = |a: &str, x: i64| json!({"k":"ptr","a":a,"x":x,"y":0});
        let evs = [mv(1), ptr("down", 1), mv(2), mv(3), ptr("up", 3)];
        assert_eq!(
            filter_batch(&evs, Verdict::Late),
            [ptr("down", 1), mv(3), ptr("up", 3)]
        );
    }

    #[test]
    fn rel_events_are_clamped_and_merged() {
        let out = coalesce_rel(&[rel(100, -50), rel(100, -50), rel(1000, 0)]);
        assert_eq!(out.len(), 1);
        // 합계는 600을 넘지 않는다.
        assert_eq!(out[0]["dx"], 600);
        assert_eq!(out[0]["dy"], -100);
        let big = coalesce_rel(&[rel(300, 300), rel(300, 300), rel(300, 300)]);
        assert_eq!(big[0]["dx"], 600);
        assert_eq!(big[0]["dy"], 600);
    }

    #[test]
    fn a_fast_move_merged_by_the_phone_is_not_cut() {
        // 폰이 한 이벤트에 합쳐 보낸 것도, 옛 노트북을 위해 300씩 나눠 보낸 것도 그대로 간다.
        assert_eq!(coalesce_rel(&[rel(600, -450)]), [rel(600, -450)]);
        assert_eq!(
            coalesce_rel(&[rel(300, -225), rel(300, -225)]),
            [rel(600, -450)]
        );
        // 터무니없이 큰 값은 여전히 자른다.
        assert_eq!(coalesce_rel(&[rel(90_000, -90_000)]), [rel(600, -600)]);
    }

    #[test]
    fn a_button_is_held_from_down_to_up() {
        let mut held = false;
        for (ev, want) in [
            (json!({"k":"ptr","a":"move"}), false),
            (json!({"k":"ptr","a":"down"}), true),
            (json!({"k":"ptr","a":"move"}), true),
            (json!({"k":"key","a":"up"}), true),
            (json!({"k":"ptr","a":"up"}), false),
            (json!({"k":"btn","a":"down"}), true),
            (rel(1, 1), true),
            (json!({"k":"btn","a":"up"}), false),
            (json!({"k":"btn","a":"down"}), true),
            (json!({"k":"click"}), false),
        ] {
            held = holds(&ev, held);
            assert_eq!(held, want, "{ev}");
        }
    }

    #[test]
    fn only_a_later_pure_move_of_the_same_session_replaces_an_older_one() {
        let mv = |x: i64| json!({"k":"ptr","a":"move","x":x,"y":0});
        let b = |sid: &str, seq: i64, evs: Value| json!({"session_id":sid,"seq":seq,"events":evs});
        let old = b("s", 1, json!([mv(1)]));
        assert!(supersedes(&b("s", 2, json!([mv(2)])), &old));
        assert!(!supersedes(&b("s", 1, json!([mv(2)])), &old), "같은 번호");
        assert!(!supersedes(&b("t", 2, json!([mv(2)])), &old), "다른 세션");
        assert!(!supersedes(&b("s", 2, json!([])), &old));
        let no_seq = json!({"session_id":"s","events":[mv(2)]});
        assert!(!supersedes(&no_seq, &old), "알림 번호가 사라지면 안 된다");
        for other in [
            rel(1, 1),
            json!({"k":"btn","b":"l","a":"down"}),
            json!({"k":"ptr","a":"down","x":1,"y":1}),
            json!({"k":"ptr","a":"up","x":1,"y":1}),
            json!({"k":"ptr","a":"move","x":1,"y":1,"hold":true}),
            json!({"k":"scroll","dy":1}),
        ] {
            let mixed = b("s", 2, json!([mv(2), other]));
            assert!(!supersedes(&mixed, &old), "{mixed}");
            assert!(!supersedes(&b("s", 3, json!([mv(3)])), &mixed), "{mixed}");
        }
    }

    #[test]
    fn merge_does_not_cross_other_events_and_zero_moves_vanish() {
        let evs = vec![
            rel(5, 5),
            json!({"k":"btn","b":"l","a":"down"}),
            rel(5, 5),
            rel(-5, -5),
        ];
        let out = coalesce_rel(&evs);
        assert_eq!(out.len(), 2);
        assert_eq!(out[0]["dx"], 5);
        assert_eq!(out[1]["k"], "btn");
        let none = coalesce_rel(&[rel(3, 0), rel(-3, 0)]);
        assert!(none.is_empty());
    }

    #[test]
    fn critical_and_droppable_are_disjoint_for_buttons() {
        assert!(critical(&json!({"k":"btn","a":"click"})));
        assert!(critical(&json!({"k":"ptr","a":"up"})));
        assert!(!critical(&rel(1, 1)));
        assert!(!droppable(&json!({"k":"btn","a":"down"})));
        assert!(!droppable(&json!({"k":"ptr","a":"down"})));
        assert!(droppable(&json!({"k":"ptr","a":"move"})));
    }
}
