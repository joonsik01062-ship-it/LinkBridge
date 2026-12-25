package app.linkbridge.core

/**
 * 안전 금고 관리(규격 2.31, 0x1411/0x1412, features `vault_admin`): 노트북 보관소의 현황·삭제·무결성 검사.
 * 순서·한도 같은 판단은 노트북이 하고, 폰은 요청을 만들고 결과를 쉬운 말과 숫자로 보여 준다.
 */
object VaultAdmin {
    const val FEATURE = "vault_admin"
    private fun obj(vararg p: Pair<String, Json>) = Json.Obj(linkedMapOf(*p))
    private fun s(v: String) = Json.Str(v)
    private fun str(o: Json.Obj, k: String) = (o[k] as? Json.Str)?.v
    private fun long(o: Json.Obj, k: String) = (o[k] as? Json.Num)?.asU64()?.toLong()

    fun list(req: String) = obj("req" to s(req), "op" to s("list")).toBytes()
    fun versions(req: String, rel: String) = obj("req" to s(req), "op" to s("versions"), "rel" to s(rel)).toBytes()
    fun verify(req: String) = obj("req" to s(req), "op" to s("verify")).toBytes()
    fun deleteVersion(req: String, rel: String, sha: String, mtimeMs: Long): ByteArray? {
        if (rel.isEmpty() || !VaultMessages.validSha(sha)) return null
        val m = linkedMapOf<String, Json>("req" to s(req), "op" to s("delete_version"), "rel" to s(rel), "sha" to s(sha))
        if (mtimeMs > 0) m["mtime_ms"] = Json.num(mtimeMs)
        return Json.Obj(m).toBytes()
    }
    /** 파일 하나, 또는 [folder]가 true면 그 폴더 밑의 모든 파일(이름 끝에 `/`를 붙여 보낸다). */
    fun deleteRel(req: String, rel: String, folder: Boolean): ByteArray? {
        val r = if (folder && !rel.endsWith("/")) "$rel/" else rel
        if (r.isEmpty() || r.contains("..") || r.contains('\\')) return null
        return obj("req" to s(req), "op" to s("delete_rel"), "rel" to s(r)).toBytes()
    }

    data class FileRow(val rel: String, val versions: Int, val pinned: Int, val catchup: Int, val bytes: Long, val latestMtimeMs: Long)
    data class Limits(val perFile: Int, val versions: Int, val bytes: Long, val pinned: Int, val oneFile: Long)
    data class Overview(val files: List<FileRow>, val versions: Int, val bytes: Long, val encrypted: Boolean, val catchup: Int, val limits: Limits)
    data class VersionRow(val sha: String, val size: Long, val mtimeMs: Long, val pinned: Boolean, val origin: String)
    data class Result(val status: String, val message: String?, val deleted: Int, val keptPinned: Int, val checked: Int, val bad: Int)

    fun parseOverview(b: ByteArray): Overview? = runCatching {
        val o = Json.parseObject(b)
        if (str(o, "status") != "ok") return null
        val lim = o["limits"] as Json.Obj
        val files = (o["files"] as Json.Arr).items.map { f ->
            f as Json.Obj
            FileRow(str(f, "rel")!!, long(f, "versions")!!.toInt(), long(f, "pinned")!!.toInt(), long(f, "catchup")!!.toInt(), long(f, "bytes")!!, long(f, "latest_mtime_ms") ?: 0)
        }
        Overview(
            files, long(o, "versions")!!.toInt(), long(o, "bytes")!!, (o["encrypted"] as? Json.Bool)?.v ?: false, long(o, "catchup")?.toInt() ?: 0,
            Limits(long(lim, "per_file")!!.toInt(), long(lim, "versions")!!.toInt(), long(lim, "bytes")!!, long(lim, "pinned")!!.toInt(), long(lim, "one") ?: 0),
        )
    }.getOrNull()

    fun parseVersions(b: ByteArray): List<VersionRow>? = runCatching {
        val o = Json.parseObject(b)
        if (str(o, "status") != "ok") return null
        (o["items"] as Json.Arr).items.map { v ->
            v as Json.Obj
            VersionRow(str(v, "sha")!!, long(v, "size")!!, long(v, "mtime_ms") ?: 0, (v["pinned"] as? Json.Bool)?.v ?: false, str(v, "origin") ?: "live")
        }
    }.getOrNull()

    fun parseResult(b: ByteArray): Result? = runCatching {
        val o = Json.parseObject(b)
        Result(str(o, "status") ?: return null, str(o, "message"), long(o, "deleted")?.toInt() ?: 0, long(o, "kept_pinned")?.toInt() ?: 0, long(o, "checked")?.toInt() ?: 0, long(o, "bad")?.toInt() ?: 0)
    }.getOrNull()

    private fun size(n: Long): String = when {
        n >= 1L shl 30 -> "%.1f GB".format(n / (1024.0 * 1024 * 1024))
        n >= 1L shl 20 -> "${n shr 20} MB"
        else -> "${n shr 10} KB"
    }

    /** 보관 한도를 숫자로 풀어 쓴 줄들(설정 화면의 "보관 규칙"). */
    fun retentionLines(o: Overview): List<String> = listOf(
        "파일마다 최근 ${o.limits.perFile}개 버전까지 보관(고정한 버전은 따로, 최대 ${o.limits.pinned}개).",
        "전체 ${o.limits.versions}개·${size(o.limits.bytes)}까지. 넘으면 오래된 것부터 지워요(방금 보관한 것과 고정한 것은 남겨요).",
        "지금 ${o.versions}개·${size(o.bytes)} 보관 중(${(o.bytes * 100 / o.limits.bytes.coerceAtLeast(1)).coerceAtMost(100)}% 사용). " + if (o.encrypted) "내용은 암호화돼 있어요." else "내용이 암호화돼 있지 않아요.",
        "파일 하나는 ${size(o.limits.oneFile)}까지 보관해요(20 MB 넘는 파일은 노트북에만 보관하고 노트북에서 복원해요).",
    )

    fun originText(origin: String) = when (origin) {
        "catchup" -> "앱이 꺼진 동안 바뀐 것을 켠 뒤에 발견해 보관(중간 저장본은 없어요)"
        "baseline" -> "처음 본 시점의 내용"
        else -> "변경 때 보관"
    }

    fun easy(r: Result): String = when (r.status) {
        "ok" -> if (r.checked > 0) "검사했어요: ${r.checked}개 중 깨진 것 ${r.bad}개." else if (r.deleted > 0 || r.keptPinned > 0) "${r.deleted}개를 지웠어요." + (if (r.keptPinned > 0) " 고정한 ${r.keptPinned}개는 남겼어요." else "") else "처리했어요."
        "pinned" -> "고정한 버전은 먼저 고정을 풀어야 지울 수 있어요."
        "disabled" -> "노트북에서 과제 금고가 꺼져 있어요. 노트북 앱 [도구 허용]의 '폰이 이 폴더의 버전을 보관·복원하도록 허용'을 켜 주세요."
        "no_store" -> r.message ?: "노트북 버전 보관소가 꺼져 있어요."
        "denied", "denied_by_phone" -> "승인하지 않아서 지우지 않았어요."
        "rate" -> "잠시 후에 다시 해 주세요."
        else -> r.message ?: "처리하지 못했어요(${r.status})."
    }
}
