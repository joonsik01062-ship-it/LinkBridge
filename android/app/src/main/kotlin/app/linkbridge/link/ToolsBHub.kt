package app.linkbridge.link

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.linkbridge.MainActivity
import app.linkbridge.R
import app.linkbridge.ToolsApprovalActivity
import app.linkbridge.core.MsgType
import app.linkbridge.core.ApprovalHistory
import app.linkbridge.core.SchedMessages
import app.linkbridge.core.ToolsBMessages
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 노트북 지킴이·상태(제작팀 B, 규격 2.20)의 폰 쪽 창구. 노트북으로 요청을 보내고(응답은 `req`로 짝짓고 8초 안에 없으면 안내),
 * 노트북이 보낸 상태·경보·구조대 데이터·승인 요청을 받아 화면 상태와 알림으로 바꾼다. 모두 같은 Wi-Fi 직접 연결에서만 오간다.
 * 화면에 내는 문구에 클립보드·주소 내용은 넣지 않는다(구조대 내용은 파일에만 저장).
 */
object ToolsBHub {
    private const val CHANNEL = "tools_b_alert"
    const val ACTION_GUARD_CANCEL = "app.linkbridge.TOOLS_B_GUARD_CANCEL"
    const val TIMEOUT_MS = 8_000L

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "lb-toolsb-io").apply { isDaemon = true } }
    @Volatile private var app: Application? = null
    private var started = false
    private var notifId = 7000

    // ───────── 화면이 읽는 상태 ─────────
    var guard by mutableStateOf<ToolsBMessages.GuardState?>(null); private set
    var guardAt by mutableLongStateOf(0L); private set
    var watch by mutableStateOf<ToolsBMessages.WatchState?>(null); private set
    var watchProcs by mutableStateOf<List<ToolsBMessages.WatchProc>?>(null); private set
    var perf by mutableStateOf<ToolsBMessages.PerfState?>(null); private set
    var perfPrevLoad by mutableStateOf<Int?>(null); private set
    var killOffer by mutableStateOf<String?>(null)
    var power by mutableStateOf<ToolsBMessages.PowerState?>(null); private set
    /** 조건 예약(노트북이 재고 판정한다): 마지막으로 받은 목록·가능한 조건. */
    var sched by mutableStateOf<SchedMessages.State?>(null); private set
    var rescueOn by mutableStateOf(false); private set
    var rescueVersion by mutableIntStateOf(0); private set
    var status by mutableStateOf<Map<String, String>>(emptyMap()); private set
    var busy by mutableStateOf<Set<String>>(emptySet()); private set
    var pendingApproval by mutableStateOf<PendingApproval?>(null); private set
    val recent = mutableStateListOf<String>()
    /** 지문 승인 기록(최근 50개, 새것 먼저). 폰에 저장된다. */
    val approvalHistory = mutableStateListOf<ApprovalHistory.Entry>()

    class PendingApproval(val req: ToolsBMessages.ApprovalReq, val deviceId: String, val deviceName: String, val receivedAt: Long) {
        fun leftMs(now: Long = SystemClock.elapsedRealtime()) = (req.expiresS * 1000L - (now - receivedAt)).coerceAtLeast(0)
    }

    private class Pend(val what: String, val device: String, val timeout: Runnable)
    private val pend = ConcurrentHashMap<String, Pend>()
    private val lastSub = HashMap<String, Long>()
    private val lastSchedAsk = HashMap<String, Long>()
    private var lastAlarmKey: String? = null
    private var lastLockedKey: String? = null

    // ───────── 시작 ─────────

    /** 서비스가 켜질 때 한 번. 저장된 조건·구조대 설정을 읽고 10초 주기 일을 켠다. */
    fun start(a: Application) {
        app = a
        main.post {
            if (started) return@post
            started = true
            approvalHistory.clear()
            approvalHistory.addAll(ToolsBPrefs.approvalHistory(a))
            rescueOn = ToolsBPrefs.rescueOn(a)
            ToolsBFocus.restore(a)
            main.postDelayed(object : Runnable {
                override fun run() { tick(); main.postDelayed(this, 10_000) }
            }, 5_000)
        }
    }

    private fun tick() {
        if (app == null) return
        val targets = LinkRuntime.reachable().filter { !it.viaRelay }
        val wantPower = rescueOn
        val now = SystemClock.elapsedRealtime()
        for (t in targets) {
            val feats = LinkRuntime.peerFeatures(t.deviceId) ?: continue
            // 조건 예약: 연결되면(그리고 50초마다) 목록을 물어 본다. 연결이 끊긴 동안 맞은 예약은 이때 한 번에 알려 준다.
            if (ToolsBMessages.F_SCHED in feats && now - (lastSchedAsk[t.deviceId] ?: -100_000L) >= 50_000) {
                lastSchedAsk[t.deviceId] = now
                sendRaw(t.deviceId, MsgType.SCHED_CMD, SchedMessages.list(ToolsBMessages.newReq()))
            }
            if (ToolsBMessages.F_POWER !in feats) continue
            if (wantPower) {
                if (now - (lastSub[t.deviceId] ?: -100_000L) >= 50_000) {
                    lastSub[t.deviceId] = now
                    sendRaw(t.deviceId, MsgType.POWER_CMD, ToolsBMessages.powerSub(ToolsBMessages.newReq(), push = false, rescue = rescueOn))
                }
            } else if (lastSub.remove(t.deviceId) != null) {
                sendRaw(t.deviceId, MsgType.POWER_CMD, ToolsBMessages.powerUnsub(ToolsBMessages.newReq()))
            }
        }
        lastSub.keys.retainAll(targets.map { it.deviceId }.toSet())
        lastSchedAsk.keys.retainAll(targets.map { it.deviceId }.toSet())
        ToolsBFocus.heartbeat()
    }

    /** 조건·구조대 설정이 바뀌면 곧바로 노트북에 다시 신청한다. */
    private fun resubscribe() { lastSub.clear(); main.post { tick() } }

    // ───────── 보내기 ─────────

    /** 직접 연결된 노트북 중 [feature]를 지원하는 것의 번호들. */
    fun directTargets(feature: String): List<String> =
        LinkRuntime.reachable().filter { !it.viaRelay && LinkRuntime.peerFeatures(it.deviceId)?.contains(feature) == true }.map { it.deviceId }

    fun sendRaw(device: String, type: MsgType, body: ByteArray, onFail: (() -> Unit)? = null) {
        io.execute {
            val ok = runCatching { LinkRuntime.sendScreenFrame(device, type, body) }.getOrDefault(false)
            if (!ok && onFail != null) main.post(onFail)
        }
    }

    private fun setBusy(what: String, on: Boolean) { busy = if (on) busy + what else busy - what }
    fun setStatus(what: String, text: String) { status = status + (what to text) }

    /** 요청을 보내고 [what]의 상태 문구를 관리한다. 응답은 [onFrame]이 `req`로 짝지어 [complete]한다. */
    fun request(device: String, what: String, type: MsgType, req: String, body: ByteArray) {
        setBusy(what, true)
        setStatus(what, "")
        val t = Runnable {
            if (pend.remove(req) != null) {
                setBusy(what, false)
                setStatus(what, "노트북이 응답하지 않아요. 같은 Wi-Fi 연결과 노트북 앱이 새 버전인지 확인해 주세요.")
            }
        }
        pend[req] = Pend(what, device, t)
        main.postDelayed(t, TIMEOUT_MS)
        sendRaw(device, type, body) {
            if (pend.remove(req) != null) {
                main.removeCallbacks(t)
                setBusy(what, false)
                setStatus(what, "보내지 못했어요. 연결을 확인해 주세요.")
            }
        }
    }

    /**
     * 노트북이 지문 승인을 기다리는 동안(지킴이 끄기·프로그램 닫기)에는 8초 안내를 미룬다:
     * 그러지 않으면 승인 화면이 떠 있는데 "노트북이 응답하지 않아요"가 나온다.
     */
    private fun holdForApproval(device: String, expiresS: Int) {
        for (p in pend.values) {
            if (p.device != device || (p.what != "guard" && p.what != "perf")) continue
            main.removeCallbacks(p.timeout)
            main.postDelayed(p.timeout, expiresS * 1000L + TIMEOUT_MS)
        }
    }

    private fun complete(req: String?): String? {
        val p = req?.let { pend.remove(it) } ?: return null
        main.removeCallbacks(p.timeout)
        setBusy(p.what, false)
        return p.what
    }

    fun addRecent(text: String) {
        main.post {
            recent.add(0, text)
            while (recent.size > 20) recent.removeAt(recent.size - 1)
        }
    }

    fun clearRecent() { recent.clear() }

    // ───────── 화면 동작 ─────────

    fun guardArm(device: String, o: ToolsBPrefs.GuardOpts) {
        val req = ToolsBMessages.newReq()
        app?.let { ToolsBPrefs.setGuardOpts(it, o) }
        request(device, "guard", MsgType.GUARD_CMD, req, ToolsBMessages.guardArm(req, o.mouse, o.power, o.lock, o.sens))
    }

    fun guardCmd(device: String, cmd: String) {
        val req = ToolsBMessages.newReq()
        request(device, "guard", MsgType.GUARD_CMD, req, ToolsBMessages.guardCmd(req, cmd))
    }

    /** 알림의 [잠금 취소] 버튼용(화면 상태는 건드리지 않는다). */
    fun guardCancelQuiet(device: String) {
        sendRaw(device, MsgType.GUARD_CMD, ToolsBMessages.guardCmd(ToolsBMessages.newReq(), "cancel"))
    }

    fun watchRequest(device: String, body: (String) -> ByteArray) {
        val req = ToolsBMessages.newReq()
        request(device, "watch", MsgType.WATCH_CMD, req, body(req))
    }

    fun perfList(device: String) {
        val req = ToolsBMessages.newReq()
        killOffer = null
        request(device, "perf", MsgType.PERF_CMD, req, ToolsBMessages.perfList(req))
    }

    fun perfKill(device: String, name: String, force: Boolean) {
        val req = ToolsBMessages.newReq()
        killOffer = null
        request(device, "perf", MsgType.PERF_CMD, req, ToolsBMessages.perfKill(req, name, force))
    }

    fun powerGet(device: String) {
        val req = ToolsBMessages.newReq()
        request(device, "power", MsgType.POWER_CMD, req, ToolsBMessages.powerGet(req))
    }

    fun schedList(device: String) {
        val req = ToolsBMessages.newReq()
        request(device, "sched", MsgType.SCHED_CMD, req, SchedMessages.list(req))
    }

    /** 예약을 더한다. 초안이 올바르지 않으면 보내지 않고 이유를 화면에 낸다. */
    fun schedAdd(device: String, d: SchedMessages.Draft) {
        val req = ToolsBMessages.newReq()
        val body = SchedMessages.add(req, d)
        if (body == null) { setStatus("sched", SchedMessages.errorText("invalid")); return }
        request(device, "sched", MsgType.SCHED_CMD, req, body)
    }

    fun schedRemove(device: String, id: String) {
        val req = ToolsBMessages.newReq()
        request(device, "sched", MsgType.SCHED_CMD, req, SchedMessages.remove(req, id))
    }

    fun saveRescueOn(on: Boolean) {
        val a = app ?: return
        rescueOn = on
        ToolsBPrefs.setRescueOn(a, on)
        resubscribe()
    }

    fun rescueChanged() { rescueVersion++ }

    /** 승인·거절을 노트북에 보낸다. 승인은 지문 확인이 끝난 뒤에만 부른다. */
    fun decide(approve: Boolean, why: String) {
        val p = pendingApproval ?: return
        if (approve && p.leftMs() <= 0) { expireApproval(); return } // 30초가 지난 요청은 승인해도 보내지 않는다
        pendingApproval = null
        recordApproval(p.req.title, if (approve) "approved" else if (why.contains("취소")) "denied_prompt" else "denied")
        sendRaw(p.deviceId, MsgType.APPROVAL_DECISION, ToolsBMessages.approvalDecision(p.req.id, approve))
        cancelNotification(NOTIF_APPROVAL)
    }

    /** 화면에서 30초가 지난 요청을 치운다(노트북도 스스로 만료시킨다). */
    fun expireApproval() {
        val p = pendingApproval ?: return
        if (p.leftMs() > 0) return
        pendingApproval = null
        recordApproval(p.req.title, "expired")
        cancelNotification(NOTIF_APPROVAL)
    }

    /** 승인 기록 한 줄을 남긴다(시각·동작 이름·결과만). 폰에 저장되고 최근 50개만 유지한다. */
    private fun recordApproval(title: String, result: String) {
        val next = ApprovalHistory.add(approvalHistory.toList(), ApprovalHistory.Entry(System.currentTimeMillis(), title, result))
        approvalHistory.clear()
        approvalHistory.addAll(next)
        app?.let { ToolsBPrefs.setApprovalHistory(it, next) }
    }

    // ───────── 받기 ─────────

    /** 연결 스레드에서 불린다. 처리했으면 true. */
    fun onFrame(a: Application, peerId: String, type: MsgType, body: ByteArray): Boolean {
        app = a
        main.post { runCatching { handle(a, peerId, type, body) } }
        return true
    }

    private fun peerName(id: String) = LinkRuntime.registered().firstOrNull { it.deviceId.equals(id, ignoreCase = true) }?.name ?: "노트북"

    private fun handle(a: Application, peerId: String, type: MsgType, body: ByteArray) {
        when (type) {
            MsgType.GUARD_STATE -> {
                val g = ToolsBMessages.parseGuard(body) ?: return
                complete(g.req)
                if (!g.ok) { setStatus("guard", ToolsBMessages.errorText(g.error)); return }
                setStatus("guard", "")
                guard = g
                guardAt = SystemClock.elapsedRealtime()
                val al = g.alarm
                if (al == null) { lastAlarmKey = null; lastLockedKey = null; return }
                val key = "${g.alarms}:${al.kind}"
                if (key != lastAlarmKey) {
                    lastAlarmKey = key
                    val txt = ToolsBMessages.alarmText(al.kind)
                    addRecent("노트북 지킴이 경보: $txt")
                    alert(a, "노트북 지킴이", txt + if (al.lockInMs != null && !al.locked) " 곧 잠겨요. 아니면 [잠금 취소]를 누르세요." else "", peerId, withCancel = al.lockInMs != null && !al.locked)
                }
                if (al.locked && key != lastLockedKey) {
                    lastLockedKey = key
                    addRecent("노트북 지킴이: 노트북을 잠갔어요.")
                    alert(a, "노트북 지킴이", "노트북을 잠갔어요.", peerId, withCancel = false)
                }
            }
            MsgType.WATCH_STATE -> {
                val w = ToolsBMessages.parseWatch(body) ?: return
                complete(w.req)
                if (!w.ok) { setStatus("watch", ToolsBMessages.errorText(w.error)); return }
                val ev = w.event
                if (ev != null) {
                    val text = if (ev.kind == "downloads") "다운로드가 끝났어요: ${ev.name}" + (if (ev.size >= 0) " (${sizeText(ev.size)})" else "")
                    else "프로그램이 끝났어요: ${ev.name} (${durText(ev.secs)} 걸림)"
                    addRecent(text)
                    alert(a, "끝났어요", text, peerId)
                    // 프로그램 감시는 한 번 알리면 노트북이 목록에서 지운다.
                    watch = watch?.copy(watches = watch!!.watches.filterNot { it.id == ev.id })
                    return
                }
                watch = w
                w.procs?.let { watchProcs = it }
            }
            MsgType.PERF_STATE -> {
                val p = ToolsBMessages.parsePerf(body) ?: return
                complete(p.req)
                if (!p.ok) { setStatus("perf", ToolsBMessages.errorText(p.error)); return }
                if (p.cmd == "kill") {
                    val n = p.name ?: ""
                    setStatus(
                        "perf",
                        if (p.mode == "close" && p.requested == 0 && p.noWindow > 0) "'$n'에는 닫을 창이 없어요. 강제로 끌 수 있어요."
                        else if (p.mode == "close") "'$n'에 닫기를 요청했어요(${p.requested}개). 저장 창이 뜨면 노트북에서 저장해 주세요. 잠시 뒤 다시 진단해 비교해 보세요."
                        else "'$n'을(를) 강제로 끝냈어요(${p.requested}개)" + (if (p.failed > 0) ", 못 끈 것 ${p.failed}개" else "") + ". 다시 진단해 비교해 보세요.",
                    )
                    killOffer = if (p.mode == "close" && p.requested == 0 && p.noWindow > 0) n else null
                } else {
                    perfPrevLoad = perf?.load
                    perf = p
                }
            }
            MsgType.POWER_STATE -> {
                val p = ToolsBMessages.parsePower(body) ?: return
                complete(p.req)
                if (!p.ok) { power = null; setStatus("power", ToolsBMessages.errorText(p.error)); return }
                setStatus("power", "")
                power = p
            }
            MsgType.SCHED_STATE -> {
                val st = SchedMessages.parseState(body) ?: return
                val mine = complete(st.req) != null
                if (!st.ok) { if (mine) setStatus("sched", SchedMessages.errorText(st.error)); return }
                val ev = st.event
                if (ev != null) {
                    addRecent("조건 예약: ${ev.label}")
                    alert(a, "조건 예약", "조건이 맞았어요: ${ev.label}", peerId)
                    sched = sched?.copy(rules = if (ev.removed) sched!!.rules.filterNot { it.id == ev.id } else sched!!.rules)
                    return
                }
                sched = st
                // 연결이 끊긴 동안 맞은 예약은 한 번만 알린다.
                SchedMessages.missedSummary(st.missed)?.let { txt ->
                    addRecent("조건 예약: $txt")
                    alert(a, "조건 예약", txt, peerId)
                }
            }
            MsgType.RESCUE_DATA -> {
                val r = ToolsBPrefs.saveRescue(a, body) ?: return
                rescueChanged()
                val text = "노트북 배터리가 ${r.percent ?: "?"}%라 클립보드와 열린 주소를 폰에 저장했어요."
                addRecent("배터리 구조대: $text")
                alert(a, "배터리 구조대", text, peerId)
            }
            MsgType.FOCUS_CTL -> {
                val c = ToolsBMessages.parseFocusCtl(body) ?: return
                if (c.cmd == "end") ToolsBFocus.endFromLaptop()
                else if (c.cmd == "ack") setStatus("focus", if (c.ok) "노트북이 알림 미러링을 멈췄어요." else ToolsBMessages.errorText(c.error))
            }
            MsgType.APPROVAL_REQUEST -> {
                val r = ToolsBMessages.parseApprovalRequest(body) ?: return
                val p = PendingApproval(r, peerId, peerName(peerId), SystemClock.elapsedRealtime())
                pendingApproval = p
                holdForApproval(peerId, r.expiresS)
                addRecent("승인 요청: ${r.title}")
                alertApproval(a, p)
                runCatching { a.startActivity(Intent(a, ToolsApprovalActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            MsgType.APPROVAL_CANCEL -> {
                val (id, reason) = ToolsBMessages.parseApprovalCancel(body) ?: return
                val p = pendingApproval
                if (p != null && p.req.id == id) {
                    pendingApproval = null
                    recordApproval(p.req.title, if (reason == "expired") "expired" else "cancelled")
                    cancelNotification(NOTIF_APPROVAL)
                }
            }
            else -> {}
        }
    }

    // ───────── 알림 ─────────

    private const val NOTIF_APPROVAL = 6999

    private fun channel(c: Context) {
        c.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "노트북 지킴이·상태", NotificationManager.IMPORTANCE_HIGH),
        )
    }

    private fun openApp(c: Context) =
        PendingIntent.getActivity(c, 1, Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun alert(c: Context, title: String, text: String, device: String, withCancel: Boolean = false) {
        val nm = NotificationManagerCompat.from(c)
        if (!nm.areNotificationsEnabled()) return
        channel(c)
        val b = NotificationCompat.Builder(c, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_link)
            .setContentTitle(title).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openApp(c)).setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
        if (withCancel) {
            val i = Intent(c, ToolsBActionReceiver::class.java).setAction(ACTION_GUARD_CANCEL).putExtra("device", device)
            b.addAction(0, "잠금 취소", PendingIntent.getBroadcast(c, 2, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
        runCatching { nm.notify(synchronized(this) { notifId++ }, b.build()) }
    }

    private fun alertApproval(c: Context, p: PendingApproval) {
        val nm = NotificationManagerCompat.from(c)
        if (!nm.areNotificationsEnabled()) return
        channel(c)
        val pi = PendingIntent.getActivity(c, 3, Intent(c, ToolsApprovalActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(c, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_link)
            .setContentTitle("승인 요청: " + p.req.title).setContentText("${p.deviceName}이(가) 보냈어요. 30초 안에 확인하세요.")
            .setContentIntent(pi).setAutoCancel(true).setTimeoutAfter(p.req.expiresS * 1000L)
            .setPriority(NotificationCompat.PRIORITY_HIGH).build()
        runCatching { nm.notify(NOTIF_APPROVAL, n) }
    }

    private fun cancelNotification(id: Int) {
        app?.let { runCatching { NotificationManagerCompat.from(it).cancel(id) } }
    }

    /** 설정 화면용: 알림을 띄울 수 있는가. */
    fun notificationsOk(c: Context) = NotificationManagerCompat.from(c).areNotificationsEnabled()

    /** 조건 예약 시험: 같은 모양의 알림을 한 번 띄운다. 띄웠으면 true. */
    fun testNotification(c: Context): Boolean {
        if (!notificationsOk(c)) return false
        alert(c, "조건 예약 시험", "이런 알림이 와요. 노트북 배터리 조건이 맞으면 폰에 뜹니다.", "")
        return true
    }

    // ───────── 쉬운 말 ─────────

    fun sizeText(b: Long): String = when {
        b >= 1L shl 30 -> "%.1fGB".format(b / (1L shl 30).toDouble())
        b >= 1L shl 20 -> "%.1fMB".format(b / (1L shl 20).toDouble())
        b >= 1L shl 10 -> "${b shr 10}KB"
        else -> "${b}B"
    }

    fun durText(secs: Long): String = when {
        secs >= 3600 -> "${secs / 3600}시간 ${secs % 3600 / 60}분"
        secs >= 60 -> "${secs / 60}분 ${secs % 60}초"
        else -> "${secs}초"
    }
}

/** 알림의 [잠금 취소] 버튼을 받는다(앱이 꺼져 있어도 노트북에 취소를 보낸다). */
class ToolsBActionReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action != ToolsBHub.ACTION_GUARD_CANCEL) return
        val d = i.getStringExtra("device") ?: return
        ToolsBHub.guardCancelQuiet(d)
    }
}
