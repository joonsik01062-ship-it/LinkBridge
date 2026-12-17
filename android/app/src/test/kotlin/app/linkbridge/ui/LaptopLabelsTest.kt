package app.linkbridge.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** 폰 안내문의 노트북 스위치·탭 이름이 노트북 앱(desktop/ui)에 글자 그대로 있는지 대조한다(어긋나면 사용자가 없는 스위치를 찾게 된다). */
class LaptopLabelsTest {
    private fun uiDir(): File {
        var d: File? = File("").absoluteFile
        while (d != null) {
            val c = File(d, "desktop/ui")
            if (c.isDirectory) return c
            d = d.parentFile
        }
        error("desktop/ui 를 찾지 못했어요(리포지토리 안에서 실행해야 해요)")
    }

    private fun uiText(): String = uiDir().listFiles { f -> f.extension in setOf("html", "js") }!!.sortedBy { it.name }.joinToString("\n") { it.readText() }

    @Test
    fun `폰이 말하는 스위치 이름은 노트북 UI 라벨과 글자 그대로 같다`() {
        val text = uiText()
        val missing = LaptopLabels.SWITCHES.filter { it !in text }
        assertTrue(missing.isEmpty(), "노트북 UI에 없는 스위치 이름: $missing")
    }

    @Test
    fun `폰이 말하는 탭 이름은 노트북 메뉴 글자와 같다`() {
        val html = File(uiDir(), "index.html").readText()
        val missing = LaptopLabels.TABS.filter { ">$it</button>" !in html }
        assertTrue(missing.isEmpty(), "노트북 메뉴에 없는 탭 이름: $missing")
    }
}
