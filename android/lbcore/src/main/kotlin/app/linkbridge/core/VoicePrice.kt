package app.linkbridge.core

/**
 * 최저가 찾기: "갤럭시 버즈3 최저가 찾아 줘" → 노트북이 다나와에서 찾아 가장 싼 값을 말한다(op `price`).
 * 물건 이름과 "최저가"(또는 "제일 싼 거")를 함께 말했을 때만 잡는다. 다른 사이트("네이버에서 …")나 "이 페이지에서 …"는 건드리지 않는다.
 */
object VoicePrice {
    private const val CHEAP = "(?:최저 ?가(?: ?격)?|(?:제일|가장) ?(?:싼|저렴한) ?(?:거|것|가격|곳|데)(?: ?가격)?)"
    private const val ASK = "(?: ?(?:를|을|로|는|은|가|이))?(?: ?좀)?" +
        "(?: ?(?:(?:찾아|알아|검색|말해|알려|조회|비교|확인)(?: ?해)? ?(?:봐 ?)?(?:줘|줘요|주세요|줄래|줄래요|주라|달라|봐|봐요)?|(?:찾아|알아)보기|찾기|검색해|얼마(?:야|예요|에요|인지(?: ?알려 ?줘)?)?|뭐야|뭔지(?: ?알려 ?줘)?|어디야|부탁해|부탁해요))?"
    private val AFTER = Regex("^(.+?)(?:의)? ?$CHEAP$ASK$")
    private val BEFORE = Regex("^(?:(?:최저 ?가|(?:제일|가장) ?(?:싼|저렴한))(?: ?로)?) (.+?)(?: ?(?:를|을))?(?: ?좀)? ?(?:(?:찾아|알아|검색|알려)(?: ?해)? ?(?:봐 ?)?(?:줘|줘요|주세요|줄래|봐)?)$")
    /** 물건 이름 없이 "최저가 찾아 줘": '최저가'라는 말을 검색하지 않고 이름을 묻는다. */
    private val BARE = Regex("^$CHEAP$ASK$")
    private const val NAME_ASK = "어떤 물건인지 이름을 함께 말해 주세요. “에어팟 프로 최저가 찾아 줘”처럼요."
    private val SITE = Regex("^다나와(?: ?에서)? ")
    /** "검색해 줘 겨울 패딩 최저가"의 앞 "검색해 줘", 부른 이름: 물건 이름이 아니다. */
    private val LEAD = Regex("^(?:(?:이지스(?:야)?|검색(?: ?해 ?(?:줘요?|주세요)?)?) )+")
    /** "네이버 … 최저가 검색해 줘": 그 사이트에서 검색하라는 말이다. */
    private val ON_SITE = Regex("^(?:네이버|구글|다음|유튜브|쿠팡) ")
    private val ELSE = Regex("에서|(?:열어|켜|들어가)서|들어가고|검색 ?창|(?:^| )(?:페이지|화면)(?: |$)|(?:열|켜|닫|끄|들어가|틀)고(?: |$)|(?:열어|켜|들어가|틀어)서(?: |$)")
    private val NO = Regex("지 ?(?:마|말)|말고|안 ?(?:돼|되)|하지 ?않")
    private val POINTING = Regex("^(?:이거|그거|저거|이것|그것|저것|이 ?상품|이 ?물건|그 ?상품|그 ?물건|상품|물건)?$")
    private val HEAD = Regex("^(?:(?:아|어|음|야|자|저기|그럼|혹시|나|좀) )+")

    /** "지금 탭에서 카드 최저가": 열린 화면에서 고르는 것은 못 한다. 그 말을 통째로 검색하지 않고 되는 말을 알려 준다. */
    private val HERE = Regex("^(?:현재|지금|이|여기) ?(?:(?:보고 있는|보는|열린|켜진) )?(?:탭|페이지|화면|창|사이트)?에(?:서| 있는| 뜬) .*$CHEAP")
    private const val HERE_SAY = "지금 화면에서 가장 싼 것을 고르는 건 아직 못 해요. “에어팟 프로 최저가 찾아 줘”처럼 물건 이름을 말하면 다나와에서 찾아요."

    fun read(raw: String): VoiceResult? {
        val t = raw.trim().replace(Regex("[\"'“”‘’…~!?.,]+"), " ").replace(Regex("\\s+"), " ").trim().replace(HEAD, "")
        if (t.length > 80 || NO.containsMatchIn(t)) return null
        val said = t.replace(SITE, "").replace(LEAD, "")
        if (ON_SITE.containsMatchIn(said) && "검색" in t) return null
        if (HERE.containsMatchIn(said)) return VoiceResult.Unknown(raw, emptyList(), HERE_SAY)
        if (BARE.matches(said)) return VoiceResult.Unknown(raw, emptyList(), NAME_ASK)
        val x = (BEFORE.find(said) ?: AFTER.find(said))?.groupValues?.get(1)?.trim() ?: return null
        val name = x.replace(Regex(" (?:좀|지금|요즘)$"), "")
        if (ELSE.containsMatchIn(name)) return null
        if (POINTING.matches(name)) return VoiceResult.Unknown(raw, emptyList(), NAME_ASK)
        val step = VoiceStep(VoiceOp.PRICE, name)
        if (name.length < 2 || !VoiceMessages.validStep(step)) return null
        return VoiceResult.Do(listOf(step), listOf(VoiceIntent.label(step)), raw)
    }
}
