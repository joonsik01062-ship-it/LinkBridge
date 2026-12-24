package app.linkbridge.core

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.Test

class TouchRulesTest {
    @Test fun padTapHasNoDeadWindowBeforeLongPress() {
        assertTrue(TouchRules.isPadTap(50, 0f, 20f))
        assertTrue(TouchRules.isPadTap(340, 5f, 20f), "300~380ms 에 떼도 클릭")
        assertFalse(TouchRules.isPadTap(TouchRules.PAD_LONG_PRESS_MS, 0f, 20f))
        assertFalse(TouchRules.isPadTap(50, 21f, 20f))
    }

    @Test fun shortSlipOnTheScreenViewIsStillATap() {
        assertFalse(TouchRules.startsDrag(60, 30f, 20f))
        assertTrue(TouchRules.startsDrag(TouchRules.DRAG_SETTLE_MS, 30f, 20f))
        assertTrue(TouchRules.startsDrag(20, 61f, 20f), "빠른 끌기는 기다리지 않는다")
        assertFalse(TouchRules.startsDrag(1000, 20f, 20f))
    }

    @Test fun handoverAfterLiftingTheFingerNeverJumpsBackToAnOldSample() {
        val p = ScreenPerf.CursorPredictor()
        p.onRemote(1, 1000, 1000, 0, true, 1000, 1_000_000)
        p.onLocal(20000, 1000, 1010)
        p.onRemote(2, 20000, 1000, 0, true, 1012, 1_012_000)
        p.onLocalEnd(1014)
        // 늦춰 그리는 시각은 두 표본 사이지만, 손을 뗀 직후에는 새 자리에 머문다.
        assertEquals(20000, p.position(1015)!!.x)
    }
}
