package app.linkbridge.core

import java.io.ByteArrayOutputStream

/**
 * `SCREEN_PART` 본문을 이어 `SCREEN_DATA` 본문으로 만든다(features `screen_parts`). 첫 바이트: 1 = 첫 조각, 2 = 마지막 조각.
 * TCP라 순서는 지켜진다. 첫 조각 없이 온 것과 한도(데이터 프레임 1 MiB)를 넘는 것은 버린다.
 */
class ScreenParts {
    private var buf: ByteArrayOutputStream? = null

    /** 장이 다 모이면 본문을, 아니면 null을 돌려준다. */
    fun add(part: ByteArray): ByteArray? {
        if (part.size < 2) { buf = null; return null }
        val flags = part[0].toInt()
        if (flags and FIRST != 0) buf = ByteArrayOutputStream(part.size * 4)
        val b = buf ?: return null
        if (b.size() + part.size - 1 > Frame.DATA_MAX) { buf = null; return null }
        b.write(part, 1, part.size - 1)
        if (flags and LAST == 0) return null
        buf = null
        return b.toByteArray()
    }

    companion object {
        const val FEATURE = "screen_parts"
        private const val FIRST = 1
        private const val LAST = 2
    }
}
