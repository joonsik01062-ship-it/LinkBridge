package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class VoiceRoutineTest {
    private var stored = ""
    private val book = VoiceRoutine.Book({ stored }, { stored = it })

    @Test fun `지우기·끄기·닫기·보내기·적기는 담지 못한다`() {
        for (s in listOf("노트북 꺼", "창 닫아", "탭 닫아", "화면 잠가", "화면 꺼", "보내기 눌러", "안녕이라고 써 줘", "엔터 눌러", "전부 선택해", "10분 뒤에 노트북 꺼 줘", "메모장 열어서 안녕하세요라고 써 줘"))
            assertEquals(VoiceRoutine.CANNOT, book.add(s), s)
        assertEquals(VoiceRoutine.NOT_HEARD, book.add("그냥 하는 말"))
        assertEquals(emptyList(), book.all()); assertNull(book.plan("공부"))
    }

    @Test fun `담은 차례대로 한 번에 한다`() {
        assertNull(book.add("메모장 열어")); assertNull(book.add("유튜브에서 집중 음악 틀어 줘")); assertNull(book.add("소리 줄여"))
        assertEquals(listOf(VoiceOp.OPEN, VoiceOp.SEARCH_ON, VoiceOp.CLICK_N, VoiceOp.VOL), book.plan("공부")!!.steps.map { it.op })
        book.remove(1)
        assertEquals(listOf("메모장 열어", "소리 줄여"), book.all())
        repeat(6) { assertNull(book.add("소리 줄여")) }
        assertEquals(VoiceRoutine.TOO_MANY, book.add("소리 줄여"))
    }

    @Test fun `'공부' 한마디만 알아듣는다`() {
        for (s in listOf("공부", "이지스 공부", "공부 시작", "공부하자")) assert(VoiceRoutine.asks(s)) { s }
        for (s in listOf("공부 방법 검색해 줘", "공부하기 싫다", "수학 공부")) assert(!VoiceRoutine.asks(s)) { s }
    }
}
