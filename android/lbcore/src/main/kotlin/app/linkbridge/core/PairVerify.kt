package app.linkbridge.core

import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * 규격 4.2 / 4.4의 "한 곳 검증" 구조(Rust `core/src/pairing.rs`의 `bind_pair_key`·`verify_peer_confirm`에 해당).
 *
 * - [TlsBoundKey]: "PAIR 공개키 == 이 연결 TLS 피어 인증서 공개키"가 확인된 키. 생성자가 private이고 [TlsBoundKey.bind]로만 만들 수 있다.
 * - [VerifiedConfirm]: 상대의 PAIR_CONFIRM 서명 검증이 **통과했을 때만** 만들어지는 값. 생성자가 private이고
 *   [VerifiedConfirm.verify]로만 만들 수 있다. 페어링 흐름(저장)은 이 값이 있어야 진행하므로, boolean 하나로
 *   검증을 건너뛰거나 결과를 잘못 넘겨 페어링을 완료시킬 수 없다. 서명 대상 바이트도 이 함수가 직접 조립한다.
 */
class TlsBoundKey private constructor(spki: ByteArray) {
    private val bytes = spki.copyOf()
    val spki: ByteArray get() = bytes.copyOf()

    companion object {
        /** P-256 SPKI 모양이 아니면(빈 값 포함) 1004, TLS 키와 다르면 2001(ERR_AUTH_FAILED). */
        fun bind(pairSpki: ByteArray, tlsPeerSpki: ByteArray): TlsBoundKey {
            if (!Pairing.isP256Spki(pairSpki)) throw FrameException(ErrorCode.ERR_MALFORMED)
            if (!Bytes.constantTimeEquals(pairSpki, tlsPeerSpki)) throw FrameException(ErrorCode.ERR_AUTH_FAILED)
            return TlsBoundKey(pairSpki)
        }
    }
}

/** ECDSA P-256(SHA-256) 서명 검증기. [sigRs]는 고정 64바이트 r||s. */
fun interface SigVerifier {
    fun verifyP256Sha256(spkiDer: ByteArray, message: ByteArray, sigRs: ByteArray): Boolean
}

/** JCA로 검증하는 기본 구현(JVM·안드로이드 공통). 형식이 틀리면 false. */
object JcaSigVerifier : SigVerifier {
    override fun verifyP256Sha256(spkiDer: ByteArray, message: ByteArray, sigRs: ByteArray): Boolean = try {
        if (sigRs.size != 64) false else {
            val pub = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spkiDer))
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(pub)
                update(message)
                verify(EcdsaSig.rsToDer(sigRs))
            }
        }
    } catch (e: Exception) {
        false
    }
}

class VerifiedConfirm private constructor(val signer: Pairing.Role) {
    companion object {
        /**
         * 상대([signer])의 PAIR_CONFIRM을 검증하는 유일한 곳(4.4).
         * - `sas_ok:false` -> 2005(ERR_PAIR_SAS_MISMATCH), 서명은 보지 않는다(중단 방향이라 안전)
         * - 서명 형식 오류(Base64·64바이트가 아님) -> 1004
         * - 서명 불일치 -> 2001(ERR_AUTH_FAILED)
         */
        fun verify(
            verifier: SigVerifier,
            signer: Pairing.Role,
            binding: Pairing.SessionBinding,
            confirm: PairConfirmMsg,
        ): VerifiedConfirm {
            if (!confirm.sasOk) throw FrameException(ErrorCode.ERR_PAIR_SAS_MISMATCH)
            val sig = b64DecodeExact(confirm.signature, 64)
            val spki = if (signer == Pairing.Role.NEW) binding.spkiNew else binding.spkiExisting
            if (!Pairing.isP256Spki(spki)) throw FrameException(ErrorCode.ERR_MALFORMED)
            val target = Pairing.confirmSignTarget(signer, binding)
            if (!verifier.verifyP256Sha256(spki, target, sig)) throw FrameException(ErrorCode.ERR_AUTH_FAILED)
            return VerifiedConfirm(signer)
        }
    }
}

/** 규격 이름(`verify_peer_confirm`)과 맞춘 진입점. */
fun verifyPeerConfirm(
    verifier: SigVerifier,
    signer: Pairing.Role,
    binding: Pairing.SessionBinding,
    confirm: PairConfirmMsg,
): VerifiedConfirm = VerifiedConfirm.verify(verifier, signer, binding, confirm)
