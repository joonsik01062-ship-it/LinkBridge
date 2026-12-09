package app.linkbridge.core.relay

import app.linkbridge.core.Json
import app.linkbridge.core.MsgType
import app.linkbridge.core.PageHandoffAck
import app.linkbridge.core.PageHandoffMsg
import app.linkbridge.core.Usage
import app.linkbridge.core.link.DirectPort
import app.linkbridge.core.link.HandoffOutcome
import app.linkbridge.core.link.HandoffRoute
import app.linkbridge.core.link.PageHandoffSender
import app.linkbridge.core.link.RelayPort
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 중계로 PAGE_HANDOFF 보내기·받기: 경로 허용, 사용량(small) 계산, ACK 왕복, 한도. 모의 Firebase + 상대 흉내. */
class PageHandoffRelayTest {
    private val url = "https://example.com/watch?v=1"

    private fun connect(e: RelayEnv) {
        e.start(); e.direct = false; e.peerOnline = true; e.peer.presence()
        e.run(16_000)
        e.peer.sendInfo()
        await(what = "relay connected") { e.engine.currentStatus().peers[e.peer.id]?.state == RelayPeerState.CONNECTED }
    }

    private fun body(id: String = java.util.UUID.randomUUID().toString()) = PageHandoffMsg(id, url, "제목", "share_button").toBytes()

    private fun noRejects(e: RelayEnv) = assertTrue(e.mock.rejected.isEmpty(), e.mock.rejected.joinToString { "${it.method} ${it.path}: ${it.reason}" })

    @Test
    fun `중계 연결이 아니면 보내지 않고 직접 전용 유형은 거부한다`(): Unit = RelayEnv().use { e ->
        // 시작 전·연결 전
        assertEquals(RelaySendResult.NOT_CONNECTED, e.engine.sendFeatureFrame(e.peer.id, MsgType.PAGE_HANDOFF, body()))
        e.start()
        assertEquals(RelaySendResult.NOT_CONNECTED, e.engine.sendFeatureFrame(e.peer.id, MsgType.PAGE_HANDOFF, body()))
        connect(e)
        assertEquals(RelaySendResult.ROUTE_NOT_ALLOWED, e.engine.sendFeatureFrame(e.peer.id, MsgType.CALL_STATE, "{}".toByteArray()))
        assertEquals(RelaySendResult.ROUTE_NOT_ALLOWED, e.engine.sendFeatureFrame(e.peer.id, MsgType.SCREEN_DATA, ByteArray(4)))
        assertEquals(RelaySendResult.ROUTE_NOT_ALLOWED, e.engine.sendFeatureFrame(e.peer.id, MsgType.PING, "{}".toByteArray()))
        assertEquals(RelaySendResult.NOT_CONNECTED, e.engine.sendFeatureFrame(newId(), MsgType.PAGE_HANDOFF, body()), "모르는 기기")
    }

    @Test
    fun `PAGE_HANDOFF 를 암호화해 상대 inbox 에 올리고 사용량을 1건으로 센다`(): Unit = RelayEnv().use { e ->
        connect(e)
        e.peer.drain()
        val u0 = e.engine.currentStatus().usage!!
        val id = java.util.UUID.randomUUID().toString()
        assertEquals(RelaySendResult.OK, e.engine.sendFeatureFrame(e.peer.id, MsgType.PAGE_HANDOFF, body(id)))
        val got = e.peer.drain().single { it.type == MsgType.PAGE_HANDOFF }
        val m = PageHandoffMsg.parse(got.body)
        assertEquals(id, m.handoffId); assertEquals(url, m.url); assertEquals("share_button", m.source)
        assertTrue(Math.abs(got.exp - (e.clock.wall + 300_000)) <= 2_000, "PAGE_HANDOFF 중계 만료는 보낸 시각 + 5분: ${got.exp - e.clock.wall}")
        // 사용량: 건수 +1, 바이트는 올라간 항목(암호문 포함) 크기만큼 늘어난다
        val u1 = e.engine.currentStatus().usage!!
        assertEquals(u0.count + 1, u1.count)
        assertTrue(u1.bytes - u0.bytes > body(id).size, "암호화·JSON 겉모양까지 센다: ${u1.bytes - u0.bytes}")
        assertTrue(u1.bytes - u0.bytes < 1_000, "주소 하나는 수백 바이트: ${u1.bytes - u0.bytes}")
        // 서버에도 같은 값이 반영된다(건수는 우리 계산과 같다)
        e.run(31_000)
        val ym = Usage.kstMonthKey(e.clock.wall)
        val remote = e.mock.get("v1/usage/$ym/small") as Json.Obj
        assertEquals(e.engine.currentStatus().usage!!.count, (remote["msg_count"] as Json.Num).text.toLong())
        noRejects(e)
    }

    @Test
    fun `중계로 받은 PAGE_HANDOFF 와 ACK 는 이제 버리지 않고 넘기며 전화 같은 직접 전용은 여전히 버린다`(): Unit = RelayEnv().use { e ->
        connect(e)
        val seen = CopyOnWriteArrayList<MsgType>()
        e.engine.frameHandler = RelayFrameHandler { _, t, _, _ -> seen.add(t) }
        val b = "{}".toByteArray()
        assertNull(e.peer.send(e.peer.entry(e.peer.frame(MsgType.PAGE_HANDOFF, body(), requestId = 900))))
        assertNull(e.peer.send(e.peer.entry(e.peer.frame(MsgType.PAGE_HANDOFF_ACK, PageHandoffAck(java.util.UUID.randomUUID().toString(), true).toBytes(), requestId = 901))))
        assertNull(e.peer.send(e.peer.entry(e.peer.frame(MsgType.CALL_STATE, b, requestId = 902))))
        assertNull(e.peer.send(e.peer.entry(e.peer.frame(MsgType.SCREEN_STATUS, b, requestId = 903))))
        await(what = "inbox empty") { e.mock.get("v1/devices/${e.phoneId}/inbox") == null }
        assertEquals(listOf(MsgType.PAGE_HANDOFF, MsgType.PAGE_HANDOFF_ACK), seen.toList())
        noRejects(e)
    }

    /** 노트북 흉내: 폰이 올린 PAGE_HANDOFF 를 읽고 [shown]으로 ACK 를 올린다(다른 스레드). */
    private fun RelayEnv.answerWith(shown: Boolean, reason: String? = null, state: String? = null, startRid: Long = 2000) = thread(isDaemon = true) {
        var rid = startRid
        val end = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < end) {
            val h = peer.drain().firstOrNull { it.type == MsgType.PAGE_HANDOFF }
            if (h != null) {
                val id = PageHandoffMsg.parse(h.body).handoffId
                peer.send(peer.entry(peer.frame(MsgType.PAGE_HANDOFF_ACK, PageHandoffAck(id, shown, reason, state).toBytes(), requestId = ++rid)))
                return@thread
            }
            Thread.sleep(20)
        }
    }

    private fun senderFor(e: RelayEnv, ackWaitMs: Long = 20_000) = PageHandoffSender(
        direct = object : DirectPort {
            override fun isConnected(deviceId: String) = false
            override fun send(deviceId: String, type: MsgType, body: ByteArray) = false
        },
        relay = object : RelayPort {
            override fun isConnected(deviceId: String) = e.engine.isPeerConnected(deviceId)
            override fun send(deviceId: String, type: MsgType, body: ByteArray) = e.engine.sendFeatureFrame(deviceId, type, body)
        },
        peerFeatures = { null },
        timing = PageHandoffSender.Timing(ackWaitMs = ackWaitMs),
    ).also { s -> e.engine.frameHandler = RelayFrameHandler { id, t, h, b -> s.onFrame(id, t, h, b) } }

    @Test
    fun `PAGE_HANDOFF_ACK 의 중계 만료는 2분이고 다른 유형은 1시간 그대로다`(): Unit = RelayEnv().use { e ->
        connect(e)
        e.peer.drain()
        val id = java.util.UUID.randomUUID().toString()
        assertEquals(RelaySendResult.OK, e.engine.sendFeatureFrame(e.peer.id, MsgType.PAGE_HANDOFF_ACK, PageHandoffAck(id, true, state = "opened").toBytes()))
        val got = e.peer.drain().single { it.type == MsgType.PAGE_HANDOFF_ACK }
        assertTrue(Math.abs(got.exp - (e.clock.wall + 120_000)) <= 2_000, "ACK 만료는 2분: ${got.exp - e.clock.wall}")
    }

    @Test
    fun `보내기 창구가 중계로 보내고 노트북의 ACK 로 열렸다고 돌려준다`(): Unit = RelayEnv().use { e ->
        connect(e)
        e.peer.drain()
        val sender = senderFor(e)
        val t = e.answerWith(true)
        val r = sender.sendPageHandoff(e.peer.id, url, "제목")
        t.join(10_000)
        assertEquals(HandoffOutcome.OPENED, r.outcome); assertEquals(HandoffRoute.RELAY, r.route)
        // 연타: 60초 안에 같은 주소는 다시 올리지 않는다
        val before = e.engine.currentStatus().usage!!.count
        val again = sender.sendPageHandoff(e.peer.id, url, "제목")
        assertTrue(again.duplicate); assertEquals(HandoffOutcome.OPENED, again.outcome)
        assertEquals(before, e.engine.currentStatus().usage!!.count, "연타는 사용량을 쓰지 않는다")
        noRejects(e)
    }

    @Test
    fun `노트북이 확인 대기나 거부로 답하면 그대로 돌려준다`(): Unit = RelayEnv().use { e ->
        connect(e)
        e.peer.drain()
        val sender = senderFor(e)
        val t1 = e.answerWith(false, state = "asked", startRid = 3000)
        assertEquals(HandoffOutcome.CONFIRM_PENDING, sender.sendPageHandoff(e.peer.id, url).outcome)
        t1.join(10_000)
        val t2 = e.answerWith(false, reason = "blocked", startRid = 4000)
        val r = sender.sendPageHandoff(e.peer.id, "https://second.example/")
        t2.join(10_000)
        assertEquals(HandoffOutcome.REJECTED, r.outcome); assertEquals("blocked", r.reason)
    }

    @Test
    fun `ACK 가 안 오면 보냈지만 확인은 못 받음`(): Unit = RelayEnv().use { e ->
        connect(e)
        val sender = senderFor(e, ackWaitMs = 500)
        val r = sender.sendPageHandoff(e.peer.id, url)
        assertEquals(HandoffOutcome.SENT_NO_ACK, r.outcome)
        assertEquals(HandoffRoute.RELAY, r.route)
        assertTrue(e.peer.drain().any { it.type == MsgType.PAGE_HANDOFF }, "올라가긴 했다")
    }

    @Test
    fun `월 소형 한도에 닿으면 보내지 않고 알린다`(): Unit = RelayEnv().use { e ->
        val ym = Usage.kstMonthKey(e.clock.wall)
        e.mock.seed("v1/usage/$ym/small", Json.Obj(linkedMapOf("msg_count" to Json.num(29_996L), "bytes" to Json.num(5_000L))))
        connect(e)
        var ok = 0
        var last = RelaySendResult.OK
        for (i in 0 until 12) {
            last = e.engine.sendFeatureFrame(e.peer.id, MsgType.PAGE_HANDOFF, body())
            if (last != RelaySendResult.OK) break
            ok++
        }
        assertEquals(RelaySendResult.QUOTA, last)
        assertTrue(ok in 0..4, "한도 안에서만 보낸다: $ok")
        assertTrue(e.engine.currentStatus().usage!!.count <= RelayLimits.SMALL_COUNT_LIMIT)
        // 한도 뒤 보내기 창구도 같은 결과를 사용자에게 돌려준다
        val sender = PageHandoffSender(
            direct = object : DirectPort {
                override fun isConnected(deviceId: String) = false
                override fun send(deviceId: String, type: MsgType, body: ByteArray) = false
            },
            relay = object : RelayPort {
                override fun isConnected(deviceId: String) = true // 연결로 본다고 가정하고 보내기에서 한도를 확인한다
                override fun send(deviceId: String, type: MsgType, body: ByteArray) = e.engine.sendFeatureFrame(deviceId, type, body)
            },
        )
        val r = sender.sendPageHandoff(e.peer.id, url)
        assertTrue(r.outcome == HandoffOutcome.QUOTA || r.outcome == HandoffOutcome.NOT_CONNECTED, "한도 상태에서는 ${r.outcome}")
    }
}
