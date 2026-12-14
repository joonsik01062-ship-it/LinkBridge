package app.linkbridge.link

import android.content.Context

/**
 * 노트북이 키보드·마우스로 이 폰을 조작해도 되는가(통합 입력). 기본 꺼짐: 직접 켜야 한다.
 * "항상 허용"은 이 폰에서만 정하고 노트북이 바꿀 수 없다(기기 번호 하나만 저장).
 */
object UniInputPrefs {
    private const val FILE = "uni_input"
    private fun p(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun enabled(c: Context): Boolean = p(c).getBoolean("enabled", false)
    fun setEnabled(c: Context, on: Boolean) { p(c).edit().putBoolean("enabled", on).apply() }

    fun alwaysAllowed(c: Context): String? = p(c).getString("always_device", null)?.takeIf { it.isNotEmpty() }
    fun setAlwaysAllowed(c: Context, deviceId: String?) { p(c).edit().putString("always_device", deviceId ?: "").apply() }
    fun isAlways(c: Context, deviceId: String): Boolean = alwaysAllowed(c)?.equals(deviceId, true) == true
}
