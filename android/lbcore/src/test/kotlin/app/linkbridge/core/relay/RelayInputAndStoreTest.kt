package app.linkbridge.core.relay

import app.linkbridge.core.SecretBox
import app.linkbridge.core.SecretBoxCorruptException
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RelayInputAndStoreTest {
    @Test
    fun `입력 검증 - 이메일 비밀번호 키 형식`() {
        assertEquals(RelayInputCheck.Problem.EMAIL_EMPTY, RelayInputCheck.email("  "))
        assertEquals(RelayInputCheck.Problem.EMAIL_FORMAT, RelayInputCheck.email("abc"))
        assertEquals(RelayInputCheck.Problem.EMAIL_FORMAT, RelayInputCheck.email("a@b"))
        assertNull(RelayInputCheck.email(" name@example.com "))
        assertEquals(RelayInputCheck.Problem.PASSWORD_SHORT, RelayInputCheck.password("12345"))
        assertNull(RelayInputCheck.password("123456"))
        val good = "AIza" + "a".repeat(35)
        assertEquals(39, good.length)
        assertNull(RelayInputCheck.apiKey(good))
        assertNull(RelayInputCheck.apiKey("  \"$good\"\n")) // 붙여넣기 때 따라온 따옴표·줄바꿈
        assertEquals(good, RelayInputCheck.cleanKey("  '$good' \n"))
        assertEquals(RelayInputCheck.Problem.KEY_EMPTY, RelayInputCheck.apiKey(" "))
        assertEquals(RelayInputCheck.Problem.KEY_FORMAT, RelayInputCheck.apiKey("AIza" + "a".repeat(34)))
        assertEquals(RelayInputCheck.Problem.KEY_FORMAT, RelayInputCheck.apiKey("XXXX" + "a".repeat(35)))
        assertEquals(RelayInputCheck.Problem.KEY_FORMAT, RelayInputCheck.apiKey("AIza" + "a".repeat(34) + " "+"b"))
    }

    private class AesBox : SecretBox {
        private val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        override fun seal(plain: ByteArray): ByteArray {
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv)) }
            return iv + c.doFinal(plain)
        }
        override fun open(blob: ByteArray): ByteArray = try {
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, blob, 0, 12)) }
            c.doFinal(blob, 12, blob.size - 12)
        } catch (e: java.security.GeneralSecurityException) { throw SecretBoxCorruptException("bad") }
    }

    @Test
    fun `암호화 저장소 - 평문이 디스크에 없고 다시 열면 같다`() {
        val dir = Files.createTempDirectory("lbrelay").toFile()
        val f = File(dir, "lb_relay.bin")
        val box = AesBox()
        val st = EncryptedRelayStore(f, box)
        val s = RelaySettings("me@example.com", "pw-very-secret-123", "AIza" + "k".repeat(35), true, 123, false)
        st.save(s)
        st.recordSeen("AAAAAAAA-bbbb-4ccc-8ddd-eeeeeeeeeeee", 3, 77u)
        val raw = String(f.readBytes(), Charsets.ISO_8859_1)
        for (secret in listOf("pw-very-secret-123", "me@example.com", "AIza" + "k".repeat(35))) assertFalse(raw.contains(secret))
        val again = EncryptedRelayStore(f, box)
        assertEquals("pw-very-secret-123", again.load().password)
        assertEquals(true, again.load().effectiveEnabled)
        assertEquals(3L to 77uL, again.lastSeen("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"))
        // 다른 키로는 열리지 않는다 -> 빈 설정으로 시작(입력을 다시 받는다)
        val other = EncryptedRelayStore(f, AesBox())
        assertFalse(other.load().configured)
        dir.deleteRecursively()
    }

    @Test
    fun `설정 완료 시 기본 켜짐, 로그인 확인 전에는 꺼짐`() {
        assertFalse(RelaySettings("a@b.co", "123456", "k", null, null).effectiveEnabled)
        assertTrue(RelaySettings("a@b.co", "123456", "k", null, 1).effectiveEnabled)
        assertFalse(RelaySettings("a@b.co", "123456", "k", false, 1).effectiveEnabled)
        assertFalse(RelaySettings().effectiveEnabled)
    }
}
