package app.linkbridge.core.tls

import app.linkbridge.core.Pairing
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 로컬호스트 mTLS 시험(JVM의 Conscrypt uber 사용). 안드로이드 번들 Conscrypt·Keystore 키에서의 동작은 실기기 미검증.
 */
class TlsTest {
    private val serverId = LbIdentityFactory.generateSoftware()
    private val clientId = LbIdentityFactory.generateSoftware()
    private val other = LbIdentityFactory.generateSoftware()
    private val pool = Executors.newCachedThreadPool()

    private fun run(
        serverPins: Set<String>?, clientPins: Set<String>?,
        serverAlpn: List<String> = listOf(LbTls.ALPN_NORMAL), clientAlpn: List<String> = listOf(LbTls.ALPN_NORMAL),
        client: LbTlsIdentity = clientId,
    ): Pair<TlsResult, TlsResult> {
        LbTls.Server(serverId, serverPins, serverAlpn, bindAddress = "127.0.0.1").use { srv ->
            val sf = pool.submit(Callable { srv.acceptOnce() })
            val c = LbTls.connect("127.0.0.1", srv.port, client, clientPins, clientAlpn)
            val s = sf.get(15, java.util.concurrent.TimeUnit.SECONDS)
            return c to s
        }
    }

    @Test
    fun certIsParsableAndSelfSigned() {
        val id = serverId
        id.cert.verify(id.cert.publicKey) // 자체서명 검증(예외 없으면 통과)
        assertEquals(id.fingerprintHex, Pairing.fingerprintHex(id.cert.publicKey.encoded))
        assertTrue(Pairing.isP256Spki(id.spkiDer))
        assertEquals("SHA256withECDSA", id.cert.sigAlgName)
        assertEquals(3, id.cert.version)
        assertTrue(id.cert.notAfter.time > System.currentTimeMillis() + 50L * 365 * 24 * 3600_000) // 2050+ GeneralizedTime 경로
    }

    @Test
    fun mutualTlsSucceedsWithPinnedFingerprintsAndAlpn() {
        val (c, s) = run(setOf(clientId.fingerprintHex), setOf(serverId.fingerprintHex))
        assertTrue(c.ok, c.summary)
        assertTrue(s.ok, s.summary)
        assertEquals("TLSv1.3", c.tlsVersion)
        assertEquals("TLSv1.3", s.tlsVersion)
        assertEquals("lb/1", c.alpn)
        assertEquals("lb/1", s.alpn)
        assertEquals(serverId.fingerprintHex, c.peerFingerprintHex)
        assertEquals(clientId.fingerprintHex, s.peerFingerprintHex)
        // exporter: 양쪽이 같은 32바이트를 얻는다(규격 4.4)
        assertNotNull(c.exporter); assertNotNull(s.exporter)
        assertEquals(32, c.exporter!!.size)
        assertTrue(c.exporter!!.contentEquals(s.exporter!!))
        assertEquals(c.exporterTag, s.exporterTag)
    }

    @Test
    fun clientRejectsServerWithWrongPin() {
        val (c, _) = run(null, setOf(other.fingerprintHex))
        assertFalse(c.ok)
        assertEquals(TlsResult.Cause.PIN_MISMATCH, c.cause, c.summary)
    }

    @Test
    fun serverRejectsClientWithWrongPin() {
        val (c, s) = run(setOf(other.fingerprintHex), setOf(serverId.fingerprintHex))
        assertFalse(s.ok)
        assertEquals(TlsResult.Cause.PIN_MISMATCH, s.cause, s.summary)
        assertFalse(c.ok, "클라이언트도 실패로 끝나야 함: ${c.summary}")
    }

    @Test
    fun captureModeRecordsPeerFingerprint() {
        val (c, s) = run(null, null)
        assertTrue(c.ok && s.ok, "${c.summary} / ${s.summary}")
        assertEquals(clientId.fingerprintHex, s.peerFingerprintHex)
    }

    @Test
    fun alpnMismatchFails() {
        val (c, s) = run(
            setOf(clientId.fingerprintHex), setOf(serverId.fingerprintHex),
            serverAlpn = listOf(LbTls.ALPN_NORMAL), clientAlpn = listOf(LbTls.ALPN_PAIR),
        )
        assertFalse(c.ok, c.summary)
        assertFalse(s.ok, s.summary)
        assertEquals(TlsResult.Cause.ALPN_MISMATCH, c.cause, c.summary)
    }

    @Test
    fun tls12ClientIsRejected() {
        // 서버는 TLS 1.3만 허용: TLS 1.2 클라이언트는 연결이 안 되어야 한다.
        LbTls.Server(serverId, null, bindAddress = "127.0.0.1").use { srv ->
            val sf = pool.submit(Callable { srv.acceptOnce() })
            val ctx = javax.net.ssl.SSLContext.getInstance("TLS").apply {
                init(arrayOf(SingleKeyManager(clientId.privateKey, arrayOf(clientId.cert))), arrayOf(PinnedTrustManager(null)), null)
            }
            val s = ctx.socketFactory.createSocket("127.0.0.1", srv.port) as javax.net.ssl.SSLSocket
            s.enabledProtocols = arrayOf("TLSv1.2")
            val failed = runCatching { s.startHandshake() }.isFailure
            runCatching { s.close() }
            val sr = sf.get(15, java.util.concurrent.TimeUnit.SECONDS)
            assertTrue(failed, "TLS 1.2 핸드셰이크가 성공하면 안 됨")
            assertFalse(sr.ok, sr.summary)
        }
    }

    @Test
    fun clientWithoutCertificateIsRejected() {
        LbTls.Server(serverId, null, bindAddress = "127.0.0.1").use { srv ->
            val sf = pool.submit(Callable { srv.acceptOnce() })
            val ctx = javax.net.ssl.SSLContext.getInstance("TLS").apply {
                init(null, arrayOf(PinnedTrustManager(null)), null) // 클라이언트 인증서 없음
            }
            val s = ctx.socketFactory.createSocket("127.0.0.1", srv.port) as javax.net.ssl.SSLSocket
            s.enabledProtocols = arrayOf("TLSv1.3")
            val failed = runCatching {
                s.startHandshake(); s.outputStream.write("LB-TLS-TEST\n".toByteArray()); s.outputStream.flush(); s.inputStream.read()
                    .also { check(it >= 0) { "closed" } }
            }.isFailure
            runCatching { s.close() }
            val sr = sf.get(15, java.util.concurrent.TimeUnit.SECONDS)
            assertTrue(failed)
            assertFalse(sr.ok, sr.summary)
            assertNotNull(sr.detail)
        }
    }
}
