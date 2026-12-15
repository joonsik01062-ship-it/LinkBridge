package app.linkbridge.core

import java.util.concurrent.atomic.AtomicLong

/**
 * 과제 안전 금고 메시지(규격 2.11, 0x0B01~0x0B07)의 만들기·읽기. 화면·네트워크 없이 시험한다.
 * 폰이 상태를 묻고(STATUS_REQUEST), 노트북이 새 버전을 알리면(OFFER) 폰에 없는 것만 달라고(WANT) 하고, 노트북이 내용(DATA)을 준다.
 * 복원은 폰이 고른 버전의 내용을 보내고(RESTORE) 노트북이 `복원본` 폴더에 새 파일로 쓴 결과(RESTORE_RESULT)를 돌려준다.
 */
object VaultMessages {
    const val FEATURE = "vault"
    /** 한 파일 상한(바이트): 제어 프레임 64 KiB 안에 base64로 들어가야 한다. 노트북도 같은 값으로 검사한다. */
    const val MAX_FILE = 40 * 1024

    private val counter = AtomicLong(System.currentTimeMillis() % 1_000_000)
    private fun n(v: Number) = Json.Num(v.toString())
    private fun obj(vararg p: Pair<String, Json>) = Json.Obj(linkedMapOf(*p))
    private fun str(o: Json.Obj, k: String): String? = (o[k] as? Json.Str)?.v
    private fun long(o: Json.Obj, k: String): Long? = (o[k] as? Json.Num)?.asU64()?.takeIf { it <= Long.MAX_VALUE.toULong() }?.toLong()
    private fun bool(o: Json.Obj, k: String): Boolean? = (o[k] as? Json.Bool)?.v

    fun newReq(): String = "v${counter.incrementAndGet()}"

    fun statusRequest(req: String, resync: Boolean = false): ByteArray = obj("req" to Json.Str(req), "resync" to Json.Bool(resync)).toBytes()

    /** 달라고 하는 파일: [rel]은 노트북이 알려 준 열쇠를 그대로 돌려준다(노트북이 자기 목록에서만 찾는다). */
    fun want(rel: String, sha: String): ByteArray = obj("rel" to Json.Str(rel), "sha" to Json.Str(sha)).toBytes()

    /** 복원 요청. 내용이 [MAX_FILE]을 넘거나 [name]이 비었으면 null. */
    fun restore(req: String, name: String, data: ByteArray): ByteArray? {
        if (data.isEmpty() || data.size > MAX_FILE || name.isBlank()) return null
        return obj(
            "req" to Json.Str(req), "name" to Json.Str(name.take(200)), "sha" to Json.Str(VaultStore.sha256Hex(data)),
            "data" to Json.Str(java.util.Base64.getEncoder().encodeToString(data)),
        ).toBytes()
    }

    data class Status(val req: String, val enabled: Boolean, val ready: Boolean, val folder: String, val tracked: Int, val maxFile: Int, val restoreDir: String)
    data class Offer(val rel: String, val sha: String, val size: Long, val mtimeMs: Long)
    data class Data(val rel: String, val sha: String, val size: Long, val mtimeMs: Long, val bytes: ByteArray)
    data class RestoreResult(val req: String, val status: String, val savedAs: String?, val message: String?)

    private val SHA = Regex("[0-9a-f]{64}")
    fun validSha(s: String) = SHA.matches(s)

    fun parseStatus(b: ByteArray): Status? = runCatching {
        val o = Json.parseObject(b)
        Status(
            str(o, "req").orEmpty(), bool(o, "enabled") ?: return null, bool(o, "ready") ?: return null, str(o, "folder").orEmpty(),
            long(o, "tracked")?.toInt() ?: 0, long(o, "max_file")?.toInt() ?: MAX_FILE, str(o, "restore_dir") ?: "복원본",
        )
    }.getOrNull()

    fun parseOffer(b: ByteArray): Offer? = runCatching {
        val o = Json.parseObject(b)
        val rel = str(o, "rel")?.takeIf { it.isNotEmpty() && it.length <= 200 } ?: return null
        val sha = str(o, "sha")?.takeIf(::validSha) ?: return null
        Offer(rel, sha, long(o, "size") ?: return null, long(o, "mtime_ms") ?: 0L)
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

    fun parseRestoreResult(b: ByteArray): RestoreResult? = runCatching {
        val o = Json.parseObject(b)
        RestoreResult(str(o, "req") ?: return null, str(o, "status") ?: return null, str(o, "saved_as"), str(o, "message"))
    }.getOrNull()

    /** 복원 결과를 쉬운 말로. */
    fun restoreText(r: RestoreResult): String = when (r.status) {
        "ok" -> "복원했어요. 노트북의 지정 폴더 안 '${r.savedAs?.let { "복원본/$it" } ?: "복원본"}'에 새 파일로 저장됐어요. 원래 파일은 그대로예요."
        "no_answer" -> "노트북이 답하지 않아요. 같은 Wi-Fi에 연결돼 있는지 확인해 주세요."
        "no_link" -> "같은 Wi-Fi로 직접 연결된 노트북이 없어요(인터넷 중계로는 복원할 수 없어요)."
        "send_failed" -> "노트북으로 보내지 못했어요. 연결을 확인하고 다시 시도해 주세요."
        else -> ToolsBMessages.approvalText(r.status) ?: r.message ?: "복원하지 못했어요."
    }
}
