package app.linkbridge.core

/**
 * 핸드폰 마우스의 상대 이동(rel)을 보내기 전에 모으는 곳. 네트워크·전송 스레드가 잠깐 막혀도 이동 묶음이 줄줄이 쌓였다가 한꺼번에
 * 나가 커서가 순간이동하지 않도록, 막혀 있는 동안은 합치기만 하고 보낼 때 **너무 오래된 조각은 버린다**(최신이 이긴다).
 * 시계는 부른 쪽이 준다(밀리초). 안드로이드·네트워크 없이 시험한다.
 */
class RelCoalescer(private val maxAgeMs: Long = 150, private val maxAxis: Int = 600, private val maxSamples: Int = 256) {
    private class Sample(val t: Long, val dx: Int, val dy: Int)

    private val samples = ArrayDeque<Sample>()

    /** 마지막 [take]에서 오래돼 버린 조각 수(진단·시험용). */
    var dropped = 0; private set

    val isEmpty get() = samples.isEmpty()

    fun add(now: Long, dx: Int, dy: Int) {
        if (dx == 0 && dy == 0) return
        if (samples.size >= maxSamples) samples.removeFirst()
        samples.addLast(Sample(now, dx, dy))
    }

    /** 모은 것 중 [maxAgeMs] 안의 것만 합쳐 한 축 [maxAxis]로 자른 (dx, dy). 쓸 것이 없으면 null. 모은 것은 비운다. */
    fun take(now: Long): Pair<Int, Int>? {
        var x = 0L; var y = 0L; var drop = 0
        for (s in samples) {
            if (now - s.t > maxAgeMs) drop++ else { x += s.dx; y += s.dy }
        }
        samples.clear()
        dropped = drop
        val cx = x.coerceIn(-maxAxis.toLong(), maxAxis.toLong()).toInt()
        val cy = y.coerceIn(-maxAxis.toLong(), maxAxis.toLong()).toInt()
        return if (cx == 0 && cy == 0) null else cx to cy
    }

    fun clear() { samples.clear(); dropped = 0 }
}
