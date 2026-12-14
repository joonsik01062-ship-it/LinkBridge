package app.linkbridge.link

import android.os.Handler
import android.os.Looper
import app.linkbridge.core.MsgType
import app.linkbridge.core.WebMessages
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 웹 조작(규격 2.10)의 폰 쪽 창구: 요청을 보내고 `req`로 짝지어 결과를 돌려준다.
 * 모든 요청은 **정확히 한 번** 콜백이 불린다(성공·노트북이 거절·연결 없음·보내기 실패·15초 무응답 모두). 콜백은 메인 스레드에서 불린다.
 * 직접 연결(같은 Wi-Fi)에서만 동작한다(인터넷 중계로는 가지 않는다). 입력한 글자·페이지 내용은 로그에 남기지 않는다.
 */
object WebControlClient {
    /** 노트북이 10초 안에 답하므로 폰은 조금 더 기다린다. */
    const val TIMEOUT_MS = 15_000L

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "lb-web-io").apply { isDaemon = true } }

    private class Pending(val deviceId: String, val onTabs: ((WebMessages.TabsReply) -> Unit)?, val onResult: ((WebMessages.Result) -> Unit)?, val cmd: String) {
        @Volatile var timer: Runnable? = null
    }

    private val pending = ConcurrentHashMap<String, Pending>()

    /** 같은 Wi-Fi로 직접 연결된 노트북인가. */
    fun direct(deviceId: String): Boolean = LinkRuntime.reachable().any { it.deviceId.equals(deviceId, ignoreCase = true) && !it.viaRelay }

    /** 노트북 앱이 웹 조작을 지원하는가(연결 때 받은 기능 목록에 `web`). */
    fun supported(deviceId: String): Boolean = LinkRuntime.webSupported(deviceId)

    fun requestTabs(deviceId: String, done: (WebMessages.TabsReply) -> Unit) {
        val req = WebMessages.newReq()
        val failTabs = { status: String -> WebMessages.TabsReply(req, status, null, enabled = true, extension = true, tabs = emptyList()) }
        if (!direct(deviceId)) { main.post { done(failTabs("no_link")) }; return }
        register(req, Pending(deviceId, done, null, "tabs"))
        send(deviceId, req, MsgType.WEB_TABS_REQUEST, WebMessages.tabsRequest(req))
    }

    /** [body]는 [WebMessages]가 만든 명령(`req`가 [req]와 같아야 한다). [body]가 null(입력이 올바르지 않음)이면 `invalid`로 끝낸다. */
    fun command(deviceId: String, req: String, cmd: String, body: ByteArray?, done: (WebMessages.Result) -> Unit) {
        fun fail(status: String) = WebMessages.Result(req, cmd, status, null, true, true, null, null, null)
        if (body == null) { main.post { done(fail("invalid")) }; return }
        if (!direct(deviceId)) { main.post { done(fail("no_link")) }; return }
        register(req, Pending(deviceId, null, done, cmd))
        send(deviceId, req, MsgType.WEB_CMD, body)
    }

    private fun register(req: String, p: Pending) {
        pending[req] = p
        val t = Runnable { pending.remove(req)?.let { fire(req, it, "no_answer") } }
        p.timer = t
        main.postDelayed(t, TIMEOUT_MS)
    }

    private fun send(deviceId: String, req: String, type: MsgType, body: ByteArray) {
        io.execute {
            val ok = runCatching { LinkRuntime.sendScreenFrame(deviceId, type, body) }.getOrDefault(false)
            if (!ok) main.post { pending.remove(req)?.let { p -> p.timer?.let(main::removeCallbacks); fire(req, p, "send_failed") } }
        }
    }

    private fun fire(req: String, p: Pending, status: String) {
        p.onTabs?.invoke(WebMessages.TabsReply(req, status, null, enabled = true, extension = true, tabs = emptyList()))
        p.onResult?.invoke(WebMessages.Result(req, p.cmd, status, null, true, true, null, null, null))
    }

    /** 노트북이 보낸 WEB_TABS·WEB_RESULT(연결 스레드에서 불린다). 요청하지 않은 번호나 다른 기기의 응답은 버린다. */
    fun onFrame(deviceId: String, type: MsgType, body: ByteArray) {
        when (type) {
            MsgType.WEB_TABS -> WebMessages.parseTabs(body)?.let { r ->
                val p = pending[r.req]?.takeIf { it.onTabs != null && it.deviceId.equals(deviceId, ignoreCase = true) } ?: return
                if (pending.remove(r.req, p)) { p.timer?.let(main::removeCallbacks); main.post { p.onTabs?.invoke(r) } }
            }
            MsgType.WEB_RESULT -> WebMessages.parseResult(body)?.let { r ->
                val p = pending[r.req]?.takeIf { it.onResult != null && it.deviceId.equals(deviceId, ignoreCase = true) } ?: return
                if (pending.remove(r.req, p)) { p.timer?.let(main::removeCallbacks); main.post { p.onResult?.invoke(r) } }
            }
            else -> {}
        }
    }
}
