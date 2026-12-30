package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertTrue

/** 못 알아들으면 후보 2개. */
class VoiceGuessTest {
    @Test fun `비슷한 말을 두 개까지 고른다`() {
        val l = VoiceGuess.two("유투부 여러", VoiceGuess.UNKNOWN)
        assertTrue("유튜브 열어" in l && l.size <= 2, "$l")
        assertTrue("새 탭 열어" in VoiceGuess.two("새 탑 여러", VoiceGuess.UNKNOWN))
    }

    @Test fun `딴 이야기와 하지 말라는 말에는 후보가 없다`() {
        for (s in listOf("어제 비가 정말 많이 왔어", "오늘 급식 뭐야", "영상 멈추지 마", "")) assertTrue(VoiceGuess.two(s, VoiceGuess.IGNORED).isEmpty(), s)
    }

    @Test fun `끄기와 닫기는 후보로 권하지 않는다`() {
        for (s in listOf("노트북 꺼라라", "창 다다", "탭 다다")) {
            val l = VoiceGuess.two(s, 0.3)
            assertTrue(l.none { x -> VoiceTaught.weighty((VoiceIntent.parse(x) as VoiceResult.Do).steps) }, "$s -> $l")
        }
    }
}
