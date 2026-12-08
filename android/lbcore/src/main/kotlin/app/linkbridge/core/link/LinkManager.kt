package app.linkbridge.core.link

import app.linkbridge.core.AppMode
import app.linkbridge.core.DeviceInfo
import app.linkbridge.core.ErrorCode
import app.linkbridge.core.Frame
import app.linkbridge.core.PairChannel
import app.linkbridge.core.PairStore
import app.linkbridge.core.PairedDevice
import app.linkbridge.core.Platform
import app.linkbridge.core.RequestIdCounter
import app.linkbridge.core.StoreException
import app.linkbridge.core.tls.LbTlsIdentity
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** 화면·서비스가 매니저의 변화를 받는 곳. 어느 스레드에서나 불릴 수 있다(잠금 밖). */
interface LinkListener {
    fun onSnapshot(snapshot: LinkSnapshot) {}

    /** mDNS 탐색이 필요한지가 바뀌었다(연결이 성립하면 멈추고 끊기면 다시, 규격 3.3·11.5). */
    fun onDiscoveryNeeded(needed: Boolean) {}

    /** 상대가 이 기기를 해제해서 목록에서 지웠다(4.7.5). */
    fun onRemovedByPeer(name: String) {}
}

/** 발신 연결을 만든다(블로킹). 시험에서는 가짜로 바꿔 끼운다. */
fun interface LinkConnector {
    fun connect(host: String, port: Int, peer: PairedDevice, timeoutMs: Int): ConnectResult
}

/** [channel]이 있으면 TLS 핸드셰이크·지문 고정·ALPN 통과. 없으면 [cause]에 이유. */
class ConnectResult(val channel: PairChannel?, val cause: ConnectFailure = ConnectFailure.OTHER)

enum class ConnectFailure { UNREACHABLE, TIMEOUT, PIN_MISMATCH, PEER_REJECTED, OTHER }

/** mDNS(또는 수동 입력)로 알아낸 상대 주소. */
data class Endpoint(val host: String, val port: Int)

/**
 * 상시 연결 관리자(규격 3.3, 4.6, 4.7, 11.1, 11.5). 등록된 기기마다 연결 상태 기계를 두고, 주소를 알게 되면 자동으로 걸고,
 * 끊기면 지수 백오프로 다시 걸고, 들어오는 연결을 받고, 해제(UNPAIR)를 보내고 받는다.
 *
 * - 순수 JVM 코드다. 시간은 [clock](단조)과 [wallClock](보류 기록·"마지막 연결")으로만 읽고, 소켓은 [connector]와
 *   [onInbound]로만 만난다. [tick]을 주기적으로 불러 주면 움직인다([start]가 스케줄러를 붙인다).
 * - 모든 상태는 하나의 잠금으로 지키고, 잠금 안에서는 입출력을 하지 않는다.
 * - 누가 먼저 거는가는 [dialRule]이다. **기본 규칙은 가정이다**(규격에 문장이 생기면 바꿀 곳이 [DialRule] 하나다).
 */
class LinkManager(
    private val deviceId: String,
    private val store: PairStore,
    private val state: LinkStateStore,
    private val requestIds: RequestIdCounter,
    private val localInfo: () -> DeviceInfo,
    private val connector: LinkConnector,
    private val listener: LinkListener = object : LinkListener {},
    private val clock: LinkClock = LinkClock.SYSTEM,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val pingPolicy: () -> PingPolicy = { PingPolicy.ACTIVE },
    private val timeouts: LinkTimeouts = LinkTimeouts(),
    private val dialRule: DialRule = DialRule.smallerIdFirst(),
    private val backoff: BackoffPolicy = BackoffPolicy(),
    private val workers: Executor = Executors.newCachedThreadPool { r -> Thread(r, "lb-link").apply { isDaemon = true } },
    /** 두 연결이 사실상 동시에 생겼다고 보는 시간(4.6-5 동시 연결 규칙). */
    private val duplicateWindowMs: Long = 10_000,
) {
    private class Ctl(var device: PairedDevice) {
        var endpoint: Endpoint? = null
        var session: LinkSession? = null
        val live = HashSet<LinkSession>() // 핸드셰이크 중이거나 연결된 모든 세션
        var dialing = false
        var failures = 0
        var nextAttemptAt = 0L
        var waitingSince: Long? = null
        var establishedAt = 0L
        var lastRid: ULong? = null
        var peerAppVersion: String? = null
        var pinFails = 0
        var rejectFails = 0
    }

    private val lock = Any()
    private val ctls = LinkedHashMap<String, Ctl>()
    private var running = false
    private var networkAvailable = true
    private var lastDiscoveryNeeded = false
    private var lastPurgeAt = 0L
    private var scheduler: ScheduledExecutorService? = null

    // ───────────────────────── 생명주기 ─────────────────────────

    /**
     * 시작한다. [autoTick]이 true면 0.5초마다 [tick]을 부르는 스레드를 만든다(시험은 false로 두고 직접 부른다).
     * 등록 목록을 저장소에서 읽는다.
     */
    fun start(autoTick: Boolean = true) {
        synchronized(lock) {
            if (running) return
            running = true
            reloadPeersLocked()
            val now = clock.nowMs()
            for (c in ctls.values) { c.waitingSince = now; c.nextAttemptAt = now }
        }
        if (autoTick) {
            scheduler = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "lb-link-tick").apply { isDaemon = true } }
                .also { it.scheduleWithFixedDelay({ runCatching { tick() } }, 0, 500, TimeUnit.MILLISECONDS) }
        }
        publish()
    }

    /** 끈다. 열린 연결은 BYE([byeReason], 예: `bg_off`·`user_quit`·`shutdown`)를 보내고 닫는다. 소켓·스레드를 모두 정리한다. */
    fun stop(byeReason: String? = "bg_off") {
        val toClose: List<LinkSession>
        synchronized(lock) {
            running = false
            toClose = ctls.values.flatMap { it.live }
            for (c in ctls.values) { c.session = null; c.dialing = false; c.endpoint = null }
        }
        scheduler?.shutdownNow(); scheduler = null
        for (s in toClose) s.close(byeReason)
        publish()
    }

    val isRunning: Boolean get() = synchronized(lock) { running }

    /** 등록 목록이 바뀌었다(기기 등록 완료 등). */
    fun refreshPeers() {
        synchronized(lock) { reloadPeersLocked() }
        publish()
    }

    private fun reloadPeersLocked() {
        val list = store.list()
        val ids = list.map { it.deviceId.lowercase() }.toSet()
        for (id in ctls.keys.toList()) if (id !in ids) {
            val c = ctls.remove(id)!!
            c.live.toList().forEach { s -> workers.execute { s.close(null) } }
        }
        val now = clock.nowMs()
        for (d in list) {
            val id = d.deviceId.lowercase()
            val c = ctls[id]
            if (c == null) ctls[id] = Ctl(d).also { it.waitingSince = now; it.nextAttemptAt = now } else c.device = d
        }
    }

    // ───────────────────────── 입력: 주소·네트워크 ─────────────────────────

    /**
     * 주소를 알게 됐다(mDNS 해석 결과). [idPrefix]는 TXT `id`(device_id 앞 8자), [fpPrefix]는 TXT `fp`(선택, 힌트일 뿐이라
     * 맞는 후보를 고르는 데만 쓰고 신뢰 판단은 TLS 지문 고정이 한다, 3.2). 등록된 기기와 맞지 않으면 무시한다.
     */
    fun onEndpoint(idPrefix: String, fpPrefix: String?, host: String, port: Int) {
        if (port !in 1..65535 || host.isBlank()) return
        var changed = false
        synchronized(lock) {
            if (!running) return
            val id = idPrefix.lowercase()
            if (id.length < 8) return
            val c = ctls.values.firstOrNull { c ->
                c.device.deviceId.lowercase().startsWith(id) &&
                    (fpPrefix.isNullOrEmpty() || c.device.fingerprintHex.startsWith(fpPrefix.lowercase()))
            } ?: return
            val ep = Endpoint(host, port)
            if (c.endpoint != ep) {
                c.endpoint = ep
                if (c.session == null) { c.nextAttemptAt = clock.nowMs(); if (c.waitingSince == null) c.waitingSince = clock.nowMs() }
                changed = true
            }
        }
        if (changed) { publish(); tick() }
    }

    /**
     * 네트워크가 바뀌었다(IP 변경·Wi-Fi 전환·끊김). 열린 연결은 모두 닫고(옛 소켓은 쓸 수 없다), 알던 주소는 버리고, 백오프를
     * 처음으로 되돌려 곧바로 다시 찾는다. 서비스 쪽에서 의미 있는 변화(네트워크 핸들·IP)만 골라 불러야 한다.
     */
    fun onNetworkChanged(available: Boolean) {
        val toClose: List<LinkSession>
        synchronized(lock) {
            networkAvailable = available
            toClose = ctls.values.flatMap { it.live }
            val now = clock.nowMs()
            for (c in ctls.values) {
                c.session = null; c.endpoint = null; c.failures = 0; c.nextAttemptAt = now; c.waitingSince = now
            }
        }
        for (s in toClose) workers.execute { s.close(null) }
        publish()
        if (available) tick()
    }

    // ───────────────────────── 주기 작업 ─────────────────────────

    /** 걸 차례가 된 기기에 건다. 짧게 끝난다(입출력은 작업 스레드에서). */
    fun tick() {
        val toDial = ArrayList<Triple<Ctl, Endpoint, PairedDevice>>()
        var purge = false
        synchronized(lock) {
            if (!running) return
            val now = clock.nowMs()
            if (now - lastPurgeAt > 3_600_000 || lastPurgeAt == 0L) { lastPurgeAt = now; purge = true }
            for (c in ctls.values) {
                val s = c.session
                if (s != null) {
                    // 30초 넘게 이어졌으면 안정된 연결로 보고 백오프를 처음으로 되돌린다.
                    if (c.failures > 0 && now - c.establishedAt >= STABLE_MS) c.failures = 0
                    continue
                }
                if (!networkAvailable) continue
                val ep = c.endpoint ?: continue
                if (c.dialing || c.live.isNotEmpty()) continue
                val since = c.waitingSince ?: now.also { c.waitingSince = it }
                if (now < c.nextAttemptAt) continue
                if (!dialRule.shouldDial(deviceId, c.device.deviceId, now - since)) continue
                c.dialing = true
                toDial += Triple(c, ep, c.device)
            }
        }
        if (purge) runCatching { state.purgeExpired(wallClock()) }
        for ((c, ep, dev) in toDial) workers.execute { dialOnce(c, ep, dev) }
        publish()
    }

    // ───────────────────────── 발신 ─────────────────────────

    private fun dialOnce(c: Ctl, ep: Endpoint, dev: PairedDevice) {
        val r = try {
            connector.connect(ep.host, ep.port, dev, timeouts.connectMs)
        } catch (e: Exception) {
            ConnectResult(null, ConnectFailure.OTHER)
        }
        val ch = r.channel
        if (ch == null) {
            synchronized(lock) {
                c.dialing = false
                failLocked(c, r.cause)
            }
            publish()
            return
        }
        val session: LinkSession
        synchronized(lock) {
            c.dialing = false
            if (!running || ctls[dev.deviceId.lowercase()] !== c) {
                runCatching { ch.close() }
                return
            }
            session = newSession(ch, c, dev, outgoing = true)
            c.live += session
        }
        publish()
        runSession(c, session)
    }

    private fun failLocked(c: Ctl, cause: ConnectFailure) {
        c.failures++
        c.nextAttemptAt = clock.nowMs() + backoff.delayMs(c.failures)
        when (cause) {
            ConnectFailure.PIN_MISMATCH -> { c.pinFails++; c.endpoint = null } // 그 주소의 기기는 상대가 아니다: 다시 찾을 때까지 걸지 않는다
            ConnectFailure.PEER_REJECTED -> c.rejectFails++
            else -> {}
        }
    }

    private fun newSession(ch: PairChannel, c: Ctl, dev: PairedDevice, outgoing: Boolean): LinkSession =
        LinkSession(
            channel = ch, localDeviceId = deviceId, peer = dev, outgoing = outgoing, requestIds = requestIds,
            localInfo = localInfo, clock = clock, policy = pingPolicy, timeouts = timeouts, hooks = hooks,
            initialPeerRid = c.lastRid,
        )

    /** 세션을 끝까지 돌리고 결과를 반영한다(호출 스레드를 쓴다). */
    private fun runSession(c: Ctl, s: LinkSession) {
        val end = try {
            s.run()
        } catch (e: Throwable) {
            LinkEnd(EndKind.IO, ErrorCode.ERR_INTERNAL, detail = e.javaClass.simpleName)
        }
        var removedName: String? = null
        synchronized(lock) {
            c.live -= s
            s.lastPeerRid?.let { r -> c.lastRid = r }
            val now = clock.nowMs()
            val wasCurrent = c.session === s
            if (wasCurrent) {
                c.session = null
                runCatching { state.recordConnected(c.device.deviceId, wallClock(), c.peerAppVersion) }
                if (now - c.establishedAt >= STABLE_MS) c.failures = 0 else c.failures++
                c.nextAttemptAt = now + if (c.failures == 0) 0 else backoff.delayMs(c.failures)
                c.waitingSince = now
            } else if (!s.isEstablished && ctls[c.device.deviceId.lowercase()] === c && s.outgoing && end.kind != EndKind.LOCAL_CLOSE) {
                // 핸드셰이크도 못 끝낸 발신 연결: 실패로 센다
                val rejected = end.kind == EndKind.IO && (end.detail ?: "").startsWith("SSL")
                failLocked(c, if (rejected) ConnectFailure.PEER_REJECTED else ConnectFailure.OTHER)
            }
            if (end.kind == EndKind.UNPAIRED_BY_PEER && end.unpair == ReceivedUnpair.REMOVED) {
                removedName = c.device.name
                ctls.remove(c.device.deviceId.lowercase())
                c.live.toList().forEach { o -> workers.execute { o.close(null) } }
            }
        }
        removedName?.let { listener.onRemovedByPeer(it) }
        publish()
        tick()
    }

    // ───────────────────────── 수신 ─────────────────────────

    /**
     * TLS 지문 고정을 통과한 들어오는 연결이다(블로킹: 연결이 끝날 때까지 호출 스레드를 쓴다). 등록된 기기면 평소 세션,
     * 해제해서 보류 중인 기기면 UNPAIR 전달 세션, 둘 다 아니면 닫는다.
     */
    fun onInbound(ch: PairChannel, peerFingerprintHex: String) {
        val fp = peerFingerprintHex.lowercase()
        val session: LinkSession
        var ctl: Ctl? = null
        var pending: PendingUnpair? = null
        synchronized(lock) {
            if (!running) { runCatching { ch.close() }; return }
            val c = ctls.values.firstOrNull { it.device.fingerprintHex == fp }
            if (c != null) {
                if (c.live.size >= MAX_LIVE_PER_PEER) { runCatching { ch.close() }; return }
                ctl = c
                session = newSession(ch, c, c.device, outgoing = false)
                c.live += session
            } else {
                pending = state.pendingUnpairs().firstOrNull { it.fingerprintHex == fp }
                if (pending == null) { runCatching { ch.close() }; return }
                session = LinkSession(
                    ch, deviceId, null, false, requestIds, localInfo, clock, pingPolicy, timeouts, hooks, delivery = pending,
                )
            }
        }
        if (ctl != null) {
            publish()
            runSession(ctl!!, session)
        } else {
            val end = session.run()
            if (end.kind == EndKind.UNPAIR_DELIVERED) runCatching { state.markUnpairDelivered(pending!!.unpairId) }
            publish()
        }
    }

    // ───────────────────────── 세션 알림 ─────────────────────────

    private val hooks = object : LinkSessionHooks {
        override fun onEstablished(session: LinkSession, info: DeviceInfo) {
            val dev = session.peer ?: return
            var old: LinkSession? = null
            var loser: LinkSession? = null
            synchronized(lock) {
                val c = ctls[dev.deviceId.lowercase()] ?: return
                val cur = c.session?.takeIf { it !== session }
                val now = clock.nowMs()
                if (cur != null) {
                    // 4.6.5: 새 연결 우선. 단 사실상 동시에 생긴 두 연결은 device_id가 작은 쪽이 건 것을 남긴다(둘 다 닫히는 것을 막는다).
                    val myLow = deviceId.lowercase() < dev.deviceId.lowercase()
                    val w = duplicateWinner(
                        now - cur.establishedAtMs, cur.outgoing == myLow, session.outgoing == myLow, duplicateWindowMs,
                    )
                    if (w == Winner.OLD) loser = session else old = cur
                } 
                if (loser == null) {
                    c.session = session
                    c.establishedAt = now
                    c.peerAppVersion = info.appVersion
                    c.pinFails = 0; c.rejectFails = 0
                    c.waitingSince = null
                    runCatching { state.recordConnected(dev.deviceId, wallClock(), info.appVersion) }
                }
            }
            old?.let { o -> workers.execute { o.close("replaced") } }
            loser?.let { l -> workers.execute { l.close("replaced") } }
            publish()
        }

        override fun onUnpair(session: LinkSession, msg: UnpairMsg): ReceivedUnpair {
            val dev = session.peer ?: return ReceivedUnpair.NOT_REGISTERED
            return state.applyReceivedUnpair(dev.deviceId, msg.unpairId, msg.keyEpoch, wallClock())
        }
    }

    // ───────────────────────── 해제 ─────────────────────────

    /**
     * 등록 기기를 지우고 상대에게 UNPAIR를 보낸다(4.7). 블로킹(상대가 연결돼 있으면 ACK까지 최대 [LinkTimeouts.unpairAckMs]).
     * 지운 즉시 이 기기는 상대의 어떤 요청도 받지 않는다. 상대가 오프라인이면 보류로 남기고(30일), 상대가 다시 연결해 오면
     * 첫 프레임으로 전달한다.
     */
    fun unpair(deviceIdToRemove: String): UnpairOutcome {
        val id = deviceIdToRemove.lowercase()
        val live: LinkSession?
        val pend: PendingUnpair
        val others: List<LinkSession>
        synchronized(lock) {
            if (ctls[id] == null && store.find(id) == null) return UnpairOutcome.NOT_REGISTERED
            pend = try {
                state.beginUnpair(id, UUID.randomUUID().toString(), wallClock()) ?: return UnpairOutcome.NOT_REGISTERED
            } catch (e: StoreException) {
                return UnpairOutcome.STORE_FAILED
            }
            val c = ctls.remove(id)
            live = c?.session?.takeIf { it.isEstablished }
            others = c?.live?.filter { it !== live } ?: emptyList()
        }
        publish()
        for (o in others) o.close(null)
        if (live == null) return UnpairOutcome.PENDING
        val acked = try {
            live.sendUnpair(UnpairMsg(pend.unpairId, pend.keyEpoch, "unpair")).get(timeouts.unpairAckMs + 1_000, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            false
        }
        live.close("unpair")
        if (acked) {
            runCatching { state.markUnpairDelivered(pend.unpairId) }
            publish()
            return UnpairOutcome.DELIVERED
        }
        return UnpairOutcome.PENDING
    }

    // ───────────────────────── 화면용 상태 ─────────────────────────

    fun snapshot(): LinkSnapshot {
        val pend = runCatching { state.pendingUnpairs() }.getOrDefault(emptyList())
        synchronized(lock) {
            val peers = ctls.values.map { viewLocked(it) }
            return LinkSnapshot(running, networkAvailable, peers, pend.map { PendingView(it.deviceId, it.name, it.createdMs) })
        }
    }

    private fun viewLocked(c: Ctl): PeerView {
        val st = when {
            !running -> LinkState.OFF
            c.session != null -> LinkState.CONNECTED
            c.dialing || c.live.isNotEmpty() -> LinkState.CONNECTING
            networkAvailable && c.endpoint != null && c.failures < CONNECTING_FAILURES -> LinkState.CONNECTING
            else -> LinkState.NOT_FOUND
        }
        val meta = runCatching { state.lastConnected(c.device.deviceId) }.getOrNull()
        val hint = when {
            c.pinFails >= AUTH_HINT_AFTER -> AuthHint.WRONG_IDENTITY
            c.rejectFails >= AUTH_HINT_AFTER -> AuthHint.PEER_REJECTS_US
            else -> AuthHint.NONE
        }
        return PeerView(
            c.device.deviceId, c.device.name, c.device.platform, st,
            if (st == LinkState.CONNECTED) wallClock() else meta?.lastConnectedMs,
            c.peerAppVersion ?: meta?.appVersion, hint,
        )
    }

    /** 변화를 알린다(잠금 밖). 탐색이 필요한지도 함께 판단한다. */
    private fun publish() {
        val snap = snapshot()
        val need: Boolean
        val changed: Boolean
        synchronized(lock) {
            need = running && networkAvailable && ctls.values.any { it.session == null }
            changed = need != lastDiscoveryNeeded
            lastDiscoveryNeeded = need
        }
        listener.onSnapshot(snap)
        if (changed) listener.onDiscoveryNeeded(need)
    }

    companion object {
        /** 이만큼 이어진 연결은 안정된 것으로 보고 백오프를 되돌린다. */
        const val STABLE_MS = 30_000L
        const val CONNECTING_FAILURES = 3
        const val AUTH_HINT_AFTER = 3
        const val MAX_LIVE_PER_PEER = 3

        /** 이 기기의 DEVICE_INFO를 만든다(연결마다 새 session_nonce). 아직 협상된 기능이 없어 `features`는 비어 있다. */
        fun deviceInfo(
            deviceId: String, name: String, platform: Platform, osVersion: String?, appVersion: String,
            random: SecureRandom = SecureRandom(),
        ): DeviceInfo = DeviceInfo(
            deviceId = deviceId, name = name, platform = platform, osVersion = osVersion, appVersion = appVersion,
            protoMin = 1, protoMax = 1,
            sessionNonce = Base64.getEncoder().encodeToString(ByteArray(16).also { random.nextBytes(it) }),
            features = emptyList(), maxParallelTransfers = 4, chunkSizeMax = Frame.MAX_CHUNK_DATA.toLong(),
            relayEnabled = false, mode = AppMode.ALL_DEVICES,
        )
    }
}
