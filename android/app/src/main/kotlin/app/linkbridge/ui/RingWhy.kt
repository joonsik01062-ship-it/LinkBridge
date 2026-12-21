package app.linkbridge.ui

import app.linkbridge.core.FeatureAvailability

/**
 * 회색 링 항목을 눌렀을 때 보이는 이유 문구. '허용필요'면 노트북 어느 탭의 어떤 스위치인지까지 말한다(알 수 있는 항목만).
 * 항목 id → 노트북 스위치 이름은 [LaptopLabels] 한 출처에서 가져온다.
 */
object RingWhy {
    private val SWITCH_OF: Map<String, Pair<String, String>> = mapOf(
        "web" to (LaptopLabels.WEB to LaptopLabels.TAB_CONTROL),
        "cmd" to (LaptopLabels.CMD to LaptopLabels.TAB_CONTROL),
        "touchpad" to (LaptopLabels.SCREEN to LaptopLabels.TAB_CONTROL),
        "view" to (LaptopLabels.SCREEN to LaptopLabels.TAB_CONTROL),
        "audio" to (LaptopLabels.AUDIO to LaptopLabels.TAB_CONTROL),
    )

    /** 회색 항목을 눌렀을 때의 토스트 글. */
    fun explain(id: String, label: String, reason: String, desc: String): String {
        val plain = label.replace("\n", " ")
        if (reason == DialModel.WHY_NOT_ALLOWED) {
            val sw = SWITCH_OF[id]
            if (sw != null) return plain + " — 지금은 쓸 수 없어요. " + FeatureAvailability.offText(sw.first, sw.second)
        }
        return "$plain — 지금은 쓸 수 없어요 ($reason). $desc"
    }
}
