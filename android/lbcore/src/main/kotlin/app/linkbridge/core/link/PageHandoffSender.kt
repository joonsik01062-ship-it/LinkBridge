package app.linkbridge.core.link

import app.linkbridge.core.Header
import app.linkbridge.core.MsgType
import app.linkbridge.core.PageHandoff
import app.linkbridge.core.PageHandoffAck
import app.linkbridge.core.PageHandoffMsg
import app.linkbridge.core.relay.RelaySendResult
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** 보낸 결과. 화면은 이 값을 쉬운 한국어 문구로 바꿔 보인다. */
enum class HandoffOutcome {
    /** 노트북이 열었거나 화면에 보였다(ACK `shown:true`). */
    OPENED,

    /**
     * 노트북이 "확인 대기"(`state:"asked"`)로 답했다(처음 보는 사이트라 사용자 확인을 기다리는 중). 사용자가 고르면 같은 handoff_id의
     * 두 번째 ACK가 와서 [OPENED]/[DISMISSED]/[REJECTED]로 갱신된다(`onUpdate`).
     */
    CONFIRM_PENDING,

    /** 노트북 사용자가 확인 창에서 열지 않기를 골랐다(`state:"dismissed"`). */
    DISMISSED,

    /** 노트북이 열지 않았다(ACK `shown:false`). [HandoffResult.reason]에 사유. */
    REJECTED,

    /** 보냈지만 제한 시간(15초) 안에 ACK를 못 받았다. 열렸는지는 모른다. */
    SENT_NO_ACK,

    /** 연결되기를 15초 기다렸지만 노트북과 연결되지 않았다(공유 메뉴가 막 켜진 직후). 아무것도 보내지 않았다. 이 클래스가 아니라 앱의 기다림 로직이 만든다. */
    CONNECT_TIMEOUT,

    /** 직접 연결도 중계 연결도 없다(연결 대기 중). 아무것도 보내지 않았다. */
    NOT_CONNECTED,

    /** 주소가 규칙에 맞지 않는다([HandoffResult.urlProblem]). 아무것도 보내지 않았다. */
    INVALID_URL,

    /** 설정에서 '페이지 넘기기'를 껐다. */
    DISABLED,

    /** 상대가 DEVICE_INFO에서 `page_handoff` 기능을 알리지 않았다(앱이 낡았다). */
    UNSUPPORTED_BY_PEER,

    /** 이번 달 중계 한도에 닿았다. */
    QUOTA,

    /** 보내는 중 실패했다(네트워크·권한 거부·쓰기 오류). */
    SEND_FAILED,
}

/** 더 바뀔 수 있는 결과(확인 대기, 확인 못 함)가 아니라 끝난 결과인가. */
val HandoffOutcome.isFinal: Boolean get() = this != HandoffOutcome.CONFIRM_PENDING && this != HandoffOutcome.SENT_NO_ACK

enum class HandoffRoute { DIRECT, RELAY }

class HandoffResult(
    val outcome: HandoffOutcome,
    val route: HandoffRoute? = null,
    val handoffId: String? = null,
    /** 노트북이 ACK에 적은 사유(있을 때만, 64자 이내). */
    val reason: String? = null,
    val urlProblem: PageHandoff.UrlProblem? = null,
    /** 60초 안에 같은 주소를 이미 보내서 새로 보내지 않고 앞선 결과를 돌려준 것. */
    val duplicate: Boolean = false,
) {
    fun asDuplicate() = HandoffResult(outcome, route, handoffId, reason, urlProblem, true)
    override fun toString() = "HandoffResult($outcome, route=$route, dup=$duplicate)"
}

/** 직접(`lb/1`) 연결로 보내는 길. */
interface DirectPort {
    fun isConnected(deviceId: String): Boolean
    fun send(deviceId: String, type: MsgType, body: ByteArray): Boolean
}

/** 인터넷 중계로 보내는 길. */
interface RelayPort {
    fun isConnected(deviceId: String): Boolean
    fun send(deviceId: String, type: MsgType, body: ByteArray): RelaySendResult
}

/**
 * 웹 페이지 주소를 연결된 노트북으로 보낸다(PAGE_HANDOFF, 10차 결정 2: 직접 연결이 있으면 `lb/1`, 없으면 중계).
 *
 * - 보내기 전에 [PageHandoff.validateUrl]로 검증한다(규칙을 어기면 아무것도 보내지 않는다).
 * - 경로: 직접 연결 -> 중계 순. **연결이 없으면 기다리지 않고** [HandoffOutcome.NOT_CONNECTED]로 돌려준다.
 *   직접 쓰기가 실패하면 중계가 연결돼 있을 때 한 번 더 중계로 보낸다.
 * - 같은 기기에 같은 주소는 연타(끝난 요청은 [Timing.resolvedDedupeMs] 5초, 아직 진행 중이면 [Timing.dedupeMs] 60초) 안에 한 번만 보낸다: 그 안의 같은 요청은 앞선 요청의 결과를 기다려 돌려준다
 *   (`duplicate=true`). 실제로 전송에 성공한 요청만 기록하므로, 실패 뒤 다시 누르면 새 handoff_id(UUID)로 다시 보낸다.
 * - 보낸 뒤 ACK(`shown`)를 [Timing.ackWaitMs](15초)까지 기다린다. 못 받으면 [HandoffOutcome.SENT_NO_ACK].
 * - [sendPageHandoff]는 **블로킹**이다(최대 ACK 대기 시간). 메인 스레드에서 부르지 말 것.
 * - ACK는 [onFrame]으로 들어온다(직접 연결의 [LinkFrameHandler], 중계의 `RelayFrameHandler`가 모두 이쪽으로 넘긴다).
 */
class PageHandoffSender(
    private val direct: DirectPort,
    private val relay: RelayPort,
    /** 그 기기가 알린 기능 목록(직접 또는 중계의 DEVICE_INFO). 아직 모르면 null(그때는 막지 않고 보낸다). */
    private val peerFeatures: (String) -> List<String>? = { null },
    private val enabled: () -> Boolean = { true },
    private val clock: LinkClock = LinkClock.SYSTEM,
    private val timing: Timing = Timing(),
    private val newId: () -> String = { UUID.randomUUID().toString() },
    /** 결과를 기록하는 곳(설정의 지난 기록). 주소 전체가 아니라 호스트만 넘긴다. */
    private val onResult: (host: String, result: HandoffResult) -> Unit = { _, _ -> },
    /** "확인 대기" 뒤에 두 번째 ACK로 결과가 바뀔 때 부른다(설정의 지난 기록을 고치는 곳). 받은 스레드에서 불린다. */
    private val onUpdate: (host: String, result: HandoffResult) -> Unit = { _, _ -> },
) {
    /**
     * [followUpMs]: `asked` ACK를 받은 뒤 두 번째 ACK를 기다리는 시간. [lateAckMs]: 15초 안에 ACK가 없어 [HandoffOutcome.SENT_NO_ACK]를 돌려준 뒤에도
     * 같은 handoff_id의 늦은 ACK를 받아 주는 시간(보낸 때부터, 중계 보관 시간 5분과 같다). [maxPending]: 늦은 ACK·두 번째 ACK를 기다리며 남겨 두는
     * 대기자의 상한(넘으면 가장 오래된 것부터 버린다: 메모리가 새지 않게).
     */
    data class Timing(
        val ackWaitMs: Long = 15_000, val dedupeMs: Long = 60_000, val resolvedDedupeMs: Long = 5_000, val followUpMs: Long = 60_000,
        val lateAckMs: Long = 300_000, val maxPending: Int = 20,
    )

    private class Waiter(
        val id: String,
        val deviceId: String,
        val host: String,
        val sentAt: Long,
        val onUpdate: ((HandoffResult) -> Unit)?,
        val future: CompletableFuture<PageHandoffAck> = CompletableFuture(),
    ) {
        /** `asked`를 받은 시각(clock 기준)과 보낸 길. asked 전에는 null. 두 번째 ACK를 받거나 기한이 지나면 끝난다. */
        var askedAt: Long? = null
        @Volatile var route: HandoffRoute? = null
        var finished = false

        /** 15초 안에 ACK가 없었다(SENT_NO_ACK를 돌려줬다). 늦은 ACK를 [Timing.lateAckMs]까지 받는다. */
        var late = false

        /** 첫 결과(`onResult`)를 이미 알렸는가. 그 전에 온 갱신은 [pending]에 쌓아 두었다가 첫 결과 뒤에 차례로 알린다(순서가 뒤집히지 않게). */
        var reported = false
        val pending = ArrayList<HandoffResult>()
    }

    private class Sent(val sentAt: Long, val future: CompletableFuture<HandoffResult>)

    private val waiters = ConcurrentHashMap<String, Waiter>()
    private val sent = HashMap<String, Sent>()
    private val lock = Any()

    /** 중계·직접 연결이 받은 프레임을 넘긴다. PAGE_HANDOFF_ACK만 쓰고 나머지는 무시한다(PAGE_HANDOFF 받기는 다음 조각). */
    fun onFrame(peerId: String, type: MsgType, @Suppress("UNUSED_PARAMETER") header: Header, body: ByteArray) {
        if (type != MsgType.PAGE_HANDOFF_ACK) return
        val ack = runCatching { PageHandoffAck.parse(body) }.getOrNull() ?: return
        val w = waiters[ack.handoffId] ?: return
        if (!w.deviceId.equals(peerId, ignoreCase = true)) return // 다른 기기가 남의 요청에 답한 것은 무시
        // 결과를 반영하는 길은 이 한 곳이다: 판정과 알림을 같은 잠금 안에서 해서, 나중에 온 ACK가 항상 나중에 반영된다.
        synchronized(w) {
            if (w.finished) return
            val now = clock.nowMs()
            val route = w.route ?: HandoffRoute.DIRECT
            val at = w.askedAt
            when {
                w.late -> {
                    // 15초 안에 못 받은 ACK가 늦게 왔다. 보낸 지 5분이 지났으면 무시한다.
                    if (now - w.sentAt > timing.lateAckMs) { finish(w); return }
                    if (isAsked(ack)) {
                        w.late = false; w.askedAt = now // 이제부터는 두 번째 ACK를 기다린다
                    } else finish(w)
                    emit(w, fromAck(ack, route, ack.handoffId))
                }
                at != null -> {
                    // 두 번째 ACK: 기한 안이고 asked가 아닐 때만 결과를 갱신한다.
                    if (now - at > timing.followUpMs) { finish(w); return }
                    if (isAsked(ack)) return
                    finish(w)
                    emit(w, fromAck(ack, route, ack.handoffId))
                }
                w.future.isDone -> return // 첫 ACK는 이미 받았다(이 순간만 두 번째와 겹친 드문 경우는 무시)
                isAsked(ack) -> {
                    w.askedAt = now // 첫 결과(확인 대기)는 sendPageHandoff가 돌려주고, 이 대기자는 두 번째 ACK를 위해 남는다
                    w.future.complete(ack)
                }
                else -> w.future.complete(ack)
            }
        }
    }

    private fun finish(w: Waiter) {
        w.finished = true
        waiters.remove(w.id, w)
    }

    /** [w]의 잠금 안에서 부른다. 첫 결과가 아직 안 알려졌으면 쌓아 두고, 아니면 바로 알린다. */
    private fun emit(w: Waiter, r: HandoffResult) {
        if (!w.reported) { w.pending.add(r); return }
        runCatching { w.onUpdate?.invoke(r) }
        runCatching { onUpdate(w.host, r) }
    }

    /** 첫 결과를 알린 뒤 부른다: 그 사이에 쌓인 갱신을 순서대로 알린다. */
    private fun markReported(w: Waiter) {
        synchronized(w) {
            w.reported = true
            val list = w.pending.toList()
            w.pending.clear()
            for (r in list) emit(w, r)
        }
    }

    /** 늦은 ACK·두 번째 ACK를 기다리며 남아 있는 대기자 수(시험·점검용). */
    internal fun pendingCount(): Int = waiters.values.count { synchronized(it) { !it.finished && (it.late || it.askedAt != null) } }

    fun sendPageHandoff(
        deviceId: String,
        url: String,
        title: String? = null,
        source: String = PageHandoff.SOURCE_SHARE_BUTTON,
        app: String? = null,
        /**
         * 결과가 [HandoffOutcome.CONFIRM_PENDING]이었을 때, 노트북 사용자가 고른 뒤 도착한 두 번째 ACK(같은 handoff_id)의 최종 결과를
         * 받는다(asked 뒤 [Timing.followUpMs]까지, 받은 스레드에서 불린다). 최종 결과가 [HandoffOutcome.OPENED]/[HandoffOutcome.DISMISSED]/[HandoffOutcome.REJECTED]다.
         */
        onUpdate: ((HandoffResult) -> Unit)? = null,
    ): HandoffResult {
        require(source in PageHandoff.SOURCES) { "알 수 없는 source" }
        val host = PageHandoff.displayHost(url)
        fun done(r: HandoffResult): HandoffResult { runCatching { onResult(host, r) }; return r }
        if (!enabled()) return done(HandoffResult(HandoffOutcome.DISABLED))
        val check = PageHandoff.validateUrl(url)
        if (!check.ok) return done(HandoffResult(HandoffOutcome.INVALID_URL, urlProblem = check.problem))
        val dev = deviceId.lowercase()
        val key = "$dev\n$url"

        // 같은 주소를 60초 안에 이미 보냈다(또는 보내는 중): 새로 보내지 않고 그 결과를 기다려 돌려준다.
        val mine = CompletableFuture<HandoffResult>()
        val earlier: Sent? = synchronized(lock) {
            val now = clock.nowMs()
            // 연타(5초 안)만 막는다. 앞선 요청이 이미 끝났으면(열었어요·열지 않았어요 등) 같은 페이지를 일부러 다시 보내는 것이므로 새로 보낸다.
            // 아직 진행 중(확인 대기·결과 기다림)인 같은 주소만 60초 동안 하나로 합친다.
            fun live(e: Sent) = now - e.sentAt < (if (e.future.isDone) timing.resolvedDedupeMs else timing.dedupeMs)
            sent.entries.removeIf { !live(it.value) && it.value.future.isDone }
            val e = sent[key]
            if (e != null && live(e)) e else {
                sent[key] = Sent(now, mine); null
            }
        }
        if (earlier != null) {
            val r = try {
                earlier.future.get(timing.ackWaitMs + 5_000, TimeUnit.MILLISECONDS)
            } catch (e: Exception) {
                HandoffResult(HandoffOutcome.SENT_NO_ACK)
            }
            return r.asDuplicate() // 기록(onResult)은 처음 요청이 이미 했다
        }

        var waiter: Waiter? = null
        val result = try {
            transmitAndWait(dev, url, title, source, app, host, onUpdate) { waiter = it }
        } catch (t: Throwable) {
            HandoffResult(HandoffOutcome.SEND_FAILED)
        }
        // 실제로 전송에 성공하지 못한 요청은 기록에서 지운다(곧바로 다시 눌러 새로 보낼 수 있게).
        val transmitted = result.handoffId != null && result.outcome !in NOT_TRANSMITTED
        synchronized(lock) {
            if (!transmitted && sent[key]?.future === mine) sent.remove(key)
            sweepPending(clock.nowMs())
        }
        mine.complete(result)
        val r = done(result)
        waiter?.let { markReported(it) } // 첫 결과를 알린 뒤에야 그 사이에 온 갱신을 알린다
        return r
    }

    /** 기한이 지난 대기자를 치우고, 남은 대기자가 [Timing.maxPending]을 넘으면 가장 오래된 것부터 버린다. [lock] 안에서 부른다. */
    private fun sweepPending(now: Long) {
        for (w in waiters.values.toTypedArray()) synchronized(w) {
            val expired = (w.askedAt?.let { now - it > timing.followUpMs } == true) || (w.late && now - w.sentAt > timing.lateAckMs)
            if (expired) finish(w)
        }
        val kept = waiters.values.filter { synchronized(it) { !it.finished && (it.late || it.askedAt != null) } }.sortedBy { it.sentAt }
        for (w in kept.take((kept.size - timing.maxPending).coerceAtLeast(0))) synchronized(w) { finish(w) }
    }

    private fun transmitAndWait(
        dev: String, url: String, title: String?, source: String, app: String?, host: String, onUpdate: ((HandoffResult) -> Unit)?,
        registered: (Waiter) -> Unit,
    ): HandoffResult {
        val directUp = direct.isConnected(dev)
        val relayUp = !directUp && relay.isConnected(dev)
        if (!directUp && !relayUp) return HandoffResult(HandoffOutcome.NOT_CONNECTED)
        // 상대가 기능 목록을 알렸는데 page_handoff가 없으면 보내지 않는다. 목록이 비어 있으면(기능을 아직 알리지 않는 앱) 막지 않고 보낸다.
        val feats = peerFeatures(dev)
        if (feats != null && feats.isNotEmpty() && PageHandoff.FEATURE !in feats) return HandoffResult(HandoffOutcome.UNSUPPORTED_BY_PEER)

        val id = newId().lowercase()
        val body = PageHandoffMsg(id, url, PageHandoff.cleanTitle(title), source, app?.take(PageHandoff.MAX_APP_CHARS)).toBytes()
        val waiter = Waiter(id, dev, host, clock.nowMs(), onUpdate)
        registered(waiter)
        waiters[id] = waiter // 보내기 전에 등록한다(ACK가 아주 빨리 와도 놓치지 않게)
        var keep = false
        try {
            var route: HandoffRoute? = null
            var failure = HandoffOutcome.SEND_FAILED
            if (directUp && direct.send(dev, MsgType.PAGE_HANDOFF, body)) route = HandoffRoute.DIRECT
            if (route == null && (relayUp || (directUp && relay.isConnected(dev)))) {
                when (relay.send(dev, MsgType.PAGE_HANDOFF, body)) {
                    RelaySendResult.OK -> route = HandoffRoute.RELAY
                    RelaySendResult.QUOTA -> failure = HandoffOutcome.QUOTA
                    RelaySendResult.NOT_CONNECTED -> failure = HandoffOutcome.NOT_CONNECTED
                    else -> failure = HandoffOutcome.SEND_FAILED
                }
            }
            if (route == null) return HandoffResult(failure, handoffId = null)
            waiter.route = route
            val ack = try {
                waiter.future.get(timing.ackWaitMs, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                lateOrAck(waiter) ?: run { keep = true; return HandoffResult(HandoffOutcome.SENT_NO_ACK, route, id) }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                lateOrAck(waiter) ?: run { keep = true; return HandoffResult(HandoffOutcome.SENT_NO_ACK, route, id) }
            }
            // asked면 대기자를 남겨 두 번째 ACK를 받는다(onFrame이 끝낸다).
            keep = synchronized(waiter) { waiter.askedAt != null && !waiter.finished }
            return fromAck(ack, route, id)
        } finally {
            if (!keep) waiters.remove(id)
        }
    }

    /** 15초가 지났다: 그 순간에 ACK가 이미 들어왔으면 그것을 돌려주고, 아니면 이 대기자를 "늦은 ACK 대기"로 바꾸고 null. */
    private fun lateOrAck(w: Waiter): PageHandoffAck? = synchronized(w) {
        if (w.future.isDone) w.future.getNow(null) else { w.late = true; null }
    }

    private fun isAsked(ack: PageHandoffAck) = ack.state == STATE_ASKED

    /**
     * ACK 해석. `state`가 있으면 그 값: opened·duplicate=열었어요, asked=확인 대기, dismissed=열지 않았어요, rejected·disabled=열지 못했어요.
     * state가 없거나 모르는 값이면 `shown`만 본다(true=열었어요, false=열지 못했어요).
     */
    private fun fromAck(ack: PageHandoffAck, route: HandoffRoute, id: String): HandoffResult = when (ack.state) {
        STATE_ASKED -> HandoffResult(HandoffOutcome.CONFIRM_PENDING, route, id, ack.reason)
        "dismissed" -> HandoffResult(HandoffOutcome.DISMISSED, route, id, ack.reason)
        "disabled" -> HandoffResult(HandoffOutcome.REJECTED, route, id, ack.reason ?: "disabled")
        "rejected" -> HandoffResult(HandoffOutcome.REJECTED, route, id, ack.reason)
        "opened", "duplicate" -> HandoffResult(HandoffOutcome.OPENED, route, id)
        else -> if (ack.shown) HandoffResult(HandoffOutcome.OPENED, route, id) else HandoffResult(HandoffOutcome.REJECTED, route, id, ack.reason)
    }

    companion object {
        /** 보낸 적이 없는(handoffId 없음) 결과들. 기록하지 않는다. */
        private val NOT_TRANSMITTED = setOf(
            HandoffOutcome.NOT_CONNECTED, HandoffOutcome.UNSUPPORTED_BY_PEER, HandoffOutcome.QUOTA, HandoffOutcome.SEND_FAILED,
            HandoffOutcome.INVALID_URL, HandoffOutcome.DISABLED, HandoffOutcome.CONNECT_TIMEOUT,
        )

        const val STATE_ASKED = "asked"
    }
}
