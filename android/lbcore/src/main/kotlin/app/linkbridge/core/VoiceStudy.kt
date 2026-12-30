package app.linkbridge.core

/**
 * 공부할 때 쓰는 말: "네이버에서도"(방금 찾은 말을 거기서도), "필기할게"(영상 멈춤)·"다 썼어"(5초 앞부터 다시).
 * 기억은 [VoiceListen]이 하고 [VoiceContext]로 준다.
 */
object VoiceStudy {
    const val BACK_S = 5
    private const val ASK = "(?:해)?(?:봐)?(?:줘|줘요|주세요|줄래)?"
    private val ALSO = Regex("(네이버|구글|유튜브|다음|쿠팡)(?:(?:에서|에|으로|로)도|도)(?:(?:검색|찾아|알아)$ASK)?")
    private val PAUSE = Regex("(?:나)?(?:이제)?(?:잠깐)?(?:만)?(?:좀)?(?:필기(?:좀)?(?:할게|할게요|하게|할래|하자|할테니까)|적을게|받아적을게)(?:(?:영상)?(?:좀)?(?:멈춰)(?:줘)?)?")
    private val RESUME = Regex("(?:나)?(?:이제)?(?:필기(?:를)?)?(?:다)(?:썼어|썼어요|썼다|적었어|적었어요|했어|했어요)")

    fun pauses(text: String): Boolean = PAUSE.matches(VoiceTaught.key(text))

    /** [VoiceIntent]가 보통 읽기보다 먼저 본다. 해당 없으면 null. */
    fun read(raw: String, ctx: VoiceContext): VoiceResult? {
        if (raw.trim().endsWith("?")) return null
        val c = VoiceTaught.key(raw)
        fun go(vararg x: VoiceStep) = VoiceResult.Do(x.toList(), x.map { VoiceIntent.label(it) }, raw)
        ALSO.matchEntire(c)?.let { m ->
            val q = ctx.searched ?: return VoiceResult.Unknown(raw, emptyList(), "방금 찾은 말이 없어요. “네이버에서 날씨 검색”처럼 말해 주세요.")
            return go(VoiceStep(VoiceOp.SEARCH_ON, m.groupValues[1] + "\n" + q))
        }
        if (PAUSE.matches(c)) return go(VoiceStep(VoiceOp.MEDIA, "pause"))
        // 우리가 멈춘 것이 없으면 그냥 하는 말이다. 먼저 재생하고 되감는다: 되감기가 안 되는 곳이어도 영상은 다시 나온다.
        if (ctx.noting && RESUME.matches(c)) return go(VoiceStep(VoiceOp.MEDIA, "play"), VoiceStep(VoiceOp.SEEK, "back", BACK_S))
        return null
    }

    /** 검색 단계에서 찾은 말. 검색이 아니면 null. */
    fun searched(steps: List<VoiceStep>): String? = steps.lastOrNull { it.op == VoiceOp.SEARCH || it.op == VoiceOp.SEARCH_ON }?.s?.substringAfter('\n')
}
