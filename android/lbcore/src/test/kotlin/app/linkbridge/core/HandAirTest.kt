package app.linkbridge.core

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 합성 랜드마크로 허공 포인터(떨림 제거·집게 히스테리시스·안전 해제·제스처 판정)를 확인한다. 카메라·모델은 쓰지 않는다. */
class HandAirTest {
    // 손목 (0.5,0.8), 중지 뿌리 (0.5,0.6) → 손 크기 0.2. 검지 끝 (0.44,0.44).
    private fun hand(
        index: Boolean, middle: Boolean, ring: Boolean, pinky: Boolean,
        thumbTip: HandPt = HandPt(0.48f, 0.66f), dx: Float = 0f, dy: Float = 0f,
    ): List<HandPt> {
        val p = ArrayList<HandPt>()
        p += HandPt(0.5f, 0.8f)
        p += HandPt(0.44f, 0.76f); p += HandPt(0.42f, 0.70f); p += HandPt(0.45f, 0.67f); p += thumbTip
        val xs = listOf(0.44f, 0.5f, 0.56f, 0.61f)
        val ext = listOf(index, middle, ring, pinky)
        for (i in 0 until 4) {
            val x = xs[i]
            p += HandPt(x, 0.60f)
            if (ext[i]) { p += HandPt(x, 0.53f); p += HandPt(x, 0.48f); p += HandPt(x, 0.44f) }
            else { p += HandPt(x, 0.53f); p += HandPt(x, 0.58f); p += HandPt(x, 0.64f) }
        }
        return p.map { HandPt(it.x + dx, it.y + dy) }
    }
    private fun point(dx: Float = 0f, dy: Float = 0f) = hand(true, false, false, false, HandPt(0.40f, 0.66f), dx, dy)
    private fun fist(dx: Float = 0f, dy: Float = 0f) = hand(false, false, false, false, HandPt(0.48f, 0.66f), dx, dy)
    private fun open(dx: Float = 0f, dy: Float = 0f) = hand(true, true, true, true, HandPt(0.29f, 0.63f), dx, dy)
    /** 엄지 끝을 검지 끝(0.44,0.44) 옆 [gap](손 크기 단위)에 둔 집게. */
    private fun pinchI(gap: Float, dx: Float = 0f, dy: Float = 0f) = hand(true, false, false, false, HandPt(0.44f - gap * 0.2f, 0.44f), dx, dy)
    /** 엄지 끝을 중지 끝(0.5,0.44) 옆에 둔 엄지-중지(검지는 접음). */
    private fun pinchM(gap: Float) = hand(false, true, false, false, HandPt(0.5f + gap * 0.2f, 0.44f))

    private class Run(val e: AirEngine = AirEngine(3)) {
        var t = 1000L
        val all = ArrayList<AirOut>()
        fun step(h: List<List<HandPt>>, ms: Long = 33): List<AirOut> { t += ms; return e.feed(t, h).also { all += it } }
        fun hold(h: List<HandPt>?, frames: Int, f: ((Int) -> List<HandPt>)? = null) { for (i in 0 until frames) step(listOfNotNull(f?.invoke(i) ?: h)) }
        fun count(pred: (AirOut) -> Boolean) = all.count(pred)
    }

    @Test fun oneEuroKillsJitterButFollowsMotion() {
        val f = OneEuro()
        var t = 0f; var lastJ = 0f
        // 떨림: ±0.003 교대. 필터 뒤 변동폭은 입력보다 훨씬 작아야 한다.
        var mn = 1f; var mx = -1f
        for (i in 0 until 90) { t += 1f / 30f; val y = f.filter(t, 0.5f + (if (i % 2 == 0) 0.003f else -0.003f)); if (i > 30) { mn = minOf(mn, y); mx = maxOf(mx, y) }; lastJ = y }
        assertTrue(mx - mn < 0.002f, "떨림이 남음: ${mx - mn}")
        // 실제 움직임(초당 0.6)은 거의 지연 없이 따라간다.
        val g = OneEuro(); var yy = 0f; var tt = 0f
        for (i in 0 until 30) { tt += 1f / 30f; yy = g.filter(tt, 0.5f + 0.6f * tt) }
        assertTrue(abs(yy - (0.5f + 0.6f * tt)) < 0.04f)
    }

    @Test fun stationaryPointingWithJitterMovesAlmostNothing() {
        val r = Run()
        r.hold(null, 90) { i -> point(dx = if (i % 2 == 0) 0.002f else -0.002f, dy = if (i % 3 == 0) 0.002f else -0.001f) }
        val mv = r.all.filterIsInstance<AirOut.Move>()
        val total = mv.sumOf { abs(it.dx) + abs(it.dy) }
        assertTrue(total <= 8, "정지 중 떨림이 포인터를 움직임: $total px")
    }

    @Test fun pointingMovesCursorMirroredAndScalesWithSensitivity() {
        fun run(sens: Int): Int {
            val r = Run(AirEngine(sens))
            r.hold(null, 60) { i -> point(dx = -0.004f * i) } // 영상에서 왼쪽 = 사용자 오른쪽(거울) → 노트북 +x
            return r.all.filterIsInstance<AirOut.Move>().sumOf { it.dx }
        }
        val lo = run(1); val hi = run(5)
        assertTrue(lo > 100, "오른쪽으로 움직여야 함: $lo")
        assertTrue(hi > lo * 1.8, "감도 5 가 1 보다 훨씬 커야 함: $lo / $hi")
    }

    @Test fun handOutsideFrameFreezesPointerAndRebases() {
        val r = Run()
        r.hold(point(), 8)
        // 검지 끝이 프레임 가장자리 밖(x<0.015): 이동 없음
        val before = r.all.size
        r.hold(null, 20) { i -> point(dx = -0.45f - 0.001f * i) } // 검지 끝 x ≈ -0.01
        assertEquals(0, r.all.drop(before).count { it is AirOut.Move }, "프레임 밖인데 움직임")
        // 돌아와도 처음 한 프레임은 기준만 잡아 큰 점프가 없어야 한다.
        val back = r.step(listOf(point()))
        assertTrue(back.filterIsInstance<AirOut.Move>().isEmpty())
    }

    @Test fun pinchHysteresisDoesNotFlickerBetweenThresholds() {
        val e = AirEngine(3)
        val on = e.cfg.pinchOn; val off = e.cfg.pinchOff
        val mid = (on + off) / 2
        // 문턱 사이에서 시작하면 집기로 들어가지 않는다.
        var r = Run(AirEngine(3)); r.hold(pinchI(mid), 10)
        assertEquals(0, r.count { it is AirOut.Button })
        assertFalse(r.e.mode == AirMode.PINCH)
        // 한 번 집은 뒤에는 문턱 사이로 벌어져도 유지, off 를 넘어야 놓는다 → 클릭 정확히 1번.
        r = Run(AirEngine(3))
        r.hold(pinchI(on * 0.5f), 4); r.hold(pinchI(mid), 6); assertEquals(AirMode.PINCH, r.e.mode)
        r.hold(pinchI(off + 0.1f), 6)
        assertEquals(1, r.count { it == AirOut.Button('l', "click") })
        assertEquals(0, r.count { it == AirOut.Button('l', "down") })
    }

    @Test fun shortPinchIsExactlyOneClickAndNoMoveBeforeDrag() {
        val r = Run()
        r.hold(point(), 8)
        val n0 = r.all.size
        r.hold(null, 10) { pinchI(0.1f) }
        r.hold(point(), 6)
        val seg = r.all.drop(n0)
        assertEquals(1, seg.count { it == AirOut.Button('l', "click") })
        assertEquals(0, seg.count { it is AirOut.Move }, "클릭하다 포인터가 흔들림")
    }

    @Test fun pinchAndMoveIsDragWithDownMoveUp() {
        val r = Run()
        r.hold(null, 6) { pinchI(0.1f) }
        r.hold(null, 30) { i -> pinchI(0.1f, dx = -0.01f * i) }
        assertEquals(1, r.count { it == AirOut.Button('l', "down") })
        assertTrue(r.all.filterIsInstance<AirOut.Move>().sumOf { it.dx } > 50)
        r.hold(point(-0.3f), 6) // 놓음
        assertEquals(1, r.count { it == AirOut.Button('l', "up") })
        assertEquals(0, r.count { it == AirOut.Button('l', "click") })
        assertFalse(r.e.buttonDown)
    }

    @Test fun handVanishingReleasesPressedButton() {
        val r = Run()
        r.hold(null, 6) { pinchI(0.1f) }
        r.hold(null, 20) { i -> pinchI(0.1f, dx = -0.01f * i) }
        assertTrue(r.e.buttonDown)
        // 손이 사라짐: 0.15초 안에 Up 이 정확히 한 번
        var up = 0
        for (i in 0 until 10) up += r.step(emptyList()).count { it == AirOut.Button('l', "up") }
        assertEquals(1, up); assertFalse(r.e.buttonDown)
    }

    @Test fun watchdogReleasesAfterOneSecondWithoutFrames() {
        val r = Run()
        r.hold(null, 6) { pinchI(0.1f) }
        r.hold(null, 20) { i -> pinchI(0.1f, dx = -0.01f * i) }
        assertTrue(r.e.buttonDown)
        assertTrue(r.e.tick(r.t + 500).isEmpty(), "0.5초는 아직")
        val o = r.e.tick(r.t + 1000)
        assertEquals(listOf<AirOut>(AirOut.Button('l', "up")), o)
        assertTrue(r.e.tick(r.t + 3000).isEmpty(), "한 번만")
    }

    @Test fun releaseOnStopReleasesButton() {
        val r = Run()
        r.hold(null, 6) { pinchI(0.1f) }
        r.hold(null, 20) { i -> pinchI(0.1f, dx = -0.01f * i) }
        assertEquals(listOf<AirOut>(AirOut.Button('l', "up")), r.e.release())
        assertTrue(r.e.release().isEmpty())
    }

    @Test fun thumbMiddleIsOneRightClick() {
        val r = Run()
        r.hold(null, 12) { pinchM(0.1f) }
        assertEquals(1, r.count { it == AirOut.Button('r', "click") })
        assertEquals(0, r.count { it.let { o -> o is AirOut.Button && o.b == 'l' } })
        r.hold(open(), 6); r.hold(null, 12) { pinchM(0.1f) }
        assertEquals(2, r.count { it == AirOut.Button('r', "click") })
    }

    @Test fun fistMovingDownScrollsAndMovingUpReverses() {
        var r = Run()
        r.hold(null, 40) { i -> fist(dy = 0.004f * i) }
        val down = r.all.filterIsInstance<AirOut.Scroll>().sumOf { it.dy }
        assertTrue(down > 5, "주먹을 내리면 스크롤: $down")
        assertEquals(0, r.all.count { it is AirOut.Move })
        r = Run(); r.hold(null, 40) { i -> fist(dy = -0.004f * i + 0.2f) }
        assertTrue(r.all.filterIsInstance<AirOut.Scroll>().sumOf { it.dy } < -5)
    }

    @Test fun twoHandsSpreadZoomsInAndTogetherZoomsOut() {
        val r = Run()
        // 두 손 거리: 0.3 → 0.6 (확대), 그 뒤 0.6 → 0.25 (축소)
        for (i in 0 until 60) r.step(listOf(open(dx = -0.15f - 0.005f * i), open(dx = 0.15f + 0.005f * i)))
        val ins = r.all.filterIsInstance<AirOut.Key>().filter { it.key == FtAction.ZOOM_IN.key }
        assertTrue(ins.isNotEmpty(), "확대 키가 나와야 함")
        assertTrue(ins.size <= 6)
        for (i in 0 until 60) r.step(listOf(open(dx = -0.45f + 0.005f * i), open(dx = 0.45f - 0.005f * i)))
        assertTrue(r.all.filterIsInstance<AirOut.Key>().any { it.key == FtAction.ZOOM_OUT.key })
        assertTrue(r.all.filterIsInstance<AirOut.Key>().none { FtKeyRule.blocked(it.key) })
        assertEquals(AirMode.ZOOM, r.e.mode)
    }

    @Test fun twoHandsDuringDragReleasesButton() {
        val r = Run()
        r.hold(null, 6) { pinchI(0.1f) }
        r.hold(null, 20) { i -> pinchI(0.1f, dx = -0.01f * i) }
        assertTrue(r.e.buttonDown)
        r.step(listOf(pinchI(0.1f), open(dx = 0.3f)))
        assertFalse(r.e.buttonDown)
        assertEquals(1, r.count { it == AirOut.Button('l', "up") })
    }

    @Test fun openPalmHeldTogglesPauseAndPausedSendsNothing() {
        val r = Run()
        r.hold(open(), 10); assertEquals(0, r.count { it is AirOut.Paused })
        r.hold(open(), 20)
        assertEquals(listOf(true), r.all.filterIsInstance<AirOut.Paused>().map { it.paused })
        assertEquals(AirMode.PAUSED, r.e.mode)
        val n = r.all.size
        r.hold(null, 30) { i -> point(dx = -0.01f * i) }
        r.hold(null, 8) { pinchI(0.1f) }; r.hold(point(), 6)
        assertTrue(r.all.drop(n).isEmpty(), "일시정지 중에는 아무것도 안 나감")
        r.hold(open(), 30)
        assertEquals(listOf(true, false), r.all.filterIsInstance<AirOut.Paused>().map { it.paused })
    }

    @Test fun pausingWhileDraggingReleasesButton() {
        val r = Run()
        r.hold(null, 6) { pinchI(0.1f) }
        r.hold(null, 20) { i -> pinchI(0.1f, dx = -0.01f * i) }
        assertTrue(r.e.buttonDown)
        r.hold(open(), 30)
        assertFalse(r.e.buttonDown)
        assertEquals(1, r.count { it == AirOut.Button('l', "up") })
    }

    @Test fun fastPalmSwipeIsBackOrForward() {
        val r = Run()
        r.hold(null, 14) { i -> open(dx = 0.03f * i - 0.2f) } // 영상에서 오른쪽 = 사용자 왼쪽(거울)
        assertTrue(r.all.filterIsInstance<AirOut.Swipe>().size == 1, "휘두르기 한 번")
        assertEquals(0, r.all.count { it is AirOut.Paused })
    }

    @Test fun smallOrMalformedHandsAreIgnored() {
        val r = Run()
        r.step(listOf(List(21) { HandPt(0.5f, 0.5f) }))
        r.step(listOf(listOf(HandPt(0.1f, 0.1f))))
        assertTrue(r.all.isEmpty())
    }

    @Test fun airMapUsesOnlyExistingInputEventsAndRespectsKeyRule() {
        val ks = listOf(
            AirMap.events(AirOut.Move(3, -2)), AirMap.events(AirOut.Scroll(2)), AirMap.events(AirOut.Button('l', "click")),
            AirMap.events(AirOut.Button('r', "click")), AirMap.events(AirOut.Key(FtAction.ZOOM_IN.key, "확대")),
        ).flatten().map { (it.map["k"] as Json.Str).v }
        assertEquals(listOf("rel", "scroll", "btn", "btn", "key"), ks)
        assertTrue(AirMap.events(AirOut.Key(FtKey("d", listOf("meta")), "x")).isEmpty())
        assertTrue(AirMap.events(AirOut.Swipe(FtDir.LEFT)).isEmpty())
    }

    // ── 편안함 설계 ──
    @Test fun defaultPinchIsGenerousAndLightTouchCounts() {
        val e = AirEngine(3)
        assertTrue(e.cfg.pinchOn >= 0.30f && e.cfg.pinchOff - e.cfg.pinchOn >= 0.15f)
        val r = Run(); r.hold(point(), 6); r.hold(null, 8) { pinchI(0.27f) } // 손 크기의 27% 떨어져 '살짝' 닿음
        r.hold(point(), 6)
        assertEquals(1, r.count { it == AirOut.Button('l', "click") })
        // 집게 설정 1(깐깐)에서는 같은 자세가 집기로 안 잡힌다
        val s = Run(AirEngine(3).also { it.configure(3, 1, 3, true, true) }); s.hold(point(), 6); s.hold(null, 8) { pinchI(0.27f) }; s.hold(point(), 6)
        assertEquals(0, s.count { it is AirOut.Button })
    }

    @Test fun holdingStillLatchesDragAndSecondPinchReleasesWithoutClick() {
        val r = Run()
        r.hold(point(), 6)
        r.hold(null, 22) { pinchI(0.1f) }                // 0.7초쯤 가만히 집음 → 고정(누름)
        assertEquals(1, r.count { it == AirOut.Button('l', "down") })
        r.hold(point(), 6)                                // 놓아도 버튼은 눌린 채
        assertTrue(r.e.buttonDown); assertEquals(0, r.count { it == AirOut.Button('l', "up") })
        assertEquals(AirMode.LATCH, r.e.mode)
        r.hold(null, 30) { i -> point(dx = -0.006f * i) } // 가리켜 움직이면 끌려감
        assertTrue(r.all.filterIsInstance<AirOut.Move>().sumOf { it.dx } > 40)
        r.hold(null, 8) { pinchI(0.1f) }                  // 다시 집으면 놓기
        assertEquals(1, r.count { it == AirOut.Button('l', "up") }); assertFalse(r.e.buttonDown)
        r.hold(point(-0.2f), 6)
        assertEquals(0, r.count { it == AirOut.Button('l', "click") }, "놓기 집게가 클릭으로 새면 안 됨")
    }

    @Test fun latchedButtonIsReleasedWhenHandVanishesOrWatchdog() {
        val r = Run(); r.hold(null, 22) { pinchI(0.1f) }; r.hold(point(), 6)
        assertTrue(r.e.buttonDown)
        var up = 0; for (i in 0 until 8) up += r.step(emptyList()).count { it == AirOut.Button('l', "up") }
        assertEquals(1, up)
        val w = Run(); w.hold(null, 22) { pinchI(0.1f) }; w.hold(point(), 6); assertTrue(w.e.buttonDown)
        assertEquals(listOf<AirOut>(AirOut.Button('l', "up")), w.e.tick(w.t + 1000))
    }

    @Test fun latchOffGivesPlainHoldDown() {
        val r = Run(AirEngine(3).also { it.configure(3, 3, 3, false, true) })
        r.hold(null, 28) { pinchI(0.1f) }
        assertTrue(r.e.buttonDown)
        r.hold(point(), 6)
        assertFalse(r.e.buttonDown); assertEquals(1, r.count { it == AirOut.Button('l', "up") })
    }

    @Test fun stillHandAutoRestsAfterTwoSecondsAndWakesOnBigMove() {
        val r = Run()
        r.hold(point(), 50)                                  // 1.65초: 아직
        assertEquals(0, r.count { it is AirOut.Paused })
        r.hold(point(), 25)                                  // 2초 넘김
        assertEquals(listOf(true), r.all.filterIsInstance<AirOut.Paused>().map { it.paused })
        assertEquals(AirMode.REST, r.e.mode)
        val n = r.all.size
        r.hold(null, 10) { i -> point(dx = -0.002f * i) }    // 작은 움직임은 계속 쉬는 중
        assertTrue(r.all.drop(n).isEmpty())
        r.hold(null, 12) { i -> point(dx = -0.02f * i) }     // 크게 움직이면 다시 시작
        assertEquals(listOf(true, false), r.all.filterIsInstance<AirOut.Paused>().map { it.paused })
        assertTrue(r.all.filterIsInstance<AirOut.Move>().isNotEmpty())
    }

    @Test fun autoRestOffAndNeverWhileButtonHeld() {
        val off = Run(AirEngine(3).also { it.configure(3, 3, 3, true, false) }); off.hold(point(), 120)
        assertEquals(0, off.count { it is AirOut.Paused })
        val held = Run(); held.hold(null, 100) { i -> pinchI(0.1f, dx = -0.0f) } // 100프레임 집고 있어도(고정됨) 쉬는 중으로 안 바뀜
        assertEquals(0, held.count { it is AirOut.Paused })
    }

    @Test fun wideAreaTracksHandAtFrameEdgeButNarrowDoesNot() {
        fun moves(area: Int): Int {
            val r = Run(AirEngine(3).also { it.configure(3, 3, area, true, false) })
            // 검지 끝을 아래쪽 가장자리(y≈0.97)에서 좌우로 움직임(팔을 들지 않은 자세)
            r.hold(null, 40) { i -> point(dy = 0.97f - 0.44f, dx = -0.004f * i) }
            return r.all.filterIsInstance<AirOut.Move>().sumOf { abs(it.dx) }
        }
        assertTrue(moves(3) > 20, "넓은 영역은 가장자리에서도 움직여야 함")
        assertEquals(0, moves(1))
    }

    @Test fun calibrationPicksPinchLevelFromComfortablePinch() {
        assertEquals(3, AirCalib.pinchLevelFor(emptyList()))
        // 아주 꼭 집는 사람(0.08)도 되고, 느슨하게 집는 사람(0.28)은 더 넉넉한 단계가 나온다
        val tight = AirCalib.pinchLevelFor(List(40) { 0.08f + (it % 5) * 0.005f })
        val loose = AirCalib.pinchLevelFor(List(40) { 0.28f + (it % 5) * 0.005f })
        assertTrue(tight <= 2, "tight=$tight"); assertTrue(loose >= 4, "loose=$loose")
    }
}
