package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 따라 하기 연습의 말은 모두 알아듣고 안전해야 한다. */
class VoicePracticeTest {
    @Test fun `연습하는 말은 모두 알아듣고 위험하지 않다`() {
        VoicePractice.STEPS.forEachIndexed { i, s ->
            val r = VoiceIntent.parse(s.say) as? VoiceResult.Do ?: error("${s.say} 를 못 알아듣는다")
            assertTrue(VoicePractice.matches(i, r.steps), s.say)
            assertFalse(VoiceTaught.weighty(r.steps), s.say)
        }
        assertFalse(VoicePractice.matches(0, (VoiceIntent.parse("아래로 내려") as VoiceResult.Do).steps))
    }
}
