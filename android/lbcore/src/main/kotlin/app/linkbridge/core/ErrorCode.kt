package app.linkbridge.core

/**
 * 규격 7장 오류 코드와 부록 D 사용자 문구.
 * 값은 core/tests/vectors/error_codes.json 과 같아야 한다(ErrorCodesTest가 검사).
 * 화면에는 코드 숫자를 보여 주지 않고 [userMessage]만 쓴다.
 */
enum class ErrorCode(val code: Int, val fatal: Boolean, val userMessage: String) {
    ERR_BAD_MAGIC(1001, true, "상대 앱과 통신 형식이 맞지 않았어요. 두 기기 모두 최신 앱인지 확인해 보세요."),
    ERR_VERSION_UNSUPPORTED(1002, true, "상대 앱 버전이 너무 달라 연결할 수 없어요. 두 기기의 앱을 모두 업데이트해 주세요."),
    ERR_FRAME_TOO_LARGE(1003, true, "이상한 데이터가 들어와 연결을 끊었어요. 잠시 후 다시 연결해 보세요."),
    ERR_MALFORMED(1004, false, "상대 앱과 통신 형식이 맞지 않았어요. 두 기기 모두 최신 앱인지 확인해 보세요."),
    ERR_UNKNOWN_TYPE(1005, false, "상대 앱이 아직 지원하지 않는 기능이에요. 상대 앱을 업데이트해 주세요."),
    ERR_MISSING_FIELD(1006, false, "상대 앱과 통신 형식이 맞지 않았어요. 두 기기 모두 최신 앱인지 확인해 보세요."),
    ERR_REQUEST_ID_REUSED(1007, false, "같은 요청이 두 번 들어와 무시했어요. 별도 조치는 필요 없어요."),
    ERR_RATE_LIMITED(1008, false, "요청이 너무 많아요. 잠시 후 다시 시도해 주세요."),
    ERR_PRE_AUTH_TYPE(1009, true, "이상한 데이터가 들어와 연결을 끊었어요. 잠시 후 다시 연결해 보세요."),
    ERR_TIMEOUT(1010, true, "연결이 너무 느려 끊겼어요. Wi-Fi 상태를 확인하고 다시 연결해 보세요."),
    ERR_CLOCK_SKEW(1011, false, "두 기기의 시계가 1분 넘게 달라요. 날짜·시간을 자동으로 맞추고 다시 시도해 주세요."),
    ERR_AUTH_FAILED(2001, true, "상대 기기를 확인하지 못했어요. 설정에서 이 기기를 지우고 다시 폰 연결을 해 주세요."),
    ERR_NOT_PAIRED(2002, true, "상대가 연결을 해제했어요. 계속 쓰려면 다시 폰 연결을 해 주세요."),
    ERR_PAIR_CODE_INVALID(2003, true, "코드가 맞지 않아요. 상대 화면의 코드를 다시 확인해 입력해 주세요."),
    ERR_PAIR_REJECTED(2004, true, "상대가 연결을 거절했어요. 상대 기기에서 '허용'을 누른 뒤 다시 시도해 주세요."),
    ERR_PAIR_SAS_MISMATCH(2005, true, "숫자가 달라서 연결을 취소했어요. 주변에 낯선 기기가 없는지 보고 처음부터 다시 해 주세요."),
    ERR_PAIR_TIMEOUT(2006, true, "시간이 지나 폰 연결이 끝났어요. 맥에서 '폰 연결'을 다시 눌러 새로 시작해 주세요."),
    ERR_PAIR_NOT_IN_MODE(2007, true, "상대가 아직 폰 연결을 기다리고 있지 않아요. 상대 기기에서 '폰 연결'을 먼저 눌러 주세요."),
    ERR_DEVICE_LIMIT(2008, true, "연결할 수 있는 기기는 8대까지예요. 안 쓰는 기기를 목록에서 지우고 다시 시도해 주세요."),
    ERR_PAIR_BUSY(2009, true, "다른 기기가 이미 연결 중이에요. 잠시 후 다시 시도해 주세요."),
    ERR_TRANSFER_UNKNOWN(3001, false, "이미 끝났거나 취소된 전송이에요. 필요하면 파일을 다시 보내 주세요."),
    ERR_TRANSFER_REJECTED(3002, false, "상대가 파일 받기를 거절했어요. 상대에게 받을 수 있는지 물어봐 주세요."),
    ERR_INTEGRITY(3003, false, "파일이 전송 중 손상됐어요. 같은 파일을 다시 보내 주세요."),
    ERR_RESUME_MISMATCH(3004, false, "이어 보내기를 할 수 없어요(파일이 바뀜). 처음부터 다시 보내 주세요."),
    ERR_DISK_FULL(3005, false, "저장 공간이 부족해요. 공간을 비우고 '이어 받기'를 눌러 주세요."),
    ERR_FILE_UNREADABLE(3006, false, "보내려는 파일을 읽을 수 없어요. 파일이 아직 있는지 확인하고 다시 선택해 주세요."),
    ERR_TOO_MANY_TRANSFERS(3007, false, "한 번에 보낼 수 있는 파일이 많아요. 진행 중인 전송이 끝난 뒤 다시 보내 주세요."),
    ERR_INVALID_FILENAME(3008, false, "파일 이름이 안전하지 않아 받지 않았어요. 보내는 쪽에서 이름을 바꿔 다시 보내 주세요."),
    ERR_CHUNK_OUT_OF_RANGE(3009, false, "전송 정보가 맞지 않아 취소했어요. 파일을 다시 선택해 처음부터 보내 주세요."),
    ERR_WINDOW_EXCEEDED(3010, false, "전송 정보가 맞지 않아 취소했어요. 파일을 다시 선택해 처음부터 보내 주세요."),
    ERR_INCONSISTENT_OFFER(3011, false, "전송 정보가 맞지 않아 취소했어요. 파일을 다시 선택해 처음부터 보내 주세요."),
    ERR_FOLDER_LIMIT(3012, false, "폴더가 너무 크거나 깊어서 보낼 수 없어요. 폴더를 나누거나 압축해서 보내 주세요."),
    ERR_ROUTE_NOT_ALLOWED(4001, false, "이 기능은 같은 Wi-Fi에서만 쓸 수 있어요. 두 기기를 같은 Wi-Fi에 연결해 주세요."),
    ERR_RELAY_QUOTA(4002, false, "이번 달 인터넷으로 보내기 사용량을 다 썼어요. {N}일 뒤({날짜}, 한국 시간)에 다시 쓸 수 있어요. 급하면 같은 Wi-Fi로 보내 주세요."),
    ERR_RELAY_SIZE_LIMIT(4003, false, "인터넷으로는 2GB까지만 보낼 수 있어요. 같은 Wi-Fi로 보내거나 파일을 나눠 보내 주세요."),
    ERR_RELAY_UNAVAILABLE(4004, false, "인터넷으로 보내는 서버에 연결하지 못했어요. 인터넷 연결을 확인하고 잠시 뒤 다시 시도해 주세요."),
    ERR_PEER_OFFLINE(4005, false, "상대 기기가 꺼져 있어요. 상대 앱을 켜면 이어서 보낼게요. 기다리지 않으려면 '취소'를 눌러 주세요."),
    ERR_RELAY_KEY_MISSING(4006, false, "인터넷으로 보내는 데 쓸 보안 키가 없어요. 두 기기를 같은 Wi-Fi에서 다시 폰 연결해 주세요."),
    ERR_PEER_REVOKED(4007, false, "상대가 연결을 해제했어요. 계속 쓰려면 다시 폰 연결을 해 주세요."),
    ERR_PERMISSION_DENIED(5001, false, "필요한 권한이 꺼져 있어요. 설정에서 '{권한 이름}' 권한을 켜 주세요."),
    ERR_FEATURE_DISABLED(5002, false, "상대 기기에서 이 기능이 꺼져 있어요. 상대 앱 설정에서 켜 주세요."),
    ERR_FEATURE_UNSUPPORTED(5003, false, "상대 앱이 이 기능을 지원하지 않아요. 상대 앱을 업데이트해 주세요."),
    ERR_USER_DECLINED(5004, false, "상대가 요청을 허용하지 않았어요. 필요하면 상대 화면의 허용 창에서 '허용'을 눌러 주세요."),
    ERR_INTERNAL(9001, false, "예상치 못한 문제가 생겼어요. 앱을 다시 켜 보고, 계속되면 설정의 '로그 내보내기'로 알려 주세요.");

    companion object {
        /** 4002 중에서 소형 메시지(알림·클립보드 등) 한도 문구(부록 D). */
        const val RELAY_QUOTA_SMALL_MESSAGE: String =
            "이번 달 인터넷으로 보내는 알림·메시지 한도를 다 썼어요. {N}일 뒤 다시 쓸 수 있어요. 지금은 같은 Wi-Fi에서만 동작해요."

        fun fromCode(code: Int): ErrorCode? = entries.firstOrNull { it.code == code }
    }
}
