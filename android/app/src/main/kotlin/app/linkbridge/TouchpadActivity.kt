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
 * 세로가 기본이고 [↻] 버튼으로 가로와 바꾼다. 화면을 떠나면(홈·다른 앱·전화) 눌린 버튼을 놓고, [app.linkbridge.core.ScreenGrace.GRACE_MS] 안에 안 돌아오면 끝낸다.
 * 연결이 끊기면 화면을 둔 채 다시 잇는다([app.linkbridge.ui.ResumeDriver]).
 */
class TouchpadActivity : Activity(), ScreenViewer.Listener {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var pad: PadView
    private lateinit var status: TextView
    private lateinit var hint: TextView
    private var hintFade: Runnable? = null
    private lateinit var dial: DialMenuView
    private lateinit var ringHost: app.linkbridge.ui.RingHost
    private lateinit var kbPanel: LinearLayout
    private lateinit var airArea: TextView
    private lateinit var bar: LinearLayout
    private lateinit var air: AirMouse
    private var airOn = false
    private lateinit var future: app.linkbridge.ui.FutureTouch
    /** 허공 지휘봉·자비스 음성(새 파일 ui/future/AirWand.kt). 미래 터치의 잠금 규칙을 그대로 따른다. */
    private lateinit var wand: app.linkbridge.ui.future.AirWand
    private var futureWasOn = false
    private var pointerHub: app.linkbridge.ui.future.PointerHub? = null
    private var device: String? = null
    /** 손가락이 터치패드를 만지는 동안은 센서·카메라·지휘봉·공중 마우스가 커서를 양보한다. */
    private val fingerYield = app.linkbridge.core.FingerYield()
    private fun cursorBlocked() = fingerYield.blocked(SystemClock.uptimeMillis())
    /** 켜 둔 커서 기능을 크게 알리고 한 번에 끄는 줄. */
    private lateinit var moverBar: LinearLayout
    private lateinit var moverText: TextView

    /** 폰 움직임을 지금 이 화면의 기능이 쓰는 중(휙·눕히기 판정을 쉰다). */
    fun motionBusy() = airOn || (::wand.isInitialized && wand.wanted) || (::future.isInitialized && future.cameraOn)
    fun cameraBusy() = ::future.isInitialized && future.cameraOn

    private var ended = false
    private var duplicate = false
    /** 감도 단계(0.5~4.0, 정밀~빠름): 느린 손놀림은 이 값 그대로 1:1에 가깝고, 빠른 손놀림만 [app.linkbridge.core.PadMotion] 곡선으로 더 간다. */
    private val speeds = app.linkbridge.core.PadMotion.SPEEDS
    /** 저장된 감도 단계(새 단계표라 키를 새로 쓴다; 옛 `speed` 값은 읽지 않는다). */
    private fun speedIdx() = prefs.getInt("speed2", app.linkbridge.core.PadMotion.DEFAULT_SPEED).coerceIn(0, speeds.size - 1)
    /** 손가락 커서 배율(저장한 적이 없으면 [app.linkbridge.core.PadMotion.DEFAULT_GAIN]). */
    private fun fingerGain() = app.linkbridge.core.PadMotion.gainFor(if (prefs.contains("speed2")) speedIdx() else null)
    /**
     * 공중 마우스(미래 · 센서) 감도 단계. 손가락 커서 속도(`speed2`)와 따로 저장한다(키 `air_speed2`).
     * 처음 한 번만 옛 값을 가져온다: 이전에는 둘이 같은 값이었으므로 `air_speed2` 가 아직 없으면 `speed2` 를 복사해 쓰던 감도를 그대로 이어 간다.
     */
    private fun airSpeedIdx(): Int {
        if (!prefs.contains("air_speed2")) prefs.edit().putInt("air_speed2", speedIdx()).apply()
        return prefs.getInt("air_speed2", app.linkbridge.core.PadMotion.DEFAULT_SPEED).coerceIn(0, speeds.size - 1)
    }
    private val prefs by lazy { getSharedPreferences("touchpad", Context.MODE_PRIVATE) }

    /** 다른 화면으로 가기 직전: 지금 미래 터치가 켜져 있었는지 기록한다(돌아오면 꺼졌다고 알린다). */
    private fun markLeaving() {
        app.linkbridge.ui.DialReturn.futureWasOn = future.enabled
        // 끊긴 동안에는 끝날 세션이 없어 종료 알림이 오지 않는다: 여기서 닫는다.
        if (resume?.down == true) { ended = true; resume?.cancel(); finish() }
    }
    /** 세션을 정말 끝낼 때: 낡은 값이 다음에 '꺼졌어요'로 잘못 보이지 않게 지운다. */
    private fun endSession() {
        app.linkbridge.ui.DialReturn.futureWasOn = false
        val mine = resume?.ownsSession != false
        ended = true; resume?.cancel()
        if (::pad.isInitialized) { pad.cancelDrag(); pad.ready = false } // 끌던 버튼은 끝내기 전에 놓는다
        if (mine) ScreenViewer.stop()
        finish()
    }
    private var resume: app.linkbridge.ui.ResumeDriver? = null
    /** 커서를 움직이는 센서·카메라를 끄고 미래 터치를 잠근다(저장한 설정은 그대로). 떠났다 오거나 다시 연결되면 직접 켜야 한다. */
    private fun holdSensors() { setAir(false); wand.pause(); future.holdLocked(); updateMovers() }
    private var accepted = false
    private var backToast: Toast? = null
    /** '눕히면 마우스'로 열렸을 때만: 세우면 이 화면을 닫아 미래 도구 화면으로 돌아간다. */
    private var flip: app.linkbridge.ui.future.FlipBack? = null

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val device = intent.getStringExtra(EXTRA_DEVICE)
        this.device = device
        requestedOrientation = if (prefs.getBoolean("landscape", false)) ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT
        pad = PadView(this).apply { gain = fingerGain(); hapticOn = prefs.getBoolean("haptic", true) }
        future = app.linkbridge.ui.FutureTouch(this, prefs, { currentRotation() }, { ev -> if (pad.ready) { if (::wand.isInitialized) wand.manualUse(); ScreenViewer.sendInput(ev) } }) {
            if (::dial.isInitialized) { futureWasOn = future.enabled; dial.refresh() } // 묶음 안 항목은 refresh 가 다시 읽는다
            if (::wand.isInitialized) wand.refresh() // 잠금이 바뀌면 지휘봉 센서도 같이 켜고 푼다
            updateMovers()
        }.apply { hapticOn = pad.hapticOn }
        wand = app.linkbridge.ui.future.AirWand(this, prefs, device, { pad.ready && future.enabled && !future.locked },
            { ev -> if (pad.ready) ScreenViewer.sendInput(ev) }, { if (::dial.isInitialized) dial.refresh(); updateMovers() }) { id -> openZoom(id) }
        wand.fingerBlocked = { cursorBlocked() }
        future.fingerBlocked = { cursorBlocked() }
        // 커서 소유자: 지휘봉·카메라 허공 포인터·기울기 커서·공중 마우스는 하나만 켜진다(새로 켜면 먼저 켠 것을 끄고 이유 토스트)
        pointerHub = app.linkbridge.ui.future.PointerHub(this).also { h ->
            future.hub = h; wand.hub = h
            h.offHandlers[app.linkbridge.core.PointerKind.WAND] = { wand.setWanted(false) }
            h.offHandlers[app.linkbridge.core.PointerKind.HAND] = { future.setCamera(false) }
            h.offHandlers[app.linkbridge.core.PointerKind.TILT] = { future.setTiltOff() }
            h.offHandlers[app.linkbridge.core.PointerKind.AIR_MOUSE] = { setAir(false) }
        }
        wand.onUse = { future.keepAlive() }
        wand.makeReady = { future.ready() }
        wand.holdForDialog = { future.holdForDialog() }
        wand.holdForSpeech = { future.holdForSpeech() }
        wand.dialogClosed = { future.speechClosed() }
        pad.touchHook = { e -> future.onPadTouch(e) }
        pad.suppressTwo = { future.suppressTwoFinger }
        pad.onManual = { wand.manualUse() }
        pad.onFinger = { down ->
            if (down) { fingerYield.fingerDown(); future.onFingerDown() } else fingerYield.fingerUp(SystemClock.uptimeMillis())
            wand.manualUse() // 손을 뗀 직후 지휘봉이 커서를 겨눈 곳으로 되끌지 않게
        }
        air = AirMouse(this, { currentRotation() }) { dx, dy -> if (pad.ready && !cursorBlocked()) { wand.manualUse(); ScreenViewer.sendInput(listOf(ScreenMessages.rel(dx, dy))) } }
        air.gain = speeds[airSpeedIdx()]
        air.invertY = prefs.getBoolean("air_invert_y", false)
        status = TextView(this).apply { setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER; text = getString(R.string.touchpad_connecting); setPadding(dp(24f).toInt(), 0, dp(24f).toInt(), 0) }
        hint = TextView(this).apply {
            setTextColor(0xCCFFFFFF.toInt()); textSize = 15f; gravity = Gravity.CENTER; text = getString(R.string.touchpad_hint); visibility = View.GONE
            setAutoSizeTextTypeUniformWithConfiguration(9, 15, 1, android.util.TypedValue.COMPLEX_UNIT_SP) // 가로·큰 글꼴에서도 다 보이게
            setPadding(dp(32f).toInt(), 0, dp(32f).toInt(), 0)
        }
        // [가운데]: 노트북 커서를 화면 가운데로 옮기고 포인터 상태(눌린 버튼·남은 이동)를 초기화한다. 커서를 잃었을 때 쓴다.
        val center = Button(this).apply {
            text = "⌖ 가운데"; isAllCaps = false; alpha = 0.7f; minimumHeight = dp(48f).toInt(); minimumWidth = dp(48f).toInt()
            contentDescription = "커서를 노트북 화면 가운데로 옮기고 포인터 상태 초기화"
            setOnClickListener { centerCursor() }
        }
        bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; addView(center) }
        ImmersiveBars.fitKeyboard(window)
        kbPanel = KeyboardPanel.build(this)
        airArea = TextView(this).apply {
            text = getString(R.string.touchpad_air_area); setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER; visibility = View.GONE
            setBackgroundColor(0x553949AB); contentDescription = "공중 마우스: 누르고 있는 동안 폰을 기울이면 커서가 움직여요"
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { if (pad.ready) { air.start(); v.setBackgroundColor(0x993949AB.toInt()); v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) } }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { air.stop(); v.setBackgroundColor(0x553949AB) }
                }
                true
            }
        }
        dial = DialMenuView(this).apply {
            host = object : DialMenuView.Host {
                override fun onKeys(keys: List<KeySpec>) {
                    // 연결 전·조작 권한 없음이면 보내지지 않는다: 아무 반응 없이 넘기지 말고 이유를 알린다.
                    if (!pad.ready || !ScreenViewer.controlGranted) { toast("아직 연결 중이거나 조작이 허용되지 않아 키를 보내지 못했어요."); return }
                    ScreenViewer.sendInput(keys.map { it.event() })
                    Toast.makeText(this@TouchpadActivity, "보냄: " + keys.joinToString(" ") { k -> (k.mods + k.key).joinToString("+") }, Toast.LENGTH_SHORT).show()
                }
                override fun onOpen(className: String) {
                    setAir(false)
                    markLeaving()
                    app.linkbridge.ui.DialNav.go(this@TouchpadActivity, main, className, this@TouchpadActivity.device)
                }
            }
            rightSide = prefs.getBoolean("lefty", false)
            // 링을 열 때 눌려 있던 끌기(마우스 버튼)·공중 마우스를 놓는다: 링이 열려 있는 동안 커서·클릭이 새지 않게.
            onOpenChanged = { opened -> fingerYield.menuOpen = opened; if (opened) { pad.cancelDrag(); air.stop() } }
            onActivity = { future.keepAlive() }
            setItems(buildDialItems(), RingCatalog.exit(ringHost))
        }
        moverText = TextView(this).apply { setTextColor(Color.WHITE); textSize = 17f; setTypeface(typeface, android.graphics.Typeface.BOLD) }
        moverBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE
            setBackgroundColor(0xF2E65100.toInt()); setPadding(dp(12f).toInt(), dp(8f).toInt(), dp(8f).toInt(), dp(8f).toInt())
            addView(moverText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(Button(this@TouchpadActivity).apply { text = "모두 끄기"; textSize = 17f; minimumHeight = dp(56f).toInt(); setOnClickListener { stopAllMovers() } })
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(pad, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(hint, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(status, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(app.linkbridge.ui.RttBadge(this@TouchpadActivity), FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(14f).toInt() })
            addView(airArea, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(200f).toInt(), Gravity.BOTTOM))
            addView(kbPanel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
            addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END))
            future.attach(this)
            wand.attach(this)
            addView(moverBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP).apply { setMargins(dp(8f).toInt(), dp(64f).toInt(), dp(8f).toInt(), 0) })
            if (intent.getBooleanExtra(app.linkbridge.ui.future.FxController.EXTRA_AUTO_FLIP, false)) {
                flip = app.linkbridge.ui.future.FlipBack(this@TouchpadActivity, { airOn || wand.wanted || future.cameraOn }) { endSession(); finish() }.also { it.attach(this) }
            }
            addView(dial, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            if (device != null) {
                val d = app.linkbridge.ui.ResumeDriver(this@TouchpadActivity, device, { ScreenViewer.start(device, true, this@TouchpadActivity, video = false) }) { endSession() }
                resume = d
                addView(d.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { setMargins(dp(16f).toInt(), dp(72f).toInt(), dp(16f).toInt(), 0) })
            }
            // 맨 위: 링·키보드가 열려 있어도, 연결 중에도 한 번에 나간다. 다른 손가락이 끌기 중이면 무시한다.
            addView(app.linkbridge.ui.ExitViews.button(this@TouchpadActivity) { if (!pad.isDragging) endSession() },
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply { setMargins(dp(8f).toInt(), dp(8f).toInt(), 0, 0) })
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
        // 돌아오기 인텐트인데 이 화면이 새로 만들어졌다 = 핸드폰 마우스 세션이 주인 없이 남았다: 끝낸다.
        if (device == null && ScreenViewer.active && !ScreenViewer.videoSession) { ScreenViewer.stop(); finish(); return }
        if (device == null || ScreenViewer.active) { duplicate = ScreenViewer.active; finish(); return }
        ScreenViewer.start(device, true, this, video = false)
    }

    private fun currentRotation(): Int = if (android.os.Build.VERSION.SDK_INT >= 30) (display?.rotation ?: 0)
        else @Suppress("DEPRECATION") windowManager.defaultDisplay.rotation

    /** 버튼 위치(왼손 모드): 켜면 [기능] 버튼이 오른쪽 가운데로 간다. 위쪽은 왼쪽 [← 나가기], 오른쪽 [⌖ 가운데]로 늘 같다. */
    private fun applyBarSide() {
        if (::dial.isInitialized) dial.rightSide = prefs.getBoolean("lefty", false)
        bar.layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END)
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
        if (pad.ready && ScreenViewer.controlGranted) ScreenViewer.sendInput(listOf(ScreenMessages.center())) else toast("아직 연결 중이라 커서를 옮기지 못했어요.")
    }

    private fun cycleSpeed() {
        val i = (speedIdx() + 1) % speeds.size
        prefs.edit().putInt("speed2", i).apply(); pad.gain = speeds[i] // 공중 마우스 감도는 건드리지 않는다([cycleAirSpeed])
    }

    private fun cycleAirSpeed() {
        val i = (airSpeedIdx() + 1) % speeds.size
        prefs.edit().putInt("air_speed2", i).apply(); air.gain = speeds[i]
    }

    /** 공중 마우스를 켜고 끈다. 끄면 센서도 반드시 푼다. */
    private fun setAir(on: Boolean) {
        airOn = on && air.available
        if (airOn) pointerHub?.claim(app.linkbridge.core.PointerKind.AIR_MOUSE) else pointerHub?.release(app.linkbridge.core.PointerKind.AIR_MOUSE)
        airArea.visibility = if (airOn) View.VISIBLE else View.GONE
        if (!airOn) air.stop()
        if (::dial.isInitialized) dial.refresh()
        updateMovers()
    }

    private fun updateMovers() {
        if (!::moverBar.isInitialized) return
        val on = app.linkbridge.core.CursorMovers.active(
            wand = wand.wanted, hand = future.cameraWanted,
            tilt = future.enabled && future.tiltMode == app.linkbridge.core.FtTiltMode.CURSOR, airMouse = airOn,
        )
        moverBar.visibility = if (on.isEmpty()) View.GONE else View.VISIBLE
        if (on.isNotEmpty()) moverText.text = app.linkbridge.core.CursorMovers.label(on)
    }

    /** 커서를 움직이는 기능을 한 번에 끈다(손가락 터치패드만 남는다). 저장된 켜짐 값도 끈다. */
    private fun stopAllMovers() {
        setAir(false)
        wand.setWanted(false)
        future.setCamera(false)
        if (future.tiltMode == app.linkbridge.core.FtTiltMode.CURSOR) future.setTiltOff()
        updateMovers()
        toast("커서 기능을 모두 껐어요. 손가락으로만 움직여요.")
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
            override fun speedLabel() = "%.1f".format(fingerGain())
            override fun cycleSpeed() = this@TouchpadActivity.cycleSpeed()
            override fun airSpeedLabel() = "%.1f".format(speeds[airSpeedIdx()])
            override fun cycleAirSpeed() = this@TouchpadActivity.cycleAirSpeed()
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
            override fun quit() = endSession()
            override fun openCards(page: String) { markLeaving(); app.linkbridge.ui.DialNav.goIntent(this@TouchpadActivity, main, ControlCardsActivity.intent(this@TouchpadActivity, page), { setAir(false) }, device = this@TouchpadActivity.device) }
            override fun openFx(page: String) { val d = this@TouchpadActivity.device ?: return; markLeaving(); app.linkbridge.ui.DialNav.goIntent(this@TouchpadActivity, main, app.linkbridge.ui.future.FxActivity.intent(this@TouchpadActivity, d, page), { setAir(false) }, device = d) }
            override fun futureOn() = future.enabled
            override fun toggleFuture() { if (future.enabled) future.setEnabled(false) else future.ready() }
            override fun sensLabel() = future.sensitivity.toString()
            override fun cycleSens() = future.cycleSensitivity()
            override fun hasAccel() = future.hasAccel
            override fun tiltLabel() = future.tiltMode.label
            override fun tiltOn() = future.tiltMode != app.linkbridge.core.FtTiltMode.OFF
            override fun cycleTilt() { future.ready(); future.cycleTilt() }
            override fun calibrate() { future.ready(); future.calibrate() }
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
            override fun startPresent() { future.ready(); wand.startPresent() }
            override fun wandCalibrate() = wand.recenter()
            override fun wandAxisLabel() = wand.axisShort
            override fun cycleWandAxis() = wand.cycleAxis()
            override fun jarvisReason() = when {
                !wand.voiceSupported -> app.linkbridge.ui.DialModel.WHY_UNSUPPORTED
                this@TouchpadActivity.device?.let { app.linkbridge.link.LinkRuntime.peerPlatform(it) } == app.linkbridge.core.Platform.MACOS -> app.linkbridge.ui.DialModel.WHY_WINDOWS_ONLY
                else -> null
            }
            override fun jarvisOn() = wand.jarvisOn
            override fun toggleJarvis() { if (!wand.jarvisOn) future.ready(); wand.setJarvis(!wand.jarvisOn) }
            override fun cameraSupported() = future.cameraSupported
            override fun cameraOn() = future.cameraOn
            override fun toggleCamera() = future.setCamera(!future.cameraOn)
            override fun showAirSettings() = future.showAirSettings()
        }
        ringHost = host
        return DialModel.resolve(RingCatalog.build(RingMode.PAD, host), RingEnvs.env(this, device, hasGyro = air.available))
    }

    private fun toast(s: String) = app.linkbridge.ui.Notice.show(this, s)

    /** 자비스 "확대": 홀로그램 화면의 확대 스캔으로 간다(세션을 끝낸 뒤 이동). */
    private fun openZoom(windowId: String) {
        val dev = device ?: return
        markLeaving()
        app.linkbridge.ui.DialNav.goIntent(this, main, HoloActivity.zoomIntent(this, dev, windowId), { setAir(false) }, device = dev)
    }

    private fun rotateScreen() {
        val toLandscape = resources.configuration.orientation != android.content.res.Configuration.ORIENTATION_LANDSCAPE
        prefs.edit().putBoolean("landscape", toLandscape).apply()
        requestedOrientation = if (toLandscape) ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT
    }

    private fun hideBars() = ImmersiveBars.apply(window)

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (::future.isInitialized) future.onFocus(hasFocus)
        if (::wand.isInitialized) wand.onFocus(hasFocus)
        if (hasFocus) { hideBars(); pad.resetPointer(); air.resetRemainder() } // 돌아올 때 옛 이동 찌꺼기가 한꺼번에 나가지 않게
        else { pad.cancelDrag(); air.stop() } // 전화·알림창이 위에 뜨면 눌린 버튼을 놓고 센서를 푼다.
    }

    private val wifiLock by lazy { app.linkbridge.link.LinkWifiLock(this, "linkbridge:touchpad") }

    override fun onStart() {
        super.onStart()
        main.removeCallbacks(voiceAbandoned); main.removeCallbacks(graceEnd)
        wifiLock.acquire(); app.linkbridge.link.RefreshRequest.apply(this)
        if (!duplicate) { ScreenViewer.inputHeld = false; resume?.setVisible(true) }
    }

    override fun onResume() { super.onResume(); flip?.start() }

    override fun onPause() {
        flip?.stop()
        pad.cancelDrag(); air.stop(); future.onFocus(false); wand.onFocus(false)
        super.onPause()
    }

    override fun onAccepted(width: Int, height: Int, controlGranted: Boolean) {
        if (!controlGranted) {
            Toast.makeText(this, R.string.touchpad_no_control, Toast.LENGTH_LONG).show()
            ScreenViewer.stop(); return
        }
        val resumed = resume?.live() == true
        accepted = true
        status.visibility = View.GONE
        // 다시 이어진 세션은 손가락 터치패드만 바로 쓴다. 센서·카메라는 잠근 채 두고 저절로 되살리지 않는다.
        if (resumed) { holdSensors(); pad.resetPointer(); pad.ready = true; return }
        pad.ready = true
        // 지난번에 켜 둔 미래 터치·카메라를 되살린다(이 화면에 있을 때만 동작). 가리키기는 커서를 폰이 겨눈 곳으로 계속 끌고 가므로 저절로 켜지 않는다.
        future.restore()
        intent.getStringExtra(EXTRA_FUTURE)?.let { which -> // 도구 탭의 미래 줄에서 왔다: 안내만 하지 않고 켠 채로 연다
            intent.removeExtra(EXTRA_FUTURE)
            future.ready(); dial.openGroup(if (which == "future_air") "g_future_air" else "g_future")
        }
        wand.refresh()
        updateMovers()
        // 링 이동에서 돌아온 경우(복귀 안내 토스트가 뜨는 경우)에는 사용법 겹침 안내를 짧게/건너뛴다: 두 안내가 겹쳐 읽히지 않게.
        val returned = intent.getBooleanExtra(app.linkbridge.ui.DialReturn.EXTRA_RETURNED, false)
        val offNotice = app.linkbridge.ui.DialReturn.futureOffNotice(returned, future.enabled)
        if (offNotice) toast(getString(R.string.touchpad_future_off_notice))
        else if (!returned) showHint(if (prefs.getBoolean("hint_seen", false)) 4500 else 9000)
        prefs.edit().putBoolean("hint_seen", true).apply()
    }

    override fun onFrame(bmp: Bitmap) {} // 영상은 오지 않는다.

    override fun onEnded(reason: String) {
        if (ended) return
        pad.ready = false; accepted = false
        pad.cancelDrag(); holdSensors(); backConfirm.reset()
        if (resume?.lost(reason) == true) { status.visibility = View.GONE; return }
        ended = true
        future.release(); wand.release()
        val msg = when (reason) {
            "user" -> null
            "busy" -> R.string.screen_end_busy
            "disabled" -> R.string.screen_end_disabled
            "unsupported" -> R.string.screen_end_unsupported
            "timeout" -> R.string.screen_end_timeout
            "send_failed" -> R.string.screen_end_send
            "bg_grace" -> R.string.session_bg_ended
            else -> R.string.touchpad_end_other
        }
        msg?.let { Toast.makeText(applicationContext, it, Toast.LENGTH_LONG).show() }
        finish()
    }

    override fun onStop() {
        super.onStop()
        wifiLock.release(); app.linkbridge.link.RefreshRequest.clear(this)
        resume?.setVisible(false)
        // 우리가 연 음성 입력 창이 화면을 덮은 것은 떠난 것이 아니다. 창을 둔 채 홈으로 나간 경우를 위해 1분 뒤에는 끝낸다.
        if (::wand.isInitialized && wand.voiceDialogOpen && !isFinishing) { pad.cancelDrag(); air.stop(); main.postDelayed(voiceAbandoned, 60_000); return }
        if (::wand.isInitialized) holdSensors()
        if (ended || duplicate) return
        pad.cancelDrag()
        // 전화·알림·전원 버튼으로 잠깐 벗어난 것은 기다려 준다. 그동안에는 아무 입력도 나가지 않는다. 연결 중에 떠나면 바로 끝낸다.
        if (isFinishing || (!accepted && resume?.down != true)) { endSession(); return }
        ScreenViewer.inputHeld = true
        main.removeCallbacks(graceEnd); main.postDelayed(graceEnd, app.linkbridge.core.ScreenGrace.GRACE_MS)
    }

    private val graceEnd = Runnable {
        if (ended) return@Runnable
        if (ScreenViewer.active && resume?.ownsSession != false) ScreenViewer.stopBecause("bg_grace")
        else { Toast.makeText(applicationContext, R.string.session_left_ended, Toast.LENGTH_LONG).show(); endSession() }
    }

    private val voiceAbandoned = Runnable {
        air.stop(); future.release(); wand.release()
        if (!ended && !duplicate) endSession()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        if (::wand.isInitialized) wand.onActivityResult(requestCode, resultCode, data)
    }

    override fun onDestroy() {
        main.removeCallbacks(voiceAbandoned); main.removeCallbacks(graceEnd)
        val mine = resume?.ownsSession != false
        resume?.cancel()
        wifiLock.release()
        hintFade?.let { main.removeCallbacks(it) }
        future.release(); wand.release()
        if (!duplicate) {
            air.stop()
            if (!ended && mine) ScreenViewer.stop() // 시스템이 화면을 없앴다: 세션을 남기지 않는다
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
    override fun onBackPressed() {
        if (dial.handleBack()) { backConfirm.reset(); return } // 링을 닫는 뒤로가기는 '한 번 더' 시간에 넣지 않는다
        if (kbPanel.visibility == View.VISIBLE) { KeyboardPanel.toggle(kbPanel); backConfirm.reset(); return }
        if (future.hideLegend()) { backConfirm.reset(); return }
        // 연결 중·화면을 기다리는 중에는 확인 없이 바로 끝낸다. 링이 닫혀 있을 때는 첫 번째는 안내, 2초 안에 다시 누르면 나가기.
        if (backConfirm.shouldExit(android.os.SystemClock.elapsedRealtime(), connected = accepted)) endSession()
        else { backToast?.cancel(); backToast = android.widget.Toast.makeText(this, app.linkbridge.core.BackConfirm.HINT, android.widget.Toast.LENGTH_SHORT).also { it.show() } }
    }
    private val backConfirm = app.linkbridge.core.BackConfirm()

    /** 터치패드. 손가락 움직임을 상대 이동으로 바꿔 8ms 간격으로 묶어 보낸다. */
    private class PadView(ctx: Context) : View(ctx) {
        var gain = 1.0f
        var ready = false
        val isDragging get() = dragging
        /** 손가락으로 무언가 보낼 때마다(지휘봉이 그동안 커서를 양보하게). */
        var onManual: () -> Unit = {}
        /** 손가락이 닿음(true)·모두 뗌(false). */
        var onFinger: (Boolean) -> Unit = {}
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
        private val motion = app.linkbridge.core.PadMotion.Pointer(ctx.resources.displayMetrics.xdpi.toDouble())
        /** 이 거리(px) 넘게 움직이면 커서가 따라가기 시작한다(탭 판정 [slop]보다 훨씬 작다: 작은 손 움직임도 사라지지 않게). */
        private val followStart = max(3f, slop * 0.35f)
        private var lastSend = 0L
        /** 탭 판정 안에서 이미 커서를 움직이기 시작했다(그 뒤에는 출발점으로 되감지 않는다: 같은 거리를 두 번 보내지 않게). */
        private var followed = false
        private val trailing = Runnable { flushMove(true) }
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
            oneAcc += y - lastY; lastX = x; lastY = y
            val n = (oneAcc / scrollStep).toInt()
            if (n != 0) { oneAcc -= n * scrollStep; send(ScreenMessages.wheel(n)) }
        }

        private fun send(e: app.linkbridge.core.Json.Obj) { if (ready) { onManual(); ScreenViewer.sendInput(listOf(e)) } }

        /** 화면에 돌아오거나 [가운데]를 누를 때: 모인 이동·남은 소수·진행 중이던 제스처를 모두 버린다. */
        fun resetPointer() {
            cancelDrag()
            motion.reset(); main.removeCallbacks(trailing); oneAcc = 0f; scrollAcc = 0f; mode = M.IDLE
        }

        fun cancelDrag() { main.removeCallbacks(longPress); if (dragging) { send(ScreenMessages.btn('l', "up")); dragging = false }; mode = M.IDLE }

        private fun flushMove(force: Boolean) {
            val now = SystemClock.uptimeMillis()
            if (!force && now - lastSend < 8) {
                // 8ms(초당 125번: 노트북의 초당 240개 한도 안) 간격으로 묶어 보내되, 손가락이 멈춰 더 이벤트가 없어도 남은 이동은 곧 나가게 한 번 더 예약한다(끝에 모자라게 멈추지 않게).
                main.removeCallbacks(trailing); main.postDelayed(trailing, 8 - (now - lastSend))
                return
            }
            main.removeCallbacks(trailing)
            val d = motion.carry.take() ?: return
            lastSend = now
            send(ScreenMessages.rel(d.first, d.second))
        }

        /** 손가락 한 지점([t]ms)을 받아 커서 이동으로 바꾼다. 속도가 빠를수록 더 멀리(곡선은 [app.linkbridge.core.PadMotion]), 소수점은 이월한다. */
        private fun move(x: Float, y: Float, t: Long) {
            val dx = x - lastX; val dy = y - lastY
            lastX = x; lastY = y
            motion.move(dx, dy, t, gain)
        }

        /** 이번 MOVE 이벤트에 묶여 온 중간 지점(history)과 마지막 지점을 시각 순서대로 처리한다(120Hz 이상 터치 보고를 버리지 않는다). */
        private fun moveEvent(e: MotionEvent, scroll: Boolean) {
            for (h in 0 until e.historySize) track(e.getHistoricalX(h), e.getHistoricalY(h), e.getHistoricalEventTime(h), scroll)
            track(e.x, e.y, e.eventTime, scroll)
            if (!scroll) flushMove(false)
        }

        private fun track(x: Float, y: Float, t: Long, scroll: Boolean) {
            if (scroll) { moveOrScroll(x, y); return }
            move(x, y, t)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            // 터치를 화면 박자에 묶지 않고 오는 대로 받는다(평균 수 ms 빠름; 보내는 간격은 [flushMove]가 묶는다).
            if (e.actionMasked == MotionEvent.ACTION_DOWN) requestUnbufferedDispatch(e)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> onFinger(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> onFinger(false)
            }
            touchHook?.invoke(e)
            if (frozen()) { cancelDrag(); mode = if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) M.IDLE else M.IGNORE; return true }
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (e.getTouchMajor(0) > palm) { mode = M.IGNORE; return true }
                    followed = false
                    mode = M.ONE; downX = e.x; downY = e.y; lastX = e.x; lastY = e.y; downAt = e.eventTime
                    motion.reset(); main.removeCallbacks(trailing)
                    oneAcc = 0f
                    if (!scrollMode) main.postDelayed(longPress, app.linkbridge.core.TouchRules.PAD_LONG_PRESS_MS)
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
                            val dist = hypot(e.x - downX, e.y - downY)
                            if (dist > slop) {
                                // 탭이 아니다: 길게 누름 예약을 끄고 지금부터 따라간다(탭 후보였던 동안 쌓인 이동은 이미 보냈거나 아래에서 이어 보낸다).
                                main.removeCallbacks(longPress); downAt = 0L
                                if (scrollMode) { lastX = e.x; lastY = e.y } else moveEvent(e, false)
                            } else if (!scrollMode && dist > followStart) {
                                // 탭 판정 안이지만 이미 손가락이 움직였다: 커서는 바로 따라간다(데드존 없음). 클릭은 손을 뗄 때 거리가 [slop] 안이면 그대로 나간다.
                                followed = true
                                moveEvent(e, false)
                            } else if (!scrollMode && !followed) {
                                lastX = downX; lastY = downY // 아직 움직이지 않은 것으로 본다(다음에 넘으면 출발점부터 이어 간다)
                            }
                        } else if (scrollMode) moveOrScroll(e.x, e.y) else moveEvent(e, false)
                    }
                    M.DRAG -> moveEvent(e, false)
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
                            if (downAt != 0L && app.linkbridge.core.TouchRules.isPadTap(e.eventTime - downAt, hypot(e.x - downX, e.y - downY), slop)) {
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
        const val EXTRA_FUTURE = "open_future"
        const val EXTRA_DEVICE = "device"
        fun intent(c: Context, deviceId: String) = Intent(c, TouchpadActivity::class.java).putExtra(EXTRA_DEVICE, deviceId)
    }
}
