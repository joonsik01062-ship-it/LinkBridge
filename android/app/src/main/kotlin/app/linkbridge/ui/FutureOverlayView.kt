package app.linkbridge.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import app.linkbridge.core.FtFx
import app.linkbridge.core.FtRadialItem
import kotlin.math.cos
import kotlin.math.sin

/**
 * 미래 터치 효과 층: 손가락을 따라가는 네온 꼬리, 제스처 물결, 방사형 메뉴, 동작 이름 글자.
 * 터치를 받지 않는다(아래 터치패드가 그대로 받는다). 그릴 것이 없으면 다시 그리지 않는다.
 */
class FutureOverlayView(ctx: Context) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private class Pt(val x: Float, val y: Float, val t: Long)
    private class Ripple(val x: Float, val y: Float, val t: Long, val color: Int, val inward: Boolean)
    private val trails = HashMap<Int, ArrayDeque<Pt>>()
    private val ripples = ArrayList<Ripple>()
    private var label: String? = null; private var labelT = 0L; private var labelMs = 1100L
    private val labelWrap = WrapText(); private val radialWrap = HashMap<Int, WrapText>()
    private var radial: List<FtRadialItem> = emptyList(); private var rcx = 0f; private var rcy = 0f; private var rhover = -1
    var locked = true
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; color = 0xFFE0F7FF.toInt(); isFakeBoldText = true }

    init { isClickable = false; isFocusable = false; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
    override fun onTouchEvent(event: MotionEvent?): Boolean = false

    fun setPoints(pts: List<Triple<Int, Float, Float>>) {
        val now = SystemClock.uptimeMillis()
        val ids = pts.map { it.first }.toSet()
        trails.keys.retainAll { it in ids || trails[it]?.lastOrNull()?.let { p -> now - p.t < 500 } == true }
        for ((id, x, y) in pts) { val q = trails.getOrPut(id) { ArrayDeque() }; q.addLast(Pt(x, y, now)); while (q.size > 40) q.removeFirst() }
        postInvalidateOnAnimation()
    }

    fun ripple(kind: FtFx, x: Float, y: Float) {
        val cx = if (x == 0f && y == 0f) width / 2f else x; val cy = if (x == 0f && y == 0f) height / 2f else y
        val color = when (kind) { FtFx.PINCH_IN, FtFx.GATHER -> 0xFFB388FF.toInt(); FtFx.SHAKE, FtFx.CAMERA -> 0xFFFFD740.toInt(); else -> 0xFF00E5FF.toInt() }
        ripples += Ripple(cx, cy, SystemClock.uptimeMillis(), color, kind == FtFx.PINCH_IN || kind == FtFx.GATHER)
        postInvalidateOnAnimation()
    }

    fun showLabel(s: String) { label = s; labelT = SystemClock.uptimeMillis(); labelMs = WrapText.showMs(s, 1100L); postInvalidateOnAnimation() }
    fun openRadial(cx: Float, cy: Float, items: List<FtRadialItem>) { rcx = cx; rcy = cy; radial = items; rhover = -1; postInvalidateOnAnimation() }
    fun hover(i: Int) { rhover = i; postInvalidateOnAnimation() }
    fun closeRadial() { radial = emptyList(); rhover = -1; postInvalidateOnAnimation() }
    fun clear() { trails.clear(); ripples.clear(); label = null; closeRadial() }

    override fun onDraw(c: Canvas) {
        val now = SystemClock.uptimeMillis()
        var alive = false
        val trailColor = if (locked) 0xFFFF5252.toInt() else 0xFF00E5FF.toInt()
        for (q in trails.values) {
            while (q.isNotEmpty() && now - q.first().t > 450) q.removeFirst()
            if (q.size < 2) { if (q.isNotEmpty()) alive = true; continue }
            alive = true
            for (i in 1 until q.size) {
                val a = q[i - 1]; val b = q[i]
                val age = (now - b.t) / 450f; val al = ((1f - age).coerceIn(0f, 1f) * 255).toInt()
                line.color = (trailColor and 0x00FFFFFF) or (al / 3 shl 24); line.strokeWidth = 14f * d; c.drawLine(a.x, a.y, b.x, b.y, line)
                line.color = (trailColor and 0x00FFFFFF) or (al shl 24); line.strokeWidth = 3.5f * d; c.drawLine(a.x, a.y, b.x, b.y, line)
            }
        }
        val it = ripples.iterator()
        while (it.hasNext()) {
            val r = it.next(); val p = (now - r.t) / 650f
            if (p >= 1f) { it.remove(); continue }
            alive = true
            val rad = (if (r.inward) 1f - p else p) * 150f * d + 10f * d
            line.color = (r.color and 0x00FFFFFF) or (((1f - p) * 255).toInt() shl 24); line.strokeWidth = 3f * d
            c.drawCircle(r.x, r.y, rad, line); c.drawCircle(r.x, r.y, rad * 0.62f, line)
        }
        label?.let { s ->
            val p = (now - labelT) / labelMs.toFloat()
            if (p >= 1f) label = null else {
                alive = true; text.textSize = (if (s.length > 14) 19f else 26f) * d; text.alpha = (((1f - p) * 4f).coerceAtMost(1f) * 255).toInt() // 읽는 동안은 또렷하게, 끝에서만 흐려진다
                labelWrap.draw(c, s, width / 2f, height * 0.26f - p * 30f * d, width - 32f * d, text, height)
            }
        }
        if (radial.isNotEmpty()) {
            alive = true
            val n = radial.size; val rad = 92f * d
            fill.color = 0x88000A14.toInt(); c.drawCircle(rcx, rcy, rad + 44f * d, fill)
            line.color = 0xFF00E5FF.toInt(); line.strokeWidth = 2f * d; c.drawCircle(rcx, rcy, rad + 44f * d, line); c.drawCircle(rcx, rcy, 24f * d, line)
            for (i in 0 until n) {
                val a = Math.toRadians(i * 360.0 / n - 90.0)
                val x = rcx + (rad * cos(a)).toFloat(); val y = rcy + (rad * sin(a)).toFloat()
                fill.color = if (i == rhover) 0xEE00B8D4.toInt() else 0xCC102A43.toInt(); c.drawCircle(x, y, 34f * d, fill)
                line.color = if (i == rhover) 0xFFFFFFFF.toInt() else 0xFF00E5FF.toInt(); c.drawCircle(x, y, 34f * d, line)
                text.alpha = 255; text.textSize = 11f * d
                val w = radialWrap.getOrPut(i) { WrapText() }
                w.draw(c, radial[i].label, x, y - w.measure(radial[i].label, 62f * d, text).height / 2f, 62f * d, text, height)
            }
        }
        if (alive) postInvalidateOnAnimation()
    }
}
