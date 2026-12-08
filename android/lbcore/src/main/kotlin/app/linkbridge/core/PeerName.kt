package app.linkbridge.core

/**
 * 상대가 보낸 기기 이름을 화면에 보이기 전에 정리한다(규칙은 노트북과 같게).
 * - 제거: 제어 문자(Cc), 방향 제어(U+202A–202E, U+2066–2069), 제로폭·방향 표식(U+200B–200F, U+FEFF), 줄·문단 구분(U+2028·2029)
 * - 앞뒤 공백 제거, UTF-8 64바이트를 **문자(서로게이트 쌍) 경계**에서 자른다.
 * 보안 판단에는 쓰지 않는다(표시용). 사람이 본 이름으로 속이는 것을 줄이기 위한 것이다.
 */
object PeerName {
    const val MAX_BYTES = 64
    const val FALLBACK = "(이름 없음)"

    private fun removed(cp: Int): Boolean =
        Character.getType(cp) == Character.CONTROL.toInt() ||
            cp in 0x202A..0x202E || cp in 0x2066..0x2069 || cp in 0x200B..0x200F || cp == 0xFEFF || cp == 0x2028 || cp == 0x2029

    private fun utf8Len(cp: Int): Int = when {
        cp < 0x80 -> 1
        cp < 0x800 -> 2
        cp < 0x10000 -> 3
        else -> 4
    }

    /** 정리한 이름(빌 수 있다). 짝 없는 서로게이트는 버린다. */
    fun sanitize(raw: String, maxBytes: Int = MAX_BYTES): String {
        val sb = StringBuilder()
        var bytes = 0
        var i = 0
        while (i < raw.length) {
            val cp = raw.codePointAt(i)
            i += Character.charCount(cp)
            if (cp in 0xD800..0xDFFF) continue // 짝 없는 서로게이트
            if (removed(cp)) continue
            val n = utf8Len(cp)
            if (bytes + n > maxBytes) break
            bytes += n
            sb.appendCodePoint(cp)
        }
        return sb.toString().trim()
    }

    /** 화면용: 정리한 뒤 비면 [FALLBACK]. */
    fun display(raw: String): String = sanitize(raw).ifEmpty { FALLBACK }

    /**
     * 이 폰이 상대에게 보이는 일반 이름. 사용자가 설정한 기기 이름(본명이 들어갈 수 있다)은 쓰지 않고 제조사·모델명만 쓴다.
     * 삼성은 "Galaxy SM-S918N", 그 밖은 모델명(제조사 이름으로 시작하지 않으면 앞에 붙임). 64바이트 문자 경계로 자른다.
     */
    fun phoneGenericName(manufacturer: String?, model: String?): String {
        val m = sanitize(model ?: "")
        val maker = sanitize(manufacturer ?: "")
        val raw = when {
            m.isEmpty() -> "Android"
            maker.equals("samsung", ignoreCase = true) -> if (m.startsWith("Galaxy", ignoreCase = true)) m else "Galaxy $m"
            maker.isEmpty() || m.startsWith(maker, ignoreCase = true) -> m
            else -> "${maker.replaceFirstChar { it.uppercase() }} $m"
        }
        return sanitize(raw).ifEmpty { "Android" }
    }
}
