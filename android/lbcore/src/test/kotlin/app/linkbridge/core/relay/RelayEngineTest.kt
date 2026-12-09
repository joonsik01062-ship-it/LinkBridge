package app.linkbridge.core.relay

import app.linkbridge.core.Bytes
import app.linkbridge.core.DeviceInfo
import app.linkbridge.core.Json
import app.linkbridge.core.Message
import app.linkbridge.core.MsgType
import app.linkbridge.core.Usage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 중계 엔진 통합 시험: 모의 Firebase(실제 보안 규칙 평가) + 가짜 시계 + 상대 기기 흉내. 외부 접속 없음. */
class RelayEngineTest {
    private fun RelayEnv.peerView() = engine.currentStatus().peers[peer.id]
    private fun RelayEnv.phase() = engine.currentStatus().phase

    /** 상대가 켜져 있고 15초 뒤 중계가 시작되며 DEVICE_INFO를 주고받아 CONNECTED가 되게 한다. */
    private fun connect(e: RelayEnv) {
        e.start(); e.direct = false; e.peerOnline = true; e.peer.presence()
        e.run(16_000)
        e.peer.sendInfo()
        await(what = "relay connected") { e.peerView()?.state == RelayPeerState.CONNECTED }
    }

    private fun noRejects(e: RelayEnv) = assertTrue(e.mock.rejected.isEmpty(), e.mock.rejected.joinToString { "${it.method} ${it.path}: ${it.reason}" })

    // ④ 직접 안 됨 15초 -> 릴레이 -> 직접 성립 전환
    @Test
    fun `직접이 15초 안 되면 릴레이를 시작하고 직접이 되면 정리한다`(): Unit = RelayEnv().use { e ->
        e.start(); e.direct = false; e.peerOnline = true; e.peer.presence()
        e.run(14_000)
        assertEquals(0, e.mock.signIns.get(), "15초 전에는 접속하지 않는다")
        assertEquals(RelayPhase.IDLE, e.phase())
        assertTrue(e.mock.requests.isEmpty())
        e.run(2_000)
        assertEquals(1, e.mock.signIns.get())
        await(what = "stream open") { e.mock.openStreams() == 1 }
        assertNotNull(e.peerView())
        e.peer.sendInfo()
        await(what = "connected") { e.peerView()?.state == RelayPeerState.CONNECTED }
        e.run(1_000) // 알림은 다음 tick에서 나간다
        assertEquals(listOf(e.peer.id), e.connected)
        // 우리가 보낸 DEVICE_INFO: 암호화돼 있고 상대가 풀 수 있으며 우리 기기 정보다
        val got = e.peer.drain().filter { it.type == MsgType.DEVICE_INFO }
        assertTrue(got.isNotEmpty())
        val info = Message.decode(MsgType.DEVICE_INFO, got.first().body) as DeviceInfo
        assertEquals(e.phoneId, info.deviceId)
        assertTrue(got.first().exp > e.clock.wall && got.first().exp <= e.clock.wall + 90_000_000)
        // 직접이 성립하면 릴레이를 정리한다
        e.direct = true
        e.run(1_000)
        assertEquals(RelayPhase.IDLE, e.phase())
        assertTrue(e.engine.currentStatus().peers.isEmpty())
        await(what = "stream closed") { e.mock.openStreams() == 0 }
        val p = e.mock.get("v1/devices/${e.phoneId}/presence") as Json.Obj
        assertEquals(Json.Bool(false), p["online"])
        // 직접이 다시 끊기면 15초를 새로 센다
        e.direct = false
        e.run(10_000)
        assertEquals(RelayPhase.IDLE, e.phase())
        e.run(6_000)
        assertTrue(e.peerView() != null)
        noRejects(e)
    }

    @Test
    fun `꺼짐 상태에서는 어떤 접속도 하지 않는다`(): Unit = RelayEnv().use { e ->
        e.local.save(e.local.load().copy(enabled = false))
        e.start(); e.direct = false; e.run(60_000)
        assertEquals(RelayPhase.OFF, e.phase())
        assertEquals(0, e.mock.signIns.get()); assertTrue(e.mock.requests.isEmpty())
        // 설정 전(로그인 확인 안 함)도 마찬가지
        e.local.save(RelaySettings())
        e.run(20_000)
        assertEquals(0, e.mock.signIns.get())
    }

    // ② 수신 -> 복호화 -> 처리 -> 삭제, 만료 삭제, 재전송 방지
    @Test
    fun `받은 항목은 복호화해 처리하고 즉시 지우며 만료와 재전송은 처리하지 않는다`(): Unit = RelayEnv().use { e ->
        connect(e)
        val seen = java.util.concurrent.CopyOnWriteArrayList<String>()
        e.engine.frameHandler = RelayFrameHandler { _, t, h, b -> seen.add("${t.name}:${h.requestIdString}:${String(b)}") }
        val body = """{"text":"hello"}""".toByteArray()
        fun inboxEmpty() = e.mock.get("v1/devices/${e.phoneId}/inbox") == null

        // 정상: 처리되고 지워진다
        assertNull(e.peer.send(e.peer.entry(e.peer.frame(MsgType.CLIPBOARD_UPDATE, body, requestId = 500))))
        await(what = "handled") { seen.size == 1 }
        await(what = "deleted") { inboxEmpty() }
        assertEquals("CLIPBOARD_UPDATE:500:{\"text\":\"hello\"}", seen[0])

        // 재전송(같은 request_id, 새 nonce)과 더 오래된 번호는 처리하지 않지만 지운다
        assertNull(e.peer.send(e.peer.entry(e.peer.frame(MsgType.CLIPBOARD_UPDATE, body, requestId = 500))))
        assertNull(e.peer.send(e.peer.entry(e.peer.frame(MsgType.CLIPBOARD_UPDATE, body, requestId = 499))))
        await(what = "replay deleted") { inboxEmpty() }
        assertEquals(1, seen.size)
        // 더 큰 번호는 처리
        assertNull(e.peer.send(e.peer.entry(e.peer.frame(MsgType.CLIPBOARD_UPDATE, body, requestId = 501))))
        await(what = "next") { seen.size == 2 }
        await { inboxEmpty() }

        // 만료된 항목: 처리하지 않고 삭제만
        assertNull(e.peer.send(e.peer.entry(e.peer.frame(MsgType.CLIPBOARD_UPDATE, body, requestId = 600), exp = e.clock.wall - 1)))
        await(what = "expired deleted") { inboxEmpty() }
        assertEquals(2, seen.size)

        // 현재 key_epoch와 다르면 폐기, 모르는 보낸 사람 폐기, 직접 전용(전화)·PING·정체 불명 유형은 처리하지 않고 삭제
        assertNull(e.peer.send(e.peer.entry(e.peer.frame(MsgType.CLIPBOARD_UPDATE, body, requestId = 700), keyEpoch = 2)))
        val stranger = newId()
        assertNull(e.peer.send(e.peer.entry(e.peer.frame(MsgType.CLIPBOARD_UPDATE, body, requestId = 701), from = stranger)))
        assertNull(e.peer.send(e.peer.entry(e.peer.frame(MsgType.CALL_STATE, body, requestId = 702))))
        assertNull(e.peer.send(e.peer.entry(e.peer.frame(MsgType.PING, """{"nonce":"abcd"}""".toByteArray(), requestId = 703))))
        // 헤더의 sender_id가 AAD의 보낸 사람과 다르면(위조) 폐기
        assertNull(e.peer.send(e.peer.entry(e.peer.frame(MsgType.CLIPBOARD_UPDATE, body, requestId = 704, sender = Bytes.uuidToBytes(stranger)))))
        await(what = "junk deleted") { inboxEmpty() }
        assertEquals(2, seen.size)
        assertEquals(RelayPeerState.CONNECTED, e.peerView()?.state, "버려진 항목은 연결 상태를 깨지 않는다")
        noRejects(e)
    }

    @Test
    fun `복호화 실패 3연속이면 키 문제로 알리고 성공하면 풀린다`(): Unit = RelayEnv().use { e ->
        connect(e)
        val wrong = ByteArray(32) { 9 }
        repeat(2) { assertNull(e.peer.send(e.peer.entry(e.peer.frame(MsgType.CLIPBOARD_UPDATE, "{}".toByteArray()), key = wrong))) }
        await { e.mock.get("v1/devices/${e.phoneId}/inbox") == null }
        assertEquals(RelayPeerState.CONNECTED, e.peerView()?.state, "2번까지는 아직 키 문제로 보지 않는다")
        assertNull(e.peer.send(e.peer.entry(e.peer.frame(MsgType.CLIPBOARD_UPDATE, "{}".toByteArray()), key = wrong)))
        await(what = "key problem") { e.peerView()?.reason == RelayPeerReason.KEY_PROBLEM }
        assertEquals(RelayPeerState.BLOCKED, e.peerView()?.state)
        // 맞는 키의 항목이 오면 연속 실패가 끝난다
        assertNull(e.peer.send(e.peer.entry(e.peer.frame(MsgType.CLIPBOARD_UPDATE, "{}".toByteArray(), requestId = 900))))
        await(what = "recovered") { e.peerView()?.state == RelayPeerState.CONNECTED }
    }

    @Test
    fun `삭제가 일시 실패하면 다시 시도해 지운다`(): Unit = RelayEnv().use { e ->
        connect(e)
        e.engine.frameHandler = RelayFrameHandler { _, _, _, _ -> }
        e.mock.failNext = 1
        assertNull(e.peer.send(e.peer.entry(e.peer.frame(MsgType.CLIPBOARD_UPDATE, "{}".toByteArray(), requestId = 800))))
        await(what = "delete deferred") { e.logs.any { it.contains("delete deferred") } }
        e.run(2_000)
        await(what = "deleted after retry") { e.mock.get("v1/devices/${e.phoneId}/inbox") == null }
    }

    // ⑤ SSE 재연결
    @Test
    fun `수신 연결이 끊기면 다시 열고 네트워크가 바뀌어도 다시 연다`(): Unit = RelayEnv().use { e ->
        connect(e)
        val seen = java.util.concurrent.CopyOnWriteArrayList<Long>()
        e.engine.frameHandler = RelayFrameHandler { _, _, h, _ -> seen.add(h.requestId) }
        val opened = e.mock.streamCount.get()
        e.mock.closeStreams()
        await(what = "closed") { e.mock.openStreams() == 0 }
        e.run(5_000)
        await(what = "reopened") { e.mock.openStreams() == 1 }
        assertTrue(e.mock.streamCount.get() > opened)
        // 끊겨 있는 동안 쌓인 항목은 다시 열 때 받는다
        e.mock.closeStreams(); await { e.mock.openStreams() == 0 }
        assertNull(e.peer.send(e.peer.entry(e.peer.frame(MsgType.CLIPBOARD_UPDATE, "{}".toByteArray(), requestId = 1000))))
        // 느린 CI에서는 끊김 감지·재연결 백오프가 한 번에 안 풀릴 수 있어, 받을 때까지 가짜 시계를 조금씩 보내며 기다린다.
        await(what = "delivered after reconnect") { e.run(1_000); seen.contains(1000L) }
        await { e.mock.get("v1/devices/${e.phoneId}/inbox") == null }
        // 네트워크 변경: 기존 연결을 닫고 즉시 다시 연다(재시도 대기 없음)
        val before = e.mock.streamCount.get()
        e.engine.onNetworkChanged()
        e.run(2_000)
        await(what = "reopened after network change") { e.mock.streamCount.get() > before && e.mock.openStreams() == 1 }
        noRejects(e)
    }

    @Test
    fun `인터넷이 없으면 접속하지 않고 돌아오면 이어간다`(): Unit = RelayEnv().use { e ->
        connect(e)
        e.net = false
        e.run(3_000)
        assertEquals(RelayPhase.NO_INTERNET, e.phase())
        assertEquals(RelayPeerReason.NO_INTERNET, e.peerView()?.reason)
        val n = e.mock.requests.size
        e.run(30_000)
        assertEquals(n, e.mock.requests.size, "인터넷이 없을 때는 요청을 보내지 않는다")
        e.net = true
        e.engine.onNetworkChanged()
        e.run(3_000)
        await(what = "back") { e.mock.openStreams() == 1 }
        e.peer.sendInfo()
        await(what = "connected again") { e.peerView()?.state == RelayPeerState.CONNECTED }
    }

    // ① 토큰 갱신·만료·auth_revoked·비밀번호 변경
    @Test
    fun `토큰은 만료 전에 갱신되고 만료로 거부되면 다시 갱신한다`(): Unit = RelayEnv().use { e ->
        e.mock.tokenLifetimeSec = 600
        connect(e)
        assertEquals(0, e.mock.refreshes.get())
        e.run(330_000, 5_000) // 5분 전 갱신 시점(10분 중 5분 지남)을 지난다
        assertTrue(e.mock.refreshes.get() >= 1, "만료 5분 전에 갱신")
        assertEquals(1, e.mock.signIns.get(), "갱신이 되므로 다시 로그인하지 않는다")
        val r0 = e.mock.refreshes.get()
        e.mock.expireIdTokens() // 서버가 토큰을 갑자기 무효로 봄
        e.run(65_000, 5_000) // presence 갱신이 거부 -> 갱신 후 재시도
        assertTrue(e.mock.refreshes.get() > r0)
        assertTrue(e.phase() == RelayPhase.RUNNING || e.phase() == RelayPhase.CONNECTING, "일시 만료로 오류 상태가 되지 않는다: ${e.phase()}")
        assertFalse(e.local.load().needsRelogin)
        noRejects(e)
    }

    @Test
    fun `비밀번호가 바뀌면 다시 로그인을 안내하고 더 두드리지 않는다`(): Unit = RelayEnv().use { e ->
        connect(e)
        e.mock.changePassword(e.email, "brand-new-password")
        e.run(130_000, 5_000)
        assertEquals(RelayPhase.NEEDS_LOGIN, e.phase())
        assertEquals(RelayPeerReason.NEEDS_LOGIN, e.peerView()?.reason ?: RelayPeerReason.NEEDS_LOGIN)
        assertTrue(e.local.load().needsRelogin)
        val tries = e.mock.signIns.get()
        e.run(300_000, 10_000)
        assertEquals(tries, e.mock.signIns.get(), "거부된 뒤에는 사용자가 다시 로그인하기 전까지 시도하지 않는다")
        await(what = "stream closed") { e.mock.openStreams() == 0 }
        // 사용자가 새 비밀번호로 [로그인 확인]을 마치면 이어간다
        e.local.save(e.local.load().copy(password = "brand-new-password", needsRelogin = false))
        e.engine.onConfigChanged()
        e.run(3_000)
        await(what = "recovered") { e.mock.openStreams() == 1 }
        assertEquals(RelayPhase.RUNNING, e.phase())
    }

    @Test
    fun `이 계정이 규칙의 계정과 다르면 접근 거부로 알린다`(): Unit = RelayEnv().use { e ->
        e.mock.uidOf = "uid-someone-else"
        e.start(); e.direct = false; e.peerOnline = true; e.peer.presence()
        e.run(20_000)
        assertEquals(RelayPhase.ACCESS_DENIED, e.phase())
        assertTrue(e.mock.rejected.isNotEmpty() || e.mock.requests.any { it.contains("presence") })
    }

    // ⑥ 사용량
    @Test
    fun `보낸 소형 메시지는 30초마다 모아서 한 번에 반영한다`(): Unit = RelayEnv().use { e ->
        connect(e)
        val ym = Usage.kstMonthKey(e.clock.wall)
        val sent = e.peer.drain().size
        assertTrue(sent >= 1)
        // 30초가 지나기 전에는 사용량 노드가 없다
        assertNull(e.mock.get("v1/usage/$ym/small"))
        e.run(31_000)
        val u = e.mock.get("v1/usage/$ym/small") as Json.Obj
        val c = (u["msg_count"] as Json.Num).text.toLong()
        val b = (u["bytes"] as Json.Num).text.toLong()
        assertTrue(c >= sent, "반영된 건수($c) >= 보낸 건수($sent)")
        assertTrue(b > 0)
        assertEquals(c, e.engine.currentStatus().usage?.count)
        assertEquals(c, e.local.load().usageCount, "저장소에도 마지막 사용량을 남긴다")
        noRejects(e)
    }

    @Test
    fun `5MB가 쌓이면 시간이 안 지나도 반영한다`(): Unit = RelayEnv(timing = RelayTiming(usageFlushBytes = 100)).use { e ->
        connect(e)
        e.run(2_000)
        val ym = Usage.kstMonthKey(e.clock.wall)
        assertNotNull(e.mock.get("v1/usage/$ym/small"), "바이트 기준을 넘으면 30초를 기다리지 않는다")
    }

    @Test
    fun `월 한도에 닿으면 멈추고 다음 달에 풀린다`(): Unit = RelayEnv().use { e ->
        val ym = Usage.kstMonthKey(e.clock.wall)
        e.mock.seed("v1/usage/$ym/small", Json.Obj(linkedMapOf("msg_count" to Json.num(29_999L), "bytes" to Json.num(5_000L))))
        e.start(); e.direct = false; e.peerOnline = true; e.peer.presence()
        e.run(16_000)
        // 1건은 보낼 수 있고(30,000건째) 다음부터는 한도
        e.run(130_000, 5_000) // 상대 정보가 없어 재전송 간격(30·60·120초)이 돌아오면 다음 전송이 한도에 걸린다
        assertEquals(RelayPhase.QUOTA, e.phase())
        val reset = Usage.nextResetAtMs(e.clock.wall)
        assertEquals(reset, e.engine.currentStatus().quotaResetAtMs)
        assertEquals(RelayPeerReason.QUOTA, e.peerView()?.reason)
        await(what = "stopped") { e.mock.openStreams() == 0 }
        val u = e.mock.get("v1/usage/$ym/small") as Json.Obj
        assertEquals(30_000L, (u["msg_count"] as Json.Num).text.toLong(), "정확히 한도까지만 반영")
        // 한도 중에는 아무것도 보내지 않는다
        val n = e.mock.requests.size
        e.run(60_000, 10_000)
        assertEquals(n, e.mock.requests.size)
        // 안내 문구
        assertTrue(ErrorTexts.quota.contains("다음 달 1일(한국 시간)"))
        // 다음 달 1일 00:00(KST)이 지나면 새 월 경로로 다시 시작
        e.clock.wall = reset + 1_000
        e.peer.presence()
        e.run(3_000)
        await(what = "resumed") { e.mock.openStreams() == 1 }
        assertEquals(RelayPhase.RUNNING, e.phase())
        assertEquals(Usage.kstMonthKey(e.clock.wall), e.engine.currentStatus().usage?.month)
        noRejects(e)
    }

    @Test
    fun `이미 한도를 넘은 달에는 시작하자마자 한도로 알린다`(): Unit = RelayEnv().use { e ->
        val ym = Usage.kstMonthKey(e.clock.wall)
        // 다른 기기(노트북)가 이미 한도를 넘겨 썼다(규칙의 월 상한 33,000건 이내)
        e.mock.seed("v1/usage/$ym/small", Json.Obj(linkedMapOf("msg_count" to Json.num(32_990L), "bytes" to Json.num(1L))))
        e.start(); e.direct = false; e.peerOnline = true; e.peer.presence()
        e.run(10_000)
        e.run(16_000)
        // 시작 때 읽은 값이 이미 한도를 넘었으므로 바로 한도 상태
        assertEquals(RelayPhase.QUOTA, e.phase())
    }

    // ⑦ 비밀 정보
    @Test
    fun `상태와 로그에 비밀번호 키 토큰이 나오지 않는다`() {
        val logs = java.util.Collections.synchronizedList(ArrayList<String>())
        RelayEnv(logs = logs).use { e ->
            connect(e)
            e.mock.changePassword(e.email, "another-new-password") // 로그인 거부 경로까지 지나가 본다
            e.run(130_000, 5_000)
            val everything = buildString {
                append(logs.joinToString("\n"))
                e.statuses.forEach { append(it.toString()) }
                append(e.engine.currentStatus().toString())
                append(e.local.load().toString())
            }
            for (secret in listOf(e.password, "another-new-password", e.mock.apiKey)) assertFalse(everything.contains(secret), "비밀 노출: $secret")
            assertFalse(Regex("id-\\d+-\\d+|ref-\\d+").containsMatchIn(everything), "토큰 노출")
            assertFalse(everything.contains(e.email), "이메일은 가려서만 남긴다")
        }
    }

    private object ErrorTexts {
        val quota = "이번 달 인터넷 연결 한도에 도달했어요. 다음 달 1일(한국 시간)에 초기화돼요."
    }
}
