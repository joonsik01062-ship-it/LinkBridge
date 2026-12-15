package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NotificationSyncTest {
    private fun raw(canReply: Boolean) = NotificationMirror.Raw("k1", "com.x", "앱", "제목", "본문", 5L, canReply = canReply)

    @Test fun canReplyFlagOnlyWhenAllowedAndNotAppOnly() {
        assertTrue(String(NotificationMirror.body(raw(true), appOnly = false)).contains("\"can_reply\":true"))
        assertTrue(String(NotificationMirror.body(raw(true), appOnly = true)).contains("\"can_reply\":false"))
        assertTrue(String(NotificationMirror.body(raw(false), appOnly = false)).contains("\"can_reply\":false"))
    }

    @Test fun dismissRoundTrip() {
        assertEquals("""{"notif_id":"k1"}""", String(NotificationSync.dismissBody("k1")))
        assertEquals("k1", NotificationSync.parseDismiss(NotificationSync.dismissBody("k1")))
        assertNull(NotificationSync.parseDismiss("""{"notif_id":""}""".toByteArray()))
        assertNull(NotificationSync.parseDismiss("{}".toByteArray()))
        assertNull(NotificationSync.parseDismiss("zz".toByteArray()))
    }

    @Test fun replyParse() {
        val r = NotificationSync.parseReply("""{"notif_id":"k1","reply_text":"안녕\u0007!","action_index":1}""".toByteArray())
        assertNotNull(r); assertEquals("k1", r.id); assertEquals("안녕 !", r.text); assertEquals(1, r.actionIndex)
        assertNull(NotificationSync.parseReply("""{"notif_id":"k1","reply_text":"   "}""".toByteArray()))
        assertNull(NotificationSync.parseReply("""{"notif_id":"k1"}""".toByteArray()))
        val big = "가".repeat(1366) // 4098바이트
        assertNull(NotificationSync.parseReply("""{"notif_id":"k1","reply_text":"$big"}""".toByteArray()))
        val ok = "가".repeat(1365) // 4095바이트
        assertNotNull(NotificationSync.parseReply("""{"notif_id":"k1","reply_text":"$ok"}""".toByteArray()))
        assertNull(NotificationSync.parseReply("""{"notif_id":"k1","reply_text":"a","action_index":99}""".toByteArray())!!.actionIndex)
    }

    @Test fun phoneDismissIsReportedOnceOnlyForSentKeys() {
        val g = NotificationSync.Registry()
        assertFalse(g.onRemoved("never-sent"))
        g.recordSent("k", false)
        assertTrue(g.onRemoved("k"))
        assertFalse(g.onRemoved("k")) // 이미 지움
    }

    @Test fun peerDismissIsNotEchoed() {
        val g = NotificationSync.Registry()
        g.recordSent("k", false)
        assertTrue(g.markPeerDismiss("k"))
        assertFalse(g.onRemoved("k")) // 폰이 닫은 신호가 와도 되돌려 보내지 않는다
        assertFalse(g.markPeerDismiss("unknown"))
    }

    @Test fun peerDismissMarksAreBoundedAndClearedOnRepost() {
        val g = NotificationSync.Registry()
        for (i in 0 until 400) { g.recordSent("k$i", false); g.markPeerDismiss("k$i") }
        assertTrue(g.peerDismissPending() <= NotificationSync.REGISTRY_CAP)
        g.recordSent("again", false); g.markPeerDismiss("again")
        g.recordSent("again", false) // 다시 올라온 알림
        assertTrue(g.onRemoved("again")) // 새 알림이라 닫힘을 노트북에 알린다
    }

    @Test fun replyVerdicts() {
        val g = NotificationSync.Registry()
        g.recordSent("r", true); g.recordSent("n", false)
        assertEquals(NotificationSync.Verdict.DISABLED, g.checkReply("r", false, 0))
        assertEquals(NotificationSync.Verdict.UNKNOWN, g.checkReply("zz", true, 0))
        assertEquals(NotificationSync.Verdict.CANNOT_REPLY, g.checkReply("n", true, 0))
        repeat(NotificationSync.MAX_PER_MIN) { assertEquals(NotificationSync.Verdict.OK, g.checkReply("r", true, 1_000L + it)) }
        assertEquals(NotificationSync.Verdict.RATE_LIMITED, g.checkReply("r", true, 2_000))
        assertEquals(NotificationSync.Verdict.OK, g.checkReply("r", true, 70_000)) // 1분 지나면 다시
    }

    @Test fun registryCapEvictsOldest() {
        val g = NotificationSync.Registry()
        for (i in 0..NotificationSync.REGISTRY_CAP) g.recordSent("k$i", false)
        assertFalse(g.known("k0")); assertTrue(g.known("k${NotificationSync.REGISTRY_CAP}"))
    }

    @Test fun resultBody() {
        assertEquals("""{"notif_id":"k","ok":false,"reason":"x"}""", String(NotificationSync.replyResult("k", false, "x")))
        assertTrue(NotificationSync.reasonText(NotificationSync.Verdict.DISABLED).isNotEmpty())
    }
}
