package app.linkbridge.core.link

import app.linkbridge.core.Header
import app.linkbridge.core.Json
import app.linkbridge.core.MsgType
import app.linkbridge.core.PageHandoff
import app.linkbridge.core.PageHandoffAck
import app.linkbridge.core.PageHandoffMsg
import app.linkbridge.core.relay.RelaySendResult
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 보내기 창구 시험: 경로 선택, ACK 처리, 시간 초과, 중복 연타. 실제 소켓·시간 없이 가짜 길과 가짜 시계를 쓴다. */
class PageHandoffSenderTest {
    private val dev = "11111111-2222-4333-8444-555555555555"
    private val url = "https://example.com/page?x=1"

    private class Sent(val route: HandoffRoute, val type: MsgType, val body: ByteArray) {
        val msg: PageHandoffMsg get() = PageHandoffMsg.parse(body)
    }

    /** 가짜 길. 보낼 때마다 [onSend]가 불려 ACK를 흉내 낼 수 있다. */
    private inner class Env(
        var directUp: Boolean = false,
        var relayUp: Boolean = false,
        var features: List<String>? = null,
        var enabled: Boolean = true,
        ackWaitMs: Long = 20_000,
        maxPending: Int = 20,
    ) {
        val clock = FakeClock()
        val sent = CopyOnWriteArrayList<Sent>()
        val results = CopyOnWriteArrayList<Pair<String, HandoffResult>>()
        val globalUpdates = CopyOnWriteArrayList<Pair<String, HandoffResult>>()
        /** 기록하는 곳에 알린 순서("result:..."·"update:..."). */
        val events = CopyOnWriteArrayList<String>()
        var directOk = true
        var relayResult = RelaySendResult.OK
        @Volatile var onSend: (Sent) -> Unit = {}
        var ids = AtomicInteger()
        lateinit var sender: PageHandoffSender

        init {
            sender = PageHandoffSender(
                direct = object : DirectPort {
                    override fun isConnected(deviceId: String) = directUp
                    override fun send(deviceId: String, type: MsgType, body: ByteArray): Boolean {
                        if (!directOk) return false
                        Sent(HandoffRoute.DIRECT, type, body).also { sent.add(it); onSend(it) }
                        return true
                    }
                },
                relay = object : RelayPort {
                    override fun isConnected(deviceId: String) = relayUp
                    override fun send(deviceId: String, type: MsgType, body: ByteArray): RelaySendResult {
                        if (relayResult == RelaySendResult.OK) Sent(HandoffRoute.RELAY, type, body).also { sent.add(it); onSend(it) }
                        return relayResult
                    }
                },
                peerFeatures = { features },
                enabled = { enabled },
                clock = clock,
                timing = PageHandoffSender.Timing(ackWaitMs = ackWaitMs, dedupeMs = 60_000, maxPending = maxPending),
                newId = { java.util.UUID.randomUUID().toString() },
                onResult = { host, r -> results.add(host to r); events.add("result:${r.outcome}") },
                onUpdate = { host, r -> globalUpdates.add(host to r); events.add("update:${r.outcome}") },
            )
        }

        /** 보낸 프레임에 [shown]으로 ACK를 돌려준다(상대 앱 흉내). */
        fun ackWith(shown: Boolean, reason: String? = null, state: String? = null) {
            onSend = { s ->
                val ack = PageHandoffAck(s.msg.handoffId, shown, reason, state)
                sender.onFrame(dev, MsgType.PAGE_HANDOFF_ACK, Header(0, MsgType.PAGE_HANDOFF_ACK.value, ByteArray(16), 1, 0), ack.toBytes())
            }
        }
    }

    @Test
    fun `직접 연결이 있으면 직접으로 보내고 ACK shown 이면 열렸다`() {
        val e = Env(directUp = true, relayUp = true).also { it.ackWith(true) }
        val r = e.sender.sendPageHandoff(dev, url, "제목")
        assertEquals(HandoffOutcome.OPENED, r.outcome)
        assertEquals(HandoffRoute.DIRECT, r.route)
        assertEquals(1, e.sent.size, "중계에는 보내지 않는다")
        val s = e.sent[0]
        assertEquals(HandoffRoute.DIRECT, s.route); assertEquals(MsgType.PAGE_HANDOFF, s.type)
        assertEquals(url, s.msg.url); assertEquals("제목", s.msg.title); assertEquals("share_button", s.msg.source)
        assertEquals(r.handoffId, s.msg.handoffId)
    }

    @Test
    fun `직접이 없고 중계가 연결돼 있으면 중계로 보낸다`() {
        val e = Env(directUp = false, relayUp = true).also { it.ackWith(true) }
        val r = e.sender.sendPageHandoff(dev, url)
        assertEquals(HandoffOutcome.OPENED, r.outcome)
        assertEquals(HandoffRoute.RELAY, r.route)
        assertEquals(listOf(HandoffRoute.RELAY), e.sent.map { it.route })
    }

    @Test
    fun `직접 쓰기가 실패하면 중계가 연결돼 있을 때 중계로 한 번 더 보낸다`() {
        val e = Env(directUp = true, relayUp = true).also { it.ackWith(true); it.directOk = false }
        val r = e.sender.sendPageHandoff(dev, url)
        assertEquals(HandoffOutcome.OPENED, r.outcome)
        assertEquals(HandoffRoute.RELAY, r.route)
        // 중계도 없으면 보내기 실패
        val e2 = Env(directUp = true, relayUp = false).also { it.directOk = false }
        assertEquals(HandoffOutcome.SEND_FAILED, e2.sender.sendPageHandoff(dev, url).outcome)
    }

    @Test
    fun `연결이 하나도 없으면 기다리지 않고 알린다`() {
        val e = Env()
        val t0 = System.nanoTime()
        val r = e.sender.sendPageHandoff(dev, url)
        assertEquals(HandoffOutcome.NOT_CONNECTED, r.outcome)
        assertTrue(e.sent.isEmpty())
        assertNull(r.handoffId)
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 2_000, "기다리지 않는다")
    }

    @Test
    fun `주소 규칙을 어기면 보내지 않는다`() {
        val e = Env(directUp = true)
        for ((bad, p) in listOf(
            "ftp://x.com/" to PageHandoff.UrlProblem.BAD_SCHEME,
            "https://a:b@x.com/" to PageHandoff.UrlProblem.USER_INFO,
            "https://x.com/a b" to PageHandoff.UrlProblem.WHITESPACE,
            "" to PageHandoff.UrlProblem.EMPTY,
        )) {
            val r = e.sender.sendPageHandoff(dev, bad)
            assertEquals(HandoffOutcome.INVALID_URL, r.outcome); assertEquals(p, r.urlProblem)
        }
        assertTrue(e.sent.isEmpty())
    }

    @Test
    fun `설정에서 껐으면 보내지 않는다`() {
        val e = Env(directUp = true, enabled = false)
        assertEquals(HandoffOutcome.DISABLED, e.sender.sendPageHandoff(dev, url).outcome)
        assertTrue(e.sent.isEmpty())
    }

    @Test
    fun `상대가 page_handoff 기능을 알리지 않았으면 보내지 않는다`() {
        val e = Env(directUp = true, features = listOf("file"))
        assertEquals(HandoffOutcome.UNSUPPORTED_BY_PEER, e.sender.sendPageHandoff(dev, url).outcome)
        assertTrue(e.sent.isEmpty())
        e.features = listOf("file", "page_handoff"); e.ackWith(true)
        assertEquals(HandoffOutcome.OPENED, e.sender.sendPageHandoff(dev, url).outcome)
        // 기능 목록이 비어 있는 앱(기능을 아직 알리지 않는 노트북 앱)은 막지 않는다
        val e3 = Env(directUp = true, features = emptyList()).also { it.ackWith(true) }
        assertEquals(HandoffOutcome.OPENED, e3.sender.sendPageHandoff(dev, url).outcome)
        // 기능 목록을 아직 모르면(null) 막지 않는다
        val e2 = Env(directUp = true, features = null).also { it.ackWith(true) }
        assertEquals(HandoffOutcome.OPENED, e2.sender.sendPageHandoff(dev, url).outcome)
    }

    @Test
    fun `현재 노트북의 ACK 는 shown 만 있어 shown true 가 열었어요 shown false 가 열지 못했어요`() {
        val e = Env(directUp = true).also { it.ackWith(true) }
        assertEquals(HandoffOutcome.OPENED, e.sender.sendPageHandoff(dev, url).outcome)
        val f = Env(directUp = true).also { it.ackWith(false) }
        val r = f.sender.sendPageHandoff(dev, url)
        assertEquals(HandoffOutcome.REJECTED, r.outcome); assertNull(r.reason)
        // shown:true 라도 state 가 확인 대기를 알리면(규격이 정하면 쓸 선택 필드) 확인 대기
        val g = Env(directUp = true).also { it.ackWith(true, state = "asked") }
        assertEquals(HandoffOutcome.CONFIRM_PENDING, g.sender.sendPageHandoff(dev, url).outcome)
    }

    @Test
    fun `ACK shown false 는 사유와 함께 열지 못했다`() {
        val e = Env(directUp = true).also { it.ackWith(false, reason = "blocked") }
        val r = e.sender.sendPageHandoff(dev, url)
        assertEquals(HandoffOutcome.REJECTED, r.outcome); assertEquals("blocked", r.reason)
    }

    private fun Env.ack(id: String, shown: Boolean, state: String?, reason: String? = null, from: String = dev) =
        sender.onFrame(from, MsgType.PAGE_HANDOFF_ACK, Header(0, MsgType.PAGE_HANDOFF_ACK.value, ByteArray(16), 1, 0), PageHandoffAck(id, shown, reason, state).toBytes())

    @Test
    fun `state 별 해석 opened duplicate asked dismissed rejected disabled 와 모르는 state 는 shown 으로`() {
        val table = listOf(
            Triple(true, "opened", HandoffOutcome.OPENED), Triple(true, "duplicate", HandoffOutcome.OPENED),
            Triple(false, "asked", HandoffOutcome.CONFIRM_PENDING), Triple(false, "dismissed", HandoffOutcome.DISMISSED),
            Triple(false, "rejected", HandoffOutcome.REJECTED), Triple(false, "disabled", HandoffOutcome.REJECTED),
            Triple(true, "future_state", HandoffOutcome.OPENED), Triple(false, "future_state", HandoffOutcome.REJECTED),
        )
        for ((shown, state, want) in table) {
            val e = Env(directUp = true).also { it.ackWith(shown, state = state) }
            assertEquals(want, e.sender.sendPageHandoff(dev, url).outcome, "shown=$shown state=$state")
        }
        // 옛 이름(reason 에 pending)은 이제 확인 대기가 아니라 shown 만 본다
        val old = Env(directUp = true).also { it.ackWith(false, reason = "pending_confirm") }
        assertEquals(HandoffOutcome.REJECTED, old.sender.sendPageHandoff(dev, url).outcome)
    }

    private fun askedThen(e: Env, updates: CopyOnWriteArrayList<HandoffResult>): HandoffResult {
        e.ackWith(false, state = "asked")
        return e.sender.sendPageHandoff(dev, url, onUpdate = { updates.add(it) })
    }

    @Test
    fun `asked 뒤 같은 handoff_id 의 두 번째 ACK 가 열었어요 또는 열지 않았어요로 갱신한다`() {
        for ((shown, state, want) in listOf(
            Triple(true, "opened", HandoffOutcome.OPENED), Triple(false, "dismissed", HandoffOutcome.DISMISSED), Triple(false, "rejected", HandoffOutcome.REJECTED),
        )) {
            val e = Env(directUp = true)
            val updates = CopyOnWriteArrayList<HandoffResult>()
            val history = CopyOnWriteArrayList<HandoffResult>()
            val first = askedThen(e, updates)
            assertEquals(HandoffOutcome.CONFIRM_PENDING, first.outcome)
            assertTrue(updates.isEmpty())
            // 사용자가 고르는 데 걸린 시간(가짜 시계를 같이 민다)
            e.clock.advance(20_000)
            e.ack(first.handoffId!!, shown, state)
            assertEquals(listOf(want), updates.map { it.outcome }, state)
            assertEquals(first.handoffId, updates[0].handoffId)
            assertEquals(first.route, updates[0].route)
            // 세 번째 ACK 는 무시(한 번만 갱신)
            e.ack(first.handoffId!!, !shown, state)
            assertEquals(1, updates.size)
            history.addAll(updates)
        }
    }

    @Test
    fun `두 번째 ACK 도 asked 면 계속 기다리고 60초가 지나면 무시한다`() {
        val e = Env(directUp = true)
        val updates = CopyOnWriteArrayList<HandoffResult>()
        val first = askedThen(e, updates)
        e.ack(first.handoffId!!, false, "asked")
        assertTrue(updates.isEmpty())
        e.clock.advance(60_001)
        e.ack(first.handoffId!!, true, "opened")
        assertTrue(updates.isEmpty(), "기한(asked 뒤 60초)이 지난 ACK 는 무시")
    }

    @Test
    fun `두 번째 ACK 는 다른 기기가 보낸 것이면 무시하고 맞는 기기의 것이면 전역 onUpdate 도 부른다`() {
        val e = Env(directUp = true)
        val updates = CopyOnWriteArrayList<HandoffResult>()
        val first = askedThen(e, updates)
        e.ack(first.handoffId!!, true, "opened", from = "99999999-2222-4333-8444-555555555555")
        assertTrue(updates.isEmpty() && e.globalUpdates.isEmpty())
        e.ack(first.handoffId!!, true, "opened")
        assertEquals(1, updates.size)
        assertEquals(listOf("example.com" to HandoffOutcome.OPENED), e.globalUpdates.map { it.first to it.second.outcome })
    }

    @Test
    fun `ACK 가 시간 안에 안 오면 보냈지만 확인은 못 받음`() {
        val e = Env(directUp = true, ackWaitMs = 300)
        val r = e.sender.sendPageHandoff(dev, url)
        assertEquals(HandoffOutcome.SENT_NO_ACK, r.outcome)
        assertEquals(1, e.sent.size)
        assertNotNull(r.handoffId)
    }

    private fun noAck(e: Env, updates: CopyOnWriteArrayList<HandoffResult>, u: String = url): HandoffResult =
        e.sender.sendPageHandoff(dev, u, onUpdate = { updates.add(it) }).also { assertEquals(HandoffOutcome.SENT_NO_ACK, it.outcome) }

    @Test
    fun `15초 뒤 SENT_NO_ACK 를 돌려준 뒤 늦은 ACK 가 오면 기록과 카드를 최종 결과로 고친다`() {
        for ((shown, state, want) in listOf(
            Triple(true, "opened", HandoffOutcome.OPENED), Triple(false, "dismissed", HandoffOutcome.DISMISSED), Triple(false, "rejected", HandoffOutcome.REJECTED),
        )) {
            val e = Env(directUp = true, ackWaitMs = 200)
            val updates = CopyOnWriteArrayList<HandoffResult>()
            val first = noAck(e, updates)
            assertEquals(listOf("result:SENT_NO_ACK"), e.events)
            e.clock.advance(120_000) // 노트북이 늦게 켜졌다
            e.ack(first.handoffId!!, shown, state)
            assertEquals(listOf(want), updates.map { it.outcome }, state)
            assertEquals(listOf("result:SENT_NO_ACK", "update:$want"), e.events)
            assertEquals("example.com", e.globalUpdates[0].first)
            assertEquals(0, e.sender.pendingCount())
            e.ack(first.handoffId!!, !shown, state) // 두 번째는 무시
            assertEquals(1, updates.size)
        }
    }

    @Test
    fun `늦은 ACK 는 보낸 지 5분까지만 받고 그 뒤는 무시한다`() {
        val e = Env(directUp = true, ackWaitMs = 100)
        val updates = CopyOnWriteArrayList<HandoffResult>()
        val ok = noAck(e, updates)
        e.clock.advance(299_000)
        e.ack(ok.handoffId!!, true, "opened")
        assertEquals(1, updates.size, "4분 59초는 받는다")

        val e2 = Env(directUp = true, ackWaitMs = 100)
        val u2 = CopyOnWriteArrayList<HandoffResult>()
        val late = noAck(e2, u2)
        e2.clock.advance(300_001)
        e2.ack(late.handoffId!!, true, "opened")
        assertTrue(u2.isEmpty() && e2.globalUpdates.isEmpty(), "5분이 지난 ACK 는 무시")
        assertEquals(0, e2.sender.pendingCount(), "기한이 지난 대기자는 치운다")
    }

    @Test
    fun `늦은 ACK 가 asked 면 확인 대기로 바꾸고 그 뒤 두 번째 ACK 로 최종 결과가 된다`() {
        val e = Env(directUp = true, ackWaitMs = 100)
        val updates = CopyOnWriteArrayList<HandoffResult>()
        val first = noAck(e, updates)
        e.clock.advance(30_000)
        e.ack(first.handoffId!!, false, "asked")
        e.clock.advance(20_000)
        e.ack(first.handoffId!!, true, "opened")
        assertEquals(listOf(HandoffOutcome.CONFIRM_PENDING, HandoffOutcome.OPENED), updates.map { it.outcome })
        assertEquals(listOf("result:SENT_NO_ACK", "update:CONFIRM_PENDING", "update:OPENED"), e.events)
    }

    @Test
    fun `기다리는 대기자는 최대 20개이고 넘으면 가장 오래된 것부터 버린다`() {
        val e = Env(directUp = true, ackWaitMs = 30, maxPending = 20)
        val updates = CopyOnWriteArrayList<HandoffResult>()
        val ids = (1..25).map { i ->
            e.clock.advance(1_000)
            noAck(e, updates, "https://example.com/p$i").handoffId!!
        }
        assertEquals(20, e.sender.pendingCount())
        e.ack(ids[0], true, "opened") // 가장 오래된 것은 버려졌다
        assertTrue(updates.isEmpty())
        e.ack(ids[24], true, "opened") // 가장 새 것은 남아 있다
        assertEquals(1, updates.size)
        assertEquals(19, e.sender.pendingCount())
    }

    @Test
    fun `asked 직후 수 ms 안에 두 번째 ACK 가 와도 기록은 확인 대기가 아니라 최종 결과로 끝난다`() {
        val e = Env(directUp = true)
        val updates = CopyOnWriteArrayList<HandoffResult>()
        // 보내는 순간 asked 와 opened 가 연달아 도착한다(첫 결과를 돌려주는 스레드가 깨기 전에 갱신이 먼저 처리되는 경우)
        e.onSend = { s ->
            val h = Header(0, MsgType.PAGE_HANDOFF_ACK.value, ByteArray(16), 1, 0)
            e.sender.onFrame(dev, MsgType.PAGE_HANDOFF_ACK, h, PageHandoffAck(s.msg.handoffId, false, state = "asked").toBytes())
            e.sender.onFrame(dev, MsgType.PAGE_HANDOFF_ACK, h, PageHandoffAck(s.msg.handoffId, true, state = "opened").toBytes())
        }
        val first = e.sender.sendPageHandoff(dev, url, onUpdate = { updates.add(it) })
        assertEquals(HandoffOutcome.CONFIRM_PENDING, first.outcome)
        assertEquals(listOf("result:CONFIRM_PENDING", "update:OPENED"), e.events, "첫 결과가 먼저, 갱신이 나중")
        assertEquals(listOf(HandoffOutcome.OPENED), updates.map { it.outcome })
    }

    @Test
    fun `갱신은 첫 결과 기록 뒤에만 알린다(여러 번 되풀이해도)`() {
        repeat(30) {
            val e = Env(directUp = true)
            e.onSend = { s ->
                val h = Header(0, MsgType.PAGE_HANDOFF_ACK.value, ByteArray(16), 1, 0)
                kotlin.concurrent.thread {
                    e.sender.onFrame(dev, MsgType.PAGE_HANDOFF_ACK, h, PageHandoffAck(s.msg.handoffId, false, state = "asked").toBytes())
                    e.sender.onFrame(dev, MsgType.PAGE_HANDOFF_ACK, h, PageHandoffAck(s.msg.handoffId, true, state = "opened").toBytes())
                }
            }
            e.sender.sendPageHandoff(dev, url)
            val deadline = System.nanoTime() + 5_000_000_000
            while (e.events.size < 2 && System.nanoTime() < deadline) Thread.sleep(2)
            assertEquals(listOf("result:CONFIRM_PENDING", "update:OPENED"), e.events.toList())
        }
    }

    @Test
    fun `다른 기기가 보낸 ACK 와 모르는 handoff_id ACK 는 무시한다`() {
        val e = Env(directUp = true, ackWaitMs = 600)
        e.onSend = { s ->
            val h = Header(0, MsgType.PAGE_HANDOFF_ACK.value, ByteArray(16), 1, 0)
            // 다른 기기 / 모르는 id / 깨진 본문: 모두 무시돼야 한다
            e.sender.onFrame("99999999-2222-4333-8444-555555555555", MsgType.PAGE_HANDOFF_ACK, h, PageHandoffAck(s.msg.handoffId, true).toBytes())
            e.sender.onFrame(dev, MsgType.PAGE_HANDOFF_ACK, h, PageHandoffAck(java.util.UUID.randomUUID().toString(), true).toBytes())
            e.sender.onFrame(dev, MsgType.PAGE_HANDOFF_ACK, h, "{}".toByteArray())
            e.sender.onFrame(dev, MsgType.PAGE_HANDOFF, h, PageHandoffAck(s.msg.handoffId, true).toBytes())
        }
        assertEquals(HandoffOutcome.SENT_NO_ACK, e.sender.sendPageHandoff(dev, url).outcome)
    }

    @Test
    fun `중계 한도 도달과 중계 오류는 구분해서 알린다`() {
        val e = Env(relayUp = true)
        e.relayResult = RelaySendResult.QUOTA
        assertEquals(HandoffOutcome.QUOTA, e.sender.sendPageHandoff(dev, url).outcome)
        e.relayResult = RelaySendResult.NETWORK
        assertEquals(HandoffOutcome.SEND_FAILED, e.sender.sendPageHandoff(dev, url).outcome)
        e.relayResult = RelaySendResult.NOT_CONNECTED
        assertEquals(HandoffOutcome.NOT_CONNECTED, e.sender.sendPageHandoff(dev, url).outcome)
        assertTrue(e.sent.isEmpty())
    }

    @Test
    fun `끝난 같은 주소는 5초 안 연타만 막고 그 뒤엔 새 UUID 로 다시 보낸다`() {
        val e = Env(directUp = true).also { it.ackWith(true) }
        val first = e.sender.sendPageHandoff(dev, url)
        assertEquals(HandoffOutcome.OPENED, first.outcome)
        // 연타: 새로 보내지 않고 앞선 결과를 돌려준다
        repeat(4) {
            e.clock.advance(1_000)
            val again = e.sender.sendPageHandoff(dev, url)
            assertEquals(HandoffOutcome.OPENED, again.outcome); assertTrue(again.duplicate)
            assertEquals(first.handoffId, again.handoffId)
        }
        assertEquals(1, e.sent.size)
        // 다른 주소는 바로 보낸다
        e.sender.sendPageHandoff(dev, "https://other.example/")
        assertEquals(2, e.sent.size)
        // 끝난 요청은 5초가 지나면(연타가 아니면) 새 handoff_id 로 다시 보낸다
        e.clock.advance(1_000)
        val later = e.sender.sendPageHandoff(dev, url)
        assertTrue(!later.duplicate)
        assertEquals(3, e.sent.size)
        assertNotEquals(first.handoffId, later.handoffId)
        assertEquals(3, e.sent.map { it.msg.handoffId }.toSet().size, "handoff_id 는 매번 다르다")
        // 기록(onResult)은 실제 보낸 건 3번과 막힌 것 없이: 연타 요청은 기록하지 않는다
        assertEquals(3, e.results.size)
    }

    @Test
    fun `보내지 못한 요청은 연타 방지에 기록하지 않아 곧바로 다시 보낼 수 있다`() {
        val e = Env()
        assertEquals(HandoffOutcome.NOT_CONNECTED, e.sender.sendPageHandoff(dev, url).outcome)
        e.directUp = true; e.ackWith(true)
        val r = e.sender.sendPageHandoff(dev, url)
        assertEquals(HandoffOutcome.OPENED, r.outcome); assertTrue(!r.duplicate)
        // 보내기 실패도 마찬가지
        val e2 = Env(directUp = true).also { it.directOk = false }
        assertEquals(HandoffOutcome.SEND_FAILED, e2.sender.sendPageHandoff(dev, url).outcome)
        e2.directOk = true; e2.ackWith(true)
        assertEquals(HandoffOutcome.OPENED, e2.sender.sendPageHandoff(dev, url).outcome)
    }

    @Test
    fun `ACK 를 기다리는 동안의 동시 연타는 한 번만 보내고 같은 결과를 받는다`() {
        val e = Env(directUp = true, ackWaitMs = 20_000)
        val ex = Executors.newFixedThreadPool(4)
        try {
            val futures = (0 until 4).map { ex.submit<HandoffResult> { e.sender.sendPageHandoff(dev, url) } }
            // 첫 요청이 전송에 들어가 ACK 를 기다릴 때까지 기다린 뒤 ACK 를 준다
            waitUntil(what = "전송") { e.sent.size >= 1 }
            Thread.sleep(150) // 나머지 요청이 대기열에 들어갈 시간(어느 쪽이든 결과는 같다)
            val s = e.sent[0]
            e.sender.onFrame(dev, MsgType.PAGE_HANDOFF_ACK, Header(0, MsgType.PAGE_HANDOFF_ACK.value, ByteArray(16), 1, 0), PageHandoffAck(s.msg.handoffId, true).toBytes())
            val rs = futures.map { it.get(20, TimeUnit.SECONDS) }
            assertEquals(1, e.sent.size, "전송은 한 번")
            assertTrue(rs.all { it.outcome == HandoffOutcome.OPENED })
            assertEquals(3, rs.count { it.duplicate })
        } finally { ex.shutdownNow() }
    }

    @Test
    fun `source 는 규격 값만`() {
        val e = Env(directUp = true).also { it.ackWith(true) }
        assertTrue(runCatching { e.sender.sendPageHandoff(dev, url, source = "bogus") }.isFailure)
        assertEquals(HandoffOutcome.OPENED, e.sender.sendPageHandoff(dev, "https://q.example/", source = "quick_tile").outcome)
        assertEquals("quick_tile", e.sent.last().msg.source)
    }

    @Test
    fun `제목은 정리하고 없으면 생략하며 title 이 아닌 본문에 쿠키 같은 것은 실리지 않는다`() {
        val e = Env(directUp = true).also { it.ackWith(true) }
        e.sender.sendPageHandoff(dev, url, "  줄\n바꿈  ")
        val j = Json.parseObject(e.sent[0].body)
        assertEquals("줄 바꿈", (j["title"] as Json.Str).v)
        assertEquals(setOf("handoff_id", "url", "title", "source"), j.map.keys)
    }
}
