package app.linkbridge.core

/** 못 알아들으면 후보 2개: 소리가 비슷한 아는 말을 고른다. 고르는 것은 사람이고, 지우기·보내기·결제·끄기는 후보에 넣지 않는다. */
object VoiceGuess {
    /** 못 알아들었다고 할 말에 쓰는 닮은 정도. */
    const val UNKNOWN = 0.55
    /** 잡담으로 넘기려던 말에 쓰는 닮은 정도(영상 소리에 후보가 뜨지 않게 더 높다). */
    const val IGNORED = 0.75

    private const val MAX_LEN = 20
    private val NOT = Regex("지 ?마|말고|않|\\?")

    private val base: List<String> by lazy { safe((VoicePractice.STEPS.map { it.say } + VoiceIntent.EXAMPLES.flatMap { it.items }).distinct()) }

    private fun safe(l: List<String>) = l.filter { x ->
        val r = VoiceIntent.parse(x) as? VoiceResult.Do
        r != null && !VoiceTaught.weighty(r.steps) && !VoiceTaught.typing(r.steps)
    }

    /** [heard]와 닮은 말 최대 2개. [more]=배운 말의 뜻. */
    fun two(heard: String, min: Double, more: List<String> = emptyList()): List<String> {
        val h = sounds(VoiceTaught.key(heard))
        if (h.isEmpty() || heard.length > MAX_LEN || NOT.containsMatchIn(heard)) return emptyList()
        return (safe(more) + base).distinct().map { it to like(h, sounds(VoiceTaught.key(it))) }
            .filter { it.second >= min && it.second < 1.0 }.sortedByDescending { it.second }.take(2).map { it.first }
    }

    /** 한글은 자모로 풀어 비교한다("유투부"와 "유튜브"가 가깝게). */
    private fun sounds(s: String): String = buildString {
        for (c in s) if (c in '가'..'힣') {
            val n = c - '가'
            append('ᄀ' + n / 588); append('ᅡ' + n % 588 / 28); if (n % 28 > 0) append('ᆧ' + n % 28)
        } else append(c)
    }

    private fun like(a: String, b: String): Double {
        if (b.isEmpty()) return 0.0
        var row = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val next = IntArray(b.length + 1); next[0] = i
            for (j in 1..b.length) next[j] = minOf(row[j] + 1, next[j - 1] + 1, row[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            row = next
        }
        return 1.0 - row[b.length].toDouble() / maxOf(a.length, b.length)
    }
}
