package app.linkbridge.link

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.view.Surface
import app.linkbridge.core.Json
import app.linkbridge.core.MsgType
import app.linkbridge.core.RelCoalescer
import app.linkbridge.core.ScreenFlow
import app.linkbridge.core.ScreenMessages
import app.linkbridge.core.ScreenPerf
import app.linkbridge.core.ScreenQuality
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * 폰이 조종 주인(controller)일 때의 화면 공유 세션 하나(규격 2.7): 노트북 화면을 받아 그리고, 조작을 보낸다.
 * 화면은 [ScreenViewerActivity]가 그린다. 이 객체는 화면 없이도 상태를 들고 있어 액티비티가 다시 만들어져도 이어진다.
 * 모든 네트워크 호출은 백그라운드 스레드에서 한다(메인 스레드에서 부르지 않는다).
 */
object ScreenViewer {
    interface Listener {
        /** 노트북이 수락했다(해상도·조작 허용 여부). */
        fun onAccepted(width: Int, height: Int, controlGranted: Boolean)
        /** 새 화면 한 장(최신 것만 온다). */
        fun onFrame(bmp: Bitmap)
        /** H.264 영상 한 장이 [setVideoSurface]에 준 화면에 그려졌다([width]x[height]). */
        fun onVideoFrame(width: Int, height: Int) {}
        /** H.264 장이 왔지만 그릴 곳이 없어 버렸다(화면이 뒤에 있음): 연결이 살아 있다는 표시. */
        fun onVideoHidden() {}
        /** 노트북 커서 위치·모양이 바뀌었다(그리기만 다시 요청하면 된다; 값은 [ScreenViewer.cursor]에서 읽는다). 주 스레드에서 불린다. */
        fun onCursor() {}
        /** 노트북이 "입력이 막혔다"고 알렸다(앞 창이 관리자 권한·잠금 화면 등). 같은 이유는 30초에 한 번만 온다. 주 스레드. */
        fun onInputBlocked(reason: String) {}
        /** 끝났다. [reason]은 쉬운 말로 바꿀 수 있는 코드(`busy`·`disabled`·`unsupported`·`user`·`peer_gone`·`timeout`·`send_failed` 등). */
        fun onEnded(reason: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadScheduledExecutor { r -> Thread({ runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }; r.run() }, "lb-screen-io").apply { isDaemon = true } }
    private val decoder = Executors.newSingleThreadExecutor { r -> Thread(r, "lb-screen-dec").apply { isDaemon = true } }
    private val pending = AtomicReference<ByteArray?>(null)
    /** H.264 풀기(세션마다 새로). 이 폰에서 한 번 실패하면 앱이 떠 있는 동안 JPEG만 청한다. */
    private var video: H264Decoder? = null
    private var videoSurface: Surface? = null
    @Volatile private var h264Broken = false
    private val videoLock = Any()
    private val videoPosted = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 화면이 H.264를 그릴 곳(없어지면 null). 주 스레드에서 부른다. */
    fun setVideoSurface(s: Surface?) = synchronized(videoLock) { videoSurface = s; video?.surface = s }

    @Volatile private var sessionId: String? = null
    @Volatile private var deviceId: String? = null
    @Volatile private var listener: Listener? = null
    @Volatile private var accepted = false
    /** 노트북이 `screen_ack`를 받아들였다: 장을 화면에 넘길 때마다 확인을 돌려준다(옛 노트북이면 false). */
    @Volatile private var ackOn = false
    /** 화면 보기가 가려져 있다: 해독·ACK 를 쉰다(노트북은 확인이 없으면 2초에 한 장만 보낸다). 마지막 장은 들고 있다가 돌아오면 그린다. */
    @Volatile private var videoPaused = false

    fun setVideoPaused(on: Boolean) {
        // 쉬는 동안 건너뛴 H.264 장이 있으니 키프레임부터 다시 받는다. 플래그를 풀기 **전에** 표시해야 빠진 참조를 가진 장이 끼어들지 않는다.
        if (videoPaused && !on) resyncVideo()
        videoPaused = on
        val sid = sessionId ?: return
        if (!on && pending.get() != null) decoder.execute { drain(sid) }
    }
    @Volatile var imgW = 0; private set
    @Volatile var imgH = 0; private set
    @Volatile var controlGranted = false; private set
    private var seq = 0L
    private var timeout: Runnable? = null
    /** 세션 번호를 가져가며 비우는 일(시작·끝)을 한 번에 하나만: 정지가 두 번 불려도 SCREEN_STOP·onEnded는 한 번만 나간다. */
    private val endLock = Any()

    // ── 지연 측정·커서(규격 2.40, docs/제작-지연.md) ──
    /** 노트북이 커서를 따로 보내기로 했다(`cursor: true`). 그러면 폰이 직접 커서를 그린다. */
    @Volatile var cursorOn = false; private set
    @Volatile private var perfOn = false
    @Volatile private var captureKind = ""
    val cursor = ScreenPerf.CursorPredictor()
    private val clock = ScreenPerf.ClockSync()
    private val rtt = app.linkbridge.core.RttMeter()
    /** 노트북까지 왕복(ms). 세션이 없거나 한동안 답이 없으면 null. */
    fun rttMs(): Long? = if (sessionId == null) null else rtt.medianMs(SystemClock.elapsedRealtime())
    private val stats = ScreenPerf.Stats()
    /** 터치 → 노트북이 입력을 넣음 → 커서 메시지까지의 왕복 어림(규격 2.40.4). */
    private val inputRtt = ScreenPerf.InputRtt()
    private val blockThrottle = ScreenPerf.BlockThrottle()
    private val cursorDirty = java.util.concurrent.atomic.AtomicBoolean(false)
    private val recvUs = HashMap<Long, Long>()
    private val timings = HashMap<Long, ScreenPerf.Timing>()
    /** 마지막으로 화면에 넘긴 장의 번호와 해독을 마친 시각(나노초): 그리는 쪽이 첫 그리기까지의 시간을 잰다. */
    @Volatile var lastSeq = -1L; private set
    @Volatile var lastDecodedNs = 0L; private set
    private val pending2 = java.util.concurrent.ConcurrentHashMap<Long, ScreenPerf.StageMs>()
    private val pingTick = object : Runnable {
        var n = 0
        override fun run() {
            val sid = sessionId ?: return
            val dev = deviceId ?: return
            if (!accepted) return
            // 영상 없는 세션(핸드폰 마우스)도 왕복 표시를 위해 묻는다.
            io.execute { LinkRuntime.sendScreenFrame(dev, MsgType.SCREEN_CLOCK_PING, ScreenPerf.pingBody(sid, nowUs())) }
            n++
            main.postDelayed(this, if (cursorOn && n < 8) 200L else 2_000L)
        }
    }
    /** 커서 감시(규격 2.40 필드만 사용): 노트북은 안 움직여도 250ms마다 커서를 보낸다. 1.5초 넘게 안 오면 시계 핑으로 '다시 보내 줘'를 요청한다(옛 노트북은 핑에 퐁만 한다). */
    @Volatile private var lastPokeAt = Long.MIN_VALUE / 2
    @Volatile private var acceptedAt = 0L
    private val cursorWatch = object : Runnable {
        override fun run() {
            val sid = sessionId ?: return
            val dev = deviceId ?: return
            if (!accepted || !cursorOn) return
            val now = SystemClock.elapsedRealtime()
            if (ScreenPerf.CursorWatch.shouldPoke(now, cursor.lastArrivalMs(), acceptedAt, lastPokeAt)) {
                lastPokeAt = now
                io.execute { LinkRuntime.sendScreenFrame(dev, MsgType.SCREEN_CLOCK_PING, ScreenPerf.pingBody(sid, nowUs())) }
            }
            main.postDelayed(this, 500L)
        }
    }

    private fun nowUs() = SystemClock.elapsedRealtimeNanos() / 1_000

    val active: Boolean get() = sessionId != null
    /** 지금(마지막) 세션이 영상 있는 화면 보기인가(false = 핸드폰 마우스). */
    @Volatile var videoSession = true; private set

    fun attach(l: Listener?) { listener = l }

    /** [l] 이 지금 듣는 쪽일 때만 떼어 낸다(화면 이동 때 새 화면이 이미 붙어 있으면 건드리지 않는다). */
    fun detach(l: Listener) { if (listener === l) listener = null }

    /** 시작 요청을 보낸다. 이미 세션이 있으면 false. 8초 안에 수락이 없으면 `timeout`으로 끝낸다. */
    fun start(device: String, control: Boolean, l: Listener, video: Boolean = true, perf: Boolean = false, quality: String? = null, h264: Boolean = false): Boolean {
        val sid = ScreenMessages.newSessionId()
        synchronized(endLock) {
            if (sessionId != null) return false
            sessionId = sid; deviceId = device
        }
        main.removeCallbacks(cursorWatch)
        main.removeCallbacks(pingTick) // 앞 세션의 박자가 남아 있으면 두 갈래로 돈다
        lastEndReason = null
        videoSession = video
        inputHeld = false
        listener = l; accepted = false; ackOn = false; controlGranted = false; seq = 0
        cursorOn = false; perfOn = perf; captureKind = ""; timingSeen = false; encoderHw = null; videoPaused = false
        // 노트북은 세션마다 커서 번호를 1부터 센다: 앞 세션의 번호·표본·손가락 상태를 비우지 않으면 새 커서 소식이 옛 메시지로 버려져 옛 자리에 박힌다.
        cursor.reset(); lastPokeAt = Long.MIN_VALUE / 2; acceptedAt = 0L
        synchronized(this) { recvUs.clear(); timings.clear(); pending2.clear() }
        synchronized(relLock) { rel.clear(); relQueued = false }
        ptrLatest.drop()
        inputRtt.clear(); rtt.clear()
        timeout = Runnable { if (!accepted && sessionId == sid) end("timeout", notifyPeer = true) }.also { main.postDelayed(it, 8_000) }
        io.execute {
            // 화질 단계(규격 2.40.3): 영상 없는 세션(핸드폰 마우스)은 보내지 않는다. 옛 노트북은 모르는 필드를 무시한다.
            val q = ScreenQuality.normalize(quality)
            val (mw, mh) = ScreenQuality.maxSize(q)
            val ok = LinkRuntime.sendScreenFrame(device, MsgType.SCREEN_START_REQUEST, ScreenMessages.startRequest(sid, mw, mh, if (video) 60 else 30, control, video, screenAck = true, cursor = video, perf = video && perf, quality = if (video) q else null, h264 = video && h264 && !h264Broken))
            if (!ok && sessionId == sid) end("send_failed", notifyPeer = false)
        }
        return true
    }

    /** 핸드폰 마우스·화면 보기를 떠나(홈·전원 버튼) 유예 중이다: 누른 것을 놓는 것 말고는 보내지 않는다. */
    @Volatile var inputHeld = false

    /** 사용자가 종료(우측 상단 버튼·뒤로 가기·앱을 떠남). */
    fun stop() = end("user", notifyPeer = true)

    /** 화면 쪽 사정(유예 만료·와이파이 끊김)으로 끝낸다. 노트북에는 평범한 `user` 종료로 알리고, 이 폰의 [lastEndReason]에는 [reason]을 남긴다. */
    fun stopBecause(reason: String) = end(reason, notifyPeer = true, peerReason = "user")

    /** 마지막으로 끝난 이유 코드([app.linkbridge.core.ScreenGrace.endText]로 한 줄 문장이 된다). 새 세션을 시작하면 비운다. 조종 화면이 보여 줄 수 있다. */
    @Volatile var lastEndReason: String? = null; private set
    @Volatile var lastEndAtMs = 0L; private set

    private fun end(reason: String, notifyPeer: Boolean, peerReason: String = reason) {
        val sid: String
        val dev: String?
        synchronized(endLock) {
            sid = sessionId ?: return
            dev = deviceId
            sessionId = null; deviceId = null; accepted = false
        }
        lastEndReason = reason; lastEndAtMs = System.currentTimeMillis()
        main.removeCallbacks(pingTick); main.removeCallbacks(cursorWatch)
        timeout?.let { main.removeCallbacks(it) }; timeout = null
        pending.set(null); cursorOn = false
        synchronized(videoLock) { video?.close(); video = null }
        synchronized(relLock) { rel.clear(); relQueued = false }
        ptrLatest.drop()
        // 정지 알림이 한 번 실패해도 노트북이 세션(과 눌린 버튼)을 붙잡지 않게 몇 번 더 보낸다.
        if (notifyPeer && dev != null) io.execute {
            for (attempt in 1..3) {
                if (LinkRuntime.sendScreenFrame(dev, MsgType.SCREEN_STOP, ScreenMessages.stop(sid, peerReason))) break
                if (attempt < 3) SystemClock.sleep(300)
            }
        }
        val l = listener
        main.post { l?.onEnded(reason) }
    }

    /** 연결이 끊겼을 때 서비스가 알린다. */
    fun onPeerGone(device: String) { if (device.equals(deviceId, ignoreCase = true)) end("peer_gone", notifyPeer = false) }

    /** 직접 연결된 기기 목록이 바뀔 때: 세션 상대가 빠졌으면(끊김·엔진 정지) 끝낸다(남은 죽은 세션이 새 화면·마우스를 막지 않게). */
    fun onLinks(connected: List<String>) {
        val d = deviceId ?: return
        if (connected.none { it.equals(d, ignoreCase = true) }) onPeerGone(d)
    }

    /** 직접 연결이 받은 화면 관련 프레임. */
    fun onFrame(peerId: String, type: MsgType, body: ByteArray) {
        val sid = sessionId ?: return
        if (!peerId.equals(deviceId, ignoreCase = true)) return
        when (type) {
            MsgType.SCREEN_START_ACCEPT -> {
                val a = ScreenMessages.parseAccept(body) ?: return
                if (!a.sessionId.equals(sid, true)) return
                if (!a.accept) { end(a.reason?.takeUnless { app.linkbridge.core.ResumePolicy.retryable(it) } ?: "denied", notifyPeer = false); return }
                blockThrottle.reset(); accepted = true; ackOn = a.screenAck; imgW = a.width; imgH = a.height; controlGranted = a.controlGranted
                cursorOn = a.cursor; captureKind = a.capture ?: ""
                acceptedAt = SystemClock.elapsedRealtime()
                main.removeCallbacks(pingTick); main.post(pingTick.also { it.n = 0 })
                if (a.cursor) { main.removeCallbacks(cursorWatch); main.postDelayed(cursorWatch, 1_000L) }
                timeout?.let { main.removeCallbacks(it) }
                val l = listener
                main.post { l?.onAccepted(a.width, a.height, a.controlGranted) }
            }
            MsgType.SCREEN_STOP -> {
                val s = ScreenMessages.parseStop(body) ?: return
                if (s.sessionId.equals(sid, true)) end(app.linkbridge.core.ResumePolicy.fromPeer(s.reason), notifyPeer = false)
            }
            MsgType.SCREEN_CURSOR -> {
                if (!accepted || !cursorOn) return
                val c = ScreenPerf.parseCursor(body) ?: return
                if (!c.sessionId.equals(sid, true)) return
                cursor.onRemote(c.n, c.x, c.y, c.shape, c.visible, SystemClock.elapsedRealtime(), c.tUs)
                if (c.ia > 0) inputRtt.onAck(c.ia, System.nanoTime())
                val l = listener
                c.blocked?.let { why -> if (blockThrottle.shouldShow(why, SystemClock.elapsedRealtime())) main.post { l?.onInputBlocked(why) } }
                // 120Hz로 와도 그리기 요청은 한 번에 하나만 쌓는다.
                // post 가 거절되면(루퍼 종료 중) 표시를 되돌려 이후 그리기 요청이 영영 막히지 않게 한다.
                if (l != null && cursorDirty.compareAndSet(false, true) && !main.post { cursorDirty.set(false); l.onCursor() }) cursorDirty.set(false)
            }
            MsgType.SCREEN_CLOCK_PONG -> {
                val c3 = nowUs()
                val p = ScreenPerf.parsePong(body) ?: return
                if (p.sessionId.equals(sid, true) && clock.add(p.c0, p.s1, p.s2, c3)) rtt.add(((c3 - p.c0) - (p.s2 - p.s1)) / 1_000, SystemClock.elapsedRealtime())
            }
            MsgType.SCREEN_FRAME_TIMING -> {
                val t = ScreenPerf.parseTiming(body) ?: return
                if (!t.sessionId.equals(sid, true)) return
                synchronized(this) { t.hw?.let { encoderHw = it }; timings[t.seq] = t; if (timings.size > 32) timings.keys.minOrNull()?.let { timings.remove(it) } }
            }
            MsgType.SCREEN_DATA -> {
                if (!accepted) return
                // 늦게 도착한 옛 화면은 버리고 최신 한 장만 해독한다(지연이 쌓이지 않게).
                val fr = ScreenMessages.unpackData(body, sid) ?: return
                synchronized(this) { recvUs[fr.seq] = nowUs(); if (recvUs.size > 32) recvUs.keys.minOrNull()?.let { recvUs.remove(it) } }
                // H.264 장은 앞 장에 이어지므로 하나도 버리지 않고 차례로 푼다(흐름은 수신확인이 묶는다).
                if (ScreenMessages.isH264(fr.data, fr.dataOffset)) { if (!videoPaused) videoDecoder(sid)?.submit(fr); return }
                val had = pending.getAndSet(body)
                if (had == null && !videoPaused) decoder.execute { drain(sid) }
            }
            else -> {}
        }
    }

    /** 중간 장을 넣지 않고 다시 보이게 될 때 부른다: 노트북에 키프레임을 청한다. */
    fun resyncVideo() = synchronized(videoLock) { video?.resync() }

    private fun videoDecoder(sid: String): H264Decoder? = synchronized(videoLock) {
        if (sessionId != sid) return null
        video ?: H264Decoder(imgW, imgH, object : H264Decoder.Callback {
            override fun consumed(seq: Long) = ack(sid, seq)
            override fun needKey(seq: Long) = ack(sid, seq, needKey = true)
            override fun failed(seq: Long) { h264Broken = true; ack(sid, seq, mjpeg = true) }
            override fun rendered(seq: Long, decodeStartNs: Long) = videoShown(sid, seq, decodeStartNs)
            override fun hidden(seq: Long) { main.post { if (sessionId == sid) listener?.onVideoHidden() } }
        }).also { it.surface = videoSurface; video = it }
    }

    private val ackLatest = AtomicReference<Triple<String, String, Long>?>(null)

    private fun ack(sid: String, seq: Long, needKey: Boolean = false, mjpeg: Boolean = false) {
        val dev = deviceId ?: return
        if (!ackOn || sessionId != sid) return
        if (!needKey && !mjpeg) {
            // 확인은 '여기까지 받았다'는 뜻이라 최신 번호 하나면 된다: 보내는 길이 막혀 있는 동안 줄줄이 쌓여 조작을 늦추지 않게 합친다.
            if (ackLatest.getAndSet(Triple(dev, sid, seq)) == null) io.execute { ackLatest.getAndSet(null)?.let { (d, s, n) -> LinkRuntime.sendScreenFrame(d, MsgType.SCREEN_ACK, ScreenFlow.ackBody(s, n)) } }
            return
        }
        io.execute { LinkRuntime.sendScreenFrame(dev, MsgType.SCREEN_ACK, ScreenFlow.ackBody(sid, seq, needKey, mjpeg)) }
    }

    private fun videoShown(sid: String, seq: Long, decodeStartNs: Long) {
        if (sessionId != sid) return
        recordStages(seq, decodeStartNs, System.nanoTime())
        // 주 스레드에는 한 번에 하나만 쌓는다.
        if (videoPosted.compareAndSet(false, true) && !main.post { videoPosted.set(false); if (sessionId == sid) listener?.onVideoFrame(imgW, imgH) }) videoPosted.set(false)
    }

    /** 단계별 시간: 캡처·압축은 노트북이 알린 값, 전송은 시계 맞춤으로 어림, 해독은 폰에서 잰다. 표시(첫 그리기까지)는 그린 뒤 채운다. */
    private fun recordStages(seq: Long, decStart: Long, decodedNs: Long) {
        val rUs = synchronized(this) { recvUs.remove(seq) }
        val tm = synchronized(this) { timings.remove(seq) }
        val off = clock.best()?.first
        val transferMs = if (tm != null && rUs != null && off != null) ((rUs - (tm.txUs - off)) / 1000.0).coerceAtLeast(0.0) else 0.0
        pending2[seq] = ScreenPerf.StageMs(
            capture = (tm?.capUs ?: 0) / 1000.0, encode = (tm?.encUs ?: 0) / 1000.0, transfer = transferMs,
            decode = (decodedNs - decStart) / 1_000_000.0,
        )
        if (pending2.size > 16) pending2.keys.minOrNull()?.let { pending2.remove(it) }
        if (tm != null) timingSeen = true
        lastSeq = seq; lastDecodedNs = decodedNs
    }

    private fun drain(sid: String) {
        while (true) {
            val body = pending.getAndSet(null) ?: return
            if (sessionId != sid) return
            if (videoPaused) { pending.compareAndSet(null, body); return }
            val f = ScreenMessages.unpackData(body, sid) ?: continue
            // 그림 크기를 먼저 확인한다: 터무니없이 큰 그림은 풀지 않고, 큰 그림은 줄여서 푼다(메모리 보호).
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            runCatching { BitmapFactory.decodeByteArray(f.data, f.dataOffset, f.data.size - f.dataOffset, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || bounds.outWidth > 8192 || bounds.outHeight > 8192) continue
            val sample = if (bounds.outWidth.toLong() * bounds.outHeight > 4096L * 2304L) 2 else 1
            val decStart = System.nanoTime()
            val bmp = decode(f, bounds.outWidth, bounds.outHeight, sample) ?: continue
            val decodedNs = System.nanoTime()
            if (sessionId != sid) return
            imgW = bmp.width; imgH = bmp.height
            recordStages(f.seq, decStart, decodedNs)
            lastBytes = (f.data.size - f.dataOffset).toLong()
            val l = listener
            // 주 스레드가 이 그림을 가져갈 때까지 기다린다: 밀렸을 때 화면에 걸린 비트맵을 다시 풀어 그림이 찢기지 않게(그동안 온 장은 최신 하나만 남는다).
            val taken = java.util.concurrent.CountDownLatch(1)
            if (main.post { if (sessionId == sid) l?.onFrame(bmp); taken.countDown() }) runCatching { taken.await(200, java.util.concurrent.TimeUnit.MILLISECONDS) }
            // 해독을 마쳐 화면에 넘겼다: 보낸 쪽이 다음 장을 보내도 된다(누적 확인). 건너뛴 중간 장은 번호가 큰 쪽 확인으로 함께 풀린다.
            val dev = deviceId
            if (ackOn && dev != null) io.execute { LinkRuntime.sendScreenFrame(dev, MsgType.SCREEN_ACK, ScreenFlow.ackBody(sid, f.seq)) }
        }
    }

    @Volatile private var lastBytes = 0L
    @Volatile private var timingSeen = false
    private val ring = arrayOfNulls<Bitmap>(3)
    private var ringIdx = 0

    /** JPEG 한 장을 푼다. 같은 크기의 비트맵 세 개를 돌려 쓴다(장마다 새로 만들지 않아 메모리·GC 지연이 줄어든다). 재사용이 안 되면 새로 만든다. */
    private fun decode(f: ScreenMessages.Frame, w: Int, h: Int, sample: Int): Bitmap? {
        val len = f.data.size - f.dataOffset
        if (sample == 1) {
            val cand = ring[ringIdx]
            if (cand != null && !cand.isRecycled && cand.isMutable && cand.width == w && cand.height == h) {
                val o = BitmapFactory.Options().apply { inMutable = true; inBitmap = cand }
                val r = runCatching { BitmapFactory.decodeByteArray(f.data, f.dataOffset, len, o) }.getOrNull()
                if (r != null) { ring[ringIdx] = r; ringIdx = (ringIdx + 1) % ring.size; return r }
            }
            val o = BitmapFactory.Options().apply { inMutable = true }
            val r = runCatching { BitmapFactory.decodeByteArray(f.data, f.dataOffset, len, o) }.getOrNull() ?: return null
            ring[ringIdx] = r; ringIdx = (ringIdx + 1) % ring.size
            return r
        }
        return runCatching { BitmapFactory.decodeByteArray(f.data, f.dataOffset, len, BitmapFactory.Options().apply { inSampleSize = sample }) }.getOrNull()
    }

    /** 그리는 쪽이 [seq] 장을 처음 그렸다(해독 끝난 뒤 [decodedNs]부터 걸린 시간 = 표시). 지연 표시줄 통계에 넣는다. */
    fun frameShown(seq: Long, decodedNs: Long) {
        val st = pending2.remove(seq) ?: return
        val drawMs = (System.nanoTime() - decodedNs) / 1_000_000.0
        stats.add(st.copy(draw = drawMs), lastBytes, SystemClock.elapsedRealtime())
    }

    /** 노트북이 알려 준 압축 방식(지연 표시용). 옛 노트북이면 null. */
    @Volatile private var encoderHw: Boolean? = null

    /** 지연 표시줄 문장(설정에서 켠 경우만 화면에 보인다). */
    fun overlayText(): String {
        val now = SystemClock.elapsedRealtime()
        val s = if (stats.samples() > 0) stats.avgMs() else null
        return ScreenPerf.overlayLine(s, stats.fps(now), lastBytes, if (video == null) "JPEG" else when (encoderHw) { true -> "H.264 하드웨어"; false -> "H.264 소프트웨어"; null -> "H.264" }, captureKind.ifEmpty { "?" }.uppercase(), clock.ready(), timingSeen, inputRtt.avgMs()) + (if (imgW > 0) " · 받는 크기 ${imgW}×${imgH}" else "")
    }


    // 커서 이동(rel)은 보내는 스레드가 막혀 있는 동안 줄줄이 쌓이지 않게 한곳에 합쳐 두고, 보낼 때 오래된 조각은 버린다(순간이동 방지).
    private val rel = RelCoalescer()
    private val relLock = Any()
    private var relQueued = false

    // 끌기 중 절대 위치 이동(ptr move)도 같은 원리: 보내는 스레드가 바쁘면 최신 위치 하나만 남긴다(순서대로 줄줄이 보내 늦게 따라오지 않게).
    private val ptrLatest = app.linkbridge.core.LatestPointer<Json.Obj>()

    private fun isPtrMove(e: Json.Obj) = (e["k"] as? Json.Str)?.v == "ptr" && (e["a"] as? Json.Str)?.v == "move" && e["hold"] == null
    private fun isPtr(e: Json.Obj) = (e["k"] as? Json.Str)?.v == "ptr"

    private fun isRel(e: Json.Obj) = (e["k"] as? Json.Str)?.v == "rel"
    private fun num(e: Json.Obj, k: String) = ((e[k] as? Json.Num)?.text?.toDoubleOrNull() ?: 0.0).toInt()

    /** 전송 스레드에서: 모인 이동을 꺼낸다(없으면 빈 목록). */
    private fun takeRel(): List<Json.Obj> {
        val d = synchronized(relLock) { relQueued = false; rel.take(android.os.SystemClock.uptimeMillis()) } ?: return emptyList()
        return ScreenMessages.relParts(d.first, d.second)
    }

    private fun sendNow(sid: String, dev: String, events: List<Json.Obj>) {
        // 세션이 막 끝났어도 '놓기'는 보낸다(정지 알림보다 먼저 줄 서 있다).
        if (events.isEmpty() || (sessionId != sid && events.none { (it["a"] as? Json.Str)?.v == "up" })) return
        val n = ++seq
        inputRtt.sent(n, System.nanoTime())
        LinkRuntime.sendScreenFrame(dev, MsgType.INPUT_EVENT, ScreenMessages.inputEvent(sid, n, events, android.os.SystemClock.uptimeMillis()))
    }

    /** 글자처럼 빠지면 안 되는 입력: 순서대로 보내고, 못 보냈으면 [onFail] 을 주 스레드에서 부른다(키보드 패널). */
    fun sendChecked(batches: List<List<Json.Obj>>, onFail: () -> Unit) {
        val sid = sessionId
        val dev = deviceId
        if (sid == null || dev == null || !accepted || !controlGranted) { main.post(onFail); return }
        // 모아 둔 위치 이동이 아직 안 나갔으면 글자보다 먼저 보낸다.
        val pm = ptrLatest.flush(SystemClock.uptimeMillis())
        io.execute {
            pm?.let { sendNow(sid, dev, listOf(it)) }
            for (b in batches) {
                val n = ++seq
                inputRtt.sent(n, System.nanoTime())
                if (sessionId != sid || !LinkRuntime.sendScreenFrame(dev, MsgType.INPUT_EVENT, ScreenMessages.inputEvent(sid, n, b, android.os.SystemClock.uptimeMillis()))) {
                    main.post(onFail); break
                }
            }
        }
    }

    /** 조작을 보낸다(조작이 허용된 세션에서만). 이동만 담긴 호출은 합쳐서, 그 밖의 호출은 앞서 모인 이동 뒤에 순서대로 보낸다. */
    fun sendInput(events: List<Json.Obj>) {
        val sid = sessionId ?: return
        val dev = deviceId ?: return
        if (!accepted || !controlGranted || events.isEmpty()) return
        if (inputHeld && !app.linkbridge.AppVisibility.visible && events.any { (it["a"] as? Json.Str)?.v != "up" }) return
        if (events.any { ScreenMessages.isPointing(it) }) cursor.onUserInput(SystemClock.elapsedRealtime())
        if (events.all { isRel(it) }) {
            val now = android.os.SystemClock.uptimeMillis()
            val schedule = synchronized(relLock) {
                for (e in events) rel.add(now, num(e, "dx"), num(e, "dy"))
                if (relQueued) false else { relQueued = true; true }
            }
            if (schedule) io.execute { sendNow(sid, dev, takeRel()) }
            return
        }
        if (events.size == 1 && isPtrMove(events[0])) {
            // 지휘봉(초당 125번)처럼 잦아도 최신 위치만, 8ms 보다 자주는 안 보낸다(기다리는 동안 온 위치가 덮어쓴다).
            // 전송 스레드는 재우지 않고 예약한다: 그동안 수신확인·시계 핑·상대 이동이 막히지 않게.
            val ticket = ptrLatest.offer(events[0]) ?: return
            val task = Runnable { ptrLatest.take(ticket, SystemClock.uptimeMillis())?.let { sendNow(sid, dev, listOf(it)) } }
            val wait = ptrLatest.waitMs(SystemClock.uptimeMillis())
            if (wait > 0) io.schedule(task, wait, java.util.concurrent.TimeUnit.MILLISECONDS) else io.execute(task)
            return
        }
        // 버튼·휠·키: 앞서 모인 이동이 먼저 나가야 '이동 -> 누름' 순서가 지켜진다. 포인터 이벤트(눌러/놓기)는 자기 위치를 담고 있어 모인 위치 이동은 버린다.
        // 모인 위치는 부른 자리에서 꺼낸다: 뒤에 오는 새 위치가 이 누름보다 앞서 나가지 않게.
        val pending = ptrLatest.flush(SystemClock.uptimeMillis())
        val pm = if (events.any { isPtr(it) }) null else pending
        io.execute { sendNow(sid, dev, takeRel() + listOfNotNull(pm) + events) }
    }
}
