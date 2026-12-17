package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TransferRateTest {
    @Test
    fun speedAndEtaFromRecentSamples() {
        val r = TransferRate()
        assertNull(r.describe(0, 100))
        r.add(0, 0)
        assertNull(r.describe(0, 100)) // 표본 하나
        r.add(1_000, 2L * 1024 * 1024)
        r.add(2_000, 4L * 1024 * 1024)
        assertEquals(2.0 * 1024 * 1024, r.bytesPerSec()!!, 1.0)
        // 남은 20 MB / 2 MB/s = 10초
        assertEquals("2.0 MB/s · 약 10초 남음", r.describe(4L * 1024 * 1024, 24L * 1024 * 1024))
    }

    @Test
    fun oldSamplesFallOutAndGoingBackResets() {
        val r = TransferRate(windowMs = 3_000)
        r.add(0, 0); r.add(1_000, 1000); r.add(10_000, 10_000); r.add(11_000, 20_000)
        // 창 밖의 앞 표본은 빠지고 최근 구간(10초→11초, 10000 B/s)만 본다
        assertEquals(10_000.0, r.bytesPerSec()!!, 1.0)
        r.add(12_000, 100) // 이어받기로 되돌아감
        assertNull(r.bytesPerSec())
    }

    @Test
    fun etaTextUnits() {
        assertEquals("곧 끝나요", TransferRate.etaText(2))
        assertEquals("약 90초 남음".replace("90초", "2분"), TransferRate.etaText(90))
        assertTrue(TransferRate.etaText(7300).startsWith("약 2시간"))
    }

    @Test
    fun xferIdDoesNotCollideWhenTheModifiedTimeIsUnknown() {
        val a = BigTransfer.xferId("보고서.pdf", 1000, 0, "content://x/1")
        val b = BigTransfer.xferId("보고서.pdf", 1000, 0, "content://x/2")
        assertNotEquals(a, b)
        assertEquals(a, BigTransfer.xferId("보고서.pdf", 1000, 0, "content://x/1")) // 같은 파일은 이어 보내진다
        // 시각을 알면 예전과 같은 번호(이어 보내기 호환)
        assertEquals(BigTransfer.xferId("a", 1, 2), BigTransfer.xferId("a", 1, 2, "ignored"))
    }

    @Test
    fun blockedExtensionMessageNamesTheExtensionAndSuggestsZip() {
        val m = BigTransfer.problem("숙제.py", 10)!!
        assertTrue(m.contains(".py") && m.contains("zip"), m)
        val m2 = BigTransfer.problem("보고서.pdf.exe", 10)!!
        assertTrue(m2.contains(".exe"), m2)
        assertNull(BigTransfer.problem("숙제.zip", 10))
    }
}
