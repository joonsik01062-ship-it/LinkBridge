package app.linkbridge.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 홀로그램 창(폰 화면에 노트북 창을 3D 카드로 펼쳐 던지기)과 지휘봉의 "가리킨 창 찾기"가 함께 쓰는 순수 계산. 화면·네트워크 없이 시험한다.
 *
 * 왜 마우스보다 나은가: 마우스·Alt+Tab 은 창을 하나씩 순서대로 넘기며 찾지만, 홀로그램은 모든 창을 한눈에 펼쳐 놓고
 * 위로 휙 던지면 앞으로, 아래로 던지면 최소화, 두 손가락을 벌리면 그 창만 확대해서 본다(작은 글씨 창을 책상 너머에서 읽기).
 */

/** 창 하나(위치는 가상 데스크톱 픽셀). */
data class WinBox(val id: String, val title: String, val exe: String, val minimized: Boolean, val l: Int, val t: Int, val r: Int, val b: Int) {
    val w: Int get() = r - l
    val h: Int get() = b - t
    val name: String get() = title.ifBlank { exe.ifBlank { "이름 없는 창" } }
}

object HoloModel {
    /** 위치를 아는 창만(옛 노트북은 위치를 안 보낸다 → 빈 목록). 목록 순서는 노트북이 준 그대로(앞쪽 창이 먼저)다. */
    fun boxes(reply: LayoutMessages.ListReply): List<WinBox> = reply.windows.mapNotNull { w ->
        val r = w.rect ?: return@mapNotNull null
        WinBox(w.id, w.title, w.exe, w.minimized, r[0], r[1], r[2], r[3])
    }

    /**
     * 정규화 점(0~10000)이 가리키는 창. 앞(목록 앞쪽)부터 보되 최소화된 창은 건너뛴다. 창이 없으면 null.
     * 노트북의 창 순서가 "앞에서 뒤"라는 가정은 윈도의 EnumWindows 순서에 기댄 것이라 실기기 확인 전이다.
     */
    fun hit(boxes: List<WinBox>, screen: List<Int>, nx: Int, ny: Int): WinBox? {
        if (screen.size != 4 || screen[2] <= screen[0] || screen[3] <= screen[1]) return null
        val px = screen[0] + (screen[2] - screen[0]) * nx.coerceIn(0, 10000) / 10000.0
        val py = screen[1] + (screen[3] - screen[1]) * ny.coerceIn(0, 10000) / 10000.0
        return boxes.firstOrNull { !it.minimized && px >= it.l && px < it.r && py >= it.t && py < it.b }
    }

    /** 창이 [screen] 안에서 차지하는 비율 사각형(0..1, 화면 밖은 잘림). 화면과 겹치지 않으면 null. */
    fun norm(screen: List<Int>, b: WinBox): FloatArray? {
        val sw = (screen[2] - screen[0]).toFloat(); val sh = (screen[3] - screen[1]).toFloat()
        if (sw <= 0f || sh <= 0f) return null
        val l = ((b.l - screen[0]) / sw).coerceIn(0f, 1f); val t = ((b.t - screen[1]) / sh).coerceIn(0f, 1f)
        val r = ((b.r - screen[0]) / sw).coerceIn(0f, 1f); val bt = ((b.b - screen[1]) / sh).coerceIn(0f, 1f)
        return if (r - l < 0.005f || bt - t < 0.005f) null else floatArrayOf(l, t, r, bt)
    }

    // ── 카드 배치(3D 느낌) ──
    /** 카드 한 장의 그림 변환. x·y 는 카드 폭·높이의 배수만큼 가운데에서 떨어진 정도, rotY 는 도, scale 은 배율, alpha 는 0..1. */
    data class CardXf(val x: Float, val y: Float, val rotY: Float, val scale: Float, val alpha: Float)

    /** 부채꼴(회전목마): [offset] = 카드 번호 − 가운데 위치(소수 가능). 가운데는 크고 정면, 옆은 안쪽으로 기울고 작고 흐려진다. */
    fun fan(offset: Float): CardXf {
        val a = abs(offset)
        val sign = if (offset < 0) -1f else 1f
        val x = sign * (a / (1f + 0.32f * a)) * 0.78f
        val rot = (-offset * 40f).coerceIn(-58f, 58f) // 오른쪽 카드는 왼쪽(가운데)을 향해 기운다
        val scale = 1f / (1f + 0.26f * a)
        val alpha = (1f - 0.24f * a).coerceIn(0.12f, 1f)
        return CardXf(x, 0f, rot, scale, alpha)
    }

    /** 겹쳐 보기: 모든 카드가 거의 같은 자리에 반투명 층으로 겹친다(깊이는 뒤로 갈수록 살짝 위·옆으로 밀리고 작아짐). 맨 앞 층만 진하다. */
    fun stack(offset: Float): CardXf {
        val a = abs(offset)
        val alpha = if (a < 0.5f) 0.92f - a * 0.5f else max(0.14f, 0.6f - 0.1f * (a - 0.5f) - 0.12f * min(a, 3f))
        return CardXf(offset * 0.05f, -a * 0.045f, offset * -4f, max(0.55f, 1f - 0.05f * a), alpha.coerceIn(0.1f, 0.95f))
    }

    /** 그리는 순서: 먼 카드(|offset| 큰 것)부터. 같으면 번호가 큰 쪽이 먼저. */
    fun drawOrder(count: Int, center: Float): List<Int> =
        (0 until count).sortedWith(compareByDescending<Int> { abs(it - center) }.thenByDescending { it })

    /** 손가락을 뗄 때 가운데로 멈출 카드: 위치 + 속도(카드/초)의 일부. */
    fun snap(pos: Float, velocityCardsPerSec: Float, count: Int): Int {
        if (count <= 0) return 0
        return (pos + (velocityCardsPerSec * 0.2f).coerceIn(-3f, 3f)).roundToInt().coerceIn(0, count - 1)
    }

    // ── 던지기 ──
    enum class Throw { UP, DOWN, NONE }

    /**
     * 손가락을 뗀 순간의 움직임이 "던지기"인가. [dy]·[dx] 는 누른 곳에서 뗀 곳까지(px), [vy]·[vx] 는 속도(px/초, 위로가 음수).
     * 세로가 가로보다 확실히 커야 하고(1.6배) 속도와 거리가 모두 문턱을 넘어야 한다. 천천히 끌어 놓은 것은 던지기가 아니다.
     */
    fun throwOf(dx: Float, dy: Float, vx: Float, vy: Float, minSpeedPx: Float, minDistPx: Float): Throw {
        if (abs(vy) < minSpeedPx || abs(dy) < minDistPx) return Throw.NONE
        if (abs(vy) < 1.6f * abs(vx) || abs(dy) < 1.2f * abs(dx)) return Throw.NONE
        if ((vy < 0f) != (dy < 0f)) return Throw.NONE // 속도와 이동 방향이 반대면 방향을 바꾼 것
        return if (vy < 0f) Throw.UP else Throw.DOWN
    }

    // ── 확대 스캔(그 창만 확대해 보기) ──
    /**
     * 화면 보기 영상(가로 [fw]·세로 [fh] 픽셀, [screen] 전체를 비춤)에서 창 [b] 만 보이게 잘라 낼 사각형 [왼, 위, 오른, 아래].
     * [viewAspect](보이는 칸의 가로/세로)에 맞게 짧은 쪽을 늘리고, 영상 밖으로 나가지 않게 민다. 창이 화면 밖이면 영상 전체.
     */
    fun zoomCrop(fw: Int, fh: Int, screen: List<Int>, b: WinBox, viewAspect: Float, margin: Float = 0.03f): IntArray {
        val n = norm(screen, b) ?: return intArrayOf(0, 0, fw, fh)
        var l = n[0] * fw; var t = n[1] * fh; var r = n[2] * fw; var bt = n[3] * fh
        val mx = (r - l) * margin; val my = (bt - t) * margin
        l -= mx; r += mx; t -= my; bt += my
        return fitAspect(fw, fh, l, t, r, bt, viewAspect)
    }

    /** 사각형을 가운데 기준으로 [aspect] 에 맞게 늘리고 영상 안으로 넣는다. 영상보다 크면 영상 전체(비율은 영상에 맞춰 줄임). */
    fun fitAspect(fw: Int, fh: Int, l0: Float, t0: Float, r0: Float, b0: Float, aspect: Float): IntArray {
        val asp = if (aspect <= 0f) fw.toFloat() / fh else aspect
        var w = max(8f, r0 - l0); var h = max(8f, b0 - t0)
        val cx = (l0 + r0) / 2f; val cy = (t0 + b0) / 2f
        if (w / h < asp) w = h * asp else h = w / asp
        val maxW = min(fw.toFloat(), fh * asp); val maxH = maxW / asp
        if (w > maxW) { w = maxW; h = maxH }
        if (h > maxH) { h = maxH; w = maxW }
        var l = cx - w / 2f; var t = cy - h / 2f
        l = l.coerceIn(0f, fw - w); t = t.coerceIn(0f, fh - h)
        return intArrayOf(l.roundToInt(), t.roundToInt(), (l + w).roundToInt().coerceAtMost(fw), (t + h).roundToInt().coerceAtMost(fh))
    }

    /** 두 손가락 확대: [factor] > 1 이면 더 가까이(잘라내는 영역이 작아짐). 초점 [fx]·[fy](영상 좌표)는 화면 위치가 안 변하게 유지한다. 비율은 그대로. */
    fun scaleCrop(c: IntArray, fw: Int, fh: Int, factor: Float, fx: Float, fy: Float, maxZoom: Float = 8f): IntArray {
        val w = (c[2] - c[0]).toFloat(); val h = (c[3] - c[1]).toFloat()
        val asp = w / h
        val minW = max(16f, fw / maxZoom)
        val nw = (w / factor.coerceIn(0.2f, 5f)).coerceIn(minW, min(fw.toFloat(), fh * asp))
        val nh = nw / asp
        // 초점이 자르는 영역 안의 같은 비율 위치에 머물게
        val rx = ((fx - c[0]) / w).coerceIn(0f, 1f); val ry = ((fy - c[1]) / h).coerceIn(0f, 1f)
        var l = fx - rx * nw; var t = fy - ry * nh
        l = l.coerceIn(0f, fw - nw); t = t.coerceIn(0f, fh - nh)
        return intArrayOf(l.roundToInt(), t.roundToInt(), (l + nw).roundToInt().coerceAtMost(fw), (t + nh).roundToInt().coerceAtMost(fh))
    }

    /** 손가락으로 끌어 초점 옮기기: 영상 좌표로 [dx]·[dy] 만큼 잘라내는 영역을 민다(영상 밖으로 못 나감). */
    fun panCrop(c: IntArray, fw: Int, fh: Int, dx: Float, dy: Float): IntArray {
        val w = c[2] - c[0]; val h = c[3] - c[1]
        val l = (c[0] + dx).coerceIn(0f, (fw - w).toFloat()); val t = (c[1] + dy).coerceIn(0f, (fh - h).toFloat())
        return intArrayOf(l.roundToInt(), t.roundToInt(), l.roundToInt() + w, t.roundToInt() + h)
    }

    // ── 모니터 보내기 ──
    /** 창 가운데가 놓인 모니터(작업 영역 기준). 어느 모니터에도 없으면 가장 가까운 것. */
    fun monitorOf(mons: List<LayoutMessages.Monitor>, b: WinBox): LayoutMessages.Monitor? {
        if (mons.isEmpty()) return null
        val cx = (b.l + b.r) / 2; val cy = (b.t + b.b) / 2
        mons.firstOrNull { cx >= it.x && cx < it.x + it.w && cy >= it.y && cy < it.y + it.h }?.let { return it }
        return mons.minByOrNull { abs(cx - (it.x + it.w / 2)) + abs(cy - (it.y + it.h / 2)) }
    }

    /**
     * [side] 쪽으로 보낼 모니터. 현재 모니터에서 그 방향에 있는 가장 가까운 모니터. [side] 가 null 이면 "다른 모니터"(둘뿐이면 그 다른 쪽, 셋 이상이면 가장 가까운 다른 모니터).
     * 갈 곳이 없으면 null(모니터가 하나뿐이거나 그쪽에 모니터가 없음).
     */
    fun monitorFor(mons: List<LayoutMessages.Monitor>, b: WinBox, side: AirSide?): LayoutMessages.Monitor? {
        val cur = monitorOf(mons, b) ?: return null
        val others = mons.filter { it.index != cur.index }
        if (others.isEmpty()) return null
        val cx = cur.x + cur.w / 2
        fun dist(m: LayoutMessages.Monitor) = abs((m.x + m.w / 2) - cx)
        return when (side) {
            AirSide.LEFT -> others.filter { it.x + it.w / 2 < cx }.minByOrNull { dist(it) }
            AirSide.RIGHT -> others.filter { it.x + it.w / 2 > cx }.minByOrNull { dist(it) }
            null -> others.minByOrNull { dist(it) }
        }
    }

    /** 창을 [side] 로 보낼 자리. 그쪽에 모니터가 있으면 거기 가득, 없으면(1대 포함) 지금 모니터의 왼쪽/오른쪽 절반([side] 가 없으면 가득). */
    fun placeFor(mons: List<LayoutMessages.Monitor>, b: WinBox, side: AirSide?): Pair<LayoutMessages.Monitor, Cell>? {
        val full = Cell(0, 0, 10000, 10000)
        monitorFor(mons, b, side)?.let { return it to full }
        val cur = monitorOf(mons, b) ?: mons.firstOrNull() ?: return null
        return cur to when (side) { AirSide.LEFT -> Cell(0, 0, 5000, 10000); AirSide.RIGHT -> Cell(5000, 0, 5000, 10000); null -> full }
    }

    /** 이 노트북이 창 위치를 알려 주는가(창 위치를 쓰는 기능의 가드). */
    fun hasRects(reply: LayoutMessages.ListReply?): Boolean = reply != null && reply.screen != null && reply.windows.any { it.rect != null }
}
