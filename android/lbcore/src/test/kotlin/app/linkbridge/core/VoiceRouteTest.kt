package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 이름 떼기, 시킨 일과 대화 가르기, 섞인 말 나누기. */
class VoiceRouteTest {
    private val none = VoiceContext()
    private fun route(vararg x: String, open: Boolean = false) = VoiceRoute.route(x.toList(), none, open)
    private fun steps(h: VoiceRoute.Heard) = (h.result as? VoiceResult.Do)?.steps

    @Test fun `이름은 떼고 시킨 일만 한다`() {
        val want = listOf(VoiceStep(VoiceOp.OPEN, "구글"))
        for (n in listOf("이지스", "이지스,", "이지스야", "이지스 야", "이지쓰", "이 지스", "이지 스", "에이지스", "이지즈", "야 이지스", "Aegis", "이지스!")) route("$n 구글 열어 줘").let { assertEquals(want, steps(it), n); assertTrue(it.called, n); assertNull(it.talk, n) }
        route("구글 열어 줘").let { assertEquals(want, steps(it)); assertFalse(it.called) }
    }

    @Test fun `이름처럼 생긴 다른 말은 떼지 않는다`() {
        for (x in listOf("이지스함 검색해 줘", "이지수 검색해 줘", "이지스를 검색해 줘", "이지스라고 써 줘", "이 지수 검색해 줘")) assertFalse(route(x).called, x)
        assertEquals(listOf(VoiceStep(VoiceOp.SEARCH, "이지스")), steps(route("이지스 검색해 줘")))
        assertNull(steps(route("이지스야 검색해 줘")))
    }

    @Test fun `이름만 부르면 이름만 부른 것이다`() { assertTrue(route("이지스").onlyName); assertTrue(route("이지스야").onlyName); assertFalse(route("이지스 안녕").onlyName) }

    @Test fun `이름을 불러도 되돌리기 어려운 일은 똑같이 엄하다`() {
        assertEquals(listOf(VoiceStep(VoiceOp.SHUTDOWN)), steps(route("이지스, 노트북 꺼 줘")))
        for (x in listOf("이지스 노트북을 종료합니다", "이지스 창을 닫으세요", "이지스 노트북 끄자", "이지스 프로그램 종료")) assertNull(steps(route(x)), x)
        assertNull(steps(route("이지스 노트북 거 줘", "이지스 노트북 꺼 줘")), "첫 후보가 아니다")
        assertNull(steps(route("이지스", "이지스 노트북 꺼 줘")), "이름만 남은 첫 후보도 자리를 지킨다")
        // 이야기와 섞인 말에서는 하지 않고 까닭을 말한다.
        for (x in listOf("이지스, 피곤한데 노트북 꺼 줘", "이지스 노트북 꺼 줘 너무 피곤하네", "이지스 심심한데 창 닫아 줘")) assertTrue("되돌리기 어려운" in (assertIs<VoiceResult.Unknown>(route(x).result, x).say ?: ""), x)
    }

    @Test fun `시킨 일이 아니면 부른 때만 대화다`() {
        assertEquals("오늘 너무 힘들었어", route("이지스, 오늘 너무 힘들었어").talk)
        assertNull(route("오늘 너무 힘들었어").talk)
        assertEquals("오늘 너무 힘들었어", route("오늘 너무 힘들었어", open = true).talk)
        route("오늘 너무 힘들었어", open = true).let { assertIs<VoiceResult.Ignore>(it.result); assertFalse(it.called) }
    }

    @Test fun `섞인 말은 일은 하고 이야기는 따로 넘긴다`() {
        val song = listOf(VoiceStep(VoiceOp.SEARCH_ON, "유튜브\n조용한 노래"), VoiceStep(VoiceOp.CLICK_N, n = 1))
        route("이지스, 피곤한데 조용한 노래 틀어 줘").let { assertEquals(song, steps(it)); assertEquals("피곤한데", it.talk) }
        for ((x, op, talk) in listOf(
            Triple("이지스 오늘 너무 힘들었어 유튜브 열어 줘", VoiceOp.OPEN, "오늘 너무 힘들었어"), Triple("이지스 배고픈데 치킨집 검색해 줘", VoiceOp.SEARCH, "배고픈데"),
            Triple("이지스 심심하니까 유튜브 열어 줘", VoiceOp.OPEN, "심심하니까"), Triple("이지스 유튜브 열어 줘 너무 심심하네", VoiceOp.OPEN, "너무 심심하네"), Triple("이지스 시끄러워서 소리 좀 줄여 줘", VoiceOp.VOL, "시끄러워서"),
        )) route(x).let { assertEquals(op, steps(it)?.first()?.op, x); assertEquals(talk, it.talk, x) }
        // 이름을 부르지 않으면 이야기로는 넘기지 않는다.
        assertNull(route("피곤한데 조용한 노래 틀어 줘").talk)
    }

    @Test fun `나누면 안 되는 말은 나누지 않는다`() {
        for (x in listOf("구글 열어서 유튜브 검색", "크롬 앞으로 가져와서 새 탭 열어", "지금 가는데 조금 늦어요라고 써 줘", "유튜브에서 아이유 틀어 줘", "저장하고 창 닫아", "근데 유튜브 열어 줘")) route("이지스 $x").let { assertEquals((VoiceIntent.parse(x) as? VoiceResult.Do)?.steps, steps(it), x); assertNull(it.talk.takeIf { _ -> it.result is VoiceResult.Do }, x) }
        for (x in listOf("노트북 꺼 줘 아니 하지 마", "유튜브 열어 줘라고 하면 어떻게 돼", "유튜브 열어 줘 하지 마")) assertNull(steps(route("이지스 $x")), x)
    }

    @Test fun `이름을 안 불러도 앞의 까닭은 떼고 시킨 일만 한다`() {
        for ((x, want) in listOf(
            "나 심심한데 유튜브 좀 틀어 줘" to VoiceStep(VoiceOp.OPEN, "유튜브"), "게임하게 스팀 켜 줘" to VoiceStep(VoiceOp.OPEN, "스팀"),
            "숙제해야 되니까 한글 좀 열어 줘" to VoiceStep(VoiceOp.OPEN, "한글"), "이 노래 싫어 다음 거 틀어 줘" to VoiceStep(VoiceOp.MEDIA, "next"),
            "안 뜨네 새로고침 좀 해 봐" to VoiceStep(VoiceOp.RELOAD),
        )) route(x).let { assertEquals(listOf(want), steps(it), x); assertNull(it.talk, x) }
        // 되돌리기 어려운 일은 섞인 말로는 하지 않고 까닭을 말한다.
        for (x in listOf("나 잔다 노트북 꺼 줘", "이제 잘 거니까 컴퓨터 좀 꺼 줘")) assertTrue((route(x).result as VoiceResult.Unknown).say!!.contains("되돌리기 어려운"), x)
        // 한 글자 "다"에서 자르지 않는다. 앞에 시킨 일이 있으면 그것만 빼먹고 뒤만 하지 않는다.
        for (x in listOf("바탕화면 좀 보자 창 다 내려 줘", "탭이 너무 많다 다 닫아 줘")) assertTrue(steps(route(x)).orEmpty().none { it.op == VoiceOp.SCROLL || it.op == VoiceOp.TAB_CLOSE }, x)
        for (x in listOf("유튜브 열어 줘라고 하면 어떻게 돼", "엄마가 유튜브 열어 달래", "검색해 봤는데 안 나와")) assertNull(steps(route(x)), x)
    }
}
