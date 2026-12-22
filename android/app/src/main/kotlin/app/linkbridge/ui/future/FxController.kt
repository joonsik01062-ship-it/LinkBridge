package app.linkbridge.ui.future

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.linkbridge.core.CmdMessages
import app.linkbridge.core.FtKey
import app.linkbridge.core.FxClapAction
import app.linkbridge.core.FxClapDetector
import app.linkbridge.core.FxContextEngine
import app.linkbridge.core.FxContextPolicy
import app.linkbridge.core.FxFlip
import app.linkbridge.core.FxFling
import app.linkbridge.core.FxFlingDetector
import app.linkbridge.core.FxFlingKind
import app.linkbridge.core.FxGlyph
import app.linkbridge.core.FxGlyphMap
import app.linkbridge.core.FxHud
import app.linkbridge.core.FxHudCell
import app.linkbridge.core.FxHudIn
import app.linkbridge.core.FxMode
import app.linkbridge.core.FxPresenceEngine
import app.linkbridge.core.FxSensorPlan
import app.linkbridge.core.UseSummary
import app.linkbridge.core.FxStrokeCollector
import app.linkbridge.core.FxStrokePts
import app.linkbridge.core.FxStrokeRecognizer
import app.linkbridge.core.QuickMessages
import app.linkbridge.core.ToolsBMessages
import app.linkbridge.core.WebMessages
import app.linkbridge.link.CmdClient
import app.linkbridge.link.LinkRuntime
import app.linkbridge.link.QuickClient
import app.linkbridge.link.ToolsBHub
import app.linkbridge.link.WebControlClient
import app.linkbridge.ui.AirMouseMath
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 미래 도구 여섯 가지의 실행 조율: 센서·마이크·노트북 요청을 모아 lbcore 의 순수 판정에 먹이고, 결과를 화면 상태로 낸다.
 * 모든 기능은 이 화면이 **앞에 있을 때만** 돈다([stop] 이 센서·마이크·입력 세션·대기 중인 전송을 모두 푼다/취소한다).
 * 노트북으로 나가는 모든 동작은 [canSend] 를 통과해야 한다(주머니 잠금·가림·엎어 둠이면 막힘).
 */
class FxController(private val act: Activity, val device: String, val prefs: FxPrefs) {
    private val main = Handler(Looper.getMainLooper())
    val sensors = FxSensors(act)
    val hudView = FxHudView(act)
    val penView = FxPenView(act)

    // ───── 화면이 읽는 상태 ─────
    var hudOn by mutableStateOf(false)
    var autoOn by mutableStateOf(false)
    var flingOn by mutableStateOf(false)
    var penOn by mutableStateOf(false)
    var clapOn by mutableStateOf(false)
    var presenceOn by mutableStateOf(false)
    var mode by mutableStateOf(FxMode.UNKNOWN)
    var modeInfo by mutableStateOf("")
    var locked by mutableStateOf(false)
    var hudNote by mutableStateOf("")
    var flingMsg by mutableStateOf("")
    var flingCountdown by mutableStateOf<Int?>(null)
    var pulled by mutableStateOf<Pulled?>(null)
    var pullUndo by mutableStateOf(false)
    var penMsg by mutableStateOf("")
    var clapMsg by mutableStateOf("")
    var clapLevel by mutableStateOf(0f)
    var presenceMsg by mutableStateOf("")
    var presenceAsk by mutableStateOf<Int?>(null)
    var problem by mutableStateOf<String?>(null)

    class Pulled(val url: String, val title: String, val previous: String?, val until: Long)

    // ───── 엔진 ─────
    private val ctxEngine = FxContextEngine()
    private val fling = FxFlingDetector()
    private val collector = FxStrokeCollector(800)
    private val clap = FxClapDetector()
    private val presence = FxPresenceEngine()
    private val mic = FxMic({ t, rms -> main.post { onMicLevel(t, rms) } }, { why -> main.post { onMicError(why) } })
    private val keys = FxKeys(device) { problem = it }
    private val clock = SimpleDateFormat("HH:mm", Locale.getDefault())

    private var pendingSend: FxFling.Plan? = null
    private var pendingAt = 0L
    private var lastTick = 0L
    private var lastReq = -100_000L
    private var lastPowerRef: Any? = null; private var lastPowerAt = 0L; private var reqAt = 0L; private var rtt: Long? = null
    private var presenceDeadline = 0L
    private var goneSince = 0L
    private var running = false
    private var lastGyroT = 0L

    companion object {
        /** 핸드폰 마우스를 '눕히면 마우스'로 열었다는 표시: 세우면 그 화면이 스스로 닫혀 여기로 돌아온다. */
        const val EXTRA_AUTO_FLIP = "auto_flip"
        const val TAG_FLING = "던져서 보내기"
        const val TAG_PEN = "허공 그리기"
        const val TAG_CLAP = "박수 명령"
        const val TAG_PRESENCE = "자리 비움 잠금"
        const val BUSY = "앞에 보낸 명령이 아직 끝나지 않아 보내지 않았어요. 아래 결과를 확인하세요."
    }

    fun anyOn() = hudOn || autoOn || flingOn || penOn || clapOn || presenceOn

    /** 노트북으로 나가도 되는 상태인가. */
    fun canSend(): Boolean = !locked && sensors.near != true && !(autoOn && mode == FxMode.FACE_DOWN)

    fun sendBlockedWhy(): String = when {
        locked -> "주머니 잠금 중이라 보내지 않았어요."
        sensors.near == true -> "폰 앞이 가려져 있어 보내지 않았어요."
        else -> "엎어 둔 상태라 보내지 않았어요."
    }

    // ───── 시작·정지 ─────
    fun start() {
        if (running) return
        running = true
        sensors.onAccel = { t, x, y, z -> onAccel(t, x, y, z) }
        sensors.onGyro = { t, x, y, z -> onGyro(t, x, y, z) }
        applySensors()
        restore()
        // 노트북의 '글과 명령' 상태(꺼짐·승인 방식)를 화면에 보이려고 들어올 때마다 묻는다.
        if (LinkRuntime.peerFeatures(device)?.contains(CmdMessages.FEATURE) == true) CmdClient.refreshList(device)
        if (clapOn && !mic.running) startMic()
        lastTick = 0
        main.removeCallbacks(tick); main.post(tick)
    }

    fun stop() {
        running = false
        main.removeCallbacks(tick)
        sensors.stop(); sensors.onAccel = null; sensors.onGyro = null
        mic.stop(); keys.stop()
        penView.abort(); collector.clear()
        // 화면을 떠나면 보내려던 것은 보내지 않는다
        pendingSend = null; flingCountdown = null; presenceAsk = null
        locked = false; mode = FxMode.UNKNOWN; ctxEngine.reset(); fling.reset()
        // 화면을 떠나면 모든 기능이 멈춘다(켜 둔 선택은 [FxPrefs.enabled] 에 남아 다시 들어오면 되살린다)
        hudOn = false; autoOn = false; flingOn = false; penOn = false; clapOn = false; presenceOn = false; pulled = null; pullUndo = false; clapLevel = 0f
        presenceMsg = ""; clapMsg = ""; flingMsg = ""; penMsg = ""
    }

    /** 켜 두었던 기능을 되살린다(이 화면이 앞에 올 때만). 마이크·카메라는 권한이 이미 있을 때만: 여기서는 권한을 묻지 않는다. */
    private fun restore() {
        val on = prefs.enabled
        fun granted(p: String) = act.checkSelfPermission(p) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if ("hud" in on && !hudOn) setHud(true)
        if ("auto" in on && !autoOn && sensors.hasAccel) setAuto(true)
        if ("fling" in on && !flingOn && sensors.hasAccel) setFling(true)
        if ("pen" in on && !penOn && sensors.hasGyro) setPen(true)
        if ("clap" in on && !clapOn && granted(android.Manifest.permission.RECORD_AUDIO)) setClap(true)
        if ("presence" in on && !presenceOn && granted(android.Manifest.permission.CAMERA)) setPresence(true)
    }

    /** 사용자가 스위치를 바꿨다: 선택을 저장하고 적용한다. */
    fun userSet(page: String, on: Boolean) {
        problem = null
        when (page) {
            "hud" -> setHud(on); "auto" -> setAuto(on); "fling" -> setFling(on); "pen" -> setPen(on); "presence" -> setPresence(on)
            "clap" -> if (!setClap(on)) { problem = clapMsg; return }
        }
        prefs.remember(page, on)
    }

    fun isOn(page: String) = when (page) { "hud" -> hudOn; "auto" -> autoOn; "fling" -> flingOn; "pen" -> penOn; "clap" -> clapOn; "presence" -> presenceOn; else -> false }

    /** 켜진 기능에 맞게 센서를 다시 켠다. */
    fun applySensors() {
        if (!running) return
        val plan = FxSensorPlan.of(hudOn, autoOn, flingOn, penOn, clapOn, presenceOn)
        sensors.start(needAccel = plan.accel, needGyro = plan.gyro, needProx = plan.prox, needLight = plan.light)
        lastGyroT = 0
    }

    fun setAuto(on: Boolean) { autoOn = on; if (!on) { locked = false; mode = FxMode.UNKNOWN; ctxEngine.reset() }; applySensors() }
    fun setFling(on: Boolean) {
        flingOn = on; fling.reset(); pendingSend = null; flingCountdown = null; pulled = null
        fling.thresholdMs2 = when (prefs.flingSens) { 1 -> 11f; 3 -> 5.5f; else -> 7.5f }
        flingMsg = if (on) "켜졌어요. 폰 윗면이 노트북을 향하게 들고, 잠깐 가만히 있다가 앞으로 휙 = 보내기, 몸 쪽으로 휙 = 가져오기. 잘 안 되면 아래 단추를 누르세요." else ""
        applySensors()
    }
    fun setPen(on: Boolean) {
        penOn = on; penView.abort(); collector.clear(); penMsg = ""
        if (on) keys.ensure() else keys.stop()
        applySensors()
    }
    fun setClap(on: Boolean): Boolean {
        clapOn = on; clap.reset()
        if (on && problem?.startsWith("박수 듣기가") == true) problem = null
        if (on) { if (!startMic()) { clapOn = false; applySensors(); return false } } else { mic.stop(); clapLevel = 0f }
        applySensors()
        return true
    }
    fun setPresence(on: Boolean) { presenceOn = on; presence.reset(); presenceAsk = null; presenceMsg = if (on) "얼굴을 찾는 중…" else ""; applySensors() }
    fun setHud(on: Boolean) { hudOn = on; lastReq = -100_000L; applySensors() }

    /** 켜진 기능이 마이크·카메라·센서를 쓰는 동안 화면 맨 위에 보일 한 줄(없으면 null). */
    val usageLine: String? get() = UseSummary.line(mic = clapOn, camera = presenceOn, motion = autoOn || flingOn || penOn)

    /** 마이크 스레드가 도중에 멈췄다(다른 앱이 마이크를 가져감·읽기 오류). 스위치를 끄고 이유를 보인다. */
    private fun onMicError(why: String) {
        if (!clapOn) return
        clapOn = false; clapLevel = 0f; clap.reset()
        clapMsg = "박수 듣기가 멈췄어요: $why 다시 켜 주세요."
        problem = clapMsg
        applySensors()
    }

    private fun startMic(): Boolean {
        val ok = mic.start()
        if (!ok) clapMsg = mic.fail ?: "마이크를 켜지 못했어요."
        else clapMsg = "박수 두 번을 기다리는 중… (소리는 저장하지 않아요)"
        return ok
    }

    // ───── 센서 입력 ─────
    private fun onAccel(t: Long, x: Float, y: Float, z: Float) {
        if (autoOn) {
            val ch = ctxEngine.feed(t, x, y, z, sensors.gyroMag, sensors.near, sensors.lux)
            if (ch != null) onModeChanged(ch)
        }
        if (flingOn && canSend()) fling.feed(t, x, y, z)?.let { onFling(it) }
    }

    private fun onGyro(t: Long, gx: Float, gy: Float, gz: Float) {
        if (!penOn || !penView.down) { lastGyroT = t; return }
        if (!canSend()) { penView.abort(); penMsg = sendBlockedWhy(); return }
        val dt = if (lastGyroT == 0L) 0f else (t - lastGyroT) / 1000f
        lastGyroT = t
        // 폰을 눕혀 겨누면 좌우는 z 축, 세워 들면 y 축 회전이다: 더 큰 쪽을 쓴다.
        val (dx, dy) = AirMouseMath.delta(gx, gy, if (kotlin.math.abs(gy) > kotlin.math.abs(gz)) gy else gz, 0, dt, 1.0f)
        penView.feed(dx, dy)
    }

    private fun onModeChanged(m: FxMode) {
        val previous = mode
        mode = m; modeInfo = m.suggest
        buzz(act, if (m == FxMode.POCKET) 120 else 30)
        locked = m == FxMode.POCKET
        if (m == FxMode.POCKET) { penView.abort(); pendingSend = null; flingCountdown = null; presenceAsk = null }
        // 화면을 바꾸는 것은 '눕히면 마우스' 하나뿐이다(다른 기능을 멋대로 켜지 않는다).
        if (FxFlip.toPad(previous, m) && prefs.autoOpenPad) openPad()
    }

    private fun openPad() {
        if (app.linkbridge.ui.busyNow()) { problem = "화면 열기가 켜져 있어 핸드폰 마우스로 못 바꿨어요. 화면 열기를 끝낸 뒤 다시 눕혀 주세요."; return }
        penView.abort(); keys.stop() // 그리던 획·입력 세션을 놓고 넘어간다
        val i = app.linkbridge.ui.DialMenuView.build(act, app.linkbridge.ui.RingCatalog.CLS_PAD, device) ?: return
        act.startActivity(i.putExtra(EXTRA_AUTO_FLIP, true))
    }

    // ───── 던져서 보내기/가져오기 ─────
    /** 흔들지 않고 단추로 같은 동작을 한다. */
    fun flingNow(push: Boolean) { if (canSend()) onFling(if (push) FxFlingKind.PUSH else FxFlingKind.PULL) else flingMsg = sendBlockedWhy() }

    private fun onFling(k: FxFlingKind) {
        buzz(act, 40)
        when (k) {
            FxFlingKind.PUSH -> {
                val plan = FxFling.planPush(clipText())
                if (plan is FxFling.Plan.Refuse) { flingMsg = plan.why; return }
                pendingSend = plan; pendingAt = SystemClock.elapsedRealtime() + FxFling.UNDO_MS
                flingMsg = when (plan) {
                    is FxFling.Plan.OpenUrl -> "노트북에서 이 주소를 열어요: ${plan.url.take(60)}"
                    is FxFling.Plan.ClipText -> "노트북 클립보드로 보내요: ${plan.text.take(40)}${if (plan.text.length > 40) "…" else ""}"
                    else -> ""
                }
            }
            FxFlingKind.PULL -> pull()
        }
    }

    fun undoSend() { pendingSend = null; flingCountdown = null; flingMsg = "되돌렸어요. 보내지 않았어요." }

    private fun doSend(plan: FxFling.Plan) {
        val f = LinkRuntime.peerFeatures(device)
        when (plan) {
            is FxFling.Plan.OpenUrl -> {
                if (f == null || CmdMessages.FEATURE !in f) { flingMsg = "노트북 앱이 '명령 실행'을 지원하지 않거나 연결이 없어요."; return }
                flingMsg = if (CmdClient.safeAction(device, "open_url", plan.url, "$TAG_FLING: 주소 열기")) "" else BUSY
            }
            is FxFling.Plan.ClipText -> {
                if (f == null || QuickMessages.FEATURE_CLIP !in f) { flingMsg = "노트북 앱이 '글 보내기'를 지원하지 않거나 연결이 없어요."; return }
                val req = QuickMessages.newReq()
                QuickClient.send(device, req, QuickMessages.text(req, QuickMessages.Kind.CLIP_TEXT, plan.text)) { r -> flingMsg = QuickMessages.easy(r.status) }
                flingMsg = "보내는 중…"
            }
            else -> {}
        }
    }

    private fun pull() {
        if (!WebControlClient.supported(device)) { flingMsg = "노트북 앱이 웹 조작을 지원하지 않거나 연결이 없어요."; return }
        flingMsg = "노트북의 현재 탭을 가져오는 중…"
        WebControlClient.requestTabs(device) { r ->
            if (!running || !flingOn) return@requestTabs
            if (r.status != "ok") { flingMsg = WebMessages.statusText(r.status, r.message, r.why, r.whyDetail); return@requestTabs }
            val tab = r.tabs.firstOrNull { it.active && !it.minimized } ?: r.tabs.firstOrNull { it.active }
            val url = tab?.let { FxFling.urlFromTab(it.host, it.path) }
            if (tab == null || url == null) { flingMsg = "노트북에서 지금 보고 있는 웹 탭을 못 찾았어요."; return@requestTabs }
            val prev = clipText()
            setClip(url)
            pulled = Pulled(url, tab.title.take(60), prev, SystemClock.elapsedRealtime() + FxFling.UNDO_MS)
            flingMsg = "가져왔어요. 주소를 폰 클립보드에 넣었어요(검색어 등 ? 뒤는 노트북이 알려 주지 않아요)."
            buzz(act, 30)
        }
    }

    fun undoPull() { pulled?.let { p -> setClip(p.previous ?: ""); }; pulled = null; flingMsg = "되돌렸어요. 클립보드를 원래대로 했어요." }
    fun openPulled() { pulled?.let { p -> runCatching { act.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(p.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } } }

    private fun clipText(): String? = runCatching { act.getSystemService(ClipboardManager::class.java)?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(act)?.toString() }.getOrNull()
    private fun setClip(s: String) { runCatching { act.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("LinkBridge", s)) } }

    // ───── 허공 그리기 ─────
    fun penStart() { collector.strokeStart(SystemClock.elapsedRealtime()); lastGyroT = 0; keys.ensure() }
    fun penStroke(s: FxStrokePts) { collector.strokeEnd(s, SystemClock.elapsedRealtime()) }

    private fun penResolve(strokes: List<FxStrokePts>) {
        val r = FxStrokeRecognizer.recognize(strokes)
        val g = r.glyph
        if (g == null) { penMsg = "못 알아봤어요: ${r.why}"; buzz(act, 15); return }
        val a = FxGlyphMap.act(g, prefs.penOff)
        if (a == null) { penMsg = "${g.label}: 이 모양은 꺼져 있어요."; return }
        if (!canSend()) { penMsg = sendBlockedWhy(); return }
        when (a) {
            is FxGlyphMap.Act.Key -> penMsg = if (keys.send(a.key)) "${g.label} → ${a.label}" else "${g.label}: 노트북 연결을 준비하는 중이에요. 한 번 더 그려 주세요."
            is FxGlyphMap.Act.Safe -> {
                val f = LinkRuntime.peerFeatures(device)
                if (f == null || CmdMessages.FEATURE !in f) { penMsg = "${g.label}: 노트북 앱이 '명령 실행'을 지원하지 않거나 연결이 없어요."; return }
                penMsg = if (CmdClient.safeAction(device, a.action, "", "$TAG_PEN: ${a.label}")) "${g.label} → ${a.label} 보냄(결과는 아래 줄)" else BUSY
            }
        }
        buzz(act, 40)
    }

    /** 그리지 않고 음량 올리기 한 번을 보내 본다(연결·허용 확인). */
    fun testPen() {
        if (!canSend()) { penMsg = sendBlockedWhy(); return }
        penMsg = if (CmdClient.safeAction(device, "volume_up", "", "$TAG_PEN: 음량 올리기")) "시험: 음량 올리기 보냄(결과는 아래 줄)" else BUSY
    }

    fun toggleGlyph(g: FxGlyph) { val cur = prefs.penOff; prefs.penOff = if (g in cur) cur - g else cur + g }

    // ───── 박수 ─────
    private fun onMicLevel(t: Long, rms: Float) {
        if (!clapOn) return
        clapLevel = rms
        if (clap.feed(t, rms)) {
            if (!canSend()) { clapMsg = sendBlockedWhy(); return }
            val a = FxClapAction.values()[prefs.clapAction.coerceIn(0, FxClapAction.values().size - 1)]
            buzz(act, 50)
            val f = LinkRuntime.peerFeatures(device)
            if (f == null || CmdMessages.FEATURE !in f) { clapMsg = "박수를 들었어요. 하지만 노트북 앱이 '명령 실행'을 지원하지 않거나 연결이 없어요."; return }
            clapMsg = if (CmdClient.safeAction(device, a.safe, "", "$TAG_CLAP: ${a.label}")) "박수 두 번 → ${a.label} 보냄(결과는 아래 줄)" else BUSY
        } else if (clap.heard != lastHeard) {
            lastHeard = clap.heard
            if (lastHeard == 1) clapMsg = "박수 한 번 들었어요. 곧바로 한 번 더 치세요."
        }
    }

    private var lastHeard = 0

    /** 박수를 치지 않고 같은 명령을 보내 본다(노트북 스위치가 맞는지 확인). */
    fun testClap() {
        if (!canSend()) { clapMsg = sendBlockedWhy(); return }
        val a = clapAction()
        clapMsg = if (CmdClient.safeAction(device, a.safe, "", "$TAG_CLAP: ${a.label}")) "시험: ${a.label} 보냄(결과는 아래 줄)" else BUSY
    }

    fun cycleClapAction() { prefs.clapAction = FxClapAction.values()[prefs.clapAction.coerceIn(0, 1)].next().ordinal }
    fun clapAction(): FxClapAction = FxClapAction.values()[prefs.clapAction.coerceIn(0, FxClapAction.values().size - 1)]

    // ───── 자리 지킴이 ─────
    /** 카메라 분석 결과(얼굴 수). 메인 스레드로 옮겨 받는다. */
    fun onFaces(faces: Int) {
        if (!presenceOn) return
        val t = SystemClock.elapsedRealtime()
        if (faces > 0) goneSince = 0L else if (goneSince == 0L) goneSince = t
        when (presence.feed(t, faces)) {
            FxPresenceEngine.Event.SUGGEST_LOCK -> { presenceAsk = 10; presenceDeadline = t + 10_000; presenceMsg = "자리를 비우신 것 같아요."; buzz(act, 60) }
            FxPresenceEngine.Event.RETURNED -> { presenceAsk = null; presenceMsg = "돌아오셨네요." }
            null -> if (presenceAsk == null) presenceMsg = if (faces > 0) "얼굴이 보여요 (앉아 계심)" else if (presence.state == FxPresenceEngine.State.AWAY) "자리를 비운 상태예요" else if (presence.state == FxPresenceEngine.State.PRESENT) "얼굴이 안 보여요 ${(t - goneSince) / 1000}초 (20초가 되면 물어요)" else "얼굴을 찾는 중… 앞 카메라가 얼굴을 보게 폰을 세워 주세요"
        }
    }

    /** 얼굴 수를 못 구했다(분석 예외). 연속 실패하면 '모름'으로 두고 자동 잠금·제안을 하지 않는다. */
    fun onFacesUnknown() {
        if (!presenceOn) return
        if (presence.feedFailure(SystemClock.elapsedRealtime())) {
            presenceAsk = null
            presenceMsg = "얼굴 확인이 계속 실패해서 '모름' 상태예요. 이 동안은 자동으로 잠그지 않아요. 카메라를 가렸거나 다른 앱이 쓰는지 봐 주세요."
        }
    }

    fun lockLaptop() {
        presenceAsk = null
        if (!canSend()) { presenceMsg = sendBlockedWhy(); return }
        val f = LinkRuntime.peerFeatures(device)
        if (f == null || CmdMessages.FEATURE !in f) { presenceMsg = "노트북 앱이 '명령 실행'을 지원하지 않거나 연결이 없어요."; return }
        presenceMsg = if (CmdClient.safeAction(device, "lock", "", "$TAG_PRESENCE: 노트북 잠그기")) "잠금 요청을 보냄(실행됐는지는 아래 줄)." else BUSY
    }
    fun dismissAsk() { presenceAsk = null }

    fun cameraFailed(msg: String) { presenceOn = false; presenceMsg = msg }

    // ───── 주기 일(0.1초) ─────
    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            val now = SystemClock.elapsedRealtime()
            // 허공 그리기: 획 모으기
            collector.poll(now)?.let { penResolve(it) }
            // 휙 보내기 대기
            pendingSend?.let { p ->
                val left = ((pendingAt - now + 999) / 1000).toInt()
                if (now >= pendingAt) { pendingSend = null; flingCountdown = null; if (canSend()) doSend(p) else flingMsg = sendBlockedWhy() } else flingCountdown = left
            }
            pullUndo = pulled?.let { now < it.until } == true
            // 자리 비움 제안 카운트다운
            if (presenceAsk != null) {
                val left = ((presenceDeadline - now + 999) / 1000).toInt()
                if (now >= presenceDeadline) { if (prefs.presenceAutoLock) lockLaptop() else { presenceAsk = null; presenceMsg = "제안을 넘겼어요. 노트북은 그대로예요." } } else presenceAsk = left
            }
            // HUD
            if (hudOn && now - lastTick >= 1000) { lastTick = now; hudUpdate(now) }
            if (autoOn) modeInfo = ctxEngine.explain()
            applyKeepOn()
            main.postDelayed(this, 100)
        }
    }

    private var keepOn = false
    private fun applyKeepOn() {
        val want = anyOn()
        if (want != keepOn) { keepOn = want; if (want) act.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else act.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    fun releaseWindow() { if (keepOn) { keepOn = false; act.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) } }

    // ───── HUD 데이터 ─────
    private fun hudUpdate(now: Long) {
        val feats = LinkRuntime.peerFeatures(device)
        // 5초마다 노트북에 상태를 물어본다(기존 배터리·진단 요청 그대로)
        if (feats != null && now - lastReq >= 5000) {
            lastReq = now; reqAt = now
            if (ToolsBMessages.F_POWER in feats) ToolsBHub.powerGet(device)
            if (ToolsBMessages.F_PERF in feats) ToolsBHub.perfList(device)
        }
        val pw = ToolsBHub.power
        if (pw !== lastPowerRef) { if (pw != null) { rtt = (now - reqAt).takeIf { it in 1..8000 }; lastPowerAt = now }; lastPowerRef = pw }
        val pf = ToolsBHub.perf
        val powerWhy = FxHud.whyNoState(feats, ToolsBMessages.F_POWER, if (pw != null && !pw.ok) pw.error else null)
        val perfWhy = FxHud.whyNoState(feats, ToolsBMessages.F_PERF, if (pf != null && !pf.ok) pf.error else null)
        val top = pf?.takeIf { it.ok }?.procs?.firstOrNull()
        val reach = LinkRuntime.reachable().firstOrNull { it.deviceId.equals(device, ignoreCase = true) }
        val bat = act.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val lvl = bat?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1; val scale = bat?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val st = bat?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val phonePct = if (lvl >= 0 && scale > 0) lvl * 100 / scale else null
        val pOk = pw?.takeIf { it.ok }
        val inp = FxHudIn(
            pOk?.percent, pOk?.ac, pOk?.charging == true, pOk?.battery != false,
            pf?.takeIf { it.ok }?.load, top?.name, top?.cpu, top?.memMb,
            if (lastPowerAt > 0) (now - lastPowerAt) / 1000 else null,
            reach?.viaRelay, rtt, phonePct, st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL,
            powerWhy, perfWhy,
        )
        val cells: List<FxHudCell> = FxHud.cells(inp)
        hudView.setCells(cells, clock.format(Date()))
        hudNote = if (feats == null) "노트북과 연결이 없어요" else ""
    }
}
