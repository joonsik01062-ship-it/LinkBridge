package app.linkbridge.core

import java.io.File
import java.security.MessageDigest

/**
 * 폰 안에 쌓는 파일 버전 보관소(과제 안전 금고·실수 되돌리기 타임라인이 같이 쓴다). 순수 JVM이라 단위 시험이 된다.
 * 폴더 구조: `index.json`(버전 목록) + `blobs/<sha256>`(내용, 같은 내용은 한 번만). **노트북이 알려 준 경로(rel)는 이름표로만 쓰고 파일 경로로는 쓰지 않는다.**
 * 한도(넘으면 오래된 것부터, 고정한 버전은 제외): 파일마다 [MAX_PER_FILE]개, 전체 [MAX_VERSIONS]개·[MAX_BYTES]바이트. 고정은 [MAX_PINNED]개까지.
 */
class VaultStore(private val dir: File) {
    data class Version(val id: Long, val rel: String, val sha: String, val size: Long, val mtimeMs: Long, val receivedMs: Long, val pinned: Boolean)

    private val blobs = File(dir, "blobs")
    private val index = File(dir, "index.json")
    private var versions: MutableList<Version> = mutableListOf()
    private var nextId = 1L

    init { load() }

    @Synchronized fun all(): List<Version> = versions.sortedWith(ORDER).reversed()

    @Synchronized fun files(): List<String> = versions.map { it.rel }.distinct().sorted()

    @Synchronized fun versionsOf(rel: String): List<Version> = all().filter { it.rel == rel }

    @Synchronized fun hasSha(sha: String): Boolean = validSha(sha) && versions.any { it.sha == sha } && File(blobs, sha).isFile

    /** 같은 파일·같은 내용·같은 수정 시각의 버전이 이미 있는가(노트북이 다시 알려 줘도 다시 받지 않으려는 용도). */
    @Synchronized fun hasExact(rel: String, sha: String, mtimeMs: Long): Boolean =
        mtimeMs > 0 && versions.any { it.rel == rel && it.sha == sha && it.mtimeMs == mtimeMs } && File(blobs, sha).isFile

    /** 같은 파일의 가장 최근 버전 해시(이미 같은 내용이면 새로 저장하지 않으려는 용도). */
    @Synchronized fun latestSha(rel: String): String? = versions.filter { it.rel == rel }.maxWithOrNull(ORDER)?.sha

    /** 새 버전을 저장한다. 해시가 맞지 않거나 너무 크면 false. 같은 파일의 직전 버전과 내용이 같으면 저장하지 않고 false(중복). */
    @Synchronized fun add(rel: String, sha: String, mtimeMs: Long, data: ByteArray, nowMs: Long): Boolean {
        if (rel.isEmpty() || data.isEmpty() || data.size > VaultMessages.MAX_BIG || !validSha(sha) || sha256Hex(data) != sha) return false
        if (latestSha(rel) == sha || hasExact(rel, sha, mtimeMs)) return false
        blobs.mkdirs()
        val f = File(blobs, sha)
        if (!f.isFile) {
            val tmp = File(blobs, "$sha.tmp")
            tmp.writeBytes(data)
            if (!tmp.renameTo(f)) { tmp.delete(); return false }
        }
        versions.add(Version(nextId++, rel.take(200), sha, data.size.toLong(), mtimeMs, nowMs, false))
        prune()
        save()
        return true
    }

    /** 내용을 읽는다(읽을 때 해시를 다시 확인한다: 깨졌으면 null). */
    @Synchronized fun read(sha: String): ByteArray? {
        if (!validSha(sha)) return null
        val b = runCatching { File(blobs, sha).readBytes() }.getOrNull() ?: return null
        return b.takeIf { sha256Hex(it) == sha }
    }

    /** 고정(마감 직전 버전 등)을 켜거나 끈다. 고정은 [MAX_PINNED]개까지. */
    @Synchronized fun setPinned(id: Long, on: Boolean): Boolean {
        val i = versions.indexOfFirst { it.id == id }
        if (i < 0) return false
        if (on && versions.count { it.pinned } >= MAX_PINNED && !versions[i].pinned) return false
        versions[i] = versions[i].copy(pinned = on)
        save()
        return true
    }

    @Synchronized fun delete(id: Long) {
        versions.removeAll { it.id == id }
        prune()
        save()
    }

    @Synchronized fun clear() {
        versions.clear()
        prune()
        save()
    }

    @Synchronized fun totalBytes(): Long = versions.map { it.sha }.distinct().sumOf { sz -> versions.first { it.sha == sz }.size }

    private fun prune() {
        // 파일마다 오래된 것부터(고정 제외).
        for (rel in versions.map { it.rel }.distinct()) {
            val unpinned = versions.filter { it.rel == rel && !it.pinned }.sortedWith(ORDER)
            for (v in unpinned.dropLast(MAX_PER_FILE)) versions.remove(v)
        }
        fun oldestUnpinned() = versions.filter { !it.pinned }.minWithOrNull(ORDER)
        while (versions.size > MAX_VERSIONS || totalBytes() > MAX_BYTES) {
            val o = oldestUnpinned() ?: break
            versions.remove(o)
        }
        // 어디서도 안 쓰는 내용 파일 삭제.
        val used = versions.map { it.sha }.toSet()
        blobs.listFiles()?.forEach { if (it.name !in used) it.delete() }
    }

    private fun save() {
        dir.mkdirs()
        val arr = Json.Arr(versions.map {
            Json.Obj(linkedMapOf(
                "id" to Json.Num(it.id.toString()), "rel" to Json.Str(it.rel), "sha" to Json.Str(it.sha), "size" to Json.Num(it.size.toString()),
                "mtime" to Json.Num(it.mtimeMs.toString()), "recv" to Json.Num(it.receivedMs.toString()), "pin" to Json.Bool(it.pinned),
            ))
        })
        val tmp = File(dir, "index.json.tmp")
        tmp.writeBytes(Json.Obj(linkedMapOf("next" to Json.Num(nextId.toString()), "versions" to arr)).toBytes())
        if (!tmp.renameTo(index)) { index.delete(); tmp.renameTo(index) }
    }

    private fun load() {
        if (!index.isFile) return
        runCatching {
            val o = Json.parseObject(index.readBytes())
            nextId = ((o["next"] as? Json.Num)?.asU64()?.toLong() ?: 1L).coerceAtLeast(1)
            val list = (o["versions"] as? Json.Arr)?.items.orEmpty().mapNotNull { j ->
                val e = j as? Json.Obj ?: return@mapNotNull null
                fun l(k: String) = (e[k] as? Json.Num)?.asU64()?.toLong()
                val sha = (e["sha"] as? Json.Str)?.v?.takeIf(::validSha) ?: return@mapNotNull null
                Version(
                    l("id") ?: return@mapNotNull null, (e["rel"] as? Json.Str)?.v ?: return@mapNotNull null, sha, l("size") ?: 0L,
                    l("mtime") ?: 0L, l("recv") ?: 0L, (e["pin"] as? Json.Bool)?.v ?: false,
                )
            }
            versions = list.toMutableList()
            nextId = maxOf(nextId, (list.maxOfOrNull { it.id } ?: 0L) + 1)
        }
    }

    companion object {
        private val ORDER = compareBy<Version>({ it.receivedMs }, { it.id })
        const val MAX_PER_FILE = 30
        const val MAX_VERSIONS = 600
        const val MAX_BYTES = 300L * 1024 * 1024
        const val MAX_PINNED = 50
        private val SHA = Regex("[0-9a-f]{64}")
        fun validSha(s: String) = SHA.matches(s)
        fun sha256Hex(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

        /** 보기 좋은 시간 막대용: 같은 파일 두 버전의 줄 단위 달라진 부분 요약(추가·삭제 줄 수). 글 파일만 의미가 있다. */
        fun diffSummary(old: String, new: String): Pair<Int, Int> {
            val a = old.lines().groupingBy { it }.eachCount().toMutableMap()
            var added = 0
            for (l in new.lines()) {
                val c = a[l] ?: 0
                if (c > 0) a[l] = c - 1 else added++
            }
            return Pair(added, a.values.sum())
        }
    }
}
