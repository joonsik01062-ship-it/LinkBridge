package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QuickMessagesTest {
    private fun png(w: Int, h: Int, extra: Int = 0): ByteArray {
        val head = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13, 0x49, 0x48, 0x44, 0x52)
        fun be(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
        return head + be(w) + be(h) + ByteArray(9) + ByteArray(extra)
    }

    @Test fun `글 보내기 모양과 한도`() {
        val o = Json.parseObject(QuickMessages.text("q1", QuickMessages.Kind.TYPE_TEXT, "안녕\n하세요")!!)
        assertEquals(Json.Str("type_text"), o["kind"]); assertEquals(Json.Str("안녕\n하세요"), o["text"]); assertEquals(Json.Str("q1"), o["req"])
        assertNull(QuickMessages.text("q", QuickMessages.Kind.CLIP_TEXT, ""))
        assertNull(QuickMessages.text("q", QuickMessages.Kind.CLIP_TEXT, "a\u0007b"))
        assertNull(QuickMessages.text("q", QuickMessages.Kind.CLIP_TEXT, "가".repeat(4001)))
        assertNotNull(QuickMessages.text("q", QuickMessages.Kind.CLIP_TEXT, "가".repeat(4000)))
        assertNull(QuickMessages.text("q", QuickMessages.Kind.IMAGE_FILE, "x"))
    }

    @Test fun `그림 보내기 검사`() {
        assertNotNull(QuickMessages.image("q", QuickMessages.Kind.IMAGE_FILE, png(300, 100)))
        assertNull(QuickMessages.image("q", QuickMessages.Kind.IMAGE_FILE, png(0, 100)))
        assertNull(QuickMessages.image("q", QuickMessages.Kind.IMAGE_FILE, png(4001, 10)))
        assertNull(QuickMessages.image("q", QuickMessages.Kind.IMAGE_CLIP, png(10, 10, QuickMessages.MAX_PNG_BYTES)))
        assertNull(QuickMessages.image("q", QuickMessages.Kind.IMAGE_CLIP, byteArrayOf(1, 2, 3)))
        assertNull(QuickMessages.image("q", QuickMessages.Kind.CLIP_TEXT, png(10, 10)))
    }

    @Test fun `결과 읽기와 번호 대역과 중계 금지`() {
        val r = QuickMessages.parseResult("""{"req":"q1","status":"ok","message":"x"}""".toByteArray())!!
        assertTrue(r.ok); assertEquals("q1", r.req)
        assertNull(QuickMessages.parseResult("{}".toByteArray()))
        assertEquals(0x0901, MsgType.QUICK_SEND.value); assertEquals(MsgType.QUICK_RESULT, MsgType.fromValue(0x0902))
        assertTrue(MsgType.QUICK_SEND in app.linkbridge.core.link.LinkFrames.OUT && MsgType.QUICK_RESULT in app.linkbridge.core.link.LinkFrames.IN)
        assertFalse(app.linkbridge.core.relay.RelayRoutes.allowed(MsgType.QUICK_SEND))
        assertFalse(app.linkbridge.core.relay.RelayRoutes.allowed(MsgType.QUICK_RESULT))
        assertTrue(QuickMessages.easy("zzz").isNotEmpty())
    }

    @Test
    fun place_messages_and_progress_text() {
        val b = QuickMessages.imagePlace("q1", png(10, 10), 3)!!
        val o = Json.parseObject(b)
        assertEquals("image_place", (o["kind"] as Json.Str).v)
        assertEquals(3L, (o["of"] as Json.Num).asU64()!!.toLong())
        assertNull(QuickMessages.imagePlace("q1", png(10, 10), 0))
        assertNull(QuickMessages.imagePlace("q1", png(10, 10), 21))
        assertNull(QuickMessages.imagePlace("q1", byteArrayOf(1, 2, 3), 2))
        assertTrue(QuickMessages.isPlaceProgress("place_click") && QuickMessages.isPlaceProgress("place_count"))
        assertFalse(QuickMessages.isPlaceProgress("ok"))
        val r = QuickMessages.parseResult("""{"req":"q1","status":"place_click","next":2,"of":3}""".toByteArray())!!
        assertTrue(QuickMessages.placeProgressText(r, 3).startsWith("2/3"))
        assertEquals("place_cancel", (Json.parseObject(QuickMessages.placeCancel("q2"))["kind"] as Json.Str).v)
    }
}
