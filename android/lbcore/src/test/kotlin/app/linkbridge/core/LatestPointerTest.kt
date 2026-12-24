package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LatestPointerTest {
    @Test fun `여러 번 와도 보내는 일은 하나이고 최신 위치만 나간다`() {
        val p = LatestPointer<Int>()
        assertTrue(p.offer(1))
        assertTrue(!p.offer(2))
        assertTrue(!p.offer(3))
        assertEquals(3, p.take(1000))
        assertNull(p.take(1001))
        assertTrue(p.offer(4))
    }

    @Test fun `앞에 보낸 지 얼마 안 됐으면 기다린다`() {
        val p = LatestPointer<Int>(16)
        assertEquals(0, p.waitMs(1000))
        p.offer(1); p.take(1000)
        assertEquals(12, p.waitMs(1004))
        assertEquals(0, p.waitMs(1016))
        assertEquals(16, p.waitMs(900))
    }

    @Test fun `보내기가 느려도 밀리지 않는다`() {
        // 8ms 마다 위치가 오고 한 번 보내는 데 50ms 가 걸리는 상황을 10분 동안: 늦음은 처음부터 끝까지 같아야 한다.
        val p = LatestPointer<Long>(16)
        var busyUntil = 0L
        var scheduled = false
        var sends = 0
        var worstLag = 0L
        var t = 0L
        while (t < 600_000) {
            if (p.offer(t)) scheduled = true
            if (scheduled && t >= busyUntil) {
                val v = p.take(t)!!
                scheduled = false; sends++
                worstLag = maxOf(worstLag, t - v)
                busyUntil = t + 50
            }
            t += 8
        }
        assertEquals(0, worstLag)
        assertTrue(sends <= 600_000 / 50 + 1)
    }

    @Test fun `버리면 다음 위치가 다시 줄을 선다`() {
        val p = LatestPointer<Int>()
        p.offer(1); p.drop()
        assertNull(p.take(0))
        assertTrue(p.offer(2))
    }
}
