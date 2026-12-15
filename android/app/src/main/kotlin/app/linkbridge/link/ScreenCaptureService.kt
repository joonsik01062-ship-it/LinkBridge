package app.linkbridge.link

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import app.linkbridge.R
import app.linkbridge.core.MsgType
import app.linkbridge.core.ScreenFlow
import app.linkbridge.core.ScreenMessages
import java.io.ByteArrayOutputStream

/**
 * 폰 화면을 캡처해 JPEG로 노트북에 보내는 포그라운드 서비스(mediaProjection). 알림에 [중지] 버튼이 있다.
 * 화면이 멈춰 있으면 안드로이드가 새 장을 주지 않으므로 1.5초마다 마지막 장을 다시 보내 연결이 살아 있음을 알린다.
 */
class ScreenCaptureService : Service() {
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var sid: String? = null
    private var peer = ""
    private var w = 0; private var h = 0
    private var minGapMs = 50L
    private var lastSentAt = 0L
    private var startedAt = 0L
    private var seq = 0L
    // 보내는 길이 막히면 낮추고 한가하면 올린다(밀려서 화면이 늦어지는 것 방지).
    private var quality = 72
    private var calm = 0
    private var lastJpeg: ByteArray? = null
    /** 마지막으로 복사해 둔 장의 해시(정지 화면 판정, `screen_ack` 협상 때만 쓴다). */
    private var curHash = 0L
    private var bmp: Bitmap? = null
    private val out = ByteArrayOutputStream(256 * 1024)
    @Volatile private var closed = false

    // 너무 일찍 온 장은 비트맵에 복사만 해 두고 간격이 지난 뒤 보낸다(버리면 마지막 변화가 안 가서 화면이 멈춘 듯 보인다).
    private var pendingCopy = false
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private val retry = Runnable {
        if (closed) return@Runnable
        if (pendingCopy) runCatching { encodeAndSend() }.onFailure { ScreenSource.lastError = (it.javaClass.simpleName + ": " + (it.message ?: "")).take(80) }
        else reader?.let { rd -> onImage(rd) }
    }

    private val keepAlive = object : Runnable {
        override fun run() {
            if (closed) return
            // 알림이 놓쳤을 수 있는 최신 장을 직접 가져와 본다(없으면 null).
            reader?.let { rd -> runCatching { onImage(rd) } }
            if (lastJpeg == null && SystemClock.elapsedRealtime() - startedAt > 3_000 && ScreenSource.lastError == null) ScreenSource.lastError = "화면 첫 장이 안 와요"
            if (SystemClock.elapsedRealtime() - lastSentAt >= 1_400) lastJpeg?.let { sendJpeg(it) }
            handler?.postDelayed(this, 300)
        }
    }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { ScreenSource.userStop(); stopSelf(); return START_NOT_STICKY }
        val id = intent?.getStringExtra("sid")
        val data = intent?.getParcelableExtra<Intent>("data")
        if (id == null || data == null) { stopSelf(); return START_NOT_STICKY }
        sid = id
        w = intent.getIntExtra("w", 0); h = intent.getIntExtra("h", 0)
        minGapMs = 1000L / intent.getIntExtra("fps", 20).coerceIn(1, 30)
        // 알림을 먼저 띄워야 화면 캡처 권한을 쓸 수 있다.
        ServiceCompat.startForeground(this, NOTIF, notification(), if (android.os.Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0)
        val ok = runCatching { begin(intent.getIntExtra("code", 0), data) }.isSuccess
        if (!ok) { ScreenSource.onCaptureFailed(id); stopSelf() }
        return START_NOT_STICKY
    }

    private fun begin(code: Int, data: Intent) {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val mp = mpm.getMediaProjection(code, data)
        projection = mp
        val t = HandlerThread("lb-capture").also { it.start() }
        thread = t
        val hd = Handler(t.looper)
        handler = hd
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { if (!closed) { ScreenSource.captureLost("permission_lost"); stopSelf() } }
        }, hd)
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader = r
        // 화면 첫 장은 가상 화면이 만들어지자마자 온다. 받는 쪽을 먼저 달아 두지 않으면 첫 장을 놓치고, 멈춰 있는 화면은 새 장이 안 와서 영상이 영영 없다.
        r.setOnImageAvailableListener({ rd -> onImage(rd) }, hd)
        display = mp.createVirtualDisplay("LinkBridge", w, h, resources.displayMetrics.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, hd)
        startedAt = SystemClock.elapsedRealtime()
        val s = ScreenSource.onCaptureReady(sid!!)
        if (s == null) { stopSelf(); return }
        peer = s.peer
        // 화면을 보내는 동안만 와이파이 절전을 막는다(절전 때문에 한동안 늦다가 몰려 오는 것 방지).
        wifiLock = runCatching {
            val wm = applicationContext.getSystemService(android.content.Context.WIFI_SERVICE) as android.net.wifi.WifiManager
            val mode = if (android.os.Build.VERSION.SDK_INT >= 29) android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY else android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wm.createWifiLock(mode, "linkbridge:screen").apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
        hd.postDelayed(keepAlive, 300)
    }

    private fun onImage(rd: ImageReader) {
        val img = rd.acquireLatestImage() ?: return
        try {
            handleImage(img)
        } catch (e: Throwable) {
            ScreenSource.lastError = (e.javaClass.simpleName + ": " + (e.message ?: "")).take(80)
        } finally { img.close() }
    }

    private fun handleImage(img: android.media.Image) {
        run {
            val now = SystemClock.elapsedRealtime()
            if (closed) return
            val early = now - lastSentAt < minGapMs
            val plane = img.planes[0]
            val bw = plane.rowStride / plane.pixelStride
            var b = bmp
            if (b == null || b.width != bw || b.height != h) { b?.recycle(); b = Bitmap.createBitmap(bw, h, Bitmap.Config.ARGB_8888); bmp = b }
            var buf = plane.buffer
            buf.rewind()
            val need = bw * h * 4
            if (buf.remaining() < need) { // 마지막 줄 여백이 없는 기기: 모자란 만큼 채워 넣어야 복사가 안 터진다
                val full = java.nio.ByteBuffer.allocate(need)
                full.put(buf); full.rewind(); buf = full
            }
            if (ScreenSource.session?.ack == true) curHash = ScreenFlow.hash(buf)
            b.copyPixelsFromBuffer(buf)
            if (early) { // 복사해 두고 간격이 지난 뒤 보낸다
                pendingCopy = true
                handler?.removeCallbacks(retry); handler?.postDelayed(retry, minGapMs - (now - lastSentAt) + 2)
                return
            }
            pendingCopy = false
            handler?.removeCallbacks(retry)
            encodeAndSend()
        }
    }

    private fun encodeAndSend() {
        run {
            pendingCopy = false
            val b = bmp ?: return
            val ses = ScreenSource.session
            if (ses != null && ses.ack) {
                val now = SystemClock.elapsedRealtime()
                // 받는 쪽이 아직 확인하지 않은 장이 한도면 보내지 않는다. 마지막 변화를 잃지 않게 곧 다시 시도한다.
                if (!ses.flow.canSend(now)) { pendingCopy = true; handler?.removeCallbacks(retry); handler?.postDelayed(retry, 30); return }
                // 화면이 직전과 같으면(해시) 보내지 않는다. 1초마다 한 장은 아래 keepAlive/shouldSend가 보낸다.
                if (!ses.still.shouldSend(curHash, now)) return
            }
            val bw = b.width
            val src = if (bw == w) b else Bitmap.createBitmap(b, 0, 0, w, h)
            var q = quality
            var jpeg: ByteArray
            while (true) {
                out.reset(); src.compress(Bitmap.CompressFormat.JPEG, q, out)
                jpeg = out.toByteArray()
                if (jpeg.size + ScreenMessages.HEADER_LEN <= 1_048_000 || q <= 30) break
                q -= 20
            }
            if (src !== b) src.recycle()
            lastJpeg = jpeg
            sendJpeg(jpeg)
        }
    }

    private fun sendJpeg(jpeg: ByteArray) {
        val id = sid ?: return
        val ses = ScreenSource.session
        val ackMode = ses != null && ses.ack
        if (ackMode && !ses!!.flow.canSend(SystemClock.elapsedRealtime())) return // 유지 신호도 한도를 지킨다
        val body = ScreenMessages.packData(id, seq++, SystemClock.elapsedRealtime() - startedAt, ScreenMessages.FLAG_KEY, jpeg) ?: return
        val t0 = SystemClock.elapsedRealtime()
        lastSentAt = t0
        val sentOk = LinkRuntime.sendScreenFrame(peer, MsgType.SCREEN_DATA, body)
        val took = SystemClock.elapsedRealtime() - t0
        if (sentOk && ackMode) ses!!.flow.onSent(seq - 1, SystemClock.elapsedRealtime())
        // 한 장이 크면(와이파이에 쌓여 0.5초씩 늦어진다) 화질을 바로 낮추고, 작고 한가하면 천천히 올린다.
        if (jpeg.size > 140_000) { quality = (quality - 6).coerceAtLeast(35); calm = 0 }
        else if (took > minGapMs * 1.5) { quality = (quality - 8).coerceAtLeast(35); calm = 0 }
        else if (jpeg.size < 80_000 && took < minGapMs / 2 && ++calm >= 10) { quality = (quality + 3).coerceAtMost(85); calm = 0 }
        if (sentOk) ScreenSource.sentFrames++
        else if (!closed) { ScreenSource.captureLost("peer_gone"); stopSelf() }
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.screen_share_channel), NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 2, Intent(this, ScreenCaptureService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(getString(R.string.screen_share_title))
            .setContentText(getString(R.string.screen_share_text))
            .setOngoing(true).setOnlyAlertOnce(true)
            .addAction(0, getString(R.string.screen_share_stop), stop)
            .build()
    }

    override fun onDestroy() {
        closed = true
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }; wifiLock = null
        handler?.removeCallbacksAndMessages(null)
        runCatching { display?.release() }
        runCatching { reader?.close() }
        runCatching { projection?.stop() }
        runCatching { thread?.quitSafely() }
        bmp?.recycle(); bmp = null
        // 서비스가 어떤 이유로든 사라지면 세션도 끝낸다(이미 끝났다면 아무 일도 없다).
        if (ScreenSource.session != null) ScreenSource.captureLost("error")
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "app.linkbridge.SCREEN_STOP"
        private const val CHANNEL = "screen_share"
        private const val NOTIF = 7302
    }
}
