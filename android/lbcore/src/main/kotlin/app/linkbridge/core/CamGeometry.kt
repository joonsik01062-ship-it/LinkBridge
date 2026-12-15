package app.linkbridge.core

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** 카메라 기능들의 순수 도우미: 미리보기 좌표 변환, 글자 선택, 마스크 정리, 임베딩 비교. JVM 시험으로 확인한다. */

/** PreviewView(FILL_CENTER: 가운데 맞춰 꽉 채우고 넘치는 부분 잘림)에 영상 좌표를 올릴 때의 변환. 거울(전면 카메라 미리보기)이면 x 를 뒤집는다. */
object FillCenter {
    class Map(val scale: Float, val offX: Float, val offY: Float, val imgW: Float, val mirror: Boolean) {
        fun x(ix: Float): Float { val v = if (mirror) imgW - ix else ix; return v * scale + offX }
        fun y(iy: Float): Float = iy * scale + offY
        /** 화면 → 영상 좌표 */
        fun ix(sx: Float): Float { val v = (sx - offX) / scale; return if (mirror) imgW - v else v }
        fun iy(sy: Float): Float = (sy - offY) / scale
    }
    fun map(imgW: Int, imgH: Int, viewW: Float, viewH: Float, mirror: Boolean, fit: Boolean = false): Map? {
        if (imgW <= 0 || imgH <= 0 || viewW <= 0f || viewH <= 0f) return null
        val s = if (fit) min(viewW / imgW, viewH / imgH) else max(viewW / imgW, viewH / imgH)
        return Map(s, (viewW - imgW * s) / 2f, (viewH - imgH * s) / 2f, imgW.toFloat(), mirror)
    }
}

/** 현실 복붙: 인식된 글자 상자(영상 좌표)와 손가락 궤적으로 단어를 고르고 이어 붙인다. */
object TextSelect {
    data class Box(val id: Int, val line: Int, val text: String, val l: Float, val t: Float, val r: Float, val b: Float)

    /** 점 (x,y) 의 [pad] 안에 상자가 있는가. */
    private fun near(b: Box, x: Float, y: Float, pad: Float) = x >= b.l - pad && x <= b.r + pad && y >= b.t - pad && y <= b.b + pad

    /** 궤적(점들, 사이를 촘촘히 채워서 검사)이 지나간 상자 id. 반경 [pad] 만큼 여유. */
    fun hit(boxes: List<Box>, path: List<Pair<Float, Float>>, pad: Float): Set<Int> {
        val out = LinkedHashSet<Int>()
        if (path.isEmpty()) return out
        fun test(x: Float, y: Float) { for (b in boxes) if (near(b, x, y, pad)) out += b.id }
        test(path[0].first, path[0].second)
        for (i in 1 until path.size) {
            val (x0, y0) = path[i - 1]; val (x1, y1) = path[i]
            val steps = max(1, (hypot(x1 - x0, y1 - y0) / max(1f, pad / 2f)).toInt())
            for (s in 1..steps) { val f = s.toFloat() / steps; test(x0 + (x1 - x0) * f, y0 + (y1 - y0) * f) }
        }
        return out
    }

    /** 선택한 상자를 읽는 순서(줄 → 왼쪽부터)로 이어 붙인다: 같은 줄은 공백, 줄이 바뀌면 줄바꿈. */
    fun join(boxes: List<Box>, ids: Set<Int>): String {
        val sel = boxes.filter { it.id in ids }.sortedWith(compareBy({ it.line }, { it.l }))
        val sb = StringBuilder()
        var line = Int.MIN_VALUE
        for (b in sel) {
            if (line != Int.MIN_VALUE) sb.append(if (b.line == line) " " else "\n")
            sb.append(b.text); line = b.line
        }
        return sb.toString()
    }

    /** 단어 단위 선택을 줄 단위로 넓힌다(줄에서 하나라도 골랐으면 그 줄 전체). */
    fun expandToLines(boxes: List<Box>, ids: Set<Int>): Set<Int> {
        val lines = boxes.filter { it.id in ids }.map { it.line }.toSet()
        return boxes.filter { it.line in lines }.map { it.id }.toSet()
    }
}

/** 분할 마스크(0 = 배경, 그 밖 = 앞) 정리. */
object MaskTools {
    /** 가장 큰 덩어리(4방향 연결)만 남긴다. 앞쪽 픽셀이 없으면 null. */
    fun largestComponent(mask: BooleanArray, w: Int, h: Int): BooleanArray? {
        if (w <= 0 || h <= 0 || mask.size < w * h) return null
        val label = IntArray(w * h)
        var best = 0; var bestSize = 0; var next = 0
        val stack = IntArray(w * h)
        for (s in 0 until w * h) {
            if (!mask[s] || label[s] != 0) continue
            next++
            var sp = 0; stack[sp++] = s; label[s] = next
            var size = 0
            while (sp > 0) {
                val p = stack[--sp]; size++
                val x = p % w; val y = p / w
                if (x > 0 && mask[p - 1] && label[p - 1] == 0) { label[p - 1] = next; stack[sp++] = p - 1 }
                if (x < w - 1 && mask[p + 1] && label[p + 1] == 0) { label[p + 1] = next; stack[sp++] = p + 1 }
                if (y > 0 && mask[p - w] && label[p - w] == 0) { label[p - w] = next; stack[sp++] = p - w }
                if (y < h - 1 && mask[p + w] && label[p + w] == 0) { label[p + w] = next; stack[sp++] = p + w }
            }
            if (size > bestSize) { bestSize = size; best = next }
        }
        if (best == 0) return null
        return BooleanArray(w * h) { label[it] == best }
    }

    /** 마스크(작은 크기)를 ARGB 이미지 크기로 늘려 적용: 배경은 투명, 앞은 원본 색. 앞 영역의 상자로 잘라낸다. 앞이 비면 null. */
    fun apply(argb: IntArray, w: Int, h: Int, mask: BooleanArray, mw: Int, mh: Int): Cutout.Result? {
        if (w <= 0 || h <= 0 || argb.size < w * h || mask.size < mw * mh || mw <= 0 || mh <= 0) return null
        var x0 = w; var y0 = h; var x1 = -1; var y1 = -1
        val keep = BooleanArray(w * h)
        for (y in 0 until h) {
            val my = min(mh - 1, y * mh / h)
            for (x in 0 until w) {
                if (mask[my * mw + min(mw - 1, x * mw / w)]) { keep[y * w + x] = true; if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y }
            }
        }
        if (x1 < 0) return null
        val cw = x1 - x0 + 1; val ch = y1 - y0 + 1
        if (cw < 4 || ch < 4) return null
        val out = IntArray(cw * ch)
        for (y in 0 until ch) for (x in 0 until cw) { val i = (y + y0) * w + x + x0; if (keep[i]) out[y * cw + x] = argb[i] or (0xFF shl 24) }
        return Cutout.Result(out, cw, ch)
    }
}

/** 실물 인식(26): 임베딩 코사인 유사도 + 문턱 + 2등과의 간격. 애매하면 아무것도 하지 않는다. */
object EmbedMatch {
    const val THRESHOLD = 0.80f   // 이보다 낮으면 "등록된 물건이 아님"
    const val MARGIN = 0.05f      // 1등과 2등(다른 물건)의 차가 이보다 작으면 "헷갈림"

    fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.isEmpty() || a.size != b.size) return 0f
        var d = 0.0; var na = 0.0; var nb = 0.0
        for (i in a.indices) { d += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i] }
        if (na == 0.0 || nb == 0.0) return 0f
        return (d / (sqrt(na) * sqrt(nb))).toFloat()
    }

    sealed class Result {
        data class Match(val key: String, val score: Float) : Result()
        data class Ambiguous(val a: String, val b: String, val scoreA: Float, val scoreB: Float) : Result()
        data class None(val best: Float) : Result()
    }

    /** [refs]: 물건 키 → 그 물건의 등록 사진 임베딩들(여러 장 가능, 물건별 최고 점수를 쓴다). */
    fun match(query: FloatArray, refs: Map<String, List<FloatArray>>, threshold: Float = THRESHOLD, margin: Float = MARGIN): Result {
        val scores = refs.mapValues { (_, l) -> l.maxOfOrNull { cosine(query, it) } ?: 0f }.entries.sortedByDescending { it.value }
        if (scores.isEmpty()) return Result.None(0f)
        val top = scores[0]
        if (top.value < threshold) return Result.None(top.value)
        if (scores.size > 1 && top.value - scores[1].value < margin) return Result.Ambiguous(top.key, scores[1].key, top.value, scores[1].value)
        return Result.Match(top.key, top.value)
    }

    fun encode(v: FloatArray): String = java.util.Base64.getEncoder().encodeToString(java.nio.ByteBuffer.allocate(v.size * 4).also { b -> v.forEach { b.putFloat(it) } }.array())
    fun decode(s: String): FloatArray? = runCatching {
        val b = java.nio.ByteBuffer.wrap(java.util.Base64.getDecoder().decode(s)); FloatArray(b.remaining() / 4) { b.getFloat() }
    }.getOrNull()
}
