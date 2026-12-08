package app.linkbridge.core

import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * 규격 1.6 JSON 규칙용 엄격 파서와 값 트리(Rust `json.rs`와 같은 동작).
 * 중복 키(모든 깊이)·잘못된 UTF-8·후행 쉼표·선행 0·후행 쓰레기를 거부한다. 제품 코드에는 외부 JSON 라이브러리가
 * 없으므로(안드로이드의 org.json은 느슨하고 JVM 단위 시험에서는 쓸 수 없다) 직접 구현했다.
 * 숫자는 원문 텍스트를 그대로 들고 있어 `50.0`과 `50`을 구별한다(정수 필드는 정수 표기만 받는다).
 */
sealed class Json {
    object Null : Json() {
        override fun toString() = "null"
    }

    data class Bool(val v: Boolean) : Json()

    /** 숫자 원문. 값 비교는 수치로 한다. */
    class Num(val text: String) : Json() {
        /** 0 이상 정수 표기(`-`·소수점·지수 없음)이고 u64에 들어가면 그 값. 아니면 null. */
        fun asU64(): ULong? = if (text.isNotEmpty() && text.all { it in '0'..'9' }) text.toULongOrNull() else null

        override fun equals(other: Any?): Boolean =
            other is Num && (text == other.text || runCatching { BigDecimal(text).compareTo(BigDecimal(other.text)) == 0 }.getOrDefault(false))

        override fun hashCode(): Int = runCatching { BigDecimal(text).stripTrailingZeros().hashCode() }.getOrDefault(text.hashCode())
        override fun toString() = text
    }

    data class Str(val v: String) : Json()
    data class Arr(val items: List<Json>) : Json()

    /** 키 순서는 들어온 순서를 보존하지만 동등 비교는 순서와 무관하다(Map 비교). */
    data class Obj(val map: Map<String, Json>) : Json() {
        operator fun get(k: String): Json? = map[k]
    }

    /** 컴팩트 직렬화(UTF-8). 문자열 이스케이프는 serde_json과 같다. */
    fun toBytes(): ByteArray = StringBuilder().also { write(it) }.toString().toByteArray(Charsets.UTF_8)

    override fun toString(): String = StringBuilder().also { write(it) }.toString()

    private fun write(sb: StringBuilder) {
        when (this) {
            Null -> sb.append("null")
            is Bool -> sb.append(if (v) "true" else "false")
            is Num -> sb.append(canonicalNumber(text))
            is Str -> writeString(sb, v)
            is Arr -> {
                sb.append('[')
                items.forEachIndexed { i, x -> if (i > 0) sb.append(','); x.write(sb) }
                sb.append(']')
            }
            is Obj -> {
                sb.append('{')
                var first = true
                for ((k, x) in map) {
                    if (!first) sb.append(',')
                    first = false
                    writeString(sb, k)
                    sb.append(':')
                    x.write(sb)
                }
                sb.append('}')
            }
        }
    }

    companion object {
        /** u64를 JSON 숫자로. */
        fun num(v: ULong): Json = Num(v.toString())
        fun num(v: Long): Json = Num(v.toString())

        /** u64 문자열 필드용(1.6: uint64는 십진 문자열). */
        fun u64Str(v: ULong): Json = Str(v.toString())

        private fun writeString(sb: StringBuilder, s: String) {
            sb.append('"')
            for (c in s) {
                when {
                    c == '"' -> sb.append("\\\"")
                    c == '\\' -> sb.append("\\\\")
                    c == '\n' -> sb.append("\\n")
                    c == '\r' -> sb.append("\\r")
                    c == '\t' -> sb.append("\\t")
                    c == '\b' -> sb.append("\\b")
                    c == '\u000C' -> sb.append("\\f")
                    c < ' ' -> sb.append("\\u%04x".format(c.code))
                    else -> sb.append(c)
                }
            }
            sb.append('"')
        }

        /**
         * 최대 중첩 단계(객체·배열 각각 1단계, 최상위 객체가 1단계). serde_json의 재귀 한도 128과 같아 127단계까지
         * 허용하고 128단계부터 거부한다(core/OPEN_QUESTIONS 36, TV-28).
         */
        private const val MAX_DEPTH = 127

        /**
         * serde_json(`Value` 재직렬화)이 내보내는 숫자 표기. 정수(i64/u64 범위)는 그대로, `-0`은 `-0.0`, 그 밖은 f64 최단 표기
         * (ryu 규칙: 자릿수 길이+지수 kk가 -5 < kk <= 16이면 십진 표기(정수값이면 `.0` 붙임), 아니면 `d.ddde+X`/`e-X`).
         * Rust와 자릿수를 맞추려는 것이며, 최단 자릿수는 BigDecimal 반올림으로 직접 구한다(JDK 버전 무관).
         */
        internal fun canonicalNumber(text: String): String {
            val intForm = text.isNotEmpty() && text.removePrefix("-").let { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }
            if (intForm) {
                if (text == "-0") return "-0.0"
                if (text.toLongOrNull() != null || text.toULongOrNull() != null) return text
            }
            val d = text.toDouble()
            if (d == 0.0) return if (1.0 / d < 0) "-0.0" else "0.0"
            val neg = d < 0
            val a = Math.abs(d)
            val exact = java.math.BigDecimal(a)
            var bd = exact
            for (p in 1..17) { // 다시 같은 f64로 읽히는 가장 짧은 자릿수(가장 가까운 값)
                val r = exact.round(java.math.MathContext(p, java.math.RoundingMode.HALF_EVEN))
                if (r.toDouble() == a) { bd = r; break }
            }
            bd = bd.stripTrailingZeros()
            val digits = bd.unscaledValue().toString()
            val k = -bd.scale()
            val kk = digits.length + k
            val body = when {
                k >= 0 && kk <= 16 -> digits + "0".repeat(k) + ".0"
                kk in 1..16 -> digits.substring(0, kk) + "." + digits.substring(kk)
                kk > -5 && kk <= 0 -> "0." + "0".repeat(-kk) + digits
                else -> {
                    val e = kk - 1
                    val m = if (digits.length == 1) digits else digits[0] + "." + digits.substring(1)
                    m + "e" + (if (e < 0) "-" else "+") + Math.abs(e)
                }
            }
            return if (neg) "-$body" else body
        }

        /** 어떤 JSON 값이든 엄격하게 파싱한다. 실패하면 [ErrorCode.ERR_MALFORMED]. */
        fun parse(payload: ByteArray): Json {
            val text = try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(payload)).toString()
            } catch (e: CharacterCodingException) {
                throw FrameException(ErrorCode.ERR_MALFORMED)
            }
            val p = Parser(text)
            val v = p.value(0)
            p.skipWs()
            if (p.i != text.length) throw bad()
            return v
        }

        /** 제어 프레임 본문을 JSON 객체로(객체가 아니면 1004). */
        fun parseObject(payload: ByteArray): Obj = parse(payload) as? Obj ?: throw bad()

        private fun bad() = FrameException(ErrorCode.ERR_MALFORMED)

        private class Parser(val s: String) {
            var i = 0

            fun skipWs() {
                while (i < s.length && (s[i] == ' ' || s[i] == '\t' || s[i] == '\n' || s[i] == '\r')) i++
            }

            fun value(depth: Int): Json {
                skipWs()
                if (i >= s.length) throw bad()
                return when (val c = s[i]) {
                    '{' -> obj(depth)
                    '[' -> arr(depth)
                    '"' -> Str(string())
                    't' -> lit("true", Bool(true))
                    'f' -> lit("false", Bool(false))
                    'n' -> lit("null", Null)
                    else -> if (c == '-' || c in '0'..'9') number() else throw bad()
                }
            }

            private fun lit(w: String, v: Json): Json {
                if (!s.startsWith(w, i)) throw bad()
                i += w.length
                return v
            }

            private fun number(): Json {
                val st = i
                if (s[i] == '-') i++
                if (i >= s.length) throw bad()
                if (s[i] == '0') i++
                else if (s[i] in '1'..'9') while (i < s.length && s[i] in '0'..'9') i++
                else throw bad()
                if (i < s.length && s[i] == '.') {
                    i++
                    val d = i
                    while (i < s.length && s[i] in '0'..'9') i++
                    if (i == d) throw bad()
                }
                if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                    i++
                    if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                    val d = i
                    while (i < s.length && s[i] in '0'..'9') i++
                    if (i == d) throw bad()
                }
                val text = s.substring(st, i)
                if (text.toDouble().isInfinite()) throw bad() // f64 범위 밖(1e400 등): serde_json은 거부
                return Num(text)
            }

            private fun string(): String {
                i++ // 여는 따옴표
                val sb = StringBuilder()
                while (true) {
                    if (i >= s.length) throw bad()
                    val c = s[i++]
                    when {
                        c == '"' -> return sb.toString()
                        c < ' ' -> throw bad()
                        c == '\\' -> {
                            if (i >= s.length) throw bad()
                            when (s[i++]) {
                                '"' -> sb.append('"')
                                '\\' -> sb.append('\\')
                                '/' -> sb.append('/')
                                'b' -> sb.append('\b')
                                'f' -> sb.append('\u000C')
                                'n' -> sb.append('\n')
                                'r' -> sb.append('\r')
                                't' -> sb.append('\t')
                                'u' -> {
                                    val u = hex4()
                                    if (u in 0xD800..0xDBFF) {
                                        // 상위 서로게이트 뒤에는 \\uDC00..DFFF가 와야 한다.
                                        if (!s.startsWith("\\u", i)) throw bad()
                                        i += 2
                                        val lo = hex4()
                                        if (lo !in 0xDC00..0xDFFF) throw bad()
                                        sb.append(u.toChar()).append(lo.toChar())
                                    } else if (u in 0xDC00..0xDFFF) {
                                        throw bad()
                                    } else sb.append(u.toChar())
                                }
                                else -> throw bad()
                            }
                        }
                        else -> sb.append(c)
                    }
                }
            }

            private fun hex4(): Int {
                if (i + 4 > s.length) throw bad()
                var v = 0
                repeat(4) {
                    val d = Character.digit(s[i++], 16)
                    if (d < 0) throw bad()
                    v = v * 16 + d
                }
                return v
            }

            private fun arr(depth: Int): Json {
                if (depth >= MAX_DEPTH) throw bad()
                i++
                val out = ArrayList<Json>()
                skipWs()
                if (i < s.length && s[i] == ']') { i++; return Arr(out) }
                while (true) {
                    out.add(value(depth + 1))
                    skipWs()
                    if (i >= s.length) throw bad()
                    when (s[i++]) {
                        ',' -> continue
                        ']' -> return Arr(out)
                        else -> throw bad()
                    }
                }
            }

            private fun obj(depth: Int): Json {
                if (depth >= MAX_DEPTH) throw bad()
                i++
                val m = LinkedHashMap<String, Json>()
                skipWs()
                if (i < s.length && s[i] == '}') { i++; return Obj(m) }
                while (true) {
                    skipWs()
                    if (i >= s.length || s[i] != '"') throw bad()
                    val k = string()
                    skipWs()
                    if (i >= s.length || s[i++] != ':') throw bad()
                    val v = value(depth + 1)
                    if (m.containsKey(k)) throw bad() // 중복 키(모든 깊이)
                    m[k] = v
                    skipWs()
                    if (i >= s.length) throw bad()
                    when (s[i++]) {
                        ',' -> continue
                        '}' -> return Obj(m)
                        else -> throw bad()
                    }
                }
            }
        }
    }
}
