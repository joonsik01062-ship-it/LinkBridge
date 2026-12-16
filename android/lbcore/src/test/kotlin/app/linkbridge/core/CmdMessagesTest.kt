package app.linkbridge.core

import app.linkbridge.core.link.LinkFrames
import app.linkbridge.core.relay.RelayRoutes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CmdMessagesTest {
    private fun obj(b: ByteArray) = Json.parseObject(b)
    private fun j(s: String) = s.toByteArray(Charsets.UTF_8)

    @Test
    fun msgTypesAreLanOnlyAndInFrameSets() {
        assertEquals(0x0D01, MsgType.CMD_REQ.value)
        assertEquals(0x0D02, MsgType.CMD_STATE.value)
        assertEquals(MsgType.CMD_REQ, MsgType.fromValue(0x0D01))
        for (t in listOf(MsgType.CMD_REQ, MsgType.CMD_STATE)) assertFalse(RelayRoutes.allowed(t), "$t 는 중계 금지")
        assertTrue(MsgType.CMD_REQ in LinkFrames.OUT && MsgType.CMD_REQ in LinkFrames.CMD_OUT)
        assertTrue(MsgType.CMD_STATE in LinkFrames.IN && MsgType.CMD_STATE in LinkFrames.CMD_IN)
        assertFalse(MsgType.CMD_STATE in LinkFrames.OUT)
    }

    @Test
    fun requestIdsAreUniqueAndValid() {
        val ids = (1..200).map { CmdMessages.newReq() }
        assertEquals(200, ids.toSet().size)
        assertTrue(ids.all { CmdMessages.validReq(it) })
        assertFalse(CmdMessages.validReq("short"))
        assertFalse(CmdMessages.validReq("has space1"))
    }

    @Test
    fun runEncodesAndValidates() {
        val req = CmdMessages.newReq()
        val o = obj(CmdMessages.run(req, "  dir /w  ")!!)
        assertEquals(Json.Str(req), o["req"])
        assertEquals(Json.Str("run"), o["kind"])
        assertEquals(Json.Str("dir /w"), o["text"])
        assertNull(CmdMessages.run(req, "   "))
        assertNull(CmdMessages.run(req, "a\nb"))
        assertNull(CmdMessages.run(req, "a\u001bb"))
        assertNull(CmdMessages.run(req, "a‮b"))
        assertNull(CmdMessages.run(req, "a".repeat(2001)))
        assertNotNull(CmdMessages.run(req, "가".repeat(2000)))
        assertNull(CmdMessages.run("x", "dir"))
        assertNotNull(CmdMessages.run(req, "echo\ttab"))
    }

    @Test
    fun safeCancelListEncode() {
        val req = CmdMessages.newReq()
        val o = obj(CmdMessages.safe(req, "open_url", "https://example.com")!!)
        assertEquals(Json.Str("safe"), o["kind"]); assertEquals(Json.Str("open_url"), o["action"]); assertEquals(Json.Str("https://example.com"), o["arg"])
        assertNull(CmdMessages.safe(req, "format_disk"))
        assertEquals(Json.Str("list"), obj(CmdMessages.list(req)!!)["kind"])
        val target = CmdMessages.newReq()
        assertEquals(Json.Str(target), obj(CmdMessages.cancel(req, target)!!)["target"])
        assertNull(CmdMessages.cancel(req, "bad"))
    }

    @Test
    fun parseDoneStateAndTruncation() {
        val s = CmdMessages.parseState(j("""{"req":"c0123456789abcdef","status":"done","exit":3,"out":"hi\n","truncated":true,"timed_out":false,"cancelled":false,"ms":12}"""))!!
        assertEquals("done", s.status); assertEquals(3, s.exit); assertEquals("hi\n", s.out); assertTrue(s.truncated); assertEquals(12, s.ms); assertTrue(s.terminal)
        val t = CmdMessages.parseState(j("""{"req":"c0123456789abcdef","status":"done","exit":null,"out":"","timed_out":true}"""))!!
        assertNull(t.exit); assertTrue(t.timedOut)
        assertEquals(-1, CmdMessages.parseState(j("""{"status":"done","exit":-1}"""))!!.exit)
    }

    @Test
    fun parseWaitingErrorAndList() {
        val w = CmdMessages.parseState(j("""{"req":"c0123456789abcdef","status":"approval_wait","secs":60,"danger":true}"""))!!
        assertFalse(w.terminal); assertTrue(w.danger)
        val e = CmdMessages.parseState(j("""{"req":null,"status":"error","error":"disabled","message":"x"}"""))!!
        assertNull(e.req); assertTrue(e.terminal); assertEquals("disabled", e.error)
        val l = CmdMessages.parseState(j("""{"req":"c0123456789abcdef","status":"list","mode":"safe","via":"either","busy":false,"registered":[{"id":"n","name":"메모장"},{"x":1}]}"""))!!
        assertEquals("safe", l.mode); assertEquals(listOf(CmdMessages.Reg("n", "메모장")), l.registered)
        assertNull(CmdMessages.parseState(j("not json")))
        assertNull(CmdMessages.parseState(j("""{"req":"c0123456789abcdef"}""")))
    }

    @Test
    fun errorTextsAreFriendly() {
        assertTrue(CmdMessages.errorText("disabled", null).contains("켜"))
        assertNotEquals("", CmdMessages.errorText("something_new", null))
        assertEquals("직접", CmdMessages.errorText("too_long", "직접"))
    }

    @Test
    fun historyKeepsTwentyAndDedupes() {
        var h = emptyList<CmdMessages.Entry>()
        for (i in 1..25) h = CmdMessages.addHistory(h, CmdMessages.Entry(i.toLong(), "cmd$i", "exit 0"))
        assertEquals(20, h.size); assertEquals("cmd25", h[0].text); assertEquals("cmd6", h.last().text)
        h = CmdMessages.addHistory(h, CmdMessages.Entry(99, "cmd10", "exit 1"))
        assertEquals(20, h.size); assertEquals("cmd10", h[0].text); assertEquals(1, h.count { it.text == "cmd10" })
        val back = CmdMessages.historyFromJson(CmdMessages.historyToJson(h))
        assertEquals(h, back)
        assertEquals(emptyList(), CmdMessages.historyFromJson("garbage"))
    }

    @Test
    fun quickActionIsAllowedAndCarriesOnlyAnId() {
        val b = obj(assertNotNull(CmdMessages.safe("req00001", "quick", "notepad")))
        assertEquals("quick", (b["action"] as Json.Str).v)
        assertEquals("notepad", (b["arg"] as Json.Str).v)
        assertNull(CmdMessages.safe("req00001", "quick_x", "notepad"))
    }

    @Test
    fun listReplyParsesQuickItemsAndOldLaptopHasNone() {
        val s = assertNotNull(CmdMessages.parseState(j("""{"req":"list0001","status":"list","mode":"free","quick":[{"id":"notepad","name":"메모장"},{"id":"calc","name":"계산기"},{"x":1}],"registered":[]}""")))
        assertEquals(listOf("notepad", "calc"), s.quick.map { it.id })
        assertEquals("메모장", s.quick[0].name)
        val old = assertNotNull(CmdMessages.parseState(j("""{"req":"list0002","status":"list","mode":"free"}""")))
        assertTrue(old.quick.isEmpty())
    }

    @Test
    fun doneReplyCarriesHintLaunchedAndWaitSeconds() {
        val d = assertNotNull(CmdMessages.parseState(j("""{"req":"req00001","status":"done","exit":9009,"out":"","hint":"명령을 찾지 못했어요","launched":false}""")))
        assertEquals(9009, d.exit)
        assertEquals("명령을 찾지 못했어요", d.hint)
        assertFalse(d.launched)
        val l = assertNotNull(CmdMessages.parseState(j("""{"req":"req00001","status":"done","exit":null,"launched":true}""")))
        assertTrue(l.launched)
        assertNull(l.exit)
        val w = assertNotNull(CmdMessages.parseState(j("""{"req":"req00001","status":"approval_wait","secs":60,"message":"노트북에서 눌러 주세요"}""")))
        assertEquals(60, w.secs)
        assertEquals("노트북에서 눌러 주세요", w.message)
    }

    @Test
    fun resultHeadNamesTheOutcome() {
        assertEquals("끝났어요 (종료 코드 0)", CmdMessages.resultHead(0, false, false))
        assertTrue(CmdMessages.resultHead(1, false, false).contains("종료 코드 1"))
        assertTrue(CmdMessages.resultHead(null, true, false).contains("시간"))
        assertTrue(CmdMessages.resultHead(null, false, true).contains("띄웠"))
        assertTrue(CmdMessages.resultHead(null, false, false).contains("알 수 없"))
    }

    @Test
    fun spawnFailureShowsTheLaptopReason() {
        assertEquals("프로그램을 찾을 수 없어요 [NotFound]", CmdMessages.errorText("spawn_failed", "프로그램을 찾을 수 없어요 [NotFound]"))
        assertTrue(CmdMessages.errorText("spawn_failed", null).contains("시작하지 못했어요"))
    }
}
