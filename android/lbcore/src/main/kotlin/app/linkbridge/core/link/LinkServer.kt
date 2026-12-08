package app.linkbridge.core.link

import app.linkbridge.core.PairStore
import app.linkbridge.core.TlsPairChannel
import app.linkbridge.core.tls.LbTls
import app.linkbridge.core.tls.LbTlsIdentity
import app.linkbridge.core.tls.TlsResult
import java.net.BindException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

/**
 * 발신: 등록된 상대의 지문만 허용하는 TLS 1.3 mTLS 연결(ALPN `lb/1`). [binder]로 소켓을 특정 네트워크(Wi-Fi)에 묶을 수 있다.
 */
class TlsLinkConnector(
    private val identity: LbTlsIdentity,
    private val binder: (Socket) -> Unit = {},
) : LinkConnector {
    override fun connect(host: String, port: Int, peer: app.linkbridge.core.PairedDevice, timeoutMs: Int): ConnectResult {
        val r = LbTls.connectSession(
            host, port, identity, setOf(peer.fingerprintHex), listOf(LbTls.ALPN_NORMAL), timeoutMs, binder = binder,
        )
        val s = r.session
        if (s != null) return ConnectResult(TlsPairChannel(s))
        val cause = when (r.failure?.cause) {
            TlsResult.Cause.CONNECT_FAILED -> ConnectFailure.UNREACHABLE
            TlsResult.Cause.TIMEOUT -> ConnectFailure.TIMEOUT
            TlsResult.Cause.PIN_MISMATCH, TlsResult.Cause.BAD_PEER_CERT -> ConnectFailure.PIN_MISMATCH
            TlsResult.Cause.PEER_REJECTED -> ConnectFailure.PEER_REJECTED
            else -> ConnectFailure.OTHER
        }
        return ConnectResult(null, cause)
    }
}

/**
 * 수신: `lb/1` 리스너(규격 3.1: 선호 포트 47810, 쓰고 있으면 임의 포트). 들어온 연결마다 전용 스레드에서 TLS를 맺고
 * (지문은 **등록된 기기 + UNPAIR 보류 중인 기기**만 허용), 통과하면 [LinkManager.onInbound]로 넘겨 끝날 때까지 돌린다.
 * 핸드셰이크 중인 연결은 동시에 [MAX_HANDSHAKES]개까지만 받고 넘치면 즉시 닫는다(1.4: 인증 전 동시 연결 상한).
 * [close]하면 리스너와 아직 핸드셰이크 중인 소켓을 모두 닫는다.
 */
class LinkServer(
    private val identity: LbTlsIdentity,
    private val store: PairStore,
    private val state: LinkStateStore,
    private val manager: LinkManager,
    private val timeouts: LinkTimeouts = LinkTimeouts(),
    preferredPort: Int = DEFAULT_PORT,
    bindAddress: String? = null,
) : AutoCloseable {
    private val ss: ServerSocket = ServerSocket().apply {
        reuseAddress = true
        val addr = { p: Int -> if (bindAddress == null) InetSocketAddress(p) else InetSocketAddress(bindAddress, p) }
        try {
            bind(addr(preferredPort))
        } catch (e: BindException) {
            bind(addr(0)) // 선호 포트가 쓰이는 중이면 임의 포트(실제 포트는 광고에 실린다)
        }
    }

    val port: Int get() = ss.localPort

    private val handshaking = AtomicInteger(0)
    private val open = java.util.Collections.synchronizedSet(HashSet<Socket>())

    @Volatile private var closed = false
    private val acceptThread = Thread({ acceptLoop() }, "lb-link-accept").apply { isDaemon = true }

    fun start() = acceptThread.start()

    /** 리스너가 닫혔고 받는 스레드도 끝났는지(시험·정리 확인용). */
    fun awaitStopped(timeoutMs: Long): Boolean {
        acceptThread.join(timeoutMs)
        return ss.isClosed && !acceptThread.isAlive
    }

    private fun acceptLoop() {
        while (!closed) {
            val raw = try {
                ss.accept()
            } catch (e: Exception) {
                if (closed) return
                continue
            }
            if (handshaking.incrementAndGet() > MAX_HANDSHAKES) {
                handshaking.decrementAndGet()
                runCatching { raw.close() }
                continue
            }
            open += raw
            Thread({ handle(raw) }, "lb-link-in").apply { isDaemon = true }.start()
        }
    }

    private fun handle(raw: Socket) {
        var counted = true
        try {
            val pins: Set<String> = try {
                store.list().map { it.fingerprintHex }.toSet() + state.pendingUnpairs().map { it.fingerprintHex }
            } catch (e: Exception) {
                emptySet() // 저장소를 읽지 못하면 아무도 받지 않는다(닫힌 쪽으로 실패)
            }
            if (pins.isEmpty()) { runCatching { raw.close() }; return }
            val r = LbTls.acceptSession(raw, identity, pins, listOf(LbTls.ALPN_NORMAL), timeouts.handshakeMs)
            val s = r.session ?: return // 실패하면 소켓은 acceptSession이 닫았다
            handshaking.decrementAndGet(); counted = false
            manager.onInbound(TlsPairChannel(s), s.peerFingerprintHex)
        } catch (e: Exception) {
            runCatching { raw.close() }
        } finally {
            if (counted) handshaking.decrementAndGet()
            open -= raw
        }
    }

    override fun close() {
        closed = true
        runCatching { ss.close() }
        synchronized(open) { open.toList() }.forEach { runCatching { it.close() } }
    }

    companion object {
        const val DEFAULT_PORT = 47810
        const val MAX_HANDSHAKES = 4
    }
}
