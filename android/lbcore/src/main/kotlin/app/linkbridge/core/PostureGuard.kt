package app.linkbridge.core

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.tan

/**
 * 자세 지킴이(아이디어 35)의 순수 계산. ML Kit 자세 랜드마크(픽셀 좌표)를 받아 어깨 기울기·목 길이 비율·화면과의 거리 추정을 만든다.
 * **의료 진단이 아니다**: 앞에서 본 한 장면의 대략적인 비율로, 카메라 각도·옷·체형에 따라 크게 달라진다. 영상은 저장하지 않는다.
 */
data class PosePt(val x: Float, val y: Float, val conf: Float = 1f)

/** 앞(전면) 카메라로 본 상체 랜드마크. 귀·코는 없을 수 있다(null). */
data class UpperBody(val lShoulder: PosePt, val rShoulder: PosePt, val lEar: PosePt?, val rEar: PosePt?, val nose: PosePt?, val imgW: Int, val imgH: Int)

data class PostureMetrics(
    /** 어깨선 기울기(도, 절댓값은 크기, 부호는 구분용). */
    val shoulderTiltDeg: Float,
    /** (어깨 중점 y − 귀 중점 y) / 어깨 너비. 머리가 앞으로 나오거나 숙이면 작아진다. 귀가 없으면 코로 대신해 값 앞에 구분 없이 같은 식(대략). */
    val neckRatio: Float,
    /** 양 귀(없으면 NaN)를 이은 선의 기울기(도): 고개 갸웃. */
    val headTiltDeg: Float,
    /** 어깨 너비 / 영상 너비. 가까울수록 커진다. */
    val widthFrac: Float,
)

enum class PostureIssue(val label: String, val tip: String) {
    SHOULDER_TILT("어깨가 한쪽으로 기울었어요", "양쪽 어깨 높이를 맞춰 보세요"),
    FORWARD_HEAD("고개가 앞으로 나왔어요", "턱을 살짝 당기고 목을 길게 세워 보세요"),
    HEAD_TILT("고개가 갸우뚱해요", "고개를 바르게 세워 보세요"),
    TOO_CLOSE("화면에 너무 가까워요", "몸을 뒤로 빼고 팔 길이쯤 떨어져 앉아 보세요"),
}

object PostureMath {
    const val MIN_CONF = 0.5f
    /** 어깨 너비 가정(cm)과 가로 시야각(도): 거리 추정용 어림값. 기기마다 달라 참고용이다. */
    const val SHOULDER_CM = 40f
    const val HFOV_DEG = 65f

    fun metrics(u: UpperBody): PostureMetrics? {
        if (u.imgW <= 0 || u.imgH <= 0) return null
        if (u.lShoulder.conf < MIN_CONF || u.rShoulder.conf < MIN_CONF) return null
        val sw = hypot(u.lShoulder.x - u.rShoulder.x, u.lShoulder.y - u.rShoulder.y)
        if (sw < 1f) return null
        // 화면 왼쪽 어깨가 x 가 작은 쪽이 되도록 정렬
        val a = if (u.lShoulder.x <= u.rShoulder.x) u.lShoulder else u.rShoulder
        val b = if (u.lShoulder.x <= u.rShoulder.x) u.rShoulder else u.lShoulder
        val tilt = Math.toDegrees(atan2((b.y - a.y).toDouble(), (b.x - a.x).toDouble())).toFloat()
        val midY = (a.y + b.y) / 2f
        val ears = listOfNotNull(u.lEar, u.rEar).filter { it.conf >= MIN_CONF }
        val head = if (ears.isNotEmpty()) ears.map { it.y }.average().toFloat() else u.nose?.takeIf { it.conf >= MIN_CONF }?.y ?: return null
        val neck = (midY - head) / sw
        val headTilt = if (u.lEar != null && u.rEar != null && u.lEar.conf >= MIN_CONF && u.rEar.conf >= MIN_CONF) {
            val l = if (u.lEar.x <= u.rEar.x) u.lEar else u.rEar; val r = if (u.lEar.x <= u.rEar.x) u.rEar else u.lEar
            Math.toDegrees(atan2((r.y - l.y).toDouble(), (r.x - l.x).toDouble())).toFloat()
        } else Float.NaN
        return PostureMetrics(tilt, neck, headTilt, sw / u.imgW)
    }

    /** 어깨 너비 비율로 어림한 카메라~어깨 거리(cm). 비율이 0 이하면 null. */
    fun distanceCm(widthFrac: Float): Float? {
        if (widthFrac <= 0f) return null
        val visible = 2f * tan(Math.toRadians(HFOV_DEG / 2.0)).toFloat() // 거리 1일 때 보이는 너비
        return SHOULDER_CM / (visible * widthFrac)
    }
}

/** 기준 자세(맞추기로 잰 평균). */
data class PostureBaseline(val neckRatio: Float, val widthFrac: Float, val shoulderTiltDeg: Float)

object PostureRules {
    var shoulderTiltMaxDeg = 7f
    var headTiltMaxDeg = 12f
    var neckDropFrac = 0.20f          // 기준보다 목 비율이 20% 넘게 줄면 앞으로 나온 것
    var closeGrowFrac = 0.25f         // 기준보다 어깨 너비가 25% 넘게 커지면 너무 가까움
    var uncalibratedNeckMin = 0.30f   // 기준 없이: 이보다 작으면(대략)
    var uncalibratedCloseCm = 40f

    fun issues(m: PostureMetrics, base: PostureBaseline?): List<PostureIssue> {
        val o = ArrayList<PostureIssue>()
        val tilt = if (base != null) m.shoulderTiltDeg - base.shoulderTiltDeg else m.shoulderTiltDeg
        if (abs(tilt) > shoulderTiltMaxDeg) o += PostureIssue.SHOULDER_TILT
        if (!m.headTiltDeg.isNaN() && abs(m.headTiltDeg) > headTiltMaxDeg) o += PostureIssue.HEAD_TILT
        if (base != null) {
            if (m.neckRatio < base.neckRatio * (1f - neckDropFrac)) o += PostureIssue.FORWARD_HEAD
            if (m.widthFrac > base.widthFrac * (1f + closeGrowFrac)) o += PostureIssue.TOO_CLOSE
        } else {
            if (m.neckRatio < uncalibratedNeckMin) o += PostureIssue.FORWARD_HEAD
            val cm = PostureMath.distanceCm(m.widthFrac)
            if (cm != null && cm < uncalibratedCloseCm) o += PostureIssue.TOO_CLOSE
        }
        return o
    }
}

/**
 * 자세 감시 상태기계. 기준 맞추기 → 감시 → 나쁜 자세가 [badMs] 이어지면 부드러운 알림 한 번 → [cooldownMs] 동안 쉼.
 * 사람이 안 보이면 나쁜 시간을 0 으로 되돌린다(자리 비움).
 */
class PostureMonitor(val badMs: Long = 20_000L, val cooldownMs: Long = 10 * 60_000L, private val calibNeed: Int = 12, private val calibMinMs: Long = 2000L) {
    enum class Phase { IDLE, CALIBRATING, WATCHING }
    var phase = Phase.IDLE; private set
    var baseline: PostureBaseline? = null; private set
    var current: List<PostureIssue> = emptyList(); private set
    var lastMetrics: PostureMetrics? = null; private set
    private var smooth: PostureMetrics? = null
    private val calib = ArrayList<PostureMetrics>()
    private var calibStart = -1L
    private var badSince = -1L
    private var coolUntil = 0L
    val calibProgress: Float get() = (calib.size.toFloat() / calibNeed).coerceIn(0f, 1f)

    data class Reminder(val issues: List<PostureIssue>)

    fun startCalibration() { phase = Phase.CALIBRATING; calib.clear(); calibStart = -1L; badSince = -1L; smooth = null }
    fun startWatching(useBaseline: PostureBaseline? = baseline) { baseline = useBaseline; phase = Phase.WATCHING; badSince = -1L; smooth = null; current = emptyList() }
    fun stop() { phase = Phase.IDLE; badSince = -1L; smooth = null; current = emptyList() }

    private fun mix(a: PostureMetrics, b: PostureMetrics, k: Float) = PostureMetrics(
        a.shoulderTiltDeg + k * (b.shoulderTiltDeg - a.shoulderTiltDeg), a.neckRatio + k * (b.neckRatio - a.neckRatio),
        if (a.headTiltDeg.isNaN() || b.headTiltDeg.isNaN()) b.headTiltDeg else a.headTiltDeg + k * (b.headTiltDeg - a.headTiltDeg),
        a.widthFrac + k * (b.widthFrac - a.widthFrac),
    )

    /** 한 프레임(사람이 없으면 [m]=null). 알림이 필요하면 [Reminder]. 기준 맞추기가 막 끝났으면 [baseline] 이 채워지고 감시로 넘어간다. */
    fun feed(tMs: Long, m: PostureMetrics?): Reminder? {
        lastMetrics = m
        when (phase) {
            Phase.IDLE -> return null
            Phase.CALIBRATING -> {
                if (m == null) return null
                if (calibStart < 0) calibStart = tMs
                calib += m
                if (calib.size >= calibNeed && tMs - calibStart >= calibMinMs) {
                    baseline = PostureBaseline(calib.map { it.neckRatio }.average().toFloat(), calib.map { it.widthFrac }.average().toFloat(), calib.map { it.shoulderTiltDeg }.average().toFloat())
                    startWatching(baseline)
                }
                return null
            }
            Phase.WATCHING -> {
                if (m == null) { badSince = -1L; current = emptyList(); smooth = null; return null }
                val s = smooth?.let { mix(it, m, 0.3f) } ?: m
                smooth = s
                current = PostureRules.issues(s, baseline)
                if (current.isEmpty()) { badSince = -1L; return null }
                if (badSince < 0) badSince = tMs
                if (tMs - badSince >= badMs && tMs >= coolUntil) { coolUntil = tMs + cooldownMs; badSince = -1L; return Reminder(current) }
                return null
            }
        }
    }
}
