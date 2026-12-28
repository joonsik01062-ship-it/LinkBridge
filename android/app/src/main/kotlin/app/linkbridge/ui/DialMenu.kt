package app.linkbridge.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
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
import kotlin.math.hypot
import kotlin.math.min

/**
 * 도넛 다이얼 메뉴: 화면 옆의 둥근 [기능] 버튼을 누르면 그 자리에서 반원 다이얼이 펼쳐진다. 한 번에 여섯 칸까지 보이고 손가락으로 돌려서 본다(화면 반대쪽은 가리지 않는다).
 * 1단계는 큰 기능이고, 누르면 그 안의 작은 기능으로 들어간다. [기능]이 있던 자리는 1단계에서 [✕ 닫기], 안에서는 [← 뒤로](한 단계씩)가 된다.
 * 화면을 끝내는 단추: 핸드폰 마우스는 왼쪽 위 [← 나가기], 화면 보기는 노트북 화면을 가리지 않게 다이얼의 [나가기].
 * 항목을 누르면 실행하고 링은 닫힌다(옵션 항목은 열려 있다). 링 밖을 눌러도 닫힌다.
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
    /** 링을 쓰는 동안(열기·항목 누르기) 불린다. 미래 터치의 '한동안 안 만져서 잠김' 타이머를 늦추는 데 쓴다. */
    var onActivity: (() -> Unit)? = null

    /** true 면 닫혀 있을 때의 기능 버튼과 링을 오른쪽 가장자리에 둔다(왼손용). 기본은 왼쪽. */
    var rightSide: Boolean = false
        set(v) { if (field != v) { field = v; relayoutGeometry(); requestApplyInsets() } }
    val isOpen: Boolean get() = open

    private var items: List<DialAction> = emptyList()
    /** 처음(1단계) 목록과, 지금 들어와 있는 묶음들(큰 것부터). */
    private var rootItems: List<DialAction> = emptyList()
    private var rootSource: () -> List<DialAction> = { emptyList() }
    private var trail: List<DialAction.Group> = emptyList()
    private val group: DialAction.Group? get() = trail.lastOrNull()
    /** 열기·들어가기·뒤로·닫기 상태(순수 모델, 시험 대상). */
    private val nav = RingNav()
    private val legendPrefs by lazy { context.getSharedPreferences("dial_ui", Context.MODE_PRIVATE) }
    /** 즐겨찾기 아이디(묶음 안 항목을 길게 누르면 켜고 끈다). 그 묶음의 맨 위에 놓인다. */
    private var favs: Set<String> = emptySet()
    /** 일회성 동작(복사·붙여넣기 등) 뒤에도 링을 닫지 않기(기능 버튼을 길게 눌러 켜고 끈다). */
    private var keepAfterAction = false
    private val itemViews = ArrayList<TextView>()
    private val d = resources.displayMetrics.density
    private fun dp(v: Float) = v * d
    private val fabPx = dp(60f).toInt()
    private val margin = dp(8f)
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop.toFloat()
    private var geo = DialModel.ringLayout(0, 0, d)
    /** 화면 왼쪽 위 [← 나가기](와 오른쪽 위 단추)를 링이 덮지 않게 비워 두는 높이. */
    private val topBar = dp(60f)
    private val backing = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xD9101820.toInt() }
    /** 화면 가장자리의 노치·시스템 바(px): 왼·위·오른·아래. */
    private val safe = IntArray(4)

    private val fab = TextView(ctx).apply {
        text = "기능"; setTextColor(Color.WHITE); textSize = 13f; typeface = android.graphics.Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER; alpha = 0.78f; isClickable = true; isFocusable = true
        contentDescription = "기능 메뉴 열기"
        background = circle(0xE61565C0.toInt(), 0x66FFFFFF)
        elevation = dp(4f)
        setOnClickListener { openMenu() }
        setOnLongClickListener { toggleKeepAfter(); true }
    }
    /** 링 가운데: 1단계는 닫기, 묶음 안은 뒤로. 모양과 자리는 늘 같다. */
    private val centerView = TextView(ctx).apply {
        setTextColor(Color.BLACK); textSize = 16f; typeface = android.graphics.Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER; isClickable = true; isFocusable = true; visibility = View.GONE
        background = circle(0xFFFFFFFF.toInt(), 0xFF263238.toInt())
        elevation = dp(4f)
        setOnClickListener { if (group != null) leaveGroup() else close() }
    }
    /** 링 바깥 옆: 지금 어느 묶음인지와, 돌릴 수 있으면 [↕ 돌리기]. */
    private val crumbView = TextView(ctx).apply {
        setTextColor(Color.WHITE); textSize = 13f; typeface = android.graphics.Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; visibility = View.GONE
        maxLines = 1; setPadding(dp(10f).toInt(), dp(4f).toInt(), dp(10f).toInt(), dp(4f).toInt())
        background = GradientDrawable().apply { cornerRadius = dp(14f); setColor(0xD9101820.toInt()) }
        setOnClickListener { spinTo(DialModel.snap(offset, 0f, items.size) + 1f) } // 끌기가 어려우면 눌러서 한 칸씩 돌린다
    }
    /** 처음 쓸 때 보이는 설명. 아무 데나 누르면 닫힌다. */
    private val legendView = TextView(ctx).apply {
        text = LEGEND; setTextColor(Color.WHITE); textSize = 15f
        setPadding(dp(4f).toInt(), dp(8f).toInt(), dp(4f).toInt(), dp(4f).toInt())
        isClickable = true
        setOnClickListener { hideLegend() }
        contentDescription = "링 사용 안내. 누르면 닫혀요."
    }
    /** 가로 화면·큰 글꼴에서 안내가 화면보다 길면 스크롤한다. */
    private val legendBox = android.widget.ScrollView(ctx).apply {
        visibility = View.GONE; elevation = dp(6f); isClickable = true
        setPadding(dp(12f).toInt(), dp(12f).toInt(), dp(12f).toInt(), dp(12f).toInt())
        background = GradientDrawable().apply { cornerRadius = dp(16f); setColor(0xF2102030.toInt()); setStroke(dp(1f).toInt(), 0x88FFFFFF.toInt()) }
    }

    private var open = false
    private var progress = 0f
    private var anim: ValueAnimator? = null
    private var downX = 0f; private var downY = 0f
    /** 다이얼을 돌린 위치([DialModel.angle])와, 묶음마다 보던 위치. */
    private var offset = 0f
    private val offsets = HashMap<List<String>, Float>()
    private var closedAt = 0L
    private var spin: ValueAnimator? = null
    private var dragging = false
    private var downOnRing = false
    private var lastAngle = 0f; private var speed = 0f; private var lastMoveAt = 0L
    private val textPaint = Paint().apply { textSize = 100f; typeface = android.graphics.Typeface.DEFAULT_BOLD }

    init {
        setWillNotDraw(false)
        clipChildren = false
        addView(fab, LayoutParams(fabPx, fabPx))
        addView(crumbView, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(centerView, LayoutParams(fabPx, fabPx))
        val box = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(ExitViews.button(ctx, ExitLabels.CLOSE) { hideLegend() }, android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(legendView)
        }
        legendBox.addView(box)
        addView(legendBox, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    override fun onApplyWindowInsets(insets: android.view.WindowInsets): android.view.WindowInsets {
        // 노치·뒤로 가기 제스처 영역을 피한다(옆은 너무 크면 32dp 까지만).
        @Suppress("DEPRECATION") val g = insets.systemGestureInsets
        @Suppress("DEPRECATION") val statusBar = insets.systemWindowInsetTop
        val cut = insets.displayCutout
        val next = intArrayOf(
            min(maxOf(g.left, cut?.safeInsetLeft ?: 0), dp(32f).toInt()),
            maxOf(statusBar, cut?.safeInsetTop ?: 0),
            min(maxOf(g.right, cut?.safeInsetRight ?: 0), dp(32f).toInt()),
            cut?.safeInsetBottom ?: 0,
        )
        if (!next.contentEquals(safe)) { next.copyInto(safe); relayoutGeometry() }
        return super.onApplyWindowInsets(insets)
    }

    private fun circle(fill: Int, stroke: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(fill); setStroke(dp(1.5f).toInt(), stroke) }

    /** 처음(1단계) 항목 목록을 바꾼다(거르기는 부르는 쪽이 [DialModel.resolve] 로 미리 한다). 보던 묶음은 있으면 그대로 둔다.
     * 열 때마다 [source] 를 다시 부른다(노트북이 폰을 조종하는 동안에만 [끝내기]가 생긴다). */
    fun setItems(source: () -> List<DialAction>) {
        rootSource = source
        favs = legendPrefs.getStringSet("favs", emptySet())?.toSet() ?: emptySet()
        keepAfterAction = legendPrefs.getBoolean("keep_after_action", false)
        rootItems = source()
        trail = DialModel.walk(rootItems, trail.map { it.id })
        nav.jump(trail.map { it.id })
        showLevel(levelOf(group))
    }

    /** 한 단계에 보일 항목: 1단계는 늘 같은 자리, 묶음 안은 즐겨찾기가 맨 앞. */
    private fun levelOf(g: DialAction.Group?): List<DialAction> =
        if (g == null) rootItems else DialModel.orderFavorites(g.children(), favs)

    private fun toggleKeepAfter() {
        keepAfterAction = !keepAfterAction
        legendPrefs.edit().putBoolean("keep_after_action", keepAfterAction).apply()
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        Notice.show(context, if (keepAfterAction) "동작 후에도 링을 열어 둬요 (기능 버튼 길게 눌러 끄기)" else "동작 후 링이 닫혀요 (기능 버튼 길게 눌러 열어 두기)")
    }

    private fun toggleFavorite(a: DialAction) {
        if (group == null) return // 1단계의 자리는 바꾸지 않는다
        favs = DialModel.toggleFav(favs, a.id)
        legendPrefs.edit().putStringSet("favs", favs).apply()
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        Notice.show(context, a.label().replace("\n", " ") + if (a.id in favs) " — 즐겨찾기: 이 묶음 맨 위에 둬요 (길게 누르면 해제)" else " — 즐겨찾기 해제")
        showLevel(levelOf(group))
    }

    private fun showLevel(list: List<DialAction>) {
        spin?.cancel(); dragging = false
        offset = if (DialModel.rotates(list.size)) DialModel.wrap(offsets[trail.map { it.id }] ?: DialModel.home(list.size), list.size) else DialModel.home(list.size)
        itemViews.forEach { removeView(it) }
        itemViews.clear()
        items = list
        for ((index, a) in list.withIndex()) {
            val tv = TextView(context).apply {
                setTextColor(Color.WHITE); typeface = android.graphics.Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER; setPadding(dp(2f).toInt(), 0, dp(2f).toInt(), 0); maxLines = 3; includeFontPadding = false
                isClickable = true; isFocusable = true; visibility = View.GONE
                elevation = dp(3f)
                // 만들 때의 항목을 붙잡지 않는다: refresh 가 items 를 새 것(회색→눌리는 것)으로 바꾸므로 누른 순간의 것을 읽는다.
                setOnClickListener { RingNav.current(items, index)?.let(::click) }
                setOnLongClickListener { RingNav.current(items, index)?.let(::toggleFavorite); true }
            }
            itemViews.add(tv)
            addView(tv, LayoutParams(geo.item.toInt(), geo.item.toInt()))
        }
        val g = group
        val turn = DialModel.hasHidden(list.size)
        crumbView.text = (trail.map { DialModel.spokenName(it.label()) }.joinToString(" › ") + if (turn) "  ↕ 돌리기" else "").trim()
        crumbView.isClickable = turn
        crumbView.contentDescription = "다음 항목 보기"
        crumbView.importantForAccessibility = if (turn) View.IMPORTANT_FOR_ACCESSIBILITY_YES else View.IMPORTANT_FOR_ACCESSIBILITY_NO
        centerView.text = if (g == null) "✕\n닫기" else "←\n뒤로"
        centerView.contentDescription = if (g == null) "링 닫기" else "뒤로: 한 단계 위로"
        legendBox.bringToFront()
        refresh()
        relayoutGeometry()
    }

    /** 묶음 안으로 들어간다. */
    private fun enter(g: DialAction.Group) {
        nav.enter(g.id)
        trail = trail + g
        showLevel(levelOf(g))
    }

    /** 링을 펼치고 [id] 묶음까지 바로 들어간다(도구 탭의 미래 줄에서 왔을 때). */
    fun openGroup(id: String) {
        if (!open) openMenu()
        trail = DialModel.walk(rootItems, DialModel.pathTo(rootItems, id))
        nav.jump(trail.map { it.id })
        showLevel(levelOf(group))
    }

    private fun leaveGroup() {
        nav.back()
        rootItems = rootSource()
        trail = trail.dropLast(1)
        showLevel(levelOf(group))
    }

    /** 항목 글자·켜짐 표시를 다시 그린다. 묶음 안이면 그 묶음의 항목이 바뀌었는지(예: 미래 터치를 켜면 세부 항목이 생김)도 다시 읽는다. */
    fun refresh() {
        val g = group
        if (itemViews.isNotEmpty()) {
            if (g == null) rootItems = rootSource()
            val fresh = levelOf(g)
            if (fresh.map { it.id } != items.map { it.id }) { showLevel(fresh); return }
            items = fresh
        }
        for (i in items.indices) {
            val a = items[i]; val tv = itemViews[i]
            val on = (a as? DialAction.Toggle)?.checked?.invoke() == true
            val off = a is DialAction.Disabled
            tv.text = DialModel.tileText(a, on)
            tv.background = when {
                off -> circle(0xB0424242.toInt(), 0x55FFFFFF)
                on -> circle(0xF02E7D32.toInt(), 0xFFFFFFFF.toInt())
                else -> circle(DialModel.kindColor(trail.firstOrNull()?.id ?: a.id), 0x99FFFFFF.toInt())
            }
            tv.setTextColor(if (off) 0xFFBDBDBD.toInt() else Color.WHITE)
            tv.contentDescription = DialModel.spoken(a, on)
            fitText(tv)
        }
    }

    /** 줄을 나누지 않고 동그라미에 들어가는 만큼 크게. 11dp 보다 작아지지 않는다(이름은 줄당 5자, 시험이 지킨다). */
    private fun fitText(tv: TextView) {
        val max = (17f * resources.configuration.fontScale).coerceIn(17f, 20f)
        val ems = tv.text.split("\n").map { textPaint.measureText(it) / 100f }
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, DialModel.fitText(ems, geo.item / d, 11f, max))
    }

    /** 처음 한 번 링 사용 안내를 보인다. */
    private fun showLegend() { legendBox.visibility = View.VISIBLE; legendBox.scrollTo(0, 0); legendBox.bringToFront(); relayoutGeometry() }
    private fun hideLegend() { legendBox.visibility = View.GONE; legendPrefs.edit().putBoolean("legend_seen", true).apply() }

    /** 뒤로 가기: 링 가운데 버튼과 같다. 무언가 닫았으면 true(화면은 그대로), 닫혀 있으면 false. */
    fun handleBack(): Boolean {
        if (legendBox.visibility == View.VISIBLE) { hideLegend(); return true }
        if (!open) return false
        if (group != null) { leaveGroup(); return true }
        close(); return true
    }

    private fun openMenu() {
        rootItems = rootSource()
        if (rootItems.isEmpty()) return
        // 방금 닫은 것이면 그 묶음으로 다시 연다(실수로 닫았을 때 두 번 열면 직전 단계).
        val again = nav.open(SystemClock.uptimeMillis()) { p -> DialModel.walk(rootItems, p).size == p.size }
        if (SystemClock.uptimeMillis() - closedAt > RingNav.RESTORE_MS) offsets.clear() // 한참 뒤에 열면 처음 자리부터
        trail = DialModel.walk(rootItems, again)
        open = true
        fab.visibility = View.GONE
        showLevel(levelOf(group))
        onOpenChanged?.invoke(true); onActivity?.invoke()
        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        animateProgress(1f)
        if (!legendPrefs.getBoolean("legend_seen", false)) showLegend()
    }

    fun close() {
        if (!open) return
        nav.close(SystemClock.uptimeMillis())
        closedAt = SystemClock.uptimeMillis()
        open = false
        fab.visibility = View.VISIBLE
        legendBox.visibility = View.GONE
        if (trail.isNotEmpty()) { trail = emptyList(); showLevel(levelOf(null)) }
        anim?.cancel(); progress = 0f
        updatePositions(); invalidate()
        onOpenChanged?.invoke(false)
    }

    private fun animateProgress(to: Float) {
        anim?.cancel()
        anim = ValueAnimator.ofFloat(progress, to).apply {
            duration = 160; interpolator = DecelerateInterpolator()
            addUpdateListener { progress = it.animatedValue as Float; updatePositions(); invalidate() }
            start()
        }
    }

    private fun click(a: DialAction) {
        if (!open) return
        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        onActivity?.invoke()
        val outcome = RingNav.outcome(a, keepAfterAction)
        when (outcome) {
            ClickOutcome.ENTER_GROUP -> {
                val g = a as DialAction.Group
                // 안에 항목이 하나뿐이면 묶음을 거치지 않고 바로 실행한다.
                val only = g.children().singleOrNull()
                if (only != null) click(only) else enter(g)
                return
            }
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
    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); relayoutGeometry(); post { relayoutGeometry(); for (v in itemViews + centerView) v.requestLayout() } }

    private fun relayoutGeometry() {
        val w = width; val h = height
        if (w <= 0 || h <= 0) return
        geo = DialModel.ringLayout(w, h, d, rightSide, safe[0].toFloat(), maxOf(safe[1].toFloat(), topBar), safe[2].toFloat(), safe[3].toFloat())
        val fx = if (rightSide) w - safe[2] - margin - fabPx / 2f else safe[0] + margin + fabPx / 2f
        fab.translationX = fx - fabPx / 2f; fab.translationY = h / 2f - fabPx / 2f
        fun size(v: View, s: Int) { val lp = v.layoutParams; if (lp.width != s || lp.height != s) { lp.width = s; lp.height = s; v.layoutParams = lp } }
        for (v in itemViews) { size(v, geo.item.toInt()); fitText(v) }
        size(centerView, geo.center.toInt())
        centerView.translationX = geo.cx - geo.center / 2f; centerView.translationY = geo.cy - geo.center / 2f
        val unspec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        crumbView.measure(unspec, unspec)
        // 링 바깥 옆. 자리가 모자라면 화면 안으로 당긴다.
        val cw = crumbView.measuredWidth
        crumbView.translationX = if (rightSide) maxOf(margin, geo.cx - geo.outer - margin * 2 - cw) else minOf(w - margin - cw, geo.cx + geo.outer + margin * 2)
        crumbView.translationY = geo.cy - crumbView.measuredHeight / 2f
        legendBox.measure(MeasureSpec.makeMeasureSpec((w - 2 * margin.toInt() - dp(16f).toInt()).coerceAtLeast(1), MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec((h - 2 * margin.toInt()).coerceAtLeast(1), MeasureSpec.AT_MOST))
        legendBox.translationX = ((w - legendBox.measuredWidth) / 2f).coerceAtLeast(margin)
        legendBox.translationY = ((h - legendBox.measuredHeight) / 2f).coerceAtLeast(0f)
        updatePositions()
        invalidate()
    }

    private fun updatePositions() {
        val shown = open && progress > 0f
        centerView.visibility = if (shown) View.VISIBLE else View.GONE
        crumbView.visibility = if (shown && crumbView.text.isNotEmpty()) View.VISIBLE else View.GONE
        for (i in items.indices) {
            val v = itemViews[i]
            if (!shown) { v.visibility = View.GONE; continue }
            val alpha = DialModel.alphaAt(DialModel.angle(i, items.size, offset), items.size)
            if (alpha <= 0.02f) { v.visibility = View.GONE; continue }
            val (x, y) = geo.slot(i, items.size, offset)
            v.translationX = geo.cx + (x - geo.cx) * progress - geo.item / 2f
            v.translationY = geo.cy + (y - geo.cy) * progress - geo.item / 2f
            v.alpha = alpha * progress
            v.visibility = View.VISIBLE
        }
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        if (!open) return
        // 화면 전체를 어둡게 하지 않는다: 링 뒤의 반원만 깔아 나머지 화면은 그대로 보인다.
        c.drawCircle(geo.cx, geo.cy, (geo.outer + dp(8f)) * progress, backing)
    }

    // ───────── 터치: 링 위에서 끌면 돌고, 링 밖을 누르면 닫는다 ─────────
    private fun fromCenter(e: MotionEvent) = hypot(e.x - geo.cx, e.y - geo.cy)

    private fun touchDown(e: MotionEvent) {
        downX = e.x; downY = e.y
        downOnRing = fromCenter(e) in geo.center / 2f..geo.outer + dp(16f)
        dragging = false
        if (spin?.isRunning == true) { spin?.cancel(); offsets[trail.map { it.id }] = offset } // 도는 중에 누르면 그 자리에서 멈춘다
    }

    private fun beginDrag(e: MotionEvent): Boolean {
        if (dragging) return true
        if (!downOnRing || !DialModel.rotates(items.size) || legendBox.visibility == View.VISIBLE) return false
        if (hypot(e.x - downX, e.y - downY) <= slop) return false
        dragging = true
        lastAngle = geo.fingerAngle(e.x, e.y); speed = 0f; lastMoveAt = SystemClock.uptimeMillis()
        return true
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        if (!open) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> touchDown(e)
            MotionEvent.ACTION_MOVE -> return beginDrag(e)
        }
        return false
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!open) return false // 닫혀 있으면 아래 화면에 넘긴다.
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> touchDown(e)
            MotionEvent.ACTION_MOVE -> if (beginDrag(e)) rotate(e)
            MotionEvent.ACTION_UP -> {
                val inRing = fromCenter(e) <= geo.outer + dp(8f)
                if (dragging) endDrag()
                else if (DialModel.tapOutsideCloses(hypot(e.x - downX, e.y - downY), slop, inRing)) close()
                else settle()
            }
            MotionEvent.ACTION_CANCEL -> if (dragging) endDrag()
        }
        return true
    }

    private fun rotate(e: MotionEvent) {
        if (fromCenter(e) < geo.center / 2f) { lastAngle = geo.fingerAngle(e.x, e.y); return } // 가운데 가까이는 각도가 튄다
        val a = geo.fingerAngle(e.x, e.y)
        val n = items.size
        val before = offset
        offset = DialModel.dragged(offset, a - lastAngle, n)
        lastAngle = a
        var moved = offset - before
        if (moved > n / 2f) moved -= n else if (moved < -n / 2f) moved += n
        val now = SystemClock.uptimeMillis()
        speed = 0.6f * speed + 0.4f * (moved / ((now - lastMoveAt).coerceAtLeast(1) / 1000f))
        lastMoveAt = now
        if (kotlin.math.floor(before) != kotlin.math.floor(offset)) { performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); onActivity?.invoke() }
        updatePositions()
    }

    private fun endDrag() {
        dragging = false
        val still = SystemClock.uptimeMillis() - lastMoveAt > 80 // 멈췄다가 놓으면 더 돌지 않는다
        spinTo(DialModel.snap(offset, if (still) 0f else speed, items.size))
    }

    /** 칸 사이에 어중간하게 멈춰 있으면 가까운 칸에 맞춘다. */
    private fun settle() { val to = DialModel.snap(offset, 0f, items.size); if (DialModel.rotates(items.size) && kotlin.math.abs(offset - to) > 0.01f) spinTo(to) }

    private fun spinTo(target: Float) {
        if (!DialModel.rotates(items.size)) return
        spin?.cancel()
        offsets[trail.map { it.id }] = target
        spin = ValueAnimator.ofFloat(offset, target).apply {
            duration = 260; interpolator = DecelerateInterpolator()
            addUpdateListener { offset = it.animatedValue as Float; updatePositions() }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        anim?.cancel(); spin?.cancel()
        super.onDetachedFromWindow()
    }

    companion object {
        private const val LEGEND = "링 쓰는 법\n\n" +
            "• 옆의 둥근 [기능]을 누르면 큰 기능이 펼쳐지고, 누르면 그 안의 작은 기능이 나와요.\n" +
            "• 링에 손가락을 대고 위아래로 돌려요. [↕ 돌리기]가 보이면 더 있다는 뜻이고, 누르면 한 칸씩 돌아요.\n" +
            "• [기능]이 있던 자리의 [✕ 닫기] = 링 닫기. 안쪽에서는 [← 뒤로]. 링 밖을 눌러도 닫혀요.\n" +
            "• 끝내기: 노트북 화면 보기는 여기 [나가기], 핸드폰 마우스는 왼쪽 위 [← 나가기].\n" +
            "• › 표시 = 누르면 안에 더 있어요.\n" +
            "• 색: 파랑 = 화면·창, 갈색 = 글자·복사, 남색 = 마우스, 보라 = 미래, 청록 = 소리.\n" +
            "• 초록과 ✓ = 켜져 있음. 흐린 회색 = 지금은 못 써요(누르면 이유).\n" +
            "• 손짓·기울기·공중 마우스는 [미래] 안에 있어요. 말로 조작은 핸드폰 마우스에서는 [미래] 안과 오른쪽 위 🎤, 노트북 화면 보기에서는 링 첫 화면에 있어요. 왼손잡이는 핸드폰 마우스 화면의 [마우스] → [왼손 모드].\n\n" +
            "손동작: 한 번 톡 = 클릭, 두 번 톡 = 더블클릭, 길게 누르기 = 오른쪽 클릭, 한 손가락 끌기 = 옮기기, 두 손가락 위아래 = 스크롤."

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
