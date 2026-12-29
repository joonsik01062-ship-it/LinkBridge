package app.linkbridge.core

/**
 * 말로 조작의 낱말집: 동사 꼴(열어 줘·열고·열어서·연 다음…), 숫자, 사이트·프로그램 이름. 글자는 모두 띄어쓰기를 뺀 소문자로 견준다.
 */
internal object VoiceWords {
    /** 동사. 같은 뜻으로 쓰이는 것끼리 묶었다. */
    enum class V {
        NONE, DO, OPEN, ON, RUN, ENTER, GO, BRING, FETCH, SHOW, PLAY, REPLAY, CLOSE, END, OFF, DOWN, UP, LESS, MORE, TURN, PRESS, PICK,
        WRITE, HIT, INPUT, FIND, SEND, PASTE, ERASE, REVERT, RETURN, CUT, STOP, CHANGE, SET, EXIT, LOCK, SHOOT, REFRESH, WIND, HIDE,
        TELL, RESTORE, MAKE, ADD, PUT, SLEEP, FREE, SKIP,
    }

    /** [END]=말이 끝남, [LINK]=뒤로 이어짐(-고, -아서, -ㄴ 다음). */
    enum class Kind { END, LINK }

    /** [asks] 는 "줄래", "줄 수 있어"처럼 물음표가 붙어도 시키는 말인가. */
    class Form(val v: V, val kind: Kind, val asks: Boolean, val polite: Boolean)

    private val ASK = listOf(
        "줄래", "줄래요", "줄수있어", "줄수있어요", "줄수있나", "줄수있나요", "줄수있니", "줄수있을까", "줄수있을까요", "줄수있겠어", "줄수있지",
        "주겠어", "주겠니", "주겠어요", "주실래요", "주시겠어요", "주실수있나요", "주실수있어요", "주면안돼", "주면안될까",
    )
    private val POLITE = listOf("줘", "줘요", "줘봐", "줘봐요", "줘라", "주세요", "주십시오", "주라", "주셔요", "다오", "주면돼", "주면좋겠어", "줘야돼", "줘야지", "봐줘", "봐주세요", "놔줘", "둬줘", "주기",
        // 사투리와 귀여운 말끝
        "줘유", "줘잉", "줘용", "줘여", "줘욤", "주이소", "주소", "주쇼", "주십쇼", "주시오", "주삼", "주셈", "줘봐라", "줘봐유", "주세용", "주세여", "주세욤", "줘야겠다", "줘야겠어", "주자", "주고요",
        "주렴", "주거라", "줍쇼", "달라고", "달라니까", "줘라고", "주겠소", "주실까", "주실까요", "줄까", "줬음해", "줬음좋겠어") + LONG
    /** "꺼 줬으면 좋겠어", "켜 주시면 감사하겠습니다"처럼 길게 부탁하는 말끝. */
    private val LONG get() = listOf("줬으면", "주면", "주시면", "주셨으면").flatMap { a -> listOf("해", "해요", "좋겠어", "좋겠어요", "좋겠는데", "좋겠다", "좋겠네", "좋겠습니다", "고맙겠어", "고맙겠습니다", "감사하겠습니다", "감사하겠어요", "돼", "돼요", "됩니다", "안돼", "안돼요", "안될까", "안될까요").map { a + it } }
    /** 돌려 말하는 시킴: "크롬 열고 싶어", "탭 닫도록 해". 되돌리기 어려운 일에는 쓰지 않는다([soft]). */
    private val HOPE = listOf("고싶어", "고싶은데", "고싶다", "고싶어요", "도록해", "도록해줘", "도록하자", "도록해주세요", "면좋겠어", "면좋겠다", "면좋겠는데", "자고", "거라", "렴", "으렴", "기부탁해", "기부탁", "기부탁드려요", "기좀해", "기좀해줘", "기하자")
    private val TRY = listOf("볼까", "볼래", "볼래요", "보렴", "보거라", "보자고", "버리자", "버려줘", "치워줘")
    fun soft(q: String) = !LONG.any { q.endsWith(it) } && (HOPE + TRY).any { q.endsWith(it) }
    // "눌러 보세요"는 영상 속 설명 말투라 넣지 않는다.
    private val PLAIN = listOf("", "요", "라", "봐", "봐요", "봐봐", "보자", "봐라", "놔", "놔라", "둬", "버려", "야지", "야돼", "봐유", "봐잉", "유", "잉", "봅시다", "놔줘", "놓자", "두자", "놓아", "놓아줘", "둡시다", "놓고싶어")

    val forms: Map<String, Form>
    val maxForm: Int

    init {
        val m = HashMap<String, Form>()
        fun put(s: String, f: Form) { m.putIfAbsent(s, f) }
        /** [stem]+고, [inf]+줘, [adn]+다음. */
        fun verb(v: V, stem: String, inf: String, adn: String) {
            for (t in PLAIN) put(inf + t, Form(v, Kind.END, asks = false, polite = false))
            for (t in POLITE) put(inf + t, Form(v, Kind.END, asks = false, polite = true))
            for (t in ASK) put(inf + t, Form(v, Kind.END, asks = true, polite = true))
            for (t in HOPE) put(stem + t, Form(v, Kind.END, asks = false, polite = true))
            for (t in TRY) put(inf + t, Form(v, Kind.END, asks = true, polite = true))
            for (t in listOf("기", "자", "세요", "으세요", "십시오", "으십시오", "으시오", "시오", "기해", "기해줘")) put(stem + t, Form(v, Kind.END, asks = false, polite = false))
            for (t in listOf("고", "고나서", "고서", "고선", "며", "으며", "자마자", "고나면", "고난다음", "고난다음에", "고난뒤", "고난뒤에", "고난후", "고난후에", "면서", "으면서", "고요")) put(stem + t, Form(v, Kind.LINK, false, false))
            for (t in listOf("서", "주고", "주고나서", "줘서", "가지고", "갖고", "놓고", "두고", "주고서", "보고", "준다음", "준다음에", "준뒤에")) put(inf + t, Form(v, Kind.LINK, false, false))
            for (t in listOf("다음", "다음에", "다음엔", "뒤", "뒤에", "후", "후에", "담에")) put(adn + t, Form(v, Kind.LINK, false, false))
        }
        // 긴 동사를 먼저 넣을 필요는 없다(찾을 때 가장 긴 꼬리를 고른다).
        verb(V.OPEN, "열", "열어", "연"); verb(V.OPEN, "띄우", "띄워", "띄운"); verb(V.OPEN, "펼치", "펼쳐", "펼친"); verb(V.OPEN, "열", "열러", "연")
        verb(V.ON, "켜", "켜", "켠"); verb(V.ON, "키", "켜", "킨")
        verb(V.ENTER, "들어가", "들어가", "들어간"); verb(V.GO, "가", "가", "간"); verb(V.GO, "넘어가", "넘어가", "넘어간")
        verb(V.BRING, "불러오", "불러와", "불러온"); verb(V.BRING, "불러내", "불러내", "불러낸"); verb(V.BRING, "부르", "불러", "부른")
        verb(V.FETCH, "가져오", "가져와", "가져온"); verb(V.FETCH, "꺼내", "꺼내", "꺼낸"); verb(V.FETCH, "데려오", "데려와", "데려온")
        verb(V.SHOW, "보여주", "보여", "보여준"); verb(V.PLAY, "틀", "틀어", "튼")
        verb(V.CLOSE, "닫", "닫아", "닫은"); verb(V.CLOSE, "닫", "닫어", "닫은"); verb(V.OFF, "끄", "꺼", "끈"); verb(V.END, "끝내", "끝내", "끝낸")
        verb(V.DOWN, "내리", "내려", "내린"); verb(V.DOWN, "내려가", "내려가", "내려간")
        verb(V.UP, "올리", "올려", "올린"); verb(V.UP, "올라가", "올라가", "올라간")
        verb(V.LESS, "줄이", "줄여", "줄인"); verb(V.LESS, "낮추", "낮춰", "낮춘")
        verb(V.MORE, "키우", "키워", "키운"); verb(V.MORE, "높이", "높여", "높인"); verb(V.MORE, "늘리", "늘려", "늘린")
        verb(V.TURN, "넘기", "넘겨", "넘긴"); verb(V.PRESS, "누르", "눌러", "누른"); verb(V.PRESS, "눌르", "눌러", "눌른"); verb(V.PICK, "고르", "골라", "고른")
        verb(V.WRITE, "쓰", "써", "쓴"); verb(V.INPUT, "적", "적어", "적은"); verb(V.INPUT, "받아쓰", "받아써", "받아쓴"); verb(V.INPUT, "받아적", "받아적어", "받아적은")
        verb(V.HIT, "치", "쳐", "친"); verb(V.FIND, "찾", "찾아", "찾은"); verb(V.FIND, "알아보", "알아봐", "알아본"); for (t in listOf("들려줘", "들려줘요", "들려주세요", "들려줘봐", "들려주라")) put(t, Form(V.PLAY, Kind.END, false, true)); for (t in listOf("들려줄래", "들려줄래요", "들려줄수있어")) put(t, Form(V.PLAY, Kind.END, true, true)); put("들려주고", Form(V.PLAY, Kind.LINK, false, false))
        verb(V.SEND, "보내", "보내", "보낸"); verb(V.SEND, "옮기", "옮겨", "옮긴"); verb(V.SEND, "붙이", "붙여", "붙인"); verb(V.SEND, "밀", "밀어", "민")
        verb(V.PASTE, "붙여넣", "붙여넣어", "붙여넣은"); verb(V.PASTE, "붙여놓", "붙여놔", "붙여놓은")
        verb(V.ERASE, "지우", "지워", "지운"); verb(V.ERASE, "없애", "없애", "없앤"); verb(V.ERASE, "날리", "날려", "날린"); verb(V.REVERT, "되돌리", "되돌려", "되돌린"); verb(V.REVERT, "돌려놓", "돌려놔", "돌려놓은")
        verb(V.RETURN, "돌아가", "돌아가", "돌아간"); verb(V.CUT, "자르", "잘라", "자른"); verb(V.CUT, "잘라내", "잘라내", "잘라낸")
        verb(V.STOP, "멈추", "멈춰", "멈춘"); verb(V.STOP, "세우", "세워", "세운"); verb(V.CHANGE, "바꾸", "바꿔", "바꾼"); verb(V.SET, "맞추", "맞춰", "맞춘")
        verb(V.EXIT, "나가", "나가", "나간"); verb(V.EXIT, "빠져나가", "빠져나가", "빠져나간"); verb(V.EXIT, "나오", "나와", "나온")
        verb(V.LOCK, "잠그", "잠가", "잠근"); verb(V.LOCK, "잠구", "잠궈", "잠군"); verb(V.SHOOT, "찍", "찍어", "찍은")
        verb(V.REFRESH, "새로고치", "새로고쳐", "새로고친"); verb(V.WIND, "감", "감아", "감은"); verb(V.WIND, "돌리", "돌려", "돌린")
        verb(V.HIDE, "숨기", "숨겨", "숨긴"); verb(V.HIDE, "치우", "치워", "치운"); verb(V.TELL, "알려주", "알려", "알려준"); verb(V.TELL, "말해주", "말해", "말해준")
        verb(V.RESTORE, "살리", "살려", "살린"); verb(V.RESTORE, "되살리", "되살려", "되살린"); verb(V.MAKE, "만들", "만들어", "만든")
        verb(V.PUT, "놓", "놔", "놓은"); verb(V.PUT, "두", "둬", "둔"); verb(V.SEND, "배치하", "배치해", "배치한"); verb(V.SLEEP, "재우", "재워", "재운"); verb(V.FREE, "풀", "풀어", "푼")
        verb(V.SKIP, "건너뛰", "건너뛰어", "건너뛴"); verb(V.SKIP, "넘기", "스킵해", "넘긴")
        verb(V.DO, "하", "해", "한"); verb(V.DO, "하", "하여", "한"); verb(V.DO, "시키", "시켜", "시킨")
        for (t in listOf("부탁해", "부탁해요", "부탁", "부탁드려요", "부탁드립니다", "부탁합니다")) put(t, Form(V.DO, Kind.END, false, true))
        for (t in listOf("봐줘", "봐주세요", "봐줄래")) put(t, Form(V.SHOW, Kind.END, t == "봐줄래", true))
        forms = m
        maxForm = m.keys.maxOf { it.length }
    }

    /** "크롬 실행해 줘"의 '실행'처럼 이름씨로 말하는 동작. */
    val nounVerbs: List<Pair<String, V>> = listOf(
        "실행" to V.RUN, "가동" to V.RUN, "작동" to V.RUN, "구동" to V.RUN, "배치" to V.PUT, "오픈" to V.OPEN, "접속" to V.ENTER, "이동" to V.GO, "진입" to V.ENTER, "시작" to V.RUN, "로딩" to V.BRING, "재생" to V.REPLAY, "플레이" to V.REPLAY,
        "종료" to V.END, "닫기" to V.CLOSE, "클릭" to V.PRESS, "터치" to V.PRESS, "선택" to V.PICK, "입력" to V.INPUT, "타이핑" to V.INPUT, "타자" to V.INPUT, "작성" to V.INPUT,
        "추가" to V.ADD, "전환" to V.CHANGE, "변경" to V.CHANGE, "설정" to V.SET, "조절" to V.SET, "일시정지" to V.STOP, "정지" to V.STOP, "중지" to V.STOP, "스톱" to V.STOP, "스탑" to V.STOP,
        "복구" to V.RESTORE, "복원" to V.RESTORE, "해제" to V.FREE, "삭제" to V.ERASE,
    )

    // ── 숫자 ──

    private val NATIVE = linkedMapOf(
        "열하나" to 11, "열한" to 11, "열두" to 12, "열둘" to 12, "열세" to 13, "열셋" to 13, "열네" to 14, "열넷" to 14, "열다섯" to 15,
        "열여섯" to 16, "열일곱" to 17, "열여덟" to 18, "열아홉" to 19, "스무" to 20, "스물" to 20,
        "하나" to 1, "한" to 1, "둘" to 2, "두" to 2, "셋" to 3, "세" to 3, "넷" to 4, "네" to 4, "다섯" to 5, "여섯" to 6, "일곱" to 7, "여덟" to 8, "여덜" to 8, "아홉" to 9, "열" to 10,
    )
    private const val SINO = "영공일이삼사오육칠팔구"
    val NATIVE_RE = NATIVE.keys.joinToString("|")
    const val SINO_RE = "[영공일이삼사오육칠팔구십백]{1,5}"

    fun native(s: String): Int? = NATIVE[s]

    private fun sino(s: String): Int? {
        if (s == "백") return 100
        if (s.contains('백')) return null // 백 넘는 수는 쓰지 않는다
        val p = s.indexOf('십')
        fun one(c: Char): Int? = when (val i = SINO.indexOf(c)) { -1 -> null; 0, 1 -> 0; else -> i - 1 }
        if (p < 0) return if (s.length == 1) one(s[0]) else null
        if (p > 1 || s.length > p + 2) return null
        val tens = if (p == 0) 1 else one(s[0]) ?: return null
        val u = if (p == s.length - 1) 0 else one(s[p + 1]) ?: return null
        return if (tens == 0) null else tens * 10 + u
    }

    fun number(s: String): Int? = s.toIntOrNull()?.takeIf { it in 0..999 } ?: native(s) ?: sino(s)

    // ── 이름 ──

    enum class Type { SITE, APP, FOLDER, SETTING }

    /** [search] 는 그 사이트 안에서 바로 검색 주소를 만들 수 있는 곳(노트북의 search_on 별명과 같아야 한다). */
    class Known(val name: String, val type: Type, val search: Boolean = false)

    val names: Map<String, Known>

    init {
        val m = HashMap<String, Known>()
        fun add(k: Known, vararg alias: String) { m[key(k.name)] = k; alias.forEach { m[key(it)] = k } }
        fun site(n: String, vararg a: String) = add(Known(n, Type.SITE), *a)
        fun find(n: String, vararg a: String) = add(Known(n, Type.SITE, search = true), *a)
        fun app(n: String, vararg a: String) = add(Known(n, Type.APP), *a)
        find("구글", "google", "구굴", "구글검색", "구글홈"); find("유튜브", "youtube", "유투브", "유트브", "유튜부", "유튭"); find("네이버", "naver", "내이버", "네이버검색")
        find("다음", "daum"); find("네이버 지도", "네이버맵", "지도"); find("구글 지도", "구글맵", "구글맵스", "googlemaps"); find("카카오맵", "카카오지도", "다음지도")
        find("쿠팡", "coupang"); find("위키백과", "위키피디아", "wikipedia"); find("나무위키", "namuwiki"); find("깃허브", "github", "기터브", "깃헙")
        site("지메일", "gmail", "구글메일", "쥐메일"); site("네이버 메일"); site("네이버 카페"); find("네이버 블로그"); find("네이버 뉴스"); find("네이버 웹툰", "웹툰"); find("네이버 쇼핑"); find("네이버 사전")
        find("유튜브 뮤직", "youtubemusic"); find("넷플릭스", "netflix", "넷플", "넷플리스", "넥플릭스", "네플릭스"); site("디즈니플러스", "디즈니", "디플"); site("티빙"); site("웨이브"); find("왓챠"); site("쿠팡플레이"); find("치지직"); find("트위치", "twitch"); site("숲")
        site("인스타그램", "인스타", "instagram"); site("페이스북", "facebook", "페북"); site("트위터", "twitter"); site("스레드"); site("티스토리"); site("브런치"); site("에브리타임", "에타")
        site("구글 드라이브", "드라이브"); site("구글 문서", "구글독스"); site("구글 시트"); site("구글 캘린더"); site("구글 번역", "번역기"); site("구글 클래스룸", "클래스룸"); site("파파고", "papago")
        find("스택오버플로", "스택오버플로우"); find("11번가", "십일번가"); find("지마켓"); site("옥션"); site("당근", "당근마켓"); site("무신사"); site("알리익스프레스", "알리"); find("아마존", "amazon"); site("배달의민족", "배민"); site("디시인사이드", "디시"); site("에펨코리아", "펨코")
        app("크롬", "chrome", "구글크롬", "크로움"); app("엣지", "edge", "마이크로소프트엣지", "에지"); app("파이어폭스", "firefox"); app("웨일", "whale", "네이버웨일"); app("인터넷", "브라우저", "웹브라우저", "인터넷창")
        app("메모장", "notepad", "노트패드"); app("계산기", "calculator"); app("그림판", "paint"); app("파일 탐색기", "탐색기", "윈도우탐색기", "내컴퓨터", "내pc", "내피시", "파일탐색기창"); app("작업 관리자", "작업관리자창"); app("제어판")
        app("워드", "word", "마이크로소프트워드"); app("엑셀", "excel"); app("파워포인트", "powerpoint", "피피티", "ppt", "파포"); app("아웃룩", "outlook"); app("원노트"); app("한글", "한컴", "아래아한글", "한컴오피스", "hwp"); app("한쇼"); app("한셀")
        app("카카오톡", "카톡", "까톡", "kakaotalk"); app("디스코드", "discord", "디코"); app("슬랙", "slack"); app("줌", "zoom"); app("팀즈", "teams"); app("텔레그램", "telegram"); app("라인"); app("스카이프")
        app("스팀", "steam"); app("리그 오브 레전드", "롤"); app("발로란트", "발로"); app("마인크래프트", "마크"); app("로블록스"); app("메이플스토리", "메이플"); app("배틀그라운드", "배그"); app("오버워치", "옵치"); app("에픽게임즈")
        app("포토샵", "photoshop"); app("일러스트레이터", "일러", "일러스트"); app("프리미어", "프리미어프로", "어도비프리미어"); app("피그마", "figma"); app("블렌더"); app("오비에스", "obs"); app("캡컷")
        app("비주얼 스튜디오 코드", "vscode", "브이에스코드", "비주얼스튜디오코드", "브이에스씨", "vs코드", "비쥬얼스튜디오코드", "브스코드"); app("비주얼 스튜디오"); app("파이참", "pycharm"); app("파이썬", "python"); app("인텔리제이"); app("안드로이드 스튜디오"); app("유니티"); app("터미널")
        app("노션", "notion"); app("옵시디언", "obsidian"); app("스포티파이", "spotify"); app("멜론", "melon"); app("팟플레이어"); app("곰플레이어"); app("원드라이브"); app("캡처 도구", "캡쳐도구"); app("스티커 메모"); app("카메라", "카메라앱"); app("시계"); app("날씨앱"); app("반디집"); app("알집"); app("브이엠웨어")
        fun folder(n: String, vararg a: String) = add(Known(n, Type.FOLDER), *(a.toList() + a.map { it + "폴더" } + "${n}폴더").toTypedArray())
        folder("다운로드", "다운로드함", "다운로드파일", "다운로드받은파일", "다운받은파일", "내려받은파일", "다운받은거", "내려받기", "받은파일", "downloads", "다운로드된파일"); folder("문서", "내문서", "도큐먼트", "문서함"); folder("사진", "사진첩", "내사진"); folder("동영상", "내동영상"); folder("음악"); folder("휴지통")
        // 많이 쓰는 이름들. 노트북이 검색 주소를 모르는 곳은 그 사이트를 열고 찾는다.
        site("오늘의집"); site("마켓컬리", "컬리"); site("올리브영", "올영"); site("번개장터", "번장"); site("중고나라"); site("테무", "temu"); site("쉬인"); site("큐텐"); site("이베이", "ebay"); site("에스에스지", "ssg", "쓱닷컴"); site("이마트몰", "이마트"); site("롯데온"); site("위메프"); site("티몬"); site("지그재그"); site("에이블리"); site("이십구센치", "29cm"); site("이케아"); site("다이소몰", "다이소"); site("홈플러스"); site("하이마트"); site("다나와"); site("에누리")
        site("교보문고", "교보"); site("예스24", "yes24", "예스이십사", "예스이사"); site("알라딘"); site("리디북스", "리디"); site("밀리의 서재"); site("카카오페이지"); site("카카오웹툰"); site("네이버 시리즈"); site("레진코믹스")
        site("네이버 증권"); site("네이버 부동산"); site("네이버 밴드"); site("네이버 페이"); site("네이버 캘린더"); site("네이버 클로바"); site("네이버 지식인", "지식인"); site("다음 카페"); site("다음 메일"); site("다음 뉴스"); site("구글 포토"); site("구글 뉴스"); site("구글 미트"); site("구글 어스"); site("구글 킵"); site("구글 슬라이드"); site("구글 폼"); site("구글 플레이"); site("구글 학술검색")
        site("챗지피티", "chatgpt", "챗gpt", "지피티", "쳇지피티"); site("클로드"); site("제미나이", "재미나이"); site("코파일럿"); site("퍼플렉시티"); site("뤼튼"); site("딥엘", "deepl"); site("캔바", "canva"); site("미리캔버스"); site("망고보드"); site("감마")
        site("인프런"); site("유데미"); site("코세라"); site("클래스101"); site("프로그래머스"); site("백준"); site("릿코드"); site("벨로그"); site("이비에스", "ebs"); site("메가스터디"); site("이투스"); site("대성마이맥"); site("칸아카데미"); site("듀오링고"); site("엔트리"); site("스크래치")
        site("핀터레스트", "pinterest"); site("링크드인", "linkedin"); site("레딧", "reddit"); site("틱톡", "tiktok"); site("블라인드"); site("클리앙"); site("루리웹"); site("뽐뿌"); site("더쿠"); site("인벤"); site("보배드림"); site("네이트"); site("네이트판"); site("아프리카티비", "아프리카tv")
        site("잡코리아"); site("사람인"); site("원티드"); site("워크넷"); site("알바몬"); site("알바천국"); site("잡플래닛")
        site("정부24", "정부이십사", "정부이사"); site("홈택스"); site("위택스"); site("국세청"); site("고용24"); site("기상청", "날씨누리"); site("우체국"); site("국민연금"); site("건강보험공단"); site("도로교통공단"); site("큐넷")
        site("코레일", "코레일톡"); site("에스알티", "srt"); site("야놀자"); site("여기어때"); site("에어비앤비", "airbnb"); site("스카이스캐너"); site("트립닷컴"); site("아고다"); site("부킹닷컴"); site("익스피디아"); site("하나투어"); site("대한항공"); site("아시아나항공", "아시아나"); site("제주항공")
        site("씨지브이", "cgv"); site("메가박스"); site("롯데시네마"); site("인터파크", "인터파크티켓"); site("멜론티켓"); site("티켓링크"); site("요기요"); site("쿠팡이츠"); site("라프텔"); site("애플 티비")
        site("벅스", "벅스뮤직"); site("지니뮤직"); site("플로뮤직"); site("사운드클라우드"); site("업비트"); site("빗썸"); site("키움증권"); site("미래에셋증권"); site("신한은행"); site("국민은행", "kb국민은행"); site("우리은행"); site("하나은행"); site("농협은행", "농협"); site("기업은행"); site("카카오뱅크", "카뱅"); site("토스뱅크")
        site("연합뉴스"); site("조선일보"); site("중앙일보"); site("동아일보"); site("한겨레"); site("와이티엔", "ytn"); site("케이비에스", "kbs"); site("엠비씨", "mbc"); site("에스비에스", "sbs"); site("제이티비씨", "jtbc"); site("트렐로"); site("드롭박스"); site("애플 뮤직"); site("직방"); site("호갱노노")
        app("피파 온라인", "피파온라인4", "피온", "피파"); app("로스트아크", "로아"); app("서든어택", "서든"); app("던전앤파이터", "던파"); app("스타크래프트"); app("디아블로"); app("배틀넷"); app("에이펙스"); app("카트라이더")
        app("이클립스", "eclipse"); app("애프터이펙트", "애펙"); app("라이트룸"); app("아크로뱃"); app("네이트온"); app("오토캐드"); app("스케치업"); app("한컴타자"); app("곰오디오"); app("녹음기", "음성녹음기"); app("화면 키보드"); app("돋보기"); app("엑스박스")
        m[key("바탕화면폴더")] = Known("바탕 화면", Type.FOLDER)
        fun setting(n: String, vararg a: String) = add(Known(n, Type.SETTING), *(a.toList() + "${n}설정" + "${n}설정창").toTypedArray())
        setting("설정", "윈도우설정", "환경설정", "컴퓨터설정", "노트북설정", "설정창"); setting("블루투스", "bluetooth"); setting("와이파이", "wifi", "와이파이목록"); setting("인터넷 설정", "네트워크"); setting("디스플레이", "화면설정"); setting("소리 설정", "사운드설정"); setting("배터리 설정", "전원설정", "배터리")
        setting("윈도우 업데이트", "업데이트"); setting("프린터"); setting("마우스 설정"); setting("키보드 설정"); setting("알림 설정"); setting("앱 설정", "앱목록"); setting("개인 설정", "테마"); setting("날짜 및 시간", "날짜와시간", "시간설정", "날짜설정"); setting("저장 공간", "저장소"); setting("야간 모드"); setting("시작 프로그램"); setting("언어 설정"); setting("터치패드 설정"); setting("배경 화면"); setting("기본 앱"); setting("프로그램 추가 제거", "프로그램제거")
        for (n in VoiceNames.apps) if (key(n) !in m) app(n)
        for (n in VoiceNames.sites) if (key(n) !in m) site(n)
        names = m
    }

    /** 견주는 꼴: 소문자, 띄어쓰기 없음, 끝의 닷컴 뗌. */
    fun key(s: String): String = s.lowercase().replace(Regex("[\\s\\-_.]+"), "").replace(Regex("(닷컴|점컴|닷넷)$"), "")

    fun known(s: String): Known? = key(s).let { k -> names[k] ?: KIND.find(k)?.let { names[k.substring(0, it.range.first)] } }
    /** "크롬 브라우저", "네이버 홈페이지"의 뒷말. */
    private val KIND = Regex("(?<=..)(?:웹브라우저|브라우저|홈페이지|웹사이트|사이트|어플리케이션|어플|프로그램|앱)$")

    /** 비슷하게 들리는 글자(ㅐ/ㅔ, ㅙ/ㅚ/ㅞ, 된소리)를 하나로 보고 찾는다. 되돌리기 어려운 일에는 쓰지 않는다. */
    fun heard(s: String): Known? = known(s) ?: key(s).takeIf { it.length >= 2 }?.let { alike[fold(it)] ?: close(it) }
    /** 소리(첫소리·가운뎃소리·받침) 하나만 다른 아는 이름. 둘 이상이면 모르는 것으로 본다. */
    private fun close(k: String): Known? {
        if (k.length !in 3..8 || !k.all { it in '가'..'힣' }) return null
        if ((2 until k.length - 1).any { names[k.substring(0, it)] != null }) return null // "네이버 메인"은 네이버 메일이 아니다
        val hit = names.entries.filter { it.key.length == k.length && near(it.key, k) }.map { it.value.name }.distinct()
        return hit.singleOrNull()?.let { known(it) }
    }
    /** 두 글자 이름과 가운뎃소리 하나만 다른 아는 이름("크룸"과 크롬). 짧아서 믿고 열지는 못하고 물을 때만 쓴다. */
    fun twin(x: String): Known? = names.entries.firstOrNull { it.key.length == 2 && near(it.key, x) && x.indices.all { i -> (it.key[i] - '가') / 588 == (x[i] - '가') / 588 && (it.key[i] - '가') % 28 == (x[i] - '가') % 28 } }?.value
    fun near(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var n = 0
        for (i in a.indices) {
            if (a[i] == b[i]) continue
            if (a[i] !in '가'..'힣' || b[i] !in '가'..'힣') return false
            val x = a[i] - '가'; val y = b[i] - '가'
            n += (if (x / 588 != y / 588) 1 else 0) + (if (x % 588 / 28 != y % 588 / 28) 1 else 0) + (if (x % 28 != y % 28) 1 else 0)
            if (n > 1) return false
        }
        return n == 1
    }
    private val alike: Map<String, Known> by lazy { HashMap<String, Known>().also { m -> for ((k, v) in names) if (k.length >= 2) m.putIfAbsent(fold(k), v) } }
    private fun fold(s: String) = String(CharArray(s.length) { i ->
        val c = s[i]
        if (c !in '가'..'힣') c else {
            val x = c - '가'
            val a = when (val h = x / 588) { 1 -> 0; 4 -> 3; 8 -> 7; 10 -> 9; 13 -> 12; else -> h }
            val b = when (val v = x % 588 / 28) { 1 -> 5; 3 -> 7; 10, 11 -> 15; else -> v }
            '가' + a * 588 + b * 28 + x % 28
        }
    })
}
