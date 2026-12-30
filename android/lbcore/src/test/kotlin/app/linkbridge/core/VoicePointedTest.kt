package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals

class VoicePointedTest {
    private fun steps(r: VoiceResult) = (r as? VoiceResult.Do)?.steps
    private fun routed(t: String) = VoiceRoute.route(listOf(t), VoiceContext()).result
    private fun click(name: String) = listOf(VoiceStep(VoiceOp.CLICK, name))

    @Test fun positionAndMouseWordsAreDropped() {
        for (t in listOf(
            "화면 왼쪽에 설정 눌러줘", "화면 왼쪽에 있는 설정 눌러 줘", "화면 왼쪽 위에 설정 눌러", "왼쪽에 있는 설정 클릭해",
            "오른쪽 아래에 설정 눌러줘", "모니터 위에 있는 설정 눌러", "화면에 있는 설정 눌러줘",
            "마우스 움직여서 설정 클릭해", "마우스 옮겨서 설정 눌러", "마우스를 설정으로 이동해서 클릭해", "마우스를 설정에 가져가서 눌러 줘",
            "설정으로 마우스 옮겨서 클릭해", "마우스 움직여서 화면 왼쪽에 설정 클릭해", "마우스로 설정 눌러",
        )) {
            assertEquals(click("설정"), steps(VoiceIntent.parse(t)), t)
            assertEquals(click("설정"), steps(routed(t)), t)
            assertEquals(click("설정"), steps(routed("이지스 $t")), "이지스 $t")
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

    @Test fun readingTheScreenSaysItCannot() {
        for (t in listOf(
            "화면 읽어 줘", "화면에 있는 글자 읽어 줘", "화면 글자 읽어줘", "지금 화면에 뭐라고 써 있어?",
            "노트북에 있는 글자 읽어 줘", "노트북 화면 읽어 줄래", "화면에 뭐라고 돼 있어",
        )) for (x in listOf(t, "이지스 $t")) {
            val h = VoiceRoute.route(listOf(x), VoiceContext())
            assertEquals(VoiceIntent.NO_READ, (h.result as? VoiceResult.Unknown)?.say, x)
            assertEquals(null, h.talk, x)
        }
    }
}
