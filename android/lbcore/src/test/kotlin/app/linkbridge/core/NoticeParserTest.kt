package app.linkbridge.core

import java.time.LocalDate
import java.time.LocalTime
import kotlin.test.*

class NoticeParserTest {
    private val today = LocalDate.of(2026, 12, 14) // 월요일

    @Test fun fullDateAndTime() {
        val d = NoticeParser.parse("과제 제출 마감: 2026년 12월 24일 오후 3시 30분까지", today)
        assertEquals(1, d.size)
        assertEquals(LocalDate.of(2026, 12, 24), d[0].date); assertEquals(LocalTime.of(15, 30), d[0].start); assertTrue(d[0].certain)
    }

    @Test fun variants() {
        fun one(s: String) = NoticeParser.parse(s, today).single()
        assertEquals(LocalDate.of(2026, 12, 25), one("2026-12-25 시험").date)
        assertEquals(LocalDate.of(2026, 12, 25), one("2026.12.25 시험").date)
        assertEquals(LocalTime.of(14, 30), one("12월 20일 14:30 모임").start)
        assertEquals(LocalTime.of(9, 30), one("12월 20일 오전 9시 반 모임").start)
        assertEquals(LocalTime.of(0, 0), one("12월 20일 오전 12시 모임").start)
        assertEquals(LocalTime.of(12, 0), one("12월 20일 오후 12시 모임").start)
    }

    @Test fun rangeTimes() {
        val d = NoticeParser.parse("12월 20일 14:00~15:30 특강", today).single()
        assertEquals(LocalTime.of(14, 0), d.start); assertEquals(LocalTime.of(15, 30), d.end)
        val e = NoticeParser.parse("12월 20일 오후 2시부터 4시까지", today).single()
        assertEquals(LocalTime.of(14, 0), e.start); assertEquals(LocalTime.of(16, 0), e.end)
    }

    @Test fun relativeDates() {
        assertEquals(today.plusDays(1), NoticeParser.parse("내일 오후 3시 제출", today).single().date)
        assertEquals(LocalDate.of(2026, 12, 18), NoticeParser.parse("이번 주 금요일까지 제출", today).single().date)
        assertEquals(LocalDate.of(2026, 12, 21), NoticeParser.parse("다음 주 월요일 제출", today).single().date)
        val w = NoticeParser.parse("금요일 3시 발표", today).single()
        assertEquals(LocalDate.of(2026, 12, 18), w.date); assertFalse(w.certain)
        assertEquals(LocalDate.of(2026, 12, 21), NoticeParser.parse("월요일 제출", today).single().date, "오늘과 같은 요일은 다음 주")
    }

    @Test fun ambiguousFlagged() {
        val a = NoticeParser.parse("12/24 마감", today).single()
        assertEquals(LocalDate.of(2026, 12, 24), a.date); assertFalse(a.certain); assertTrue(a.notes.isNotEmpty())
        val b = NoticeParser.parse("1월 5일 개강 3시", today).single()
        assertEquals(LocalDate.of(2027, 1, 5), b.date); assertFalse(b.certain)
        assertTrue(b.notes.any { "오후 3시" in it })
        assertEquals(LocalTime.of(15, 0), b.start)
    }

    @Test fun invalidDatesIgnored() {
        assertTrue(NoticeParser.parse("2월 30일 행사", today).isEmpty())
        assertTrue(NoticeParser.parse("13월 5일 행사", today).isEmpty())
        assertTrue(NoticeParser.parse("그냥 안내 글입니다. 날짜 없음.", today).isEmpty())
        assertTrue(NoticeParser.parse("", today).isEmpty())
    }

    @Test fun itemsParsing() {
        val txt = "12월 24일 오후 2시 발표\n준비물: 노트북, 충전기 및 학생증\n"
        assertEquals(listOf("노트북", "충전기", "학생증"), NoticeParser.parse(txt, today).single().items)
        val list = "12월 24일 발표\n준비물:\n- 계산기\n- 필기구\n\n기타 안내"
        assertEquals(listOf("계산기", "필기구"), NoticeParser.parseItems(list))
    }

    @Test fun nextLineTimeAndDedupe() {
        val d = NoticeParser.parse("12월 24일 발표\n오후 4시 본관 201호", today)
        assertEquals(1, d.size); assertEquals(LocalTime.of(16, 0), d[0].start)
        val dup = NoticeParser.parse("12월 24일 오후 4시 발표\n12월 24일 오후 4시 발표 (재공지)", today)
        assertEquals(1, dup.size)
    }
}
