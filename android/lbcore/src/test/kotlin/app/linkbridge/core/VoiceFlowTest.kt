package app.linkbridge.core

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceFlowTest {
    private fun steps(text: String, ctx: VoiceContext = VoiceContext()) = (VoiceIntent.parse(text, ctx) as? VoiceResult.Do)?.steps

    private fun one(op: VoiceOp, s: String? = null) = listOf(VoiceStep(op, s))

    @Test
    fun theNewThingsAreUnderstood() {
        for (x in listOf("여기 크게 보여 줘", "이 부분 확대해 줘", "돋보기 켜 줘", "이지스 여기 크게 해줘")) assertEquals(x, one(VoiceOp.MAGNIFY, "on"), steps(x))
        for (x in listOf("확대 꺼", "돋보기 꺼 줘")) assertEquals(x, one(VoiceOp.MAGNIFY, "off"), steps(x))
        for (x in listOf("계속 내려", "계속 내려 줘", "화면 계속 아래로 내려", "계속 스크롤 내려")) assertEquals(x, one(VoiceOp.SCROLL_AUTO, "down"), steps(x))
        for (x in listOf("계속 올려", "계속 위로 올려 줘")) assertEquals(x, one(VoiceOp.SCROLL_AUTO, "up"), steps(x))
        for (x in listOf("이 문제 저장해", "이 문제 저장해 줘", "지금 문제 찍어 놔")) assertEquals(x, one(VoiceOp.STUDY_SHOT), steps(x))
        for (x in listOf("이 파일 폰으로 보내", "이 사진 내 핸드폰으로 보내 줘")) assertEquals(x, one(VoiceOp.SEND_FILE), steps(x))
    }

    @Test
    fun wordsThatMeanSomethingElseStayAsTheyWere() {
        assertEquals(one(VoiceOp.EDIT, "save"), steps("저장해"))
        for (x in listOf("소리 계속 올려", "계속해", "원래대로", "계속 재생해")) {
            val s = steps(x).orEmpty()
            assertEquals(x, false, s.any { it.op in VoiceMessages.FLOW_OPS })
        }
        for (x in listOf("원래대로", "원래대로 해 줘", "원래 크기로")) assertEquals(x, one(VoiceOp.MAGNIFY, "off"), steps(x, VoiceContext(magnified = true)))
    }

    @Test
    fun backToNormalTurnsTheMagnifierOffOnlyAfterTurningItOn() {
        val listen = VoiceListen()
        fun say(text: String, now: Long) = listen.tapped(text, VoiceContext(), now).filterIsInstance<VoiceListen.Act.Run>().singleOrNull()
        val on = say("여기 크게 보여 줘", 0)!!
        listen.state(VoiceMessages.State(on.id, 0, VoiceMessages.St.DONE), 100)
        assertEquals(one(VoiceOp.MAGNIFY, "off"), say("원래대로", 1_000)!!.steps)
    }

    @Test
    fun stopEndsTheLongScroll() {
        val listen = VoiceListen()
        listen.tapped("계속 내려", VoiceContext(), 0)
        for (x in listOf("그만", "멈춰", "그만 내려", "스크롤 그만")) {
            assertEquals(x, true, VoiceIntent.parse(x, listen.context(VoiceContext(), 100)) is VoiceResult.Cancel)
        }
    }

    @Test
    fun anotherOrderStopsTheLongScrollAndRunsRightAfter() {
        for (end in listOf(VoiceMessages.St.DONE, VoiceMessages.St.FAIL)) {
            val listen = VoiceListen()
            val scroll = listen.tapped("계속 내려", VoiceContext(), 0).filterIsInstance<VoiceListen.Act.Run>().single()
            val acts = listen.tapped("소리 줄여", VoiceContext(), 100)
            assertEquals(1, acts.filterIsInstance<VoiceListen.Act.Cancel>().size)
            assertEquals(0, acts.filterIsInstance<VoiceListen.Act.Run>().size)
            val next = listen.state(VoiceMessages.State(scroll.id, 0, end), 200).filterIsInstance<VoiceListen.Act.Run>().single()
            assertEquals(VoiceOp.VOL, next.steps.single().op)
        }
    }

    @Test
    fun theMemoShowsWhatWasHeardWhileWorking() {
        val s = VoiceNote.Sender()
        fun List<ByteArray>.words() = map { it.toString(Charsets.UTF_8) }
        s.next(true, false, "", 0)
        assertEquals(listOf("{\"text\":\"들은 말: 계속 내려\\nx\\n하는 중…\"}"), s.next(true, false, "", 1, "계속 내려", true, "x").words())
        assertEquals(listOf("{\"text\":\"들은 말: 계속 내려\\n멈췄어요\"}"), s.next(true, false, "", 2, "계속 내려", false, "멈췄어요").words())
    }
}
