package app.linkbridge.core

/**
 * '현재 기기'(폰이 조종·도구·화면 보기·웹 조작 등을 보내는 노트북) 고르기 규칙. 순수 로직이라 단위 시험이 된다.
 * 저장은 폰 앱(LinkRuntime/DevicePrefs)이 하고, 여기서는 "저장된 값이 지금 등록된 기기 중 유효한가", 목록 걸러내기, 버튼 모양만 정한다.
 * 저장값이 없거나(자동) 등록 목록에 없으면 null → 예전처럼 연결된 첫 기기를 쓴다(기능 회귀 없음).
 */
object DeviceChoice {
    /** 저장된 [selected]가 [registered](등록된 기기 id) 안에 있으면 그 id(등록 쪽 표기), 아니면 null(자동). 대소문자 무시. */
    fun resolve(selected: String?, registered: List<String>): String? {
        val s = selected?.takeIf { it.isNotBlank() } ?: return null
        return registered.firstOrNull { it.equals(s, ignoreCase = true) }
    }

    /** 고른 기기가 있으면 그 기기만, 없으면 전부. 순서는 그대로. */
    fun <T> filter(items: List<T>, resolved: String?, idOf: (T) -> String): List<T> =
        if (resolved == null) items else items.filter { idOf(it).equals(resolved, ignoreCase = true) }

    /** 머리줄에 보일 현재 기기 id: 고른 기기 → 없으면 연결된 첫 기기 → 없으면 등록된 첫 기기 → 없으면 null. */
    fun current(resolved: String?, reachable: List<String>, registered: List<String>): String? =
        resolved ?: reachable.firstOrNull() ?: registered.firstOrNull()

    enum class Action { ADD_OR_MANAGE, CHOOSE }

    /** 등록 기기가 2대 이상이면 고르는 목록, 0~1대면 '기기 추가/관리'(연결 탭)로 이어진다. */
    fun action(registeredCount: Int): Action = if (registeredCount >= 2) Action.CHOOSE else Action.ADD_OR_MANAGE

    fun buttonLabel(registeredCount: Int): String = if (action(registeredCount) == Action.CHOOSE) "기기 변경" else "기기 추가/관리"

    /** 기기를 바꾸기 전에 확인이 필요한가: 진행 중인 세션(화면 보기·폰 이동·소리)이 있고 실제로 다른 기기로 바꿀 때. */
    fun needsConfirm(sessionActive: Boolean, currentId: String?, newId: String): Boolean =
        sessionActive && !newId.equals(currentId, ignoreCase = true)

    /** 한 줄 상태: 연결 방식. */
    fun stateText(connected: Boolean, viaRelay: Boolean): String = when {
        connected && !viaRelay -> "같은 Wi-Fi로 연결됨"
        connected -> "인터넷으로 연결됨"
        else -> "연결 안 됨"
    }
}
