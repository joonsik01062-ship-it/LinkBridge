package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RelCoalescerTest {
    @Test fun sumsRecentSamplesIntoOne() {
        val c = RelCoalescer()
        c.add(1000, 5, -2); c.add(1008, 7, -3); c.add(1016, 1, 1)
        assertEquals(13 to -4, c.take(1020))
        assertTrue(c.isEmpty)
        assertNull(c.take(1030))
    }

    @Test fun staleSamplesAreDroppedNotReplayed() {
        val c = RelCoalescer()
        // 전송 스레드가 600ms 막혔다가 풀린 상황: 오래된 조각은 버리고 최근 것만 나간다.
        for (i in 0 until 50) c.add(1000L + i * 8, 10, 0)
        val r = c.take(1000L + 600)
        assertNull(r)
        assertEquals(50, c.dropped)
        c.add(1500, 4, 4)
        c.add(1590, 6, 6)
        assertEquals(10 to 10, c.take(1600))
    }

    @Test fun exactlyAtAgeLimitIsKeptAndOverIsDropped() {
        val c = RelCoalescer(maxAgeMs = 150)
        c.add(0, 1, 1); c.add(1, 2, 2)
        assertEquals(3 to 3, c.take(150))
        c.add(0, 1, 1); c.add(1, 2, 2)
        assertEquals(2 to 2, c.take(151))
        assertEquals(1, c.dropped)
    }

    @Test fun totalIsClampedPerAxis() {
        val c = RelCoalescer(maxAxis = 600)
        for (i in 0 until 40) c.add(1000, 100, -100)
        assertEquals(600 to -600, c.take(1000))
    }

    @Test fun zeroSumAndZeroSamplesAreIgnored() {
        val c = RelCoalescer()
        c.add(0, 0, 0)
        assertTrue(c.isEmpty)
        c.add(0, 5, 0); c.add(1, -5, 0)
        assertNull(c.take(2))
    }

    @Test fun sampleCountIsBounded() {
        val c = RelCoalescer(maxSamples = 10)
        for (i in 0 until 100) c.add(1000, 1, 0)
        assertEquals(10 to 0, c.take(1000))
    }

    @Test fun clearForgetsEverything() {
        val c = RelCoalescer()
        c.add(0, 9, 9); c.clear()
        assertNull(c.take(1))
    }
}
