package app.linkbridge.core.link

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HandoffResultGateTest {
    private fun r(o: HandoffOutcome) = HandoffResult(o)

    @Test
    fun `끝난 결과는 끝나지 않은 결과가 뒤늦게 와도 덮이지 않는다`() {
        val shown = ArrayList<HandoffOutcome>()
        val g = HandoffResultGate { shown.add(it.outcome) }
        assertTrue(g.offer(r(HandoffOutcome.OPENED))) // 갱신이 먼저 도착
        assertFalse(g.offer(r(HandoffOutcome.CONFIRM_PENDING))) // 첫 결과가 뒤늦게 도착
        assertFalse(g.offer(r(HandoffOutcome.DISMISSED)), "끝난 결과도 한 번만")
        assertEquals(listOf(HandoffOutcome.OPENED), shown)
    }

    @Test
    fun `정상 순서에서는 확인 대기 다음 최종 결과가 보인다`() {
        val shown = ArrayList<HandoffOutcome>()
        val g = HandoffResultGate { shown.add(it.outcome) }
        g.offer(r(HandoffOutcome.SENT_NO_ACK)); g.offer(r(HandoffOutcome.CONFIRM_PENDING)); g.offer(r(HandoffOutcome.REJECTED))
        assertEquals(listOf(HandoffOutcome.SENT_NO_ACK, HandoffOutcome.CONFIRM_PENDING, HandoffOutcome.REJECTED), shown)
    }
}
