package app.linkbridge.core

/**
 * 손이 덜 가는 일을 시키는 말: "여기 크게 보여 줘"·"원래대로", "계속 내려"·"계속 올려"("그만"에 멈춤),
 * "이 문제 저장해"(화면을 찍어 공부 폴더에), "이 파일 폰으로 보내"(노트북이 이름을 보이고 번호를 확인받는다).
 * 노트북이 [VoiceMessages.FLOW_FEATURE]를 알 때만 보낸다.
 */
object VoiceFlow {
    private const val TAIL = "(?:줘|줘요|주세요|줄래|봐|봐줘|봐요)?"
    private const val HERE = "(?:여기|여길|거기|이부분|그부분|이쪽|이곳)(?:를|을)?(?:좀)?"
    private val ZOOM = Regex("(?:$HERE(?:더)?(?:크게|확대)(?:해|해서)?(?:보여|볼래)?$TAIL|(?:확대경|돋보기)(?:를)?(?:켜|켜줘|켜주세요))")
    private val MORE = Regex("(?:좀)?더(?:크게|확대)(?:해|해서)?(?:보여)?$TAIL")
    private val OFF = Regex("(?:(?:확대경|돋보기)(?:를)?(?:꺼|끄기|닫아|그만)|확대(?:를)?(?:꺼|그만))$TAIL")
    /** 확대해 둔 동안에만 확대를 끄는 말이다(아니면 '되돌리기'·'원래 크기' 그대로). */
    private val BACK = Regex("(?:(?:이제|다시)?원래(?:대로|크기로?)(?:해|돌려|보여)?|확대(?:를)?취소(?:해)?)$TAIL")
    private val SCROLL = Regex("(?:화면|페이지|스크롤)?(?:을|를)?(?:계속|쭉계속)(?:천천히)?(?:(위|아래)로)?(?:스크롤)?(?:(내려|올려)|해)$TAIL")
    private val SHOT = Regex("(?:이|지금|여기)(?:문제|문제화면)(?:를|을)?(?:좀)?(?:저장(?:해)?|찍어(?:놔|둬)?|캡처(?:해)?)$TAIL")
    private val SEND = Regex("(?:이|이거|선택한|고른)(?:파일|사진|문서)(?:을|를)?(?:좀)?(?:내)?(?:폰|핸드폰|휴대폰|스마트폰)(?:으로|에)(?:좀)?(?:보내|전송해|옮겨)$TAIL")

    /** [VoiceIntent]가 보통 읽기보다 먼저 본다. 해당 없으면 null. */
    fun read(raw: String, ctx: VoiceContext): VoiceResult? {
        if (raw.trim().endsWith("?")) return null
        val c = VoiceTaught.key(raw)
        fun go(x: VoiceStep) = VoiceResult.Do(listOf(x), listOf(VoiceIntent.label(x)), raw)
        if (ZOOM.matches(c) || ctx.magnified && MORE.matches(c)) return go(VoiceStep(VoiceOp.MAGNIFY, "on"))
        if (OFF.matches(c) || ctx.magnified && BACK.matches(c)) return go(VoiceStep(VoiceOp.MAGNIFY, "off"))
        SCROLL.matchEntire(c)?.let { m ->
            val way = m.groupValues[1]
            val verb = m.groupValues[2]
            // "계속해"만으로는 넘기기가 아니다.
            if (verb.isEmpty() && (way.isEmpty() || "스크롤" !in c)) return null
            return go(VoiceStep(VoiceOp.SCROLL_AUTO, if (way == "위" || way.isEmpty() && verb == "올려") "up" else "down"))
        }
        if (SHOT.matches(c)) return go(VoiceStep(VoiceOp.STUDY_SHOT))
        if (SEND.matches(c)) return go(VoiceStep(VoiceOp.SEND_FILE))
        return null
    }
}
