package app.linkbridge.link

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import app.linkbridge.core.ScreenMessages
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 화면 영상 H.264(Annex B) 풀기: `MediaCodec` 하드웨어 디코더가 [surface]에 바로 그린다. 자기 스레드 하나에서만 코덱을 만진다.
 * - 장은 온 차례대로 모두 넣는다. 그릴 곳이 없거나(화면이 뒤에 있음) 키프레임을 기다리는 중이면 버리되 [Callback.consumed]는 알린다(보내는 쪽이 멈추지 않게).
 * - 그릴 곳이 새로 생기면 코덱을 새로 만들고 키프레임을 청한다.
 * - 코덱 오류는 한 번은 다시 만들어 보고, 또 나거나 장을 넣어도 3초 동안 그림이 안 나오면 [Callback.failed](JPEG로 바꿔 달라고 한다).
 * 실기기에서는 확인하지 못했다.
 */
internal class H264Decoder(private val width: Int, private val height: Int, private val cb: Callback) {
    interface Callback {
        fun consumed(seq: Long)
        fun needKey(seq: Long)
        fun failed(seq: Long)
        fun rendered(seq: Long, decodeStartNs: Long)
        /** 장은 왔지만 그릴 곳이 없어 버렸다(연결은 살아 있다). */
        fun hidden(seq: Long)
    }

    private val q = LinkedBlockingQueue<ScreenMessages.Frame>()
    @Volatile private var resyncAsked = false
    @Volatile var surface: Surface? = null
    @Volatile private var closed = false

    private var codec: MediaCodec? = null
    private var bound: Surface? = null
    private var waitingKey = true
    private var askedKey = false
    private var askedAtNs = 0L
    private var errors = 0
    private var dead = false
    /** 넣었지만 아직 그림이 안 나온 첫 장의 시각(ns, 없으면 0). */
    private var silentSince = 0L
    private var silentCount = 0
    private var lastFedNs = 0L
    /** 빠르게 풀라는 부탁을 붙여도 되는가: 붙인 채로 한 번이라도 말썽이 나면 이 세션에서는 빼고 다시 해 본다. */
    private var fastOk = true
    private var openedFast = false
    private val fedAt = HashMap<Long, Long>()
    private val info = MediaCodec.BufferInfo()

    private val thread = Thread({ loop() }, "lb-screen-h264").apply { isDaemon = true; start() }

    fun submit(f: ScreenMessages.Frame) { q.offer(f) }

    /** 중간 장을 넣지 않았다(일시정지 등): 키프레임을 다시 청하고 그때까지 버린다. */
    fun resync() { resyncAsked = true }

    fun close() { closed = true; thread.interrupt() }

    private fun loop() {
        // 화면을 그리는 일과 같은 순위로: 다른 일에 밀리면 장 간격이 들쭉날쭉해진다.
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }
        var lastSeq = 0L
        while (!closed) {
            // 푸는 중인 장이 있으면 다 되는 대로 바로 보인다(5ms 마다만 보면 장 간격이 들쭉날쭉해 화면이 끊겨 보인다).
            val f = try { q.poll(if (fedAt.isEmpty() || System.nanoTime() - lastFedNs > 50_000_000L) 5 else 1, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { break }
            if (f != null) lastSeq = f.seq
            val s = surface
            try {
                if (s !== bound) { release(); bound = s; waitingKey = true; askedKey = false }
                if (resyncAsked) { resyncAsked = false; waitingKey = true; askedKey = false }
                if (dead || s == null) {
                    if (f != null) { cb.consumed(f.seq); if (!dead) cb.hidden(f.seq) }
                    continue
                }
                if (f != null) feed(f, s)
                drain()
                if (silentCount >= SILENT_FRAMES && System.nanoTime() - silentSince > SILENT_NS && !retryPlain()) giveUp(lastSeq)
            } catch (e: Exception) {
                release()
                waitingKey = true; askedKey = false
                if (f != null) cb.consumed(f.seq)
                // 그릴 곳이 사라지는 중에 난 오류는 고장이 아니다.
                if (surface === s && s?.isValid == true && !retryPlain() && ++errors >= 2) giveUp(lastSeq)
            }
        }
        release()
    }

    private fun giveUp(seq: Long) {
        if (dead) return
        dead = true
        release()
        cb.failed(seq)
    }

    private fun feed(f: ScreenMessages.Frame, s: Surface) {
        if (waitingKey && f.flags and ScreenMessages.FLAG_KEY == 0) {
            cb.consumed(f.seq)
            // 부탁이 가다가 사라질 수 있으니 올 때까지 0.5초마다 다시 부탁한다.
            val now = System.nanoTime()
            if (!askedKey || now - askedAtNs > 500_000_000L) { askedKey = true; askedAtNs = now; cb.needKey(f.seq) }
            return
        }
        val c = codec ?: open(s).also { codec = it }
        val len = f.data.size - f.dataOffset
        val deadline = System.nanoTime() + INPUT_WAIT_NS
        var i = c.dequeueInputBuffer(5_000)
        while (i < 0) {
            check(System.nanoTime() < deadline && !closed) { "no input buffer" }
            drain()
            i = c.dequeueInputBuffer(5_000)
        }
        val buf = c.getInputBuffer(i)!!
        buf.clear(); buf.put(f.data, f.dataOffset, len)
        lastFedNs = System.nanoTime(); fedAt[f.seq] = lastFedNs
        if (fedAt.size > 64) fedAt.keys.minOrNull()?.let { fedAt.remove(it) }
        c.queueInputBuffer(i, 0, len, f.seq, 0)
        waitingKey = false
        if (silentCount++ == 0) silentSince = System.nanoTime()
        cb.consumed(f.seq)
    }

    /** 빠르게 풀라는 부탁을 붙여 열고, 기기가 그 부탁을 받지 않으면 예전 설정으로 연다. */
    private fun open(s: Surface): MediaCodec {
        if (fastOk) try { return open(s, fast = true).also { openedFast = true } } catch (_: Exception) { fastOk = false }
        openedFast = false
        return open(s, fast = false)
    }

    /** 빠른 설정으로 열었다가 말썽이 났으면 보통 설정으로 한 번 더 해 볼 차례인가. */
    private fun retryPlain(): Boolean {
        if (!openedFast) return false
        fastOk = false; openedFast = false
        release(); waitingKey = true; askedKey = false
        return true
    }

    private fun open(s: Surface, fast: Boolean): MediaCodec {
        val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            fmt.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            fmt.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            if (Build.VERSION.SDK_INT >= 30) fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            if (fast) {
                fmt.setInteger(MediaFormat.KEY_PRIORITY, 0) // 실시간
                fmt.setInteger(MediaFormat.KEY_FRAME_RATE, 60)
                fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, 120) // 한 장을 8ms 안에 풀 만한 속도
            }
            c.configure(fmt, s, null, 0)
            c.start()
        } catch (e: Exception) {
            c.release()
            throw e
        }
        return c
    }

    private fun drain() {
        val c = codec ?: return
        while (true) {
            val i = c.dequeueOutputBuffer(info, 0)
            if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
            if (i < 0) return
            c.releaseOutputBuffer(i, true)
            silentCount = 0; errors = 0
            val seq = info.presentationTimeUs
            val fed = fedAt[seq] ?: System.nanoTime()
            fedAt.keys.removeAll { it <= seq } // 순서대로 나온다: 앞 번호가 안 나왔으면 앞으로도 안 나온다
            cb.rendered(seq, fed)
        }
    }

    private fun release() {
        codec?.let { c -> runCatching { c.stop() }; runCatching { c.release() } }
        codec = null
        silentCount = 0
        fedAt.clear()
    }

    companion object {
        private const val INPUT_WAIT_NS = 2_000_000_000L
        private const val SILENT_NS = 3_000_000_000L
        private const val SILENT_FRAMES = 8
    }
}
