//! 페어링 모드 상태기계(규격 4.3, 4.4, 4.7). 시계는 [`Clock`]으로 주입한다.
//!
//! 이 상태기계는 "기존 기기"(페어링 모드를 켠 쪽) 관점이다. 코드 증거 계산·서명 검증은
//! 호출 측이 [`crate::pairing`]으로 수행하고 결과(`bool`)만 넘긴다.

use crate::clock::Clock;
use crate::error::ErrorCode;

/// 페어링 모드 유지 시간.
pub const PAIR_MODE_MS: u64 = 120_000;
/// SAS 대조 제한 시간.
pub const SAS_TIMEOUT_MS: u64 = 60_000;
/// 모드 전체에서 허용하는 코드 오류 횟수(5번째 오류에서 모드 종료).
pub const MAX_CODE_FAILURES: u32 = 5;
/// 페어링 기기 수 상한.
pub const MAX_DEVICES: usize = 8;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EndReason {
    Completed,
    UserCancelled,
    CodeAttemptsExceeded,
    Expired,
    SasMismatch,
    UserRejected,
    SasTimeout,
    DeviceLimit,
    ConnectionLost,
    AuthFailed,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Stage {
    /// 모드가 꺼져 있다(시작 전).
    Idle,
    /// 모드 켜짐, 연결 대기.
    Listening,
    /// `lb-pair/1` 연결이 열렸고 PAIR_REQUEST 대기.
    Connected,
    /// 코드 증거 통과, SAS 대조 중.
    AwaitingSas,
    /// 끝남(이유는 `end_reason`).
    Ended,
}

/// 호출의 결과가 페어링 완료인지.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Progress {
    Continue,
    /// 양쪽 `sas_ok:true`와 서명 검증이 끝났다. 이제 상대 공개키를 고정 저장해도 된다.
    Completed,
}

pub struct PairingMode<C: Clock> {
    clock: C,
    paired_count: usize,
    started_at: u64,
    stage: Stage,
    end: Option<EndReason>,
    failures: u32,
    sas_since: u64,
    local_ok: Option<bool>,
    peer_ok: Option<bool>,
}

impl<C: Clock> PairingMode<C> {
    /// `paired_count`: 현재 페어링된 기기 수.
    pub fn new(clock: C, paired_count: usize) -> Self {
        PairingMode {
            clock,
            paired_count,
            started_at: 0,
            stage: Stage::Idle,
            end: None,
            failures: 0,
            sas_since: 0,
            local_ok: None,
            peer_ok: None,
        }
    }

    /// 사용자가 페어링 모드를 켠다. 이전 상태(코드·실패 횟수)는 모두 초기화된다.
    pub fn start(&mut self) {
        self.started_at = self.clock.now_ms();
        self.stage = Stage::Listening;
        self.end = None;
        self.failures = 0;
        self.local_ok = None;
        self.peer_ok = None;
    }

    pub fn stage(&self) -> Stage {
        self.stage
    }

    pub fn end_reason(&self) -> Option<EndReason> {
        self.end
    }

    /// 모드가 아직 살아 있는지(시간 경과 반영).
    pub fn is_active(&mut self) -> bool {
        self.check_timeouts();
        !matches!(self.stage, Stage::Idle | Stage::Ended)
    }

    pub fn code_failures(&self) -> u32 {
        self.failures
    }

    fn finish(&mut self, r: EndReason) {
        self.stage = Stage::Ended;
        self.end = Some(r);
    }

    /// 시간 제한을 반영한다. 진행 중이던 페어링이 시간 때문에 끝나면 그 오류를 돌려준다.
    fn check_timeouts(&mut self) -> Option<ErrorCode> {
        let now = self.clock.now_ms();
        match self.stage {
            Stage::Idle | Stage::Ended => None,
            _ => {
                if now.saturating_sub(self.started_at) >= PAIR_MODE_MS {
                    let in_progress = matches!(self.stage, Stage::Connected | Stage::AwaitingSas);
                    self.finish(EndReason::Expired);
                    return in_progress.then_some(ErrorCode::PairTimeout);
                }
                if self.stage == Stage::AwaitingSas
                    && now.saturating_sub(self.sas_since) >= SAS_TIMEOUT_MS
                {
                    self.finish(EndReason::SasTimeout);
                    return Some(ErrorCode::PairTimeout);
                }
                None
            }
        }
    }

    /// 주기적으로 호출해 타임아웃을 확인한다. 진행 중 페어링이 끝났으면 `ERR_PAIR_TIMEOUT`.
    pub fn poll(&mut self) -> Option<ErrorCode> {
        self.check_timeouts()
    }

    /// 새 `lb-pair/1` 연결이 들어왔다.
    /// * 모드가 아님(꺼짐·만료·종료) -> `PairNotInMode`(2007)
    /// * 이미 페어링 연결 진행 중 -> `PairBusy`(2009), 상태는 바뀌지 않는다.
    pub fn open_connection(&mut self) -> Result<(), ErrorCode> {
        self.check_timeouts();
        match self.stage {
            Stage::Listening => {
                self.stage = Stage::Connected;
                Ok(())
            }
            Stage::Connected | Stage::AwaitingSas => Err(ErrorCode::PairBusy),
            Stage::Idle | Stage::Ended => Err(ErrorCode::PairNotInMode),
        }
    }

    /// PAIR_REQUEST를 받았다. `proof_valid`는 `pair_code_proof` 검증 결과.
    ///
    /// * 기기 8대 이상 -> `DeviceLimit`(2008), 모드 종료.
    /// * 증거 불일치 -> 전역 실패 횟수 +1, `PairCodeInvalid`(2003). 연결은 닫아야 하며
    ///   (상태는 `Listening`으로 돌아감) 5번째 실패면 모드가 끝난다.
    /// * 통과 -> 코드는 폐기되고 SAS 대조 단계(60초 제한)로 들어간다. SAS는 PAIR_ACCEPT 직후
    ///   화면에 뜬다고 본다.
    pub fn on_pair_request(&mut self, proof_valid: bool) -> Result<(), ErrorCode> {
        if let Some(e) = self.check_timeouts() {
            return Err(e);
        }
        if self.stage != Stage::Connected {
            return Err(ErrorCode::PairNotInMode);
        }
        if self.paired_count >= MAX_DEVICES {
            self.finish(EndReason::DeviceLimit);
            return Err(ErrorCode::DeviceLimit);
        }
        if !proof_valid {
            self.failures += 1;
            if self.failures >= MAX_CODE_FAILURES {
                self.finish(EndReason::CodeAttemptsExceeded);
            } else {
                self.stage = Stage::Listening;
            }
            return Err(ErrorCode::PairCodeInvalid);
        }
        self.stage = Stage::AwaitingSas;
        self.sas_since = self.clock.now_ms();
        self.local_ok = None;
        self.peer_ok = None;
        Ok(())
    }

    /// 사용자가 PAIR_REQUEST를 거절했다(`PAIR_REJECT` 전송).
    pub fn on_user_reject(&mut self) -> ErrorCode {
        self.finish(EndReason::UserRejected);
        ErrorCode::PairRejected
    }

    fn evaluate(&mut self) -> Result<Progress, ErrorCode> {
        match (self.local_ok, self.peer_ok) {
            (Some(true), Some(true)) => {
                self.finish(EndReason::Completed);
                Ok(Progress::Completed)
            }
            _ => Ok(Progress::Continue),
        }
    }

    /// 이 기기 사용자가 "같아요/달라요"를 눌렀다. "달라요"면 `PairSasMismatch`(2005)로 즉시 중단.
    pub fn on_local_sas_decision(&mut self, same: bool) -> Result<Progress, ErrorCode> {
        if let Some(e) = self.check_timeouts() {
            return Err(e);
        }
        if self.stage != Stage::AwaitingSas {
            return Err(ErrorCode::PairNotInMode);
        }
        if !same {
            self.finish(EndReason::SasMismatch);
            return Err(ErrorCode::PairSasMismatch);
        }
        self.local_ok = Some(true);
        self.evaluate()
    }

    /// 상대의 PAIR_CONFIRM을 받았다. `signature_valid`는 상대 SPKI로 서명 대상 바이트를 검증한 결과.
    /// 상대가 `sas_ok:false`면 2005, 서명 불일치면 `AuthFailed`(2001). 둘 다 모드 종료(아무것도 저장 안 함).
    pub fn on_peer_confirm(
        &mut self,
        sas_ok: bool,
        signature_valid: bool,
    ) -> Result<Progress, ErrorCode> {
        if let Some(e) = self.check_timeouts() {
            return Err(e);
        }
        if self.stage != Stage::AwaitingSas {
            return Err(ErrorCode::PairNotInMode);
        }
        if !sas_ok {
            self.finish(EndReason::SasMismatch);
            return Err(ErrorCode::PairSasMismatch);
        }
        if !signature_valid {
            self.finish(EndReason::AuthFailed);
            return Err(ErrorCode::AuthFailed);
        }
        self.peer_ok = Some(true);
        self.evaluate()
    }

    /// 페어링 연결이 끊겼다. 증거 통과 전이면 모드는 계속(대기), 통과 후면 코드가 이미
    /// 폐기됐으므로 모드를 끝낸다.
    pub fn on_connection_closed(&mut self) {
        match self.stage {
            Stage::Connected => self.stage = Stage::Listening,
            Stage::AwaitingSas => self.finish(EndReason::ConnectionLost),
            _ => {}
        }
    }

    /// 사용자가 모드를 끄거나 페어링 화면을 벗어나거나 앱이 종료된다 -> 즉시 종료·코드 폐기.
    pub fn cancel(&mut self) {
        if !matches!(self.stage, Stage::Idle | Stage::Ended) {
            self.finish(EndReason::UserCancelled);
        }
    }
}
