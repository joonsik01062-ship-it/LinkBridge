package app.linkbridge.link

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import app.linkbridge.BuildConfig
import app.linkbridge.core.Platform
import app.linkbridge.core.link.LinkListener
import app.linkbridge.core.link.LinkManager
import app.linkbridge.core.link.LinkServer
import app.linkbridge.core.link.LinkSnapshot
import app.linkbridge.core.link.PingPolicy
import app.linkbridge.core.link.TlsLinkConnector
import app.linkbridge.core.link.UnpairOutcome
import app.linkbridge.pair.AppServices
import app.linkbridge.pair.DeviceIdentityKey
import java.util.UUID

/**
 * 상시 연결의 앱 전체 창구. 서비스([LinkService])가 켜져 있는 동안 [Engine] 하나(매니저·리스너·NSD·네트워크 감시)를 돌리고,
 * 화면은 [snapshot]을 읽는다. 서비스는 "상시 연결 켜짐 + 등록된 기기 있음"일 때만 켠다.
 */
object LinkRuntime {
    /** 화면용 상태(엔진이 꺼져 있으면 EMPTY). */
    var snapshot by mutableStateOf(LinkSnapshot.EMPTY)
        private set
    var alwaysOn by mutableStateOf(true)
        private set

    /** 상대가 등록을 해제해서 이 폰에서도 지웠다는 알림(한 번 보이고 지운다). */
    var removedNotice by mutableStateOf<String?>(null)

    /** 백그라운드에서 서비스를 켜지 못했다(앱을 열면 다시 시도한다). */
    var startBlocked by mutableStateOf(false)
        private set

    /** 등록 목록이 엔진 안에서 바뀌었다(상대가 해제). 화면이 목록을 다시 읽는 신호. */
    var peersVersion by mutableIntStateOf(0)
        private set

    @Volatile var snapshotHook: ((LinkSnapshot) -> Unit)? = null
    private val lock = Any()
    private var engine: Engine? = null

    fun init(ctx: Context) { alwaysOn = LinkPrefs.alwaysOn(ctx) }

    /** 상시 연결이 켜져 있고 등록된 기기가 있으면 서비스를 켠다(앱 시작·부팅·기기 등록 직후). */
    fun ensureStarted(ctx: Context) {
        val app = ctx.applicationContext
        alwaysOn = LinkPrefs.alwaysOn(app)
        if (!alwaysOn || !LinkPrefs.hasPeers(app)) return
        try {
            ContextCompat.startForegroundService(app, Intent(app, LinkService::class.java))
            startBlocked = false
        } catch (e: Exception) {
            // 백그라운드에서는 시스템이 포그라운드 서비스 시작을 막을 수 있다(예: ForegroundServiceStartNotAllowedException).
            startBlocked = true
        }
    }

    fun setAlwaysOn(ctx: Context, on: Boolean) {
        val app = ctx.applicationContext
        LinkPrefs.setAlwaysOn(app, on)
        alwaysOn = on
        if (on) ensureStarted(app) else stopAll(app, "bg_off")
    }

    /** 등록된 기기 수가 바뀌었다. 0이면 서비스를 끄고, 처음 생기면 켠다. 이미 돌고 있으면 목록만 다시 읽힌다. */
    fun onPeersChanged(ctx: Context, count: Int) {
        val app = ctx.applicationContext
        LinkPrefs.setHasPeers(app, count > 0)
        if (count == 0) { stopAll(app, "bg_off"); return }
        val e = synchronized(lock) { engine }
        if (e != null) e.manager.refreshPeers() else ensureStarted(app)
    }

    fun stopAll(ctx: Context, reason: String?) {
        val app = ctx.applicationContext
        runCatching { app.stopService(Intent(app, LinkService::class.java)) }
        stopEngine(reason)
    }

    /** 서비스 스레드에서 부른다(키·파일 접근이 있다). 실패하면 false. */
    fun startEngine(app: Application): Boolean = synchronized(lock) {
        if (engine != null) return true
        try {
            engine = Engine(app).also { it.start() }
            true
        } catch (e: Exception) {
            engine = null
            false
        }
    }

    fun stopEngine(reason: String?) {
        val e = synchronized(lock) { engine.also { engine = null } } ?: return
        e.stop(reason)
        snapshot = LinkSnapshot.EMPTY
        snapshotHook?.invoke(LinkSnapshot.EMPTY)
    }

    val running: Boolean get() = synchronized(lock) { engine != null }

    /**
     * 등록 기기를 지우고 상대에게 알린다(블로킹: 연결돼 있으면 확인까지 몇 초). 엔진이 꺼져 있으면 보류로만 남긴다.
     */
    fun unpair(app: Application, deviceId: String): UnpairOutcome {
        val e = synchronized(lock) { engine }
        if (e != null) return e.manager.unpair(deviceId)
        return try {
            val s = AppServices.store(app)
            s.beginUnpair(deviceId.lowercase(), UUID.randomUUID().toString(), System.currentTimeMillis())
                ?.let { UnpairOutcome.PENDING } ?: UnpairOutcome.NOT_REGISTERED
        } catch (ex: Exception) {
            UnpairOutcome.STORE_FAILED
        }
    }

    private class Engine(val app: Application) : LinkListener {
        val store = AppServices.store(app).also { it.check() }
        val identity = DeviceIdentityKey.identity()
        val deviceId = store.deviceId()
        private val pm = app.getSystemService(PowerManager::class.java)
        val net = NetWatcher(app) { available -> manager.onNetworkChanged(available) }
        val manager: LinkManager = LinkManager(
            deviceId = deviceId,
            store = store,
            state = store,
            requestIds = store.requestIdCounter(),
            localInfo = {
                LinkManager.deviceInfo(
                    deviceId, AppServices.deviceName(app), Platform.ANDROID, "Android ${Build.VERSION.RELEASE}", BuildConfig.VERSION_NAME,
                )
            },
            connector = TlsLinkConnector(identity) { s -> net.bind(s) },
            listener = this,
            // 화면이 꺼졌거나 Doze면 PING 간격을 늘린다(규격: 60초 이상). 화면이 켜져 있으면 15초/45초.
            pingPolicy = { if (pm.isInteractive && !pm.isDeviceIdleMode) PingPolicy.ACTIVE else PingPolicy.IDLE },
        )
        val server = LinkServer(identity, store, store, manager)
        val nsd = NsdLink(
            app, deviceId, identity.fingerprintHex.take(16), AppServices.deviceName(app), server.port,
            onEndpoint = { id, fp, host, port -> manager.onEndpoint(id, fp, host, port) },
        )

        fun start() {
            manager.start()
            server.start()
            net.start()
            nsd.start()
        }

        fun stop(reason: String?) {
            runCatching { net.stop() }
            runCatching { nsd.stop() }
            runCatching { manager.stop(reason) }
            runCatching { server.close() }
        }

        override fun onSnapshot(snapshot: LinkSnapshot) {
            LinkRuntime.snapshot = snapshot
            LinkRuntime.snapshotHook?.invoke(snapshot)
        }

        override fun onDiscoveryNeeded(needed: Boolean) { nsd.setDiscovering(needed) }

        override fun onRemovedByPeer(name: String) {
            LinkRuntime.removedNotice = name
            val n = runCatching { store.list().size }.getOrDefault(0)
            LinkPrefs.setHasPeers(app, n > 0)
            LinkRuntime.peersVersion++
            if (n == 0) Thread { LinkRuntime.stopAll(app, null) }.start()
        }
    }
}
