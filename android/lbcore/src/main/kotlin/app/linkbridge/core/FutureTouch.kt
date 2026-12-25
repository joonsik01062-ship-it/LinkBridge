package app.linkbridge.core

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * "미래 터치 모드" 순수 로직(화면·센서·카메라 없이 시험한다). 입력: 터치 점, 가속도, 근접, 카메라 밝기 프레임.
 * 출력: 노트북으로 보낼 입력 이벤트(기존 INPUT_EVENT)와 화면 효과·진동 같은 [FtOut]. 새 MsgType 없음.
 * 키 내용은 로그에 남기지 않는다.
 */

/** 키 한 번(규격 2.7 이름). */
data class FtKey(val key: String, val mods: List<String> = emptyList()) {
    fun event(): Json.Obj = ScreenMessages.key(key, mods)
}

/** 노트북 쪽 키 차단 규칙(desktop screen.rs `key_blocked`)과 같은 판정: Win/Meta, Ctrl+Alt, Ctrl+Esc, Alt+F4, Alt+Tab. */
object FtKeyRule {
    fun blocked(k: FtKey): Boolean {
        val ctrl = "ctrl" in k.mods; val alt = "alt" in k.mods
        if ("meta" in k.mods || k.key == "Meta") return true
        if (ctrl && alt) return true
        if (ctrl && k.key == "Escape") return true
        return alt && (k.key == "F4" || k.key == "Tab")
    }
}

/** 제스처가 부르는 동작. 모두 [FtKeyRule] 을 통과하는 키 조합이다(시험 있음). */
enum class FtAction(val label: String, val key: FtKey) {
    ZOOM_RESET("원래 크기", FtKey("0", listOf("ctrl"))),
    BACK("뒤로", FtKey("ArrowLeft", listOf("alt"))),
    FORWARD("앞으로", FtKey("ArrowRight", listOf("alt"))),
    TAB_PREV("이전 탭", FtKey("Tab", listOf("ctrl", "shift"))),
    TAB_NEXT("다음 탭", FtKey("Tab", listOf("ctrl"))),
    FULLSCREEN("전체 화면", FtKey("F11")),
    UNDO("실행 취소", FtKey("z", listOf("ctrl"))),
}

/** 확대·축소: 단축키(Ctrl+=)보다 널리 먹는 Ctrl+휠. 벌린 정도만큼 여러 칸을 잇달아 보낸다. */
object FtZoom {
    const val MAX_STEPS = 4
    fun events(steps: Int): List<Json.Obj> = List(abs(steps).coerceAtMost(MAX_STEPS)) { ScreenMessages.zoomWheel(steps) }
    fun label(steps: Int): String = (if (steps > 0) "확대" else "축소") + " · 커서 아래 창"
}

enum class FtTiltMode(val label: String) { OFF("끔"), SCROLL("스크롤"), CURSOR("커서");
    fun next() = values()[(ordinal + 1) % values().size] }
enum class FtSwipe3Map(val label: String) { HISTORY("뒤로/앞으로"), TABS("탭 전환");
    fun next() = values()[(ordinal + 1) % values().size] }
enum class FtShakeMap(val label: String) { UNDO("실행 취소"), LOCK("잠그기");
    fun next() = values()[(ordinal + 1) % values().size] }

enum class FtDir { LEFT, RIGHT, UP, DOWN }
enum class FtFx { RIPPLE, PINCH_IN, PINCH_OUT, SWIPE_LEFT, SWIPE_RIGHT, GATHER, SPREAD, SHAKE, TILT, CAMERA }
enum class FtRadialItem(val label: String) {
    UNLOCK("잠금 해제"), LOCK("잠그기"), CALIBRATE("기울기 맞추기"), TILT_CYCLE("기울기 모드"), LEGEND("도움말"), OFF("끄기")
}

sealed class FtOut {
    /** 노트북으로 보낼 입력(잠금이 풀린 때만 나온다). */
    data class Send(val events: List<Json.Obj>, val label: String) : FtOut()
    data class Fx(val kind: FtFx, val x: Float, val y: Float, val label: String) : FtOut()
    data class Haptic(val strong: Boolean) : FtOut()
    data class LockChanged(val locked: Boolean, val reason: String) : FtOut()
    data class RadialOpen(val cx: Float, val cy: Float, val items: List<FtRadialItem>) : FtOut()
    data class RadialHover(val index: Int) : FtOut()
    object RadialClose : FtOut()
    object ShowLegend : FtOut()
    object RequestOff : FtOut()
    data class ConfigChanged(val what: String) : FtOut()
}

data class FtPoint(val id: Int, val x: Float, val y: Float)

/** 민감도 1~5 → 문턱 배율(높을수록 작은 움직임에 반응). */
object FtSens {
    private val f = floatArrayOf(1.6f, 1.25f, 1.0f, 0.8f, 0.6f)
    fun factor(level: Int): Float = f[level.coerceIn(1, 5) - 1]
}

/** 방사형 메뉴 칸 계산(위쪽이 0번, 시계 방향). 가운데 [deadPx] 안이면 -1. */
object FtRadial {
    fun sector(dx: Float, dy: Float, n: Int, deadPx: Float): Int {
        if (n <= 0 || hypot(dx, dy) < deadPx) return -1
        var deg = Math.toDegrees(atan2(dx.toDouble(), -dy.toDouble())) // 위 = 0, 오른쪽 = 90
        if (deg < 0) deg += 360.0
        val step = 360.0 / n
        return (((deg + step / 2) % 360.0) / step).toInt().coerceIn(0, n - 1)
    }
}

/** 기울기: 중력(가속도계) → 보정 기준에서 벗어난 각도로 스크롤/커서 속도를 만든다. */
class FtTilt {
    var mode = FtTiltMode.OFF
    var gain = 1f
    var tf = 1f // 민감도 문턱 배율
    private var fx = 0f; private var fy = 0f; private var fz = 9.81f
    private var haveFilter = false
    private var baseX = 0f; private var baseY = 0f; private var needBase = true
    private var lastT = 0L
    private var sampleT = 0L
    private var remX = 0f; private var remY = 0f; private var remW = 0f
    data class Out(val dx: Int, val dy: Int, val wheel: Int)

    fun calibrate() { needBase = true }
    fun reset() { haveFilter = false; lastT = 0L; remX = 0f; remY = 0f; remW = 0f; needBase = true }

    /** 화면 기준 기울기(도): x = 오른쪽이 내려가면 +, y = 윗변이 올라가면 +. */
    fun angles(ax: Float, ay: Float, az: Float, rotation: Int): Pair<Float, Float> {
        val (sx, sy) = when (rotation) { 1 -> ay to -ax; 2 -> -ax to -ay; 3 -> -ay to ax; else -> ax to ay }
        val g = max(1f, sqrt(sx * sx + sy * sy + az * az))
        val x = Math.toDegrees(asin((sx / g).coerceIn(-1f, 1f).toDouble())).toFloat()
        val y = Math.toDegrees(asin((sy / g).coerceIn(-1f, 1f).toDouble())).toFloat()
        return x to y
    }

    /** 가속도 한 번 → 이번 프레임에 보낼 이동량(없으면 null). 모드가 꺼져 있으면 항상 null. */
    fun feed(tMs: Long, ax: Float, ay: Float, az: Float, rotation: Int): Out? {
        if (mode == FtTiltMode.OFF) return null
        if (!haveFilter) { fx = ax; fy = ay; fz = az; haveFilter = true } else {
            // 20ms 표본에서 0.2 이던 세기를 표본 간격에 맞춘다(센서가 빨라도 같은 부드러움).
            val k = 1f - 0.8f.pow((tMs - sampleT).coerceIn(1L, 100L) / 20f)
            fx += k * (ax - fx); fy += k * (ay - fy); fz += k * (az - fz)
        }
        sampleT = tMs
        val (tx, ty) = angles(fx, fy, fz, rotation)
        if (needBase) { baseX = tx; baseY = ty; needBase = false; lastT = tMs; return null }
        val dt = (tMs - lastT) / 1000f
        lastT = tMs
        if (dt <= 0f || dt > 0.3f) return null
        val dz = 6f * tf
        fun live(d: Float) = if (abs(d) < dz) 0f else d - Math.copySign(dz, d)
        val ex = live(tx - baseX).coerceIn(-40f, 40f); val ey = live(ty - baseY).coerceIn(-40f, 40f)
        if (ex == 0f && ey == 0f) return null
        return if (mode == FtTiltMode.CURSOR) {
            remX += ex * 22f * gain * dt; remY += ey * 22f * gain * dt // 윗변이 올라가면 커서가 내려간다(비행기처럼)
            val ix = remX.toInt(); val iy = remY.toInt(); remX -= ix; remY -= iy
            if (ix == 0 && iy == 0) null else Out(ix, iy, 0)
        } else {
            remW += ey * 0.18f * gain * dt // 윗변을 앞(아래)으로 숙이면 아래로 스크롤
            val w = remW.toInt(); remW -= w
            if (w == 0) null else Out(0, 0, w.coerceIn(-5, 5))
        }
    }
}

/** 흔들기: 가속 크기가 문턱을 넘는 꼭짓점이 0.9초 안에 3번이면 한 번 알린다(알린 뒤 2초 쉼). */
class FtShake {
    var tf = 1f
    private val peaks = ArrayDeque<Long>()
    private var lastPeak = -10_000L
    private var cooldownUntil = 0L
    fun reset() { peaks.clear(); cooldownUntil = 0L; lastPeak = -10_000L }
    fun feed(tMs: Long, ax: Float, ay: Float, az: Float): Boolean {
        if (tMs < cooldownUntil) return false
        val lin = abs(sqrt(ax * ax + ay * ay + az * az) - 9.81f)
        if (lin < 9f * tf) return false
        if (tMs - lastPeak < 90) return false
        lastPeak = tMs
        peaks.addLast(tMs)
        while (peaks.isNotEmpty() && tMs - peaks.first() > 900) peaks.removeFirst()
        if (peaks.size >= 3) { peaks.clear(); cooldownUntil = tMs + 2000; return true }
        return false
    }
}

/** 근접 센서: 거리(cm)·최대 범위로 "가려짐" 판정. */
object FtProximity {
    fun near(distanceCm: Float, maxRangeCm: Float): Boolean = distanceCm < min(3f, maxRangeCm)
}

/**
 * 터치 해석: 두 손가락 = 모으기/벌리기(확대·축소) 또는 길게 누르면 방사형 메뉴, 세 손가락 = 좌우 밀기, 네 손가락 = 모으기/펼치기.
 * 한 손가락은 건드리지 않는다(기존 터치패드 동작).
 */
class FtTouch(private val slopPx: Float) {
    var tf = 1f
    var holdMs = 650L
    /** 확대·축소로 확정된 동안 true: 터치패드가 두 손가락 스크롤·우클릭을 하지 않게 한다. */
    var pinchLocked = false; private set
    var radialOpen = false; private set
    private var radialN = 0
    private var radialHover = -1
    private var radialCx = 0f; private var radialCy = 0f

    private var active = false
    private var curN = 0
    private var baseT = 0L
    private var baseCx = 0f; private var baseCy = 0f; private var baseSpread = 1f
    private var swipeFired = false; private var fourFired = false
    private var lastStepT = 0L
    private var moved = false

    sealed class Ev {
        /** [steps] 확대 칸 수(+ 확대, - 축소). */
        data class Pinch(val steps: Int, val cx: Float, val cy: Float) : Ev()
        data class Swipe3(val dir: FtDir, val cx: Float, val cy: Float) : Ev()
        data class Four(val gather: Boolean, val cx: Float, val cy: Float) : Ev()
        data class RadialOpen(val cx: Float, val cy: Float) : Ev()
        data class RadialHover(val index: Int) : Ev()
        /** 손을 뗐을 때 칸 번호(-1 = 취소). */
        data class RadialEnd(val index: Int) : Ev()
    }

    fun reset(): List<Ev> {
        val out = if (radialOpen) listOf(Ev.RadialEnd(-1)) else emptyList()
        active = false; curN = 0; pinchLocked = false; radialOpen = false; radialHover = -1
        return out
    }

    /** 반지름 칸 수를 알려 준 뒤(방사형이 열릴 때) 호버 계산에 쓴다. */
    fun setRadialItems(n: Int) { radialN = n }

    private fun centroid(p: List<FtPoint>) = p.sumOf { it.x.toDouble() }.toFloat() / p.size to p.sumOf { it.y.toDouble() }.toFloat() / p.size
    private fun spread(p: List<FtPoint>, c: Pair<Float, Float>) = max(1f, (p.sumOf { hypot((it.x - c.first).toDouble(), (it.y - c.second).toDouble()) } / p.size).toFloat())

    fun feed(tMs: Long, pts: List<FtPoint>): List<Ev> {
        val n = pts.size
        val out = ArrayList<Ev>()
        if (n < 2) {
            if (radialOpen) out += Ev.RadialEnd(if (radialN > 0) radialHover else -1)
            active = false; curN = 0; pinchLocked = false; radialOpen = false; radialHover = -1; swipeFired = false; fourFired = false; moved = false
            return out
        }
        val c = centroid(pts); val sp = spread(pts, c)
        if (!active) { active = true; swipeFired = false; fourFired = false; moved = false; pinchLocked = false; curN = 0 }
        if (n != curN) { curN = n; baseT = tMs; baseCx = c.first; baseCy = c.second; baseSpread = sp; lastStepT = tMs; moved = false; return out }
        if (radialOpen) {
            val idx = FtRadial.sector(c.first - radialCx, c.second - radialCy, radialN, slopPx * 1.5f)
            if (idx != radialHover) { radialHover = idx; out += Ev.RadialHover(idx) }
            return out
        }
        when (n) {
            2 -> {
                val travel = hypot(c.first - baseCx, c.second - baseCy)
                val dSpread = sp - baseSpread
                if (travel > slopPx || abs(dSpread) > slopPx) moved = true
                if (!moved && !pinchLocked && tMs - baseT >= (holdMs * tf.coerceIn(0.8f, 1.3f)).toLong()) {
                    radialOpen = true; radialHover = -1; radialCx = c.first; radialCy = c.second
                    out += Ev.RadialOpen(c.first, c.second); return out
                }
                val logR = ln((sp / baseSpread).toDouble())
                val th = ln(1.0 + 0.15 * tf) // 확대 한 칸
                // 두 손가락이 같은 방향으로 움직이는 스크롤과 구분: 간격 변화가 중심 이동보다 클 때만 확대·축소로 본다.
                if (!pinchLocked && abs(dSpread) > slopPx * 1.5f && abs(dSpread) > travel * 1.2f) pinchLocked = true
                if (pinchLocked && abs(logR) >= th && tMs - lastStepT >= 60) {
                    val k = (abs(logR) / th).toInt().coerceAtMost(FtZoom.MAX_STEPS)
                    val dir = if (logR > 0) 1 else -1
                    out += Ev.Pinch(dir * k, c.first, c.second)
                    baseSpread = sp; lastStepT = tMs
                }
            }
            3 -> {
                val dx = c.first - baseCx; val dy = c.second - baseCy
                val need = slopPx * 7f * tf
                if (!swipeFired && abs(dx) >= need && abs(dx) > abs(dy) * 1.5f) {
                    swipeFired = true
                    out += Ev.Swipe3(if (dx < 0) FtDir.LEFT else FtDir.RIGHT, c.first, c.second)
                }
            }
            else -> {
                if (!fourFired) {
                    val r = sp / baseSpread
                    if (r <= 1f - 0.3f * tf) { fourFired = true; out += Ev.Four(true, c.first, c.second) }
                    else if (r >= 1f + 0.4f * tf) { fourFired = true; out += Ev.Four(false, c.first, c.second) }
                }
            }
        }
        return out
    }
}

/**
 * 합친 엔진. 기본은 **잠금**: 잠겨 있으면 입력을 하나도 보내지 않는다(방사형 메뉴로 해제·끄기·도움말만 가능).
 * 잠그는 경우: 켤 때, 근접 센서 가려짐, 흔들기(설정 시), 잠시 안 만짐([IDLE_LOCK_MS]), 화면을 떠남.
 */
class FtEngine(slopPx: Float = 16f) {
    val touch = FtTouch(slopPx)
    val tilt = FtTilt()
    val shake = FtShake()
    var enabled = false; private set
    var locked = true; private set
    var sensitivity = 3; set(v) { field = v.coerceIn(1, 5); val f = FtSens.factor(field); touch.tf = f; tilt.tf = f; shake.tf = f }
    var swipe3 = FtSwipe3Map.HISTORY
    var shakeMap = FtShakeMap.UNDO
    var proximityLock = true
    private var lastTouchT = 0L
    private var radialItems: List<FtRadialItem> = emptyList()

    init { sensitivity = 3 }

    fun radialItemsFor(locked: Boolean): List<FtRadialItem> =
        if (locked) listOf(FtRadialItem.UNLOCK, FtRadialItem.LEGEND, FtRadialItem.OFF)
        else listOf(FtRadialItem.LOCK, FtRadialItem.CALIBRATE, FtRadialItem.TILT_CYCLE, FtRadialItem.LEGEND, FtRadialItem.OFF)

    /** 켜면 항상 잠긴 채 시작한다. */
    fun setEnabled(on: Boolean, tMs: Long = 0L): List<FtOut> {
        if (on == enabled) return emptyList()
        enabled = on; locked = true
        touch.reset(); tilt.reset(); shake.reset(); lastTouchT = tMs
        return listOf(FtOut.LockChanged(true, if (on) "켜짐" else "꺼짐"))
    }

    fun lock(reason: String): List<FtOut> {
        if (!enabled || locked) return emptyList()
        locked = true; tilt.reset()
        return listOf(FtOut.LockChanged(true, reason), FtOut.Haptic(true))
    }

    fun unlock(tMs: Long): List<FtOut> {
        if (!enabled || !locked) return emptyList()
        locked = false; tilt.reset(); shake.reset(); lastTouchT = tMs
        return listOf(FtOut.LockChanged(false, "해제"), FtOut.Haptic(false))
    }

    /** 터치패드 밖(링 조작 등)에서 폰을 쓰고 있다는 표시: 잠금이 풀린 동안만 '한동안 안 만져서 잠김' 타이머를 늦춘다. 잠금을 풀지는 않는다. */
    fun keepAlive(tMs: Long) { if (enabled && !locked) lastTouchT = tMs }

    fun calibrate(): List<FtOut> { tilt.calibrate(); return listOf(FtOut.ConfigChanged("기울기 기준을 지금 자세로 맞췄어요")) }

    /** 화면을 떠날 때 등: 잠그고 진행 중이던 제스처를 버린다. */
    fun suspend(reason: String): List<FtOut> {
        val o = ArrayList<FtOut>()
        if (touch.radialOpen) o += FtOut.RadialClose
        touch.reset(); tilt.reset(); shake.reset()
        o += lock(reason)
        return o
    }

    /** 손 카메라가 손을 보고 있는 동안은 '만지고 있는 것'으로 본다(허공 조작은 화면을 안 만져서 1분 뒤 잠겨 버리던 문제). */
    fun noteActivity(tMs: Long) { if (enabled && !locked) lastTouchT = tMs }

    fun tick(tMs: Long): List<FtOut> =
        if (enabled && !locked && lastTouchT != 0L && tMs - lastTouchT >= IDLE_LOCK_MS) lock("한동안 안 만져서") else emptyList()

    private fun act(a: FtAction, fx: FtFx, x: Float, y: Float): List<FtOut> =
        listOf(FtOut.Send(listOf(a.key.event()), a.label), FtOut.Fx(fx, x, y, a.label), FtOut.Haptic(false))

    fun onTouch(tMs: Long, pts: List<FtPoint>): List<FtOut> {
        if (!enabled) return emptyList()
        if (pts.isNotEmpty()) lastTouchT = tMs
        val out = ArrayList<FtOut>()
        radialItems = radialItemsFor(locked)
        touch.setRadialItems(radialItems.size)
        for (e in touch.feed(tMs, pts)) when (e) {
            is FtTouch.Ev.RadialOpen -> { out += FtOut.RadialOpen(e.cx, e.cy, radialItems); out += FtOut.Haptic(true) }
            is FtTouch.Ev.RadialHover -> { out += FtOut.RadialHover(e.index); if (e.index >= 0) out += FtOut.Haptic(false) }
            is FtTouch.Ev.RadialEnd -> { out += FtOut.RadialClose; radialItems.getOrNull(e.index)?.let { out += pick(it, tMs) } }
            is FtTouch.Ev.Pinch -> if (!locked) {
                val label = FtZoom.label(e.steps)
                out += listOf(FtOut.Send(FtZoom.events(e.steps), label), FtOut.Fx(if (e.steps > 0) FtFx.PINCH_OUT else FtFx.PINCH_IN, e.cx, e.cy, label), FtOut.Haptic(false))
            }
            is FtTouch.Ev.Swipe3 -> if (!locked) {
                val left = e.dir == FtDir.LEFT
                val a = if (swipe3 == FtSwipe3Map.HISTORY) (if (left) FtAction.BACK else FtAction.FORWARD) else (if (left) FtAction.TAB_PREV else FtAction.TAB_NEXT)
                out += act(a, if (left) FtFx.SWIPE_LEFT else FtFx.SWIPE_RIGHT, e.cx, e.cy)
            }
            is FtTouch.Ev.Four -> if (!locked) out += if (e.gather) act(FtAction.ZOOM_RESET, FtFx.GATHER, e.cx, e.cy) else act(FtAction.FULLSCREEN, FtFx.SPREAD, e.cx, e.cy)
        }
        return out
    }

    private fun pick(i: FtRadialItem, tMs: Long): List<FtOut> = when (i) {
        FtRadialItem.UNLOCK -> unlock(tMs)
        FtRadialItem.LOCK -> lock("직접 잠금")
        FtRadialItem.CALIBRATE -> calibrate()
        FtRadialItem.TILT_CYCLE -> { tilt.mode = tilt.mode.next(); tilt.reset(); listOf(FtOut.ConfigChanged("기울기: " + tilt.mode.label)) }
        FtRadialItem.LEGEND -> listOf(FtOut.ShowLegend)
        FtRadialItem.OFF -> listOf(FtOut.RequestOff)
    }

    /**
     * 가속도 한 번. [rotation] 은 화면 회전(0~3). [pointerBlocked] = 손가락이 터치패드를 만지는 중: 기울기는 아무것도 보내지 않고,
     * 손을 뗀 뒤에는 그때 자세를 새 기준으로 삼는다(만지는 동안 바뀐 자세 때문에 커서가 흘러가지 않게).
     */
    fun onAccel(tMs: Long, ax: Float, ay: Float, az: Float, rotation: Int, pointerBlocked: Boolean = false): List<FtOut> {
        if (!enabled || locked) return emptyList()
        val out = ArrayList<FtOut>()
        if (shake.feed(tMs, ax, ay, az)) {
            if (shakeMap == FtShakeMap.LOCK) out += lock("흔들어서")
            else { out += FtOut.Send(listOf(FtAction.UNDO.key.event()), FtAction.UNDO.label); out += FtOut.Fx(FtFx.SHAKE, 0f, 0f, FtAction.UNDO.label); out += FtOut.Haptic(true) }
            return out
        }
        if (pointerBlocked) { tilt.reset(); return out }
        tilt.feed(tMs, ax, ay, az, rotation)?.let {
            val ev = ArrayList<Json.Obj>()
            if (it.dx != 0 || it.dy != 0) ev += ScreenMessages.rel(it.dx, it.dy)
            if (it.wheel != 0) ev += ScreenMessages.wheel(it.wheel)
            if (ev.isNotEmpty()) out += FtOut.Send(ev, "기울기")
        }
        return out
    }

    /** 근접 센서 가려짐 → 잠금(풀리는 것은 직접 해제할 때만). */
    fun onProximity(near: Boolean): List<FtOut> = if (near && proximityLock) lock("폰이 가려져서") else emptyList()

    /** 카메라 손 움직임(간이) → 동작. 잠겨 있으면 무시. */
    fun onHandSwipe(dir: FtDir): List<FtOut> {
        if (!enabled || locked) return emptyList()
        return when (dir) {
            FtDir.LEFT -> act(if (swipe3 == FtSwipe3Map.HISTORY) FtAction.BACK else FtAction.TAB_PREV, FtFx.CAMERA, 0f, 0f)
            FtDir.RIGHT -> act(if (swipe3 == FtSwipe3Map.HISTORY) FtAction.FORWARD else FtAction.TAB_NEXT, FtFx.CAMERA, 0f, 0f)
            FtDir.UP -> listOf(FtOut.Send(listOf(ScreenMessages.wheel(5)), "위로 스크롤"), FtOut.Fx(FtFx.CAMERA, 0f, 0f, "위로 스크롤"))
            FtDir.DOWN -> listOf(FtOut.Send(listOf(ScreenMessages.wheel(-5)), "아래로 스크롤"), FtOut.Fx(FtFx.CAMERA, 0f, 0f, "아래로 스크롤"))
        }
    }

    companion object { const val IDLE_LOCK_MS = 60_000L }
}

/**
 * 카메라 손 움직임(간이): 손가락·관절 인식이 **아니다**. 연속 프레임의 밝기 차이로 "움직인 영역"의 무게중심이
 * 짧은 시간에 한쪽으로 크게 움직인 것만 방향(좌/우/위/아래)으로 본다. 얼굴·배경 움직임에도 반응할 수 있다.
 */
class FtMotion(private val gw: Int = 16, private val gh: Int = 12) {
    var diffThreshold = 22 // 칸 평균 밝기 차이(0~255)
    private var prev: IntArray? = null
    private val cur = IntArray(gw * gh)
    private val trail = ArrayDeque<Triple<Long, Float, Float>>() // (시각, cx, cy) 0..1
    private var cooldownUntil = 0L
    /** 마지막 프레임에서 움직인 칸의 비율(0~1) — 화면 표시용. */
    var activity = 0f; private set

    fun reset() { prev = null; trail.clear(); cooldownUntil = 0L; activity = 0f }

    /** [luma] = 밝기(Y) 평면, [rowStride] = 한 줄 바이트 수. 빠른 간격(약 10fps)으로 부른다. 방향은 영상 좌표(x 오른쪽, y 아래) 기준. */
    fun feed(tMs: Long, luma: ByteArray, width: Int, height: Int, rowStride: Int): Pair<Float, Float>? {
        if (width < gw || height < gh || luma.size < (height - 1) * rowStride + width) return null
        val cw = width / gw; val ch = height / gh
        for (gy in 0 until gh) for (gx in 0 until gw) {
            var sum = 0; var cnt = 0
            var y = gy * ch
            while (y < (gy + 1) * ch) { var x = gx * cw; while (x < (gx + 1) * cw) { sum += luma[y * rowStride + x].toInt() and 0xFF; cnt++; x += 2 }; y += 2 }
            cur[gy * gw + gx] = if (cnt == 0) 0 else sum / cnt
        }
        val p = prev
        if (p == null) { prev = cur.copyOf(); return null }
        var n = 0; var sx = 0f; var sy = 0f
        for (i in cur.indices) if (abs(cur[i] - p[i]) >= diffThreshold) { n++; sx += (i % gw) + 0.5f; sy += (i / gw) + 0.5f }
        System.arraycopy(cur, 0, p, 0, cur.size)
        activity = n.toFloat() / cur.size
        // 너무 적으면 잡음, 너무 많으면 카메라 흔들림·조명 변화이므로 버린다.
        if (n < 3 || activity > 0.6f) { trail.clear(); return null }
        trail.addLast(Triple(tMs, sx / n / gw, sy / n / gh))
        while (trail.isNotEmpty() && tMs - trail.first().first > 600) trail.removeFirst()
        if (tMs < cooldownUntil || trail.size < 3) return null
        val a = trail.first(); val b = trail.last()
        val dx = b.second - a.second; val dy = b.third - a.third
        if (hypot(dx, dy) < 0.4f) return null
        trail.clear(); cooldownUntil = tMs + 900
        return dx to dy
    }

    companion object {
        /**
         * 영상 좌표의 움직임 벡터 → 사용자가 거울처럼 보는 방향. [sensorOrientation] = 센서 방향(도), [displayRotationDeg] = 화면 회전(도),
         * [front] = 전면 카메라(거울상). 실기기에서 방향 확인 필요.
         */
        fun direction(dx: Float, dy: Float, sensorOrientation: Int, displayRotationDeg: Int, front: Boolean): FtDir {
            val rot = if (front) (sensorOrientation + displayRotationDeg) % 360 else (sensorOrientation - displayRotationDeg + 360) % 360
            var x = dx; var y = dy
            when (rot) { 90 -> { x = -dy; y = dx }; 180 -> { x = -dx; y = -dy }; 270 -> { x = dy; y = -dx } }
            if (front) x = -x
            return if (abs(x) >= abs(y)) (if (x < 0) FtDir.LEFT else FtDir.RIGHT) else (if (y < 0) FtDir.UP else FtDir.DOWN)
        }
    }
}
