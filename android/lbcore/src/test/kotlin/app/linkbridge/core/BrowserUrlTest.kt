package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BrowserUrlTest {
    @Test fun `스킴을 뗀 주소창 글은 https 를 붙인다`() {
        assertEquals("https://m.youtube.com/watch?v=abc", BrowserUrl.fromAddressBarText("m.youtube.com/watch?v=abc"))
        assertEquals("https://example.com:8443/x", BrowserUrl.fromAddressBarText(" example.com:8443/x "))
    }
    @Test fun `스킴이 있으면 그대로 둔다`() {
        assertEquals("http://example.com/a", BrowserUrl.fromAddressBarText("http://example.com/a"))
    }
    @Test fun `검색어 빈 글 다른 스킴은 주소가 아니다`() {
        for (s in listOf(null, "", "  ", "고양이 사진", "hello", "javascript:alert(1)", "file:///a", "a b.com", "chrome://flags", ".com")) {
            assertNull(BrowserUrl.fromAddressBarText(s), "$s")
        }
    }
    @Test fun `알려진 브라우저에 크롬이 있다`() {
        assertEquals(listOf("com.android.chrome:id/url_bar"), BrowserUrl.ADDRESS_BAR_IDS["com.android.chrome"])
    }
}
