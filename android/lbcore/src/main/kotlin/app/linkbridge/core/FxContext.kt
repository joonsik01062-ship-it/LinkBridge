package app.linkbridge.core

import kotlin.math.acos
import kotlin.math.sqrt

/**
 * 상황 인식 자동 전환(미래 도구)의 순수 판정. 가속도·근접·조도(선택)·자이로 크기로 폰이 지금 어떤 상태인지 가린다.
 *  - FLAT: 책상에 화면을 위로 평평히 → 터치패드
 *  - UPRIGHT: 세워 두거나 세워 들고 들여다봄 → 자비스 HUD
 *  - AIR: 비스듬히 손에 들고 움직임 → 허공 지휘봉·허공 그리기
 *  - POCKET: 근접 가림 + 어두움(+ 평평·뒤집힘이 아님) → 잠금
 *  - FACE_DOWN: 화면을 아래로 엎음(뒤집기 집중 모드와 같은 자세) → 전환하지 않고 쉼
 * 오작동 방지: 같은 후보가 [dwellMs] 동안 이어져야 바뀌고, 바뀐 뒤 [holdMs] 안에는 다시 바뀌지 않으며(주머니 진입만 예외로 빠름),
 * 각도 경계는 들어갈 때·나올 때 문턱이 달라(히스테리시스) 경계에서 깜빡이지 않는다. 문턱은 실기기에서 조정해야 한다(미확인).
 */
enum class FxMode(val label: String, val suggest: String) {
    UNKNOWN("확인 중", "자세를 알아보는 중이에요"),
    FLAT("눕혀 둠", "핸드폰 마우스로 바꿔요"),
    UPRIGHT("세워 둠", "미래 도구 화면에 있어요"),
    AIR("손에 듦", "그대로 둬요"),
    POCKET("주머니", "잠금: 모든 전송 멈춤"),
    FACE_DOWN("엎어 둠", "쉬는 중(아무것도 안 보내요)"),
}

class FxContextEngine(
    /** 같은 후보가 이만큼 이어져야 확정(ms). */
    var dwellMs: Long = 700,
    /** 확정 뒤 이 시간 안에는 다른 모드로 안 바뀐다(ms). 주머니 진입은 예외. */
    var holdMs: Long = 1500,
    /** 주머니 확정까지(ms). 안전 쪽이라 짧게. */
    var pocketMs: Long = 600,
    /** 주머니에서 나오는 데 필요한 '가림 풀림' 지속(ms). */
    var pocketExitMs: Long = 1200,
) {
    var mode: FxMode = FxMode.UNKNOWN; private set
    private var gx = 0f; private var gy = 0f; private var gz = 0f
    private var haveG = false
    private var motion = 0f
    private var cand = FxMode.UNKNOWN
    private var candSince = 0L
    private var changedAt = Long.MIN_VALUE / 2
    private var nearSince = -1L
    private var farSince = -1L
    private var lastT = 0L

    /** 기울기(도): 화면 법선(z)과 중력 사이 각. 0=화면 위로 평평, 90=세움, 180=엎음. */
    var tiltDeg = 0f; private set

    fun reset() { mode = FxMode.UNKNOWN; haveG = false; cand = FxMode.UNKNOWN; candSince = 0; changedAt = Long.MIN_VALUE / 2; nearSince = -1; farSince = -1; motion = 0f }

    /**
     * 센서 한 표본. [ax],[ay],[az] 는 중력 포함 가속도(m/s²), [gyroMag] 는 자이로 크기(rad/s, 모르면 0),
     * [near] 는 근접 센서 가림(센서 없으면 null), [lux] 는 조도(센서 없으면 null). 모드가 **바뀐 순간**에만 새 모드를, 아니면 null.
     */
    fun feed(tMs: Long, ax: Float, ay: Float, az: Float, gyroMag: Float, near: Boolean?, lux: Float?): FxMode? {
        lastT = tMs
        // 중력 저역통과 + 움직임 에너지(중력과의 차이)
        if (!haveG) { gx = ax; gy = ay; gz = az; haveG = true }
        else { gx += 0.15f * (ax - gx); gy += 0.15f * (ay - gy); gz += 0.15f * (az - gz) }
        val dev = sqrt((ax - gx) * (ax - gx) + (ay - gy) * (ay - gy) + (az - gz) * (az - gz))
        motion += 0.1f * ((dev + gyroMag * 2f) - motion)
        val gm = sqrt(gx * gx + gy * gy + gz * gz).coerceAtLeast(0.1f)
        tiltDeg = Math.toDegrees(acos((gz / gm).coerceIn(-1f, 1f).toDouble())).toFloat()

        // 근접·어두움 지속 시간
        val dark = lux == null || lux < DARK_LUX
        val covered = near == true && dark
        if (covered) { if (nearSince < 0) nearSince = tMs; farSince = -1 } else { nearSince = -1; if (farSince < 0) farSince = tMs }

        val c = classify(covered, tMs)
        if (c != cand) { cand = c; candSince = tMs }
        val need = when {
            c == FxMode.POCKET -> pocketMs
            mode == FxMode.POCKET -> pocketExitMs
            else -> dwellMs
        }
        if (cand != mode && tMs - candSince >= need) {
            val pocketEntry = cand == FxMode.POCKET
            if (!pocketEntry && tMs - changedAt < holdMs) return null
            mode = cand; changedAt = tMs
            return mode
        }
        return null
    }

    private fun classify(covered: Boolean, tMs: Long): FxMode {
        // 가림+어둠이고 평평·엎음이 아니면 주머니. (엎어 둔 폰도 가려지고 어두우므로 먼저 거른다)
        val flatUp = tiltDeg < ENTER_FLAT
        val down = tiltDeg > ENTER_DOWN
        if (covered && !flatUp && !down) return FxMode.POCKET
        if (mode == FxMode.POCKET && covered) return FxMode.POCKET // 나올 땐 가림이 풀려야
        // 히스테리시스: 지금 모드에 머물 땐 문턱을 넓게. 많이 움직이면(손에 들고 휘두름) 자세와 상관없이 AIR.
        val t = tiltDeg
        val moving = motion >= (if (mode == FxMode.AIR) AIR_MOTION * 0.6f else AIR_MOTION)
        return when {
            down || (mode == FxMode.FACE_DOWN && t > ENTER_DOWN - HYS) -> FxMode.FACE_DOWN
            moving -> FxMode.AIR
            t < (if (mode == FxMode.FLAT) ENTER_FLAT + HYS else ENTER_FLAT) -> FxMode.FLAT
            t >= (if (mode == FxMode.UPRIGHT) UPRIGHT_MIN - HYS else UPRIGHT_MIN) && t <= UPRIGHT_MAX -> FxMode.UPRIGHT
            else -> FxMode.AIR
        }
    }

    /** 폰이 한 줄로 알려 줄 현재 상태 이유(화면 안내). */
    fun explain(): String = "${mode.label} · 기울기 ${tiltDeg.toInt()}° · 움직임 ${"%.1f".format(motion)}"

    companion object {
        const val DARK_LUX = 8f
        const val ENTER_FLAT = 25f
        const val UPRIGHT_MIN = 65f
        const val UPRIGHT_MAX = 125f
        const val ENTER_DOWN = 150f
        const val HYS = 8f
        /** 이보다 크게 움직이면 '손에 들고 휘두르는 중'(AIR). */
        const val AIR_MOTION = 2.5f
    }
}

/**
 * '눕히면 마우스'의 화면 바꾸기 규칙(순수). 미래 도구 화면과 핸드폰 마우스 화면이 **각자 앞에 있을 때** 자기 센서로 판정해 양쪽으로 오간다
 * (한쪽만 보면 넘어간 뒤 돌아올 수 없다). 켜자마자 튀지 않게, 실제로 자세를 **바꾼** 때만 넘긴다.
 */
object FxFlip {
    /** 미래 도구 → 핸드폰 마우스: 세워/들고 있다가 눕혔을 때. */
    fun toPad(previous: FxMode, now: FxMode) = now == FxMode.FLAT && previous != FxMode.UNKNOWN && previous != FxMode.FLAT
    /** 스위치를 방금 켰는데 폰이 이미 누워 있었다(화면을 바꾸지 않고 방법을 알려 줄 때). */
    fun alreadyFlat(justOn: Boolean, previous: FxMode, now: FxMode) = justOn && previous == FxMode.UNKNOWN && now == FxMode.FLAT
    /** 핸드폰 마우스 → 미래 도구: 눕혀 둔 적이 있고 지금 세웠을 때. */
    fun back(wasFlat: Boolean, now: FxMode) = wasFlat && now == FxMode.UPRIGHT
    /** 모드가 '세움'이 안 돼도(평소 손에 든 각도) 눕혀 둔 폰을 이 각도 넘게 [RAISE_HOLD_MS] 동안 들면 돌아간다. */
    fun raised(tiltDeg: Float) = tiltDeg >= RAISE_DEG
    const val RAISE_DEG = 45f
    const val RAISE_HOLD_MS = 1000L
}

/** 모드별 동작과 안전 규칙(잠금 중엔 무엇도 보내지 않는다). */
object FxContextPolicy {
    /** 이 모드에서 노트북으로 입력을 보내도 되는가. */
    fun mayTransmit(m: FxMode): Boolean = m != FxMode.POCKET && m != FxMode.FACE_DOWN
    /** 모드가 바뀔 때 진동 횟수(주머니 = 길게 1번, 나머지 짧게 1번, 알 수 없음 0). */
    fun buzz(m: FxMode): Int = when (m) { FxMode.UNKNOWN -> 0; else -> 1 }
    /** 자동 전환으로 열어도 되는 도구 이름(화면에서 쓰는 페이지 아이디). */
    fun page(m: FxMode): String? = when (m) {
        FxMode.FLAT -> "pad"; FxMode.UPRIGHT -> "hud"; FxMode.AIR -> "pen"; else -> null
    }
}
