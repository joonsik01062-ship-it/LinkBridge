package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WakeTest {
    private val mac = byteArrayOf(0x01, 0x23, 0x45, 0x67, 0x89.toByte(), 0xAB.toByte())

    @Test fun magicPacketBytes() {
        val p = Wake.magicPacket(mac)
        assertEquals(102, p.size)
        for (i in 0 until 6) assertEquals(0xFF.toByte(), p[i])
        for (i in 0 until 16) assertContentEquals(mac, p.copyOfRange(6 + i * 6, 12 + i * 6))
    }

    @Test fun macParse() {
        assertContentEquals(mac, Wake.parseMac("01:23:45:67:89:ab"))
        assertContentEquals(mac, Wake.parseMac("01-23-45-67-89-AB"))
        assertContentEquals(mac, Wake.parseMac("0123456789AB"))
        assertEquals("01:23:45:67:89:AB", Wake.formatMac(mac))
        for (bad in listOf("", "00:00:00:00:00:00", "FF:FF:FF:FF:FF:FF", "01:23:45:67:89", "01:23:45:67:89:ZZ", "01:23-45:67:89:AB")) assertNull(Wake.parseMac(bad), bad)
    }

    @Test fun broadcast() {
        assertContentEquals(byteArrayOf(192.toByte(), 168.toByte(), 0, 255.toByte()), Wake.directedBroadcast(byteArrayOf(192.toByte(), 168.toByte(), 0, 7), 24))
        assertContentEquals(byteArrayOf(10, 0, 3, 255.toByte()), Wake.directedBroadcast(byteArrayOf(10, 0, 2, 9), 22))
        assertNull(Wake.directedBroadcast(byteArrayOf(10, 0, 0, 1), 32))
        assertNull(Wake.directedBroadcast(byteArrayOf(10, 0, 0), 24))
    }

    @Test fun stateParse() {
        val ok = Wake.parseState("""{"standby":true,"mode":"standby","wol_mac":"01:23:45:67:89:AB"}""".toByteArray())
        assertNotNull(ok); assertTrue(ok.standby); assertEquals("standby", ok.mode); assertContentEquals(mac, ok.mac)
        assertNull(Wake.parseState("""{"standby":true,"mode":"x"}""".toByteArray()))
        assertNull(Wake.parseState("not json".toByteArray()))
        assertNull(Wake.parseState("""{"standby":false,"mode":"off","wol_mac":"zz"}""".toByteArray())!!.mac)
        assertEquals("""{"cmd":"query"}""", String(Wake.queryBody()))
    }

    // ── 상태기계 ──
    private fun m() = WakeMachine()

    @Test fun connectsDuringDirectPhase() {
        val w = m()
        assertEquals(listOf(WakeMachine.Action.ReconnectNow), w.start(0, wifi = true, macKnown = true))
        assertTrue(w.tick(1_000, false, true).isEmpty())
        w.tick(2_000, true, true)
        assertEquals(WakeMachine.Phase.CONNECTED, w.phase)
        assertEquals("연결됐어요", w.text())
    }

    @Test fun retriesEveryFourSeconds() {
        val w = m(); w.start(0, true, true)
        assertTrue(w.tick(3_999, false, true).isEmpty())
        assertEquals(listOf(WakeMachine.Action.ReconnectNow), w.tick(4_000, false, true))
    }

    @Test fun noMacFailsAfterDirectTimeout() {
        val w = m(); w.start(0, true, false)
        w.tick(7_999, false, true)
        assertEquals(WakeMachine.Phase.CONNECTING, w.phase)
        w.tick(8_000, false, true)
        assertEquals(WakeMachine.Phase.FAILED, w.phase); assertEquals(WakeMachine.Reason.NO_MAC, w.reason)
        assertTrue(w.text().startsWith("깨우지 못했어요"))
    }

    @Test fun wolThenTimeout() {
        val w = m(); w.start(0, true, true)
        val a = w.tick(8_000, false, true)
        assertEquals(WakeMachine.Phase.WAKING, w.phase)
        assertTrue(WakeMachine.Action.SendWol in a)
        assertEquals("노트북 깨우는 중…", w.text())
        assertTrue(WakeMachine.Action.SendWol in w.tick(13_000, false, true)) // WOL +5초
        assertTrue(WakeMachine.Action.SendWol in w.tick(23_000, false, true)) // WOL +15초
        assertTrue(WakeMachine.Action.SendWol !in w.tick(40_000, false, true)) // 더 보내지 않는다(총 3번)
        w.tick(8_000 + 60_000, false, true)
        assertEquals(WakeMachine.Phase.FAILED, w.phase); assertEquals(WakeMachine.Reason.WOL_NO_ANSWER, w.reason)
    }

    @Test fun wakesUpAfterWol() {
        val w = m(); w.start(0, true, true); w.tick(8_000, false, true)
        w.tick(30_000, true, true)
        assertEquals(WakeMachine.Phase.CONNECTED, w.phase)
    }

    @Test fun noWifiFailsImmediatelyAndMidway() {
        val w = m(); w.start(0, false, true)
        assertEquals(WakeMachine.Reason.NOT_ON_WIFI, w.reason)
        w.reset(); w.start(10, true, true); w.tick(500, false, false)
        assertEquals(WakeMachine.Reason.NOT_ON_WIFI, w.reason)
    }

    @Test fun cancelAndRestart() {
        val w = m(); w.start(0, true, true); w.cancel()
        assertEquals(WakeMachine.Reason.CANCELLED, w.reason)
        assertTrue(w.start(100, true, true).isNotEmpty())
        assertEquals(WakeMachine.Phase.CONNECTING, w.phase)
        assertTrue(w.start(200, true, true).isEmpty()) // 진행 중 중복 시작은 무시
    }
}
