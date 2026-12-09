package app.linkbridge.core

import java.util.Locale

/**
 * 웹 페이지 넘기기(PAGE_HANDOFF 0x0302, PAGE_HANDOFF_ACK 0x0303)의 공용 규칙과 메시지 모양(규격 2.1, 4단계-1).
 * 순수 JVM 코드이고 안드로이드 API를 쓰지 않는다.
 *
 * **URL 규칙**(규격 PAGE_HANDOFF 설명, 노트북 `core::page_handoff::validate_url`과 같은 결과여야 한다):
 * 1. 비어 있으면 거부.
 * 2. UTF-8로 4096바이트를 넘으면 거부.
 * 3. 제어 문자(U+0000~001F, U+007F, U+0080~009F)와 모든 공백(ASCII 공백·탭·줄바꿈, 유니코드 공백·구분자, 줄 바꿈 U+2028/2029)이 하나라도 있으면 거부.
 * 4. 스킴은 `http` 또는 `https`(대소문자 무시) 다음 `://`. 그 밖의 스킴(javascript:, file:, intent:, data: 등)은 거부.
 * 5. 권한부(`://` 뒤 첫 `/`·`?`·`#` 앞까지)에 `@`가 있으면(user:pass@) 거부, 역슬래시(`\`)가 있어도 거부(브라우저는 `/`로 읽는다).
 * 6. 호스트가 비어 있으면(`http://`, `http:///x`, `http://:80`, `http://[]`) 거부.
 * 7. 포트는 보지 않는다(받는 쪽 브라우저가 판단). 주소를 고쳐 쓰지도 않는다(보낼 때 원문 그대로).
 */
object PageHandoff {
    const val MAX_URL_BYTES = 4096
    const val MAX_TITLE_CHARS = 300
    const val MAX_APP_CHARS = 100

    /** `source` 값(규격). 이 조각은 `share_button`만 쓴다. */
    const val SOURCE_SHARE_BUTTON = "share_button"
    val SOURCES = setOf("share_button", "quick_tile", "auto_accessibility", "auto_browser_read")

    /** DEVICE_INFO.features 이름. */
    const val FEATURE = "page_handoff"

    enum class UrlProblem { EMPTY, TOO_LONG, BAD_SCHEME, CONTROL_OR_SPACE, USERINFO, NO_HOST }

    /** [problem]이 null이면 통과. */
    class UrlCheck(val problem: UrlProblem?) {
        val ok: Boolean get() = problem == null
        override fun toString() = problem?.name ?: "OK"
    }

    fun validateUrl(url: String): UrlCheck = UrlCheck(problemOf(url))

    private fun problemOf(url: String): UrlProblem? {
        if (url.isEmpty()) return UrlProblem.EMPTY
        if (url.toByteArray(Charsets.UTF_8).size > MAX_URL_BYTES) return UrlProblem.TOO_LONG
        var i = 0
        while (i < url.length) {
            val cp = url.codePointAt(i)
            if (isControlOrSpace(cp)) return UrlProblem.CONTROL_OR_SPACE
            i += Character.charCount(cp)
        }
        val lower = url.lowercase(Locale.ROOT)
        val rest = when {
            lower.startsWith("https://") -> url.substring(8)
            lower.startsWith("http://") -> url.substring(7)
            else -> return UrlProblem.BAD_SCHEME
        }
        val end = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
        val authority = if (end < 0) rest else rest.substring(0, end)
        if (authority.contains('@')) return UrlProblem.USERINFO
        if (authority.contains('\\')) return UrlProblem.USERINFO
        return if (hostOf(authority).isEmpty()) UrlProblem.NO_HOST else null
    }

    /** `host`, `host:port`, `[v6]`, `[v6]:port`에서 호스트 부분(대괄호 안이 비면 빈 문자열). */
    private fun hostOf(authority: String): String {
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            if (close < 0) return "" // 닫는 괄호가 없으면 호스트 없음으로 본다
            return authority.substring(1, close)
        }
        val colon = authority.indexOf(':')
        return if (colon < 0) authority else authority.substring(0, colon)
    }

    private fun isControlOrSpace(cp: Int): Boolean =
        cp <= 0x1F || cp == 0x7F || cp in 0x80..0x9F ||
            Character.isWhitespace(cp) || Character.isSpaceChar(cp) ||
            cp == 0x2028 || cp == 0x2029

    /**
     * 공유 글에서 첫 http/https 주소 후보를 뽑는다(앞뒤에 글이 붙어 있어도). 공백·`<>"`에서 끝나고, 끝에 붙은 문장부호
     * (`.,;:!?'"”’»` 그리고 짝이 안 맞는 `)]}`)는 뺀다. 후보가 없으면 null. **검증은 하지 않는다**([validateUrl]을 따로 부른다).
     */
    fun extractFirstUrl(text: String?): String? {
        if (text.isNullOrEmpty()) return null
        val lower = text.lowercase(Locale.ROOT)
        var from = 0
        while (true) {
            val h = lower.indexOf("http", from)
            if (h < 0) return null
            val schemeLen = when {
                lower.startsWith("https://", h) -> 8
                lower.startsWith("http://", h) -> 7
                else -> { from = h + 4; continue }
            }
            var e = h + schemeLen
            while (e < text.length) {
                val cp = text.codePointAt(e)
                if (isControlOrSpace(cp) || cp == '<'.code || cp == '>'.code || cp == '"'.code) break
                e += Character.charCount(cp)
            }
            var s = text.substring(h, e)
            s = trimTrailing(s)
            if (s.length > schemeLen) return s
            from = e.coerceAtLeast(h + 4)
        }
    }

    private fun trimTrailing(u: String): String {
        var s = u
        while (s.isNotEmpty()) {
            val c = s.last()
            val drop = when (c) {
                '.', ',', ';', ':', '!', '?', '\'', '”', '’', '»', '」', '』' -> true
                ')' -> s.count { it == ')' } > s.count { it == '(' }
                ']' -> s.count { it == ']' } > s.count { it == '[' }
                '}' -> s.count { it == '}' } > s.count { it == '{' }
                else -> false
            }
            if (!drop) break
            s = s.dropLast(1)
        }
        return s
    }

    /** 화면·기록에 보일 호스트(`https://user.example.com:8080/a?b` -> `user.example.com`). 못 뽑으면 빈 문자열. 주소 전체는 남기지 않는다. */
    fun displayHost(url: String): String {
        val lower = url.lowercase(Locale.ROOT)
        val rest = when {
            lower.startsWith("https://") -> url.substring(8)
            lower.startsWith("http://") -> url.substring(7)
            else -> return ""
        }
        val end = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
        val authority = (if (end < 0) rest else rest.substring(0, end)).substringAfterLast('@')
        return hostOf(authority).lowercase(Locale.ROOT).take(100)
    }

    /** 제목: 제어 문자는 공백으로 바꾸고 앞뒤를 다듬어 300자(코드포인트)로 자른다. 비면 null. */
    fun cleanTitle(title: String?): String? {
        if (title == null) return null
        val sb = StringBuilder()
        var i = 0
        while (i < title.length) {
            val cp = title.codePointAt(i)
            sb.appendCodePoint(if (cp <= 0x1F || cp == 0x7F || cp in 0x80..0x9F || cp == 0x2028 || cp == 0x2029) ' '.code else cp)
            i += Character.charCount(cp)
        }
        val t = sb.toString().trim()
        if (t.isEmpty()) return null
        val cps = t.codePointCount(0, t.length)
        return if (cps <= MAX_TITLE_CHARS) t else t.substring(0, t.offsetByCodePoints(0, MAX_TITLE_CHARS)).trimEnd()
    }
}

/** PAGE_HANDOFF 본문(규격 2.1). `app`은 선택. */
class PageHandoffMsg(val handoffId: String, val url: String, val title: String?, val source: String, val app: String? = null) {
    fun toBytes(): ByteArray {
        val m = LinkedHashMap<String, Json>()
        m["handoff_id"] = Json.Str(handoffId)
        m["url"] = Json.Str(url)
        title?.let { m["title"] = Json.Str(it) }
        m["source"] = Json.Str(source)
        app?.let { m["app"] = Json.Str(it) }
        return Json.Obj(m).toBytes()
    }

    companion object {
        /** 받은 본문을 읽는다(다음 단계: 노트북→폰). 검증 실패는 [FrameException]. */
        fun parse(payload: ByteArray): PageHandoffMsg {
            val f = Fields(Json.parseObject(payload))
            val id = f.req("handoff_id")?.str()
            val url = f.req("url")?.str()
            val title = f.opt("title")?.str()
            val source = f.req("source")?.str()
            val app = f.opt("app")?.str()
            f.done()
            if (uuidOrNull(id!!) == null) throw malformed()
            if (!PageHandoff.validateUrl(url!!).ok) throw malformed()
            if (title != null && title.codePointCount(0, title.length) > PageHandoff.MAX_TITLE_CHARS) throw malformed()
            return PageHandoffMsg(id.lowercase(), url, title, source!!, app)
        }
    }
}

/**
 * PAGE_HANDOFF_ACK 본문. `shown`: 노트북이 화면에 열었거나 표시했는가. 규격이 `reason` 같은 보조 필드를 더 정하면
 * 모르는 필드는 무시하고, 아는 값(`reason`, `state`)만 읽는다. 전부 선택이며 틀린 모양은 무시한다(ACK는 힌트다).
 */
class PageHandoffAck(val handoffId: String, val shown: Boolean, val reason: String? = null, val state: String? = null) {
    fun toBytes(): ByteArray {
        val m = LinkedHashMap<String, Json>()
        m["handoff_id"] = Json.Str(handoffId)
        m["shown"] = Json.Bool(shown)
        reason?.let { m["reason"] = Json.Str(it) }
        state?.let { m["state"] = Json.Str(it) }
        return Json.Obj(m).toBytes()
    }

    companion object {
        fun parse(payload: ByteArray): PageHandoffAck {
            val f = Fields(Json.parseObject(payload))
            val id = f.req("handoff_id")?.str()
            val shown = f.req("shown")?.bool()
            val reason = (f.opt("reason") as? Json.Str)?.v?.take(64)
            val state = (f.opt("state") as? Json.Str)?.v?.take(32)
            f.done()
            if (uuidOrNull(id!!) == null) throw malformed()
            return PageHandoffAck(id.lowercase(), shown!!, reason, state)
        }
    }
}
