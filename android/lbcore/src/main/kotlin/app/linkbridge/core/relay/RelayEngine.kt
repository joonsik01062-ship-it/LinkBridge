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
        /** DEVICE_INFO 보내기가 연속 실패한 횟수와 다음 시도 시각(백오프). */
        var sendFailures = 0
        var nextSendAt = NEVER
        /** 세션 시작 때 '최근에 교환했다'는 기억에서 되살렸다(첫 presence 관측을 '막 나타남'으로 보지 않는다). */
        var restored = false
        /** 상대 DEVICE_INFO가 호환되지 않았다(proto 범위가 안 겹침). 호환되는 것을 받으면 풀린다. */
        var versionBad = false
    }

    /** 세션·기기 목록 변화를 넘어 메모리에 남기는 DEVICE_INFO 교환 기록(X3). 디스크에는 쓰지 않는다. */
    private class InfoMemory(var sentAt: Long?, var recvAt: Long?, var peerInfo: DeviceInfo?)

    private val lock = Any()
    private val tickLock = Any()
    private val sendLock = Any()
    /** 토큰 필드만 지킨다. **이 잠금 안에서는 절대 입출력을 하지 않는다**(메인 스레드가 기다릴 수 있다, A5). */
    private val authLock = Any()
    /** 로그인·갱신 네트워크 호출을 한 번에 하나로 모은다. 메인 스레드는 이 잠금을 잡지 않는다. */
    private val authNetLock = Any()
    private val peersRt = HashMap<String, PeerRt>()
    private val infoMem = HashMap<String, InfoMemory>()
    private val directSince = HashMap<String, Long>() // 직접이 안 된 채 흐른 시간의 시작(단조 시계)
    private var active: Set<String> = emptySet()
    @Volatile private var running = false
    private var scheduler: ScheduledExecutorService? = null

    // 로그인
    private var tokens: AuthTokens? = null
    private var tokenExpiresAt = 0L
    @Volatile private var authRetryAt = 0L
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
    @Volatile private var sseRetryAt = 0L
    @Volatile private var sseFailures = 0
    @Volatile private var sseNeedDrain = false

    // 실패 백오프(A7): 세션 시작·presence 갱신·삭제 재시도·네트워크 실패 표시
    private var sessionFailures = 0
    private var sessionRetryAt = 0L
    private var keepaliveFailures = 0
    private var keepaliveRetryAt = 0L
    private var deleteFailures = 0
    private var deleteRetryAt = 0L
    private var netFailures = 0
    private var netFailureSince = 0L
    private val throttleBackoff = BackoffPolicy(timing.throttleBaseMs, timing.throttleMaxMs, 0.2, java.util.Random())
    private var monthInit = false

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
    private var flushFailures = 0
    private var flushRetryAt = 0L

    // 처리한 inbox 키(같은 항목을 연결을 다시 열 때 또 처리하지 않게)와 지우지 못한 키
    private val handled = LinkedHashSet<String>()
    private val pendingDeletes = LinkedHashSet<String>()

    private var lastStatus: RelayStatus? = null
    private var lastForgetCheckAt = NEVER
    private var platformDown = false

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
        synchronized(authLock) { tokens = null; authFailures = 0; lastAuthFailure = null }
        authRetryAt = 0
        synchronized(lock) {
            phaseOverride = null; accessDenied = false; peersRt.values.forEach { it.accessDenied = false }
            sessionRetryAt = 0; sessionFailures = 0; keepaliveRetryAt = 0; keepaliveFailures = 0
        }
        wake()
    }

    /** 네트워크가 바뀌었다(Wi-Fi↔데이터, 끊겼다 복구). 수신 연결을 다시 열고 재시도 대기를 없앤다. */
    fun onNetworkChanged() {
        // 메인 스레드에서 불린다: 입출력도 긴 잠금도 없다(A5). 값은 @Volatile로 바꾼다.
        sseRetryAt = 0; sseFailures = 0; authRetryAt = 0
        synchronized(lock) { sessionRetryAt = 0; keepaliveRetryAt = 0 }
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
    /** 서버 시각(Date 또는 presence last_seen)을 한 번이라도 알았다. 알기 전에는 월을 확정하지 않는다(6.9.8). */
    @Volatile private var serverTimeKnown = false
    private fun observeServerTime(ms: Long?, exact: Boolean = false) {
        if (ms == null || (!exact && serverTimeExact)) return
        serverOffsetMs = ms - wallClock()
        serverTimeKnown = true
        if (exact) serverTimeExact = true
    }

    private fun nextMonth(m: Usage.Month) = if (m.m >= 12) Usage.Month(m.y + 1, 1) else Usage.Month(m.y, m.m + 1)

    /**
     * 사용량 월 키(KST). 서버 시각을 모르면 null(사용량 읽기·반영을 보류). 월 키는 앞으로만 간다(6.5): 이미 본 가장 큰 월보다 이전이면 그 월을 계속 쓰되,
     * 저장돼 있던 월이 서버 월 + 1보다 크면(기기 시계 오류로 굳은 값) 서버 월로 되돌리고 한도 정지를 푼다.
     */
    private fun monthKey(): String? {
        if (!serverTimeKnown) return null
        val m = Usage.monthOf(serverNow())
        if (!monthInit) {
            monthInit = true
            maxMonth = runCatching { local.load().usageMonth?.let { Usage.parseMonth(it) } }.getOrNull()
        }
        var cur = maxMonth
        if (cur != null && cur > nextMonth(m)) {
            log("relay: stored month ahead of server month, reset")
            cur = null
            quotaResetAt = null
            synchronized(lock) { usageMonth = null; remoteCount = 0; remoteBytes = 0 }
            runCatching { local.update { it.copy(usageMonth = m.toString(), usageCount = 0, usageBytes = 0) } }
        }
        val use = cur?.let { if (m < it) it else m } ?: m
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
        forgetRemovedPeers(now)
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
            synchronized(lock) { phaseOverride = RelayPhase.NO_INTERNET; platformDown = true }
            publish(null)
            return
        }
        // 기기가 '인터넷 있음'으로 돌아왔을 때만 그 표시를 지운다. 요청 실패가 쌓여 생긴 NO_INTERNET은 성공이 올 때까지 유지한다(깜빡임 방지).
        synchronized(lock) { if (platformDown) { platformDown = false; if (phaseOverride == RelayPhase.NO_INTERNET) phaseOverride = null } }
        if (accessDenied && now - accessDeniedAt >= ACCESS_DENIED_RETRY_MS) accessDenied = false // 가끔 다시 시도한다(규칙·계정을 고쳤을 수 있다)
        if (accessDenied) { teardown(false); setIdle(RelayPhase.ACCESS_DENIED); return }

        if (!ensureToken(s, now)) return
        if (!sessionOn && now >= sessionRetryAt) startSession(now)
        if (!sessionOn || quotaResetAt != null) { publish(null); return } // 시작하지 못했거나 한도: 다음 tick에 다시
        maintainSse(now)
        keepalive(now)
        pollPeers(now)
        exchangeInfo(now)
        retryDeletes(now)
        flushUsageIfDue(now, force = false)
        evaluateConnected(now)
        publish(null)
    }

    /** 등록이 지워진 기기의 재전송 기록(마지막 `(ke, request_id)`)을 정리한다. 같은 기기를 다시 페어링하면 번호가 처음부터 시작하기 때문이다(A9). */
    private fun forgetRemovedPeers(now: Long) {
        if (now - lastForgetCheckAt < 5_000) return
        lastForgetCheckAt = now
        val ids = runCatching { store.list().map { it.deviceId.lowercase() }.toSet() }.getOrNull() ?: return // 읽기 실패면 아무것도 지우지 않는다
        val gone = runCatching { local.seenSenders().filter { it !in ids } }.getOrDefault(emptyList())
        for (g in gone) runCatching { local.forget(g) }
        synchronized(lock) { infoMem.keys.retainAll(ids) }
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

    /**
     * 쓸 수 있는 토큰이 있게 한다. 없으면 갱신 -> 로그인 순서. 실패하면 false(이유는 [phaseOverride]).
     * 네트워크 호출은 [authNetLock]에서만 한다. [authLock]은 토큰 필드를 읽고 쓰는 순간에만 잡는다(A5).
     */
    private fun ensureToken(s: RelaySettings, now: Long): Boolean {
        synchronized(authLock) { if (tokens != null && now + timing.tokenMarginMs < tokenExpiresAt) return true }
        synchronized(authNetLock) {
            val old: AuthTokens?
            synchronized(authLock) {
                if (tokens != null && now + timing.tokenMarginMs < tokenExpiresAt) return true // 기다리는 사이 다른 스레드가 갱신했다
                old = tokens
            }
            if (now < authRetryAt) { reflectAuthFailure(); return false }
            var res: AuthResult? = null
            if (old != null) {
                res = auth.refresh(old.refreshToken, s.apiKey)
                if (!res.ok) { // 갱신이 거부되면(비밀번호 변경 등) 처음부터 다시 로그인. 네트워크·서버·너무 많음은 로그인으로 넘어가지 않고 백오프.
                    val f = res.failure!!
                    res = if (f == LoginFailure.NO_NETWORK || f == LoginFailure.SERVER || f == LoginFailure.TOO_MANY) res else null
                }
            }
            if (res == null) res = auth.signIn(s.credentials())
            val t = res.tokens
            if (t != null) {
                synchronized(authLock) { tokens = t; tokenExpiresAt = now + t.expiresInSec * 1000; authFailures = 0; lastAuthFailure = null }
                authRetryAt = 0
                synchronized(lock) { if (phaseOverride == RelayPhase.NEEDS_LOGIN || phaseOverride == RelayPhase.NO_INTERNET || phaseOverride == RelayPhase.SERVER_ERROR || phaseOverride == RelayPhase.RATE_LIMITED) phaseOverride = null }
                return true
            }
            val f = res.failure ?: LoginFailure.OTHER
            val failures = synchronized(authLock) { tokens = null; lastAuthFailure = f; ++authFailures }
            if (f.rejectsCredentials) {
                // 서버가 이메일·비밀번호 자체를 거부했다: 사용자가 다시 입력하기 전에는 시도하지 않는다(계정 잠김 방지). 직접 연결은 영향 없음.
                // 그 사이에 사용자가 새 정보를 저장했다면(같은 정보가 아니면) 표시하지 않는다(A6).
                runCatching { local.update { cur -> if (cur.sameCredentials(s)) cur.copy(needsRelogin = true) else cur } }
                log("relay: login rejected (${f.name})")
            } else {
                // 일시 실패(네트워크·5xx·너무 많음)나 키·설정 문제(다시 입력해도 되지만 영구 고착은 아님): 백오프로 다시 시도한다.
                val d = when (f) {
                    LoginFailure.TOO_MANY -> timing.tooManyBackoffMs + throttleBackoff.delayMs(failures).coerceAtMost(timing.tooManyBackoffMs / 2)
                    LoginFailure.BAD_KEY, LoginFailure.KEY_BLOCKED, LoginFailure.LOGIN_DISABLED -> maxOf(backoff.delayMs(failures), 60_000L)
                    else -> backoff.delayMs(failures)
                }
                authRetryAt = now + d
                log("relay: login failed (${f.name})")
            }
            if (f == LoginFailure.NO_NETWORK) noteNetworkFailure()
            reflectAuthFailure()
            return false
        }
    }

    private fun reflectAuthFailure() {
        val f = synchronized(authLock) { lastAuthFailure }
        synchronized(lock) {
            phaseOverride = when {
                f == null -> phaseOverride
                f.needsNewInput -> RelayPhase.NEEDS_LOGIN
                f == LoginFailure.NO_NETWORK -> if (netDown(clock.nowMs())) RelayPhase.NO_INTERNET else phaseOverride
                f == LoginFailure.TOO_MANY -> RelayPhase.RATE_LIMITED
                else -> RelayPhase.SERVER_ERROR
            }
        }
        sse?.close(); sseUp = false
        publish(null)
    }

    private fun token(): String? = synchronized(authLock) { tokens?.idToken }

    /** 네트워크 실패가 연속으로 쌓였는지(3회 이상이고 처음 실패 뒤 [RelayTiming.noInternetAfterMs] 경과). 한 번의 실패로 '인터넷 없음'이 깜빡이지 않게 한다. */
    private fun netDown(now: Long): Boolean = synchronized(lock) { netFailures >= 3 && now - netFailureSince >= timing.noInternetAfterMs }

    private fun noteNetworkFailure() { synchronized(lock) { if (netFailures == 0) netFailureSince = clock.nowMs(); netFailures++ } }
    private fun noteNetworkOk() { synchronized(lock) { netFailures = 0 } }

    /** 토큰이 만료돼 거부되면 한 번 갱신해서 다시 해 본다. */
    private fun call(method: String, path: String, body: Json? = null, headers: Map<String, String> = emptyMap(), extraQuery: String = ""): RtdbReply {
        var r = rtdb.exec(method, path, token(), body, headers, extraQuery)
        observeServerTime(r.serverDateMs)
        if (r.error == RtdbError.NETWORK) noteNetworkFailure() else noteNetworkOk()
        if (r.ok) synchronized(lock) { if (phaseOverride == RelayPhase.SERVER_ERROR || phaseOverride == RelayPhase.NO_INTERNET || phaseOverride == RelayPhase.RATE_LIMITED) phaseOverride = null }
        if (r.error == RtdbError.TOKEN) {
            synchronized(authLock) { tokenExpiresAt = 0 }
            if (ensureToken(local.load(), clock.nowMs())) {
                r = rtdb.exec(method, path, token(), body, headers, extraQuery)
                observeServerTime(r.serverDateMs)
            }
        }
        return r
    }

    /** 실패 [n]번째 뒤 다시 시도하기까지의 시간(1~60초 +-20%, 429류는 30초~5분). */
    private fun failureDelay(n: Int, err: RtdbError?): Long = if (err == RtdbError.THROTTLED) throttleBackoff.delayMs(n) else backoff.delayMs(n)

    // ───────────── 세션 ─────────────

    private fun startSession(now: Long) {
        // presence 쓰기와 사용량 읽기가 모두 성공해야 세션이 시작된 것으로 본다.
        val ok = writePresence(true)
        if (!ok || !readUsage(now)) {
            // 실패하면 다음 tick에 바로 다시 두드리지 않는다(A7): 1~60초 백오프, 429는 더 길게.
            synchronized(lock) { sessionFailures++; sessionRetryAt = now + failureDelay(sessionFailures, lastErr) }
            return
        }
        sessionOn = true
        lastPresenceAt = now
        keepaliveFailures = 0; keepaliveRetryAt = 0
        synchronized(lock) {
            sessionFailures = 0; sessionRetryAt = 0
            // 최근(5분 안)에 DEVICE_INFO를 주고받았다고 기억하면 바로 다시 보내지 않는다(X3). 아니면 새로 교환한다.
            for ((id, p) in peersRt) {
                val m = infoMem[id]
                val sent = m?.sentAt; val recv = m?.recvAt
                if (m != null && sent != null && recv != null && now - sent <= timing.infoMemoryMs && now - recv <= timing.infoMemoryMs) {
                    p.lastInfoSentAt = sent; p.infoRecvAt = recv; p.peerInfo = m.peerInfo; p.needSend = false; p.infoSendAttempts = 1; p.restored = true
                } else { p.needSend = true; p.infoSendAttempts = 0; p.restored = false }
            }
        }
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

    @Volatile private var lastErr: RtdbError? = null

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
        lastErr = r.error
        handleFailure(r, "presence")
        return false
    }

    private fun handleFailure(r: RtdbReply, what: String) {
        when (r.error) {
            RtdbError.NETWORK -> { val down = netDown(clock.nowMs()); synchronized(lock) { if (down) phaseOverride = RelayPhase.NO_INTERNET } }
            RtdbError.THROTTLED -> synchronized(lock) { phaseOverride = RelayPhase.RATE_LIMITED }
            RtdbError.SERVER, RtdbError.OTHER, RtdbError.PRECONDITION -> synchronized(lock) { phaseOverride = RelayPhase.SERVER_ERROR }
            RtdbError.DENIED -> { markDenied(); log("relay: $what denied (${r.code})") }
            RtdbError.TOKEN -> synchronized(authLock) { tokens = null }
            null -> {}
        }
        publish(null)
    }

    private fun markDenied() { accessDenied = true; accessDeniedAt = clock.nowMs() }

    private fun keepalive(now: Long) {
        if (now - lastPresenceAt >= timing.presenceIntervalMs && now >= keepaliveRetryAt) {
            if (writePresence(true)) { lastPresenceAt = now; keepaliveFailures = 0 }
            else { keepaliveFailures++; keepaliveRetryAt = now + failureDelay(keepaliveFailures, lastErr) }
        }
    }

    // ───────────── 수신 연결(SSE) ─────────────

    private fun maintainSse(now: Long) {
        val w = sse
        if (w != null && w.alive) return
        if (w != null) { sse = null; sseUp = false }
        if (now < sseRetryAt) return
        val tok = token() ?: return
        val worker = SseWorker()
        sse = worker
        worker.start()
    }

    private fun onSseEnded(w: SseWorker, failure: Boolean, authProblem: Boolean) {
        if (w.isClosed) return // 우리가 닫은 연결의 뒷정리: 새 연결의 상태를 건드리지 않는다
        sseUp = false
        val now = clock.nowMs()
        synchronized(lock) {
            // A1: 연결이 열리자마자 백오프를 지우지 않는다. 충분히(sseStableMs) 이어졌다가 끝난 경우에만 처음부터 다시 센다.
            val openedAt = w.openedAt
            val stable = openedAt != null && now - openedAt >= timing.sseStableMs
            if (stable) sseFailures = 0
            if (failure || (authProblem && !stable)) { sseFailures++; sseRetryAt = now + backoff.delayMs(sseFailures) }
            else sseRetryAt = now
            if (sse === w) sse = null
        }
        if (authProblem) synchronized(authLock) { tokenExpiresAt = 0 }
    }

    /** SSE 읽기 스레드. 끝나면 [onSseEnded]로 알리고 tick이 백오프 뒤에 다시 연다. */
    private inner class SseWorker : Thread("lb-relay-sse") {
        @Volatile private var stream: SseStream? = null
        @Volatile private var closed = false
        @Volatile var alive = true
            private set
        /** 연결이 열린 시각(단조 시계). 열리지 못했으면 null. */
        @Volatile var openedAt: Long? = null
            private set

        init { isDaemon = true }

        fun close() { closed = true; alive = false; runCatching { stream?.close() } } // 닫은 뒤 낡은 스레드가 남아도 새 연결과 섞이지 않는다
        val isClosed get() = closed

        override fun run() {
            var failure = false
            var authProblem = false
            try {
                // X6: 쌓인 항목이 많으면(또는 지난번에 첫 스냅샷이 줄 상한을 넘었으면) 연결 전에 하나씩 비운다.
                when (drainIfLarge { closed }) {
                    DrainResult.OK -> {}
                    DrainResult.AUTH -> { authProblem = true; return }
                    DrainResult.FAILED -> { failure = true; return }
                }
                if (closed) return
                val tok = token() ?: run { failure = true; return }
                val st = http.openStream(rtdb.url("v1/devices/$myId/inbox", tok), emptyMap(), 15_000, timing.sseReadTimeoutMs)
                stream = st
                if (closed) { st.close(); return }
                openedAt = clock.nowMs()
                sseUp = true // 백오프(sseFailures)는 여기서 지우지 않는다: 오래 이어진 연결이 끝날 때만 지운다(A1)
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
                if (e.kind == LINE_TOO_LONG_KIND) { sseNeedDrain = true; log("relay: first snapshot too large") }
            } catch (e: Exception) {
                failure = !closed
            } finally {
                runCatching { stream?.close() }
                alive = false
                onSseEnded(this, failure, authProblem)
            }
        }
    }

    private enum class DrainResult { OK, AUTH, FAILED }

    /**
     * X6(규격 6.9.5): inbox 키 목록만 먼저 받아(`shallow=true`) 많으면 항목을 하나씩 GET -> 처리 -> 삭제로 비운다. 한 줄이 2MB(SSE_LINE_MAX)를 넘는
     * 첫 스냅샷 때문에 영구 재연결 루프에 빠지지 않게 한다. 목록이 적으면(기본 [RelayTiming.drainThreshold]개 이하) 아무것도 하지 않고 스트림이 처리한다.
     */
    private fun drainIfLarge(cancelled: () -> Boolean): DrainResult {
        var rounds = 0
        while (rounds++ < 50 && !cancelled()) {
            val r = call("GET", "v1/devices/$myId/inbox", extraQuery = "shallow=true")
            if (!r.ok) {
                return when (r.error) {
                    RtdbError.TOKEN -> DrainResult.AUTH
                    RtdbError.DENIED -> { markDenied(); DrainResult.FAILED }
                    else -> DrainResult.FAILED
                }
            }
            val keys = ((r.json() as? Json.Obj)?.map?.keys ?: emptySet()).filter { KEY_OK.matches(it) }.sorted() // 푸시 키는 시간순
            val force = sseNeedDrain
            if (keys.isEmpty() || (!force && keys.size <= timing.drainThreshold)) { if (keys.isEmpty()) sseNeedDrain = false; return DrainResult.OK }
            for (k in keys) {
                if (cancelled()) return DrainResult.OK
                val g = call("GET", "v1/devices/$myId/inbox/$k")
                if (!g.ok) {
                    return when (g.error) { RtdbError.TOKEN -> DrainResult.AUTH; else -> DrainResult.FAILED }
                }
                when (val v = g.json()) {
                    is Json.Obj -> handleInbox(k, v)
                    Json.Null, null -> forgetHandled(k) // 그 사이 지워졌다
                    else -> deleteInbox(k) // 비객체 값(A8 테스터11)
                }
            }
        }
        return DrainResult.OK
    }

    private enum class SseAction { CONTINUE, AUTH, DENIED }

    private val KEY_OK = Regex("^[-A-Za-z0-9_]{1,100}$")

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
            0 -> if (data is Json.Obj) for ((k, v) in data.map) inboxValue(k, v)
            1 -> inboxValue(segs[0], data)
            else -> {} // 항목은 한 번에 통째로 쓰이므로 깊은 경로는 보지 않는다
        }
        return SseAction.CONTINUE
    }

    /** 항목 하나의 값. 객체면 처리, null이면 삭제 알림, 그 밖의 값(문자열·숫자·배열 등)은 처리할 수 없으므로 지운다(6.9.7-1). */
    private fun inboxValue(key: String, v: Json) {
        when (v) {
            is Json.Obj -> handleInbox(key, v)
            Json.Null -> forgetHandled(key)
            else -> if (KEY_OK.matches(key)) deleteInbox(key)
        }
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
            if (h.isData) return Outcome.DROPPED // 응답 비트(0b010)가 켜진 소형 프레임은 허용한다(X2)
            body = plain.copyOfRange(Frame.HEADER_LEN, plain.size)
        } catch (e: FrameException) {
            return Outcome.DROPPED
        } catch (e: IncompleteException) {
            return Outcome.DROPPED
        }
        noteDecryptSuccess(from)
        // 재전송 판정(6.7): (ke, request_id)가 마지막 처리값보다 커야 한다.
        if (!RelayCrypto.isFresh(local.lastSeen(from), ke, h.requestId.toULong())) return Outcome.DROPPED
        if (!RelayRoutes.allowed(type)) return Outcome.DROPPED // 6.6: 전화·화면은 중계 불가(작업 이어하기는 10차 결정 2로 허용)
        when (type) {
            MsgType.DEVICE_INFO -> onPeerInfo(from, h, body)
            MsgType.ERROR -> log("relay: peer error frame")
            else -> frameHandler?.let { runCatching { it.onFrame(from, type, h, body) } }
        }
        runCatching { local.recordSeen(from, ke, h.requestId.toULong()) }
        return Outcome.DONE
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
        val now = clock.nowMs()
        if (LinkSession.negotiate(l.protoMin, l.protoMax, info.protoMin, info.protoMax) == null) {
            synchronized(lock) { peersRt[from]?.versionBad = true } // 호환되지 않음: 화면에 안내
            publish(null)
            return
        }
        val reply: Boolean
        synchronized(lock) {
            val p = peersRt[from] ?: return
            p.infoRecvAt = now
            p.peerInfo = info
            p.versionBad = false // 호환되는 DEVICE_INFO를 받으면 '버전 안 맞음'을 푼다
            p.sendFailures = 0
            infoMem.getOrPut(from) { InfoMemory(null, null, null) }.also { it.recvAt = now; it.peerInfo = info }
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
            if (r.error == RtdbError.NETWORK || r.error == RtdbError.SERVER || r.error == RtdbError.THROTTLED) { pendingDeletes.add(key); log("relay: delete deferred") } else pendingDeletes.remove(key)
        }
    }

    /** 지우지 못한 항목을 다시 지운다. 실패가 이어지면 5초에서 5분까지 늘려 가며 쉰다(6.9.7-9, A7). */
    private fun retryDeletes(now: Long) {
        val keys = synchronized(lock) { pendingDeletes.toList() }
        if (keys.isEmpty()) { deleteFailures = 0; return }
        if (now < deleteRetryAt) return
        for (k in keys) deleteInbox(k)
        val still = synchronized(lock) { pendingDeletes.isNotEmpty() }
        if (still) { deleteFailures++; deleteRetryAt = now + minOf(300_000L, 5_000L shl (deleteFailures - 1).coerceIn(0, 6)) } else deleteFailures = 0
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
            val age = if (seen == null) null else serverNow() - seen
            // 6.9.6: 서버 시각보다 60초 넘게 미래인 last_seen은 시계·오프셋 오류이므로 믿지 않는다.
            val fresh = online && age != null && age <= timing.presenceFreshMs && age >= -60_000
            synchronized(lock) {
                if (fresh && !p.presenceFresh) { // 막 나타남: 곧바로 교환. 단 세션을 막 다시 시작했고 최근 교환을 기억하면 첫 관측은 그냥 넘어간다(X3)
                    if (p.restored) p.restored = false else { p.needSend = true; p.infoSendAttempts = 0 }
                }
                if (!fresh) {
                    // 이미 받은 상대 정보(infoRecvAt·peerInfo)는 지우지 않는다(X3). 다시 나타나면 우리 것만 새로 보낸다.
                    p.restored = false; p.lastInfoSentAt = null; p.needSend = true; p.infoSendAttempts = 0
                }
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
                if (now < p.nextSendAt) return@synchronized false // 보내기가 실패한 뒤 백오프 중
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
        val now = clock.nowMs()
        synchronized(lock) {
            val p = peersRt[peerId] ?: return@synchronized
            if (res == SendResult.OK) {
                p.lastInfoSentAt = now; p.needSend = false; p.infoSendAttempts++; p.sendFailures = 0; p.nextSendAt = NEVER
                infoMem.getOrPut(peerId) { InfoMemory(null, null, null) }.sentAt = now
            } else if (res == SendResult.NETWORK || res == SendResult.DENIED) {
                p.sendFailures++; p.nextSendAt = now + failureDelay(p.sendFailures, null) // 실패해도 매 tick 다시 올리지 않는다(A7)
            }
        }
    }

    internal enum class SendResult { OK, QUOTA, NETWORK, DENIED, NO_KEY, TOO_LARGE }

    /** 이 기기와 중계로 DEVICE_INFO 교환이 끝나 연결로 보는 상태인가(사용자에게 보낼 수 있는 길이 열려 있다). */
    fun isPeerConnected(peerId: String): Boolean = synchronized(lock) {
        val p = peersRt[peerId.lowercase()] ?: return@synchronized false
        isConnected(p, clock.nowMs())
    }

    /** 중계로 받아 둔 상대의 DEVICE_INFO(없으면 null). */
    fun peerInfo(peerId: String): DeviceInfo? = synchronized(lock) { peersRt[peerId.lowercase()]?.peerInfo }

    /**
     * 기능 프레임(작업 이어하기 등, [RelayRoutes]가 허용하는 유형)을 중계로 보낸다. 중계가 연결 상태가 아니면 보내지 않고
     * [RelaySendResult.NOT_CONNECTED]. 소형 사용량(건수·바이트)은 일반 메시지와 똑같이 센다(한도에 닿으면 [RelaySendResult.QUOTA]).
     * 네트워크를 쓰므로 메인 스레드에서 부르지 말 것.
     */
    fun sendFeatureFrame(peerId: String, type: MsgType, body: ByteArray): RelaySendResult {
        if (!RelayRoutes.allowed(type)) return RelaySendResult.ROUTE_NOT_ALLOWED
        if (!running || !isPeerConnected(peerId)) return RelaySendResult.NOT_CONNECTED
        return when (sendFrame(peerId.lowercase(), type, body)) {
            SendResult.OK -> RelaySendResult.OK
            SendResult.QUOTA -> RelaySendResult.QUOTA
            SendResult.NETWORK -> RelaySendResult.NETWORK
            SendResult.DENIED -> RelaySendResult.DENIED
            SendResult.NO_KEY -> RelaySendResult.NO_KEY
            SendResult.TOO_LARGE -> RelaySendResult.TOO_LARGE
        }
    }

    /** 중계 만료 시간: 페이지 넘기기는 낡은 주소가 뒤늦게 열리지 않게 5분, 그 ACK는 2분, 나머지는 기본(1시간). */
    private fun ttlFor(type: MsgType): Long = when (type) {
        MsgType.PAGE_HANDOFF -> timing.handoffTtlMs
        MsgType.PAGE_HANDOFF_ACK -> timing.handoffAckTtlMs
        else -> timing.messageTtlMs
    }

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
            val exp = serverNow() + ttlFor(type)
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
        val ym = monthKey() ?: return false // 서버 시각을 모르면 월을 확정하지 않는다(6.9.8)
        val r = call("GET", "v1/usage/$ym/small")
        if (!r.ok) { lastErr = r.error; handleFailure(r, "usage read"); return false }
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
        if (now < flushRetryAt && !force) return
        if (!flushUsage()) { flushFailures++; flushRetryAt = now + maxOf(10_000L, failureDelay(flushFailures, lastErr)) }
        else { flushFailures = 0; flushRetryAt = 0 }
    }

    /**
     * 모은 사용량을 `usage/{월}/small`에 더한다. REST에는 트랜잭션이 없으므로 ETag 조건부 쓰기(`if-match`)로 같은 효과를 낸다
     * (다른 기기가 먼저 썼으면 412로 거부돼 다시 읽고 더한다).
     */
    private fun flushUsage(): Boolean {
        val (pc, pb) = synchronized(lock) { pendingCount to pendingBytes }
        if (pc == 0L) return true
        val ym = monthKey() ?: return false // 서버 시각을 모르면 반영을 보류한다
        repeat(4) {
            val g = call("GET", "v1/usage/$ym/small", null, mapOf("X-Firebase-ETag" to "true"))
            if (!g.ok) { lastErr = g.error; handleFailure(g, "usage read"); return false }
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
        runCatching { local.update { it.copy(usageMonth = m, usageCount = c, usageBytes = b) } } // 비밀번호 등 다른 필드를 덮어쓰지 않는다(A6)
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
            RelayPhase.RATE_LIMITED -> RelayPeerReason.RATE_LIMITED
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
                p.versionBad -> RelayPeerView(id, RelayPeerState.BLOCKED, RelayPeerReason.VERSION_BAD)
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
