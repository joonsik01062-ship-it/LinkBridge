package app.linkbridge.core

/**
 * 도구 탭의 '덱' 구조(순수 규칙, 시험 대상): 목적별 구역 6개, 큰 기능이 품은 작은 기능, 옛 아이디 잇기,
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

    /**
     * 큰 기능이 품은 작은 기능(작은 것은 큰 것 안에서 고른다): 줄에 보이는 큰 기능 아이디 → 안에서 고르는 순서. 첫째는 늘 큰 기능 자신이다.
     */
    val PARTS: Map<String, List<String>> = mapOf(
        "bigsend" to listOf("bigsend", "pushinbox", "preflight"),
        "pocket" to listOf("pocket", "clipsend", "throw"),
        "textcap" to listOf("textcap", "cutout", "color", "object"),
        "perf" to listOf("perf", "rescue"),
        "focus" to listOf("focus", "situation", "noise", "posture"),
        "sched" to listOf("sched", "watch"),
        "sticker" to listOf("sticker", "knock"),
    )
    private val PARENT: Map<String, String> = PARTS.flatMap { (big, l) -> l.map { it to big } }.toMap()

    /** 구역별 큰 기능 아이디(화면에 나오는 순서). 조종 도구 줄("ctl:…")은 모두 '조종' 구역이라 여기 적지 않는다. */
    val ITEMS: Map<Zone, List<String>> = mapOf(
        Zone.SEND to listOf("bigsend", "pagesend", "pocket", "textcap", "dictation", "signature"),
        Zone.FIND to listOf("find", "snap", "vault"),
        Zone.GUARD to listOf("guard", "perf", "focus", "approve", "doctor"),
        Zone.AUTO to listOf("sched", "capsule", "macro", "sticker"),
        Zone.STUDY to listOf("coach", "quiz", "notice", "errorhelper"),
        Zone.CONTROL to listOf("handremote"),
    )

    /** 자주 안 써서 구역의 '더 보기' 아래에 두는 줄(빼지 않고 접는다). */
    val MORE: Set<String> = setOf("handremote", "sticker") + listOf("layout", "keys", "remote", "holo", "future", "fx").map { CONTROL_PREFIX + it }

    fun isMore(id: String): Boolean = canonical(id) in MORE

    /** 큰 기능 안에서 자주 안 써서 '더 보기' 뒤에 두는 작은 기능. */
    val RARE_PARTS: Set<String> = setOf("color", "noise", "posture")

    /** 이름이 바뀌거나 합쳐져 카드 자체가 없어진 옛 아이디 → 지금 아이디. 저장돼 있던 고정·최근 값이 이어진다. */
    val MERGED: Map<String, String> = mapOf(
        "livecolor" to "color", "objimg" to "object", "voicerule" to "sched", "vaultadmin" to "vault",
        "opensearch" to "pagesend", "baton" to "capsule", "speech" to "coach", "summon" to "find",
        CONTROL_PREFIX + "future_air" to CONTROL_PREFIX + "future",
    )

    const val CONTROL_PREFIX = "ctl:"

    /** '바로 쓰기' 칸 수. 고정도 이 수까지만 한다. */
    const val SLOTS = 6

    /** 아직 고정·사용 기록이 적을 때 빈칸을 채우는 자주 쓸 기능. */
    val DEFAULTS: List<String> = listOf("bigsend", "pagesend", "pocket", "find", "guard", CONTROL_PREFIX + "touchpad")

    /** 실제 카드 아이디(옛 이름만 바꾼다). 큰 기능 안의 작은 기능은 그대로 작은 기능이다. */
    fun part(id: String): String = MERGED[id] ?: id

    /** 줄에 보이는 큰 기능 아이디. */
    fun canonical(id: String): String = part(id).let { PARENT[it] ?: it }

    /** 큰 기능 [id] 안에서 고를 것들. 합친 것이 없으면 자기 하나. */
    fun partsOf(id: String): List<String> = PARTS[canonical(id)] ?: listOf(canonical(id))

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

    /** 다른 화면에서 온 목적지: 구역(없으면 덱 첫 화면)과 그 안에서 펼칠 큰 기능, 그 안에서 고를 작은 기능([part], 합친 것이 없으면 null). */
    data class Route(val zone: Zone?, val expanded: String?, val part: String? = null)

    /** [target]은 기능 아이디(옛 것도), 구역 아이디에 "zone:"을 붙인 것, 또는 빈 값(덱). 모르는 값은 덱. */
    fun route(target: String): Route {
        if (target.startsWith(ZONE_PREFIX)) return Route(Zone.entries.firstOrNull { it.id == target.removePrefix(ZONE_PREFIX) }, null)
        val z = zoneOf(target) ?: return Route(null, null)
        return Route(z, canonical(target), part(target).takeIf { partsOf(target).size > 1 })
    }

    const val ZONE_PREFIX = "zone:"
    fun zoneTarget(z: Zone): String = ZONE_PREFIX + z.id
}
