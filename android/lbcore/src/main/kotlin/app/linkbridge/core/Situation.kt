package app.linkbridge.core

/**
 * 상황 알아채기: 시계·기기 연결·폰 엎음 규칙으로 "집중 모드 켤까요?"를 **묻기만** 한다(사용자가 [켜기]를 눌러야 켜진다).
 * 도구 탭을 보고 있는 동안만 판단하고(백그라운드에서 센서·시계를 계속 읽지 않는다), 스위치는 기본 꺼짐이다. 순수 규칙이라 시험할 수 있다.
 */
object Situation {
    // 모든 시각 인자 nowMs는 "지역 시각 밀리초"(UTC + 시간대 차이)로 넘긴다: 하루 경계가 자정이 되게.
    /** 지금 상황. [minuteOfDay] 0~1439, [dayOfWeek] 1(월)~7(일). */
    data class Ctx(val minuteOfDay: Int, val dayOfWeek: Int, val laptopConnected: Boolean, val faceDown: Boolean, val faceDownSecs: Int, val focusActive: Boolean)

    data class Settings(
        val enabled: Boolean = false,
        val studyRule: Boolean = true,
        val studyFrom: Int = 19 * 60,
        val studyTo: Int = 22 * 60,
        val weekdaysOnly: Boolean = true,
        val flipRule: Boolean = true,
    )

    /** 물어본 기록(하루 한도·거절 후 쉬는 시간). */
    data class State(val lastAskMs: Long = 0, val mutedUntilMs: Long = 0, val askedToday: Int = 0, val day: Long = -1)

    enum class Why { STUDY_TIME, FLIPPED }

    class Suggestion(val why: Why, val question: String)

    const val MAX_PER_DAY = 3
    const val MIN_GAP_MS = 30 * 60_000L
    const val SNOOZE_MS = 2 * 60 * 60_000L
    const val FLIP_SECS = 20

    private fun dayOf(ms: Long) = ms / 86_400_000L

    fun inWindow(min: Int, from: Int, to: Int): Boolean = if (from <= to) min in from until to else min >= from || min < to

    /** 지금 물어볼 것이 있으면 하나만 돌려준다. 이미 집중 중·꺼짐·쉬는 중·한도 초과면 null. */
    fun suggest(s: Settings, c: Ctx, st: State, nowMs: Long): Suggestion? {
        if (!s.enabled || c.focusActive) return null
        val d = dayOf(nowMs)
        val asked = if (st.day == d) st.askedToday else 0
        if (asked >= MAX_PER_DAY || nowMs < st.mutedUntilMs || nowMs - st.lastAskMs < MIN_GAP_MS) return null
        if (s.flipRule && c.laptopConnected && c.faceDown && c.faceDownSecs >= FLIP_SECS) {
            return Suggestion(Why.FLIPPED, "폰을 엎어 두셨네요. 집중 모드를 켤까요?")
        }
        val weekdayOk = !s.weekdaysOnly || c.dayOfWeek in 1..5
        if (s.studyRule && weekdayOk && c.laptopConnected && inWindow(c.minuteOfDay, s.studyFrom, s.studyTo)) {
            return Suggestion(Why.STUDY_TIME, "공부하는 시간이에요. 집중 모드를 켤까요?")
        }
        return null
    }

    /** 물어봤다고 기록한다(묻는 순간에 센다: 같은 질문을 계속 띄우지 않게). */
    fun asked(st: State, nowMs: Long): State {
        val d = dayOf(nowMs)
        return st.copy(lastAskMs = nowMs, askedToday = (if (st.day == d) st.askedToday else 0) + 1, day = d)
    }

    /** "나중에"(2시간 쉼) 또는 "오늘은 그만"(내일까지 쉼). */
    fun declined(st: State, nowMs: Long, forToday: Boolean): State =
        st.copy(mutedUntilMs = if (forToday) (dayOf(nowMs) + 1) * 86_400_000L else nowMs + SNOOZE_MS)
}
