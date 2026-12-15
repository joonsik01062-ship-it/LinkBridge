package app.linkbridge.core

import java.security.MessageDigest
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FindMessagesTest {
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    @Test fun `검색 요청 모양과 한도`() {
        val o = Json.parseObject(FindMessages.search("f1", " 과학 자료 ", "doc", 7, 540)!!)
        assertEquals(Json.Str("search"), o["op"]); assertEquals(Json.Str("과학 자료"), o["q"]); assertEquals(Json.Str("doc"), o["kind"])
        assertEquals(Json.num(7), o["days"]); assertEquals(Json.num(540), o["tz"])
        assertNull(FindMessages.search("f", "  ", null, 0, 540)) // 아무 조건도 없음
        assertNotNull(FindMessages.search("f", "", "image", 0, 540)) // 종류만으로 찾기
        assertNull(FindMessages.search("f", "가".repeat(201), null, 0, 0))
        assertEquals(Json.num(840), Json.parseObject(FindMessages.search("f", "a", null, 0, 99999)!!)["tz"])
        assertNull(FindMessages.ask("f", "  "))
        assertEquals(Json.Str("ask"), Json.parseObject(FindMessages.ask("f", "광합성이 뭐야?")!!)["op"])
        // 경로는 보내지 않고 번호만 보낸다
        val op = Json.parseObject(FindMessages.open("f", 5))
        assertEquals(Json.num(5), op["id"]); assertNull(op["path"])
    }

    @Test fun `결과 읽기 찾기와 모른다`() {
        val body = """{"req":"f1","status":"ok","items":[{"id":3,"name":"과학.md","rel":"과목/과학.md","kind":"text","size":120,"mtime_ms":1700000000000,"reason":"이름에 있어요","line":0},{"name":"깨짐"}],"when":"어제에 고친 파일","note":"수정한 날짜 기준"}"""
        val r = FindMessages.parse(body.toByteArray())!!
        assertTrue(r.ok); assertEquals(1, r.items.size); assertEquals("과학.md", r.items[0].name); assertEquals("어제에 고친 파일", r.whenLabel)
        val a = FindMessages.parse("""{"req":"f2","status":"ok","answer":"unknown","passages":[],"message":"근거를 찾지 못했어요."}""".toByteArray())!!
        assertEquals("unknown", a.answer); assertTrue(a.passages.isEmpty())
        val p = FindMessages.parse("""{"req":"f3","status":"ok","answer":"passages","passages":[{"id":1,"name":"a.txt","rel":"a.txt","line":4,"text":"광합성은…"}]}""".toByteArray())!!
        assertEquals(4, p.passages[0].line)
        assertNull(FindMessages.parse("""{"status":"ok"}""".toByteArray()))
        assertNull(FindMessages.parse("not json".toByteArray()))
        assertEquals("같은 Wi-Fi로 노트북에 직접 연결돼 있어야 해요.", FindMessages.explain(FindMessages.Result("f", "no_link", null)))
    }

    @Test fun `덩어리 설명 검사`() {
        val ok = """{"req":"s","status":"ok","blob":"ab12","name":"../x/a.pdf","size":100,"sha256":"${"a".repeat(64)}","mime":"application/pdf","chunk":32768}"""
        val b = FindMessages.parse(ok.toByteArray())!!.blob!!
        assertEquals("a.pdf", b.name); assertEquals(100, b.size)
        for (bad in listOf("\"size\":0", "\"size\":99999999", "\"chunk\":10", "\"chunk\":99999")) {
            val k = bad.substringBefore(':')
            val j = ok.replace(Regex("$k:\\d+"), bad)
            assertNull(FindMessages.parse(j.toByteArray())!!.blob, bad)
        }
        assertNull(FindMessages.parse(ok.replace("a".repeat(64), "zz").toByteArray())!!.blob)
    }

    private fun chunkJson(off: Int, data: ByteArray, done: Boolean, size: Int) =
        """{"req":"b","status":"ok","blob":"x","off":$off,"data":"${Base64.getEncoder().encodeToString(data)}","done":$done,"size":$size}""".toByteArray()

    @Test fun `덩어리 조립과 해시 확인`() {
        val data = ByteArray(2500) { (it % 251).toByte() }
        val info = BlobInfo("x", "a.bin", data.size, sha(data), "x", 1024)
        val asm = BlobAssembler(info)
        var off = 0
        var last: BlobAssembler.Step = BlobAssembler.Step.More
        while (off < data.size) {
            assertEquals(off, asm.nextOffset())
            val part = data.copyOfRange(off, minOf(off + 1024, data.size))
            last = asm.accept(BlobMessages.parseChunk(chunkJson(off, part, off + 1024 >= data.size, data.size))!!)
            off += 1024
        }
        assertIs<BlobAssembler.Step.Complete>(last)
        assertTrue(last.bytes.contentEquals(data))
    }

    @Test fun `덩어리 순서 크기 해시가 틀리면 실패`() {
        val data = ByteArray(2048) { 7 }
        val info = BlobInfo("x", "a", 2048, sha(data), "x", 1024)
        // 순서 어긋남
        assertIs<BlobAssembler.Step.Fail>(BlobAssembler(info).accept(BlobMessages.parseChunk(chunkJson(1024, ByteArray(1024) { 7 }, false, 2048))!!))
        // 크기 틀림
        assertIs<BlobAssembler.Step.Fail>(BlobAssembler(info).accept(BlobMessages.parseChunk(chunkJson(0, ByteArray(100), false, 2048))!!))
        // 전체 크기 주장 틀림
        assertIs<BlobAssembler.Step.Fail>(BlobAssembler(info).accept(BlobMessages.parseChunk(chunkJson(0, ByteArray(1024) { 7 }, false, 9999))!!))
        // 해시 틀림(마지막 조각 내용이 바뀜)
        val a = BlobAssembler(info)
        assertIs<BlobAssembler.Step.More>(a.accept(BlobMessages.parseChunk(chunkJson(0, ByteArray(1024) { 7 }, false, 2048))!!))
        assertIs<BlobAssembler.Step.Fail>(a.accept(BlobMessages.parseChunk(chunkJson(1024, ByteArray(1024) { 8 }, true, 2048))!!))
        // 노트북이 gone
        assertIs<BlobAssembler.Step.Fail>(BlobAssembler(info).accept(BlobMessages.parseChunk("""{"req":"b","status":"gone"}""".toByteArray())!!))
        assertNull(BlobMessages.parseChunk("""{"status":"ok"}""".toByteArray()))
    }

    @Test fun `영역 계산과 화면 조준 요청`() {
        val r = SnapMessages.Region.fromFractions(0.8, 0.9, 0.2, 0.1)!!
        assertEquals(listOf(200, 100, 600, 800), listOf(r.x, r.y, r.w, r.h))
        assertNull(SnapMessages.Region.fromFractions(0.5, 0.5, 0.505, 0.9))
        val c = SnapMessages.Region.fromFractions(-1.0, -1.0, 2.0, 2.0)!!
        assertEquals(listOf(0, 0, 1000, 1000), listOf(c.x, c.y, c.w, c.h))
        val full = Json.parseObject(SnapMessages.shot("s", null, SnapMessages.Region.FULL))
        assertEquals(Json.Str("screen"), full["target"]); assertNull(full["region"]); assertNull(full["id"])
        val w = Json.parseObject(SnapMessages.shot("s", 77, r))
        assertEquals(Json.Str("window"), w["target"]); assertEquals(Json.num(77), w["id"])
        assertEquals(Json.num(600), (w["region"] as Json.Obj)["w"])
        val l = FindMessages.parse("""{"req":"s","status":"ok","windows":[{"id":7,"title":"메모장","exe":"notepad.exe","w":800,"h":600}]}""".toByteArray())!!
        assertEquals("메모장", l.windows[0].title)
    }

    @Test fun `자주 찾는 검색 저장`() {
        var l = emptyList<String>()
        for (q in listOf("과학", "영어", "과학", " ", "수학")) l = SavedQueries.add(l, q)
        assertEquals(listOf("수학", "과학", "영어"), l)
        for (i in 1..20) l = SavedQueries.add(l, "q$i")
        assertEquals(SavedQueries.MAX, l.size)
        assertEquals(l, SavedQueries.decode(SavedQueries.encode(l)))
        assertEquals(listOf("영어"), SavedQueries.remove(listOf("영어", "과학"), "과학"))
    }

    @Test fun `파일 이름 평탄화와 크기 글자`() {
        assertEquals("passwd", FindMessages.safeFileName("../../etc/passwd"))
        assertEquals("a.pdf", FindMessages.safeFileName("C:\\x\\a?.pdf"))
        assertEquals("file", FindMessages.safeFileName("..."))
        assertEquals("1.5 MB", FindMessages.sizeText(1_572_864).replace(',', '.'))
        assertEquals("900 B", FindMessages.sizeText(900))
    }
}
