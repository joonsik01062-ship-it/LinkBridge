package app.linkbridge.core

/**
 * 자비스 HUD 의 데이터 모델(순수). 노트북에서 이미 받는 상태(배터리·CPU·가장 무거운 프로그램·연결 방식·응답 시간)와 폰 자신의 상태를
 * 계기판 칸으로 만든다. **새 프로토콜 없음**: 노트북 상태는 기존 POWER_STATE·PERF_STATE(제작팀 B)를 [ToolsBMessages] 로 읽은 값이다.
 * 정보가 없는 칸은 지어내지 않고 '—' 와 이유를 보인다(노트북 앱의 허용 스위치가 꺼졌거나 옛 버전이거나 Windows 가 아님).
 * 못 보여 주는 것: 재생 중인 곡, 일정, 열린 창 수(실시간 상태 메시지가 없다), 노트북 알림 개수 — 노트북이 알려 주는 길이 지금은 없다.
 */
enum class FxLevel { OK, WARN, CRIT, NONE }

class FxHudCell(
    /** "battery" "cpu" "top" "net" "phone" 등 고정 아이디(그림 위치를 정한다). */
    val id: String,
    val title: String,
    /** 큰 글자 값("82%", "—"). */
    val value: String,
    /** 작은 글자 설명(이유·보충). */
    val note: String,
    /** 0~1 계기 비율(없으면 -1). */
    val ratio: Float,
    val level: FxLevel,
)

class FxHudIn(
    val laptopPercent: Int?, val laptopAc: Boolean?, val laptopCharging: Boolean, val laptopHasBattery: Boolean,
    val cpuLoad: Int?, val topName: String?, val topCpu: Int?, val topMemMb: Long?,
    /** 노트북 상태를 받은 지 몇 초(없으면 null). */
    val dataAgeS: Long?,
    val viaRelay: Boolean?, val rttMs: Long?,
    val phonePercent: Int?, val phoneCharging: Boolean,
    /** 상태를 못 받는 이유(있으면 해당 칸에 표시). */
    val powerWhy: String?, val perfWhy: String?,
)

object FxHud {
    /** 이 시간보다 오래된 노트북 값은 '오래됨' 표시. */
    const val STALE_S = 30L

    fun levelBattery(p: Int?, ac: Boolean?): FxLevel = when {
        p == null -> FxLevel.NONE
        ac == true -> FxLevel.OK
        p < 10 -> FxLevel.CRIT
        p < 25 -> FxLevel.WARN
        else -> FxLevel.OK
    }

    fun levelCpu(load: Int?): FxLevel = when {
        load == null -> FxLevel.NONE
        load >= 90 -> FxLevel.CRIT
        load >= 70 -> FxLevel.WARN
        else -> FxLevel.OK
    }

    fun levelNet(viaRelay: Boolean?, rtt: Long?): FxLevel = when {
        viaRelay == null -> FxLevel.CRIT
        viaRelay -> FxLevel.WARN
        rtt != null && rtt > 250 -> FxLevel.WARN
        else -> FxLevel.OK
    }

    fun levelPhone(p: Int?, charging: Boolean): FxLevel = when {
        p == null -> FxLevel.NONE
        charging -> FxLevel.OK
        p < 10 -> FxLevel.CRIT
        p < 20 -> FxLevel.WARN
        else -> FxLevel.OK
    }

    fun cells(i: FxHudIn): List<FxHudCell> {
        val stale = (i.dataAgeS ?: 0L) > STALE_S
        val staleNote = if (stale) " · ${i.dataAgeS}초 전 값" else ""
        val battery = if (i.powerWhy != null) FxHudCell("battery", "노트북 배터리", "—", i.powerWhy, -1f, FxLevel.NONE)
        else if (!i.laptopHasBattery && i.laptopPercent == null) FxHudCell("battery", "노트북 전원", "전원선", "배터리 없는 컴퓨터예요", -1f, FxLevel.OK)
        else FxHudCell(
            "battery", "노트북 배터리", i.laptopPercent?.let { "$it%" } ?: "—",
            (if (i.laptopCharging) "충전 중" else if (i.laptopAc == true) "전원 연결" else "배터리로 사용 중") + staleNote,
            (i.laptopPercent ?: 0) / 100f, levelBattery(i.laptopPercent, i.laptopAc),
        )
        val cpu = if (i.perfWhy != null) FxHudCell("cpu", "노트북 CPU", "—", i.perfWhy, -1f, FxLevel.NONE)
        else FxHudCell("cpu", "노트북 CPU", i.cpuLoad?.let { "$it%" } ?: "—", (if (i.cpuLoad == null) "받는 중" else "사용률") + staleNote, (i.cpuLoad ?: 0) / 100f, levelCpu(i.cpuLoad))
        val top = if (i.perfWhy != null || i.topName == null) FxHudCell("top", "가장 무거운 프로그램", "—", i.perfWhy ?: "받는 중", -1f, FxLevel.NONE)
        else FxHudCell("top", "가장 무거운 프로그램", i.topName.take(18), "CPU ${i.topCpu ?: 0}% · 메모리 ${i.topMemMb ?: 0}MB", -1f, if ((i.topCpu ?: 0) >= 60) FxLevel.WARN else FxLevel.OK)
        val net = FxHudCell(
            "net", "연결",
            when (i.viaRelay) { null -> "끊김"; true -> "중계"; false -> "직접" },
            when {
                i.viaRelay == null -> "노트북과 연결이 없어요"
                i.viaRelay -> "인터넷 중계(느릴 수 있어요)"
                i.rttMs != null -> "같은 Wi-Fi · 응답 ${i.rttMs}ms"
                else -> "같은 Wi-Fi"
            },
            -1f, levelNet(i.viaRelay, i.rttMs),
        )
        val phone = FxHudCell("phone", "이 폰", i.phonePercent?.let { "$it%" } ?: "—", if (i.phoneCharging) "충전 중" else "배터리", (i.phonePercent ?: 0) / 100f, levelPhone(i.phonePercent, i.phoneCharging))
        return listOf(battery, cpu, top, net, phone)
    }

    /** 노트북 쪽 값을 못 받는 이유를 한국어로(허용 스위치·옛 앱·Windows 아님). 받을 수 있으면 null. */
    fun whyNoState(peerFeatures: List<String>?, feature: String, errorCode: String?): String? = when {
        peerFeatures == null -> "노트북과 연결이 없어요"
        feature !in peerFeatures -> "노트북 앱이 이 상태를 몰라요(옛 버전이거나 Windows 가 아니에요)"
        errorCode != null -> ToolsBMessages.errorText(errorCode)
        else -> null
    }

    /** 가로로 놓았을 때(HUD 자동 열기 규칙): 화면 가로가 세로보다 길면 true. */
    fun landscape(w: Int, h: Int) = w > h
}
