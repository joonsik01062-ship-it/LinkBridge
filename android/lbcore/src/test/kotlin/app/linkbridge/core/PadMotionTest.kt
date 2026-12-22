package app.linkbridge.core

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PadMotionTest {
    private val dpi = 400.0 // 1mm ≈ 15.7 픽셀

    @Test fun boostIsOneWhenSlowMaxWhenFastAndMonotonic() {
        assertEquals(PadMotion.PRECISE_MIN, PadMotion.boost(0.0), 1e-9)
        assertEquals(1.0, PadMotion.boost(PadMotion.PRECISE_MM_S), 1e-9)
        assertEquals(1.0, PadMotion.boost(PadMotion.SLOW_MM_S), 1e-9)
        assertEquals(1.0 + PadMotion.MAX_BOOST, PadMotion.boost(PadMotion.FAST_MM_S), 1e-9)
        assertEquals(1.0 + PadMotion.MAX_BOOST, PadMotion.boost(5000.0), 1e-9)
        var prev = 0.0
        var v = 0.0
        while (v <= 600.0) { val b = PadMotion.boost(v); assertTrue(b >= prev - 1e-12); prev = b; v += 0.25 }
    }

    @Test fun slowFingerIsOneToOneTimesGainAndFastFingerIsFaster() {
        // 10mm/s 로 느리게(8ms 간격, 한 번에 0.08mm = 1.26px)
        val slow = PadMotion.Pointer(dpi)
        var f = 0.0
        for (i in 0 until 50) f = slow.move(1.26f, 0f, i * 8L, 1.0f)
        assertEquals(1.0, f, 0.02)
        // 400mm/s 로 빠르게(8ms에 3.2mm = 50px)
        val fast = PadMotion.Pointer(dpi)
        for (i in 0 until 50) f = fast.move(50f, 0f, i * 8L, 1.0f)
        assertTrue(f > 3.0, "fast factor $f")
        // 감도는 곱으로 들어간다.
        val g = PadMotion.Pointer(dpi)
        for (i in 0 until 50) f = g.move(1.26f, 0f, i * 8L, 2.0f)
        assertEquals(2.0, f, 0.05)
    }

    @Test fun sameHandSpeedGivesSameFactorRegardlessOfReportRate() {
        // 200mm/s 를 60Hz 와 240Hz 로 보고해도 배율이 거의 같다(이전에는 이벤트당 픽셀로 배율을 정해 달랐다).
        fun run(hz: Int): Double {
            val p = PadMotion.Pointer(dpi)
            val dtMs = 1000.0 / hz
            val px = (200.0 / 25.4 * dpi) / hz // 이벤트당 픽셀
            var f = 0.0
            var t = 0.0
            for (i in 0 until 300) { f = p.move(px.toFloat(), 0f, t.toLong(), 1.0f); t += dtMs }
            return f
        }
        val a = run(60); val b = run(240)
        assertTrue(abs(a - b) < 0.35, "60Hz=$a 240Hz=$b")
    }

    @Test fun directionIsPreservedByTheCurve() {
        val p = PadMotion.Pointer(dpi)
        p.move(30f, -40f, 0, 1f); p.move(30f, -40f, 8, 1f)
        val (x, y) = p.carry.pending()
        assertTrue(x > 0 && y < 0 && abs(x / y + 0.75) < 1e-9)
    }

    @Test fun carryNeverLosesSmallMovements() {
        val c = PadMotion.Carry()
        // 0.3 픽셀씩 10번 = 3.0 → 정확히 3 픽셀이 나가야 한다.
        var sum = 0
        for (i in 0 until 10) { c.add(0.3, 0.0); c.take()?.let { sum += it.first } }
        assertEquals(3, sum)
        // 음수도 같다.
        val d = PadMotion.Carry()
        sum = 0
        for (i in 0 until 10) { d.add(-0.3, 0.0); d.take()?.let { sum += it.first } }
        assertEquals(-3, sum)
        assertNull(PadMotion.Carry().take())
    }

    @Test fun carryConservesTheTotalOverRandomInput() {
        val c = PadMotion.Carry()
        var inX = 0.0; var outX = 0L
        var s = 12345L
        for (i in 0 until 5000) {
            s = s * 6364136223846793005L + 1442695040888963407L
            val v = ((s ushr 33) % 2000) / 100.0 - 10.0 // -10..10
            inX += v; c.add(v, 0.0)
            c.take()?.let { outX += it.first }
        }
        assertEquals(inX, outX + c.pending().first, 1e-6)
        assertTrue(abs(c.pending().first) <= 0.5 + 1e-9)
    }

    @Test fun tinySlowMovementStillMovesTheCursorEventually() {
        // 데드존 없음: 한 번에 0.2px 씩 천천히 움직여도 5번이면 1픽셀이 나간다.
        val p = PadMotion.Pointer(dpi)
        var moved = 0
        for (i in 0 until 5) { p.move(0.2f, 0f, i * 8L, 1.0f); p.carry.take()?.let { moved += it.first } }
        assertEquals(1, moved)
    }

    @Test fun firstStepAfterTouchDownDoesNotJump() {
        // 탭 거리를 넘어 처음 따라갈 때(10px 한꺼번에) 배율이 가속 구간으로 튀지 않는다.
        val p = PadMotion.Pointer(dpi)
        val f = p.move(10f, 0f, 1000, 1.0f)
        assertTrue(f < 1.3, "first factor $f")
    }

    @Test fun zeroOrRepeatedTimestampsAndBadDpiDoNotBreak() {
        val p = PadMotion.Pointer(Double.NaN)
        val f = p.move(10f, 0f, 100, 1f)
        val g = p.move(10f, 0f, 100, 1f)
        assertTrue(f.isFinite() && g.isFinite() && f >= 1.0 && g >= 1.0)
        assertNotNull(p.carry.take())
        p.reset()
        assertNull(p.carry.take())
    }

    @Test fun speedStepsAreAscendingAndDefaultIsInRange() {
        for (i in 1 until PadMotion.SPEEDS.size) assertTrue(PadMotion.SPEEDS[i] > PadMotion.SPEEDS[i - 1])
        assertTrue(PadMotion.DEFAULT_SPEED in PadMotion.SPEEDS.indices)
        assertTrue(PadMotion.SPEEDS.first() <= 0.5f && PadMotion.SPEEDS.last() >= 4f)
    }

    @Test fun savedSpeedIsKeptAndUnsetUsesTheFasterDefault() {
        assertEquals(PadMotion.DEFAULT_GAIN, PadMotion.gainFor(null))
        for (i in PadMotion.SPEEDS.indices) assertEquals(PadMotion.SPEEDS[i], PadMotion.gainFor(i))
        assertEquals(PadMotion.SPEEDS.last(), PadMotion.gainFor(99))
        // 기본값은 예전 1.4 보다 약간 빠르되 한 단계(2.0)보다는 작다.
        assertTrue(PadMotion.DEFAULT_GAIN > 1.4f && PadMotion.DEFAULT_GAIN < 2.0f)
        // 아주 느린 손놀림은 기본값에서도 손가락 거리보다 덜 간다(정밀함).
        assertTrue(PadMotion.boost(0.0) * PadMotion.DEFAULT_GAIN < 1.0)
    }

    @Test fun preciseZoneIsContinuousMonotonicAndBounded() {
        var prev = PadMotion.boost(0.0)
        assertEquals(0.5, prev, 1e-9)
        var v = 0.0
        while (v <= 40.0) {
            val b = PadMotion.boost(v)
            assertTrue(b >= PadMotion.PRECISE_MIN - 1e-12 && (v > PadMotion.SLOW_MM_S || b <= 1.0 + 1e-12), "v=$v b=$b")
            assertTrue(b >= prev - 1e-12, "monotonic at $v")
            assertTrue(b - prev < 0.01, "continuous at $v: ${b - prev}") // 0.01mm/s 걸음에 큰 도약 없음
            prev = b; v += 0.01
        }
        // 경계: 8mm/s 에서 1.0, 그 아래는 부드럽게 내려간다(중간은 정확히 가운데).
        assertEquals(1.0, PadMotion.boost(PadMotion.PRECISE_MM_S + 1e-9), 1e-6)
        assertEquals((1.0 + PadMotion.PRECISE_MIN) / 2, PadMotion.boost(PadMotion.PRECISE_MM_S / 2), 1e-9)
        assertEquals(PadMotion.PRECISE_MIN, PadMotion.boost(-5.0), 1e-9) // 음수도 하한
    }

    @Test fun slowSpeedConsistentAcrossReportRates() {
        // 5mm/s 를 60Hz 와 240Hz 로 보고해도 배율이 거의 같다.
        fun run(hz: Int): Double {
            val p = PadMotion.Pointer(dpi)
            val dtMs = 1000.0 / hz
            val px = (5.0 / 25.4 * dpi) / hz
            var f = 0.0; var t = 0.0
            for (i in 0 until 600) { f = p.move(px.toFloat(), 0f, t.toLong(), 1.0f); t += dtMs }
            return f
        }
        val a = run(60); val b = run(240)
        assertTrue(a in PadMotion.PRECISE_MIN..1.0 && b in PadMotion.PRECISE_MIN..1.0, "a=$a b=$b")
        assertTrue(abs(a - b) < 0.1, "60Hz=$a 240Hz=$b")
        assertTrue(a < 0.95, "정밀 구간에서 실제로 낮아졌다: $a")
    }

    @Test fun preciseZoneStillDeliversTotalDistanceThroughCarry() {
        // 느린 5mm/s 로 1초 = 5mm ≈ 78.7px 입력 → 배율 ~0.7 이므로 약 55px 이상이 나가고, 남은 소수만 이월된다.
        val p = PadMotion.Pointer(dpi)
        val px = 5.0 / 25.4 * dpi / 120.0
        var out = 0L; var f = 0.0; var inSum = 0.0
        for (i in 0 until 120) { f = p.move(px.toFloat(), 0f, (i * 1000L / 120), 1.0f); inSum += px * f; p.carry.take()?.let { out += it.first } }
        assertEquals(inSum, out + p.carry.pending().first, 1e-3)
        assertTrue(out >= 50, "out=$out")
    }
}
