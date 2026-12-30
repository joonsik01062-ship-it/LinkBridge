package app.linkbridge.core

/** "내가 방금 뭐라고 했어"처럼 나눈 말을 묻는 말. 작은 AI에게 맡기면 지어내서, 메모리에 있는 말로만 답한다([PhoneAiBrain]). */
object VoiceRecall {
    enum class Ask { /** 내가 한 말. */ SAID, /** 누가 한 말인지 가리지 않고 물었다. */ BOTH, /** 시킨 일. */ DID }

    private const val LEAD = "^(?:(?:야|근데|그럼|그리고|혹시|너|이지스야?)(?=.))*"
    private const val WHEN = "(?:지금까지|여태까지|여태|이때까지|처음부터|오늘|방금전에|방금|금방|아까|좀전에|조금전에|전에)"
    private const val ME = "(?:내가|제가|나는|난|나)"
    private const val TALK = "(?:얘기|이야기|말씀|말)"
    private const val END = "(?:좀)?(?:말해봐|말해줘|말해|알려줘|알아|알고있어|기억해|기억나|기억하니|기억하고있어)?(?:요)?$"
    private const val WHAT = "(?:뭐야|뭔데|뭐였지|뭐였어|뭐였더라|뭐지|뭐더라|뭐게|무엇이야|뭐|뭔지)?"
    private const val SAYS = "(?:(?:뭐라고|뭐라|뭐랬|뭐라구)(?:했|그랬)?(?:더라|지|어|니|는지|게)?|(?:무슨|어떤)$TALK(?:을|를)?(?:했|한|했었)(?:더라|지|어|니|는지)?)"

    private val SAID = listOf(
        Regex("$LEAD(?:$WHEN)?$ME(?:$WHEN)*(?:너한테)?$SAYS$END"),
        Regex("$LEAD(?:$WHEN)+$ME$SAYS$END"),
        Regex("$LEAD(?:$ME)?(?:$WHEN)*(?:$ME)?(?:한|했던|말한|말했던|얘기한|얘기했던|이야기한)(?:$TALK|거|것|게|건)(?:들)?(?:이|가|은|는|을|를)?(?:다|전부)?$WHAT$END"),
        Regex("$LEAD(?:$ME|내)$TALK(?:은|을|를)?(?:다)?(?:기억해|기억나|기억하니|기억하고있어|기억못해)(?:요)?$"),
    )
    /** 주어 없는 "방금 뭐라고 했어": 누가 한 말인지 모른다. */
    private val BOTH = listOf(
        Regex("$LEAD(?:$WHEN)+(?:우리(?:가)?)?$SAYS$END"),
        Regex("$LEAD(?:우리(?:가)?)(?:$WHEN)*(?:$SAYS|(?:무슨|뭔)$TALK(?:을|를)?(?:나눴|했)(?:지|어|더라)?)$END"),
        Regex("$LEAD(?:$WHEN)+(?:우리(?:가)?)?(?:나눈)$TALK(?:이|은)?$WHAT$END"),
    )
    private val DID = Regex("$LEAD(?:$ME)?(?:$WHEN)*(?:$ME)?(?:너한테)?(?:(?:뭐|뭘|무엇을|무슨일|무슨거)(?:을|를)?(?:시켰|시킨)(?:더라|지|어|는지|거야)?|시킨(?:일|거|것)(?:이|은|가)?$WHAT)$END")

    fun of(text: String): Ask? {
        val q = text.filter { it.isLetterOrDigit() }
        return when {
            q.isEmpty() || q.length > 30 -> null
            DID.matches(q) -> Ask.DID
            // "내가 … 했어"가 먼저다: 앞의 것일수록 누구의 말인지 분명하다.
            SAID.any { it.matches(q) } -> Ask.SAID
            BOTH.any { it.matches(q) } -> Ask.BOTH
            else -> null
        }
    }

    private const val NAME_MAX = 40
    private fun q(s: String) = "“" + (if (s.length > NAME_MAX) s.take(NAME_MAX) + "…" else s) + "”"

    /** [said]=사용자가 한 말(오래된 것부터), [replied]=마지막으로 한 대답, [did]=시킨 일. */
    fun answer(ask: Ask, said: List<String>, replied: String?, did: List<String>): String = when {
        ask == Ask.DID -> if (did.isEmpty()) "제가 기억하는 동안에는 시키신 일이 없습니다." else "시키신 일은 ${did.joinToString(", ") { q(it) }}입니다. 마지막 것이 가장 나중 일입니다."
        said.isEmpty() -> "제가 기억하는 말씀은 없습니다."
        ask == Ask.BOTH && replied != null -> "마지막으로 하신 말씀은 ${q(said.last())}이고, 제 대답은 “$replied”였습니다."
        said.size == 1 -> "${q(said[0])}라고 하신 것 하나를 기억합니다."
        else -> "제가 기억하는 말씀은 ${said.joinToString(", ") { q(it) }}입니다. 마지막 것이 가장 나중에 하신 말씀입니다."
    }
}
