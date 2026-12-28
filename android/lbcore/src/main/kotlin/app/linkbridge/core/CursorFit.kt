package app.linkbridge.core

/**
 * 노트북 커서 그림을 화면 안에 다 보이게 놓는 순수 계산. 커서 끝(핫스폿)이 오른쪽·아래 끝에 있으면 그림이 통째로 화면 밖에 그려져
 * 커서가 사라진 것처럼 보였다. 끝이 가리키는 자리는 그대로 두고 그림을 **뒤집어** 안쪽에 그리고, 뒤집어도 소용없는
 * 가운데가 끝인 모양(I빔·십자 등)만 안쪽으로 조금 민다.
 */
object CursorFit {
    /** 그림을 그릴 자리와, 좌우·상하로 뒤집을지. */
    data class Place(val x: Float, val y: Float, val flipX: Boolean, val flipY: Boolean)

    /** 핫스폿에서 왼쪽·위·오른쪽·아래로 뻗는 길이(배율 1일 때, 테두리 두께 포함). */
    class Reach(val left: Float, val top: Float, val right: Float, val bottom: Float)

    private fun same(x: Float, y: Float = x) = Reach(x, y, x, y)

    /** 모양 번호(규격 2.40 표)별 크기. `CursorArt` 의 그림과 맞춰 둔다. */
    fun reach(shape: Int): Reach = when (shape) {
        1 -> same(5.5f, 10.5f)
        2 -> Reach(7.7f, 0f, 7.7f, 20.7f)
        3, 10 -> same(9.7f)
        4 -> same(10.5f)
        5 -> same(4.7f, 12.7f)
        6 -> same(12.7f, 4.7f)
        7, 8 -> same(10.7f)
        9 -> same(12.7f)
        11 -> Reach(0f, 0f, 18.7f, 22.7f)
        else -> Reach(0f, 0f, 12.7f, 20.7f)
    }

    /** 뒤집은 그림은 끝에서 이만큼(배율 1일 때) 더 들어와야 되돌린다: 경계에서 커서가 조금 떨려도 그림이 번갈아 뒤집히지 않게. */
    const val KEEP_FLIP = 6f

    /**
     * ([x], [y]) = 커서 끝, [s] = 그림 배율, [w]x[h] = 그리는 화면(검은 띠 포함: 띠 위에 그려도 보인다).
     * [prev] = 바로 앞에 그린 자리(없으면 null).
     */
    fun place(shape: Int, x: Float, y: Float, s: Float, w: Float, h: Float, prev: Place? = null): Place {
        val r = reach(shape)
        val (px, fx) = axis(x, r.left * s, r.right * s, w, if (prev?.flipX == true) KEEP_FLIP * s else 0f)
        val (py, fy) = axis(y, r.top * s, r.bottom * s, h, if (prev?.flipY == true) KEEP_FLIP * s else 0f)
        return Place(px, py, fx, fy)
    }

    private fun axis(p: Float, before: Float, after: Float, size: Float, slack: Float): Pair<Float, Boolean> = when {
        // 가운데가 끝인 모양(앞뒤 길이가 같음)은 뒤집을 일이 없다.
        p - before >= 0f && p + after + (if (before == after) 0f else slack) <= size -> p to false
        p - after >= 0f && p + before <= size -> p to true
        p - before >= 0f && p + after <= size -> p to false
        else -> maxOf(minOf(p, size - after), before) to false
    }
}
