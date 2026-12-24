package app.linkbridge.ui.future

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import app.linkbridge.core.AirDir
import app.linkbridge.core.WandMode
import app.linkbridge.core.HoloModel
import app.linkbridge.core.WinBox

/**
 * 허공 지휘봉 화면 층("노트북 화면 지도"): 폰 화면에 노트북 화면을 작게 그리고 열린 창 상자들과 가리키는 점을 보여 준다.
 * 폰은 노트북 화면을 받지 않으므로(영상 없음) 이 지도는 창 목록의 위치 정보만으로 그린 것이다.
 * 터치를 받지 않는다(아래 터치패드가 그대로 받는다). 그리기 객체는 모두 미리 만들어 재사용하고(할당 없음), 움직일 것이 없으면 다시 그리지 않는다.
 */
class AirWandOverlay(ctx: Context) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density

    var mode = WandMode.POINT
    /** 노트북 화면 영역(창 위치와 같은 좌표계). 모르면 null → 창 상자는 안 그리고 점만 그린다. */
    var screen: List<Int>? = null
    var boxes: List<WinBox> = emptyList()
    var targetId: String? = null
    /** 화면 위쪽 한 줄 안내(상태·실패 이유). */
    var status: String = ""
    var countdown: Int = 0
    var locked = false

    private var px = 0.5f; private var py = 0.5f
    private val trailX = FloatArray(TRAIL); private val trailY = FloatArray(TRAIL); private val trailT = LongArray(TRAIL)
    private var trailN = 0; private var trailHead = 0
    private var flashText: String? = null; private var flashT = 0L; private var flashDir: AirDir? = null
    private var pulseT = 0L
    private val headWrap = app.linkbridge.ui.WrapText(); private val statusWrap = app.linkbridge.ui.WrapText(); private val targetWrap = app.linkbridge.ui.WrapText()
    private val countWrap = app.linkbridge.ui.WrapText(); private val flashWrap = app.linkbridge.ui.WrapText()

    private val map = RectF(); private val rr = RectF()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; isFakeBoldText = true }

    init { isClickable = false; isFocusable = false; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
    override fun onTouchEvent(event: MotionEvent?): Boolean = false

    fun setPointer(nx: Int, ny: Int) {
        px = nx / 10000f; py = ny / 10000f
        val now = SystemClock.uptimeMillis()
        trailX[trailHead] = px; trailY[trailHead] = py; trailT[trailHead] = now
        trailHead = (trailHead + 1) % TRAIL; if (trailN < TRAIL) trailN++
        postInvalidateOnAnimation()
    }

    /** 휘두르기 확정 표시(방향 화살표 + 동작 이름). */
    fun flash(s: String, dir: AirDir? = null) { flashText = s; flashDir = dir; flashT = SystemClock.uptimeMillis(); postInvalidateOnAnimation() }

    /** 발표용 레이저 점 강조(커졌다 사라지는 고리). */
    fun pulse() { pulseT = SystemClock.uptimeMillis(); postInvalidateOnAnimation() }

    fun refresh() = postInvalidateOnAnimation()

    fun clear() { trailN = 0; flashText = null; pulseT = 0L; status = ""; countdown = 0; boxes = emptyList(); targetId = null; invalidate() }

    private fun layoutMap() {
        val sc = screen
        val aspect = if (sc != null && sc.size == 4 && sc[2] > sc[0] && sc[3] > sc[1]) (sc[2] - sc[0]).toFloat() / (sc[3] - sc[1]) else 16f / 9f
        val maxW = width - 32f * d; val maxH = height * 0.42f
        var w = maxW; var h = w / aspect
        if (h > maxH) { h = maxH; w = h * aspect }
        val left = (width - w) / 2f; val top = height * 0.16f
        map.set(left, top, left + w, top + h)
    }

    override fun onDraw(c: Canvas) {
        if (width == 0) return
        val now = SystemClock.uptimeMillis()
        var alive = false
        layoutMap()
        val accent = if (mode == WandMode.PRESENT) 0xFFFF4081.toInt() else 0xFF00E5FF.toInt()

        // 지도 바탕 + 네온 테두리
        fill.color = if (locked) 0x55300000 else 0x66001018
        c.drawRoundRect(map, 10f * d, 10f * d, fill)
        line.color = if (locked) 0xFFFF5252.toInt() else accent; line.strokeWidth = 2f * d
        c.drawRoundRect(map, 10f * d, 10f * d, line)

        // 창 상자(목록의 뒤쪽부터 그려 앞 창이 위에 오게)
        val sc = screen
        if (sc != null && boxes.isNotEmpty()) {
            for (i in boxes.indices.reversed()) {
                val b = boxes[i]
                if (b.minimized) continue
                val n = HoloModel.norm(sc, b) ?: continue
                rr.set(map.left + n[0] * map.width(), map.top + n[1] * map.height(), map.left + n[2] * map.width(), map.top + n[3] * map.height())
                val hot = b.id == targetId
                fill.color = if (hot) 0x5500E5FF else 0x22FFFFFF
                c.drawRect(rr, fill)
                line.color = if (hot) 0xFFFFFFFF.toInt() else 0x66B0E0FF; line.strokeWidth = (if (hot) 2.5f else 1f) * d
                c.drawRect(rr, line)
            }
        }

        // 점 꼬리
        for (k in 0 until trailN) {
            val idx = (trailHead - 1 - k + TRAIL * 2) % TRAIL
            val age = (now - trailT[idx]) / 380f
            if (age >= 1f) continue
            alive = true
            fill.color = (accent and 0x00FFFFFF) or (((1f - age) * 140).toInt() shl 24)
            c.drawCircle(map.left + trailX[idx] * map.width(), map.top + trailY[idx] * map.height(), (5f - 3f * age) * d, fill)
        }
        // 가리키는 점(빛 번짐 + 중심)
        val cx = map.left + px * map.width(); val cy = map.top + py * map.height()
        val big = mode == WandMode.PRESENT
        fill.color = (accent and 0x00FFFFFF) or 0x55000000; c.drawCircle(cx, cy, (if (big) 16f else 11f) * d, fill)
        fill.color = 0xFFFFFFFF.toInt(); c.drawCircle(cx, cy, (if (big) 6f else 4f) * d, fill)
        line.color = accent; line.strokeWidth = 1.5f * d; c.drawCircle(cx, cy, (if (big) 11f else 8f) * d, line)

        // 레이저 강조 고리
        if (pulseT != 0L) {
            val p = (now - pulseT) / 900f
            if (p >= 1f) pulseT = 0L else {
                alive = true
                for (k in 0..2) {
                    val pp = (p - k * 0.12f).coerceIn(0f, 1f)
                    line.color = (0xFF4081 and 0xFFFFFF) or (((1f - pp) * 255).toInt() shl 24); line.strokeWidth = 3f * d
                    c.drawCircle(cx, cy, (10f + pp * 110f) * d, line)
                }
            }
        }

        // 위쪽 상태 줄
        text.textSize = 14f * d; text.color = if (locked) 0xFFFF8A80.toInt() else 0xFFE0F7FF.toInt(); text.alpha = 255
        val head = (if (mode == WandMode.PRESENT) "발표 모드" else "지휘봉") + (if (locked) " · 잠김" else "")
        headWrap.draw(c, head, width / 2f, map.top - 14f * d + text.ascent(), width - 24f * d, text, height)
        var below = map.bottom + 8f * d // 아래 안내는 줄 수만큼 밀려 내려간다
        if (status.isNotEmpty()) { text.textSize = 13f * d; text.color = 0xFFFFE082.toInt(); below += statusWrap.draw(c, status, width / 2f, below, width - 24f * d, text, height) + 6f * d }
        targetId?.let { id -> boxes.firstOrNull { it.id == id }?.let { b ->
            text.textSize = 15f * d; text.color = 0xFFFFFFFF.toInt()
            targetWrap.draw(c, "가리킨 창: " + b.name.take(60), width / 2f, below, width - 24f * d, text, height)
        } }

        // 기준 맞추기 카운트다운
        if (countdown > 0) {
            alive = true
            text.textSize = 72f * d; text.color = 0xFFFFFFFF.toInt(); text.alpha = 230
            c.drawText(countdown.toString(), width / 2f, map.centerY() + 24f * d, text)
            text.textSize = 15f * d; text.alpha = 255
            val guide = "노트북 화면 가운데를 폰으로 겨누고 가만히"
            countWrap.draw(c, guide, width / 2f, map.top - 34f * d - countWrap.measure(guide, width - 24f * d, text).height, width - 24f * d, text, height)
        }

        // 휘두르기 확인 글자(방향 화살표 포함)
        flashText?.let { s ->
            val p = (now - flashT) / app.linkbridge.ui.WrapText.showMs(s, 1200L).toFloat()
            if (p >= 1f) flashText = null else {
                alive = true
                val arrow = when (flashDir) { AirDir.UP -> "⬆ "; AirDir.DOWN -> "⬇ "; AirDir.LEFT -> "⬅ "; AirDir.RIGHT -> "➡ "; null -> "" }
                text.textSize = (if (s.length > 14) 18f else 26f) * d; text.color = 0xFFFFFFFF.toInt(); text.alpha = (((1f - p) * 4f).coerceAtMost(1f) * 255).toInt()
                flashWrap.draw(c, arrow + s, width / 2f, height * 0.68f - p * 30f * d, width - 32f * d, text, height - (64f * d).toInt()) // 아래 칩 줄 위까지만
            }
        }
        if (alive) postInvalidateOnAnimation()
    }

    companion object { private const val TRAIL = 14 }
}
