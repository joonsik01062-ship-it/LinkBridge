package app.linkbridge.core

import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** "오늘 뭐 했지". */
class VoiceTodayTest {
    private var disk = ""
    private var now = LocalDateTime.of(2026, 12, 30, 9, 5)
    private val book = VoiceToday.Book({ disk }, { disk = it }, { now })

    @Test fun `묻는 말을 알아본다`() {
        for (s in listOf("오늘 뭐 했지", "이지스 오늘 내가 뭐 시켰어?", "오늘 뭐 했더라", "오늘 한 일 보여 줘")) assertTrue(VoiceToday.asks(s), s)
        for (s in listOf("오늘 뭐 먹지", "너 오늘 뭐 했어", "어제 뭐 했지", "오늘 날씨 검색해 줘")) assertFalse(VoiceToday.asks(s), s)
    }

    @Test fun `입력 글과 비밀은 담지 않는다`() {
        fun of(s: String) = VoiceToday.keep(s, (VoiceIntent.parse(s) as VoiceResult.Do).steps)
        assertTrue(of("안녕하세요라고 써 줘").isEmpty())
        assertTrue(of("네이버에서 비밀번호 1234 검색").isEmpty())
        assertEquals(1, of("메모장 열어서 안녕하세요라고 써 줘").size)
        assertTrue(of("유튜브 열어").single().contains("유튜브"))
    }

    @Test fun `그날 것만 남고 지울 수 있다`() {
        book.add(listOf("유튜브 열기")); assertEquals(listOf("09:05 유튜브 열기"), book.list())
        now = now.plusDays(1); assertTrue(book.list().isEmpty()); assertEquals("", disk)
        book.add(listOf("가")); book.clear(); assertTrue(book.list().isEmpty())
    }
}
