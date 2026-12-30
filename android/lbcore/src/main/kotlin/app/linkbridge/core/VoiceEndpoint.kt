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

    /** 지금까지 배운 둘레 소리 크기(아직 모르면 null). */
    val room: Double? get() = noise.takeIf { it != Double.MAX_VALUE }

    /** 말소리가 나기 시작했다. */
    val started: Boolean get() = voice >= VOICE_MS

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
        if (loud) { voice += ms; hush = 0 } else hush += ms
        if (voice >= VOICE_MS) spoken += ms
        // 말이 나기 전에 뚝 끊어지는 잡음은 모으지 않는다.
        if (!started && hush >= GAP_MS) voice = 0
        return started && (hush >= QUIET_MS || spoken >= LONG_MS)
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
        private const val LONG_MS = 15_000L
        private const val GAP_MS = 500L
    }
}
