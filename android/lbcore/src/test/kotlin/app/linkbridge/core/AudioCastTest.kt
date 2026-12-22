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

    // ───────────── 지연 정책(적응형 지터 버퍼) ─────────────

    private class Clock { var t = 0L; fun now() = t }

    private fun q(limit: Int, c: Clock = Clock()) = PcmQueue(limit, c::now)

    @Test fun `시작 전에는 목표만큼 모일 때까지 내보내지 않는다`() {
        val c = Clock(); val q = q(250, c)
        assertEquals(PcmQueue.START_TARGET_MS, q.targetMs)
        for (i in 1..5) q.offer(chunk(20, i.toByte())) // 100ms < 목표 120ms
        assertNull(q.poll(0))
        q.offer(chunk(20, 6)) // 120ms
        assertEquals(1.toByte(), q.poll(0)!![0])
        assertEquals(2.toByte(), q.poll(0)!![0])
    }

    @Test fun `짧은 소리 하나만 오고 끝나도 목표만큼 기다린 뒤에는 나온다`() {
        val c = Clock(); val q = q(250, c)
        q.offer(chunk(20, 7))
        assertNull(q.poll(0))
        c.t += PcmQueue.START_TARGET_MS.toLong()
        assertEquals(7.toByte(), q.poll(0)!![0])
    }

    @Test fun `재생 중 줄이 바닥나면 다시 채우고 곧 이어진 끊김이면 목표를 키운다`() {
        val c = Clock(); val q = q(250, c)
        for (i in 1..6) q.offer(chunk(20, i.toByte()))
        repeat(6) { assertNotNull(q.poll(0)) }
        assertNull(q.poll(0)) // 바닥남(언더런 시작)
        c.t += 50 // 0.4초 안에 다시 온다
        q.offer(chunk(20, 9))
        assertNull(q.poll(0)) // 다시 채우는 중: 20ms만으로는 시작하지 않는다
        for (i in 1..5) q.offer(chunk(20, 9))
        assertNotNull(q.poll(0))
        assertEquals(1L, q.underruns)
        assertEquals(PcmQueue.START_TARGET_MS + PcmQueue.STEP_MS, q.targetMs)
    }

    @Test fun `소리가 없어서 쉰 것은 목표를 키우지 않는다`() {
        val c = Clock(); val q = q(250, c)
        for (i in 1..6) q.offer(chunk(20))
        repeat(6) { q.poll(0) }
        assertNull(q.poll(0))
        c.t += 5_000 // 5초 조용했다
        for (i in 1..6) q.offer(chunk(20))
        assertNotNull(q.poll(0))
        assertEquals(0L, q.underruns)
        assertEquals(PcmQueue.START_TARGET_MS, q.targetMs)
    }

    @Test fun `한참 안정적이면 목표를 줄이되 바닥 아래로는 안 간다`() {
        val c = Clock(); val q = q(250, c)
        for (i in 1..6) q.offer(chunk(20))
        q.poll(0)
        repeat(20) { c.t += PcmQueue.CALM_MS; q.offer(chunk(20)); q.poll(0) }
        assertEquals(PcmQueue.MIN_TARGET_MS, q.targetMs)
    }

    @Test fun `목표는 한도를 넘지 않는다`() {
        val c = Clock(); val q = q(PcmQueue.MIN_LIMIT_MS, c)
        assertEquals(PcmQueue.MIN_TARGET_MS, q.targetMs)
        repeat(10) {
            for (i in 1..8) q.offer(chunk(20))
            repeat(8) { q.poll(0) }
            q.poll(0); c.t += 10
        }
        assertTrue(q.targetMs <= q.limitMs)
    }

    @Test fun `한도를 넘게 몰려 오면 목표 수준까지만 남기고 최신이 남으며 이음매를 표시한다`() {
        val c = Clock(); val q = q(200, c)
        var dropped = 0
        for (i in 1..50) dropped += q.offer(chunk(20, i.toByte()))
        assertTrue(dropped > 30)
        assertTrue(q.bufferedMs <= 200)
        assertTrue(q.bufferedMs >= q.targetMs) // 한 번에 몽땅 비우지 않는다
        val first = q.pollChunk(0)!!
        assertTrue(first.seam, "버린 자리 뒤 첫 조각은 이음매")
        var last = first
        while (true) last = q.pollChunk(0) ?: break
        assertEquals(50.toByte(), last.pcm[0])
        assertEquals(dropped.toLong(), q.droppedChunks)
    }

    @Test fun `어떤 한도에서도 쌓인 양이 한도를 넘지 않는다`() {
        for (limit in listOf(100, 120, 250, 500)) {
            val q = q(limit)
            for (i in 1..80) { q.offer(chunk(20, i.toByte())); assertTrue(q.bufferedMs <= limit, "limit=$limit buffered=${q.bufferedMs}") }
        }
    }

    @Test fun `한도보다 큰 조각 하나도 버리지 않는다`() {
        val q = q(100)
        assertEquals(0, q.offer(chunk(300)))
        assertEquals(300, q.bufferedMs)
    }

    @Test fun `목표보다 많이 쌓인 채면 250ms마다 한 조각씩 따라잡는다`() {
        val c = Clock(); val q = q(500, c)
        for (i in 1..10) q.offer(chunk(20, i.toByte())) // 200ms, 목표 120
        assertNotNull(q.poll(0)) // 시작됨(180ms)
        for (i in 11..15) q.offer(chunk(20, i.toByte())) // 280ms: 목표+60 넘음, 아직 주기 전
        assertEquals(280, q.bufferedMs)
        c.t += PcmQueue.CATCHUP_EVERY_MS
        assertEquals(1, q.offer(chunk(20, 16)))
        assertEquals(280, q.bufferedMs) // 하나 버리고 하나 들어옴
        c.t += PcmQueue.CATCHUP_EVERY_MS / 2
        assertEquals(0, q.offer(chunk(20, 17))) // 주기 전에는 안 버린다
        assertTrue(q.droppedChunks == 1L)
    }

    @Test fun `이미 목표 근처면 따라잡기로 버리지 않는다`() {
        val c = Clock(); val q = q(500, c)
        for (i in 1..6) q.offer(chunk(20))
        repeat(200) { c.t += 20; q.offer(chunk(20)); assertNotNull(q.poll(0)) }
        assertEquals(0L, q.droppedChunks)
    }

    @Test fun `한도를 줄이면 바로 줄어든다`() {
        val q = q(500)
        for (i in 1..20) q.offer(chunk(20, i.toByte()))
        assertEquals(400, q.bufferedMs)
        q.setLimit(200)
        assertTrue(q.bufferedMs <= 200)
        // 범위 밖 값은 안으로 맞춘다
        q.setLimit(1); assertEquals(PcmQueue.MIN_LIMIT_MS, q.limitMs)
        q.setLimit(99999); assertEquals(PcmQueue.MAX_LIMIT_MS, q.limitMs)
    }

    @Test fun `offset 앞부분은 복사하지 않는다`() {
        val c = Clock(); val q = q(250, c)
        q.offer(AudioCastMessages.packData(1, 1, chunk(20, 9)), 8)
        assertEquals(20, q.bufferedMs)
        c.t += 200
        assertEquals(3840, q.poll(0)!!.size)
        q.offer(ByteArray(8), 8) // 빈 조각은 무시
        assertEquals(0, q.bufferedMs)
    }

    @Test fun `기다렸다가 받는다`() {
        val q = q(250)
        val t = Thread { Thread.sleep(50); for (i in 1..6) q.offer(chunk(20, 3)) }
        t.start()
        val c = q.poll(2000)
        t.join()
        assertEquals(3.toByte(), c!![0])
    }

    @Test fun `비우면 다시 채우고 시작한다`() {
        val c = Clock(); val q = q(250, c)
        for (i in 1..8) q.offer(chunk(20))
        assertNotNull(q.poll(0))
        q.clear()
        q.offer(chunk(20))
        assertNull(q.poll(0))
    }

    @Test fun `AudioTrack 버퍼는 최소의 2배와 60ms 중 큰 값이고 프레임 단위다`() {
        assertEquals(60 * AudioCastMessages.BYTES_PER_MS, TrackSizing.bufferBytes(3000))
        assertEquals(20_000, TrackSizing.bufferBytes(10_000))
        assertEquals(0, TrackSizing.bufferBytes(10_001) % 4)
        assertTrue(TrackSizing.bufferBytes(-1) >= 60 * AudioCastMessages.BYTES_PER_MS)
        assertTrue(TrackSizing.bufferBytes(3840) > 20 * AudioCastMessages.BYTES_PER_MS * 2) // 예전 40ms보다 크다
    }

    // ───────────── 이음매·번호 ─────────────

    private fun frames(vararg lr: Pair<Int, Int>): ByteArray {
        val b = ByteArray(lr.size * 4)
        lr.forEachIndexed { i, (l, r) ->
            b[i * 4] = l.toByte(); b[i * 4 + 1] = (l shr 8).toByte(); b[i * 4 + 2] = r.toByte(); b[i * 4 + 3] = (r shr 8).toByte()
        }
        return b
    }

    private fun left(b: ByteArray, i: Int) = (b[i * 4].toInt() and 0xFF) or (b[i * 4 + 1].toInt() shl 8)

    @Test fun `이음매 표시가 없으면 소리를 건드리지 않는다`() {
        val d = Declicker()
        val a = ByteArray(960 * 4) { (it % 100).toByte() }
        val copy = a.copyOf()
        d.process(a, seam = false)
        assertTrue(a.contentEquals(copy))
    }

    @Test fun `이음매는 직전 값에서 새 값으로 부드럽게 이어진다`() {
        val d = Declicker()
        d.process(ByteArray(10 * 4).also { for (i in 0 until 10) { it[i * 4] = 0x10; it[i * 4 + 1] = 0x27 } }, false) // 마지막 L=10000
        val next = ByteArray(400 * 4)
        for (i in 0 until 400) { val v = -10000; next[i * 4] = v.toByte(); next[i * 4 + 1] = (v shr 8).toByte() }
        d.process(next, seam = true)
        // 10000 -> -10000: 한 표본에 뛰는 폭이 아주 작아야 한다(딱 소리 없음)
        var prev = 10000
        var worst = 0
        for (i in 0 until Declicker.RAMP + 2) { val v = left(next, i); worst = maxOf(worst, kotlin.math.abs(v - prev)); prev = v }
        assertTrue(worst < 400, "최대 점프 $worst")
        assertEquals(-10000, left(next, Declicker.RAMP + 5)) // 이음매 뒤는 원래 값
    }

    @Test fun `소리가 끊기면 꼬리가 0까지 내려가고 다음은 0에서 올라온다`() {
        val d = Declicker()
        d.process(frames(5000 to -5000, 8000 to -8000), false)
        assertFalse(d.silent)
        val tail = d.fadeOut()!!
        assertEquals(Declicker.RAMP * 4, tail.size)
        assertTrue(kotlin.math.abs(left(tail, 0)) < 8000 && left(tail, 0) > 7000)
        assertEquals(0, left(tail, Declicker.RAMP - 1))
        assertTrue(d.silent)
        assertNull(d.fadeOut()) // 두 번 내보내지 않는다
        val next = ByteArray(300 * 4) { if (it % 4 == 1) 0x13 else 0 } // L = 0x1300 = 4864
        d.process(next, seam = true)
        assertTrue(kotlin.math.abs(left(next, 0)) < 200) // 0에서 시작
        assertEquals(4864, left(next, 250))
    }

    @Test fun `중복·되돌아온 번호는 오래된 것으로 본다`() {
        val s = SeqTracker()
        assertFalse(s.isOld(5))
        s.onSeq(5); s.onSeq(6)
        assertTrue(s.isOld(6)); assertTrue(s.isOld(3))
        assertFalse(s.isOld(7)); assertFalse(s.isOld(10))
        s.reset(); assertFalse(s.isOld(1))
        // 번호가 한 바퀴 돌아도(u32) 새 번호는 새 것
        s.onSeq(0xFFFF_FFFFL)
        assertFalse(s.isOld(0)); assertEquals(0L, s.onSeq(0))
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
