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
        val placed = ToolDeck.ITEMS.values.flatten().flatMap(ToolDeck::partsOf)
        assertEquals(placed.toSet(), ids.toSet())
        assertEquals(placed.size, ids.size)
    }

    @Test fun `더 보기의 조종 아이디는 실제 조종 도구이고 조종 첫 줄은 짧다`() {
        val ctl = ControlTools.ALL.map { ToolDeck.CONTROL_PREFIX + it.id }
        assertTrue(ctl.containsAll(ToolDeck.MORE.filter { it.startsWith(ToolDeck.CONTROL_PREFIX) }))
        assertTrue(ctl.count { !ToolDeck.isMore(it) } in 3..6)
    }

    @Test fun `말로 조작과 눕히면 마우스는 떠오르는 말로 찾힌다`() {
        fun ids(q: String) = ControlTools.ALL.filter { app.linkbridge.core.ToolFilter.matches(q, it.title, it.purpose, it.keywords) }.map { it.id }
        for (q in listOf("음성", "말", "마이크", "책상")) assertTrue("voice" in ids(q), q)
        for (q in listOf("눕히기", "눕히면", "책상", "마우스")) assertTrue("fx" in ids(q), q)
    }

    @Test fun `합친 기능은 옛 이름과 옛 말로 찾힌다`() {
        for ((q, id) in listOf("검색" to "pagesend", "바통" to "capsule", "발표 타이머" to "coach", "소환" to "find", "휙 던지기" to "throw", "지킴이" to "guard", "지킴이" to "posture")) {
            val e = entries.first { it.id == id }
            assertTrue(app.linkbridge.core.ToolFilter.matches(q, e.title, e.purpose, e.keywords), "$q → $id")
        }
    }

    @Test fun `바로 쓰기 기본값은 모두 실제 기능이다`() {
        val known = ids.toSet() + ControlTools.ALL.map { ToolDeck.CONTROL_PREFIX + it.id }
        assertTrue(known.containsAll(ToolDeck.DEFAULTS), "없는 기본값 ${ToolDeck.DEFAULTS - known}")
    }

    @Test fun `구역 이름과 줄 제목은 짧다`() {
        for (z in ToolDeck.Zone.entries) assertTrue(z.title.length <= 8, z.title)
        for (e in entries) assertTrue(e.title.length <= 20 && bigTitle(e).length <= 20, "줄 제목이 길어요: ${e.title}")
    }

    @Test fun `작은 기능을 품은 줄은 따로 지은 큰 이름을 쓴다`() {
        for (big in ToolDeck.PARTS.keys) entries.first { it.id == big }.let { assertTrue(bigTitle(it) != it.title && bigPurpose(it) != it.purpose, big) }
    }
}
