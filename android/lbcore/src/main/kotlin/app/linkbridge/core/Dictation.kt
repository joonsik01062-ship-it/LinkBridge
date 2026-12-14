package app.linkbridge.core

/**
 * 속삭임 받아쓰기의 글 다듬기(순수 규칙). 폰 음성 인식기가 준 글을 이어 붙이고, 말로 하는 편집을 처리한다.
 *  - "줄 바꿔"·"줄바꿈"·"엔터": 그 자리에 줄바꿈.
 *  - "지워"·"지워 줘"·"방금 거 지워"·"다 지워": 방금 말한 덩어리 / 전체를 지움(말한 문장이 이 말뿐일 때만).
 * 말투를 고치거나 존댓말로 다듬는 일은 하지 않는다(AI 필요, 미구현). 인식기를 쓰는 안드로이드 쪽 코드는 앱에 있다.
 */
object Dictation {
    /** 덩어리 목록. "\n"인 덩어리는 줄바꿈이다. */
    data class State(val parts: List<String> = emptyList()) {
        val text: String
            get() = buildString {
                parts.forEachIndexed { i, p ->
                    if (i > 0 && p != "\n" && parts[i - 1] != "\n") append(' ')
                    append(p)
                }
            }
        val isEmpty get() = parts.isEmpty()
    }

    private val NEWLINE = Regex("(?:줄\\s*바꿔(?:\\s*줘)?|줄\\s*바꿈(?:\\s*해(?:\\s*줘)?)?|엔터)")
    private val UNDO = setOf("지워", "지워줘", "지워 줘", "방금거지워", "방금 거 지워", "방금 말한 거 지워", "앞에거지워", "앞에 거 지워", "취소")
    private val CLEAR = setOf("다지워", "다 지워", "전부 지워", "전체 지워", "모두 지워")

    private fun norm(s: String) = s.trim().trimEnd('.', '!', '?', ' ').lowercase()

    /** 인식된 한 번의 말([spoken])을 [s]에 반영한다. */
    fun feed(s: State, spoken: String): State {
        val t = spoken.trim()
        if (t.isEmpty()) return s
        val n = norm(t)
        if (n in CLEAR) return State()
        if (n in UNDO) return State(s.parts.dropLast(1))
        val parts = s.parts.toMutableList()
        var last = 0
        for (m in NEWLINE.findAll(t)) {
            val before = t.substring(last, m.range.first).trim()
            if (before.isNotEmpty()) parts += before
            parts += "\n"
            last = m.range.last + 1
        }
        val tail = t.substring(last).trim()
        if (tail.isNotEmpty()) parts += tail
        return State(parts)
    }

    /** 사용자가 글을 직접 고친 뒤: 고친 글 전체를 한 덩어리로 본다. */
    fun edited(text: String): State = if (text.isEmpty()) State() else State(listOf(text))

    /** 노트북에 보낼 수 있는가(길이·문자). 끝의 줄바꿈은 떼지 않는다. */
    fun sendable(s: State): Boolean = QuickMessages.validText(s.text)
}
