package app.linkbridge.core

/**
 * 절대 좌표 가리키기(지휘봉 등)를 보내기 전에 합치는 곳. **항상 최신 위치 하나만** 남기고, 보내는 일은 한 번에 하나만 줄 세우며,
 * 앞에 보낸 때부터 [minGapMs] 가 지나기 전에는 다음 것을 내보내지 않는다(역압). 센서는 초당 125번 오지만 네트워크·노트북이
 * 느려져도 옛 위치가 줄줄이 쌓여 점점 늦게 따라오는 일이 없다. 시계는 부른 쪽이 준다(밀리초). 여러 스레드에서 불러도 된다.
 */
class LatestPointer<T : Any>(private val minGapMs: Long = 16) {
    private var pending: T? = null
    private var queued = false
    private var sentAt = Long.MIN_VALUE / 2

    /** 새 위치. true 면 부른 쪽이 보내는 일을 **하나** 줄 세워야 한다(이미 줄 서 있으면 false: 내용만 바뀐다). */
    @Synchronized fun offer(v: T): Boolean {
        pending = v
        if (queued) return false
        queued = true
        return true
    }

    /** 줄 선 일이 보내기 전에 기다려야 하는 시간. 기다리는 동안 온 위치는 [offer] 가 덮어쓴다. */
    @Synchronized fun waitMs(now: Long): Long = (sentAt + minGapMs - now).coerceIn(0, minGapMs)

    /** 보낼 최신 위치(없으면 null). */
    @Synchronized fun take(now: Long): T? {
        queued = false
        val v = pending ?: return null
        pending = null
        sentAt = now
        return v
    }

    /** 모아 둔 위치를 버린다(누르기·떼기가 자기 위치를 담고 오므로). */
    @Synchronized fun drop() { pending = null; queued = false }
}
