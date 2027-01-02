package app.linkbridge.core

import kotlin.math.sqrt

/**
 * 앱이 마이크를 직접 열 때('띵' 없는 듣기) 한마디가 끝난 때를 찾는다(순수). 인식기는 흘려 받는 소리가 끊기기 전에는
 * 끝난 줄 몰라 답을 30초 가까이 안 준다. 16비트 소리 조각을 차례로 [hear]에 넣고 true 가 오면 소리를 그만 보낸다.
 */
class VoiceEndpoint(private val rate: Int = 16_000, floor: Double = LOW) {
    private val raised = floor.coerceIn(LOW, FLOOR_MAX)
    private var noise = Double.MAX_VALUE
    private var voice = 0L
    private var hush = 0L
    private var spoken = 0L
    private var waited = 0L
    /** 가장 큰 말소리(0.2초 이어진 것만, 톡 치는 소리는 뺀다). 옆에서 영상이 나와 조용해지지 않을 때 끝을 가른다. */
    private var peak = 0.0
    private var last = 0.0

    /** 적힌 글이 끝맺은 시킴말이다([quickWords]): 조금만 조용해도 끝낸다. */
    var quick = false

    /** 적힌 글이 "그리고"로 끝났다([dangling]): 뒷말을 더 기다린다. */
    var open = false

    /** 말소리가 나기 시작했다. */
    val started: Boolean get() = voice >= VOICE_MS

    /** 말이 난 뒤 지금까지 조용한 시간(ms). 말하는 중이면 0. */
    val quietMs: Long get() = if (started) hush else 0L

    fun hear(pcm: ByteArray, n: Int): Boolean {
        val count = n / 2
        if (count <= 0) return false
        var sum = 0.0
        for (i in 0 until count) {
            val v = ((pcm[i * 2 + 1].toInt() shl 8) or (pcm[i * 2].toInt() and 0xff)).toShort().toDouble()
            sum += v * v
        }
        val level = sqrt(sum / count)
        val ms = count * 1000L / rate
        // 올린 문턱은 잠깐만: 오래 조용히 기다렸으면 되돌려, 작은 목소리를 계속 놓치지 않게 한다.
        val low = if (waited >= RELAX_MS) LOW else raised
        if (!started) waited += ms
        // 둘레 소리: 더 조용해지면 바로, 시끄러워지면 천천히 따라간다. 마이크가 막 켜질 때의 빈 소리(0)는 빼고 본다.
        val loud = level > (if (noise == Double.MAX_VALUE) low else (noise * OVER).coerceIn(low, HIGH))
        if (level >= 1.0) noise = if (level < noise) level else if (!loud) noise + (level - noise) * RISE else noise
        val held = minOf(level, last)
        last = level
        // 훨씬 큰 소리가 새로 났다(영상 소리 위로 사람이 말을 꺼냈다): 긴 말 제한을 여기서부터 다시 센다.
        if (held > peak * JUMP) spoken = 0
        peak = maxOf(peak * FADE, held)
        // 말이 시작된 뒤에는, 가장 큰 말소리보다 훨씬 작아진 것도 조용한 것이다(내 말은 끝나고 옆 소리만 남았다).
        if (loud && (!started || level > peak * DROP)) { voice += ms; hush = 0 } else hush += ms
        if (voice >= VOICE_MS) spoken += ms
        // 말이 나기 전에 뚝 끊어지는 잡음은 모으지 않는다.
        if (!started && hush >= GAP_MS) voice = 0
        return started && (hush >= (if (quick) QUICK_MS else if (open) OPEN_MS else QUIET_MS) || spoken >= LONG_MS)
    }

    companion object {
        /** 헛소리에 거듭 켜지면 문턱을 올리되 여기까지만: 보통 말소리는 넘는다. */
        const val FLOOR_MAX = 450.0
        const val LOW = 180.0
        private const val RELAX_MS = 20_000L
        private const val OVER = 2.5
        private const val RISE = 0.1
        private const val HIGH = 2_500.0
        /** 이만큼 소리가 나야 말로 친다. */
        private const val VOICE_MS = 200L
        /** 말한 뒤 이만큼 조용하면 끝이다. */
        private const val QUIET_MS = 1_000L
        private const val QUICK_MS = 300L
        private const val OPEN_MS = 2_000L
        private val MORE = Regex("(?:^| )(?:그리고|그다음|그다음에|그러고|그리고 ?나서|그런 ?다음|그런 ?다음에)(?= |$)")

        /** "…해 줘 그리고"처럼 뒷말이 남은 채 쉬는 중인가. */
        fun dangling(text: String): Boolean {
            val t = text.trim().trimEnd('.', ',', '!', '~', ' ')
            return MORE.findAll(t).any { it.range.last == t.lastIndex }
        }
        private const val LONG_MS = 15_000L
        private const val DROP = 0.4
        private const val JUMP = 2.0
        /** 0.1초마다 이만큼 잊는다: 한 번 크게 난 소리에 오래 매이지 않게. */
        private const val FADE = 0.99

        /** 말끝이 이러면 더 이을 말이 거의 없다. "열어"·"해"처럼 "~서/~고"로 이어질 수 있는 끝은 넣지 않는다. */
        private val MOVE_END = Regex("움직여$")
        private val DONE_END = Regex("(?:줘|줘요|주세요|올려|내려|멈춰|넘겨|눌러|키워|줄여|낮춰|높여)$")
        /** 한마디 전체가 이것이면 더 이을 말이 없다. */
        private val WHOLE = Regex("^(?:(?:이지스|노트북) )?(?:다음 ?곡|이전 ?곡|새 ?탭|새 ?창|뒤로 ?가기|일시 ?정지|음소거)$")

        /**
         * 중간 글이 끝맺은 가벼운 시킴말인가. 그러면 0.3초 조용할 때 소리를 끊고 마지막 답 없이 그 글로 한다.
         * 되돌리기 어려운 일, 받아쓸 글, 이어질 수 있는 말은 끝까지 기다린다.
         */
        fun quickWords(text: String): Boolean {
            val t = text.trim().trimEnd('.', '!', '~', ' ')
            // "그리고"를 붙인 말은 더 이을 수 있으니 일찍 끊지 않는다.
            val whole = WHOLE.matches(t)
            if (!(whole || DONE_END.containsMatchIn(t) || MOVE_END.containsMatchIn(t)) || MORE.containsMatchIn(t)) return false
            val said = VoiceName.strip(t)?.rest?.ifEmpty { null } ?: t
            val r = VoiceIntent.parse(said) as? VoiceResult.Do ?: return false
            // "움직여"로 끝나는 말은 마우스를 옮기기만 할 때 일찍 끊는다.
            if (!whole && !DONE_END.containsMatchIn(t) && r.steps.any { it.op != VoiceOp.MOUSE_MOVE && it.op != VoiceOp.MOUSE_CELL }) return false
            return r.steps.none { VoiceIntent.heavy(it) || it.op == VoiceOp.TYPE || it.op == VoiceOp.TRANSLATE }
        }
        private const val GAP_MS = 500L

        /**
         * 적힌 글이 [unchangedMs] 동안 그대로라 마이크를 끊으려 한다. 말소리가 아직 나면([quietMs]가 짧으면) 기다릴 ms,
         * 끊어도 되면 0. 곁의 소리로 조용해지지 않는 곳에서는 [SETTLE_MAX_MS]에 끊는다.
         */
        fun settleWait(quietMs: Long, unchangedMs: Long): Long =
            if (quietMs >= SETTLE_QUIET_MS || unchangedMs >= SETTLE_MAX_MS) 0L else SETTLE_AGAIN_MS
        private const val SETTLE_QUIET_MS = 300L
        private const val SETTLE_MAX_MS = 4_000L
        private const val SETTLE_AGAIN_MS = 200L
    }
}
