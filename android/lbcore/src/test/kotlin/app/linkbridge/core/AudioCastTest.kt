package app.linkbridge.core

import app.linkbridge.core.link.LinkFrames
import app.linkbridge.core.relay.RelayRoutes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AudioCastTest {
    private fun o(b: ByteArray) = Json.parseObject(b)
    private fun chunk(ms: Int, fill: Byte = 1) = ByteArray(ms * AudioCastMessages.BYTES_PER_MS) { fill }

    @Test fun `메시지 번호와 허용 목록`() {
        assertEquals(0x0C01, MsgType.AUDIO_START_REQUEST.value); assertEquals(0x0C05, MsgType.AUDIO_STATE.value)
        assertTrue(MsgType.AUDIO_DATA.isData); assertFalse(MsgType.AUDIO_STOP.isData)
        assertTrue(MsgType.AUDIO_START_REQUEST in LinkFrames.OUT && MsgType.AUDIO_STATE in LinkFrames.OUT && MsgType.AUDIO_STOP in LinkFrames.OUT)
        assertTrue(MsgType.AUDIO_DATA in LinkFrames.IN && MsgType.AUDIO_START_ACCEPT in LinkFrames.IN)
        assertFalse(MsgType.AUDIO_DATA in LinkFrames.OUT)
    }

    @Test fun `소리는 중계로 보내지 않는다`() {
        for (t in listOf(MsgType.AUDIO_START_REQUEST, MsgType.AUDIO_START_ACCEPT, MsgType.AUDIO_STOP, MsgType.AUDIO_DATA, MsgType.AUDIO_STATE)) {
            assertFalse(RelayRoutes.allowed(t), t.name)
        }
    }

    @Test fun `시작 요청과 상태 모양`() {
        val s = o(AudioCastMessages.startRequest("a1"))
        assertEquals(Json.Str("a1"), s["req"]); assertEquals(Json.Num("20"), s["chunk_ms"])
        val st = o(AudioCastMessages.state(123456789012L.coerceAtMost(4_000_000_000L), false, "call"))
        assertEquals(Json.Bool(false), st["playing"]); assertEquals(Json.Str("call"), st["reason"])
        assertNull(o(AudioCastMessages.state(5, true))["reason"])
        assertEquals(Json.Str("user"), o(AudioCastMessages.stop(7, "user"))["reason"])
        assertTrue(AudioCastMessages.newReq().length <= 64)
    }

    @Test fun `수락 읽기`() {
        val ok = """{"req":"a1","ok":true,"status":"ok","session":4000000000,"fmt":"pcm_s16le","rate":48000,"channels":2,"bits":16,"chunk_ms":20}"""
        val a = assertNotNull(AudioCastMessages.parseAccept(ok.toByteArray()))
        assertTrue(a.ok); assertEquals(4_000_000_000L, a.session); assertEquals(20, a.chunkMs)
        val no = AudioCastMessages.parseAccept("""{"req":"a1","ok":false,"status":"disabled","message":"x"}""".toByteArray())
        assertNotNull(no); assertFalse(no.ok); assertEquals("disabled", no.status)
        // 모르는 형식은 거절
        assertNull(AudioCastMessages.parseAccept(ok.replace("48000", "44100").toByteArray()))
        assertNull(AudioCastMessages.parseAccept(ok.replace("\"channels\":2", "\"channels\":1").toByteArray()))
        assertNull(AudioCastMessages.parseAccept(ok.replace("pcm_s16le", "opus").toByteArray()))
        assertNull(AudioCastMessages.parseAccept(ok.replace("\"session\":4000000000", "\"session\":-1").toByteArray()))
        assertNull(AudioCastMessages.parseAccept("[]".toByteArray()))
        assertNull(AudioCastMessages.parseAccept("""{"ok":true}""".toByteArray()))
    }

    @Test fun `데이터 본문 왕복과 거절`() {
        val pcm = chunk(20)
        assertEquals(3840, pcm.size)
        val b = AudioCastMessages.packData(0xAABBCCDDL, 5, pcm)
        val d = assertNotNull(AudioCastMessages.unpackData(b))
        assertEquals(0xAABBCCDDL, d.session); assertEquals(5L, d.seq); assertEquals(3840, d.pcmBytes); assertEquals(8, d.offset)
        assertNull(AudioCastMessages.unpackData(ByteArray(8)))
        assertNull(AudioCastMessages.unpackData(ByteArray(8 + 3838)))
        assertNull(AudioCastMessages.unpackData(ByteArray(3)))
    }

    @Test fun `쉬운 말 문구`() {
        assertTrue(AudioCastMessages.statusText("disabled", null).contains("허용"))
        assertTrue(AudioCastMessages.statusText("unsupported", null).contains("Windows"))
        assertTrue(AudioCastMessages.statusText("whatever", null).isNotBlank())
        assertTrue(AudioCastMessages.stopText("disabled").contains("허용"))
    }

    // ───────────── 지연 정책 ─────────────

    @Test fun `대기 소리가 한도를 넘으면 오래된 조각부터 버린다`() {
        val q = PcmQueue(100)
        // 20ms 조각 5개 = 100ms: 한도 이내
        for (i in 1..5) assertEquals(0, q.offer(chunk(20, i.toByte())))
        assertEquals(100, q.bufferedMs)
        // 6번째가 들어오면 가장 오래된 1번이 버려진다.
        assertEquals(1, q.offer(chunk(20, 6)))
        assertEquals(100, q.bufferedMs)
        assertEquals(2.toByte(), q.poll(0)!![0])
        assertEquals(1L, q.droppedChunks)
    }

    @Test fun `한 번에 몰려 와도 한도까지만 남기고 최신이 남는다`() {
        val q = PcmQueue(60)
        var dropped = 0
        for (i in 1..50) dropped += q.offer(chunk(20, i.toByte()))
        assertEquals(47, dropped)
        assertEquals(60, q.bufferedMs)
        val first = q.poll(0)!![0]; val second = q.poll(0)!![0]; val third = q.poll(0)!![0]
        assertEquals(listOf(48, 49, 50), listOf(first, second, third).map { it.toInt() })
        assertNull(q.poll(0))
    }

    @Test fun `한도보다 큰 조각 하나도 버리지 않는다`() {
        val q = PcmQueue(40)
        assertEquals(0, q.offer(chunk(100)))
        assertEquals(100, q.bufferedMs)
    }

    @Test fun `한도를 줄이면 바로 줄어든다`() {
        val q = PcmQueue(300)
        for (i in 1..10) q.offer(chunk(20, i.toByte()))
        assertEquals(200, q.bufferedMs)
        q.setLimit(60)
        assertEquals(60, q.bufferedMs)
        assertEquals(8.toByte(), q.poll(0)!![0])
        // 범위 밖 값은 안으로 맞춘다
        q.setLimit(1); assertEquals(PcmQueue.MIN_LIMIT_MS, q.limitMs)
        q.setLimit(99999); assertEquals(PcmQueue.MAX_LIMIT_MS, q.limitMs)
    }

    @Test fun `offset 앞부분은 복사하지 않는다`() {
        val q = PcmQueue(100)
        q.offer(AudioCastMessages.packData(1, 1, chunk(20, 9)), 8)
        assertEquals(20, q.bufferedMs)
        assertEquals(3840, q.poll(0)!!.size)
        q.offer(ByteArray(8), 8) // 빈 조각은 무시
        assertEquals(0, q.bufferedMs)
    }

    @Test fun `기다렸다가 받는다`() {
        val q = PcmQueue(100)
        val t = Thread { Thread.sleep(50); q.offer(chunk(20, 3)) }
        t.start()
        val c = q.poll(2000)
        t.join()
        assertEquals(3.toByte(), c!![0])
        assertNull(q.poll(20))
    }

    // ───────────── 멈춤 이유 ─────────────

    @Test fun `전화가 끝나면 이어지지만 이어폰이 빠진 채면 계속 멈춘다`() {
        val g = PauseGate()
        assertTrue(g.playing)
        g.pause(PauseGate.NOISY); g.pause(PauseGate.FOCUS)
        assertFalse(g.playing)
        assertEquals(PauseGate.NOISY, g.top())
        assertFalse(g.resume(PauseGate.FOCUS)) // 전화 끝: 아직 이어폰 때문에 멈춤
        assertFalse(g.playing)
        assertTrue(PauseGate.needsUser(PauseGate.NOISY))
        assertFalse(PauseGate.needsUser(PauseGate.FOCUS))
        assertTrue(g.userResume())
        assertTrue(g.playing); assertNull(g.top())
    }

    @Test fun `전화만 왔다 가면 자동으로 재개`() {
        val g = PauseGate()
        assertTrue(g.pause(PauseGate.FOCUS))
        assertTrue(g.resume(PauseGate.FOCUS))
        assertTrue(g.playing)
        assertTrue(PauseGate.text(PauseGate.NOISY).contains("이어폰"))
        assertEquals("", PauseGate.text(null))
    }

    // ───────────── 밤 음량 제한 ─────────────

    @Test fun `밤 음량 상한`() {
        assertEquals(6, NightLimit.capIndex(15, 40))
        assertEquals(15, NightLimit.capIndex(15, 100))
        assertEquals(1, NightLimit.capIndex(15, 1)) // 10%로 맞춘 뒤 최소 1
        assertEquals(1, NightLimit.capIndex(5, 10))
        assertEquals(0, NightLimit.capIndex(0, 40))
        assertEquals(6, NightLimit.effective(12, 15, true, 40))
        assertEquals(3, NightLimit.effective(3, 15, true, 40))
        assertEquals(12, NightLimit.effective(12, 15, false, 40))
        assertEquals(15, NightLimit.effective(99, 15, false, 40))
        assertEquals(0, NightLimit.effective(-4, 15, true, 40))
    }

    // ───────────── 조각 번호 ─────────────

    @Test fun `조각 번호가 건너뛰면 센다`() {
        val t = SeqTracker()
        assertEquals(0, t.onSeq(1)); assertEquals(0, t.onSeq(2))
        assertEquals(3, t.onSeq(6)); assertEquals(3, t.missing)
        assertEquals(0, t.onSeq(6)); assertEquals(0, t.onSeq(5)) // 중복·되돌아옴 무시
        assertEquals(3, t.missing)
        t.reset(); assertEquals(0, t.onSeq(100)); assertEquals(0, t.missing)
    }
}
