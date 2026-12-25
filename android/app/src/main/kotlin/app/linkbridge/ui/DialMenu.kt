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
 * 도넛 다이얼 메뉴: 화면 옆의 둥근 [기능] 버튼을 누르면 화면 가운데에 12칸 링이 펼쳐진다(0번 칸이 12시, 시계 방향. 돌리지 않는다).
 * 링 가운데는 어느 단계에서나 같은 자리·같은 모양이다: 1단계는 [✕ 닫기], 묶음 안은 [← 뒤로]. 화면을 끝내는 [← 나가기]는 링 밖 아래의 고정 단추다.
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

    /** true 면 닫혀 있을 때의 기능 버튼을 오른쪽 가운데에 둔다(왼손용). 기본은 왼쪽. */
    var rightSide: Boolean = false
        set(v) { if (field != v) { field = v; relayoutGeometry(); requestApplyInsets() } }
    val isOpen: Boolean get() = open

    private var items: List<DialAction> = emptyList()
    /** 처음(1단계) 목록과, 묶음 안에 들어와 있을 때 그 묶음(2단계). 링은 2단계까지만 있다. */
    private var rootItems: List<DialAction> = emptyList()
    private var group: DialAction.Group? = null
    private var exitAction: DialAction.Run? = null
    /** 열기·들어가기·뒤로·닫기 상태(순수 모델, 시험 대상). */
    private val nav = RingNav()
    private val legendPrefs by lazy { context.getSharedPreferences("dial_ui", Context.MODE_PRIVATE) }
    /** 즐겨찾기 아이디(묶음 안 항목을 길게 누르면 켜고 끈다). 그 묶음의 맨 앞(12시)에 놓인다. */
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
    private val exitView = ExitViews.button(ctx) { exitAction?.let { close(); it.run() } }.apply { visibility = View.GONE }
    /** 묶음 안에 있을 때 지금 어느 묶음인지(가운데 버튼 위). */
    private val crumbView = TextView(ctx).apply {
        setTextColor(Color.WHITE); textSize = 13f; typeface = android.graphics.Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; visibility = View.GONE
        maxLines = 1
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    /** 처음 쓸 때(와 [링 안내]) 보이는 설명. 아무 데나 누르면 닫힌다. */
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

    init {
        setWillNotDraw(false)
        clipChildren = false
        addView(fab, LayoutParams(fabPx, fabPx))
        addView(crumbView, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(centerView, LayoutParams(fabPx, fabPx))
        addView(exitView, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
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

    /** 처음(1단계) 항목 목록과 링 밖의 [나가기]를 바꾼다(거르기는 부르는 쪽이 [DialModel.resolve] 로 미리 한다). 보던 묶음은 있으면 그대로 둔다. */
    fun setItems(list: List<DialAction>, exit: DialAction.Run) {
        favs = legendPrefs.getStringSet("favs", emptySet())?.toSet() ?: emptySet()
        keepAfterAction = legendPrefs.getBoolean("keep_after_action", false)
        rootItems = list
        exitAction = exit
        exitView.contentDescription = exit.desc
        val gid = group?.id
        group = gid?.let { id -> list.firstOrNull { it.id == id } as? DialAction.Group }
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
        if (group == null) return // 1단계 12칸의 자리는 바꾸지 않는다
        favs = DialModel.toggleFav(favs, a.id)
        legendPrefs.edit().putStringSet("favs", favs).apply()
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        Notice.show(context, a.label().replace("\n", " ") + if (a.id in favs) " — 즐겨찾기: 이 묶음 맨 위에 둬요 (길게 누르면 해제)" else " — 즐겨찾기 해제")
        showLevel(levelOf(group))
    }

    private fun showLevel(list: List<DialAction>) {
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
            addView(tv, LayoutParams(geo.item.toInt(), geo.item.toInt()))
        }
        val g = group
        crumbView.text = g?.label()?.replace("\n", " ") ?: ""
        centerView.text = if (g == null) "✕\n닫기" else "←\n뒤로"
        centerView.contentDescription = if (g == null) "링 닫기" else "뒤로: 처음 12칸으로"
        legendBox.bringToFront()
        refresh()
        relayoutGeometry()
    }

    /** 묶음 안으로 들어간다. */
    private fun enter(g: DialAction.Group) {
        nav.enter(g.id)
        group = g
        showLevel(levelOf(g))
    }

    /** 링을 펼치고 [id] 묶음까지 바로 들어간다(도구 탭의 미래 줄에서 왔을 때). */
    fun openGroup(id: String) {
        if (!open) openMenu()
        (rootItems.firstOrNull { it.id == id } as? DialAction.Group)?.let { enter(it) }
    }

    private fun leaveGroup() {
        nav.back()
        group = null
        showLevel(levelOf(null))
    }

    /** 항목 글자·켜짐 표시를 다시 그린다. 묶음 안이면 그 묶음의 항목이 바뀌었는지(예: 미래 터치를 켜면 세부 항목이 생김)도 다시 읽는다. */
    fun refresh() {
        val g = group
        if (g != null && itemViews.isNotEmpty()) {
            val fresh = levelOf(g)
            if (fresh.map { it.id } != items.map { it.id }) { showLevel(fresh); return }
            items = fresh
        }
        for (i in items.indices) {
            val a = items[i]; val tv = itemViews[i]
            val on = (a as? DialAction.Toggle)?.checked?.invoke() == true
            val off = a is DialAction.Disabled
            tv.text = when (a) {
                is DialAction.Group -> a.label() + " ›"
                is DialAction.Disabled -> a.label().replace("\n", " ") + "\n" + a.reason
                else -> a.label()
            }
            tv.background = when {
                off -> circle(0xB0424242.toInt(), 0x55FFFFFF)
                on -> circle(0xF02E7D32.toInt(), 0xFFFFFFFF.toInt())
                else -> circle(DialModel.kindColor(group?.id ?: a.id), 0x99FFFFFF.toInt())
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

    /** 처음 한 번(또는 [링 안내]에서) 링 사용 안내를 보인다. */
    fun showLegend() { legendBox.visibility = View.VISIBLE; legendBox.scrollTo(0, 0); legendBox.bringToFront(); relayoutGeometry() }
    private fun hideLegend() { legendBox.visibility = View.GONE; legendPrefs.edit().putBoolean("legend_seen", true).apply() }

    /** 뒤로 가기: 링 가운데 버튼과 같다. 무언가 닫았으면 true(화면은 그대로), 닫혀 있으면 false. */
    fun handleBack(): Boolean {
        if (legendBox.visibility == View.VISIBLE) { hideLegend(); return true }
        if (!open) return false
        if (group != null) { leaveGroup(); return true }
        close(); return true
    }

    private fun openMenu() {
        if (rootItems.isEmpty()) return
        // 방금 닫은 것이면 그 묶음으로 다시 연다(실수로 닫았을 때 두 번 열면 직전 단계).
        val again = nav.open(SystemClock.uptimeMillis()) { id -> rootItems.any { it.id == id && it is DialAction.Group } }
        group = again?.let { id -> rootItems.firstOrNull { it.id == id } as? DialAction.Group }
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
        open = false
        fab.visibility = View.VISIBLE
        legendBox.visibility = View.GONE
        if (group != null) { group = null; showLevel(levelOf(null)) }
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
        geo = DialModel.ringLayout(w, h, d, safe[0].toFloat(), safe[1].toFloat(), safe[2].toFloat(), safe[3].toFloat())
        val fx = if (rightSide) w - safe[2] - margin - fabPx / 2f else safe[0] + margin + fabPx / 2f
        fab.translationX = fx - fabPx / 2f; fab.translationY = h / 2f - fabPx / 2f
        fun size(v: View, s: Int) { val lp = v.layoutParams; if (lp.width != s || lp.height != s) { lp.width = s; lp.height = s; v.layoutParams = lp } }
        for (v in itemViews) size(v, geo.item.toInt())
        size(centerView, geo.center.toInt())
        centerView.translationX = geo.cx - geo.center / 2f; centerView.translationY = geo.cy - geo.center / 2f
        exitView.minimumWidth = geo.exitW.toInt(); exitView.minWidth = geo.exitW.toInt(); exitView.minHeight = geo.exitH.toInt()
        val unspec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        exitView.measure(unspec, unspec)
        exitView.translationX = geo.cx - exitView.measuredWidth / 2f; exitView.translationY = geo.exitTop
        crumbView.measure(unspec, unspec)
        crumbView.translationX = geo.cx - crumbView.measuredWidth / 2f
        crumbView.translationY = geo.cy - geo.center / 2f - crumbView.measuredHeight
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
        exitView.visibility = if (shown) View.VISIBLE else View.GONE
        crumbView.visibility = if (shown && group != null) View.VISIBLE else View.GONE
        for (i in items.indices) {
            val v = itemViews[i]
            if (!shown) { v.visibility = View.GONE; continue }
            val (x, y) = geo.slot(i, items.size)
            v.translationX = geo.cx + (x - geo.cx) * progress - geo.item / 2f
            v.translationY = geo.cy + (y - geo.cy) * progress - geo.item / 2f
            v.alpha = progress
            v.visibility = View.VISIBLE
        }
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        if (!open) return
        c.drawColor(Color.argb((0x99 * progress).toInt(), 0, 0, 0))
    }

    // ───────── 터치: 링 밖을 누르면 닫는다 ─────────
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!open) return false // 닫혀 있으면 아래 화면에 넘긴다.
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y }
            MotionEvent.ACTION_UP -> {
                val inRing = hypot(e.x - geo.cx, e.y - geo.cy) <= geo.outer + dp(8f)
                if (DialModel.tapOutsideCloses(hypot(e.x - downX, e.y - downY), slop, inRing)) close()
            }
        }
        return true
    }

    override fun onDetachedFromWindow() {
        anim?.cancel()
        super.onDetachedFromWindow()
    }

    companion object {
        private const val LEGEND = "링 쓰는 법\n\n" +
            "• 둥근 [기능]을 누르면 링이 열려요.\n" +
            "• 가운데 [✕ 닫기] = 링 닫기. 묶음 안에서는 [← 뒤로].\n" +
            "• 링 아래 [← 나가기] = 이 화면 끝내기.\n" +
            "• › 표시 = 누르면 안에 더 있어요.\n" +
            "• 색: 파랑 = 화면·웹, 보라 = 손짓·기울기·말, 청록 = 소리, 갈색 = 글·복사, 남색 = 마우스, 회색 = 폰·도움말.\n" +
            "• 초록 = 켜져 있음. 흐린 회색 = 지금은 못 써요(누르면 이유).\n\n" +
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
