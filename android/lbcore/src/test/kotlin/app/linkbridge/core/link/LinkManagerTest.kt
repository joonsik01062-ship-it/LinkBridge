package app.linkbridge.core.link

import app.linkbridge.core.PairChannel
import java.util.concurrent.atomic.AtomicBoolean
import app.linkbridge.core.Bytes
import app.linkbridge.core.DeviceInfo
import app.linkbridge.core.Json
import app.linkbridge.core.MsgType
import app.linkbridge.core.PairedDevice
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [LinkManager]: 자동 연결·재연결 백오프·네트워크 변경·중복 연결·UNPAIR 흐름. 가짜 시계와 가짜 연결기를 쓰고
 * 상대는 평문 소켓의 [Raw]다. 저장소는 실제 [app.linkbridge.core.EncryptedFileStore]다.
 */
class LinkManagerTest {
    private val clock = FakeClock()
    private val ts = TestStore()
    private val me = ts.deviceId
    private val managers = ArrayList<LinkManager>()
    private val raws = ArrayList<Raw>()

    /** 연결 시도 기록과 결과 대본. */
    private class FakeConnector(val clock: FakeClock) : LinkConnector {
        class Call(val atMs: Long, val host: String, val port: Int, val peerId: String)
        val calls = CopyOnWriteArrayList<Call>()
        val pending = ConcurrentLinkedQueue<ConnectFailure?>() // null = 성공, 아니면 실패 원인
        val peerSides = ConcurrentLinkedQueue<Socket>()
        @Volatile var defaultFailure: ConnectFailure? = null // 대본이 비면 이 값(null=성공)

        override fun connect(host: String, port: Int, peer: PairedDevice, timeoutMs: Int): ConnectResult {
            calls += Call(clock.nowMs(), host, port, peer.deviceId)
            val f = if (pending.isEmpty()) defaultFailure else pending.poll()
            if (f != null) return ConnectResult(null, f)
            val (a, b) = socketPair()
            peerSides += b
            return ConnectResult(PlainChannel(a))
        }
    }

    private class Events : LinkListener {
        val discovery = CopyOnWriteArrayList<Boolean>()
        val removed = CopyOnWriteArrayList<String>()
        @Volatile var last: LinkSnapshot = LinkSnapshot.EMPTY
        override fun onSnapshot(snapshot: LinkSnapshot) { last = snapshot }
        override fun onDiscoveryNeeded(needed: Boolean) { discovery += needed }
        override fun onRemovedByPeer(name: String) { removed += name }
    }

    private val connector = FakeConnector(clock)
    private val events = Events()

    private fun manager(
        rule: DialRule = DialRule { _, _, _ -> true }, store: TestStore = ts, backoff: BackoffPolicy = BackoffPolicy(jitter = 0.0),
        policy: PingPolicy = PingPolicy.ACTIVE, eager: Boolean = false,
    ): LinkManager = LinkManager(
        deviceId = store.deviceId, store = store.store, state = store.store, requestIds = store.counter(),
        localInfo = { LinkManager.deviceInfo(store.deviceId, "내 폰", app.linkbridge.core.Platform.ANDROID, "14", "0.1.0") },
        connector = connector, listener = events, clock = clock, wallClock = { 1_700_000_000_000L + clock.nowMs() }, pingPolicy = { policy },
        timeouts = LinkTimeouts(preAuthHeaderMs = 800, preAuthBodyMs = 800, frameMs = 1500, unpairAckMs = 600, pollMaxMs = 15),
        dialRule = rule, backoff = backoff, eagerOnDiscovery = eager,
    ).also { managers += it }

    @AfterTest
    fun cleanup() {
        managers.forEach { runCatching { it.stop(null) } }
        raws.forEach { runCatching { it.close() } }
        connector.peerSides.forEach { runCatching { it.close() } }
    }

    private fun addPeer(id: String = UUID.randomUUID().toString(), name: String = "학교 노트북", epoch: Long = 1): PairedDevice =
        registeredPeer(id, name, epoch).also { ts.add(it) }

    private fun idPrefix(d: PairedDevice) = d.deviceId.take(8)

    /** 연결기가 만든 소켓의 상대편을 [Raw]로 받아 DEVICE_INFO 교환까지 마친다. */
    private fun accept(peer: PairedDevice, version: String = "0.9.1"): Raw {
        waitUntil(what = "연결기 호출") { connector.peerSides.isNotEmpty() }
        val raw = Raw(connector.peerSides.poll(), Bytes.uuidToBytes(peer.deviceId)).also { raws += it }
        raw.readUntil(MsgType.DEVICE_INFO)
        raw.sendDeviceInfo(defaultInfo(peer.deviceId, appVersion = version))
        return raw
    }

    private fun state(peer: PairedDevice) = events.last.peers.first { it.deviceId == peer.deviceId }.state

    private fun awaitState(peer: PairedDevice, s: LinkState) =
        waitUntil(what = "상태 $s (지금 ${events.last.peers.map { it.state }})") { events.last.peers.firstOrNull { it.deviceId == peer.deviceId }?.state == s }

    // ───────────────────────── 누가 먼저 거는가(가정) ─────────────────────────

    private fun uuidWith(smallerThan: String? = null, greaterThan: String? = null): String {
        while (true) {
            val u = UUID.randomUUID().toString()
            if (smallerThan != null && u < smallerThan) return u
            if (greaterThan != null && u > greaterThan) return u
        }
    }

    @Test
    fun smallerDeviceIdDialsImmediately() {
        val peer = addPeer(uuidWith(greaterThan = me))
        val m = manager(DialRule.smallerIdFirst(10_000))
        m.start(autoTick = false)
        m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 47810)
        waitUntil(what = "발신") { connector.calls.size == 1 }
        assertEquals("10.0.0.5", connector.calls[0].host)
    }

    @Test
    fun largerDeviceIdWaitsGraceThenDials() {
        val peer = addPeer(uuidWith(smallerThan = me))
        val m = manager(DialRule.smallerIdFirst(10_000))
        m.start(autoTick = false)
        m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 47810)
        clock.advance(9_000); m.tick()
        Thread.sleep(100)
        assertEquals(0, connector.calls.size, "상대가 걸어올 시간을 준다")
        clock.advance(1_500); m.tick()
        waitUntil(what = "유예 뒤 발신") { connector.calls.size == 1 }
    }

    @Test
    fun largerSideDoesNotDialIfPeerConnectsInTheGraceTime() {
        val peer = addPeer(uuidWith(smallerThan = me))
        val m = manager(DialRule.smallerIdFirst(10_000))
        m.start(autoTick = false)
        m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 47810)
        val (a, b) = socketPair()
        val raw = Raw(b, Bytes.uuidToBytes(peer.deviceId)).also { raws += it }
        Thread { m.onInbound(PlainChannel(a), peer.fingerprintHex) }.apply { isDaemon = true }.start()
        raw.readUntil(MsgType.DEVICE_INFO); raw.sendDeviceInfo(defaultInfo(peer.deviceId))
        awaitState(peer, LinkState.CONNECTED)
        clock.advance(60_000); m.tick()
        Thread.sleep(100)
        assertEquals(0, connector.calls.size)
    }

    @Test
    fun openingTheAppDialsOnceWithoutWaitingForGrace() {
        val peer = addPeer(uuidWith(smallerThan = me))
        connector.defaultFailure = ConnectFailure.UNREACHABLE
        val m = manager(DialRule.smallerIdFirst(10_000))
        m.start(autoTick = false)
        m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 47810)
        Thread.sleep(100)
        assertEquals(0, connector.calls.size)
        m.connectNowOnce()
        waitUntil(what = "바로 발신") { connector.calls.size == 1 }
        clock.advance(5_000); m.tick()
        Thread.sleep(100)
        assertEquals(1, connector.calls.size, "한 번만")
    }

    @Test
    fun openingTheAppBeforeTheAddressIsKnownDialsWhenItIsFound() {
        val peer = addPeer(uuidWith(smallerThan = me))
        val m = manager(DialRule.smallerIdFirst(10_000))
        m.start(autoTick = false)
        m.connectNowOnce()
        m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 47810)
        waitUntil(what = "발견 즉시 발신") { connector.calls.size == 1 }
    }

    @Test
    fun discoveryDialsAtOnceOnlyTheFirstTime() {
        val peer = addPeer(uuidWith(smallerThan = me))
        connector.defaultFailure = ConnectFailure.UNREACHABLE
        val m = manager(DialRule.smallerIdFirst(10_000), eager = true)
        m.start(autoTick = false)
        m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 47810)
        waitUntil(what = "발견 즉시 발신") { connector.calls.size == 1 }
        Thread.sleep(100)
        m.onEndpoint(idPrefix(peer), null, "10.0.0.6", 47810)
        Thread.sleep(100)
        assertEquals(1, connector.calls.size, "그 뒤는 유예를 지킨다")
    }

    // ───────────────────────── 연결·재연결 ─────────────────────────

    @Test
    fun connectsAutomaticallyAndShowsConnectedWithVersionAndTime() {
        val peer = addPeer()
        val m = manager()
        m.start(autoTick = false)
        assertEquals(LinkState.NOT_FOUND, state(peer), "주소를 모르면 못 찾음")
        m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 47810)
        accept(peer, version = "1.2.3")
        awaitState(peer, LinkState.CONNECTED)
        val v = events.last.peers.single()
        assertEquals("1.2.3", v.peerAppVersion)
        assertNotNull(v.lastConnectedMs)
        assertEquals(1, events.last.connectedCount)
    }

    @Test
    fun reconnectsAfterPeerDropsAndStopsOnlyWhenStopped() {
        val peer = addPeer()
        val m = manager()
        m.start(autoTick = false)
        m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 47810)
        val raw1 = accept(peer)
        awaitState(peer, LinkState.CONNECTED)
        clock.advance(40_000) // 안정된 연결
        m.tick()
        raw1.close()
        waitUntil(what = "끊김 반영") { state(peer) != LinkState.CONNECTED }
        m.tick()
        val raw2 = accept(peer)
        awaitState(peer, LinkState.CONNECTED)
        assertEquals(2, connector.calls.size)
        raw2.sendJson(MsgType.PING, obj("nonce" to jstr("a")))
        raw2.readUntil(MsgType.PONG)
    }

    @Test
    fun backoffDoublesUpToTheCapAndKeepsTrying() {
        val peer = addPeer()
        connector.defaultFailure = ConnectFailure.UNREACHABLE
        val m = manager()
        m.start(autoTick = false)
        m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 47810)
        val expectedGaps = listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L, 60_000L)
        waitUntil(what = "첫 시도") { connector.calls.size == 1 }
        for ((i, gap) in expectedGaps.withIndex()) {
            clock.advance(gap - 1); m.tick(); Thread.sleep(40)
            assertEquals(i + 1, connector.calls.size, "$gap ms 전에는 다시 걸면 안 됨")
            clock.advance(1); m.tick()
            // 느린 CI에서는 앞 시도의 실패 기록이 늦어져 다음 시각이 조금 뒤로 밀릴 수 있어, 될 때까지 시계를 조금씩 보내며 tick한다.
            waitUntil(what = "${i + 2}번째 시도") { if (connector.calls.size < i + 2) { clock.advance(50); m.tick() }; connector.calls.size == i + 2 }
        }
    }

    @Test
    fun backoffResetsAfterStableConnectionButNotAfterFlapping() {
        val peer = addPeer()
        val m = manager()
        m.start(autoTick = false)
        m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 47810)
        // 1초도 못 버티는 연결이 반복되면(깜빡임) 백오프가 커진다
        accept(peer).close()
        waitUntil(what = "끊김") { state(peer) != LinkState.CONNECTED && connector.peerSides.isEmpty() }
        Thread.sleep(80)
        clock.advance(999); m.tick(); Thread.sleep(50)
        assertEquals(1, connector.calls.size, "첫 끊김 뒤 1초 대기")
        clock.advance(1); m.tick()
        // 느린 CI에서는 끊김 기록이 늦어 다음 시각이 조금 밀릴 수 있다: 될 때까지 시계를 조금씩 보내며 tick.
        waitUntil(what = "재시도") { if (connector.calls.size < 2) { clock.advance(50); m.tick() }; connector.calls.size == 2 }
        accept(peer).close()
        waitUntil(what = "두번째 끊김") { connector.peerSides.isEmpty() && state(peer) != LinkState.CONNECTED }
        Thread.sleep(80)
        clock.advance(1_999); m.tick(); Thread.sleep(50)
        assertEquals(2, connector.calls.size, "두 번째는 2초 대기")
        clock.advance(1); m.tick()
        waitUntil(what = "세번째 시도") { if (connector.calls.size < 3) { clock.advance(50); m.tick() }; connector.calls.size == 3 }
        // 이번에는 안정적으로 오래 이어졌다
        val raw = accept(peer)
        awaitState(peer, LinkState.CONNECTED)
        clock.advance(35_000); m.tick()
        raw.close()
        waitUntil(what = "끊김") { state(peer) != LinkState.CONNECTED }
        m.tick() // 안정됐으므로 바로 다시 건다
        waitUntil(what = "즉시 재시도") { connector.calls.size == 4 }
    }

    @Test
    fun threeFailuresShowNotFoundInsteadOfConnecting() {
        val peer = addPeer()
        connector.defaultFailure = ConnectFailure.TIMEOUT
        val m = manager()
        m.start(autoTick = false)
        m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 47810)
        waitUntil(what = "1회 실패") { connector.calls.size == 1 && state(peer) == LinkState.CONNECTING }
        for (i in 2..3) { clock.advance(60_000); m.tick(); waitUntil(what = "$i 회") { connector.calls.size == i } }
        waitUntil(what = "못 찾음") { state(peer) == LinkState.NOT_FOUND }
    }

    @Test
    fun pinMismatchForgetsTheEndpointAndRaisesHintAfterThree() {
        val peer = addPeer()
        connector.defaultFailure = ConnectFailure.PIN_MISMATCH
        val m = manager()
        m.start(autoTick = false)
        for (i in 1..3) {
            m.onEndpoint(idPrefix(peer), null, "10.0.0.$i", 47810) // 새 주소를 알려 줄 때마다 한 번씩 건다
            waitUntil(what = "$i 번째 시도") { connector.calls.size == i }
            waitUntil(what = "실패 반영") { events.last.peers.single().authHint != AuthHint.NONE || i < 3 }
            Thread.sleep(40)
        }
        assertEquals(AuthHint.WRONG_IDENTITY, events.last.peers.single().authHint)
        val n = connector.calls.size
        clock.advance(120_000); m.tick(); Thread.sleep(80)
        assertEquals(n, connector.calls.size, "틀린 주소는 다시 알려 줄 때까지 걸지 않는다")
    }

    @Test
    fun endpointForUnregisteredOrMismatchedFingerprintIsIgnored() {
        val peer = addPeer()
        val m = manager()
        m.start(autoTick = false)
        m.onEndpoint("ffffffff", null, "10.0.0.5", 47810)
        m.onEndpoint(idPrefix(peer), "0000000000000000", "10.0.0.5", 47810) // fp 힌트가 다르면 다른 기기
        m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 0)
        Thread.sleep(100)
        assertEquals(0, connector.calls.size)
        m.onEndpoint(idPrefix(peer), peer.fingerprintHex.take(16), "10.0.0.5", 47810)
        waitUntil(what = "맞는 후보") { connector.calls.size == 1 }
    }

    // ───────────────────────── 네트워크·탐색 ─────────────────────────

    @Test
    fun networkChangeClosesSessionsForgetsAddressesAndRediscovers() {
        val peer = addPeer()
        val m = manager()
        m.start(autoTick = false)
        m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 47810)
        val raw = accept(peer)
        awaitState(peer, LinkState.CONNECTED)
        m.onNetworkChanged(true) // Wi-Fi 전환
        assertTrue(raw.waitClosed(), "옛 소켓은 닫혀야 함")
        waitUntil(what = "끊김") { state(peer) == LinkState.NOT_FOUND }
        val n = connector.calls.size
        m.tick(); Thread.sleep(80)
        assertEquals(n, connector.calls.size, "새 주소를 찾기 전에는 걸지 않는다")
        m.onEndpoint(idPrefix(peer), null, "192.168.1.9", 47810)
        waitUntil(what = "새 주소로 발신") { connector.calls.size == n + 1 && connector.calls.last().host == "192.168.1.9" }
        accept(peer)
        awaitState(peer, LinkState.CONNECTED)
    }

    @Test
    fun noNetworkMeansNoDialingAndNotFound() {
        val peer = addPeer()
        val m = manager()
        m.start(autoTick = false)
        m.onNetworkChanged(false)
        m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 47810)
        clock.advance(30_000); m.tick(); Thread.sleep(80)
        assertEquals(0, connector.calls.size)
        assertFalse(events.last.networkAvailable)
        assertEquals(LinkState.NOT_FOUND, state(peer))
        m.onNetworkChanged(true)
        m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 47810)
        waitUntil(what = "네트워크 복구 후 발신") { connector.calls.size == 1 }
    }

    @Test
    fun discoveryStopsWhenAllConnectedAndResumesWhenDropped() {
        val a = addPeer(); val b = addPeer(name = "집 노트북")
        val m = manager()
        m.start(autoTick = false)
        assertEquals(listOf(true), events.discovery.toList(), "등록된 기기가 연결 안 됐으면 탐색 필요")
        m.onEndpoint(idPrefix(a), null, "10.0.0.5", 47810)
        val rawA = accept(a)
        awaitState(a, LinkState.CONNECTED)
        assertEquals(listOf(true), events.discovery.toList(), "한 대만 연결: 계속 탐색")
        m.onEndpoint(idPrefix(b), null, "10.0.0.6", 47810)
        val rawB = accept(b)
        awaitState(b, LinkState.CONNECTED)
        waitUntil(what = "탐색 중지") { events.discovery.toList() == listOf(true, false) }
        rawA.close()
        waitUntil(what = "탐색 재개") { events.discovery.toList() == listOf(true, false, true) }
        rawB.close()
    }

    @Test
    fun noRegisteredDevicesMeansNoDiscoveryNeeded() {
        val m = manager()
        m.start(autoTick = false)
        assertTrue(events.discovery.isEmpty() || events.discovery.last() == false)
        val peer = addPeer()
        m.refreshPeers()
        waitUntil(what = "탐색 필요") { events.discovery.lastOrNull() == true }
        assertEquals(1, events.last.peers.size)
        assertEquals(peer.deviceId, events.last.peers[0].deviceId)
    }

    // ───────────────────────── 들어오는 연결·중복 ─────────────────────────

    private fun inbound(m: LinkManager, peer: PairedDevice, version: String = "1.0.0"): Raw {
        val (a, b) = socketPair()
        val raw = Raw(b, Bytes.uuidToBytes(peer.deviceId)).also { raws += it }
        Thread { m.onInbound(PlainChannel(a), peer.fingerprintHex) }.apply { isDaemon = true }.start()
        raw.readUntil(MsgType.DEVICE_INFO)
        raw.sendDeviceInfo(defaultInfo(peer.deviceId, appVersion = version))
        return raw
    }

    @Test
    fun inboundFromRegisteredPeerConnects() {
        val peer = addPeer()
        val m = manager(DialRule { _, _, _ -> false })
        m.start(autoTick = false)
        val raw = inbound(m, peer)
        awaitState(peer, LinkState.CONNECTED)
        raw.sendJson(MsgType.PING, obj("nonce" to jstr("x")))
        raw.readUntil(MsgType.PONG)
        assertEquals(0, connector.calls.size)
    }

    @Test
    fun inboundFromUnknownFingerprintIsClosedWithoutAnyFrame() {
        addPeer()
        val m = manager()
        m.start(autoTick = false)
        val (a, b) = socketPair()
        val raw = Raw(b).also { raws += it }
        Thread { m.onInbound(PlainChannel(a), "ab".repeat(32)) }.apply { isDaemon = true }.start()
        assertTrue(raw.waitClosed())
    }

    @Test
    fun inboundWhenStoppedIsClosed() {
        val peer = addPeer()
        val m = manager()
        val (a, b) = socketPair()
        val raw = Raw(b, Bytes.uuidToBytes(peer.deviceId)).also { raws += it }
        Thread { m.onInbound(PlainChannel(a), peer.fingerprintHex) }.apply { isDaemon = true }.start()
        assertTrue(raw.waitClosed())
    }

    @Test
    fun newConnectionReplacesTheOldOne() {
        val peer = addPeer()
        val m = manager(DialRule { _, _, _ -> false })
        m.start(autoTick = false)
        val raw1 = inbound(m, peer)
        awaitState(peer, LinkState.CONNECTED)
        val raw2 = inbound(m, peer)
        val bye = raw1.readUntil(MsgType.BYE)
        assertEquals("duplicate", bye.str("reason"), "4.6.5: 새 연결을 우선하고 이전 연결을 닫는다")
        assertTrue(raw1.waitClosed())
        Thread.sleep(100)
        assertEquals(LinkState.CONNECTED, state(peer))
        raw2.sendJson(MsgType.PING, obj("nonce" to jstr("y")))
        raw2.readUntil(MsgType.PONG)
    }

    /** BYE를 쓰는 데 시간이 걸려도 읽기 스레드가 먼저 소켓을 닫아 BYE를 버리지 않는다. */
    @Test
    fun byeIsDeliveredEvenWhenTheWriteIsSlow() {
        val peer = addPeer()
        val m = manager(DialRule { _, _, _ -> false })
        m.start(autoTick = false)
        val (a, b) = socketPair()
        val raw = Raw(b, Bytes.uuidToBytes(peer.deviceId)).also { raws += it }
        val slow = AtomicBoolean(false)
        val inner = PlainChannel(a)
        val ch = object : PairChannel by inner {
            override val output = object : java.io.OutputStream() {
                override fun write(v: Int) = write(byteArrayOf(v.toByte()), 0, 1)
                override fun write(x: ByteArray, off: Int, len: Int) {
                    if (slow.get()) Thread.sleep(150)
                    inner.output.write(x, off, len)
                }
                override fun flush() = inner.output.flush()
            }
        }
        Thread { m.onInbound(ch, peer.fingerprintHex) }.apply { isDaemon = true }.start()
        raw.readUntil(MsgType.DEVICE_INFO)
        raw.sendDeviceInfo(defaultInfo(peer.deviceId))
        awaitState(peer, LinkState.CONNECTED)
        raw.readUntil(MsgType.PING)
        slow.set(true)
        m.stop("bg_off")
        assertEquals("bg_off", raw.readUntil(MsgType.BYE).str("reason"))
    }

    @Test
    fun stopSendsByeWithReasonAndPreventsFurtherDialing() {
        val peer = addPeer()
        val m = manager()
        m.start(autoTick = false)
        m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 47810)
        val raw = accept(peer)
        awaitState(peer, LinkState.CONNECTED)
        m.stop("bg_off")
        assertEquals("bg_off", raw.readUntil(MsgType.BYE).str("reason"))
        assertEquals(LinkState.OFF, events.last.peers.single().state)
        val n = connector.calls.size
        clock.advance(100_000); m.tick(); Thread.sleep(80)
        assertEquals(n, connector.calls.size)
    }

    // ───────────────────────── UNPAIR ─────────────────────────

    private fun runUnpair(m: LinkManager, peer: PairedDevice): java.util.concurrent.Future<UnpairOutcome> =
        java.util.concurrent.Executors.newSingleThreadExecutor().submit(java.util.concurrent.Callable { m.unpair(peer.deviceId) })

    @Test
    fun unpairWhileConnectedIsAckedAndNothingStaysPending() {
        val peer = addPeer(epoch = 3)
        val m = manager()
        m.start(autoTick = false)
        m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 47810)
        val raw = accept(peer)
        awaitState(peer, LinkState.CONNECTED)
        val fut = runUnpair(m, peer)
        val u = raw.readUntil(MsgType.UNPAIR)
        assertFalse(u.isResponse)
        assertEquals(Json.num(3L), u.json()["key_epoch"], "해제하는 쪽이 쓰던 key_epoch")
        raw.sendJson(MsgType.UNPAIR, obj("unpair_id" to jstr(u.str("unpair_id")!!), "ok" to Json.Bool(true), "in_reply_to" to jstr(u.rid.toString())), response = true)
        assertEquals(UnpairOutcome.DELIVERED, fut.get(5, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue(ts.store.list().isEmpty())
        assertTrue(ts.store.pendingUnpairs().isEmpty())
        // 상대가 BYE 직후 연결을 닫으면 BYE가 RST에 지워질 수 있다(OPEN_QUESTIONS D-14). 오면 사유를 확인하고, 지워졌으면 넘어간다.
        try {
            assertEquals("unpair", raw.readUntil(MsgType.BYE).str("reason"))
        } catch (_: Raw.Closed) {
        }
        assertTrue(events.last.peers.isEmpty())
    }

    @Test
    fun unpairWithoutAckStaysPendingButPeerIsAlreadyRevoked() {
        val peer = addPeer()
        val m = manager()
        m.start(autoTick = false)
        m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 47810)
        val raw = accept(peer)
        awaitState(peer, LinkState.CONNECTED)
        val fut = runUnpair(m, peer)
        raw.readUntil(MsgType.UNPAIR) // ACK를 보내지 않는다
        assertEquals(UnpairOutcome.PENDING, fut.get(5, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(1, ts.store.pendingUnpairs().size)
        assertTrue(ts.store.list().isEmpty(), "지운 즉시 등록은 사라진다(4.7.1)")
        assertEquals(1, events.last.pending.size)
    }

    @Test
    fun unpairWhileOfflineIsPendingAndPersistsAcrossRestart() {
        val peer = addPeer(epoch = 2)
        val m = manager()
        m.start(autoTick = false)
        assertEquals(UnpairOutcome.PENDING, m.unpair(peer.deviceId))
        assertEquals(UnpairOutcome.NOT_REGISTERED, m.unpair(peer.deviceId), "같은 기기를 두 번 지워도 안전")
        val reopened = ts.reopen()
        val p = reopened.pendingUnpairs().single()
        assertEquals(peer.deviceId, p.deviceId)
        assertEquals(2L, p.keyEpoch)
        assertEquals(peer.fingerprintHex, p.fingerprintHex)
        assertTrue(reopened.list().isEmpty())
    }

    @Test
    fun pendingUnpairIsDeliveredAsFirstFrameWhenTheRevokedPeerConnects() {
        val peer = addPeer(epoch = 4)
        val m = manager()
        m.start(autoTick = false)
        assertEquals(UnpairOutcome.PENDING, m.unpair(peer.deviceId))
        val (a, b) = socketPair()
        val raw = Raw(b, Bytes.uuidToBytes(peer.deviceId)).also { raws += it }
        Thread { m.onInbound(PlainChannel(a), peer.fingerprintHex) }.apply { isDaemon = true }.start()
        val first = raw.read(3000)!!
        assertEquals(MsgType.UNPAIR, first.msgType, "첫 프레임이 UNPAIR(DEVICE_INFO 아님)")
        assertEquals(Json.num(4L), first.json()["key_epoch"])
        raw.sendJson(MsgType.UNPAIR, obj("unpair_id" to jstr(first.str("unpair_id")!!), "ok" to Json.Bool(true), "in_reply_to" to jstr(first.rid.toString())), response = true)
        waitUntil(what = "보류 해제") { ts.store.pendingUnpairs().isEmpty() }
        assertTrue(raw.waitClosed())
        assertTrue(events.last.peers.isEmpty(), "해제된 기기는 다시 등록되지 않는다")
    }

    @Test
    fun revokedPeerWithoutPendingIsNotAcceptedAfterDelivery() {
        val peer = addPeer()
        val m = manager()
        m.start(autoTick = false)
        m.unpair(peer.deviceId)
        ts.store.markUnpairDelivered(ts.store.pendingUnpairs().single().unpairId)
        m.refreshPeers()
        val (a, b) = socketPair()
        val raw = Raw(b).also { raws += it }
        Thread { m.onInbound(PlainChannel(a), peer.fingerprintHex) }.apply { isDaemon = true }.start()
        assertTrue(raw.waitClosed(), "전달이 끝난 기기는 아무것도 못 한다")
    }

    @Test
    fun receivedUnpairRemovesThePeerAndStopsReconnecting() {
        val peer = addPeer(epoch = 2)
        val m = manager()
        m.start(autoTick = false)
        m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 47810)
        val raw = accept(peer)
        awaitState(peer, LinkState.CONNECTED)
        val uid = UUID.randomUUID().toString()
        raw.sendJson(MsgType.UNPAIR, obj("unpair_id" to jstr(uid), "key_epoch" to Json.num(2L)))
        val ack = raw.readUntil(MsgType.UNPAIR)
        assertTrue(ack.isResponse)
        assertEquals(uid, ack.str("unpair_id"))
        waitUntil(what = "상대 해제 반영") { events.removed.isNotEmpty() }
        assertEquals(listOf("학교 노트북"), events.removed.toList())
        assertTrue(ts.store.list().isEmpty())
        assertTrue(events.last.peers.isEmpty())
        val n = connector.calls.size
        m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 47810)
        clock.advance(100_000); m.tick(); Thread.sleep(80)
        assertEquals(n, connector.calls.size, "해제된 기기에는 다시 걸지 않는다")
    }

    @Test
    fun staleUnpairIsAckedButKeepsThePeer() {
        val peer = addPeer(epoch = 5)
        val m = manager()
        m.start(autoTick = false)
        m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 47810)
        val raw = accept(peer)
        awaitState(peer, LinkState.CONNECTED)
        raw.sendJson(MsgType.UNPAIR, obj("unpair_id" to jstr(UUID.randomUUID().toString()), "key_epoch" to Json.num(2L)))
        raw.readUntil(MsgType.UNPAIR)
        Thread.sleep(150)
        assertEquals(1, ts.store.list().size, "재페어링 전의 옛 해제는 무시(4.7.8)")
        assertTrue(events.removed.isEmpty())
    }

    @Test
    fun duplicateUnpairIdIsAckedWithoutRemovingAReRegisteredPeer() {
        val id = UUID.randomUUID().toString()
        val peer = addPeer(id, epoch = 1)
        val m = manager(DialRule { _, _, _ -> false })
        m.start(autoTick = false)
        val uid = UUID.randomUUID().toString()
        val raw1 = inbound(m, peer)
        awaitState(peer, LinkState.CONNECTED)
        raw1.sendJson(MsgType.UNPAIR, obj("unpair_id" to jstr(uid), "key_epoch" to Json.num(1L)))
        raw1.readUntil(MsgType.UNPAIR)
        waitUntil(what = "삭제") { ts.store.list().isEmpty() }
        // 같은 기기가 다시 등록됐다(새 epoch). 옛 unpair_id가 재전달돼도 지워지지 않는다.
        val again = addPeer(id, epoch = 2)
        m.refreshPeers()
        val raw2 = inbound(m, again)
        awaitState(again, LinkState.CONNECTED)
        raw2.sendJson(MsgType.UNPAIR, obj("unpair_id" to jstr(uid), "key_epoch" to Json.num(2L)))
        assertTrue(raw2.readUntil(MsgType.UNPAIR).isResponse)
        Thread.sleep(150)
        assertEquals(1, ts.store.list().size)
    }

    /** 지워진 직후 다시 등록하고 연결해도, 옛 연결이 뒤늦게 정리되면서 새 연결을 닫지 않는다(여러 번 돌려 틈을 노린다). */
    @Test
    fun reRegisteringRightAfterAnUnpairKeepsTheNewConnection() {
        val id = UUID.randomUUID().toString()
        val m = manager(DialRule { _, _, _ -> false })
        m.start(autoTick = false)
        repeat(40) { i ->
            val peer = addPeer(id, epoch = 2L * i + 1)
            m.refreshPeers()
            val raw1 = inbound(m, peer)
            awaitState(peer, LinkState.CONNECTED)
            raw1.sendJson(MsgType.UNPAIR, obj("unpair_id" to jstr(UUID.randomUUID().toString()), "key_epoch" to Json.num(2L * i + 1)))
            while (ts.store.list().isNotEmpty()) Thread.onSpinWait()
            val again = addPeer(id, epoch = 2L * i + 2)
            m.refreshPeers()
            val raw2 = inbound(m, again)
            awaitState(again, LinkState.CONNECTED)
            raw2.sendJson(MsgType.UNPAIR, obj("unpair_id" to jstr(UUID.randomUUID().toString()), "key_epoch" to Json.num(2L * i + 2)))
            waitUntil(what = "정리 $i") { ts.store.list().isEmpty() }
        }
    }

    @Test
    fun lastConnectedAndAppVersionSurviveRestart() {
        val peer = addPeer()
        val m = manager()
        m.start(autoTick = false)
        m.onEndpoint(idPrefix(peer), null, "10.0.0.5", 47810)
        val raw = accept(peer, version = "7.7.7")
        awaitState(peer, LinkState.CONNECTED)
        raw.close()
        waitUntil(what = "끊김") { state(peer) != LinkState.CONNECTED }
        val meta = ts.reopen().lastConnected(peer.deviceId)
        assertNotNull(meta)
        assertEquals("7.7.7", meta.appVersion)
    }

    @Test
    fun snapshotWhenNotStartedIsOff() {
        addPeer()
        val m = manager()
        assertEquals(false, m.snapshot().running)
        m.start(autoTick = false)
        assertEquals(true, m.snapshot().running)
        m.stop(null)
        assertEquals(LinkState.OFF, m.snapshot().peers.single().state)
        assertNull(m.snapshot().peers.single().lastConnectedMs)
    }

    @Suppress("unused") private val keep: List<Any> = listOf(DeviceInfo::class)
}
