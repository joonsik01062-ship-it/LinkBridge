package app.linkbridge.core

/**
 * 폰 글자 칸에서 바뀐 만큼만 노트북에 보내는 계산(순수). 노트북의 글 커서는 방금 친 글 끝에 있다고 본다:
 * 앞부분이 같은 곳까지는 두고, 그 뒤의 옛 글자 수만큼 ⌫, 그다음 새 글자를 친다.
 * 한글 조합(ㅎ→하→한)과 자동완성 교체가 같은 방식으로 처리된다. 글자는 코드 포인트 단위(이모지를 반으로 자르지 않는다).
 */
object TypingDiff {
    /** 노트북이 한 번에 받는 글 길이(`text` 이벤트). */
    const val MAX_TEXT = 256
    /** 입력 묶음 하나에 담는 이벤트 수(규격 2.7). */
    const val MAX_EVENTS = 32

    sealed class Op {
        object Backspace : Op()
        object Enter : Op()
        object Tab : Op()
        data class Text(val s: String) : Op()
    }

    /** 노트북에 이미 [sent] 가 쳐 있을 때 [now] 와 같게 만드는 동작(순서대로). */
    fun diff(sent: String, now: String): List<Op> {
        var i = 0
        while (i < sent.length && i < now.length && sent[i] == now[i]) i++
        // 이모지(서로게이트 쌍) 중간에서 갈라지면 앞으로 물러난다.
        if (i > 0 && Character.isHighSurrogate(sent[i - 1])) i--
        val out = ArrayList<Op>()
        repeat(sent.codePointCount(i, sent.length)) { out.add(Op.Backspace) }
        out.addAll(type(now.substring(i)))
        return out
    }

    /** 글을 처음부터 치는 동작: 줄바꿈·탭은 키로, 그 밖의 제어 문자는 버리고, 긴 글은 [MAX_TEXT] 이하로 나눈다. */
    fun type(s: String): List<Op> {
        val out = ArrayList<Op>()
        val run = StringBuilder()
        fun flush() { if (run.isNotEmpty()) { out.add(Op.Text(run.toString())); run.setLength(0) } }
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            i += Character.charCount(cp)
            when {
                cp == '\n'.code -> { flush(); out.add(Op.Enter) }
                cp == '\t'.code -> { flush(); out.add(Op.Tab) }
                Character.isISOControl(cp) -> {}
                else -> {
                    if (run.length + Character.charCount(cp) > MAX_TEXT) flush()
                    run.appendCodePoint(cp)
                }
            }
        }
        flush()
        return out
    }

    fun event(op: Op): Json.Obj = when (op) {
        Op.Backspace -> ScreenMessages.key("Backspace")
        Op.Enter -> ScreenMessages.key("Enter")
        Op.Tab -> ScreenMessages.key("Tab")
        is Op.Text -> ScreenMessages.text(op.s)
    }

    /** 보낼 묶음들(순서 유지, 묶음마다 [MAX_EVENTS] 이하). */
    fun batches(ops: List<Op>): List<List<Json.Obj>> = ops.map { event(it) }.chunked(MAX_EVENTS)
}
