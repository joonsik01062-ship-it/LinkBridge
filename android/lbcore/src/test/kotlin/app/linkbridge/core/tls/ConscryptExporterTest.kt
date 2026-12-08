package app.linkbridge.core.tls

import app.linkbridge.core.Pairing
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.conscrypt.Conscrypt

/** Conscrypt TLS 1.3 exporter(규격 4.4) 시험. 안드로이드 번들 Conscrypt는 실기기 미검증. */
class ConscryptExporterTest {
    private val serverId = LbIdentityFactory.generateSoftware()
    private val clientId = LbIdentityFactory.generateSoftware()
    private val pool = Executors.newCachedThreadPool()

    private fun ctx(id: LbTlsIdentity) = SSLContext.getInstance("TLSv1.3", LbConscrypt.install()).apply {
        init(arrayOf(SingleKeyManager(id.privateKey, arrayOf(id.cert))), arrayOf(PinnedTrustManager(null)), null)
    }

    /** 핸드셰이크 후 양쪽 소켓에서 같은 호출을 해 (클라이언트 값, 서버 값)을 돌려준다. */
    private fun both(call: (SSLSocket) -> ByteArray): Pair<ByteArray, ByteArray> {
        val ss = ctx(serverId).serverSocketFactory.createServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        ss.needClientAuth = true
        ss.enabledProtocols = arrayOf("TLSv1.3")
        ss.use {
            val sf = pool.submit(Callable {
                val s = ss.accept() as SSLSocket
                s.soTimeout = 10_000
                s.startHandshake()
                val v = call(s)
                s.outputStream.write(1); s.outputStream.flush(); s.inputStream.read()
                s.close(); v
            })
            val c = ctx(clientId).socketFactory.createSocket("127.0.0.1", ss.localPort) as SSLSocket
            c.soTimeout = 10_000
            c.enabledProtocols = arrayOf("TLSv1.3")
            c.startHandshake()
            val cv = call(c)
            c.inputStream.read(); c.outputStream.write(1); c.outputStream.flush()
            c.close()
            return cv to sf.get(15, TimeUnit.SECONDS)
        }
    }

    @Test
    fun providerIsConscryptAndSocketsAreConscrypt() {
        assertTrue(Conscrypt.isAvailable())
        both { s -> assertTrue(Conscrypt.isConscrypt(s)); assertEquals("TLSv1.3", s.session.protocol); ByteArray(1) }
    }

    @Test
    fun bothSidesGetSamePairExporter() {
        val (c, s) = both { LbConscrypt.exportPairKey(it) }
        assertEquals(32, c.size)
        assertTrue(c.contentEquals(s))
        assertFalse(c.all { it == 0.toByte() })
        assertEquals(LbConscrypt.hashTag(c), LbConscrypt.hashTag(s))
        assertEquals(8, LbConscrypt.hashTag(c).length)
    }

    @Test
    fun differentLabelOrContextGivesDifferentValue() {
        // 같은 연결에서 label/context만 바꿔 여러 값을 뽑아 비교한다.
        val (c, s) = both { sock ->
            val base = LbConscrypt.exportKeyingMaterial(sock, Pairing.EXPORTER_LABEL, null, 32)
            val otherLabel = LbConscrypt.exportKeyingMaterial(sock, "EXPORTER-LinkBridge-pair-v2", null, 32)
            val ctxA = LbConscrypt.exportKeyingMaterial(sock, Pairing.EXPORTER_LABEL, byteArrayOf(1), 32)
            val ctxB = LbConscrypt.exportKeyingMaterial(sock, Pairing.EXPORTER_LABEL, byteArrayOf(2), 32)
            base + otherLabel + ctxA + ctxB
        }
        assertTrue(c.contentEquals(s), "같은 입력이면 양쪽 동일")
        val parts = (0 until 4).map { c.copyOfRange(it * 32, it * 32 + 32).toList() }
        assertEquals(4, parts.toSet().size, "label/context가 다르면 모두 달라야 함")
    }

    @Test
    fun differentConnectionsGiveDifferentValue() {
        val (a, _) = both { LbConscrypt.exportPairKey(it) }
        val (b, _) = both { LbConscrypt.exportPairKey(it) }
        assertFalse(a.contentEquals(b))
    }

    @Test
    fun emptyContextEqualsNoContextInTls13() {
        val (c, _) = both { sock ->
            LbConscrypt.exportKeyingMaterial(sock, Pairing.EXPORTER_LABEL, null, 32) +
                LbConscrypt.exportKeyingMaterial(sock, Pairing.EXPORTER_LABEL, ByteArray(0), 32)
        }
        assertTrue(c.copyOfRange(0, 32).contentEquals(c.copyOfRange(32, 64)))
    }

    /** 노트북(rustls) 대조용: 고정 label/context 바이트의 exporter 해시 앞 4바이트도 찍어 둔다(연결마다 값은 다름). */
    @Test
    fun resultCarriesExporterTagThroughLbTls() {
        LbTls.Server(serverId, setOf(clientId.fingerprintHex), bindAddress = "127.0.0.1").use { srv ->
            val sf = pool.submit(Callable { srv.acceptOnce() })
            val c = LbTls.connect("127.0.0.1", srv.port, clientId, setOf(serverId.fingerprintHex))
            val s = sf.get(15, TimeUnit.SECONDS)
            assertTrue(c.ok && s.ok)
            assertEquals(c.exporterTag, s.exporterTag)
            assertNotEquals(null, c.exporterTag)
        }
    }

    @Test
    fun tls12IsRejectedByConscryptServer() {
        val ss = ctx(serverId).serverSocketFactory.createServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        ss.needClientAuth = true
        ss.enabledProtocols = arrayOf("TLSv1.3")
        ss.use {
            val sf = pool.submit(Callable { runCatching { (ss.accept() as SSLSocket).also { it.soTimeout = 10_000 }.startHandshake() }.isFailure })
            val ctx12 = SSLContext.getInstance("TLS", LbConscrypt.install()).apply {
                init(arrayOf(SingleKeyManager(clientId.privateKey, arrayOf(clientId.cert))), arrayOf(PinnedTrustManager(null)), null)
            }
            val c = ctx12.socketFactory.createSocket("127.0.0.1", ss.localPort) as SSLSocket
            c.enabledProtocols = arrayOf("TLSv1.2")
            val failed = runCatching { c.startHandshake() }.isFailure
            runCatching { c.close() }
            assertTrue(failed)
            assertTrue(sf.get(15, TimeUnit.SECONDS))
        }
    }
}
