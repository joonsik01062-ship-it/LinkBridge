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

    /** 놓을 곳 고르기 한 곳을 기다리는 시간(클릭 60초 + 카운트다운 여유). */
    const val PLACE_WAIT_MS = 75_000L

    private class Pending(val deviceId: String, val done: (QuickMessages.Result) -> Unit, val onProgress: ((QuickMessages.Result) -> Unit)? = null) { @Volatile var timer: Runnable? = null }

    private val pending = ConcurrentHashMap<String, Pending>()

    fun direct(deviceId: String): Boolean = LinkRuntime.reachable().any { it.deviceId.equals(deviceId, ignoreCase = true) && !it.viaRelay }

    /** [body]는 [QuickMessages]가 만든 본문(`req`가 [req]와 같아야 한다). null이면 `invalid`로 끝낸다. */
    fun send(deviceId: String, req: String, body: ByteArray?, timeoutMs: Long = TIMEOUT_MS, onProgress: ((QuickMessages.Result) -> Unit)? = null, done: (QuickMessages.Result) -> Unit) {
        fun fail(status: String) = QuickMessages.Result(req, status, null)
        if (body == null) { main.post { done(fail("invalid")) }; return }
        if (!direct(deviceId)) { main.post { done(fail("no_link")) }; return }
        val p = Pending(deviceId, done, onProgress)
        pending[req] = p
        val t = Runnable { pending.remove(req)?.let { it.done(fail("no_answer")) } }
        p.timer = t
        main.postDelayed(t, timeoutMs)
        io.execute {
            val ok = runCatching { LinkRuntime.sendScreenFrame(deviceId, MsgType.QUICK_SEND, body) }.getOrDefault(false)
            if (!ok) main.post { pending.remove(req)?.let { q -> q.timer?.let(main::removeCallbacks); q.done(fail("send_failed")) } }
        }
    }

    /**
     * 청크 전송용 블로킹 보내기(메인 스레드 금지). 노트북의 답을 돌려준다. 시간 초과·보내기 실패는 null(다시 시도해도 되는 경우),
     * 연결이 없으면 `no_link` 결과.
     */
    fun sendBlocking(deviceId: String, req: String, body: ByteArray, timeoutMs: Long = TIMEOUT_MS): QuickMessages.Result? {
        val latch = java.util.concurrent.CountDownLatch(1)
        var out: QuickMessages.Result? = null
        send(deviceId, req, body, timeoutMs) { r -> out = r; latch.countDown() }
        latch.await(timeoutMs + 3_000L, java.util.concurrent.TimeUnit.MILLISECONDS)
        val r = out ?: return null
        return if (r.status == "no_answer" || r.status == "send_failed") null else r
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
        if (QuickMessages.isPlaceProgress(r.status)) {
            // 서명 자동 위치: 한 곳이 끝날 때마다 알림이 오고, 그때마다 기다리는 시간을 다시 잡는다.
            p.timer?.let(main::removeCallbacks)
            val t = Runnable { pending.remove(r.req)?.let { it.done(QuickMessages.Result(r.req, "no_answer", null)) } }
            p.timer = t
            main.postDelayed(t, PLACE_WAIT_MS)
            p.onProgress?.let { cb -> main.post { cb(r) } }
            return
        }
        if (pending.remove(r.req, p)) { p.timer?.let(main::removeCallbacks); main.post { p.done(r) } }
    }
}
