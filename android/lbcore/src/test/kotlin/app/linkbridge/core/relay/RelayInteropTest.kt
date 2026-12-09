package app.linkbridge.core.relay

import app.linkbridge.core.DeviceInfo
import app.linkbridge.core.Json
import app.linkbridge.core.Message
import app.linkbridge.core.MsgType
import app.linkbridge.core.PairedDevice
import app.linkbridge.core.Platform
import app.linkbridge.core.RequestIdCounter
import app.linkbridge.core.StoredPeer
import app.linkbridge.core.link.LinkClock
import app.linkbridge.core.link.LinkManager
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import org.junit.Assume.assumeTrue

/**
 * 폰 쪽 중계 클라이언트(Kotlin)와 노트북 저장소가 주는 모의 서버 `relay_mock`(Rust)의 상호운용 시험(규격 6.9.13).
 * 환경변수 `LB_RELAY_MOCK`(바이너리 경로)가 있을 때만 돈다(없으면 건너뜀).
 *
 * 모의 서버의 규칙 흉내가 우리 쓰기 형태를 받아 주는지(로그인·갱신·presence·inbox POST·사용량 ETag 쓰기), SSE 수신, 토큰 폐기·연결 끊김
 * 복구를 진짜 시계로 본다. 모의 서버는 실제 Firebase가 아니므로 통과해도 운영 동작의 증거는 아니다(6.9.14).
 */
class RelayInteropTest {
    private val bin: String? = System.getenv("LB_RELAY_MOCK")
    private val email = "owner@example.com"
    private val password = "correct-horse-battery"
    private val apiKey = "AIzaSyINTEROP00000000000000000000000000"
    private val uid = "uid-interop-1"

    private class Mock(val p: Process, val port: Int) : AutoCloseable {
        val base get() = "http://127.0.0.1:$port"

        fun post(path: String, body: String? = null): String {
            val c = URL(base + path).openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            c.connectTimeout = 5000; c.readTimeout = 10000
            if (body != null) { c.doOutput = true; c.setRequestProperty("Content-Type", "application/json"); c.outputStream.use { it.write(body.toByteArray()) } }
            return (if (c.responseCode in 200..299) c.inputStream else c.errorStream)?.use { String(it.readBytes()) } ?: ""
        }

        fun dump(): Json.Obj {
            val c = URL("$base/__mock/dump").openConnection() as HttpURLConnection
            c.connectTimeout = 5000; c.readTimeout = 10000
            return Json.parseObject(c.inputStream.use { it.readBytes() })
        }

        override fun close() {
            runCatching { post("/__mock/quit") }
            runCatching { p.outputStream.close() }
            if (!p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) p.destroyForcibly()
        }
    }

    private fun start(vararg extra: String): Mock {
        val p = ProcessBuilder(
            listOf(bin!!, "--email", email, "--password", password, "--api-key", apiKey, "--uid", uid, "--port", "0") + extra,
        ).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val first = BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8)).readLine() ?: fail("모의 서버가 아무것도 출력하지 않음")
        assertTrue(first.startsWith("LISTEN "), "첫 줄은 LISTEN <포트>: $first")
        return Mock(p, first.removePrefix("LISTEN ").trim().toInt())
    }

    private fun endpoints(m: Mock) = RelayEndpoints(m.base, m.base, m.base)

    /** Rust 모의 서버의 __mock put·dump 엔드포인트로 상대 기기가 DB를 쓰고 읽는 통로. */
    private class RustPort(val m: Mock) : DbPort {
        override fun put(path: String, value: Json?): String? {
            m.post("/__mock/put?path=/" + path.trim('/'), value?.toBytes()?.let { String(it) } ?: "null")
            return null
        }

        override fun get(path: String): Json? {
            var cur: Json? = m.dump()
            for (seg in path.split('/').filter { it.isNotEmpty() }) {
                cur = (cur as? Json.Obj)?.get(seg) ?: return null
            }
            return if (cur is Json.Null) null else cur
        }
    }

    private fun realClock() = LinkClock { System.nanoTime() / 1_000_000 }

    @Test
    fun `로그인과 토큰 갱신이 모의 서버와 맞는다`() {
        assumeTrue(bin != null)
        start().use { m ->
            val auth = FirebaseAuth(UrlConnectionHttp(), endpoints(m))
            val ok = auth.signIn(RelayCredentials(email, password, apiKey))
            assertTrue(ok.ok, "로그인 성공: ${ok.failure}")
            assertEquals(uid, ok.tokens!!.uid)
            val re = auth.refresh(ok.tokens!!.refreshToken, apiKey)
            assertTrue(re.ok, "토큰 갱신: ${re.failure}")
            assertEquals(LoginFailure.WRONG_CREDENTIALS, auth.signIn(RelayCredentials(email, "nope-nope", apiKey)).failure, "비밀번호 틀림(최신 통합 코드)")
            assertEquals(LoginFailure.NO_ACCOUNT, auth.signIn(RelayCredentials("who@example.com", password, apiKey)).failure)
            assertEquals(LoginFailure.BAD_KEY, auth.signIn(RelayCredentials(email, password, "AIzaSyWRONGKEY0000000000000000000000000")).failure)
        }
        start("--legacy-errors").use { m ->
            val auth = FirebaseAuth(UrlConnectionHttp(), endpoints(m))
            assertEquals(LoginFailure.WRONG_PASSWORD, auth.signIn(RelayCredentials(email, "nope-nope", apiKey)).failure, "옛 오류 코드")
        }
    }

    @Test
    fun `엔진이 모의 서버에서 DEVICE_INFO를 주고받고 사용량을 올리고 토큰 폐기와 끊김에서 회복한다`() {
        assumeTrue(bin != null)
        start().use { m ->
            val port = RustPort(m)
            val phoneId = newId(); val peerId = newId()
            val master = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val store = MemPairStore()
            store.save(StoredPeer(PairedDevice(peerId, "Test-Laptop", Platform.WINDOWS, ByteArray(91), System.currentTimeMillis(), 1), master))
            val local = MemoryRelayStore()
            local.save(RelaySettings(email, password, apiKey, enabled = true, verifiedAtMs = System.currentTimeMillis()))
            val peerClock = TestClock(System.currentTimeMillis())
            val peer = FakePeer(peerId, master, port, peerClock, phoneId)
            val connected = java.util.concurrent.CopyOnWriteArrayList<String>()
            val engine = RelayEngine(
                deviceId = phoneId, store = store, local = local, http = UrlConnectionHttp(), endpoints = endpoints(m),
                localInfo = { LinkManager.deviceInfo(phoneId, "Test-Phone", Platform.ANDROID, "Android 15", "0.1.0") },
                requestIds = RequestIdCounter(0) {}, directConnected = { false }, networkAvailable = { true },
                listener = object : RelayListener {
                    override fun onStatus(status: RelayStatus) {}
                    override fun onPeerConnected(peerId: String, info: DeviceInfo, atWallMs: Long) { connected.add(peerId) }
                },
                clock = realClock(), timing = RelayTiming(selectGraceMs = 300, peerPollMs = 300, presenceIntervalMs = 500, infoRetryMs = listOf(500), usageFlushMs = 500),
            )
            try {
                engine.start(autoTick = false)
                fun pump(ms: Long, until: () -> Boolean = { false }) {
                    val end = System.currentTimeMillis() + ms
                    while (System.currentTimeMillis() < end && !until()) {
                        peer.presence(lastSeen = System.currentTimeMillis())
                        engine.tick(); Thread.sleep(100)
                    }
                }
                fun view() = engine.currentStatus().peers[peerId]
                pump(3_000) { engine.currentStatus().phase == RelayPhase.RUNNING }
                assertEquals(RelayPhase.RUNNING, engine.currentStatus().phase)
                // 상대 DEVICE_INFO를 inbox에 두면(SSE 수신) 연결됨. 우리 DEVICE_INFO는 상대 inbox에 암호화돼 올라가 있다.
                assertEquals(null, peer.sendInfo())
                pump(8_000) { view()?.state == RelayPeerState.CONNECTED }
                assertEquals(RelayPeerState.CONNECTED, view()?.state)
                pump(500)
                assertEquals(listOf(peerId), connected.toList())
                val got = peer.drain().filter { it.type == MsgType.DEVICE_INFO }
                assertTrue(got.isNotEmpty(), "우리 DEVICE_INFO가 상대 inbox에 있다")
                assertEquals(phoneId, (Message.decode(MsgType.DEVICE_INFO, got.first().body) as DeviceInfo).deviceId)
                // 사용량: 보낸 건수가 ETag 조건부 쓰기로 올라간다
                pump(3_000) { (engine.currentStatus().usage?.count ?: 0) >= 1 }
                assertTrue((engine.currentStatus().usage?.count ?: 0) >= 1)
                val usage = m.dump().let { d -> ((d["v1"] as? Json.Obj) ?: d)["usage"] as? Json.Obj }
                assertNotNull(usage, "usage 노드가 DB에 있다")
                // 토큰 폐기(+비밀번호 그대로): 거부 -> 갱신 실패 -> 다시 로그인으로 회복
                m.post("/__mock/revoke")
                pump(10_000) { engine.currentStatus().phase == RelayPhase.RUNNING && view()?.state == RelayPeerState.CONNECTED }
                assertEquals(RelayPhase.RUNNING, engine.currentStatus().phase)
                assertFalse(local.load().needsRelogin, "비밀번호는 그대로이므로 다시 로그인 안내가 아니다")
                // 연결 끊김 -> 다시 연결
                m.post("/__mock/drop_streams")
                pump(10_000) { engine.currentStatus().phase == RelayPhase.RUNNING }
                assertEquals(RelayPhase.RUNNING, engine.currentStatus().phase)
                // 비밀번호가 바뀐 경우: 다시 로그인해 달라는 상태가 되고 더는 로그인을 시도하지 않는다
                m.post("/__mock/revoke?password=another-secret-1")
                pump(10_000) { engine.currentStatus().phase == RelayPhase.NEEDS_LOGIN }
                assertEquals(RelayPhase.NEEDS_LOGIN, engine.currentStatus().phase)
                assertTrue(local.load().needsRelogin)
            } finally {
                engine.stop()
            }
        }
    }
}
