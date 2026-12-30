package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals

class VoiceRouteNamedTest {
    @Test fun `이름을 불러도 '이어서 보기'의 '이어서'를 떼지 않는다`() {
        for (s in listOf("이지스 이어서 보기 눌러", "이지스 이어서 보기 눌러 줘", "이어서 보기 눌러")) {
            val r = VoiceRoute.route(listOf(s), VoiceContext()).result as VoiceResult.Do
            assertEquals(listOf(VoiceStep(VoiceOp.CLICK, "이어서 보기")), r.steps, s)
        }
    }
}
