package app.linkbridge.pair

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import app.linkbridge.core.SecretBox
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 저장 파일을 감싸는 AES-256-GCM(규격 1.2·4.8: 중계 키는 평문 저장 금지). 키는 Android Keystore에 있고 앱 밖으로 나오지 않는다.
 * 파일 형식: iv(12바이트) + 암호문+태그. IV는 Keystore가 만든다(무작위 암호화 필수).
 * 실기기 미검증.
 */
class KeystoreSecretBox(private val alias: String = ALIAS) : SecretBox {
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply { init(spec) }.generateKey()
    }

    override fun seal(plain: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        c.updateAAD(AAD)
        return c.iv + c.doFinal(plain)
    }

    override fun open(blob: ByteArray): ByteArray {
        require(blob.size > 12 + 16) { "too short" }
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, blob, 0, 12)) }
        c.updateAAD(AAD)
        return c.doFinal(blob, 12, blob.size - 12)
    }

    companion object {
        const val ALIAS = "lb_store_aes"
        private const val PROVIDER = "AndroidKeyStore"
        private val AAD = "lb-store-v1".toByteArray(Charsets.US_ASCII)
    }
}
