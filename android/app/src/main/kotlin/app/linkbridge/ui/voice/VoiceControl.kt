package app.linkbridge.ui.voice

import android.os.VibrationEffect
import android.os.Vibrator
import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.linkbridge.AppVisibility
import app.linkbridge.VoiceActivity
import app.linkbridge.core.LayoutMessages
import app.linkbridge.core.PhoneAiBrain
import app.linkbridge.core.VoiceLook
import app.linkbridge.core.Platform
import app.linkbridge.core.VoiceMessages
import app.linkbridge.core.VoiceNote
import app.linkbridge.core.VoiceOp
import app.linkbridge.core.VoiceRoutine
import app.linkbridge.core.VoiceStep
import app.linkbridge.core.VoiceTaught
import app.linkbridge.core.VoiceToday
import app.linkbridge.link.LayoutClient
import app.linkbridge.link.LinkRuntime
import app.linkbridge.link.VoiceClient
import app.linkbridge.ui.PhoneAiModel
import app.linkbridge.ui.future.FxRuntime
import app.linkbridge.ui.openAppSettings
import java.util.concurrent.CopyOnWriteArrayList

/**
 * '말로 조작'을 앱 전체에서 하나만 돌리는 곳: 한 번 켜면 앱 안의 어느 화면으로 옮겨도 계속 듣고, 끌 때까지 이어진다.
 * 앱이 뒤로 가면 마이크를 놓고, 돌아오면 이어 듣는다. 다른 기능이 마이크를 쓰면 비켜 준다([FxRuntime.holdMic]).
 * 판단은 [VoiceBrain]·[app.linkbridge.core.VoiceListen]이 하고 여기서는 마이크 권한·화면 수명·노트북 연결만 잇는다.
 */
object VoiceControl : Application.ActivityLifecycleCallbacks {
    /** 마이크 허락 창의 번호(화면들이 제 권한 답과 헷갈리지 않게). */
    const val REQ_MIC = 4120
    private const val NO_SERVICE = "이 폰에는 말 인식 서비스가 없어요. 'Google' 앱을 켜고 업데이트해 주세요."
    private const val NO_MIC = "마이크 허락이 필요해요"
    private const val OLD_FOR_READING = "노트북 앱을 새 버전으로 바꿔야 화면 글을 읽을 수 있어요."
    private const val OLD_FOR_FLOW = "노트북 앱을 새 버전으로 바꿔야 이 일을 할 수 있어요."
    val NOT_LINKED = VoiceProblem("노트북 연결 안 됨", "[연결] 탭에서 노트북을 연결해 주세요. 연결되면 바로 쓸 수 있어요.", "노트북이 연결되어 있지 않습니다.")
    private val FAR = VoiceProblem("노트북과 같은 Wi-Fi가 아니에요", "폰과 노트북을 같은 Wi-Fi에 연결해 주세요. 연결되면 바로 쓸 수 있어요.", "노트북과 같은 와이파이가 아닙니다.")

    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Application
    private val ear by lazy { PhoneEar(app) }
    private val mouth by lazy { PhoneMouth(app, main, beepLeft = { ear.beepLeft() }, before = { ear.unhush() }, calling = ::calling) { none -> made?.noVoice(none) } }
    private var made: VoiceBrain? = null
    private fun prefs() = app.getSharedPreferences("voice", android.content.Context.MODE_PRIVATE)
    private const val KEY_SPEAK = "speak"
    const val KEY_BUZZ = "buzz"
    private const val KEY_TAUGHT = "taught"
    /** 배운 말. 폰에만 둔다(이 앱은 백업하지 않는다). */
    private val taught = VoiceTaught.Book({ prefs().getString(KEY_TAUGHT, "") }, { prefs().edit().putString(KEY_TAUGHT, it).apply() })

    private const val KEY_STUDY = "study"
    /** "공부" 한마디로 할 일. 폰에만 둔다. */
    private val study = VoiceRoutine.Book({ prefs().getString(KEY_STUDY, "") }, { prefs().edit().putString(KEY_STUDY, it).apply() })

    private const val KEY_TODAY = "today"
    /** 오늘 시킨 일. 폰에 그날만 둔다. */
    private val today = VoiceToday.Book({ prefs().getString(KEY_TODAY, "") }, { prefs().edit().putString(KEY_TODAY, it).apply() }, { java.time.LocalDateTime.now() })

    /** 대화하는 머리(이지스). 켜져 있는 동안만 메모리에 있다. */
    private val talk by lazy { AegisTalk(app, main) }

    /** 규칙(이지스)이 먼저, 모르는 것은 받아 둔 AI가. AI가 없으면 규칙만 답한다. */
    private val brains by lazy { PhoneAiBrain(talk, PhoneAiModel) { ms, f -> main.postDelayed(f, ms) } }

    /** '소리로 대답'을 켜고 끈다(기억한다). */
    fun speak(on: Boolean) { prefs().edit().putBoolean(KEY_SPEAK, on).apply(); brain.speak(on); if (on) mouth.warm() }
    /** 짧은 진동. 소리는 마이크가 다시 듣고, 띵 소리는 거슬려서 쓰지 않는다. */
    private fun buzz(c: VoiceCue) {
        if (!prefs().getBoolean(KEY_BUZZ, true)) return
        val times = when (c) { VoiceCue.HEARD -> longArrayOf(0, 30); VoiceCue.DONE -> longArrayOf(0, 30, 80, 30); VoiceCue.MISSED -> longArrayOf(0, 220) }
        runCatching { app.getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createWaveform(times, -1)) }
    }
    /** 화면을 만졌다: 말하던 것을 그친다. */
    fun hush() { made?.hush() }
    /** 화면을 톡 쳤다: 말을 그치고 바로 듣는다. */
    fun tapped() { made?.called() }
    /** 화면을 그리기 전에 기억해 둔 스위치를 [ui]에 넣는다. */
    fun loadSpeak() { val on = prefs().getBoolean(KEY_SPEAK, true); if (made == null) ui = ui.copy(speak = on, mine = ui.mine.copy(taught = taught.all(), study = study.all())) }

    private val brain: VoiceBrain get() = made ?: VoiceBrain(ear, laptop, SystemClock::elapsedRealtime, mouth = mouth, clock = PhoneClock(app)).also { b ->
        made = b
        b.onChange = ::changed
        b.cue = ::buzz
        b.pointer = object : VoicePointer {
            override fun grab() = pointer?.grab()
            override fun act(target: Any, alternatives: List<String>) = pointer?.act(target, alternatives)
        }
        VoiceClient.onState = b::state
        VoiceClient.onPic = b::pic
        b.sight = PhoneSight(PhoneAiModel)
        b.talk = brains
        b.speak(prefs().getBoolean(KEY_SPEAK, true))
        b.taught = taught
        b.today = today
        b.study = study
    }

    /** 화면이 읽는 상태. */
    var ui by mutableStateOf(VoiceUi()); private set
    val on: Boolean get() = made?.on == true
    /** 화면 둘러보기 시험이 여러 모습을 찍을 때만 쓴다. */
    internal fun showForTest(u: VoiceUi) { ui = u }

    /** 폰으로 창을 가리키는 동안의 창구([app.linkbridge.ui.future.AirWand]가 넣는다). */
    var pointer: VoicePointer? = null

    /** 켜짐·글이 바뀔 때마다(View 화면의 단추를 다시 그리는 데 쓴다). */
    private val watchers = CopyOnWriteArrayList<() -> Unit>()
    fun watch(w: () -> Unit) { if (w !in watchers) watchers.add(w) }
    fun unwatch(w: () -> Unit) { watchers.remove(w) }

    private var wantAfterPermission = false
    private var wasOn = false

    fun install(a: Application) {
        app = a
        a.registerActivityLifecycleCallbacks(this)
        today.list() // 지난 날의 것은 지운다
        BeepHush(a, main).restore()
        dropStopWord(a)
        PhoneMouth.restore(a)
        PhoneAiModel.install(a)
        AppVisibility.addOnHidden { made?.hidden(true) }
        FxRuntime.onMicHolds = { made?.otherMic(FxRuntime.micHeldByOther(this)) }
    }

    /** 쓸 수 없는 이유. 쓸 수 있으면 null. */
    fun reason(): String? = if (ear.supported) null else NO_SERVICE

    fun micGranted() = app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun toggle(act: Activity) { if (on) turnOff() else turnOn(act) }

    /** 없앤 "이지스" 멈춤 엔진이 예전 판에서 남긴 모델 파일(수백 MB)과 설정을 지운다. */
    private fun dropStopWord(a: android.content.Context) {
        a.getSharedPreferences("voice", android.content.Context.MODE_PRIVATE).edit().remove("stop_word").remove("stop_word_loading").apply()
        val old = java.io.File(a.filesDir, "stopword")
        if (old.exists()) kotlin.concurrent.thread(name = "stopword-drop") { old.deleteRecursively() }
    }

    /** 켠다. 마이크 권한이 없으면 그때 한 번 묻고, 허락하면 바로 듣는다. */
    fun turnOn(act: Activity) {
        if (on) return
        reason()?.let { if (act !is VoiceActivity) FxRuntime.tell(it); brain.noEar(it); return }
        if (!micGranted()) {
            wantAfterPermission = true
            act.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        brain.otherMic(FxRuntime.micHeldByOther(this))
        brain.hidden(!AppVisibility.visible)
        brain.call(calling())
        if (brain.ui.speak) mouth.warm()
        brain.turnOn()
    }

    fun turnOff() { made?.turnOff() }

    /** 보기·예시를 눌렀거나 음성 입력 창으로 말했다. */
    fun said(alternatives: List<String>, spoken: Boolean = false) { if (brain.ui.speak) mouth.warm(); brain.said(alternatives, spoken) }
    fun addStudy(sentence: String) = brain.addStudy(sentence)
    fun removeStudy(i: Int) = brain.removeStudy(i)
    fun clearToday() = brain.clearToday()
    fun closeToday() = brain.closeToday()
    /** 따라 하기 연습: 시작·건너뛰기·그만. */
    fun practice(tap: PracticeTap) = brain.practice(tap)
    fun drill(tap: PracticeTap) = brain.drill(tap)
    /** 배운 말 하나를 지운다. */
    fun forget(said: String) = brain.forget(said)
    fun clearLost() = brain.clearLost()
    fun choose(i: Int) = brain.choose(i)
    /** 아직 못 맞춘 알람을 맞춘다. */
    fun lateAlarm() { made?.lateAlarm() }

    /** 전화가 울리거나 통화 중인가(권한이 필요 없는 소리 상태로만 본다). */
    private fun calling() = when (app.getSystemService(AudioManager::class.java)?.mode) {
        AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION, 4 /* 통화 걸러 받기 */ -> true
        else -> false
    }

    private val tick = object : Runnable {
        override fun run() { val b = made ?: return; b.call(calling()); b.tick(); if (b.alive) main.postDelayed(this, 1000) }
    }

    private val note = VoiceNote.Sender()
    private val noteBeat = Runnable { tellLaptop() }

    /** 노트북의 작은 답 창: '소리로 대답'을 껐을 때의 답, 그리고 듣고 있다는 신호. 직접 연결이 없으면 폰에만. */
    private fun tellLaptop() {
        main.removeCallbacks(noteBeat)
        val b = made ?: return
        if (b.on) main.postDelayed(noteBeat, VoiceNote.BEAT_MS)
        val d = LinkRuntime.directPeer(VoiceMessages.FEATURE)?.deviceId ?: return
        if (LinkRuntime.peerFeatures(d)?.contains(VoiceNote.FEATURE) != true) return
        note.next(b.on, b.ui.speak, b.ui.reply, SystemClock.elapsedRealtime(), b.ui.heard, b.ui.busy, b.ui.note,
            b.ui.rows.map { r -> when (r.mark) { VoiceUi.Mark.OK -> "✓ "; VoiceUi.Mark.FAIL -> "✗ "; else -> "· " } + r.label + if (r.msg.isEmpty()) "" else " — ${r.msg}" }).forEach { VoiceClient.note(d, it) }
    }

    private fun changed() {
        val b = brain
        ui = b.ui
        tellLaptop()
        if (b.on != wasOn) { wasOn = b.on; if (b.on) { talk.open(); PhoneAiModel.open() } else { mouth.release(); brains.close(); talk.close(); PhoneAiModel.close() }; FxRuntime.holdMic(this, b.on) } // 듣는 동안 박수 듣기가 마이크를 놓는다
        main.removeCallbacks(tick)
        if (b.alive) main.postDelayed(tick, 1000)
        watchers.forEach { it() }
        FxRuntime.redraw()
    }

    // ── 노트북 ──

    private val laptop = object : VoiceLaptop {
        private fun device() = LinkRuntime.directPeer(VoiceMessages.FEATURE)?.deviceId

        override fun problem(): VoiceProblem? {
            val d = device() ?: return if (LinkRuntime.reachable().isEmpty()) NOT_LINKED else FAR
            val f = LinkRuntime.peerFeatures(d) ?: return NOT_LINKED
            return if (VoiceMessages.FEATURE in f) null
            else if (LinkRuntime.peerPlatform(d) == Platform.MACOS) VoiceProblem("이 노트북에서는 안 돼요", "말로 조작은 윈도우 노트북에서만 돼요.")
            else VoiceProblem("노트북 앱이 오래됐어요", "노트북 앱을 업데이트해 주세요. 지금 것은 말로 조작을 몰라요.")
        }
        override fun probe(id: String) { device()?.let { VoiceClient.probe(it, id) } }

        override fun seesIcons() = device()?.let { LinkRuntime.peerFeatures(it)?.contains(VoiceLook.FEATURE) } == true

        override fun run(id: String, steps: List<VoiceStep>, unnamed: Boolean, failed: () -> Unit) {
            val d = device()
            if (d == null) { main.post(failed); return }
            // 옛 노트북 앱은 모르는 것이 섞이면 통째로 거절한다: 누를 쪽은 빼고, 화면 읽기는 까닭을 말한다.
            val reads = LinkRuntime.peerFeatures(d)?.contains(VoiceMessages.OCR_FEATURE) == true
            if (!reads && steps.any { it.op == VoiceOp.READ_SCREEN }) {
                main.post { made?.state(VoiceMessages.State(id, 0, VoiceMessages.St.FAIL, OLD_FOR_READING)) }
                return
            }
            if (LinkRuntime.peerFeatures(d)?.contains(VoiceMessages.FLOW_FEATURE) != true && steps.any { it.op in VoiceMessages.FLOW_OPS }) {
                main.post { made?.state(VoiceMessages.State(id, 0, VoiceMessages.St.FAIL, OLD_FOR_FLOW)) }
                return
            }
            VoiceClient.run(d, id, if (reads) steps else steps.map { it.copy(at = null) }, unnamed, failed)
        }
        override fun cancel(id: String) { device()?.let { VoiceClient.cancel(it, id) } }

        override fun windows(cb: (List<VoiceWindow>?) -> Unit) {
            val d = device()
            // 화면 보기 허용이 꺼져 있으면 창 목록을 못 받는다. 그래도 말로 조작은 되고 창 이름만 모른다.
            if (d == null || LinkRuntime.peerFeatures(d)?.contains(LayoutMessages.FEATURE) != true) { cb(null); return }
            LayoutClient.requestList(d) { r -> cb(r?.takeIf { it.ok }?.windows?.map { VoiceWindow(it.title, it.exe, it.minimized) }) }
        }
    }

    // ── 화면 수명 ──

    override fun onActivityStarted(a: Activity) { made?.hidden(false); if (on) PhoneAiModel.open() }
    override fun onActivityResumed(a: Activity) {
        if (!wantAfterPermission) { if (made?.ui?.needMic == true && micGranted()) brain.needMic(false); return }
        wantAfterPermission = false
        if (micGranted()) { turnOn(a); return }
        brain.needMic(true)
        // 큰 화면에는 단추가 늘 있다. 다른 화면에서는 닫을 때까지 알림을 둔다.
        if (a !is VoiceActivity) FxRuntime.tell(NO_MIC, "허락하러 가기" to { openMicSettings() }, keep = true)
    }

    /** 허락하러 간다. 허락하고 돌아오면 바로 듣는다. */
    fun openMicSettings() { wantAfterPermission = true; app.openAppSettings() }
    override fun onActivityCreated(a: Activity, b: Bundle?) {}
    override fun onActivityPaused(a: Activity) {}
    override fun onActivityStopped(a: Activity) {}
    override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
    override fun onActivityDestroyed(a: Activity) {}
}
