package app.linkbridge.ui

import app.linkbridge.core.Json
import app.linkbridge.core.ScreenMessages
import kotlin.math.max

/** 키 한 번(이름 + 수정 키). 이름·수정 키는 규격 2.7 의 것(`Escape`, `c`, `ctrl` …). */
data class KeySpec(val key: String, val mods: List<String> = emptyList()) {
    fun event(): Json.Obj = ScreenMessages.key(key, mods)
}

/**
 * 다이얼 항목. 화면 밖 일(전송)은 [DialMenuView.Host] 가 처리하고, 이 클래스는 "무엇을 할지"만 가진다.
 * [keepOpen] 이 true 이면 누른 뒤에도 링이 닫히지 않는다(옵션 토글).
 */
sealed class DialAction(val id: String, val label: () -> String, val desc: String, val keepOpen: Boolean = false) {
    /** 키 입력 묶음을 노트북에 보낸다. */
    class Keys(id: String, label: String, desc: String, val keys: List<KeySpec>) : DialAction(id, { label }, desc)

    /** 화면 안 기능을 켜고 끈다(또는 돌려 바꾼다). [checked] 가 true 면 켜진 모양으로 그린다. */
    class Toggle(id: String, label: () -> String, desc: String, val checked: () -> Boolean, val onToggle: () -> Unit, keepOpen: Boolean = true) :
        DialAction(id, label, desc, keepOpen)

    /** 한 번 실행하는 화면 안 기능(종료 등). */
    class Run(id: String, label: String, desc: String, val run: () -> Unit) : DialAction(id, { label }, desc)

    /** 다른 기능 화면으로 이동. [className] 은 전체 이름. 클래스가 없거나 노트북이 지원하지 않으면 [DialModel.resolve] 가 [Disabled] 로 바꾼다. */
    class Open(id: String, label: String, desc: String, val className: String) : DialAction(id, { label }, desc)

    /** 묶음(링 안쪽 단계). 누르면 링이 [children] 으로 바뀐다. [children] 은 누를 때마다 다시 불러 켜짐 상태에 맞는 목록을 받는다. */
    class Group(id: String, label: String, desc: String, val children: () -> List<DialAction>) : DialAction(id, { label }, desc, keepOpen = true)

    /** 지금은 못 쓰는 항목. 회색으로 보이고, 누르면 [reason](한 단어)과 설명을 알려 준다(조용히 사라지지 않는다). */
    class Disabled(id: String, label: String, desc: String, val reason: String) : DialAction(id, { label }, desc, keepOpen = true)
}

/** 다이얼 계산(그림·터치와 분리한 순수 계산이라 JVM 에서 시험한다). */
object DialModel {
    /** 읽어 주기(TalkBack)용 이름: 그림 문자와 줄바꿈을 뺀 글. */
    fun spokenName(label: String): String {
        val plain = StringBuilder()
        label.replace("·\n", "·").codePoints().forEach { c ->
            val type = Character.getType(c).toByte()
            if (type != Character.OTHER_SYMBOL && type != Character.NON_SPACING_MARK && type != Character.FORMAT) plain.appendCodePoint(c)
        }
        return plain.toString().split(' ', '\n').filter { it.isNotEmpty() }.joinToString(" ")
    }

    /** TalkBack 이 읽는 글: 이름이 먼저, 그다음 상태, 그다음 설명. */
    fun spoken(a: DialAction, on: Boolean): String {
        val name = spokenName(a.label())
        return when (a) {
            is DialAction.Toggle -> "$name, ${if (on) "켜짐" else "꺼짐"}. ${a.desc}"
            is DialAction.Disabled -> "$name, 지금은 쓸 수 없어요: ${a.reason}. ${a.desc}"
            is DialAction.Group -> "$name, 묶음. ${a.desc}. 누르면 안쪽 항목이 나와요"
            else -> "$name. ${a.desc}"
        }
    }

    /**
     * 링 칸에 그릴 글. 그림 한 줄 + 이름 두 줄까지(세 줄). 켜진 항목은 색을 못 가려도 알 수 있게 ✓ 를 붙이고,
     * 못 쓰는 항목은 그림 줄을 빼고 이유를 적는다.
     */
    fun tileText(a: DialAction, on: Boolean): String {
        val label = a.label()
        return when {
            a is DialAction.Disabled -> label.split("\n").takeLast(2).joinToString("\n") + "\n" + a.reason
            a is DialAction.Group -> "$label ›"
            on -> if (label.count { it == '\n' } < 2) "✓\n$label" else "✓ $label"
            else -> label
        }
    }

    /** 한 단계의 최대 칸 수. */
    const val SLOTS = 9
    /** 한눈에 보이는 칸 수(사용자가 정함). 이보다 많으면 다이얼을 돌려서 본다. */
    const val VISIBLE = 6
    /** 이웃한 칸 사이의 각도(°). 여섯 칸이 반원(180°)을 채운다. */
    const val STEP_DEG = 180f / (VISIBLE - 1)

    /** 처음 위치: 0 번 칸이 맨 위에 온다(위치 = 한가운데 높이에 놓인 칸 번호, 소수 가능). */
    fun home(count: Int): Float = (minOf(count, VISIBLE) - 1) / 2f

    /** 돌릴 수 있는가. 다 보이는 5·6칸도 돌아가지만, 몇 칸 안 되면 그대로 둔다. */
    fun rotates(count: Int): Boolean = count >= VISIBLE - 1

    /** 돌려야만 보이는 칸이 있는가(이때 [돌리기]를 보여 준다). */
    fun hasHidden(count: Int): Boolean = count > VISIBLE

    /** 칸 [index] 의 각도(°). 0=화면 안쪽 한가운데, −90=맨 위, +90=맨 아래. 돌리면 끝없이 이어진다. 적으면 가운데에 모인다. */
    fun angle(index: Int, count: Int, offset: Float): Float {
        if (!rotates(count)) return (index - home(count)) * STEP_DEG
        var k = (index - offset) % count
        if (k > count / 2f) k -= count else if (k < -count / 2f) k += count
        return k * STEP_DEG
    }

    /** 양 끝을 넘어가는 칸은 흐려지다가 사라지고, 반대쪽에서 다시 나온다. */
    fun alphaAt(angle: Float, count: Int): Float = (1f - (kotlin.math.abs(angle) / STEP_DEG - home(count)) / 0.5f).coerceIn(0f, 1f)

    /** 손가락이 링 위에서 [deltaDeg] 만큼 움직였을 때의 새 위치. 칸이 손가락을 따라온다. */
    fun dragged(offset: Float, deltaDeg: Float, count: Int): Float = wrap(offset - shortDeg(deltaDeg) / STEP_DEG, count)

    fun wrap(offset: Float, count: Int): Float = if (count <= 0) 0f else ((offset % count) + count) % count

    /** 놓았을 때 멈출 칸. 세게 밀면 [perSec](초당 칸)만큼 더 가되 네 칸을 넘지 않는다. */
    fun snap(offset: Float, perSec: Float, count: Int): Float =
        kotlin.math.round(offset + (perSec * 0.25f).coerceIn(-4f, 4f) - home(count)) + home(count)

    private fun shortDeg(d: Float): Float { var x = d % 360f; if (x > 180f) x -= 360f else if (x < -180f) x += 360f; return x }

    /**
     * 동그라미 칸(지름 [diameter]) 안에 줄들이 잘리지 않고 들어가는 가장 큰 글자 크기. [ems] 는 글자 크기 1 일 때의 줄 너비들.
     * 위·아래 줄은 동그라미가 좁아지는 만큼 덜 넓게 쓸 수 있다.
     */
    fun fitText(ems: List<Float>, diameter: Float, min: Float, max: Float, lineHeight: Float = 1.2f): Float {
        val r = diameter * 0.47
        var size = max
        while (size > min) {
            val top = ems.size * lineHeight * size / 2
            val ok = ems.withIndex().all { (i, em) ->
                val y = kotlin.math.max(kotlin.math.abs(-top + i * lineHeight * size), kotlin.math.abs(-top + (i + 1) * lineHeight * size)) - 0.15 * size
                y < r && em * size <= 2 * kotlin.math.sqrt(r * r - y * y)
            }
            if (ok) return size
            size -= 0.5f
        }
        return min
    }

    /**
     * 화면 옆에 붙은 반원 다이얼의 배치(px). [cx]·[cy] 는 가장자리의 [닫기]/[뒤로] 단추, [radius] 는 칸 중심까지의 거리, [item] 은 칸 지름,
     * [center] 는 가운데 단추 지름. [rightSide] 면 좌우를 뒤집는다(왼손 모드).
     */
    data class RingLayout(val cx: Float, val cy: Float, val radius: Float, val item: Float, val center: Float, val rightSide: Boolean) {
        /** [count] 개 중 [index] 번째의 중심. [offset] 은 다이얼을 돌린 위치. */
        fun slot(index: Int, count: Int, offset: Float = home(count)): Pair<Float, Float> {
            val a = Math.toRadians(angle(index, count, offset).toDouble())
            val dx = (radius * kotlin.math.cos(a)).toFloat()
            return (if (rightSide) cx - dx else cx + dx) to (cy + radius * kotlin.math.sin(a)).toFloat()
        }

        /** 손가락 위치의 각도(°). 왼손 모드에서도 아래로 갈수록 커진다. */
        fun fingerAngle(x: Float, y: Float): Float =
            Math.toDegrees(kotlin.math.atan2((y - cy).toDouble(), (if (rightSide) cx - x else x - cx).toDouble())).toFloat()

        /** 링 띠 바깥 끝까지의 거리. 이 밖을 누르면 닫는다. */
        val outer: Float get() = radius + item / 2f
    }

    /**
     * 화면([w]×[h]px, 안쪽 여백 [left]·[top]·[right]·[bottom])의 옆 가장자리에 반원 다이얼이 들어가는 배치. 화면 반대쪽은 가리지 않는다.
     * 칸 지름은 48dp(손가락 크기) 이상 80dp 이하에서 화면이 허락하는 만큼 크게 한다. [density] 는 dp→px.
     */
    fun ringLayout(w: Int, h: Int, density: Float, rightSide: Boolean = false, left: Float = 0f, top: Float = 0f, right: Float = 0f, bottom: Float = 0f): RingLayout {
        val margin = 8f * density
        val center = 60f * density
        val gap = 6f * density
        val edge = 2f * density
        val k = (1.0 / (2.0 * kotlin.math.sin(Math.toRadians(STEP_DEG / 2.0)))).toFloat() // 반지름 = (item + gap) * k
        val byHeight = (h - top - bottom - 2 * margin - 2 * k * gap) / (2 * k + 1f)
        // 링이 화면 절반을 넘지 않게(가장자리까지의 거리는 칸과 가운데 단추 중 큰 쪽이 정한다)
        val byWidth = minOf((w / 2f - edge - k * gap) / (k + 1f), (w / 2f - margin - center / 2f - k * gap) / (k + 0.5f))
        val item = minOf(byHeight, byWidth).coerceIn(48f * density, 80f * density)
        val radius = (item + gap) * k
        val half = radius + item / 2f
        val lo = top + margin + half
        val cy = (h / 2f).coerceIn(lo, max(lo, h - bottom - margin - half))
        val fromEdge = max(margin + center / 2f, edge + item / 2f)
        val cx = if (rightSide) w - right - fromEdge else left + fromEdge
        return RingLayout(cx, cy, radius, item, center, rightSide)
    }

    /**
     * 노트북이 받지 않는 키 조합(desktop/src-tauri/src/screen.rs `key_blocked` 와 같은 규칙): Win/Meta, Ctrl+Alt, Ctrl+Esc, Alt+F4, Alt+Tab.
     * 이런 항목을 눌러도 아무 일이 없으므로 다이얼에 넣지 않는다.
     */
    fun keyBlocked(spec: KeySpec): Boolean {
        val m = spec.mods
        if ("meta" in m || spec.key == "Meta") return true
        val ctrl = "ctrl" in m; val alt = "alt" in m
        if (ctrl && alt) return true
        if (ctrl && spec.key == "Escape") return true
        return alt && (spec.key == "F4" || spec.key == "Tab")
    }

    /**
     * 보여 줄 항목만 거른다: 막힌 키 조합은 뺀다. 다른 화면으로 가는 항목은 [openAvailable] 이 true 일 때만, 센서가 필요한 항목은 [id] 가 [needsGyro] 이고 [hasGyro] 가 false 면 뺀다.
     */
    fun filter(all: List<DialAction>, openAvailable: (String) -> Boolean, hasGyro: Boolean, needsGyro: Set<String> = setOf(ID_AIR)): List<DialAction> = all.filter { a ->
        when (a) {
            is DialAction.Keys -> a.keys.none { keyBlocked(it) }
            is DialAction.Open -> openAvailable(a.className)
            else -> a.id !in needsGyro || hasGyro
        }
    }

    /** 링 항목 색: 같은 큰 기능끼리 같은 색(파랑=화면·창, 갈색=글자, 남색=마우스, 보라=미래, 청록=소리, 빨강=지금 진행 중인 것 끝내기·허용). [id] 는 1단계 칸(안쪽 항목은 그 큰 기능). */
    fun kindColor(id: String): Int = when (id) {
        "g_window" -> 0xF01565C0.toInt()
        "g_keys" -> 0xF08D4E1F.toInt()
        "g_mouse", "scroll", "touchpad" -> 0xF0283593.toInt()
        "g_fut", "future" -> 0xF06A1B9A.toInt()
        "g_sound", "ft_voice" -> 0xF000695C.toInt()
        else -> 0xF0B71C1C.toInt()
    }

    /** [ids] 를 따라 큰 묶음에서 작은 묶음으로 내려간다. 없어진 묶음을 만나면 거기서 멈춘다. */
    fun walk(root: List<DialAction>, ids: List<String>): List<DialAction.Group> {
        val out = ArrayList<DialAction.Group>()
        var level = root
        for (id in ids) {
            val g = level.firstOrNull { it.id == id } as? DialAction.Group ?: break
            out += g; level = g.children()
        }
        return out
    }

    /** 묶음 [id] 까지 가는 길(큰 묶음부터). 없으면 빈 목록. */
    fun pathTo(root: List<DialAction>, id: String): List<String> {
        for (g in root.filterIsInstance<DialAction.Group>()) {
            if (g.id == id) return listOf(id)
            val rest = pathTo(g.children(), id)
            if (rest.isNotEmpty()) return listOf(g.id) + rest
        }
        return emptyList()
    }

    const val ID_AIR = "air"

    /** 한 단어 이유(회색 항목에 붙는다). */
    const val WHY_UNSUPPORTED = "미지원"
    const val WHY_WINDOWS_ONLY = "윈도전용"
    const val WHY_NO_SENSOR = "센서없음"
    const val WHY_NOT_ALLOWED = "허용필요"
    const val WHY_NO_LINK = "연결필요"

    /** [resolve] 가 항목을 판정할 때 쓰는 환경. [openReason] 은 이동 항목을 못 쓸 때의 한 단어 이유(쓸 수 있으면 null). */
    class Env(val openReason: (String) -> String?, val hasGyro: Boolean, val needsGyro: Set<String> = setOf(ID_AIR))

    /**
     * 링에 올릴 항목 확정: 막힌 키 조합은 뺀다(노트북이 받지 않는다). 그 밖에 못 쓰는 항목(노트북 미지원·센서 없음)은 빼지 않고 [DialAction.Disabled] 로 바꿔
     * 회색으로 보이게 한다. 묶음은 안쪽도 같은 규칙으로 걸러 다시 부를 때마다 최신으로 만들고, 안쪽이 비면 묶음 자체를 뺀다.
     */
    fun resolve(all: List<DialAction>, env: Env): List<DialAction> = all.mapNotNull { a ->
        when (a) {
            is DialAction.Keys -> if (a.keys.any { keyBlocked(it) }) null else a
            is DialAction.Open -> env.openReason(a.className)?.let { DialAction.Disabled(a.id, a.label(), a.desc, it) } ?: a
            is DialAction.Group -> if (resolve(a.children(), env).isEmpty()) null else DialAction.Group(a.id, a.label(), a.desc) { resolve(a.children(), env) }
            is DialAction.Disabled -> a
            else -> if (a.id in env.needsGyro && !env.hasGyro) DialAction.Disabled(a.id, a.label(), a.desc, WHY_NO_SENSOR) else a
        }
    }

    /** 링 항목 아이디 전체(묶음 안 포함, 중복 점검용). */
    fun allIds(list: List<DialAction>): List<String> = list.flatMap { a -> listOf(a.id) + if (a is DialAction.Group) allIds(a.children()) else emptyList() }

    /** 묶음 안의 말단(실제로 실행되는) 항목 수. */
    fun leafCount(list: List<DialAction>): Int = list.sumOf { a -> if (a is DialAction.Group) leafCount(a.children()) else 1 }


    /** 눌러도 링 안에서 끝나는 일회성 동작(키 보내기·커서 가운데·기울기 맞추기·넘기기 허용/거절): '동작 후 링 유지'를 켜면 닫지 않는다. 화면을 가리는 안내·이동·종료는 해당 없음. */
    fun keepableByPref(a: DialAction): Boolean = a is DialAction.Keys || a.id in KEEPABLE_RUN

    private val KEEPABLE_RUN = setOf("center", "ft_cal", "uni_yes", "uni_no")

    /** 즐겨찾기를 앞으로 보낸다(그 밖의 순서는 그대로). 묶음 안에서만 쓴다(1단계의 자리는 늘 같다). */
    fun orderFavorites(list: List<DialAction>, favs: Set<String>): List<DialAction> {
        if (favs.isEmpty()) return list
        return list.filter { it.id in favs } + list.filter { it.id !in favs }
    }

    /** 즐겨찾기 켜고 끄기. */
    fun toggleFav(favs: Set<String>, id: String): Set<String> = if (id in favs) favs - id else favs + id

    /**
     * 손가락을 뗐을 때 "링 밖을 눌렀다"로 보고 닫을지: 거의 안 움직인 탭([movedPx] ≤ 2×[slopPx])이고 링 안([onBand])이 아닐 때만.
     * (끌었다 떼거나 링의 빈틈을 눌렀다고 닫히지 않는다.)
     */
    fun tapOutsideCloses(movedPx: Float, slopPx: Float, onBand: Boolean): Boolean = movedPx <= slopPx * 2f && !onBand

}

/** 공중 마우스: 각속도(rad/s) → 화면 픽셀 이동. 폰을 화면이 위로 가게 들고 리모컨처럼 노트북을 가리킨다고 본다. */
object AirMouseMath {
    const val DEAD_ZONE = 0.04f // rad/s 보다 작은 회전은 손 떨림으로 보고 0
    const val PX_PER_RAD = 650f

    fun dead(v: Float): Float = if (kotlin.math.abs(v) < DEAD_ZONE) 0f else v - Math.copySign(DEAD_ZONE, v)

    /**
     * 자이로 값(gx, gy, gz: 장치 축 기준 rad/s)과 화면 회전(0,1,2,3 = ROTATION_0/90/180/270), 시간(초), 속도 배율 → (dx, dy) 픽셀(소수).
     * 가로 움직임 = 화면 수직축(z) 회전: 오른쪽으로 돌리면 z 는 음수이므로 부호를 뒤집는다.
     * 세로 움직임 = 화면 오른쪽 축 회전: 위로 들면 양수이므로 뒤집는다. 가로 모드에서는 화면 오른쪽 축이 장치 y(90°)·−y(270°)·−x(180°) 이다.
     * [invertY] 는 위아래만 뒤집는다(가로 방향이 실기기에서 확인되지 않아 설정으로 둔다).
     */
    fun delta(gx: Float, gy: Float, gz: Float, rotation: Int, dtSec: Float, gain: Float, invertY: Boolean = false): Pair<Float, Float> {
        if (dtSec <= 0f || dtSec > 0.5f) return 0f to 0f
        val pitch = when (rotation) { 1 -> gy; 2 -> -gx; 3 -> -gy; else -> gx }
        val dx = -dead(gz) * dtSec * PX_PER_RAD * gain
        val dy = -dead(pitch) * dtSec * PX_PER_RAD * gain * (if (invertY) -1f else 1f)
        return dx to dy
    }
}
