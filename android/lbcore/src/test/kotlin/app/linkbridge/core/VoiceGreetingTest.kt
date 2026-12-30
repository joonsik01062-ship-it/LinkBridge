package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class VoiceGreetingTest {
    private fun talk(s: String) = VoiceRoute.route(listOf(s), VoiceContext()).talk

    @Test fun greetingNeedsNoName() {
        for (s in listOf("안녕", "안녕하세요", "안녕!", "반가워", "좋은 아침이야", "안녕 이지스")) assertEquals(s, talk(s), s)
    }

    @Test fun misheardName() {
        for (s in listOf("이 집사 안녕", "이집사 안녕", "이 제스 안녕", "이 지 스 안녕")) assertEquals("안녕", VoiceName.strip(s)?.rest, s)
        for (s in listOf("이 집 사진 보여줘", "이집 사", "이 집사진 열어")) assertNull(VoiceName.strip(s), s)
    }

    @Test fun otherChatStillNeedsName() {
        for (s in listOf("나 피곤해", "어제 걔가 안녕 하고 갔어", "메모장에 안녕이라고 써 줘")) assertNull(talk(s), s)
    }

    @Test fun severalGreetingsInARow() {
        for (s in listOf("안녕 반가워", "안녕하세요 반가워요", "안녕, 반가워!", "하이 좋은 아침", "안녕 이지스 반가워")) assertEquals(true, talk(s) != null, s)
        for (s in listOf("안녕 반가워 어제 뭐 했어", "안녕하세요 오늘 발표를 맡은 사람입니다", "반가워 근데 밥 먹었니", "하이패스 결제")) assertNull(talk(s), s)
    }
}
