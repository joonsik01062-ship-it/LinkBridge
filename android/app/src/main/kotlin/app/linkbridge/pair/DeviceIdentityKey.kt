package app.linkbridge.pair

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import app.linkbridge.core.tls.LbTlsIdentity
import app.linkbridge.core.tls.SelfSignedCert
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * 이 기기의 장기 키(규격 4.2): Android Keystore의 EC P-256 키 하나를 TLS 인증서 키와 PAIR 서명 키로 함께 쓴다.
 * 처음 쓸 때 만들고(StrongBox를 먼저 시도하고 안 되면 TEE) 이후 같은 키를 쓴다. 개인키는 Keystore 밖으로 나오지 않는다.
 *
 * 실기기 미검증: 이 파일은 실험 화면의 [app.linkbridge.exp.KeystoreExperiment]와 같은 방식(실기기에서 확인됨)이지만
 * 이 별칭의 키로 페어링 서명·TLS가 되는지는 실기기에서 처음 확인된다.
 */
object DeviceIdentityKey {
    const val ALIAS = "lb_device_p256"
    private const val PROVIDER = "AndroidKeyStore"

    @Volatile private var cached: LbTlsIdentity? = null

    private fun ks(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    fun exists(): Boolean = ks().containsAlias(ALIAS)

    private fun generate(strongBox: Boolean) {
        val b = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            // DIGEST_NONE: Conscrypt가 TLS 서명 때 NONEwithECDSA 경로를 쓰는 기기가 있어 함께 허용한다(실험 화면과 같은 설정).
            .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_NONE)
        if (strongBox) b.setIsStrongBoxBacked(true)
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).apply { initialize(b.build()) }.generateKeyPair()
    }

    /** 키가 없으면 만든다. 백그라운드 스레드에서 부를 것(StrongBox 생성은 느릴 수 있다). */
    @Synchronized
    fun identity(): LbTlsIdentity {
        cached?.let { return it }
        val store = ks()
        if (!store.containsAlias(ALIAS)) {
            var done = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    generate(strongBox = true); done = true
                } catch (e: StrongBoxUnavailableException) {
                    runCatching { store.deleteEntry(ALIAS) }
                } catch (e: Exception) {
                    runCatching { store.deleteEntry(ALIAS) }
                }
            }
            if (!done) generate(strongBox = false)
        }
        val key = store.getKey(ALIAS, null) as? PrivateKey ?: error("키를 읽지 못했어요")
        val spki = store.getCertificate(ALIAS).publicKey.encoded
        val now = System.currentTimeMillis()
        val serial = ByteArray(16).also { SecureRandom().nextBytes(it); it[0] = (it[0].toInt() and 0x7f).toByte() }
        val der = SelfSignedCert.build(
            spkiDer = spki,
            commonName = "LinkBridge",
            notBeforeMs = now - 24L * 3600_000,
            notAfterMs = now + 100L * 365 * 24 * 3600_000,
            serial = serial,
        ) { tbs -> Signature.getInstance("SHA256withECDSA").run { initSign(key); update(tbs); sign() } }
        val cert = SelfSignedCert.parse(der)
        return LbTlsIdentity(key, cert).also { cached = it }
    }
}
