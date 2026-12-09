package app.linkbridge.core.link

/**
 * 연결이 될 때까지 기다리는 순수 로직(공유 메뉴를 막 켠 직후처럼 노트북과 연결하는 중일 때). 안드로이드 API를 쓰지 않는다.
 * [timeoutMs]까지 [stepMs]마다 [ready]를 확인한다. 시계와 잠자기를 바꿔 끼울 수 있어 시험에서는 가짜 시계를 쓴다.
 */
object ConnectWait {
    const val TIMEOUT_MS = 15_000L
    const val STEP_MS = 500L

    /**
     * [ready]가 true가 되면 true. [timeoutMs]가 지나도 안 되면 false(마지막으로 한 번 더 확인한다).
     * [cancelled]가 true가 되면 곧바로 false로 끝낸다.
     */
    fun await(
        timeoutMs: Long = TIMEOUT_MS,
        stepMs: Long = STEP_MS,
        clock: LinkClock = LinkClock.SYSTEM,
        sleep: (Long) -> Unit = { Thread.sleep(it) },
        cancelled: () -> Boolean = { false },
        ready: () -> Boolean,
    ): Boolean {
        val start = clock.nowMs()
        while (true) {
            if (cancelled()) return false
            if (ready()) return true
            val left = timeoutMs - (clock.nowMs() - start)
            if (left <= 0) return false
            try {
                sleep(minOf(stepMs, left))
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return ready()
            }
        }
    }
}
