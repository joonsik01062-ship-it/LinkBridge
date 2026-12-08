package app.linkbridge.core

import app.linkbridge.core.tls.LbIdentityFactory
import java.security.SecureRandom
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 서명 검증 한 곳([verifyPeerConfirm])과 TLS 키 바인딩(4.2), 상대 메시지 파싱. */
class PairVerifyTest {
    private val a = LbIdentityFactory.generateSoftware() // 새 기기
    private val b = LbIdentityFactory.generateSoftware() // 기존 기기
    private fun rnd(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }
    private val binding = Pairing.SessionBinding(a.spkiDer, b.spkiDer, rnd(16), rnd(16), rnd(16), rnd(16), rnd(32))

    private fun sign(id: app.linkbridge.core.tls.LbTlsIdentity, role: Pairing.Role, bind: Pairing.SessionBinding = binding): ByteArray {
        val der = PairSigner.from(id).signDer(Pairing.confirmSignTarget(role, bind))
        return EcdsaSig.derToRs(der)
    }

    private fun code(e: () -> Unit) = assertFailsWith<FrameException> { e() }.error

    @Test
    fun validSignatureYieldsVerifiedWithSigner() {
        val v = verifyPeerConfirm(JcaSigVerifier, Pairing.Role.EXISTING, binding, PairConfirmMsg.accepted(sign(b, Pairing.Role.EXISTING)))
        assertEquals(Pairing.Role.EXISTING, v.signer)
    }

    @Test
    fun flippedBitInSignatureIsAuthFailed() {
        val sig = sign(b, Pairing.Role.EXISTING)
        for (i in listOf(0, 17, 40, 63)) {
            val bad = sig.copyOf().also { it[i] = (it[i].toInt() xor 0x20).toByte() }
            assertEquals(ErrorCode.ERR_AUTH_FAILED, code { verifyPeerConfirm(JcaSigVerifier, Pairing.Role.EXISTING, binding, PairConfirmMsg.accepted(bad)) })
        }
    }

    @Test
    fun signatureByWrongKeyOrWrongRoleOrOtherSessionIsRejected() {
        // 엉뚱한 키
        assertEquals(ErrorCode.ERR_AUTH_FAILED, code {
            verifyPeerConfirm(JcaSigVerifier, Pairing.Role.EXISTING, binding, PairConfirmMsg.accepted(sign(a, Pairing.Role.EXISTING)))
        })
        // 역할 문자열이 다른 서명(new 서명을 existing으로 내밀기)
        assertEquals(ErrorCode.ERR_AUTH_FAILED, code {
            verifyPeerConfirm(JcaSigVerifier, Pairing.Role.EXISTING, binding, PairConfirmMsg.accepted(sign(b, Pairing.Role.NEW)))
        })
        // 다른 세션(nonce 등)에서 만든 서명 재사용
        val other = Pairing.SessionBinding(a.spkiDer, b.spkiDer, rnd(16), rnd(16), binding.deviceIdNew, binding.deviceIdExisting, binding.tlsExporter)
        assertEquals(ErrorCode.ERR_AUTH_FAILED, code {
            verifyPeerConfirm(JcaSigVerifier, Pairing.Role.EXISTING, binding, PairConfirmMsg.accepted(sign(b, Pairing.Role.EXISTING, other)))
        })
        // exporter만 다른 세션(채널 바인딩)
        val otherChannel = Pairing.SessionBinding(a.spkiDer, b.spkiDer, binding.nonceA, binding.nonceB, binding.deviceIdNew, binding.deviceIdExisting, rnd(32))
        assertEquals(ErrorCode.ERR_AUTH_FAILED, code {
            verifyPeerConfirm(JcaSigVerifier, Pairing.Role.EXISTING, binding, PairConfirmMsg.accepted(sign(b, Pairing.Role.EXISTING, otherChannel)))
        })
    }

    @Test
    fun sasNoNeverLooksAtSignatureAndIsMismatch() {
        assertEquals(ErrorCode.ERR_PAIR_SAS_MISMATCH, code { verifyPeerConfirm(JcaSigVerifier, Pairing.Role.EXISTING, binding, PairConfirmMsg.rejected()) })
        assertEquals(ErrorCode.ERR_PAIR_SAS_MISMATCH, code { verifyPeerConfirm(JcaSigVerifier, Pairing.Role.EXISTING, binding, PairConfirmMsg(false, "garbage")) })
    }

    @Test
    fun malformedSignatureIs1004() {
        for (sig in listOf("", "AAAA", Base64.getEncoder().encodeToString(ByteArray(63)), Base64.getEncoder().encodeToString(ByteArray(65)), "not base64!!")) {
            assertEquals(ErrorCode.ERR_MALFORMED, code { verifyPeerConfirm(JcaSigVerifier, Pairing.Role.EXISTING, binding, PairConfirmMsg(true, sig)) }, sig)
        }
    }

    @Test
    fun verifierThatSaysNoIsHonored() {
        // 주입한 검증기가 false면 Verified가 만들어지지 않는다
        val no = SigVerifier { _, _, _ -> false }
        assertEquals(ErrorCode.ERR_AUTH_FAILED, code {
            verifyPeerConfirm(no, Pairing.Role.EXISTING, binding, PairConfirmMsg.accepted(sign(b, Pairing.Role.EXISTING)))
        })
        // 검증기는 서명 대상 바이트를 이 함수가 만든 것으로 받는다(TV-08과 같은 조립)
        var seen: ByteArray? = null
        val spy = SigVerifier { _, m, _ -> seen = m; true }
        verifyPeerConfirm(spy, Pairing.Role.EXISTING, binding, PairConfirmMsg.accepted(ByteArray(64)))
        assertTrue(seen!!.contentEquals(Pairing.confirmSignTarget(Pairing.Role.EXISTING, binding)))
    }

    @Test
    fun tlsKeyBinding() {
        assertNotNull(TlsBoundKey.bind(b.spkiDer, b.spkiDer))
        assertEquals(ErrorCode.ERR_AUTH_FAILED, code { TlsBoundKey.bind(a.spkiDer, b.spkiDer) })
        assertEquals(ErrorCode.ERR_MALFORMED, code { TlsBoundKey.bind(ByteArray(0), b.spkiDer) })
        assertEquals(ErrorCode.ERR_MALFORMED, code { TlsBoundKey.bind(ByteArray(91), b.spkiDer) })
        assertEquals(ErrorCode.ERR_MALFORMED, code { TlsBoundKey.bind(b.spkiDer.copyOf(90), b.spkiDer) })
    }

    // ── 메시지 파서 ──

    private fun acceptJson(
        key: String = Base64.getEncoder().encodeToString(b.spkiDer), alg: String = "p256",
        commit: String = Base64.getEncoder().encodeToString(ByteArray(32)), id: String = "5f0c2a1e-8c52-4f6e-9a2b-1d3c4e5f6a7b",
        extra: String = "", drop: String? = null,
    ): ByteArray {
        val m = linkedMapOf("device_id" to id, "name" to "노트북", "platform" to "macos", "public_key" to key, "key_alg" to alg, "commit_b" to commit)
        drop?.let { m.remove(it) }
        return ("{" + m.entries.joinToString(",") { "\"${it.key}\":\"${it.value}\"" } + extra + "}").toByteArray()
    }

    @Test
    fun acceptParsing() {
        val ok = PairAcceptMsg.parse(acceptJson(extra = ""","relay_uid":"ignored","future":1"""))
        assertEquals("노트북", ok.name)
        assertEquals(Platform.MACOS, ok.platform)
        fun c(j: ByteArray) = code { PairAcceptMsg.parse(j) }
        assertEquals(ErrorCode.ERR_MALFORMED, c(acceptJson(alg = "ed25519")))
        assertEquals(ErrorCode.ERR_MALFORMED, c(acceptJson(commit = Base64.getEncoder().encodeToString(ByteArray(31)))))
        assertEquals(ErrorCode.ERR_MALFORMED, c(acceptJson(key = "")))
        assertEquals(ErrorCode.ERR_MALFORMED, c(acceptJson(key = Base64.getEncoder().encodeToString(ByteArray(91)))))
        assertEquals(ErrorCode.ERR_MALFORMED, c(acceptJson(id = "xyz")))
        assertEquals(ErrorCode.ERR_MISSING_FIELD, c(acceptJson(drop = "commit_b")))
        assertEquals(ErrorCode.ERR_MALFORMED, c("""{"a":1,"a":2}""".toByteArray()))
        assertEquals(ErrorCode.ERR_MALFORMED, c("[]".toByteArray()))
    }

    @Test
    fun revealDirectionIsEnforced() {
        val b64 = { n: Int -> Base64.getEncoder().encodeToString(ByteArray(n)) }
        assertEquals(16, parseRevealFromExisting("""{"nonce_b":"${b64(16)}"}""".toByteArray()).size)
        assertEquals(ErrorCode.ERR_MALFORMED, code { parseRevealFromExisting("""{"nonce_b":"${b64(16)}","nonce_a":"${b64(16)}"}""".toByteArray()) })
        assertEquals(ErrorCode.ERR_MALFORMED, code { parseRevealFromExisting("""{"nonce_b":"${b64(16)}","pair_code_proof":"${b64(32)}"}""".toByteArray()) })
        assertEquals(ErrorCode.ERR_MISSING_FIELD, code { parseRevealFromExisting("{}".toByteArray()) })
        assertEquals(ErrorCode.ERR_MALFORMED, code { parseRevealFromExisting("""{"nonce_b":"${b64(15)}"}""".toByteArray()) })
    }

    @Test
    fun relayKeyParsingNeverShowsKey() {
        val key = Base64.getEncoder().encodeToString(ByteArray(32) { 5 })
        val m = RelayKeyMsg.parse("""{"key_epoch":2,"relay_key":"$key"}""".toByteArray())
        assertEquals(2, m.keyEpoch)
        assertTrue(!m.toString().contains(key))
        assertEquals(ErrorCode.ERR_MALFORMED, code { RelayKeyMsg.parse("""{"key_epoch":"2","relay_key":"$key"}""".toByteArray()) })
        assertEquals(ErrorCode.ERR_MISSING_FIELD, code { RelayKeyMsg.parse("""{"key_epoch":1}""".toByteArray()) })
    }

    @Test
    fun relayKeyRulesTable() {
        val dev = PairedDevice("5f0c2a1e-8c52-4f6e-9a2b-1d3c4e5f6a7b", "x", Platform.MACOS, b.spkiDer, 0, 2)
        val k = ByteArray(32) { 1 }
        val stored = StoredPeer(dev, k)
        assertEquals(null, RelayKeyRules.check(null, 1, k))
        assertEquals(ErrorCode.ERR_MALFORMED, RelayKeyRules.check(null, 0, k))
        assertEquals(ErrorCode.ERR_AUTH_FAILED, RelayKeyRules.check(stored, 1, k))
        assertEquals(null, RelayKeyRules.check(stored, 2, k)) // 재전송
        assertEquals(ErrorCode.ERR_AUTH_FAILED, RelayKeyRules.check(stored, 2, ByteArray(32) { 2 }))
        assertEquals(null, RelayKeyRules.check(stored, 3, ByteArray(32) { 2 }))
    }
}
