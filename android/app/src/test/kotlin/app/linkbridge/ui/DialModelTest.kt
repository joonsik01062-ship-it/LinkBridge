package app.linkbridge.ui

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DialModelTest {
    private fun near(a: Float, b: Float, eps: Float = 0.01f) = assertTrue(abs(a - b) <= eps, "$a != $b")

    @Test
    fun `각도 변화는 경계를 넘어도 짧은 쪽으로 계산한다`() {
        near(DialModel.deltaDeg(170f, -170f), 20f)
        near(DialModel.deltaDeg(-170f, 170f), -20f)
        near(DialModel.deltaDeg(10f, 40f), 30f)
        near(DialModel.angleDeg(10f, 0f, 0f, 0f), 0f)
        near(DialModel.angleDeg(0f, 10f, 0f, 0f), 90f) // 화면 좌표: 아래쪽이 +90°
        near(DialModel.angleDeg(0f, -10f, 0f, 0f), -90f)
    }

    @Test
    fun `항목이 보이는 개수는 최대 6개이고 간격이 넓으면 줄어든다`() {
        val step = DialModel.stepDeg(radiusPx = 400f, itemPx = 140f, gapPx = 16f)
        near(step, 30f) // 넓은 링은 150/5 = 30° 로 6개
        assertEquals(6, DialModel.visibleCount(16, step))
        assertEquals(3, DialModel.visibleCount(3, step)) // 항목이 적으면 그만큼만
        val tight = DialModel.stepDeg(radiusPx = 200f, itemPx = 140f, gapPx = 16f) // 좁은 링: 겹치지 않으려면 더 벌려야
        assertTrue(tight > 30f)
        assertTrue(DialModel.visibleCount(16, tight) in 4..5)
        assertEquals(90f, DialModel.stepDeg(50f, 140f, 16f)) // 아예 못 들어가면 90°
        assertEquals(0, DialModel.visibleCount(0, 30f))
    }

    @Test
    fun `offset 이 정수면 그 항목이 첫 슬롯에 오고 한 칸씩 돌면 한 칸 밀린다`() {
        val n = 12; val step = 30f; val vis = 6
        near(DialModel.itemAngle(0, 0f, n, step, vis), -75f)
        near(DialModel.itemAngle(5, 0f, n, step, vis), 75f)
        near(DialModel.itemAngle(1, 1f, n, step, vis), -75f)
        near(DialModel.itemAngle(5, 1f, n, step, vis), 45f)
        // 돌아 이어짐: 0번 항목은 한 칸 돌면 첫 슬롯 바로 앞(-105°)이며 보이지 않는다
        val prev = DialModel.itemAngle(0, 1f, n, step, vis)
        near(prev, -105f)
        assertFalse(DialModel.isVisible(prev, step))
        // 끝까지 돌면 맨 끝 항목이 앞에서 다시 나온다
        val a = DialModel.itemAngle(11, 0f, n, step, vis)
        assertFalse(DialModel.isVisible(a, step)) // 11번은 슬롯 밖(-105°)
        near(a, -105f)
        // 항목 6개가 보이는 상태는 항상 정확히 6개(+가장자리 흐린 것 제외)
        for (k in 0 until n) {
            val shown = (0 until n).count { abs(DialModel.itemAngle(it, k.toFloat(), n, step, vis)) <= 75.01f }
            assertEquals(6, shown, "offset=$k")
        }
    }

    @Test
    fun `항목이 한 화면에 다 들어가면 가운데에 모아 두고 돌지 않는다`() {
        val a0 = DialModel.itemAngle(0, 0f, 3, 30f, 3)
        val a2 = DialModel.itemAngle(2, 7f, 3, 30f, 3)
        near(a0, -30f); near(a2, 30f)
    }

    @Test
    fun `오른쪽 배치는 링 각도를 좌우 거울로 뒤집고 위아래는 그대로 둔다`() {
        near(DialModel.screenAngle(30f, false), 30f)
        near(DialModel.screenAngle(0f, true), 180f)
        near(DialModel.screenAngle(-75f, true), -105f) // 위쪽(−)은 위쪽에 남는다
        near(DialModel.screenAngle(75f, true), 105f)
        near(DialModel.fabCenterX(1000, true, 44f), 956f)
        near(DialModel.fabCenterX(1000, false, 44f), 44f)
    }

    @Test
    fun `돌린 방향으로 항목이 따라오고 offset 은 항목 수 안으로 감긴다`() {
        near(DialModel.offsetAfterDrag(0f, 30f, 30f), -1f) // 손가락이 아래로 30° 돌면 항목이 한 칸 아래로(offset 감소)
        near(DialModel.wrapOffset(-1f, 12), 11f)
        near(DialModel.wrapOffset(13.5f, 12), 1.5f)
        near(DialModel.wrapOffset(5f, 0), 0f)
        assertEquals(3, DialModel.snapTarget(2.6f, 0f))
        assertEquals(2, DialModel.snapTarget(2.4f, 0f))
        assertEquals(5, DialModel.snapTarget(2.4f, 12f)) // 빠르게 던지면 더 간다(최대 4칸까지 반영)
        assertEquals(-2, DialModel.snapTarget(2.0f, -100f)) // 상한 4칸
    }

    @Test
    fun `가장자리 항목은 흐려진다`() {
        near(DialModel.alphaFor(0f, 30f), 1f)
        near(DialModel.alphaFor(75f, 30f), 1f)
        near(DialModel.alphaFor(82.5f, 30f), 0.5f)
        near(DialModel.alphaFor(-90f, 30f), 0f)
    }

    @Test
    fun `링 반지름은 화면 밖으로 안 나가고 너무 좁으면 null`() {
        // 세로 폰 1080x2200 px, 중심 x=130, 항목 140px, 여백 24px
        val p = DialModel.ringRadius(1080, 2200, 130f, 140f, 24f, 450f, 220f)!!
        near(p, 450f) // 최대값
        // 가로 폰 2200x1080: 세로가 제약(1080/2 - 70 - 24 = 446, sin75 로 나눔 → 약 462 > 450)
        val l = DialModel.ringRadius(2200, 1080, 130f, 140f, 24f, 600f, 220f)!!
        assertTrue(l * kotlin.math.sin(Math.toRadians(75.0)).toFloat() + 70f + 24f <= 540f + 0.5f)
        // 가장 위 항목이 화면 안에 있다
        assertEquals(null, DialModel.ringRadius(1080, 400, 130f, 140f, 24f, 450f, 220f))
        // 가로 폭이 좁으면 오른쪽 제약
        val n = DialModel.ringRadius(500, 2200, 130f, 140f, 24f, 450f, 100f)!!
        assertTrue(130f + n + 70f + 24f <= 500f + 0.5f)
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
