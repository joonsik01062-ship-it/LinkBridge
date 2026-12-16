//! 서명 자동 위치(2.32): "여기에 놓을 곳을 클릭하세요" 십자 커서 → 클릭 → 3초 카운트다운 → 붙여넣기를 N번 되풀이한다.
//! 이 파일은 OS 없이 시험되는 순수 상태 기계다. 실제 클릭 감지·붙여넣기는 `QuickBackend`가 한다.

/// 지금 단계.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Phase {
    Idle,
    WaitClick,
    Countdown,
    Pasting,
    Done,
    Cancelled,
    TimedOut,
}

/// 바깥에서 들어오는 일.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Event {
    Start,
    Clicked,
    Esc,
    ClickTimeout,
    CountdownDone,
    CountdownCancelled,
    PhoneCancel,
    Pasted,
    PasteFailed,
}

/// 기계가 시키는 일.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Action {
    /// 그림을 클립보드에 넣고 십자 커서·안내를 보인다(`pos`번째).
    ShowCrosshair {
        pos: u32,
    },
    /// 십자 커서를 거두고 카운트다운을 보인다.
    StartCountdown {
        pos: u32,
    },
    /// Ctrl+V를 보낸다.
    Paste {
        pos: u32,
    },
    /// 끝났다(결과 상태는 `phase`).
    Finish,
    None,
}

#[derive(Debug, Clone)]
pub struct PlaceMachine {
    n: u32,
    pos: u32,
    phase: Phase,
    pasted: u32,
}

/// 한 번에 놓을 수 있는 최대 개수(폰 카운터와 같다).
pub const MAX_PLACES: u32 = 20;

impl PlaceMachine {
    pub fn new(n: u32) -> Self {
        PlaceMachine {
            n: n.clamp(1, MAX_PLACES),
            pos: 0,
            phase: Phase::Idle,
            pasted: 0,
        }
    }
    pub fn phase(&self) -> Phase {
        self.phase
    }
    pub fn pos(&self) -> u32 {
        self.pos
    }
    pub fn total(&self) -> u32 {
        self.n
    }
    /// 실제로 붙여넣은 개수.
    pub fn pasted(&self) -> u32 {
        self.pasted
    }
    pub fn finished(&self) -> bool {
        matches!(self.phase, Phase::Done | Phase::Cancelled | Phase::TimedOut)
    }

    /// 사건 하나를 먹고 다음에 할 일을 돌려준다. 끝난 뒤나 어울리지 않는 사건은 무시한다(아무것도 하지 않음).
    pub fn step(&mut self, e: Event) -> Action {
        use Phase::*;
        if self.finished() {
            return Action::None;
        }
        // 어느 단계에서든 취소·ESC는 즉시 끝낸다. 붙여넣는 중이면 이미 키를 보냈으니 끝나기를 기다린다.
        match (self.phase, e) {
            (Idle, Event::Start) => {
                self.pos = 1;
                self.phase = WaitClick;
                Action::ShowCrosshair { pos: 1 }
            }
            (Idle, _) => Action::None,
            (Pasting, Event::PhoneCancel | Event::Esc) => Action::None,
            (_, Event::PhoneCancel | Event::Esc) => {
                self.phase = Cancelled;
                Action::Finish
            }
            (WaitClick, Event::ClickTimeout) => {
                self.phase = TimedOut;
                Action::Finish
            }
            (WaitClick, Event::Clicked) => {
                self.phase = Countdown;
                Action::StartCountdown { pos: self.pos }
            }
            (Countdown, Event::CountdownDone) => {
                self.phase = Pasting;
                Action::Paste { pos: self.pos }
            }
            (Countdown, Event::CountdownCancelled) => {
                self.phase = Cancelled;
                Action::Finish
            }
            (Pasting, Event::Pasted) => {
                self.pasted += 1;
                if self.pos >= self.n {
                    self.phase = Done;
                    Action::Finish
                } else {
                    self.pos += 1;
                    self.phase = WaitClick;
                    Action::ShowCrosshair { pos: self.pos }
                }
            }
            (Pasting, Event::PasteFailed) => {
                self.phase = Cancelled;
                Action::Finish
            }
            _ => Action::None,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn happy_path_repeats_n_times() {
        let mut m = PlaceMachine::new(3);
        assert_eq!(m.step(Event::Start), Action::ShowCrosshair { pos: 1 });
        for p in 1..=3 {
            assert_eq!(m.phase(), Phase::WaitClick);
            assert_eq!(m.step(Event::Clicked), Action::StartCountdown { pos: p });
            assert_eq!(m.step(Event::CountdownDone), Action::Paste { pos: p });
            let a = m.step(Event::Pasted);
            if p < 3 {
                assert_eq!(a, Action::ShowCrosshair { pos: p + 1 });
            } else {
                assert_eq!(a, Action::Finish);
            }
        }
        assert_eq!(m.phase(), Phase::Done);
        assert_eq!(m.pasted(), 3);
    }

    #[test]
    fn esc_cancels_in_every_waiting_phase_and_keeps_count() {
        let mut m = PlaceMachine::new(2);
        m.step(Event::Start);
        m.step(Event::Clicked);
        m.step(Event::CountdownDone);
        m.step(Event::Pasted);
        assert_eq!(m.pasted(), 1);
        assert_eq!(m.step(Event::Esc), Action::Finish);
        assert_eq!(m.phase(), Phase::Cancelled);
        assert_eq!(m.pasted(), 1);
        // 끝난 뒤에는 아무것도 하지 않는다.
        assert_eq!(m.step(Event::Clicked), Action::None);
        let mut c = PlaceMachine::new(2);
        c.step(Event::Start);
        c.step(Event::Clicked);
        assert_eq!(c.step(Event::PhoneCancel), Action::Finish);
        assert_eq!(c.phase(), Phase::Cancelled);
    }

    #[test]
    fn timeout_only_while_waiting_and_countdown_cancel_stops() {
        let mut m = PlaceMachine::new(1);
        m.step(Event::Start);
        assert_eq!(m.step(Event::ClickTimeout), Action::Finish);
        assert_eq!(m.phase(), Phase::TimedOut);
        let mut c = PlaceMachine::new(1);
        c.step(Event::Start);
        c.step(Event::Clicked);
        assert_eq!(c.step(Event::ClickTimeout), Action::None);
        assert_eq!(c.step(Event::CountdownCancelled), Action::Finish);
        assert_eq!(c.phase(), Phase::Cancelled);
        assert_eq!(c.pasted(), 0);
    }

    #[test]
    fn out_of_order_events_are_ignored_and_cancel_while_pasting_waits() {
        let mut m = PlaceMachine::new(2);
        assert_eq!(m.step(Event::Clicked), Action::None);
        m.step(Event::Start);
        assert_eq!(m.step(Event::CountdownDone), Action::None);
        assert_eq!(m.step(Event::Pasted), Action::None);
        m.step(Event::Clicked);
        m.step(Event::CountdownDone);
        // 키를 이미 보냈으니 취소는 붙여넣기가 끝난 뒤에 반영된다.
        assert_eq!(m.step(Event::PhoneCancel), Action::None);
        assert_eq!(m.phase(), Phase::Pasting);
        m.step(Event::PasteFailed);
        assert_eq!(m.phase(), Phase::Cancelled);
    }

    #[test]
    fn count_is_clamped() {
        assert_eq!(PlaceMachine::new(0).total(), 1);
        assert_eq!(PlaceMachine::new(99).total(), MAX_PLACES);
    }
}
