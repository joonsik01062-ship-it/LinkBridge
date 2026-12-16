package app.linkbridge.core

import java.security.MessageDigest
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BigTransferTest {
    private fun data(n: Int) = ByteArray(n) { (it * 31 % 251).toByte() }
    private val src = { d: ByteArray -> BigTransfer.Source { off, len -> d.copyOfRange(off.toInt(), minOf(d.size, off.toInt() + len)) } }

    /** 노트북 흉내: 받은 만큼 기억하고 위치를 확인한다. */
    private class Laptop(val size: Long, val dropAfter: Int = -1, val badEndOnce: Boolean = false, val skewOnce: Boolean = false) {
        var next = 0L
        var buf = java.io.ByteArrayOutputStream()
        var calls = 0
        var begins = 0
        var cancelled = false
        var badEnded = false
        var skewed = false
        var finished: ByteArray? = null
        val ids = mutableListOf<String>()
        fun handle(body: ByteArray, req: String): BigTransfer.Res? {
            val o = Json.parseObject(body)
            val kind = (o["kind"] as Json.Str).v
            calls++
            if (dropAfter in 0 until calls && calls <= dropAfter + 6) return null // 연결이 끊긴 구간
            fun r(st: String, n: Long? = null) = BigTransfer.Res(req, st, n)
            return when (kind) {
                "big_begin" -> { begins++; ids += (o["xfer"] as Json.Str).v; if (ids.last() != ids.first()) { next = 0; buf = java.io.ByteArrayOutputStream() }; r("ok", next) }
                "big_chunk" -> {
                    val off = (o["off"] as Json.Num).asU64()!!.toLong()
                    val d = Base64.getDecoder().decode((o["data"] as Json.Str).v)
                    if (BigTransfer.sha256(d) != (o["csha"] as Json.Str).v) return r("bad_hash")
                    if (off != next) return r("offset", next)
                    if (skewOnce && !skewed && off == BigTransfer.CHUNK.toLong()) { skewed = true; return r("offset", 0).also { next = 0; buf = java.io.ByteArrayOutputStream() } }
                    buf.write(d); next += d.size; r("ok", next)
                }
                "big_end" -> {
                    if (next != size) return r("missing", next)
                    var all = buf.toByteArray()
                    if (badEndOnce && !badEnded) { badEnded = true; all = all.copyOf().also { it[0] = (it[0] + 1).toByte() } }
                    if (BigTransfer.sha256(all) != (o["sha"] as Json.Str).v) return r("bad_hash")
                    finished = all; BigTransfer.Res(req, "ok", savedAs = "a.zip")
                }
                "big_cancel" -> { cancelled = true; r("ok") }
                else -> r("invalid")
            }
        }
    }

    @Test fun fullUploadWithProgress() {
        val d = data(BigTransfer.CHUNK * 3 + 17)
        val l = Laptop(d.size.toLong())
        val prog = mutableListOf<Long>()
        val r = BigTransfer.upload("a.zip", d.size.toLong(), "x1", src(d), l::handle, { done, _ -> prog += done })
        assertEquals("ok", r.status); assertEquals("a.zip", r.savedAs)
        assertContentEquals(d, l.finished)
        assertEquals(d.size.toLong(), prog.last()); assertTrue(prog.zipWithNext().all { (a, b) -> b >= a })
    }

    @Test fun resumeAfterDisconnectContinuesFromAckedOffset() {
        val d = data(BigTransfer.CHUNK * 6)
        val l = Laptop(d.size.toLong(), dropAfter = 5) // begin + 4 chunks 뒤 끊김
        val r1 = BigTransfer.upload("a.zip", d.size.toLong(), "x1", src(d), l::handle)
        assertEquals("no_answer", r1.status)
        assertTrue(l.next in 1 until d.size)
        val got = l.next
        // 끊긴 구간이 지나고 같은 번호로 다시: next부터
        l.calls = 100
        var first = -1L
        val r2 = BigTransfer.upload("a.zip", d.size.toLong(), "x1", src(d), { b, q -> val res = l.handle(b, q); res }, { done, _ -> if (first < 0) first = done })
        assertEquals("ok", r2.status)
        assertEquals(got, first)
        assertContentEquals(d, l.finished)
        assertEquals(1, l.ids.toSet().size)
    }

    @Test fun offsetReplyRewindsAndHashStaysCorrect() {
        val d = data(BigTransfer.CHUNK * 4)
        val l = Laptop(d.size.toLong(), skewOnce = true)
        assertEquals("ok", BigTransfer.upload("a.zip", d.size.toLong(), "x1", src(d), l::handle).status)
        assertContentEquals(d, l.finished)
    }

    @Test fun badWholeHashRestartsOnceWithNewId() {
        val d = data(BigTransfer.CHUNK * 2 + 5)
        val l = Laptop(d.size.toLong(), badEndOnce = true)
        val r = BigTransfer.upload("a.zip", d.size.toLong(), "x1", src(d), l::handle)
        assertEquals("ok", r.status)
        assertEquals(2, l.begins); assertEquals("x1r1", l.ids.last())
        assertContentEquals(d, l.finished)
    }

    @Test fun cancelStopsAndTellsLaptop() {
        val d = data(BigTransfer.CHUNK * 5)
        val l = Laptop(d.size.toLong())
        var n = 0
        val r = BigTransfer.upload("a.zip", d.size.toLong(), "x1", src(d), l::handle, cancelled = { ++n > 2 })
        assertEquals("cancelled", r.status); assertTrue(l.cancelled)
    }

    @Test fun problemsAndLimits() {
        assertNull(BigTransfer.problem("영상.mp4", 1_500_000_000))
        assertNotNull(BigTransfer.problem("a.exe", 10)); assertNotNull(BigTransfer.problem("a.pdf.exe", 10))
        assertNotNull(BigTransfer.problem("a.zip", BigTransfer.MAX + 1)); assertNotNull(BigTransfer.problem("a.zip", 0))
        assertEquals(BigTransfer.MAX, BigTransfer.limitFor(listOf("quick_file", "quick_big")))
        assertEquals(20L * 1024 * 1024, BigTransfer.limitFor(listOf("quick_file")))
        assertEquals(20L * 1024 * 1024, BigTransfer.limitFor(null))
        assertEquals(BigTransfer.xferId("a", 1, 2), BigTransfer.xferId("a", 1, 2))
        assertTrue(BigTransfer.xferId("a", 1, 2) != BigTransfer.xferId("a", 1, 3))
    }

    private class MemSink(initial: ByteArray = ByteArray(0)) : BigTransfer.Sink {
        var buf = initial
        override val written get() = buf.size.toLong()
        override fun write(data: ByteArray) { buf += data }
        override fun readBack(upTo: Long, into: MessageDigest) = into.update(buf, 0, upTo.toInt())
    }

    private fun pusher(d: ByteArray, failAfter: Int = Int.MAX_VALUE): (ByteArray, String) -> BigTransfer.Res? {
        var n = 0
        return { body, req ->
            val o = Json.parseObject(body)
            if ((o["kind"] as Json.Str).v != "pull") BigTransfer.Res(req, "ok")
            else if (++n > failAfter) null
            else {
                val off = (o["off"] as Json.Num).asU64()!!.toInt()
                val e = minOf(d.size, off + BigTransfer.CHUNK)
                BigTransfer.Res(req, "ok", data = d.copyOfRange(off, e), done = e == d.size, size = d.size.toLong())
            }
        }
    }

    @Test fun downloadFromLaptopPushAndResume() {
        val d = data(BigTransfer.CHUNK * 3 + 9)
        val offer = BigTransfer.Offer("p1", "a.zip", d.size.toLong(), BigTransfer.sha256(d))
        val s1 = MemSink()
        val r1 = BigTransfer.download(offer, s1, pusher(d, failAfter = 2))
        assertEquals("no_answer", r1.status); assertEquals(BigTransfer.CHUNK * 2L, s1.written)
        val r2 = BigTransfer.download(offer, s1, pusher(d))
        assertEquals("ok", r2.status); assertContentEquals(d, s1.buf)
        val bad = BigTransfer.download(offer, MemSink(), pusher(d.copyOf().also { it[0] = 9 }))
        assertEquals("bad_hash", bad.status)
        // 32 KiB 배수가 아니면 거절
        assertEquals("failed", BigTransfer.download(offer, MemSink(ByteArray(5)), pusher(d)).status)
    }

    @Test fun parsesOfferAndResponses() {
        val o = Json.Obj(linkedMapOf("push" to Json.Str("p"), "name" to Json.Str("../x/보고서.pdf"), "size" to Json.num(5L), "sha256" to Json.Str("a".repeat(64)))).toBytes()
        val of = BigTransfer.parseOffer(o)!!
        assertEquals("보고서.pdf", of.name)
        assertNull(BigTransfer.parseOffer(Json.Obj(linkedMapOf("push" to Json.Str("p"), "size" to Json.num(0L), "sha256" to Json.Str("a".repeat(64)))).toBytes()))
        val r = BigTransfer.parseRes(Json.Obj(linkedMapOf("req" to Json.Str("r"), "status" to Json.Str("ok"), "next" to Json.num(64L))).toBytes())!!
        assertEquals(64L, r.next)
    }
}
