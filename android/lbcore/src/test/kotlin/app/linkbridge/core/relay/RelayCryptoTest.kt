package app.linkbridge.core.relay

import app.linkbridge.core.Bytes
import app.linkbridge.core.ErrorCode
import app.linkbridge.core.FrameException
import app.linkbridge.core.VectorFile
import app.linkbridge.core.hex
import app.linkbridge.core.objects
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** 노트북 core/src/relay.rs 와 같은 공유 벡터(core/tests/vectors/tv11_relay_crypto.json)를 Kotlin 구현이 통과하는지. */
class RelayCryptoTest {
    private val v = VectorFile.load("tv11_relay_crypto.json")
    private val master = hex(v.getString("master_key_hex"))
    private val a = Bytes.uuidToBytes(v.getString("id_a"))
    private val b = Bytes.uuidToBytes(v.getString("id_b"))

    private fun keyOf(name: String) = when (name) {
        "ctl" -> RelayCrypto.deriveCtlKey(master, a, b)
        "ctl_reverse" -> RelayCrypto.deriveCtlKey(master, b, a)
        else -> error(name)
    }

    @Test
    fun `방향별 제어 키 파생이 벡터와 같다`() {
        assertContentEquals(hex(v.getString("k_ctl_hex")), RelayCrypto.deriveCtlKey(master, a, b))
        assertContentEquals(hex(v.getString("k_ctl_reverse_hex")), RelayCrypto.deriveCtlKey(master, b, a))
        assertFalse(RelayCrypto.deriveCtlKey(master, a, b).contentEquals(RelayCrypto.deriveCtlKey(master, b, a)))
    }

    @Test
    fun `제어 프레임 AAD와 봉인 결과가 벡터와 같고 개봉된다`() {
        val c = v.getJSONObject("control")
        val nonce = hex(c.getString("nonce_hex"))
        val aad = RelayCrypto.ctlAad(a, b, c.getLong("exp_ms"), c.getLong("key_epoch"))
        assertContentEquals(hex(c.getString("aad_hex")), aad)
        val plain = hex(c.getString("plaintext_hex"))
        val sealed = RelayCrypto.seal(keyOf("ctl"), nonce, aad, plain)
        assertContentEquals(hex(c.getString("sealed_hex")), sealed)
        assertContentEquals(plain, RelayCrypto.open(keyOf("ctl"), nonce, aad, sealed))
    }

    @Test
    fun `변조 벡터는 모두 ERR_INTEGRITY로 거부된다`() {
        val c = v.getJSONObject("control")
        val nonce = hex(c.getString("nonce_hex"))
        val tampers = c.getJSONArray("tamper").objects()
        assertTrue(tampers.size >= 4)
        for (t in tampers) {
            val e = assertFailsWith<FrameException>(t.getString("name")) {
                RelayCrypto.open(keyOf(t.getString("key")), nonce, hex(t.getString("aad_hex")), hex(t.getString("sealed_hex")))
            }
            assertEquals(ErrorCode.ERR_INTEGRITY, e.error)
        }
    }

    @Test
    fun `재전송 판정은 ke와 request_id의 사전식 비교다`() {
        assertTrue(RelayCrypto.isFresh(null, 1, 0u))
        assertTrue(RelayCrypto.isFresh(1L to 5uL, 1, 6u))
        assertFalse(RelayCrypto.isFresh(1L to 5uL, 1, 5u))
        assertFalse(RelayCrypto.isFresh(1L to 5uL, 1, 4u))
        assertTrue(RelayCrypto.isFresh(1L to 5uL, 2, 0u)) // epoch가 크면 request_id가 작아도 새 것
        assertFalse(RelayCrypto.isFresh(2L to 0uL, 1, 99u))
    }

    @Test
    fun `같은 키와 nonce라도 AAD가 다르면 열리지 않는다`() {
        val k = keyOf("ctl"); val n = ByteArray(12) { it.toByte() }
        val s = RelayCrypto.seal(k, n, RelayCrypto.ctlAad(a, b, 5, 1), "x".toByteArray())
        assertNotEquals(0, s.size)
        assertFailsWith<FrameException> { RelayCrypto.open(k, n, RelayCrypto.ctlAad(a, b, 6, 1), s) }
        assertFailsWith<FrameException> { RelayCrypto.open(k, n, RelayCrypto.ctlAad(b, a, 5, 1), s) }
    }
}
