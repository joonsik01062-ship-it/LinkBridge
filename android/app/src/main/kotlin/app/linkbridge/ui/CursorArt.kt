package app.linkbridge.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import app.linkbridge.core.CursorFit

/**
 * 노트북 커서를 폰 화면 위에 직접 그린다(규격 2.40: 모양은 번호만 받는다). 커서 끝(핫스폿)이 (x, y)에 온다.
 * 모양의 크기를 바꾸면 [CursorFit.reach] 도 같이 고친다. 흰 바탕 + 검은 테두리라 어떤 화면 위에서도 보인다. [s]는 dp를 픽셀로 바꾼 배율이다.
 */
object CursorArt {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); style = Paint.Style.FILL }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF000000.toInt(); style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
    private val path = Path()
    private val rect = RectF()
    /** 바로 앞에 그린 자리(뒤집기가 깜박이지 않게). */
    private var last: CursorFit.Place? = null

    /** [w]x[h] 화면 안에 그린다: 끝에 걸리면 뒤집거나 밀어 사라지지 않게 한다([CursorFit]). */
    fun draw(c: Canvas, shape: Int, x: Float, y: Float, s: Float, w: Float, h: Float) {
        val p = CursorFit.place(shape, x, y, s, w, h, last).also { last = it }
        c.save()
        c.translate(p.x, p.y)
        c.scale(if (p.flipX) -1f else 1f, if (p.flipY) -1f else 1f)
        paint(c, shape, 0f, 0f, s)
        c.restore()
    }

    private fun paint(c: Canvas, shape: Int, x: Float, y: Float, s: Float) {
        line.strokeWidth = 1.3f * s
        when (shape) {
            1 -> ibeam(c, x, y, s)
            2 -> hand(c, x, y, s)
            3 -> wait(c, x, y, s)
            4 -> cross(c, x, y, s)
            5 -> arrows(c, x, y, s, vertical = true, horizontal = false)
            6 -> arrows(c, x, y, s, vertical = false, horizontal = true)
            7 -> diagonal(c, x, y, s, nwse = true)
            8 -> diagonal(c, x, y, s, nwse = false)
            9 -> arrows(c, x, y, s, vertical = true, horizontal = true)
            10 -> no(c, x, y, s)
            11 -> { arrow(c, x, y, s); c.drawCircle(x + 14 * s, y + 18 * s, 4 * s, fill); c.drawCircle(x + 14 * s, y + 18 * s, 4 * s, line) }
            else -> arrow(c, x, y, s)
        }
    }

    private fun both(c: Canvas, p: Path) { c.drawPath(p, fill); c.drawPath(p, line) }

    private fun arrow(c: Canvas, x: Float, y: Float, s: Float) {
        path.reset()
        path.moveTo(x, y); path.lineTo(x, y + 17 * s); path.lineTo(x + 4 * s, y + 13 * s); path.lineTo(x + 7 * s, y + 20 * s)
        path.lineTo(x + 10 * s, y + 19 * s); path.lineTo(x + 7 * s, y + 12 * s); path.lineTo(x + 12 * s, y + 12 * s); path.close()
        both(c, path)
    }

    private fun ibeam(c: Canvas, x: Float, y: Float, s: Float) {
        line.strokeWidth = 3f * s; line.color = 0xFFFFFFFF.toInt()
        c.drawLine(x, y - 9 * s, x, y + 9 * s, line); c.drawLine(x - 4 * s, y - 9 * s, x + 4 * s, y - 9 * s, line); c.drawLine(x - 4 * s, y + 9 * s, x + 4 * s, y + 9 * s, line)
        line.strokeWidth = 1.3f * s; line.color = 0xFF000000.toInt()
        c.drawLine(x, y - 9 * s, x, y + 9 * s, line); c.drawLine(x - 4 * s, y - 9 * s, x + 4 * s, y - 9 * s, line); c.drawLine(x - 4 * s, y + 9 * s, x + 4 * s, y + 9 * s, line)
    }

    private fun hand(c: Canvas, x: Float, y: Float, s: Float) {
        rect.set(x - 2 * s, y, x + 2 * s, y + 11 * s); c.drawRoundRect(rect, 2 * s, 2 * s, fill); c.drawRoundRect(rect, 2 * s, 2 * s, line)
        rect.set(x - 7 * s, y + 9 * s, x + 7 * s, y + 20 * s); c.drawRoundRect(rect, 4 * s, 4 * s, fill); c.drawRoundRect(rect, 4 * s, 4 * s, line)
    }

    private fun wait(c: Canvas, x: Float, y: Float, s: Float) {
        c.drawCircle(x, y, 9 * s, fill); c.drawCircle(x, y, 9 * s, line)
        c.drawLine(x, y, x, y - 6 * s, line); c.drawLine(x, y, x + 4 * s, y, line)
    }

    private fun cross(c: Canvas, x: Float, y: Float, s: Float) {
        line.strokeWidth = 3f * s; line.color = 0xFFFFFFFF.toInt()
        c.drawLine(x - 9 * s, y, x + 9 * s, y, line); c.drawLine(x, y - 9 * s, x, y + 9 * s, line)
        line.strokeWidth = 1.3f * s; line.color = 0xFF000000.toInt()
        c.drawLine(x - 9 * s, y, x + 9 * s, y, line); c.drawLine(x, y - 9 * s, x, y + 9 * s, line)
    }

    private fun head(c: Canvas, tipX: Float, tipY: Float, dx: Float, dy: Float, s: Float) {
        // (dx, dy)는 화살 방향 단위 벡터. 촉 삼각형.
        val px = -dy; val py = dx
        path.reset()
        path.moveTo(tipX, tipY); path.lineTo(tipX - dx * 6 * s + px * 4 * s, tipY - dy * 6 * s + py * 4 * s); path.lineTo(tipX - dx * 6 * s - px * 4 * s, tipY - dy * 6 * s - py * 4 * s); path.close()
        both(c, path)
    }

    private fun arrows(c: Canvas, x: Float, y: Float, s: Float, vertical: Boolean, horizontal: Boolean) {
        val r = 10 * s
        line.strokeWidth = 1.3f * s
        if (vertical) { c.drawLine(x, y - r, x, y + r, line); head(c, x, y - r - 2 * s, 0f, -1f, s); head(c, x, y + r + 2 * s, 0f, 1f, s) }
        if (horizontal) { c.drawLine(x - r, y, x + r, y, line); head(c, x - r - 2 * s, y, -1f, 0f, s); head(c, x + r + 2 * s, y, 1f, 0f, s) }
    }

    private fun diagonal(c: Canvas, x: Float, y: Float, s: Float, nwse: Boolean) {
        val r = 8 * s
        val sy = if (nwse) 1f else -1f
        c.drawLine(x - r, y - r * sy, x + r, y + r * sy, line)
        val k = 0.7071f
        head(c, x - r - 2 * s, y - (r + 2 * s) * sy, -k, -k * sy, s); head(c, x + r + 2 * s, y + (r + 2 * s) * sy, k, k * sy, s)
    }

    private fun no(c: Canvas, x: Float, y: Float, s: Float) {
        c.drawCircle(x, y, 9 * s, fill); c.drawCircle(x, y, 9 * s, line)
        c.drawLine(x - 6 * s, y + 6 * s, x + 6 * s, y - 6 * s, line)
    }
}
