package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 시킨 말에 하는 짧은 대답: 조사, 이어 시키기, 길이, 안 된 까닭, 제 목소리 거르기. */
class VoiceReplyTest {
    private fun say(x: String): String? {
        val r = VoiceIntent.parse(x) as? VoiceResult.Do ?: error("$x 를 못 알아들었다")
        return VoiceReply().of(r.steps, r.heard, 0)
    }

    @Test fun `조사가 맞다`() {
        for ((a, b) in listOf("구글" to "구글을", "유튜브" to "유튜브를", "크롬" to "크롬을", "30" to "30을", "2" to "2를", "7" to "7을", "100" to "100을", "GitHub" to "GitHub를", "Gmail" to "Gmail을", "Google" to "Google을", "Zoom" to "Zoom을")) assertEquals(b, Josa.eul(a))
        for ((a, b) in listOf("구글" to "구글로", "유튜브" to "유튜브로", "크롬" to "크롬으로", "30" to "30으로", "7" to "7로", "8" to "8로", "6" to "6으로", "5" to "5로", "100" to "100으로")) assertEquals(b, Josa.ro(a))
    }

    @Test fun `한 가지는 하겠다고만 말한다`() {
        for ((a, b) in listOf(
            "유튜브 열어 줘" to "네, 유튜브를 열겠습니다.", "크롬 켜 줘" to "네, 크롬을 열겠습니다.", "날씨 검색해 줘" to "네, 날씨를 검색하겠습니다.", "창 닫아 줘" to "네, 창을 닫겠습니다.",
            "소리 삼십으로" to "네, 소리를 30으로 맞추겠습니다.", "세 번째 탭" to "네, 세 번째 탭으로 가겠습니다.", "자막 켜 줘" to "네, 자막을 켜겠습니다.",
            "블루투스 설정 열어" to "네, 블루투스 설정을 열겠습니다.", "노트북 꺼 줘" to "네, 10초 뒤 노트북을 끄겠습니다.", "유튜브에서 아이유 틀어 줘" to "네, 유튜브에서 아이유를 틀겠습니다.",
        )) assertEquals(b, say(a), a)
    }

    @Test fun `이어 시킨 것은 이어서 말하고 길면 줄인다`() {
        assertEquals("네, 구글을 열고 유튜브를 검색하겠습니다.", say("구글 열어서 유튜브 검색"))
        assertEquals("네, 저장하고 창을 닫겠습니다.", say("저장하고 창 닫아"))
        assertEquals("네, 차례대로 하겠습니다.", say("크롬 앞으로 가져와서 새 탭 열고 네이버 들어가서 날씨 검색해 줘"))
        assertEquals("네, 검색하겠습니다.", say("떡볶이 맛있게 만드는 방법 자세히 검색해 줘"))
    }

    @Test fun `모든 대답이 짧고 끝맺음이 바르다`() {
        for (g in VoiceIntent.EXAMPLES) for (x in g.items) {
            val r = VoiceIntent.parse(x) as? VoiceResult.Do ?: continue
            val t = VoiceReply.sentence(r.steps, x)
            assertTrue(t.startsWith("네, ") && t.endsWith("겠습니다."), "$x -> $t")
            assertTrue(VoiceReply.size(t) <= VoiceReply.MAX && VoiceReply.limitMs(t) <= 7_000, "$x -> $t")
        }
    }

    @Test fun `받아쓸 글은 소리 내어 읽지 않는다`() = assertEquals("네, 받아 적겠습니다.", say("내 비밀은 고양이라고 써 줘"))

    @Test fun `가벼운 일을 이어서 시키면 말을 얹지 않는다`() {
        val r = VoiceReply(); val up = listOf(VoiceStep(VoiceOp.VOL, "up")); val down = listOf(VoiceStep(VoiceOp.SCROLL, "down"))
        assertEquals("네.", r.of(up, "", 0)); assertNull(r.of(up, "", 3_000)); assertNull(r.of(down, "", 12_000)); assertEquals("네.", r.of(up, "", 22_000))
        assertNotNull(r.of(listOf(VoiceStep(VoiceOp.OPEN, "크롬")), "", 22_100))
        assertNull(r.of(listOf(VoiceStep(VoiceOp.INFO, "battery")), "", 22_200))
    }

    @Test fun `안 된 까닭을 짧고 공손하게 말한다`() {
        val go = VoiceStep(VoiceOp.WIN_GO, "크롬")
        for ((m, want) in listOf(
            "그 이름의 창을 찾지 못했어요." to "크롬 창을 찾지 못했습니다.", "열지 못했어요." to "열지 못했습니다.", "앞에 열린 창이 없어요." to "앞에 열린 창이 없습니다.",
            "연결된 화면이 하나뿐이에요." to "연결된 화면이 하나뿐입니다.", "관리자 권한 창이 앞에 있어서 할 수 없어요. 노트북에서 직접 해 주세요." to "관리자 권한 창이 앞에 있어서 할 수 없습니다.",
            "비밀번호 칸에는 말로 붙여 넣지 않아요." to "비밀번호 칸에는 말로 붙여 넣지 않습니다.", "못 했어요. 다르게 말해 보세요." to "하지 못했습니다.", VoiceListen.LOST to "노트북과 연결이 끊겼습니다.", VoiceListen.NO_REPLY to "노트북이 답이 없습니다.",
        )) assertEquals(want, VoiceReply.failure(m, go), m)
        assertEquals("유튜브를 찾지 못했습니다.", VoiceReply.failure("그 이름의 사이트나 프로그램을 찾지 못했어요.", VoiceStep(VoiceOp.OPEN, "유튜브")))
        assertEquals("하지 못했습니다.", VoiceReply.failure(null, null))
        assertEquals("하지 못했습니다.", VoiceReply.failure("아주 긴 까닭이 " + "이어지고 ".repeat(12) + "있어요.", null))
    }

    @Test fun `방금 한 제 말만 버린다`() {
        val e = VoiceEcho(); e.said("네, 새로고침하겠습니다.", 1_000)
        assertTrue(e.hears("새로고침하겠습니다", 1_500)); assertTrue(e.hears("하겠습니다", 2_000)); assertTrue(e.hears("네", 1_200))
        assertFalse(e.hears("새로고침", 1_500), "다시 시킨 것이다"); assertFalse(e.hears("새로고침해 줘", 1_500)); assertFalse(e.hears("하겠습니다", 6_000))
        assertFalse(VoiceEcho().hears("네", 0))
        for (x in listOf("네, 유튜브를 열겠습니다.", "네, 노트북을 끄겠습니다.", "10초 뒤 노트북을 끄겠습니다", "네, 창을 닫겠습니다.", "여러 개가 있습니다. 골라 주세요.")) assertFalse(VoiceIntent.parse(x) is VoiceResult.Do, "제 말이 시킨 말이 되면 안 된다: $x")
    }
}
