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
    /** 브이(검지+중지). */
    private fun vee(dx: Float = 0f, dy: Float = 0f) = hand(true, true, false, false, HandPt(0.48f, 0.66f), dx, dy)
    /** 엄지 끝을 검지 끝(0.44,0.44) 옆 [gap](손 크기 단위)에 둔 집게. */
    private fun pinchI(gap: Float, dx: Float = 0f, dy: Float = 0f) = hand(true, false, false, false, HandPt(0.44f - gap * 0.2f, 0.44f), dx, dy)
    /** 엄지 끝을 중지 끝(0.5,0.44) 옆에 둔 엄지-중지(검지는 접음). */
    private fun pinchM(gap: Float) = hand(false, true, false, false, HandPt(0.5f + gap * 0.2f, 0.44f))

    private class Run(val e: AirEngine = AirEngine(3)) {
        var t = 1000L
        val all = ArrayList<AirOut>()
        fun send(f: HandFrame?, ms: Long = 33): List<AirOut> { t += ms; return e.feed(t, f).also { all += it } }
        fun step(h: List<HandPt>?, ms: Long = 33) = send(h?.let { HandFrame(it) }, ms)
        fun hold(h: List<HandPt>?, frames: Int, f: ((Int) -> List<HandPt>)? = null) { for (i in 0 until frames) step(f?.invoke(i) ?: h) }
        fun count(pred: (AirOut) -> Boolean) = all.count(pred)
        fun moves() = all.filterIsInstance<AirOut.Move>()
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

    // ── 손이 없거나 못 믿으면 커서는 절대 안 움직인다 ──
    @Test fun noHandMeansZeroOutput() {
        val r = Run()
        r.hold(null, 100)
        assertTrue(r.all.isEmpty()); assertEquals(AirMode.NO_HAND, r.e.mode); assertEquals("손 안 보임", r.e.mode.label)
    }

    @Test fun lowConfidenceTooSmallOrMalformedHandNeverMoves() {
        val r = Run()
        for (i in 0 until 40) r.send(HandFrame(point(dx = -0.01f * i), score = 0.4f))
        assertEquals(AirMode.UNSURE, r.e.mode)
        for (i in 0 until 40) r.send(HandFrame(point(dx = -0.01f * i).map { HandPt(0.5f + (it.x - 0.5f) * 0.2f, 0.5f + (it.y - 0.5f) * 0.2f) }))
        assertEquals(AirMode.TOO_FAR, r.e.mode)
        r.step(listOf(HandPt(0.1f, 0.1f)))
        assertTrue(r.all.isEmpty())
    }

    @Test fun reappearingElsewhereDoesNotJump() {
        for (gapFrames in listOf(1, 3, 30)) {
            val r = Run()
            r.hold(point(), 10)
            r.hold(null, gapFrames)
            val n = r.all.size
            r.hold(point(-0.2f, -0.1f), 8) // 다른 자리에서 다시 보임, 가만히
            assertTrue(r.all.drop(n).none { it is AirOut.Move }, "빠진 프레임 $gapFrames: 점프")
        }
    }

    @Test fun teleportWithoutGapDoesNotJump() {
        val r = Run(); r.hold(point(), 10)
        r.hold(point(-0.3f), 8)
        assertTrue(r.moves().isEmpty())
    }

    @Test fun movementStartsOnlyAfterHandIsConfirmed() {
        val r = Run()
        r.hold(null, 3) { i -> point(dx = -0.02f * i) }
        assertTrue(r.all.isEmpty())
    }

    @Test fun stationaryPointingWithJitterMovesNothing() {
        val r = Run()
        r.hold(null, 90) { i -> point(dx = if (i % 2 == 0) 0.002f else -0.002f, dy = if (i % 3 == 0) 0.002f else -0.001f) }
        assertEquals(0, r.moves().sumOf { abs(it.dx) + abs(it.dy) })
        assertEquals("움직이는 중", r.e.mode.label)
    }

    @Test fun pointingMovesCursorMirroredAndScalesWithSensitivity() {
        fun run(sens: Int): Int {
            val r = Run(AirEngine(sens))
            r.hold(null, 60) { i -> point(dx = -0.004f * i) } // 영상에서 왼쪽 = 사용자 오른쪽(거울) → 노트북 +x
            return r.moves().sumOf { it.dx }
        }
        val lo = run(1); val hi = run(5)
        assertTrue(lo > 100, "오른쪽으로 움직여야 함: $lo")
        assertTrue(hi > lo * 1.8, "감도 5 가 1 보다 훨씬 커야 함: $lo / $hi")
    }

    @Test fun samePhysicalDistanceMovesEquallyInBothAxes() {
        fun run(dx: Float, dy: Float): Int {
            val r = Run()
            for (i in 0 until 40) r.send(HandFrame(point(dx * i, dy * i), aspect = 0.75f))
            return r.moves().sumOf { abs(it.dx) + abs(it.dy) }
        }
        val h = run(-0.004f, 0f); val v = run(0f, 0.003f) // 480x640 에서 둘 다 프레임당 1.92px
        assertTrue(abs(h - v) <= h / 20, "가로 $h 세로 $v")
    }

    @Test fun handOutsideFrameFreezesPointerAndRebases() {
        val r = Run()
        r.hold(point(), 8)
        val before = r.all.size
        r.hold(null, 20) { i -> point(dx = -0.01f * minOf(i, 45) - 0.3f - 0.008f * i) } // 검지 끝이 가장자리 밖으로
        r.hold(point(dx = -0.45f), 4)
        val n = r.all.size
        r.hold(point(dx = -0.45f), 10)
        assertTrue(r.all.drop(n).isEmpty() && before <= n)
        assertEquals(AirMode.EDGE, r.e.mode)
    }

    // ── 클러치 ──
    @Test fun openPalmAndFistAreClutchesAndResumingDoesNotJump() {
        for (rest in listOf(open(), fist())) {
            val r = Run()
            r.hold(point(), 8)
            val off = rest.map { HandPt(it.x - 0.005f, it.y) }
            r.hold(null, 30) { i -> off.map { HandPt(it.x - 0.006f * i, it.y) } } // 쉬는 모양으로 손 옮기기
            assertTrue(r.all.isEmpty(), "클러치 중에는 아무것도 안 나감: ${r.all}")
            assertEquals("멈춤", r.e.mode.label)
            r.hold(point(-0.18f), 10)
            assertTrue(r.all.isEmpty(), "다시 검지를 펴도 점프 없음: ${r.all}")
        }
    }

    // ── 집기 ──
    @Test fun pinchHysteresisDoesNotFlickerBetweenThresholds() {
        val e = AirEngine(3)
        val on = e.cfg.pinchOn; val off = e.cfg.pinchOff
        val mid = (on + off) / 2
        var r = Run(); r.hold(pinchI(mid), 10)
        assertEquals(0, r.count { it is AirOut.Button })
        assertEquals(AirMode.NEAR, r.e.mode)
        r = Run()
        r.hold(pinchI(on * 0.5f), 6); r.hold(pinchI(mid), 6); assertEquals(AirMode.PINCH, r.e.mode); assertEquals("집음", r.e.mode.label)
        r.hold(pinchI(off + 0.1f), 6)
        assertEquals(1, r.count { it == AirOut.Button('l', "click") })
        assertEquals(0, r.count { it == AirOut.Button('l', "down") })
    }

    @Test fun pinchDistanceUsesWorldCoordinates() {
        // 영상에서는 엄지와 검지가 겹쳐 보여도 3D 로는 떨어져 있으면(카메라 방향 깊이) 집기가 아니다.
        val img = pinchI(0.05f)
        val world = img.mapIndexed { i, p -> if (i == 4) HandPt(p.x, p.y, 0.2f) else p }
        val r = Run()
        for (i in 0 until 15) r.send(HandFrame(img, world))
        assertEquals(0, r.count { it is AirOut.Button })
    }

    @Test fun approachingThumbFreezesCursorAndClickIsExactlyOne() {
        val r = Run()
        r.hold(point(), 8)
        // 집으며 검지가 내려가는 동작: 커서는 따라가면 안 된다.
        r.hold(null, 5) { i -> pinchI(0.45f - 0.08f * i, dy = 0.006f * i) }
        r.hold(pinchI(0.1f, dy = 0.03f), 6)
        r.hold(point(), 6)
        assertEquals(1, r.count { it == AirOut.Button('l', "click") })
        assertEquals(0, r.moves().size, "클릭하다 커서가 움직임")
    }

    @Test fun pinchAndMoveIsDragWithDownMoveUp() {
        val r = Run()
        r.hold(null, 8) { pinchI(0.1f) }
        r.hold(null, 30) { i -> pinchI(0.1f, dx = -0.01f * i) }
        assertEquals(1, r.count { it == AirOut.Button('l', "down") })
        assertTrue(r.moves().sumOf { it.dx } > 50)
        r.hold(point(-0.29f), 6)
        assertEquals(1, r.count { it == AirOut.Button('l', "up") })
        assertEquals(0, r.count { it == AirOut.Button('l', "click") })
        assertFalse(r.e.buttonDown)
    }

    @Test fun handVanishingReleasesPressedButton() {
        val r = Run()
        r.hold(null, 8) { pinchI(0.1f) }
        r.hold(null, 20) { i -> pinchI(0.1f, dx = -0.01f * i) }
        assertTrue(r.e.buttonDown)
        var up = 0
        for (i in 0 until 10) up += r.step(null).count { it == AirOut.Button('l', "up") }
        assertEquals(1, up); assertFalse(r.e.buttonDown)
    }

    private fun dragging() = Run().also { r ->
        r.hold(null, 8) { pinchI(0.1f) }
        r.hold(null, 20) { i -> pinchI(0.1f, dx = -0.01f * i) }
        assertTrue(r.e.buttonDown)
    }

    @Test fun watchdogReleasesAfterOneSecondWithoutFrames() {
        val r = dragging()
        assertTrue(r.e.tick(r.t + 500).isEmpty(), "0.5초는 아직")
        assertEquals(listOf<AirOut>(AirOut.Button('l', "up")), r.e.tick(r.t + 1000))
        assertTrue(r.e.tick(r.t + 3000).isEmpty(), "한 번만")
    }

    @Test fun releaseOnStopReleasesButton() {
        val r = dragging()
        assertEquals(listOf<AirOut>(AirOut.Button('l', "up")), r.e.release())
        assertTrue(r.e.release().isEmpty())
    }

    @Test fun thumbMiddleIsOneRightClick() {
        val r = Run()
        r.hold(null, 12) { pinchM(0.1f) }
        assertEquals(1, r.count { it == AirOut.Button('r', "click") })
        assertEquals(0, r.count { it is AirOut.Button && it.b == 'l' })
    }

    @Test fun veeMovingDownScrollsAndMovingUpReverses() {
        var r = Run()
        r.hold(null, 40) { i -> vee(dy = 0.004f * i) }
        assertTrue(r.all.filterIsInstance<AirOut.Scroll>().sumOf { it.dy } > 5)
        assertEquals(0, r.moves().size)
        r = Run(); r.hold(null, 40) { i -> vee(dy = -0.004f * i + 0.2f) }
        assertTrue(r.all.filterIsInstance<AirOut.Scroll>().sumOf { it.dy } < -5)
    }

    @Test fun airMapUsesOnlyExistingInputEvents() {
        val ks = listOf(
            AirMap.events(AirOut.Move(3, -2)), AirMap.events(AirOut.Scroll(2)), AirMap.events(AirOut.Button('l', "click")),
        ).flatten().map { (it.map["k"] as Json.Str).v }
        assertEquals(listOf("rel", "scroll", "btn"), ks)
    }

    // ── 설정 ──
    @Test fun defaultPinchIsGenerousAndLightTouchCounts() {
        val e = AirEngine(3)
        assertTrue(e.cfg.pinchOn >= 0.30f && e.cfg.pinchOff - e.cfg.pinchOn >= 0.15f)
        val r = Run(); r.hold(point(), 6); r.hold(null, 8) { pinchI(0.27f) }; r.hold(point(), 6)
        assertEquals(1, r.count { it == AirOut.Button('l', "click") })
        val s = Run(AirEngine(3).also { it.configure(3, 1, 3, false, false) }); s.hold(point(), 6); s.hold(null, 8) { pinchI(0.27f) }; s.hold(point(), 6)
        assertEquals(0, s.count { it is AirOut.Button })
    }

    @Test fun defaultHoldIsNotLatchedAndReleasingDropsButton() {
        val r = Run()
        r.hold(null, 30) { pinchI(0.1f) }
        assertTrue(r.e.buttonDown)
        r.hold(point(), 6)
        assertFalse(r.e.buttonDown); assertEquals(1, r.count { it == AirOut.Button('l', "up") })
    }

    @Test fun latchOptionKeepsButtonUntilSecondPinchOrHandLost() {
        fun latched() = Run(AirEngine(3).also { it.configure(3, 3, 3, true, false) }).also { r -> r.hold(point(), 6); r.hold(null, 22) { pinchI(0.1f) }; r.hold(point(), 6) }
        val r = latched()
        assertTrue(r.e.buttonDown); assertEquals(AirMode.LATCH, r.e.mode)
        r.hold(null, 8) { pinchI(0.1f) }; r.hold(point(), 6)
        assertEquals(1, r.count { it == AirOut.Button('l', "up") }); assertEquals(0, r.count { it == AirOut.Button('l', "click") })
        val v = latched(); v.hold(null, 10) // LOST_MS 보다 길게
        assertEquals(1, v.count { it == AirOut.Button('l', "up") })
    }

    @Test fun autoRestIsOffByDefaultAndWorksWhenOn() {
        val off = Run(); off.hold(point(), 120)
        assertEquals(AirMode.POINT, off.e.mode)
        val on = Run(AirEngine(3).also { it.configure(3, 3, 3, false, true) })
        on.hold(point(), 80); assertEquals(AirMode.REST, on.e.mode)
        on.hold(null, 14) { i -> point(dx = -0.02f * i) }
        assertTrue(on.moves().isNotEmpty())
        val c = Run(AirEngine(3).also { it.configure(3, 3, 3, false, true) })
        c.hold(point(), 80); c.hold(null, 8) { pinchI(0.1f) }; c.hold(point(), 4)
        assertEquals(1, c.count { it == AirOut.Button('l', "click") }, "쉬는 중에도 집으면 클릭")
    }

    @Test fun wideAreaTracksHandAtFrameEdgeButNarrowDoesNot() {
        fun moves(area: Int): Int {
            val r = Run(AirEngine(3).also { it.configure(3, 3, area, false, false) })
            r.hold(null, 40) { i -> point(dy = 0.97f - 0.44f, dx = -0.004f * i) }
            return r.moves().sumOf { abs(it.dx) }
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
