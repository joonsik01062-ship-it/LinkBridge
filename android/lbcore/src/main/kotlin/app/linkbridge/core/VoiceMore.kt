package app.linkbridge.core

import app.linkbridge.core.VoiceWords.V

/**
 * 말로 조작의 나머지 일(순수 함수): 번호표·옆·색, 예약, 번역, 몇 초·몇 줄·몇 %, 컴퓨터 사정, 설정 화면, 마우스 옮기기, 단축키.
 * 조각 하나가 통째로 맞을 때만 읽는다. 하나라도 남으면 null 이고, 그때는 원래 하던 대로 읽는다.
 */
internal object VoiceMore {
    const val NO_COLOR = "그 색은 못 찾아요. “번호 보여 줘”라고 해 주세요."
    const val NO_TEXT = "번역할 말을 같이 말해 주세요. “안녕하세요 영어로 번역해 줘”처럼요."
    const val SHOW_NUMBERS = "번호 보여 줘"

    /** 여기서 읽는 일들. "아직 못 하는 말" 목록보다 먼저다. */
    private val OPS = setOf(
        VoiceOp.TIMER, VoiceOp.TIMER_CANCEL, VoiceOp.SCREEN_OFF, VoiceOp.TRANSLATE, VoiceOp.SEEK, VoiceOp.SPEED_SET, VoiceOp.SCROLL_LINES, VoiceOp.SCROLL_PAGES, VoiceOp.ZOOM_SET,
        VoiceOp.SETTINGS, VoiceOp.MOUSE_MOVE, VoiceOp.MOUSE_CELL, VoiceOp.WIN_MON, VoiceOp.HOTKEY, VoiceOp.MARKS, VoiceOp.MARK, VoiceOp.CLICK_NEAR, VoiceOp.CLICK_COLOR,
    )
    /** 노트북이 번호표를 띄우는 일. 뒤이은 "7번"은 그 번호다. */
    val NUMBERS = setOf(VoiceOp.MARKS, VoiceOp.CLICK_NEAR, VoiceOp.CLICK_COLOR, VoiceOp.LOOK)
    private val INFOS = setOf("cpu", "ram", "disk", "uptime", "os", "ip", "timer")
    fun mine(s: VoiceStep) = s.op in OPS || s.op == VoiceOp.INFO && s.s in INFOS

    private fun m(p: String, s: String) = VoiceIntent.rx(p).matchEntire(s)
    private fun hit(p: String, s: String) = m(p, s) != null
    private fun st(op: VoiceOp, s: String? = null, n: Int? = null) = listOf(VoiceStep(op, s, n))

    // ── 숫자 ──

    private const val UNIT = "하나|한|둘|두|셋|세|넷|네|다섯|여섯|일곱|여덟|아홉"
    private const val TEN = "열|스물|스무|서른|마흔|쉰|예순|일흔|여든|아흔"
    private const val NAT = "(?:(?:$TEN)(?:$UNIT)?|$UNIT)"
    private const val SINO = "[일이삼사오육칠팔구십백천]{1,7}"
    private const val N = "(\\d{1,4}|$NAT|$SINO)"
    private const val DIG = "영일이삼사오육칠팔구"

    /** "이백오십" → 250. 말이 안 되면 null. */
    private fun sino(s: String): Int? {
        var total = 0
        var one = -1
        var last = 10_000
        for (c in s) {
            val d = DIG.indexOf(c)
            if (d >= 0) { if (one >= 0) return null; one = d; continue }
            val p = when (c) { '십' -> 10; '백' -> 100; '천' -> 1000; else -> return null }
            if (p >= last) return null
            total += (if (one < 0) 1 else one) * p; one = -1; last = p
        }
        return if (one >= 0) total + one else total.takeIf { it > 0 }
    }
    private fun native(s: String): Int? {
        val u = UNIT.split("|")
        fun unit(x: String) = when (val i = u.indexOf(x)) { -1 -> null; in 0..7 -> i / 2 + 1; else -> i - 3 }
        val t = TEN.split("|").firstOrNull { s.startsWith(it) } ?: return unit(s)
        val ten = listOf(10, 20, 20, 30, 40, 50, 60, 70, 80, 90)[TEN.split("|").indexOf(t)]
        return if (s == t) ten else unit(s.removePrefix(t))?.let { ten + it }
    }
    internal fun num(s: String): Int? = s.toIntOrNull() ?: native(s) ?: sino(s)

    private const val HOURS = "(?:(?:$N)시간(반)?)?(?:$N(?:분)(반)?)?"

    // ── 말 조각 ──

    private const val DEV = "(?:컴퓨터|노트북|피시|피씨|pc|시스템|윈도우)"
    private const val PCT = "(?:퍼센트|프로|퍼|%)"
    private const val BIT = "(?:만|정도|쯤|만큼|더|씩|좀)*"
    /** 이름씨 뒤에 붙는 시킴 말끝. */
    private const val PLZ = "(?:하기|해|시켜)?(?:줘|줘요|줘봐|줘라|주세요|주라|줄래|줄래요|줄수있어|줄수있어요|봐)?"
    private val PRESSES = setOf(V.PRESS, V.PICK)
    private val SAY = setOf(V.DO, V.NONE)
    private val SHOWS = setOf(V.OPEN, V.ON, V.SHOW, V.BRING, V.FETCH, V.RUN)
    private val GOES = setOf(V.GO, V.ENTER, V.TURN, V.SHOW, V.SEND, V.CHANGE, V.DO, V.NONE)

    /** "종료 예약 취소", "타이머 꺼": 걸어 둔 예약을 없앤다. [q]=띄어쓰기 없는 말 전체. */
    fun cancelsTimer(q: String) = hit("(?:지금|아까|방금)?(?:(?:$DEV?(?:자동)?(?:종료|끄기|끄는거|꺼지는거|재시작|절전|잠금|걸어둔|걸어놓은)?예약(?:한거|된거|해둔거|해놓은거|걸어둔거)?)|(?:종료|끄기|꺼짐|예약)?타이머)(?:를|을|좀)*(?:다|전부)?(?:취소|해제|삭제|중지|없애|지워|풀어|꺼|멈춰)$PLZ", q)

    /** 번호표는 한 번 누르기만 된다. */
    const val ONE_CLICK = "번호로는 한 번 누르기만 돼요. “7번 눌러”처럼 말해 주세요."
    fun otherClick(q: String) = hit("(?:\\d{1,3}|$SINO)번(?:을|를)?(?:더블|두번|연속|오른쪽|우|가운데)(?:버튼)?(?:으로)?(?:클릭|눌러).{0,4}", q)

    /** 번역하라면서 무엇을 번역할지 말하지 않았다. */
    fun noText(q: String) = hit("(?:(?:이|그|저|지금|현재)?(?:페이지|사이트|화면|글|문장|영상|자막|기사|거|것|단어|파일|문서)(?:전체|전부|다|모두)?(?:를|을|좀)*)?(?:$LANG_RE(?:으로|로))?(?:좀)?번역(?:해|좀해|해서보여|해서알려)(?:줘|줘요|주세요|줄래|봐|주라)?", q) || hit("$LANG_RE(?:으로|로)번역", q)

    /** 못 찾는 색(흰색·검은색·회색·갈색)의 단추. */
    fun badColor(q: String) = VoiceIntent.rx("(?:(?:검은|까만|하얀|하양|검정|흰)색?|(?:회|갈|은|금)색)(?:으로된|으로)?(?:$THING)(?:을|를)?(?:좀|한번)?(?:눌러|누르|클릭|터치)").containsMatchIn(q)

    /**
     * 조각 하나. [q]=띄어쓰기 없는 조각, [k]=동사 앞까지의 글자 수, [v]=동사(없으면 NONE), [body]=동사 앞의 띄어 쓴 글.
     */
    fun read(q: String, k: Int, v0: V, body: String, seg: String, prev: List<VoiceStep>, ctx: VoiceContext): List<VoiceStep>? {
        info(q)?.let { return st(VoiceOp.INFO, it) }
        var b = q.substring(0, k)
        var v = v0
        var t = body
        // "움직여 줘"는 옮기라는 말이다.
        m("(.+?)움직(?:여|이기|이자)(?:줘|줘요|주세요|줄래|봐|라)?", q)?.let { b = it.groupValues[1]; v = V.SEND; t = "" }
        if (v == V.DO || v == V.NONE) for ((n, x) in NOUNS) if (b.length > n.length && b.endsWith(n)) { b = b.removeSuffix(n); t = t.trimEnd().removeSuffix(n).trimEnd(); v = x; break }
        val click = v0 != V.PRESS && v == V.PRESS
        b = b.replace(VoiceIntent.rx("(?:좀|한번)$"), "")
        t = t.replace(VoiceIntent.rx(" ?(?:좀|한번)$"), "")
        if (b.isEmpty()) return null
        return numbers(b, v, ctx.numbers || prev.any { it.op in NUMBERS }) ?: near(t, v, click) ?: color(b, v) ?: timer(q, b, v) ?: screen(b, v) ?: translate(b, v0, body)
            ?: seek(b, v) ?: speed(b, v) ?: lines(b, v) ?: zoom(b, v, seg) ?: mouse(b, v) ?: monitor(b, v, ctx) ?: named(b, v) ?: hotkey(b, v) ?: settings(b, v)
    }
    private val NOUNS = listOf("클릭" to V.PRESS, "터치" to V.PRESS, "선택" to V.PICK, "이동" to V.GO, "변경" to V.CHANGE, "설정" to V.SET, "재생" to V.PLAY, "표시" to V.SHOW, "추가" to V.ADD, "스킵" to V.SKIP)

    // ── 번호표 · 옆 · 색 ──

    private const val THING = "버튼|단추|아이콘|링크|그림|사진|메뉴|칸|항목|글자|글씨|글|네모|동그라미|점|체크박스|썸네일|동영상|영상|거|것"

    private fun numbers(b: String, v: V, open: Boolean): List<VoiceStep>? {
        val word = "(?:화면|버튼|단추|여기|노트북)?(?:에|에다|에다가)?(?:다시|전부|다)?(?:번호표|번호|숫자)(?:들)?(?:를|을|좀)*(?:다시|좀|다|전부)?"
        if (hit(word, b)) return when {
            v == V.ERASE || v == V.HIDE || v == V.OFF || v == V.CLOSE -> st(VoiceOp.MARKS, "hide")
            v == V.SHOW || v == V.OPEN || v == V.ON || v == V.SEND || v == V.HIT -> st(VoiceOp.MARKS, "show") // 띄워·켜·붙여·쳐
            else -> null
        }
        if (v in SAY && hit("(?:화면|버튼)?(?:에)?(?:번호표|번호|숫자)(?:를|을|좀)*(?:보기|달아|매겨|나타내|보이게|붙이기|띄우기)(?:줘|줘요|주세요|줄래|봐)?", b)) return st(VoiceOp.MARKS, "show")
        if (!open || v !in PRESSES && v !in SAY && v != V.OPEN && v != V.GO) return null
        // "두 번 눌러"는 횟수다: 하나·둘 말고 1·일·삼십이로 센 것만 번호로 본다.
        val g = m("(?:번호)?(\\d{1,3}|$SINO)(번)?(?:번호)?(?:$THING)?(?:으로|로|을|를)?", b) ?: return null
        val x = g.groupValues[1]
        if (g.groupValues[2].isEmpty() && !x[0].isDigit() && x.length < 2 && x !in setOf("칠", "팔", "구", "삼", "육")) return null
        if (x == "이" && v !in PRESSES) return null // "이번"
        if ((v == V.GO || v == V.OPEN) && g.groupValues[2].isEmpty()) return null
        if (v == V.NONE && g.groupValues[2].isEmpty() && b != x) return null
        return num(x)?.takeIf { it in 1..200 }?.let { st(VoiceOp.MARK, n = it) }
    }

    private val WAY = linkedMapOf("오른쪽" to "right", "오른편" to "right", "우측" to "right", "왼쪽" to "left", "왼편" to "left", "좌측" to "left", "아래쪽" to "down", "아래" to "down", "밑쪽" to "down", "밑에" to "down", "밑" to "down", "위쪽" to "up", "윗쪽" to "up", "위" to "up", "옆쪽" to "next", "옆" to "next")
    private val WAYS = WAY.keys.joinToString("|")
    private val NOT_NAME = VoiceIntent.rx("(?:.* )?(?:이거|저거|그거|이것|저것|그것|여기|거기|저기|맨|제일|가장|젤|이|그|저|화면|창|탭|마우스|커서|모니터|페이지|노트북|컴퓨터|아래|위|밑|옆|오른쪽|왼쪽|방금|아까|(?:이|그|저) ?(?:$THING))|(?:마우스|맨|제일|가장|젤|화면) .*")

    /** "로그인 옆에 있는 거 눌러". [click]="클릭"이라고 했다: "사진 오른쪽 버튼 클릭"은 오른쪽 클릭일 수 있어 하지 않는다. */
    private fun near(t: String, v: V, click: Boolean): List<VoiceStep>? {
        if (v !in PRESSES && v != V.OPEN) return null
        val g = m("(.+?) (?:바로 ?)?($WAYS)(의|쪽에|에)?(?: ?(?:있는|나온|보이는|붙은))? ?($THING)?(?:을|를)?", t) ?: m("(.+?) ?(?:바로 ?)?(옆|오른쪽|왼쪽|아래|밑)(에)있는 ?($THING)(?:을|를)?", t) ?: return null
        val (_, a, way, at, thing) = g.groupValues
        if (thing.isEmpty() && at.isEmpty() && way != "옆" && way != "밑에") return null
        if (v == V.OPEN && thing.isEmpty()) return null
        if (click && at.isEmpty() && (thing == "버튼" || thing.isEmpty())) return null
        var x = a.replace(VoiceIntent.rx("^(?:(?:화면|여기|이 ?페이지|이 ?화면)(?:에서|에) )+"), "").replace(VoiceIntent.rx(" ?바로$"), "")
        x = x.replace(VoiceIntent.rx(" ?(?:이라고|라고|이라) ?(?:써진|된|적힌|쓰인|써 ?있는|적혀 ?있는|쓰여 ?있는|되어 ?있는|하는)(?= )"), "").replace(VoiceIntent.rx("(?<=\\S) ?(?:버튼|단추|아이콘|링크|글자|글씨)?의?$"), "").trim()
        if (x.isEmpty() || x.length > 20 || NOT_NAME.matches(x) || NOT_NAME.matches(a) || COLOR.keys.any { VoiceIntent.rx("(?:$it)색?").matches(x) }) return null
        return st(VoiceOp.CLICK_NEAR, WAY.getValue(way) + "\n" + x)
    }

    private val COLOR = linkedMapOf(
        "빨간|빨강|뻘건|붉은" to "red", "주황|오렌지(?=색)" to "orange", "노란|노랑" to "yellow", "초록|연두|녹(?=색)|풀(?=색)" to "green",
        "파란|파랑|푸른|하늘(?=색)|남(?=색)|곤(?=색)|청(?=색)" to "blue", "보라" to "purple", "분홍|핑크" to "pink",
    )
    private fun color(b: String, v: V): List<VoiceStep>? {
        if (v !in PRESSES) return null
        for ((k, c) in COLOR) if (hit("(?:여기|저기|거기|화면에|저|그|이)?(?:있는)?(?:$k)(?:(?:색|색깔)?(?:으로된|으로|의)?(?:$THING)|색)(?:을|를)?", b)) return st(VoiceOp.CLICK_COLOR, c)
        return null
    }

    // ── 예약 · 화면 끄기 ──

    /** "30분 뒤에 노트북 꺼 줘", "한 시간 뒤 종료 예약". */
    private fun timer(q: String, b0: String, v: V): List<VoiceStep>? {
        val booked = m("(.*(?:종료|끄기|재시작))예약(?:을|좀)?((?:$HOURS)(?:뒤|후)?(?:에|으로|로)?)", b0) ?: m("(.*?)(?:를|을|으로|로)?예약(?:을|좀)?(?:걸어|잡아)?(?:줘|줘요|주세요|줄래|둬|놔)?", b0)
        val b = booked?.groupValues?.let { it[1] + it.getOrElse(2) { "" }.removeSuffix("으로").removeSuffix("로") } ?: b0
        if (!b.contains("분") && !b.contains("시간")) return null
        val after = "(?:뒤|후|있다가|있다|이따가|이따|지나서|지나면|지난뒤|지난다음|있으면)(?:에는|에|엔)?"
        val dur = VoiceIntent.rx("(?:$HOURS|(반)시간)${if (booked != null) "(?:$after)?" else after}")
        val g = dur.findAll(b).firstOrNull { it.value.contains(VoiceIntent.rx("분|시간")) } ?: return null
        val x = g.groupValues
        fun n(i: Int) = if (x[i].isEmpty()) 0 else num(x[i]) ?: -1
        val h = n(1); val mi = n(3)
        if (h < 0 || mi < 0) return null
        val all = h * 60 + mi + (if (x[2].isNotEmpty() || x[5].isNotEmpty()) 30 else 0)
        if (x[4].isNotEmpty()) return null // "3분 반"은 맞출 수 없다
        val rest = (b.substring(0, g.range.first) + " " + b.substring(g.range.last + 1)).trim().replace(" ", "")
        val r = rest.replace(VoiceIntent.rx("^(?:앞으로|지금부터|정확히|딱)"), "").replace(VoiceIntent.rx("자동으로|저절로|알아서"), "")
        val dev = "(?:(?:이)?$DEV(?:를|을|은|는|좀)?(?:전원)?(?:을|를)?|전원(?:을)?)"
        val name = r.contains(VoiceIntent.rx(DEV)) || r.contains("전원") || booked != null
        val what = when {
            v == V.OFF && hit("(?:화면|모니터)(?:만|을|를|좀)*", r) -> "screen"
            booked != null && hit("(?:화면|모니터)끄기", r) -> "screen"
            v == V.OFF && hit("$dev?", r) || v == V.END && name && hit(dev, r) -> "shutdown"
            (v in SAY || v == V.SET) && hit("$dev?(?:이|가)?(?:종료|끄기)", r) && (name || v == V.DO) -> "shutdown"
            (v in SAY || v == V.SET) && hit("$dev?(?:이|가)?(?:꺼지게|꺼지도록|종료되게|종료되도록|꺼지게끔)", r) -> "shutdown"
            (v in SAY || v == V.SET) && hit("$dev?(?:이|가)?(?:재시작|재부팅|다시시작|리부팅)(?:되게|되도록)?", r) && (name || v == V.DO) -> "restart"
            (v in SAY || v == V.SET || v == V.ON) && hit("$dev?(?:절전|절전모드|잠자기|잠자기모드|슬립모드)(?:로)?", r) || v == V.SLEEP && hit("$dev?", r) -> "sleep"
            v == V.LOCK && hit("(?:$dev|화면(?:을)?)?", r) || v in SAY && hit("(?:$dev|화면)?(?:잠금|잠그기|잠기게)", r) -> "lock"
            else -> return null
        }
        return st(VoiceOp.TIMER, what, all)
    }

    private fun screen(b: String, v: V) = if (v == V.OFF && hit("(?:이|지금|노트북|컴퓨터)?(?:화면|모니터|모니터화면)(?:만|을|를|좀)*", b)) st(VoiceOp.SCREEN_OFF) else null

    // ── 번역 ──

    private val LANG = linkedMapOf(
        "한국어|한국말|한글|우리말" to "ko", "영어" to "en", "일본어|일본말|일어" to "ja", "번체|대만어|중국어번체" to "zh-TW", "중국어|중국말|간체" to "zh-CN", "스페인어" to "es", "프랑스어|불어" to "fr", "독일어" to "de",
        "러시아어" to "ru", "베트남어" to "vi", "태국어" to "th", "이탈리아어" to "it", "포르투갈어" to "pt", "아랍어" to "ar", "인도네시아어" to "id",
    )
    private val LANG_RE = "(?:" + LANG.keys.joinToString("|") + ")"

    /** "안녕하세요 영어로 번역해 줘". 쓸 말은 띄어쓰기 그대로 둔다. */
    private fun translate(b: String, v: V, body: String): List<VoiceStep>? {
        if (!(v in SAY && b.endsWith("번역") || (v == V.SHOW || v == V.TELL) && b.endsWith("번역해서"))) return null
        val t = body.trim().replace(VoiceIntent.rx(" ?번역(?:해서)?$"), "").replace(VoiceIntent.rx(" 좀$"), "")
        val g = m("(.+?) ?($LANG_RE)(?:으로|로)", t) ?: m("()($LANG_RE)(?:으로|로) (.+)", t) ?: return null
        return to(if (g.groupValues[1].isEmpty()) g.groupValues[3] else g.groupValues[1], g.groupValues[2])
    }

    /** "고마워 일본어로 뭐야"·"사과가 영어로 뭐예요". */
    fun asksWord(raw: String): List<VoiceStep>? {
        val g = m("(.+?) ?($LANG_RE)(?:로|으로)는? ?(?:뭐야|뭐예요|뭐에요|뭐지|뭔지 ?알려 ?줘|뭐라고 ?해요?|뭐라고 ?하지|뭐라 ?그래|어떻게 ?말해요?|어떻게 ?해요?|말해 ?줘요?|알려 ?줘요?)[?.!~]*", raw.trim()) ?: return null
        val w = g.groupValues[1].trim()
        val j = w.lastOrNull(); val c = w.getOrNull(w.length - 2)
        // "사과가"의 토씨만 뗀다("작가"·"전문가"는 그대로).
        val x = if (w.length > 2 && !w.contains(' ') && c != null && c in '가'..'힣' && (if ((c - '가') % 28 == 0) j == '가' || j == '는' else j == '은')) w.dropLast(1) else w
        return if (VoiceIntent.rx("(?:.* )?(?:이|그|저|이것|그것|저것|이걸|그걸|이게|그게|저게|이름|뜻|제목|내용|다른|아까|방금)(?:은|는|이|가|을|를)?").matches(x)) null else to(x, g.groupValues[2])
    }

    /** 끄기를 예약해 둔 동안의 "몇 분 남았어". */
    fun asksLeft(q: String) = hit("(?:이제|지금|앞으로)?(?:몇분|몇초|얼마나|몇시간|시간얼마나|시간)(?:이나|정도)?남았(?:어|어요|지|지요|나|나요|니)", q)

    private fun to(raw: String, lang: String): List<VoiceStep>? {
        val x = raw.replace(VoiceIntent.rx("(?:(?:이라는|라는) ?(?:말|단어|문장|글)|이라고|라고)(?:을|를)?$"), "").let { w ->
            val j = w.lastOrNull(); val c = w.getOrNull(w.length - 2)
            if (w.length > 2 && (j == '을' || j == '를') && c != null && c in '가'..'힣' && ((c - '가') % 28 != 0) == (j == '을')) w.dropLast(1) else w
        }.trim()
        if (x.isEmpty() || hit("(?:이|그|저)?(?:이거|그거|저거|거|것|페이지|글|화면|영상|문장|여기|단어)(?:를|을)?", x.replace(" ", ""))) return null
        val to = LANG.entries.first { VoiceIntent.rx("(?:${it.key})").matches(lang) }.value
        return st(VoiceOp.TRANSLATE, "$to\n$x")
    }

    // ── 몇 초 · 배속 · 몇 줄 · 몇 % ──

    private fun seek(b: String, v: V): List<VoiceStep>? {
        if (!b.contains("초") && !b.contains("분") || v !in setOf(V.WIND, V.GO, V.SKIP, V.TURN, V.SEND, V.DO, V.NONE, V.RETURN, V.PLAY)) return null
        val f = "(앞으로|뒤로|전으로|이전으로)?(?:빨리)?"
        val g = m("(?:이(?!십))?(?:영상|동영상|유튜브|비디오|노래|음악|재생)?(?:을|를)?$f(?:${N}분)?(?:${N}초)?$BIT$f(건너뛰기|되감기|되)?", b) ?: return null
        val x = g.groupValues
        val ways = listOf(x[1], x[4]).filter { it.isNotEmpty() }
        val back = when {
            ways.size > 1 -> return null
            ways.size == 1 -> ways[0] != "앞으로"
            x[5].startsWith("되") -> true
            v == V.SKIP || v == V.TURN || x[5] == "건너뛰기" -> false
            else -> return null
        }
        fun n(s: String) = if (s.isEmpty()) 0 else num(s) ?: -1
        val a = n(x[2]); val c = n(x[3])
        if (a < 0 || c < 0) return null
        val all = a * 60 + c
        if (all == 5 || all == 10) return null // 늘 하던 앞뒤 넘기기
        return st(VoiceOp.SEEK, if (back) "back" else "forward", all).takeIf { all in 1..1800 }
    }

    private fun speed(b: String, v: V): List<VoiceStep>? {
        if (v !in setOf(V.PLAY, V.CHANGE, V.SET, V.DO, V.NONE, V.UP, V.DOWN, V.MORE, V.LESS, V.SHOW, V.WIND, V.PUT)) return null
        val head = "(?:이|지금)?(?:영상|동영상|유튜브|비디오)?(?:을|를)?(?:에서)?(?:재생)?"
        val x = (m("$head(?:속도|배속)?(?:를|을)?([0-9.]+|[가-힣]{1,5}?)배속(?:도)?(?:으로|로)?", b) ?: m("$head(?:속도|배속)(?:를|을)?([0-9.]+|[가-힣]{1,5}?)(?:배)?(?:으로|로)", b) ?: m("$head(?:속도|배속)([0-9.]+)", b))?.groupValues?.get(1) ?: return null
        val d = x.toDoubleOrNull() ?: m("([영일이삼사오한두])(?:쩜|점)([일이삼사오육칠팔구])(오)?", x)?.let { g ->
            (listOf('영', '일', '이', '삼', '사', '오').indexOf(g.groupValues[1][0]).takeIf { it >= 0 } ?: if (g.groupValues[1] == "한") 1 else 2) + DIG.indexOf(g.groupValues[2]) / 10.0 + (if (g.groupValues[3].isEmpty()) 0.0 else 0.05)
        } ?: (if (x == "반" || x == "절반") 0.5 else null) ?: num(x)?.toDouble() ?: return null
        val n = Math.round(d * 100).toInt()
        return st(VoiceOp.SPEED_SET, n = n).takeIf { n in 1..1600 && n != 100 } // 1배속은 보통 빠르기다
    }

    private fun lines(b: String, v: V): List<VoiceStep>? {
        if (v !in setOf(V.DOWN, V.UP, V.TURN, V.WIND, V.GO, V.DO, V.NONE, V.LESS)) return null
        val w = "(위로|위쪽으로|아래로|아래쪽으로|밑으로)?"
        val g = m("(?:화면|페이지|스크롤|글)?(?:을|를)?$w$N(줄|행|페이지|쪽|화면)$BIT$w(?:스크롤)?", b) ?: return null
        val way = listOf(g.groupValues[1], g.groupValues[4]).filter { it.isNotEmpty() }
        if (way.size > 1) return null
        val up = when { way.size == 1 -> way[0].startsWith("위"); v == V.UP -> true; v == V.DOWN -> false; else -> return null }
        val line = g.groupValues[3] == "줄" || g.groupValues[3] == "행"
        val n = num(g.groupValues[2])?.takeIf { it in (if (line) 1..100 else 2..20) } ?: return null // 한 쪽은 늘 하던 내리기다
        return st(if (line) VoiceOp.SCROLL_LINES else VoiceOp.SCROLL_PAGES, if (up) "up" else "down", n)
    }

    private fun zoom(b: String, v: V, seg: String): List<VoiceStep>? {
        if (v !in setOf(V.MORE, V.LESS, V.SET, V.CHANGE, V.DO, V.NONE, V.SHOW)) return null
        val g = m("(화면|페이지|글자|글씨|사이트|인터넷|창)?(?:을|를)?(크기|배율|비율|확대율|확대|축소|줌)*(?:을|를)?$N$PCT(?:까지|으로|로)?(확대|축소)?", b) ?: return null
        val (_, a, c, x, e) = g.groupValues
        if (a.isEmpty() && c.isEmpty() && e.isEmpty() || a == "창" && c.isEmpty() && e.isEmpty()) return null
        if (c.isEmpty() && e.isEmpty() && (seg.contains("낮") || seg.contains("높"))) return null // 밝기일 수 있다
        return num(x)?.takeIf { it in 10..500 && it != 100 }?.let { st(VoiceOp.ZOOM_SET, n = it) }
    }

    // ── 컴퓨터 사정 ──

    private const val ASKS = "(?:이|가|은|는|을|를|좀)?(?:지금|현재|좀)?(?:얼마(?:나)?(?:돼|써|쓰고있|쓰는중이|썼|남았|남아있|남|있|차지하|찼|차있)?|몇(?:퍼센트|기가|프로)?(?:이)?(?:남았|써|쓰고있|썼)?|뭐|어때|어느정도|확인|알려|보여|말해|읽어|체크해)(?:야|예요|에요|이야|지|어|어요|나|니|는데|해줘|해주세요|해봐|해|줘|줘요|주세요|줄래)?"
    private fun info(q: String): String? {
        if (q.length > 30) return null
        val on = "(?:지금|현재|내|이)?(?:$DEV)?(?:의|에)?"
        val sure = q.contains(VoiceIntent.rx("컴퓨터|노트북|피씨|사용|점유|용량|남은|남았|남았|상태|얼마나"))
        return when {
            hit("$on(?:씨피유|시피유|cpu|프로세서)(?:사용량|사용률|점유율|상태)?$ASKS", q) -> "cpu"
            sure && hit("$on(?:램|메모리)(?:사용량|사용률|점유율|용량|상태|남은거|남은용량)?$ASKS", q) -> "ram"
            sure && hit("$on(?:남은)?(?:디스크|하드디스크|하드|저장공간|저장용량|씨드라이브|c드라이브|에스에스디|ssd|용량|공간)(?:에)?(?:남은)?(?:공간|용량|사용량|상태)?$ASKS", q) && q.contains(VoiceIntent.rx("디스크|하드|저장|드라이브|에스에스디|ssd|남은|남았|$DEV")) -> "disk"
            hit("(?:이)?$DEV(?:를|가|은|는|이)?(?:켠지|켜진지|켜둔지|언제켰|언제켜졌|얼마나켜|몇시간켜|얼마나오래켜|몇시간째켜)[가-힣]{1,8}", q) -> "uptime"
            hit("$on(?:윈도우|운영체제|오에스|os)(?:버전|종류)(?:이|가|은|는)?$ASKS|$on(?:운영체제|오에스|os)(?:이|가|은|는)?(?:뭐야|알려줘|뭐예요)", q) -> "os"
            hit("$on(?:아이피|ip)(?:주소)?$ASKS", q) -> "ip"
            hit("(?:걸어둔|$DEV)?(?:종료|끄기|꺼지는)?(?:예약|타이머)(?:된거|한거|시간)?(?:이|은|을|를)?(?:확인|있어|있나|뭐야|언제야|얼마나남았어|몇분남았어|보여줘|알려줘)(?:요|해줘|해주세요|해)?|$DEV(?:이|가|은|는)?(?:언제|몇분뒤에|몇분후에|몇시에|얼마뒤에|얼마나있다가)꺼져요?|(?:$DEV)?(?:꺼지기|꺼질때|종료)까지(?:얼마나|몇분)남았(?:어|어요|지|나)", q) -> "timer"
            else -> null
        }
    }

    private val PAGES: List<Pair<String, String>> = listOf(
        "(?:윈도우)?정품인증" to "activation", "앱볼륨|앱별소리|앱별볼륨" to "apps-volume", "전원및절전|절전|절전모드|화면꺼지는시간" to "powersleep", "네트워크상태" to "network-status",
        "문제해결" to "troubleshoot", "이메일계정|메일계정" to "emailandaccounts", "내장치찾기|장치찾기" to "findmydevice", "휴대폰연결|휴대폰|모바일장치" to "mobile-devices", "비디오재생|동영상재생" to "videoplayback",
        "업데이트옵션|업데이트고급" to "windowsupdate-options", "검색" to "search", "검색권한" to "search-permissions", "회사계정|학교계정" to "workplace", "연락처권한" to "privacy-contacts", "알림권한" to "privacy-notifications",
        "내레이터|나레이터" to "easeofaccess-narrator", "게임바" to "gaming-gamebar", "장치사용" to "deviceusage", "지도앱연결|웹사이트용앱" to "appsforwebsites", "활동기록" to "privacy-activityhistory", "윈도우참가자|인사이더" to "windowsinsider",
    )
    private fun settings(b: String, v: V): List<VoiceStep>? {
        if (v !in SHOWS && v !in setOf(V.ENTER, V.GO)) return null
        val x = m("(?:$DEV)?(.+?)설정(?:창|화면|페이지)?(?:으로|로|을|를|에)?", b)?.groupValues?.get(1) ?: return null
        return PAGES.firstOrNull { hit("(?:${it.first})", x) }?.let { st(VoiceOp.SETTINGS, it.second) }
    }

    // ── 마우스 · 모니터 ──

    private const val MOUSE = "(?:마우스|마우스커서|마우스포인터|커서|포인터)(?:를|을|좀)*"
    private fun mouse(b: String, v: V): List<VoiceStep>? {
        if (!b.startsWith("마우스") && !b.startsWith("커서") && !b.startsWith("포인터")) return null
        val move = v in setOf(V.SEND, V.GO, V.PUT, V.DO, V.NONE, V.CHANGE, V.UP, V.DOWN, V.TURN)
        val cell = m("$MOUSE(?:화면)?가로${N}(?:열|칸|번|번째)?(?:에|이고)?세로${N}(?:행|칸|번|번째)?(?:으로|로|에)?", b)?.groupValues?.let { it[1] to it[2] } ?: m("$MOUSE${N}열${N}행(?:으로|로|에)?", b)?.groupValues?.let { it[1] to it[2] } ?: m("$MOUSE${N}행${N}열(?:으로|로|에)?", b)?.groupValues?.let { it[2] to it[1] }
            ?: if (hit("$MOUSE(?:화면)?(?:정|한)?(?:가운데|중앙|중간|간)(?:으로|로|에)", b)) "20" to "13" else null
        if (cell != null) {
            if (!move && v != V.PRESS) return null
            val c = num(cell.first)?.takeIf { it in 1..40 } ?: return null
            val r = num(cell.second)?.takeIf { it in 1..25 } ?: return null
            return st(VoiceOp.MOUSE_CELL, "$c,$r") + (if (v == V.PRESS) st(VoiceOp.MOUSE, "left") else emptyList())
        }
        if (!move) return null
        val amt = "(?:$N(?:픽셀|만큼|정도)*|(조금만|조금|살짝|약간)|(많이|한참|쭉|멀리))?"
        val g = m("$MOUSE(?:더)?$amt(?:더)?(왼쪽|오른쪽|위|위쪽|아래|아래쪽|밑)(으로|로)?(?:더)?$amt(?:더)?", b) ?: return null
        val x = g.groupValues
        val far = listOf(1, 6).filter { i -> (i..i + 2).any { x[it].isNotEmpty() } }
        if (far.size > 1 || x[5].isEmpty() && (far.isEmpty() || v == V.NONE && x[1].isEmpty())) return null // "마우스 오른쪽"은 오른쪽 클릭이다
        val n = far.firstOrNull()?.let { i -> if (x[i].isNotEmpty()) num(x[i]) ?: return null else if (x[i + 1].isNotEmpty()) 40 else 400 }
        val way = when (x[4][0]) { '왼' -> "left"; '오' -> "right"; '위' -> "up"; else -> "down" }
        return st(VoiceOp.MOUSE_MOVE, way, n).takeIf { n == null || n in 1..2000 }
    }

    private fun monitor(b: String, v: V, ctx: VoiceContext): List<VoiceStep>? {
        if (v !in setOf(V.SEND, V.PUT, V.DO, V.NONE, V.CHANGE, V.GO, V.FETCH, V.TURN, V.HIDE, V.OPEN)) return null
        val g = m("(.*?)(?:(?:(\\d|[일이삼사오육])번|(첫|두|세|네|\\d)번째)(?:모니터|화면|스크린)|모니터(\\d|[일이삼사오육])번)(?:으로|로|에|에다|에다가)", b) ?: return null
        val x = g.groupValues
        val n = when (val s = x[2] + x[3] + x[4]) { "첫" -> 1; else -> num(s) }?.takeIf { it in 1..9 } ?: return null
        val a = x[1].replace(VoiceIntent.rx("(?:을|를|좀)$"), "")
        if (hit("(?:이|지금|현재|맨앞|열린)?(?:창|화면|프로그램)?|이거", a)) return st(VoiceOp.WIN_MON, n = n).takeIf { a.isNotEmpty() || v == V.SEND }
        val name = VoiceWords.known(a)?.name ?: VoiceWords.known(a.removeSuffix("창"))?.name ?: ctx.windows.firstOrNull { VoiceWords.key(it).contains(VoiceWords.key(a.removeSuffix("창"))) }?.let { a.removeSuffix("창") } ?: return null
        return st(VoiceOp.WIN_MON, name, n)
    }

    // ── 단축키 ──

    private const val DESK = "(?:가상)?(?:데스크톱|데스크탑)"
    /** 이름으로 부르는 단축키: (말, 할 일, 단축키). */
    private val KEYS: List<Triple<String, Set<V>, String>> = listOf(
        Triple("알림(?:센터|창|목록)", SHOWS, "win+n"), Triple("빠른설정(?:창)?", SHOWS, "win+a"), Triple("클립보드(?:기록|목록|내역|창)?|복사한(?:거|것)(?:목록|기록|들)", SHOWS, "win+v"),
        Triple("(?:화면)?(?:부분|영역|일부|일부분|사각형)(?:만|을)?(?:화면)?(?:캡처|스크린샷)?", setOf(V.SHOOT), "shift+win+s"), Triple("(?:화면)?(?:부분|영역|일부|일부분|사각형)(?:만|을)?(?:화면)?(?:캡처|스크린샷)", SAY, "shift+win+s"),
        Triple("작업보기", SHOWS + SAY, "win+tab"), Triple("(?:열린|열려있는)창목록", SHOWS, "win+tab"), Triple("이모지(?:창|판|목록)?|이모티콘(?:창|판|목록)?", SHOWS, "win+period"), Triple("위젯(?:창)?", SHOWS, "win+w"),
        Triple("새(?:로운)?$DESK(?:을|를)?(?:하나)?", SHOWS + SAY + V.MAKE + V.ADD, "ctrl+win+d"), Triple("(?:다음|오른쪽|옆)$DESK(?:으로|로)?", GOES, "ctrl+win+right"), Triple("(?:이전|왼쪽|앞)$DESK(?:으로|로)?", GOES, "ctrl+win+left"),
        Triple("(?:이|현재|지금)?$DESK", setOf(V.CLOSE, V.ERASE), "ctrl+win+f4"), Triple("(?:상위|윗|위|부모)폴더(?:로)?|한단계위(?:폴더)?로", GOES + V.OPEN + V.UP, "alt+up"),
        Triple("(?:파일|폴더)이름", setOf(V.CHANGE), "f2"), Triple("(?:파일|폴더)?이름바꾸기", SAY, "f2"), Triple("돋보기(?:기능)?", setOf(V.OFF, V.CLOSE, V.END), "win+esc"),
        Triple("찾아바꾸기|찾아서바꾸기|찾기및바꾸기", SHOWS + SAY, "ctrl+h"), Triple("화면(?:복제|확장)(?:메뉴|창|목록)", SHOWS, "win+p"),
    )
    private fun named(b0: String, v: V): List<VoiceStep>? {
        val b = b0.replace(VoiceIntent.rx("(?<=.)(?:을|를)$"), "")
        return KEYS.firstOrNull { v in it.second && hit("(?:${it.first})", b) }?.let { st(VoiceOp.HOTKEY, it.third) }
    }

    private val MODS = linkedMapOf("컨트롤|ctrl|control" to "ctrl", "알트|alt" to "alt", "시프트|쉬프트|shift" to "shift", "윈도우|윈도|win" to "win")
    private val NAMES = linkedMapOf(
        "에이" to "a", "비" to "b", "디" to "d", "이" to "e", "에이치" to "h", "아이" to "i", "케이" to "k", "엘" to "l", "엠" to "m", "엔" to "n", "오" to "o", "피" to "p", "알" to "r", "에스" to "s", "유" to "u", "브이" to "v", "더블유" to "w", "더블류" to "w", "제트" to "z", "젯" to "z", "지" to "g",
        "탭" to "tab", "마침표" to "period", "점" to "period", "플러스" to "plus", "마이너스" to "minus", "이에스씨" to "esc", "이스케이프" to "esc", "esc" to "esc", "슬래시" to "slash", "슬래쉬" to "slash", "백스페이스" to "backspace", "딜리트" to "delete", "delete" to "delete",
        "왼쪽" to "left", "오른쪽" to "right", "위" to "up", "위쪽" to "up", "아래" to "down", "아래쪽" to "down", "홈" to "home", "엔드" to "end", "페이지업" to "pageup", "페이지다운" to "pagedown", "에프포" to "f4", "에프4" to "f4", "f4" to "f4",
    )
    /** 노트북이 받아 주는 것(voice_more.rs의 HOTKEYS)만. 값이 참이면 여러 번 눌러도 된다. */
    private val ALLOWED: Map<Set<String>, Pair<String, Boolean>> = (
        "win+a win+e win+g win+i win+k win+m win+n win+p win+s win+u win+v win+w win+z win+tab win+period win+plus* win+minus* win+esc shift+win+m shift+win+s ctrl+win+d ctrl+win+f4 ctrl+win+left* ctrl+win+right* " +
            "alt+up* ctrl+d ctrl+e ctrl+g ctrl+h ctrl+i ctrl+k ctrl+l ctrl+n ctrl+o ctrl+u ctrl+slash ctrl+backspace* ctrl+delete* ctrl+left* ctrl+right* ctrl+up* ctrl+down* ctrl+home ctrl+end ctrl+pageup* ctrl+pagedown* " +
            "shift+tab* shift+left* shift+right* shift+up* shift+down* shift+home shift+end shift+pageup* shift+pagedown* ctrl+shift+b ctrl+shift+o ctrl+shift+s ctrl+shift+z* ctrl+shift+left* ctrl+shift+right* ctrl+shift+home ctrl+shift+end"
        ).split(" ").associate { x -> x.removeSuffix("*").let { it.split("+").toSet() to (it to x.endsWith("*")) } }

    private fun hotkey(b0: String, v: V): List<VoiceStep>? {
        if (v !in PRESSES && v !in SAY && v != V.HIT) return null
        val c = m("(.+?)(\\d{1,2}|$NAT)번(?:만|더|연속|연속으로)?", b0)
        val n = c?.let { num(it.groupValues[2]) } ?: 1
        val b = (c?.groupValues?.get(1) ?: b0).replace(VoiceIntent.rx("(?:키|버튼|화살표|방향키)(?:를|을)?$"), "")
        m("(?:에프|f)(2|3|6|7|이|삼|육|칠|투|쓰리|식스|세븐)", b)?.let { g ->
            val k = when (g.groupValues[1]) { "2", "이", "투" -> "f2"; "3", "삼", "쓰리" -> "f3"; "6", "육", "식스" -> "f6"; else -> "f7" }
            return st(VoiceOp.HOTKEY, k, n.takeIf { it > 1 }).takeIf { n == 1 || n <= 20 && (k == "f3" || k == "f6") }
        }
        var x = b
        val mods = LinkedHashSet<String>()
        while (true) {
            val (r, w) = MODS.entries.firstNotNullOfOrNull { (p, w) -> VoiceIntent.rx("^(?:$p)(?:키)?(?:랑|하고|누르고|누른채로)?(?:플러스(?=.)|\\+)?").find(x)?.let { x.substring(it.range.last + 1) to w } } ?: break
            if (!mods.add(w) || r.isEmpty()) return null
            x = r
        }
        if (mods.isEmpty()) return null
        // "윈도우 위로"의 '로'
        val k = x.takeIf { it.length == 1 && it[0] in 'a'..'z' } ?: NAMES[x] ?: NAMES[x.removeSuffix("으로").removeSuffix("로")] ?: return null
        val (name, many) = ALLOWED[mods + k] ?: return null
        return st(VoiceOp.HOTKEY, name, n.takeIf { it > 1 }).takeIf { n == 1 || many && n <= 20 }
    }
}
