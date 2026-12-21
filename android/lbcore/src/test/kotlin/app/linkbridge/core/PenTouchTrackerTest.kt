package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import app.linkbridge.core.PenHover.Out

class PenTouchTrackerTest {
    /** 활동이 하는 일을 흉내 낸 최소 구동기: 펜 시작→PenHover.down, 펜 뗌→PenHover.up. */
    private class Rig {
        val t = PenTouchTracker(); val pen = PenHover(); val out = mutableListOf<Out>()
        fun down(id: Int, stylus: Boolean) { if (t.onPointerDown(id, stylus)) out += pen.down(1, 1, false) }
        fun pointerUp(id: Int, remaining: Int) { if (t.onPointerUp(id, remaining)) pen.up(2, 2)?.let { out += it } }
        fun allUp() { if (t.onAllUp()) pen.up(3, 3)?.let { out += it } }
    }

    @Test fun penThenPalmThenPenLiftsFirstStillEndsStroke() {
        val r = Rig()
        r.down(0, true); r.down(1, false)   // 펜 획 중 손바닥
        assertTrue(r.pen.touching)
        r.pointerUp(0, remaining = 1)       // 펜이 먼저 떨어짐
        assertFalse(r.pen.touching)
        assertEquals(Out.Up(2, 2), r.out.last())
        assertTrue(r.t.swallowing)          // 남은 손바닥은 손가락 클릭이 되지 않게 삼킨다
        assertFalse(r.t.fingerMayHandle(isDown = false, isEnd = false))
        assertFalse(r.t.fingerMayHandle(isDown = false, isEnd = true))
        assertTrue(r.t.fingerMayHandle(isDown = false, isEnd = false)) // 삼킴 끝
    }

    @Test fun palmFirstThenPenIsPenPath() {
        val r = Rig()
        r.down(0, false)                    // 손바닥이 먼저(손가락 경로)
        r.down(1, true)                     // 펜이 POINTER_DOWN 으로 옴
        assertTrue(r.pen.touching); assertEquals(1, r.t.penId)
        r.pointerUp(0, remaining = 1)       // 손바닥이 떨어짐 → 펜 획은 계속
        assertTrue(r.pen.touching)
        r.allUp()
        assertFalse(r.pen.touching)
        assertEquals(Out.Up(3, 3), r.out.last())
    }

    @Test fun palmLiftsFirstKeepsStroke() {
        val r = Rig()
        r.down(0, true); r.down(1, false)
        r.pointerUp(1, remaining = 1)
        assertTrue(r.pen.touching); assertFalse(r.t.swallowing)
        r.allUp()
        assertEquals(Out.Up(3, 3), r.out.last())
    }

    @Test fun secondStylusIgnoredWhileActive() {
        val t = PenTouchTracker()
        assertTrue(t.onPointerDown(3, true))
        assertFalse(t.onPointerDown(4, true))
        assertFalse(t.onPointerDown(5, false))
    }

    @Test fun cancelEndsAndClears() {
        val r = Rig()
        r.down(0, true); r.down(1, false)
        r.allUp()
        assertFalse(r.t.active); assertFalse(r.pen.touching)
        assertTrue(r.t.fingerMayHandle(false, false))
    }

    @Test fun wandUseGateIgnoresJitter() {
        val g = WandUseGate(150)
        assertTrue(g.moved(5000, 5000))      // 처음
        assertFalse(g.moved(5010, 4995))     // 떨림
        assertFalse(g.moved(5050, 5040))
        assertTrue(g.moved(5200, 5000))      // 실제 이동
        assertFalse(g.moved(5210, 5000))
    }
}
