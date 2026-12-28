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

    @Test fun cursorInterpolatesBetweenSamplesInsteadOfJumping() {
        val cp = ScreenPerf.CursorPredictor()
        val buf = ScreenPerf.CursorPredictor.BUFFER_MS.toLong()
        // 노트북 시각 없이(옛 노트북) 도착 시각으로: 10ms 간격 100씩.
        cp.onRemote(1, 1000, 500, 0, true, 0)
        cp.onRemote(2, 1100, 500, 0, true, 10)
        cp.onRemote(3, 1200, 500, 0, true, 20)
        // 화면 시각은 BUFFER 만큼 늦다: now=buf+5 이면 표본 시각 5 → 1050.
        assertEquals(1050, cp.position(buf + 5)!!.x)
        assertEquals(1100, cp.position(buf + 10)!!.x)
        assertEquals(1150, cp.position(buf + 15)!!.x)
        // 매끄럽게 단조 증가(순간이동 없음): 1ms 걸음마다 최대 10(=100/10ms)씩.
        var prev = cp.position(buf)!!.x
        for (t in buf + 1..buf + 20) { val x = cp.position(t)!!.x; assertTrue(x >= prev && x - prev <= 11); prev = x }
    }

    @Test fun cursorDoesNotOvershootWhenItStops() {
        val cp = ScreenPerf.CursorPredictor()
        cp.onRemote(1, 1000, 500, 0, true, 0)
        cp.onRemote(2, 1100, 500, 0, true, 10)
        cp.onRemote(3, 1200, 500, 0, true, 20) // 여기서 멎음
        // 표본이 끊기면 외삽은 한 걸음(6ms = 60)을 넘지 않고, 곧 마지막 위치로 돌아와 선다.
        var peak = 0
        for (t in 0L..200L) peak = maxOf(peak, cp.position(t)!!.x)
        assertTrue(peak <= 1200 + 60)
        assertEquals(1200, cp.position(200)!!.x)
        // 멎은 뒤 노트북이 알려 온 같은 위치 표본이 오면(주기 갱신) 그 위치로 수렴한다.
        cp.onRemote(4, 1200, 500, 0, true, 1000)
        assertEquals(1200, cp.position(1100)!!.x)
        assertFalse(cp.animating(1100))
    }

    @Test fun cursorAbsorbsArrivalJitterUsingLaptopTimestamps() {
        // 노트북은 8ms 간격으로 보냈는데 도착은 들쭉날쭉(+0, +9, +1, +12, +0): 보간 위치는 지터 없는 도착과 같아야 한다.
        val smooth = ScreenPerf.CursorPredictor(); val jitter = ScreenPerf.CursorPredictor()
        val jit = longArrayOf(0, 9, 1, 12, 0, 3, 8, 0)
        for (i in 0 until 8) {
            val tUs = (1_000_000L + i * 8_000L)
            smooth.onRemote(i + 1L, 1000 + i * 80, 0, 0, true, 100 + i * 8L, tUs)
            jitter.onRemote(i + 1L, 1000 + i * 80, 0, 0, true, 100 + i * 8L + jit[i], tUs)
        }
        // 지터 쪽이 모든 표본이 도착한 뒤(충분히 나중) 같은 노트북 시각을 그릴 때 같은 값이 나온다.
        // 가장 일찍 도착한 표본 기준으로 시간차를 잡으므로 두 쪽 모두 같은 시간축 위에 놓인다.
        val now = 100 + 7 * 8L + 40
        assertEquals(smooth.position(now)!!.x, jitter.position(now)!!.x)
    }

    @Test fun cursorKeepsAnimatingUntilItCatchesUp() {
        val cp = ScreenPerf.CursorPredictor()
        cp.onRemote(1, 0, 0, 0, true, 0)
        cp.onRemote(2, 100, 0, 0, true, 10)
        assertTrue(cp.animating(10))
        assertFalse(cp.animating(10 + 14 + 13))
    }

    @Test fun cursorIsClampedToTheScreen() {
        val cp = ScreenPerf.CursorPredictor()
        cp.onRemote(1, 65500, 500, 0, true, 0)
        cp.onRemote(2, 65535, 500, 0, true, 10)
        for (t in 0L..60L) assertTrue(cp.position(t)!!.x <= 65535)
    }

    @Test fun cursorIgnoresOldMessagesAndHidden() {
        val cp = ScreenPerf.CursorPredictor()
        cp.onRemote(5, 100, 100, 0, true, 0)
        cp.onRemote(4, 9000, 9000, 0, true, 1) // 늦게 온 옛 것
        assertEquals(100, cp.position(1)!!.x)
        // 조종도 움직임도 없었으면 숨기라는 말을 바로 따른다(동영상이 쉬는 커서를 숨기는 것).
        cp.onRemote(6, 100, 100, 0, false, 100)
        assertFalse(cp.position(100)!!.visible)
        assertEquals(0L, cp.hideInMs(100))
        // 옛 메시지의 자리는 '움직였다'로 치지 않는다.
        cp.onRemote(5, 9000, 9000, 0, false, 101)
        assertFalse(cp.position(101)!!.visible)
    }

    @Test fun hiddenIsIgnoredWhileTheUserSteersThenObeyed() {
        val wait = ScreenPerf.CursorPredictor.HIDE_AFTER_MS
        val steer = listOf<(ScreenPerf.CursorPredictor, Long) -> Unit>(
            { c, t -> c.onUserInput(t) }, // 상대 이동
            { c, t -> c.onLocal(100, 100, t - 5); c.onLocalEnd(t) }, // 손가락·펜
        )
        for (go in steer) {
            val cp = ScreenPerf.CursorPredictor()
            cp.onRemote(1, 100, 100, 0, false, 1_000)
            assertFalse(cp.position(1_000)!!.visible)
            go(cp, 2_000)
            cp.onRemote(2, 100, 100, 0, false, 2_010)
            assertTrue(cp.position(2_300)!!.visible)
            assertTrue(cp.position(2_000 + wait - 1)!!.visible)
            assertEquals(1L, cp.hideInMs(2_000 + wait - 1))
            assertFalse(cp.position(2_000 + wait)!!.visible)
        }
    }

    @Test fun hiddenIsIgnoredRightAfterTheReportedPositionMoved() {
        val wait = ScreenPerf.CursorPredictor.HIDE_AFTER_MS
        val cp = ScreenPerf.CursorPredictor()
        cp.onRemote(1, 100, 100, 0, false, 1_000)
        cp.onRemote(2, 200, 100, 0, false, 1_010)
        assertTrue(cp.position(1_100)!!.visible)
        // 같은 자리 소식이 되풀이돼도 시간은 다시 세지 않는다.
        for (i in 0..40L) cp.onRemote(3 + i, 200, 100, 0, false, 1_020 + i * 100)
        assertFalse(cp.position(1_010 + wait)!!.visible)
        // 새 세션은 앞 세션의 조종 시각을 물려받지 않는다.
        cp.onUserInput(9_000); cp.reset()
        cp.onRemote(1, 5, 5, 0, false, 9_010)
        assertFalse(cp.position(9_010)!!.visible)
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

    // ───── 재현: 노트북 커서가 움직이는데 폰 표시가 박힘(실기기 보고 3번째 단서) ─────

    /** 노트북은 세션마다 번호를 1부터 센다. 앞 세션 번호(3000)가 남아 있으면 새 세션의 커서 소식이 모두 '옛 메시지'로 버려져 옛 자리에 박힌다. */
    @Test fun newSessionRestartingNumberingIsNotDroppedAsOld() {
        val cp = ScreenPerf.CursorPredictor()
        for (i in 1..3000L) cp.onRemote(i, 1000, 1000, 0, true, i * 8, tUs = i * 8_000)
        // 같은 노트북 프로세스의 새 세션: 시각은 이어지고 번호만 1부터.
        cp.onRemote(1, 40000, 20000, 0, true, 30_000, tUs = 30_000_000)
        cp.onRemote(2, 41000, 20000, 0, true, 30_250, tUs = 30_250_000)
        assertEquals(41000, cp.position(31_000)!!.x)
    }

    @Test fun laptopRestartTimeAndNumberGoBackwardsStillFollows() {
        val cp = ScreenPerf.CursorPredictor()
        for (i in 1..50L) cp.onRemote(i, 1000, 1000, 0, true, 100_000 + i * 8, tUs = 600_000_000 + i * 8_000)
        cp.onRemote(1, 50000, 100, 0, true, 200_000, tUs = 1_000_000)
        assertEquals(50000, cp.position(201_000)!!.x)
    }

    @Test fun reorderedOldMessageWithOlderTimeIsStillDropped() {
        val cp = ScreenPerf.CursorPredictor()
        cp.onRemote(10, 100, 100, 0, true, 100, tUs = 100_000)
        cp.onRemote(9, 9000, 9000, 0, true, 101, tUs = 99_000)
        assertEquals(100, cp.position(500)!!.x)
    }

    @Test fun resetForgetsPreviousSessionCompletely() {
        val cp = ScreenPerf.CursorPredictor()
        cp.onRemote(500, 100, 100, 0, true, 0)
        cp.onLocal(7, 7, 10) // 손가락이 닿은 채 화면을 떠났다(UP 못 받음)
        cp.reset()
        assertNull(cp.position(20))
        cp.onRemote(1, 30000, 30000, 0, true, 30)
        val p = cp.position(40)!!
        assertEquals(30000, p.x); assertFalse(p.local)
    }

    /** 손가락 UP 을 놓쳐 touching 이 남아도 영영 로컬 위치에 박히지 않는다. */
    @Test fun missedFingerUpDoesNotPinTheCursorForever() {
        val cp = ScreenPerf.CursorPredictor()
        cp.onRemote(1, 30000, 30000, 0, true, 0)
        cp.onLocal(100, 100, 10)
        assertTrue(cp.position(500)!!.local)
        val p = cp.position(10 + ScreenPerf.CursorPredictor.TOUCH_STALE_MS + 1)!!
        assertFalse(p.local); assertEquals(30000, p.x)
        assertFalse(cp.animating(10 + ScreenPerf.CursorPredictor.TOUCH_STALE_MS - 1))
    }

    /** 기각 기록: 손가락을 뗀 뒤 노트북 커서가 멀리 있어도 HOLD_MS 뒤에는 노트북 쪽으로 넘어간다(영구 고정 아님). */
    @Test fun afterReleaseFarRemoteCursorTakesOverAfterHold() {
        val cp = ScreenPerf.CursorPredictor()
        cp.onRemote(1, 60000, 60000, 0, true, 0)
        cp.onLocal(100, 100, 10); cp.onLocalEnd(20)
        assertTrue(cp.position(100)!!.local)
        assertFalse(cp.position(20 + ScreenPerf.CursorPredictor.HOLD_MS + 1)!!.local)
    }

    /** 하트비트(같은 위치 반복)만 와도 표시가 계속 최신 위치이며, 한 번 못 받은 뒤 늦게 와도 새 위치로 간다. */
    @Test fun heartbeatSamplesAfterALongSilenceMoveTheCursor() {
        val cp = ScreenPerf.CursorPredictor()
        cp.onRemote(1, 1000, 1000, 0, true, 0, tUs = 0 + 1_000)
        cp.onRemote(2, 52000, 3000, 0, true, 20_000, tUs = 20_000_000)
        assertEquals(52000, cp.position(20_100)!!.x)
        cp.onRemote(3, 52000, 3000, 0, true, 20_250, tUs = 20_250_000)
        assertEquals(52000, cp.position(21_000)!!.x)
    }

    @Test fun cursorWatchPokesOnlyAfterSilenceAndRateLimited() {
        val w = ScreenPerf.CursorWatch
        val never = Long.MIN_VALUE / 2
        assertFalse(w.shouldPoke(1_000, 900, 0, never))
        assertTrue(w.shouldPoke(2_500, 900, 0, never))
        assertFalse(w.shouldPoke(2_600, 900, 0, 2_000)) // 방금 요청했다
        assertTrue(w.shouldPoke(3_100, 900, 0, 2_000))
        // 한 번도 못 받았으면 세션을 받아들인 때부터 센다
        assertFalse(w.shouldPoke(1_000, 0, 500, never))
        assertTrue(w.shouldPoke(2_100, 0, 500, never))
    }

    /** 호스트(Rust screen_perf::cursor_json)가 실제로 만드는 줄과 필드 이름·단위(0..65535)·값이 같은지 교차 확인(Rust 쪽 시험에 같은 줄이 있다). */
    @Test fun parsesExactlyWhatTheHostEmits() {
        val line = """{"session_id":"0b6c1f0e-8a3b-4a52-9d0e-3c1f5a7d2b11","n":7,"x":65535,"y":0,"sh":2,"v":1,"t":123456,"ia":3}"""
        val c = ScreenPerf.parseCursor(line.toByteArray())!!
        assertEquals(7L, c.n); assertEquals(65535, c.x); assertEquals(0, c.y); assertEquals(2, c.shape)
        assertTrue(c.visible); assertEquals(123456L, c.tUs); assertEquals(3L, c.ia)
    }

    @Test fun cursorBlockedFieldIsOptionalAndOnlyKnownValuesPass() {
        val sid = "0b6c1f0e-8a3b-4a52-9d0e-3c1f5a7d2b11"
        fun p(extra: String) = ScreenPerf.parseCursor("""{"session_id":"$sid","n":5,"x":1,"y":2$extra}""".toByteArray())!!
        assertNull(p("").blocked)
        assertEquals("elevated", p(""","blocked":"elevated"""").blocked)
        assertEquals("failed", p(""","blocked":"failed"""").blocked)
        assertEquals("ahnlab", p(""","blocked":"ahnlab"""").blocked)
        assertTrue(ScreenPerf.BlockNotice.message("ahnlab")!!.contains("AhnLab Safe Transaction"))
        assertNull(p(""","blocked":"something_new"""").blocked)
        assertNull(p(""","blocked":5""").blocked)
    }

    @Test fun blockNoticeTextsAndThirtySecondThrottlePerReason() {
        assertTrue(ScreenPerf.BlockNotice.message("elevated")!!.contains("관리자 권한"))
        assertFalse(ScreenPerf.BlockNotice.message("elevated")!!.contains("관리자로 실행"))
        assertTrue(ScreenPerf.BlockNotice.message("failed")!!.contains("잠금 해제"))
        assertNull(ScreenPerf.BlockNotice.message("x"))
        val t = ScreenPerf.BlockThrottle()
        assertFalse(t.shouldShow(null, 0))
        assertFalse(t.shouldShow("weird", 0))
        assertTrue(t.shouldShow("elevated", 1_000))
        assertFalse(t.shouldShow("elevated", 20_000))
        assertTrue(t.shouldShow("failed", 20_000), "다른 이유는 따로 센다")
        assertTrue(t.shouldShow("elevated", 31_000))
        assertFalse(t.shouldShow("elevated", 40_000))
        t.reset()
        assertTrue(t.shouldShow("elevated", 40_001))
    }
}
