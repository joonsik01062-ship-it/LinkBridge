package app.linkbridge.core

/**
 * 노트북의 작은 답 창(`VOICE_NOTE`, 직접 연결 전용, features `voice_note`)에 보낼 것.
 * '소리로 대답'을 껐을 때만 답 글을 보내고, 듣는 동안에는 가끔 "듣고 있어요"를 보내 노트북이 영상 소리를 주의할 수 있게 한다.
 * 글은 저장·기록하지 않는다.
 */
object VoiceNote {
    const val FEATURE = "voice_note"
    const val BEAT_MS = 20_000L
    private const val MAX = 1200
    // 노트북 창이 보이는 길이와 같다(voice_note.rs MAX).

    fun text(s: String): ByteArray = Json.Obj(linkedMapOf<String, Json>("text" to Json.Str(clip(s)))).toBytes()

    fun listening(on: Boolean): ByteArray = Json.Obj(linkedMapOf<String, Json>("listening" to Json.Bool(on))).toBytes()

    private const val HEARD = "들은 말: "
    private const val DOING = "하는 중…"
    private const val HEARD_MAX = 200

    private fun short(s: String): String {
        val line = s.replace('\n', ' ')
        if (line.length <= HEARD_MAX) return line
        return line.take(if (line[HEARD_MAX - 1].isHighSurrogate()) HEARD_MAX - 1 else HEARD_MAX) + "…"
    }

    private fun clip(s: String): String {
        if (s.length <= MAX) return s
        val end = if (s[MAX - 1].isHighSurrogate()) MAX - 1 else MAX
        return s.take(end) + "…"
    }

    /** 무엇을 언제 보낼지. 상태가 바뀔 때마다, 그리고 듣는 동안 [BEAT_MS]마다 [next]를 부른다. */
    class Sender {
        private var on = false
        private var beatAt = 0L
        private var shown = ""

        /** 폰 화면에 보이는 것을 빠뜨리지 않는다: 들은 말, 답([reply]), 일마다의 결과([detail]), 알림 줄([status]). 같은 말은 한 번만. */
        fun next(on: Boolean, speak: Boolean, reply: String, now: Long, heard: String = "", busy: Boolean = false, status: String = "", detail: List<String> = emptyList()): List<ByteArray> {
            val lines = mutableListOf<String>()
            for (x in listOf(reply) + detail + status) if (x.isNotBlank() && lines.none { x in it }) { lines.removeAll { it in x }; lines.add(x) }
            if (busy) lines.add(DOING)
            val view = if (heard.isBlank()) lines.joinToString("\n") else (listOf(HEARD + short(heard)) + lines).joinToString("\n")
            val out = mutableListOf<ByteArray>()
            if (on != this.on || (on && now - beatAt >= BEAT_MS)) {
                this.on = on
                beatAt = now
                out.add(listening(on))
            }
            if (speak) {
                // 소리를 다시 켰으면 떠 있던 창을 치운다.
                if (shown.isNotEmpty()) out.add(text(""))
                shown = ""
            } else if (view != shown) {
                // 빈 답(다음 명령을 하는 중)은 창을 그대로 둔다. 같은 답이 다시 오면 새로 보낸다.
                if (view.isNotEmpty()) out.add(text(view))
                shown = view
            }
            return out
        }
    }
}
