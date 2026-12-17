package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HoloModelTest {
    private val screen = listOf(0, 0, 1920, 1080)
    private fun box(id: String, l: Int, t: Int, r: Int, b: Int, min: Boolean = false) = WinBox(id, "창$id", "x.exe", min, l, t, r, b)

    @Test fun `가리킨 점 아래 가장 앞 창을 찾고 최소화된 창은 건너뛴다`() {
        val front = box("1", 100, 100, 900, 700)
        val back = box("2", 0, 0, 1920, 1080)
        val minimized = box("3", 0, 0, 1920, 1080, min = true)
        val list = listOf(minimized, front, back)
        assertEquals("1", HoloModel.hit(list, screen, 2500, 2500)?.id)   // (480,270) 은 앞 창 안
        assertEquals("2", HoloModel.hit(list, screen, 9500, 9500)?.id)   // 앞 창 밖
        assertNull(HoloModel.hit(emptyList(), screen, 5000, 5000))
        assertNull(HoloModel.hit(list, listOf(0, 0, 0, 0), 5000, 5000))
    }

    @Test fun `다른 모니터에서 시작한 화면 기준 좌표도 맞게 변환한다`() {
        val s2 = listOf(1920, 0, 3840, 1080)
        val onSecond = box("a", 2000, 100, 3000, 900)
        assertEquals("a", HoloModel.hit(listOf(onSecond), s2, 1000, 3000)?.id)
        assertNull(HoloModel.hit(listOf(box("b", 0, 0, 1000, 1000)), s2, 1000, 3000))
    }

    @Test fun `목록 읽기는 창 위치와 화면 영역을 함께 읽고 옛 노트북은 위치가 없다`() {
        val new = LayoutMessages.parseList("""{"request_id":"a","ok":true,"screen":[0,0,1920,1080],"monitors":[{"index":0,"primary":true,"w":1920,"h":1040,"x":0,"y":0},{"index":1,"primary":false,"w":1280,"h":1024,"x":1920,"y":-20}],
            "windows":[{"id":"7","title":"메모","exe":"notepad.exe","minimized":false,"rect":[10,20,810,620]}],"truncated":false}""".toByteArray())!!
        assertEquals(listOf(0, 0, 1920, 1080), new.screen)
        assertEquals(1920, new.monitors[1].x); assertEquals(-20, new.monitors[1].y)
        val b = HoloModel.boxes(new).single()
        assertEquals(800, b.w); assertEquals(600, b.h)
        assertTrue(HoloModel.hasRects(new))
        val old = LayoutMessages.parseList("""{"request_id":"a","ok":true,"monitors":[],"windows":[{"id":"7","title":"메모","exe":"n.exe","minimized":false}],"truncated":false}""".toByteArray())!!
        assertNull(old.screen); assertTrue(HoloModel.boxes(old).isEmpty()); assertTrue(!HoloModel.hasRects(old))
        // 모양이 틀린 rect 는 무시
        val bad = LayoutMessages.parseList("""{"request_id":"a","ok":true,"monitors":[],"windows":[{"id":"7","rect":[1,2,3]},{"id":"8","rect":[5,5,2,2]}],"truncated":false}""".toByteArray())!!
        assertTrue(HoloModel.boxes(bad).isEmpty())
    }

    @Test fun `닫기 요청 모양과 기능 이름`() {
        val o = Json.parseObject(LayoutMessages.windowAction("r", "9", LayoutMessages.ACTION_CLOSE))
        assertEquals(Json.Str("close"), o["action"])
        assertEquals("layout_close", LayoutMessages.FEATURE_CLOSE); assertEquals("layout_rect", LayoutMessages.FEATURE_RECT)
        assertTrue(runCatching { LayoutMessages.windowAction("r", "9", "kill") }.isFailure)
    }

    @Test fun `부채꼴 가운데는 정면이고 양옆은 대칭으로 기울고 작고 흐려진다`() {
        val c = HoloModel.fan(0f)
        assertEquals(0f, c.x, 1e-6f); assertEquals(0f, c.rotY, 1e-6f); assertEquals(1f, c.scale); assertEquals(1f, c.alpha)
        val l = HoloModel.fan(-1f); val r = HoloModel.fan(1f)
        assertEquals(-r.x, l.x, 1e-5f); assertEquals(-r.rotY, l.rotY, 1e-5f); assertEquals(l.scale, r.scale)
        assertTrue(r.rotY < 0f && r.x > 0f && r.scale < 1f && r.alpha < 1f)
        assertTrue(HoloModel.fan(2f).scale < r.scale && HoloModel.fan(2f).alpha < r.alpha && HoloModel.fan(2f).x > r.x)
        assertTrue(HoloModel.fan(9f).alpha >= 0.12f)
    }

    @Test fun `겹쳐 보기는 앞 층만 진하고 나머지는 반투명으로 거의 같은 자리에`() {
        val f = HoloModel.stack(0f); val b1 = HoloModel.stack(1f); val b2 = HoloModel.stack(2f)
        assertTrue(f.alpha > 0.85f && b1.alpha < 0.6f && b2.alpha < b1.alpha && b2.alpha >= 0.1f)
        assertTrue(kotlin.math.abs(b1.x) < 0.1f && b2.scale < b1.scale)
    }

    @Test fun `그리기 순서는 먼 카드부터 가운데가 마지막`() {
        val o = HoloModel.drawOrder(5, 2f)
        assertEquals(2, o.last()); assertEquals(setOf(0, 4), o.take(2).toSet())
        assertEquals(5, o.toSet().size)
        assertEquals(listOf(0), HoloModel.drawOrder(1, 0f))
    }

    @Test fun `던지기는 세로로 빠르고 멀리 간 것만 방향을 정한다`() {
        val dp = 1f
        assertEquals(HoloModel.Throw.UP, HoloModel.throwOf(10f, -300f, 40f, -2500f, 1500f * dp, 120f * dp))
        assertEquals(HoloModel.Throw.DOWN, HoloModel.throwOf(-10f, 260f, 0f, 2200f, 1500f, 120f))
        assertEquals(HoloModel.Throw.NONE, HoloModel.throwOf(0f, -300f, 0f, -600f, 1500f, 120f))       // 느린 끌기
        assertEquals(HoloModel.Throw.NONE, HoloModel.throwOf(0f, -50f, 0f, -3000f, 1500f, 120f))       // 너무 짧음
        assertEquals(HoloModel.Throw.NONE, HoloModel.throwOf(400f, -300f, 2500f, -2600f, 1500f, 120f)) // 대각선·옆으로
        assertEquals(HoloModel.Throw.NONE, HoloModel.throwOf(0f, -300f, 0f, 2500f, 1500f, 120f))       // 방향 바꿈
    }

    @Test fun `카드 멈춤 칸은 속도를 일부 반영하고 범위를 넘지 않는다`() {
        assertEquals(2, HoloModel.snap(1.6f, 0f, 5))
        assertEquals(3, HoloModel.snap(2.2f, 4f, 5))
        assertEquals(4, HoloModel.snap(3.9f, 50f, 5))
        assertEquals(0, HoloModel.snap(-3f, 0f, 5))
        assertEquals(0, HoloModel.snap(2f, 3f, 0))
    }

    @Test fun `확대 스캔 자르기는 창을 담고 보는 칸 비율에 맞고 영상 안에 있다`() {
        val b = box("1", 960, 540, 1440, 810) // 480x270, 화면 1920x1080 의 오른쪽 아래 사분면 안쪽
        val c = HoloModel.zoomCrop(1280, 720, screen, b, 16f / 9f)
        val w = c[2] - c[0]; val h = c[3] - c[1]
        assertTrue(kotlin.math.abs(w.toFloat() / h - 16f / 9f) < 0.02f, "$w x $h")
        assertTrue(c[0] >= 0 && c[1] >= 0 && c[2] <= 1280 && c[3] <= 720)
        // 창이 그대로 들어 있다(영상 좌표로 640,360 ~ 960,540)
        assertTrue(c[0] <= 640 && c[1] <= 360 && c[2] >= 960 && c[3] >= 540, c.joinToString())
        // 작은 영역이라 전체보다 많이 확대
        assertTrue(w < 640)
    }

    @Test fun `세로로 긴 보기 칸에는 세로 비율로 자른다`() {
        val b = box("1", 800, 100, 1200, 900)
        val c = HoloModel.zoomCrop(1920, 1080, screen, b, 0.6f)
        assertTrue(kotlin.math.abs((c[2] - c[0]).toFloat() / (c[3] - c[1]) - 0.6f) < 0.02f)
        assertTrue(c[0] >= 0 && c[2] <= 1920 && c[1] >= 0 && c[3] <= 1080)
    }

    @Test fun `창이 화면보다 크거나 화면 밖이면 영상 전체`() {
        val full = HoloModel.zoomCrop(1280, 720, screen, box("1", -100, -100, 2500, 1500), 16f / 9f)
        assertContentEquals(intArrayOf(0, 0, 1280, 720), full)
        val away = HoloModel.zoomCrop(1280, 720, screen, box("2", 5000, 5000, 6000, 6000), 16f / 9f)
        assertContentEquals(intArrayOf(0, 0, 1280, 720), away)
    }

    @Test fun `두 손가락 확대는 비율과 초점 위치를 지키고 최대 배율을 넘지 않는다`() {
        val c0 = intArrayOf(0, 0, 1280, 720)
        val z = HoloModel.scaleCrop(c0, 1280, 720, 2f, 960f, 540f)
        assertEquals(640, z[2] - z[0]); assertEquals(360, z[3] - z[1])
        // 초점(960,540)은 자르는 영역 안에서 같은 비율 위치(75%)
        assertEquals(0.75f, (960f - z[0]) / (z[2] - z[0]), 0.01f)
        val max = HoloModel.scaleCrop(z, 1280, 720, 100f, 960f, 540f)
        assertTrue(max[2] - max[0] >= 1280 / 8 - 1)
        val back = HoloModel.scaleCrop(z, 1280, 720, 0.1f, 960f, 540f)
        assertContentEquals(intArrayOf(0, 0, 1280, 720), back)
    }

    @Test fun `끌어서 초점 옮기기는 영상 밖으로 못 나간다`() {
        val c = intArrayOf(100, 100, 740, 460)
        val p = HoloModel.panCrop(c, 1280, 720, 5000f, 5000f)
        assertEquals(1280, p[2]); assertEquals(720, p[3]); assertEquals(640, p[2] - p[0])
        val q = HoloModel.panCrop(c, 1280, 720, -5000f, -5000f)
        assertEquals(0, q[0]); assertEquals(0, q[1])
    }

    private val m2 = listOf(LayoutMessages.Monitor(0, true, 1920, 1040, 0, 0), LayoutMessages.Monitor(1, false, 1280, 1024, 1920, 0))

    @Test fun `모니터 보내기는 현재 모니터에서 그쪽에 있는 모니터만 고르고 하나뿐이면 없음`() {
        val onLeft = box("1", 100, 100, 800, 600)
        assertEquals(1, HoloModel.monitorFor(m2, onLeft, AirSide.RIGHT)?.index)
        assertNull(HoloModel.monitorFor(m2, onLeft, AirSide.LEFT))
        assertEquals(1, HoloModel.monitorFor(m2, onLeft, null)?.index)
        val onRight = box("2", 2000, 100, 2800, 600)
        assertEquals(0, HoloModel.monitorFor(m2, onRight, AirSide.LEFT)?.index)
        assertEquals(0, HoloModel.monitorFor(m2, onRight, null)?.index)
        assertNull(HoloModel.monitorFor(m2.take(1), onLeft, null))
        assertNull(HoloModel.monitorFor(emptyList(), onLeft, null))
    }
}
