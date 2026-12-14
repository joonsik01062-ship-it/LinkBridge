package app.linkbridge.link

import android.content.Context
import app.linkbridge.core.NightLimit
import app.linkbridge.core.PcmQueue

/** 소리 넘겨받기 설정(지연 한도·밤 음량 제한). 비밀은 없다. */
object AudioCastPrefs {
    private const val FILE = "audio_cast"
    private fun sp(c: Context) = c.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun limitMs(c: Context): Int = PcmQueue.clamp(sp(c).getInt("limit_ms", PcmQueue.DEFAULT_LIMIT_MS))
    fun setLimitMs(c: Context, v: Int) = sp(c).edit().putInt("limit_ms", PcmQueue.clamp(v)).apply()

    fun nightOn(c: Context): Boolean = sp(c).getBoolean("night_on", false)
    fun setNightOn(c: Context, v: Boolean) = sp(c).edit().putBoolean("night_on", v).apply()

    fun nightPercent(c: Context): Int = NightLimit.clampPercent(sp(c).getInt("night_percent", NightLimit.DEFAULT_PERCENT))
    fun setNightPercent(c: Context, v: Int) = sp(c).edit().putInt("night_percent", NightLimit.clampPercent(v)).apply()
}
