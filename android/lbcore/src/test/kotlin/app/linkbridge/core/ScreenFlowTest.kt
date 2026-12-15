package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScreenFlowTest {
    @Test fun atMostTwoInFlight() {
        val f = ScreenFlow.FlowLimiter()
        assertTrue(f.canSend(0)); f.onSent(0, 0)
        assertTrue(f.canSend(1)); f.onSent(1, 1)
        assertFalse(f.canSend(2))
        f.onAck(0, 50)
        assertTrue(f.canSend(51))
        assertEquals(1, f.inFlightCount())
    }

    @Test fun slowShrinksFastRestores() {
        val f = ScreenFlow.FlowLimiter()
        f.onSent(0, 0); f.onAck(0, 300)
        assertEquals(1, f.window)
        f.onSent(1, 400); assertFalse(f.canSend(401))
        f.onAck(1, 500)
        assertEquals(2, f.window)
        f.onSent(2, 600); f.onAck(2, 800) // 200ms: 중간은 유지
        assertEquals(2, f.window)
    }

    @Test fun cumulativeAndStale() {
        val f = ScreenFlow.FlowLimiter()
        f.onSent(5, 0); f.onSent(6, 10)
        f.onAck(6, 40)
        assertEquals(0, f.inFlightCount())
        f.onSent(7, 50); f.onAck(6, 60)
        assertEquals(1, f.inFlightCount())
    }

    @Test fun timeoutReleasesAndGoesCautious() {
        val f = ScreenFlow.FlowLimiter()
        f.onSent(0, 0); f.onSent(1, 0)
        assertFalse(f.canSend(1_999))
        assertTrue(f.canSend(2_000))
        assertEquals(2, f.lost); assertEquals(1, f.window)
    }

    @Test fun wraparound() {
        val f = ScreenFlow.FlowLimiter()
        f.onSent(0xFFFF_FFFFL, 0); f.onSent(0, 1)
        f.onAck(0, 30)
        assertEquals(0, f.inFlightCount())
    }

    @Test fun staticFrames() {
        val s = ScreenFlow.StaticFilter()
        val a = ScreenFlow.hash(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9))
        assertTrue(s.shouldSend(a, 0))
        assertFalse(s.shouldSend(a, 999))
        assertTrue(s.shouldSend(a, 1_000))
        assertFalse(s.shouldSend(a, 1_500))
        assertTrue(s.shouldSend(a + 1, 1_600)) // 바뀌면 바로
        assertEquals(2, s.skipped)
    }

    @Test fun hashSensitiveToAnyByteAndLength() {
        val base = ByteArray(1000) { 7 }
        val h = ScreenFlow.hash(base)
        for (i in listOf(0, 7, 8, 500, 999)) {
            val b = base.copyOf(); b[i] = (b[i].toInt() xor 1).toByte()
            assertNotEquals(h, ScreenFlow.hash(b), "byte $i")
        }
        assertNotEquals(ScreenFlow.hash(ByteArray(8)), ScreenFlow.hash(ByteArray(9)))
    }

    @Test fun ackMessage() {
        assertEquals("""{"session_id":"abc","seq":7}""", String(ScreenFlow.ackBody("abc", 7)))
        val a = ScreenFlow.parseAck(ScreenFlow.ackBody("ABC", 4_294_967_295L)); assertNotNull(a)
        assertEquals("abc", a.sessionId); assertEquals(4_294_967_295L, a.seq)
        assertNull(ScreenFlow.parseAck("""{"session_id":"x","seq":4294967296}""".toByteArray()))
        assertNull(ScreenFlow.parseAck("""{"session_id":"x","seq":-1}""".toByteArray()))
    }

    @Test fun messagesNegotiateAck() {
        val sid = "0b6c1f0e-8a3b-4a52-9d0e-3c1f5a7d2b11"
        val req = String(ScreenMessages.startRequest(sid, 1920, 1080, 30, true, true, screenAck = true))
        assertTrue(req.contains("\"screen_ack\":true"))
        assertFalse(String(ScreenMessages.startRequest("sid", 1920, 1080, 30, true)).contains("screen_ack"))
        assertFalse(String(ScreenMessages.accept("sid", 1, 2, 3, false)).contains("screen_ack"))
        assertTrue(String(ScreenMessages.accept("sid", 1, 2, 3, false, screenAck = true)).contains("\"screen_ack\":true"))
        val p = ScreenMessages.parseStartRequest(req.toByteArray())!!
        assertTrue(p.screenAck)
        val a = ScreenMessages.parseAccept(ScreenMessages.accept("sid", 1, 2, 3, false, screenAck = true))!!
        assertTrue(a.screenAck)
        assertFalse(ScreenMessages.parseAccept(ScreenMessages.accept("sid", 1, 2, 3, false))!!.screenAck)
    }
}
