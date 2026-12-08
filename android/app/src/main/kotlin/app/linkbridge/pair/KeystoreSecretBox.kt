package app.linkbridge.pair

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.KeyPermanentlyInvalidatedException
import app.linkbridge.core.SecretBox
import app.linkbridge.core.SecretBoxCorruptException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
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
        existingKey()?.let { return it }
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

    /**
     * 손상(태그 불일치·키 없음·키 무효화·너무 짧음)은 [SecretBoxCorruptException], 그 밖의 Keystore 일시 오류는 그대로 올린다
     * (저장소가 데이터를 지우지 않고 "잠시 후 다시 시도"로 다룬다).
     */
    override fun open(blob: ByteArray): ByteArray {
        if (blob.size <= 12 + 16) throw SecretBoxCorruptException("too short")
        val k = try {
            existingKey() ?: throw SecretBoxCorruptException("키 없음") // 열기에서는 새 키를 만들지 않는다
        } catch (e: UnrecoverableKeyException) {
            throw SecretBoxCorruptException("키 복구 불가", e)
        }
        return try {
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, blob, 0, 12)) }
            c.updateAAD(AAD)
            c.doFinal(blob, 12, blob.size - 12)
        } catch (e: AEADBadTagException) {
            throw SecretBoxCorruptException("태그 불일치", e)
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw SecretBoxCorruptException("키 무효화", e)
        }
    }

    private fun existingKey(): SecretKey? {
        val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
        return ks.getKey(alias, null) as? SecretKey
    }

    companion object {
        const val ALIAS = "lb_store_aes"
        private const val PROVIDER = "AndroidKeyStore"
        private val AAD = "lb-store-v1".toByteArray(Charsets.US_ASCII)
    }
}
