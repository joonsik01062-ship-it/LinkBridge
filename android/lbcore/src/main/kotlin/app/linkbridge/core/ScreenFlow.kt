package app.linkbridge.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 화면 영상 수신확인(ack)과 정지 화면 생략의 순수 로직(features `screen_ack`, SCREEN_ACK 0x0E11). Rust `lb-net/src/screen_ack.rs`와 같은 규칙이다.
 * - [FlowLimiter]: 아직 확인받지 못한 장을 최대 2장(왕복이 느리면 1장)으로 묶는다. 확인은 누적(그 번호 이하 모두). 2초 넘게 없으면 잃은 것으로 보고 푼다.
 * - [StaticFilter]: 줄인 화면 한 장의 해시가 직전에 보낸 것과 같으면 보내지 않고, 1초마다 한 장은 보낸다.
 * 옛 상대와는 시작 협상(요청·수락의 `screen_ack: true`)이 둘 다 있을 때만 켠다.
 */
object ScreenFlow {
    const val FEATURE = "screen_ack"
    const val MAX_IN_FLIGHT = 2
    const val LOSS_TIMEOUT_MS = 2_000L
    const val SLOW_RTT_MS = 250L
    const val FAST_RTT_MS = 120L
    const val KEEPALIVE_MS = 1_000L

    private fun obj(vararg p: Pair<String, Json>) = Json.Obj(linkedMapOf(*p))

    /** [needKey]: H.264 키프레임을 달라. [mjpeg]: H.264를 풀 수 없으니 JPEG로 바꿔 달라(옛 노트북은 모르는 필드를 무시한다). */
    fun ackBody(sessionId: String, seq: Long, needKey: Boolean = false, mjpeg: Boolean = false): ByteArray = obj(
        "session_id" to Json.Str(sessionId), "seq" to Json.Num(seq.toString()),
        *(if (needKey) arrayOf("need_key" to Json.Bool(true)) else emptyArray()),
        *(if (mjpeg) arrayOf("codec" to Json.Str("mjpeg")) else emptyArray()),
    ).toBytes()

    class Ack(val sessionId: String, val seq: Long)

    fun parseAck(body: ByteArray): Ack? = runCatching {
        val o = Json.parseObject(body)
        val sid = (o["session_id"] as? Json.Str)?.v?.lowercase() ?: return null
        val seq = (o["seq"] as? Json.Num)?.asU64()?.takeIf { it <= 0xFFFF_FFFFuL }?.toLong() ?: return null
        Ack(sid, seq)
    }.getOrNull()

    private fun seqLe(a: Long, b: Long) = ((b - a) and 0xFFFF_FFFFL) < 0x8000_0000L

    class FlowLimiter {
        private val inFlight = ArrayDeque<Pair<Long, Long>>() // (seq, 보낸 시각)
        var window = MAX_IN_FLIGHT; private set
        var lost = 0L; private set

        @Synchronized fun inFlightCount() = inFlight.size

        private fun expire(now: Long) {
            while (inFlight.isNotEmpty() && now - inFlight.first().second >= LOSS_TIMEOUT_MS) {
                inFlight.removeFirst(); lost++; window = 1
            }
        }

        @Synchronized fun canSend(now: Long): Boolean { expire(now); return inFlight.size < window }

        @Synchronized fun onSent(seq: Long, now: Long) { inFlight.addLast(seq to now) }

        @Synchronized fun onAck(seq: Long, now: Long) {
            val hit = inFlight.firstOrNull { it.first == seq }
            inFlight.removeAll { seqLe(it.first, seq) }
            if (hit == null) return
            val rtt = (now - hit.second).coerceAtLeast(0)
            if (rtt > SLOW_RTT_MS) window = 1 else if (rtt < FAST_RTT_MS) window = MAX_IN_FLIGHT
        }
    }

    class StaticFilter {
        private var lastHash = 0L
        private var lastAt = 0L
        private var has = false
        var skipped = 0L; private set

        @Synchronized fun shouldSend(hash: Long, now: Long): Boolean {
            if (has && hash == lastHash && now - lastAt < KEEPALIVE_MS) { skipped++; return false }
            has = true; lastHash = hash; lastAt = now
            return true
        }
    }

    /** 한 장의 64비트 해시(8바이트씩 섞는다; 암호용이 아님). 버퍼 위치는 바꾸지 않는다. */
    fun hash(src: ByteBuffer): Long {
        val b = src.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        b.rewind()
        val k = -0x61c8864680b583ebL // 0x9E3779B97F4A7C15
        var h = -0x340d631b7bdddcdbL xor b.remaining().toLong() // 0xcbf29ce484222325
        while (b.remaining() >= 8) {
            h = (h xor b.getLong()) * k
            h = h xor (h ushr 29)
        }
        var tail = 0L
        var sh = 0
        while (b.hasRemaining()) { tail = tail or ((b.get().toLong() and 0xFF) shl sh); sh += 8 }
        if (sh > 0) { h = (h xor tail) * k; h = h xor (h ushr 29) }
        return h
    }

    fun hash(bytes: ByteArray): Long = hash(ByteBuffer.wrap(bytes))
}
