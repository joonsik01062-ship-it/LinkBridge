package app.linkbridge.link

import android.content.Context

/**
 * 상시 연결 설정. 암호화 저장소(Keystore 필요)와 따로 평문 SharedPreferences에 두는 것은 두 값뿐이고 비밀이 아니다:
 * 켜짐 여부, 등록된 기기가 있는지. 부팅 수신기가 저장소를 열지 않고도 서비스를 켤지 판단하려는 것이다.
 */
object LinkPrefs {
    private const val FILE = "lb_link"
    private fun sp(c: Context) = c.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 기본값 켜짐. */
    fun alwaysOn(c: Context): Boolean = sp(c).getBoolean("always_on", true)
    fun setAlwaysOn(c: Context, on: Boolean) = sp(c).edit().putBoolean("always_on", on).apply()

    fun hasPeers(c: Context): Boolean = sp(c).getBoolean("has_peers", false)
    fun setHasPeers(c: Context, v: Boolean) = sp(c).edit().putBoolean("has_peers", v).apply()
}
