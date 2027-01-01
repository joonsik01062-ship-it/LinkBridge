package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals

class VoiceSeekTest {
    private val f = listOf(VoiceStep(VoiceOp.MEDIA, "seekf"))

    @Test fun `10초라고 말하면 10초를 보낸다`() {
        for (t in listOf("10초 앞으로", "십 초 앞으로 가 줘", "이지스 10초 건너뛰어"))
            assertEquals(listOf(VoiceStep(VoiceOp.SEEK, "forward", 10)), VoiceSeek.exact(f, t), t)
        assertEquals(listOf(VoiceStep(VoiceOp.SEEK, "back", 10)), VoiceSeek.exact(listOf(VoiceStep(VoiceOp.MEDIA, "seekb")), "십초 뒤로"))
    }

    @Test fun `초를 말하지 않았거나 다른 초면 그대로 둔다`() {
        for (t in listOf("앞으로 감아", "5초 앞으로", "110초 앞으로", "이십 초 앞으로", "이 십초 앞으로")) assertEquals(f, VoiceSeek.exact(f, t), t)
    }
}
