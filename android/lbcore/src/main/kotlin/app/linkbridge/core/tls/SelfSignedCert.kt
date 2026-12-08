package app.linkbridge.core.tls

import java.math.BigInteger
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.TimeZone

/**
 * 자체서명 X.509 v3 인증서 직렬화(규격 4.2). JVM 순수 코드, 서명은 호출 측이 준다.
 * 안드로이드에는 인증서 생성 공개 API가 없어 DER을 직접 만든다.
 * 인증서는 신뢰하지 않고 키만 고정하므로 이름·만료는 의미가 없다(수신 측이 무시).
 *
 * 실기기 미검증: Android Keystore 키로 서명한 인증서가 상대(rustls 등)에서 받아들여지는지는 실기기 시험 필요.
 */
object SelfSignedCert {
    // ecdsa-with-SHA256 = 1.2.840.10045.4.3.2
    private val SIG_ALG = der(0x30, byteArrayOf(0x06, 0x08, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02))

    /** DER 서명(ASN.1 SEQUENCE{r,s})을 돌려주는 함수. 예: Signature("SHA256withECDSA")로 서명. */
    fun interface Signer {
        fun signDer(tbs: ByteArray): ByteArray
    }

    fun build(
        spkiDer: ByteArray,
        commonName: String,
        notBeforeMs: Long,
        notAfterMs: Long,
        serial: ByteArray,
        signer: Signer,
    ): ByteArray {
        require(serial.isNotEmpty() && serial.size <= 20) { "serial 길이" }
        val name = name(commonName)
        val tbs = der(
            0x30,
            der(0xA0, der(0x02, byteArrayOf(2))), // version v3
            der(0x02, positiveInt(serial)),
            SIG_ALG,
            name, // issuer
            der(0x30, time(notBeforeMs), time(notAfterMs)),
            name, // subject = issuer(자체서명)
            spkiDer,
        )
        val sig = signer.signDer(tbs)
        return der(0x30, tbs, SIG_ALG, der(0x03, byteArrayOf(0) + sig))
    }

    fun parse(certDer: ByteArray): X509Certificate =
        CertificateFactory.getInstance("X.509").generateCertificate(certDer.inputStream()) as X509Certificate

    // ---- DER 유틸 ----
    private fun der(tag: Int, vararg parts: ByteArray): ByteArray {
        val body = parts.fold(ByteArray(0)) { a, b -> a + b }
        return byteArrayOf(tag.toByte()) + length(body.size) + body
    }

    private fun length(n: Int): ByteArray = when {
        n < 0x80 -> byteArrayOf(n.toByte())
        n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
        else -> byteArrayOf(0x82.toByte(), (n ushr 8).toByte(), n.toByte())
    }

    private fun positiveInt(b: ByteArray): ByteArray {
        val v = BigInteger(1, b).toByteArray() // 부호 비트 보정 포함
        return v
    }

    /** Name = SEQUENCE { SET { SEQUENCE { OID commonName(2.5.4.3), UTF8String } } } */
    private fun name(cn: String): ByteArray {
        val oidCn = byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03)
        val value = der(0x0C, cn.toByteArray(Charsets.UTF_8))
        return der(0x30, der(0x31, der(0x30, oidCn, value)))
    }

    /** RFC 5280: 2049년까지는 UTCTime, 이후는 GeneralizedTime. */
    private fun time(ms: Long): ByteArray {
        val cal = java.util.Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = ms }
        val year = cal.get(java.util.Calendar.YEAR)
        val utc = year < 2050
        val f = SimpleDateFormat(if (utc) "yyMMddHHmmss'Z'" else "yyyyMMddHHmmss'Z'", java.util.Locale.US)
        f.timeZone = TimeZone.getTimeZone("UTC")
        return der(if (utc) 0x17 else 0x18, f.format(Date(ms)).toByteArray(Charsets.US_ASCII))
    }
}
