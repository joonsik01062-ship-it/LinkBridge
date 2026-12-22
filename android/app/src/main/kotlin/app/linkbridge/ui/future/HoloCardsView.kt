package app.linkbridge.ui.future

import android.content.Context
import android.graphics.Camera
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import app.linkbridge.core.HoloModel
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * 홀로그램 창 카드: 노트북 창을 3D 느낌(기울기·깊이·네온 테두리)의 카드로 펼친다. 좌우로 끌어 넘기고, 가운데 카드를 위로 휙 던지면 [Callback.onThrow](앞으로),
 * 아래로 던지면 최소화, 두 손가락을 벌리면 [Callback.onPinchOut](확대 스캔). [stack] 이면 카드가 반투명 층으로 겹쳐 앞뒤를 바꿔 본다.
 * 계산은 lbcore [HoloModel](시험 있음)이 하고 이 View 는 그리기·터치만 한다. 그리기 객체는 모두 미리 만들어 재사용한다(프레임마다 할당 없음).
 */
class HoloCardsView(ctx: Context) : View(ctx) {
    class Card(val id: String, val title: String, val exe: String, val minimized: Boolean)

    interface Callback {
        fun onThrow(card: Card, up: Boolean)
        fun onPinchOut(card: Card)
        fun onSelected(card: Card?)
        /** 위아래로 끌었지만 던지기로 치기에는 약했다. */
        fun onWeakThrow() {}
    }

    var callback: Callback? = null
    private val d = ctx.resources.displayMetrics.density
    private var cards: List<Card> = emptyList()
    private var titleLines: Array<String> = emptyArray()
    private var hues = FloatArray(0)
    var stack = false
        set(v) { field = v; invalidate() }

    /** 가운데에 오는 카드 위치(소수). */
    private var pos = 0f
    private var target = 0
    private var lastFrameT = 0L

    // 터치 상태
    private enum class M { NONE, HORIZ, VERT, PINCH }
    private var mode = M.NONE
    private var downX = 0f; private var downY = 0f; private var lastX = 0f
    private var dragY = 0f
    private var vt: VelocityTracker? = null
    private var pinch0 = 0f; private var pinchFired = false
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop.toFloat()
    private val minSpeed = 650f * d; private val minDist = 60f * d

    // 던지기 애니메이션
    private var flyDir = 0; private var flyT = 0L; private var flyCard = -1
    private var settleT = 0L

    // 재사용 그리기 객체
    private val cam = Camera(); private val mat = Matrix(); private val rect = RectF()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; isFakeBoldText = true }
    private val hsv = FloatArray(3)
    private var bgShader: LinearGradient? = null

    init { cam.setLocation(0f, 0f, -16f) }

    val selected: Card? get() = cards.getOrNull(target)

    fun setCards(list: List<Card>) {
        val keepId = selected?.id
        cards = list
        hues = FloatArray(list.size) { ((list[it].exe.hashCode() and 0x7fffffff) % 360).toFloat() }
        titleLines = Array(list.size) { "" }
        relayoutText()
        val idx = if (keepId != null) list.indexOfFirst { it.id == keepId } else -1
        target = if (idx >= 0) idx else min(target, max(0, list.size - 1))
        if (pos > list.size - 1) pos = max(0, list.size - 1).toFloat()
        flyDir = 0; flyCard = -1
        callback?.onSelected(selected)
        invalidate()
    }

    private fun cardW() = min(width * 0.62f, 330f * d)
    private fun cardH() = cardW() * 0.78f

    private fun relayoutText() {
        if (width == 0) return
        text.textSize = 17f * d
        val maxW = cardW() - 28f * d
        for (i in cards.indices) {
            val t = cards[i].title.ifBlank { cards[i].exe.ifBlank { "이름 없는 창" } }
            val n = text.breakText(t, true, maxW, null)
            titleLines[i] = if (n >= t.length) t else t.substring(0, max(0, n - 1)) + "…"
        }
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        bgShader = LinearGradient(0f, 0f, 0f, h.toFloat(), 0xFF020B14.toInt(), 0xFF0B2236.toInt(), Shader.TileMode.CLAMP)
        relayoutText()
    }

    fun select(i: Int) { if (cards.isNotEmpty()) { target = i.coerceIn(0, cards.size - 1); callback?.onSelected(selected); invalidate() } }

    // ── 터치 ──
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (cards.isEmpty()) return true
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                mode = M.NONE; downX = e.x; downY = e.y; lastX = e.x; dragY = 0f; pinchFired = false
                vt?.recycle(); vt = VelocityTracker.obtain().also { it.addMovement(e) }
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (e.pointerCount == 2) {
                mode = M.PINCH; pinch0 = hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1)); dragY = 0f
            }
            MotionEvent.ACTION_MOVE -> {
                vt?.addMovement(e)
                when (mode) {
                    M.PINCH -> if (e.pointerCount >= 2 && !pinchFired) {
                        val dist = hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))
                        if (pinch0 > 0f && dist / pinch0 >= 1.35f) { pinchFired = true; selected?.let { callback?.onPinchOut(it) } }
                    }
                    M.NONE -> {
                        val dx = e.x - downX; val dy = e.y - downY
                        if (hypot(dx, dy) > slop) mode = if (abs(dy) > abs(dx) * 1.2f) M.VERT else M.HORIZ
                    }
                    M.HORIZ -> { pos = (pos - (e.x - lastX) / (cardW() * 0.55f)).coerceIn(-0.4f, cards.size - 0.6f); target = Math.round(pos).coerceIn(0, cards.size - 1); lastX = e.x; invalidate() }
                    M.VERT -> { dragY = e.y - downY; invalidate() }
                }
            }
            MotionEvent.ACTION_UP -> {
                vt?.addMovement(e); vt?.computeCurrentVelocity(1000)
                val vx = vt?.xVelocity ?: 0f; val vy = vt?.yVelocity ?: 0f
                when (mode) {
                    M.HORIZ -> { target = HoloModel.snap(pos, -vx / (cardW() * 0.55f), cards.size); callback?.onSelected(selected) }
                    M.VERT -> {
                        val t = HoloModel.throwOf(e.x - downX, e.y - downY, vx, vy, minSpeed, minDist)
                        if (t != HoloModel.Throw.NONE) {
                            flyDir = if (t == HoloModel.Throw.UP) -1 else 1; flyT = SystemClock.uptimeMillis(); flyCard = target
                            callback?.onThrow(cards[target], t == HoloModel.Throw.UP)
                        } else { dragY = 0f; callback?.onWeakThrow() }
                    }
                    M.NONE -> { // 탭: 옆 카드를 눌렀으면 그 카드를 가운데로
                        val dx = e.x - width / 2f
                        if (abs(dx) > cardW() * 0.5f) select(target + if (dx > 0) 1 else -1)
                        else if (abs(e.y - height * 0.46f) < cardH() / 2f) selected?.let { callback?.onThrow(it, true) } // 가운데 카드 누르기 = 앞으로
                    }
                    M.PINCH -> {}
                }
                mode = M.NONE; vt?.recycle(); vt = null; invalidate()
            }
            MotionEvent.ACTION_CANCEL -> { mode = M.NONE; dragY = 0f; vt?.recycle(); vt = null; invalidate() }
        }
        return true
    }

    // ── 그리기 ──
    private fun col(h: Float, s: Float, v: Float, a: Float): Int {
        hsv[0] = h; hsv[1] = s; hsv[2] = v
        return (Color.HSVToColor(hsv) and 0x00FFFFFF) or ((a.coerceIn(0f, 1f) * 255).toInt() shl 24)
    }

    override fun onDraw(c: Canvas) {
        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrameT == 0L) 16L else min(48L, now - lastFrameT); lastFrameT = now
        var animating = false
        // 배경: 어두운 푸른 그라데이션 + 가운데 빛
        fill.shader = bgShader; fill.color = Color.WHITE; c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fill); fill.shader = null

        if (cards.isEmpty()) {
            text.textSize = 16f * d; text.color = 0xFF80DEEA.toInt(); text.alpha = 255
            c.drawText("펼칠 창이 없어요", width / 2f, height / 2f, text); return
        }
        // 위치를 목표로 부드럽게(스프링 비슷하게)
        if (mode != M.HORIZ) {
            val diff = target - pos
            if (abs(diff) > 0.002f) { pos += diff * min(1f, dt / 90f); animating = true } else pos = target.toFloat()
        }
        val cw = cardW(); val ch = cardH()
        val cx = width / 2f; val cy = height * 0.46f
        for (i in HoloModel.drawOrder(cards.size, pos)) {
            val off = i - pos
            if (abs(off) > 4.5f) continue
            val xf = if (stack) HoloModel.stack(off) else HoloModel.fan(off)
            var yShift = xf.y * ch
            var alpha = xf.alpha
            if (i == flyCard && flyDir != 0) {
                val p = ((now - flyT) / 260f).coerceIn(0f, 1f)
                yShift += dragY + flyDir * (height * 0.9f) * p * p
                alpha *= (1f - p)
                animating = true
                if (now - flyT > 1700) { flyDir = 0; flyCard = -1; dragY = 0f }
            } else if (i == target && mode == M.VERT) yShift += dragY
            if (alpha <= 0.02f) continue
            c.save()
            c.translate(cx + xf.x * cw * 1.15f, cy + yShift)
            cam.save(); cam.rotateY(xf.rotY); cam.getMatrix(mat); cam.restore()
            c.concat(mat)
            c.scale(xf.scale, xf.scale)
            drawCard(c, i, cw, ch, alpha, i == target)
            c.restore()
        }
        // 아래 이름·순서
        selected?.let {
            text.textSize = 14f * d; text.color = 0xFFB2EBF2.toInt(); text.alpha = 255
            c.drawText("${target + 1} / ${cards.size}" + if (stack) "  ·  겹쳐 보기" else "", width / 2f, height * 0.46f + cardH() * 0.62f + 30f * d, text)
        }
        if (animating || mode != M.NONE) postInvalidateOnAnimation()
    }

    private fun drawCard(c: Canvas, i: Int, cw: Float, ch: Float, alpha: Float, front: Boolean) {
        val card = cards[i]; val h = hues[i]
        rect.set(-cw / 2f, -ch / 2f, cw / 2f, ch / 2f)
        val r = 18f * d
        // 면: 어둡고 약간 푸른 유리 + 가장자리 빛
        fill.color = col(h, 0.55f, if (card.minimized) 0.18f else 0.30f, alpha * (if (stack && !front) 0.5f else 0.78f))
        c.drawRoundRect(rect, r, r, fill)
        // 네온 테두리(번짐 + 선명한 선)
        glow.strokeWidth = 9f * d; glow.color = col(h, 0.6f, 1f, alpha * 0.22f); c.drawRoundRect(rect, r, r, glow)
        line.strokeWidth = (if (front) 2.6f else 1.6f) * d; line.color = col(h, 0.55f, 1f, alpha); c.drawRoundRect(rect, r, r, line)
        // 위쪽 제목 띠
        fill.color = col(h, 0.6f, 0.9f, alpha * 0.16f)
        rect.set(-cw / 2f + 3f * d, -ch / 2f + 3f * d, cw / 2f - 3f * d, -ch / 2f + 44f * d)
        c.drawRoundRect(rect, r * 0.7f, r * 0.7f, fill)
        text.textSize = 17f * d; text.color = Color.WHITE; text.alpha = (alpha * 255).toInt()
        c.drawText(titleLines.getOrElse(i) { "" }, 0f, -ch / 2f + 30f * d, text)
        // 가운데: 프로그램 머리글자(큰 원 안)
        val initial = card.exe.firstOrNull()?.uppercaseChar()?.toString() ?: "□"
        line.strokeWidth = 2f * d; line.color = col(h, 0.5f, 1f, alpha * 0.7f); c.drawCircle(0f, 6f * d, 36f * d, line)
        text.textSize = 34f * d; text.color = col(h, 0.25f, 1f, alpha); c.drawText(initial, 0f, 18f * d, text)
        // 아래: 프로그램 이름·상태
        text.textSize = 12f * d; text.color = col(h, 0.2f, 1f, alpha * 0.8f)
        c.drawText((card.exe.removeSuffix(".exe").ifBlank { "프로그램" }) + if (card.minimized) " · 최소화됨" else "", 0f, ch / 2f - 14f * d, text)
    }
}
