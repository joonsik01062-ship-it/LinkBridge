package app.linkbridge.core.link

import app.linkbridge.core.AppMode
import app.linkbridge.core.DeviceInfo
import app.linkbridge.core.ErrorCode
import app.linkbridge.core.Frame
import app.linkbridge.core.Header
import app.linkbridge.core.MsgType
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

    /** mDNS 탐색을 처음부터 다시 시작해야 한다(주소를 버렸거나 인증서가 안 맞는 광고를 만났을 때). */
    fun onDiscoveryRestart() {}
}

/** 직접 연결로 받은 기능 프레임(PAGE_HANDOFF·ACK)을 넘겨받을 곳. 세션의 읽기 스레드에서 불린다: 오래 막지 말 것. */
fun interface LinkFrameHandler {
    fun onFrame(peerId: String, type: MsgType, header: Header, body: ByteArray)
}

/** 발신 연결을 만든다(블로킹). 시험에서는 가짜로 바꿔 끼운다. */
fun interface LinkConnector {
    fun connect(host: String, port: Int, peer: PairedDevice, timeoutMs: Int): ConnectResult
}

/** [channel]이 있으면 TLS 핸드셰이크·지문 고정·ALPN 통과. 없으면 [cause]에 이유. */
class ConnectResult(val channel: PairChannel?, val cause: ConnectFailure = ConnectFailure.OTHER)

enum class ConnectFailure { UNREACHABLE, TIMEOUT, PIN_MISMATCH, PEER_REJECTED, OTHER }

/** mDNS(또는 수동 입력)로 알아낸 상대 주소. */
data class Endpoint(val host: String, val port: Int) {
    override fun toString() = if (host.contains(':')) "[$host]:$port" else "$host:$port"
    val isV4: Boolean get() = !host.contains(':')

    companion object {
        /** `host:port` 또는 `[v6]:port`. 형식이 틀리면 null. */
        fun parse(s: String?): Endpoint? {
            if (s.isNullOrBlank()) return null
            val i = s.lastIndexOf(':')
            if (i <= 0) return null
            val host = s.substring(0, i).removePrefix("[").removeSuffix("]")
            val port = s.substring(i + 1).toIntOrNull() ?: return null
            return if (port in 1..65535 && host.isNotBlank()) Endpoint(host, port) else null
        }
    }
}

/**
 * 상시 연결 관리자(규격 3.3, 4.6, 4.7, 11.1, 11.5). 등록된 기기마다 연결 상태 기계를 두고, 주소를 알게 되면 자동으로 걸고,
 * 끊기면 지수 백오프로 다시 걸고, 들어오는 연결을 받고, 해제(UNPAIR)를 보내고 받는다.
 *
 * - 순수 JVM 코드다. 시간은 [clock](단조)과 [wallClock](보류 기록·"마지막 연결")으로만 읽고, 소켓은 [connector]와
 *   [onInbound]로만 만난다. [tick]을 주기적으로 불러 주면 움직인다([start]가 스케줄러를 붙인다).
 * - 모든 상태는 하나의 잠금으로 지키고, 잠금 안에서는 입출력을 하지 않는다.
 * - 누가 먼저 거는가는 [dialRule]이다(규격 3.3 확정: device_id 16바이트 사전식으로 작은 쪽이 먼저, 큰 쪽은 10초 뒤 예비).
 *   보류 UNPAIR 전달에는 이 규칙을 쓰지 않고 양쪽 모두 즉시 건다(4.7-10).
 * - 상대 주소는 **후보 목록**(최대 [MAX_CANDIDATES]개, IPv4 우선, 마지막으로 성공한 주소 우선)이다. 한 번 걸 때 후보를 차례로
 *   시도하고, 지문이 안 맞는 후보(위조·다른 기기 광고)는 버리고 다음 후보로 간다.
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
    /** 참이면 상대를 새로 발견했을 때 [dialRule]의 유예를 건너뛰고 한 번 바로 건다(동시에 걸리면 4.6-5 규칙이 하나만 남긴다). */
    private val eagerOnDiscovery: Boolean = false,
) {
    private class Ctl(var device: PairedDevice) {
        val cands = ArrayList<Endpoint>()
        var lastGood: Endpoint? = null
        var session: LinkSession? = null
        val live = HashSet<LinkSession>() // 핸드셰이크 중이거나 연결된 모든 세션
        var dialing = false
        var userReconnect = false // [다시 연결]을 눌렀다: 이번 끊김은 백오프 없이 바로 다시 건다
        var failures = 0
        var eager = false // 다음 한 번은 [dialRule]을 묻지 않고 건다
        var discoveryEagerSpent = false // 발견으로 바로 거는 것은 한 번만(연결이 성립하거나 네트워크가 바뀌면 다시)
        var nextAttemptAt = 0L
        var waitingSince: Long? = null
        var establishedAt = 0L
        var establishedWall = 0L
        var lastRid: ULong? = null
        var peerAppVersion: String? = null
        var pinFails = 0
        var rejectFails = 0
        var peerEnd = PeerEndReason.NONE

        /** 후보를 넣는다: 마지막 성공 주소 -> IPv4 -> 새것 순, 최대 [MAX_CANDIDATES]개. 바뀌었으면 true. */
        fun addCandidate(ep: Endpoint): Boolean {
            if (cands.contains(ep)) return false
            cands.add(0, ep)
            sortCands()
            while (cands.size > MAX_CANDIDATES) cands.removeAt(cands.size - 1)
            return true
        }

        fun sortCands() {
            val good = lastGood
            val sorted = cands.withIndex().sortedWith(
                compareBy<IndexedValue<Endpoint>>({ if (it.value == good) 0 else 1 }, { if (it.value.isV4) 0 else 1 }, { it.index }),
            ).map { it.value }
            cands.clear(); cands.addAll(sorted)
        }
    }

    /** 해제를 보냈지만 아직 ACK를 못 받은 기기에 이쪽이 직접 걸기 위한 상태(4.7-10). */
    private class PCtl(val p: PendingUnpair) {
        val cands = ArrayList<Endpoint>()
        var dialing = false
        var live: LinkSession? = null
        var failures = 0
        var nextAttemptAt = 0L
    }

    /** 기능 프레임(PAGE_HANDOFF·ACK)을 받을 곳. 없으면 세션이 5003으로 답하거나 버린다. 읽기 스레드에서 불린다. */
    @Volatile var frameHandler: LinkFrameHandler? = null

    private val lock = Any()
    private val ctls = LinkedHashMap<String, Ctl>()
    private val pendings = LinkedHashMap<String, PCtl>() // unpair_id -> 보류
    @Volatile private var running = false
    private var networkAvailable = true
    private var lastDiscoveryNeeded = false
    private var lastPurgeAt = 0L
    private var lastPublished: LinkSnapshot? = null
    @Volatile private var scheduler: ScheduledExecutorService? = null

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

    /**
     * 끈다. 열린 연결은 BYE([byeReason], 예: `bg_off`·`user_quit`·`shutdown`)를 보내고 닫는다. 소켓·스레드를 모두 정리한다.
     * **블로킹이다**(BYE 쓰기, 연결마다 최대 약 0.2초): 메인 스레드에서 부르지 말 것. 한 연결에서 예외가 나도 나머지를 계속 닫는다.
     */
    fun stop(byeReason: String? = "bg_off") {
        val toClose: List<LinkSession>
        synchronized(lock) {
            running = false
            toClose = ctls.values.flatMap { it.live } + pendings.values.mapNotNull { it.live }
            for (c in ctls.values) { c.session = null; c.dialing = false; c.cands.clear() }
            for (p in pendings.values) { p.dialing = false; p.live = null }
        }
        scheduler?.shutdownNow(); scheduler = null
        for (s in toClose) runCatching { s.close(byeReason) }
        publish()
    }

    val isRunning: Boolean get() = running

    /** 등록 목록이 바뀌었다(기기 등록 완료 등). 새 기기를 곧바로 찾도록 탐색도 다시 시작한다. */
    fun refreshPeers() {
        synchronized(lock) { reloadPeersLocked() }
        publish()
        if (running) listener.onDiscoveryRestart()
        tick()
    }

    /**
     * 방금 등록한 기기의 주소(등록 직전에 접속한 host:port)를 후보로 넣는다. mDNS를 기다리지 않고 곧바로 걸 수 있다.
     * 포트는 페어링 포트일 수 있어 `lb/1` 포트와 다를 수 있으나, 실패하면 버려지고 mDNS 결과가 채운다.
     */
    fun hintAddress(peerDeviceId: String, host: String, port: Int): Boolean {
        if (port !in 1..65535 || host.isBlank()) return false
        var changed = false
        synchronized(lock) {
            val c = ctls[peerDeviceId.lowercase()] ?: return false // 아직 목록에 없다(refreshPeers 뒤에 다시)
            changed = c.addCandidate(Endpoint(host, port))
            if (changed && c.session == null) c.nextAttemptAt = clock.nowMs()
        }
        if (changed) { publish(); tick() }
        return true
    }

    /**
     * "지금 연결" 요청(깨우기): 이 기기의 백오프를 처음으로 돌리고 곧바로 한 번 건다. 이미 연결·거는 중이면 아무것도 하지 않는다.
     * 사용자가 [연결]을 눌렀을 때만 부른다(자동 반복에 쓰지 않는다).
     */
    fun retryNow(peerDeviceId: String) {
        synchronized(lock) {
            val c = ctls[peerDeviceId.lowercase()] ?: return
            if (c.session != null || c.dialing) return
            c.failures = 0; c.nextAttemptAt = clock.nowMs(); c.waitingSince = clock.nowMs()
        }
        tick()
    }

    /**
     * 사용자가 앱을 열었다: 연결이 없는 기기마다 누가 먼저 거는지와 상관없이 백오프 없이 **한 번** 바로 건다.
     * 주소를 아직 모르면 알게 되는 즉시 건다.
     */
    fun connectNowOnce() {
        synchronized(lock) {
            val now = clock.nowMs()
            for (c in ctls.values) {
                if (c.session != null || c.dialing || c.live.isNotEmpty()) continue
                c.failures = 0; c.nextAttemptAt = now; c.eager = true
            }
        }
        tick()
    }

    /**
     * [다시 연결]: 지금 열린 연결을 닫고(BYE) 백오프 없이 바로 다시 건다. 사용자가 눌렀을 때만 부른다. 연결이 없으면 [retryNow]와 같다.
     * (노트북 쪽 허용 스위치를 켠 뒤 폰이 새 허용 상태를 다시 받아야 할 때 쓴다.)
     */
    fun reconnectNow(peerDeviceId: String) {
        val toClose: List<LinkSession>
        synchronized(lock) {
            val c = ctls[peerDeviceId.lowercase()] ?: return
            toClose = c.live.toList()
            if (toClose.isNotEmpty()) c.userReconnect = true
            c.failures = 0; c.nextAttemptAt = clock.nowMs(); c.waitingSince = clock.nowMs()
        }
        toClose.forEach { s -> workers.execute { s.close(null) } }
        tick()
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
            if (c == null) {
                val nc = Ctl(d).also { it.waitingSince = now; it.nextAttemptAt = now }
                // 규격 3.3: 저장된 마지막 주소로 직접 시도하는 것은 보조 수단이다.
                runCatching { state.lastConnected(d.deviceId)?.lastAddr }.getOrNull()?.let { a -> Endpoint.parse(a)?.let { e -> nc.lastGood = e; nc.addCandidate(e) } }
                ctls[id] = nc
            } else c.device = d
        }
        // 보류 UNPAIR 목록도 맞춘다.
        val pend = runCatching { state.pendingUnpairs() }.getOrDefault(emptyList())
        val pids = pend.map { it.unpairId }.toSet()
        pendings.keys.retainAll(pids)
        for (u in pend) if (u.unpairId !in pendings) {
            pendings[u.unpairId] = PCtl(u).also { pc -> pc.nextAttemptAt = now; Endpoint.parse(u.lastAddr)?.let { e -> pc.cands.add(e) } }
        }
    }

    // ───────────────────────── 입력: 주소·네트워크 ─────────────────────────

    /**
     * 주소를 알게 됐다(mDNS 해석 결과). [idPrefix]는 TXT `id`(device_id 앞 8자), [fpPrefix]는 TXT `fp`(선택, 힌트일 뿐이라
     * 맞는 후보를 고르는 데만 쓰고 신뢰 판단은 TLS 지문 고정이 한다, 3.2). 등록된 기기(또는 UNPAIR 보류 중인 기기)와 맞지 않으면 무시한다.
     */
    fun onEndpoint(idPrefix: String, fpPrefix: String?, host: String, port: Int) {
        if (port !in 1..65535 || host.isBlank()) return
        var changed = false
        synchronized(lock) {
            if (!running) return
            val id = idPrefix.lowercase()
            if (id.length < 8) return
            val fp = fpPrefix?.lowercase()
            val ep = Endpoint(host, port)
            val c = ctls.values.firstOrNull { c ->
                c.device.deviceId.lowercase().startsWith(id) && (fp.isNullOrEmpty() || c.device.fingerprintHex.startsWith(fp))
            }
            if (c != null) {
                if (c.addCandidate(ep)) {
                    if (c.session == null) {
                        c.nextAttemptAt = clock.nowMs(); if (c.waitingSince == null) c.waitingSince = clock.nowMs()
                        if (eagerOnDiscovery && !c.discoveryEagerSpent) { c.eager = true; c.discoveryEagerSpent = true }
                    }
                    changed = true
                }
            }
            for (pc in pendings.values) {
                if (pc.p.deviceId.startsWith(id) && (fp.isNullOrEmpty() || pc.p.fingerprintHex.startsWith(fp)) && !pc.cands.contains(ep)) {
                    pc.cands.add(0, ep); while (pc.cands.size > MAX_CANDIDATES) pc.cands.removeAt(pc.cands.size - 1)
                    pc.nextAttemptAt = clock.nowMs()
                    changed = true
                }
            }
        }
        if (changed) { publish(); tick() }
    }

    /**
     * 네트워크가 바뀌었다(IP 변경·Wi-Fi 전환·끊김). 열린 연결은 모두 닫고(옛 소켓은 쓸 수 없다), 알던 주소는 버리고, 백오프를
     * 처음으로 되돌려 곧바로 다시 찾는다. mDNS 탐색도 처음부터 다시 시작시킨다. 서비스 쪽에서 의미 있는 변화(네트워크 핸들·IP)만
     * 골라 불러야 한다(첫 평가는 변화가 아니다).
     */
    fun onNetworkChanged(available: Boolean) {
        val toClose: List<LinkSession>
        synchronized(lock) {
            networkAvailable = available
            toClose = ctls.values.flatMap { it.live } + pendings.values.mapNotNull { it.live }
            val now = clock.nowMs()
            for (c in ctls.values) {
                c.session = null; c.cands.clear(); c.lastGood = null; c.failures = 0; c.discoveryEagerSpent = false; c.nextAttemptAt = now; c.waitingSince = now
            }
            for (p in pendings.values) { p.cands.clear(); p.live = null; p.failures = 0; p.nextAttemptAt = now }
        }
        for (s in toClose) workers.execute { s.close(null) }
        publish()
        if (available) {
            listener.onDiscoveryRestart()
            tick()
        }
    }

    // ───────────────────────── 주기 작업 ─────────────────────────

    /** 걸 차례가 된 기기에 건다. 짧게 끝난다(입출력은 작업 스레드에서). 쓰기가 막힌 연결도 여기서 닫는다(워치독). */
    fun tick() {
        class Job(val c: Ctl?, val pc: PCtl?, val eps: List<Endpoint>, val dev: PairedDevice)
        val jobs = ArrayList<Job>()
        val sessions = ArrayList<LinkSession>()
        var purge = false
        synchronized(lock) {
            if (!running) return
            val now = clock.nowMs()
            if (now - lastPurgeAt > 3_600_000 || lastPurgeAt == 0L) { lastPurgeAt = now; purge = true }
            for (c in ctls.values) {
                sessions += c.live
                val s = c.session
                if (s != null) {
                    // 30초 넘게 이어졌으면 안정된 연결로 보고 백오프를 처음으로 되돌린다.
                    if (c.failures > 0 && now - c.establishedAt >= STABLE_MS) c.failures = 0
                    continue
                }
                if (!networkAvailable) continue
                if (c.cands.isEmpty()) continue
                if (c.dialing || c.live.isNotEmpty()) continue
                val since = c.waitingSince ?: now.also { c.waitingSince = it }
                if (now < c.nextAttemptAt) continue
                if (!c.eager && !dialRule.shouldDial(deviceId, c.device.deviceId, now - since)) continue
                c.eager = false
                c.dialing = true
                jobs += Job(c, null, c.cands.toList(), c.device)
            }
            // 보류 UNPAIR는 누가 먼저 거는가와 상관없이 주소를 알면 바로 건다(4.7-10).
            for (pc in pendings.values) {
                pc.live?.let { sessions += it }
                if (!networkAvailable || pc.dialing || pc.live != null || pc.cands.isEmpty() || now < pc.nextAttemptAt) continue
                pc.dialing = true
                val p = pc.p
                jobs += Job(null, pc, pc.cands.toList(), PairedDevice(p.deviceId, p.name, p.platform, p.spki, 0, p.keyEpoch))
            }
        }
        for (s in sessions) runCatching { s.closeIfWriteStuck(timeouts.writeMs) }
        if (purge) runCatching { state.purgeExpired(wallClock()) }
        for (j in jobs) workers.execute { if (j.c != null) dialOnce(j.c, j.eps, j.dev) else dialPending(j.pc!!, j.eps, j.dev) }
        publish()
    }

    // ───────────────────────── 발신 ─────────────────────────

    /** 후보를 차례로 시도한다. 지문이 안 맞는 후보는 버리고 다음으로 간다(위조·다른 기기 광고). */
    private fun tryConnect(eps: List<Endpoint>, dev: PairedDevice, stillWanted: () -> Boolean): Triple<ConnectResult?, Endpoint?, Pair<List<Endpoint>, ConnectFailure>> {
        val bad = ArrayList<Endpoint>()
        var cause = ConnectFailure.OTHER
        for (ep in eps) {
            if (!stillWanted()) break
            val r = try {
                connector.connect(ep.host, ep.port, dev, timeouts.connectMs)
            } catch (e: Exception) {
                ConnectResult(null, ConnectFailure.OTHER)
            }
            if (r.channel != null) return Triple(r, ep, bad to cause)
            cause = r.cause
            if (r.cause == ConnectFailure.PIN_MISMATCH) bad += ep
        }
        // 모든 후보가 지문 불일치일 때만 PIN_MISMATCH로 본다(하나라도 다른 이유로 실패했으면 그쪽).
        val allPin = eps.isNotEmpty() && bad.size == eps.size
        return Triple(null, null, bad to (if (allPin) ConnectFailure.PIN_MISMATCH else if (cause == ConnectFailure.PIN_MISMATCH) ConnectFailure.OTHER else cause))
    }

    private fun dialOnce(c: Ctl, eps: List<Endpoint>, dev: PairedDevice) {
        val key = dev.deviceId.lowercase()
        val (r, used, fail) = try {
            tryConnect(eps, dev) { running && ctls[key] === c }
        } catch (e: Throwable) {
            synchronized(lock) { c.dialing = false }
            throw e
        }
        val ch = r?.channel
        if (ch == null) {
            var restart = false
            synchronized(lock) {
                c.dialing = false
                c.cands.removeAll(fail.first.toSet())
                failLocked(c, fail.second)
                restart = fail.second == ConnectFailure.PIN_MISMATCH
            }
            publish()
            if (restart && running) listener.onDiscoveryRestart() // 옛/위조 주소를 버렸다: 새 광고를 다시 받는다
            return
        }
        val session: LinkSession
        synchronized(lock) {
            c.dialing = false
            if (!running || ctls[key] !== c) {
                runCatching { ch.close() }
                return
            }
            c.lastGood = used
            c.sortCands()
            session = newSession(ch, c, dev, outgoing = true)
            c.live += session
        }
        try {
            publish()
        } catch (t: Throwable) {
            synchronized(lock) { c.live -= session }
            runCatching { ch.close() }
            throw t
        }
        runSession(c, session)
    }

    private fun dialPending(pc: PCtl, eps: List<Endpoint>, dev: PairedDevice) {
        val (r, _, fail) = try {
            tryConnect(eps, dev) { running && pendings[pc.p.unpairId] === pc }
        } catch (e: Throwable) {
            synchronized(lock) { pc.dialing = false }
            throw e
        }
        val ch = r?.channel
        if (ch == null) {
            synchronized(lock) {
                pc.dialing = false
                pc.cands.removeAll(fail.first.toSet())
                pc.failures++
                pc.nextAttemptAt = clock.nowMs() + backoff.delayMs(pc.failures)
            }
            return
        }
        val session = LinkSession(
            ch, deviceId, null, true, requestIds, localInfo, clock, pingPolicy, timeouts, hooks, delivery = pc.p,
        )
        synchronized(lock) {
            pc.dialing = false
            if (!running || pendings[pc.p.unpairId] !== pc) { runCatching { ch.close() }; return }
            pc.live = session
        }
        val end = try { session.run() } catch (t: Throwable) { LinkEnd(EndKind.IO, ErrorCode.ERR_INTERNAL, detail = t.javaClass.simpleName) }
        finishDelivery(pc, session, end)
    }

    private fun finishDelivery(pc: PCtl, session: LinkSession, end: LinkEnd) {
        synchronized(lock) {
            if (pc.live === session) pc.live = null
            if (end.kind == EndKind.UNPAIR_DELIVERED) {
                pendings.remove(pc.p.unpairId)
            } else {
                pc.failures++
                pc.nextAttemptAt = clock.nowMs() + backoff.delayMs(pc.failures)
            }
        }
        if (end.kind == EndKind.UNPAIR_DELIVERED) runCatching { state.markUnpairDelivered(pc.p.unpairId) }
        publish()
    }

    private fun failLocked(c: Ctl, cause: ConnectFailure) {
        c.failures++
        c.nextAttemptAt = clock.nowMs() + backoff.delayMs(c.failures)
        when (cause) {
            ConnectFailure.PIN_MISMATCH -> c.pinFails++ // 그 주소들의 기기는 상대가 아니다: 후보를 버렸고 새 광고를 기다린다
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

    /** 세션을 끝까지 돌리고 결과를 반영한다(호출 스레드를 쓴다). 어떤 예외가 나도 live 등록은 반드시 지운다. */
    private fun runSession(c: Ctl, s: LinkSession) {
        val end = try {
            s.run()
        } catch (e: Throwable) {
            LinkEnd(EndKind.IO, ErrorCode.ERR_INTERNAL, detail = e.javaClass.simpleName)
        }
        var removedName: String? = null
        try {
            synchronized(lock) {
                c.live -= s
                // request_id 하한은 줄어들지 않는다(교차 연결에서 늦게 끝난 연결이 하한을 낮추지 않게 max).
                s.lastPeerRid?.let { r -> c.lastRid = maxOf(c.lastRid ?: 0uL, r) }
                val now = clock.nowMs()
                val wasCurrent = c.session === s
                if (wasCurrent) {
                    c.session = null
                    runCatching { state.recordConnected(c.device.deviceId, wallClock(), c.peerAppVersion, c.lastGood?.toString()) }
                    if (now - c.establishedAt >= STABLE_MS) c.failures = 0 else c.failures++
                    if (c.userReconnect) { c.userReconnect = false; c.failures = 0 }
                    c.nextAttemptAt = now + if (c.failures == 0) 0 else backoff.delayMs(c.failures)
                    c.waitingSince = now
                } else if (!s.isEstablished && ctls[c.device.deviceId.lowercase()] === c && s.outgoing && end.kind != EndKind.LOCAL_CLOSE) {
                    // 핸드셰이크도 못 끝낸 발신 연결: 실패로 센다
                    val rejected = end.kind == EndKind.IO && (end.detail ?: "").startsWith("SSL")
                    failLocked(c, if (rejected) ConnectFailure.PEER_REJECTED else ConnectFailure.OTHER)
                }
                if (end.kind == EndKind.PEER_BYE && (wasCurrent || c.session == null)) c.peerEnd = byeReasonKind(end.peerReason)
                if (end.kind == EndKind.PEER_ERROR && (end.code == ErrorCode.ERR_NOT_PAIRED || end.code == ErrorCode.ERR_AUTH_FAILED)) {
                    // 상대가 "이 폰을 모른다/확인 못 한다"고 답했다: 반복을 기다리지 않고 바로 안내한다.
                    c.rejectFails = maxOf(c.rejectFails + 1, AUTH_HINT_AFTER)
                }
                if (end.kind == EndKind.UNPAIRED_BY_PEER && end.unpair == ReceivedUnpair.REMOVED) {
                    removedName = c.device.name
                    // 그 사이 다시 등록됐으면 그 자리는 새 기록이다: 이 연결이 속한 옛 기록일 때만 지운다.
                    ctls[c.device.deviceId.lowercase()]?.let { if (it === c) ctls.remove(c.device.deviceId.lowercase()) }
                    c.live.toList().forEach { o -> workers.execute { o.close(null) } }
                }
            }
        } finally {
            removedName?.let { listener.onRemovedByPeer(it) }
            publish()
            tick()
        }
    }

    // ───────────────────────── 수신 ─────────────────────────

    /**
     * TLS 지문 고정을 통과한 들어오는 연결이다(블로킹: 연결이 끝날 때까지 호출 스레드를 쓴다). 등록된 기기면 평소 세션,
     * 해제해서 보류 중인 기기면 UNPAIR 전달 세션, 상대의 UNPAIR를 받아 지운 기기(ACK 전용 기록)면 ACK 전용 세션, 아니면 닫는다.
     */
    fun onInbound(ch: PairChannel, peerFingerprintHex: String) {
        val fp = peerFingerprintHex.lowercase()
        val session: LinkSession
        var ctl: Ctl? = null
        var pending: PendingUnpair? = null
        var pctl: PCtl? = null
        synchronized(lock) {
            if (!running) { runCatching { ch.close() }; return }
            val c = ctls.values.firstOrNull { it.device.fingerprintHex == fp }
            if (c != null) {
                if (c.live.size >= MAX_LIVE_PER_PEER) { runCatching { ch.close() }; return }
                ctl = c
                session = newSession(ch, c, c.device, outgoing = false)
                c.live += session
            } else {
                val pc = pendings.values.firstOrNull { it.p.fingerprintHex == fp }
                if (pc != null) {
                    pending = pc.p
                    pctl = pc
                    session = LinkSession(
                        ch, deviceId, null, false, requestIds, localInfo, clock, pingPolicy, timeouts, hooks, delivery = pc.p,
                    )
                    pc.live = pc.live ?: session
                } else {
                    val ao = runCatching { state.ackOnlyPeers() }.getOrDefault(emptyList()).firstOrNull { it.fingerprintHex == fp }
                    if (ao == null) { runCatching { ch.close() }; return }
                    session = LinkSession(
                        ch, deviceId, null, false, requestIds, localInfo, clock, pingPolicy, timeouts, hooks, ackOnly = ao,
                    )
                }
            }
        }
        if (ctl != null) {
            try {
                publish()
            } catch (t: Throwable) {
                synchronized(lock) { ctl!!.live -= session }
                runCatching { ch.close() }
                throw t
            }
            runSession(ctl!!, session)
        } else {
            val end = try { session.run() } catch (t: Throwable) { LinkEnd(EndKind.IO, ErrorCode.ERR_INTERNAL, detail = t.javaClass.simpleName) }
            if (pctl != null) finishDelivery(pctl!!, session, end) else publish()
        }
    }

    // ───────────────────────── 기능 프레임 보내기 ─────────────────────────

    /** [deviceId]와 DEVICE_INFO 교환이 끝난 직접 연결이 있는가. */
    fun isDirectConnected(deviceId: String): Boolean = synchronized(lock) { ctls[deviceId.lowercase()]?.session?.isEstablished == true }

    /** 직접 연결된 상대의 DEVICE_INFO(없으면 null). 협상된 기능을 보는 데 쓴다. */
    fun peerInfo(deviceId: String): DeviceInfo? = synchronized(lock) { ctls[deviceId.lowercase()]?.session?.peerInfo }

    /**
     * 직접 연결로 기능 프레임([LinkFrames.OUT])을 보낸다. 연결이 없거나 쓰기가 실패하면 false. 호출 스레드에서 쓰고(막히면 쓰기 워치독이
     * 30초 안에 연결을 닫는다) 메인 스레드에서는 부르지 말 것.
     */
    fun sendFrame(deviceId: String, type: MsgType, body: ByteArray, response: Boolean = false): Boolean {
        val s = synchronized(lock) { ctls[deviceId.lowercase()]?.session } ?: return false
        return s.sendFrame(type, body, response) != null
    }

    // ───────────────────────── 세션 알림 ─────────────────────────

    private val hooks = object : LinkSessionHooks {
        override fun onPeerInfoUpdated(session: LinkSession, info: DeviceInfo) {
            // 현재 연결의 기능 목록이 바뀌었다: 스냅샷의 `featuresRev`가 달라져 화면이 다시 그려진다.
            publish()
        }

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
                    val myLow = idLess(deviceId, dev.deviceId)
                    val w = duplicateWinner(
                        now - cur.establishedAtMs, cur.outgoing == myLow, session.outgoing == myLow, duplicateWindowMs,
                    )
                    if (w == Winner.OLD) loser = session else old = cur
                }
                if (loser == null) {
                    c.session = session
                    c.eager = false; c.discoveryEagerSpent = false
                    c.establishedAt = now
                    c.establishedWall = wallClock()
                    c.peerAppVersion = info.appVersion
                    c.pinFails = 0; c.rejectFails = 0
                    c.peerEnd = PeerEndReason.NONE
                    c.waitingSince = null
                    val addr = if (session.outgoing) c.lastGood?.toString() else null
                    runCatching { state.recordConnected(dev.deviceId, c.establishedWall, info.appVersion, addr) }
                }
            }
            // 규격 4.6-5: 중복 연결 정리 BYE 사유는 "duplicate".
            old?.let { o -> workers.execute { o.close("duplicate") } }
            loser?.let { l -> workers.execute { l.close("duplicate") } }
            publish()
        }

        override fun onFrame(session: LinkSession, type: MsgType, header: Header, payload: ByteArray): Boolean {
            val dev = session.peer ?: return false
            val h = frameHandler ?: return false
            h.onFrame(dev.deviceId.lowercase(), type, header, payload)
            return true
        }

        override fun onUnpair(session: LinkSession, msg: UnpairMsg): ReceivedUnpair {
            val dev = session.peer ?: return ReceivedUnpair.NOT_REGISTERED
            // 저장소에서 지우는 것과 기록을 떼는 것을 한 번에 한다. 나눠 하면 그 틈에 다시 등록한 기기가 옛 기록을 이어 써서,
            // 옛 연결이 정리될 때 새 연결까지 닫힌다.
            return synchronized(lock) {
                val v = state.applyReceivedUnpair(dev.deviceId, msg.unpairId, msg.keyEpoch, wallClock())
                if (v == ReceivedUnpair.REMOVED) ctls.remove(dev.deviceId.lowercase())
                v
            }
        }
    }

    // ───────────────────────── 해제 ─────────────────────────

    /**
     * 등록 기기를 지우고 상대에게 UNPAIR를 보낸다(4.7). 블로킹(상대가 연결돼 있으면 ACK까지 최대 [LinkTimeouts.unpairAckMs]).
     * 지운 즉시 이 기기는 상대의 어떤 요청도 받지 않는다. 상대가 오프라인이면 보류로 남기고(30일, 마지막 주소와 함께), 이쪽이
     * 주소를 알면 직접 걸어 전달하고, 상대가 먼저 연결해 오면 그 첫 프레임으로 전달한다(4.7-10).
     */
    fun unpair(deviceIdToRemove: String): UnpairOutcome {
        val id = deviceIdToRemove.lowercase()
        val live: LinkSession?
        val pend: PendingUnpair
        val others: List<LinkSession>
        synchronized(lock) {
            if (ctls[id] == null && store.find(id) == null) return UnpairOutcome.NOT_REGISTERED
            val known = ctls[id]
            val addr = (known?.lastGood ?: known?.cands?.firstOrNull())?.toString()
            pend = try {
                state.beginUnpair(id, UUID.randomUUID().toString(), wallClock(), addr) ?: return UnpairOutcome.NOT_REGISTERED
            } catch (e: StoreException) {
                return UnpairOutcome.STORE_FAILED
            }
            val c = ctls.remove(id)
            live = c?.session?.takeIf { it.isEstablished }
            others = c?.live?.filter { it !== live } ?: emptyList()
            if (running) pendings[pend.unpairId] = PCtl(pend).also { pc ->
                pc.nextAttemptAt = clock.nowMs()
                c?.cands?.let { pc.cands.addAll(it) }
            }
        }
        publish()
        for (o in others) o.close(null)
        if (live == null) {
            tick() // 주소를 알면 곧바로 직접 걸어 전달한다
            return UnpairOutcome.PENDING
        }
        val acked = try {
            live.sendUnpair(UnpairMsg(pend.unpairId, pend.keyEpoch, "unpair")).get(timeouts.unpairAckMs + 1_000, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            false
        }
        live.close("unpair")
        if (acked) {
            runCatching { state.markUnpairDelivered(pend.unpairId) }
            synchronized(lock) { pendings.remove(pend.unpairId) }
            publish()
            return UnpairOutcome.DELIVERED
        }
        tick()
        return UnpairOutcome.PENDING
    }

    // ───────────────────────── 화면용 상태 ─────────────────────────

    fun snapshot(): LinkSnapshot {
        val pendStored = if (running) null else runCatching { state.pendingUnpairs() }.getOrDefault(emptyList())
        synchronized(lock) {
            val peers = ctls.values.map { viewLocked(it) }
            val pend = pendStored?.map { PendingView(it.deviceId, it.name, it.createdMs) }
                ?: pendings.values.map { PendingView(it.p.deviceId, it.p.name, it.p.createdMs) }
            return LinkSnapshot(running, networkAvailable, peers, pend)
        }
    }

    private fun viewLocked(c: Ctl): PeerView {
        val st = when {
            !running -> LinkState.OFF
            c.session != null -> LinkState.CONNECTED
            c.dialing || c.live.isNotEmpty() -> LinkState.CONNECTING
            networkAvailable && c.cands.isNotEmpty() && c.failures < CONNECTING_FAILURES -> LinkState.CONNECTING
            else -> LinkState.NOT_FOUND
        }
        val meta = runCatching { state.lastConnected(c.device.deviceId) }.getOrNull()
        val hint = when {
            c.rejectFails >= AUTH_HINT_AFTER -> AuthHint.PEER_REJECTS_US
            c.pinFails >= AUTH_HINT_AFTER -> AuthHint.WRONG_IDENTITY
            else -> AuthHint.NONE
        }
        // 연결 중에는 연결이 성립한 시각으로 고정한다(스냅샷이 매번 바뀌어 화면이 흔들리지 않게).
        val connected = st == LinkState.CONNECTED
        return PeerView(
            c.device.deviceId, c.device.name, c.device.platform, st,
            if (connected) c.establishedWall else meta?.lastConnectedMs,
            c.peerAppVersion ?: meta?.appVersion, hint,
            connectedSinceMs = if (connected) c.establishedWall else null,
            peerEndReason = if (connected) PeerEndReason.NONE else c.peerEnd,
            featuresRev = if (connected) (c.session?.peerInfo?.features?.hashCode() ?: 0) else 0,
        )
    }

    /** 변화를 알린다(잠금 밖). 같은 내용이면 화면에 다시 알리지 않는다. 탐색이 필요한지도 함께 판단한다. */
    private fun publish() {
        val snap = snapshot()
        val need: Boolean
        val changed: Boolean
        val same: Boolean
        synchronized(lock) {
            need = running && networkAvailable && ctls.values.any { it.session == null }
            changed = need != lastDiscoveryNeeded
            lastDiscoveryNeeded = need
            same = snap == lastPublished
            lastPublished = snap
        }
        if (!same) listener.onSnapshot(snap)
        if (changed) listener.onDiscoveryNeeded(need)
    }

    companion object {
        /** 이만큼 이어진 연결은 안정된 것으로 보고 백오프를 되돌린다. */
        const val STABLE_MS = 30_000L
        const val CONNECTING_FAILURES = 3
        const val AUTH_HINT_AFTER = 3
        const val MAX_LIVE_PER_PEER = 3

        /** 기기별 주소 후보 상한(3.3). */
        const val MAX_CANDIDATES = 4

        /** 이 기기의 DEVICE_INFO를 만든다(연결마다 새 session_nonce). `features`는 기본이 비어 있고, 앱이 지원하는 기능 이름을 넘긴다(예: `page_handoff`). */
        fun deviceInfo(
            deviceId: String, name: String, platform: Platform, osVersion: String?, appVersion: String,
            random: SecureRandom = SecureRandom(), features: List<String> = emptyList(),
        ): DeviceInfo = DeviceInfo(
            deviceId = deviceId, name = name, platform = platform, osVersion = osVersion, appVersion = appVersion,
            protoMin = 1, protoMax = 1,
            sessionNonce = Base64.getEncoder().encodeToString(ByteArray(16).also { random.nextBytes(it) }),
            features = features, maxParallelTransfers = 4, chunkSizeMax = Frame.MAX_CHUNK_DATA.toLong(),
            relayEnabled = false, mode = AppMode.ALL_DEVICES,
        )
    }
}
