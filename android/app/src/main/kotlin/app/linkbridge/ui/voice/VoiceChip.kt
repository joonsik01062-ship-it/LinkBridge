package app.linkbridge.ui.voice

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.linkbridge.R
import app.linkbridge.ScreenViewerActivity
import app.linkbridge.TouchpadActivity
import app.linkbridge.VoiceActivity

/**
 * 말로 조작이 **켜져 있는 동안만** 다른 화면 위에 뜨는 작은 표시. 옆 가운데에 두어 노트북 화면의 구석을 가리지 않고, 끌어서 옮길 수 있다.
 * 들은 말과 하는 일은 아래에 잠깐만 보였다가 사라지고, 누르면 고르기·끄기가 있는 카드가 열린다.
 */
internal object VoiceChip {
    private const val TAG_CHIP = "voice_chip"
    private const val TAG_TOAST = "voice_toast"
    private const val TAG_CARD = "voice_card"
    private const val SHOW_MS = 4_000L
    private const val BLUE = 0xFF00E5FF.toInt()
    private val main = Handler(Looper.getMainLooper())
    private var seenNews = -1
    private var seenChoices: List<String> = emptyList()

    private fun dp(c: Context, v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.resources.displayMetrics).toInt()
    private fun box(c: Context, fill: Int, line: Int = BLUE) = GradientDrawable().apply { setColor(fill); cornerRadius = dp(c, 16f).toFloat(); setStroke(dp(c, 1.5f), line) }

    fun sync(a: Activity, root: ViewGroup) {
        val ui = VoiceControl.ui
        if (!VoiceControl.on || a is VoiceActivity) {
            for (t in listOf(TAG_CHIP, TAG_CARD)) root.findViewWithTag<View>(t)?.let { root.removeView(it) }
            // 끈 까닭은 한 번 보이고 사라진다.
            if (a !is VoiceActivity && ui.news != seenNews && seenNews >= 0) toast(a, root, ui.note)
            seenNews = ui.news; seenChoices = emptyList()
            return
        }
        val chip = root.findViewWithTag<TextView>(TAG_CHIP) ?: chip(a, root)
        val text = when { ui.problem == VoiceControl.NOT_LINKED -> "🎤\n연결 안 됨"; ui.problem != null -> "🎤\n못 써요"; ui.resting != null -> "🎤\n쉬는 중"; else -> "🎤\n듣는 중" }
        if (chip.text.toString() != text) { chip.text = text; chip.contentDescription = "말로 조작이 켜져 있어요. " + (ui.problem?.title ?: ui.resting ?: "듣는 중") + ". 누르면 끄기와 고르기가 나와요" }

        root.findViewWithTag<View>(TAG_CARD)?.let { fill(a, root, it as LinearLayout) }
        if (ui.choices.isNotEmpty() && ui.choices != seenChoices) openCard(a, root) // 물어볼 때만 스스로 연다
        else if (ui.choices.isEmpty() && seenChoices.isNotEmpty()) closeCard(root) // 골랐거나 다른 것을 시켰다
        seenChoices = ui.choices
        if (ui.partial.isNotEmpty()) toast(a, root, "“${ui.partial}”")
        else if (ui.news != seenNews) toast(a, root, said(ui))
        seenNews = ui.news
    }

    /** 들은 말, 대답, 일마다의 결과, 알림 줄을 빠짐없이(같은 말은 한 번만). */
    private fun said(ui: VoiceUi): String {
        val lines = mutableListOf<String>()
        val results = ui.rows.map { r -> rowText(r) + if (r.msg.isEmpty()) "" else " — ${r.msg}" }
        for (x in listOf(ui.reply) + results + ui.note) if (x.isNotBlank() && lines.none { x in it }) { lines.removeAll { it in x }; lines.add(x) }
        if (ui.heard.isNotEmpty() && lines.none { ui.heard in it }) lines.add(0, "“${ui.heard}”")
        return lines.joinToString("\n")
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun chip(a: Activity, root: ViewGroup): TextView {
        val sp = a.getSharedPreferences("voice", Context.MODE_PRIVATE)
        val over = a is TouchpadActivity || a is ScreenViewerActivity // 노트북을 다루는 화면: 옆 가운데. 그 밖의 앱 화면: 제목 줄의 빈 곳
        val left = over && a.getSharedPreferences("touchpad", Context.MODE_PRIVATE).getBoolean("lefty", false) // [기능] 단추의 맞은편
        val v = TextView(a).apply {
            tag = TAG_CHIP; textSize = 12f; maxLines = 2; gravity = Gravity.CENTER; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
            minWidth = dp(a, 56f); minHeight = dp(a, 56f); setPadding(dp(a, 6f), dp(a, 4f), dp(a, 6f), dp(a, 4f))
            background = box(a, 0xD9102A43.toInt()); elevation = dp(a, 21f).toFloat()
            setOnClickListener { VoiceControl.hush(); if (root.findViewWithTag<View>(TAG_CARD) == null) openCard(a, root) else closeCard(root) }
        }
        val slop = ViewConfiguration.get(a).scaledTouchSlop
        fun key() = (if (over) "chip" else "chip_app") + if (root.width > root.height) "_land" else "_port"
        fun put(ty: Float) { val up = minOf(0f, v.height / 2f - v.top); v.translationY = ty.coerceIn(up, maxOf(up, root.height - v.bottom - v.height / 2f)) }
        var downY = 0f; var downX = 0f; var from = 0f; var moved = false
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; from = v.translationY; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    if (!moved && kotlin.math.hypot(e.rawX - downX, e.rawY - downY) > slop) moved = true
                    if (moved) put(from + e.rawY - downY) // 화면 옆을 따라 위아래로만
                }
                MotionEvent.ACTION_UP -> if (moved) sp.edit().putFloat(key(), v.translationY / maxOf(1, root.height)).apply() else v.performClick()
            }
            true
        }
        root.addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, (if (over) Gravity.CENTER_VERTICAL else Gravity.TOP) or (if (left) Gravity.START else Gravity.END)).apply {
            @Suppress("DEPRECATION")
            if (!over) { topMargin = (root.rootWindowInsets?.systemWindowInsetTop ?: 0) + dp(a, 8f); marginEnd = dp(a, 76f) } // 도움말 단추(48dp) 왼쪽: 아래의 큰 단추·스위치를 가리지 않는다
        })
        // 같은 자리에 뜨는 [✎ 그리기]와 겹치지 않게 조금 위에서 시작한다.
        fun place() = put(sp.getFloat(key(), Float.NaN).let { if (!it.isNaN()) it * root.height else if (over) -dp(a, 72f).toFloat() else 0f })
        v.addOnLayoutChangeListener { _, _, t, _, b, _, ot, _, ob -> if (t != ot || b != ob) place() } // 화면을 돌려도 자리가 맞게
        return v
    }

    /** 아래쪽에 잠깐 보이는 글(누를 수 없어 밑의 화면을 막지 않는다). */
    private fun toast(a: Activity, root: ViewGroup, text: String) {
        if (text.isBlank() || root.findViewWithTag<View>(TAG_CARD) != null) return
        val v = root.findViewWithTag<TextView>(TAG_TOAST) ?: TextView(a).apply {
            tag = TAG_TOAST; textSize = 17f; gravity = Gravity.CENTER; setTextColor(Color.WHITE); isClickable = false
            setPadding(dp(a, 16f), dp(a, 8f), dp(a, 16f), dp(a, 8f)); background = box(a, 0xE6102A43.toInt()); elevation = dp(a, 23f).toFloat()
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            root.addView(this, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { setMargins(dp(a, 24f), 0, dp(a, 24f), dp(a, 96f) + (root.rootWindowInsets?.let { @Suppress("DEPRECATION") it.systemWindowInsetBottom } ?: 0)) }) // 아래 탭 위에
        }
        v.text = text
        (v.getTag(R.id.voice_hide) as? Runnable)?.let { main.removeCallbacks(it) }
        val hide = Runnable { root.removeView(v) }
        v.setTag(R.id.voice_hide, hide)
        main.postDelayed(hide, SHOW_MS + text.length * 80L) // 긴 글은 더 오래
    }

    private fun closeCard(root: ViewGroup) { root.findViewWithTag<View>(TAG_CARD)?.let { root.removeView(it) } }

    private fun openCard(a: Activity, root: ViewGroup) {
        if (root.findViewWithTag<View>(TAG_CARD) != null) return
        root.findViewWithTag<View>(TAG_TOAST)?.let { root.removeView(it) }
        val card = LinearLayout(a).apply {
            tag = TAG_CARD; orientation = LinearLayout.VERTICAL; elevation = dp(a, 25f).toFloat(); isClickable = true
            background = box(a, 0xF2102A43.toInt()); setPadding(dp(a, 14f), dp(a, 10f), dp(a, 14f), dp(a, 10f))
        }
        fill(a, root, card)
        root.addView(card, FrameLayout.LayoutParams(minOf(root.width.takeIf { it > 0 } ?: a.resources.displayMetrics.widthPixels, dp(a, 440f)) - dp(a, 24f), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
    }

    private fun fill(a: Activity, root: ViewGroup, card: LinearLayout) {
        val ui = VoiceControl.ui
        // 1초마다 다시 불린다: 바뀐 것이 없으면 그대로 둔다(누르는 도중에 단추가 새로 만들어지지 않게).
        val now = listOf(ui.problem, ui.resting, ui.heard, ui.note, ui.rows, ui.choices, ui.reply, ui.aiSaid)
        if (card.getTag(R.id.voice_hide) == now) return
        card.setTag(R.id.voice_hide, now)
        card.removeAllViews()
        fun text(s: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(a).apply { text = s; textSize = size; setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD; setPadding(0, dp(a, 3f), 0, dp(a, 3f)) }
        fun button(s: String, click: () -> Unit) = TextView(a).apply {
            text = s; textSize = 17f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; minHeight = dp(a, 48f); minWidth = dp(a, 72f)
            setPadding(dp(a, 14f), dp(a, 6f), dp(a, 14f), dp(a, 6f)); background = box(a, 0xFF1E3A5C.toInt()); isClickable = true; setOnClickListener { click() }
        }
        val body = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        body.addView(text(ui.problem?.title ?: ui.resting ?: "듣고 있어요. 바로 말하세요.", 15f, BLUE))
        ui.problem?.let { if (it.help != ui.note) body.addView(text(it.help, 16f)) }
        if (ui.heard.isNotEmpty()) body.addView(text("“${ui.heard}”", 20f, bold = true))
        if (ui.reply.isNotEmpty()) { body.addView(text(ui.reply, 17f, BLUE, bold = true)); if (ui.aiSaid.isNotEmpty() && ui.aiSaid in ui.reply) body.addView(text("폰 안의 AI가 한 답", 13f)) }
        for (r in ui.rows) body.addView(text(rowText(r) + if (r.msg.isEmpty()) "" else " — ${r.msg}", 16f, rowColor(r)))
        if (ui.note.isNotEmpty() && ui.choices.isEmpty()) body.addView(text(ui.note, 16f))
        if (ui.choices.isNotEmpty()) {
            body.addView(text("어느 것인가요? 누르거나 “두 번째”처럼 말하세요.", 16f, bold = true))
            ui.choices.forEachIndexed { i, c ->
                body.addView(button("${i + 1}. $c") { closeCard(root); VoiceControl.choose(i) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(a, 6f) })
            }
        }
        val most = (root.height.takeIf { it > 0 } ?: a.resources.displayMetrics.heightPixels) - dp(a, 170f)
        card.addView(object : ScrollView(a) {
            override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, MeasureSpec.makeMeasureSpec(maxOf(dp(a, 80f), most), MeasureSpec.AT_MOST))
        }.apply { addView(body) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val row = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END; setPadding(0, dp(a, 10f), 0, 0) }
        fun add(v: View) = row.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(a, 8f) })
        // 핸드폰 마우스·화면 보기에서는 다른 화면으로 가면 조종이 끊기므로 두지 않는다.
        if (a !is TouchpadActivity && a !is ScreenViewerActivity) add(button("크게 보기") { closeCard(root); a.startActivity(VoiceActivity.intent(a)) })
        add(button("닫기") { closeCard(root) })
        add(button("끄기") { VoiceControl.turnOff() })
        card.addView(row)
    }

    private fun rowColor(r: VoiceUi.Row) = when (r.mark) { VoiceUi.Mark.OK -> 0xFF9CE8A8.toInt(); VoiceUi.Mark.FAIL -> 0xFFFFB4A9.toInt(); VoiceUi.Mark.DOING -> Color.WHITE; VoiceUi.Mark.WAIT -> 0xFFB0BEC5.toInt() }
}

/** 단계 한 줄: ✓ 됨, ✗ 안 됨, … 하는 중, · 기다림. */
internal fun rowText(r: VoiceUi.Row): String = when (r.mark) { VoiceUi.Mark.OK -> "✓ "; VoiceUi.Mark.FAIL -> "✗ "; VoiceUi.Mark.DOING -> "… "; VoiceUi.Mark.WAIT -> "· " } + r.label
