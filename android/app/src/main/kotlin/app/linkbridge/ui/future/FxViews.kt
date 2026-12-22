package app.linkbridge.ui.future

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import app.linkbridge.core.FxHudCell
import app.linkbridge.core.FxLevel
import app.linkbridge.core.FxStrokePts
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

private const val NEON = 0xFF00E5FF.toInt()
private const val NEON_DIM = 0x5500E5FF
private const val AMBER = 0xFFFFC857.toInt()
private const val RED = 0xFFFF6B6B.toInt()
private const val GRAY = 0xFF6B7FA3.toInt()
private const val TEXT = 0xFFE0F7FF.toInt()
private const val TEXT_DIM = 0xFF9FB0C8.toInt()

private fun levelColor(l: FxLevel) = when (l) { FxLevel.OK -> NEON; FxLevel.WARN -> AMBER; FxLevel.CRIT -> RED; FxLevel.NONE -> GRAY }

/**
 * 노트북 상태판: 가운데 겹 고리 세 개(노트북 배터리·노트북 CPU·이 폰 배터리)와 돌아가는 탐색선, 둘레의 칸 글자.
 * 60fps 로 다시 그리지만 그리는 중에는 객체를 만들지 않는다(Paint·RectF 재사용, 글자는 [setCells] 때 한 번만 만든다).
 * 값이 바뀌면 고리가 부드럽게 따라간다(지수 보간). 화면 밖(보이지 않음)이면 다시 그리지 않는다.
 */
class FxHudView(ctx: Context) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = NEON_DIM; strokeWidth = 1f * d }
    private val sweep = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; color = NEON }
    private val big = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = TEXT; typeface = android.graphics.Typeface.create("sans-serif-light", android.graphics.Typeface.NORMAL) }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = TEXT_DIM }
    private val titleP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = NEON }
    private val rect = RectF()
    private var cells: List<FxHudCell> = emptyList()
    private val shown = FloatArray(3)
    private val target = FloatArray(3)
    private val colors = IntArray(3) { GRAY }
    private var clock = ""
    private var lastNs = 0L
    private var t0 = SystemClock.uptimeMillis()
    private var cx = 0f; private var cy = 0f; private var r = 0f
    private var landscape = false

    /** 칸 갱신(최대 1초에 한 번). 칸 아이디: battery·cpu·phone 은 고리, 나머지는 글자. */
    fun setCells(c: List<FxHudCell>, clockText: String) {
        cells = c; clock = clockText
        for (cell in c) {
            val i = when (cell.id) { "battery" -> 0; "cpu" -> 1; "phone" -> 2; else -> -1 }
            if (i >= 0) { target[i] = max(0f, cell.ratio); colors[i] = levelColor(cell.level) }
        }
        postInvalidateOnAnimation()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        landscape = w > h
        cx = w / 2f
        cy = if (landscape) h / 2f else h * 0.38f
        r = if (landscape) min(w * 0.22f, h * 0.42f) else min(w * 0.40f, h * 0.30f)
    }

    override fun onDraw(c: Canvas) {
        val now = System.nanoTime()
        val dt = if (lastNs == 0L) 0.016f else ((now - lastNs) / 1e9f).coerceIn(0.001f, 0.1f)
        lastNs = now
        val k = 1f - Math.exp((-6f * dt).toDouble()).toFloat()
        for (i in 0 until 3) { val diff = target[i] - shown[i]; if (kotlin.math.abs(diff) > 0.001f) shown[i] += diff * k else shown[i] = target[i] }

        val sw = 7f * d
        // 눈금
        val tickR0 = r * 1.30f; val tickR1 = r * 1.36f
        for (i in 0 until 60) {
            val a = Math.toRadians(i * 6.0 - 90.0)
            val len = if (i % 5 == 0) tickR1 + 4f * d else tickR1
            c.drawLine(cx + tickR0 * cos(a).toFloat(), cy + tickR0 * sin(a).toFloat(), cx + len * cos(a).toFloat(), cy + len * sin(a).toFloat(), tick)
        }
        // 고리 3개(바깥 → 안): 노트북 배터리, 노트북 CPU, 이 폰
        for (i in 0 until 3) {
            val rr = r * (1.15f - 0.25f * i)
            rect.set(cx - rr, cy - rr, cx + rr, cy + rr)
            arc.strokeWidth = sw; arc.color = (colors[i] and 0x00FFFFFF) or 0x33000000
            c.drawArc(rect, -90f, 360f, false, arc)
            glow.strokeWidth = sw * 2.2f; glow.color = (colors[i] and 0x00FFFFFF) or 0x30000000
            c.drawArc(rect, -90f, 360f * shown[i], false, glow)
            arc.color = colors[i]
            c.drawArc(rect, -90f, 360f * shown[i], false, arc)
        }
        // 탐색선(6초에 한 바퀴)
        val ang = Math.toRadians(((SystemClock.uptimeMillis() - t0) % 6000L) / 6000.0 * 360.0 - 90.0)
        sweep.strokeWidth = 2f * d
        for (j in 0 until 6) {
            val a = ang - Math.toRadians(j * 4.0)
            sweep.alpha = 255 - j * 40
            c.drawLine(cx + r * 0.25f * cos(a).toFloat(), cy + r * 0.25f * sin(a).toFloat(), cx + r * 1.0f * cos(a).toFloat(), cy + r * 1.0f * sin(a).toFloat(), sweep)
        }
        // 가운데 시계
        big.textSize = r * 0.34f; big.textAlign = Paint.Align.CENTER
        c.drawText(clock, cx, cy + big.textSize * 0.35f, big)

        drawCells(c)
        if (visibility == VISIBLE && isShown) postInvalidateOnAnimation()
    }

    private fun drawCells(c: Canvas) {
        if (cells.isEmpty()) return
        val w = width.toFloat(); val h = height.toFloat()
        // 칸을 네 모서리(가로) 또는 아래쪽 줄(세로)에 놓는다. 위치는 칸 아이디 순서로 정해 흔들리지 않는다.
        val order = arrayOf("battery", "cpu", "net", "phone", "top")
        val colW = if (landscape) w * 0.26f else w * 0.46f
        for ((idx, id) in order.withIndex()) {
            val cell = cells.firstOrNull { it.id == id } ?: continue
            val x: Float; val y: Float
            if (landscape) {
                val left = idx % 2 == 0
                x = if (left) w * 0.04f else w * 0.96f - colW
                y = h * (0.12f + 0.30f * (idx / 2))
            } else {
                x = w * 0.04f + (idx % 2) * (w * 0.50f)
                y = h * 0.64f + (idx / 2) * h * 0.115f
            }
            val align = if (landscape && idx % 2 == 1) Paint.Align.RIGHT else Paint.Align.LEFT
            val tx = if (align == Paint.Align.RIGHT) x + colW else x
            titleP.textSize = 12f * d; titleP.textAlign = align
            big.textSize = 26f * d; big.textAlign = align
            small.textSize = 11.5f * d; small.textAlign = align
            c.drawText(cell.title, tx, y, titleP)
            big.color = levelColor(cell.level).let { if (cell.level == FxLevel.OK) TEXT else it }
            c.drawText(cell.value, tx, y + 28f * d, big)
            big.color = TEXT
            c.drawText(ellipsize(cell.note, small, colW), tx, y + 46f * d, small)
        }
    }

    private fun ellipsize(s: String, p: Paint, maxW: Float): String {
        if (p.measureText(s) <= maxW) return s
        val n = p.breakText(s, true, maxW - p.measureText("…"), null)
        return s.substring(0, n.coerceAtLeast(0)) + "…"
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); lastNs = 0L; postInvalidateOnAnimation() }
}

/**
 * 허공 그리기 판: 누르고 있는 동안만 [feed] 로 받은 움직임이 펜 자국이 된다(떼면 끝). 자국은 네온으로 그리고 천천히 사라진다.
 * 점은 고정 배열에 쌓아 재사용한다(그리는 중 객체 생성 없음). 손을 떼면 한 획이 [onStroke] 로 나간다.
 */
class FxPenView(ctx: Context) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private val maxPts = 600
    private val xs = FloatArray(maxPts); private val ys = FloatArray(maxPts)
    private var n = 0
    private var px = 0f; private var py = 0f
    private val fadeX = FloatArray(maxPts); private val fadeY = FloatArray(maxPts)
    private var fadeN = 0; private var fadeAt = 0L
    var down = false; private set
    var onStart: (() -> Unit)? = null
    var onStroke: ((FxStrokePts) -> Unit)? = null
    /** 그리는 중 움직임을 허용하는가(잠금·가림이면 false). */
    var allowed: () -> Boolean = { true }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; color = NEON }
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; color = 0x4000E5FF }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0x6600E5FF; strokeWidth = 1.5f * d }
    private val hint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = TEXT_DIM; textAlign = Paint.Align.CENTER }
    private val path = android.graphics.Path()
    var hintText = "여기를 누른 채 폰을 움직여 허공에 그려요"

    /** 손을 대고 있는 동안 자이로로 계산한 이동량(픽셀). */
    fun feed(dx: Float, dy: Float) {
        if (!down) return
        px = (px + dx).coerceIn(0f, width.toFloat()); py = (py + dy).coerceIn(0f, height.toFloat())
        if (n < maxPts) {
            if (n == 0 || kotlin.math.hypot(px - xs[n - 1], py - ys[n - 1]) >= 2f * d) { xs[n] = px; ys[n] = py; n++ }
        }
        postInvalidateOnAnimation()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!allowed()) return true
                parent?.requestDisallowInterceptTouchEvent(true) // 바깥 스크롤이 그리기를 가로채지 않게
                down = true; n = 0; fadeN = 0
                px = width / 2f; py = height / 2f
                xs[0] = px; ys[0] = py; n = 1
                onStart?.invoke()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (down) { down = false; finish() }
        }
        postInvalidateOnAnimation()
        return true
    }

    /** 화면 밖으로 나가거나 잠기면 호출: 그리던 획을 버린다(보내지 않는다). */
    fun abort() { down = false; n = 0; fadeN = 0; postInvalidateOnAnimation() }

    private fun finish() {
        if (n >= 2) {
            val s = FxStrokePts(xs.copyOf(n), ys.copyOf(n))
            System.arraycopy(xs, 0, fadeX, 0, n); System.arraycopy(ys, 0, fadeY, 0, n); fadeN = n; fadeAt = SystemClock.uptimeMillis()
            n = 0
            onStroke?.invoke(s)
        } else n = 0
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        c.drawRoundRect(1f, 1f, w - 1f, h - 1f, 18f * d, 18f * d, border)
        if (!down && fadeN == 0) { hint.textSize = 14f * d; c.drawText(hintText, w / 2f, h / 2f, hint) }
        val age = SystemClock.uptimeMillis() - fadeAt
        val pn: Int; val ax: FloatArray; val ay: FloatArray; var alpha = 255
        if (down && n > 0) { pn = n; ax = xs; ay = ys }
        else if (fadeN > 0 && age < 1500) { pn = fadeN; ax = fadeX; ay = fadeY; alpha = (255 * (1f - age / 1500f)).toInt() }
        else { fadeN = 0; return }
        path.rewind(); path.moveTo(ax[0], ay[0])
        for (i in 1 until pn) path.lineTo(ax[i], ay[i])
        halo.strokeWidth = 14f * d; halo.alpha = alpha / 5
        c.drawPath(path, halo)
        line.strokeWidth = 4f * d; line.alpha = alpha
        c.drawPath(path, line)
        dot.alpha = alpha
        c.drawCircle(ax[pn - 1], ay[pn - 1], 6f * d, dot)
        postInvalidateOnAnimation()
    }
}
