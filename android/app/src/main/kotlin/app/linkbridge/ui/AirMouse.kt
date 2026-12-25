package app.linkbridge.ui

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.roundToInt

/**
 * 공중 마우스: 켜져 있는 동안(누르고 있는 동안만) 자이로(TYPE_GYROSCOPE) 각속도로 커서를 움직인다.
 * 센서 리스너는 [stop] 에서 반드시 풀린다(화면이 멈추거나 손을 떼면 호출). 자이로가 없으면 [available] 이 false.
 */
class AirMouse(ctx: Context, private val rotation: () -> Int, private val send: (Int, Int) -> Unit) : SensorEventListener {
    private val sm = ctx.applicationContext.getSystemService(SensorManager::class.java)
    private val gyro: Sensor? = sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    val available: Boolean get() = gyro != null
    var gain = 1f
    /** 위아래 방향 뒤집기(가로로 쓸 때 방향이 반대로 느껴지면 켠다). */
    var invertY = false
    var running = false; private set
    private var lastTs = 0L
    private var remX = 0f; private var remY = 0f

    fun start() {
        if (running || gyro == null) return
        lastTs = 0L; remX = 0f; remY = 0f
        running = sm?.registerListener(this, gyro, 10_000, 0) == true // 약 100Hz: 화면 60Hz 보다 촘촘하게
    }

    /** 남은 소수 이동을 버린다([가운데]·화면 복귀 때). */
    fun resetRemainder() { remX = 0f; remY = 0f }

    fun stop() {
        if (!running) return
        runCatching { sm?.unregisterListener(this) }
        running = false
    }

    override fun onSensorChanged(e: SensorEvent) {
        if (!running || e.values.size < 3) return
        val last = lastTs
        lastTs = e.timestamp
        if (last == 0L) return
        val dt = (e.timestamp - last) / 1_000_000_000f
        val (dx, dy) = AirMouseMath.delta(e.values[0], e.values[1], e.values[2], rotation(), dt, gain, invertY)
        val fx = remX + dx; val fy = remY + dy
        val ix = fx.roundToInt(); val iy = fy.roundToInt()
        remX = fx - ix; remY = fy - iy
        if (ix != 0 || iy != 0) send(ix, iy)
    }

    override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {}
}
