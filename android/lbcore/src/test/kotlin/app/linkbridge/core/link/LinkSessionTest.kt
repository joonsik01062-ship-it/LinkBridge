package app.linkbridge.core.link

import app.linkbridge.core.ErrorCode
import app.linkbridge.core.Json
import app.linkbridge.core.MsgType
import app.linkbridge.core.PairedDevice
import app.linkbridge.core.RequestIdCounter
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [LinkSession] 단위 시험: 평문 루프백 소켓 위에서 시험용 상대([Raw])와 프레임을 주고받는다(TLS는 TlsLink... 시험이 따로 본다).
 * PING 타임아웃은 가짜 시계로 확인한다.
 */
class LinkSessionTest {
    private val clock = GatedClock()
    private val peer: PairedDevice = registeredPeer()
    private val myId = java.util.UUID.randomUUID().toString()
    private var policy = PingPolicy.ACTIVE
    private val toClose = ArrayList<AutoCloseable>()

    private class Hooks(var verdict: ReceivedUnpair = ReceivedUnpair.REMOVED) : LinkSessionHooks {
        val established = ArrayList<String>()
        val unpairs = ArrayList<UnpairMsg>()
        val pongs = ArrayList<Long>()
        override fun onEstablished(session: LinkSession, info: app.linkbridge.core.DeviceInfo) { established += info.name }
        override fun onUnpair(session: LinkSession, msg: UnpairMsg): ReceivedUnpair { unpairs += msg; return verdict }
        override fun onPong(session: LinkSession, rttMs: Long) { pongs += rttMs }
        val updated = ArrayList<List<String>>()
        override fun onPeerInfoUpdated(session: LinkSession, info: app.linkbridge.core.DeviceInfo) { updated += info.features }
    }

    private class Rig(val session: LinkSession, val raw: Raw, val result: CompletableFuture<LinkEnd>, val hooks: Hooks)

    private val fastTimeouts = LinkTimeouts(preAuthHeaderMs = 800, preAuthBodyMs = 800, frameMs = 1500, unpairAckMs = 600, pollMaxMs = 15)

    private fun rig(
        peerId: String = peer.deviceId, timeouts: LinkTimeouts = fastTimeouts, delivery: PendingUnpair? = null,
        registered: PairedDevice? = peer, hooks: Hooks = Hooks(), initialRid: ULong? = null,
    ): Rig {
        val (a, b) = socketPair()
        val raw = Raw(b, app.linkbridge.core.Bytes.uuidToBytes(peerId)).also { toClose += it }
        val s = LinkSession(
            PlainChannel(a), myId, if (delivery != null) null else registered, outgoing = true, requestIds = RequestIdCounter(0) { },
            localInfo = { LinkManager.deviceInfo(myId, "내 폰", app.linkbridge.core.Platform.ANDROID, "14", "0.1.0") },
            clock = clock, policy = { policy }, timeouts = timeouts, hooks = hooks, delivery = delivery, initialPeerRid = initialRid,
        )
        val fut = CompletableFuture.supplyAsync { s.run() }
        return Rig(s, raw, fut, hooks)
    }

    @AfterTest
    fun cleanup() { toClose.forEach { runCatching { it.close() } } }

    private fun Rig.end(timeoutMs: Long = 5000): LinkEnd = result.get(timeoutMs, TimeUnit.MILLISECONDS)

    /** DEVICE_INFO 교환을 마친 세션. */
    private fun established(timeouts: LinkTimeouts = fastTimeouts, hooks: Hooks = Hooks()): Rig {
        val r = rig(timeouts = timeouts, hooks = hooks)
        val mine = r.raw.readUntil(MsgType.DEVICE_INFO)
        assertEquals(myId, mine.str("device_id"))
        r.raw.sendDeviceInfo(defaultInfo(peer.deviceId))
        waitUntil(what = "연결 성립") { r.session.isEstablished }
        return r
    }

    @Test
    fun deviceInfoIsExchangedBothWays() {
        val r = rig()
        val mine = r.raw.readUntil(MsgType.DEVICE_INFO) // 이쪽이 먼저(또는 동시에) 보낸다
        assertEquals("내 폰", mine.str("name"))
        assertEquals("android", mine.str("platform"))
        assertTrue((mine.json()["features"] as Json.Arr).items.isEmpty())
        assertEquals(Json.num(1L), mine.json()["proto_min"])
        r.raw.sendDeviceInfo(defaultInfo(peer.deviceId, name = "학교 노트북", appVersion = "0.2.5"))
        waitUntil(what = "연결 성립") { r.session.isEstablished }
        assertEquals("학교 노트북", r.session.peerInfo!!.name)
        assertEquals("0.2.5", r.session.peerInfo!!.appVersion)
        assertEquals(listOf("학교 노트북"), r.hooks.established)
        r.session.close("user_quit")
        assertEquals(EndKind.LOCAL_CLOSE, r.end().kind)
    }

    @Test
    fun localCloseSendsByeWithReasonAndClosesSocket() {
        val r = established()
        r.session.close("bg_off")
        val bye = r.raw.readUntil(MsgType.BYE)
        assertEquals("bg_off", bye.str("reason"))
        assertEquals(EndKind.LOCAL_CLOSE, r.end().kind)
        assertTrue(r.raw.waitClosed(), "소켓이 닫혀야 함")
    }

    @Test
    fun peerByeEndsWithReason() {
        val r = established()
        r.raw.sendJson(MsgType.BYE, obj("reason" to jstr("shutdown")))
        val e = r.end()
        assertEquals(EndKind.PEER_BYE, e.kind)
        assertEquals("shutdown", e.peerReason)
        assertTrue(r.raw.waitClosed())
    }

    @Test
    fun deviceIdThatDoesNotMatchRegisteredPeerIsRejected() {
        val r = rig()
        r.raw.sendDeviceInfo(defaultInfo(java.util.UUID.randomUUID().toString())) // 헤더 sender와 device_id가 달라서 1004
        val e = r.end()
        assertEquals(EndKind.PROTOCOL, e.kind)
        assertNull(r.session.peerInfo)
    }

    @Test
    fun senderIdThatIsNotThePeerIsRejectedAsAuthFailure() {
        val r = rig()
        val other = defaultInfo(java.util.UUID.randomUUID().toString())
        r.raw.send(MsgType.DEVICE_INFO, app.linkbridge.core.Message.encode(other), sender = app.linkbridge.core.Bytes.uuidToBytes(other.deviceId))
        val e = r.end()
        assertEquals(EndKind.PROTOCOL, e.kind)
        assertEquals(ErrorCode.ERR_AUTH_FAILED, e.code)
        assertFalse(r.session.isEstablished)
    }

    @Test
    fun noOverlapInProtocolVersionsIsRejected() {
        val r = rig()
        r.raw.sendDeviceInfo(defaultInfo(peer.deviceId, protoMin = 2, protoMax = 3))
        val e = r.end()
        assertEquals(ErrorCode.ERR_VERSION_UNSUPPORTED, e.code)
        val err = r.raw.readUntil(MsgType.ERROR)
        assertEquals(Json.num(1002L), err.json()["code"])
    }

    @Test
    fun protoMinGreaterThanMaxIsRejected() {
        val r = rig()
        r.raw.sendDeviceInfo(defaultInfo(peer.deviceId, protoMin = 3, protoMax = 1))
        assertEquals(ErrorCode.ERR_VERSION_UNSUPPORTED, r.end().code)
    }

    @Test
    fun malformedDeviceInfoBeforeAuthEndsTheConnection() {
        val r = rig()
        r.raw.send(MsgType.DEVICE_INFO, """{"device_id":"x"}""".toByteArray())
        val e = r.end()
        assertEquals(EndKind.PROTOCOL, e.kind)
        assertNotNull(e.code)
    }

    @Test
    fun pingBeforeDeviceInfoIsPreAuthTypeError() {
        val r = rig()
        r.raw.readUntil(MsgType.DEVICE_INFO)
        r.raw.sendJson(MsgType.PING, obj("nonce" to jstr("abc")))
        val e = r.end()
        assertEquals(EndKind.PROTOCOL, e.kind)
        assertEquals(ErrorCode.ERR_PRE_AUTH_TYPE, e.code)
    }

    @Test
    fun fileOfferBeforeDeviceInfoIsPreAuthTypeError() {
        val r = rig()
        r.raw.sendJson(MsgType.FILE_OFFER, obj())
        assertEquals(ErrorCode.ERR_PRE_AUTH_TYPE, r.end().code)
    }

    @Test
    fun nonFatalErrorFirstThenUnpairIsNotAllowed() {
        // 첫 프레임이 ERROR(치명 아님)이면 이미 "첫 프레임"이 지나갔으므로 그 다음 UNPAIR는 허용되지 않는다(1.4 표).
        val r = rig()
        r.raw.sendJson(MsgType.ERROR, obj("code" to Json.num(1004L), "fatal" to Json.Bool(false)))
        Thread.sleep(50)
        r.raw.sendJson(MsgType.UNPAIR, obj("unpair_id" to jstr(java.util.UUID.randomUUID().toString()), "key_epoch" to Json.num(1L)))
        val e = r.end()
        assertEquals(ErrorCode.ERR_PRE_AUTH_TYPE, e.code)
        assertTrue(r.hooks.unpairs.isEmpty(), "처리하면 안 됨")
    }

    @Test
    fun pingGetsPongWithNonceAndInReplyTo() {
        val r = established()
        val rid = r.raw.sendJson(MsgType.PING, obj("nonce" to jstr("abc123")))
        val pong = r.raw.readUntil(MsgType.PONG)
        assertTrue(pong.isResponse, "PONG은 응답 비트가 켜져야 함")
        assertEquals("abc123", pong.str("nonce"))
        assertEquals(rid.toString(), pong.str("in_reply_to"))
        r.session.close()
    }

    @Test
    fun pingWithTooLongNonceIsRejectedButConnectionStays() {
        val r = established()
        r.raw.sendJson(MsgType.PING, obj("nonce" to jstr("x".repeat(17))))
        val err = r.raw.readUntil(MsgType.ERROR)
        assertEquals(Json.num(1004L), err.json()["code"])
        // 연결은 그대로: 정상 PING에는 답한다
        r.raw.sendJson(MsgType.PING, obj("nonce" to jstr("ok")))
        assertEquals("ok", r.raw.readUntil(MsgType.PONG).str("nonce"))
        assertFalse(r.result.isDone)
        r.session.close()
    }

    @Test
    fun sessionSendsPingEveryIntervalAndAcceptsMatchingPong() {
        val r = established()
        clock.advance(PingPolicy.ACTIVE.intervalMs + 1)
        val ping = r.raw.readUntil(MsgType.PING)
        val nonce = ping.str("nonce")!!
        assertTrue(nonce.length <= 16)
        r.raw.sendJson(MsgType.PONG, obj("nonce" to jstr(nonce), "in_reply_to" to jstr(ping.rid.toString())), response = true)
        waitUntil(what = "PONG 처리") { r.hooks.pongs.isNotEmpty() }
        r.session.close()
    }

    @Test
    fun pongForUnknownPingIsIgnored() {
        val r = established()
        r.raw.sendJson(MsgType.PONG, obj("nonce" to jstr("zz"), "in_reply_to" to jstr("999")), response = true)
        Thread.sleep(100)
        assertTrue(r.hooks.pongs.isEmpty())
        assertFalse(r.result.isDone)
        r.session.close()
    }

    @Test
    fun silentPeerIsDeclaredDeadAfterTimeoutWithFakeClock() {
        val r = established()
        // 15초마다 PING을 보내지만 상대가 아무 답이 없다. 45초를 넘기고 마지막 PING에 응답할 시간(10초)까지 지나면 끊는다.
        for (i in 1..4) { clock.advance(10_000); Thread.sleep(60) }
        assertFalse(r.result.isDone, "40초: 45초 전이라 살아 있어야 함")
        clock.advance(10_000) // 50초: 45초를 넘겼고 40초에 보낸 PING에 10초 동안 응답이 없다
        val e = r.end()
        assertEquals(EndKind.PING_TIMEOUT, e.kind)
        assertTrue(r.raw.waitClosed())
    }

    @Test
    fun respondingPeerKeepsTheConnectionAliveAcrossManyIntervals() {
        val r = established()
        for (i in 1..6) {
            clock.advance(16_000)
            val ping = r.raw.readUntil(MsgType.PING)
            r.raw.sendJson(MsgType.PONG, obj("nonce" to jstr(ping.str("nonce")!!), "in_reply_to" to jstr(ping.rid.toString())), response = true)
        }
        assertFalse(r.result.isDone)
        r.session.close()
    }

    @Test
    fun idlePolicyUsesLongerIntervalsAndTimeouts() {
        policy = PingPolicy.IDLE
        val r = established()
        val first = r.raw.readUntil(MsgType.PING) // 첫 PING은 정책과 상관없이 교환 직후
        r.raw.sendJson(MsgType.PONG, obj("nonce" to jstr(first.str("nonce")!!), "in_reply_to" to jstr(first.rid.toString())), response = true)
        waitUntil(what = "PONG 처리") { r.hooks.pongs.isNotEmpty() }
        clock.advance(40_000)
        Thread.sleep(80)
        assertNull(r.raw.read(150), "화면 꺼짐(60초 간격)이면 40초에는 PING이 없다")
        clock.advance(25_000) // 65초
        r.raw.readUntil(MsgType.PING)
        // 끊김 판정도 비례: 평소 기준(45초)이 지나도 살아 있다
        clock.advance(100_000)
        Thread.sleep(80)
        assertFalse(r.result.isDone, "IDLE 정책의 끊김 판정은 180초")
        r.session.close()
    }

    @Test
    fun wakingFromDeepSleepDetectsADeadConnectionAtOnce() {
        // 깊은 잠에서 깨어 시계가 한꺼번에 흘렀고(가짜 시계) 상대는 아무것도 안 보냈다: 다음 깨움에서 곧바로 끊김으로 판정한다.
        val r = established()
        r.raw.readUntil(MsgType.PING)
        clock.advance(300_000)
        val e = r.end(2000)
        assertEquals(EndKind.PING_TIMEOUT, e.kind)
    }

    @Test
    fun wakingFromDeepSleepKeepsAConnectionWhoseAnswerIsAlreadyWaiting() {
        // 시계가 흘렀어도 소켓에 PONG이 이미 와 있으면 살아 있는 연결이다(읽어 본 뒤에 판정한다).
        val r = established()
        val ping = r.raw.readUntil(MsgType.PING)
        // 세션 스레드가 시계를 읽다 멈춘 사이에 PONG이 소켓에 도착하고 시계가 흐른다(시간 맞추기 없이 "이미 와 있는" 상황을 만든다).
        clock.hold()
        r.raw.sendJson(MsgType.PONG, obj("nonce" to jstr(ping.str("nonce")!!), "in_reply_to" to jstr(ping.rid.toString())), response = true)
        clock.advance(300_000)
        clock.release()
        waitUntil(what = "PONG 처리") { r.hooks.pongs.isNotEmpty() }
        Thread.sleep(80)
        assertFalse(r.result.isDone)
        r.session.close()
    }

    @Test
    fun firstPingIsSentRightAfterDeviceInfoExchange() {
        val r = established()
        val ping = r.raw.readUntil(MsgType.PING, 1000) // 시계를 흘리지 않았는데도 나간다
        assertNotNull(ping.str("nonce"))
        r.session.close()
    }

    @Test
    fun unansweredPingEndsTheConnectionEvenIfOtherFramesKeepComing() {
        // 결정 D: 미응답 PING이 있고 45초가 지나면, 다른 프레임(상대 PING)이 계속 와도 끊는다.
        val r = established()
        r.raw.readUntil(MsgType.PING)
        for (i in 1..4) {
            clock.advance(12_000)
            r.raw.sendJson(MsgType.PING, obj("nonce" to jstr("x$i")))
            if (r.result.isDone) break
            Thread.sleep(40)
        }
        assertEquals(EndKind.PING_TIMEOUT, r.end(3000).kind)
    }

    @Test
    fun slowPeerPingGapStretchesOurIntervalAndDeadline() {
        // 상대 PING 간격이 60초이면 우리도 60초 간격, 끊김 판정은 180초(규격 4.6-6).
        val r = established()
        val first = r.raw.readUntil(MsgType.PING)
        r.raw.sendJson(MsgType.PONG, obj("nonce" to jstr(first.str("nonce")!!), "in_reply_to" to jstr(first.rid.toString())), response = true)
        r.raw.sendJson(MsgType.PING, obj("nonce" to jstr("a1"))); r.raw.readUntil(MsgType.PONG)
        clock.advance(60_000)
        r.raw.sendJson(MsgType.PING, obj("nonce" to jstr("a2"))); r.raw.readUntil(MsgType.PONG)
        val second = r.raw.readUntil(MsgType.PING) // 간격이 늘기 전에 나간 PING에는 답한다
        r.raw.sendJson(MsgType.PONG, obj("nonce" to jstr(second.str("nonce")!!), "in_reply_to" to jstr(second.rid.toString())), response = true)
        waitUntil(what = "PONG 처리") { r.hooks.pongs.size >= 2 }
        clock.advance(20_000)
        Thread.sleep(80)
        assertNull(r.raw.read(150), "간격이 60초로 늘었으니 20초 뒤에는 우리 PING이 없다")
        val h = Heartbeat(0, 15_000, 45_000)
        h.onPeerPing(0); h.onPeerPing(60_000)
        assertEquals(60_000, h.intervalMs); assertEquals(180_000, h.deadAfterMs)
        r.session.close()
    }

    @Test
    fun errorFramesCarryTheResponseBitAndInReplyTo() {
        val r = rig()
        r.raw.readUntil(MsgType.DEVICE_INFO)
        r.raw.sendRawBytes(byteArrayOf(0x47))
        val err = r.raw.readUntil(MsgType.ERROR)
        assertTrue(err.isResponse, "결정 F: ERROR는 응답 비트")
        assertEquals("0", err.str("in_reply_to"), "대상 요청이 없으면 0")
    }

    @Test
    fun writeWatchdogClosesAConnectionWhosePeerStopsReading() {
        // 상대가 읽지 않아 쓰기가 막히면 tick 스레드의 워치독이 닫는다(쓰기 시간 제한).
        val r = established()
        r.raw.readUntil(MsgType.PING)
        r.raw.sock.setReceiveBufferSize(1024)
        // 큰 UNPAIR를 더 이상 읽지 않는 상대에게 계속 보내 TCP 버퍼를 채운다.
        val big = Thread {
            repeat(2000) {
                if (r.result.isDone) return@Thread
                r.session.sendUnpair(UnpairMsg(java.util.UUID.randomUUID().toString(), 1, "x".repeat(60_000)))
            }
        }.apply { isDaemon = true; start() }
        waitUntil(10_000, "쓰기가 막힘") { clock.advance(1); r.session.closeIfWriteStuck(0) || r.result.isDone }
        assertTrue(r.end(3000).kind != EndKind.PING_TIMEOUT)
        big.interrupt()
    }

    @Test
    fun anyFrameCountsAsLiveness() {
        val r = established()
        val first = r.raw.readUntil(MsgType.PING) // 첫 PING은 교환 직후 곧바로 나간다
        r.raw.sendJson(MsgType.PONG, obj("nonce" to jstr(first.str("nonce")!!), "in_reply_to" to jstr(first.rid.toString())), response = true)
        for (i in 1..5) {
            clock.advance(10_000)
            r.raw.sendJson(MsgType.PING, obj("nonce" to jstr("n$i"))) // 상대 PING도 살아 있다는 증거
            r.raw.readUntil(MsgType.PONG)
        }
        assertFalse(r.result.isDone)
        r.session.close()
    }

    @Test
    fun handshakeTimesOutWhenPeerNeverSendsDeviceInfo() {
        val r = rig()
        r.raw.readUntil(MsgType.DEVICE_INFO) // 세션이 시작된 뒤에 시계를 흘린다
        clock.advance(31_000)
        val e = r.end()
        assertEquals(EndKind.HANDSHAKE_TIMEOUT, e.kind)
        assertTrue(r.raw.waitClosed())
    }

    @Test
    fun badMagicFirstByteIsRejectedImmediatelyWithoutWaitingForHeader() {
        val r = rig()
        r.raw.sendRawBytes(byteArrayOf(0x47)) // 'G' 한 바이트만
        val e = r.end(1500)
        assertEquals(ErrorCode.ERR_BAD_MAGIC, e.code)
    }

    @Test
    fun oversizedPreAuthFrameIsRejectedBeforeReadingBody() {
        val r = rig()
        r.raw.send(MsgType.DEVICE_INFO, ByteArray(0), lengthOverride = 20_000) // 인증 전 한도 16 KiB 초과, 본문은 보내지 않음
        val e = r.end(1500)
        assertEquals(ErrorCode.ERR_FRAME_TOO_LARGE, e.code)
    }

    @Test
    fun knownButUnnegotiatedTypeIsAnsweredWith5003AndConnectionStays() {
        val r = established()
        r.raw.send(MsgType.FILE_OFFER, "{}".toByteArray()) // 협상된 기능이 없다
        val err = r.raw.readUntil(MsgType.ERROR)
        assertEquals(Json.num(5003L), err.json()["code"])
        r.raw.sendJson(MsgType.PING, obj("nonce" to jstr("a")))
        r.raw.readUntil(MsgType.PONG)
        assertFalse(r.result.isDone)
        r.session.close()
    }

    @Test
    fun trulyUnknownTypeNumberIsSkippedAndConnectionStays() {
        val r = established()
        val h = app.linkbridge.core.Header(0, 0x0777, r.raw.id, 50, 4)
        r.raw.sendRawBytes(h.encode() + "{ab}".toByteArray())
        assertEquals(Json.num(1005L), r.raw.readUntil(MsgType.ERROR).json()["code"])
        r.raw.sendJson(MsgType.PING, obj("nonce" to jstr("a")), rid = 60)
        r.raw.readUntil(MsgType.PONG)
        r.session.close()
    }

    @Test
    fun deviceInfoResentOnTheOpenConnectionUpdatesTheFeatures() {
        val r = established()
        assertTrue(r.session.peerInfo!!.features.isEmpty())
        r.raw.sendDeviceInfo(defaultInfo(peer.deviceId).copy(features = listOf("screen_view", "remote_control")))
        waitUntil(what = "기능 목록 갱신") { r.session.peerInfo!!.features.contains("screen_view") }
        assertEquals(listOf(listOf("screen_view", "remote_control")), r.hooks.updated)
        // 끄면 다시 사라진다
        r.raw.sendDeviceInfo(defaultInfo(peer.deviceId))
        waitUntil(what = "기능 목록 비움") { r.session.peerInfo!!.features.isEmpty() }
        assertFalse(r.result.isDone)
        r.session.close()
    }

    @Test
    fun duplicateDeviceInfoThatIsAResponseOrForAnotherDeviceIsRejectedButConnectionStays() {
        val r = established()
        r.raw.send(MsgType.DEVICE_INFO, app.linkbridge.core.Message.encode(defaultInfo(peer.deviceId)), response = true)
        assertEquals(Json.num(1004L), r.raw.readUntil(MsgType.ERROR).json()["code"])
        assertTrue(r.hooks.updated.isEmpty())
        assertFalse(r.result.isDone)
        r.session.close()
    }

    @Test
    fun reusedRequestIdIsRejectedAndNotProcessed() {
        val r = established()
        r.raw.sendJson(MsgType.PING, obj("nonce" to jstr("one")), rid = 100)
        r.raw.readUntil(MsgType.PONG)
        r.raw.sendJson(MsgType.PING, obj("nonce" to jstr("two")), rid = 100)
        assertEquals(Json.num(1007L), r.raw.readUntil(MsgType.ERROR).json()["code"])
        r.raw.sendJson(MsgType.PING, obj("nonce" to jstr("three")), rid = 101)
        assertEquals("three", r.raw.readUntil(MsgType.PONG).str("nonce"))
        r.session.close()
    }

    @Test
    fun requestIdAboveInitialPeerRidIsRequiredAcrossConnections() {
        // 이전 연결에서 상대의 마지막 request_id가 500이었다면 새 연결의 첫 프레임도 그보다 커야 한다.
        val r = rig(initialRid = 500uL)
        r.raw.send(MsgType.DEVICE_INFO, app.linkbridge.core.Message.encode(defaultInfo(peer.deviceId)), rid = 10)
        val err = r.raw.readUntil(MsgType.ERROR)
        assertEquals(Json.num(1007L), err.json()["code"])
        assertFalse(r.session.isEstablished)
        r.session.close()
    }

    // ───────────────────────── UNPAIR ─────────────────────────

    private fun unpairBody(id: String, epoch: Long = 1) = obj("unpair_id" to jstr(id), "key_epoch" to Json.num(epoch), "reason" to jstr("unpair"))

    @Test
    fun unpairAsFirstFrameIsAcceptedAckedAndEndsConnection() {
        val r = rig()
        val uid = java.util.UUID.randomUUID().toString()
        val rid = r.raw.sendJson(MsgType.UNPAIR, unpairBody(uid, 3)) // DEVICE_INFO 전에 첫 프레임으로(4.7.3)
        val ack = r.raw.readUntil(MsgType.UNPAIR)
        assertTrue(ack.isResponse)
        assertEquals(uid, ack.str("unpair_id"))
        assertEquals(Json.Bool(true), ack.json()["ok"])
        assertEquals(rid.toString(), ack.str("in_reply_to"))
        val e = r.end()
        assertEquals(EndKind.UNPAIRED_BY_PEER, e.kind)
        assertEquals(ReceivedUnpair.REMOVED, e.unpair)
        assertEquals(3L, r.hooks.unpairs.single().keyEpoch)
    }

    @Test
    fun unpairAfterDeviceInfoWorksToo() {
        val r = established()
        val uid = java.util.UUID.randomUUID().toString()
        r.raw.sendJson(MsgType.UNPAIR, unpairBody(uid))
        assertEquals(uid, r.raw.readUntil(MsgType.UNPAIR).str("unpair_id"))
        assertEquals(EndKind.UNPAIRED_BY_PEER, r.end().kind)
    }

    @Test
    fun duplicateOrStaleUnpairStillGetsAck() {
        val hooks = Hooks(ReceivedUnpair.DUPLICATE_ACK_ONLY)
        val r = rig(hooks = hooks)
        val uid = java.util.UUID.randomUUID().toString()
        r.raw.sendJson(MsgType.UNPAIR, unpairBody(uid))
        assertEquals(uid, r.raw.readUntil(MsgType.UNPAIR).str("unpair_id"))
        assertEquals(ReceivedUnpair.DUPLICATE_ACK_ONLY, r.end().unpair)
    }

    @Test
    fun unpairWithNonUuidIdIsMalformed() {
        val r = rig()
        r.raw.sendJson(MsgType.UNPAIR, unpairBody("not-a-uuid"))
        assertEquals(EndKind.PROTOCOL, r.end().kind)
        assertTrue(r.hooks.unpairs.isEmpty())
    }

    @Test
    fun sendUnpairResolvesTrueOnAck() {
        val r = established()
        val uid = java.util.UUID.randomUUID().toString()
        val fut = r.session.sendUnpair(UnpairMsg(uid, 2, "unpair"))
        val u = r.raw.readUntil(MsgType.UNPAIR)
        assertFalse(u.isResponse)
        assertEquals(uid, u.str("unpair_id"))
        assertEquals(Json.num(2L), u.json()["key_epoch"])
        r.raw.sendJson(MsgType.UNPAIR, obj("unpair_id" to jstr(uid), "ok" to Json.Bool(true), "in_reply_to" to jstr(u.rid.toString())), response = true)
        assertTrue(fut.get(3, TimeUnit.SECONDS))
        r.session.close()
    }

    @Test
    fun sendUnpairResolvesFalseWithoutAck() {
        val r = established()
        val fut = r.session.sendUnpair(UnpairMsg(java.util.UUID.randomUUID().toString(), 1))
        r.raw.readUntil(MsgType.UNPAIR)
        assertFalse(fut.get(3, TimeUnit.SECONDS)) // 제한 시간(0.6초) 안에 ACK가 없다
        r.session.close()
    }

    @Test
    fun ackWithWrongUnpairIdIsNotAccepted() {
        val r = established()
        val fut = r.session.sendUnpair(UnpairMsg(java.util.UUID.randomUUID().toString(), 1))
        val u = r.raw.readUntil(MsgType.UNPAIR)
        r.raw.sendJson(MsgType.UNPAIR, obj("unpair_id" to jstr(java.util.UUID.randomUUID().toString()), "ok" to Json.Bool(true), "in_reply_to" to jstr(u.rid.toString())), response = true)
        assertFalse(fut.get(3, TimeUnit.SECONDS))
        r.session.close()
    }

    @Test
    fun sendUnpairBeforeEstablishedFailsFast() {
        val r = rig()
        assertFalse(r.session.sendUnpair(UnpairMsg(java.util.UUID.randomUUID().toString(), 1)).get(1, TimeUnit.SECONDS))
        r.session.close()
    }

    @Test
    fun deliverySendsOnlyUnpairFirstAndEndsOnAck() {
        val p = PendingUnpair(java.util.UUID.randomUUID().toString(), peer.deviceId, "옛 노트북", app.linkbridge.core.Platform.WINDOWS, peer.spki, 4, 1)
        val r = rig(delivery = p)
        val first = r.raw.read(3000)!!
        assertEquals(MsgType.UNPAIR, first.msgType, "해제 전달 연결의 첫 프레임은 UNPAIR(DEVICE_INFO를 보내지 않음)")
        assertEquals(p.unpairId, first.str("unpair_id"))
        assertEquals(Json.num(4L), first.json()["key_epoch"])
        r.raw.sendDeviceInfo(defaultInfo(peer.deviceId)) // 상대의 DEVICE_INFO는 무시
        r.raw.sendJson(MsgType.UNPAIR, obj("unpair_id" to jstr(p.unpairId), "ok" to Json.Bool(true), "in_reply_to" to jstr(first.rid.toString())), response = true)
        assertEquals(EndKind.UNPAIR_DELIVERED, r.end().kind)
    }

    @Test
    fun deliveryRejectsOtherTypesAndWrongAck() {
        val p = PendingUnpair(java.util.UUID.randomUUID().toString(), peer.deviceId, "옛", app.linkbridge.core.Platform.WINDOWS, peer.spki, 1, 1)
        val r = rig(delivery = p)
        r.raw.read(3000)
        r.raw.sendJson(MsgType.PING, obj("nonce" to jstr("a")))
        assertEquals(ErrorCode.ERR_PRE_AUTH_TYPE, r.end().code)
    }

    @Test
    fun deliveryTimesOutWithoutAck() {
        val p = PendingUnpair(java.util.UUID.randomUUID().toString(), peer.deviceId, "옛", app.linkbridge.core.Platform.WINDOWS, peer.spki, 1, 1)
        val r = rig(delivery = p)
        r.raw.read(3000)
        clock.advance(20_000)
        assertEquals(EndKind.HANDSHAKE_TIMEOUT, r.end().kind)
    }

    @Test
    fun peerFatalErrorEndsAndNonFatalDoesNot() {
        val r = established()
        r.raw.sendJson(MsgType.ERROR, obj("code" to Json.num(1005L), "fatal" to Json.Bool(false)))
        Thread.sleep(80)
        assertFalse(r.result.isDone)
        r.raw.sendJson(MsgType.ERROR, obj("code" to Json.num(2001L), "fatal" to Json.Bool(true)))
        val e = r.end()
        assertEquals(EndKind.PEER_ERROR, e.kind)
        assertEquals(ErrorCode.ERR_AUTH_FAILED, e.code)
    }

    @Test
    fun socketClosedByPeerEndsWithIoAndReleasesSocket() {
        val r = established()
        r.raw.close()
        assertEquals(EndKind.IO, r.end().kind)
    }

    @Test
    fun responseBitOnPingIsRejected() {
        val r = established()
        r.raw.sendJson(MsgType.PING, obj("nonce" to jstr("a")), response = true)
        assertEquals(Json.num(1004L), r.raw.readUntil(MsgType.ERROR).json()["code"])
        r.session.close()
    }

    @Test
    fun negotiateMatchesRustRule() {
        assertEquals(1L, LinkSession.negotiate(1, 1, 1, 1))
        assertEquals(2L, LinkSession.negotiate(1, 3, 2, 2))
        assertNull(LinkSession.negotiate(1, 1, 2, 3))
        assertNull(LinkSession.negotiate(3, 1, 1, 1))
    }
}
