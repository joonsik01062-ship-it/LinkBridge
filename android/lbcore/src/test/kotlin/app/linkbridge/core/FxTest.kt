package app.linkbridge.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 미래 도구(FxContext·FxFling·FxStroke·FxClap·FxPresence·FxHud)의 합성 센서 데이터 시험. 실기기 값이 아니다. */
class FxTest {
    // ───── 상황 인식 ─────
    private class Sim(val e: FxContextEngine = FxContextEngine()) {
        var t = 0L
        var last: FxMode? = null
        /** 같은 자세를 [ms] 동안(20ms 간격) 보낸다. [jitter] 가 0보다 크면 5Hz 흔들림을 더한다. */
        fun hold(ms: Long, ax: Float, ay: Float, az: Float, near: Boolean? = false, lux: Float? = 200f, jitter: Float = 0f, gyro: Float = 0f) {
            val end = t + ms
            while (t < end) {
                val j = if (jitter > 0f) jitter * sin(2 * PI * 5 * t / 1000.0).toFloat() else 0f
                e.feed(t, ax + j, ay + j * 0.5f, az + j, gyro, near, lux)?.let { last = it }
                t += 20
            }
        }
    }

    @Test fun `책상 위 평평하면 FLAT`() { val s = Sim(); s.hold(1500, 0f, 0f, 9.8f); assertEquals(FxMode.FLAT, s.e.mode) }

    @Test fun `세워 두면 UPRIGHT 가로로 세워도 마찬가지`() {
        val a = Sim(); a.hold(1500, 0f, 9.8f, 0.3f); assertEquals(FxMode.UPRIGHT, a.e.mode)
        val b = Sim(); b.hold(1500, 9.8f, 0f, 0.3f); assertEquals(FxMode.UPRIGHT, b.e.mode)
    }

    @Test fun `비스듬히 들고 움직이면 AIR`() {
        val s = Sim(); s.hold(2000, 0f, 6.9f, 6.9f, jitter = 3f, gyro = 1f); assertEquals(FxMode.AIR, s.e.mode)
    }

    @Test fun `엎어 두면 FACE_DOWN 이고 전송 안 함`() {
        val s = Sim(); s.hold(1500, 0f, 0f, -9.8f, near = true, lux = 1f)
        assertEquals(FxMode.FACE_DOWN, s.e.mode); assertFalse(FxContextPolicy.mayTransmit(s.e.mode))
    }

    @Test fun `세운 채 가려지고 어두우면 POCKET 이고 전송 안 함`() {
        val s = Sim(); s.hold(1500, 0f, 9.8f, 0.3f); s.hold(1000, 0f, 9.8f, 0.3f, near = true, lux = 1f)
        assertEquals(FxMode.POCKET, s.e.mode); assertFalse(FxContextPolicy.mayTransmit(FxMode.POCKET))
    }

    @Test fun `평평하게 올려 두고 근접만 가려져도 주머니로 보지 않는다`() {
        val s = Sim(); s.hold(1500, 0f, 0f, 9.8f); s.hold(2000, 0f, 0f, 9.8f, near = true, lux = 1f)
        assertEquals(FxMode.FLAT, s.e.mode)
    }

    @Test fun `밝은 곳에서 가려진 것만으로는 주머니가 아니다`() {
        val s = Sim(); s.hold(1500, 0f, 9.8f, 0.3f); s.hold(2000, 0f, 9.8f, 0.3f, near = true, lux = 300f)
        assertEquals(FxMode.UPRIGHT, s.e.mode)
    }

    @Test fun `조도 센서가 없으면(null) 가림만으로 주머니 판정`() {
        val s = Sim(); s.hold(1500, 0f, 9.8f, 0.3f); s.hold(1000, 0f, 9.8f, 0.3f, near = true, lux = null)
        assertEquals(FxMode.POCKET, s.e.mode)
    }

    @Test fun `근접 센서가 없으면 주머니는 절대 안 나온다`() {
        val s = Sim(); s.hold(1500, 0f, 9.8f, 0.3f); s.hold(3000, 0f, 9.8f, 0.3f, near = null, lux = 0f)
        assertEquals(FxMode.UPRIGHT, s.e.mode)
    }

    @Test fun `주머니에서 나오려면 가림이 1초 이상 풀려야 한다`() {
        val s = Sim(); s.hold(1500, 0f, 9.8f, 0.3f); s.hold(1000, 0f, 9.8f, 0.3f, near = true, lux = 1f)
        assertEquals(FxMode.POCKET, s.e.mode)
        s.hold(600, 0f, 9.8f, 0.3f); assertEquals(FxMode.POCKET, s.e.mode)
        s.hold(1500, 0f, 9.8f, 0.3f); assertEquals(FxMode.UPRIGHT, s.e.mode)
    }

    @Test fun `짧은 자세 변화는 무시하고 확정 뒤 일정 시간 안 바뀐다`() {
        val s = Sim(); s.hold(1500, 0f, 0f, 9.8f); assertEquals(FxMode.FLAT, s.e.mode)
        s.hold(300, 0f, 9.8f, 0.3f); assertEquals(FxMode.FLAT, s.e.mode) // 0.3초 세움 = 아직 안 바뀜
        s.hold(1500, 0f, 9.8f, 0.3f); assertEquals(FxMode.UPRIGHT, s.e.mode)
    }

    @Test fun `경계 각도(25도 근처)에서 깜빡이지 않는다`() {
        val s = Sim(); s.hold(1500, 0f, 0f, 9.8f)
        var changes = 0
        var t = s.t
        for (i in 0 until 200) {
            val deg = if (i % 2 == 0) 22f else 28f
            val r = Math.toRadians(deg.toDouble())
            val ch = s.e.feed(t, 0f, (9.8 * sin(r)).toFloat(), (9.8 * cos(r)).toFloat(), 0f, false, 200f)
            if (ch != null) changes++
            t += 20
        }
        assertTrue(changes <= 1, "경계에서 $changes 번 바뀜")
    }

    @Test fun `모드별 안내와 동작 연결`() {
        assertEquals("pad", FxContextPolicy.page(FxMode.FLAT)); assertEquals("hud", FxContextPolicy.page(FxMode.UPRIGHT)); assertEquals("pen", FxContextPolicy.page(FxMode.AIR))
        assertNull(FxContextPolicy.page(FxMode.POCKET)); assertEquals(0, FxContextPolicy.buzz(FxMode.UNKNOWN))
        assertTrue(FxMode.values().all { it.suggest.isNotBlank() && it.label.isNotBlank() })
    }

    // ───── 휙 보내기 ─────
    private fun fling(d: FxFlingDetector, startT: Long, rest: Long, first: Float, brake: Float, noise: Float = 0.05f): Pair<FxFlingKind?, Long> {
        var t = startT; var out: FxFlingKind? = null
        fun s(ay: Float, ax: Float = 0f, az: Float = 0f) { d.feed(t, ax, ay, 9.8f + az)?.let { out = it }; t += 20 }
        val end = t + rest
        while (t < end) s(noise * sin(t / 50.0).toFloat())
        for (i in 0 until 5) s(first)
        for (i in 0 until 5) s(brake)
        for (i in 0 until 25) s(0f)
        return out to t
    }

    @Test fun `앞으로 휙 밀면 PUSH`() { assertEquals(FxFlingKind.PUSH, fling(FxFlingDetector(), 0, 600, 14f, -10f).first) }
    @Test fun `몸쪽으로 휙 당기면 PULL`() { assertEquals(FxFlingKind.PULL, fling(FxFlingDetector(), 0, 600, -14f, 10f).first) }
    @Test fun `약한 움직임은 무시`() { assertNull(fling(FxFlingDetector(), 0, 600, 5f, -4f).first) }
    @Test fun `가만히 있지 않다가 갑자기 움직이면 무시`() { assertNull(fling(FxFlingDetector(), 0, 100, 14f, -10f).first) }
    @Test fun `멈춤(반대 가속) 없이 계속 가면 무시`() { assertNull(fling(FxFlingDetector(), 0, 600, 14f, 0f).first) }

    @Test fun `옆으로 휘두르면 무시`() {
        val d = FxFlingDetector(); var t = 0L; var out: FxFlingKind? = null
        while (t < 600) { d.feed(t, 0f, 0f, 9.8f); t += 20 }
        repeat(5) { d.feed(t, 14f, 4f, 9.8f)?.let { out = it }; t += 20 }
        repeat(5) { d.feed(t, -10f, -3f, 9.8f)?.let { out = it }; t += 20 }
        repeat(20) { d.feed(t, 0f, 0f, 9.8f)?.let { out = it }; t += 20 }
        assertNull(out)
    }

    @Test fun `발동 뒤 쿨다운 동안 다시 안 나간다`() {
        val d = FxFlingDetector()
        val (a, t1) = fling(d, 0, 600, 14f, -10f); assertEquals(FxFlingKind.PUSH, a)
        val (b, _) = fling(d, t1, 400, 14f, -10f); assertNull(b)
    }

    @Test fun `왕복으로 흔들면 휙으로 안 센다`() {
        val d = FxFlingDetector(); var t = 0L; var fired = 0
        while (t < 600) { d.feed(t, 0f, 0f, 9.8f); t += 20 }
        // +, -, + 를 이어서(위 흔들기)
        for (cycle in 0 until 4) {
            repeat(4) { if (d.feed(t, 0f, 14f, 9.8f) != null) fired++; t += 20 }
            repeat(4) { if (d.feed(t, 0f, -14f, 9.8f) != null) fired++; t += 20 }
        }
        repeat(25) { if (d.feed(t, 0f, 0f, 9.8f) != null) fired++; t += 20 }
        assertEquals(0, fired)
    }

    @Test fun `보내기 계획 - 주소는 열기, 글은 클립보드, 빈 것·긴 것은 거절`() {
        assertEquals(FxFling.Plan.OpenUrl("https://a.kr/x?y=1"), FxFling.planPush("  https://a.kr/x?y=1 "))
        assertEquals(FxFling.Plan.ClipText("안녕 하세요"), FxFling.planPush("안녕 하세요"))
        assertTrue(FxFling.planPush("   ") is FxFling.Plan.Refuse); assertTrue(FxFling.planPush(null) is FxFling.Plan.Refuse)
        assertTrue(FxFling.planPush("a".repeat(5000)) is FxFling.Plan.Refuse)
        assertTrue(FxFling.planPush("javascript:alert(1)") is FxFling.Plan.ClipText) // 주소로 열지 않고 글로만
        assertEquals("https://a.kr/p", FxFling.urlFromTab("a.kr", "p")); assertNull(FxFling.urlFromTab("", "/")); assertNull(FxFling.urlFromTab("a b", "/"))
    }

    // ───── 허공 그리기 ─────
    private fun st(vararg p: Pair<Float, Float>) = FxStrokePts(p.map { it.first }.toFloatArray(), p.map { it.second }.toFloatArray())
    private fun lineP(x0: Float, y0: Float, x1: Float, y1: Float, n: Int = 30, jitter: Float = 0f) =
        st(*Array(n) { i -> val t = i / (n - 1f); (x0 + (x1 - x0) * t + jitter * sin(i * 1.7f)) to (y0 + (y1 - y0) * t + jitter * cos(i * 2.3f)) })

    private fun glyphOf(vararg s: FxStrokePts) = FxStrokeRecognizer.recognize(s.toList()).glyph

    @Test fun `곧은 선 네 방향`() {
        assertEquals(FxGlyph.RIGHT, glyphOf(lineP(0f, 0f, 300f, 20f, jitter = 3f)))
        assertEquals(FxGlyph.LEFT, glyphOf(lineP(300f, 0f, 0f, -20f, jitter = 3f)))
        assertEquals(FxGlyph.DOWN, glyphOf(lineP(0f, 0f, 20f, 300f, jitter = 3f)))
        assertEquals(FxGlyph.UP, glyphOf(lineP(0f, 300f, -20f, 0f, jitter = 3f)))
        assertNull(glyphOf(lineP(0f, 0f, 300f, 300f))) // 대각선 한 획은 모호
    }

    @Test fun `동그라미 시계·반시계 모두`() {
        fun circle(dir: Int, rx: Float = 120f, ry: Float = 110f) = st(*Array(41) { i -> val a = dir * 2 * PI * i / 40; (200 + rx * cos(a).toFloat()) to (200 + ry * sin(a).toFloat()) })
        assertEquals(FxGlyph.CIRCLE, glyphOf(circle(1))); assertEquals(FxGlyph.CIRCLE, glyphOf(circle(-1)))
        assertNull(glyphOf(circle(1, 200f, 40f))) // 납작하면 아님
    }

    @Test fun `체크`() {
        val c = st(0f to 100f, 40f to 140f, 80f to 180f, 120f to 100f, 160f to 20f, 200f to -60f)
        assertEquals(FxGlyph.CHECK, glyphOf(c))
        assertNull(glyphOf(st(0f to 200f, 100f to 0f, 200f to 200f))) // 산 모양(∧)은 체크 아님
    }

    @Test fun `엑스는 두 획`() {
        assertEquals(FxGlyph.CROSS, glyphOf(lineP(0f, 0f, 200f, 200f), lineP(200f, 0f, 0f, 200f)))
        assertNull(glyphOf(lineP(0f, 0f, 200f, 200f), lineP(500f, 0f, 300f, 200f))) // 떨어져 있음
        assertNull(glyphOf(lineP(0f, 0f, 200f, 200f), lineP(0f, 100f, 200f, 110f))) // 대각선이 아님
        assertNull(glyphOf(lineP(0f, 0f, 200f, 200f), lineP(0f, 0f, 200f, 200f))) // 평행
    }

    @Test fun `너무 작거나 획이 없으면 이유를 말한다`() {
        val r = FxStrokeRecognizer.recognize(listOf(lineP(0f, 0f, 20f, 0f)))
        assertNull(r.glyph); assertTrue(r.why.contains("작"))
        assertNull(FxStrokeRecognizer.recognize(emptyList()).glyph)
        assertNull(FxStrokeRecognizer.recognize(listOf(lineP(0f, 0f, 90f, 90f), lineP(0f, 0f, 90f, 90f), lineP(0f, 0f, 90f, 90f))).glyph)
    }

    @Test fun `동작 표는 허용 목록 안에만 있고 모든 모양을 덮는다`() {
        assertEquals(emptyList(), FxGlyphMap.violations())
        assertEquals(FxGlyph.values().toSet(), FxGlyphMap.TABLE.keys)
        assertNull(FxGlyphMap.act(FxGlyph.CHECK, setOf(FxGlyph.CHECK)))
        for (a in FxGlyphMap.TABLE.values.filterIsInstance<FxGlyphMap.Act.Key>()) assertFalse(FtKeyRule.blocked(a.key))
    }

    @Test fun `획 모으기 - 시간 안 두 획은 한 글자, 지나면 따로`() {
        val c = FxStrokeCollector(800)
        c.strokeEnd(lineP(0f, 0f, 1f, 1f), 1000)
        assertNull(c.poll(1500)); c.strokeStart(1600); c.strokeEnd(lineP(0f, 0f, 1f, 1f), 1900)
        assertEquals(2, c.poll(2800)?.size); assertNull(c.poll(3000))
        c.strokeEnd(lineP(0f, 0f, 1f, 1f), 4000); assertEquals(1, c.poll(4900)?.size)
    }

    // ───── 박수 ─────
    private fun feedClaps(d: FxClapDetector, noise: Float, claps: List<Long>, clapMs: Long = 60, total: Long = 4000, level: Float = 0.5f): Int {
        var fired = 0; var t = 0L
        while (t < total) {
            val inClap = claps.any { t >= it && t < it + clapMs }
            if (d.feed(t, if (inClap) level else noise)) fired++
            t += 20
        }
        return fired
    }

    @Test fun `박수 두 번이면 발동`() { assertEquals(1, feedClaps(FxClapDetector(), 0.01f, listOf(1000, 1400))) }
    @Test fun `박수 한 번은 무시`() { assertEquals(0, feedClaps(FxClapDetector(), 0.01f, listOf(1000))) }
    @Test fun `너무 붙거나 너무 멀면 무시`() {
        assertEquals(0, feedClaps(FxClapDetector(), 0.01f, listOf(1000, 1060)))
        assertEquals(0, feedClaps(FxClapDetector(), 0.01f, listOf(1000, 2200)))
    }
    @Test fun `말소리처럼 오래 이어지는 소리는 박수가 아니다`() { assertEquals(0, feedClaps(FxClapDetector(), 0.01f, listOf(1000, 1500), clapMs = 400)) }
    @Test fun `연속 박수(환호)는 무시`() { assertEquals(0, feedClaps(FxClapDetector(), 0.01f, listOf(500, 800, 1100, 1400, 1700, 2000))) }
    @Test fun `조용한 소음 바닥에 맞춰 문턱이 오르고 작은 소리는 박수 아님`() {
        val d = FxClapDetector(); assertEquals(0, feedClaps(d, 0.01f, listOf(1000, 1400), level = 0.05f))
        val noisy = FxClapDetector(); assertEquals(0, feedClaps(noisy, 0.08f, listOf(1000, 1400), level = 0.3f, total = 6000)) // 소음 0.08 → 문턱 0.4
    }
    @Test fun `발동 뒤 쿨다운`() { assertEquals(1, feedClaps(FxClapDetector(), 0.01f, listOf(1000, 1400, 2000, 2400), total = 5000)) }
    @Test fun `박수 동작 순환`() { assertEquals(FxClapAction.LOCK, FxClapAction.MUTE.next()); assertEquals(FxClapAction.MUTE, FxClapAction.LOCK.next()); assertTrue(FxClapAction.values().all { it.safe in CmdMessages.SAFE_ACTIONS }) }

    // ───── 자리 지킴이 ─────
    private fun presence(e: FxPresenceEngine, from: Long, to: Long, faces: Int, step: Long = 500): List<FxPresenceEngine.Event> {
        val out = ArrayList<FxPresenceEngine.Event>(); var t = from
        while (t < to) { e.feed(t, faces)?.let { out.add(it) }; t += step }
        return out
    }

    @Test fun `앉아 있다가 20초 비우면 한 번만 제안`() {
        val e = FxPresenceEngine(); assertTrue(presence(e, 0, 15_000, 1).isEmpty())
        val ev = presence(e, 15_000, 60_000, 0)
        assertEquals(listOf(FxPresenceEngine.Event.SUGGEST_LOCK), ev); assertEquals(FxPresenceEngine.State.AWAY, e.state)
    }

    @Test fun `잠깐 놓치는 것(깜빡임)은 비움이 아니다`() {
        val e = FxPresenceEngine(); presence(e, 0, 15_000, 1)
        assertTrue(presence(e, 15_000, 30_000, 0).isEmpty()) // 15초 < 20초
        assertTrue(presence(e, 30_000, 40_000, 1).isEmpty()); assertEquals(FxPresenceEngine.State.PRESENT, e.state)
    }

    @Test fun `처음부터 얼굴이 없으면 제안하지 않는다`() { assertTrue(presence(FxPresenceEngine(), 0, 120_000, 0).isEmpty()) }
    @Test fun `잠깐(10초 미만) 보였다 사라져도 제안 안 한다`() { val e = FxPresenceEngine(); presence(e, 0, 4000, 1); assertTrue(presence(e, 4000, 120_000, 0).isEmpty()) }

    @Test fun `돌아오면 RETURNED 이고 다시 비우면 또 제안`() {
        val e = FxPresenceEngine(); presence(e, 0, 15_000, 1); presence(e, 15_000, 40_000, 0)
        assertEquals(listOf(FxPresenceEngine.Event.RETURNED), presence(e, 40_000, 42_000, 1))
        assertEquals(listOf(FxPresenceEngine.Event.SUGGEST_LOCK), presence(e, 42_000, 90_000, 0))
    }

    // ───── HUD ─────
    private fun hudIn(power: Int? = 80, ac: Boolean? = false, cpu: Int? = 20, relay: Boolean? = false, rtt: Long? = 12, phone: Int? = 50, powerWhy: String? = null, perfWhy: String? = null, age: Long? = 2) =
        FxHudIn(power, ac, false, true, cpu, "chrome.exe", 33, 1200, age, relay, rtt, phone, false, powerWhy, perfWhy)

    @Test fun `HUD 단계 판정`() {
        assertEquals(FxLevel.CRIT, FxHud.levelBattery(5, false)); assertEquals(FxLevel.OK, FxHud.levelBattery(5, true)); assertEquals(FxLevel.WARN, FxHud.levelBattery(20, false))
        assertEquals(FxLevel.CRIT, FxHud.levelCpu(95)); assertEquals(FxLevel.WARN, FxHud.levelCpu(75)); assertEquals(FxLevel.NONE, FxHud.levelCpu(null))
        assertEquals(FxLevel.CRIT, FxHud.levelNet(null, null)); assertEquals(FxLevel.WARN, FxHud.levelNet(true, null)); assertEquals(FxLevel.WARN, FxHud.levelNet(false, 400)); assertEquals(FxLevel.OK, FxHud.levelNet(false, 20))
    }

    @Test fun `HUD 칸 - 값 없으면 지어내지 않고 이유를 보인다`() {
        val c = FxHud.cells(hudIn(power = null, cpu = null, powerWhy = "허용 꺼짐", perfWhy = "옛 버전")).associateBy { it.id }
        assertEquals("—", c.getValue("battery").value); assertEquals("허용 꺼짐", c.getValue("battery").note); assertEquals(FxLevel.NONE, c.getValue("battery").level)
        assertEquals("—", c.getValue("cpu").value); assertEquals("—", c.getValue("top").value)
        assertEquals("직접", c.getValue("net").value); assertEquals(5, c.size)
    }

    @Test fun `HUD 칸 - 정상 값과 오래된 표시`() {
        val c = FxHud.cells(hudIn(age = 90)).associateBy { it.id }
        assertEquals("80%", c.getValue("battery").value); assertTrue(c.getValue("battery").note.contains("90초 전"))
        assertEquals("20%", c.getValue("cpu").value); assertEquals(0.2f, c.getValue("cpu").ratio)
        assertTrue(c.getValue("net").note.contains("12ms")); assertEquals("50%", c.getValue("phone").value)
        assertEquals("끊김", FxHud.cells(hudIn(relay = null)).first { it.id == "net" }.value)
    }

    @Test fun `못 받는 이유 문장`() {
        assertEquals("노트북과 연결이 없어요", FxHud.whyNoState(null, "power", null))
        assertTrue(FxHud.whyNoState(listOf("cmd"), "power", null)!!.contains("옛 버전"))
        assertNull(FxHud.whyNoState(listOf("power"), "power", null)); assertNotNull(FxHud.whyNoState(listOf("power"), "power", "disabled"))
        assertTrue(FxHud.landscape(2400, 1080)); assertFalse(FxHud.landscape(1080, 2400))
    }

    @Test
    fun `다른 앱을 쓰는 동안에는 폰을 당겨도 아무 일도 하지 않는다`() {
        assertEquals(false, FxFling.listens(on = true, canSend = true, appVisible = false))
        assertEquals(true, FxFling.listens(on = true, canSend = true, appVisible = true))
        assertEquals(false, FxFling.listens(on = false, canSend = true, appVisible = true))
    }
}
