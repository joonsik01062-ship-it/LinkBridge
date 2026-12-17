package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScreenPerfTest {
    private fun b(s: String) = s.toByteArray()

    @Test fun parsesCursorPongAndTiming() {
        val c = ScreenPerf.parseCursor(b("""{"session_id":"ABC","n":7,"x":70000,"y":20,"sh":1,"v":0,"t":123}"""))!!
        assertEquals("abc", c.sessionId); assertEquals(65535, c.x); assertEquals(20, c.y); assertEquals(1, c.shape); assertFalse(c.visible); assertEquals(7L, c.n)
        assertNull(ScreenPerf.parseCursor(b("""{"session_id":"a","x":1}""")))
        assertNull(ScreenPerf.parseCursor(b("not json")))
        val p = ScreenPerf.parsePong(b("""{"session_id":"s","c0":10,"s1":20,"s2":25}"""))!!
        assertEquals(25L, p.s2)
        val t = ScreenPerf.parseTiming(b("""{"session_id":"s","seq":3,"cap_us":2000,"enc_us":9000,"tx_us":777,"bytes":50000,"w":1920,"h":1080,"q":70}"""))!!
        assertEquals(9000L, t.encUs); assertEquals(1920, t.w)
        assertNull(ScreenPerf.parseTiming(b("""{"session_id":"s","seq":3}""")))
        assertNotNull(Json.parseObject(ScreenPerf.pingBody("s", 5)))
    }

    @Test fun clockOffsetExactOnSymmetricPath() {
        val cs = ScreenPerf.ClockSync()
        val off = 1_000_000L; val c0 = 10_000L
        val s1 = c0 + 5_000 + off; val s2 = s1 + 100; val c3 = c0 + 5_000 + 100 + 5_000
        assertTrue(cs.add(c0, s1, s2, c3))
        assertEquals(off to 10_000L, cs.best())
    }

    @Test fun clockPrefersMinRttAndRejectsBadSamples() {
        val cs = ScreenPerf.ClockSync()
        assertFalse(cs.ready())
        assertFalse(cs.add(100, 50, 40, 200)) // s2 < s1
        assertFalse(cs.add(100, 0, 0, 90)) // 음수 왕복
        assertTrue(cs.add(0, 30_500, 30_500, 40_000))
        assertTrue(cs.add(0, 1_500, 1_500, 2_000))
        assertEquals(500L to 2_000L, cs.best())
    }

    @Test fun statsAverageFpsAndOverlayText() {
        val st = ScreenPerf.Stats()
        for (i in 0 until 30) st.add(ScreenPerf.StageMs(2.0, 10.0, 5.0, 3.0, 1.0), 88_000, 1000L + i * 20L)
        val a = st.avgMs()
        assertEquals(21.0, a.total, 1e-9)
        assertEquals(30, st.fps(1000L + 29 * 20L))
        assertEquals(0, st.fps(5000))
        val line = ScreenPerf.overlayLine(a, 30, 88_000, "JPEG", "DXGI", true)
        assertEquals("지연 상태: 캡처 2 · 인코딩 10 · 전송 5 · 표시 4 · 합계 21 ms, 프레임 30 fps, 크기 86 KB · JPEG/DXGI", line)
        assertTrue(ScreenPerf.overlayLine(a, 30, 1024, "JPEG", "GDI", false).contains("전송 - "))
        assertTrue(ScreenPerf.overlayLine(null, 0, 0, "JPEG", "?", false).contains("측정 중"))
        assertTrue(ScreenPerf.overlayLine(a, 30, 1024, "JPEG", "GDI", true, timing = false).contains("캡처 - · 인코딩 - · 전송 - · 표시 4 · 합계 - ms"))
    }

    @Test fun cursorLocalTouchWinsThenHandsOverToRemote() {
        val cp = ScreenPerf.CursorPredictor()
        assertNull(cp.position(0))
        cp.onRemote(1, 1000, 1000, 1, true, 0)
        assertEquals(1000, cp.position(0)!!.x)
        // 터치: 노트북 소식을 기다리지 않고 바로 터치 위치
        cp.onLocal(30000, 20000, 10)
        var p = cp.position(11)!!
        assertEquals(30000, p.x); assertTrue(p.local); assertEquals(1, p.shape)
        // 뗀 뒤 HOLD 안에서는 터치 위치 유지
        cp.onLocalEnd(100)
        assertTrue(cp.position(200)!!.local)
        // 노트북 커서가 도착하면(가까움 + 새 소식) 노트북 쪽으로
        cp.onRemote(2, 30100, 20050, 0, true, 150)
        p = cp.position(160)!!
        assertFalse(p.local)
        // 오래 지나면 터치 위치를 놓는다
        val cp2 = ScreenPerf.CursorPredictor()
        cp2.onRemote(1, 5000, 5000, 0, true, 0)
        cp2.onLocal(100, 100, 10); cp2.onLocalEnd(20)
        assertTrue(cp2.position(200)!!.local)
        p = cp2.position(300)!!
        assertFalse(p.local); assertEquals(5000, p.x)
    }

    @Test fun cursorExtrapolatesWhileMovingButNotWhenStale() {
        val cp = ScreenPerf.CursorPredictor()
        cp.onRemote(1, 1000, 500, 0, true, 0)
        cp.onRemote(2, 1100, 500, 0, true, 10) // 10ms에 100: 10/ms
        // 방금 받음: LEAD(25ms)만큼 앞서 그림
        assertEquals(1100 + 250, cp.position(10)!!.x)
        // 오래 지나면(60ms 넘음) 외삽하지 않는다
        assertEquals(1100, cp.position(100)!!.x)
        // 가장자리에서 자른다
        cp.onRemote(3, 65500, 500, 0, true, 120)
        cp.onRemote(4, 65535, 500, 0, true, 130)
        assertEquals(65535, cp.position(130)!!.x)
    }

    @Test fun cursorIgnoresOldMessagesAndHidden() {
        val cp = ScreenPerf.CursorPredictor()
        cp.onRemote(5, 100, 100, 0, true, 0)
        cp.onRemote(4, 9000, 9000, 0, true, 1) // 늦게 온 옛 것
        assertEquals(100, cp.position(1)!!.x)
        cp.onRemote(6, 100, 100, 0, false, 100)
        assertFalse(cp.position(100)!!.visible)
    }

    @Test fun inputRttMeasuresFromSentToAckAndSmooths() {
        val r = ScreenPerf.InputRtt()
        assertNull(r.avgMs())
        r.sent(10, 1_000_000_000)
        r.sent(11, 1_010_000_000)
        r.onAck(0, 1_100_000_000) // 번호 없음: 무시
        assertNull(r.avgMs())
        r.onAck(12, 1_030_000_000) // 묶음 11까지 넣었다: 11이 20ms
        assertEquals(20.0, r.avgMs()!!, 0.001)
        r.onAck(11, 1_090_000_000) // 이미 지운 번호(10): 무시
        assertEquals(20.0, r.avgMs()!!, 0.001)
        r.sent(20, 2_000_000_000)
        r.onAck(21, 2_100_000_000) // 100ms -> 이동 평균 20 + 80/8 = 30
        assertEquals(30.0, r.avgMs()!!, 0.001)
        r.clear(); assertNull(r.avgMs())
    }

    @Test fun overlayShowsInputRoundTripOnlyWhenKnown() {
        val a = ScreenPerf.StageMs(1.0, 2.0, 3.0, 2.0, 2.0)
        assertTrue(!ScreenPerf.overlayLine(a, 30, 1024, "JPEG", "DXGI", true).contains("입력 왕복"))
        assertTrue(ScreenPerf.overlayLine(a, 30, 1024, "JPEG", "DXGI", true, inputRttMs = 17.4).contains("합계 10 ms · 입력 왕복 17 ms, 프레임 30 fps"))
    }

    @Test fun cursorMessageCarriesInputAckWhenPresent() {
        val sid = "0b6c1f0e-8a3b-4a52-9d0e-3c1f5a7d2b11"
        val c = ScreenPerf.parseCursor("""{"session_id":"$sid","n":5,"x":1,"y":2,"sh":0,"v":1,"t":9,"ia":42}""".toByteArray())!!
        assertEquals(42L, c.ia)
        assertEquals(0L, ScreenPerf.parseCursor("""{"session_id":"$sid","n":5,"x":1,"y":2}""".toByteArray())!!.ia)
    }
}
