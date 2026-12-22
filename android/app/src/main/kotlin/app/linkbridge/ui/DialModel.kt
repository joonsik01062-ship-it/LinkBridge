package app.linkbridge.ui

import app.linkbridge.core.Json
import app.linkbridge.core.ScreenMessages
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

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

    /** 묶음(링 2단계). 누르면 링이 [children] 으로 바뀐다. [children] 은 누를 때마다 다시 불러 켜짐 상태에 맞는 목록을 받는다. */
    class Group(id: String, label: String, desc: String, val children: () -> List<DialAction>) : DialAction(id, { label }, desc, keepOpen = true)

    /** 지금은 못 쓰는 항목. 회색으로 보이고, 누르면 [reason](한 단어)과 설명을 알려 준다(조용히 사라지지 않는다). */
    class Disabled(id: String, label: String, desc: String, val reason: String) : DialAction(id, { label }, desc, keepOpen = true)

    /** 묶음에서 위(첫 단계)로 돌아가는 항목. 링이 직접 처리한다. */
    class Back : DialAction("back", { "‹\n위로" }, "위 단계로 돌아가기", keepOpen = true)
}

/** 다이얼 계산(그림·터치와 분리한 순수 계산이라 JVM 에서 시험한다). 각도는 도(°), 화면 좌표 기준(오른쪽 0°, 아래쪽 +90°). */
object DialModel {
    /** 링에 보이는 호의 펼침(°): 가운데를 0°로 위아래 반쪽씩. */
    const val SPAN_DEG = 150f
    const val MAX_VISIBLE = 6

    /** 링 위 각도(가운데 0°)를 화면 각도로. 기능 버튼이 오른쪽이면 좌우를 거울로 뒤집는다(0° → 180°, 위·아래는 그대로). */
    fun screenAngle(ringAngle: Float, rightSide: Boolean): Float = if (rightSide) norm180(180f - ringAngle) else ringAngle

    /** 기능 버튼의 가운데 x 좌표: 왼쪽이면 [edgePx] 안쪽, 오른쪽이면 오른쪽 끝에서 [edgePx] 안쪽. */
    fun fabCenterX(viewW: Int, rightSide: Boolean, edgePx: Float): Float = if (rightSide) viewW - edgePx else edgePx

    /** 각도를 (-180, 180] 로. */
    fun norm180(a: Float): Float {
        var r = a % 360f
        if (r > 180f) r -= 360f
        if (r <= -180f) r += 360f
        return r
    }

    /** 손가락이 중심 주위를 돈 각도 변화(°). 경계(±180°)를 넘어도 짧은 쪽으로. */
    fun deltaDeg(prev: Float, cur: Float): Float = norm180(cur - prev)

    /** 점 (x, y) 의 중심 (cx, cy) 기준 각도(°). */
    fun angleDeg(x: Float, y: Float, cx: Float, cy: Float): Float = (Math.toDegrees(kotlin.math.atan2((y - cy).toDouble(), (x - cx).toDouble()))).toFloat()

    /**
     * 항목 사이 각도(°). 지름 [itemPx] + 틈 [gapPx] 만큼 겹치지 않으려면 필요한 각도와 `SPAN/(MAX-1)` 중 큰 쪽.
     * 반지름이 너무 작아 어떤 각도로도 안 겹칠 수 없으면 90°.
     */
    fun stepDeg(radiusPx: Float, itemPx: Float, gapPx: Float): Float {
        val half = (itemPx + gapPx) / (2f * radiusPx)
        val need = if (half >= 1f) 90f else (2.0 * asin(half.toDouble()) * 180.0 / PI).toFloat()
        return max(need, SPAN_DEG / (MAX_VISIBLE - 1))
    }

    /** 한 번에 보이는 개수(최대 [MAX_VISIBLE]). */
    fun visibleCount(total: Int, stepDeg: Float): Int = min(total, min(MAX_VISIBLE, floor(SPAN_DEG / stepDeg).toInt() + 1)).coerceAtLeast(0)

    /**
     * 항목 [index] 의 링 위 각도(°, 가운데 0°). [offset] 은 "맨 위(−) 쪽에 오는 항목 번호"(소수 가능).
     * 항목이 [total] 개로 돌아 이어지므로 결과는 `[-total*step/2, total*step/2)` 로 접어 넣는다.
     * [offset] 이 정수 k 이면 항목 k 는 첫 슬롯(−SPAN/2)에 놓인다.
     */
    fun itemAngle(index: Int, offset: Float, total: Int, stepDeg: Float, visible: Int): Float {
        // 전부 한 번에 보이면 돌지 않고 가운데에 모아 둔다.
        if (total <= visible) return (index - (total - 1) / 2f) * stepDeg
        val first = -(visible - 1) * stepDeg / 2f
        val ring = total * stepDeg
        var a = first + (index - offset) * stepDeg
        // 가운데 0° 를 기준으로 [-ring/2, ring/2) 로 접는다.
        a %= ring
        if (a >= ring / 2f) a -= ring
        if (a < -ring / 2f) a += ring
        return a
    }

    /** 이 각도의 항목이 보이는가(호 안). 가장자리 반 칸은 흐리게 보이므로 반 칸 여유를 둔다. */
    fun isVisible(angle: Float, stepDeg: Float): Boolean = kotlin.math.abs(angle) <= SPAN_DEG / 2f + stepDeg / 2f

    /** 가장자리로 갈수록 흐려지는 투명도(0..1). */
    fun alphaFor(angle: Float, stepDeg: Float): Float {
        val edge = SPAN_DEG / 2f
        val a = kotlin.math.abs(angle)
        if (a <= edge) return 1f
        return (1f - (a - edge) / (stepDeg / 2f)).coerceIn(0f, 1f)
    }

    /** 손가락 각도 변화 [deltaDeg] 만큼 링을 돌렸을 때의 새 offset(손가락 방향으로 항목이 따라온다). */
    fun offsetAfterDrag(offset: Float, deltaDeg: Float, stepDeg: Float): Float = offset - deltaDeg / stepDeg

    /** offset 을 [0, total) 로. */
    fun wrapOffset(offset: Float, total: Int): Float {
        if (total <= 0) return 0f
        var o = offset % total
        if (o < 0) o += total
        return o
    }

    /** 손을 뗄 때 멈출 곳: 속도(항목/초)를 조금 반영해 가장 가까운 정수 칸. */
    fun snapTarget(offset: Float, velocityItemsPerSec: Float): Int = (offset + (velocityItemsPerSec * 0.25f).coerceIn(-4f, 4f)).roundToInt()

    /** 보이게 할 반지름(px): 위·아래·오른쪽이 화면 밖으로 안 잘리게 맞춘 값, 너무 작으면 null(링을 못 그림). */
    fun ringRadius(viewW: Int, viewH: Int, centerX: Float, itemPx: Float, marginPx: Float, maxPx: Float, minPx: Float): Float? {
        val vertical = viewH / 2f - itemPx / 2f - marginPx
        val horizontal = viewW - centerX - itemPx / 2f - marginPx
        // 호는 위·아래로 SPAN/2 까지만 퍼지므로 세로 제약은 sin 만큼 느슨하지만, 가장자리 항목 크기까지 고려해 보수적으로 둔다.
        val half = Math.toRadians((SPAN_DEG / 2f).toDouble())
        val r = min(maxPx, min(horizontal, (vertical / kotlin.math.sin(half)).toFloat()))
        return if (r < minPx) null else r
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
            is DialAction.Disabled, is DialAction.Back -> a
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

    /** 즐겨찾기를 앞으로 보낸다(안 겹치는 순서는 그대로). 묶음 안의 [위로] 는 늘 맨 앞. */
    fun orderFavorites(list: List<DialAction>, favs: Set<String>): List<DialAction> {
        if (favs.isEmpty()) return list
        val back = list.filter { it is DialAction.Back }
        val rest = list.filter { it !is DialAction.Back }
        return back + rest.filter { it.id in favs } + rest.filter { it.id !in favs }
    }

    /** 즐겨찾기 켜고 끄기. */
    fun toggleFav(favs: Set<String>, id: String): Set<String> = if (id in favs) favs - id else favs + id

    /** 점 (x, y) 가 링 띠(항목이 늘어선 호) 위인가. [slackPx] 는 띠 두께 여유. 오른쪽 배치는 거울이다. */
    fun onRingBand(x: Float, y: Float, cx: Float, cy: Float, radius: Float, itemPx: Float, slackPx: Float, stepDeg: Float, rightSide: Boolean): Boolean {
        val r = kotlin.math.hypot(x - cx, y - cy)
        if (kotlin.math.abs(r - radius) > itemPx / 2f + slackPx) return false
        val ringAngle = screenAngle(angleDeg(x, y, cx, cy), rightSide) // 거울 변환은 자기 자신의 역변환이다
        return kotlin.math.abs(ringAngle) <= SPAN_DEG / 2f + stepDeg
    }

    /**
     * 손가락을 뗐을 때 "링 밖을 눌렀다"로 보고 닫을지: 거의 안 움직인 탭([movedPx] ≤ 2×[slopPx])이고 링 띠 위가 아닐 때만.
     * (돌릴 수 없는 짧은 목록에서 끌었다 떼거나, 띠의 빈틈을 눌렀다고 닫히지 않는다.)
     */
    fun tapOutsideCloses(movedPx: Float, slopPx: Float, onBand: Boolean): Boolean = movedPx <= slopPx * 2f && !onBand

    /** 올림 나눗셈(링 총 각도 계산 등에 쓴다). */
    fun ceilDiv(a: Int, b: Int): Int = ceil(a.toFloat() / b).toInt()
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
