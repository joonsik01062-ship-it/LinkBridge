package app.linkbridge.link

/** 상시 연결을 켜고 끄는 시점(이벤트). */
enum class LifecycleEvent { TASK_REMOVED, BOOT, PACKAGE_REPLACED, APP_OPENED }

/** 이벤트에 대한 결정. */
enum class LifecycleAction { STOP_ENGINE, START_SERVICE, NOTHING }

/**
 * 앱을 닫을 때(최근 앱에서 밀어 태스크 제거)·부팅·업데이트·앱 열기에서 연결을 어떻게 할지 정하는 순수 규칙(안드로이드 클래스 없음, JVM 시험 대상).
 *
 * - 태스크 제거: [stopOnTaskRemoved](기본 켜짐)이면 연결을 끈다(BYE `user_quit`). 꺼져 있으면 아무것도 안 한다(서비스가 계속 연결 유지).
 * - 부팅·업데이트 뒤: '앱을 닫으면 끈다' 모드에서는 사용자가 앱을 열기 전까지 '닫힌 상태'이므로 시작하지 않는다. 꺼져 있을 때만 시작.
 * - 앱 열기: 상시 연결이 켜져 있고 할 일(등록 기기·보류 해제)이 있으면 시작(이미 돌면 서비스가 같은 일을 다시 하지 않고 확인만 된다).
 * 상시 연결 스위치 자체는 태스크 제거로 바뀌지 않는다.
 */
object LinkLifecyclePolicy {
    fun decide(event: LifecycleEvent, alwaysOn: Boolean, hasPeers: Boolean, stopOnTaskRemoved: Boolean): LifecycleAction = when (event) {
        LifecycleEvent.TASK_REMOVED -> if (stopOnTaskRemoved) LifecycleAction.STOP_ENGINE else LifecycleAction.NOTHING
        LifecycleEvent.BOOT, LifecycleEvent.PACKAGE_REPLACED ->
            if (alwaysOn && hasPeers && !stopOnTaskRemoved) LifecycleAction.START_SERVICE else LifecycleAction.NOTHING
        LifecycleEvent.APP_OPENED -> if (alwaysOn && hasPeers) LifecycleAction.START_SERVICE else LifecycleAction.NOTHING
    }
}
