package app.linkbridge.core

/**
 * "공부" 한마디로 폰에서 정해 둔 여러 일. 담을 수 있는 것은 열기·찾기·창 놓기·소리·밝기처럼 되돌리기 쉬운 것뿐이다
 * (허락한 것만 담는다: 지우기·끄기·닫기·보내기·누르기·적기는 못 담는다). 말한 그대로를 폰에만 두고 할 때마다 다시 읽는다.
 */
object VoiceRoutine {
    private val ASK = Regex("공부(?:시작(?:해|해줘|하자)?|해(?:줘|줘요)?|하자|할게|할래|모드(?:켜(?:줘)?)?)?")
    private val OK = setOf(
        VoiceOp.OPEN, VoiceOp.URL, VoiceOp.SEARCH, VoiceOp.SEARCH_ON, VoiceOp.TAB_NEW, VoiceOp.TAB_GO, VoiceOp.WIN_GO,
        VoiceOp.WIN_MIN, VoiceOp.WIN_MAX, VoiceOp.WIN_LEFT, VoiceOp.WIN_RIGHT, VoiceOp.DESKTOP, VoiceOp.FULLSCREEN,
        VoiceOp.VOL, VoiceOp.BRIGHT, VoiceOp.ZOOM, VoiceOp.ZOOM_SET, VoiceOp.CAPTION, VoiceOp.SPEED_SET, VoiceOp.MEDIA,
    )
    private val MEDIA = setOf("play", "pause", "next", "prev")
    private const val MAX_LEN = 60
    const val CANNOT = "여기에는 열기·찾기·창 놓기·소리·밝기 같은 일만 담아요. 지우기·끄기·닫기·보내기·누르기·글쓰기는 담지 않아요."
    const val NOT_HEARD = "무슨 일인지 못 알아들었어요. “유튜브 열어”처럼 시키는 말로 적어 주세요."
    const val TOO_MANY = "한 번에 할 수 있는 일은 ${VoiceMessages.MAX_STEPS}가지까지예요."

    fun asks(text: String): Boolean = ASK.matches(VoiceTaught.key(text))

    private fun steps(sentence: String): List<VoiceStep>? = (VoiceRoute.route(listOf(sentence), VoiceContext()).result as? VoiceResult.Do)?.steps

    private fun allowed(steps: List<VoiceStep>) = steps.withIndex().all { (i, s) ->
        when (s.op) {
            VoiceOp.MEDIA -> s.s in MEDIA
            // 누르기는 "유튜브에서 ○○ 틀어"의 첫 번째 결과만.
            VoiceOp.CLICK_N -> steps.getOrNull(i - 1)?.op == VoiceOp.SEARCH_ON
            else -> s.op in OK
        }
    }

    /** 담아 둔 일(한 줄에 하나). [load]·[save]는 폰의 저장소. */
    class Book(private val load: () -> String?, private val save: (String) -> Unit) {
        fun all(): List<String> = load().orEmpty().split('\n').filter { it.isNotBlank() }

        /** 담았으면 null, 아니면 못 담는 까닭. */
        fun add(sentence: String): String? {
            val x = sentence.replace('\n', ' ').trim()
            val s = steps(x)
            if (x.length > MAX_LEN || s == null) return NOT_HEARD
            if (!allowed(s) || VoiceTaught.secret(x)) return CANNOT
            if (all().sumOf { steps(it)?.size ?: 0 } + s.size > VoiceMessages.MAX_STEPS) return TOO_MANY
            save((all() + x).joinToString("\n"))
            return null
        }

        fun remove(i: Int) = save(all().filterIndexed { k, _ -> k != i }.joinToString("\n"))

        /** 지금 할 일. 담은 것이 없으면 null. 그사이 읽기가 달라져 담을 수 없게 된 줄은 하지 않는다. */
        fun plan(heard: String): VoiceResult.Do? {
            val all = all().mapNotNull { x -> steps(x)?.takeIf(::allowed) }.flatten().take(VoiceMessages.MAX_STEPS)
            return if (all.isEmpty()) null else VoiceResult.Do(all, all.map { VoiceIntent.label(it) }, heard)
        }
    }
}
