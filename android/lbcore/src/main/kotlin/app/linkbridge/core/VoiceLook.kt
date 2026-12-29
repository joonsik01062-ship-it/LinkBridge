package app.linkbridge.core

import java.util.Base64

/**
 * 이름 없는 그림 단추를 모양으로 말해 누르기(순수 함수). 노트북이 단추 그림만 모아 보내면 폰 안의 AI가 그림마다 이름(영어)을 붙이고,
 * 말한 모양과 이름이 맞는 것이 **꼭 하나**이고 그것만 크게 다시 물어도 같을 때만 누른다. 그 밖에는 번호를 묻는다.
 * AI에게 "어느 것?"이라고 묻지 않는 까닭: 없는 모양도 비슷한 것을 골랐다(잰 것: tools/talk-ai/see).
 */
object VoiceLook {
    const val FEATURE = "voice_look"
    const val LIST = "The image shows small icon buttons, each with a red number. For every number write one line 'number: icon name' using one to three English words. Do not skip any number. No other text."
    const val LIST_ASK = "List every icon."
    const val LIST_TOKENS = 300
    const val NAME = "The image is one button from a computer screen. Name the icon on it in one to three English words. Answer only the name."
    const val NAME_ASK = "Icon name?"
    const val NAME_TOKENS = 12
    const val MAX_ICONS = 25
    const val MAX_PIC_BODY = 60 * 1024

    /** [weighty]=지우기·보내기·사기처럼 보여 늘 되묻는다. */
    class Kind(val words: List<String>, val names: List<String>, val weighty: Boolean = false)

    /** 작은 그림에서 다른 이름으로 자주 불리는 것: 말한 모양이 하나도 안 보이면 이렇게 불린 단추만 크게 다시 본다. */
    private val MIXED = mapOf("fullscreen" to listOf("refresh", "square", "frame", "corners"), "funnel" to listOf("triangle", "cone"), "play" to listOf("triangle"), "minus" to listOf("line", "bar"), "ellipsis" to listOf("dots"))

    private fun k(words: String, names: String, weighty: Boolean = false) = Kind(words.split(","), names.split(","), weighty)

    private val KINDS = listOf(
        k("하트,마음", "heart"), k("톱니,톱니바퀴", "gear,cog"), k("휴지통,쓰레기통", "trash,bin,delete", true),
        k("돋보기", "magnifying glass,magnifier,search"), k("별,별표", "star"), k("종,종모양,알림종", "bell"), k("집,홈", "home,house"),
        k("공유", "share"), k("내려받기,다운로드,아래화살표,아래로향한화살표,내려받기화살표", "download,down arrow"),
        k("업로드,올리기,위화살표,위로향한화살표", "upload,up arrow"), k("재생,재생세모,세모,재생삼각형", "play"),
        k("일시정지,일시멈춤", "pause"), k("더하기,플러스,십자", "plus"), k("빼기,마이너스", "minus"),
        k("엑스,x,닫기,닫기엑스,가위표", "close,cross"), k("연필,펜", "pencil,pen"), k("편지,봉투,편지봉투,메일", "mail,email,envelope"),
        k("카메라,사진기", "camera"), k("마이크", "microphone,mic"), k("스피커,소리,음량", "volume,speaker,sound"),
        k("책갈피,북마크", "bookmark"), k("새로고침,새로고침화살표,동그란화살표", "refresh,reload"), k("자물쇠,잠금,열쇠잠금", "lock,padlock"),
        k("사람,프로필", "person,user,profile"), k("장바구니,카트,쇼핑카트", "cart", true),
        k("줄세개,줄3개,작대기세개,삼선,햄버거,메뉴", "menu,list,hamburger"), k("점세개,점3개,점점점", "ellipsis,three dots,more"),
        k("엄지,엄지척,좋아요,좋아요손", "thumb,thumbs"), k("종이비행기,비행기,보내기,보내기비행기", "paper airplane,paper plane,send", true),
        k("달력", "calendar"), k("시계", "clock"), k("핀,지도핀,위치,위치핀,위치표시", "pin,location"), k("깔때기,필터", "funnel,filter"),
        k("폴더", "folder"), k("프린터,프린트,인쇄", "printer,print"), k("눈,눈알", "eye"), k("달,초승달", "moon,crescent"),
        k("해,햇님,해님,태양", "sun"), k("물음표", "question"), k("전체화면,전체화면네모,네귀퉁이", "fullscreen,full screen,expand"),
        k("뒤로,왼쪽화살표,뒤로가는화살표,뒤로화살표", "back,back arrow,left arrow"),
    )

    /** [where]="", tl, tr, bl, br, top, bottom, left, right. */
    class Want(val said: String, val kind: Kind, val where: String)

    private val TAIL = listOf("모양의", "모양", "아이콘", "버튼", "단추", "그림", "표시", "짜리", "같은", "거", "것")
    private val WHERE = listOf(
        "오른쪽위" to "tr", "오른쪽상단" to "tr", "왼쪽위" to "tl", "왼쪽상단" to "tl", "오른쪽아래" to "br", "오른쪽하단" to "br", "왼쪽아래" to "bl", "왼쪽하단" to "bl",
        "맨위" to "top", "위쪽" to "top", "맨아래" to "bottom", "아래쪽" to "bottom", "오른쪽" to "right", "왼쪽" to "left", "위에" to "top", "아래" to "bottom",
    )
    private val COLOR = listOf("빨간색", "빨간", "파란색", "파란", "노란색", "노란", "초록색", "초록", "검은색", "검은", "하얀색", "하얀", "흰색", "흰")

    private fun trim(x: String): String {
        var s = x
        while (true) s = s.removeSuffix(TAIL.firstOrNull { s.length > it.length && s.endsWith(it) } ?: return s)
    }

    private fun kind(core: String): Kind? = KINDS.firstOrNull { core in it.words }
        // "녹음 마이크"처럼 앞에 말이 붙은 것. 한 글자 낱말(별·종·해)은 다른 말의 끝일 수 있어 뺀다.
        ?: KINDS.firstOrNull { k -> k.words.any { it.length >= 2 && core.endsWith(it) } }

    /** 누를 이름으로 들은 말([name])이 단추 모양이면 무엇을 찾는지, 아니면 null. */
    fun want(name: String): Want? {
        var s = trim(name.filter { it.isLetterOrDigit() }.lowercase())
        KINDS.firstOrNull { s in it.words }?.let { return Want(name, it, "") } // "왼쪽 화살표"의 왼쪽은 자리가 아니다
        var where = ""
        WHERE.firstOrNull { s.startsWith(it.first) }?.let { where = it.second; s = s.removePrefix(it.first).removePrefix("에있는").removePrefix("있는").removePrefix("의") }
        COLOR.firstOrNull { s.startsWith(it) && s.length > it.length }?.let { s = s.removePrefix(it) }
        SIZE.firstOrNull { s.startsWith(it) && s.length > it.length }?.let { s = s.removePrefix(it) }
        return kind(trim(s))?.let { Want(name, it, where) }
    }

    /** 규칙이 '이름 누르기'로 읽지 못한 말("줄 세 개 눌러 줘")에서 모양 누르기를 찾는다. 누르라는 말이 아니면 null. */
    fun said(heard: String): Want? {
        val t = (VoiceName.strip(heard)?.rest?.ifEmpty { null } ?: heard).filter { it.isLetterOrDigit() }
        val end = PRESS.firstOrNull { t.length > it.length && t.endsWith(it) } ?: return null
        return want(t.removeSuffix(end).removeSuffix("을").removeSuffix("를"))
    }

    private val SIZE = listOf("작은", "큰")
    private val PRESS = listOf("눌러주세요", "눌러줄래", "눌러줘요", "눌러줘", "눌러봐", "눌러", "클릭해주세요", "클릭해줘", "클릭해", "클릭")

    fun matches(kind: Kind, english: String): Boolean {
        val t = " " + english.lowercase().map { if (it in 'a'..'z') it else ' ' }.joinToString("").split(" ").filter { it.isNotEmpty() }.joinToString(" ") + " "
        return kind.names.any { " $it " in t }
    }

    /** "1: Heart icon" 줄들. 번호가 겹치면 앞의 것. */
    fun names(answer: String, n: Int): Map<Int, String> {
        val out = LinkedHashMap<Int, String>()
        for (line in answer.split('\n', '|')) {
            val t = line.trim()
            val digits = t.takeWhile { it.isDigit() }
            val no = digits.toIntOrNull() ?: continue
            val rest = t.substring(digits.length).trimStart(':', '.', ')', '-', ' ')
            if (no in 1..n && rest.isNotEmpty()) out.putIfAbsent(no, rest)
        }
        return out
    }

    /** 노트북이 보낸 단추 그림 모음. [at]=창 안의 가운데 자리(0~100), [heavy]=이름이 되돌리기 어려워 보이는 번호, [sheet]=한 줄에 [cols]칸, 칸 한 변 [cell]점인 그림(JPEG). */
    class Pic(val id: String, val at: List<Pair<Int, Int>>, val heavy: Set<Int>, val cols: Int, val cell: Int, val sheet: ByteArray) {
        val n get() = at.size
        /** [no]번 칸의 왼쪽·위. */
        fun cellAt(no: Int) = ((no - 1) % cols) * cell to ((no - 1) / cols) * cell
        fun inside(no: Int, where: String): Boolean {
            val (x, y) = at[no - 1]
            return when (where) {
                "tr" -> x > 50 && y < 50
                "tl" -> x <= 50 && y < 50
                "br" -> x > 50 && y >= 50
                "bl" -> x <= 50 && y >= 50
                "top" -> y < 50
                "bottom" -> y >= 50
                "left" -> x < 50
                "right" -> x >= 50
                else -> true
            }
        }
    }

    fun parsePic(body: ByteArray): Pic? = runCatching {
        if (body.size > MAX_PIC_BODY) return null
        val o = Json.parseObject(body)
        fun num(j: Json?) = (j as? Json.Num)?.asU64()?.takeIf { it <= 512u }?.toInt()
        val id = (o["id"] as? Json.Str)?.v?.takeIf { VoiceMessages.validId(it) } ?: return null
        val at = (o["at"] as? Json.Arr)?.items?.map { p -> (p as Json.Arr).items.let { require(it.size == 2); num(it[0])!! to num(it[1])!! } } ?: return null
        val heavy = (o["w"] as? Json.Arr)?.items?.map { num(it)!! }?.toSet() ?: return null
        val cols = num(o["cols"]) ?: return null
        val cell = num(o["cell"]) ?: return null
        if (at.size !in 1..MAX_ICONS || cols !in 1..MAX_ICONS || cell !in 16..128 || at.any { it.first > 100 || it.second > 100 }) return null
        Pic(id, at, heavy, cols, cell, Base64.getDecoder().decode((o["jpg"] as Json.Str).v))
    }.getOrNull()

    sealed class Pick {
        /** [no]번으로 보인다: 그것만 크게 보여 다시 물은 뒤 [sure]로 정한다. */
        class Check(val no: Int) : Pick()
        /** 하나로 정하지 못했다. [some]=그럴듯한 번호들(없을 수 있다). */
        class Ask(val some: List<Int>) : Pick()
    }

    fun pick(want: Want, pic: Pic, names: Map<Int, String>): Pick {
        val hit = (1..pic.n).filter { pic.inside(it, want.where) && names[it]?.let { x -> matches(want.kind, x) } == true }
        return if (hit.size == 1) Pick.Check(hit[0]) else Pick.Ask(hit)
    }

    /** 말한 모양이 하나도 안 보일 때 하나씩 크게 다시 볼 번호: 다른 이름으로 불렸을 만한 것과, 우리가 모르는 이름이 붙은 것. 많으면(그림이 없다는 뜻이다) 보지 않는다. */
    fun more(want: Want, pic: Pic, names: Map<Int, String>): List<Int> {
        val mixed = MIXED[want.kind.names[0]].orEmpty()
        val l = (1..pic.n).filter { no ->
            val x = names[no]?.lowercase()
            pic.inside(no, want.where) && (x == null || mixed.any { it in x } || KINDS.none { matches(it, x) })
        }
        return if (l.size <= MAX_MORE) l else emptyList()
    }

    private const val MAX_MORE = 4

    /** 다시 물은 이름([again])까지 맞을 때: 눌러도 되면 true, 되물어야 하면 false, 맞지 않으면 null. */
    fun sure(want: Want, pic: Pic, no: Int, again: String): Boolean? = if (!matches(want.kind, again)) null else !(want.kind.weighty || no in pic.heavy)

    const val LOOKING = "단추 그림을 보고 있어요…"
    fun asking(some: List<Int>) = if (some.size > 1) "${some.joinToString(", ") { "${it}번" }} 가운데 몇 번인가요?" else "어느 것인지 확실하지 않아요. 노트북 화면의 번호를 보고 몇 번인지 말해 주세요."
    fun weighty(no: Int) = "${no}번 같은데 되돌리기 어려운 단추일 수 있어서 누르지 않았어요. 맞으면 “${no}번”이라고 말해 주세요."
}
