package app.linkbridge.ui.future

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
import app.linkbridge.core.FxSendText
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
 * **앱 전체에 하나**다([FxRuntime] 이 만들고 켜고 끈다). 스위치(`*On`)는 사용자의 선택이고 저장돼 앱을 다시 켜도 남는다.
 * 지금 실제로 센서·마이크를 도는지는 [sync] 에 주는 상황(화면·백그라운드·서비스)이 정한다. 설정 화면을 나가도 계속 돈다.
 * 노트북으로 나가는 모든 동작은 [canSend] 를 통과해야 한다(주머니 잠금·가림·엎어 둠이면 막힘).
 */
class FxController(private val app: Context, val prefs: FxPrefs) {
    private val main = Handler(Looper.getMainLooper())
    val sensors = FxSensors(app)

    /** 마지막으로 도구를 켠 노트북. 비었으면 직접 연결된 첫 노트북. */
    var chosen by mutableStateOf(prefs.device)
    val device: String get() = chosen.ifBlank { LinkRuntime.reachable().firstOrNull { !it.viaRelay }?.deviceId.orEmpty() }
    fun choose(d: String) { if (d.isNotBlank() && d != chosen) { chosen = d; prefs.device = d; keys?.stop(); keys = null } }

    // ───── [FxRuntime] 이 넣어 주는 연결부 ─────
    /** 어느 화면이든 눈에 보이게 알린다(배너, 앱이 뒤에 있으면 알림). 둘째 값은 단추(글, 동작). */
    var say: (String, Pair<String, () -> Unit>?) -> Unit = { _, _ -> }
    /** 핸드폰 마우스 열기. true 면 사용자가 단추로 연 것. */
    var openPadRequest: (Boolean) -> Unit = {}
    /** 앱이 화면에 보이는가(클립보드 읽기·다른 화면 열기 제한). */
    var appVisible: () -> Boolean = { true }
    /** 다른 기능이 폰 움직임을 쓰는 중(지휘봉·공중 마우스 등): 휙·눕히기를 쉰다. */
    var motionBusy: () -> Boolean = { false }
    var onChanged: () -> Unit = {}

    val hudViews = ArrayList<FxHudView>()
    private val pens = ArrayList<FxPenView>()
    fun attachPen(v: FxPenView) {
        if (v in pens) return
        v.onStart = { penStart() }
        v.onStroke = { penStroke(it) }
        v.allowed = { penOn && canSend() }
        pens += v
    }
    fun detachPen(v: FxPenView) { v.abort(); pens.remove(v) }
    private fun abortPens() = pens.forEach { it.abort() }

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
    var hudLine by mutableStateOf("")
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

    class Pulled(val url: String?, val title: String, val previous: String?, val until: Long)

    // ───── 엔진 ─────
    private val ctxEngine = FxContextEngine()
    private val fling = FxFlingDetector()
    private val collector = FxStrokeCollector(800)
    private val clap = FxClapDetector()
    private val presence = FxPresenceEngine()
    private val mic = FxMic({ t, rms -> main.post { onMicLevel(t, rms) } }, { why -> main.post { onMicError(why) } })
    private var keys: FxKeys? = null
    private var keysUsedAt = 0L
    private fun keys(): FxKeys = keys ?: FxKeys(device) { problem = it; say(it, null) }.also { keys = it }
    /** 허공 그리기가 연 입력 세션을 놓는다(핸드폰 마우스·화면 보기가 세션을 열 수 있게). */
    fun releaseKeys() { keys?.stop(); keys = null }
    private val clock = SimpleDateFormat("HH:mm", Locale.getDefault())

    private var pendingSend: FxFling.Plan? = null
    private var pendingAt = 0L
    private var lastTick = 0L
    private var lastReq = -100_000L
    private var lastPowerRef: Any? = null; private var lastPowerAt = 0L; private var reqAt = 0L; private var rtt: Long? = null
    private var presenceDeadline = 0L
    private var goneSince = 0L
    private var ticking = false
    private var motionRunning = false
    private var applied: FxSensorPlan? = null
    private var lastRun: String? = null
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

    // ───── 켜고 끄기·상황 맞추기 ─────
    init {
        val on = prefs.enabled
        hudOn = "hud" in on
        autoOn = "auto" in on && sensors.hasAccel
        flingOn = "fling" in on && sensors.hasAccel
        penOn = "pen" in on && sensors.hasGyro
        clapOn = "clap" in on
        presenceOn = "presence" in on
        applyFlingSens()
    }

    /** 지금 상황: [motion] 센서를 돌려도 되는가, [micOk] 마이크를 열어도 되는가. [FxRuntime] 이 화면·백그라운드·권한을 보고 부른다. */
    fun sync(motion: Boolean, micOk: Boolean) {
        motionRunning = motion
        sensors.onAccel = { t, x, y, z -> onAccel(t, x, y, z) }
        sensors.onGyro = { t, x, y, z -> onGyro(t, x, y, z) }
        applySensors()
        if (!motion) {
            // 돌 수 없게 되면(화면 꺼짐 등) 보내려던 것은 보내지 않는다
            abortPens(); collector.clear(); releaseKeys()
            pendingSend = null; flingCountdown = null; presenceAsk = null; locked = false; mode = FxMode.UNKNOWN; ctxEngine.reset(); fling.reset()
        }
        if (clapOn && micOk) { if (!mic.running) startMic() } else if (mic.running) { mic.stop(); clapLevel = 0f }
        val tickWanted = motion && anyOn()
        if (tickWanted && !ticking) {
            ticking = true; lastTick = 0
            if (LinkRuntime.peerFeatures(device)?.contains(CmdMessages.FEATURE) == true) CmdClient.refreshList(device)
            main.post(tick)
        } else if (!tickWanted && ticking) { ticking = false; main.removeCallbacks(tick) }
    }

    /** 사용자가 스위치를 바꿨다: 선택을 저장하고 적용한다. */
    fun userSet(page: String, on: Boolean) {
        problem = null
        when (page) {
            "hud" -> setHud(on); "auto" -> setAuto(on); "fling" -> setFling(on); "pen" -> setPen(on); "presence" -> setPresence(on)
            "clap" -> if (!setClap(on)) { problem = clapMsg; return }
        }
        prefs.remember(page, on)
        onChanged()
    }

    fun allOff() = listOf("hud", "auto", "fling", "pen", "clap", "presence").forEach { if (isOn(it)) userSet(it, false) }

    fun isOn(page: String) = when (page) { "hud" -> hudOn; "auto" -> autoOn; "fling" -> flingOn; "pen" -> penOn; "clap" -> clapOn; "presence" -> presenceOn; else -> false }

    /** 켜진 기능 이름(알림에 표시). */
    fun onLabels(): List<String> = listOfNotNull(
        "상태판".takeIf { hudOn }, "눕히면 마우스".takeIf { autoOn }, "던지기".takeIf { flingOn },
        "허공 그리기".takeIf { penOn }, "박수".takeIf { clapOn }, "자리 지킴이".takeIf { presenceOn },
    )

    /** 켜진 기능에 맞게 센서를 다시 켠다(계획이 같으면 그대로: 다시 등록하지 않는다). */
    private fun applySensors() {
        val plan = if (motionRunning) FxSensorPlan.of(hudOn, autoOn, flingOn, penOn, clapOn, presenceOn) else null
        if (plan == applied) return
        applied = plan
        if (plan == null || !(plan.accel || plan.gyro || plan.prox || plan.light)) sensors.stop()
        else sensors.start(needAccel = plan.accel, needGyro = plan.gyro, needProx = plan.prox, needLight = plan.light)
        lastGyroT = 0
    }

    private fun applyFlingSens() { fling.thresholdMs2 = when (prefs.flingSens) { 1 -> 11f; 3 -> 5.5f; else -> 7.5f } }

    fun setAuto(on: Boolean) {
        autoOn = on; justOn = on
        if (on) prefs.autoOpenPad = true
        mode = FxMode.UNKNOWN; ctxEngine.reset()
        if (!on) locked = false
        applySensors()
    }
    /** '눕히면 마우스'를 방금 켰고 아직 자세를 못 읽었다. */
    private var justOn = false
    fun setFling(on: Boolean) {
        flingOn = on; fling.reset(); pendingSend = null; flingCountdown = null; pulled = null
        applyFlingSens()
        flingMsg = if (on) "켜졌어요. 폰 윗면이 노트북을 향하게 들고, 잠깐 가만히 있다가 앞으로 휙 = 보내기, 몸 쪽으로 휙 = 가져오기. 이 앱이 화면에 있을 때만 돼요." else ""
        applySensors()
    }
    fun setPen(on: Boolean) {
        penOn = on; abortPens(); collector.clear(); penMsg = ""
        if (!on) releaseKeys()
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
    fun setHud(on: Boolean) { hudOn = on; lastReq = -100_000L; if (!on) hudLine = ""; applySensors() }

    /** 켜진 기능이 마이크·카메라·센서를 쓰는 동안 화면 맨 위에 보일 한 줄(없으면 null). */
    val usageLine: String? get() = UseSummary.line(mic = clapOn, camera = presenceOn, motion = autoOn || flingOn || penOn)

    /** 마이크 스레드가 도중에 멈췄다(다른 앱이 마이크를 가져감·읽기 오류). 스위치를 끄고 이유를 보인다. */
    private fun onMicError(why: String) {
        if (!clapOn) return
        clapOn = false; clapLevel = 0f; clap.reset()
        clapMsg = "박수 듣기가 멈췄어요: $why 다시 켜 주세요."
        problem = clapMsg
        prefs.remember("clap", false)
        say(clapMsg, null)
        applySensors()
        onChanged()
    }

    private fun startMic(): Boolean {
        val ok = mic.start()
        if (!ok) clapMsg = mic.fail ?: "마이크를 켜지 못했어요."
        else clapMsg = "박수 두 번을 기다리는 중… (소리는 저장하지 않아요)"
        return ok
    }

    // ───── 센서 입력 ─────
    private fun onAccel(t: Long, x: Float, y: Float, z: Float) {
        if (motionBusy()) { fling.reset(); return }
        if (autoOn) {
            val ch = ctxEngine.feed(t, x, y, z, sensors.gyroMag, sensors.near, sensors.lux)
            if (ch != null) onModeChanged(ch)
        }
        if (FxFling.listens(flingOn, canSend(), appVisible())) fling.feed(t, x, y, z)?.let { onFling(it) } else fling.reset()
    }

    private fun onGyro(t: Long, gx: Float, gy: Float, gz: Float) {
        val pen = pens.firstOrNull { it.down }
        if (!penOn || pen == null) { lastGyroT = t; return }
        if (!canSend()) { pen.abort(); penMsg = sendBlockedWhy(); return }
        val dt = if (lastGyroT == 0L) 0f else (t - lastGyroT) / 1000f
        lastGyroT = t
        // 폰을 눕혀 겨누면 좌우는 z 축, 세워 들면 y 축 회전이다: 더 큰 쪽을 쓴다.
        val (dx, dy) = AirMouseMath.delta(gx, gy, if (kotlin.math.abs(gy) > kotlin.math.abs(gz)) gy else gz, 0, dt, 1.0f)
        pen.feed(dx, dy)
    }

    private fun onModeChanged(m: FxMode) {
        val previous = mode
        mode = m; modeInfo = m.suggest
        buzz(app, if (m == FxMode.POCKET) 120 else 30)
        locked = m == FxMode.POCKET
        if (m == FxMode.POCKET) { abortPens(); pendingSend = null; flingCountdown = null; presenceAsk = null }
        // 화면을 바꾸는 것은 '눕히면 마우스' 하나뿐이다(다른 기능을 멋대로 켜지 않는다).
        if (FxFlip.toPad(previous, m) && prefs.autoOpenPad) openPad()
        // 이미 눕혀 둔 채 켰으면 자세가 바뀌지 않아 아무 일도 없어 보인다: 어떻게 하는지 알려 준다.
        else if (FxFlip.alreadyFlat(justOn, previous, m) && appVisible()) say("이미 눕혀져 있어요. 한 번 들었다가 다시 눕히면 마우스가 열려요.", "마우스 열기" to { openPad(true) })
        if (m != FxMode.UNKNOWN) justOn = false
    }

    private fun openPad(asked: Boolean = false) {
        abortPens(); releaseKeys() // 그리던 획·입력 세션을 놓고 넘어간다
        openPadRequest(asked)
    }

    // ───── 던져서 보내기/가져오기 ─────
    /** 흔들지 않고 단추로 같은 동작을 한다. */
    fun flingNow(push: Boolean) { if (canSend()) onFling(if (push) FxFlingKind.PUSH else FxFlingKind.PULL) else flingSay(sendBlockedWhy()) }

    private fun flingSay(s: String, action: Pair<String, () -> Unit>? = null) { flingMsg = s; say(s, action) }

    private fun onFling(k: FxFlingKind) {
        buzz(app, 40)
        when (k) {
            FxFlingKind.PUSH -> {
                // 안드로이드는 앱이 화면에 없으면 클립보드를 읽지 못하게 한다.
                if (!appVisible()) { flingSay("보내려면 LinkBridge 를 화면에 띄워 주세요."); return }
                val plan = FxFling.planPush(clipText())
                if (plan is FxFling.Plan.Refuse) { flingSay(plan.why); return }
                pendingSend = plan; pendingAt = SystemClock.elapsedRealtime() + FxFling.UNDO_MS
                flingSay(
                    when (plan) {
                        is FxFling.Plan.OpenUrl -> "곧 노트북에서 열어요: ${plan.url.take(60)}"
                        is FxFling.Plan.ClipText -> "곧 노트북 클립보드로 보내요: ${plan.text.take(40)}${if (plan.text.length > 40) "…" else ""}"
                        else -> ""
                    },
                    "되돌리기" to { undoSend() },
                )
            }
            FxFlingKind.PULL -> pull()
        }
    }

    fun undoSend() { pendingSend = null; flingCountdown = null; flingSay("되돌렸어요. 보내지 않았어요.") }

    private fun doSend(plan: FxFling.Plan) {
        val f = LinkRuntime.peerFeatures(device)
        when (plan) {
            is FxFling.Plan.OpenUrl -> {
                if (f == null || CmdMessages.FEATURE !in f) { flingSay("노트북과 같은 Wi-Fi로 연결해 주세요."); return }
                if (CmdClient.safeAction(device, "open_url", plan.url, "$TAG_FLING: 주소 열기")) flingMsg = "" else flingSay(BUSY)
            }
            is FxFling.Plan.ClipText -> {
                if (f == null || QuickMessages.FEATURE_CLIP !in f) { flingSay("노트북과 같은 Wi-Fi로 연결해 주세요."); return }
                val req = QuickMessages.newReq()
                flingMsg = "보내는 중…"
                QuickClient.send(device, req, QuickMessages.text(req, QuickMessages.Kind.CLIP_TEXT, plan.text)) { r -> flingSay(QuickMessages.easy(r.status)) }
            }
            else -> {}
        }
    }

    /** 노트북의 지금 주소(브라우저가 없으면 클립보드 글)를 가져온다. 확장·전용 창 없이 노트북 앱이 직접 읽는다. */
    private fun pull() {
        val f = LinkRuntime.peerFeatures(device) ?: run { flingSay("노트북과 같은 Wi-Fi로 연결해 주세요."); return }
        if (WebMessages.FEATURE_PULL !in f) { flingSay("노트북 앱을 최신으로 업데이트해 주세요."); return }
        flingMsg = "노트북에서 가져오는 중…"
        val req = WebMessages.newReq()
        WebControlClient.command(device, req, "pull_url", WebMessages.pullUrl(req)) { r ->
            val got = r.pull
            if (!r.ok || got == null) {
                flingSay(
                    when (r.status) {
                        "disabled" -> "노트북 앱 [조종 허용] > 웹 조작 스위치를 켜 주세요."
                        "no_link", "send_failed", "no_answer" -> "노트북 연결을 확인하고 다시 눌러 주세요."
                        else -> r.message?.takeIf { it.isNotBlank() }?.take(100) ?: "잠시 뒤 다시 눌러 주세요."
                    },
                )
                return@command
            }
            val url = got.url
            val value = url ?: got.text ?: return@command
            val prev = if (appVisible()) clipText() else null
            setClip(value)
            pulled = Pulled(url, got.title.ifBlank { value.take(60) }, prev, SystemClock.elapsedRealtime() + FxFling.UNDO_MS)
            buzz(app, 30)
            flingSay(
                if (url != null) "가져왔어요: ${url.take(60)}" else "노트북에서 복사한 글을 가져왔어요.",
                if (url != null) "열기" to { openPulled() } else null,
            )
        }
    }

    fun undoPull() { pulled?.let { p -> setClip(p.previous ?: ""); }; pulled = null; flingSay("되돌렸어요. 클립보드를 원래대로 했어요.") }
    fun openPulled() { pulled?.url?.let { u -> runCatching { app.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(u)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } } }

    private fun clipText(): String? = runCatching { app.getSystemService(ClipboardManager::class.java)?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(app)?.toString() }.getOrNull()
    private fun setClip(s: String) { runCatching { app.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("LinkBridge", s)) } }

    // ───── 허공 그리기 ─────
    fun penStart() { collector.strokeStart(SystemClock.elapsedRealtime()); lastGyroT = 0; keysUsedAt = SystemClock.elapsedRealtime(); keys().ensure() }
    fun penStroke(s: FxStrokePts) { collector.strokeEnd(s, SystemClock.elapsedRealtime()) }

    private fun penSay(s: String) { penMsg = s; say(s, null) }

    private fun penResolve(strokes: List<FxStrokePts>) {
        val r = FxStrokeRecognizer.recognize(strokes)
        val g = r.glyph
        if (g == null) { penSay("못 알아봤어요: ${r.why}"); buzz(app, 15); return }
        val a = FxGlyphMap.act(g, prefs.penOff)
        if (a == null) { penSay("${g.label}: 이 모양은 꺼져 있어요."); return }
        if (!canSend()) { penSay(sendBlockedWhy()); return }
        when (a) {
            is FxGlyphMap.Act.Key -> { keysUsedAt = SystemClock.elapsedRealtime(); penSay(if (keys().send(a.key)) "${g.label} → ${a.label}" else "${g.label}: 연결 준비 중이에요. 한 번 더 그려 주세요.") }
            is FxGlyphMap.Act.Safe -> {
                val f = LinkRuntime.peerFeatures(device)
                if (f == null || CmdMessages.FEATURE !in f) { penSay("${g.label}: 노트북과 같은 Wi-Fi로 연결해 주세요."); return }
                penSay(if (CmdClient.safeAction(device, a.action, "", "$TAG_PEN: ${a.label}")) "${g.label} → ${a.label}" else BUSY)
            }
        }
        buzz(app, 40)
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
            if (!canSend()) { clapMsg = sendBlockedWhy(); say(clapMsg, null); return }
            val a = FxClapAction.values()[prefs.clapAction.coerceIn(0, FxClapAction.values().size - 1)]
            buzz(app, 50)
            val f = LinkRuntime.peerFeatures(device)
            if (f == null || CmdMessages.FEATURE !in f) { clapMsg = "박수를 들었어요. 노트북과 같은 Wi-Fi로 연결해 주세요."; say(clapMsg, null); return }
            clapMsg = if (CmdClient.safeAction(device, a.safe, "", "$TAG_CLAP: ${a.label}")) "박수 두 번 → ${a.label} 보냄" else BUSY
            say(clapMsg, null)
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
            FxPresenceEngine.Event.SUGGEST_LOCK -> { presenceAsk = 10; presenceDeadline = t + 10_000; presenceMsg = "자리를 비우신 것 같아요."; buzz(app, 60); say("자리를 비우셨나요? 노트북을 잠글까요?", "잠그기" to { lockLaptop() }) }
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
        if (!canSend()) { presenceMsg = sendBlockedWhy(); say(presenceMsg, null); return }
        val f = LinkRuntime.peerFeatures(device)
        if (f == null || CmdMessages.FEATURE !in f) { presenceMsg = "노트북과 같은 Wi-Fi로 연결해 주세요."; say(presenceMsg, null); return }
        presenceMsg = if (CmdClient.safeAction(device, "lock", "", "$TAG_PRESENCE: 노트북 잠그기")) "잠금 요청을 보냈어요." else BUSY
        say(presenceMsg, null)
    }
    fun dismissAsk() { presenceAsk = null }

    fun cameraFailed(msg: String) { presenceOn = false; presenceMsg = msg; prefs.remember("presence", false); say(msg, null); onChanged() }

    // ───── 주기 일(0.1초) ─────
    private val tick = object : Runnable {
        override fun run() {
            if (!ticking) return
            val now = SystemClock.elapsedRealtime()
            // 허공 그리기: 획 모으기
            collector.poll(now)?.let { penResolve(it) }
            // 휙 보내기 대기
            pendingSend?.let { p ->
                val left = ((pendingAt - now + 999) / 1000).toInt()
                if (now >= pendingAt) { pendingSend = null; flingCountdown = null; if (canSend()) doSend(p) else flingSay(sendBlockedWhy()) } else flingCountdown = left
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
            // 그리기가 연 입력 세션은 10초 안 쓰면 닫는다(다른 화면이 세션을 열 수 있게).
            if (keys != null && now - keysUsedAt > 10_000 && pens.none { it.down }) releaseKeys()
            reportCommand()
            main.postDelayed(this, 100)
        }
    }

    /** 보낸 명령이 노트북에서 어떻게 됐는지(승인 기다림·꺼짐·실패)를 어느 화면에서든 알린다. */
    private fun reportCommand() {
        val r = CmdClient.run ?: return
        if (listOf(TAG_FLING, TAG_PEN, TAG_CLAP, TAG_PRESENCE).none { r.label.startsWith(it) }) return
        val key = r.req + r.phase
        if (key == lastRun) return
        lastRun = key
        if (r.phase == CmdClient.Phase.WAITING || r.phase == CmdClient.Phase.DONE || r.phase == CmdClient.Phase.ERROR) say(FxSendText.line(FxSendText.Phase.valueOf(r.phase.name), r.message), null)
    }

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
        val bat = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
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
        hudViews.forEach { it.setCells(cells, clock.format(Date())) }
        hudLine = cells.filter { it.id == "battery" || it.id == "cpu" }.joinToString(" · ") { "${it.title} ${it.value}" }
        hudNote = if (feats == null) "노트북과 연결이 없어요" else ""
    }
}
