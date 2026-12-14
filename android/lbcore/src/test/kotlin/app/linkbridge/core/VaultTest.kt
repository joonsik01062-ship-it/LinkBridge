package app.linkbridge.core

import java.io.File
import java.nio.file.Files
import kotlin.test.*

class VaultTest {
    private fun tmp(): File = Files.createTempDirectory("lbvault").toFile()
    private fun sha(b: ByteArray) = VaultStore.sha256Hex(b)

    @Test fun msgTypes() {
        assertEquals(0x0B01, MsgType.VAULT_STATUS_REQUEST.value); assertEquals(0x0B07, MsgType.VAULT_RESTORE_RESULT.value)
        assertEquals(MsgType.VAULT_DATA, MsgType.fromValue(0x0B05))
        for (t in listOf(MsgType.VAULT_STATUS_REQUEST, MsgType.VAULT_STATUS, MsgType.VAULT_OFFER, MsgType.VAULT_WANT, MsgType.VAULT_DATA, MsgType.VAULT_RESTORE, MsgType.VAULT_RESTORE_RESULT))
            assertFalse(app.linkbridge.core.relay.RelayRoutes.allowed(t), "중계 금지: $t")
    }

    @Test fun addDedupeAndRead() {
        val s = VaultStore(tmp())
        val a = "v1".toByteArray(); val b = "v2!".toByteArray()
        assertTrue(s.add("e.txt", sha(a), 1, a, 1000))
        assertFalse(s.add("e.txt", sha(a), 1, a, 1001), "직전과 같은 내용은 중복")
        assertTrue(s.add("e.txt", sha(b), 2, b, 1002))
        assertTrue(s.add("e.txt", sha(a), 3, a, 1003), "A->B->A는 새 버전")
        assertEquals(3, s.versionsOf("e.txt").size)
        assertEquals(1003L, s.versionsOf("e.txt").first().receivedMs)
        assertContentEquals(a, s.read(sha(a)))
        assertNull(s.read("0".repeat(64)))
    }

    @Test fun rejectsBadHashAndTooBig() {
        val s = VaultStore(tmp())
        assertFalse(s.add("x", sha("a".toByteArray()), 0, "b".toByteArray(), 1))
        val big = ByteArray(VaultMessages.MAX_FILE + 1) { 1 }
        assertFalse(s.add("x", sha(big), 0, big, 1))
        assertFalse(s.add("x", "../../etc/passwd", 0, "b".toByteArray(), 1))
        assertTrue(s.all().isEmpty())
    }

    @Test fun relIsNeverUsedAsPath() {
        val root = tmp()
        val s = VaultStore(File(root, "store"))
        val d = "evil".toByteArray()
        assertTrue(s.add("../../outside.txt", sha(d), 0, d, 1))
        assertFalse(File(root, "outside.txt").exists())
        assertFalse(File(root.parentFile, "outside.txt").exists())
        assertTrue(File(root, "store/blobs").listFiles()!!.all { it.name == sha(d) })
    }

    @Test fun pruneKeepsNewestAndPinned() {
        val dir = tmp()
        val s = VaultStore(dir)
        for (i in 1..(VaultStore.MAX_PER_FILE + 5)) { val d = "v$i".toByteArray(); assertTrue(s.add("f", sha(d), i.toLong(), d, i.toLong())) }
        // 첫 버전을 고정했어야 살아남는다: 이미 지워졌으므로 가장 오래된 남은 것을 고정하고 더 넣어 본다.
        val oldest = s.versionsOf("f").last()
        assertTrue(s.setPinned(oldest.id, true))
        for (i in 100..105) { val d = "w$i".toByteArray(); s.add("f", sha(d), i.toLong(), d, i.toLong()) }
        val v = s.versionsOf("f")
        assertTrue(v.any { it.id == oldest.id && it.pinned })
        assertEquals(VaultStore.MAX_PER_FILE + 1, v.size)
        assertNotNull(s.read(oldest.sha))
        // 지워진 버전의 내용 파일은 남지 않는다.
        assertEquals(v.map { it.sha }.toSet().size, File(dir, "blobs").listFiles()!!.size)
    }

    @Test fun persistsAcrossReload() {
        val dir = tmp()
        val d = "hello".toByteArray()
        VaultStore(dir).also { it.add("a/b.txt", sha(d), 5, d, 9); it.setPinned(1, true) }
        val s2 = VaultStore(dir)
        assertEquals(1, s2.all().size)
        assertTrue(s2.all()[0].pinned); assertEquals("a/b.txt", s2.all()[0].rel)
        assertTrue(s2.hasSha(sha(d)))
        val e = "again".toByteArray()
        s2.add("a/b.txt", sha(e), 6, e, 10)
        assertEquals(2, s2.all().map { it.id }.distinct().size)
    }

    @Test fun corruptedBlobIsRefused() {
        val dir = tmp(); val s = VaultStore(dir); val d = "data".toByteArray()
        s.add("f", sha(d), 0, d, 1)
        File(dir, "blobs/${sha(d)}").writeText("tampered")
        assertNull(s.read(sha(d)))
    }

    @Test fun messagesRoundtrip() {
        val d = "내용".toByteArray()
        val body = VaultMessages.restore("r1", "e.txt", d)!!
        val o = Json.parseObject(body)
        assertEquals(sha(d), (o["sha"] as Json.Str).v)
        assertNull(VaultMessages.restore("r", "", d)); assertNull(VaultMessages.restore("r", "a", ByteArray(0)))
        assertNull(VaultMessages.restore("r", "a", ByteArray(VaultMessages.MAX_FILE + 1)))
        val data = Json.Obj(linkedMapOf("rel" to Json.Str("x.txt"), "sha" to Json.Str(sha(d)), "size" to Json.Num("6"), "mtime_ms" to Json.Num("5"), "data" to Json.Str(java.util.Base64.getEncoder().encodeToString(d)))).toBytes()
        assertContentEquals(d, VaultMessages.parseData(data)!!.bytes)
        val bad = Json.Obj(linkedMapOf("rel" to Json.Str("x"), "sha" to Json.Str(sha("zzz".toByteArray())), "size" to Json.Num("6"), "data" to Json.Str(java.util.Base64.getEncoder().encodeToString(d)))).toBytes()
        assertNull(VaultMessages.parseData(bad))
        val offer = """{"rel":"a/b.txt","sha":"${sha(d)}","size":6,"mtime_ms":7}""".toByteArray()
        assertEquals("a/b.txt", VaultMessages.parseOffer(offer)!!.rel)
        assertNull(VaultMessages.parseOffer("""{"rel":"a","sha":"XYZ","size":1}""".toByteArray()))
        assertNull(VaultMessages.parseOffer("not json".toByteArray()))
        val st = VaultMessages.parseStatus("""{"req":"q","enabled":true,"ready":true,"folder":"과제","tracked":3,"max_file":40960,"restore_dir":"복원본"}""".toByteArray())!!
        assertEquals("과제", st.folder); assertEquals(3, st.tracked)
        val rr = VaultMessages.parseRestoreResult("""{"req":"r","status":"ok","saved_as":"a (복원).txt"}""".toByteArray())!!
        assertTrue(VaultMessages.restoreText(rr).contains("새 파일"))
    }

    @Test fun diff() {
        assertEquals(Pair(1, 1), VaultStore.diffSummary("a\nb\nc", "a\nB\nc"))
        assertEquals(Pair(0, 0), VaultStore.diffSummary("a\nb", "a\nb"))
    }
}
