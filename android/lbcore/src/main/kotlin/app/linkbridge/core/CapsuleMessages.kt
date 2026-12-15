package app.linkbridge.core

import java.util.concurrent.atomic.AtomicLong

/**
 * 작업 바통·작업 타임캡슐·나만의 동작 녹화(제작팀 D, 규격 2.24, 0x1101 CAPSULE_CMD / 0x1102 CAPSULE_STATE)의 만들기·읽기와 쉬운 말 변환.
 * 세 기능이 같은 저장 구조(사이트 열기·창 위치 맞추기·확인받기 단계 묶음)를 노트북에 두고 쓴다. 같은 Wi-Fi 직접 연결만(중계 금지).
 * 화면·네트워크 없이 시험한다.
 */
object CapsuleMessages {
    const val FEATURE = "capsule"
    const val MAX_NAME = 30
    const val MAX_TEXT = 120

    private val counter = AtomicLong(System.currentTimeMillis() % 1_000_000)
    fun newReq(): String = "k${counter.incrementAndGet()}"

    private fun s(v: String) = Json.Str(v)
    private fun n(v: Number) = Json.Num(v.toString())
    private fun obj(vararg p: Pair<String, Json>) = Json.Obj(linkedMapOf(*p))
    private fun cmd(req: String, c: String, vararg p: Pair<String, Json>) = obj("req" to s(req), "cmd" to s(c), *p).toBytes()

    fun list(req: String) = cmd(req, "list")

    /** 작업 바통: 지금 열린 창·사이트 목록만(저장하지 않는다). */
    fun baton(req: String) = cmd(req, "baton")

    /** 타임캡슐·동작 녹화로 저장할 초안 찍기. */
    fun snapshot(req: String) = cmd(req, "snapshot")

    /** 초안을 이름을 붙여 저장. [drop]은 빼고 싶은 단계 번호(0부터). 이름이 비면 null. */
    fun save(req: String, draft: String, name: String, macro: Boolean, drop: Set<Int>): ByteArray? {
        val nm = name.trim().take(MAX_NAME)
        if (nm.isEmpty() || draft.isEmpty()) return null
        return cmd(
            req, "save", "draft" to s(draft.take(40)), "name" to s(nm), "kind" to s(if (macro) "macro" else "capsule"),
            "drop" to Json.Arr(drop.sorted().map { n(it) }),
        )
    }

    /** 단계 고치기. 고칠 것이 하나도 없으면 null. */
    fun edit(req: String, id: String, name: String? = null, remove: Set<Int> = emptySet(), addUrl: String? = null, addConfirm: String? = null): ByteArray? {
        val p = ArrayList<Pair<String, Json>>()
        p += "id" to s(id.take(40))
        name?.trim()?.takeIf { it.isNotEmpty() }?.let { p += "name" to s(it.take(MAX_NAME)) }
        if (remove.isNotEmpty()) p += "remove" to Json.Arr(remove.sorted().map { n(it) })
        addUrl?.trim()?.takeIf { it.isNotEmpty() }?.let { p += "add_url" to s(it.take(2000)) }
        addConfirm?.trim()?.takeIf { it.isNotEmpty() }?.let { p += "add_confirm" to s(it.take(MAX_TEXT)) }
        if (p.size == 1) return null
        return cmd(req, "edit", *p.toTypedArray())
    }

    fun delete(req: String, id: String) = cmd(req, "delete", "id" to s(id.take(40)))
    fun restore(req: String, id: String) = cmd(req, "restore", "id" to s(id.take(40)))

    /** 노트북이 물었을 때의 대답. [go]가 거짓이면 그만둔다. */
    fun answer(req: String, go: Boolean) = cmd(req, "answer", "go" to Json.Bool(go))
    fun stop(req: String) = cmd(req, "stop")

    // ───────── 읽기 ─────────

    data class Item(val kind: String, val text: String, val exe: String, val restore: String)
    data class Capsule(val id: String, val name: String, val kind: String, val createdMs: Long, val steps: List<String>)

    /** 복원 진행 알림(`ev`=run). [state]: running·asking·done·stopped. */
    data class RunEvent(val state: String, val name: String, val msg: String, val idx: Int, val total: Int)

    data class State(
        val req: String?, val ok: Boolean, val error: String?, val cmd: String,
        val capsules: List<Capsule>?, val draft: String?, val items: List<Item>?, val coverage: List<String>?, val run: RunEvent?,
    )

    private fun str(o: Json.Obj, k: String) = (o[k] as? Json.Str)?.v
    private fun int(o: Json.Obj, k: String) = (o[k] as? Json.Num)?.text?.toDoubleOrNull()?.toInt()

    fun parseState(body: ByteArray): State? = runCatching {
        val o = Json.parseObject(body)
        val run = if (str(o, "ev") == "run") RunEvent(
            str(o, "state") ?: return null, (str(o, "name") ?: "").take(60), (str(o, "msg") ?: "").take(300), int(o, "idx") ?: 0, int(o, "total") ?: 0,
        ) else null
        if (run != null) return State(null, true, null, "run", null, null, null, null, run)
        val ok = (o["ok"] as? Json.Bool)?.v ?: return null
        val cmd = str(o, "cmd") ?: ""
        if (!ok) return State(str(o, "req"), false, str(o, "error") ?: "unknown", cmd, null, null, null, null, null)
        val caps = (o["capsules"] as? Json.Arr)?.items?.mapNotNull { x ->
            val c = x as? Json.Obj ?: return@mapNotNull null
            Capsule(
                str(c, "id") ?: return@mapNotNull null, (str(c, "name") ?: "").take(MAX_NAME), str(c, "kind") ?: "capsule",
                (c["created_ms"] as? Json.Num)?.text?.toDoubleOrNull()?.toLong() ?: 0L,
                (c["steps"] as? Json.Arr)?.items?.mapNotNull { (it as? Json.Str)?.v?.take(200) }?.take(60) ?: emptyList(),
            )
        }?.take(30)
        val items = (o["items"] as? Json.Arr)?.items?.mapNotNull { x ->
            val i = x as? Json.Obj ?: return@mapNotNull null
            Item(str(i, "kind") ?: "window", (str(i, "text") ?: "").take(200), (str(i, "exe") ?: "").take(60), (str(i, "restore") ?: "").take(120))
        }?.take(60)
        val cov = (o["coverage"] as? Json.Arr)?.items?.mapNotNull { (it as? Json.Str)?.v?.take(200) }?.take(10)
        State(str(o, "req"), true, null, cmd, caps, str(o, "draft"), items, cov, null)
    }.getOrNull()

    fun errorText(code: String?): String = when (code) {
        "disabled" -> "노트북 앱 [도구 허용] 탭에서 ‘폰이 창 제목·사이트 주소를 읽고 저장하도록 허용’ 스위치를 켜 주세요(처음에는 꺼져 있어요)."
        "unsupported" -> "이 노트북에서는 쓸 수 없어요. 창 목록을 읽고 창 위치를 맞추는 일은 Windows 노트북만 돼요."
        "rate" -> "요청이 너무 잦아요. 잠시 뒤에 다시 해 주세요."
        "draft_gone" -> "찍어 둔 목록이 오래돼서 사라졌어요. 다시 찍어 주세요."
        "too_many" -> "저장은 최대 20개, 한 묶음은 최대 40단계예요. 안 쓰는 것을 지워 주세요."
        "empty" -> "단계가 하나도 남지 않아요. 하나 이상은 있어야 해요."
        "not_found" -> "그 묶음을 찾지 못했어요. 목록을 새로고침해 주세요."
        "busy" -> "이미 다른 복원이 진행 중이에요. 끝나거나 정지한 뒤에 해 주세요."
        "bad_url" -> "열 수 없는 주소예요. http:// 또는 https:// 주소만 돼요."
        "store_failed" -> "노트북에 저장하지 못했어요(디스크 확인)."
        "nothing_to_answer" -> "지금은 대답할 질문이 없어요."
        "invalid" -> "요청이 올바르지 않아요."
        else -> ToolsBMessages.errorText(code)
    }
}

/**
 * 작업 바통 한 건(폰 안에만 저장). 노트북이 모아 준 창·사이트 목록(제외 앱은 이미 빠진 것)과 한 줄 메모·다음 할 일.
 * 팀 과제용 인수인계 글은 목록과 메모를 이어 붙인 것이다(AI가 쓰지 않는다).
 */
object Baton {
    const val MAX_SAVED = 10
    const val MAX_LINE = 100

    data class Entry(val atMs: Long, val memo: String, val next: String, val lines: List<String>)

    fun lineOf(i: CapsuleMessages.Item): String = if (i.kind == "site") "사이트: " + i.text else "창: " + i.text

    /** 메모·다음 할 일은 한 줄(줄바꿈 제거, [MAX_LINE]자). */
    fun oneLine(t: String): String = t.replace(Regex("\\s+"), " ").trim().take(MAX_LINE)

    fun make(atMs: Long, memo: String, next: String, items: List<CapsuleMessages.Item>): Entry =
        Entry(atMs, oneLine(memo), oneLine(next), items.take(40).map(::lineOf))

    /** 인수인계 글(받는 사람이 그대로 읽을 수 있는 문장). [fmt]은 시각 표시 함수. */
    fun handover(e: Entry, whenText: String): String = buildString {
        append("[작업 인수인계] ").append(whenText).append('\n')
        append("지금까지 열어 둔 작업:\n")
        if (e.lines.isEmpty()) append("- (모은 것이 없어요)\n") else e.lines.forEach { append("- ").append(it).append('\n') }
        if (e.memo.isNotEmpty()) append("메모: ").append(e.memo).append('\n')
        if (e.next.isNotEmpty()) append("다음에 할 일: ").append(e.next).append('\n')
    }.trimEnd()

    fun add(list: List<Entry>, e: Entry): List<Entry> = (listOf(e) + list).take(MAX_SAVED)

    fun encode(list: List<Entry>): String = Json.Arr(
        list.take(MAX_SAVED).map {
            Json.Obj(
                linkedMapOf(
                    "t" to Json.Num(it.atMs.toString()), "m" to Json.Str(it.memo), "n" to Json.Str(it.next),
                    "l" to Json.Arr(it.lines.map { l -> Json.Str(l) }),
                ),
            )
        },
    ).toBytes().toString(Charsets.UTF_8)

    fun decode(text: String?): List<Entry> = runCatching {
        if (text.isNullOrEmpty()) return emptyList()
        (Json.parse(text.toByteArray()) as Json.Arr).items.mapNotNull { x ->
            val o = x as? Json.Obj ?: return@mapNotNull null
            Entry(
                (o["t"] as? Json.Num)?.text?.toDoubleOrNull()?.toLong() ?: return@mapNotNull null,
                (o["m"] as? Json.Str)?.v?.take(MAX_LINE) ?: "", (o["n"] as? Json.Str)?.v?.take(MAX_LINE) ?: "",
                (o["l"] as? Json.Arr)?.items?.mapNotNull { (it as? Json.Str)?.v?.take(220) }?.take(40) ?: emptyList(),
            )
        }.take(MAX_SAVED)
    }.getOrDefault(emptyList())
}
