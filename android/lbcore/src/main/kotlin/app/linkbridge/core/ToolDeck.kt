package app.linkbridge.core

/**
 * 도구 탭의 '덱' 구조(순수 규칙, 시험 대상): 목적별 구역 6개, 기능 아이디가 어느 구역에 있는지, 합친 기능의 옛 아이디 잇기,
 * '바로 쓰기' 6칸 고르기, 다른 화면에서 특정 기능으로 바로 갈 때의 목적지.
 */
object ToolDeck {
    /** 구역. 타일에는 아이콘과 짧은 [title]만 보인다. */
    enum class Zone(val id: String, val title: String) {
        SEND("send", "보내기"),
        FIND("find", "내 파일"),
        GUARD("guard", "지키기"),
        AUTO("auto", "자동화"),
        STUDY("study", "공부"),
        CONTROL("control", "조종"),
    }

    /** '보내기' 구역의 '더 보기'에서 소제목 아래에 모이는 것. */
    const val CAMERA_TITLE = "카메라로"
    val CAMERA: List<String> = listOf("cutout", "color", "object")

    private val SEND_MAIN = listOf("bigsend", "pushinbox", "pagesend", "pocket", "textcap", "dictation", "clipsend", "signature", "preflight", "throw")

    /** 구역별 기능 아이디(화면에 나오는 순서). 조종 도구 줄("ctl:…")은 모두 '조종' 구역이라 여기 적지 않는다. */
    val ITEMS: Map<Zone, List<String>> = mapOf(
        Zone.SEND to SEND_MAIN + CAMERA,
        Zone.FIND to listOf("find", "snap", "vault"),
        Zone.GUARD to listOf("guard", "watch", "perf", "rescue", "focus", "posture", "noise", "approve", "doctor"),
        Zone.AUTO to listOf("sched", "capsule", "macro", "sticker", "situation", "knock"),
        Zone.STUDY to listOf("coach", "quiz", "notice", "errorhelper"),
        Zone.CONTROL to listOf("handremote"),
    )

    /** 자주 안 써서 구역의 '더 보기' 아래에 두는 것(조종 도구 줄 포함). */
    val MORE: Set<String> = setOf(
        "clipsend", "signature", "preflight", "throw", "cutout", "color", "object",
        "posture", "noise", "approve", "doctor", "situation", "knock", "errorhelper", "handremote",
    ) + listOf("layout", "keys", "remote", "holo", "future", "future_air", "fx").map { "ctl:$it" }

    fun isMore(id: String): Boolean = canonical(id) in MORE

    /** 다른 줄과 합친 기능: 옛 아이디 → 지금 아이디. 저장돼 있던 고정·최근 값이 이어진다. */
    val MERGED: Map<String, String> = mapOf(
        "livecolor" to "color", "objimg" to "object", "voicerule" to "sched", "vaultadmin" to "vault",
        "opensearch" to "pagesend", "baton" to "capsule", "speech" to "coach", "summon" to "find",
    )

    const val CONTROL_PREFIX = "ctl:"

    /** '바로 쓰기' 칸 수. 고정도 이 수까지만 한다. */
    const val SLOTS = 6

    /** 아직 고정·사용 기록이 적을 때 빈칸을 채우는 자주 쓸 기능. */
    val DEFAULTS: List<String> = listOf("bigsend", "pagesend", "pocket", "find", "guard", CONTROL_PREFIX + "touchpad")

    fun canonical(id: String): String = MERGED[id] ?: id

    fun migrate(ids: List<String>): List<String> = ids.map(::canonical).distinct()

    fun zoneOf(id: String): Zone? {
        val c = canonical(id)
        if (c.startsWith(CONTROL_PREFIX)) return Zone.CONTROL
        return ITEMS.entries.firstOrNull { c in it.value }?.key
    }

    /** 바로 쓰기: 고정 → 최근 → 기본값 순서로 [SLOTS]개. 지워진 기능([known]에 없는 것)은 건너뛴다. */
    fun quick(pins: List<String>, recents: List<String>, known: Set<String>): List<String> =
        (migrate(pins) + migrate(recents) + DEFAULTS).distinct().filter { it in known }.take(SLOTS)

    /** 고정·해제 결과. 이미 [SLOTS]개가 고정돼 있어 더 못 하면 null. */
    fun togglePin(pins: List<String>, id: String): List<String>? {
        val l = migrate(pins)
        val c = canonical(id)
        return when {
            c in l -> l - c
            l.size >= SLOTS -> null
            else -> l + c
        }
    }

    /** 다른 화면에서 온 목적지: 구역(없으면 덱 첫 화면)과 그 안에서 펼칠 기능. */
    data class Route(val zone: Zone?, val expanded: String?)

    /** [target]은 기능 아이디(옛 것도), 구역 아이디에 "zone:"을 붙인 것, 또는 빈 값(덱). 모르는 값은 덱. */
    fun route(target: String): Route {
        if (target.startsWith(ZONE_PREFIX)) return Route(Zone.entries.firstOrNull { it.id == target.removePrefix(ZONE_PREFIX) }, null)
        val z = zoneOf(target) ?: return Route(null, null)
        return Route(z, canonical(target))
    }

    const val ZONE_PREFIX = "zone:"
    fun zoneTarget(z: Zone): String = ZONE_PREFIX + z.id
}
