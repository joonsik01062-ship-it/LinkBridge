package app.linkbridge.core

/**
 * "10초 앞으로"는 말 해석에서는 "한 칸 넘기기"(화살표 한 번)인데 유튜브의 한 칸은 5초다.
 * 10초라고 말했으면 노트북에 보내기 직전에 초 단위 넘기기로 바꾼다.
 */
object VoiceSeek {
    private val TEN = Regex("(?<![0-9])10 ?초|(?<![이삼사오육칠팔구] ?)십 ?초")

    fun exact(steps: List<VoiceStep>, said: String): List<VoiceStep> {
        if (!TEN.containsMatchIn(said)) return steps
        return steps.map {
            when {
                it.op == VoiceOp.MEDIA && it.s == "seekf" -> VoiceStep(VoiceOp.SEEK, "forward", 10)
                it.op == VoiceOp.MEDIA && it.s == "seekb" -> VoiceStep(VoiceOp.SEEK, "back", 10)
                else -> it
            }
        }
    }
}
