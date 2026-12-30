package app.linkbridge.core

import java.security.SecureRandom

/** 말로 조작의 op(닫힌 목록, docs/말로조작-설계.md). 여기 없는 것은 보내지도 받지도 않는다. */
enum class VoiceOp(
    val wire: String,
    /** 글(s) 규칙. */
    val s: Text = Text.NONE,
    /** s 로 쓸 수 있는 낱말([Text.WORD]일 때). */
    val words: Set<String> = emptySet(),
    /** 숫자(n) 범위. null 이면 숫자를 받지 않는다. */
    val n: IntRange? = null,
    /** 숫자가 꼭 있어야 하는가. */
    val nRequired: Boolean = false,
) {
    OPEN("open", Text.NEED), URL("url", Text.NEED), SEARCH("search", Text.NEED), SEARCH_ON("search_on", Text.NEED),
    TAB_NEW("tab_new", n = 1..20), TAB_CLOSE("tab_close", n = 1..20), TAB_REOPEN("tab_reopen", n = 1..20),
    TAB_NEXT("tab_next", n = 1..20), TAB_PREV("tab_prev", n = 1..20), TAB_LAST("tab_last", n = 1..20),
    TAB_N("tab_n", n = 1..20, nRequired = true), TAB_GO("tab_go", Text.NEED), READ_SCREEN("read_screen"),
    BACK("back"), FORWARD("forward"), RELOAD("reload"), FULLSCREEN("fullscreen"), FIND("find", Text.NEED),
    WIN_GO("win_go", Text.NEED), WIN_CLOSE("win_close", Text.MAY), WIN_MIN("win_min", Text.MAY), WIN_MAX("win_max", Text.MAY),
    WIN_LEFT("win_left", Text.MAY), WIN_RIGHT("win_right", Text.MAY), WIN_NEXT("win_next", Text.MAY), DESKTOP("desktop", Text.MAY),
    WIN_OTHER_MON("win_other_mon", Text.MAY),
    CLICK("click", Text.NEED), CLICK_N("click_n", n = 1..20, nRequired = true), TYPE("type", Text.NEED),
    KEY("key", Text.WORD, setOf("enter", "esc", "tab", "space", "backspace", "delete", "up", "down", "left", "right", "home", "end"), 1..20),
    EDIT("edit", Text.WORD, setOf("copy", "paste", "cut", "undo", "redo", "all", "save", "print", "bold")),
    SCROLL("scroll", Text.WORD, setOf("up", "down", "top", "bottom"), 1..20),
    ZOOM("zoom", Text.WORD, setOf("in", "out", "reset"), 1..20),
    MEDIA("media", Text.WORD, setOf("playpause", "play", "pause", "next", "prev", "stop", "seekf", "seekb")),
    VOL("vol", Text.WORD, setOf("up", "down", "mute", "unmute", "set"), 0..100),
    BRIGHT("bright", Text.WORD, setOf("up", "down", "set"), 0..100),
    LOCK("lock"), SLEEP("sleep"), SCREENSHOT("screenshot"), SHUTDOWN("shutdown"), RESTART("restart"),
    MOUSE("mouse", Text.WORD, setOf("left", "double", "right", "middle")), CAPTION("caption", Text.WORD, setOf("on", "off", "toggle")),
    SPEED("speed", Text.WORD, setOf("up", "down", "reset")), WIN_NEW("win_new"), WIN_PRIVATE("win_private"),
    TAB_CLOSE_ALL("tab_close_all"),
    /** 노트북이 늘 거절한다. 폰은 보내지 않고 못 한다고 말한다. */
    WIN_CLOSE_ALL("win_close_all"),
    SLIDE("slide", Text.WORD, setOf("start", "stop")),
    INFO("info", Text.WORD, setOf("battery", "time", "wifi", "window", "cpu", "ram", "disk", "uptime", "os", "ip", "timer")),
    /** 몇 분 뒤에 끄기 같은 예약. 하나만 둔다. */
    TIMER("timer", Text.WORD, setOf("shutdown", "restart", "sleep", "lock", "screen"), 1..1440, true), TIMER_CANCEL("timer_cancel"), SCREEN_OFF("screen_off"),
    /** s="언어\n글". */
    TRANSLATE("translate", Text.NEED),
    /** 몇 초 앞뒤로, 몇 % 빠르기로, 몇 줄·몇 쪽, 몇 % 크기로. */
    SEEK("seek", Text.WORD, setOf("forward", "back"), 1..1800, true), SPEED_SET("speed_set", n = 1..1600, nRequired = true),
    SCROLL_LINES("scroll_lines", Text.WORD, setOf("up", "down"), 1..100, true), SCROLL_PAGES("scroll_pages", Text.WORD, setOf("up", "down"), 1..20, true), ZOOM_SET("zoom_set", n = 10..500, nRequired = true),
    /** s=`ms-settings:` 뒤의 이름. */
    SETTINGS("settings", Text.NEED),
    /** 마우스를 옮긴다. CELL 은 s="가로,세로"(화면을 40×25 로 나눈 칸). */
    MOUSE_MOVE("mouse_move", Text.WORD, setOf("left", "right", "up", "down"), 1..2000), MOUSE_CELL("mouse_cell", Text.NEED),
    WIN_MON("win_mon", Text.MAY, n = 1..9, nRequired = true), HOTKEY("hotkey", Text.NEED, n = 1..20),
    /** 누를 수 있는 것마다 번호표를 붙이고, 그 번호·이름 옆·색으로 누른다. NEAR 는 s="쪽\n이름". */
    MARKS("marks", Text.WORD, setOf("show", "hide")), MARK("mark", n = 1..200, nRequired = true),
    CLICK_NEAR("click_near", Text.NEED), CLICK_COLOR("click_color", Text.WORD, setOf("red", "orange", "yellow", "green", "blue", "purple", "pink")),
    /** 이름 없는 그림 단추에 번호를 붙이고 그 그림만 모아 폰에 보낸다([VoiceLook]). 규칙은 이 말을 만들지 않는다. */
    LOOK("look"),
    /** 최저가 찾기: s=물건 이름. 노트북이 다나와 화면을 읽어 가장 싼 값을 말한다. */
    /** 앞 창을 '중요'로 기억하고 풀기. 중요한 창은 노트북이 닫기·끄기 전에 묻는다. */
    IMPORTANT("important", Text.WORD, setOf("on", "off")),
    PRICE("price", Text.NEED),
    /** 윈도우 돋보기, 천천히 계속 넘기기, 문제 화면 저장, 고른 파일을 폰으로([VoiceFlow]). */
    MAGNIFY("magnify", Text.WORD, setOf("on", "off")), SCROLL_AUTO("scroll_auto", Text.WORD, setOf("up", "down")),
    STUDY_SHOT("study_shot"), SEND_FILE("send_file");

    enum class Text { NONE, MAY, NEED, WORD }

    companion object {
        private val byWire = entries.associateBy { it.wire }
        fun of(wire: String): VoiceOp? = byWire[wire]
    }
}

/** 단계 하나. */
data class VoiceStep(
    val op: VoiceOp, val s: String? = null, val n: Int? = null,
    /** 누르기에서 말한 화면 쪽([VoiceMessages.SPOTS]). 노트북이 [VoiceMessages.OCR_FEATURE]를 알 때만 보낸다. */
    val at: String? = null,
)

/**
 * 말로 조작 메시지(VOICE_RUN 0x0E21 / VOICE_STATE 0x0E22)의 만들기·읽기. 직접 연결만(중계 금지), features `voice`.
 * 하나라도 틀리면 통째로 거절한다. 노트북이 같은 규칙으로 한 번 더 검사한다(공유 벡터 core/tests/vectors/voice_messages.json).
 */
object VoiceMessages {
    const val FEATURE = "voice"
    /** 화면 글자 읽기와 누를 쪽(`at`)을 아는 노트북. */
    const val OCR_FEATURE = "voice_ocr"
    /** [FLOW_OPS]를 아는 노트북. */
    const val FLOW_FEATURE = "voice_flow"
    val FLOW_OPS = setOf(VoiceOp.MAGNIFY, VoiceOp.SCROLL_AUTO, VoiceOp.STUDY_SHOT, VoiceOp.SEND_FILE)
    val SPOTS = setOf("left", "right", "top", "bottom", "top-left", "top-right", "bottom-left", "bottom-right", "center")
    const val MAX_BODY = 4096
    const val MAX_STEPS = 8
    const val MAX_TEXT = 500
    const val MAX_CHOICES = 5
    const val MAX_MSG = 300
    const val MAX_CHOICE = 200

    private val rng = SecureRandom()

    /** 요청 번호: `v` + 무작위 16자리 16진수. */
    fun newId(): String = "v" + ByteArray(8).also { rng.nextBytes(it) }.joinToString("") { "%02x".format(it) }

    fun validId(s: String): Boolean = s.length in 1..32 && s.all { it in 'a'..'z' || it in '0'..'9' }

    /** 제어 글자·보이지 않는 글자·방향 조작 글자. */
    private fun badChar(c: Char): Boolean =
        c.isISOControl() || c in '\u200B'..'\u200F' || c in '\u2028'..'\u202E' || c in '\u2066'..'\u2069' || c == '\uFEFF'

    private fun goodText(t: String, max: Int): Boolean =
        t.isNotBlank() && t.codePointCount(0, t.length) <= max && t.none { badChar(it) } && wellFormed(t)

    /** 짝이 깨진 글자(반쪽 이모지)가 없는가. */
    private fun wellFormed(t: String): Boolean {
        var i = 0
        while (i < t.length) {
            if (t[i].isHighSurrogate()) { if (i + 1 >= t.length || !t[i + 1].isLowSurrogate()) return false; i += 2 }
            else if (t[i].isLowSurrogate()) return false
            else i++
        }
        return true
    }

    private val URL_OK = Regex("(?i)https?://[^\\s/?#@]+([/?#]\\S*)?")

    private val LANGS = setOf("ko", "en", "ja", "zh-CN", "zh-TW", "es", "fr", "de", "ru", "vi", "th", "it", "pt", "ar", "id")
    private val WAYS = setOf("left", "right", "up", "down", "next")
    private val SETTING_OK = Regex("[a-z0-9-]{1,48}")
    private val CELL_OK = Regex("(?:[1-9]|[1-3][0-9]|40),(?:[1-9]|1[0-9]|2[0-5])")
    private val KEYS_OK = Regex("[a-z0-9]+(?:\\+[a-z0-9]+)*")
    /** 첫 줄은 정해진 말, 둘째 줄은 글. */
    private fun pair(s: String, first: Set<String>) = s.codePointCount(0, s.length) <= MAX_TEXT && s.split("\n").let { it.size == 2 && it[0] in first && goodText(it[1], MAX_TEXT) }

    fun validStep(st: VoiceStep): Boolean {
        val s = st.s
        if (st.at != null && (st.op != VoiceOp.CLICK || st.at !in SPOTS)) return false
        val textOk = when (st.op.s) {
            VoiceOp.Text.NONE -> s == null
            VoiceOp.Text.MAY -> s == null || goodText(s, MAX_TEXT)
            VoiceOp.Text.WORD -> s != null && s in st.op.words
            VoiceOp.Text.NEED -> s != null && when (st.op) {
                VoiceOp.SEARCH_ON -> s.codePointCount(0, s.length) <= MAX_TEXT && s.split("\n").let { p -> p.size == 2 && p.all { goodText(it, MAX_TEXT) } }
                VoiceOp.URL -> goodText(s, MAX_TEXT) && URL_OK.matches(s)
                VoiceOp.TRANSLATE -> pair(s, LANGS)
                VoiceOp.CLICK_NEAR -> pair(s, WAYS)
                VoiceOp.SETTINGS -> SETTING_OK.matches(s)
                VoiceOp.MOUSE_CELL -> CELL_OK.matches(s)
                VoiceOp.HOTKEY -> KEYS_OK.matches(s)
                else -> goodText(s, MAX_TEXT)
            }
        }
        if (!textOk) return false
        val n = st.n
        if (n != null && (st.op.n == null || n !in st.op.n)) return false
        // 숫자로 맞추기(set)는 숫자가 꼭 있어야 한다.
        if (n == null && (st.op.nRequired || s == "set" && (st.op == VoiceOp.VOL || st.op == VoiceOp.BRIGHT))) return false
        return true
    }

    /** 실행 요청 본문. 하나라도 올바르지 않거나 4KB 를 넘으면 null(보내지 않는다). */
    fun run(id: String, steps: List<VoiceStep>, unnamed: Boolean = false): ByteArray? {
        if (!validId(id) || steps.size !in 1..MAX_STEPS || !steps.all { validStep(it) }) return null
        val arr = steps.map { st ->
            val m = linkedMapOf<String, Json>("op" to Json.Str(st.op.wire))
            st.s?.let { m["s"] = Json.Str(it) }
            st.n?.let { m["n"] = Json.num(it.toLong()) }
            st.at?.let { m["at"] = Json.Str(it) }
            Json.Obj(m)
        }
        val body = linkedMapOf<String, Json>("id" to Json.Str(id), "steps" to Json.Arr(arr))
        // 이름 없이 시킨 말. 새 노트북만 보고(소리가 나면 닫기·끄기를 안 한다), 옛 노트북은 모르는 겉칸을 넘긴다.
        if (unnamed) body["unnamed"] = Json.Bool(true)
        return Json.Obj(body).toBytes().takeIf { it.size <= MAX_BODY }
    }

    /** 하던 것과 예약된 끄기를 멈추는 본문. */
    fun cancel(id: String): ByteArray? =
        if (validId(id)) Json.Obj(linkedMapOf("id" to Json.Str(id), "cancel" to Json.Bool(true))).toBytes() else null

    /** 할 일이 없는 물음: 아무것도 시키지 않고 노트북 스위치가 꺼져 있는지만 본다(꺼짐이면 off, 켜짐이면 bad 로 답한다). */
    fun probe(id: String): ByteArray? =
        if (validId(id)) Json.Obj(linkedMapOf("id" to Json.Str(id), "steps" to Json.Arr(emptyList()))).toBytes() else null

    /** 읽은 요청. [steps]가 null 이면 멈추기. */
    data class Run(val id: String, val steps: List<VoiceStep>?, val unnamed: Boolean = false)

    private fun int(j: Json?): Int? = (j as? Json.Num)?.asU64()?.takeIf { it <= 2000u }?.toInt()

    /** 요청 읽기(노트북과 같은 규칙). 틀리면 null. */
    fun parseRun(body: ByteArray): Run? {
        if (body.size > MAX_BODY) return null
        val o = runCatching { Json.parseObject(body) }.getOrNull() ?: return null
        val id = (o["id"] as? Json.Str)?.v?.takeIf { validId(it) } ?: return null
        if (o.map.containsKey("cancel")) {
            return if ((o["cancel"] as? Json.Bool)?.v == true && !o.map.containsKey("steps")) Run(id, null) else null
        }
        val arr = (o["steps"] as? Json.Arr)?.items ?: return null
        if (arr.size !in 1..MAX_STEPS) return null
        val steps = arr.map { j ->
            val m = j as? Json.Obj ?: return null
            if (m.map.keys.any { it != "op" && it != "s" && it != "n" && it != "at" }) return null
            val op = (m["op"] as? Json.Str)?.v?.let { VoiceOp.of(it) } ?: return null
            val s = if (m.map.containsKey("s")) ((m["s"] as? Json.Str)?.v ?: return null) else null
            val n = if (m.map.containsKey("n")) (int(m["n"]) ?: return null) else null
            val at = if (m.map.containsKey("at")) ((m["at"] as? Json.Str)?.v ?: return null) else null
            VoiceStep(op, s, n, at).takeIf { validStep(it) } ?: return null
        }
        return Run(id, steps, (o["unnamed"] as? Json.Bool)?.v == true)
    }

    enum class St(val wire: String) {
        OK("ok"), FAIL("fail"), DONE("done"), OFF("off"), BAD("bad"), BUSY("busy"), LOCKED("locked"), CANCELLED("cancelled");

        /** 이 요청이 끝났는가(더 올 소식이 없다). ok 만 다음 단계로 이어진다. */
        val terminal: Boolean get() = this != OK
    }

    data class State(val id: String, val i: Int, val st: St, val msg: String? = null, val choices: List<String> = emptyList())

    /** 상태 본문 만들기(시험과 가짜 노트북용). */
    fun state(s: State): ByteArray? {
        if (!validState(s)) return null
        val m = linkedMapOf<String, Json>("id" to Json.Str(s.id), "i" to Json.num(s.i.toLong()), "st" to Json.Str(s.st.wire))
        s.msg?.let { m["msg"] = Json.Str(it) }
        if (s.choices.isNotEmpty()) m["choices"] = Json.Arr(s.choices.map { Json.Str(it) })
        return Json.Obj(m).toBytes().takeIf { it.size <= MAX_BODY }
    }

    private fun validState(s: State) = validId(s.id) && s.i in 0 until MAX_STEPS && (s.msg == null || goodText(s.msg, MAX_MSG)) &&
        s.choices.size <= MAX_CHOICES && s.choices.all { goodText(it, MAX_CHOICE) }

    /** 노트북이 보낸 상태 읽기. 틀리면 null(버린다). */
    fun parseState(body: ByteArray): State? {
        if (body.size > MAX_BODY) return null
        val o = runCatching { Json.parseObject(body) }.getOrNull() ?: return null
        val st = (o["st"] as? Json.Str)?.v?.let { w -> St.entries.firstOrNull { it.wire == w } } ?: return null
        val msg = if (o.map.containsKey("msg")) ((o["msg"] as? Json.Str)?.v ?: return null) else null
        val choices = if (o.map.containsKey("choices")) {
            ((o["choices"] as? Json.Arr)?.items ?: return null).map { (it as? Json.Str)?.v ?: return null }
        } else emptyList()
        return State((o["id"] as? Json.Str)?.v ?: return null, int(o["i"]) ?: return null, st, msg, choices).takeIf { validState(it) }
    }

    /** 노트북이 쉬운 말을 함께 보내지 않았을 때 보일 말. */
    fun stateText(s: State): String = s.msg?.takeIf { s.st != St.BAD } ?: when (s.st) {
        St.OK, St.DONE -> "보냈어요"
        St.FAIL -> "못 했어요. 다르게 말해 보세요."
        St.OFF -> "노트북 앱에서 '말로 조작 허용'을 켜 주세요."
        St.BAD -> "노트북 앱이 아직 모르는 말이에요. 노트북 앱을 업데이트해 주세요."
        St.BUSY -> "앞에 시킨 일을 하는 중이에요."
        St.LOCKED -> "노트북이 잠겨 있어서 안 했어요."
        St.CANCELLED -> "멈췄어요"
    }
}
