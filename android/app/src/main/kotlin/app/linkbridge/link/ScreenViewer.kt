package app.linkbridge.link

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import app.linkbridge.core.Json
import app.linkbridge.core.MsgType
import app.linkbridge.core.ScreenFlow
import app.linkbridge.core.ScreenMessages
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
        /** 끝났다. [reason]은 쉬운 말로 바꿀 수 있는 코드(`busy`·`disabled`·`unsupported`·`user`·`peer_gone`·`timeout`·`send_failed` 등). */
        fun onEnded(reason: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "lb-screen-io").apply { isDaemon = true } }
    private val decoder = Executors.newSingleThreadExecutor { r -> Thread(r, "lb-screen-dec").apply { isDaemon = true } }
    private val pending = AtomicReference<ByteArray?>(null)

    @Volatile private var sessionId: String? = null
    @Volatile private var deviceId: String? = null
    @Volatile private var listener: Listener? = null
    @Volatile private var accepted = false
    /** 노트북이 `screen_ack`를 받아들였다: 장을 화면에 넘길 때마다 확인을 돌려준다(옛 노트북이면 false). */
    @Volatile private var ackOn = false
    @Volatile var imgW = 0; private set
    @Volatile var imgH = 0; private set
    @Volatile var controlGranted = false; private set
    private var seq = 0L
    private var timeout: Runnable? = null

    val active: Boolean get() = sessionId != null

    fun attach(l: Listener?) { listener = l }

    /** [l] 이 지금 듣는 쪽일 때만 떼어 낸다(화면 이동 때 새 화면이 이미 붙어 있으면 건드리지 않는다). */
    fun detach(l: Listener) { if (listener === l) listener = null }

    /** 시작 요청을 보낸다. 이미 세션이 있으면 false. 8초 안에 수락이 없으면 `timeout`으로 끝낸다. */
    fun start(device: String, control: Boolean, l: Listener, video: Boolean = true): Boolean {
        if (sessionId != null) return false
        val sid = ScreenMessages.newSessionId()
        sessionId = sid; deviceId = device; listener = l; accepted = false; ackOn = false; controlGranted = false; seq = 0
        timeout = Runnable { if (!accepted && sessionId == sid) end("timeout", notifyPeer = true) }.also { main.postDelayed(it, 8_000) }
        io.execute {
            val ok = LinkRuntime.sendScreenFrame(device, MsgType.SCREEN_START_REQUEST, ScreenMessages.startRequest(sid, 1920, 1080, 30, control, video, screenAck = true))
            if (!ok && sessionId == sid) end("send_failed", notifyPeer = false)
        }
        return true
    }

    /** 사용자가 종료(우측 상단 버튼·뒤로 가기·앱을 떠남). */
    fun stop() = end("user", notifyPeer = true)

    private fun end(reason: String, notifyPeer: Boolean) {
        val sid = sessionId ?: return
        val dev = deviceId
        sessionId = null; deviceId = null; accepted = false
        timeout?.let { main.removeCallbacks(it) }; timeout = null
        pending.set(null)
        if (notifyPeer && dev != null) io.execute { LinkRuntime.sendScreenFrame(dev, MsgType.SCREEN_STOP, ScreenMessages.stop(sid, reason)) }
        val l = listener
        main.post { l?.onEnded(reason) }
    }

    /** 연결이 끊겼을 때 서비스가 알린다. */
    fun onPeerGone(device: String) { if (device.equals(deviceId, ignoreCase = true)) end("peer_gone", notifyPeer = false) }

    /** 직접 연결이 받은 화면 관련 프레임. */
    fun onFrame(peerId: String, type: MsgType, body: ByteArray) {
        val sid = sessionId ?: return
        if (!peerId.equals(deviceId, ignoreCase = true)) return
        when (type) {
            MsgType.SCREEN_START_ACCEPT -> {
                val a = ScreenMessages.parseAccept(body) ?: return
                if (!a.sessionId.equals(sid, true)) return
                if (!a.accept) { end(a.reason ?: "denied", notifyPeer = false); return }
                accepted = true; ackOn = a.screenAck; imgW = a.width; imgH = a.height; controlGranted = a.controlGranted
                timeout?.let { main.removeCallbacks(it) }
                val l = listener
                main.post { l?.onAccepted(a.width, a.height, a.controlGranted) }
            }
            MsgType.SCREEN_STOP -> {
                val s = ScreenMessages.parseStop(body) ?: return
                if (s.sessionId.equals(sid, true)) end(s.reason ?: "peer_stop", notifyPeer = false)
            }
            MsgType.SCREEN_DATA -> {
                if (!accepted) return
                // 늦게 도착한 옛 화면은 버리고 최신 한 장만 해독한다(지연이 쌓이지 않게).
                if (ScreenMessages.unpackData(body, sid) == null) return
                val had = pending.getAndSet(body)
                if (had == null) decoder.execute { drain(sid) }
            }
            else -> {}
        }
    }

    private fun drain(sid: String) {
        while (true) {
            val body = pending.getAndSet(null) ?: return
            if (sessionId != sid) return
            val f = ScreenMessages.unpackData(body, sid) ?: continue
            // 그림 크기를 먼저 확인한다: 터무니없이 큰 그림은 풀지 않고, 큰 그림은 줄여서 푼다(메모리 보호).
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            runCatching { BitmapFactory.decodeByteArray(f.data, f.dataOffset, f.data.size - f.dataOffset, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || bounds.outWidth > 8192 || bounds.outHeight > 8192) continue
            val opts = BitmapFactory.Options().apply { inSampleSize = if (bounds.outWidth.toLong() * bounds.outHeight > 4096L * 2304L) 2 else 1 }
            val bmp = runCatching { BitmapFactory.decodeByteArray(f.data, f.dataOffset, f.data.size - f.dataOffset, opts) }.getOrNull() ?: continue
            if (sessionId != sid) return
            imgW = bmp.width; imgH = bmp.height
            val l = listener
            main.post { l?.onFrame(bmp) }
            // 해독을 마쳐 화면에 넘겼다: 보낸 쪽이 다음 장을 보내도 된다(누적 확인). 건너뛴 중간 장은 번호가 큰 쪽 확인으로 함께 풀린다.
            val dev = deviceId
            if (ackOn && dev != null) io.execute { LinkRuntime.sendScreenFrame(dev, MsgType.SCREEN_ACK, ScreenFlow.ackBody(sid, f.seq)) }
        }
    }

    /** 조작을 보낸다(조작이 허용된 세션에서만). */
    fun sendInput(events: List<Json.Obj>) {
        val sid = sessionId ?: return
        val dev = deviceId ?: return
        if (!accepted || !controlGranted || events.isEmpty()) return
        val n = ++seq
        io.execute { LinkRuntime.sendScreenFrame(dev, MsgType.INPUT_EVENT, ScreenMessages.inputEvent(sid, n, events)) }
    }
}
