package app.linkbridge.core

import java.time.LocalDateTime

/** 대화하는 머리. */
interface TalkBrain {
    /**
     * [text]에 대한 대답을 [done]으로 한 번 준다(같은 스레드. 바로 줘도, 조금 뒤에 줘도 된다). 모르는 말이면 null.
     * 노트북에 시킨 일은 이것을 기다리지 않는다. 여기서 노트북을 움직일 수는 없다.
     */
    fun reply(text: String, now: Long, state: TalkState, done: (TalkReply?) -> Unit)
}

/** [doing]=같은 말에서 시켜서 이미 보낸 일(보여 줄 말), [linked]=노트북에 시킬 수 있다, [asking]=알람을 물어 두고 대답을 기다린다. */
data class TalkState(val linked: Boolean, val doing: List<String> = emptyList(), val asking: Boolean = false)
/** [alarm]=맞출 알람(맞췄다고는 맞춘 뒤에만 말한다), [asks]=알람을 맞출지 물었다, [known]=뜻을 알고 한 대답이다. */
data class TalkReply(val text: String, val alarm: PhoneAlarm? = null, val asks: Boolean = false, val known: Boolean = true, /** 폰 안의 AI가 만든 말이다(화면에 표시한다). */ val ai: Boolean = false)

/** 이지스의 대답 읽기. 모양이 다르면 null, 모르는 말이면 [TalkReply]도 null. */
object AegisReply {
    class Read(val reply: TalkReply?, /** 다음에 돌려줄 상태. */ val state: String)
    /** 이보다 낮으면 못 알아들은 것이다. 0.3은 "그런 일이 있으셨군요" 같은 맞장구다. */
    private const val SURE = 0.3

    fun read(raw: String): Read? = runCatching {
        val o = Json.parseObject(raw.toByteArray())
        val text = (o["text"] as? Json.Str)?.v?.trim().orEmpty()
        val state = (o["state"] as? Json.Str)?.v ?: "{}"
        val sure = ((o["confidence"] as? Json.Num)?.text?.toDoubleOrNull() ?: 0.0) >= SURE
        if (!sure || text.isEmpty()) return Read(null, state)
        val acts = (o["actions"] as? Json.Arr)?.items.orEmpty().map { it as? Json.Obj }
        fun n(a: Json.Obj, k: String) = (a[k] as? Json.Num)?.text?.toIntOrNull()
        val alarms = acts.map { a -> if (a != null && (a["type"] as? Json.Str)?.v == "alarm") { val h = n(a, "hour"); val m = n(a, "minute"); if (h in 0..23 && m in 0..59) PhoneAlarm(h!!, m!!, label = (a["label"] as? Json.Str)?.v.orEmpty().take(40)) else null } else null }
        // 우리가 못 하는 일을 하겠다고 하면 그 말을 옮기지 않는다.
        if (alarms.size > 1 || alarms.any { it == null }) return Read(TalkReply(VoiceReply.CANNOT_DO), state)
        Read(TalkReply(text, alarms.firstOrNull(), asks = Json.parseObject(state.toByteArray())["pend"] is Json.Obj), state)
    }.getOrNull()
}

/** 부르는 이름 "이지스"와 자주 잘못 받아 적히는 꼴. */
object VoiceName {
    private val NAME = Regex("^\\s*(?:(?:야|아|어|음|저기|헤이|자|네)[\\s,.!]+)?(?:(?:에이|에|이)\\s*지\\s*[스쓰즈]|이\\s*(?:집[사스]|제\\s*스)|aegis|이\\s?g스)\\s*(야|아|님|씨)?(?=[\\s,.!?~]|$)([,.!?~]*)\\s*", RegexOption.IGNORE_CASE)

    /** [rest]=이름을 뗀 말(이름만 불렀으면 빈 글), [sure]="이지스야"나 쉼표처럼 부른 것이 틀림없다. */
    class Called(val rest: String, val sure: Boolean)
    fun strip(text: String): Called? = NAME.find(text)?.let { Called(text.substring(it.range.last + 1).trim(), it.groupValues[1].isNotEmpty() || it.groupValues[2].isNotEmpty()) }
}

/** 한마디를 시킨 일과 대화로 나눈다. 시킨 일이 늘 먼저다. */
object VoiceRoute {
    /**
     * [result]=노트북 쪽 뜻, [called]=이름을 불렀다, [talk]=대화하는 머리에 줄 말(없으면 null),
     * [onlyName]=이름만 불렀다, [alarm]=폰에서 할 알람 일.
     */
    data class Heard(val result: VoiceResult, val called: Boolean, val talk: String? = null, val onlyName: Boolean = false, val alarm: VoiceAlarm.Act? = null)

    /** 나눈 조각은 또박또박 시킨 말만 받는다. 사람 말투는 [VoiceSense]가 한마디 전체를 보고 읽는다. */
    private fun said(x: String, ctx: VoiceContext) = VoiceIntent.strict(listOf(x), ctx)
    private fun said(x: List<String>, ctx: VoiceContext) = VoiceIntent.strict(x, ctx)

    private const val HELLO = "(?:안녕(?:하세요|하십니까)?|반가워(?:요)?|좋은 ?아침(?:이야|이에요)?|하이|헬로)(?: ?이지스(?:야)?)?"
    /** 인사말 하나, 또는 여러 개를 띄어 이어 한 말("안녕 반가워"). */
    private val GREETING = Regex("$HELLO(?:[\\s,.!?~]+$HELLO)*[\\s.!?~]*")

    /** [open]=방금 대화에 답해서 이름 없이도 대화로 받을 때, [clock]=지금 시각(없으면 알람을 안 받는다), [asking]=알람을 물어 두었다. */
    fun route(alternatives: List<String>, ctx: VoiceContext, open: Boolean = false, clock: LocalDateTime? = null, asking: Boolean = false): Heard =
        (if (clock != null) alternatives.firstOrNull { it.isNotBlank() }?.let { alarm(it, ctx, clock, open, asking) } else null) ?: split(alternatives, ctx, open)

    private fun alarm(first: String, ctx: VoiceContext, now: LocalDateTime, open: Boolean, asking: Boolean): Heard? {
        val name = VoiceName.strip(first)
        val called = name != null
        val text = name?.rest?.ifEmpty { null } ?: first
        (VoiceAlarm.order(text, now, called) ?: if (asking && (open || called)) VoiceAlarm.answer(text, now) else null)?.let { return Heard(VoiceResult.Ignore(first), called, alarm = it) }
        return VoiceAlarm.split(text, now) { w ->
            val x = w.joinToString(" ")
            when (val r = said(x, ctx)) {
                is VoiceResult.Do -> guard(r, first)
                is VoiceResult.Unknown -> VoiceResult.Unknown(first, emptyList(), VoiceReply.ALONE) // "노트북 끄고": 알람만 하고 그렇게 말한다
                else -> if (ends(w.last()) || w.last().endsWith("고")) VoiceResult.Ignore(first) else null
            }
        }?.let { (a, r) -> Heard(r, called, alarm = a) }
    }

    private fun split(alternatives: List<String>, ctx: VoiceContext, open: Boolean): Heard {
        val raw = alternatives.filter { it.isNotBlank() }
        val names = raw.map { VoiceName.strip(it) }
        val called = names.any { it != null }
        val first = raw.firstOrNull() ?: return Heard(VoiceResult.Ignore(""), false)
        if (!called && !open) {
            val r = VoiceIntent.strict(raw, ctx)
            val x = VoiceSense.sure(first, VoiceSense.song(first, r) ?: VoiceSense.read(first, r, ctx) ?: reason(first, r, ctx) ?: r)
            // 인사만 한 말에는 이름이 없어도 대답한다(다른 잡담은 옆 사람 말에 끼어들지 않게 이름이 있어야 한다).
            return Heard(x, false, first.takeIf { x !is VoiceResult.Do && GREETING.matches(it.trim()) })
        }
        if (names.first()?.rest?.isEmpty() == true) return Heard(VoiceResult.Ignore(first), true, onlyName = true)
        // 이름만 남는 후보도 자리를 지킨다: 둘째 후보가 첫 후보 행세를 하면 안 된다(끄기 같은 일은 첫 후보만 된다).
        val texts = raw.mapIndexed { i, t -> names[i]?.rest?.ifEmpty { null } ?: t }
        var r = said(texts, ctx)
        if (r !is VoiceResult.Do && names.first()?.sure == false) {
            // "이지스 검색해 줘": 부른 것이 아니라 그 이름을 찾으라는 말이다.
            said(first, ctx).let { w -> if (w is VoiceResult.Do && w.steps.none(VoiceIntent::heavy) && VoiceSense.sure(first, w) === w && w.steps.none(VoiceSense::restart)) return Heard(w, true) }
        }
        split(texts[0], r, ctx)?.let { (cmd, talk) -> return VoiceSense.sure(texts[0], cmd).let { x -> Heard(x, called, if (x === cmd) talk else texts[0].takeIf { called }) } }
        (VoiceSense.song(texts[0], r) ?: VoiceSense.read(texts[0], r, ctx))?.let { r = it }
        r = VoiceSense.sure(texts[0], r)
        val talk = when (val x = r) {
            is VoiceResult.Ignore -> texts[0]
            is VoiceResult.Unknown -> texts[0].takeIf { called && x.say == null }
            else -> null
        }
        return Heard(r, called, talk)
    }

    /** 까닭을 먼저 말하고 시킬 때 까닭의 끝("게임하게", "영어라 모르겠어", "좀 듣자"). [FIRM]은 노래·영상 제목에는 드문 것만. */
    private val FIRM = Regex("(?:하게|보게|받게|듣게|쓰게|니까|하자|보자|듣자|싶어|싶다|모르겠어|심심한데|심심해|같은데|됐어|닫았네|안와|안돼|거야|볼래)$")
    private val LOOSE = Regex("(?:게|자|니까|네|다|어|아|해|돼|와|데|야|려고|서|라)$")
    private val PLAIN = setOf("아까", "그거", "이거", "저거", "그리고", "하고", "에서", "마다", "보다", "처음부터")

    /**
     * 이름을 안 불렀을 때: 앞의 까닭을 떼고 끝의 시킨 일만 한다. 앞말이 시킨 일이면 떼지 않는다(하나를 빼먹는다).
     * 이미 읽은 것이 있으면 까닭이 이름·찾을 말에 섞여 들어갔을 때만 고친다. 되돌리기 어려운 일은 하지 않고 까닭을 말한다.
     */
    private fun reason(text: String, whole: VoiceResult, ctx: VoiceContext): VoiceResult? {
        if (whole is VoiceResult.Cancel || whole is VoiceResult.StopListening || whole is VoiceResult.Unknown && whole.say != null) return null
        val steps = (whole as? VoiceResult.Do)?.steps
        if (steps != null && steps.any { it.op == VoiceOp.TYPE || it.op == VoiceOp.FIND || VoiceIntent.heavy(it) }) return null
        val w = text.trim().split(Regex("\\s+"))
        if (w.size > 12 || w.any { it.startsWith("\"") || it.startsWith("“") }) return null
        for (k in minOf(w.size - 1, 6) downTo 1) {
            val end = w[k - 1].trimEnd('.', ',', '!', '?', '~', '…')
            val two = if (k >= 2) w[k - 2] + end else end
            if (end.length < 2 || end in PLAIN || end in NOT_TALK) continue // 한 글자("다 닫아"의 "다")는 까닭이 아니다
            if (steps == null) { if (!LOOSE.containsMatchIn(end) || TAKES_BACK.containsMatchIn(end)) continue }
            else if (!(FIRM.containsMatchIn(end) || FIRM.containsMatchIn(two)) || steps.none { it.s?.contains(end) == true }) continue
            val head = w.subList(0, k).joinToString(" ")
            if (said(head, ctx).let { it is VoiceResult.Do || it is VoiceResult.Cancel || it is VoiceResult.StopListening }) continue
            val cmd = said(w.subList(k, w.size).joinToString(" "), ctx) as? VoiceResult.Do ?: continue
            return guard(cmd, text)
        }
        return null
    }

    private val TALK_END = Regex("(?:니까요?|네요?|거든요?|잖아요?|겠다|니다|[었았했였됐겠웠졌왔갔났]어요?|[어아해워파려]요|까요?|어때요?|[해와워파려져라어아여돼나]서요?)$")
    private val NOT_TALK = setOf("그런데", "근데", "그러니까", "가운데", "한가운데", "아무데", "그래서", "네", "어디서", "여기서", "거기서")
    private val TAIL_END = Regex("(?:다|요|네|어|아|해|지|야|까|냐|니|데|서|든|래|워|파|려|죠)$")
    private val POLITE = Regex("(?:줘요?|주세요|줄래요?)$")
    private val TAKES_BACK = Regex("^(?:라고|라는|라며|하면|하지|아니|취소|말고|고 )|지 ?마|지 ?말|취소|하면")

    /** 띄어 쓴 한 낱말이 하던 이야기를 끝맺는가("피곤한데", "힘들었어", "심심하니까"). */
    private fun ends(w: String): Boolean {
        val x = w.trimEnd('.', ',', '!', '?', '~', '…')
        if (x in NOT_TALK || x.length < 2) return false
        val de = x.removeSuffix("요")
        if (de.endsWith("데") && de.length >= 3) { val c = de[de.length - 2]; return c in '가'..'힣' && (c - '가') % 28 == 4 }
        return TALK_END.containsMatchIn(x) && !x.endsWith("에서")
    }

    /**
     * "피곤한데 조용한 노래 틀어 줘" → (노래 틀기, "피곤한데"), "유튜브 열어 줘 심심하네" → (유튜브 열기, "심심하네").
     * 되돌리기 어려운 일은 섞인 말에서는 하지 않는다. 이름을 불렀거나 대화 중일 때만 쓴다.
     */
    private fun split(text: String, whole: VoiceResult, ctx: VoiceContext): Pair<VoiceResult, String?>? {
        if (whole is VoiceResult.Cancel || whole is VoiceResult.StopListening || whole is VoiceResult.Unknown && whole.say != null) return null
        // 받아쓸 글이나 정확히 맞아떨어진 일은 나누지 않는다.
        val steps = (whole as? VoiceResult.Do)?.steps
        if (steps != null && steps.any { it.op == VoiceOp.TYPE || it.op == VoiceOp.FIND || VoiceIntent.heavy(it) }) return null
        val w = text.trim().split(Regex("\\s+"))
        fun part(a: Int, b: Int) = w.subList(a, b).joinToString(" ")
        for (k in w.size - 1 downTo 1) {
            if (!ends(w[k - 1])) continue
            if (steps != null && steps.none { it.s?.contains(w[k - 1].trimEnd(',', '.', '!', '?')) == true }) {
                // "시끄러워서 소리 좀 줄여 줘": 까닭을 떼고 이미 제대로 읽었다. 까닭은 대화로도 넘긴다.
                if ((said(part(k, w.size), ctx) as? VoiceResult.Do)?.steps == steps && said(part(0, k), ctx) !is VoiceResult.Do) return whole to part(0, k)
                continue
            }
            // "사랑했어 틀어 줘"의 "틀어 줘"만으로는 무엇을 할지 모른다.
            if (w.subList(k, w.size).count { !Regex("줘요?|주세요|줄래요?|좀").matches(it.trimEnd('.', '!', ',')) } < 2) continue
            val head = part(0, k)
            if (said(head, ctx).let { it is VoiceResult.Do || it is VoiceResult.Cancel }) continue
            val cmd = said(part(k, w.size), ctx) as? VoiceResult.Do ?: continue
            return guard(cmd, text) to head
        }
        if (steps == null) for (k in w.size - 1 downTo 1) {
            if (!POLITE.containsMatchIn(w[k - 1].trimEnd('.', '!', ','))) continue
            val rest = part(k, w.size)
            if (TAKES_BACK.containsMatchIn(rest) || !TAIL_END.containsMatchIn(rest.trimEnd('.', '!', '?', '~')) || said(rest, ctx) !is VoiceResult.Ignore) continue
            val cmd = said(part(0, k), ctx) as? VoiceResult.Do ?: continue
            return guard(cmd, text) to rest
        }
        return null
    }

    private fun guard(cmd: VoiceResult.Do, text: String): VoiceResult =
        if (cmd.steps.any(VoiceIntent::heavy)) VoiceResult.Unknown(text, emptyList(), "되돌리기 어려운 일은 다른 말과 섞어서는 하지 않아요. “${cmd.heard}”라고만 말해 주세요.") else cmd.copy(heard = text)
}
