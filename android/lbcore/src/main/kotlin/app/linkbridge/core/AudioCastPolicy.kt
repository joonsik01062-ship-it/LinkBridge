package app.linkbridge.core

/** [PcmQueue.pollChunk]가 돌려주는 조각. [seam]이 참이면 이 조각 앞에 소리가 빠졌거나 끊겼으므로 이음매를 부드럽게 이어야 한다. */
class PcmChunk(val pcm: ByteArray, val seam: Boolean)

/**
 * 소리 재생 대기줄 = 적응형 지터 버퍼(순수 Kotlin: 안드로이드 없이 시험한다).
 *
 * - **채우고 시작:** 줄이 비어 있다가 다시 시작할 때는 [targetMs]만큼 모일 때까지 내보내지 않는다(너무 짧은 대기로 시작하면
 *   Wi-Fi가 조금만 흔들려도 곧바로 끊겨 "지직"이 된다). 짧은 소리 하나만 오고 끝나는 경우를 위해 첫 조각이 [targetMs] 넘게 기다렸으면 그냥 내보낸다.
 * - **적응:** 재생 중 줄이 바닥나면(언더런) 다시 채우고, 새 소리가 곧(0.4초 안에) 다시 왔으면 네트워크 흔들림 탓이므로 [targetMs]를 한 칸(20ms) 키운다.
 *   0.4초 넘게 아무 소리도 안 온 것은 소리가 없던 것이라 키우지 않는다. [CALM_MS] 동안 한 번도 안 끊기면 한 칸 줄인다(바닥 [MIN_TARGET_MS]).
 * - **따라잡기:** 한도([limitMs])를 넘게 쌓이면(노트북·폰 시계 차이, 버스트) 목표 수준까지 오래된 조각을 한꺼번에 버린다.
 *   한도 안이라도 목표보다 [CATCHUP_SLACK_MS] 넘게 쌓인 채 [CATCHUP_EVERY_MS]가 지나면 조각 하나씩 버려 따라잡는다(지연이 계속 쌓이지 않게).
 *   버린 자리 뒤의 조각에는 이음매 표시([PcmChunk.seam])를 붙인다.
 */
class PcmQueue(limitMs: Int, private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private class Item(val pcm: ByteArray, var seam: Boolean)

    private val lock = Object()
    private val q = ArrayDeque<Item>()
    private var bytes = 0

    @Volatile var limitMs: Int = clamp(limitMs)
        private set

    /** 지금까지 한도·따라잡기 때문에 버린 조각 수. */
    @Volatile var droppedChunks: Long = 0
        private set

    /** 지금까지 줄이 바닥나 다시 채운 횟수(소리가 없어서 쉰 것은 세지 않는다). */
    @Volatile var underruns: Long = 0
        private set

    /** 지금 시작 전에 모아 두는 양(ms). 흔들리면 늘고, 안정되면 준다. */
    @Volatile var targetMs: Int = minOf(START_TARGET_MS, this.limitMs)
        private set

    private var primed = false
    private var firstAt = 0L // 채우는 중 첫 조각이 들어온 때
    private var dryAt = -1L // 재생 중 줄이 바닥난 때(소리 없음 구분용)
    private var calmSince = 0L // 마지막 언더런/시작 뒤 안 끊긴 채 재생한 기간의 시작
    private var overSince = -1L // 목표보다 많이 쌓이기 시작한 때
    private var pendingSeam = false // 다음에 들어오는 조각 앞이 이음매

    val bufferedMs: Int get() = synchronized(lock) { bytes / AudioCastMessages.BYTES_PER_MS }

    fun setLimit(ms: Int) {
        synchronized(lock) {
            limitMs = clamp(ms)
            targetMs = targetMs.coerceIn(minOf(MIN_TARGET_MS, limitMs), maxTarget())
            trim()
        }
    }

    /** 목표는 [MAX_TARGET_MS](한도를 크게 잡았으면 그 60%)까지만 키운다: 화면보다 소리가 점점 늦어지지 않게. */
    private fun maxTarget() = maxOf(
        minOf(MIN_TARGET_MS, limitMs),
        minOf(limitMs - CHUNK_HEADROOM_MS, maxOf(MAX_TARGET_MS, limitMs * 3 / 5)),
    )

    /**
     * [pcm]의 [offset]부터 끝까지를 복사해 넣는다. [seam]이 참이면 이 조각 앞에 소리가 빠진 것(번호 건너뜀)이다.
     * 한도를 넘으면 오래된 조각을 버린다. 방금 넣은 조각은 항상 남는다. 이번에 버린 조각 수를 돌려준다.
     */
    fun offer(pcm: ByteArray, offset: Int = 0, seam: Boolean = false): Int = synchronized(lock) {
        if (pcm.size - offset <= 0) return 0
        val now = nowMs()
        if (q.isEmpty() && !primed) firstAt = now
        q.addLast(Item(pcm.copyOfRange(offset, pcm.size), seam || pendingSeam))
        pendingSeam = false
        bytes += pcm.size - offset
        val dropped = trim() + catchUp(now)
        lock.notifyAll()
        dropped
    }

    private fun ms() = bytes / AudioCastMessages.BYTES_PER_MS

    /** 한도 초과: 목표 수준(+조각 하나, 단 한도를 넘지 않게)까지 버린다. 한 조각도 못 남기는 일은 없다(한도보다 큰 조각 하나는 예외). */
    private fun trim(): Int {
        if (ms() <= limitMs) return 0
        val keep = minOf(targetMs + CHUNK_HEADROOM_MS, limitMs)
        return dropOldestWhile { q.size > 1 && ms() > keep }
    }

    /** 한도 안에서 오래 쌓여 있으면 [CATCHUP_EVERY_MS]마다 한 조각씩 버려 따라잡는다. */
    private fun catchUp(now: Long): Int {
        if (!primed || ms() <= targetMs + CATCHUP_SLACK_MS) { overSince = -1; return 0 }
        if (overSince < 0) { overSince = now; return 0 }
        if (now - overSince < CATCHUP_EVERY_MS) return 0
        overSince = now
        var once = true
        return dropOldestWhile { val go = once && q.size > 1; once = false; go }
    }

    private inline fun dropOldestWhile(cond: () -> Boolean): Int {
        var n = 0
        while (cond()) {
            bytes -= q.removeFirst().pcm.size
            n++
        }
        if (n > 0) { q.firstOrNull()?.seam = true; droppedChunks += n }
        return n
    }

    private fun ready(now: Long): Boolean {
        if (q.isEmpty()) return false
        if (primed) return true
        if (ms() >= targetMs || now - firstAt >= targetMs) {
            primed = true
            // 소리가 곧 이어진 끊김이면 흔들림 탓: 목표를 키운다.
            if (dryAt >= 0) {
                if (firstAt - dryAt < SILENCE_MS) { // 바닥난 때부터 새 소리가 처음 다시 온 때까지
                    underruns++
                    targetMs = minOf(targetMs + STEP_MS, maxTarget())
                }
                dryAt = -1
            }
            calmSince = now
            return true
        }
        return false
    }

    /** 가장 오래된 조각을 꺼낸다. 아직 채우는 중이거나 없으면 최대 [timeoutMs] 기다리고, 그래도 없으면 null. */
    fun poll(timeoutMs: Long): ByteArray? = pollChunk(timeoutMs)?.pcm

    fun pollChunk(timeoutMs: Long): PcmChunk? = synchronized(lock) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (true) {
            val now = nowMs()
            if (ready(now)) break
            val left = (end - System.nanoTime()) / 1_000_000
            if (left <= 0) {
                // 재생 중이었는데 비었다 = 언더런 시작. 다음에 채워질 때까지 내보내지 않는다.
                if (primed && q.isEmpty()) {
                    primed = false; dryAt = now; pendingSeam = true
                }
                return null
            }
            // 채우는 중 마감(첫 조각 + 목표 ms)이 오면 깨어나도록 짧게 나눠 기다린다.
            lock.wait(minOf(left, 5L))
        }
        // 안정적으로 오래 재생했으면 목표를 한 칸 줄인다.
        val now = nowMs()
        if (now - calmSince >= CALM_MS) {
            calmSince = now
            targetMs = maxOf(targetMs - STEP_MS, minOf(MIN_TARGET_MS, limitMs))
        }
        val c = q.removeFirst()
        bytes -= c.pcm.size
        PcmChunk(c.pcm, c.seam)
    }

    /** 비운다. 다시 시작할 때는 새로 채운다. */
    fun clear() = synchronized(lock) {
        q.clear(); bytes = 0; primed = false; dryAt = -1; overSince = -1; pendingSeam = false
    }

    /** 대기 중인 poll을 깨운다(끝낼 때). */
    fun wake() = synchronized(lock) { lock.notifyAll() }

    companion object {
        const val MIN_LIMIT_MS = 100
        const val MAX_LIMIT_MS = 500
        const val DEFAULT_LIMIT_MS = 250
        const val MIN_TARGET_MS = 100
        const val START_TARGET_MS = 120
        const val STEP_MS = 20
        const val CHUNK_HEADROOM_MS = 20
        const val CATCHUP_SLACK_MS = 60
        const val CATCHUP_EVERY_MS = 250L
        const val SILENCE_MS = 400L
        const val CALM_MS = 6_000L
        const val MAX_TARGET_MS = 180
        fun clamp(ms: Int) = ms.coerceIn(MIN_LIMIT_MS, MAX_LIMIT_MS)
    }
}

/**
 * 조각 이음매의 "딱" 소리를 없앤다(순수 Kotlin). 재생 스레드 하나에서만 쓴다. 16비트 스테레오 리틀엔디언 PCM.
 * - [seam]이 표시된 조각의 앞 [RAMP]프레임은 직전 마지막 표본에서 새 소리로 부드럽게 넘어간다(조각이 빠졌거나 끊겼다 이어질 때).
 * - 소리가 끊기면 [fadeOut]으로 마지막 표본을 0까지 천천히 내려 준다(갑자기 0이 되면 "딱").
 */
class Declicker {
    private var lastL = 0
    private var lastR = 0

    /** 끊긴 상태(마지막 값이 0). 다음 조각은 0에서 부드럽게 올라온다. */
    val silent: Boolean get() = lastL == 0 && lastR == 0

    /** [pcm]을 제자리에서 고친다. [seam]이 거짓이면 값은 그대로 두고 마지막 표본만 기억한다. */
    fun process(pcm: ByteArray, seam: Boolean) {
        val frames = pcm.size / 4
        if (frames == 0) return
        if (seam) {
            val n = minOf(RAMP, frames)
            for (i in 0 until n) {
                val w = (i + 1).toFloat() / (n + 1)
                mix(pcm, i, 0, lastL, w)
                mix(pcm, i, 2, lastR, w)
            }
        }
        lastL = s16(pcm, (frames - 1) * 4)
        lastR = s16(pcm, (frames - 1) * 4 + 2)
    }

    private fun mix(pcm: ByteArray, frame: Int, ch: Int, from: Int, w: Float) {
        val at = frame * 4 + ch
        val cur = s16(pcm, at)
        val v = Math.round(from + (cur - from) * w).coerceIn(-32768, 32767)
        pcm[at] = v.toByte(); pcm[at + 1] = (v shr 8).toByte()
    }

    private fun s16(b: ByteArray, at: Int): Int = (b[at].toInt() and 0xFF) or (b[at + 1].toInt() shl 8)

    /** 소리가 끊겼을 때 내보낼 꼬리(마지막 표본에서 0까지 내림). 이미 끊긴 상태면 null. */
    fun fadeOut(): ByteArray? {
        if (silent) return null
        val out = ByteArray(RAMP * 4)
        for (i in 0 until RAMP) {
            val g = 1f - (i + 1).toFloat() / RAMP
            put(out, i * 4, Math.round(lastL * g))
            put(out, i * 4 + 2, Math.round(lastR * g))
        }
        lastL = 0; lastR = 0
        return out
    }

    private fun put(b: ByteArray, at: Int, v: Int) { b[at] = v.toByte(); b[at + 1] = (v shr 8).toByte() }

    /** 상태를 지운다(일시정지 뒤 재개 등: 다음 조각은 0에서 올라온다). */
    fun reset() { lastL = 0; lastR = 0 }

    companion object {
        /** 이음매를 잇는 길이(프레임): 48kHz에서 약 2ms. */
        const val RAMP = 96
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
    // 연결 읽기 스레드(onSeq/isOld)와 메인 스레드(reset/missing 읽기)가 같이 쓰므로 메서드를 직렬화한다.
    private var last = -1L

    /** 지금까지 빠진 조각 수. */
    @Volatile var missing: Long = 0
        private set

    @Synchronized fun reset() { last = -1; missing = 0 }

    /** [seq]가 이미 받은 번호이거나 그보다 앞선 번호(중복·되돌아옴)인가. 이런 조각을 재생하면 소리가 되감긴다. */
    @Synchronized fun isOld(seq: Long): Boolean = last >= 0 && seq <= last && last - seq < 0x8000_0000L

    /** 번호 [seq]를 받았다. 이번에 새로 확인된 빠진 조각 수를 돌려준다(이전보다 작거나 같은 번호는 무시). */
    @Synchronized fun onSeq(seq: Long): Long {
        val prev = last
        if (prev >= 0 && seq <= prev && prev - seq < 0x8000_0000L) return 0 // 중복·되돌아온 번호
        val gap = if (prev < 0) 0L else ((seq - prev - 1) and 0xFFFF_FFFFL)
        last = seq
        missing += gap
        return gap
    }
}

/** AudioTrack 안쪽 버퍼 크기 정하기. 너무 작으면(예전 40ms) 지터 버퍼에 소리가 있어도 쓰기가 늦어 끊긴다. */
object TrackSizing {
    const val MIN_MS = 60

    /** 장치가 알려 준 최소 크기([minBytes])의 2배와 [MIN_MS] 중 큰 값, 프레임(4바이트) 단위. */
    fun bufferBytes(minBytes: Int): Int {
        val want = maxOf(minBytes.coerceAtLeast(0) * 2, MIN_MS * AudioCastMessages.BYTES_PER_MS)
        return want / AudioCastMessages.BYTES_PER_FRAME * AudioCastMessages.BYTES_PER_FRAME
    }
}
