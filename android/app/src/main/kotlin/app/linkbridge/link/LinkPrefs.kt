package app.linkbridge.link

import android.content.Context

/**
 * 상시 연결 설정. 암호화 저장소(Keystore 필요)와 따로 평문 SharedPreferences에 두는 것은 두 값뿐이고 비밀이 아니다:
 * 켜짐 여부, 서비스가 필요한지(등록된 기기가 있거나 상대에게 아직 못 전한 해제(보류 UNPAIR)가 있는지). 부팅 수신기가 저장소를 열지 않고도 서비스를 켤지 판단하려는 것이다.
 */
object LinkPrefs {
    private const val FILE = "lb_link"
    private fun sp(c: Context) = c.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 기본값 켜짐. */
    fun alwaysOn(c: Context): Boolean = sp(c).getBoolean("always_on", true)
    fun setAlwaysOn(c: Context, on: Boolean) = sp(c).edit().putBoolean("always_on", on).apply()

    /** 앱을 최근 앱에서 밀어 끄면 연결도 끈다. 기본 켜짐(사용자 결정, 8차). 끄면 앱을 닫아도 포그라운드 서비스가 연결을 유지한다. */
    const val STOP_ON_TASK_REMOVED_DEFAULT = true
    fun stopOnTaskRemoved(c: Context): Boolean = sp(c).getBoolean("stop_on_task_removed", STOP_ON_TASK_REMOVED_DEFAULT)
    fun setStopOnTaskRemoved(c: Context, on: Boolean) = sp(c).edit().putBoolean("stop_on_task_removed", on).apply()

    /** 폰이 조종·도구를 보낼 노트북으로 고른 기기 id(비밀 아님). 없으면 자동. */
    fun selectedDevice(c: Context): String? = sp(c).getString("selected_device", null)?.takeIf { it.isNotBlank() }
    fun setSelectedDevice(c: Context, id: String?) = sp(c).edit().apply { if (id.isNullOrBlank()) remove("selected_device") else putString("selected_device", id) }.apply()

    /** 서비스가 할 일이 있는지: 등록 기기 또는 보류 UNPAIR가 있다. (키 이름은 이전 버전과 같게 둔다.) */
    fun hasPeers(c: Context): Boolean = sp(c).getBoolean("has_peers", false)
    fun setHasPeers(c: Context, v: Boolean) = sp(c).edit().putBoolean("has_peers", v).apply()

    /** 알림 권한 요청을 거부당한 횟수. 첫 거부에는 안내 문구만, 두 번째 거부부터 앱 설정을 연다(시스템은 두 번 거부하면 창을 더 안 띄운다). */
    fun notifDenied(c: Context): Int = sp(c).getInt("notif_denied", 0)
    fun setNotifDenied(c: Context, n: Int) = sp(c).edit().putInt("notif_denied", n).apply()
}
