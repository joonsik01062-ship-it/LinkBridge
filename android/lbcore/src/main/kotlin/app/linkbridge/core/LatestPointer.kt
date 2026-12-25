package app.linkbridge.core

/**
 * 절대 좌표 가리키기(지휘봉 등)를 보내기 전에 합치는 곳. **항상 최신 위치 하나만** 남기고, 보내는 일은 한 번에 하나만 줄 세우며,
 * 앞에 보낸 때부터 [minGapMs] 가 지나기 전에는 다음 것을 내보내지 않는다(역압). 센서는 초당 125번 오지만 네트워크·노트북이
 * 느려져도 옛 위치가 줄줄이 쌓여 점점 늦게 따라오는 일이 없다. 보내는 쪽은 스레드를 재우지 않고 [waitMs] 뒤로 **예약**하며,
 * 그 사이 누름·키가 먼저 나가야 하면 [flush] 로 모인 위치를 꺼내 앞에 붙인다(예약해 둔 일은 표가 낡아 아무것도 안 한다).
 * 시계는 부른 쪽이 준다(밀리초). 여러 스레드에서 불러도 된다.
 */
class LatestPointer<T : Any>(private val minGapMs: Long = 8) {
    private var pending: T? = null
    private var queued = false
    private var ticket = 0L
    private var sentAt = Long.MIN_VALUE / 2

    /** 새 위치. 표가 오면 부른 쪽이 보내는 일을 **하나** 줄 세워야 한다(null = 이미 줄 서 있다: 내용만 바뀐다). */
    @Synchronized fun offer(v: T): Long? {
        pending = v
        if (queued) return null
        queued = true
        return ++ticket
    }

    /** 줄 선 일이 보내기 전에 기다려야 하는 시간. 기다리는 동안 온 위치는 [offer] 가 덮어쓴다. */
    @Synchronized fun waitMs(now: Long): Long = (sentAt + minGapMs - now).coerceIn(0, minGapMs)

    /** 줄 선 일이 보낼 최신 위치. 그 사이 [flush]·[drop] 이 있었으면(표가 낡았으면) null. */
    @Synchronized fun take(ticket: Long, now: Long): T? = if (ticket == this.ticket && queued) flush(now) else null

    /** 모인 위치를 지금 꺼내고 줄 선 일은 무효로 만든다(뒤에 보낼 누름·키보다 먼저 나가야 하므로). */
    @Synchronized fun flush(now: Long): T? {
        queued = false
        ticket++
        val v = pending ?: return null
        pending = null
        sentAt = now
        return v
    }

    /** 모아 둔 위치를 버린다(누르기·떼기가 자기 위치를 담고 오므로). */
    @Synchronized fun drop() { pending = null; queued = false; ticket++ }
}
