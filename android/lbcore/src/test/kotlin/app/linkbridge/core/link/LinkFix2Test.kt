package app.linkbridge.core.link

import app.linkbridge.core.Bytes
import app.linkbridge.core.ErrorCode
import app.linkbridge.core.Json
import app.linkbridge.core.Message
import app.linkbridge.core.MsgType
import app.linkbridge.core.PairedDevice
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** 2차 수정 회귀 시험: ACK 전용(4.7-9), 보류 직접 전달(4.7-10), 주소 후보, 연결 단위 request_id, 끊김 사유 표시. */
class LinkFix2Test {
    private val clock = FakeClock()
    private val ts = TestStore()
    private val managers = ArrayList<LinkManager>()
    private val raws = ArrayList<Raw>()

    private class Connector(val clock: FakeClock) : LinkConnector {
        class Call(val host: String, val port: Int, val peerId: String)
        val calls = CopyOnWriteArrayList<Call>()
        val script = java.util.Collections.synchronizedList(ArrayList<ConnectFailure?>()) // null=성공
        val peerSides = ConcurrentLinkedQueue<Socket>()
        @Volatile var default: ConnectFailure? = null
        override fun connect(host: String, port: Int, peer: PairedDevice, timeoutMs: Int): ConnectResult {
            calls += Call(host, port, peer.deviceId)
            val f = if (script.isEmpty()) default else script.removeAt(0)
            if (f != null) return ConnectResult(null, f)
            val (a, b) = socketPair()
            peerSides += b
            return ConnectResult(PlainChannel(a))
        }
    }

    private class Events : LinkListener {
        val restarts = java.util.concurrent.atomic.AtomicInteger()
        @Volatile var last: LinkSnapshot = LinkSnapshot.EMPTY
        override fun onSnapshot(snapshot: LinkSnapshot) { last = snapshot }
        override fun onDiscoveryRestart() { restarts.incrementAndGet() }
    }

    private val connector = Connector(clock)
    private val events = Events()

    private fun manager(store: TestStore = ts, rule: DialRule = DialRule { _, _, _ -> true }): LinkManager = LinkManager(
        deviceId = store.deviceId, store = store.store, state = store.store, requestIds = store.counter(),
        localInfo = { LinkManager.deviceInfo(store.deviceId, "내 폰", app.linkbridge.core.Platform.ANDROID, "14", "0.1.0") },
        connector = connector, listener = events, clock = clock, wallClock = { 1_700_000_000_000L + clock.nowMs() },
        timeouts = LinkTimeouts(preAuthHeaderMs = 800, preAuthBodyMs = 800, frameMs = 1500, unpairAckMs = 600, pollMaxMs = 15),
        dialRule = rule, backoff = BackoffPolicy(jitter = 0.0),
    ).also { managers += it }

    @AfterTest
    fun cleanup() {
        managers.forEach { runCatching { it.stop(null) } }
        raws.forEach { runCatching { it.close() } }
        connector.peerSides.forEach { runCatching { it.close() } }
    }

    private fun addPeer(epoch: Long = 1): PairedDevice = registeredPeer(UUID.randomUUID().toString(), "학교 노트북", epoch).also { ts.add(it) }
    private fun idPrefix(d: PairedDevice) = d.deviceId.take(8)

    private fun accept(peer: PairedDevice): Raw {
        waitUntil(what = "연결기 호출") { connector.peerSides.isNotEmpty() }
        val raw = Raw(connector.peerSides.poll(), Bytes.uuidToBytes(peer.deviceId)).also { raws += it }
        raw.readUntil(MsgType.DEVICE_INFO)
        raw.sendDeviceInfo(defaultInfo(peer.deviceId))
        return raw
    }

    private fun inbound(m: LinkManager, peer: PairedDevice): Raw {
        val (a, b) = socketPair()
        val raw = Raw(b, Bytes.uuidToBytes(peer.deviceId)).also { raws += it }
        Thread { m.onInbound(PlainChannel(a), peer.fingerprintHex) }.apply { isDaemon = true }.start()
        return raw
    }

    private fun awaitState(peer: PairedDevice, s: LinkState) =
        waitUntil(what = "상태 $s") { events.last.peers.firstOrNull { it.deviceId == peer.deviceId }?.state == s }

    // ───────────── 3. ACK 전용(4.7-9) ─────────────

    @Test
    fun receivedUnpairLeavesAnAckOnlyRecordAndReplaysAreAckedOnly() {
        val peer = addPeer(epoch = 2)
        val m = manager()
        m.start(autoTick = false)
        m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 47810)
        val raw = accept(peer)
        awaitState(peer, LinkState.CONNECTED)
        val uid = UUID.randomUUID().toString()
        raw.sendJson(MsgType.UNPAIR, obj("unpair_id" to jstr(uid), "key_epoch" to Json.num(2L)))
        raw.readUntil(MsgType.UNPAIR)
        waitUntil(what = "등록 삭제") { ts.store.list().isEmpty() }
        val rec = ts.store.ackOnlyPeers().single()
        assertEquals(peer.deviceId, rec.deviceId)
        assertEquals(peer.fingerprintHex, rec.fingerprintHex)
        // 상대가 ACK를 못 받아 같은 UNPAIR를 다시 보내러 온다.
        val again = inbound(m, peer)
        again.sendJson(MsgType.UNPAIR, obj("unpair_id" to jstr(uid), "key_epoch" to Json.num(2L)))
        val ack = again.readUntil(MsgType.UNPAIR)
        assertTrue(ack.isResponse)
        assertEquals(uid, ack.str("unpair_id"))
        assertTrue(again.waitClosed(), "ACK만 하고 닫는다")
        assertTrue(ts.store.list().isEmpty(), "다시 등록되지 않는다")
        // 기록은 재시작 뒤에도 남는다.
        assertEquals(1, ts.reopen().ackOnlyPeers().size)
    }

    @Test
    fun ackOnlyConnectionAnswersNotPairedToAnythingElse() {
        val peer = addPeer(epoch = 1)
        val m = manager()
        m.start(autoTick = false)
        ts.store.applyReceivedUnpair(peer.deviceId, UUID.randomUUID().toString(), 1, 1_700_000_000_000L)
        m.refreshPeers()
        val raw = inbound(m, peer)
        raw.sendDeviceInfo(defaultInfo(peer.deviceId))
        val err = raw.readUntil(MsgType.ERROR)
        assertEquals(Json.num(ErrorCode.ERR_NOT_PAIRED.code.toLong()), err.json()["code"])
        assertTrue(err.isResponse)
        assertTrue(raw.waitClosed())
    }

    @Test
    fun ackOnlyRecordIsDroppedWhenTheDeviceIsRegisteredAgainAndAfter30Days() {
        val peer = addPeer(epoch = 1)
        ts.store.applyReceivedUnpair(peer.deviceId, UUID.randomUUID().toString(), 1, 1_000L)
        assertEquals(1, ts.store.ackOnlyPeers().size)
        ts.store.purgeExpired(1_000L + UNPAIR_RETENTION_MS + 1)
        assertTrue(ts.store.ackOnlyPeers().isEmpty(), "30일 뒤 지운다")
        ts.add(peer)
        ts.store.applyReceivedUnpair(peer.deviceId, UUID.randomUUID().toString(), 1, 2_000L)
        ts.add(peer) // 다시 등록
        assertTrue(ts.store.ackOnlyPeers().isEmpty(), "다시 등록하면 ACK 전용 기록을 지운다")
    }

    // ───────────── 15. 보류 UNPAIR 직접 전달(4.7-10) ─────────────

    @Test
    fun pendingUnpairIsDialedDirectlyWithoutTheWhoDialsFirstRule() {
        val peer = addPeer(epoch = 3)
        val m = manager(rule = DialRule { _, _, _ -> false }) // 평소 규칙이면 절대 걸지 않는 쪽
        m.start(autoTick = false)
        m.onEndpoint(idPrefix(peer), null, "10.0.0.7", 47810)
        assertEquals(0, connector.calls.size)
        connector.default = null
        assertEquals(UnpairOutcome.PENDING, m.unpair(peer.deviceId))
        waitUntil(what = "직접 걸기") { connector.calls.size == 1 }
        waitUntil(what = "소켓") { connector.peerSides.isNotEmpty() }
        val raw = Raw(connector.peerSides.poll(), Bytes.uuidToBytes(peer.deviceId)).also { raws += it }
        val first = raw.read(3000)!!
        assertEquals(MsgType.UNPAIR, first.msgType, "첫 프레임이 UNPAIR")
        raw.sendJson(MsgType.UNPAIR, obj("unpair_id" to jstr(first.str("unpair_id")!!), "ok" to Json.Bool(true), "in_reply_to" to jstr(first.rid.toString())), response = true)
        waitUntil(what = "보류 해제") { ts.store.pendingUnpairs().isEmpty() }
        waitUntil(what = "화면 보류 목록 비움") { events.last.pending.isEmpty() }
    }

    @Test
    fun lastKnownAddressIsStoredWithThePendingUnpair() {
        val peer = addPeer()
        val m = manager(rule = DialRule { _, _, _ -> false })
        m.start(autoTick = false)
        m.onEndpoint(idPrefix(peer), null, "10.0.0.7", 47810)
        m.unpair(peer.deviceId)
        assertEquals("10.0.0.7:47810", ts.store.pendingUnpairs().single().lastAddr)
        assertEquals("10.0.0.7:47810", ts.reopen().pendingUnpairs().single().lastAddr)
    }

    // ───────────── 2·17. 주소 후보 ─────────────

    @Test
    fun candidatesAreCappedAtFourWithIpv4First() {
        val peer = addPeer()
        var allow = false
        val m = manager(rule = DialRule { _, _, _ -> allow })
        m.start(autoTick = false)
        connector.default = ConnectFailure.UNREACHABLE
        m.onEndpoint(idPrefix(peer), null, "fe80::1", 47810)
        for (i in 1..5) m.onEndpoint(idPrefix(peer), null, "10.0.0.$i", 47810)
        assertEquals(0, connector.calls.size)
        allow = true
        m.tick()
        waitUntil(what = "후보를 차례로 시도") { connector.calls.size >= 4 }
        Thread.sleep(100)
        assertEquals(listOf("10.0.0.5", "10.0.0.4", "10.0.0.3", "10.0.0.2"), connector.calls.map { it.host }, "최대 4개, IPv4 우선(IPv6와 가장 오래된 것은 밀려난다)")
    }

    @Test
    fun forgedAdvertisementIsDroppedAndTheNextCandidateConnects() {
        val peer = addPeer()
        val m = manager()
        m.start(autoTick = false)
        connector.default = ConnectFailure.PIN_MISMATCH
        connector.script.add(ConnectFailure.PIN_MISMATCH) // 첫 후보(위조)는 지문이 안 맞고
        connector.script.add(null) // 둘째 후보가 진짜
        // 두 후보를 한 번에 알린다(첫 알림이 곧바로 걸기 시작하므로 시계로 막지 않고 시도 횟수로 본다).
        m.hintAddress(peer.deviceId, "10.0.0.66", 47810)
        waitUntil(what = "첫 시도") { connector.calls.isNotEmpty() }
        val raw = run {
            m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 47810)
            // 첫 시도가 둘째 알림보다 먼저 실패로 끝나면 재시도 대기에 들어간다. 시험 시계는 저절로 흐르지 않으므로 직접 넘긴다.
            waitUntil(what = "연결기 소켓") {
                if (connector.peerSides.isEmpty()) { clock.advance(1_000); m.tick() }
                connector.peerSides.isNotEmpty()
            }
            accept(peer)
        }
        awaitState(peer, LinkState.CONNECTED)
        assertEquals(AuthHint.NONE, events.last.peers.single().authHint, "위조 광고 하나로 '다른 기기' 경고를 띄우지 않는다")
        assertNotNull(raw)
    }

    @Test
    fun pinMismatchRestartsDiscovery() {
        val peer = addPeer()
        connector.default = ConnectFailure.PIN_MISMATCH
        val m = manager()
        m.start(autoTick = false)
        m.onEndpoint(idPrefix(peer), null, "10.0.0.9", 47810)
        waitUntil(what = "탐색 재시작") { events.restarts.get() >= 1 }
    }

    @Test
    fun networkChangeAndRefreshRestartDiscovery() {
        val peer = addPeer()
        val m = manager()
        m.start(autoTick = false)
        val n0 = events.restarts.get()
        m.onNetworkChanged(true)
        assertTrue(events.restarts.get() > n0, "주소를 버린 뒤 mDNS를 다시 찾는다")
        val n1 = events.restarts.get()
        addPeer()
        m.refreshPeers()
        assertTrue(events.restarts.get() > n1)
        assertNotNull(peer)
    }

    @Test
    fun registrationAddressIsUsedAsACandidateAndLastGoodAddressIsStoredAndReused() {
        val peer = addPeer()
        connector.default = null
        val m = manager()
        m.start(autoTick = false)
        m.hintAddress(peer.deviceId, "192.168.0.20", 47811) // 등록 직후 PairTarget의 host:port
        waitUntil(what = "발신") { connector.calls.size == 1 }
        assertEquals("192.168.0.20", connector.calls[0].host)
        accept(peer)
        awaitState(peer, LinkState.CONNECTED)
        m.stop(null)
        assertEquals("192.168.0.20:47811", ts.store.lastConnected(peer.deviceId)?.lastAddr)
        // 앱을 다시 켜면 mDNS를 기다리지 않고 저장된 마지막 주소로 먼저 걸어 본다(규격 3.3).
        val before = connector.calls.size
        val m2 = manager(store = ts)
        m2.start(autoTick = false)
        m2.tick()
        waitUntil(what = "저장된 주소로 발신") { connector.calls.size > before }
        assertEquals("192.168.0.20", connector.calls.last().host)
        assertEquals(47811, connector.calls.last().port)
    }

    // ───────────── A. 연결 단위 request_id ─────────────

    @Test
    fun requestIdIsCheckedPerConnectionSoCrossingConnectionsAreNotRejected() {
        val peer = addPeer()
        val m = manager()
        m.start(autoTick = false)
        val one = inbound(m, peer)
        one.readUntil(MsgType.DEVICE_INFO)
        one.send(MsgType.DEVICE_INFO, Message.encode(defaultInfo(peer.deviceId)), rid = 100)
        awaitState(peer, LinkState.CONNECTED)
        one.send(MsgType.PING, "{\"nonce\":\"a\"}".toByteArray(), rid = 120)
        one.readUntil(MsgType.PONG)
        // 교차 연결: 다른 연결의 request_id는 더 낮을 수 있다. 연결 단위 검사라서 거부하지 않는다.
        val two = inbound(m, peer)
        two.readUntil(MsgType.DEVICE_INFO)
        two.send(MsgType.DEVICE_INFO, Message.encode(defaultInfo(peer.deviceId)), rid = 50)
        two.send(MsgType.PING, "{\"nonce\":\"b\"}".toByteArray(), rid = 51)
        val pong = two.readUntil(MsgType.PONG)
        assertTrue(pong.isResponse)
        // 같은 연결 안에서는 여전히 늘어나야 한다.
        two.send(MsgType.PING, "{\"nonce\":\"c\"}".toByteArray(), rid = 51)
        val err = two.readUntil(MsgType.ERROR)
        assertEquals(Json.num(ErrorCode.ERR_REQUEST_ID_REUSED.code.toLong()), err.json()["code"])
    }

    // ───────────── 13. 끊김 사유·인증 실패 표시·연결 시각 고정 ─────────────

    @Test
    fun peerByeReasonIsShownWhileNotConnectedAndClearedWhenConnected() {
        val peer = addPeer()
        connector.default = null
        val m = manager()
        m.start(autoTick = false)
        m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 47810)
        val raw = accept(peer)
        awaitState(peer, LinkState.CONNECTED)
        raw.sendJson(MsgType.BYE, obj("reason" to jstr("shutdown")))
        waitUntil(what = "끊김") { events.last.peers.single().state != LinkState.CONNECTED }
        assertEquals(PeerEndReason.USER_QUIT_OR_SHUTDOWN, events.last.peers.single().peerEndReason)
        assertEquals(PeerEndReason.BG_OFF, byeReasonKind("bg_off"))
        assertEquals(PeerEndReason.DUPLICATE, byeReasonKind("duplicate"))
    }

    @Test
    fun peerNotPairedErrorRaisesTheRejectHintAtOnce() {
        val peer = addPeer()
        connector.default = null
        val m = manager()
        m.start(autoTick = false)
        m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 47810)
        val raw = accept(peer)
        awaitState(peer, LinkState.CONNECTED)
        raw.sendJson(MsgType.ERROR, obj("code" to Json.num(ErrorCode.ERR_NOT_PAIRED.code.toLong()), "fatal" to Json.Bool(true), "in_reply_to" to jstr("0")), response = true)
        waitUntil(what = "인증 실패 힌트") { events.last.peers.singleOrNull()?.authHint == AuthHint.PEER_REJECTS_US }
    }

    @Test
    fun connectedSinceIsFixedAtEstablishmentNotTheCurrentTime() {
        val peer = addPeer()
        connector.default = null
        val m = manager()
        m.start(autoTick = false)
        m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 47810)
        accept(peer)
        awaitState(peer, LinkState.CONNECTED)
        val v1 = events.last.peers.single()
        clock.advance(20_000); m.tick(); Thread.sleep(50)
        val v2 = events.last.peers.single()
        assertNotNull(v1.connectedSinceMs)
        assertEquals(v1.connectedSinceMs, v2.connectedSinceMs, "0.5초마다 바뀌지 않는다")
        assertEquals(v1.lastConnectedMs, v2.lastConnectedMs)
    }

    // ───────────── 20. 저장소·ID 비교 ─────────────

    @Test
    fun requestIdCounterIsOnePerStoreAndReservationNeverShrinks() {
        val s = ts.store
        assertSame(s.requestIdCounter(), s.requestIdCounter())
        val c = s.requestIdCounter()
        val first = c.next()
        val second = c.next()
        assertTrue(second > first)
    }

    @Test
    fun deviceIdOrderUsesRawBytesLexicographically() {
        assertTrue(idLess("00000000-0000-0000-0000-000000000001", "00000000-0000-0000-0000-000000000002"))
        assertTrue(idLess("0fffffff-ffff-ffff-ffff-ffffffffffff", "f0000000-0000-0000-0000-000000000000"))
        assertNull(null)
    }
}
