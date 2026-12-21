package app.linkbridge.core

/** 잠금 하나(와이파이 저지연 잠금 등)의 최소 인터페이스. 실제 구현은 앱에서, 시험은 가짜로 한다. */
interface SimpleLock {
    fun acquire()
    fun release()
}

/**
 * 짝이 맞는 잠금: [acquire]·[release] 를 몇 번 불러도 안쪽 잠금은 한 번만 잡고 한 번만 푼다.
 * onStart/onStop/onDestroy 처럼 풀기 경로가 여러 곳이어도 누수나 이중 해제가 없게 한다.
 * 안쪽 잠금이 예외를 던져도(권한·기기 문제) 호출한 쪽으로 퍼지지 않는다.
 */
class GuardedLock(private val inner: SimpleLock) {
    var held = false; private set

    fun acquire() {
        if (held) return
        held = runCatching { inner.acquire() }.isSuccess
    }

    fun release() {
        if (!held) return
        held = false
        runCatching { inner.release() }
    }
}

/** 화면 모드 한 개(시스템 Display.Mode 의 순수 사본). */
data class DisplayModeInfo(val id: Int, val width: Int, val height: Int, val refreshRate: Float)

/** 같은 해상도에서 가장 빠른 주사율 모드를 고른다. */
object RefreshPick {
    /**
     * 현재 모드와 해상도가 같은 모드 중 주사율이 가장 높은 것의 id. 현재 모드가 목록에 없거나 더 빠른 모드가 없으면 null(= 바꿀 필요 없음).
     * 해상도가 같은 것만 보므로 모드를 바꿔도 화면 크기가 변하지 않는다. 주사율이 같으면 현재 모드를 유지한다.
     */
    fun best(modes: List<DisplayModeInfo>, currentModeId: Int): Int? {
        val cur = modes.firstOrNull { it.id == currentModeId } ?: return null
        val top = modes.filter { it.width == cur.width && it.height == cur.height && it.refreshRate.isFinite() }
            .maxByOrNull { it.refreshRate } ?: return null
        return if (top.refreshRate > cur.refreshRate + 0.5f) top.id else null
    }
}
