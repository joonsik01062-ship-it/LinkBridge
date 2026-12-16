package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SummonTest {
    @Test
    fun signed_message_matches_the_laptop_test_vector() {
        // lb-net/src/summon_tests.rs message_has_a_fixed_layout 와 같은 입력·같은 해시여야 한다.
        val m = Summon.signedMessage("r1", "fetch", "0:a.txt", ByteArray(32) { 7 })
        assertEquals(87, m.size)
        assertEquals("90bab25282a7cc789b6988a34eecf268a0bc277043b7c946cec952649878c6b3", Summon.hex(Summon.sha256(m)))
    }

    @Test
    fun begin_validates_and_replies_parse() {
        assertNotNull(Summon.begin("s1", "search", "보고서"))
        assertNull(Summon.begin("s1", "delete", "x"))
        assertNull(Summon.begin("s1", "fetch", ""))
        assertNull(Summon.begin("s1", "fetch", "a".repeat(301)))
        val nonce = ByteArray(32) { it.toByte() }
        val r = Summon.parse("""{"req":"s1","status":"challenge","nonce":"${java.util.Base64.getEncoder().encodeToString(nonce)}"}""".toByteArray())!!
        assertContentEquals(nonce, Summon.nonceOf(r))
        assertNull(Summon.nonceOf(Summon.parse("""{"status":"challenge","nonce":"AAAA"}""".toByteArray())!!))
        val it = Summon.items(Summon.parse("""{"status":"ok","items":[{"id":"0:a.pdf","name":"a.pdf","dir":"work","size":5,"mtime_ms":9}]}""".toByteArray())!!)
        assertEquals("0:a.pdf", it[0].id)
    }

    @Test
    fun assemble_checks_size_and_hash() {
        val data = ByteArray(50_000) { (it % 251).toByte() }
        val sha = Summon.hex(Summon.sha256(data))
        val f = Summon.fetchInfo(Summon.parse("""{"status":"ok","xfer":"ab","name":"x.pdf","size":50000,"sha256":"$sha","chunks":3}""".toByteArray())!!)!!
        val parts = listOf(data.copyOfRange(0, 24_576), data.copyOfRange(24_576, 49_152), data.copyOfRange(49_152, 50_000))
        assertContentEquals(data, Summon.assemble(f, parts))
        val bad = parts.toMutableList().also { it[1] = it[1].copyOf().also { b -> b[0] = (b[0] + 1).toByte() } }
        assertNull(Summon.assemble(f, bad))
        assertNull(Summon.assemble(f, parts.take(2)))
        assertNull(Summon.fetchInfo(Summon.parse("""{"status":"ok","xfer":"ab","name":"x","size":3000000,"sha256":"$sha","chunks":3}""".toByteArray())!!))
    }

    @Test
    fun names_are_flattened_and_statuses_are_easy() {
        assertEquals("passwd", Summon.safeName("../../etc/passwd"))
        assertEquals("a.pdf", Summon.safeName("C:\\x\\a.pdf"))
        assertEquals("summon.bin", Summon.safeName("..."))
        assertTrue(Summon.easy("too_big").contains("같은 Wi-Fi"))
        assertTrue(Summon.easy("not_enrolled").contains("등록"))
    }
}
