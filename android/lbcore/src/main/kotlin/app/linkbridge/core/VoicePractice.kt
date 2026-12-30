package app.linkbridge.core

/** 따라 하기 연습: 안전한 말부터 하나씩. 지우기·보내기·결제·끄기는 넣지 않는다. */
object VoicePractice {
    class Step(val say: String, val watch: String)

    val STEPS = listOf(
        Step("설정 눌러", "노트북에서 마우스가 ‘설정’ 글자로 가는 것을 보세요. 화면에 ‘설정’이 없으면 [건너뛰기]."),
        Step("아래로 내려", "노트북 화면이 아래로 내려가는 것을 보세요."),
        Step("맨 위로", "노트북 화면이 맨 위로 올라가는 것을 보세요."),
        Step("번호 보여 줘", "노트북 화면에 번호가 붙는 것을 보세요."),
        Step("유튜브 열어", "노트북에 유튜브가 열리는 것을 보세요."),
    )

    /** [steps]가 [i]번째 연습 말이 시키는 일인가(같은 뜻이면 말이 조금 달라도 된다). */
    fun matches(i: Int, steps: List<VoiceStep>): Boolean {
        val want = STEPS.getOrNull(i)?.let { VoiceIntent.parse(it.say) as? VoiceResult.Do } ?: return false
        return want.steps.map { it.op to it.s } == steps.map { it.op to it.s }
    }
}
