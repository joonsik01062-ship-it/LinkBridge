package app.linkbridge.exp

import app.linkbridge.core.tls.LbTls
import app.linkbridge.core.tls.LbTlsIdentity
import app.linkbridge.core.tls.TlsResult
import kotlin.concurrent.thread

/**
 * 실험 (d): TLS 1.3 상호 인증 + 지문 고정 + ALPN 시험 서버/클라이언트(로직은 lbcore의 [LbTls]).
 *
 * 이제 TLS는 번들 Conscrypt(LbConscrypt.install, 앱 시작 시)로 돈다. 로그의 "exporter 해시 앞4바이트"를 노트북 쪽 값과 대조한다.
 * 실기기 미검증(특히 Android Keystore 개인키 TLS 클라이언트 인증): lbcore는 JVM Conscrypt uber로만 시험했다. Android Conscrypt에서 (1) TLS 1.3 mTLS,
 * (2) Keystore 키로 클라이언트 인증, (3) ALPN(setApplicationProtocols, API 29+)이 되는지는
 * 실기기에서 처음 확인된다. 개인키·코드·클립보드 값은 다루지 않으며 결과에는 지문 앞 8자만 나온다.
 */
class TlsExperiment(private val log: (String) -> Unit) {
    @Volatile private var server: LbTls.Server? = null
    @Volatile private var loop: Thread? = null

    val serverPort: Int? get() = server?.port
    val running: Boolean get() = server != null

    /** 포트 0 = 임의 포트. [allowPinHex]가 null/빈 값이면 아무 상대나 허용(시험 전용). */
    fun startServer(identity: LbTlsIdentity, allowPinHex: String?, port: Int = 0): Int {
        stopServer()
        val pins = allowPinHex?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { setOf(it) }
        val s = LbTls.Server(identity, pins, port = port)
        server = s
        loop = thread(name = "lb-tls-test-server", isDaemon = true) {
            while (server === s) {
                val r = s.acceptOnce()
                if (server !== s) break
                log("서버 연결 결과: ${r.summary}")
            }
        }
        return s.port
    }

    fun stopServer() {
        val s = server
        server = null
        runCatching { s?.close() }
        loop = null
    }

    fun connect(host: String, port: Int, identity: LbTlsIdentity, pinHex: String?, alpn: List<String> = listOf(LbTls.ALPN_NORMAL)): TlsResult =
        LbTls.connect(host, port, identity, pinHex?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { setOf(it) }, alpn)

    /** 같은 기기 안에서 서버와 클라이언트를 모두 돌리는 시험(루프백). */
    fun loopback(identity: LbTlsIdentity, serverPin: String?, clientPin: String?, serverAlpn: List<String>, clientAlpn: List<String>): Pair<TlsResult, TlsResult> {
        val pinsS = serverPin?.let { setOf(it) }
        val pinsC = clientPin?.let { setOf(it) }
        LbTls.Server(identity, pinsS, serverAlpn, bindAddress = "127.0.0.1").use { srv ->
            var sr: TlsResult? = null
            val t = thread(isDaemon = true) { sr = srv.acceptOnce() }
            val cr = LbTls.connect("127.0.0.1", srv.port, identity, pinsC, clientAlpn)
            t.join(15_000)
            return cr to (sr ?: TlsResult(false, TlsResult.Cause.TIMEOUT, detail = "서버 응답 없음"))
        }
    }
}
