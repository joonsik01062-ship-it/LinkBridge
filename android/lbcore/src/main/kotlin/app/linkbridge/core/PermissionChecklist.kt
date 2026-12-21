package app.linkbridge.core

/**
 * 첫 실행 권한 체크리스트의 항목 정의와 요약(안드로이드 API 없이 시험한다). 상태 확인과 설정 화면 열기는 앱([PermissionChecklistCard])이 한다.
 * 모든 항목은 "열기" 한 번으로 해당 설정 화면(또는 시스템 허용 창)으로 간다. 열 곳이 없는 항목은 만들지 않는다.
 */
object PermissionChecklist {
    enum class Id { ACCESSIBILITY, NOTIFICATIONS, NOTIFICATION_ACCESS, MICROPHONE, OVERLAY, BATTERY, WIFI }

    class Item(val id: Id, val title: String, val why: String, val required: Boolean)

    val ITEMS: List<Item> = listOf(
        Item(Id.WIFI, "같은 와이파이", "노트북과 같은 와이파이에 연결돼 있어야 찾고 연결해요. 안드로이드에는 따로 '로컬 네트워크' 허용 창이 없어요(이 버전 기준).", true),
        Item(Id.NOTIFICATIONS, "알림 표시", "연결이 켜져 있다는 작은 알림을 보여 줘요. 거부해도 연결은 되지만 알림만 안 보여요.", true),
        Item(Id.BATTERY, "배터리 사용 제한 없음", "백그라운드에서도 연결이 끊기지 않게 해요(제조사마다 다를 수 있어요).", true),
        Item(Id.ACCESSIBILITY, "접근성 서비스", "노트북으로 폰을 조종하거나 옆 손잡이로 페이지를 넘길 때 필요해요.", false),
        Item(Id.OVERLAY, "다른 앱 위에 표시", "옆 손잡이를 다른 앱 위에 띄울 때 필요해요.", false),
        Item(Id.NOTIFICATION_ACCESS, "알림 접근", "폰 알림을 노트북에 보여 주고 닫기·답장을 할 때 필요해요.", false),
        Item(Id.MICROPHONE, "마이크", "음성 받아쓰기·말로 명령·박수 감지에 필요해요(쓰는 동안만 들어요).", false),
    )

    /** 처음에는 필수 항목만 보이고, 선택 항목은 접어 둔다([expanded] 가 참이면 모두). */
    fun visible(expanded: Boolean): List<Item> = if (expanded) ITEMS else ITEMS.filter { it.required }
    fun optionalCount(): Int = ITEMS.count { !it.required }

    /** 필수 항목 중 아직 허용되지 않은 수. */
    fun missingRequired(granted: Map<Id, Boolean>): Int = ITEMS.count { it.required && granted[it.id] != true }

    fun summary(granted: Map<Id, Boolean>): String {
        val m = missingRequired(granted)
        val opt = ITEMS.count { !it.required && granted[it.id] != true }
        return when {
            m > 0 -> "꼭 필요한 것 ${m}개가 아직이에요"
            opt > 0 -> "꼭 필요한 건 모두 됐어요. 쓰려는 기능에 따라 ${opt}개를 더 켜면 돼요"
            else -> "모두 허용됐어요"
        }
    }
}
