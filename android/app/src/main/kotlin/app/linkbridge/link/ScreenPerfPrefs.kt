package app.linkbridge.link

import android.content.Context

/** 화면 보기의 지연 상태 표시줄(디버그) 스위치. 기본 꺼짐: 켜면 화면 위에 단계별 시간·프레임·크기가 한 줄로 보인다(docs/제작-지연.md). */
object ScreenPerfPrefs {
    private const val FILE = "screen_perf"
    fun overlay(c: Context): Boolean = c.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean("overlay", false)
    fun setOverlay(c: Context, on: Boolean) { c.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean("overlay", on).apply() }
}
