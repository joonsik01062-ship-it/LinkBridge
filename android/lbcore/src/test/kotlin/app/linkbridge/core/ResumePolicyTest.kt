package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ResumePolicyTest {
    private fun live() = Resume().apply { live() }

    @Test fun onlyConnectionProblemsRetry() {
        for (r in listOf("timeout", "send_failed", "wifi_lost", "peer_gone")) assertTrue(live().ended(r) is Resume.Step.Wait, r)
        for (r in listOf("user", "peer_stop", "denied", "disabled", "busy", "unsupported", "bg_grace", "something")) assertEquals(Resume.Step.Close, live().ended(r), r)
    }

    @Test fun laptopStopNeverRetries() {
        for (r in listOf(null, "user", "timeout", "peer_gone", "wifi_lost", "send_failed")) assertEquals("peer_stop", ResumePolicy.fromPeer(r))
        assertEquals("disabled", ResumePolicy.fromPeer("disabled"))
    }

    @Test fun firstConnectFailureCloses() = assertEquals(Resume.Step.Close, Resume().ended("timeout"))

    @Test fun threeTriesThenGiveUpThenUserRetry() {
        val r = live()
        assertEquals(Resume.Step.Wait(1_000, 1, 3), r.ended("peer_gone"))
        assertEquals(Resume.Step.Wait(2_000, 2, 3), r.ended("send_failed"))
        assertEquals(Resume.Step.Wait(4_000, 3, 3), r.ended("timeout"))
        assertEquals(Resume.Step.GiveUp("timeout"), r.ended("timeout"))
        assertTrue(r.down)
        r.retryByUser()
        assertEquals(Resume.Step.Wait(1_000, 1, 3), r.ended("timeout"))
    }

    @Test fun liveResetsCount() {
        val r = live()
        r.ended("peer_gone")
        assertTrue(r.live())
        assertFalse(r.down)
        assertEquals(Resume.Step.Wait(1_000, 1, 3), r.ended("peer_gone"))
    }

    @Test fun laptopRefusalWhileResumingCloses() {
        val r = live()
        r.ended("peer_gone")
        assertEquals(Resume.Step.Close, r.ended("disabled"))
        assertFalse(r.down)
    }

    @Test fun cancelStopsEverything() {
        val r = live()
        r.ended("peer_gone")
        r.cancel()
        assertFalse(r.down)
        assertEquals(Resume.Step.Close, r.ended("peer_gone"))
    }

    @Test fun stallAndAttemptGates() {
        assertFalse(ResumePolicy.stalled(10_000, 0))
        assertFalse(ResumePolicy.stalled(12_999, 10_000))
        assertTrue(ResumePolicy.stalled(13_000, 10_000))
        assertTrue(ResumePolicy.mayAttempt(visible = true, interactive = true, keyguardLocked = false))
        assertFalse(ResumePolicy.mayAttempt(visible = true, interactive = true, keyguardLocked = true))
        assertFalse(ResumePolicy.mayAttempt(visible = false, interactive = true, keyguardLocked = false))
        assertFalse(ResumePolicy.mayAttempt(visible = true, interactive = false, keyguardLocked = false))
    }
}
