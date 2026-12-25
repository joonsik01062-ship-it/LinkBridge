package app.linkbridge.core

/** 조종 화면에 보이는 왕복 시간: 최근 [keep]개의 중앙값. 마지막 답이 [staleMs] 넘게 없으면 null. 시계는 부른 쪽이 준다. */
class RttMeter(private val keep: Int = 5, private val staleMs: Long = 6_000) {
    private val samples = ArrayDeque<Long>()
    private var lastAt = 0L

    @Synchronized fun add(rttMs: Long, now: Long) {
        if (rttMs < 0) return
        samples.addLast(rttMs)
        while (samples.size > keep) samples.removeFirst()
        lastAt = now
    }

    @Synchronized fun medianMs(now: Long): Long? =
        if (samples.isEmpty() || now - lastAt > staleMs) null else samples.sorted()[samples.size / 2]

    @Synchronized fun clear() = samples.clear()
}
