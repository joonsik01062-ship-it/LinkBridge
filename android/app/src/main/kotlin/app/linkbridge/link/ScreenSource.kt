package app.linkbridge.link

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.linkbridge.R
import app.linkbridge.ScreenConsentActivity
import app.linkbridge.core.MsgType
import app.linkbridge.core.ScreenFlow
import app.linkbridge.core.ScreenMessages

/**
 * 폰이 "보여 주는 쪽(source)"일 때(노트북이 폰 화면을 보고 조작, 규격 2.7)의 세션 하나.
 * 흐름: 노트북 요청 → (스위치 켜짐·다른 세션 없음 확인) → 안드로이드 화면 공유 허용 창 → 캡처 서비스 시작 → 수락 → 영상 전송 / 입력 수신.
 * 허용 창은 시작할 때마다 안드로이드가 직접 띄운다(앱이 건너뛸 수 없다). 영상·입력 내용은 기록하지 않는다.
 */
object ScreenSource {
    private const val CONSENT_TIMEOUT_MS = 40_000L
    private const val CHANNEL = "screen_request"
    private const val NOTIF_ID = 7301

    private val main = Handler(Looper.getMainLooper())

    private class Pending(val req: ScreenMessages.StartRequest, val peer: String, val timeout: Runnable)
    class Session(val sid: String, val peer: String, val control: Boolean, val w: Int, val h: Int, val fps: Int, val input: RemoteInput?, val ack: Boolean = false) {
        /** `screen_ack` 협상이 된 세션만: 전송 장 수 제한과 정지 화면 생략. 옛 노트북이면 쓰지 않는다. */
        val flow = ScreenFlow.FlowLimiter()
        val still = ScreenFlow.StaticFilter()
    }

    @Volatile private var pending: Pending? = null
    @Volatile var session: Session? = null; private set
    @Volatile private var app: Context? = null

    /** 진단: 보낸 영상 장 수와 마지막 오류(화면 공유 카드에 보인다). 영상 내용은 담지 않는다. */
    @Volatile var sentFrames = 0L
    @Volatile var lastError: String? = null

    val active: Boolean get() = session != null || pending != null

    // ───────── 노트북에서 오는 프레임 ─────────
    fun onFrame(ctx: Context, peer: String, t: MsgType, body: ByteArray) {
        app = ctx.applicationContext
        when (t) {
            MsgType.SCREEN_START_REQUEST -> ScreenMessages.parseStartRequest(body)?.let { start(ctx.applicationContext, peer, it) }
            MsgType.SCREEN_STOP -> ScreenMessages.parseStop(body)?.let { st ->
                if (session?.sid == st.sessionId && session?.peer.equals(peer, true)) end(notify = false, reason = st.reason ?: "user")
                else if (pending?.req?.sessionId == st.sessionId) { clearPending(); cancelNotification() }
            }
            MsgType.SCREEN_ACK -> ScreenFlow.parseAck(body)?.let { a ->
                val s = session ?: return
                if (s.ack && s.peer.equals(peer, true) && a.sessionId == s.sid) s.flow.onAck(a.seq, android.os.SystemClock.elapsedRealtime())
            }
            MsgType.INPUT_EVENT -> {
                val s = session ?: return
                if (!s.peer.equals(peer, true)) return
                val inp = ScreenMessages.parseInput(body) ?: return
                if (inp.sessionId != s.sid || !s.control) return
                // 입력이 너무 빠르게 몰리면 버린다(접근성 서비스 보호). 손가락을 떼는 묶음은 버리지 않는다.
                val releases = inp.events.any { (it["a"] as? app.linkbridge.core.Json.Str)?.v == "up" }
                if (!allowInput() && !releases) return
                s.input?.handle(inp.events)
            }
            else -> {}
        }
    }

    private var inputWindowStart = 0L
    private var inputCount = 0

    /** 1초에 입력 묶음 120개까지만 받는다(정상 조작은 16ms마다 한 묶음). */
    private fun allowInput(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        synchronized(this) {
            if (now - inputWindowStart >= 1_000) { inputWindowStart = now; inputCount = 0 }
            return ++inputCount <= 120
        }
    }

    private fun send(peer: String, t: MsgType, body: ByteArray) {
        Thread({ LinkRuntime.sendScreenFrame(peer, t, body) }, "lb-screen-send").apply { isDaemon = true }.start()
    }

    private fun start(c: Context, peer: String, req: ScreenMessages.StartRequest) {
        if (!ScreenSourcePrefs.enabled(c)) return send(peer, MsgType.SCREEN_START_ACCEPT, ScreenMessages.reject(req.sessionId, "disabled"))
        if (active || ScreenViewer.active || UniInput.active) return send(peer, MsgType.SCREEN_START_ACCEPT, ScreenMessages.reject(req.sessionId, "busy"))
        val to = Runnable { onDeclined(req.sessionId, "timeout") }
        pending = Pending(req, peer, to)
        main.postDelayed(to, CONSENT_TIMEOUT_MS)
        main.post { openConsent(c, req.sessionId) }
    }

    private fun openConsent(c: Context, sid: String) {
        val pm = c.getSystemService(PowerManager::class.java)
        // 화면이 켜져 있고 "다른 앱 위에 표시"를 허용했으면 바로 허용 창을 띄운다. 아니면 알림을 눌러 연다.
        if (pm?.isInteractive == true && HandleOverlay.canDraw(c)) runCatching { c.startActivity(ScreenConsentActivity.intent(c, sid)) }
        val nm = NotificationManagerCompat.from(c)
        if (!nm.areNotificationsEnabled()) return
        c.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, c.getString(R.string.screen_request_channel), NotificationManager.IMPORTANCE_HIGH),
        )
        val pi = PendingIntent.getActivity(c, 1, ScreenConsentActivity.intent(c, sid), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(c, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(c.getString(R.string.screen_request_title))
            .setContentText(c.getString(R.string.screen_request_text))
            .setContentIntent(pi).setAutoCancel(true).setTimeoutAfter(CONSENT_TIMEOUT_MS)
            .setPriority(NotificationCompat.PRIORITY_HIGH).setCategory(NotificationCompat.CATEGORY_CALL)
            .build()
        runCatching { nm.notify(NOTIF_ID, n) }
    }

    private fun cancelNotification() { app?.let { runCatching { NotificationManagerCompat.from(it).cancel(NOTIF_ID) } } }
    private fun clearPending() { pending?.let { main.removeCallbacks(it.timeout) }; pending = null }

    fun isPending(sid: String) = pending?.req?.sessionId == sid

    // ───────── 허용 창 결과 ─────────
    fun onDeclined(sid: String, reason: String = "declined") {
        val p = pending ?: return
        if (p.req.sessionId != sid) return
        clearPending(); cancelNotification()
        send(p.peer, MsgType.SCREEN_START_ACCEPT, ScreenMessages.reject(sid, reason))
    }

    fun onConsent(c: Context, sid: String, resultCode: Int, data: Intent) {
        val p = pending ?: return
        if (p.req.sessionId != sid) return
        main.removeCallbacks(p.timeout)
        cancelNotification()
        val (rw, rh) = realSize(c)
        val (w, h) = ScreenMessages.fitSize(rw, rh, p.req.maxW, p.req.maxH)
        val fps = p.req.maxFps.coerceAtMost(30)
        val i = Intent(c, ScreenCaptureService::class.java)
            .putExtra("sid", sid).putExtra("code", resultCode).putExtra("data", data).putExtra("w", w).putExtra("h", h).putExtra("fps", fps)
        runCatching { androidx.core.content.ContextCompat.startForegroundService(c, i) }.onFailure { onCaptureFailed(sid) }
    }

    /** 캡처가 준비됐다 → 수락을 보내고 영상 전송을 시작해도 된다. */
    fun onCaptureReady(sid: String): Session? {
        val p = pending ?: return null
        if (p.req.sessionId != sid) return null
        clearPending()
        val ctx = app ?: return null
        val (w, h) = ScreenMessages.fitSize(realSize(ctx).first, realSize(ctx).second, p.req.maxW, p.req.maxH)
        val control = p.req.control && UrlReaderService.canControl()
        val s = Session(sid, p.peer, control, w, h, p.req.maxFps.coerceAtMost(30), if (control) RemoteInput { realSize(ctx) } else null, p.req.screenAck)
        sentFrames = 0; lastError = null
        session = s
        send(p.peer, MsgType.SCREEN_START_ACCEPT, ScreenMessages.accept(sid, w, h, s.fps, control, screenAck = s.ack))
        return s
    }

    fun onCaptureFailed(sid: String) {
        val p = pending ?: return
        if (p.req.sessionId != sid) return
        clearPending()
        send(p.peer, MsgType.SCREEN_START_ACCEPT, ScreenMessages.reject(sid, "error"))
    }

    // ───────── 끝내기 ─────────
    /** 사용자가 폰에서 끝냈다(알림의 [중지]·앱의 버튼). 노트북에도 알린다. */
    fun userStop() = end(notify = true, reason = "user")

    /** 캡처가 끊겼다(권한 취소 등)·보내기가 실패했다. */
    fun captureLost(reason: String) = end(notify = reason != "peer_gone", reason = reason)

    private fun end(notify: Boolean, reason: String) {
        val s = session
        clearPending(); cancelNotification()
        session = null
        runCatching { s?.input?.release() }
        app?.let { runCatching { it.stopService(Intent(it, ScreenCaptureService::class.java)) } }
        if (s != null && notify) send(s.peer, MsgType.SCREEN_STOP, ScreenMessages.stop(s.sid, reason))
    }

    fun realSize(c: Context): Pair<Int, Int> {
        val wm = c.getSystemService(WindowManager::class.java)
        return if (android.os.Build.VERSION.SDK_INT >= 30) wm.currentWindowMetrics.bounds.let { it.width() to it.height() }
        else DisplayMetrics().also { @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(it) }.let { it.widthPixels to it.heightPixels }
    }
}
