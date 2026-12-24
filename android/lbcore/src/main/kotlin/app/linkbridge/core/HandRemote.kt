package app.linkbridge.core

import kotlin.math.abs
import kotlin.math.hypot

/**
 * 손짓 리모컨(아이디어 36)의 순수 로직. 입력은 MediaPipe 손 랜드마크 21개(정규화 0..1, 이미지 좌표: y 는 아래로 커짐)뿐이고
 * 카메라·모델·화면은 app 모듈이 맡는다. 여기서는 모양 분류, 1초 유지 판정, 휘두르기, 포인터 부드럽게 하기, 노트북 입력으로 바꾸기를 JVM 시험으로 확인한다.
 * 랜드마크 번호: 0 손목 / 1~4 엄지(CMC,MCP,IP,TIP) / 5~8 검지 / 9~12 중지 / 13~16 약지 / 17~20 새끼.
 */
data class HandPt(val x: Float, val y: Float, val z: Float = 0f)

enum class HandShape(val label: String) {
    NONE("인식 안 됨"), OPEN_PALM("손바닥 펴기"), FIST("주먹"), POINT("검지 가리키기"), PINCH("집기(엄지+검지)"), THUMBS_UP("엄지 척"), VICTORY("브이");
}

object HandGesture {
    const val N = 21
    private fun d(a: HandPt, b: HandPt) = hypot(a.x - b.x, a.y - b.y)

    /** 손 크기(손목~중지 뿌리). 너무 작으면(손이 점처럼 작음) 0 에 가깝다. */
    fun size(l: List<HandPt>): Float = d(l[0], l[9])

    private fun ext(l: List<HandPt>, pip: Int, tip: Int): Boolean = d(l[tip], l[0]) > d(l[pip], l[0]) * 1.08f

    /** 한 손의 랜드마크 21개 → 모양. 점이 21개가 아니거나 손이 너무 작으면 NONE. */
    fun classify(l: List<HandPt>): HandShape {
        if (l.size != N) return HandShape.NONE
        val s = size(l)
        if (s < 0.02f) return HandShape.NONE
        // 주먹도 엄지·검지 끝이 가깝지만 그때 검지 끝은 손바닥 쪽으로 접혀 있다(손목에서 뿌리보다 가까움). 집기는 검지 끝이 뿌리보다 멀다.
        val pinch = d(l[4], l[8]) < 0.28f * s && d(l[8], l[0]) > 0.95f * d(l[5], l[0])
        val index = ext(l, 6, 8); val middle = ext(l, 10, 12); val ring = ext(l, 14, 16); val pinky = ext(l, 18, 20)
        val thumb = d(l[4], l[17]) > d(l[3], l[17]) * 1.05f && d(l[4], l[5]) > 0.5f * s
        // 엄지·검지 끝이 붙어 있으면 집기(다른 손가락이 펴져 있어도 OK 사인처럼 집기로 본다).
        if (pinch) return HandShape.PINCH
        val others = listOf(index, middle, ring, pinky).count { it }
        return when {
            others == 4 -> HandShape.OPEN_PALM
            others == 0 -> if (thumb && l[4].y < l[5].y - 0.45f * s && l[4].y < l[3].y) HandShape.THUMBS_UP else HandShape.FIST
            index && !middle && !ring && !pinky -> HandShape.POINT
            index && middle && !ring && !pinky -> HandShape.VICTORY
            else -> HandShape.NONE
        }
    }
}

/** 같은 모양을 [holdMs] 동안 이어 유지해야 한 번 알린다. 알린 뒤에는 다른 모양(또는 손 없음)이 [rearmMs] 이상 보일 때까지 다시 알리지 않는다. */
class HandHold(val holdMs: Long = 1000L, private val graceMs: Long = 250L, private val rearmMs: Long = 400L) {
    private var cand = HandShape.NONE
    private var since = 0L
    private var lastSeen = 0L
    private var fired = false
    private var otherSince = -1L
    /** 0..1 유지 진행(화면 표시용). */
    var progress = 0f; private set
    var shape = HandShape.NONE; private set

    fun reset() { cand = HandShape.NONE; fired = false; progress = 0f; otherSince = -1L; shape = HandShape.NONE }

    /** 한 프레임. 막 1초가 찼으면 그 모양, 아니면 null. NONE 은 절대 알리지 않는다. */
    fun feed(tMs: Long, s: HandShape): HandShape? {
        shape = s
        if (s == HandShape.NONE) {
            if (cand != HandShape.NONE && tMs - lastSeen > graceMs) { cand = HandShape.NONE; progress = 0f }
            if (fired) { if (otherSince < 0) otherSince = tMs; if (tMs - otherSince >= rearmMs) { fired = false; otherSince = -1L } }
            return null
        }
        if (s == cand) {
            lastSeen = tMs; otherSince = -1L
            if (fired) return null
            progress = ((tMs - since).toFloat() / holdMs).coerceIn(0f, 1f)
            if (tMs - since >= holdMs) { fired = true; progress = 1f; return s }
            return null
        }
        // 다른 모양: 잠깐(grace) 튀는 것은 무시하고, 계속되면 새 후보로 바꾼다.
        if (cand != HandShape.NONE && tMs - lastSeen <= graceMs) { if (otherSince < 0) otherSince = tMs; if (tMs - otherSince <= graceMs) return null }
        cand = s; since = tMs; lastSeen = tMs; fired = false; progress = 0f; otherSince = -1L
        return null
    }
}

/** 펼친 손바닥이 [windowMs] 안에 가로로 [minDx](화면 너비 비율) 이상 빠르게 움직이면 좌/우. x 는 거울(사용자 기준: 오른쪽으로 움직이면 +). */
class HandSwipe(private val windowMs: Long = 600L, private val minDx: Float = 0.32f, private val cooldownMs: Long = 1500L) {
    private val trail = ArrayDeque<Triple<Long, Float, Float>>()
    private var coolUntil = 0L
    fun reset() { trail.clear() }

    /** [palm] 이 false 면 기록을 지운다(손바닥을 편 채일 때만 휘두르기로 본다). */
    fun feed(tMs: Long, x: Float, y: Float, palm: Boolean): FtDir? {
        if (!palm || tMs < coolUntil) { if (!palm) trail.clear(); return null }
        trail.addLast(Triple(tMs, x, y))
        while (trail.isNotEmpty() && tMs - trail.first().first > windowMs) trail.removeFirst()
        if (trail.size < 4) return null
        val dx = trail.last().second - trail.first().second
        val dy = trail.last().third - trail.first().third
        if (abs(dx) >= minDx && abs(dy) < abs(dx) * 0.6f) {
            trail.clear(); coolUntil = tMs + cooldownMs
            return if (dx > 0) FtDir.RIGHT else FtDir.LEFT
        }
        return null
    }
}

/** 포인터 부드럽게: 이동평균 + 작은 떨림 무시 + 가속. 정규화 좌표 입력 → 정수 픽셀 상대 이동. */
class HandPointer(var gainPx: Float = 1800f, private val alpha: Float = 0.35f, private val dead: Float = 0.0035f) {
    private var sx = 0f; private var sy = 0f; private var have = false
    private var remX = 0f; private var remY = 0f
    fun reset() { have = false; remX = 0f; remY = 0f }

    /** (x,y) 는 거울 보정된 0..1. 처음 한 번은 기준만 잡고 null. */
    fun feed(x: Float, y: Float): Pair<Int, Int>? {
        if (!have) { sx = x; sy = y; have = true; return null }
        val nx = sx + alpha * (x - sx); val ny = sy + alpha * (y - sy)
        var dx = nx - sx; var dy = ny - sy
        sx = nx; sy = ny
        val m = hypot(dx, dy)
        if (m < dead * alpha) return null
        val acc = 1f + (m * 60f).coerceAtMost(1.5f) // 빨리 움직이면 더 멀리
        dx *= acc; dy *= acc
        remX += dx * gainPx; remY += dy * gainPx
        val ix = remX.toInt(); val iy = remY.toInt()
        remX -= ix; remY -= iy
        return if (ix == 0 && iy == 0) null else ix to iy
    }
}

/** 손짓 리모컨이 내는 결과. */
sealed class HandOut {
    data class Move(val dx: Int, val dy: Int) : HandOut()
    object Click : HandOut()
    object Down : HandOut()
    object Up : HandOut()
    data class Key(val key: FtKey, val label: String) : HandOut()
    data class Swipe(val dir: FtDir) : HandOut()
    data class Pause(val paused: Boolean) : HandOut()
}

/** 1초 유지로 부르는 키 동작(모두 [FtKeyRule] 통과, 시험으로 확인). */
object HandRemoteMap {
    val fist = FtKey("Escape")
    val thumbsUp = FtKey(" ")
    val victory = FtKey("F11")
    fun keyFor(s: HandShape): FtKey? = when (s) {
        HandShape.FIST -> fist
        HandShape.THUMBS_UP -> thumbsUp
        HandShape.VICTORY -> victory
        else -> null
    }
    fun label(s: HandShape): String = when (s) {
        HandShape.FIST -> "취소(Esc)"
        HandShape.THUMBS_UP -> "스페이스(재생·일시정지)"
        HandShape.VICTORY -> "전체 화면(F11)"
        HandShape.OPEN_PALM -> "멈춤/다시 시작"
        HandShape.POINT -> "커서 움직이기"
        HandShape.PINCH -> "클릭(길게 1초 = 잡고 끌기)"
        else -> ""
    }
    /** 모양 → 노트북 입력 이벤트. 막힌 키면 빈 목록. */
    fun events(o: HandOut): List<Json.Obj> = when (o) {
        is HandOut.Move -> listOf(ScreenMessages.rel(o.dx, o.dy))
        HandOut.Click -> listOf(ScreenMessages.btn('l', "click"))
        HandOut.Down -> listOf(ScreenMessages.btn('l', "down"))
        HandOut.Up -> listOf(ScreenMessages.btn('l', "up"))
        is HandOut.Key -> if (FtKeyRule.blocked(o.key)) emptyList() else listOf(o.key.event())
        is HandOut.Swipe -> emptyList() // 휘두르기는 FtEngine.onHandSwipe 가 이벤트로 바꾼다(기존 경로 재사용)
        is HandOut.Pause -> emptyList()
    }
}

/**
 * 손짓 리모컨 전체 상태기계. 프레임마다 [feed] 를 부른다(랜드마크 없으면 null).
 * - 검지만 펴기: 커서 이동(부드럽게). 집기: 짧게 = 클릭, 1초 유지 = 잡기(Down) → 놓으면 Up(끌기 중에는 집은 두 손가락 중간점이 커서를 움직임).
 * - 1초 유지: 손바닥 = 멈춤/재개, 주먹 = Esc, 엄지 척 = 스페이스, 브이 = F11. 멈춘 동안은 손바닥 유지(재개) 외에는 아무것도 내보내지 않는다.
 * - 손바닥 편 채 좌우 휘두르기 = [HandOut.Swipe].
 */
class HandRemote(private val holdMs: Long = 1000L) {
    private val hold = HandHold(holdMs)
    private val swipe = HandSwipe()
    private val pointer = HandPointer()
    var paused = false; private set
    var shape = HandShape.NONE; private set
    val progress: Float get() = hold.progress
    private var pinchSince = -1L
    private var pinchLost = -1L
    private var grabbed = false
    private var pointing = false

    fun reset() {
        hold.reset(); swipe.reset(); pointer.reset(); pinchSince = -1L; pinchLost = -1L; grabbed = false; pointing = false; shape = HandShape.NONE
    }

    /** 손이 사라진 채로 [forceUp] 이 필요한지(잡고 있던 버튼을 놓아야 하는 경우)까지 포함한 정리. */
    fun release(): List<HandOut> { val o = if (grabbed) listOf<HandOut>(HandOut.Up) else emptyList(); reset(); return o }

    fun feed(tMs: Long, l: List<HandPt>?, mirrorX: Boolean = true): List<HandOut> {
        val out = ArrayList<HandOut>()
        val s = if (l == null) HandShape.NONE else HandGesture.classify(l)
        shape = s
        fun mx(p: HandPt) = if (mirrorX) 1f - p.x else p.x
        val fired = hold.feed(tMs, s)
        if (fired == HandShape.OPEN_PALM) { paused = !paused; out += HandOut.Pause(paused); if (paused && grabbed) { grabbed = false; out += HandOut.Up } }
        if (paused) { pointer.reset(); pointing = false; return out }
        if (l == null || s == HandShape.NONE) {
            pointing = false; pointer.reset(); swipe.feed(tMs, 0f, 0f, false)
            if (pinchSince >= 0) {
                if (pinchLost < 0) pinchLost = tMs
                if (tMs - pinchLost > 200) { if (grabbed) out += HandOut.Up else if (tMs - pinchSince < 900) out += HandOut.Click; pinchSince = -1L; pinchLost = -1L; grabbed = false }
            }
            return out
        }
        // 손바닥 휘두르기
        swipe.feed(tMs, mx(l[9]), l[9].y, s == HandShape.OPEN_PALM)?.let { out += HandOut.Swipe(it) }
        // 1초 유지 동작
        if (fired != null && fired != HandShape.OPEN_PALM && fired != HandShape.PINCH && fired != HandShape.POINT) {
            val k = HandRemoteMap.keyFor(fired)
            if (k != null && !FtKeyRule.blocked(k)) out += HandOut.Key(k, HandRemoteMap.label(fired))
        }
        // 집기: 짧게 = 클릭, 1초 = 잡기
        if (s == HandShape.PINCH) {
            pinchLost = -1L
            if (pinchSince < 0) { pinchSince = tMs; pointer.reset() }
            if (!grabbed && tMs - pinchSince >= holdMs) { grabbed = true; out += HandOut.Down }
            if (grabbed) {
                val mid = HandPt((l[4].x + l[8].x) / 2f, (l[4].y + l[8].y) / 2f)
                pointer.feed(mx(mid), mid.y)?.let { out += HandOut.Move(it.first, it.second) }
            }
            pointing = false
        } else {
            if (pinchSince >= 0) {
                if (grabbed) out += HandOut.Up else if (tMs - pinchSince < 900) out += HandOut.Click
                pinchSince = -1L; grabbed = false; pointer.reset()
            }
            if (s == HandShape.POINT) {
                if (!pointing) { pointer.reset(); pointing = true }
                pointer.feed(mx(l[8]), l[8].y)?.let { out += HandOut.Move(it.first, it.second) }
            } else { pointing = false; pointer.reset() }
        }
        return out
    }
}
