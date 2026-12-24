package app.linkbridge.core

import app.linkbridge.core.Preflight.Severity
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*

class PreflightTest {
    private val rules = Preflight.Rules(
        name = "국어", studentId = "20241234", idInName = true, idInText = true, namePattern = "20241234_[가-힣]{2,4}\\.(txt|docx)",
        noSpacesInName = true, extensions = listOf("txt", "docx"), maxKiB = 10,
    )

    @Test fun cleanFilePasses() {
        val f = Preflight.check(rules, "20241234_홍길동.txt", 100, "학번 20241234\n이름 김철수\n본문입니다.")
        assertTrue(f.isEmpty(), f.toString())
    }

    @Test fun findsEveryPlantedProblem() {
        val f = Preflight.check(rules, "report final.pdf", 20_000, "본문\n이름: ____\n학번을 안 적음\n(  ) 번\nTODO 마무리")
        val msgs = f.map { it.message }
        assertTrue(msgs.any { "띄어쓰기" in it }); assertTrue(msgs.any { "학번(20241234)이 없어요" in it && "파일 이름" in it })
        assertTrue(msgs.any { "허용된 형식" in it }); assertTrue(msgs.any { "규칙과 달라요" in it }); assertTrue(msgs.any { "너무 커요" in it })
        assertTrue(msgs.any { "본문에 학번" in it })
        assertEquals(listOf(2, 4, 5), f.filter { it.line != null }.map { it.line })
    }

    @Test fun emptyContentAndBadRegex() {
        val f = Preflight.check(Preflight.Rules(namePattern = "[unclosed"), "a.txt", 0, "   ")
        assertTrue(f.any { "0바이트" in it.message }); assertTrue(f.any { "내용이 비어" in it.message }); assertTrue(f.any { "올바르지 않아" in it.message })
    }

    @Test fun customMarkers() {
        val f = Preflight.check(Preflight.Rules(extraBlankMarkers = listOf("작성 예정")), "a.txt", 10, "1장\n2장 작성 예정")
        assertEquals(1, f.size); assertEquals(2, f[0].line)
    }

    @Test fun unreadableGoesToManualList() {
        val r = Preflight.readText("a.pdf", ByteArray(3))
        assertTrue(r is Preflight.Readable.Unreadable)
        val f = Preflight.check(rules, "20241234_홍길동.pdf", 5000, null, (r as Preflight.Readable.Unreadable).reason)
        assertTrue(f.any { it.severity == Severity.MANUAL && "직접 확인" in it.message })
        assertFalse(f.any { it.severity == Severity.FAIL && "비어" in it.message })
    }

    private fun zip(vararg e: Pair<String, String>): ByteArray {
        val bo = ByteArrayOutputStream()
        ZipOutputStream(bo).use { z -> for ((n, c) in e) { z.putNextEntry(ZipEntry(n)); z.write(c.toByteArray()); z.closeEntry() } }
        return bo.toByteArray()
    }

    @Test fun docxText() {
        val x = """<w:document><w:body><w:p><w:r><w:t>학번 20241234 &amp; 이름</w:t></w:r></w:p><w:p><w:r><w:t>____</w:t></w:r></w:p></w:body></w:document>"""
        val r = Preflight.readText("a.docx", zip("word/document.xml" to x, "word/footer1.xml" to "<w:p><w:t>쪽 1</w:t></w:p>", "word/media/x.xml" to "<t>skip</t>"))
        val t = (r as Preflight.Readable.Text).text
        assertTrue("학번 20241234 & 이름" in t); assertTrue("쪽 1" in t); assertFalse("skip" in t)
        assertEquals(2, Preflight.check(Preflight.Rules(), "a.docx", 100, t).first { it.line != null }.line)
    }

    @Test fun hwpxText() {
        val x = """<hs:sec><hp:p><hp:run><hp:t>제출자 20241234</hp:t></hp:run></hp:p></hs:sec>"""
        val t = (Preflight.readText("a.hwpx", zip("Contents/section0.xml" to x)) as Preflight.Readable.Text).text
        assertTrue("제출자 20241234" in t)
    }

    @Test fun brokenZipIsUnreadableNotCrash() {
        assertTrue(Preflight.readText("a.docx", "not a zip".toByteArray()).let { it is Preflight.Readable.Unreadable || (it as Preflight.Readable.Text).text.isEmpty() })
    }

    @Test fun eucKrFallbackAndUtf8() {
        assertEquals("가나다", (Preflight.readText("a.txt", "가나다".toByteArray()) as Preflight.Readable.Text).text)
        assertEquals("가나다", (Preflight.readText("a.txt", "가나다".toByteArray(charset("EUC-KR"))) as Preflight.Readable.Text).text)
    }

    @Test fun rulesRoundtrip() {
        val l = Preflight.decode(Preflight.encode(listOf(rules, Preflight.Rules(name = "수학"))))
        assertEquals(listOf(rules, Preflight.Rules(name = "수학")), l)
        assertTrue(Preflight.decode("garbage").isEmpty())
    }

    @Test fun readUpToStopsAtLimitAndAtEnd() {
        val data = ByteArray(200_000) { (it % 251).toByte() }
        assertEquals(100_000, Preflight.readUpTo(java.io.ByteArrayInputStream(data), 100_000).size)
        assertTrue(Preflight.readUpTo(java.io.ByteArrayInputStream(data), 1_000_000).contentEquals(data))
    }
}
