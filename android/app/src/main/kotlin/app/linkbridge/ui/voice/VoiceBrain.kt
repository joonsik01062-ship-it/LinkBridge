package app.linkbridge.ui.voice

import app.linkbridge.core.VoiceContext
import app.linkbridge.core.VoiceListen
import app.linkbridge.core.VoiceMessages
import app.linkbridge.core.VoiceStep

/** 말을 듣는 귀(진짜는 폰의 음성 인식, 시험에서는 가짜). 결과는 같은 스레드로 돌려준다. */
interface VoiceEar {
    interface Out {
        /** 말하기 시작했다. */
        fun began(turn: Int)
        /** 말하는 도중의 글(화면에만 보인다). */
        fun partial(turn: Int, text: String)
        fun result(turn: Int, alternatives: List<String>)
        fun failed(turn: Int, why: VoiceListen.Fail)
    }
    fun listen(turn: Int, delayMs: Long, out: Out)
    fun stop()
}

/** 노트북 쪽. */
interface VoiceLaptop {
    /** 지금 시킬 수 없는 이유. 되면 null. */
    fun problem(): VoiceProblem?
    /** 노트북 스위치가 켜져 있는지 묻는다(답은 상태로 온다). */
    fun probe(id: String)
    fun run(id: String, steps: List<VoiceStep>, failed: () -> Unit)
    fun cancel(id: String)
    /** 열린 창(맨 앞부터). 못 받으면 null. */
    fun windows(cb: (List<VoiceWindow>?) -> Unit)
}

/** 시킬 수 없는 이유: 크게 보일 제목과 어떻게 하면 되는지. */
data class VoiceProblem(val title: String, val help: String)

/** 폰으로 창 가리키기: 말하기 시작할 때 [grab]으로 겨눈 창을 붙잡고, 말이 끝나면 그 창에 [act] 한다. */
interface VoicePointer {
    fun grab(): Any?
    /** 한 일의 한 줄 결과. 그 창에 대한 말이 아니면 null. */
    fun act(target: Any, alternatives: List<String>): String?
}

data class VoiceWindow(val title: String, val exe: String, val minimized: Boolean)

/** 화면에 그릴 것 전부. */
data class VoiceUi(
    val on: Boolean = false,
    /** 켜져 있지만 잠깐 쉬는 이유(null 이면 듣는 중). */
    val resting: String? = null,
    /** 지금 듣고 있는 말(끝나기 전). */
    val partial: String = "",
    /** 마지막으로 알아들은 말. */
    val heard: String = "",
    val note: String = "",
    val tips: List<String> = emptyList(),
    val rows: List<Row> = emptyList(),
    val choices: List<String> = emptyList(),
    val busy: Boolean = false,
    /** 켜져 있지만 시킬 수 없다(연결 안 됨 등). */
    val problem: VoiceProblem? = null,
    /** 마이크를 허락받지 못해 켜지 못했다. */
    val needMic: Boolean = false,
    /** 인식이 거듭 실패했다: 음성 입력 창으로 말하는 길을 보인다. */
    val earTrouble: Boolean = false,
    /** 맨 앞 프로그램에 맞는 예시. */
    val examples: List<String> = emptyList(),
    /** 무언가 새로 보여 줄 때마다 오르는 번호(잠깐 뜨는 말풍선용). */
    val news: Int = 0,
) {
    enum class Mark { WAIT, DOING, OK, FAIL }
    data class Row(val label: String, val mark: Mark, val msg: String = "")
}

/**
 * 말로 조작의 가운데: [VoiceListen]이 시키는 일을 귀·노트북에 잇고 화면 상태([ui])를 만든다. 안드로이드를 모른다(시험 대상).
 * 모두 한 스레드에서 부르고 [now]는 뒤로 가지 않는 시계(ms). 들은 말은 [ui]에만 있고 끄면 지운다.
 */
class VoiceBrain(private val ear: VoiceEar, private val laptop: VoiceLaptop, private val now: () -> Long, private val listen: VoiceListen = VoiceListen()) {
    var ui = VoiceUi(); private set
    var onChange: () -> Unit = {}

    /** 폰으로 창을 가리키는 동안만 있다. */
    var pointer: VoicePointer? = null
    /** 이번 말을 시작할 때 겨누고 있던 창(말하는 사이 손이 움직여도 바뀌지 않는다). */
    private var aimed: Any? = null
    private var aimedTurn = -1

    val on get() = listen.on
    /** [tick]이 필요한가. */
    val alive get() = listen.on || listen.running != null || wantWindows

    private var rowsId: String? = null
    private var hidden = false
    private var otherMic = false
    private var call = false
    /** 말하는 도중의 글이 마지막으로 바뀐 때와 그대로 다시 온 횟수. */
    private var partialAt = NEVER
    private var partialSame = 0
    private var fails = 0
    /** 노트북이 스위치가 꺼졌다고 답했다. */
    private var switchOff = false
    private var probeId: String? = null
    private var probeAt = NEVER
    private var windows: List<VoiceWindow> = emptyList()
    private var windowsAt = NEVER
    private var askedAt = NEVER
    private var wantSince = NEVER
    private var wantWindows = false
    private var wantAt = 0L

    private val out = object : VoiceEar.Out {
        override fun began(turn: Int) {
            if (!listen.current(turn) || turn == aimedTurn) return
            aimedTurn = turn; aimed = pointer?.grab()
        }
        override fun partial(turn: Int, text: String) {
            if (!listen.current(turn) || text.isBlank()) return
            began(turn)
            if (text == ui.partial) partialSame++ else { partialAt = now(); partialSame = 0 }
            if (!wantWindows && now() - windowsAt > STALE_MS && now() - askedAt > GAP_MS) refresh() // 말이 끝나기 전에 미리 받아 둔다
            set(ui.copy(partial = text))
        }
        override fun result(turn: Int, alternatives: List<String>) = heard(turn, alternatives)
        override fun failed(turn: Int, why: VoiceListen.Fail) {
            if (!listen.current(turn)) return
            // 도중까지는 또렷했는데 마지막 답만 비었다: 그 글로 하되 되돌리기 어려운 일은 하지 않는다.
            val p = ui.partial
            if (why == VoiceListen.Fail.SILENCE && p.isNotEmpty() && (partialSame > 0 || now() - partialAt >= STABLE_MS)) { heard(turn, listOf(p), light = true); return }
            fails = if (why == VoiceListen.Fail.TROUBLE) fails + 1 else 0
            set(ui.copy(partial = "", earTrouble = ui.earTrouble && fails > 0 || fails >= 3))
            act(listen.failed(turn, why))
            if (why == VoiceListen.Fail.NO_PERMISSION) needMic(true)
        }
    }

    // ── 켜고 끄기 ──

    fun turnOn() {
        if (listen.on) return
        fails = 0
        ui = VoiceUi(on = true, resting = resting(), examples = ui.examples, news = ui.news)
        act(listen.turnOn(now()))
        switchOff = false; probeAt = NEVER
        check(); probe()
        refresh()
    }

    /** 마이크를 허락받지 못했다(true)·이제 됐다(false). */
    fun needMic(need: Boolean) = set(ui.copy(needMic = need, note = if (need) "" else ui.note))

    /** 지금 시킬 수 있는지 다시 본다: 끊기면 하던 일을 안 된 것으로 하고, 되면 이유를 지운다. */
    private fun check() {
        val real = laptop.problem()
        if (real != null) { switchOff = false; probeId = null; probeAt = NEVER; listen.running?.let { act(listen.sendFailed(it)) } }
        val p = if (!listen.on) null else real ?: if (switchOff) OFF else null
        val was = ui.problem
        if (p == was) return
        val lost = ui.note == VoiceListen.LOST
        set(ui.copy(problem = p, news = ui.news + 1, tips = if (p != null) emptyList() else ui.tips, note = when { p == null -> if (listen.on) READY else ui.note; lost -> ui.note; else -> p.help }))
        if (was != null && p == null) refresh()
    }

    private fun probe() {
        if (!listen.on || hidden || listen.running != null || now() < probeAt || laptop.problem() != null) return
        probeAt = now() + PROBE_MS
        laptop.probe(VoiceMessages.newId().also { probeId = it })
    }

    fun turnOff(why: String = "말로 조작을 껐어요") = act(listen.turnOff(why))

    /** 앱이 뒤로 갔다(true)·돌아왔다(false). 뒤에 있는 동안에는 마이크를 놓는다. */
    fun hidden(h: Boolean) { hidden = h; rest() }
    /** 받아쓰기 같은 다른 기능이 마이크를 쓴다. */
    fun otherMic(busy: Boolean) { otherMic = busy; rest() }
    /** 전화가 울리거나 통화 중이다. */
    fun call(busy: Boolean) { if (call != busy) { call = busy; rest() } }
    /** 이 폰에는 들을 길이 없다: 까닭과 다른 길(음성 입력 창)을 보인다. */
    fun noEar(why: String) = set(ui.copy(note = why, earTrouble = true, news = ui.news + 1))

    private fun resting() = when { hidden -> "앱이 뒤에 있어 마이크를 놓았어요"; call -> "통화 중이라 쉬어요"; otherMic -> "다른 기능이 마이크를 쓰고 있어 잠깐 쉬어요"; else -> null }

    private fun rest() {
        if (listen.on) set(ui.copy(resting = resting(), partial = if (resting() != null) "" else ui.partial))
        act(listen.micTaken(hidden || otherMic || call))
    }

    // ── 들은 말 ──

    private fun heard(turn: Int, alternatives: List<String>, light: Boolean = false) {
        if (!listen.current(turn)) return
        check() // 방금 끊겼으면 하던 일부터 끝난 것으로 한다
        out.began(turn)
        fails = 0
        ui = ui.copy(partial = "", earTrouble = false)
        if (!light && point(alternatives)) { act(listen.handled(turn, alternatives.first(), now())); return }
        act(listen.heard(turn, alternatives, context().copy(light = light), now()))
    }

    private fun point(alternatives: List<String>): Boolean {
        val at = aimed ?: return false
        aimed = null
        val done = pointer?.act(at, alternatives) ?: return false
        rowsId = null
        ui = ui.copy(heard = alternatives.first(), note = done, tips = emptyList(), rows = emptyList(), choices = emptyList(), news = ui.news + 1)
        return true
    }

    /** 예시·권하는 말을 눌렀거나 음성 입력 창으로 말했다. 꺼져 있어도 한 번 한다. */
    fun said(alternatives: List<String>) {
        val l = alternatives.filter { it.isNotBlank() }
        if (l.isEmpty()) return
        check()
        act(listen.tapped(l, context(), now()))
    }

    /** 보기의 [i]번째(0부터)를 눌렀다. */
    fun choose(i: Int) = said(listOf("${i + 1}번째 거 눌러"))

    fun context(): VoiceContext {
        // 오래된 목록으로는 맨 앞 창을 안다고 하지 않는다("닫아"가 엉뚱한 창을 닫지 않게).
        if (windowsAt == NEVER || now() - windowsAt > STALE_MS) return VoiceContext()
        val open = windows.filter { !it.minimized }
        val front = open.firstOrNull()
        return VoiceContext(front = front?.let { "${it.title} ${it.exe}".trim() }, windows = windows.map { it.title }.filter { it.isNotBlank() })
    }

    // ── 노트북 ──

    fun state(s: VoiceMessages.State) {
        if (s.id == probeId) { probeId = null; switchOff = s.st == VoiceMessages.St.OFF; check(); return }
        val mine = s.id == listen.running
        if (s.id == rowsId) mark(s)
        act(listen.state(s, now()))
        if (s.st == VoiceMessages.St.OFF && s.id == rowsId) set(ui.copy(note = OFF_HELP))
        if (mine) { switchOff = s.st == VoiceMessages.St.OFF; check() }
        if (s.st.terminal) { rowsId = rowsId.takeIf { it != s.id }; refresh(AFTER_MS) } // 일이 끝난 뒤의 새 창 목록
    }

    private fun mark(s: VoiceMessages.State) {
        fun fill(upTo: Int, mark: VoiceUi.Mark) = ui.rows.mapIndexed { i, r -> if (i <= upTo && r.mark != VoiceUi.Mark.FAIL) r.copy(mark = mark) else r }
        val rows = when (s.st) {
            VoiceMessages.St.OK -> fill(s.i, VoiceUi.Mark.OK).mapIndexed { i, r -> if (i == s.i) r.copy(msg = s.msg ?: "") else if (i == s.i + 1) r.copy(mark = VoiceUi.Mark.DOING) else r }
            VoiceMessages.St.DONE -> fill(Int.MAX_VALUE, VoiceUi.Mark.OK).mapIndexed { i, r -> if (i == s.i && r.msg.isEmpty()) r.copy(msg = s.msg ?: "") else r }
            else -> ui.rows.mapIndexed { i, r -> if (i == s.i.coerceIn(0, maxOf(0, ui.rows.size - 1))) r.copy(mark = VoiceUi.Mark.FAIL) else if (r.mark == VoiceUi.Mark.DOING) r.copy(mark = VoiceUi.Mark.WAIT) else r }
        }
        ui = ui.copy(rows = rows)
    }

    /** 창 목록을 [after]ms 뒤에 새로 받는다. 노트북은 1분에 30번까지만 답하므로 [GAP_MS]보다 자주 묻지 않는다. */
    private fun refresh(after: Long = 0) {
        if (!wantWindows) { wantWindows = true; wantSince = now() }
        // 쉬지 않고 시켜도 미뤄지기만 하지 않게, 처음 받으려던 때부터 [LATEST_MS]까지만 기다린다.
        wantAt = maxOf(minOf(now() + after, wantSince + LATEST_MS), if (askedAt == NEVER) 0L else askedAt + GAP_MS)
        ask()
    }

    private fun ask() {
        if (!wantWindows || hidden || now() < wantAt) return
        wantWindows = false; askedAt = now()
        if (laptop.problem() != null) return
        laptop.windows { l ->
            if (l == null) return@windows
            windows = l; windowsAt = now()
            set(ui.copy(examples = app.linkbridge.core.VoiceIntent.examplesFor(context().front, 4)))
        }
    }

    /** 1초마다. */
    fun tick() { check(); probe(); ask(); act(listen.tick(now())) }

    // ── 시키는 일 하기 ──

    private fun set(n: VoiceUi) { if (n != ui) { ui = n; onChange() } }

    private fun act(acts: List<VoiceListen.Act>) {
        var blocked: String? = null
        var u = ui
        for (a in acts) when (a) {
            is VoiceListen.Act.Listen -> ear.listen(a.turn, a.delayMs, out)
            is VoiceListen.Act.StopMic -> { ear.stop(); u = u.copy(partial = "") }
            is VoiceListen.Act.Run -> {
                val why = laptop.problem()
                rowsId = null
                if (why != null) { blocked = why.help; listen.sendFailed(a.id); u = u.copy(rows = emptyList(), choices = emptyList()) }
                else {
                    rowsId = a.id
                    u = u.copy(rows = a.labels.mapIndexed { i, l -> VoiceUi.Row(l, if (i == 0) VoiceUi.Mark.DOING else VoiceUi.Mark.WAIT) }, choices = emptyList())
                    laptop.run(a.id, a.steps) { act(listen.sendFailed(a.id)) }
                }
            }
            is VoiceListen.Act.Cancel -> {
                if (laptop.problem() == null) laptop.cancel(a.id)
                rowsId = null; u = u.copy(rows = emptyList(), choices = emptyList())
            }
            is VoiceListen.Act.Show -> if (blocked == null) u = u.copy(note = a.text, tips = a.tips, news = u.news + 1)
            is VoiceListen.Act.Clear -> { rowsId = null; u = u.copy(rows = emptyList()) }
            is VoiceListen.Act.Lost -> {
                rowsId = null
                val first = u.rows.indexOfFirst { it.mark != VoiceUi.Mark.OK }
                u = u.copy(rows = u.rows.mapIndexed { i, r -> if (r.mark == VoiceUi.Mark.OK) r else r.copy(mark = VoiceUi.Mark.FAIL, msg = if (i == first) a.text else r.msg) })
            }
            is VoiceListen.Act.Off -> u = VoiceUi(note = a.why, examples = u.examples, news = u.news + 1)
        }
        if (blocked != null) u = u.copy(note = blocked, tips = emptyList(), news = u.news + 1)
        // 물어본 이름들은 [choices]로만 보인다(권하는 말과 두 번 나오지 않게).
        val c = listen.choices
        set(u.copy(on = listen.on, heard = if (listen.on || u.rows.isNotEmpty()) listen.last.ifEmpty { u.heard } else "", busy = listen.running != null, choices = c, tips = if (c.isNotEmpty()) emptyList() else u.tips))
    }

    companion object {
        /** 이보다 오래된 창 목록은 말하는 동안 새로 받는다. */
        const val STALE_MS = 20_000L
        /** 도중의 글이 이만큼 그대로면 다 들은 것으로 본다. */
        const val STABLE_MS = 600L
        const val GAP_MS = 10_000L
        /** 시킨 일이 끝나고 창이 자리 잡을 때까지. */
        const val AFTER_MS = 800L
        const val LATEST_MS = 3_000L
        private const val NEVER = Long.MIN_VALUE / 2
        /** 노트북 스위치가 켜졌는지 다시 묻는 간격. */
        const val PROBE_MS = 5_000L
        const val READY = "이제 돼요. 바로 말하세요."
        val OFF_HELP = "노트북 앱 [${app.linkbridge.ui.LaptopLabels.TAB_CONTROL}]에서 '${app.linkbridge.ui.LaptopLabels.VOICE}'을 켜 주세요. 켠 다음 다시 말하면 돼요."
        val OFF = VoiceProblem("노트북에서 꺼져 있어요", OFF_HELP)
    }
}
