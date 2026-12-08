package app.linkbridge.core.tls

import app.linkbridge.core.Bytes
import app.linkbridge.core.Pairing
import java.net.Socket
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/** 지문이 고정 목록에 없을 때. 메시지에는 공개 정보인 지문 앞 8자만 담는다. */
class PinMismatchException(val peerFingerprintHex: String) :
    CertificateException("peer fingerprint ${peerFingerprintHex.take(8)}... not pinned")

/** 상대 인증서 키가 P-256이 아니거나 비어 있음. */
class BadPeerCertException(msg: String) : CertificateException(msg)

/**
 * 지문 고정 TrustManager(규격 4.5): CA 체인·이름·만료를 보지 않고 leaf 인증서의 SPKI DER SHA-256만 비교한다.
 * 키 소유 증명은 TLS CertificateVerify가 한다. X509ExtendedTrustManager라서 JDK의 이름·알고리즘 제약
 * 래퍼가 붙지 않는다.
 *
 * @param pinsHex 허용 지문(소문자 hex 64자). null이면 "페어링 연결용 캡처 모드": 아무 지문이나 받되
 *   [lastPeerFingerprintHex]에 기록(수동 페어링 경로 4.3, 이후 코드 증거·SAS로 확인해야 함).
 *
 * 실기기 미검증(Android Conscrypt에서의 동작).
 */
class PinnedTrustManager(pinsHex: Set<String>?) : X509ExtendedTrustManager() {
    private val pins: Set<String>? = pinsHex?.map { it.lowercase() }?.toSet()

    @Volatile
    var lastPeerFingerprintHex: String? = null
        private set

    /** 마지막으로 받은 상대 인증서의 공개키(SPKI DER). 페어링에서 "PAIR 공개키 == TLS 키" 대조에 쓴다. */
    @Volatile
    var lastPeerSpki: ByteArray? = null
        private set

    private fun check(chain: Array<X509Certificate>?) {
        if (chain.isNullOrEmpty()) throw BadPeerCertException("empty chain")
        val spki = chain[0].publicKey.encoded ?: throw BadPeerCertException("no key")
        if (!Pairing.isP256Spki(spki)) throw BadPeerCertException("not P-256 SPKI")
        val fp = Pairing.fingerprintHex(spki)
        lastPeerFingerprintHex = fp
        lastPeerSpki = spki.copyOf()
        if (pins != null && fp !in pins) throw PinMismatchException(fp)
    }

    override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) = check(chain)
    override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) = check(chain)
    override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?, socket: Socket?) = check(chain)
    override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?, socket: Socket?) = check(chain)
    override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?, engine: SSLEngine?) = check(chain)
    override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?, engine: SSLEngine?) = check(chain)
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/**
 * 키 하나·인증서 하나만 내미는 KeyManager. [privateKey]는 소프트웨어 키여도, Android Keystore의
 * 키 핸들이어도 된다(Keystore 키는 꺼낼 수 없고 서명만 위임). 발급자(issuer) 힌트는 무시한다.
 */
class SingleKeyManager(
    private val privateKey: PrivateKey,
    private val chain: Array<X509Certificate>,
) : X509ExtendedKeyManager() {
    private val alias = "lb"
    override fun getClientAliases(keyType: String?, issuers: Array<Principal>?) = arrayOf(alias)
    override fun chooseClientAlias(keyType: Array<String>?, issuers: Array<Principal>?, socket: Socket?) = alias
    override fun getServerAliases(keyType: String?, issuers: Array<Principal>?) = arrayOf(alias)
    override fun chooseServerAlias(keyType: String?, issuers: Array<Principal>?, socket: Socket?) = alias
    override fun chooseEngineClientAlias(keyType: Array<String>?, issuers: Array<Principal>?, engine: SSLEngine?) = alias
    override fun chooseEngineServerAlias(keyType: String?, issuers: Array<Principal>?, engine: SSLEngine?) = alias
    override fun getCertificateChain(alias: String?): Array<X509Certificate>? = if (alias == this.alias) chain else null
    override fun getPrivateKey(alias: String?): PrivateKey? = if (alias == this.alias) privateKey else null
}

internal fun hexOf(b: ByteArray) = Bytes.toHex(b)
