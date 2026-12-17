package app.linkbridge.link

import android.content.Context

/**
 * 노트북 화면 보기 중 '앱 고정'(화면 고정)을 쓸지. 기본 꺼짐.
 * 켜면 알림창·뒤로가기·최근 앱이 막혀 다른 앱이나 [도구] 탭으로 못 나가므로 원하는 사람만 설정에서 켠다.
 */
object ScreenLockPrefs {
    private const val FILE = "screen_lock"
    fun enabled(c: Context): Boolean = c.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean("pin_on_control", false)
    fun setEnabled(c: Context, on: Boolean) { c.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean("pin_on_control", on).apply() }
}
