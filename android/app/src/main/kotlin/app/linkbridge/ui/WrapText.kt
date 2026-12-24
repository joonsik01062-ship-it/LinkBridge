package app.linkbridge.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint

/** 캔버스에 긴 안내를 줄바꿈해 전부 그린다(drawText 는 한 줄이라 화면 밖이 잘린다). 글·폭·크기가 같으면 줄 배치를 다시 쓰지 않는다. */
class WrapText {
    private val tp = TextPaint()
    private var layout: StaticLayout? = null
    private var key = ""; private var keyW = 0; private var keySize = 0f

    fun measure(s: String, maxW: Float, paint: Paint): StaticLayout {
        val w = maxW.toInt().coerceAtLeast(1)
        tp.set(paint); tp.textAlign = Paint.Align.LEFT
        layout?.let { if (s == key && w == keyW && paint.textSize == keySize) return it }
        key = s; keyW = w; keySize = paint.textSize
        return StaticLayout.Builder.obtain(s, 0, s.length, tp, w).setAlignment(Layout.Alignment.ALIGN_CENTER).build().also { layout = it }
    }

    /** 가운데 [cx], 윗변 [top] 에 그리고 높이를 돌려준다. [viewHeight] 를 넘지 않게 위로 당긴다. */
    fun draw(c: Canvas, s: String, cx: Float, top: Float, maxW: Float, paint: Paint, viewHeight: Int): Float {
        val l = measure(s, maxW, paint)
        val y = top.coerceAtMost(viewHeight - l.height.toFloat()).coerceAtLeast(0f)
        c.save(); c.translate(cx - l.width / 2f, y); l.draw(c); c.restore()
        return l.height.toFloat()
    }

    companion object {
        /** 긴 글일수록 오래 보인다. */
        fun showMs(s: String, base: Long): Long = (s.length * 90L).coerceIn(base, 9000L)
    }
}
