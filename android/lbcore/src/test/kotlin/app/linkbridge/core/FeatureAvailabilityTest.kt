package app.linkbridge.core

import app.linkbridge.core.FeatureAvailability.Kind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FeatureAvailabilityTest {
    private fun ev(
        needsLaptop: Boolean = true, hasPaired: Boolean = true, direct: Boolean = true, viaRelay: Boolean = false,
        advertised: Boolean = true, needsDirect: Boolean = true,
    ) = FeatureAvailability.evaluate(needsLaptop, hasPaired, direct, viaRelay, advertised, needsDirect, "폰이 화면 보기·조작 허용", "조종 허용")

    @Test fun phoneOnlyAlwaysReady() {
        val r = ev(needsLaptop = false, hasPaired = false, direct = false)
        assertEquals(Kind.PHONE_ONLY, r.kind); assertTrue(r.ready)
    }

    @Test fun noPairedLaptopPointsToConnectTab() {
        val r = ev(hasPaired = false, direct = false)
        assertEquals(Kind.NO_PAIRED, r.kind); assertFalse(r.ready); assertTrue("[연결]" in r.text)
    }

    @Test fun offlineWhenNothingConnected() {
        assertEquals(Kind.OFFLINE, ev(direct = false).kind)
    }

    @Test fun relayOnlyBlocksDirectOnlyFeatures() {
        assertEquals(Kind.RELAY_ONLY, ev(direct = false, viaRelay = true).kind)
        // 중계로도 되는 기능(예: 페이지 주소 보내기)은 중계만 있어도 쓸 수 있다.
        assertTrue(ev(direct = false, viaRelay = true, needsDirect = false).ready)
    }

    @Test fun notAdvertisedSaysWhereToEnable() {
        val r = ev(advertised = false)
        assertEquals(Kind.NOT_ADVERTISED, r.kind); assertFalse(r.ready)
        assertTrue("[조종 허용]" in r.text && "폰이 화면 보기·조작 허용" in r.text)
        assertEquals("허용 꺼짐", FeatureAvailability.badge(r))
    }

    @Test fun readyWhenDirectAndAdvertised() {
        val r = ev()
        assertEquals(Kind.READY, r.kind); assertTrue(r.ready)
    }

    @Test fun offTextHandlesMissingParts() {
        assertTrue("지원하지 않아요" in FeatureAvailability.offText("", ""))
        assertTrue("'스위치'" in FeatureAvailability.offText("스위치", ""))
        assertTrue("[화면]" in FeatureAvailability.offText("", "화면"))
    }

    @Test fun filterMatchesAllWordsAnywhere() {
        assertTrue(ToolFilter.matches("", "아무거나"))
        assertTrue(ToolFilter.matches("  ", "아무거나"))
        assertTrue(ToolFilter.matches("지킴이 경보", "노트북 지킴이", "마우스가 움직이면 경보"))
        assertFalse(ToolFilter.matches("지킴이 사진", "노트북 지킴이", "경보"))
        assertTrue(ToolFilter.matches("QR", "큐알 스티커 qr"))
    }

    @Test fun filterMatchesKoreanInitials() {
        assertEquals("ㅈㅋㅇ", ToolFilter.initials("지킴이"))
        assertTrue(ToolFilter.matches("ㅈㅋㅇ", "노트북 지킴이"))
        assertFalse(ToolFilter.matches("ㅂㅂㅂ", "노트북 지킴이"))
        assertTrue(ToolFilter.matches("ㄴㅌㅂ ㅈㅋㅇ", "노트북 지킴이"))
    }

    @Test fun filterUsesAliases() {
        assertTrue(ToolFilter.matches("사진", "현실 오려 붙이기", "카메라"))
        assertFalse(ToolFilter.matches("사진", "노트북 지킴이"))
    }

    @Test fun frequentRankPinnedFirstThenCounts() {
        val r = FrequentRank.pick(listOf("b"), mapOf("a" to 5, "b" to 9, "c" to 5, "d" to 1), 3)
        assertEquals(listOf("b", "a", "c"), r)
        assertEquals(listOf("a"), FrequentRank.pick(listOf("zz"), mapOf("a" to 1), 5, known = setOf("a")))
    }
}
