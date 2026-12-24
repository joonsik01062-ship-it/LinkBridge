package app.linkbridge.ui.future

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import app.linkbridge.core.AirMode
import app.linkbridge.core.FillCenter
import app.linkbridge.core.HandPt

/**
 * 네온 손 골격 층(아이언맨 풍). **영상은 그리지 않고 골격만** 그리며 아무것도 저장하지 않는다. 터치는 받지 않는다(아래 터치패드가 그대로 받음).
 * 60fps 를 위해 그리기 중 객체를 만들지 않는다: 배열·Paint·그라디언트·RectF 는 모두 미리 만들어 재사용하고, 파티클은 고정 크기 배열이다.
 * 손 좌표는 카메라 한 프레임 전체를 화면에 꽉 채워(FILL_CENTER, 거울) 매핑한다 → 실제 손 위치와 화면 위 골격이 대략 일치.
 */
class HandAirOverlay(ctx: Context) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x4400E5FF; strokeWidth = 8f * d; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val bone = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF00E5FF.toInt(); strokeWidth = 2.4f * d; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val joint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE0FFFF.toInt(); strokeWidth = 6f * d; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val tipP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF40D0.toInt(); strokeWidth = 11f * d; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val trailP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF00E5FF.toInt(); strokeWidth = 5f * d; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val partP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFD740.toInt(); style = Paint.Style.FILL }
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFD740.toInt(); strokeWidth = 4f * d; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE0F7FF.toInt(); textSize = 14f * d; textAlign = Paint.Align.CENTER; isFakeBoldText = true; setShadowLayer(4f * d, 0f, 0f, 0xFF003344.toInt()) }
    private val haloR = 38f * d
    private val rect = RectF()

    // 손 최대 2개 × 21점 (화면 좌표)
    private val sp = FloatArray(2 * 21 * 2)
    private var hands = 0
    private val lines = FloatArray(CONN.size * 4)
    private val tips = FloatArray(5 * 2)
    private val joints = FloatArray(16 * 2)
    private var mode = AirMode.IDLE
    private var progress = 0f
    private var label = ""
    private val labelWrap = app.linkbridge.ui.WrapText()

    // 검지 끝 꼬리(고리 버퍼)
    private val trail = FloatArray(TRAIL * 2)
    private var tHead = 0; private var tCount = 0
    // 파티클(고정 배열)
    private val px = FloatArray(PARTS); private val py = FloatArray(PARTS)
    private val pvx = FloatArray(PARTS); private val pvy = FloatArray(PARTS); private val plife = FloatArray(PARTS)
    private var lastDraw = 0L
    private var seed = 12345

    init {
        isClickable = false; isFocusable = false; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        halo.shader = RadialGradient(0f, 0f, haloR, intArrayOf(0xCCFFE082.toInt(), 0x55FFB300, 0x00FFB300), floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
    }
    override fun onTouchEvent(event: MotionEvent?): Boolean = false

    private fun rnd(): Float { seed = seed * 1103515245 + 12345; return ((seed ushr 8) and 0xFFFF) / 65535f }

    /** 메인 스레드. [hs] 가 비면 골격을 지운다. */
    fun set(hs: List<List<HandPt>>, imgW: Int, imgH: Int, mode: AirMode, progress: Float, label: String) {
        this.mode = mode; this.progress = progress; this.label = label
        val m = FillCenter.map(imgW, imgH, width.toFloat(), height.toFloat(), true)
        hands = if (m == null) 0 else minOf(hs.size, 2)
        if (m != null) for (h in 0 until hands) {
            val l = hs[h]
            if (l.size < 21) { hands = 0; break }
            for (i in 0 until 21) { sp[(h * 21 + i) * 2] = m.x(l[i].x * imgW); sp[(h * 21 + i) * 2 + 1] = m.y(l[i].y * imgH) }
        }
        if (hands > 0) {
            val tx = sp[8 * 2]; val ty = sp[8 * 2 + 1]
            if (mode == AirMode.POINT || mode == AirMode.PINCH || mode == AirMode.DRAG) {
                tHead = (tHead + 1) % TRAIL; trail[tHead * 2] = tx; trail[tHead * 2 + 1] = ty; if (tCount < TRAIL) tCount++
                if (mode == AirMode.DRAG || rnd() < 0.5f) spawn(tx, ty, 1)
            } else if (tCount > 0) tCount--
        } else tCount = 0
        postInvalidateOnAnimation()
    }

    /** 클릭·끌기 시작 같은 순간에 빛 번짐과 파티클을 터뜨린다(메인 스레드). */
    fun burst() {
        if (hands == 0) return
        val x = (sp[4 * 2] + sp[8 * 2]) / 2f; val y = (sp[4 * 2 + 1] + sp[8 * 2 + 1]) / 2f
        spawn(x, y, 14); burstT = SystemClock.uptimeMillis(); burstX = x; burstY = y
        postInvalidateOnAnimation()
    }
    private var burstT = 0L; private var burstX = 0f; private var burstY = 0f

    fun clear() { hands = 0; tCount = 0; label = ""; mode = AirMode.IDLE; for (i in 0 until PARTS) plife[i] = 0f; invalidate() }

    private fun spawn(x: Float, y: Float, n: Int) {
        var left = n
        for (i in 0 until PARTS) {
            if (left == 0) break
            if (plife[i] <= 0f) {
                px[i] = x; py[i] = y
                val a = rnd() * 6.2832f; val v = (40f + rnd() * 120f) * d
                pvx[i] = kotlin.math.cos(a) * v; pvy[i] = kotlin.math.sin(a) * v; plife[i] = 0.5f + rnd() * 0.4f; left--
            }
        }
    }

    override fun onDraw(c: Canvas) {
        val now = SystemClock.uptimeMillis()
        val dt = if (lastDraw == 0L) 0.016f else ((now - lastDraw) / 1000f).coerceIn(0.001f, 0.05f)
        lastDraw = now
        var again = false
        if (hands > 0) {
            for (h in 0 until hands) {
                val o = h * 42
                for (k in CONN.indices) { val (a, b) = CONN[k]; lines[k * 4] = sp[o + a * 2]; lines[k * 4 + 1] = sp[o + a * 2 + 1]; lines[k * 4 + 2] = sp[o + b * 2]; lines[k * 4 + 3] = sp[o + b * 2 + 1] }
                c.drawLines(lines, glow); c.drawLines(lines, bone)
                var j = 0; var t = 0
                for (i in 0 until 21) { if (i in TIPS) { tips[t++] = sp[o + i * 2]; tips[t++] = sp[o + i * 2 + 1] } else { joints[j++] = sp[o + i * 2]; joints[j++] = sp[o + i * 2 + 1] } }
                c.drawPoints(joints, joint); c.drawPoints(tips, tipP)
            }
            // 집기 빛 번짐: 엄지-검지 중간(첫 손)
            if (mode == AirMode.PINCH || mode == AirMode.DRAG) {
                c.save(); c.translate((sp[8] + sp[16]) / 2f, (sp[9] + sp[17]) / 2f); c.drawCircle(0f, 0f, haloR * (if (mode == AirMode.DRAG) 1.25f else 1f), halo); c.restore()
            }
            if (progress > 0f) { val r = 26f * d; rect.set(sp[0] - r, sp[1] - r, sp[0] + r, sp[1] + r); c.drawArc(rect, -90f, 360f * progress, false, ring) }
        }
        // 꼬리
        if (tCount > 1) {
            var prev = tHead
            for (k in 1 until tCount) {
                val cur = (tHead - k + TRAIL) % TRAIL
                trailP.alpha = (200 * (1f - k.toFloat() / tCount)).toInt(); trailP.strokeWidth = (5f * (1f - k.toFloat() / tCount) + 1f) * d
                c.drawLine(trail[prev * 2], trail[prev * 2 + 1], trail[cur * 2], trail[cur * 2 + 1], trailP)
                prev = cur
            }
            again = true
        }
        // 파티클
        for (i in 0 until PARTS) {
            if (plife[i] <= 0f) continue
            plife[i] -= dt; px[i] += pvx[i] * dt; py[i] += pvy[i] * dt; pvx[i] *= 0.94f; pvy[i] *= 0.94f
            if (plife[i] > 0f) { partP.alpha = (255 * plife[i].coerceAtMost(1f)).toInt(); c.drawCircle(px[i], py[i], 2.5f * d, partP); again = true }
        }
        // 클릭 파문
        val bt = now - burstT
        if (burstT != 0L && bt < 400) {
            ring.alpha = (255 * (1f - bt / 400f)).toInt(); c.drawCircle(burstX, burstY, (10f + 60f * bt / 400f) * d, ring); ring.alpha = 255; again = true
        }
        if (label.isNotEmpty()) labelWrap.draw(c, label, width / 2f, 28f * d + txt.ascent(), width - 24f * d, txt, height)
        if (again) postInvalidateOnAnimation() else lastDraw = 0L
    }

    companion object {
        const val TRAIL = 18; const val PARTS = 48
        val TIPS = setOf(4, 8, 12, 16, 20)
        val CONN = listOf(
            0 to 1, 1 to 2, 2 to 3, 3 to 4, 0 to 5, 5 to 6, 6 to 7, 7 to 8, 5 to 9, 9 to 10, 10 to 11, 11 to 12,
            9 to 13, 13 to 14, 14 to 15, 15 to 16, 13 to 17, 17 to 18, 18 to 19, 19 to 20, 0 to 17,
        )
    }
}
