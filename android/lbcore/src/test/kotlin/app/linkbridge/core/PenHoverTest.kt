package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import app.linkbridge.core.PenHover.Out

class PenHoverTest {
    @Test fun hoverMovesCursor() {
        val p = PenHover()
        assertEquals(Out.Move(10, 20), p.hover(10, 20, 0))
    }

    @Test fun hoverIsRateLimitedAndResumesAfterExit() {
        val p = PenHover(hoverIntervalMs = 16)
        assertEquals(Out.Move(1, 1), p.hover(1, 1, 100))
        assertNull(p.hover(2, 2, 105))
        assertEquals(Out.Move(3, 3), p.hover(3, 3, 116))
        assertNull(p.hover(4, 4, 117))
        assertNull(p.hoverExit()) // 끝나면 아무것도 안 보낸다
        assertEquals(Out.Move(5, 5), p.hover(5, 5, 118)) // 다시 들어오면 바로 받는다
    }

    @Test fun touchIsLeftDownThenUp() {
        val p = PenHover()
        assertEquals(listOf(Out.Move(5, 6), Out.Down(5, 6)), p.down(5, 6, false))
        assertTrue(p.touching)
        assertEquals(Out.Up(7, 8), p.up(7, 8))
        assertTrue(!p.touching)
    }

    @Test fun dragMovesAreThrottledButUpAlwaysSent() {
        val p = PenHover(moveIntervalMs = 8)
        p.down(0, 0, false)
        assertEquals(Out.Move(1, 1), p.move(1, 1, 0))
        assertNull(p.move(2, 2, 3))
        assertEquals(Out.Move(3, 3), p.move(3, 3, 8))
        assertEquals(Out.Up(4, 4), p.up(4, 4))
    }

    @Test fun hoverIgnoredWhileTouching() {
        val p = PenHover()
        p.down(0, 0, false)
        assertNull(p.hover(9, 9, 1000))
    }

    @Test fun penButtonIsRightClickOnly() {
        val p = PenHover()
        assertEquals(listOf(Out.RightClick(3, 4)), p.down(3, 4, true))
        assertNull(p.move(5, 5, 0))   // 왼쪽 드래그 없음
        assertNull(p.up(5, 5))        // 왼쪽 up 도 없음
        assertTrue(!p.touching)
    }

    @Test fun cancelReleasesLeftButtonAtLastPosition() {
        val p = PenHover()
        p.down(1, 1, false); p.move(9, 9, 0)
        assertEquals(Out.Up(9, 9), p.cancel())
        assertNull(p.cancel())
        assertNull(p.up(0, 0)) // 닿지 않았는데 up 은 무시
    }

    @Test fun moveWithoutContactSendsNothing() {
        assertNull(PenHover().move(1, 1, 0))
    }

    @Test fun doubleDownIgnored() {
        val p = PenHover()
        p.down(1, 1, false)
        assertTrue(p.down(2, 2, false).isEmpty())
    }
}
