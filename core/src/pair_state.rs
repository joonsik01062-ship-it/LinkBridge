//! 페어링 모드 상태기계(규격 4.3, 4.4, 4.7). 시계는 [`Clock`]으로 주입한다(**단조 시계 권장**).
//!
//! 이 상태기계는 "기존 기기"(페어링 모드를 켠 쪽) 관점이다. 흐름:
//! `start` -> `open_connection` -> `on_pair_request(TlsBoundKey)`(PAIR_ACCEPT+커밋 송신) ->
//! `on_code_proof`(PAIR_REVEAL의 코드 증거 결과; 통과하면 코드 소진, nonce_b 공개, SAS 표시) ->
//! `on_local_sas_decision` / `on_peer_confirm(VerifiedConfirm)` -> 완료.
//!
//! * PAIR 공개키가 TLS 인증서 키와 같은지는 [`crate::pairing::bind_pair_key`]가 확인하고 그 결과인
//!   [`TlsBoundKey`]만 넘길 수 있다. 상대의 서명은 [`crate::pairing::verify_peer_confirm`]이
//!   한 곳에서 검증하고 성공했을 때만 만들어지는 [`VerifiedConfirm`]을 `on_peer_confirm`에 넘긴다.
//!   이 구조라 `bool` 하나로 검증을 건너뛰거나 잘못 넘길 수 없다.
//! * 120초는 **코드 사용 가능 시간**이다. 코드 증거가 통과한 뒤의 SAS 확인은 60초 구간이 끝날
//!   때까지 모드 만료와 무관하게 허용된다.
//! * 시계가 시작 시각보다 뒤로 가면(역행) 안전하게 만료로 본다.

use crate::clock::Clock;
use crate::error::ErrorCode;
use crate::pairing::{Role, TlsBoundKey, VerifiedConfirm};

/// 코드 사용 가능 시간(모드 유지 시간).
pub const PAIR_MODE_MS: u64 = 120_000;
/// SAS 대조 제한 시간(코드 증거 통과 시점부터).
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
    /// PAIR_ACCEPT(커밋)를 보냈고 새 기기의 PAIR_REVEAL(nonce_a + 코드 증거) 대기.
    AwaitingReveal,
    /// 코드 증거 통과(코드 소진), nonce_b 공개, SAS 대조 중.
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
    local_ok: bool,
    peer_ok: bool,
    /// 이번 PAIR_REQUEST가 이미 등록된 기기의 교체(다시 등록)인지. 교체는 8대여도 허용하고 기기 수를 늘리지 않는다.
    replacing: bool,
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
            local_ok: false,
            peer_ok: false,
            replacing: false,
        }
    }

    /// 사용자가 페어링 모드를 켠다(새 코드가 만들어지는 시점). **꺼져 있거나(Idle) 끝난(Ended)
    /// 상태에서만** 시작할 수 있다. 모드가 살아 있는 동안(만료 전 포함)에는 `PairBusy`(2009)를
    /// 돌려주며 상태·실패 횟수·타이머를 건드리지 않는다(실패 카운터 우회 방지).
    pub fn start(&mut self) -> Result<(), ErrorCode> {
        self.check_timeouts();
        if !matches!(self.stage, Stage::Idle | Stage::Ended) {
            return Err(ErrorCode::PairBusy);
        }
        self.started_at = self.clock.now_ms();
        self.stage = Stage::Listening;
        self.end = None;
        self.failures = 0;
        self.local_ok = false;
        self.peer_ok = false;
        self.replacing = false;
        Ok(())
    }

    pub fn stage(&self) -> Stage {
        self.stage
    }

    pub fn end_reason(&self) -> Option<EndReason> {
        self.end
    }

    /// 페어링된 기기 수(완료 시 1 증가).
    pub fn paired_count(&self) -> usize {
        self.paired_count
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
    /// * 코드가 아직 쓰이지 않은 단계(Listening/Connected/AwaitingReveal)는 120초 만료.
    /// * AwaitingSas는 SAS 60초만 본다(모드 만료와 무관).
    /// * 시계가 기준 시각보다 뒤로 갔으면 만료로 본다.
    fn check_timeouts(&mut self) -> Option<ErrorCode> {
        let now = self.clock.now_ms();
        match self.stage {
            Stage::Idle | Stage::Ended => None,
            Stage::AwaitingSas => {
                let regressed = now < self.sas_since;
                if regressed || now - self.sas_since >= SAS_TIMEOUT_MS {
                    self.finish(EndReason::SasTimeout);
                    return Some(ErrorCode::PairTimeout);
                }
                None
            }
            Stage::Listening | Stage::Connected | Stage::AwaitingReveal => {
                let regressed = now < self.started_at;
                if regressed || now - self.started_at >= PAIR_MODE_MS {
                    let in_progress = self.stage != Stage::Listening;
                    self.finish(EndReason::Expired);
                    return in_progress.then_some(ErrorCode::PairTimeout);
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
            Stage::Connected | Stage::AwaitingReveal | Stage::AwaitingSas => {
                Err(ErrorCode::PairBusy)
            }
            Stage::Idle | Stage::Ended => Err(ErrorCode::PairNotInMode),
        }
    }

    /// PAIR_REQUEST를 받았고 공개키가 TLS 인증서 키와 같음이 확인됐다(`TlsBoundKey`).
    /// 기기 8대 이상이면 `DeviceLimit`(2008), 모드 종료. 통과하면 호출 측이 PAIR_ACCEPT(커밋)를
    /// 보내고 새 기기의 PAIR_REVEAL을 기다린다.
    /// (TLS 키와 다르면 `bind_pair_key`가 `AuthFailed`를 돌려주므로 이 함수에 도달하지 않는다.
    /// 호출 측은 연결을 닫고 `on_connection_closed`를 부른다. 코드 실패 횟수에는 세지 않는다.)
    pub fn on_pair_request(&mut self, key: &TlsBoundKey) -> Result<(), ErrorCode> {
        self.on_pair_request_for(key, false)
    }

    /// [`on_pair_request`](Self::on_pair_request)와 같지만, 요청한 `device_id`가 **이미 등록된 기기**
    /// (다시 등록 = 교체)이면 `replaces_existing`을 `true`로 넘긴다. 교체는 8대여도 허용하고
    /// 기기 수를 늘리지 않는다. 새 기기이고 이미 8대면 `DeviceLimit`(2008)이다(규격 4.7).
    pub fn on_pair_request_for(
        &mut self,
        _key: &TlsBoundKey,
        replaces_existing: bool,
    ) -> Result<(), ErrorCode> {
        if let Some(e) = self.check_timeouts() {
            return Err(e);
        }
        if self.stage != Stage::Connected {
            return Err(ErrorCode::PairNotInMode);
        }
        if !replaces_existing && self.paired_count >= MAX_DEVICES {
            self.finish(EndReason::DeviceLimit);
            return Err(ErrorCode::DeviceLimit);
        }
        self.replacing = replaces_existing;
        self.stage = Stage::AwaitingReveal;
        Ok(())
    }

    /// 새 기기의 PAIR_REVEAL(nonce_a + `pair_code_proof`)을 받았다. `proof_valid`는 코드 증거
    /// 검증 결과.
    ///
    /// * 증거 불일치 -> 전역 실패 횟수 +1, `PairCodeInvalid`(2003, **치명**: 연결을 닫는다).
    ///   5번째 실패면 모드 종료, 아니면 `Listening`으로 돌아간다.
    /// * 통과 -> 코드는 1회용으로 소진되고 SAS 대조 단계(60초 제한)로 들어간다. 호출 측은 이제
    ///   nonce_b를 공개(PAIR_REVEAL)하고 SAS를 화면에 띄운다.
    pub fn on_code_proof(&mut self, proof_valid: bool) -> Result<(), ErrorCode> {
        if let Some(e) = self.check_timeouts() {
            return Err(e);
        }
        if self.stage != Stage::AwaitingReveal {
            return Err(ErrorCode::PairNotInMode);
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
        self.local_ok = false;
        self.peer_ok = false;
        Ok(())
    }

    /// 사용자가 요청을 거절했다(`PAIR_REJECT` 전송, 2004). PAIR_REQUEST를 받은 뒤 SAS 단계까지
    /// (Connected/AwaitingReveal/AwaitingSas)에서만 유효하다. 그 밖의 단계에서는 상태를 바꾸지
    /// 않고 `PairNotInMode`를 돌려준다(이미 끝난 페어링의 종료 사유를 덮어쓰지 않는다).
    pub fn on_user_reject(&mut self) -> Result<(), ErrorCode> {
        self.check_timeouts();
        match self.stage {
            Stage::Connected | Stage::AwaitingReveal | Stage::AwaitingSas => {
                self.finish(EndReason::UserRejected);
                Ok(())
            }
            _ => Err(ErrorCode::PairNotInMode),
        }
    }

    fn evaluate(&mut self) -> Progress {
        if self.local_ok && self.peer_ok {
            if !self.replacing {
                self.paired_count = self.paired_count.saturating_add(1);
            }
            self.finish(EndReason::Completed);
            Progress::Completed
        } else {
            Progress::Continue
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
        self.local_ok = true;
        Ok(self.evaluate())
    }

    /// 상대의 PAIR_CONFIRM 검증 결과를 넘긴다. `verified`는
    /// [`crate::pairing::verify_peer_confirm`]의 반환값 그대로다.
    /// * `Err(PairSasMismatch)`: 상대가 "달라요" -> 2005, 모드 종료.
    /// * 그 밖의 `Err`(서명 불일치 `AuthFailed` 등): 그 오류로 모드 종료(아무것도 저장 안 함).
    /// * `Ok`: 서명자가 새 기기(`Role::New`)여야 한다(아니면 `AuthFailed`).
    pub fn on_peer_confirm(
        &mut self,
        verified: Result<VerifiedConfirm, ErrorCode>,
    ) -> Result<Progress, ErrorCode> {
        if let Some(e) = self.check_timeouts() {
            return Err(e);
        }
        if self.stage != Stage::AwaitingSas {
            return Err(ErrorCode::PairNotInMode);
        }
        match verified {
            Err(ErrorCode::PairSasMismatch) => {
                self.finish(EndReason::SasMismatch);
                Err(ErrorCode::PairSasMismatch)
            }
            Err(e) => {
                self.finish(EndReason::AuthFailed);
                Err(e)
            }
            Ok(v) if v.signer() != Role::New => {
                self.finish(EndReason::AuthFailed);
                Err(ErrorCode::AuthFailed)
            }
            Ok(_) => {
                self.peer_ok = true;
                Ok(self.evaluate())
            }
        }
    }

    /// 페어링 연결이 끊겼다. 코드 증거 통과 전이면 모드는 계속(대기), 통과 후면 코드가 이미
    /// 폐기됐으므로 모드를 끝낸다.
    pub fn on_connection_closed(&mut self) {
        match self.stage {
            Stage::Connected | Stage::AwaitingReveal => self.stage = Stage::Listening,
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
