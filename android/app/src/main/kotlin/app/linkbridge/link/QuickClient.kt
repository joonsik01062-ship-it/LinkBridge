package app.linkbridge.link

import android.os.Handler
import android.os.Looper
import app.linkbridge.core.MsgType
import app.linkbridge.core.QuickMessages
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 빠른 전달(규격 2.11)의 폰 쪽 창구. 요청마다 콜백이 **정확히 한 번**(성공·노트북 거절·연결 없음·보내기 실패·10초 무응답), 메인 스레드에서 불린다.
 * 같은 Wi-Fi 직접 연결에서만 동작한다. 보낸 글·그림은 로그에 남기지 않는다.
 */
object QuickClient {
    const val TIMEOUT_MS = 10_000L

    /** 노트북이 폰의 지문 승인을 기다린다고 알린 뒤 기다리는 시간(승인 30초 + 여유). */
    const val APPROVAL_WAIT_MS = 36_000L

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "lb-quick-io").apply { isDaemon = true } }

    private class Pending(val deviceId: String, val done: (QuickMessages.Result) -> Unit) { @Volatile var timer: Runnable? = null }

    private val pending = ConcurrentHashMap<String, Pending>()

    fun direct(deviceId: String): Boolean = LinkRuntime.reachable().any { it.deviceId.equals(deviceId, ignoreCase = true) && !it.viaRelay }

    /** [body]는 [QuickMessages]가 만든 본문(`req`가 [req]와 같아야 한다). null이면 `invalid`로 끝낸다. */
    fun send(deviceId: String, req: String, body: ByteArray?, done: (QuickMessages.Result) -> Unit) {
        fun fail(status: String) = QuickMessages.Result(req, status, null)
        if (body == null) { main.post { done(fail("invalid")) }; return }
        if (!direct(deviceId)) { main.post { done(fail("no_link")) }; return }
        val p = Pending(deviceId, done)
        pending[req] = p
        val t = Runnable { pending.remove(req)?.let { it.done(fail("no_answer")) } }
        p.timer = t
        main.postDelayed(t, TIMEOUT_MS)
        io.execute {
            val ok = runCatching { LinkRuntime.sendScreenFrame(deviceId, MsgType.QUICK_SEND, body) }.getOrDefault(false)
            if (!ok) main.post { pending.remove(req)?.let { q -> q.timer?.let(main::removeCallbacks); q.done(fail("send_failed")) } }
        }
    }

    /** 노트북이 보낸 QUICK_RESULT(연결 스레드). 요청하지 않은 번호나 다른 기기의 응답은 버린다. */
    fun onFrame(deviceId: String, type: MsgType, body: ByteArray) {
        if (type != MsgType.QUICK_RESULT) return
        val r = QuickMessages.parseResult(body) ?: return
        val p = pending[r.req]?.takeIf { it.deviceId.equals(deviceId, ignoreCase = true) } ?: return
        if (r.status == "approval_wait") {
            p.timer?.let(main::removeCallbacks)
            val t = Runnable { pending.remove(r.req)?.let { it.done(QuickMessages.Result(r.req, "no_answer", null)) } }
            p.timer = t
            main.postDelayed(t, APPROVAL_WAIT_MS)
            return
        }
        if (pending.remove(r.req, p)) { p.timer?.let(main::removeCallbacks); main.post { p.done(r) } }
    }
}
