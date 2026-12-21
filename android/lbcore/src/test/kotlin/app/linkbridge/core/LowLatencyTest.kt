package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LowLatencyTest {
    private class Fake(val failAcquire: Boolean = false, val failRelease: Boolean = false) : SimpleLock {
        var acquires = 0; var releases = 0
        override fun acquire() { acquires++; if (failAcquire) error("x") }
        override fun release() { releases++; if (failRelease) error("y") }
    }

    @Test fun acquireAndReleaseArePairedEvenWhenCalledRepeatedly() {
        val f = Fake(); val g = GuardedLock(f)
        g.acquire(); g.acquire(); assertTrue(g.held)
        g.release(); g.release(); g.release()
        assertFalse(g.held)
        assertEquals(1, f.acquires); assertEquals(1, f.releases)
        g.acquire(); g.release()
        assertEquals(2, f.acquires); assertEquals(2, f.releases)
    }

    @Test fun releaseWithoutAcquireDoesNothing() {
        val f = Fake(); GuardedLock(f).release()
        assertEquals(0, f.releases)
    }

    @Test fun failingLockDoesNotThrowAndIsNotConsideredHeld() {
        val f = Fake(failAcquire = true); val g = GuardedLock(f)
        g.acquire(); assertFalse(g.held)
        g.release(); assertEquals(0, f.releases)
        val h = Fake(failRelease = true); val gh = GuardedLock(h)
        gh.acquire(); gh.release(); assertFalse(gh.held)
    }

    private fun m(id: Int, w: Int, h: Int, hz: Float) = DisplayModeInfo(id, w, h, hz)

    @Test fun picksHighestRefreshAtSameResolution() {
        val modes = listOf(m(1, 1080, 2400, 60f), m(2, 1080, 2400, 120f), m(3, 1080, 2400, 90f), m(4, 1440, 3200, 144f))
        assertEquals(2, RefreshPick.best(modes, 1))
        assertEquals(2, RefreshPick.best(modes, 3))
    }

    @Test fun nullWhenAlreadyBestOrUnknownOrNoOtherMode() {
        val modes = listOf(m(1, 1080, 2400, 60f), m(2, 1080, 2400, 120f), m(4, 1440, 3200, 144f))
        assertNull(RefreshPick.best(modes, 2))
        assertNull(RefreshPick.best(modes, 99))
        assertNull(RefreshPick.best(modes, 4)) // 다른 해상도의 더 빠른 모드로는 가지 않는다
        assertNull(RefreshPick.best(emptyList(), 1))
        assertNull(RefreshPick.best(listOf(m(1, 1080, 2400, 60f), m(2, 1080, 2400, 60.2f)), 1)) // 사실상 같은 Hz
    }

    @Test fun nonFiniteRefreshIsIgnored() {
        val modes = listOf(m(1, 10, 10, 60f), m(2, 10, 10, Float.NaN))
        assertNull(RefreshPick.best(modes, 1))
    }
}
