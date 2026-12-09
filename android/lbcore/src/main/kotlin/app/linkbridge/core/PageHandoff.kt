package app.linkbridge.core

import java.util.Locale

/**
 * 웹 페이지 넘기기(PAGE_HANDOFF 0x0302, PAGE_HANDOFF_ACK 0x0303)의 공용 규칙과 메시지 모양(규격 2.1·2.5, 4단계-1).
 * 순수 JVM 코드이고 안드로이드 API를 쓰지 않는다.
 *
 * **URL 검사는 노트북과 같은 결과여야 한다**: `core/src/page_handoff.rs`의 `validate_url`을 그대로 옮겼다(docs/STATE.md "4단계-1 공용 규칙").
 * 검사 순서(고정): 길이(UTF-8 4096바이트 초과) -> 빈 값 -> 제어문자(Cc, 제로폭·방향 전환·소프트 하이픈) -> 공백(유니코드 공백 포함) ->
 * 스킴(`http`/`https` 대소문자 무시 + `://`) -> 권한부(`/?#` 앞까지: 역슬래시 -> bad_host; 경로·질의·조각의 역슬래시·큰따옴표 -> control_char, `@` -> user_info, 호스트 비어 있음 -> no_host,
 * 호스트 모양 -> bad_host, 포트 1~65535 -> bad_port). 주소를 고쳐 쓰지 않는다(보낼 때 원문 그대로).
 * 같은 입력 표는 `android/lbcore/src/test/resources/page_handoff_url_vectors.json`(core 시험의 입력을 옮긴 것)이다.
 */
object PageHandoff {
    const val MAX_URL_BYTES = 4096
    const val MAX_TITLE_CHARS = 300
    const val MAX_APP_CHARS = 128

    /** `source` 값(규격). 이 조각은 `share_button`만 쓴다. */
    const val SOURCE_SHARE_BUTTON = "share_button"
    val SOURCES = setOf("share_button", "quick_tile", "auto_accessibility", "auto_browser_read")

    /** DEVICE_INFO.features 이름. */
    const val FEATURE = "page_handoff"

    /** 거부 사유. [code]는 core `UrlReject::code()`와 같은 문자열이다. */
    enum class UrlProblem(val code: String) {
        EMPTY("empty"), TOO_LONG("too_long"), CONTROL_CHAR("control_char"), WHITESPACE("whitespace"), BAD_SCHEME("bad_scheme"),
        NO_HOST("no_host"), USER_INFO("user_info"), BAD_HOST("bad_host"), BAD_PORT("bad_port"),
    }

    /** 검사를 통과한 주소. [url]은 받은 그대로, [host]는 소문자(끝 점 하나 제거, IPv6는 `[..]`, IDN은 변환 안 함). */
    class ValidUrl(val url: String, val https: Boolean, val host: String, val port: Int?, val hostNonAscii: Boolean)

    /** [problem]이 null이면 통과([valid]가 있다). */
    class UrlCheck(val problem: UrlProblem?, val valid: ValidUrl? = null) {
        val ok: Boolean get() = problem == null
        override fun toString() = problem?.code ?: "ok"
    }

    private class Reject(val problem: UrlProblem) : Exception(null, null, false, false)

    fun validateUrl(url: String): UrlCheck = try {
        UrlCheck(null, check(url))
    } catch (r: Reject) {
        UrlCheck(r.problem)
    }

    private fun check(input: String): ValidUrl {
        if (input.toByteArray(Charsets.UTF_8).size > MAX_URL_BYTES) throw Reject(UrlProblem.TOO_LONG)
        if (input.isEmpty()) throw Reject(UrlProblem.EMPTY)
        forEachCodePoint(input) { if (isControl(it) || isInvisibleFormat(it)) throw Reject(UrlProblem.CONTROL_CHAR) }
        forEachCodePoint(input) { if (isUnicodeWhiteSpace(it)) throw Reject(UrlProblem.WHITESPACE) }
        // 스킴: 첫 ':' 앞이 http/https(ASCII 대소문자 무시), 뒤가 "//"
        val colon = input.indexOf(':')
        if (colon < 0) throw Reject(UrlProblem.BAD_SCHEME)
        val schemeText = input.substring(0, colon)
        val https = when {
            asciiEqIgnoreCase(schemeText, "http") -> false
            asciiEqIgnoreCase(schemeText, "https") -> true
            else -> throw Reject(UrlProblem.BAD_SCHEME)
        }
        val afterColon = input.substring(colon + 1)
        if (!afterColon.startsWith("//")) throw Reject(UrlProblem.BAD_SCHEME)
        val rest = afterColon.substring(2)
        val end = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
        val authority = if (end < 0) rest else rest.substring(0, end)
        if (authority.contains('\\')) throw Reject(UrlProblem.BAD_HOST)
        // 경로·질의·조각의 역슬래시와 큰따옴표도 거부한다(브라우저가 `\`를 `/`로 읽어 호스트가 달라지거나, 윈도 명령행에서 인자가 갈라질 수 있다).
        // 호스트 자리의 `"`는 호스트 글자 검사에서 bad_host가 된다. core `validate_url`과 같은 순서다.
        val tail = rest.substring(authority.length)
        if (tail.contains('\\') || tail.contains('"')) throw Reject(UrlProblem.CONTROL_CHAR)
        if (authority.contains('@')) throw Reject(UrlProblem.USER_INFO)
        val (hostRaw, portRaw) = splitHostPort(authority)
        if (hostRaw.isEmpty()) throw Reject(UrlProblem.NO_HOST)
        val host = normalizeHost(hostRaw)
        val port = portRaw?.let { parsePort(it) }
        return ValidUrl(input, https, host, port, host.any { it.code > 0x7F })
    }

    private inline fun forEachCodePoint(s: String, f: (Int) -> Unit) {
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            f(cp)
            i += Character.charCount(cp)
        }
    }

    /** 유니코드 Cc(제어 문자): U+0000~001F, U+007F~009F. */
    private fun isControl(cp: Int) = cp <= 0x1F || cp in 0x7F..0x9F

    private fun isInvisibleFormat(cp: Int) =
        cp in 0x200B..0x200F || cp in 0x202A..0x202E || cp in 0x2060..0x2064 || cp in 0x2066..0x2069 || cp == 0xFEFF || cp == 0x00AD

    /** 유니코드 White_Space 속성(Rust `char::is_whitespace`와 같다). */
    private fun isUnicodeWhiteSpace(cp: Int) =
        cp in 0x09..0x0D || cp == 0x20 || cp == 0x85 || cp == 0xA0 || cp == 0x1680 || cp in 0x2000..0x200A ||
            cp == 0x2028 || cp == 0x2029 || cp == 0x202F || cp == 0x205F || cp == 0x3000

    /** ASCII 글자만 대소문자를 무시한다(유니코드 접기로 `httpſ` 같은 글자가 http로 읽히지 않게). */
    private fun asciiEqIgnoreCase(a: String, lowerAscii: String): Boolean {
        if (a.length != lowerAscii.length) return false
        for (i in a.indices) {
            var c = a[i]
            if (c in 'A'..'Z') c = c + 32
            if (c != lowerAscii[i]) return false
        }
        return true
    }

    /** 권한부 -> (호스트, 포트 문자열). 대괄호 IPv6 지원. */
    private fun splitHostPort(a: String): Pair<String, String?> {
        if (a.startsWith("[")) {
            val inner = a.substring(1)
            val close = inner.indexOf(']')
            if (close < 0) throw Reject(UrlProblem.BAD_HOST)
            val host = a.substring(0, close + 2)
            val after = inner.substring(close + 1)
            if (after.isEmpty()) return host to null
            if (!after.startsWith(":")) throw Reject(UrlProblem.BAD_HOST)
            return host to after.substring(1)
        }
        val i = a.indexOf(':')
        return if (i < 0) a to null else a.substring(0, i) to a.substring(i + 1)
    }

    private fun parsePort(p: String): Int {
        if (p.isEmpty() || p.toByteArray(Charsets.UTF_8).size > 5 || !p.all { it in '0'..'9' }) throw Reject(UrlProblem.BAD_PORT)
        val n = p.toInt()
        if (n !in 1..65535) throw Reject(UrlProblem.BAD_PORT)
        return n
    }

    private fun normalizeHost(h0: String): String {
        if (h0.startsWith("[")) {
            val inner = h0.substring(1, h0.length - 1)
            val ok = inner.isNotEmpty() && inner.contains(':') &&
                inner.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
            if (!ok) throw Reject(UrlProblem.BAD_HOST)
            return h0.lowercase(Locale.ROOT)
        }
        val h = if (h0.endsWith(".")) h0.dropLast(1) else h0
        if (h.isEmpty() || h.toByteArray(Charsets.UTF_8).size > 253) throw Reject(UrlProblem.BAD_HOST)
        val lower = h.lowercase(Locale.ROOT)
        for (label in lower.split('.')) {
            if (label.isEmpty() || label.codePointCount(0, label.length) > 63 || label.startsWith("-") || label.endsWith("-")) throw Reject(UrlProblem.BAD_HOST)
            forEachCodePoint(label) { cp ->
                val ok = if (cp < 0x80) {
                    (cp in '0'.code..'9'.code) || (cp in 'a'.code..'z'.code) || (cp in 'A'.code..'Z'.code) || cp == '-'.code || cp == '_'.code
                } else {
                    Character.isAlphabetic(cp) || Character.getType(cp).let {
                        it == Character.DECIMAL_DIGIT_NUMBER.toInt() || it == Character.LETTER_NUMBER.toInt() || it == Character.OTHER_NUMBER.toInt()
                    }
                }
                if (!ok) throw Reject(UrlProblem.BAD_HOST)
            }
        }
        return lower
    }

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
                if (isControl(cp) || isUnicodeWhiteSpace(cp) || cp == '<'.code || cp == '>'.code || cp == '"'.code) break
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

    /** 화면·기록에 보일 호스트(`https://user.example.com:8080/a?b` -> `user.example.com`). 검사에 못 통과하면 빈 문자열. 주소 전체는 남기지 않는다. */
    fun displayHost(url: String): String = validateUrl(url).valid?.host?.take(100) ?: ""

    /** 받은 글(제목·앱 이름): 앞에서 [max] 코드포인트만 남기고 제어 문자(Cc)는 공백으로 바꾼다. 다듬지는 않는다(core `clean_text`와 같다). */
    fun cleanText(s: String, max: Int): String {
        val sb = StringBuilder()
        var i = 0
        var n = 0
        while (i < s.length && n < max) {
            val cp = s.codePointAt(i)
            sb.appendCodePoint(if (isControl(cp)) ' '.code else cp)
            i += Character.charCount(cp)
            n++
        }
        return sb.toString()
    }

    /** 제목: 제어 문자는 공백으로 바꾸고 앞뒤를 다듬어 300자(코드포인트)로 자른다. 비면 null. */
    fun cleanTitle(title: String?): String? {
        if (title == null) return null
        val sb = StringBuilder()
        var i = 0
        while (i < title.length) {
            val cp = title.codePointAt(i)
            sb.appendCodePoint(if (isControl(cp) || cp == 0x2028 || cp == 0x2029) ' '.code else cp)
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
        /** 받은 본문을 읽는다(다음 단계: 노트북→폰). 형식 오류는 [FrameException]. **URL은 여기서 검사하지 않는다**(거부해도 ACK `shown=false`를 보내야 하므로, core와 같다). */
        fun parse(payload: ByteArray): PageHandoffMsg {
            val f = Fields(Json.parseObject(payload))
            val id = f.req("handoff_id")?.str()
            val url = f.req("url")?.str()
            val title = f.opt("title")?.str()
            val source = f.req("source")?.str()
            val app = f.opt("app")?.str()
            f.done()
            if (uuidOrNull(id!!) == null) throw malformed()
            // core와 같다: 길면 자르고(형식 오류 아님) 제어 문자는 공백으로 바꾼다.
            return PageHandoffMsg(
                id.lowercase(), url!!, title?.let { PageHandoff.cleanText(it, PageHandoff.MAX_TITLE_CHARS) }, source!!,
                app?.let { PageHandoff.cleanText(it, PageHandoff.MAX_APP_CHARS) },
            )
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
