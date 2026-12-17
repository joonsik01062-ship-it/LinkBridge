package app.linkbridge.core.link

import app.linkbridge.core.ErrorCode
import java.util.Random

/**
 * 상시 연결(`lb/1`)의 공용 정의. JVM 순수 코드이고 안드로이드 API를 쓰지 않는다.
 * 시간은 모두 [LinkClock]으로 읽어 시험에서 가짜 시계로 바꿔 끼울 수 있다.
 */

/**
 * 단조 시계(ms). 안드로이드 앱은 `LinkClock { SystemClock.elapsedRealtime() }`를 넣는다(깊은 잠 동안에도 흐른다. JVM의
 * `System.nanoTime`은 잠든 동안 멈출 수 있어 깨어난 직후 죽은 연결을 늦게 알아챈다). [SYSTEM]은 JVM 시험·기본값이다.
 */
fun interface LinkClock {
    fun nowMs(): Long

    companion object {
        val SYSTEM = LinkClock { System.nanoTime() / 1_000_000 }
    }
}

/** 규격 2.2·11.5: PING 간격과 끊김 판정 시간. */
data class PingPolicy(val intervalMs: Long, val timeoutMs: Long) {
    companion object {
        /** 화면 켜짐·충전 중 등 평상시: 15초마다 PING, 45초 응답 없으면 끊김. */
        val ACTIVE = PingPolicy(15_000, 45_000)

        /** 화면 꺼짐·Doze: 간격 60초 이상, 끊김 판정은 비례(3배). */
        val IDLE = PingPolicy(60_000, 180_000)
    }
}

/** 읽기·쓰기 제한 시간(규격 1.4 초기값). 시험에서 줄여 쓴다. */
data class LinkTimeouts(
    val connectMs: Int = 10_000,
    val handshakeMs: Int = 10_000,
    /** 인증 전: 헤더 34바이트를 다 받는 제한. */
    val preAuthHeaderMs: Long = 5_000,
    /** 인증 전: 본문을 다 받는 제한. */
    val preAuthBodyMs: Long = 10_000,
    /** 인증 전: 프레임이 없는 유휴 제한(첫 프레임과 DEVICE_INFO까지). */
    val preAuthIdleMs: Long = 30_000,
    /** 인증 후: 헤더가 시작된 뒤 본문 완료 제한. */
    val frameMs: Long = 30_000,
    /** 보낸 UNPAIR의 ACK를 기다리는 시간(규격 4.7-10: 10초). */
    val unpairAckMs: Long = 10_000,
    /** 쓰기가 이 시간 넘게 끝나지 않는 연결은 tick 스레드가 닫는다(상대가 읽지 않아 TCP 버퍼가 찬 경우). */
    val writeMs: Long = 30_000,
    /** 읽기 깨우기 간격의 상한(가짜 시계 시험은 작게). */
    val pollMaxMs: Long = 2_000,
)

/** 지수 백오프(1s, 2s, 4s ... 최대 60s, 지터 ±20%). */
class BackoffPolicy(
    private val baseMs: Long = 1_000,
    private val maxMs: Long = 60_000,
    private val jitter: Double = 0.2,
    private val random: Random = Random(),
) {
    /** [failures]는 지금까지 연속 실패 횟수(첫 재시도 전 = 1). */
    fun delayMs(failures: Int): Long {
        val n = (failures - 1).coerceIn(0, 20)
        val raw = minOf(maxMs, baseMs shl n)
        if (jitter <= 0.0) return raw
        val f = 1.0 + (random.nextDouble() * 2 - 1) * jitter
        return (raw * f).toLong().coerceAtLeast(1)
    }
}

/**
 * 누가 먼저 거는가(규격 3.3 확정): `device_id`(UUID 원시 16바이트)를 사전식으로 비교해 **작은 쪽이 상대를 발견하는 즉시** 걸고,
 * 큰 쪽은 상대를 알고 있는데 연결이 [graceMs](`dial_grace`, 10초) 동안 성립하지 않을 때만 자기도 건다. 동시 연결은 4.6의 5번을 따른다.
 */
fun interface DialRule {
    /** [waitedMs]: 상대 주소를 알고 있는데 연결이 없는 채로 지난 시간. */
    fun shouldDial(myId: String, peerId: String, waitedMs: Long): Boolean

    companion object {
        fun smallerIdFirst(graceMs: Long = 10_000) = DialRule { my, peer, waited ->
            idLess(my, peer) || waited >= graceMs
        }
    }
}

/** 두 UUID 문자열을 원시 16바이트 사전식(부호 없음)으로 비교해 [a]가 더 작은지. 형식이 틀리면 문자열 비교로 대신한다. */
fun idLess(a: String, b: String): Boolean {
    val x = runCatching { app.linkbridge.core.Bytes.uuidToBytes(a) }.getOrNull()
    val y = runCatching { app.linkbridge.core.Bytes.uuidToBytes(b) }.getOrNull()
    if (x == null || y == null) return a.lowercase() < b.lowercase()
    for (i in 0 until minOf(x.size, y.size)) {
        val d = (x[i].toInt() and 0xff) - (y[i].toInt() and 0xff)
        if (d != 0) return d < 0
    }
    return false
}

/**
 * PING 간격·끊김 판단(규격 4.6-6, Rust `Heartbeat`와 같다). 미응답 PING은 하나만 추적하고, 상대 PING 사이 간격이 30초 이상이면
 * 그 간격(최대 120초)을 따르고 끊김 판단은 간격의 3배(최대 360초)로 늘린다. 첫 PING은 DEVICE_INFO 교환 직후 곧바로 보낸다.
 * 끊김: 마지막 수신이 판단 시간을 넘었거나, 보낸 PING의 응답이 판단 시간을 넘게 없다(다른 프레임이 와도 PONG이 없으면 끊는다).
 */
class Heartbeat(nowMs: Long, private var baseMs: Long, private var deadMs: Long) {
    private var lastRxMs = nowMs
    private var lastPingMs: Long? = null
    private var outNonce: String? = null
    private var outRid: ULong = 0u
    private var outSentMs = 0L
    private var lastPeerPingMs: Long? = null
    private var peerGapMs: Long? = null

    /** 화면 켜짐/꺼짐으로 정책이 바뀌면 불러 준다. */
    fun setPolicy(p: PingPolicy) { baseMs = p.intervalMs; deadMs = p.timeoutMs }

    val intervalMs: Long get() = peerGapMs?.coerceIn(baseMs, maxOf(SLOW_GAP_MAX_MS, baseMs)) ?: baseMs

    val deadAfterMs: Long
        get() = if (peerGapMs != null) (intervalMs * 3).coerceAtLeast(deadMs).coerceAtMost(maxOf(DEAD_CAP_MS, deadMs)) else deadMs

    val hasOutstanding: Boolean get() = outNonce != null

    fun onRx(nowMs: Long) { lastRxMs = nowMs }

    fun onPeerPing(nowMs: Long) {
        lastPeerPingMs?.let { prev -> val gap = nowMs - prev; peerGapMs = if (gap >= SLOW_GAP_MIN_MS) gap else null }
        lastPeerPingMs = nowMs
    }

    fun pingDue(nowMs: Long): Boolean {
        if (outNonce != null) return false
        val t = lastPingMs ?: return true
        return nowMs - t >= intervalMs
    }

    fun onPingSent(nowMs: Long, nonce: String, rid: ULong) {
        lastPingMs = nowMs; outNonce = nonce; outRid = rid; outSentMs = nowMs
    }

    /** 우리가 보낸 PING에 대한 올바른 PONG이면 true(RTT는 [rttMs]). */
    fun onPong(nonce: String, inReplyTo: ULong, nowMs: Long): Long? {
        if (outNonce != nonce || outRid != inReplyTo) return null
        outNonce = null
        return nowMs - outSentMs
    }

    fun isDead(nowMs: Long): Boolean {
        val dead = deadAfterMs
        if (nowMs - lastRxMs >= dead) return true
        return outNonce != null && nowMs - outSentMs >= dead
    }

    /** 다음에 깨어나야 할 때까지 남은 시간(ms, 최소 1). */
    fun nextWakeMs(nowMs: Long): Long {
        val toPing = if (outNonce != null) Long.MAX_VALUE else (lastPingMs?.let { it + intervalMs - nowMs } ?: 0L)
        val toDead = minOf(lastRxMs + deadAfterMs, if (outNonce != null) outSentMs + deadAfterMs else Long.MAX_VALUE) - nowMs
        return maxOf(1, minOf(toPing, toDead))
    }

    companion object {
        const val SLOW_GAP_MIN_MS = 30_000L
        const val SLOW_GAP_MAX_MS = 120_000L
        const val DEAD_CAP_MS = 360_000L
    }
}

/** 같은 기기와 연결이 둘이 됐을 때 남길 쪽. */
enum class Winner { OLD, NEW }

/**
 * 기본은 **새 연결 우선**(규격 4.6-5). 단 두 연결이 사실상 동시에 만들어졌고(오래된 연결이 만들어진 지 [windowMs] 안)
 * 건 쪽이 서로 다르면, 양쪽이 같은 연결을 남기도록 **device_id가 작은 쪽이 건 연결**을 남긴다(서로 상대 연결을 닫아 둘 다 사라지는 것을
 * 막는다). `*DialerLow`는 그 연결을 건 쪽이 device_id가 작은 기기인지다(양쪽이 같은 값을 계산한다).
 * 노트북 쪽 `desktop/lb-net/src/link.rs`의 `duplicate_winner`와 같은 규칙이다.
 */
fun duplicateWinner(oldAgeMs: Long, oldDialerLow: Boolean, newDialerLow: Boolean, windowMs: Long): Winner =
    if (oldAgeMs < windowMs && oldDialerLow != newDialerLow) {
        if (oldDialerLow) Winner.OLD else Winner.NEW
    } else {
        Winner.NEW
    }

/** 한 연결이 끝난 이유. */
enum class EndKind {
    /** 이쪽이 닫음(BYE 전송). */
    LOCAL_CLOSE,

    /** 상대가 BYE로 끝냄. */
    PEER_BYE,

    /** 상대가 치명적 ERROR를 보냄. */
    PEER_ERROR,

    /** PING 응답이 없어 끊김으로 판단. */
    PING_TIMEOUT,

    /** 인증 전 제한 시간(첫 프레임·DEVICE_INFO) 초과. */
    HANDSHAKE_TIMEOUT,

    /** 소켓 오류·EOF. */
    IO,

    /** 프레임 규칙 위반(이쪽이 ERROR를 보내고 끊음). */
    PROTOCOL,

    /** 상대의 UNPAIR를 처리하고 ACK를 보냈다(이 기기의 등록이 지워짐). */
    UNPAIRED_BY_PEER,

    /** 이미 해제를 받은 기기의 재전송 UNPAIR에 ACK만 하고 닫았다(규격 4.7-9). */
    ACKED_ONLY,

    /** 보류 중이던 UNPAIR를 전달해 ACK를 받음. */
    UNPAIR_DELIVERED,

    /** 같은 상대의 더 새 연결이 생겨 이 연결을 닫음. */
    REPLACED,
}

class LinkEnd(
    val kind: EndKind,
    val code: ErrorCode? = null,
    /** 상대 BYE의 `reason`(있을 때). */
    val peerReason: String? = null,
    val detail: String? = null,
    /** [EndKind.UNPAIRED_BY_PEER]일 때 UNPAIR를 어떻게 처리했는지. */
    val unpair: app.linkbridge.core.link.ReceivedUnpair? = null,
) {
    override fun toString() = "LinkEnd($kind, code=${code?.code}, reason=$peerReason, ${detail ?: ""})"
}

/** 화면에 보이는 연결 상태(규격 11.1을 폰 화면용 3종 + 꺼짐으로 줄임). */
enum class LinkState { OFF, NOT_FOUND, CONNECTING, CONNECTED }

/** 인증 실패 힌트(핀 불일치·상대가 거절을 반복). */
enum class AuthHint { NONE, PEER_REJECTS_US, WRONG_IDENTITY }

/** 상대가 마지막으로 연결을 끝낸 이유(BYE의 reason)를 화면용으로 줄인 것. */
enum class PeerEndReason { NONE, USER_QUIT_OR_SHUTDOWN, BG_OFF, UNPAIR, DUPLICATE, OTHER }

/** 등록 기기 한 줄의 화면용 상태. */
data class PeerView(
    val deviceId: String,
    val name: String,
    val platform: app.linkbridge.core.Platform,
    val state: LinkState,
    val lastConnectedMs: Long?,
    val peerAppVersion: String?,
    val authHint: AuthHint = AuthHint.NONE,
    /** 지금 연결이 성립한 시각(연결 중일 때만). 화면의 '마지막 연결' 표시를 흔들지 않으려고 고정 값을 준다. */
    val connectedSinceMs: Long? = null,
    /** 연결이 없을 때, 직전 연결을 상대가 BYE로 끝냈다면 그 이유. */
    val peerEndReason: PeerEndReason = PeerEndReason.NONE,
    /** 상대가 알린 기능 목록의 지문. 연결 중 허용 스위치가 바뀌어 목록이 달라지면 값이 바뀌어 화면이 다시 그려진다. */
    val featuresRev: Int = 0,
)

/** 아직 상대에게 전달하지 못한 UNPAIR(4.7.3). */
data class PendingView(val deviceId: String, val name: String, val createdMs: Long)

/** BYE `reason`을 화면용 종류로 줄인다. */
fun byeReasonKind(r: String?): PeerEndReason = when (r) {
    null -> PeerEndReason.NONE
    "shutdown", "user_quit" -> PeerEndReason.USER_QUIT_OR_SHUTDOWN
    "bg_off" -> PeerEndReason.BG_OFF
    "unpair" -> PeerEndReason.UNPAIR
    "duplicate" -> PeerEndReason.DUPLICATE
    else -> PeerEndReason.OTHER
}

data class LinkSnapshot(
    val running: Boolean,
    val networkAvailable: Boolean,
    val peers: List<PeerView>,
    val pending: List<PendingView>,
) {
    val connectedCount: Int get() = peers.count { it.state == LinkState.CONNECTED }

    companion object {
        val EMPTY = LinkSnapshot(false, true, emptyList(), emptyList())
    }
}

/** UNPAIR 전송 결과. */
enum class UnpairOutcome { NOT_REGISTERED, DELIVERED, PENDING, STORE_FAILED }
