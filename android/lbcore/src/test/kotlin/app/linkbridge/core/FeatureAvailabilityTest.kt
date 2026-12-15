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

    @Test fun advertisedIsNotTheSameAsAllowedForAlwaysAdvertisedFeatures() {
        // 스위치가 꺼져도 알리는 기능: 알림 = 지원함일 뿐이라 '허용 꺼짐/쓸 수 있음'으로 말하지 않는다.
        val r = FeatureAvailability.evaluate(true, true, true, false, advertised = true, needsDirect = true, laptopSwitch = "폰이 보낸 명령 실행 허용", laptopWhere = "조종 허용", hidesWhenOff = false)
        assertEquals(Kind.SUPPORTED_NEEDS_ALLOW, r.kind); assertTrue(r.ready)
        assertEquals("지원함 · 노트북에서 허용 필요", FeatureAvailability.badge(r))
        assertTrue("[조종 허용]" in r.text && "처음 쓸 때" in r.text)
        // 스위치를 꺼도 알리는 기능인데 알리지 않으면 스위치 문제가 아니라 미지원이다.
        val u = FeatureAvailability.evaluate(true, true, true, false, advertised = false, needsDirect = true, laptopSwitch = "스위치", laptopWhere = "도구 허용", hidesWhenOff = false, laptopOs = "맥")
        assertEquals(Kind.UNSUPPORTED, u.kind); assertFalse(u.ready)
        assertTrue("이 노트북(맥)에서는 지원하지 않아요" in u.text && "허용" !in u.text.substringBefore("지원하지"))
        // 알림이 안 오면 허용이 꺼진 것인 기능: 스위치 안내 + OS가 알려져 있으면 미지원 가능성도 함께.
        val o = FeatureAvailability.evaluate(true, true, true, false, advertised = false, needsDirect = true, laptopSwitch = "화면 보기·조작 허용", laptopWhere = "조종 허용", hidesWhenOff = true, laptopOs = "맥")
        assertEquals(Kind.NOT_ADVERTISED, o.kind)
        assertTrue("'화면 보기·조작 허용'" in o.text && "이 노트북(맥)이 지원하지 않는 것일 수 있어요" in o.text)
        assertEquals("노트북 앱 [조종 허용] 탭에서 ‘화면 보기·조작 허용’ 스위치를 켜 주세요.", FeatureAvailability.disabledAnswerText("화면 보기·조작 허용", "조종 허용"))
        assertTrue("screen_view" in FeatureAvailability.HIDES_WHEN_OFF && "cmd" !in FeatureAvailability.HIDES_WHEN_OFF)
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
