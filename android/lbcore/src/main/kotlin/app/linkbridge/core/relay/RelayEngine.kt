package app.linkbridge.core.relay

import app.linkbridge.core.Bytes
import app.linkbridge.core.ConnState
import app.linkbridge.core.DeviceInfo
import app.linkbridge.core.ErrorCode
import app.linkbridge.core.Frame
import app.linkbridge.core.FrameException
import app.linkbridge.core.Header
import app.linkbridge.core.IncompleteException
import app.linkbridge.core.Json
import app.linkbridge.core.Message
import app.linkbridge.core.MsgType
import app.linkbridge.core.PairStore
import app.linkbridge.core.RequestIdCounter
import app.linkbridge.core.Usage
import app.linkbridge.core.link.BackoffPolicy
import app.linkbridge.core.link.LinkClock
import app.linkbridge.core.link.LinkSession
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 인터넷 중계 클라이언트(규격 6장, 로드맵 3단계, 소형 제어 메시지만). 순수 JVM 코드이고 안드로이드 API를 쓰지 않는다.
 *
 * 하는 일:
 * - **경로 선택**: 직접 연결(`lb/1`)이 성립하지 않은 채 [RelayTiming.selectGraceMs](15초)가 지나고, 중계가 설정·로그인·켜짐이면 그 기기에 중계를
 *   쓴다. 중계 중에도 직접 시도는 계속되고(이 클래스는 직접 연결을 건드리지 않는다), 직접이 성립하면 그 기기의 중계를 정리한다. 상시 병행은 하지 않는다.
 * - **로그인·토큰**: 이메일/비밀번호 로그인, 만료 5분 전 갱신, 갱신이 거부되면 다시 로그인, 로그인도 거부되면 [RelayPhase.NEEDS_LOGIN].
 * - **수신**: 자기 `inbox`를 SSE로 듣고, 항목마다 만료·보낸 사람·키 epoch·복호화·재전송 판정을 거쳐 처리한 뒤 **즉시 삭제**한다.
 * - **송신**: DEVICE_INFO를 종단 암호화해 상대 inbox에 올린다. 이번 단계는 DEVICE_INFO 교환만 한다(PING 금지, keepalive는 presence 갱신).
 * - **사용량**: 보낸 소형 메시지를 로컬에 모아 5 MB 또는 30초마다 한 번 `usage/{월}/small`에 반영하고, 한도(30,000건/100 MB)에 닿으면 멈춘다.
 *
 * 스레드: [tick]은 한 번에 하나(0.5~1초마다 호출, [start]가 스케줄러를 붙임), SSE 수신은 전용 스레드 하나다. 잠금 안에서는 입출력을 하지 않는다.
 * 비밀(비밀번호·키·토큰)은 어떤 상태·로그·예외 문자열에도 넣지 않는다.
 */
class RelayEngine(
    private val deviceId: String,
    private val store: PairStore,
    private val local: RelayLocalStore,
    private val http: RelayHttp,
    private val endpoints: RelayEndpoints,
    private val localInfo: () -> DeviceInfo,
    private val requestIds: RequestIdCounter,
    /** 이 기기와 직접 연결이 성립해 있는지. */
    private val directConnected: (String) -> Boolean,
    private val networkAvailable: () -> Boolean = { true },
    private val listener: RelayListener = object : RelayListener {},
    private val clock: LinkClock = LinkClock.SYSTEM,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val timing: RelayTiming = RelayTiming(),
    private val random: SecureRandom = SecureRandom(),
    /** 진단 한 줄 로그. 비밀은 절대 넘기지 않는다(넘기는 값은 모두 이 파일의 고정 문구와 기기 ID·코드 숫자뿐). */
    private val log: (String) -> Unit = {},
) {
    private val myId = deviceId.lowercase()
    private val myIdBytes = Bytes.uuidToBytes(myId)
    private val auth = FirebaseAuth(http, endpoints)
    private val rtdb = Rtdb(http, endpoints.dbBase)
    private val backoff = BackoffPolicy(timing.backoffBaseMs, timing.backoffMaxMs, 0.2, java.util.Random())

    @Volatile var frameHandler: RelayFrameHandler? = null

    // ───────────── 상태(잠금 [lock]으로 지킴) ─────────────

    private class PeerRt {
        var presenceFresh = false
        var lastPollAt = NEVER
        var lastInfoSentAt: Long? = null
        var infoSendAttempts = 0
        var needSend = true
        var infoRecvAt: Long? = null
        var peerInfo: DeviceInfo? = null
        var decryptFails = 0
        var keyProblem = false
        var connectedSinceWall: Long? = null
        var announced = false
        var accessDenied = false
    }

    private val lock = Any()
    private val tickLock = Any()
    private val sendLock = Any()
    private val authLock = Any()
    private val peersRt = HashMap<String, PeerRt>()
    private val directSince = HashMap<String, Long>() // 직접이 안 된 채 흐른 시간의 시작(단조 시계)
    private var active: Set<String> = emptySet()
    @Volatile private var running = false
    private var scheduler: ScheduledExecutorService? = null

    // 로그인
    private var tokens: AuthTokens? = null
    private var tokenExpiresAt = 0L
    private var authRetryAt = 0L
    private var authFailures = 0
    private var lastAuthFailure: LoginFailure? = null

    // 세션(presence·SSE)
    private var sessionOn = false
    private var lastPresenceAt = NEVER
    private var serverOffsetMs = 0L
    private var phaseOverride: RelayPhase? = null
    @Volatile private var accessDenied = false
    private var accessDeniedAt = 0L
    private var sse: SseWorker? = null
    @Volatile private var sseUp = false
    private var sseRetryAt = 0L
    private var sseFailures = 0

    // 사용량
    private var usageMonth: String? = null
    private var maxMonth: Usage.Month? = null
    private var remoteCount = 0L
    private var remoteBytes = 0L
    private var pendingCount = 0L
    private var pendingBytes = 0L
    private var pendingSince = 0L
    private var usageReadAt = NEVER
    @Volatile private var quotaResetAt: Long? = null
    private var lastFlushFailAt = NEVER

    // 처리한 inbox 키(같은 항목을 연결을 다시 열 때 또 처리하지 않게)와 지우지 못한 키
    private val handled = LinkedHashSet<String>()
    private val pendingDeletes = LinkedHashSet<String>()

    private var lastStatus: RelayStatus? = null

    // ───────────── 생명주기 ─────────────

    /** 시작한다. [autoTick]이면 1초마다 [tick]을 부르는 스레드를 붙인다(시험은 false로 두고 직접 부른다). */
    fun start(autoTick: Boolean = true) {
        synchronized(lock) { if (running) return; running = true }
        if (autoTick) {
            val s = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "lb-relay-tick").apply { isDaemon = true } }
            scheduler = s
            s.scheduleWithFixedDelay({ runCatching { tick() } }, 0, 1000, TimeUnit.MILLISECONDS)
        }
    }

    /** 끈다: presence를 오프라인으로 쓰고(실패해도 무방) 사용량을 반영하고 수신 연결을 닫는다. 서비스가 멈출 때(앱 닫기 포함) 불린다. */
    fun stop() {
        synchronized(lock) { if (!running) return; running = false }
        scheduler?.shutdownNow(); scheduler = null
        synchronized(tickLock) { teardown(final = true) }
        synchronized(lock) { active = emptySet(); peersRt.clear(); directSince.clear() }
        publish(RelayStatus.OFF)
    }

    /** 설정(접속 정보·스위치)이 바뀌었다. 토큰을 버리고 처음부터 다시 로그인한다. */
    fun onConfigChanged() {
        synchronized(authLock) { tokens = null; authRetryAt = 0; authFailures = 0; lastAuthFailure = null }
        synchronized(lock) { phaseOverride = null; accessDenied = false; peersRt.values.forEach { it.accessDenied = false } }
        wake()
    }

    /** 네트워크가 바뀌었다(Wi-Fi↔데이터, 끊겼다 복구). 수신 연결을 다시 열고 재시도 대기를 없앤다. */
    fun onNetworkChanged() {
        synchronized(lock) { sseRetryAt = 0; sseFailures = 0 }
        synchronized(authLock) { authRetryAt = 0 }
        sse?.close()
        wake()
    }

    private fun wake() {
        scheduler?.execute { runCatching { tick() } }
    }

    fun status(): RelayStatus = lastStatus ?: RelayStatus.OFF

    /** 지금 상태를 계산해 돌려준다(시험·화면용). */
    fun currentStatus(): RelayStatus = synchronized(lock) { buildStatus() }

    // ───────────── 서버 시각·사용량 도우미 ─────────────

    private fun serverNow(): Long = wallClock() + serverOffsetMs
    /** 6.9.3: presence 쓰기 응답의 last_seen(ms)이 기준. HTTP Date(초 단위)는 그것을 아직 못 받았을 때만 쓴다. */
    @Volatile private var serverTimeExact = false
    private fun observeServerTime(ms: Long?, exact: Boolean = false) {
        if (ms == null || (!exact && serverTimeExact)) return
        serverOffsetMs = ms - wallClock()
        if (exact) serverTimeExact = true
    }
    private fun monthKey(): String {
        val m = Usage.monthOf(serverNow())
        // 월 키는 앞으로만 간다(6.5): 이미 본 가장 큰 월보다 이전이면 그 월을 계속 쓴다.
        val use = maxMonth?.let { if (m < it) it else m } ?: m
        maxMonth = use
        return use.toString()
    }

    // ───────────── tick ─────────────

    /** 주기 작업 한 번. 어느 스레드에서 불러도 한 번에 하나만 돈다. */
    fun tick() {
        synchronized(tickLock) { if (running) doTick() }
    }

    private fun doTick() {
        val now = clock.nowMs()
        val s = local.load()
        if (!s.effectiveEnabled) { teardown(false); setIdle(RelayPhase.OFF); return }
        if (s.needsRelogin) { teardown(false); setIdle(RelayPhase.NEEDS_LOGIN); return }

        val want = computeActive(now)
        synchronized(lock) {
            val removed = active - want
            for (id in removed) { peersRt.remove(id) }
            for (id in want) peersRt.getOrPut(id) { PeerRt() }
            active = want
        }
        if (want.isEmpty()) { teardown(false); setIdle(RelayPhase.IDLE); return }

        // 한도: 초기화 시각이 지났으면 풀고 다시 읽는다.
        quotaResetAt?.let { r ->
            if (serverNow() >= r) { quotaResetAt = null; remoteCount = 0; remoteBytes = 0; usageMonth = null; usageReadAt = NEVER }
            else { teardown(false); setIdle(RelayPhase.QUOTA); return }
        }
        if (!networkAvailable()) {
            sse?.close(); sseUp = false
            synchronized(lock) { phaseOverride = RelayPhase.NO_INTERNET }
            publish(null)
            return
        }
        synchronized(lock) { if (phaseOverride == RelayPhase.NO_INTERNET) phaseOverride = null }
        if (accessDenied && now - accessDeniedAt >= ACCESS_DENIED_RETRY_MS) accessDenied = false // 가끔 다시 시도한다(규칙·계정을 고쳤을 수 있다)
        if (accessDenied) { teardown(false); setIdle(RelayPhase.ACCESS_DENIED); return }

        if (!ensureToken(s, now)) return
        if (!sessionOn) startSession(now)
        if (!sessionOn || quotaResetAt != null) { publish(null); return } // 시작하지 못했거나 한도: 다음 tick에 다시
        maintainSse(now)
        keepalive(now)
        pollPeers(now)
        exchangeInfo(now)
        retryDeletes()
        flushUsageIfDue(now, force = false)
        evaluateConnected(now)
        publish(null)
    }

    /** 중계가 지금 할 일이 없는 상태(꺼짐·로그인 필요·대기·한도). 상태는 [buildStatus]가 계산하므로 알리기만 한다. */
    private fun setIdle(@Suppress("UNUSED_PARAMETER") p: RelayPhase) {
        publish(null)
    }

    /** 직접이 [RelayTiming.selectGraceMs] 넘게 안 된 기기만 고른다(설정·키가 있는 등록 기기에 한함). */
    private fun computeActive(now: Long): Set<String> {
        val out = LinkedHashSet<String>()
        val ids = runCatching { store.list().map { it.deviceId.lowercase() } }.getOrDefault(emptyList())
        synchronized(lock) {
            directSince.keys.retainAll(ids.toSet())
            for (id in ids) {
                if (directConnected(id)) { directSince.remove(id); continue } // 직접 성립: 중계 정리
                val since = directSince.getOrPut(id) { now }
                if (now - since >= timing.selectGraceMs) {
                    val key = runCatching { store.find(id) }.getOrNull()?.relayKey
                    if (key != null && key.size == 32) out.add(id)
                }
            }
        }
        return out
    }

    // ───────────── 로그인 ─────────────

    /** 쓸 수 있는 토큰이 있게 한다. 없으면 갱신 -> 로그인 순서. 실패하면 false(이유는 [phaseOverride]). */
    private fun ensureToken(s: RelaySettings, now: Long): Boolean = synchronized(authLock) {
        if (tokens != null && now + timing.tokenMarginMs < tokenExpiresAt) return true
        if (now < authRetryAt) { reflectAuthFailure(); return false }
        val old = tokens
        var res: AuthResult? = null
        if (old != null) {
            res = auth.refresh(old.refreshToken, s.apiKey)
            if (!res.ok) { // 갱신이 거부되면(비밀번호 변경 등) 처음부터 다시 로그인
                val f = res.failure!!
                res = if (f == LoginFailure.NO_NETWORK || f == LoginFailure.SERVER) res else null
            }
        }
        if (res == null) res = auth.signIn(s.credentials())
        val t = res.tokens
        if (t != null) {
            tokens = t; tokenExpiresAt = now + t.expiresInSec * 1000; authFailures = 0; lastAuthFailure = null
            synchronized(lock) { if (phaseOverride == RelayPhase.NEEDS_LOGIN || phaseOverride == RelayPhase.NO_INTERNET || phaseOverride == RelayPhase.SERVER_ERROR) phaseOverride = null }
            return true
        }
        val f = res.failure ?: LoginFailure.OTHER
        tokens = null
        lastAuthFailure = f
        if (f.needsNewInput) {
            // 비밀번호·키가 거부됐다: 다시 로그인하기 전에는 시도하지 않는다(계정 잠김 방지). 직접 연결은 영향 없음.
            local.save(local.load().copy(needsRelogin = true))
            log("relay: login rejected (${f.name})")
        } else {
            authFailures++
            authRetryAt = now + backoff.delayMs(authFailures)
            log("relay: login failed (${f.name})")
        }
        reflectAuthFailure()
        return false
    }

    private fun reflectAuthFailure() {
        val f = lastAuthFailure
        synchronized(lock) {
            phaseOverride = when {
                f == null -> phaseOverride
                f.needsNewInput -> RelayPhase.NEEDS_LOGIN
                f == LoginFailure.NO_NETWORK -> RelayPhase.NO_INTERNET
                else -> RelayPhase.SERVER_ERROR
            }
        }
        sse?.close(); sseUp = false
        publish(null)
    }

    private fun token(): String? = synchronized(authLock) { tokens?.idToken }

    /** 토큰이 만료돼 거부되면 한 번 갱신해서 다시 해 본다. */
    private fun call(method: String, path: String, body: Json? = null, headers: Map<String, String> = emptyMap()): RtdbReply {
        var r = rtdb.exec(method, path, token(), body, headers)
        observeServerTime(r.serverDateMs)
        if (r.ok) synchronized(lock) { if (phaseOverride == RelayPhase.SERVER_ERROR || phaseOverride == RelayPhase.NO_INTERNET) phaseOverride = null }
        if (r.error == RtdbError.TOKEN) {
            synchronized(authLock) { tokenExpiresAt = 0 }
            if (ensureToken(local.load(), clock.nowMs())) {
                r = rtdb.exec(method, path, token(), body, headers)
                observeServerTime(r.serverDateMs)
            }
        }
        return r
    }

    // ───────────── 세션 ─────────────

    private fun startSession(now: Long) {
        // presence 쓰기와 사용량 읽기가 모두 성공해야 세션이 시작된 것으로 본다.
        val ok = writePresence(true)
        if (!ok) return
        if (!readUsage(now)) return
        sessionOn = true
        lastPresenceAt = now
        synchronized(lock) { peersRt.values.forEach { it.needSend = true; it.infoSendAttempts = 0 } }
        log("relay: session started")
    }

    /** 세션을 끝낸다. [final]이면 앱 종료: presence를 오프라인으로 쓰고 사용량을 마지막으로 반영한다. */
    private fun teardown(@Suppress("UNUSED_PARAMETER") final: Boolean) {
        val wasOn = sessionOn
        sse?.close(); sse = null; sseUp = false
        if (wasOn && networkAvailable() && token() != null) {
            runCatching { flushUsageIfDue(clock.nowMs(), force = true) }
            runCatching { writePresence(false) }
        }
        sessionOn = false
        synchronized(lock) { peersRt.values.forEach { it.presenceFresh = false } }
    }

    private fun writePresence(online: Boolean): Boolean {
        val body = Json.Obj(
            linkedMapOf(
                "online" to Json.Bool(online),
                "last_seen" to Json.Obj(linkedMapOf(".sv" to Json.Str("timestamp"))),
            ),
        )
        val r = call("PUT", "v1/devices/$myId/presence", body)
        if (r.ok) {
            // 응답이 쓴 값을 되돌려 주면(확정된 서버 시각) 그것으로 시각을 맞춘다.
            val ls = ((r.json() as? Json.Obj)?.get("last_seen") as? Json.Num)?.text?.toLongOrNull()
            if (ls != null && ls > 0) observeServerTime(ls, exact = true)
            return true
        }
        handleFailure(r, "presence")
        return false
    }

    private fun handleFailure(r: RtdbReply, what: String) {
        when (r.error) {
            RtdbError.NETWORK -> synchronized(lock) { phaseOverride = RelayPhase.NO_INTERNET }
            RtdbError.SERVER, RtdbError.OTHER, RtdbError.PRECONDITION -> synchronized(lock) { phaseOverride = RelayPhase.SERVER_ERROR }
            RtdbError.DENIED -> { markDenied(); log("relay: $what denied (${r.code})") }
            RtdbError.TOKEN -> synchronized(authLock) { tokens = null }
            null -> {}
        }
        publish(null)
    }

    private fun markDenied() { accessDenied = true; accessDeniedAt = clock.nowMs() }

    private fun keepalive(now: Long) {
        if (now - lastPresenceAt >= timing.presenceIntervalMs) {
            if (writePresence(true)) lastPresenceAt = now
        }
    }

    // ───────────── 수신 연결(SSE) ─────────────

    private fun maintainSse(now: Long) {
        val w = sse
        if (w != null && w.alive) return
        if (w != null) { sse = null; sseUp = false }
        if (now < sseRetryAt) return
        val tok = token() ?: return
        val worker = SseWorker(rtdb.url("v1/devices/$myId/inbox", tok))
        sse = worker
        worker.start()
    }

    private fun onSseEnded(w: SseWorker, failure: Boolean, authProblem: Boolean) {
        if (w.isClosed) return // 우리가 닫은 연결의 뒷정리: 새 연결의 상태를 건드리지 않는다
        sseUp = false
        val now = clock.nowMs()
        synchronized(lock) {
            if (failure) { sseFailures++; sseRetryAt = now + backoff.delayMs(sseFailures) }
            else { sseFailures = 0; sseRetryAt = now }
            if (sse === w) sse = null
        }
        if (authProblem) synchronized(authLock) { tokenExpiresAt = 0 }
    }

    /** SSE 읽기 스레드. 끝나면 [onSseEnded]로 알리고 tick이 백오프 뒤에 다시 연다. */
    private inner class SseWorker(private val url: String) : Thread("lb-relay-sse") {
        @Volatile private var stream: SseStream? = null
        @Volatile private var closed = false
        @Volatile var alive = true
            private set

        init { isDaemon = true }

        fun close() { closed = true; alive = false; runCatching { stream?.close() } } // 닫은 뒤 낡은 스레드가 남아도 새 연결과 섞이지 않는다
        val isClosed get() = closed

        override fun run() {
            var failure = false
            var authProblem = false
            try {
                val st = http.openStream(url, emptyMap(), 15_000, timing.sseReadTimeoutMs)
                stream = st
                if (closed) { st.close(); return }
                sseUp = true
                synchronized(lock) { sseFailures = 0 }
                publish(null)
                while (!closed) {
                    val ev = st.readEvent()
                    if (closed) break
                    if (ev == null) { failure = true; break }
                    when (handleEvent(ev)) {
                        SseAction.CONTINUE -> {}
                        SseAction.AUTH -> { authProblem = true; break }
                        SseAction.DENIED -> { failure = true; markDenied(); break }
                    }
                }
            } catch (e: SseOpenFailure) {
                val err = Rtdb.classify(e.response)
                if (err == RtdbError.TOKEN) authProblem = true
                else { failure = true; if (err == RtdbError.DENIED) markDenied() }
            } catch (e: RelayNetException) {
                failure = !closed
            } catch (e: Exception) {
                failure = !closed
            } finally {
                runCatching { stream?.close() }
                alive = false
                onSseEnded(this, failure, authProblem)
            }
        }
    }

    private enum class SseAction { CONTINUE, AUTH, DENIED }

    private fun handleEvent(ev: SseEvent): SseAction {
        when (ev.name) {
            "keep-alive" -> return SseAction.CONTINUE
            "auth_revoked" -> return SseAction.AUTH
            "cancel" -> return SseAction.DENIED // 서버가 구독을 취소(규칙 거부)
            "put", "patch" -> {}
            else -> return SseAction.CONTINUE
        }
        val o = runCatching { Json.parseObject(ev.data.toByteArray(Charsets.UTF_8)) }.getOrNull() ?: return SseAction.CONTINUE
        val path = (o["path"] as? Json.Str)?.v ?: return SseAction.CONTINUE
        val data = o["data"] ?: Json.Null
        val segs = path.split('/').filter { it.isNotEmpty() }
        when (segs.size) {
            0 -> if (data is Json.Obj) for ((k, v) in data.map) if (v is Json.Obj) handleInbox(k, v)
            1 -> if (data is Json.Obj) handleInbox(segs[0], data) else if (data is Json.Null) forgetHandled(segs[0])
            else -> {} // 항목은 한 번에 통째로 쓰이므로 깊은 경로는 보지 않는다
        }
        return SseAction.CONTINUE
    }

    private fun forgetHandled(key: String) = synchronized(lock) { handled.remove(key); pendingDeletes.remove(key); Unit }

    // ───────────── inbox 처리 ─────────────

    /**
     * 항목 하나를 처리한다. 순서(규격 6.4·6.7): 만료·형식·보낸 사람·epoch 확인 -> 복호화 -> 프레임 검사 -> 재전송 판정 ->
     * 처리 -> 재전송 기록 -> **삭제**. 처리하지 않기로 한 항목도 삭제한다(inbox에 쌓이지 않게).
     */
    internal fun handleInbox(key: String, o: Json.Obj) {
        val again = synchronized(lock) { key in handled }
        if (again) { // 이미 처리한 항목(연결을 다시 열면 같은 항목이 또 온다): 지우기만 다시 시도한다
            if (synchronized(lock) { key in pendingDeletes }) deleteInbox(key)
            return
        }
        process(o)
        synchronized(lock) { handled.add(key); while (handled.size > 500) handled.remove(handled.first()) }
        deleteInbox(key)
    }

    private enum class Outcome { DONE, DROPPED }

    private fun process(o: Json.Obj): Outcome {
        val from = (o["from"] as? Json.Str)?.v?.lowercase()
        val exp = (o["exp"] as? Json.Num)?.text?.toLongOrNull()
        val ke = (o["ke"] as? Json.Num)?.text?.toLongOrNull()
        val n = (o["n"] as? Json.Str)?.v
        val ct = (o["ct"] as? Json.Str)?.v
        if (from == null || exp == null || ke == null || n == null || ct == null) return Outcome.DROPPED
        if (exp <= serverNow()) return Outcome.DROPPED // 만료: 처리하지 않고 지우기만
        val peer = runCatching { store.find(from) }.getOrNull() ?: return Outcome.DROPPED // 모르는 보낸 사람
        if (ke != peer.device.keyEpoch) return Outcome.DROPPED // 6.7: 현재 key_epoch와 다르면 폐기
        val plain: ByteArray
        try {
            val nonce = Base64.getDecoder().decode(n)
            val sealed = Base64.getDecoder().decode(ct)
            val key = RelayCrypto.deriveCtlKey(peer.relayKey, Bytes.uuidToBytes(from), myIdBytes)
            plain = RelayCrypto.open(key, nonce, RelayCrypto.ctlAad(Bytes.uuidToBytes(from), myIdBytes, exp, ke), sealed)
        } catch (e: Exception) {
            noteDecryptFailure(from)
            return Outcome.DROPPED
        }
        // 프레임 검사(1.4): 매직·버전·길이·유형, 헤더의 sender_id는 AAD로 인증된 보낸 사람과 같아야 한다.
        val h: Header
        val type: MsgType
        val body: ByteArray
        try {
            h = Header.decode(plain)
            if (!h.senderId.contentEquals(Bytes.uuidToBytes(from))) return Outcome.DROPPED
            if (plain.size.toLong() != Frame.HEADER_LEN + h.length) return Outcome.DROPPED
            type = h.validate(ConnState.AUTHENTICATED)
            if (h.isData || h.isResponse) return Outcome.DROPPED
            body = plain.copyOfRange(Frame.HEADER_LEN, plain.size)
        } catch (e: FrameException) {
            return Outcome.DROPPED
        } catch (e: IncompleteException) {
            return Outcome.DROPPED
        }
        noteDecryptSuccess(from)
        // 재전송 판정(6.7): (ke, request_id)가 마지막 처리값보다 커야 한다.
        if (!RelayCrypto.isFresh(local.lastSeen(from), ke, h.requestId.toULong())) return Outcome.DROPPED
        if (isLanOnly(type)) return Outcome.DROPPED // 6.6: 전화·화면·작업 이어하기는 중계 불가
        when (type) {
            MsgType.DEVICE_INFO -> onPeerInfo(from, h, body)
            MsgType.ERROR -> log("relay: peer error frame")
            else -> frameHandler?.let { runCatching { it.onFrame(from, type, h, body) } }
        }
        runCatching { local.recordSeen(from, ke, h.requestId.toULong()) }
        return Outcome.DONE
    }

    private fun isLanOnly(t: MsgType) = when (t) {
        MsgType.CALL_STATE, MsgType.CALL_ACTION, MsgType.CALL_DIAL, MsgType.PAGE_HANDOFF, MsgType.PAGE_HANDOFF_ACK,
        MsgType.SCREEN_START_REQUEST, MsgType.SCREEN_START_ACCEPT, MsgType.SCREEN_STOP, MsgType.SCREEN_STATUS, MsgType.SCREEN_DATA,
        MsgType.PAIR_REQUEST, MsgType.PAIR_ACCEPT, MsgType.PAIR_REJECT, MsgType.PAIR_CONFIRM, MsgType.PAIR_REVEAL, MsgType.RELAY_KEY,
        MsgType.PING, MsgType.PONG, // 6.9 방침: 중계에서는 PING 금지
        -> true
        else -> false
    }

    private fun noteDecryptFailure(from: String) {
        synchronized(lock) {
            val p = peersRt[from] ?: return
            p.decryptFails++
            if (p.decryptFails >= 3) { p.keyProblem = true; log("relay: 3 decrypt failures (${ErrorCode.ERR_RELAY_KEY_MISSING.code})") }
        }
        publish(null)
    }

    private fun noteDecryptSuccess(from: String) {
        synchronized(lock) { peersRt[from]?.let { it.decryptFails = 0; it.keyProblem = false } }
    }

    private fun onPeerInfo(from: String, h: Header, body: ByteArray) {
        val info = try {
            val i = Message.decode(MsgType.DEVICE_INFO, body) as DeviceInfo
            i.validate(h.senderId)
            i
        } catch (e: FrameException) {
            return
        }
        val l = localInfo()
        if (LinkSession.negotiate(l.protoMin, l.protoMax, info.protoMin, info.protoMax) == null) return
        val now = clock.nowMs()
        val reply: Boolean
        synchronized(lock) {
            val p = peersRt[from] ?: return
            p.infoRecvAt = now
            p.peerInfo = info
            // 상대가 먼저 보냈고 우리가 최근에 보내지 않았다면 한 번 답한다(주고받기가 끝없이 이어지지 않게 최소 간격).
            val sent = p.lastInfoSentAt
            reply = sent == null || now - sent >= timing.infoReplyMinMs
        }
        if (reply) sendInfo(from)
    }

    private fun deleteInbox(key: String) {
        val r = call("DELETE", "v1/devices/$myId/inbox/$key")
        // 이미 지워진 항목의 삭제가 거부돼도(멱등, 6.4) 성공으로 본다. 네트워크 오류만 다시 시도한다.
        synchronized(lock) {
            if (r.error == RtdbError.NETWORK || r.error == RtdbError.SERVER) { pendingDeletes.add(key); log("relay: delete deferred") } else pendingDeletes.remove(key)
        }
    }

    private fun retryDeletes() {
        val keys = synchronized(lock) { pendingDeletes.toList() }
        for (k in keys) deleteInbox(k)
    }

    // ───────────── 상대 presence와 DEVICE_INFO 교환 ─────────────

    private fun pollPeers(now: Long) {
        val ids = synchronized(lock) { active.toList() }
        for (id in ids) {
            val p = synchronized(lock) { peersRt[id] } ?: continue
            if (now - p.lastPollAt < timing.peerPollMs) continue
            p.lastPollAt = now
            val r = call("GET", "v1/devices/$id/presence")
            if (!r.ok) { handleFailure(r, "peer presence"); continue }
            val o = r.json() as? Json.Obj
            val online = (o?.get("online") as? Json.Bool)?.v == true
            val seen = (o?.get("last_seen") as? Json.Num)?.text?.toLongOrNull()
            val fresh = online && seen != null && serverNow() - seen <= timing.presenceFreshMs
            synchronized(lock) {
                if (fresh && !p.presenceFresh) { p.needSend = true; p.infoSendAttempts = 0 } // 막 나타남: 곧바로 교환
                if (!fresh) { p.infoRecvAt = null; p.lastInfoSentAt = null; p.needSend = true; p.infoSendAttempts = 0 }
                p.presenceFresh = fresh
            }
        }
    }

    private fun exchangeInfo(now: Long) {
        val ids = synchronized(lock) { active.toList() }
        for (id in ids) {
            val due = synchronized(lock) {
                val p = peersRt[id] ?: return@synchronized false
                if (!p.presenceFresh) return@synchronized false
                val sent = p.lastInfoSentAt
                when {
                    p.needSend -> true
                    sent == null -> true
                    p.infoRecvAt == null -> now - sent >= (timing.infoRetryMs.getOrNull(p.infoSendAttempts - 1) ?: timing.infoResendMs)
                    else -> now - sent >= timing.infoResendMs
                }
            }
            if (due) sendInfo(id)
        }
    }

    /** DEVICE_INFO를 [peerId]의 inbox에 올린다. */
    private fun sendInfo(peerId: String) {
        val info = localInfo()
        val res = sendFrame(peerId, MsgType.DEVICE_INFO, Message.encode(info))
        if (res == SendResult.OK) {
            synchronized(lock) {
                peersRt[peerId]?.let { it.lastInfoSentAt = clock.nowMs(); it.needSend = false; it.infoSendAttempts++ }
            }
        }
    }

    internal enum class SendResult { OK, QUOTA, NETWORK, DENIED, NO_KEY, TOO_LARGE }

    /** 프레임 하나를 종단 암호화해 [peerId]의 inbox에 올린다. 소형 한도·키·크기를 확인한다. */
    internal fun sendFrame(peerId: String, type: MsgType, body: ByteArray): SendResult {
        val peer = runCatching { store.find(peerId) }.getOrNull() ?: return SendResult.NO_KEY
        if (peer.relayKey.size != 32 || peer.device.keyEpoch !in 1..4_294_967_295L) return SendResult.NO_KEY
        if (body.size > Frame.CONTROL_MAX) return SendResult.TOO_LARGE
        if (!canSendMore()) { enterQuota(); return SendResult.QUOTA }
        val r: RtdbReply
        val posted: Int
        synchronized(sendLock) { // request_id를 받은 순서대로 올라가게 번호 받기와 올리기를 한 덩어리로
            val rid = requestIds.next()
            val frame = Header(0, type.value, myIdBytes, rid, body.size.toLong()).encode() + body
            val peerBytes = Bytes.uuidToBytes(peerId)
            val exp = serverNow() + timing.messageTtlMs
            val ke = peer.device.keyEpoch
            val nonce = ByteArray(12).also { random.nextBytes(it) }
            val key = RelayCrypto.deriveCtlKey(peer.relayKey, myIdBytes, peerBytes)
            val sealed = RelayCrypto.seal(key, nonce, RelayCrypto.ctlAad(myIdBytes, peerBytes, exp, ke), frame)
            val ct = Base64.getEncoder().encodeToString(sealed)
            if (ct.length > RelayLimits.CT_MAX_CHARS) return SendResult.TOO_LARGE
            val msg = Json.Obj(
                linkedMapOf(
                    "from" to Json.Str(myId), "exp" to Json.num(exp), "ke" to Json.num(ke),
                    "n" to Json.Str(Base64.getEncoder().encodeToString(nonce)), "ct" to Json.Str(ct),
                ),
            )
            posted = msg.toBytes().size
            r = call("POST", "v1/devices/${peerId.lowercase()}/inbox", msg)
        }
        if (r.ok) { recordSent(posted.toLong()); return SendResult.OK }
        handleFailure(r, "send")
        return if (r.error == RtdbError.DENIED) SendResult.DENIED else SendResult.NETWORK
    }

    private fun evaluateConnected(now: Long) {
        val announce = ArrayList<Pair<String, DeviceInfo>>()
        synchronized(lock) {
            for ((id, p) in peersRt) {
                val up = isConnected(p, now)
                if (up && p.connectedSinceWall == null) p.connectedSinceWall = wallClock()
                if (!up) { p.connectedSinceWall = null; p.announced = false }
                if (up && !p.announced) { p.announced = true; p.peerInfo?.let { announce.add(id to it) } }
            }
        }
        for ((id, info) in announce) runCatching { listener.onPeerConnected(id, info, wallClock()) }
    }

    private fun isConnected(p: PeerRt, now: Long): Boolean {
        val recv = p.infoRecvAt ?: return false
        return sessionOn && sseUp && p.presenceFresh && p.lastInfoSentAt != null && now - recv <= timing.infoTtlMs && !p.keyProblem
    }

    // ───────────── 사용량(규격 6.5) ─────────────

    private fun canSendMore(): Boolean = synchronized(lock) {
        remoteCount + pendingCount + 1 <= RelayLimits.SMALL_COUNT_LIMIT && remoteBytes + pendingBytes <= RelayLimits.SMALL_BYTES_LIMIT
    }

    private fun recordSent(bytes: Long) {
        synchronized(lock) {
            if (pendingCount == 0L) pendingSince = clock.nowMs()
            pendingCount++; pendingBytes += bytes
        }
    }

    private fun enterQuota() {
        // 한도 도달: 쌓인 사용량을 반영하고(가능하면) 멈춘다. 다음 달 1일 00:00(KST)에 풀린다.
        quotaResetAt = Usage.nextResetAtMs(serverNow())
        publish(null)
    }

    /** 이번 달 `small` 값을 읽는다. 시작 때와 월이 바뀔 때. */
    private fun readUsage(now: Long): Boolean {
        val ym = monthKey()
        val r = call("GET", "v1/usage/$ym/small")
        if (!r.ok) { handleFailure(r, "usage read"); return false }
        val o = r.json() as? Json.Obj
        synchronized(lock) {
            usageMonth = ym
            remoteCount = (o?.get("msg_count") as? Json.Num)?.text?.toLongOrNull() ?: 0
            remoteBytes = (o?.get("bytes") as? Json.Num)?.text?.toLongOrNull() ?: 0
        }
        usageReadAt = now
        persistUsage()
        if (!canSendMore()) { enterQuota(); return true }
        return true
    }

    private fun flushUsageIfDue(now: Long, force: Boolean) {
        val due = synchronized(lock) {
            pendingCount > 0 && (force || pendingBytes >= timing.usageFlushBytes || now - pendingSince >= timing.usageFlushMs)
        }
        if (!due) return
        if (now - lastFlushFailAt < 10_000 && !force) return
        if (!flushUsage()) lastFlushFailAt = now else lastFlushFailAt = NEVER
    }

    /**
     * 모은 사용량을 `usage/{월}/small`에 더한다. REST에는 트랜잭션이 없으므로 ETag 조건부 쓰기(`if-match`)로 같은 효과를 낸다
     * (다른 기기가 먼저 썼으면 412로 거부돼 다시 읽고 더한다).
     */
    private fun flushUsage(): Boolean {
        val (pc, pb) = synchronized(lock) { pendingCount to pendingBytes }
        if (pc == 0L) return true
        val ym = monthKey()
        repeat(4) {
            val g = call("GET", "v1/usage/$ym/small", null, mapOf("X-Firebase-ETag" to "true"))
            if (!g.ok) { handleFailure(g, "usage read"); return false }
            val o = g.json() as? Json.Obj
            val curC = (o?.get("msg_count") as? Json.Num)?.text?.toLongOrNull() ?: 0
            val curB = (o?.get("bytes") as? Json.Num)?.text?.toLongOrNull() ?: 0
            // 규칙의 월 합계 상한(33,000건/110 MB)을 넘기는 쓰기는 거부된다: 상한에 맞춰 쓰고 한도 도달로 처리한다.
            val newC = minOf(curC + pc, RelayLimits.SMALL_COUNT_RULE_MAX)
            val newB = minOf(curB + pb, RelayLimits.SMALL_BYTES_RULE_MAX)
            val w = call(
                "PUT", "v1/usage/$ym/small",
                Json.Obj(linkedMapOf("msg_count" to Json.num(newC), "bytes" to Json.num(newB))),
                mapOf("if-match" to (g.etag ?: "null_etag")),
            )
            when {
                w.ok -> {
                    synchronized(lock) { remoteCount = newC; remoteBytes = newB; pendingCount -= pc; pendingBytes -= pb; usageMonth = ym }
                    persistUsage()
                    if (!canSendMore()) enterQuota()
                    return true
                }
                w.error == RtdbError.PRECONDITION -> {} // 다른 기기가 먼저 썼다: 다시 읽고 더한다
                w.error == RtdbError.DENIED -> {
                    // 6.5: 앱이 규칙의 상한에 걸려 쓰기가 거부되면 정상 한도 도달로 본다. 한도에 가깝지 않은데 거부되면 다른 문제다.
                    synchronized(lock) { remoteCount = curC; remoteBytes = curB }
                    if (curC + pc >= RelayLimits.SMALL_COUNT_LIMIT * 0.9 || curB + pb >= RelayLimits.SMALL_BYTES_LIMIT * 0.9) {
                        synchronized(lock) { pendingCount -= pc; pendingBytes -= pb }
                        enterQuota()
                    } else {
                        markDenied()
                        log("relay: usage write denied")
                    }
                    return false
                }
                else -> { handleFailure(w, "usage write"); return false }
            }
        }
        return false
    }

    private fun persistUsage() {
        val (m, c, b) = synchronized(lock) { Triple(usageMonth, remoteCount + pendingCount, remoteBytes + pendingBytes) }
        runCatching { local.save(local.load().copy(usageMonth = m, usageCount = c, usageBytes = b)) }
    }

    // ───────────── 상태 ─────────────

    companion object {
        /** "아직 한 적 없음"을 뜻하는 아주 먼 과거(뺄셈이 넘치지 않게 Long.MIN_VALUE는 쓰지 않는다). */
        private const val NEVER = -(1L shl 60)
        private const val ACCESS_DENIED_RETRY_MS = 600_000L
    }

    private fun buildStatus(): RelayStatus {
        val s = runCatching { local.load() }.getOrDefault(RelaySettings())
        val now = clock.nowMs()
        val base: RelayPhase = when {
            !running -> RelayPhase.OFF
            !s.effectiveEnabled -> RelayPhase.OFF
            s.needsRelogin -> RelayPhase.NEEDS_LOGIN
            active.isEmpty() -> RelayPhase.IDLE
            quotaResetAt != null -> RelayPhase.QUOTA
            accessDenied -> RelayPhase.ACCESS_DENIED
            phaseOverride != null -> phaseOverride!!
            !sessionOn -> RelayPhase.CONNECTING
            sseUp -> RelayPhase.RUNNING
            else -> RelayPhase.CONNECTING
        }
        val blockedReason = when (base) {
            RelayPhase.NEEDS_LOGIN -> RelayPeerReason.NEEDS_LOGIN
            RelayPhase.QUOTA -> RelayPeerReason.QUOTA
            RelayPhase.NO_INTERNET -> RelayPeerReason.NO_INTERNET
            RelayPhase.SERVER_ERROR -> RelayPeerReason.SERVER_ERROR
            RelayPhase.ACCESS_DENIED -> RelayPeerReason.ACCESS_DENIED
            else -> null
        }
        val peers = LinkedHashMap<String, RelayPeerView>()
        for (id in active) {
            val p = peersRt[id]
            val v = when {
                p == null -> RelayPeerView(id, RelayPeerState.CONNECTING)
                blockedReason != null -> RelayPeerView(id, RelayPeerState.BLOCKED, blockedReason)
                p.keyProblem -> RelayPeerView(id, RelayPeerState.BLOCKED, RelayPeerReason.KEY_PROBLEM)
                isConnected(p, now) -> RelayPeerView(id, RelayPeerState.CONNECTED, connectedSinceMs = p.connectedSinceWall)
                !sessionOn || !sseUp -> RelayPeerView(id, RelayPeerState.CONNECTING)
                !p.presenceFresh -> RelayPeerView(id, RelayPeerState.WAITING_PEER, RelayPeerReason.PEER_NOT_ONLINE)
                else -> RelayPeerView(id, RelayPeerState.CONNECTING, RelayPeerReason.EXCHANGING)
            }
            peers[id] = v
        }
        val usage = usageMonth?.let {
            RelayUsageView(it, remoteCount + pendingCount, remoteBytes + pendingBytes, RelayLimits.SMALL_COUNT_LIMIT, RelayLimits.SMALL_BYTES_LIMIT)
        }
        return RelayStatus(base, peers, usage, quotaResetAt)
    }

    private fun publish(forced: RelayStatus?) {
        val st = forced ?: synchronized(lock) { buildStatus() }
        val changed = synchronized(lock) { val c = st != lastStatus; lastStatus = st; c }
        if (changed) runCatching { listener.onStatus(st) }
    }
}
