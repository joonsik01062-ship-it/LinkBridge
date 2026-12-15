package app.linkbridge.link

import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.PowerManager
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.linkbridge.R
import app.linkbridge.core.Json
import app.linkbridge.core.MsgType
import app.linkbridge.core.ScreenMessages
import app.linkbridge.core.HoldDrag
import app.linkbridge.core.UniKeyboard
import app.linkbridge.core.UniScroll
import app.linkbridge.core.UniMessages
import app.linkbridge.core.VirtualCursor
import java.util.concurrent.Executors

/**
 * 통합 입력(노트북 키보드·마우스로 이 폰을 조작, 규격 2.11). 폰은 **조종당하는 쪽**이다.
 *
 * 안전 원칙(모두 코드로 지킨다):
 * - 기본 꺼짐. 폰 앱에서 스위치를 켜고, 시작할 때마다 이 폰이 허용해야 한다(허용 카드·알림; "이 노트북은 항상 허용"은 이 폰에서만 정한다).
 * - 세션 동안 화면 가장자리 테두리와 "지금 폰을 조작 중" 알림(중단 단추)이 항상 보인다.
 * - 노트북 신호가 1.5초 끊기면 커서를 숨기고 눌린 버튼을 떼고 세션을 끝낸다. 화면이 꺼지거나 잠기면 노트북으로 돌려보낸다.
 * - 비밀번호 칸·잠금 화면은 건드리지 않는다(우회 없음). 입력 내용(키·글자)은 로그·저장소에 남기지 않는다.
 * 모든 상태는 주 스레드에서만 바꾼다(프레임은 연결 스레드에서 오므로 [main]으로 넘긴다).
 */
object UniInput {
    private const val CONSENT_MS = 12_000L
    private const val BEAT_MS = 250L
    private const val DEAD_MS = 1_500L
    private const val CH_CONSENT = "uni_consent"
    private const val CH_ACTIVE = "uni_active"
    private const val N_CONSENT = 7410
    private const val N_ACTIVE = 7411
    const val ACT_ALLOW = "app.linkbridge.UNI_ALLOW"
    const val ACT_ALWAYS = "app.linkbridge.UNI_ALWAYS"
    const val ACT_DENY = "app.linkbridge.UNI_DENY"
    const val ACT_STOP = "app.linkbridge.UNI_STOP"

    enum class Phase { IDLE, CONSENT, ACTIVE }

    /** 카드에 보여 줄 상태(입력 내용 없음). */
    data class Ui(val phase: Phase = Phase.IDLE, val deviceId: String = "", val deviceName: String = "", val focused: Boolean = false, val lang: String = "en", val sensitive: Boolean = false, val message: String = "", val clip: Boolean = false)

    var ui by mutableStateOf(Ui())
        private set

    val active: Boolean get() = ui.phase != Phase.IDLE

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    private class Pending(val start: UniMessages.Start, val from: String, val timeout: Runnable)

    private class Session(
        val uniId: String, val device: String, val peerSide: String, val clip: Boolean, val w: Int, val h: Int,
        val cursor: VirtualCursor, val remote: RemoteInput, val kb: UniKeyboard,
    ) {
        var focused = false
        var lastRx = SystemClock.elapsedRealtime()
        var seq = 0L
        var leftHeld = false
        val hold = HoldDrag()
        var screen = "on"
        @Volatile var sensitive = false
        var lastLang = "en"
    }

    // 연결 스레드·화면(메인) 스레드가 함께 읽으므로 @Volatile. 변경은 모두 메인 핸들러에서만 한다.
    @Volatile private var pending: Pending? = null
    @Volatile private var s: Session? = null
    private var tick: Runnable? = null
    @Volatile private var activeId: String? = null

    // ───────── 연결 스레드에서 오는 프레임 ─────────

    /** UNI_* 프레임. 처리했으면 true. */
    fun onFrame(ctx: Context, from: String, t: MsgType, body: ByteArray): Boolean {
        val app = ctx.applicationContext
        main.post { runCatching { handle(app, from, t, body) } }
        return true
    }

    /** INPUT_EVENT 가 이 통합 입력 세션의 것이면 가져가고 true(아니면 화면 공유가 처리한다). */
    fun onInputFrame(ctx: Context, from: String, body: ByteArray): Boolean {
        val id = activeId ?: return false
        val inp = UniMessages.parseInput(body) ?: return false
        if (inp.sessionId != id) return false
        main.post { runCatching { input(from, inp.events) } }
        return true
    }

    private fun handle(app: Context, from: String, t: MsgType, body: ByteArray) {
        when (t) {
            MsgType.UNI_START -> UniMessages.parseStart(body)?.let { start(app, from, it) }
            MsgType.UNI_FOCUS -> UniMessages.parseFocus(body)?.let { f -> mine(from, f.uniId)?.let { focus(app, it, f) } }
            MsgType.UNI_BEAT -> UniMessages.parseUniId(body)?.let { id -> mine(from, id)?.lastRx = SystemClock.elapsedRealtime() }
            MsgType.UNI_STOP -> UniMessages.parseStop(body)?.let { st -> if (mine(from, st.uniId) != null) end(app, "peer", notifyPeer = false, message = if (st.reason == "emergency") "노트북에서 긴급 해제했어요." else "") }
            MsgType.UNI_CLIP -> UniMessages.parseClip(body)?.let { c -> mine(from, c.uniId)?.let { if (it.clip) setClipboard(app, c.text) } }
            else -> {}
        }
    }

    private fun mine(from: String, uniId: String): Session? = s?.takeIf { it.uniId == uniId && it.device.equals(from, true) }?.also { it.lastRx = SystemClock.elapsedRealtime() }

    // ───────── 시작·허용 ─────────

    private fun start(app: Context, from: String, st: UniMessages.Start) {
        if (!UniInputPrefs.enabled(app)) return reject(from, st.uniId, "disabled")
        if (!UrlReaderService.canControl()) return reject(from, st.uniId, "no_accessibility")
        if (s != null || pending != null || ScreenSource.active || ScreenViewer.active) return reject(from, st.uniId, "busy")
        when (screenState(app)) { "off" -> return reject(from, st.uniId, "screen_off"); "locked" -> return reject(from, st.uniId, "locked") }
        if (UniInputPrefs.isAlways(app, from)) return accept(app, from, st)
        // 허용 카드(알림 + 도구 탭 카드). 시간이 지나면 거절로 본다.
        val to = Runnable { if (pending?.start?.uniId == st.uniId) { pending = null; reject(from, st.uniId, "denied"); ui = Ui(); cancel(app, N_CONSENT) } }
        pending = Pending(st, from, to)
        main.postDelayed(to, CONSENT_MS)
        ui = Ui(Phase.CONSENT, from, deviceName(from))
        postConsent(app, deviceName(from), st.uniId)
    }

    /** 허용 카드·알림에서: [mode]는 [ACT_ALLOW]·[ACT_ALWAYS]·[ACT_DENY]. */
    fun consent(app: Context, mode: String) {
        val p = pending ?: return
        main.removeCallbacks(p.timeout)
        pending = null
        cancel(app, N_CONSENT)
        if (mode == ACT_DENY) { reject(p.from, p.start.uniId, "denied"); ui = Ui(); return }
        if (mode == ACT_ALWAYS) UniInputPrefs.setAlwaysAllowed(app, p.from)
        // 허용을 누른 사이에 상태가 바뀌었을 수 있다.
        if (!UrlReaderService.canControl()) { reject(p.from, p.start.uniId, "no_accessibility"); ui = Ui(); return }
        when (screenState(app)) { "off" -> { reject(p.from, p.start.uniId, "screen_off"); ui = Ui(); return }; "locked" -> { reject(p.from, p.start.uniId, "locked"); ui = Ui(); return } }
        accept(app, p.from, p.start)
    }

    private fun accept(app: Context, from: String, st: UniMessages.Start) {
        val (w, h) = ScreenSource.realSize(app)
        val sess = Session(
            st.uniId, from, st.peerSide, st.clip, w, h,
            VirtualCursor(w, h, UniMessages.facingEdge(st.peerSide)), RemoteInput { ScreenSource.realSize(app) }, UniKeyboard(),
        )
        s = sess
        activeId = st.uniId
        val rot = (app.getSystemService(android.view.WindowManager::class.java).defaultDisplay.rotation) * 90
        send(from, MsgType.UNI_ACCEPT, UniMessages.accept(st.uniId, true, null, w, h, app.resources.displayMetrics.density, rot, true, st.clip, st.hangul, sess.kb.lang))
        ui = Ui(Phase.ACTIVE, from, deviceName(from), focused = false, lang = sess.kb.lang, clip = st.clip)
        UrlReaderService.borderShow()
        postActive(app, deviceName(from))
        val r = object : Runnable {
            override fun run() { if (s === sess) { runCatching { onTick(app, sess) }; main.postDelayed(this, BEAT_MS) } }
        }
        tick = r
        main.postDelayed(r, BEAT_MS)
    }

    private fun reject(from: String, uniId: String, reason: String) {
        send(from, MsgType.UNI_ACCEPT, UniMessages.accept(uniId, false, reason, 0, 0, 0f, 0, false, false, false, "en"))
    }

    // ───────── 진행 중 ─────────

    private fun onTick(app: Context, sess: Session) {
        val now = SystemClock.elapsedRealtime()
        if (now - sess.lastRx > DEAD_MS) return end(app, "peer_gone", notifyPeer = false, message = "노트북과 연결이 끊겨 조작을 끝냈어요.")
        if (!UrlReaderService.canControl()) return end(app, "error", notifyPeer = true, message = "접근성 서비스가 꺼져 조작을 끝냈어요.")
        send(sess.device, MsgType.UNI_BEAT, UniMessages.beat(sess.uniId, now, sess.seq))
        val scr = screenState(app)
        val sens = sess.focused && UrlReaderService.focusedIsPassword()
        val lang = sess.kb.lang
        if (scr != sess.screen || sens != sess.sensitive || lang != sess.lastLang) {
            sess.screen = scr; sess.sensitive = sens; sess.lastLang = lang
            send(sess.device, MsgType.UNI_STATE, UniMessages.state(sess.uniId, lang, sens, 0, scr))
            ui = ui.copy(sensitive = sens, lang = lang)
        }
        if (scr != "on" && sess.focused) leaveToLaptop(sess, 5000, "error")
        // 누른 채 너무 오래(제스처 길이 제한) 가면 놓은 것으로 처리한다.
        if (sess.hold.expired(now)) { sess.hold.release(); sess.leftHeld = false; sess.remote.release() }
    }

    private fun focus(app: Context, sess: Session, f: UniMessages.Focus) {
        if (f.to == "peer") {
            if (screenState(app) != "on") return leaveToLaptop(sess, f.pos, "error")
            sess.cursor.enter(f.edge.takeIf { it in UniMessages.SIDES } ?: UniMessages.facingEdge(sess.peerSide), f.pos)
            sess.kb.reset()
            sess.leftHeld = false
            sess.hold.release()
            sess.focused = true
            UrlReaderService.cursorShow(sess.cursor.x, sess.cursor.y)
            ui = ui.copy(focused = true, message = "")
        } else if (sess.focused) {
            unfocus(sess)
        }
    }

    private fun unfocus(sess: Session) {
        sess.focused = false
        sess.leftHeld = false
        sess.hold.release()
        sess.remote.release()
        sess.kb.reset()
        UrlReaderService.cursorHide()
        ui = ui.copy(focused = false)
    }

    private fun leaveToLaptop(sess: Session, pos: Int, reason: String) {
        unfocus(sess)
        sess.seq += 1
        send(sess.device, MsgType.UNI_FOCUS, UniMessages.focusLocal(sess.uniId, sess.seq, UniMessages.facingEdge(sess.peerSide), pos, reason))
    }

    private fun input(from: String, events: List<Json.Obj>) {
        val sess = s ?: return
        if (!sess.device.equals(from, true) || !sess.focused) return
        sess.lastRx = SystemClock.elapsedRealtime()
        for (e in events) {
            if (!sess.focused) break // 이 묶음 도중 돌아갔다
            when ((e["k"] as? Json.Str)?.v) {
                "rel" -> move(sess, num(e, "dx").coerceIn(-1000, 1000), num(e, "dy").coerceIn(-1000, 1000))
                "btn" -> button(sess, (e["b"] as? Json.Str)?.v, (e["a"] as? Json.Str)?.v, num(e, "hold_ms"))
                "scroll" -> {
                    // 가로 휠(dx)과 Shift+세로 휠은 가로 스와이프가 된다.
                    val (dx, dy) = UniScroll.applyShift(num(e, "dx"), num(e, "dy"), sess.kb.shiftDown())
                    if (dx != 0 || dy != 0) sess.remote.handle(listOf(ScreenMessages.scroll(sess.cursor.normX(), sess.cursor.normY(), dy.coerceIn(-5, 5), dx.coerceIn(-5, 5))))
                }
                "key" -> if (!sess.sensitive) key(sess, (e["code"] as? Json.Str)?.v ?: "", (e["a"] as? Json.Str)?.v == "down", (e["repeat"] as? Json.Bool)?.v == true)
            }
        }
    }

    private fun num(e: Json.Obj, k: String): Int = (e[k] as? Json.Num)?.text?.toDoubleOrNull()?.toInt() ?: 0

    private fun move(sess: Session, dx: Int, dy: Int) {
        val exit = sess.cursor.move(dx, dy)
        UrlReaderService.cursorMove(sess.cursor.x, sess.cursor.y)
        if (sess.leftHeld) {
            val kind = sess.hold.move(SystemClock.elapsedRealtime())
            val nx = sess.cursor.normX(); val ny = sess.cursor.normY()
            sess.remote.handle(listOf(if (kind == HoldDrag.Move.HOLD_THEN_DRAG) ScreenMessages.pointerHold(nx, ny) else ScreenMessages.pointer("move", nx, ny)))
        }
        if (exit != null) leaveToLaptop(sess, exit, "edge")
    }

    private fun button(sess: Session, b: String?, a: String?, holdMs: Int = 0) {
        val x = sess.cursor.normX(); val y = sess.cursor.normY()
        when (b) {
            "l" -> if (a == "down" && !sess.leftHeld) {
                sess.kb.resetComposition() // 다른 칸을 눌렀을 수 있다
                sess.leftHeld = true
                sess.hold.down(SystemClock.elapsedRealtime(), holdMs)
                sess.remote.handle(listOf(ScreenMessages.pointer("down", x, y)))
            } else if (a == "up" && sess.leftHeld) {
                sess.leftHeld = false
                sess.hold.up()
                sess.remote.handle(listOf(ScreenMessages.pointer("up", x, y)))
            }
            // 오른쪽 버튼 = 폰의 '뒤로'(RemoteInput 규칙). 가운데 버튼은 폰에 대응이 없어 무시한다.
            "r" -> if (a == "up") sess.remote.handle(listOf(ScreenMessages.click(x, y, 'r')))
        }
    }

    private fun key(sess: Session, code: String, down: Boolean, repeat: Boolean) {
        for (act in sess.kb.onKey(code, down, repeat)) {
            when (act) {
                is UniKeyboard.Action.Edit -> UrlReaderService.editReplace(act.replace, act.insert, act.backspace)
                UniKeyboard.Action.Enter -> UrlReaderService.editAction("enter")
                UniKeyboard.Action.Back -> UrlReaderService.global(AccessibilityService.GLOBAL_ACTION_BACK)
                UniKeyboard.Action.Home -> UrlReaderService.global(AccessibilityService.GLOBAL_ACTION_HOME)
                UniKeyboard.Action.Recents -> UrlReaderService.global(AccessibilityService.GLOBAL_ACTION_RECENTS)
                UniKeyboard.Action.Copy -> UrlReaderService.editAction("copy")
                UniKeyboard.Action.Cut -> UrlReaderService.editAction("cut")
                UniKeyboard.Action.Paste -> UrlReaderService.editAction("paste")
                UniKeyboard.Action.SelectAll -> UrlReaderService.editAction("all")
                is UniKeyboard.Action.Lang -> { ui = ui.copy(lang = act.lang) }
                UniKeyboard.Action.Delete -> UrlReaderService.editDelete()
                is UniKeyboard.Action.Nav -> nav(act.key)
                is UniKeyboard.Action.Page -> sess.remote.handle(listOf(ScreenMessages.scroll(sess.cursor.normX(), sess.cursor.normY(), if (act.down) -3 else 3)))
            }
        }
    }

    /** 방향키·Home·End·Tab: 입력칸이면 커서 이동, 아니면 포커스 이동(접근성으로 할 수 있는 동작만). */
    private fun nav(key: String) {
        when (key) {
            "ArrowLeft", "ArrowRight", "Home", "End" -> {
                if (UrlReaderService.caretMove(key)) return
                if (key == "ArrowLeft") UrlReaderService.focusMove("left") else if (key == "ArrowRight") UrlReaderService.focusMove("right")
            }
            "ArrowUp" -> UrlReaderService.focusMove("up")
            "ArrowDown" -> UrlReaderService.focusMove("down")
            "Tab" -> UrlReaderService.focusMove("forward")
            "BackTab" -> UrlReaderService.focusMove("backward")
        }
    }

    /**
     * 폰 -> 노트북 클립보드: 안드로이드 10 이상은 앱이 앞에 있을 때만 클립보드를 읽을 수 있어서,
     * 이 폰 앱 카드의 [노트북으로 복사 보내기]를 **사용자가 누른 순간에만** 읽어 보낸다(백그라운드 감시 없음).
     * 보호 표시(비밀번호 관리자 등)가 있는 복사본·비밀번호 칸 포커스 중에는 보내지 않는다. 글자 내용은 기록하지 않는다.
     * 돌려주는 글은 사용자에게 보여 줄 결과(내용 없음).
     */
    fun sendClipboardToLaptop(app: Context, onResult: (String) -> Unit) {
        val early = prepareClipboardSend(app)
        if (early.first == null) return onResult(early.second)
        val (device, body) = early.first!!
        // 네트워크 쓰기는 입출력 스레드에서 하고, 실제 결과(성공/실패)를 화면에 돌려준다.
        io.execute {
            val ok = runCatching { LinkRuntime.sendScreenFrame(device, MsgType.UNI_CLIP, body) }.getOrDefault(false)
            main.post { onResult(if (ok) "복사한 글자를 노트북으로 보냈어요. 노트북에서 붙여넣기(Ctrl+V) 하세요." else "노트북으로 보내지 못했어요. 연결을 확인하고 다시 눌러 주세요.") }
        }
    }

    private fun prepareClipboardSend(app: Context): Pair<Pair<String, ByteArray>?, String> {
        val sess = s ?: return null to "통합 입력 중이 아니에요."
        if (!sess.clip) return null to "노트북이 글자 복사 전달을 지원하지 않아요."
        if (sess.sensitive) return null to "비밀번호 칸이라 보내지 않아요."
        val cm = app.getSystemService(ClipboardManager::class.java) ?: return null to "클립보드를 쓸 수 없어요."
        val clip = runCatching { cm.primaryClip }.getOrNull() ?: return null to "복사한 글자가 없어요. 먼저 이 폰에서 글자를 복사해 주세요."
        if (clip.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true) return null to "보호 표시가 있는 복사본(또는 노트북에서 받은 글자)은 보내지 않아요."
        if (clip.itemCount == 0) return null to "복사한 글자가 없어요."
        val text = clip.getItemAt(0).coerceToText(app)?.toString().orEmpty()
        val body = UniMessages.clipOut(sess.uniId, text) ?: return null to (if (text.isEmpty()) "복사한 글자가 없어요." else "글자가 너무 길어요(32 KiB까지).")
        return (sess.device to body) to ""
    }

    private fun setClipboard(app: Context, text: String) {
        val cm = app.getSystemService(ClipboardManager::class.java) ?: return
        val clip = ClipData.newPlainText("LinkBridge", text)
        if (android.os.Build.VERSION.SDK_INT >= 33) clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        runCatching { cm.setPrimaryClip(clip) }
    }

    // ───────── 끝내기 ─────────

    /** 사용자가 이 폰에서 끝낸다(카드·알림의 중단 단추). */
    fun userStop(app: Context) { main.post { end(app.applicationContext, "user", notifyPeer = true, message = "") } }

    /** 이 폰이 꺼지거나 앱이 정리될 때도 호출해 눌린 것을 모두 푼다. */
    private fun end(app: Context, reason: String, notifyPeer: Boolean, message: String) {
        val p = pending
        if (p != null && s == null) { main.removeCallbacks(p.timeout); pending = null; cancel(app, N_CONSENT); reject(p.from, p.start.uniId, "denied") }
        val sess = s ?: run { if (p != null) ui = Ui(); return }
        s = null
        activeId = null
        tick?.let { main.removeCallbacks(it) }
        tick = null
        sess.leftHeld = false
        sess.hold.release()
        sess.remote.release() // 끌던 손가락을 뗀다(연결 끊김·앱 종료·중단 모두 여기를 지난다)
        sess.kb.reset()
        UrlReaderService.cursorHide()
        UrlReaderService.borderHide()
        cancel(app, N_ACTIVE)
        if (notifyPeer) send(sess.device, MsgType.UNI_STOP, UniMessages.stop(sess.uniId, reason))
        ui = Ui(message = message)
    }

    // ───────── 보조 ─────────

    private fun send(device: String, t: MsgType, body: ByteArray) {
        io.execute { runCatching { LinkRuntime.sendScreenFrame(device, t, body) } }
    }

    private fun deviceName(id: String): String = LinkRuntime.registered().firstOrNull { it.deviceId.equals(id, true) }?.name ?: "노트북"

    /** `on`·`off`·`locked`. */
    private fun screenState(app: Context): String {
        val pm = app.getSystemService(PowerManager::class.java)
        if (pm != null && !pm.isInteractive) return "off"
        val km = app.getSystemService(KeyguardManager::class.java)
        if (km != null && km.isKeyguardLocked) return "locked"
        return "on"
    }

    private fun channels(app: Context) {
        val nm = app.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_CONSENT, "노트북 조작 허용 요청", NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CH_ACTIVE, "노트북이 폰을 조작하는 중", NotificationManager.IMPORTANCE_LOW))
    }

    private fun action(app: Context, act: String, code: Int): PendingIntent =
        PendingIntent.getBroadcast(app, code, Intent(act).setPackage(app.packageName).setClass(app, UniActionReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun postConsent(app: Context, name: String, uniId: String) {
        if (!NotificationManagerCompat.from(app).areNotificationsEnabled()) return // 알림이 꺼져 있으면 앱 도구 탭의 카드로 허용한다
        channels(app)
        val n = NotificationCompat.Builder(app, CH_CONSENT)
            .setSmallIcon(R.drawable.ic_stat_link)
            .setContentTitle("노트북이 폰을 조작하려고 해요")
            .setContentText("$name 의 키보드·마우스로 이 폰을 조작할까요?")
            .setPriority(NotificationCompat.PRIORITY_HIGH).setCategory(NotificationCompat.CATEGORY_CALL)
            .setTimeoutAfter(CONSENT_MS).setAutoCancel(true)
            .addAction(0, "허용", action(app, ACT_ALLOW, 1))
            .addAction(0, "이 노트북은 항상 허용", action(app, ACT_ALWAYS, 2))
            .addAction(0, "거절", action(app, ACT_DENY, 3))
            .build()
        runCatching { NotificationManagerCompat.from(app).notify(N_CONSENT, n) }
        uniId.hashCode()
    }

    private fun postActive(app: Context, name: String) {
        if (!NotificationManagerCompat.from(app).areNotificationsEnabled()) return
        channels(app)
        val n = NotificationCompat.Builder(app, CH_ACTIVE)
            .setSmallIcon(R.drawable.ic_stat_link)
            .setContentTitle("지금 폰을 조작 중")
            .setContentText("$name 의 키보드·마우스로 조작할 수 있어요.")
            .setOngoing(true).setOnlyAlertOnce(true)
            .addAction(0, "중단", action(app, ACT_STOP, 4))
            .build()
        runCatching { NotificationManagerCompat.from(app).notify(N_ACTIVE, n) }
    }

    private fun cancel(app: Context, id: Int) { runCatching { NotificationManagerCompat.from(app).cancel(id) } }
}
