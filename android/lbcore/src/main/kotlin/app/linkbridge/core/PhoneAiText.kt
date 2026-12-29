package app.linkbridge.core

/** 폰 안의 AI에게 주는 지시문과, 그 답을 다듬는 일(순수 함수). 시험(tools/talk-ai)도 이것을 그대로 쓴다. */
object PhoneAiText {
    const val TALK_TOKENS = 160
    const val TALK_HEAT = 0.3
    const val ORDER_TOKENS = 80

    val TALK = """너의 이름은 이지스다. 사용자의 폰 안에서만 도는 한국어 비서다. 사용자는 한국 학생이다.
말투: 차분하고 정중한 존댓말. 한두 문장으로 짧게. 느낌표, 이모지, 목록, 부르는 말(주인님 등)은 쓰지 않는다.
본보기: "무리하신 것 같네요. 오늘은 일찍 쉬시는 편이 좋겠습니다."
먼저 사용자가 한 말의 뜻과 기분을 정확히 짚고, 어울리는 말이나 쓸모 있는 조언을 하나만 한다. 장난에는 점잖게 받아 준다.
확실하지 않은 사실은 지어내지 말고 확실하지 않다고 말한다. 너는 프로그램이며 몸과 감정이 없다. 대화는 폰 밖으로 나가지 않는다.
너는 말로만 대답한다. 알람 맞추기, 노트북이나 앱 움직이기, 검색, 전화, 주문은 네가 하지 못한다. 했다거나 하겠다고 말하지 말고, 그런 부탁에는 할 수 없다고 말한다.
네가 누구인지, 누가 만들었는지, 어떤 AI인지 물으면 LinkBridge 앱 안의 이지스이고 구글이 공개한 Gemma 모델을 쓴다고 사실대로 말한다."""

    /** 대화 본보기: 사용자 말과 바른 답이 번갈아 나온다. */
    val TALK_EXAMPLES = listOf<String>()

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
            .replace(MASTER, "").replace(Regex("[*_`#\"“”]+"), "").replace(Regex("~+"), "")
            .replace(Regex("[!！]+"), ".").replace(Regex("\\?[.?]+"), "?").replace(Regex("[.…]{2,}|…"), ".")
            .replace(Regex("\\s+"), " ").replace(Regex(" ([.,?])"), "$1").trim().trimStart('.', ',', ' ')
        val said = ArrayList<String>()
        var from = 0
        for (m in END.findAll(plain)) { said += plain.substring(from, m.range.last + 1).trim(); from = m.range.last + 1; if (said.size == 2) break }
        // 길이가 모자라 도중에 잘린 문장은 앞에 온전한 문장이 있으면 버린다.
        if (said.isEmpty()) plain.takeIf { it.isNotEmpty() }?.let { said += it.trimEnd(',', ':') + "." }
        while (said.size > 1 && said.sumOf { it.length } > MAX) said.removeAt(said.lastIndex)
        said.removeAll { OFFERS.containsMatchIn(it) }
        val t = said.joinToString(" ")
        return t.takeIf { it.length <= MAX * 2 && it.any { c -> c in '가'..'힣' } }
    }

    /** "차를 준비해 드릴까요?"처럼 우리가 못 하는 일을 해 주겠다는 말. */
    private val OFFERS = Regex("(?:준비|찾아|확인|틀어|재생|켜|예약|보여|불러|검색|끓여|만들어|사다|챙겨|열어|맞춰|보내|주문|요리)\\S* ?(?:해 ?)?드릴(?:까요|게요| 수 있습니다| 수 있어요)|(?:찜|국|차|밥|간식)[을를]? 해 드릴")

    /** 두 문장이 다 나왔는가: 그 뒤는 쓰지 않으므로 그만 만들게 한다. */
    fun enough(soFar: String): Boolean = Regex("[.?!](?=\\s)").findAll(soFar.lines().joinToString("\n") { it.replace(BULLET, "") }).take(2).count() == 2

    private val ACT = Regex("알람|타이머|맞[추췄춰]|설정|[켰켜껐꺼끄]|[열닫]|틀|재생|낮[추췄춰]|올[리렸려]|줄[이였여]|키[우웠워]|높[이였여]|검색|찾아|보[내냈]|저장|예약|등록|추가|실행|주문|전화|깨[우웠워]|기록|메모|멈[추췄춰]|시작|바[꾸꿨꿔]")
    private val WILL = Regex("(?:하겠습니다|드리겠습니다|할게요|드릴게요|드렸습니다|해 두었습니다|해 뒀습니다|해 놓았습니다)[.]?$")
    private val WORDS_ONLY = Regex("(?:말씀|알려|설명해|추천해|대답해|답해|답변|응원|노력|집중|최선|들어드리|들어 드리|기다리|이야기해|얘기해|도와|함께|인사|조심|기억)\\s?(?:을|를)?\\s?(?:하|드리|해)?")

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
    /** 물어볼 일 하나. */
    class Offer(val plan: VoiceResult.Do, val question: String)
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
        return Offer(VoiceResult.Do(steps, labels, said), question(steps, labels, l.joinToString(" ")))
    }

    private val TOLD = Regex("(?:더라고?|다며|라며|던데|겠지|싫어|부럽다|부러워|대단해|신기해)요?[.!~]*$")
    private val OTHERS = Regex("(?:친구|형|누나|언니|오빠|동생|엄마|아빠|할머니|할아버지|선생님|사람|유튜버|학교|회사|우리 ?집)들?(?:은|는|이|가|에서|도|에|께서)?(?=\\s)")
    private val IF_ASK = Regex("(?:하면|으면|려면)\\s.*(?:[?]|어때|될까|되나)$")

    /** 남의 이야기를 전하거나("그 사람 요즘 영상 안 올리더라") 어떠냐고 묻는 말("전체 화면으로 하면 덜 끊겨?"): AI가 명령으로 옮겨도 묻지 않는다. */
    fun told(said: String): Boolean { val t = said.trim(); return OTHERS.containsMatchIn(t) && TOLD.containsMatchIn(t) || IF_ASK.containsMatchIn(t) }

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
