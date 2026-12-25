package app.linkbridge.ui

/** 링 항목을 눌렀을 때 링이 어떻게 되는가(순수 판정). */
enum class ClickOutcome {
    /** 묶음 안으로 들어간다. */
    ENTER_GROUP,
    /** 못 쓰는 항목: 이유를 말해 주고 링은 그대로. */
    EXPLAIN,
    /** 동작을 하고 링은 같은 단계에 남는다(토글·값 조절). */
    RUN_STAY,
    /** 동작을 하고 링을 닫는다(일회성 동작·다른 화면으로 이동). */
    RUN_CLOSE,
}

/**
 * 링의 상태 기계(그림·터치와 분리한 순수 상태라 JVM 에서 시험한다). 언제 어디로 가는가:
 * - 열기 [open]: 닫힌 지 [restoreWindowMs] 안이고 직전에 묶음 안에서 닫혔으면 그 묶음으로(두 번 열면 직전 단계), 아니면 1단계.
 * - 들어가기 [enter] / 뒤로 [back] (가운데 [← 뒤로]).
 * - 닫기 [close] (1단계의 가운데 [✕ 닫기]·링 밖): 보던 단계를 기억한다.
 * - 항목 누름: [outcome] 이 정한다(토글은 남고, 일회성은 닫힘, 설정으로 일회성도 남길 수 있다).
 */
class RingNav(private val restoreWindowMs: Long = RESTORE_MS) {
    var isOpen = false
        private set
    /** 지금 들어가 있는 묶음 아이디(1단계면 null). */
    var groupId: String? = null
        private set
    private var lastGroup: String? = null
    private var closedAt = Long.MIN_VALUE

    /** 링을 연다. 돌려줄 값은 보여 줄 묶음 아이디(null=1단계). [exists] 는 그 묶음이 지금도 있는지. */
    fun open(nowMs: Long, exists: (String) -> Boolean): String? {
        isOpen = true
        val g = lastGroup
        groupId = if (g != null && nowMs - closedAt <= restoreWindowMs && exists(g)) g else null
        return groupId
    }

    fun enter(id: String) { groupId = id }

    fun back() { groupId = null }

    fun close(nowMs: Long) {
        if (!isOpen) return
        lastGroup = groupId
        closedAt = nowMs
        isOpen = false
        groupId = null
    }

    companion object {
        /** 링 [index] 칸을 눌렀을 때의 항목: 항상 지금 목록에서 읽는다(만들 때의 것을 붙잡으면 켠 뒤에도 '꺼져 있어요'가 남는다). */
        fun current(items: List<DialAction>, index: Int): DialAction? = items.getOrNull(index)

        const val ROOT = "<root>"
        /** 이 시간 안에 다시 열면 직전 묶음으로 돌아온다. */
        const val RESTORE_MS = 20_000L

        /**
         * 항목을 눌렀을 때의 결과. 토글·값 조절([DialAction.keepOpen])은 남는다. 일회성 동작은 닫히지만, [keepAfterAction] 이 켜져 있으면
         * 링을 닫지 않아도 되는 일회성 동작([DialModel.keepableByPref])은 남는다. 다른 화면으로 가는 항목은 늘 닫는다.
         */
        fun outcome(a: DialAction, keepAfterAction: Boolean): ClickOutcome = when {
            a is DialAction.Group -> ClickOutcome.ENTER_GROUP
            a is DialAction.Disabled -> ClickOutcome.EXPLAIN
            a.keepOpen -> ClickOutcome.RUN_STAY
            keepAfterAction && DialModel.keepableByPref(a) -> ClickOutcome.RUN_STAY
            else -> ClickOutcome.RUN_CLOSE
        }
    }
}
