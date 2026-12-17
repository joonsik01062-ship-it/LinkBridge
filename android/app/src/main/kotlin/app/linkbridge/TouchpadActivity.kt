package app.linkbridge

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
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
import app.linkbridge.ui.AirMouse
import app.linkbridge.ui.DialAction
import app.linkbridge.ui.DialMenuView
import app.linkbridge.ui.DialModel
import app.linkbridge.ui.AndroidRingHost
import app.linkbridge.ui.RingCatalog
import app.linkbridge.ui.RingEnvs
import app.linkbridge.ui.RingMode
import app.linkbridge.ui.KeyboardPanel
import app.linkbridge.ui.KeySpec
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
    private var hintFade: Runnable? = null
    private lateinit var dial: DialMenuView
    private lateinit var kbPanel: LinearLayout
    private lateinit var airArea: TextView
    private lateinit var bar: LinearLayout
    private lateinit var air: AirMouse
    private var airOn = false
    private lateinit var future: app.linkbridge.ui.FutureTouch
    /** 허공 지휘봉·자비스 음성(새 파일 ui/future/AirWand.kt). 미래 터치의 잠금 규칙을 그대로 따른다. */
    private lateinit var wand: app.linkbridge.ui.future.AirWand
    private var futureWasOn = false
    private var device: String? = null

    private var ended = false
    private var duplicate = false
    private val speeds = floatArrayOf(0.7f, 1.0f, 1.5f, 2.2f, 3.2f)
    private val prefs by lazy { getSharedPreferences("touchpad", Context.MODE_PRIVATE) }

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val device = intent.getStringExtra(EXTRA_DEVICE)
        this.device = device
        requestedOrientation = if (prefs.getBoolean("landscape", false)) ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT
        pad = PadView(this).apply { gain = speeds[prefs.getInt("speed", 2).coerceIn(0, speeds.size - 1)]; hapticOn = prefs.getBoolean("haptic", true) }
        future = app.linkbridge.ui.FutureTouch(this, prefs, { currentRotation() }, { ev -> if (pad.ready) ScreenViewer.sendInput(ev) }) {
            if (::dial.isInitialized) { futureWasOn = future.enabled; dial.refresh() } // 묶음 안 항목은 refresh 가 다시 읽는다
            if (::wand.isInitialized) wand.refresh() // 잠금이 바뀌면 지휘봉 센서도 같이 켜고 푼다
        }.apply { hapticOn = pad.hapticOn }
        wand = app.linkbridge.ui.future.AirWand(this, prefs, device, { pad.ready && future.enabled && !future.locked },
            { ev -> if (pad.ready) ScreenViewer.sendInput(ev) }, { if (::dial.isInitialized) dial.refresh() }) { id -> openZoom(id) }
        pad.touchHook = { e -> future.onPadTouch(e) }
        pad.frozen = { future.locked }
        pad.suppressTwo = { future.suppressTwoFinger }
        air = AirMouse(this, { currentRotation() }) { dx, dy -> if (pad.ready) ScreenViewer.sendInput(listOf(ScreenMessages.rel(dx, dy))) }
        air.gain = pad.gain
        air.invertY = prefs.getBoolean("air_invert_y", false)
        status = TextView(this).apply { setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER; text = getString(R.string.touchpad_connecting); setPadding(dp(24f).toInt(), 0, dp(24f).toInt(), 0) }
        hint = TextView(this).apply {
            setTextColor(0xCCFFFFFF.toInt()); textSize = 15f; gravity = Gravity.CENTER; text = getString(R.string.touchpad_hint); visibility = View.GONE
            setPadding(dp(32f).toInt(), 0, dp(32f).toInt(), 0)
        }
        // 위쪽 줄에는 [✕ 종료] 하나만 둔다. 속도·가로세로 등은 [기능] 다이얼에 있다.
        val close = Button(this).apply {
            text = getString(R.string.screen_close); isAllCaps = false; alpha = 0.7f; minimumHeight = dp(48f).toInt(); minimumWidth = dp(48f).toInt()
            setOnClickListener { ScreenViewer.stop() }
        }
        // [가운데]: 노트북 커서를 화면 가운데로 옮기고 포인터 상태(눌린 버튼·남은 이동)를 초기화한다. 커서를 잃었을 때 쓴다.
        val center = Button(this).apply {
            text = "⌖ 가운데"; isAllCaps = false; alpha = 0.7f; minimumHeight = dp(48f).toInt(); minimumWidth = dp(48f).toInt()
            contentDescription = "커서를 노트북 화면 가운데로 옮기고 포인터 상태 초기화"
            setOnClickListener { centerCursor() }
        }
        bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; addView(center); addView(close) }
        kbPanel = KeyboardPanel.build(this)
        airArea = TextView(this).apply {
            text = getString(R.string.touchpad_air_area); setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER; visibility = View.GONE
            setBackgroundColor(0x553949AB); contentDescription = "공중 마우스: 누르고 있는 동안 폰을 기울이면 커서가 움직여요"
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { if (pad.ready && !future.locked) { air.start(); v.setBackgroundColor(0x993949AB.toInt()); v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) } }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { air.stop(); v.setBackgroundColor(0x553949AB) }
                }
                true
            }
        }
        dial = DialMenuView(this).apply {
            host = object : DialMenuView.Host {
                override fun onKeys(keys: List<KeySpec>) { if (pad.ready) ScreenViewer.sendInput(keys.map { it.event() }) }
                override fun onOpen(className: String) {
                    setAir(false)
                    app.linkbridge.ui.DialNav.go(this@TouchpadActivity, main, className, this@TouchpadActivity.device)
                }
            }
            rightSide = prefs.getBoolean("lefty", false)
            setItems(buildDialItems())
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(pad, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(hint, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(status, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(airArea, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(200f).toInt(), Gravity.BOTTOM))
            addView(kbPanel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
            addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END))
            future.attach(this)
            wand.attach(this)
            addView(dial, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        applyBarSide()
        // 공중 마우스 영역은 화면 높이의 약 40%(가로에서는 더 낮게 보이도록 비율로 맞춘다).
        root.addOnLayoutChangeListener { _, _, t, _, b, _, ot, _, ob ->
            val h = ((b - t) * 0.4f).toInt()
            val lp = airArea.layoutParams
            if (lp.height != h && (b - t) != (ob - ot)) { lp.height = h; airArea.layoutParams = lp }
        }
        setContentView(root)
        hideBars()
        app.linkbridge.link.HandleOverlay.stop(this)
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            pad.addOnLayoutChangeListener { v, l, t, r, b, _, _, _, _ -> v.systemGestureExclusionRects = listOf(android.graphics.Rect(0, 0, r - l, b - t)) }
        }
        if (device == null || ScreenViewer.active) { duplicate = ScreenViewer.active; finish(); return }
        ScreenViewer.start(device, true, this, video = false)
    }

    private fun currentRotation(): Int = if (android.os.Build.VERSION.SDK_INT >= 30) (display?.rotation ?: 0)
        else @Suppress("DEPRECATION") windowManager.defaultDisplay.rotation

    /** 버튼 위치(왼손 모드): 켜면 [기능] 버튼이 오른쪽 가운데로 가고 위쪽 [✕ 종료]는 반대편(왼쪽 위)으로 간다. */
    private fun applyBarSide() {
        val fabRight = prefs.getBoolean("lefty", false)
        if (::dial.isInitialized) dial.rightSide = fabRight
        bar.layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or (if (fabRight) Gravity.START else Gravity.END))
            .apply { setMargins(dp(8f).toInt(), dp(8f).toInt(), dp(8f).toInt(), 0) }
    }

    /** 사용법 안내를 보였다가 [afterMs] 뒤에 서서히 지운다(터치해도 바로 사라지지 않는다). */
    private fun showHint(afterMs: Long) {
        hintFade?.let { main.removeCallbacks(it) }
        hint.animate().cancel()
        hint.alpha = 1f; hint.visibility = View.VISIBLE
        val r = Runnable { hint.animate().alpha(0f).setDuration(700).withEndAction { hint.visibility = View.GONE }.start() }
        hintFade = r
        main.postDelayed(r, afterMs)
    }

    /** 커서를 가운데로 + 폰 쪽 포인터 상태 초기화. */
    private fun centerCursor() {
        pad.resetPointer(); air.resetRemainder()
        if (pad.ready) ScreenViewer.sendInput(listOf(ScreenMessages.center()))
    }

    private fun cycleSpeed() {
        val i = (prefs.getInt("speed", 2) + 1) % speeds.size
        prefs.edit().putInt("speed", i).apply(); pad.gain = speeds[i]; air.gain = speeds[i]
    }

    /** 공중 마우스를 켜고 끈다. 끄면 센서도 반드시 푼다. */
    private fun setAir(on: Boolean) {
        airOn = on && air.available
        airArea.visibility = if (airOn) View.VISIBLE else View.GONE
        if (!airOn) air.stop()
        if (::dial.isInitialized) dial.refresh()
    }

    /**
     * 링(2단계): 구조는 [RingCatalog.build](시험 대상), 여기서는 이 화면의 동작만 연결한다. 키 입력·마우스 처리 코드는 그대로다.
     * 묶음 안은 눌러서 열 때마다 다시 읽는다(미래 터치를 켜면 세부 항목이 생긴다). 못 쓰는 항목은 빼지 않고 회색 + 이유.
     */
    private fun buildDialItems(): List<DialAction> {
        val host = object : AndroidRingHost(this, device) {
            override fun kbOn() = kbPanel.visibility == View.VISIBLE
            override fun toggleKb() { KeyboardPanel.toggle(kbPanel) }
            override fun scrollOn() = pad.scrollMode
            override fun toggleScroll() { pad.cancelDrag(); pad.scrollMode = !pad.scrollMode }
            override fun airOn() = this@TouchpadActivity.airOn
            override fun toggleAir() = setAir(!this@TouchpadActivity.airOn)
            override fun speedLabel() = "%.1f".format(speeds[prefs.getInt("speed", 2).coerceIn(0, speeds.size - 1)])
            override fun cycleSpeed() = this@TouchpadActivity.cycleSpeed()
            override fun centerCursor() = this@TouchpadActivity.centerCursor()
            override fun airInvertOn() = air.invertY
            override fun toggleAirInvert() { air.invertY = !air.invertY; prefs.edit().putBoolean("air_invert_y", air.invertY).apply() }
            override fun hapticOn() = pad.hapticOn
            override fun toggleHaptic() { pad.hapticOn = !pad.hapticOn; prefs.edit().putBoolean("haptic", pad.hapticOn).apply() }
            override fun rotate() = rotateScreen()
            override fun leftyOn() = prefs.getBoolean("lefty", false)
            override fun toggleLefty() { prefs.edit().putBoolean("lefty", !prefs.getBoolean("lefty", false)).apply(); applyBarSide() }
            override fun showHint() = this@TouchpadActivity.showHint(6000)
            override fun showLegend() = dial.showLegend()
            override fun quit() = ScreenViewer.stop()
            override fun openCards(page: String) = app.linkbridge.ui.DialNav.goIntent(this@TouchpadActivity, main, ControlCardsActivity.intent(this@TouchpadActivity, page)) { setAir(false) }
            override fun futureOn() = future.enabled
            override fun toggleFuture() = future.setEnabled(!future.enabled)
            override fun sensLabel() = future.sensitivity.toString()
            override fun cycleSens() = future.cycleSensitivity()
            override fun hasAccel() = future.hasAccel
            override fun tiltLabel() = future.tiltMode.label
            override fun tiltOn() = future.tiltMode != app.linkbridge.core.FtTiltMode.OFF
            override fun cycleTilt() = future.cycleTilt()
            override fun calibrate() = future.calibrate()
            override fun swipeLabel() = future.swipe3Label
            override fun cycleSwipe() = future.cycleSwipe3()
            override fun shakeLabel() = if (future.hasShakeSensor) future.shakeLabel else "센서없음"
            override fun cycleShake() { if (future.hasShakeSensor) future.cycleShake() else toast("이 폰에는 흔들림 센서가 없어요.") }
            override fun showFutureLegend() = future.showLegend()
            override fun wandReason() = wand.sensorReason
            override fun wandOn() = wand.wanted
            override fun toggleWand() = wand.setWanted(!wand.wanted)
            override fun wandModeLabel() = wand.modeLabel
            override fun cycleWandMode() = wand.cycleMode()
            override fun wandCalibrate() = wand.recenter()
            override fun wandAxisLabel() = wand.axisShort
            override fun cycleWandAxis() = wand.cycleAxis()
            override fun jarvisReason() = if (wand.voiceSupported) null else app.linkbridge.ui.DialModel.WHY_UNSUPPORTED
            override fun jarvisOn() = wand.jarvisOn
            override fun toggleJarvis() = wand.setJarvis(!wand.jarvisOn)
            override fun cameraSupported() = future.cameraSupported
            override fun cameraOn() = future.cameraOn
            override fun toggleCamera() = future.setCamera(!future.cameraOn)
        }
        return DialModel.resolve(RingCatalog.build(RingMode.PAD, host), RingEnvs.env(this, device, hasGyro = air.available))
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    /** 자비스 "확대": 홀로그램 화면의 확대 스캔으로 간다(세션을 끝낸 뒤 이동). */
    private fun openZoom(windowId: String) {
        val dev = device ?: return
        app.linkbridge.ui.DialNav.goIntent(this, main, HoloActivity.zoomIntent(this, dev, windowId)) { setAir(false) }
    }

    private fun rotateScreen() {
        val toLandscape = resources.configuration.orientation != android.content.res.Configuration.ORIENTATION_LANDSCAPE
        prefs.edit().putBoolean("landscape", toLandscape).apply()
        requestedOrientation = if (toLandscape) ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT
    }

    private fun hideBars() {
        if (android.os.Build.VERSION.SDK_INT >= 30) window.insetsController?.hide(WindowInsets.Type.systemBars())
        else @Suppress("DEPRECATION") run { window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (::future.isInitialized) future.onFocus(hasFocus)
        if (::wand.isInitialized) wand.onFocus(hasFocus)
        if (hasFocus) { hideBars(); pad.resetPointer(); air.resetRemainder() } // 돌아올 때 옛 이동 찌꺼기가 한꺼번에 나가지 않게
        else { pad.cancelDrag(); air.stop() } // 전화·알림창이 위에 뜨면 눌린 버튼을 놓고 센서를 푼다.
    }

    override fun onPause() {
        pad.cancelDrag(); air.stop(); future.onFocus(false); wand.onFocus(false)
        super.onPause()
    }

    override fun onAccepted(width: Int, height: Int, controlGranted: Boolean) {
        if (!controlGranted) {
            Toast.makeText(this, R.string.touchpad_no_control, Toast.LENGTH_LONG).show()
            ScreenViewer.stop(); return
        }
        status.visibility = View.GONE
        showHint(3000)
        pad.ready = true
        wand.refresh()
    }

    override fun onFrame(bmp: Bitmap) {} // 영상은 오지 않는다.

    override fun onEnded(reason: String) {
        if (ended) return
        ended = true
        pad.ready = false
        air.stop(); future.release(); wand.release()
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
        air.stop(); future.release(); wand.release()
        if (!ended && !duplicate) { pad.cancelDrag(); ScreenViewer.stop() }
    }

    override fun onDestroy() {
        hintFade?.let { main.removeCallbacks(it) }
        future.release(); wand.release()
        if (!duplicate) {
            air.stop()
            ScreenViewer.detach(this)
            // 다른 기능 화면으로 이동 중이면(새 세션이 이미 시작됐으면) 손잡이를 다시 띄우지 않는다.
            if (!ScreenViewer.active) app.linkbridge.link.HandleOverlay.sync(this)
        }
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        future.onPermissionResult(requestCode, grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED)
        wand.onPermissionResult(requestCode, grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() { if (!dial.handleBack()) ScreenViewer.stop() }

    /** 터치패드. 손가락 움직임을 상대 이동으로 바꿔 8ms 간격으로 묶어 보낸다. */
    private class PadView(ctx: Context) : View(ctx) {
        var gain = 1.0f
        var ready = false
        /** 켜면 한 손가락 밀기가 커서 이동 대신 스크롤이 된다(길게 눌러 끌기는 꺼진다). */
        var scrollMode = false
        var hapticOn = true
        /** 미래 터치: 모든 터치를 먼저 받아 보는 곳, 잠금(포인터 멈춤) 판정, 두 손가락 스크롤 억제 판정. */
        var touchHook: ((MotionEvent) -> Unit)? = null
        var frozen: () -> Boolean = { false }
        var suppressTwo: () -> Boolean = { false }
        private var oneAcc = 0f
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
                tap(HapticFeedbackConstants.LONG_PRESS)
            }
        }

        private fun tap(kind: Int) { if (hapticOn) performHapticFeedback(kind) }

        /** 스크롤 모드면 위아래 움직임을 휠로, 아니면 커서 이동. */
        private fun moveOrScroll(x: Float, y: Float) {
            if (!scrollMode) { move(x, y); return }
            oneAcc += y - lastY; lastX = x; lastY = y
            val n = (oneAcc / scrollStep).toInt()
            if (n != 0) { oneAcc -= n * scrollStep; send(ScreenMessages.wheel(n)) }
        }

        private fun send(e: app.linkbridge.core.Json.Obj) { if (ready) ScreenViewer.sendInput(listOf(e)) }

        /** 화면에 돌아오거나 [가운데]를 누를 때: 모인 이동·남은 소수·진행 중이던 제스처를 모두 버린다. */
        fun resetPointer() {
            cancelDrag()
            pendX = 0f; pendY = 0f; remX = 0f; remY = 0f; oneAcc = 0f; scrollAcc = 0f; mode = M.IDLE
        }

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
            touchHook?.invoke(e)
            if (frozen()) { cancelDrag(); mode = if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) M.IDLE else M.IGNORE; return true }
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (e.getTouchMajor(0) > palm) { mode = M.IGNORE; return true }
                    mode = M.ONE; downX = e.x; downY = e.y; lastX = e.x; lastY = e.y; downAt = e.eventTime
                    pendX = 0f; pendY = 0f; remX = 0f; remY = 0f
                    oneAcc = 0f
                    if (!scrollMode) main.postDelayed(longPress, 380)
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
                                // 탭 판정 거리(slop)만큼 움직인 지점부터 따라간다: 그 거리를 한꺼번에 곱해 보내면 움직임을 시작할 때 커서가 튄다.
                                main.removeCallbacks(longPress); downAt = 0L
                                lastX = e.x; lastY = e.y
                            }
                        } else moveOrScroll(e.x, e.y)
                    }
                    M.DRAG -> move(e.x, e.y)
                    M.TWO -> if (e.pointerCount >= 2) {
                        val a = (e.getY(0) + e.getY(1)) / 2f
                        scrollAcc += a - avgY; avgY = a
                        if (abs(a - twoStartAvgY) > slop) twoMoved = true
                        val n = if (suppressTwo()) 0 else (scrollAcc / scrollStep).toInt()
                        if (n != 0) { scrollAcc -= n * scrollStep; send(ScreenMessages.wheel(n)) }
                    }
                    else -> {}
                }
                MotionEvent.ACTION_POINTER_UP -> if (mode == M.TWO) {
                    if (!twoMoved && e.eventTime - twoAt < 300 && !suppressTwo()) { send(ScreenMessages.btn('r', "click")); tap(HapticFeedbackConstants.KEYBOARD_TAP) }
                    mode = M.IGNORE
                }
                MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(longPress)
                    when (mode) {
                        M.ONE -> {
                            flushMove(true)
                            // 거의 안 움직이고 짧게 눌렀다 뗐으면 클릭.
                            if (downAt != 0L && e.eventTime - downAt < 300 && hypot(e.x - downX, e.y - downY) <= slop) {
                                send(ScreenMessages.btn('l', "click")); tap(HapticFeedbackConstants.KEYBOARD_TAP)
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
