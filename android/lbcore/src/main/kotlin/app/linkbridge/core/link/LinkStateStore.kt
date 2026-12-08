package app.linkbridge.core.link

import app.linkbridge.core.Pairing
import app.linkbridge.core.Platform

/** 보류 중인 UNPAIR와 처리한 `unpair_id`를 기억하는 기간(4.7: 30일). */
const val UNPAIR_RETENTION_MS: Long = 30L * 24 * 3600 * 1000

/** 기억하는 `unpair_id` 수 상한(오래된 것부터 버림. Rust `UnpairLog`와 같다). */
const val MAX_SEEN_UNPAIR = 1024

/**
 * 이 기기가 지운 기기에 아직 전달하지 못한 UNPAIR(4.7.1·4.7.3). 비밀이 없다(공개키·이름·id뿐).
 * [spki]는 상대가 연결해 올 때 지문을 알아보는 데 쓴다.
 */
class PendingUnpair(
    val unpairId: String,
    val deviceId: String,
    val name: String,
    val platform: Platform,
    val spki: ByteArray,
    /** 지울 때 그 기기에 대해 가지고 있던 RELAY_KEY epoch. */
    val keyEpoch: Long,
    val createdMs: Long,
    /** 지울 때 알던 상대의 마지막 주소(`host:port`). 보류 UNPAIR를 이쪽에서 직접 걸 때 쓴다(규격 4.7-10). 없을 수 있다. */
    val lastAddr: String? = null,
) {
    val fingerprintHex: String get() = Pairing.fingerprintHex(spki)
}

/**
 * 상대의 UNPAIR를 받아 지운 뒤 30일 동안 기억하는 "ACK 전용" 기록(규격 4.7-9). 상대가 ACK를 못 받아 같은 UNPAIR를 다시 보내러
 * 와도(핸드셰이크는 받아 준다) 첫 프레임 UNPAIR에 ACK만 하고 닫는다. 그 밖의 프레임에는 ERR_NOT_PAIRED(2002).
 */
class AckOnlyPeer(val deviceId: String, val spki: ByteArray, val unpairId: String, val createdMs: Long) {
    val fingerprintHex: String get() = Pairing.fingerprintHex(spki)
}

/** 마지막 연결 시각과 상대 앱 버전(화면 표시용), 마지막으로 연결에 성공한 주소 `host:port`(3.3의 직접 시도용). 디스크에는 암호화돼 저장된다. */
data class ConnectedMeta(val lastConnectedMs: Long, val appVersion: String?, val lastAddr: String? = null)

/** 받은 UNPAIR를 어떻게 처리했는지(4.7.6~4.7.8). 어느 경우든 ACK는 보낸다. */
enum class ReceivedUnpair {
    /** 새 해제: 등록을 지웠다. */
    REMOVED,

    /** 이미 처리한 `unpair_id`: 폐기는 다시 하지 않고 ACK만. */
    DUPLICATE_ACK_ONLY,

    /** 현재 key_epoch보다 오래된 해제: 무시하고 ACK만. */
    STALE_ACK_ONLY,

    /** 이 기기에는 이미 등록돼 있지 않다: ACK만. */
    NOT_REGISTERED,
}

/**
 * `lb/1` 연결에 필요한 영속 상태(등록 목록은 [app.linkbridge.core.PairStore]). 모든 쓰기는 한 번에 저장되거나
 * 실패하면 이전 상태 그대로다. 구현: [app.linkbridge.core.EncryptedFileStore], 시험용 메모리 구현.
 */
interface LinkStateStore {
    fun pendingUnpairs(): List<PendingUnpair>

    /** ACK 전용으로 기억 중인 기기(4.7-9, 30일). */
    fun ackOnlyPeers(): List<AckOnlyPeer>

    /**
     * 등록 기기를 지우고(= 지문·중계 키 폐기) 보류 UNPAIR를 남긴다(4.7.1·4.7.3). 한 번에 저장한다.
     * 등록돼 있지 않으면 null. 실패하면 [app.linkbridge.core.StoreException].
     */
    fun beginUnpair(deviceId: String, unpairId: String, nowMs: Long, lastAddr: String? = null): PendingUnpair?

    /** ACK를 받았다: 보류 기록을 지운다. */
    fun markUnpairDelivered(unpairId: String)

    /** 상대에게서 받은 UNPAIR 처리(중복 제거 -> epoch 바인딩 -> 삭제)를 한 번에 저장한다. */
    fun applyReceivedUnpair(peerDeviceId: String, unpairId: String, keyEpoch: Long, nowMs: Long): ReceivedUnpair

    /** 30일 지난 보류·기억 기록을 지운다. */
    fun purgeExpired(nowMs: Long)

    /** 연결이 성립했거나 끝났다. 디스크에는 [appVersion]이 바뀌었거나 마지막 저장 후 60초가 지났을 때만 쓴다. */
    fun recordConnected(deviceId: String, atMs: Long, appVersion: String?, lastAddr: String? = null)

    fun lastConnected(deviceId: String): ConnectedMeta?
}
