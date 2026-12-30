package app.linkbridge.core

/** 고쳐 주면 기억하기: "아니야, 내 말은 ○○" → 다음부터 그 말은 ○○로 듣는다. 순수 함수와 폰에만 두는 목록. */
object VoiceTaught {
    data class Word(val said: String, val meant: String)

    private const val MAX = 50
    private const val MAX_LEN = 60

    private val FIX = Regex("^\\s*(?:이지스(?:야)?[\\s,.!]*)?(?:(?:그게 )?아니(?:야|요|라|고)?|틀렸어)[\\s,.!]*(?:내|제) ?말은[\\s,]*(.+?)[\\s.!~]*$")
    private val TAIL = Regex("\\s*(?:(?:이)?라고(?: 했어| 한 거야)?|(?:이)?란 말이야|말이야|(?:이)?야)$")
    /** 비밀로 보이는 말: 배우지도, 오늘 한 일에 담지도 않는다. */
    private val SECRET = Regex("비밀|비번|암호|패스워드|password|인증 ?번호|계좌|카드 ?번호|주민 ?(?:등록)?번호|\\d{6,}")
    private val RISKY = Regex("삭제|지우|지워|없애|보내|전송|결제|구매|주문|송금|이체|종료|끄기|꺼|저장 ?안|버리|확인|^(?:네|예)$|동의|delete|send|pay|buy|remove", RegexOption.IGNORE_CASE)

    /** 비교용: 이름("이지스")을 떼고 글자와 숫자만. */
    fun key(text: String): String = (VoiceName.strip(text)?.rest?.ifEmpty { null } ?: text).filter { it.isLetterOrDigit() }.lowercase()

    /** 고쳐 주는 말이면 ○○로 볼 수 있는 글들(앞의 것부터 해 본다). 아니면 빈 목록. */
    fun correction(text: String): List<String> {
        val x = FIX.matchEntire(text)?.groupValues?.get(1) ?: return emptyList()
        return listOf(x, x.replace(TAIL, "")).filter { it.isNotBlank() }.distinct()
    }

    fun secret(text: String): Boolean = SECRET.containsMatchIn(text.lowercase())

    /** 지우기·보내기·결제·끄기일 수 있는 일: 배운 말로는 묻지 않고 하지 않는다. 무엇이 눌릴지 모르는 것도 여기에 든다. */
    fun weighty(steps: List<VoiceStep>): Boolean = steps.any { s ->
        VoiceIntent.heavy(s) || when (s.op) {
            VoiceOp.TAB_CLOSE, VoiceOp.CLICK_N, VoiceOp.MARK, VoiceOp.CLICK_NEAR, VoiceOp.CLICK_COLOR, VoiceOp.MOUSE, VoiceOp.SEND_FILE -> true
            VoiceOp.KEY -> s.s == "enter" || s.s == "delete" || s.s == "backspace" || s.s == "space"
            VoiceOp.EDIT -> s.s == "cut"
            VoiceOp.CLICK -> RISKY.containsMatchIn(s.s.orEmpty())
            else -> false
        }
    }

    /** 입력 글이 든 일. */
    fun typing(steps: List<VoiceStep>): Boolean = steps.any { it.op == VoiceOp.TYPE || it.op == VoiceOp.TRANSLATE }

    /** 배운 말 목록. [load]·[save]는 폰의 저장소. */
    class Book(private val load: () -> String?, private val save: (String) -> Unit) {
        fun all(): List<Word> = load().orEmpty().split('\n').mapNotNull { l -> l.split('\t').takeIf { it.size == 2 }?.let { Word(it[0], it[1]) } }

        fun find(text: String): Word? { val k = key(text); return if (k.isEmpty()) null else all().firstOrNull { key(it.said) == k } }

        /** 배웠으면 true. 비밀 같은 말, 너무 긴 말, 같은 말은 배우지 않는다. */
        fun add(said: String, meant: String): Boolean {
            val a = clean(said); val b = clean(meant)
            if (key(a).isEmpty() || key(b).isEmpty() || key(a) == key(b) || a.length > MAX_LEN || b.length > MAX_LEN || secret(a) || secret(b)) return false
            write((listOf(Word(a, b)) + all().filter { key(it.said) != key(a) }).take(MAX))
            return true
        }

        fun remove(said: String) = write(all().filter { it.said != said })

        private fun clean(s: String) = s.replace('\t', ' ').replace('\n', ' ').trim()
        private fun write(l: List<Word>) = save(l.joinToString("\n") { "${it.said}\t${it.meant}" })
    }
}
