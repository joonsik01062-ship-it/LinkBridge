package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VoiceFastTest {
    @Test fun `스무 마디는 모두 시킴말이다`() {
        assertEquals(20, VoiceFast.PHRASES.size)
        for (p in VoiceFast.PHRASES) assertTrue(VoiceIntent.parse(p) is VoiceResult.Do, "$p ${VoiceIntent.parse(p)}")
    }

    @Test fun `바로 해도 되는 말`() {
        val whole = setOf("탭 닫아", "음소거", "일시 정지", "전체 화면", "창 최소화")
        for (p in VoiceFast.PHRASES - whole) assertNotNull(VoiceFast.stillMs(p), p)
        for (p in whole) assertNull(VoiceFast.stillMs(p), p)
        assertNotNull(VoiceFast.stillMs("이지스 새 탭"))
        assertNull(VoiceFast.stillMs("탭 닫아"))
        assertNull(VoiceFast.stillMs("탭 닫아 줘"))
    }

    @Test fun `더 이어진 말은 끝까지 듣는다`() {
        for (t in listOf("새 탭에서", "새 탭 열고", "유튜브 켜서", "유튜브 켜고 아이유 검색해", "유튜브 켜지 마", "뒤로 가서", "일시 정지 풀어",
            "전체 화면 캡처", "음소거 해제", "소리 줄이면", "소리 줄여 전체 화면", "10초 앞으로 두 번", "메모장 열어서", "다음 영상 두 번", "새", "새 탭?", "끄기", "노트북 꺼"))
            assertNull(VoiceFast.stillMs(t), t)
    }

    @Test fun `바로 하는 말은 무겁지 않고 닫거나 적지 않는다`() {
        for (p in VoiceFast.PHRASES - "탭 닫아") {
            val r = VoiceIntent.parse(p) as VoiceResult.Do
            assertTrue(r.steps.none(VoiceIntent::heavy), p)
            assertTrue(r.steps.none { it.op == VoiceOp.TAB_CLOSE || it.op == VoiceOp.TYPE }, p)
        }
    }

    @Test fun `잘못 적힌 꼴은 말 전체일 때만 바로잡는다`() {
        assertEquals("새 탭", VoiceFast.fix("세 탭"))
        assertEquals("이지스 음소거", VoiceFast.fix("이지스 음 소거"))
        assertEquals("세 탭 닫아", VoiceFast.fix("세 탭 닫아"))
        assertEquals("메모장에 새 탑이라고 써", VoiceFast.fix("메모장에 새 탑이라고 써"))
        for (p in VoiceFast.PHRASES) assertEquals(p, VoiceFast.fix(p))
    }

    @Test fun `말소리가 멈춘 것을 알 때만 바로 한다`() {
        assertTrue(VoiceFast.recheck(300, 5_000, null) > 0)
        assertEquals(500L, VoiceFast.recheck(300, 300, 0))
        assertEquals(200L, VoiceFast.recheck(700, 500, 900))
        assertEquals(0L, VoiceFast.recheck(500, 500, 500))
    }

    @Test fun `말 꼬리는 새 말이 아니다`() {
        for (t in listOf("해 줘", "줘", "해제", "열어 줘")) assertTrue(VoiceFast.leftover(t), t)
        for (t in listOf("새 탭", "멈춰", "하지 마", "탭 닫아")) assertTrue(!VoiceFast.leftover(t), t)
        assertEquals("탭 달아", VoiceFast.fix("탭 달아"))
    }

    @Test fun `연습 점수`() {
        var d = VoiceDrill()
        for (p in VoiceFast.PHRASES) { assertEquals(p, d.want); d = d.heard(listOf(p)) }
        assertEquals(20, d.hits)
        assertEquals("새 탭", d.want)
        d = d.heard(listOf("안녕"))
        assertEquals(21, d.tries); assertEquals(20, d.hits)
        assertTrue("새 탭 → 안녕" in d.report())
        assertTrue(VoiceFast.same("10초 앞으로", listOf("십 초 앞으로")))
        assertTrue(!VoiceFast.same("10초 앞으로", listOf("앞으로")))
        assertTrue(!VoiceFast.same("탭 닫아", listOf("새 탭")))
    }
}
