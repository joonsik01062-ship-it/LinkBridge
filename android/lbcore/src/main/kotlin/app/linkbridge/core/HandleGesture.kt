package app.linkbridge.core

/**
 * 옆 손잡이를 당기는 동작의 판정(화면 없이 시험할 수 있게 분리). 손가락이 가장자리에서 **화면 안쪽으로** 얼마나 갔는지만 본다.
 * [distance]는 안쪽으로 간 거리(px, 바깥쪽이면 0). 기준은 화면 너비의 [pullFraction]이다. 놓았을 때 기준을 넘었으면 보낸다.
 * 위아래로 더 많이 움직였으면 가장자리에서 스크롤한 것이므로 손을 뗄 때까지 무시한다.
 */
class HandleGesture(private val screenWidthPx: Int, val pullFraction: Float) {
    enum class State { IDLE, PULLING, ARMED }

    var state = State.IDLE
        private set
    var distance = 0f
        private set

    /** 방금 PULLING -> ARMED 로 바뀐 순간 한 번만 true(진동을 울릴 때). */
    var justArmed = false
        private set

    private var startX = 0f
    private var startY = 0f
    private var fromRight = true

    fun threshold(): Float = screenWidthPx * pullFraction.coerceIn(MIN_FRACTION, MAX_FRACTION)

    fun down(x: Float, y: Float, rightEdge: Boolean) {
        startX = x; startY = y; fromRight = rightEdge; distance = 0f; state = State.PULLING; justArmed = false
    }

    fun move(x: Float, y: Float) {
        if (state == State.IDLE) return
        distance = (if (fromRight) startX - x else x - startX).coerceAtLeast(0f)
        val dy = kotlin.math.abs(y - startY)
        if (dy > screenWidthPx * SCROLL_SLOP && dy > distance) { cancel(); return }
        val was = state
        state = if (distance >= threshold()) State.ARMED else State.PULLING
        justArmed = was == State.PULLING && state == State.ARMED
    }

    /** 손을 뗐다. 기준을 넘긴 채였으면 true(보낸다). */
    fun up(): Boolean {
        val send = state == State.ARMED
        state = State.IDLE; distance = 0f; justArmed = false
        return send
    }

    fun cancel() { state = State.IDLE; distance = 0f; justArmed = false }

    companion object {
        const val MIN_FRACTION = 0.2f
        const val MAX_FRACTION = 0.6f
        const val DEFAULT_FRACTION = 1f / 3f
        private const val SCROLL_SLOP = 0.06f
    }
}
