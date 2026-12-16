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
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import app.linkbridge.core.ScreenMessages
import app.linkbridge.core.ScreenPerf
import app.linkbridge.link.ScreenPerfPrefs
import app.linkbridge.link.ScreenViewer
import app.linkbridge.ui.CursorArt
import app.linkbridge.ui.DialAction
import app.linkbridge.ui.DialMenuView
import app.linkbridge.ui.DialModel
import app.linkbridge.ui.KeyboardPanel
import app.linkbridge.ui.KeySpec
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
    /** 지연 상태 표시줄(설정에서 켠 경우만 보인다). */
    private lateinit var perfText: TextView
    private val perfTick = object : Runnable {
        override fun run() {
            if (ended) return
            perfText.text = ScreenViewer.overlayText()
            main.postDelayed(this, 500)
        }
    }
    private lateinit var kbPanel: LinearLayout
    private lateinit var dial: DialMenuView
    private var device: String? = null

    /** 노트북이 그 기능을 알릴 때만 다이얼에 보인다(지원 안 하는 노트북에서 세션만 끊기는 것 방지). */
    private fun peerSupports(className: String): Boolean {
        val need = when {
            className.endsWith("LayoutActivity") -> "layout"
            className.endsWith("WebControlActivity") -> "web"
            className.endsWith("CmdActivity") -> "cmd"
            className.endsWith("TouchpadActivity") -> "remote_control"
            else -> return true
        }
        val d = device ?: return false
        return app.linkbridge.link.LinkRuntime.peerFeatures(d)?.contains(need) == true
    }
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
        this.device = device
        val control = intent.getBooleanExtra(EXTRA_CONTROL, true)
        view = FrameView(this)
        status = TextView(this).apply { setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER; text = getString(R.string.screen_connecting) }
        perfText = TextView(this).apply {
            setTextColor(Color.WHITE); setBackgroundColor(0x99000000.toInt()); textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE; setPadding(dp(6f).toInt(), dp(2f).toInt(), dp(6f).toInt(), dp(2f).toInt())
            visibility = if (ScreenPerfPrefs.overlay(this@ScreenViewerActivity)) View.VISIBLE else View.GONE
        }
        val close = Button(this).apply {
            text = getString(R.string.screen_close); setOnClickListener { ScreenViewer.stop() }
            minimumHeight = dp(48f).toInt(); minimumWidth = dp(48f).toInt(); alpha = 0.85f
        }
        kbPanel = KeyboardPanel.build(this)
        dial = DialMenuView(this).apply {
            host = object : DialMenuView.Host {
                override fun onKeys(keys: List<KeySpec>) { ScreenViewer.sendInput(keys.map { it.event() }) }
                override fun onOpen(className: String) {
                    app.linkbridge.ui.DialNav.go(this@ScreenViewerActivity, main, className, this@ScreenViewerActivity.device) { runCatching { stopLockTask() } }
                }
            }
            setItems(buildDialItems())
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(status, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(perfText, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply { setMargins(dp(8f).toInt(), dp(8f).toInt(), 0, 0) })
            addView(close, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(8f).toInt(), dp(8f).toInt(), 0) })
            addView(kbPanel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
            addView(dial, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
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
        val perf = ScreenPerfPrefs.overlay(this)
        ScreenViewer.start(device, control, this, perf = perf)
        main.postDelayed(watchdog, 1_000)
        if (perf) main.post(perfTick)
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

    override fun onCursor() { view.postInvalidateOnAnimation() }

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
        main.removeCallbacks(watchdog); main.removeCallbacks(perfTick)
        // 이미 떠 있는 다른 화면이 세션을 쥐고 있으면(이 화면은 중복으로 곧바로 닫힌 것) 건드리지 않는다.
        if (!duplicate) {
            ScreenViewer.detach(this)
            runCatching { stopLockTask() }
            // 다른 화면으로 이동 중이면(새 세션이 이미 시작됐으면) 손잡이를 다시 띄우지 않는다.
            if (!ScreenViewer.active) app.linkbridge.link.HandleOverlay.sync(this)
        }
        super.onDestroy()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() { if (!dial.handleBack()) ScreenViewer.stop() }

    // ───────── 도넛 다이얼 ─────────
    private fun buildDialItems(): List<DialAction> {
        fun keys(id: String, label: String, desc: String, vararg k: KeySpec) = DialAction.Keys(id, label, desc, k.toList())
        val all = listOf(
            DialAction.Toggle("kb", { "키보드" }, "키보드·글자 입력 패널", { kbPanel.visibility == View.VISIBLE }, { KeyboardPanel.toggle(kbPanel) }, keepOpen = false),
            keys("copy", "복사", "복사 (Ctrl+C)", KeySpec("c", listOf("ctrl"))),
            keys("paste", "붙여\n넣기", "붙여넣기 (Ctrl+V)", KeySpec("v", listOf("ctrl"))),
            keys("cut", "잘라\n내기", "잘라내기 (Ctrl+X)", KeySpec("x", listOf("ctrl"))),
            keys("undo", "실행\n취소", "실행 취소 (Ctrl+Z)", KeySpec("z", listOf("ctrl"))),
            keys("all", "전체\n선택", "전체 선택 (Ctrl+A)", KeySpec("a", listOf("ctrl"))),
            keys("esc", "Esc", "뒤로·취소 (Esc 키)", KeySpec("Escape")),
            DialAction.Toggle("scroll", { "스크롤\n모드" }, "스크롤 모드: 한 손가락으로 끌면 스크롤", { view.scrollMode }, { view.scrollMode = !view.scrollMode }),
            DialAction.Open("touchpad", "핸드폰\n마우스", "핸드폰 마우스로 이동", "app.linkbridge.TouchpadActivity"),
            DialAction.Open("layout", "화면\n나누기", "화면 나누기로 이동", "app.linkbridge.LayoutActivity"),
            DialAction.Open("web", "웹\n조작", "웹 조작으로 이동", "app.linkbridge.WebControlActivity"),
            DialAction.Open("cmd", "글·명령", "글과 명령 실행으로 이동", "app.linkbridge.CmdActivity"),
            DialAction.Run("quit", "조종\n끝내기", "조종 화면 끝내기 (노트북과의 연결은 그대로예요)") { ScreenViewer.stop() },
        )
        // 노트북이 받지 않는 키 조합과, 아직 없는 화면으로 가는 항목은 뺀다(눌러도 아무 일 없는 항목 금지).
        return DialModel.filter(all, { DialMenuView.canOpen(this, it) && peerSupports(it) }, hasGyro = false)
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
        /** 켜면 한 손가락 끌기가 드래그 대신 스크롤이 된다(다이얼 [스크롤 모드]). */
        var scrollMode = false
        private val longPress = Runnable {
            if (mode == 0) {
                mode = 2
                norm(downX, downY)?.let { (x, y) -> ScreenViewer.sendInput(listOf(ScreenMessages.click(x, y, 'r'))) }
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            }
        }

        private var shownSeq = -1L; private var shownNs = 0L; private var firstDrawPending = false

        fun setFrame(b: Bitmap) {
            bmp = b
            shownSeq = ScreenViewer.lastSeq; shownNs = ScreenViewer.lastDecodedNs; firstDrawPending = true
            postInvalidateOnAnimation()
        }

        private fun fit(b: Bitmap) {
            val s = min(width.toFloat() / b.width, height.toFloat() / b.height)
            val w = b.width * s; val h = b.height * s
            dst.set((width - w) / 2f, (height - h) / 2f, (width + w) / 2f, (height + h) / 2f)
        }

        override fun onDraw(c: Canvas) {
            val b = bmp ?: return
            fit(b)
            c.drawBitmap(b, null, dst, paint)
            if (firstDrawPending) { firstDrawPending = false; ScreenViewer.frameShown(shownSeq, shownNs) }
            // 노트북 커서는 영상과 따로 받아 폰이 직접 그린다(영상이 늦어도 커서는 바로 움직인다). 손가락이 닿은 동안은 손가락 위치를 바로 보인다(예측).
            if (ScreenViewer.cursorOn) {
                val p = ScreenViewer.cursor.position(SystemClock.elapsedRealtime())
                if (p != null && p.visible) {
                    val d = resources.displayMetrics.density
                    CursorArt.draw(c, p.shape, dst.left + dst.width() * p.x / 65535f, dst.top + dst.height() * p.y / 65535f, d * 0.9f)
                    // 손가락을 뗀 뒤 예측을 놓는 때에 한 번 더 그린다.
                    if (p.local) postInvalidateDelayed(ScreenPerf.CursorPredictor.HOLD_MS + 20)
                }
            }
        }

        /** 손가락 위치를 0~65535 정규화 좌표로(영상 영역 밖이면 가장자리로 자른다). */
        private fun n65535(x: Float, y: Float): Pair<Int, Int>? {
            val b = bmp ?: return null
            fit(b)
            if (dst.width() <= 0f || dst.height() <= 0f) return null
            val nx = ((x - dst.left) / dst.width()).coerceIn(0f, 1f); val ny = ((y - dst.top) / dst.height()).coerceIn(0f, 1f)
            return (nx * 65535f).toInt() to (ny * 65535f).toInt()
        }

        private fun localCursor(e: MotionEvent) {
            if (!ScreenViewer.cursorOn) return
            n65535(e.x, e.y)?.let { (x, y) -> ScreenViewer.cursor.onLocal(x, y, SystemClock.elapsedRealtime()) }
            postInvalidateOnAnimation()
        }

        private fun norm(x: Float, y: Float): Pair<Int, Int>? {
            val b = bmp ?: return null
            return ScreenMessages.toNormalized(x, y, width, height, b.width, b.height)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (e.pointerCount == 1 && (e.actionMasked == MotionEvent.ACTION_DOWN || e.actionMasked == MotionEvent.ACTION_MOVE)) localCursor(e)
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
                if (ScreenViewer.cursorOn) { ScreenViewer.cursor.onLocalEnd(SystemClock.elapsedRealtime()); postInvalidateOnAnimation() }
            }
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
                    } else if (mode == 4) {
                        scrollAcc += e.y - lastAvgY; lastAvgY = e.y
                        val step = 40f * resources.displayMetrics.density
                        val n = (scrollAcc / step).toInt()
                        if (n != 0) {
                            scrollAcc -= n * step
                            norm(e.x, e.y)?.let { (x, y) -> ScreenViewer.sendInput(listOf(ScreenMessages.scroll(x, y, n))) }
                        }
                    } else if (mode == 0 && (abs(e.x - downX) > slop || abs(e.y - downY) > slop)) {
                        main.removeCallbacks(longPress)
                        if (scrollMode) { mode = 4; scrollAcc = 0f; lastAvgY = downY }
                        else {
                            mode = 1
                            norm(downX, downY)?.let { (x, y) -> ScreenViewer.sendInput(listOf(ScreenMessages.pointer("down", x, y))) }
                        }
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
