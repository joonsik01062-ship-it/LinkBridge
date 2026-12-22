package app.linkbridge.core

/**
 * 화면 보기 화질 단계(규격 2.40.3). 폰 설정에서 고르고, 시작 요청의 `quality`로 노트북에 전한다.
 * 화질과 속도는 서로 당긴다: 선명할수록 한 장이 커서 와이파이·해독이 더 든다. Rust `lb-net/src/screen_quality.rs`가 같은 이름으로 압축 값을 정한다.
 */
object ScreenQuality {
    const val FAST = "fast"
    const val BALANCED = "balanced"
    const val SHARP = "sharp"
    val ids = listOf(FAST, BALANCED, SHARP)

    /** 모르는 값·없는 값은 균형. */
    fun normalize(id: String?): String = if (id != null && id in ids) id else BALANCED

    fun label(id: String): String = when (normalize(id)) {
        FAST -> "빠르게"
        SHARP -> "선명하게"
        else -> "균형"
    }

    /** 설정 화면의 한 줄 설명. */
    fun hint(id: String): String = when (normalize(id)) {
        FAST -> "화면이 가장 가볍고 빨라요. 글자는 조금 흐릴 수 있어요."
        SHARP -> "멈춘 화면이 가장 선명해요. 와이파이가 느리면 조금 늦을 수 있어요."
        else -> "선명함과 속도의 중간(기본). 움직이면 낮추고 멈추면 선명하게 올려요."
    }

    /** 이 단계에서 요청하는 최대 해상도(노트북 화면이 더 작으면 그 크기). */
    fun maxSize(id: String): Pair<Int, Int> = when (normalize(id)) {
        FAST -> 1920 to 1080
        SHARP -> 3840 to 2160
        else -> 2560 to 1440
    }
}
