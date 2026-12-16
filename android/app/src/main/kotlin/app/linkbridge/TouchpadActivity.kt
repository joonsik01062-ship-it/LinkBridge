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
    private var futureWasOn = false
    private var device: String? = null

    /** 노트북이 그 기능을 알릴 때만 다이얼에 보인다(지원 안 하는 노트북에서 세션만 끊기는 것 방지). */
    private fun peerSupports(className: String): Boolean {
        val need = when {
            className.endsWith("LayoutActivity") -> "layout"
            className.endsWith("WebControlActivity") -> "web"
            className.endsWith("CmdActivity") -> "cmd"
            else -> return true
        }
        val d = device ?: return false
        return app.linkbridge.link.LinkRuntime.peerFeatures(d)?.contains(need) == true
    }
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
            if (::dial.isInitialized) { if (future.enabled != futureWasOn) { futureWasOn = future.enabled; dial.setItems(buildDialItems()) } else dial.refresh() }
        }.apply { hapticOn = pad.hapticOn }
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

    private fun buildDialItems(): List<DialAction> {
        fun keys(id: String, label: String, desc: String, vararg k: KeySpec) = DialAction.Keys(id, label, desc, k.toList())
        // 자주 쓰는 순서: 입력·편집 키 → 스크롤·공중 마우스 → 다른 기능 → 설정 → 도움말·연결 끊기.
        val all = listOf(
            DialAction.Toggle("kb", { "키보드" }, "키보드·글자 입력 패널", { kbPanel.visibility == View.VISIBLE }, { KeyboardPanel.toggle(kbPanel) }, keepOpen = false),
            keys("copy", "복사", "복사 (Ctrl+C)", KeySpec("c", listOf("ctrl"))),
            keys("paste", "붙여\n넣기", "붙여넣기 (Ctrl+V)", KeySpec("v", listOf("ctrl"))),
            keys("cut", "잘라\n내기", "잘라내기 (Ctrl+X)", KeySpec("x", listOf("ctrl"))),
            keys("undo", "실행\n취소", "실행 취소 (Ctrl+Z)", KeySpec("z", listOf("ctrl"))),
            keys("all", "전체\n선택", "전체 선택 (Ctrl+A)", KeySpec("a", listOf("ctrl"))),
            keys("esc", "Esc", "뒤로·취소 (Esc 키)", KeySpec("Escape")),
            DialAction.Toggle("scroll", { "스크롤\n모드" }, "스크롤 모드: 한 손가락으로 끌면 스크롤", { pad.scrollMode }, { pad.cancelDrag(); pad.scrollMode = !pad.scrollMode }),
            DialAction.Toggle(DialModel.ID_AIR, { "공중\n마우스" }, "공중 마우스: 켜면 아래에 기울이기 영역이 생겨요", { airOn }, { setAir(!airOn) }),
            *futureItems(),
            DialAction.Open("layout", "화면\n나누기", "화면 나누기로 이동", "app.linkbridge.LayoutActivity"),
            DialAction.Open("web", "웹\n조작", "웹 조작으로 이동", "app.linkbridge.WebControlActivity"),
            DialAction.Open("cmd", "글·명령", "글과 명령 실행으로 이동", "app.linkbridge.CmdActivity"),
            DialAction.Run("center", "커서\n가운데", "커서를 노트북 화면 가운데로 옮기고 포인터 상태 초기화") { centerCursor() },
            DialAction.Toggle("air_inv", { "공중 상하\n반전" }, "공중 마우스 위아래 방향 뒤집기 (가로로 쓸 때 반대로 움직이면 켜세요)", { air.invertY }, { air.invertY = !air.invertY; prefs.edit().putBoolean("air_invert_y", air.invertY).apply() }),
            DialAction.Toggle("speed", { "속도\n×" + "%.1f".format(speeds[prefs.getInt("speed", 2).coerceIn(0, speeds.size - 1)]) }, "커서 속도 바꾸기", { false }, { cycleSpeed() }),
            DialAction.Toggle("rotate", { "화면\n돌리기" }, "화면 가로·세로 바꾸기", { false }, { rotateScreen() }, keepOpen = false),
            DialAction.Toggle("lefty", { "버튼\n위치" }, "버튼 위치: 켜면 [기능] 버튼이 오른쪽(왼손용), 끄면 왼쪽", { prefs.getBoolean("lefty", false) }, { prefs.edit().putBoolean("lefty", !prefs.getBoolean("lefty", false)).apply(); applyBarSide() }, keepOpen = false),
            DialAction.Toggle("haptic", { "클릭\n진동" }, "클릭할 때 진동", { pad.hapticOn }, { pad.hapticOn = !pad.hapticOn; prefs.edit().putBoolean("haptic", pad.hapticOn).apply() }),
            DialAction.Run("help", "도움말", "사용법 안내 다시 보기") { showHint(6000) },
            DialAction.Run("quit", "조종\n끝내기", "조종 화면 끝내기 (노트북과의 연결은 그대로예요)") { ScreenViewer.stop() },
        )
        return DialModel.filter(all, { DialMenuView.canOpen(this, it) && peerSupports(it) }, hasGyro = air.available)
    }

    /** 미래 터치 항목: [미래 터치] 켜기·끄기는 늘 보이고, 나머지는 켜져 있을 때만 보인다(켜기 전에는 할 일이 없으므로). */
    private fun futureItems(): Array<DialAction> {
        val l = ArrayList<DialAction>()
        l += DialAction.Toggle("future", { "미래\n터치" }, "미래 터치 모드: 여러 손가락 제스처·기울기·흔들기. 켜면 잠금 상태로 시작해요", { future.enabled }, { future.setEnabled(!future.enabled) }, keepOpen = false)
        if (future.enabled) {
            l += DialAction.Toggle("ft_sens", { "민감도\n" + future.sensitivity }, "미래 터치 민감도 바꾸기 (1~5)", { false }, { future.cycleSensitivity() })
            if (future.hasAccel) {
                l += DialAction.Toggle("ft_tilt", { "기울기\n" + future.tiltMode.label }, "기울기로 스크롤 또는 커서 (끔·스크롤·커서 순서로 바뀜)", { future.tiltMode != app.linkbridge.core.FtTiltMode.OFF }, { future.cycleTilt() })
                if (future.tiltMode != app.linkbridge.core.FtTiltMode.OFF) l += DialAction.Run("ft_cal", "기울기\n맞추기", "지금 폰 자세를 기울기의 기준으로 맞추기") { future.calibrate() }
            }
            l += DialAction.Run("ft_legend", "제스처\n도움말", "미래 터치 제스처 목록 보기") { future.showLegend() }
            if (future.cameraSupported) l += DialAction.Toggle("ft_cam", { "카메라\n손짓" }, "카메라 손 움직임(간이, 손가락 인식 아님): 켜면 안내가 나와요", { future.cameraOn }, { future.setCamera(!future.cameraOn) }, keepOpen = false)
        }
        return l.toTypedArray()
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
        if (hasFocus) { hideBars(); pad.resetPointer(); air.resetRemainder() } // 돌아올 때 옛 이동 찌꺼기가 한꺼번에 나가지 않게
        else { pad.cancelDrag(); air.stop() } // 전화·알림창이 위에 뜨면 눌린 버튼을 놓고 센서를 푼다.
    }

    override fun onPause() {
        pad.cancelDrag(); air.stop(); future.onFocus(false)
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
    }

    override fun onFrame(bmp: Bitmap) {} // 영상은 오지 않는다.

    override fun onEnded(reason: String) {
        if (ended) return
        ended = true
        pad.ready = false
        air.stop(); future.release()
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
        air.stop(); future.release()
        if (!ended && !duplicate) { pad.cancelDrag(); ScreenViewer.stop() }
    }

    override fun onDestroy() {
        hintFade?.let { main.removeCallbacks(it) }
        future.release()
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
