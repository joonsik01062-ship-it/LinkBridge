package app.linkbridge.core

import java.io.File

/**
 * 말하는 중에 "이지스"만 듣는 엔진(Vosk 작은 한국어, Apache 2.0)의 규칙.
 * 합성 목소리(espeak-ng)로만 재 보았다: 실제 목소리·스피커 울림에서의 정확도는 모른다.
 */
object StopWordRules {
    const val NAME = "vosk-model-small-ko-0.22"
    const val URL = "https://alphacephei.com/vosk/models/$NAME.zip"
    const val BYTES = 86_914_329L
    const val SHA256 = "eea36124087fed26c59996a4761519458e3bd185e8ea9d9865ad8760c4a1d989"

    /** 비교할 다른 낱말이 없으면 어떤 소리든 "이지스"가 된다(시험 384개 중 378개). */
    const val GRAMMAR = """["이지스","이","그","지","스","이거","있어","지금","안녕","그만","멈춰"]"""
    private const val SURE = 0.9

    /** 말이 안 끊겨도 이 간격마다 판정한다. */
    const val WINDOW_MS = 1500

    /** 모델이 500MB쯤 쓰므로 그보다 넉넉히 남았을 때만 올린다. */
    fun roomFor(availBytes: Long, low: Boolean): Boolean = !low && availBytes >= 1_000_000_000L

    private val WORD = Regex("\\{[^{}]*\\}")
    private val CONF = Regex("\"conf\"\\s*:\\s*([0-9.]+)")
    private val NAMED = Regex("\"word\"\\s*:\\s*\"이지스\"")

    /** 인식기의 마지막 결과(JSON)에 "이지스"가 확실하게 있는가. */
    fun heard(json: String): Boolean = WORD.findAll(json).any { w ->
        NAMED.containsMatchIn(w.value) && (CONF.find(w.value)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0) >= SURE
    }

    /** 제 말이 "이지스"처럼 들릴 수 있으면(이지·이제·리스…) 이 엔진을 켜지 않는다. */
    private val ALIKE = listOf("이지", "이제", "이직", "이집", "리스", "aegis")
    fun safeFor(reply: String): Boolean = reply.filterNot { it.isWhitespace() }.lowercase().let { t -> ALIKE.none { it in t } }

    /** 압축 파일 속 이름이 [root] 밖을 가리키면 null. */
    fun inside(root: File, name: String): File? {
        val f = File(root, name)
        return f.takeIf { it.canonicalPath.startsWith(root.canonicalPath + File.separator) }
    }
}
