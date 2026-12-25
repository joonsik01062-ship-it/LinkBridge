package app.linkbridge.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * 허공 포인터(미래 터치 · 카메라 손 추적)의 순수 로직. 입력은 MediaPipe Hand Landmarker 가 읽은 한 손의 랜드마크 21개([HandFrame]),
 * 출력은 [AirOut] 이다. 카메라·모델·화면은 app 모듈이 맡고, 여기서는 JVM 시험으로 판정·떨림 제거·안전 해제를 확인한다.
 * 기존 [HandRemote](도구 탭의 '손 인식 시험'이 쓰는 1초 유지식 리모컨)와는 별개다.
 *
 * 문턱 값(집게 거리, 끌기 시작 거리, 떨림 반지름 등)은 합성 손으로만 시험했고 실기기에서는 확인하지 못했다 → [AirConfig] 로 모았고 감도 1~5 로 조정한다.
 */

/** One-Euro 필터(Casiez 2012): 느릴 땐 강하게 부드럽게, 빠를 땐 지연 없이 따라간다. 시간 단위는 초. */
class OneEuro(private val minCutoff: Float = 0.8f, private val beta: Float = 6f, private val dCutoff: Float = 1f) {
    private var has = false
    private var xp = 0f; private var dxp = 0f; private var tp = 0f
    fun reset() { has = false }
    private fun alpha(cut: Float, dt: Float): Float { val tau = 1f / (2f * PI.toFloat() * cut); return 1f / (1f + tau / dt) }
    fun filter(tSec: Float, x: Float): Float {
        if (!has) { has = true; xp = x; dxp = 0f; tp = tSec; return x }
        val dt = (tSec - tp).coerceAtLeast(1e-3f); tp = tSec
        dxp += alpha(dCutoff, dt) * ((x - xp) / dt - dxp)
        xp += alpha(minCutoff + beta * abs(dxp), dt) * (x - xp)
        return xp
    }
}

/** 감도(1~5, 5 가 가장 민감)로 정해지는 값. */
class AirConfig(level: Int, pinchLevel: Int = 3, areaLevel: Int = 3, val latch: Boolean = true, val autoRest: Boolean = true) {
    private val i = level.coerceIn(1, 5) - 1
    private val pi = pinchLevel.coerceIn(1, 5) - 1
    /** 정규화 이동 1.0(프레임 너비 전체) → 노트북 포인터 픽셀. */
    val gainPx: Float = floatArrayOf(1100f, 1500f, 2000f, 2700f, 3600f)[i]
    /** 정규화 세로 이동 1.0 → 휠 눈금 수. */
    val scrollGain: Float = floatArrayOf(55f, 75f, 95f, 125f, 165f)[i]
    /** 집게로 보는 거리(손 크기 비율): 닿음 / 떨어짐(히스테리시스). 기본(3)은 '살짝 닿아도' 되는 넉넉한 쪽, 5 가 가장 넉넉. 감도와 따로 조정. */
    val pinchOn: Float = floatArrayOf(0.20f, 0.25f, 0.30f, 0.35f, 0.40f)[pi]
    val pinchOff: Float = pinchOn + 0.18f
    /** 프레임 가장자리 여유: 이 안쪽까지만 '화면 안'. 넓게(3)=팔을 안 들어도 가장자리·아래쪽 손을 인식. */
    val edge: Float = floatArrayOf(0.07f, 0.04f, 0.008f)[(areaLevel.coerceIn(1, 3)) - 1]
    /** 집은 채 이만큼(프레임 비율) 움직이면 끌기 시작. */
    val dragStart: Float = floatArrayOf(0.055f, 0.048f, 0.040f, 0.034f, 0.028f)[i]
}

/**
 * 한 프레임의 손. [image] 는 똑바로 세운 카메라 영상 좌표(0..1, 거울 보정 전 — 앞 카메라라 영상의 왼쪽이 사용자의 오른쪽),
 * [world] 는 모델이 주는 3D 좌표(미터). 손 모양은 [world] 로 판정해 손이 카메라 쪽을 향해 짧아 보여도 알아본다.
 * [score] 는 모델의 신뢰도, [aspect] 는 영상의 가로/세로.
 */
data class HandFrame(val image: List<HandPt>, val world: List<HandPt>? = null, val score: Float = 1f, val aspect: Float = 1f)

/** 화면에 크게 보여 주는 상태([label])와 그 이유·다음 행동([hint]). [handSeen] 이 false 면 커서는 절대 움직이지 않는다. */
enum class AirMode(val label: String, val hint: String, val handSeen: Boolean = true) {
    NO_HAND("손 안 보임", "손 전체가 미리보기 안에 들어오게 해 주세요", false),
    TOO_FAR("손 안 보임", "손이 너무 멀어요. 조금 더 가까이", false),
    UNSURE("손 안 보임", "손이 흐릿해요. 밝은 곳에서 손바닥을 카메라 쪽으로", false),
    CHECK("멈춤", "손 확인 중…"),
    POINT("움직이는 중", "검지로 움직여요 · 엄지를 붙이면 클릭"),
    NEAR("멈춤", "집는 중 · 커서 고정"),
    PINCH("집음", "떼면 클릭 · 집은 채 움직이면 끌기"),
    DRAG("집음", "끌기 중 · 손가락을 떼면 놓기"),
    LATCH("집음", "끌기 고정 · 다시 집으면 놓기"),
    RCLICK("집음", "오른쪽 클릭(엄지-중지)"),
    SCROLL("스크롤", "검지+중지(브이)를 위아래로"),
    CLUTCH("멈춤", "손 펴기·주먹은 쉬기 · 손을 옮긴 뒤 검지만 펴면 다시"),
    EDGE("멈춤", "손이 화면 가장자리예요. 가운데로"),
    REST("멈춤", "가만히 있어서 쉬는 중 · 크게 움직이거나 집으면 다시"),
    OTHER("멈춤", "검지만 펴 주세요"),
}

sealed class AirOut {
    data class Move(val dx: Int, val dy: Int) : AirOut()
    data class Scroll(val dy: Int) : AirOut()
    /** [action] 은 "click"/"down"/"up". */
    data class Button(val b: Char, val action: String) : AirOut()
}

object AirMap {
    /** 노트북으로 보낼 INPUT_EVENT. */
    fun events(o: AirOut): List<Json.Obj> = when (o) {
        is AirOut.Move -> listOf(ScreenMessages.rel(o.dx, o.dy))
        is AirOut.Scroll -> listOf(ScreenMessages.wheel(o.dy.coerceIn(-40, 40)))
        is AirOut.Button -> listOf(ScreenMessages.btn(o.b, o.action))
    }
}

/**
 * 허공 포인터 상태기계. 프레임마다 [feed] (손이 없으면 null), 그리고 따로 주기적으로 [tick] 을 부른다.
 * - 검지만 폄: 마우스처럼 상대 이동(One-Euro·떨림 무시·가속). 손이 새로 보이면 [ARM_FRAMES] 프레임 확인한 뒤 그 자리를 기준으로 삼아 점프가 없다.
 * - 엄지-검지 집기: 가까워지면 커서 고정 → 닿으면 '집음'. 그대로 떼면 클릭, 집은 채 움직이면(검지 뿌리 기준) 끌기. 거리는 손 크기 대비, 히스테리시스.
 * - 엄지-중지 = 오른쪽 클릭, 브이(검지+중지) 위아래 = 스크롤.
 * - 손 펴기·주먹: 클러치(아무것도 안 움직임). 손을 편한 곳으로 옮기고 다시 검지를 펴면 된다.
 * 안전: 손이 없거나 신뢰도가 낮으면 커서는 움직이지 않는다. [LOST_MS] 넘게 사라지면·[release]·[tick] 의 [WATCHDOG_MS] 무입력이면 눌린 버튼을 뗀다.
 */
class AirEngine(sens: Int = 3) {
    private var lvSens = sens; private var lvPinch = 3; private var lvArea = 3; private var optLatch = false; private var optRest = false
    var cfg = AirConfig(sens, latch = false, autoRest = false); private set
    fun setSensitivity(level: Int) { lvSens = level; rebuild() }
    /** 설정 한 번에: 감도 1~5, 집게 넉넉함 1~5, 인식 영역 1~3(3 = 가장자리까지), 끌기 고정, 2초 정지 자동 일시정지. */
    fun configure(sens: Int, pinch: Int, area: Int, latch: Boolean, autoRest: Boolean) { lvSens = sens; lvPinch = pinch; lvArea = area; optLatch = latch; optRest = autoRest; rebuild() }
    private fun rebuild() { cfg = AirConfig(lvSens, lvPinch, lvArea, optLatch, optRest) }
    /** 보정 화면용: 최근 프레임의 엄지-검지 끝 거리(손 크기 비율, 손이 없으면 -1). */
    var lastPinchRatio = -1f; private set
    var mode = AirMode.NO_HAND; private set
    val buttonDown: Boolean get() = down

    private enum class Raw { NONE, POINT, TWO, FIST, OPEN, OTHER, PINCH_I, PINCH_M }
    private val fx = OneEuro(); private val fy = OneEuro()
    private var havePrev = false
    private var px = 0f; private var py = 0f; private var pt = 0L
    private var fxv = 0f; private var fyv = 0f
    /** 떨림 무시 기준점: 필터 값이 반지름 [DEAD] 밖으로 나간 만큼만 움직인다. */
    private var dzx = 0f; private var dzy = 0f
    private var mvx = 0f; private var mvy = 0f; private var spd = 0f
    private var remX = 0f; private var remY = 0f; private var remS = 0f
    private var cur = Raw.NONE; private var candRaw = Raw.NONE; private var candN = 0
    private var down = false
        set(v) { field = v; if (!v) latched = false }
    private var latched = false; private var swallow = false
    private var resting = false
    private var restAx = 0f; private var restAy = 0f; private var restSince = 0L
    private var pinchSince = 0L; private var pinchFrames = 0; private var ax = 0f; private var ay = 0f
    private var lostSince = -1L
    private var seenFrames = 0
    private var lastWrist: HandPt? = null
    private var lastFeedT = 0L

    private fun d(a: HandPt, b: HandPt): Float { val x = a.x - b.x; val y = a.y - b.y; val z = a.z - b.z; return sqrt(x * x + y * y + z * z) }

    private fun resetTrack() { fx.reset(); fy.reset(); havePrev = false; remX = 0f; remY = 0f; remS = 0f }

    private fun rawShape(l: List<HandPt>): Raw {
        val s = d(l[0], l[9])
        val dI = d(l[4], l[8]) / s; val dM = d(l[4], l[12]) / s
        val idxFar = d(l[8], l[0]) > 0.95f * d(l[5], l[0])
        val midFar = d(l[12], l[0]) > 0.95f * d(l[9], l[0])
        if (cur == Raw.PINCH_I && dI < cfg.pinchOff && idxFar) return Raw.PINCH_I
        if (cur == Raw.PINCH_M && dM < cfg.pinchOff && midFar) return Raw.PINCH_M
        if (dI < cfg.pinchOn && idxFar && dI <= dM) return Raw.PINCH_I
        if (dM < cfg.pinchOn && midFar && dM < dI) return Raw.PINCH_M
        fun ext(pip: Int, tip: Int) = d(l[tip], l[0]) > d(l[pip], l[0]) * 1.12f
        val i = ext(6, 8); val m = ext(10, 12); val r = ext(14, 16); val p = ext(18, 20)
        val outer = (if (r) 1 else 0) + (if (p) 1 else 0)
        return when {
            i && (if (m) 1 else 0) + outer >= 2 -> Raw.OPEN
            i && m && outer == 0 -> Raw.TWO
            i && !m -> Raw.POINT
            !i && !m && outer == 0 -> Raw.FIST
            else -> Raw.OTHER
        }
    }

    /** (x,y) 거울 보정 좌표 → 필터 → 떨림 무시. 이동량은 [mvx],[mvy] 에. 이전 값이 없으면 기준만 잡고 false. */
    private fun track(tMs: Long, x: Float, y: Float): Boolean {
        val ts = tMs / 1000f
        fxv = fx.filter(ts, x); fyv = fy.filter(ts, y)
        val dt = ((tMs - pt) / 1000f).coerceAtLeast(1e-3f)
        spd = if (havePrev) hypot(fxv - px, fyv - py) / dt else 0f
        px = fxv; py = fyv; pt = tMs
        mvx = 0f; mvy = 0f
        if (!havePrev) { havePrev = true; dzx = fxv; dzy = fyv; return false }
        val ox = fxv - dzx; val oy = fyv - dzy
        val m = hypot(ox, oy)
        if (m > DEAD) { val k = 1f - DEAD / m; mvx = ox * k; mvy = oy * k; dzx += mvx; dzy += mvy }
        return true
    }

    private fun accel() = 1f + 1.2f * ((spd - 0.12f) / 0.5f).coerceIn(0f, 1f)

    private fun moveOut(out: MutableList<AirOut>) {
        val a = accel()
        remX += mvx * cfg.gainPx * a; remY += mvy * cfg.gainPx * a
        val ix = remX.toInt(); val iy = remY.toInt()
        remX -= ix; remY -= iy
        if (ix != 0 || iy != 0) out += AirOut.Move(ix, iy)
    }

    /** 눌린 버튼을 떼고 진행 중인 상태를 모두 버린다. */
    fun release(): List<AirOut> {
        val o = ArrayList<AirOut>()
        if (down) { o += AirOut.Button('l', "up"); down = false }
        swallow = false; restSince = 0L; resting = false
        cur = Raw.NONE; candRaw = Raw.NONE; candN = 0; pinchFrames = 0
        seenFrames = 0; lastWrist = null; lostSince = -1L
        resetTrack(); mode = AirMode.NO_HAND; lastPinchRatio = -1f
        return o
    }

    /** 프레임이 오지 않아도 주기적으로(약 0.25초마다) 부른다: [WATCHDOG_MS] 동안 입력이 없으면 안전 해제. */
    fun tick(tMs: Long): List<AirOut> {
        if (lastFeedT != 0L && tMs - lastFeedT >= WATCHDOG_MS) { lastFeedT = 0L; return release() }
        return emptyList()
    }

    private fun leave(prev: Raw, tMs: Long, out: MutableList<AirOut>) {
        if (prev != Raw.PINCH_I) return
        when {
            latched -> {} // 끌기 고정: 버튼은 누른 채 두고 다음에 다시 집을 때 놓는다
            swallow -> swallow = false // 방금 '놓기'로 쓴 집게는 클릭으로 세지 않는다
            down -> { out += AirOut.Button('l', "up"); down = false }
            tMs - pinchSince < CLICK_MAX_MS -> out += AirOut.Button('l', "click")
        }
    }

    private fun enter(now: Raw, tMs: Long, out: MutableList<AirOut>) {
        resetTrack()
        when (now) {
            Raw.PINCH_I -> {
                pinchSince = tMs; pinchFrames = 0; resting = false; restSince = 0L
                if (latched) { out += AirOut.Button('l', "up"); down = false; swallow = true }
            }
            Raw.PINCH_M -> out += AirOut.Button('r', "click")
            else -> {}
        }
    }

    /** 손을 못 믿는 프레임: 아무것도 움직이지 않고, [LOST_MS] 넘게 이어지면 버튼을 뗀다. 그보다 짧은 끊김은 추적(필터·기준점)을 유지한다. */
    private fun lost(tMs: Long, why: AirMode): List<AirOut> {
        if (lostSince < 0) lostSince = tMs
        val out = if (tMs - lostSince >= LOST_MS) release() else emptyList()
        candN = 0; lastPinchRatio = -1f
        if (lostSince < 0) lostSince = tMs - LOST_MS
        mode = why
        return out
    }

    fun feed(tMs: Long, hand: HandFrame?): List<AirOut> {
        lastFeedT = tMs.coerceAtLeast(1L)
        if (hand == null || hand.image.size != HandGesture.N) return lost(tMs, AirMode.NO_HAND)
        if (hand.score < MIN_SCORE) return lost(tMs, AirMode.UNSURE)
        // 영상 좌표를 짧은 변 기준의 같은 눈금으로(가로·세로 같은 거리 = 같은 값).
        val ar = if (hand.aspect > 0f) hand.aspect else 1f
        val kx = if (ar > 1f) ar else 1f; val ky = if (ar > 1f) 1f else 1f / ar
        val img = hand.image.map { HandPt(it.x * kx, it.y * ky) }
        if (maxOf(d(img[0], img[9]), d(img[0], img[5]), d(img[5], img[17])) < MIN_SIZE) return lost(tMs, AirMode.TOO_FAR)
        val shape = hand.world?.takeIf { it.size == HandGesture.N } ?: img
        if (d(shape[0], shape[9]) <= 0f) return lost(tMs, AirMode.UNSURE)

        val out = ArrayList<AirOut>()
        // 잠깐 놓쳤다 다시 보임: 제자리 근처면 이어서 움직이고, 다른 자리면 새 기준을 잡는다(점프 방지).
        if (lostSince >= 0) lastWrist?.let { if (d(it, img[0]) > REGRAB) resetTrack() }
        lostSince = -1L
        // 손목이 한 프레임에 크게 튀면 다른 손·오인식: 처음부터 다시 확인한다.
        val prevWrist = lastWrist
        lastWrist = img[0]
        if (prevWrist != null && d(prevWrist, img[0]) > JUMP) { out += release(); lastWrist = img[0] }
        lastPinchRatio = d(shape[4], shape[8]) / d(shape[0], shape[9])
        if (++seenFrames < ARM_FRAMES) { mode = AirMode.CHECK; return out }

        val raw = rawShape(shape)
        if (raw == candRaw) candN++ else { candRaw = raw; candN = 1 }
        if (candN >= 2 && raw != cur) { leave(cur, tMs, out); cur = raw; enter(cur, tMs, out) }
        // 모양이 바뀌는 중인 프레임에서는 아무것도 움직이지 않는다.
        val steady = raw == cur

        val c = img[9]
        if (cfg.autoRest) {
            if (restSince == 0L || hypot(c.x - restAx, c.y - restAy) > (if (resting) REST_WAKE else REST_MOVE)) {
                if (resting) resetTrack()
                resting = false; restAx = c.x; restAy = c.y; restSince = tMs
            } else if (!down && cur == Raw.POINT && tMs - restSince >= REST_MS) resting = true
        } else resting = false

        // 거울: 영상의 왼쪽이 사용자의 오른쪽.
        fun mx(p: HandPt) = kx - p.x
        fun offFrame(i: Int): Boolean { val p = hand.image[i]; return p.x < cfg.edge || p.x > 1f - cfg.edge || p.y < cfg.edge || p.y > 1f - cfg.edge }
        val idle = if (latched) AirMode.LATCH else null
        when (cur) {
            Raw.POINT -> when {
                !steady -> { resetTrack(); mode = idle ?: AirMode.NEAR }
                // 엄지가 다가오는 중: 검지가 굽으며 커서가 끌려가지 않게 고정.
                lastPinchRatio < cfg.pinchOff -> { resetTrack(); mode = idle ?: AirMode.NEAR }
                offFrame(8) -> { resetTrack(); mode = AirMode.EDGE }
                resting -> { resetTrack(); mode = AirMode.REST }
                else -> { mode = idle ?: AirMode.POINT; if (track(tMs, mx(img[8]), img[8].y)) moveOut(out) }
            }
            Raw.PINCH_I -> {
                // 끌기는 손가락 끝이 아니라 검지 뿌리를 따라간다(집고 떼는 동작에 흔들리지 않게).
                if (!steady) resetTrack() // 놓는 중
                else if (offFrame(5)) resetTrack()
                else {
                    val had = track(tMs, mx(img[5]), img[5].y)
                    pinchFrames++
                    if (pinchFrames <= 2) { ax = fxv; ay = fyv }
                    else if (!down) {
                        val moved = hypot(fxv - ax, fyv - ay) > cfg.dragStart
                        val held = tMs - pinchSince >= (if (cfg.latch) LATCH_MS else HOLD_DOWN_MS)
                        if (!swallow && (moved || held)) {
                            down = true; out += AirOut.Button('l', "down"); remX = 0f; remY = 0f
                            if (held && !moved && cfg.latch) latched = true // 가만히 집고 있으면 고정: 놓아도 계속 눌림
                        }
                    } else if (had) moveOut(out)
                }
                mode = if (latched) AirMode.LATCH else if (down) AirMode.DRAG else AirMode.PINCH
            }
            Raw.PINCH_M -> mode = AirMode.RCLICK
            Raw.TWO -> {
                mode = AirMode.SCROLL
                if (!steady || offFrame(9)) resetTrack()
                else if (track(tMs, mx(img[9]), img[9].y)) {
                    remS += mvy * cfg.scrollGain * accel()
                    val n = remS.toInt(); remS -= n
                    if (n != 0) out += AirOut.Scroll(n)
                }
            }
            Raw.FIST, Raw.OPEN -> { resetTrack(); mode = idle ?: AirMode.CLUTCH }
            Raw.OTHER -> { resetTrack(); mode = idle ?: AirMode.OTHER }
            Raw.NONE -> mode = AirMode.CHECK
        }
        return out
    }

    companion object {
        /** 모델 신뢰도가 이보다 낮으면 손이 없는 것으로 본다. */
        const val MIN_SCORE = 0.6f
        /** 손바닥 길이·너비 중 큰 값이 영상 짧은 변의 이 비율보다 작으면 너무 멀다. */
        const val MIN_SIZE = 0.07f
        const val JUMP = 0.25f
        const val DEAD = 0.0035f
        const val ARM_FRAMES = 3
        /** 이보다 짧게 놓친 것은 끊김으로 보고 이어 간다(30fps 에서 약 7프레임). */
        const val LOST_MS = 250L
        /** 다시 보인 손목이 놓치기 전에서 이 거리 안이면 같은 손의 같은 자리로 본다. */
        const val REGRAB = 0.08f
        const val WATCHDOG_MS = 1000L
        const val CLICK_MAX_MS = 1200L
        const val HOLD_DOWN_MS = 700L
        const val LATCH_MS = 450L
        const val REST_MS = 2000L
        const val REST_MOVE = 0.012f
        const val REST_WAKE = 0.06f
    }
}

/** 첫 사용 보정(2단계: 집게 세기): 사용자가 '편하게 집는' 동안 모은 엄지-검지 거리 비율 표본 → 집게 넉넉함 1~5. */
object AirCalib {
    /** 가장 가까웠던 하위 40% 표본의 중앙값의 1.3배를 덮는 가장 작은 단계. 표본이 부족(<8)하면 기본 3. */
    fun pinchLevelFor(samples: List<Float>): Int {
        val v = samples.filter { it in 0f..1.5f }.sorted()
        if (v.size < 8) return 3
        val low = v.take((v.size * 0.4f).toInt().coerceAtLeast(3))
        val target = low[low.size / 2] * 1.3f
        for (lv in 1..5) if (AirConfig(3, lv).pinchOn >= target) return lv
        return 5
    }
}
