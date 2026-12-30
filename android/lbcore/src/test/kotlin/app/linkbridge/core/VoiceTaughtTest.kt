package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 고쳐 주면 기억하기. */
class VoiceTaughtTest {
    private var disk = ""
    private val book = VoiceTaught.Book({ disk }, { disk = it })

    @Test fun `고쳐 주는 말을 알아본다`() {
        assertEquals("유튜브 열어", VoiceTaught.correction("아니야, 내 말은 유튜브 열어").first())
        assertEquals("유튜브 열어", VoiceTaught.correction("이지스 아니 내 말은 유튜브 열어.").first())
        assertEquals(listOf("유튜브 열라고", "유튜브 열"), VoiceTaught.correction("그게 아니라 제 말은 유튜브 열라고"))
        for (s in listOf("아니야", "내 말은 그게 중요해", "유튜브 열어", "아니 내 말은")) assertTrue(VoiceTaught.correction(s).isEmpty(), s)
    }

    @Test fun `배우고 지운다`() {
        assertTrue(book.add("유투부 여러", "유튜브 열어"))
        assertEquals("유튜브 열어", book.find("이지스, 유투부 여러")?.meant)
        assertTrue(book.add("유투부 여러", "유튜브 켜")); assertEquals(1, book.all().size)
        book.remove("유투부 여러"); assertNull(book.find("유투부 여러")); assertTrue(book.all().isEmpty())
    }

    @Test fun `비밀과 같은 말은 배우지 않는다`() {
        assertFalse(book.add("내 비밀번호", "유튜브 열어")); assertFalse(book.add("가나", "계좌 열어")); assertFalse(book.add("열어", "열어"))
        assertTrue(book.all().isEmpty())
    }

    @Test fun `지우기 보내기 결제 끄기는 다시 묻는다`() {
        for (s in listOf("노트북 꺼", "창 닫아", "탭 닫아", "삭제 눌러", "보내기 눌러", "결제하기 눌러", "엔터", "두 번째 거 눌러", "화면 잠가")) {
            val r = VoiceIntent.parse(s) as? VoiceResult.Do ?: error("$s 는 시키는 말이어야 한다")
            assertTrue(VoiceTaught.weighty(r.steps), s)
        }
        for (s in listOf("유튜브 열어", "아래로 내려", "설정 눌러")) assertFalse(VoiceTaught.weighty((VoiceIntent.parse(s) as VoiceResult.Do).steps), s)
    }
}
