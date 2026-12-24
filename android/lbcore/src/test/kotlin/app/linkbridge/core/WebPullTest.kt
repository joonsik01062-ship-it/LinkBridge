package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WebPullTest {
    private fun parse(data: String) = WebMessages.parseResult("""{"req":"p1","cmd":"pull_url","status":"ok","data":$data}""".toByteArray())!!.pull

    @Test fun `주소와 글을 읽고 이상한 주소는 버린다`() {
        assertEquals("https://a.com/?q=1", parse("""{"url":"https://a.com/?q=1","title":"t"}""")?.url)
        assertEquals("안녕", parse("""{"text":"안녕"}""")?.text)
        assertNull(parse("""{"url":"javascript:alert(1)"}"""))
        assertNull(parse("""{"url":"https://a.com/ b"}"""))
    }

    @Test fun `명령 모양`() = assertEquals("""{"req":"p1","cmd":"pull_url","args":{}}""", String(WebMessages.pullUrl("p1")))
}
