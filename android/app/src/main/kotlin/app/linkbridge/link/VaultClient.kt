package app.linkbridge.link

import android.content.Context
import android.os.Handler
import android.os.Looper
import app.linkbridge.core.MsgType
import app.linkbridge.core.VaultMessages
import app.linkbridge.core.VaultStore
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 과제 안전 금고의 폰 쪽(규격 2.11). 노트북이 알려 주는 새 버전을 받아 앱 전용 저장소([VaultStore], `files/vault`)에 쌓고,
 * 사용자가 고른 버전을 노트북의 `복원본` 폴더에 새 파일로 되살려 달라고 요청한다. **같은 Wi-Fi로 직접 연결된 노트북만**(인터넷 중계 안 됨).
 * 앱 스위치([enabled])가 꺼져 있으면 알림도 내용도 무시하고 아무것도 저장하지 않는다(기본 꺼짐). 파일 내용·이름은 로그에 남기지 않는다.
 * 복원 요청은 **정확히 한 번** 콜백(성공·거절·연결 없음·보내기 실패·15초 무응답)한다.
 */
object VaultClient {
    private const val PREFS = "vault"
    private const val TIMEOUT_MS = 15_000L
    private const val POLL_MS = 30_000L

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "lb-vault-io").apply { isDaemon = true } }

    @Volatile var status: VaultMessages.Status? = null; private set
    @Volatile var statusDevice: String? = null; private set
    @Volatile var received: Int = 0; private set
    @Volatile var lastMessage: String = ""; private set

    private class Pending(val deviceId: String, val done: (VaultMessages.RestoreResult) -> Unit) { @Volatile var timer: Runnable? = null }
    private val pending = ConcurrentHashMap<String, Pending>()

    @Volatile private var store: VaultStore? = null
    fun store(ctx: Context): VaultStore = store ?: synchronized(this) {
        store ?: VaultStore(File(ctx.applicationContext.filesDir, "vault")).also { store = it }
    }

    fun enabled(ctx: Context): Boolean = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("enabled", false)
    fun setEnabled(ctx: Context, on: Boolean) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("enabled", on).apply()
        if (on) requestStatusAll(ctx, resync = true)
    }

    /** 같은 Wi-Fi로 직접 연결됐고 금고(`vault`)를 지원하는 노트북들. */
    fun capableDevices(): List<LinkRuntime.Reach> = LinkRuntime.reachable().filter { r ->
        !r.viaRelay && LinkRuntime.peerFeatures(r.deviceId)?.contains(VaultMessages.FEATURE) == true
    }

    /** 연결이 있으면 30초마다 상태를 물어 노트북이 이 폰을 "받는 쪽"으로 기억하게 한다(노트북이 새 버전을 알릴 수 있게). */
    @Volatile private var ticking = false
    fun ensureTicker(ctx: Context) {
        if (ticking) return
        ticking = true
        val app = ctx.applicationContext
        main.postDelayed(object : Runnable {
            override fun run() {
                if (enabled(app)) requestStatusAll(app, resync = false)
                main.postDelayed(this, POLL_MS)
            }
        }, 5_000L)
    }

    fun requestStatusAll(ctx: Context, resync: Boolean) {
        if (!enabled(ctx)) return
        for (d in capableDevices()) requestStatus(d.deviceId, resync)
    }

    fun requestStatus(deviceId: String, resync: Boolean) {
        io.execute { runCatching { LinkRuntime.sendScreenFrame(deviceId, MsgType.VAULT_STATUS_REQUEST, VaultMessages.statusRequest(VaultMessages.newReq(), resync)) } }
    }

    /** 노트북이 보낸 프레임(연결 스레드). 끄져 있으면 버린다. */
    fun onFrame(ctx: Context, deviceId: String, type: MsgType, body: ByteArray) {
        when (type) {
            MsgType.VAULT_STATUS -> VaultMessages.parseStatus(body)?.let { status = it; statusDevice = deviceId }
            MsgType.VAULT_OFFER -> {
                if (!enabled(ctx)) return
                val o = VaultMessages.parseOffer(body) ?: return
                if (o.size <= 0 || o.size > VaultMessages.MAX_FILE) return
                if (store(ctx).latestSha(o.rel) == o.sha) return // 이미 가장 최근 버전
                io.execute { runCatching { LinkRuntime.sendScreenFrame(deviceId, MsgType.VAULT_WANT, VaultMessages.want(o.rel, o.sha)) } }
            }
            MsgType.VAULT_DATA -> {
                if (!enabled(ctx)) return
                val d = VaultMessages.parseData(body) ?: return
                if (store(ctx).add(d.rel, d.sha, d.mtimeMs, d.bytes, System.currentTimeMillis())) received++
            }
            MsgType.VAULT_RESTORE_RESULT -> VaultMessages.parseRestoreResult(body)?.let { r ->
                val p = pending[r.req]?.takeIf { it.deviceId.equals(deviceId, ignoreCase = true) } ?: return
                if (r.status == "approval_wait") {
                    // 노트북이 폰의 지문 승인을 기다린다: 승인 30초 + 여유만큼 더 기다린다.
                    p.timer?.let(main::removeCallbacks)
                    val t = Runnable { pending.remove(r.req)?.let { it.done(VaultMessages.RestoreResult(r.req, "no_answer", null, null)) } }
                    p.timer = t
                    main.postDelayed(t, 36_000L)
                    return
                }
                if (pending.remove(r.req, p)) { p.timer?.let(main::removeCallbacks); main.post { p.done(r) } }
            }
            else -> {}
        }
    }

    /** [version]의 내용을 노트북 `복원본` 폴더에 새 파일로 되살려 달라고 요청한다. [done]은 메인 스레드에서 정확히 한 번 불린다. */
    fun restore(ctx: Context, deviceId: String, version: VaultStore.Version, done: (VaultMessages.RestoreResult) -> Unit) {
        val req = VaultMessages.newReq()
        fun fail(status: String) = VaultMessages.RestoreResult(req, status, null, null)
        if (!capableDevices().any { it.deviceId.equals(deviceId, ignoreCase = true) }) { main.post { done(fail("no_link")) }; return }
        val data = store(ctx).read(version.sha)
        val name = version.rel.substringAfterLast('/')
        val body = data?.let { VaultMessages.restore(req, name, it) }
        if (body == null) { main.post { done(VaultMessages.RestoreResult(req, "invalid", null, "보관된 내용을 읽지 못했어요.")) }; return }
        val p = Pending(deviceId, done)
        pending[req] = p
        val t = Runnable { pending.remove(req)?.let { it.done(fail("no_answer")) } }
        p.timer = t
        main.postDelayed(t, TIMEOUT_MS)
        io.execute {
            val ok = runCatching { LinkRuntime.sendScreenFrame(deviceId, MsgType.VAULT_RESTORE, body) }.getOrDefault(false)
            if (!ok) main.post { pending.remove(req)?.let { q -> q.timer?.let(main::removeCallbacks); q.done(fail("send_failed")) } }
        }
    }
}
