package app.linkbridge.core

/**
 * 소리 재생 정책(순수 Kotlin: 안드로이드 없이 시험한다). 화면 영상과 같은 원리로 **지연이 쌓이지 않게** 한다:
 * 재생 대기 소리가 한도(ms)를 넘으면 오래된 조각부터 버린다.
 */
class PcmQueue(limitMs: Int) {
    private val lock = Object()
    private val q = ArrayDeque<ByteArray>()
    private var bytes = 0

    @Volatile var limitMs: Int = clamp(limitMs)
        private set

    /** 지금까지 한도 때문에 버린 조각 수. */
    @Volatile var droppedChunks: Long = 0
        private set

    val bufferedMs: Int get() = synchronized(lock) { bytes / AudioCastMessages.BYTES_PER_MS }

    fun setLimit(ms: Int) {
        synchronized(lock) { limitMs = clamp(ms); trim() }
    }

    /** [pcm]의 [offset]부터 끝까지를 복사해 넣고, 한도를 넘으면 오래된 조각을 버린다. 방금 넣은 조각은 항상 남는다. 이번에 버린 조각 수를 돌려준다. */
    fun offer(pcm: ByteArray, offset: Int = 0): Int = synchronized(lock) {
        if (pcm.size - offset <= 0) return 0
        q.addLast(pcm.copyOfRange(offset, pcm.size))
        bytes += pcm.size - offset
        val dropped = trim()
        lock.notifyAll()
        dropped
    }

    private fun trim(): Int {
        var n = 0
        while (q.size > 1 && bytes / AudioCastMessages.BYTES_PER_MS > limitMs) {
            bytes -= q.removeFirst().size
            n++
        }
        droppedChunks += n
        return n
    }

    /** 가장 오래된 조각을 꺼낸다. 없으면 최대 [timeoutMs] 기다리고, 그래도 없으면 null. */
    fun poll(timeoutMs: Long): ByteArray? = synchronized(lock) {
        var left = timeoutMs
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (q.isEmpty() && left > 0) {
            lock.wait(left)
            left = (end - System.nanoTime()) / 1_000_000
        }
        val c = q.removeFirstOrNull() ?: return null
        bytes -= c.size
        c
    }

    fun clear() = synchronized(lock) { q.clear(); bytes = 0 }

    /** 대기 중인 poll을 깨운다(끝낼 때). */
    fun wake() = synchronized(lock) { lock.notifyAll() }

    companion object {
        const val MIN_LIMIT_MS = 40
        const val MAX_LIMIT_MS = 500
        const val DEFAULT_LIMIT_MS = 100
        fun clamp(ms: Int) = ms.coerceIn(MIN_LIMIT_MS, MAX_LIMIT_MS)
    }
}

/** 재생을 멈추게 한 이유들의 모음. 이유가 하나도 없을 때만 재생한다(전화가 끝나도 이어폰이 빠진 상태면 계속 멈춤). */
class PauseGate {
    private val reasons = linkedSetOf<String>()

    @Synchronized fun pause(reason: String): Boolean = reasons.add(reason)

    /** 그 이유만 푼다. 푼 결과 재생해도 되면 true. */
    @Synchronized fun resume(reason: String): Boolean { reasons.remove(reason); return reasons.isEmpty() }

    @Synchronized fun clear() = reasons.clear()

    @Synchronized fun has(reason: String): Boolean = reason in reasons

    @get:Synchronized val playing: Boolean get() = reasons.isEmpty()

    /** 사용자가 직접 [다시 재생]을 눌렀을 때 풀 수 있는 이유(전화·이어폰 빠짐·포커스를 뺏김). */
    @Synchronized fun userResume(): Boolean { reasons.clear(); return true }

    /** 지금 멈춰 있는 가장 중요한 이유(화면에 보이는 문구용). 없으면 null. */
    @Synchronized fun top(): String? = listOf(NOISY, FOCUS_LOST, FOCUS, USER).firstOrNull { it in reasons } ?: reasons.firstOrNull()

    companion object {
        const val NOISY = "noisy"
        const val FOCUS = "focus"
        const val FOCUS_LOST = "focus_lost"
        const val USER = "user"

        /** 자동으로 풀리지 않고 사용자가 눌러야 하는가(소리가 갑자기 폰 스피커로 나오는 사고를 막는다). */
        fun needsUser(reason: String) = reason == NOISY || reason == FOCUS_LOST || reason == USER

        fun text(reason: String?): String = when (reason) {
            NOISY -> "이어폰이 빠져서 멈췄어요. 이어폰을 다시 끼우거나, 폰 스피커로 들으려면 [다시 재생]을 누르세요."
            FOCUS -> "전화나 다른 소리 때문에 잠시 멈췄어요. 끝나면 자동으로 이어져요."
            FOCUS_LOST -> "다른 앱이 소리를 가져가서 멈췄어요. 다시 듣으려면 [다시 재생]을 누르세요."
            USER -> "멈춰 있어요. [다시 재생]을 누르면 이어져요."
            null -> ""
            else -> "멈춰 있어요."
        }
    }
}

/** 밤 음량 제한: 폰 음량이 상한을 넘지 않게 한다. */
object NightLimit {
    const val MIN_PERCENT = 10
    const val MAX_PERCENT = 100
    const val DEFAULT_PERCENT = 40

    fun clampPercent(p: Int) = p.coerceIn(MIN_PERCENT, MAX_PERCENT)

    /** 음량 단계(0..[max])에서 상한 [percent]가 가리키는 최대 단계. 소리가 완전히 나지 않는 0은 피하려고 [max]가 1 이상이면 최소 1. */
    fun capIndex(max: Int, percent: Int): Int {
        if (max <= 0) return 0
        return (max * clampPercent(percent) / 100).coerceIn(1, max)
    }

    /** 실제로 써도 되는 음량 단계. 제한이 꺼져 있으면 그대로. */
    fun effective(volume: Int, max: Int, enabled: Boolean, percent: Int): Int =
        if (!enabled) volume.coerceIn(0, max.coerceAtLeast(0)) else volume.coerceIn(0, capIndex(max, percent))
}

/** 조각 번호가 건너뛰면(노트북이 버린 조각·중간에 놓친 조각) 센다. 새 세션이면 [reset]. */
class SeqTracker {
    private var last = -1L

    /** 지금까지 빠진 조각 수. */
    var missing: Long = 0
        private set

    fun reset() { last = -1; missing = 0 }

    /** 번호 [seq]를 받았다. 이번에 새로 확인된 빠진 조각 수를 돌려준다(이전보다 작거나 같은 번호는 무시). */
    fun onSeq(seq: Long): Long {
        val prev = last
        if (prev >= 0 && seq <= prev && prev - seq < 0x8000_0000L) return 0 // 중복·되돌아온 번호
        val gap = if (prev < 0) 0L else ((seq - prev - 1) and 0xFFFF_FFFFL)
        last = seq
        missing += gap
        return gap
    }
}
