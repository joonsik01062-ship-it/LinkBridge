package app.linkbridge.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FingerYieldTest {
    @Test fun `손가락이 닿아 있으면 아무리 오래돼도 막고 뗀 직후에도 잠깐 막는다`() {
        val y = FingerYield(350)
        assertFalse(y.blocked(0))
        y.fingerDown()
        assertTrue(y.blocked(60_000))
        y.fingerUp(60_000)
        assertTrue(y.blocked(60_349))
        assertFalse(y.blocked(60_350))
    }

    @Test fun `링이 열려 있으면 막는다`() {
        val y = FingerYield(350)
        y.menuOpen = true
        assertTrue(y.blocked(10))
        y.menuOpen = false
        assertFalse(y.blocked(10))
    }

    @Test fun `켜진 커서 기능 목록과 표시 글`() {
        assertTrue(CursorMovers.active(false, false, false, false).isEmpty())
        val on = CursorMovers.active(wand = false, hand = true, tilt = true, airMouse = false)
        assertEquals(listOf(PointerKind.HAND, PointerKind.TILT), on)
        assertTrue(CursorMovers.label(on).contains("카메라 허공 포인터 · 기울기 커서"))
    }

    @Test fun `손가락이 닿은 동안 기울기는 안 보내고 뗀 뒤에는 그 자세가 새 기준`() {
        val e = FtEngine()
        e.setEnabled(true, 0); e.unlock(0); e.tilt.mode = FtTiltMode.CURSOR
        var t = 0L
        fun feed(ax: Float, blocked: Boolean, n: Int = 40) = (1..n).flatMap { t += 20; e.onAccel(t, ax, 0f, 9.0f, 0, blocked) }.filterIsInstance<FtOut.Send>()
        feed(0f, false)
        assertTrue(feed(-4f, false).isNotEmpty())
        assertTrue(feed(-4f, true).isEmpty())
        // 손을 뗀 뒤에도 같은 자세로 들고 있으면 커서는 흘러가지 않는다
        assertTrue(feed(-4f, false).isEmpty())
    }
}
