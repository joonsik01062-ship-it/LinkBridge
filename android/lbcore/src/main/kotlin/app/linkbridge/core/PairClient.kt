package app.linkbridge.core

import app.linkbridge.core.tls.LbTls
import app.linkbridge.core.tls.LbTlsIdentity
import app.linkbridge.core.tls.TlsResult
import app.linkbridge.core.tls.TlsSession
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 새 기기(갤럭시) 쪽 페어링 클라이언트(규격 4.1~4.4, 4.8). JVM 순수 코드, [run]은 블로킹이므로 작업 스레드에서 부른다.
 *
 * 흐름: lb-pair/1 mTLS 연결 -> PAIR_REQUEST -> PAIR_ACCEPT 검증(공개키==TLS 키, p256, 8대 상한) -> PAIR_REVEAL(nonce_a, 코드 증거)
 * -> 상대 PAIR_REVEAL(nonce_b)와 commit_b 대조 -> SAS 계산(exporter 포함) -> 사용자 결정([decide]) -> PAIR_CONFIRM 서명
 * -> 상대 서명 검증([verifyPeerConfirm], 한 곳) -> RELAY_KEY 받기 -> **저장 -> ok 응답**. 성공했을 때만 저장한다.
 * 프레임 허용 목록은 1.4 표([ConnState])를 그대로 따른다. 소켓은 어떤 경로에서든 닫는다.
 *
 * 실기기 미검증: Android Keystore 서명·번들 Conscrypt TLS·실제 Wi-Fi.
 */

/** 연결할 곳. [pinFpHex]가 있으면 QR 경로(전체 지문 고정), 없으면 수동 경로(고정 없이 받은 지문을 증거 계산에 쓴다). */
class PairTarget(val host: String, val port: Int, val code: String, val pinFpHex: String? = null) {
    override fun toString() = "PairTarget($host:$port, qr=${pinFpHex != null})" // 코드는 찍지 않는다
}

enum class PairStage {
    CONNECTING, REQUESTING, PROVING_CODE, CONFIRM_SAS, WAITING_PEER, RECEIVING_KEY, SAVING, DONE,
}

/** 오류 코드로 표현되지 않는 이 기기 쪽 실패. 안내 문구는 "노트북 앱의 [연결·기기] 탭에서 [폰 등록 시작]" 용어를 쓴다. */
enum class PairFailKind(val message: String) {
    CODE_FORMAT("코드 모양이 올바르지 않아요. 16글자(예: Q7K2-9XMD-4P8R-ZT3V)를 다시 확인해 주세요."),
    CONNECT_FAILED(
        "노트북에 연결하지 못했어요. 폰과 노트북이 같은 Wi-Fi인지, 주소와 포트가 맞는지 확인해 주세요. " +
            "노트북 화면에 새 코드가 아직 나와 있는지도 봐 주세요(2분이 지나면 멈춰요). " +
            "그래도 안 되면 노트북 방화벽이 막고 있을 수 있어요(노트북 앱의 폰 등록 카드 아래 '폰이 연결을 못 할 때' 도움말을 보세요).",
    ),
    HANDSHAKE_FAILED("보안 연결을 맺지 못했어요. 노트북 앱의 [연결·기기] 탭에서 [폰 등록 시작]을 다시 눌러 새로 시작해 주세요."),
    CONNECTION_LOST("연결이 끊겼어요. 노트북 앱의 [연결·기기] 탭에서 [폰 등록 시작]을 다시 눌러 새로 시작해 주세요."),
    STORE_FAILED("이 폰에 기기 정보를 저장하지 못했어요. 저장 공간을 확인한 뒤 새 코드로 다시 시도해 주세요."),
    STORE_UNAVAILABLE("이 폰의 보안 저장소를 지금은 읽지 못했어요. 저장된 기기 정보는 그대로예요. 잠시 후 다시 시도해 주세요."),
    SIGN_FAILED("이 폰의 보안 키로 서명하지 못했어요. 앱을 다시 켜고 새 코드로 다시 시도해 주세요."),
}

/** 등록 중에 보이는 오류 문구(공용 [ErrorCode.userMessage]는 규격 벡터와 같아야 해서 등록 화면용 문구를 따로 둔다). */
object PairTexts {
    const val DEVICE_LIMIT_PHONE =
        "이 폰에는 노트북을 8대까지 등록할 수 있어요. 안 쓰는 노트북은 [연결·기기] 목록에서 지워 주세요."

    fun forCode(code: ErrorCode, detail: String? = null): String = when (code) {
        ErrorCode.ERR_AUTH_FAILED ->
            "상대 기기를 확인하지 못했어요. 노트북에서 이 폰을 지우고 폰에서도 노트북을 지운 뒤, 노트북 앱의 [연결·기기] 탭에서 [폰 등록 시작]을 눌러 다시 등록해 보세요."
        ErrorCode.ERR_NOT_PAIRED ->
            "상대가 등록을 해제했어요. 계속 쓰려면 노트북 앱의 [연결·기기] 탭에서 [폰 등록 시작]을 눌러 다시 등록해 주세요."
        ErrorCode.ERR_PAIR_TIMEOUT ->
            "시간이 지나 등록이 끝났어요(코드는 2분, 숫자 비교는 1분 동안만 돼요). 노트북 앱의 [연결·기기] 탭에서 [다시 등록하기]를 눌러 새로 시작해 주세요."
        ErrorCode.ERR_PAIR_NOT_IN_MODE ->
            "노트북이 아직 폰 등록을 기다리고 있지 않아요. 노트북 앱의 [연결·기기] 탭에서 [폰 등록 시작]을 먼저 눌러 주세요. 코드는 2분 동안만 쓸 수 있어요."
        ErrorCode.ERR_DEVICE_LIMIT ->
            if (detail == "store full") DEVICE_LIMIT_PHONE
            else "노트북에는 폰을 8대까지 등록할 수 있어요. 안 쓰는 폰은 노트북에서 삭제해 주세요."
        ErrorCode.ERR_PAIR_REJECTED ->
            "노트북에서 등록이 거절됐어요. 노트북 앱의 [연결·기기] 탭에서 [폰 등록 시작]을 눌러 새 코드로 다시 시도해 주세요."
        else -> code.userMessage
    }
}

class PairFailure(val code: ErrorCode?, val kind: PairFailKind?, val stage: PairStage, val detail: String? = null) {
    val message: String get() = code?.let { PairTexts.forCode(it, detail) } ?: kind?.message ?: ErrorCode.ERR_INTERNAL.userMessage
    override fun toString() = "PairFailure(${code ?: kind}, stage=$stage, ${detail ?: ""})"
}

sealed class PairOutcome {
    /** 등록 완료. [ackSent]가 false면 저장은 됐지만 RELAY_KEY 응답을 보내기 전에 연결이 끊긴 것이다. */
    class Success(val peer: PairedDevice, val ackSent: Boolean) : PairOutcome()
    class Failure(val failure: PairFailure) : PairOutcome()

    /** 사용자가 취소함(상대에게 BYE). 아무것도 저장하지 않았다. */
    object Cancelled : PairOutcome()
}

interface PairListener {
    fun onStage(stage: PairStage) {}

    /**
     * SAS 확인 단계. [sas]는 6자리 숫자(화면에만 표시, 네트워크로 보내지 않음). [peerFingerprintPrefix]는 표시용 앞 8자
     * (보안 수단이 아님, 4.3). [secondsLeft]는 확인 제한(60초) 남은 시간.
     */
    fun onSas(sas: String, peerName: String, peerFingerprintPrefix: String, secondsLeft: Int) {}
}

/** 시간 제한(기본값은 규격 1.4·4.3·4.4의 초기값). 시험에서 줄여 쓴다. */
class PairTimeouts(
    val connectMs: Int = 10_000,
    val headerMs: Long = 5_000,
    val bodyMs: Long = 10_000,
    val idleMs: Long = 30_000,
    val sasMs: Long = 60_000,
    val pollMs: Long = 250,
)

/** TLS 연결 위의 바이트 통로. 시험에서는 exporter를 바꿔 끼운 구현을 쓸 수 있다. */
interface PairChannel : AutoCloseable {
    val peerSpki: ByteArray
    val exporter: ByteArray
    val input: InputStream
    val output: OutputStream
    fun setReadTimeout(ms: Int)
}

class TlsPairChannel(private val s: TlsSession) : PairChannel {
    override val peerSpki: ByteArray get() = s.peerSpki
    override val exporter: ByteArray get() = s.exporter
    override val input: InputStream get() = s.socket.inputStream
    override val output: OutputStream get() = s.socket.outputStream
    override fun setReadTimeout(ms: Int) { s.socket.soTimeout = ms }
    override fun close() = s.close()
}

/** 채널 얻기. 실패하면 [channel]이 null이고 [failure]에 TLS 단계 원인. */
class ChannelResult(val channel: PairChannel?, val failure: TlsResult?)

fun interface PairConnector {
    fun connect(target: PairTarget, identity: LbTlsIdentity, timeouts: PairTimeouts, onOpen: (Closeable) -> Unit): ChannelResult
}

object TlsPairConnector : PairConnector {
    override fun connect(target: PairTarget, identity: LbTlsIdentity, timeouts: PairTimeouts, onOpen: (Closeable) -> Unit): ChannelResult {
        val r = LbTls.connectSession(
            target.host, target.port, identity, target.pinFpHex?.let { setOf(it) },
            listOf(LbTls.ALPN_PAIR), timeouts.connectMs, onOpen,
        )
        return ChannelResult(r.session?.let { TlsPairChannel(it) }, r.failure)
    }
}

/** PAIR_CONFIRM 서명(TLS와 같은 키, SHA256withECDSA, DER 결과). Keystore 키도 이 방식으로 서명된다. */
fun interface PairSigner {
    fun signDer(message: ByteArray): ByteArray

    companion object {
        fun from(identity: LbTlsIdentity) = PairSigner { msg ->
            java.security.Signature.getInstance("SHA256withECDSA").run {
                initSign(identity.privateKey)
                update(msg)
                sign()
            }
        }
    }
}

class PairClient(
    private val identity: LbTlsIdentity,
    private val deviceId: String,
    private val deviceName: String,
    private val store: PairStore,
    private val requestIds: RequestIdCounter,
    private val signer: PairSigner = PairSigner.from(identity),
    private val verifier: SigVerifier = JcaSigVerifier,
    private val timeouts: PairTimeouts = PairTimeouts(),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val connector: PairConnector = TlsPairConnector,
    private val random: SecureRandom = SecureRandom(),
) {
    private val cancelled = AtomicBoolean(false)
    private val started = AtomicBoolean(false)

    @Volatile private var opening: Closeable? = null

    @Volatile private var sasShown = false

    @Volatile private var decision: Boolean? = null

    @Volatile private var stage = PairStage.CONNECTING

    /** 사용자가 화면을 떠나거나 취소했다. 연결 중이면 소켓을 닫아 깨우고, 연결 뒤에는 [run]이 BYE를 보내고 정리한다. */
    fun cancel() {
        cancelled.set(true)
        if (stage == PairStage.CONNECTING) runCatching { opening?.close() }
    }

    /** SAS 확인 단계에서만 유효하다("같아요"=true, "달라요"=false). 한 번만 받는다. */
    @Synchronized
    fun decide(same: Boolean) {
        if (sasShown && decision == null) decision = same
    }

    private class Abort(val failure: PairFailure, val tell: ErrorCode? = null) : Exception(failure.toString())

    private class Cancel : Exception()

    private class InFrame(val header: Header, val type: MsgType, val payload: ByteArray)

    private fun mono() = System.nanoTime() / 1_000_000

    private fun fail(code: ErrorCode, detail: String? = null, tell: Boolean = true): Abort =
        Abort(PairFailure(code, null, stage, detail), if (tell) code else null)

    private fun failKind(kind: PairFailKind, detail: String? = null): Abort = Abort(PairFailure(null, kind, stage, detail))

    private fun setStage(s: PairStage, l: PairListener) {
        stage = s
        l.onStage(s)
    }

    /** 페어링을 끝까지 진행한다. 한 인스턴스는 한 번만 실행할 수 있다. 예외 대신 [PairOutcome]을 돌려준다. */
    fun run(target: PairTarget, listener: PairListener = object : PairListener {}): PairOutcome {
        check(started.compareAndSet(false, true)) { "PairClient는 한 번만 실행할 수 있어요" }
        var ch: PairChannel? = null
        var wire: Wire? = null
        try {
            val code = Pairing.normalizeCode(target.code) ?: throw failKind(PairFailKind.CODE_FORMAT)
            if (cancelled.get()) throw Cancel()
            setStage(PairStage.CONNECTING, listener)
            val cr = connector.connect(target, identity, timeouts) { opening = it }
            if (cancelled.get()) { runCatching { cr.channel?.close() }; throw Cancel() }
            ch = cr.channel ?: throw tlsFailure(cr.failure)
            val w = Wire(ch).also { wire = it }
            return runSession(w, ch, target, code, listener)
        } catch (c: Cancel) {
            wire?.let { runCatching { it.send(MsgType.BYE, reasonBody("user_quit")) } }
            return PairOutcome.Cancelled
        } catch (a: Abort) {
            if (cancelled.get() && a.failure.kind == PairFailKind.CONNECTION_LOST) return PairOutcome.Cancelled
            a.tell?.let { c -> wire?.let { w -> runCatching { w.send(MsgType.ERROR, errorBody(c, w.lastPeerRid, "pairing failed")) } } }
            return PairOutcome.Failure(a.failure)
        } catch (e: FrameException) {
            wire?.let { w -> runCatching { w.send(MsgType.ERROR, errorBody(e.error, w.lastPeerRid, "pairing failed")) } }
            return PairOutcome.Failure(PairFailure(e.error, null, stage))
        } catch (e: Exception) {
            if (cancelled.get()) return PairOutcome.Cancelled
            // 메시지에 비밀이 섞일 수 있어 종류만 남긴다.
            return PairOutcome.Failure(PairFailure(ErrorCode.ERR_INTERNAL, null, stage, e.javaClass.simpleName))
        } finally {
            runCatching { ch?.close() }
            runCatching { opening?.close() }
        }
    }

    private fun tlsFailure(r: TlsResult?): Abort {
        val cause = r?.cause ?: TlsResult.Cause.OTHER
        return when (cause) {
            TlsResult.Cause.PIN_MISMATCH, TlsResult.Cause.BAD_PEER_CERT -> fail(ErrorCode.ERR_AUTH_FAILED, cause.name, tell = false)
            TlsResult.Cause.ALPN_MISMATCH -> fail(ErrorCode.ERR_PAIR_NOT_IN_MODE, cause.name, tell = false)
            TlsResult.Cause.PROTOCOL_VERSION -> fail(ErrorCode.ERR_VERSION_UNSUPPORTED, cause.name, tell = false)
            TlsResult.Cause.TIMEOUT -> fail(ErrorCode.ERR_TIMEOUT, cause.name, tell = false)
            TlsResult.Cause.CONNECT_FAILED -> failKind(PairFailKind.CONNECT_FAILED, r?.detail)
            else -> failKind(PairFailKind.HANDSHAKE_FAILED, cause.name)
        }
    }

    // ───────────────────────── 프레임 입출력 ─────────────────────────

    private inner class Wire(private val ch: PairChannel) {
        var state: ConnState = ConnState.PAIRING_PRE_AUTH
        private val myId = Bytes.uuidToBytes(deviceId)
        private var lastRid: ULong? = null

        /** 마지막으로 받은 request_id(ERROR의 in_reply_to용). */
        @Volatile var lastPeerRid: Long = 0
            private set

        /** PAIR_ACCEPT 뒤에는 상대 sender_id가 고정된다. */
        var peerId: ByteArray? = null

        fun send(type: MsgType, body: ByteArray, response: Boolean = false): Long {
            val rid = requestIds.next()
            val h = Header(if (response) Frame.FLAG_RESPONSE else 0, type.value, myId, rid, body.size.toLong())
            ch.output.write(h.encode() + body)
            ch.output.flush()
            return rid
        }

        private fun readExact(buf: ByteArray, off: Int, len: Int, deadline: Long) {
            var p = 0
            while (p < len) {
                if (cancelled.get()) throw Cancel()
                val left = deadline - mono()
                if (left <= 0) throw FrameException(ErrorCode.ERR_TIMEOUT)
                ch.setReadTimeout(left.coerceIn(1, Int.MAX_VALUE.toLong()).toInt())
                val n = try {
                    ch.input.read(buf, off + p, len - p)
                } catch (e: SocketTimeoutException) {
                    throw FrameException(ErrorCode.ERR_TIMEOUT)
                } catch (e: java.io.IOException) {
                    if (cancelled.get()) throw Cancel()
                    throw failKind(PairFailKind.CONNECTION_LOST, e.javaClass.simpleName)
                }
                if (n < 0) throw failKind(PairFailKind.CONNECTION_LOST, "EOF")
                p += n
            }
        }

        /**
         * 프레임 하나를 읽는다(1.4 순서: magic 즉시 확인 -> 길이 -> 허용 유형 -> 본문).
         * [idleDeadline]까지 첫 바이트가 안 오면 null(유휴). 첫 바이트가 오면 헤더 5초·본문 10초 안에 다 받아야 한다.
         */
        fun read(idleDeadline: Long): InFrame? {
            val hdr = ByteArray(Frame.HEADER_LEN)
            while (true) {
                if (cancelled.get()) throw Cancel()
                val left = idleDeadline - mono()
                if (left <= 0) return null
                ch.setReadTimeout(minOf(left, timeouts.pollMs).toInt().coerceAtLeast(1))
                val b = try {
                    ch.input.read()
                } catch (e: SocketTimeoutException) {
                    continue
                } catch (e: java.io.IOException) {
                    if (cancelled.get()) throw Cancel()
                    throw failKind(PairFailKind.CONNECTION_LOST, e.javaClass.simpleName)
                }
                if (b < 0) throw failKind(PairFailKind.CONNECTION_LOST, "EOF")
                hdr[0] = b.toByte()
                break
            }
            if (hdr[0] != Frame.MAGIC[0]) throw FrameException(ErrorCode.ERR_BAD_MAGIC) // 34바이트를 기다리지 않는다
            val hdrDeadline = mono() + timeouts.headerMs
            readExact(hdr, 1, 1, hdrDeadline)
            if (hdr[1] != Frame.MAGIC[1]) throw FrameException(ErrorCode.ERR_BAD_MAGIC)
            readExact(hdr, 2, Frame.HEADER_LEN - 2, hdrDeadline)
            val h = Header.decode(hdr)
            // 4.8: PAIR_CONFIRM 검증 전에 도착한 RELAY_KEY는 1009가 아니라 ERR_AUTH_FAILED로 거부한다.
            if (h.msgType == MsgType.RELAY_KEY.value && state == ConnState.PAIRING_PRE_AUTH) throw FrameException(ErrorCode.ERR_AUTH_FAILED)
            val type = h.validate(state) // 길이(본문을 읽기 전)와 허용 유형
            val body = ByteArray(h.length.toInt())
            readExact(body, 0, body.size, mono() + timeouts.bodyMs)
            // 직접 경로: request_id는 보낸 기기별로 늘어나야 한다(1.2).
            val last = lastRid
            val rid = h.requestId.toULong()
            if (last != null && rid <= last) throw FrameException(ErrorCode.ERR_REQUEST_ID_REUSED)
            lastRid = rid
            lastPeerRid = h.requestId
            peerId?.let { if (!it.contentEquals(h.senderId)) throw FrameException(ErrorCode.ERR_MALFORMED) }
            if (h.isResponse) throw FrameException(ErrorCode.ERR_MALFORMED) // 이 흐름에서 상대는 응답 프레임을 보내지 않는다
            return InFrame(h, type, body)
        }
    }

    /** ERROR·PAIR_REJECT·BYE는 어느 단계에서든 상대가 끝낸 것이다. 그 밖의 유형은 null(호출 측이 판단). */
    private fun peerEnded(f: InFrame): Abort? = when (f.type) {
        MsgType.ERROR -> {
            val c = parseErrorCode(f.payload)
            if (c != null) fail(c, "peer ERROR", tell = false) else failKind(PairFailKind.CONNECTION_LOST, "peer ERROR(unknown code)")
        }
        MsgType.PAIR_REJECT -> fail(ErrorCode.ERR_PAIR_REJECTED, "peer reject", tell = false)
        MsgType.BYE -> failKind(PairFailKind.CONNECTION_LOST, "peer BYE")
        else -> null
    }

    /** 기다리던 [expect] 유형을 받는다. 상대 종료 신호는 그 오류로, 그 밖의 유형·유휴는 오류로 만든다. */
    private fun expectFrame(w: Wire, expect: MsgType): InFrame {
        val f = w.read(mono() + timeouts.idleMs) ?: throw fail(ErrorCode.ERR_TIMEOUT, "idle")
        peerEnded(f)?.let { throw it }
        if (f.type != expect) throw fail(ErrorCode.ERR_MALFORMED, "unexpected ${f.type}")
        return f
    }

    // ───────────────────────── 본 흐름 ─────────────────────────

    private fun runSession(w: Wire, ch: PairChannel, target: PairTarget, code: String, l: PairListener): PairOutcome {
        val mySpki = identity.spkiDer
        val myIdBytes = Bytes.uuidToBytes(deviceId)
        if (!Pairing.isP256Spki(mySpki)) throw fail(ErrorCode.ERR_INTERNAL, "own key not P-256")
        // 지문 고정 경로에서는 TLS가 이미 확인했다. 그래도 한 번 더 같은 값인지 본다(방어).
        target.pinFpHex?.let { pin ->
            if (!Pairing.fingerprintHex(ch.peerSpki).equals(pin, ignoreCase = true)) throw fail(ErrorCode.ERR_AUTH_FAILED, "pin", tell = false)
        }
        if (!Pairing.isP256Spki(ch.peerSpki)) throw fail(ErrorCode.ERR_AUTH_FAILED, "peer cert", tell = false)
        val exporter = ch.exporter.also { if (it.size != Pairing.EXPORTER_LEN) throw fail(ErrorCode.ERR_INTERNAL, "exporter") }

        // ① PAIR_REQUEST
        setStage(PairStage.REQUESTING, l)
        w.send(MsgType.PAIR_REQUEST, PairRequestMsg(deviceId, PeerName.sanitize(deviceName).ifEmpty { "Android" }, Platform.ANDROID, mySpki, clockMs()).toBytes())

        // ② PAIR_ACCEPT 검증
        val af = expectFrame(w, MsgType.PAIR_ACCEPT)
        val accept = PairAcceptMsg.parse(af.payload)
        val peerIdBytes = accept.deviceIdBytes
        if (!peerIdBytes.contentEquals(af.header.senderId)) throw fail(ErrorCode.ERR_MALFORMED, "sender_id")
        if (peerIdBytes.contentEquals(myIdBytes)) throw fail(ErrorCode.ERR_MALFORMED, "same device id")
        w.peerId = peerIdBytes
        // 공개키는 TLS 인증서 공개키와 같아야 한다(4.2). 다르면 연결을 끊는다.
        val peerKey = TlsBoundKey.bind(accept.spki, ch.peerSpki)
        // 같은 device_id 재등록은 허용(소문자 UUID로 비교), 새 기기는 8대까지(2008)
        val existing: StoredPeer?
        try {
            existing = store.find(accept.deviceId.lowercase())
            if (existing == null && store.list().size >= MAX_PAIRED_DEVICES) throw fail(ErrorCode.ERR_DEVICE_LIMIT, "store full")
        } catch (e: StoreUnavailableException) {
            throw failKind(PairFailKind.STORE_UNAVAILABLE, e.javaClass.simpleName)
        }
        val peerSpki = peerKey.spki

        // ③ PAIR_REVEAL(nonce_a, 코드 증거)
        setStage(PairStage.PROVING_CODE, l)
        val nonceA = ByteArray(16).also { random.nextBytes(it) }
        val proof = Pairing.pairCodeProof(
            code,
            Pairing.ProofInput(myIdBytes, accept.commitB, nonceA, mySpki, Pairing.fingerprint(ch.peerSpki), exporter),
        ) ?: throw failKind(PairFailKind.CODE_FORMAT)
        w.send(MsgType.PAIR_REVEAL, pairRevealFromNew(nonceA, proof))

        // ④ 상대 PAIR_REVEAL(nonce_b) + commit_b 대조. 코드 증거가 통과한 시점부터 SAS 60초가 간다.
        val rf = expectFrame(w, MsgType.PAIR_REVEAL)
        val nonceB = parseRevealFromExisting(rf.payload)
        if (!Pairing.verifyCommit(accept.commitB, nonceB, peerSpki)) throw fail(ErrorCode.ERR_AUTH_FAILED, "commit mismatch")
        val sasDeadline = mono() + timeouts.sasMs
        val binding = Pairing.SessionBinding(mySpki, peerSpki, nonceA, nonceB, myIdBytes, peerIdBytes, exporter)
        val sas = Pairing.computeSas(binding)

        // ⑤ 사람이 대조: 상대의 PAIR_CONFIRM이 먼저 올 수 있으므로 기다리는 동안에도 읽는다.
        setStage(PairStage.CONFIRM_SAS, l)
        var peerVerified: VerifiedConfirm? = null
        fun handlePeerConfirm(f: InFrame) {
            if (peerVerified != null) throw fail(ErrorCode.ERR_MALFORMED, "duplicate confirm")
            val v = verifyPeerConfirm(verifier, Pairing.Role.EXISTING, binding, PairConfirmMsg.parse(f.payload))
            if (v.signer != Pairing.Role.EXISTING) throw fail(ErrorCode.ERR_AUTH_FAILED, "signer")
            peerVerified = v
        }
        fun pollPeer(until: Long): Boolean {
            val f = w.read(until) ?: return false
            peerEnded(f)?.let { throw it }
            if (f.type != MsgType.PAIR_CONFIRM) throw fail(ErrorCode.ERR_MALFORMED, "unexpected ${f.type}")
            try {
                handlePeerConfirm(f)
            } catch (e: FrameException) {
                if (e.error == ErrorCode.ERR_PAIR_SAS_MISMATCH) throw fail(e.error, "peer said different", tell = false)
                throw fail(e.error, "peer confirm")
            }
            return true
        }
        synchronized(this) { sasShown = true }
        l.onSas(sas.digits, accept.name, Pairing.fingerprintPrefix(peerSpki, 8), (timeouts.sasMs / 1000).toInt())
        while (decision == null) {
            if (cancelled.get()) throw Cancel()
            if (mono() >= sasDeadline) throw fail(ErrorCode.ERR_PAIR_TIMEOUT, "sas wait")
            if (peerVerified == null) pollPeer(minOf(sasDeadline, mono() + timeouts.pollMs)) else Thread.sleep(minOf(timeouts.pollMs, 50))
        }
        if (decision != true) {
            runCatching { w.send(MsgType.PAIR_CONFIRM, PairConfirmMsg.rejected().toBytes()) }
            throw fail(ErrorCode.ERR_PAIR_SAS_MISMATCH, "user said different", tell = false)
        }

        // ⑥ 내 PAIR_CONFIRM(서명)
        val sigRs = try {
            EcdsaSig.derToRs(signer.signDer(Pairing.confirmSignTarget(Pairing.Role.NEW, binding)))
        } catch (e: Exception) {
            throw Abort(PairFailure(null, PairFailKind.SIGN_FAILED, stage, e.javaClass.simpleName), ErrorCode.ERR_INTERNAL)
        }
        setStage(PairStage.WAITING_PEER, l)
        w.send(MsgType.PAIR_CONFIRM, PairConfirmMsg.accepted(sigRs).toBytes())

        // ⑦ 상대 서명 검증(없으면 SAS 제한 시간까지 기다린다)
        while (peerVerified == null) {
            if (cancelled.get()) throw Cancel()
            if (mono() >= sasDeadline) throw fail(ErrorCode.ERR_PAIR_TIMEOUT, "peer confirm wait")
            pollPeer(minOf(sasDeadline, mono() + timeouts.pollMs))
        }
        // 서명 검증(Verified)이 끝났다: 이제부터 RELAY_KEY를 받을 수 있다(4.8).
        w.state = ConnState.PAIRING_CONFIRMED

        // ⑧ RELAY_KEY: 기존 기기만 보낼 수 있다. 저장한 뒤 ok 응답.
        setStage(PairStage.RECEIVING_KEY, l)
        val kf = w.read(mono() + timeouts.idleMs) ?: throw fail(ErrorCode.ERR_TIMEOUT, "relay key wait")
        peerEnded(kf)?.let { throw it }
        if (kf.type != MsgType.RELAY_KEY) throw fail(ErrorCode.ERR_MALFORMED, "unexpected ${kf.type}")
        val rk = RelayKeyMsg.parse(kf.payload)
        RelayKeyRules.check(existing, rk.keyEpoch, rk.relayKey)?.let { throw fail(it, "relay key rule") }

        setStage(PairStage.SAVING, l)
        val paired = PairedDevice(accept.deviceId.lowercase(), accept.name, accept.platform, peerSpki, clockMs(), rk.keyEpoch)
        try {
            store.save(StoredPeer(paired, rk.relayKey))
        } catch (e: Exception) {
            runCatching { w.send(MsgType.RELAY_KEY, relayKeyAckBody(false, kf.header.requestId), response = true) }
            val kind = if (e is StoreUnavailableException) PairFailKind.STORE_UNAVAILABLE else PairFailKind.STORE_FAILED
            throw Abort(PairFailure(null, kind, stage, e.javaClass.simpleName))
        }
        val ackSent = try {
            w.send(MsgType.RELAY_KEY, relayKeyAckBody(true, kf.header.requestId), response = true)
            true
        } catch (e: Exception) {
            false // 저장은 됐다. 기존 기기는 다음 연결에서 RELAY_KEY를 다시 보낼 수 있다(4.8)
        }
        setStage(PairStage.DONE, l)
        return PairOutcome.Success(paired, ackSent)
    }
}
