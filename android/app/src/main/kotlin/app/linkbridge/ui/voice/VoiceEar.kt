package app.linkbridge.ui.voice

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.annotation.RequiresApi
import app.linkbridge.core.StopWordRules
import app.linkbridge.core.VoiceFast
import app.linkbridge.core.VoiceEndpoint
import app.linkbridge.core.VoiceName
import app.linkbridge.core.VoiceListen.Fail

/** 인식기 종류. 폰 안에서 푸는 것을 먼저 쓴다(빠르고 인터넷이 없어도 된다). */
enum class EarKind { ON_DEVICE, DEFAULT, GOOGLE }

/** 어느 인식기를 쓸지 고르는 규칙(순수). 되던 것을 계속 쓰고, 안 되면 바로 다음 것으로 바꿔 보며, 다 안 되면 한 번 실패로 친다. */
class EarPicker(kinds: List<EarKind>) {
    private val list = kinds.distinct().toMutableList()
    private var i = 0
    private var tried = 0
    val current: EarKind? get() = list.getOrNull(i)
    val size get() = list.size

    /** 알아들었거나 조용했다: 이 인식기는 멀쩡하다. */
    fun ok() { tried = 0 }

    /** 오류 없이 조용하기만 하고 글을 한 번도 안 준다: 다음 것으로 바꾼다. */
    fun next() { if (list.isNotEmpty()) i = (i + 1) % list.size }

    /** 안 됐다. [never]면 다시는 안 고른다(한국어를 모름 등). 바로 다음 것으로 해 볼 만하면 true. */
    fun failed(never: Boolean): Boolean {
        if (list.isEmpty()) return false
        if (never && list.size > 1) list.removeAt(i) else { tried++; i++ }
        if (i >= list.size) i = 0
        if (tried >= list.size) { tried = 0; return false }
        return true
    }
}

/**
 * 인식기를 써 보는 차례(순수). S25 Ultra 에서 잰 것: 마이크를 직접 여는 인식은 '기본'만 알아들었고 '폰 안'은 오류였다.
 * 앱이 소리를 흘려 넣을 때([piped])는 '폰 안'이 더 맞게 적었다.
 */
internal fun earOrder(kinds: List<EarKind>, piped: Boolean): List<EarKind> =
    kinds.sortedBy { listOf(if (piped) EarKind.ON_DEVICE else EarKind.DEFAULT, if (piped) EarKind.DEFAULT else EarKind.ON_DEVICE, EarKind.GOOGLE).indexOf(it) }

/**
 * 알아들은 글(순수). 흘려 넣은 소리([piped])는 중간 글이 있는데도 마지막 결과가 비어 오는 폰이 있어(S25 Ultra),
 * 그때는 마지막 중간 글을 쓴다.
 */
internal fun earHeard(results: List<String>, partial: String, piped: Boolean): List<String> =
    results.ifEmpty { if (piped && partial.isNotBlank()) listOf(partial) else emptyList() }

/** 인식기의 오류 번호 → 뜻(순수). [granted]는 이 앱의 마이크 권한. */
internal fun earFail(code: Int, granted: Boolean): Fail = when (code) {
    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> Fail.SILENCE
    // 권한이 있는데도 이 오류면 인식 서비스 쪽 문제라 다른 인식기로 해 본다.
    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> if (granted) Fail.TROUBLE else Fail.NO_PERMISSION
    else -> Fail.TROUBLE
}

/** 이 인식기로는 앞으로도 안 되는 오류인가: 한국어를 모르거나(12) 한국어를 아직 안 받아 둔 것(13). */
internal fun earNever(code: Int): Boolean = code == 12 || code == 13

/**
 * 폰의 음성 인식으로 듣는다. 한마디마다 새 인식기를 만들고(다시 쓰면 먹통이 되는 폰이 있다), 답이 없으면 스스로 끊는다.
 * 소리도 글도 저장하지 않는다. 메인 스레드에서만 부른다.
 */
class PhoneEar(private val ctx: Context) : VoiceEar {
    private val main = Handler(Looper.getMainLooper())
    private val hush = BeepHush(ctx, main)
    private val google: ComponentName? = findGoogle()
    private val saved = ctx.getSharedPreferences("voice", Context.MODE_PRIVATE)
    private var mic: OwnMic? = null
    private val kinds = buildList {
        if (Build.VERSION.SDK_INT >= 33 && runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx) }.getOrDefault(false)) add(EarKind.ON_DEVICE)
        if (SpeechRecognizer.isRecognitionAvailable(ctx)) add(EarKind.DEFAULT)
        if (google != null) add(EarKind.GOOGLE)
    }
    /** 두 길은 잘 되는 인식기가 달라 따로 고른다. 지난번에 글을 받아 낸 것부터 쓴다. */
    private fun pickerFor(piped: Boolean) = EarPicker(earOrder(kinds, piped).sortedByDescending { it.name == saved.getString(kindKey(piped), null) })
    private val pipedPicker by lazy { pickerFor(true) }
    private val directPicker by lazy { pickerFor(false) }
    private fun piping() = Build.VERSION.SDK_INT >= 33 && saved.getBoolean(OWN, true)
    private val picker get() = if (piping()) pipedPicker else directPicker
    private var rec: SpeechRecognizer? = null
    private var gen = 0
    /** 이번에 켠 뒤 글을 한 번이라도 받았는가 / 아직 못 받고 조용히 끝난 횟수. */
    private var last = "없음"
    private var texted = false
    private var deaf = 0
    private var rounds = 0
    private var usedOwn = false
    /** 인식기를 실제로 켰는가(켰으면 끌 때 '띵'이 난다). */
    private var began = false
    /** 소리에 켜졌는데 글 없이 끝난 횟수: 많을수록 더 큰 소리에만 켠다. */
    private var empties = 0

    val supported: Boolean get() = kinds.isNotEmpty()

    /** 기본 인식기가 말썽인 폰(제조사 것)을 위한 다른 길. */
    private fun findGoogle(): ComponentName? = runCatching {
        ctx.packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0).map { it.serviceInfo }
            .firstOrNull { it.packageName == "com.google.android.googlequicksearchbox" }?.let { ComponentName(it.packageName, it.name) }
    }.getOrNull()

    override fun listen(turn: Int, delayMs: Long, out: VoiceEar.Out) {
        stop()
        val g = gen
        main.postDelayed({ if (g == gen) open(turn, out) }, delayMs)
    }

    override fun watch(called: () -> Unit) {
        stop()
        // '띵 소리 없이 듣기' 스위치를 꺼 두었어도 여기서는 늘 흘려 넣는 길로 듣는다: 말하는 내내 '띵'이 나면 안 된다.
        val why = when {
            Build.VERSION.SDK_INT < 33 -> "안 함(안드로이드 13부터)"
            !granted() -> "안 함(마이크 허락 없음)"
            else -> null
        }
        heard = Watched()
        // 전용 엔진(켠 사람만)이 되면 그것을 쓰고, 안 되면 아래의 지금 방식.
        val g = gen
        if (granted() && StopWordRules.safeFor(saying) &&
            StopWord.start(ctx, { if (g == gen) { stop(); called() } }, { if (g == gen && why == null && Build.VERSION.SDK_INT >= 33) watchRound(g, called, WATCH_ROUNDS) })
        ) { watched = "끼어들기: 이지스 전용 엔진(시험)"; return }
        if (why != null) { watched = "끼어들기: $why"; return }
        if (Build.VERSION.SDK_INT >= 33) watchRound(gen, called, WATCH_ROUNDS)
    }

    private var saying = ""
    override fun willSay(line: String) { saying = line; StopWord.warm(ctx) }
    override fun release() = StopWord.release()

    /** 끼어들기가 안 될 때 어디서 막혔는지 화면에 남긴다. 들은 글은 넣지 않고 글자 수만 센다. */
    private class Watched { var mic = "못 켬"; var voice = 0; var texts = 0; var longest = 0; var found = false; val errors = ArrayList<Int>() }
    private var heard = Watched()
    private fun tell() {
        watched = "끼어들기 기록: 마이크 ${heard.mic}, 말소리 ${heard.voice}번, 글 받음 ${heard.texts}번(가장 긴 ${heard.longest}자), 이름 ${if (heard.found) "찾음" else "못 찾음"}" +
            if (heard.errors.isEmpty()) "" else ", 오류 ${heard.errors.takeLast(6).joinToString()}"
    }

    /** 이름을 기다리는 듣기 한 번. 인식기를 바꾸거나 고르는 셈에는 넣지 않는다. */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun watchRound(g: Int, called: () -> Unit, left: Int) {
        if (g != gen || left <= 0) return
        val kind = pipedPicker.current ?: return
        val r = runCatching {
            when (kind) {
                EarKind.ON_DEVICE -> SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
                EarKind.DEFAULT -> SpeechRecognizer.createSpeechRecognizer(ctx)
                EarKind.GOOGLE -> SpeechRecognizer.createSpeechRecognizer(ctx, google)
            }
        }.getOrNull() ?: return
        var over = false
        fun again() {
            if (over || g != gen) return
            over = true
            runCatching { r.cancel() }; runCatching { r.destroy() }
            if (rec === r) rec = null
            mic?.close(); mic = null
            main.postDelayed({ watchRound(g, called, left - 1) }, SWAP_MS)
        }
        fun check(b: Bundle?): Boolean {
            if (over || g != gen) return false
            val said = texts(b)
            said.firstOrNull()?.let { heard.texts++; heard.longest = maxOf(heard.longest, it.length); tell() }
            if (said.none(VoiceName::calls)) return false
            heard.found = true; tell()
            over = true
            stop()
            called()
            return true
        }
        rec = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(p: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onPartialResults(b: Bundle?) { check(b) }
            override fun onError(error: Int) { if (!over && g == gen) { heard.errors += error; tell() }; again() }
            override fun onResults(b: Bundle?) { if (!check(b)) again() }
        })
        val i = intent()
        mic = OwnMic.open(
            skipMs = beepLeft(), floor = VoiceEndpoint.LOW, echo = true,
            voice = { main.post { if (!over && g == gen) { heard.voice++; tell(); runCatching { r.startListening(i) }.onFailure { again() } } } },
            ended = {},
        )?.also { it.into(i) }
        if (mic == null) { over = true; runCatching { r.destroy() }; rec = null } else heard.mic = "켬"
        tell()
    }

    override fun stop() {
        StopWord.stop()
        gen++
        main.removeCallbacksAndMessages(null)
        // 인식기를 끌 때 나는 '띵'도 줄이고, 다 울릴 때까지는 대답을 미룬다.
        // 흘려 넣는 길에는 띵이 없다: 기다리거나 그동안의 말을 버리지 않는다(다음 말의 앞 0.7초, "이지스"가 사라지던 까닭).
        if (began) { began = false; hush.begin(); if (!usedOwn) beepTill = SystemClock.elapsedRealtime() + BEEP_MS; hush.endSoon(BEEP_MS) } else hush.endSoon(maxOf(300L, beepLeft())) // 바로 다시 열어도 울리는 중인 띵은 끝까지 줄인다.
        rec?.let { r -> runCatching { r.cancel() }; runCatching { r.destroy() } }
        rec = null
        if (Build.VERSION.SDK_INT >= 33) mic?.close()
        mic = null
    }

    /** 우리가 말하기 바로 앞: '띵' 소리를 줄이느라 꺼 둔 소리를 곧바로 되돌린다. */
    fun unhush() = hush.end()

    /** '띵' 소리가 끝나려면 더 기다려야 하는 시간(ms). */
    fun beepLeft(): Long = maxOf(0L, beepTill - SystemClock.elapsedRealtime())
    private var beepTill = 0L

    private fun granted() = ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun open(turn: Int, out: VoiceEar.Out) {
        stop()
        val g = gen
        if (!granted()) { out.failed(turn, Fail.NO_PERMISSION); return }
        // 사용자가 '듣는 도구 바꾸기'를 눌렀다: 바꾼 것을 그대로 써 보게 자동 바꾸기는 멈춘다.
        if (swapAsked) { swapAsked = false; texted = true; last = "없음"; picker.next() }
        val kind = picker.current ?: run { out.failed(turn, Fail.UNSUPPORTED); return }

        val name = when (kind) { EarKind.ON_DEVICE -> "폰 안"; EarKind.DEFAULT -> "기본"; EarKind.GOOGLE -> "구글" }
        var loud = -100f
        var ready = false
        /** 이번 차례에 인식기를 실제로 켰는가. */
        var started = false
        fun note(what: String) { last = "$name $what, 준비 ${if (ready) "됨" else "안 됨"}, 소리 세기 ${if (loud <= -100f) "모름" else loud.toInt().toString()}" }
        /** 글 없이 조용히 끝났다. 세 번 이어지고 한 번도 글을 못 받았으면 다른 인식기로 바꾼다. */
        fun nothing(what: String) {
            val own = mic != null || usedOwn
            if (usedOwn && started) empties++
            note(what)
            picker.ok()
            if (!texted && ++deaf >= DEAF) {
                deaf = 0; picker.next()
                // 마이크를 흘려 넣는 길을 인식기가 못 받는 폰일 수 있다: 모든 인식기를 돌아도 글이 없으면 원래 방식으로.
                if (own && !saved.getBoolean(OWN_OK, false) && ++rounds >= picker.size) saved.edit().putBoolean(OWN, false).apply()
            }
        }

        fun bad(never: Boolean, code: Int = 0) {
            if (g != gen) return
            note("안 됨($code)")
            stop()
            // 다른 인식기가 남아 있으면 같은 차례 안에서 바로 바꿔 해 본다.
            if (picker.failed(never)) { val n = gen; main.postDelayed({ if (n == gen) open(turn, out) }, SWAP_MS) }
            else {
                // 흘려 넣는 소리를 모든 인식기가 오류로 물리친 폰: 원래 방식으로. 인터넷·바쁨 오류는 빼고 본다.
                if (usedOwn && !saved.getBoolean(OWN_OK, false) && code != 0 && code !in PASSING) saved.edit().putBoolean(OWN, false).apply()
                out.failed(turn, Fail.TROUBLE)
            }
        }
        val stuck = Runnable { bad(false) }
        /** 조용한 채로 끝내지 않는 인식기가 있어 우리가 끊고 새로 듣는다. */
        var partial = ""
        /** 이름이 적혀 있던 마지막 중간 글. */
        var named = ""
        /** 이번에 받은 중간 글들: 두 글이 번갈아 와도 기다림이 끝없이 밀리지 않게, 처음 보는 글에만 다시 센다. */
        val shown = HashSet<String>()
        /** 인식기가 결과를 안 주고 끝났을 때: 흘려 넣은 길에서 받아 둔 중간 글이 있으면 그것이 들은 말이다. */
        fun deliver(l: List<String>): Boolean {
            val heard = VoiceName.keep(named, earHeard(l, partial, usedOwn))
            if (heard.isEmpty()) return false
            texted = true; empties = 0; keep(kind); picker.ok(); note("글 받음"); out.result(turn, heard)
            return true
        }
        val quiet = Runnable { if (g == gen) { stop(); if (!deliver(emptyList())) { nothing("대답 없음"); out.failed(turn, Fail.SILENCE) } } }
        /** 우리가 마이크를 끊은 뒤에는 답을 오래 기다리지 않는다. */
        var cut = false
        var partialAt = 0L
        /** 소리를 끊었고 글이 끝맺은 가벼운 시킴말이면, 마지막 답을 기다리지 않고 그 글로 바로 한다. */
        val fast = Runnable { if (g == gen) { stop(); deliver(emptyList()) } }
        /** 인식기가 마이크를 직접 여는 길('띵 소리 없이 듣기' 끔): 끝맺은 가벼운 시킴말이 더 안 바뀌면 인식기의 말끝을 기다리지 않는다. */
        val direct = Runnable { if (g == gen && partial.isNotBlank()) { val said = partial; stop(); deliver(listOf(said)) } }
        fun soon() {
            main.removeCallbacks(fast)
            if (usedOwn && cut && VoiceEndpoint.quickWords(partial)) main.postDelayed(fast, maxOf(0L, STILL_MS - (SystemClock.elapsedRealtime() - partialAt)))
        }
        /** 자주 쓰는 말이 잠깐 그대로면 말끝도 마지막 답도 기다리지 않는다. [stop]이 차례를 넘기므로 뒤늦은 답으로 두 번 하지 않는다. */
        var need = 0L
        /** 직접 여는 길에서 인식기가 말끝을 알린 때(0 = 아직 말하는 중이거나 모름). */
        var endedAt = 0L
        val early = object : Runnable {
            override fun run() {
                if (g != gen || partial.isBlank()) return
                val now = SystemClock.elapsedRealtime()
                // 조용해진 증거: 흘려 넣는 길은 마이크 소리, 직접 여는 길은 인식기의 말끝 알림.
                val silent = if (usedOwn) mic?.quietMs else endedAt.takeIf { it > 0 }?.let { now - it }
                val wait = VoiceFast.recheck(need, now - partialAt, silent)
                if (wait > 0) { main.postDelayed(this, wait); return }
                val said = partial; stop(); deliver(listOf(said)); out.early()
            }
        }
        fun waitFor(r: Runnable, ms: Long) { main.removeCallbacks(stuck); main.removeCallbacks(quiet); main.postDelayed(r, if (cut) minOf(ms, if (partial.isBlank()) CUT_MS else CUT_TEXT_MS) else ms) }
        /** 적힌 글이 더 안 바뀌면 마이크를 끊는다. */
        val settled = Runnable { if (g == gen && Build.VERSION.SDK_INT >= 33) { status = "듣는 도구: $name 글 받음, 소리를 끊고 답을 기다려요"; mic?.finish() } }
        /** 흘려 넣은 길: 글은 받았는데 인식기가 끝내 결과를 안 주면, 같은 말을 되풀이해 보내든 말든 받아 둔 글로 답한다. */
        val giveUp = Runnable { if (g == gen) { stop(); if (!deliver(emptyList())) out.failed(turn, Fail.SILENCE) } }

        val r = runCatching {
            when (kind) {
                EarKind.ON_DEVICE -> SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
                EarKind.DEFAULT -> SpeechRecognizer.createSpeechRecognizer(ctx)
                EarKind.GOOGLE -> SpeechRecognizer.createSpeechRecognizer(ctx, google)
            }
        }.getOrNull() ?: run { bad(true); return }
        rec = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(p: Bundle?) { if (g == gen) { ready = true; status = "듣는 도구: $name 준비됨 · 지난번: $last"; hush.endSoon(); waitFor(quiet, QUIET_MS) } }
            override fun onBeginningOfSpeech() { if (g == gen) { endedAt = 0; waitFor(quiet, QUIET_MS); out.began(turn) } }
            override fun onRmsChanged(rmsdB: Float) { if (rmsdB > loud) loud = rmsdB }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { if (g == gen) { endedAt = SystemClock.elapsedRealtime(); hush.begin(); waitFor(quiet, END_MS) } }
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onPartialResults(b: Bundle?) {
                if (g != gen) return
                val t = texts(b).firstOrNull().orEmpty()
                if (t.isNotEmpty()) {
                    texted = true; note("글 받음"); waitFor(quiet, QUIET_MS)
                    if (usedOwn && shown.add(t)) {
                        main.removeCallbacks(settled); main.removeCallbacks(giveUp)
                        val more = if (VoiceEndpoint.dangling(t)) MORE_MS else 0L
                        main.postDelayed(settled, SETTLE_MS + more); main.postDelayed(giveUp, GIVE_UP_MS + more)
                    }
                    if (t != partial) {
                        main.removeCallbacks(early)
                        out.earlyMs(turn, t)?.let { need = it; main.postDelayed(early, it) }
                        partialAt = SystemClock.elapsedRealtime()
                        if (!usedOwn) { main.removeCallbacks(direct); if (VoiceEndpoint.quickWords(t)) main.postDelayed(direct, DIRECT_STILL_MS) }
                    }
                    partial = t
                    if (VoiceName.strip(t) != null) named = t
                    if (usedOwn) mic?.let { it.quick = VoiceEndpoint.quickWords(t); it.open = VoiceEndpoint.dangling(t) }
                    if (cut) soon()
                    out.partial(turn, t)
                }
            }
            override fun onError(error: Int) {
                if (g != gen) return
                if (usedOwn && partial.isNotBlank() && granted()) { stop(); deliver(emptyList()); return }
                when (val why = earFail(error, granted())) {
                    Fail.TROUBLE -> bad(earNever(error), error)
                    Fail.SILENCE -> { stop(); nothing("말 없음($error)"); out.failed(turn, why) }
                    else -> { stop(); out.failed(turn, why) }
                }
            }
            override fun onResults(b: Bundle?) {
                if (g != gen) return
                val l = texts(b)
                stop()
                if (!deliver(l)) { nothing("빈 결과"); out.failed(turn, Fail.SILENCE) }
            }
        })
        val i = intent()
        fun start() {
            status = "듣는 도구: $name 시작함 · 지난번: $last"
            waitFor(stuck, READY_MS)
            hush.begin(); began = true; started = true
            runCatching { r.startListening(i) }.onFailure { bad(false) }
        }
        if (Build.VERSION.SDK_INT >= 33 && saved.getBoolean(OWN, true)) mic = OwnMic.open(
            skipMs = beepLeft(), floor = VoiceEndpoint.LOW * (1 + empties),
            // 말소리가 난 뒤에야 인식기를 돌린다: 조용한 동안에는 껐다 켰다 하지 않는다.
            voice = { main.post { if (g == gen) start() } },
            ended = { main.post { if (g == gen) { cut = true; waitFor(quiet, CUT_MS); soon() } } },
        )?.also { it.into(i) }
        usedOwn = mic != null
        if (mic == null) start() else status = "듣는 도구: $name, 마이크를 켜 두고 말소리를 기다려요 · 지난번: $last"
    }

    private fun keep(kind: EarKind) {
        // 흘려 넣는 길로 글을 받아 본 폰이다: 시끄러워 헛돌아도 그 길을 끄지 않는다.
        if (usedOwn && !saved.getBoolean(OWN_OK, false)) saved.edit().putBoolean(OWN_OK, true).apply()
        val key = kindKey(usedOwn)
        if (saved.getString(key, null) != kind.name) saved.edit().putString(key, kind.name).apply()
    }

    private fun texts(b: Bundle?): List<String> = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.filter { !it.isNullOrBlank() }?.map(VoiceName::heard).orEmpty()

    companion object {
        /** 예전 열쇠 "ear_kind"에는 못 알아듣는 인식기가 남아 있을 수 있어 새 이름을 쓴다. */
        private fun kindKey(piped: Boolean) = if (piped) "ear_kind_piped" else "ear_kind_direct"
        private const val OWN_OK = "ear_own_ok"
        /** '띵 없는 듣기(시험)' 스위치. */
        const val OWN = "ear_own_mic"
        /** 다음에 들을 때 다른 인식기로 바꾼다. */
        @Volatile var swapAsked = false
        /** 화면에 보이는 듣기 상태 한 줄(안 들릴 때 까닭을 알려고). 들은 말은 넣지 않는다. */
        var status by mutableStateOf("")
            private set
        /** 지난 대답 동안의 끼어들기 듣기가 어떻게 됐는지 한 줄. */
        var watched by mutableStateOf("")
            private set
        private const val DEAF = 3
        /** 자주 하는 부탁의 낱말(인식기에 미리 알려 준다). */
        private val HINTS = listOf(
            "이지스", "내일", "노트북", "유튜브", "크롬", "네이버", "카카오톡", "메모장", "계산기", "설정",
            "밝기", "소리", "음소거", "올려 줘", "내려 줘", "켜 줘", "꺼 줘", "열어 줘", "닫아 줘", "눌러 줘",
            "검색해 줘", "마우스", "화면", "탭", "최저가",
        ) + VoiceFast.PHRASES
        /** 잠깐 그런 오류: 인터넷(1·2), 서버(4), 요청이 많음(10), 서버 끊김(11). */
        private val PASSING = setOf(1, 2, 4, 10, 11)
        private const val SWAP_MS = 250L
        /** 한 번 대답하는 동안 다시 듣는 가장 많은 횟수. */
        private const val WATCH_ROUNDS = 20
        /** 이 안에 준비됐다는 답이 없으면 먹통으로 본다. */
        private const val READY_MS = 6_000L
        private const val QUIET_MS = 20_000L
        private const val END_MS = 8_000L
        /** '띵' 한 번이 울리는 시간. */
        private const val BEEP_MS = 700L
        private const val SETTLE_MS = 1_500L
        /** "그리고"에서 쉬면 이만큼 더 기다린다. */
        private const val MORE_MS = 1_000L
        /** 직접 듣기에서 끝맺은 말이 이만큼 그대로면 바로 한다(중간 글이 늦게 오는 것을 헤아려 0.3초보다 길게). */
        private const val DIRECT_STILL_MS = 700L
        private const val CUT_MS = 4_000L
        /** 바로 하려면 글이 이만큼은 그대로여야 한다. */
        private const val STILL_MS = 300L
        /** 소리를 끊었고 받아 둔 글이 있으면 마지막 답을 이만큼만 기다린다. */
        private const val CUT_TEXT_MS = 2_000L
        /** 적힌 글이 마지막으로 바뀌고 이만큼 지나면 더 기다리지 않는다. */
        private const val GIVE_UP_MS = 3_500L

        fun intent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            // 이 낱말이 나올 수 있다고 알려 준다(인식기가 안 들을 수도 있다).
            .apply { if (Build.VERSION.SDK_INT >= 33) putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, ArrayList(HINTS)) }
    }
}

/**
 * 인식기의 '띵' 소리 줄이기: 소리가 나는 짧은 동안(1초 안쪽)만 미디어 소리를 끈다. 폰에서 음악·영상이 나오는 중이거나
 * 사용자가 이미 꺼 두었으면 손대지 않는다. 끈 채로 앱이 죽었을 때를 위해 표시를 남기고 다음에 켤 때 되돌린다.
 */
internal class BeepHush(ctx: Context, private val main: Handler) {
    private val am = ctx.getSystemService(AudioManager::class.java)
    private val sp = ctx.getSharedPreferences("voice", Context.MODE_PRIVATE)
    private var mine = false
    // 귀의 예약을 통째로 지워도 되돌리기는 남도록 따로 쓴다.
    private val own = Handler(main.looper)
    private val undo = Runnable { end() }

    /** 끈 채로 앱이 죽었으면 되돌린다(앱이 켜질 때마다 부른다). */
    fun restore() { if (!mine && sp.getBoolean(KEY, false)) { mine = true; end() } }

    fun begin() {
        own.removeCallbacks(undo)
        if (!mine) {
            val a = am ?: return
            if (a.isMusicActive || a.isStreamMute(AudioManager.STREAM_MUSIC)) return
            // 앱이 바로 죽어도 표시가 남게 다 적은 뒤에 끈다. 못 적으면 끄지 않는다.
            if (!sp.edit().putBoolean(KEY, true).commit()) return
            mine = true
            runCatching { a.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0) }.onFailure { end(); return }
        }
        own.postDelayed(undo, MAX_MS)
    }

    fun endSoon(ms: Long = 300) { if (mine) { own.removeCallbacks(undo); own.postDelayed(undo, ms) } }

    fun end() {
        own.removeCallbacks(undo)
        if (!mine) return
        mine = false
        runCatching { am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0) }
        sp.edit().putBoolean(KEY, false).apply()
    }

    private companion object { const val KEY = "beep_hushed"; const val MAX_MS = 1_000L }
}
