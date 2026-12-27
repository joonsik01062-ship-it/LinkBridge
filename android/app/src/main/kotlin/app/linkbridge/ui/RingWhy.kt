package app.linkbridge.ui

import app.linkbridge.core.FeatureAvailability

/**
 * 회색 링 항목을 눌렀을 때 보이는 이유 문구. '허용필요'면 노트북 어느 탭의 어떤 스위치인지까지 말한다(알 수 있는 항목만).
 * 항목 id → 노트북 스위치 이름은 [LaptopLabels] 한 출처에서 가져온다.
 */
object RingWhy {
    private val SWITCH_OF: Map<String, Pair<String, String>> = mapOf(
        // 웹 조작·글과 명령은 노트북이 스위치가 꺼져 있어도 기능을 알리므로, '허용필요'는 스위치 탓이 아니다([sentence] 참고).
        "touchpad" to (LaptopLabels.SCREEN to LaptopLabels.TAB_CONTROL),
        "view" to (LaptopLabels.SCREEN to LaptopLabels.TAB_CONTROL),
        "audio" to (LaptopLabels.AUDIO to LaptopLabels.TAB_CONTROL),
        // 화면 나누기·창 목록·홀로그램 창·미래 터치 이동도 노트북의 같은 스위치를 쓴다([ControlTools]).
        "layout" to (LaptopLabels.SCREEN to LaptopLabels.TAB_CONTROL),
        "windows" to (LaptopLabels.SCREEN to LaptopLabels.TAB_CONTROL),
        "holo" to (LaptopLabels.SCREEN to LaptopLabels.TAB_CONTROL),
        "future" to (LaptopLabels.SCREEN to LaptopLabels.TAB_CONTROL),
    )

    private val OLD_APP_IDS = setOf("web", "cmd")

    /** 한 단어 이유를 사람이 읽는 문장으로. 모르는 이유는 단어를 그대로 괄호에 둔다. */
    fun sentence(id: String, reason: String): String = when (reason) {
        DialModel.WHY_NO_LINK ->
            if (id == "audio") "노트북과 같은 Wi-Fi로 직접 연결돼 있어야 소리를 받을 수 있어요(중계 연결에서는 안 돼요)."
            else "지금 노트북과 연결돼 있지 않아요."
        DialModel.WHY_NOT_ALLOWED ->
            if (id in OLD_APP_IDS) "노트북 앱이 이 기능을 알리지 않아요. 노트북 앱이 오래됐을 수 있으니 최신으로 바꿔 보세요."
            else "노트북에서 아직 허용하지 않았어요."
        DialModel.WHY_UNSUPPORTED -> "이 폰 앱에서는 아직 쓸 수 없어요."
        DialModel.WHY_WINDOWS_ONLY -> "맥 노트북에서는 창 목록을 읽을 수 없어요(Windows 노트북에서만 돼요)."
        DialModel.WHY_NO_SENSOR -> "이 폰에 필요한 센서가 없어요."
        RingCatalog.WHY_FUTURE_OFF -> "미래 터치가 꺼져 있어요. 링 > 미래 > 기울기·흔들기 > [미래 터치]를 먼저 켜세요."
        RingCatalog.WHY_WAND_OFF -> "폰으로 가리키기가 꺼져 있어요. 먼저 [폰으로 가리키기]를 켜세요."
        else -> "($reason)"
    }

    /** 회색 항목을 눌렀을 때의 토스트 글. */
    fun explain(id: String, label: String, reason: String, desc: String): String {
        val plain = label.replace("\n", " ")
        if (reason == DialModel.WHY_NOT_ALLOWED) {
            val sw = SWITCH_OF[id]
            if (sw != null) return plain + " — 지금은 쓸 수 없어요. " + FeatureAvailability.offText(sw.first, sw.second)
        }
        return "$plain — 지금은 쓸 수 없어요. ${sentence(id, reason)} $desc"
    }
}
