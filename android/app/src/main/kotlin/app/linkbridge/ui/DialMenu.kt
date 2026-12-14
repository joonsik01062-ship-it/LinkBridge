package app.linkbridge.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * 도넛 다이얼 메뉴: 화면 왼쪽 가운데의 둥근 [기능] 버튼을 누르면 그 둘레에 호(링) 모양으로 기능 버튼이 펼쳐지고,
 * 링 위에서 손가락을 원호 방향으로 끌면 항목이 돌면서 더 많은 기능이 나온다(한 번에 5~6개).
 * 항목을 누르면 실행하고 링은 닫힌다(옵션 항목은 열려 있다). 링 밖을 누르거나 가운데 버튼을 다시 누르면 닫힌다.
 * 닫혀 있을 때는 [기능] 버튼 말고는 터치를 가로채지 않아 아래 화면이 그대로 조작된다.
 * 일반 View 로 만들어 FrameLayout 기반 화면 어디에나 위에 얹을 수 있다(전체 크기로 넣는다).
 */
class DialMenuView(ctx: Context) : FrameLayout(ctx) {
    /** 키 전송·다른 화면 이동처럼 화면 밖으로 나가는 일은 화면(액티비티)이 한다. */
    interface Host {
        fun onKeys(keys: List<KeySpec>)
        fun onOpen(className: String)
    }

    var host: Host? = null

    /** true 면 기능 버튼을 오른쪽 가운데에 두고 링을 왼쪽으로 펼친다(왼손용). 기본은 왼쪽. */
    var rightSide: Boolean = false
        set(v) { if (field != v) { field = v; edgeInset = 0f; relayoutGeometry(); requestApplyInsets() } }
    val isOpen: Boolean get() = open

    private var items: List<DialAction> = emptyList()
    private val itemViews = ArrayList<TextView>()
    private val d = resources.displayMetrics.density
    private fun dp(v: Float) = v * d
    private val fabPx = dp(56f).toInt()
    private val itemPx = dp(52f).toInt()
    private val margin = dp(8f)
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop.toFloat()

    private val fab = TextView(ctx).apply {
        text = LABEL_CLOSED; setTextColor(Color.WHITE); textSize = 13f; typeface = android.graphics.Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER; alpha = 0.78f; isClickable = true; isFocusable = true
        contentDescription = "기능 메뉴 열기"
        background = circle(0xE61565C0.toInt(), 0x66FFFFFF)
        elevation = dp(4f)
        setOnClickListener { toggle() }
    }
    private val hintView = TextView(ctx).apply {
        text = "손가락으로 링을\n돌려 보세요"; setTextColor(Color.WHITE); textSize = 12f; gravity = Gravity.CENTER; visibility = View.GONE
        setPadding(dp(10f).toInt(), dp(6f).toInt(), dp(10f).toInt(), dp(6f).toInt())
        background = GradientDrawable().apply { cornerRadius = dp(14f); setColor(0xE6102030.toInt()); setStroke(dp(1f).toInt(), 0x66FFFFFF) }
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; color = 0xB3101820.toInt() }
    private val ringEdgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; color = 0x66FFFFFF }
    private val arc = RectF()

    private var open = false
    private var progress = 0f
    private var anim: ValueAnimator? = null
    private var spin: ValueAnimator? = null
    private var offset = 0f
    private var vel = 0f // 항목/초
    private var cx = 0f; private var cy = 0f
    private var radius = dp(120f)
    private var step = 30f
    private var visible = 5

    // 터치 상태
    private var downX = 0f; private var downY = 0f; private var downFar = false
    private var dragging = false
    private var lastTheta = 0f
    private var lastMoveAt = 0L
    private var lastTickItem = 0
    private var edgeInset = 0f // 화면 가장자리의 제스처·노치 영역(px)

    init {
        setWillNotDraw(false)
        clipChildren = false
        addView(fab, LayoutParams(fabPx, fabPx))
        addView(hintView, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    override fun onApplyWindowInsets(insets: android.view.WindowInsets): android.view.WindowInsets {
        // 뒤로 가기 제스처나 노치와 겹치지 않게 기능 버튼을 그만큼 안쪽으로 둔다(너무 크면 32dp 까지만).
        val g = insets.systemGestureInsets
        val cut = insets.displayCutout
        val side = if (rightSide) maxOf(g.right, cut?.safeInsetRight ?: 0) else maxOf(g.left, cut?.safeInsetLeft ?: 0)
        val e = min(side.toFloat(), dp(32f))
        if (e != edgeInset) { edgeInset = e; relayoutGeometry() }
        return super.onApplyWindowInsets(insets)
    }

    private fun circle(fill: Int, stroke: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(fill); setStroke(dp(1.5f).toInt(), stroke) }

    /** 항목 목록을 바꾼다(거르기는 부르는 쪽이 [DialModel.filter] 로 미리 한다). */
    fun setItems(list: List<DialAction>) {
        itemViews.forEach { removeView(it) }
        itemViews.clear()
        items = list
        for (a in list) {
            val tv = TextView(context).apply {
                setTextColor(Color.WHITE); textSize = 12f; typeface = android.graphics.Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER; setPadding(dp(2f).toInt(), 0, dp(2f).toInt(), 0); maxLines = 2
                // 글자가 길면 칸에 맞게 줄여 잘리지 않게 한다.
                setAutoSizeTextTypeUniformWithConfiguration(8, 12, 1, TypedValue.COMPLEX_UNIT_SP)
                isClickable = true; isFocusable = true; contentDescription = a.desc; visibility = View.GONE
                elevation = dp(3f)
                setOnClickListener { click(a) }
            }
            itemViews.add(tv)
            addView(tv, LayoutParams(itemPx, itemPx))
        }
        offset = 0f
        refresh()
        relayoutGeometry()
    }

    /** 항목 글자·켜짐 표시를 다시 그린다. */
    fun refresh() {
        for (i in items.indices) {
            val a = items[i]; val tv = itemViews[i]
            tv.text = a.label()
            val on = (a as? DialAction.Toggle)?.checked?.invoke() == true
            tv.background = circle(if (on) 0xF02E7D32.toInt() else 0xE0263238.toInt(), if (on) 0xFFA5D6A7.toInt() else 0x66FFFFFF)
            tv.contentDescription = if (a is DialAction.Toggle) a.desc + if (on) ", 켜짐" else ", 꺼짐" else a.desc
        }
    }

    /** 뒤로 가기: 열려 있으면 닫고 true(화면은 그대로), 닫혀 있으면 false. */
    fun handleBack(): Boolean { if (!open) return false; close(); return true }

    fun toggle() { if (open) close() else openMenu() }

    private fun openMenu() {
        if (items.isEmpty()) return
        open = true
        fab.contentDescription = "기능 메뉴 접기"; fab.text = LABEL_OPEN; fab.alpha = 1f
        hintView.visibility = if (items.size > visible) View.VISIBLE else View.GONE
        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        animateProgress(1f)
    }

    fun close() {
        if (!open) return
        open = false; dragging = false
        spin?.cancel()
        fab.contentDescription = "기능 메뉴 열기"; fab.text = LABEL_CLOSED; fab.alpha = 0.78f
        hintView.visibility = View.GONE
        animateProgress(0f)
    }

    private fun animateProgress(to: Float) {
        anim?.cancel()
        anim = ValueAnimator.ofFloat(progress, to).apply {
            duration = 180; interpolator = DecelerateInterpolator()
            addUpdateListener { progress = it.animatedValue as Float; updatePositions(); invalidate() }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: Animator) { if (!open) { progress = 0f; updatePositions(); invalidate() } }
            })
            start()
        }
    }

    private fun click(a: DialAction) {
        if (!open) return
        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        if (!a.keepOpen) { open = false; dragging = false; spin?.cancel(); fab.text = LABEL_CLOSED; fab.alpha = 0.78f; fab.contentDescription = "기능 메뉴 열기"; hintView.visibility = View.GONE; animateProgress(0f) }
        when (a) {
            is DialAction.Keys -> host?.onKeys(a.keys)
            is DialAction.Toggle -> a.onToggle()
            is DialAction.Run -> a.run()
            is DialAction.Open -> host?.onOpen(a.className)
        }
        refresh()
    }

    // ───────── 배치 ─────────
    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); relayoutGeometry() }

    private fun relayoutGeometry() {
        val w = width; val h = height
        if (w <= 0 || h <= 0) return
        val edge = margin + edgeInset
        cx = DialModel.fabCenterX(w, rightSide, edge + fabPx / 2f); cy = h / 2f
        fab.translationX = cx - fabPx / 2f; fab.translationY = cy - fabPx / 2f
        val minR = fabPx / 2f + itemPx / 2f + dp(12f)
        // 오른쪽 배치는 거울이므로 반대편 끝까지의 거리를 같은 식으로 계산한다.
        radius = DialModel.ringRadius(w, h, if (rightSide) w - cx else cx, itemPx.toFloat(), margin, dp(150f), minR) ?: minR
        step = DialModel.stepDeg(radius, itemPx.toFloat(), dp(6f))
        visible = DialModel.visibleCount(items.size, step)
        hintView.measure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        val hw = hintView.measuredWidth.toFloat()
        hintView.translationX = (cx - hw / 2f).coerceIn(margin, (w - hw - margin).coerceAtLeast(margin)); hintView.translationY = cy + fabPx / 2f + dp(8f)
        if (open) hintView.visibility = if (items.size > visible) View.VISIBLE else View.GONE
        updatePositions()
        invalidate()
    }

    private fun updatePositions() {
        val n = items.size
        for (i in 0 until n) {
            val v = itemViews[i]
            if (progress <= 0f) { v.visibility = View.GONE; continue }
            val ang = DialModel.itemAngle(i, offset, n, step, visible)
            if (!DialModel.isVisible(ang, step)) { v.visibility = View.GONE; continue }
            val rad = Math.toRadians(DialModel.screenAngle(ang, rightSide).toDouble())
            val r = radius * progress
            v.translationX = (cx + r * cos(rad)).toFloat() - itemPx / 2f
            v.translationY = (cy + r * sin(rad)).toFloat() - itemPx / 2f
            v.alpha = DialModel.alphaFor(ang, step) * progress
            v.visibility = if (v.alpha > 0.02f) View.VISIBLE else View.GONE
        }
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        if (progress <= 0f || items.isEmpty()) return
        ringPaint.strokeWidth = itemPx + dp(14f)
        ringPaint.alpha = (0xB3 * progress).toInt()
        val r = radius * progress
        arc.set(cx - r, cy - r, cx + r, cy + r)
        val half = DialModel.SPAN_DEG / 2f + step / 2f
        val start = if (rightSide) 180f - half else -half
        // 어두운 배경에서도 링이 보이게 밝은 테두리를 먼저 깔고 그 위에 링을 그린다.
        ringEdgePaint.strokeWidth = ringPaint.strokeWidth + dp(3f)
        ringEdgePaint.alpha = (0x66 * progress).toInt()
        c.drawArc(arc, start, half * 2, false, ringEdgePaint)
        c.drawArc(arc, start, half * 2, false, ringPaint)
    }

    // ───────── 터치: 링 위에서 원호로 끌면 돌린다 ─────────
    private fun theta(x: Float, y: Float) = DialModel.angleDeg(x, y, cx, cy)

    private fun startTouch(e: MotionEvent) {
        downX = e.x; downY = e.y
        downFar = hypot(e.x - cx, e.y - cy) >= fabPx * 0.6f
        dragging = false
        spin?.cancel() // 돌아가는 중에 누르면 그 자리에서 멈춘다.
    }

    private fun maybeBeginDrag(e: MotionEvent): Boolean {
        if (dragging) return true
        if (!open || !downFar || items.size <= visible) return false
        if (hypot(e.x - downX, e.y - downY) <= slop) return false
        dragging = true
        lastTheta = theta(e.x, e.y); vel = 0f; lastMoveAt = SystemClock.uptimeMillis()
        lastTickItem = floor(offset).toInt()
        return true
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        if (!open) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { startTouch(e); return false }
            MotionEvent.ACTION_MOVE -> return maybeBeginDrag(e)
        }
        return dragging
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!open) return false // 닫혀 있으면 아래 화면에 넘긴다.
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> startTouch(e)
            MotionEvent.ACTION_MOVE -> if (maybeBeginDrag(e)) rotateTo(e)
            MotionEvent.ACTION_UP -> {
                if (dragging) endDrag()
                else close() // 링 밖(빈 곳)을 눌렀다 뗐다.
            }
            MotionEvent.ACTION_CANCEL -> if (dragging) endDrag()
        }
        return true
    }

    private fun rotateTo(e: MotionEvent) {
        if (hypot(e.x - cx, e.y - cy) < fabPx * 0.5f) return // 가운데 가까이는 각도가 불안정해 무시
        val th = theta(e.x, e.y)
        // 오른쪽 배치는 항목이 거울 각도에 있어 손가락이 도는 방향과 링이 도는 방향이 반대다.
        val dDeg = DialModel.deltaDeg(lastTheta, th) * (if (rightSide) -1f else 1f)
        lastTheta = th
        val before = offset
        offset = DialModel.wrapOffset(DialModel.offsetAfterDrag(offset, dDeg, step), items.size)
        // 감기(wrap) 때문에 값이 튀는 것을 속도 계산에서 빼려고 짧은 쪽 차이만 쓴다.
        var dOff = offset - before
        if (dOff > items.size / 2f) dOff -= items.size else if (dOff < -items.size / 2f) dOff += items.size
        val now = SystemClock.uptimeMillis()
        val dt = (now - lastMoveAt).coerceAtLeast(1) / 1000f
        lastMoveAt = now
        vel = 0.6f * vel + 0.4f * (dOff / dt)
        val tick = floor(offset).toInt()
        if (tick != lastTickItem) { lastTickItem = tick; performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
        updatePositions()
    }

    private fun endDrag() {
        dragging = false
        val target = DialModel.snapTarget(offset, vel)
        spin?.cancel()
        val from = offset
        spin = ValueAnimator.ofFloat(from, target.toFloat()).apply {
            duration = 320; interpolator = DecelerateInterpolator()
            addUpdateListener { offset = it.animatedValue as Float; updatePositions() }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: Animator) { offset = DialModel.wrapOffset(offset, items.size); updatePositions() }
            })
            start()
        }
    }

    override fun onDetachedFromWindow() {
        anim?.cancel(); spin?.cancel()
        super.onDetachedFromWindow()
    }

    companion object {
        private const val LABEL_CLOSED = "기능"
        private const val LABEL_OPEN = "접기"

        /** [className] 화면의 `companion` 에 `intent(Context, String)` 이 있고 매니페스트에 등록돼 있는지(없으면 항목을 숨긴다). */
        fun canOpen(ctx: Context, className: String): Boolean = runCatching { build(ctx, className, "x") != null }.getOrDefault(false)

        /** `Class.forName` + 리플렉션으로 `intent(Context, String)`(정적 또는 companion)을 불러 Intent 를 만든다. 못 찾으면 null. */
        fun build(ctx: Context, className: String, deviceId: String): Intent? = runCatching {
            val cls = Class.forName(className)
            val intent = runCatching { cls.getMethod("intent", Context::class.java, String::class.java).takeIf { java.lang.reflect.Modifier.isStatic(it.modifiers) } }.getOrNull()
                ?.invoke(null, ctx, deviceId) as? Intent
                ?: run {
                    val comp = cls.getField("Companion").get(null)
                    comp.javaClass.getMethod("intent", Context::class.java, String::class.java).invoke(comp, ctx, deviceId) as? Intent
                }
            intent?.takeIf { ctx.packageManager.resolveActivity(it, 0) != null }
        }.getOrNull()
    }
}
