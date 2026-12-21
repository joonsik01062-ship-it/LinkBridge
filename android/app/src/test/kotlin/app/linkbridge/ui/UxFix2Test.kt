package app.linkbridge.ui

import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class UxFix2Test {
    @Test
    fun `허용필요 회색 항목은 노트북 탭과 스위치 이름을 말한다`() {
        val t = RingWhy.explain("web", "웹\n조작", DialModel.WHY_NOT_ALLOWED, "웹 조작으로 이동")
        assertTrue(LaptopLabels.WEB in t && LaptopLabels.TAB_CONTROL in t, t)
        val a = RingWhy.explain("audio", "소리\n받기", DialModel.WHY_NOT_ALLOWED, "x")
        assertTrue(LaptopLabels.AUDIO in a, a)
    }

    @Test
    fun `연결필요나 모르는 항목은 기존 문구`() {
        assertTrue("(연결필요)" in RingWhy.explain("web", "웹\n조작", DialModel.WHY_NO_LINK, "d"))
        assertTrue("(허용필요)" in RingWhy.explain("unknown", "무엇", DialModel.WHY_NOT_ALLOWED, "d"))
    }

    @Test
    fun `링으로 돌아온 마우스 화면은 미래 터치가 꺼졌다고 한 번만 알린다`() {
        DialReturn.futureWasOn = true
        assertFalse(DialReturn.futureOffNotice(returned = false, nowOn = false)) // 돌아온 게 아니면 안 알린다
        assertTrue(DialReturn.futureOffNotice(returned = true, nowOn = false))
        assertFalse(DialReturn.futureOffNotice(returned = true, nowOn = false)) // 한 번만
        DialReturn.futureWasOn = false
        assertFalse(DialReturn.futureOffNotice(returned = true, nowOn = false)) // 원래 꺼져 있었으면 안 알린다
    }

    @Test
    fun `링 소리 항목은 멈춘 상태에서 다시 재생 라벨`() {
        val host = object : RingHost {
            override fun audioReason(): String? = null
            override fun audioRunning() = true
            override fun audioPaused() = true
        }
        val env = DialModel.Env({ null }, hasGyro = true)
        val a = leaves(DialModel.resolve(RingCatalog.build(RingMode.PAD, host), env)).first { it.id == "audio" }
        assertEquals("다시\n재생", a.label())
    }
    private fun leaves(list: List<DialAction>): List<DialAction> = list.flatMap { if (it is DialAction.Group) leaves(it.children()) else listOf(it) }
}
