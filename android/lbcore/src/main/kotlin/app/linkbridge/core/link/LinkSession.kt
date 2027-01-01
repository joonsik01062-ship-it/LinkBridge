package app.linkbridge.core.link

import app.linkbridge.core.Bytes
import app.linkbridge.core.ConnState
import app.linkbridge.core.DeviceInfo
import app.linkbridge.core.ErrorCode
import app.linkbridge.core.Frame
import app.linkbridge.core.FrameException
import app.linkbridge.core.Header
import app.linkbridge.core.Message
import app.linkbridge.core.MsgType
import app.linkbridge.core.PairChannel
import app.linkbridge.core.PairedDevice
import app.linkbridge.core.RequestIdCounter
import app.linkbridge.core.errorBody
import app.linkbridge.core.reasonBody
import java.io.IOException
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

/** 세션이 매니저에게 알리는 것. 모두 세션의 읽기 스레드에서 불린다. */
interface LinkSessionHooks {
    /** DEVICE_INFO 교환이 끝났다(상대 정보 검증 통과). */
    fun onEstablished(session: LinkSession, info: DeviceInfo) {}

    /** 연결 중 상대가 DEVICE_INFO를 다시 보내 기능 목록(허용 스위치)이 바뀌었다(규격 2.2 "연결 중 재전송"). [LinkSession.peerInfo]는 이미 새 값이다. */
    fun onPeerInfoUpdated(session: LinkSession, info: DeviceInfo) {}

    /** 상대의 UNPAIR를 받았다. 저장소 처리(중복 제거·epoch·삭제)를 하고 결과를 돌려준다. ACK는 세션이 보낸다. */
    fun onUnpair(session: LinkSession, msg: UnpairMsg): ReceivedUnpair

    /** PONG을 받았다([rttMs]는 가짜 시계 기준일 수 있다). */
    fun onPong(session: LinkSession, rttMs: Long) {}

    /**
     * [LinkFrames.IN] 허용 목록의 기능 프레임(PAGE_HANDOFF, PAGE_HANDOFF_ACK)을 받았다. 처리했으면 true.
     * false(기본)이면 세션이 "협상되지 않은 기능"으로 보고 요청에는 5003으로 답한다.
     */
    fun onFrame(session: LinkSession, type: MsgType, header: Header, payload: ByteArray): Boolean = false
}

/**
 * `lb/1` 연결(인증 뒤)에서 기능 프레임을 주고받는 허용 목록. 중계의 허용 목록은 [app.linkbridge.core.relay.RelayRoutes]에 따로 있고,
 * 작업 이어하기(PAGE_HANDOFF·ACK)는 직접과 중계 모두에서 허용이다(10차 결정 2, 규격 6.6 개정).
 */
object LinkFrames {
    /** 화면 공유·원격 조작(5단계, 규격 2.7): 직접 연결에서만. 영상(SCREEN_DATA)은 데이터 채널 프레임이다. */
    val SCREEN: Set<MsgType> = setOf(
        MsgType.SCREEN_START_REQUEST, MsgType.SCREEN_START_ACCEPT, MsgType.SCREEN_STOP, MsgType.SCREEN_STATUS,
        MsgType.SCREEN_DATA, MsgType.INPUT_EVENT,
        MsgType.SCREEN_CURSOR, MsgType.SCREEN_CLOCK_PING, MsgType.SCREEN_CLOCK_PONG, MsgType.SCREEN_FRAME_TIMING, // 규격 2.40
    )

    /** 화면 나누기(창 배치, 규격 2.9): 직접 연결에서만. */
    val LAYOUT: Set<MsgType> = setOf(
        MsgType.LAYOUT_LIST_REQUEST, MsgType.LAYOUT_LIST, MsgType.LAYOUT_APPLY, MsgType.LAYOUT_RESULT, MsgType.LAYOUT_UNDO,
    )

    /** 웹 조작(규격 2.10): 폰이 보내는 요청과 노트북이 돌려주는 결과. 직접 연결에서만. */
    val WEB_OUT: Set<MsgType> = setOf(MsgType.WEB_TABS_REQUEST, MsgType.WEB_CMD)
    val WEB_IN: Set<MsgType> = setOf(MsgType.WEB_TABS, MsgType.WEB_RESULT)

    /** 빠른 전달(규격 2.11): 폰이 보내는 요청과 노트북이 돌려주는 결과. 직접 연결에서만. */
    val QUICK_OUT: Set<MsgType> = setOf(MsgType.QUICK_SEND)
    val QUICK_IN: Set<MsgType> = setOf(MsgType.QUICK_RESULT)
    /** 소리 넘겨받기: 폰이 보내는 요청·상태와 노트북이 보내는 응답·소리 조각. 직접 연결에서만. */
    val AUDIO_OUT: Set<MsgType> = setOf(MsgType.AUDIO_START_REQUEST, MsgType.AUDIO_STOP, MsgType.AUDIO_STATE)
    val AUDIO_IN: Set<MsgType> = setOf(MsgType.AUDIO_START_ACCEPT, MsgType.AUDIO_STOP, MsgType.AUDIO_DATA)
    /** 안전 금고(규격 2.11): 폰이 보내는 요청과 노트북이 보내는 알림·자료. 직접 연결에서만. */
    val VAULT_OUT: Set<MsgType> = setOf(MsgType.VAULT_STATUS_REQUEST, MsgType.VAULT_WANT, MsgType.VAULT_RESTORE, MsgType.VAULT_PIN)
    val VAULT_IN: Set<MsgType> = setOf(MsgType.VAULT_STATUS, MsgType.VAULT_OFFER, MsgType.VAULT_DATA, MsgType.VAULT_RESTORE_RESULT)
    /** 노트북 지킴이·상태(제작팀 B, 규격 2.20): 폰이 보내는 요청·결정과 노트북이 보내는 상태·경보. 직접 연결에서만. */
    val TOOLS_B_OUT: Set<MsgType> = setOf(
        MsgType.GUARD_CMD, MsgType.WATCH_CMD, MsgType.PERF_CMD, MsgType.POWER_CMD, MsgType.FOCUS_STATE, MsgType.APPROVAL_DECISION, MsgType.SCHED_CMD,
    )
    val TOOLS_B_IN: Set<MsgType> = setOf(
        MsgType.GUARD_STATE, MsgType.WATCH_STATE, MsgType.PERF_STATE, MsgType.POWER_STATE, MsgType.RESCUE_DATA, MsgType.FOCUS_CTL,
        MsgType.APPROVAL_REQUEST, MsgType.APPROVAL_CANCEL, MsgType.SCHED_STATE,
    )
    /** 글과 명령 실행(규격 2.21): 폰이 보내는 요청과 노트북이 돌려주는 상태·결과. 직접 연결에서만. */
    val CMD_OUT: Set<MsgType> = setOf(MsgType.CMD_REQ)
    val CMD_IN: Set<MsgType> = setOf(MsgType.CMD_STATE)
    /** 말로 조작: 폰이 보내는 단계 목록과 노트북이 돌려주는 진행 상태. 직접 연결에서만. */
    val VOICE_OUT: Set<MsgType> = setOf(MsgType.VOICE_RUN, MsgType.VOICE_NOTE)
    val VOICE_IN: Set<MsgType> = setOf(MsgType.VOICE_STATE, MsgType.VOICE_PIC)
    /** 노트북에서 복사한 글: 받기만 한다. 직접 연결에서만. */
    val CLIP_IN: Set<MsgType> = setOf(MsgType.CLIP_PUSH)
    /** 노트북에서 폰의 사진·영상 보기: 노트북이 묻고 폰이 답한다. 직접 연결에서만. */
    val MEDIA_IN: Set<MsgType> = setOf(MsgType.MEDIA_REQ)
    val MEDIA_OUT: Set<MsgType> = setOf(MsgType.MEDIA_RES)
    /** 작업 바통·타임캡슐·동작 녹화(제작팀 D, 규격 2.24): 폰이 보내는 명령과 노트북이 돌려주는 상태. 직접 연결에서만. */
    val CAPSULE_OUT: Set<MsgType> = setOf(MsgType.CAPSULE_CMD)
    val CAPSULE_IN: Set<MsgType> = setOf(MsgType.CAPSULE_STATE)
    /** 내 자료 찾기·질문·화면 조준(규격 2.25): 폰이 보내는 요청과 노트북이 돌려주는 결과·덩어리. 직접 연결에서만. */
    val FIND_OUT: Set<MsgType> = setOf(MsgType.FIND_REQ, MsgType.SNAP_REQ, MsgType.BLOB_REQ)
    val FIND_IN: Set<MsgType> = setOf(MsgType.FIND_RES, MsgType.SNAP_RES, MsgType.BLOB_RES)
    /** 완성 라운드(규격 2.30~2.35). BIG_PUSH는 노트북이 먼저 보내는 받기 제안이다. */
    val FIN_OUT: Set<MsgType> = setOf(MsgType.BIG_REQ, MsgType.VAULT_ADMIN, MsgType.MACRO_CMD, MsgType.SUMMON_REQ)
    val FIN_IN: Set<MsgType> = setOf(MsgType.BIG_RES, MsgType.BIG_PUSH, MsgType.VAULT_ADMIN_RES, MsgType.MACRO_STATE, MsgType.SUMMON_RES)
    /** 통합 입력(규격 2.11): 폰이 보내는 것과 받는 것. 직접 연결에서만. 입력 자체는 INPUT_EVENT(SCREEN)로 온다. */
    val UNI_OUT: Set<MsgType> = setOf(MsgType.UNI_ACCEPT, MsgType.UNI_FOCUS, MsgType.UNI_STATE, MsgType.UNI_BEAT, MsgType.UNI_STOP, MsgType.UNI_CLIP)
    val UNI_IN: Set<MsgType> = setOf(MsgType.UNI_START, MsgType.UNI_FOCUS, MsgType.UNI_BEAT, MsgType.UNI_STOP, MsgType.UNI_CLIP)
    val UNI: Set<MsgType> = UNI_IN + UNI_OUT

    /** 필요할 때만 켜기(제작팀 N): 폰이 보내는 것(문의)과 받는 것(노트북 상태·MAC). 직접 연결에서만. */
    val STANDBY_OUT: Set<MsgType> = setOf(MsgType.STANDBY_CMD)
    val STANDBY_IN: Set<MsgType> = setOf(MsgType.STANDBY_STATE)
    /** 알림 닫기·답장(규격 2.6): 폰은 닫기(DISMISS)를 보내고 노트북의 닫기·답장을 받는다. 중계도 허용(종단 암호화). */
    val NOTIF_SYNC_IN: Set<MsgType> = setOf(MsgType.NOTIFICATION_DISMISS, MsgType.NOTIFICATION_REPLY)

    /** 이 세션이 [LinkSession.sendFrame]으로 보낼 수 있는 유형. */
    val OUT: Set<MsgType> = setOf(MsgType.PAGE_HANDOFF, MsgType.PAGE_HANDOFF_ACK, MsgType.NOTIFICATION, MsgType.NOTIFICATION_DISMISS, MsgType.NOTIFICATION_REPLY, MsgType.SCREEN_ACK) + STANDBY_OUT + LinkFrames.SCREEN + LinkFrames.LAYOUT + WEB_OUT + QUICK_OUT + AUDIO_OUT + VAULT_OUT + TOOLS_B_OUT + CMD_OUT + VOICE_OUT + CAPSULE_OUT + UNI_OUT + FIND_OUT + FIN_OUT + MEDIA_OUT

    /** 받으면 [LinkSessionHooks.onFrame]에 넘기는 유형. */
    val IN: Set<MsgType> = setOf(MsgType.PAGE_HANDOFF, MsgType.PAGE_HANDOFF_ACK, MsgType.SCREEN_ACK) + STANDBY_IN + NOTIF_SYNC_IN + LinkFrames.SCREEN + LinkFrames.LAYOUT + WEB_IN + QUICK_IN + AUDIO_IN + VAULT_IN + TOOLS_B_IN + CMD_IN + VOICE_IN + CAPSULE_IN + UNI_IN + FIND_IN + FIN_IN + CLIP_IN + MEDIA_IN

}

/**
 * `lb/1` 연결 하나(규격 1.4, 2.2, 4.6, 4.7). TLS 지문 고정을 통과한 채널 위에서 DEVICE_INFO 교환, PING/PONG, BYE, UNPAIR를
 * 처리한다. [run]은 블로킹이므로 전용 스레드에서 부르고, 어떤 경우에도 채널(소켓)을 닫고 끝난다.
 *
 * - 양쪽이 연결 직후 DEVICE_INFO를 먼저 보낸다. 받는 쪽은 첫 프레임으로 DEVICE_INFO 또는 UNPAIR를 받을 수 있다(4.7).
 * - 프레임 허용 목록은 [ConnState]를 그대로 쓴다(Rust `core/src/frame.rs`와 같다). DEVICE_INFO 교환 뒤에도 이 단계에서
 *   협상된 기능이 없으므로 알려진 다른 유형은 ERR_UNKNOWN_TYPE(1005, 연결 유지)으로 답하고 본문은 버린다(8장 4항).
 * - request_id는 **연결 단위로** 늘어나야 한다(1.2, 교차 연결 결정): 연결 시작 때 기기별 하한([initialPeerRid])과 한 번 비교하고,
 *   그 뒤에는 이 연결 안에서만 단조 증가를 본다. 마지막으로 처리한 값은 [lastPeerRid]로 매니저가 하한으로 이어 받아 둔다.
 * - ERROR 프레임은 응답 비트를 켜고 `in_reply_to`에 대상 request_id를 싣는다(대상이 없으면 "0").
 * - 시간 판단은 [clock]만 쓴다(가짜 시계 시험). 헤더·본문 수신 제한만 실제 시간이다(슬로우로리스 방어).
 */
class LinkSession(
    private val channel: PairChannel,
    private val localDeviceId: String,
    /** 이 연결의 상대(등록된 기기). 보류 UNPAIR 전달 연결이면 null. */
    val peer: PairedDevice?,
    val outgoing: Boolean,
    private val requestIds: RequestIdCounter,
    private val localInfo: () -> DeviceInfo,
    private val clock: LinkClock,
    private val policy: () -> PingPolicy,
    private val timeouts: LinkTimeouts,
    private val hooks: LinkSessionHooks,
    /** 있으면 "보류 UNPAIR 전달" 연결: 첫 프레임으로 UNPAIR만 보내고 ACK를 기다린다(4.7.3). */
    private val delivery: PendingUnpair? = null,
    initialPeerRid: ULong? = null,
    /** 있으면 "ACK 전용" 연결(규격 4.7-9): 이미 해제를 받은 기기가 같은 UNPAIR를 다시 보내러 온 것. ACK만 하고 닫는다. */
    private val ackOnly: AckOnlyPeer? = null,
) {
    private val myId = Bytes.uuidToBytes(localDeviceId)
    private val peerIdBytes: ByteArray? = (peer?.deviceId ?: delivery?.deviceId ?: ackOnly?.deviceId)?.let { Bytes.uuidToBytes(it) }
    private val writeLock = ReentrantLock()
    private val closeRequested = AtomicBoolean(false)

    @Volatile private var closeReason: String? = null
    private val random = SecureRandom()

    private var state = ConnState.NORMAL_FIRST_FRAME
    private var lastRid: ULong? = initialPeerRid

    @Volatile var peerInfo: DeviceInfo? = null
        private set

    @Volatile var establishedAtMs: Long = 0
        private set

    val isEstablished: Boolean get() = peerInfo != null

    /** 마지막으로 처리한 상대 request_id(다음 연결이 이어 받는다). */
    @Volatile var lastPeerRid: ULong? = initialPeerRid
        private set

    @Volatile var lastRttMs: Long = -1
        private set

    /** 이 세션이 만들어진 시각(매니저가 "새 연결 우선"을 판단하는 데 쓴다). */
    val createdMs: Long = clock.nowMs()

    // PING/PONG 상태(읽기 스레드 전용). 미응답 PING은 하나만 추적한다.
    private val heartbeat = Heartbeat(createdMs, policy().intervalMs, policy().timeoutMs)

    /** 쓰기가 시작된 시각([clock] 기준, 0이면 쓰는 중이 아님). 쓰기가 막힌 연결을 다른 스레드가 알아보는 데 쓴다. */
    @Volatile private var writeStartedAt = 0L

    /** 쓰기가 [limitMs] 넘게 끝나지 않으면 연결을 닫고 true(tick 스레드의 워치독, 규격 1.4 쓰기 시간 제한). */
    fun closeIfWriteStuck(limitMs: Long): Boolean {
        val t = writeStartedAt
        if (t == 0L || clock.nowMs() - t < limitMs) return false
        close(null)
        return true
    }

    /** 인증 뒤에 잘못된(비치명) 프레임이 이만큼 쌓이면 끊는다(Rust `MAX_BAD_FRAMES`와 같다). */
    private var badFrames = 0

    private class AckWait(val unpairId: String, val future: CompletableFuture<Boolean>)

    private val ackWaits = ConcurrentHashMap<ULong, AckWait>()

    private class InFrame(val header: Header, val type: MsgType, val payload: ByteArray)

    /** 헤더·본문 수신 제한만 실제 시간(슬로우로리스 방어)이다. 그 밖의 판단은 모두 [clock]이다. */
    private fun mono() = System.nanoTime() / 1_000_000

    // ───────────────────────── 보내기 ─────────────────────────

    /** 프레임 하나를 보낸다. 다른 스레드와 겹치지 않게 잠금을 잡는다. 보낸 request_id를 돌려준다. */
    private fun send(type: MsgType, body: ByteArray, response: Boolean = false): Long {
        writeLock.lock()
        try {
            val rid = requestIds.next()
            val flags = (if (response) Frame.FLAG_RESPONSE else 0) or (if (type.isData) Frame.FLAG_DATA else 0)
            val h = Header(flags, type.value, myId, rid, body.size.toLong())
            writeStartedAt = clock.nowMs().coerceAtLeast(1)
            try {
                channel.output.write(h.encode() + body)
                channel.output.flush()
            } finally {
                writeStartedAt = 0
            }
            return rid
        } finally {
            writeLock.unlock()
        }
    }

    /**
     * 기능 프레임([LinkFrames.OUT])을 보낸다. DEVICE_INFO 교환이 끝난 연결에서만 되고, 목록에 없는 유형이나 닫힌 연결이면
     * 보내지 않고 null. 성공하면 보낸 request_id. 쓰기 오류는 연결을 닫지 않고 null(읽기 스레드가 끊김을 알아챈다).
     */
    fun sendFrame(type: MsgType, body: ByteArray, response: Boolean = false): Long? {
        if (type !in LinkFrames.OUT || !isEstablished || closeRequested.get()) return null
        return try { send(type, body, response) } catch (e: IOException) { null }
    }

    /** ERROR는 응답 비트를 켜고 `in_reply_to`를 싣는다(대상 요청이 없으면 0, 결정 F). */
    private fun trySendError(code: ErrorCode, inReplyTo: Long, message: String) {
        runCatching { send(MsgType.ERROR, errorBody(code, inReplyTo, message), response = true) }
    }

    /**
     * 연결을 닫는다(다른 스레드에서 불러도 된다). [reason]이 있으면 먼저 BYE를 보내 본다(권장 값: `user_quit`, `bg_off`,
     * `shutdown`, `unpair`; 2.2). 잠금이 잡혀 있으면(쓰기가 막힌 연결) BYE를 포기하고 바로 닫는다.
     */
    fun close(reason: String? = null) {
        if (!closeRequested.compareAndSet(false, true)) return
        closeReason = reason ?: "local"
        try {
            if (reason != null && writeLock.tryLock(200, TimeUnit.MILLISECONDS)) {
                try {
                    runCatching {
                        val rid = requestIds.next()
                        val body = reasonBody(reason)
                        channel.output.write(Header(0, MsgType.BYE.value, myId, rid, body.size.toLong()).encode() + body)
                        channel.output.flush()
                    }
                } finally {
                    writeLock.unlock()
                }
            }
        } finally {
            byeDone.countDown()
        }
        runCatching { channel.close() }
    }

    /** [close]가 BYE 보내기를 마쳤다(보냈거나 포기했다). 읽기 스레드가 그 전에 채널을 닫아 BYE가 사라지는 것을 막는다. */
    private val byeDone = CountDownLatch(1)

    /**
     * UNPAIR를 보낸다(4.7.2). DEVICE_INFO 교환이 끝난 연결에서만 쓴다. 상대의 ACK(`ok:true`)가 오면 true로 끝나고,
     * 연결이 끝나거나 [timeouts]의 ACK 제한이 지나면 false. 호출 스레드를 막지 않고 Future를 돌려준다.
     */
    fun sendUnpair(msg: UnpairMsg): CompletableFuture<Boolean> {
        val fut = CompletableFuture<Boolean>()
        if (!isEstablished || closeRequested.get()) {
            fut.complete(false); return fut
        }
        try {
            writeLock.lock()
            try {
                val rid = requestIds.next()
                val body = msg.toBytes()
                // ACK 대기 등록을 쓰기보다 먼저 한다(응답이 아주 빨리 와도 놓치지 않게).
                ackWaits[rid.toULong()] = AckWait(msg.unpairId, fut)
                try {
                    writeStartedAt = clock.nowMs().coerceAtLeast(1)
                    channel.output.write(Header(0, MsgType.UNPAIR.value, myId, rid, body.size.toLong()).encode() + body)
                    channel.output.flush()
                } catch (e: IOException) {
                    ackWaits.remove(rid.toULong())
                    throw e
                } finally {
                    writeStartedAt = 0
                }
            } finally {
                writeLock.unlock()
            }
        } catch (e: Exception) {
            fut.complete(false)
        }
        return fut.orTimeout(timeouts.unpairAckMs, TimeUnit.MILLISECONDS).exceptionally { false }
    }

    // ───────────────────────── 읽기 ─────────────────────────

    private fun readExact(buf: ByteArray, off: Int, len: Int, deadlineMono: Long) {
        var p = 0
        while (p < len) {
            val left = deadlineMono - mono()
            if (left <= 0) throw FrameException(ErrorCode.ERR_TIMEOUT)
            channel.setReadTimeout(left.coerceIn(1, Int.MAX_VALUE.toLong()).toInt())
            val n = try {
                channel.input.read(buf, off + p, len - p)
            } catch (e: SocketTimeoutException) {
                throw FrameException(ErrorCode.ERR_TIMEOUT)
            }
            if (n < 0) throw EofException()
            p += n
        }
    }

    private class EofException : IOException("EOF")

    /**
     * 프레임 하나를 읽는다(1.4 순서: magic 즉시 확인 -> 길이 -> 허용 유형 -> 본문 -> request_id). [waitMs] 안에 첫 바이트가
     * 오지 않으면 null(타이머를 다시 보라는 뜻). 모르는 유형(인증 후)은 본문을 버리고 1005를 보낸 뒤 null.
     */
    private fun readFrame(waitMs: Long, st: ConnState): InFrame? {
        val hdr = ByteArray(Frame.HEADER_LEN)
        channel.setReadTimeout(waitMs.coerceIn(1, Int.MAX_VALUE.toLong()).toInt())
        val first = try {
            channel.input.read()
        } catch (e: SocketTimeoutException) {
            return null
        }
        if (first < 0) throw EofException()
        hdr[0] = first.toByte()
        if (hdr[0] != Frame.MAGIC[0]) throw FrameException(ErrorCode.ERR_BAD_MAGIC) // 34바이트를 기다리지 않는다
        val preAuth = st.isPreAuth
        val hdrDeadline = mono() + (if (preAuth) timeouts.preAuthHeaderMs else timeouts.frameMs)
        readExact(hdr, 1, 1, hdrDeadline)
        if (hdr[1] != Frame.MAGIC[1]) throw FrameException(ErrorCode.ERR_BAD_MAGIC)
        readExact(hdr, 2, Frame.HEADER_LEN - 2, hdrDeadline)
        val h = Header.decode(hdr)
        val bodyDeadline = { mono() + (if (preAuth) timeouts.preAuthBodyMs else timeouts.frameMs) }
        val type = try {
            h.validate(st) // 길이는 본문을 읽기 전에, 인증 전 허용 유형도 여기서
        } catch (e: FrameException) {
            if (e.error == ErrorCode.ERR_UNKNOWN_TYPE && !preAuth) {
                skip(h.length, bodyDeadline())
                heartbeat.onRx(clock.nowMs())
                trySendError(ErrorCode.ERR_UNKNOWN_TYPE, h.requestId, "unknown type")
                return null
            }
            throw e
        }
        val body = ByteArray(h.length.toInt())
        readExact(body, 0, body.size, bodyDeadline())
        // 보낸 기기는 이 연결의 상대여야 한다.
        peerIdBytes?.let { if (!it.contentEquals(h.senderId)) throw FrameException(ErrorCode.ERR_AUTH_FAILED) }
        // 직접 경로: 상대 request_id는 늘어나야 한다(1.2). 어긋나면 그 프레임만 버린다.
        val rid = h.requestId.toULong()
        val last = lastRid
        if (last != null && rid <= last) {
            heartbeat.onRx(clock.nowMs())
            trySendError(ErrorCode.ERR_REQUEST_ID_REUSED, h.requestId, "request_id reused")
            return null
        }
        lastRid = rid
        lastPeerRid = rid
        heartbeat.onRx(clock.nowMs())
        return InFrame(h, type, body)
    }

    private fun skip(n: Long, deadlineMono: Long) {
        val buf = ByteArray(8192)
        var left = n
        while (left > 0) {
            val chunk = minOf(left, buf.size.toLong()).toInt()
            readExact(buf, 0, chunk, deadlineMono)
            left -= chunk
        }
    }

    // ───────────────────────── 본 흐름 ─────────────────────────

    /** 끝날 때까지 돌고 이유를 돌려준다. 어떤 경우에도 채널을 닫는다. */
    fun run(): LinkEnd {
        try {
            return when {
                delivery != null -> runDelivery(delivery)
                ackOnly != null -> runAckOnly(ackOnly)
                else -> runNormal()
            }
        } catch (e: FrameException) {
            if (closeRequested.get()) return LinkEnd(EndKind.LOCAL_CLOSE, detail = closeReason)
            trySendError(e.error, lastPeerRid?.toLong() ?: 0, "frame error")
            val kind = if (e.error == ErrorCode.ERR_TIMEOUT && !isEstablished) EndKind.HANDSHAKE_TIMEOUT else EndKind.PROTOCOL
            return LinkEnd(kind, e.error)
        } catch (e: IOException) {
            return if (closeRequested.get()) LinkEnd(EndKind.LOCAL_CLOSE, detail = closeReason) else LinkEnd(EndKind.IO, detail = e.javaClass.simpleName)
        } catch (e: Exception) {
            // 메시지에 비밀이 섞일 수 있어 종류만 남긴다.
            return if (closeRequested.get()) LinkEnd(EndKind.LOCAL_CLOSE, detail = closeReason) else LinkEnd(EndKind.IO, ErrorCode.ERR_INTERNAL, detail = e.javaClass.simpleName)
        } finally {
            if (closeRequested.get()) runCatching { byeDone.await(BYE_WAIT_MS, TimeUnit.MILLISECONDS) }
            runCatching { channel.close() }
            for ((_, w) in ackWaits) w.future.complete(false)
            ackWaits.clear()
        }
    }

    private fun sendDeviceInfo() {
        send(MsgType.DEVICE_INFO, Message.encode(localInfo()))
    }

    private fun runNormal(): LinkEnd {
        val startedAt = clock.nowMs() // 보내기 전에 잰다: 상대가 보는 순간부터 시간이 간다
        sendDeviceInfo()
        heartbeat.onRx(startedAt)
        while (true) {
            if (closeRequested.get()) return LinkEnd(EndKind.LOCAL_CLOSE, detail = closeReason)
            val now = clock.nowMs()
            var wait = timeouts.pollMaxMs
            if (!isEstablished) {
                val left = timeouts.preAuthIdleMs - (now - startedAt)
                if (left <= 0) return LinkEnd(EndKind.HANDSHAKE_TIMEOUT, ErrorCode.ERR_TIMEOUT)
                wait = minOf(wait, left)
            } else {
                heartbeat.setPolicy(policy())
                // 끊김: 마지막 수신이 판단 시간을 넘었거나, 보낸 PING의 응답이 그 시간 넘게 없다(다른 프레임이 와도 PONG이 없으면 끊는다).
                // 깊은 잠에서 깨어 시계가 한꺼번에 흘렀을 때, 소켓에 이미 도착해 있는 프레임(PONG 등)부터 읽어 보고 판정한다
                // (살아 있는 연결을 오판하지 않게). 단 이 확인은 연속 [DRAIN_MAX]개까지만: 무관한 프레임을 계속 보내 판정을 미루는 것을 막는다.
                if (heartbeat.isDead(now)) {
                    if (drained++ >= DRAIN_MAX) return LinkEnd(EndKind.PING_TIMEOUT, ErrorCode.ERR_TIMEOUT)
                    val f = readFrame(1, state) ?: return LinkEnd(EndKind.PING_TIMEOUT, ErrorCode.ERR_TIMEOUT)
                    handleGuarded(f)?.let { return it }
                    continue
                }
                drained = 0
                if (heartbeat.pingDue(now)) sendPing(now) // 첫 PING은 DEVICE_INFO 교환 직후 곧바로
                wait = minOf(wait, heartbeat.nextWakeMs(clock.nowMs()))
            }
            val f = readFrame(wait, state) ?: continue
            handleGuarded(f)?.let { return it }
        }
    }

    private var drained = 0

    private fun handleGuarded(f: InFrame): LinkEnd? {
        try {
            return handle(f)
        } catch (e: FrameException) {
            // 인증 전 오류와 치명적 코드는 연결을 끝낸다. 인증 뒤의 가벼운 형식 오류는 그 요청만 거절하고 유지한다(7장).
            if (!isEstablished || e.error.fatal) throw e
            trySendError(e.error, f.header.requestId, "rejected")
            if (++badFrames >= MAX_BAD_FRAMES) throw FrameException(ErrorCode.ERR_RATE_LIMITED)
            return null
        }
    }

    private fun sendPing(now: Long) {
        val nonce = Bytes.toHex(ByteArray(4).also { random.nextBytes(it) }) // 8자
        val rid = send(MsgType.PING, PingMsg(nonce).toBytes())
        heartbeat.onPingSent(now, nonce, rid.toULong())
    }

    private val screenParts = app.linkbridge.core.ScreenParts()

    private fun handle(f: InFrame): LinkEnd? {
        val h = f.header
        when (f.type) {
            MsgType.BYE -> return LinkEnd(EndKind.PEER_BYE, peerReason = byeReason(f.payload))
            MsgType.ERROR -> {
                val code = app.linkbridge.core.parseErrorCode(f.payload)
                if (peerErrorIsFatal(f.payload)) return LinkEnd(EndKind.PEER_ERROR, code)
                if (state == ConnState.NORMAL_FIRST_FRAME) state = ConnState.NORMAL_PRE_DEVICE_INFO
                return null
            }
            MsgType.DEVICE_INFO -> {
                if (isEstablished) {
                    // 연결 중 재전송(허용 스위치가 바뀌었을 때): 같은 기기가 보낸 요청 모양의 정상 DEVICE_INFO만 받아 기능 목록을 갱신한다.
                    // 그 밖의 중복(응답 비트·다른 기기·깨진 본문)은 예전처럼 거절만 하고 연결은 유지한다.
                    val updated: DeviceInfo? = if (h.isResponse) null else runCatching {
                        val info = Message.decode(MsgType.DEVICE_INFO, f.payload) as DeviceInfo
                        checkPeerInfo(info, h)
                        peerInfo = info
                        info
                    }.getOrNull()
                    if (updated != null) {
                        heartbeat.onRx(clock.nowMs())
                        runCatching { hooks.onPeerInfoUpdated(this, updated) }
                        return null
                    }
                    trySendError(ErrorCode.ERR_MALFORMED, h.requestId, "duplicate DEVICE_INFO")
                    if (++badFrames >= MAX_BAD_FRAMES) throw FrameException(ErrorCode.ERR_RATE_LIMITED)
                    return null
                }
                if (h.isResponse) throw FrameException(ErrorCode.ERR_MALFORMED)
                val info = Message.decode(MsgType.DEVICE_INFO, f.payload) as DeviceInfo
                checkPeerInfo(info, h)
                peerInfo = info
                establishedAtMs = clock.nowMs()
                state = ConnState.AUTHENTICATED
                heartbeat.onRx(clock.nowMs())
                hooks.onEstablished(this, info)
                return null
            }
            MsgType.UNPAIR -> return handleUnpair(f)
            MsgType.SCREEN_PART -> {
                screenParts.add(f.payload)?.let { whole ->
                    runCatching { hooks.onFrame(this, MsgType.SCREEN_DATA, h, whole) }
                }
                return null
            }
            MsgType.PING -> {
                if (h.isResponse) throw FrameException(ErrorCode.ERR_MALFORMED)
                val ping = PingMsg.parse(f.payload)
                heartbeat.onPeerPing(clock.nowMs())
                send(MsgType.PONG, PongMsg(ping.nonce, h.requestId.toULong()).toBytes(), response = true)
                return null
            }
            MsgType.PONG -> {
                if (!h.isResponse) throw FrameException(ErrorCode.ERR_MISSING_FIELD)
                val pong = PongMsg.parse(f.payload)
                // 보낸 적 없는 PING·nonce/in_reply_to 불일치 응답은 응답으로 치지 않는다(2.1.1, 4.6-6).
                val rtt = heartbeat.onPong(pong.nonce, pong.inReplyTo, clock.nowMs()) ?: return null
                lastRttMs = rtt
                hooks.onPong(this, rtt)
                return null
            }
            else -> {
                if (f.type in LinkFrames.IN && runCatching { hooks.onFrame(this, f.type, h, f.payload) }.getOrDefault(false)) return null
                // 협상된 기능이 아직 없다: 알려진 유형은 처리하지 않는다. 데이터 프레임과 응답 프레임은 말없이 버리고,
                // 요청에는 5003(지원 안 함)으로 답한다(노트북 쪽과 같다). 연결은 유지한다.
                if (!f.type.isData && !h.isResponse) {
                    trySendError(ErrorCode.ERR_FEATURE_UNSUPPORTED, h.requestId, "not negotiated")
                    if (++badFrames >= MAX_BAD_FRAMES) throw FrameException(ErrorCode.ERR_RATE_LIMITED)
                }
                return null
            }
        }
    }

    /** 상대 DEVICE_INFO 검증(2.2, 4.6.2, 8장). 실패하면 [FrameException](치명적 오류를 보내고 끊는다). */
    private fun checkPeerInfo(info: DeviceInfo, h: Header) {
        info.validate(h.senderId) // device_id == sender_id, proto_min <= proto_max, session_nonce, chunk_size_max
        peer?.let { if (!it.deviceId.equals(info.deviceId, ignoreCase = true)) throw FrameException(ErrorCode.ERR_AUTH_FAILED) }
        val l = localInfo()
        if (negotiate(l.protoMin, l.protoMax, info.protoMin, info.protoMax) == null) throw FrameException(ErrorCode.ERR_VERSION_UNSUPPORTED)
    }

    private fun handleUnpair(f: InFrame): LinkEnd? {
        val h = f.header
        if (h.isResponse) {
            // 우리가 보낸 UNPAIR의 ACK
            val ack = app.linkbridge.core.link.UnpairAckMsg.parse(f.payload)
            val w = ackWaits[ack.inReplyTo] ?: return null
            if (!w.unpairId.equals(ack.unpairId, ignoreCase = true)) return null
            ackWaits.remove(ack.inReplyTo)
            w.future.complete(ack.ok)
            return null
        }
        val msg = UnpairMsg.parse(f.payload)
        val verdict = hooks.onUnpair(this, msg)
        // 처리 결과와 상관없이 ACK는 보낸다(4.7.6~4.7.8).
        runCatching { send(MsgType.UNPAIR, UnpairAckMsg(msg.unpairId, true, h.requestId.toULong()).toBytes(), response = true) }
        return LinkEnd(EndKind.UNPAIRED_BY_PEER, unpair = verdict)
    }

    /** 보류 UNPAIR 전달(4.7.3): 첫 프레임으로 UNPAIR만 보내고 ACK를 기다린다. DEVICE_INFO는 보내지 않는다. */
    private fun runDelivery(p: PendingUnpair): LinkEnd {
        // 보내기 전에 잰다: 상대가 받은 뒤에 재면, 그 사이 지난 시간이 빠져 시험(가짜 시계)이 끝없이 기다리기도 한다.
        val startedAt = clock.nowMs()
        val rid = send(MsgType.UNPAIR, UnpairMsg(p.unpairId, p.keyEpoch, "unpair").toBytes())
        val total = timeouts.unpairAckMs // 규격 4.7-10: 10초 안에 ACK가 없으면 닫고 보류는 유지한다
        while (true) {
            if (closeRequested.get()) return LinkEnd(EndKind.LOCAL_CLOSE, detail = closeReason)
            val left = total - (clock.nowMs() - startedAt)
            if (left <= 0) return LinkEnd(EndKind.HANDSHAKE_TIMEOUT, ErrorCode.ERR_TIMEOUT)
            val f = readFrame(minOf(left, timeouts.pollMaxMs), ConnState.NORMAL_FIRST_FRAME) ?: continue
            when (f.type) {
                MsgType.BYE -> return LinkEnd(EndKind.PEER_BYE, peerReason = byeReason(f.payload))
                MsgType.ERROR -> if (peerErrorIsFatal(f.payload)) return LinkEnd(EndKind.PEER_ERROR, app.linkbridge.core.parseErrorCode(f.payload))
                MsgType.DEVICE_INFO -> {} // 상대가 먼저 보낸 DEVICE_INFO는 무시한다(이 연결은 해제 알림 전용)
                MsgType.UNPAIR -> {
                    if (!f.header.isResponse) {
                        // 서로 지운 경우: 상대의 UNPAIR에도 ACK만 한다(이쪽은 이미 그 기기를 지웠다).
                        val m = UnpairMsg.parse(f.payload)
                        send(MsgType.UNPAIR, UnpairAckMsg(m.unpairId, true, f.header.requestId.toULong()).toBytes(), response = true)
                        continue
                    }
                    val ack = UnpairAckMsg.parse(f.payload)
                    if (ack.inReplyTo == rid.toULong() && ack.unpairId.equals(p.unpairId, ignoreCase = true)) {
                        return LinkEnd(if (ack.ok) EndKind.UNPAIR_DELIVERED else EndKind.PROTOCOL, detail = "ack ok=${ack.ok}")
                    }
                }
                else -> throw FrameException(ErrorCode.ERR_PRE_AUTH_TYPE)
            }
        }
    }

    /**
     * ACK 전용 연결(규격 4.7-9): 첫 프레임이 UNPAIR(요청)이면 ACK만 보내고 닫는다. 그 밖의 프레임은 ERR_NOT_PAIRED(2002)로 닫는다.
     * 이 기기는 이미 상대를 지웠으므로 상대의 어떤 요청도 처리하지 않는다.
     */
    private fun runAckOnly(a: AckOnlyPeer): LinkEnd {
        val startedAt = clock.nowMs()
        while (true) {
            if (closeRequested.get()) return LinkEnd(EndKind.LOCAL_CLOSE, detail = closeReason)
            val left = timeouts.preAuthIdleMs - (clock.nowMs() - startedAt)
            if (left <= 0) return LinkEnd(EndKind.HANDSHAKE_TIMEOUT, ErrorCode.ERR_TIMEOUT)
            val f = readFrame(minOf(left, timeouts.pollMaxMs), ConnState.NORMAL_FIRST_FRAME) ?: continue
            if (f.type != MsgType.UNPAIR || f.header.isResponse) throw FrameException(ErrorCode.ERR_NOT_PAIRED)
            val m = UnpairMsg.parse(f.payload)
            send(MsgType.UNPAIR, UnpairAckMsg(m.unpairId, true, f.header.requestId.toULong()).toBytes(), response = true)
            return LinkEnd(EndKind.ACKED_ONLY, detail = a.deviceId)
        }
    }

    companion object {        const val MAX_BAD_FRAMES = 20

        /** 끊김으로 판정하기 전에 소켓에 쌓인 프레임을 확인하는 최대 횟수. */
        const val DRAIN_MAX = 32

        /** 닫을 때 BYE가 나갈 때까지 읽기 스레드가 기다리는 최대 시간. */
        const val BYE_WAIT_MS = 500L

        /** 버전 협상(8장 1항). 겹치는 가장 높은 값, 없으면 null. */
        fun negotiate(aMin: Long, aMax: Long, bMin: Long, bMax: Long): Long? {
            if (aMin > aMax || bMin > bMax) return null
            val hi = minOf(aMax, bMax)
            val lo = maxOf(aMin, bMin)
            return if (hi >= lo) hi else null
        }
    }
}
