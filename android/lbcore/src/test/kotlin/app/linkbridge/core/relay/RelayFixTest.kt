package app.linkbridge.core.relay

import app.linkbridge.core.Json
import app.linkbridge.core.Message
import app.linkbridge.core.MsgType
import app.linkbridge.core.RequestIdCounter
import app.linkbridge.core.Header
import app.linkbridge.core.SecretBox
import app.linkbridge.core.SecretBoxCorruptException
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 수정 4차(안드로이드): 3단계 릴레이의 오류·테스터 지적 회귀 시험. 외부 접속 없음(모의 Firebase + 가짜 시계). */
class RelayFixTest {
    private fun RelayEnv.peerView() = engine.currentStatus().peers[peer.id]
    private fun RelayEnv.phase() = engine.currentStatus().phase

    private fun connect(e: RelayEnv) {
        e.start(); e.direct = false; e.peerOnline = true; e.peer.presence()
        e.run(16_000)
        e.peer.sendInfo()
        await(what = "relay connected") { e.peerView()?.state == RelayPeerState.CONNECTED }
    }

    private fun infoCount(e: RelayEnv) = e.peer.drain().count { it.type == MsgType.DEVICE_INFO }
    private fun inboxEmpty(e: RelayEnv) = e.mock.get("v1/devices/${e.phoneId}/inbox") == null

    // ───── A1 ─────
    @Test
    fun `A1 연결이 열리자마자 끊기는 서버에는 백오프가 유지돼 재연결이 폭주하지 않는다`(): Unit = RelayEnv().use { e ->
        e.mock.closeStreamAfterSnapshot = true
        e.start(); e.direct = false; e.peerOnline = true; e.peer.presence()
        e.run(300_000, 1_000)
        val opened = e.mock.streamCount.get()
        // 1,2,4,8,16,32,60초... 300초 동안 대략 9~10번. 예전에는 열릴 때마다 처음으로 되돌아가 거의 매초 다시 열었다.
        assertTrue(opened in 3..16, "재연결 횟수 $opened")
    }

    @Test
    fun `A1 30초 넘게 이어진 연결이 끊기면 백오프를 처음부터 다시 센다`(): Unit = RelayEnv().use { e ->
        connect(e)
        e.run(40_000, 1_000)
        val before = e.mock.streamCount.get()
        e.mock.closeStreams()
        await { e.mock.openStreams() == 0 }
        e.run(4_000, 1_000) // 첫 재시도(약 1초)
        await(what = "reopened soon") { e.mock.streamCount.get() > before }
    }

    // ───── A2 / X6 ─────
    private fun bigEntries(e: RelayEnv, n: Int) {
        val body = ByteArray(60_000) { 'a'.code.toByte() }
        repeat(n) { assertNull(e.peer.send(e.peer.entry(e.peer.frame(MsgType.CLIPBOARD_UPDATE, body)))) }
    }

    @Test
    fun `A2 2MB를 넘는 쌓인 inbox는 연결 전에 하나씩 비우고 재연결 루프에 빠지지 않는다`(): Unit = RelayEnv().use { e ->
        bigEntries(e, 40) // 약 3.3MB
        val seen = java.util.concurrent.atomic.AtomicInteger()
        e.engine.frameHandler = RelayFrameHandler { _, _, _, _ -> seen.incrementAndGet() }
        e.start(); e.direct = false; e.peerOnline = true; e.peer.presence()
        e.run(20_000, 1_000)
        await(timeoutMs = 60_000, what = "all handled") { e.run(1_000, 1_000); seen.get() == 40 } // 느린 CI: 가짜 시계를 같이 보내며 기다린다
        await(what = "inbox empty") { inboxEmpty(e) }
        await(what = "stream open") { e.mock.openStreams() == 1 }
        assertTrue(e.mock.streamCount.get() <= 3, "스트림 연결 횟수 ${e.mock.streamCount.get()}")
        assertFalse(e.logs.any { it.contains("too large") }, "미리 비웠으므로 큰 스냅샷을 만나지 않는다")
        assertTrue(e.mock.requests.any { it.startsWith("GET /v1/devices/${e.phoneId}/inbox") })
    }

    @Test
    fun `A2 미리 비우기를 못 한 경우에도 줄 상한 초과 뒤 다음 연결에서 비운다`(): Unit = RelayEnv(timing = RelayTiming(drainThreshold = 1000)).use { e ->
        bigEntries(e, 40)
        val seen = java.util.concurrent.atomic.AtomicInteger()
        e.engine.frameHandler = RelayFrameHandler { _, _, _, _ -> seen.incrementAndGet() }
        e.start(); e.direct = false; e.peerOnline = true; e.peer.presence()
        e.run(30_000, 1_000)
        await(timeoutMs = 60_000, what = "all handled") { e.run(1_000, 1_000); seen.get() == 40 } // 느린 CI: 가짜 시계를 같이 보내며 기다린다
        await(what = "inbox empty") { inboxEmpty(e) }
        assertTrue(e.logs.any { it.contains("first snapshot too large") })
        await(what = "stream open") { e.mock.openStreams() == 1 }
    }

    // ───── A3 / X2 ─────
    @Test
    fun `A3 PING과 PONG은 처리 없이 지우고 답하지 않으며 응답 비트가 켜진 소형 프레임은 처리한다`(): Unit = RelayEnv().use { e ->
        connect(e)
        e.peer.drain()
        val seen = java.util.concurrent.CopyOnWriteArrayList<String>()
        e.engine.frameHandler = RelayFrameHandler { _, t, h, _ -> seen.add("${t.name}:${h.requestId}") }
        val idB = app.linkbridge.core.Bytes.uuidToBytes(e.peer.id)
        val n = e.mock.requests.count { it.startsWith("POST") }
        assertNull(e.peer.send(e.peer.entry(e.peer.frame(MsgType.PING, """{"nonce":"abcd"}""".toByteArray(), requestId = 3001))))
        assertNull(e.peer.send(e.peer.entry(e.peer.frame(MsgType.PONG, """{"nonce":"abcd"}""".toByteArray(), requestId = 3002))))
        val resp = Header(0b010, MsgType.CLIPBOARD_UPDATE.value, idB, 3003, 2).encode() + "{}".toByteArray()
        assertNull(e.peer.send(e.peer.entry(resp)))
        await(what = "handled") { seen.contains("CLIPBOARD_UPDATE:3003") }
        await(what = "deleted") { inboxEmpty(e) }
        assertEquals(listOf("CLIPBOARD_UPDATE:3003"), seen.toList(), "PING·PONG은 처리하지 않는다")
        e.run(3_000)
        assertEquals(n, e.mock.requests.count { it.startsWith("POST") }, "PONG 등 어떤 답도 올리지 않는다")
        assertEquals(0, e.peer.drain().size)
    }

    // ───── A4 ─────
    @Test
    fun `A4 presence가 서버 시각보다 60초 넘게 미래면 믿지 않는다`(): Unit = RelayEnv().use { e ->
        fun seed(offset: Long) = e.mock.seed(
            "v1/devices/${e.peer.id}/presence",
            Json.Obj(linkedMapOf("online" to Json.Bool(true), "last_seen" to Json.num(e.clock.wall + offset))),
        )
        seed(120_000)
        e.start(); e.direct = false
        e.run(20_000)
        assertEquals(RelayPeerReason.PEER_NOT_ONLINE, e.peerView()?.reason, "미래 120초는 불신")
        seed(30_000) // 60초 이내의 미래는 시계 오차로 보고 받아들인다
        e.run(31_000)
        assertEquals(RelayPeerReason.EXCHANGING, e.peerView()?.reason)
    }

    // ───── A5 ─────
    @Test
    fun `A5 로그인이 느려도 메인 스레드가 부르는 onNetworkChanged는 막히지 않는다`(): Unit = RelayEnv().use { e ->
        e.mock.identityDelayMs = 2_000
        e.start(); e.direct = false
        e.tickOnce()
        e.clock.advance(16_000)
        val t = Thread { e.tickOnce() }.also { it.start() }
        Thread.sleep(400) // tick 스레드는 지금 느린 로그인 응답을 기다리는 중
        val t0 = System.nanoTime()
        repeat(5) { e.engine.onNetworkChanged() }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(ms < 300, "onNetworkChanged가 ${ms}ms 걸림(로그인 응답을 기다리면 안 된다)")
        t.join(10_000)
        assertEquals(1, e.mock.signIns.get())
    }

    // ───── A6 ─────
    private class AesBox : SecretBox {
        private val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        override fun seal(plain: ByteArray): ByteArray {
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv)) }
            return iv + c.doFinal(plain)
        }
        override fun open(blob: ByteArray): ByteArray = try {
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, blob, 0, 12)) }
            c.doFinal(blob, 12, blob.size - 12)
        } catch (e: java.security.GeneralSecurityException) { throw SecretBoxCorruptException("bad") }
    }

    private fun hammer(st: RelayLocalStore) {
        st.save(RelaySettings("a@b.co", "pw-000000", "k", true, 1))
        val n = 150
        val a = Thread { for (i in 1..n) st.update { it.copy(password = "pw-%06d".format(i)) } }
        val b = Thread { for (i in 1..n) st.update { it.copy(usageMonth = "2026-12", usageCount = it.usageCount + 1) } }
        val c = Thread { for (i in 1..n) st.update { it.copy(needsRelogin = i % 2 == 0) } }
        listOf(a, b, c).forEach { it.start() }; listOf(a, b, c).forEach { it.join() }
        val s = st.load()
        assertEquals("pw-%06d".format(n), s.password, "마지막 비밀번호가 옛 값에 덮어써지지 않는다")
        assertEquals(n.toLong(), s.usageCount, "사용량 증가분을 잃지 않는다")
        assertTrue(s.needsRelogin)
    }

    @Test
    fun `A6 필드 단위 update는 동시에 불러도 서로의 변경을 잃지 않는다`() {
        hammer(MemoryRelayStore())
        val dir = Files.createTempDirectory("lbrelay6").toFile()
        try { hammer(EncryptedRelayStore(File(dir, "r.bin"), AesBox())) } finally { dir.deleteRecursively() }
    }

    @Test
    fun `A6 로그인이 거부되는 사이 사용자가 새 정보를 저장하면 다시 로그인 표시로 덮어쓰지 않는다`(): Unit = RelayEnv().use { e ->
        e.mock.changePassword(e.email, "new-password-123") // 폰에 저장된 옛 비밀번호는 이제 거부된다
        e.mock.identityDelayMs = 600
        e.start(); e.direct = false
        e.tickOnce(); e.clock.advance(16_000)
        val t = Thread { e.tickOnce() }.also { it.start() }
        Thread.sleep(200)
        e.local.update { it.copy(password = "new-password-123", needsRelogin = false, verifiedAtMs = e.clock.wall) } // 사용자가 새 비밀번호를 확인·저장
        t.join(10_000)
        assertFalse(e.local.load().needsRelogin, "새 정보를 옛 거부 결과로 막아서는 안 된다")
        assertEquals("new-password-123", e.local.load().password)
    }

    // ───── A7 ─────
    @Test
    fun `A7 서버가 1시간 내내 실패해도 세션 시작 요청이 폭주하지 않는다`(): Unit = RelayEnv().use { e ->
        e.mock.failNext = Int.MAX_VALUE
        e.start(); e.direct = false; e.peerOnline = true; e.peer.presence()
        e.run(3_600_000, 5_000)
        val n = e.mock.requests.size
        assertTrue(n <= 90, "1시간 요청 수 $n") // 1~60초 백오프: 약 65번
    }

    @Test
    fun `A7 연결된 뒤 1시간 실패해도 요청 수가 상한 안이고 429는 더 적게 두드린다`(): Unit = RelayEnv().use { e ->
        connect(e)
        e.engine.frameHandler = RelayFrameHandler { _, _, _, _ -> }
        e.mock.requests.clear()
        e.mock.failNext = Int.MAX_VALUE
        e.run(3_600_000, 5_000)
        val n = e.mock.requests.size
        val by = e.mock.requests.groupingBy { it.replace(e.phoneId, "ME").replace(e.peer.id, "PEER").replace(Regex("-[A-Za-z0-9_]{19}"), "-K") }.eachCount()
        assertTrue(n <= 500, "1시간 요청 수 $n $by")
        e.mock.failNext = 0
        e.run(120_000, 5_000)
        await(what = "recovers") { e.phase() == RelayPhase.RUNNING }
    }

    @Test
    fun `A7 429면 더 길게 쉰다`(): Unit = RelayEnv().use { e ->
        e.mock.failNext = Int.MAX_VALUE; e.mock.failStatus = 429
        e.start(); e.direct = false; e.peerOnline = true; e.peer.presence()
        val seen = HashSet<RelayPhase>()
        repeat(720) { e.run(5_000, 5_000); seen.add(e.phase()) } // 끝 순간의 재시도 시점에 좌우되지 않게 도중 상태를 본다
        val n = e.mock.requests.size
        assertTrue(n <= 30, "429 1시간 요청 수 $n") // 30초~5분 백오프
        assertTrue(RelayPhase.RATE_LIMITED in seen, "429 중 '시도가 너무 많아요' 상태가 보였어야 한다: $seen")
    }

    // ───── A8 ─────
    @Test
    fun `A8 요청 번호 카운터는 상태가 없으면 시각으로 시작하고 있으면 저장값 뒤에서 잇는다`() {
        val saved = ArrayList<Long>()
        val fresh = RequestIdCounter(0, { 1_700_000_000_000L }) { saved.add(it) }
        assertEquals(1_700_000_000_000L, fresh.next())
        assertEquals(listOf(1_700_000_001_000L - 1), saved) // 시작값 바로 앞에서 1000개 예약
        val resumed = RequestIdCounter(5_000, { 1_700_000_000_000L }) { }
        assertEquals(5_001L, resumed.next(), "저장값이 있으면 시각으로 올리지 않는다")
        assertEquals(1L, RequestIdCounter(0) { }.next(), "시각을 주지 않으면(시험용) 기존대로 1부터")
    }

    @Test
    fun `A8 저장돼 있던 월이 서버 월보다 훨씬 앞서면 서버 월로 되돌리고 한도 정지를 푼다`(): Unit = RelayEnv().use { e ->
        e.local.update { it.copy(usageMonth = "2099-05", usageCount = 29_999, usageBytes = 99_000_000) } // 기기 시계 오류로 굳은 값
        connect(e)
        val ym = Usage_kst(e)
        assertEquals(ym, e.engine.currentStatus().usage?.month)
        assertEquals(RelayPhase.RUNNING, e.phase())
        assertTrue(e.mock.requests.none { it.contains("2099-05") }, "미래 월 경로를 읽지 않는다")
        assertEquals(ym, e.local.load().usageMonth)
    }

    private fun Usage_kst(e: RelayEnv) = app.linkbridge.core.Usage.kstMonthKey(e.clock.wall)

    @Test
    fun `A8 토큰 갱신이 일시적으로 거부돼도 다시 로그인 상태로 굳지 않고 풀리면 이어간다`(): Unit = RelayEnv().use { e ->
        e.mock.tokenLifetimeSec = 600
        connect(e)
        e.mock.refreshError = "TOO_MANY_ATTEMPTS_TRY_LATER"
        e.run(330_000, 5_000)
        assertFalse(e.local.load().needsRelogin)
        assertEquals(1, e.mock.signIns.get(), "일시 거부에서 비밀번호로 곧바로 다시 로그인하지 않는다")
        assertTrue(e.mock.refreshes.get() <= 3, "갱신 재시도 ${e.mock.refreshes.get()}회")
        e.mock.refreshError = null
        e.run(800_000, 10_000)
        assertFalse(e.local.load().needsRelogin)
        assertTrue(e.mock.refreshes.get() >= 2, "풀린 뒤 갱신이 이어진다")
        await(what = "running") { e.phase() == RelayPhase.RUNNING }
    }

    @Test
    fun `A8 로그인이 꺼져 있다는 응답은 영구 고착 없이 백오프로 다시 시도하고 풀리면 이어간다`(): Unit = RelayEnv().use { e ->
        e.mock.identityError = "OPERATION_NOT_ALLOWED"
        e.start(); e.direct = false; e.peerOnline = true; e.peer.presence()
        e.run(600_000, 5_000)
        assertFalse(e.local.load().needsRelogin, "키·설정 문제는 저장된 '다시 로그인'으로 굳히지 않는다")
        assertTrue(e.mock.signIns.get() in 2..14, "시도 ${e.mock.signIns.get()}회(1분 이상 간격)")
        e.mock.identityError = null
        e.run(130_000, 5_000)
        await(what = "recovered") { e.mock.openStreams() == 1 }
    }

    @Test
    fun `A8 TOO_MANY는 시도가 너무 많다고 알리고 5분 넘게 쉰다`(): Unit = RelayEnv().use { e ->
        e.mock.identityError = "TOO_MANY_ATTEMPTS_TRY_LATER : Access to this account has been temporarily disabled"
        e.start(); e.direct = false
        e.run(290_000, 5_000)
        assertEquals(1, e.mock.signIns.get(), "첫 거부 뒤 5분 안에는 다시 두드리지 않는다")
        assertEquals(RelayPhase.RATE_LIMITED, e.phase())
        assertFalse(e.local.load().needsRelogin)
        assertTrue(LoginFailure.TOO_MANY.userMessage.contains("시도가 너무 많아요"))
        assertFalse(LoginFailure.TOO_MANY.userMessage.contains("로그인을 너무"))
        e.run(400_000, 10_000)
        assertTrue(e.mock.signIns.get() in 2..3)
    }

    @Test
    fun `A8 DEVICE_INFO를 최근에 주고받았다고 기억하면 세션을 다시 시작해도 바로 보내지 않는다`(): Unit = RelayEnv().use { e ->
        connect(e)
        assertTrue(infoCount(e) >= 1)
        e.local.update { it.copy(enabled = false) }; e.run(3_000, 1_000)
        e.local.update { it.copy(enabled = true) }; e.engine.onConfigChanged()
        e.run(60_000, 1_000)
        assertEquals(0, infoCount(e), "5분 안의 재시작에서는 다시 보내지 않는다")
        assertEquals(RelayPeerState.CONNECTED, e.peerView()?.state)
        // 5분이 훨씬 지난 뒤 재시작이면 새로 교환한다
        e.local.update { it.copy(enabled = false) }; e.run(400_000, 10_000)
        e.local.update { it.copy(enabled = true) }; e.engine.onConfigChanged()
        e.run(60_000, 1_000)
        assertTrue(infoCount(e) >= 1)
    }

    @Test
    fun `A8 상대가 잠깐 꺼졌다 켜지면 받아 둔 상대 정보를 지우지 않고 우리 정보만 다시 보낸다`(): Unit = RelayEnv().use { e ->
        connect(e)
        e.peer.drain()
        e.peerOnline = false
        e.peer.presence(online = false)
        e.run(35_000, 1_000)
        assertEquals(RelayPeerReason.PEER_NOT_ONLINE, e.peerView()?.reason)
        e.peerOnline = true; e.peer.presence()
        e.run(40_000, 1_000)
        assertTrue(infoCount(e) >= 1, "다시 나타나면 우리 정보를 새로 보낸다")
        assertEquals(RelayPeerState.CONNECTED, e.peerView()?.state, "상대 정보를 다시 받지 않아도 연결로 돌아온다")
    }

    @Test
    fun `A8 연속 네트워크 실패가 이어지면 인터넷 없음으로 바뀌고 한 번의 실패로는 바뀌지 않는다`(): Unit = RelayEnv().use { e ->
        connect(e)
        e.mock.dropConnections = true
        e.run(20_000, 1_000)
        assertTrue(e.phase() != RelayPhase.NO_INTERNET, "아직 일시 실패일 수 있다: ${e.phase()}")
        e.run(150_000, 5_000)
        assertEquals(RelayPhase.NO_INTERNET, e.phase(), e.logs.joinToString() + e.mock.requests.takeLast(12))
        assertEquals(RelayPeerReason.NO_INTERNET, e.peerView()?.reason)
        e.mock.dropConnections = false
        e.run(120_000, 5_000)
        await(what = "recovered") { e.phase() == RelayPhase.RUNNING }
    }

    @Test
    fun `A8 호환되지 않는 DEVICE_INFO는 버전 안 맞음으로 보이고 호환되는 것을 받으면 풀린다`(): Unit = RelayEnv().use { e ->
        e.start(); e.direct = false; e.peerOnline = true; e.peer.presence()
        e.run(16_000)
        val bad = e.peer.info().copy(protoMin = 90, protoMax = 90)
        assertNull(e.peer.send(e.peer.entry(e.peer.frame(MsgType.DEVICE_INFO, Message.encode(bad)))))
        await(what = "version bad") { e.peerView()?.reason == RelayPeerReason.VERSION_BAD }
        e.peer.sendInfo()
        await(what = "cleared") { e.peerView()?.state == RelayPeerState.CONNECTED }
    }

    @Test
    fun `A8 비밀번호 길이는 글자 수로 센다`() {
        assertNull(RelayInputCheck.password("가".repeat(128)))
        assertEquals(RelayInputCheck.Problem.PASSWORD_LONG, RelayInputCheck.password("가".repeat(129)))
        assertNull(RelayInputCheck.password("😀".repeat(6)), "이모지 6개 = 6글자(UTF-16 12칸이어도)")
        assertEquals(RelayInputCheck.Problem.PASSWORD_SHORT, RelayInputCheck.password("😀".repeat(5)))
        assertEquals(RelayInputCheck.Problem.PASSWORD_SHORT, RelayInputCheck.password("12345"))
    }

    @Test
    fun `A8 API 키는 앞뒤 공백 따옴표 쉼표 줄바꿈을 지운 뒤 같은 정규식으로 본다`() {
        val good = "AIza" + "aB3_-".repeat(7)
        assertEquals(39, good.length)
        for (wrap in listOf("\"$good\",", " '$good' \r\n", "“$good”", ",$good,\n")) {
            assertEquals(good, RelayInputCheck.cleanKey(wrap), wrap)
            assertNull(RelayInputCheck.apiKey(wrap))
        }
        assertEquals(RelayInputCheck.Problem.KEY_FORMAT, RelayInputCheck.apiKey("AIza" + "a".repeat(30) + ",abcde"), "가운데 쉼표는 지우지 않는다")
        assertEquals(RelayInputCheck.Problem.KEY_FORMAT, RelayInputCheck.apiKey("AIza" + "a".repeat(36)))
    }

    @Test
    fun `A8 객체가 아닌 inbox 값은 처리할 수 없으므로 지운다`(): Unit = RelayEnv().use { e ->
        // 연결 전에 쌓여 있던 값(첫 스냅샷)과 연결 뒤에 생긴 값(put 이벤트) 모두
        e.mock.seed("v1/devices/${e.phoneId}/inbox/-NonObject0000000001", Json.Str("hello"))
        e.mock.seed("v1/devices/${e.phoneId}/inbox/-NonObject0000000002", Json.num(42L))
        connect(e)
        await(what = "snapshot non-objects deleted") { inboxEmpty(e) }
        e.mock.seed("v1/devices/${e.phoneId}/inbox/-NonObject0000000003", Json.Arr(listOf(Json.num(1L))))
        e.mock.seed("v1/devices/${e.phoneId}/inbox/-NonObject0000000004", Json.Bool(true))
        await(what = "live non-objects deleted") { inboxEmpty(e) }
        assertEquals(RelayPeerState.CONNECTED, e.peerView()?.state)
    }

    // ───── A9 ─────
    @Test
    fun `A9 등록이 지워진 기기의 재전송 기록은 정리된다`(): Unit = RelayEnv().use { e ->
        connect(e)
        e.engine.frameHandler = RelayFrameHandler { _, _, _, _ -> }
        assertNull(e.peer.send(e.peer.entry(e.peer.frame(MsgType.CLIPBOARD_UPDATE, "{}".toByteArray(), requestId = 777))))
        await(what = "recorded") { e.local.lastSeen(e.peer.id) != null }
        e.store.remove(e.peer.id)
        e.run(8_000, 1_000)
        assertNull(e.local.lastSeen(e.peer.id), "다시 페어링하면 번호가 처음부터 시작하므로 옛 기록이 새 항목을 막으면 안 된다")
    }
}
