package app.linkbridge.core.tls

import app.linkbridge.core.Pairing
import java.security.Provider
import java.security.Security
import javax.net.ssl.SSLSocket
import org.conscrypt.Conscrypt

/**
 * Conscrypt 프로바이더 설치와 TLS 1.3 keying material exporter(RFC 8446 7.5 / RFC 5705, 규격 4.4).
 *
 * JDK/안드로이드 공개 API에는 exporter가 없어 번들 Conscrypt(`org.conscrypt:conscrypt-android`, JVM 시험은
 * `conscrypt-openjdk-uber`)를 쓴다. 두 쪽 모두 같은 `org.conscrypt.Conscrypt` API다.
 *
 * 실기기 미검증: Android에서 번들 Conscrypt 소켓·exporter·Keystore 개인키 클라이언트 인증은 실기기에서 처음 확인된다.
 */
object LbConscrypt {
    @Volatile private var provider: Provider? = null

    /** 앱 시작 시 한 번 호출(여러 번 불러도 안전). Conscrypt를 최우선 프로바이더로 넣는다. */
    @Synchronized
    fun install(): Provider {
        provider?.let { return it }
        val p = Conscrypt.newProvider()
        Security.insertProviderAt(p, 1)
        provider = p
        return p
    }

    /** TLS 컨텍스트가 전역 설치 여부와 무관하게 Conscrypt를 쓰도록 명시 프로바이더를 돌려준다. */
    fun provider(): Provider = install()

    /**
     * exporter 값을 뽑는다. 핸드셰이크가 끝난 Conscrypt 소켓이어야 한다.
     * 규격 4.4: label = "EXPORTER-LinkBridge-pair-v1", context 없음(빈 값), 길이 32.
     * 같은 연결 양쪽에서 같은 (label, context, length)면 같은 값이 나온다.
     */
    fun exportPairKey(socket: SSLSocket): ByteArray =
        exportKeyingMaterial(socket, Pairing.EXPORTER_LABEL, null, Pairing.EXPORTER_LEN)

    /** 일반형(시험용). [context]가 null이면 "context 없음"이다(TLS 1.3에서는 빈 context와 같은 값). */
    fun exportKeyingMaterial(socket: SSLSocket, label: String, context: ByteArray?, length: Int): ByteArray {
        require(Conscrypt.isConscrypt(socket)) { "Conscrypt 소켓이 아님(프로바이더 설치 확인)" }
        return Conscrypt.exportKeyingMaterial(socket, label, context, length)
            ?: throw IllegalStateException("exporter 사용 불가(핸드셰이크 전이거나 세션 없음)")
    }

    /** 화면·로그 대조용: exporter 값의 SHA-256 앞 4바이트(hex 8자). 값 자체는 표시하지 않는다. */
    fun hashTag(exporter: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(exporter).copyOf(4).joinToString("") { "%02x".format(it) }
}
