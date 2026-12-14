//! 가로채기 시작 실패 이유(운영체제와 무관).

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum GrabError {
    /// 이 운영체제는 아직 지원하지 않는다(맥·리눅스).
    Unsupported,
    /// 이미 가로채기가 진행 중이다(한 번에 하나).
    AlreadyActive,
    /// 앞 창이 관리자 권한이라 입력을 볼 수 없다(우회하지 않는다).
    ForegroundElevated,
    /// 전체화면 게임·발표 모드·잠금 등.
    GameOrPresentation,
    /// 훅을 걸지 못했다(Win32 오류 번호).
    HookFailed(i32),
    ThreadFailed,
}

impl GrabError {
    /// 사용자에게 보여 줄 쉬운 말.
    pub fn message(&self) -> &'static str {
        match self {
            GrabError::Unsupported => "이 컴퓨터(운영체제)에서는 아직 지원하지 않아요.",
            GrabError::AlreadyActive => "이미 다른 곳으로 입력을 넘기는 중이에요.",
            GrabError::ForegroundElevated => {
                "앞 창이 관리자 권한이라 키보드·마우스를 넘길 수 없어요."
            }
            GrabError::GameOrPresentation => {
                "전체화면 게임·발표 중이거나 화면이 잠겨 있어 넘기지 않아요."
            }
            GrabError::HookFailed(_) => "키보드·마우스 감시를 시작하지 못했어요.",
            GrabError::ThreadFailed => "키보드·마우스 감시를 시작하지 못했어요.",
        }
    }
}
