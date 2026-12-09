package app.linkbridge.core.relay

import app.linkbridge.core.Json
import app.linkbridge.core.SecretBox
import app.linkbridge.core.SecretBoxCorruptException
import java.io.File

/**
 * 중계의 로컬 저장: 접속 정보(이메일·비밀번호·웹 API 키)·설정·보낸 사람별 마지막으로 처리한 `(ke, request_id)`(재전송 방지, 규격 6.7).
 * 구현은 호출 스레드에 상관없이 안전해야 한다.
 */
interface RelayLocalStore {
    fun load(): RelaySettings
    fun save(s: RelaySettings)

    /**
     * 읽고-고치고-쓰기를 **한 덩어리로**(다른 스레드의 저장과 섞이지 않게) 한다. 필드 하나만 바꿀 때는 `save(load().copy())` 대신 이것을 쓴다:
     * 그러면 사이에 저장된 새 비밀번호를 옛 값으로 덮어쓰지 않는다. 새 설정을 돌려준다.
     */
    fun update(f: (RelaySettings) -> RelaySettings): RelaySettings

    /** [sender]에게서 마지막으로 처리한 `(key_epoch, request_id)`. 없으면 null. */
    fun lastSeen(sender: String): Pair<Long, ULong>?
    fun recordSeen(sender: String, keyEpoch: Long, requestId: ULong)
    fun forget(sender: String)

    /** 재전송 기록이 있는 보낸 사람(소문자 id). 등록이 지워진 기기의 기록을 정리하는 데 쓴다. */
    fun seenSenders(): Set<String>
}

/** 시험·기본값: 메모리에만 둔다. */
class MemoryRelayStore(private var settings: RelaySettings = RelaySettings()) : RelayLocalStore {
    private val seen = HashMap<String, Pair<Long, ULong>>()
    @Synchronized override fun load() = settings
    @Synchronized override fun save(s: RelaySettings) { settings = s }
    @Synchronized override fun update(f: (RelaySettings) -> RelaySettings): RelaySettings { settings = f(settings); return settings }
    @Synchronized override fun seenSenders(): Set<String> = seen.keys.toSet()
    @Synchronized override fun lastSeen(sender: String) = seen[sender.lowercase()]
    @Synchronized override fun recordSeen(sender: String, keyEpoch: Long, requestId: ULong) { seen[sender.lowercase()] = keyEpoch to requestId }
    @Synchronized override fun forget(sender: String) { seen.remove(sender.lowercase()) }
}

/**
 * 파일 전체를 [SecretBox](앱에서는 Android Keystore AES-GCM)로 감싸 저장한다. 비밀번호·키는 디스크에 평문으로 남지 않는다.
 * 파일을 못 열면(변조·키 없음) **빈 설정으로 시작**한다(사용자가 다시 입력). 일시 오류는 예외 그대로 올려 덮어쓰지 않는다.
 */
class EncryptedRelayStore(private val file: File, private val box: SecretBox) : RelayLocalStore {
    private var settings = RelaySettings()
    private val seen = LinkedHashMap<String, Pair<Long, ULong>>()
    private var loaded = false

    @Synchronized
    private fun ensureLoaded() {
        if (loaded) return
        if (file.exists()) {
            try {
                val o = Json.parseObject(box.open(file.readBytes()))
                settings = RelaySettings.fromJson(o["settings"] as? Json.Obj ?: Json.Obj(emptyMap()))
                (o["seen"] as? Json.Obj)?.map?.forEach { (k, v) ->
                    val a = v as? Json.Arr ?: return@forEach
                    val ke = (a.items.getOrNull(0) as? Json.Num)?.text?.toLongOrNull() ?: return@forEach
                    val rid = (a.items.getOrNull(1) as? Json.Str)?.v?.toULongOrNull() ?: return@forEach
                    seen[k] = ke to rid
                }
            } catch (e: SecretBoxCorruptException) {
                settings = RelaySettings()
                seen.clear()
                runCatching { file.renameTo(File(file.path + ".bad")) }
            } catch (e: app.linkbridge.core.FrameException) {
                settings = RelaySettings()
                seen.clear()
            }
        }
        loaded = true
    }

    @Synchronized private fun flush() {
        val seenJson = LinkedHashMap<String, Json>()
        for ((k, v) in seen) seenJson[k] = Json.Arr(listOf(Json.num(v.first), Json.Str(v.second.toString())))
        val plain = Json.Obj(linkedMapOf("settings" to settings.toJson(), "seen" to Json.Obj(seenJson))).toBytes()
        val tmp = File(file.path + ".tmp")
        tmp.writeBytes(box.seal(plain))
        if (!tmp.renameTo(file)) { file.delete(); check(tmp.renameTo(file)) { "rename" } }
    }

    @Synchronized override fun load(): RelaySettings { ensureLoaded(); return settings }
    @Synchronized override fun save(s: RelaySettings) { ensureLoaded(); settings = s; flush() }
    @Synchronized override fun update(f: (RelaySettings) -> RelaySettings): RelaySettings {
        ensureLoaded()
        val prev = settings
        val next = f(prev)
        settings = next
        try { flush() } catch (e: Exception) { settings = prev; throw e } // 저장에 실패하면 메모리도 되돌린다
        return next
    }
    @Synchronized override fun seenSenders(): Set<String> { ensureLoaded(); return seen.keys.toSet() }
    @Synchronized override fun lastSeen(sender: String): Pair<Long, ULong>? { ensureLoaded(); return seen[sender.lowercase()] }
    @Synchronized override fun recordSeen(sender: String, keyEpoch: Long, requestId: ULong) {
        ensureLoaded(); seen[sender.lowercase()] = keyEpoch to requestId; flush()
    }
    @Synchronized override fun forget(sender: String) { ensureLoaded(); if (seen.remove(sender.lowercase()) != null) flush() }
}
