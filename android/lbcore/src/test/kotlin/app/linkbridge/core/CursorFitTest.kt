package app.linkbridge.core

import kotlin.math.abs
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CursorFitTest {
    /** 뒤집은 것까지 셈한 그림의 네 변. */
    private fun box(shape: Int, p: CursorFit.Place, s: Float): List<Float> {
        val r = CursorFit.reach(shape)
        val (l, rt) = if (p.flipX) r.right to r.left else r.left to r.right
        val (t, b) = if (p.flipY) r.bottom to r.top else r.top to r.bottom
        return listOf(p.x - l * s, p.y - t * s, p.x + rt * s, p.y + b * s)
    }

    @Test fun everyShapeStaysOnTheScreenEverywhere() {
        // 세로·가로 화면 × 노트북 비율(띠가 위아래·좌우에 생기거나 거의 없음)
        val views = listOf(1440f to 3120f, 3120f to 1440f, 1080f to 2340f, 2340f to 1080f)
        val pcs = listOf(1920f to 1200f, 1920f to 1080f, 1080f to 1920f, 2340f to 1080f)
        val s = 3.5f * 0.9f
        for ((w, h) in views) for ((cw, ch) in pcs) {
            val k = min(w / cw, h / ch)
            val left = (w - cw * k) / 2; val top = (h - ch * k) / 2
            for (shape in (0..12) + 255) for (nx in listOf(0, 1, 300, 32768, 65300, 65534, 65535)) for (ny in listOf(0, 1, 300, 32768, 65300, 65534, 65535)) {
                val x = left + cw * k * nx / 65535f; val y = top + ch * k * ny / 65535f
                val p = CursorFit.place(shape, x, y, s, w, h)
                val (l, t, r, b) = box(shape, p, s)
                val at = "모양 $shape ${w}x$h 영상 ${cw}x$ch ($nx,$ny)"
                assertTrue(l >= -0.01f && t >= -0.01f && r <= w + 0.01f && b <= h + 0.01f, at)
                // 끝이 그림 모서리·변에 있는 모양은 그 자리를 정확히 지킨다(화살표는 둘 다, 손은 위아래).
                if (shape == 0 || shape == 11 || shape > 11) { assertEquals(x, p.x, 0.01f, at); assertEquals(y, p.y, 0.01f, at) }
                if (shape == 2) assertEquals(y, p.y, 0.01f, at)
                // 가운데가 끝인 모양은 그림 반쪽보다 더 밀지 않는다.
                val e = CursorFit.reach(shape)
                assertTrue(abs(p.x - x) <= e.left * s + 0.01f && abs(p.y - y) <= maxOf(e.top, 0f) * s + 0.01f, at)
            }
        }
    }

    @Test fun arrowFlipsOnlyAtTheEdgeItWouldCross() {
        val mid = CursorFit.place(0, 500f, 500f, 3f, 1000f, 1000f)
        assertEquals(CursorFit.Place(500f, 500f, false, false), mid)
        val right = CursorFit.place(0, 1000f, 500f, 3f, 1000f, 1000f)
        assertTrue(right.flipX); assertFalse(right.flipY)
        val corner = CursorFit.place(0, 1000f, 1000f, 3f, 1000f, 1000f)
        assertEquals(CursorFit.Place(1000f, 1000f, true, true), corner)
        // 아래에 검은 띠가 넉넉하면 뒤집지 않는다(띠 위에서도 보인다).
        assertFalse(CursorFit.place(0, 500f, 900f, 3f, 1000f, 1000f).flipY)
    }

    @Test fun aTremblingCursorAtTheThresholdDoesNotFlicker() {
        val s = 3f; val edge = 1000f - CursorFit.reach(0).right * s
        var p = CursorFit.place(0, edge - 1, 500f, s, 1000f, 1000f)
        assertFalse(p.flipX)
        var turns = 0
        for (i in 0 until 100) {
            val next = CursorFit.place(0, edge + if (i % 2 == 0) 1f else -1f, 500f, s, 1000f, 1000f, p)
            if (next.flipX != p.flipX) turns++
            p = next
        }
        assertEquals(1, turns); assertTrue(p.flipX)
        // 충분히 안으로 들어오면 되돌린다. 뒤집힌 채여도 늘 화면 안이고 끝은 정확하다.
        p = CursorFit.place(0, edge - CursorFit.KEEP_FLIP * s + 1, 500f, s, 1000f, 1000f, p)
        assertTrue(p.flipX); assertEquals(edge - CursorFit.KEEP_FLIP * s + 1, p.x)
        assertFalse(CursorFit.place(0, edge - CursorFit.KEEP_FLIP * s - 1, 500f, s, 1000f, 1000f, p).flipX)
        // 뒤집을 자리가 없는 좁은 화면에서는 붙들지 않는다.
        assertFalse(CursorFit.place(0, 1f, 1f, s, 50f, 1000f, p).flipX)
    }

    @Test fun aScreenSmallerThanTheArtDoesNotCrash() {
        assertEquals(CursorFit.Place(0f, 0f, false, false), CursorFit.place(0, 5f, 5f, 3f, 10f, 10f))
    }
}
