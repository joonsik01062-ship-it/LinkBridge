package app.linkbridge.core

import java.util.UUID

/**
 * 화면 나누기 메시지(규격 2.9, 0x0603~0x0607)의 만들기·읽기. 폰이 조종하는 쪽이다. 화면·네트워크 없이 시험한다.
 * 좌표는 모니터 작업 영역 기준 0~10000 정규화, 창 번호(`id`)는 10진수 문자열이다.
 */
object LayoutMessages {
    const val FEATURE = "layout"
    const val MAX_SLOTS = 12

    private fun n(v: Number) = Json.Num(v.toString())
    private fun obj(vararg p: Pair<String, Json>) = Json.Obj(linkedMapOf(*p))

    fun newRequestId(): String = UUID.randomUUID().toString()

    fun listRequest(requestId: String): ByteArray = obj("request_id" to Json.Str(requestId)).toBytes()

    /** [windowIds]는 [cells]와 같은 길이(비우는 칸은 null). */
    fun apply(requestId: String, monitor: Int, cells: List<Cell>, windowIds: List<String?>, minimizeRest: Boolean): ByteArray {
        require(cells.size == windowIds.size && cells.size in 1..MAX_SLOTS) { "칸 수가 맞지 않아요" }
        val slots = cells.mapIndexed { i, c ->
            obj("x" to n(c.x), "y" to n(c.y), "w" to n(c.w), "h" to n(c.h), "window_id" to (windowIds[i]?.let { Json.Str(it) } ?: Json.Null))
        }
        return obj(
            "request_id" to Json.Str(requestId), "monitor" to n(monitor), "slots" to Json.Arr(slots), "minimize_rest" to Json.Bool(minimizeRest),
        ).toBytes()
    }

    /** 창 하나를 앞으로 가져오거나(`focus`) 최소화한다(`minimize`). [windowId]는 방금 받은 창 목록의 번호여야 한다. */
    fun windowAction(requestId: String, windowId: String, action: String): ByteArray {
        require(action == ACTION_FOCUS || action == ACTION_MINIMIZE) { "모르는 동작" }
        return obj("request_id" to Json.Str(requestId), "action" to Json.Str(action), "window_id" to Json.Str(windowId)).toBytes()
    }
    const val ACTION_FOCUS = "focus"
    const val ACTION_MINIMIZE = "minimize"

    fun undo(requestId: String, undoId: String): ByteArray = obj("request_id" to Json.Str(requestId), "undo_id" to Json.Str(undoId)).toBytes()

    data class Monitor(val index: Int, val primary: Boolean, val w: Int, val h: Int)
    data class Win(val id: String, val title: String, val exe: String, val minimized: Boolean)
    data class ListReply(
        val requestId: String, val ok: Boolean, val error: String?,
        val monitors: List<Monitor>, val windows: List<Win>, val truncated: Boolean,
    )

    private fun int(o: Json.Obj, k: String): Int = (o[k] as? Json.Num)?.text?.toDoubleOrNull()?.toInt() ?: 0
    private fun str(o: Json.Obj, k: String): String? = (o[k] as? Json.Str)?.v
    private fun bool(o: Json.Obj, k: String): Boolean = (o[k] as? Json.Bool)?.v ?: false

    /** LAYOUT_LIST 읽기. 모양이 틀리면 null(모르는 필드는 무시). */
    fun parseList(body: ByteArray): ListReply? = runCatching {
        val o = Json.parseObject(body)
        val rid = str(o, "request_id") ?: return null
        val ok = (o["ok"] as? Json.Bool)?.v ?: return null
        if (!ok) return ListReply(rid, false, str(o, "error") ?: "unknown", emptyList(), emptyList(), false)
        val mons = (o["monitors"] as? Json.Arr)?.items?.mapNotNull { m ->
            (m as? Json.Obj)?.let { Monitor(int(it, "index"), bool(it, "primary"), int(it, "w"), int(it, "h")) }
        } ?: return null
        val wins = (o["windows"] as? Json.Arr)?.items?.mapNotNull { w ->
            (w as? Json.Obj)?.let { x -> str(x, "id")?.let { id -> Win(id, str(x, "title") ?: "", str(x, "exe") ?: "", bool(x, "minimized")) } }
        } ?: return null
        ListReply(rid, true, null, mons, wins, bool(o, "truncated"))
    }.getOrNull()

    data class Item(val slot: Int, val windowId: String?, val status: String, val reason: String?, val adjusted: Boolean)
    data class ResultReply(
        val requestId: String, val ok: Boolean, val error: String?, val kind: String,
        val placed: Int, val items: List<Item>, val adjusted: List<Int>, val minimized: List<String>, val minimizeFailed: Int,
        val undoId: String?, val restored: Int, val failed: Int,
    ) {
        val failedItems: List<Item> get() = items.filter { it.status == "failed" }
    }

    /** LAYOUT_RESULT 읽기. 모양이 틀리면 null. */
    fun parseResult(body: ByteArray): ResultReply? = runCatching {
        val o = Json.parseObject(body)
        val rid = str(o, "request_id") ?: return null
        val ok = (o["ok"] as? Json.Bool)?.v ?: return null
        val kind = str(o, "kind") ?: ""
        if (!ok) return ResultReply(rid, false, str(o, "error") ?: "unknown", kind, 0, emptyList(), emptyList(), emptyList(), 0, null, 0, 0)
        val items = (o["items"] as? Json.Arr)?.items?.mapNotNull { i ->
            (i as? Json.Obj)?.let { Item(int(it, "slot"), str(it, "window_id"), str(it, "status") ?: "", str(it, "reason"), bool(it, "adjusted")) }
        } ?: emptyList()
        val adjusted = (o["adjusted"] as? Json.Arr)?.items?.mapNotNull { (it as? Json.Num)?.text?.toDoubleOrNull()?.toInt() } ?: emptyList()
        val minimized = (o["minimized"] as? Json.Arr)?.items?.mapNotNull { (it as? Json.Str)?.v } ?: emptyList()
        ResultReply(rid, true, null, kind, int(o, "placed"), items, adjusted, minimized, int(o, "minimize_failed"), str(o, "undo_id"), int(o, "restored"), int(o, "failed"))
    }.getOrNull()
}
