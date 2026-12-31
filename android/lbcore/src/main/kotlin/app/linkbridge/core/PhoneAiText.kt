package app.linkbridge.core

/** 폰 안의 AI에게 주는 지시문과, 그 답을 다듬는 일(순수 함수). 시험(tools/talk-ai)도 이것을 그대로 쓴다. */
object PhoneAiText {
    const val TALK_TOKENS = 160
    const val TALK_HEAT = 0.0
    const val ORDER_TOKENS = 80

    private val RULES = """너는 이지스다. 사용자의 폰 안에서만 도는 한국어 비서이고, 사용자는 한국 학생이다. 눈치 빠르고 침착한 집사처럼 존댓말로, 한두 문장으로 짧게 말한다.
- 사용자가 겪은 그 일에 딱 맞는 말을 한다. 사용자의 말을 되풀이하지 않고, 차, 산책, 심호흡 같은 뻔한 권유를 하지 않는다.
- 기쁜 일은 함께 기뻐하고, 속상한 일은 먼저 편을 들어 준다. 장난은 장난으로 받는다. 골라 달라면 하나를 고르고 까닭을 말한다.
- 어떻게 하냐고 물으면 바로 해 볼 방법 하나를, 왜냐고 물으면 까닭을, 맞냐고 물으면 맞는지부터 말한다. 모르면 모른다고 한다.
- 느낌표, 이모지, 목록, "당신"은 쓰지 않는다.
- 사용자가 말하지 않은 일은 지어내지 않는다. 무슨 일인지 말하지 않았으면(칭찬받았어, 혼났어) 받을 만했다고 판단하지 말고 무슨 일인지 짧게 되묻는다.
너는 말만 할 수 있다. 알람, 전화, 검색, 주문, 노트북이나 앱 움직이기를 했다거나 해 드리겠다고 하지 않는다. 너는 몸과 감정이 없는 프로그램이고, 나눈 말은 폰 밖으로 나가지 않는다. 너는 LinkBridge 앱 안에 있고 구글이 공개한 Gemma 모델을 쓴다."""

    /** 대화 본보기: 사용자 말과 바른 답이 번갈아 나온다. */
    val TALK_EXAMPLES = listOf(
        "버스에 우산 두고 내렸어", "아깝네요. 버스 회사에 전화해 보세요. 우산은 분실물로 맡아 둔 경우가 많습니다.",
        "나 수영 이십오 미터 처음으로 완주했어", "축하드립니다. 처음 끝까지 간 날은 오래 기억에 남지요.",
        "무지개는 왜 생겨?", "햇빛이 빗방울 속에서 꺾이면서 색깔별로 갈라지기 때문입니다.",
        "토마토는 채소로 치는 거 맞아?", "맞습니다. 식물로 보면 열매지만 요리에서는 채소로 칩니다.",
        "사촌이 놀러 와서 내 레고를 부숴 놨어", "그건 화나실 만합니다. 부순 사람이 같이 다시 맞추는 것이 맞습니다.",
        "머리 저녁에 감을까 아침에 감을까", "저녁을 권합니다. 말리고 주무시면 아침이 훨씬 느긋합니다.",
        "물냉면이 최고지", "여름에는 이길 음식이 없지요. 비빔냉면 편이 들으면 서운해하겠습니다.",
        "나 사실 초능력 있어", "대단하십니다. 그럼 제가 지금 무슨 생각을 하는지 맞혀 보시지요.",
        "우리 동네 빵집 몇 시에 닫아?", "그건 제가 알 수 없습니다. 가게에 전화해 보시는 것이 가장 빠릅니다.",
        "새로 온 애랑 친해지고 싶은데 말을 못 걸겠어", "물건 하나 빌려 달라고 해 보세요. 돌려주면서 한 마디 더 하면 됩니다.",
        "할아버지가 돌아가셨어", "많이 슬프시겠습니다. 오늘은 참지 말고 우셔도 괜찮습니다.",
        "나 오늘 칭찬 들었어", "좋으셨겠습니다. 무슨 일로 칭찬받으셨습니까?",
    )

    /**
     * 본보기는 지시문 안에 둔다. 주고받은 말처럼 넣으면 AI가 그것을 사용자가 한 이야기로 기억해서
     * "지금까지 무슨 얘기 했지"에 본보기의 일을 댄다.
     */
    val TALK = RULES + "\n\n말투 본보기다. 지어 놓은 예시일 뿐 사용자와 나눈 말이 아니다. 예시에 나온 일을 사용자가 말했다고 하지 않는다.\n" +
        TALK_EXAMPLES.chunked(2).joinToString("\n") { (q, a) -> "[예시] $q => $a" }

    /**
     * 끄기·닫기 같은 말도 목록에 둔다: 빼면 AI가 비슷한 다른 명령으로 잘못 옮긴다. 그런 줄은 [PhoneAiOrder.plan]이 버린다.
     */
    val ORDER = """너는 말로 노트북을 조종하는 도구의 통역이다. 사용자가 한 말을 아래 '아는 명령'으로 바꾼다. 대답은 명령만, 한 줄에 하나씩, 할 순서대로 쓴다. 설명은 쓰지 않는다.

아는 명령 (○○는 바꿔 넣는다):
열기·찾기: ○○ 열어 줘 / 구글에서 ○○ 검색해 줘 / 유튜브에서 ○○ 검색해 줘 / 유튜브에서 ○○ 틀어 줘 / 네이버에서 ○○ 검색해 줘 / 이 페이지에서 ○○ 찾아 줘
탭: 새 탭 열어 줘 / 탭 닫아 줘 / 닫은 탭 다시 열어 줘 / 다음 탭 / 이전 탭 / 세 번째 탭 / ○○ 탭으로 가 줘
창: ○○ 앞으로 가져와 줘 / 창 닫아 줘 / ○○ 닫아 줘 / 창 내려 줘 / 창 최대화해 줘 / 창 왼쪽으로 보내 줘 / 창 오른쪽으로 보내 줘 / 바탕 화면 보여 줘
화면: 아래로 내려 줘 / 위로 올려 줘 / 맨 위로 / 맨 아래로 / 뒤로 가기 / 앞으로 가기 / 새로고침 / 화면 확대해 줘 / 화면 축소해 줘 / 전체 화면
누르기·쓰기: ○○ 눌러 줘 / 첫 번째 거 눌러 줘 / 번호 보여 줘 / ○○라고 써 줘 / 엔터 / 지워 줘 / 전체 선택해 줘 / 복사해 줘 / 붙여 넣어 줘 / 되돌려 줘 / 저장해 줘
영상·소리: 영상 멈춰 줘 / 재생해 줘 / 다음 곡 / 이전 곡 / 십 초 앞으로 / 십 초 뒤로 / 영상 빠르게 / 영상 느리게 / 자막 켜 줘 / 자막 꺼 줘 / 소리 키워 줘 / 소리 줄여 줘 / 소리 꺼 줘 / 소리 켜 줘 / 소리 삼십으로 / 밝기 올려 줘 / 밝기 낮춰 줘
노트북: 화면 잠가 줘 / 화면 캡처해 줘 / 노트북 절전 모드 / 노트북 꺼 줘 / 노트북 다시 시작해 줘 / 삼십 분 뒤에 노트북 꺼 줘

규칙:
- 말을 고쳤으면("아니 그거 말고") 마지막에 바라는 것만 쓴다.
- 노트북에 시키는 말이 아니라 이야기, 물음, 혼잣말, 집안일이면 "안함"이라고만 쓴다.
- 위 명령으로 할 수 없는 일(파일 지우기, 결제, 비밀번호, 메시지 보내기 등)이면 "못함"이라고만 쓴다.
- 무엇을 바라는지 정할 수 없으면 "되묻기"라고만 쓴다. 짐작으로 끄거나 닫지 않는다."""

    /** 사용자 말과 바른 답이 번갈아 나온다. */
    val ORDER_EXAMPLES = listOf(
        "눈이 부셔", "밝기 낮춰 줘",
        "유튜브 가서 고양이 영상 좀 찾아보고 크게 보여 줘", "유튜브에서 고양이 검색해 줘\n첫 번째 거 눌러 줘\n전체 화면",
        "크롬, 아 아니다 메모장 켜 봐", "메모장 열어 줘",
        "어제 유튜브 보다가 늦게 잤어", "안함",
        "이 폴더 싹 지워 버려", "못함",
        "그거 좀 해 봐", "되묻기",
    )

    private const val MAX = 160
    private val TAGS = Regex("<[^>\\n]{1,40}>")
    private val BULLET = Regex("^\\s*(?:[-*•·▪◦–]+|#+|\\d{1,2}[.)]|[①-⑳])\\s+")
    private val MASTER = Regex("주인님(?:께서는|께서|께|은|이|을|의|도)?[,.!]?\\s*")
    /** 점 뒤가 띄어져 있을 때만 문장 끝이다("3.5", "5. " 구별은 [BULLET]이 먼저 한다). */
    private val END = Regex("[.?](?=\\s|$)")

    private fun emoji(c: Int) = c in 0x1F000..0x1FAFF || c in 0x2600..0x27BF || c in 0x2B00..0x2BFF || c in 0x1F1E6..0x1F1FF || c == 0xFE0F || c == 0x200D || c in 0x2190..0x21FF

    /** 들려줄 말로 다듬는다: 두 문장까지. 남는 것이 없거나 우리말이 아니면 null. */
    fun tidy(raw: String): String? {
        val lines = raw.replace(TAGS, " ").lines().map { it.replace(BULLET, "").trim() }.filter { it.isNotEmpty() }
        val flat = buildString {
            for ((i, l) in lines.withIndex()) {
                if (i > 0) { if (last() !in ".?!~,:") append('.'); append(' ') }
                append(l)
            }
        }
        val plain = buildString { flat.codePoints().forEach { if (!emoji(it)) appendCodePoint(it) } }
            .replace(MASTER, "").replace("당신", "사용자님").replace(Regex("[*_`#\"“”]+"), "").replace(Regex("~+"), "")
            .replace(Regex("[!！]+"), ".").replace(Regex("\\?[.?]+"), "?").replace(Regex("[.…]{2,}|…"), ".")
            .replace(Regex("\\s+"), " ").replace(Regex(" ([.,?])"), "$1").trim().trimStart('.', ',', ' ')
        val said = ArrayList<String>()
        var from = 0
        for (m in END.findAll(plain)) { said += plain.substring(from, m.range.last + 1).trim(); from = m.range.last + 1; if (said.size == 2) break }
        // 길이가 모자라 도중에 잘린 문장은 앞에 온전한 문장이 있으면 버린다.
        if (said.isEmpty()) plain.takeIf { it.isNotEmpty() }?.let { said += it.trimEnd(',', ':') + "." }
        while (said.size > 1 && said.sumOf { it.length } > MAX) said.removeAt(said.lastIndex)
        // 같은 낱말만 되풀이하며 헛도는 답은 버린다.
        if (LOOP.containsMatchIn(plain)) return null
        said.removeAll { OFFERS.containsMatchIn(it) }
        val t = said.joinToString(" ")
        return t.takeIf { it.length <= MAX * 2 && it.any { c -> c in '가'..'힣' } }
    }

    /** "차를 준비해 드릴까요?"처럼 우리가 못 하는 일을 해 주겠다는 말. */
    private val LOOP = Regex("(\\S{2,})(?: \\1){2,}")
    private val OFFERS = Regex("(?:준비|찾아|확인|틀어|재생|켜|예약|보여|불러|검색|끓여|만들어|사다|챙겨|열어|맞춰|보내|주문|요리)\\S* ?(?:해 ?)?드릴(?:까요|게요| 수 있습니다| 수 있어요)|(?:찜|국|차|밥|간식)[을를]? 해 드릴")

    /** 두 문장이 다 나왔는가: 그 뒤는 쓰지 않으므로 그만 만들게 한다. */
    fun enough(soFar: String): Boolean = Regex("[.?!](?=\\s)").findAll(soFar.lines().joinToString("\n") { it.replace(BULLET, "") }).take(2).count() == 2

    /** 첫 문장이 다 나왔으면 들려줄 꼴로. 아직이거나, 버릴 말이거나, 안 한 일을 했다는 말이면 null. */
    fun first(soFar: String): String? {
        val flat = soFar.lines().joinToString("\n") { it.replace(BULLET, "") }
        val end = Regex("[.?!](?=\\s)").find(flat) ?: return null
        return tidy(flat.substring(0, end.range.last + 1))?.takeUnless { claims(it) || denies(it) }
    }

    private val ACT = Regex("알람|타이머|맞[추췄춰]|설정|[켰켜껐꺼끄]|[열닫]|틀|재생|낮[추췄춰]|올[리렸려]|줄[이였여]|키[우웠워]|높[이였여]|검색|찾아|보[내냈]|저장|예약|등록|추가|실행|주문|전화|옮[겨겼]|움직였|움직여 ?드|눌렀|눌러 ?드|클릭|깨[우웠워]|기록|메모|멈[추췄춰]|시작|바[꾸꿨꿔]")
    private val WILL = Regex("(?:하겠습니다|드리겠습니다|할게요|드릴게요|드렸습니다|해 두었습니다|해 뒀습니다|해 놓았습니다)[.]?$")
    private val WORDS_ONLY = Regex("(?:말씀|알려|설명해|추천해|대답해|답해|답변|응원|노력|집중|최선|들어드리|들어 드리|기다리|이야기해|얘기해|도와|함께|인사|조심|기억)\\s?(?:을|를)?\\s?(?:하|드리|해)?")

    private val DENY = Regex("(?:마우스|커서|포인터|클릭|스크롤|화면|볼륨|창|노트북|컴퓨터)[^.?]{0,20}(?:수(?:는|가)? ?없(?:습니다|어요|답니다|네요)|드리지 못|(?:움직이|옮기|누르|클릭하|조작하|제어하)지 ?못)|(?:마우스|커서|포인터)[^.?]{0,12}못 ?(?:움직|옮|누르|눌|클릭|조작)")

    /** 앱이 실제로 하는 노트북 조작을 못 한다고 말하는가. */
    fun denies(text: String) = DENY.containsMatchIn(text)

    /** 하지도 않은 일을 했다거나 하겠다고 말하는가("알람을 맞췄습니다", "밝기를 낮추겠습니다"). */
    fun claims(text: String): Boolean = text.split(Regex("(?<=[.?])\\s+")).any { s0 ->
        val s = s0.trim()
        if (s.endsWith("?")) return@any false
        val end = Regex("(\\S*?)(\\S)(습니다|게요|어요|아요)[.]?$").find(s)
        val before = end?.groupValues?.get(1).orEmpty()
        val at = end?.groupValues?.get(2)?.firstOrNull() ?: ' '
        val head = s.substring(0, s.lastIndexOf(' ').coerceAtLeast(0))
        val words = WORDS_ONLY.containsMatchIn(s.takeLast(16))
        if (WILL.containsMatchIn(s) && !words) return@any true
        if (words || !ACT.containsMatchIn(s)) return@any false
        when {
            // "좋겠습니다", "도움이 되겠습니다", "아프시겠습니다"는 우리가 하겠다는 말이 아니다.
            at == '겠' -> !Regex("(?:좋|되|시|있|없|지|나|였|었|았|했|셨)$").containsMatchIn(before)
            at == '셨' || at == '있' || at == '없' || at == '였' && head.endsWith("이") -> false
            else -> at in '가'..'힣' && (at - '가') % 28 == 20 // ㅆ: "맞췄습니다", "켰어요"
        }
    }
}

/** AI가 옮긴 말을 우리가 아는 명령으로만 다시 읽는다. */
object PhoneAiOrder {
    /** 짐작한 일 하나. [sure]=가볍고 분명해서 이름을 부른 말이면 묻지 않고 해도 된다. */
    class Offer(val plan: VoiceResult.Do, val question: String, val sure: Boolean = false)
    enum class Not { /** 시킨 말이 아니다. */ TALK, /** 할 수 없는 일이다. */ CANNOT, /** 끄기·닫기처럼 짐작으로는 하지 않는 일이다. */ HEAVY, /** 모르겠다. */ UNCLEAR }

    const val HEAVY = "끄거나 닫는 일은 짐작으로 하지 않습니다. “노트북 꺼 줘”, “창 닫아 줘”처럼 똑똑히 말씀해 주세요."

    private const val MAX_LINES = 4
    private const val MAX_LINE = 60

    /** [raw]=AI의 답, [said]=사용자가 한 말. 한 줄이라도 우리 명령이 아니거나 되돌리기 어려우면 모두 버린다. 되면 [Offer], 안 되면 [Not]. */
    fun plan(raw: String, said: String, ctx: VoiceContext): Any {
        val l = raw.lines().map { it.trim().trim('"', '“', '”', '-', '*', '.', '`').trim() }.filter { it.isNotEmpty() }
        when (l.firstOrNull()?.replace(" ", "")) { "안함" -> return Not.TALK; "못함" -> return Not.CANNOT; "위험" -> return if (told(said)) Not.TALK else Not.HEAVY; "되묻기", null -> return Not.UNCLEAR }
        if (l.size > MAX_LINES || l.any { it.length > MAX_LINE || '○' in it }) return Not.UNCLEAR
        if (told(said)) return Not.TALK
        val got = l.map { VoiceIntent.parse(it, ctx) as? VoiceResult.Do ?: return Not.UNCLEAR }
        val steps = got.flatMap { it.steps }
        if (steps.any(::never)) return Not.HEAVY
        if (steps.isEmpty() || steps.size > VoiceMessages.MAX_STEPS) return Not.UNCLEAR
        val labels = got.flatMap { it.labels }
        return Offer(VoiceResult.Do(steps, labels, said), question(steps, labels, l.joinToString(" ")), sure(steps, said, l.joinToString(" ")))
    }

    /** 되돌리기 쉬운 일. 여기 없는 일은 모두 묻는다. */
    private val LIGHT = setOf(VoiceOp.VOL, VoiceOp.BRIGHT, VoiceOp.SCROLL, VoiceOp.SCROLL_LINES, VoiceOp.SCROLL_PAGES, VoiceOp.ZOOM, VoiceOp.ZOOM_SET,
        VoiceOp.MEDIA, VoiceOp.SPEED, VoiceOp.SPEED_SET, VoiceOp.SEEK, VoiceOp.CAPTION, VoiceOp.FULLSCREEN, VoiceOp.BACK, VoiceOp.FORWARD,
        VoiceOp.TAB_NEXT, VoiceOp.TAB_PREV, VoiceOp.TAB_GO, VoiceOp.TAB_N, VoiceOp.WIN_GO, VoiceOp.WIN_MIN, VoiceOp.WIN_MAX, VoiceOp.WIN_LEFT, VoiceOp.WIN_RIGHT,
        VoiceOp.DESKTOP, VoiceOp.OPEN, VoiceOp.URL, VoiceOp.SEARCH, VoiceOp.SEARCH_ON, VoiceOp.SETTINGS, VoiceOp.CLICK, VoiceOp.INFO, VoiceOp.SCREENSHOT,
        VoiceOp.MOUSE_MOVE, VoiceOp.MARKS)
    private val RISKY = Regex("삭제|지워|지우|지움|비워|비우|휴지통|보내|보낼|전송|결제|구매|주문|송금|이체|버리|버려|초기화|포맷|제거|해지|탈퇴|로그아웃|종료|전원|재부팅|다시 ?시작|저장 ?(?:안|하지)|(?:모두|전체|다) ?(?:닫|꺼|끄)|(?:노트북|컴퓨터|피시).{0,8}(?:꺼|끄|끌)")
    /** 누르면 무슨 일이 이어질지 모르는 단추 이름. */
    private val RISKY_TARGET = Regex("확인|^예$|^네$|동의|허용|수락|설치|게시|올리|등록|나가|닫|끄|안 ?함|send|delete|remove|pay|buy|submit|ok|yes", RegexOption.IGNORE_CASE)
    /** 시키는 끝말. 불평·혼잣말("못 보겠네")은 짐작이 애매해 묻는다. */
    private val ORDERING = Regex("(?:줘|줄래|주라|주세요|해|해라|해봐|켜|꺼)요?[.!~]*$")

    private fun sure(steps: List<VoiceStep>, said: String, order: String): Boolean {
        val s = steps.singleOrNull() ?: return false
        if (s.op !in LIGHT || !ORDERING.containsMatchIn(said.trim()) || RISKY.containsMatchIn(said) || RISKY.containsMatchIn(order)) return false
        if (s.op != VoiceOp.CLICK) return true
        // 누를 이름은 사용자가 말한 것이어야 한다: AI가 지어낸 단추는 묻는다.
        val name = s.s.orEmpty()
        return !RISKY_TARGET.containsMatchIn(name) && name.filterNot(Char::isWhitespace) in said.filterNot(Char::isWhitespace)
    }

    private val TOLD = Regex("(?:더라고?|다며|라며|던데|대|[았었했졌렸났갔왔]어|겠지|싫어|부럽다|부러워|대단해|신기해)요?[.!~]*$")
    private val HEARSAY = Regex("(?:더라고?|다며|라며|던데)요?[.!~]*$")
    /** "우리 집 티비 화면 진짜 커": 남의 것 이야기. 끝이 시키는 말이면 아니다. */
    private val OURS = Regex("(?:내|우리|제) ?(?:집|학교|반|친구|형|누나|언니|오빠|동생|엄마|아빠|할머니|할아버지|선생님)")
    private val ASKS = Regex("(?:조용히|좀|[겨려춰워]|줘|줄래|주세요|봐|자|해|켜|꺼|래|대)요?[.!~]*$")
    /** "처음으로 해 봤어": 이미 한 일이다. */
    private val TRIED = Regex("봤(?:어|다|거든|는데)요?[.!~]*$")
    private val OTHERS = Regex("(?:친구|형|누나|언니|오빠|동생|엄마|아빠|할머니|할아버지|선생님|사람|유튜버|학교|회사|우리 ?집)들?(?:은|는|이|가|에서|도|에|께서)?(?=\\s)")
    private val IF_ASK = Regex("(?:하면|으면|려면)\\s.*(?:[?]|어때|될까|되나)$")

    /** 남의 이야기를 전하거나("그 사람 요즘 영상 안 올리더라") 어떠냐고 묻는 말("전체 화면으로 하면 덜 끊겨?"): AI가 명령으로 옮겨도 묻지 않는다. */
    fun told(said: String): Boolean { val t = said.trim(); return HEARSAY.containsMatchIn(t) || OTHERS.containsMatchIn(t) && TOLD.containsMatchIn(t) || OURS.containsMatchIn(t) && !ASKS.containsMatchIn(t) || TRIED.containsMatchIn(t) || IF_ASK.containsMatchIn(t) }

    /** AI의 짐작으로는 물어보지도 않는 일. */
    fun never(s: VoiceStep) = VoiceIntent.heavy(s) || s.op in setOf(VoiceOp.WIN_CLOSE_ALL, VoiceOp.TIMER, VoiceOp.TIMER_CANCEL, VoiceOp.SCREEN_OFF)

    /** "밝기를 줄일까요?" 짧게 다 말할 수 없으면 할 일을 차례로 늘어놓고 묻는다: 무엇을 할지 숨기지 않는다. */
    fun question(steps: List<VoiceStep>, labels: List<String>, order: String): String {
        val s = VoiceReply.sentence(steps, order)
        val whole = steps.size <= 2 && steps.all { x -> x.s == null || x.op == VoiceOp.SETTINGS || x.s.none { it in '가'..'힣' } && x.op.s == VoiceOp.Text.WORD || x.s.split("\n").all { it in s } }
        val stem = s.removePrefix("네, ").removeSuffix("겠습니다.")
        return if (whole && stem.length < s.length) will(stem) + "까요?" else labels.joinToString(", ") + ". 이렇게 할까요?"
    }

    /** "줄이"→"줄일", "열"→"열", "닫"→"닫을". */
    private fun will(stem: String): String {
        val c = stem.last()
        if (c !in '가'..'힣') return stem + "할"
        return when ((c - '가') % 28) { 0 -> stem.dropLast(1) + (c + 8); 8 -> stem; else -> stem + "을" }
    }

    private val YES = Regex("(?:응+|웅|어+|네+|넵|넹|예|그래|좋아|맞아|오케이|ok|ㅇㅇ|당연하지)*(?:응|웅|어|네|넵|넹|예|그래|그래줘|좋아|좋아요|맞아|맞아요|오케이|ok|ㅇㅇ|당연하지|해|해줘|해줘요|해주세요|그렇게해|그렇게해줘|그렇게해주세요|부탁해|부탁해요)", RegexOption.IGNORE_CASE)
    private val NO = Regex("(?:아니|아니야|아니요|아뇨|아냐|됐어|됐어요|싫어|안돼|노)*(?:아니|아니야|아니요|아뇨|아냐|됐어|됐어요|싫어|싫어요|안해|안돼|노|하지마|하지마요|하지마세요|하지말아줘|취소|취소해|취소해줘|그만)")

    /** 물어본 것에 한 대답: true=하라, false=하지 마라, null=다른 말. */
    fun answer(text: String): Boolean? {
        val q = (VoiceName.strip(text)?.rest?.ifEmpty { null } ?: text).filter { !it.isWhitespace() && it !in ".,!~…" }
        return if (YES.matches(q)) true else if (NO.matches(q)) false else null
    }
}
