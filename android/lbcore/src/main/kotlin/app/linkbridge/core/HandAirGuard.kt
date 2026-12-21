package app.linkbridge.core

/**
 * 카메라 허공 포인터가 쓰는 androidx LifecycleRegistry 의 상태 이동을 순수 로직으로 뺀 것.
 * LifecycleRegistry 는 INITIALIZED → DESTROYED 로 곧바로 보내면 IllegalStateException("no event down from INITIALIZED")을 던진다
 * (모델을 불러오는 중에 stop()·모델 실패 뒤 stop() 이 이 경로였다). 그래서 정지는 항상 INITIALIZED → CREATED → DESTROYED 로 한 단계씩 간다.
 * 한 번 DESTROYED 가 되면 되살릴 수 없다(새 인스턴스를 만든다).
 */
class CamLifecycleModel {
    enum class S { INITIALIZED, CREATED, STARTED, DESTROYED }

    var state = S.INITIALIZED; private set

    /** 시작해도 되면 도달할 상태(STARTED), 이미 시작됐거나 파괴됐으면 null. */
    fun startTarget(): S? {
        if (state == S.STARTED || state == S.DESTROYED) return null
        state = S.STARTED
        return S.STARTED
    }

    /** 정지에 필요한 상태 이동을 순서대로(이미 파괴됐으면 빈 목록). 몇 번 불러도 안전하다. */
    fun stopSteps(): List<S> {
        val steps = when (state) {
            S.INITIALIZED -> listOf(S.CREATED, S.DESTROYED)
            S.CREATED, S.STARTED -> listOf(S.DESTROYED)
            S.DESTROYED -> emptyList()
        }
        if (steps.isNotEmpty()) state = S.DESTROYED
        return steps
    }
}

/**
 * 손이 [afterMs] 동안 안 보이면 자동 잠금(옵션). **손이 한 번이라도 보인 뒤에만** 시계를 돈다
 * (켜자마자 손이 아직 없다고 바로 잠기지 않게). 잠그면 다시 손이 보일 때까지 무장 해제.
 */
class HandIdleLock(@Volatile var afterMs: Long = 3000L) {
    // 카메라 분석 스레드(seen)와 주기 점검(shouldLock/reset)이 서로 다른 스레드일 수 있어 @Volatile.
    @Volatile private var armed = false
    @Volatile private var lastSeen = 0L

    fun reset() { armed = false; lastSeen = 0L }

    /** 손이 보였다. */
    fun seen(nowMs: Long) { armed = true; lastSeen = nowMs }

    /** 주기적으로 부른다. 잠가야 하면 true(한 번만). [enabled] 가 false 면 항상 false. */
    fun shouldLock(nowMs: Long, enabled: Boolean): Boolean {
        if (!enabled || !armed || afterMs <= 0) return false
        if (nowMs - lastSeen < afterMs) return false
        armed = false
        return true
    }
}

/** 켜진 기능이 마이크·카메라·센서를 쓰고 있다는 표시를 한 줄로 모은다(없으면 null). */
object UseSummary {
    fun line(mic: Boolean, camera: Boolean, motion: Boolean): String? {
        val parts = ArrayList<String>()
        if (camera) parts += "카메라"
        if (mic) parts += "마이크"
        if (motion) parts += "움직임 센서"
        if (parts.isEmpty()) return null
        return "● " + parts.joinToString("·") + " 사용 중 (저장·전송 안 함)"
    }
}

/** 미래 도구가 필요로 하는 센서만 켜기 위한 계획(화면을 열 때마다 근접·조도까지 다 켜지 않는다). */
data class FxSensorPlan(val accel: Boolean, val gyro: Boolean, val prox: Boolean, val light: Boolean) {
    companion object {
        /** 근접은 '주머니·가림' 판단이 필요한 기능(자동 전환·휙 보내기·허공 그리기·박수)이 있을 때, 조도는 자동 전환만. */
        fun of(hud: Boolean, auto: Boolean, fling: Boolean, pen: Boolean, clap: Boolean, presence: Boolean): FxSensorPlan =
            FxSensorPlan(accel = auto || fling, gyro = pen, prox = auto || fling || pen || clap, light = auto)
    }
}

/** AudioRecord.read 가 돌려주는 음수 오류 → 한국어 이유. */
object FxMicFailure {
    fun text(code: Int): String = when (code) {
        -6 -> "마이크 연결이 끊겼어요(다른 앱이 마이크를 가져갔을 수 있어요)."
        -3 -> "마이크를 읽을 수 없는 상태예요."
        -2 -> "마이크 설정이 올바르지 않아요."
        else -> "마이크 읽기에 실패했어요(코드 $code)."
    }
    fun thrown(t: Throwable): String = "마이크를 읽다가 멈췄어요(${t.javaClass.simpleName})."
}
