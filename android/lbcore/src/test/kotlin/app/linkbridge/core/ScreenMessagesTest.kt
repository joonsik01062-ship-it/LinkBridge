package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScreenMessagesTest {
    private val sid = "0b6c1f0e-8a3b-4a52-9d0e-3c1f5a7d2b11"

    @Test fun `시작 요청 모양`() {
        val o = Json.parseObject(ScreenMessages.startRequest(sid, 1280, 720, 30, true))
        assertEquals(Json.Str(sid), o["session_id"])
        assertEquals(Json.Bool(true), o["control"])
        assertEquals(Json.Arr(listOf(Json.Str("mjpeg"))), o["codecs"])
        assertEquals(Json.Str("landscape"), o["orientation"])
    }

    @Test fun `핸드폰 마우스 이벤트 모양`() {
        val v = Json.parseObject(ScreenMessages.startRequest(sid, 1, 1, 30, true, video = false))
        assertEquals(Json.Bool(false), v["video"])
        assertEquals(Json.Bool(true), Json.parseObject(ScreenMessages.startRequest(sid, 1920, 1080, 30, true))["video"])
        val r = ScreenMessages.rel(5000, -5000)
        assertEquals(Json.Num("1000"), r["dx"]); assertEquals(Json.Num("-1000"), r["dy"]) // 한 번에 ±1000픽셀까지
        val b = ScreenMessages.btn('l', "down")
        assertEquals(Json.Str("btn"), b["k"]); assertEquals(Json.Str("l"), b["b"]); assertEquals(Json.Str("down"), b["a"])
        assertEquals(Json.Num("3"), ScreenMessages.wheel(3)["dy"])
        assertNull(ScreenMessages.wheel(3)["x"])
    }

    @Test fun `수락과 거절 읽기`() {
        val ok = ScreenMessages.parseAccept("""{"session_id":"$sid","accept":true,"codec":"mjpeg","width":1280,"height":720,"fps":30,"control_granted":true,"x":1}""".toByteArray())!!
        assertTrue(ok.accept && ok.controlGranted); assertEquals(1280, ok.width); assertEquals("mjpeg", ok.codec)
        val no = ScreenMessages.parseAccept("""{"session_id":"$sid","accept":false,"reason":"busy"}""".toByteArray())!!
        assertEquals("busy", no.reason); assertEquals(false, no.accept)
        assertNull(ScreenMessages.parseAccept("""{"accept":true}""".toByteArray()))
        assertNull(ScreenMessages.parseAccept("쓰레기".toByteArray()))
    }

    @Test fun `입력 묶음은 32개까지`() {
        val evs = (0 until 40).map { ScreenMessages.click(it, it) }
        val o = Json.parseObject(ScreenMessages.inputEvent(sid, 5, evs))
        assertEquals(32, (o["events"] as Json.Arr).items.size)
        assertEquals("""{"k":"click","x":1,"y":1,"b":"l"}""", evs[1].toBytes().decodeToString())
        assertEquals("""{"k":"key","key":"Enter","mods":[],"a":"press"}""", ScreenMessages.key("Enter").toBytes().decodeToString())
        assertEquals(256, (ScreenMessages.text("가".repeat(300))["text"] as Json.Str).v.length)
    }

    @Test fun `입력 묶음 시각과 가운데 이벤트`() {
        val o = Json.parseObject(ScreenMessages.inputEvent(sid, 5, listOf(ScreenMessages.rel(1, 2)), tsMs = 12345))
        assertEquals("12345", (o["ts"] as Json.Num).text)
        assertNull(Json.parseObject(ScreenMessages.inputEvent(sid, 5, listOf(ScreenMessages.rel(1, 2))))["ts"])
        assertEquals("""{"k":"center"}""", ScreenMessages.center().toBytes().decodeToString())
        // 이동 한 번의 한 축은 -1000..1000으로 자른다.
        assertEquals("""{"k":"rel","dx":1000,"dy":-1000}""", ScreenMessages.rel(99999, -99999).toBytes().decodeToString())
    }

    @Test fun `영상 조각 읽기와 다른 세션 거르기`() {
        val b = ByteArray(25 + 3)
        val raw = sid.replace("-", "")
        for (i in 0 until 16) b[i] = raw.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        b[19] = 7; b[23] = 9; b[24] = 1; b[25] = 0xFF.toByte()
        val f = assertNotNull(ScreenMessages.unpackData(b, sid))
        assertEquals(7L, f.seq); assertEquals(9L, f.ptsMs); assertEquals(1, f.flags); assertEquals(25, f.dataOffset)
        assertNull(ScreenMessages.unpackData(b, "1c7d2f1f-9b4c-4b63-8e1f-4d2a6b8e3c22"))
        assertNull(ScreenMessages.unpackData(ByteArray(10), sid))
    }

    @Test fun `좌표 변환 letterbox`() {
        // 뷰 2000x1000, 영상 1280x720 -> 배율 1.3889, 폭 1777, 좌우 여백 111
        val edge = ScreenMessages.toNormalized(112f, 0f, 2000, 1000, 1280, 720)!!
        assertTrue(edge.first <= 10 && edge.second == 0)
        val c = ScreenMessages.toNormalized(1000f, 500f, 2000, 1000, 1280, 720)!!
        assertTrue(kotlin.math.abs(c.first - 5000) <= 2 && kotlin.math.abs(c.second - 5000) <= 2)
        assertNull(ScreenMessages.toNormalized(50f, 500f, 2000, 1000, 1280, 720), "검은 띠")
        val br = ScreenMessages.toNormalized(1888f, 1000f, 2000, 1000, 1280, 720)!!
        assertTrue(br.first >= 9990 && br.second == 10000)
        assertNull(ScreenMessages.toNormalized(1f, 1f, 0, 0, 1280, 720))
    }

    @Test fun sourceSideRoundTrips() {
        val sid = ScreenMessages.newSessionId()
        val req = ScreenMessages.parseStartRequest(ScreenMessages.startRequest(sid, 1920, 1080, 20, true))!!
        assertEquals(sid, req.sessionId); assertEquals(1920, req.maxW); assertTrue(req.control)
        assertNull(ScreenMessages.parseStartRequest("{}".toByteArray()))
        val acc = ScreenMessages.parseAccept(ScreenMessages.accept(sid, 886, 1920, 20, true))!!
        assertTrue(acc.accept); assertEquals(886, acc.width); assertTrue(acc.controlGranted)
        assertEquals("busy", ScreenMessages.parseAccept(ScreenMessages.reject(sid, "busy"))!!.reason)
        val inp = ScreenMessages.parseInput(ScreenMessages.inputEvent(sid, 1, listOf(ScreenMessages.click(10, 20), ScreenMessages.text("a"))))!!
        assertEquals(2, inp.events.size)
        val packed = ScreenMessages.packData(sid, 7, 123, ScreenMessages.FLAG_KEY, byteArrayOf(1, 2, 3))!!
        val f = ScreenMessages.unpackData(packed, sid)!!
        assertEquals(7L, f.seq); assertEquals(123L, f.ptsMs); assertEquals(1, f.flags)
        assertNull(ScreenMessages.packData(sid, 0, 0, 0, ByteArray(1_048_576)))
    }

    @Test fun fitSizeKeepsPhoneAspectAndEvenSizes() {
        assertEquals(886 to 1920, ScreenMessages.fitSize(1080, 2340, 1920, 1080))
        assertEquals(720 to 1280, ScreenMessages.fitSize(720, 1280, 1920, 1080))
    }

    @Test fun cursorAndPerfNegotiationFields() {
        val sid = ScreenMessages.newSessionId()
        val plain = Json.parseObject(ScreenMessages.startRequest(sid, 1920, 1080, 60, true))
        assertEquals(null, plain["cursor"]); assertEquals(null, plain["perf"])
        val o = Json.parseObject(ScreenMessages.startRequest(sid, 1920, 1080, 60, true, cursor = true, perf = true))
        assertEquals(Json.Bool(true), o["cursor"]); assertEquals(Json.Bool(true), o["perf"])
        val a = ScreenMessages.parseAccept("""{"session_id":"$sid","accept":true,"cursor":true,"perf":false,"capture":"dxgi"}""".toByteArray())!!
        assertEquals(true, a.cursor); assertEquals(false, a.perf); assertEquals("dxgi", a.capture)
        val old = ScreenMessages.parseAccept("""{"session_id":"$sid","accept":true}""".toByteArray())!!
        assertEquals(false, old.cursor); assertEquals(null, old.capture)
    }

    @Test fun qualityStepIsOptionalInRequestAndAccept() {
        val sid = ScreenMessages.newSessionId()
        assertEquals(null, Json.parseObject(ScreenMessages.startRequest(sid, 1920, 1080, 60, true))["quality"])
        val o = Json.parseObject(ScreenMessages.startRequest(sid, 2560, 1440, 60, true, quality = ScreenQuality.SHARP))
        assertEquals(Json.Str("sharp"), o["quality"])
        val a = ScreenMessages.parseAccept("""{"session_id":"$sid","accept":true,"quality":"balanced"}""".toByteArray())!!
        assertEquals("balanced", a.quality)
        assertEquals(null, ScreenMessages.parseAccept("""{"session_id":"$sid","accept":true}""".toByteArray())!!.quality)
    }

    @Test fun qualityStepsNormalizeAndOrderSizes() {
        assertEquals("balanced", ScreenQuality.normalize(null))
        assertEquals("balanced", ScreenQuality.normalize("zzz"))
        assertEquals("sharp", ScreenQuality.normalize("sharp"))
        assertEquals(listOf("빠르게", "균형", "선명하게"), ScreenQuality.ids.map { ScreenQuality.label(it) })
        assertTrue(ScreenQuality.ids.all { ScreenQuality.hint(it).isNotBlank() })
        assertEquals(2560 to 1440, ScreenQuality.maxSize("balanced"))
        assertTrue(ScreenQuality.maxSize("sharp").first > ScreenQuality.maxSize("fast").first)
    }

    @Test fun dragEndAlwaysReleasesEvenOutsideTheImage() {
        assertEquals(ScreenMessages.pointer("up", 3, 4), ScreenMessages.dragEnd(3 to 4))
        assertEquals(ScreenMessages.btn('l', "up"), ScreenMessages.dragEnd(null))
    }

    @Test fun wandYieldsWhileFingerMovesAndDoesNotSnapBack() {
        val y = AbsYield()
        val aim = AirPos(5000, 5000)
        assertTrue(y.allow(0, aim))
        // 손가락으로 계속 움직이는 동안: 지휘봉 떨림은 하나도 안 나간다.
        for (t in 0L..3000L step 8) { y.manual(t); assertFalse(y.allow(t + 1, AirPos(5000 + (t % 3).toInt() * 10, 5000))) }
        // 손을 뗀 뒤에도 겨눈 곳이 그대로면(떨림) 되돌리지 않는다.
        for (t in 3100L..9000L step 100) assertFalse(y.allow(t, AirPos(5010, 5020)))
        // 일부러 크게 겨누면 다시 지휘봉.
        assertTrue(y.allow(9100, AirPos(6000, 5000)))
        assertTrue(y.allow(9110, AirPos(6010, 5000)))
    }

    @Test fun fastRelativeMoveIsSplitWithoutLosingAPixel() {
        fun n(e: Json.Obj, k: String) = (e[k] as Json.Num).text.toInt()
        for ((dx, dy) in listOf(600 to -600, 599 to 1, -301 to 300, 300 to -300, 7 to -3, 0 to 450)) {
            val p = ScreenMessages.relParts(dx, dy)
            assertTrue(p.all { kotlin.math.abs(n(it, "dx")) <= ScreenMessages.REL_EVENT_MAX && kotlin.math.abs(n(it, "dy")) <= ScreenMessages.REL_EVENT_MAX })
            assertEquals(dx, p.sumOf { n(it, "dx") }); assertEquals(dy, p.sumOf { n(it, "dy") })
            assertTrue(p.size <= 2)
        }
        assertEquals(1, ScreenMessages.relParts(300, 0).size)
        assertTrue(ScreenMessages.isPointing(ScreenMessages.rel(1, 1)))
        assertFalse(ScreenMessages.isPointing(Json.Obj(linkedMapOf("k" to Json.Str("key")))))
    }
}
