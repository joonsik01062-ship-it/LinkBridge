package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MediaBrowseTest {
    private fun p(s: String) = MediaBrowse.parse(s.toByteArray())

    @Test fun `목록·작은 그림·보내기 요청을 읽는다`() {
        assertEquals(MediaBrowse.Req.List("a1", 2), p("""{"req":"a1","op":"list","page":2}"""))
        assertEquals(MediaBrowse.Req.Thumb("a1", MediaBrowse.Id(true, 7)), p("""{"req":"a1","op":"thumb","id":"v7"}"""))
        assertEquals(MediaBrowse.Req.Send("a1", listOf(MediaBrowse.Id(false, 3))), p("""{"req":"a1","op":"send","ids":["i3","i3"]}"""))
    }

    @Test fun `경로나 이상한 값은 받지 않는다`() {
        for (id in listOf("../../x", "content://media/1", "i", "x3", "i-1", "i3 ", "i99999999999999999999"))
            assertNull(p("""{"req":"a","op":"thumb","id":"$id"}"""), id)
        assertNull(p("""{"req":"a","op":"list","page":1000}"""))
        assertNull(p("""{"req":"a","op":"list","page":-1}"""))
        assertNull(p("""{"req":"a","op":"send","ids":[]}"""))
        assertNull(p("""{"req":"a","op":"send","ids":["i1","/etc"]}"""))
        assertNull(p("""{"req":"a","op":"send","ids":[${List(21) { "\"i$it\"" }.joinToString(",")}]}"""))
        assertNull(p("""{"req":"a b","op":"list","page":0}"""))
        assertNull(p("nope"))
    }

    @Test fun `답은 제어 프레임에 들어간다`() {
        val items = List(30) { MediaBrowse.Item(MediaBrowse.Id(false, it.toLong()), "가".repeat(500), 1, 1) }
        assertTrue(MediaBrowse.list("a", items, true, false).size < 60_000)
        assertTrue(MediaBrowse.thumb("a", "A".repeat(MediaBrowse.MAX_THUMB)).size < 60_000)
        assertTrue(String(MediaBrowse.thumb("a", "A".repeat(MediaBrowse.MAX_THUMB + 1))).contains("failed"))
    }
}
