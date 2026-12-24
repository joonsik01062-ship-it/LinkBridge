package app.linkbridge.core

import java.util.concurrent.atomic.AtomicLong

/**
 * 과제 안전 금고 메시지(규격 2.11, 0x0B01~0x0B07)의 만들기·읽기. 화면·네트워크 없이 시험한다.
 * 폰이 상태를 묻고(STATUS_REQUEST), 노트북이 새 버전을 알리면(OFFER) 폰에 없는 것만 달라고(WANT) 하고, 노트북이 내용(DATA)을 준다.
 * 복원은 폰이 고른 버전의 내용을 보내고(RESTORE) 노트북이 `복원본` 폴더에 새 파일로 쓴 결과(RESTORE_RESULT)를 돌려준다.
 */
object VaultMessages {
    const val FEATURE = "vault"

    /** 큰 파일 청크 전송·노트북 로컬 보관소·고정 동기화. */
    const val FEATURE_BIG = "vault_big"

    /** 한 프레임에 통째로 담는 작은 파일의 상한(바이트): 제어 프레임 64 KiB 안에 base64로 들어가야 한다. */
    const val MAX_FILE = 40 * 1024

    /** 큰 파일 상한(바이트). 노트북이 [CHUNK] 바이트씩 나눠 보내고 청크마다 해시를 확인한다(이어받기 없이 재시도). */
    const val MAX_BIG = 20 * 1024 * 1024
    const val CHUNK = 32 * 1024

    private val counter = AtomicLong(System.currentTimeMillis() % 1_000_000)
    private fun n(v: Number) = Json.Num(v.toString())
    private fun obj(vararg p: Pair<String, Json>) = Json.Obj(linkedMapOf(*p))
    private fun str(o: Json.Obj, k: String): String? = (o[k] as? Json.Str)?.v
    private fun long(o: Json.Obj, k: String): Long? = (o[k] as? Json.Num)?.asU64()?.takeIf { it <= Long.MAX_VALUE.toULong() }?.toLong()
    private fun bool(o: Json.Obj, k: String): Boolean? = (o[k] as? Json.Bool)?.v

    fun newReq(): String = "v${counter.incrementAndGet()}"

    fun statusRequest(req: String, resync: Boolean = false): ByteArray = obj("req" to Json.Str(req), "resync" to Json.Bool(resync)).toBytes()

    /** 달라고 하는 파일: [rel]은 노트북이 알려 준 열쇠를 그대로 돌려준다(노트북이 자기 목록에서만 찾는다). */
    fun want(rel: String, sha: String, mtimeMs: Long = 0L): ByteArray {
        val o = linkedMapOf<String, Json>("rel" to Json.Str(rel), "sha" to Json.Str(sha))
        if (mtimeMs > 0) o["mtime_ms"] = Json.num(mtimeMs)
        return Json.Obj(o).toBytes()
    }

    /** 버전 고정·해제를 노트북 보관소에도 알린다(고정한 버전은 노트북 한도로 지워지지 않는다). */
    fun pin(rel: String, sha: String, mtimeMs: Long, pinned: Boolean): ByteArray {
        val o = linkedMapOf<String, Json>("rel" to Json.Str(rel), "sha" to Json.Str(sha), "pinned" to Json.Bool(pinned))
        if (mtimeMs > 0) o["mtime_ms"] = Json.num(mtimeMs)
        return Json.Obj(o).toBytes()
    }

    /** 내용 없이 (rel, sha)만 보내 노트북 보관소의 버전으로 복원(큰 파일). */
    fun restoreFromStore(req: String, name: String, rel: String, sha: String, mtimeMs: Long): ByteArray? {
        if (name.isBlank() || !validSha(sha) || rel.isEmpty()) return null
        val o = linkedMapOf<String, Json>("req" to Json.Str(req), "name" to Json.Str(name.take(200)), "rel" to Json.Str(rel), "sha" to Json.Str(sha))
        if (mtimeMs > 0) o["mtime_ms"] = Json.num(mtimeMs)
        return Json.Obj(o).toBytes()
    }

    /** 복원 요청. 내용이 [MAX_FILE]을 넘거나 [name]이 비었으면 null. */
    fun restore(req: String, name: String, data: ByteArray): ByteArray? {
        if (data.isEmpty() || data.size > MAX_FILE || name.isBlank()) return null
        return obj(
            "req" to Json.Str(req), "name" to Json.Str(name.take(200)), "sha" to Json.Str(VaultStore.sha256Hex(data)),
            "data" to Json.Str(java.util.Base64.getEncoder().encodeToString(data)),
        ).toBytes()
    }

    data class Status(val req: String, val enabled: Boolean, val ready: Boolean, val folder: String, val tracked: Int, val maxFile: Int, val restoreDir: String, val maxBig: Int = MAX_FILE, val store: Boolean = false)
    data class Offer(val rel: String, val sha: String, val size: Long, val mtimeMs: Long, val pinned: Boolean = false)

    /** 큰 파일의 한 조각(`idx`/`count`/`csha`). 작은 파일은 [idx]=0, [count]=1이다. */
    class Part(val rel: String, val sha: String, val size: Long, val mtimeMs: Long, val idx: Int, val count: Int, val bytes: ByteArray)
    data class Data(val rel: String, val sha: String, val size: Long, val mtimeMs: Long, val bytes: ByteArray)
    data class RestoreResult(val req: String, val status: String, val savedAs: String?, val message: String?)

    private val SHA = Regex("[0-9a-f]{64}")
    fun validSha(s: String) = SHA.matches(s)

    fun parseStatus(b: ByteArray): Status? = runCatching {
        val o = Json.parseObject(b)
        Status(
            str(o, "req").orEmpty(), bool(o, "enabled") ?: return null, bool(o, "ready") ?: return null, str(o, "folder").orEmpty(),
            long(o, "tracked")?.toInt() ?: 0, long(o, "max_file")?.toInt() ?: MAX_FILE, str(o, "restore_dir") ?: "복원본",
            long(o, "max_big")?.toInt()?.coerceIn(MAX_FILE, MAX_BIG) ?: MAX_FILE, bool(o, "store") ?: false,
        )
    }.getOrNull()

    fun parseOffer(b: ByteArray): Offer? = runCatching {
        val o = Json.parseObject(b)
        val rel = str(o, "rel")?.takeIf { it.isNotEmpty() && it.length <= 200 } ?: return null
        val sha = str(o, "sha")?.takeIf(::validSha) ?: return null
        Offer(rel, sha, long(o, "size") ?: return null, long(o, "mtime_ms") ?: 0L, bool(o, "pinned") ?: false)
    }.getOrNull()

    /** 내용의 해시가 알려 준 `sha`와 같고 크기가 맞아야만 돌려준다(전달 중 깨진 것은 버린다). */
    fun parseData(b: ByteArray): Data? = runCatching {
        val o = Json.parseObject(b)
        val rel = str(o, "rel")?.takeIf { it.isNotEmpty() && it.length <= 200 } ?: return null
        val sha = str(o, "sha")?.takeIf(::validSha) ?: return null
        val b64 = str(o, "data")?.takeIf { it.isNotEmpty() && it.length <= MAX_FILE * 4 / 3 + 8 } ?: return null
        val bytes = java.util.Base64.getDecoder().decode(b64)
        if (bytes.isEmpty() || bytes.size > MAX_FILE || VaultStore.sha256Hex(bytes) != sha) return null
        Data(rel, sha, bytes.size.toLong(), long(o, "mtime_ms") ?: 0L, bytes)
    }.getOrNull()

    /** 조각 하나를 읽는다. 조각 해시(`csha`)가 맞고 크기가 규칙([CHUNK] 이하, 전체 [MAX_BIG] 이하)에 맞아야 한다. 아니면 null. */
    fun parsePart(b: ByteArray): Part? = runCatching {
        val o = Json.parseObject(b)
        val rel = str(o, "rel")?.takeIf { it.isNotEmpty() && it.length <= 200 } ?: return null
        val sha = str(o, "sha")?.takeIf(::validSha) ?: return null
        val size = long(o, "size")?.takeIf { it in 1..MAX_BIG } ?: return null
        val b64 = str(o, "data")?.takeIf { it.isNotEmpty() && it.length <= CHUNK * 4 / 3 + 16 } ?: return null
        val bytes = java.util.Base64.getDecoder().decode(b64)
        val idx = (long(o, "idx") ?: 0L).toInt()
        val count = (long(o, "count") ?: 1L).toInt()
        if (count < 1 || idx !in 0 until count || bytes.isEmpty() || bytes.size > CHUNK) return null
        val csha = str(o, "csha")
        if (count > 1 && (csha == null || VaultStore.sha256Hex(bytes) != csha)) return null
        Part(rel, sha, size, long(o, "mtime_ms") ?: 0L, idx, count, bytes)
    }.getOrNull()

    fun parseRestoreResult(b: ByteArray): RestoreResult? = runCatching {
        val o = Json.parseObject(b)
        RestoreResult(str(o, "req") ?: return null, str(o, "status") ?: return null, str(o, "saved_as"), str(o, "message"))
    }.getOrNull()

    /** 복원 결과를 쉬운 말로. */
    fun restoreText(r: RestoreResult): String = when (r.status) {
        "ok" -> "복원했어요. 노트북의 지정 폴더 안 '${r.savedAs?.let { "복원본/$it" } ?: "복원본"}'에 새 파일로 저장됐어요. 원래 파일은 그대로예요."
        "no_answer" -> "노트북이 답하지 않아요. 같은 Wi-Fi에 연결돼 있는지 확인해 주세요."
        "gone" -> "노트북에 그 버전이 남아 있지 않아요(오래되어 지워졌을 수 있어요)."
        "no_link" -> "같은 Wi-Fi로 직접 연결된 노트북이 없어요(인터넷 중계로는 복원할 수 없어요)."
        "send_failed" -> "노트북으로 보내지 못했어요. 연결을 확인하고 다시 시도해 주세요."
        "disabled" -> "노트북에서 안전 금고가 꺼져 있어요. 노트북 앱 [도구 허용]의 '폰이 이 폴더의 버전을 보관·복원하도록 허용'을 켜 주세요."
        else -> ToolsBMessages.approvalText(r.status) ?: r.message ?: "복원하지 못했어요."
    }
}
