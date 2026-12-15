package app.linkbridge.core

/**
 * 배치 A 순수 규칙: 현실 오려 붙이기(15)·현실 색 뽑기(21)·실물 바로가기(26).
 * 화면·카메라·전송은 app 모듈에서 하고, 여기는 JVM 시험이 되는 계산만 둔다.
 */
object Cutout {
    data class Pt(val x: Float, val y: Float)
    class Result(val argb: IntArray, val width: Int, val height: Int)

    /** 윤곽 점이 이보다 적으면 면이 아니다. */
    const val MIN_POINTS = 8

    /** 짝수-홀수 규칙으로 (x,y)가 다각형 안인가. */
    fun inside(poly: List<Pt>, x: Float, y: Float): Boolean {
        var c = false
        var j = poly.size - 1
        for (i in poly.indices) {
            val a = poly[i]; val b = poly[j]
            if ((a.y > y) != (b.y > y) && x < (b.x - a.x) * (y - a.y) / (b.y - a.y) + a.x) c = !c
            j = i
        }
        return c
    }

    /** 윤곽(이미지 픽셀 좌표)을 따라 오린다: 안쪽 픽셀만 남기고 바깥은 완전 투명, 윤곽을 감싸는 상자로 잘라 낸다. 윤곽이 너무 짧거나 상자가 비면 null. */
    fun cut(argb: IntArray, w: Int, h: Int, outline: List<Pt>): Result? {
        if (w <= 0 || h <= 0 || argb.size < w * h || outline.size < MIN_POINTS) return null
        val x0 = outline.minOf { it.x }.toInt().coerceIn(0, w - 1)
        val x1 = outline.maxOf { it.x }.toInt().coerceIn(0, w - 1)
        val y0 = outline.minOf { it.y }.toInt().coerceIn(0, h - 1)
        val y1 = outline.maxOf { it.y }.toInt().coerceIn(0, h - 1)
        val cw = x1 - x0 + 1; val ch = y1 - y0 + 1
        if (cw < 4 || ch < 4) return null
        val out = IntArray(cw * ch)
        var kept = 0
        for (y in 0 until ch) for (x in 0 until cw) {
            if (inside(outline, x + x0 + 0.5f, y + y0 + 0.5f)) { out[y * cw + x] = argb[(y + y0) * w + (x + x0)] or (0xFF shl 24); kept++ }
        }
        return if (kept == 0) null else Result(out, cw, ch)
    }

    /** 긴 변이 [max] 이하가 되는 크기(비율 유지, 키우지 않음). */
    fun fitSize(w: Int, h: Int, max: Int): Pair<Int, Int> {
        val m = maxOf(w, h)
        if (m <= max) return w to h
        return maxOf(1, (w.toLong() * max / m).toInt()) to maxOf(1, (h.toLong() * max / m).toInt())
    }

    /** 화면 좌표 -> 이미지 좌표(이미지가 [boxW]x[boxH] 칸 안에 비율 유지로 가운데 맞춰 그려졌다고 본다). 이미지 밖이면 null. */
    fun toImage(sx: Float, sy: Float, boxW: Float, boxH: Float, imgW: Int, imgH: Int): Pt? {
        if (boxW <= 0f || boxH <= 0f || imgW <= 0 || imgH <= 0) return null
        val s = minOf(boxW / imgW, boxH / imgH)
        val dw = imgW * s; val dh = imgH * s
        val ox = (boxW - dw) / 2f; val oy = (boxH - dh) / 2f
        val ix = (sx - ox) / s; val iy = (sy - oy) / s
        if (ix < 0f || iy < 0f || ix > imgW || iy > imgH) return null
        return Pt(ix, iy)
    }
}

object ColorPick {
    data class Rgb(val r: Int, val g: Int, val b: Int) {
        fun hex(): String = "#%02X%02X%02X".format(r, g, b)
        fun rgbText(): String = "rgb($r, $g, $b)"
    }

    /** 중심 ([cx],[cy]) 둘레 반지름 [radius] 픽셀 정사각형의 평균 색(투명 픽셀은 제외). 영역이 이미지 밖이면 잘라 계산, 계산할 픽셀이 없으면 null. */
    fun average(argb: IntArray, w: Int, h: Int, cx: Int, cy: Int, radius: Int): Rgb? {
        if (w <= 0 || h <= 0 || argb.size < w * h || radius < 0) return null
        var r = 0L; var g = 0L; var b = 0L; var n = 0L
        for (y in (cy - radius).coerceAtLeast(0)..(cy + radius).coerceAtMost(h - 1)) {
            for (x in (cx - radius).coerceAtLeast(0)..(cx + radius).coerceAtMost(w - 1)) {
                val p = argb[y * w + x]
                if ((p ushr 24) == 0) continue
                r += (p shr 16) and 0xFF; g += (p shr 8) and 0xFF; b += p and 0xFF; n++
            }
        }
        if (n == 0L) return null
        return Rgb(((r + n / 2) / n).toInt(), ((g + n / 2) / n).toInt(), ((b + n / 2) / n).toInt())
    }

    private val names = listOf(
        "검정" to Rgb(0, 0, 0), "흰색" to Rgb(255, 255, 255), "회색" to Rgb(128, 128, 128), "빨강" to Rgb(220, 30, 30),
        "주황" to Rgb(255, 140, 0), "노랑" to Rgb(250, 220, 30), "연두" to Rgb(140, 210, 50), "초록" to Rgb(30, 150, 60),
        "하늘" to Rgb(110, 190, 240), "파랑" to Rgb(30, 70, 220), "남색" to Rgb(20, 30, 110), "보라" to Rgb(130, 50, 190),
        "분홍" to Rgb(250, 140, 190), "갈색" to Rgb(120, 75, 40), "베이지" to Rgb(225, 205, 170),
    )

    /** 가까운 색 이름(대략). 조명에 따라 크게 달라지므로 참고용이다. */
    fun nearestName(c: Rgb): String = names.minBy { (_, v) ->
        val dr = c.r - v.r; val dg = c.g - v.g; val db = c.b - v.b
        2 * dr * dr + 4 * dg * dg + 3 * db * db
    }.first
}

/** 실물 바로가기(26): QR에 등록한 물건 -> 동작. QR 글자가 등록 목록과 정확히 같을 때만 동작하고, 아니면 아무것도 하지 않는다. */
object ObjectShortcut {
    enum class Act(val wire: String, val label: String) { OPEN_URL("open", "노트북에서 주소 열기"), COPY_TEXT("copy", "노트북 클립보드에 글 넣기") }

    data class Item(val code: String, val label: String, val act: Act, val value: String)

    const val MAX_ITEMS = 30
    const val MAX_CODE = 500
    const val MAX_LABEL = 40

    /** 등록 검사. 문제가 있으면 쉬운 말 이유, 없으면 null. */
    fun check(code: String, label: String, act: Act, value: String): String? {
        if (code.isBlank() || code.length > MAX_CODE) return "QR 내용이 비었거나 너무 길어요."
        if (label.isBlank() || label.length > MAX_LABEL) return "이름을 1~$MAX_LABEL" + "자로 적어 주세요."
        return when (act) {
            Act.OPEN_URL -> if (!PageHandoff.validateUrl(value.trim()).ok) "열 수 있는 http(s) 주소가 아니에요." else null
            Act.COPY_TEXT -> if (!QuickMessages.validText(value)) "글이 비었거나 너무 길어요(${QuickMessages.MAX_TEXT}자까지)." else null
        }
    }

    /** 같은 QR은 하나로 합쳐(새것이 대체) 맨 앞에 둔다. 검사 실패나 30개 초과면 원래 목록 그대로 돌려준다. */
    fun add(list: List<Item>, item: Item): List<Item> {
        if (check(item.code, item.label, item.act, item.value) != null) return list
        val merged = listOf(item) + list.filter { it.code != item.code }
        return if (merged.size > MAX_ITEMS) list else merged
    }

    fun remove(list: List<Item>, code: String): List<Item> = list.filter { it.code != code }

    /** 스캔 결과가 등록된 것과 정확히 같으면 그 항목, 아니면 null(인식 실패·낯선 QR은 아무것도 열지 않는다). */
    fun match(list: List<Item>, scanned: String?): Item? = if (scanned == null) null else list.firstOrNull { it.code == scanned }

    fun encode(list: List<Item>): String = String(Json.Arr(list.map {
        Json.Obj(linkedMapOf("c" to Json.Str(it.code), "l" to Json.Str(it.label), "a" to Json.Str(it.act.wire), "v" to Json.Str(it.value)))
    }).toBytes(), Charsets.UTF_8)

    fun decode(text: String?): List<Item> {
        if (text.isNullOrBlank()) return emptyList()
        return runCatching {
            (Json.parse(text.toByteArray(Charsets.UTF_8)) as Json.Arr).items.mapNotNull { j ->
                val o = j as? Json.Obj ?: return@mapNotNull null
                val c = (o["c"] as? Json.Str)?.v ?: return@mapNotNull null
                val l = (o["l"] as? Json.Str)?.v ?: return@mapNotNull null
                val a = Act.entries.firstOrNull { it.wire == (o["a"] as? Json.Str)?.v } ?: return@mapNotNull null
                val v = (o["v"] as? Json.Str)?.v ?: return@mapNotNull null
                if (check(c, l, a, v) != null) null else Item(c, l, a, v)
            }.take(MAX_ITEMS)
        }.getOrDefault(emptyList())
    }
}
