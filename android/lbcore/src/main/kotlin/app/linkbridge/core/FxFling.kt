package app.linkbridge.core

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 휙 보내기/당기기의 순수 판정. 폰 윗면이 노트북을 향하게 들고 앞으로 휙 밀면 PUSH(폰 → 노트북), 몸 쪽으로 휙 당기면 PULL(노트북 → 폰).
 * 가속도(중력 포함)에서 느린 평균(중력)을 빼 '선형 가속'을 얻고, 폰 y축(윗면 방향) 성분만 본다:
 * 앞으로 밀기 = 양(+)의 큰 가속 → 곧이어 멈추는 음(−)의 반대 가속(400ms 안). 당기기는 반대 순서.
 * 오작동 방지: ① 직전 [restMs] 동안 가만히 있었어야 함(걸으며 흔들기 배제) ② y축이 다른 축보다 우세(비스듬한 흔들기 배제)
 * ③ 멈춘 뒤 [settleMs] 안에 다시 크게 움직이면 '흔들기'로 보고 취소 ④ 발동 뒤 [cooldownMs] 동안 잠김. 문턱은 실기기 조정 필요(미확인).
 */
enum class FxFlingKind { PUSH, PULL }

class FxFlingDetector(
    /** 시작 가속 문턱(m/s²). 낮을수록 예민. */
    var thresholdMs2: Float = 9f,
    var restMs: Long = 350,
    var cooldownMs: Long = 1800,
    /** 첫 가속 뒤 반대 가속이 와야 하는 제한(ms). */
    var brakeWithinMs: Long = 450,
    /** 멈춘 뒤 이만큼 더 조용해야 확정(ms). 이 안에 다시 크게 움직이면 흔들기로 보고 취소. */
    var settleMs: Long = 200,
) {
    private var gx = 0f; private var gy = 0f; private var gz = 0f
    private var haveG = false
    private var restSince = -1L
    private var armed = false
    private var firstSign = 0
    private var firstAt = 0L
    private var firstPeak = 0f
    private var brakePeak = 0f
    private var lastFire = Long.MIN_VALUE / 2
    private var pending: FxFlingKind? = null
    private var pendAt = 0L
    private var pendSign = 1

    fun reset() { haveG = false; restSince = -1; armed = false; firstSign = 0; pending = null }

    /** 표본 하나. 발동한 순간에만 결과, 아니면 null. */
    fun feed(tMs: Long, ax: Float, ay: Float, az: Float): FxFlingKind? {
        if (!haveG) { gx = ax; gy = ay; gz = az; haveG = true; return null }
        // 중력 추정: 느리게 따라가되, 큰 가속 중에는 거의 갱신하지 않는다
        val lx = ax - gx; val ly = ay - gy; val lz = az - gz
        val mag = sqrt(lx * lx + ly * ly + lz * lz)
        // 크기가 중력과 같으면 거의 안 움직이는 것(자세만 바뀜)이라 바로 따라간다. 아니면 폰을 돌린 뒤 몇 초 동안 휙이 무시됐다.
        val k = if (mag < 2f || abs(sqrt(ax * ax + ay * ay + az * az) - 9.81f) < 0.6f) 0.05f else 0.004f
        gx += k * lx; gy += k * ly; gz += k * lz

        pending?.let { kind ->
            if (ly * pendSign >= thresholdMs2 * 0.7f) { pending = null; lastFire = tMs; return null } // 처음 방향으로 또 크게 움직임 = 흔들기
            if (tMs - pendAt >= settleMs) { pending = null; lastFire = tMs; return kind }
            return null
        }
        if (tMs - lastFire < cooldownMs) { restSince = -1; armed = false; firstSign = 0; return null }

        // 가만히 있는 상태 확인
        if (mag < REST_MAG) {
            if (restSince < 0) restSince = tMs
            if (!armed && firstSign == 0 && tMs - restSince >= restMs) armed = true
        } else if (firstSign == 0 && !armed) restSince = -1

        if (!armed) return null

        if (firstSign == 0) {
            if (abs(ly) >= thresholdMs2 && abs(ly) >= DOMINANCE * maxOf(abs(lx), abs(lz))) {
                firstSign = if (ly > 0) 1 else -1; firstAt = tMs; firstPeak = abs(ly); brakePeak = 0f
            }
            return null
        }
        // 첫 가속 진행 중: 같은 방향이면 최대치 갱신, 반대 방향이면 제동 최대치 갱신
        val along = ly * firstSign
        if (along > 0) { if (along > firstPeak) firstPeak = along; if (tMs - firstAt > 600) cancel() }
        else {
            if (-along > brakePeak) brakePeak = -along
            if (brakePeak >= thresholdMs2 * BRAKE_FRAC && tMs - firstAt <= brakeWithinMs) {
                pending = if (firstSign > 0) FxFlingKind.PUSH else FxFlingKind.PULL
                pendAt = tMs; pendSign = firstSign; armed = false; firstSign = 0; restSince = -1
            } else if (tMs - firstAt > brakeWithinMs) cancel()
        }
        return null
    }

    private fun cancel() { firstSign = 0; armed = false; restSince = -1 }

    companion object {
        const val REST_MAG = 1.2f
        const val DOMINANCE = 1.6f
        const val BRAKE_FRAC = 0.45f
    }
}

/** 휙 보내기의 보내기·되돌리기 규칙(순수). 보내기는 [UNDO_MS] 동안 대기하며, 그 안에 '되돌리기'를 누르면 실제로 보내지 않는다. */
object FxFling {
    const val UNDO_MS = 3000L

    /**
     * 폰 움직임을 던지기·당기기로 볼 것인가. **LinkBridge 가 화면에 있을 때만** 본다: 다른 앱을 쓰다 폰을 조금 당기기만 해도
     * 노트북 주소가 자꾸 폰에 복사되던 문제(사용자 지적) 때문이다.
     */
    fun listens(on: Boolean, canSend: Boolean, appVisible: Boolean): Boolean = on && canSend && appVisible

    /** 클립보드 글 → 보내는 방법. 주소(http/https)면 노트북 브라우저로 열기, 그 밖의 글은 노트북 클립보드로. 비었거나 너무 길면 이유와 함께 null. */
    sealed class Plan {
        data class OpenUrl(val url: String) : Plan()
        data class ClipText(val text: String) : Plan()
        data class Refuse(val why: String) : Plan()
    }

    fun planPush(clip: String?): Plan {
        val t = clip?.trim().orEmpty()
        if (t.isEmpty()) return Plan.Refuse("폰 클립보드가 비어 있어요. 먼저 복사해 두세요.")
        if (t.length <= 2000 && !t.contains('\n') && !t.contains(' ') && (t.startsWith("http://") || t.startsWith("https://"))) return Plan.OpenUrl(t)
        if (!QuickMessages.validText(t)) return Plan.Refuse("보낼 수 없는 글이에요(너무 길거나 제어 문자가 있어요).")
        return Plan.ClipText(t)
    }

    /** 당기기: 노트북 현재 탭의 주소. 확장이 알려 준 host·path 로 만든다(검색어 등 ?뒤는 노트북이 주지 않는다). 호스트가 없으면 null. */
    fun urlFromTab(host: String, path: String): String? {
        val h = host.trim()
        if (h.isEmpty() || h.any { it.isWhitespace() }) return null
        val p = path.trim().let { if (it.isEmpty()) "/" else if (it.startsWith("/")) it else "/$it" }
        return "https://$h$p".take(2000)
    }
}
