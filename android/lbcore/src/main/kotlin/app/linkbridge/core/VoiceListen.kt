package app.linkbridge.core

/**
 * 말로 조작의 '계속 듣기' 순서(순수 상태 기계). 화면·마이크는 [Act] 대로만 한다.
 *
 * - 한 번 켜면 끌 때까지 듣는다. 한마디가 끝나거나 못 들었거나 시간이 지나면 바로 다시 듣고, 오류가 이어지면 점점 쉬었다가 듣는다.
 * - 다른 기능이나 통화가 마이크를 쓰는 중([micTaken])에는 쉬고, 끝나면 이어 듣는다.
 * - 시키는 말이 아니면 조용히 넘긴다. [idleMs] 동안 시킨 말이 하나도 없으면 [warnMs] 앞에 알리고 끈다.
 * - 노트북이 일하는 중이면 한마디만 맡아 두었다가(새 말이 오면 바꿔서) 끝나면 보낸다. "취소"는 기다리지 않는다.
 * - 말한 글은 [last] 하나만 화면용으로 들고 있고 꺼지면 지운다. 저장하지 않는다.
 *
 * 모든 함수는 한 스레드(화면)에서 부르고, 돌려받은 [Act]를 순서대로 한다. [now]는 뒤로 가지 않는 시계(ms).
 */
class VoiceListen(
    private val idleMs: Long = 10 * 60_000L,
    private val warnMs: Long = 60_000L,
    /** 노트북이 답을 안 줄 때 기다림을 푸는 시간. */
    private val busyMs: Long = 60_000L,
    private val newId: () -> String = VoiceMessages::newId,
) {
    sealed class Act {
        /** [delayMs] 뒤에 듣기를 시작한다. [turn]은 그 듣기의 번호: 결과를 돌려줄 때 같이 준다(옛 듣기의 늦은 결과를 버리려고). */
        data class Listen(val turn: Int, val delayMs: Long) : Act()
        /** 지금 듣던 것과 예약한 듣기를 그만둔다. */
        object StopMic : Act()
        /** 노트북으로 보낸다(VOICE_RUN). [labels]는 단계마다 보여 줄 말. */
        data class Run(val id: String, val steps: List<VoiceStep>, val labels: List<String>, val unnamed: Boolean = false) : Act()
        /** 하던 것과 예약된 끄기를 멈춘다(VOICE_RUN cancel). */
        data class Cancel(val id: String) : Act()
        /** 한 줄 보여 주기. [tips]는 누르면 그대로 시키는 말. */
        data class Show(val text: String, val tips: List<String> = emptyList()) : Act()
        /** 새 말이 와서 앞에 끝난 일의 결과를 지운다(지금 결과로 잘못 보이지 않게). */
        object Clear : Act()
        /** 하던 일의 답을 더 받을 수 없다. 끝나지 않은 단계는 안 된 것으로 보인다. */
        data class Lost(val text: String) : Act()
        /** 꺼짐. [why]를 보여 준다. */
        data class Off(val why: String) : Act()
    }

    enum class Fail { /** 아무 말도 못 들음·시간 지남. */ SILENCE, /** 네트워크·인식기 바쁨 등. */ TROUBLE, /** 마이크 권한 없음. */ NO_PERMISSION, /** 이 폰은 말 인식을 못 함. */ UNSUPPORTED }

    var on = false; private set
    /** 마지막으로 알아들은 말(화면용). */
    var last: String = ""; private set
    /** 노트북이 하는 중인 요청 번호. */
    var running: String? = null; private set
    /** 노트북이 마지막에 물어본 이름들. */
    var choices: List<String> = emptyList(); private set
    val waiting: Boolean get() = queued != null
    val paused: Boolean get() = on && taken

    private var turn = 0
    private var listening = false
    private var taken = false
    private var trouble = 0
    private var lastCommand = 0L
    private var warned = false
    private var sentAt = 0L
    private var queued: VoiceResult.Do? = null
    /** 새 말 때문에 멈추라고 한 넘기기. 그것이 어떻게 끝나든 맡아 둔 말은 한다. */
    private var interrupted: String? = null
    /** 끄기·다시 시작이 예약되어 "멈춰"가 취소여야 하는 때까지. */
    private var powerUntil = 0L
    /** 마지막 끄기·다시 시작·재우기의 번호: 끝난 뒤에 멈췄다는 소식이 와도 알린다. */
    private var heavyId: String? = null
    private var cancelId: String? = null
    /** 예약해 둔 끄기·잠그기가 될 때까지(몇 분 남았는지 물을 수 있다). */
    private var timerUntil = 0L
    /** "한 번 더"에 다시 할 것. 되돌리기 어려운 일 뒤에는 비운다. */
    private var again: List<VoiceStep> = emptyList()
    /** "그 다음 거"·"방금 연 거"를 풀 때 보는 마지막 일. [MEMORY_MS]가 지나거나 끄면 잊는다. 받아쓴 글은 담지 않는다. */
    private var prev: List<VoiceStep> = emptyList()
    private var noAgain: String? = null
    private var prevAt = 0L
    /** "무엇을 할까요?"라고 물은 뒤 할 일만 말해도 되는 때까지. */
    private var askUntil = 0L
    /** 노트북 화면의 번호를 말해도 되는 때까지. */
    private var numbersUntil = 0L
    private var searched: String? = null
    private var searchedAt = 0L
    /** "필기할게"로 멈춰 둔 것을 "다 썼어"로 다시 틀 수 있는 때까지. */
    private var notingUntil = 0L
    /** 돋보기를 켠 뒤 "원래대로"가 끄기인 때까지. 듣기를 꺼도 돋보기는 남는다. */
    private var magnifiedUntil = 0L
    /** 보낸 일의 단계들(안 된 단계가 무엇이었는지 보려고). */
    private var steps: List<VoiceStep> = emptyList()

    /** 지금 상태를 얹은 해석 도움말. */
    fun context(base: VoiceContext, now: Long): VoiceContext = base.copy(busy = base.busy || running != null || now < powerUntil, choices = base.choices.ifEmpty { choices }, last = again.takeIf { now - prevAt < MEMORY_MS }.orEmpty(), prev = prev.takeIf { now - prevAt < MEMORY_MS }.orEmpty(), noAgain = noAgain.takeIf { now - prevAt < MEMORY_MS }, asked = now < askUntil,
        numbers = now < numbersUntil, searched = searched.takeIf { now - searchedAt < SEARCH_MS }, noting = now < notingUntil, magnified = now < magnifiedUntil, timer = now < timerUntil, power = now < powerUntil || running != null && running == heavyId)

    fun turnOn(now: Long): List<Act> {
        if (on) return emptyList()
        on = true; trouble = 0; lastCommand = now; warned = false; last = ""
        return listOf(Act.Show(START)) + listen(0)
    }

    /** 끈다. 이미 노트북에 보낸 일은 그대로 끝난다. */
    fun turnOff(why: String = "말로 조작을 껐어요"): List<Act> {
        if (!on) return emptyList()
        on = false; listening = false; turn++; queued = null; last = ""; choices = emptyList(); again = emptyList(); prev = emptyList(); noAgain = null; askUntil = 0; numbersUntil = 0; searched = null; notingUntil = 0; steps = emptyList()
        return listOf(Act.StopMic, Act.Off(why))
    }

    /** 인식 결과. [alternatives]는 좋은 것부터. */
    fun heard(turn: Int, alternatives: List<String>, base: VoiceContext, now: Long): List<Act> = heard(turn, base, now) { VoiceIntent.parse(alternatives, it) }

    /** 위와 같되 뜻풀이를 [read]가 한다(이름을 떼고 대화와 나누는 [VoiceRoute]). */
    fun heard(turn: Int, base: VoiceContext, now: Long, read: (VoiceContext) -> VoiceResult): List<Act> {
        if (!current(turn)) return emptyList()
        listening = false; trouble = 0
        val r = read(context(base, now))
        return take(r, now) + (if (on) listen(0) else emptyList())
    }

    /** 이 결과를 지금 받아도 되는가(옛 듣기의 늦은 결과가 아닌가). */
    fun current(turn: Int): Boolean = on && listening && turn == this.turn

    /** 가리킨 창에 이미 시킨 말([text]): 해석하지 않고 이어 듣는다. */
    fun handled(turn: Int, text: String, now: Long): List<Act> {
        if (!current(turn)) return emptyList()
        listening = false; trouble = 0; command(now); last = text
        return listen(0)
    }

    /** 화면에서 권하는 말이나 예시를 눌렀을 때. 듣기가 꺼져 있어도 한 번 시킬 수 있다. */
    fun tapped(text: String, base: VoiceContext, now: Long): List<Act> = tapped(listOf(text), base, now)

    /** 음성 입력 창으로 한 번 말했을 때(후보 여럿). */
    fun tapped(alternatives: List<String>, base: VoiceContext, now: Long): List<Act> = tapped(base, now) { VoiceIntent.parse(alternatives, it) }
    fun tapped(base: VoiceContext, now: Long, read: (VoiceContext) -> VoiceResult): List<Act> = take(read(context(base, now)), now)

    /** 시킨 일이 아니라 우리에게 건 말([text])이다: 조용해서 꺼지지 않게 하고 화면에 보일 말로 둔다. */
    fun talked(text: String, now: Long) { command(now); last = text }

    private fun take(r: VoiceResult, now: Long): List<Act> {
        when (r) {
            is VoiceResult.Ignore -> return emptyList()
            is VoiceResult.Unknown -> { last = r.heard; if (r.say == VoicePoint.ASK) askUntil = now + ASK_MS; return (if (running == null) listOf(Act.Clear) else emptyList()) + Act.Show(r.say ?: "\"${r.heard}\" 못 알아들었어요", r.suggestions) }
            is VoiceResult.StopListening -> return if (on) turnOff() else emptyList()
            is VoiceResult.Cancel -> {
                command(now); last = r.heard; queued = null; running = null; powerUntil = 0; timerUntil = 0; heavyId = null; choices = emptyList()
                val id = newId()
                cancelId = id
                return listOf(Act.Cancel(id), Act.Show("멈출게요"))
            }
            is VoiceResult.Do -> {
                command(now); last = r.heard
                if (running != null) {
                    queued = r
                    // "계속 내려"는 30초를 붙잡는다: 다른 것을 시키면 넘기기를 멈추고 바로 한다.
                    if (steps.singleOrNull()?.op == VoiceOp.SCROLL_AUTO) {
                        interrupted = running
                        return listOf(Act.Cancel(newId()), Act.Show("넘기기를 멈추고 할게요: ${r.labels.joinToString(" → ")}"))
                    }
                    return listOf(Act.Show("앞에 시킨 일이 끝나면 할게요: ${r.labels.joinToString(" → ")}"))
                }
                return send(r, now)
            }
        }
    }

    private fun command(now: Long) { lastCommand = now; warned = false }

    private fun send(r: VoiceResult.Do, now: Long): List<Act> {
        val id = newId()
        running = id; sentAt = now; choices = emptyList()
        if (r.steps.any { it.op in POWER }) heavyId = id
        val heavy = r.steps.any(VoiceIntent::heavy)
        val typed = r.steps.any { it.op == VoiceOp.TYPE }
        again = if (heavy || typed) emptyList() else r.steps
        noAgain = if (heavy) VoicePoint.NOT_HEAVY else if (typed) VoicePoint.NOT_TYPING else null
        prev = r.steps.filter { it.op != VoiceOp.TYPE && it.op != VoiceOp.TRANSLATE }; prevAt = now; askUntil = 0
        for (s in r.steps) if (s.op in VoiceMore.NUMBERS) numbersUntil = if (s.s == "hide") 0 else now + MEMORY_MS else if (s.op in ELSEWHERE) numbersUntil = 0
        for (s in r.steps) if (s.op == VoiceOp.TIMER) timerUntil = now + (s.n ?: 0) * 60_000L else if (s.op == VoiceOp.TIMER_CANCEL) timerUntil = 0
        for (s in r.steps) if (s.op == VoiceOp.MAGNIFY) magnifiedUntil = if (s.s == "on") now + MAGNIFY_MS else 0
        steps = prev
        VoiceStudy.searched(r.steps)?.let { searched = it; searchedAt = now }
        if (r.steps.singleOrNull() == PAUSE && VoiceStudy.pauses(r.heard)) notingUntil = now + NOTE_MS
        else if (r.steps.any { it.op == VoiceOp.MEDIA }) notingUntil = 0
        return listOf(Act.Run(id, r.steps, r.labels, r.unnamed), Act.Show(r.labels.joinToString(" → ")))
    }

    /** 못 들었거나 인식 오류. */
    fun failed(turn: Int, why: Fail): List<Act> {
        if (!on || !listening || turn != this.turn) return emptyList()
        listening = false
        return when (why) {
            Fail.SILENCE -> { trouble = 0; listen(SILENCE_MS) }
            Fail.TROUBLE -> {
                trouble++
                val wait = minOf(MAX_WAIT_MS, FIRST_WAIT_MS shl minOf(trouble - 1, 10))
                (if (trouble == 3) listOf(Act.Show("잘 안 들려요. 인터넷이나 마이크를 확인해 주세요")) else emptyList()) + listen(wait)
            }
            Fail.NO_PERMISSION -> turnOff("마이크를 쓸 수 있게 허락해 주세요")
            Fail.UNSUPPORTED -> turnOff("이 폰에서는 말 인식을 쓸 수 없어요")
        }
    }

    /** 다른 기능(받아쓰기·녹음)이나 통화가 마이크를 쓰는 중인가. */
    fun micTaken(busy: Boolean): List<Act> {
        if (busy == taken) return emptyList()
        taken = busy
        if (!on) return emptyList()
        if (busy) { listening = false; turn++; return listOf(Act.StopMic) }
        return listen(RESUME_MS)
    }

    private fun listen(delay: Long): List<Act> {
        if (!on || taken) return emptyList()
        listening = true
        return listOf(Act.Listen(++turn, delay))
    }

    /** 노트북이 보낸 상태. 지금 요청이 아니면 버린다. */
    fun state(s: VoiceMessages.State, now: Long): List<Act> {
        if (s.id != running) return late(s)
        if (s.choices.isNotEmpty()) choices = s.choices
        sentAt = now // 소식이 오는 동안은 기다린다
        val out = ArrayList<Act>()
        val at = steps.getOrNull(s.i)?.op
        val lost = s.st == VoiceMessages.St.FAIL && s.choices.isEmpty() && at in LOOKS
        if (s.st.terminal || s.msg != null) out += Act.Show(VoiceMessages.stateText(s), if (lost) listOf(VoiceMore.SHOW_NUMBERS) else s.choices)
        if (s.st.terminal) {
            // 멈추지 못했으면 "다 썼어"로 틀지 않는다.
            if (s.st != VoiceMessages.St.DONE && steps.singleOrNull() == PAUSE) notingUntil = 0
            // 안 눌러진 번호·옆·색 뒤에는 노트북이 번호를 새로 붙인다. 바로 눌렀으면 번호는 없다.
            if (s.st == VoiceMessages.St.FAIL && (at == VoiceOp.MARK || at in VoiceMore.NUMBERS && s.choices.isNotEmpty())) numbersUntil = now + MEMORY_MS
            else if (steps.lastOrNull { it.op in VoiceMore.NUMBERS }.let { it != null && it.op != VoiceOp.MARKS && it.op != VoiceOp.LOOK }) numbersUntil = 0
            running = null
            if (s.id == heavyId) { if (s.st == VoiceMessages.St.DONE) powerUntil = now + POWER_MS else heavyId = null }
            out += next(s.st == VoiceMessages.St.DONE || s.id == interrupted, now)
        }
        return out
    }

    /** 이미 끝난 줄 안 일의 소식: 예약된 끄기가 멈췄거나, "취소"의 답이다. */
    private fun late(s: VoiceMessages.State): List<Act> {
        if (s.id == cancelId && s.st.terminal) { cancelId = null; return if (running == null) listOf(Act.Show(VoiceMessages.stateText(s))) else emptyList() }
        if (s.id != heavyId || s.st == VoiceMessages.St.OK || s.st == VoiceMessages.St.DONE) return emptyList()
        heavyId = null; powerUntil = 0
        return (if (running == null) listOf(Act.Clear) else emptyList()) + Act.Show(VoiceMessages.stateText(s))
    }

    /** 맡아 둔 말을 보낸다. */
    private fun next(ok: Boolean, now: Long): List<Act> {
        val q = queued ?: return emptyList()
        queued = null
        // 앞의 일이 실패했으면 그 뒤에 이어서 시킨 말도 뜻이 달라질 수 있어 하지 않는다.
        return if (ok) send(q, now) else listOf(Act.Show("앞의 일이 안 돼서 \"${q.heard}\"는 하지 않았어요", listOf(q.heard)))
    }

    /** 보내지 못했다(연결 끊김). */
    fun sendFailed(id: String): List<Act> {
        if (id != running) return emptyList()
        running = null; queued = null; powerUntil = 0
        return listOf(Act.Lost(LOST), Act.Show(LOST))
    }

    /** 1초쯤마다 부른다: 오래 조용하면 끄기, 답 없는 노트북 기다림 풀기. */
    fun tick(now: Long): List<Act> {
        val out = ArrayList<Act>()
        if (running != null && now - sentAt >= busyMs) {
            running = null
            out += Act.Lost(NO_REPLY)
            out += Act.Show(NO_REPLY)
            out += next(false, now)
        }
        if (!on) return out
        val quiet = now - lastCommand
        if (quiet >= idleMs) return out + turnOff("오래 시킨 말이 없어서 껐어요")
        if (!warned && quiet >= idleMs - warnMs) { warned = true; out += Act.Show("${maxOf(1, (idleMs - quiet + 59_999) / 60_000)}분 뒤에 듣기를 끌게요. 계속하려면 아무거나 시켜 주세요") }
        return out
    }

    companion object {
        private val POWER = setOf(VoiceOp.SHUTDOWN, VoiceOp.RESTART, VoiceOp.SLEEP)
        /** 이름·색·순서로 찾아 누르는 일: 못 찾으면 번호를 권한다. */
        private val LOOKS = setOf(VoiceOp.CLICK, VoiceOp.CLICK_N, VoiceOp.CLICK_NEAR, VoiceOp.CLICK_COLOR)
        /** 다른 화면으로 가는 일: 앞의 번호는 더 쓰지 않는다. */
        private val ELSEWHERE = setOf(VoiceOp.OPEN, VoiceOp.URL, VoiceOp.SEARCH, VoiceOp.SEARCH_ON, VoiceOp.TAB_NEW, VoiceOp.TAB_CLOSE, VoiceOp.TAB_REOPEN, VoiceOp.TAB_NEXT, VoiceOp.TAB_PREV, VoiceOp.TAB_LAST, VoiceOp.TAB_N, VoiceOp.TAB_GO, VoiceOp.WIN_GO, VoiceOp.WIN_CLOSE, VoiceOp.WIN_NEXT, VoiceOp.WIN_NEW, VoiceOp.WIN_PRIVATE, VoiceOp.DESKTOP)
        const val START = "끄려면 “말로 조작 꺼”"
        const val LOST = "노트북과 연결이 끊겼어요. 다시 연결한 뒤 말해 주세요."
        const val NO_REPLY = "노트북이 답이 없어요. 연결을 확인한 뒤 다시 말해 주세요."
        const val MEMORY_MS = 60_000L
        const val SEARCH_MS = 600_000L
        const val NOTE_MS = 1_800_000L
        const val MAGNIFY_MS = 600_000L
        private val PAUSE = VoiceStep(VoiceOp.MEDIA, "pause")
        const val ASK_MS = 10_000L
        const val SILENCE_MS = 200L
        const val RESUME_MS = 300L
        const val FIRST_WAIT_MS = 500L
        const val MAX_WAIT_MS = 30_000L
        /** 노트북이 끄기 전에 기다리는 시간(10초)에 여유를 더한 것. */
        const val POWER_MS = 12_000L
    }
}
