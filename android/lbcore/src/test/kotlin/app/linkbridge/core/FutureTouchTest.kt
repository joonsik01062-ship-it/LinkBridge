package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FutureTouchTest {
    private fun two(d: Float, cx: Float = 500f, cy: Float = 800f) = listOf(FtPoint(0, cx - d, cy), FtPoint(1, cx + d, cy))
    private fun three(cx: Float, cy: Float = 800f) = listOf(FtPoint(0, cx - 80, cy), FtPoint(1, cx, cy), FtPoint(2, cx + 80, cy))
    private fun four(d: Float) = listOf(FtPoint(0, 500 - d, 800f), FtPoint(1, 500 + d, 800f), FtPoint(2, 500f, 800 - d), FtPoint(3, 500f, 800 + d))
    private fun engine(unlock: Boolean = true): FtEngine = FtEngine(16f).also { it.setEnabled(true, 1L); if (unlock) it.unlock(2L) }
    private fun sends(o: List<FtOut>) = o.filterIsInstance<FtOut.Send>()
    private fun keyOf(s: FtOut.Send): FtKey { val e = s.events.single(); return FtKey((e["key"] as Json.Str).v, (e["mods"] as Json.Arr).items.map { (it as Json.Str).v }) }

    @Test fun `모든 동작 키는 차단 목록에 걸리지 않는다`() {
        for (a in FtAction.values()) assertFalse(FtKeyRule.blocked(a.key), a.name)
        assertTrue(FtKeyRule.blocked(FtKey("d", listOf("meta"))))
        assertTrue(FtKeyRule.blocked(FtKey("Tab", listOf("alt"))))
        assertTrue(FtKeyRule.blocked(FtKey("Delete", listOf("ctrl", "alt"))))
    }

    @Test fun `켜면 잠금으로 시작하고 잠겨 있으면 아무것도 보내지 않는다`() {
        val e = FtEngine(16f); e.setEnabled(true, 1L)
        assertTrue(e.locked)
        e.onTouch(10, two(100f)); val o = e.onTouch(20, two(180f))
        assertTrue(sends(o).isEmpty())
        assertTrue(e.onAccel(30, 0f, 0f, 30f, 0).isEmpty())
    }

    @Test fun `꺼져 있으면 모두 무시`() {
        val e = FtEngine(16f)
        assertTrue(e.onTouch(10, two(100f)).isEmpty()); assertTrue(e.onProximity(true).isEmpty())
    }

    @Test fun `두 손가락 벌리면 확대 모으면 축소`() {
        val e = engine()
        e.onTouch(10, two(100f)); e.onTouch(20, two(100f))
        val up = sends(e.onTouch(200, two(160f))).single()
        assertEquals(FtZoom.events(3), up.events) // 100→160 = 15%짜리 세 칸
        assertEquals("확대 · 커서 아래 창", up.label)
        val down = sends(e.onTouch(400, two(135f))).single()
        assertEquals(listOf(ScreenMessages.zoomWheel(-1)), down.events)
        assertEquals("""{"k":"scroll","dx":0,"dy":-1,"mods":["ctrl"]}""", down.events.single().toBytes().decodeToString())
        assertEquals(FtZoom.MAX_STEPS, sends(e.onTouch(600, two(600f))).single().events.size)
        assertTrue(e.touch.pinchLocked)
    }

    @Test fun `두 손가락 같은 방향 이동은 확대가 아니고 잠기지 않는다`() {
        val e = engine()
        e.onTouch(10, two(100f, cy = 800f)); e.onTouch(20, two(100f, cy = 800f))
        var o = emptyList<FtOut>()
        for (i in 1..10) o = o + e.onTouch(20L + i * 30, two(100f, cy = 800f - i * 30f))
        assertTrue(sends(o).isEmpty()); assertFalse(e.touch.pinchLocked)
    }

    @Test fun `세 손가락 좌우 밀기는 뒤로 앞으로 한 번만`() {
        val e = engine()
        e.onTouch(10, three(500f)); e.onTouch(20, three(500f))
        assertTrue(sends(e.onTouch(50, three(450f))).isEmpty())
        val l = sends(e.onTouch(100, three(300f))); assertEquals(FtKey("ArrowLeft", listOf("alt")), keyOf(l.single()))
        assertTrue(sends(e.onTouch(130, three(150f))).isEmpty(), "한 번만")
        e.onTouch(200, emptyList())
        e.onTouch(300, three(300f)); e.onTouch(310, three(300f))
        val r = sends(e.onTouch(400, three(500f))); assertEquals(FtKey("ArrowRight", listOf("alt")), keyOf(r.single()))
    }

    @Test fun `세 손가락 위아래는 무시`() {
        val e = engine(); e.onTouch(10, three(500f)); e.onTouch(20, three(500f))
        assertTrue(sends(e.onTouch(80, three(500f, 400f))).isEmpty())
    }

    @Test fun `세 손가락 탭 전환 설정`() {
        val e = engine(); e.swipe3 = FtSwipe3Map.TABS
        e.onTouch(10, three(500f)); e.onTouch(20, three(500f))
        assertEquals(FtKey("Tab", listOf("ctrl", "shift")), keyOf(sends(e.onTouch(100, three(300f))).single()))
    }

    @Test fun `네 손가락 모으기는 Win+D 대신 원래 크기 펼치기는 전체화면`() {
        val e = engine(); e.onTouch(10, four(200f)); e.onTouch(20, four(200f))
        val g = sends(e.onTouch(100, four(100f))); assertEquals(FtKey("0", listOf("ctrl")), keyOf(g.single()))
        assertTrue(FtKeyRule.blocked(FtKey("d", listOf("meta"))), "Win+D 는 노트북이 막는다")
        val e2 = engine(); e2.onTouch(10, four(100f)); e2.onTouch(20, four(100f))
        assertEquals(FtKey("F11"), keyOf(sends(e2.onTouch(100, four(200f))).single()))
    }

    @Test fun `민감도가 높으면 더 작은 밀기에도 반응`() {
        fun fires(level: Int): Boolean { val e = engine(); e.sensitivity = level
            e.onTouch(10, three(500f)); e.onTouch(20, three(500f)); return sends(e.onTouch(100, three(500f - 100f))).isNotEmpty() }
        assertFalse(fires(1)); assertTrue(fires(5))
    }

    @Test fun `두 손가락 길게 누르면 방사형 메뉴가 열리고 칸을 골라 놓으면 해제`() {
        val e = FtEngine(16f); e.setEnabled(true, 1L) // 잠금 상태: 해제·도움말·끄기
        e.onTouch(10, two(60f)); e.onTouch(20, two(60f))
        val o = e.onTouch(800, two(60f))
        val open = o.filterIsInstance<FtOut.RadialOpen>().single()
        assertEquals(listOf(FtRadialItem.UNLOCK, FtRadialItem.LEGEND, FtRadialItem.OFF), open.items)
        // 위쪽(0번 칸)으로 이동 후 놓기
        val up = listOf(FtPoint(0, 440f, 600f), FtPoint(1, 560f, 600f))
        e.onTouch(850, up)
        val end = e.onTouch(900, emptyList())
        assertTrue(end.any { it is FtOut.RadialClose }); assertFalse(e.locked)
    }

    @Test fun `방사형 가운데에서 놓으면 취소`() {
        val e = FtEngine(16f); e.setEnabled(true, 1L)
        e.onTouch(10, two(60f)); e.onTouch(20, two(60f)); e.onTouch(800, two(60f))
        val end = e.onTouch(900, emptyList())
        assertTrue(e.locked); assertTrue(end.none { it is FtOut.Send })
    }

    @Test fun `방사형 칸 계산`() {
        assertEquals(0, FtRadial.sector(0f, -50f, 4, 10f)); assertEquals(1, FtRadial.sector(50f, 0f, 4, 10f))
        assertEquals(2, FtRadial.sector(0f, 50f, 4, 10f)); assertEquals(3, FtRadial.sector(-50f, 0f, 4, 10f))
        assertEquals(-1, FtRadial.sector(3f, 3f, 4, 10f))
    }

    @Test fun `움직이며 누르면 방사형이 열리지 않는다`() {
        val e = engine(); e.onTouch(10, two(60f)); e.onTouch(20, two(60f))
        val o = e.onTouch(800, two(60f, cx = 700f))
        assertTrue(o.none { it is FtOut.RadialOpen })
    }

    private val g = 9.81f
    private fun tiltEngine(mode: FtTiltMode): FtEngine = engine().also { it.tilt.mode = mode }

    @Test fun `기울기 보정 뒤 기준 근처는 가만히`() {
        val e = tiltEngine(FtTiltMode.CURSOR)
        assertTrue(e.onAccel(0, 0f, 0f, g, 0).isEmpty()) // 기준 잡기
        for (i in 1..20) assertTrue(e.onAccel(i * 20L, 0.2f, 0.1f, g, 0).isEmpty())
    }

    @Test fun `기울기 커서는 오른쪽으로 기울이면 오른쪽으로 움직인다`() {
        val e = tiltEngine(FtTiltMode.CURSOR)
        e.onAccel(0, 0f, 0f, g, 0)
        var dx = 0
        for (i in 1..60) for (o in e.onAccel(i * 20L, g * 0.35f, 0f, g * 0.94f, 0)) if (o is FtOut.Send) o.events.forEach { ev -> if ((ev["k"] as Json.Str).v == "rel") dx += (ev["dx"] as Json.Num).text.toInt() }
        assertTrue(dx > 10, "dx=$dx")
    }

    @Test fun `기울기 스크롤 방향 위 아래`() {
        fun wheel(ay: Float): Int { val e = tiltEngine(FtTiltMode.SCROLL); e.onAccel(0, 0f, 0f, g, 0); var w = 0
            for (i in 1..80) for (o in e.onAccel(i * 20L, 0f, ay, g * 0.9f, 0)) if (o is FtOut.Send) o.events.forEach { ev -> w += (ev["dy"] as Json.Num).text.toInt() }; return w }
        assertTrue(wheel(-g * 0.4f) < 0); assertTrue(wheel(g * 0.4f) > 0)
    }

    @Test fun `기울기 모드 끔이면 아무것도 안 나옴 그리고 다시 보정`() {
        val e = tiltEngine(FtTiltMode.OFF)
        for (i in 0..30) assertTrue(e.onAccel(i * 20L, g * 0.5f, 0f, g * 0.8f, 0).isEmpty())
        val t = FtTilt(); t.mode = FtTiltMode.CURSOR; t.feed(0, 0f, 0f, g, 0); t.calibrate()
        assertNull(t.feed(20, g * 0.5f, 0f, g * 0.8f, 0)) // 새 기준
        assertNull(t.feed(40, g * 0.5f, 0f, g * 0.8f, 0))
    }

    @Test fun `가로 화면 회전은 축을 바꾼다`() {
        val t = FtTilt()
        val (x0, y0) = t.angles(g * 0.3f, 0f, g * 0.95f, 0); val (x1, y1) = t.angles(g * 0.3f, 0f, g * 0.95f, 1)
        assertTrue(x0 > 10f && kotlin.math.abs(y0) < 1f); assertTrue(kotlin.math.abs(x1) < 1f && y1 < -10f)
    }

    @Test fun `흔들기 세 번이면 실행 취소 한 번 그 뒤 쉼`() {
        val e = engine(); var n = 0; var t = 1000L
        for (i in 0 until 6) { val s = if (i % 2 == 0) 25f else -25f; n += sends(e.onAccel(t, 0f, s, 0f, 0)).size; t += 150 }
        assertEquals(1, n)
        assertEquals(FtKey("z", listOf("ctrl")), keyOf(sends(e.onAccel(9000, 0f, 25f, 0f, 0) + e.onAccel(9150, 0f, -25f, 0f, 0) + e.onAccel(9300, 0f, 25f, 0f, 0)).single()))
    }

    @Test fun `가만히 두거나 느리게 움직이면 흔들기가 아니다`() {
        val e = engine(); var n = 0
        for (i in 0 until 100) n += e.onAccel(i * 20L, 0.5f, 0.3f, 9.9f, 0).size
        assertEquals(0, n)
    }

    @Test fun `흔들기 잠그기 설정`() {
        val e = engine(); e.shakeMap = FtShakeMap.LOCK
        var t = 1000L; for (i in 0 until 4) { e.onAccel(t, 0f, if (i % 2 == 0) 25f else -25f, 0f, 0); t += 150 }
        assertTrue(e.locked)
    }

    @Test fun `근접 센서 가려지면 잠기고 멀어져도 자동 해제는 없다`() {
        val e = engine(); assertFalse(e.locked)
        val o = e.onProximity(true); assertTrue(e.locked); assertTrue(o.any { it is FtOut.LockChanged })
        e.onProximity(false); assertTrue(e.locked)
        assertTrue(FtProximity.near(0f, 5f)); assertFalse(FtProximity.near(5f, 5f)); assertTrue(FtProximity.near(0f, 1f)); assertFalse(FtProximity.near(1f, 1f))
    }

    @Test fun `근접 잠금을 끄면 무시`() { val e = engine(); e.proximityLock = false; e.onProximity(true); assertFalse(e.locked) }

    @Test fun `오래 안 만지면 잠금`() {
        val e = engine(); e.onTouch(5000, listOf(FtPoint(0, 1f, 1f))); e.onTouch(5010, emptyList())
        assertTrue(e.tick(5010 + 59_000).isEmpty()); assertFalse(e.locked)
        e.tick(5010 + 61_000); assertTrue(e.locked)
    }

    @Test fun `끄면 잠금으로 돌아가고 다시 켜도 잠금`() {
        val e = engine(); e.setEnabled(false, 3L); assertTrue(e.locked); e.setEnabled(true, 4L); assertTrue(e.locked)
    }

    @Test fun `화면 떠남은 잠금과 방사형 닫기`() {
        val e = engine(); val o = e.suspend("화면을 떠나서"); assertTrue(e.locked); assertTrue(o.any { it is FtOut.LockChanged })
    }

    @Test fun `카메라 손 움직임 동작 매핑과 잠금`() {
        val e = engine(); assertEquals(FtKey("ArrowLeft", listOf("alt")), keyOf(sends(e.onHandSwipe(FtDir.LEFT)).single()))
        assertEquals(5, ((sends(e.onHandSwipe(FtDir.UP)).single().events.single()["dy"]) as Json.Num).text.toInt())
        e.lock("x"); assertTrue(e.onHandSwipe(FtDir.LEFT).isEmpty())
    }

    // ── 카메라 간이 움직임 ──
    private fun frame(w: Int, h: Int, bx: Int, by: Int, size: Int = 20): ByteArray {
        val b = ByteArray(w * h) { 30 }
        for (y in by until minOf(h, by + size)) for (x in bx until minOf(w, bx + size)) b[y * w + x] = 220.toByte()
        return b
    }

    @Test fun `움직임 감지는 밝은 덩이가 오른쪽으로 가면 오른쪽`() {
        val m = FtMotion(); val w = 160; val h = 120
        var r: Pair<Float, Float>? = null; var t = 0L
        for (i in 0..12) { r = m.feed(t, frame(w, h, 5 + i * 10, 50), w, h, w) ?: r; t += 60 }
        val v = assertNotNull(r); assertTrue(v.first > 0.35f && kotlin.math.abs(v.second) < 0.2f)
    }

    @Test fun `움직임 감지는 정지 영상과 전체 밝기 변화에 반응하지 않는다`() {
        val m = FtMotion(); val w = 160; val h = 120
        for (i in 0..10) assertNull(m.feed(i * 60L, frame(w, h, 60, 50), w, h, w))
        val m2 = FtMotion(); assertNull(m2.feed(0, ByteArray(w * h) { 10 }, w, h, w))
        for (i in 1..8) assertNull(m2.feed(i * 60L, ByteArray(w * h) { if (i % 2 == 0) 10 else 200.toByte() }, w, h, w))
    }

    @Test fun `움직임 방향 변환 전면 카메라 거울상`() {
        // 센서 270, 화면 0, 전면: 영상 좌표 (0,-1)(위)은 회전 후 (−1,0)... 거울 반영 후 오른쪽
        assertEquals(FtDir.RIGHT, FtMotion.direction(0f, -1f, 270, 0, true))
        assertEquals(FtDir.LEFT, FtMotion.direction(0f, 1f, 270, 0, true))
        assertEquals(FtDir.RIGHT, FtMotion.direction(1f, 0f, 0, 0, false))
        assertEquals(FtDir.UP, FtMotion.direction(0f, -1f, 0, 0, false))
    }

    @Test
    fun `링을 쓰는 동안 keepAlive 를 부르면 1분 무조작 잠김이 늦춰지고 잠금은 풀리지 않는다`() {
        val e = engine() // 해제 시각 2ms
        e.keepAlive(50_000)
        assertTrue(e.tick(50_000 + 59_000).isEmpty()); assertFalse(e.locked)
        e.tick(50_000 + 61_000); assertTrue(e.locked)
        e.keepAlive(200_000); assertTrue(e.locked) // 잠겨 있으면 keepAlive 로 풀리지 않는다
    }
}
