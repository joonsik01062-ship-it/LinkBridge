package app.linkbridge.core

/**
 * 노트북 커서를 움직이는 길은 여러 개다: 손가락 터치패드, 허공 지휘봉(절대 좌표 ptr), 카메라 허공 포인터(상대 이동),
 * 폰 기울기 커서(상대 이동), 공중 마우스(상대 이동). 둘 이상이 동시에 커서를 끌어당기면 커서가 흔들리므로 **한 번에 하나만** 소유한다.
 * 손가락 터치패드는 기본 길이라 [TOUCH] 는 '다른 소유자가 없음'이다(기본 상태, 다른 소유자를 켜도 손가락 이동 자체는 막지 않는다).
 * 새로 켜면(claim) 먼저 켜져 있던 소유자를 끄고 그 이유 문장을 돌려준다. 화면(토스트·실제 끄기)은 호출하는 쪽 몫이다.
 */
enum class PointerKind(val label: String) {
    TOUCH("손가락 터치패드"),
    WAND("허공 지휘봉"),
    HAND("카메라 허공 포인터"),
    TILT("기울기 커서"),
    AIR_MOUSE("공중 마우스"),
}

class PointerOwnerModel {
    /** 지금 커서를 쥔 기능. 아무도 안 켰으면 [PointerKind.TOUCH]. */
    var owner: PointerKind = PointerKind.TOUCH; private set

    /** [kind] 를 켠 결과: 꺼야 하는 이전 소유자(없으면 null)와 사용자에게 보일 이유. */
    class Claim(val displaced: PointerKind?, val reason: String?)

    fun claim(kind: PointerKind): Claim {
        if (kind == PointerKind.TOUCH || kind == owner) return Claim(null, null)
        val prev = owner
        owner = kind
        if (prev == PointerKind.TOUCH) return Claim(null, null)
        return Claim(prev, reasonText(kind, prev))
    }

    /** 조사를 붙이지 않는 안내 문장(받침에 따라 틀리지 않게). 기울기는 끄면 설정에도 꺼짐으로 저장되므로 그 사실을 덧붙인다. */
    fun reasonText(on: PointerKind, off: PointerKind): String {
        val base = "커서를 움직이는 기능은 한 번에 하나만 켜져요(둘이 동시에 움직이면 흔들려요). 켠 기능: ${on.label}, 끈 기능: ${off.label}."
        return if (off == PointerKind.TILT) "$base 기울기 커서는 설정에도 꺼짐으로 저장돼요. 다시 쓰려면 직접 켜 주세요." else base
    }

    /** [kind] 가 꺼졌다. 소유자였을 때만 소유를 놓는다(이미 다른 기능에 넘어갔으면 아무 일도 안 한다). */
    fun release(kind: PointerKind) { if (owner == kind) owner = PointerKind.TOUCH }

    fun reset() { owner = PointerKind.TOUCH }
}

/**
 * 손가락이 우선: 터치패드에 손가락이 닿아 있거나(링이 열려 있거나) 막 뗀 직후에는 센서·카메라·지휘봉이 커서를 움직이지 않는다.
 * 손가락과 센서가 동시에 끌면 커서가 지직거리며 왔다갔다 한다.
 */
class FingerYield(private val graceMs: Long = GRACE_MS) {
    private var down = false
    private var upAt = Long.MIN_VALUE / 2
    /** 링(기능 메뉴)이 열려 있다. */
    var menuOpen = false

    fun fingerDown() { down = true }
    fun fingerUp(nowMs: Long) { if (down) { down = false; upAt = nowMs } }
    fun blocked(nowMs: Long): Boolean = down || menuOpen || nowMs - upAt < graceMs

    companion object { const val GRACE_MS = 350L }
}

/** 지금 켜져 있는 커서 기능(조종 화면의 큰 표시와 [모두 끄기]용). */
object CursorMovers {
    fun active(wand: Boolean, hand: Boolean, tilt: Boolean, airMouse: Boolean): List<PointerKind> = listOfNotNull(
        PointerKind.WAND.takeIf { wand }, PointerKind.HAND.takeIf { hand }, PointerKind.TILT.takeIf { tilt }, PointerKind.AIR_MOUSE.takeIf { airMouse },
    )

    fun label(on: List<PointerKind>): String = "커서 기능 켜짐: " + on.joinToString(" · ") { it.label } + "\n손가락으로 만지는 동안은 멈춰요"
}
