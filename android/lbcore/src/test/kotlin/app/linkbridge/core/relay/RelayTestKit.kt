package app.linkbridge.core.relay

import app.linkbridge.core.Bytes
import app.linkbridge.core.DeviceInfo
import app.linkbridge.core.Header
import app.linkbridge.core.Json
import app.linkbridge.core.Message
import app.linkbridge.core.MsgType
import app.linkbridge.core.PairStore
import app.linkbridge.core.PairedDevice
import app.linkbridge.core.Platform
import app.linkbridge.core.RequestIdCounter
import app.linkbridge.core.StoredPeer
import app.linkbridge.core.link.LinkClock
import app.linkbridge.core.link.LinkManager
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** 가짜 시계. 단조 시계와 벽시계가 함께 흐른다(모의 서버의 시각도 이 값). */
class TestClock(var wall: Long = 1_800_000_000_000L) {
    private val base = wall
    val mono = LinkClock { wall - base }
    fun advance(ms: Long) { wall += ms }
}

class MemPairStore : PairStore {
    private val m = LinkedHashMap<String, StoredPeer>()
    override fun list(): List<PairedDevice> = synchronized(this) { m.values.map { it.device } }
    override fun find(deviceId: String): StoredPeer? = synchronized(this) { m[deviceId.lowercase()] }
    override fun save(peer: StoredPeer) { synchronized(this) { m[peer.device.deviceId.lowercase()] = peer } }
    override fun remove(deviceId: String): Boolean = synchronized(this) { m.remove(deviceId.lowercase()) != null }
}

fun rulesFile(): File {
    val dir = System.getProperty("lb.rules") ?: error("lb.rules 시스템 속성 없음")
    return File(dir, "database.rules.json").also { check(it.isFile) { "규칙 파일이 없습니다: $it" } }
}

fun newId(): String = UUID.randomUUID().toString()

/** 노트북(상대 기기) 역할: 같은 계정으로 이 폰의 inbox에 종단 암호화 프레임을 올리고, 폰이 올린 것을 읽는다. */
/** 상대 기기 흉내가 DB에 쓰고 읽는 통로(모의 서버 직접 호출 또는 Rust 모의 서버의 __mock HTTP 엔드포인트). */
interface DbPort {
    fun put(path: String, value: Json?): String?
    fun get(path: String): Json?
}

class FakePeer(val id: String, val master: ByteArray, val mock: DbPort, val clock: TestClock, val phoneId: String, var ke: Long = 1) {
    private val idB = Bytes.uuidToBytes(id)
    private val phoneB = Bytes.uuidToBytes(phoneId)
    private val seq = AtomicInteger()
    var rid = 100L

    fun info(): DeviceInfo = LinkManager.deviceInfo(id, "Test-Laptop", Platform.WINDOWS, "Windows 11", "0.1.0")

    /** 규칙 형식에 맞는 푸시 키. */
    fun pushKey() = "-Peer" + "%015d".format(seq.incrementAndGet()) // '-' + 19자

    fun frame(type: MsgType, body: ByteArray, requestId: Long = ++rid, sender: ByteArray = idB): ByteArray =
        Header(0, type.value, sender, requestId, body.size.toLong()).encode() + body

    /** 규칙을 지키는 inbox 항목 JSON. [mutate]로 일부러 망가뜨릴 수 있다. */
    fun entry(
        frame: ByteArray, exp: Long = clock.wall + 3_600_000, keyEpoch: Long = ke, key: ByteArray = master, from: String = id,
        aadSender: ByteArray = idB, nonce: ByteArray = ByteArray(12).also { SecureRandom().nextBytes(it) },
    ): Json.Obj {
        val k = RelayCrypto.deriveCtlKey(key, idB, phoneB)
        val sealed = RelayCrypto.seal(k, nonce, RelayCrypto.ctlAad(aadSender, phoneB, exp, keyEpoch), frame)
        return Json.Obj(
            linkedMapOf(
                "from" to Json.Str(from), "exp" to Json.num(exp), "ke" to Json.num(keyEpoch),
                "n" to Json.Str(Base64.getEncoder().encodeToString(nonce)), "ct" to Json.Str(Base64.getEncoder().encodeToString(sealed)),
            ),
        )
    }

    /** 폰의 inbox에 올린다. 규칙이 거부하면 그 이유를 돌려준다. */
    fun send(e: Json.Obj, key: String = pushKey()): String? = mock.put("v1/devices/$phoneId/inbox/$key", e)

    fun sendInfo(): String? = send(entry(frame(MsgType.DEVICE_INFO, Message.encode(info()))))

    fun presence(online: Boolean = true, lastSeen: Long = clock.wall) {
        val err = mock.put(
            "v1/devices/$id/presence",
            Json.Obj(linkedMapOf("online" to Json.Bool(online), "last_seen" to Json.num(lastSeen))),
        )
        check(err == null) { err!! }
    }

    class Got(val type: MsgType, val body: ByteArray, val rid: ULong, val exp: Long, val ke: Long)

    /** 폰이 이 기기 inbox에 올린 프레임을 모두 해독해 돌려주고 지운다. */
    fun drain(): List<Got> {
        val box = mock.get("v1/devices/$id/inbox") as? Json.Obj ?: return emptyList()
        val out = ArrayList<Got>()
        for ((k, v) in box.map) {
            val o = v as Json.Obj
            check((o["from"] as Json.Str).v == phoneId)
            val exp = (o["exp"] as Json.Num).text.toLong()
            val keN = (o["ke"] as Json.Num).text.toLong()
            val key = RelayCrypto.deriveCtlKey(master, phoneB, idB)
            val plain = RelayCrypto.open(
                key, Base64.getDecoder().decode((o["n"] as Json.Str).v), RelayCrypto.ctlAad(phoneB, idB, exp, keN),
                Base64.getDecoder().decode((o["ct"] as Json.Str).v),
            )
            val h = Header.decode(plain)
            out.add(Got(MsgType.fromValue(h.msgType)!!, plain.copyOfRange(34, plain.size), h.requestId.toULong(), exp, keN))
            mock.put("v1/devices/$id/inbox/$k", null)
        }
        return out
    }
}

/** 폰(이 앱) 한 대 + 모의 서버 + 상대 한 대를 묶은 시험 환경. */
class RelayEnv(
    val timing: RelayTiming = RelayTiming(),
    val logs: MutableList<String> = java.util.Collections.synchronizedList(ArrayList()),
    val email: String = "owner@example.com",
    val password: String = "correct-horse-battery",
) : AutoCloseable {
    val clock = TestClock()
    val ownerUid = "uid-owner-0001"
    val mock = MockFirebase(RulesEvaluator(rulesFile(), ownerUid), ownerUid) { clock.wall }
    val phoneId = newId()
    val store = MemPairStore()
    val local = MemoryRelayStore()
    val peer: FakePeer
    /** true이면 [run]이 매 단계 상대의 presence를 갱신한다(상대 앱이 켜져 있음). */
    @Volatile var peerOnline = false
    @Volatile var direct = false
    @Volatile var net = true
    val statuses = java.util.Collections.synchronizedList(ArrayList<RelayStatus>())
    val connected = java.util.Collections.synchronizedList(ArrayList<String>())

    private val ridCounter = RequestIdCounter(0) {}
    val engine: RelayEngine

    init {
        mock.accounts[email] = password
        val master = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val peerId = newId()
        peer = FakePeer(peerId, master, mock, clock, phoneId)
        store.save(StoredPeer(PairedDevice(peerId, "Test-Laptop", Platform.WINDOWS, ByteArray(91), clock.wall, 1), master))
        local.save(RelaySettings(email, password, mock.apiKey, enabled = true, verifiedAtMs = clock.wall))
        engine = RelayEngine(
            deviceId = phoneId, store = store, local = local, http = UrlConnectionHttp(), endpoints = mock.endpoints,
            localInfo = { LinkManager.deviceInfo(phoneId, "Test-Phone", Platform.ANDROID, "Android 15", "0.1.0") },
            requestIds = ridCounter, directConnected = { direct }, networkAvailable = { net },
            listener = object : RelayListener {
                override fun onStatus(status: RelayStatus) { statuses.add(status) }
                override fun onPeerConnected(peerId: String, info: DeviceInfo, atWallMs: Long) { connected.add(peerId) }
            },
            clock = clock.mono, wallClock = { clock.wall }, timing = timing, log = { logs.add(it) },
        )
    }

    fun start() = engine.start(autoTick = false)

    /** 가짜 시계를 [ms]만큼 앞으로 보내며 매초 tick한다(비동기 수신이 따라올 시간을 약간 준다). */
    fun run(ms: Long, stepMs: Long = 1000) {
        var left = ms
        while (left > 0) {
            val s = minOf(stepMs, left)
            clock.advance(s); left -= s
            if (peerOnline) peer.presence()
            engine.tick()
            Thread.sleep(15)
        }
    }

    fun tickOnce() { engine.tick() }

    override fun close() { runCatching { engine.stop() }; mock.close() }
}

/** 조건이 참이 될 때까지 짧게 기다린다(비동기 SSE 수신). */
fun await(timeoutMs: Long = 20000, what: String = "condition", f: () -> Boolean) {
    val end = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < end) { if (f()) return; Thread.sleep(20) }
    check(f()) { "timeout waiting for $what" }
}
