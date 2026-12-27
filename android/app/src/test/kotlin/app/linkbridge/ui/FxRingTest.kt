package app.linkbridge.ui

import kotlin.test.Test
import kotlin.test.assertTrue

/** 노트북을 만지는 일과 관계없는 도구·설정이 다이얼에 다시 끼어들지 않는지 본다(사용자가 정함). 이것들은 도구 탭 '조종' 줄에 있다. */
class FxRingTest {
    private val out = listOf("fx_hud", "fx_auto", "fx_fling", "fx_pen", "fx_clap", "fx_presence", "holo", "web", "cmd", "audio_more", "uni_allow", "share_allow", "remote_more", "tools", "help", "legend", "a11y")

    @Test
    fun `도구와 설정은 다이얼에 없고 도구 탭에서 열린다`() {
        for (mode in RingMode.values()) {
            val ids = DialModel.allIds(RingCatalog.build(mode, object : RingHost {}))
            for (i in out) assertTrue(i !in ids, "[$mode] $i")
        }
        for (row in listOf("fx", "holo", "web", "cmd", "audio", "remote")) assertTrue(ControlTools.ALL.any { it.id == row }, row)
    }
}
