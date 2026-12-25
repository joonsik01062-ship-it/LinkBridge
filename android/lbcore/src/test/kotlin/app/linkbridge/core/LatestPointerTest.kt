package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LatestPointerTest {
    @Test fun `여러 번 와도 보내는 일은 하나이고 최신 위치만 나간다`() {
        val p = LatestPointer<Int>()
        val t = assertNotNull(p.offer(1))
        assertNull(p.offer(2))
        assertNull(p.offer(3))
        assertEquals(3, p.take(t, 1000))
        assertNull(p.take(t, 1001))
        assertNotNull(p.offer(4))
    }

    @Test fun `앞에 보낸 지 얼마 안 됐으면 기다린다`() {
        val p = LatestPointer<Int>()
        assertEquals(0, p.waitMs(1000))
        p.take(assertNotNull(p.offer(1)), 1000)
        assertEquals(4, p.waitMs(1004))
        assertEquals(0, p.waitMs(1008))
        assertEquals(8, p.waitMs(900))
    }

    @Test fun `8ms 마다 오는 위치는 하나도 안 빠진다`() {
        // 지휘봉 초당 125번: 예전 간격(16ms)에서는 절반만 나갔다.
        fun sent(gap: Long): Int {
            val p = LatestPointer<Long>(gap)
            var ticket: Long? = null
            var due = 0L
            var n = 0
            for (t in 0L until 1_000L) {
                if (t % 8 == 0L) p.offer(t)?.let { ticket = it; due = t + p.waitMs(t) }
                ticket?.let { if (t >= due) { if (p.take(it, t) != null) n++; ticket = null } }
            }
            return n
        }
        assertEquals(125, sent(8))
        assertTrue(sent(16) <= 63)
    }

    @Test fun `보내기가 느려도 밀리지 않는다`() {
        // 8ms 마다 위치가 오고 한 번 보내는 데 50ms 가 걸리는 상황을 10분 동안: 늦음은 처음부터 끝까지 같아야 한다.
        val p = LatestPointer<Long>()
        var busyUntil = 0L
        var ticket: Long? = null
        var sends = 0
        var worstLag = 0L
        var t = 0L
        while (t < 600_000) {
            p.offer(t)?.let { ticket = it }
            val k = ticket
            if (k != null && t >= busyUntil) {
                val v = p.take(k, t)!!
                ticket = null; sends++
                worstLag = maxOf(worstLag, t - v)
                busyUntil = t + 50
            }
            t += 8
        }
        assertEquals(0, worstLag)
        assertTrue(sends <= 600_000 / 50 + 1)
    }

    @Test fun `누름 앞에 꺼내면 예약해 둔 일은 새 위치를 앞질러 보내지 않는다`() {
        val p = LatestPointer<Int>()
        val old = assertNotNull(p.offer(1))
        assertEquals(1, p.flush(100))
        val fresh = assertNotNull(p.offer(2))
        assertNull(p.take(old, 101))
        assertEquals(2, p.take(fresh, 108))
    }

    @Test fun `버리면 다음 위치가 다시 줄을 선다`() {
        val p = LatestPointer<Int>()
        val t = assertNotNull(p.offer(1)); p.drop()
        assertNull(p.take(t, 0))
        assertNotNull(p.offer(2))
    }
}
