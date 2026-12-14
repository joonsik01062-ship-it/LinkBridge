package app.linkbridge.link

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * 폰 화면 위에 노트북 마우스 커서(가상 커서)와 "조작 중" 테두리를 그린다(접근성 오버레이: 다른 앱 위에 표시 권한이 필요 없다).
 * 모두 터치를 받지 않고(NOT_TOUCHABLE) 포커스도 가져가지 않는다. 주 스레드에서만 부른다.
 * 실기기에서 상태 표시줄·내비게이션 바까지 덮이는지는 확인하지 못했다.
 */
class CursorOverlay(private val svc: AccessibilityService) {
    private val wm: WindowManager = svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var cursor: View? = null
    private var cursorLp: WindowManager.LayoutParams? = null
    private var border: View? = null

    private fun dp(v: Float) = (v * svc.resources.displayMetrics.density).toInt()

    private fun lp(w: Int, h: Int) = WindowManager.LayoutParams(
        w, h, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.START }

    private inner class ArrowView : View(svc) {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.FILL }
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = dp(1.5f).toFloat() }
        private val path = Path()
        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            path.reset()
            path.moveTo(2f, 2f); path.lineTo(2f, h * 0.85f); path.lineTo(w * 0.28f, h * 0.65f)
            path.lineTo(w * 0.5f, h * 0.98f); path.lineTo(w * 0.66f, h * 0.9f); path.lineTo(w * 0.46f, h * 0.58f)
            path.lineTo(w * 0.8f, h * 0.55f); path.close()
            c.drawPath(path, fill); c.drawPath(path, line)
        }
    }

    private inner class BorderView : View(svc) {
        private val p = Paint().apply { color = Color.parseColor("#00B894"); style = Paint.Style.STROKE; strokeWidth = dp(6f).toFloat() }
        override fun onDraw(c: Canvas) { c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), p) }
    }

    fun showCursor(x: Float, y: Float) {
        val v = cursor ?: ArrowView().also { v ->
            val l = lp(dp(22f), dp(30f))
            if (runCatching { wm.addView(v, l) }.isSuccess) { cursor = v; cursorLp = l }
        }
        if (cursor == null) return
        moveCursor(x, y)
        v.visibility = View.VISIBLE
    }

    fun moveCursor(x: Float, y: Float) {
        val v = cursor ?: return
        val l = cursorLp ?: return
        l.x = x.toInt(); l.y = y.toInt()
        runCatching { wm.updateViewLayout(v, l) }
    }

    fun hideCursor() { cursor?.visibility = View.INVISIBLE }

    fun showBorder() {
        if (border != null) return
        val v = BorderView()
        if (runCatching { wm.addView(v, lp(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)) }.isSuccess) border = v
    }

    fun hideBorder() { border?.let { runCatching { wm.removeView(it) } }; border = null }

    /** 서비스가 끝날 때 모두 걷는다. */
    fun destroy() {
        cursor?.let { runCatching { wm.removeView(it) } }; cursor = null; cursorLp = null
        hideBorder()
    }
}
