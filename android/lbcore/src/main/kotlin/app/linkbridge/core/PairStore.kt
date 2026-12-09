package app.linkbridge.core

import app.linkbridge.core.link.AckOnlyPeer
import app.linkbridge.core.link.ConnectedMeta
import app.linkbridge.core.link.LinkStateStore
import app.linkbridge.core.link.MAX_SEEN_UNPAIR
import app.linkbridge.core.link.PendingUnpair
import app.linkbridge.core.link.ReceivedUnpair
import app.linkbridge.core.link.UNPAIR_RETENTION_MS
import java.io.File
import java.security.SecureRandom
import java.util.Base64

/** 등록(페어링)된 상대 기기. 중계 키는 담지 않는다(화면·로그에 새지 않도록 [StoredPeer]에만 있다). */
class PairedDevice(
    val deviceId: String,
    val name: String,
    val platform: Platform,
    /** 상대 공개키(SPKI DER). 공개 정보다. */
    val spki: ByteArray,
    val pairedAtMs: Long,
    val keyEpoch: Long,
) {
    val fingerprintHex: String get() = Pairing.fingerprintHex(spki)
}

/** 저장 단위. [relayKey]는 비밀이므로 `toString`에 넣지 않는다. */
class StoredPeer(val device: PairedDevice, val relayKey: ByteArray) {
    override fun toString() = "StoredPeer(${device.deviceId}, epoch=${device.keyEpoch})"
}

/** 저장소 쓰기·읽기 실패(디스크·키 문제). */
open class StoreException(msg: String, cause: Throwable? = null) : Exception(msg, cause)

/**
 * 저장 파일을 **일시적으로** 읽지 못했다(Keystore 일시 오류·IO 오류). 데이터는 그대로이고 잠시 뒤 다시 시도하면 된다.
 * 손상(AEAD 태그 불일치·키 없음)과 구별한다: 손상만 초기화하고, 이 오류에서는 절대 지우거나 덮어쓰지 않는다.
 */
class StoreUnavailableException(msg: String, cause: Throwable? = null) : StoreException(msg, cause)

/** 등록 기기 저장소 규약. 구현은 relay_key를 평문으로 디스크에 남기지 않아야 한다. */
interface PairStore {
    /** 등록 기기 목록(중계 키 없음). */
    fun list(): List<PairedDevice>

    fun find(deviceId: String): StoredPeer?

    /** 새로 저장하거나(같은 device_id면 교체) 실패하면 [StoreException]. 8대 상한은 호출 측이 본다. */
    fun save(peer: StoredPeer)

    /** 로컬에서만 삭제한다(UNPAIR 프레임 전송은 아직 없다). 지웠으면 true. */
    fun remove(deviceId: String): Boolean
}

/** 페어링 기기 수 상한(규격 4.7). */
const val MAX_PAIRED_DEVICES = 8

/** 4.8의 `key_epoch` 규칙. 받을 수 있으면 null, 거부면 사유 코드. */
object RelayKeyRules {
    fun check(stored: StoredPeer?, epoch: Long, key: ByteArray): ErrorCode? {
        if (epoch < 1) return ErrorCode.ERR_MALFORMED // 0은 무효(첫 값은 1)
        val cur = stored ?: return null
        return when {
            epoch < cur.device.keyEpoch -> ErrorCode.ERR_AUTH_FAILED
            epoch == cur.device.keyEpoch && !Bytes.constantTimeEquals(cur.relayKey, key) -> ErrorCode.ERR_AUTH_FAILED
            else -> null // 같은 epoch·같은 키는 재전송, 더 큰 epoch는 교체
        }
    }
}

/**
 * 영속 단조 request_id 카운터(규격 1.2): "1000개 앞까지 미리 예약해 저장". 재시작하면 예약분 뒤부터 쓴다(건너뜀 허용).
 * [persistReserved]는 새 예약 상한을 디스크에 저장한다(실패하면 예외 -> 호출 측이 연결을 중단).
 */
class RequestIdCounter(
    reservedUpTo: Long,
    /** 저장된 상태가 없을 때(최초·파일 소실) 시작값의 바닥으로 쓰는 시각(unix ms). X1: `max(저장값 + 1, 시각 ms)`. */
    nowMs: () -> Long = { 0L },
    private val persistReserved: (Long) -> Unit,
) {
    // 저장값이 0이면 상태가 없는 것이다. 그때만 시각(ms, 약 1.7e12)으로 올려 시작한다: 번호가 1부터 다시 시작해 상대의 재전송 방지에
    // 모두 버려지는 일을 막는다. 예약 상한(limit)은 저장값 그대로 두어 첫 next()가 새 상한을 먼저 저장하게 한다.
    private var cur = if (reservedUpTo == 0L) maxOf(0L, nowMs() - 1) else reservedUpTo
    private var limit = reservedUpTo

    @Synchronized
    fun next(): Long {
        if (cur + 1 > limit) {
            val newLimit = maxOf(cur, limit) + RESERVE
            persistReserved(newLimit) // 먼저 저장하고 나서 쓴다
            limit = newLimit
        }
        cur += 1
        return cur
    }

    companion object {
        const val RESERVE = 1000L
    }
}

/** 파일 전체를 감싸는 암호화(키는 구현이 보관: 앱은 Android Keystore AES-GCM). */
interface SecretBox {
    fun seal(plain: ByteArray): ByteArray

    /**
     * 변조·키 불일치(AEAD 태그 실패)나 키가 없어진 경우에만 [SecretBoxCorruptException]을 던진다.
     * Keystore 일시 오류 같은 그 밖의 예외는 그대로 올려 호출 측이 "일시 오류"로 다루게 한다.
     */
    fun open(blob: ByteArray): ByteArray
}

/** 암호문이 이 키로 열리지 않는다(변조·키 불일치·키 없음). 다시 시도해도 같다. */
class SecretBoxCorruptException(msg: String, cause: Throwable? = null) : Exception(msg, cause)

/**
 * 앱 전용 파일에 기기 ID·request_id 예약 상한·등록 기기(공개키와 중계 키)를 **통째로 암호화**해 저장한다.
 * 중계 키는 디스크에 평문으로 남지 않는다. 쓰기는 임시 파일 -> 이름 바꾸기로 원자적이다.
 * 파일이 **손상**됐으면(AEAD 태그 불일치·키 없음·형식 오류) 규격 1.2의 복원 정책에 따라 빈 상태로 시작하고 [wasReset]을 true로 한다
 * (옛 파일은 `.bad`로 옮겨 둔다). **일시 오류**(Keystore 일시 실패·IO 오류)는 초기화하지 않는다: 파일을 그대로 두고
 * 모든 호출이 [StoreUnavailableException]을 던지며, 다음 호출 때 다시 읽어 본다(쓰기도 막아 기존 데이터를 덮어쓰지 않는다).
 */
class EncryptedFileStore(private val file: File, private val box: SecretBox, private val clock: () -> Long = System::currentTimeMillis) :
    PairStore, LinkStateStore {
    private val peers = LinkedHashMap<String, StoredPeer>()
    private val pending = LinkedHashMap<String, PendingUnpair>() // unpair_id -> 보류
    private val seenUnpair = LinkedHashMap<String, Long>() // unpair_id -> 처음 본 시각
    private val ackOnly = LinkedHashMap<String, AckOnlyPeer>() // device_id -> ACK 전용(4.7-9)
    private val meta = HashMap<String, ConnectedMeta>() // device_id -> 마지막 연결
    private val metaFlushed = HashMap<String, Long>() // device_id -> 디스크에 쓴 시각
    private var deviceIdValue: String? = null
    private var reserved: Long = 0

    /** 시작할 때 저장 파일을 읽지 못해 목록을 비웠는지(화면에 알린다). */
    @Volatile
    var wasReset: Boolean = false
        private set

    private var loaded = false

    init {
        runCatching { ensureLoaded() } // 일시 오류면 첫 사용 때 다시 시도한다
    }

    /** 아직 못 읽었으면 읽는다. 일시 오류면 [StoreUnavailableException](상태는 그대로). */
    @Synchronized
    private fun ensureLoaded() {
        if (loaded) return
        if (!file.exists()) { loaded = true; return }
        val plain: ByteArray
        try {
            val blob = file.readBytes()
            if (blob.size < MAGIC.size || !blob.copyOf(MAGIC.size).contentEquals(MAGIC)) return reset()
            plain = box.open(blob.copyOfRange(MAGIC.size, blob.size))
        } catch (e: SecretBoxCorruptException) {
            return reset()
        } catch (e: java.io.IOException) {
            throw StoreUnavailableException("저장 파일을 읽지 못함(일시)", e)
        } catch (e: Exception) {
            throw StoreUnavailableException("보안 저장소 일시 오류", e)
        }
        try {
            parse(plain)
        } catch (e: Exception) {
            return reset() // 복호화는 됐는데 내용이 맞지 않음 = 손상
        }
        loaded = true
    }

    private fun reset() {
        peers.clear(); pending.clear(); seenUnpair.clear(); ackOnly.clear(); meta.clear(); metaFlushed.clear(); deviceIdValue = null; reserved = 0
        runCatching { file.renameTo(File(file.path + ".bad")) }
        wasReset = true
        loaded = true
    }

    /** 읽기 오류가 없는지 확인한다(화면이 시작할 때 부른다). 일시 오류면 [StoreUnavailableException]. */
    fun check() = ensureLoaded()

    private fun parse(plain: ByteArray) {
        val o = Json.parseObject(plain)
        if ((o["v"] as? Json.Num)?.asU64() != 1uL) throw StoreException("버전")
        deviceIdValue = (o["device_id"] as? Json.Str)?.v?.takeIf { uuidOrNull(it) != null }
        reserved = (o["req_reserved"] as? Json.Num)?.asU64()?.toLong() ?: 0
        for (p in (o["peers"] as? Json.Arr)?.items ?: emptyList()) {
            val po = p as? Json.Obj ?: throw StoreException("peer")
            val id = (po["device_id"] as? Json.Str)?.v ?: throw StoreException("id")
            if (uuidOrNull(id) == null) throw StoreException("id")
            val spki = Base64.getDecoder().decode((po["public_key"] as? Json.Str)?.v ?: throw StoreException("key"))
            if (!Pairing.isP256Spki(spki)) throw StoreException("spki")
            val key = Base64.getDecoder().decode((po["relay_key"] as? Json.Str)?.v ?: throw StoreException("rk"))
            if (key.size != 32) throw StoreException("rk")
            val platform = Platform.entries.firstOrNull { it.wire == (po["platform"] as? Json.Str)?.v } ?: throw StoreException("platform")
            peers[id.lowercase()] = StoredPeer(
                PairedDevice(
                    id.lowercase(), PeerName.display((po["name"] as? Json.Str)?.v ?: ""), platform, spki,
                    (po["paired_at"] as? Json.Num)?.asU64()?.toLong() ?: 0,
                    (po["key_epoch"] as? Json.Num)?.asU64()?.toLong() ?: 0,
                ),
                key,
            )
        }
        // 상시 연결 상태(없어도 된다: 이전 버전 파일은 이 키가 없다)
        for (p in (o["pending_unpair"] as? Json.Arr)?.items ?: emptyList()) {
            val po = p as? Json.Obj ?: throw StoreException("pending")
            val spki = Base64.getDecoder().decode((po["public_key"] as? Json.Str)?.v ?: throw StoreException("pkey"))
            val platform = Platform.entries.firstOrNull { it.wire == (po["platform"] as? Json.Str)?.v } ?: throw StoreException("pplatform")
            val uid = (po["unpair_id"] as? Json.Str)?.v ?: throw StoreException("pid")
            pending[uid] = PendingUnpair(
                uid, (po["device_id"] as? Json.Str)?.v?.lowercase() ?: throw StoreException("pdev"),
                PeerName.display((po["name"] as? Json.Str)?.v ?: ""), platform, spki,
                (po["key_epoch"] as? Json.Num)?.asU64()?.toLong() ?: 0, (po["created"] as? Json.Num)?.asU64()?.toLong() ?: 0,
                (po["last_addr"] as? Json.Str)?.v,
            )
        }
        for (p in (o["ack_only"] as? Json.Arr)?.items ?: emptyList()) {
            val po = p as? Json.Obj ?: throw StoreException("ackonly")
            val id = (po["device_id"] as? Json.Str)?.v?.lowercase() ?: throw StoreException("aoid")
            val spki = Base64.getDecoder().decode((po["public_key"] as? Json.Str)?.v ?: throw StoreException("aokey"))
            ackOnly[id] = AckOnlyPeer(id, spki, (po["unpair_id"] as? Json.Str)?.v ?: throw StoreException("aouid"), (po["created"] as? Json.Num)?.asU64()?.toLong() ?: 0)
        }
        for (p in (o["seen_unpair"] as? Json.Arr)?.items ?: emptyList()) {
            val po = p as? Json.Obj ?: throw StoreException("seen")
            seenUnpair[(po["id"] as? Json.Str)?.v ?: throw StoreException("sid")] = (po["t"] as? Json.Num)?.asU64()?.toLong() ?: 0
        }
        for (p in (o["peer_meta"] as? Json.Arr)?.items ?: emptyList()) {
            val po = p as? Json.Obj ?: throw StoreException("meta")
            val id = (po["device_id"] as? Json.Str)?.v?.lowercase() ?: throw StoreException("mid")
            meta[id] = ConnectedMeta((po["last_connected"] as? Json.Num)?.asU64()?.toLong() ?: 0, (po["app_version"] as? Json.Str)?.v, (po["last_addr"] as? Json.Str)?.v)
        }
    }

    private fun serialize(): ByteArray {
        val arr = peers.values.map { sp ->
            val d = sp.device
            Json.Obj(
                linkedMapOf(
                    "device_id" to Json.Str(d.deviceId),
                    "name" to Json.Str(d.name),
                    "platform" to Json.Str(d.platform.wire),
                    "public_key" to Json.Str(Base64.getEncoder().encodeToString(d.spki)),
                    "paired_at" to Json.num(d.pairedAtMs),
                    "key_epoch" to Json.num(d.keyEpoch),
                    "relay_key" to Json.Str(Base64.getEncoder().encodeToString(sp.relayKey)),
                ),
            )
        }
        val root = LinkedHashMap<String, Json>()
        root["v"] = Json.num(1L)
        deviceIdValue?.let { root["device_id"] = Json.Str(it) }
        root["req_reserved"] = Json.num(reserved)
        root["peers"] = Json.Arr(arr)
        root["pending_unpair"] = Json.Arr(
            pending.values.map { u ->
                Json.Obj(
                    linkedMapOf(
                        "unpair_id" to Json.Str(u.unpairId), "device_id" to Json.Str(u.deviceId), "name" to Json.Str(u.name),
                        "platform" to Json.Str(u.platform.wire), "public_key" to Json.Str(Base64.getEncoder().encodeToString(u.spki)),
                        "key_epoch" to Json.num(u.keyEpoch), "created" to Json.num(u.createdMs),
                    ).also { m -> u.lastAddr?.let { m["last_addr"] = Json.Str(it) } },
                )
            },
        )
        root["ack_only"] = Json.Arr(
            ackOnly.values.map { a ->
                Json.Obj(
                    linkedMapOf(
                        "device_id" to Json.Str(a.deviceId), "public_key" to Json.Str(Base64.getEncoder().encodeToString(a.spki)),
                        "unpair_id" to Json.Str(a.unpairId), "created" to Json.num(a.createdMs),
                    ),
                )
            },
        )
        root["seen_unpair"] = Json.Arr(seenUnpair.map { (id, t) -> Json.Obj(linkedMapOf("id" to Json.Str(id), "t" to Json.num(t))) })
        root["peer_meta"] = Json.Arr(
            meta.map { (id, m) ->
                val o = linkedMapOf<String, Json>("device_id" to Json.Str(id), "last_connected" to Json.num(m.lastConnectedMs))
                m.appVersion?.let { o["app_version"] = Json.Str(it) }
                m.lastAddr?.let { o["last_addr"] = Json.Str(it) }
                Json.Obj(o)
            },
        )
        return Json.Obj(root).toBytes()
    }

    /** 실패하면 [StoreException]. 메모리 상태는 쓰기 전에 바꾸지 않는다(호출부가 복구). */
    private fun flush() {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.path + ".tmp")
            tmp.writeBytes(MAGIC + box.seal(serialize()))
            if (!tmp.renameTo(file)) {
                // 일부 파일시스템은 덮어쓰기 이름 바꾸기를 못 한다.
                file.delete()
                if (!tmp.renameTo(file)) throw StoreException("저장 파일을 바꾸지 못함")
            }
        } catch (e: StoreException) {
            throw e
        } catch (e: Exception) {
            throw StoreException("저장 실패", e)
        }
    }

    /** 이 기기의 device_id(UUID v4). 없으면 만들어 저장한다. */
    @Synchronized
    fun deviceId(): String {
        ensureLoaded()
        deviceIdValue?.let { return it }
        val id = java.util.UUID.randomUUID().toString()
        val prev = deviceIdValue
        deviceIdValue = id
        try {
            flush()
        } catch (e: StoreException) {
            deviceIdValue = prev
            throw e
        }
        return id
    }

    private var counter: RequestIdCounter? = null

    /**
     * 이 저장소의 request_id 카운터(저장소당 하나). 여러 번 불러도 같은 객체를 돌려준다: 카운터가 둘이면 같은 예약 구간에서 같은
     * 번호를 두 번 쓸 수 있다. 예약 상한은 줄어들지 않는다(`max`).
     */
    @Synchronized
    fun requestIdCounter(): RequestIdCounter {
        ensureLoaded()
        counter?.let { return it }
        return RequestIdCounter(reserved, System::currentTimeMillis) { newLimit ->
            synchronized(this) {
                val prev = reserved
                reserved = maxOf(reserved, newLimit)
                try {
                    flush()
                } catch (e: StoreException) {
                    reserved = prev
                    throw e
                }
            }
        }.also { counter = it }
    }

    @Synchronized
    override fun list(): List<PairedDevice> {
        ensureLoaded()
        return peers.values.map { it.device }
    }

    @Synchronized
    override fun find(deviceId: String): StoredPeer? {
        ensureLoaded()
        return peers[deviceId.lowercase()]
    }

    @Synchronized
    override fun save(peer: StoredPeer) {
        ensureLoaded()
        val key = peer.device.deviceId.lowercase()
        val prev = peers[key]
        val prevPending = LinkedHashMap(pending)
        val prevAck = LinkedHashMap(ackOnly)
        peers[key] = peer
        pending.values.removeAll { it.deviceId == key } // 다시 등록했으면 예전 해제 알림은 필요 없다
        ackOnly.remove(key)
        try {
            flush()
        } catch (e: StoreException) {
            if (prev == null) peers.remove(key) else peers[key] = prev
            pending.clear(); pending.putAll(prevPending)
            ackOnly.clear(); ackOnly.putAll(prevAck)
            throw e
        }
    }

    @Synchronized
    override fun remove(deviceId: String): Boolean {
        ensureLoaded()
        val key = deviceId.lowercase()
        val prev = peers.remove(key) ?: return false
        try {
            flush()
        } catch (e: StoreException) {
            peers[key] = prev
            throw e
        }
        return true
    }

    // ───────────── 상시 연결 상태(LinkStateStore) ─────────────

    @Synchronized
    override fun pendingUnpairs(): List<PendingUnpair> {
        ensureLoaded()
        return pending.values.toList()
    }

    @Synchronized
    override fun ackOnlyPeers(): List<AckOnlyPeer> {
        ensureLoaded()
        return ackOnly.values.toList()
    }

    /** 메모리 상태를 되돌릴 수 있게 복사해 두고, 저장에 실패하면 되돌린다. */
    private inline fun <T> transactional(block: () -> T): T {
        val sp = LinkedHashMap(peers); val sn = LinkedHashMap(pending); val ss = LinkedHashMap(seenUnpair); val sa = LinkedHashMap(ackOnly)
        try {
            return block().also { flush() }
        } catch (e: Exception) {
            peers.clear(); peers.putAll(sp); pending.clear(); pending.putAll(sn); seenUnpair.clear(); seenUnpair.putAll(ss); ackOnly.clear(); ackOnly.putAll(sa)
            throw e
        }
    }

    @Synchronized
    override fun beginUnpair(deviceId: String, unpairId: String, nowMs: Long, lastAddr: String?): PendingUnpair? {
        ensureLoaded()
        val key = deviceId.lowercase()
        val sp = peers[key] ?: return null
        val d = sp.device
        val u = PendingUnpair(unpairId.lowercase(), key, d.name, d.platform, d.spki, d.keyEpoch, nowMs, lastAddr)
        return transactional {
            peers.remove(key)
            pending.values.removeAll { it.deviceId == key } // 같은 기기의 옛 보류는 새 것으로 바꾼다
            pending[u.unpairId] = u
            meta.remove(key)
            u
        }
    }

    @Synchronized
    override fun markUnpairDelivered(unpairId: String) {
        ensureLoaded()
        if (pending.remove(unpairId.lowercase()) != null) {
            runCatching { flush() } // 실패해도 보류가 남을 뿐이다(다음에 다시 ACK를 받으면 지워진다)
        }
    }

    @Synchronized
    override fun applyReceivedUnpair(peerDeviceId: String, unpairId: String, keyEpoch: Long, nowMs: Long): ReceivedUnpair {
        ensureLoaded()
        val id = unpairId.lowercase()
        val key = peerDeviceId.lowercase()
        return transactional {
            seenUnpair.values.removeAll { nowMs - it >= UNPAIR_RETENTION_MS }
            if (seenUnpair.containsKey(id)) return@transactional ReceivedUnpair.DUPLICATE_ACK_ONLY
            if (seenUnpair.size >= MAX_SEEN_UNPAIR) seenUnpair.entries.minByOrNull { it.value }?.let { seenUnpair.remove(it.key) }
            seenUnpair[id] = nowMs
            val cur = peers[key] ?: return@transactional ReceivedUnpair.NOT_REGISTERED
            if (keyEpoch < cur.device.keyEpoch) return@transactional ReceivedUnpair.STALE_ACK_ONLY
            peers.remove(key)
            meta.remove(key)
            ackOnly[key] = AckOnlyPeer(key, cur.device.spki, id, nowMs) // 4.7-9: 30일 동안 같은 UNPAIR 재전송에 ACK만 한다
            ReceivedUnpair.REMOVED
        }
    }

    @Synchronized
    override fun purgeExpired(nowMs: Long) {
        ensureLoaded()
        val a = pending.values.removeAll { nowMs - it.createdMs >= UNPAIR_RETENTION_MS }
        val b = seenUnpair.values.removeAll { nowMs - it >= UNPAIR_RETENTION_MS }
        val c = ackOnly.values.removeAll { nowMs - it.createdMs >= UNPAIR_RETENTION_MS }
        if (a || b || c) runCatching { flush() }
    }

    @Synchronized
    override fun recordConnected(deviceId: String, atMs: Long, appVersion: String?, lastAddr: String?) {
        ensureLoaded()
        val key = deviceId.lowercase()
        val prev = meta[key]
        val ver = appVersion ?: prev?.appVersion
        val addr = lastAddr ?: prev?.lastAddr
        meta[key] = ConnectedMeta(atMs, ver, addr)
        val flushedAt = metaFlushed[key]
        if (prev?.appVersion == ver && prev?.lastAddr == addr && flushedAt != null && atMs - flushedAt < 60_000) return
        if (runCatching { flush() }.isSuccess) metaFlushed[key] = atMs
    }

    @Synchronized
    override fun lastConnected(deviceId: String): ConnectedMeta? {
        ensureLoaded()
        return meta[deviceId.lowercase()]
    }

    /** 새로 등록하는 시각을 맞추기 위한 현재 시각(주입 가능). */
    fun now(): Long = clock()

    companion object {
        private val MAGIC = "LBS1".toByteArray(Charsets.US_ASCII)
        fun randomBytes(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }
    }
}
