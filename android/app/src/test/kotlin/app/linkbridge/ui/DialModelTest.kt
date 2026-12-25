package app.linkbridge.ui

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DialModelTest {
    private fun near(a: Float, b: Float, eps: Float = 0.01f) = assertTrue(abs(a - b) <= eps, "$a != $b")

    /** 화면(dp; density 1)마다 12칸·가운데·나가기가 겹치지 않고 48dp 이상으로 화면 안에 들어가는지 좌표로 확인한다. */
    @Test
    fun `12칸 링은 세로·가로 화면에서 겹치지 않고 손가락 크기이며 화면 안에 있다`() {
        // 작은 폰 ~ Galaxy Ultra(글자·화면 크게 설정 포함), 세로와 가로
        val screens = listOf(360 to 640, 384 to 854, 412 to 915, 480 to 1040, 640 to 360, 800 to 360, 854 to 384, 915 to 412)
        for ((w, h) in screens) for (inset in listOf(0f, 24f)) {
            val where = "${w}x$h 여백 $inset"
            // 노치: 세로는 위, 가로는 왼쪽
            val top = if (h > w) inset else 0f
            val left = if (h > w) 0f else inset
            val g = DialModel.ringLayout(w, h, 1f, left = left, top = top)
            assertTrue(g.item >= 48f, "$where 항목 ${g.item}")
            assertTrue(g.center >= 48f && g.exitH >= 48f, "$where 가운데 ${g.center}")
            val slots = (0 until DialModel.SLOTS).map { g.slot(it, DialModel.SLOTS) }
            for ((i, p) in slots.withIndex()) {
                assertTrue(p.first - g.item / 2 >= left && p.first + g.item / 2 <= w, "$where ${i}번 가로")
                assertTrue(p.second - g.item / 2 >= top && p.second + g.item / 2 <= h, "$where ${i}번 세로")
                for (j in i + 1 until slots.size) {
                    assertTrue(hypot(p.first - slots[j].first, p.second - slots[j].second) >= g.item, "$where $i-$j 겹침")
                }
                assertTrue(hypot(p.first - g.cx, p.second - g.cy) >= (g.item + g.center) / 2, "$where ${i}번이 가운데 단추와 겹침")
                assertTrue(p.second + g.item / 2 <= g.exitTop, "$where ${i}번이 나가기와 겹침")
            }
            assertTrue(g.exitTop + g.exitH <= h, "$where 나가기가 화면 밖: ${g.exitTop + g.exitH}")
        }
    }

    @Test
    fun `0번 칸은 12시이고 시계 방향으로 돈다`() {
        val g = DialModel.ringLayout(412, 915, 1f)
        near(g.slot(0, 12).first, g.cx); near(g.slot(0, 12).second, g.cy - g.radius)
        near(g.slot(3, 12).first, g.cx + g.radius); near(g.slot(3, 12).second, g.cy)
        near(g.slot(6, 12).second, g.cy + g.radius)
        near(g.slot(9, 12).first, g.cx - g.radius)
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
