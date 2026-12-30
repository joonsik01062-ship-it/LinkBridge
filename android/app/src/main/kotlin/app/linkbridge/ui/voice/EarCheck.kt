package app.linkbridge.ui.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.linkbridge.core.VoiceEndpoint
import app.linkbridge.ui.future.FxRuntime
import kotlin.concurrent.thread
import kotlin.math.sqrt

/**
 * [듣기 검사]: 말을 못 알아듣는 폰에서 어디가 막히는지 글로 남긴다. ① 마이크에 들어오는 소리 크기 ② 그 녹음을 인식기마다
 * 흘려 넣은 결과('띵 소리 없이 듣기'가 쓰는 길) ③ 인식기가 마이크를 직접 연 결과(원래 길). 사용자가 단추를 눌렀을 때만 돌고,
 * 녹음은 저장하지 않는다. 글에는 검사하며 말한 문장이 들어간다. 메인 스레드에서만 부른다.
 */
object EarCheck {
    /** 지금 사용자에게 시키는 말. 비어 있으면 검사 중이 아니다. */
    var step by mutableStateOf("")
        private set
    var report by mutableStateOf("")
        private set
    val running: Boolean get() = step.isNotEmpty()

    const val PHRASE = "안녕, 밝기 올려 줘"
    private const val RATE = 16_000
    private const val RECORD_MS = 5_000
    private const val GET_READY_MS = 2_000L
    private const val ANSWER_MS = 12_000L

    private val main = Handler(Looper.getMainLooper())
    private var gen = 0
    private var rec: SpeechRecognizer? = null
    private val lines = StringBuilder()

    private class Kind(val name: String, val make: (Context) -> SpeechRecognizer)

    fun cancel() {
        if (!running) return
        finish("중간에 멈췄어요.")
    }

    private fun finish(last: String? = null) {
        gen++
        main.removeCallbacksAndMessages(null)
        drop()
        last?.let(::add)
        step = ""
        FxRuntime.holdMic(this, false)
    }

    private fun add(line: String) { lines.appendLine(line); report = lines.toString() }

    private fun drop() {
        rec?.let { r -> runCatching { r.cancel() }; runCatching { r.destroy() } }
        rec = null
    }

    fun start(context: Context) {
        if (running) return
        val ctx = context.applicationContext
        lines.clear(); report = ""
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            add("마이크 허락이 없어요. [켜기]를 눌러 허락한 뒤 다시 눌러 주세요.")
            return
        }
        VoiceControl.turnOff()
        FxRuntime.holdMic(this, true)
        val g = ++gen
        val google = runCatching {
            ctx.packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0).map { it.serviceInfo }
                .firstOrNull { it.packageName == "com.google.android.googlequicksearchbox" }?.let { ComponentName(it.packageName, it.name) }
        }.getOrNull()
        val kinds = buildList {
            if (Build.VERSION.SDK_INT >= 33 && runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx) }.getOrDefault(false)) add(Kind("폰 안") { SpeechRecognizer.createOnDeviceSpeechRecognizer(it) })
            if (SpeechRecognizer.isRecognitionAvailable(ctx)) add(Kind("기본") { SpeechRecognizer.createSpeechRecognizer(it) })
            if (google != null) add(Kind("구글") { SpeechRecognizer.createSpeechRecognizer(it, google) })
        }
        val sp = ctx.getSharedPreferences("voice", Context.MODE_PRIVATE)
        add("듣기 검사 · ${Build.MANUFACTURER} ${Build.MODEL} · 안드로이드 ${Build.VERSION.RELEASE}")
        add("기본 인식기: ${runCatching { Settings.Secure.getString(ctx.contentResolver, "voice_recognition_service") }.getOrNull() ?: "알 수 없음"}")
        add("있는 도구: ${kinds.joinToString { it.name }.ifEmpty { "없음" }} · 띵 없이 듣기 스위치: ${if (sp.getBoolean(PhoneEar.OWN, true)) "켬" else "끔"}")
        if (Build.VERSION.SDK_INT >= 33 && kinds.any { it.name == "폰 안" }) languages(ctx, g)
        step = "잠시 뒤에 말하세요"
        main.postDelayed({ if (g == gen) record(ctx, g, kinds) }, GET_READY_MS)
    }

    /** 폰 안 인식기가 한국어를 받아 두었는가. */
    private fun languages(ctx: Context, g: Int) {
        if (Build.VERSION.SDK_INT < 33) return
        runCatching {
            val r = SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
            r.checkRecognitionSupport(PhoneEar.intent(), ctx.mainExecutor, object : RecognitionSupportCallback {
                override fun onSupportResult(s: RecognitionSupport) {
                    fun ko(l: List<String>) = l.any { it.startsWith("ko", ignoreCase = true) }
                    if (g == gen) add("폰 안 도구의 한국어: ${when { ko(s.installedOnDeviceLanguages) -> "받아 둠"; ko(s.pendingOnDeviceLanguages) -> "받는 중"; ko(s.supportedOnDeviceLanguages) -> "아직 안 받음"; else -> "지원 안 함" }}")
                    runCatching { r.destroy() }
                }
                override fun onError(error: Int) { if (g == gen) add("폰 안 도구의 한국어: 확인 안 됨($error)"); runCatching { r.destroy() } }
            })
        }
    }

    /** ① 5초 녹음하며 소리 크기를 잰다. */
    @SuppressLint("MissingPermission") // start 에서 먼저 본다.
    private fun record(ctx: Context, g: Int, kinds: List<Kind>) {
        step = "지금 말하세요: “$PHRASE” (1번째)"
        thread {
            val pcm = java.io.ByteArrayOutputStream()
            val levels = ArrayList<Int>()
            val end = VoiceEndpoint(RATE)
            var heardAt = -1
            var endAt = -1
            val failed = runCatching {
                val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val mic = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 6400) * 2)
                try {
                    check(mic.state == AudioRecord.STATE_INITIALIZED) { "마이크를 열 수 없음" }
                    mic.startRecording()
                    val buf = ByteArray(3200)
                    while (g == gen && levels.size < RECORD_MS / 100) {
                        val n = mic.read(buf, 0, buf.size)
                        check(n > 0) { "마이크 읽기 실패($n)" }
                        pcm.write(buf, 0, n)
                        levels.add(level(buf, n))
                        val over = end.hear(buf, n)
                        if (heardAt < 0 && end.started) heardAt = levels.size
                        if (endAt < 0 && over) endAt = levels.size
                    }
                } finally { mic.release() }
            }.exceptionOrNull()
            main.post {
                if (g != gen) return@post
                if (failed != null) { finish("마이크 녹음 실패: ${failed.message}"); return@post }
                val sorted = levels.sorted()
                add("① 마이크: 가장 큰 소리 ${sorted.last()}, 보통 ${sorted[sorted.size / 2]}, 가장 조용 ${sorted.first()} (0~32767)")
                add("   말소리 시작 ${if (heardAt < 0) "못 찾음" else "${heardAt / 10.0}초"}, 말 끝 ${if (endAt < 0) "못 찾음" else "${endAt / 10.0}초"}")
                piped(ctx, g, kinds, pcm.toByteArray(), 0)
            }
        }
    }

    private fun level(b: ByteArray, n: Int): Int {
        var sum = 0.0
        for (i in 0 until n / 2) {
            val v = ((b[i * 2 + 1].toInt() shl 8) or (b[i * 2].toInt() and 0xff)).toShort().toDouble()
            sum += v * v
        }
        return sqrt(sum / maxOf(1, n / 2)).toInt()
    }

    /** ② 같은 녹음을 인식기마다 흘려 넣는다(말 속도 그대로). */
    private fun piped(ctx: Context, g: Int, kinds: List<Kind>, pcm: ByteArray, i: Int) {
        if (g != gen) return
        if (i >= kinds.size || Build.VERSION.SDK_INT < 33) { live(ctx, g, kinds, 0); return }
        step = "녹음을 넣어 보는 중 (${i + 1}/${kinds.size}), 말하지 마세요"
        val (read, write) = runCatching { ParcelFileDescriptor.createPipe() }.getOrNull() ?: run { live(ctx, g, kinds, 0); return }
        val intent = PhoneEar.intent()
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, read)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, RATE)
        var sent = 0
        ask(ctx, g, kinds[i], intent, "② 녹음 넣기", after = { runCatching { read.close() }; piped(ctx, g, kinds, pcm, i + 1) }, sentBytes = { sent })
        thread {
            runCatching {
                ParcelFileDescriptor.AutoCloseOutputStream(write).use { out ->
                    var at = 0
                    while (g == gen && at < pcm.size) {
                        val n = minOf(3200, pcm.size - at)
                        out.write(pcm, at, n)
                        at += n; sent = at
                        Thread.sleep(100)
                    }
                }
            }
        }
    }

    /** ③ 인식기가 마이크를 직접 연다(원래 길). */
    private fun live(ctx: Context, g: Int, kinds: List<Kind>, i: Int) {
        if (g != gen) return
        if (i >= kinds.size) { finish("검사 끝. [결과 복사]를 눌러 보내 주세요."); return }
        step = "‘띵’ 뒤에 말하세요: “$PHRASE” (${i + 2}번째)"
        ask(ctx, g, kinds[i], PhoneEar.intent(), "③ 직접 듣기", after = { main.postDelayed({ live(ctx, g, kinds, i + 1) }, 1_000) })
    }

    /** 인식기 하나에 한 번 물어 결과를 적고 [after]로 넘어간다. */
    private fun ask(ctx: Context, g: Int, kind: Kind, intent: Intent, what: String, after: () -> Unit, sentBytes: (() -> Int)? = null) {
        drop()
        var done = false
        var partial = ""
        var began = false
        var loud = -100f
        lateinit var timeout: Runnable
        fun end(result: String) {
            if (done || g != gen) return
            done = true
            main.removeCallbacks(timeout)
            drop()
            val extra = buildString {
                if (partial.isNotEmpty()) append(", 중간 글 “$partial”")
                append(if (began) ", 말 시작 알아챔" else ", 말 시작 못 알아챔")
                if (sentBytes != null) append(", 넣은 소리 ${sentBytes() / (RATE * 2 / 10) / 10.0}초")
                else if (loud > -100f) append(", 소리 세기 ${loud.toInt()}")
            }
            add("$what · ${kind.name}: $result$extra")
            after()
        }
        timeout = Runnable { end("답 없음(${ANSWER_MS / 1000}초)") }
        val r = runCatching { kind.make(ctx) }.getOrNull() ?: run { end("만들 수 없음"); return }
        rec = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(p: Bundle?) {}
            override fun onBeginningOfSpeech() { began = true }
            override fun onRmsChanged(rmsdB: Float) { if (rmsdB > loud) loud = rmsdB }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onPartialResults(b: Bundle?) { first(b)?.let { partial = it } }
            override fun onError(error: Int) = end("오류 $error(${meaning(error)})")
            override fun onResults(b: Bundle?) = end(first(b)?.let { "알아들음 “$it”" } ?: "빈 결과")
        })
        main.postDelayed(timeout, ANSWER_MS)
        runCatching { r.startListening(intent) }.onFailure { end("시작 실패") }
    }

    private fun first(b: Bundle?): String? = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull { !it.isNullOrBlank() }

    /** 인식기 오류 번호의 뜻(순수). */
    internal fun meaning(code: Int): String = when (code) {
        1, 2 -> "인터넷"
        3 -> "마이크 소리"
        4 -> "서버"
        5 -> "앱 쪽"
        6 -> "말소리 없음"
        7 -> "못 알아들음"
        8 -> "바쁨"
        9 -> "권한"
        10 -> "요청이 많음"
        11 -> "서버 끊김"
        12 -> "한국어 모름"
        13 -> "한국어 안 받음"
        14 -> "지원 확인 실패"
        else -> "모름"
    }
}
