//! 말로 건 예약(몇 분 뒤 끄기·다시 시작·잠자기·잠금·화면 끄기). 한 번에 하나만 두고, 새로 걸면 앞의 것은 없어진다.
//! 어디에도 저장하지 않는다: 앱이나 노트북을 껐다 켜면 사라진다. 폰과 연결이 끊겨도 그대로 간다.
use super::{lock, VoiceOs, POWER_DELAY_S};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Later {
    Shutdown,
    Restart,
    Sleep,
    Lock,
    Screen,
}

impl Later {
    pub(super) fn named(s: &str) -> Option<Later> {
        Some(match s {
            "shutdown" => Later::Shutdown,
            "restart" => Later::Restart,
            "sleep" => Later::Sleep,
            "lock" => Later::Lock,
            "screen" => Later::Screen,
            _ => return None,
        })
    }
    /// "30분 뒤에 …".
    pub fn text(self) -> &'static str {
        match self {
            Later::Shutdown => "노트북이 꺼져요",
            Later::Restart => "노트북이 다시 시작해요",
            Later::Sleep => "노트북이 잠자기로 들어가요",
            Later::Lock => "화면이 잠겨요",
            Later::Screen => "화면이 꺼져요",
        }
    }
    fn power(self) -> bool {
        matches!(self, Later::Shutdown | Later::Restart)
    }
}

/// 노트북 화면에 보여 줄 것.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TimerView {
    pub text: &'static str,
    pub left_s: u64,
}

/// 예약이 생길 때와 1분 남았을 때 참, 없어지면 거짓으로 불린다.
pub type Notice = Box<dyn Fn(bool) + Send + Sync>;

#[derive(Default)]
struct Slot {
    gen: u64,
    one: Option<(Later, Instant)>,
    /// 윈도에 끄기를 이미 부탁했다(마지막 10초).
    asked: bool,
}

pub(super) struct Timers {
    os: Arc<dyn VoiceOs>,
    /// 1분(시험에서는 짧게).
    minute: Duration,
    st: Mutex<Slot>,
    pub(super) notice: OnceLock<Notice>,
}

impl Timers {
    pub(super) fn new(os: Arc<dyn VoiceOs>, minute: Duration) -> Arc<Timers> {
        Arc::new(Timers {
            os,
            minute,
            st: Mutex::default(),
            notice: OnceLock::new(),
        })
    }

    fn tell(&self, on: bool) {
        if let Some(f) = self.notice.get() {
            f(on);
        }
    }

    pub(super) fn view(&self) -> Option<TimerView> {
        let (what, end) = lock(&self.st).one?;
        Some(TimerView {
            text: what.text(),
            left_s: end.saturating_duration_since(Instant::now()).as_secs(),
        })
    }

    /// 예약한다. 앞의 예약이 있었으면(그래서 없앴으면) `Some(true)`, 못 걸었으면 `None`.
    pub(super) fn set(self: &Arc<Self>, what: Later, minutes: u32) -> Option<bool> {
        let (gen, had) = {
            let mut st = lock(&self.st);
            // 앞의 끄기를 윈도에 이미 부탁했으면 그것부터 없앤다.
            if std::mem::take(&mut st.asked) {
                self.os.power_abort();
            }
            let had = st.one.is_some();
            st.gen += 1;
            st.one = Some((what, Instant::now() + self.minute * minutes));
            (st.gen, had)
        };
        let me = self.clone();
        let made = std::thread::Builder::new()
            .name("lb-voice-timer".into())
            .spawn(move || me.wait(gen, minutes <= 1));
        if made.is_err() {
            self.cancel();
            return None;
        }
        self.tell(true);
        Some(had)
    }

    /// 예약을 없앤다. 있었으면 참.
    pub(super) fn cancel(&self) -> bool {
        let (had, asked) = {
            let mut st = lock(&self.st);
            (st.one.take().is_some(), std::mem::take(&mut st.asked))
        };
        if asked {
            self.os.power_abort();
        }
        if had {
            self.tell(false);
        }
        had
    }

    /// 윈도가 이미 10초를 세고 있을 때만 없앤다('취소'라고 말했을 때).
    pub(super) fn cancel_last(&self) -> bool {
        let asked = lock(&self.st).asked;
        asked && self.cancel()
    }

    fn wait(&self, gen: u64, mut warned: bool) {
        let tick = (self.minute / 240).max(Duration::from_millis(2));
        let mut last = Instant::now();
        let what = loop {
            std::thread::sleep(tick);
            let now = Instant::now();
            let mut st = lock(&self.st);
            let Some((what, end)) = st.one.filter(|_| st.gen == gen) else {
                return;
            };
            // 끄기는 윈도가 마지막 10초를 센다.
            let lead = if what.power() {
                self.minute / 6
            } else {
                Duration::ZERO
            };
            let slept = now - last > Duration::from_secs(30);
            last = now;
            if now + lead < end {
                // 숨겨 둔 알림을 1분 남았을 때 다시 보인다.
                if !warned && now + self.minute >= end {
                    warned = true;
                    drop(st);
                    self.tell(true);
                }
                continue;
            }
            // 노트북이 자는 사이에 시간이 지났으면 하지 않는다(뚜껑을 열자마자 꺼지면 안 된다).
            if slept {
                drop(st);
                self.cancel();
                return;
            }
            if !what.power() {
                break what;
            }
            // 취소와 엇갈리지 않게 자물쇠를 쥔 채로 부탁한다.
            st.asked = self.os.power_off(what == Later::Restart, POWER_DELAY_S);
            let left = if st.asked {
                end.saturating_duration_since(now) + self.minute / 6
            } else {
                Duration::ZERO
            };
            drop(st);
            // 저장 안 한 창 때문에 안 꺼졌으면 알림만 치운다.
            let until = Instant::now() + left;
            while Instant::now() < until {
                std::thread::sleep(tick);
                let st = lock(&self.st);
                if st.gen != gen || st.one.is_none() {
                    return;
                }
            }
            let mut st = lock(&self.st);
            if st.gen == gen && st.one.take().is_some() {
                st.asked = false;
                drop(st);
                self.tell(false);
            }
            return;
        };
        {
            let mut st = lock(&self.st);
            if st.gen != gen || st.one.take().is_none() {
                return;
            }
        }
        self.tell(false);
        match what {
            Later::Sleep => self.os.sleep_now(),
            Later::Lock => self.os.lock_screen(),
            _ => self.os.screen_off(),
        };
    }
}

/// "1시간 5분"·"3분"·"20초".
pub(super) fn span(s: u64) -> String {
    let (d, h, m) = (s / 86_400, s / 3_600 % 24, s / 60 % 60);
    let mut v = Vec::new();
    if d > 0 {
        v.push(format!("{d}일"));
    }
    if h > 0 {
        v.push(format!("{h}시간"));
    }
    if m > 0 && d == 0 {
        v.push(format!("{m}분"));
    }
    if v.is_empty() {
        v.push(format!("{s}초"));
    }
    v.join(" ")
}
