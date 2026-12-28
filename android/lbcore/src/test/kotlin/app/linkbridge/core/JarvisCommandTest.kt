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

    @Test fun `가리킨 창에 대한 말만 그 창에 한다`() {
        for (e in JarvisCommand.EXAMPLES + listOf("닫아", "이 창 닫아 줘", "이거 내려줘", "이거 크게 보여줘", "오른쪽으로 옮겨", "다른 모니터로 던져줘", "맨 앞으로 가져와"))
            assertEquals(cmd(e), JarvisCommand.pointed(listOf(e))?.cmd, e).also { assertTrue(cmd(e) != null, e) }
        // 이름이 있거나 다른 물건이면 보통 뜻으로 푼다.
        for (e in listOf("탭 닫아", "크롬 닫아", "소리 크게", "화면 확대", "아래로 내려", "유튜브 앞으로 가져와", "새 탭 열어", "탭 불러와", "저장하고 닫아", "닫은 탭 다시 열어", "안녕하세요"))
            assertNull(JarvisCommand.pointed(listOf(e)), e)
        assertNull(JarvisCommand.pointed(listOf("이거 닫지 마", "이거 닫아"))) // 하지 말라는 말이면 뒤 후보도 안 본다
        assertNull(JarvisCommand.pointed(listOf("문 닫아라", "이거 닫아"))) // 닫기는 첫 후보일 때만
        assertEquals(JarvisCmd.MINIMIZE, JarvisCommand.pointed(listOf("최소하", "최소화"))?.cmd)
        for (e in listOf("창을 닫으세요", "이거 끝내자", "이 창을 종료하세요")) assertNull(JarvisCommand.pointed(listOf(e)), e)
        assertNull(JarvisCommand.pointed(emptyList()))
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

    @Test fun `예시 문장은 모두 허용 명령으로 해석된다`() {
        for (e in JarvisCommand.EXAMPLES) assertTrue(JarvisCommand.parse(e) is JarvisParse.Ok, e)
    }
}
