package app.linkbridge.link

import android.app.Activity
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * 잊은 파일 소환(규격 2.35)용 서명 열쇠. 안드로이드 Keystore의 EC P-256 키이고 `setUserAuthenticationRequired(true)`라서
 * **서명 한 번마다 지문 확인(BiometricPrompt CryptoObject)** 이 있어야만 서명이 나온다. 개인 키는 폰 밖으로 나가지 않는다.
 * 지문이 새로 등록·삭제되면(`setInvalidatedByBiometricEnrollment`) 키가 무효가 되고 노트북에 다시 등록해야 한다.
 */
object SummonKey {
    private const val ALIAS = "lb-summon-v1"
    private const val PROVIDER = "AndroidKeyStore"

    private fun ks(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    fun exists(): Boolean = runCatching { ks().containsAlias(ALIAS) }.getOrDefault(false)

    fun delete() { runCatching { ks().deleteEntry(ALIAS) } }

    fun canBiometric(a: Activity): Boolean {
        val bm = a.getSystemService(BiometricManager::class.java) ?: return false
        return if (Build.VERSION.SDK_INT >= 30) bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS
        else @Suppress("DEPRECATION") (bm.canAuthenticate() == BiometricManager.BIOMETRIC_SUCCESS)
    }

    /** 새 키를 만들고 공개 키(X.509 SPKI)를 돌려준다. 옛 키는 지운다. 실패하면 null. */
    fun create(): ByteArray? = runCatching {
        delete()
        val b = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)
        if (Build.VERSION.SDK_INT >= 30) b.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
        else @Suppress("DEPRECATION") b.setUserAuthenticationValidityDurationSeconds(-1) // 매번 지문
        val g = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER)
        g.initialize(b.build())
        g.generateKeyPair().public.encoded
    }.getOrNull()

    /** 서명 준비물. 키가 없거나 무효(지문 등록이 바뀜)면 null, 무효면 키도 지운다. */
    private fun signature(): Signature? = try {
        val key = ks().getKey(ALIAS, null) as? PrivateKey ?: return null
        Signature.getInstance("SHA256withECDSA").apply { initSign(key) }
    } catch (e: KeyPermanentlyInvalidatedException) { delete(); null } catch (e: Exception) { null }

    /**
     * 지문 확인 창을 띄우고, 성공하면 [data]에 대한 DER 서명을 [done]에 준다(메인 스레드). 취소·실패는 null과 코드(`cancelled`·`no_key`).
     * [title]·[detail]에 요청 내용을 보여 줘서, 사용자가 무엇을 승인하는지 알 수 있다.
     */
    fun signWithBiometric(a: Activity, title: String, detail: String, data: ByteArray, done: (ByteArray?, String?) -> Unit) {
        val sig = signature() ?: return done(null, "no_key")
        val b = BiometricPrompt.Builder(a).setTitle(title).setSubtitle(detail)
            .setNegativeButton("취소", a.mainExecutor) { _, _ -> done(null, "cancelled") }
        if (Build.VERSION.SDK_INT >= 30) b.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
        runCatching {
            b.build().authenticate(BiometricPrompt.CryptoObject(sig), CancellationSignal(), a.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val s = result.cryptoObject?.signature
                    val out = runCatching { s!!.update(data); s.sign() }.getOrNull()
                    if (out != null) done(out, null) else done(null, "no_key")
                }
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) { done(null, "cancelled") }
            })
        }.onFailure { done(null, "no_key") }
    }
}
