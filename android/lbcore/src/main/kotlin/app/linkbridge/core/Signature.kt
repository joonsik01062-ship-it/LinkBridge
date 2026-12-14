package app.linkbridge.core

import kotlin.math.max
import kotlin.math.min

/**
 * 손 서명: 화면에 그린 선(획)을 투명 PNG로 만들 크기·좌표로 바꾸는 순수 계산. PNG 만들기(비트맵)는 앱이 한다.
 * 서명은 폰에 저장하지 않는다(화면을 나가면 사라진다). 노트북이 받는 PNG는 [QuickMessages.MAX_PNG_BYTES] 이하여야 하므로
 * 앱은 [SIDES]의 큰 크기부터 만들어 보고 한도를 넘으면 다음 작은 크기로 다시 만든다.
 */
object Signature {
    data class Pt(val x: Float, val y: Float)

    /** 만들어 볼 가장 긴 변 크기(픽셀), 큰 것부터. */
    val SIDES = listOf(640, 480, 360, 260, 180)
    const val PADDING = 6f

    class Fit(val width: Int, val height: Int, val strokes: List<List<Pt>>, val lineWidth: Float)

    /** 그림에 의미가 있는가(점 하나·아주 짧은 선만이면 false). */
    fun hasInk(strokes: List<List<Pt>>): Boolean {
        var len = 0f
        for (s in strokes) for (i in 1 until s.size) len += kotlin.math.hypot(s[i].x - s[i - 1].x, s[i].y - s[i - 1].y)
        return len >= 12f
    }

    /**
     * 모든 획을 감싸는 상자를 잘라, 가장 긴 변이 [maxSide]가 되게(커지지는 않고 줄이기만) 맞춘다. 가장자리에 [PADDING] 여백.
     * 획이 없으면 null. [baseLine]은 원래 화면에서의 선 굵기이며 같은 비율로 줄어든다(최소 2).
     */
    fun fit(strokes: List<List<Pt>>, maxSide: Int, baseLine: Float): Fit? {
        val pts = strokes.flatten()
        if (pts.isEmpty() || !hasInk(strokes)) return null
        val minX = pts.minOf { it.x }; val maxX = pts.maxOf { it.x }
        val minY = pts.minOf { it.y }; val maxY = pts.maxOf { it.y }
        val w = max(maxX - minX, 1f); val h = max(maxY - minY, 1f)
        val inner = max(maxSide - 2 * PADDING, 8f)
        val scale = min(1f, inner / max(w, h))
        val outW = (w * scale + 2 * PADDING).toInt().coerceAtLeast(8)
        val outH = (h * scale + 2 * PADDING).toInt().coerceAtLeast(8)
        val mapped = strokes.map { s -> s.map { Pt((it.x - minX) * scale + PADDING, (it.y - minY) * scale + PADDING) } }
        return Fit(outW, outH, mapped, max(baseLine * scale, 2f))
    }
}
