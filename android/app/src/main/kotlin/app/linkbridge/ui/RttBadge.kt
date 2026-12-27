package app.linkbridge.ui

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import app.linkbridge.link.ScreenViewer

/** 조종 화면 아래 구석의 작은 왕복 시간 표시("● 12ms"). [기능] 링의 반대쪽 구석에 둔다([place]). 초록 30ms 미만, 노랑 80ms 미만, 그 이상 빨강. 답이 없으면 숨긴다. 터치는 받지 않는다. */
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

    companion object {
        /** 아래 구석 자리: 링이 왼쪽이면 오른쪽 아래, 링이 오른쪽(왼손 모드)이면 왼쪽 아래. */
        fun place(density: Float, ringOnRight: Boolean) = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or if (ringOnRight) Gravity.START else Gravity.END,
        ).apply { val m = (12 * density).toInt(); setMargins(m, m, m, m) }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); post(tick) }
    override fun onDetachedFromWindow() { removeCallbacks(tick); super.onDetachedFromWindow() }
}
