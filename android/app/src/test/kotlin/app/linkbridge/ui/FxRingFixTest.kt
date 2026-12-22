package app.linkbridge.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FxRingFixTest {
    @Test fun `목록이 바뀐 뒤 누르면 새 항목이 실행된다`() {
        var ran = false
        var items: List<DialAction> = listOf(DialAction.Disabled("a", "가", "설명", "꺼짐"))
        val press = { RingNav.current(items, 0) }
        items = listOf(DialAction.Run("a", "가", "설명") { ran = true })
        (press() as DialAction.Run).run()
        assertEquals(true, ran)
        assertNull(RingNav.current(items, 3))
    }
}
