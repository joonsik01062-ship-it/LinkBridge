package app.linkbridge.core

import app.linkbridge.core.VoiceWords.V

/**
 * 가리키는 말과 짧은 기억(순수 함수). "이 버튼 눌러"는 노트북 마우스가 있는 자리를 누르는 것이고,
 * "그 다음 거"·"방금 연 거"는 1분 안에 시킨 일([VoiceContext.prev])을 보고 푼다. 모르면 짐작하지 않고 묻는다.
 */
object VoicePoint {
    const val ASK = "무엇을 할까요? “눌러 줘”, “닫아 줘”처럼 말씀해 주세요."
    const val COLOR = "색으로는 아직 못 찾아요. 글자로 말씀해 주세요."
    const val NO_COUNT = "앞에서 몇 번째를 눌렀는지 몰라요. “두 번째 거 눌러”처럼 말씀해 주세요."
    const val NO_OPENED = "방금 연 것이 무엇인지 몰라서 안 했어요. “탭 닫아”나 “창 닫아”라고 말해 주세요."
    const val NOT_TYPING = "글 쓰기는 두 번 쓰일 수 있어 되풀이하지 않아요. 쓸 말을 다시 말해 주세요."
    const val NOT_HEAVY = "되돌리기 어려운 일은 되풀이하지 않아요. 한 번 더 또렷이 시켜 주세요."

    private const val THIS = "(?:이|저|그|요)(?:버튼|단추|거|것|아이콘|링크|글|글자|영상|동영상|메뉴|칸|그림|게시물|게시글|기사|썸네일)|(?:여기|거기|저기)(?:있는)?(?:버튼|거|것|아이콘|링크)?"
    private val HERE = Regex("(?:$THIS)(?:을|를|에|에다)?(?:좀|한번)?")
    private val TWICE = Regex("(?:$THIS)(?:을|를|에|에다)?(?:좀)?(?:두번|더블|연속|따닥|두번연속)(?:으로)?")
    private val RIGHT = Regex("(?:$THIS)(?:을|를|에|에다|에서)?(?:좀)?(?:마우스)?오른쪽(?:버튼)?(?:으로|을|를)?")
    private val COLORED = Regex("(?:빨간|빨강|파란|파랑|노란|노랑|초록|연두|녹|검은|검정|하얀|하양|흰|회|주황|보라|분홍|핑크|남|갈|하늘)색?(?:으로된|으로)?(?:버튼|단추|글씨|글자|아이콘|링크|네모|동그라미|점|거|것)(?:을|를)?(?:좀|한번)?(?:눌러|누르|클릭|터치)")

    /** 이름 없이 가리킨 자리 누르기. [b]=할 일 앞의 말. */
    internal fun press(b: String, v: V, click: Boolean): VoiceStep? {
        val x = if (click && b.endsWith("클릭")) b.removeSuffix("클릭") else if (v == V.PRESS || v == V.OPEN) b else return null
        return when { HERE.matches(x) -> VoiceStep(VoiceOp.MOUSE, "left"); TWICE.matches(x) -> VoiceStep(VoiceOp.MOUSE, "double"); RIGHT.matches(x) -> VoiceStep(VoiceOp.MOUSE, "right"); else -> null }
    }

    /** 색으로 가리킨 단추. */
    internal fun colored(q: String) = COLORED.containsMatchIn(q)

    private const val ORD = "(첫|두|세|네|다섯|여섯|일곱|여덟|아홉|열|[0-9]{1,2})번째"
    private val NUMS = listOf("첫", "두", "세", "네", "다섯", "여섯", "일곱", "여덟", "아홉", "열")
    private val OTHER = Regex("(?:아니(?:야)?)?(?:(?:그거|그게|거기|이거)?(?:아니고|말고|아니라))?$ORD(?:거|것|줄|영상|글|링크|결과)?(?:로|를|을)?(?:눌러|열어|틀어|클릭해|해)?(?:줘|줘요|주세요|줄래)?")
    private val NEXT = Regex("(?:(?:이번엔|이번에는)?그다음(?:거|것|번|줄|영상|글|링크)|다음(?:거|것|번|줄|글|링크)(?:를|을|도)?(?:좀)?(?=눌러|열어|클릭))(?:를|을|도)?(?:좀)?(?:(?:눌러|열어|클릭해|들어가)(?:줘|줘요|주세요|줄래|봐)?)?")
    private val OPENED = Regex("(?:방금|아까|좀전에|지금)?(?:내가)?(?:연|켠|띄운)(?:거|것|창|탭|프로그램|앱|사이트|페이지)(?:를|을|은)?(?:좀|다시)?(?:닫아|꺼|종료해|끝내|없애)(?:줘|줘요|주세요|줄래|봐)?")
    private val THIS_DO = Regex("(?:이거|이것|저거|그거|이걸)(?:를|을)?(?:좀)?(?:해줘|해줘요|해주세요|해줄래|부탁해|어떻게좀해줘)")
    private val AGAIN = Regex("(?:그거|이거|방금거|방금한거)?(?:다시|다시좀|다시한번|또)(?:해줘|해줘요|해주세요|해줄래|해봐)")

    internal fun wantsAgain(q: String) = AGAIN.matches(q)

    /** 앞에 시킨 일로 풀리는 말. [q]=군말을 뗀 띄어쓰기 없는 말. 없으면 null. */
    internal fun read(q: String, raw: String, ctx: VoiceContext, front: Boolean?): VoiceResult? {
        fun no(say: String) = VoiceResult.Unknown(raw, emptyList(), say)
        fun click(n: Int) = VoiceStep(VoiceOp.CLICK_N, n = n).let { if (n in 1..20) VoiceResult.Do(listOf(it), listOf("지금 화면의 ${n}번째 누르기"), raw) else no(NO_COUNT) }
        val n = ctx.prev.lastOrNull { it.op == VoiceOp.CLICK_N }?.n
        if (NEXT.matches(q) || NEXT.matches(raw.filter { it.isLetterOrDigit() })) return if (n == null) no(NO_COUNT) else click(n + 1)
        if (n != null) OTHER.matchEntire(q)?.let { m -> return click(m.groupValues[1].let { x -> x.toIntOrNull() ?: (NUMS.indexOf(x) + 1) }) }
        if (OPENED.matches(q)) return close(ctx, front)?.let { VoiceResult.Do(listOf(it), listOf(VoiceIntent.label(it)), raw) } ?: no(NO_OPENED)
        if (THIS_DO.matches(q)) return no(ASK)
        if (ctx.asked && Regex("(?:거기|이거)?(?:눌러|클릭해|클릭|누르기|열어)(?:줘|줘요|주세요|줄래|봐)?").matches(q)) return VoiceStep(VoiceOp.MOUSE, "left").let { VoiceResult.Do(listOf(it), listOf(VoiceIntent.label(it)), raw) }
        return null
    }

    /** 마지막으로 연 것을 닫는 일. 사이트는 맨 앞이 인터넷 창일 때만 탭을 닫는다. */
    private fun close(ctx: VoiceContext, front: Boolean?): VoiceStep? {
        val o = ctx.prev.lastOrNull { it.op in setOf(VoiceOp.OPEN, VoiceOp.WIN_GO, VoiceOp.URL, VoiceOp.SEARCH, VoiceOp.SEARCH_ON, VoiceOp.TAB_NEW, VoiceOp.TAB_GO, VoiceOp.WIN_NEW, VoiceOp.WIN_PRIVATE) } ?: return null
        if (o.op == VoiceOp.WIN_NEW || o.op == VoiceOp.WIN_PRIVATE) return VoiceStep(VoiceOp.WIN_CLOSE).takeIf { front == true }
        val app = (o.op == VoiceOp.OPEN || o.op == VoiceOp.WIN_GO) && VoiceWords.known(o.s ?: "")?.type != VoiceWords.Type.SITE
        return if (app) VoiceStep(VoiceOp.WIN_CLOSE, o.s) else VoiceStep(VoiceOp.TAB_CLOSE).takeIf { front == true }
    }
}
