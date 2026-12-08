package app.linkbridge.core

/** 바이트 배열 유틸. 안드로이드 의존 없음(JVM 순수). */
object Bytes {
    private const val HEX = "0123456789abcdef"

    fun toHex(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (x in b) {
            val v = x.toInt() and 0xff
            sb.append(HEX[v ushr 4]).append(HEX[v and 15])
        }
        return sb.toString()
    }

    fun fromHex(s: String): ByteArray {
        require(s.length % 2 == 0) { "홀수 길이 hex" }
        return ByteArray(s.length / 2) { i ->
            val hi = Character.digit(s[2 * i], 16)
            val lo = Character.digit(s[2 * i + 1], 16)
            require(hi >= 0 && lo >= 0) { "hex 아님" }
            ((hi shl 4) or lo).toByte()
        }
    }

    /** UUID 문자열(하이픈 포함) -> 원시 16바이트. 형식이 틀리면 IllegalArgumentException. */
    fun uuidToBytes(uuid: String): ByteArray {
        val h = uuid.replace("-", "")
        require(h.length == 32) { "UUID 길이 오류" }
        return fromHex(h)
    }

    fun u32(v: Long): ByteArray = byteArrayOf(
        (v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte(),
    )

    /** 상수 시간 비교(길이가 다르면 false). */
    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = java.security.MessageDigest.isEqual(a, b)
}
