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

    /** 링이 열리거나 닫힐 때(true=열림). 화면은 열릴 때 눌려 있던 끌기·공중 마우스를 놓아 입력이 새지 않게 한다. */
    var onOpenChanged: ((Boolean) -> Unit)? = null
    /** 링을 쓰는 동안(열기·항목 누르기·돌리기) 불린다. 미래 터치의 '한동안 안 만져서 잠김' 타이머를 늦추는 데 쓴다. */
    var onActivity: (() -> Unit)? = null

    /** true 면 기능 버튼을 오른쪽 가운데에 두고 링을 왼쪽으로 펼친다(왼손용). 기본은 왼쪽. */
    var rightSide: Boolean = false
        set(v) { if (field != v) { field = v; edgeInset = 0f; relayoutGeometry(); requestApplyInsets() } }
    val isOpen: Boolean get() = open

    private var items: List<DialAction> = emptyList()
    /** 처음(1단계) 목록과, 묶음 안에 들어와 있을 때 그 묶음(2단계). 링은 2단계까지만 있다. */
    private var rootItems: List<DialAction> = emptyList()
    private var group: DialAction.Group? = null
    /** 열기·들어가기·뒤로·닫기 상태와 단계별 보던 위치(순수 모델, 시험 대상). */
    private val nav = RingNav()
    private val legendPrefs by lazy { context.getSharedPreferences("dial_ui", Context.MODE_PRIVATE) }
    /** 즐겨찾기 아이디(항목을 길게 누르면 켜고 끈다). 각 단계 맨 앞에 놓인다. */
    private var favs: Set<String> = emptySet()
    /** 일회성 동작(복사·붙여넣기 등) 뒤에도 링을 닫지 않기(기능 버튼을 길게 눌러 켜고 끈다). */
    private var keepAfterAction = false
    private val itemViews = ArrayList<TextView>()
    private val d = resources.displayMetrics.density
    private fun dp(v: Float) = v * d
    private val fabPx = dp(60f).toInt()
    private val itemPx = dp(58f).toInt()
    private val margin = dp(8f)
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop.toFloat()

    private val fab = TextView(ctx).apply {
        text = LABEL_CLOSED; setTextColor(Color.WHITE); textSize = 13f; typeface = android.graphics.Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER; alpha = 0.78f; isClickable = true; isFocusable = true
        contentDescription = "기능 메뉴 열기"
        background = circle(0xE61565C0.toInt(), 0x66FFFFFF)
        elevation = dp(4f)
        setOnClickListener { toggle() }
        setOnLongClickListener { toggleKeepAfter(); true }
    }
    private val hintView = TextView(ctx).apply {
        text = "손가락으로 링을\n돌려 보세요"; setTextColor(Color.WHITE); textSize = 12f; gravity = Gravity.CENTER; visibility = View.GONE
        setPadding(dp(10f).toInt(), dp(6f).toInt(), dp(10f).toInt(), dp(6f).toInt())
        background = GradientDrawable().apply { cornerRadius = dp(14f); setColor(0xE6102030.toInt()); setStroke(dp(1f).toInt(), 0x66FFFFFF) }
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    /** 묶음 안에 있을 때 지금 어느 묶음인지(가운데 버튼 위). */
    private val crumbView = TextView(ctx).apply {
        setTextColor(Color.WHITE); textSize = 14f; typeface = android.graphics.Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; visibility = View.GONE
        setPadding(dp(12f).toInt(), dp(6f).toInt(), dp(12f).toInt(), dp(6f).toInt())
        background = GradientDrawable().apply { cornerRadius = dp(16f); setColor(0xE61565C0.toInt()) }
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    /** 처음 쓸 때(와 [도움말]) 한 번 보이는 색 설명. 아무 데나 누르면 닫힌다. */
    private val legendView = TextView(ctx).apply {
        text = LEGEND; setTextColor(Color.WHITE); textSize = 14f; visibility = View.GONE
        setPadding(dp(16f).toInt(), dp(12f).toInt(), dp(16f).toInt(), dp(12f).toInt())
        background = GradientDrawable().apply { cornerRadius = dp(16f); setColor(0xF2102030.toInt()); setStroke(dp(1f).toInt(), 0x88FFFFFF.toInt()) }
        isClickable = true
        setOnClickListener { hideLegend() }
        contentDescription = "링 사용 안내. 누르면 닫혀요."
    }
    /** 가로 화면·큰 글꼴에서 안내가 화면보다 길면 스크롤한다. */
    private val legendBox = android.widget.ScrollView(ctx).apply { visibility = View.GONE; elevation = dp(5f) }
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
        addView(crumbView, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        legendBox.addView(legendView)
        addView(legendBox, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = (margin * 2 + dp(32f)).toInt(); bottomMargin = (margin * 2).toInt() // 아래 relayoutGeometry 의 잰 크기와 같은 한도
        })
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

    /** 처음(1단계) 항목 목록을 바꾼다(거르기는 부르는 쪽이 [DialModel.resolve] 로 미리 한다). 묶음 안에 있었다면 처음으로 돌아온다. */
    fun setItems(list: List<DialAction>) {
        favs = legendPrefs.getStringSet("favs", emptySet())?.toSet() ?: emptySet()
        keepAfterAction = legendPrefs.getBoolean("keep_after_action", false)
        rootItems = list
        // 목록을 다시 받아도 보던 묶음은 그대로 둔다(있으면 새 목록의 같은 아이디 묶음으로 바꿔 쥔다).
        val gid = group?.id
        val ng = gid?.let { id -> list.firstOrNull { it.id == id } as? DialAction.Group }
        group = ng
        if (ng != null) { showLevel(levelOf(ng), offsetTo = offset) } else showLevel(levelOf(null), offsetTo = nav.offsetOf(null))
    }

    /** 한 단계에 보일 항목: 묶음 안이면 맨 앞에 [위로], 즐겨찾기는 그 뒤 맨 앞. */
    private fun levelOf(g: DialAction.Group?): List<DialAction> =
        DialModel.orderFavorites(if (g == null) rootItems else listOf<DialAction>(DialAction.Back()) + g.children(), favs)

    private fun toggleKeepAfter() {
        keepAfterAction = !keepAfterAction
        legendPrefs.edit().putBoolean("keep_after_action", keepAfterAction).apply()
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        Notice.show(context, if (keepAfterAction) "동작 후에도 링을 열어 둬요 (기능 버튼 길게 눌러 끄기)" else "동작 후 링이 닫혀요 (기능 버튼 길게 눌러 열어 두기)")
    }

    private fun toggleFavorite(a: DialAction) {
        if (a is DialAction.Back) return
        favs = DialModel.toggleFav(favs, a.id)
        legendPrefs.edit().putStringSet("favs", favs).apply()
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        Notice.show(context, a.label().replace("\n", " ") + if (a.id in favs) " — 즐겨찾기: 이 단계 맨 앞에 둬요 (길게 누르면 해제)" else " — 즐겨찾기 해제")
        showLevel(levelOf(group), offsetTo = 0f)
    }

    private fun showLevel(list: List<DialAction>, offsetTo: Float = 0f) {
        itemViews.forEach { removeView(it) }
        itemViews.clear()
        items = list
        for ((index, a) in list.withIndex()) {
            val tv = TextView(context).apply {
                setTextColor(Color.WHITE); textSize = 12f; typeface = android.graphics.Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER; setPadding(dp(2f).toInt(), 0, dp(2f).toInt(), 0); maxLines = 3
                // 글자가 길면 칸에 맞게 줄여 잘리지 않게 한다.
                setAutoSizeTextTypeUniformWithConfiguration(8, 13, 1, TypedValue.COMPLEX_UNIT_SP)
                isClickable = true; isFocusable = true; contentDescription = a.desc; visibility = View.GONE
                elevation = dp(3f)
                // 만들 때의 항목을 붙잡지 않는다: refresh 가 items 를 새 것(회색→눌리는 것)으로 바꾸므로 누른 순간의 것을 읽는다.
                setOnClickListener { RingNav.current(items, index)?.let(::click) }
                setOnLongClickListener { RingNav.current(items, index)?.let(::toggleFavorite); true }
            }
            itemViews.add(tv)
            addView(tv, LayoutParams(itemPx, itemPx))
        }
        offset = DialModel.wrapOffset(offsetTo, list.size)
        crumbView.text = group?.let { "‹ " + it.label().replace("\n", " ") } ?: ""
        crumbView.visibility = if (group != null && open) View.VISIBLE else View.GONE
        refresh()
        relayoutGeometry()
    }

    /** 묶음 안으로 들어간다: 링이 그 묶음의 항목(맨 앞에 [위로])으로 바뀐다. */
    private fun enter(g: DialAction.Group) {
        val start = nav.enter(g.id, offset) // 1단계의 보던 위치는 기억해 둔다
        group = g
        showLevel(levelOf(g), offsetTo = start)
        hintView.visibility = if (items.size > visible) View.VISIBLE else View.GONE
    }

    /** 링을 펼치고 [id] 묶음까지 바로 들어간다(도구 탭의 미래 줄에서 왔을 때). */
    fun openGroup(id: String) {
        if (!open) openMenu()
        (rootItems.firstOrNull { it.id == id } as? DialAction.Group)?.let { enter(it) }
    }

    /** 위로 나온다: 1단계는 들어가기 전에 보던 위치 그대로(맨 앞으로 튕기지 않는다). */
    private fun leaveGroup() {
        val back = nav.back(offset)
        group = null
        showLevel(levelOf(null), offsetTo = back)
    }

    /** 항목 글자·켜짐 표시를 다시 그린다. 묶음 안이면 그 묶음의 항목이 바뀌었는지(예: 미래 터치를 켜면 세부 항목이 생김)도 다시 읽는다. */
    fun refresh() {
        val g = group
        if (g != null && itemViews.isNotEmpty()) {
            val fresh = levelOf(g)
            if (fresh.map { it.id } != items.map { it.id }) { showLevel(fresh, offsetTo = offset); return }
            items = fresh
        }
        for (i in items.indices) {
            val a = items[i]; val tv = itemViews[i]
            val on = (a as? DialAction.Toggle)?.checked?.invoke() == true
            val off = a is DialAction.Disabled
            tv.text = when (a) {
                is DialAction.Group -> a.label() + " ›"
                is DialAction.Disabled -> a.label().replace("\n", "") + "\n" + a.reason
                else -> a.label()
            }
            tv.background = when {
                off -> circle(0xB0424242.toInt(), 0x55FFFFFF)
                a is DialAction.Group -> circle(0xF01565C0.toInt(), 0xFF90CAF9.toInt())
                a is DialAction.Back -> circle(0xE0455A64.toInt(), 0xFFFFFFFF.toInt())
                on -> circle(0xF02E7D32.toInt(), 0xFFA5D6A7.toInt())
                else -> circle(0xE0263238.toInt(), 0x66FFFFFF)
            }
            tv.setTextColor(if (off) 0xFFBDBDBD.toInt() else Color.WHITE)
            tv.contentDescription = when (a) {
                is DialAction.Toggle -> a.desc + if (on) ", 켜짐" else ", 꺼짐"
                is DialAction.Disabled -> a.desc + ", 지금은 쓸 수 없어요: " + a.reason
                is DialAction.Group -> a.desc + ", 묶음. 누르면 안쪽 항목이 나와요"
                else -> a.desc
            }
        }
    }

    /** 처음 한 번(또는 [도움말]에서) 링 사용 안내를 보인다. */
    fun showLegend() { legendView.visibility = View.VISIBLE; legendBox.visibility = View.VISIBLE; legendBox.scrollTo(0, 0); legendBox.bringToFront(); relayoutGeometry() }
    private fun hideLegend() { legendView.visibility = View.GONE; legendBox.visibility = View.GONE; legendPrefs.edit().putBoolean("legend_seen", true).apply() }

    /** 뒤로 가기: 열려 있으면 닫고 true(화면은 그대로), 닫혀 있으면 false. */
    fun handleBack(): Boolean {
        if (legendView.visibility == View.VISIBLE) { hideLegend(); return true }
        if (!open) return false
        if (group != null) { leaveGroup(); return true }
        close(); return true
    }

    fun toggle() { if (open) close() else openMenu() }

    private fun openMenu() {
        if (items.isEmpty()) return
        // 방금 닫은 것이면 그 묶음·위치로 다시 연다(실수로 닫았을 때 두 번 열면 직전 단계).
        val again = nav.open(SystemClock.uptimeMillis()) { id -> rootItems.any { it.id == id && it is DialAction.Group } }
        val g = again?.let { id -> rootItems.firstOrNull { it.id == id } as? DialAction.Group }
        group = g
        open = true
        showLevel(levelOf(g), offsetTo = nav.offsetOf(again))
        onOpenChanged?.invoke(true); onActivity?.invoke()
        fab.contentDescription = "기능 메뉴 접기"; fab.text = LABEL_OPEN; fab.alpha = 1f
        hintView.visibility = if (items.size > visible) View.VISIBLE else View.GONE
        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        animateProgress(1f)
        if (!legendPrefs.getBoolean("legend_seen", false)) showLegend()
    }

    fun close() {
        if (!open) return
        spin?.cancel()
        nav.close(SystemClock.uptimeMillis(), offset)
        open = false; dragging = false
        fab.contentDescription = "기능 메뉴 열기"; fab.text = LABEL_CLOSED; fab.alpha = 0.78f
        hintView.visibility = View.GONE; crumbView.visibility = View.GONE; legendView.visibility = View.GONE; legendBox.visibility = View.GONE
        if (group != null) { group = null; showLevel(levelOf(null), offsetTo = nav.offsetOf(null)) }
        animateProgress(0f)
        onOpenChanged?.invoke(false)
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
        onActivity?.invoke()
        val outcome = RingNav.outcome(a, keepAfterAction)
        when (outcome) {
            ClickOutcome.ENTER_GROUP -> { enter(a as DialAction.Group); return }
            ClickOutcome.BACK -> { leaveGroup(); return }
            ClickOutcome.EXPLAIN -> {
                // 못 쓰는 항목: 이유를 말해 준다(조용히 무시하지 않는다).
                val d = a as DialAction.Disabled
                Notice.show(context, RingWhy.explain(d.id, d.label(), d.reason, d.desc))
                return
            }
            ClickOutcome.RUN_CLOSE -> close()
            ClickOutcome.RUN_STAY -> {}
        }
        when (a) {
            is DialAction.Keys -> host?.onKeys(a.keys)
            is DialAction.Toggle -> a.onToggle()
            is DialAction.Run -> a.run()
            is DialAction.Open -> host?.onOpen(a.className)
            else -> {}
        }
        if (outcome == ClickOutcome.RUN_STAY) refresh() // 값이 바뀐 것을 같은 단계에서 바로 보여 준다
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
        val unspec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        crumbView.measure(unspec, unspec)
        val cw = crumbView.measuredWidth.toFloat()
        crumbView.translationX = (cx - cw / 2f).coerceIn(margin, (w - cw - margin).coerceAtLeast(margin))
        crumbView.translationY = (cy - fabPx / 2f - dp(10f) - crumbView.measuredHeight).coerceAtLeast(margin)
        crumbView.visibility = if (open && group != null) View.VISIBLE else View.GONE
        legendBox.measure(MeasureSpec.makeMeasureSpec((w - 2 * margin.toInt() - dp(32f).toInt()).coerceAtLeast(dp(160f).toInt()), MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec((h - 2 * margin.toInt()).coerceAtLeast(1), MeasureSpec.AT_MOST))
        legendBox.translationX = ((w - legendBox.measuredWidth) / 2f).coerceAtLeast(margin)
        legendBox.translationY = ((h - legendBox.measuredHeight) / 2f).coerceAtLeast(0f)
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
        if (!open || !downFar || items.size <= visible || legendView.visibility == View.VISIBLE) return false // 안내를 스크롤하는 중에는 링을 돌리지 않는다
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
                else {
                    // 링 밖(빈 곳)을 짧게 눌렀다 뗐을 때만 닫는다. 띠의 빈틈을 누르거나, 돌릴 수 없는 목록에서 끌었다 놓은 것은 닫지 않는다.
                    val onBand = DialModel.onRingBand(e.x, e.y, cx, cy, radius, itemPx.toFloat(), dp(7f), step, rightSide)
                    if (DialModel.tapOutsideCloses(hypot(e.x - downX, e.y - downY), slop, onBand)) close()
                }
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
        onActivity?.invoke()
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
                override fun onAnimationEnd(a: Animator) { offset = DialModel.wrapOffset(offset, items.size); nav.remember(offset); updatePositions() }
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
        private const val LEGEND = "링(둥근 [기능] 버튼) 사용법\n" +
            "• 파란 원(›) = 묶음. 누르면 안쪽 항목이 나와요. [위로]로 돌아와요.\n" +
            "• 초록 원 = 켜져 있음. 회색 원 = 지금은 못 써요(누르면 이유가 나와요).\n" +
            "• 항목이 더 있으면 링 위에서 원을 그리듯 끌어 돌려 보세요.\n" +
            "• 노트북 화면 보기·핸드폰 마우스에서 손동작: 한 번 탭 = 클릭, 빠르게 두 번 탭 = 더블클릭, 길게 누르기 = 오른쪽 클릭, 한 손가락 끌기 = 드래그, 두 손가락 위아래 = 스크롤.\n" +
            "• 켜고 끄는 항목·값 바꾸기 항목은 눌러도 링이 그대로 있어요. 복사·붙여넣기처럼 한 번 하는 동작은 누르면 닫히고, 20초 안에 [기능]을 다시 누르면 보던 단계로 돌아와요.\n" +
            "• 항목을 길게 누르면 즐겨찾기(그 단계 맨 앞). [기능] 버튼을 길게 누르면 동작 후에도 링을 열어 둬요.\n" +
            "• 링 밖을 누르거나 [접기]를 누르면 닫혀요.\n(눌러서 닫기)"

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
