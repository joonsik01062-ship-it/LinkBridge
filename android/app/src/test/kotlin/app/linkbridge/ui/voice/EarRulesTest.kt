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

    @Test fun answerVolumeStaysInTheRangeTheUserAskedFor() {
        for (max in listOf(15, 25, 100, 150)) for (noisy in listOf(true, false, null)) for (now in 1..max) {
            val v = answerVolume(now, max, noisy) ?: now
            assert(v * 100 >= max * 29 && v * 100 <= max * 56) { "$now/$max $noisy -> $v" }
        }
        assertEquals(null, answerVolume(0, 15, true))
        assertEquals(8, answerVolume(15, 15, true))
        assertEquals(5, answerVolume(15, 15, false))
        assertEquals(6, answerVolume(15, 15, null))
    }
}
