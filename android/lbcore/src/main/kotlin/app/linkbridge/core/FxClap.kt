package app.linkbridge.core

/**
 * 주변 소리 트리거의 순수 판정: 마이크 크기(RMS, 0~1) 흐름에서 **박수 두 번**을 찾는다. 소리 내용은 저장·분석하지 않고 크기만 쓴다.
 * 박수 = 주변 소음 바닥보다 확 커졌다가 [maxClapMs] 안에 확 줄어드는 짧은 소리. 말소리·음악처럼 오래 이어지는 소리는 박수가 아니다.
 * 두 번 = 두 박수 사이가 [minGapMs]~[maxGapMs]이고 그 뒤 [settleMs] 동안 세 번째 박수가 없을 때(환호·박수 소리 배제). 발동 뒤 [cooldownMs] 동안 잠긴다.
 * 소음 바닥은 박수가 아닌 구간에서 천천히 따라간다(시끄러운 곳에선 문턱이 같이 올라간다). 문턱은 실기기에서 조정해야 한다(미확인).
 */
class FxClapDetector(
    var floorFactor: Float = 5f,
    var absMin: Float = 0.06f,
    var maxClapMs: Long = 200,
    var minGapMs: Long = 140,
    var maxGapMs: Long = 700,
    var cooldownMs: Long = 2500,
    var settleMs: Long = 450,
) {
    var floor = 0.01f; private set
    private var inBurst = false
    private var burstStart = 0L
    private var burstPeak = 0f
    private var burstLong = false
    private val claps = LongArray(6)
    private var nClaps = 0
    private var lastFire = Long.MIN_VALUE / 2
    private var quietUntil = 0L
    private var pendingAt = -1L

    /** 지금까지 들은 박수 수(한 번 들었을 때 화면에 바로 알려 주기 위한 값). */
    val heard: Int get() = nClaps

    val threshold: Float get() = maxOf(absMin, floor * floorFactor)

    fun reset() { inBurst = false; nClaps = 0; floor = 0.01f; burstLong = false; pendingAt = -1 }

    /** 크기 표본 하나(보통 20ms마다). 두 번 박수가 완성된 순간 true. */
    fun feed(tMs: Long, rms: Float): Boolean {
        // 두 번째 박수 뒤 [settleMs] 안에 세 번째가 오면 환호·소음이므로 취소, 조용히 지나면 발동
        if (pendingAt >= 0) {
            if (nClaps != 2) pendingAt = -1
            else if (tMs - pendingAt >= settleMs) { pendingAt = -1; lastFire = tMs; nClaps = 0; return true }
        }
        val thr = threshold
        if (!inBurst) {
            if (rms > thr && tMs >= quietUntil) { inBurst = true; burstStart = tMs; burstPeak = rms; burstLong = false }
            else floor += (if (rms > floor) 0.02f else 0.1f) * (rms - floor) // 오르는 건 천천히, 내리는 건 빨리
        } else {
            if (rms > burstPeak) burstPeak = rms
            val dur = tMs - burstStart
            if (dur > maxClapMs) burstLong = true
            if (rms < thr * 0.5f || (burstLong && rms < thr)) {
                inBurst = false
                if (!burstLong) onClap(burstStart)
                else nClaps = 0 // 긴 소리(말소리·음악): 박수 기록을 모두 버린다
            }
        }
        return false
    }

    private fun onClap(t: Long): Boolean {
        if (t - lastFire < cooldownMs) return false
        // 오래된 박수 제거(2초)
        var k = 0
        for (i in 0 until nClaps) if (t - claps[i] <= 2000) claps[k++] = claps[i]
        nClaps = k
        if (nClaps == claps.size) { for (i in 1 until nClaps) claps[i - 1] = claps[i]; nClaps-- }
        claps[nClaps++] = t
        if (nClaps == 2) {
            val gap = claps[1] - claps[0]
            if (gap in minGapMs..maxGapMs) pendingAt = t
        }
        return false
    }
}

/** 박수 동작: 켤 때 고른다. 노트북 앱에서 '폰이 보낸 명령 실행' 허용이 필요하다(안전형 명령). */
enum class FxClapAction(val label: String, val safe: String) {
    MUTE("노트북 음소거 켜고 끄기", "volume_mute"),
    LOCK("노트북 화면 잠그기", "lock");
    fun next() = values()[(ordinal + 1) % values().size]
}
