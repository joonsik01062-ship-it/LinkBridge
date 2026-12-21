package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UxLogicTest {
    @Test
    fun `뒤로가기는 첫 번째는 안내 2초 안 두 번째만 종료`() {
        val b = BackConfirm(2_000)
        assertFalse(b.shouldExit(10_000))
        assertTrue(b.shouldExit(11_500))
        assertFalse(b.shouldExit(12_000)) // 종료 뒤에는 다시 처음부터
    }

    @Test
    fun `2초가 지난 두 번째는 다시 안내`() {
        val b = BackConfirm(2_000)
        assertFalse(b.shouldExit(1_000))
        assertFalse(b.shouldExit(3_500))
        assertTrue(b.shouldExit(4_000))
    }

    @Test
    fun `링 소리 항목 라벨은 상태에 맞다`() {
        assertEquals("소리\n받기", AudioRingLogic.label(false, false))
        assertEquals("소리\n끄기", AudioRingLogic.label(true, false))
        assertEquals("다시\n재생", AudioRingLogic.label(true, true))
        assertEquals("소리\n받기", AudioRingLogic.label(false, true)) // 멈춤은 켜져 있을 때만 의미가 있다
    }

    @Test
    fun `시작 실패는 한 번만 토스트`() {
        val g = AudioToastGate("")
        assertNull(g.observe("STARTING", "노트북에 연결하는 중…"))
        assertEquals("노트북이 답하지 않아요.", g.observe("IDLE", "노트북이 답하지 않아요."))
        assertTrue(g.finished)
        assertNull(g.observe("IDLE", "노트북이 답하지 않아요."))
    }

    @Test
    fun `끊김은 이유가 바뀔 때만 보이고 직접 끈 것은 보이지 않는다`() {
        val g = AudioToastGate("")
        assertNull(g.observe("ACTIVE", "노트북 소리를 듣는 중이에요."))
        assertEquals("이어폰이 빠져 멈췄어요.", g.observe("PAUSED", "이어폰이 빠져 멈췄어요."))
        assertNull(g.observe("PAUSED", "이어폰이 빠져 멈췄어요.")) // 같은 문구 반복 금지
        assertNull(g.observe("ACTIVE", "노트북 소리를 듣는 중이에요."))
        assertEquals("이어폰이 빠져 멈췄어요.", g.observe("PAUSED", "이어폰이 빠져 멈췄어요.")) // 다시 재생된 뒤의 새 끊김
        assertNull(g.observe("IDLE", AudioToastGate.USER_OFF))
        assertTrue(g.finished)
    }

    @Test
    fun `노트북이 끝낸 것은 이유를 보인다`() {
        val g = AudioToastGate("")
        g.observe("ACTIVE", "노트북 소리를 듣는 중이에요.")
        assertEquals("노트북에서 소리 보내기를 멈췄어요.", g.observe("IDLE", "노트북에서 소리 보내기를 멈췄어요."))
    }
}
