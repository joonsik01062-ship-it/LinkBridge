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
}
