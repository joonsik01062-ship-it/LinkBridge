package app.linkbridge.core

/**
 * 노트북에서 폰의 최근 사진·영상을 보고 가져가기(`MEDIA_REQ`/`MEDIA_RES`, 직접 연결 전용, features [FEATURE])의 요청 읽기와 답 만들기.
 * 사진·영상만 다룬다(아무 파일이나 열 수 있는 값은 받지 않는다). 파일 이름과 내용은 기록하지 않는다.
 */
object MediaBrowse {
    const val FEATURE = "media_browse"
    const val PAGE = 24
    const val MAX_PAGE = 999
    const val MAX_SEND = 20
    /** 작은 그림(base64) 글자 한도: 제어 프레임(64 KiB)에 들어가야 한다. */
    const val MAX_THUMB = 40_000

    data class Id(val video: Boolean, val n: Long) {
        override fun toString() = (if (video) "v" else "i") + n
    }

    sealed class Req {
        abstract val req: String
        data class List(override val req: String, val page: Int) : Req()
        data class Thumb(override val req: String, val id: Id) : Req()
        data class Send(override val req: String, val ids: kotlin.collections.List<Id>) : Req()
    }

    class Item(val id: Id, val name: String, val size: Long, val dateSec: Long)

    private val ID = Regex("[iv][0-9]{1,18}")
    private val REQ = Regex("[0-9a-zA-Z-]{1,64}")

    private fun id(j: Json?): Id? {
        val s = (j as? Json.Str)?.v ?: return null
        if (!ID.matches(s)) return null
        return Id(s[0] == 'v', s.substring(1).toLong())
    }

    /** 꼴이 다르면 null(답하지 않는다). */
    fun parse(body: ByteArray): Req? {
        val o = runCatching { Json.parse(body) }.getOrNull() as? Json.Obj ?: return null
        val req = (o["req"] as? Json.Str)?.v?.takeIf { REQ.matches(it) } ?: return null
        return when ((o["op"] as? Json.Str)?.v) {
            "list" -> {
                val page = (o["page"] as? Json.Num)?.asU64() ?: return null
                if (page > MAX_PAGE.toULong()) null else Req.List(req, page.toInt())
            }
            "thumb" -> id(o["id"])?.let { Req.Thumb(req, it) }
            "send" -> {
                val a = (o["ids"] as? Json.Arr)?.items ?: return null
                if (a.isEmpty() || a.size > MAX_SEND) return null
                val ids = a.map { id(it) ?: return null }.distinct()
                Req.Send(req, ids)
            }
            else -> null
        }
    }

    private fun head(req: String, status: String) = LinkedHashMap<String, Json>().apply { put("req", Json.Str(req)); put("status", Json.Str(status)) }

    fun result(req: String, status: String, sent: Int? = null): ByteArray {
        val m = head(req, status)
        if (sent != null) m["sent"] = Json.Num(sent.toString())
        return Json.Obj(m).toBytes()
    }

    fun list(req: String, items: kotlin.collections.List<Item>, more: Boolean, partial: Boolean): ByteArray {
        val m = head(req, "ok")
        m["items"] = Json.Arr(items.take(PAGE).map {
            Json.Obj(linkedMapOf("id" to Json.Str(it.id.toString()), "name" to Json.Str(it.name.take(120)), "size" to Json.Num(maxOf(0, it.size).toString()), "date" to Json.Num(maxOf(0, it.dateSec).toString())))
        })
        m["more"] = Json.Bool(more)
        m["partial"] = Json.Bool(partial)
        return Json.Obj(m).toBytes()
    }

    fun thumb(req: String, base64: String): ByteArray =
        if (base64.length > MAX_THUMB) result(req, "failed") else Json.Obj(head(req, "ok").apply { put("jpeg", Json.Str(base64)) }).toBytes()
}
