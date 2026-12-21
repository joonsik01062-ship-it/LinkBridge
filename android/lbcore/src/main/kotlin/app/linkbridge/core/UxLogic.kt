package app.linkbridge.core

/** 조종 화면에서 뒤로가기 한 번에 세션이 끝나지 않게: 첫 번째는 안내만, [windowMs] 안에 다시 누르면 종료. 순수 로직(시험 대상). */
class BackConfirm(private val windowMs: Long = 2_000L) {
    private var last = Long.MIN_VALUE
    /** true 면 지금 종료해도 된다. false 면 "한 번 더 누르면 종료" 안내를 보인다. */
    fun shouldExit(now: Long, connected: Boolean = true): Boolean {
        if (!connected) { last = Long.MIN_VALUE; return true } // 연결 중·화면 대기 중에는 되돌릴 화면이 없으니 바로 끝낸다
        val ok = last != Long.MIN_VALUE && now - last in 0..windowMs
        last = if (ok) Long.MIN_VALUE else now
        return ok
    }
    /** 링을 닫는 뒤로가기처럼 '종료 의사'가 아닌 눌림 뒤에 시간을 처음으로 돌린다. */
    fun reset() { last = Long.MIN_VALUE }
    companion object { const val HINT = "한 번 더 누르면 화면 보기를 끝내요" }
}

/** 링 소리 항목의 상태별 라벨. 멈춘 상태(전화·이어폰 빠짐)에서 '소리 끄기'로 보이지 않게 한다. */
object AudioRingLogic {
    fun label(running: Boolean, paused: Boolean): String = when {
        running && paused -> "다시\n재생"
        running -> "소리\n끄기"
        else -> "소리\n받기"
    }
    fun desc(running: Boolean, paused: Boolean): String = when {
        running && paused -> "멈춘 소리를 다시 재생(이어폰이 빠졌거나 다른 앱이 소리를 쓴 뒤)"
        else -> "노트북 소리를 폰 이어폰·스피커로 받기(다시 누르면 끔)"
    }
}

/**
 * 소리 시작 실패·끊김 이유를 토스트로 한 번만 보이게 하는 관찰기. [observe] 를 주기적으로 불러 상태를 넣으면 보일 문구(없으면 null)를 돌려준다.
 * 같은 문구는 연달아 두 번 보이지 않고, 사용자가 직접 끈 "소리를 껐어요." 는 보이지 않는다.
 */
class AudioToastGate(private val baseline: String) {
    private var lastShown: String? = null
    private var sawActive = false
    var finished = false
        private set

    /** @param phase "IDLE"/"STARTING"/"ACTIVE"/"PAUSED" */
    fun observe(phase: String, message: String): String? {
        if (finished) return null
        when (phase) {
            "ACTIVE" -> { sawActive = true; lastShown = null }
            "STARTING" -> return null
        }
        val changed = message.isNotBlank() && message != baseline
        var out: String? = null
        if (phase == "IDLE") {
            if (changed && message != USER_OFF && message != lastShown) out = message
            finished = true
        } else if (phase == "PAUSED" && changed && message != lastShown) {
            out = message
        }
        if (out != null) lastShown = out
        return out
    }
    companion object { const val USER_OFF = "소리를 껐어요." }
}

/** 펜 호버와 손가락 끌기가 겹칠 때의 규칙(순수 로직). [fingerMode] 0 이 대기, 그 밖은 손가락 끌기·길게 누름·두 손가락 스크롤 중. */
object PenGuard {
    fun hoverAllowed(fingerMode: Int): Boolean = fingerMode == 0
}
