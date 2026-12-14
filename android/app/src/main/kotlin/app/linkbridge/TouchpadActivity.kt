package app.linkbridge

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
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
import app.linkbridge.link.ScreenViewer
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 핸드폰 마우스: 화면을 검게 하고 폰을 터치패드로 쓴다. 영상은 받지 않고(노트북도 캡처하지 않는다) 조작만 보낸다.
 * 한 손가락 밀기 = 커서 이동, 탭 = 클릭, 두 손가락 탭 = 우클릭, 두 손가락 위아래 = 스크롤, 길게 누른 뒤 밀기 = 끌기.
 * 세로가 기본이고 [↻] 버튼으로 가로와 바꾼다. 화면을 떠나면(홈·다른 앱·전화) 세션을 끝내고 눌린 버튼은 노트북이 놓는다.
 */
class TouchpadActivity : Activity(), ScreenViewer.Listener {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var pad: PadView
    private lateinit var status: TextView
    private lateinit var hint: TextView
    private lateinit var speedBtn: Button
    private var ended = false
    private var duplicate = false
    private val speeds = floatArrayOf(0.7f, 1.0f, 1.5f, 2.2f, 3.2f)
    private val prefs by lazy { getSharedPreferences("touchpad", Context.MODE_PRIVATE) }

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val device = intent.getStringExtra(EXTRA_DEVICE)
        requestedOrientation = if (prefs.getBoolean("landscape", false)) ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT
        pad = PadView(this).apply { gain = speeds[prefs.getInt("speed", 2).coerceIn(0, speeds.size - 1)] }
        status = TextView(this).apply { setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER; text = getString(R.string.touchpad_connecting); setPadding(dp(24f).toInt(), 0, dp(24f).toInt(), 0) }
        hint = TextView(this).apply {
            setTextColor(0x88FFFFFF.toInt()); textSize = 15f; gravity = Gravity.CENTER; text = getString(R.string.touchpad_hint); visibility = View.GONE
            setPadding(dp(32f).toInt(), 0, dp(32f).toInt(), 0)
        }
        fun small(label: String, click: () -> Unit) = Button(this).apply {
            text = label; isAllCaps = false; alpha = 0.45f; minimumHeight = dp(44f).toInt(); minimumWidth = dp(44f).toInt()
            setOnClickListener { click() }
        }
        val close = small(getString(R.string.screen_close)) { ScreenViewer.stop() }
        val rotate = small(getString(R.string.touchpad_rotate)) {
            val toLandscape = resources.configuration.orientation != android.content.res.Configuration.ORIENTATION_LANDSCAPE
            prefs.edit().putBoolean("landscape", toLandscape).apply()
            requestedOrientation = if (toLandscape) ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT
        }
        speedBtn = small("") {
            val i = (prefs.getInt("speed", 2) + 1) % speeds.size
            prefs.edit().putInt("speed", i).apply(); pad.gain = speeds[i]; showSpeed()
        }
        showSpeed()
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; addView(speedBtn); addView(rotate); addView(close) }
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(pad, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(hint, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(status, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(8f).toInt(), dp(8f).toInt(), 0) })
        }
        setContentView(root)
        hideBars()
        pad.onFirstTouch = { hint.visibility = View.GONE }
        app.linkbridge.link.HandleOverlay.stop(this)
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            pad.addOnLayoutChangeListener { v, l, t, r, b, _, _, _, _ -> v.systemGestureExclusionRects = listOf(android.graphics.Rect(0, 0, r - l, b - t)) }
        }
        if (device == null || ScreenViewer.active) { duplicate = ScreenViewer.active; finish(); return }
        ScreenViewer.start(device, true, this, video = false)
    }

    private fun showSpeed() { speedBtn.text = getString(R.string.touchpad_speed, "%.1f".format(speeds[prefs.getInt("speed", 2).coerceIn(0, speeds.size - 1)])) }

    private fun hideBars() {
        if (android.os.Build.VERSION.SDK_INT >= 30) window.insetsController?.hide(WindowInsets.Type.systemBars())
        else @Suppress("DEPRECATION") run { window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus) hideBars() }

    override fun onAccepted(width: Int, height: Int, controlGranted: Boolean) {
        if (!controlGranted) {
            Toast.makeText(this, R.string.touchpad_no_control, Toast.LENGTH_LONG).show()
            ScreenViewer.stop(); return
        }
        status.visibility = View.GONE
        hint.visibility = View.VISIBLE
        pad.ready = true
    }

    override fun onFrame(bmp: Bitmap) {} // 영상은 오지 않는다.

    override fun onEnded(reason: String) {
        if (ended) return
        ended = true
        pad.ready = false
        val msg = when (reason) {
            "user" -> null
            "busy" -> R.string.screen_end_busy
            "disabled" -> R.string.screen_end_disabled
            "unsupported" -> R.string.screen_end_unsupported
            "timeout" -> R.string.screen_end_timeout
            "send_failed" -> R.string.screen_end_send
            else -> R.string.touchpad_end_other
        }
        msg?.let { Toast.makeText(applicationContext, it, Toast.LENGTH_LONG).show() }
        finish()
    }

    override fun onStop() {
        super.onStop()
        // 앱을 떠나면 세션을 끝낸다. 끌기 중이던 버튼은 노트북이 세션 종료 때 놓는다.
        if (!ended && !duplicate) { pad.cancelDrag(); ScreenViewer.stop() }
    }

    override fun onDestroy() {
        if (!duplicate) {
            ScreenViewer.attach(null)
            app.linkbridge.link.HandleOverlay.sync(this)
        }
        super.onDestroy()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() { ScreenViewer.stop() }

    /** 터치패드. 손가락 움직임을 상대 이동으로 바꿔 8ms 간격으로 묶어 보낸다. */
    private class PadView(ctx: Context) : View(ctx) {
        var gain = 1.0f
        var ready = false
        var onFirstTouch: (() -> Unit)? = null
        private val main = Handler(Looper.getMainLooper())
        private val slop = max(10f, android.view.ViewConfiguration.get(ctx).scaledTouchSlop.toFloat())
        private val scrollStep = 30f * ctx.resources.displayMetrics.density
        private val palm = 18f / 25.4f * ctx.resources.displayMetrics.xdpi // 18mm보다 넓은 접촉은 손바닥으로 보고 무시
        private enum class M { IDLE, ONE, DRAG, TWO, IGNORE }
        private var mode = M.IDLE
        private var lastX = 0f; private var lastY = 0f
        private var downX = 0f; private var downY = 0f; private var downAt = 0L
        private var pendX = 0f; private var pendY = 0f; private var remX = 0f; private var remY = 0f
        private var lastSend = 0L
        private var twoAt = 0L; private var twoMoved = false; private var avgY = 0f; private var scrollAcc = 0f; private var twoStartAvgY = 0f
        private var dragging = false
        private val longPress = Runnable {
            if (mode == M.ONE) {
                mode = M.DRAG; dragging = true
                send(ScreenMessages.btn('l', "down"))
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            }
        }

        private fun send(e: app.linkbridge.core.Json.Obj) { if (ready) ScreenViewer.sendInput(listOf(e)) }

        fun cancelDrag() { main.removeCallbacks(longPress); if (dragging) { send(ScreenMessages.btn('l', "up")); dragging = false }; mode = M.IDLE }

        private fun flushMove(force: Boolean) {
            val now = SystemClock.uptimeMillis()
            if (!force && now - lastSend < 8) return
            val fx = pendX + remX; val fy = pendY + remY
            val ix = fx.roundToInt(); val iy = fy.roundToInt()
            remX = fx - ix; remY = fy - iy; pendX = 0f; pendY = 0f
            if (ix != 0 || iy != 0) { lastSend = now; send(ScreenMessages.rel(ix, iy)) }
        }

        private fun move(x: Float, y: Float) {
            val dx = x - lastX; val dy = y - lastY
            lastX = x; lastY = y
            // 빠르게 밀수록 더 멀리: 한 번의 움직임이 클수록 배율을 키운다(정밀 조작은 느리게, 큰 이동은 빠르게).
            val dist = hypot(dx, dy)
            val f = gain * (1f + 0.045f * min(dist, 40f))
            pendX += dx * f; pendY += dy * f
            flushMove(false)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            onFirstTouch?.invoke(); onFirstTouch = null
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (e.getTouchMajor(0) > palm) { mode = M.IGNORE; return true }
                    mode = M.ONE; downX = e.x; downY = e.y; lastX = e.x; lastY = e.y; downAt = e.eventTime
                    pendX = 0f; pendY = 0f; remX = 0f; remY = 0f
                    main.postDelayed(longPress, 380)
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (mode == M.IGNORE) return true
                    if (e.pointerCount > 2 || (0 until e.pointerCount).any { e.getTouchMajor(it) > palm }) { cancelDrag(); mode = M.IGNORE; return true }
                    main.removeCallbacks(longPress)
                    flushMove(true)
                    if (dragging) { send(ScreenMessages.btn('l', "up")); dragging = false }
                    mode = M.TWO; twoAt = e.eventTime; twoMoved = false; scrollAcc = 0f
                    avgY = (e.getY(0) + e.getY(1)) / 2f; twoStartAvgY = avgY
                }
                MotionEvent.ACTION_MOVE -> when (mode) {
                    M.ONE -> {
                        if (downAt != 0L) {
                            // 아직 탭 후보: 일정 거리 이상 움직이면 이동으로 바꾼다(그때부터 클릭이 아니다).
                            if (hypot(e.x - downX, e.y - downY) > slop) {
                                main.removeCallbacks(longPress); downAt = 0L
                                lastX = downX; lastY = downY; move(e.x, e.y)
                            }
                        } else move(e.x, e.y)
                    }
                    M.DRAG -> move(e.x, e.y)
                    M.TWO -> if (e.pointerCount >= 2) {
                        val a = (e.getY(0) + e.getY(1)) / 2f
                        scrollAcc += a - avgY; avgY = a
                        if (abs(a - twoStartAvgY) > slop) twoMoved = true
                        val n = (scrollAcc / scrollStep).toInt()
                        if (n != 0) { scrollAcc -= n * scrollStep; send(ScreenMessages.wheel(n)) }
                    }
                    else -> {}
                }
                MotionEvent.ACTION_POINTER_UP -> if (mode == M.TWO) {
                    if (!twoMoved && e.eventTime - twoAt < 300) { send(ScreenMessages.btn('r', "click")); performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) }
                    mode = M.IGNORE
                }
                MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(longPress)
                    when (mode) {
                        M.ONE -> {
                            flushMove(true)
                            // 거의 안 움직이고 짧게 눌렀다 뗐으면 클릭.
                            if (downAt != 0L && e.eventTime - downAt < 300 && hypot(e.x - downX, e.y - downY) <= slop) {
                                send(ScreenMessages.btn('l', "click")); performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            }
                        }
                        M.DRAG -> { flushMove(true); send(ScreenMessages.btn('l', "up")); dragging = false }
                        else -> {}
                    }
                    mode = M.IDLE
                }
                MotionEvent.ACTION_CANCEL -> cancelDrag()
            }
            return true
        }
    }

    companion object {
        const val EXTRA_DEVICE = "device"
        fun intent(c: Context, deviceId: String) = Intent(c, TouchpadActivity::class.java).putExtra(EXTRA_DEVICE, deviceId)
    }
}
