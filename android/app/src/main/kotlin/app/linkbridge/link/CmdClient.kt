package app.linkbridge.link

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.linkbridge.core.CmdMessages
import app.linkbridge.core.MsgType
import java.util.concurrent.Executors

/**
 * 글과 명령 실행(규격 2.21)의 폰 쪽 창구. 요청마다 새 번호를 만들어 노트북에 보내고(같은 Wi-Fi 직접 연결만), 노트북이 보내는 상태
 * (승인 기다림 -> 실행 중 -> 결과)를 화면 상태로 바꾼다. 한 번에 한 명령만 보낸다. 명령 글과 한 줄 결과만 폰에 20개 기록한다(출력은 저장하지 않는다).
 */
object CmdClient {
    enum class Phase { SENDING, WAITING, RUNNING, DONE, ERROR }

    class Run(
        val req: String, val device: String, val label: String, val phase: Phase, val message: String = "",
        val out: String = "", val exit: Int? = null, val truncated: Boolean = false, val timedOut: Boolean = false, val danger: Boolean = false,
        /** 끝난 결과를 풀어 쓴 설명(왜 실패했는지), 창을 띄운 경우 표시. */
        val hint: String? = null, val launched: Boolean = false,
    )

    private const val PREFS = "cmd_client"
    private const val FIRST_REPLY_MS = 10_000L
    private const val APPROVAL_MS = 75_000L
    private const val RUN_MS = 150_000L

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "lb-cmd-io").apply { isDaemon = true } }
    @Volatile private var app: Application? = null

    var run by mutableStateOf<Run?>(null); private set
    /** 노트북이 마지막으로 알려 준 방식·등록 동작(`list` 답). */
    var info by mutableStateOf<CmdMessages.State?>(null); private set
    var listError by mutableStateOf<String?>(null); private set
    val history = mutableStateListOf<CmdMessages.Entry>()
    /** 참이면 '기록 안 남기기'가 켜진 것: 명령 기록을 저장하지 않는다(출력은 어느 쪽이든 저장하지 않는다). */
    var historyOff by mutableStateOf(false); private set

    private var listReq: String? = null
    private var timer: Runnable? = null
    private var runText: String = ""

    fun start(a: Application) {
        app = a
        main.post {
            val sp = a.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            historyOff = sp.getBoolean("history_off", false)
            history.clear()
            if (!historyOff) history.addAll(CmdMessages.historyFromJson(sp.getString("history", null)).take(CmdMessages.HISTORY_MAX))
        }
    }

    private fun saveHistory() {
        val a = app ?: return
        a.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("history", CmdMessages.historyToJson(history.toList())).apply()
    }

    fun clearHistory() { history.clear(); saveHistory() }

    /** '기록 안 남기기'. 켜면 지금까지의 기록도 지운다. */
    fun changeHistoryOff(off: Boolean) {
        historyOff = off
        app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putBoolean("history_off", off)?.apply()
        if (off) clearHistory()
    }

    val busy get() = run?.phase.let { it == Phase.SENDING || it == Phase.WAITING || it == Phase.RUNNING }

    private fun arm(ms: Long, req: String) {
        timer?.let(main::removeCallbacks)
        val t = Runnable {
            val r = run
            if (r != null && r.req == req && busyPhase(r.phase)) finish(r, Phase.ERROR, "노트북이 답하지 않아요. 연결을 확인해 주세요. 명령이 이미 실행됐을 수 있어요.")
        }
        timer = t
        main.postDelayed(t, ms)
    }

    private fun busyPhase(p: Phase) = p == Phase.SENDING || p == Phase.WAITING || p == Phase.RUNNING

    private fun send(device: String, type: MsgType, body: ByteArray?, onFail: (String) -> Unit) {
        if (body == null) { main.post { onFail("보낼 수 없는 내용이에요.") }; return }
        if (!LinkRuntime.reachable().any { it.deviceId.equals(device, true) && !it.viaRelay }) { main.post { onFail("같은 Wi-Fi로 직접 연결된 노트북이 없어요.") }; return }
        io.execute {
            val ok = runCatching { LinkRuntime.sendScreenFrame(device, type, body) }.getOrDefault(false)
            if (!ok) main.post { onFail("노트북에 보내지 못했어요.") }
        }
    }

    /** 자유 명령 보내기. 이미 처리 중이거나 글이 올바르지 않으면 이유를 [run]에 낸다. */
    fun runCommand(device: String, text: String) {
        if (busy) return
        val problem = CmdMessages.textProblem(text)
        val req = CmdMessages.newReq()
        val t = text.trim()
        if (problem != null) { run = Run(req, device, t, Phase.ERROR, problem); return }
        runText = t
        run = Run(req, device, t, Phase.SENDING)
        arm(FIRST_REPLY_MS, req)
        send(device, MsgType.CMD_REQ, CmdMessages.run(req, t)) { fail(req, it) }
    }

    /** 안전형 동작(`open_url`·`lock`·`volume_*`·`registered`). [label]은 화면·기록에 쓸 이름. */
    fun safeAction(device: String, action: String, arg: String, label: String): Boolean {
        if (busy) return false
        val req = CmdMessages.newReq()
        runText = label
        run = Run(req, device, label, Phase.SENDING)
        arm(FIRST_REPLY_MS, req)
        send(device, MsgType.CMD_REQ, CmdMessages.safe(req, action, arg)) { fail(req, it) }
        return true
    }

    /** 처리 중인 명령을 멈춰 달라고 노트북에 부탁한다(승인 기다리는 중이면 취소). */
    fun cancel() {
        val r = run ?: return
        if (!busyPhase(r.phase)) return
        val body = CmdMessages.cancel(CmdMessages.newReq(), r.req)
        send(r.device, MsgType.CMD_REQ, body) { }
    }

    fun refreshList(device: String) {
        val req = CmdMessages.newReq()
        listReq = req
        send(device, MsgType.CMD_REQ, CmdMessages.list(req)) { listError = it }
    }

    fun dismiss() { if (run?.let { busyPhase(it.phase) } != true) run = null }

    private fun fail(req: String, msg: String) {
        val r = run ?: return
        if (r.req == req) finish(r, Phase.ERROR, msg)
    }

    private fun finish(r: Run, phase: Phase, msg: String, out: String = "", exit: Int? = null, truncated: Boolean = false, timedOut: Boolean = false, hint: String? = null, launched: Boolean = false) {
        timer?.let(main::removeCallbacks)
        run = Run(r.req, r.device, r.label, phase, msg, out, exit, truncated, timedOut, hint = hint, launched = launched)
        val result = when {
            phase == Phase.DONE && launched -> "띄움"
            phase == Phase.DONE && timedOut -> "시간 초과"
            phase == Phase.DONE -> "exit ${exit ?: "?"}"
            else -> msg.take(40)
        }
        val a = app
        if (a != null && !historyOff) { history.clear(); history.addAll(CmdMessages.addHistory(history.toList(), CmdMessages.Entry(System.currentTimeMillis(), runText.ifEmpty { r.label }, result))); saveHistory() }
    }

    /** 노트북이 보낸 CMD_STATE(연결 스레드). 요청한 적 없는 번호나 다른 기기의 답은 버린다. */
    fun onFrame(deviceId: String, type: MsgType, body: ByteArray) {
        if (type != MsgType.CMD_STATE) return
        val s = CmdMessages.parseState(body) ?: return
        main.post { handle(deviceId, s) }
    }

    private fun handle(deviceId: String, s: CmdMessages.State) {
        if (s.req != null && s.req == listReq) {
            if (s.status == "list") { info = s; listError = null } else if (s.status == "error") listError = CmdMessages.errorText(s.error, s.message)
            return
        }
        val r = run ?: return
        if (!r.device.equals(deviceId, true)) return
        // req가 없는 오류(번호 자체가 잘못된 요청)는 지금 보낸 것에 대한 답으로 본다. 그 밖에는 번호가 같아야 한다.
        if (s.req != r.req && !(s.req == null && s.status == "error")) return
        if (!busyPhase(r.phase)) return
        when (s.status) {
            "approval_wait" -> { run = Run(r.req, r.device, r.label, Phase.WAITING, s.message ?: "노트북(또는 폰 지문)에서 승인을 기다려요.", danger = s.danger); arm(APPROVAL_MS, r.req) }
            "running" -> { run = Run(r.req, r.device, r.label, Phase.RUNNING, "노트북에서 실행 중이에요."); arm(RUN_MS, r.req) }
            "done" -> finish(r, Phase.DONE, "", s.out, s.exit, s.truncated, s.timedOut, s.hint, s.launched)
            "error" -> { finish(r, Phase.ERROR, CmdMessages.errorText(s.error, s.message)); refreshList(r.device) }
            "cancel_ok" -> {}
        }
    }
}
