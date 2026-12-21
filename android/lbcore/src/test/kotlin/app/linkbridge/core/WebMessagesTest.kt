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
        val all = listOf("ok", "disabled", "no_extension", "timeout", "rate_limited", "busy", "invalid", "too_large", "tab_not_found", "stale", "loading", "blocked", "no_extension_permission", "unsupported", "error", "no_link", "send_failed", "no_answer", "cdp_off", "cdp_no_browser", "cdp_failed")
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
        assertEquals("확장 연결됨", WebMessages.connectionText(r(true, true)))
    }

    @Test fun `웹 유형 번호와 허용 목록`() {
        assertEquals(0x0701, MsgType.WEB_TABS_REQUEST.value); assertEquals(0x0704, MsgType.WEB_RESULT.value)
        assertEquals(MsgType.WEB_CMD, MsgType.fromValue(0x0703))
        assertTrue(MsgType.WEB_CMD in app.linkbridge.core.link.LinkFrames.OUT && MsgType.WEB_TABS_REQUEST in app.linkbridge.core.link.LinkFrames.OUT)
        assertTrue(MsgType.WEB_RESULT in app.linkbridge.core.link.LinkFrames.IN && MsgType.WEB_TABS in app.linkbridge.core.link.LinkFrames.IN)
        assertFalse(app.linkbridge.core.relay.RelayRoutes.allowed(MsgType.WEB_CMD)) // 중계로는 가지 않는다
    }

    @Test fun `이유 코드마다 다음 행동이 담긴 쉬운 말이 있다`() {
        val codes = listOf(
            "switch_off", "browser_closed", "ext_never", "ext_lost", "ext_no_token", "ext_bad_token", "browser_slow", "no_tab",
            "page_changed", "page_loading", "protected_page", "no_site_permission", "cdp_off", "cdp_no_browser", "cdp_failed", "cdp_starting",
        )
        for (c in codes) assertTrue(WebMessages.whyText(c).isNotEmpty(), c)
        assertEquals("", WebMessages.whyText("something_new"))
        // 서로 다른 원인은 서로 다른 안내다(스위치 안내가 모든 실패에 붙던 문제 방지)
        assertEquals(codes.size, codes.map(WebMessages::whyText).toSet().size)
        assertTrue(WebMessages.whyText("switch_off").contains("스위치"))
        assertTrue(WebMessages.whyText("ext_never").contains("설치"))
        assertTrue(WebMessages.whyText("ext_bad_token").contains("연결 암호"))
        assertTrue(WebMessages.whyText("browser_closed").contains("꺼져"))
        // 이유가 있으면 이유를, 없으면 기존 상태 문구를 쓴다. 성공에는 이유를 붙이지 않는다.
        assertEquals(WebMessages.whyText("ext_bad_token"), WebMessages.statusText("no_extension", null, "ext_bad_token"))
        assertEquals(WebMessages.statusText("no_extension"), WebMessages.statusText("no_extension", null, ""))
        assertEquals(WebMessages.statusText("no_extension"), WebMessages.statusText("no_extension", null, "unknown_code"))
        assertEquals("됐어요.", WebMessages.statusText("ok", null, "switch_off"))
    }

    @Test fun `연결 문구는 노트북이 알려 준 이유를 그대로 말한다`() {
        fun r(en: Boolean, ex: Boolean, why: String, status: String = "no_extension", ded: Boolean = false, b: WebMessages.Backends? = null) =
            WebMessages.TabsReply("r", status, null, en, ex, emptyList(), why, ded, b)
        // 스위치는 켜져 있는데 "허용하세요"라고 하면 안 된다
        assertFalse(WebMessages.connectionText(r(true, false, "ext_never")).contains("스위치"))
        assertTrue(WebMessages.connectionText(r(true, false, "ext_bad_token")).contains("연결 암호"))
        assertTrue(WebMessages.connectionText(r(true, false, "browser_closed")).contains("꺼져"))
        assertTrue(WebMessages.connectionText(r(false, false, "switch_off", "disabled")).contains("스위치"))
        // 옛 노트북(why 없음): 확장 안내로
        assertTrue(WebMessages.connectionText(r(true, false, "")).contains("확장"))
        // 확장 없이 전용 창만 열려 있어도 연결됨
        val b = WebMessages.Backends(emptyList(), "running", true)
        assertTrue(WebMessages.connectionText(r(true, false, "", "ok", true, b)).startsWith("전용 창으로 연결됨"))
        assertTrue(WebMessages.connectionText(r(true, false, "", "ok", true, b)).contains("로그인"))
        val b2 = WebMessages.Backends(listOf(WebMessages.ExtBrowser("edge", "Edge", true), WebMessages.ExtBrowser("chrome", "Chrome", false)), "stopped", true)
        assertEquals("확장 연결됨(Edge)", WebMessages.connectionText(r(true, true, "", "ok", false, b2)))
    }

    @Test fun `탭 목록은 브라우저별 이름과 길을 읽는다`() {
        val body = """{"req":"a","status":"ok","enabled":true,"extension":true,"dedicated":true,"why":"",
            "backends":{"ext":[{"browser":"edge","name":"Edge","connected":true}],"cdp":"running","cdp_allowed":true},
            "tabs":[{"id":4294967297,"window_id":4294967298,"title":"메일","host":"mail.example.com","path":"/in","active":true,"minimized":true,"browser":"edge","browser_name":"Edge","backend":"ext"},
                    {"id":1095216660481,"window_id":1095216660481,"title":"전용","host":"b.com","path":"","active":true,"minimized":false,"browser":"dedicated","browser_name":"전용 창 (Edge)","backend":"cdp"},
                    {"id":8589934593,"window_id":8589934594,"title":"크롬 탭","host":"c.com","path":"","active":false,"minimized":false,"browser":"chrome","browser_name":"Chrome","backend":"ext"}]}"""
        val r = WebMessages.parseTabs(body.toByteArray())!!
        assertEquals(3, r.tabs.size)
        assertEquals(4294967297L, r.tabs[0].id) // 이름 공간이 붙은 큰 번호도 그대로
        assertEquals("cdp", r.tabs[1].backend)
        assertTrue(r.dedicated); assertEquals("running", r.backends!!.cdp); assertTrue(WebMessages.canOpenDedicated(r))
        assertEquals(1, r.backends!!.extConnected)
        val g = WebMessages.groupTabs(r.tabs)
        assertEquals(listOf("Edge", "Chrome", "전용 창 (Edge)"), g.map { it.label }) // 전용 창은 맨 뒤
        assertEquals(listOf("확장", "확장", "전용 창"), r.tabs.map(WebMessages::backendLabel).let { listOf(it[0], it[2], it[1]) })
        // 옛 노트북 응답(새 필드 없음)도 읽는다
        val old = WebMessages.parseTabs("""{"req":"a","status":"ok","enabled":true,"extension":true,"tabs":[{"id":3,"window_id":1,"title":"t","host":"h","path":"","active":true,"minimized":false}]}""".toByteArray())!!
        assertEquals("ext", old.tabs[0].backend); assertNull(old.backends); assertFalse(WebMessages.canOpenDedicated(old))
        assertEquals(listOf("브라우저"), WebMessages.groupTabs(old.tabs).map { it.label })
    }

    @Test fun `전용 창 명령과 진짜 클릭 모양`() {
        val d = o(WebMessages.openDedicated("r", "example.com")!!)
        assertEquals(Json.Str("open_dedicated"), d["cmd"]); assertNull(d["tab_id"])
        assertEquals(Json.Str("https://example.com"), (d["args"] as Json.Obj)["url"])
        assertNull(WebMessages.openDedicated("r", "javascript:alert(1)"))
        assertTrue((o(WebMessages.openDedicated("r", null)!!)["args"] as Json.Obj).map.isEmpty())
        assertNull((o(WebMessages.click("r", 1, 2, 3))["args"] as Json.Obj)["trusted"])
        assertEquals(Json.Bool(true), (o(WebMessages.click("r", 1, 2, 3, trusted = true))["args"] as Json.Obj)["trusted"])
        val res = WebMessages.parseResult("""{"req":"a","cmd":"open_dedicated","status":"cdp_off","enabled":true,"extension":false,"why":"cdp_off"}""".toByteArray())!!
        assertEquals("cdp_off", res.why); assertEquals(WebMessages.whyText("cdp_off"), WebMessages.statusText(res.status, res.message, res.why))
    }

    @Test fun `맨 위 한 줄은 짧게 하고 이유는 카드 한 곳에만 보인다`() {
        fun r(en: Boolean, ex: Boolean, why: String, status: String = "no_extension", ded: Boolean = false) =
            WebMessages.TabsReply("r", status, null, en, ex, emptyList(), why, ded, null)
        assertEquals("확인하는 중…", WebMessages.headline(null))
        assertEquals("연결 안 됨", WebMessages.headline(r(true, false, "ext_never")))
        assertEquals("연결 안 됨", WebMessages.headline(r(false, false, "switch_off", "disabled")))
        // 이유 문장은 머리줄에 들어가지 않는다(카드와 겹치지 않게)
        assertFalse(WebMessages.headline(r(true, false, "ext_never")).contains(WebMessages.whyText("ext_never")))
        assertTrue(WebMessages.headline(r(true, false, "", "ok", true)).startsWith("전용 창으로 연결됨"))
        // 탭 응답 실패는 카드, 연결 자체가 없는 실패는 아래 상태 줄
        assertTrue(WebMessages.errorShownInCard("no_extension")); assertTrue(WebMessages.errorShownInCard("cdp_failed"))
        assertFalse(WebMessages.errorShownInCard("ok")); assertFalse(WebMessages.errorShownInCard("no_answer")); assertFalse(WebMessages.errorShownInCard("no_link"))
        // 전용 창을 여는 중이면 다시 시도할 수 있는 실패다
        assertTrue(WebMessages.retryable("loading")); assertTrue(WebMessages.statusText("loading", null, "cdp_starting").contains("여는 중"))
    }

    @Test fun `전용 창을 못 연 구체적 이유와 방식을 읽어 화면 문구에 넣는다`() {
        val body = """{"req":"a","cmd":"open_dedicated","status":"cdp_failed","message":"x","enabled":true,"extension":false,"why":"cdp_failed",
            "why_detail":"Edge: 바로 꺼짐(코드 0) · Edge 새 프로필: 준비 시간 초과","dedicated":false}"""
        val r = WebMessages.parseResult(body.toByteArray())!!
        assertEquals("Edge: 바로 꺼짐(코드 0) · Edge 새 프로필: 준비 시간 초과", r.whyDetail)
        val txt = WebMessages.statusText(r.status, r.message, r.why, r.whyDetail)
        assertTrue(txt.contains("이유: Edge: 바로 꺼짐(코드 0)"), txt)
        assertTrue(txt.contains("자동으로 시도"), txt) // 같은 [다시 시도]만 반복하게 두지 않고 이미 한 일과 다음 행동을 알린다
        assertTrue(WebMessages.retryable(r.status))
        // 옛 노트북(why_detail 없음)은 기존 문구 그대로
        val old = WebMessages.parseResult("""{"req":"a","cmd":"open_dedicated","status":"cdp_failed","enabled":true,"extension":false,"why":"cdp_failed"}""".toByteArray())!!
        assertEquals("", old.whyDetail); assertEquals("", old.dedicatedMode)
        assertEquals(WebMessages.whyText("cdp_failed"), WebMessages.statusText(old.status, old.message, old.why, old.whyDetail))
        // 여는 중 + 재시도 진행 안내
        val tabs = WebMessages.parseTabs("""{"req":"a","status":"loading","enabled":true,"extension":false,"why":"cdp_starting","why_detail":"새 프로필로 다시 여는 중이에요.","tabs":[]}""".toByteArray())!!
        val s = WebMessages.statusText(tabs.status, tabs.message, tabs.why, tabs.whyDetail)
        assertTrue(s.contains("여는 중") && s.contains("(새 프로필로 다시 여는 중이에요.)"), s)
        // 진행 단계(why_step)는 "2/4단계"로 앞에 붙는다. 잘못된 형식·옛 노트북(없음)은 그대로
        val st2 = WebMessages.parseTabs("""{"req":"a","status":"loading","enabled":true,"extension":false,"why":"cdp_starting","why_detail":"새 프로필로 다시 여는 중이에요.","why_step":"2/4","tabs":[]}""".toByteArray())!!
        val s2 = WebMessages.statusText(st2.status, st2.message, st2.why, st2.whyDetail)
        assertTrue(s2.contains("(2/4단계 · 새 프로필로 다시 여는 중이에요.)"), s2)
        val st3 = WebMessages.parseTabs("""{"req":"a","status":"loading","enabled":true,"extension":false,"why":"cdp_starting","why_step":"1/4","tabs":[]}""".toByteArray())!!
        assertTrue(WebMessages.statusText(st3.status, st3.message, st3.why, st3.whyDetail).contains("(1/4단계)"))
        assertEquals("", WebMessages.detailWithStep("cdp_starting", null, "<b>x</b>"))
        assertEquals("", WebMessages.detailWithStep("no_tab", null, "2/4"))
        // 다른 이유 코드에는 상세를 붙이지 않는다
        assertEquals(WebMessages.whyText("no_tab"), WebMessages.whyTextWith("no_tab", "아무 말"))
        // 제어문자·긴 문장은 정리한다
        val messy = WebMessages.parseResult("""{"req":"a","cmd":"x","status":"cdp_failed","why":"cdp_failed","why_detail":"가\n나\u0007다${"z".repeat(400)}"}""".toByteArray())!!
        assertFalse(messy.whyDetail.contains('\n') || messy.whyDetail.contains('\u0007')); assertTrue(messy.whyDetail.length <= 200)
        // 창 없는 모드로 열린 경우
        val hl = WebMessages.parseTabs("""{"req":"a","status":"ok","enabled":true,"extension":false,"dedicated":true,"dedicated_mode":"headless","backends":{"ext":[],"cdp":"running","cdp_allowed":true},"tabs":[]}""".toByteArray())!!
        assertEquals("headless", hl.dedicatedMode)
        assertTrue(WebMessages.connectionText(hl).contains("창 없는 모드"))
        val normal = WebMessages.parseTabs("""{"req":"a","status":"ok","enabled":true,"extension":false,"dedicated":true,"dedicated_mode":"normal","backends":{"ext":[],"cdp":"running","cdp_allowed":true},"tabs":[]}""".toByteArray())!!
        assertFalse(WebMessages.connectionText(normal).contains("창 없는 모드"))
    }
}
