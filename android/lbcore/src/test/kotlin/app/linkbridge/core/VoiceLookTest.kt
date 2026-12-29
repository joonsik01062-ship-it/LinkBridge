package app.linkbridge.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceLookTest {
    private fun want(s: String) = VoiceLook.want(s)

    @Test fun shapeWordsAreUnderstood() {
        for ((said, names) in listOf("하트 모양" to "Heart icon", "오른쪽 위 톱니" to "Settings gear", "왼쪽 화살표" to "Back arrow", "휴지통" to "Trash can",
            "빨간 하트" to "Heart", "줄 세 개짜리" to "Hamburger menu icon", "녹음 마이크" to "Microphone", "종이비행기 모양" to "Paper airplane", "돋보기 아이콘" to "Magnifying glass"))
            assertTrue("$said / $names", VoiceLook.matches(want(said)!!.kind, names))
        assertEquals("tr", want("오른쪽 위 톱니")!!.where)
        assertEquals("", want("왼쪽 화살표")!!.where)
    }

    @Test fun pressSentencesTheRulesDoNotKnow() {
        for (s in listOf("줄 세 개 눌러 줘", "편지 봉투 눌러 줘", "이지스, 폴더 눌러", "작은 종 눌러", "좋아요 손 눌러 줘", "사람 눌러 줘")) assertTrue(s, VoiceLook.said(s) != null)
        for (s in listOf("눈이 와", "별이 예쁘다", "종 쳤어", "로그인 눌러", "눌러 줘")) assertNull(s, VoiceLook.said(s))
    }

    @Test fun otherNamesAreNotShapes() {
        for (s in listOf("로그인", "구독", "종료", "다음에 하기", "회원 가입", "해 줘", "눈물", "집중 모드")) assertNull(s, want(s))
    }

    @Test fun wordsInNamesMatchWholly() {
        assertTrue(!VoiceLook.matches(want("눈")!!.kind, "Eyeglasses"))
        assertTrue(!VoiceLook.matches(want("톱니")!!.kind, "List icon"))
        assertTrue(!VoiceLook.matches(want("펜")!!.kind, "Open"))
    }

    private fun pic(n: Int, heavy: Set<Int> = emptySet()) = VoiceLook.Pic("v1", (1..n).map { (it * 100 / (n + 1)) to 10 }, heavy, 5, 64, ByteArray(0))

    @Test fun pressesOnlyWhenOneAndConfirmed() {
        val names = VoiceLook.names("1: Heart icon\n2: Trash can|3. Heart\nx: nothing\n9: Star", 3)
        assertEquals(mapOf(1 to "Heart icon", 2 to "Trash can", 3 to "Heart"), names)
        val heart = want("하트")!!
        val two = VoiceLook.pick(heart, pic(3), names)
        assertEquals(listOf(1, 3), (two as VoiceLook.Pick.Ask).some)
        assertEquals(1, (VoiceLook.pick(want("왼쪽 하트")!!, pic(3), names) as VoiceLook.Pick.Check).no)
        assertEquals(emptyList<Int>(), (VoiceLook.pick(want("별")!!, pic(3), names) as VoiceLook.Pick.Ask).some)
        assertEquals(true, VoiceLook.sure(heart, pic(3), 1, "Heart icon"))
        assertNull(VoiceLook.sure(heart, pic(3), 1, "Thumbs up"))
        assertEquals(false, VoiceLook.sure(heart, pic(3, setOf(1)), 1, "Heart"))
        assertEquals(false, VoiceLook.sure(want("휴지통")!!, pic(3), 2, "Trash can"))
    }

    @Test fun looksCloserOnlyAtMixedUpOnes() {
        val full = want("전체 화면")!!
        assertEquals(listOf(2, 3), VoiceLook.more(full, pic(4), mapOf(1 to "Heart icon", 2 to "Refresh icon", 3 to "Blue thing", 4 to "Star")))
        assertEquals(listOf(3), VoiceLook.more(want("별")!!, pic(3), mapOf(1 to "Heart icon", 2 to "Refresh icon", 3 to "Blue thing")))
        assertEquals(emptyList<Int>(), VoiceLook.more(full, pic(6), (1..6).associateWith { "Blue thing" })) // 모르는 것투성이면 묻는다
    }

    @Test fun picturesAreReadStrictly() {
        val ok = """{"id":"v1","at":[[10,20]],"w":[],"cols":5,"cell":64,"jpg":"AQID"}"""
        assertEquals(1, VoiceLook.parsePic(ok.toByteArray())!!.n)
        for (bad in listOf(ok.replace("\"cell\":64", "\"cell\":4000"), ok.replace("[[10,20]]", "[]"), ok.replace("AQID", "!!"), ok.replace("[[10,20]]", "[[10]]"), "{}"))
            assertNull(bad, VoiceLook.parsePic(bad.toByteArray()))
    }
}
