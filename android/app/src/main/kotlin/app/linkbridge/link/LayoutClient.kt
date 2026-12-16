package app.linkbridge.link

import android.os.Handler
import android.os.Looper
import app.linkbridge.core.Cell
import app.linkbridge.core.LayoutMessages
import app.linkbridge.core.MsgType
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 화면 나누기(규격 2.9) 요청 창구: 노트북에 목록·배치·되돌리기를 보내고 답을 [Listener]로 전한다. 화면 공유 세션과 무관하다.
 * 요청마다 8초 안에 답이 없으면 `timeout`으로 알린다. 늦게 온 답은 버린다. 모든 콜백은 메인 스레드에서 불린다.
 */
object LayoutClient {
    interface Listener {
        fun onList(r: LayoutMessages.ListReply)
        fun onResult(r: LayoutMessages.ResultReply)
        /** 보내지 못했거나(`send_failed`) 8초 안에 답이 없다(`timeout`). [what]은 list·apply·undo. */
        fun onFailed(what: String, reason: String)
    }

    const val TIMEOUT_MS = 8_000L
    /** 창 배치는 응답 없는 창 때문에 오래 걸릴 수 있어 늦게 온 결과(되돌리기 번호)를 놓치지 않게 넉넉히 기다린다. */
    const val APPLY_TIMEOUT_MS = 30_000L

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "lb-layout-io").apply { isDaemon = true } }
    private class Pending(val what: String, val device: String, val timeout: Runnable)
    private val pending = ConcurrentHashMap<String, Pending>()

    @Volatile var listener: Listener? = null

    fun requestList(device: String) = send(device, "list", MsgType.LAYOUT_LIST_REQUEST) { LayoutMessages.listRequest(it) }

    fun apply(device: String, monitor: Int, cells: List<Cell>, windowIds: List<String?>, minimizeRest: Boolean) =
        send(device, "apply", MsgType.LAYOUT_APPLY) { LayoutMessages.apply(it, monitor, cells, windowIds, minimizeRest) }

    /** 창 하나 앞으로/최소화(폰 [창 목록]). 답은 [Listener.onResult] 로 온다. */
    fun windowAction(device: String, windowId: String, action: String) =
        send(device, "apply", MsgType.LAYOUT_APPLY) { LayoutMessages.windowAction(it, windowId, action) }

    fun undo(device: String, undoId: String) = send(device, "undo", MsgType.LAYOUT_UNDO) { LayoutMessages.undo(it, undoId) }

    private fun send(device: String, what: String, type: MsgType, body: (String) -> ByteArray) {
        val rid = LayoutMessages.newRequestId()
        val bytes = body(rid)
        val t = Runnable { if (pending.remove(rid) != null) listener?.onFailed(what, "timeout") }
        pending[rid] = Pending(what, device, t)
        main.postDelayed(t, if (what == "apply") APPLY_TIMEOUT_MS else TIMEOUT_MS)
        io.execute {
            if (!LinkRuntime.sendScreenFrame(device, type, bytes) && pending.remove(rid) != null) {
                main.post { main.removeCallbacks(t); listener?.onFailed(what, "send_failed") }
            }
        }
    }

    /** 직접 연결이 받은 LAYOUT_LIST·LAYOUT_RESULT. 보낸 적 없는 요청의 답이나 다른 기기의 답은 버린다. */
    fun onFrame(peerId: String, type: MsgType, body: ByteArray) {
        when (type) {
            MsgType.LAYOUT_LIST -> {
                val r = LayoutMessages.parseList(body) ?: return
                val p = take(r.requestId, peerId, "list") ?: return
                main.post { main.removeCallbacks(p.timeout); listener?.onList(r) }
            }
            MsgType.LAYOUT_RESULT -> {
                val r = LayoutMessages.parseResult(body) ?: return
                val p = pending[r.requestId]?.takeIf { it.what == "apply" || it.what == "undo" } ?: return
                if (!p.device.equals(peerId, ignoreCase = true) || pending.remove(r.requestId) == null) return
                main.post { main.removeCallbacks(p.timeout); listener?.onResult(r) }
            }
            else -> {}
        }
    }

    private fun take(rid: String, peerId: String, what: String): Pending? {
        val p = pending[rid]?.takeIf { it.what == what && it.device.equals(peerId, ignoreCase = true) } ?: return null
        return if (pending.remove(rid) != null) p else null
    }

    /** 화면을 떠날 때: 기다리는 요청과 수신자를 모두 치운다. */
    fun clear(owner: Listener) {
        if (listener === owner) listener = null
        pending.values.forEach { main.removeCallbacks(it.timeout) }
        pending.clear()
    }
}
