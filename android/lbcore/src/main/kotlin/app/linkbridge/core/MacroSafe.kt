package app.linkbridge.core

/**
 * 안전한 동작 묶음(규격 2.33, MACRO_CMD 0x1421 / MACRO_STATE 0x1422, feature `macro_safe`).
 * 단계 종류는 정해져 있다: 사이트 열기·등록 프로그램 실행(이름만)·창 위치·허용 단축키·기다리기. 키 기록은 없다.
 * 최종 검사는 노트북이 한다. 여기는 폰에서 미리 막아 쉬운 말로 알려 주는 용도다(같은 허용 목록).
 */
object MacroSafe {
    const val FEATURE = "macro_safe"
    const val MAX_STEPS = 30
    const val MAX_NAME = 40
    const val MAX_WAIT = 60

    val HOTKEYS = listOf(
        "ctrl+c", "ctrl+v", "ctrl+x", "ctrl+z", "ctrl+y", "ctrl+a", "ctrl+f", "ctrl+s", "ctrl+t", "ctrl+n",
        "ctrl+tab", "ctrl+shift+tab", "win+d", "win+left", "win+right", "win+up", "win+down", "alt+tab", "f5", "esc",
    )

    sealed class Step {
        data class Url(val url: String) : Step()
        data class Program(val name: String) : Step()
        data class Layout(val exe: String, val title: String, val l: Int, val t: Int, val r: Int, val b: Int) : Step()
        data class Hotkey(val keys: String) : Step()
        data class Wait(val secs: Int) : Step()
    }

    data class Macro(val id: String, val name: String, val steps: List<Step>)

    private fun obj(vararg p: Pair<String, Json>) = Json.Obj(linkedMapOf(*p))
    private fun s(v: String) = Json.Str(v)
    private fun str(o: Json.Obj, k: String) = (o[k] as? Json.Str)?.v
    private fun int(o: Json.Obj, k: String) = (o[k] as? Json.Num)?.text?.toDoubleOrNull()?.toInt()

    fun label(st: Step): String = when (st) {
        is Step.Url -> "사이트 열기: " + st.url.removePrefix("https://")
        is Step.Program -> "프로그램 실행: ${st.name}"
        is Step.Layout -> "창 위치 맞추기: ${st.exe}"
        is Step.Hotkey -> "단축키: ${st.keys}"
        is Step.Wait -> "${st.secs}초 기다리기"
    }

    /** 단축키 문구를 노트북과 같은 규칙으로 정리한다(허용 목록에 없으면 null). */
    fun normHotkey(raw: String): String? {
        val parts = raw.lowercase().replace(" ", "").split("+")
        val mods = linkedSetOf<String>()
        var key: String? = null
        for (p in parts) when (p) {
            "ctrl", "control" -> mods.add("ctrl")
            "shift" -> mods.add("shift")
            "alt" -> mods.add("alt")
            "win", "windows", "meta" -> mods.add("win")
            "" -> return null
            else -> { if (key != null) return null; key = p }
        }
        val k = key ?: return null
        val out = listOf("ctrl", "shift", "alt", "win").filter { it in mods }.plus(k).joinToString("+")
        return out.takeIf { it in HOTKEYS }
    }

    /** 폰에서 저장 전 검사. 이유는 쉬운 말, 통과하면 null. */
    fun problem(m: Macro): String? {
        if (m.name.isBlank()) return "이름을 써 주세요."
        if (m.name.length > MAX_NAME) return "이름은 ${MAX_NAME}자까지예요."
        if (m.steps.isEmpty() || m.steps.size > MAX_STEPS) return "단계는 1~${MAX_STEPS}개예요."
        m.steps.forEachIndexed { i, st ->
            val n = i + 1
            when (st) {
                is Step.Url -> if (!(st.url.startsWith("https://") || st.url.startsWith("http://")) || st.url.any { it.isWhitespace() } || st.url.length > 2000) return "${n}번째: http/https 주소만 쓸 수 있어요."
                is Step.Program -> if (st.name.isBlank()) return "${n}번째: 프로그램을 골라 주세요."
                is Step.Hotkey -> if (normHotkey(st.keys) == null) return "${n}번째: 허용되지 않은 단축키예요."
                is Step.Wait -> if (st.secs !in 1..MAX_WAIT) return "${n}번째: 기다리는 시간은 1~${MAX_WAIT}초예요."
                is Step.Layout -> if (st.r <= st.l || st.b <= st.t || !st.exe.lowercase().endsWith(".exe")) return "${n}번째: 창 위치 값이 올바르지 않아요."
            }
        }
        return null
    }

    fun newId(counter: Long): String = "m" + java.lang.Long.toString(counter, 36)

    private fun stepJson(st: Step): Json = when (st) {
        is Step.Url -> obj("t" to s("url"), "url" to s(st.url))
        is Step.Program -> obj("t" to s("program"), "name" to s(st.name))
        is Step.Layout -> obj("t" to s("layout"), "exe" to s(st.exe), "title" to s(st.title), "rect" to obj("l" to Json.num(st.l.toLong()), "t" to Json.num(st.t.toLong()), "r" to Json.num(st.r.toLong()), "b" to Json.num(st.b.toLong())))
        is Step.Hotkey -> obj("t" to s("hotkey"), "keys" to s(st.keys))
        is Step.Wait -> obj("t" to s("wait"), "secs" to Json.num(st.secs.toLong()))
    }

    private fun macroJson(m: Macro): Json = obj("id" to s(m.id), "name" to s(m.name), "steps" to Json.Arr(m.steps.map(::stepJson)))

    fun list(req: String) = obj("req" to s(req), "op" to s("list")).toBytes()
    fun put(req: String, m: Macro): ByteArray? = if (problem(m) != null) null else obj("req" to s(req), "op" to s("put"), "macro" to macroJson(m)).toBytes()
    fun delete(req: String, id: String) = obj("req" to s(req), "op" to s("delete"), "id" to s(id)).toBytes()
    fun run(req: String, id: String, askEach: Boolean) = obj("req" to s(req), "op" to s("run"), "id" to s(id), "ask" to Json.Bool(askEach)).toBytes()
    fun answer(req: String, go: Boolean) = obj("req" to s(req), "op" to s("answer"), "go" to Json.Bool(go)).toBytes()
    fun stop(req: String) = obj("req" to s(req), "op" to s("stop")).toBytes()

    data class Listing(val enabled: Boolean, val supported: Boolean, val macros: List<Macro>, val programs: List<String>, val running: String?)

    private fun parseStep(j: Json): Step? {
        val o = j as? Json.Obj ?: return null
        return when (str(o, "t")) {
            "url" -> Step.Url(str(o, "url") ?: return null)
            "program" -> Step.Program(str(o, "name") ?: return null)
            "layout" -> {
                val r = o["rect"] as? Json.Obj ?: return null
                Step.Layout(str(o, "exe") ?: return null, str(o, "title") ?: "", int(r, "l") ?: return null, int(r, "t") ?: return null, int(r, "r") ?: return null, int(r, "b") ?: return null)
            }
            "hotkey" -> Step.Hotkey(str(o, "keys") ?: return null)
            "wait" -> Step.Wait(int(o, "secs") ?: return null)
            else -> null
        }
    }

    /** 노트북의 답. 성공이 아니면 null(상태 코드는 [status]로 따로 본다). */
    fun parseListing(b: ByteArray): Listing? = runCatching {
        val o = Json.parseObject(b)
        if ((o["ok"] as? Json.Bool)?.v != true || str(o, "op") != "list") return null
        val macros = (o["macros"] as Json.Arr).items.mapNotNull { m ->
            m as Json.Obj
            val steps = (m["steps"] as Json.Arr).items.map { parseStep(it) ?: return@mapNotNull null }
            Macro(str(m, "id") ?: return@mapNotNull null, str(m, "name") ?: "", steps)
        }
        Listing(
            (o["enabled"] as? Json.Bool)?.v ?: false, (o["supported"] as? Json.Bool)?.v ?: false, macros,
            (o["programs"] as? Json.Arr)?.items?.mapNotNull { (it as? Json.Str)?.v } ?: emptyList(), str(o, "running"),
        )
    }.getOrNull()

    data class Reply(val ok: Boolean, val status: String?, val message: String?)

    fun parseReply(b: ByteArray): Reply? = runCatching {
        val o = Json.parseObject(b)
        Reply((o["ok"] as? Json.Bool)?.v ?: false, str(o, "status"), str(o, "message"))
    }.getOrNull()

    /** 실행 진행: state는 started·asking·running·done·stopped·failed. */
    data class Progress(val req: String, val state: String, val idx: Int, val total: Int, val message: String, val final: Boolean)

    fun parseProgress(b: ByteArray): Progress? = runCatching {
        val o = Json.parseObject(b)
        if (str(o, "op") != "state") return null
        Progress(str(o, "req") ?: "", str(o, "state") ?: return null, int(o, "idx") ?: 0, int(o, "total") ?: 0, str(o, "message") ?: "", (o["final"] as? Json.Bool)?.v ?: false)
    }.getOrNull()

    fun easy(status: String?): String = when (status) {
        "disabled" -> "노트북에서 '폰이 동작 묶음을 실행하도록 허용'이 꺼져 있어요. 노트북 앱에서 켜 주세요(기본 꺼짐)."
        "unsupported" -> "이 노트북은 동작 묶음을 지원하지 않아요(Windows만)."
        "busy" -> "다른 묶음을 실행 중이에요."
        "rate" -> "너무 자주 실행했어요. 잠시 뒤에 다시 해 주세요."
        "missing" -> "그 묶음이 노트북에 없어요."
        "invalid" -> "보낼 수 없는 묶음이에요."
        else -> "노트북이 받지 못했어요."
    }
}
