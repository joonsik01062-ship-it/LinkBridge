package app.linkbridge.link

import app.linkbridge.core.link.HandoffOutcome
import kotlin.test.Test
import kotlin.test.assertEquals

class PageHandoffPrefsTest {
    @Test
    fun `기록 저장 모양은 왕복하고 깨진 줄은 건너뛴다`() {
        val list = listOf(
            PageHandoffPrefs.Entry(1_700_000_000_000L, HandoffOutcome.OPENED, "youtube.com"),
            PageHandoffPrefs.Entry(1_700_000_001_000L, HandoffOutcome.SENT_NO_ACK, "a|b\nc.example"),
        )
        val back = PageHandoffPrefs.parse(PageHandoffPrefs.encode(list))
        assertEquals(2, back.size)
        assertEquals("youtube.com", back[0].host); assertEquals(HandoffOutcome.SENT_NO_ACK, back[1].outcome)
        assertEquals("a_b c.example", back[1].host, "구분 글자는 바꿔서 저장한다")
        val dirty = "x|OPENED|h\n123|NOPE|h\n123|OPENED\n\n456|REJECTED|ok.example"
        assertEquals(listOf("ok.example"), PageHandoffPrefs.parse(dirty).map { it.host })
        assertEquals(emptyList(), PageHandoffPrefs.parse(""))
    }

    @Test
    fun `늦은 ACK 는 같은 handoff_id 의 확인 대기나 확인 못 함 기록만 최종 결과로 고친다`() {
        val a = PageHandoffPrefs.Entry(3, HandoffOutcome.SENT_NO_ACK, "a.com", "id-a")
        val b = PageHandoffPrefs.Entry(2, HandoffOutcome.CONFIRM_PENDING, "a.com", "id-b")
        val c = PageHandoffPrefs.Entry(1, HandoffOutcome.OPENED, "a.com", "id-c")
        val list = listOf(a, b, c)
        // 같은 사이트가 여럿이어도 id 가 맞는 줄만 고친다
        val r1 = PageHandoffPrefs.resolveIn(list, "a.com", "id-b", HandoffOutcome.OPENED)!!
        assertEquals(listOf(HandoffOutcome.SENT_NO_ACK, HandoffOutcome.OPENED, HandoffOutcome.OPENED), r1.map { it.outcome })
        val r2 = PageHandoffPrefs.resolveIn(list, "a.com", "id-a", HandoffOutcome.DISMISSED)!!
        assertEquals(HandoffOutcome.DISMISSED, r2[0].outcome)
        assertEquals(3L, r2[0].atMs, "시각은 그대로")
        // 이미 끝난 기록은 바꾸지 않고, 없는 id 는 아무것도 안 한다
        assertEquals(null, PageHandoffPrefs.resolveIn(list, "a.com", "id-c", HandoffOutcome.REJECTED))
        assertEquals(null, PageHandoffPrefs.resolveIn(list, "a.com", "nope", HandoffOutcome.OPENED))
        // id 가 없는 옛 기록은 사이트 이름으로 찾는다(가장 최근 것)
        val old = listOf(PageHandoffPrefs.Entry(5, HandoffOutcome.CONFIRM_PENDING, "x.com"))
        assertEquals(HandoffOutcome.OPENED, PageHandoffPrefs.resolveIn(old, "x.com", "id-z", HandoffOutcome.OPENED)!![0].outcome)
    }

    @Test
    fun `id 는 저장 모양에 왕복하고 id 없는 옛 줄도 읽는다`() {
        val back = PageHandoffPrefs.parse(PageHandoffPrefs.encode(listOf(PageHandoffPrefs.Entry(1, HandoffOutcome.SENT_NO_ACK, "a.com", "abc"))))
        assertEquals("abc", back[0].id)
        val oldLine = PageHandoffPrefs.parse("9|OPENED|b.com")
        assertEquals(null, oldLine[0].id); assertEquals("b.com", oldLine[0].host)
    }
}
