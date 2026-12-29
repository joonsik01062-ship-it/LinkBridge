package app.linkbridge.core

import app.linkbridge.core.VoiceWords.Kind
import app.linkbridge.core.VoiceWords.Type
import app.linkbridge.core.VoiceWords.V

/**
 * 말로 조작의 사람 말투 읽기(순수 함수). [VoiceIntent.strict]가 못 알아들었거나 군말이 이름·찾을 말에 섞였을 때만 부른다.
 *
 * - 고쳐 말하기: "A 아니 B"는 B만. B에 빠진 대상·동사는 A에서 물려받는다. "됐어·하지 마"로 끝나면 아무것도 안 한다.
 * - 줄임말: "유튭 ㄱㄱ", "복붙", "배속 땡겨"를 아는 말로 바꾼다.
 * - 돌려 말하기: "무엇이 어떻다"([mood])를 할 일로 바꾼다. **까닭을 떼고 남은 말이 통째로 맞을 때만** 한다.
 *   남는 말이 하나라도 있으면("친구 화면이 너무 어두워") 하지 않는다.
 *
 * 되돌리기 어려운 일([VoiceIntent.heavy])은 하지 않는다. 다만 고쳐 말하며 "창을 닫으라고"처럼 또렷이 시킨 닫기와, "누가 못 보게 해 놔"(화면 잠그기)는 한다.
 */
internal object VoiceSense {
    private fun p(s: String) = Regex(s.replace("_", "\\s?"))
    private fun rx(s: String) = VoiceIntent.rx(s)
    private fun st(op: VoiceOp, s: String? = null, n: Int? = null) = listOf(VoiceStep(op, s, n))
    private const val MAX = 16

    /** [first]=엄격하게 읽은 결과. 바꿀 것이 없으면 null. */
    fun read(raw: String, first: VoiceResult, ctx: VoiceContext): VoiceResult? {
        if (first is VoiceResult.Cancel || first is VoiceResult.StopListening) return null
        if (first is VoiceResult.Do && !odd(raw, first)) return null
        val text = raw.replace(Regex("[\"'“”‘’…~!,]+|[.](?=\\s|$)"), " ").replace(Regex("\\s+"), " ").trim()
        val w = text.split(" ")
        if (text.isEmpty() || w.size > MAX || w.any { it.length > 30 }) return null
        val said = Said(ctx, (first as? VoiceResult.Do)?.steps)
        // 끝까지 듣지 못한 말로는 고쳐 말하기·돌려 말하기를 하지 않는다. 뒤에 "아니"가 올 수 있다.
        if (ctx.light) return null
        val told = first is VoiceResult.Unknown && first.say != null // 알아들었지만 못 하는 까닭이 있다
        val r = if (told && w.none { it in MARK || it.endsWith("말고") }) null else said.fix(w)
        if (r != null) return when (r) {
            is Out.Steps -> said.done(r.s, raw)
            Out.Nothing -> VoiceResult.Ignore(raw)
            Out.Ask -> VoiceResult.Unknown(raw, emptyList())
        }
        if (told || text.endsWith("?")) return null
        said.any(text)?.let { return said.done(it, raw) }
        if (first is VoiceResult.Do && first.steps.any { t -> t.op in NAMED && t.s!!.substringAfter('\n').let { x -> x.split(" ").any { it in MARK_IN } || t.op == VoiceOp.OPEN && STATED.containsMatchIn(x) } }) return VoiceResult.Unknown(raw, emptyList())
        if (first is VoiceResult.Do) return if (first.steps.any { it.op == VoiceOp.SEARCH_ON && it.s!!.substringAfter('\n').matches(START) }) VoiceResult.Unknown(raw, listOf("뒤로 감아"), "아직 못 하는 말이에요: 영상 처음부터 다시 틀기") else null
        VAGUE.firstOrNull { it.first.matches(text.replace(" ", "")) }?.let { return VoiceResult.Unknown(raw, it.second) }
        return null
    }

    private val START = Regex("(?:(?:이|그|저|지금|방금|아까) )?(?:영상 |동영상 |노래 |거 )?처음부터(?: 다시)?")
    /** 무엇이 그런지 말하지 않아 두 가지로 들리는 말: 하지 않고 고르게 한다. */
    private val VAGUE = listOf(
        Regex("(?:너무|왜이렇게|좀|진짜)*(?:어두워|어둡다|어둡네|어두운데)") to listOf("화면 밝게 해 줘"),
        Regex("(?:너무|왜이렇게|좀|진짜)*(?:느려|느리다|느리네)") to listOf("영상 빠르게", "새로고침"),
        Regex("(?:하나도|잘|너무)*(?:안보여|안보이네|안보인다)") to listOf("화면 확대", "화면 밝게 해 줘"),
        Regex("(?:너무|왜이렇게)(?:커|크다|크네)") to listOf("소리 줄여", "화면 축소"),
    )

    /**
     * 마지막 문지기: 할 일은 나왔지만 이름·찾을 말·쓸 글이 말의 부스러기이거나 다른 시킨 일을 삼켰으면 하지 않고 되묻는다.
     * 맞는 뜻을 짐작해 고치지 않는다. 모름이 엉뚱한 실행보다 낫다.
     */
    fun sure(raw: String, r: VoiceResult): VoiceResult {
        if (r !is VoiceResult.Do) return r
        val t = raw.replace(Regex("[\"'“”‘’…~!?.,]+"), " ").replace(Regex("\\s+"), " ").trim()
        for (s in r.steps) if (s.op == VoiceOp.OPEN) near(s.s ?: "")?.let { return VoiceResult.Unknown(raw, listOf("$it 열어 줘")) }
        return if (r.steps.any { doubt(t, it) } || twice(t, r.steps)) VoiceResult.Unknown(raw, emptyList()) else r
    }

    /** "이지스 이 노래 처음부터 틀어 줘": 부른 이름까지 붙여 찾을 말로 만들지 않는다. */
    fun restart(s: VoiceStep) = s.op == VoiceOp.SEARCH_ON && START.matches(s.s!!.substringAfter('\n').substringAfter(' '))

    private fun doubt(t: String, s: VoiceStep): Boolean {
        val x = (s.s ?: return false).substringAfter('\n')
        return when (s.op) {
            VoiceOp.TYPE -> x.startsWith("다시 ") && Regex("(?:지우|없애|삭제하)고 다시 ").containsMatchIn(t)
            VoiceOp.CLICK -> WAIT.containsMatchIn(x)
            VoiceOp.TRANSLATE -> THING.containsMatchIn(x) && Regex("(?:뭐|무엇|뭔|어떻게)\\S*(?: \\S+)?$").containsMatchIn(t)
            VoiceOp.OPEN -> SCRAP.matches(x) || SWALLOWED.containsMatchIn(x)
            VoiceOp.SEARCH, VoiceOp.SEARCH_ON -> SCRAP.matches(x) || SWALLOWED.containsMatchIn(x) || UMM.containsMatchIn(x) || told(t, x) ||
                GROPE.containsMatchIn(t) && (Regex("^(?:아|어|음|그|저) ").containsMatchIn(x) || s.op == VoiceOp.SEARCH && t.split(" ").any { it.endsWith("에서") && site(it.removeSuffix("에서")) != null }) ||
                s.op == VoiceOp.SEARCH_ON && NTH.matches(x) && t.startsWith(x)
            else -> false
        }
    }
    /** "찾아봐야겠다"에서 떨어져 나온 말끝. */
    private val SCRAP = Regex("(?:봐|해)?(?:야겠다|야겠어|야겠네|야지|야 ?돼|야 ?되는데|야 ?하는데|볼까|볼래|보자)")
    /** "화면 뜨면 다음도": 기다렸다 누르라는 말이 단추 이름에 섞였다. */
    private val WAIT = Regex("(?:^| )(?:창|화면|메뉴|팝업|그거|그게|버튼)?(?:이|가)? ?(?:뜨면|나오면|나타나면|보이면|열리면|바뀌면|생기면) ")
    private val THING = Regex("(?:화면|창|자막|버튼|검색|번역|저장|음량|볼륨|고침|이름|말|뜻)이$")
    /** 창·소리를 다루라는 말이 이름에 들어갔다. "소리 끄고 보는 영상"은 꾸미는 말이라 둔다. */
    private val SWALLOWED = Regex("(?:^| )(?:창|탭|소리|볼륨|음량|밝기|화면|영상|자막|프로그램|앱)(?:들)?(?:은|는|을|를|도|이)? (?:\\S+ ){0,2}(?:닫|끄|켜|열|내리|올리|줄이|키우|멈추|낮추|높이|숨기|치우)고 (?!\\S+[는은] )")
    private val UMM = Regex("^(?:아|어|음|저기) (?:그|저|음|어|아) ")
    private val GROPE = Regex("(?:^| )(?:뭐더라|뭐였더라|뭐였지|뭐지|뭐라 ?하지|뭐냐)(?= )")
    /** "두 번째 형상": 차례를 말했으니 찾을 말이 아니라 화면에 있는 것이다. 사이트를 대고 말하면("유튜브에서 두 번째 달") 찾을 말이다. */
    private val NTH = Regex("(?:첫|두|세|네|다섯|여섯|마지막|[1-9]) ?번째 \\S+")
    /** "검색 잘하는 사람이 코딩도 잘한대": 찾을 말이 아니라 이야기다. 시키는 말이 뒤에 없을 때만. */
    private fun told(t: String, x: String): Boolean {
        if (!t.endsWith(x) || ' ' !in x) return false
        val a = x.getOrNull(x.length - 2) ?: return false
        return x.endsWith("대") && a in '가'..'힣' && (a - '가') % 28 == 4 || Regex("(?:더라|더라고|거든|잖아|[었았했렸웠졌갔왔봤였됐났랐](?:어|다|네|대))$").containsMatchIn(x)
    }
    /** "새 탭 새 탭 하나만": 더듬은 것인지 두 번인지 모른다. */
    private fun twice(t: String, s: List<VoiceStep>) = s.zipWithNext().any { (a, b) -> a == b && a.op == VoiceOp.TAB_NEW } && Regex("(?:^| )(새 ?(?:탭|창)) \\1(?: |$)").containsMatchIn(t)
    /** 두 글자 이름은 소리 하나만 달라도 다른 프로그램일 수 있어 열지 않고 묻는다("크룸"→크롬). */
    private fun near(x: String): String? = if (x.length != 2 || VoiceWords.known(x) != null) null else VoiceWords.twin(x)?.name

    /** 실행은 되지만 군말이나 고쳐 말한 것이 이름·찾을 말·쓸 글에 섞여 들어간 듯한가. */
    private fun odd(raw: String, r: VoiceResult.Do): Boolean {
        val s = r.steps
        if (s.any { it.op == VoiceOp.TRANSLATE || it.op == VoiceOp.FIND }) return false
        if (s.any { it.op == VoiceOp.TYPE }) return RETYPE.containsMatchIn(raw) || s.count { it.op == VoiceOp.TYPE } > 1 && s.last().let { it.op == VoiceOp.TYPE && it.s!!.length > 2 && it.s.endsWith("도") }
        val names = s.mapNotNull { it.s?.takeIf { _ -> it.op in NAMED }?.substringAfter('\n') }
        return names.any { x -> x.split(" ").let { l -> l.any { it in MARK_IN } || l[0] in FEEL && l.size > 1 || l.zipWithNext().any { (a, b) -> a == b && VoiceWords.known(a) != null || (a.length == 1 || VoiceWords.known(a) == null) && b.length > a.length && b.startsWith(a) && VoiceWords.known(b) != null } } || MIXED.containsMatchIn(x) } || s.any { it.op == VoiceOp.OPEN && VoiceWords.known(it.s!!) == null && STATED.containsMatchIn(it.s) } ||
            s.any { it.op == VoiceOp.CLICK && BUTTON_TOO.containsMatchIn(it.s ?: "") } || TOPIC.containsMatchIn(raw) || s.any { it.op == VoiceOp.SEARCH } && names.any { x -> x.split(" ").any { site(it) != null } }
    }
    private val NAMED = setOf(VoiceOp.OPEN, VoiceOp.SEARCH, VoiceOp.SEARCH_ON, VoiceOp.CLICK, VoiceOp.WIN_GO, VoiceOp.WIN_LEFT, VoiceOp.WIN_RIGHT, VoiceOp.WIN_MIN, VoiceOp.WIN_MAX, VoiceOp.TAB_GO)
    private val MARK_IN = setOf("아니", "아니다", "아냐")
    /** 프로그램 이름이 아니라 "무엇이 어떻다": "사이트가 먹통이네". */
    private val STATED = Regex("^(?:이 )?(?:사이트|페이지|화면|창|영상|소리|자막|탭)(?:이|가|은|는) \\S")
    private val RETYPE = Regex("(?:써|적어|쳐|입력해) ?(?:줘|주세요|봐)? (?:(?:아|음|어) )?아니(?:다|야)? \\S")
    private val MIXED = Regex("^(?:뜨면|나오면|나타나면) |뭐라고 ?했|뭐라 ?그랬|이나 (?:볼까|들을까|보자|듣자|볼래|들을래)|^(?:(?:이|그|저|지금|방금|아까) )?(?:영상 |동영상 |노래 |거 )?처음부터(?: 다시)?$|(?:왼쪽|오른쪽)(?:에|으로)? \\S+(?:은|는)$")
    private val FEEL = setOf("궁금한데", "심심한데", "심심해", "심심하니까", "배고픈데", "피곤한데", "졸린데", "우울한데", "지루한데", "답답한데", "모르겠는데", "모르겠어", "까먹었는데", "헷갈리는데", "무서운데", "급한데", "갑자기", "숙제인데", "숙제해야되는데", "궁금해서", "심심해서")
    private const val BUTTONS = "확인|취소|닫기|저장|다음|이전|로그인|로그아웃|가입|동의|완료|보내기|전송|등록|검색|적용|시작|구독|좋아요|댓글|공유|예|네|아니요|계속|건너뛰기|버튼"
    private val BUTTON_TOO = Regex("(?:$BUTTONS)도$")
    private val TOPIC = Regex("^(?:(?:있잖아|저기|그|그거|음|어) )*(\\S+(?: \\S+){0,2}?) ?(?:있지|있잖아|있거든|있는데) (?:그거|그걸|거기)(?: 하나만| 좀)* (?=\\S)")

    /** "네입어에" → 네이버. 소리가 이어져 적힌 이름. */
    private fun site(word: String): String? {
        val m = Regex("^(.{2,6}?)(에서|에다가|에다|에)$").find(word) ?: return null
        val x = m.groupValues[1]
        if (VoiceWords.known(x) != null) return null
        return (VoiceWords.known(liaison(x)) ?: SLANG_NAME[x]?.let { VoiceWords.known(it) })?.takeIf { it.search }?.let { it.name + m.groupValues[2] }
    }
    private val SLANG_NAME = mapOf("유툽" to "유튜브", "유툽브" to "유튜브", "유튭" to "유튜브", "너튜브" to "유튜브", "구글링" to "구글", "넵버" to "네이버")
    /** 받침을 뒤 글자의 빈 첫소리로 넘긴다: 네입어 → 네이버. */
    private fun liaison(s: String): String {
        val c = s.toCharArray()
        val first = mapOf(1 to 0, 4 to 2, 7 to 3, 8 to 5, 16 to 6, 17 to 7, 19 to 9, 22 to 12)
        for (i in 0 until c.size - 1) if (c[i] in '가'..'힣' && c[i + 1] in '가'..'힣') {
            val a = c[i] - '가'; val b = c[i + 1] - '가'
            val f = first[a % 28]
            if (f != null && b / 588 == 11) { c[i] = '가' + a - a % 28; c[i + 1] = '가' + f * 588 + b % 588 }
        }
        return String(c)
    }

    // ── 줄임말·받아 적기 ──

    private val ALIAS: List<Pair<Regex, String>> = listOf(
        p("(?<=^|\\s)(?:유툽브?|유튭|너튜브)(?=\\s|에|은|는|을|를|켜|$)") to "유튜브", p("(?<=^|\\s)(?:브코|븨코)(?=\\s|를|$)") to "브이에스코드", p("(?<=^|\\s)(?:넷플릭|넷플)(?=\\s|에|$)") to "넷플릭스",
        p("(?:스샷|스크린샷|캡처|캡쳐)(?:_(?:좀|하나|하나만|한_?장|한_?장만|한_?번|한_?번만))+$") to "화면 캡처해", p("(?:스샷|캡처|캡쳐)_(?:ㄱㄱ|고고|가자|부탁)$") to "화면 캡처해",
        p("(?<=^|\\s)복붙(?:_?(?:해|좀_해|하기))?(?=$|\\s|줘)") to "복사하고 붙여넣어", p("^(?:이거|요거|이것)(?:를|을)?_복사하고 붙여넣어") to "복사하고 붙여넣어", p("(붙여넣어)(?: ?줘)?_(?:이거|요거)$") to "$1",
        p("(소리|볼륨|음량|밝기)(?:를|을|좀|_좀)*_(?:이빠이|만땅|만땅으로|풀로|풀|맥스로|최고로|있는_?대로)_(?:좀_)?(?:올려|키워|높여|해|틀어|채워)") to "$1 최대로 해",
        p("^(?:영상_|동영상_)?(?:배속|속도)(?:를|을|좀|_좀|더|_더)*_(?:땡겨|당겨|땡기자|당기자)") to "영상 빠르게 해", p("(?<=^|\\s)음소(?:고|기|겨|가|꺼|구|꼬)(?=\\s|해|$)") to "음소거",
        p("_(?:연타로?|연달아|연속으로|연속|다다닥)_(?=\\S*_?번)") to " ", p("(?<=^|\\s)(?:ㅇㅇ|ㅋ+|ㅎ+|ㅠ+)(?=\\s|$)") to "",
        // 함께·도
        p("(?<=^|\\s)(소리|볼륨|음량|밝기|화면|자막|글씨|영상|속도)(?:도|은|는|까지)_(?:같이|함께|마저|덩달아)?_?(?=\\S)") to "$1 ", p("(소리|볼륨|음량|밝기)_(?:같이|함께)_") to "$1 ",
        p("(?:뜨면|나오면|나타나면|나오거든)_(?=\\S+_?(?:도_)?(?:눌러|누르|클릭))") to "", p("(?<=^|\\s)((?:$BUTTONS))도_(?=눌러|누르|클릭)") to "$1 ",
        // 이어지는 일
        p("((?:첫|두|세|네|다섯|[1-5])_?번째)_?(?:거|것|영상)?(?:를|을)?_전체_?화면으로_(?:보자|봐|틀어|보여|볼래|켜|재생해)") to "$1 거 누르고 전체 화면", p("(?<=^|\\s)(옆|다음|이전)_탭(?:을|은|도)?_새로_?고침") to "$1 탭으로 가고 새로고침",
        p("(?:방금|아까)_(?:지운|쓴|한|고친|바꾼|적은|친|써_?놓은)_?(?:거|것|글)(?:를|을|만)?_(?=되돌리|되돌려)") to "", p("(?<=^|\\s)(?:댓글|설명|본문|밑|아래|맨_?밑)_?(?:까지|쪽으로|쪽까지|있는_?데까지)_(?:좀_)?(?=내려|내리)") to "아래로 ",
        p("(?<=\\S )(?:친구|엄마|아빠|\\S+(?:한테|에게))_(?:좀_)?(?:보여_?주게|보내_?주게|보내게|보여_?주려고|보내려고|자랑하게)_(?=\\S)") to "",
        p("마지막_글자(?:를|만)?_") to "글자 ", p("(?<=^|\\s)(한|두|세)_배속으로_가자") to "$1 배속으로 해", p("(배속|속도)(?:으로|로)_(?:가자|보자|듣자|하자|봐|볼래)") to "$1으로 해",
        p("(?<=^|\\s)(?:맨_?)?꼭대기(?:로|까지)_(?:좀_)?(?:가자|가|올라가자|올려|올라가)") to "맨 위로 가", p("^(?:아까_거_|영상_|이제_|자_)*(?:이어서|마저|계속)_(?:보자|보기|봐야지|듣자|보자고|봅시다)$") to "계속 재생해",
        p("(?<=^|\\s)(?:들가|드가)(?=자|줘|_줘|$|\\s)") to "들어가", p("(?<=켜|해|열어|틀어|눌러)_?바$") to " 봐", p("(탭)_(?:하나_)?(?:파|까)(?:_?줘)?$") to "$1 열어 줘", p("(?<=\\S)_구글링_?(?:좀_)?(?:해|ㄱㄱ)") to " 구글에서 검색해",
        p("(?<=돌아|_뒤로_|_앞으로_|초_뒤로_|초_앞으로_)갔다가_") to "가고 ", p("(?<=^|\\s)(소리|볼륨|음량|밝기)(?:이랑|랑|하고|과|와)_(소리|볼륨|음량|밝기)(?:도|를|을)?(?:_둘_?다|_다|_모두|_같이|_좀)*_(줄여|키워|올려|내려|낮춰|높여)") to "$1 $3 $2 $3",
    )
    private val GO = Regex("^(.+?) ?(?:ㄱㄱ+|고고|ㄱ|가즈아)(?:싱|요)?$")
    private val MAYBE = Regex("(\\S+?)(?:이나|나) (?:볼까|들을까|보자|듣자|볼래|들을래|한번 볼까)(?: (?=틀|켜|재생)|$)")
    private fun alias(t0: String): String {
        var t = t0
        GO.find(t)?.let { m -> t = m.groupValues[1].let { a -> if (VoiceWords.heard(a) != null || a in SLANG_NAME) "$a 열어" else "$a 해" } }
        MAYBE.find(t)?.let { m -> if (m.groupValues[1].let { it.endsWith("영상") || it.endsWith("노래") || it.endsWith("음악") || it.endsWith("뮤비") }) t = t.replaceRange(m.range, m.groupValues[1] + " " + if (m.range.last + 1 >= t.length) "틀어 줘" else "") }
        for ((r, to) in ALIAS) t = r.replace(t, to)
        t = t.split(" ").joinToString(" ") { site(it) ?: it }
        // "유튜브는 내려놔": 사이트는 이름만으로는 창이 아니다.
        Regex("(?<=^|\\s)(\\S+?)(?:은|는|도)? (?:좀 )?(?:내려 ?놔|내려 ?둬)(?= |$)").find(t)?.let { m -> VoiceWords.known(m.groupValues[1])?.let { k -> if (k.type == Type.SITE || k.type == Type.APP) t = t.replaceRange(m.range, "${k.name} 창 내려") } }
        return t.replace(Regex("\\s+"), " ").trim()
    }

    // ── 군말·더듬기 ──

    private const val HUM = "음+|어+|아+|에|흠|엄|으음"
    private val PAD = p("(?<=^|\\s)(?:그_?뭐냐|그_?뭐지|그_?뭐더라|그_?뭐야|뭐더라|뭐지|뭐냐|그니까|그러니까|그러니깐|있잖아|저기|거시기|그게|막|내_?말은|아무튼|암튼|맞다|$HUM)(?=\\s|$)")
    private fun plainer(t: String): String {
        val a = PAD.replace(t, " ").replace(Regex("\\s+"), " ").trim().split(" ")
        val out = ArrayList<String>()
        for ((i, x) in a.withIndex()) {
            val next = a.getOrNull(i + 1)
            if ((x == "그" || x == "저") && (next == x || !VoiceTidy.pointing(next))) continue
            if (next != null && (x == next || x.length <= 2 && next.length > x.length && next.startsWith(x) && (x.length == 1 && x !in setOf("새", "이", "한", "두", "세", "네") || VoiceWords.known(next) != null && VoiceWords.known(x) == null))) continue
            // "첫 번째 첫 번째"
            if (i + 3 < a.size && x == a[i + 2] && next == a[i + 3]) { continue }
            if (out.isNotEmpty() && x == out.last()) continue
            out += x
        }
        return out.joinToString(" ")
    }

    private sealed class Out { class Steps(val s: List<VoiceStep>) : Out(); object Nothing : Out(); object Ask : Out() }

    private val MARK = setOf("아니", "아니다", "아니야", "아냐", "아니지", "아니라", "아니고", "아차")
    /** 다 물리는 끝말. */
    private val DROP = Regex("(?:^| )(?:됐어|됐다|됐고|관둬|그만둬|냅둬|놔둬|하지 ?마|하지 ?말자|안 ?해도 ?돼|안 ?할래|취소해?|괜찮아|없던 ?(?:일|걸)로 ?해|\\S+지 ?(?:마|말자|말아)) ?(?:요|줘|라|봐|세요)?$")
    private val NOT_DO = Regex(" (?:\\S+지(?:는|도)? ?말고)$")
    private val TELL_ME = listOf(Regex("([가-힣])으라(?:고|니까|구)(?:요)?$") to "$1아", Regex("(닫|열|찾|놓|감)으라고$") to "$1아", Regex("(켜|꺼|내려|올려|줄여|키워|눌러|틀어|멈춰|보내|띄워|가|해) ?(?:달라고|달라니까|라니까|라고)(?:요)?$") to "$1", Regex("끄라(?:고|니까)$") to "꺼", Regex("켜라(?:고|니까)$") to "켜", Regex("(내리|올리|줄이|키우|누르|멈추)라(?:고|니까)$") to "$1기")
    private val WRITES = Regex("(?:써|적어|쳐|입력해|타이핑해) ?(?:줘|주세요|봐|줄래)?$")
    private val PLACE = Regex("^(\\S+(?: \\S+)?(?:에서|에다가|에다|에)) (?=\\S)")
    private val HEAD_NOUN = Regex("(?:노래|음악|영상|뉴스|탭|창|폴더|버튼|사이트|거|날씨|맛집|강의|신곡)$")
    private val SIDE = Regex("왼쪽|오른쪽|위쪽|아래쪽|위|아래|밑|앞|뒤|다음|이전")
    private const val COUNT = "(?:[0-9]+|[영일이삼사오육칠팔구십백]{1,4}|한|두|세|네|다섯|여섯|일곱|여덟|아홉|열|첫)"
    private val COUNTED = Regex("$COUNT ?(?:초|분|번째|번|칸|줄|배속|퍼센트|프로|개)(?= |$|으로|로|에)|$COUNT(?=(?:으로|로)(?: |$))")

    /** [wrong]=군말이 섞인 채 읽힌 것. 이것이 다시 나오면 못 읽은 것으로 친다. */
    private class Said(val ctx: VoiceContext, val wrong: List<VoiceStep>?) {
        private val seen = HashMap<String, List<VoiceStep>?>()
        fun done(s: List<VoiceStep>, raw: String) = VoiceResult.Do(s, s.map { VoiceIntent.label(it) }, raw)

        /** 엄격하게 읽어 바로 되는 것만. [close]면 이름을 대거나 "창"이라고 말한 닫기까지. */
        private fun strict(t: String, close: Boolean = false): List<VoiceStep>? {
            if (t.isBlank()) return null
            val s = seen.getOrPut(t) { (VoiceIntent.strict(listOf(t), ctx) as? VoiceResult.Do)?.steps } ?: return null
            if (s.any { VoiceIntent.heavy(it) && !(close && it.op == VoiceOp.WIN_CLOSE) }) return null
            if (s == wrong || s.any { it.op in NAMED && (it.s ?: "").substringAfter('\n').split(" ").let { l -> l.size > 1 && l[0] in FEEL } } || s.any { it.op == VoiceOp.OPEN && VoiceWords.known(it.s ?: "") == null || it.op == VoiceOp.SEARCH_ON && START.matches(it.s!!.substringAfter('\n')) }) return null
            return s
        }

        private val closes = Regex("(?:창|\\S{2,})(?:을|를|은|는)? (?:좀 )?(?:닫|꺼|끄)")
        private fun one(t: String): List<VoiceStep>? {
            val c = closes.containsMatchIn(t)
            strict(t, c)?.let { return it }
            val a = alias(t)
            if (a != t) strict(a, c)?.let { return it }
            return mood(a, false)
        }

        /** 끝에서 한 말만 남긴다. 고쳐 말한 것이 아니면 null. */
        fun fix(w0: List<String>): Out? {
            val t0 = w0.joinToString(" ")
            val typed = Regex("라고 ?(?:좀 )?(?:써|적|쳐|입력|타이핑)").containsMatchIn(t0)
            if (typed && !RETYPE.containsMatchIn("$t0 ")) return null
            // "켜 줘 … 됐어 켜지 마", "꺼 아니야 끄지 마"
            if (w0.size > 2) DROP.find(t0)?.let { m ->
                val head = t0.substring(0, m.range.first)
                if (Regex("(?:줘|려|켜|꺼|해|어|아|워|여|춰|겨)(?: |$)").containsMatchIn(head)) return Out.Nothing
            }
            if (w0.size > 2 && w0.last() in setOf("아니다", "아니야", "아냐") && Regex("(?:줘|려|켜|꺼|해|어|아|워|여|춰|겨)(?: |$)").containsMatchIn(w0.dropLast(1).joinToString(" "))) return Out.Nothing
            var t = t0
            while (true) { val m = NOT_DO.find(t) ?: break; t = t.substring(0, m.range.first) }
            for ((r, to) in TELL_ME) if (r.containsMatchIn(t)) { t = r.replace(t, to); break }
            val w = t.split(" ")
            val strong = (w.size - 2 downTo 1).firstOrNull { w[it] in MARK || w[it].endsWith("말고") || it + 1 < w.size - 1 && w[it] == "잘못" && w[it + 1].startsWith("말했") }
            if (strong != null) {
                var b = strong + (if (w[strong] == "잘못") 2 else 1)
                while (b < w.size - 1 && (w[b] in MARK || w[b] in setOf("그냥", "그게", "음", "어", "아", "야", "참", "그"))) b++
                var a = w.subList(0, strong)
                var not = false
                if (w[strong].endsWith("말고")) {
                    // "위 말고", "닫지 말고", "네이버말고": 버리는 말도 뗀다.
                    not = w[strong - (if (w[strong] == "말고") 1 else 0)].let { it.endsWith("지") || it.endsWith("지말고") }
                    a = if (w[strong] == "말고") a.dropLast(1) else a
                    if (w[strong] == "말고" && a.size + 1 >= 2 && w[strong - 1] in setOf("거", "것", "노래", "영상")) a = a.dropLast(1)
                }
                val left = plainer(a.joinToString(" ").replace(Regex(" (?:아니|아니다|아니야|아냐)$"), "").let { x -> if (x in MARK) "" else x }.replace(Regex(" (?:잠깐|잠깐만|참|맞다|에이)$"), ""))
                val right = plainer(w.subList(b, w.size).joinToString(" "))
                // "유튜브 열지 말고 네이버 검색해"는 두 가지 일이라 짐작하지 않는다. "소리 끄지 말고 줄여"는 같은 대상이다.
                val s = if (not && verbAt(right.split(" "))?.first != 0) null else join(last(left), right)
                if (s != null) return Out.Steps(s)
                return if (w[strong].endsWith("말고")) null else if (strict(left) != null && right.split(" ").size <= 4) Out.Ask else null
            }
            // "저장하고 꺼 아 저장만 해", "밝게 해 줘 아 너무 밝을라나 그냥 조금만 밝게"
            for (i in w.size - 2 downTo 1) {
                val just = w[i] == "그냥" && i >= 2 && w.subList(1, i).any { it in setOf("아", "음", "어", "에이") }
                val only = i > 1 && w[i - 1] in setOf("아", "음", "에이", "어") && w[i].length > 2 && w[i].endsWith("만") && w[i] != "조금만" && w[i] != "하나만"
                if (!just && !only) continue
                val left = plainer(w.subList(0, i).joinToString(" "))
                if (!Regex("(?:줘|려|켜|꺼|해|어|아|워|여|춰)(?: |$)").containsMatchIn(left)) continue
                val right = if (just) w.subList(i + 1, w.size).joinToString(" ") else (listOf(w[i].dropLast(1)) + w.subList(i + 1, w.size)).joinToString(" ")
                join(last(left), plainer(right))?.let { return Out.Steps(it) }
            }
            if (typed) return null
            TOPIC.find(t0)?.let { m -> one(plainer(m.groupValues[1]) + " " + t0.substring(m.range.last + 1))?.let { return Out.Steps(it) } }
            val x = plainer(t)
            if (x != t0) {
                one(x)?.let { return Out.Steps(it) }
                if (Regex("(?:그거|저거|이거)(?: 좀)? (?:켜|열어|눌러|틀어|찾아) ?(?:줘|봐)?$").containsMatchIn(x) && t0 != t0.replace(Regex("뭐더라|뭐였더라|생각 ?안 ?나"), "")) return Out.Ask
            }
            turned(x)?.let { return Out.Steps(it) }
            return null
        }

        /** "A 아니 B 아니 C"의 A 쪽에서는 마지막 것만 본다. */
        private fun last(a: String): String { val w = a.split(" "); val i = w.indexOfLast { it in MARK }; return if (i < 0) a else w.drop(i + 1).joinToString(" ").ifEmpty { a } }

        /** 끝의 동사가 시작하는 낱말 자리: "소리 올려 줘" → 1. 동사가 없으면 null. */
        private fun verbAt(w: List<String>): Pair<Int, V>? {
            for (i in w.indices) VoiceWords.forms[w.subList(i, w.size).joinToString("")]?.let { return i to it.v }
            // "검색해 줘", "실행해"
            for (i in w.indices) { val x = w.subList(i, w.size).joinToString(""); for ((n, v) in VoiceWords.nounVerbs + listOf("검색" to V.FIND, "저장" to V.DO, "캡처" to V.DO)) if (x.startsWith(n) && (x == n || VoiceWords.forms[x.removePrefix(n)]?.v == V.DO)) return i to v }
            return null
        }

        /** 뒷말 [b]에 모자란 것을 앞말 [a]에서 물려받아 한다. */
        private fun join(a: String, b0: String): List<VoiceStep>? {
            if (b0.isEmpty()) return null
            val b = alias(b0)
            val aw = a.split(" ").filter { it.isNotEmpty() }; val bw = b.split(" ")
            val av = verbAt(aw); val bv = verbAt(bw)
            val verb = av?.let { aw.drop(it.first).joinToString(" ") }
            val what = (if (av == null) aw else aw.take(av.first)).joinToString(" ")
            // 뒷말이 동사뿐: 대상은 앞에서.
            if (bv?.first == 0 || Regex("(?:조금만?|좀|더|살짝|그냥| )*(?:크게|작게|밝게|어둡게|빠르게|느리게|위로|아래로)(?: 해)?(?: ?줘| ?봐)?").matches(b)) {
                if (what.isNotEmpty()) {
                    // "소리 크게 아니 작게": 앞의 어찌말은 버리고 무엇(소리)만 물려받는다.
                    val ww = what.split(" ")
                    for (i in ww.size downTo 1) one(ww.take(i).joinToString(" ") + " " + b)?.let { return it }
                    if (Regex("^(?:소리|볼륨|음량|밝기|화면|영상|자막|글씨|글자|창|탭)").containsMatchIn(what)) return null
                }
                else if (av != null && av.second in setOf(V.CLOSE, V.HIDE, V.DOWN, V.MORE) && bv?.second in setOf(V.DOWN, V.HIDE, V.MORE, V.LESS)) strict("창 " + b.replace(Regex("^내려 ?(?:놔|둬)$"), "내려"))?.let { return it }
            }
            val place = PLACE.find(a)?.groupValues?.get(1)?.takeIf { x -> VoiceWords.known(x.replace(Regex("(?:에서|에다가|에다|에)$"), "")) != null }
            if (place != null && bv != null && bv.first > 0 && PLACE.find(b) == null && (bv.second in setOf(V.FIND, V.PLAY, V.WRITE, V.INPUT, V.HIT))) strict("$place $b")?.let { return it }
            if (WRITES.containsMatchIn(b) && b.contains("라고")) return strict(b)
            one(b)?.let { s -> if (bv != null || s.none { it.op in NAMED && it.op != VoiceOp.OPEN }) return s }
            if (bv != null && av == null) for (i in minOf(3, aw.size - 1) downTo 1) strict(aw.take(i).joinToString(" ") + " " + b)?.let { s -> if (s.none { it.op in NAMED }) return s }
            if (bv != null && !(bv.second in setOf(V.DO, V.GO, V.CHANGE) && Regex("(?:으로|로) ").containsMatchIn(b))) return null
            // 뒷말에 동사가 없다: 앞말의 그 자리만 바꾼다.
            val np = b.replace(Regex(" ?(?:으로|로) ?(?:하자|해|해 ?줘|가자|할래|할게|바꿔 ?줘|부탁해)$"), "").replace(Regex("(?:이요|요|이야)$"), "").replace(Regex("^(.{2,}?)로$"), "$1").trim()
            if (np.isEmpty() || np.split(" ").size > 5) return null
            COUNTED.find(b)?.let { n -> COUNTED.findAll(a).lastOrNull()?.let { m -> if ((n.value.last() == m.value.last()) || n.value.length < 3) one(a.replaceRange(m.range, n.value))?.let { return it } } }
            SIDE.find(np)?.takeIf { it.range.first == 0 && np.length <= it.value.length + 2 }?.let { n -> SIDE.findAll(a).lastOrNull()?.let { m -> val x = a.replaceRange(m.range, n.value); (one(x) ?: strict("창 $x") ?: strict("창 ${n.value}으로 보내").takeIf { verb != null && av.second == V.SEND })?.let { return it } } }
            if (SIDE.matches(np.removeSuffix("으로").removeSuffix("로")) && what.isNotEmpty()) one("$what $b")?.let { return it }
            if (verb == null) return null
            val rest = if (place != null) what.removePrefix(place).trim() else what
            HEAD_NOUN.find(rest)?.let { h -> if (!np.endsWith(h.value)) strict(listOfNotNull(place, np, h.value, verb).joinToString(" "))?.let { return it } }
            return strict(listOfNotNull(place, np, verb).joinToString(" "))
        }

        /** "찾아 줘 고양이 짤", "이거 멈춰 봐 영상": 시키는 말이 앞에 왔다. */
        private fun turned(t: String): List<VoiceStep>? {
            val m = Regex("^(?:(?:이거|그거|좀) )*(?:(\\S+)(?: 하나| 좀)* )??((?:켜|열어|틀어|찾아|검색해|눌러|멈춰|띄워|꺼|키워|줄여|올려|내려) ?(?:줘|봐|줘봐|주세요)) (?:(?:그|저) )?(\\S+(?: \\S+){0,3})$").find(t) ?: return null
            val (_, a, v, n) = m.groupValues
            if (a.isNotEmpty() && a !in setOf("이거", "그거", "좀") && !n.endsWith(a) || verbAt(n.split(" ")) != null || Regex("(?:다|요|네|어|아|해|지|야|까|냐|니|데|서|고|래|게)$").containsMatchIn(n)) return null
            return strict("$n $v")?.takeIf { s -> s.none { it.op == VoiceOp.CLICK } || v.startsWith("눌러") }
        }

        // ── 까닭 떼기 · 이어 시키기 ──

        fun any(t: String): List<VoiceStep>? {
            TWO.find(t)?.let { m -> pair(m)?.let { return it } }
            sideBySide(t)?.let { return it }
            typed(t)?.let { return it }
            one(t)?.let { return it }
            // "하나도 안 들려 소리가 너무 작아": 같은 뜻을 두 번 말했다.
            t.split(" ").let { w -> for (i in 1 until w.size) { val a = mood(w.take(i).joinToString(" "), true) ?: continue; if (a == mood(w.drop(i).joinToString(" "), true)) return a } }
            around(alias(t))?.let { return it }
            return chain(alias(t).split(" "), 0)
        }

        /** 앞뒤의 까닭을 떼고 남은 말이 통째로 맞을 때만. */
        private fun around(t: String): List<VoiceStep>? {
            val w = t.split(" ")
            if (GUARD.containsMatchIn(t) || TOLD.containsMatchIn(w.last()) || w.any { it in MARK || it.endsWith("말고") }) return null
            // "소리가 너무 커서 놀랐어": 지난 이야기다.
            if (Regex("[랐렸웠졌혔꼈쳤났찼](?:어|다|네|어요)$").containsMatchIn(w.last())) return null
            val n = w.size
            for (cut in 1 until n) for (i in cut downTo 0) {
                val tail = cut - i
                if (tail > 4 || i > 9) continue
                val before = w.subList(0, i); val after = w.subList(n - tail, n); val core = w.subList(i, n - tail)
                if (!why(before) || !why(after)) continue
                if (core.size == 1 && core[0].length < 2) continue
                val c = core.joinToString(" ")
                mood(c, true)?.let { return it }
                if (c.length > 2 && (tail == 0 || Regex("(?:줘|봐|놔|둬|해|려|여|워|켜|꺼|춰|겨|자)$").containsMatchIn(core.last())) && (before.isEmpty() || before.size > 1 || before[0].length > 2)) strict(c)?.let { s -> if (tail == 0 && s.any { it.op == VoiceOp.CLICK || it.op == VoiceOp.SEARCH && core.size < 3 } || c.replace(" ", "") in BARE) null else s }?.let { return it }
            }
            return null
        }
        private fun why(w: List<String>): Boolean {
            if (w.isEmpty()) return true
            val x = w.joinToString(" ")
            return WHY.containsMatchIn(w.last()) && !Regex("(?:라고|냐고|다고|(?<![볼을할갈잘쓸])래|대|지 ?마|말고)$").containsMatchIn(x) && w.none { it in MARK } && !left(w) && strict(x) == null && mood(x, false) == null
        }

        /** 까닭이 아니라 앞에 시킨 일이다("주소 복사해서 …"): 떼면 하나를 빼먹는다. */
        private fun left(w: List<String>) = w.any { x -> Regex("(?:복사|저장|검색|캡처|선택|실행|종료|재생|클릭)(?:하고|해서|한)$").containsMatchIn(x) || VoiceWords.forms[x]?.let { it.kind == Kind.LINK && it.v != V.DO } == true }

        /** "음소거하고 유튜브는 내려놔": 한쪽이 돌려 한 말이라 통째로는 못 읽은 것. */
        private fun chain(w: List<String>, depth: Int): List<VoiceStep>? {
            if (depth > 4 || GUARD.containsMatchIn(w.joinToString(" "))) return null
            for (i in 1 until w.size) {
                val end = w[i - 1]
                val f = (1..end.length).firstNotNullOfOrNull { VoiceWords.forms[end.substring(it - 1)] }
                if (f?.kind != Kind.LINK) continue
                val head = w.subList(0, i).joinToString(" ")
                val a = song(head) ?: one(head) ?: continue
                val rest = w.subList(i, w.size).let { r -> if (r.size > 1 && r[0] in setOf("바로", "그리고", "이제", "나서")) r.drop(1) else r }
                val b = one(rest.joinToString(" ")) ?: around(rest.joinToString(" ")) ?: chain(rest, depth + 1) ?: continue
                return a + b
            }
            return null
        }

        private fun pair(m: MatchResult): List<VoiceStep>? {
            val a = VoiceWords.known(m.groupValues[1]); val b = VoiceWords.known(m.groupValues[3])
            if (a == null || b == null || m.groupValues[2] == m.groupValues[4]) return null
            fun op(s: String) = if (s == "왼쪽") VoiceOp.WIN_LEFT else VoiceOp.WIN_RIGHT
            return listOf(VoiceStep(op(m.groupValues[2]), a.name), VoiceStep(op(m.groupValues[4]), b.name))
        }

        private fun sideBySide(t: String): List<VoiceStep>? {
            val m = SIDES.find(t) ?: return null
            fun who(x: String) = VoiceWords.known(x)?.takeIf { it.type == Type.APP || it.type == Type.SITE }?.name ?: when (x) { "코드", "코딩" -> "비주얼 스튜디오 코드"; "영상" -> "유튜브"; else -> null }
            val a = who(m.groupValues[1]) ?: return null
            val b = who(m.groupValues[2]) ?: return null
            return if (a == b) null else listOf(VoiceStep(VoiceOp.WIN_LEFT, a), VoiceStep(VoiceOp.WIN_RIGHT, b))
        }

        /** "검색창 누르고 로블록스 치고 엔터", "… 지우고 물음표 넣어 줘", "… 쓰고 … 반갑습니다도 써". */
        private fun typed(t: String): List<VoiceStep>? {
            Regex("^(?:(검색창|검색칸|채팅창|입력창) ?(?:누르고|눌러서|클릭하고|에) )(.+?)(?:이라고|라고)? (?:치고|쳐서|적고|쓰고) 엔터(?: ?(?:쳐|눌러|키))?(?: ?줘)?$").find(t)?.let { m ->
                return if (m.groupValues[2].split(" ").size > 6) null else listOf(VoiceStep(VoiceOp.CLICK, m.groupValues[1]), VoiceStep(VoiceOp.TYPE, m.groupValues[2]), VoiceStep(VoiceOp.KEY, "enter"))
            }
            Regex("^(?:(.+?고) )?(물음표|느낌표|마침표|온점|쉼표) ?(?:하나 |한 개 |좀 )?(?:넣어|써|찍어|붙여|쳐)(?: ?(?:줘|봐|주세요))?$").find(t)?.let { m ->
                val mark = VoiceStep(VoiceOp.TYPE, when (m.groupValues[2]) { "물음표" -> "?"; "느낌표" -> "!"; "쉼표" -> ","; else -> "." })
                return if (m.groupValues[1].isEmpty()) listOf(mark) else one(alias(m.groupValues[1]))?.plus(mark)
            }
            Regex("^(?:(?:위에|위에 있는|이|지금|이 페이지|페이지|사이트|인터넷) )?주소(?:창)?(?:를|만)? ?(?:좀 )?복사(?:해서|하고|해)(?: ?(?:줘|봐|놔|둬))?(?: (\\S.*))?$").find(t)?.let { m ->
                val copy = listOf(VoiceStep(VoiceOp.HOTKEY, "ctrl+l"), VoiceStep(VoiceOp.EDIT, "copy"))
                return if (m.groupValues[1].isEmpty()) copy else strict(m.groupValues[1])?.let { copy + it }
            }
            Regex("^(.*(?:쓰고|적고|치고) .*\\S)도 ((?:써|적어|쳐) ?(?:줘|봐|주세요)?)$").find(t)?.let { m ->
                val s = (VoiceIntent.strict(listOf(t), ctx) as? VoiceResult.Do)?.steps?.takeIf { x -> x.none(VoiceIntent::heavy) } ?: return null
                if (s.count { it.op == VoiceOp.TYPE } > 1 && s.last().op == VoiceOp.TYPE) return s.dropLast(1) + VoiceStep(VoiceOp.TYPE, s.last().s!!.removeSuffix("도").trim())
            }
            return null
        }

        // ── 무엇이 어떻다 ──

        /** [t]가 통째로 "무엇이 어떻다(그러니 해 줘)"일 때만. [why]=까닭을 붙여 말했다. */
        private fun mood(t: String, why: Boolean): List<VoiceStep>? {
            if (GUARD.containsMatchIn(t)) return null
            val q = t.replace(" ", "").lowercase()
            // "소리가 안 들려", "화면이 너무 크네" 한마디는 혼잣말로 본다(예전부터 정한 것).
            if (!why && LONE.matches(q)) return null
            return MOODS.firstOrNull { it.first.matches(q) }?.second ?: opens(q)
        }

        /** 이름 대신 하는 일로 부른 프로그램. */
        private fun opens(q: String): List<VoiceStep>? {
            for ((r, name) in TOOLS) if (r.matches(q)) return st(VoiceOp.OPEN, name)
            return null
        }
    }

    /** "노래 하나 틀어 줘": 무엇이든 한 곡 찾아 튼다. */
    fun song(t: String): List<VoiceStep>? = SONG.takeIf { SONG_LINK.matches(t.trim()) }
    /** "노래 하나 틀고 …"를 읽은 [r]의 첫 일을 바꾼다. */
    fun song(t: String, r: VoiceResult): VoiceResult? {
        if (r !is VoiceResult.Do || r.steps.first() != VoiceStep(VoiceOp.MEDIA, "play") || SONG_LINK.find(t.trim())?.range?.first != 0) return null
        val s = SONG + r.steps.drop(1)
        return if (s.size > VoiceMessages.MAX_STEPS) null else VoiceResult.Do(s, s.map { VoiceIntent.label(it) }, r.heard)
    }
    private val SONG = listOf(VoiceStep(VoiceOp.SEARCH_ON, "유튜브\n노래"), VoiceStep(VoiceOp.CLICK_N, n = 1))
    private val SONG_LINK = Regex("(?:(?:나 )?심심한데 |그냥 )?(?:아무 )?(?:노래|음악)(?:나)? ?(?:좀 )?(?:하나|하나만|한 ?곡|한 ?곡만|아무거나)(?: 좀)? ?(?:틀어|틀고|틀어서|들려)(?: ?(?:줘|줘요|봐|주세요|줄래|주고))?")

    private val BARE = setOf("틀어줘", "켜줘", "열어줘", "꺼줘", "닫아", "눌러줘", "찾아줘", "보여줘", "해줘", "넘겨", "가자", "내려", "올려")
    private val TWO = Regex("^(\\S+?(?: \\S+?)?)(?:은|는|을|를)? (왼쪽|오른쪽)(?:에|으로)?(?: 놓고| 두고| 보내고| 붙이고|하고)? (\\S+?(?: \\S+?)?)(?:은|는|을|를)? (오른쪽|왼쪽)(?:에|으로)?(?: ?(?:놔|둬|보내|붙여|놓아|배치해|띄워|해|옮겨|가게 해) ?(?:줘|봐|주세요|둬)?)?$")
    private val SIDES = Regex("^(\\S+?)(?:이랑|랑|하고|과|와) (\\S+?)(?:이랑|랑|하고|을|를)? (?:나란히|양쪽에|양쪽으로|반반(?:씩)?|반씩|좌우로|좌우에)(?: ?(?:놓고|두고|띄워 ?놓고|띄우고|해서|나눠서))? ?(?:좀 )?(?:보고 ?싶어|보고 ?싶은데|보고 ?싶다|볼래|보자|봐|보게 ?해|놔|둬|띄워|배치해|해|보여|나눠|붙여)(?: ?(?:줘|주세요|봐))?$")

    /** 까닭이 될 수 있는 끝말. */
    private val WHY = Regex("(?:라서|이라|어라|때문에|니까|니깐|[는은운픈인한른린큰쁜]데|[건던]데|중이야|중이라|중이라서|중이니까|중인데|그런가|신다|온다|왔다|왔어|오셨어|올게|갈게|할게|잘게|하게|보게|보여주게|듣게|쓰게|볼라고|려고|거든|겠다|겠어|야지|야돼|돼|되겠다|아파|아프다|졸려|피곤해|급해|같아|싶어|싶다|나|지|네|거야|됐어|[었았했썼렀웠렸졌갔왔봤였됐났랐](?:어|다|네)|신난다|이야|밤이야|어디갔지|망했다|앗|아이고|헐|자|서|게)$")
    /** 노트북 밖의 일이거나 지난 일·남의 일. 하나라도 있으면 돌려 말하기로 읽지 않는다. */
    private val GUARD = Regex("(?:^| )(?:어제|그저께|엊그제|예전에|옛날|작년|지난|맨날|매일|항상|요즘|내일|모레|나중에|이따가?|주말|언젠가|(?:우리 |내 |저 |그 )?(?:친구|선생님|쌤|형|누나|언니|오빠|동생|걔|얘|쟤|애들|아저씨|아줌마|옆집|윗집|이웃|유튜버|선배|후배|짝꿍|할머니|할아버지|삼촌|이모)(?:이|가|은|는|네|들이|꺼|의)?(?! ?(?:온다|오신다|오셨|왔|부르|불러|주무|자니까|자고|자는|잔다|깨|깼|들어오|들어온))|사람들?(?:이|은|는|들이)|" +
        "(?:방|안방|거실|부엌|화장실 불|밖|바깥|창밖|동네|길|버스|지하철|기차|차|하늘|달|별|해가|햇살|영화관|극장|콘서트|교실|칠판|책|교과서|신문|간판|시험지|메뉴판|티비|TV|텔레비전|폰|핸드폰|휴대폰|전화기|태블릿|이어폰|헤드폰|에어컨|선풍기|보일러|불|가스불|형광등|스탠드|조명|창문|문|냉장고|인생|세상|마음|목|배|옷|신발|가방)(?:이|가|은|는|을|를|에|에서|도|의)?)(?= |$)|(?:다던데|라던데|다더라|더라|더라고|다며|라며|(?<![볼을할갈잘쓸])래요?|대요?|잖아|겠지|(?:했|었|았|였|껐|켰|갔|봤)(?:어|다|네|는데|거든|어요)|싫어|좋아|좋겠다|까|냐|니)$")
    private val TOLD = Regex("(?:라고|냐고|다고|달래|하래|이래|라던데|더라|더라고|대)$")

    private const val DEG = "(?:너무|왜이렇게|왜이리|진짜|엄청|많이|아주|좀|꽤|완전|되게|하나도|잘|더|또|이거|지금|점점|거의|전혀|무지|겁나|살짝|조금)*"
    private const val END = "(?:서|요|네|네요|다|데|은데|는데|ㄴ데|서요|죽겠어|죽겠네|죽겠다|미치겠네|못보겠어|못보겠다|못보겠네|힘들어|힘들다|짜증나|불편해|답답해)*"
    private const val DO = "(?:좀|조금|어떻게|한번)*(?:해줘|해봐|해줄래|해줘봐|해결해줘|해주세요)?"
    private const val HARD = "(?:안보여|안보이네|안보인다|안보이는데|안보이니까|안보여서|못읽겠어|못읽겠다|읽기힘들어|안읽혀|눈아파|눈아프다)"
    private const val SCREEN = "(?:이|지금|노트북|컴퓨터)?(?:화면|모니터|밝기)(?:이|가|은|는)?"
    private const val TEXT = "(?:이|화면에|화면|여기|페이지)?(?:글씨|글자|글|글씨체|글자크기)(?:들)?(?:이|가|은|는)?"
    private const val VOICE = "(?:이|영상|동영상|유튜브|노래|말|노트북)?(?:소리|목소리|말소리|음량|볼륨)(?:크기)?(?:가|이|는|은)?"
    private const val CLIP = "(?:이)?(?:영상|동영상|유튜브|인강|강의|이거)"
    private const val TALKS = "(?:이|저|영상|강의|인강|이사람|이분|이강사)?(?:말|말하는게|말하는속도|설명|영상|강의|인강|속도|재생|진행)(?:이|가|은|는|하는게)?"
    private const val TINY = "(?:작아|작네|작다|작은데|작으니까|쪼그매|쪼끄매|쪼꼬매|쪼끄만해|콩알만해|개미만해|깨알같아|깨알만해|조그매|조그맣네|\\S{1,4}만해서?|\\S{1,4}같아서?)"
    private const val HUGE = "(?:커|커서|크네|크다|큰데|크니까|커졌어|커졌네|커졌다|커져서|커져버렸어)"
    private const val GLARE = "(?:눈부셔|눈부시네|눈부시다|눈부신데|눈이부셔|눈이부시네|눈아파|눈이아파|눈시려|눈이시려|밝아|밝네|밝다|밝은데|밝으니까|눈부시니까|환해|환하네)"
    private const val DIM = "(?:어두워|어둡네|어둡다|어두운데|어두우니까|어두컴컴해|컴컴해|컴컴하네|침침해|침침하네|깜깜해|시커매|시커멓게보여|시커멓네|까맣게보여|까매|흐릿해|흐려)"
    private const val NOISY = "(?:시끄러워|시끄럽네|시끄럽다|시끄러운데|시끄러우니까|귀아파|귀가아파|귀따가워|귀떨어지겠어|귀떨어지겠다|(?:귀청|고막)(?:이)?(?:떨어지겠|터지겠|나가겠|찢어지겠)(?:어|다|네))"
    private const val SLOW = "(?:느려|느리네|느리다|느린데|느리니까|느려터졌어|느려터졌네|답답해|답답하네|굼떠|늘어져)"
    private const val FAST = "(?:빨라|빠르네|빠르다|빠른데|빠르니까|못따라가겠어|못따라가겠다|못따라가겠네|못알아듣겠어|못알아듣겠다|정신없어)"
    private const val HATE = "(?:거슬려|거슬리네|거슬린다|거슬리니까|신경쓰여|방해돼|방해된다|보기싫어|귀찮아|정신없어|지저분해|필요없어|필요없는데|없어도돼|안봐도돼|없는게나아|짜증나)"
    private const val LOST = "(?:무슨말인지|무슨소린지|뭔소린지|뭔말인지|뭐라는지|뭐라고하는지|뭐라하는지|하나도|도통|전혀|잘)*(?:모르겠어|모르겠다|모르겠네|못알아듣겠어|못알아듣겠다|못알아들어|못알아먹겠어|이해가안돼|이해안돼|안들려)"
    private const val PASS = "(?:좀|빨리|얼른|그냥)*(?:넘겨|넘기자|넘어가|넘어가자|지나가|지나가자|건너뛰자|건너뛰어|건너뛰면안돼|스킵|스킵해|스킵하자|패스|패스하자|패스해|치워|치우자|없애)(?:줘|버려|버리자|봐|줄래)?"
    private const val LAN = "(?:영어|일본어|일본말|중국어|중국말|외국어|외국말|외국인|스페인어|불어|독일어)"
    private const val PUT = "(?:줘|놔|둬|봐|줄래|놔줘|둬줘|주세요|보자|버려)?"

    private val LONE = Regex("(?:소리|볼륨|음량)(?:가|이)$DEG(?:안들려|안들리네|커|크다|크네|작아|작다|작네|시끄러워)(?:요)?|화면(?:이)?$DEG(?:커|크다|크네)(?:요)?")

    private val MOODS: List<Pair<Regex, List<VoiceStep>>> = listOf(
        // 밝기
        "(?:$SCREEN$DEG(?:때문에)?$DEG$GLARE$END$DO|$SCREEN${DEG}덜(?:눈부시게|밝게|환하게|쨍하게)(?:좀)?$DO|(?:눈아파|눈이아파|눈시려|눈부셔)(?:죽겠어|죽겠네)?(?:이|노트북)?(?:화면|모니터)$DEG(?:$GLARE)?$DO|(?:이|노트북)?화면빛(?:이)?$DEG(?:세|쎄|강해|강하네|세다)|$DEG(?:눈부셔|눈부시네|눈부시다|눈부신데|눈부시니까|눈이부셔)$END$DO|(?:조금만?|살짝)(?:덜밝게|어둡게)(?:해)?$PUT)" to st(VoiceOp.BRIGHT, "down"),
        "(?:$SCREEN$DEG$DIM$END$DEG(?:뭐가뭔지)?(?:$HARD)?$END$DO|$DEG(?:어두워서|어두컴컴해서|깜깜해서)$DEG(?:화면|글씨|글자)(?:이|가)?$DEG$HARD$END$DO)" to st(VoiceOp.BRIGHT, "up"),
        "(?:그냥)?(?:조금만?|살짝)(?:더)?밝게(?:해)?$PUT" to st(VoiceOp.BRIGHT, "up", 5),
        // 글씨 크기
        "(?:$TEXT$DEG(?:$TINY)$END$DEG(?:$HARD)?$END$DO|$TEXT$DEG$HARD$END$DO|$TEXT(?:좀|더|큼직하게|시원하게|크게크게)+(?:보자|보고싶어|볼래|보여줘|해줘))" to st(VoiceOp.ZOOM, "in"),
        "(?:(?:$TEXT|이?(?:화면|페이지)(?:이|가)?)$DEG$HUGE$END$DEG(?:(?:화면에|한화면에|한눈에)?다?(?:안들어와|안들어오네|안들어온다|잘려|짤려|잘리네|안보여))?$END$DO|(?:글자|글씨|내용|페이지)?(?:이|가)?(?:화면에다|한화면에다?|한눈에다?|화면에)(?:안들어와|안들어오네|안들어온다)$END$DO)" to st(VoiceOp.ZOOM, "out"),
        // 소리
        "(?:$VOICE|노래|말이|말|뭐라는지|뭐라고하는지|뭐라하는지|무슨말인지|무슨소린지|뭔소린지)?$DEG(?:작아서|작아)?$DEG(?:안들려|안들리네|안들린다|안들리는데|안들리니까|못듣겠어)$END$DO|$VOICE$DEG(?:작아|작네|작다|작은데|들릴락말락해)$END$DO" to st(VoiceOp.VOL, "up"),
        "(?:$VOICE|노래|영상)?$DEG(?:$NOISY$END)+$DO|$VOICE$DEG$HUGE$END$DO|(?:좀)?조용히(?:좀|만|하자|시켜|시켜줘|좀하자|좀해|좀해줘|좀해봐|보자|듣자)|(?:소리)?(?:좀)?(?:살살|조용조용)(?:좀|틀어|해|틀자)?$PUT" to st(VoiceOp.VOL, "down"),
        "$VOICE(?:아예|전혀|하나도|아주)*(?:안나왔으면|안났으면|안들렸으면|없었으면|나면안돼|나오면안돼|안나게|안나오게)(?:좋겠어|좋겠다|좋겠는데|해)?$PUT" to st(VoiceOp.VOL, "mute"),
        // 빠르기
        "$TALKS$DEG$SLOW$END$DEG(?:$SLOW)?$END(?:빨리|빠르게|더빨리)?(?:좀)?$DO|$CLIP(?:은|는|이|가)?$DEG(?:빨리빨리|후딱|속도감있게)(?:좀)?(?:보자|봐|볼래|보고싶어)" to st(VoiceOp.SPEED, "up"),
        "(?:$TALKS$DEG$FAST$END$DEG(?:$FAST|$LOST)?$END(?:천천히|느리게)?(?:좀)?$DO|$DEG(?:빨라서|빨라)$DEG(?:못따라가겠어|못따라가겠다|못따라가겠네|못알아듣겠어)|(?:$TALKS)?$DEG(?:천천히|찬찬히|느긋하게)(?:좀)?(?:말해줘|말했으면좋겠어|보자|듣자|들려줘|보고싶어))" to st(VoiceOp.SPEED, "down"),
        // 자막
        "(?!(?:자막|\\S*글[자씨])(?:이|가|은|는|때문에)?(?:$DEG)\$)(?:자막|밑에글자|밑에글씨|아래글자|아래글씨|밑에있는글자|아래있는글자|밑에나오는글자)(?:이|가|은|는|때문에)?$DEG(?:(?:화면|영상|그림|얼굴)?(?:을|를|이)?(?:다|자꾸)?(?:가려서|가려|가리네|가린다))?$DEG(?:$HATE|(?:화면|영상|그림|얼굴|글씨)?(?:이|가)?$HARD)?$END(?:좀)?(?:치워|없애|빼|지워|안보이게해|꺼)?$PUT" to st(VoiceOp.CAPTION, "off"),
        "$LAN(?:라서|라|로말해서|로나와서|로나오니까|로해서|로말하니까|로만나와서|이라|이라서|라그런지)$DEG$LOST$END(?:글자로|글로|한글로|자막)?(?:좀)?(?:보여줘|띄워줘|나오게해줘|달아줘|켜줘|있어야돼)?|(?:말하는거|말)?(?:을|를)?(?:글자로|글로)(?:좀)?(?:보여줘|띄워줘|나오게해줘|볼래|보고싶어)|(?:한글|한국어)?자막(?:좀|이라도|이라도좀|좀부탁해|으로라도)(?:켜줘|보자|볼래|봐야겠어|봐야겠다|보여줘|띄워줘)?|자막(?:이|도|은)?$DEG(?:없네|없어|안나와|안나오네|안뜨네|안떠|안보여|안보이네|없으니까못보겠어|있어야돼|있어야겠다|있어야보지|필요해|있으면좋겠어|있었으면좋겠어|없이는못보겠어|없으면못봐|없으니까모르겠어)$END$DO" to st(VoiceOp.CAPTION, "on"),
        // 영상
        "(?:또|에이|아|아니|무슨|뭔)*(?:이|저|유튜브|영상)?광고(?:가|는|은|를|도|야|네|냐|다)?(?:언제끝나|언제끝나냐|또나와|또나오네|또나왔네|너무|왜이렇게|진짜|길어|길다|기네|기냐|지겨워|지겹다|짜증나|보기싫어|안볼래|그만볼래|싫어|많아|많네)*$PASS|(?:이|저)광고$DEG(?:길어|길다|지겨워|짜증나|보기싫어|안볼래|그만볼래)" to st(VoiceOp.CLICK, "건너뛰기"),
        "(?:이|저|여기|앞)?(?:인트로|오프닝|앞부분|도입부|서론|잡담|부분|노래부분|장면)(?:이|가|은|는|을|를)?(?:너무|왜이렇게|진짜|좀|이미|다)*(?:길어|길다|기네|길어서|지루해|지루하다|지루하네|재미없어|재미없다|노잼이야|아는거야|아는거네|봤던거야|안봐도돼|필요없어)?$PASS" to st(VoiceOp.MEDIA, "seekf"),
        "(?:방금|아까|좀전에|지금|잠깐|앗|어)*(?:뭐라고했지|뭐라고했어|뭐라했지|뭐라했어|뭐라그랬지|뭐라그랬어|뭐라는거야|뭐랬지|뭐랬어|뭐라고한거지|못들었어|못들었다|못들었네|잘못들었어|놓쳤어|놓쳤다|놓쳤네|못봤어|못봤다|안들렸어)(?:좀|한번만?|잠깐)*(?:다시|한번더|뒤로|조금뒤로|조금전으로|도로)(?:좀|한번만?|다시)*(?:들려|들어보자|듣자|보자|보여|돌려|틀어|가|감아|재생해|볼래|들을래)?$PUT|(?:방금|아까|좀전)(?:그|한|말한|그말|나온)?(?:거|부분|말|장면|대사|데)(?:를|을|만)?(?:좀|한번만?)*(?:다시|한번더)(?:좀|한번만?)*(?:들려줘|들려줄래|듣자|들어보자|들을래|보자|보여줘|볼래|보고싶어|돌려줘)" to st(VoiceOp.MEDIA, "seekb"),
        "(?:$CLIP|노래|음악)(?:은|는|을|를|도)?(?:좀|일단|여기서)*(?:잠깐만|잠깐|잠시만|잠시|스톱|기다려|멈춰놔|멈춰둬|세워둬|세워놔)(?:좀|멈춰|세워|스톱|기다려|멈춰놔|세워놔|있어봐|기다려봐)?$PUT|(?:잠깐만|잠깐|잠시만)(?:$CLIP)(?:좀)?(?:멈춰|세워|스톱)?$PUT" to st(VoiceOp.MEDIA, "pause"),
        "(?:이|지금)?(?:노래|곡|음악)(?:은|는|이|가)?$DEG(?:별로야|별로다|별로네|질려|질린다|질렸어|지겨워|지겹다|맘에안들어|마음에안들어|재미없어|안땡겨|노잼|구려)(?:다음거|다음곡|다음노래|다른거|다른노래|다른곡|다음)?(?:로|으로)?(?:좀)?(?:넘겨|틀어|바꿔|넘기자|가자|스킵|듣자)$PUT" to st(VoiceOp.MEDIA, "next"),
        "(?:이제|자|다시|영상|아까거|아까보던거|보던거)*(?:이어서|마저|계속)(?:좀)?(?:보자|봐야지|보자고|볼까|듣자|보여줘|틀자|가자|봅시다|볼게)" to st(VoiceOp.MEDIA, "play"),
        "$CLIP(?:화면)?(?:을|를|이|좀|은|는)*(?:크게|더크게|시원하게|큼직하게|화면가득|꽉채워서|화면꽉차게|꽉차게|크게꽉차게)+(?:좀)?(?:보자|봐|보고싶어|보고싶다|볼래|해줘|나오게해줘|띄워줘|보게해줘)|(?:영상|동영상)(?:화면)?(?:이|가)?$DEG(?:작아|작네|작다|작은데|쪼그매|쪼끄매)$END(?:좀)?(?:크게|키워)?$DO$PUT" to st(VoiceOp.FULLSCREEN),
        // 화면 움직이기
        "(?:좀)?(?:밑에|아래|아래에|밑에는|다음내용|뒷내용|댓글)(?:에)?(?:뭐있나|뭐있는지|뭐가있나|뭐라고썼나|뭐나오나|더있나|뭐라고달렸나|뭐달렸나|좀|도)*(?:보자|볼래|보고싶어|볼까)|(?:좀|더|살살|쭉|조금)*(?:내려가봐|내려가자|내려가보자)" to st(VoiceOp.SCROLL, "down"),
        "(?:이)?(?:페이지|사이트|홈페이지|인터넷페이지|웹페이지)(?:가|이|는)?$DEG(?:멈춘것같아|멈춘거같아|멈춘것같은데|멈춘거같은데|멈췄어|멈췄네|먹통이야|먹통이네|안떠|안뜨네|안뜬다|안열려|안열리네|안나와|안나오네|깨졌어|깨졌네|깨져보여|하얘|하얗게나와|이상해|이상하네|로딩이안끝나|로딩만돼|안넘어가)$END(?:좀)?(?:다시|새로)?(?:좀|한번)*(?:불러와|불러|열어|띄워|해|로딩해|켜|새로고쳐)?$PUT|(?:좀)?다시(?:한번)?불러와(?:봐|줘|줄래|보자)" to st(VoiceOp.RELOAD),
        "(?:아까|방금|좀전에|전에)(?:(?:그|보던|봤던|본|있던|에)?(?:페이지|화면|사이트)|(?:보던|봤던|있던)(?:데|곳))(?:로|으로|를)?(?:좀|다시)*(?:돌려놔|돌려놓아|돌려줘|돌려|돌아가자|돌아가|가자|가줘|가고싶어|보여줘)$PUT" to st(VoiceOp.BACK),
        // 창
        "(?:이|지금|게임|유튜브|영상|만화|웹툰)?(?:창|화면|거|게임|이거)(?:을|를|좀|빨리|얼른)*(?:숨겨|감춰|가려|치워|안보이게해|안보이게숨겨)$PUT" to st(VoiceOp.WIN_MIN),
        "(?:이|지금)?창(?:이|가)?$DEG(?:쪼그매|쪼끄매|쪼꼬매|작아|작네|작다|작은데|좁아|좁네|좁다|답답해)$END(?:좀)?(?:크게|넓게|꽉차게)?(?:좀)?(?:펴|키워|해|펼쳐|넓혀|늘려|띄워)?$PUT" to st(VoiceOp.WIN_MAX),
        "(?:창|화면|프로그램)(?:이|들이|가)?$DEG(?:많아|많아서|많네|많다|복잡해|복잡해서|어지러워|어지러워서)(?:너무|진짜)*(?:정신없어|정신없다|정신이없네|복잡해|어지러워|복잡하네|지저분해)?$END(?:싹다|싹|전부|모두|다|한번에)+(?:좀)?(?:내려|치워|숨겨|최소화해|안보이게해|내려놔)$PUT" to st(VoiceOp.DESKTOP),
        "(?:이|지금|이거|요|보이는)?(?:화면|장면|페이지|이거|모습)?(?:을|를|좀|그대로)*(?:사진으로|이미지로|그림으로|사진처럼|스샷으로)(?:좀|하나|한장)*(?:남겨|저장해|찍어|담아|박제해|떠|만들어|찍어서저장해)$PUT|(?:이|지금)?(?:화면|장면)(?:을|를|좀)*(?:남겨|박제해|간직해|찍어)$PUT|(?:이|지금)?(?:화면|장면)(?:을|를|좀)*(?:간직하고싶어|남기고싶어|저장하고싶어|저장해두고싶어)" to st(VoiceOp.SCREENSHOT),
        "(?:화면|노트북|컴퓨터)?(?:을|를)?(?:나없는동안|없는동안|없는사이에|나없을때)?(?:누가|아무도|남들이|남이|다른사람이|딴사람이|애들이|아무나|누구도)(?:내|노트북|컴퓨터|화면|이거|내거)?(?:을|를|내용)?(?:못보게|못건드리게|못만지게|못쓰게|못열게|볼수없게)(?:좀)?(?:해|막아|잠가)(?:놔|둬|줘|놔줘|둬줘)" to st(VoiceOp.LOCK),
        // 글·탭
        "(?:이거|코드|글|문서|파일|작업|숙제|작업한거|쓴거|여태한거|한거|지금까지한거)?(?:가|이|를|을)?(?:다|혹시|갑자기)*(?:날아가면안되니까|날아가면안돼|날라가면안되니까|날라가면안돼|날아가면큰일나|날아가면큰일이야|날라가면큰일나|날아갈까봐|날라갈까봐|날릴까봐|날아가기전에|없어지면안되니까|없어지면안돼|없어질까봐|사라지면안되니까|사라질까봐|안날아가게|안날라가게|안없어지게)(?:잘|좀|미리|얼른|빨리)*(?:챙겨|저장해|보관해|해|남겨|챙겨서저장해)(?:줘|놔|둬|놔줘|둬줘)?" to st(VoiceOp.EDIT, "save"),
        "(?:방금|지금|아까|좀전에)(?:쓴|한|친|적은|지운|바꾼|고친|건드린|그린|입력한)(?:거|것|건|글)(?:은|는|를|을)?(?:다|싹|그냥|좀|전부)*(?:없던일로|없던걸로|없었던일로|무르|무를래|물러|취소하고싶어|잘못했어되돌려|잘못한거야되돌려|잘못했다되돌려|안한걸로|원래대로|원상태로)(?:좀)?(?:해|돌려|돌려놔|되돌려)?$PUT" to st(VoiceOp.EDIT, "undo"),
        "(?:이|지금|현재|지금보는)(?:탭|페이지)(?:은|는|이|도|을)?(?:(?:이제|더|더이상|그만|진짜)*(?:볼일없어|볼일없다|볼일끝났어|볼일다봤어|다봤어|다봤다|필요없어|필요없다|안볼래|안봐|안봐도돼|안볼거야|안쓸래|안써|안쓸거야|끝났어|볼래그만|없어도돼|없애도돼|다썼어)(?:요)?)+(?:치워|없애)?$PUT" to st(VoiceOp.TAB_CLOSE),
        "(?:앗|헉|어|아|방금|아까|좀전에|실수로|잘못해서|모르고)*(?:닫은|닫아버린|닫힌|꺼진|날린|꺼버린|날려버린|없앤)(?:탭|페이지|사이트|거)(?:를|을|좀)*(?:도로|다시|좀|원래대로)*(?:살려|열어|복구해|복구시켜|돌려놔|띄워|되돌려|가져와|불러와|보여|켜|살려내)$PUT|(?:앗|헉|어|아|방금|실수로|잘못해서|모르고|잘못)*(?:탭|페이지)(?:을|를)?(?:실수로|잘못|모르고)?(?:닫았어|닫았다|닫았네|껐어|껐다|닫아버렸어|날렸어|꺼버렸어)(?:도로|다시|좀)*(?:살려|열어|복구해|돌려놔|띄워|가져와|켜)$PUT" to st(VoiceOp.TAB_REOPEN),
        "(?:새)?탭(?:이|을|도)?(?:하나|한개|하나만)?(?:더|새로)+(?:있어야돼|있어야겠다|필요해|필요한데|있으면좋겠어|만들자|띄워봐)|탭하나(?:더)?(?:필요해|있어야겠다)" to st(VoiceOp.TAB_NEW),
    ).map { (r, s) -> Regex(r) to s }

    private const val NEED = "(?:없나|없어|없을까|있나|있어|있으면좋겠는데|필요해|필요한데|어디있지|어디갔지)?"
    private const val SHOWN = "(?:하나|하나만|좀|한번|빨리)*(?:켜|열어|띄워|틀어|실행해|보여|꺼내)(?:줘|봐|줄래|주세요|놔|줘봐)?"
    private val TOOLS: List<Pair<Regex, String>> = listOf(
        "(?:그)?(?:숫자|돈)?계산(?:하는|할수있는|할|해주는)(?:거|것|프로그램|앱|창|기계|데)(?:를|을)?$NEED$SHOWN" to "계산기",
        "(?:그)?(?:파이썬|코드|코딩|프로그래밍)(?:을|를)?(?:쓰는|짜는|하는|할|짤|쓸|할수있는|치는)(?:거|것|프로그램|앱|창|데)(?:를|을)?$NEED$SHOWN" to "비주얼 스튜디오 코드",
        "(?:그)?(?:간단하게|간단히|글|메모|뭐|뭔가|잠깐|급하게|좀)+(?:을|를)?(?:좀)?(?:적을|쓸|적는|메모할|메모하는|끄적일|끄적거릴|적어둘)(?:데|곳|거|것|프로그램|앱|창)(?:를|을|가)?$NEED$SHOWN" to "메모장",
        "(?:그)?인터넷(?:을)?(?:하는|할|할수있는|보는)(?:거|것|데|프로그램|앱|창)(?:를|을)?$NEED$SHOWN" to "인터넷",
        "(?:그)?그림(?:을)?(?:그리는|그릴|그릴수있는)(?:거|것|데|프로그램|앱|창)(?:를|을)?$NEED$SHOWN" to "그림판",
        "(?:방금|아까)?(?:다운받은|다운로드받은|다운로드한|내려받은|받은)(?:거|것|파일|게|건)(?:들)?(?:이|가|은|는)?(?:다)?(?:어디갔지|어디있지|어디있어|어디갔어|어디로갔지|안보이네|어디저장됐지)(?:폴더)?$SHOWN" to "다운로드",
        "다운(?:로드)?받은(?:거|파일)?(?:있는|모여있는|들어있는)(?:데|곳|폴더)(?:를|좀)?$SHOWN" to "다운로드",
    ).map { (r, s) -> Regex(r) to s }
}
