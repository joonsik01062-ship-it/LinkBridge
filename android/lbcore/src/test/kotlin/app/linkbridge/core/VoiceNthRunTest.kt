package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals

class VoiceNthRunTest {
    private fun ops(s: String) = (VoiceRoute.route(listOf(s), VoiceContext()).result as? VoiceResult.Do)?.steps?.map { it.op }

    @Test fun nthRunIsClick() {
        for (s in listOf("첫번째 실행", "1번째 실행", "검색 결과 첫 번째 거 실행해 줘")) assertEquals(listOf(VoiceOp.CLICK_N), ops(s), s)
        for (s in listOf("구글에서 유튜브 검색 1번째 실행", "구글에서 유튜브 검색해서 첫 번째 거 실행해 줘")) assertEquals(listOf(VoiceOp.SEARCH_ON, VoiceOp.CLICK_N), ops(s), s)
    }

    @Test fun nthWithoutRunIsClickToo() {
        fun steps(x: String) = (VoiceRoute.route(listOf(x), VoiceContext()).result as? VoiceResult.Do)?.steps
        for ((x, n) in listOf("구글에서 유튜브 검색 1번째" to 1, "유튜브에서 아이유 검색 두 번째" to 2, "유튜브에서 아이유 검색해서 세 번째" to 3)) {
            assertEquals(listOf(VoiceOp.SEARCH_ON, VoiceOp.CLICK_N), ops(x), x)
            assertEquals(n, steps(x)?.last()?.n, x)
        }
        // 찾을 말 속의 "두 번째"는 누르라는 말이 아니다.
        for (x in listOf("유튜브에서 두 번째 달 검색해 줘", "네이버에서 첫 번째 대통령 검색", "유튜브에서 세 번째 이야기 검색")) assertEquals(listOf(VoiceOp.SEARCH_ON), ops(x), x)
    }
}
