package app.linkbridge.core

import java.util.UUID

/**
 * 화면 나누기 메시지(규격 2.9, 0x0603~0x0607)의 만들기·읽기. 폰이 조종하는 쪽이다. 화면·네트워크 없이 시험한다.
 * 좌표는 모니터 작업 영역 기준 0~10000 정규화, 창 번호(`id`)는 10진수 문자열이다.
 */
object LayoutMessages {
    /** 노트북이 돌려준 오류 코드를 쉬운 한국어로(창 목록 화면용). 알 수 없는 코드도 영어 코드를 그대로 보이지 않는다. */
    fun easyError(code: String?): String = when (code) {
        "disabled" -> "노트북 앱 [조종 허용]에서 '폰이 화면 보기·조작 허용'을 켜 주세요."
        "unsupported" -> "이 노트북은 창 목록·창 조작을 지원하지 않아요(Windows 노트북만 돼요)."
        "list_first" -> "목록이 오래됐어요. 새로고침 후 다시 눌러 주세요."
        "rate_limited" -> "요청이 너무 잦아요. 잠시 뒤 다시 해 주세요."
        "busy" -> "노트북이 다른 창 작업을 하는 중이에요. 잠시 뒤 다시 해 주세요."
        "invalid", "out_of_range" -> "요청이 올바르지 않아요. 목록을 새로고침해 주세요."
        "bad_monitor" -> "그 모니터를 찾지 못했어요. 목록을 새로고침해 주세요."
        null, "" -> "노트북이 요청을 처리하지 못했어요."
        else -> "노트북이 요청을 처리하지 못했어요. 잠시 뒤 다시 해 주세요."
    }

    const val FEATURE = "layout"
    /** 창 목록에 창 위치(`rect`)·`screen`·모니터 x,y 가 실린다(홀로그램 창·지휘봉 가리킨 창 찾기). 옛 노트북 앱은 이 이름을 광고하지 않는다. */
    const val FEATURE_RECT = "layout_rect"
    /** 창 동작 `close`(정중한 닫기 요청)를 받는다. 옛 노트북 앱은 광고하지 않는다. */
    const val FEATURE_CLOSE = "layout_close"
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
        require(action == ACTION_FOCUS || action == ACTION_MINIMIZE || action == ACTION_CLOSE) { "모르는 동작" }
        return obj("request_id" to Json.Str(requestId), "action" to Json.Str(action), "window_id" to Json.Str(windowId)).toBytes()
    }
    const val ACTION_FOCUS = "focus"
    const val ACTION_MINIMIZE = "minimize"
    /** 창에 닫아 달라고 요청한다(저장 안 한 내용은 그 프로그램이 직접 묻는다). 노트북이 `layout_close` 를 광고할 때만 보낸다. */
    const val ACTION_CLOSE = "close"

    fun undo(requestId: String, undoId: String): ByteArray = obj("request_id" to Json.Str(requestId), "undo_id" to Json.Str(undoId)).toBytes()

    /** [x]·[y] 는 작업 영역의 왼쪽·위(가상 데스크톱 픽셀, 옛 노트북은 0). */
    data class Monitor(val index: Int, val primary: Boolean, val w: Int, val h: Int, val x: Int = 0, val y: Int = 0)
    /** [rect] = [왼쪽, 위, 오른쪽, 아래](가상 데스크톱 픽셀). 옛 노트북이면 null. */
    data class Win(val id: String, val title: String, val exe: String, val minimized: Boolean, val rect: List<Int>? = null)
    /** [screen] = 폰 화면 보기·마우스가 쓰는 모니터의 전체 영역 [왼쪽, 위, 오른쪽, 아래]. 옛 노트북이면 null. */
    data class ListReply(
        val requestId: String, val ok: Boolean, val error: String?,
        val monitors: List<Monitor>, val windows: List<Win>, val truncated: Boolean,
        val screen: List<Int>? = null,
    )

    private fun int(o: Json.Obj, k: String): Int = (o[k] as? Json.Num)?.text?.toDoubleOrNull()?.toInt() ?: 0
    private fun str(o: Json.Obj, k: String): String? = (o[k] as? Json.Str)?.v
    private fun bool(o: Json.Obj, k: String): Boolean = (o[k] as? Json.Bool)?.v ?: false

    /** 숫자 4개짜리 배열만 받는다(아니면 null). 오른쪽·아래가 왼쪽·위보다 커야 한다. */
    private fun rect4(j: Json?): List<Int>? {
        val a = (j as? Json.Arr)?.items ?: return null
        if (a.size != 4) return null
        val v = a.map { (it as? Json.Num)?.text?.toDoubleOrNull()?.toInt() ?: return null }
        return if (v[2] > v[0] && v[3] > v[1]) v else null
    }

    /** LAYOUT_LIST 읽기. 모양이 틀리면 null(모르는 필드는 무시). */
    fun parseList(body: ByteArray): ListReply? = runCatching {
        val o = Json.parseObject(body)
        val rid = str(o, "request_id") ?: return null
        val ok = (o["ok"] as? Json.Bool)?.v ?: return null
        if (!ok) return ListReply(rid, false, str(o, "error") ?: "unknown", emptyList(), emptyList(), false)
        val mons = (o["monitors"] as? Json.Arr)?.items?.mapNotNull { m ->
            (m as? Json.Obj)?.let { Monitor(int(it, "index"), bool(it, "primary"), int(it, "w"), int(it, "h"), int(it, "x"), int(it, "y")) }
        } ?: return null
        val wins = (o["windows"] as? Json.Arr)?.items?.mapNotNull { w ->
            (w as? Json.Obj)?.let { x -> str(x, "id")?.let { id -> Win(id, str(x, "title") ?: "", str(x, "exe") ?: "", bool(x, "minimized"), rect4(x["rect"])) } }
        } ?: return null
        ListReply(rid, true, null, mons, wins, bool(o, "truncated"), rect4(o["screen"]))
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
