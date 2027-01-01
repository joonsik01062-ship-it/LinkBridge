package app.linkbridge.ui.voice

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.linkbridge.core.StopWordRules
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread

/**
 * 폰이 말하는 동안에만 "이지스"를 듣는 작은 엔진. 기본 꺼짐, 모델(약 82MB)은 단추를 눌러야 받는다.
 * 어디서든 실패하면 false 를 돌려 지금까지의 끼어들기를 쓴다.
 */
object StopWord {
    private const val KEY = "stop_word"
    private const val LOADING = "stop_word_loading"
    private val main = Handler(Looper.getMainLooper())

    /** 설정 화면에 보이는 한 줄. */
    var status by mutableStateOf("")
        private set
    var busy by mutableStateOf(false)
        private set

    private var model: Model? = null
    private var loading = false
    private var keep = false
    private var ear: Listen? = null
    private var watching = false
    @Volatile private var cancel = false

    private fun prefs(c: Context) = c.getSharedPreferences("voice", Context.MODE_PRIVATE)
    fun enabled(c: Context): Boolean {
        // 올리는 중이 아닌데 표시가 남아 있으면, 지난번에 올리다가 앱이 꺼진 것이다.
        if (!loading && prefs(c).getBoolean(LOADING, false)) {
            prefs(c).edit().putBoolean(KEY, false).putBoolean(LOADING, false).apply()
            status = "지난번에 듣기 엔진을 올리다가 앱이 꺼져서 이 기능을 껐어요."
        }
        return prefs(c).getBoolean(KEY, false)
    }
    fun setEnabled(c: Context, v: Boolean) {
        prefs(c).edit().putBoolean(KEY, v).apply()
        if (!v) { cancel = true; release() }
    }

    private fun root(c: Context) = File(c.filesDir, "stopword")
    private fun dir(c: Context) = File(root(c), StopWordRules.NAME)
    /** 확인값이 맞은 것만 이 자리로 옮기므로, 폴더가 있으면 온전하다. */
    fun ready(c: Context) = dir(c).isDirectory
    /** 받다 만 것까지, 지울 것이 남아 있는가. */
    fun hasFiles(c: Context) = root(c).exists()

    fun download(context: Context) {
        val c = context.applicationContext
        if (busy || ready(c)) return
        busy = true
        cancel = false
        status = "받는 중…"
        thread(name = "stopword-get") {
            val root = root(c)
            val zip = File(root, "model.zip")
            val out = File(root, "part")
            val why = runCatching {
                root.deleteRecursively()
                check(root.mkdirs()) { "폴더를 못 만들었어요" }
                check(StatFs(root.path).availableBytes > 450_000_000L) { "남은 공간이 450MB보다 적어요" }
                fetch(zip)
                ZipInputStream(zip.inputStream().buffered()).use { z ->
                    while (true) {
                        val e = z.nextEntry ?: break
                        check(!cancel) { "그만뒀어요" }
                        val f = checkNotNull(StopWordRules.inside(out, e.name)) { "압축 파일이 이상해요" }
                        if (e.isDirectory) f.mkdirs() else { f.parentFile?.mkdirs(); f.outputStream().use { z.copyTo(it) } }
                    }
                }
                check(File(out, StopWordRules.NAME).renameTo(dir(c))) { "옮기지 못했어요" }
            }.exceptionOrNull()
            zip.delete()
            out.deleteRecursively()
            if (why != null) root.delete() // 비었을 때만 지워진다
            main.post {
                busy = false
                status = if (why == null) "받았어요." else "못 받았어요: ${why.message ?: why.javaClass.simpleName}"
            }
        }
    }

    private fun fetch(to: File) {
        val h = URL(StopWordRules.URL).openConnection() as HttpURLConnection
        h.connectTimeout = 15_000
        h.readTimeout = 30_000
        try {
            check(h.responseCode == 200) { "서버 응답 ${h.responseCode}" }
            val sha = MessageDigest.getInstance("SHA-256")
            var n = 0L
            var shown = -1L
            h.inputStream.use { i ->
                to.outputStream().use { o ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val r = i.read(buf)
                        if (r < 0) break
                        check(!cancel) { "그만뒀어요" }
                        n += r
                        check(n <= StopWordRules.BYTES) { "파일이 예상보다 커요" }
                        sha.update(buf, 0, r)
                        o.write(buf, 0, r)
                        val pct = n * 100 / StopWordRules.BYTES
                        if (pct != shown) { shown = pct; main.post { if (busy) status = "받는 중 $pct%" } }
                    }
                }
            }
            check(n == StopWordRules.BYTES && sha.digest().joinToString("") { "%02x".format(it) } == StopWordRules.SHA256) { "파일 확인값이 달라요" }
        } finally {
            h.disconnect()
        }
    }

    fun delete(c: Context) {
        release()
        root(c).deleteRecursively()
        status = "지웠어요."
    }

    /** 모델을 미리 올린다(1초 넘게 걸리고 메모리를 수백 MB 쓴다). 메인 스레드에서 부른다. */
    fun warm(context: Context) {
        val c = context.applicationContext
        keep = true
        if (model != null || loading || !enabled(c) || !ready(c)) return
        watchMemory(c)
        val mem = ActivityManager.MemoryInfo().also { c.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        if (!StopWordRules.roomFor(mem.availMem, mem.lowMemory)) {
            status = "지금은 메모리가 모자라 지금까지의 방식으로 들어요."
            return
        }
        loading = true
        prefs(c).edit().putBoolean(LOADING, true).commit() // 올리다 죽어도 남아야 한다
        thread(name = "stopword-load") {
            val m = runCatching { Model(dir(c).absolutePath) }.getOrNull()
            main.post {
                loading = false
                prefs(c).edit().putBoolean(LOADING, false).apply()
                if (m == null) status = "엔진을 켜지 못했어요. 지금까지의 방식으로 들어요." else if (keep && enabled(c)) model = m else m.close()
            }
        }
    }

    /** 앱이 뒤로 가거나 메모리가 모자라면 돌려준다. 듣던 중이면 지금 방식으로 넘긴다. */
    private fun watchMemory(c: Context) {
        if (watching) return
        watching = true
        c.registerComponentCallbacks(object : ComponentCallbacks2 {
            private fun drop() {
                val e = ear
                release()
                e?.failed?.invoke()
            }
            override fun onTrimMemory(level: Int) { if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) drop() }
            @Deprecated("Deprecated in Java")
            override fun onLowMemory() = drop()
            override fun onConfigurationChanged(newConfig: Configuration) {}
        })
    }

    /** 듣기를 시작했으면 true. [called]·[failed]는 메인 스레드에서 한 번만 불린다. */
    @SuppressLint("MissingPermission")
    fun start(c: Context, called: () -> Unit, failed: () -> Unit): Boolean {
        stop()
        if (!enabled(c)) return false
        warm(c)
        val m = model ?: return false
        var rec: Recognizer? = null
        var mic: AudioRecord? = null
        var aec: AcousticEchoCanceler? = null
        val ok = runCatching {
            rec = Recognizer(m, RATE.toFloat(), StopWordRules.GRAMMAR).apply { setWords(true) }
            val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            mic = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, RATE))
            check(mic!!.state == AudioRecord.STATE_INITIALIZED)
            // 제 목소리를 지우는 장치가 없으면 스스로 멈출 수 있으니 쓰지 않는다.
            check(AcousticEchoCanceler.isAvailable())
            aec = AcousticEchoCanceler.create(mic!!.audioSessionId)?.also { it.enabled = true }
            check(aec?.enabled == true)
            mic!!.startRecording()
            check(mic!!.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        }.isSuccess
        if (!ok) {
            aec?.release(); mic?.release(); rec?.close()
            return false
        }
        ear = Listen(mic!!, rec!!, aec, called, failed).also { it.start() }
        return true
    }

    /** 돌아오면 마이크가 놓여 있다. */
    fun stop() {
        val e = ear ?: return
        ear = null
        e.off = true
        runCatching { e.mic.stop() }
        runCatching { e.join(500) }
    }

    /** 음성을 끄면 메모리를 돌려준다. */
    fun release() {
        stop()
        keep = false
        model?.close()
        model = null
    }

    private const val RATE = 16000

    private class Listen(
        val mic: AudioRecord,
        private val rec: Recognizer,
        private val aec: AcousticEchoCanceler?,
        private val called: () -> Unit,
        val failed: () -> Unit,
    ) : Thread("stopword-ear") {
        @Volatile var off = false

        override fun run() {
            var found = false
            var broke = false
            try {
                val buf = ShortArray(RATE / 10)
                var heldBack = 0
                while (!off && !found) {
                    val n = mic.read(buf, 0, buf.size)
                    if (n <= 0) { broke = !off; break }
                    heldBack += n
                    if (rec.acceptWaveForm(buf, n)) {
                        found = StopWordRules.heard(rec.result)
                        heldBack = 0
                    } else if (heldBack >= RATE * StopWordRules.WINDOW_MS / 1000) {
                        // 스피커 울림이 남으면 말이 끊기지 않는다: 기다리지 말고 판정한다.
                        found = StopWordRules.heard(rec.finalResult)
                        rec.reset()
                        heldBack = 0
                    }
                }
            } catch (t: Throwable) {
                broke = true
            } finally {
                runCatching { aec?.release() }
                runCatching { mic.release() }
                runCatching { rec.close() }
            }
            // 그사이 stop() 되었으면(ear 가 바뀜) 아무것도 하지 않는다.
            if (found || broke) main.post { if (ear === this) { ear = null; if (found) called() else failed() } }
        }
    }
}
