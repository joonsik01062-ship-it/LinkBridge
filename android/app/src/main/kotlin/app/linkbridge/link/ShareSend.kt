package app.linkbridge.link

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** 공유로 받은 파일 여러 개를 [BigFiles]로 하나씩 보낸다. 실패하면 거기서 멈추고 [retry]가 그 파일부터 이어 간다. 상태는 메인 스레드에서만 바뀐다. */
object ShareSend {
    class File(val uri: Uri, val name: String, val size: Long, val stamp: Long)

    /** [index]번째(0부터) 파일 차례. [running]이 false이고 [error]가 null이면 모두 보냈다. */
    class State(val files: List<File>, val index: Int, val running: Boolean, val error: String?, val status: String?) {
        val allSent get() = !running && error == null
    }

    var state by mutableStateOf<State?>(null)
        private set

    private val main = Handler(Looper.getMainLooper())

    /** 다 보냈거나 실패해 멈췄을 때 한 번(메인 스레드). 화면이 멈춰 있어도(숨김) 불린다. */
    private var onStop: ((State) -> Unit)? = null

    fun busy() = state?.running == true || BigFiles.up?.running == true

    fun start(ctx: Context, deviceId: String, files: List<File>, finished: (State) -> Unit) {
        if (files.isEmpty() || busy()) return
        onStop = finished
        send(ctx.applicationContext, deviceId, files, 0)
    }

    fun retry(ctx: Context, deviceId: String, finished: (State) -> Unit) {
        val s = state ?: return
        if (!s.running && s.error != null && BigFiles.up?.running != true) { onStop = finished; send(ctx.applicationContext, deviceId, s.files, s.index) }
    }

    fun cancel() { BigFiles.cancelUpload() }

    fun clear() { if (state?.running != true) state = null }

    private fun stop(s: State) {
        state = s
        val cb = onStop
        onStop = null
        cb?.invoke(s)
    }

    private fun send(app: Context, deviceId: String, files: List<File>, index: Int) {
        state = State(files, index, true, null, null)
        val f = files[index]
        BigFiles.startUpload(app, deviceId, f.uri, f.name, f.size, f.stamp) { ok, status, message ->
            main.post {
                when {
                    !ok -> stop(State(files, index, false, message, status))
                    index + 1 < files.size -> send(app, deviceId, files, index + 1)
                    else -> stop(State(files, index, false, null, "ok"))
                }
            }
        }
    }
}
