package app.linkbridge.core

/** 최근 쓴 기능 기록: 맨 앞이 가장 최근, 같은 기능은 한 번만, 최대 [MAX]개(순수 규칙, 시험 대상). */
object RecentUse {
    const val MAX = 6

    fun push(current: List<String>, id: String, max: Int = MAX): List<String> {
        if (id.isBlank()) return current.take(max)
        return (listOf(id) + current.filter { it != id }).take(max)
    }

    fun encode(ids: List<String>): String = ids.joinToString(",")

    fun decode(s: String?): List<String> = s.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    /** 지워졌거나 이름이 바뀐 기능은 걸러낸다. */
    fun known(ids: List<String>, known: Set<String>): List<String> = ids.filter { it in known }
}

/**
 * 도구 탭 찾기 상자에서 "다른 탭의 기능"으로 바로 가는 목적지 표. 도구 카드가 아닌 것(화면 열기·기기 연결·설정 항목)만 적는다.
 * [tab]은 하단 탭 이름("devices"·"control"·"tools"·"settings"). 같은 낱말 규칙은 [ToolFilter]를 쓴다.
 */
object NavTargets {
    class Target(val id: String, val title: String, val where: String, val tab: String, val keywords: String)

    const val DEVICES = "devices"
    const val CONTROL = "control"
    const val TOOLS = "tools"
    const val SETTINGS = "settings"

    val ALL: List<Target> = listOf(
        Target("open_screen", "노트북 화면", "조종 탭", CONTROL, "화면 열기 노트북 화면 보기 마우스 터치패드 조종 링"),
        Target("voice_flat", "눕히면 마우스 · 말로 조작", "조종 탭", CONTROL, "음성 말 마이크 책상 눕히기 내려놓기 마우스 저절로 자동"),
        Target("dev_pair", "노트북 등록·기기 변경", "연결 탭", DEVICES, "페어링 등록 기기 추가 바꾸기 연결 상시 목록"),
        Target("dev_always", "상시 연결·배터리 설정", "설정 탭 > 연결", SETTINGS, "상시 백그라운드 배터리 절약 끊김"),
        Target("set_perm", "권한 점검", "설정 탭 > 연결", SETTINGS, "허용 권한 알림 접근성 카메라 마이크"),
        Target("set_relay", "인터넷으로 연결", "설정 탭 > 연결", SETTINGS, "중계 릴레이 원격 밖에서 와이파이 다를 때"),
        Target("set_handoff", "페이지 넘기기 설정", "설정 탭 > 기능", SETTINGS, "웹 페이지 이어보기 넘기기 핸드오프"),
        Target("set_notif", "알림 보여 주기 설정", "설정 탭 > 기능", SETTINGS, "알림 미러링 노트북에 알림"),
        Target("set_view", "화면 보기 설정(화질·지연·고정)", "설정 탭 > 화면 보기", SETTINGS, "화질 지연 표시 앱 고정 끊김 느림"),
        Target("set_dev", "실험·개발", "설정 탭 > 개발", SETTINGS, "시험 테스트 진단 실험"),
    )

    fun search(query: String): List<Target> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        return ALL.filter { ToolFilter.matches(q, it.title, it.where, it.keywords) }
    }
}
