package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse

class ToolNavTest {
    @Test fun recentKeepsNewestFirstUniqueMax6() {
        var r = emptyList<String>()
        for (id in listOf("a", "b", "c", "a", "d", "e", "f", "g")) r = RecentUse.push(r, id)
        assertEquals(listOf("g", "f", "e", "d", "a", "c"), r)
    }

    @Test fun recentIgnoresBlankAndRoundTrips() {
        assertEquals(listOf("a"), RecentUse.push(listOf("a"), " "))
        assertEquals(listOf("x", "y"), RecentUse.decode(RecentUse.encode(listOf("x", "y"))))
        assertEquals(emptyList(), RecentUse.decode(null))
        assertEquals(listOf("x"), RecentUse.decode("x,,x, "))
    }

    @Test fun recentDropsUnknownIds() {
        assertEquals(listOf("a"), RecentUse.known(listOf("gone", "a"), setOf("a", "b")))
    }

    @Test fun navSearchFindsByNameAliasInitialsAndEmptyIsNone() {
        assertTrue(NavTargets.search("").isEmpty())
        for (q in listOf("음성", "말", "마이크", "책상", "눕히기", "마우스")) assertTrue(NavTargets.search(q).any { it.id == "voice_flat" }, q)
        assertEquals("open_screen", NavTargets.search("화면 열기").first().id)
        assertTrue(NavTargets.search("권한").any { it.id == "set_perm" })
        assertTrue(NavTargets.search("ㄱㅎ ㅈㄱ").any { it.id == "set_perm" })
        assertTrue(NavTargets.search("기기 추가").any { it.id == "dev_pair" })
        assertTrue(NavTargets.search("zzzz없는것").isEmpty())
    }

    @Test fun navTargetsAreWellFormed() {
        val tabs = setOf(NavTargets.DEVICES, NavTargets.CONTROL, NavTargets.TOOLS, NavTargets.SETTINGS)
        assertEquals(NavTargets.ALL.size, NavTargets.ALL.map { it.id }.toSet().size)
        for (t in NavTargets.ALL) {
            assertTrue(t.tab in tabs, t.id)
            assertTrue(t.title.length <= 20, "제목이 길어요: ${t.title}")
            assertFalse(t.where.isBlank())
        }
    }
}
