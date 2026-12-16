package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MacroSafeTest {
    private fun m(vararg s: MacroSafe.Step) = MacroSafe.Macro("m1", "아침", s.toList())

    @Test
    fun hotkey_allowlist_matches_laptop_rules() {
        assertEquals("ctrl+s", MacroSafe.normHotkey("Ctrl + S"))
        assertEquals("ctrl+shift+tab", MacroSafe.normHotkey("shift+ctrl+tab"))
        for (bad in listOf("enter", "ctrl+w", "alt+f4", "win+r", "delete", "ctrl", "ctrl+s+c", "", "ctrl++")) assertNull(MacroSafe.normHotkey(bad), bad)
        for (k in MacroSafe.HOTKEYS) assertEquals(k, MacroSafe.normHotkey(k))
    }

    @Test
    fun problems_are_reported_in_easy_words() {
        assertNull(MacroSafe.problem(m(MacroSafe.Step.Url("https://a.com"), MacroSafe.Step.Wait(3), MacroSafe.Step.Hotkey("ctrl+c"), MacroSafe.Step.Program("메모장"))))
        assertTrue(MacroSafe.problem(m(MacroSafe.Step.Url("file:///c:/x")))!!.contains("1번째"))
        assertTrue(MacroSafe.problem(m(MacroSafe.Step.Wait(0)))!!.contains("기다리는"))
        assertTrue(MacroSafe.problem(m(MacroSafe.Step.Hotkey("alt+f4")))!!.contains("단축키"))
        assertNotNull(MacroSafe.problem(MacroSafe.Macro("m1", " ", listOf(MacroSafe.Step.Wait(1)))))
        assertNotNull(MacroSafe.problem(m()))
        assertNull(MacroSafe.put("r1", m(MacroSafe.Step.Hotkey("win+r"))))
    }

    @Test
    fun put_roundtrips_through_the_listing_format() {
        val mac = m(MacroSafe.Step.Url("https://a.com"), MacroSafe.Step.Layout("notepad.exe", "", 0, 0, 800, 600), MacroSafe.Step.Wait(2))
        val put = Json.parseObject(MacroSafe.put("r1", mac)!!)
        val list = """{"req":"r2","op":"list","ok":true,"enabled":true,"supported":true,"programs":["메모장"],"running":null,"macros":[${(put["macro"] as Json).let { String(Json.Obj(mapOf("x" to it)).toBytes()).removePrefix("{\"x\":").removeSuffix("}") }}]}"""
        val l = MacroSafe.parseListing(list.toByteArray())!!
        assertEquals(listOf(mac), l.macros)
        assertEquals(listOf("메모장"), l.programs)
        assertTrue(l.enabled)
    }

    @Test
    fun progress_and_reply_parse() {
        val p = MacroSafe.parseProgress("""{"req":"r","op":"state","state":"asking","idx":2,"total":5,"message":"x"}""".toByteArray())!!
        assertEquals("asking", p.state); assertEquals(2, p.idx); assertEquals(5, p.total)
        assertEquals(true, MacroSafe.parseProgress("""{"req":"r","op":"state","state":"done","message":"끝","final":true}""".toByteArray())!!.final)
        assertEquals("disabled", MacroSafe.parseReply("""{"ok":false,"status":"disabled"}""".toByteArray())!!.status)
        assertTrue(MacroSafe.easy("disabled").contains("꺼져"))
        assertEquals("ask", (Json.parseObject(MacroSafe.run("r", "m1", true))).map.keys.first { it == "ask" })
    }
}
