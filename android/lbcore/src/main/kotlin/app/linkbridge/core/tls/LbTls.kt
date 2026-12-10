package app.linkbridge.core.tls

import app.linkbridge.core.Pairing
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket

/** 테스트 연결 결과. 사용자 화면용 [summary]와 원인 분류 [cause]. 비밀값은 담지 않는다. */
data class TlsResult(
    val ok: Boolean,
    val cause: Cause,
    val tlsVersion: String? = null,
    val alpn: String? = null,
    val peerFingerprintHex: String? = null,
    val detail: String? = null,
    /** 규격 4.4 TLS exporter 32바이트(성공 시). 화면에는 [exporterTag]만 보인다. */
    val exporter: ByteArray? = null,
) {
    /** exporter SHA-256 앞 4바이트 hex(노트북과 대조용). */
    val exporterTag: String? get() = exporter?.let { LbConscrypt.hashTag(it) }

    enum class Cause {
        OK, PIN_MISMATCH, BAD_PEER_CERT, ALPN_MISMATCH, PROTOCOL_VERSION, PEER_REJECTED, HANDSHAKE_FAILED,
        CONNECT_FAILED, TIMEOUT, OTHER,
    }

    val summary: String
        get() = if (ok) "성공: $tlsVersion, ALPN=$alpn, 상대 지문 ${peerFingerprintHex?.take(8)}..., exporter 해시 앞4바이트=$exporterTag"
        else "실패(${cause.name}): ${detail ?: ""}"
}

/**
 * TLS 1.3 상호 인증 + 지문 고정 + ALPN 시험 로직(규격 4.5). JVM 순수 코드: 기본 JSSE로 로컬 시험하고
 * 같은 코드를 안드로이드(Conscrypt)에서 쓴다. 프로토콜은 시험용 한 줄 핑퐁이다(LB 프레임과 무관).
 *
 * TLS는 Conscrypt 소켓을 쓴다([LbConscrypt], exporter 때문). 시험은 JVM의 conscrypt-openjdk-uber로 한다.
 * 실기기 미검증: Android Conscrypt(번들 conscrypt-android)에서 (1) TLS 1.3 상호 인증, (2) Keystore 키로 클라이언트 인증,
 * (3) SSLParameters.setApplicationProtocols 동작, (4) exporter 호출은 이 저장소에서 JVM(Conscrypt uber)으로만 확인됨.
 * (2) 주의: Android Keystore 개인키로 Conscrypt TLS 클라이언트 인증이 되는지 실기기 미검증.
 * 실패하면 대체 경로(문서만, 구현 금지)는 android/OPEN_QUESTIONS.md "Keystore 클라이언트 인증 실패 시" 참고.
 */
class LbTlsIdentity(val privateKey: PrivateKey, val cert: X509Certificate) {
    val spkiDer: ByteArray get() = cert.publicKey.encoded
    val fingerprintHex: String get() = Pairing.fingerprintHex(spkiDer)
}

object LbTls {
    const val ALPN_NORMAL = "lb/1"
    const val ALPN_PAIR = "lb-pair/1"
    private const val HELLO = "LB-TLS-TEST"
    private const val TIMEOUT_MS = 10_000

    internal fun context(id: LbTlsIdentity, tm: PinnedTrustManager): SSLContext =
        SSLContext.getInstance("TLSv1.3", LbConscrypt.provider()).apply {
            init(arrayOf(SingleKeyManager(id.privateKey, arrayOf(id.cert))), arrayOf(tm), SecureRandom())
        }

    /**
     * ALPN은 SSLParameters가 아니라 Conscrypt API로 직접 설정한다. 안드로이드 번들 Conscrypt에서
     * SSLParameters.applicationProtocols 경유가 무시되는 것이 실기기 시험(루프백 ALPN 협상 안 됨)에서 드러났다.
     */
    internal fun applyAlpn(s: SSLSocket, alpn: List<String>) {
        require(org.conscrypt.Conscrypt.isConscrypt(s)) { "Conscrypt 소켓이 아님" }
        org.conscrypt.Conscrypt.setApplicationProtocols(s, alpn.toTypedArray())
        runCatching { s.sslParameters = s.sslParameters.also { it.applicationProtocols = alpn.toTypedArray() } }
    }

    internal fun params(base: SSLParameters, alpn: List<String>, server: Boolean): SSLParameters = base.apply {
        protocols = arrayOf("TLSv1.3") // 1.2 이하 거부
        if (server) needClientAuth = true // 클라이언트 인증서 필수(상호 인증)
    }

    /**
     * 서버 한 번 받기: 클라이언트가 HELLO를 보내면 "OK <상대 지문 앞 8자>"를 돌려준다.
     * [pinsHex]가 null이면 상대 지문 아무거나 받고(캡처), 아니면 고정 목록만 허용.
     */
    class Server(
        private val identity: LbTlsIdentity,
        private val pinsHex: Set<String>?,
        private val alpn: List<String> = listOf(ALPN_NORMAL),
        port: Int = 0,
        bindAddress: String? = null,
    ) : AutoCloseable {
        private val ss: ServerSocket = ServerSocket().apply {
            reuseAddress = true
            bind(if (bindAddress == null) InetSocketAddress(port) else InetSocketAddress(bindAddress, port))
        }
        val port: Int get() = ss.localPort

        /** 연결 하나를 처리하고 결과를 돌려준다(블로킹). 닫히면 CONNECT_FAILED. */
        fun acceptOnce(): TlsResult {
            val tm = PinnedTrustManager(pinsHex)
            val raw = try {
                ss.accept().also { s -> runCatching { s.tcpNoDelay = true; s.sendBufferSize = 128 * 1024 } } // 작은 입력 프레임이 Nagle로 지연되지 않게
            } catch (e: Exception) {
                return TlsResult(false, TlsResult.Cause.CONNECT_FAILED, detail = e.javaClass.simpleName)
            }
            raw.use {
                it.soTimeout = TIMEOUT_MS
                val s = context(identity, tm).socketFactory.createSocket(it, null, it.port, true) as SSLSocket
                s.useClientMode = false
                s.sslParameters = params(s.sslParameters, alpn, server = true)
                applyAlpn(s, alpn)
                return try {
                    s.startHandshake()
                    alpnGate(s, tm)?.let { throw AlpnGateFailure(it) } // 합의 안 된 연결로는 1바이트도 안 읽고 안 쓴다
                    val r = BufferedReader(InputStreamReader(s.inputStream, Charsets.UTF_8))
                    val line = r.readLine()
                    val w = OutputStreamWriter(s.outputStream, Charsets.UTF_8)
                    if (line != HELLO) throw SSLException("unexpected hello")
                    w.write("OK ${tm.lastPeerFingerprintHex?.take(8)}\n"); w.flush()
                    success(s, tm)
                } catch (g: AlpnGateFailure) {
                    g.result
                } catch (e: Exception) {
                    classify(e, tm)
                } finally {
                    runCatching { s.close() }
                }
            }
        }

        override fun close() = ss.close()
    }

    /** 클라이언트: 접속해 핸드셰이크 후 HELLO를 보내고 서버의 "OK"까지 확인한다(TLS 1.3은 서버의 클라이언트 인증 실패가 첫 읽기에서 드러난다). */
    fun connect(
        host: String,
        port: Int,
        identity: LbTlsIdentity,
        pinsHex: Set<String>?,
        alpn: List<String> = listOf(ALPN_NORMAL),
    ): TlsResult {
        val tm = PinnedTrustManager(pinsHex)
        val raw = Socket()
        try {
            raw.connect(InetSocketAddress(host, port), TIMEOUT_MS)
        } catch (e: SocketTimeoutException) {
            runCatching { raw.close() } // 연결 실패 시 소켓(fd)을 닫는다
            return TlsResult(false, TlsResult.Cause.TIMEOUT, detail = "연결 시간 초과")
        } catch (e: Exception) {
            runCatching { raw.close() }
            return TlsResult(false, TlsResult.Cause.CONNECT_FAILED, detail = e.javaClass.simpleName)
        }
        raw.use {
            it.soTimeout = TIMEOUT_MS
            val s = context(identity, tm).socketFactory.createSocket(it, host, port, true) as SSLSocket
            s.useClientMode = true
            s.sslParameters = params(s.sslParameters, alpn, server = false)
            applyAlpn(s, alpn)
            return try {
                s.startHandshake()
                alpnGate(s, tm)?.let { throw AlpnGateFailure(it) } // 합의 안 된 연결로는 1바이트도 안 읽고 안 쓴다
                val w = OutputStreamWriter(s.outputStream, Charsets.UTF_8)
                w.write("$HELLO\n"); w.flush()
                val line = BufferedReader(InputStreamReader(s.inputStream, Charsets.UTF_8)).readLine()
                    ?: throw SSLException("server closed")
                if (!line.startsWith("OK")) throw SSLException("unexpected reply")
                success(s, tm)
            } catch (g: AlpnGateFailure) {
                g.result
            } catch (e: Exception) {
                classify(e, tm)
            } finally {
                runCatching { s.close() }
            }
        }
    }

    /**
     * 핸드셰이크만 끝낸 연결(페어링용). [connect]와 달리 시험용 HELLO 핑퐁을 하지 않고 소켓을 호출 측에 넘긴다.
     * ALPN 합의를 확인하기 전에는 1바이트도 읽거나 쓰지 않는다. 실패하면 소켓을 닫고 [TlsSessionResult.failure]를 채운다.
     * [onOpen]은 원시 소켓이 만들어진 직후 불린다(다른 스레드에서 취소하려고 닫을 수 있게 하는 용도).
     */
    fun connectSession(
        host: String,
        port: Int,
        identity: LbTlsIdentity,
        pinsHex: Set<String>?,
        alpn: List<String>,
        timeoutMs: Int = TIMEOUT_MS,
        onOpen: (java.io.Closeable) -> Unit = {},
        /** 접속 전에 소켓을 특정 네트워크(예: Wi-Fi)에 묶는 데 쓴다(안드로이드 `Network.bindSocket`). */
        binder: (Socket) -> Unit = {},
    ): TlsSessionResult {
        val tm = PinnedTrustManager(pinsHex)
        val raw = Socket()
        onOpen(raw)
        try {
            binder(raw)
            raw.connect(InetSocketAddress(host, port), timeoutMs)
            runCatching { raw.tcpNoDelay = true; raw.sendBufferSize = 128 * 1024 }
        } catch (e: SocketTimeoutException) {
            runCatching { raw.close() }
            return TlsSessionResult(null, TlsResult(false, TlsResult.Cause.TIMEOUT, detail = "연결 시간 초과"))
        } catch (e: Exception) {
            runCatching { raw.close() }
            return TlsSessionResult(null, TlsResult(false, TlsResult.Cause.CONNECT_FAILED, detail = e.javaClass.simpleName))
        }
        var s: SSLSocket? = null
        try {
            raw.soTimeout = timeoutMs
            s = context(identity, tm).socketFactory.createSocket(raw, host, port, true) as SSLSocket
            s.useClientMode = true
            s.sslParameters = params(s.sslParameters, alpn, server = false)
            applyAlpn(s, alpn)
            s.startHandshake()
            return finishSession(s, tm)
        } catch (e: Exception) {
            runCatching { s?.close() }
            runCatching { raw.close() }
            return TlsSessionResult(null, classify(e, tm))
        }
    }

    /**
     * 서버 쪽 핸드셰이크. 이미 accept한 [raw] 소켓을 TLS 서버로 올린다(상시 연결 리스너와 시험이 쓴다).
     * [pinsHex]가 null이면 아무 지문이나 받는다(페어링 전용). 실패하면 [raw]도 닫는다.
     */
    fun acceptSession(
        raw: Socket,
        identity: LbTlsIdentity,
        pinsHex: Set<String>?,
        alpn: List<String>,
        timeoutMs: Int = TIMEOUT_MS,
    ): TlsSessionResult {
        val tm = PinnedTrustManager(pinsHex)
        var s: SSLSocket? = null
        try {
            raw.soTimeout = timeoutMs
            s = context(identity, tm).socketFactory.createSocket(raw, null, raw.port, true) as SSLSocket
            s.useClientMode = false
            s.sslParameters = params(s.sslParameters, alpn, server = true)
            applyAlpn(s, alpn)
            s.startHandshake()
            return finishSession(s, tm)
        } catch (e: Exception) {
            runCatching { s?.close() }
            runCatching { raw.close() }
            return TlsSessionResult(null, classify(e, tm))
        }
    }

    private fun finishSession(s: SSLSocket, tm: PinnedTrustManager): TlsSessionResult {
        val alpn = negotiatedAlpn(s)
        val spki = tm.lastPeerSpki
        val exp = runCatching { LbConscrypt.exportPairKey(s) }.getOrNull()
        if (alpn == null) {
            val r = alpnFailure(s, tm)
            runCatching { s.close() }
            return TlsSessionResult(null, r)
        }
        if (spki == null || exp == null) {
            runCatching { s.close() }
            return TlsSessionResult(null, TlsResult(false, TlsResult.Cause.OTHER, detail = "상대 키 또는 exporter를 얻지 못함"))
        }
        return TlsSessionResult(TlsSession(s, spki, exp, alpn), null)
    }

    private class AlpnGateFailure(val result: TlsResult) : RuntimeException()

    /** 핸드셰이크 직후 호출: ALPN이 합의됐으면 null, 아니면 실패 결과(데이터 송수신 전에 중단). */
    private fun alpnGate(s: SSLSocket, tm: PinnedTrustManager): TlsResult? =
        if (negotiatedAlpn(s) == null) alpnFailure(s, tm) else null

    internal fun negotiatedAlpn(s: SSLSocket): String? =
        listOf(
            runCatching { org.conscrypt.Conscrypt.getApplicationProtocol(s) }.getOrNull(),
            runCatching { s.applicationProtocol }.getOrNull(),
            runCatching { s.handshakeApplicationProtocol }.getOrNull(),
        ).firstOrNull { !it.isNullOrEmpty() }

    private fun alpnFailure(s: SSLSocket, tm: PinnedTrustManager): TlsResult {
        val diag = "소켓=${s.javaClass.simpleName}, 암호=${s.session.cipherSuite}"
        return TlsResult(false, TlsResult.Cause.ALPN_MISMATCH, s.session.protocol, null, tm.lastPeerFingerprintHex, "ALPN 협상 안 됨, 데이터 교환 전에 중단 [$diag]")
    }

    private fun success(s: SSLSocket, tm: PinnedTrustManager): TlsResult {
        // 여러 경로로 읽어 어느 쪽이 되는지 로그에 남긴다(실기기 진단용, 비밀 값 없음).
        val viaConscrypt = runCatching { org.conscrypt.Conscrypt.getApplicationProtocol(s) }.getOrNull()
        val viaJdk = runCatching { s.applicationProtocol }.getOrNull()
        val viaHandshake = runCatching { s.handshakeApplicationProtocol }.getOrNull()
        val alpn = listOf(viaConscrypt, viaJdk, viaHandshake).firstOrNull { !it.isNullOrEmpty() }
        return if (alpn == null) {
            val diag = "소켓=${s.javaClass.simpleName}, 프로바이더=${s.session.javaClass.simpleName}, " +
                "암호=${s.session.cipherSuite}, 읽기: conscrypt=$viaConscrypt jdk=$viaJdk handshake=$viaHandshake"
            TlsResult(false, TlsResult.Cause.ALPN_MISMATCH, s.session.protocol, null, tm.lastPeerFingerprintHex, "ALPN 협상 안 됨 [$diag]")
        } else {
            val exp = runCatching { LbConscrypt.exportPairKey(s) }.getOrNull()
            TlsResult(true, TlsResult.Cause.OK, s.session.protocol, alpn, tm.lastPeerFingerprintHex, exporter = exp)
        }
    }

    internal fun classify(e: Throwable, tm: PinnedTrustManager): TlsResult {
        val chain = generateSequence(e) { it.cause }.toList()
        // 핀 불일치·인증서 형식·시간 초과는 예외 **타입**으로 판정한다(신뢰할 수 있는 분류). 나머지(ALPN·프로토콜 버전·상대의 거절 알림)는
        // JSSE/Conscrypt가 타입으로 구분해 주지 않아 메시지 문자열을 본다: 이 부분은 **원인 안내용 힌트일 뿐**이고 보안 판단에는 쓰이지 않는다
        // (연결 허용 여부는 PinnedTrustManager와 ALPN 게이트가 정한다). 라이브러리가 문구를 바꾸면 OTHER/HANDSHAKE_FAILED로 떨어질 뿐이다.
        val pin = chain.firstOrNull { it is PinMismatchException } as PinMismatchException?
        val msg = chain.mapNotNull { it.message }.joinToString(" | ").lowercase()
        val (cause, detail) = when {
            pin != null -> TlsResult.Cause.PIN_MISMATCH to "상대 지문 ${pin.peerFingerprintHex.take(8)}...이 고정 목록에 없음"
            chain.any { it is BadPeerCertException } -> TlsResult.Cause.BAD_PEER_CERT to "상대 인증서 키가 P-256이 아님"
            e is SocketTimeoutException -> TlsResult.Cause.TIMEOUT to "시간 초과"
            "no_application_protocol" in msg || "no application protocol" in msg || "alpn" in msg ->
                TlsResult.Cause.ALPN_MISMATCH to "ALPN 불일치(상대가 ${LbTls.ALPN_NORMAL}/${LbTls.ALPN_PAIR} 중 다른 것을 씀)"
            "protocol_version" in msg || "protocol version" in msg || "no appropriate protocol" in msg ->
                TlsResult.Cause.PROTOCOL_VERSION to "TLS 1.3이 아닌 연결"
            "certificate_required" in msg || "bad_certificate" in msg || "unknown_ca" in msg ||
                "certificate_unknown" in msg || "handshake_failure" in msg || "received fatal alert" in msg ->
                TlsResult.Cause.PEER_REJECTED to "상대가 연결을 거절함(지문 불일치·인증서 없음 등)"
            e is SSLHandshakeException -> TlsResult.Cause.HANDSHAKE_FAILED to e.javaClass.simpleName
            else -> TlsResult.Cause.OTHER to e.javaClass.simpleName
        }
        return TlsResult(false, cause, peerFingerprintHex = tm.lastPeerFingerprintHex, detail = detail)
    }
}

/** 인증서+키를 한 번에 만드는 도우미(소프트웨어 키용. Keystore 키는 앱에서 같은 [SelfSignedCert.build]를 쓴다). */
object LbIdentityFactory {
    fun fromKeyPair(kp: java.security.KeyPair, nowMs: Long = System.currentTimeMillis()): LbTlsIdentity {
        val serial = ByteArray(16).also { SecureRandom().nextBytes(it); it[0] = (it[0].toInt() and 0x7f).toByte() }
        val der = SelfSignedCert.build(
            spkiDer = kp.public.encoded,
            commonName = "LinkBridge",
            notBeforeMs = nowMs - 24L * 3600_000,
            notAfterMs = nowMs + 100L * 365 * 24 * 3600_000,
            serial = serial,
        ) { tbs ->
            java.security.Signature.getInstance("SHA256withECDSA").run { initSign(kp.private); update(tbs); sign() }
        }
        return LbTlsIdentity(kp.private, SelfSignedCert.parse(der))
    }

    fun generateSoftware(): LbTlsIdentity = fromKeyPair(
        java.security.KeyPairGenerator.getInstance("EC").apply {
            initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
        }.generateKeyPair(),
    )
}

/** 핸드셰이크가 끝나고 ALPN이 합의된 연결. [exporter]는 규격 4.4의 32바이트 채널 바인딩 값이다. 비밀이므로 로그에 남기지 않는다. */
class TlsSession(
    val socket: SSLSocket,
    /** 상대가 TLS로 제시한 인증서의 공개키(SPKI DER). */
    val peerSpki: ByteArray,
    val exporter: ByteArray,
    val alpn: String,
) : AutoCloseable {
    val peerFingerprint: ByteArray get() = Pairing.fingerprint(peerSpki)
    val peerFingerprintHex: String get() = Pairing.fingerprintHex(peerSpki)
    override fun close() {
        runCatching { socket.close() }
    }
}

/** [session]이 있으면 성공, 아니면 [failure]에 원인이 있다. */
class TlsSessionResult(val session: TlsSession?, val failure: TlsResult?)
