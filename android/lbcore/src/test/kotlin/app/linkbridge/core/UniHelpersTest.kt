package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UniHelpersTest {
    @Test fun `커서 위치에 끼워 넣고 지운다`() {
        val r = UniEdit.replaceAt("가다", 1, 1, "", "나", false)
        assertEquals("가나다", r.text); assertEquals(2, r.caret)
        // 끝(-1)에서는 기존 동작과 같다
        assertEquals("abc", UniEdit.replaceAt("ab", -1, -1, "", "c", false).text)
        // 조합 중 글자 교체: 커서 바로 앞이 replace 일 때만
        assertEquals("하", UniEdit.replaceAt("ㅎ", -1, -1, "ㅎ", "하", false).text)
        assertEquals("xㅎ", UniEdit.replaceAt("ㅎ", 0, 0, "ㅎ", "x", false).text) // 커서가 앞이면 교체 대상이 아니다
        // 백스페이스: 선택 영역이면 영역, 아니면 앞 한 글자
        assertEquals("ad", UniEdit.replaceAt("abcd", 1, 3, "", "", true).text)
        val b = UniEdit.replaceAt("abc", 2, 2, "", "", true)
        assertEquals("ac", b.text); assertEquals(1, b.caret)
        assertEquals("", UniEdit.replaceAt("", 0, 0, "", "", true).text)
    }

    @Test fun `Delete는 커서 뒤 글자나 선택 영역`() {
        val r = UniEdit.delete("abc", 1, 1)
        assertEquals("ac", r.text); assertEquals(1, r.caret)
        assertEquals("abc", UniEdit.delete("abc", 3, 3).text) // 맨 끝에서는 지울 게 없다
        assertEquals("a", UniEdit.delete("abc", 1, 3).text)
        assertEquals("", UniEdit.delete("", -1, -1).text)
    }

    @Test fun `커서 이동 좌우 Home End`() {
        assertEquals(1, UniEdit.caret("abc", 2, 2, "ArrowLeft"))
        assertEquals(0, UniEdit.caret("abc", 0, 0, "ArrowLeft"))
        assertEquals(3, UniEdit.caret("abc", 3, 3, "ArrowRight"))
        assertEquals(1, UniEdit.caret("abc", 1, 2, "ArrowLeft")) // 선택 영역은 그 처음으로
        assertEquals(4, UniEdit.caret("ab\ncd", 3, 3, "ArrowRight"))
        assertEquals(3, UniEdit.caret("ab\ncd", 4, 4, "Home"))
        assertEquals(0, UniEdit.caret("ab\ncd", 1, 1, "Home"))
        assertEquals(2, UniEdit.caret("ab\ncd", 0, 0, "End"))
        assertEquals(5, UniEdit.caret("ab\ncd", 3, 3, "End"))
        assertNull(UniEdit.caret("abc", 0, 0, "ArrowUp"))
    }

    @Test fun `가로 스크롤 방향과 Shift 휠`() {
        // dx > 0 : 화면이 오른쪽으로 → 손가락은 왼쪽으로
        assertTrue(UniScroll.endX(500f, 2, 1000) < 500f)
        assertTrue(UniScroll.endX(500f, -2, 1000) > 500f)
        assertEquals(2f, UniScroll.endX(100f, 5, 1000))
        assertEquals(998f, UniScroll.endX(900f, -5, 1000))
        // 세로: dy > 0 이면 손가락 아래로
        assertTrue(UniScroll.endY(500f, 1, 2000) > 500f)
        // Shift+휠 위(dy>0) = 왼쪽(dx<0), 세로 휠이 아니면 그대로
        assertEquals(-3 to 0, UniScroll.applyShift(0, 3, true))
        assertEquals(0 to 3, UniScroll.applyShift(0, 3, false))
        assertEquals(2 to 0, UniScroll.applyShift(2, 0, true))
    }

    @Test fun `길게 눌러 끌기 판정`() {
        val h = HoldDrag()
        h.down(1000, 450)
        assertEquals(HoldDrag.Move.PAN, h.move(1200)) // 빨리 움직이면 일반 끌기
        assertEquals(HoldDrag.Move.CONTINUE, h.move(1300))
        assertTrue(h.up()); assertFalse(h.up())
        h.down(5000, 450)
        assertEquals(HoldDrag.Move.HOLD_THEN_DRAG, h.move(5600)) // 가만히 있다 움직이면 길게 누르며 끌기
        assertEquals(HoldDrag.Move.CONTINUE, h.move(5700))
        // hold_ms 가 0(구버전 노트북)이면 항상 일반 끌기
        h.release(); h.down(0, 0)
        assertEquals(HoldDrag.Move.PAN, h.move(10_000))
        // 눌리지 않은 움직임은 무시
        h.release()
        assertEquals(HoldDrag.Move.NONE, h.move(20_000))
    }

    @Test fun `끌기는 끊김 종료 시 반드시 풀리고 오래 가면 강제로 뗀다`() {
        val h = HoldDrag()
        h.down(0, 450); h.move(600)
        assertTrue(h.release(), "세션 끝·연결 끊김: 눌려 있었으면 손가락을 떼라고 알린다")
        assertFalse(h.held)
        assertFalse(h.release(), "두 번째는 할 일 없음")
        h.down(0, 450)
        assertFalse(h.expired(HoldDrag.MAX_MS))
        assertTrue(h.expired(HoldDrag.MAX_MS + 1))
        // 극단값은 잘라 쓴다
        h.release(); h.down(0, 999_999)
        assertEquals(HoldDrag.Move.PAN, h.move(1400))
    }

    private fun keys(vararg seq: Pair<String, Boolean>): List<UniKeyboard.Action> {
        val kb = UniKeyboard()
        return seq.flatMap { (c, d) -> kb.onKey(c, d) }
    }

    @Test fun `방향키 Home End Delete Tab PageUpDown 은 폰 동작으로 바뀐다`() {
        for (k in listOf("ArrowLeft", "ArrowRight", "ArrowUp", "ArrowDown", "Home", "End")) {
            assertEquals(listOf<UniKeyboard.Action>(UniKeyboard.Action.Nav(k)), keys(k to true), k)
        }
        assertEquals(listOf<UniKeyboard.Action>(UniKeyboard.Action.Delete), keys("Delete" to true))
        assertEquals(listOf<UniKeyboard.Action>(UniKeyboard.Action.Page(true)), keys("PageDown" to true))
        assertEquals(listOf<UniKeyboard.Action>(UniKeyboard.Action.Page(false)), keys("PageUp" to true))
        assertEquals(listOf<UniKeyboard.Action>(UniKeyboard.Action.Nav("Tab")), keys("Tab" to true))
        assertEquals(listOf<UniKeyboard.Action>(UniKeyboard.Action.Nav("BackTab")), keys("ShiftLeft" to true, "Tab" to true))
        // Alt+Tab 은 그대로 '최근 앱'
        assertEquals(listOf<UniKeyboard.Action>(UniKeyboard.Action.Recents), keys("AltLeft" to true, "Tab" to true))
        // Ctrl+방향키 등은 무시, 키를 뗄 때는 아무 일 없음, 지원하지 않는 키는 무시
        assertTrue(keys("ControlLeft" to true, "ArrowLeft" to true).isEmpty())
        assertTrue(keys("ArrowLeft" to false).isEmpty())
        assertTrue(keys("F5" to true, "Insert" to true).isEmpty())
    }

    @Test fun `끊김 뒤 키 상태 초기화 - 눌린 Shift 가 남지 않는다`() {
        val kb = UniKeyboard()
        kb.onKey("ShiftLeft", true)
        assertTrue(kb.shiftDown())
        kb.reset()
        assertFalse(kb.shiftDown())
    }

    @Test fun `폰에서 노트북으로 보내는 클립보드 메시지`() {
        val ok = UniMessages.clipOut("abc-1", "안녕")!!
        val o = Json.parseObject(ok)
        assertEquals("text", (o["kind"] as Json.Str).v)
        assertEquals("abc-1", (o["uni_id"] as Json.Str).v)
        assertNull(UniMessages.clipOut("abc-1", ""))
        assertNull(UniMessages.clipOut("abc-1", "a".repeat(32 * 1024 + 1)))
        assertTrue(UniMessages.clipOut("abc-1", "a".repeat(32 * 1024)) != null)
    }

    @Test fun `끌기 시작 이벤트 표시`() {
        val e = ScreenMessages.pointerHold(10, 20)
        assertEquals("move", (e["a"] as Json.Str).v)
        assertTrue((e["hold"] as Json.Bool).v)
        assertEquals(-2, ((ScreenMessages.scroll(1, 2, 0, -2))["dx"] as Json.Num).text.toInt())
    }
}
