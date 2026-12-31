package app.linkbridge.core

/**
 * 받아쓰기: "받아 써" → 윈도우 메모장에 말하는 대로 적고, "그만"에 끝난다(작은 답 창과 다른 것).
 * 하는 동안의 말은 시키는 말로 읽지 않는다("노트북 꺼"도 글자로 적힌다). 있던 op(열기·적기·키)만 쓴다.
 */
object VoiceDictation {
    const val APP = "메모장"
    private val OPEN = VoiceStep(VoiceOp.OPEN, APP)
    private val START = Regex("(?:메모장에)?(?:받아(?:써|적어)(?:줘|줘요|주세요|줄래)?|받아(?:쓰|적)기(?:를)?(?:(?:시작)?(?:해|해줘|해주세요|하자|켜|켜줘)?|시작))")
    private val END = Regex("(?:이제)?(?:그만|그만해|그만해줘|그만해요|그만써|그만써줘|그만받아써|받아(?:쓰|적)기(?:를)?(?:끝|그만|종료|꺼|꺼줘|끝내|끝내줘)|취소)")
    private val LINE = Regex("(?:줄바꿔|줄바꿔줘|줄바꿈|다음줄|엔터)")

    enum class Said { END, LINE, TEXT }

    fun starts(text: String): Boolean = START.matches(VoiceTaught.key(text))

    fun read(text: String): Said = VoiceTaught.key(text).let { if (END.matches(it)) Said.END else if (LINE.matches(it)) Said.LINE else Said.TEXT }

    /** 시작할 때: 메모장을 열고(이미 열려 있으면 앞으로) 새 종이를 편다. 전에 쓰던 글 속에 끼워 적지 않는다. */
    fun open(heard: String) = run(listOf(OPEN, VoiceStep(VoiceOp.HOTKEY, "ctrl+n")), "받아쓰기: 메모장 열기", heard)

    /** 모아 둔 말([pieces], null 은 줄 바꿈)을 적을 일. 한 번에 다 못 담으면 남은 것은 [pieces]에 둔다. */
    fun take(pieces: MutableList<String?>): VoiceResult.Do? {
        if (pieces.isEmpty()) return null
        // 적을 때마다 메모장을 앞으로 가져온다: 사이에 다른 창을 눌렀어도 거기에 적지 않는다.
        val steps = arrayListOf(OPEN)
        val text = StringBuilder()
        val heard = StringBuilder()
        fun flush() {
            var rest = text.toString()
            text.clear()
            while (rest.isNotBlank()) {
                var end = minOf(rest.length, VoiceMessages.MAX_TEXT)
                if (end < rest.length && rest[end - 1].isHighSurrogate()) end--
                steps += VoiceStep(VoiceOp.TYPE, rest.substring(0, end))
                rest = rest.substring(end)
            }
        }
        while (pieces.isNotEmpty()) {
            val p = pieces.first()
            val need = if (p == null) 2 else 1 + (text.length + p.length) / VoiceMessages.MAX_TEXT
            if (steps.size + need > VoiceMessages.MAX_STEPS && steps.size + (if (text.isEmpty()) 0 else 1) > 1) break
            pieces.removeAt(0)
            if (p == null) { flush(); steps += VoiceStep(VoiceOp.KEY, "enter"); heard.append(" ↵") }
            else { text.append(clean(p)).append(' '); heard.append(' ').append(p) }
        }
        flush()
        if (steps.size == 1) return null
        return run(steps.take(VoiceMessages.MAX_STEPS), "받아 적기", heard.toString().trim())
    }

    private fun clean(s: String) = s.replace(Regex("\\s+"), " ").filter { !it.isISOControl() && it !in '\u200B'..'\u200F' && it !in '\u2028'..'\u202E' && it !in '\u2066'..'\u2069' && it != '\uFEFF' }.trim()

    private fun run(steps: List<VoiceStep>, label: String, heard: String) = VoiceResult.Do(steps, List(steps.size) { if (it == 0) label else VoiceIntent.label(steps[it]) }, heard)
}
