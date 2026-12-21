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

    private fun root(): File = uiDir().parentFile.parentFile

    @Test
    fun `소리 허용 스위치 이름이 폰 문구 노트북 응답 문구에서 모두 같다`() {
        assertTrue(app.linkbridge.core.AudioCastMessages.LAPTOP_SWITCH == LaptopLabels.AUDIO)
        assertTrue(LaptopLabels.AUDIO in app.linkbridge.core.AudioCastMessages.statusText("disabled", null))
        assertTrue(LaptopLabels.AUDIO in app.linkbridge.core.AudioCastMessages.stopText("disabled"))
        val xml = File(root(), "android/app/src/main/res/values/strings_audio.xml").readText()
        assertTrue("[${LaptopLabels.AUDIO}]" in xml, "audio_desc 가 실제 스위치 이름을 말해야 해요")
        val rs = File(root(), "desktop/lb-net/src/audio_cast.rs").readText()
        assertTrue("'${LaptopLabels.AUDIO}'" in rs, "노트북이 거절할 때 쓰는 문구가 스위치 이름과 달라요")
        for (old in listOf("폰으로 소리 보내기 허용")) {
            assertTrue(old !in xml && old !in rs && old !in uiText(), "예전 이름 '$old' 가 남아 있어요")
        }
    }

    @Test
    fun `노트북 안내가 폰의 없는 조종 메뉴를 가리키지 않는다`() {
        val text = uiText()
        assertTrue("폰 앱의 <b>[조종]" !in text && "폰의 [조종] →" !in text, "폰에 없는 [조종] 경로 안내가 남아 있어요")
    }

    /** 문장 속에 쓴 스위치 이름까지 대조: 폰 소스·문자열의 `[…허용]`·`[…받기]` 같은 대괄호 이름이 실제 노트북 라벨인지 본다. */
    @Test
    fun `폰 문장 속 스위치 이름은 상수를 거쳐 노트북 라벨과 같다`() {
        val kt = File(root(), "android/app/src/main/kotlin/app/linkbridge/ui/tools")
        val findCard = File(kt, "FindSection.kt").readText()
        val vault = File(kt, "VaultCard.kt").readText()
        val uni = File(kt, "UniInputCard.kt").readText()
        assertTrue("LaptopLabels.FIND" in findCard && "[내 자료 찾기·질문] 스위치" !in findCard)
        assertTrue("LaptopLabels.VAULT" in vault && "[안전 금고]" !in vault)
        assertTrue("LaptopLabels.UNI" in uni && "[통합 입력]에서" !in uni)
        // 노트북 안내가 폰의 실제 이름을 말한다
        val html = File(uiDir(), "index.html").readText()
        assertTrue("[노트북 화면 보기]" !in html, "폰에 [노트북 화면 보기] 버튼은 없어요(도구 탭 [화면 열기]·링 [노트북 화면])")
        assertTrue("도구 탭의 소리 넘겨받기" !in html, "폰의 이름은 [소리 받기]예요")
    }
}
