package app.linkbridge.core.link

import app.linkbridge.core.Bytes
import app.linkbridge.core.Json
import app.linkbridge.core.MsgType
import app.linkbridge.core.PageHandoff
import app.linkbridge.core.PageHandoffAck
import app.linkbridge.core.PageHandoffMsg
import app.linkbridge.core.PairedDevice
import app.linkbridge.core.relay.RelayRoutes
import app.linkbridge.core.relay.RelaySendResult
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 직접 연결(`lb/1`)에서의 PAGE_HANDOFF: 세션의 허용 목록, 매니저의 sendFrame·frameHandler, 보내기 창구와의 한 바퀴.
 * 평문 루프백 소켓과 시험용 상대([Raw])를 쓴다.
 */
class PageHandoffLinkTest {
    private val clock = FakeClock()
    private val ts = TestStore()
    private val managers = ArrayList<LinkManager>()
    private val raws = ArrayList<Raw>()
    private val peerSides = ConcurrentLinkedQueue<Socket>()
    private val url = "https://example.com/watch?v=1"

    private val connector = LinkConnector { _, _, _, _ ->
        val (a, b) = socketPair()
        peerSides += b
        ConnectResult(PlainChannel(a))
    }

    private fun manager(features: List<String> = listOf(PageHandoff.FEATURE)): LinkManager = LinkManager(
        deviceId = ts.deviceId, store = ts.store, state = ts.store, requestIds = ts.counter(),
        localInfo = { LinkManager.deviceInfo(ts.deviceId, "내 폰", app.linkbridge.core.Platform.ANDROID, "14", "0.1.0", features = features) },
        connector = connector, clock = clock, wallClock = { 1_700_000_000_000L + clock.nowMs() },
        timeouts = LinkTimeouts(preAuthHeaderMs = 800, preAuthBodyMs = 800, frameMs = 1500, unpairAckMs = 600, pollMaxMs = 15),
        dialRule = DialRule { _, _, _ -> true }, backoff = BackoffPolicy(jitter = 0.0),
    ).also { managers += it }

    @AfterTest
    fun cleanup() {
        managers.forEach { runCatching { it.stop(null) } }
        raws.forEach { runCatching { it.close() } }
        peerSides.forEach { runCatching { it.close() } }
    }

    /** 노트북 역할: 연결을 받아 DEVICE_INFO를 교환한다. [features]는 노트북이 알리는 기능. */
    private fun connect(m: LinkManager, peer: PairedDevice, features: List<String> = listOf(PageHandoff.FEATURE)): Raw {
        m.start(autoTick = false)
        m.onEndpoint(peer.deviceId.take(8), null, "10.0.0.5", 47810)
        waitUntil(what = "연결기 호출") { peerSides.isNotEmpty() }
        val raw = Raw(peerSides.poll(), Bytes.uuidToBytes(peer.deviceId)).also { raws += it }
        raw.readUntil(MsgType.DEVICE_INFO)
        raw.sendDeviceInfo(defaultInfo(peer.deviceId).copy(features = features))
        waitUntil(what = "연결 성립") { m.isDirectConnected(peer.deviceId) }
        return raw
    }

    @Test
    fun `허용 목록에 PAGE_HANDOFF 와 ACK 가 있고 중계에서도 막지 않는다`() {
        assertTrue(MsgType.PAGE_HANDOFF in LinkFrames.OUT && MsgType.PAGE_HANDOFF_ACK in LinkFrames.OUT)
        assertTrue(MsgType.PAGE_HANDOFF in LinkFrames.IN && MsgType.PAGE_HANDOFF_ACK in LinkFrames.IN)
        assertTrue(RelayRoutes.allowed(MsgType.PAGE_HANDOFF) && RelayRoutes.allowed(MsgType.PAGE_HANDOFF_ACK))
        // 전화·화면·PING 은 여전히 직접 전용
        for (t in listOf(MsgType.CALL_STATE, MsgType.CALL_DIAL, MsgType.SCREEN_DATA, MsgType.SCREEN_START_REQUEST, MsgType.PING, MsgType.PONG, MsgType.PAIR_REQUEST)) {
            assertFalse(RelayRoutes.allowed(t), t.name)
        }
        // 직접 세션도 그 밖의 기능 프레임은 아직 보내지 않는다
        assertFalse(MsgType.FILE_OFFER in LinkFrames.OUT || MsgType.CLIPBOARD_UPDATE in LinkFrames.OUT)
    }

    @Test
    fun `폰의 DEVICE_INFO 가 page_handoff 기능을 알린다`() {
        val peer = registeredPeer().also { ts.add(it) }
        val m = manager()
        m.start(autoTick = false)
        m.onEndpoint(peer.deviceId.take(8), null, "10.0.0.5", 47810)
        waitUntil(what = "연결기 호출") { peerSides.isNotEmpty() }
        val raw = Raw(peerSides.poll(), Bytes.uuidToBytes(peer.deviceId)).also { raws += it }
        val mine = raw.readUntil(MsgType.DEVICE_INFO)
        assertEquals(listOf(Json.Str("page_handoff")), (mine.json()["features"] as Json.Arr).items)
        // 기능을 끈 폰은 알리지 않는다
        assertTrue(LinkManager.deviceInfo(ts.deviceId, "x", app.linkbridge.core.Platform.ANDROID, null, "1").features.isEmpty())
    }

    @Test
    fun `매니저로 PAGE_HANDOFF 를 보내면 노트북이 읽고 연결이 없으면 보내지 않는다`() {
        val peer = registeredPeer().also { ts.add(it) }
        val m = manager()
        assertFalse(m.sendFrame(peer.deviceId, MsgType.PAGE_HANDOFF, "{}".toByteArray()), "연결 전")
        val raw = connect(m, peer)
        assertEquals(listOf("page_handoff"), m.peerInfo(peer.deviceId)!!.features)
        val id = UUID.randomUUID().toString()
        assertTrue(m.sendFrame(peer.deviceId, MsgType.PAGE_HANDOFF, PageHandoffMsg(id, url, "제목", "share_button").toBytes()))
        val f = raw.readUntil(MsgType.PAGE_HANDOFF)
        assertFalse(f.isResponse)
        assertEquals(id, f.str("handoff_id")); assertEquals(url, f.str("url")); assertEquals("share_button", f.str("source"))
        // 허용 목록 밖 유형은 매니저·세션이 보내지 않는다
        assertFalse(m.sendFrame(peer.deviceId, MsgType.FILE_OFFER, "{}".toByteArray()))
        assertFalse(m.sendFrame(UUID.randomUUID().toString(), MsgType.PAGE_HANDOFF, "{}".toByteArray()))
    }

    @Test
    fun `보내기 창구가 직접 연결로 보내고 ACK 를 받아 열렸다고 돌려준다`() {
        val peer = registeredPeer().also { ts.add(it) }
        val m = manager()
        val raw = connect(m, peer)
        val sender = PageHandoffSender(
            direct = object : DirectPort {
                override fun isConnected(deviceId: String) = m.isDirectConnected(deviceId)
                override fun send(deviceId: String, type: MsgType, body: ByteArray) = m.sendFrame(deviceId, type, body)
            },
            relay = object : RelayPort {
                override fun isConnected(deviceId: String) = false
                override fun send(deviceId: String, type: MsgType, body: ByteArray) = RelaySendResult.NOT_CONNECTED
            },
            peerFeatures = { m.peerInfo(it)?.features },
            timing = PageHandoffSender.Timing(ackWaitMs = 20_000),
        )
        m.frameHandler = LinkFrameHandler { id, type, h, body -> sender.onFrame(id, type, h, body) }
        // 노트북: PAGE_HANDOFF 를 받으면 ACK(응답 비트)를 돌려준다
        val t = thread(isDaemon = true) {
            val f = raw.readUntil(MsgType.PAGE_HANDOFF)
            raw.send(MsgType.PAGE_HANDOFF_ACK, PageHandoffAck(f.str("handoff_id")!!, true).toBytes(), response = true)
        }
        val r = sender.sendPageHandoff(peer.deviceId, url)
        t.join(5_000)
        assertEquals(HandoffOutcome.OPENED, r.outcome); assertEquals(HandoffRoute.DIRECT, r.route)
        // 응답 비트가 없는 ACK 도 받는다(규격이 방향만 정했다)
        val t2 = thread(isDaemon = true) {
            val f = raw.readUntil(MsgType.PAGE_HANDOFF)
            raw.send(MsgType.PAGE_HANDOFF_ACK, PageHandoffAck(f.str("handoff_id")!!, false, reason = "blocked").toBytes(), response = false)
        }
        val r2 = sender.sendPageHandoff(peer.deviceId, "https://second.example/")
        t2.join(5_000)
        assertEquals(HandoffOutcome.REJECTED, r2.outcome); assertEquals("blocked", r2.reason)
    }

    @Test
    fun `노트북이 page_handoff 를 알리지 않으면 보내지 않는다`() {
        val peer = registeredPeer().also { ts.add(it) }
        val m = manager()
        connect(m, peer, features = listOf("file"))
        val sender = PageHandoffSender(
            direct = object : DirectPort {
                override fun isConnected(deviceId: String) = m.isDirectConnected(deviceId)
                override fun send(deviceId: String, type: MsgType, body: ByteArray) = m.sendFrame(deviceId, type, body)
            },
            relay = object : RelayPort {
                override fun isConnected(deviceId: String) = false
                override fun send(deviceId: String, type: MsgType, body: ByteArray) = RelaySendResult.NOT_CONNECTED
            },
            peerFeatures = { m.peerInfo(it)?.features },
        )
        assertEquals(HandoffOutcome.UNSUPPORTED_BY_PEER, sender.sendPageHandoff(peer.deviceId, url).outcome)
    }

    @Test
    fun `처리기가 없으면 받은 PAGE_HANDOFF 는 5003 으로 답하고 연결은 유지한다`() {
        val peer = registeredPeer().also { ts.add(it) }
        val m = manager()
        val raw = connect(m, peer)
        raw.send(MsgType.PAGE_HANDOFF, PageHandoffMsg(UUID.randomUUID().toString(), url, null, "share_button").toBytes())
        assertEquals(Json.num(5003L), raw.readUntil(MsgType.ERROR).json()["code"])
        raw.sendJson(MsgType.PING, obj("nonce" to jstr("a")))
        raw.readUntil(MsgType.PONG)
        assertTrue(m.isDirectConnected(peer.deviceId))
        assertNull(m.frameHandler)
    }

    @Test
    fun `처리기가 있으면 받은 PAGE_HANDOFF 와 ACK 를 넘긴다`() {
        val peer = registeredPeer().also { ts.add(it) }
        val m = manager()
        val raw = connect(m, peer)
        val got = java.util.concurrent.CopyOnWriteArrayList<Pair<String, MsgType>>()
        m.frameHandler = LinkFrameHandler { id, type, _, _ -> got += id to type }
        raw.send(MsgType.PAGE_HANDOFF, PageHandoffMsg(UUID.randomUUID().toString(), url, null, "share_button").toBytes())
        raw.send(MsgType.PAGE_HANDOFF_ACK, PageHandoffAck(UUID.randomUUID().toString(), true).toBytes(), response = true)
        waitUntil(what = "처리기 호출") { got.size == 2 }
        assertEquals(listOf(MsgType.PAGE_HANDOFF, MsgType.PAGE_HANDOFF_ACK), got.map { it.second })
        assertEquals(peer.deviceId.lowercase(), got[0].first)
        assertNotNull(raw)
    }
}
