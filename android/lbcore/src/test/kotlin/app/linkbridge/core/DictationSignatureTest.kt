package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DictationSignatureTest {
    private fun feedAll(vararg s: String) = s.fold(Dictation.State()) { a, b -> Dictation.feed(a, b) }

    @Test fun `이어 붙이기와 줄 바꿔`() {
        assertEquals("안녕하세요 반갑습니다", feedAll("안녕하세요", "반갑습니다").text)
        assertEquals("안녕하세요\n반갑습니다", feedAll("안녕하세요 줄 바꿔 반갑습니다").text)
        assertEquals("가\n나\n다", feedAll("가", "줄바꿈", "나", "엔터", "다").text)
        assertEquals("가\n", feedAll("가 줄 바꿔").text)
    }

    @Test fun `지워는 방금 덩어리 또는 전체`() {
        assertEquals("가", feedAll("가", "나", "지워").text)
        assertEquals("가 나", feedAll("가", "나", "지워 줘", "나").text)
        assertEquals("", feedAll("가", "나", "다 지워").text)
        assertEquals("", feedAll("지워").text) // 비어 있어도 안전
        assertEquals("지워야 해요", feedAll("지워야 해요").text) // 문장 속 단어는 명령이 아니다
    }

    @Test fun `고친 글과 보낼 수 있는지`() {
        assertEquals("고침", Dictation.edited("고침").text)
        assertTrue(Dictation.edited("").isEmpty)
        assertFalse(Dictation.sendable(Dictation.State()))
        assertTrue(Dictation.sendable(feedAll("가")))
        assertFalse(Dictation.sendable(Dictation.edited("가".repeat(4001))))
    }

    private fun line(vararg xy: Float) = xy.toList().chunked(2).map { Signature.Pt(it[0], it[1]) }

    @Test fun `서명 맞추기는 줄이기만 하고 여백을 둔다`() {
        val big = listOf(line(100f, 100f, 1100f, 400f))
        val f = Signature.fit(big, 640, 8f)!!
        assertEquals(640, maxOf(f.width, f.height)); assertTrue(f.lineWidth in 2f..8f)
        val first = f.strokes[0][0]; assertEquals(Signature.PADDING, first.x); assertEquals(Signature.PADDING, first.y)
        val small = Signature.fit(listOf(line(0f, 0f, 100f, 50f)), 640, 8f)!!
        assertEquals(112, small.width); assertEquals(62, small.height); assertEquals(8f, small.lineWidth) // 커지지 않는다
    }

    @Test fun `잉크가 없으면 만들지 않는다`() {
        assertNull(Signature.fit(emptyList(), 640, 8f))
        assertNull(Signature.fit(listOf(line(5f, 5f, 6f, 6f)), 640, 8f))
        assertFalse(Signature.hasInk(listOf(line(1f, 1f))))
        assertNotNull(Signature.fit(listOf(line(0f, 0f, 30f, 30f)), 180, 8f))
    }
}
