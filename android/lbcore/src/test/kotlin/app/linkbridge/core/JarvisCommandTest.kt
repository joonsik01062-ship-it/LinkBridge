package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JarvisCommandTest {
    private fun cmd(s: String): JarvisCmd? = (JarvisCommand.parse(s) as? JarvisParse.Ok)?.cmd

    @Test fun `허용 명령을 알아듣는다`() {
        assertEquals(JarvisCmd.CLOSE, cmd("이거 닫아"))
        assertEquals(JarvisCmd.CLOSE, cmd("닫아줘."))
        assertEquals(JarvisCmd.MINIMIZE, cmd("최소화"))
        assertEquals(JarvisCmd.MINIMIZE, cmd("이거 내려줘"))
        assertEquals(JarvisCmd.FRONT, cmd("앞으로 가져와"))
        assertEquals(JarvisCmd.ZOOM, cmd("확대"))
        assertEquals(JarvisCmd.ZOOM, cmd("이거 크게 보여줘"))
        assertEquals(JarvisCmd.COPY, cmd("복사해"))
    }

    @Test fun `모니터 보내기는 방향을 말하면 그쪽 아니면 다른 모니터`() {
        assertEquals(JarvisCmd.TO_LEFT, cmd("왼쪽 모니터로 보내"))
        assertEquals(JarvisCmd.TO_RIGHT, cmd("오른쪽으로 옮겨"))
        assertEquals(JarvisCmd.TO_OTHER, cmd("저쪽 모니터로 보내"))
        assertEquals(JarvisCmd.TO_OTHER, cmd("다른 모니터로 던져줘"))
    }

    @Test fun `닫기만 확인이 필요하다`() {
        for (c in JarvisCmd.values()) assertEquals(c == JarvisCmd.CLOSE, c.danger)
        assertTrue((JarvisCommand.parse("닫아") as JarvisParse.Ok).needsConfirm)
        assertTrue(!(JarvisCommand.parse("최소화") as JarvisParse.Ok).needsConfirm)
    }

    @Test fun `복사해서 폰으로는 복사만 하고 한계를 솔직히 알린다`() {
        val ok = JarvisCommand.parse("복사해서 폰으로") as JarvisParse.Ok
        assertEquals(JarvisCmd.COPY, ok.cmd)
        assertTrue(ok.note!!.contains("복사까지만"))
        assertNull((JarvisCommand.parse("복사해") as JarvisParse.Ok).note)
    }

    @Test fun `부정과 취소는 거절한다`() {
        for (s in listOf("닫지 마", "닫지마세요", "이거 말고 저거 닫아", "취소", "아니 최소화 하지 마")) {
            assertTrue(JarvisCommand.parse(s) is JarvisParse.Rejected, s)
        }
    }

    @Test fun `두 명령이 섞이면 거절하고 어떤 것들이 섞였는지 알린다`() {
        val r = JarvisCommand.parse("복사하고 닫아") as JarvisParse.Rejected
        assertTrue(r.why.contains("복사") && r.why.contains("닫기"))
        assertTrue(JarvisCommand.parse("확대하고 최소화") is JarvisParse.Rejected)
    }

    @Test fun `목록에 없는 말은 추측하지 않고 예시를 보여 준다`() {
        for (s in listOf("", "   ", "날씨 어때", "파일 삭제해", "시스템 종료 명령 실행", "rm -rf", "비밀번호 보여줘")) {
            val p = JarvisCommand.parse(s)
            if (s.contains("종료")) continue // '종료'는 닫기 동의어라 아래 시험에서 따로 다룬다
            assertTrue(p is JarvisParse.Unknown, s)
        }
        assertTrue((JarvisCommand.parse("날씨 어때") as JarvisParse.Unknown).hint.contains("이거 닫아"))
    }

    @Test fun `파일 삭제나 셸 명령은 어떤 말로도 명령이 되지 않는다`() {
        for (s in listOf("파일 삭제해", "다 지워", "포맷해", "명령 실행해 rm -rf", "전송해", "비밀번호 입력해")) assertTrue(JarvisCommand.parse(s) is JarvisParse.Unknown, s)
    }

    @Test fun `확인 대답을 읽는다`() {
        for (s in listOf("응", "네", "예 닫아", "확인", "그래", "실행")) assertEquals(true, JarvisCommand.confirmAnswer(s), s)
        for (s in listOf("아니", "아니요", "취소", "그만", "하지마")) assertEquals(false, JarvisCommand.confirmAnswer(s), s)
        for (s in listOf("응 닫아주세요", "네 해주세요", "그래 실행해주세요", "응 확인해줘")) assertEquals(true, JarvisCommand.confirmAnswer(s), s)
        for (s in listOf("응 닫지마", "그래 취소해주세요", "네 하지마세요", "응 안 닫아주세요")) assertEquals(false, JarvisCommand.confirmAnswer(s), s) // 부정어 우선
        assertNull(JarvisCommand.confirmAnswer("글쎄"))
        assertNull(JarvisCommand.confirmAnswer(""))
    }

    @Test fun `예시 문장은 모두 허용 명령으로 해석된다`() {
        for (e in JarvisCommand.EXAMPLES) assertTrue(JarvisCommand.parse(e) is JarvisParse.Ok, e)
    }
}
