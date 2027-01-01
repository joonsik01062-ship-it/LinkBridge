package app.linkbridge.core.relay

import app.linkbridge.core.DeviceInfo
import app.linkbridge.core.Header
import app.linkbridge.core.MsgType

/** 중계 전체 상태(화면의 '인터넷으로 연결' 카드와 서비스 알림용). */
enum class RelayPhase {
    /** 꺼져 있음: 설정이 안 끝났거나 스위치가 꺼져 있거나 서비스가 멈춤. */
    OFF,

    /** 켜져 있고 로그인 정보가 있지만 지금 중계가 필요한 기기가 없다(직접 연결이 되거나 아직 15초가 안 지남). */
    IDLE,

    /** 중계를 시작하는 중(로그인·수신 연결). */
    CONNECTING,

    /** 로그인됐고 수신 연결이 살아 있다. */
    RUNNING,

    /** 로그인이 거부됐다(비밀번호 바뀜 등). 사용자가 다시 로그인해야 한다. 직접 연결에는 영향 없음. */
    NEEDS_LOGIN,

    /** 이번 달 소형 한도에 도달해 멈췄다. */
    QUOTA,

    /** 인터넷에 연결되지 않았다. */
    NO_INTERNET,

    /** 서버가 응답하지 않는다(일시). */
    SERVER_ERROR,

    /** 로그인·요청을 너무 많이 시도해 서버가 잠시 막았다(자동으로 쉬었다가 다시 한다). */
    RATE_LIMITED,

    /** 로그인은 됐지만 이 계정에 데이터 접근 권한이 없다(보안 규칙의 계정과 다름) 또는 규칙이 쓰기를 거부했다. */
    ACCESS_DENIED,
}

enum class RelayPeerState { NONE, CONNECTING, WAITING_PEER, CONNECTED, BLOCKED }

enum class RelayPeerReason { NONE, PEER_NOT_ONLINE, EXCHANGING, NEEDS_LOGIN, QUOTA, NO_INTERNET, SERVER_ERROR, KEY_PROBLEM, ACCESS_DENIED, RATE_LIMITED, VERSION_BAD }

data class RelayPeerView(
    val deviceId: String,
    val state: RelayPeerState,
    val reason: RelayPeerReason = RelayPeerReason.NONE,
    val connectedSinceMs: Long? = null,
)

data class RelayUsageView(val month: String, val count: Long, val bytes: Long, val countLimit: Long, val bytesLimit: Long)

data class RelayStatus(
    val phase: RelayPhase,
    val peers: Map<String, RelayPeerView> = emptyMap(),
    val usage: RelayUsageView? = null,
    /** 한도에 도달했을 때 초기화 시각(다음 달 1일 00:00 KST, 에포크 ms). */
    val quotaResetAtMs: Long? = null,
) {
    companion object {
        val OFF = RelayStatus(RelayPhase.OFF)
    }
}

interface RelayListener {
    fun onStatus(status: RelayStatus) {}

    /** [peerId]와 중계로 DEVICE_INFO 교환이 끝나 연결로 올라섰다. */
    fun onPeerConnected(peerId: String, info: DeviceInfo, atWallMs: Long) {}
}

/** 중계로 받은 DEVICE_INFO 외의 소형 프레임을 넘겨받을 곳(다음 단계의 클립보드·알림 등). 없으면 버리고 inbox에서 지운다. */
fun interface RelayFrameHandler {
    fun onFrame(peerId: String, type: MsgType, header: Header, body: ByteArray)
}

/** 시간 값 모음(시험에서 줄여 쓴다). 6.9가 나오면 그 값에 맞춘다. */
data class RelayTiming(
    /** 직접 연결이 안 된 채 이만큼 지나면 릴레이를 시작한다(확정 15초). */
    val selectGraceMs: Long = 15_000,
    val presenceIntervalMs: Long = 60_000,
    val peerPollMs: Long = 30_000,
    /** 상대 presence가 이 시간 안에 갱신돼야 '신선'. */
    val presenceFreshMs: Long = 150_000,
    /** 이 간격마다 DEVICE_INFO를 다시 보낸다(소형 한도 보호: 월 30,000건). */
    val infoResendMs: Long = 1_800_000,
    /** 상대 DEVICE_INFO가 이 시간 넘게 안 오면 연결로 보지 않는다. */
    val infoTtlMs: Long = 3_600_000,
    /** 첫 DEVICE_INFO에 답이 없을 때 다시 보내는 간격(차례로, 끝나면 [infoResendMs]). */
    val infoRetryMs: List<Long> = listOf(30_000, 60_000, 120_000, 300_000),
    /** 받은 DEVICE_INFO에 답하지 않는 최소 간격(주고받기가 끝없이 이어지지 않게). */
    val infoReplyMinMs: Long = 20_000,
    val tokenMarginMs: Long = 300_000,
    val usageFlushMs: Long = 30_000,
    val usageFlushBytes: Long = 5_000_000,
    val sseReadTimeoutMs: Int = 75_000,
    val messageTtlMs: Long = 3_600_000,
    /** PAGE_HANDOFF의 중계 만료(5분)와 그 ACK의 만료(2분). */
    val handoffTtlMs: Long = 300_000,
    val handoffAckTtlMs: Long = 120_000,
    val backoffBaseMs: Long = 1_000,
    val backoffMaxMs: Long = 60_000,
    /** 수신 연결이 이만큼 이어진 뒤에 끝나야 백오프를 처음으로 되돌린다(A1). */
    val sseStableMs: Long = 30_000,
    /** 이 시간 안에 DEVICE_INFO를 주고받았다고 기억하면 세션을 다시 시작해도 바로 다시 보내지 않는다(X3). */
    val infoMemoryMs: Long = 300_000,
    /** 네트워크 실패가 연속 3회 이상이고 처음 실패 뒤 이만큼 지나면 '인터넷 없음'으로 보인다. */
    val noInternetAfterMs: Long = 60_000,
    /** 로그인 TOO_MANY 때 쉬는 최소 시간(5분). */
    val tooManyBackoffMs: Long = 300_000,
    /** 429류 요청 제한 때 백오프(시작·최대). */
    val throttleBaseMs: Long = 30_000,
    val throttleMaxMs: Long = 300_000,
    /** 큰 스냅샷 방지: inbox 키가 이 개수를 넘으면 연결 전에 하나씩 비운다(항목 최대 약 90KB x 8 < 줄 상한 2MB). */
    val drainThreshold: Int = 8,
)

/** 규칙(`firebase/database.rules.json`)과 앱이 쓰는 한도. 규칙 파일과 같은 값이어야 한다(RelayRulesTest가 대조). */
object RelayLimits {
    const val SMALL_COUNT_LIMIT = 30_000L
    const val SMALL_BYTES_LIMIT = 100_000_000L
    const val SMALL_COUNT_RULE_MAX = 33_000L
    const val SMALL_BYTES_RULE_MAX = 110_000_000L
    const val CT_MAX_CHARS = 90_000
    const val EXP_MAX_AHEAD_MS = 90_000_000L
}

enum class RelaySendResult { OK, NOT_CONNECTED, ROUTE_NOT_ALLOWED, QUOTA, NETWORK, DENIED, NO_KEY, TOO_LARGE }

/**
 * 중계(Firebase)로 주고받을 수 있는 유형 표(규격 6.6). **직접 연결 전용**은 아래 [LAN_ONLY]뿐이다: 전화·화면 영상·등록 절차·PING/PONG.
 * 작업 이어하기(PAGE_HANDOFF 0x0302, PAGE_HANDOFF_ACK 0x0303)는 10차 결정 2로 **중계 허용**이다(주소는 수십 바이트, 종단 간 암호화).
 */
object RelayRoutes {
    val LAN_ONLY: Set<MsgType> = setOf(
        MsgType.CALL_STATE, MsgType.CALL_ACTION, MsgType.CALL_DIAL,
        MsgType.SCREEN_START_REQUEST, MsgType.SCREEN_START_ACCEPT, MsgType.SCREEN_STOP, MsgType.SCREEN_STATUS, MsgType.SCREEN_DATA, MsgType.SCREEN_PART, MsgType.INPUT_EVENT,
        MsgType.LAYOUT_LIST_REQUEST, MsgType.LAYOUT_LIST, MsgType.LAYOUT_APPLY, MsgType.LAYOUT_RESULT, MsgType.LAYOUT_UNDO, // 화면 나누기: 직접 연결만
        MsgType.WEB_TABS_REQUEST, MsgType.WEB_TABS, MsgType.WEB_CMD, MsgType.WEB_RESULT, // 웹 조작(규격 2.9): 직접 연결만
        MsgType.QUICK_SEND, MsgType.QUICK_RESULT, // 빠른 전달(규격 2.11): 직접 연결만
        MsgType.AUDIO_START_REQUEST, MsgType.AUDIO_START_ACCEPT, MsgType.AUDIO_STOP, MsgType.AUDIO_DATA, MsgType.AUDIO_STATE, // 소리 넘겨받기: 직접 연결만(중계 금지)
        MsgType.VAULT_STATUS_REQUEST, MsgType.VAULT_STATUS, MsgType.VAULT_OFFER, MsgType.VAULT_WANT, MsgType.VAULT_DATA, MsgType.VAULT_RESTORE, MsgType.VAULT_RESTORE_RESULT, MsgType.VAULT_PIN, // 안전 금고(규격 2.11): 직접 연결만
        // 제작팀 B(규격 2.20): 지킴이·상태·지문 열쇠. 클립보드·주소·프로세스 이름이 오가므로 같은 Wi-Fi 직접 연결만.
        MsgType.GUARD_CMD, MsgType.GUARD_STATE, MsgType.WATCH_CMD, MsgType.WATCH_STATE, MsgType.PERF_CMD, MsgType.PERF_STATE,
        MsgType.POWER_CMD, MsgType.POWER_STATE, MsgType.RESCUE_DATA, MsgType.FOCUS_STATE, MsgType.FOCUS_CTL,
        MsgType.APPROVAL_REQUEST, MsgType.APPROVAL_DECISION, MsgType.APPROVAL_CANCEL,
        MsgType.SCHED_CMD, MsgType.SCHED_STATE, // 조건 예약(제작팀 Z): 직접 연결만
        MsgType.CMD_REQ, MsgType.CMD_STATE, // 글과 명령 실행(규격 2.21): 직접 연결만, 절대 중계 금지
        MsgType.VOICE_RUN, MsgType.VOICE_STATE, MsgType.VOICE_PIC, MsgType.VOICE_NOTE, MsgType.CLIP_PUSH, MsgType.MEDIA_REQ, MsgType.MEDIA_RES, // 말로 조작·복사한 글·사진 보기: 직접 연결만, 절대 중계 금지
        MsgType.CAPSULE_CMD, MsgType.CAPSULE_STATE, // 작업 바통·타임캡슐·동작 녹화(제작팀 D, 0x1101~0x11FF): 직접 연결만
        MsgType.UNI_START, MsgType.UNI_ACCEPT, MsgType.UNI_FOCUS, MsgType.UNI_STATE, MsgType.UNI_BEAT, MsgType.UNI_STOP, MsgType.UNI_CLIP, // 통합 입력(규격 2.11): 직접 연결만
        MsgType.STANDBY_STATE, MsgType.STANDBY_CMD, MsgType.SCREEN_ACK, // 대기 모드(MAC 주소 포함)·화면 수신확인: 직접 연결만
        MsgType.FIND_REQ, MsgType.FIND_RES, MsgType.SNAP_REQ, MsgType.SNAP_RES, MsgType.BLOB_REQ, MsgType.BLOB_RES, // 내 자료 찾기·화면 조준(규격 2.21): 직접 연결만
        MsgType.SCREEN_CURSOR, MsgType.SCREEN_CLOCK_PING, MsgType.SCREEN_CLOCK_PONG, MsgType.SCREEN_FRAME_TIMING, // 화면 지연 줄이기(규격 2.40): 직접 연결만
        // 완성 라운드(규격 2.30~2.34): 큰 파일·금고 관리·동작 묶음은 직접 연결만. SUMMON_REQ/RES(2.35)만 중계 허용(종단 암호화·작은 자료·지문 서명).
        MsgType.BIG_REQ, MsgType.BIG_RES, MsgType.BIG_PUSH, MsgType.VAULT_ADMIN, MsgType.VAULT_ADMIN_RES, MsgType.MACRO_CMD, MsgType.MACRO_STATE,
        MsgType.PAIR_REQUEST, MsgType.PAIR_ACCEPT, MsgType.PAIR_REJECT, MsgType.PAIR_CONFIRM, MsgType.PAIR_REVEAL, MsgType.RELAY_KEY,
        MsgType.PING, MsgType.PONG, // 6.9 방침: 중계에서는 PING 금지
    )

    fun allowed(t: MsgType): Boolean = t !in LAN_ONLY
}
