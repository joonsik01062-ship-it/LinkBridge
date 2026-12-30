package app.linkbridge.ui.voice

import org.junit.Test
import kotlin.test.assertEquals

/** S25 Ultra 의 [듣기 검사]에서 잰 것을 지킨다. */
class EarRulesTest {
    private val all = listOf(EarKind.ON_DEVICE, EarKind.DEFAULT, EarKind.GOOGLE)

    @Test fun directListeningStartsWithTheDefaultRecognizer() {
        assertEquals(listOf(EarKind.DEFAULT, EarKind.ON_DEVICE, EarKind.GOOGLE), earOrder(all, piped = false))
        assertEquals(listOf(EarKind.ON_DEVICE, EarKind.DEFAULT, EarKind.GOOGLE), earOrder(all, piped = true))
        assertEquals(listOf(EarKind.ON_DEVICE), earOrder(listOf(EarKind.ON_DEVICE), piped = false))
    }

    @Test fun emptyFinalResultKeepsThePartialOnlyWhenPiped() {
        assertEquals(listOf("안녕 밝기만 올려 줘"), earHeard(emptyList(), "안녕 밝기만 올려 줘", piped = true))
        assertEquals(emptyList(), earHeard(emptyList(), "안녕 밝기", piped = false))
        assertEquals(emptyList(), earHeard(emptyList(), "", piped = true))
        assertEquals(listOf("안녕"), earHeard(listOf("안녕"), "안", piped = true))
    }
}
