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
    fun `URL 검증 표 전체는 core 시험 입력과 같은 결과다`() {
        val cases = vectors()
        assertTrue(cases.size >= 80, "표가 너무 짧다: ${cases.size}")
        for (c in cases) {
            val name = "${c.getString("name")}: ${c.getString("url")}"
            val r = PageHandoff.validateUrl(c.getString("url"))
            if (c.getBoolean("ok")) {
                val v = r.valid
                assertTrue(r.ok && v != null, "통과해야 함 $name (사유 ${r.problem})")
                assertEquals(c.getString("host"), v.host, "host $name")
                assertEquals(if (c.isNull("port")) null else c.getInt("port"), v.port, "port $name")
                assertEquals(c.getBoolean("host_non_ascii"), v.hostNonAscii, "host_non_ascii $name")
                assertEquals(c.getString("url"), v.url, "원문 그대로 $name")
            } else {
                assertEquals(c.getString("problem"), r.problem?.code, name)
            }
        }
    }

    @Test
    fun `거부 사유 코드는 core 의 UrlReject 코드와 같은 아홉 개`() {
        assertEquals(
            listOf("empty", "too_long", "control_char", "whitespace", "bad_scheme", "no_host", "user_info", "bad_host", "bad_port"),
            PageHandoff.UrlProblem.entries.map { it.code },
        )
    }

    @Test
    fun `길이 경계 4096바이트는 core 시험과 같다`() {
        val prefix = "http://a.com/"
        val ok = prefix + "a".repeat(4096 - prefix.length)
        assertEquals(4096, ok.toByteArray().size)
        assertTrue(PageHandoff.validateUrl(ok).ok)
        assertEquals(UrlProblem.TOO_LONG, PageHandoff.validateUrl(ok + "a").problem)
        // 한글은 3바이트: 바이트로 센다(13 + 4083 = 4096)
        val kr = prefix + "가".repeat(1361)
        assertEquals(4096, kr.toByteArray().size)
        assertTrue(PageHandoff.validateUrl(kr).ok)
        assertEquals(UrlProblem.TOO_LONG, PageHandoff.validateUrl(prefix + "가".repeat(1362)).problem)
        // 아주 길면 다른 검사보다 먼저 너무 길다
        assertEquals(UrlProblem.TOO_LONG, PageHandoff.validateUrl("x".repeat(1_000_000)).problem)
        assertEquals(UrlProblem.TOO_LONG, PageHandoff.validateUrl(" ".repeat(5000)).problem)
        // 호스트 길이: 라벨 63/64자, 전체 253 초과
        assertTrue(PageHandoff.validateUrl("http://" + "a".repeat(63) + ".com").ok)
        assertEquals(UrlProblem.BAD_HOST, PageHandoff.validateUrl("http://" + "a".repeat(64) + ".com").problem)
    }

    @Test
    fun `검사 순서는 길이 빈값 제어 공백 스킴 권한부`() {
        // 제어문자가 공백보다, 공백이 스킴보다, 스킴이 권한부보다 먼저다
        assertEquals(UrlProblem.CONTROL_CHAR, PageHandoff.validateUrl("ftp://a b\n").problem)
        assertEquals(UrlProblem.WHITESPACE, PageHandoff.validateUrl("ftp://a b").problem)
        assertEquals(UrlProblem.BAD_SCHEME, PageHandoff.validateUrl("ftp://u@:99999").problem)
        // 권한부 안: 역슬래시(bad_host) -> @(user_info) -> 호스트 없음 -> 호스트 모양 -> 포트
        assertEquals(UrlProblem.BAD_HOST, PageHandoff.validateUrl("http://u@a\\b").problem)
        assertEquals(UrlProblem.USER_INFO, PageHandoff.validateUrl("http://u@:99999").problem)
        assertEquals(UrlProblem.NO_HOST, PageHandoff.validateUrl("http://:99999").problem)
        assertEquals(UrlProblem.BAD_HOST, PageHandoff.validateUrl("http://a_b!:99999").problem)
        assertEquals(UrlProblem.BAD_PORT, PageHandoff.validateUrl("http://a:99999").problem)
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
        assertEquals(UrlProblem.USER_INFO, PageHandoff.validateUrl(u!!).problem)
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
        assertEquals("", PageHandoff.displayHost("https://u:p@example.com/x"), "사용자 정보가 있는 주소는 보내지 않으므로 호스트도 없다")
        assertEquals("[::1]", PageHandoff.displayHost("http://[::1]:3000/"))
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
        // 잘못된 UUID, 필수 필드 없음. 나쁜 주소는 파싱에서 막지 않는다(받은 쪽이 ACK shown=false를 보내야 하므로 core와 같다).
        fun bad(s: String, code: ErrorCode) {
            val e = runCatching { PageHandoffMsg.parse(s.toByteArray()) }.exceptionOrNull() as? FrameException
            assertEquals(code, e?.error, s)
        }
        bad("""{"handoff_id":"x","url":"https://a.com","source":"share_button"}""", ErrorCode.ERR_MALFORMED)
        assertEquals("javascript:1", PageHandoffMsg.parse("""{"handoff_id":"$id","url":"javascript:1","source":"share_button"}""".toByteArray()).url)
        bad("""{"handoff_id":"$id","source":"share_button"}""", ErrorCode.ERR_MISSING_FIELD)
    }

    @Test
    fun `받은 제목이 300자를 넘으면 형식 오류가 아니라 자른다`() {
        val id = java.util.UUID.randomUUID().toString()
        fun parse(title: String, app: String? = null): PageHandoffMsg {
            val extra = if (app != null) ",\"app\":\"$app\"" else ""
            return PageHandoffMsg.parse("{\"handoff_id\":\"$id\",\"url\":\"https://a.com/\",\"title\":\"$title\"$extra,\"source\":\"share_button\"}".toByteArray())
        }
        assertEquals(300, parse("가".repeat(400)).title!!.length)
        assertEquals(300, parse("😀".repeat(305)).title!!.let { it.codePointCount(0, it.length) })
        assertEquals("가".repeat(300), parse("가".repeat(300)).title)
        assertEquals("a b", parse("a\\nb").title, "제어 문자는 공백으로")
        assertEquals(128, parse("t", "x".repeat(200)).app!!.length)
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
