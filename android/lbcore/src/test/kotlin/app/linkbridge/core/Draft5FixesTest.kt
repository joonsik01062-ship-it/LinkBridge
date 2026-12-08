package app.linkbridge.core

import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 수정 부서(android 2차) 회귀 시험: 사용량 restore 7인자·월 키 로케일, JSON 한도(TV-28), 설정 값 크기 기준(core 37번),
 * DER 경계 검사, ASCII 16진 전용. 기대값은 Rust 코어(serde_json 등)에서 직접 돌려 얻은 것이다.
 */
class Draft5FixesTest {
    private val now = 1_800_000_000_000L // 2027-01 KST
    private val clock = LbClock { now }
    private val cur = Usage.kstMonthKey(now)

    // ---- 1. 사용량 restore ----
    @Test
    fun restoreKeepsSmallCountersAndWarned() {
        val u = MonthlyUsage.restore(clock, cur, 5uL, 7uL, 99_999_999uL, 29_999uL, true)
        assertEquals(cur, u.month())
        assertEquals(5uL, u.reservedBytes())
        assertEquals(7uL, u.downBytes())
        u.tryCountSmall(1uL) // 정확히 한도(1억 바이트·3만 건)에 닿는다
        val q = assertFailsWith<QuotaExceededException> { u.tryCountSmall(0uL) }.q
        assertEquals(QuotaScope.SMALL, q.scope)
        // warned=true이면 80% 이상이어도 경고가 다시 나지 않고, false이면 한 번 난다.
        val hi = Usage.WARN_BYTES
        assertFalse(MonthlyUsage.restore(clock, cur, hi, 0uL, 0uL, 0uL, true).takeWarning())
        val w = MonthlyUsage.restore(clock, cur, hi, 0uL, 0uL, 0uL, false)
        assertTrue(w.takeWarning())
        assertFalse(w.takeWarning())
    }

    @Test
    fun restoreBadMonthDropsEverything() {
        for (bad in listOf("", "2026-1", "2026-13", "2026/12", "abc", "٢٠٢٦-١٢", "-2026-12")) {
            val u = MonthlyUsage.restore(clock, bad, 9uL, 9uL, 99_999_999uL, 29_999uL, true)
            assertEquals(cur, u.month(), bad)
            assertEquals(0uL, u.reservedBytes(), bad)
            assertEquals(0uL, u.downBytes(), bad)
            u.tryCountSmall(Usage.SMALL_LIMIT_BYTES) // 소형 카운터도 0에서 시작
            assertFalse(u.takeWarning(), bad)
        }
    }

    @Test
    fun restorePastMonthRollsEverythingAndFutureIsKept() {
        val past = MonthlyUsage.restore(clock, "2020-01", 9uL, 9uL, 99_999_999uL, 29_999uL, true)
        assertEquals(cur, past.month())
        assertEquals(0uL, past.reservedBytes())
        past.tryCountSmall(Usage.SMALL_LIMIT_BYTES) // 남아 있었다면 한도 초과
        val hi = MonthlyUsage.restore(clock, "2020-01", Usage.WARN_BYTES, 0uL, 0uL, 0uL, true)
        assertEquals(0uL, hi.reservedBytes()) // roll로 warned까지 false로 돌아감
        val fut = MonthlyUsage.restore(clock, "2999-12", 9uL, 8uL, 99_999_999uL, 29_999uL, true)
        assertEquals("2999-12", fut.month())
        assertEquals(9uL, fut.reservedBytes())
        assertEquals(8uL, fut.downBytes())
        fut.tryCountSmall(1uL)
        assertFailsWith<QuotaExceededException> { fut.tryCountSmall(0uL) }
    }

    @Test
    fun monthKeyIsLocaleIndependent() {
        val saved = Locale.getDefault()
        try {
            for (tag in listOf("ar-EG-u-nu-arab", "th-TH-u-nu-thai", "hi-IN-u-nu-deva", "fa-IR-u-nu-arabext")) {
                Locale.setDefault(Locale.forLanguageTag(tag))
                assertEquals("2026-12", Usage.Month(2026L, 12).toString(), tag)
                assertEquals("2027-01", Usage.kstMonthKey(now), tag)
                assertEquals("0987-03", Usage.Month(987L, 3).toString(), tag)
                // 로케일 숫자로 저장된 월 키는 파싱 실패(전부 버림), ASCII 키는 정상.
                val u = MonthlyUsage.restore(clock, "2027-01", 3uL, 0uL, 0uL, 0uL, false)
                assertEquals(3uL, u.reservedBytes(), tag)
            }
        } finally {
            Locale.setDefault(saved)
        }
    }

    // ---- 2. JSON 한도(TV-28) ----
    @Test
    fun tv28JsonLimits() {
        val v = VectorFile.loadJson("tv28_json_limits.json")
        val cases = (v["cases"] as Json.Arr).items
        assertTrue(cases.size >= 13)
        for (cj in cases) {
            val c = cj as Json.Obj
            val name = (c["name"] as Json.Str).v
            val depth = (c["depth"] as? Json.Num)?.asU64()?.toInt() ?: 0
            val body = when ((c["kind"] as Json.Str).v) {
                "nested_objects" -> "{\"a\":".repeat(depth) + "1" + "}".repeat(depth)
                "nested_array_in_object" -> "{\"a\":" + "[".repeat(depth) + "]".repeat(depth) + "}"
                "raw" -> (c["body"] as Json.Str).v
                else -> error("kind $name")
            }
            val r = runCatching { Json.parseObject(body.toByteArray(Charsets.UTF_8)) }
            when ((c["expect"] as Json.Str).v) {
                "ok" -> assertTrue(r.isSuccess, name)
                "malformed" -> assertEquals(ErrorCode.ERR_MALFORMED.code, (r.exceptionOrNull() as FrameException).error.code, name)
                else -> error(name)
            }
        }
    }

    @Test
    fun jsonVeryDeepAndOutOfRangeAndDuplicates() {
        val deep = "[".repeat(200_000)
        assertEquals(1004, assertFailsWith<FrameException> { Json.parse(deep.toByteArray()) }.error.code)
        val deepObj = "{\"a\":".repeat(200_000)
        assertEquals(1004, assertFailsWith<FrameException> { Json.parseObject(deepObj.toByteArray()) }.error.code)
        for (bad in listOf("""{"a":1e400}""", """{"a":-1e400}""", """{"a":1${"0".repeat(400)}}""", """{"a":{"b":1,"b":2}}""", """{"a":[{"k":1,"k":1}]}""")) {
            assertEquals(1004, assertFailsWith<FrameException> { Json.parseObject(bad.toByteArray()) }.error.code, bad)
        }
        for (ok in listOf("""{"a":1E2}""", """{"a":1e308}""", """{"a":0.1e-400}""")) Json.parseObject(ok.toByteArray())
    }

    // ---- 3. 설정 값 크기(compact 재직렬화 바이트 수) ----
    private fun compact(s: String) = String(Json.parse(s.toByteArray()).toBytes(), Charsets.UTF_8)

    @Test
    fun compactSerializationMatchesRust() {
        // 아래 오른쪽 값은 Rust serde_json::to_string(&Value)의 실제 출력.
        val exact = mapOf(
            "1E2" to "100.0",
            "1E+2" to "100.0",
            "-0" to "-0.0",
            "-1.5E-3" to "-0.0015",
            "[ 1 , {\"x\" : null , \"y\":true} ]" to "[1,{\"x\":null,\"y\":true}]",
            "\"\\u0041\\u00e9\\u001f\\ud83d\\ude00\"" to "\"Aé\\u001f😀\"",
            "3.141592653589793" to "3.141592653589793",
            "0.1" to "0.1",
            "1.0" to "1.0",
            "100" to "100",
            "1e308" to "1e+308",
            "1e21" to "1e+21",
            "1e16" to "1e+16",
            "1e15" to "1000000000000000.0",
            "1.5e15" to "1500000000000000.0",
            "1.5e16" to "1.5e+16",
            "1e-5" to "0.00001",
            "1e-6" to "1e-6",
            "1.5e-5" to "0.000015",
            "1.5e-6" to "1.5e-6",
            "5e-324" to "5e-324",
            "1.7976931348623157e308" to "1.7976931348623157e+308",
            "12345678901234567890" to "12345678901234567890",
            "18446744073709551616" to "1.8446744073709552e+19",
            "-9223372036854775808" to "-9223372036854775808",
            "-9223372036854775809" to "-9.223372036854776e+18",
            "0.1e-400" to "0.0",
        )
        for ((src, want) in exact) assertEquals(want, compact(src), src)
        // 객체는 키 순서가 다를 수 있으나(Rust는 정렬) 바이트 수는 같다.
        val o = compact("""{"b":1,"a":[1.0,2.50,1e21,1e-7,0.000015,1e15,12345678901234567890,18446744073709551616]}""")
        assertEquals("""{"a":[1.0,2.5,1e+21,1e-7,0.000015,1000000000000000.0,12345678901234567890,1.2345678901234567e+20],"b":1}""".length, o.length)
    }

    @Test
    fun settingValueLimitUsesCompactBytes() {
        val lim = SettingsLimits.MAX_VALUE_BYTES
        fun within(src: String) = SettingsLimits.valueWithinLimit(Json.parse(src.toByteArray()))
        // 문자열: 따옴표 2바이트 포함 -> 영문 16382자까지.
        assertTrue(within("\"" + "a".repeat(lim - 2) + "\""))
        assertFalse(within("\"" + "a".repeat(lim - 1) + "\""))
        // 멀티바이트: 한글 3바이트
        assertTrue(within("\"" + "한".repeat((lim - 2) / 3) + "\""))
        assertFalse(within("\"" + "한".repeat((lim - 2) / 3 + 1) + "\""))
        // 이스케이프(A)는 원문 6바이트지만 compact로는 1바이트 -> 통과.
        assertTrue(within("\"" + "\\u0041".repeat(lim - 2) + "\""))
        // 정수 배열: [1,1,...]. 원소 n개면 2n+1 바이트.
        val n = (lim - 1) / 2
        assertEquals(lim - 1, Json.parse(("[" + List(n) { "1" }.joinToString(",") + "]").toByteArray()).toBytes().size)
        assertTrue(within("[" + List(n) { "1" }.joinToString(",") + "]"))
        assertFalse(within("[" + List(n + 1) { "1" }.joinToString(",") + "]"))
        // 공백은 세지 않는다.
        assertTrue(within("[" + List(n) { "1" }.joinToString(" , ") + "]"))
        // 중첩 객체
        assertEquals("""{"a":{"b":[1,2]}}""".length, Json.parse("""{ "a" : { "b" : [ 1 , 2 ] } }""".toByteArray()).toBytes().size)
        // 1E2는 5바이트(100.0)로 센다: 3000개면 [100.0,...]= 5*3000+2999+2 = 18001 > 16384 -> 거부(원문 길이 기준이면 통과했을 값).
        val src = "[" + List(3000) { "1E2" }.joinToString(",") + "]"
        assertTrue(src.length < lim)
        assertFalse(within(src))
    }

    // ---- 4. DER 경계 ----
    @Test
    fun derToRsRejectsMalformedWithIllegalArgument() {
        fun der(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }
        val r = ByteArray(32) { 1 }
        val good = EcdsaSig.rsToDer(r + r)
        assertContentEquals(r + r, EcdsaSig.derToRs(good))
        // 모든 접두 잘림
        for (k in 0 until good.size) {
            assertFailsWith<IllegalArgumentException>("trunc $k") { EcdsaSig.derToRs(good.copyOf(k)) }
        }
        // 시퀀스 뒤 쓰레기
        assertFailsWith<IllegalArgumentException> { EcdsaSig.derToRs(good + byteArrayOf(0)) }
        // 시퀀스 길이는 맞지만 안쪽 길이가 바깥을 넘음
        assertFailsWith<IllegalArgumentException> { EcdsaSig.derToRs(der(0x30, 0x0a, 0x02, 0x7f, 1, 2, 3, 4, 5, 6, 7, 8)) }
        assertFailsWith<IllegalArgumentException> { EcdsaSig.derToRs(der(0x30, 0x0a, 0x02, 0x04, 1, 2, 3, 4, 0x02, 0x7f, 1, 2)) }
        // 길이 바이트가 잘림(0x81 뒤 없음)
        assertFailsWith<IllegalArgumentException> { EcdsaSig.derToRs(der(0x30, 0x81, 0x02, 0x02, 0x81, 0, 0, 0, 0, 0)) }
        assertFailsWith<IllegalArgumentException> { EcdsaSig.derToRs(der(0x30, 0x06, 0x02, 0x01, 1, 0x02, 0x01, 1, 9)) }
        // 정수 둘 뒤 시퀀스 안의 남는 바이트
        assertFailsWith<IllegalArgumentException> { EcdsaSig.derToRs(der(0x30, 0x07, 0x02, 0x01, 1, 0x02, 0x01, 1, 9).copyOf(9)) }
        assertFailsWith<IllegalArgumentException> { EcdsaSig.derToRs(ByteArray(0)) }
        assertFailsWith<IllegalArgumentException> { EcdsaSig.derToRs(ByteArray(9)) }
    }

    // ---- 5. ASCII 16진 ----
    @Test
    fun fromHexAcceptsOnlyAscii() {
        assertContentEquals(byteArrayOf(0x0a, 0xFF.toByte(), 0x00), Bytes.fromHex("0aFf00"))
        for (bad in listOf("１２", "٠١", "०१", "０ａ", "g0", "0x", " 1", "1 ", "+1", "-1", "ａｂ")) {
            assertFailsWith<IllegalArgumentException>(bad) { Bytes.fromHex(bad) }
        }
        assertFailsWith<IllegalArgumentException> { Bytes.fromHex("abc") }
        assertFailsWith<IllegalArgumentException> { Bytes.uuidToBytes("١٢٣٤٥٦٧٨-١٢٣٤-١٢٣٤-١٢٣٤-١٢٣٤٥٦٧٨٩٠١٢") }
    }
}
