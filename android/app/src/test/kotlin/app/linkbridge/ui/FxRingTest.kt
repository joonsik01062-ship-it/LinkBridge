package app.linkbridge.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 미래 도구 항목이 '미래' 묶음에만 있고 마우스 묶음과 섞이지 않는지, 눌렀을 때 맞는 화면 이름으로 연결되는지 본다. */
class FxRingTest {
    private val ids = listOf("fx_hud", "fx_auto", "fx_fling", "fx_pen", "fx_clap", "fx_presence")
    private val env = DialModel.Env({ null }, hasGyro = true)

    private fun group(mode: RingMode, id: String, h: RingHost = object : RingHost {}) =
        DialModel.resolve(RingCatalog.build(mode, h), env).filterIsInstance<DialAction.Group>().first { it.id == id }

    @Test
    fun `미래 도구는 두 링의 미래 도구 묶음에 있고 마우스 묶음에는 없다`() {
        for (mode in RingMode.values()) {
            val fut = group(mode, "g_future_tools").children().map { it.id }
            for (i in ids) assertTrue(i in fut, "[$mode] $i")
            val mouse = group(mode, "g_mouse").children().map { it.id }
            for (i in ids) assertTrue(i !in mouse, "[$mode] 마우스 묶음에 $i")
            assertTrue("holo" in fut && "holo" !in DialModel.allIds(listOf(group(mode, "g_window"))), "[$mode] 홀로그램 창은 미래 도구 묶음에만")
        }
    }

    @Test
    fun `항목을 누르면 해당 화면 이름으로 openFx 가 불린다`() {
        val got = ArrayList<String>()
        val host = object : RingHost { override fun openFx(page: String) { got += page } }
        val items = RingCatalog.fxItems(host)
        for (a in items.filterIsInstance<DialAction.Run>()) a.run.invoke()
        assertEquals(listOf("hud", "auto", "fling", "pen", "clap", "presence"), got)
    }
}
