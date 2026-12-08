package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** QR payload(4.3)와 수동 주소 입력 검증. */
class PairQrTest {
    private val now = 1_765_000_000L
    private val fp = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90"
    private val id = "5f0c2a1e-8c52-4f6e-9a2b-1d3c4e5f6a7b"

    private fun payload(
        lb: Any? = 1, id: Any? = this.id, fp: Any? = this.fp, host: Any? = "192.168.0.12", port: Any? = 47810,
        code: Any? = "Q7K29XMD4P8RZT3V", exp: Any? = now + 100, extra: String = "",
    ): String {
        fun v(x: Any?) = when (x) { null -> null; is String -> "\"$x\""; else -> x.toString() }
        val parts = listOf("lb" to lb, "id" to id, "fp" to fp, "host" to host, "port" to port, "code" to code, "exp" to exp)
            .mapNotNull { (k, x) -> v(x)?.let { "\"$k\":$it" } }
        val json = "{" + parts.joinToString(",") + extra + "}"
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
    }

    private fun reason(text: String, at: Long = now): QrError = assertFailsWith<QrParseException> { PairQr.parse(text, at) }.reason

    @Test
    fun specExampleParses() {
        val p = PairQr.parse(payload(), now)
        assertEquals(id, p.deviceId); assertEquals(fp, p.fpHex); assertEquals("192.168.0.12", p.host)
        assertEquals(47810, p.port); assertEquals("Q7K29XMD4P8RZT3V", p.code); assertEquals(now + 100, p.expSec)
        assertFalse(p.toString().contains("Q7K2"), "코드는 문자열 표현에 넣지 않는다")
    }

    @Test
    fun paddedAndUnpaddedBase64urlBothAccepted() {
        val raw = payload()
        val padded = raw + "=".repeat((4 - raw.length % 4) % 4)
        assertNotNull(PairQr.parse(padded, now))
        assertNotNull(PairQr.parse("  $raw\n", now))
    }

    @Test
    fun codeIsNormalizedAndFpLowercased() {
        val p = PairQr.parse(payload(code = "q7k2-9xmd-4p8r-zt3v", fp = fp.uppercase()), now)
        assertEquals("Q7K29XMD4P8RZT3V", p.code); assertEquals(fp, p.fpHex)
        assertEquals(QrError.BAD_CODE, reason(payload(code = "Q7K29XMD4P8RZT3U"))) // U는 알파벳 밖
        assertEquals(QrError.BAD_CODE, reason(payload(code = "SHORT")))
    }

    @Test
    fun expiryBoundaryPlusMinus60Seconds() {
        // exp + 60초까지 허용, 61초부터 만료
        assertNotNull(PairQr.parse(payload(exp = now - 60), now))
        assertEquals(QrError.EXPIRED, reason(payload(exp = now - 61)))
        // 아주 먼 미래(시계가 크게 틀림)
        assertNotNull(PairQr.parse(payload(exp = now + 180), now))
        assertEquals(QrError.CLOCK_SKEW, reason(payload(exp = now + 181)))
    }

    @Test
    fun fieldValidation() {
        assertEquals(QrError.UNSUPPORTED, reason(payload(lb = 2)))
        assertEquals(QrError.MALFORMED, reason(payload(lb = "1")))
        assertEquals(QrError.MALFORMED, reason(payload(id = "not-a-uuid")))
        assertEquals(QrError.MALFORMED, reason(payload(fp = fp.take(16)))) // 앞 16자만으로는 고정할 수 없다
        assertEquals(QrError.MALFORMED, reason(payload(fp = "g".repeat(64))))
        assertEquals(QrError.MALFORMED, reason(payload(port = 0)))
        assertEquals(QrError.MALFORMED, reason(payload(port = 65536)))
        assertEquals(QrError.MALFORMED, reason(payload(port = "47810")))
        assertEquals(QrError.MALFORMED, reason(payload(exp = null)))
        assertEquals(QrError.MALFORMED, reason(payload(host = null)))
        assertEquals(QrError.MALFORMED, reason(payload(exp = -1)))
    }

    @Test
    fun onlyPrivateLiteralAddressesAreAccepted() {
        for (h in listOf("10.1.2.3", "172.16.0.1", "172.31.255.254", "192.168.1.1", "169.254.10.10", "fd12:3456:789a::1", "fc00::1", "fe80::1")) {
            assertNotNull(PairQr.parse(payload(host = h), now), h)
        }
        for (h in listOf(
            "8.8.8.8", "172.15.0.1", "172.32.0.1", "192.169.0.1", "127.0.0.1", "0.0.0.0", "255.255.255.255", "100.64.0.1",
            "example.com", "my-laptop.local", "192.168.0", "192.168.0.256", "192.168.0.01", "::1", "2001:db8::1", "fd00::1%wlan0", "", "[fd00::1]",
        )) {
            assertEquals(QrError.NOT_PRIVATE_ADDRESS, reason(payload(host = h)), h)
        }
        // 시험 전용 플래그에서만 루프백
        assertNotNull(PairQr.parse(payload(host = "127.0.0.1"), now, allowLoopback = true))
    }

    @Test
    fun garbageIsNotLinkBridge() {
        for (t in listOf("", "hello world", "https://example.com/x", "!!!!", "e30", "W10", "bnVsbA")) {
            assertEquals(QrError.NOT_LINKBRIDGE, reason(t), t)
        }
        assertEquals(QrError.NOT_LINKBRIDGE, reason("A".repeat(5000)))
        // 중복 키 JSON은 거부
        val dup = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("""{"lb":1,"lb":1}""".toByteArray())
        assertEquals(QrError.NOT_LINKBRIDGE, reason(dup))
    }

    @Test
    fun encodeParseRoundTrip() {
        val p = PairQrPayload(id, fp, "192.168.0.12", 47810, "Q7K29XMD4P8RZT3V", now + 50)
        val q = PairQr.parse(PairQr.encode(p), now)
        assertEquals(p.host, q.host); assertEquals(p.port, q.port); assertEquals(p.code, q.code)
    }

    @Test
    fun manualAddressParsing() {
        assertEquals(47810, PairAddress.parse("192.168.0.12:47810")!!.port)
        assertEquals("192.168.0.12", PairAddress.parse("  192.168.0.12:47810 ")!!.host)
        assertEquals("fd00::1", PairAddress.parse("[fd00::1]:5000")!!.host)
        for (bad in listOf(
            "192.168.0.12", "192.168.0.12:", "192.168.0.12:0", "192.168.0.12:65536", "192.168.0.12:abc", "8.8.8.8:47810",
            "example.com:1", "fd00::1:5000", "[fd00::1]5000", ":47810", "", "192.168.0.12:47810:1", "192.168.0.12:-1", "192.168.0.12:٤٧٨١٠",
        )) assertNull(PairAddress.parse(bad), bad)
        assertNotNull(PairAddress.parse("127.0.0.1:5000", allowLoopback = true))
        assertNull(PairAddress.parse("127.0.0.1:5000"))
    }

    @Test
    fun portAndCodeFormatsMatchSpecExample() {
        assertEquals("Q7K2-9XMD-4P8R-ZT3V", Pairing.displayCode("q7k29xmd4p8rzt3v"))
        assertTrue(Pairing.normalizeCode("Q7K2 9XMD 4P8R ZT3V") != null)
    }
}
