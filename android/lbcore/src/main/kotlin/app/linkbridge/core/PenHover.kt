package app.linkbridge.core

/**
 * S펜(스타일러스) 호버·닿음을 노트북 절대 위치 입력으로 바꾸는 순수 모델(안드로이드 클래스 없음).
 *
 * - 호버(펜이 화면에 안 닿고 떠 있음): 위치만 `ptr move` 로 보낸다. 렌더 주기([hoverIntervalMs])로 제한. 호버가 끝나면 아무것도 안 보낸다.
 * - 닿음(DOWN): 그 자리로 이동 → 왼쪽 `ptr down`, 이동은 `ptr move`, 뗌은 `ptr up`(짧게 닿았다 떼면 클릭, 끌면 드래그).
 * - 닿을 때 펜 버튼이 눌려 있으면 오른쪽 클릭 1번(그 획에서는 왼쪽 누름 없음).
 * - 손가락은 이 모델을 거치지 않는다(호출하는 쪽이 도구 종류가 스타일러스일 때만 부른다).
 * 좌표는 이미 정규화된 정수(노트북 화면 기준). 시각은 단조 증가 밀리초.
 */
class PenHover(private val hoverIntervalMs: Long = 16, private val moveIntervalMs: Long = 8) {
    sealed class Out {
        data class Move(val x: Int, val y: Int) : Out()
        data class Down(val x: Int, val y: Int) : Out()
        data class Up(val x: Int, val y: Int) : Out()
        data class RightClick(val x: Int, val y: Int) : Out()
    }

    private var lastHoverSent = Long.MIN_VALUE
    private var lastMoveSent = Long.MIN_VALUE
    private var inContact = false
    private var rightStroke = false
    private var lastX = 0; private var lastY = 0

    val touching: Boolean get() = inContact

    /** 호버 진입·이동. 닿아 있는 동안 들어온 호버는 무시한다. */
    fun hover(x: Int, y: Int, now: Long): Out? {
        if (inContact) return null
        if (lastHoverSent != Long.MIN_VALUE && now - lastHoverSent < hoverIntervalMs) return null
        lastHoverSent = now
        return Out.Move(x, y)
    }

    /** 호버 끝: 아무것도 안 보내고 다음 호버를 바로 받게 한다. */
    fun hoverExit(): Out? { lastHoverSent = Long.MIN_VALUE; return null }

    /** 펜이 닿음. [secondary]: 펜 버튼이 눌려 있음. */
    fun down(x: Int, y: Int, secondary: Boolean): List<Out> {
        if (inContact) return emptyList()
        inContact = true; rightStroke = secondary; lastX = x; lastY = y; lastMoveSent = Long.MIN_VALUE
        return if (secondary) listOf(Out.RightClick(x, y)) else listOf(Out.Move(x, y), Out.Down(x, y))
    }

    /** 닿은 채 이동. 버튼이 오른쪽 클릭 획이면 보내지 않는다. */
    fun move(x: Int, y: Int, now: Long): Out? {
        if (!inContact) return null
        lastX = x; lastY = y
        if (rightStroke) return null
        if (lastMoveSent != Long.MIN_VALUE && now - lastMoveSent < moveIntervalMs) return null
        lastMoveSent = now
        return Out.Move(x, y)
    }

    /** 뗌. 왼쪽 누름이 있었으면 반드시 `up`(빈도 제한 없음). */
    fun up(x: Int, y: Int): Out? {
        if (!inContact) return null
        inContact = false
        val right = rightStroke; rightStroke = false
        return if (right) null else Out.Up(x, y)
    }

    /** 취소(시스템이 터치를 가져감 등): 눌린 왼쪽 버튼은 마지막 위치에서 놓는다. */
    fun cancel(): Out? {
        if (!inContact) return null
        inContact = false
        val right = rightStroke; rightStroke = false
        return if (right) null else Out.Up(lastX, lastY)
    }
}
