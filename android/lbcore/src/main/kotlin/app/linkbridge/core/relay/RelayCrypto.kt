package app.linkbridge.core.relay

import app.linkbridge.core.Bytes
import app.linkbridge.core.ErrorCode
import app.linkbridge.core.FrameException
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 중계 종단 암호화(규격 4.8, 6.7). Rust `core/src/relay.rs`와 같다: 방향별 키 파생(HKDF-SHA-256, salt 없음),
 * 제어 프레임 AAD 조립, AES-256-GCM 봉인/개봉. 난수는 호출 측이 만든다(제어 프레임 nonce는 프레임마다 무작위 12바이트).
 * 파일 청크 키·nonce는 이번 단계(소형 제어 메시지)에서 쓰지 않아 구현하지 않는다.
 */
object RelayCrypto {
    private val INFO_CTL = "lb-relay/1 ctl".toByteArray(Charsets.US_ASCII)

    /** `K_ctl(a->b) = HKDF-SHA-256(IKM=master, salt 없음, info="lb-relay/1 ctl" || id_a || id_b, 32바이트)`. */
    fun deriveCtlKey(master: ByteArray, idA: ByteArray, idB: ByteArray): ByteArray {
        require(master.size == 32 && idA.size == 16 && idB.size == 16)
        return hkdf32(master, INFO_CTL + idA + idB)
    }

    /** HKDF(RFC 5869) 출력 32바이트 = T(1). salt가 없으면 해시 길이(32)만큼의 0으로 추출한다. */
    private fun hkdf32(ikm: ByteArray, info: ByteArray): ByteArray {
        val extract = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(ByteArray(32), "HmacSHA256")) }
        val prk = extract.doFinal(ikm)
        val expand = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(prk, "HmacSHA256")) }
        expand.update(info)
        expand.update(1.toByte())
        return expand.doFinal()
    }

    /** 제어 프레임 AAD: `sender_id || receiver_id || exp(8 BE) || ke(4 BE)`. */
    fun ctlAad(sender: ByteArray, receiver: ByteArray, expMs: Long, keyEpoch: Long): ByteArray {
        require(sender.size == 16 && receiver.size == 16)
        return ByteBuffer.allocate(44).put(sender).put(receiver).putLong(expMs).putInt(keyEpoch.toInt()).array()
    }

    /** AES-256-GCM 봉인. 결과 = 암호문 || 16바이트 태그. 같은 (키, nonce)로 두 번 부르지 말 것. */
    fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray {
        require(key.size == 32 && nonce.size == 12)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(aad)
        return c.doFinal(plaintext)
    }

    /** AES-256-GCM 개봉. 태그·AAD·키·nonce 불일치는 [FrameException]([ErrorCode.ERR_INTEGRITY], 3003). */
    fun open(key: ByteArray, nonce: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray {
        if (key.size != 32 || nonce.size != 12 || sealed.size < 16) throw FrameException(ErrorCode.ERR_INTEGRITY)
        return try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            c.updateAAD(aad)
            c.doFinal(sealed)
        } catch (e: java.security.GeneralSecurityException) {
            throw FrameException(ErrorCode.ERR_INTEGRITY)
        }
    }

    /** 중계 재전송 판정(6.7): `(ke, request_id)`를 사전식으로 비교해 마지막 처리값보다 **큰 것만** 처리한다. */
    fun isFresh(last: Pair<Long, ULong>?, ke: Long, requestId: ULong): Boolean {
        if (last == null) return true
        return ke > last.first || (ke == last.first && requestId > last.second)
    }

    /** 에러 문구에 UUID 바이트가 새지 않게 쓰는 도우미(시험용 16진). */
    internal fun hex(b: ByteArray) = Bytes.toHex(b)
}
