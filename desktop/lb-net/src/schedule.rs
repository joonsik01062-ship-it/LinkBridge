//! 조건 예약(제작팀 Z, 규격 2.20 SCHED_*): 순수 평가 로직. 시계·측정값은 [`Sample`]로 주입하므로 시험에서 시간을 마음대로 돌린다.
//!
//! 규칙 하나는 조건 1~3개를 AND/OR로 묶고, "한 번만"(발동하면 삭제) 또는 "매번"(참 -> 거짓 -> 참으로 다시 바뀔 때마다)이다.
//! 발동은 **거짓에서 참으로 바뀌는 순간**뿐이다. 만들 때 이미 참이면 알리지 않고, 값을 모르는 순간(배터리 없음 등)은 이전 상태를 그대로 둔다.
//! 조건: 배터리 % 이상/이하, 충전선 연결/빠짐, CPU 사용률 N% 이상 M분 지속, 오늘 HH:MM 이후.
use serde_json::{json, Value};
use std::time::{Duration, Instant};

/// 동시에 둘 수 있는 예약 수.
pub const MAX_RULES: usize = 8;
/// 규칙 하나에 묶는 조건 수(최대).
pub const MAX_CONDS: usize = 3;
/// CPU 조건의 지속 시간(분) 범위.
pub const CPU_MINS: std::ops::RangeInclusive<u8> = 1..=30;
/// 발동했지만 폰이 끊겨 있어 못 알린 것을 쌓아 두는 최대 개수.
pub const MISSED_MAX: usize = 20;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Cond {
    PercentAtLeast(u8),
    PercentAtMost(u8),
    Plugged,
    Unplugged,
    /// 전체 CPU 사용률이 `pct`% 이상인 상태가 `mins`분 이어짐.
    Cpu {
        pct: u8,
        mins: u8,
    },
    /// 오늘 시각이 `hour:minute` 이후(자정이 지나면 다시 거짓).
    TimeOfDay {
        hour: u8,
        minute: u8,
    },
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Join {
    And,
    Or,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Repeat {
    Once,
    Every,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Spec {
    pub conds: Vec<Cond>,
    pub join: Join,
    pub repeat: Repeat,
}

/// 한 번의 측정. `None`은 "모름"(이 노트북에서 못 잼).
#[derive(Clone, Copy, Debug)]
pub struct Sample {
    pub now: Instant,
    /// 오늘 자정부터 지난 분(0~1439).
    pub minute: Option<u16>,
    pub percent: Option<u8>,
    pub ac: Option<bool>,
    /// 전체 CPU 사용률 0~100.
    pub cpu: Option<u8>,
}

impl Cond {
    pub fn valid(&self) -> bool {
        match *self {
            Cond::PercentAtLeast(v) | Cond::PercentAtMost(v) => (1..=100).contains(&v),
            Cond::Plugged | Cond::Unplugged => true,
            Cond::Cpu { pct, mins } => (10..=100).contains(&pct) && CPU_MINS.contains(&mins),
            Cond::TimeOfDay { hour, minute } => hour < 24 && minute < 60,
        }
    }

    pub fn phrase(&self) -> String {
        match *self {
            Cond::PercentAtLeast(v) => format!("배터리 {v}% 이상"),
            Cond::PercentAtMost(v) => format!("배터리 {v}% 이하"),
            Cond::Plugged => "충전선 연결됨".to_string(),
            Cond::Unplugged => "충전선 빠짐".to_string(),
            Cond::Cpu { pct, mins } => format!("CPU {pct}% 이상 {mins}분 지속"),
            Cond::TimeOfDay { hour, minute } => format!("오늘 {hour:02}:{minute:02} 이후"),
        }
    }

    pub fn to_json(&self) -> Value {
        match *self {
            Cond::PercentAtLeast(v) => json!({"k": "pct_ge", "v": v}),
            Cond::PercentAtMost(v) => json!({"k": "pct_le", "v": v}),
            Cond::Plugged => json!({"k": "plugged"}),
            Cond::Unplugged => json!({"k": "unplugged"}),
            Cond::Cpu { pct, mins } => json!({"k": "cpu", "v": pct, "mins": mins}),
            Cond::TimeOfDay { hour, minute } => json!({"k": "time", "h": hour, "m": minute}),
        }
    }

    pub fn from_json(v: &Value) -> Option<Cond> {
        let n = |k: &str| {
            v.get(k)
                .and_then(Value::as_u64)
                .and_then(|x| u8::try_from(x).ok())
        };
        let c = match v.get("k")?.as_str()? {
            "pct_ge" => Cond::PercentAtLeast(n("v")?),
            "pct_le" => Cond::PercentAtMost(n("v")?),
            "plugged" => Cond::Plugged,
            "unplugged" => Cond::Unplugged,
            "cpu" => Cond::Cpu {
                pct: n("v")?,
                mins: n("mins")?,
            },
            "time" => Cond::TimeOfDay {
                hour: n("h")?,
                minute: n("m")?,
            },
            _ => return None,
        };
        c.valid().then_some(c)
    }

    pub fn needs_power(&self) -> bool {
        matches!(
            self,
            Cond::PercentAtLeast(_) | Cond::PercentAtMost(_) | Cond::Plugged | Cond::Unplugged
        )
    }

    pub fn needs_cpu(&self) -> bool {
        matches!(self, Cond::Cpu { .. })
    }
}

impl Spec {
    /// 오류 코드(`invalid`) 또는 통과.
    pub fn validate(&self) -> Result<(), &'static str> {
        if self.conds.is_empty()
            || self.conds.len() > MAX_CONDS
            || !self.conds.iter().all(Cond::valid)
        {
            return Err("invalid");
        }
        // 같은 조건을 두 번 묶는 것은 뜻이 없다.
        for (i, a) in self.conds.iter().enumerate() {
            if self.conds[i + 1..].contains(a) {
                return Err("invalid");
            }
        }
        Ok(())
    }

    pub fn label(&self) -> String {
        let sep = if self.join == Join::And {
            " 그리고 "
        } else {
            " 또는 "
        };
        let body: Vec<String> = self.conds.iter().map(Cond::phrase).collect();
        format!(
            "{} ({})",
            body.join(sep),
            if self.repeat == Repeat::Once {
                "한 번만"
            } else {
                "매번"
            }
        )
    }

    pub fn to_json(&self) -> Value {
        json!({"conds": self.conds.iter().map(Cond::to_json).collect::<Vec<_>>(),
               "join": if self.join == Join::And {"and"} else {"or"},
               "repeat": if self.repeat == Repeat::Once {"once"} else {"every"}})
    }

    pub fn from_json(v: &Value) -> Option<Spec> {
        let conds: Option<Vec<Cond>> = v
            .get("conds")?
            .as_array()?
            .iter()
            .take(MAX_CONDS + 1)
            .map(Cond::from_json)
            .collect();
        let join = match v.get("join").and_then(Value::as_str).unwrap_or("and") {
            "and" => Join::And,
            "or" => Join::Or,
            _ => return None,
        };
        let repeat = match v.get("repeat").and_then(Value::as_str).unwrap_or("once") {
            "once" => Repeat::Once,
            "every" => Repeat::Every,
            _ => return None,
        };
        let s = Spec {
            conds: conds?,
            join,
            repeat,
        };
        s.validate().ok().map(|()| s)
    }

    pub fn needs_power(&self) -> bool {
        self.conds.iter().any(Cond::needs_power)
    }

    pub fn needs_cpu(&self) -> bool {
        self.conds.iter().any(Cond::needs_cpu)
    }
}

struct Rule {
    id: String,
    device: String,
    spec: Spec,
    /// CPU 조건의 "기준을 넘기 시작한 때"(조건 순서와 같다).
    since: Vec<Option<Instant>>,
    prev: Option<bool>,
    fired: u32,
}

/// 발동한 예약.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Fired {
    pub id: String,
    pub device: String,
    pub label: String,
    /// 한 번만 예약이라 삭제됐는가.
    pub removed: bool,
}

/// 화면·폰에 보여 줄 예약 한 줄.
#[derive(Clone, Debug, PartialEq)]
pub struct RuleView {
    pub id: String,
    pub label: String,
    pub spec: Spec,
    pub fired: u32,
}

#[derive(Default)]
pub struct Engine {
    rules: Vec<Rule>,
    next: u32,
}

fn eval_cond(c: &Cond, since: &mut Option<Instant>, s: &Sample) -> Option<bool> {
    match *c {
        Cond::PercentAtLeast(v) => s.percent.map(|p| p >= v),
        Cond::PercentAtMost(v) => s.percent.map(|p| p <= v),
        Cond::Plugged => s.ac,
        Cond::Unplugged => s.ac.map(|a| !a),
        Cond::TimeOfDay { hour, minute } => s
            .minute
            .map(|m| m >= u16::from(hour) * 60 + u16::from(minute)),
        Cond::Cpu { pct, mins } => {
            let cpu = s.cpu?;
            if cpu >= pct {
                let start = *since.get_or_insert(s.now);
                Some(
                    s.now.saturating_duration_since(start)
                        >= Duration::from_secs(u64::from(mins) * 60),
                )
            } else {
                *since = None;
                Some(false)
            }
        }
    }
}

/// 조건 여러 개의 결과를 묶는다. AND: 하나라도 거짓이면 거짓, 모르는 것이 있으면 모름. OR: 하나라도 참이면 참.
fn combine(join: Join, vals: &[Option<bool>]) -> Option<bool> {
    match join {
        Join::And => {
            if vals.contains(&Some(false)) {
                Some(false)
            } else if vals.contains(&None) {
                None
            } else {
                Some(true)
            }
        }
        Join::Or => {
            if vals.contains(&Some(true)) {
                Some(true)
            } else if vals.contains(&None) {
                None
            } else {
                Some(false)
            }
        }
    }
}

impl Engine {
    pub fn new() -> Engine {
        Engine::default()
    }

    pub fn len(&self) -> usize {
        self.rules.len()
    }

    pub fn is_empty(&self) -> bool {
        self.rules.is_empty()
    }

    pub fn needs_power(&self) -> bool {
        self.rules.iter().any(|r| r.spec.needs_power())
    }

    pub fn needs_cpu(&self) -> bool {
        self.rules.iter().any(|r| r.spec.needs_cpu())
    }

    /// 예약을 더한다. `minute`은 지금 시각(오늘 자정부터 분). 반환은 새 예약 번호.
    pub fn add(
        &mut self,
        device: &str,
        spec: Spec,
        minute: Option<u16>,
    ) -> Result<String, &'static str> {
        spec.validate()?;
        if self.rules.len() >= MAX_RULES {
            return Err("too_many");
        }
        // 시각 하나뿐인 한 번만 예약이 이미 지난 시각이면 오늘은 절대 발동하지 않으니 만들지 않는다.
        if let ([Cond::TimeOfDay { hour, minute: mi }], Repeat::Once) =
            (spec.conds.as_slice(), spec.repeat)
        {
            if minute.is_some_and(|m| m >= u16::from(*hour) * 60 + u16::from(*mi)) {
                return Err("time_passed");
            }
        }
        self.next += 1;
        let id = format!("s{}", self.next);
        self.rules.push(Rule {
            id: id.clone(),
            device: device.to_string(),
            since: vec![None; spec.conds.len()],
            spec,
            prev: None,
            fired: 0,
        });
        Ok(id)
    }

    /// 그 기기의 예약만 지운다.
    pub fn remove(&mut self, device: &str, id: &str) -> bool {
        let n = self.rules.len();
        self.rules
            .retain(|r| !(r.id == id && r.device.eq_ignore_ascii_case(device)));
        self.rules.len() != n
    }

    pub fn clear(&mut self) {
        self.rules.clear();
    }

    pub fn list(&self, device: &str) -> Vec<RuleView> {
        self.rules
            .iter()
            .filter(|r| r.device.eq_ignore_ascii_case(device))
            .map(|r| RuleView {
                id: r.id.clone(),
                label: r.spec.label(),
                spec: r.spec.clone(),
                fired: r.fired,
            })
            .collect()
    }

    pub fn views(&self) -> Vec<RuleView> {
        self.rules
            .iter()
            .map(|r| RuleView {
                id: r.id.clone(),
                label: r.spec.label(),
                spec: r.spec.clone(),
                fired: r.fired,
            })
            .collect()
    }

    /// 측정값 하나로 모든 예약을 평가한다. 거짓 -> 참으로 바뀐 것만 돌려준다(한 번만 예약은 지운다).
    pub fn step(&mut self, s: &Sample) -> Vec<Fired> {
        let mut out = Vec::new();
        for r in &mut self.rules {
            let vals: Vec<Option<bool>> = r
                .spec
                .conds
                .iter()
                .zip(r.since.iter_mut())
                .map(|(c, since)| eval_cond(c, since, s))
                .collect();
            let Some(now) = combine(r.spec.join, &vals) else {
                continue;
            };
            let before = r.prev;
            r.prev = Some(now);
            if before == Some(false) && now {
                r.fired += 1;
                out.push(Fired {
                    id: r.id.clone(),
                    device: r.device.clone(),
                    label: r.spec.label(),
                    removed: r.spec.repeat == Repeat::Once,
                });
            }
        }
        let gone: Vec<String> = out
            .iter()
            .filter(|f| f.removed)
            .map(|f| f.id.clone())
            .collect();
        self.rules.retain(|r| !gone.contains(&r.id));
        out
    }

    // ── 저장(조건은 값이 없는 설정뿐, 비밀 없음) ──

    pub fn to_json(&self) -> String {
        let a: Vec<Value> = self
            .rules
            .iter()
            .map(|r| {
                let mut v = r.spec.to_json();
                v["id"] = json!(r.id);
                v["device"] = json!(r.device);
                v
            })
            .collect();
        json!({"next": self.next, "rules": a}).to_string()
    }

    /// 저장본을 읽는다. 모양이 틀린 항목은 버린다.
    pub fn from_json(text: &str) -> Engine {
        let mut e = Engine::new();
        let Ok(v) = serde_json::from_str::<Value>(text) else {
            return e;
        };
        e.next = v
            .get("next")
            .and_then(Value::as_u64)
            .unwrap_or(0)
            .min(1_000_000) as u32;
        for x in v
            .get("rules")
            .and_then(Value::as_array)
            .into_iter()
            .flatten()
            .take(MAX_RULES)
        {
            let (Some(spec), Some(id), Some(dev)) = (
                Spec::from_json(x),
                x.get("id").and_then(Value::as_str),
                x.get("device").and_then(Value::as_str),
            ) else {
                continue;
            };
            if id.len() > 16 || dev.len() > 80 {
                continue;
            }
            e.rules.push(Rule {
                id: id.to_string(),
                device: dev.to_string(),
                since: vec![None; spec.conds.len()],
                spec,
                prev: None,
                fired: 0,
            });
        }
        e
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const DEV: &str = "d1";

    struct Clock {
        t0: Instant,
        secs: u64,
    }
    impl Clock {
        fn new() -> Clock {
            Clock {
                t0: Instant::now(),
                secs: 0,
            }
        }
        fn at(&self, secs: u64) -> Instant {
            self.t0 + Duration::from_secs(secs)
        }
    }

    fn smp(
        c: &Clock,
        secs: u64,
        minute: Option<u16>,
        pct: Option<u8>,
        ac: Option<bool>,
        cpu: Option<u8>,
    ) -> Sample {
        let _ = c.secs;
        Sample {
            now: c.at(secs),
            minute,
            percent: pct,
            ac,
            cpu,
        }
    }

    fn spec(conds: Vec<Cond>, join: Join, repeat: Repeat) -> Spec {
        Spec {
            conds,
            join,
            repeat,
        }
    }

    #[test]
    fn percent_fires_only_on_false_to_true_and_once_removes() {
        let c = Clock::new();
        let mut e = Engine::new();
        let id = e
            .add(
                DEV,
                spec(vec![Cond::PercentAtLeast(80)], Join::And, Repeat::Once),
                None,
            )
            .unwrap();
        // 처음 관찰에서 이미 참이면 알리지 않는다.
        assert!(e.step(&smp(&c, 0, None, Some(90), None, None)).is_empty());
        assert!(e.step(&smp(&c, 1, None, Some(70), None, None)).is_empty());
        let f = e.step(&smp(&c, 2, None, Some(81), None, None));
        assert_eq!(f.len(), 1);
        assert_eq!(f[0].id, id);
        assert!(f[0].removed);
        assert!(e.is_empty());
        assert!(e.step(&smp(&c, 3, None, Some(50), None, None)).is_empty());
    }

    #[test]
    fn every_rearms_after_false_and_unknown_keeps_state() {
        let c = Clock::new();
        let mut e = Engine::new();
        e.add(
            DEV,
            spec(vec![Cond::Unplugged], Join::And, Repeat::Every),
            None,
        )
        .unwrap();
        assert!(e.step(&smp(&c, 0, None, None, Some(true), None)).is_empty());
        assert_eq!(e.step(&smp(&c, 1, None, None, Some(false), None)).len(), 1);
        // 계속 참이면 다시 알리지 않는다.
        assert!(e
            .step(&smp(&c, 2, None, None, Some(false), None))
            .is_empty());
        // 모름은 상태를 바꾸지 않는다: 모름 뒤 다시 참이어도 거짓을 거치지 않았으니 불발.
        assert!(e.step(&smp(&c, 3, None, None, None, None)).is_empty());
        assert!(e
            .step(&smp(&c, 4, None, None, Some(false), None))
            .is_empty());
        // 거짓을 거친 뒤 다시 참이면 또 알린다.
        assert!(e.step(&smp(&c, 5, None, None, Some(true), None)).is_empty());
        let f = e.step(&smp(&c, 6, None, None, Some(false), None));
        assert_eq!(f.len(), 1);
        assert!(!f[0].removed);
        assert_eq!(e.len(), 1);
        assert_eq!(e.list(DEV)[0].fired, 2);
    }

    #[test]
    fn and_or_combination() {
        let c = Clock::new();
        let mut e = Engine::new();
        e.add(
            DEV,
            spec(
                vec![Cond::PercentAtMost(20), Cond::Unplugged],
                Join::And,
                Repeat::Every,
            ),
            None,
        )
        .unwrap();
        e.add(
            DEV,
            spec(
                vec![Cond::PercentAtMost(20), Cond::Unplugged],
                Join::Or,
                Repeat::Every,
            ),
            None,
        )
        .unwrap();
        // 충전 중 50%: 둘 다 거짓.
        assert!(e
            .step(&smp(&c, 0, None, Some(50), Some(true), None))
            .is_empty());
        // 20% 이하 + 충전 중: OR만 참(AND는 거짓 유지).
        let f = e.step(&smp(&c, 1, None, Some(15), Some(true), None));
        assert_eq!(f.len(), 1);
        assert!(f[0].label.contains("또는"));
        // 충전선까지 빠지면 AND도 참.
        let f = e.step(&smp(&c, 2, None, Some(15), Some(false), None));
        assert_eq!(f.len(), 1);
        assert!(f[0].label.contains("그리고"));
    }

    #[test]
    fn cpu_needs_sustained_minutes_and_resets_on_dip() {
        let c = Clock::new();
        let mut e = Engine::new();
        e.add(
            DEV,
            spec(
                vec![Cond::Cpu { pct: 90, mins: 2 }],
                Join::And,
                Repeat::Every,
            ),
            None,
        )
        .unwrap();
        assert!(e.step(&smp(&c, 0, None, None, None, Some(10))).is_empty());
        assert!(e.step(&smp(&c, 10, None, None, None, Some(95))).is_empty());
        assert!(e.step(&smp(&c, 100, None, None, None, Some(95))).is_empty());
        // 중간에 내려가면 처음부터 다시 센다.
        assert!(e.step(&smp(&c, 110, None, None, None, Some(30))).is_empty());
        assert!(e.step(&smp(&c, 120, None, None, None, Some(95))).is_empty());
        assert!(e.step(&smp(&c, 239, None, None, None, Some(95))).is_empty());
        assert_eq!(e.step(&smp(&c, 241, None, None, None, Some(95))).len(), 1);
        // 계속 높으면 다시 알리지 않고, 내려갔다 다시 2분 지속돼야 또 알린다.
        assert!(e.step(&smp(&c, 600, None, None, None, Some(99))).is_empty());
        // CPU를 모르면 상태를 유지한다.
        assert!(e.step(&smp(&c, 601, None, None, None, None)).is_empty());
    }

    #[test]
    fn time_of_day_and_midnight_rearm() {
        let c = Clock::new();
        let mut e = Engine::new();
        e.add(
            DEV,
            spec(
                vec![Cond::TimeOfDay {
                    hour: 18,
                    minute: 30,
                }],
                Join::And,
                Repeat::Every,
            ),
            Some(17 * 60),
        )
        .unwrap();
        assert!(e
            .step(&smp(&c, 0, Some(17 * 60), None, None, None))
            .is_empty());
        assert!(e
            .step(&smp(&c, 1, Some(18 * 60 + 29), None, None, None))
            .is_empty());
        assert_eq!(
            e.step(&smp(&c, 2, Some(18 * 60 + 30), None, None, None))
                .len(),
            1
        );
        assert!(e
            .step(&smp(&c, 3, Some(23 * 60), None, None, None))
            .is_empty());
        // 자정이 지나면 거짓으로 돌아가고, 다음 날 같은 시각에 다시 발동한다.
        assert!(e.step(&smp(&c, 4, Some(1), None, None, None)).is_empty());
        assert_eq!(
            e.step(&smp(&c, 5, Some(18 * 60 + 31), None, None, None))
                .len(),
            1
        );
        // 시각을 모르면(None) 아무 일도 없다.
        assert!(e.step(&smp(&c, 6, None, None, None, None)).is_empty());
    }

    #[test]
    fn rejects_bad_specs_limits_and_passed_time() {
        let mut e = Engine::new();
        let ok = spec(vec![Cond::Plugged], Join::And, Repeat::Once);
        assert_eq!(
            e.add(DEV, spec(vec![], Join::And, Repeat::Once), None),
            Err("invalid")
        );
        assert_eq!(
            e.add(
                DEV,
                spec(
                    vec![
                        Cond::Plugged,
                        Cond::Unplugged,
                        Cond::PercentAtLeast(5),
                        Cond::PercentAtMost(9)
                    ],
                    Join::And,
                    Repeat::Once
                ),
                None
            ),
            Err("invalid")
        );
        assert_eq!(
            e.add(
                DEV,
                spec(vec![Cond::Plugged, Cond::Plugged], Join::Or, Repeat::Once),
                None
            ),
            Err("invalid")
        );
        assert_eq!(
            e.add(
                DEV,
                spec(vec![Cond::PercentAtLeast(0)], Join::And, Repeat::Once),
                None
            ),
            Err("invalid")
        );
        assert_eq!(
            e.add(
                DEV,
                spec(
                    vec![Cond::Cpu { pct: 90, mins: 0 }],
                    Join::And,
                    Repeat::Once
                ),
                None
            ),
            Err("invalid")
        );
        assert_eq!(
            e.add(
                DEV,
                spec(
                    vec![Cond::TimeOfDay { hour: 9, minute: 0 }],
                    Join::And,
                    Repeat::Once
                ),
                Some(10 * 60)
            ),
            Err("time_passed")
        );
        for _ in 0..MAX_RULES {
            e.add(DEV, ok.clone(), None).unwrap();
        }
        assert_eq!(e.add(DEV, ok.clone(), None), Err("too_many"));
        assert!(e.needs_power() && !e.needs_cpu());
    }

    #[test]
    fn remove_only_own_device_and_json_roundtrip() {
        let mut e = Engine::new();
        let a = e
            .add(
                "A",
                spec(
                    vec![
                        Cond::Cpu { pct: 80, mins: 3 },
                        Cond::TimeOfDay { hour: 7, minute: 5 },
                    ],
                    Join::Or,
                    Repeat::Every,
                ),
                None,
            )
            .unwrap();
        assert!(!e.remove("B", &a));
        assert_eq!(e.list("B").len(), 0);
        let back = Engine::from_json(&e.to_json());
        assert_eq!(back.views(), e.views());
        assert!(e.remove("a", &a));
        assert!(e.is_empty());
        // 망가진 저장본·너무 많은 항목은 안전하게 버린다.
        assert!(Engine::from_json("not json").is_empty());
        assert!(Engine::from_json(
            r#"{"rules":[{"id":"s1","device":"d","conds":[{"k":"pct_ge","v":500}]}]}"#
        )
        .is_empty());
    }
}
