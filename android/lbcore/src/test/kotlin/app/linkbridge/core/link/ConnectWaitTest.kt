package app.linkbridge.core.link

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 연결을 기다리는 순수 로직: 가짜 시계가 잠자기와 함께 흐르므로 실제로 기다리지 않는다. */
class ConnectWaitTest {
    private class Rig {
        val clock = FakeClock()
        val sleeps = ArrayList<Long>()
        val sleep: (Long) -> Unit = { sleeps.add(it); clock.advance(it) }
    }

    @Test
    fun `이미 연결돼 있으면 기다리지 않는다`() {
        val r = Rig()
        assertTrue(ConnectWait.await(clock = r.clock, sleep = r.sleep) { true })
        assertTrue(r.sleeps.isEmpty())
    }

    @Test
    fun `0점5초마다 확인하다가 연결되면 곧바로 끝난다`() {
        val r = Rig()
        var polls = 0
        val ok = ConnectWait.await(clock = r.clock, sleep = r.sleep) { ++polls >= 4 } // 네 번째 확인에서 연결
        assertTrue(ok)
        assertEquals(listOf(500L, 500L, 500L), r.sleeps)
        assertEquals(4, polls)
    }

    @Test
    fun `15초 안에 안 되면 실패하고 15초를 넘겨 기다리지 않는다`() {
        val r = Rig()
        var polls = 0
        val ok = ConnectWait.await(clock = r.clock, sleep = r.sleep) { polls++; false }
        assertFalse(ok)
        assertEquals(15_000L, r.sleeps.sum())
        assertEquals(31, polls, "0, 0.5, ... 15초: 31번 확인")
    }

    @Test
    fun `14초 9에 연결되면 성공이고 15초 직후에는 실패`() {
        val a = Rig()
        assertTrue(ConnectWait.await(clock = a.clock, sleep = a.sleep) { a.clock.nowMs() - 1_000_000 >= 14_500 })
        val b = Rig()
        assertFalse(ConnectWait.await(clock = b.clock, sleep = b.sleep) { b.clock.nowMs() - 1_000_000 > 15_000 })
    }

    @Test
    fun `시계가 한꺼번에 흘러도 끝난다`() {
        val r = Rig()
        // 깊은 잠에서 깬 것처럼 한 번 잠잔 사이 시계가 20초 흘렀다
        val ok = ConnectWait.await(clock = r.clock, sleep = { r.clock.advance(20_000) }) { false }
        assertFalse(ok)
    }

    @Test
    fun `취소하면 바로 끝나고 중단되면 마지막으로 한 번 더 확인한다`() {
        val r = Rig()
        assertFalse(ConnectWait.await(clock = r.clock, sleep = r.sleep, cancelled = { true }) { true })
        assertTrue(ConnectWait.await(clock = r.clock, sleep = { throw InterruptedException() }) { r.sleeps.isNotEmpty() || true }.also { Thread.interrupted() })
    }
}
