package app.linkbridge.core

/** 조종 세션(핸드폰 마우스·노트북 화면)이 끊겼을 때 다시 이을지 정하는 순수 규칙(시험 대상). */
object ResumePolicy {
    /** 자동 시도 사이의 기다림. 개수가 곧 자동 시도 횟수다. */
    val DELAYS_MS = listOf(1_000L, 2_000L, 4_000L)

    /** 시도마다 노트북과의 직접 연결이 돌아오기를 기다리는 한도. 넘으면 그냥 보내 보고 실패로 센다. */
    const val LINK_WAIT_MS = 8_000L

    /** 영상이 이만큼 안 오면 '멈춤' 띠를 보인다. 노트북은 화면이 그대로여도 1초마다 한 장을 보낸다. */
    const val STALL_MS = 3_000L

    /** 연결 문제만 다시 잇는다. 사용자가 나감·노트북의 거절·해제·모르는 이유는 잇지 않는다. */
    private val RETRYABLE = setOf("timeout", "send_failed", "wifi_lost", "peer_gone")

    fun retryable(reason: String): Boolean = reason in RETRYABLE

    /** 노트북이 보낸 끝내기 이유. 연결 문제처럼 보이는 말이나 `user` 여도 노트북이 끝낸 것이므로 다시 잇지 않는 `peer_stop` 으로 바꾼다. */
    fun fromPeer(reason: String?): String = if (reason == null || reason == "user" || retryable(reason)) "peer_stop" else reason

    fun stalled(nowMs: Long, lastFrameMs: Long): Boolean = lastFrameMs > 0L && nowMs - lastFrameMs >= STALL_MS

    /** 화면이 보이고 폰이 켜져 있고 잠겨 있지 않을 때만 새 세션을 청한다(잠금 화면에서 입력 길이 열리지 않게). */
    fun mayAttempt(visible: Boolean, interactive: Boolean, keyguardLocked: Boolean): Boolean = visible && interactive && !keyguardLocked
}

/** 화면 하나의 재연결 상태. [live] 를 한 번이라도 지난 세션만 다시 잇는다(처음 연결 실패는 지금처럼 닫는다). */
class Resume(private val delays: List<Long> = ResumePolicy.DELAYS_MS) {
    sealed class Step {
        /** 화면을 닫는다. */
        object Close : Step()
        /** [delayMs] 뒤 [attempt]번째(1부터) 시도. */
        data class Wait(val delayMs: Long, val attempt: Int, val of: Int) : Step()
        /** 자동 시도를 다 썼다: 이유와 [다시 시도]를 보인다. */
        data class GiveUp(val reason: String) : Step()
    }

    private var wasLive = false
    private var attempts = 0
    private var cancelled = false
    var down = false
        private set

    /** 세션이 쓸 수 있게 됐다. 다시 이어진 것이면 true. */
    fun live(): Boolean {
        val resumed = down
        wasLive = true; down = false; attempts = 0
        return resumed
    }

    fun ended(reason: String): Step {
        if (cancelled || !wasLive || !ResumePolicy.retryable(reason)) { down = false; return Step.Close }
        down = true
        if (attempts >= delays.size) return Step.GiveUp(reason)
        val d = delays[attempts++]
        return Step.Wait(d, attempts, delays.size)
    }

    /** 사용자가 [다시 시도]를 눌렀다: 처음부터 다시 센다(지금 바로 한 번 + 자동 시도). */
    fun retryByUser() { attempts = 0 }

    /** 사용자가 나갔다: 이 뒤로는 무엇이 와도 잇지 않는다. */
    fun cancel() { cancelled = true; down = false }
}
