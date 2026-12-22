package app.linkbridge.core

import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 터치패드(폰 마우스) 손가락 움직임 → 노트북 커서 이동량의 순수 계산.
 *
 * - **손가락 속도에 따른 가속 곡선**: 아주 느린 손놀림(≤[PRECISE_MM_S])은 [PRECISE_MIN]~1.0 으로 내려가는 정밀 구간, 느린 손놀림(≤[SLOW_MM_S])은 배율 1.0(= 감도 설정값 그대로), 빠른 손놀림(≥[FAST_MM_S])은 최대 `1+[MAX_BOOST]`배,
 *   그 사이는 부드럽게(smoothstep). 속도는 mm/s(폰 화면 밀도로 환산)라 화면 크기·터치 보고 주기(60/120/240Hz)에 상관없이 같은 손놀림이 같은 배율을 받는다.
 *   (이전에는 '한 번의 터치 이벤트 이동 픽셀 수'로 배율을 정해 이벤트가 잦은 폰에서 가속이 약해지고 모아 오는 폰에서 세졌다.)
 * - **소수점 이월**: 정수 픽셀로 보내고 남은 소수는 다음으로 넘긴다([Carry]). 아주 작은 움직임도 모이면 반드시 나간다.
 */
object PadMotion {
    /** 정밀 구간: 이 속도(mm/s) 이하에서는 배율이 [PRECISE_MIN] 까지 부드럽게(smoothstep) 내려가 한 픽셀 맞추기가 쉽다. 값은 감으로 정했다 → 실기기에서 조정. */
    const val PRECISE_MM_S = 8.0
    /** 정지에 가까운 속도에서의 배율 하한(감도 설정값의 50%). 소수 이월([Carry])이 있어 더 작아져도 움직임은 모여서 나간다. */
    const val PRECISE_MIN = 0.5
    const val SLOW_MM_S = 20.0
    const val FAST_MM_S = 380.0
    const val MAX_BOOST = 3.4
    /** 속도 평활 시간 상수(ms): 터치 보고 하나의 잡음으로 배율이 출렁이지 않게. */
    const val SPEED_TAU_MS = 20.0
    /** 터치 보고 간격 하한(ms). 같은 시각에 묶여 온 표본이 0으로 나누지 않게. */
    const val MIN_DT_MS = 2.0
    /** 손가락을 대고 첫 표본의 간격(앞 표본이 없다): 보통의 터치 보고 한두 번 간격으로 잡아, 첫 걸음이 순간 속도로 튀지 않게. */
    const val FIRST_DT_MS = 16.0

    /** 손가락 속도(mm/s)에 대한 배율([PRECISE_MIN] ~ 1+[MAX_BOOST]). 연속·단조 증가. [PRECISE_MM_S]~[SLOW_MM_S] 는 1.0 고정. */
    fun boost(speedMmS: Double): Double {
        if (speedMmS < PRECISE_MM_S) {
            val u = (speedMmS / PRECISE_MM_S).coerceIn(0.0, 1.0)
            return PRECISE_MIN + (1.0 - PRECISE_MIN) * u * u * (3 - 2 * u)
        }
        val t = ((speedMmS - SLOW_MM_S) / (FAST_MM_S - SLOW_MM_S)).coerceIn(0.0, 1.0)
        return 1.0 + MAX_BOOST * t * t * (3 - 2 * t)
    }

    /** 감도 설정값 단계(작은 값 = 정밀, 큰 값 = 빠름). 기본은 [DEFAULT_SPEED]번째. */
    val SPEEDS = floatArrayOf(0.5f, 0.7f, 1.0f, 1.4f, 2.0f, 2.8f, 4.0f)
    const val DEFAULT_SPEED = 3
    /** 속도를 한 번도 바꾸지 않은 사람의 손가락 커서 배율("살짝 느리다"는 평으로 1.4 → 1.7). 고른 값이 있으면 그 단계 그대로다. */
    const val DEFAULT_GAIN = 1.7f

    /** 손가락 커서 배율: [saved]는 저장된 단계 번호, 저장한 적이 없으면 null. */
    fun gainFor(saved: Int?): Float = if (saved == null) DEFAULT_GAIN else SPEEDS[saved.coerceIn(0, SPEEDS.size - 1)]

    /** 화면 점 하나의 길이 → mm 환산용 밀도(인치당 점 수)가 이상하면 쓸 기본값. */
    const val FALLBACK_DPI = 400.0

    /** 소수점 이월: [add]로 더하고 [take]로 정수 픽셀을 꺼낸다. 합계는 늘 정확하다(`꺼낸 합 + 남은 값 = 더한 합`). */
    class Carry {
        private var rx = 0.0; private var ry = 0.0
        fun add(dx: Double, dy: Double) { rx += dx; ry += dy }
        /** 정수로 반올림해 꺼낸다(남은 소수는 이월). 둘 다 0이면 null. */
        fun take(): Pair<Int, Int>? {
            val ix = rx.roundToInt(); val iy = ry.roundToInt()
            rx -= ix; ry -= iy
            return if (ix == 0 && iy == 0) null else ix to iy
        }
        fun clear() { rx = 0.0; ry = 0.0 }
        /** 아직 안 나간 값(시험·진단용). */
        fun pending(): Pair<Double, Double> = rx to ry
    }

    /**
     * 터치 보고를 받아 가속을 적용한 이동량을 [Carry]에 쌓는다. 시계는 부르는 쪽이 준다(ms).
     * @param xdpi 폰 화면의 가로 밀도(점/인치), 속도를 mm로 환산할 때 쓴다.
     */
    class Pointer(private val xdpi: Double) {
        val carry = Carry()
        private var speed = 0.0 // mm/s, 평활
        private var lastT = Long.MIN_VALUE

        fun reset() { carry.clear(); speed = 0.0; lastT = Long.MIN_VALUE }

        /** 지금 평활 속도(mm/s). */
        fun speedMmS() = speed

        /** 터치 이동 한 번: 폰 픽셀 [dx],[dy], 시각 [tMs], 감도 [gain]. 쌓은 배율(가속 포함)을 돌려준다. */
        fun move(dx: Float, dy: Float, tMs: Long, gain: Float): Double {
            val dpi = if (xdpi.isFinite() && xdpi > 50.0) xdpi else FALLBACK_DPI
            val dt = if (lastT == Long.MIN_VALUE) FIRST_DT_MS else max(MIN_DT_MS, (tMs - lastT).toDouble())
            lastT = tMs
            val mm = hypot(dx.toDouble(), dy.toDouble()) / dpi * 25.4
            val inst = mm / dt * 1000.0
            val a = 1.0 - exp(-dt / SPEED_TAU_MS)
            speed += (inst - speed) * a
            // 이번 표본 자체가 크게 빠르면 평활 값이 따라오기를 기다리지 않고 높은 쪽을 쓴다(빠르게 쓸어 넘길 때 첫 걸음이 굼뜨지 않게).
            val f = gain * boost(max(speed, inst * 0.5))
            carry.add(dx * f, dy * f)
            return f.toDouble()
        }
    }

}
