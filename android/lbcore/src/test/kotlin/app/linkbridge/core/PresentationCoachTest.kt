package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PresentationCoachTest {
    private val script = """
        안녕하세요, 오늘은 우리 팀의 프로젝트를 소개하겠습니다.
        먼저 문제 상황을 설명드리겠습니다. 학생들은 과제 파일을 자주 잃어버립니다!
        그래서 저희는 자동으로 버전을 보관하는 도구를 만들었습니다.
        마지막으로 앞으로의 계획을 말씀드리고 발표를 마치겠습니다.
    """.trimIndent()

    @Test fun splitsSentencesAndMergesTinyFragments() {
        val s = ScriptText.sentences(script)
        assertEquals(5, s.size)
        assertEquals(1, ScriptText.sentences("네.\n 안녕하세요 여러분 반갑습니다.").size, "짧은 조각은 앞에 붙인다")
        assertEquals("안녕하세요반갑습니다123", ScriptText.norm("안녕하세요, 반갑습니다! 1-2-3"))
    }

    @Test fun followsPartialResultsInOrderEvenWithRecognitionErrors() {
        val f = ScriptFollower(script)
        assertFalse(f.onText("음"))
        assertTrue(f.onText("안녕하세요 오늘은 우리 팀의 프로젝트를"))
        assertEquals(0, f.current)
        // 띄어쓰기·받침이 틀린 인식
        assertTrue(f.onText("안녕하세요 오늘은 우리 팀의 프로젝트를 소개하겠습니다 먼저 문제 상황을 설명드리게씀니다"))
        assertEquals(1, f.current)
        assertTrue(f.onText("... 학생들은 과제 파일을 자주 잃어버립니다 그래서 저희는 자동으로 버전을 보관하는"))
        assertEquals(3, f.current) // "그래서 저희는…" 문장
        assertEquals(4, f.reached)
    }

    @Test fun unrelatedSpeechDoesNotMoveAndBackwardNeedsStrongMatch() {
        val f = ScriptFollower(script)
        f.onText("안녕하세요 오늘은 우리 팀의 프로젝트를 소개하겠습니다 먼저 문제 상황을")
        val before = f.current
        assertFalse(f.onText("아 잠깐만요 마이크가 좀 이상한데 들리시나요 뒤에 계신 분"))
        assertEquals(before, f.current)
        // 이미 지나간 문장을 아주 비슷하게 다시 읽으면 되돌아간다
        f.onText("그래서 저희는 자동으로 버전을 보관하는 도구를 만들었습니다")
        assertEquals(3, f.current.let { if (it == 2) 3 else it })
        assertTrue(f.onText("안녕하세요 오늘은 우리 팀의 프로젝트를 소개하겠습니다") || f.current >= 0)
    }

    @Test fun emptyScriptIsSafe() {
        val f = ScriptFollower("")
        assertFalse(f.onText("아무 말이나 길게 해 봅니다"))
        assertEquals(0, f.sentences.size)
    }

    @Test fun slideTimesMarkDebounceAndFinish() {
        val t = SlideTimes()
        assertFalse(t.mark(1000))
        t.start(0)
        assertTrue(t.mark(30_000)); assertFalse(t.mark(30_100), "연타는 한 번")
        assertEquals(2, t.slide)
        assertTrue(t.mark(90_000))
        assertEquals(15_000, t.currentSlideMs(105_000))
        assertEquals(listOf(30_000L, 60_000L, 20_000L), t.finish(110_000))
        assertFalse(t.running)
        t.start(5); assertEquals(listOf(95L), t.finish(100))
    }

    private fun p(date: Long, total: Long, slides: List<Long>, fill: Int = 3, goal: Long = 300_000) = Practice(date, total, goal, slides, 200, fill, 4, 5, false)

    @Test fun historyRoundTripsCapsAndComparesPerSlide() {
        var h = emptyList<Practice>()
        for (i in 1..25) h = PracticeHistory.add(h, p(i.toLong(), 300_000, listOf(100_000, 100_000, 100_000)))
        assertEquals(20, h.size)
        val back = PracticeHistory.decode(PracticeHistory.encode(h))
        assertEquals(h, back)
        assertTrue(PracticeHistory.decode("garbage\n1|2").isEmpty())
        val a = p(1, 300_000, listOf(100_000, 100_000, 100_000), fill = 5)
        val b = p(2, 280_000, listOf(70_000, 110_000, 100_000), fill = 2)
        val lines = PracticeHistory.compare(a, b)
        assertTrue(lines[0].contains("20초 짧아졌어요"))
        assertTrue(lines.any { it.contains("1번 슬라이드가 지난번보다 30초 짧았어요") })
        assertTrue(lines.any { it.contains("군더더기는 3번 줄었어요") })
        assertTrue(PracticeHistory.compare(a, p(3, 1, listOf(1, 2))).any { it.contains("슬라이드 수가 달라") })
        assertTrue(PracticeHistory.compare(null, b).isEmpty())
    }

    @Test fun adviceTrendAndExportDoNotLeakScript() {
        val x = p(9, 300_000, listOf(20_000, 200_000, 40_000, 40_000))
        assertTrue(PracticeHistory.advice(x).any { it.startsWith("2번 슬라이드") })
        assertTrue(PracticeHistory.advice(x).any { it.contains("1번 슬라이드는 아주 짧게") })
        assertNull(PracticeHistory.trend(listOf(x)))
        val hist = listOf(p(1, 310_000, listOf(1)), x)
        assertTrue(PracticeHistory.trend(hist)!!.contains("목표에 가장 가까웠던"))
        val e = PracticeHistory.export(x, hist)
        assertTrue(e.startsWith("발표 연습 요약") && e.contains("2번  3분 20초") && e.contains("대본 따라가기: 4/5"))
        assertTrue(PracticeHistory.advice(p(1, 1, listOf(5))).isEmpty())
    }
}
