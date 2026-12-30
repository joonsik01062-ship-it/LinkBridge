package app.linkbridge.core

import java.time.LocalDateTime

/** "오늘 뭐 했지": 오늘 시킨 일만 폰에 그날 동안 둔다. 비밀로 보이는 말과 입력 글은 담지 않는다. */
object VoiceToday {
    private const val MAX = 100
    private val ASK = Regex("(?:(?:그럼|근데)?오늘(?:내가|제가)?(?:너한테)?(?:(?:뭐|뭘|무슨일)(?:을|를)?(?:했|시켰)(?:지|어|더라|는지|니)?|(?:한|시킨)(?:일|거|것)(?:들)?(?:은|이)?(?:뭐(?:야|지)?)?)(?:알려줘|보여줘|말해줘)?)")

    fun asks(text: String): Boolean = ASK.matches(VoiceTaught.key(text))

    /** 담아도 되는 것만. [said]=시킬 때 들은 말. */
    fun keep(said: String, steps: List<VoiceStep>): List<String> =
        if (VoiceTaught.secret(said)) emptyList()
        else steps.filter { !VoiceTaught.typing(listOf(it)) && it.op != VoiceOp.LOOK }.map { VoiceIntent.label(it) }.filter { !VoiceTaught.secret(it) }

    /** 첫 줄은 날짜. 날이 바뀌면 처음 읽을 때 지운다. */
    class Book(private val load: () -> String?, private val save: (String) -> Unit, private val now: () -> LocalDateTime) {
        fun list(): List<String> {
            val l = load().orEmpty().split('\n').filter { it.isNotEmpty() }
            if (l.isEmpty()) return emptyList()
            if (l.first() != now().toLocalDate().toString()) { clear(); return emptyList() }
            return l.drop(1)
        }

        fun add(labels: List<String>) {
            if (labels.isEmpty()) return
            val t = now()
            val time = "%02d:%02d".format(t.hour, t.minute)
            val all = (list() + labels.map { "$time ${it.replace('\n', ' ')}" }).takeLast(MAX)
            save((listOf(t.toLocalDate().toString()) + all).joinToString("\n"))
        }

        fun clear() = save("")
    }
}
