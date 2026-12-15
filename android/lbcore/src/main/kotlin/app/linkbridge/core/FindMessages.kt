package app.linkbridge.core

import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong

/**
 * 내 자료 찾기·질문·화면 조준(규격 2.21): 0x1301 FIND_REQ/0x1302 FIND_RES, 0x1303 SNAP_REQ/0x1304 SNAP_RES, 노트북 -> 폰 덩어리 받기 0x1305 BLOB_REQ/0x1306 BLOB_RES.
 * 같은 Wi-Fi 직접 연결만(중계 금지). 폰은 파일 경로를 보내지 않고 결과 번호(`id`)만 보낸다. 모든 값은 노트북이 한 번 더 검사한다.
 */
object FindMessages {
    const val FEATURE_FIND = "find"
    const val FEATURE_ASK = "ask_docs"
    const val FEATURE_SNAP = "snap"
    const val MAX_QUERY = 200

    private val counter = AtomicLong(System.currentTimeMillis() % 1_000_000)
    fun newReq(): String = "f${counter.incrementAndGet()}"

    private fun obj(vararg p: Pair<String, Json>) = Json.Obj(linkedMapOf(*p))
    private fun s(v: String) = Json.Str(v)

    fun status(req: String): ByteArray = obj("req" to s(req), "op" to s("status")).toBytes()

    /** 파일 찾기. [kind]는 text·code·doc·sheet·slide·image·other 또는 null, [days]는 0이면 제한 없음, [tzMin]은 폰의 UTC 차이(분). 검색어가 비면 null. */
    fun search(req: String, q: String, kind: String?, days: Int, tzMin: Int): ByteArray? {
        val t = q.trim()
        if (t.codePointCount(0, t.length) > MAX_QUERY) return null
        if (t.isEmpty() && kind == null && days <= 0) return null
        val m = linkedMapOf<String, Json>("req" to s(req), "op" to s("search"), "q" to s(t), "tz" to Json.num(tzMin.coerceIn(-840, 840).toLong()))
        if (kind != null) m["kind"] = s(kind)
        if (days > 0) m["days"] = Json.num(days.coerceAtMost(3650).toLong())
        return Json.Obj(m).toBytes()
    }

    fun ask(req: String, q: String): ByteArray? {
        val t = q.trim()
        if (t.isEmpty() || t.codePointCount(0, t.length) > MAX_QUERY) return null
        return obj("req" to s(req), "op" to s("ask"), "q" to s(t), "limit" to Json.num(5)).toBytes()
    }

    fun open(req: String, id: Long): ByteArray = obj("req" to s(req), "op" to s("open"), "id" to Json.num(id)).toBytes()
    fun stage(req: String, id: Long): ByteArray = obj("req" to s(req), "op" to s("stage"), "id" to Json.num(id)).toBytes()

    class Found(val id: Long, val name: String, val rel: String, val kind: String, val size: Long, val mtimeMs: Long, val reason: String, val line: Int)
    class Passage(val id: Long, val name: String, val rel: String, val line: Int, val text: String)

    /** [status]가 `ok`면 성공. 그 밖: disabled·no_index·rate_limited·invalid·gone·blocked·too_large·failed·unsupported·busy(그리고 폰이 만드는 no_link·no_answer·send_failed). */
    class Result(
        val req: String, val status: String, val message: String?,
        val items: List<Found> = emptyList(), val passages: List<Passage> = emptyList(),
        val answer: String? = null, val note: String? = null, val whenLabel: String? = null,
        val blob: BlobInfo? = null, val files: Long? = null, val windows: List<SnapWindow> = emptyList(),
    ) { val ok get() = status == "ok" }

    class SnapWindow(val id: Long, val title: String, val exe: String, val w: Int, val h: Int)

    private fun str(o: Json.Obj, k: String) = (o[k] as? Json.Str)?.v
    private fun lng(o: Json.Obj, k: String) = (o[k] as? Json.Num)?.asU64()?.toLong()

    fun parse(body: ByteArray): Result? = runCatching {
        val o = Json.parseObject(body)
        val req = str(o, "req") ?: return null
        val status = str(o, "status") ?: return null
        val items = ((o["items"] as? Json.Arr)?.items ?: emptyList()).mapNotNull { j ->
            val f = j as? Json.Obj ?: return@mapNotNull null
            Found(lng(f, "id") ?: return@mapNotNull null, str(f, "name") ?: return@mapNotNull null, str(f, "rel") ?: "", str(f, "kind") ?: "other",
                lng(f, "size") ?: 0, lng(f, "mtime_ms") ?: 0, str(f, "reason") ?: "", (lng(f, "line") ?: 0).toInt())
        }
        val ps = ((o["passages"] as? Json.Arr)?.items ?: emptyList()).mapNotNull { j ->
            val f = j as? Json.Obj ?: return@mapNotNull null
            Passage(lng(f, "id") ?: return@mapNotNull null, str(f, "name") ?: return@mapNotNull null, str(f, "rel") ?: "", (lng(f, "line") ?: 0).toInt(), str(f, "text") ?: return@mapNotNull null)
        }
        val wins = ((o["windows"] as? Json.Arr)?.items ?: emptyList()).mapNotNull { j ->
            val f = j as? Json.Obj ?: return@mapNotNull null
            SnapWindow(lng(f, "id") ?: return@mapNotNull null, str(f, "title") ?: "", str(f, "exe") ?: "", (lng(f, "w") ?: 0).toInt(), (lng(f, "h") ?: 0).toInt())
        }
        val blob = if (str(o, "blob") != null && status == "ok") BlobInfo.from(o) else null
        Result(req, status, str(o, "message"), items, ps, str(o, "answer"), str(o, "note"), str(o, "when"), blob, lng(o, "files"), wins)
    }.getOrNull()

    /** 폰 화면에 보일 쉬운 말. */
    fun explain(r: Result): String = when (r.status) {
        "ok" -> r.message.orEmpty()
        "no_link" -> "같은 Wi-Fi로 노트북에 직접 연결돼 있어야 해요."
        "no_answer" -> "노트북이 답하지 않았어요. 연결을 확인해 주세요."
        "send_failed" -> "노트북으로 보내지 못했어요."
        "disabled" -> r.message ?: "노트북 앱에서 이 기능을 켜 주세요."
        else -> r.message ?: "처리하지 못했어요(${r.status})."
    }

    /** 폰이 보여 주는 크기(예: 1.2 MB). */
    fun sizeText(b: Long): String = when {
        b < 1024 -> "$b B"
        b < 1024 * 1024 -> "${b / 1024} KB"
        else -> "%.1f MB".format(b / 1024.0 / 1024.0)
    }

    fun kindLabel(k: String): String = when (k) {
        "text" -> "글"; "code" -> "코드"; "doc" -> "문서"; "sheet" -> "표"; "slide" -> "발표"; "image" -> "사진"; else -> "기타"
    }

    /** 파일 이름에서 폰에 저장할 이름(폴더 구분·제어 문자 제거). */
    fun safeFileName(raw: String, fallback: String = "file"): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
        val c = base.filter { !it.isISOControl() && it !in "<>:\"|?*" }.trim().trimStart('.').trimEnd('.', ' ')
        return if (c.isEmpty()) fallback else if (c.length > 80) c.take(80) else c
    }
}

/** 노트북이 올려 둔 덩어리(파일·사진)의 설명. */
class BlobInfo(val id: String, val name: String, val size: Int, val sha256: String, val mime: String, val chunk: Int) {
    companion object {
        const val MAX_SIZE = 16 * 1024 * 1024
        const val MAX_CHUNK = 32 * 1024
        fun from(o: Json.Obj): BlobInfo? {
            val id = (o["blob"] as? Json.Str)?.v ?: return null
            val size = (o["size"] as? Json.Num)?.asU64()?.toLong() ?: return null
            val sha = (o["sha256"] as? Json.Str)?.v ?: return null
            val chunk = (o["chunk"] as? Json.Num)?.asU64()?.toLong() ?: return null
            if (id.length !in 1..64 || size !in 1..MAX_SIZE || sha.length != 64 || chunk !in 1024..MAX_CHUNK) return null
            return BlobInfo(id, FindMessages.safeFileName((o["name"] as? Json.Str)?.v ?: "file"), size.toInt(), sha.lowercase(), (o["mime"] as? Json.Str)?.v ?: "application/octet-stream", chunk.toInt())
        }
    }
}

/** 덩어리 받기(0x1305/0x1306): 한 번에 한 조각, 순서대로, 끝나면 전체 해시와 크기로 확인한다. */
object BlobMessages {
    private fun obj(vararg p: Pair<String, Json>) = Json.Obj(linkedMapOf(*p))
    fun pull(req: String, blob: String, off: Int): ByteArray = obj("req" to Json.Str(req), "blob" to Json.Str(blob), "off" to Json.num(off.toLong())).toBytes()
    fun drop(req: String, blob: String): ByteArray = obj("req" to Json.Str(req), "blob" to Json.Str(blob), "drop" to Json.Bool(true)).toBytes()

    class Chunk(val req: String, val status: String, val off: Int, val data: ByteArray, val done: Boolean, val size: Int)

    fun parseChunk(body: ByteArray): Chunk? = runCatching {
        val o = Json.parseObject(body)
        val req = (o["req"] as? Json.Str)?.v ?: return null
        val st = (o["status"] as? Json.Str)?.v ?: return null
        if (st != "ok") return Chunk(req, st, 0, ByteArray(0), false, 0)
        val data = (o["data"] as? Json.Str)?.v?.let { Base64.getDecoder().decode(it) } // 없으면 drop 응답
        Chunk(req, st, (o["off"] as? Json.Num)?.asU64()?.toLong()?.toInt() ?: 0, data ?: ByteArray(0), (o["done"] as? Json.Bool)?.v ?: (data == null), (o["size"] as? Json.Num)?.asU64()?.toLong()?.toInt() ?: 0)
    }.getOrNull()
}

/** 덩어리 조각 조립. 조각은 반드시 요청한 위치·크기여야 하고, 끝에서 전체 크기와 SHA-256이 맞아야 한다. */
class BlobAssembler(val info: BlobInfo) {
    private val buf = java.io.ByteArrayOutputStream()
    val received: Int get() = buf.size()
    val done: Boolean get() = received == info.size

    /** 다음에 요청할 위치. */
    fun nextOffset(): Int = received

    sealed class Step {
        object More : Step()
        class Complete(val bytes: ByteArray) : Step()
        class Fail(val why: String) : Step()
    }

    fun accept(c: BlobMessages.Chunk): Step {
        if (c.status != "ok") return Step.Fail(if (c.status == "gone") "노트북에서 파일이 사라졌어요. 다시 받아 주세요." else "받지 못했어요(${c.status}).")
        if (c.off != received) return Step.Fail("조각 순서가 맞지 않아요.")
        val expect = minOf(info.chunk, info.size - received)
        if (c.data.size != expect || c.data.isEmpty()) return Step.Fail("조각 크기가 맞지 않아요.")
        if (c.size != info.size) return Step.Fail("파일 크기가 달라요.")
        buf.write(c.data)
        if (received < info.size) return Step.More
        if (!c.done) return Step.Fail("끝 표시가 맞지 않아요.")
        val bytes = buf.toByteArray()
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return if (sha == info.sha256) Step.Complete(bytes) else Step.Fail("받은 파일이 깨졌어요(해시 불일치). 다시 받아 주세요.")
    }
}

/** 화면 조준 요청(0x1303)과 영역 계산. 영역은 창·화면에 대한 1000분율이다. */
object SnapMessages {
    private fun obj(vararg p: Pair<String, Json>) = Json.Obj(linkedMapOf(*p))
    private fun s(v: String) = Json.Str(v)

    /** 영역(1000분율). 전체는 (0,0,1000,1000). */
    class Region(val x: Int, val y: Int, val w: Int, val h: Int) {
        companion object {
            val FULL = Region(0, 0, 1000, 1000)

            /** 화면에서 끌어 고른 두 점(0.0~1.0)으로. 순서가 거꾸로여도 된다. 너무 작으면(1% 미만) null. */
            fun fromFractions(ax: Double, ay: Double, bx: Double, by: Double): Region? {
                fun c(v: Double) = (v.coerceIn(0.0, 1.0) * 1000).toInt()
                val x0 = minOf(c(ax), c(bx)); val x1 = maxOf(c(ax), c(bx))
                val y0 = minOf(c(ay), c(by)); val y1 = maxOf(c(ay), c(by))
                if (x1 - x0 < 10 || y1 - y0 < 10) return null
                return Region(x0, y0, x1 - x0, y1 - y0)
            }
        }
    }

    fun list(req: String): ByteArray = obj("req" to s(req), "op" to s("list")).toBytes()

    /** [windowId]가 null이면 전체 화면. */
    fun shot(req: String, windowId: Long?, region: Region): ByteArray {
        val m = linkedMapOf<String, Json>("req" to s(req), "op" to s("shot"), "target" to s(if (windowId == null) "screen" else "window"))
        if (windowId != null) m["id"] = Json.num(windowId)
        if (region != Region.FULL) m["region"] = obj("x" to Json.num(region.x.toLong()), "y" to Json.num(region.y.toLong()), "w" to Json.num(region.w.toLong()), "h" to Json.num(region.h.toLong()))
        return Json.Obj(m).toBytes()
    }
}

/** 자주 찾는 검색 버튼(최대 8개, 중복 없이 맨 앞에). 저장·읽기는 호출 쪽이 한 줄 글로 한다(줄바꿈 구분). */
object SavedQueries {
    const val MAX = 8
    fun add(list: List<String>, q: String): List<String> {
        val t = q.trim().replace('\n', ' ')
        if (t.isEmpty() || t.length > FindMessages.MAX_QUERY) return list
        return (listOf(t) + list.filter { it != t }).take(MAX)
    }
    fun remove(list: List<String>, q: String): List<String> = list.filter { it != q }
    fun encode(list: List<String>): String = list.joinToString("\n")
    fun decode(s: String?): List<String> = s.orEmpty().split('\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX)
}
