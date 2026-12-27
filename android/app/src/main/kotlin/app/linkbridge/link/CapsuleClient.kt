package app.linkbridge.link

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.linkbridge.core.CapsuleMessages
import app.linkbridge.core.MsgType
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 작업 바통·타임캡슐·동작 녹화(규격 2.24)의 폰 쪽 창구. 같은 Wi-Fi 직접 연결 노트북에만 보내고, 화면이 읽는 상태를 들고 있다.
 * 노트북이 먼저 보내는 복원 진행 알림(`ev: run`)도 여기서 받는다.
 */
object CapsuleClient {
    const val TIMEOUT_MS = 10_000L
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "lb-capsule-io").apply { isDaemon = true } }
    private val pending = ConcurrentHashMap<String, Runnable>()

    /** 마지막 바통/초안 결과(항목·범위 안내·초안 번호). */
    var snap by mutableStateOf<CapsuleMessages.State?>(null); private set
    var capsules by mutableStateOf<List<CapsuleMessages.Capsule>>(emptyList()); private set
    var run by mutableStateOf<CapsuleMessages.RunEvent?>(null); private set
    var status by mutableStateOf(""); private set
    /** [status] 가 잘 됐다는 말인지(빨간 글씨로 보이지 않게). */
    var statusOk by mutableStateOf(false); private set
    var busy by mutableStateOf(false); private set

    fun clearSnap() { snap = null }

    /** [body]는 [req]를 담은 [CapsuleMessages] 본문. null이면 보내지 않는다. */
    fun send(device: String, req: String, body: ByteArray?) {
        if (body == null) { statusOk = false; status = "입력을 확인해 주세요."; return }
        busy = true; status = ""; statusOk = false
        val t = Runnable { if (pending.remove(req) != null) { busy = false; status = "노트북이 응답하지 않아요. 같은 Wi-Fi 연결과 노트북 앱 버전을 확인해 주세요." } }
        pending[req] = t
        main.postDelayed(t, TIMEOUT_MS)
        io.execute {
            val ok = runCatching { LinkRuntime.sendScreenFrame(device, MsgType.CAPSULE_CMD, body) }.getOrDefault(false)
            if (!ok) main.post { pending.remove(req)?.let { main.removeCallbacks(it); busy = false; status = "보내지 못했어요. 연결을 확인해 주세요." } }
        }
    }

    fun onFrame(@Suppress("UNUSED_PARAMETER") deviceId: String, type: MsgType, body: ByteArray) {
        if (type != MsgType.CAPSULE_STATE) return
        val st = CapsuleMessages.parseState(body) ?: return
        main.post {
            if (st.run != null) { run = st.run; return@post }
            st.req?.let { r -> pending.remove(r)?.let { main.removeCallbacks(it) } }
            busy = false
            if (!st.ok) { statusOk = false; status = CapsuleMessages.errorText(st.error); return@post }
            st.capsules?.let { capsules = it }
            if (st.cmd == "baton" || st.cmd == "snapshot") snap = st
            if (st.cmd == "save") snap = null
            statusOk = true
            status = when (st.cmd) { "save" -> "저장했어요."; "delete" -> "지웠어요."; "edit" -> "고쳤어요."; "stop" -> "정지했어요."; else -> "" }
        }
    }
}
