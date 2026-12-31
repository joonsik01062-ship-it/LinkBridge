package app.linkbridge.core

/** 폰 안의 AI. 모두 화면 스레드에서 부르고 돌려준다. */
interface PhoneAiEngine {
    /** 지금 물을 수 있는가(다 올라왔고, 뜨겁지 않고, 메모리가 넉넉하다). */
    fun ready(): Boolean
    /** [turns]=사용자와 AI가 번갈아 한 말, 마지막이 물을 말. [part]=지금까지 나온 글 전체, [end]=끝(안 되면 null). 새로 부르면 앞의 것은 그만둔다. */
    fun ask(system: String, turns: List<String>, tokens: Int, heat: Double, part: (String) -> Unit, end: (String?) -> Unit)
    /** 하던 것을 그만둔다. 그 뒤에는 돌려주지 않는다. */
    fun stop()
    /** 물은 것이 어찌 됐는지 센다: [ok]=제때 답했다. */
    fun count(ok: Boolean) {}
    /** 느린 부품(CPU)으로 도는가: 그러면 답을 두 배까지 기다린다. */
    fun slow(): Boolean = false
    /** 그림도 볼 수 있는 채로 올라와 있는가. */
    fun canSee(): Boolean = false
    /** 그림([png]) 하나를 보고 답한다. 앞에 묻던 것은 그만둔다. */
    fun see(system: String, png: ByteArray, text: String, tokens: Int, end: (String?) -> Unit) = end(null)
}

/** 규칙의 답과, 얼마나 분명한지 가를 것들. */
class RuleAnswer(val reply: TalkReply?, val matched: String = "", val topic: String = "", val sure: Double = 0.0) {
    /** 무엇보다 먼저인 답: 위급·위험·알람·시각·날짜·계산·놀이. */
    val first: Boolean get() = reply != null && (matched == "safety" || matched == "alarm" || reply.alarm != null || HELP.containsMatchIn(reply.text) ||
        matched == "core" && sure >= 0.9 && topic !in VAGUE || matched == "rule" && sure >= 0.95 && topic in HELLO)
    /** AI보다 믿을 만한 답: 정리해 둔 상식과, 못 하는 일을 못 한다고 하는 말(AI는 날씨를 지어낼 수 있다). */
    fun known(order: Boolean): Boolean = first || reply != null && (matched == "know" && sure >= 0.9 || matched == "cant" && (topic !in LAPTOP || order))
    /** 짧은 말([text])에 미리 써 둔 답이 딱 맞았다: 폰 안의 작은 AI보다 낫다. 긴 말은 낱말 하나에 잘못 걸린 때가 많아 AI가 답한다(잰 것: tools/talk-ai). */
    fun fits(text: String): Boolean = reply != null && !(topic == "근데" && text.count { it.isLetterOrDigit() } > 3) && (matched in WRITTEN && sure >= 0.85 || topic == "이지스" && sure >= 0.6) && topic !in MAKER && text.count { it.isLetterOrDigit() } <= (if (matched == "everyday") MIDDLE else SHORT)
    /** 규칙이 낱말 하나만 보고 딴 이야기를 했다(까닭을 물었는데 하라는 말, 날씨 말이 없는데 날씨): AI가 있으면 AI가 답한다. 위험하거나 위급한 말의 답은 그대로 둔다. */
    fun astray(text: String): Boolean = reply != null && matched != "safety" && reply.alarm == null && !HELP.containsMatchIn(reply.text) && (
        (matched == "words" || matched == "everyday") && WHY.containsMatchIn(text) && "세요" in reply.text ||
        matched == "core" && topic == "날짜" && SPAN.containsMatchIn(text) ||
        matched == "cant" && topic == "경기" && DID.containsMatchIn(text) ||
        ABOUT[topic]?.containsMatchIn(text) == false)
    /** 이름·해·수를 묻는데 규칙에 없는 것: 작은 AI는 그럴듯하게 지어낸다("파이썬은 김…이 만들었습니다"). 모른다고 하고 노트북에서 찾는 법을 알려 주는 규칙의 답을 쓴다. */
    fun unsure(text: String): Boolean = matched == "echo" && reply != null && "자료에 없" in reply.text && EXACT.containsMatchIn(text)
    /** 누가 만들었는지 물었다. 작은 AI는 이것을 자주 틀리게 말해서 사실대로 써 둔 말로 답한다. */
    val maker: Boolean get() = topic in MAKER
    /** 짚어 되묻거나 두루뭉술하게 맞장구친 답이다: 기다리더라도 AI의 답이 낫다. */
    val weak: Boolean get() = reply == null || matched in WEAK
    /** "다시 말해 줘": 규칙은 제가 한 말만 안다. */
    val again: Boolean get() = matched == "core" && topic == "다시"

    companion object {
        /** 위급할 때 거는 번호를 알려 주는 답. */
        private val HELP = Regex("(?<!\\d)(?:119|112|109|1388|1366)(?!\\d)")
        private val VAGUE = setOf("고르기", "다시")
        private val WRITTEN = setOf("rule", "words", "everyday", "gen")
        private const val SHORT = 12
        private val EXACT = Regex("누가 .{0,6}(만들|지었|발명|발견|그렸|세웠)|언제 ?(부터|생[겼긴]|만들|태어|시작)|며칠이|몇 ?년")
        private const val MIDDLE = 16 // 코피·화상·감기처럼 바르게 써 둔 것
        private val WHY = Regex("(^|\\s)(왜|어째서)(\\s|$)")
        private val SPAN = Regex("(일주일|한 ?달|일 ?년|[일이삼사오육칠팔구십]+월)[은는이가에엔]")
        private val DID = Regex("(내가|나 |골|하다가).*[었았했겼][어다지]")
        private val ABOUT = mapOf(
            "날씨" to Regex("날씨|비|눈|우산|바람|태풍|미세|기온|온도|더[워운울웠]|추[워운울웠]|덥|춥|하늘|밖|오늘|내일|모레|주말|지금|아침|저녁|이번|다음"),
            "수급" to Regex("수급|주식|매수|매도|기관|외국인"))
        /** 규칙은 AI가 있는 줄 모르고 답한다. */
        private val MAKER = setOf("이지스 만든 이")
        private val WEAK = setOf("", "none", "echo", "feel", "follow")
        private val HELLO = setOf("인사", "감사")
        private val LAPTOP = setOf("기기", "소리", "검색", "메모")

        fun of(raw: String, reply: TalkReply?): RuleAnswer = runCatching {
            val o = Json.parseObject(raw.toByteArray())
            RuleAnswer(reply, (o["matched"] as? Json.Str)?.v.orEmpty(), (o["topic"] as? Json.Str)?.v.orEmpty(), (o["confidence"] as? Json.Num)?.text?.toDoubleOrNull() ?: 0.0)
        }.getOrElse { RuleAnswer(reply) }
    }
}

/** 규칙으로 답하는 머리. */
interface RuleTalk { fun ask(text: String, now: Long, state: TalkState, done: (RuleAnswer) -> Unit) }

/**
 * 규칙과 폰 안의 AI를 잇는 머리. 규칙이 분명히 알면 규칙이, 아니면 AI가 답한다. AI가 없거나 늦거나 틀어지면 규칙의 답을 그대로 쓴다.
 * 나눈 말은 [KEEP]번까지 메모리에만 두고 [close]하면 지운다. 나눈 말을 묻는 말([VoiceRecall])은 그 메모리로만 답한다(AI에게 맡기면 지어낸다). 여기서 노트북을 움직이지 않는다: 짐작한 일은 [PhoneAiOrder.Offer]로 돌려주기만 한다.
 */
class PhoneAiBrain(private val rule: RuleTalk, private val ai: PhoneAiEngine, private val later: (Long, () -> Unit) -> Unit) : TalkBrain {
    sealed class Answer {
        class Say(val reply: TalkReply?) : Answer()
        class Ask(val offer: PhoneAiOrder.Offer) : Answer()
    }

    private var no = 0
    private val past = ArrayDeque<Pair<String, String>>()
    private var pastAt = 0L
    /** 사용자가 한 말과 시킨 일(오래된 것부터). "내가 방금 뭐라고 했어"에 쓴다. */
    private val said = ArrayDeque<String>()
    private val did = ArrayDeque<String>()
    /** 마지막 대답이 AI의 말이면 그 말("다시 말해 줘"에 쓴다). 규칙은 제가 한 말만 안다. */
    private var mine: String? = null

    fun ready() = ai.ready()

    fun close() { no++; ai.stop(); forget() }

    private fun forget() { past.clear(); said.clear(); did.clear(); mine = null }
    private fun expire(now: Long) { if (now - pastAt !in 0..FORGET_MS) forget() }
    private fun keep(to: ArrayDeque<String>, x: String) { to.addLast(x); while (to.size > KEEP) to.removeFirst() }

    /** 대화로 오지 않은 것을 기억해 둔다: [text]=한 말(대화로도 가면 null), [labels]=노트북에 시킨 일. 메모리에만 둔다. */
    fun note(now: Long, text: String?, labels: List<String> = emptyList()) {
        expire(now)
        if (text != null) keep(said, text)
        if (labels.isNotEmpty()) keep(did, labels.joinToString(" → "))
        pastAt = now
    }

    override fun reply(text: String, now: Long, state: TalkState, done: (TalkReply?) -> Unit) = answer(text, now, state, null, true) { done((it as? Answer.Say)?.reply) }

    /** [order]=노트북에 시키려던 말 같으면 그때의 창들. 규칙이 분명히 모르면 먼저 무엇을 시킨 것인지 짐작한다. [may]=AI를 불러도 된다(이름을 불렀거나, 답한 뒤 이어 한 말 몇 번까지). */
    fun answer(text: String, now: Long, state: TalkState, order: VoiceContext?, may: Boolean, early: (String) -> Unit = {}, done: (Answer) -> Unit) {
        // [early]=AI의 첫 문장이 나오는 대로 한 번. 그 뒤 [done]의 답은 그 문장으로 시작한다.
        val my = ++no
        ai.stop()
        expire(now)
        VoiceRecall.of(text)?.let { ask ->
            val a = VoiceRecall.answer(ask, said.toList(), past.lastOrNull()?.second, did.toList())
            mine = null
            done(Answer.Say(TalkReply(a)))
            return
        }
        keep(said, text); pastAt = now
        fun say(r: TalkReply?, byAi: Boolean = false) {
            if (my == no && r != null && r.text.isNotBlank() && r.alarm == null) { past.addLast(text to r.text); while (past.size > KEEP) past.removeFirst(); pastAt = now }
            if (my == no) mine = r?.text.takeIf { byAi }
            done(Answer.Say(r))
        }
        rule.ask(text, now, state) { r ->
            val last = mine
            when {
                my != no -> done(Answer.Say(r.reply))
                r.again && last != null -> done(Answer.Say(TalkReply(last, ai = true)))
                r.maker && ai.ready() -> say(TalkReply(MADE_BY))
                r.reply != null && (r.matched == "safety" || r.reply.alarm != null) -> say(r.reply)
                // 시키는 말 같으면 AI와 잡담하지 않는다("마우스를 못 움직입니다" 같은 거짓말이 나온다).
                state.doing.isEmpty() && VoiceCommandish.looks(text) ->
                    if (order == null || !may || !ai.ready()) say(TalkReply(VoiceReply.notDone(text)))
                    else order(my, text, order, LONG_MS) { g, _ ->
                        when {
                            g is PhoneAiOrder.Offer -> done(Answer.Ask(g))
                            g == PhoneAiOrder.Not.HEAVY -> say(TalkReply(PhoneAiOrder.HEAVY))
                            g == PhoneAiOrder.Not.CANNOT && VoiceCommandish.CANT.containsMatchIn(text) -> say(TalkReply(VoiceReply.CANNOT))
                            else -> say(TalkReply(VoiceReply.notDone(text)))
                        }
                    }
                !may || !ai.ready() -> say(r.reply)
                // "노트북 추천해 줘"를 규칙이 "노트북 부탁은 못 한다"고 읽었다: 물은 것이니 AI가 답한다.
                VoiceCommandish.asks(text) && r.reply?.let { PhoneAiText.denies(it.text) } == true -> talk(my, text, r, LONG_MS, early, ::say)
                r.astray(text) && order == null -> talk(my, text, r, LONG_MS, early, ::say)
                r.first || order == null && (r.known(false) || r.fits(text) || r.unsure(text)) -> say(r.reply)
                order == null -> talk(my, text, r, if (r.weak) LONG_MS else ALL_MS, early, ::say)
                else -> order(my, text, order, LONG_MS) { g, left ->
                    when {
                        g is PhoneAiOrder.Offer -> done(Answer.Ask(g))
                        r.known(true) || g != PhoneAiOrder.Not.CANNOT && g != PhoneAiOrder.Not.HEAVY && r.fits(text) -> say(r.reply)
                        g == PhoneAiOrder.Not.CANNOT -> say(TalkReply(VoiceReply.CANNOT))
                        g == PhoneAiOrder.Not.HEAVY -> say(TalkReply(PhoneAiOrder.HEAVY))
                        g == PhoneAiOrder.Not.TALK && ai.ready() -> talk(my, text, r, left, early, ::say)
                        else -> say(r.reply)
                    }
                }
            }
        }
    }

    /** 이름 없이 시킨 듯한 말([order]가 참일 때만 부른다)을 짐작한다. 물어볼 것이 없으면 null. */
    fun guess(text: String, ctx: VoiceContext, done: (PhoneAiOrder.Offer?) -> Unit) {
        val my = ++no
        if (!ai.ready()) { done(null); return }
        order(my, text, ctx, LONG_MS) { g, _ -> done(g as? PhoneAiOrder.Offer) }
    }

    private fun talk(my: Int, text: String, r: RuleAnswer, left: Long, early: (String) -> Unit, say: (TalkReply?, Boolean) -> Unit) {
        var head: String? = null
        val more = { soFar: String ->
            if (head == null && my == no) PhoneAiText.first(soFar)?.let { head = it; early(it) }
            PhoneAiText.enough(soFar)
        }
        ask(my, PhoneAiText.TALK, past.flatMap { listOf(it.first, it.second) } + text, PhoneAiText.TALK_TOKENS, PhoneAiText.TALK_HEAT, left, more) { raw, _ ->
            val t = raw?.let(PhoneAiText::tidy)
            val h = head
            when {
                // 첫 문장을 이미 들려줬다: 뒤가 늦거나 틀어지면 거기서 끝낸다(다른 답을 덧붙이지 않는다).
                h != null -> say(TalkReply(if (t != null && t.startsWith(h) && !PhoneAiText.claims(t) && !PhoneAiText.denies(t)) t else h, ai = true), true)
                t == null -> say(r.reply, false)
                // 하지 않은 일을 했다고 하는 답은 들려주지 않는다.
                PhoneAiText.claims(t) -> say(if (r.matched == "rule" || r.matched == "words" || r.matched == "everyday") r.reply else TalkReply(VoiceReply.CANNOT_DO), false)
                // 되는 일을 못 한다고 하는 답도 들려주지 않는다.
                PhoneAiText.denies(t) && !VoiceCommandish.asks(text) -> say(TalkReply(VoiceReply.notDone(text)), false)
                else -> say(TalkReply(t, ai = true), true)
            }
        }
    }

    private fun order(my: Int, text: String, ctx: VoiceContext, left: Long, done: (Any, Long) -> Unit) =
        ask(my, PhoneAiText.ORDER, PhoneAiText.ORDER_EXAMPLES + text, PhoneAiText.ORDER_TOKENS, 0.0, left, { false }) { raw, rest -> done(if (raw == null) PhoneAiOrder.Not.UNCLEAR else PhoneAiOrder.plan(raw, text, ctx), rest) }

    /** 모두 [left] 안에, 첫 글자는 [FIRST_MS](규칙의 답이 시원찮으면 [LONG_FIRST_MS]) 안에 와야 한다. 두 번 묻는 동안에도 모두 합쳐 처음 정한 시간을 넘지 않게 남은 시간을 돌려준다. */
    private fun ask(my: Int, system: String, turns: List<String>, tokens: Int, heat: Double, left: Long, enough: (String) -> Boolean, done: (String?, Long) -> Unit) {
        var over = false
        var first = false
        val twice = if (ai.slow()) 2 else 1
        var rest = left * twice
        val all = rest
        val firstMs = (if (left > ALL_MS) LONG_FIRST_MS else FIRST_MS) * twice
        fun end(t: String?) { if (!over) { over = true; done(t, rest / twice) } }
        fun quit() { if (!over) { if (my == no) { ai.stop(); ai.count(false) }; end(null) } }
        // 남은 시간은 반 초씩 센다: 시계를 따로 받지 않아도 된다.
        fun count() { later(STEP_MS) { if (!over) { rest -= STEP_MS; if (my != no || rest <= 0 || !first && all - rest >= firstMs) quit() else count() } } }
        count()
        ai.ask(system, turns, tokens, heat, { t -> if (!over) { if (t.isNotBlank()) first = true; if (enough(t)) { ai.stop(); ai.count(true); end(t) } } }, { t -> if (!over) { if (my == no) ai.count(t != null); end(t) } })
    }

    companion object {
        const val MADE_BY = "LinkBridge 앱 안의 이지스입니다. 말을 만드는 부분은 구글이 공개한 Gemma 모델을 씁니다."
        const val FIRST_MS = 3_000L
        const val ALL_MS = 8_000L
        /** 규칙이 시원한 답을 못 할 때는 더 기다린다(그동안 화면에 생각하고 있다고 보인다). */
        const val LONG_FIRST_MS = 6_000L
        const val LONG_MS = 12_000L
        private const val STEP_MS = 500L
        /** 기억하는 주고받은 말의 수와, 이만큼 조용하면 잊는 시간. */
        const val KEEP = 6
        const val FORGET_MS = 600_000L

        /** 시킨 말처럼 들리는 꼴과, 노트북에서만 할 이야기에 나오는 낱말. */
        private val LIKE = Regex("(?:줘요?|주세요|줄래요?|봐요?|켜|꺼|열어|닫아|틀어|내려|올려|키워|줄여|낮춰|높여|넘겨|눌러|보여|바꿔|돌려|돌려놔|멈춰|하자|가자|좀)[.!?~]*$|" +
            "화면|글씨|글자|소리|볼륨|음량|밝기|눈부[시셔신]|영상|광고|자막|페이지|노트북|컴퓨터|마우스|브라우저|크롬|유튜브|(?:^|\\s)(?:새 ?)?[탭창](?:$|[\\s을를이은도])|안 ?들[려리린]|안 ?보[여이인]")

        /** AI에게 무엇을 시킨 것인지 물을 만한 말인가. 이름을 부르지 않은 이야기([VoiceResult.Ignore])는 절대 묻지 않는다. */
        fun order(h: VoiceRoute.Heard): Boolean = h.alarm == null && !h.onlyName && when (val r = h.result) {
            is VoiceResult.Unknown -> r.say == null
            is VoiceResult.Ignore -> h.called && h.talk != null && LIKE.containsMatchIn(h.talk)
            else -> false
        }
    }
}
