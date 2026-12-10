package app.linkbridge.link

import android.content.Context
import app.linkbridge.core.HandleGesture

/** 옆 손잡이 설정(비밀 아님). 기본: 켜짐(단 "다른 앱 위에 표시" 권한을 허용해야 뜬다), 오른쪽, 투명, 당기는 거리 화면 너비의 1/3. */
object HandlePrefs {
    private const val FILE = "lb_handle"
    private fun sp(c: Context) = c.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun enabled(c: Context) = sp(c).getBoolean("enabled", true)
    fun setEnabled(c: Context, v: Boolean) = sp(c).edit().putBoolean("enabled", v).apply()

    fun rightSide(c: Context) = sp(c).getBoolean("right", true)
    fun setRightSide(c: Context, v: Boolean) = sp(c).edit().putBoolean("right", v).apply()

    /** 평소 막대의 불투명도 0~100(기본 25). 당기는 동안은 진행 막대를 항상 보인다. */
    fun opacityPercent(c: Context) = sp(c).getInt("opacity", 25).coerceIn(0, 100)
    fun setOpacityPercent(c: Context, v: Int) = sp(c).edit().putInt("opacity", v.coerceIn(0, 100)).apply()

    fun pullFraction(c: Context) = sp(c).getFloat("pull", HandleGesture.DEFAULT_FRACTION)
        .coerceIn(HandleGesture.MIN_FRACTION, HandleGesture.MAX_FRACTION)
    fun setPullFraction(c: Context, v: Float) = sp(c).edit().putFloat("pull", v).apply()

    /** 첫 실행 권한 안내를 이미 보여 줬는가. */
    fun onboarded(c: Context) = sp(c).getBoolean("onboarded", false)
    fun setOnboarded(c: Context) = sp(c).edit().putBoolean("onboarded", true).apply()
}
