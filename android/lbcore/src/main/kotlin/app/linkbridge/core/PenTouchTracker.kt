package app.linkbridge.core

/**
 * 한 번의 터치 묶음(손바닥·손가락이 섞일 수 있음) 안에서 "어느 포인터가 펜인가"를 추적하는 순수 모델.
 *
 * - 펜은 DOWN/POINTER_DOWN 어느 쪽으로 오든 스타일러스 도구면 펜 경로로 잡는다(손바닥이 먼저 닿아 있어도).
 * - 펜 획 중에는 펜의 pointerId 로만 움직임·뗌을 판단한다. 손바닥(다른 포인터)이 오가는 것은 무시한다.
 * - 펜이 먼저 떨어져도(POINTER_UP) 획을 마감하게 해 노트북에 눌림이 남지 않게 한다.
 * - 펜이 끝난 뒤에도 다른 포인터가 남아 있으면 그 포인터의 나머지 이벤트는 손가락 경로로 넘기지 않고 삼킨다(새 DOWN 까지).
 */
class PenTouchTracker {
    var penId: Int = -1; private set
    var swallowing: Boolean = false; private set
    val active: Boolean get() = penId >= 0

    /** 펜 획을 시작해야 하는가. [isStylus]: 눌린 포인터의 도구가 스타일러스. 이미 펜 획 중이면 false. */
    fun onPointerDown(pointerId: Int, isStylus: Boolean): Boolean {
        if (!isStylus || active) return false
        penId = pointerId; swallowing = false
        return true
    }

    /** 손가락 경로가 이 이벤트를 받아도 되는가(펜 끝난 뒤 남은 손바닥 이벤트는 삼킨다). 새 DOWN 이면 삼킴이 풀린다. */
    fun fingerMayHandle(isDown: Boolean, isEnd: Boolean): Boolean {
        if (!swallowing) return true
        if (isDown) { swallowing = false; return true }
        if (isEnd) swallowing = false
        return false
    }

    /** 일부 포인터가 떨어짐(POINTER_UP). 펜이면 true(획 마감해야 함). */
    fun onPointerUp(pointerId: Int, remaining: Int): Boolean {
        if (pointerId != penId) return false
        end(remaining); return true
    }

    /** 마지막 포인터가 떨어짐(UP) 또는 취소. 획을 마감해야 하면 true. */
    fun onAllUp(): Boolean {
        val was = active
        penId = -1; swallowing = false
        return was
    }

    /** 펜이 끝났을 때 [remaining] 개의 다른 포인터가 남아 있으면 그 나머지를 삼킨다. */
    private fun end(remaining: Int) { penId = -1; swallowing = remaining > 0 }

    fun reset() { penId = -1; swallowing = false }
}
