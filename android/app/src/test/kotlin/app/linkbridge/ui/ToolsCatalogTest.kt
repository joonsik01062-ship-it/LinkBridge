package app.linkbridge.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 도구 탭 묶음 표: 아이디 중복·접힌 기능 이름 오타·너무 긴 제목(줄바꿈 위험)을 막는다. */
class ToolsCatalogTest {
    private val cats = buildToolCategories()

    @Test fun `기능 아이디는 겹치지 않고 조종 도구 아이디와도 겹치지 않는다`() {
        val ids = cats.flatMap { c -> c.entries.map { it.id } }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ids.none { it.startsWith("ctl:") })
    }

    @Test fun `접어 둔 기능은 모두 실제 기능이고 묶음마다 보이는 기능이 남는다`() {
        for (c in cats) {
            val ids = c.entries.map { it.id }.toSet()
            assertTrue(ids.containsAll(c.advancedIds), "${c.id}: 없는 접힘 아이디 ${c.advancedIds - ids}")
            assertTrue(c.entries.size - c.advancedIds.size >= 3, "${c.id}: 보이는 기능이 너무 적어요")
        }
    }

    @Test fun `묶음은 5개 이하이고 제목과 줄 제목은 짧다`() {
        assertTrue(cats.size <= 5)
        for (c in cats) {
            assertTrue(c.title.length <= 16, c.title)
            for (e in c.entries) assertTrue(e.title.length <= 20, "줄 제목이 길어요: ${e.title}")
        }
    }
}
