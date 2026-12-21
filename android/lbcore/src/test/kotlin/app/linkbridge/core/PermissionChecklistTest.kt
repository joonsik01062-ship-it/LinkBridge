package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PermissionChecklistTest {
    private val all = PermissionChecklist.Id.entries

    @Test fun everyIdHasExactlyOneItem() {
        assertEquals(all.toSet(), PermissionChecklist.ITEMS.map { it.id }.toSet())
        assertEquals(all.size, PermissionChecklist.ITEMS.size)
    }

    @Test fun summary() {
        assertEquals(3, PermissionChecklist.missingRequired(emptyMap()))
        val req = PermissionChecklist.ITEMS.filter { it.required }.associate { it.id to true }
        assertEquals(0, PermissionChecklist.missingRequired(req))
        assertTrue(PermissionChecklist.summary(req).contains("모두 됐어요"))
        assertEquals("모두 허용됐어요", PermissionChecklist.summary(all.associateWith { true }))
        assertTrue(PermissionChecklist.summary(emptyMap()).contains("3개"))
    }

    @Test
    fun `처음에는 필수 3개만 보이고 펼치면 모두 보인다`() {
        assertEquals(3, PermissionChecklist.visible(false).size)
        assertTrue(PermissionChecklist.visible(false).all { it.required })
        assertEquals(PermissionChecklist.ITEMS.size, PermissionChecklist.visible(true).size)
        assertEquals(PermissionChecklist.ITEMS.size - 3, PermissionChecklist.optionalCount())
    }
}
