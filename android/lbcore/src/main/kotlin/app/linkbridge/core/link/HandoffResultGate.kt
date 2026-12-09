package app.linkbridge.core.link

/**
 * 한 번 보낸 요청의 결과를 화면에 한 줄로 모으는 통로. 첫 결과와 나중에 오는 갱신(두 번째·늦은 ACK)이 서로 다른 스레드에서 거의 동시에
 * 와도, **끝난 결과가 끝나지 않은 결과를 덮어쓰지 않는다**(끝난 결과가 먼저 도착하고 "확인 대기"가 뒤늦게 도착해도 화면은 끝난 결과로 남는다).
 * [apply]는 이 객체의 잠금 안에서 불리므로 호출이 서로 겹치지 않는다(가볍게 만들 것: 화면에는 메인 스레드로 넘기기만).
 */
class HandoffResultGate(private val apply: (HandoffResult) -> Unit) {
    private var current: HandoffResult? = null

    /** 반영했으면 true. */
    @Synchronized
    fun offer(r: HandoffResult): Boolean {
        val c = current
        if (c != null && c.outcome.isFinal) return false // 끝난 결과는 바뀌지 않는다
        current = r
        apply(r)
        return true
    }
}
