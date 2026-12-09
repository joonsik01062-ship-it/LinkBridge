package app.linkbridge.core.link

import app.linkbridge.core.Bytes
import app.linkbridge.core.DeviceInfo
import app.linkbridge.core.EncryptedFileStore
import app.linkbridge.core.Frame
import app.linkbridge.core.Header
import app.linkbridge.core.Json
import app.linkbridge.core.Message
import app.linkbridge.core.MsgType
import app.linkbridge.core.PairChannel
import app.linkbridge.core.PairedDevice
import app.linkbridge.core.Platform
import app.linkbridge.core.RequestIdCounter
import app.linkbridge.core.SoftBox
import app.linkbridge.core.StoredPeer
import app.linkbridge.core.tls.LbIdentityFactory
import app.linkbridge.core.tls.LbTlsIdentity
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.createTempDirectory

/** 가짜 시계: 시험이 직접 흘린다. */
class FakeClock(start: Long = 1_000_000) : LinkClock {
    private val t = AtomicLong(start)
    override fun nowMs() = t.get()
    fun advance(ms: Long) { t.addAndGet(ms) }
}

/**
 * 가짜 시계 + "시계를 읽는 스레드를 붙잡는" 장치. 깊은 잠에서 깨는 경우처럼 **소켓에 답이 이미 와 있는 채로 시계가 한꺼번에 흐른** 상황을
 * 시간 맞추기 없이 만든다: [hold]로 세션 스레드가 시계를 읽다가 멈추게 하고, 그동안 답을 보내고 [advance]한 뒤 [release]한다.
 */
class GatedClock(start: Long = 1_000_000) : LinkClock {
    private val t = AtomicLong(start)
    @Volatile private var gate: java.util.concurrent.CountDownLatch? = null
    @Volatile private var entered: java.util.concurrent.CountDownLatch? = null
    override fun nowMs(): Long {
        val g = gate
        if (g != null) { entered?.countDown(); g.await() }
        return t.get()
    }
    fun advance(ms: Long) { t.addAndGet(ms) }

    /** 다음에 시계를 읽는 스레드가 붙잡힐 때까지 기다린다(10초). */
    fun hold() {
        val e = java.util.concurrent.CountDownLatch(1)
        entered = e
        gate = java.util.concurrent.CountDownLatch(1)
        check(e.await(10, java.util.concurrent.TimeUnit.SECONDS)) { "시계를 읽는 스레드가 없다" }
    }

    fun release() { gate?.countDown(); gate = null }
}

/** 평문 소켓 채널(TLS 없이 세션의 프레임 처리만 시험할 때). */
class PlainChannel(private val s: Socket, override val peerSpki: ByteArray = ByteArray(91)) : PairChannel {
    override val exporter: ByteArray = ByteArray(32)
    override val input: InputStream get() = s.getInputStream()
    override val output: OutputStream get() = s.getOutputStream()
    override fun setReadTimeout(ms: Int) { s.soTimeout = ms }
    override fun close() { runCatching { s.close() } }
}

/** 소켓 한 쌍(세션 쪽, 상대 쪽). */
fun socketPair(): Pair<Socket, Socket> {
    ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { ss ->
        val a = Socket("127.0.0.1", ss.localPort)
        val b = ss.accept()
        return a to b
    }
}

class RawFrame(val flags: Int, val type: Int, val rid: Long, val sender: ByteArray, val payload: ByteArray) {
    val isResponse: Boolean get() = (flags and Frame.FLAG_RESPONSE) != 0
    val msgType: MsgType? get() = MsgType.fromValue(type)
    fun json(): Json.Obj = Json.parseObject(payload)
    fun str(k: String): String? = (json()[k] as? Json.Str)?.v
    override fun toString() = "RawFrame(${msgType ?: type}, resp=$isResponse, rid=$rid)"
}

/** 시험용 상대: 프레임을 직접 만들어 보내고 읽는다. */
class Raw(val sock: Socket, val id: ByteArray = randomUuidBytes()) : AutoCloseable {
    /** 같은 기기 ID의 상대는 연결이 바뀌어도 request_id가 이어진다(영속 단조 카운터, 1.2). */
    private val counter = counters.getOrPut(app.linkbridge.core.uuidToString(id)) { AtomicLong(0) }
    val idString: String get() = app.linkbridge.core.uuidToString(id)

    fun send(
        type: MsgType, body: ByteArray = "{}".toByteArray(), response: Boolean = false, rid: Long? = null,
        sender: ByteArray = id, lengthOverride: Long? = null,
    ): Long {
        val r = rid ?: counter.incrementAndGet()
        val h = Header(if (response) Frame.FLAG_RESPONSE else 0, type.value, sender, r, lengthOverride ?: body.size.toLong())
        sock.getOutputStream().write(h.encode() + body)
        sock.getOutputStream().flush()
        return r
    }

    fun sendJson(type: MsgType, obj: Map<String, Json>, response: Boolean = false, rid: Long? = null) =
        send(type, Json.Obj(LinkedHashMap(obj)).toBytes(), response, rid)

    fun sendDeviceInfo(info: DeviceInfo = defaultInfo(idString)) = send(MsgType.DEVICE_INFO, Message.encode(info))

    fun sendRawBytes(b: ByteArray) { sock.getOutputStream().write(b); sock.getOutputStream().flush() }

    /** 프레임 하나. 시간 안에 안 오면 null, 연결이 닫혔으면 [Closed]. */
    fun read(timeoutMs: Int = 3000): RawFrame? {
        sock.soTimeout = timeoutMs
        val hdr = ByteArray(Frame.HEADER_LEN)
        try {
            if (!readFully(hdr)) throw Closed()
        } catch (e: SocketTimeoutException) {
            return null
        }
        val h = Header.decode(hdr)
        val body = ByteArray(h.length.toInt())
        sock.soTimeout = 3000
        if (!readFully(body)) throw Closed()
        return RawFrame(h.flags, h.msgType, h.requestId, h.senderId, body)
    }

    class Closed : Exception("연결이 닫힘")

    private fun readFully(b: ByteArray): Boolean {
        var p = 0
        while (p < b.size) {
            val n = try { sock.getInputStream().read(b, p, b.size - p) } catch (e: java.io.IOException) { if (e is SocketTimeoutException) throw e else return false }
            if (n < 0) return false
            p += n
        }
        return true
    }

    /** 다음 프레임이 [type]일 때까지 읽는다(다른 것은 건너뜀). */
    fun readUntil(type: MsgType, timeoutMs: Int = 3000): RawFrame {
        val end = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < end) {
            val f = read(200) ?: continue
            if (f.msgType == type) return f
        }
        throw AssertionError("$type 프레임을 받지 못함")
    }

    /** 상대가 연결을 닫을 때까지 읽는다(닫히면 true, 시간 초과면 false). */
    fun waitClosed(timeoutMs: Int = 3000): Boolean {
        val end = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < end) {
            try { read(200) } catch (e: Closed) { return true } catch (e: java.io.IOException) { return true }
        }
        return false
    }

    override fun close() { runCatching { sock.close() } }

    companion object {
        private val counters = java.util.concurrent.ConcurrentHashMap<String, AtomicLong>()
        fun randomUuidBytes(): ByteArray = Bytes.uuidToBytes(UUID.randomUUID().toString())
    }
}

fun defaultInfo(deviceId: String, name: String = "시험 노트북", appVersion: String = "0.1.0", protoMin: Long = 1, protoMax: Long = 1): DeviceInfo =
    LinkManager.deviceInfo(deviceId, name, Platform.WINDOWS, "11", appVersion).copy(protoMin = protoMin, protoMax = protoMax)

fun registeredPeer(id: String = UUID.randomUUID().toString(), name: String = "시험 노트북", epoch: Long = 1): PairedDevice =
    PairedDevice(id, name, Platform.WINDOWS, LbIdentityFactory.generateSoftware().spkiDer, 1_700_000_000_000L, epoch)

/** 시험용 저장소: 실제 [EncryptedFileStore](파일 + AES-GCM)를 임시 폴더에 둔다. */
class TestStore(val dir: File = createTempDirectory("lblink").toFile(), val box: SoftBox = SoftBox()) {
    val store = EncryptedFileStore(File(dir, "state.bin"), box)
    val deviceId: String = store.deviceId()
    fun add(d: PairedDevice) { store.save(StoredPeer(d, ByteArray(32) { it.toByte() })) }
    fun reopen() = EncryptedFileStore(File(dir, "state.bin"), box)
    fun counter(): RequestIdCounter = RequestIdCounter(0) { }
}

/** 조건이 될 때까지 기다린다(실제 시간 [timeoutMs]). */
fun waitUntil(timeoutMs: Long = 15000, what: String = "조건", cond: () -> Boolean) {
    val end = System.nanoTime() + timeoutMs * 1_000_000
    while (System.nanoTime() < end) {
        if (cond()) return
        Thread.sleep(10)
    }
    throw AssertionError("시간 안에 $what 이(가) 되지 않음")
}

fun obj(vararg p: Pair<String, Json>): Map<String, Json> = linkedMapOf(*p)
fun jstr(s: String) = Json.Str(s)

@Suppress("unused") private val keepImports: List<Any> = listOf(LbTlsIdentity::class)
