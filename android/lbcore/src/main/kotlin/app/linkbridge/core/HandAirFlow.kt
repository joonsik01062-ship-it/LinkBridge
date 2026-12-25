package app.linkbridge.core

import kotlin.math.round
import kotlin.math.roundToInt

/**
 * 인식 결과(초당 10~30번)의 커서 이동을 [STEP_MS] 간격(약 60Hz)의 작은 조각으로 나눠 보낸다. 이동량의 합은 바뀌지 않는다.
 * 나누는 길이는 최근 입력 간격을 따라가므로 지연은 대략 한 프레임 안이다. 한 스레드에서만 부른다.
 */
class MoveSmoother {
    private var rx = 0
    private var ry = 0
    private var lastIn = -1L
    private var interval = 33f
    private var deadline = 0L
    private var lastTick = 0L
    val pending: Boolean get() = rx != 0 || ry != 0

    /** 새 이동. 부른 쪽은 곧바로 [tick] 을 부르고, [pending] 인 동안 [STEP_MS] 마다 다시 부른다. */
    fun offer(now: Long, dx: Int, dy: Int) {
        if (lastIn >= 0 && now - lastIn in 1L..150L) interval += 0.3f * (now - lastIn - interval)
        lastIn = now
        if (!pending) lastTick = now - STEP_MS
        rx += dx; ry += dy
        deadline = now + (interval.roundToInt().toLong() - STEP_MS).coerceIn(0L, 80L)
    }

    /** 지금 보낼 조각(없으면 null). */
    fun tick(now: Long): Pair<Int, Int>? {
        if (!pending) return null
        val left = deadline - lastTick
        val step = now - lastTick
        lastTick = now
        val f = if (left <= step) 1f else step.toFloat() / left
        val x = round(rx * f).toInt(); val y = round(ry * f).toInt() // 짝수 반올림: 좌우·위아래 대칭
        rx -= x; ry -= y
        return if (x == 0 && y == 0) null else x to y
    }

    /** 남은 것을 한 번에(버튼을 누르거나 떼기 직전에: 이동 → 누름 순서). */
    fun flush(): Pair<Int, Int>? {
        val r = if (pending) rx to ry else null
        rx = 0; ry = 0
        return r
    }

    fun clear() { rx = 0; ry = 0; lastIn = -1L }

    companion object { const val STEP_MS = 16L }
}

/** 카메라 창에 보이는 인식 상태 한두 줄: 손 보임, 초당 처리 수, 걸린 시간, 그리고 흔한 원인. 한 스레드에서만 부른다. */
class AirDiag {
    private val runs = ArrayDeque<Long>()
    private var tookMs = -1f
    private var luma = -1f
    private var seenSince = -1L

    fun reset() { runs.clear(); tookMs = -1f; luma = -1f; seenSince = -1L }

    /** 인식 한 번: [took] 은 걸린 시간(ms), [seen] 은 손을 찾았는가. */
    fun ran(now: Long, took: Long, seen: Boolean) {
        runs.addLast(now)
        trim(now)
        tookMs = if (tookMs < 0) took.toFloat() else tookMs + 0.2f * (took - tookMs)
        if (!seen) seenSince = -1L else if (seenSince < 0) seenSince = now
    }

    /** 화면 평균 밝기(0~255). */
    fun light(v: Int) { luma = if (luma < 0) v.toFloat() else luma + 0.5f * (v - luma) }

    private fun trim(now: Long) { while (runs.isNotEmpty() && now - runs.first() >= 1000L) runs.removeFirst() }

    fun line(now: Long, mode: AirMode, gpu: Boolean): String {
        trim(now)
        val head = (if (mode.handSeen) "손 보임" else "손 안 보임") + " · 인식 ${runs.size}회/초" +
            (if (tookMs >= 0) " · ${tookMs.roundToInt()}ms" else "") + (if (gpu) " · GPU" else " · CPU")
        val why = when {
            luma >= 0 && luma < DARK -> "너무 어두워요: 얼굴·손 쪽에 빛을 더 주세요"
            mode == AirMode.TOO_FAR -> "너무 멀어요: 손을 폰에 가까이"
            // 손이 2초 넘게 계속 보이는데도 느릴 때만(손이 없을 때는 일부러 천천히 본다).
            seenSince >= 0 && now - seenSince >= 2000L && runs.size < SLOW_FPS ->
                if (tookMs > 45f) "폰의 인식 처리가 느려요(발열·절전 모드 확인)" else "카메라가 영상을 느리게 보내요(어두우면 느려져요)"
            else -> null
        }
        return if (why == null) head else "$head\n$why"
    }

    companion object { const val DARK = 55f; const val SLOW_FPS = 18 }
}
