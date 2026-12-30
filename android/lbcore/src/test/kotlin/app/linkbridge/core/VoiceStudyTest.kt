package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VoiceStudyTest {
    private val l = VoiceListen()
    private var now = 1_000L
    private var turn = 0
    private val on = l.turnOn(now).also { turn = listenOf(it) }

    private fun listenOf(a: List<VoiceListen.Act>) = a.filterIsInstance<VoiceListen.Act.Listen>().lastOrNull()?.turn ?: turn

    /** 부르는 길 그대로(이름 떼기·대화 나누기) 듣고, 보낸 단계를 돌려준다. */
    private fun say(text: String, st: VoiceMessages.St = VoiceMessages.St.DONE): List<VoiceStep> {
        now += 2_000
        val acts = l.heard(turn, VoiceContext(), now) { VoiceRoute.route(listOf(text), it).result }
        turn = listenOf(acts)
        val run = acts.filterIsInstance<VoiceListen.Act.Run>().singleOrNull() ?: return emptyList()
        l.state(VoiceMessages.State(run.id, run.steps.lastIndex, st, null, emptyList()), now)
        return run.steps
    }

    private val pause = listOf(VoiceStep(VoiceOp.MEDIA, "pause"))
    private val again = listOf(VoiceStep(VoiceOp.MEDIA, "play"), VoiceStep(VoiceOp.SEEK, "back", 5))

    @Test fun `필기할게 뒤에만 다 썼어가 5초 앞에서 다시 튼다`() {
        assertEquals(emptyList(), say("다 썼어"))
        for (s in listOf("필기할게", "이지스 필기 좀 할게", "나 잠깐 필기할게요")) {
            assertEquals(pause, say(s), s)
            now += 300_000
            assertEquals(again, say("다 썼어"), s)
            assertEquals(emptyList(), say("다 썼어"), "두 번 틀지 않는다")
        }
        assertEquals(pause, say("필기할게"))
        assertEquals(again, say("필기 다 했어"))
    }

    @Test fun `못 멈췄으면 다 썼어로 틀지 않는다`() {
        assertEquals(pause, say("필기할게", VoiceMessages.St.FAIL))
        assertEquals(emptyList(), say("다 썼어"))
    }

    @Test fun `네이버에서도는 방금 찾은 말을 다시 찾는다`() {
        assertEquals(emptyList(), say("네이버에서도"))
        say("구글에서 광합성 검색")
        now += 120_000
        for (s in listOf("네이버에서도", "이지스 네이버에서도 검색해 줘", "네이버에서도 찾아봐")) assertEquals(listOf(VoiceStep(VoiceOp.SEARCH_ON, "네이버\n광합성")), say(s), s)
        assertEquals(listOf(VoiceStep(VoiceOp.SEARCH_ON, "유튜브\n광합성")), say("유튜브도"))
        now += VoiceListen.SEARCH_MS
        assertTrue(say("구글에서도").isEmpty())
    }
}
