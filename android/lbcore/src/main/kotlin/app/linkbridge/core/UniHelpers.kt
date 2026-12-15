package app.linkbridge.core

/**
 * 통합 입력의 순수 계산 모음(화면·접근성 없이 시험한다). 입력 내용은 기록하지 않는다.
 */

/** 입력칸 편집: 글자와 커서(선택 영역) 위치를 함께 계산한다. 선택 값이 -1이면 맨 끝으로 본다. */
object UniEdit {
    class Result(val text: String, val caret: Int)

    private fun norm(text: String, a: Int, b: Int): Pair<Int, Int> {
        val s = if (a < 0) text.length else a.coerceAtMost(text.length)
        val e = if (b < 0) text.length else b.coerceAtMost(text.length)
        return minOf(s, e) to maxOf(s, e)
    }

    /** [replace]가 커서 바로 앞에 있으면 지우고 [insert]를 넣는다. [backspace]면 선택 영역 또는 커서 앞 한 글자를 지운다. */
    fun replaceAt(text: String, selStart: Int, selEnd: Int, replace: String, insert: String, backspace: Boolean): Result {
        val (s, e) = norm(text, selStart, selEnd)
        var before = text.substring(0, s)
        val after = text.substring(e)
        if (backspace) {
            if (s == e) before = before.dropLast(1)
        } else {
            if (s == e && replace.isNotEmpty() && before.endsWith(replace)) before = before.dropLast(replace.length)
            before += insert
        }
        return Result(before + after, before.length)
    }

    /** Delete 키: 선택 영역 또는 커서 뒤 한 글자를 지운다. */
    fun delete(text: String, selStart: Int, selEnd: Int): Result {
        val (s, e) = norm(text, selStart, selEnd)
        val after = if (s == e) text.substring(minOf(e + 1, text.length)) else text.substring(e)
        return Result(text.substring(0, s) + after, s)
    }

    /** 커서 이동 후 위치. [key]: ArrowLeft·ArrowRight·Home·End(줄 처음·끝). 모르면 null. */
    fun caret(text: String, selStart: Int, selEnd: Int, key: String): Int? {
        val (s, e) = norm(text, selStart, selEnd)
        return when (key) {
            "ArrowLeft" -> if (s != e) s else (s - 1).coerceAtLeast(0)
            "ArrowRight" -> if (s != e) e else (e + 1).coerceAtMost(text.length)
            "Home" -> text.lastIndexOf('\n', s - 1) + 1
            "End" -> text.indexOf('\n', e).let { if (it < 0) text.length else it }
            else -> null
        }
    }
}

/** 가로·세로 스크롤 끝점 계산. 한 칸 = 화면 너비·높이의 20%, 최대 5칸. */
object UniScroll {
    const val MAX_NOTCH = 5

    /** dx > 0 이면 화면이 오른쪽으로 스크롤(내용은 왼쪽으로 = 손가락은 왼쪽으로). 끝 x 좌표. */
    fun endX(x: Float, dx: Int, width: Int): Float {
        val n = dx.coerceIn(-MAX_NOTCH, MAX_NOTCH)
        return (x - width * 0.2f * n).coerceIn(2f, (width - 2).coerceAtLeast(3).toFloat())
    }

    /** dy > 0 이면 손가락은 아래로(내용이 아래로 = 위쪽을 보여 줌). 끝 y 좌표. */
    fun endY(y: Float, dy: Int, height: Int): Float {
        val n = dy.coerceIn(-MAX_NOTCH, MAX_NOTCH)
        return (y + height * 0.2f * n).coerceIn(2f, (height - 2).coerceAtLeast(3).toFloat())
    }

    /** 노트북의 Shift+휠(세로 휠을 가로로)을 가로 입력으로 바꾼다: 휠 위로(dy>0) = 왼쪽으로 스크롤(dx<0). (dx, dy) 반환. */
    fun applyShift(dx: Int, dy: Int, shiftDown: Boolean): Pair<Int, Int> =
        if (shiftDown && dx == 0 && dy != 0) (-dy) to 0 else dx to dy
}

/**
 * 왼쪽 버튼 끌기 판정. 누른 뒤 [holdMs] 이상 가만히 있다가 처음 움직이면 "길게 누른 뒤 끌기"(텍스트 선택·끌어다 놓기),
 * 그보다 빨리 움직이면 일반 끌기(스와이프). 누른 채 [MAX_MS] 가 지나면 강제로 뗀다(제스처 길이 제한 방지).
 */
class HoldDrag {
    enum class Move { NONE, PAN, HOLD_THEN_DRAG, CONTINUE }

    var held = false
        private set
    private var downAt = 0L
    private var holdMs = 0L
    private var moved = false
    private var long = false

    fun down(now: Long, holdMs: Int) {
        held = true; downAt = now; moved = false; long = false
        this.holdMs = holdMs.coerceIn(0, MAX_HOLD).toLong()
    }

    /** 누른 채 움직임. 처음 움직일 때 PAN 또는 HOLD_THEN_DRAG, 그 뒤는 CONTINUE. 안 눌렸으면 NONE. */
    fun move(now: Long): Move {
        if (!held) return Move.NONE
        if (moved) return Move.CONTINUE
        moved = true
        long = holdMs > 0 && now - downAt >= holdMs
        return if (long) Move.HOLD_THEN_DRAG else Move.PAN
    }

    /** 버튼을 뗐다. 눌려 있었으면 true. */
    fun up(): Boolean { val was = held; held = false; return was }

    /** 세션 끝·연결 끊김·돌아가기: 눌려 있었으면 true(호출한 쪽이 손가락을 뗀다). */
    fun release(): Boolean = up()

    fun expired(now: Long): Boolean = held && now - downAt > MAX_MS

    companion object {
        const val MAX_HOLD = 1500
        const val MAX_MS = 50_000L
    }
}
