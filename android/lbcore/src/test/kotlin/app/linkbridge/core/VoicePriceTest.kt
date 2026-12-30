package app.linkbridge.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoicePriceTest {
    private fun price(said: String): String? =
        (VoiceIntent.parse(said) as? VoiceResult.Do)?.steps?.singleOrNull()?.takeIf { it.op == VoiceOp.PRICE }?.s

    @Test
    fun saidThings() {
        for ((said, want) in listOf(
            "갤럭시 버즈3 프로 최저가 찾아 줘" to "갤럭시 버즈3 프로", "에어팟 프로 2 최저가 알려 줘" to "에어팟 프로 2",
            "아이폰 17 최저가" to "아이폰 17", "다이슨 에어랩 최저가 검색해 줘" to "다이슨 에어랩", "신라면 최저가 얼마야" to "신라면",
            "갤럭시 S25 제일 싼 거 찾아 줘" to "갤럭시 S25", "소니 헤드폰 가장 저렴한 가격 알려줘" to "소니 헤드폰", "다나와에서 LG 그램 최저가 찾아줘" to "LG 그램",
            "최저가 로지텍 MX 마스터 찾아 줘" to "로지텍 MX 마스터", "닌텐도 스위치 2의 최저가를 알려 주세요" to "닌텐도 스위치 2",
            "갤럭시 워치 최저가 좀 찾아봐" to "갤럭시 워치", "아이패드 미니 최저가 찾기" to "아이패드 미니", "혹시 쿠쿠 밥솥 최저가 비교해 줘" to "쿠쿠 밥솥",
        )) assertEquals(said, want, price(said))
        // 노트북이 받는 말 그대로인지.
        val step = VoiceStep(VoiceOp.PRICE, "갤럭시 S25")
        assertTrue(VoiceMessages.validStep(step))
        assertEquals("'갤럭시 S25' 최저가 찾기", VoiceIntent.label(step))
        assertEquals("네, 다나와에서 최저가를 찾겠습니다.", VoiceReply.sentence(listOf(step)))
    }

    @Test
    fun otherSaying() {
        for (said in listOf(
            "네이버에서 에어팟 최저가 검색해 줘", "네이버 열어서 강아지 사료 최저가 검색", "이 페이지에서 최저가 찾아 줘", "에어팟 최저가 찾지 마", "최저 임금 검색해 줘", "가격 검색해 줘",
            "유튜브에서 최저가 검색", "제일 싼 거 눌러 줘", "최저가 보장이라던데 진짜일까", "소리 최저로", "밝기 최저",
        )) assertEquals(said, null, price(said))
        assertFalse(price("이거 최저가 찾아 줘") != null)
        assertTrue((VoiceIntent.parse("이거 최저가 찾아 줘") as VoiceResult.Unknown).say!!.contains("이름"))
    }

    @Test fun `물건 이름이 없으면 '최저가'를 검색하지 않고 이름을 묻는다`() {
        for (x in listOf("최저가 찾아 줘", "이지스 최저가 검색해 줘", "이거 최저가 알려 줘")) {
            val r = VoiceRoute.route(listOf(x), VoiceContext()).result
            assert(r is VoiceResult.Unknown && r.say?.startsWith("어떤 물건") == true) { "$x: $r" }
        }
    }
}
