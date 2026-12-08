package app.linkbridge.core

import java.text.Normalizer
import java.util.Locale

/** 파일명 검증·정규화(규격 5.7). Rust `core/src/filename.rs`와 같은 결과를 낸다(길이는 UTF-8 바이트 기준). */
object Filename {
    const val MAX_NAME_BYTES = 255

    private val RESERVED_PLAIN = listOf("CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$")

    internal fun utf8Len(s: String): Int {
        var n = 0
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            n += when {
                cp < 0x80 -> 1
                cp < 0x800 -> 2
                cp < 0x10000 -> 3
                else -> 4
            }
            i += Character.charCount(cp)
        }
        return n
    }

    internal fun nfc(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFC)

    /** ASCII 대소문자만 무시하는 같음 비교(유니코드 접기 아님). */
    private fun eqAscii(a: String, b: String): Boolean =
        a.length == b.length && a.indices.all { i ->
            val x = a[i]
            val y = b[i]
            x == y || (x.code < 128 && y.code < 128 && x.lowercaseChar() == y.lowercaseChar())
        }

    private fun isReservedStem(stem: String): Boolean {
        if (RESERVED_PLAIN.any { eqAscii(stem, it) }) return true
        val cps = stem.codePoints().toArray()
        if (cps.size != 4) return false
        val prefix = String(cps, 0, 3)
        val d = cps[3]
        return (eqAscii(prefix, "COM") || eqAscii(prefix, "LPT")) &&
            (d in '1'.code..'9'.code || d == 0xB9 || d == 0xB2 || d == 0xB3)
    }

    private fun stemOf(name: String): String = name.substringBefore('.').trimEnd(' ')

    private fun isForbiddenChar(c: Char): Boolean {
        val u = c.code
        return u <= 0x1F || u in 0x7F..0x9F || u in 0x202A..0x202E || u in 0x2066..0x2069 ||
            u == 0x200E || u == 0x200F || u == 0x061C || u in 0x206A..0x206F
    }

    /**
     * 받은 파일명을 검사하고 저장용 이름으로 정리한다. 실패하면 [ErrorCode.ERR_INVALID_FILENAME](3008).
     *
     * 순서: 길이(1~255 바이트) -> 금지 문자(제어·양방향/보이지 않는 서식, `/`, `\`, 드라이브 표기 `^[A-Za-z]:`)는 거절 ->
     * NFC -> Windows 금지 문자 `_` 치환 -> 앞 공백·끝 공백/마침표 제거(비면 거절, `.`/`..` 거절) ->
     * Windows 예약 이름 앞에 `_` -> 255바이트 초과 시 확장자를 살려 줄임.
     */
    fun sanitize(raw: String): String {
        val bad = FrameException(ErrorCode.ERR_INVALID_FILENAME)
        if (raw.isEmpty() || utf8Len(raw) > MAX_NAME_BYTES) throw bad
        if (raw == "." || raw == "..") throw bad
        if (raw.any { isForbiddenChar(it) || it == '/' || it == '\\' }) throw bad
        if (raw.length >= 2 && raw[1] == ':' && (raw[0] in 'a'..'z' || raw[0] in 'A'..'Z')) throw bad
        val replaced = nfc(raw).map { if (it in ":*?\"<>|") '_' else it }.joinToString("")
        val trimmed = replaced.trimStart(' ').trimEnd(' ', '.')
        if (trimmed.isEmpty()) throw bad
        var out = if (isReservedStem(stemOf(trimmed))) "_$trimmed" else trimmed
        if (utf8Len(out) > MAX_NAME_BYTES) {
            out = shorten(out, MAX_NAME_BYTES)
            // 줄이다가 stem이 예약 이름이 될 수 있다(예: `conx.<긴 확장자>` -> `con.<...>`).
            if (isReservedStem(stemOf(out))) out = shorten("_$out", MAX_NAME_BYTES)
        }
        return out
    }

    /** `name`을 최대 `limit`바이트로 줄인다(확장자 보존, 문자 경계). */
    private fun shorten(name: String, limit: Int): String {
        if (utf8Len(name) <= limit) return name
        val (stem, ext) = splitExt(name)
        val extLen = if (ext == null) 0 else utf8Len(ext) + 1
        if (extLen >= limit) return cut(name, limit) // 확장자가 너무 길면 전체를 앞에서 자른다.
        val s = cut(stem, limit - extLen).trimEnd(' ', '.')
        return if (ext != null) "$s.$ext" else s
    }

    /** 코드포인트 경계에서 최대 [max] 바이트까지. */
    private fun cut(s: String, max: Int): String {
        var bytes = 0
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val n = when {
                cp < 0x80 -> 1
                cp < 0x800 -> 2
                cp < 0x10000 -> 3
                else -> 4
            }
            if (bytes + n > max) break
            bytes += n
            i += Character.charCount(cp)
        }
        return s.substring(0, i)
    }

    /** 마지막 `.`을 기준으로 (이름, 확장자). 맨 앞 점(숨김 파일)은 확장자로 보지 않는다. */
    private fun splitExt(name: String): Pair<String, String?> {
        val i = name.lastIndexOf('.')
        return if (i > 0 && i + 1 < name.length) name.substring(0, i) to name.substring(i + 1) else name to null
    }

    /** `이름 (n).확장자` 형태(5.4). 결과는 255바이트 이하. */
    fun withSuffix(name: String, n: Int): String {
        val (stem, ext) = splitExt(name)
        val suffix = " ($n)"
        val extLen = if (ext == null) 0 else utf8Len(ext) + 1
        val budget = maxOf(0, MAX_NAME_BYTES - (suffix.length + extLen))
        val s = cut(stem, budget)
        return if (ext != null) "$s$suffix.$ext" else "$s$suffix"
    }

    /** 확장자 없이 이름 끝에 ` (n)`을 붙인다(폴더 이름용, 5.8). 결과는 255바이트 이하. */
    fun withSuffixNoExt(name: String, n: Int): String {
        val suffix = " ($n)"
        return cut(name, maxOf(0, MAX_NAME_BYTES - suffix.length)) + suffix
    }

    /**
     * 전체 대소문자 접기(full case folding) 근사: 문자마다 `소문자 -> 대문자 -> 소문자`를 적용한다(문맥 없는 코드포인트
     * 단위 변환이라 어말 시그마 규칙이 끼지 않는다). `ß`->`ss`, `ﬁ`->`fi` 등을 포함하고 `ı`는 접지 않는다. 결과는 NFC.
     */
    fun caseFoldFull(s: String): String {
        if (s.all { it.code < 128 }) return s.lowercase(Locale.ROOT)
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            i += Character.charCount(cp)
            if (cp == 0x131) {
                sb.appendCodePoint(cp)
                continue
            }
            // 소문자 -> 대문자 -> 소문자를 단계마다 코드포인트별로 적용한다(문맥 규칙을 피하려고).
            val lower1 = mapCps(String(Character.toChars(cp))) { it.lowercase(Locale.ROOT) }
            val upper = mapCps(lower1) { it.uppercase(Locale.ROOT) }
            sb.append(mapCps(upper) { it.lowercase(Locale.ROOT) })
        }
        return nfc(sb.toString())
    }

    /** 문자열을 코드포인트 하나씩 [f]에 넣어 이어 붙인다. */
    private fun mapCps(s: String, f: (String) -> String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            i += Character.charCount(cp)
            sb.append(f(String(Character.toChars(cp))))
        }
        return sb.toString()
    }

    /** 비교용 키: NFC -> 전체 대소문자 접기 -> NFC. */
    fun collisionKey(name: String): String =
        if (name.all { it.code < 128 }) name.lowercase(Locale.ROOT) else caseFoldFull(nfc(name))

    /**
     * 같은 offer 안에서 NFC+대소문자 접기 결과가 같은 이름을 `이름 (2)`, `(3)`...으로 바꾼다. 입력은 이미 [sanitize]를 통과한
     * 이름이어야 한다. 순서대로 앞 이름이 우선.
     */
    fun dedupeNames(names: List<String>): List<String> {
        val used = HashSet<String>(names.size * 2)
        val next = HashMap<String, Int>()
        val out = ArrayList<String>(names.size)
        for (n in names) {
            if (used.add(collisionKey(n))) {
                out.add(n)
                continue
            }
            var i = next[n] ?: 2
            while (true) {
                val cand = withSuffix(n, i)
                i++
                if (used.add(collisionKey(cand))) {
                    out.add(cand)
                    break
                }
            }
            next[n] = i
        }
        return out
    }
}
