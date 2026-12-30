package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals

class VoicePointedTest {
    private fun steps(r: VoiceResult) = (r as? VoiceResult.Do)?.steps
    private fun routed(t: String) = VoiceRoute.route(listOf(t), VoiceContext()).result
    private fun click(name: String) = listOf(VoiceStep(VoiceOp.CLICK, name))

    @Test fun positionAndMouseWordsAreDroppedAndTheSideIsKept() {
        for ((t, at) in listOf(
            "화면 왼쪽에 설정 눌러줘" to "left", "화면 왼쪽에 있는 설정 눌러 줘" to "left", "화면 왼쪽 위에 설정 눌러" to "top-left",
            "왼쪽에 있는 설정 클릭해" to "left", "오른쪽 아래에 설정 눌러줘" to "bottom-right", "모니터 위에 있는 설정 눌러" to "top",
            "화면에 있는 설정 눌러줘" to null, "마우스 움직여서 설정 클릭해" to null, "마우스 옮겨서 설정 눌러" to null,
            "마우스를 설정으로 이동해서 클릭해" to null, "마우스를 설정에 가져가서 눌러 줘" to null, "설정으로 마우스 옮겨서 클릭해" to null,
            "마우스 움직여서 화면 왼쪽에 설정 클릭해" to "left", "마우스로 설정 눌러" to null,
        )) {
            val want = listOf(VoiceStep(VoiceOp.CLICK, "설정", at = at))
            assertEquals(want, steps(VoiceIntent.parse(t)), t)
            assertEquals(want, steps(routed(t)), t)
            assertEquals(want, steps(routed("이지스 $t")), "이지스 $t")
        }
        assertEquals(click("설정"), steps(routed("이지스 설정 눌러줘")))
    }

    @Test fun namesAndOtherOrdersStay() {
        assertEquals(click("왼쪽 설정"), steps(VoiceIntent.parse("왼쪽 설정 눌러")))
        assertEquals(click("왼쪽 정렬"), steps(VoiceIntent.parse("왼쪽 정렬 눌러")))
        assertEquals(listOf(VoiceStep(VoiceOp.MOUSE, "left")), steps(VoiceIntent.parse("왼쪽 클릭")))
        assertEquals(VoiceOp.CLICK_NEAR, steps(VoiceIntent.parse("로그인 왼쪽에 있는 거 눌러"))?.single()?.op)
        assertEquals(VoiceOp.WIN_LEFT, steps(VoiceIntent.parse("창 왼쪽에 붙여"))?.single()?.op)
        assertEquals(VoiceOp.OPEN, steps(VoiceIntent.parse("마우스 설정 열어"))?.single()?.op)
    }

    @Test fun readingTheScreenIsSentToTheLaptop() {
        for (t in listOf(
            "화면 읽어 줘", "화면에 있는 글자 읽어 줘", "화면 글자 읽어줘", "지금 화면에 뭐라고 써 있어?",
            "노트북에 있는 글자 읽어 줘", "노트북 화면 읽어 줄래", "화면에 뭐라고 돼 있어",
        )) for (x in listOf(t, "이지스 $t")) {
            val h = VoiceRoute.route(listOf(x), VoiceContext())
            assertEquals(listOf(VoiceStep(VoiceOp.READ_SCREEN)), steps(h.result), x)
            assertEquals(null, h.talk, x)
        }
    }

    @Test fun theSideAndReadingSurviveTheWire() {
        val steps = listOf(VoiceStep(VoiceOp.CLICK, "설정", at = "top-left"), VoiceStep(VoiceOp.READ_SCREEN))
        assertEquals(steps, VoiceMessages.parseRun(VoiceMessages.run("a1", steps)!!)?.steps)
        assertEquals(null, VoiceMessages.run("a1", listOf(VoiceStep(VoiceOp.OPEN, "메모장", at = "left"))))
        assertEquals(null, VoiceMessages.run("a1", listOf(VoiceStep(VoiceOp.CLICK, "설정", at = "middle"))))
    }

    @Test fun buttonNamesStayAsSaid() {
        val names = listOf(
            "모두 선택", "모두선택", "전체 선택", "전부 선택", "다 선택", "모두 삭제", "전체 삭제", "모두 지우기", "전체 지우기", "지우기", "삭제",
            "모두 복사", "전체 복사", "모두 저장", "모두 닫기", "모두 동의", "전체 동의", "모두 해제", "전체 보기",
            "고치기", "수정", "편집", "바꾸기", "보내기", "전송", "저장", "취소", "확인", "다시 실행", "더 보기", "새 창",
        )
        for (n in names) for (t in listOf("$n 눌러", "$n 눌러줘", "$n 버튼 눌러", "$n 클릭해", "이지스 $n 버튼 눌러 줘"))
            // 띄어쓰기는 견주지 않는다: 노트북은 이름을 띄어쓰기 없이 견준다(voice_words.rs norm).
            assertEquals(listOf(VoiceOp.CLICK to n.replace(" ", "")), steps(routed(t))?.map { it.op to it.s?.replace(" ", "") }, t)
    }

    @Test fun sayingSelectAllAloneStillSelectsAll() {
        for (t in listOf("모두 선택", "전체 선택", "모두 선택해 줘"))
            assertEquals(listOf(VoiceStep(VoiceOp.EDIT, "all")), steps(VoiceIntent.parse(t)), t)
        assertEquals(VoiceOp.FULLSCREEN, steps(VoiceIntent.parse("전체 화면 눌러"))?.single()?.op)
    }
}
