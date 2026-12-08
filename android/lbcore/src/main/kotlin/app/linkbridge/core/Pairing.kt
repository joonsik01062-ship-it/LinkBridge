package app.linkbridge.core

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 규격 4장(초안 3): 길이 접두 직렬화, 지문, 코드 정규화, commit-reveal, pair_code_proof, SAS,
 * PAIR_CONFIRM 서명 대상, ECDSA 서명 DER<->r||s. 모두 순수 JVM 코드.
 * 서명 검증 자체와 상태기계(Verified 구조)는 이 단계 범위 밖이다(OPEN_QUESTIONS 참고).
 */
object Pairing {
    const val LABEL_PAIR = "LB-PAIR-v1"
    const val LABEL_SAS = "LB-SAS-v1"
    const val LABEL_CONFIRM = "LB-CONFIRM-v1"
    const val LABEL_COMMIT = "LB-COMMIT-v1"
    const val EXPORTER_LABEL = "EXPORTER-LinkBridge-pair-v1"
    const val EXPORTER_LEN = 32
    const val CODE_LEN = 16
    const val P256_SPKI_LEN = 91
    private const val CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    /** 길이 접두 직렬화: 각 필드 = uint32 BE 길이 + 바이트(4장 공통). */
    fun lp(vararg fields: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        for (f in fields) {
            out.write(Bytes.u32(f.size.toLong()))
            out.write(f)
        }
        return out.toByteArray()
    }

    private fun ascii(s: String) = s.toByteArray(Charsets.US_ASCII)
    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)

    // ---- 지문 ----
    /** 지문 = SHA-256(SPKI DER) 32바이트. */
    fun fingerprint(spkiDer: ByteArray): ByteArray = sha256(spkiDer)

    fun fingerprintHex(spkiDer: ByteArray): String = Bytes.toHex(fingerprint(spkiDer))

    /** TXT/표시용 앞 n hex 글자(보안 수단 아님). */
    fun fingerprintPrefix(spkiDer: ByteArray, hexChars: Int): String = fingerprintHex(spkiDer).take(hexChars)

    /** P-256 SPKI 형식(DER 91바이트, 접두 26바이트 + 0x04 비압축 점)인지. */
    fun isP256Spki(b: ByteArray): Boolean {
        if (b.size != P256_SPKI_LEN) return false
        val prefix = Bytes.fromHex("3059301306072a8648ce3d020106082a8648ce3d030107034200")
        for (i in prefix.indices) if (b[i] != prefix[i]) return false
        return b[26] == 0x04.toByte()
    }

    // ---- 코드 ----
    /**
     * 코드 정규화(4.3): ASCII 소문자->대문자, '-'와 ASCII 공백 제거, O->0, I/L->1.
     * ASCII가 아닌 문자가 하나라도 있으면 거부, 결과가 Crockford 16자가 아니면 거부(null).
     * 유니코드 대문자 변환은 쓰지 않는다.
     */
    fun normalizeCode(code: String): String? {
        val sb = StringBuilder(CODE_LEN)
        for (c in code) {
            if (c.code > 0x7f) return null
            var m = if (c in 'a'..'z') c - 32 else c
            if (m == '-' || m == ' ') continue
            m = when (m) { 'O' -> '0'; 'I', 'L' -> '1'; else -> m }
            if (CROCKFORD.indexOf(m) < 0) return null
            sb.append(m)
            if (sb.length > CODE_LEN) return null
        }
        return if (sb.length == CODE_LEN) sb.toString() else null
    }

    /** 80비트 난수(10바이트)를 Crockford Base32 16자로(상위 비트부터 5비트씩). */
    fun encodeCode(random: ByteArray): String {
        require(random.size == 10) { "80비트(10바이트) 필요" }
        val sb = StringBuilder(CODE_LEN)
        var acc = 0
        var bits = 0
        for (x in random) {
            acc = (acc shl 8) or (x.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                sb.append(CROCKFORD[(acc shr bits) and 31])
            }
            acc = acc and ((1 shl bits) - 1)
        }
        return sb.toString()
    }

    /** 화면 표기 4-4-4-4. 정규화에 실패하면 null. */
    fun displayCode(code: String): String? = normalizeCode(code)?.chunked(4)?.joinToString("-")

    // ---- commit-reveal ----
    /** commit_b = SHA-256(lp("LB-COMMIT-v1") || lp(nonce_b) || lp(spki_existing)). */
    fun commitNonceB(nonceB: ByteArray, spkiExisting: ByteArray): ByteArray {
        require(nonceB.size == 16) { "nonce_b는 16바이트" }
        return sha256(lp(ascii(LABEL_COMMIT), nonceB, spkiExisting))
    }

    /** 공개된 nonce_b가 commit_b와 맞는지(불일치면 호출 측이 ERR_AUTH_FAILED 2001로 종료). */
    fun verifyCommit(commitB: ByteArray, nonceB: ByteArray, spkiExisting: ByteArray): Boolean =
        nonceB.size == 16 && Bytes.constantTimeEquals(commitB, commitNonceB(nonceB, spkiExisting))

    // ---- pair_code_proof ----
    class ProofInput(
        val deviceIdNew: ByteArray,   // 16
        val commitB: ByteArray,       // 32
        val nonceA: ByteArray,        // 16
        val spkiNew: ByteArray,
        val fpExisting: ByteArray,    // 32: 새 기기가 TLS에서 실제로 본 값
        val tlsExporter: ByteArray,   // 32
    )

    private fun proofData(i: ProofInput): ByteArray {
        require(i.deviceIdNew.size == 16 && i.commitB.size == 32 && i.nonceA.size == 16)
        require(i.fpExisting.size == 32 && i.tlsExporter.size == EXPORTER_LEN)
        return lp(ascii(LABEL_PAIR), i.deviceIdNew, i.commitB, i.nonceA, i.spkiNew, i.fpExisting, i.tlsExporter)
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(key, "HmacSHA256"))
        return m.doFinal(data)
    }

    /** 코드 형식 오류면 null(입력한 기기 안에서 끝나며 실패 횟수에 세지 않는다). */
    fun pairCodeProof(code: String, input: ProofInput): ByteArray? {
        val key = normalizeCode(code) ?: return null
        return hmac(ascii(key), proofData(input))
    }

    fun verifyPairCodeProof(code: String, input: ProofInput, proof: ByteArray): Boolean {
        val expected = pairCodeProof(code, input) ?: return false
        return Bytes.constantTimeEquals(expected, proof)
    }

    // ---- SAS ----
    /** 양쪽이 같은 값을 넣는다(role 구분 없음). 길이 검사는 규격 4.4: nonce 16, exporter 32. */
    class SessionBinding(
        val spkiNew: ByteArray,
        val spkiExisting: ByteArray,
        val nonceA: ByteArray,
        val nonceB: ByteArray,
        val deviceIdNew: ByteArray,
        val deviceIdExisting: ByteArray,
        val tlsExporter: ByteArray,
    ) {
        init {
            require(nonceA.size == 16 && nonceB.size == 16) { "nonce는 16바이트" }
            require(tlsExporter.size == EXPORTER_LEN) { "exporter는 32바이트" }
            require(deviceIdNew.size == 16 && deviceIdExisting.size == 16) { "device_id는 16바이트" }
        }
    }

    class Sas(val hash: ByteArray) {
        /** 앞 20비트. */
        val value20: Int
            get() = ((hash[0].toInt() and 0xff) shl 12) or ((hash[1].toInt() and 0xff) shl 4) or
                ((hash[2].toInt() and 0xff) ushr 4)
        /** 6자리(앞 0 패딩). 화면에만 표시하고 네트워크로 보내지 않는다. */
        val digits: String get() = (value20 % 1_000_000).toString().padStart(6, '0')
    }

    fun computeSas(b: SessionBinding): Sas = Sas(
        sha256(
            lp(
                ascii(LABEL_SAS), b.spkiNew, b.spkiExisting, b.nonceA, b.nonceB,
                b.deviceIdNew, b.deviceIdExisting, b.tlsExporter,
            ),
        ),
    )

    // ---- PAIR_CONFIRM 서명 대상 ----
    enum class Role(val wire: String) { NEW("new"), EXISTING("existing") }

    fun confirmSignTarget(role: Role, b: SessionBinding): ByteArray = lp(
        ascii(LABEL_CONFIRM), ascii(role.wire), b.spkiNew, b.spkiExisting, b.nonceA, b.nonceB,
        b.deviceIdNew, b.deviceIdExisting, b.tlsExporter,
    )

    // ---- TXT n 잘림(3.2): UTF-8 32바이트, 코드포인트 경계 ----
    fun truncateTxtName(name: String): String {
        val sb = StringBuilder()
        var bytes = 0
        var i = 0
        while (i < name.length) {
            val cp = name.codePointAt(i)
            val n = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8).size
            if (bytes + n > 32) break
            bytes += n
            sb.appendCodePoint(cp)
            i += Character.charCount(cp)
        }
        return sb.toString()
    }
}

/** 버전 협상(규격 8장). 성공하면 버전, 실패(1002)면 null. */
object Version {
    fun negotiate(localMin: Int, localMax: Int, peerMin: Int, peerMax: Int): Int? {
        if (localMin > localMax || peerMin > peerMax) return null
        val hi = minOf(localMax, peerMax)
        val lo = maxOf(localMin, peerMin)
        return if (hi >= lo) hi else null
    }
}

/** ECDSA 서명 형식 변환: 규격 4.2는 64바이트 r||s, Android Keystore/JCA는 DER. */
object EcdsaSig {
    /** DER(SEQUENCE{INTEGER r, INTEGER s}) -> 64바이트 r||s. 형식이 틀리면 IllegalArgumentException. */
    fun derToRs(der: ByteArray): ByteArray {
        var p = 0
        fun byte(): Int {
            require(p < der.size) { "DER 잘림" }
            return der[p++].toInt() and 0xff
        }
        fun len(): Int {
            var l = byte()
            if (l and 0x80 != 0) {
                val n = l and 0x7f
                require(n in 1..2) { "DER 길이 오류" }
                l = 0
                repeat(n) { l = (l shl 8) or byte() }
            }
            return l
        }
        require(der.size > 8 && byte() == 0x30) { "DER SEQUENCE 아님" }
        val total = len()
        require(p + total == der.size) { "DER 길이 불일치" }
        val out = ByteArray(64)
        for (k in 0 until 2) {
            require(byte() == 0x02) { "DER INTEGER 아님" }
            val l = len()
            require(l <= der.size - p) { "DER 정수 길이가 바깥을 넘음" }
            var start = p
            var n = l
            while (n > 0 && der[start].toInt() == 0) { start++; n-- }
            require(n in 1..32) { "정수 범위 오류" }
            System.arraycopy(der, start, out, k * 32 + (32 - n), n)
            p += l
        }
        require(p == der.size) { "DER 시퀀스 뒤 쓰레기" }
        return out
    }

    /** 64바이트 r||s -> DER. */
    fun rsToDer(rs: ByteArray): ByteArray {
        require(rs.size == 64) { "r||s는 64바이트" }
        fun intBytes(off: Int): ByteArray {
            var s = off
            while (s < off + 31 && rs[s].toInt() == 0) s++
            var v = rs.copyOfRange(s, off + 32)
            if (v[0].toInt() and 0x80 != 0) v = byteArrayOf(0) + v
            return byteArrayOf(0x02, v.size.toByte()) + v
        }
        val body = intBytes(0) + intBytes(32)
        return byteArrayOf(0x30, body.size.toByte()) + body
    }
}
