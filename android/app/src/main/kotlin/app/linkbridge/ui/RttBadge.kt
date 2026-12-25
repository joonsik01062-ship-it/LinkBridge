package app.linkbridge.ui

import android.content.Context
import android.graphics.Color
import android.view.View
import android.widget.TextView
import app.linkbridge.link.ScreenViewer

/** 조종 화면의 작은 왕복 시간 표시("● 12ms"). 초록 30ms 미만, 노랑 80ms 미만, 그 이상 빨강. 답이 없으면 숨긴다. 터치는 받지 않는다. */
class RttBadge(context: Context) : TextView(context) {
    private val tick = object : Runnable {
        override fun run() {
            val ms = ScreenViewer.rttMs()
            visibility = if (ms == null) View.INVISIBLE else View.VISIBLE
            if (ms != null) {
                text = "● ${ms}ms"
                setTextColor(if (ms < 30) Color.rgb(0x81, 0xC7, 0x84) else if (ms < 80) Color.rgb(0xFF, 0xD5, 0x4F) else Color.rgb(0xE5, 0x73, 0x73))
                contentDescription = "노트북까지 왕복 $ms 밀리초"
            }
            postDelayed(this, 1_000)
        }
    }

    init {
        textSize = 12f
        visibility = View.INVISIBLE
        setBackgroundColor(0x66000000)
        val d = resources.displayMetrics.density
        setPadding((6 * d).toInt(), (2 * d).toInt(), (6 * d).toInt(), (2 * d).toInt())
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); post(tick) }
    override fun onDetachedFromWindow() { removeCallbacks(tick); super.onDetachedFromWindow() }
}
