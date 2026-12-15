package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFalse

/** 합성 랜드마크로 확인하는 손 모양·자세·글자 선택·마스크·임베딩 규칙. 실제 모델·카메라는 쓰지 않는다. */
class CameraCoreTest {
    // ── 합성 손: 손목 (0.5,0.8), 중지 뿌리 (0.5,0.6) → 손 크기 0.2 ──
    private fun hand(
        index: Boolean, middle: Boolean, ring: Boolean, pinky: Boolean,
        thumb: String = "curled", dx: Float = 0f, dy: Float = 0f,
    ): List<HandPt> {
        val p = ArrayList<HandPt>()
        p += HandPt(0.5f, 0.8f)
        // 엄지 1..4
        when (thumb) {
            "out" -> { p += HandPt(0.44f, 0.76f); p += HandPt(0.39f, 0.71f); p += HandPt(0.34f, 0.67f); p += HandPt(0.29f, 0.63f) }
            "up" -> { p += HandPt(0.44f, 0.76f); p += HandPt(0.41f, 0.70f); p += HandPt(0.40f, 0.58f); p += HandPt(0.40f, 0.46f) }
            "pinch" -> { p += HandPt(0.44f, 0.76f); p += HandPt(0.40f, 0.70f); p += HandPt(0.40f, 0.60f); p += HandPt(0.44f, 0.50f) }
            else -> { p += HandPt(0.44f, 0.76f); p += HandPt(0.42f, 0.70f); p += HandPt(0.45f, 0.67f); p += HandPt(0.48f, 0.66f) }
        }
        val xs = listOf(0.44f, 0.5f, 0.56f, 0.61f)
        val ext = listOf(index, middle, ring, pinky)
        for (i in 0 until 4) {
            val x = xs[i]; val tipUp = if (i == 0 && thumb == "pinch") 0.50f else 0.44f
            p += HandPt(x, 0.60f) // mcp
            if (ext[i]) { p += HandPt(x, 0.53f); p += HandPt(x, 0.48f); p += HandPt(x, if (i == 0 && thumb == "pinch") 0.50f else 0.44f) }
            else { p += HandPt(x, 0.53f); p += HandPt(x, 0.58f); p += HandPt(x, 0.64f) }
        }
        return p.map { HandPt(it.x + dx, it.y + dy) }
    }

    private val open = hand(true, true, true, true, "out")
    private val fist = hand(false, false, false, false)
    private val point = hand(true, false, false, false)
    private val victory = hand(true, true, false, false)
    private val thumbsUp = hand(false, false, false, false, "up")
    private val pinch = hand(true, false, false, false, "pinch")

    @Test fun classifyShapes() {
        assertEquals(HandShape.OPEN_PALM, HandGesture.classify(open))
        assertEquals(HandShape.FIST, HandGesture.classify(fist))
        assertEquals(HandShape.POINT, HandGesture.classify(point))
        assertEquals(HandShape.VICTORY, HandGesture.classify(victory))
        assertEquals(HandShape.THUMBS_UP, HandGesture.classify(thumbsUp))
        assertEquals(HandShape.PINCH, HandGesture.classify(pinch))
        assertEquals(HandShape.NONE, HandGesture.classify(open.take(20)))
        assertEquals(HandShape.NONE, HandGesture.classify(List(21) { HandPt(0.5f, 0.5f) })) // 점처럼 작은 손
    }

    @Test fun holdNeedsOneSecondAndFiresOnce() {
        val h = HandHold(1000)
        var fired = 0
        var t = 0L
        while (t < 900) { if (h.feed(t, HandShape.FIST) != null) fired++; t += 33 }
        assertEquals(0, fired) // 0.9초: 아직
        while (t < 1300) { if (h.feed(t, HandShape.FIST) == HandShape.FIST) fired++; t += 33 }
        assertEquals(1, fired)
        while (t < 3000) { if (h.feed(t, HandShape.FIST) != null) fired++; t += 33 }
        assertEquals(1, fired) // 계속 들고 있어도 한 번만
        // 손을 내렸다가 다시 하면 또 한 번
        t += 10; for (i in 0 until 20) { h.feed(t, HandShape.NONE); t += 33 }
        var again = 0
        for (i in 0 until 40) { if (h.feed(t, HandShape.FIST) != null) again++; t += 33 }
        assertEquals(1, again)
    }

    @Test fun holdResetsWhenShapeChanges() {
        val h = HandHold(1000)
        var t = 0L; var fired = 0
        for (i in 0 until 20) { if (h.feed(t, HandShape.FIST) != null) fired++; t += 33 }
        for (i in 0 until 20) { if (h.feed(t, HandShape.VICTORY) != null) fired++; t += 33 } // 0.66초씩만
        assertEquals(0, fired)
        h.feed(t, HandShape.NONE)
        assertEquals(0f, h.progress.let { if (h.shape == HandShape.NONE) 0f else it })
    }

    @Test fun swipeNeedsPalmAndDistance() {
        val s = HandSwipe()
        var got: FtDir? = null
        for (i in 0..10) s.feed(i * 50L, 0.2f + i * 0.05f, 0.5f, true).let { if (it != null) got = it }
        assertEquals(FtDir.RIGHT, got)
        val s2 = HandSwipe(); var g2: FtDir? = null
        for (i in 0..10) s2.feed(i * 50L, 0.7f - i * 0.05f, 0.5f, true).let { if (it != null) g2 = it }
        assertEquals(FtDir.LEFT, g2)
        val s3 = HandSwipe(); var g3: FtDir? = null
        for (i in 0..10) s3.feed(i * 50L, 0.2f + i * 0.05f, 0.5f, false).let { if (it != null) g3 = it }
        assertNull(g3) // 손바닥이 아니면 무시
        val s4 = HandSwipe(); var g4: FtDir? = null
        for (i in 0..10) s4.feed(i * 50L, 0.5f + i * 0.005f, 0.5f, true).let { if (it != null) g4 = it }
        assertNull(g4) // 느린 작은 움직임
    }

    @Test fun pointerSmoothsAndIgnoresJitter() {
        val p = HandPointer()
        assertNull(p.feed(0.5f, 0.5f))
        var moves = 0
        for (i in 0 until 10) if (p.feed(0.5f + (if (i % 2 == 0) 0.0005f else -0.0005f), 0.5f) != null) moves++
        assertEquals(0, moves) // 떨림은 무시
        var sx = 0
        for (i in 1..20) p.feed(0.5f + i * 0.01f, 0.5f)?.let { sx += it.first }
        assertTrue(sx > 100, "오른쪽으로 크게 움직였는데 $sx")
    }

    private fun run(r: HandRemote, hand: List<HandPt>?, fromMs: Long, toMs: Long, step: Long = 33): List<HandOut> {
        val o = ArrayList<HandOut>(); var t = fromMs
        while (t < toMs) { o += r.feed(t, hand); t += step }
        return o
    }

    @Test fun remoteHoldActionsAndSafety() {
        val r = HandRemote()
        assertTrue(run(r, fist, 0, 900).none { it is HandOut.Key })
        val keys = run(r, fist, 900, 1300).filterIsInstance<HandOut.Key>()
        assertEquals(1, keys.size)
        assertEquals("Escape", keys[0].key.key)
        // 모든 키 동작은 노트북 차단 규칙을 통과
        for (s in HandShape.values()) HandRemoteMap.keyFor(s)?.let { assertFalse(FtKeyRule.blocked(it), s.name) }
        assertEquals(1, HandRemoteMap.events(keys[0]).size)
        assertEquals(0, HandRemoteMap.events(HandOut.Key(FtKey("Tab", listOf("alt")), "x")).size) // 막힌 키는 내보내지 않음
    }

    @Test fun remotePauseBlocksEverythingExceptResume() {
        val r = HandRemote()
        val o1 = run(r, open, 0, 1200)
        assertTrue(o1.any { it == HandOut.Pause(true) })
        assertTrue(r.paused)
        assertTrue(run(r, null, 1200, 1700).isEmpty())
        // 멈춘 동안 주먹을 들어도 아무 키도 안 나감
        assertTrue(run(r, fist, 1700, 3200).none { it is HandOut.Key })
        run(r, null, 3200, 3800)
        assertTrue(run(r, open, 3800, 5200).any { it == HandOut.Pause(false) })
        assertFalse(r.paused)
    }

    @Test fun remotePointMovesAndPinchClicks() {
        val r = HandRemote()
        var t = 0L; var dx = 0
        for (i in 0 until 30) { for (o in r.feed(t, hand(true, false, false, false, dx = -i * 0.01f))) if (o is HandOut.Move) dx += o.dx; t += 33 }
        // 손이 이미지에서 왼쪽으로 움직임 = 거울로 보면 오른쪽 → dx > 0
        assertTrue(dx > 50, "dx=$dx")
        val outs = ArrayList<HandOut>()
        for (i in 0 until 8) { outs += r.feed(t, pinch); t += 33 }   // 약 0.26초 집기
        for (i in 0 until 12) { outs += r.feed(t, null); t += 33 }
        assertEquals(1, outs.count { it == HandOut.Click })
        assertFalse(outs.any { it == HandOut.Down })
    }

    @Test fun remotePinchHoldGrabsAndReleases() {
        val r = HandRemote()
        val o = ArrayList<HandOut>(); var t = 0L
        for (i in 0 until 50) { o += r.feed(t, pinch); t += 33 }
        for (i in 0 until 12) { o += r.feed(t, null); t += 33 }
        assertEquals(1, o.count { it == HandOut.Down })
        assertEquals(1, o.count { it == HandOut.Up })
        assertEquals(0, o.count { it == HandOut.Click })
        assertTrue(r.release().isEmpty())
    }

    @Test fun remoteSwipeEmitsDirection() {
        val r = HandRemote(); val o = ArrayList<HandOut>()
        for (i in 0..10) o += r.feed(i * 50L, hand(true, true, true, true, "out", dx = -i * 0.05f)) // 이미지 왼쪽 = 거울 오른쪽
        assertTrue(o.any { it == HandOut.Swipe(FtDir.RIGHT) })
    }

    // ── 자세 ──
    private fun body(tilt: Float = 0f, neck: Float = 0.6f, width: Float = 400f) = UpperBody(
        PosePt(300f - width / 2, 700f + tilt), PosePt(300f + width / 2, 700f), PosePt(300f - 50f, 700f - neck * width), PosePt(300f + 50f, 700f - neck * width), PosePt(300f, 700f - neck * width - 20f), 600, 800,
    )

    @Test fun postureMetricsAndRules() {
        val m = PostureMath.metrics(body())!!
        assertEquals(0f, m.shoulderTiltDeg, 0.01f)
        assertEquals(0.6f, m.neckRatio, 0.01f)
        assertEquals(400f / 600f, m.widthFrac, 0.001f)
        assertTrue(PostureRules.issues(m, null).none { it == PostureIssue.SHOULDER_TILT })
        val tilted = PostureMath.metrics(body(tilt = 60f))!!
        assertTrue(PostureIssue.SHOULDER_TILT in PostureRules.issues(tilted, null))
        val base = PostureBaseline(0.6f, 400f / 600f, 0f)
        val fwd = PostureMath.metrics(body(neck = 0.4f))!!
        assertTrue(PostureIssue.FORWARD_HEAD in PostureRules.issues(fwd, base))
        val close = PostureMath.metrics(body(width = 540f))!!
        assertTrue(PostureIssue.TOO_CLOSE in PostureRules.issues(close, base))
        assertTrue(PostureRules.issues(m, base).isEmpty())
        assertNull(PostureMath.metrics(body().copy(lShoulder = PosePt(0f, 0f, 0.1f)))) // 낮은 확신
        assertNotNull(PostureMath.distanceCm(0.5f))
    }

    @Test fun postureMonitorCalibratesRemindsWithCooldown() {
        val mon = PostureMonitor(badMs = 5000, cooldownMs = 60_000, calibNeed = 5, calibMinMs = 500)
        val good = PostureMath.metrics(body())!!
        val bad = PostureMath.metrics(body(neck = 0.35f))!!
        mon.startCalibration()
        var t = 0L
        for (i in 0 until 10) { mon.feed(t, good); t += 100 }
        assertEquals(PostureMonitor.Phase.WATCHING, mon.phase)
        assertNotNull(mon.baseline)
        var reminders = 0
        // 3초만 나쁨: 알림 없음
        for (i in 0 until 30) { if (mon.feed(t, bad) != null) reminders++; t += 100 }
        assertEquals(0, reminders)
        for (i in 0 until 10) { mon.feed(t, good); t += 100 } // 바른 자세로 돌아오면 시간 초기화
        for (i in 0 until 70) { if (mon.feed(t, bad) != null) reminders++; t += 100 } // 7초 나쁨 -> 한 번
        assertEquals(1, reminders)
        for (i in 0 until 200) { if (mon.feed(t, bad) != null) reminders++; t += 100 } // 20초 더 - 쉬는 시간이라 없음
        assertEquals(1, reminders)
        for (i in 0 until 700) { if (mon.feed(t, bad) != null) reminders++; t += 100 } // 쉼 지난 뒤 또 한 번
        assertTrue(reminders >= 2)
        // 사람이 사라지면 시간 초기화
        val m2 = PostureMonitor(badMs = 1000, cooldownMs = 0, calibNeed = 1, calibMinMs = 0)
        m2.startWatching(PostureBaseline(0.6f, 0.66f, 0f))
        var r = 0; t = 0
        for (i in 0 until 8) { if (m2.feed(t, bad) != null) r++; t += 100; if (i == 6) m2.feed(t, null) }
        assertEquals(0, r)
    }

    // ── 좌표·글자·마스크·임베딩 ──
    @Test fun fillCenterMapsAndMirrors() {
        val m = FillCenter.map(480, 640, 360f, 360f, mirror = false)!! // 위아래가 잘림
        assertEquals(0.75f, m.scale, 0.001f)
        assertEquals(0f, m.x(0f), 0.001f); assertEquals(360f, m.x(480f), 0.001f)
        assertEquals(-60f, m.y(0f), 0.001f)
        val mm = FillCenter.map(480, 640, 360f, 360f, mirror = true)!!
        assertEquals(360f, mm.x(0f), 0.001f)
        assertEquals(100f, mm.ix(mm.x(100f)), 0.01f)
        assertNull(FillCenter.map(0, 10, 10f, 10f, false))
    }

    private val boxes = listOf(
        TextSelect.Box(0, 0, "안녕하세요", 10f, 10f, 110f, 40f),
        TextSelect.Box(1, 0, "세상", 120f, 10f, 180f, 40f),
        TextSelect.Box(2, 1, "hello", 10f, 60f, 90f, 90f),
        TextSelect.Box(3, 1, "world", 100f, 60f, 180f, 90f),
        TextSelect.Box(4, 2, "멀리", 10f, 200f, 60f, 230f),
    )

    @Test fun textSelectByFingerPath() {
        val ids = TextSelect.hit(boxes, listOf(20f to 25f, 150f to 25f, 150f to 75f), pad = 4f) // 1번 줄 훑고 아래로 꺾어 world 에
        assertEquals(setOf(0, 1, 3), ids)
        assertEquals("안녕하세요 세상\nworld", TextSelect.join(boxes, ids))
        assertEquals(emptySet(), TextSelect.hit(boxes, emptyList(), 4f))
        assertEquals(setOf(2), TextSelect.hit(boxes, listOf(50f to 75f), 2f))
        assertEquals(setOf(2, 3), TextSelect.expandToLines(boxes, setOf(3)))
        // 읽는 순서는 선택한 순서가 아니라 위치 순서
        assertEquals("hello world", TextSelect.join(boxes, setOf(3, 2)))
    }

    @Test fun maskLargestComponentAndApply() {
        val w = 6; val h = 4
        val m = BooleanArray(w * h)
        for (x in 0..1) for (y in 0..1) m[y * w + x] = true // 4칸 덩어리
        m[3 * w + 5] = true                                  // 외톨이 1칸
        val big = MaskTools.largestComponent(m, w, h)!!
        assertTrue(big[0]); assertFalse(big[3 * w + 5])
        assertNull(MaskTools.largestComponent(BooleanArray(w * h), w, h))
        val img = IntArray(w * h) { 0xFF112233.toInt() }
        val r = MaskTools.apply(img, w, h, big, w, h)
        assertNull(r) // 2x2 는 너무 작아서(4px 미만 변) 거절
        val m2 = BooleanArray(20 * 20) { (it % 20) in 5..14 && (it / 20) in 5..14 }
        val img2 = IntArray(400) { 0xFFAABBCC.toInt() }
        val r2 = MaskTools.apply(img2, 20, 20, m2, 20, 20)!!
        assertEquals(10, r2.width); assertEquals(10, r2.height)
        assertEquals(0xFF, r2.argb[0] ushr 24)
        // 마스크가 더 작은 해상도여도(예: 10x10 -> 20x20) 같은 영역
        val small = BooleanArray(100) { (it % 10) in 3..6 && (it / 10) in 3..6 }
        val r3 = MaskTools.apply(img2, 20, 20, small, 10, 10)!!
        assertEquals(8, r3.width)
    }

    @Test fun embedMatchThresholdAndMargin() {
        val cup = floatArrayOf(1f, 0f, 0f); val book = floatArrayOf(0f, 1f, 0f)
        val refs = mapOf("cup" to listOf(cup), "book" to listOf(book))
        assertEquals(EmbedMatch.Result.Match("cup", 1f), EmbedMatch.match(floatArrayOf(1f, 0.05f, 0f), refs).let { if (it is EmbedMatch.Result.Match) EmbedMatch.Result.Match(it.key, 1f) else it })
        assertTrue(EmbedMatch.match(floatArrayOf(0f, 0f, 1f), refs) is EmbedMatch.Result.None) // 둘 다 안 닮음 -> 아무것도 안 함
        assertTrue(EmbedMatch.match(floatArrayOf(1f, 1f, 0f), refs).let { it is EmbedMatch.Result.None }) // 0.707 < 문턱
        val close = mapOf("a" to listOf(floatArrayOf(1f, 0.1f)), "b" to listOf(floatArrayOf(1f, 0.12f)))
        assertTrue(EmbedMatch.match(floatArrayOf(1f, 0.11f), close) is EmbedMatch.Result.Ambiguous) // 1·2등 차가 작으면 헷갈림
        assertTrue(EmbedMatch.match(cup, emptyMap()) is EmbedMatch.Result.None)
        assertEquals(0f, EmbedMatch.cosine(floatArrayOf(), floatArrayOf()))
        assertEquals(0f, EmbedMatch.cosine(floatArrayOf(1f), floatArrayOf(1f, 2f)))
        val enc = EmbedMatch.encode(floatArrayOf(0.5f, -1f, 3.25f))
        assertEquals(listOf(0.5f, -1f, 3.25f), EmbedMatch.decode(enc)!!.toList())
        assertNull(EmbedMatch.decode("%%%"))
    }
}
