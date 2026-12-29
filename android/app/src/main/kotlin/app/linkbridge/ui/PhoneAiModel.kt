package app.linkbridge.ui

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentCallbacks2
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.linkbridge.AppVisibility
import app.linkbridge.BuildConfig
import app.linkbridge.MainActivity
import app.linkbridge.R
import app.linkbridge.ai.PhoneModel
import app.linkbridge.core.PhoneAiEngine
import app.linkbridge.core.PhoneAiFile
import app.linkbridge.core.PhoneAiGuard
import app.linkbridge.core.PhoneAiText
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * 받아서 쓰는 AI(Gemma 4 E2B): 파일 받기·지우기와, 말로 조작이 켜져 있는 동안만 메모리에 올렸다 내리기.
 * 파일은 백업되지 않는 앱 전용 폴더(noBackupFilesDir)에 둔다. 인터넷은 사용자가 [받기]를 눌렀을 때만 쓴다.
 * 들은 말과 답은 저장·전송·기록하지 않는다. 화면 상태는 화면 스레드에서만 바꾼다.
 */
object PhoneAiModel : PhoneAiEngine {
    enum class Get { /** 받지 않았다. */ NONE, /** 받는 중. */ GETTING, /** 와이파이를 기다린다. */ WAITING, /** 받은 파일이 맞는지 보는 중. */ CHECKING, /** 멈췄거나 끊겼다. */ PAUSED, READY }
    enum class Power { OFF, LOADING, ON, /** 메모리가 모자라 켜지 않았다. */ NO_MEMORY, /** 켜지지 않는다. */ FAILED, /** 지난번에 앱이 함께 꺼져서 켜지 않는다. */ STOPPED }
    data class Ui(val get: Get = Get.NONE, val got: Long = 0, /** 멈춘 까닭 같은 한 줄. */ val note: String = "", val power: Power = Power.OFF, /** 와이파이가 아니어서 받을지 묻는 중. */ val askData: Boolean = false, /** 그림 부품(GPU)으로 도는 중. */ val gpu: Boolean = false, /** 켠 뒤로 AI가 답한 횟수, 늦거나 안 돼서 규칙이 대신 답한 횟수, 첫 글자까지 걸린 시간들의 가운데(ms). */ val answered: Int = 0, val missed: Int = 0, val firstMs: Long = 0,
        /** 켜지지 않은 까닭 그대로(없으면 빈 글). GPU가 안 돼 CPU로 켰으면 GPU가 안 된 까닭. */ val why: String = "",
        /** 켜는 중에 지금 하는 일과 켜기 시작한 때(elapsedRealtime), 켜는 데 걸린 시간. */ val step: String = "", val since: Long = 0, val loadMs: Long = 0,
        /** 마지막으로 켰을 때 어찌 됐는지(꺼진 뒤에도, 앱을 다시 열어도 남는다). */ val last: String = "",
        /** [AI에게 시험]의 모습. */ val trial: Trial? = null)
    /** 정해 둔 말 하나를 물어본 시험. [error]가 있으면 답을 못 받은 것이다. */
    data class Trial(val busy: Boolean = false, val since: Long = 0, val answer: String = "", val detail: String = "", val error: String = "")

    const val SIZE = PhoneAiFile.SIZE
    private const val JOB = 1_987_004_201
    /** 켤 때 비어 있어야 하는 메모리(AI가 쓸 몫과 폰이 쓸 여유). */
    private const val MEMORY = 1_500_000_000L
    /** 지시문·나눈 말·답을 모두 담는 칸 수. */
    private const val ROOM = 4096

    var ui by mutableStateOf(Ui()); private set
    /** 화면 둘러보기 시험이 여러 모습을 찍을 때만 쓴다. */
    internal fun showForTest(u: Ui) { ui = u }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Context
    private val dir by lazy { File(app.noBackupFilesDir, "ai") }
    private val file by lazy { PhoneAiFile(dir) }
    private val guard by lazy { PhoneAiGuard(File(dir, "mark2"), ::diedSince) }

    fun install(a: Context) {
        app = a.applicationContext
        app.registerComponentCallbacks(object : ComponentCallbacks2 {
            // 앱이 뒤에 있고 폰의 메모리가 모자라다: 내려놓는다. 앱으로 돌아오면 다시 올린다.
            override fun onTrimMemory(level: Int) { if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) unload() }
            override fun onConfigurationChanged(c: Configuration) {}
            @Deprecated("시스템이 부른다") override fun onLowMemory() { if (ui.power != Power.OFF) { unload(); if (want && ui.power == Power.OFF) { ui = ui.copy(power = Power.NO_MEMORY, why = room()); later() } } }
        })
    }

    // ── 마지막으로 켠 결과: 때와 됐는지만 적는다. 들은 말과 답은 적지 않는다. ──

    private val lastFile by lazy { File(dir, "last") }
    private fun last(t: String) {
        val s = java.text.SimpleDateFormat("M월 d일 H시 m분", java.util.Locale.KOREA).format(java.util.Date()) + ": " + t
        runCatching { dir.mkdirs(); lastFile.writeText(s) }
        ui = ui.copy(last = s)
    }

    /** 카드가 보일 때: 디스크에 있는 대로 보인다. */
    fun look() {
        if (ui.get == Get.GETTING || ui.get == Get.CHECKING) return
        val g = when { file.ready != null -> Get.READY; jobWaiting() -> Get.WAITING; file.have > 0 -> Get.PAUSED; else -> Get.NONE }
        ui = ui.copy(get = g, got = file.have, last = if (g == Get.READY) runCatching { lastFile.readText() }.getOrDefault("") else "", power = if (ui.power == Power.OFF && guard.stopped) Power.STOPPED else ui.power, why = if (ui.power == Power.OFF && guard.stopped) died() else ui.why)
    }

    // ── 받기 ──

    @Volatile private var pull: Any? = null
    /** 휴대폰 데이터로도 받겠다고 했다. */
    @Volatile private var dataOk = false

    /** [받기]·[이어받기]. 와이파이가 아니면 먼저 묻는다. */
    fun get(evenData: Boolean = false) {
        if (ui.get == Get.GETTING || ui.get == Get.CHECKING || ui.get == Get.READY) return
        val net = net()
        if (net == null) { ui = ui.copy(note = "인터넷이 안 돼요. 와이파이를 켠 다음 다시 눌러 주세요.", askData = false); return }
        if (!evenData && !free(net)) { ui = ui.copy(askData = true); return }
        if (dir.apply { mkdirs() }.usableSpace < file.need) { ui = ui.copy(note = noSpace(), askData = false); return }
        dataOk = evenData
        ui = ui.copy(get = Get.GETTING, got = file.have, note = "", askData = false)
        if (Build.VERSION.SDK_INT >= 34 && schedule()) return
        pull(null) {}
    }

    fun noData() { ui = ui.copy(askData = false) }

    /** [멈춤]. 받은 데까지는 남는다. */
    fun pause() {
        pull = null
        if (Build.VERSION.SDK_INT >= 34) jobs()?.cancel(JOB)
        ui = ui.copy(get = if (file.have > 0) Get.PAUSED else Get.NONE, got = file.have, note = "")
    }

    /** [지우기]. */
    fun delete() {
        pause()
        endTrial(error = "AI를 지웠어요.")
        val on = want
        close()
        worker.execute { synchronized(file) { file.delete() }; File(dir, "no-eyes2").delete(); lastFile.delete(); File(dir, "mark").delete(); guard.reset(); main.post { ui = Ui(); want = on } }
    }

    /** 뒤 스레드에서 받는다. [done]=끝(true 면 나중에 이어서 해야 한다). [n]=쓸 연결. */
    internal fun pull(n: Network?, done: (Boolean) -> Unit) {
        val me = Any()
        pull = me
        ui = ui.copy(get = Get.GETTING, got = file.have, note = "")
        Thread({
            var seen = 0L
            var wifi = true
            val go = { // 연결은 1초에 한 번만 본다
                val t = android.os.SystemClock.elapsedRealtime()
                if (t - seen > 1_000) { seen = t; wifi = dataOk || net()?.let(::free) != false }
                pull === me && wifi
            }
            val open = { u: URL -> (n?.openConnection(u) ?: u.openConnection()) as HttpURLConnection }
            val end = runCatching { synchronized(file) { file.run(go, open) { got, checking -> main.post { if (pull === me) { ui = ui.copy(get = if (checking) Get.CHECKING else Get.GETTING, got = got); PhoneAiJob.show(got) } } } } }.getOrDefault(PhoneAiFile.End.NO_NET)
            main.post {
                if (pull !== me) { done(false); return@post }
                pull = null
                val left = if (file.have > 0) Get.PAUSED else Get.NONE
                ui = when (end) {
                    PhoneAiFile.End.DONE -> ui.copy(get = Get.READY, got = SIZE, note = "")
                    PhoneAiFile.End.STOPPED -> if (n != null) ui.copy(get = Get.WAITING, got = file.have) else ui.copy(get = left, got = file.have, note = "와이파이가 끊겨서 멈췄어요. 와이파이를 켠 다음 이어받기를 눌러 주세요.")
                    PhoneAiFile.End.NO_SPACE -> ui.copy(get = left, got = file.have, note = noSpace())
                    PhoneAiFile.End.NO_NET -> ui.copy(get = left, got = file.have, note = "인터넷이 끊겨서 멈췄어요. 이어받기를 눌러 주세요.")
                    PhoneAiFile.End.WRONG -> ui.copy(get = Get.NONE, got = 0, note = "받은 파일이 원래 것과 달라서 지웠어요. 다시 받아 주세요.")
                }
                done(end == PhoneAiFile.End.STOPPED)
                if (end == PhoneAiFile.End.DONE) load()
            }
        }, "ai-get").start()
    }

    /** 폰이 받기를 멈추게 했다. [again]=나중에 폰이 다시 시작한다. */
    internal fun halted(again: Boolean) { pull = null; ui = ui.copy(get = if (again) Get.WAITING else if (file.have > 0) Get.PAUSED else Get.NONE, got = file.have) }

    private fun noSpace() = "빈자리가 모자라요. ${gb(maxOf(0, file.need - dir.usableSpace) + 99_000_000)}를 더 비운 다음 눌러 주세요."
    fun gb(b: Long) = String.format(java.util.Locale.ROOT, "%.1fGB", b / 1e9)

    private fun net() = app.getSystemService(ConnectivityManager::class.java)?.let { c -> c.getNetworkCapabilities(c.activeNetwork)?.takeIf { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } }
    private fun free(n: NetworkCapabilities) = n.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)

    private fun jobs() = app.getSystemService(JobScheduler::class.java)
    private fun jobWaiting() = Build.VERSION.SDK_INT >= 34 && jobs()?.getPendingJob(JOB) != null

    /** 앱이 뒤로 가도 폰이 이어 주는, 사용자가 시킨 긴 받기로 맡긴다. */
    @RequiresApi(34)
    private fun schedule(): Boolean = runCatching {
        val j = JobInfo.Builder(JOB, ComponentName(app, PhoneAiJob::class.java)).setUserInitiated(true)
            .setRequiredNetworkType(if (dataOk) JobInfo.NETWORK_TYPE_ANY else JobInfo.NETWORK_TYPE_UNMETERED)
            .setEstimatedNetworkBytes(SIZE - file.have, 0).setExtras(android.os.PersistableBundle().apply { putBoolean("data", dataOk) }).build()
        jobs()?.schedule(j) == JobScheduler.RESULT_SUCCESS
    }.getOrDefault(false)

    internal fun fromJob(data: Boolean) { dataOk = data }

    // ── 켜고 끄기 ──

    private val worker by lazy { Executors.newSingleThreadExecutor { Thread(it, "ai-run") } }
    /** 말로 조작이 켜져 있다. */
    private var want = false
    private var gen = 0
    private var asked = 0
    @Volatile private var askNow = 0
    private var bad = 0
    /** 뒤 스레드가 만들고 닫는다. */
    @Volatile private var model: PhoneModel? = null
    @Volatile private var sees = false

    /** 말로 조작을 켰거나 앱으로 돌아왔다. 파일이 없으면 아무 일도 하지 않는다. */
    fun open() { want = true; look(); load() }

    /** 말로 조작을 껐다: 메모리에서 내린다. 시험 중이면 시험이 끝난 뒤에 내린다. */
    fun close() { want = false; if (!trying) unload() }

    /** 카드의 [다시 켜 보기]. */
    fun again() { guard.again(); fresh = true; ui = ui.copy(power = Power.OFF, why = ""); load() }
    /** 말로 조작이 켜져 있어 [again]이 뜻이 있다. */
    val wanted get() = want
    /** 켜다 만 저장 조각이 남아 다시 켜기를 막을 수 있어, 다시 켤 때 한 번 비운다. */
    private var fresh = false

    // ── 시험 ──

    private var trying = false
    /** 시험으로 물어본 것의 번호. */
    private var trialNo = 0

    /** [AI에게 시험]: 말로 조작이 꺼져 있어도 AI를 켜고 정해 둔 말 하나를 물어, 나오는 글자를 그대로 보인다. */
    fun tryOut() {
        if (trying || ui.get != Get.READY) return
        trying = true
        ui = ui.copy(trial = Trial(busy = true, since = android.os.SystemClock.elapsedRealtime()))
        when (ui.power) {
            Power.ON -> question()
            Power.LOADING -> {}
            else -> again()
        }
    }

    /** 켜기가 끝났다(됐든 안 됐든). */
    private fun settled() {
        if (!trying) return
        if (ui.power == Power.ON) question() else endTrial(error = "켜지지 않았어요. " + ui.why)
    }

    private fun question() {
        val t0 = android.os.SystemClock.elapsedRealtime()
        var first = 0L
        var n = 0
        val sys = PhoneAiText.TALK
        val turns = PhoneAiText.TALK_EXAMPLES + PhoneAi.SENTENCE
        run({ t ->
            if (n == trialNo && n != 0) {
                trialNo = 0
                val all = android.os.SystemClock.elapsedRealtime() - t0
                val said = t?.trim().orEmpty()
                if (said.isEmpty()) endTrial(error = "답이 나오지 않았어요. " + (if (t == null) askWhy else "빈 답이 왔어요."))
                else endTrial(said, "첫 글자까지 ${sec(first)}초, 다 답하는 데 ${sec(all)}초, 켜는 데 ${sec(ui.loadMs)}초. ${if (ui.gpu) "빠른 부품(GPU)으로 돌았어요." else "느린 부품(CPU)으로 돌았어요."}")
            }
        }) { m, my -> m.ask(sys, turns, PhoneAiText.TALK_TOKENS, PhoneAiText.TALK_HEAT) { s ->
            if (first == 0L && s.isNotBlank()) first = android.os.SystemClock.elapsedRealtime() - t0
            main.post { if (n == trialNo && n != 0) ui = ui.copy(trial = ui.trial?.copy(answer = s)) }
            my == askNow
        } }
        n = asked; trialNo = n
    }

    private fun endTrial(answer: String = ui.trial?.answer.orEmpty(), detail: String = "", error: String = "") {
        if (!trying) return
        trying = false; trialNo = 0
        ui = ui.copy(trial = Trial(answer = answer, detail = detail, error = error.trim()))
        if (!want) unload()
    }

    private fun sec(ms: Long) = String.format(java.util.Locale.ROOT, "%.1f", ms / 1000.0)

    /** 고칠 사람에게 보낼 글. 들은 말은 들어 있지 않다. */
    fun report() = listOf("받아서 쓰는 AI: ${aiTitle(ui)}", ui.why, if (ui.last.isEmpty()) "아직 켠 적 없음" else "마지막으로 켰을 때 ${ui.last}", ui.trial?.detail.orEmpty(), ui.trial?.error.orEmpty(), if (ui.trial?.answer.isNullOrEmpty()) "" else "시험 답: ${ui.trial?.answer}", room(),
        "${Build.MODEL} · ${if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else Build.HARDWARE} · 안드로이드 ${Build.VERSION.RELEASE} · ${BuildConfig.BUILD_ID}").filter { it.isNotEmpty() }.joinToString("\n")

    private fun unload() {
        endTrial(error = "앱이 뒤로 가거나 폰의 메모리가 모자라 AI를 내렸어요. 다시 눌러 주세요.")
        gen++; stop()
        val had = ui.power
        if (had == Power.ON || had == Power.LOADING) worker.execute { drop() }
        if (had != Power.STOPPED) ui = ui.copy(power = Power.OFF, step = "")
    }

    private val retry = Runnable { if (want && ui.power == Power.NO_MEMORY && AppVisibility.visible) load() else if (want && ui.power == Power.NO_MEMORY) later() }
    /** 메모리가 모자라 내려놓았거나 못 켰다: 말로 조작이 켜져 있는 동안 자리가 나면 저절로 다시 켠다. */
    private fun later() { main.removeCallbacks(retry); if (want) main.postDelayed(retry, 20_000) }

    private fun drop() { val m = model ?: return; model = null; runCatching { m.close() } }

    private fun load() {
        if (!want && !trying || ui.power == Power.LOADING || ui.power == Power.ON) return
        val path = file.ready?.path ?: return endTrial(error = "받은 AI 파일이 없어요.")
        if (guard.stopped) { ui = ui.copy(power = Power.STOPPED, why = died()); return settled() }
        if (memory().let { it.lowMemory || it.availMem < MEMORY }) { ui = ui.copy(power = Power.NO_MEMORY, why = room() + " 켜려면 ${gb(MEMORY)}가 비어 있어야 해요."); last("메모리가 모자라 켜지 못했어요. ${ui.why}"); later(); return settled() }
        val g = ++gen
        bad = 0
        val clean = fresh; fresh = false
        val t0 = android.os.SystemClock.elapsedRealtime()
        ui = ui.copy(power = Power.LOADING, why = "", step = "", since = t0)
        last("켜기 시작했는데 끝까지 가지 못했어요.") // 켜지거나 안 되면 아래에서 고쳐 적는다. 이대로 남았으면 켜다가 앱이 꺼진 것이다.
        worker.execute {
            if (g != gen) return@execute
            drop()
            if (clean) runCatching { file.cache.deleteRecursively() }
            whys.clear()
            guard.enter()
            // 그림까지 보게 올려 보고, 안 되면 글만 보게 올린다. 올리다 앱이 꺼지면 표시가 남아 다음에는 글만 본다.
            val blind = File(dir, "no-eyes2")
            var m: PhoneModel? = null
            var eyes = false
            var gpu = false
            // 사용자가 올리는 중에 앱을 닫아도 표시가 남으므로, 두 번 남았을 때에만 그림을 포기한다.
            val fails = runCatching { blind.readText().toInt() }.getOrDefault(0)
            if (fails < 2) {
                runCatching { blind.writeText("${fails + 1}") }
                // 말이 빠른 것이 먼저다: 그림 때문에 GPU가 안 되면 그림만 CPU로 보고, 그래도 안 되면 그림을 포기하고 GPU로 말한다.
                m = if (guard.cpuOnly) start(path, false, true, false) else start(path, true, true, true) ?: start(path, true, true, false)
                eyes = m != null
                gpu = eyes && !guard.cpuOnly
                runCatching { blind.delete() }
            }
            if (m == null && !guard.cpuOnly) { m = start(path, true, false, false); gpu = m != null }
            if (m == null && fails < 2) { m = start(path, false, true, false); eyes = m != null }
            if (m == null) m = start(path, false, false, false)
            guard.leave()
            model = m
            sees = eyes
            val ms = android.os.SystemClock.elapsedRealtime() - t0
            val why = if (m == null || !gpu) whys.distinct().joinToString("\n").ifEmpty { if (m != null && guard.cpuOnly) "GPU로 켜다가 앱이 꺼진 적이 있어 CPU로 켰어요." else "" } else ""
            main.post { if (g == gen) { ui = ui.copy(power = if (m == null) Power.FAILED else Power.ON, gpu = gpu, step = "", why = why, loadMs = ms)
                last(when { m == null -> "켜지지 않았어요. $why"; gpu -> "빠른 부품(GPU)으로 켜졌어요(${sec(ms)}초)."; else -> "느린 부품(CPU)으로 켜졌어요(${sec(ms)}초). $why" }.trim())
                settled() } else if (gen == g + 1 && ui.power == Power.OFF) last("켜는 도중에 껐어요.") }
        }
    }

    /** 켜고 한 마디 시켜 본다: 첫 답이 느린 것도 이때 치른다. */
    private fun start(path: String, gpu: Boolean, eyes: Boolean, eyesGpu: Boolean): PhoneModel? {
        var m: PhoneModel? = null
        val how = if (gpu) "GPU" else "CPU"
        main.post { if (ui.power == Power.LOADING) ui = ui.copy(step = if (gpu) "빠른 부품(GPU)으로 켜 보는 중" else "느린 부품(CPU)으로 켜 보는 중") }
        return try {
            file.cache.mkdirs()
            m = PhoneModel(path, file.cache.path, gpu, ROOM, true, eyes, eyesGpu)
            val said = m.ask("한 낱말로만 답한다.", listOf("대한민국의 수도는?"), 8, 0.0) { true }
            // 켜지기는 해도 글자가 안 나오거나 엉뚱한 글자만 나오는 GPU가 있다: 그러면 다음 길로 간다.
            if (said.isBlank() || gpu && "서울" !in said) throw IllegalStateException("켜졌지만 답이 이상함: '${said.take(40)}'")
            m
        } catch (e: Throwable) { whys += "$how${if (eyes) "+그림" else ""}: ${told(e)}"; runCatching { m?.close() }; null }
    }

    private val whys = ArrayList<String>()
    /** 마지막으로 물은 것이 틀어진 까닭. */
    private var askWhy = ""
    private fun told(e: Throwable) = "${e.javaClass.simpleName} ${e.message.orEmpty()}".trim().replace(Regex("\\s+"), " ").take(300)

    /** 지금 메모리를 쉬운 말로. */
    private fun room() = memory().let { "빈 메모리 ${gb(it.availMem)} (모두 ${gb(it.totalMem)})" + if (it.lowMemory) ", 폰이 메모리가 모자라다고 해요." else "." }

    /** 폰이 적어 둔, 마지막으로 앱이 꺼진 까닭. */
    private fun died(): String {
        if (Build.VERSION.SDK_INT < 30) return ""
        val x = runCatching { app.getSystemService(ActivityManager::class.java)?.getHistoricalProcessExitReasons(app.packageName, 0, 5) }.getOrNull()
            ?.firstOrNull { it.processName == app.packageName && it.reason != ApplicationExitInfo.REASON_USER_REQUESTED && it.reason != 16 } ?: return ""
        val n = when (x.reason) { ApplicationExitInfo.REASON_CRASH_NATIVE -> "실행 도구가 고장 남"; ApplicationExitInfo.REASON_LOW_MEMORY -> "메모리가 모자람"; ApplicationExitInfo.REASON_ANR -> "앱이 멈춤"; ApplicationExitInfo.REASON_CRASH -> "앱이 고장 남"; ApplicationExitInfo.REASON_SIGNALED -> "폰이 끔(신호 ${x.status})"; else -> "까닭 번호 ${x.reason}" }
        return "폰이 적어 둔 까닭: $n. ${x.description.orEmpty().take(200)}".trim()
    }

    private fun memory() = ActivityManager.MemoryInfo().also { app.getSystemService(ActivityManager::class.java)?.getMemoryInfo(it) }
    private fun hot() = (app.getSystemService(PowerManager::class.java)?.currentThermalStatus ?: 0) >= PowerManager.THERMAL_STATUS_SEVERE

    override fun ready() = ui.power == Power.ON && !hot() && !memory().lowMemory

    override fun ask(system: String, turns: List<String>, tokens: Int, heat: Double, part: (String) -> Unit, end: (String?) -> Unit) =
        android.os.SystemClock.elapsedRealtime().let { t0 ->
            var began = false
            run(end) { m, my -> m.ask(system, turns, tokens, heat) { s ->
                if (!began && s.isNotBlank()) { began = true; val ms = android.os.SystemClock.elapsedRealtime() - t0; main.post { first(ms) } }
                main.post { if (my == askNow) part(s) }; my == askNow
            } }
        }

    /** GPU 없이 도는 폰에서는 첫 글자까지 오래 걸린다. */
    override fun slow() = !ui.gpu

    override fun canSee() = sees

    override fun see(system: String, png: ByteArray, text: String, tokens: Int, end: (String?) -> Unit) =
        run(end) { m, my -> m.see(system, png, text, tokens) { my == askNow } }

    private fun run(end: (String?) -> Unit, work: (PhoneModel, Int) -> String) {
        stop()
        val my = ++asked
        askNow = my
        worker.execute {
            val m = model
            if (m == null || my != askNow) { main.post { if (my == askNow) end(null) }; return@execute }
            guard.enter()
            val t = runCatching { work(m, my) }
            guard.leave()
            val broke = t.exceptionOrNull()?.let(::told)
            main.post {
                if (broke != null) askWhy = broke
                // 거듭 틀어지면 내려놓고 규칙으로만 답한다.
                if (t.isFailure && ++bad >= 2 && ui.power == Power.ON) { if (my == askNow) end(null); unload(); ui = ui.copy(power = Power.FAILED, why = askWhy); return@post } else if (t.isSuccess) bad = 0
                if (my == askNow) end(t.getOrNull())
            }
        }
    }

    /** 카드에 보일 숫자만 센다. 말은 남기지 않는다. */
    override fun count(ok: Boolean) { ui = ui.copy(answered = ui.answered + if (ok) 1 else 0, missed = ui.missed + if (ok) 0 else 1) }

    private val firsts = ArrayDeque<Long>()
    private fun first(ms: Long) {
        firsts.addLast(ms); while (firsts.size > 9) firsts.removeFirst()
        ui = ui.copy(firstMs = firsts.sorted()[firsts.size / 2])
    }

    override fun stop() {
        askNow = 0; model?.stop()
        if (trialNo != 0) endTrial(error = "말로 조작이 다른 말을 듣느라 시험을 멈췄어요. 조용할 때 다시 눌러 주세요.")
    }

    /** 그때 뒤로 앱이 고장(네이티브 죽음·메모리 부족·멈춤)으로 꺼졌는가. 모르면 null. */
    private fun diedSince(since: Long): Boolean? {
        if (Build.VERSION.SDK_INT < 30) return null
        val l = runCatching { app.getSystemService(ActivityManager::class.java)?.getHistoricalProcessExitReasons(app.packageName, 0, 5) }.getOrNull()
            ?.filter { it.timestamp >= since && it.processName == app.packageName }.orEmpty()
        if (l.isEmpty()) return null
        return l.any { it.reason !in setOf(ApplicationExitInfo.REASON_USER_REQUESTED, ApplicationExitInfo.REASON_USER_STOPPED, ApplicationExitInfo.REASON_EXIT_SELF, ApplicationExitInfo.REASON_PERMISSION_CHANGE, ApplicationExitInfo.REASON_CRASH /* 우리 코드의 고장: AI(네이티브) 탓이 아니다 */, 15 /* 앱 상태 바뀜 */, 16 /* 앱 새로 깔림 */) }
    }
}

/** 받기를 앱이 뒤로 가도 이어 주는 일(안드로이드 14부터). 사용자가 [받기]를 눌렀을 때만 만든다. */
@RequiresApi(34)
class PhoneAiJob : JobService() {
    override fun onStartJob(p: JobParameters): Boolean {
        now = this to p
        setNotification(p, ID, note(this, 0), JOB_END_NOTIFICATION_POLICY_REMOVE)
        PhoneAiModel.fromJob(p.extras.getBoolean("data"))
        PhoneAiModel.pull(p.network) { again -> if (now?.second === p) now = null; jobFinished(p, again) }
        return true
    }

    override fun onStopJob(p: JobParameters): Boolean {
        now = null
        val again = p.stopReason != JobParameters.STOP_REASON_USER && p.stopReason != JobParameters.STOP_REASON_CANCELLED_BY_APP
        PhoneAiModel.halted(again)
        return again
    }

    companion object {
        private const val ID = 4207
        private const val CHANNEL = "ai_get"
        private var now: Pair<PhoneAiJob, JobParameters>? = null
        private var shown = -1

        /** 알림의 막대를 1퍼센트마다 옮긴다. */
        internal fun show(got: Long) {
            val (s, p) = now ?: return
            val pc = (got * 100 / PhoneAiModel.SIZE).toInt()
            if (pc == shown) return
            shown = pc
            runCatching { s.setNotification(p, ID, note(s, pc), JOB_END_NOTIFICATION_POLICY_REMOVE) }
        }

        private fun note(c: Context, pc: Int): Notification {
            c.getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "폰 안의 AI 받기", NotificationManager.IMPORTANCE_LOW))
            return Notification.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_stat_link).setContentTitle("폰 안의 AI를 받고 있어요").setContentText("$pc%")
                .setProgress(100, pc, false).setOnlyAlertOnce(true).setOngoing(true)
                .setContentIntent(PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build()
        }
    }
}
