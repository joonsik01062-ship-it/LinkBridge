package app.linkbridge.core

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StopWordRulesTest {
    private fun r(word: String, conf: String) = """{"result":[{"conf":0.5,"end":1.0,"start":0.5,"word":"그"},{"conf":$conf,"end":2.0,"start":1.0,"word":"$word"}],"text":"그 $word"}"""

    @Test fun `확실한 이지스만 멈춘다`() {
        assertTrue(StopWordRules.heard(r("이지스", "1.000000")))
        assertFalse(StopWordRules.heard(r("이지스", "0.51")))
        assertFalse(StopWordRules.heard(r("이거", "1.0")))
        assertFalse(StopWordRules.heard("""{"text":""}"""))
    }

    @Test fun `비슷한 소리를 말할 때는 켜지 않는다`() {
        for (t in listOf("이지스를 켰어요", "이제 시작할게요", "이 지역", "리스트를 지웠어요")) assertFalse(StopWordRules.safeFor(t), t)
        assertTrue(StopWordRules.safeFor("노트북 화면을 켰어요"))
    }

    @Test fun `메모리가 모자라면 올리지 않는다`() {
        assertTrue(StopWordRules.roomFor(3_000_000_000L, false))
        assertFalse(StopWordRules.roomFor(700_000_000L, false))
        assertFalse(StopWordRules.roomFor(3_000_000_000L, true))
    }

    @Test fun `압축 파일이 밖에 쓰지 못한다`() {
        val root = File("/tmp/m")
        assertNull(StopWordRules.inside(root, "../x"))
        assertNull(StopWordRules.inside(root, "a/../../x"))
        assertEquals(File(root, "a/b"), StopWordRules.inside(root, "a/b"))
    }
}
