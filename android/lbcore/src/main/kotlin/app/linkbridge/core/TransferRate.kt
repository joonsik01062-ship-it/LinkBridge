package app.linkbridge.core

/** 전송 속도와 남은 시간 어림(순수 계산, 시험 가능). 최근 [windowMs] 동안의 표본으로 구한다. */
class TransferRate(private val windowMs: Long = 5_000L) {
    private val times = ArrayDeque<Long>()
    private val bytes = ArrayDeque<Long>()

    /** [nowMs]에 지금까지 [done] 바이트를 보냈다/받았다. 뒤로 가면(이어받기로 되돌아감) 표본을 비운다. */
    @Synchronized fun add(nowMs: Long, done: Long) {
        if (bytes.isNotEmpty() && done < bytes.last()) { times.clear(); bytes.clear() }
        times.addLast(nowMs); bytes.addLast(done)
        while (times.size > 2 && nowMs - times.first() > windowMs) { times.removeFirst(); bytes.removeFirst() }
    }

    /** 초당 바이트. 표본이 모자라거나 시간이 안 흘렀으면 null. */
    @Synchronized fun bytesPerSec(): Double? {
        if (times.size < 2) return null
        val dt = times.last() - times.first()
        val db = bytes.last() - bytes.first()
        if (dt <= 0 || db <= 0) return null
        return db * 1000.0 / dt
    }

    /** "3.2 MB/s · 약 2분 남음" 같은 한 줄. 어림할 수 없으면 null. */
    @Synchronized fun describe(done: Long, total: Long): String? {
        val bps = bytesPerSec() ?: return null
        val left = (total - done).coerceAtLeast(0)
        return "${speedText(bps)} · ${etaText((left / bps).toLong())}"
    }

    companion object {
        fun speedText(bps: Double): String = when {
            bps >= 1024 * 1024 -> "%.1f MB/s".format(bps / (1024 * 1024))
            bps >= 1024 -> "%d KB/s".format((bps / 1024).toLong())
            else -> "%d B/s".format(bps.toLong())
        }

        fun etaText(sec: Long): String = when {
            sec < 5 -> "곧 끝나요"
            sec < 60 -> "약 ${sec}초 남음"
            sec < 3600 -> "약 ${(sec + 30) / 60}분 남음"
            else -> "약 ${sec / 3600}시간 ${(sec % 3600 + 30) / 60}분 남음"
        }
    }
}
