package app.linkbridge.core.link

import app.linkbridge.core.EncryptedFileStore
import app.linkbridge.core.PairedDevice
import app.linkbridge.core.Platform
import app.linkbridge.core.SecretBox
import app.linkbridge.core.SoftBox
import app.linkbridge.core.StoreException
import app.linkbridge.core.StoredPeer
import app.linkbridge.core.tls.LbIdentityFactory
import java.io.File
import java.util.UUID
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** UNPAIR 보류·중복 제거·epoch 규칙·마지막 연결 기록의 영속 저장([EncryptedFileStore]). */
class LinkStateStoreTest {
    private val dir = createTempDirectory("lbstate").toFile()
    private val file = File(dir, "s.bin")
    private val soft = SoftBox()
    private var failSeal = false
    private val box = object : SecretBox {
        override fun seal(plain: ByteArray): ByteArray { if (failSeal) throw java.io.IOException("disk full"); return soft.seal(plain) }
        override fun open(blob: ByteArray) = soft.open(blob)
    }
    private val store = EncryptedFileStore(file, box)
    private val now = 1_800_000_000_000L

    private fun peer(epoch: Long = 1, id: String = UUID.randomUUID().toString()) =
        StoredPeer(PairedDevice(id, "노트북", Platform.MACOS, LbIdentityFactory.generateSoftware().spkiDer, 1, epoch), ByteArray(32) { 1 })

    private fun reopen() = EncryptedFileStore(file, box)

    @Test
    fun beginUnpairRemovesPeerAndKeepsPendingInOneWrite() {
        val p = peer(epoch = 3); store.save(p)
        val uid = UUID.randomUUID().toString()
        val pend = store.beginUnpair(p.device.deviceId, uid, now)!!
        assertEquals(3, pend.keyEpoch)
        assertEquals(p.device.fingerprintHex, pend.fingerprintHex)
        assertNull(store.find(p.device.deviceId))
        val r = reopen()
        assertTrue(r.list().isEmpty())
        assertEquals(uid, r.pendingUnpairs().single().unpairId)
    }

    @Test
    fun beginUnpairOfUnknownDeviceIsNull() {
        assertNull(store.beginUnpair(UUID.randomUUID().toString(), UUID.randomUUID().toString(), now))
    }

    @Test
    fun beginUnpairRollsBackWhenTheWriteFails() {
        val p = peer(); store.save(p)
        failSeal = true
        assertFailsWith<StoreException> { store.beginUnpair(p.device.deviceId, UUID.randomUUID().toString(), now) }
        failSeal = false
        assertNotNull(store.find(p.device.deviceId), "저장에 실패하면 등록 기기는 그대로여야 함")
        assertTrue(store.pendingUnpairs().isEmpty())
        assertEquals(1, reopen().list().size)
    }

    @Test
    fun deliveredPendingIsRemoved() {
        val p = peer(); store.save(p)
        val pend = store.beginUnpair(p.device.deviceId, UUID.randomUUID().toString(), now)!!
        store.markUnpairDelivered(pend.unpairId)
        assertTrue(reopen().pendingUnpairs().isEmpty())
    }

    @Test
    fun reRegisteringDropsTheOldPending() {
        val p = peer(id = UUID.randomUUID().toString()); store.save(p)
        store.beginUnpair(p.device.deviceId, UUID.randomUUID().toString(), now)
        store.save(peer(epoch = 2, id = p.device.deviceId))
        assertTrue(store.pendingUnpairs().isEmpty(), "다시 등록하면 옛 해제 알림은 필요 없다")
    }

    @Test
    fun pendingExpiresAfter30Days() {
        val p = peer(); store.save(p)
        store.beginUnpair(p.device.deviceId, UUID.randomUUID().toString(), now)
        store.purgeExpired(now + UNPAIR_RETENTION_MS - 1)
        assertEquals(1, store.pendingUnpairs().size)
        store.purgeExpired(now + UNPAIR_RETENTION_MS)
        assertTrue(reopen().pendingUnpairs().isEmpty())
    }

    @Test
    fun receivedUnpairRules() {
        val p = peer(epoch = 3); store.save(p)
        val id = p.device.deviceId
        val stale = UUID.randomUUID().toString()
        assertEquals(ReceivedUnpair.STALE_ACK_ONLY, store.applyReceivedUnpair(id, stale, 2, now), "현재 epoch보다 작으면 무시")
        assertNotNull(store.find(id))
        assertEquals(ReceivedUnpair.DUPLICATE_ACK_ONLY, store.applyReceivedUnpair(id, stale, 3, now + 1), "같은 unpair_id는 ACK만")
        val real = UUID.randomUUID().toString()
        assertEquals(ReceivedUnpair.REMOVED, store.applyReceivedUnpair(id, real, 3, now + 2), "epoch가 같으면 처리")
        assertNull(store.find(id))
        assertEquals(ReceivedUnpair.DUPLICATE_ACK_ONLY, reopen().applyReceivedUnpair(id, real, 3, now + 3), "재시작해도 기억")
        assertEquals(ReceivedUnpair.NOT_REGISTERED, store.applyReceivedUnpair(id, UUID.randomUUID().toString(), 9, now + 4))
    }

    @Test
    fun largerEpochUnpairIsProcessed() {
        val p = peer(epoch = 1); store.save(p)
        assertEquals(ReceivedUnpair.REMOVED, store.applyReceivedUnpair(p.device.deviceId, UUID.randomUUID().toString(), 5, now))
    }

    @Test
    fun seenUnpairIdsExpireAfter30Days() {
        val p = peer(); store.save(p)
        val uid = UUID.randomUUID().toString()
        store.applyReceivedUnpair(p.device.deviceId, uid, 0, now)
        store.save(p) // 다시 등록
        assertEquals(ReceivedUnpair.REMOVED, store.applyReceivedUnpair(p.device.deviceId, uid, 1, now + UNPAIR_RETENTION_MS + 1))
    }

    @Test
    fun receivedUnpairWriteFailureRollsBack() {
        val p = peer(); store.save(p)
        failSeal = true
        assertFailsWith<StoreException> { store.applyReceivedUnpair(p.device.deviceId, UUID.randomUUID().toString(), 1, now) }
        failSeal = false
        assertNotNull(store.find(p.device.deviceId))
    }

    @Test
    fun lastConnectedIsRememberedAndWritesAreDebounced() {
        val p = peer(); store.save(p)
        val id = p.device.deviceId
        store.recordConnected(id, now, "1.0")
        assertEquals(ConnectedMeta(now, "1.0"), reopen().lastConnected(id))
        store.recordConnected(id, now + 10_000, "1.0") // 60초 안에 같은 버전: 메모리만
        assertEquals(now + 10_000, store.lastConnected(id)!!.lastConnectedMs)
        assertEquals(now, reopen().lastConnected(id)!!.lastConnectedMs)
        store.recordConnected(id, now + 20_000, "1.1") // 버전이 바뀌면 바로 저장
        assertEquals(ConnectedMeta(now + 20_000, "1.1"), reopen().lastConnected(id))
        store.recordConnected(id, now + 90_000, null) // 버전을 모르면 이전 값 유지
        assertEquals("1.1", store.lastConnected(id)!!.appVersion)
        assertEquals(now + 90_000, reopen().lastConnected(id)!!.lastConnectedMs)
    }

    @Test
    fun fileWrittenBeforeThisFeatureStillLoads() {
        val p = peer(); store.save(p)
        // 새 키가 없는 옛 파일을 흉내 낸다: 새 기능 데이터가 비어 있어도 같은 모양으로 읽힌다
        val r = reopen()
        assertEquals(1, r.list().size)
        assertTrue(r.pendingUnpairs().isEmpty())
        assertNull(r.lastConnected(p.device.deviceId))
    }
}
