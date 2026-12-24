package app.linkbridge.core

import kotlin.math.ln
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 허공 포인터(미래 터치 · 카메라 손 추적)의 순수 로직. 입력은 MediaPipe 손 랜드마크 21개(정규화 0..1, y 는 아래로 커짐)를 손마다 한 줄,
 * 출력은 [AirOut] 이다. 카메라·모델·화면은 app 모듈이 맡고, 여기서는 JVM 시험으로 판정·떨림 제거·안전 해제를 확인한다.
 * 기존 [HandRemote](도구 탭의 '손 인식 시험'이 쓰는 1초 유지식 리모컨)와는 별개이고 [HandGesture]·[HandHold]·[HandSwipe] 만 재사용한다.
 *
 * 문턱 값(집게 0.22/0.36, 끌기 시작 4% 등)은 합성 손으로만 시험했고 실기기에서는 확인하지 못했다 → [AirConfig] 로 모았고 감도 1~5 로 조정한다.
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

enum class AirMode(val label: String) {
    IDLE("손을 보여 주세요"), LATCH("끌기 고정 · 다시 집으면 놓기"), REST("쉬는 중 · 손을 움직이면 다시 시작"), POINT("검지 · 커서"), PINCH("집기 · 클릭"), DRAG("끌기"), RCLICK("오른쪽 클릭"),
    SCROLL("주먹 · 스크롤"), PALM("손바닥 · 1초 유지 = 일시정지"), ZOOM("두 손 · 확대/축소"), PAUSED("일시정지(손바닥 1초로 재개)"), OTHER("인식 대기")
}

sealed class AirOut {
    data class Move(val dx: Int, val dy: Int) : AirOut()
    data class Scroll(val dy: Int) : AirOut()
    /** [action] 은 "click"/"down"/"up". */
    data class Button(val b: Char, val action: String) : AirOut()
    data class Key(val key: FtKey, val label: String) : AirOut()
    /** 확대(+)·축소(-) 칸 수. */
    data class Zoom(val steps: Int) : AirOut()
    data class Swipe(val dir: FtDir) : AirOut()
    data class Paused(val paused: Boolean) : AirOut()
}

object AirMap {
    /** 노트북으로 보낼 INPUT_EVENT. 막힌 키·휘두르기·일시정지 표시는 빈 목록(휘두르기는 FtEngine.onHandSwipe 가 맡는다). */
    fun events(o: AirOut): List<Json.Obj> = when (o) {
        is AirOut.Move -> listOf(ScreenMessages.rel(o.dx, o.dy))
        is AirOut.Scroll -> listOf(ScreenMessages.wheel(o.dy.coerceIn(-40, 40)))
        is AirOut.Button -> listOf(ScreenMessages.btn(o.b, o.action))
        is AirOut.Key -> if (FtKeyRule.blocked(o.key)) emptyList() else listOf(o.key.event())
        is AirOut.Zoom -> FtZoom.events(o.steps)
        is AirOut.Swipe, is AirOut.Paused -> emptyList()
    }
}

/**
 * 허공 포인터 상태기계. 프레임마다 [feed] (손이 없으면 빈 목록), 그리고 따로 주기적으로 [tick] 을 부른다.
 * - 한 손 검지만 폄: 커서 이동(상대 이동·One-Euro·가속). 프레임 가장자리 밖이면 정지하고 기준을 다시 잡는다.
 * - 엄지-검지 집게: 가만히 떼면 왼쪽 클릭, 집은 채 움직이면 끌기(Down→Move→Up), 움직임 없이 0.7초 이상 집으면 누른 채 유지.
 * - 엄지-중지 맞닿음: 오른쪽 클릭 한 번. 주먹 + 위아래 이동: 스크롤. 손바닥 0.8초 유지: 일시정지/재개. 손바닥 빠른 좌우: 뒤로/앞으로.
 * - 두 손: 두 손바닥 사이 거리가 12~18% 변할 때마다 Ctrl+휠(변한 만큼 여러 칸, 기준 다시 잡음).
 * 안전: 손이 [LOST_MS] 사라지면, 화면 밖 정지·일시정지·[release]·[tick] 의 [WATCHDOG_MS] 무입력이면 눌린 버튼을 반드시 뗀다.
 */
class AirEngine(sens: Int = 3, palmHoldMs: Long = 800L) {
    private var lvSens = sens; private var lvPinch = 3; private var lvArea = 3; private var optLatch = true; private var optRest = true
    var cfg = AirConfig(sens); private set
    fun setSensitivity(level: Int) { lvSens = level; rebuild() }
    /** 설정 한 번에: 감도 1~5, 집게 넉넉함 1~5, 인식 영역 1~3(3 = 가장자리까지), 끌기 고정, 2초 정지 자동 일시정지. */
    fun configure(sens: Int, pinch: Int, area: Int, latch: Boolean, autoRest: Boolean) { lvSens = sens; lvPinch = pinch; lvArea = area; optLatch = latch; optRest = autoRest; rebuild() }
    private fun rebuild() { cfg = AirConfig(lvSens, lvPinch, lvArea, optLatch, optRest) }
    /** 보정 화면용: 최근 프레임의 엄지-검지 끝 거리(손 크기 비율, 손이 없으면 -1)와 손 보임 여부. */
    var lastPinchRatio = -1f; private set
    var mode = AirMode.IDLE; private set
    var paused = false; private set
    val progress: Float get() = if (cur == Raw.OPEN) palm.progress else 0f
    val buttonDown: Boolean get() = down

    private enum class Raw { NONE, POINT, FIST, OPEN, OTHER, PINCH_I, PINCH_M }
    private val palm = HandHold(palmHoldMs)
    private val swipe = HandSwipe()
    private val fx = OneEuro(); private val fy = OneEuro()
    private var havePrev = false
    private var px = 0f; private var py = 0f; private var pt = 0L
    private var fxv = 0f; private var fyv = 0f
    private var remX = 0f; private var remY = 0f; private var remS = 0f
    private var cur = Raw.NONE; private var candRaw = Raw.NONE; private var candN = 0
    private var down = false
        set(v) { field = v; if (!v) latched = false }
    private var latched = false; private var swallow = false
    private var restAx = 0f; private var restAy = 0f; private var restSince = 0L; private var autoPaused = false
    private var pinchSince = 0L; private var pinchFrames = 0; private var ax = 0f; private var ay = 0f
    private var lostSince = -1L
    private var lastFeedT = 0L
    private var twoSince = -1L; private var zoomAnchor = -1f; private var lastZoomT = 0L

    private fun d(a: HandPt, b: HandPt) = hypot(a.x - b.x, a.y - b.y)
    private fun ext(l: List<HandPt>, pip: Int, tip: Int) = d(l[tip], l[0]) > d(l[pip], l[0]) * 1.08f
    private fun valid(l: List<HandPt>) = l.size == HandGesture.N && HandGesture.size(l) >= 0.03f

    private fun resetTrack() { fx.reset(); fy.reset(); havePrev = false; remX = 0f; remY = 0f; remS = 0f }

    private fun rawShape(l: List<HandPt>): Raw {
        val s = HandGesture.size(l)
        val dI = d(l[4], l[8]) / s; val dM = d(l[4], l[12]) / s
        val idxFar = d(l[8], l[0]) > 0.95f * d(l[5], l[0])
        val midFar = d(l[12], l[0]) > 0.95f * d(l[9], l[0])
        if (cur == Raw.PINCH_I && dI < cfg.pinchOff && idxFar) return Raw.PINCH_I
        if (cur == Raw.PINCH_M && dM < cfg.pinchOff && midFar) return Raw.PINCH_M
        if (dI < cfg.pinchOn && idxFar && dI <= dM) return Raw.PINCH_I
        if (dM < cfg.pinchOn && midFar && dM < dI) return Raw.PINCH_M
        val i = ext(l, 6, 8); val m = ext(l, 10, 12); val r = ext(l, 14, 16); val p = ext(l, 18, 20)
        return when {
            i && m && r && p -> Raw.OPEN
            !i && !m && !r && !p -> Raw.FIST
            i && !m && !r && !p -> Raw.POINT
            else -> Raw.OTHER
        }
    }

    /** (x,y) 거울 보정 좌표 → 필터. 이동량(정규화)은 [mvx],[mvy] 에, 속도(1/초)는 [spd] 에. 이전 값이 없으면 false. */
    private var mvx = 0f; private var mvy = 0f; private var spd = 0f
    private fun track(tMs: Long, x: Float, y: Float): Boolean {
        val ts = tMs / 1000f
        fxv = fx.filter(ts, x); fyv = fy.filter(ts, y)
        val had = havePrev
        mvx = fxv - px; mvy = fyv - py
        val dt = ((tMs - pt) / 1000f).coerceAtLeast(1e-3f)
        spd = hypot(mvx, mvy) / dt
        px = fxv; py = fyv; pt = tMs; havePrev = true
        return had
    }

    private fun accel() = 1f + 1.2f * ((spd - 0.12f) / 0.5f).coerceIn(0f, 1f)

    private fun moveOut(out: MutableList<AirOut>) {
        val a = accel()
        remX += mvx * cfg.gainPx * a; remY += mvy * cfg.gainPx * a
        val ix = remX.toInt(); val iy = remY.toInt()
        remX -= ix; remY -= iy
        if (ix != 0 || iy != 0) out += AirOut.Move(ix, iy)
    }

    private fun offFrame(p: HandPt) = p.x < cfg.edge || p.x > 1f - cfg.edge || p.y < cfg.edge || p.y > 1f - cfg.edge

    /** 눌린 버튼을 떼고 진행 중인 상태를 모두 버린다(일시정지 상태는 유지). */
    fun release(): List<AirOut> {
        val o = ArrayList<AirOut>()
        if (down) { o += AirOut.Button('l', "up"); down = false }
        latched = false; swallow = false; restSince = 0L
        if (autoPaused) { paused = false; autoPaused = false }
        cur = Raw.NONE; candRaw = Raw.NONE; candN = 0; pinchFrames = 0
        twoSince = -1L; zoomAnchor = -1f; lostSince = -1L
        resetTrack(); palm.reset(); swipe.reset(); mode = if (paused) AirMode.PAUSED else AirMode.IDLE
        return o
    }

    /** 프레임이 오지 않아도 주기적으로(약 0.25초마다) 부른다: [WATCHDOG_MS] 동안 입력이 없으면 안전 해제. */
    fun tick(tMs: Long): List<AirOut> {
        if (lastFeedT != 0L && tMs - lastFeedT >= WATCHDOG_MS) { lastFeedT = 0L; return release() }
        return emptyList()
    }

    private fun leave(prev: Raw, tMs: Long, out: MutableList<AirOut>) {
        when (prev) {
            Raw.PINCH_I -> when {
                latched -> {} // 끌기 고정: 버튼은 누른 채 두고 다음에 다시 집을 때 놓는다
                swallow -> swallow = false // 방금 '놓기'로 쓴 집게는 클릭으로 세지 않는다
                down -> { out += AirOut.Button('l', "up"); down = false }
                tMs - pinchSince < CLICK_MAX_MS -> out += AirOut.Button('l', "click")
            }
            else -> {}
        }
    }

    private fun enter(now: Raw, tMs: Long, out: MutableList<AirOut>) {
        resetTrack()
        when (now) {
            Raw.PINCH_I -> {
                pinchSince = tMs; pinchFrames = 0
                if (latched) { out += AirOut.Button('l', "up"); down = false; swallow = true }
            }
            Raw.PINCH_M -> out += AirOut.Button('r', "click")
            else -> {}
        }
    }

    fun feed(tMs: Long, hands: List<List<HandPt>>): List<AirOut> {
        val out = ArrayList<AirOut>()
        lastFeedT = tMs.coerceAtLeast(1L)
        val hs = hands.filter { valid(it) }
        lastPinchRatio = if (hs.size == 1) d(hs[0][4], hs[0][8]) / HandGesture.size(hs[0]) else -1f
        if (hs.isEmpty()) {
            if (lostSince < 0) lostSince = tMs
            if (tMs - lostSince >= LOST_MS) out += release()
            palm.feed(tMs, HandShape.NONE)
            if (!paused && cur == Raw.NONE) mode = AirMode.IDLE
            return out
        }
        lostSince = -1L

        // ── 두 손: 확대/축소 ──
        if (hs.size >= 2) {
            if (down) { out += AirOut.Button('l', "up"); down = false }
            if (cur != Raw.NONE) { cur = Raw.NONE; candRaw = Raw.NONE; candN = 0; resetTrack(); swipe.reset() }
            if (paused) { mode = AirMode.PAUSED; return out }
            if (twoSince < 0) { twoSince = tMs; zoomAnchor = -1f }
            mode = AirMode.ZOOM
            if (tMs - twoSince < 300) return out
            val a = hs[0]; val b = hs[1]
            val dist = d(a[9], b[9]) / ((HandGesture.size(a) + HandGesture.size(b)) / 2f)
            if (zoomAnchor < 0) { zoomAnchor = dist; return out }
            val ratio = dist / zoomAnchor
            if (tMs - lastZoomT >= 250) {
                val k = (abs(ln(ratio)) / ln(1.15f)).toInt().coerceIn(1, FtZoom.MAX_STEPS) // 많이 벌릴수록 여러 칸
                if (ratio > 1.18f) { out += AirOut.Zoom(k); zoomAnchor = dist; lastZoomT = tMs }
                else if (ratio < 0.85f) { out += AirOut.Zoom(-k); zoomAnchor = dist; lastZoomT = tMs }
            }
            return out
        }
        twoSince = -1L; zoomAnchor = -1f

        // ── 한 손 ──
        val l = hs[0]
        val raw = rawShape(l)
        if (raw == candRaw) candN++ else { candRaw = raw; candN = 1 }
        if (candN >= 2 && raw != cur) {
            val t = ArrayList<AirOut>()
            leave(cur, tMs, t); cur = raw; enter(cur, tMs, t)
            if (!paused) out += t else down = false
        }
        // 손바닥 1초(0.8초) 유지: 일시정지/재개
        val fired = palm.feed(tMs, if (cur == Raw.OPEN) HandShape.OPEN_PALM else HandShape.NONE)
        if (fired == HandShape.OPEN_PALM) {
            paused = !paused; autoPaused = false; out += AirOut.Paused(paused)
            if (paused) { if (down) { out += AirOut.Button('l', "up"); down = false }; resetTrack() }
        }
        // 자동 일시정지: 손이 2초 가만히 있으면 쉬는 중으로(버튼 누른 중엔 안 함). 쉬는 중에는 검지로 가리키며 크게 움직이면 다시 시작.
        val c = l[9]
        if (paused && autoPaused) {
            if (cur == Raw.POINT && hypot(c.x - restAx, c.y - restAy) > REST_WAKE) { paused = false; autoPaused = false; out += AirOut.Paused(false); restSince = tMs; restAx = c.x; restAy = c.y; resetTrack() }
        } else if (!paused) {
            if (restSince == 0L || hypot(c.x - restAx, c.y - restAy) > REST_MOVE) { restAx = c.x; restAy = c.y; restSince = tMs }
            else if (cfg.autoRest && !down && (cur == Raw.POINT || cur == Raw.OTHER) && tMs - restSince >= REST_MS) { paused = true; autoPaused = true; out += AirOut.Paused(true); resetTrack() }
        }
        if (paused) { mode = if (autoPaused) AirMode.REST else AirMode.PAUSED; return out }

        fun mx(p: HandPt) = 1f - p.x
        when (cur) {
            Raw.POINT -> {
                mode = if (latched) AirMode.LATCH else AirMode.POINT
                if (offFrame(l[8])) resetTrack()
                else if (track(tMs, mx(l[8]), l[8].y)) moveOut(out)
            }
            Raw.PINCH_I -> {
                val mid = HandPt((l[4].x + l[8].x) / 2f, (l[4].y + l[8].y) / 2f)
                if (offFrame(mid)) { resetTrack(); mode = if (latched) AirMode.LATCH else if (down) AirMode.DRAG else AirMode.PINCH }
                else {
                    val had = track(tMs, mx(mid), mid.y)
                    pinchFrames++
                    if (pinchFrames == 3) { ax = fxv; ay = fyv }
                    // 놓는 순간 엄지가 떨어지며 중간점이 튀므로, 이 프레임에서도 집은 상태일 때만 끌기를 시작·진행한다.
                    if (raw != Raw.PINCH_I) { /* 놓는 중 */ }
                    else if (!down && pinchFrames > 3) {
                        val moved = hypot(fxv - ax, fyv - ay) > cfg.dragStart
                        val held = tMs - pinchSince >= (if (cfg.latch) LATCH_MS else HOLD_DOWN_MS)
                        if (moved || held) {
                            down = true; out += AirOut.Button('l', "down"); remX = 0f; remY = 0f
                            if (held && !moved && cfg.latch) latched = true // 가만히 집고 있으면 고정: 놓아도 계속 눌림(움직이며 집으면 보통 끌기)
                        }
                    } else if (down && had) moveOut(out)
                    mode = if (latched) AirMode.LATCH else if (down) AirMode.DRAG else AirMode.PINCH
                }
            }
            Raw.PINCH_M -> mode = AirMode.RCLICK
            Raw.FIST -> {
                mode = AirMode.SCROLL
                if (offFrame(l[9])) resetTrack()
                else if (track(tMs, mx(l[9]), l[9].y)) {
                    remS += mvy * cfg.scrollGain * accel()
                    val n = remS.toInt(); remS -= n
                    if (n != 0) out += AirOut.Scroll(n)
                }
            }
            Raw.OPEN -> {
                mode = AirMode.PALM
                swipe.feed(tMs, mx(l[9]), l[9].y, true)?.let { out += AirOut.Swipe(it); palm.reset() }
            }
            Raw.OTHER -> mode = AirMode.OTHER
            Raw.NONE -> mode = AirMode.IDLE
        }
        if (cur != Raw.OPEN) swipe.feed(tMs, 0f, 0f, false)
        return out
    }

    companion object {
        const val LOST_MS = 150L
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
