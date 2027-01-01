package app.linkbridge.ui.voice

import app.linkbridge.core.PhoneAiBrain
import app.linkbridge.core.PhoneAiOrder
import app.linkbridge.core.PhoneAlarm
import app.linkbridge.core.TalkBrain
import app.linkbridge.core.TalkReply
import app.linkbridge.core.TalkState
import app.linkbridge.core.VoiceAlarm
import app.linkbridge.core.VoiceBack
import app.linkbridge.core.VoiceContext
import app.linkbridge.core.VoiceDictation
import app.linkbridge.core.VoiceEcho
import app.linkbridge.core.VoiceGuess
import app.linkbridge.core.VoiceIntent
import app.linkbridge.core.VoiceListen
import app.linkbridge.core.VoiceLook
import app.linkbridge.core.VoiceMessages
import app.linkbridge.core.VoiceName
import app.linkbridge.core.VoiceOp
import app.linkbridge.core.VoiceDrill
import app.linkbridge.core.VoiceFast
import app.linkbridge.core.VoicePractice
import app.linkbridge.core.VoiceReply
import app.linkbridge.core.VoiceResult
import app.linkbridge.core.VoiceSeek
import app.linkbridge.core.VoiceRoute
import app.linkbridge.core.VoiceRoutine
import app.linkbridge.core.VoiceTaught
import app.linkbridge.core.VoiceToday
import app.linkbridge.core.VoiceStep
import java.time.LocalDateTime

/** 말을 듣는 귀(진짜는 폰의 음성 인식, 시험에서는 가짜). 결과는 같은 스레드로 돌려준다. */
interface VoiceEar {
    interface Out {
        /** 말하기 시작했다. */
        fun began(turn: Int)
        /** 말하는 도중의 글(화면에만 보인다). */
        fun partial(turn: Int, text: String)
        /** 이 중간 글이 이만큼(ms) 그대로면 말끝을 기다리지 않고 해도 된다. 안 되면 null. */
        fun earlyMs(turn: Int, text: String): Long? = null
        /** 방금 준 [result]는 말끝 전에 바로 한 것이다. */
        fun early() {}
        fun result(turn: Int, alternatives: List<String>)
        fun failed(turn: Int, why: VoiceListen.Fail)
    }
    fun listen(turn: Int, delayMs: Long, out: Out)
    fun stop()
    /** 대답하는 동안 이름만 기다린다(들리면 [called]). [stop]이나 [listen]에 끝난다. 할 수 없는 귀는 아무것도 안 한다. */
    fun watch(called: () -> Unit) {}
    /** 곧 이 말을 한다([watch] 앞에 부른다). */
    fun willSay(line: String) {}
    /** 음성을 껐다: 들고 있던 것을 놓는다. */
    fun release() {}
}

/** 말하는 입(진짜는 폰의 읽어 주기, 시험에서는 가짜). */
interface VoiceMouth {
    /** 지금 소리 낼 수 있는가(한국어 목소리가 있고 통화 중이 아니다). */
    fun ready(): Boolean
    /** 읽고, 끝나거나 안 되거나 [maxMs]가 지나면 [done]을 한 번 부른다. [stop] 뒤에는 부르지 않아도 된다. */
    fun say(text: String, maxMs: Long, done: () -> Unit)
    fun stop()
}

/** 단추 그림을 폰 안의 AI에게 보인다(진짜는 [PhoneSight], 시험에서는 가짜). 답은 같은 스레드로 돌려주고, 못 하면 null. */
interface VoiceSight {
    fun ready(): Boolean
    /** 번호를 붙여 모은 그림을 보고 번호마다 이름을 묻는다. */
    fun list(pic: VoiceLook.Pic, end: (String?) -> Unit)
    /** [no]번 그림 하나만 크게 보고 이름을 묻는다. */
    fun again(pic: VoiceLook.Pic, no: Int, end: (String?) -> Unit)
    fun stop()
}

/** 노트북 쪽. */
interface VoiceLaptop {
    /** 노트북이 단추 그림을 보낼 수 있다. */
    fun seesIcons(): Boolean = false
    /** 지금 시킬 수 없는 이유. 되면 null. */
    fun problem(): VoiceProblem?
    /** 노트북 스위치가 켜져 있는지 묻는다(답은 상태로 온다). */
    fun probe(id: String)
    fun run(id: String, steps: List<VoiceStep>, unnamed: Boolean, failed: () -> Unit)
    fun cancel(id: String)
    /** 열린 창(맨 앞부터). 못 받으면 null. */
    fun windows(cb: (List<VoiceWindow>?) -> Unit)
}

/** 폰의 시계 앱. */
interface VoiceClock {
    enum class Did { /** 시계 앱이 받았다. */ DONE, /** 우리 앱이 앞에 없어 시계 앱에 넘길 수 없다. */ BEHIND, /** 시계 앱이 없거나 받지 않았다. */ NONE }
    fun now(): LocalDateTime
    fun set(alarm: PhoneAlarm): Did
}

/** 시킬 수 없는 이유: 크게 보일 제목과 어떻게 하면 되는지. */
data class VoiceProblem(val title: String, val help: String, /** 소리로 할 짧은 말. */ val say: String = "지금은 노트북에 시킬 수 없습니다.")

/** 폰으로 창 가리키기: 말하기 시작할 때 [grab]으로 겨눈 창을 붙잡고, 말이 끝나면 그 창에 [act] 한다. */
interface VoicePointer {
    fun grab(): Any?
    /** 한 일의 한 줄 결과. 그 창에 대한 말이 아니면 null. */
    fun act(target: Any, alternatives: List<String>): String?
}

data class VoiceWindow(val title: String, val exe: String, val minimized: Boolean)

/** 화면을 안 봐도 알게 손에 주는 신호: 이름을 들음, 알아듣고 시킴, 못 알아들음. */
enum class VoiceCue { HEARD, DONE, MISSED }

/** 따라 하기 연습에서 누르는 것. */
enum class PracticeTap { START, SKIP, STOP }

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
    /** 시킨 말이나 건 말에 하는 대답(소리로도 나간다). */
    val reply: String = "",
    /** 대답 가운데 폰 안의 AI가 만든 말. 없으면 정해 둔 답이다. */
    val aiSaid: String = "",
    /** 지금 소리 내어 말하는 중(그동안 마이크는 쉰다). */
    val speaking: Boolean = false,
    /** 스위치 '소리로 대답'. */
    val speak: Boolean = true,
    /** 이 폰에 한국어 목소리가 없다. */
    val noVoice: Boolean = false,
    /** 아직 맞추지 못한 알람의 단추에 쓸 말(없으면 빈 글). */
    val alarm: String = "",
    /** 받아쓰는 중: 말은 시키는 말이 아니라 메모장에 적을 글이다. */
    val dictating: Boolean = false,
    /** 폰에 남겨 둔 것들(끄고 켜도 그대로 보인다). */
    val mine: Mine = Mine(),
    /** 이번에 시킨 일에 걸린 시간(폰에서 잰 것). 시킨 적이 없으면 빈 글. */
    val timing: String = "",
    /** 못 알아들었거나 안 된 말. 이 폰의 메모리에만 두고, 앱을 끄면 사라진다. */
    val lost: List<String> = emptyList(),
) {
    data class Mine(
        /** 고쳐 줘서 배운 말. */
        val taught: List<VoiceTaught.Word> = emptyList(),
        /** 따라 하기 연습의 몇 번째인가(안 하면 null, 다 하면 연습 수). */
        val practice: Int? = null,
        /** 연습이 안 됐을 때 한 줄. */
        val practiceNote: String = "",
        /** 자주 쓰는 말 연습(안 하면 null). */
        val drill: VoiceDrill? = null,
        /** "오늘 뭐 했지"로 펼친 목록(안 펼쳤으면 null). */
        val today: List<String>? = null,
        /** "공부" 한마디로 할 일. */
        val study: List<String> = emptyList(),
        /** 담지 못한 까닭. */
        val studyNote: String = "",
    )

    enum class Mark { WAIT, DOING, OK, FAIL }
    data class Row(val label: String, val mark: Mark, val msg: String = "")
}

/**
 * 말로 조작의 가운데: [VoiceListen]이 시키는 일을 귀·노트북에 잇고 화면 상태([ui])를 만든다. 안드로이드를 모른다(시험 대상).
 * 모두 한 스레드에서 부르고 [now]는 뒤로 가지 않는 시계(ms). 들은 말은 [ui]에만 있고 끄면 지운다.
 */
class VoiceBrain(private val ear: VoiceEar, private val laptop: VoiceLaptop, private val now: () -> Long, private val listen: VoiceListen = VoiceListen(), private val mouth: VoiceMouth? = null, private val clock: VoiceClock? = null) {
    var ui = VoiceUi(); private set
    var onChange: () -> Unit = {}
    var cue: (VoiceCue) -> Unit = {}

    /** 말로 조작의 큰 화면이 앞에 있다: 이름 없이 한 이야기를 넘길 때 들은 말과 부르는 법을 보인다. */
    var onScreen: () -> Boolean = { screenUp }

    /** 대화하는 머리. 없으면 시키는 일만 한다. */
    var talk: TalkBrain? = null
    private var talkUntil = NEVER
    /** 묻는 말의 번호: 늦게 온 옛 대답을 버린다. */
    private var asked = 0
    /** 알람을 물어 두고 대답을 기다리는 때까지. */
    private var alarmUntil = NEVER
    /** 앱이 뒤에 있어 못 맞춘 알람. 단추를 누르면 맞춘다. */
    private var late: PhoneAlarm? = null

    /** 폰 안의 AI가 짐작한 일을 물어 두었다. [offerUntil]까지 "응"이라고 할 때만 한다. */
    private var offer: PhoneAiOrder.Offer? = null
    private var offerUntil = NEVER
    /** AI에게 물은 때(기다리는 중이 아니면 [NEVER]). */
    private var thinking = NEVER
    /** AI의 답이나 짐작을 기다린다. */
    private var waits = false
    /** 이름을 부르지 않고 이어 한 말에 AI가 답한 횟수. */
    private var free = 0

    private val replies = VoiceReply()
    private val echo = VoiceEcho()
    /** 소리 낼 말들. 앞의 말이 끝나면 다음 것을 한다. */
    private val lines = ArrayDeque<String>()
    private var line = ""
    private var lineNo = 0
    private var lineEnds = 0L
    /** AI의 첫 문장을 말하는 중: 뒷말이 올 때까지(이때까지만) 마이크를 열지 않는다. [holdNo]=그 물음. */
    private var holdUntil = 0L
    private var holdNo = 0
    /** 첫 문장은 다 말했고 뒷말을 기다리는 중. */
    private var lineOver = false
    /** 묶어서 처리하는 동안(>0) 듣기를 미뤄 둔다: 곧 말할 것이면 마이크를 열지 않는다. */
    private var depth = 0
    private var mic: VoiceListen.Act.Listen? = null
    /** 보낸 일의 단계들(안 된 까닭에 이름을 넣어 말하려고). */
    private var sent: List<VoiceStep> = emptyList()

    /** 그림을 보는 눈. 없으면 모양으로는 찾지 않는다. */
    var sight: VoiceSight? = null
    /** 그림으로 찾는 중: 보낸 요청의 번호와 찾는 것. [until]까지 답이 없으면 번호를 묻는다. */
    private class Looking(val id: String, val want: VoiceLook.Want, var until: Long)
    private var looking: Looking? = null
    /** 곧 보낼 '단추 그림 보기'가 찾는 것. */
    private var wanted: VoiceLook.Want? = null

    /** 폰으로 창을 가리키는 동안만 있다. */
    var pointer: VoicePointer? = null
    /** 고쳐 주면 기억하기. 없으면 배우지 않는다. */
    var taught: VoiceTaught.Book? = null
        set(b) { field = b; showTaught() }
    /** "공부" 한마디로 할 일. */
    var study: VoiceRoutine.Book? = null
        set(b) { field = b; showStudy() }
    /** "오늘 뭐 했지". 없으면 남기지 않는다. */
    var today: VoiceToday.Book? = null
    /** 연습 말대로 보낸 요청의 번호. */
    private var practising: String? = null
    /** 연습 말이 여러 개라 골라야 했다: 다음의 "첫 번째"도 연습한 것으로 친다. */
    private var practiceChose = false
    /** "아까 그거 다시"가 돌아갈 곳. */
    private val back = VoiceBack.History()
    /** 받아쓰는 중에 아직 못 보낸 말(null 은 줄 바꿈). */
    private val pieces = ArrayList<String?>()
    /** 바로 앞에 들은 말: "아니야, 내 말은 ○○"이 고치는 것. */
    private var missed = ""
    private var lost: List<String> = emptyList()
    private var heardAt = NEVER
    private var sentAt = NEVER
    private var answeredAt = NEVER
    private var missedAt = NEVER
    /** 이번 말을 시작할 때 겨누고 있던 창(말하는 사이 손이 움직여도 바뀌지 않는다). */
    private var aimed: Any? = null
    private var aimedTurn = -1

    val on get() = listen.on
    /** [tick]이 필요한가. */
    val alive get() = listen.on || listen.running != null || wantWindows || ui.speaking || offer != null || looking != null

    private var rowsId: String? = null
    private var hidden = false
    /** 말끝 전에 바로 한 때. */
    private var earlyAt = NEVER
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
        override fun earlyMs(turn: Int, text: String): Long? {
            // 묻고 답을 기다리거나, 받아쓰거나, 앞의 일이 도는 중에는 끝까지 듣는다.
            if (!listen.current(turn) || ui.dictating || offer != null || listen.running != null || ui.choices.isNotEmpty() || listen.context(VoiceContext(), now()).noting) return null
            return VoiceFast.stillMs(text)
        }
        override fun early() { earlyAt = now() }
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
        ui = VoiceUi(on = true, resting = resting(), examples = ui.examples, news = ui.news, speaking = ui.speaking, speak = ui.speak, noVoice = ui.noVoice, mine = ui.mine)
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

    // ── 소리로 대답 ──

    /** 스위치 '소리로 대답'. */
    fun speak(on: Boolean) { if (!on) hush(); set(ui.copy(speak = on)) }

    /** 한국어 목소리를 못 찾았다(true). 글로만 대답하고, 처음 알았을 때 한 번 말해 준다. */
    fun noVoice(none: Boolean) {
        if (none == ui.noVoice) return
        set(ui.copy(noVoice = none, note = if (none && ui.speak) NO_VOICE else ui.note, news = if (none && ui.speak) ui.news + 1 else ui.news))
    }

    /** 말하던 것을 바로 그친다(화면을 만졌거나, 새로 시켰거나, 전화가 왔다). */
    fun hush() {
        lines.clear()
        holdUntil = 0; lineOver = false
        if (!ui.speaking) return
        lineNo++
        mouth?.stop()
        spoken()
        rest()
    }

    /** 대답 중에 이름을 불렀거나 화면을 톡 쳤다: 말을 멈추고, 이름 없이 이어 말해도 듣는다. */
    fun called() {
        if (!ui.speaking) return
        hush()
        talkUntil = now() + TALK_MS
        cue(VoiceCue.HEARD)
    }

    private fun canSpeak() = ui.speak && !hidden && !otherMic && !call && mouth?.ready() == true

    private fun say(text: String) { if (canSpeak()) lines.addLast(text) }

    private inline fun batch(f: () -> Unit) {
        depth++
        try { f() } finally { depth-- }
        if (depth > 0) return
        val m = mic
        mic = null
        if (lines.isNotEmpty() && (!ui.speaking || lineOver)) nextLine() else if (m != null) ear.listen(m.turn, m.delayMs, out)
    }

    /** 다음 말을 한다. 말하는 동안에는 마이크를 놓는다. */
    private fun nextLine() {
        val t = lines.removeFirst()
        lineOver = false
        line = t; lineEnds = now() + VoiceReply.limitMs(t)
        val no = ++lineNo
        set(ui.copy(speaking = true))
        rest()
        // 제 말에 이름이 들어 있으면 스스로 멈추지 않게 듣지 않는다.
        if (listen.on) { if (VoiceName.calls(t) || t.contains("이지스")) ear.stop() else { ear.willSay(t); ear.watch(::called) } }
        mouth?.say(t, VoiceReply.limitMs(t)) { if (no == lineNo && ui.speaking) lineDone() }
    }

    private fun lineDone() {
        lineNo++
        if (lines.isNotEmpty()) { echo.said(line, now()); nextLine(); return }
        if (holdNo == asked && now() < holdUntil) { lineOver = true; return }
        lineOver = false
        spoken()
        rest()
    }

    private fun spoken() {
        echo.said(line, now())
        if (talkUntil > now()) talkUntil = now() + TALK_MS // 대답을 다 들은 때부터 센다
        if (offer != null) offerUntil = now() + OFFER_MS
        set(ui.copy(speaking = false))
    }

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
        // 대답 중의 끼어들기 듣기도 마이크를 쥐고 있다: 놓아야 할 때는 함께 끈다.
        if (ui.speaking && (hidden || otherMic || call)) { ear.stop(); hush(); return }
        if (listen.on) set(ui.copy(resting = resting(), partial = if (resting() != null) "" else ui.partial))
        act(listen.micTaken(hidden || otherMic || call || ui.speaking))
    }

    // ── 들은 말 ──

    private fun heard(turn: Int, said: List<String>, light: Boolean = false) {
        if (!listen.current(turn)) return
        heardAt = now()
        check() // 방금 끊겼으면 하던 일부터 끝난 것으로 한다
        out.began(turn)
        fails = 0
        set(ui.copy(partial = "", earTrouble = false)) // 바로 바꾸면 화면에 흐린 중간 글이 남는다
        if (drilled(turn, said)) return
        if (earlyAt != NEVER && now() - earlyAt < TAIL_MS && VoiceFast.leftover(said.first())) { act(listen.handled(turn, said.first(), now())); return }
        if (dictation(said.first()) { t -> listen.handled(turn, t, now()) }) return
        val alternatives = said.map(VoiceFast::fix)
        val fix = VoiceTaught.correction(alternatives.first())
        if (fix.isNotEmpty()) { fixed(fix, alternatives.first()) { r -> listen.heard(turn, context(), now()) { r } }; return }
        if (VoiceBack.asks(alternatives.first())) { act(listen.handled(turn, alternatives.first(), now())); goBack(alternatives.first()); return }
        if (VoiceRoutine.asks(alternatives.first())) { doStudy(alternatives.first()) { r -> listen.heard(turn, context(), now()) { r } }; return }
        if (VoiceToday.asks(alternatives.first())) { tellToday(alternatives.first()) { r -> listen.heard(turn, context(), now()) { r } }; return }
        if (offered(alternatives.first(), { no -> listen.handled(turn, no, now()) }) { plan -> listen.heard(turn, context(), now()) { plan } }) return
        if (!light && point(alternatives.map { VoiceName.strip(it)?.rest?.ifEmpty { null } ?: it })) { act(listen.handled(turn, alternatives.first(), now())); return }
        val mine = echo.hears(alternatives.first(), now())
        if (!mine) {
            missed = alternatives.first(); missedAt = now()
            if (learned(alternatives.first()) { r -> listen.heard(turn, context(), now()) { r } }) return
        }
        var h: VoiceRoute.Heard? = null
        var off: VoiceResult.Do? = null
        batch {
            act(listen.heard(turn, context().copy(light = light), now()) { c ->
                if (mine) return@heard VoiceResult.Ignore(alternatives.first())
                val r = guess(eyes(route(alternatives, c), alternatives.first()), alternatives.first(), light).also { h = it }.let(::named)
                if (r is VoiceResult.Unknown) keepLost(alternatives.first())
                if (r is VoiceResult.Do && power(r.steps)) { off = r; VoiceResult.Ignore(alternatives.first()) } else r
            })
            off?.let { confirm(it, alternatives.first()) } ?: h?.let { answer(it, alternatives.first()) }
        }
    }

    /** 이름을 부르지 않고 한 말인지 적는다. */
    private fun named(h: VoiceRoute.Heard): VoiceResult = h.result.let { if (it is VoiceResult.Do && !h.called) it.copy(unnamed = true) else it }

    /** 못 알아들은 말에 닮은 아는 말 2개를 권한다. 하지는 않는다. */
    private fun guess(h: VoiceRoute.Heard, text: String, light: Boolean = false): VoiceRoute.Heard {
        val r = h.result
        if (listen.running != null) return h
        // 뜻풀이가 이미 권한 말이 있으면 그중 앞의 2개만 보인다.
        if (r is VoiceResult.Unknown && r.say == null && r.suggestions.isNotEmpty()) return h.copy(result = r.copy(suggestions = r.suggestions.take(2)))
        val min = when {
            r is VoiceResult.Unknown && r.say == null -> VoiceGuess.UNKNOWN
            r is VoiceResult.Ignore && !light && !h.called && h.talk == null && h.alarm == null -> VoiceGuess.IGNORED
            else -> return h
        }
        val two = VoiceGuess.two(text, min, taught?.all()?.map { it.meant }.orEmpty())
        return if (two.isEmpty()) h else h.copy(result = VoiceResult.Unknown(text, two))
    }

    // ── 고쳐 주면 기억하기 ──

    /** "아니야, 내 말은 ○○": ○○를 하고, 앞의 말은 다음부터 ○○로 듣는다. [send]는 뜻을 듣기에 넘긴다. */
    private fun fixed(candidates: List<String>, text: String, send: (VoiceResult) -> List<VoiceListen.Act>) {
        moveOn()
        val book = taught
        val found = candidates.firstNotNullOfOrNull { x -> (route(listOf(x), context()).result as? VoiceResult.Do)?.let { x to it } }
        fun only(why: String) = batch { act(send(VoiceResult.Ignore(text))); show(why, text); say(why) }
        if (found == null) { only("“${candidates.first()}”도 못 알아들었어요. 기억하지 않았어요."); return }
        val (meant, plan) = found
        val before = missed.takeIf { it.isNotEmpty() && now() - missedAt <= FIX_MS }
        missed = ""
        // "멈춰"·"말로 조작 꺼"와 입력 글은 다른 뜻으로 바꾸지 않는다.
        val kept = before != null && book != null && !VoiceTaught.typing(plan.steps) &&
            route(listOf(before), context()).result.let { it !is VoiceResult.Cancel && it !is VoiceResult.StopListening } && book.add(before, meant)
        if (kept) showTaught()
        val told = if (kept) "다음부터 “$before”는 “$meant”로 알아들을게요." else if (before == null) "고칠 말이 없어서 기억하지는 않았어요." else "이 말은 기억하지 않았어요."
        run(plan, text, send)
        set(ui.copy(note = listOf(told, ui.note).filter { it.isNotEmpty() }.joinToString(" "), news = ui.news + 1))
    }

    /** 배운 말이면 배운 뜻으로 하고 true. */
    private fun learned(text: String, send: (VoiceResult) -> List<VoiceListen.Act>): Boolean {
        val w = taught?.find(text) ?: return false
        val plan = route(listOf(w.meant), context()).result as? VoiceResult.Do ?: return false
        moveOn()
        run(plan.copy(unnamed = VoiceName.strip(text) == null), text, send)
        return true
    }

    /** 고친 뜻·배운 뜻을 한다. 지우기·보내기·결제·끄기일 수 있으면 먼저 묻는다. */
    private fun run(plan: VoiceResult.Do, text: String, send: (VoiceResult) -> List<VoiceListen.Act>) {
        if (!VoiceTaught.weighty(plan.steps)) { batch { act(send(plan)) }; return }
        batch {
            act(send(VoiceResult.Ignore(text)))
            confirm(plan, text)
        }
    }

    /** 노트북 끄기·다시 시작(몇 분 뒤 예약도): 늘 먼저 묻는다. 창·탭 닫기는 묻지 않는다. */
    private fun power(steps: List<VoiceStep>) = steps.any { it.op == VoiceOp.SHUTDOWN || it.op == VoiceOp.RESTART || it.op == VoiceOp.TIMER && (it.s == "shutdown" || it.s == "restart") }

    private fun question(plan: VoiceResult.Do): String {
        val s = plan.steps.firstOrNull { power(listOf(it)) } ?: return "“${plan.heard}” 할까요?"
        val later = if (s.op == VoiceOp.TIMER) "${s.n}분 뒤에 " else ""
        return later + if (s.op == VoiceOp.RESTART || s.s == "restart") "노트북을 다시 시작할까요?" else "노트북을 끌까요?"
    }

    private fun confirm(plan: VoiceResult.Do, text: String) {
        val why = laptop.problem()
        if (why != null) { show(why.help, text); say(why.say) }
        else ask(PhoneAiOrder.Offer(plan, "${question(plan)} “응”이나 “아니”로 말해 주세요."), text)
    }

    private fun showTaught() { set(ui.copy(mine = ui.mine.copy(taught = taught?.all().orEmpty()))) }

    // ── 받아쓰기 ──

    /** "받아 써"이거나 받아쓰는 중이면 여기서 처리하고 true. [done]은 듣기에 이 말을 받았다고 알린다. */
    private fun dictation(text: String, done: (String) -> List<VoiceListen.Act>): Boolean {
        if (!ui.dictating) {
            if (!VoiceDictation.starts(text) || echo.hears(text, now())) return false
            moveOn()
            batch {
                act(done(text))
                val why = laptop.problem()
                if (why != null) { show(why.help, text); say(why.say) }
                else if (!listen.on) show(DICTATE_OFF, text)
                else {
                    pieces.clear()
                    today?.add(listOf("받아쓰기"))
                    set(ui.copy(dictating = true))
                    act(listen.tapped(context(), now()) { VoiceDictation.open(text) })
                    say(DICTATE_START)
                }
            }
            return true
        }
        if (echo.hears(text, now())) { batch { act(done(listen.last)) }; return true }
        // "말로 조작 꺼"는 받아쓰는 중에도 듣는다.
        if (route(listOf(text), context()).result is VoiceResult.StopListening) return false
        batch {
            act(done(text))
            when (VoiceDictation.read(text)) {
                VoiceDictation.Said.END -> endDictation(DICTATE_END)
                VoiceDictation.Said.LINE -> pieces.add(null)
                VoiceDictation.Said.TEXT -> pieces.add(text)
            }
            if (laptop.problem() != null) dictationFailed() else write()
        }
        return true
    }

    private fun endDictation(why: String) {
        if (!ui.dictating) return
        set(ui.copy(dictating = false))
        show(why, listen.last)
        say(why)
    }

    /** 노트북이 비어 있으면 모아 둔 말을 보낸다. 하는 중에는 모은다(말이 빠지지 않게). */
    private fun write() {
        if (listen.running != null || laptop.problem() != null) return
        val plan = VoiceDictation.take(pieces) ?: return
        act(listen.tapped(context(), now()) { plan })
    }

    /** 적기가 안 됐다: 모르고 계속 말하지 않게 끝낸다. */
    private fun dictationFailed() {
        if (!ui.dictating && pieces.isEmpty()) return
        pieces.clear()
        endDictation(DICTATE_FAIL)
    }

    // ── 아까 그거 다시 ──

    private fun seen(l: List<VoiceWindow>) = l.filter { !it.minimized }.map { VoiceBack.Seen(it.title, it.exe) }

    /** 창 목록을 새로 받아 방금 보던 곳으로 간다. */
    private fun goBack(text: String) {
        moveOn()
        fun no(why: String) = batch { show(why, text); say(why) }
        laptop.problem()?.let { return no(it.help) }
        laptop.windows { l ->
            val plan = l?.let { back.back(seen(it), text) }
            if (plan == null) no(if (l == null) NO_WINDOWS else NO_BACK)
            else { windows = l.orEmpty(); windowsAt = now(); batch { act(listen.tapped(context(), now()) { plan }) } }
        }
    }

    // ── 공부 한마디 ──

    private fun doStudy(text: String, send: (VoiceResult) -> List<VoiceListen.Act>) {
        moveOn()
        val plan = study?.plan(text)
        batch {
            if (plan != null) act(send(plan))
            else { act(send(VoiceResult.Ignore(text))); show(NO_STUDY, text); say(NO_STUDY) }
        }
    }

    fun addStudy(sentence: String) {
        val why = study?.add(sentence) ?: ""
        showStudy(why)
    }

    fun removeStudy(i: Int) { study?.remove(i); showStudy() }

    private fun showStudy(note: String = "") = set(ui.copy(mine = ui.mine.copy(study = study?.all().orEmpty(), studyNote = note)))

    // ── 오늘 뭐 했지 ──

    private fun tellToday(text: String, send: (VoiceResult) -> List<VoiceListen.Act>) {
        moveOn()
        val l = today?.list().orEmpty()
        val a = if (l.isEmpty()) "오늘 시킨 일이 없어요." else "오늘 시킨 일은 ${l.size}개예요."
        batch { act(send(VoiceResult.Ignore(text))); show(a, text); set(ui.copy(mine = ui.mine.copy(today = l))); say(a) }
    }

    fun clearToday() { today?.clear(); set(ui.copy(reply = "", mine = ui.mine.copy(today = emptyList()), news = ui.news + 1)) }
    fun closeToday() = set(ui.copy(mine = ui.mine.copy(today = null)))

    // ── 따라 하기 연습 ──

    // ── 자주 쓰는 말 연습(노트북에는 아무것도 시키지 않는다) ──

    fun drill(tap: PracticeTap) {
        val d = ui.mine.drill
        val next = when (tap) { PracticeTap.START -> VoiceDrill(); PracticeTap.SKIP -> d?.skip(); PracticeTap.STOP -> null }
        set(ui.copy(mine = ui.mine.copy(drill = next), news = ui.news + 1))
    }

    /** 연습 중이면 점수만 적고 true. "멈춰"와 "말로 조작 꺼"는 그대로 듣는다. */
    private fun drilled(turn: Int, said: List<String>): Boolean {
        val d = ui.mine.drill ?: return false
        val r = VoiceName.strip(said.first()).let { VoiceIntent.parse(it?.rest?.ifEmpty { null } ?: said.first()) }
        if (r is VoiceResult.Cancel || r is VoiceResult.StopListening) return false
        set(ui.copy(partial = "", mine = ui.mine.copy(drill = d.heard(said))))
        act(listen.handled(turn, said.first(), now()))
        return true
    }

    fun practice(tap: PracticeTap) {
        val at = ui.mine.practice
        val next = when (tap) { PracticeTap.START -> 0; PracticeTap.SKIP -> at?.plus(1); PracticeTap.STOP -> null }
        practiceAt(next)
    }

    private fun practiceAt(i: Int?, note: String = "") {
        practising = null; practiceChose = false
        set(ui.copy(mine = ui.mine.copy(practice = i, practiceNote = note), news = ui.news + 1))
    }

    /** 노트북에 보냈다: 지금 연습하는 일이면 끝을 기다린다. */
    private fun practiceSent(id: String, steps: List<VoiceStep>) {
        val at = ui.mine.practice ?: return
        if (VoicePractice.matches(at, steps) || practiceChose && steps.singleOrNull()?.op == VoiceOp.CLICK_N) practising = id
    }

    private fun practiceState(s: VoiceMessages.State) {
        if (s.id != practising || !s.st.terminal) return
        val at = ui.mine.practice ?: return
        when {
            s.st == VoiceMessages.St.DONE -> practiceAt(at + 1)
            s.choices.isNotEmpty() -> { practiceAt(at, "여러 개예요. “첫 번째”라고 말해 보세요."); practiceChose = true }
            else -> practiceAt(at, "안 됐어요. 다시 말하거나 [건너뛰기]를 누르세요.")
        }
    }

    /** 배운 말 하나를 지운다. */
    fun forget(said: String) { taught?.remove(said); showTaught() }

    /** 물어 둔 일에 한 대답이면 처리하고 true. 다른 말이면 물어 둔 것을 버리고 보통 말로 듣는다. */
    private fun offered(text: String, no: (String) -> List<VoiceListen.Act>, yes: (VoiceResult.Do) -> List<VoiceListen.Act>): Boolean {
        val o = offer ?: return false
        val a = if (now() < offerUntil) PhoneAiOrder.answer(text) else null
        if (a == null && echo.hears(text, now())) return false // 우리가 물은 말의 끝자락이다
        dropOffer()
        // 끄기를 물었는데 "취소": 대답으로 삼키지 않고 바로 취소를 보낸다(앞서 걸어 둔 것도 멈춘다).
        if (a == false && power(o.plan.steps) && route(listOf(text), context()).result is VoiceResult.Cancel) return false
        when (a) {
            true -> { (talk as? PhoneAiBrain)?.note(now(), null, o.plan.labels); act(yes(o.plan)) }
            false -> batch { act(no(text)); show(NOT_DONE, text); say(NOT_DONE) }
            null -> return false
        }
        return true
    }

    /** 대화를 거치지 않는 다른 말을 시켰다: 물어 둔 것을 버리고, 늦게 온 AI의 답·짐작이 끼어들어 묻거나 움직이지 않게 한다. */
    private fun moveOn() { dropOffer(); asked++; thought(); waits = false }

    private fun dropOffer() { if (offer == null) return; offer = null; offerUntil = NEVER; set(ui.copy(tips = emptyList(), reply = "")) }

    /** 이름을 불러 시킨 말의 짐작이 가볍고 분명하면 바로 한다([PhoneAiOrder.Offer.sure]). */
    private fun run(o: PhoneAiOrder.Offer, text: String) {
        if (hidden || ui.partial.isNotEmpty() || laptop.problem() != null) return
        (talk as? PhoneAiBrain)?.note(now(), text, o.plan.labels)
        batch { act(listen.tapped(context(), now()) { o.plan }) }
    }

    /** 짐작한 일을 할지 묻는다. 하지는 않는다. */
    private fun ask(o: PhoneAiOrder.Offer, text: String) {
        if (hidden || ui.partial.isNotEmpty() || laptop.problem() != null) return // 말하는 도중에는 끼어들지 않는다
        offer = o; offerUntil = now() + OFFER_MS; alarmUntil = NEVER
        batch { show(o.question, text); set(ui.copy(tips = OFFER_TIPS, aiSaid = o.question)); say(o.question) }
    }

    /** AI의 답을 다 기다렸다. */
    private fun thought() { thinking = NEVER; if (ui.note == THINKING) set(ui.copy(note = "")) }

    private fun route(l: List<String>, c: VoiceContext) = VoiceRoute.route(l, c, now() < talkUntil, clock?.now(), now() < alarmUntil)

    /** 노트북에 보낸 다음: 이름을 불렀거나 대화 중이면 그 말에도 답한다. */
    private fun answer(h: VoiceRoute.Heard, text: String) {
        val did = h.result is VoiceResult.Do
        val seen = if (h.called) VoiceName.fix(text) else text
        when {
            h.onlyName -> cue(VoiceCue.HEARD)
            did -> cue(VoiceCue.DONE)
            h.called && h.talk == null && h.alarm == null && h.result is VoiceResult.Unknown -> cue(VoiceCue.MISSED)
        }
        // AI의 답을 기다리는 사이 다른 것을 시켰다: 늦게 온 답이나 물음이 끼어들지 않게 한다.
        if (waits && (h.result !is VoiceResult.Ignore || h.called)) { asked++; thought(); waits = false }
        val ai = talk as? PhoneAiBrain
        // 시킨 일을 기억해 둔다(받아쓴 글은 남기지 않는다). 대화로도 가는 말은 거기서 기억한다.
        val steps = (h.result as? VoiceResult.Do)?.steps
        if (steps != null && steps.none { it.op == VoiceOp.TYPE }) ai?.note(now(), if (h.talk == null) seen else null, (h.result as VoiceResult.Do).labels)
        if (h.onlyName) { show(VoiceReply.CALLED, seen); say(VoiceReply.CALLED); return }
        h.alarm?.let {
            ai?.note(now(), seen)
            alarm(it, seen, h.result !is VoiceResult.Ignore)
            if (h.result is VoiceResult.Unknown) say(VoiceReply.ALONE) // 까닭은 화면에 있다
            return
        }
        val b = talk
        // 이름 없이 한 이야기에는 대답하지 않는다(영상 소리에 대답하느라 사용자 말을 못 듣는다). 큰 화면에는 소리 없이 부르는 법을 보인다.
        if (h.talk == null && !h.called && h.result is VoiceResult.Ignore && listen.on && !hidden && onScreen()) { drop(text, CALL_ME); return }
        val t = h.talk
        val order = ai != null && laptop.problem() == null && ai.ready() && PhoneAiBrain.order(h)
        if (t != null && b != null) {
            val no = ++asked
            if (!did) listen.talked(seen, now())
            val state = TalkState(laptop.problem() == null, (h.result as? VoiceResult.Do)?.labels.orEmpty(), now() < alarmUntil)
            /** 먼저 들려준 첫 문장. 시킨 일이 있는 말에는 먼저 말하지 않는다(대답이 겹친다). */
            var head: String? = null
            fun early(said: String) {
                if (no != asked || hidden || did) return
                head = said
                thought()
                talkUntil = if (!h.called && free > FREE) NEVER else now() + TALK_MS
                batch {
                    tell(said, seen, false); set(ui.copy(aiSaid = said))
                    if (lines.isNotEmpty()) { holdNo = no; holdUntil = now() + HOLD_MS }
                }
            }
            fun got(r: TalkReply?) {
                if (no != asked) return
                val first = head
                if (first != null) {
                    val a = r?.text?.trim().orEmpty()
                    val more = a.removePrefix(first).trim()
                    // 그만 말하라고 했으면(hush) 뒷말은 글로만 보인다.
                    val held = holdUntil > 0
                    holdUntil = 0
                    batch {
                        if (more.isNotEmpty() && a.startsWith(first)) { show(a, seen); set(ui.copy(aiSaid = a)); if (held) say(more) }
                        if (lineOver && lines.isEmpty()) lineDone()
                    }
                    return
                }
                r?.alarm?.let { batch { alarm(VoiceAlarm.Act.Set(it), seen, did) }; return }
                if (hidden) return
                val known = r != null && r.known && r.text.isNotBlank()
                if (known) talkUntil = if (!h.called && free > FREE) NEVER else now() + TALK_MS
                else {
                    if (did) return
                    // 이름 없이 받은 모르는 말에는 한 번만 답한다: 옆 사람 말에 끝없이 끼어들지 않게.
                    if (!h.called) talkUntil = NEVER
                    // 노트북에 시키려던 말 같으면 권하는 말을 그대로 둔다.
                    if (h.result is VoiceResult.Unknown) { batch { say(VoiceReply.NOT_HEARD) }; return }
                }
                if (r?.asks == true) alarmUntil = now() + ALARM_MS
                val a = r?.text?.trim()?.ifEmpty { null } ?: VoiceReply.NO_ANSWER
                batch { tell(a, seen, did); set(ui.copy(aiSaid = if (r?.ai == true) a else "")) }
            }
            if (ai == null) b.reply(t, now(), state) { got(it) }
            else {
                // 답한 뒤 이어 한 말에도 AI가 답한다. 다만 [FREE]번까지: 옆 사람 말에 끝없이 끼어들지 않게.
                if (h.called) free = 0
                val may = h.called || ++free <= FREE
                waits = may && ai.ready()
                if (waits) thinking = now()
                ai.answer(t, now(), state, if (order) context() else null, may, ::early) { a ->
                    if (no == asked) { thought(); waits = false }
                    when (a) { is PhoneAiBrain.Answer.Say -> got(a.reply); is PhoneAiBrain.Answer.Ask -> if (no == asked) { if (h.called && a.offer.sure && !power(a.offer.plan.steps)) run(a.offer, text) else ask(a.offer, text) } }
                }
            }
            return
        }
        if (order) { // 이름 없이 시킨 듯하지만 못 알아들은 말: 화면에는 못 알아들었다고 이미 보였다
            val no = ++asked
            waits = true
            ai?.guess(text, context()) { o -> if (no == asked) { waits = false; if (o != null) ask(o, text) } }
            return
        }
        if (!h.called) return
        when (val r = h.result) {
            is VoiceResult.Ignore -> show(VoiceReply.NO_TALK, seen)
            is VoiceResult.Unknown -> say(r.say ?: VoiceReply.NOT_HEARD)
            else -> {}
        }
    }

    /** 답하지 않고 넘기는 말: 말없이 지우지 않고 들은 말과 까닭을 남긴다. 소리도 알림도 내지 않는다. */
    private fun drop(text: String, why: String) {
        val busy = listen.running != null
        set(ui.copy(heard = text, reply = "", aiSaid = "", note = why, tips = emptyList(), rows = if (busy) ui.rows else emptyList()))
    }

    /** 대답을 보이고 말한다. [did]=같은 말에서 노트북에 시킨 일이 있어 그 대답 뒤에 잇는다. */
    private fun tell(a: String, text: String, did: Boolean) {
        if (did) set(ui.copy(reply = listOf(ui.reply, a).filter { it.isNotEmpty() }.joinToString(" "), news = ui.news + 1)) else show(a, text)
        say(a)
    }

    /** 알람을 맞추거나 몇 시인지 묻는다. 시계 앱이 받은 뒤에만 맞췄다고 말한다. */
    private fun alarm(a: VoiceAlarm.Act, text: String, did: Boolean) {
        if (!did) listen.talked(text, now())
        asked++; late = null
        alarmUntil = if (a is VoiceAlarm.Act.Say && a.asks) now() + ALARM_MS else NEVER
        talkUntil = now() + TALK_MS
        when (a) {
            is VoiceAlarm.Act.Say -> tell(a.text, text, did)
            is VoiceAlarm.Act.Set -> tell(put(a.alarm), text, did)
        }
        set(ui.copy(alarm = late?.let { clock?.now()?.let { n -> it.words(n) + if (it.seconds > 0) "에 울리게 맞추기" else " 알람 맞추기" } }.orEmpty()))
    }

    private fun put(a: PhoneAlarm): String = when (clock?.set(a)) {
        VoiceClock.Did.DONE -> { today?.add(listOf("알람 맞추기")); VoiceReply.alarmSet(a, clock.now()) }
        VoiceClock.Did.BEHIND -> { late = a; VoiceReply.ALARM_BEHIND }
        else -> VoiceReply.ALARM_NONE
    }

    /** 못 맞춘 알람의 단추를 눌렀다. */
    fun lateAlarm() { val a = late ?: return; batch { alarm(VoiceAlarm.Act.Set(a), ui.heard, false) } }

    /** 시킨 일 없이 대답만 보인다. */
    private fun show(reply: String, text: String) {
        listen.talked(text, now())
        val busy = listen.running != null
        set(ui.copy(heard = text, reply = reply, note = if (busy) ui.note else "", tips = emptyList(), rows = if (busy) ui.rows else emptyList(), news = ui.news + 1))
    }

    private fun point(alternatives: List<String>): Boolean {
        val at = aimed ?: return false
        aimed = null
        val done = pointer?.act(at, alternatives) ?: return false
        rowsId = null
        set(ui.copy(heard = alternatives.first(), note = done, tips = emptyList(), rows = emptyList(), choices = emptyList(), news = ui.news + 1))
        return true
    }

    /** 예시·권하는 말을 눌렀거나 음성 입력 창으로 말했다. 꺼져 있어도 한 번 한다. */
    fun said(alternatives: List<String>, spoken: Boolean = false) {
        val l = alternatives.filter { it.isNotBlank() }
        if (l.isEmpty()) return
        // 연습 중에는 눌러서 시킨 것도 노트북에 보내지 않는다.
        ui.mine.drill?.let { d ->
            val r = VoiceIntent.parse(l.first())
            if (r !is VoiceResult.Cancel && r !is VoiceResult.StopListening) {
                set(ui.copy(mine = ui.mine.copy(drill = if (spoken) d.heard(l) else d.copy(last = "연습 중이라 누른 말은 하지 않았어요. [닫기]를 누른 뒤 누르세요.")), news = ui.news + 1))
                return
            }
        }
        heardAt = now()
        check()
        hush()
        // 받아 적는 것은 말한 것뿐이다. 화면의 말을 눌렀으면 받아쓰기를 끝내고 그 일을 한다(단추 글이 메모장에 적히지 않게).
        if (spoken) { if (dictation(l.first()) { t -> listen.talked(t, now()); emptyList() }) return }
        else if (ui.dictating) batch { endDictation(DICTATE_END) }
        val fix = VoiceTaught.correction(l.first())
        if (fix.isNotEmpty()) { fixed(fix, l.first()) { r -> listen.tapped(context(), now()) { r } }; return }
        if (spoken) { missed = l.first(); missedAt = now() }
        if (VoiceBack.asks(l.first())) { goBack(l.first()); return }
        if (VoiceRoutine.asks(l.first())) { doStudy(l.first()) { r -> listen.tapped(context(), now()) { r } }; return }
        if (VoiceToday.asks(l.first())) { tellToday(l.first()) { r -> listen.tapped(context(), now()) { r } }; return }
        if (offered(l.first(), { listOf() }) { plan -> listen.tapped(context(), now()) { plan } }) return
        if (learned(l.first()) { r -> listen.tapped(context(), now()) { r } }) return
        var h: VoiceRoute.Heard? = null
        var off: VoiceResult.Do? = null
        batch {
            act(listen.tapped(context(), now()) { c ->
                val r = guess(eyes(route(l, c), l.first()), l.first()).also { h = it }.let { if (spoken) named(it) else it.result }
                if (r is VoiceResult.Do && power(r.steps)) { off = r; VoiceResult.Ignore(l.first()) } else r
            })
            off?.let { confirm(it, l.first()) } ?: h?.let { answer(it, l.first()) }
        }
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
        practiceState(s)
        if (s.id == rowsId) { mark(s); time(s) }
        val steps = sent
        // 적어 넣는 말이 든 일은 남기지 않는다.
        if (mine && s.st == VoiceMessages.St.FAIL && !ui.dictating && steps.none { it.op == VoiceOp.TYPE || it.op == VoiceOp.TRANSLATE }) keepLost(listen.last)
        val want = if (mine) lookFor(s, steps) else null
        batch {
            if (mine && s.st.terminal && want == null) after(s, steps)
            act(listen.state(s, now()))
            if (want != null) look(want)
            if (mine && s.st.terminal) { if (s.st == VoiceMessages.St.DONE) write() else dictationFailed() }
        }
        if (looking?.id == s.id && s.st.terminal && s.st != VoiceMessages.St.DONE) stopLooking() // 노트북이 그림을 못 보냈다
        if (s.st == VoiceMessages.St.OFF && s.id == rowsId) set(ui.copy(note = OFF_HELP))
        if (mine) { switchOff = s.st == VoiceMessages.St.OFF; check() }
        if (s.st.terminal) { rowsId = rowsId.takeIf { it != s.id }; refresh(AFTER_MS) } // 일이 끝난 뒤의 새 창 목록
    }

    // ── 걸린 시간·못 알아들은 말 ──

    /** 노트북의 첫 답(첫 일이 끝남)과 마지막 답까지 걸린 시간을 적는다. */
    private fun time(s: VoiceMessages.State) {
        if (sentAt == NEVER) return
        val took = seconds(now() - sentAt)
        val head = ui.timing.substringBefore(" · ")
        if (answeredAt == NEVER) answeredAt = now()
        val first = "노트북 첫 답 ${seconds(answeredAt - sentAt)}"
        val all = listOf(head, first, if (s.st.terminal) "끝 $took" else "").filter { it.isNotEmpty() }
        set(ui.copy(timing = all.joinToString(" · ")))
        if (s.st.terminal) sentAt = NEVER
    }

    private fun seconds(ms: Long) = "${ms / 1000}.${ms % 1000 / 100}초"

    private fun keepLost(text: String) {
        val t = text.trim()
        if (t.isEmpty() || SECRET.containsMatchIn(t)) return
        lost = (lost.filter { it != t } + t).takeLast(LOST_MAX)
        set(ui.copy(lost = lost))
    }

    fun clearLost() { lost = emptyList(); set(ui.copy(lost = lost)) }

    // ── 모양으로 찾기 ──

    /** 이름으로 못 찾은 누르기가 단추 모양을 말한 것이고, 지금 그림을 볼 수 있으면 무엇을 찾는지. */
    private fun lookFor(s: VoiceMessages.State, steps: List<VoiceStep>): VoiceLook.Want? {
        val st = steps.getOrNull(s.i) ?: return null
        if (s.st != VoiceMessages.St.FAIL || s.choices.isNotEmpty() || s.i != steps.lastIndex || st.op != VoiceOp.CLICK) return null
        if (s.msg?.contains("찾지 못") != true || !canLook()) return null
        // "위치 표시"처럼 규칙이 이름의 일부만 남긴 말은 들은 말 전체에서 다시 읽는다.
        return VoiceLook.want(st.s ?: return null) ?: VoiceLook.said(listen.last)
    }

    private fun canLook() = !hidden && sight?.ready() == true && laptop.seesIcons() && laptop.problem() == null

    /** 규칙이 못 알아들은 말이 모양 누르기면 '단추 그림 보기'로 바꾼다. */
    private fun eyes(h: VoiceRoute.Heard, text: String): VoiceRoute.Heard {
        val r = h.result
        if (r !is VoiceResult.Unknown || r.say != null || listen.running != null || !canLook()) return h
        wanted = VoiceLook.said(text) ?: return h
        return h.copy(result = VoiceResult.Do(listOf(VoiceStep(VoiceOp.LOOK)), listOf(VoiceLook.LOOKING), text), talk = null)
    }

    private fun look(want: VoiceLook.Want) {
        if (listen.running != null) return // 그사이 다른 것을 시켰다
        wanted = want
        act(listen.tapped(context(), now()) { VoiceResult.Do(listOf(VoiceStep(VoiceOp.LOOK)), listOf(VoiceLook.LOOKING), listen.last) })
    }

    private fun stopLooking() { if (looking == null) return; looking = null; sight?.stop() }

    /** 노트북이 단추 그림을 보냈다. 누르는 일은 번호표를 다시 확인하는 노트북의 '번호 누르기'로만 한다. */
    fun pic(p: VoiceLook.Pic) {
        val l = looking?.takeIf { it.id == p.id } ?: return
        val eye = sight ?: return
        fun mine() = looking === l
        set(ui.copy(note = VoiceLook.LOOKING, news = ui.news + 1))
        fun end(no: Int, sure: Boolean?) {
            when (sure) {
                true -> {
                    looking = null
                    act(listen.tapped(context(), now()) { VoiceResult.Do(listOf(VoiceStep(VoiceOp.MARK, n = no)), listOf(VoiceIntent.label(VoiceStep(VoiceOp.MARK, n = no))), l.want.said) })
                }
                false -> tellNumbers(VoiceLook.weighty(no))
                null -> tellNumbers(VoiceLook.asking(emptyList()))
            }
        }
        // 한눈에 안 보이면 헷갈릴 만한 것만 하나씩 크게 본다. 꼭 하나만 맞아야 누른다.
        fun closer(left: List<Int>, hit: List<Pair<Int, Boolean>>) {
            val no = left.firstOrNull() ?: return if (hit.size == 1) end(hit[0].first, hit[0].second) else tellNumbers(VoiceLook.asking(hit.map { it.first }))
            eye.again(p, no) { a -> if (mine()) closer(left.drop(1), hit + listOfNotNull(VoiceLook.sure(l.want, p, no, a.orEmpty())?.let { no to it })) }
        }
        eye.list(p) { raw ->
            if (!mine()) return@list
            val names = VoiceLook.names(raw.orEmpty(), p.n)
            when (val pick = VoiceLook.pick(l.want, p, names)) {
                is VoiceLook.Pick.Check -> eye.again(p, pick.no) { a -> if (mine()) end(pick.no, VoiceLook.sure(l.want, p, pick.no, a.orEmpty())) }
                is VoiceLook.Pick.Ask -> if (pick.some.isEmpty() && names.isNotEmpty()) closer(VoiceLook.more(l.want, p, names), emptyList()) else tellNumbers(VoiceLook.asking(pick.some))
            }
        }
    }

    /** 누르지 않고 번호를 묻는다. 번호는 노트북 화면에 떠 있다. */
    private fun tellNumbers(text: String) {
        val l = looking ?: return
        looking = null
        batch { show(text, l.want.said); if (ui.partial.isEmpty()) say(text) }
    }

    /** 끝난 뒤: 됐으면 조용히 ✓만, 안 됐으면 까닭을 짧게, 물어본 것이면 그 답을 말한다. */
    private fun after(s: VoiceMessages.State, steps: List<VoiceStep>) {
        val t = when (s.st) {
            VoiceMessages.St.DONE -> when (steps.lastOrNull()?.op) {
                VoiceOp.INFO -> (s.msg ?: ui.rows.lastOrNull()?.msg)?.ifEmpty { null }?.let(VoiceReply::formal)
                // 최저가는 값과 상품 이름을 끝까지 말한다.
                // 화면 글은 적힌 그대로. 최저가처럼 말투를 바꾸지 않는다.
                VoiceOp.PRICE, VoiceOp.READ_SCREEN -> s.msg
                else -> null
            }
            VoiceMessages.St.CANCELLED -> null
            VoiceMessages.St.OFF -> OFF_SAY
            VoiceMessages.St.BAD -> BAD_SAY
            else -> if (s.choices.isNotEmpty() && steps.getOrNull(s.i)?.op == VoiceOp.SEND_FILE) s.msg ?: CHOOSE else if (s.choices.isNotEmpty()) CHOOSE else VoiceReply.failure(VoiceMessages.stateText(s), steps.getOrNull(s.i))
        } ?: return
        set(ui.copy(reply = if (s.st == VoiceMessages.St.DONE) t else ""))
        // 사용자가 말하는 도중이면 끼어들지 않는다. 글은 화면에 있다.
        if (ui.partial.isEmpty()) say(t)
    }

    private fun mark(s: VoiceMessages.State) {
        fun fill(upTo: Int, mark: VoiceUi.Mark) = ui.rows.mapIndexed { i, r -> if (i <= upTo && r.mark != VoiceUi.Mark.FAIL) r.copy(mark = mark) else r }
        val rows = when (s.st) {
            VoiceMessages.St.OK -> fill(s.i, VoiceUi.Mark.OK).mapIndexed { i, r -> if (i == s.i) r.copy(msg = s.msg ?: "") else if (i == s.i + 1) r.copy(mark = VoiceUi.Mark.DOING) else r }
            VoiceMessages.St.DONE -> fill(Int.MAX_VALUE, VoiceUi.Mark.OK).mapIndexed { i, r -> if (i == s.i && r.msg.isEmpty()) r.copy(msg = s.msg ?: "") else r }
            else -> ui.rows.mapIndexed { i, r -> if (i == s.i.coerceIn(0, maxOf(0, ui.rows.size - 1))) r.copy(mark = VoiceUi.Mark.FAIL) else if (r.mark == VoiceUi.Mark.DOING) r.copy(mark = VoiceUi.Mark.WAIT) else r }
        }
        set(ui.copy(rows = rows))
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
            seen(l).firstOrNull()?.let(back::saw)
            set(ui.copy(examples = app.linkbridge.core.VoiceIntent.examplesFor(context().front, 4)))
        }
    }

    /** 1초마다. */
    fun tick() { if (ui.speaking && now() > lineEnds + 1_000) { mouth?.stop(); lineDone() }; if (looking?.let { now() >= it.until } == true) { sight?.stop(); tellNumbers(VoiceLook.asking(emptyList())) }; waiting(); check(); probe(); ask(); act(listen.tick(now())) }

    /** AI가 1초 넘게 걸리면 생각하는 중이라고 보이고, 물어 둔 일은 때가 지나면 버린다. */
    private fun waiting() {
        if (thinking != NEVER && now() - thinking >= 1_000 && listen.running == null) set(ui.copy(note = THINKING))
        if (offer != null && !ui.speaking && now() >= offerUntil) { dropOffer(); set(ui.copy(note = OFFER_OVER, news = ui.news + 1)); onChange() }
    }

    // ── 시키는 일 하기 ──

    private fun set(n: VoiceUi) { if (n != ui) { ui = n; onChange() } }

    private fun act(acts: List<VoiceListen.Act>) = batch { perform(acts) }

    private fun perform(acts: List<VoiceListen.Act>) {
        var blocked: String? = null
        var u = ui
        for (a in acts) when (a) {
            is VoiceListen.Act.Listen -> mic = a
            is VoiceListen.Act.StopMic -> { mic = null; ear.stop(); u = u.copy(partial = "") }
            is VoiceListen.Act.Run -> {
                val why = laptop.problem()
                rowsId = null
                if (why != null) { blocked = why.help; listen.sendFailed(a.id); u = u.copy(rows = emptyList(), choices = emptyList(), reply = ""); say(why.say); pieces.clear(); u = u.copy(dictating = false) }
                else {
                    rowsId = a.id
                    u = u.copy(rows = a.labels.mapIndexed { i, l -> VoiceUi.Row(l, if (i == 0) VoiceUi.Mark.DOING else VoiceUi.Mark.WAIT) }, choices = emptyList())
                    sent = a.steps
                    practiceSent(a.id, a.steps)
                    if (!u.dictating) today?.add(VoiceToday.keep(listen.last, a.steps))
                    stopLooking() // 다른 것을 시켰다: 늦게 본 답으로 누르지 않는다
                    if (a.steps.singleOrNull()?.op == VoiceOp.LOOK) looking = wanted?.let { Looking(a.id, it, now() + LOOK_MS) }
                    laptop.run(a.id, VoiceSeek.exact(a.steps, listen.last), a.unnamed) { act(listen.sendFailed(a.id)) }
                    sentAt = now(); answeredAt = NEVER
                    u = u.copy(timing = if (heardAt == NEVER) "" else "알아들은 뒤 보내기까지 ${seconds(sentAt - heardAt)}")
                    // 먼저 보내고 나서 대답한다. 됐다고는 말하지 않는다.
                    asked++
                    val t = if (u.dictating) null else replies.of(a.steps, listen.last, now()) // 말하면 그동안 마이크가 쉬어 받아쓸 말을 놓친다
                    u = u.copy(reply = t.orEmpty())
                    if (t != null) replies.spoken(a.steps, t, now())?.let(::say)
                }
            }
            is VoiceListen.Act.Cancel -> {
                stopLooking()
                if (laptop.problem() == null) laptop.cancel(a.id)
                rowsId = null; asked++; u = u.copy(rows = emptyList(), choices = emptyList(), reply = VoiceReply.STOPPING); say(VoiceReply.STOPPING)
            }
            is VoiceListen.Act.Show -> if (blocked == null) u = u.copy(note = a.text, tips = a.tips, news = u.news + 1)
            is VoiceListen.Act.Clear -> { rowsId = null; u = u.copy(rows = emptyList(), reply = "") }
            is VoiceListen.Act.Lost -> {
                rowsId = null
                pieces.clear(); u = u.copy(dictating = false)
                if (u.partial.isEmpty()) say(VoiceReply.failure(a.text, null))
                val first = u.rows.indexOfFirst { it.mark != VoiceUi.Mark.OK }
                u = u.copy(rows = u.rows.mapIndexed { i, r -> if (r.mark == VoiceUi.Mark.OK) r else r.copy(mark = VoiceUi.Mark.FAIL, msg = if (i == first) a.text else r.msg) })
            }
            is VoiceListen.Act.Off -> { ear.release(); stopLooking(); asked++; offer = null; thinking = NEVER; waits = false; talkUntil = NEVER; alarmUntil = NEVER; late = null; lines.clear(); pieces.clear(); back.clear(); if (ui.speaking) { lineNo++; mouth?.stop(); listen.micTaken(hidden || otherMic || call) }; u = VoiceUi(note = a.why, examples = u.examples, news = u.news + 1, speak = u.speak, noVoice = u.noVoice, mine = u.mine.copy(practice = null, practiceNote = "", today = null, drill = null), lost = lost); missed = ""; sentAt = NEVER; practising = null }
        }
        if (blocked != null) u = u.copy(note = blocked, tips = emptyList(), news = u.news + 1)
        // 물어본 이름들은 [choices]로만 보인다(권하는 말과 두 번 나오지 않게).
        val c = listen.choices
        set(u.copy(on = listen.on, heard = if (listen.on || u.rows.isNotEmpty()) listen.last.ifEmpty { u.heard } else "", busy = listen.running != null, choices = c, tips = if (c.isNotEmpty()) emptyList() else u.tips))
    }

    companion object {
        /** 이보다 오래된 창 목록은 말하는 동안 새로 받는다. */
        const val STALE_MS = 20_000L
        /** 이만큼 안에 고쳐 주면 앞의 말을 고치는 것으로 본다. */
        const val FIX_MS = 60_000L
        /** 도중의 글이 이만큼 그대로면 다 들은 것으로 본다. */
        const val STABLE_MS = 600L
        const val GAP_MS = 10_000L
        /** 시킨 일이 끝나고 창이 자리 잡을 때까지. */
        const val AFTER_MS = 800L
        const val LATEST_MS = 3_000L
        private const val NEVER = Long.MIN_VALUE / 2
        /** 노트북 스위치가 켜졌는지 다시 묻는 간격. */
        const val PROBE_MS = 5_000L
        /** 대화에 답한 뒤 이만큼은 이름을 부르지 않아도 대화로 받는다. */
        const val TALK_MS = 10_000L
        /** 알람을 묻고 대답을 기다리는 시간. 이름을 안 부르면 [TALK_MS]까지만이다. */
        /** 첫 문장 뒤의 말을 기다리는 가장 긴 시간. */
        private const val HOLD_MS = 12_000L
        const val ALARM_MS = 60_000L
        /** 짐작한 일을 묻고(말이 끝난 뒤부터) 대답을 기다리는 시간. */
        const val OFFER_MS = 12_000L
        /** 그림을 받고 보는 데 이만큼까지 기다린다. 노트북의 번호표는 1분 동안 유효하다. */
        const val LOOK_MS = 30_000L
        /** 이름 없이 AI와 이어서 나눌 수 있는 말의 수. */
        const val FREE = 3
        val OFFER_TIPS = listOf("응", "아니")
        const val DICTATE_START = "받아 쓸게요. 끝낼 때는 그만."
        const val DICTATE_END = "받아쓰기를 끝냈어요."
        const val DICTATE_FAIL = "메모장에 적지 못해서 받아쓰기를 끝냈어요."
        private val SECRET = Regex("비밀 ?번호|비번|암호|패스워드")
        private const val LOST_MAX = 30
        private const val TAIL_MS = 2_500L
        const val DICTATE_OFF = "받아쓰기는 말로 조작을 켠 뒤에 돼요."
        const val NO_STUDY = "“공부”에 담은 일이 없어요. 화면의 '공부 한마디'에서 넣어 주세요."
        const val NO_BACK = "돌아갈 창을 모르겠어요."
        const val NO_WINDOWS = "노트북에서 창 목록을 못 받았어요."
        const val NOT_DONE = "네, 하지 않겠습니다."
        const val OFFER_OVER = "대답이 없어서 하지 않았어요."
        const val THINKING = "생각하고 있어요."
        /** 말로 조작의 큰 화면이 앞에 있다([app.linkbridge.VoiceActivity]가 적는다). */
        @Volatile var screenUp = false
        const val CALL_ME = "“이지스”를 붙여 불러 주세요."
        const val NO_VOICE = "폰에 한국어 목소리가 없어 글로만 대답합니다."
        private const val OFF_SAY = "노트북에서 말로 조작이 꺼져 있습니다."
        private const val BAD_SAY = "노트북 앱을 업데이트해 주세요."
        private const val CHOOSE = "여러 개가 있습니다. 골라 주세요."
        const val READY = "이제 돼요. 바로 말하세요."
        val OFF_HELP = "노트북 앱 [${app.linkbridge.ui.LaptopLabels.TAB_CONTROL}]에서 '${app.linkbridge.ui.LaptopLabels.VOICE}'을 켜 주세요. 켠 다음 다시 말하면 돼요."
        val OFF = VoiceProblem("노트북에서 꺼져 있어요", OFF_HELP)
    }
}
