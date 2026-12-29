package app.linkbridge.ui

import app.linkbridge.ui.PhoneAiModel.Get
import app.linkbridge.ui.PhoneAiModel.Power
import app.linkbridge.ui.PhoneAiModel.Ui
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PhoneAiCardTest {
    @Test fun `받지 않았으면 말로 조작 화면에 아무것도 보이지 않는다`() {
        for (g in Get.entries - Get.READY) assertEquals("", aiLine(Ui(g)))
    }

    @Test fun `안 켜졌으면 정해 둔 답만 한다고 알린다`() {
        for (p in listOf(Power.FAILED, Power.STOPPED, Power.NO_MEMORY)) assertTrue("안 켜졌어요" in aiLine(Ui(Get.READY, power = p)))
        assertTrue("켜는 중" in aiLine(Ui(Get.READY, power = Power.LOADING)))
        assertTrue("CPU" in aiLine(Ui(Get.READY, power = Power.ON)))
        assertTrue("쉬어요" in aiLine(Ui(Get.READY, power = Power.ON, gpu = true), ready = false))
        assertEquals("폰 안의 AI 켜짐", aiLine(Ui(Get.READY, power = Power.ON, gpu = true)))
    }

    @Test fun `오래 걸리면 알린다`() {
        assertEquals("", aiSlow(3)); assertTrue("1분" in aiSlow(30)); assertTrue("너무 오래" in aiSlow(120))
    }
}
