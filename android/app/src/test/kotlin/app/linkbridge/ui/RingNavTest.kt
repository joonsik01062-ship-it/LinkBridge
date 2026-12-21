package app.linkbridge.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 링 상태 전이(열기·들어가기·뒤로·닫기·항목 누름 결과)를 고정한다. 사용자 보고: 링이 이전(루트)으로 가 버려 연속 사용이 어렵다. */
class RingNavTest {
    private val exists = { id: String -> id == "g_keys" || id == "g_future" }

    private fun toggle(keepOpen: Boolean = true) = DialAction.Toggle("t", { "t" }, "d", { false }, {}, keepOpen)
    private val keys = DialAction.Keys("copy", "복사", "d", listOf(KeySpec("c", listOf("ctrl"))))
    private val run = DialAction.Run("legend", "안내", "d") {}

    @Test
    fun `토글과 값 조절은 눌러도 같은 단계에 남는다`() {
        assertEquals(ClickOutcome.RUN_STAY, RingNav.outcome(toggle(), keepAfterAction = false))
        // 미래 터치 켜기·왼손 위치·카메라 손짓이 예전엔 닫히던 항목이다(RingCatalog 에서 keepOpen 으로 바꿈).
        val future = RingCatalog.futureItems(object : RingHost { override fun tiltOn() = true }).first { it.id == "future" }
        assertEquals(ClickOutcome.RUN_STAY, RingNav.outcome(future, false))
        val cam = RingCatalog.airVoiceItems(object : RingHost { override fun tiltOn() = true }).first { it.id == "ft_cam" }
        assertEquals(ClickOutcome.RUN_STAY, RingNav.outcome(cam, false))
    }

    @Test
    fun `일회성 동작은 동작 뒤 닫히고 동작 후 링 유지를 켜면 링 안에서 끝나는 것만 남는다`() {
        assertEquals(ClickOutcome.RUN_CLOSE, RingNav.outcome(keys, false))
        assertEquals(ClickOutcome.RUN_STAY, RingNav.outcome(keys, true))
        // 화면을 가리는 안내·이동은 유지 설정이어도 닫는다.
        assertEquals(ClickOutcome.RUN_CLOSE, RingNav.outcome(run, true))
        assertEquals(ClickOutcome.RUN_CLOSE, RingNav.outcome(DialAction.Open("web", "웹", "d", RingCatalog.CLS_WEB), true))
        assertEquals(ClickOutcome.RUN_CLOSE, RingNav.outcome(toggle(keepOpen = false), true)) // 키보드 패널처럼 링이 가리는 것
    }

    @Test
    fun `묶음 누르기는 들어가기, 위로는 뒤로, 못 쓰는 항목은 설명만 하고 링은 그대로다`() {
        assertEquals(ClickOutcome.ENTER_GROUP, RingNav.outcome(DialAction.Group("g", "g", "d") { emptyList() }, false))
        assertEquals(ClickOutcome.BACK, RingNav.outcome(DialAction.Back(), false))
        assertEquals(ClickOutcome.EXPLAIN, RingNav.outcome(DialAction.Disabled("x", "x", "d", "미지원"), true))
    }

    @Test
    fun `뒤로 가면 1단계에서 보던 위치로 돌아오고 맨 앞으로 튕기지 않는다`() {
        val n = RingNav()
        n.open(0, exists)
        val inGroup = n.enter("g_future", currentOffset = 4.0f) // 1단계를 4번 칸까지 돌려 둔 상태
        assertEquals(0f, inGroup) // 처음 들어가면 묶음은 맨 위부터
        assertEquals("g_future", n.groupId)
        val back = n.back(currentOffset = 3.0f) // 묶음 안에서는 3번 칸까지 돌려 봄
        assertEquals(4.0f, back)
        assertNull(n.groupId)
        assertEquals(3.0f, n.enter("g_future", 4.0f)) // 다시 들어가면 묶음에서 보던 위치
    }

    @Test
    fun `묶음 안에서 일회성 동작으로 닫혀도 곧 다시 열면 그 묶음과 위치로 열린다`() {
        val n = RingNav()
        n.open(1_000, exists)
        n.enter("g_keys", 2f)
        n.close(5_000, currentOffset = 1.5f)
        assertFalse(n.isOpen)
        assertEquals("g_keys", n.open(5_000 + 3_000, exists)) // 두 번 열면 직전 단계
        assertEquals(1.5f, n.offsetOf("g_keys"))
        assertEquals(2f, n.offsetOf(null))
    }

    @Test
    fun `오래 뒤에 열거나 묶음이 사라졌으면 1단계로 열린다`() {
        val n = RingNav()
        n.open(0, exists); n.enter("g_keys", 0f); n.close(1_000, 0f)
        assertNull(n.open(1_000 + RingNav.RESTORE_MS + 1, exists))
        n.enter("g_keys", 0f); n.close(100_000, 0f)
        assertNull(n.open(100_500) { false }) // 묶음이 없어졌다
    }

    @Test
    fun `1단계에서 닫은 뒤에는 1단계로 열리고 보던 위치를 기억한다`() {
        val n = RingNav()
        n.open(0, exists); n.remember(2.5f); n.close(10, 2.5f)
        assertNull(n.open(20, exists))
        assertEquals(2.5f, n.offsetOf(null))
    }

    @Test
    fun `닫혀 있을 때의 close 는 직전 기억을 덮지 않는다`() {
        val n = RingNav()
        n.open(0, exists); n.enter("g_keys", 0f); n.close(100, 0f)
        n.close(200, 0f) // 이미 닫힘
        assertEquals("g_keys", n.open(300, exists))
    }

    @Test
    fun `즐겨찾기는 각 단계 맨 앞으로 오고 위로 버튼은 늘 맨 앞이다`() {
        val a = DialAction.Run("a", "a", "d") {}; val b = DialAction.Run("b", "b", "d") {}; val c = DialAction.Run("c", "c", "d") {}
        assertEquals(listOf("c", "a", "b"), DialModel.orderFavorites(listOf(a, b, c), setOf("c")).map { it.id })
        assertEquals(listOf("back", "b", "a", "c"), DialModel.orderFavorites(listOf(DialAction.Back(), a, b, c), setOf("b")).map { it.id })
        assertEquals(listOf("a", "b", "c"), DialModel.orderFavorites(listOf(a, b, c), emptySet()).map { it.id })
        assertEquals(setOf("x"), DialModel.toggleFav(emptySet(), "x"))
        assertEquals(emptySet(), DialModel.toggleFav(setOf("x"), "x"))
    }

    @Test
    fun `링 밖을 짧게 눌렀을 때만 닫고 띠의 빈틈이나 끌었다 놓기는 닫지 않는다`() {
        // 중심 (100,300), 반지름 120, 항목 58px. 오른쪽 방향(0°)의 띠 위: x=220.
        assertTrue(DialModel.onRingBand(220f, 300f, 100f, 300f, 120f, 58f, 14f, 30f, false))
        assertFalse(DialModel.onRingBand(400f, 300f, 100f, 300f, 120f, 58f, 14f, 30f, false)) // 링 밖
        assertFalse(DialModel.onRingBand(-20f, 300f, 100f, 300f, 120f, 58f, 14f, 30f, false)) // 거리는 맞아도 호 밖(뒤쪽 180°)
        assertTrue(DialModel.onRingBand(-20f, 300f, 100f, 300f, 120f, 58f, 14f, 30f, true)) // 오른쪽 배치는 거울(항목이 왼쪽에)
        assertTrue(DialModel.tapOutsideCloses(3f, 8f, onBand = false))
        assertFalse(DialModel.tapOutsideCloses(3f, 8f, onBand = true))
        assertFalse(DialModel.tapOutsideCloses(60f, 8f, onBand = false)) // 돌릴 수 없는 목록에서 끌었다 놓음
    }
}
