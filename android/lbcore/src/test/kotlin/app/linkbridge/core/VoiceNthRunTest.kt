package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals

class VoiceNthRunTest {
    private fun ops(s: String) = (VoiceRoute.route(listOf(s), VoiceContext()).result as? VoiceResult.Do)?.steps?.map { it.op }

    @Test fun nthRunIsClick() {
        for (s in listOf("첫번째 실행", "1번째 실행", "검색 결과 첫 번째 거 실행해 줘")) assertEquals(listOf(VoiceOp.CLICK_N), ops(s), s)
        for (s in listOf("구글에서 유튜브 검색 1번째 실행", "구글에서 유튜브 검색해서 첫 번째 거 실행해 줘")) assertEquals(listOf(VoiceOp.SEARCH_ON, VoiceOp.CLICK_N), ops(s), s)
    }
}
