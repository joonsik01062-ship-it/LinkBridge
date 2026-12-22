package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ToolDeckTest {
    /** 덱 개편 전 도구 탭에 있던 기능 아이디 전부(44개). 하나라도 빠지면 기능이 사라진 것이다. */
    private val legacy = listOf(
        "pagesend", "opensearch", "clipsend", "pocket", "dictation", "signature", "throw", "preflight", "bigsend", "pushinbox",
        "guard", "watch", "perf", "rescue", "focus", "approve", "doctor", "sched", "voicerule", "situation",
        "find", "snap", "vault", "vaultadmin", "summon",
        "speech", "coach", "macro", "quiz", "notice", "baton", "capsule", "errorhelper",
        "cutout", "color", "object", "sticker", "knock", "noise", "textcap", "livecolor", "objimg", "posture", "handremote",
    )

    @Test fun everyOldFeatureLandsInExactlyOneZone() {
        val all = ToolDeck.ITEMS.values.flatten()
        assertEquals(all.size, all.toSet().size)
        for (id in legacy) assertEquals(1, ToolDeck.ITEMS.values.count { ToolDeck.canonical(id) in it }, id)
        assertEquals(legacy.map(ToolDeck::canonical).toSet(), all.toSet())
        assertEquals(6, ToolDeck.Zone.entries.size)
    }

    @Test fun mergedIdsAreCarriedOver() {
        assertEquals(listOf("color", "object", "sched", "vault"), ToolDeck.migrate(listOf("livecolor", "color", "objimg", "voicerule", "vaultadmin", "vault")))
        for ((old, new) in ToolDeck.MERGED) {
            assertTrue(ToolDeck.ITEMS.values.none { old in it }, old)
            assertEquals(ToolDeck.zoneOf(new), ToolDeck.zoneOf(old))
        }
    }

    @Test fun lessUsedItemsAreUnderMoreAndEachZoneFrontStaysShort() {
        for (id in ToolDeck.MORE) assertTrue(id.startsWith(ToolDeck.CONTROL_PREFIX) || ToolDeck.ITEMS.values.any { id in it }, id)
        for ((z, ids) in ToolDeck.ITEMS) if (z != ToolDeck.Zone.CONTROL) assertTrue(ids.count { !ToolDeck.isMore(it) } in 3..6, z.id)
        for (id in ToolDeck.DEFAULTS) assertTrue(!ToolDeck.isMore(id), id)
        assertEquals("pagesend", ToolDeck.canonical("opensearch"))
        assertEquals("capsule", ToolDeck.canonical("baton"))
        assertEquals("coach", ToolDeck.canonical("speech"))
        assertEquals("find", ToolDeck.canonical("summon"))
    }

    @Test fun quickStartsWithDefaultsForNewUser() {
        val known = legacy.toSet() + "ctl:touchpad"
        assertEquals(listOf("bigsend", "pagesend", "pocket", "find", "guard", "ctl:touchpad"), ToolDeck.quick(emptyList(), emptyList(), known))
    }

    @Test fun quickPutsPinsThenRecentsThenDefaults() {
        val known = setOf("color", "quiz", "bigsend", "pagesend", "pocket", "find", "guard", "ctl:web", "ctl:touchpad")
        assertEquals(
            listOf("color", "quiz", "ctl:web", "bigsend", "pagesend", "pocket"),
            ToolDeck.quick(listOf("livecolor", "gone"), listOf("quiz", "color", "ctl:web"), known),
        )
        assertEquals(ToolDeck.SLOTS, ToolDeck.quick(known.toList(), emptyList(), known).size)
    }

    @Test fun pinningStopsAtSlots() {
        val six = listOf("a", "b", "c", "d", "e", "f")
        assertNull(ToolDeck.togglePin(six, "g"))
        assertEquals(six - "a", ToolDeck.togglePin(six, "a"))
        assertEquals(listOf("sched"), ToolDeck.togglePin(emptyList(), "voicerule"))
        assertEquals(emptyList(), ToolDeck.togglePin(listOf("voicerule"), "sched"))
    }

    @Test fun routesToZoneAndExpandedItem() {
        assertEquals(ToolDeck.Route(ToolDeck.Zone.SEND, "pushinbox"), ToolDeck.route("pushinbox"))
        assertEquals(ToolDeck.Route(ToolDeck.Zone.FIND, "vault"), ToolDeck.route("vaultadmin"))
        assertEquals(ToolDeck.Route(ToolDeck.Zone.CONTROL, null), ToolDeck.route(ToolDeck.zoneTarget(ToolDeck.Zone.CONTROL)))
        assertEquals(ToolDeck.Route(null, null), ToolDeck.route(""))
        assertEquals(ToolDeck.Route(null, null), ToolDeck.route("nothing"))
    }
}
