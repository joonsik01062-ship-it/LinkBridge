package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UniInputTest {
    /** 입력칸을 흉내 내 키 시퀀스를 적용한다(영문 `a`~`z`는 두벌식 자모로 쳐진다). */
    private fun type(lang: String, keys: String): String {
        val kb = UniKeyboard()
        if (lang == "ko") kb.onKey("HangulMode", true).also { kb.onKey("HangulMode", false) }
        var field = ""
        for (ch in keys) {
            val shift = ch.isUpperCase()
            if (shift) kb.onKey("ShiftLeft", true)
            val code = if (ch == ' ') "Space" else "Key${ch.uppercaseChar()}"
            for (a in kb.onKey(code, true)) field = apply(field, a)
            kb.onKey(code, false)
            if (shift) kb.onKey("ShiftLeft", false)
        }
        return field
    }

    private fun apply(field: String, a: UniKeyboard.Action): String = when (a) {
        is UniKeyboard.Action.Edit -> when {
            a.backspace -> field.dropLast(1)
            a.replace.isNotEmpty() && field.endsWith(a.replace) -> field.dropLast(a.replace.length) + a.insert
            else -> field + a.insert
        }
        else -> field
    }

    @Test fun `한글 조합 기본 단어`() {
        assertEquals("가나다", type("ko", "rkskek"))
        assertEquals("한글", type("ko", "gksrmf"))
        assertEquals("안녕", type("ko", "dkssud"))
        assertEquals("과", type("ko", "rhk"))
        assertEquals("밥", type("ko", "qkq"))
        assertEquals("가사", type("ko", "rktk"))
        assertEquals("한국어", type("ko", "gksrnrdj"))
    }

    @Test fun `겹받침과 받침 넘기기`() {
        assertEquals("읽", type("ko", "dlfr"))
        assertEquals("닭", type("ko", "ekfr"))
        assertEquals("읽어", type("ko", "dlfrdj")) // 겹받침 뒤쪽이 다음 글자 초성으로
        assertEquals("값", type("ko", "rkqt"))
        assertEquals("앉", type("ko", "dksw")) // ㅇㅏㄴㅈ
        assertEquals("뭐", type("ko", "anj"))
        assertEquals("의", type("ko", "dml"))
    }

    @Test fun `쌍자음과 쌍모음 shift`() {
        assertEquals("빠", type("ko", "Qk"))
        assertEquals("깨", type("ko", "Ro"))
        assertEquals("걔", type("ko", "rO"))
    }

    @Test fun `공백과 영문은 조합을 끊는다`() {
        assertEquals("한 글", type("ko", "gks rmf"))
        assertEquals("hello", type("en", "hello"))
        assertEquals("Hello", type("en", "Hello"))
    }

    @Test fun `백스페이스는 자모 단위로 되돌린다`() {
        val kb = UniKeyboard()
        kb.onKey("HangulMode", true)
        var f = ""
        for (c in listOf("KeyG", "KeyK", "KeyS")) for (a in kb.onKey(c, true)) f = apply(f, a) // 한
        assertEquals("한", f)
        for (a in kb.onKey("Backspace", true)) f = apply(f, a)
        assertEquals("하", f)
        for (a in kb.onKey("Backspace", true)) f = apply(f, a)
        assertEquals("ㅎ", f)
        for (a in kb.onKey("Backspace", true)) f = apply(f, a)
        assertEquals("", f)
        f = "abc"
        for (a in kb.onKey("Backspace", true)) f = apply(f, a)
        assertEquals("ab", f) // 조합 중이 아니면 글자 하나
    }

    @Test fun `읽 백스페이스`() {
        val c = HangulComposer()
        "dlfr".forEach { c.input(HangulComposer.jamoFor(it, false)!!) }
        assertEquals("읽", c.composing)
        assertEquals("일", c.backspace()!!.composing)
        assertEquals("이", c.backspace()!!.composing)
        assertEquals("ㅇ", c.backspace()!!.composing)
        assertEquals("", c.backspace()!!.composing)
        assertNull(c.backspace())
    }

    @Test fun `한영 키와 단축키`() {
        val kb = UniKeyboard()
        assertEquals("en", kb.lang)
        assertEquals(listOf<UniKeyboard.Action>(UniKeyboard.Action.Lang("ko")), kb.onKey("HangulMode", true))
        kb.onKey("HangulMode", false)
        assertEquals(listOf<UniKeyboard.Action>(UniKeyboard.Action.Lang("en")), kb.onKey("HangulMode", true))
        kb.onKey("ControlLeft", true)
        assertEquals(listOf<UniKeyboard.Action>(UniKeyboard.Action.Paste), kb.onKey("KeyV", true))
        assertEquals(listOf<UniKeyboard.Action>(UniKeyboard.Action.Copy), kb.onKey("KeyC", true))
        assertTrue(kb.onKey("KeyZ", true).isEmpty())
        kb.onKey("ControlLeft", false)
        kb.onKey("AltLeft", true)
        assertEquals(listOf<UniKeyboard.Action>(UniKeyboard.Action.Recents), kb.onKey("Tab", true))
        kb.onKey("AltLeft", false)
        assertEquals(listOf<UniKeyboard.Action>(UniKeyboard.Action.Home), kb.onKey("MetaLeft", true))
        assertEquals(listOf<UniKeyboard.Action>(UniKeyboard.Action.Back), kb.onKey("Escape", true))
        assertEquals(listOf<UniKeyboard.Action>(UniKeyboard.Action.Nav("ArrowLeft")), kb.onKey("ArrowLeft", true)) // 방향키는 커서/포커스 이동
    }

    @Test fun `기호와 숫자`() {
        assertEquals('!', UniKeyboard.usChar("Digit1", true, false))
        assertEquals('1', UniKeyboard.usChar("Digit1", false, false))
        assertEquals('?', UniKeyboard.usChar("Slash", true, false))
        assertEquals('A', UniKeyboard.usChar("KeyA", false, true))
        assertEquals('a', UniKeyboard.usChar("KeyA", true, true))
        assertNull(UniKeyboard.usChar("F5", false, false))
    }

    @Test fun `가상 커서 가장자리에서 멈추고 밀면 돌아가기`() {
        val c = VirtualCursor(1080, 2400, "left")
        c.enter("left", 5000)
        assertEquals(VirtualCursor.INSET, c.x)
        assertEquals(1199.5f, c.y, 1f)
        assertNull(c.move(-3, 0)) // 한 번 밀어서는 안 돌아간다
        assertEquals(2f, c.x)
        var exit: Int? = null
        repeat(40) { if (exit == null) exit = c.move(-5, 0) }
        assertNotNull(exit)
        assertTrue(exit!! in 4900..5100)
    }

    @Test fun `돌아가려다 안쪽으로 움직이면 누적이 지워진다`() {
        val c = VirtualCursor(1080, 2400, "left")
        c.enter("left", 0)
        repeat(5) { c.move(-5, 0) }
        c.move(30, 0)
        assertNull(c.move(-5, 0))
        assertEquals(0, c.normX().coerceAtMost(0))
    }

    @Test fun `가상 커서는 화면 밖으로 안 나간다`() {
        val c = VirtualCursor(100, 200, "left")
        c.enter("left", 10000)
        c.move(500, 500)
        assertTrue(c.x <= 99f && c.y <= 199f)
        assertTrue(c.normY() in 9900..10000)
    }

    @Test fun `메시지 만들기와 읽기`() {
        val s = UniMessages.parseStart(Json.Obj(linkedMapOf(
            "uni_id" to Json.Str("A1b2-c3"), "v" to Json.Num("1"),
            "layout" to Json.Obj(linkedMapOf("peer_side" to Json.Str("right"))),
            "emergency" to Json.Str("Ctrl+Alt+Shift+F12"),
            "caps" to Json.Obj(linkedMapOf("clip" to Json.Bool(true), "ime" to Json.Arr(listOf(Json.Str("hangul2"))))),
        )).toBytes())!!
        assertEquals("a1b2-c3", s.uniId); assertEquals("right", s.peerSide); assertTrue(s.clip); assertTrue(s.hangul)
        assertEquals("left", UniMessages.facingEdge(s.peerSide))
        assertNull(UniMessages.parseStart("""{"uni_id":"x","layout":{"peer_side":"diagonal"}}""".toByteArray()))
        assertNull(UniMessages.parseStart("""{"uni_id":"../x","layout":{"peer_side":"left"}}""".toByteArray()))
        val a = Json.parseObject(UniMessages.accept("u", true, null, 1080, 2400, 2.75f, 0, true, true, true, "ko"))
        assertEquals(Json.Bool(true), a["accept"]); assertNull(a["reason"])
        val r = Json.parseObject(UniMessages.accept("u", false, "disabled", 0, 0, 0f, 0, false, false, false, "ko"))
        assertEquals(Json.Str("disabled"), r["reason"])
        val f = UniMessages.parseFocus("""{"uni_id":"u","seq":3,"to":"peer","edge":"left","pos":99999}""".toByteArray())!!
        assertEquals("peer", f.to); assertEquals(10000, f.pos)
        assertNull(UniMessages.parseFocus("""{"uni_id":"u","to":"nowhere"}""".toByteArray()))
        val back = Json.parseObject(UniMessages.focusLocal("u", 1, "left", -5, "edge"))
        assertEquals(Json.Str("local"), back["to"]); assertEquals(Json.Num("0"), back["pos"])
        val i = UniMessages.parseInput("""{"session_id":"U","seq":1,"events":[{"k":"rel","dx":1,"dy":2},"x",{"k":"btn"}]}""".toByteArray())!!
        assertEquals("u", i.sessionId); assertEquals(2, i.events.size)
        assertNull(UniMessages.parseInput("""{"events":[]}""".toByteArray()))
        assertNull(UniMessages.parseClip("""{"uni_id":"u","kind":"url","text":"x"}""".toByteArray()))
        assertEquals("hi", UniMessages.parseClip("""{"uni_id":"u","kind":"text","text":"hi"}""".toByteArray())!!.text)
        assertFalse(UniMessages.state("u", "ko", true, 0, "on").isEmpty())
        assertEquals("u", UniMessages.parseUniId(UniMessages.beat("u", 1, 2)))
    }

    @Test fun `통합 입력 메시지는 중계 금지이고 번호가 맞다`() {
        val uni = listOf(MsgType.UNI_START, MsgType.UNI_ACCEPT, MsgType.UNI_FOCUS, MsgType.UNI_STATE, MsgType.UNI_BEAT, MsgType.UNI_STOP, MsgType.UNI_CLIP)
        for (t in uni) {
            assertTrue(t.value in 0x0800..0x08FF)
            assertFalse(app.linkbridge.core.relay.RelayRoutes.allowed(t))
            assertEquals(t, MsgType.fromValue(t.value))
        }
    }

    @Test fun `폰에서 노트북으로 가는 UNI_CLIP 은 보낼 수 있는 종류에 들어 있다`() {
        assertTrue(MsgType.UNI_CLIP in app.linkbridge.core.link.LinkFrames.UNI_OUT)
        assertTrue(MsgType.UNI_CLIP in app.linkbridge.core.link.LinkFrames.OUT)
    }
}
