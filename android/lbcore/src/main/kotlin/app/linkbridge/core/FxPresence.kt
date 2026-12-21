package app.linkbridge.core

/**
 * 자리 지킴이의 순수 판정(얼굴 '있음/없음'만 본다. 누구인지·영상은 보지도 저장하지도 않는다).
 * 폰 앞 카메라가 사용자를 향하게 세워 둔 상태에서, 얼굴이 [awayAfterMs] 동안 한 번도 안 잡히면 AWAY(자리 비움).
 * 얼굴이 다시 두 번 연속 잡히면 PRESENT. 처음부터 얼굴이 없던 경우(폰이 엉뚱한 곳을 향함)에는 제안하지 않는다:
 * 먼저 얼굴이 [seatedMinMs] 이상 잡힌 적이 있어야 '앉아 있었다'로 본다. 한 번 제안한 뒤에는 얼굴이 돌아올 때까지 다시 제안하지 않는다.
 */
class FxPresenceEngine(
    var awayAfterMs: Long = 20_000,
    var seatedMinMs: Long = 10_000,
) {
    enum class State { UNKNOWN, PRESENT, AWAY }
    enum class Event { SUGGEST_LOCK, RETURNED }

    var state = State.UNKNOWN; private set
    private var lastFaceAt = -1L
    private var seatedSince = -1L
    private var consecutive = 0
    private var suggested = false
    private var failures = 0

    /** 얼굴 검사 자체가 연속 [failLimit] 번 실패하면 '모름'(UNKNOWN)으로 두고 자동 잠금 제안을 하지 않는다. */
    var failLimit = 3

    /** 검사가 실패하고 있는가(연속 실패 [failLimit] 번 이상). 이 동안은 '얼굴 없음'으로 보지 않는다. */
    val blind: Boolean get() = failures >= failLimit

    fun reset() { state = State.UNKNOWN; lastFaceAt = -1; seatedSince = -1; consecutive = 0; suggested = false; failures = 0 }

    /**
     * 얼굴 수를 못 구했다(분석 예외). 한두 번은 무시, 연속 [failLimit] 번이면 상태를 UNKNOWN 으로 돌리고 앉은 기록을 지운다
     * (복구 뒤 옛 기록으로 곧바로 '자리 비움'이 되지 않게). 처음 한계에 닿을 때 true 를 돌려준다(화면이 '모름' 안내를 띄우도록).
     */
    fun feedFailure(@Suppress("UNUSED_PARAMETER") tMs: Long): Boolean {
        failures++
        if (failures != failLimit) return false
        state = State.UNKNOWN; lastFaceAt = -1; seatedSince = -1; consecutive = 0; suggested = false
        return true
    }

    /** 분석 결과 하나(얼굴 수). 상태가 바뀌어 알려야 할 때만 이벤트. */
    fun feed(tMs: Long, faces: Int): Event? {
        failures = 0
        if (faces > 0) {
            consecutive++
            lastFaceAt = tMs
            if (seatedSince < 0) seatedSince = tMs
            if (state == State.AWAY && consecutive >= 2) { state = State.PRESENT; suggested = false; return Event.RETURNED }
            if (state == State.UNKNOWN) state = State.PRESENT
            return null
        }
        consecutive = 0
        if (lastFaceAt < 0 || seatedSince < 0) return null // 얼굴을 한 번도 못 봄
        // 앉아 있던 시간이 부족하면 오탐 방지로 무시(얼굴이 잠깐 보였다 사라진 경우)
        if (lastFaceAt - seatedSince < seatedMinMs && state != State.PRESENT) return null
        if (state == State.PRESENT && tMs - lastFaceAt >= awayAfterMs && lastFaceAt - seatedSince >= seatedMinMs) {
            state = State.AWAY
            if (!suggested) { suggested = true; return Event.SUGGEST_LOCK }
        }
        return null
    }
}
