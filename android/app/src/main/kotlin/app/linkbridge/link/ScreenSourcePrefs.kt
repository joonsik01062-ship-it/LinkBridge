package app.linkbridge.link

import android.content.Context

/** 노트북이 이 폰의 화면을 보고 조작해도 되는가(스위치). 기본 꺼짐(직접 켜야 함): 시작할 때마다 안드로이드가 화면 공유 허용 창을 따로 띄운다. */
object ScreenSourcePrefs {
    private const val FILE = "screen_source"
    fun enabled(c: Context): Boolean = c.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean("enabled", false)
    fun setEnabled(c: Context, on: Boolean) { c.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean("enabled", on).apply() }
}
