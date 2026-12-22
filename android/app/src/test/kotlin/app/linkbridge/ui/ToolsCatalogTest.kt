package app.linkbridge.ui

import app.linkbridge.core.ToolDeck
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 도구 탭 기능 카드와 덱 구역표([ToolDeck])가 맞는지: 빠짐·중복·기본값·너무 긴 제목. */
class ToolsCatalogTest {
    private val entries = buildToolEntries()
    private val ids = entries.map { it.id }

    @Test fun `기능 아이디는 겹치지 않고 조종 도구 아이디와도 겹치지 않는다`() {
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ids.none { it.startsWith(ToolDeck.CONTROL_PREFIX) })
    }

    @Test fun `모든 기능 카드는 정확히 한 구역에 있고 구역표에 없는 카드가 없다`() {
        assertEquals(ToolDeck.ITEMS.values.flatten().toSet(), ids.toSet())
        assertEquals(ToolDeck.ITEMS.values.sumOf { it.size }, ids.size)
    }

    @Test fun `바로 쓰기 기본값은 모두 실제 기능이다`() {
        val known = ids.toSet() + ControlTools.ALL.map { ToolDeck.CONTROL_PREFIX + it.id }
        assertTrue(known.containsAll(ToolDeck.DEFAULTS), "없는 기본값 ${ToolDeck.DEFAULTS - known}")
    }

    @Test fun `구역 이름과 줄 제목은 짧다`() {
        for (z in ToolDeck.Zone.entries) assertTrue(z.title.length <= 8, z.title)
        for (e in entries) assertTrue(e.title.length <= 20, "줄 제목이 길어요: ${e.title}")
    }
}
