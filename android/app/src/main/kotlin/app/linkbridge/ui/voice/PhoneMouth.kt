package app.linkbridge.ui.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.util.Locale

/** 목소리 하나(고르는 규칙을 시험하려고 필요한 것만). */
internal data class MouthVoice(val name: String, val lang: String, val network: Boolean, val missing: Boolean, val quality: Int)

/** 한국어 목소리 고르기(순수): 폰에 받아 둔 것이 먼저고, 없으면 인터넷 목소리. 하나도 없으면 null. */
internal fun pickVoice(all: List<MouthVoice>): MouthVoice? =
    all.filter { (it.lang == "ko" || it.lang == "kor") && !it.missing }.sortedWith(compareBy<MouthVoice> { it.network }.thenByDescending { it.quality }.thenBy { it.name }).firstOrNull()

/**
 * 대답할 때의 미디어 소리 크기(순수). 사용자가 정한 범위에서 둘레를 보고 고른다: 시끄러우면 50%, 조용하면 33%, 모르면 40%.
 * 꺼 두었으면(0) 손대지 않는다(null).
 */
internal fun answerVolume(now: Int, max: Int, noisy: Boolean?): Int? {
    if (now <= 0 || max <= 0) return null
    val percent = when (noisy) { true -> 50; false -> 33; null -> 40 }
    return ((max * percent + 50) / 100).takeIf { it > 0 && it != now }
}

/**
 * 폰의 읽어 주기(TTS)로 짧게 대답한다. 준비가 안 됐으면 기다리지 않고 글로만 둔다. 소리는 저장하지 않는다. 메인 스레드에서만 부른다.
 * 말하는 동안 폰에서 나던 소리는 끄지 않고 잠깐 작게만 한다.
 */
internal class PhoneMouth(private val ctx: Context, private val main: Handler, private val beepLeft: () -> Long, private val noisy: () -> Boolean?, private val before: () -> Unit, private val calling: () -> Boolean, private val onNoVoice: (Boolean) -> Unit) : VoiceMouth {
    private val am = ctx.getSystemService(AudioManager::class.java)
    private val how = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(how).build()
    private var tts: TextToSpeech? = null
    private var gen = 0
    private var able = false
    private var no = 0
    private var done: (() -> Unit)? = null
    private val late = Runnable { finish(no, stop = true) }

    /** 미리 준비한다(처음 말할 때 늦지 않게). */
    fun warm() {
        if (tts != null) return
        val g = ++gen
        tts = runCatching { TextToSpeech(ctx) { st -> main.post { if (g == gen) ready(st == TextToSpeech.SUCCESS) } } }.getOrNull()
        if (tts == null) onNoVoice(true)
    }

    fun release() {
        stop()
        gen++; able = false
        tts?.let { t -> runCatching { t.shutdown() } }
        tts = null
    }

    private fun ready(ok: Boolean) {
        val t = tts ?: return
        able = ok && runCatching { korean(t) }.getOrDefault(false)
        if (able) {
            t.setAudioAttributes(how)
            t.setSpeechRate(RATE)
            t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                private fun on(id: String?, f: (Int) -> Unit) { main.post { id?.toIntOrNull()?.let { if (it == no) f(it) } } }
                override fun onStart(id: String?) = on(id) { main.removeCallbacks(late); main.postDelayed(late, limit) }
                override fun onDone(id: String?) = on(id) { finish(it) }
                @Deprecated("옛 폰") override fun onError(id: String?) = on(id) { finish(it) }
                override fun onError(id: String?, code: Int) = on(id) { finish(it) }
                override fun onStop(id: String?, interrupted: Boolean) = on(id) { finish(it) }
            })
        }
        onNoVoice(!able)
        if (!able) { gen++; runCatching { t.shutdown() }; tts = null } // 목소리를 받은 뒤 다시 켜면 새로 찾는다
    }

    private fun korean(t: TextToSpeech): Boolean {
        if (t.setLanguage(Locale.KOREA) < TextToSpeech.LANG_AVAILABLE) return false
        val all: List<Voice> = runCatching { t.voices?.filterNotNull() }.getOrNull().orEmpty()
        // 목록을 안 주는 엔진은 기본 한국어 목소리를 그대로 쓴다.
        val best = pickVoice(all.map { MouthVoice(it.name, it.locale.language, it.isNetworkConnectionRequired, TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED in it.features.orEmpty(), it.quality) }) ?: return all.isEmpty()
        all.firstOrNull { it.name == best.name }?.let { t.voice = it }
        return true
    }

    private var limit = 0L

    override fun ready() = able && !calling()

    override fun say(text: String, maxMs: Long, done: () -> Unit) {
        val t = tts
        if (t == null || !ready()) { main.post(done); return }
        val n = ++no
        this.done = done
        limit = maxMs
        main.removeCallbacks(late)
        // '띵' 소리가 울리는 중이면 끝난 뒤에 말한다: 겹치면 대답이 묻힌다.
        val wait = beepLeft()
        if (wait > 0) main.postDelayed({ if (n == no) speak(t, text, n) }, wait) else speak(t, text, n)
    }

    private fun speak(t: TextToSpeech, text: String, n: Int) {
        before()
        louder()
        runCatching { am?.requestAudioFocus(focus) }
        main.postDelayed(late, START_MS) // 이 안에 소리가 안 나오면 글로만 둔다
        if (runCatching { t.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), "$n") }.getOrDefault(TextToSpeech.ERROR) != TextToSpeech.SUCCESS) main.post { finish(n) }
    }

    private fun finish(n: Int, stop: Boolean = false) {
        if (n != no) return
        val d = done ?: return
        done = null
        main.removeCallbacks(late)
        if (stop) runCatching { tts?.stop() }
        quieter()
        runCatching { am?.abandonAudioFocusRequest(focus) }
        d()
    }

    override fun stop() {
        if (done == null) return
        no++; done = null
        main.removeCallbacks(late)
        runCatching { tts?.stop() }
        quieter()
        runCatching { am?.abandonAudioFocusRequest(focus) }
    }

    /** 바꾸기 전의 미디어 소리 크기(안 바꿨으면 -1). */
    private var was = -1
    private var now = -1

    /** 대답하는 동안만 미디어 소리를 알맞은 크기로 맞춘다([answerVolume]). 꺼 두었거나 이어폰을 낀 때는 손대지 않는다. */
    private fun louder() {
        if (was >= 0) return
        val a = am ?: return
        runCatching {
            if (a.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in EARS }) return
            val v = a.getStreamVolume(AudioManager.STREAM_MUSIC)
            val want = answerVolume(v, a.getStreamMaxVolume(AudioManager.STREAM_MUSIC), noisy()) ?: return
            // 바꾼 채로 앱이 꺼져도 다음에 켤 때 되돌리게 먼저 적는다.
            if (!saved(ctx).edit().putInt(WAS, v).putInt(NOW, want).commit()) return
            a.setStreamVolume(AudioManager.STREAM_MUSIC, want, 0)
            was = v; now = want
        }
    }

    /** 그사이 사용자가 소리를 만졌으면 그대로 둔다. */
    private fun quieter() {
        val a = am ?: return
        if (was < 0) return
        runCatching { if (a.getStreamVolume(AudioManager.STREAM_MUSIC) == now) a.setStreamVolume(AudioManager.STREAM_MUSIC, was, 0) }
        was = -1
        saved(ctx).edit().remove(WAS).remove(NOW).apply()
    }

    companion object {
        private const val WAS = "vol_was"
        private const val NOW = "vol_now"
        private fun saved(c: Context) = c.getSharedPreferences("voice", Context.MODE_PRIVATE)

        /** 대답하던 중에 앱이 꺼져 소리가 커진 채로 남았으면 되돌린다(앱이 켜질 때 부른다). */
        fun restore(c: Context) {
            val sp = saved(c)
            val was = sp.getInt(WAS, -1)
            if (was < 0) return
            val a = c.getSystemService(AudioManager::class.java) ?: return
            runCatching { if (a.getStreamVolume(AudioManager.STREAM_MUSIC) == sp.getInt(NOW, -1)) a.setStreamVolume(AudioManager.STREAM_MUSIC, was, 0) }
            sp.edit().remove(WAS).remove(NOW).apply()
        }

        private const val RATE = 1.15f
        private const val START_MS = 1_500L
        private val EARS = setOf(AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_HEARING_AID)
    }
}
