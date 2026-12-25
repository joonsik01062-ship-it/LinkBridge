package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HandAirFlowTest {
    /** [every] ms 마다 30px 입력, 16ms 마다 tick. 조각 목록. */
    private fun drive(every: Long, n: Int): List<Int> {
        val s = MoveSmoother(); val out = ArrayList<Int>()
        var t = 1000L; var nextIn = t; var left = n
        while (left > 0 || s.pending) {
            if (left > 0 && t >= nextIn) { s.offer(t, 30, -30); nextIn += every; left-- }
            s.tick(t)?.let { assertEquals(it.first, -it.second); out += it.first }
            t += MoveSmoother.STEP_MS
        }
        return out
    }

    @Test fun lowRateInputBecomesSmallStepsAndTotalIsKept() {
        for (every in listOf(33L, 66L, 100L)) {
            val o = drive(every, 30)
            assertEquals(900, o.sum(), "간격 $every")
            assertTrue(o.size >= 30 * (minOf(every, 80L) / 16) - 5, "간격 $every: 조각 ${o.size}") // 한 입력을 나누는 길이는 최대 80ms
        }
        // 100ms(10fps) 입력이면 자리를 잡은 뒤 한 조각이 한 번 이동의 절반보다 작다.
        assertTrue(drive(100L, 30).drop(60).all { it <= 15 })
    }

    @Test fun flushSendsTheRestAndClearDropsIt() {
        val s = MoveSmoother()
        s.offer(0, 100, 40)
        val a = s.tick(0)!!
        val b = s.flush()!!
        assertEquals(100 to 40, (a.first + b.first) to (a.second + b.second))
        assertNull(s.flush())
        s.offer(50, 10, 10); s.clear(); assertNull(s.tick(66))
    }

    @Test fun diagTellsTheCause() {
        val d = AirDiag()
        for (i in 0 until 90) d.ran(i * 33L, 12, true)
        d.light(150)
        val ok = d.line(89 * 33L, AirMode.POINT, true)
        assertTrue("손 보임" in ok && "GPU" in ok && '\n' !in ok, ok)
        d.reset(); d.light(20)
        assertTrue("어두" in d.line(0, AirMode.NO_HAND, false))
        d.reset(); d.light(150)
        assertTrue("멀" in d.line(0, AirMode.TOO_FAR, false))
        d.reset(); d.light(150)
        for (i in 0 until 40) d.ran(i * 100L, 80, true)
        assertTrue("처리가 느려요" in d.line(3900, AirMode.POINT, false))
    }

    // ── 잠깐 놓친 손 ──
    private fun hand(dx: Float) = HandFrame(
        listOf(
            HandPt(0.5f, 0.8f), HandPt(0.44f, 0.76f), HandPt(0.42f, 0.70f), HandPt(0.41f, 0.68f), HandPt(0.40f, 0.66f),
            HandPt(0.44f, 0.60f), HandPt(0.44f, 0.53f), HandPt(0.44f, 0.48f), HandPt(0.44f, 0.44f),
            HandPt(0.50f, 0.60f), HandPt(0.50f, 0.53f), HandPt(0.50f, 0.58f), HandPt(0.50f, 0.64f),
            HandPt(0.56f, 0.60f), HandPt(0.56f, 0.53f), HandPt(0.56f, 0.58f), HandPt(0.56f, 0.64f),
            HandPt(0.61f, 0.60f), HandPt(0.61f, 0.53f), HandPt(0.61f, 0.58f), HandPt(0.61f, 0.64f),
        ).map { HandPt(it.x + dx, it.y) },
    )

    @Test fun oneDroppedFrameDoesNotStallTheCursor() {
        val e = AirEngine(3)
        var t = 1000L; var x = 0f
        fun step(f: HandFrame?) = e.feed(t.also { t += 33 }, f).filterIsInstance<AirOut.Move>().sumOf { it.dx }
        repeat(20) { x -= 0.006f; step(hand(x)) }
        step(null); x -= 0.006f
        x -= 0.006f
        assertTrue(step(hand(x)) > 0, "다시 보인 첫 프레임부터 움직여야 함")
    }
}
