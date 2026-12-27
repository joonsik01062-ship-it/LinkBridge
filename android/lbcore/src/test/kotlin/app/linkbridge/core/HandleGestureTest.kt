package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HandleGestureTest {
    @Test fun `오른쪽 손잡이를 삼분의 일 넘게 당기고 놓으면 보낸다`() {
        val g = HandleGesture(1000, 1f / 3f)
        g.down(1000f, 0f, rightEdge = true)
        g.move(800f, 0f); assertEquals(HandleGesture.State.PULLING, g.state); assertFalse(g.justArmed)
        g.move(600f, 0f); assertEquals(HandleGesture.State.ARMED, g.state); assertTrue(g.justArmed)
        g.move(500f, 0f); assertFalse(g.justArmed, "진동은 한 번만")
        assertTrue(g.up()); assertEquals(HandleGesture.State.IDLE, g.state)
    }
    @Test fun `기준을 못 넘기고 놓거나 도로 밀면 취소`() {
        val g = HandleGesture(1000, 1f / 3f)
        g.down(1000f, 0f, true); g.move(750f, 0f); assertFalse(g.up())
        g.down(1000f, 0f, true); g.move(500f, 0f); g.move(900f, 0f)
        assertEquals(HandleGesture.State.PULLING, g.state); assertFalse(g.up())
    }
    @Test fun `바깥쪽으로 가면 거리 0이고 왼쪽 손잡이는 오른쪽으로 당긴다`() {
        val g = HandleGesture(1000, 0.25f)
        g.down(1000f, 0f, true); g.move(1100f, 0f); assertEquals(0f, g.distance)
        g.down(0f, 0f, false); g.move(260f, 0f); assertTrue(g.up())
    }
    @Test fun `기준 비율은 범위 안으로 맞춘다`() {
        assertEquals(200f, HandleGesture(1000, 0.01f).threshold())
        assertEquals(600f, HandleGesture(1000, 0.99f).threshold())
    }
    @Test fun `손가락을 안 눌렀으면 움직여도 보내지 않는다`() {
        val g = HandleGesture(1000, 0.3f); g.move(0f, 0f); assertFalse(g.up())
    }
    @Test fun `가장자리에서 비스듬히 스크롤하면 보내지 않고 다음 당기기는 된다`() {
        for (dir in listOf(-1, 1)) {
            val g = HandleGesture(1000, 1f / 3f)
            g.down(1000f, 1000f, true)
            for (i in 1..20) g.move(1000f - 20 * i, 1000f + dir * 40 * i)
            assertFalse(g.up())
            g.down(1000f, 500f, true); g.move(600f, 560f); assertTrue(g.up())
        }
    }
}
