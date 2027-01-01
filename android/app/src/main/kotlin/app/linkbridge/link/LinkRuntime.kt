package app.linkbridge.link

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import app.linkbridge.BuildConfig
import app.linkbridge.core.Platform
import app.linkbridge.core.StoreUnavailableException
import app.linkbridge.core.link.ConnectWait
import app.linkbridge.core.link.Endpoint
import app.linkbridge.core.link.LinkClock
import app.linkbridge.core.link.LinkListener
import app.linkbridge.core.link.LinkManager
import app.linkbridge.core.link.LinkServer
import app.linkbridge.core.link.LinkSnapshot
import app.linkbridge.core.link.PingPolicy
import app.linkbridge.core.link.TlsLinkConnector
import app.linkbridge.core.link.UnpairOutcome
import app.linkbridge.core.link.LinkState
import app.linkbridge.core.DeviceInfo
import app.linkbridge.core.MsgType
import app.linkbridge.core.PageHandoff
import app.linkbridge.core.link.DirectPort
import app.linkbridge.core.link.HandoffOutcome
import app.linkbridge.core.link.HandoffResult
import app.linkbridge.core.link.LinkFrameHandler
import app.linkbridge.core.link.LinkFrames
import app.linkbridge.core.link.PageHandoffSender
import app.linkbridge.core.link.RelayPort
import app.linkbridge.core.relay.RelaySendResult
import app.linkbridge.core.relay.RelayFrameHandler
import app.linkbridge.core.relay.RelayPeerState
import app.linkbridge.core.relay.RelayEndpoints
import app.linkbridge.core.relay.RelayEngine
import app.linkbridge.core.relay.RelayListener
import app.linkbridge.core.relay.RelayStatus
import app.linkbridge.core.relay.UrlConnectionHttp
import app.linkbridge.pair.AppServices
import app.linkbridge.pair.DeviceIdentityKey
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 상시 연결의 앱 전체 창구. 서비스([LinkService])가 켜져 있는 동안 [Engine] 하나(매니저·리스너·NSD·네트워크 감시)를 돌리고,
 * 화면은 [snapshot]을 읽는다. 서비스는 "상시 연결 켜짐 + (등록된 기기 또는 아직 못 전한 해제)가 있음"일 때만 켠다.
 *
 * 스레드 규칙(오류팀 B 5·1):
 * - 엔진을 만들고(Keystore 키·저장소·포트 바인딩) 끄는(BYE 쓰기·소켓 닫기) 일은 모두 **직렬 작업 스레드 [ops]** 에서 한다.
 *   메인 스레드는 절대 소켓을 쓰거나 닫지 않는다. 시작·끄기 요청은 [ops]에 줄을 서므로 "끄기→켜기"를 빠르게 눌러도 순서가 지켜진다.
 * - [engine]은 @Volatile이라 읽기(화면·[running])는 잠금이 없다. 쓰는 쪽은 [ops] 스레드 하나뿐이다.
 * - [generation]은 서비스 시작·끄기마다 오른다. 옛 서비스 인스턴스의 지연된 시작/끝내기 작업은 세대가 달라 아무것도 하지 않는다
 *   ("옛 서비스가 새 엔진을 끄는" 경합 방지). 상태 갱신 훅([setHook])도 세대별로 하나만 인정한다.
 */
object LinkRuntime {
    /** 서비스를 시작하지 못한 이유(화면의 실패 카드). */
    enum class StartFailure { KEYSTORE, PORT, FOREGROUND, OTHER }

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

    /** 몇 번 다시 시도했는데도 엔진을 시작하지 못했다. 화면이 "시작하지 못했어요 [다시 시도]"를 보인다. */
    var startFailure by mutableStateOf<StartFailure?>(null)
        private set

    /** 등록 목록이 엔진 안에서 바뀌었다(상대가 해제). 화면이 목록을 다시 읽는 신호. */
    var peersVersion by mutableIntStateOf(0)
        private set

    private val ops = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "lb-link-ops").apply { isDaemon = true } }
    @Volatile private var engine: Engine? = null
    private val generation = AtomicInteger(0)
    @Volatile private var wantRunning = false
    private var hook: ((LinkSnapshot) -> Unit)? = null
    private var hookGen = -1
    private val hookLock = Any()

    /** 등록 직후 알게 된 상대 주소(엔진이 아직 없으면 시작할 때 넣는다). */
    private val addressHints = ConcurrentHashMap<String, Endpoint>()

    @Volatile var running: Boolean = false
        private set

    var stopOnTaskRemoved by mutableStateOf(LinkPrefs.STOP_ON_TASK_REMOVED_DEFAULT)
        private set

    fun init(ctx: Context) { alwaysOn = LinkPrefs.alwaysOn(ctx); stopOnTaskRemoved = LinkPrefs.stopOnTaskRemoved(ctx); selectedDevice = LinkPrefs.selectedDevice(ctx) }

    /** 사용자가 [기기 변경]으로 고른 노트북 id(저장됨). null이면 자동(연결된 첫 기기). 목록에 없는 값은 [resolvedDevice]가 무시한다. */
    var selectedDevice by mutableStateOf<String?>(null)
        private set

    /** 폰이 보내는 대상으로 고른 기기를 저장하고 바로 반영한다(조종·도구·화면 보기·웹 조작 등이 [reachable] 을 통해 이 기기를 향한다). */
    fun selectDevice(ctx: Context, deviceId: String?) { LinkPrefs.setSelectedDevice(ctx, deviceId); selectedDevice = deviceId }

    /** 저장된 선택이 지금 등록된 기기 중 유효하면 그 id, 아니면 null(자동). 서비스가 아직 안 떠 목록이 비었으면 null(저장값은 지우지 않는다). */
    fun resolvedDevice(): String? = app.linkbridge.core.DeviceChoice.resolve(selectedDevice, snapshot.peers.map { it.deviceId })

    fun setStopOnTaskRemoved(ctx: Context, on: Boolean) { LinkPrefs.setStopOnTaskRemoved(ctx, on); stopOnTaskRemoved = on }

    // ───────────── 서비스 쪽 창구 ─────────────

    /** 새 서비스 시작 요청이 왔다. 이 세대 번호를 들고 있다가 시작·상태 훅·끝내기에 쓴다. */
    internal fun newGeneration(): Int { wantRunning = true; return generation.incrementAndGet() }

    internal fun setHook(gen: Int, h: (LinkSnapshot) -> Unit) = synchronized(hookLock) { hook = h; hookGen = gen }
    internal fun clearHook(gen: Int) = synchronized(hookLock) { if (hookGen == gen) { hook = null; hookGen = -1 } }

    /**
     * 엔진을 시작한다(직렬 작업 스레드). 실패하면 2·4·8·16초 간격으로 몇 번 다시 시도하고(부팅 직후 Keystore가 아직 준비되지 않았을 때 등),
     * 계속 실패하면 [startFailure]에 이유를 남기고 서비스를 끈다([onGaveUp]). 그 사이 끄기·새 시작이 있었으면(세대가 달라짐) 아무것도 하지 않는다.
     */
    internal fun startEngineAsync(app: Application, gen: Int, onGaveUp: () -> Unit) {
        ops.execute { runStart(app, gen, 0, onGaveUp) }
    }

    private fun runStart(app: Application, gen: Int, attempt: Int, onGaveUp: () -> Unit) {
        if (gen != generation.get() || !wantRunning) return // 그 사이 끄기/새 시작
        if (engine != null) return
        val e = Engine(app)
        try {
            e.open() // Keystore 키·저장소·포트 바인딩: 잠금 밖, 메인 스레드 밖
            e.start()
        } catch (t: Throwable) {
            runCatching { e.stop(null) } // 만들다 만 소켓·NSD·네트워크 감시를 모두 정리한다
            val f = when (t) {
                is StoreUnavailableException -> StartFailure.KEYSTORE
                is java.security.GeneralSecurityException, is java.security.ProviderException -> StartFailure.KEYSTORE
                is java.net.SocketException -> StartFailure.PORT
                else -> if (t.javaClass.name.contains("Keystore", true) || t.cause is java.security.GeneralSecurityException) StartFailure.KEYSTORE else StartFailure.OTHER
            }
            if (attempt < RETRY_MAX) {
                ops.schedule({ runStart(app, gen, attempt + 1, onGaveUp) }, 2L shl attempt, TimeUnit.SECONDS)
            } else {
                startFailure = f
                wantRunning = false
                onGaveUp()
            }
            return
        }
        engine = e
        running = true
        startFailure = null
        startBlocked = false
        applyHints(e)
        if (openedAt != 0L && android.os.SystemClock.elapsedRealtime() - openedAt < 15_000) e.manager.connectNowOnce()
    }

    /** 목록에 이미 있는 기기의 주소 힌트만 넣고 지운다(아직 목록에 없으면 다음 [applyHints]까지 남긴다). */
    private fun applyHints(e: Engine) {
        for ((id, ep) in addressHints) if (e.manager.hintAddress(id, ep.host, ep.port)) addressHints.remove(id)
    }

    /** 서비스가 끝났다(시스템이 끄거나 서비스가 스스로 멈춤). 그 세대가 아직 최신일 때만 엔진을 끈다. */
    internal fun onServiceDestroyed(gen: Int) {
        ops.execute { if (gen == generation.get()) stopEngineNow("shutdown") }
    }

    /** 서비스 시작 자체(startForeground)가 막혔다. */
    internal fun reportForegroundFailed() {
        wantRunning = false
        startFailure = StartFailure.FOREGROUND
    }

    // ───────────── 화면·부팅 쪽 창구 ─────────────

    /** 상시 연결이 켜져 있고 할 일(등록 기기·보류 해제)이 있으면 서비스를 켠다(앱 시작·부팅·업데이트 뒤·기기 등록 직후). [force]는 "다시 시도". */
    fun ensureStarted(ctx: Context, force: Boolean = false) {
        val app = ctx.applicationContext
        alwaysOn = LinkPrefs.alwaysOn(app)
        if (LinkLifecyclePolicy.decide(LifecycleEvent.APP_OPENED, alwaysOn, LinkPrefs.hasPeers(app), LinkPrefs.stopOnTaskRemoved(app)) != LifecycleAction.START_SERVICE) return
        if (force) startFailure = null
        if (startFailure != null && !force) return // 실패 카드의 [다시 시도]를 누르기 전에는 계속 두드리지 않는다
        wantRunning = true
        try {
            ContextCompat.startForegroundService(app, Intent(app, LinkService::class.java))
            startBlocked = false
        } catch (e: Exception) {
            // 백그라운드에서는 시스템이 포그라운드 서비스 시작을 막을 수 있다(예: ForegroundServiceStartNotAllowedException).
            startBlocked = true
            wantRunning = false
        }
    }

    fun setAlwaysOn(ctx: Context, on: Boolean) {
        val app = ctx.applicationContext
        LinkPrefs.setAlwaysOn(app, on)
        alwaysOn = on
        if (on) ensureStarted(app, force = true) else stopAll(app, "bg_off")
    }

    /**
     * 할 일(등록 기기 + 아직 못 전한 해제)의 수가 바뀌었다. 0이면 서비스를 끄고, 처음 생기면 켠다. 이미 돌고 있으면 목록만 다시 읽힌다.
     * 마지막 기기를 지웠는데 상대가 오프라인이라 해제가 보류로 남았으면 [count]가 0이 아니므로 서비스를 유지해 직접 전달을 시도한다.
     */
    fun onPeersChanged(ctx: Context, count: Int) {
        val app = ctx.applicationContext
        LinkPrefs.setHasPeers(app, count > 0)
        if (count == 0) { stopAll(app, "bg_off"); return }
        val e = engine
        if (e != null) ops.execute { engine?.let { it.manager.refreshPeers(); applyHints(it) } } else ensureStarted(app)
    }

    /** 끈다: BYE를 보내고 소켓을 닫는 일은 작업 스레드에서, 서비스는 그 정리가 끝난 뒤에 멈춘다(메인 스레드를 막지 않는다). */
    fun stopAll(ctx: Context, reason: String?, then: (() -> Unit)? = null) {
        val app = ctx.applicationContext
        wantRunning = false
        generation.incrementAndGet() // 이전 서비스 인스턴스의 지연 작업을 무효로
        ops.execute {
            try {
                stopEngineNow(reason)
            } finally {
                runCatching { app.stopService(Intent(app, LinkService::class.java)) }
                then?.invoke()
            }
        }
    }

    /** 작업 스레드에서만 부른다. 예외가 나도 상태를 EMPTY로 되돌린다. */
    private fun stopEngineNow(reason: String?) {
        val e = engine
        engine = null
        running = false
        try {
            e?.stop(reason)
        } finally {
            snapshot = LinkSnapshot.EMPTY
            runCatching { ScreenViewer.onLinks(emptyList()) }
            synchronized(hookLock) { hook }?.let { runCatching { it(LinkSnapshot.EMPTY) } }
        }
    }

    /** [연결] 버튼(깨우기): 이 노트북의 재시도 간격을 건너뛰고 지금 한 번 건다. 엔진이 없으면 아무것도 하지 않는다. */
    /** [다시 연결]: 연결을 끊고 바로 다시 건다(백오프 없음). */
    fun reconnect(deviceId: String) { ops.execute { engine?.manager?.reconnectNow(deviceId) } }

    fun retryNow(deviceId: String) { ops.execute { engine?.manager?.retryNow(deviceId) } }

    @Volatile private var openedAt = 0L

    /** 사용자가 앱을 앞으로 가져왔다: 끊겨 있는 기기에 한 번 바로 건다. 엔진이 아직 시작 중이면 시작하자마자 건다. */
    fun appOpened() {
        openedAt = android.os.SystemClock.elapsedRealtime()
        ops.execute { engine?.manager?.connectNowOnce() }
    }

    /** 등록(페어링) 직후 알게 된 상대 주소(host:port)를 연결 후보로 넣는다. mDNS를 기다리지 않고 바로 걸어 본다. */
    fun hintAddress(deviceId: String, host: String, port: Int) {
        val id = deviceId.lowercase()
        addressHints[id] = Endpoint(host, port)
        if (engine != null) ops.execute { engine?.let { applyHints(it) } } // 목록에 아직 없으면 refreshPeers 뒤에 들어간다
    }

    /**
     * 등록 기기를 지우고 상대에게 알린다(블로킹: 연결돼 있으면 확인까지 최대 10초). 호출 스레드는 백그라운드여야 한다.
     * 엔진이 꺼져 있으면 보류로만 남긴다(이 경우 서비스는 [onPeersChanged]가 켠다).
     */
    fun unpair(app: Application, deviceId: String): UnpairOutcome {
        if (selectedDevice?.equals(deviceId, ignoreCase = true) == true) selectDevice(app, null) // 지운 기기를 '현재 기기'로 남기지 않는다
        val e = engine
        if (e != null) return e.manager.unpair(deviceId)
        return try {
            val s = AppServices.store(app)
            s.beginUnpair(deviceId.lowercase(), UUID.randomUUID().toString(), System.currentTimeMillis())
                ?.let { UnpairOutcome.PENDING } ?: UnpairOutcome.NOT_REGISTERED
        } catch (ex: Exception) {
            UnpairOutcome.STORE_FAILED
        }
    }

    private const val RETRY_MAX = 4

    /** DEVICE_INFO.features: 이 앱이 보낼 수 있는 기능. 페이지 넘기기는 보내기만 구현(받기는 다음 조각). 스위치는 보낼 때 따로 확인한다. */
    private val FEATURES = listOf(PageHandoff.FEATURE, "screen_view", "remote_control", app.linkbridge.core.NotificationMirror.FEATURE, app.linkbridge.core.UniMessages.FEATURE, app.linkbridge.core.Wake.FEATURE, app.linkbridge.core.ClipPush.FEATURE, app.linkbridge.core.MediaBrowse.FEATURE, app.linkbridge.core.ScreenParts.FEATURE)

    // ───────────── 웹 페이지 넘기기(폰→노트북) ─────────────

    /** 지금 페이지를 보낼 수 있는 노트북: [viaRelay]는 직접 연결이 없어 인터넷으로 가는 경우. 화면 상태([snapshot]·중계 상태)만 읽는다. */
    class Reach(val deviceId: String, val name: String, val viaRelay: Boolean)

    /**
     * 노트북과 **연결하는 중**인가(아직 연결이 아님): 서비스를 막 켜는 중이거나, 등록 기기 중 직접·중계 연결을 시도하는 기기가 있다.
     * 연결 직후 최대 약 15초는 보낼 수 없어서, 문구를 "연결 안 됨"과 구분하는 데 쓴다(실기기에서는 확인하지 못했다).
     */
    fun connecting(ctx: Context): Boolean {
        if (reachable().isNotEmpty()) return false
        val relayPeers = RelayRuntime.status.peers
        val peersTrying = snapshot.peers.any { p ->
            p.state == LinkState.CONNECTING ||
                relayPeers.entries.any { it.key.equals(p.deviceId, ignoreCase = true) && it.value.state == RelayPeerState.CONNECTING }
        }
        val serviceStarting = engine == null && wantRunning && LinkPrefs.hasPeers(ctx.applicationContext)
        return peersTrying || serviceStarting
    }

    /** 직접 연결된 기기에 화면 관련 프레임을 보낸다(블로킹일 수 있다: 메인 스레드에서 부르지 않는다). 직접 연결이 없으면 false. */
    fun sendScreenFrame(deviceId: String, type: MsgType, body: ByteArray): Boolean = engine?.manager?.sendFrame(deviceId, type, body) == true

    /** 직접 연결된 노트북이 알린 기능 이름들(직접 연결이 없으면 null). 화면 나누기(`layout`)가 되는지 볼 때 쓴다. */
    fun peerFeatures(deviceId: String): List<String>? =
        engine?.takeIf { it.manager.isDirectConnected(deviceId) }?.manager?.peerInfo(deviceId)?.features

    /** 직접 연결된 노트북이 DEVICE_INFO로 알린 운영체제(직접 연결이 없으면 null). */
    fun peerPlatform(deviceId: String): app.linkbridge.core.Platform? =
        engine?.takeIf { it.manager.isDirectConnected(deviceId) }?.manager?.peerInfo(deviceId)?.platform

    /** 연결된 모든 노트북에 작은 메시지(알림 등)를 보낸다: 직접 연결이 있으면 그쪽으로, 없으면 인터넷 중계로. 보낸 노트북 수를 돌려준다. */
    fun sendSmallToAll(type: MsgType, body: ByteArray): Int = engine?.sendSmallToAll(type, body) ?: 0

    /** 한 노트북에 작은 메시지: 직접 연결이 있으면 그쪽, 없고 [allowRelay]면 인터넷 중계(중계 허용 유형만). */
    fun sendSmallTo(deviceId: String, type: MsgType, body: ByteArray, allowRelay: Boolean): Boolean = engine?.sendSmallTo(deviceId, type, body, allowRelay) == true

    /** 직접 연결된 노트북이 화면 보내기(`screen_view`)를 지원하는가, 조작(`remote_control`)도 되는가. */
    fun screenSupport(deviceId: String): Pair<Boolean, Boolean> {
        val f = engine?.takeIf { it.manager.isDirectConnected(deviceId) }?.manager?.peerInfo(deviceId)?.features ?: return Pair(false, false)
        return Pair("screen_view" in f, "remote_control" in f)
    }

    /** 직접 연결된 노트북이 웹 조작(`web`)을 지원하는가(규격 2.9). */
    fun webSupported(deviceId: String): Boolean =
        engine?.takeIf { it.manager.isDirectConnected(deviceId) }?.manager?.peerInfo(deviceId)?.features?.contains(app.linkbridge.core.WebMessages.FEATURE) == true

    /** 직접 연결된 노트북이 빠른 전달(규격 2.11)을 받는가. (파일 저장만 되는가, 클립보드·커서 입력도 되는가) */
    fun quickSupport(deviceId: String): Pair<Boolean, Boolean> {
        val f = peerFeatures(deviceId) ?: return Pair(false, false)
        return Pair(app.linkbridge.core.QuickMessages.FEATURE_FILE in f, app.linkbridge.core.QuickMessages.FEATURE_CLIP in f)
    }

    /** 직접 연결된 노트북이 큰 그림·문서 파일 청크 전송(`quick_image`), 붙여넣기까지 하기(`quick_paste`)를 지원하는가. */
    fun quickSupportExt(deviceId: String): Pair<Boolean, Boolean> {
        val f = peerFeatures(deviceId) ?: return Pair(false, false)
        return Pair(app.linkbridge.core.QuickMessages.FEATURE_IMAGE in f, app.linkbridge.core.QuickMessages.FEATURE_PASTE in f)
    }

    /** 등록된 노트북(연결 여부와 무관). 서비스가 아직 안 떠서 목록이 비어 있을 수 있다(그때는 [LinkPrefs.hasPeers]로 따로 본다). */
    fun registered(): List<Reach> = snapshot.peers.map { Reach(it.deviceId, it.name, false) }

    /** 같은 Wi-Fi로 직접 연결된 노트북 중 [features] 가운데 하나라도 알리는 것을 먼저 고르고, 없으면 아무 직접 연결 노트북. */
    fun directPeer(vararg features: String): Reach? {
        val direct = reachable().filter { !it.viaRelay }
        if (features.isEmpty()) return direct.firstOrNull()
        return direct.firstOrNull { r -> peerFeatures(r.deviceId)?.any { it in features } == true } ?: direct.firstOrNull()
    }

    /** 지금 보낼 수 있는 노트북. [기기 변경]으로 고른 기기가 있으면 그 기기만이다(꺼져 있어도 다른 노트북으로 새지 않는다). 없으면 연결된 전부(첫 번째가 기본 대상). */
    fun reachable(): List<Reach> = app.linkbridge.core.DeviceChoice.filter(reachableAll(), resolvedDevice()) { it.deviceId }

    /** 고른 기기와 상관없이, 연결된 모든 등록 노트북(기기 고르는 목록용). */
    fun reachableAll(): List<Reach> {
        val relayPeers = RelayRuntime.status.peers
        return snapshot.peers.mapNotNull { p ->
            when {
                p.state == LinkState.CONNECTED -> Reach(p.deviceId, p.name, false)
                relayPeers.entries.any { it.key.equals(p.deviceId, ignoreCase = true) && it.value.state == RelayPeerState.CONNECTED } ->
                    Reach(p.deviceId, p.name, true)
                else -> null
            }
        }
    }

    private val handoffPool = java.util.concurrent.Executors.newCachedThreadPool { r -> Thread(r, "lb-handoff").apply { isDaemon = true } }

    /**
     * [deviceId]의 노트북으로 [url]을 보낸다. 백그라운드 스레드에서 ACK(최대 15초)까지 기다리고 [done]을 **그 스레드에서** 부른다
     * (화면은 메인 스레드로 옮겨 쓸 것). 서비스가 안 돌고 있으면 기다리지 않고 "연결 안 됨"으로 돌려준다.
     * 결과가 "확인 대기"이면 노트북 사용자가 고른 뒤(최대 60초) [onUpdate]가 최종 결과로 한 번 더 불린다(같은 스레드 규칙).
     */
    fun sendPageHandoffAsync(
        deviceId: String, url: String, title: String? = null, source: String = PageHandoff.SOURCE_SHARE_BUTTON,
        onUpdate: ((HandoffResult) -> Unit)? = null,
        done: (HandoffResult) -> Unit,
    ) {
        handoffPool.execute { runCatching { done(sendNow(deviceId, url, title, source, onUpdate)) } }
    }

    private fun sendNow(deviceId: String, url: String, title: String?, source: String, onUpdate: ((HandoffResult) -> Unit)?): HandoffResult {
        val h = engine?.handoff ?: return HandoffResult(HandoffOutcome.NOT_CONNECTED)
        return try { h.sendPageHandoff(deviceId, url, title, source, onUpdate = onUpdate) } catch (e: Exception) { HandoffResult(HandoffOutcome.SEND_FAILED) }
    }

    /**
     * 연결하는 중일 때(공유 메뉴를 막 켠 직후): 최대 [ConnectWait.TIMEOUT_MS](15초)까지 0.5초마다 확인하며 기다렸다가 연결되면 자동으로 보낸다.
     * [deviceId]가 null이면 가장 먼저 연결된 노트북으로 보낸다. 15초가 지나도 안 되면 [HandoffOutcome.CONNECT_TIMEOUT]로 [done]을 부른다.
     * 기다림은 앱 프로세스의 백그라운드 스레드가 한다: 이 호출을 한 창(액티비티)이 먼저 끝나도 이어지고, 창을 붙들지 않는다(위젯·액티비티를 잡지 않고
     * 값만 넘긴다). 스레드는 15초(+ACK 15초) 뒤 저절로 끝난다. [done]·[onUpdate]는 그 스레드에서 불린다.
     */
    fun sendWhenConnectedAsync(
        deviceId: String?, url: String, title: String? = null, source: String = PageHandoff.SOURCE_SHARE_BUTTON,
        onUpdate: ((HandoffResult) -> Unit)? = null,
        done: (HandoffResult) -> Unit,
    ) {
        handoffPool.execute {
            val target = java.util.concurrent.atomic.AtomicReference<String?>(null)
            val ready = ConnectWait.await(clock = LinkClock { android.os.SystemClock.elapsedRealtime() }) {
                val r = reachable().let { list -> if (deviceId == null) list.firstOrNull() else list.firstOrNull { it.deviceId.equals(deviceId, ignoreCase = true) } }
                if (r != null && engine?.handoff != null) { target.set(r.deviceId); true } else false
            }
            val result = if (!ready) HandoffResult(HandoffOutcome.CONNECT_TIMEOUT) else sendNow(target.get()!!, url, title, source, onUpdate)
            runCatching { done(result) }
        }
    }

    /**
     * 엔진 본체. 생성자는 아무것도 열지 않고, [open]이 순서대로 연다. 중간에 실패하면 [stop]이 열린 것만 모두 닫는다
     * (포트·소켓·NSD·네트워크 감시가 새지 않게).
     */
    private class Engine(val app: Application) : LinkListener {
        private val pm = app.getSystemService(PowerManager::class.java)
        lateinit var store: app.linkbridge.core.EncryptedFileStore
        lateinit var manager: LinkManager
        private var net: NetWatcher? = null
        private var relay: RelayEngine? = null
        @Volatile var handoff: PageHandoffSender? = null

        fun sendSmallTo(id: String, type: MsgType, body: ByteArray, allowRelay: Boolean): Boolean =
            if (manager.isDirectConnected(id)) manager.sendFrame(id, type, body)
            else allowRelay && relay?.let { it.isPeerConnected(id) && it.sendFeatureFrame(id, type, body) == RelaySendResult.OK } == true

        fun sendSmallToAll(type: MsgType, body: ByteArray): Int {
            var n = 0
            for (p in manager.snapshot().peers) {
                val id = p.deviceId
                val ok = if (manager.isDirectConnected(id)) manager.sendFrame(id, type, body)
                else relay?.let { it.isPeerConnected(id) && it.sendFeatureFrame(id, type, body) == RelaySendResult.OK } == true
                if (ok) n++
            }
            return n
        }
        private var internet: RelayRuntime.InternetWatcher? = null
        private var server: LinkServer? = null
        private var nsd: NsdLink? = null
        private var screenReceiver: BroadcastReceiver? = null
        @Volatile private var autoStopPosted = false

        fun open() {
            store = AppServices.store(app).also { it.check() }
            val identity = DeviceIdentityKey.identity()
            val deviceId = store.deviceId()
            val netw = NetWatcher(app) { available -> if (::manager.isInitialized) manager.onNetworkChanged(available) }.also { net = it }
            manager = LinkManager(
                deviceId = deviceId,
                store = store,
                state = store,
                requestIds = store.requestIdCounter(),
                localInfo = {
                    LinkManager.deviceInfo(
                        deviceId, AppServices.deviceName(app), Platform.ANDROID, "Android ${Build.VERSION.RELEASE}", BuildConfig.VERSION_NAME,
                        features = FEATURES,
                    )
                },
                connector = TlsLinkConnector(identity) { s -> netw.bind(s) },
                listener = this,
                // 깊은 잠 동안에도 흐르는 시계(규격 4.6-6의 45초 판정이 잠든 사이에도 지나가게).
                clock = LinkClock { android.os.SystemClock.elapsedRealtime() },
                // 화면이 꺼졌거나 Doze면 PING 간격을 늘린다(규격: 60초 이상). 화면이 켜져 있으면 15초/45초.
                pingPolicy = { if (pm.isInteractive && !pm.isDeviceIdleMode) PingPolicy.ACTIVE else PingPolicy.IDLE },
                eagerOnDiscovery = true,
            )
            val srv = LinkServer(identity, store, store, manager).also { server = it }
            nsd = NsdLink(
                app, deviceId, identity.fingerprintHex.take(16), AppServices.deviceName(app), srv.port,
                onEndpoint = { id, fp, host, port -> manager.onEndpoint(id, fp, host, port) },
            )
            openRelay(deviceId)
            openHandoff()
        }

        /**
         * 웹 페이지 넘기기(폰→노트북): 직접 연결이 있으면 `lb/1`로, 없으면 중계로 보낸다. ACK는 두 길 모두 이 보내기 창구로 들어온다.
         * 설정 스위치([PageHandoffPrefs.enabled])는 보낼 때마다 읽는다.
         */
        private fun openHandoff() {
            val rl = relay!!
            val sender = PageHandoffSender(
                direct = object : DirectPort {
                    override fun isConnected(deviceId: String) = manager.isDirectConnected(deviceId)
                    override fun send(deviceId: String, type: MsgType, body: ByteArray) = manager.sendFrame(deviceId, type, body)
                },
                relay = object : RelayPort {
                    override fun isConnected(deviceId: String) = rl.isPeerConnected(deviceId)
                    override fun send(deviceId: String, type: MsgType, body: ByteArray) = rl.sendFeatureFrame(deviceId, type, body)
                },
                peerFeatures = { id -> if (manager.isDirectConnected(id)) manager.peerInfo(id)?.features else rl.peerInfo(id)?.features },
                enabled = { PageHandoffPrefs.enabled(app) },
                clock = LinkClock { android.os.SystemClock.elapsedRealtime() },
                onUpdate = { host, r -> runCatching { PageHandoffPrefs.resolvePending(app, host, r.outcome, r.handoffId) } },
                onResult = { host, r ->
                    // 주소 전체는 남기지 않는다(사이트 이름만). 보내지 않은 결과(주소 오류·꺼짐)는 기록하지 않는다.
                    if (r.outcome != HandoffOutcome.INVALID_URL && r.outcome != HandoffOutcome.DISABLED) {
                        runCatching { PageHandoffPrefs.addHistory(app, System.currentTimeMillis(), r.outcome, host, r.handoffId) }
                    }
                },
            )
            handoff = sender
            // 노트북이 보낸 페이지(PAGE_HANDOFF)는 받는 쪽이 열고, ACK는 받은 길로 돌려보낸다. PAGE_HANDOFF_ACK는 보내기 창구가 쓴다.
            fun ackBack(id: String, viaRelay: Boolean): (ByteArray) -> Unit = { bytes ->
                runCatching {
                    if (viaRelay) rl.sendFeatureFrame(id, MsgType.PAGE_HANDOFF_ACK, bytes)
                    else manager.sendFrame(id, MsgType.PAGE_HANDOFF_ACK, bytes)
                }
            }
            VaultClient.ensureTicker(app)
            ToolsBHub.start(app)
            CmdClient.start(app)
            manager.frameHandler = LinkFrameHandler { id, t, h, b ->
                when {
                    t == MsgType.SUMMON_RES -> { FinClient.onFrame(app, id, t, b); true } // 잊은 파일 소환(2.35)만 중계 허용
                    t in LinkFrames.NOTIF_SYNC_IN -> { if (!h.isResponse) NotificationMirrorService.onPeerFrame(app, t, b) { r -> manager.sendFrame(id, MsgType.NOTIFICATION_REPLY, r, response = true) }; true }
                    t == MsgType.SCREEN_ACK -> { ScreenSource.onFrame(app, id, t, b); true }
                    t == MsgType.STANDBY_STATE -> { WakeRuntime.onState(app, id, b); true }
                    t in LinkFrames.TOOLS_B_IN -> ToolsBHub.onFrame(app, id, t, b)
                    t == MsgType.PAGE_HANDOFF -> PageHandoffReceiver.onFrame(app, b, ackBack(id, false))
                    t in LinkFrames.CMD_IN -> { CmdClient.onFrame(id, t, b); true }
                    t in LinkFrames.MEDIA_IN -> { MediaServer.onFrame(app, id, b); true }
                    t in LinkFrames.CLIP_IN -> { ClipReceiver.onFrame(app, b); true }
                    t in LinkFrames.VOICE_IN -> { if (t == MsgType.VOICE_PIC) VoiceClient.onPicFrame(id, b) else VoiceClient.onFrame(id, b); true }
                    t in LinkFrames.UNI -> UniInput.onFrame(app, id, t, b)
                    t == MsgType.INPUT_EVENT && UniInput.onInputFrame(app, id, b) -> true // 통합 입력 세션의 입력은 여기서 가져간다
                    t == MsgType.SCREEN_START_REQUEST || t == MsgType.INPUT_EVENT -> ScreenSource.onFrame(app, id, t, b)
                    t == MsgType.SCREEN_STOP -> { ScreenViewer.onFrame(id, t, b); ScreenSource.onFrame(app, id, t, b) }
                    t in LinkFrames.SCREEN -> ScreenViewer.onFrame(id, t, b)
                    t in LinkFrames.LAYOUT -> LayoutClient.onFrame(id, t, b)
                    t in LinkFrames.WEB_IN -> { WebControlClient.onFrame(id, t, b); true }
                    t in LinkFrames.QUICK_IN -> { QuickClient.onFrame(id, t, b); true }
                    t in LinkFrames.CAPSULE_IN -> { CapsuleClient.onFrame(id, t, b); true }
                    t in LinkFrames.AUDIO_IN -> { AudioCastPlayer.onFrame(id, t, b); true }
                    t in LinkFrames.VAULT_IN -> { VaultClient.onFrame(app, id, t, b); true }
                    t in LinkFrames.FIND_IN -> { FindClient.onFrame(id, t, b); true }
                    t in LinkFrames.FIN_IN -> { FinClient.onFrame(app, id, t, b); true }
                    else -> sender.onFrame(id, t, h, b)
                }
            }
            rl.frameHandler = RelayFrameHandler { id, t, h, b ->
                when {
                    t == MsgType.PAGE_HANDOFF -> PageHandoffReceiver.onFrame(app, b, ackBack(id, true))
                    t in LinkFrames.NOTIF_SYNC_IN -> { NotificationMirrorService.onPeerFrame(app, t, b) { r -> rl.sendFeatureFrame(id, MsgType.NOTIFICATION_REPLY, r) }; true }
                    else -> sender.onFrame(id, t, h, b)
                }
            }
        }

        /**
         * 인터넷 중계(Firebase). 상시 연결 서비스와 **같은 수명**이다: 서비스가 도는 동안에만 동작하고, 앱을 닫아 서비스가 끝나면(설정 '앱을 닫으면
         * 연결도 끄기') [stop]이 함께 끈다. 같은 Wi-Fi 직접 연결이 15초 넘게 안 되는 기기에만 쓰고, 직접이 되면 정리한다.
         * 설정이 안 끝났거나 꺼져 있으면 아무것도 하지 않는다(네트워크 접속 없음).
         */
        private fun openRelay(deviceId: String) {
            val rs = AppServices.relayStore(app)
            val iw = RelayRuntime.InternetWatcher(app) { relay?.onNetworkChanged() }.also { internet = it }
            relay = RelayEngine(
                deviceId = deviceId, store = store, local = rs, http = UrlConnectionHttp(), endpoints = RelayEndpoints(),
                localInfo = {
                    LinkManager.deviceInfo(
                        deviceId, AppServices.deviceName(app), Platform.ANDROID, "Android ${Build.VERSION.RELEASE}", BuildConfig.VERSION_NAME,
                        features = FEATURES,
                    ).copy(relayEnabled = true)
                },
                requestIds = store.requestIdCounter(),
                directConnected = { id -> manager.snapshot().peers.any { it.state == LinkState.CONNECTED && it.deviceId.equals(id, ignoreCase = true) } },
                networkAvailable = { iw.available },
                listener = object : RelayListener {
                    override fun onStatus(status: RelayStatus) {
                        RelayRuntime.status = status
                        // 서비스 알림은 연결 변화 훅으로 갱신한다: 인터넷 경로가 바뀌어도 알림 문구가 따라오게 한 번 더 알린다.
                        synchronized(hookLock) { hook }?.let { h -> runCatching { h(manager.snapshot()) } }
                    }
                    override fun onPeerConnected(peerId: String, info: DeviceInfo, atWallMs: Long) {
                        runCatching { store.recordConnected(peerId, atWallMs, info.appVersion) }
                    }
                },
                clock = LinkClock { android.os.SystemClock.elapsedRealtime() }, // 깊은 잠 동안에도 흐르는 시계
            )
            RelayRuntime.engine = relay
        }

        fun start() {
            manager.start()
            server!!.start()
            net!!.start()
            nsd!!.start()
            internet?.start()
            relay?.start()
            val rcv = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) { nsd?.setScreenOn(i.action == Intent.ACTION_SCREEN_ON) }
            }
            screenReceiver = rcv
            ContextCompat.registerReceiver(
                app, rcv, IntentFilter().apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF) },
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            nsd?.setScreenOn(pm.isInteractive)
        }

        /** 열린 것만 모두 닫는다(어느 단계에서 실패했든). 각 단계의 예외가 다음 단계를 막지 않는다. */
        fun stop(reason: String?) {
            screenReceiver?.let { runCatching { app.unregisterReceiver(it) } }; screenReceiver = null
            // 중계를 먼저 끈다(presence를 오프라인으로 쓰고 사용량을 반영하는 짧은 통신이 있다. 작업 스레드에서 불린다).
            runCatching { relay?.stop() }
            runCatching { internet?.stop() }
            RelayRuntime.engine = null
            RelayRuntime.status = RelayStatus.OFF
            runCatching { net?.stop() }
            runCatching { nsd?.stop() }
            if (::manager.isInitialized) runCatching { manager.stop(reason) }
            runCatching { server?.close() }
        }

        override fun onSnapshot(snapshot: LinkSnapshot) {
            LinkRuntime.snapshot = snapshot
            runCatching { ScreenViewer.onLinks(snapshot.peers.filter { it.state == LinkState.CONNECTED }.map { it.deviceId }) }
            runCatching { WakeRuntime.onSnapshot(snapshot) }
            synchronized(hookLock) { hook }?.let { runCatching { it(snapshot) } }
            // 마지막 기기를 지웠고 보류 해제도 모두 전달됐으면 할 일이 없으니 서비스를 끈다.
            if (snapshot.running && snapshot.peers.isEmpty() && snapshot.pending.isEmpty() && !autoStopPosted) {
                autoStopPosted = true
                LinkPrefs.setHasPeers(app, false)
                stopAll(app, "bg_off")
            }
        }

        override fun onDiscoveryNeeded(needed: Boolean) { nsd?.setDiscovering(needed) }

        override fun onDiscoveryRestart() { nsd?.restartDiscovery() }

        override fun onRemovedByPeer(name: String) {
            LinkRuntime.removedNotice = name
            val n = runCatching { store.list().size + store.pendingUnpairs().size }.getOrDefault(0)
            LinkPrefs.setHasPeers(app, n > 0)
            LinkRuntime.peersVersion++
            if (n == 0) stopAll(app, null)
        }
    }
}
