package app.linkbridge.core

/**
 * 두벌식 한글 조합기(순수). 노트북의 한글 입력기(IME)는 키를 가로챈 뒤에는 키를 볼 수 없으므로, 폰이 물리 키 코드로 직접 조합한다.
 * 입력은 호환 자모(ㄱㅏ…) 한 글자씩. 결과는 (확정된 글자, 조합 중인 글자)이고, 입력칸에는 `이전 조합 중 글자`를 지우고
 * `확정 + 새 조합 중`을 넣으면 된다. 세벌식·타 언어는 지원하지 않는다.
 */
class HangulComposer {
    class Step(val committed: String, val composing: String)

    private var cho: Char? = null
    private var jung: Char? = null
    private var jong: Char? = null

    val composing: String get() = render()
    val isEmpty: Boolean get() = cho == null && jung == null && jong == null

    private fun render(): String {
        val c = cho
        val j = jung
        return when {
            c != null && j != null -> {
                val ci = CHO.indexOf(c)
                val ji = JUNG.indexOf(j)
                val gi = jong?.let { JONG.indexOf(it) + 1 }?.coerceAtLeast(0) ?: 0 // 0 은 받침 없음
                if (ci < 0 || ji < 0) "" else (0xAC00 + (ci * 21 + ji) * 28 + gi).toChar().toString()
            }
            c != null -> c.toString()
            j != null -> j.toString()
            else -> ""
        }
    }

    private fun take(): String {
        val s = render()
        cho = null; jung = null; jong = null
        return s
    }

    /** 조합 중인 글자를 확정하고 비운다(공백·기호·엔터·한/영 전환 때). */
    fun flush(): Step = Step(take(), "")

    fun input(k: Char): Step {
        if (k in JUNG) return vowel(k)
        if (k in CHO) return consonant(k)
        return Step(take() + k, "")
    }

    private fun consonant(k: Char): Step {
        val c = cho
        val j = jung
        val g = jong
        when {
            c == null && j == null -> { cho = k; return Step("", render()) }
            j == null -> { val done = take(); cho = k; return Step(done, render()) }
            c == null -> { val done = take(); cho = k; return Step(done, render()) } // 홀로 선 모음 뒤
            g == null -> {
                if (k in JONG) { jong = k; return Step("", render()) }
                val done = take(); cho = k; return Step(done, render())
            }
            else -> {
                val d = DOUBLE_JONG[pair(g, k)]
                if (d != null) { jong = d; return Step("", render()) }
                val done = take(); cho = k; return Step(done, render())
            }
        }
    }

    private fun vowel(k: Char): Step {
        val j = jung
        val g = jong
        when {
            j == null -> { jung = k; return Step("", render()) } // 홀소리 홀로 또는 초성 뒤
            g == null -> {
                val d = DOUBLE_VOWEL[pair(j, k)]
                if (d != null) { jung = d; return Step("", render()) }
                val done = take(); jung = k; return Step(done, render())
            }
            else -> {
                // 받침을 다음 글자의 초성으로 넘긴다(겹받침이면 뒤쪽만).
                val split = SPLIT_JONG[g]
                val keep: Char?
                val move: Char
                if (split != null) { keep = split.first; move = split.second } else { keep = null; move = g }
                jong = keep
                val done = take()
                cho = move; jung = k; jong = null
                return Step(done, render())
            }
        }
    }

    /** 마지막 자모 하나를 지운다. 조합 중인 것이 없으면 null(입력칸의 글자 하나를 지우면 된다). */
    fun backspace(): Step? {
        when {
            jong != null -> jong = SPLIT_JONG[jong]?.first
            jung != null -> jung = SPLIT_VOWEL[jung]?.first
            cho != null -> cho = null
            else -> return null
        }
        return Step("", render())
    }

    companion object {
        const val CHO = "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ"
        const val JUNG = "ㅏㅐㅑㅒㅓㅔㅕㅖㅗㅘㅙㅚㅛㅜㅝㅞㅟㅠㅡㅢㅣ"
        private const val JONG = "ㄱㄲㄳㄴㄵㄶㄷㄹㄺㄻㄼㄽㄾㄿㅀㅁㅂㅄㅅㅆㅇㅈㅊㅋㅌㅍㅎ"

        private fun pair(a: Char, b: Char) = "$a$b"
        private val DOUBLE_VOWEL = mapOf(
            "ㅗㅏ" to 'ㅘ', "ㅗㅐ" to 'ㅙ', "ㅗㅣ" to 'ㅚ', "ㅜㅓ" to 'ㅝ', "ㅜㅔ" to 'ㅞ', "ㅜㅣ" to 'ㅟ', "ㅡㅣ" to 'ㅢ',
        )
        private val DOUBLE_JONG = mapOf(
            "ㄱㅅ" to 'ㄳ', "ㄴㅈ" to 'ㄵ', "ㄴㅎ" to 'ㄶ', "ㄹㄱ" to 'ㄺ', "ㄹㅁ" to 'ㄻ', "ㄹㅂ" to 'ㄼ',
            "ㄹㅅ" to 'ㄽ', "ㄹㅌ" to 'ㄾ', "ㄹㅍ" to 'ㄿ', "ㄹㅎ" to 'ㅀ', "ㅂㅅ" to 'ㅄ',
        )
        private val SPLIT_VOWEL = DOUBLE_VOWEL.entries.associate { it.value to (it.key[0] to it.key[1]) }
        private val SPLIT_JONG = DOUBLE_JONG.entries.associate { it.value to (it.key[0] to it.key[1]) }

        /** 영문 자판 위치 → 자모(두벌식). `shift`에서만 달라지는 것은 ㅃㅉㄸㄲㅆㅒㅖ. */
        fun jamoFor(letter: Char, shift: Boolean): Char? {
            val l = letter.lowercaseChar()
            if (shift) {
                when (l) { 'q' -> return 'ㅃ'; 'w' -> return 'ㅉ'; 'e' -> return 'ㄸ'; 'r' -> return 'ㄲ'; 't' -> return 'ㅆ'; 'o' -> return 'ㅒ'; 'p' -> return 'ㅖ' }
            }
            return KEYMAP[l]
        }

        private val KEYMAP = mapOf(
            'q' to 'ㅂ', 'w' to 'ㅈ', 'e' to 'ㄷ', 'r' to 'ㄱ', 't' to 'ㅅ', 'y' to 'ㅛ', 'u' to 'ㅕ', 'i' to 'ㅑ', 'o' to 'ㅐ', 'p' to 'ㅔ',
            'a' to 'ㅁ', 's' to 'ㄴ', 'd' to 'ㅇ', 'f' to 'ㄹ', 'g' to 'ㅎ', 'h' to 'ㅗ', 'j' to 'ㅓ', 'k' to 'ㅏ', 'l' to 'ㅣ',
            'z' to 'ㅋ', 'x' to 'ㅌ', 'c' to 'ㅊ', 'v' to 'ㅍ', 'b' to 'ㅠ', 'n' to 'ㅜ', 'm' to 'ㅡ',
        )
    }
}
