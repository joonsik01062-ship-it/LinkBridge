package app.linkbridge.core.link

import kotlin.test.Test
import kotlin.test.assertEquals

class LinkDuplicateTest {
    private val w = 10_000L

    @Test fun newWinsWhenOldIsOlderThanWindow() =
        assertEquals(Winner.NEW, duplicateWinner(11_000, true, false, w))

    @Test fun newWinsWhenSameDialer() =
        assertEquals(Winner.NEW, duplicateWinner(100, true, true, w))

    @Test fun oldWinsWhenOldWasDialedBySmallerId() =
        assertEquals(Winner.OLD, duplicateWinner(100, true, false, w))

    @Test fun newWinsWhenNewWasDialedBySmallerId() =
        assertEquals(Winner.NEW, duplicateWinner(100, false, true, w))
}
