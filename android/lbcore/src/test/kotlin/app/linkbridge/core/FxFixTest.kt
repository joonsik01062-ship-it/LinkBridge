package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 미래 도구 실기기 보고 수정: 눕히면↔세우면 양방향, 보낸 결과 표시, 박수 한 번 알림, 작은 박수. */
class FxFixTest {
    /** [t0] 부터 3초 동안 같은 자세를 먹이고 바뀐 모드를 돌려준다. */
    private fun hold(e: FxContextEngine, t0: Long, y: Float, z: Float): List<FxMode> =
        (0 until 150).mapNotNull { e.feed(t0 + it * 20L, 0f, y, z, 0f, null, null) }

    @Test fun `세웠다 눕히면 마우스로, 다시 세우면 돌아온다`() {
        val tools = FxContextEngine()
        var prev = tools.mode
        var toPad = false
        for (m in hold(tools, 0, 9.8f, 0.5f) + hold(tools, 5000, 0f, 9.8f)) { if (FxFlip.toPad(prev, m)) toPad = true; prev = m }
        assertTrue(toPad, "눕혔는데 마우스로 안 넘어감")

        val pad = FxContextEngine()
        var wasFlat = false
        var back = false
        for (m in hold(pad, 0, 0f, 9.8f) + hold(pad, 5000, 9.8f, 0.5f)) { if (m == FxMode.FLAT) wasFlat = true; if (FxFlip.back(wasFlat, m)) back = true }
        assertTrue(back, "다시 세웠는데 안 돌아옴")
    }

    @Test fun `눕힌 채로 켜거나 눕힌 적 없이 세우면 화면이 튀지 않는다`() {
        assertFalse(FxFlip.toPad(FxMode.UNKNOWN, FxMode.FLAT))
        assertTrue(FxFlip.alreadyFlat(true, FxMode.UNKNOWN, FxMode.FLAT)) // 눕힌 채 켰다: 방법을 알려 준다
        assertFalse(FxFlip.alreadyFlat(false, FxMode.UNKNOWN, FxMode.FLAT) || FxFlip.alreadyFlat(true, FxMode.UPRIGHT, FxMode.FLAT))
        assertFalse(FxFlip.back(false, FxMode.UPRIGHT))
        assertTrue(FxFlip.raised(50f)) // 손에 든 각도
        assertFalse(FxFlip.raised(20f))
    }

    @Test fun `승인 대기와 거절은 실행했다고 하지 않는다`() {
        assertTrue("아직 실행 안 됨" in FxSendText.line(FxSendText.Phase.WAITING, ""))
        assertTrue("'글과 명령 실행'을 켜지 않았어요" in FxSendText.line(FxSendText.Phase.ERROR, "노트북에서 '글과 명령 실행'을 켜지 않았어요."))
    }

    @Test fun `작은 박수 두 번도 듣고 한 번째를 알려 준다`() {
        val c = FxClapDetector()
        var t = 0L
        var fired = false
        var one = false
        fun feed(rms: Float, ms: Long) { repeat((ms / 20).toInt()) { if (c.feed(t, rms)) fired = true; t += 20 } }
        feed(0.005f, 500); feed(0.08f, 40); feed(0.005f, 100)
        one = c.heard == 1
        feed(0.005f, 200); feed(0.08f, 40); feed(0.005f, 800)
        assertTrue(one); assertTrue(fired)
    }

    @Test fun `모니터가 하나면 좌우는 화면 절반, 그 밖은 가득`() {
        val one = listOf(LayoutMessages.Monitor(0, true, 1920, 1080))
        val box = WinBox("1", "창", "a.exe", false, 100, 100, 500, 500)
        assertEquals(Cell(0, 0, 5000, 10000), HoloModel.placeFor(one, box, AirSide.LEFT)!!.second)
        assertEquals(Cell(5000, 0, 5000, 10000), HoloModel.placeFor(one, box, AirSide.RIGHT)!!.second)
        assertEquals(Cell(0, 0, 10000, 10000), HoloModel.placeFor(one, box, null)!!.second)
    }

    @Test fun `폰 자세를 바꾼 직후 잠깐 멈추면 휙이 된다`() {
        val d = FxFlingDetector()
        var t = 0L
        var got: FxFlingKind? = null
        fun feed(ay: Float, az: Float, ms: Long) { repeat((ms / 20).toInt()) { d.feed(t, 0f, ay, az)?.let { got = it }; t += 20 } }
        feed(0f, 9.81f, 600)   // 눕혀 들고 있다가
        feed(9.81f, 0f, 1500)  // 세워 들고 1.5초 멈춤
        feed(9.81f + 14f, 0f, 120); feed(9.81f - 10f, 0f, 120); feed(9.81f, 0f, 400)
        assertEquals(FxFlingKind.PUSH, got)
    }
}
