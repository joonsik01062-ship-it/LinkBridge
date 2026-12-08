package app.linkbridge.core

import java.math.BigInteger

/** 주입 가능한 시계. 에포크 밀리초(0 이상 Long). */
fun interface LbClock {
    fun nowMs(): Long
}

/**
 * 중계 사용량 계산(규격 6.5): KST 월 키, 예약 방식 한도 판정, +10% 가산, 1회 증가 상한 분할. Rust `core/src/usage.rs`와 같다.
 * 단위는 십진(1 GB = 1,000,000,000 바이트). 바이트 양은 부호 없는 64비트([ULong])로 다룬다.
 */
object Usage {
    const val FILE_LIMIT_BYTES = 9_000_000_000uL

    /** 80% 경고 지점(7.2 GB). */
    const val WARN_BYTES = 7_200_000_000uL

    /** 예약 단위 5 MB(십진). */
    const val RESERVE_BLOCK_BYTES = 5_000_000uL
    const val SMALL_LIMIT_BYTES = 100_000_000uL
    const val SMALL_LIMIT_COUNT = 30_000uL

    /** 사용량 노드 **1회 쓰기의 증가량 상한**(6.5·6.7, DB 규칙과 같은 수치): 파일 바이트. */
    const val FILE_INCREMENT_MAX_BYTES = 2_200_000_000uL

    /** 소형 바이트 1회 증가 상한. */
    const val SMALL_INCREMENT_MAX_BYTES = 100_000_000uL

    /** `msg_count` 1회 증가 상한. */
    const val SMALL_INCREMENT_MAX_COUNT = 30_000uL

    /** 가산(+10%) 뒤에도 [FILE_INCREMENT_MAX_BYTES] 이하가 되는 원본 바이트의 최대치(2,000,000,000). */
    const val RESERVE_PIECE_MAX_RAW_BYTES = 2_000_000_000uL // = FILE_INCREMENT_MAX_BYTES / 11 * 10

    /** 한도 판정에 쓰는 월은 한국 시간(UTC+9, 서머타임 없음). */
    const val KST_OFFSET_MS = 9L * 3600 * 1000
    private const val DAY_MS = 86_400_000L

    private val U64_MAX = BigInteger("18446744073709551615")

    /** `bytes x 1.10`, 올림. `u64::MAX`를 넘으면 `u64::MAX`. */
    fun withSurcharge(bytes: ULong): ULong {
        val v = BigInteger(bytes.toString()).multiply(BigInteger.valueOf(110)).add(BigInteger.valueOf(99)).divide(BigInteger.valueOf(100))
        return v.min(U64_MAX).toString().toULong()
    }

    /**
     * 큰 증가량 [total]을 1회 상한 [max] 이하의 조각들로 나눈다(앞은 [max], 마지막은 나머지). 합계는 [total]이다.
     * `total == 0`이거나 `max == 0`이면 조각이 없다. 할당하지 않는 지연 시퀀스라 극단 값에도 안전하다.
     */
    fun splitIncrements(total: ULong, max: ULong): Sequence<ULong> {
        var left = if (max == 0uL) 0uL else total
        return generateSequence {
            if (left == 0uL) {
                null
            } else {
                val piece = if (left < max) left else max
                left -= piece
                piece
            }
        }
    }

    // ---- 달력(Howard Hinnant 알고리즘) ----
    private fun civilFromDays(z0: Long): Triple<Long, Int, Int> {
        val z = z0 + 719_468
        val era = Math.floorDiv(z, 146_097L)
        val doe = Math.floorMod(z, 146_097L)
        val yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365
        val y = yoe + era * 400
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val d = (doy - (153 * mp + 2) / 5 + 1).toInt()
        val m = (if (mp < 10) mp + 3 else mp - 9).toInt()
        return Triple(if (m <= 2) y + 1 else y, m, d)
    }

    private fun daysFromCivil(y0: Long, m: Int, d: Int): Long {
        val y = if (m <= 2) y0 - 1 else y0
        val era = Math.floorDiv(y, 400L)
        val yoe = Math.floorMod(y, 400L)
        val mp = (if (m > 2) m - 3 else m + 9).toLong()
        val doy = (153 * mp + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097 + doe - 719_468
    }

    private fun satAdd(a: Long, b: Long): Long {
        val r = a + b
        return if (((a xor r) and (b xor r)) < 0) (if (a < 0) Long.MIN_VALUE else Long.MAX_VALUE) else r
    }

    private fun kstDays(epochMs: Long): Long = Math.floorDiv(satAdd(epochMs, KST_OFFSET_MS), DAY_MS)

    /** KST 기준 (년, 월). 정렬 가능. */
    data class Month(val y: Long, val m: Int) : Comparable<Month> {
        override fun compareTo(other: Month): Int = compareValuesBy(this, other, { it.y }, { it.m })
        override fun toString(): String = "%04d-%02d".format(java.util.Locale.ROOT, y, m)

        /** 그 달 다음 달 1일 00:00 KST의 에포크 ms(포화). */
        fun resetMs(): Long {
            val (ny, nm) = if (m >= 12) (y + 1) to 1 else y to (m + 1)
            val days = daysFromCivil(ny, nm, 1)
            val ms = if (Math.abs(days) > Long.MAX_VALUE / DAY_MS) (if (days > 0) Long.MAX_VALUE else Long.MIN_VALUE) else days * DAY_MS
            val r = satAdd(ms, -KST_OFFSET_MS)
            return if (r < 0) 0 else r
        }
    }

    fun monthOf(epochMs: Long): Month = civilFromDays(kstDays(epochMs)).let { Month(it.first, it.second) }

    /** `yyyy-mm`(연 4자리 이상, 월 01~12) 파싱. */
    fun parseMonth(s: String): Month? {
        val i = s.lastIndexOf('-')
        if (i < 0) return null
        val y = s.substring(0, i)
        val m = s.substring(i + 1)
        if (y.length < 4 || m.length != 2 || !y.all { it in '0'..'9' } || !m.all { it in '0'..'9' }) return null
        val mi = m.toInt()
        if (mi !in 1..12) return null
        return Month(y.toLongOrNull() ?: return null, mi)
    }

    /** 에포크 ms -> KST 기준 `yyyy-mm`. */
    fun kstMonthKey(epochMs: Long): String = monthOf(epochMs).toString()

    /** 다음 달 1일 00:00 KST의 에포크 ms(`reset_at`). */
    fun nextResetAtMs(epochMs: Long): Long = monthOf(epochMs).resetMs()

    /** 초기화까지 남은 일수(올림, UI의 "N일 뒤"). */
    fun daysUntilReset(epochMs: Long): Long {
        val d = maxOf(0L, nextResetAtMs(epochMs) - epochMs)
        return (d + DAY_MS - 1) / DAY_MS
    }
}

enum class QuotaScope { FILE, SMALL }

/** 한도 초과(`ERR_RELAY_QUOTA`로 이어짐). */
data class QuotaExceeded(val scope: QuotaScope, val remainingBytes: ULong, val resetAt: Long)

/**
 * 한 전송이 잡고 있는 예약. 환급은 전송별로 정확히 계산된다: 남은 원본 바이트 `r`에 대해 이 전송이 보유하는 가산량은
 * `min(보유량, with_surcharge(r))`이고 그보다 많은 보유분만 돌려준다. 작게 나눠 여러 번 반환해도 올림이 쌓이지 않고,
 * 전부 반환하면 보유량이 정확히 0이 된다.
 */
class Reservation {
    /** 아직 쓰지도 반환하지도 않은 원본 바이트. */
    var outstandingRaw: ULong = 0uL
        internal set

    /** 이 전송이 `reserved_bytes`에 보유 중인 가산량. */
    var held: ULong = 0uL
        internal set
}

/** 예약 실패 예외(한도 초과). */
class QuotaExceededException(val q: QuotaExceeded) : Exception("quota exceeded: ${q.scope}")

/**
 * 한 달 사용량. 월이 바뀌면(KST) 자동으로 새로 시작한다. 시계가 거꾸로 가도 이미 본 최대 월보다 이전으로 되돌아가지 않는다.
 * 판정 기준은 `reserved_bytes`이고 받는 기기가 보고한 `down_bytes`가 더 크면 그 값으로 보정한다.
 */
class MonthlyUsage private constructor(private val clock: LbClock, private var month: Usage.Month) {
    private var reservedBytes = 0uL
    private var downBytes = 0uL
    private var smallBytes = 0uL
    private var smallCount = 0uL
    private var warned = false

    constructor(clock: LbClock) : this(clock, Usage.monthOf(clock.nowMs()))

    private fun roll() {
        val cur = Usage.monthOf(clock.nowMs())
        if (cur > month) {
            month = cur
            reservedBytes = 0uL; downBytes = 0uL; smallBytes = 0uL; smallCount = 0uL
            warned = false
        }
    }

    fun reservedBytes(): ULong { roll(); return reservedBytes }
    fun downBytes(): ULong { roll(); return downBytes }
    fun month(): String { roll(); return month.toString() }

    /** 보정된 사용량 `max(reserved_bytes, down_bytes)`. */
    fun usedBytes(): ULong { roll(); return maxOf(reservedBytes, downBytes) }

    /** 이번 달 남은 파일 중계 용량(보정된 사용량 기준). */
    fun remainingBytes(): ULong {
        val u = usedBytes()
        return if (u >= Usage.FILE_LIMIT_BYTES) 0uL else Usage.FILE_LIMIT_BYTES - u
    }

    fun resetAt(): Long { roll(); return month.resetMs() }

    private fun fileExceeded() = QuotaExceeded(QuotaScope.FILE, remainingBytes(), resetAt())

    /**
     * 전송 [res]에 원본 [rawBytes](보통 5 MB 블록)를 예약한다. `used`(보정값)에 가산량을 더한 값이 한도(9,000,000,000)를
     * **넘으면** 실패, 딱 같으면 허용. 성공 시 가산된 예약량을 돌려준다. 실패는 [QuotaExceededException].
     */
    fun reserve(res: Reservation, rawBytes: ULong): ULong {
        roll()
        val cost = Usage.withSurcharge(rawBytes)
        val base = maxOf(reservedBytes, downBytes)
        val t = addU64(base, cost)
        if (t == null || t > Usage.FILE_LIMIT_BYTES) throw QuotaExceededException(fileExceeded())
        reservedBytes = t
        res.outstandingRaw = satAdd(res.outstandingRaw, rawBytes)
        res.held = satAdd(res.held, cost)
        return cost
    }

    /**
     * 큰 예약(예: 폴더·파일 전체)을 **1회 쓰기 증가 상한**(가산 후 2,200,000,000 이하)에 맞게 조각으로 나눠 예약한다. 조각은 원본
     * 2,000,000,000바이트 단위(가산 후 정확히 2,200,000,000)이고 마지막만 나머지다. 모두 예약되거나 하나도 예약되지 않는다
     * (한도를 넘으면 [QuotaExceededException], 상태 변화 없음). 돌려주는 값은 조각별 가산 예약량(= DB에 한 번씩 쓸 증가량)이며
     * 합계는 `withSurcharge(rawBytes)`와 같다. 월 한도 판정은 한 번 예약하는 것과 같다.
     */
    fun reserveSplit(res: Reservation, rawBytes: ULong): List<ULong> {
        roll()
        val total = Usage.withSurcharge(rawBytes)
        val base = maxOf(reservedBytes, downBytes)
        val t = addU64(base, total)
        if (t == null || t > Usage.FILE_LIMIT_BYTES) throw QuotaExceededException(fileExceeded())
        val costs = Usage.splitIncrements(rawBytes, Usage.RESERVE_PIECE_MAX_RAW_BYTES).map { Usage.withSurcharge(it) }.toList()
        res.outstandingRaw = satAdd(res.outstandingRaw, rawBytes)
        res.held = satAdd(res.held, total)
        reservedBytes = base + total
        return costs
    }

    /** 환급할 필요가 없는 일회성 예약(핸들 없음). 성공 시 가산된 예약량. */
    fun tryReserve(rawBytes: ULong): ULong = reserve(Reservation(), rawBytes)

    /** 전송 [res]가 쓰지 않은 예약분(원본 바이트)을 반환한다. 돌려준 가산량을 반환한다. */
    fun release(res: Reservation, unusedRawBytes: ULong): ULong {
        roll()
        res.outstandingRaw = if (res.outstandingRaw > unusedRawBytes) res.outstandingRaw - unusedRawBytes else 0uL
        val keep = minOf(res.held, Usage.withSurcharge(res.outstandingRaw))
        val refund = res.held - keep
        res.held = keep
        reservedBytes = if (reservedBytes > refund) reservedBytes - refund else 0uL
        return refund
    }

    /** 받는 기기의 다운로드 바이트(원본)를 기록한다(가산 계수 적용). */
    fun recordDownload(rawBytes: ULong) {
        roll()
        downBytes = satAdd(downBytes, Usage.withSurcharge(rawBytes))
    }

    /** 80% 경고를 낼 때가 됐는지(월당 1회, 보정된 사용량 기준). true를 돌려주면 이미 경고한 것으로 표시한다. */
    fun takeWarning(): Boolean {
        val used = usedBytes()
        return if (!warned && used >= Usage.WARN_BYTES) { warned = true; true } else false
    }

    private fun smallRemaining(): ULong =
        if (smallCount >= Usage.SMALL_LIMIT_COUNT) 0uL
        else if (smallBytes >= Usage.SMALL_LIMIT_BYTES) 0uL else Usage.SMALL_LIMIT_BYTES - smallBytes

    /** 소형 메시지 1건([bytes]) 계수. 건수 30,000 또는 100 MB를 **넘게** 되면 [QuotaExceededException](scope = SMALL). */
    fun tryCountSmall(bytes: ULong) {
        roll()
        val nb = satAdd(smallBytes, bytes)
        val nc = satAdd(smallCount, 1uL)
        if (nb > Usage.SMALL_LIMIT_BYTES || nc > Usage.SMALL_LIMIT_COUNT) {
            throw QuotaExceededException(QuotaExceeded(QuotaScope.SMALL, smallRemaining(), resetAt()))
        }
        smallBytes = nb
        smallCount = nc
    }

    companion object {
        /**
         * 저장된 값에서 복원. 월 키가 형식에 안 맞으면(`yyyy-mm`) 저장값을 버리고 새로 시작한다. 저장된 월이 현재 달보다 이전이면
         * 다음 호출에서 초기화되고, 이후(미래)이면 그 월을 "이미 본 최대 월"로 유지한다.
         */
        fun restore(
            clock: LbClock,
            month: String,
            reservedBytes: ULong,
            downBytes: ULong,
            smallBytes: ULong,
            smallCount: ULong,
            warned: Boolean,
        ): MonthlyUsage {
            val u = MonthlyUsage(clock)
            Usage.parseMonth(month)?.let {
                u.month = it
                u.reservedBytes = reservedBytes
                u.downBytes = downBytes
                u.smallBytes = smallBytes
                u.smallCount = smallCount
                u.warned = warned
            }
            return u
        }

        private fun satAdd(a: ULong, b: ULong): ULong = addU64(a, b) ?: ULong.MAX_VALUE
    }
}
