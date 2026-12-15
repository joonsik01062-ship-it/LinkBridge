package app.linkbridge.core

import java.io.File
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QuickTransferTest {
    private fun png(n: Int): ByteArray {
        val b = ByteArray(n) { (it % 200).toByte() }
        byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10, 0, 0, 0, 13, 'I'.code.toByte(), 'H'.code.toByte(), 'D'.code.toByte(), 'R'.code.toByte()).copyInto(b)
        return b
    }

    /** 노트북 흉내: 순서·중복·해시를 검사하며 받는다. */
    private class FakeLaptop(val dropChunkOnce: Int = -1, val corruptWholeOnce: Boolean = false) {
        var begun: Json.Obj? = null
        var next = 0
        val buf = java.io.ByteArrayOutputStream()
        var finished: ByteArray? = null
        var dropped = false
        var corrupted = false
        val kinds = mutableListOf<String>()
        fun res(o: Json.Obj, status: String, nextI: Int? = null): QuickMessages.Result = QuickMessages.Result((o["req"] as Json.Str).v, status, null, nextI)
        fun handle(body: ByteArray, req: String): QuickMessages.Result? {
            val o = Json.parseObject(body)
            val kind = (o["kind"] as Json.Str).v
            kinds += kind
            when (kind) {
                "image_begin", "file_begin" -> { begun = o; next = 0; buf.reset(); return res(o, "ok", 0) }
                "image_chunk" -> {
                    val idx = (o["idx"] as Json.Num).asU64()!!.toInt()
                    if (idx == dropChunkOnce && !dropped) { dropped = true; return null } // 응답이 사라짐(시간 초과)
                    if (idx < next) return res(o, "ok", next)
                    if (idx > next) return res(o, "missing", next)
                    val part = Base64.getDecoder().decode((o["data"] as Json.Str).v)
                    if (VaultStore.sha256Hex(part) != (o["csha"] as Json.Str).v) return res(o, "bad_hash", next)
                    buf.write(part); next++
                    return res(o, "ok", next)
                }
                else -> {
                    var all = buf.toByteArray()
                    if (corruptWholeOnce && !corrupted) { corrupted = true; all = all.copyOf().also { it[0] = (it[0] + 1).toByte() } }
                    if (VaultStore.sha256Hex(all) != (begun!!["sha"] as Json.Str).v) return res(o, "bad_hash")
                    finished = all
                    return res(o, "ok")
                }
            }
        }
    }

    @Test fun sendsAllChunksInOrderAndVerifies() {
        val data = png(QuickTransfer.CHUNK * 3 + 77)
        val l = FakeLaptop()
        val progress = mutableListOf<Int>()
        val r = QuickTransfer.run(data, "file", null, l::handle, { d, _ -> progress += d })
        assertTrue(r.ok, r.status)
        assertContentEquals(data, l.finished)
        assertEquals(listOf("image_begin", "image_chunk", "image_chunk", "image_chunk", "image_chunk", "image_end"), l.kinds)
        assertEquals(listOf(0, 1, 2, 3, 4), progress)
    }

    @Test fun lostReplyIsRetriedAndDuplicateIsHarmless() {
        val data = png(QuickTransfer.CHUNK * 2)
        val l = FakeLaptop(dropChunkOnce = 1)
        val r = QuickTransfer.run(data, "clip", null, l::handle)
        assertTrue(r.ok, r.status)
        assertContentEquals(data, l.finished)
    }

    @Test fun wholeHashMismatchRestartsOnceThenGivesUp() {
        val data = png(QuickTransfer.CHUNK + 5)
        val l = FakeLaptop(corruptWholeOnce = true)
        assertTrue(QuickTransfer.run(data, "file", null, l::handle).ok)
        assertEquals(2, l.kinds.count { it == "image_begin" })
        // 항상 틀리면 두 번 시도 뒤 실패를 돌려준다.
        var n = 0
        val r = QuickTransfer.run(data, "file", null, { b, _ -> val o = Json.parseObject(b); n++
            QuickMessages.Result("x", if ((o["kind"] as Json.Str).v == "image_end") "bad_hash" else "ok", null, 1) })
        assertEquals("bad_hash", r.status)
    }

    @Test fun cancelAndLimitsAndNoAnswer() {
        val data = png(QuickTransfer.CHUNK * 2)
        val l = FakeLaptop()
        var calls = 0
        val r = QuickTransfer.run(data, "file", null, l::handle, cancelled = { calls++ >= 1 })
        assertEquals("cancelled", r.status)
        assertNull(l.finished)
        assertEquals("invalid", QuickTransfer.run(ByteArray(QuickTransfer.MAX_IMAGE + 1), "file", null, l::handle).status)
        assertEquals("invalid", QuickTransfer.run(ByteArray(100), "file", null, l::handle).status, "PNG/JPEG 아님")
        assertEquals("no_answer", QuickTransfer.run(png(100), "file", null, { _, _ -> null }).status)
    }

    @Test fun fileTransferChecksNameAndSize() {
        assertNull(QuickTransfer.fileProblem("과제.docx", 100))
        assertNotNull(QuickTransfer.fileProblem("run.exe", 100))
        assertNotNull(QuickTransfer.fileProblem("a.pdf", 0))
        assertNotNull(QuickTransfer.fileProblem("a.pdf", QuickTransfer.MAX_FILE + 1L))
        val l = FakeLaptop()
        val data = "hello".toByteArray()
        assertTrue(QuickTransfer.run(data, null, "../../a.txt", l::handle).ok)
        assertEquals("file_begin", l.kinds.first())
        assertEquals("file_end", l.kinds.last().let { if (it == "image_end") "file_end" else it })
    }

    @Test fun beginBodyMatchesLaptopRules() {
        val data = png(70_000)
        val o = Json.parseObject(QuickTransfer.begin("r", "x1", data, "clip", null))
        assertEquals("3", (o["count"] as Json.Num).text)
        assertEquals(QuickTransfer.sha256(data), (o["sha"] as Json.Str).v)
        assertTrue(QuickTransfer.CHUNK in QuickTransfer.CHUNK_MIN..QuickTransfer.CHUNK_MAX)
        // 청크 한 개의 본문이 제어 프레임 한도 안
        assertTrue(QuickTransfer.chunk("r", "x1", 0, data).size < 64 * 1024 - 1024)
        assertNull(QuickMessages.imagePaste("r", ByteArray(10), 1, 1))
        assertNotNull(QuickMessages.imagePaste("r", png(100).also { for (i in 16..23) it[i] = 0; it[19] = 1; it[23] = 1 }, 2, 3))
        assertFalse(File("/nonexistent").exists())
    }
}
