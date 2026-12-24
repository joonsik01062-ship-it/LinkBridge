package app.linkbridge.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import app.linkbridge.core.FtDir
import app.linkbridge.core.FtEngine
import app.linkbridge.core.FtOut
import app.linkbridge.core.FtPoint
import app.linkbridge.core.FtProximity
import app.linkbridge.core.FtShakeMap
import app.linkbridge.core.FtSwipe3Map
import app.linkbridge.core.FtTiltMode
import app.linkbridge.core.Json

/**
 * 미래 터치 모드(핸드폰 마우스 화면 위): 판단은 lbcore 의 [FtEngine] 이 하고, 여기서는 센서·카메라·화면 효과·진동만 잇는다.
 * 기본 꺼짐. 사용자가 켜면 잠금을 풀고 시작한다(가림·방치·화면 이탈 때만 잠근다). 잠겨도 손가락 터치패드는 그대로 쓸 수 있다. 센서·카메라는 잠금이 풀린 동안만 켠다.
 * 화면을 떠나면(onPause/onStop/창 포커스 잃음) 잠그고 센서·카메라를 모두 푼다.
 */
class FutureTouch(
    private val act: Activity,
    private val prefs: SharedPreferences,
    private val rotation: () -> Int,
    private val send: (List<Json.Obj>) -> Unit,
    private val onChanged: () -> Unit,
) : SensorEventListener {
    private val main = Handler(Looper.getMainLooper())
    private val d = act.resources.displayMetrics.density
    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, act.resources.displayMetrics)
    private val engine = FtEngine(slopPx = 10f * d)
    private val sm = act.getSystemService(SensorManager::class.java)
    private val accel: Sensor? = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val prox: Sensor? = sm?.getDefaultSensor(Sensor.TYPE_PROXIMITY)
    private var sensing = false
    val overlay = FutureOverlayView(act)
    private lateinit var lockBtn: TextView
    private lateinit var camChip: TextView
    private lateinit var legend: LinearLayout
    private lateinit var legendText: TextView
    private lateinit var swipeBtn: Button
    private lateinit var shakeBtn: Button
    private var cam: MotionCamera? = null
    /** 손 랜드마크 카메라(CameraX + MediaPipe). 모델을 못 불러오면 [handFailed] 가 켜지고 위의 간이 Camera2 모드로 바꾼다. */
    private var hand: app.linkbridge.ui.future.HandAirCamera? = null
    private var handFailed = false
    /** 마지막으로 카메라를 못 켠 이유(도움말 창에도 남겨 둔다). */
    private var lastCamError: String? = null
    private var calibAsked = false
    private val airSetup = app.linkbridge.ui.future.HandAirSetup(act, prefs, { hand }, { engine.sensitivity },
        { v -> engine.sensitivity = v; prefs.edit().putInt("ft_sens", v).apply() }, { ownDialog = it; if (!it) updateCamera() }, { hand?.let { app.linkbridge.ui.future.AirPrefs.apply(prefs, it, engine.sensitivity) } })
    /** 허공 포인터 설정창(감도·집게·영역·끌기 고정·자동 일시정지). */
    fun showAirSettings() = airSetup.showSettings()
    private var camWanted = false
    /** 커서 소유자 연결(핸드폰 마우스 화면이 넣어 준다). 카메라 허공 포인터·기울기 커서가 켜질 때 서로 배제한다. */
    var hub: app.linkbridge.ui.future.PointerHub? = null
    private var focused = true
    private var relockOnReturn = false
    /** 우리 안내창·권한창이 떠 있는 동안은 창 포커스를 잃어도 잠그지 않는다(센서만 잠시 푼다). */
    private var ownDialog = false
    var hapticOn = true
    private val tickRun = object : Runnable { override fun run() { apply(engine.tick(SystemClock.uptimeMillis())); if (engine.enabled) main.postDelayed(this, 5000) } }

    val enabled: Boolean get() = engine.enabled
    val locked: Boolean get() = engine.enabled && engine.locked
    /** 터치패드가 두 손가락 스크롤·우클릭을 하지 않아야 할 때(확대·축소 중 또는 방사형 메뉴 중). */
    val suppressTwoFinger: Boolean get() = engine.enabled && (engine.touch.pinchLocked || engine.touch.radialOpen)
    val hasAccel: Boolean get() = accel != null
    val cameraSupported: Boolean get() = act.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) && (cam ?: makeCam()).available()
    val cameraOn: Boolean get() = cam?.running == true || hand?.running == true
    /** 지금 켜진 카메라가 간이(손가락 인식 아님) 모드인가. */
    val cameraIsFallback: Boolean get() = cam?.running == true
    val sensitivity: Int get() = engine.sensitivity
    val tiltMode: FtTiltMode get() = engine.tilt.mode

    init {
        engine.sensitivity = prefs.getInt("ft_sens", 3)
        engine.tilt.mode = FtTiltMode.values()[prefs.getInt("ft_tilt", 0).coerceIn(0, 2)].let { if (accel == null) FtTiltMode.OFF else it }
        engine.swipe3 = FtSwipe3Map.values()[prefs.getInt("ft_swipe3", 0).coerceIn(0, 1)]
        engine.shakeMap = FtShakeMap.values()[prefs.getInt("ft_shake", 0).coerceIn(0, 1)]
    }

    private fun makeCam(): MotionCamera = MotionCamera(act, { when (rotation()) { 1 -> 90; 2 -> 180; 3 -> 270; else -> 0 } }, { dir -> apply(engine.onHandSwipe(dir)) }) { msg ->
        camWanted = false; app.linkbridge.ui.Notice.show(act, msg); updateUi(); onChanged()
    }.also { cam = it }

    private fun makeHand(): app.linkbridge.ui.future.HandAirCamera = app.linkbridge.ui.future.HandAirCamera(act,
        onOut = { outs -> onAirOuts(outs) },
        onFail = { why -> onCamFail(why) },
        onSeen = { engine.noteActivity(SystemClock.uptimeMillis()) }, // 허공 조작은 화면을 안 만지므로 손이 보이는 동안은 자동 잠금 시계를 되돌린다
    ).also {
        hand = it; app.linkbridge.ui.future.AirPrefs.apply(prefs, it, engine.sensitivity)
        it.onIdleLock = { if (engine.enabled && !engine.locked) apply(engine.lock("손이 3초 동안 안 보여서")) }
    }

    private fun onCamFail(why: app.linkbridge.ui.future.AirFail) {
        camWanted = false; lastCamError = why.msg
        hub?.release(app.linkbridge.core.PointerKind.HAND)
        if (why == app.linkbridge.ui.future.AirFail.MODEL) {
            handFailed = true
            app.linkbridge.ui.Notice.show(act, why.msg + " 대신 간이 손 움직임(손가락 인식 아님)으로 켜요")
            camWanted = true; updateCamera(); return // 간이 모드는 커서를 움직이지 않는다(방향 제스처만) → 커서 소유는 놓은 채
        }
        if (why == app.linkbridge.ui.future.AirFail.PERMISSION) showPermissionDenied()
        else app.linkbridge.ui.Notice.show(act, why.msg)
        updateUi(); onChanged()
    }

    private fun showPermissionDenied() {
        ownDialog = true
        AlertDialog.Builder(act).setTitle("카메라를 켜지 못했어요").setMessage(app.linkbridge.ui.future.AirFail.PERMISSION.msg)
            .setPositiveButton("설정 열기") { _, _ -> runCatching { act.startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", act.packageName, null))) } }
            .setNegativeButton("닫기", null).setOnDismissListener { ownDialog = false }.show()
    }

    /** 허공 포인터 결과를 노트북 입력으로 보낸다. 잠금 중에는 **버튼 떼기(Up)만** 통과시킨다(눌린 채 남지 않게). 키는 lbcore 의 막힘 규칙을 이미 통과한 것만 나온다. */
    private fun onAirOuts(outs: List<app.linkbridge.core.AirOut>) {
        val live = engine.enabled && !engine.locked
        for (o in outs) {
            if (!live && !(o is app.linkbridge.core.AirOut.Button && o.action == "up")) continue
            when (o) {
                is app.linkbridge.core.AirOut.Swipe -> apply(engine.onHandSwipe(o.dir))
                is app.linkbridge.core.AirOut.Paused -> overlay.showLabel(if (o.paused) "허공 포인터 일시정지(손바닥 0.8초로 재개)" else "허공 포인터 재개")
                is app.linkbridge.core.AirOut.Key -> { val ev = app.linkbridge.core.AirMap.events(o); if (ev.isNotEmpty()) { send(ev); overlay.showLabel(o.label); if (hapticOn) overlay.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) } }
                is app.linkbridge.core.AirOut.Zoom -> { send(app.linkbridge.core.AirMap.events(o)); overlay.showLabel(app.linkbridge.core.FtZoom.label(o.steps)); if (hapticOn) overlay.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) }
                is app.linkbridge.core.AirOut.Button -> { send(app.linkbridge.core.AirMap.events(o)); if (o.action != "up" && hapticOn) overlay.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) }
                else -> { val ev = app.linkbridge.core.AirMap.events(o); if (ev.isNotEmpty()) send(ev) }
            }
        }
    }

    /** 화면 트리에 효과 층·잠금 줄·카메라 표시·도움말 패널을 붙인다. */
    fun attach(root: FrameLayout) {
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        lockBtn = TextView(act).apply {
            textSize = 15f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; visibility = View.GONE
            setPadding(dp(18f).toInt(), dp(10f).toInt(), dp(18f).toInt(), dp(10f).toInt())
            setBackgroundColor(0xCC8E0000.toInt()); minimumHeight = dp(48f).toInt()
            text = "잠겨 있어요 · 여기를 눌러 풀기"
            contentDescription = "미래 터치 잠김. 누르면 잠금이 풀려요"
            setOnClickListener { apply(engine.unlock(SystemClock.uptimeMillis())) }
        }
        (hand ?: makeHand()).attach(root)
        root.addView(lockBtn, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(64f).toInt() }) // 우상단(또는 좌상단) [⌖ 가운데][✕ 종료] 줄 아래에 둬서 가리지 않게
        camChip = TextView(act).apply {
            textSize = 13f; setTextColor(Color.WHITE); visibility = View.GONE; gravity = Gravity.CENTER
            setPadding(dp(12f).toInt(), dp(8f).toInt(), dp(12f).toInt(), dp(8f).toInt()); setBackgroundColor(0xDDB71C1C.toInt())
            text = "● 카메라 켜짐 · 눌러서 끄기"
            contentDescription = "카메라가 켜져 있어요. 누르면 꺼요"
            setOnClickListener { setCamera(false) }
        }
        root.addView(camChip, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(12f).toInt() })
        legendText = TextView(act).apply { setTextColor(Color.WHITE); textSize = 13f; setPadding(dp(14f).toInt(), dp(12f).toInt(), dp(14f).toInt(), dp(6f).toInt()) }
        swipeBtn = Button(act).apply { isAllCaps = false; setOnClickListener { engine.swipe3 = engine.swipe3.next(); prefs.edit().putInt("ft_swipe3", engine.swipe3.ordinal).apply(); updateLegend() } }
        shakeBtn = Button(act).apply { isAllCaps = false; setOnClickListener { engine.shakeMap = engine.shakeMap.next(); prefs.edit().putInt("ft_shake", engine.shakeMap.ordinal).apply(); updateLegend() } }
        val airBtn = Button(act).apply { text = "허공 포인터 설정·보정"; isAllCaps = false; setOnClickListener { legend.visibility = View.GONE; showAirSettings() } }
        val close = Button(act).apply { text = "닫기"; setOnClickListener { legend.visibility = View.GONE } }
        legend = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(0xEE06121F.toInt()); visibility = View.GONE
            addView(legendText); addView(swipeBtn); addView(shakeBtn); addView(airBtn); addView(close)
        }
        // 글자를 키우거나 가로 화면이면 도움말이 화면보다 길어져 [닫기]가 잘리므로 스크롤되게 한다(최대 높이 = 화면의 85%).
        val maxH = (act.resources.displayMetrics.heightPixels * 0.85f).toInt()
        val legendScroll = object : android.widget.ScrollView(act) {
            override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST))
        }.apply { addView(legend) }
        root.addView(legendScroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply { setMargins(dp(16f).toInt(), 0, dp(16f).toInt(), 0) })
        updateUi()
    }

    /** 사용자가 어떤 기능(가리키기·음성·카메라·발표)을 직접 눌렀다: 미래 터치를 켜고 잠금을 푼다(따로 두 번 더 누르지 않게). */
    fun ready() {
        if (!engine.enabled) setEnabled(true)
        if (engine.locked) apply(engine.unlock(SystemClock.uptimeMillis()))
    }

    /** 켜 두었던 것을 핸드폰 마우스 화면에 다시 들어왔을 때 되살린다. 카메라는 권한이 이미 있을 때만(화면 아래에 켜짐 표시가 뜬다). */
    fun restore() {
        if (!prefs.getBoolean("ft_on", false)) return
        ready()
        if (prefs.getBoolean("ft_cam_on", false) && !camWanted && cameraSupported && act.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            camWanted = true; hub?.claim(app.linkbridge.core.PointerKind.HAND); updateCamera(); onChanged()
        }
    }

    /** 권한창이 떠 있는 동안은 잠그지 않는다. [onPermissionResult] 가 푼다. */
    fun holdForDialog() { ownDialog = true }

    /** 음성 입력 창이 떠 있는 동안: 잠그지는 않되 카메라 손짓은 멈춘다. */
    private var speechDialog = false
    fun holdForSpeech() { ownDialog = true; speechDialog = true; updateCamera() }
    fun speechClosed() { speechDialog = false; ownDialog = false; keepAlive() }

    fun setEnabled(on: Boolean) {
        if (on == engine.enabled) return
        prefs.edit().putBoolean("ft_on", on).apply()
        if (!on) { setCamera(false); legend.visibility = View.GONE; overlay.clear() }
        apply(engine.setEnabled(on, SystemClock.uptimeMillis()))
        syncTiltOwner()
        if (on) { main.removeCallbacks(tickRun); main.postDelayed(tickRun, 5000); overlay.showLabel("미래 터치 켜짐 · 제스처 설명은 링 > 미래 제스처 > [제스처 도움말]") } else main.removeCallbacks(tickRun)
        updateUi(); onChanged()
    }

    fun cycleSensitivity() { engine.sensitivity = engine.sensitivity % 5 + 1; prefs.edit().putInt("ft_sens", engine.sensitivity).apply(); hand?.let { app.linkbridge.ui.future.AirPrefs.apply(prefs, it, engine.sensitivity) }; overlay.showLabel("미래 민감도 ${engine.sensitivity}/5 (미래 터치·지휘봉·카메라 손짓)"); onChanged() }

    fun cycleTilt() {
        engine.tilt.mode = engine.tilt.mode.next(); engine.tilt.reset()
        prefs.edit().putInt("ft_tilt", engine.tilt.mode.ordinal).apply()
        overlay.showLabel("기울기: " + engine.tilt.mode.label); syncTiltOwner(); updateSensors(); onChanged()
    }

    /** 기울기 '커서' 모드일 때만 커서 소유(스크롤 모드는 커서를 안 움직인다). */
    private fun syncTiltOwner() {
        if (engine.enabled && engine.tilt.mode == FtTiltMode.CURSOR) hub?.claim(app.linkbridge.core.PointerKind.TILT) else hub?.release(app.linkbridge.core.PointerKind.TILT)
    }

    /** 다른 포인터 기능이 커서를 가져갈 때 기울기를 끈다. */
    fun setTiltOff() {
        engine.tilt.mode = FtTiltMode.OFF; engine.tilt.reset()
        prefs.edit().putInt("ft_tilt", engine.tilt.mode.ordinal).apply()
        updateSensors(); onChanged()
    }

    /** 세 손가락 좌우 밀기 동작 바꾸기(제스처 도움말 창의 단추와 같은 저장값). */
    fun cycleSwipe3() { engine.swipe3 = engine.swipe3.next(); prefs.edit().putInt("ft_swipe3", engine.swipe3.ordinal).apply(); overlay.showLabel("세 손가락: " + engine.swipe3.label); onChanged() }
    val swipe3Label: String get() = engine.swipe3.label

    /** 흔들기 동작 바꾸기. */
    fun cycleShake() { engine.shakeMap = engine.shakeMap.next(); prefs.edit().putInt("ft_shake", engine.shakeMap.ordinal).apply(); overlay.showLabel("흔들기: " + engine.shakeMap.label); onChanged() }
    val shakeLabel: String get() = engine.shakeMap.label
    val hasShakeSensor: Boolean get() = accel != null

    fun calibrate() = apply(engine.calibrate())

    /** 링을 쓰는 동안은 1분 무조작 자동 잠김을 늦춘다(링이 열려 있으면 터치패드가 터치를 못 받아 잠겨 버리던 것). */
    fun keepAlive() = engine.keepAlive(SystemClock.uptimeMillis())

    fun showLegend() { updateLegend(); legend.visibility = View.VISIBLE }

    /** 터치패드가 받은 모든 터치를 먼저 여기로 넘긴다(소비하지 않는다). */
    fun onPadTouch(e: MotionEvent) {
        if (!engine.enabled) return
        val up = e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL
        val skip = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) e.actionIndex else -1
        val pts = ArrayList<FtPoint>()
        if (!up) for (i in 0 until e.pointerCount) if (i != skip) pts += FtPoint(e.getPointerId(i), e.getX(i), e.getY(i))
        overlay.setPoints(pts.map { Triple(it.id, it.x, it.y) })
        apply(engine.onTouch(SystemClock.uptimeMillis(), pts))
    }

    private fun apply(outs: List<FtOut>) {
        for (o in outs) when (o) {
            is FtOut.Send -> { send(o.events); overlay.showLabel(o.label) }
            is FtOut.Fx -> overlay.ripple(o.kind, o.x, o.y)
            is FtOut.Haptic -> if (hapticOn) overlay.performHapticFeedback(if (o.strong) HapticFeedbackConstants.LONG_PRESS else HapticFeedbackConstants.KEYBOARD_TAP)
            is FtOut.LockChanged -> { overlay.locked = o.locked; updateUi(); updateSensors(); updateCamera(); onChanged(); if (o.locked && o.reason != "켜짐" && o.reason != "꺼짐") overlay.showLabel("잠김 · " + o.reason) }
            is FtOut.RadialOpen -> overlay.openRadial(o.cx, o.cy, o.items)
            is FtOut.RadialHover -> overlay.hover(o.index)
            FtOut.RadialClose -> overlay.closeRadial()
            FtOut.ShowLegend -> showLegend()
            FtOut.RequestOff -> setEnabled(false)
            is FtOut.ConfigChanged -> { overlay.showLabel(o.what); prefs.edit().putInt("ft_tilt", engine.tilt.mode.ordinal).apply(); syncTiltOwner(); updateSensors(); onChanged() }
        }
    }

    private fun updateUi() {
        if (!::lockBtn.isInitialized) return
        lockBtn.visibility = if (locked) View.VISIBLE else View.GONE
        camChip.visibility = if (cameraOn) View.VISIBLE else View.GONE
        camChip.text = if (cameraIsFallback) "● 카메라 켜짐 (간이 손 움직임, 손가락 인식 아님) · 눌러서 끄기" else "● 카메라 켜짐 (허공 포인터 · 영상 저장 안 함) · 눌러서 끄기"
        overlay.locked = engine.locked
    }

    private fun updateLegend() {
        val sens = "미래 민감도 ${engine.sensitivity}/5(둥근 [기능] 버튼(링) > 미래 제스처 > [미래 민감도]에서 바꿈)"
        legendText.text = "미래 터치 · " + (if (engine.locked) "잠김" else "켜짐") + " · $sens\n\n" +
            "• 두 손가락 벌리기 / 모으기: 확대 / 축소 (Ctrl+휠: 커서 아래 창, 많이 벌릴수록 여러 칸)\n" +
            "• 세 손가락 좌우 밀기: " + (if (engine.swipe3 == FtSwipe3Map.HISTORY) "뒤로 / 앞으로 (Alt+←/→)" else "이전 / 다음 탭 (Ctrl+Shift+Tab / Ctrl+Tab)") + "\n" +
            "• 네 손가락 모으기: 원래 크기(Ctrl+0) — 바탕화면 보기(Win+D)는 노트북이 막아서 못 써요\n" +
            "• 네 손가락 펼치기: 전체 화면 (F11)\n" +
            "• 기울기: " + (if (accel == null) "이 폰에는 가속도 센서가 없어요" else engine.tilt.mode.label + " (링 > 미래 제스처 > [기울기]·방사형 메뉴에서 바꿈, [기울기 맞추기]로 기준 자세 설정)") + "\n" +
            "• 흔들기: " + (if (accel == null) "센서 없음" else engine.shakeMap.label) + "\n" +
            "• 폰 가리기: " + (if (prox == null) "근접 센서가 없어 안 돼요" else "잠금(풀기는 직접)") + "\n" +
            "• 두 손가락 길게 누르기: 방사형 메뉴(해제·기울기 맞추기·끄기)\n" +
            "• 카메라 손짓(허공 포인터): " + (if (handFailed) "모델을 못 불러와 간이 모드(손 움직임 방향만, 손가락 인식 아님)" else "검지 = 커서(상대 이동), 엄지-검지 집기 = 클릭 · 집은 채 이동 = 끌기, 엄지-중지 = 오른쪽 클릭, 주먹 + 위아래 = 스크롤, 두 손 벌리기/모으기 = 커서 아래 창 확대/축소, 손바닥 빠른 좌우 = 뒤로/앞으로, 손바닥 0.8초 = 일시정지/재개") + (lastCamError?.let { "\n  ⚠ 마지막 카메라 문제: $it" } ?: "") + "\n" +
            "• 1분 동안 안 만지면 자동 잠김. 끄기: 링 > 미래 제스처 > [미래 터치]"
        swipeBtn.text = "세 손가락: " + engine.swipe3.label + " (눌러서 바꾸기)"
        shakeBtn.text = if (accel == null) "흔들기: 센서 없음" else "흔들기: " + engine.shakeMap.label + " (눌러서 바꾸기)"
        shakeBtn.isEnabled = accel != null
    }

    // ── 센서: 잠금이 풀리고 창이 앞에 있을 때만 ──
    private fun updateSensors() {
        val want = engine.enabled && !engine.locked && focused
        if (want == sensing) return
        if (want) {
            sensing = true
            accel?.let { sm?.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
            if (engine.proximityLock) prox?.let { sm?.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        } else { sensing = false; runCatching { sm?.unregisterListener(this) } }
    }

    override fun onSensorChanged(e: SensorEvent) {
        if (!sensing) return
        when (e.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> if (e.values.size >= 3) {
                val outs = engine.onAccel(e.timestamp / 1_000_000, e.values[0], e.values[1], e.values[2], rotation())
                if (outs.any { it is FtOut.Send }) engine.keepAlive(SystemClock.uptimeMillis()) // 기울기로 쓰는 중에는 1분 자동 잠금이 걸리지 않게
                apply(outs)
            }
            Sensor.TYPE_PROXIMITY -> if (e.values.isNotEmpty() && FtProximity.near(e.values[0], e.sensor.maximumRange)) apply(engine.onProximity(true))
        }
    }

    override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {}

    // ── 카메라(간이 손 움직임) ──
    fun setCamera(on: Boolean) {
        if (!on) { if (engine.enabled) prefs.edit().putBoolean("ft_cam_on", false).apply(); camWanted = false; hub?.release(app.linkbridge.core.PointerKind.HAND); cam?.stop(); hand?.stop(); updateUi(); onChanged(); return }
        if (camWanted) { ready(); updateCamera(); onChanged(); return } // 잠긴 뒤 다시 눌러도 아무 일 없던 것
        if (!cameraSupported) { app.linkbridge.ui.Notice.show(act, "이 폰에서 쓸 수 있는 카메라가 없어요"); return }
        val start = {
            camWanted = true; lastCamError = null
            ready(); prefs.edit().putBoolean("ft_cam_on", true).apply()
            hub?.claim(app.linkbridge.core.PointerKind.HAND) // 지휘봉·기울기 커서·공중 마우스가 켜져 있으면 끄고 카메라가 커서를 쥔다
            if (act.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) { ownDialog = false; updateCamera() }
            else { ownDialog = true; act.requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA) } // 권한창이 닫힐 때 onPermissionResult 가 ownDialog 를 푼다
            onChanged()
        }
        if (prefs.getBoolean("ft_cam_explained", false)) { start(); return }
        AlertDialog.Builder(act)
            .setTitle("카메라 손짓 리모컨")
            .setMessage("앞 카메라로 손가락 관절 21곳을 읽어(MediaPipe, 폰 안에서만) 허공에서 노트북을 조종해요.\n\n• 검지만 펴고 움직이면 커서가 따라가요(손이 화면 밖이면 멈춰요)\n• 엄지-검지 집기 = 클릭, 집은 채 움직이면 끌기, 엄지-중지 = 오른쪽 클릭\n• 주먹을 쥐고 위아래 = 스크롤, 두 손을 벌리고/모으면 커서 아래 창 확대/축소, 손바닥을 빠르게 좌우로 = 뒤로/앞으로\n• 손바닥을 0.8초 펴면 일시정지(다시 펴면 재개). 손이 사라지면 눌린 버튼은 자동으로 놓아요\n• 영상은 저장·전송하지 않고 화면에는 손 골격만 그려요. 켜 있는 동안 배터리를 더 쓰고 아래에 빨간 표시가 떠요(손이 안 보이면 분석을 줄여요)\n• 손이 안 보일 때 자동으로 잠그려면 [허공 포인터 설정]에서 켜세요(기본 꺼짐)\n• 지휘봉·기울기 커서·공중 마우스와는 동시에 못 써요: 하나를 켜면 먼저 켠 것이 꺼져요\n• [켜기]를 누르면 잠금도 풀려요. 이 화면을 나가거나 잠기면 자동으로 꺼져요\n• 모델을 못 불러오면 손가락 인식이 아닌 간이 방향 모드로 바뀌고 그렇게 표시해요")
            .setPositiveButton("켜기") { _, _ -> prefs.edit().putBoolean("ft_cam_explained", true).apply(); start() }
            .setNegativeButton("취소", null).setOnDismissListener { if (!camWanted) ownDialog = false }.also { ownDialog = true }.show()
    }

    fun onPermissionResult(code: Int, granted: Boolean) {
        if (code == app.linkbridge.ui.future.JarvisVoice.REQ_MIC) { ownDialog = false; return }
        if (code != REQ_CAMERA) return
        ownDialog = false
        if (granted) updateCamera() else { camWanted = false; hub?.release(app.linkbridge.core.PointerKind.HAND); lastCamError = app.linkbridge.ui.future.AirFail.PERMISSION.msg; showPermissionDenied() }
        onChanged()
    }

    /** 카메라는 켜기를 원했고, 잠금이 풀렸고, 창이 앞에 있고, 권한이 있을 때만 돈다. */
    private fun updateCamera() {
        val ok = camWanted && engine.enabled && !engine.locked && (focused || ownDialog) && act.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED && !speechDialog
        if (!ok) { cam?.stop(); hand?.stop(); updateUi(); return }
        if (!handFailed) {
            cam?.takeIf { it.running }?.stop()
            val h = hand ?: makeHand()
            if (!h.running) h.start()
            if (!calibAsked && !app.linkbridge.ui.future.AirPrefs.calibrated(prefs)) { calibAsked = true; overlay.showLabel("손을 카메라에 보여 주세요 · 잘 안 맞으면 링 > 미래 허공·음성 > 설정에서 보정") }
        } else {
            hand?.stop()
            val c = cam ?: makeCam()
            if (!c.running) c.start()
        }
        updateUi()
    }

    /** 앞에 있을 때만 true. 잃으면 잠그고 센서·카메라를 푼다(전화·알림창·홈). */
    fun onFocus(has: Boolean) {
        focused = has
        if (!has && !ownDialog) { if (engine.enabled && !engine.locked) relockOnReturn = true; apply(engine.suspend("화면을 떠나서")); overlay.clear() }
        // 알림창·다른 창에서 돌아오면 다시 풀어 둔다(가려서·한동안 안 써서 잠긴 것은 그대로).
        if (has && relockOnReturn) { relockOnReturn = false; apply(engine.unlock(SystemClock.uptimeMillis())) }
        updateSensors(); updateCamera()
    }

    fun release() {
        focused = false; ownDialog = false; speechDialog = false
        camWanted = false
        hub?.release(app.linkbridge.core.PointerKind.HAND); hub?.release(app.linkbridge.core.PointerKind.TILT)
        main.removeCallbacks(tickRun)
        apply(engine.suspend("화면을 떠나서"))
        runCatching { sm?.unregisterListener(this) }; sensing = false
        cam?.stop()
        hand?.release()
        overlay.clear()
    }

    companion object { const val REQ_CAMERA = 4107 }
}
