package app.linkbridge.core.link

import app.linkbridge.core.ErrorCode
import java.util.Random

/**
 * 상시 연결(`lb/1`)의 공용 정의. JVM 순수 코드이고 안드로이드 API를 쓰지 않는다.
 * 시간은 모두 [LinkClock]으로 읽어 시험에서 가짜 시계로 바꿔 끼울 수 있다.
 */

/** 단조 시계(ms). 안드로이드에서는 `SystemClock.elapsedRealtime()`(깊은 잠 동안에도 흐름)을 쓴다. */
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
    /** 보낸 UNPAIR의 ACK를 기다리는 시간. */
    val unpairAckMs: Long = 5_000,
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
 * 누가 먼저 거는가.
 * **가정(규격 3.3·4.6에 문장이 없을 때의 임시 규칙)**: device_id 사전순(소문자 문자열)으로 작은 쪽이 먼저 걸고,
 * 큰 쪽은 상대가 [graceMs] 안에 걸어오지 않으면 자기도 건다. 동시 연결은 4.6의 5번(새 연결 우선)을 따른다.
 */
fun interface DialRule {
    /** [waitedMs]: 상대 주소를 알고 있는데 연결이 없는 채로 지난 시간. */
    fun shouldDial(myId: String, peerId: String, waitedMs: Long): Boolean

    companion object {
        fun smallerIdFirst(graceMs: Long = 10_000) = DialRule { my, peer, waited ->
            my.lowercase() < peer.lowercase() || waited >= graceMs
        }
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

/** 등록 기기 한 줄의 화면용 상태. */
data class PeerView(
    val deviceId: String,
    val name: String,
    val platform: app.linkbridge.core.Platform,
    val state: LinkState,
    val lastConnectedMs: Long?,
    val peerAppVersion: String?,
    val authHint: AuthHint = AuthHint.NONE,
)

/** 아직 상대에게 전달하지 못한 UNPAIR(4.7.3). */
data class PendingView(val deviceId: String, val name: String, val createdMs: Long)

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
