package app.linkbridge.core

import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AirPointerTest {
    private val ident = floatArrayOf(1f, 0f, 0f, 0f)
    // 세계: 동(x)·북(y)·위(z). 폰이 평평하게 놓이고 윗변이 북쪽을 향한 자세가 항등.
    private fun yawLeft(deg: Float) = AirMath.axisAngle(0f, 0f, 1f, deg)      // 위쪽 축 주위 반시계(위에서 볼 때) = 왼쪽으로 돌기
    private fun tiltUp(deg: Float) = AirMath.axisAngle(1f, 0f, 0f, deg)       // 장치 X 축 주위: 윗변이 올라감

    @Test fun `항등 자세에서 윗변은 북쪽 수평을 가리킨다`() {
        val (yaw, pitch) = AirMath.yawPitch(AirMath.pointing(ident, AirAxis.TOP))
        assertTrue(abs(yaw) < 1e-3 && abs(pitch) < 1e-3)
    }

    @Test fun `윗변을 들면 고도가 오르고 왼쪽으로 돌면 방위각이 줄어든다`() {
        val (_, p) = AirMath.yawPitch(AirMath.pointing(tiltUp(20f), AirAxis.TOP))
        assertTrue(abs(p - 20f) < 0.01f, "$p")
        val (y, _) = AirMath.yawPitch(AirMath.pointing(yawLeft(15f), AirAxis.TOP))
        assertTrue(abs(y + 15f) < 0.01f, "$y")
    }

    @Test fun `뒷면으로 가리키기는 화면을 위로 두면 아래를 향하고 세우면 수평이다`() {
        val flat = AirMath.yawPitch(AirMath.pointing(ident, AirAxis.BACK))
        assertTrue(abs(flat.second + 90f) < 0.01f)
        val upright = AirMath.axisAngle(1f, 0f, 0f, 90f) // 폰을 세움: 윗변이 위, 뒷면이 북쪽
        val (yaw, pitch) = AirMath.yawPitch(AirMath.pointing(upright, AirAxis.BACK))
        assertTrue(abs(pitch) < 0.01f && abs(yaw) < 0.01f, "$yaw $pitch")
    }

    @Test fun `각도 감기는 180도 경계를 짧은 쪽으로`() {
        assertEquals(-170f, AirMath.wrap180(190f), 1e-4f)
        assertEquals(170f, AirMath.wrap180(-190f), 1e-4f)
        assertEquals(180f, AirMath.wrap180(180f), 1e-4f)
    }

    private fun feedStatic(aim: AirAim, q: FloatArray, from: Long, n: Int): AirPos? {
        var last: AirPos? = null
        for (i in 0 until n) aim.feed(from + i * 20L, q)?.let { last = it }
        return last ?: aim.current
    }

    @Test fun `기준 맞추기 첫 샘플은 화면 가운데`() {
        val aim = AirAim()
        assertEquals(AirPos(5000, 5000), aim.feed(0, tiltUp(10f)))
        assertTrue(aim.calibrated)
    }

    @Test fun `오른쪽으로 돌리면 점이 오른쪽 윗변을 들면 위로 간다`() {
        val aim = AirAim(); aim.feed(0, ident)
        val r = feedStatic(aim, yawLeft(-10f), 20, 200)!!   // 오른쪽으로 10도
        assertTrue(r.nx > 5000, "$r")
        val aim2 = AirAim(); aim2.feed(0, ident)
        val u = feedStatic(aim2, tiltUp(8f), 20, 200)!!
        assertTrue(u.ny < 5000 && abs(u.nx - 5000) < 50, "$u")
    }

    @Test fun `각도 범위 절반이면 끝까지 가고 범위를 넘으면 가장자리에 멈춘다`() {
        val aim = AirAim(); aim.feed(0, ident)
        val r = feedStatic(aim, yawLeft(-20f), 20, 400)!!   // spanX 40 의 절반
        assertTrue(r.nx in 9800..10000, "$r")
        val far = feedStatic(aim, yawLeft(-60f), 9000, 400)!!
        assertEquals(10000, far.nx)
    }

    @Test fun `민감도가 높으면 같은 각도로 더 멀리 간다`() {
        fun go(tf: Float): Int { val a = AirAim(); a.tf = tf; a.feed(0, ident); return feedStatic(a, yawLeft(-5f), 20, 300)!!.nx }
        assertTrue(go(1.6f) > go(1f) && go(1f) > go(0.6f))
    }

    @Test fun `가파르게 위를 보면 방위각이 불안정해 갱신하지 않는다`() {
        val aim = AirAim(); aim.feed(0, ident)
        assertNull(aim.feed(20, tiltUp(80f)))
    }

    @Test fun `손 떨림은 걸러져 가만히 있는 점은 새 위치를 안 낸다`() {
        val aim = AirAim(); aim.feed(0, ident)
        var emitted = 0
        for (i in 1..300) {
            val jitter = 0.15f * sin(i * 1.7f) // ±0.15도 떨림
            if (aim.feed(i * 20L, yawLeft(jitter)) != null) emitted++
        }
        assertEquals(0, emitted)
    }

    @Test fun `빠르게 움직이면 느리게 따라오지 않는다`() {
        val aim = AirAim(); aim.feed(0, ident)
        // 0.2초 동안 8도 휘저은 뒤 점이 이미 목표의 대부분에 와 있어야 한다
        var p: AirPos? = null
        for (i in 1..10) aim.feed(i * 20L, yawLeft(-0.8f * i))?.let { p = it }
        val target = 5000 + 8f / 40f * 10000
        assertTrue(p!!.nx > 5000 + (target - 5000) * 0.55f, "$p")
    }

    @Test fun `다시 맞추기는 지금 자세를 가운데로`() {
        val aim = AirAim(); aim.feed(0, ident)
        feedStatic(aim, yawLeft(-10f), 20, 100)
        aim.calibrate()
        assertEquals(AirPos(5000, 5000), aim.feed(5000, yawLeft(-10f)))
    }

    // ── 휘두르기 ──
    private fun pulse(sw: AirSwing, t0: Long, rightSeq: List<Float>, upSeq: List<Float>, fwdSeq: List<Float> = rightSeq.map { 0f }): AirDir? {
        var out: AirDir? = null
        for (i in rightSeq.indices) sw.feed(t0 + i * 20L, rightSeq[i], upSeq[i], fwdSeq[i])?.let { out = it }
        return out
    }
    private val spike = listOf(0f, 6f, 15f, 19f, 12f, 4f, -8f, -10f, -3f, 0f)
    private val zero = List(spike.size) { 0f }

    @Test fun `위로 휙 휘두르면 위 아래는 아래`() {
        assertEquals(AirDir.UP, pulse(AirSwing(), 0, zero, spike))
        assertEquals(AirDir.DOWN, pulse(AirSwing(), 0, zero, spike.map { -it }))
    }

    @Test fun `옆으로 휘두르면 좌우`() {
        assertEquals(AirDir.RIGHT, pulse(AirSwing(), 0, spike, zero))
        assertEquals(AirDir.LEFT, pulse(AirSwing(), 0, spike.map { -it }, zero))
    }

    @Test fun `작은 움직임과 걷는 흔들림은 무시`() {
        val noise = List(50) { 3.5f * sin(it * 0.9f) }
        assertNull(pulse(AirSwing(), 0, noise, noise.map { it * 0.8f }, noise))
    }

    @Test fun `느리게 천천히 올리면 휘두르기가 아니다`() {
        val slow = List(60) { 9f } // 1.2초 동안 계속 9 m/s²
        val sw = AirSwing()
        assertNull(pulse(sw, 0, zero.let { List(60) { 0f } }, slow))
    }

    @Test fun `대각선처럼 두 축이 비슷하면 버린다`() {
        assertNull(pulse(AirSwing(), 0, spike, spike))
    }

    @Test fun `앞으로 찌르는 움직임은 방향이 아니다`() {
        assertNull(pulse(AirSwing(), 0, spike.map { it * 0.4f }, spike.map { it * 0.5f }, spike))
    }

    @Test fun `휘두른 뒤 되돌리는 반대 가속은 쉬는 시간이라 두 번 알리지 않는다`() {
        val sw = AirSwing()
        assertEquals(AirDir.UP, pulse(sw, 0, zero, spike))
        // 곧바로(0.3초 뒤) 반대로 세게 되돌림
        assertNull(pulse(sw, 300, zero, spike.map { -it }))
        // 쉬는 시간이 지나면 다시 인식
        assertEquals(AirDir.DOWN, pulse(sw, 3000, zero, spike.map { -it }))
    }

    @Test fun `중력 필터는 정지 상태에서 0에 수렴한다`() {
        val g = GravityFilter()
        var v = floatArrayOf(0f, 0f, 0f)
        repeat(200) { v = g.feed(0.2f, 0.1f, 9.81f) }
        assertTrue(abs(v[0]) < 0.05f && abs(v[2]) < 0.05f)
    }

    // ── 엔진 ──
    private fun engine(): AirWandEngine = AirWandEngine().also { it.onRotation(0, 1f, 0f, 0f, 0f) }

    @Test fun `엔진은 회전에 따라 이동을 내고 첫 회전은 가운데`() {
        val e = AirWandEngine()
        val first = e.onRotation(0, 1f, 0f, 0f, 0f)
        assertEquals(listOf<WandOut>(WandOut.Move(AirPos(5000, 5000))), first)
    }

    @Test fun `휘두르는 동안 점은 팔과 함께 튀지 않고 휘두르기 직전 위치를 대상으로 삼는다`() {
        val e = engine()
        // 0.4초 정지(약간의 이동 없이) 뒤 휘두르기 시작: 그사이 팔이 많이 돌아가 버림
        var t = 20L
        repeat(20) { e.onRotation(t, 1f, 0f, 0f, 0f); t += 20 }
        val startT = t
        var swing: WandOut.Swing? = null
        val moves = ArrayList<WandOut.Move>()
        for (i in spike.indices) {
            val q = yawLeft(-3f * i) // 휘두르는 중 팔이 따라 돌아감
            e.onRotation(t, q[0], q[1], q[2], q[3]).filterIsInstance<WandOut.Move>().let { moves += it }
            for (o in e.onAccel(t, 0f, 0f, spike[i])) { if (o is WandOut.Swing) swing = o; if (o is WandOut.Move) moves += o }
            t += 20
        }
        val s = assertNotNull(swing)
        assertEquals(AirDir.UP, s.dir)
        // 확정 시 대상 위치는 시작 전 위치(가운데 근처), 팔이 돌아간 오른쪽 끝이 아니다
        assertTrue(abs(s.pos.nx - 5000) < 200, "${s.pos}")
        assertTrue(startT > 0)
        // 가속이 문턱을 넘기 전의 첫 두세 샘플은 이미 나갔을 수 있지만, 확정 때 되돌린 위치가 마지막이고 그 뒤로는 이동이 멈춘다
        assertTrue(abs(moves.last().pos.nx - 5000) < 200, "$moves")
        assertTrue(moves.size <= 4, "$moves")
    }

    @Test fun `기준을 맞추기 전에는 휘두르기를 받지 않는다`() {
        val e = AirWandEngine()
        assertTrue(e.onAccel(0, 0f, 19f, 0f).isEmpty())
    }

    @Test fun `모드별 동작 표는 모든 방향이 채워지고 키는 노트북이 막지 않는 것뿐`() {
        for (m in WandMode.values()) for (d in AirDir.values()) {
            val a = AirActions.forSwing(m, d)
            assertTrue(a.label.isNotBlank())
            if (a is AirAction.Key) assertTrue(!FtKeyRule.blocked(a.key), "${m} ${d}")
        }
        assertEquals(AirAction.WinFront, AirActions.forSwing(WandMode.POINT, AirDir.UP))
        assertTrue(AirActions.forSwing(WandMode.PRESENT, AirDir.RIGHT).let { it is AirAction.Key && it.key.key == "ArrowRight" })
        assertEquals(4, AirActions.legend(WandMode.PRESENT).size)
    }

    @Test fun `민감도 설정은 각도 범위와 휘두르기 문턱에 반대로 작용한다`() {
        val e = AirWandEngine(); e.sensitivity = 5
        val hi = e.aim.tf to e.swing.tf
        e.sensitivity = 1
        val lo = e.aim.tf to e.swing.tf
        assertTrue(hi.first > lo.first && hi.second < lo.second)
    }

    // ── 센서 주기(8ms)·불규칙 dt: 필터는 표본 개수가 아니라 실제 타임스탬프 간격으로 동작해야 한다 ──
    private fun sweep(timesMs: List<Long>, degPerSec: Float): AirPos {
        val aim = AirAim(); aim.step = 1
        var last: AirPos? = null
        val t0 = timesMs.first()
        for (t in timesMs) {
            val q = yawLeft(-degPerSec * (t - t0) / 1000f) // 오른쪽으로 일정 속도 회전
            aim.feed(t, q)?.let { last = it }
        }
        return aim.current ?: last!!
    }

    @Test fun `표본 주기가 달라도(8ms·20ms) 같은 시각의 위치가 거의 같다`() {
        val fast = (0L..1000L step 8).toList() + 1000L
        val slow = (0L..1000L step 20).toList()
        val a = sweep(fast.distinct(), 20f); val b = sweep(slow, 20f)
        assertTrue(abs(a.nx - b.nx) < 150, "8ms=${a.nx} 20ms=${b.nx}")
    }

    @Test fun `불규칙한 dt(6~10ms 흔들림·한 번 빠짐)에도 위치가 규칙적인 경우와 거의 같다`() {
        val reg = (0L..1000L step 8).toList()
        val jit = ArrayList<Long>(); var t = 0L; var s = 7L
        while (t <= 1000L) {
            jit += t
            s = s * 1103515245L + 12345L
            t += 6 + ((s ushr 16) % 5) // 6..10ms
            if (jit.size == 60) t += 40 // 한 번 40ms 빠짐
        }
        val a = sweep(reg, 20f); val b = sweep(jit, 20f)
        assertTrue(abs(a.nx - b.nx) < 200, "regular=${a.nx} jitter=${b.nx}")
    }

    @Test fun `같은 밀리초에 두 번 와도 나눗셈 오류 없이 유한한 값을 낸다`() {
        val aim = AirAim(); aim.step = 1
        aim.feed(100, ident)
        val p = aim.feed(100, yawLeft(-3f)) ?: aim.current!!
        aim.feed(100, yawLeft(-3f)); aim.feed(99, yawLeft(-4f)) // 시간이 거꾸로 가도 죽지 않는다
        assertTrue(p.nx in 0..10000 && aim.current!!.nx in 0..10000)
    }
}
