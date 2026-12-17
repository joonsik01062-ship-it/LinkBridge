package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScreenGraceTest {
    @Test
    fun staysLongOnlyWhileTheAppIsStillOnScreen() {
        assertEquals(ScreenGrace.KEEP_MS, ScreenGrace.graceMs(keepInApp = true, appHidden = false))
        // 도구 탭으로 갔다가 홈으로 나가면 60초
        assertEquals(ScreenGrace.GRACE_MS, ScreenGrace.graceMs(keepInApp = true, appHidden = true))
        assertEquals(ScreenGrace.GRACE_MS, ScreenGrace.graceMs(keepInApp = false, appHidden = false))
        assertEquals(60_000L, ScreenGrace.GRACE_MS)
    }

    @Test
    fun silenceLimitIsLongerThanASixSecondWifiBlip() {
        assertTrue(ScreenGrace.FRAME_SILENCE_MS >= 15_000L)
    }

    @Test
    fun endTextExplainsEveryNonUserReason() {
        assertNull(ScreenGrace.endText("user"))
        assertNull(ScreenGrace.endText(null))
        for (r in listOf("bg_grace", "wifi_lost", "peer_gone", "peer_stop", "busy", "disabled", "timeout", "send_failed", "weird")) {
            assertNotNull(ScreenGrace.endText(r), r)
        }
        // 노트북 연결은 그대로라는 것을 분명히
        assertTrue(ScreenGrace.endText("bg_grace")!!.contains("노트북 연결은 그대로"))
    }
}
