package app.linkbridge.core

import kotlin.math.abs

/**
 * 옆 손잡이를 당기는 동작의 판정(화면 없이 시험할 수 있게 분리). **일부러 당긴 것만** 보낸다:
 * 안쪽으로 화면 너비의 [pullFraction] 넘게 당긴 채 [HOLD_MS] 동안 머물렀다가 놓아야 한다.
 * 가장자리에서 위아래로 스크롤하거나 옆으로 휙 쓸어 넘긴 것은 보내지 않는다(폰을 쓰다 링크가 자꾸 나간다는 사용자 지적).
 */
class HandleGesture(private val screenWidthPx: Int, val pullFraction: Float) {
    /** PULLING=당기는 중, HOLDING=충분히 당김(조금 더 머물기), ARMED=놓으면 보냄. */
    enum class State { IDLE, PULLING, HOLDING, ARMED }

    var state = State.IDLE
        private set
    var distance = 0f
        private set

    /** 방금 ARMED 로 바뀐 순간 한 번만 true(진동을 울릴 때). */
    var justArmed = false
        private set

    private var startX = 0f
    private var startY = 0f
    private var fromRight = true
    private var heldSince = 0L

    fun threshold(): Float = screenWidthPx * pullFraction.coerceIn(MIN_FRACTION, MAX_FRACTION)

    fun down(x: Float, y: Float, rightEdge: Boolean) {
        startX = x; startY = y; fromRight = rightEdge; distance = 0f; state = State.PULLING; justArmed = false
    }

    fun move(x: Float, y: Float, nowMs: Long) {
        justArmed = false
        if (state == State.IDLE) return
        distance = (if (fromRight) startX - x else x - startX).coerceAtLeast(0f)
        val dy = abs(y - startY)
        // 위아래로 더 많이 갔으면 스크롤이다: 손을 뗄 때까지 무시한다.
        if (dy > screenWidthPx * SCROLL_SLOP && dy > distance) { cancel(); return }
        if (distance < threshold()) { state = State.PULLING; return }
        if (state == State.PULLING) { state = State.HOLDING; heldSince = nowMs }
        tick(nowMs)
    }

    /** 손가락이 멈춰 있어도 시간이 되면 ARMED 로 바꾼다. */
    fun tick(nowMs: Long) {
        justArmed = state == State.HOLDING && nowMs - heldSince >= HOLD_MS
        if (justArmed) state = State.ARMED
    }

    /** 손을 뗐다. ARMED 였으면 true(보낸다). */
    fun up(): Boolean {
        val send = state == State.ARMED
        cancel()
        return send
    }

    fun cancel() { state = State.IDLE; distance = 0f; justArmed = false }

    companion object {
        const val MIN_FRACTION = 0.2f
        const val MAX_FRACTION = 0.6f
        const val DEFAULT_FRACTION = 1f / 3f
        const val HOLD_MS = 400L
        private const val SCROLL_SLOP = 0.06f
    }
}
