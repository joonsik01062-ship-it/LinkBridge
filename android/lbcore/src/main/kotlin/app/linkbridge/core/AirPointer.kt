package app.linkbridge.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * "허공 지휘봉"(폰을 레이저 포인터·지휘봉처럼 쓰는 모드)의 순수 계산. 센서·화면 없이 JVM 에서 시험한다.
 *
 * 왜 마우스보다 나은가: 마우스는 책상 위에서 손을 쓸어야 하지만 지휘봉은 화면 앞 허공에서 **가리키는 곳이 바로 커서**가 되고(레이저 포인터),
 * 손목을 휙 휘두르는 것만으로 창을 던지거나 슬라이드를 넘긴다. 발표할 때 노트북 앞에 앉아 있을 필요가 없다.
 *
 * 규칙: 폰 **윗변**(또는 뒷면)이 가리키는 방향의 세계 좌표(동·북·위)로 각도를 구하므로 화면 회전(가로·세로)과 무관하다 → 가로 화면 기울기 부호 문제가 없다.
 * 기준 맞추기(calibrate) 1회: 그때 가리키던 곳이 화면 가운데가 된다. 노트북에 보내는 것은 기존 `ptr move`(0~10000 정규화 좌표)뿐이라 새 메시지는 없다.
 */

/** 폰의 어느 쪽으로 가리키는가. */
enum class AirAxis(val label: String) {
    /** 화면을 위로 두고 윗변(스피커 쪽)을 리모컨처럼 화면에 겨눈다. */
    TOP("윗변으로 가리키기"),
    /** 폰을 세워 들고 뒷면(카메라 쪽)을 화면에 겨눈다. */
    BACK("뒷면으로 가리키기");
    fun next() = values()[(ordinal + 1) % values().size]
}

/** 지휘봉 모드. */
enum class WandMode(val label: String) {
    POINT("지휘봉"), PRESENT("발표");
    fun next() = values()[(ordinal + 1) % values().size]
}

enum class AirDir(val label: String) { UP("위로"), DOWN("아래로"), LEFT("왼쪽으로"), RIGHT("오른쪽으로") }
enum class AirSide { LEFT, RIGHT }

/** 정규화 좌표(0~10000). 노트북 `ptr move` 의 x·y 와 같은 단위. */
data class AirPos(val nx: Int, val ny: Int)

object AirMath {
    fun wrap180(d: Float): Float {
        var r = d % 360f
        if (r > 180f) r -= 360f
        if (r <= -180f) r += 360f
        return r
    }

    /** 단위 쿼터니언 (w,x,y,z). Android 회전 벡터 센서 값 (x,y,z,[w]) → 쿼터니언. w 가 없으면 계산한다. */
    fun normalize(w: Float, x: Float, y: Float, z: Float): FloatArray {
        val n = sqrt(w * w + x * x + y * y + z * z)
        return if (n < 1e-6f) floatArrayOf(1f, 0f, 0f, 0f) else floatArrayOf(w / n, x / n, y / n, z / n)
    }

    fun wFromVector(x: Float, y: Float, z: Float): Float = sqrt(max(0f, 1f - x * x - y * y - z * z))

    /** 장치 좌표 → 세계 좌표(동·북·위)로 돌리는 행렬을 벡터에 곱한다. */
    fun toWorld(q: FloatArray, ax: Float, ay: Float, az: Float): FloatArray {
        val w = q[0]; val x = q[1]; val y = q[2]; val z = q[3]
        return floatArrayOf(
            (1 - 2 * (y * y + z * z)) * ax + 2 * (x * y - w * z) * ay + 2 * (x * z + w * y) * az,
            2 * (x * y + w * z) * ax + (1 - 2 * (x * x + z * z)) * ay + 2 * (y * z - w * x) * az,
            2 * (x * z - w * y) * ax + 2 * (y * z + w * x) * ay + (1 - 2 * (x * x + y * y)) * az,
        )
    }

    /** 가리키는 방향(세계 좌표 단위 벡터). */
    fun pointing(q: FloatArray, axis: AirAxis): FloatArray =
        if (axis == AirAxis.TOP) toWorld(q, 0f, 1f, 0f) else toWorld(q, 0f, 0f, -1f)

    /** (방위각, 고도) 도. 방위각 = 북 0°·동 +90°(시계 방향), 고도 = 위 +. */
    fun yawPitch(p: FloatArray): Pair<Float, Float> {
        val yaw = Math.toDegrees(atan2(p[0].toDouble(), p[1].toDouble())).toFloat()
        val pitch = Math.toDegrees(asin(p[2].toDouble().coerceIn(-1.0, 1.0))).toFloat()
        return yaw to pitch
    }

    /** 시험·도구용: 축 (ax,ay,az)(단위 벡터) 주위로 [deg] 도 돌린 쿼터니언. */
    fun axisAngle(ax: Float, ay: Float, az: Float, deg: Float): FloatArray {
        val h = Math.toRadians(deg.toDouble() / 2.0)
        val s = sin(h).toFloat()
        return floatArrayOf(cos(h).toFloat(), ax * s, ay * s, az * s)
    }

    /** 쿼터니언 곱 a*b (b 를 먼저 적용하고 a 를 나중에). */
    fun mul(a: FloatArray, b: FloatArray): FloatArray = floatArrayOf(
        a[0] * b[0] - a[1] * b[1] - a[2] * b[2] - a[3] * b[3],
        a[0] * b[1] + a[1] * b[0] + a[2] * b[3] - a[3] * b[2],
        a[0] * b[2] - a[1] * b[3] + a[2] * b[0] + a[3] * b[1],
        a[0] * b[3] + a[1] * b[2] - a[2] * b[1] + a[3] * b[0],
    )
}

/**
 * 가리키는 각도 → 화면 위치(0~10000). 떨림은 속도에 따라 세기를 바꾸는 저역 필터(천천히 움직일 때는 많이 걸러 점이 가만히 있고,
 * 빠르게 움직일 때는 거의 거르지 않아 느리게 따라오지 않는다)와 작은 데드밴드로 줄인다.
 */
class AirAim {
    /** 화면 가로·세로 전체에 해당하는 각도(도). 작을수록 조금만 돌려도 끝까지 간다. */
    var spanX = 40f
    var spanY = 24f
    var axis = AirAxis.TOP
    /** 민감도 배율(미래 터치 [FtSens] 와 같은 값): 클수록 각도 범위를 줄여 더 예민하게. */
    var tf = 1f
    /** 필터 기본 차단 주파수(Hz)·속도 가산(Hz per deg/s). 값은 감으로 정했다 → 실기기에서 조정. */
    var minCutoffHz = 1.0f
    var beta = 0.02f
    /** 이만큼(정규화 단위) 안 움직이면 새 위치를 내지 않는다(8 = 0.08%, 1920px 화면에서 약 1.5px). */
    var step = 8
    /** 이 고도(도)보다 가파르게 위·아래를 보면 방위각이 불안정해 위치를 갱신하지 않는다. */
    var maxPitch = 70f

    private var needRef = true
    var refYaw = 0f; private set
    private var refPitch = 0f
    private var fy = 0f; private var fp = 0f
    private var haveF = false
    private var lastT = 0L
    var current: AirPos? = null; private set
    private var lastOut: AirPos? = null

    val calibrated: Boolean get() = !needRef

    fun calibrate() { needRef = true }
    fun reset() { needRef = true; haveF = false; current = null; lastOut = null; lastT = 0L }

    private fun alpha(dt: Float, cutoff: Float): Float {
        val tau = 1f / (2f * PI.toFloat() * cutoff)
        return dt / (dt + tau)
    }

    /** 회전 한 번. 위치가 [step] 이상 바뀌었을 때만 새 위치를 돌려준다. */
    fun feed(tMs: Long, q: FloatArray): AirPos? {
        val (yaw, pitch) = AirMath.yawPitch(AirMath.pointing(q, axis))
        if (abs(pitch) > maxPitch) return null
        if (needRef) {
            refYaw = yaw; refPitch = pitch; needRef = false; fy = 0f; fp = 0f; haveF = true; lastT = tMs
            val c = AirPos(5000, 5000); current = c; lastOut = c
            return c
        }
        val dy = AirMath.wrap180(yaw - refYaw); val dp = pitch - refPitch
        val dt = ((tMs - lastT) / 1000f).coerceIn(0.001f, 0.1f)
        lastT = tMs
        val speed = hypot(dy - fy, dp - fp) / dt
        val a = alpha(dt, minCutoffHz + beta * speed)
        fy += a * (dy - fy); fp += a * (dp - fp)
        val sx = max(5f, spanX / tf.coerceIn(0.5f, 2f)); val sy = max(5f, spanY / tf.coerceIn(0.5f, 2f))
        val nx = (5000f + fy / sx * 10000f).roundToInt().coerceIn(0, 10000)
        val ny = (5000f - fp / sy * 10000f).roundToInt().coerceIn(0, 10000) // 윗변을 들면 점이 위로
        val pos = AirPos(nx, ny)
        current = pos
        val l = lastOut
        if (l != null && abs(pos.nx - l.nx) < step && abs(pos.ny - l.ny) < step) return null
        lastOut = pos
        return pos
    }
}

/** 중력을 뺀 가속도가 없는 폰용: 가속도계 값에서 천천히 변하는 중력을 빼서 선형 가속도를 만든다. */
class GravityFilter {
    private var gx = 0f; private var gy = 0f; private var gz = 9.81f
    private var have = false
    fun feed(ax: Float, ay: Float, az: Float): FloatArray {
        if (!have) { gx = ax; gy = ay; gz = az; have = true }
        else { gx += 0.08f * (ax - gx); gy += 0.08f * (ay - gy); gz += 0.08f * (az - gz) }
        return floatArrayOf(ax - gx, ay - gy, az - gz)
    }
    fun reset() { have = false }
}

/**
 * 손목 휘두르기: 화면을 향한 기준에서 본 오른쪽/위/앞 가속도(m/s², 중력 제외)가 한 방향으로 짧게 크게 튀면 그 방향으로 한 번 알린다.
 * 휘두른 뒤 손이 멈추는 반대 방향 가속(되돌림)은 쉬는 시간으로 무시한다. 천천히 움직이거나(0.45초 넘게 걸림), 두 축이 비슷하게 섞이거나,
 * 앞뒤(찌르기)가 더 큰 움직임은 버린다. 문턱(8·13 m/s²)은 감으로 정했다 → 실기기에서 조정([tf] 로 한꺼번에 배율).
 */
class AirSwing {
    var tf = 1f
    var enterG = 8f
    var peakG = 13f
    /** 한 축이 다른 축보다 이만큼 이상 커야 방향으로 인정. */
    var dominance = 1.7f
    var maxMs = 450L
    var cooldownMs = 900L

    var active = false; private set
    var startT = 0L; private set
    private var pr = 0f; private var pu = 0f; private var pf = 0f
    private var cooldownUntil = 0L

    fun reset() { active = false; pr = 0f; pu = 0f; pf = 0f; cooldownUntil = 0L }

    private fun cancel(t: Long, rest: Long = 300L) { active = false; pr = 0f; pu = 0f; pf = 0f; cooldownUntil = t + rest }

    fun feed(tMs: Long, right: Float, up: Float, fwd: Float): AirDir? {
        if (tMs < cooldownUntil) { active = false; return null }
        val enter = enterG * tf; val peakNeed = peakG * tf
        val ar = abs(right); val au = abs(up)
        if (!active) {
            if (max(ar, au) < enter) return null
            active = true; startT = tMs; pr = 0f; pu = 0f; pf = 0f
        }
        if (ar > abs(pr)) pr = right
        if (au > abs(pu)) pu = up
        if (abs(fwd) > abs(pf)) pf = fwd
        if (tMs - startT > maxMs) { cancel(tMs); return null }
        val upDom = abs(pu) >= abs(pr)
        val dom = if (upDom) pu else pr
        val oth = if (upDom) pr else pu
        if (abs(dom) < peakNeed) return null // 아직 충분히 세지 않다(더 기다린다)
        val cur = if (upDom) up else right
        if (abs(cur) > 0.55f * abs(dom)) return null // 아직 가속 중
        // 가속이 꺾였다 → 방향 판정
        if (abs(dom) < dominance * abs(oth) || abs(pf) >= 0.9f * abs(dom)) { cancel(tMs); return null }
        val dir = if (upDom) (if (dom > 0) AirDir.UP else AirDir.DOWN) else (if (dom > 0) AirDir.RIGHT else AirDir.LEFT)
        active = false; pr = 0f; pu = 0f; pf = 0f; cooldownUntil = tMs + cooldownMs
        return dir
    }
}

/** 휘두르기 방향이 부르는 동작. 키 동작은 모두 [FtKeyRule] 을 통과하는 조합만 쓴다(시험 있음). */
sealed class AirAction(val label: String) {
    class Key(val key: FtKey, label: String) : AirAction(label)
    object WinFront : AirAction("가리킨 창 앞으로")
    object WinMinimize : AirAction("가리킨 창 최소화")
    class WinMonitor(val side: AirSide) : AirAction(if (side == AirSide.LEFT) "가리킨 창을 왼쪽 모니터로" else "가리킨 창을 오른쪽 모니터로")
    object LaserPulse : AirAction("레이저 강조")
}

object AirActions {
    fun forSwing(mode: WandMode, dir: AirDir): AirAction = when (mode) {
        WandMode.POINT -> when (dir) {
            AirDir.UP -> AirAction.WinFront
            AirDir.DOWN -> AirAction.WinMinimize
            AirDir.LEFT -> AirAction.WinMonitor(AirSide.LEFT)
            AirDir.RIGHT -> AirAction.WinMonitor(AirSide.RIGHT)
        }
        WandMode.PRESENT -> when (dir) {
            AirDir.RIGHT -> AirAction.Key(FtKey("ArrowRight"), "다음 슬라이드")
            AirDir.LEFT -> AirAction.Key(FtKey("ArrowLeft"), "이전 슬라이드")
            AirDir.UP -> AirAction.LaserPulse
            AirDir.DOWN -> AirAction.Key(FtKey("b"), "화면 검게/되돌리기")
        }
    }

    /** 도움말에 보이는 표(방향 → 동작 이름). */
    fun legend(mode: WandMode): List<Pair<AirDir, String>> = AirDir.values().map { it to forSwing(mode, it).label }
}

sealed class WandOut {
    /** 노트북 커서를 이 위치로(`ptr move`). */
    data class Move(val pos: AirPos) : WandOut()
    /** 휘두르기 확정. [pos] 는 휘두르기 직전에 가리키던 위치(팔이 움직인 뒤가 아니다). */
    data class Swing(val dir: AirDir, val action: AirAction, val pos: AirPos) : WandOut()
    object Recentered : WandOut()
}

/**
 * 합친 엔진: 회전(가리키기)과 선형 가속(휘두르기)을 받아 [WandOut] 을 낸다. 잠금 처리는 부르는 쪽(미래 터치 잠금 규칙)이 한다:
 * 잠겨 있을 때는 [onRotation]·[onAccel] 을 아예 부르지 않는다.
 * 휘두르는 동안(가속이 문턱을 넘는 순간부터 끝난 뒤 0.6초) 점이 팔과 함께 튀지 않도록 위치 갱신을 멈추고,
 * 확정되면 휘두르기 **직전**(시작 0.1초 전) 위치를 대상으로 삼는다.
 */
class AirWandEngine {
    val aim = AirAim()
    val swing = AirSwing()
    var mode = WandMode.POINT
    var sensitivity: Int = 3
        set(v) { field = v.coerceIn(1, 5); val f = FtSens.factor(field); aim.tf = 1f / f; swing.tf = f }

    private var q: FloatArray? = null
    private val history = ArrayDeque<Triple<Long, Int, Int>>()
    private var holdUntil = 0L
    private var resync = false

    init { sensitivity = 3 }

    fun calibrate(): List<WandOut> { aim.calibrate(); return listOf(WandOut.Recentered) }
    fun reset() { aim.reset(); swing.reset(); history.clear(); holdUntil = 0L; q = null; resync = false }

    private fun frozen(tMs: Long) = swing.active || tMs < holdUntil

    fun onRotation(tMs: Long, w: Float, x: Float, y: Float, z: Float): List<WandOut> {
        val qq = AirMath.normalize(w, x, y, z)
        q = qq
        val pos = aim.feed(tMs, qq)
        if (pos != null) {
            history.addLast(Triple(tMs, pos.nx, pos.ny))
            while (history.isNotEmpty() && tMs - history.first().first > 600) history.removeFirst()
        }
        if (frozen(tMs)) { if (pos != null) resync = true; return emptyList() }
        if (resync) { resync = false; return aim.current?.let { listOf(WandOut.Move(it)) } ?: emptyList() }
        return if (pos != null) listOf(WandOut.Move(pos)) else emptyList()
    }

    /** 장치 좌표 선형 가속(중력 제외). */
    fun onAccel(tMs: Long, ax: Float, ay: Float, az: Float): List<WandOut> {
        val qq = q ?: return emptyList()
        if (!aim.calibrated) return emptyList()
        val wv = AirMath.toWorld(qq, ax, ay, az)
        val psi = Math.toRadians(aim.refYaw.toDouble())
        val c = cos(psi).toFloat(); val s = sin(psi).toFloat()
        val right = wv[0] * c - wv[1] * s
        val fwd = wv[0] * s + wv[1] * c
        val dir = swing.feed(tMs, right, wv[2], fwd) ?: return emptyList()
        holdUntil = tMs + 600
        val before = history.lastOrNull { it.first <= swing.startT - 100 } ?: history.firstOrNull()
        val pos = before?.let { AirPos(it.second, it.third) } ?: aim.current ?: AirPos(5000, 5000)
        resync = true
        return listOf(WandOut.Move(pos), WandOut.Swing(dir, AirActions.forSwing(mode, dir), pos))
    }
}

/**
 * 손가락·공중 마우스(상대 이동)를 쓰는 동안 지휘봉의 절대 좌표를 멈춘다. 지휘봉은 손 떨림만으로도 '지금 겨눈 곳'을 다시 보내
 * 커서가 그 자리로 되돌아가기(귀소) 때문이다. 손을 뗀 뒤에도 겨눈 곳이 [resumeDistance] 넘게 달라져야(일부러 겨눌 때) 다시 보낸다.
 */
class AbsYield(private val idleMs: Long = 1000, private val resumeDistance: Int = 400) {
    private var manualAt = Long.MIN_VALUE / 2
    private var holding = false
    private var anchor: AirPos? = null

    /** 상대 이동·버튼을 손으로 보냈다. */
    fun manual(nowMs: Long) { manualAt = nowMs; holding = true; anchor = null }

    /** 지금 [pos] 를 노트북에 보내도 되는가. */
    fun allow(nowMs: Long, pos: AirPos): Boolean {
        if (!holding) return true
        val a = anchor
        if (nowMs - manualAt < idleMs || a == null) { anchor = pos; return false }
        if (kotlin.math.abs(pos.nx - a.nx) + kotlin.math.abs(pos.ny - a.ny) < resumeDistance) return false
        holding = false; anchor = null
        return true
    }
}

/**
 * 지휘봉이 "쓰는 중"인지 판정한다. 센서는 가만히 들고 있어도 주기적으로 같은(떨리는) 값을 내므로,
 * 이동 출력이 있다는 것만으로 쓰는 중이라 치면 자동 잠금이 영영 안 걸린다.
 * 마지막으로 "쓰는 중"이라 알린 위치에서 [threshold](0~10000 단위)보다 더 움직였을 때만 알린다. 휘두르기는 항상 쓰는 중.
 */
class WandUseGate(private val threshold: Int = 150) {
    private var ax = Int.MIN_VALUE; private var ay = 0

    fun moved(nx: Int, ny: Int): Boolean {
        if (ax == Int.MIN_VALUE || kotlin.math.abs(nx - ax) + kotlin.math.abs(ny - ay) >= threshold) { ax = nx; ay = ny; return true }
        return false
    }

    fun reset() { ax = Int.MIN_VALUE }
}
