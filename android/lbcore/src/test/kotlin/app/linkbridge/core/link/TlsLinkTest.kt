package app.linkbridge.core.link

import app.linkbridge.core.PairedDevice
import app.linkbridge.core.Platform
import app.linkbridge.core.StoredPeer
import app.linkbridge.core.tls.LbIdentityFactory
import app.linkbridge.core.tls.LbTls
import app.linkbridge.core.tls.LbTlsIdentity
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 실제 TLS 1.3 mTLS(ALPN `lb/1`, 루프백) 위에서 Kotlin 링크 둘을 맞붙인다: 상호 연결, 지문 미등록 거부, ALPN 불일치 거부,
 * UNPAIR 전송·수신, 보류 UNPAIR 전달. JVM의 Conscrypt 기준이며 안드로이드 번들 Conscrypt·Keystore는 실기기 미검증.
 */
class TlsLinkTest {
    private class Node(val name: String, val platform: Platform) {
        val id: LbTlsIdentity = LbIdentityFactory.generateSoftware()
        val ts = TestStore()
        val removed = CopyOnWriteArrayList<String>()
        @Volatile var snap: LinkSnapshot = LinkSnapshot.EMPTY
        lateinit var manager: LinkManager
        lateinit var server: LinkServer
        val deviceId get() = ts.deviceId

        fun build(policy: PingPolicy = PingPolicy(200, 1500)) {
            manager = LinkManager(
                deviceId = ts.deviceId, store = ts.store, state = ts.store, requestIds = ts.counter(),
                localInfo = { LinkManager.deviceInfo(ts.deviceId, name, platform, "test", "1.0.$name") },
                connector = TlsLinkConnector(id), dialRule = DialRule { _, _, _ -> true },
                listener = object : LinkListener {
                    override fun onSnapshot(snapshot: LinkSnapshot) { snap = snapshot }
                    override fun onRemovedByPeer(name: String) { removed += name }
                },
                pingPolicy = { policy }, backoff = BackoffPolicy(baseMs = 100, maxMs = 400, jitter = 0.0),
                timeouts = LinkTimeouts(unpairAckMs = 1500, pollMaxMs = 50),
            )
            server = LinkServer(id, ts.store, ts.store, manager, LinkTimeouts(), preferredPort = 0, bindAddress = "127.0.0.1")
        }

        fun asPeer(of: Node, epoch: Long = 1) = PairedDevice(of.deviceId, of.name, of.platform, of.id.spkiDer, 1L, epoch)
        fun register(other: Node, epoch: Long = 1) = ts.store.save(StoredPeer(asPeer(other, epoch), ByteArray(32) { 7 }))
        fun start() { server.start(); manager.start() }
        fun stop() { runCatching { manager.stop(null) }; runCatching { server.close() } }
        fun tellAddress(of: Node) = manager.onEndpoint(of.deviceId.take(8), of.id.fingerprintHex.take(16), "127.0.0.1", of.server.port)
        fun state(of: Node) = snap.peers.firstOrNull { it.deviceId == of.deviceId }?.state
    }

    private val nodes = ArrayList<Node>()
    private fun node(name: String, p: Platform) = Node(name, p).also { nodes += it }

    @AfterTest
    fun cleanup() { nodes.forEach { it.stop() } }

    private fun pair(a: Node, b: Node, epoch: Long = 1) {
        a.register(b, epoch); b.register(a, epoch)
        a.build(); b.build()
    }

    @Test
    fun twoKotlinLinksConnectOverRealMutualTlsAndStayAliveWithPings() {
        val phone = node("phone", Platform.ANDROID); val laptop = node("laptop", Platform.WINDOWS)
        pair(phone, laptop)
        phone.start(); laptop.start()
        phone.tellAddress(laptop)
        waitUntil(what = "양쪽 연결됨") { phone.state(laptop) == LinkState.CONNECTED && laptop.state(phone) == LinkState.CONNECTED }
        assertEquals("1.0.laptop", phone.snap.peers.single().peerAppVersion)
        assertEquals("1.0.phone", laptop.snap.peers.single().peerAppVersion)
        Thread.sleep(1_800) // 200ms 간격 PING이 오가는 동안 끊기지 않는다(응답이 없었다면 1.5초에 끊김)
        assertEquals(LinkState.CONNECTED, phone.state(laptop))
        assertEquals(LinkState.CONNECTED, laptop.state(phone))
    }

    @Test
    fun reconnectsAfterOneSideRestartsWithBackoff() {
        val phone = node("phone", Platform.ANDROID); val laptop = node("laptop", Platform.WINDOWS)
        pair(phone, laptop)
        phone.start(); laptop.start()
        phone.tellAddress(laptop)
        waitUntil(what = "연결") { phone.state(laptop) == LinkState.CONNECTED }
        laptop.manager.stop("shutdown") // 노트북 앱 종료(서버는 계속 열려 있지만 매니저가 꺼짐: 들어오는 연결은 닫힘)
        waitUntil(what = "폰 쪽 끊김") { phone.state(laptop) != LinkState.CONNECTED }
        laptop.manager.start()
        waitUntil(what = "자동 재연결") { phone.state(laptop) == LinkState.CONNECTED && laptop.state(phone) == LinkState.CONNECTED }
    }

    @Test
    fun unregisteredFingerprintGetsNoFrames() {
        val phone = node("phone", Platform.ANDROID); val laptop = node("laptop", Platform.WINDOWS)
        phone.register(laptop)
        phone.build(); phone.start()
        val stranger = LbIdentityFactory.generateSoftware()
        val r = LbTls.connectSession("127.0.0.1", phone.server.port, stranger, setOf(phone.id.fingerprintHex), listOf(LbTls.ALPN_NORMAL), 3000)
        val s = r.session
        if (s != null) {
            // TLS 1.3은 클라이언트 인증 실패가 첫 읽기에서 드러난다. 어떤 경우든 응용 데이터는 한 바이트도 오면 안 된다.
            s.socket.soTimeout = 2000
            val b = try { s.socket.inputStream.read() } catch (e: java.io.IOException) { -1 }
            assertEquals(-1, b, "등록되지 않은 지문에는 프레임을 보내지 않는다")
            s.close()
        }
        assertTrue(phone.snap.peers.single().state != LinkState.CONNECTED)
    }

    @Test
    fun wrongAlpnIsRejected() {
        val phone = node("phone", Platform.ANDROID); val laptop = node("laptop", Platform.WINDOWS)
        phone.register(laptop)
        phone.build(); phone.start()
        val r = LbTls.connectSession("127.0.0.1", phone.server.port, laptop.id, setOf(phone.id.fingerprintHex), listOf(LbTls.ALPN_PAIR), 3000)
        val s = r.session
        if (s != null) {
            s.socket.soTimeout = 2000
            val b = try { s.socket.inputStream.read() } catch (e: java.io.IOException) { -1 }
            assertEquals(-1, b, "ALPN이 다르면 데이터를 주고받지 않는다")
            s.close()
        } else {
            assertNotNull(r.failure)
        }
    }

    @Test
    fun clientWithWrongServerPinDoesNotConnect() {
        val phone = node("phone", Platform.ANDROID); val laptop = node("laptop", Platform.WINDOWS)
        pair(phone, laptop)
        // 폰이 기억하는 노트북 지문을 다른 키로 바꿔 놓으면(= 가짜 서버) 연결하지 않는다
        val fake = LbIdentityFactory.generateSoftware()
        phone.ts.store.save(StoredPeer(PairedDevice(laptop.deviceId, "laptop", Platform.WINDOWS, fake.spkiDer, 1, 1), ByteArray(32)))
        phone.manager.refreshPeers()
        phone.start(); laptop.start()
        phone.manager.onEndpoint(laptop.deviceId.take(8), null, "127.0.0.1", laptop.server.port)
        Thread.sleep(500)
        assertTrue(phone.state(laptop) != LinkState.CONNECTED)
        assertTrue(laptop.state(phone) != LinkState.CONNECTED)
    }

    @Test
    fun unpairOverTlsRemovesBothSidesAndClearsPending() {
        val phone = node("phone", Platform.ANDROID); val laptop = node("laptop", Platform.WINDOWS)
        pair(phone, laptop, epoch = 2)
        phone.start(); laptop.start()
        phone.tellAddress(laptop)
        waitUntil(what = "연결") { phone.state(laptop) == LinkState.CONNECTED && laptop.state(phone) == LinkState.CONNECTED }
        assertEquals(UnpairOutcome.DELIVERED, phone.manager.unpair(laptop.deviceId))
        waitUntil(what = "노트북 쪽 삭제") { laptop.ts.store.list().isEmpty() }
        waitUntil(what = "화면 알림") { laptop.removed.isNotEmpty() } // 저장소 반영과 알림은 다른 순간이다
        assertEquals(listOf("phone"), laptop.removed.toList())
        assertTrue(phone.ts.store.list().isEmpty())
        assertTrue(phone.ts.store.pendingUnpairs().isEmpty())
        // 해제된 뒤에는 서로 다시 붙지 않는다
        Thread.sleep(700)
        assertTrue(phone.snap.peers.isEmpty() && laptop.snap.peers.isEmpty())
    }

    @Test
    fun pendingUnpairIsDeliveredWhenTheOfflinePeerComesBack() {
        val phone = node("phone", Platform.ANDROID); val laptop = node("laptop", Platform.WINDOWS)
        pair(phone, laptop)
        phone.start() // 노트북은 꺼져 있다
        assertEquals(UnpairOutcome.PENDING, phone.manager.unpair(laptop.deviceId))
        assertEquals(1, phone.ts.store.pendingUnpairs().size)
        laptop.start() // 노트북이 켜지고 폰에 연결해 온다(자기는 아직 폰이 등록돼 있다고 믿는다)
        laptop.tellAddress(phone)
        waitUntil(what = "보류 UNPAIR 전달") { laptop.ts.store.list().isEmpty() }
        waitUntil(what = "화면 알림") { laptop.removed.isNotEmpty() } // 저장소 반영과 알림은 다른 순간이다
        assertEquals(listOf("phone"), laptop.removed.toList())
        waitUntil(what = "보류 해제") { phone.ts.store.pendingUnpairs().isEmpty() }
        assertNull(phone.snap.peers.firstOrNull())
    }

    @Test
    fun serverCloseReleasesThePort() {
        val phone = node("phone", Platform.ANDROID)
        phone.build(); phone.start()
        val port = phone.server.port
        phone.stop()
        // 리스너 소켓이 닫히고 받는 스레드가 끝나야 한다(소켓·스레드가 새지 않음)
        assertTrue(phone.server.awaitStopped(3000))
        assertTrue(port > 0)
    }

    @Test
    fun preferredPortFallsBackWhenBusy() {
        val busy = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        busy.use {
            val phone = node("phone", Platform.ANDROID)
            phone.id // 신원만 준비
            phone.manager = LinkManager(phone.ts.deviceId, phone.ts.store, phone.ts.store, phone.ts.counter(), { LinkManager.deviceInfo(phone.ts.deviceId, "p", Platform.ANDROID, null, "1") }, TlsLinkConnector(phone.id))
            val srv = LinkServer(phone.id, phone.ts.store, phone.ts.store, phone.manager, preferredPort = busy.localPort, bindAddress = "127.0.0.1")
            assertTrue(srv.port != busy.localPort && srv.port > 0)
            srv.close()
        }
    }

    @Suppress("unused") private val keep = assertFalse(false)
}
