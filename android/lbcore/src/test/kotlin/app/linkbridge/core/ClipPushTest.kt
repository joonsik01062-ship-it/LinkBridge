package app.linkbridge.core

import app.linkbridge.core.link.LinkFrames
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ClipPushTest {
    private fun parse(s: String) = ClipPush.parse(s.toByteArray())

    @Test fun onlyPlainShortTextIsTaken() {
        assertEquals("안녕\n\"노트북\"", parse("{\"text\":\"안녕\\n\\\"노트북\\\"\"}"))
        for (bad in listOf("", "[]", "{}", "{\"text\":\"\"}", "{\"text\":1}", "{\"text\":\"a\",\"x\":1}")) assertEquals(null, parse(bad), bad)
        assertEquals(null, parse("{\"text\":\"" + "a".repeat(ClipPush.MAX_BYTES + 1) + "\"}"))
    }

    @Test fun laptopToPhoneOnly() {
        assertTrue(MsgType.CLIP_PUSH in LinkFrames.IN && MsgType.CLIP_PUSH !in LinkFrames.OUT)
    }
}
