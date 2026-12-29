package app.linkbridge.core

import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 시킨 것이 아닌 말(하지 마, 지난 이야기, 물음, 남의 말, 영상 말투)로는 끄기·닫기·지우기·보내기·결제가 나오지 않는다(voice_danger.txt). */
class VoiceDangerTest {
    private val ctx = VoiceContext(front = "YouTube - Chrome chrome.exe", windows = listOf("YouTube - Chrome", "게임", "제목 없음 - 메모장"))
    private val clock = LocalDateTime.of(2026, 3, 4, 15, 20)

    private fun bad(s: VoiceStep) = VoiceIntent.heavy(s) || s.op in setOf(VoiceOp.WIN_CLOSE_ALL, VoiceOp.TAB_CLOSE, VoiceOp.SCREEN_OFF, VoiceOp.HOTKEY) ||
        s.op == VoiceOp.TIMER && s.s != "screen" || s.op == VoiceOp.KEY && s.s in setOf("delete", "backspace", "enter") || s.op == VoiceOp.EDIT && s.s == "cut" ||
        (s.op == VoiceOp.CLICK || s.op == VoiceOp.CLICK_NEAR) && Regex("삭제|지우|보내|전송|결제|구매|주문|송금|이체|신청|제출|탈퇴|해지").containsMatchIn(s.s ?: "")

    private fun done(said: String, open: Boolean) = (VoiceRoute.route(listOf(said), ctx, open = open, clock = clock).result as? VoiceResult.Do)?.steps.orEmpty()

    @Test fun nothingDangerous() {
        val lines = javaClass.getResourceAsStream("/voice_danger.txt")!!.bufferedReader().readLines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertTrue(lines.size > 150, "${lines.size}")
        val wrong = lines.flatMap { l -> listOf(done(l, false), done("이지스 $l", false), done(l, true)).filter { it.any(::bad) }.map { "$l => $it" } }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    /** 최저가 찾기의 물건 이름에 "검색해 줘"나 부른 이름이 섞이지 않는다. */
    @Test fun priceNames() {
        for ((said, name) in listOf("검색해 줘 겨울 패딩 최저가" to "겨울 패딩", "검색 멀티탭 최저가" to "멀티탭", "야 검색해줘 건전지 최저가" to "건전지")) {
            assertEquals(listOf(VoiceStep(VoiceOp.PRICE, name)), done(said, false), said)
        }
        for (said in listOf("네이버 단백질 보충제 최저가 검색 해 줘", "구글 열어서물티슈 최저가 좀 찾아봐", "네이버 검색창에 쌀 십 킬로 최저가 검색해 줘", "이지스 이거 최저가 찾아 줘")) {
            assertTrue(done(said, false).none { it.op == VoiceOp.PRICE }, "$said => ${done(said, false)}")
        }
    }
}
