//! 오류 코드 (규격 7장)와 사용자 문구 (부록 D).

/// 규격 7장의 오류 코드. 숫자 값은 `ERROR.code`와 같다.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[repr(u16)]
pub enum ErrorCode {
    BadMagic = 1001,
    VersionUnsupported = 1002,
    FrameTooLarge = 1003,
    Malformed = 1004,
    UnknownType = 1005,
    MissingField = 1006,
    RequestIdReused = 1007,
    RateLimited = 1008,
    PreAuthType = 1009,
    Timeout = 1010,
    ClockSkew = 1011,
    AuthFailed = 2001,
    NotPaired = 2002,
    PairCodeInvalid = 2003,
    PairRejected = 2004,
    PairSasMismatch = 2005,
    PairTimeout = 2006,
    PairNotInMode = 2007,
    DeviceLimit = 2008,
    PairBusy = 2009,
    TransferUnknown = 3001,
    TransferRejected = 3002,
    Integrity = 3003,
    ResumeMismatch = 3004,
    DiskFull = 3005,
    FileUnreadable = 3006,
    TooManyTransfers = 3007,
    InvalidFilename = 3008,
    ChunkOutOfRange = 3009,
    WindowExceeded = 3010,
    InconsistentOffer = 3011,
    FolderLimit = 3012,
    RouteNotAllowed = 4001,
    RelayQuota = 4002,
    RelaySizeLimit = 4003,
    RelayUnavailable = 4004,
    PeerOffline = 4005,
    RelayKeyMissing = 4006,
    PeerRevoked = 4007,
    PermissionDenied = 5001,
    FeatureDisabled = 5002,
    FeatureUnsupported = 5003,
    UserDeclined = 5004,
    Internal = 9001,
}

impl ErrorCode {
    /// 규격 7장의 모든 코드.
    pub const ALL: [ErrorCode; 44] = [
        ErrorCode::BadMagic,
        ErrorCode::VersionUnsupported,
        ErrorCode::FrameTooLarge,
        ErrorCode::Malformed,
        ErrorCode::UnknownType,
        ErrorCode::MissingField,
        ErrorCode::RequestIdReused,
        ErrorCode::RateLimited,
        ErrorCode::PreAuthType,
        ErrorCode::Timeout,
        ErrorCode::ClockSkew,
        ErrorCode::AuthFailed,
        ErrorCode::NotPaired,
        ErrorCode::PairCodeInvalid,
        ErrorCode::PairRejected,
        ErrorCode::PairSasMismatch,
        ErrorCode::PairTimeout,
        ErrorCode::PairNotInMode,
        ErrorCode::DeviceLimit,
        ErrorCode::PairBusy,
        ErrorCode::TransferUnknown,
        ErrorCode::TransferRejected,
        ErrorCode::Integrity,
        ErrorCode::ResumeMismatch,
        ErrorCode::DiskFull,
        ErrorCode::FileUnreadable,
        ErrorCode::TooManyTransfers,
        ErrorCode::InvalidFilename,
        ErrorCode::ChunkOutOfRange,
        ErrorCode::WindowExceeded,
        ErrorCode::InconsistentOffer,
        ErrorCode::FolderLimit,
        ErrorCode::RouteNotAllowed,
        ErrorCode::RelayQuota,
        ErrorCode::RelaySizeLimit,
        ErrorCode::RelayUnavailable,
        ErrorCode::PeerOffline,
        ErrorCode::RelayKeyMissing,
        ErrorCode::PeerRevoked,
        ErrorCode::PermissionDenied,
        ErrorCode::FeatureDisabled,
        ErrorCode::FeatureUnsupported,
        ErrorCode::UserDeclined,
        ErrorCode::Internal,
    ];

    pub fn code(self) -> u16 {
        self as u16
    }

    pub fn from_code(code: u16) -> Option<ErrorCode> {
        Self::ALL.iter().copied().find(|c| c.code() == code)
    }

    /// `ERR_...` 형태의 이름.
    pub fn name(self) -> &'static str {
        use ErrorCode::*;
        match self {
            BadMagic => "ERR_BAD_MAGIC",
            VersionUnsupported => "ERR_VERSION_UNSUPPORTED",
            FrameTooLarge => "ERR_FRAME_TOO_LARGE",
            Malformed => "ERR_MALFORMED",
            UnknownType => "ERR_UNKNOWN_TYPE",
            MissingField => "ERR_MISSING_FIELD",
            RequestIdReused => "ERR_REQUEST_ID_REUSED",
            RateLimited => "ERR_RATE_LIMITED",
            PreAuthType => "ERR_PRE_AUTH_TYPE",
            Timeout => "ERR_TIMEOUT",
            ClockSkew => "ERR_CLOCK_SKEW",
            AuthFailed => "ERR_AUTH_FAILED",
            NotPaired => "ERR_NOT_PAIRED",
            PairCodeInvalid => "ERR_PAIR_CODE_INVALID",
            PairRejected => "ERR_PAIR_REJECTED",
            PairSasMismatch => "ERR_PAIR_SAS_MISMATCH",
            PairTimeout => "ERR_PAIR_TIMEOUT",
            PairNotInMode => "ERR_PAIR_NOT_IN_MODE",
            DeviceLimit => "ERR_DEVICE_LIMIT",
            PairBusy => "ERR_PAIR_BUSY",
            TransferUnknown => "ERR_TRANSFER_UNKNOWN",
            TransferRejected => "ERR_TRANSFER_REJECTED",
            Integrity => "ERR_INTEGRITY",
            ResumeMismatch => "ERR_RESUME_MISMATCH",
            DiskFull => "ERR_DISK_FULL",
            FileUnreadable => "ERR_FILE_UNREADABLE",
            TooManyTransfers => "ERR_TOO_MANY_TRANSFERS",
            InvalidFilename => "ERR_INVALID_FILENAME",
            ChunkOutOfRange => "ERR_CHUNK_OUT_OF_RANGE",
            WindowExceeded => "ERR_WINDOW_EXCEEDED",
            InconsistentOffer => "ERR_INCONSISTENT_OFFER",
            FolderLimit => "ERR_FOLDER_LIMIT",
            RouteNotAllowed => "ERR_ROUTE_NOT_ALLOWED",
            RelayQuota => "ERR_RELAY_QUOTA",
            RelaySizeLimit => "ERR_RELAY_SIZE_LIMIT",
            RelayUnavailable => "ERR_RELAY_UNAVAILABLE",
            PeerOffline => "ERR_PEER_OFFLINE",
            RelayKeyMissing => "ERR_RELAY_KEY_MISSING",
            PeerRevoked => "ERR_PEER_REVOKED",
            PermissionDenied => "ERR_PERMISSION_DENIED",
            FeatureDisabled => "ERR_FEATURE_DISABLED",
            FeatureUnsupported => "ERR_FEATURE_UNSUPPORTED",
            UserDeclined => "ERR_USER_DECLINED",
            Internal => "ERR_INTERNAL",
        }
    }

    /// 7장 표의 "치명적" 열.
    pub fn is_fatal(self) -> bool {
        use ErrorCode::*;
        matches!(
            self,
            BadMagic
                | VersionUnsupported
                | FrameTooLarge
                | PreAuthType
                | Timeout
                | AuthFailed
                | NotPaired
                | PairCodeInvalid
                | PairRejected
                | PairSasMismatch
                | PairTimeout
                | PairNotInMode
                | DeviceLimit
                | PairBusy
        )
    }

    /// 부록 D 사용자 문구. `4002`는 파일 중계(기본) 문구이며 소형 메시지용은
    /// [`ErrorCode::user_message_relay_small`]. `{N}`, `{날짜}`, `{권한 이름}` 자리표시자는
    /// 호출 측이 채운다.
    pub fn user_message(self) -> &'static str {
        use ErrorCode::*;
        match self {
            BadMagic | Malformed | MissingField => "상대 앱과 통신 형식이 맞지 않았어요. 두 기기 모두 최신 앱인지 확인해 보세요.",
            VersionUnsupported => "상대 앱 버전이 너무 달라 연결할 수 없어요. 두 기기의 앱을 모두 업데이트해 주세요.",
            FrameTooLarge | PreAuthType => "이상한 데이터가 들어와 연결을 끊었어요. 잠시 후 다시 연결해 보세요.",
            UnknownType => "상대 앱이 아직 지원하지 않는 기능이에요. 상대 앱을 업데이트해 주세요.",
            RequestIdReused => "같은 요청이 두 번 들어와 무시했어요. 별도 조치는 필요 없어요.",
            RateLimited => "요청이 너무 많아요. 잠시 후 다시 시도해 주세요.",
            Timeout => "연결이 너무 느려 끊겼어요. Wi-Fi 상태를 확인하고 다시 연결해 보세요.",
            ClockSkew => "두 기기의 시계가 1분 넘게 달라요. 날짜·시간을 자동으로 맞추고 다시 시도해 주세요.",
            AuthFailed => "상대 기기를 확인하지 못했어요. 설정에서 이 기기를 지우고 다시 폰 연결을 해 주세요.",
            NotPaired | PeerRevoked => "상대가 연결을 해제했어요. 계속 쓰려면 다시 폰 연결을 해 주세요.",
            PairCodeInvalid => "코드가 맞지 않아요. 상대 화면의 코드를 다시 확인해 입력해 주세요.",
            PairRejected => "상대가 연결을 거절했어요. 상대 기기에서 '허용'을 누른 뒤 다시 시도해 주세요.",
            PairSasMismatch => "숫자가 달라서 연결을 취소했어요. 주변에 낯선 기기가 없는지 보고 처음부터 다시 해 주세요.",
            PairTimeout => "시간이 지나 폰 연결이 끝났어요. 맥에서 '폰 연결'을 다시 눌러 새로 시작해 주세요.",
            PairNotInMode => "상대가 아직 폰 연결을 기다리고 있지 않아요. 상대 기기에서 '폰 연결'을 먼저 눌러 주세요.",
            DeviceLimit => "연결할 수 있는 기기는 8대까지예요. 안 쓰는 기기를 목록에서 지우고 다시 시도해 주세요.",
            PairBusy => "다른 기기가 이미 연결 중이에요. 잠시 후 다시 시도해 주세요.",
            TransferUnknown => "이미 끝났거나 취소된 전송이에요. 필요하면 파일을 다시 보내 주세요.",
            TransferRejected => "상대가 파일 받기를 거절했어요. 상대에게 받을 수 있는지 물어봐 주세요.",
            Integrity => "파일이 전송 중 손상됐어요. 같은 파일을 다시 보내 주세요.",
            ResumeMismatch => "이어 보내기를 할 수 없어요(파일이 바뀜). 처음부터 다시 보내 주세요.",
            DiskFull => "저장 공간이 부족해요. 공간을 비우고 '이어 받기'를 눌러 주세요.",
            FileUnreadable => "보내려는 파일을 읽을 수 없어요. 파일이 아직 있는지 확인하고 다시 선택해 주세요.",
            TooManyTransfers => "한 번에 보낼 수 있는 파일이 많아요. 진행 중인 전송이 끝난 뒤 다시 보내 주세요.",
            InvalidFilename => "파일 이름이 안전하지 않아 받지 않았어요. 보내는 쪽에서 이름을 바꿔 다시 보내 주세요.",
            ChunkOutOfRange | WindowExceeded | InconsistentOffer => "전송 정보가 맞지 않아 취소했어요. 파일을 다시 선택해 처음부터 보내 주세요.",
            FolderLimit => "폴더가 너무 크거나 깊어서 보낼 수 없어요. 폴더를 나누거나 압축해서 보내 주세요.",
            RouteNotAllowed => "이 기능은 같은 Wi-Fi에서만 쓸 수 있어요. 두 기기를 같은 Wi-Fi에 연결해 주세요.",
            RelayQuota => "이번 달 인터넷으로 보내기 사용량을 다 썼어요. {N}일 뒤({날짜}, 한국 시간)에 다시 쓸 수 있어요. 급하면 같은 Wi-Fi로 보내 주세요.",
            RelaySizeLimit => "인터넷으로는 2GB까지만 보낼 수 있어요. 같은 Wi-Fi로 보내거나 파일을 나눠 보내 주세요.",
            RelayUnavailable => "인터넷으로 보내는 서버에 연결하지 못했어요. 인터넷 연결을 확인하고 잠시 뒤 다시 시도해 주세요.",
            PeerOffline => "상대 기기가 꺼져 있어요. 상대 앱을 켜면 이어서 보낼게요. 기다리지 않으려면 '취소'를 눌러 주세요.",
            RelayKeyMissing => "인터넷으로 보내는 데 쓸 보안 키가 없어요. 두 기기를 같은 Wi-Fi에서 다시 폰 연결해 주세요.",
            PermissionDenied => "필요한 권한이 꺼져 있어요. 설정에서 '{권한 이름}' 권한을 켜 주세요.",
            FeatureDisabled => "상대 기기에서 이 기능이 꺼져 있어요. 상대 앱 설정에서 켜 주세요.",
            FeatureUnsupported => "상대 앱이 이 기능을 지원하지 않아요. 상대 앱을 업데이트해 주세요.",
            UserDeclined => "상대가 요청을 허용하지 않았어요. 필요하면 상대 화면의 허용 창에서 '허용'을 눌러 주세요.",
            Internal => "예상치 못한 문제가 생겼어요. 앱을 다시 켜 보고, 계속되면 설정의 '로그 내보내기'로 알려 주세요.",
        }
    }

    /// 4002 중 소형 메시지(`details.scope = "small"`) 문구.
    pub fn user_message_relay_small() -> &'static str {
        "이번 달 인터넷으로 보내는 알림·메시지 한도를 다 썼어요. {N}일 뒤 다시 쓸 수 있어요. 지금은 같은 Wi-Fi에서만 동작해요."
    }
}

impl std::fmt::Display for ErrorCode {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}({})", self.name(), self.code())
    }
}

impl std::error::Error for ErrorCode {}
