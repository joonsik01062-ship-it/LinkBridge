package app.linkbridge.core

/**
 * 조건 예약(㊸, 제작팀 Z, 규격 2.20 SCHED_CMD 0x0A61·SCHED_STATE 0x0A62)과 지문 승인 기록. 화면·네트워크 없이 시험한다.
 * 조건은 **노트북이** 재고 판정한다(폰이 끊겨 있어도 맞은 것을 놓치지 않으려고). 폰은 예약을 만들고·보고·지우고·알림을 받는다.
 */
object SchedMessages {
    const val MAX_RULES = 8
    const val MAX_CONDS = 3
    const val MISSED_MAX = 20

    /** 조건 하나. 노트북이 이해하는 모양(`k`)으로 바꾼다. */
    sealed class Cond {
        data class PercentAtLeast(val v: Int) : Cond()
        data class PercentAtMost(val v: Int) : Cond()
        data object Plugged : Cond()
        data object Unplugged : Cond()
        data class Cpu(val pct: Int, val mins: Int) : Cond()
        data class Time(val hour: Int, val minute: Int) : Cond()

        fun valid(): Boolean = when (this) {
            is PercentAtLeast -> v in 1..100
            is PercentAtMost -> v in 1..100
            Plugged, Unplugged -> true
            is Cpu -> pct in 10..100 && mins in 1..30
            is Time -> hour in 0..23 && minute in 0..59
        }

        fun phrase(): String = when (this) {
            is PercentAtLeast -> "배터리 $v% 이상"
            is PercentAtMost -> "배터리 $v% 이하"
            Plugged -> "충전선 연결됨"
            Unplugged -> "충전선 빠짐"
            is Cpu -> "CPU $pct% 이상 ${mins}분 지속"
            is Time -> "오늘 %02d:%02d 이후".format(hour, minute)
        }

        internal fun json(): Json = when (this) {
            is PercentAtLeast -> o("k" to Json.Str("pct_ge"), "v" to Json.Num(v.toString()))
            is PercentAtMost -> o("k" to Json.Str("pct_le"), "v" to Json.Num(v.toString()))
            Plugged -> o("k" to Json.Str("plugged"))
            Unplugged -> o("k" to Json.Str("unplugged"))
            is Cpu -> o("k" to Json.Str("cpu"), "v" to Json.Num(pct.toString()), "mins" to Json.Num(mins.toString()))
            is Time -> o("k" to Json.Str("time"), "h" to Json.Num(hour.toString()), "m" to Json.Num(minute.toString()))
        }
    }

    enum class Join(val wire: String) { AND("and"), OR("or") }
    enum class Repeat(val wire: String) { ONCE("once"), EVERY("every") }

    /** 새 예약 초안. 조건 1~3개, 같은 조건 중복 금지. */
    data class Draft(val conds: List<Cond>, val join: Join, val repeat: Repeat) {
        fun valid(): Boolean = conds.size in 1..MAX_CONDS && conds.all { it.valid() } && conds.toSet().size == conds.size
        fun label(): String =
            conds.joinToString(if (join == Join.AND) " 그리고 " else " 또는 ") { it.phrase() } + " (" + (if (repeat == Repeat.ONCE) "한 번만" else "매번") + ")"
    }

    private fun o(vararg p: Pair<String, Json>) = Json.Obj(linkedMapOf(*p))

    fun list(req: String): ByteArray = o("req" to Json.Str(req), "cmd" to Json.Str("list")).toBytes()

    fun remove(req: String, id: String): ByteArray = o("req" to Json.Str(req), "cmd" to Json.Str("remove"), "id" to Json.Str(id.take(16))).toBytes()

    /** 초안이 올바르지 않으면 null(보내지 않는다). */
    fun add(req: String, d: Draft): ByteArray? {
        if (!d.valid()) return null
        return o(
            "req" to Json.Str(req), "cmd" to Json.Str("add"), "join" to Json.Str(d.join.wire), "repeat" to Json.Str(d.repeat.wire),
            "conds" to Json.Arr(d.conds.map { it.json() }),
        ).toBytes()
    }

    data class Rule(val id: String, val label: String, val repeat: String, val fired: Int)
    data class Missed(val label: String, val atMs: Long)
    data class Event(val id: String, val label: String, val atMs: Long, val removed: Boolean)
    data class Caps(val power: Boolean, val cpu: Boolean, val time: Boolean)
    data class State(
        val req: String?, val ok: Boolean, val error: String?, val cmd: String, val caps: Caps, val max: Int,
        val rules: List<Rule>, val missed: List<Missed>, val event: Event?, val added: String?, val removed: Boolean,
    )

    private fun str(o: Json.Obj, k: String) = (o[k] as? Json.Str)?.v
    private fun long(o: Json.Obj, k: String) = (o[k] as? Json.Num)?.text?.toDoubleOrNull()?.toLong()
    private fun bool(o: Json.Obj, k: String) = (o[k] as? Json.Bool)?.v ?: false

    fun parseState(body: ByteArray): State? = runCatching {
        val o = Json.parseObject(body)
        val ok = (o["ok"] as? Json.Bool)?.v ?: return null
        val cmd = str(o, "cmd") ?: ""
        if (!ok) return State(str(o, "req"), false, str(o, "error") ?: "unknown", cmd, Caps(false, false, false), MAX_RULES, emptyList(), emptyList(), null, null, false)
        val c = o["caps"] as? Json.Obj
        val caps = Caps(c?.let { bool(it, "power") } ?: false, c?.let { bool(it, "cpu") } ?: false, c?.let { bool(it, "time") } ?: false)
        val rules = (o["rules"] as? Json.Arr)?.items?.mapNotNull { x ->
            (x as? Json.Obj)?.let { r -> Rule(str(r, "id") ?: return@mapNotNull null, (str(r, "label") ?: "").take(200), str(r, "repeat") ?: "once", long(r, "fired")?.toInt() ?: 0) }
        }?.take(MAX_RULES) ?: emptyList()
        val missed = (o["missed"] as? Json.Arr)?.items?.mapNotNull { x ->
            (x as? Json.Obj)?.let { m -> Missed((str(m, "label") ?: "").take(200), long(m, "at_ms") ?: 0) }
        }?.take(MISSED_MAX) ?: emptyList()
        val ev = (o["event"] as? Json.Obj)?.let { e ->
            Event(str(e, "id") ?: "", (str(e, "label") ?: "").take(200), long(e, "at_ms") ?: 0, bool(e, "removed"))
        }
        State(str(o, "req"), true, null, cmd, caps, ((o["max"] as? Json.Num)?.text?.toIntOrNull() ?: MAX_RULES).coerceIn(1, MAX_RULES), rules, missed, ev, str(o, "added"), bool(o, "removed"))
    }.getOrNull()

    fun errorText(code: String?): String = when (code) {
        "too_many" -> "예약은 최대 ${MAX_RULES}개까지예요. 안 쓰는 예약을 지워 주세요."
        "time_passed" -> "오늘 그 시각은 이미 지났어요. 한 번만 예약은 앞으로의 시각만 정할 수 있어요."
        "unsupported" -> "이 노트북은 그 조건을 잴 수 없어요(배터리·CPU는 Windows 노트북만 돼요)."
        "invalid" -> "조건이 올바르지 않아요. 조건은 1~3개, 같은 조건은 두 번 넣을 수 없어요."
        else -> ToolsBMessages.errorText(code)
    }

    /** 연결이 끊긴 동안 맞았던 예약을 한 번에 알리는 알림 글. 비어 있으면 null. */
    fun missedSummary(m: List<Missed>): String? {
        if (m.isEmpty()) return null
        val first = m.take(3).joinToString(" / ") { it.label }
        return "연결이 끊긴 동안 조건 ${m.size}개가 맞았어요: $first" + if (m.size > 3) " 외 ${m.size - 3}개" else ""
    }
}

/** 지문 승인 기록(시각·동작·결과만, 내용은 남기지 않는다). 최근 [MAX]개. */
object ApprovalHistory {
    const val MAX = 50

    data class Entry(val atMs: Long, val title: String, val result: String)

    fun resultText(result: String): String = when (result) {
        "approved" -> "승인"
        "denied" -> "거절"
        "denied_prompt" -> "지문 확인 취소"
        "expired" -> "30초 만료"
        "cancelled" -> "노트북이 취소"
        else -> result
    }

    /** 맨 앞에 [e]를 더하고 [MAX]개로 줄인다. */
    fun add(list: List<Entry>, e: Entry): List<Entry> = (listOf(e) + list).take(MAX)

    fun encode(list: List<Entry>): String = Json.Arr(
        list.take(MAX).map { Json.Obj(linkedMapOf("t" to Json.Num(it.atMs.toString()), "a" to Json.Str(it.title.take(60)), "r" to Json.Str(it.result.take(20)))) },
    ).toBytes().toString(Charsets.UTF_8)

    fun decode(text: String): List<Entry> = runCatching {
        (Json.parse(text.toByteArray()) as Json.Arr).items.mapNotNull { x ->
            val o = x as? Json.Obj ?: return@mapNotNull null
            Entry((o["t"] as? Json.Num)?.text?.toDoubleOrNull()?.toLong() ?: return@mapNotNull null, (o["a"] as? Json.Str)?.v ?: return@mapNotNull null, (o["r"] as? Json.Str)?.v ?: "")
        }.take(MAX)
    }.getOrDefault(emptyList())
}
