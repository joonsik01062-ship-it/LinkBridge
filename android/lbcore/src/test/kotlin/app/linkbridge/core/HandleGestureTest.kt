package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HandleGestureTest {
    private fun g(f: Float = 1f / 3f) = HandleGesture(1000, f)

    @Test fun `삼분의 일 넘게 당겨 잠깐 머물렀다 놓으면 보낸다`() {
        val g = g()
        g.down(1000f, 500f, true)
        g.move(800f, 500f, 0); assertEquals(HandleGesture.State.PULLING, g.state)
        g.move(600f, 510f, 100); assertEquals(HandleGesture.State.HOLDING, g.state); assertFalse(g.justArmed)
        g.tick(499); assertFalse(g.justArmed)
        g.tick(500); assertTrue(g.justArmed); assertEquals(HandleGesture.State.ARMED, g.state)
        g.move(500f, 510f, 600); assertFalse(g.justArmed, "진동은 한 번만")
        assertTrue(g.up()); assertEquals(HandleGesture.State.IDLE, g.state)
    }
    @Test fun `휙 쓸어 넘기면 보내지 않는다`() {
        val g = g()
        g.down(1000f, 500f, true)
        for (i in 1..15) g.move(1000f - 50 * i, 500f, i * 16L)
        assertFalse(g.up())
    }
    @Test fun `가장자리에서 비스듬히 스크롤하면 끝에 머물러도 보내지 않는다`() {
        for (dir in listOf(-1, 1)) {
            val g = g()
            g.down(1000f, 1000f, true)
            for (i in 1..20) g.move(1000f - 20 * i, 1000f + dir * 40 * i, i * 16L)
            g.tick(5_000); g.move(500f, 1000f, 6_000)
            assertFalse(g.up())
            g.down(1000f, 500f, true); g.move(600f, 500f, 7_000); g.tick(7_400); assertTrue(g.up(), "다음 당기기는 된다")
        }
    }
    @Test fun `기준을 못 넘기거나 도로 밀면 취소하고 머문 시간도 다시 센다`() {
        val g = g()
        g.down(1000f, 0f, true); g.move(750f, 0f, 0); g.tick(5_000); assertFalse(g.up())
        g.down(1000f, 0f, true); g.move(500f, 0f, 0); g.move(500f, 0f, 500); g.move(900f, 0f, 600)
        assertEquals(HandleGesture.State.PULLING, g.state)
        g.move(500f, 0f, 700); g.tick(1_000); assertFalse(g.up())
    }
    @Test fun `바깥쪽으로 가면 거리 0이고 왼쪽 손잡이는 오른쪽으로 당긴다`() {
        val g = g(0.25f)
        g.down(1000f, 0f, true); g.move(1100f, 0f, 0); assertEquals(0f, g.distance)
        g.down(0f, 0f, false); g.move(260f, 0f, 0); g.tick(400); assertTrue(g.up())
    }
    @Test fun `기준 비율은 범위 안으로 맞춘다`() {
        assertEquals(200f, g(0.01f).threshold())
        assertEquals(600f, g(0.99f).threshold())
    }
    @Test fun `손가락을 안 눌렀으면 움직여도 보내지 않는다`() {
        val g = g(0.3f); g.move(0f, 0f, 0); g.tick(9_000); assertFalse(g.up())
    }
}
