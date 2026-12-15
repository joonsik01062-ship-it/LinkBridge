package app.linkbridge.core

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VaultBigTest {
    private fun part(data: ByteArray, idx: Int, sha: String = VaultStore.sha256Hex(data), corrupt: Boolean = false): VaultMessages.Part {
        val from = idx * VaultMessages.CHUNK
        val p = data.copyOfRange(from, minOf(data.size, from + VaultMessages.CHUNK))
        val csha = VaultStore.sha256Hex(p)
        if (corrupt) p[0] = (p[0] + 1).toByte()
        val body = Json.Obj(linkedMapOf(
            "rel" to Json.Str("big.bin"), "sha" to Json.Str(sha), "size" to Json.num(data.size.toLong()), "mtime_ms" to Json.num(9L),
            "idx" to Json.num(idx.toLong()), "count" to Json.num(((data.size + VaultMessages.CHUNK - 1) / VaultMessages.CHUNK).toLong()),
            "csha" to Json.Str(csha), "data" to Json.Str(Base64.getEncoder().encodeToString(p)),
        )).toBytes()
        return VaultMessages.parsePart(body) ?: error("parse")
    }

    private fun bodyOf(data: ByteArray, idx: Int, corrupt: Boolean) = runCatching { part(data, idx, corrupt = corrupt) }.getOrNull()

    @Test fun assemblesInOrderAndVerifiesWholeHash() {
        val d = ByteArray(VaultMessages.CHUNK * 2 + 10) { (it % 97).toByte() }
        val a = VaultAssembler()
        assertIs<VaultAssembler.Result.Progress>(a.accept(part(d, 0), 1))
        assertIs<VaultAssembler.Result.Progress>(a.accept(part(d, 1), 2))
        val r = a.accept(part(d, 2), 3)
        assertIs<VaultAssembler.Result.Done>(r)
        assertContentEquals(d, r.data.bytes)
        assertTrue(!a.active())
    }

    @Test fun missingOrOutOfOrderChunkFailsAndWholeHashMismatchFails() {
        val d = ByteArray(VaultMessages.CHUNK * 3) { (it % 91).toByte() }
        val a = VaultAssembler()
        a.accept(part(d, 0), 1)
        assertIs<VaultAssembler.Result.Failed>(a.accept(part(d, 2), 2), "1번을 건너뛰면 실패")
        assertTrue(!a.active())
        // 전체 해시가 다른 내용
        val wrong = VaultStore.sha256Hex("other".toByteArray())
        a.accept(part(d, 0, sha = wrong), 1); a.accept(part(d, 1, sha = wrong), 2)
        assertIs<VaultAssembler.Result.Failed>(a.accept(part(d, 2, sha = wrong), 3))
    }

    @Test fun corruptChunkIsRejectedAtParseAndStaleIsExpired() {
        val d = ByteArray(VaultMessages.CHUNK * 2) { 5 }
        assertNull(bodyOf(d, 0, corrupt = true))
        val a = VaultAssembler(idleMs = 100)
        a.accept(part(d, 0), 1000)
        assertNull(a.expired(1050))
        val e = a.expired(1200)
        assertNotNull(e)
        assertEquals("big.bin", e.rel)
        assertTrue(!a.active())
    }

    @Test fun storeKeepsBigVersionsAndDedupesExact() {
        val dir = java.nio.file.Files.createTempDirectory("vb").toFile()
        val s = VaultStore(dir)
        val d = ByteArray(VaultMessages.MAX_FILE + 5000) { 3 }
        val sha = VaultStore.sha256Hex(d)
        assertTrue(s.add("b", sha, 10, d, 1))
        assertTrue(s.hasExact("b", sha, 10))
        val d2 = ByteArray(100) { 4 }
        assertTrue(s.add("b", VaultStore.sha256Hex(d2), 20, d2, 2))
        assertTrue(!s.add("b", sha, 10, d, 3), "정확히 같은 버전은 다시 저장 안 함")
        assertTrue(s.add("b", sha, 30, d, 4), "되돌린 새 버전")
        val body = VaultMessages.want("b", sha, 10)
        assertEquals("10", ((Json.parseObject(body))["mtime_ms"] as Json.Num).text)
        assertNotNull(VaultMessages.restoreFromStore("r", "b.bin", "b", sha, 10))
        assertNull(VaultMessages.restoreFromStore("r", "", "b", sha, 10))
        dir.deleteRecursively()
    }
}
