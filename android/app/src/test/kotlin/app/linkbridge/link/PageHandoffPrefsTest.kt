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
}
