package app.linkbridge.link

import android.content.Context
import android.os.Handler
import android.os.Looper
import app.linkbridge.core.MsgType
import app.linkbridge.core.VaultAssembler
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

    @Volatile private var knownIds: Set<String> = emptySet()
    private val assembler = VaultAssembler()
    private val retries = ConcurrentHashMap<String, Int>()
    private fun key(rel: String, sha: String, mtime: Long) = "$rel|$sha|$mtime"

    private fun want(deviceId: String, rel: String, sha: String, mtimeMs: Long) {
        io.execute { runCatching { LinkRuntime.sendScreenFrame(deviceId, MsgType.VAULT_WANT, VaultMessages.want(rel, sha, mtimeMs)) } }
    }

    /** 큰 파일 전송이 어긋났을 때: 이어받지 않고 처음부터 다시 요청한다(같은 버전은 최대 3번). */
    private fun retry(deviceId: String, rel: String, sha: String, mtimeMs: Long) {
        val n = retries.merge(key(rel, sha, mtimeMs), 1) { a, b -> a + b } ?: 1
        if (n <= 3) want(deviceId, rel, sha, mtimeMs) else { retries.remove(key(rel, sha, mtimeMs)); lastMessage = "큰 파일을 받지 못했어요. 나중에 다시 확인해 주세요." }
    }

    /** 이미 가진 버전이면 노트북 쪽 고정 상태를 폰과 맞춘다(노트북이 알려 준 고정이 폰에 없을 때만). */
    private fun syncPin(deviceId: String, o: VaultMessages.Offer, st: VaultStore) {
        val v = st.versionsOf(o.rel).firstOrNull { it.sha == o.sha && it.mtimeMs == o.mtimeMs } ?: return
        if (v.pinned && !o.pinned) sendPin(deviceId, v)
    }

    /** 폰에서 고정을 바꾼 버전을 노트북 보관소에도 알린다(보내지 못해도 폰의 고정은 그대로다). */
    fun sendPin(deviceId: String, v: VaultStore.Version) {
        io.execute { runCatching { LinkRuntime.sendScreenFrame(deviceId, MsgType.VAULT_PIN, VaultMessages.pin(v.rel, v.sha, v.mtimeMs, v.pinned)) } }
    }

    /** 연결이 있으면 30초마다 상태를 물어 노트북이 이 폰을 "받는 쪽"으로 기억하게 한다(노트북이 새 버전을 알릴 수 있게). */
    @Volatile private var ticking = false
    fun ensureTicker(ctx: Context) {
        if (ticking) return
        ticking = true
        val app = ctx.applicationContext
        main.postDelayed(object : Runnable {
            override fun run() {
                if (enabled(app)) {
                    // 노트북이 새로 보이면(연결이 끊겼다 돌아옴) 모든 버전을 다시 알려 달라고 해서 놓친 중간 버전을 따라잡는다.
                    val ids = capableDevices().map { it.deviceId.lowercase() }.toSet()
                    val fresh = ids.any { it !in knownIds }
                    knownIds = ids
                    requestStatusAll(app, resync = fresh)
                    assembler.expired(System.currentTimeMillis())?.let { o -> statusDevice?.let { retry(it, o.rel, o.sha, o.mtimeMs) } }
                }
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
                if (o.size <= 0 || o.size > VaultMessages.MAX_BIG) return
                val st = store(ctx)
                // 이미 가진 버전(같은 파일·내용·수정 시각)은 다시 받지 않는다. 수정 시각을 모르는 알림은 가장 최근 버전과만 비교한다.
                if (if (o.mtimeMs > 0) st.hasExact(o.rel, o.sha, o.mtimeMs) else st.latestSha(o.rel) == o.sha) { syncPin(deviceId, o, st); return }
                want(deviceId, o.rel, o.sha, o.mtimeMs)
            }
            MsgType.VAULT_DATA -> {
                if (!enabled(ctx)) return
                val part = VaultMessages.parsePart(body)
                val now = System.currentTimeMillis()
                if (part == null) return // 깨진 조각: 이어지는 조각이 순서 검사에서 걸리거나 시간이 지나면 다시 요청한다
                when (val r = assembler.accept(part, now)) {
                    is VaultAssembler.Result.Done -> {
                        retries.remove(key(r.data.rel, r.data.sha, r.data.mtimeMs))
                        if (store(ctx).add(r.data.rel, r.data.sha, r.data.mtimeMs, r.data.bytes, now)) received++
                    }
                    is VaultAssembler.Result.Failed -> retry(deviceId, r.rel, r.sha, r.mtimeMs)
                    VaultAssembler.Result.Progress -> {}
                }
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
        // 작은 파일은 내용을 실어 보내고, 큰 파일은 (rel, sha)만 보내 노트북 로컬 보관소의 같은 버전으로 복원한다.
        val body = if (version.size > VaultMessages.MAX_FILE) {
            if (data == null) null else VaultMessages.restoreFromStore(req, name, version.rel, version.sha, version.mtimeMs)
        } else data?.let { VaultMessages.restore(req, name, it) }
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

    /** 폰에 내용이 없는(큰 파일 등) 버전을 노트북 보관소에서 직접 복원하도록 요청한다. */
    fun restoreFromLaptop(deviceId: String, rel: String, sha: String, mtimeMs: Long, done: (VaultMessages.RestoreResult) -> Unit) {
        val req = VaultMessages.newReq()
        val body = VaultMessages.restoreFromStore(req, rel.substringAfterLast('/'), rel, sha, mtimeMs)
        if (body == null) { main.post { done(VaultMessages.RestoreResult(req, "invalid", null, null)) }; return }
        val p = Pending(deviceId, done)
        pending[req] = p
        val t = Runnable { pending.remove(req)?.let { it.done(VaultMessages.RestoreResult(req, "no_answer", null, null)) } }
        p.timer = t
        main.postDelayed(t, 60_000L)
        io.execute {
            val ok = runCatching { LinkRuntime.sendScreenFrame(deviceId, MsgType.VAULT_RESTORE, body) }.getOrDefault(false)
            if (!ok) main.post { pending.remove(req)?.let { q -> q.timer?.let(main::removeCallbacks); q.done(VaultMessages.RestoreResult(req, "send_failed", null, null)) } }
        }
    }
}
