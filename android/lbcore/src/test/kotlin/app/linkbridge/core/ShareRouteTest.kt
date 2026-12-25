package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ShareRouteTest {
    private val own = "app.linkbridge"

    @Test fun `content만 받고 우리 저장소는 거절한다`() {
        assertNull(ShareRoute.uriProblem("content", "media", own))
        assertNull(ShareRoute.uriProblem("content", "app.linkbridgeother.files", own))
        for (s in listOf("file", "http", "android.resource", "CONTENT", null)) assertNotNull(ShareRoute.uriProblem(s, "media", own))
        for (a in listOf(null, "", own, "app.linkbridge.provider", "App.LinkBridge.x", "10@app.linkbridge.files")) assertNotNull(ShareRoute.uriProblem("content", a, own), "$a")
    }

    @Test fun `파일 한도`() {
        val p = ShareRoute.fileProblems(listOf(ShareRoute.FileItem("a.jpg", 10), ShareRoute.FileItem("b.apk", 10), ShareRoute.FileItem("c.pdf", -1), ShareRoute.FileItem("d.txt", 0)))
        assertNull(p[0]); assertTrue(p.drop(1).all { it != null })
        val many = ShareRoute.fileProblems(List(ShareRoute.MAX_FILES + 1) { ShareRoute.FileItem("$it.jpg", 1) })
        assertEquals(ShareRoute.MAX_FILES, many.count { it == null })
        val big = ShareRoute.fileProblems(List(3) { ShareRoute.FileItem("$it.mp4", BigTransfer.MAX) })
        assertEquals(2, big.count { it == null })
    }

    @Test fun `글과 주소`() {
        val u = ShareRoute.text("제목\r\nhttps://example.com/a")
        assertEquals("https://example.com/a", u.url); assertTrue(u.urlFirst); assertEquals("제목\nhttps://example.com/a", u.clip)
        val memo = ShareRoute.text("긴 메모 ".repeat(50) + "https://example.com")
        assertNotNull(memo.url); assertTrue(!memo.urlFirst)
        assertNull(ShareRoute.text("그냥 글").url)
        assertEquals("a    b", ShareRoute.text("a\tb").clip)
        val long = ShareRoute.text("가".repeat(QuickMessages.MAX_TEXT + 1))
        assertNull(long.clip); assertNotNull(long.clipProblem)
        assertNull(ShareRoute.text("   ").clip)
        assertNull(ShareRoute.text("https://id:pw@example.com").url)
    }
}
