package app.linkbridge.exp

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import app.linkbridge.core.EcdsaSig
import app.linkbridge.core.Pairing
import app.linkbridge.core.tls.LbTlsIdentity
import app.linkbridge.core.tls.SelfSignedCert
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * 실험 (a)(b): Android Keystore EC P-256 키, 서명, 자체서명 X.509와 지문.
 *
 * 실기기 미검증: 이 코드는 에뮬레이터·실기기에서 실행해 본 적이 없다(빌드만 확인).
 * 확인할 것: StrongBox 실패 시 TEE 폴백, 서명 DER<->r||s 변환, 인증서 파싱, 키 보관 수준 표시.
 * 개인키는 Keystore 밖으로 나오지 않으며 이 파일은 개인키·서명 값을 로그로 내보내지 않는다.
 */
object KeystoreExperiment {
    const val ALIAS = "lb_experiment_p256"
    private const val PROVIDER = "AndroidKeyStore"

    private val ks: KeyStore get() = KeyStore.getInstance(PROVIDER).apply { load(null) }

    fun exists(): Boolean = ks.containsAlias(ALIAS)

    fun delete() {
        if (exists()) ks.deleteEntry(ALIAS)
        cachedIdentity = null
    }

    class CreateResult(val level: String, val strongBoxTried: Boolean, val strongBoxNote: String?)

    /** StrongBox를 먼저 시도하고 불가하면 TEE(일반 Keystore)로 폴백한다. */
    fun create(): CreateResult {
        delete()
        var note: String? = null
        var tried = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            tried = true
            try {
                generate(strongBox = true)
                return CreateResult(securityLevel(), true, null)
            } catch (e: StrongBoxUnavailableException) {
                note = "StrongBox 없음(StrongBoxUnavailableException) -> TEE로 폴백"
            } catch (e: Exception) {
                // 일부 기기는 StrongBox 실패를 다른 예외(ProviderException 등)로 던진다.
                note = "StrongBox 실패(${e.javaClass.simpleName}) -> TEE로 폴백"
            }
        }
        generate(strongBox = false)
        return CreateResult(securityLevel(), tried, note)
    }

    private fun generate(strongBox: Boolean) {
        val b = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            // DIGEST_NONE: Conscrypt가 TLS 서명 때 NONEwithECDSA로 미리 해시한 값을 넘기는 경로가 있어
            // 함께 허용한다(실기기 미검증: 필요 여부 확인).
            .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_NONE)
        if (strongBox) b.setIsStrongBoxBacked(true)
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).apply { initialize(b.build()) }.generateKeyPair()
    }

    /** 키가 실제로 어디에 보관되는지(StrongBox/TEE/소프트웨어/알 수 없음). */
    @Suppress("DEPRECATION")
    fun securityLevel(): String {
        val key = ks.getKey(ALIAS, null) as? PrivateKey ?: return "키 없음"
        val info = KeyFactory.getInstance(key.algorithm, PROVIDER).getKeySpec(key, KeyInfo::class.java)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            when (info.securityLevel) {
                KeyProperties.SECURITY_LEVEL_STRONGBOX -> "StrongBox"
                KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> "TEE(보안 하드웨어)"
                KeyProperties.SECURITY_LEVEL_SOFTWARE -> "소프트웨어(하드웨어 보관 아님)"
                else -> "알 수 없음(${info.securityLevel})"
            }
        } else {
            if (info.isInsideSecureHardware) "보안 하드웨어(TEE 또는 StrongBox, 구분 불가)" else "소프트웨어(하드웨어 보관 아님)"
        }
    }

    private fun privateKey(): PrivateKey = ks.getKey(ALIAS, null) as? PrivateKey ?: error("키가 없어요. 먼저 키를 만들어 주세요.")
    fun spkiDer(): ByteArray = ks.getCertificate(ALIAS).publicKey.encoded

    class SignResult(val derLen: Int, val rsLen: Int, val verifiedDer: Boolean, val verifiedAfterRoundTrip: Boolean, val spkiIsP256: Boolean)

    /** 32바이트 난수에 서명 -> 공개키로 검증 -> r||s 64바이트로 변환했다 되돌려 다시 검증. */
    fun signTest(): SignResult {
        val msg = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val der = Signature.getInstance("SHA256withECDSA").run { initSign(privateKey()); update(msg); sign() }
        val pub = ks.getCertificate(ALIAS).publicKey
        fun isValid(sig: ByteArray): Boolean = Signature.getInstance("SHA256withECDSA").run { initVerify(pub); update(msg); verify(sig) }
        val rs = EcdsaSig.derToRs(der)
        return SignResult(der.size, rs.size, isValid(der), isValid(EcdsaSig.rsToDer(rs)), Pairing.isP256Spki(pub.encoded))
    }

    @Volatile
    private var cachedIdentity: LbTlsIdentity? = null

    /** Keystore 키로 서명한 자체서명 인증서와 TLS용 identity(개인키는 핸들일 뿐 추출 불가). */
    @Synchronized
    fun identity(): LbTlsIdentity {
        cachedIdentity?.let { return it }
        val key = privateKey()
        val now = System.currentTimeMillis()
        val serial = ByteArray(16).also { SecureRandom().nextBytes(it); it[0] = (it[0].toInt() and 0x7f).toByte() }
        val der = SelfSignedCert.build(
            spkiDer = spkiDer(),
            commonName = "LinkBridge",
            notBeforeMs = now - 24L * 3600_000,
            notAfterMs = now + 100L * 365 * 24 * 3600_000,
            serial = serial,
        ) { tbs -> Signature.getInstance("SHA256withECDSA").run { initSign(key); update(tbs); sign() } }
        val cert = SelfSignedCert.parse(der)
        cert.verify(cert.publicKey) // 자체서명 검증(예외면 실패)
        return LbTlsIdentity(key, cert).also { cachedIdentity = it }
    }
}
