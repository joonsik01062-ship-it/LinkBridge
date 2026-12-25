package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RttMeterTest {
    @Test fun `최근 값의 중앙값을 보이고 오래 답이 없으면 숨긴다`() {
        val m = RttMeter()
        assertNull(m.medianMs(0))
        for (v in longArrayOf(500, 10, 12, 11, 90, 13)) m.add(v, 1_000)
        assertEquals(12, m.medianMs(1_000)) // 500은 밀려났다: 10 11 12 13 90
        assertNull(m.medianMs(7_001))
        m.clear()
        assertNull(m.medianMs(1_000))
    }
}
