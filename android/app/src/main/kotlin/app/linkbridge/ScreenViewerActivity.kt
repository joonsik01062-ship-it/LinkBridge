package app.linkbridge

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import app.linkbridge.core.Json
import app.linkbridge.core.ScreenMessages
import app.linkbridge.link.ScreenViewer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 폰이 조종 주인일 때 노트북 화면을 가로로 보며 조작하는 화면(규격 2.7). 우측 상단 [✕ 종료] 버튼이 세션을 끝낸다.
 * 조작: 한 번 탭 = 클릭, 길게 누름 = 우클릭, 한 손가락 끌기 = 드래그, 두 손가락 위아래 = 스크롤, ⌨ 버튼 = 글자·단축키.
 * 화면을 떠나면(홈·다른 앱) 세션을 끝낸다(영상 전송이 계속 돌지 않게).
 */
class ScreenViewerActivity : Activity(), ScreenViewer.Listener {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var view: FrameView
    private lateinit var status: TextView
    private lateinit var kbPanel: LinearLayout
    private var lastFrameAt = 0L
    private var ended = false
    private val watchdog = object : Runnable {
        override fun run() {
            if (!ended && lastFrameAt != 0L && SystemClock.elapsedRealtime() - lastFrameAt > 6_000) {
                Toast.makeText(this@ScreenViewerActivity, R.string.screen_lost, Toast.LENGTH_LONG).show()
                ScreenViewer.stop(); return
            }
            main.postDelayed(this, 1_000)
        }
    }

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 보안: 노트북 화면이 스크린샷·화면 녹화·최근 앱 미리보기에 남지 않게 한다.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_SECURE)
        val device = intent.getStringExtra(EXTRA_DEVICE)
        val control = intent.getBooleanExtra(EXTRA_CONTROL, true)
        view = FrameView(this)
        status = TextView(this).apply { setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER; text = getString(R.string.screen_connecting) }
        val close = Button(this).apply {
            text = getString(R.string.screen_close); setOnClickListener { ScreenViewer.stop() }
            minimumHeight = dp(48f).toInt(); minimumWidth = dp(48f).toInt(); alpha = 0.85f
        }
        val kb = Button(this).apply { text = "⌨"; alpha = 0.85f; minimumHeight = dp(48f).toInt(); minimumWidth = dp(48f).toInt(); setOnClickListener { kbPanel.visibility = if (kbPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE } }
        kbPanel = buildKeyboardPanel().apply { visibility = View.GONE }
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(status, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(close, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(8f).toInt(), dp(8f).toInt(), 0) })
            addView(kb, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(8f).toInt(), dp(8f).toInt()) })
            addView(kbPanel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        }
        setContentView(root)
        hideBars()
        // 화면 가장자리 끌기가 시스템(뒤로가기 제스처 등)이나 우리 손잡이에 먹히지 않게 한다.
        app.linkbridge.link.HandleOverlay.stop(this)
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            view.addOnLayoutChangeListener { v, l, t, r, b, _, _, _, _ ->
                v.systemGestureExclusionRects = listOf(android.graphics.Rect(0, 0, r - l, b - t))
            }
        }
        // 화면 고정(앱 고정)을 켜 두면 알림창·뒤로가기/최근 앱 제스처가 막힌다. 꺼져 있으면 안내만 한다.
        runCatching { startLockTask() }
        main.postDelayed({
            val am = getSystemService(android.app.ActivityManager::class.java)
            if (!ended && am.lockTaskModeState == android.app.ActivityManager.LOCK_TASK_MODE_NONE)
                Toast.makeText(this, R.string.screen_pin_hint, Toast.LENGTH_LONG).show()
        }, 1_500)
        if (device == null || ScreenViewer.active) { duplicate = ScreenViewer.active; finish(); return }
        // 이 화면은 한 번 시작에만 쓴다. 시작 요청은 백그라운드 스레드가 보낸다.
        ScreenViewer.start(device, control, this)
        main.postDelayed(watchdog, 1_000)
    }

    private fun hideBars() {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.hide(WindowInsets.Type.systemBars())
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus) hideBars() }

    override fun onAccepted(width: Int, height: Int, controlGranted: Boolean) {
        status.visibility = View.GONE
        lastFrameAt = SystemClock.elapsedRealtime()
        if (!controlGranted) Toast.makeText(this, R.string.screen_view_only, Toast.LENGTH_LONG).show()
    }

    override fun onFrame(bmp: Bitmap) {
        lastFrameAt = SystemClock.elapsedRealtime()
        view.setFrame(bmp)
    }

    override fun onEnded(reason: String) {
        if (ended) return
        ended = true
        val msg = when (reason) {
            "user" -> null
            "busy" -> R.string.screen_end_busy
            "disabled" -> R.string.screen_end_disabled
            "unsupported" -> R.string.screen_end_unsupported
            "timeout" -> R.string.screen_end_timeout
            "send_failed" -> R.string.screen_end_send
            else -> R.string.screen_end_other
        }
        msg?.let { Toast.makeText(applicationContext, it, Toast.LENGTH_LONG).show() }
        finish()
    }

    private var duplicate = false

    override fun onStop() {
        super.onStop()
        // 앱을 떠나면 세션을 끝낸다(영상이 계속 오지 않게).
        if (!ended) ScreenViewer.stop()
    }

    override fun onDestroy() {
        main.removeCallbacks(watchdog)
        // 이미 떠 있는 다른 화면이 세션을 쥐고 있으면(이 화면은 중복으로 곧바로 닫힌 것) 건드리지 않는다.
        if (!duplicate) {
            ScreenViewer.attach(null)
            runCatching { stopLockTask() }
            app.linkbridge.link.HandleOverlay.sync(this)
        }
        super.onDestroy()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() { ScreenViewer.stop() }

    // ───────── 키보드·단축키 패널 ─────────
    private fun buildKeyboardPanel(): LinearLayout {
        fun b(label: String, ev: () -> Json.Obj) = Button(this).apply {
            text = label; isAllCaps = false; minimumWidth = 0; minWidth = 0
            setOnClickListener { ScreenViewer.sendInput(listOf(ev())) }
        }
        val keys = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(b("Esc") { ScreenMessages.key("Escape") }); addView(b("Tab") { ScreenMessages.key("Tab") })
            addView(b("Enter") { ScreenMessages.key("Enter") }); addView(b("⌫") { ScreenMessages.key("Backspace") })
            addView(b("Del") { ScreenMessages.key("Delete") })
            addView(b("←") { ScreenMessages.key("ArrowLeft") }); addView(b("↑") { ScreenMessages.key("ArrowUp") })
            addView(b("↓") { ScreenMessages.key("ArrowDown") }); addView(b("→") { ScreenMessages.key("ArrowRight") })
            addView(b("Alt+Tab") { ScreenMessages.key("Tab", listOf("alt")) })
            addView(b("Ctrl+C") { ScreenMessages.key("c", listOf("ctrl")) }); addView(b("Ctrl+V") { ScreenMessages.key("v", listOf("ctrl")) })
            addView(b("Ctrl+A") { ScreenMessages.key("a", listOf("ctrl")) }); addView(b("Ctrl+Z") { ScreenMessages.key("z", listOf("ctrl")) })
        }
        val input = EditText(this).apply { hint = getString(R.string.screen_type_hint); setTextColor(Color.WHITE); setHintTextColor(Color.LTGRAY); maxLines = 1; isSingleLine = true }
        val send = Button(this).apply {
            text = getString(R.string.screen_type_send)
            setOnClickListener { val t = input.text.toString(); if (t.isNotEmpty()) { ScreenViewer.sendInput(listOf(ScreenMessages.text(t))); input.setText("") } }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)); addView(send)
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(0xDD202020.toInt())
            addView(HorizontalScrollView(this@ScreenViewerActivity).apply { addView(keys) }); addView(row)
        }
    }

    // ───────── 화면과 터치 ─────────
    private class FrameView(ctx: Context) : View(ctx) {
        private var bmp: Bitmap? = null
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val dst = RectF()
        private val main = Handler(Looper.getMainLooper())
        private val slop = ViewConfigurationSlop.of(ctx)
        private var downX = 0f; private var downY = 0f
        private var mode = 0 // 0 대기, 1 드래그, 2 긴 누름 처리됨, 3 두 손가락 스크롤
        private var lastMoveSent = 0L
        private var lastTapAt = 0L; private var lastTapX = 0f; private var lastTapY = 0f
        private var scrollAcc = 0f; private var lastAvgY = 0f
        private val longPress = Runnable {
            if (mode == 0) {
                mode = 2
                norm(downX, downY)?.let { (x, y) -> ScreenViewer.sendInput(listOf(ScreenMessages.click(x, y, 'r'))) }
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            }
        }

        fun setFrame(b: Bitmap) { bmp = b; invalidate() }

        override fun onDraw(c: Canvas) {
            val b = bmp ?: return
            val s = min(width.toFloat() / b.width, height.toFloat() / b.height)
            val w = b.width * s; val h = b.height * s
            dst.set((width - w) / 2f, (height - h) / 2f, (width + w) / 2f, (height + h) / 2f)
            c.drawBitmap(b, null, dst, paint)
        }

        private fun norm(x: Float, y: Float): Pair<Int, Int>? {
            val b = bmp ?: return null
            return ScreenMessages.toNormalized(x, y, width, height, b.width, b.height)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.x; downY = e.y; mode = 0
                    main.postDelayed(longPress, 500)
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    main.removeCallbacks(longPress)
                    if (mode == 1) norm(e.getX(0), e.getY(0))?.let { (x, y) -> ScreenViewer.sendInput(listOf(ScreenMessages.pointer("up", x, y))) }
                    mode = 3; scrollAcc = 0f; lastAvgY = (e.getY(0) + e.getY(1)) / 2f
                }
                MotionEvent.ACTION_MOVE -> {
                    if (mode == 3 && e.pointerCount >= 2) {
                        val avg = (e.getY(0) + e.getY(1)) / 2f
                        scrollAcc += avg - lastAvgY; lastAvgY = avg
                        val step = 40f * resources.displayMetrics.density
                        val n = (scrollAcc / step).toInt()
                        if (n != 0) {
                            scrollAcc -= n * step
                            norm(e.getX(0), e.getY(0))?.let { (x, y) -> ScreenViewer.sendInput(listOf(ScreenMessages.scroll(x, y, n))) }
                        }
                    } else if (mode == 0 && (abs(e.x - downX) > slop || abs(e.y - downY) > slop)) {
                        main.removeCallbacks(longPress); mode = 1
                        norm(downX, downY)?.let { (x, y) -> ScreenViewer.sendInput(listOf(ScreenMessages.pointer("down", x, y))) }
                    } else if (mode == 1) {
                        val now = SystemClock.uptimeMillis()
                        if (now - lastMoveSent >= 16) {
                            lastMoveSent = now
                            norm(e.x, e.y)?.let { (x, y) -> ScreenViewer.sendInput(listOf(ScreenMessages.pointer("move", x, y))) }
                        }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(longPress)
                    when (mode) {
                        0 -> {
                            // 두 번 빠르게 탭하면 첫 탭 위치에 한 번 더 클릭해 윈도우가 더블클릭(앱 열기)으로 받게 한다.
                            val now = SystemClock.uptimeMillis()
                            val dbl = now - lastTapAt < 400 && abs(downX - lastTapX) < slop * 4 && abs(downY - lastTapY) < slop * 4
                            val (px, py) = if (dbl) lastTapX to lastTapY else downX to downY
                            norm(px, py)?.let { (x, y) -> ScreenViewer.sendInput(listOf(ScreenMessages.click(x, y))) }
                            if (dbl) lastTapAt = 0L else { lastTapAt = now; lastTapX = downX; lastTapY = downY }
                        }
                        1 -> norm(e.x, e.y)?.let { (x, y) -> ScreenViewer.sendInput(listOf(ScreenMessages.pointer("up", x, y))) }
                    }
                    mode = 0
                }
                MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(longPress)
                    if (mode == 1) norm(e.x, e.y)?.let { (x, y) -> ScreenViewer.sendInput(listOf(ScreenMessages.pointer("up", x, y))) }
                    mode = 0
                }
            }
            return true
        }
    }

    private object ViewConfigurationSlop {
        fun of(c: Context): Float = max(8f, android.view.ViewConfiguration.get(c).scaledTouchSlop.toFloat())
    }

    companion object {
        const val EXTRA_DEVICE = "device"
        const val EXTRA_CONTROL = "control"
        fun intent(c: Context, deviceId: String, control: Boolean = true) =
            Intent(c, ScreenViewerActivity::class.java).putExtra(EXTRA_DEVICE, deviceId).putExtra(EXTRA_CONTROL, control)
    }
}
