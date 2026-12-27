package app.linkbridge.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 사용성 수정(docs/UX-수정.md): 링 이동 뒤 복귀, 발표 시작 한 번, 지휘봉 라벨, 미래 꺼짐 회색, 설정 값 요약. */
class UxFixTest {
    private val allOk = DialModel.Env({ null }, hasGyro = true)
    private fun ring(mode: RingMode, h: RingHost) = DialModel.resolve(RingCatalog.build(mode, h), allOk)
    private fun sub(r: List<DialAction>, id: String) = DialModel.walk(r, DialModel.pathTo(r, id)).last()
    private fun leaves(list: List<DialAction>): List<DialAction> = list.flatMap { if (it is DialAction.Group) leaves(it.children()) else listOf(it) }

    @Test fun `링 이동 뒤 되돌아오기는 세션 화면으로 갈 때만 빼고 표시한다`() {
        assertFalse(DialReturn.comeBackAfter(RingCatalog.CLS_PAD))
        assertFalse(DialReturn.comeBackAfter(RingCatalog.CLS_VIEW))
        assertTrue(DialReturn.comeBackAfter(RingCatalog.CLS_HOLO)) // 창 카드·확대에서 뒤로 나오면 돌아온다
        for (c in listOf(RingCatalog.CLS_LAYOUT, RingCatalog.CLS_WINDOWS, RingCatalog.CLS_WEB, RingCatalog.CLS_CMD)) assertTrue(DialReturn.comeBackAfter(c), c)
    }

    @Test fun `끝나는 중이고 표시가 있을 때만 돌아간다`() {
        assertTrue(DialReturn.shouldReturn(true, "app.linkbridge.TouchpadActivity", "dev1"))
        assertFalse(DialReturn.shouldReturn(false, "app.linkbridge.TouchpadActivity", "dev1")) // 회전 등
        assertFalse(DialReturn.shouldReturn(true, null, "dev1"))
        assertFalse(DialReturn.shouldReturn(true, "app.linkbridge.TouchpadActivity", ""))
    }

    @Test fun `발표 시작 항목은 허공 음성 묶음 맨 앞에 있고 미래 터치가 꺼져 있어도 누를 수 있다`() {
        var started = 0
        val on = object : RingHost { override fun startPresent() { started++ } }
        val off = object : RingHost { override fun futureOn() = false; override fun startPresent() { started++ } }
        for (h in listOf(on, off)) {
            val air = sub(ring(RingMode.PAD, h), "g_future_air").children()
            val first = air.first { it.id != "back" }
            assertEquals("ft_present", first.id)
            assertTrue(first is DialAction.Run)
            (first as DialAction.Run).run()
        }
        assertEquals(2, started)
    }

    @Test fun `센서가 없으면 발표 시작은 이유와 함께 회색`() {
        val h = object : RingHost { override fun wandReason() = "센서없음" }
        val a = leaves(ring(RingMode.PAD, h)).first { it.id == "ft_present" }
        assertTrue(a is DialAction.Disabled)
    }

    @Test fun `지휘봉 모드 라벨에 지휘봉이 두 번 나오지 않는다`() {
        val h = object : RingHost { override fun wandModeLabel() = "지휘봉" }
        val a = leaves(ring(RingMode.PAD, h)).first { it.id == "ft_wand_mode" }
        assertFalse(a.label().replace("\n", " ").contains("지휘봉 지휘봉"), a.label())
    }

    @Test fun `허공 포인터 설정은 링에서 열린다`() {
        var opened = 0
        val h = object : RingHost { override fun showAirSettings() { opened++ } }
        val a = leaves(ring(RingMode.PAD, h)).first { it.id == "ft_air_set" } as DialAction.Run
        a.run()
        assertEquals(1, opened)
    }

    @Test fun `미래 터치가 꺼져도 제스처 묶음 항목은 회색으로 잠기지 않는다`() {
        val h = object : RingHost { override fun futureOn() = false }
        val g = sub(ring(RingMode.PAD, h), "g_future")
        val kids = g.children()
        for (id in listOf("ft_sens", "ft_tilt", "ft_legend", "ft_more")) assertTrue(kids.first { it.id == id } !is DialAction.Disabled, id)
    }

    @Test fun `홀로그램 줄은 화면 열기 중 확대 스캔이 막히는 이유를 미리 보인다`() {
        val holo = ControlTools.ALL.first { it.id == "holo" }
        val s = ControlTools.status(holo, true)
        assertTrue(s is ControlTools.Status.GoHere && s.label.contains("확대 보기"))
    }

    @Test fun `설정 화면 값 요약`() {
        assertEquals("커서 속도 ×1.4 · 클릭 진동 켜짐 · 버튼 위치 왼쪽", PadValueSummary.mouse(3, true, false))
        assertTrue(PadValueSummary.mouse(99, false, true).contains("×4.0"))
        assertTrue(PadValueSummary.future(2, 9, "끔", "뒤로·앞으로", "끔").contains("미래 민감도 5"))
    }
}
