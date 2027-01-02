package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VoiceSettleTest {
    @Test fun `말소리가 아직 나면 끊지 않는다`() {
        assertTrue(VoiceEndpoint.settleWait(0, 1_500) > 0)
        assertTrue(VoiceEndpoint.settleWait(200, 3_900) > 0)
    }

    @Test fun `조용하거나 너무 오래면 끊는다`() {
        assertEquals(0L, VoiceEndpoint.settleWait(300, 1_500))
        assertEquals(0L, VoiceEndpoint.settleWait(0, 4_000))
    }
}
