package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LayoutTest {
    private fun added(r: LayoutBoard.AddResult) = (r as LayoutBoard.AddResult.Added).cell

    // ── 메시지 ──
    @Test fun `배치 요청 모양`() {
        val cells = listOf(Cell(0, 0, 5000, 10000), Cell(5000, 0, 5000, 10000))
        val o = Json.parseObject(LayoutMessages.apply("r1", 1, cells, listOf("123", null), true))
        assertEquals(Json.Str("r1"), o["request_id"])
        assertEquals(Json.Num("1"), o["monitor"])
        assertEquals(Json.Bool(true), o["minimize_rest"])
        val slots = (o["slots"] as Json.Arr).items
        assertEquals(2, slots.size)
        val s0 = slots[0] as Json.Obj
        assertEquals(Json.Str("123"), s0["window_id"]); assertEquals(Json.Num("5000"), s0["w"])
        assertEquals(Json.Null, (slots[1] as Json.Obj)["window_id"])
    }

    @Test fun `창 하나 동작 요청 모양`() {
        val o = Json.parseObject(LayoutMessages.windowAction("r9", "777", LayoutMessages.ACTION_FOCUS))
        assertEquals(Json.Str("focus"), o["action"]); assertEquals(Json.Str("777"), o["window_id"]); assertEquals(Json.Str("r9"), o["request_id"])
        assertEquals(Json.Str("minimize"), Json.parseObject(LayoutMessages.windowAction("r", "1", "minimize"))["action"])
        assertTrue(runCatching { LayoutMessages.windowAction("r", "1", "kill") }.isFailure) // 모르는 동작은 만들지 않는다(닫기는 layout_close 가 있을 때만 쓰는 close 로 따로 있다)
    }

    @Test fun `칸 수가 안 맞으면 만들지 않는다`() {
        val r = runCatching { LayoutMessages.apply("r", 0, listOf(Cell(0, 0, 10, 10)), emptyList(), false) }
        assertTrue(r.isFailure)
        val many = List(13) { Cell(it * 700, 0, 600, 600) }
        assertTrue(runCatching { LayoutMessages.apply("r", 0, many, List(13) { null }, false) }.isFailure)
    }

    @Test fun `목록 응답 읽기`() {
        val body = """{"request_id":"a","ok":true,"monitors":[{"index":0,"primary":true,"w":1920,"h":1040}],
            "windows":[{"id":"1234","title":"메모장","exe":"notepad.exe","minimized":false},{"id":"9","title":"x","exe":"","minimized":true}],"truncated":false,"새필드":1}"""
        val r = assertNotNull(LayoutMessages.parseList(body.toByteArray()))
        assertTrue(r.ok); assertEquals(1, r.monitors.size); assertEquals(2, r.windows.size)
        assertEquals("메모장", r.windows[0].title); assertTrue(r.windows[1].minimized)
        assertEquals(1920, r.monitors[0].w)
    }

    @Test fun `목록 오류와 깨진 본문`() {
        val e = assertNotNull(LayoutMessages.parseList("""{"request_id":"a","ok":false,"error":"disabled"}""".toByteArray()))
        assertFalse(e.ok); assertEquals("disabled", e.error)
        assertNull(LayoutMessages.parseList("""{"ok":true}""".toByteArray()))
        assertNull(LayoutMessages.parseList("""{"request_id":"a","ok":true,"monitors":3}""".toByteArray()))
        assertNull(LayoutMessages.parseList("not json".toByteArray()))
    }

    @Test fun `결과 읽기`() {
        val body = """{"request_id":"r","ok":true,"kind":"apply","placed":1,"items":[
            {"slot":0,"window_id":"1","status":"ok","adjusted":true},{"slot":1,"window_id":"2","status":"failed","reason":"denied"},{"slot":2,"status":"empty"}],
            "adjusted":[0],"minimized":["7"],"minimize_failed":2,"undo_id":"u3"}"""
        val r = assertNotNull(LayoutMessages.parseResult(body.toByteArray()))
        assertEquals(1, r.placed); assertEquals(3, r.items.size); assertEquals("u3", r.undoId)
        assertEquals(listOf(0), r.adjusted); assertEquals(listOf("7"), r.minimized); assertEquals(2, r.minimizeFailed)
        assertEquals("denied", r.failedItems.single().reason)
        val u = assertNotNull(LayoutMessages.parseResult("""{"request_id":"r","ok":true,"kind":"undo","restored":3,"failed":1}""".toByteArray()))
        assertEquals(3, u.restored); assertEquals(1, u.failed); assertNull(u.undoId)
        val bad = assertNotNull(LayoutMessages.parseResult("""{"request_id":"r","ok":false,"error":"no_undo"}""".toByteArray()))
        assertEquals("no_undo", bad.error)
        assertNull(LayoutMessages.parseResult("{}".toByteArray()))
    }

    @Test fun `되돌리기 요청 모양`() {
        val o = Json.parseObject(LayoutMessages.undo("q", "u1"))
        assertEquals(Json.Str("u1"), o["undo_id"])
    }

    // ── 칸 그리기·붙이기 ──
    @Test fun `삐뚤게 그린 네모가 화면 가장자리에 붙는다`() {
        val b = LayoutBoard()
        val c = added(b.add(120, 80, 4800, 9900))
        assertEquals(0, c.x); assertEquals(0, c.y); assertEquals(10000, c.b)
    }

    @Test fun `이웃 칸 가장자리에 붙어 빈틈이 없다`() {
        val b = LayoutBoard()
        added(b.add(0, 0, 5000, 10000))
        val c = added(b.add(5200, 100, 9900, 9800))
        assertEquals(5000, c.x); assertEquals(10000, c.r); assertEquals(0, c.y); assertEquals(10000, c.b)
    }

    @Test fun `겹치면 새 칸을 잘라 겹침을 없앤다`() {
        val b = LayoutBoard()
        added(b.add(0, 0, 6000, 10000))
        val c = added(b.add(4000, 0, 10000, 10000)) // 왼쪽 2000이 겹침
        assertEquals(6000, c.x); assertEquals(10000, c.r)
        assertTrue(LayoutBoard.isValid(b.cells))
    }

    @Test fun `거의 다 덮이면 거절`() {
        val b = LayoutBoard()
        added(b.add(0, 0, 10000, 10000))
        assertEquals(LayoutBoard.AddResult.Covered, b.add(1000, 1000, 8000, 8000))
        assertEquals(1, b.size)
    }

    @Test fun `너무 작은 네모와 탭은 무시`() {
        val b = LayoutBoard()
        assertEquals(LayoutBoard.AddResult.TooSmall, b.add(100, 100, 150, 130))
        assertEquals(LayoutBoard.AddResult.TooSmall, b.add(100, 100, 3000, 250)) // 세로가 너무 얇음
        assertEquals(0, b.size)
    }

    @Test fun `열두 칸을 넘기면 거절`() {
        val b = LayoutBoard()
        // 4 x 3 격자
        for (r in 0 until 3) for (c in 0 until 4) assertTrue(b.add(c * 2500 + 100, r * 3333 + 100, c * 2500 + 2400, r * 3333 + 3200) is LayoutBoard.AddResult.Added)
        assertEquals(12, b.size)
        assertEquals(LayoutBoard.AddResult.Full, b.add(0, 0, 5000, 5000))
        assertTrue(LayoutBoard.isValid(b.cells))
    }

    @Test fun `번호 교환과 지우기`() {
        val b = LayoutBoard()
        added(b.add(0, 0, 5000, 10000)); added(b.add(5000, 0, 10000, 10000))
        val a = b.cells[0]; val c = b.cells[1]
        assertTrue(b.swap(0, 1))
        assertEquals(c, b.cells[0]); assertEquals(a, b.cells[1])
        assertFalse(b.swap(0, 0)); assertFalse(b.swap(0, 5))
        assertTrue(b.removeLast()); assertEquals(1, b.size)
        b.clear(); assertFalse(b.removeLast()); assertEquals(0, b.size)
    }

    @Test fun `점으로 칸 찾기`() {
        val b = LayoutBoard()
        b.preset(2)
        assertEquals(0, b.hit(100, 100)); assertEquals(1, b.hit(9000, 9000)); assertNull(b.hit(-5, 3))
    }

    @Test fun `추천 분할은 겹침 없이 화면을 가득 채운다`() {
        for (n in 2..4) {
            val b = LayoutBoard()
            assertTrue(b.preset(n)); assertEquals(n, b.size)
            assertTrue(LayoutBoard.isValid(b.cells))
            assertEquals(100_000_000L, b.cells.sumOf { it.area })
        }
        assertFalse(LayoutBoard().preset(5))
        assertEquals(2, LayoutBoard.recommended(1)); assertEquals(3, LayoutBoard.recommended(3)); assertEquals(4, LayoutBoard.recommended(9))
    }

    @Test fun `불러오기는 깨진 칸을 거절한다`() {
        val b = LayoutBoard()
        assertFalse(b.load(listOf(Cell(0, 0, 6000, 10000), Cell(5000, 0, 5000, 10000))))
        assertFalse(b.load(listOf(Cell(0, 0, 11000, 10))))
        assertFalse(b.load(emptyList()))
        assertEquals(0, b.size)
        assertTrue(b.load(LayoutBoard.presets.getValue(3))); assertEquals(3, b.size)
    }

    // ── 창 고르기 ──
    @Test fun `누른 순서대로 번호가 매겨지고 다시 누르면 해제`() {
        val p = WindowPicker(3)
        assertEquals(WindowPicker.Toggle.Picked(1), p.toggle("a"))
        assertEquals(WindowPicker.Toggle.Picked(2), p.toggle("b"))
        assertEquals(WindowPicker.Toggle.Picked(3), p.toggle("c"))
        assertEquals(WindowPicker.Toggle.Full, p.toggle("d"))
        assertEquals(WindowPicker.Toggle.Removed, p.toggle("a"))
        assertEquals(1, p.numberOf("b")); assertEquals(2, p.numberOf("c")); assertNull(p.numberOf("a"))
        assertEquals(listOf("b", "c", null), p.assignments())
    }

    @Test fun `자동 채우기는 고른 것을 지키고 목록 순서로 채운다`() {
        val p = WindowPicker(3)
        p.toggle("z")
        p.autoFill(listOf("a", "z", "b", "c"))
        assertEquals(listOf("z", "a", "b"), p.assignments())
        val q = WindowPicker(4); q.autoFill(listOf("a", "b"))
        assertEquals(listOf("a", "b", null, null), q.assignments())
    }

    @Test fun `닫힌 창은 선택에서 빠지고 번호가 당겨진다`() {
        val p = WindowPicker(3)
        p.toggle("a"); p.toggle("b"); p.toggle("c")
        assertEquals(1, p.retainOnly(setOf("a", "c")))
        assertEquals(listOf("a", "c", null), p.assignments())
        assertEquals(2, p.numberOf("c"))
        assertEquals(0, p.retainOnly(setOf("a", "c", "x")))
    }

    // ── 저장 ──
    @Test fun `저장 목록 왕복과 덮어쓰기`() {
        var list = emptyList<SavedLayout>()
        list = SavedLayouts.put(list, SavedLayout("공부", LayoutBoard.presets.getValue(2)))!!
        list = SavedLayouts.put(list, SavedLayout("코딩", LayoutBoard.presets.getValue(3)))!!
        list = SavedLayouts.put(list, SavedLayout("공부", LayoutBoard.presets.getValue(4)))!!
        assertEquals(listOf("공부", "코딩"), list.map { it.name })
        assertEquals(4, list[0].cells.size)
        val back = SavedLayouts.decode(SavedLayouts.encode(list))
        assertEquals(list, back)
        assertEquals(listOf("코딩"), SavedLayouts.remove(list, "공부").map { it.name })
    }

    @Test fun `저장은 스무 개까지, 깨진 글자는 건너뜀`() {
        var list = emptyList<SavedLayout>()
        for (i in 1..SavedLayouts.MAX) list = SavedLayouts.put(list, SavedLayout("n$i", LayoutBoard.presets.getValue(2)))!!
        assertNull(SavedLayouts.put(list, SavedLayout("새것", LayoutBoard.presets.getValue(2))))
        assertEquals(SavedLayouts.MAX, SavedLayouts.put(list, SavedLayout("n3", LayoutBoard.presets.getValue(3)))!!.size) // 같은 이름은 덮어쓰기
        assertTrue(SavedLayouts.decode("깨짐").isEmpty()); assertTrue(SavedLayouts.decode(null).isEmpty()); assertTrue(SavedLayouts.decode("").isEmpty())
        val mixed = """[{"name":"좋음","cells":[[0,0,5000,10000]]},{"name":"겹침","cells":[[0,0,6000,10000],[5000,0,5000,10000]]},{"cells":[]},{"name":"x","cells":[[1,2,3]]}]"""
        assertEquals(listOf("좋음"), SavedLayouts.decode(mixed).map { it.name })
        assertEquals("공부", SavedLayouts.cleanName("  공부 ")); assertNull(SavedLayouts.cleanName("   "))
        assertEquals(SavedLayouts.MAX_NAME, SavedLayouts.cleanName("가".repeat(50))!!.length)
    }
}

class LayoutEasyErrorTest {
    @kotlin.test.Test
    fun noRawEnglishCodeReachesTheUser() {
        for (c in listOf("disabled", "list_first", "unsupported", "rate_limited", "busy", "invalid", "bad_monitor", "weird_code", null, "")) {
            val t = LayoutMessages.easyError(c)
            kotlin.test.assertTrue(t.isNotBlank())
            if (c != null && c.isNotEmpty()) kotlin.test.assertFalse(t.contains(c), "$c -> $t")
        }
    }
}
