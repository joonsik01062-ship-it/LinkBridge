package app.linkbridge.core

import app.linkbridge.core.tls.LbIdentityFactory
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 시험용 AES-GCM 상자(앱은 Android Keystore AES를 쓴다). */
class SoftBox(private val key: ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }) : SecretBox {
    override fun seal(plain: ByteArray): ByteArray {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv)) }
        return iv + c.doFinal(plain)
    }

    override fun open(blob: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, blob.copyOf(12))) }
        return try {
            c.doFinal(blob, 12, blob.size - 12)
        } catch (e: javax.crypto.AEADBadTagException) {
            throw SecretBoxCorruptException("태그 불일치", e) // 앱의 KeystoreSecretBox와 같은 분류
        }
    }
}

/** [failures]번까지는 일시 오류(Keystore 일시 실패 흉내)를 내고 그 뒤에는 [inner]로 연다. */
class FlakyBox(private val inner: SecretBox, var failures: Int, private val error: () -> Exception = { java.security.ProviderException("keystore busy") }) : SecretBox {
    override fun seal(plain: ByteArray) = inner.seal(plain)
    override fun open(blob: ByteArray): ByteArray {
        if (failures > 0) { failures--; throw error() }
        return inner.open(blob)
    }
}

class EncryptedFileStoreTest {
    private val dir = createTempDirectory("lbstore").toFile()
    private val file = File(dir, "state.bin")
    private val box = SoftBox()

    private fun peer(i: Int, epoch: Long = 1, key: ByteArray = ByteArray(32) { (it + i).toByte() }): StoredPeer {
        val id = java.util.UUID.randomUUID().toString()
        return StoredPeer(PairedDevice(id, "기기 $i", Platform.entries[i % 3], LbIdentityFactory.generateSoftware().spkiDer, 1_700_000_000_000L + i, epoch), key)
    }

    @Test
    fun roundTripSurvivesReopen() {
        val s = EncryptedFileStore(file, box)
        val id = s.deviceId()
        val p1 = peer(1); val p2 = peer(2)
        s.save(p1); s.save(p2)
        val s2 = EncryptedFileStore(file, box)
        assertEquals(id, s2.deviceId())
        assertEquals(2, s2.list().size)
        assertContentEquals(p1.relayKey, s2.find(p1.device.deviceId)!!.relayKey)
        assertEquals(p2.device.fingerprintHex, s2.find(p2.device.deviceId)!!.device.fingerprintHex)
        assertEquals("기기 2", s2.find(p2.device.deviceId)!!.device.name)
        assertFalse(s2.wasReset)
    }

    @Test
    fun relayKeyIsNotOnDiskInPlain() {
        val s = EncryptedFileStore(file, box)
        val key = ByteArray(32) { (0xA0 + it).toByte() }
        val p = peer(3, key = key)
        s.save(p)
        val bytes = file.readBytes()
        assertFalse(indexOf(bytes, key) >= 0, "원시 키 바이트가 파일에 있으면 안 됨")
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains(Base64.getEncoder().encodeToString(key)), "Base64 키가 파일에 있으면 안 됨")
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains("relay_key"), "필드 이름도 보이면 안 됨(통째 암호화)")
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains(p.device.deviceId))
        assertFalse(File(file.path + ".tmp").exists(), "임시 파일이 남으면 안 됨")
        assertFalse(p.toString().contains("-96, -95"), "toString에 키가 나오면 안 됨")
    }

    private fun indexOf(h: ByteArray, n: ByteArray): Int {
        outer@ for (i in 0..h.size - n.size) {
            for (j in n.indices) if (h[i + j] != n[j]) continue@outer
            return i
        }
        return -1
    }

    @Test
    fun tamperedOrWrongKeyFileIsResetNotSilentlyAccepted() {
        val s = EncryptedFileStore(file, box)
        s.save(peer(1))
        val raw = file.readBytes()
        raw[raw.size - 3] = (raw[raw.size - 3].toInt() xor 1).toByte()
        file.writeBytes(raw)
        val s2 = EncryptedFileStore(file, box)
        assertTrue(s2.wasReset)
        assertEquals(0, s2.list().size)
        assertTrue(File(file.path + ".bad").exists())
        // 다른 키로 열기(Keystore 키가 사라진 경우)
        val s3 = EncryptedFileStore(File(dir, "other.bin"), box).also { it.save(peer(4)) }
        val s4 = EncryptedFileStore(File(dir, "other.bin"), SoftBox())
        assertTrue(s4.wasReset); assertEquals(0, s4.list().size)
        assertNotNull(s3)
    }

    @Test
    fun transientKeystoreErrorKeepsDataAndRetries() {
        val good = EncryptedFileStore(file, box)
        val p = peer(1)
        good.save(p)
        val before = file.readBytes()
        val flaky = FlakyBox(box, failures = 3) // 생성자 읽기·list·save가 각각 한 번씩 실패
        val s = EncryptedFileStore(file, flaky)
        assertFalse(s.wasReset)
        assertFailsWith<StoreUnavailableException> { s.list() }
        // 읽지 못한 상태에서 쓰기는 막혀 기존 파일을 덮어쓰지 않는다
        assertFailsWith<StoreUnavailableException> { s.save(peer(2)) }
        assertContentEquals(before, file.readBytes())
        assertFalse(File(file.path + ".bad").exists(), "일시 오류는 .bad로 옮기지 않는다")
        // 재시도하면 데이터가 그대로 있다
        assertEquals(1, s.list().size)
        assertEquals(p.device.deviceId, s.list()[0].deviceId)
        assertFalse(s.wasReset)
    }

    @Test
    fun transientIoErrorKeepsData() {
        val s0 = EncryptedFileStore(file, box)
        s0.save(peer(1))
        // 파일 자리에 읽을 수 없는 것(디렉터리)이 오면 IO 오류: 초기화하지 않는다
        val dirFile = File(dir, "iofail.bin").also { it.mkdirs() }
        val s = EncryptedFileStore(dirFile, box)
        assertFailsWith<StoreUnavailableException> { s.list() }
        assertFalse(s.wasReset)
        assertTrue(dirFile.isDirectory)
    }

    @Test
    fun missingKeyIsCorruptNotTransient() {
        val s0 = EncryptedFileStore(file, box)
        s0.save(peer(1))
        val s = EncryptedFileStore(file, FlakyBox(box, 1) { SecretBoxCorruptException("키 없음") })
        assertTrue(s.wasReset)
        assertEquals(0, s.list().size)
        assertTrue(File(file.path + ".bad").exists())
    }

    @Test
    fun removeAndReplace() {
        val s = EncryptedFileStore(file, box)
        val p = peer(1)
        s.save(p)
        val repl = StoredPeer(PairedDevice(p.device.deviceId, "새 이름", Platform.WINDOWS, p.device.spki, 5, 2), ByteArray(32) { 9 })
        s.save(repl)
        assertEquals(1, s.list().size)
        assertEquals("새 이름", EncryptedFileStore(file, box).find(p.device.deviceId)!!.device.name)
        assertTrue(s.remove(p.device.deviceId))
        assertFalse(s.remove(p.device.deviceId))
        assertNull(EncryptedFileStore(file, box).find(p.device.deviceId))
    }

    @Test
    fun failedWriteRollsBackMemory() {
        val s = EncryptedFileStore(File(dir, "no/such/\u0000bad"), box)
        assertFailsWith<StoreException> { s.save(peer(1)) }
        assertEquals(0, s.list().size)
    }

    @Test
    fun requestIdCounterReservesAndSkipsAfterRestart() {
        val s = EncryptedFileStore(file, box)
        val c = s.requestIdCounter()
        // X1: 상태가 없을 때(최초) 시각(unix ms)으로 시작한다
        val start = c.next()
        assertTrue(start >= System.currentTimeMillis() - 60_000 && start <= System.currentTimeMillis() + 1_000, "시각으로 시작: $start")
        assertEquals(start + 1, c.next())
        // 다시 켜면 예약분(1000) 뒤부터: 줄어들지 않는다
        val c2 = EncryptedFileStore(file, box).requestIdCounter()
        val first = c2.next()
        assertTrue(first > start + 1, "재시작 후 값은 이전 값보다 커야 함: $first")
        assertEquals(start + 1000, first)
        // 예약을 다 쓰면 다음 예약이 저장된다
        val c3 = RequestIdCounter(0) { saved.add(it) }
        repeat(1001) { c3.next() }
        assertEquals(listOf(1000L, 2000L), saved)
    }

    private val saved = ArrayList<Long>()

    @Test
    fun counterRefusesToHandOutIdsWhenPersistFails() {
        val c = RequestIdCounter(0) { throw StoreException("disk") }
        assertFailsWith<StoreException> { c.next() }
    }

    @Test
    fun deviceIdIsStableUuid() {
        val a = EncryptedFileStore(file, box).deviceId()
        assertNotNull(uuidOrNull(a))
        assertEquals(a, EncryptedFileStore(file, box).deviceId())
    }
}
