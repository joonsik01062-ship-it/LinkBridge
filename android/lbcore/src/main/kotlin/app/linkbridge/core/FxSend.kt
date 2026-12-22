package app.linkbridge.core

/**
 * 미래 도구가 노트북에 보낸 명령이 지금 어디까지 갔는지 한 줄로(순수). "보냈어요"만 보이고 노트북에서는 승인 창이 기다리거나
 * 스위치가 꺼져 거절된 것이 '아무 일도 안 일어남'으로 보이던 것을 막는다.
 */
object FxSendText {
    enum class Phase { SENDING, WAITING, RUNNING, DONE, ERROR }

    /** 매번 승인하지 않아도 되게 하는 방법(노트북 앱의 실제 이름). */
    const val DIRECT_HINT = "화면 잠금·음량·음소거는 노트북 확인 없이 바로 실행돼요(노트북 앱을 이번 판으로 바꾼 뒤부터). 주소 열기는 노트북에서 [허용]을 눌러야 해요."

    fun line(phase: Phase, message: String): String = when (phase) {
        Phase.SENDING -> "노트북으로 보내는 중…"
        Phase.WAITING -> "아직 실행 안 됨: 노트북 화면의 승인 창에서 [허용]을 눌러야 해요."
        Phase.RUNNING -> "노트북에서 실행 중이에요."
        Phase.DONE -> "노트북에서 실행했어요."
        Phase.ERROR -> "실행 안 됨: " + message.ifBlank { "이유를 알 수 없어요." }
    }
}
