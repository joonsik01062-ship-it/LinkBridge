package app.linkbridge.ui.future

import android.app.Activity
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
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
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import app.linkbridge.core.AirAction
import app.linkbridge.core.AirAxis
import app.linkbridge.core.AirDir
import app.linkbridge.core.AirMath
import app.linkbridge.core.WandMode
import app.linkbridge.core.WandOut
import app.linkbridge.core.AirPos
import app.linkbridge.core.AirWandEngine
import app.linkbridge.core.Cell
import app.linkbridge.core.FtKey
import app.linkbridge.core.GravityFilter
import app.linkbridge.core.HoloModel
import app.linkbridge.core.JarvisCmd
import app.linkbridge.core.Json
import app.linkbridge.core.LayoutMessages
import app.linkbridge.core.ScreenMessages
import app.linkbridge.core.WinBox
import app.linkbridge.link.LayoutClient
import app.linkbridge.link.LinkRuntime

/**
 * 허공 지휘봉 + 자비스 음성(핸드폰 마우스 화면 위). 판단은 lbcore 의 [AirWandEngine]·[HoloModel]·[app.linkbridge.core.JarvisCommand] 이 하고,
 * 여기서는 센서·화면 층·노트북 전송·권한만 잇는다.
 *
 * 안전: **미래 터치의 잠금 규칙을 그대로 쓴다.** [canRun] 이 false(미래 터치 꺼짐·잠김·세션 미준비)이면 센서를 모두 풀고 아무것도 보내지 않는다.
 * 기본 꺼짐(켤 때마다 직접 켠다). 화면을 떠나면(포커스 잃음·onPause·종료) 센서·마이크를 푼다. 켜는 순간 3초 뒤에 기준을 맞춘다.
 *
 * 가리키기는 `ptr move`(0~10000 정규화 절대 좌표), 휘두르기 동작은 기존 키 입력과 창 목록·창 동작(layout)을 쓴다. 새 메시지 종류는 없다.
 * 실기기에서 돌려 보지 못했다 → docs/제작-미래-지휘봉홀로그램.md 의 확인 순서·문턱 조정법 참고.
 */
class AirWand(
    private val act: Activity,
    private val prefs: SharedPreferences,
    private val device: String?,
    /** 미래 터치가 켜져 있고 잠금이 풀렸고 조종 세션이 준비됐는가. */
    private val canRun: () -> Boolean,
    private val send: (List<Json.Obj>) -> Unit,
    private val onChanged: () -> Unit,
    /** 확대 스캔 화면으로 가기(창 번호). */
    private val openZoom: (String) -> Unit,
) : SensorEventListener, LayoutClient.Listener, JarvisVoice.Host {
    private val main = Handler(Looper.getMainLooper())
    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, act.resources.displayMetrics).toInt()

    private val sm = act.getSystemService(SensorManager::class.java)
    private val rot: Sensor? = sm?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) ?: sm?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val lin: Sensor? = sm?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
    private val acc: Sensor? = if (lin == null) sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) else null
    private val gravity = GravityFilter()

    private val engine = AirWandEngine()
    val overlay = AirWandOverlay(act)
    private val voice = JarvisVoice(act, this)
    /** 화면 쪽 연결: 누르면 미래 터치를 켜고 잠금을 푼다 / 권한창 동안 잠그지 않는다. */
    var makeReady: () -> Unit = {}
    var holdForDialog: () -> Unit = {}
    var dialogClosed: () -> Unit = {}
    var holdForSpeech: () -> Unit = {}
    private lateinit var chips: LinearLayout
    private lateinit var modeChip: TextView
    private lateinit var micChip: TextView

    /** 커서 소유자 연결(핸드폰 마우스 화면이 넣어 준다). 지휘봉은 절대 좌표 포인터라 카메라 허공 포인터·기울기·공중 마우스와 동시에 못 쓴다. */
    var hub: PointerHub? = null

    /** 사용자가 켰는가(잠겨 있으면 켠 채로 기다린다). */
    var wanted = false; private set
    var running = false; private set
    var jarvisOn = false; private set
    private var focused = true
    private var counting = false
    private var released = false

    // 노트북 창 정보(가리킨 창 찾기용)
    private var lastList: LayoutMessages.ListReply? = null
    private var boxes: List<WinBox> = emptyList()
    private var lastPos = AirPos(5000, 5000)
    private val useGate = app.linkbridge.core.WandUseGate()
    private var target: WinBox? = null
    private val reqTimes = ArrayDeque<Long>()

    val sensorReason: String? get() = if (rot == null) app.linkbridge.ui.DialModel.WHY_NO_SENSOR else null
    val swingAvailable: Boolean get() = lin != null || acc != null
    val modeLabel: String get() = engine.mode.label
    val axisLabel: String get() = engine.aim.axis.label
    val axisShort: String get() = if (engine.aim.axis == AirAxis.TOP) "윗변" else "뒷면"
    val voiceReason: String? get() = voice.reason()
    val voiceSupported: Boolean get() = voice.supported

    init {
        engine.mode = WandMode.values()[prefs.getInt("wand_mode", 0).coerceIn(0, 1)]
        engine.aim.axis = AirAxis.values()[prefs.getInt("wand_axis", 0).coerceIn(0, 1)]
        engine.sensitivity = prefs.getInt("ft_sens", 3)
        voice.onDialogClosed = { dialogClosed() }
    }

    // ── 화면 ──
    fun attach(root: FrameLayout) {
        overlay.visibility = View.GONE
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        fun chip(label: String, desc: String, click: () -> Unit) = TextView(act).apply {
            text = label; textSize = 14f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; minHeight = dp(44f); minimumWidth = dp(64f)
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f)); contentDescription = desc
            background = GradientDrawable().apply { setColor(0xCC102A43.toInt()); cornerRadius = dp(22f).toFloat(); setStroke(dp(1.5f), 0xFF00E5FF.toInt()) }
            setOnClickListener { click() }
        }
        modeChip = chip("", "지휘봉과 발표 모드 바꾸기") { cycleMode() }
        micChip = chip("🎤 말하기", "가리킨 창에 말로 명령하기") { makeReady(); refresh(); voice.start() }
        chips = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; visibility = View.GONE
            addView(chip("◎ 기준", "지금 겨눈 곳을 화면 가운데로 다시 맞추기") { makeReady(); refresh(); recenter() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(dp(4f), 0, dp(4f), 0) })
            addView(modeChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(dp(4f), 0, dp(4f), 0) })
            addView(micChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(dp(4f), 0, dp(4f), 0) })
            addView(chip("✕ 끄기", "지휘봉 끄기") { setWanted(false) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(dp(4f), 0, dp(4f), 0) })
        }
        root.addView(chips, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(12f) })
        voice.attach(root)
        updateUi()
    }

    private fun updateUi() {
        if (!::chips.isInitialized) return
        val show = wanted
        overlay.visibility = if (show) View.VISIBLE else View.GONE
        chips.visibility = if (show) View.VISIBLE else View.GONE
        micChip.visibility = if (jarvisOn) View.VISIBLE else View.GONE
        modeChip.text = "모드: " + engine.mode.label
        overlay.mode = engine.mode
        overlay.locked = wanted && !running && !counting
        overlay.status = when {
            !wanted -> ""
            rot == null -> "이 폰에는 회전 센서(자이로)가 없어 가리키기를 쓸 수 없어요"
            !running && !counting -> "잠겨 있어요 · 위쪽 빨간 줄을 눌러 풀면 시작해요"
            lastList != null && !HoloModel.hasRects(lastList) && lastList?.ok == true -> "노트북 앱이 오래돼 창 위치를 몰라요: 가리키기·발표만 돼요"
            !swingAvailable -> "가속도 센서가 없어 휘두르기는 못 써요(가리키기만)"
            else -> statusExtra
        }
        overlay.refresh()
    }

    /** 손가락·공중 마우스를 쓰는 동안은 지휘봉 위치를 보내지 않는다(커서가 겨눈 곳으로 되돌아가지 않게). */
    private val absYield = app.linkbridge.core.AbsYield()
    fun manualUse() = absYield.manual(SystemClock.uptimeMillis())
    /** 손가락이 터치패드에 닿아 있는 동안 true(가만히 대고만 있어도 위치를 보내지 않는다). */
    var fingerBlocked: () -> Boolean = { false }

    private var statusExtra = ""
    private fun status(s: String) { statusExtra = s; updateUi() }

    // ── 켜고 끄기·모드 ──
    fun setWanted(on: Boolean) {
        if (on == wanted) return
        if (on && rot == null) { app.linkbridge.ui.Notice.show(act, "이 폰에는 회전 센서(자이로)가 없어 가리키기를 쓸 수 없어요."); return }
        wanted = on
        if (on) makeReady()
        if (on) hub?.claim(app.linkbridge.core.PointerKind.WAND) else hub?.release(app.linkbridge.core.PointerKind.WAND)
        if (!on) { voice.cancel(); jarvisOn = false }
        refresh(); onChanged()
        if (on && !canRun()) app.linkbridge.ui.Notice.show(act, "노트북과 연결 중이에요. 연결되면 가리키기가 시작돼요.")
    }

    /** 발표 시작 한 번에: 모드를 발표로 바꾸고 지휘봉을 켠다(이미 있는 두 동작을 묶었을 뿐이다). */
    fun startPresent() {
        engine.mode = WandMode.PRESENT; prefs.edit().putInt("wand_mode", engine.mode.ordinal).apply()
        if (wanted) { overlay.flash("모드: " + engine.mode.label + legendLine()); updateUi(); onChanged() } else setWanted(true)
    }

    fun cycleMode() {
        engine.mode = engine.mode.next(); prefs.edit().putInt("wand_mode", engine.mode.ordinal).apply()
        overlay.flash("모드: " + engine.mode.label + legendLine()); updateUi(); onChanged()
    }

    fun cycleAxis() {
        engine.aim.axis = engine.aim.axis.next(); prefs.edit().putInt("wand_axis", engine.aim.axis.ordinal).apply()
        overlay.flash(engine.aim.axis.label); recenter(); onChanged()
    }

    private fun legendLine() = if (engine.mode == WandMode.PRESENT) " (오른쪽=다음 · 왼쪽=이전 · 위=레이저 · 아래=화면 검게)" else " (위=앞으로 · 아래=최소화 · 좌우=옆 모니터로, 1대면 화면 절반)"

    fun setJarvis(on: Boolean) {
        if (on == jarvisOn) return
        if (on) {
            val why = voice.reason()
            if (why != null) { app.linkbridge.ui.Notice.show(act, why); return }
            if (!wanted) setWanted(true)
            if (!wanted) return
        } else voice.cancel()
        jarvisOn = on
        if (on) { makeReady(); voice.prepare() }
        updateUi(); onChanged()
    }

    /** 지금 겨눈 곳을 가운데로(카운트다운 후). */
    fun recenter() {
        if (!running) return
        startCountdown()
    }

    private fun startCountdown() {
        counting = true
        var n = 3
        main.removeCallbacksAndMessages(COUNT)
        fun tick() {
            if (!counting || !running) return
            overlay.countdown = n; overlay.refresh()
            if (n == 0) {
                counting = false; overlay.countdown = 0
                engine.calibrate(); gravity.reset()
                overlay.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                overlay.flash("기준을 맞췄어요"); updateUi()
            } else { n--; main.postAtTime({ tick() }, COUNT, SystemClock.uptimeMillis() + 1000) }
        }
        tick()
    }

    // ── 센서·수명주기 ──
    /** 켜짐·잠금·초점에 맞춰 센서를 켜거나 푼다. 잠금이 바뀔 때·초점이 바뀔 때마다 부른다. */
    fun refresh() {
        val want = wanted && focused && !released && rot != null && canRun()
        if (want && !running) start()
        else if (!want && running) stop()
        updateUi()
    }

    private fun start() {
        running = true
        engine.reset(); gravity.reset(); useGate.reset()
        engine.sensitivity = prefs.getInt("ft_sens", 3) // 미래 터치 민감도와 같은 값
        // 회전 센서만 8ms(125Hz)로 부탁한다(200Hz 이하라 HIGH_SAMPLING_RATE_SENSORS 권한 불필요). 시스템이 허용하는 만큼만 온다.
        rot?.let { sm?.registerListener(this, it, ROT_PERIOD_US, 0) }
        (lin ?: acc)?.let { sm?.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        LayoutClient.listener = this
        requestList()
        main.postDelayed(listTick, 6000)
        startCountdown()
    }

    private fun stop() {
        running = false; counting = false
        runCatching { sm?.unregisterListener(this) }
        main.removeCallbacks(listTick); main.removeCallbacksAndMessages(COUNT)
        voice.pause()
        if (LayoutClient.listener === this) LayoutClient.clear(this)
        overlay.countdown = 0
    }

    fun onFocus(has: Boolean) { focused = has; refresh() }

    /** 지휘봉·음성을 끈다. [release] 와 달리 다시 켤 수 있다. */
    fun pause() {
        if (wanted) setWanted(false)
        stop(); overlay.clear(); updateUi()
    }

    fun release() {
        released = true; wanted = false; jarvisOn = false
        hub?.release(app.linkbridge.core.PointerKind.WAND)
        stop(); voice.release()
        overlay.clear()
        updateUi()
    }

    fun onPermissionResult(code: Int, granted: Boolean) = voice.onPermissionResult(code, granted)
    /** 음성 입력 창(시스템)이 떠 있는가: 그동안 화면이 가려져도 세션을 끝내지 않는다. */
    val voiceDialogOpen: Boolean get() = voice.dialogOpen
    fun onActivityResult(code: Int, resultCode: Int, data: android.content.Intent?) = voice.onActivityResult(code, resultCode, data)

    // ── 센서 이벤트 ──
    override fun onSensorChanged(e: SensorEvent) {
        if (!running) return
        val t = e.timestamp / 1_000_000
        when (e.sensor.type) {
            Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR -> {
                if (counting || e.values.size < 3) return
                val w = if (e.values.size >= 4) e.values[3] else AirMath.wFromVector(e.values[0], e.values[1], e.values[2])
                handle(engine.onRotation(t, w, e.values[0], e.values[1], e.values[2]))
            }
            Sensor.TYPE_LINEAR_ACCELERATION -> if (!counting && e.values.size >= 3) handle(engine.onAccel(t, e.values[0], e.values[1], e.values[2]))
            Sensor.TYPE_ACCELEROMETER -> if (!counting && e.values.size >= 3) {
                val a = gravity.feed(e.values[0], e.values[1], e.values[2]); handle(engine.onAccel(t, a[0], a[1], a[2]))
            }
        }
    }

    override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {}

    /** 지휘봉으로 가리키거나 휘두르는 동안은 '쓰는 중'이라 알린다(미래 터치의 1분 무조작 자동 잠금이 쓰는 도중에 걸리지 않게). */
    var onUse: (() -> Unit)? = null

    private fun handle(outs: List<WandOut>) {
        for (o in outs) when (o) {
            is WandOut.Move -> {
                // 센서 주기마다 불리는 떨림 수준의 이동은 '쓰는 중'으로 치지 않는다(자동 잠금이 영영 안 걸리지 않게).
                if (useGate.moved(o.pos.nx, o.pos.ny)) onUse?.invoke()
                lastPos = o.pos
                if (!fingerBlocked() && absYield.allow(SystemClock.uptimeMillis(), o.pos)) send(listOf(ScreenMessages.pointer("move", o.pos.nx, o.pos.ny)))
                overlay.setPointer(o.pos.nx, o.pos.ny)
                updateTarget()
            }
            is WandOut.Swing -> { onUse?.invoke(); onSwing(o.dir, o.action, o.pos) }
            WandOut.Recentered -> {}
        }
    }

    private fun updateTarget() {
        val sc = lastList?.screen
        val t = if (sc != null) HoloModel.hit(boxes, sc, lastPos.nx, lastPos.ny) else null
        if (t?.id != target?.id) { target = t; overlay.targetId = t?.id; overlay.refresh() }
    }

    // ── 휘두르기 동작 ──
    private fun buzz(strong: Boolean) = overlay.performHapticFeedback(if (strong) HapticFeedbackConstants.LONG_PRESS else HapticFeedbackConstants.KEYBOARD_TAP)

    private fun onSwing(dir: AirDir, action: AirAction, pos: AirPos) {
        when (action) {
            is AirAction.Key -> { send(listOf(action.key.event())); overlay.flash(action.label, dir); buzz(false) }
            AirAction.LaserPulse -> { overlay.pulse(); overlay.flash(action.label, dir); buzz(false) }
            else -> windowSwing(dir, action, pos)
        }
    }

    private fun windowSwing(dir: AirDir, action: AirAction, pos: AirPos) {
        val d = device ?: return
        val sc = lastList?.screen
        if (sc == null || !HoloModel.hasRects(lastList)) { overlay.flash("노트북 앱이 오래돼 창 위치를 몰라요", dir); return }
        val t = HoloModel.hit(boxes, sc, pos.nx, pos.ny)
        if (t == null) { overlay.flash("가리킨 창이 없어요", dir); return }
        if (!budget()) { overlay.flash("요청이 너무 잦아요. 잠시 뒤에요", dir); return }
        when (action) {
            AirAction.WinFront -> LayoutClient.windowAction(d, t.id, LayoutMessages.ACTION_FOCUS)
            AirAction.WinMinimize -> LayoutClient.windowAction(d, t.id, LayoutMessages.ACTION_MINIMIZE)
            is AirAction.WinMonitor -> {
                val (m, cell) = HoloModel.placeFor(lastList!!.monitors, t, action.side) ?: run { overlay.flash("모니터 정보를 못 받았어요", dir); return }
                LayoutClient.apply(d, m.index, listOf(cell), listOf(t.id), false)
            }
            else -> return
        }
        overlay.flash(action.label + ": " + t.name.take(20), dir); buzz(true)
    }

    // ── 창 정보 ──
    /** 분당 30회 제한(노트북) 안에서 쓰려고 우리 쪽에서도 24회로 막는다. */
    private fun budget(): Boolean {
        val now = SystemClock.uptimeMillis()
        while (reqTimes.isNotEmpty() && now - reqTimes.first() > 60_000) reqTimes.removeFirst()
        if (reqTimes.size >= 24) return false
        reqTimes.addLast(now); return true
    }

    private fun requestList() {
        val d = device ?: return
        val f = LinkRuntime.peerFeatures(d)
        if (f == null) { status("노트북과 직접 연결이 아니라 창 정보를 못 받아요(가리키기만)"); return }
        if (LayoutMessages.FEATURE !in f) { status("노트북이 창 목록을 지원하지 않거나 [조종 허용]이 꺼져 있어요(가리키기만)"); return }
        if (budget()) LayoutClient.requestList(d)
    }

    private val listTick = object : Runnable {
        override fun run() { if (running) { requestList(); main.postDelayed(this, 6000) } }
    }

    override fun onList(r: LayoutMessages.ListReply) {
        if (!running) return
        if (!r.ok) { status(LayoutMessages.easyError(r.error)); return }
        lastList = r; boxes = HoloModel.boxes(r)
        overlay.screen = r.screen; overlay.boxes = boxes
        status("")
        updateTarget()
    }

    override fun onResult(r: LayoutMessages.ResultReply) {
        if (!running) return
        if (!r.ok) { overlay.flash(LayoutMessages.easyError(r.error)); if (r.error == "list_first") requestList(); return }
        if (r.placed <= 0 && r.kind == "window") overlay.flash("못 했어요(윈도가 막았거나 창이 닫혔어요)")
        requestList() // 바뀐 창 순서·위치를 다시 읽는다
    }

    override fun onFailed(what: String, reason: String) {
        if (running) overlay.flash(if (reason == "timeout") "노트북이 답하지 않아요" else "보내지 못했어요")
    }

    // ── 자비스 ──
    override fun target(): WinBox? = target
    override fun allowed(): Boolean = running && !counting
    override fun beforePermission() = if (voice.dialogOpen) holdForSpeech() else holdForDialog()

    override fun execute(cmd: JarvisCmd, box: WinBox, note: String?): String {
        if (!allowed()) return app.linkbridge.core.JarvisFlow.LOCKED // 실행 직전 재확인(잠금·꺼짐·기준 맞추는 중)
        val d = device ?: return "노트북과 연결이 없어요."
        if (boxes.isNotEmpty() && boxes.none { it.id == box.id }) return "그 창이 사라졌어요. 다시 가리켜 주세요."
        val name = box.name.take(20)
        fun go(what: String, block: () -> Unit): String { if (!budget()) return "요청이 너무 잦아요. 잠시 뒤에 다시 해 주세요."; block(); buzz(true); return "$what: $name" + (note?.let { "\n$it" } ?: "") }
        return when (cmd) {
            JarvisCmd.CLOSE -> {
                val f = LinkRuntime.peerFeatures(d)
                if (f == null || LayoutMessages.FEATURE_CLOSE !in f) "이 노트북 앱은 창 닫기를 지원하지 않아요. 노트북 앱을 업데이트해 주세요."
                else go("닫기 요청(저장 안 한 내용은 그 프로그램이 물어요)") { LayoutClient.windowAction(d, box.id, LayoutMessages.ACTION_CLOSE) }
            }
            JarvisCmd.MINIMIZE -> go("최소화") { LayoutClient.windowAction(d, box.id, LayoutMessages.ACTION_MINIMIZE) }
            JarvisCmd.FRONT -> go("앞으로") { LayoutClient.windowAction(d, box.id, LayoutMessages.ACTION_FOCUS) }
            JarvisCmd.TO_LEFT, JarvisCmd.TO_RIGHT, JarvisCmd.TO_OTHER -> {
                val side = when (cmd) { JarvisCmd.TO_LEFT -> app.linkbridge.core.AirSide.LEFT; JarvisCmd.TO_RIGHT -> app.linkbridge.core.AirSide.RIGHT; else -> null }
                val mons = lastList?.monitors.orEmpty()
                val place = HoloModel.placeFor(mons, box, side)
                if (!HoloModel.hasRects(lastList) || place == null) "노트북 앱이 오래돼 모니터 위치를 몰라요."
                else {
                    val what = if (place.second.w < 10000) (if (side == app.linkbridge.core.AirSide.LEFT) "화면 왼쪽 절반으로" else "화면 오른쪽 절반으로") else if (mons.size < 2) "화면 가득" else cmd.label
                    go(what) { LayoutClient.apply(d, place.first.index, listOf(place.second), listOf(box.id), false) }
                }
            }
            JarvisCmd.ZOOM -> { if (!HoloModel.hasRects(lastList)) "노트북 앱이 오래돼 창 위치를 몰라요." else { openZoom(box.id); "확대 스캔 화면으로 가요: $name" } }
            JarvisCmd.COPY -> go("복사") {
                LayoutClient.windowAction(d, box.id, LayoutMessages.ACTION_FOCUS)
                // 창이 앞으로 온 뒤에 Ctrl+C 를 보낸다(0.4초 기다림). 앞으로 못 왔으면 지금 앞에 있는 창이 복사된다.
                main.postDelayed({ if (running) send(listOf(FtKey("c", listOf("ctrl")).event())) }, 400)
            }
        }
    }

    companion object { private val COUNT = Any(); private const val ROT_PERIOD_US = 8_000 }
}
