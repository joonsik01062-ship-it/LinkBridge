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
    private var errors = 0
    private var dead = false
    /** 넣었지만 아직 그림이 안 나온 첫 장의 시각(ns, 없으면 0). */
    private var silentSince = 0L
    private var silentCount = 0
    private val fedAt = HashMap<Long, Long>()
    private val info = MediaCodec.BufferInfo()

    private val thread = Thread({ loop() }, "lb-screen-h264").apply { isDaemon = true; start() }

    fun submit(f: ScreenMessages.Frame) { q.offer(f) }

    /** 중간 장을 넣지 않았다(일시정지 등): 키프레임을 다시 청하고 그때까지 버린다. */
    fun resync() { resyncAsked = true }

    fun close() { closed = true; thread.interrupt() }

    private fun loop() {
        var lastSeq = 0L
        while (!closed) {
            val f = try { q.poll(5, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { break }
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
                if (silentCount >= SILENT_FRAMES && System.nanoTime() - silentSince > SILENT_NS) giveUp(lastSeq)
            } catch (e: Exception) {
                release()
                waitingKey = true; askedKey = false
                if (f != null) cb.consumed(f.seq)
                // 그릴 곳이 사라지는 중에 난 오류는 고장이 아니다.
                if (surface === s && s?.isValid == true && ++errors >= 2) giveUp(lastSeq)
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
            if (!askedKey) { askedKey = true; cb.needKey(f.seq) }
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
        fedAt[f.seq] = System.nanoTime()
        if (fedAt.size > 64) fedAt.keys.minOrNull()?.let { fedAt.remove(it) }
        c.queueInputBuffer(i, 0, len, f.seq, 0)
        waitingKey = false
        if (silentCount++ == 0) silentSince = System.nanoTime()
        cb.consumed(f.seq)
    }

    private fun open(s: Surface): MediaCodec {
        val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            fmt.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            fmt.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            if (Build.VERSION.SDK_INT >= 30) fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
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
            cb.rendered(seq, fedAt.remove(seq) ?: System.nanoTime())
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
