package app.linkbridge.ui.future

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.VibrationEffect
import android.os.Vibrator
import app.linkbridge.core.FtKey
import app.linkbridge.core.FxGlyph
import app.linkbridge.core.FxMicFailure
import app.linkbridge.link.ScreenViewer
import kotlin.math.sqrt

/**
 * 미래 도구 설정(기기 안에만 저장). 켠 기능은 저장되어 화면을 옮기거나 앱을 다시 켜도 계속된다([FxRuntime]).
 * 마이크·카메라는 권한이 이미 있고 앱이 화면에 있을 때만 쓴다. 켜기 안내는 기능마다 처음 한 번만 보인다.
 */
class FxPrefs(ctx: Context) {
    private val sp = ctx.applicationContext.getSharedPreferences("fx", Context.MODE_PRIVATE)
    /** 사용자가 켜 둔 기능 이름(hud·auto·fling·pen·clap·presence). */
    var enabled: Set<String> get() = sp.getStringSet("on", emptySet())?.toSet() ?: emptySet(); set(v) { sp.edit().putStringSet("on", v).apply() }
    fun remember(page: String, on: Boolean) { enabled = if (on) enabled + page else enabled - page }
    /** 마지막으로 도구를 켠 노트북. */
    var device: String get() = sp.getString("device", "").orEmpty(); set(v) { sp.edit().putString("device", v).apply() }
    /** 켜기 안내를 이미 본 기능. */
    var seen: Set<String> get() = sp.getStringSet("seen", emptySet())?.toSet() ?: emptySet(); set(v) { sp.edit().putStringSet("seen", v).apply() }
    var autoOpenPad: Boolean get() = sp.getBoolean("auto_pad", true); set(v) { sp.edit().putBoolean("auto_pad", v).apply() }
    var clapAction: Int get() = sp.getInt("clap_act", 0); set(v) { sp.edit().putInt("clap_act", v).apply() }
    var presenceAutoLock: Boolean get() = sp.getBoolean("presence_auto", false); set(v) { sp.edit().putBoolean("presence_auto", v).apply() }
    /** 끈 모양(이름 모음). */
    var penOff: Set<FxGlyph>
        get() = (sp.getStringSet("pen_off", emptySet()) ?: emptySet()).mapNotNull { n -> FxGlyph.values().firstOrNull { it.name == n } }.toSet()
        set(v) { sp.edit().putStringSet("pen_off", v.map { it.name }.toSet()).apply() }
    /** 휙 민감도 1(둔함)~3(예민). */
    var flingSens: Int get() = sp.getInt("fling_sens", 2); set(v) { sp.edit().putInt("fling_sens", v.coerceIn(1, 3)).apply() }
}

fun buzz(ctx: Context, ms: Long) {
    runCatching { ctx.getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE)) }
}

/** 센서 묶음: 필요한 것만 켜고, [stop] 에서 반드시 푼다. 없는 센서는 available 이 false 이고 콜백은 오지 않는다. */
class FxSensors(ctx: Context) : SensorEventListener {
    private val sm = ctx.applicationContext.getSystemService(SensorManager::class.java)
    private val accel = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val gyro = sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val prox = sm?.getDefaultSensor(Sensor.TYPE_PROXIMITY)
    private val light = sm?.getDefaultSensor(Sensor.TYPE_LIGHT)
    val hasAccel get() = accel != null
    val hasGyro get() = gyro != null
    val hasProx get() = prox != null
    val hasLight get() = light != null

    /** 메인 스레드에서 불린다. 시각은 elapsedRealtime 기준 ms. */
    var onAccel: ((Long, Float, Float, Float) -> Unit)? = null
    var onGyro: ((Long, Float, Float, Float) -> Unit)? = null
    var near: Boolean? = null; private set
    var lux: Float? = null; private set
    var gyroMag = 0f; private set
    private var on = false
    private var wantGyro = false

    /** 켜진 기능이 필요로 하는 센서만 등록한다(근접·조도는 [needProx]·[needLight] 일 때만). 화면만 열었을 때는 아무것도 등록하지 않는다. */
    fun start(needAccel: Boolean = true, needGyro: Boolean = false, needProx: Boolean = false, needLight: Boolean = false) {
        runCatching { sm?.unregisterListener(this) } // 다시 요청하는 근접·조도의 마지막 값은 새 값이 올 때까지 남긴다(재등록 순간 값이 비어 가림 판정이 풀리는 것을 막음). 요청하지 않은 것과 [stop] 뒤에는 지운다
        wantGyro = needGyro
        if (needAccel) accel?.let { sm?.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        if (needGyro) gyro?.let { sm?.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        if (needProx) prox?.let { sm?.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) } else near = null
        if (needLight) light?.let { sm?.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) } else lux = null
        on = true
    }

    fun stop() { if (on) { runCatching { sm?.unregisterListener(this) }; on = false; near = null; lux = null } }

    override fun onSensorChanged(e: SensorEvent) {
        val t = e.timestamp / 1_000_000L
        when (e.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> onAccel?.invoke(t, e.values[0], e.values[1], e.values[2])
            Sensor.TYPE_GYROSCOPE -> {
                gyroMag = sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2])
                onGyro?.invoke(t, e.values[0], e.values[1], e.values[2])
            }
            Sensor.TYPE_PROXIMITY -> near = e.values[0] < minOf(prox?.maximumRange ?: 5f, 5f)
            Sensor.TYPE_LIGHT -> lux = e.values[0]
        }
    }

    override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {}
}

/**
 * 마이크 크기(RMS)만 읽는다. 소리는 저장·전송하지 않고 버퍼를 계속 덮어쓴다. [stop] 에서 반드시 풀린다.
 * 시작을 못 하면 [fail] 에 한국어 이유. 돌다가 멈추면(시작·읽기 예외, 읽기 오류 코드, 다른 앱이 마이크를 가져감) [onError] 로 이유를 올린다
 * (호출 쪽이 스위치를 끄고 표시한다. 사용자가 직접 [stop] 한 경우에는 부르지 않는다. 다른 스레드에서 불리므로 메인으로 옮겨 받을 것).
 */
class FxMic(private val onLevel: (Long, Float) -> Unit, private val onError: (String) -> Unit = {}) {
    @Volatile private var run = false
    @Volatile private var gen = 0
    private var th: Thread? = null
    var fail: String? = null; private set

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (run) return true
        fail = null
        val rate = 16_000
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val frame = rate / 50 // 20ms
        if (min <= 0) { fail = "이 폰에서는 마이크 크기를 읽을 수 없어요."; return false }
        val rec = try { AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, frame * 4)) } catch (t: Throwable) { fail = "마이크를 열지 못했어요(권한을 확인해 주세요)."; return false }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { runCatching { rec.release() }; fail = "마이크를 열지 못했어요. 다른 앱이 쓰고 있거나 권한이 없을 수 있어요."; return false }
        run = true
        val my = ++gen
        th = Thread({
            val buf = ShortArray(frame)
            var why: String? = null
            try {
                rec.startRecording()
                if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) why = "마이크를 시작하지 못했어요. 다른 앱이 쓰고 있을 수 있어요."
                while (why == null && run && gen == my) {
                    val n = rec.read(buf, 0, frame)
                    if (n <= 0) { if (n < 0) why = FxMicFailure.text(n); if (n < 0) break; continue }
                    var s = 0.0
                    for (i in 0 until n) { val v = buf[i] / 32768.0; s += v * v }
                    onLevel(android.os.SystemClock.elapsedRealtime(), sqrt(s / n).toFloat())
                    java.util.Arrays.fill(buf, 0) // 소리 내용을 남기지 않는다
                }
            } catch (t: Throwable) { why = FxMicFailure.thrown(t)
            } finally {
                runCatching { rec.stop() }; runCatching { rec.release() }
                val mine = gen == my
                if (mine) run = false
                if (mine && why != null) { fail = why; runCatching { onError(why!!) } } // 사용자가 끈 경우(gen 이 바뀜)에는 알리지 않는다
            }
        }, "lb-fx-mic").apply { isDaemon = true; start() }
        return true
    }

    fun stop() { run = false; gen++; th = null }
    val running get() = run
}

/**
 * 노트북으로 키를 보내는 길: 화면 세션(입력 전용)을 쓴다. 이미 다른 화면(핸드폰 마우스·화면 보기)이 세션을 열어 두었으면 그것을 그대로 쓰고,
 * 아니면 영상 없는 입력 세션을 직접 열었다가 [stop] 에서 닫는다.
 */
class FxKeys(private val device: String, private val onProblem: (String) -> Unit) : ScreenViewer.Listener {
    private var own = false
    private var ready = false

    val usable get() = if (own) ready else ScreenViewer.active

    /** 필요할 때 세션을 연다(이미 있으면 아무것도 안 함). */
    fun ensure() {
        if (ScreenViewer.active) return
        own = ScreenViewer.start(device, true, this, video = false)
        ready = false
    }

    fun send(k: FtKey): Boolean {
        ensure()
        if (!usable) return false
        ScreenViewer.sendInput(listOf(k.event()))
        return true
    }

    fun stop() { if (own) { own = false; ready = false; ScreenViewer.stop() } }

    override fun onAccepted(width: Int, height: Int, controlGranted: Boolean) {
        ready = controlGranted
        if (!controlGranted) onProblem("노트북이 폰의 조종을 허용하지 않았어요. 노트북 앱의 '조종 허용'을 켜 주세요.")
    }
    override fun onFrame(bmp: android.graphics.Bitmap) {}
    override fun onEnded(reason: String) {
        own = false; ready = false
        app.linkbridge.core.ScreenGrace.endText(reason)?.let(onProblem)
            ?: if (reason == "busy") onProblem("노트북이 다른 화면 세션을 쓰는 중이라 키를 보낼 수 없어요.") else if (reason == "disabled") onProblem("노트북 앱에서 조종이 꺼져 있어요.") else Unit
    }
}
