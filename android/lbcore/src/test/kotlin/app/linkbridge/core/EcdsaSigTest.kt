package app.linkbridge.core

import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 서명 DER <-> r||s 변환(규격 4.2). 실제 P-256 서명 200개로 왕복 검증. */
class EcdsaSigTest {
    @Test
    fun roundTripWithRealSignatures() {
        val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        repeat(200) { i ->
            val msg = "msg-$i".toByteArray()
            val der = Signature.getInstance("SHA256withECDSA").run { initSign(kp.private); update(msg); sign() }
            val rs = EcdsaSig.derToRs(der)
            assertEquals(64, rs.size)
            val back = EcdsaSig.rsToDer(rs)
            val ok = Signature.getInstance("SHA256withECDSA").run { initVerify(kp.public); update(msg); verify(back) }
            assertTrue(ok, "round trip $i")
        }
    }

    @Test
    fun spkiOfGeneratedKeyIsP256Shape() {
        val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        assertTrue(Pairing.isP256Spki(kp.public.encoded))
    }

    @Test
    fun smallValuesPadded() {
        val rs = ByteArray(64).also { it[31] = 1; it[63] = 0x80.toByte() }
        val der = EcdsaSig.rsToDer(rs)
        assertContentEquals(rs, EcdsaSig.derToRs(der))
    }
}
