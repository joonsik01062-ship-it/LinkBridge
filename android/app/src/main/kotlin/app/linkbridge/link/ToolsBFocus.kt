package app.linkbridge.link

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.linkbridge.core.FlipDetector
import app.linkbridge.core.MsgType
import app.linkbridge.core.ToolsBMessages

/**
 * 뒤집기 집중 모드(⑥): 폰을 엎어 3초 두면 타이머가 시작되고, 다시 들면 멈춘다. 켜진 동안 10초마다 노트북에 집중 상태를 알려
 * 노트북 앱 안의 폰 알림 보여 주기를 멈추게 한다(노트북이 30초 넘게 신호를 못 받으면 스스로 푼다 = 연결이 끊기면 해제).
 * 타이머와 오늘 집중 시간은 이 폰 안에서만 센다. 운영체제의 알림은 건드리지 않는다.
 */
object ToolsBFocus : SensorEventListener {
    /** 엎기 감지를 켜 두었는가(스위치). */
    var armed by mutableStateOf(false); private set
    var active by mutableStateOf(false); private set
    var startedAt by mutableLongStateOf(0L); private set
    var todaySecs by mutableLongStateOf(0L); private set
    var sensorMissing by mutableStateOf(false); private set

    private val det = FlipDetector()
    private var app: Context? = null

    fun restore(ctx: Context) {
        app = ctx.applicationContext
        todaySecs = ToolsBPrefs.focusToday(ctx)
        if (ToolsBPrefs.flipArmed(ctx)) setArmed(ctx, true)
    }

    fun setArmed(ctx: Context, on: Boolean) {
        val c = ctx.applicationContext
        app = c
        val sm = c.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        sm.unregisterListener(this)
        if (on) {
            val s = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            if (s == null) { sensorMissing = true; armed = false; ToolsBPrefs.setFlipArmed(c, false); return }
            sensorMissing = false
            sm.registerListener(this, s, SensorManager.SENSOR_DELAY_NORMAL)
        } else {
            det.reset()
        }
        armed = on
        ToolsBPrefs.setFlipArmed(c, on)
    }

    override fun onSensorChanged(e: SensorEvent) {
        val z = e.values.getOrNull(2) ?: return
        when (det.onSample(z, e.timestamp / 1_000_000)) {
            FlipDetector.Event.STARTED -> begin("엎어 두었어요")
            FlipDetector.Event.ENDED -> end(true, "다시 들었어요")
            null -> {}
        }
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    /** 버튼으로 바로 시작(엎기 감지 없이도 쓸 수 있다). */
    fun manualStart() = begin("직접 시작했어요")

    fun manualEnd() = end(true, "직접 끝냈어요")

    private fun begin(why: String) {
        if (active) return
        active = true
        startedAt = SystemClock.elapsedRealtime()
        ToolsBHub.addRecent("집중 모드를 시작했어요($why).")
        sendState(true)
    }

    /** [tell]이 참이면 노트북에도 끝났다고 알린다(노트북이 먼저 끝낸 경우는 거짓). */
    private fun end(tell: Boolean, why: String) {
        if (!active) return
        val secs = (SystemClock.elapsedRealtime() - startedAt) / 1000
        active = false
        app?.let { todaySecs = ToolsBPrefs.addFocus(it, secs) }
        ToolsBHub.addRecent("집중 모드를 끝냈어요($why): ${secs / 60}분 ${secs % 60}초.")
        if (tell) sendState(false, secs)
    }

    /** 노트북에서 "집중 모드 끝내기"(긴급 해제)를 눌렀다. */
    fun endFromLaptop() = end(false, "노트북에서 끝냈어요")

    /** 켜져 있는 동안 10초마다. */
    fun heartbeat() {
        if (active) sendState(true)
    }

    private fun sendState(on: Boolean, elapsed: Long = (SystemClock.elapsedRealtime() - startedAt) / 1000) {
        val t = ToolsBHub.directTargets(ToolsBMessages.F_FOCUS)
        for (d in t) ToolsBHub.sendRaw(d, MsgType.FOCUS_STATE, ToolsBMessages.focusState(on, elapsed))
    }
}
