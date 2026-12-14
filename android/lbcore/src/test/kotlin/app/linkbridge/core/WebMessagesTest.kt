package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebMessagesTest {
    private fun o(b: ByteArray) = Json.parseObject(b)

    @Test fun `명령 모양`() {
        val c = o(WebMessages.click("r1", 7, 42, 3))
        assertEquals(Json.Str("r1"), c["req"]); assertEquals(Json.Str("click"), c["cmd"]); assertEquals(Json.Num("7"), c["tab_id"])
        val a = c["args"] as Json.Obj
        assertEquals(Json.Num("42"), a["snap"]); assertEquals(Json.Num("3"), a["el"])
        val t = o(WebMessages.type("r2", 7, 42, 3, "안녕", true)!!)
        assertEquals(Json.Str("안녕"), (t["args"] as Json.Obj)["text"]); assertEquals(Json.Bool(true), (t["args"] as Json.Obj)["enter"])
        val s = o(WebMessages.scroll("r3", 7, "down"))
        assertNull((s["args"] as Json.Obj)["px"])
        assertEquals(Json.Num("10000"), (o(WebMessages.scroll("r3", 7, "up", 99999))["args"] as Json.Obj)["px"])
        assertEquals(Json.Str("tabs").let { "tabs" }, "tabs")
        assertEquals(Json.Str("r9"), o(WebMessages.tabsRequest("r9"))["req"])
        assertEquals(Json.Bool(false), (o(WebMessages.activate("r", 1))["args"] as Json.Obj)["restore"])
    }

    @Test fun `새 탭은 탭 번호가 없다`() {
        val n = o(WebMessages.newTab("r", "example.com")!!)
        assertNull(n["tab_id"])
        assertEquals(Json.Str("https://example.com"), (n["args"] as Json.Obj)["url"])
        assertNull((o(WebMessages.newTab("r", null)!!)["args"] as Json.Obj)["url"])
        assertNull(WebMessages.newTab("r", "javascript:alert(1)"))
    }

    @Test fun `글자 500자 제한`() {
        assertNotNull(WebMessages.type("r", 1, 1, 1, "가".repeat(500), false))
        assertNull(WebMessages.type("r", 1, 1, 1, "가".repeat(501), false))
        assertNull(WebMessages.type("r", 1, 1, 1, "a\u0000b", false))
        assertNotNull(WebMessages.type("r", 1, 1, 1, "줄1\n줄2", false))
        assertNotNull(WebMessages.type("r", 1, 1, 1, "😀".repeat(500), false)) // 이모지는 한 글자로 센다(노트북과 같다)
        assertNull(WebMessages.type("r", 1, 1, 1, "😀".repeat(501), false))
    }

    @Test fun `주소 다듬기는 http와 https만`() {
        assertEquals("https://example.com", WebMessages.normalizeUrl(" example.com "))
        assertEquals("http://a.com/x?y=1", WebMessages.normalizeUrl("http://a.com/x?y=1"))
        assertEquals("https://localhost:3000/a", WebMessages.normalizeUrl("localhost:3000/a"))
        for (bad in listOf("", "  ", "javascript:alert(1)", "file:///c:/x", "chrome://settings", "data:text/html,x", "ftp://a.com", "a b.com", "https://", "https://u@a.com/", "https://a.com/\"", "https://a.com\\x"))
            assertNull(WebMessages.normalizeUrl(bad), bad)
        assertNotNull(WebMessages.normalizeUrl("https://a.com/" + "a".repeat(1986)))
        assertNull(WebMessages.normalizeUrl("https://a.com/" + "a".repeat(1987)))
        assertNull(WebMessages.navigate("r", 1, "javascript:alert(1)"))
        assertNotNull(WebMessages.navigate("r", 1, "naver.com"))
    }

    @Test fun `요청 번호는 규칙에 맞는다`() {
        val a = WebMessages.newReq(); val b = WebMessages.newReq()
        assertTrue(a != b && a.length <= 64 && a.all { it.isLetterOrDigit() })
    }

    @Test fun `탭 목록 읽기`() {
        val r = WebMessages.parseTabs(
            """{"req":"p1","status":"ok","enabled":true,"extension":true,"tabs":[
            {"id":5,"window_id":2,"title":"제목","host":"a.com","path":"/x","active":true,"minimized":true},
            {"title":"id 없음"},{"id":6,"window_id":2,"title":"둘째","host":"b.com","path":"","active":false,"minimized":false,"extra":1}]}""".toByteArray(),
        )!!
        assertEquals("p1", r.req); assertTrue(r.enabled && r.extension)
        assertEquals(2, r.tabs.size)
        assertEquals(WebMessages.Tab(5, 2, "제목", "a.com", "/x", true, true), r.tabs[0])
        val off = WebMessages.parseTabs("""{"req":"p2","status":"disabled","message":"m","enabled":false,"extension":false,"tabs":[]}""".toByteArray())!!
        assertEquals("disabled", off.status); assertFalse(off.enabled); assertEquals(0, off.tabs.size)
        assertNull(WebMessages.parseTabs("""{"status":"ok"}""".toByteArray()))
        assertNull(WebMessages.parseTabs("쓰레기".toByteArray()))
    }

    @Test fun `요소 목록 읽기와 검색`() {
        val r = WebMessages.parseResult(
            """{"req":"p3","cmd":"snapshot","status":"ok","enabled":true,"extension":true,"data":{"snap":12,"title":"T","host":"a.com","truncated":true,"elements":[
            {"n":1,"role":"button","label":"로그인","kind":""},{"n":2,"role":"input","label":"검색어","kind":"search"},{"n":0,"role":"x","label":"번호 0","kind":""},{"n":3,"role":"link","label":"Hello World","kind":""}]}}""".toByteArray(),
        )!!
        assertTrue(r.ok)
        val s = r.snapshot!!
        assertEquals(12L, s.snap); assertTrue(s.truncated); assertEquals(3, s.elements.size)
        assertEquals(listOf("로그인"), WebMessages.filter(s.elements, " 로그 ").map { it.label })
        assertEquals(listOf("Hello World"), WebMessages.filter(s.elements, "hello").map { it.label })
        assertEquals(3, WebMessages.filter(s.elements, "").size)
        assertEquals(listOf("검색어"), WebMessages.filter(s.elements, "입력칸").map { it.label })
        assertTrue(WebMessages.isTextField(s.elements[1]) && !WebMessages.isTextField(s.elements[0]))
    }

    @Test fun `새 탭과 사진 결과`() {
        val n = WebMessages.parseResult("""{"req":"a","cmd":"new_tab","status":"ok","data":{"tab_id":77}}""".toByteArray())!!
        assertEquals(77L, n.newTabId)
        val shot = WebMessages.parseResult("""{"req":"a","cmd":"screenshot","status":"ok","data":{"mime":"image/jpeg","b64":"QUJD","w":3,"h":2}}""".toByteArray())!!
        assertEquals("ABC", String(shot.shot!!.jpeg)); assertEquals(3, shot.shot!!.width)
        assertNull(WebMessages.parseResult("""{"req":"a","cmd":"screenshot","status":"ok","data":{"mime":"image/png","b64":"QUJD"}}""".toByteArray())!!.shot)
        assertNull(WebMessages.parseResult("""{"req":"a","cmd":"screenshot","status":"ok","data":{"mime":"image/jpeg","b64":"!!!"}}""".toByteArray())!!.shot)
    }

    @Test fun `상태 문구는 모든 상태에서 쉬운 말이다`() {
        val all = listOf("ok", "disabled", "no_extension", "timeout", "rate_limited", "busy", "invalid", "too_large", "tab_not_found", "stale", "loading", "blocked", "no_extension_permission", "unsupported", "error", "no_link", "send_failed", "no_answer")
        for (s in all) assertFalse(WebMessages.statusText(s).contains("알 수 없는"), s)
        assertTrue(WebMessages.statusText("weird").contains("알 수 없는"))
        assertEquals("실패했어요. (더 이상 뒤로 갈 곳이 없어요.)", WebMessages.statusText("error", "더 이상 뒤로 갈 곳이 없어요."))
        assertEquals("됐어요.", WebMessages.statusText("ok", "무시"))
        assertTrue(WebMessages.retryable("timeout") && !WebMessages.retryable("blocked") && !WebMessages.retryable("disabled"))
    }

    @Test fun `연결 문구`() {
        assertTrue(WebMessages.connectionText(null).contains("확인"))
        fun r(en: Boolean, ex: Boolean) = WebMessages.TabsReply("r", "ok", null, en, ex, emptyList())
        assertTrue(WebMessages.connectionText(r(false, true)).contains("꺼져"))
        assertTrue(WebMessages.connectionText(r(true, false)).contains("확장"))
        assertEquals("브라우저 확장 연결됨", WebMessages.connectionText(r(true, true)))
    }

    @Test fun `웹 유형 번호와 허용 목록`() {
        assertEquals(0x0701, MsgType.WEB_TABS_REQUEST.value); assertEquals(0x0704, MsgType.WEB_RESULT.value)
        assertEquals(MsgType.WEB_CMD, MsgType.fromValue(0x0703))
        assertTrue(MsgType.WEB_CMD in app.linkbridge.core.link.LinkFrames.OUT && MsgType.WEB_TABS_REQUEST in app.linkbridge.core.link.LinkFrames.OUT)
        assertTrue(MsgType.WEB_RESULT in app.linkbridge.core.link.LinkFrames.IN && MsgType.WEB_TABS in app.linkbridge.core.link.LinkFrames.IN)
        assertFalse(app.linkbridge.core.relay.RelayRoutes.allowed(MsgType.WEB_CMD)) // 중계로는 가지 않는다
    }
}
