package app.linkbridge.core

import app.linkbridge.core.PageHandoff.UrlProblem
import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** PAGE_HANDOFF 공용 규칙: URL 검증 표, 공유 글에서 주소 뽑기, 제목 정리, 메시지 모양. 표는 노트북과 같이 쓰는 JSON이다. */
class PageHandoffTest {
    private fun vectors(): List<JSONObject> {
        val text = javaClass.getResourceAsStream("/page_handoff_url_vectors.json")!!.readBytes().toString(Charsets.UTF_8)
        val arr = JSONObject(text).getJSONArray("cases")
        return (0 until arr.length()).map { arr.getJSONObject(it) }
    }

    @Test
    fun `URL 검증 표 전체`() {
        val cases = vectors()
        assertTrue(cases.size >= 40, "표가 너무 짧다: ${cases.size}")
        for (c in cases) {
            val r = PageHandoff.validateUrl(c.getString("url"))
            val want = if (c.getBoolean("ok")) null else UrlProblem.valueOf(c.getString("problem"))
            assertEquals(want, r.problem, "${c.getString("name")}: ${c.getString("url")}")
        }
    }

    @Test
    fun `길이 경계 4096바이트`() {
        val base = "https://example.com/"
        val ok = base + "a".repeat(4096 - base.length)
        assertEquals(4096, ok.toByteArray().size)
        assertTrue(PageHandoff.validateUrl(ok).ok)
        assertEquals(UrlProblem.TOO_LONG, PageHandoff.validateUrl(ok + "a").problem)
        // 한글은 3바이트: 글자 수가 아니라 바이트로 센다
        val kr = base + "가".repeat((4096 - base.length) / 3)
        assertTrue(kr.toByteArray().size <= 4096)
        assertTrue(PageHandoff.validateUrl(kr).ok)
        assertEquals(UrlProblem.TOO_LONG, PageHandoff.validateUrl(kr + "가가").problem)
        assertTrue(PageHandoff.validateUrl(base + "가".repeat(1400)).problem == UrlProblem.TOO_LONG, "1400자 x 3바이트 = 4200바이트")
    }

    @Test
    fun `공유 글에서 첫 주소를 뽑는다`() {
        val cases = mapOf(
            "https://youtu.be/abc" to "https://youtu.be/abc",
            "이거 봐 https://youtu.be/abc?t=3 재밌어" to "https://youtu.be/abc?t=3",
            "제목\nhttps://example.com/a\n더 있음 https://other.com" to "https://example.com/a",
            "(https://example.com/a)" to "https://example.com/a",
            "https://ko.wikipedia.org/wiki/Foo_(bar)" to "https://ko.wikipedia.org/wiki/Foo_(bar)",
            "주소는 https://example.com/a." to "https://example.com/a",
            "http://a.com, 그리고" to "http://a.com",
            "\"https://example.com/q?x=1\"" to "https://example.com/q?x=1",
            "<https://example.com/x>" to "https://example.com/x",
            "HTTPS://EXAMPLE.com/X 입니다" to "HTTPS://EXAMPLE.com/X",
            "http 에 대해 http://x.org 가 첫째" to "http://x.org",
            "https://a.com/한글 경로" to "https://a.com/한글",
            "전화 123 www.example.com" to null,
            "그냥 글" to null,
            "https:// 비었음" to null,
            "" to null,
        )
        for ((text, want) in cases) assertEquals(want, PageHandoff.extractFirstUrl(text), "입력: $text")
        assertNull(PageHandoff.extractFirstUrl(null))
    }

    @Test
    fun `뽑은 첫 주소가 규칙에 안 맞으면 뒤의 것으로 건너뛰지 않는다`() {
        val t = "https://user:pw@a.com/x 그리고 https://b.com/"
        val u = PageHandoff.extractFirstUrl(t)
        assertEquals("https://user:pw@a.com/x", u)
        assertEquals(UrlProblem.USERINFO, PageHandoff.validateUrl(u!!).problem)
    }

    @Test
    fun `제목 정리`() {
        assertNull(PageHandoff.cleanTitle(null))
        assertNull(PageHandoff.cleanTitle("   \n "))
        assertEquals("안녕 세상", PageHandoff.cleanTitle("  안녕\n세상  "))
        val long = "가".repeat(400)
        assertEquals(300, PageHandoff.cleanTitle(long)!!.codePointCount(0, 300))
        assertEquals(300, PageHandoff.cleanTitle(long)!!.length)
        // 이모지(서로게이트 쌍)는 한 글자로 센다
        val emoji = "😀".repeat(305)
        assertEquals(300, PageHandoff.cleanTitle(emoji)!!.let { it.codePointCount(0, it.length) })
    }

    @Test
    fun `표시용 호스트에는 사용자 정보와 경로가 없다`() {
        assertEquals("example.com", PageHandoff.displayHost("https://Example.com:8080/a?b#c"))
        assertEquals("example.com", PageHandoff.displayHost("https://u:p@example.com/x"))
        assertEquals("::1", PageHandoff.displayHost("http://[::1]:3000/"))
        assertEquals("", PageHandoff.displayHost("ftp://x"))
    }

    @Test
    fun `PAGE_HANDOFF 본문 왕복과 형식 오류`() {
        val id = java.util.UUID.randomUUID().toString()
        val m = PageHandoffMsg(id, "https://example.com/", "제목", "share_button", "youtube")
        val back = PageHandoffMsg.parse(m.toBytes())
        assertEquals(id, back.handoffId); assertEquals("제목", back.title); assertEquals("youtube", back.app)
        // 제목·app은 선택
        val j = String(PageHandoffMsg(id, "https://example.com/", null, "share_button").toBytes())
        assertFalse(j.contains("title")); assertFalse(j.contains("\"app\""))
        // 잘못된 UUID, 나쁜 주소, 필수 필드 없음
        fun bad(s: String, code: ErrorCode) {
            val e = runCatching { PageHandoffMsg.parse(s.toByteArray()) }.exceptionOrNull() as? FrameException
            assertEquals(code, e?.error, s)
        }
        bad("""{"handoff_id":"x","url":"https://a.com","source":"share_button"}""", ErrorCode.ERR_MALFORMED)
        bad("""{"handoff_id":"$id","url":"javascript:1","source":"share_button"}""", ErrorCode.ERR_MALFORMED)
        bad("""{"handoff_id":"$id","source":"share_button"}""", ErrorCode.ERR_MISSING_FIELD)
    }

    @Test
    fun `ACK 본문은 모르는 필드를 무시하고 필수만 본다`() {
        val id = java.util.UUID.randomUUID().toString()
        val a = PageHandoffAck.parse("""{"handoff_id":"$id","shown":false,"reason":"blocked","extra":1,"state":"x"}""".toByteArray())
        assertEquals(false, a.shown); assertEquals("blocked", a.reason)
        assertEquals(true, PageHandoffAck.parse("""{"handoff_id":"$id","shown":true}""".toByteArray()).shown)
        val e = runCatching { PageHandoffAck.parse("""{"handoff_id":"$id"}""".toByteArray()) }.exceptionOrNull() as? FrameException
        assertEquals(ErrorCode.ERR_MISSING_FIELD, e?.error)
    }
}
