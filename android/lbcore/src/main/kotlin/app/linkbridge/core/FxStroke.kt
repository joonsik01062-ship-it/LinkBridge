package app.linkbridge.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** 허공에 그린 한 획(점은 화면 좌표처럼 y가 아래로 커진다). */
class FxStrokePts(val xs: FloatArray, val ys: FloatArray) {
    val size get() = xs.size
}

/** 알아보는 글자 모양. 화살표는 '곧은 선의 방향'(머리 모양은 보지 않는다). */
enum class FxGlyph(val label: String) {
    CHECK("체크 ✓"), CROSS("엑스 ✗"), CIRCLE("동그라미 ○"),
    LEFT("← 왼쪽 선"), RIGHT("→ 오른쪽 선"), UP("↑ 위쪽 선"), DOWN("↓ 아래쪽 선"),
}

/** 인식 결과: 모양, 아니면 못 알아본 이유(사용자에게 그대로 보여 준다). */
class FxRecog(val glyph: FxGlyph?, val why: String)

/**
 * 허공 그리기 모양 인식(순수 기하, 학습 없음). 한 획(체크·동그라미·곧은 선)과 두 획(엑스)을 구분한다.
 * 크기에 상관없이 동작하지만 너무 작으면(최대 가로·세로가 [minSize] 미만) 손떨림으로 보고 버린다. 문턱은 실기기 조정 필요(미확인).
 */
object FxStrokeRecognizer {
    var minSize = 60f

    fun recognize(strokes: List<FxStrokePts>): FxRecog {
        val st = strokes.map { clean(it) }.filter { it.size >= 2 }
        if (st.isEmpty()) return FxRecog(null, "획이 너무 짧아요")
        return when (st.size) {
            1 -> one(st[0])
            2 -> two(st[0], st[1])
            else -> FxRecog(null, "획이 너무 많아요(최대 두 획)")
        }
    }

    private fun clean(s: FxStrokePts): FxStrokePts {
        val xs = ArrayList<Float>(s.size); val ys = ArrayList<Float>(s.size)
        for (i in 0 until s.size) {
            if (xs.isNotEmpty() && hypot(s.xs[i] - xs.last(), s.ys[i] - ys.last()) < 0.5f) continue
            xs.add(s.xs[i]); ys.add(s.ys[i])
        }
        return FxStrokePts(xs.toFloatArray(), ys.toFloatArray())
    }

    private fun pathLen(s: FxStrokePts): Float { var l = 0f; for (i in 1 until s.size) l += hypot(s.xs[i] - s.xs[i - 1], s.ys[i] - s.ys[i - 1]); return l }
    private fun chord(s: FxStrokePts) = hypot(s.xs.last() - s.xs[0], s.ys.last() - s.ys[0])
    private fun w(s: FxStrokePts) = (s.xs.max() - s.xs.min())
    private fun h(s: FxStrokePts) = (s.ys.max() - s.ys.min())

    /** 길이 기준 균등 간격으로 [n]개 점. */
    fun resample(s: FxStrokePts, n: Int): FxStrokePts {
        val total = pathLen(s)
        if (total <= 0f || s.size < 2) return s
        val step = total / (n - 1)
        val xs = FloatArray(n); val ys = FloatArray(n)
        xs[0] = s.xs[0]; ys[0] = s.ys[0]
        var acc = 0f; var k = 1; var i = 1
        var px = s.xs[0]; var py = s.ys[0]
        while (i < s.size && k < n) {
            val d = hypot(s.xs[i] - px, s.ys[i] - py)
            if (acc + d >= step && d > 0f) {
                val t = (step - acc) / d
                val nx = px + t * (s.xs[i] - px); val ny = py + t * (s.ys[i] - py)
                xs[k] = nx; ys[k] = ny; k++
                px = nx; py = ny; acc = 0f
            } else { acc += d; px = s.xs[i]; py = s.ys[i]; i++ }
        }
        while (k < n) { xs[k] = s.xs.last(); ys[k] = s.ys.last(); k++ }
        return FxStrokePts(xs, ys)
    }

    private fun straightness(s: FxStrokePts): Float { val l = pathLen(s); return if (l <= 0f) 0f else chord(s) / l }

    private fun one(raw: FxStrokePts): FxRecog {
        val size = max(w(raw), h(raw))
        if (size < minSize) return FxRecog(null, "너무 작아요. 더 크게 그려 보세요")
        val len = pathLen(raw)
        val s = resample(raw, 40)
        val straight = straightness(raw)
        if (straight >= 0.88f) return line(raw)
        val closed = chord(raw) / len < 0.28f
        if (closed) {
            // 동그라미: 한 방향으로 계속 도는 총 각도 ≈ 360°, 가로세로 비율이 극단적이지 않음
            val turn = abs(totalTurn(s))
            val aspect = min(w(raw), h(raw)) / max(w(raw), h(raw))
            val roundness = len / (PI.toFloat() * (w(raw) + h(raw)) / 2f)
            if (turn in 4.7f..7.8f && aspect >= 0.5f && roundness in 0.75f..1.35f) return FxRecog(FxGlyph.CIRCLE, "")
            return FxRecog(null, "동그라미가 찌그러졌어요. 한 번에 부드럽게 한 바퀴")
        }
        if (check(s)) return FxRecog(FxGlyph.CHECK, "")
        return FxRecog(null, "모양을 못 알아봤어요(체크·동그라미·곧은 선·엑스)")
    }

    private fun line(s: FxStrokePts): FxRecog {
        val dx = s.xs.last() - s.xs[0]; val dy = s.ys.last() - s.ys[0]
        val ang = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat() // 0=오른쪽, 90=아래
        fun near(a: Float, b: Float): Boolean { var d = abs(a - b) % 360f; if (d > 180f) d = 360f - d; return d <= 28f }
        return when {
            near(ang, 0f) -> FxRecog(FxGlyph.RIGHT, "")
            near(ang, 180f) -> FxRecog(FxGlyph.LEFT, "")
            near(ang, 90f) -> FxRecog(FxGlyph.DOWN, "")
            near(ang, -90f) -> FxRecog(FxGlyph.UP, "")
            else -> FxRecog(null, "대각선이에요. 위·아래·좌·우로 곧게 그어 보세요")
        }
    }

    /** 연속 점의 방향 변화 합(라디안, 부호 있음). */
    private fun totalTurn(s: FxStrokePts): Float {
        var sum = 0f
        var prev = Float.NaN
        for (i in 1 until s.size) {
            val a = atan2((s.ys[i] - s.ys[i - 1]).toDouble(), (s.xs[i] - s.xs[i - 1]).toDouble()).toFloat()
            if (!prev.isNaN()) { var d = a - prev; while (d > PI) d -= (2 * PI).toFloat(); while (d < -PI) d += (2 * PI).toFloat(); sum += d }
            prev = a
        }
        return sum
    }

    /** 체크: 아래로 내려가는 짧은 획 + 위로 올라가는 더 긴 획, 꼭짓점이 가장 낮다. */
    private fun check(s: FxStrokePts): Boolean {
        var vi = 0; var maxY = -Float.MAX_VALUE
        for (i in 0 until s.size) if (s.ys[i] > maxY) { maxY = s.ys[i]; vi = i }
        if (vi < s.size * 0.12f || vi > s.size * 0.6f) return false
        val ax = s.xs[0]; val ay = s.ys[0]; val vx = s.xs[vi]; val vy = s.ys[vi]; val ex = s.xs.last(); val ey = s.ys.last()
        val l1 = hypot(vx - ax, vy - ay); val l2 = hypot(ex - vx, ey - vy)
        if (l1 < 1f || l2 < 1f) return false
        if (!(vx > ax && vy > ay && ex > vx && ey < vy)) return false
        if (l2 < l1 * 1.15f) return false
        // 두 변이 곧아야 한다: 각 점에서 해당 선분까지 거리
        fun maxDev(from: Int, to: Int): Float {
            val x1 = s.xs[from]; val y1 = s.ys[from]; val x2 = s.xs[to]; val y2 = s.ys[to]
            val len = hypot(x2 - x1, y2 - y1); if (len < 1f) return Float.MAX_VALUE
            var m = 0f
            for (i in from..to) m = max(m, abs((x2 - x1) * (y1 - s.ys[i]) - (x1 - s.xs[i]) * (y2 - y1)) / len)
            return m
        }
        return maxDev(0, vi) <= l1 * 0.25f && maxDev(vi, s.size - 1) <= l2 * 0.25f
    }

    private fun two(a: FxStrokePts, b: FxStrokePts): FxRecog {
        val size = max(max(w(a), h(a)), max(w(b), h(b)))
        if (size < minSize) return FxRecog(null, "너무 작아요. 더 크게 그려 보세요")
        if (straightness(a) < 0.85f || straightness(b) < 0.85f) return FxRecog(null, "엑스는 곧은 선 두 개로 그려요")
        fun ang(s: FxStrokePts): Float { var d = Math.toDegrees(atan2((s.ys.last() - s.ys[0]).toDouble(), (s.xs.last() - s.xs[0]).toDouble())).toFloat(); d %= 180f; if (d < 0) d += 180f; return d }
        val a1 = ang(a); val a2 = ang(b)
        fun diag(x: Float) = abs(x - 45f) <= 25f || abs(x - 135f) <= 25f
        if (!diag(a1) || !diag(a2)) return FxRecog(null, "엑스는 대각선 두 개로 그려요")
        val between = abs(a1 - a2).let { if (it > 90f) 180f - it else it }
        if (between < 55f) return FxRecog(null, "두 선이 서로 엇갈려야 해요")
        // 중점끼리 가까워야 한다(크게 어긋난 두 선은 엑스가 아님)
        val mxa = (a.xs[0] + a.xs.last()) / 2; val mya = (a.ys[0] + a.ys.last()) / 2
        val mxb = (b.xs[0] + b.xs.last()) / 2; val myb = (b.ys[0] + b.ys.last()) / 2
        val la = pathLen(a); val lb = pathLen(b)
        if (hypot(mxa - mxb, mya - myb) > 0.4f * (la + lb) / 2f) return FxRecog(null, "두 선이 겹치지 않아요")
        if (min(la, lb) < 0.5f * max(la, lb)) return FxRecog(null, "두 선 길이가 너무 달라요")
        return FxRecog(FxGlyph.CROSS, "")
    }
}

/** 모양 → 동작 표(허용 목록). 키는 [FtKeyRule] 을 통과하는 것만, 안전형 명령은 [CmdMessages.SAFE_ACTIONS] 안에서만. */
object FxGlyphMap {
    sealed class Act(val label: String) {
        class Key(label: String, val key: FtKey) : Act(label)
        class Safe(label: String, val action: String) : Act(label)
    }

    val TABLE: Map<FxGlyph, Act> = linkedMapOf(
        FxGlyph.CHECK to Act.Key("저장 (Ctrl+S)", FtKey("s", listOf("ctrl"))),
        FxGlyph.CROSS to Act.Key("취소 (Esc)", FtKey("Escape")),
        FxGlyph.CIRCLE to Act.Key("새로고침 (F5)", FtKey("F5")),
        FxGlyph.RIGHT to Act.Key("앞으로 (Alt+→)", FtKey("ArrowRight", listOf("alt"))),
        FxGlyph.LEFT to Act.Key("뒤로 (Alt+←)", FtKey("ArrowLeft", listOf("alt"))),
        FxGlyph.UP to Act.Safe("노트북 음량 +", "volume_up"),
        FxGlyph.DOWN to Act.Safe("노트북 음량 −", "volume_down"),
    )

    fun act(g: FxGlyph, disabled: Set<FxGlyph> = emptySet()): Act? = if (g in disabled) null else TABLE[g]

    /** 허용 목록 위반 검사(시험·시작 때 사용): 막힌 키·모르는 안전 동작이 있으면 이름들. */
    fun violations(): List<String> = TABLE.mapNotNull { (g, a) ->
        when (a) {
            is Act.Key -> if (FtKeyRule.blocked(a.key)) g.name else null
            is Act.Safe -> if (a.action !in CmdMessages.SAFE_ACTIONS) g.name else null
        }
    }
}

/**
 * 획 모으기: 펜을 뗀 뒤 [groupMs] 안에 다음 획이 시작되면 같은 글자(엑스용), 아니면 글자 하나가 끝난다.
 * 순수 상태기계(시계는 호출 쪽이 넘긴다).
 */
class FxStrokeCollector(var groupMs: Long = 800, private val maxStrokes: Int = 2) {
    private val done = ArrayList<FxStrokePts>()
    private var lastUp = -1L

    /** 한 획이 끝났다. */
    fun strokeEnd(s: FxStrokePts, tMs: Long) {
        if (done.size >= maxStrokes) done.clear()
        done.add(s); lastUp = tMs
    }

    /** 새 획이 시작될 때: 그룹 시간이 지났으면 앞 획들은 이미 [poll] 로 나갔어야 한다(안전하게 비움). */
    fun strokeStart(tMs: Long) { if (lastUp >= 0 && tMs - lastUp > groupMs) done.clear() }

    /** 마지막 획 뒤 [groupMs] 가 지났으면 모은 획을 돌려주고 비운다. */
    fun poll(tMs: Long): List<FxStrokePts>? {
        if (done.isEmpty() || lastUp < 0 || tMs - lastUp < groupMs) return null
        val r = ArrayList(done); done.clear(); lastUp = -1
        return r
    }

    fun pending() = done.size
    fun clear() { done.clear(); lastUp = -1 }
}
