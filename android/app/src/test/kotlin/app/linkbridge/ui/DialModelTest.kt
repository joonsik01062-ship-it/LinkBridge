package app.linkbridge.ui

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DialModelTest {
    private fun near(a: Float, b: Float, eps: Float = 0.01f) = assertTrue(abs(a - b) <= eps, "$a != $b")

    private val screens = listOf(360 to 640, 384 to 854, 412 to 915, 480 to 1040, 640 to 360, 800 to 360, 854 to 384, 915 to 412)

    /** 화면(dp; density 1)마다 모든 칸 수·왼손 모드에서 겹치지 않고 48dp 이상으로 화면 안에 들어가는지 좌표로 확인한다. 위 60dp 는 [나가기] 자리다. */
    @Test
    fun `옆 반원 링은 세로·가로 화면에서 겹치지 않고 손가락 크기이며 화면 안에 있다`() {
        for ((w, h) in screens) for (n in 1..DialModel.SLOTS) for (right in listOf(false, true)) for (inset in listOf(0f, 32f)) {
            val where = "${w}x$h ${n}칸 오른쪽=$right 여백 $inset"
            val g = DialModel.ringLayout(w, h, 1f, right, left = inset, top = 60f, right = inset)
            assertTrue(g.item >= 48f && g.center >= 48f, "$where 항목 ${g.item}")
            // 처음 위치에서 보이는 칸만(나머지는 돌려야 나온다)
            val slots = (0 until n).filter { DialModel.alphaAt(DialModel.angle(it, n, DialModel.home(n)), n) > 0.02f }.map { g.slot(it, n) }
            assertEquals(minOf(n, DialModel.VISIBLE), slots.size, where)
            assertTrue(g.cx - g.center / 2 >= inset && g.cx + g.center / 2 <= w - inset, "$where 가운데 단추")
            for ((i, p) in slots.withIndex()) {
                assertTrue(p.first - g.item / 2 >= inset && p.first + g.item / 2 <= w - inset, "$where ${i}번 가로 ${p.first}")
                assertTrue(p.second - g.item / 2 >= 60f && p.second + g.item / 2 <= h, "$where ${i}번 세로 ${p.second}")
                for (j in i + 1 until slots.size) assertTrue(hypot(p.first - slots[j].first, p.second - slots[j].second) >= g.item, "$where $i-$j 겹침")
                assertTrue(hypot(p.first - g.cx, p.second - g.cy) >= (g.item + g.center) / 2, "$where ${i}번이 가운데 단추와 겹침")
            }
        }
    }

    @Test
    fun `1단계 링은 옆에 붙어 화면의 절반을 넘지 않고 왼손 모드면 좌우가 뒤집힌다`() {
        for ((w, h) in screens) {
            val l = DialModel.ringLayout(w, h, 1f, false, top = 60f)
            assertTrue(l.cx + l.outer <= w / 2f + 0.5f, "${w}x$h ${l.cx + l.outer}")
            val r = DialModel.ringLayout(w, h, 1f, true, top = 60f)
            for (i in 0 until 6) {
                near(r.slot(i, 6).first, w - l.slot(i, 6).first)
                near(r.slot(i, 6).second, l.slot(i, 6).second)
            }
        }
    }

    @Test
    fun `0번 칸이 맨 위이고 아래로 내려가며 적으면 엄지 높이에 모인다`() {
        val g = DialModel.ringLayout(412, 915, 1f)
        val ys = (0 until 6).map { g.slot(it, 6).second }
        assertEquals(ys.sorted(), ys)
        near(g.cy, 915 / 2f)
        near(g.slot(0, 6).second, g.cy - g.radius); near(g.slot(5, 6).second, g.cy + g.radius)
        near(g.slot(0, 1).second, g.cy); near(g.slot(1, 3).second, g.cy)
    }

    @Test
    fun `아래로 돌리면 칸이 손가락을 따라가고 한 바퀴 돌면 제자리이며 모든 칸이 한 번씩 나온다`() {
        for (n in 5..DialModel.SLOTS) {
            var o = DialModel.home(n)
            val a0 = DialModel.angle(1, n, o)
            near(DialModel.angle(1, n, DialModel.dragged(o, 10f, n)), a0 + 10f)
            val seen = HashSet<Int>()
            fun alpha(i: Int) = DialModel.alphaAt(DialModel.angle(i, n, o), n)
            repeat(n) {
                (0 until n).filterTo(seen) { alpha(it) >= 0.99f }
                assertEquals(minOf(n, DialModel.VISIBLE), (0 until n).count { alpha(it) > 0.02f }, "$n 칸")
                o = DialModel.dragged(o, DialModel.STEP_DEG, n)
            }
            assertEquals(n, seen.size)
            near(o, DialModel.home(n))
            // 반대쪽으로 넘어가는 순간에는 안 보여서 갑자기 튀지 않는다
            for (k in 0..100) { val p = k / 100f * n; for (i in 0 until n) if (kotlin.math.abs(kotlin.math.abs(DialModel.angle(i, n, p)) - n / 2f * DialModel.STEP_DEG) < 0.01f) near(DialModel.alphaAt(DialModel.angle(i, n, p), n), 0f, 0.02f) }
        }
        assertFalse(DialModel.rotates(3)); assertTrue(DialModel.rotates(5)); assertFalse(DialModel.hasHidden(6)); assertTrue(DialModel.hasHidden(7))
    }

    @Test
    fun `왼손 모드에서도 손가락 각도는 아래로 갈수록 커지고 놓으면 칸에 맞는다`() {
        for (right in listOf(false, true)) {
            val g = DialModel.ringLayout(412, 915, 1f, right)
            for (i in 0 until 5) { val (x, y) = g.slot(i, 6); near(g.fingerAngle(x, y), DialModel.angle(i, 6, DialModel.home(6)), 0.1f) }
        }
        near(DialModel.snap(2.4f, 0f, 5), 2f); near(DialModel.snap(2.4f, 0f, 7), 2.5f); near(DialModel.snap(2f, 100f, 5), 6f); near(DialModel.snap(2.5f, -8f, 7), 0.5f)
    }

    @Test
    fun `글자는 동그라미에 들어가는 만큼 커지고 11 아래로는 안 간다`() {
        near(DialModel.fitText(listOf(1f), 80f, 11f, 17f), 17f)
        val s = DialModel.fitText(listOf(1f, 4.5f, 3f), 80f, 11f, 17f)
        assertTrue(s in 12f..16.5f, "$s")
        near(DialModel.fitText(listOf(20f), 60f, 11f, 17f), 11f)
    }

    @Test
    fun `큰 기능에서 작은 기능까지 가는 길을 찾고 없어진 묶음에서는 멈춘다`() {
        val tree = listOf(DialAction.Group("a", "a", "") { listOf(DialAction.Group("b", "b", "") { listOf(DialAction.Run("c", "c", "") {}) }) })
        assertEquals(listOf("a", "b"), DialModel.pathTo(tree, "b"))
        assertEquals(emptyList(), DialModel.pathTo(tree, "none"))
        assertEquals(listOf("a", "b"), DialModel.walk(tree, listOf("a", "b")).map { it.id })
        assertEquals(listOf("a"), DialModel.walk(tree, listOf("a", "gone")).map { it.id })
    }

    @Test
    fun `노트북이 막는 키 조합은 막힌 것으로 판정한다`() {
        assertTrue(DialModel.keyBlocked(KeySpec("Tab", listOf("alt"))))
        assertTrue(DialModel.keyBlocked(KeySpec("F4", listOf("alt"))))
        assertTrue(DialModel.keyBlocked(KeySpec("Delete", listOf("ctrl", "alt"))))
        assertTrue(DialModel.keyBlocked(KeySpec("Escape", listOf("ctrl"))))
        assertTrue(DialModel.keyBlocked(KeySpec("r", listOf("meta"))))
        assertFalse(DialModel.keyBlocked(KeySpec("c", listOf("ctrl"))))
        assertFalse(DialModel.keyBlocked(KeySpec("Escape")))
        assertFalse(DialModel.keyBlocked(KeySpec("z", listOf("ctrl", "shift"))))
    }

    @Test
    fun `목록 걸러내기는 막힌 키·없는 화면·자이로 없는 기기의 항목을 뺀다`() {
        val all = listOf(
            DialAction.Keys("ok", "복사", "복사", listOf(KeySpec("c", listOf("ctrl")))),
            DialAction.Keys("alt", "창전환", "창 전환", listOf(KeySpec("Tab", listOf("alt")))),
            DialAction.Open("a", "있음", "있음", "app.linkbridge.A"),
            DialAction.Open("b", "없음", "없음", "app.linkbridge.B"),
            DialAction.Toggle(DialModel.ID_AIR, { "공중" }, "공중", { false }, {}),
            DialAction.Run("quit", "종료", "종료") {},
        )
        val noGyro = DialModel.filter(all, { it.endsWith(".A") }, hasGyro = false).map { it.id }
        assertEquals(listOf("ok", "a", "quit"), noGyro)
        val gyro = DialModel.filter(all, { it.endsWith(".A") }, hasGyro = true).map { it.id }
        assertEquals(listOf("ok", "a", DialModel.ID_AIR, "quit"), gyro)
    }

    @Test
    fun `공중 마우스는 데드존 안의 떨림을 버리고 방향이 맞다`() {
        near(AirMouseMath.dead(0.03f), 0f); near(AirMouseMath.dead(-0.03f), 0f)
        near(AirMouseMath.dead(0.14f), 0.10f); near(AirMouseMath.dead(-0.14f), -0.10f)
        // 떨림(작은 값)은 움직임 0
        val still = AirMouseMath.delta(0.02f, 0.03f, -0.03f, 0, 0.02f, 1f)
        near(still.first, 0f); near(still.second, 0f)
        // 오른쪽으로 돌림(z 음수) → dx 양수. 위로 들기(x 양수, 세로 기본) → dy 음수(위)
        val right = AirMouseMath.delta(0f, 0f, -1f, 0, 0.02f, 1f)
        assertTrue(right.first > 0f); near(right.second, 0f)
        val up = AirMouseMath.delta(1f, 0f, 0f, 0, 0.02f, 1f)
        assertTrue(up.second < 0f)
        // 속도 배율 비례
        near(AirMouseMath.delta(0f, 0f, -1f, 0, 0.02f, 2f).first, right.first * 2f, 0.001f)
        // 가로 모드(90°)는 세로 움직임이 y 축에서, 180°는 부호 반대
        assertTrue(AirMouseMath.delta(0f, 1f, 0f, 1, 0.02f, 1f).second < 0f)
        assertTrue(AirMouseMath.delta(1f, 0f, 0f, 2, 0.02f, 1f).second > 0f)
        // 시간 간격이 이상하면(0 이하·0.5초 초과) 버린다
        assertEquals(0f to 0f, AirMouseMath.delta(0f, 0f, -5f, 0, 0f, 1f))
        assertEquals(0f to 0f, AirMouseMath.delta(0f, 0f, -5f, 0, 0.6f, 1f))
    }

    private fun env(unsupported: Set<String> = emptySet(), gyro: Boolean = true) =
        DialModel.Env({ if (it in unsupported) DialModel.WHY_NOT_ALLOWED else null }, gyro)

    private fun tree() = listOf(
        DialAction.Group("g_keys", "키", "키 묶음") {
            listOf(
                DialAction.Keys("copy", "복사", "복사", listOf(KeySpec("c", listOf("ctrl")))),
                DialAction.Keys("win", "창", "금지", listOf(KeySpec("r", listOf("meta")))),
            )
        },
        DialAction.Group("g_blocked", "전부 금지", "비어야 사라진다") {
            listOf(DialAction.Keys("cad", "cad", "금지", listOf(KeySpec("Delete", listOf("ctrl", "alt")))))
        },
        DialAction.Group("g_win", "창", "창 묶음") {
            listOf(DialAction.Open("layout", "화면 나누기", "x", "app.linkbridge.LayoutActivity"))
        },
        DialAction.Open("web", "웹", "x", "app.linkbridge.WebControlActivity"),
        DialAction.Toggle(DialModel.ID_AIR, { "공중" }, "x", { false }, {}),
        DialAction.Run("quit", "끝내기", "x") {},
    )

    @Test
    fun `링은 막힌 키 조합을 빼고 안쪽이 빈 묶음은 없앤다`() {
        val r = DialModel.resolve(tree(), env())
        assertEquals(listOf("g_keys", "g_win", "web", "air", "quit"), r.map { it.id })
        val keys = (r[0] as DialAction.Group).children()
        assertEquals(listOf("copy"), keys.map { it.id })
    }

    @Test
    fun `못 쓰는 이동 항목과 센서 항목은 빠지지 않고 한 단어 이유가 붙은 회색 항목이 된다`() {
        val r = DialModel.resolve(tree(), env(unsupported = setOf("app.linkbridge.WebControlActivity", "app.linkbridge.LayoutActivity"), gyro = false))
        val web = r.first { it.id == "web" } as DialAction.Disabled
        assertEquals(DialModel.WHY_NOT_ALLOWED, web.reason)
        val air = r.first { it.id == "air" } as DialAction.Disabled
        assertEquals(DialModel.WHY_NO_SENSOR, air.reason)
        val inner = (r.first { it.id == "g_win" } as DialAction.Group).children()
        assertTrue(inner.single() is DialAction.Disabled) // 묶음 안도 조용히 사라지지 않는다
        assertTrue(r.all { (it as? DialAction.Disabled)?.reason?.let { w -> w.isNotBlank() && !w.contains(' ') } != false })
    }

    @Test
    fun `링은 두 단계까지이고 항목 아이디는 겹치지 않는다`() {
        val r = DialModel.resolve(tree(), env())
        val ids = DialModel.allIds(r)
        assertEquals(ids.size, ids.toSet().size)
        for (g in r.filterIsInstance<DialAction.Group>()) assertTrue(g.children().none { it is DialAction.Group }, "묶음 안에 묶음 금지")
        assertEquals(3, DialModel.leafCount(r) - 2) // copy + layout(회색 아님) + web + air + quit = 5
    }

    @Test
    fun `위아래 반전은 세로 움직임 부호만 뒤집는다`() {
        val a = AirMouseMath.delta(0f, 1f, -1f, 1, 0.02f, 1f)
        val b = AirMouseMath.delta(0f, 1f, -1f, 1, 0.02f, 1f, invertY = true)
        near(b.first, a.first); near(b.second, -a.second)
        assertTrue(a.second != 0f)
    }
}
