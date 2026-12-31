package app.linkbridge.core

import app.linkbridge.core.VoiceWords.Type

/** 우리말 조사 고르기. 숫자와 영어 글자는 읽는 소리로 본다. */
object Josa {
    private const val DIGIT_END = "영일이삼사오육칠팔구"

    /** 끝소리: 0=받침 없음, 8=ㄹ, 그 밖=다른 받침. */
    private fun coda(s: String): Int {
        val t = s.trimEnd().trimEnd('.', '!', '?', '\'', '"', '”', ')')
        val c = t.lastOrNull() ?: return 0
        if (c in '가'..'힣') return (c - '가') % 28
        if (c.isDigit()) {
            val zeros = t.takeLastWhile { it == '0' }.length
            val more = t.dropLast(zeros).lastOrNull()?.isDigit() == true
            // 10=십, 100=백, 1000=천, 10000=만, 억·조…
            if (zeros > 0 && more) return when { zeros < 8 -> 1; else -> 1 }
            return coda(DIGIT_END[c - '0'].toString())
        }
        if (c == '%' || c == '℃') return 0
        if (c.lowercaseChar() in 'a'..'z') {
            val w = t.takeLastWhile { it.lowercaseChar() in 'a'..'z' }.lowercase()
            return when { w.endsWith("le") || w.endsWith("l") || w == "r" -> 8; w.last() in "mn" || w.endsWith("ng") -> 4; w.length > 2 && w.last() in "kpt" -> 1; else -> 0 }
        }
        return 0
    }

    fun eul(s: String) = s + if (coda(s) == 0) "를" else "을"
    fun ro(s: String) = s + if (coda(s) == 0 || coda(s) == 8) "로" else "으로"
}

/**
 * 시킨 말에 곧바로 하는 짧은 대답. 됐다고 말하지 않고 하겠다고만 말한다(정말 됐는지는 노트북의 답이 온 뒤 화면의 ✓로 보인다).
 * 받아쓸 글과 긴 이름은 소리 내어 읽지 않는다. 다 읽어도 2초 남짓이 되게 [MAX]자로 묶는다.
 */
class VoiceReply {
    private var lightAt = NEVER

    /** 보일 말과 소리 낼 말. null 이면 조용히 한다. */
    fun of(steps: List<VoiceStep>, heard: String, now: Long): String? {
        if (steps.isEmpty()) return null
        if (steps.all(::light)) {
            val again = now - lightAt < QUIET_MS
            lightAt = now
            return if (again) null else "네."
        }
        // 물어본 것은 답이 오면 그 답을 말한다.
        if (steps.all { it.op == VoiceOp.INFO || it.op == VoiceOp.READ_SCREEN }) return null
        return sentence(steps, heard)
    }

    /**
     * [of]의 글 가운데 소리로 낼 것. 말하는 동안에는 듣지 못하므로 시킨 일에는 "네." 한마디만 하고(이어 시키면 조용히),
     * 끄기·닫기처럼 되돌리기 어려운 일만 끝까지 말한다.
     */
    fun spoken(steps: List<VoiceStep>, shown: String, now: Long): String? {
        if (steps.all(::light) || steps.any(VoiceIntent::heavy)) return shown
        val again = now - lightAt < QUIET_MS
        lightAt = now
        return if (again) null else "네."
    }

    companion object {
        /** 가벼운 일을 이어서 시키는 동안에는 말을 얹지 않는다. */
        const val QUIET_MS = 10_000L
        /** 띄어쓰기를 뺀 글자 수. */
        const val MAX = 24
        private const val NAME_MAX = 9
        private const val NEVER = Long.MIN_VALUE / 2

        const val CALLED = "네, 말씀하세요."
        const val NO_TALK = "아직 대화는 못 합니다."
        const val NO_ANSWER = "그건 아직 잘 모르겠습니다."
        /** 대화하는 머리가 제때 답하지 못했다. */
        const val SLOW = "지금은 대답을 만들지 못했습니다. 잠시 뒤에 다시 말씀해 주세요."
        /** 듣기를 켜야 대화한다. */
        const val TALK_OFF = "말로 조작을 켠 뒤에 말씀해 주세요."
        const val ALONE = "노트북 일은 따로 말씀해 주세요."
        const val CANNOT_DO = "그 일은 제가 할 수 없습니다."
        fun alarmSet(a: PhoneAlarm, now: java.time.LocalDateTime) = if (a.seconds > 0) "네, ${a.words(now)}에 울리게 맞췄습니다." else "네, ${a.words(now)} 알람을 맞췄습니다."
        const val ALARM_BEHIND = "앱이 앞에 있지 않아 알람을 아직 맞추지 못했습니다. 말로 조작 화면의 단추를 눌러 주세요."
        const val ALARM_NONE = "알람을 맞추지 못했습니다. 이 폰의 시계 앱이 받아 주지 않았습니다."
        const val NOT_HEARD = "알아듣지 못했습니다."
        const val CANNOT = "아직 못 하는 일입니다."

        /** 시키는 말 같은데 못 알아들었다: 못 한다고 하지 않고, 들은 말과 되는 말을 알려 준다. */
        fun notDone(heard: String) = "“${heard.trim()}”라고 들었는데, 명령으로 알아듣지 못해서 안 했습니다. “${VoiceCommandish.example(heard)}”처럼 다시 말씀해 주세요."
        const val STOPPING = "네, 멈추겠습니다."
        private const val SORRY = "하지 못했습니다."
        private const val IN_ORDER = "네, 차례대로 하겠습니다."

        private val LIGHT = setOf(VoiceOp.MARKS, VoiceOp.MARK, VoiceOp.SEEK, VoiceOp.SPEED_SET, VoiceOp.SCROLL_LINES, VoiceOp.SCROLL_PAGES, VoiceOp.ZOOM_SET, VoiceOp.MOUSE_MOVE, VoiceOp.MOUSE_CELL, VoiceOp.HOTKEY, VoiceOp.SCROLL, VoiceOp.TAB_NEXT, VoiceOp.TAB_PREV, VoiceOp.KEY, VoiceOp.ZOOM, VoiceOp.BACK, VoiceOp.FORWARD, VoiceOp.MOUSE, VoiceOp.WIN_NEXT, VoiceOp.SPEED, VoiceOp.MEDIA)
        fun light(s: VoiceStep) = s.op in LIGHT || (s.op == VoiceOp.VOL || s.op == VoiceOp.BRIGHT) && s.s != "set"

        fun size(t: String) = t.count { !it.isWhitespace() && it !in ".,?!" }

        /** 소리로 읽는 데 넉넉히 걸리는 시간. 이보다 길어지면 끊는다. */
        fun limitMs(t: String) = 1_500L + size(t) * 200L

        fun sentence(steps: List<VoiceStep>, heard: String = ""): String {
            val said = heard.replace(" ", "")
            val play = steps.size >= 2 && steps[0].op == VoiceOp.SEARCH_ON && steps[1] == VoiceStep(VoiceOp.CLICK_N, n = 1) && Regex("틀어|재생|들려|플레이").containsMatchIn(said)
            val parts = ArrayList<String>()
            for ((i, s) in steps.withIndex()) {
                if (play && i == 1) continue
                parts += if (play && i == 0) { val (site, x) = pair(s); if (short(x)) "${site}에서 ${Josa.eul(x)} 틀" else "${site}에서 찾아 틀" } else stem(s, said)
            }
            val t = "네, " + parts.joinToString(" ") { it + "고" }.dropLast(1) + "겠습니다."
            return if (parts.size > 2 || size(t) > MAX) (if (parts.size > 1) IN_ORDER else "네, " + plain(steps[0]) + "겠습니다.") else t
        }

        private fun short(x: String) = x.isNotBlank() && size(x) <= NAME_MAX
        private fun pair(s: VoiceStep) = (s.s ?: "").split("\n").let { it[0] to it.getOrElse(1) { "" } }
        private val NTH = listOf("", "첫", "두", "세", "네", "다섯", "여섯", "일곱", "여덟", "아홉", "열")
        private fun nth(n: Int?) = (NTH.getOrNull(n ?: 1)?.let { "$it 번째" } ?: "${n}번째")

        /** 이름이 길 때 이름 없이. */
        private fun plain(s: VoiceStep) = when (s.op) {
            VoiceOp.SEARCH, VoiceOp.SEARCH_ON -> "검색하"; VoiceOp.FIND -> "찾"; VoiceOp.CLICK -> "누르"; VoiceOp.WIN_GO, VoiceOp.TAB_GO -> "그 창으로 가"
            VoiceOp.WIN_CLOSE -> "그 창을 닫"; VoiceOp.OPEN, VoiceOp.URL -> "열"; else -> "그렇게 하"
        }

        /** "-고", "-겠습니다"를 그대로 붙일 수 있는 줄기. */
        private fun stem(s: VoiceStep, heard: String): String {
            val x = s.s ?: ""
            val many = s.n != null && s.n > 1
            fun win(verb: String, to: String = "") = (if (s.s == null) "창을" else if (short(x)) "$x 창을" else "그 창을") + to + " " + verb
            if (s.op in setOf(VoiceOp.OPEN, VoiceOp.SEARCH, VoiceOp.FIND, VoiceOp.CLICK, VoiceOp.WIN_GO, VoiceOp.TAB_GO) && !short(x)) return plain(s)
            return when (s.op) {
                VoiceOp.OPEN -> Josa.eul(if (VoiceWords.known(x)?.type == Type.SETTING && !x.contains("설정")) "$x 설정" else x) + " 열"
                VoiceOp.URL -> "그 주소를 열"
                VoiceOp.SEARCH -> Josa.eul(x) + " 검색하"
                VoiceOp.SEARCH_ON -> pair(s).let { (site, q) ->
                    val at = if ("에서" in heard) "${site}에서" else Josa.eul(site) + " 열고"
                    if (short(q)) "$at ${Josa.eul(q)} 검색하" else "${site}에서 검색하"
                }
                VoiceOp.TAB_NEW -> "새 탭을 열"
                VoiceOp.TAB_CLOSE -> if (many) "탭 ${s.n}개를 닫" else "탭을 닫"
                VoiceOp.TAB_REOPEN -> "닫은 탭을 다시 열"
                VoiceOp.TAB_NEXT -> "다음 탭으로 가"
                VoiceOp.TAB_PREV -> "이전 탭으로 가"
                VoiceOp.TAB_LAST -> "마지막 탭으로 가"
                VoiceOp.TAB_N -> "${nth(s.n)} 탭으로 가"
                VoiceOp.TAB_GO -> "$x 탭으로 가"
                VoiceOp.BACK -> "뒤로 가"
                VoiceOp.FORWARD -> "앞으로 가"
                VoiceOp.RELOAD -> "새로고침하"
                VoiceOp.FULLSCREEN -> "전체 화면을 바꾸"
                VoiceOp.FIND -> Josa.eul(x) + " 찾"
                VoiceOp.WIN_GO -> Josa.eul(x) + " 앞으로 가져오"
                VoiceOp.WIN_CLOSE -> win("닫")
                VoiceOp.WIN_MIN -> win("내리")
                VoiceOp.WIN_MAX -> win("키우")
                VoiceOp.WIN_LEFT -> win("보내", " 왼쪽으로")
                VoiceOp.WIN_RIGHT -> win("보내", " 오른쪽으로")
                VoiceOp.WIN_NEXT -> "다른 창으로 가"
                VoiceOp.READ_SCREEN -> "화면 글을 읽"
                VoiceOp.DESKTOP -> "바탕 화면으로 가"
                VoiceOp.WIN_OTHER_MON -> win("보내", " 다른 모니터로")
                VoiceOp.CLICK -> Josa.eul(x) + " 누르"
                VoiceOp.CLICK_N -> "${nth(s.n)} 것을 누르"
                VoiceOp.TYPE -> "받아 적"
                VoiceOp.KEY -> Josa.eul(VoiceIntent.label(VoiceStep(VoiceOp.KEY, x))) + " 누르"
                VoiceOp.EDIT -> when (x) { "copy" -> "복사하"; "paste" -> "붙여 넣"; "cut" -> "잘라 내"; "undo" -> "되돌리"; "redo" -> "다시 실행하"; "all" -> "전체를 선택하"; "save" -> "저장하"; "print" -> "인쇄하"; else -> "글자를 굵게 하" }
                VoiceOp.SCROLL -> when (x) { "up" -> "위로 올리"; "down" -> "아래로 내리"; "top" -> "맨 위로 가"; else -> "맨 아래로 가" }
                VoiceOp.ZOOM -> when (x) { "in" -> "화면을 키우"; "out" -> "화면을 줄이"; else -> "원래 크기로 맞추" }
                VoiceOp.MEDIA -> when (x) { "play" -> "재생하"; "pause" -> "영상을 멈추"; "next" -> "다음 곡으로 넘기"; "prev" -> "이전 곡으로 가"; "stop" -> "재생을 끝내"; "seekf" -> "앞으로 감"; "seekb" -> "뒤로 감"; else -> "재생을 바꾸" }
                VoiceOp.VOL -> when (x) { "up" -> "소리를 높이"; "down" -> "소리를 줄이"; "mute" -> "소리를 끄"; "unmute" -> "소리를 켜"; else -> "소리를 ${Josa.ro("${s.n}")} 맞추" }
                VoiceOp.BRIGHT -> when (x) { "up" -> "밝기를 높이"; "down" -> "밝기를 줄이"; else -> "밝기를 ${Josa.ro("${s.n}")} 맞추" }
                VoiceOp.LOCK -> "화면을 잠그"
                VoiceOp.SLEEP -> "노트북을 재우"
                VoiceOp.SCREENSHOT -> "화면을 찍"
                VoiceOp.MAGNIFY -> if (x == "on") "거기를 크게 보여 드리" else "확대를 끄"
                VoiceOp.SCROLL_AUTO -> if (x == "up") "천천히 올리" else "천천히 내리"
                VoiceOp.STUDY_SHOT -> "문제를 저장하"
                VoiceOp.SEND_FILE -> "보낼 파일을 확인하"
                VoiceOp.SHUTDOWN -> "10초 뒤 노트북을 끄"
                VoiceOp.RESTART -> "10초 뒤 다시 시작하"
                VoiceOp.MOUSE -> when (x) { "double" -> "더블 클릭하"; "right" -> "오른쪽 클릭을 하"; "middle" -> "가운데 클릭을 하"; else -> "클릭하" }
                VoiceOp.CAPTION -> when (x) { "on" -> "자막을 켜"; "off" -> "자막을 끄"; else -> "자막을 바꾸" }
                VoiceOp.SPEED -> when (x) { "up" -> "영상을 빠르게 하"; "down" -> "영상을 느리게 하"; else -> "보통 빠르기로 맞추" }
                VoiceOp.WIN_NEW -> "새 창을 열"
                VoiceOp.WIN_PRIVATE -> "비공개 창을 열"
                VoiceOp.TAB_CLOSE_ALL -> "탭을 모두 닫"
                VoiceOp.WIN_CLOSE_ALL -> "창을 모두 닫"
                VoiceOp.SLIDE -> if (x == "stop") "슬라이드쇼를 끝내" else "슬라이드쇼를 시작하"
                VoiceOp.INFO -> when (x) { "battery" -> "배터리를 보"; "time" -> "시간을 보"; "wifi" -> "와이파이를 보"; "window" -> "앞 창을 보"; else -> "알아보" }
                VoiceOp.TIMER -> VoiceIntent.span(s.n ?: 0) + " 뒤 " + when (x) { "restart" -> "다시 시작하"; "sleep" -> "노트북을 재우"; "lock" -> "화면을 잠그"; "screen" -> "화면을 끄"; else -> "노트북을 끄" }
                VoiceOp.TIMER_CANCEL -> "예약을 없애"
                VoiceOp.SCREEN_OFF -> "화면을 끄"
                VoiceOp.TRANSLATE -> "번역하"
                VoiceOp.SEEK -> VoiceIntent.secs(s.n ?: 0) + if (x == "back") " 뒤로 가" else " 앞으로 가"
                VoiceOp.SPEED_SET -> VoiceIntent.times(s.n ?: 0) + "배속으로 하"
                VoiceOp.SCROLL_LINES, VoiceOp.SCROLL_PAGES -> if (x == "up") "위로 올리" else "아래로 내리"
                VoiceOp.ZOOM_SET -> "크기를 ${Josa.ro("${s.n}%")} 맞추"
                VoiceOp.SETTINGS -> "설정을 열"
                VoiceOp.MOUSE_MOVE, VoiceOp.MOUSE_CELL -> "마우스를 옮기"
                VoiceOp.WIN_MON -> win("보내", " ${s.n}번 모니터로")
                VoiceOp.HOTKEY -> "단축키를 누르"
                VoiceOp.MARKS -> if (x == "hide") "번호를 지우" else "번호를 붙이"
                VoiceOp.MARK -> "${s.n}번을 누르"
                VoiceOp.CLICK_NEAR -> x.split("\n").let { (w, a) -> (if (short(a)) a else "그") + " ${VoiceIntent.WAY_LABEL[w]} 것을 누르" }
                VoiceOp.CLICK_COLOR -> "${VoiceIntent.COLOR_LABEL[x]} 버튼을 누르"
                VoiceOp.LOOK -> "단추 그림을 살펴보"
                VoiceOp.IMPORTANT -> if (x == "off") "중요 표시를 풀" else "중요하다고 기억하"
                VoiceOp.PRICE -> "다나와에서 최저가를 찾"
            }
        }

        private val NAMED = Regex("그 이름의 (사이트나 프로그램|창|탭)(?:을|를)")

        /** 안 된 까닭을 짧게. [step]은 안 된 단계(이름을 넣어 말하려고). */
        fun failure(msg: String?, step: VoiceStep?): String {
            val t = msg?.trim().orEmpty()
            if (t.isEmpty()) return SORRY
            val name = step?.s?.takeIf { step.op != VoiceOp.TYPE && '\n' !in it && short(it) }
            val first = formal(t).let { f -> if (name == null) f else NAMED.replace(f) { m -> if (m.groupValues[1].startsWith("사이트")) Josa.eul(name) else name + " " + Josa.eul(m.groupValues[1]) } }
            // 누를 것을 못 찾았으면 번호로 누르는 길을 알려 준다.
            val tip = if (step?.op in setOf(VoiceOp.CLICK, VoiceOp.CLICK_N, VoiceOp.CLICK_NEAR, VoiceOp.CLICK_COLOR) && "번호" !in t && Regex("찾지 못|못 찾|알 수 없|고를 목록이 없").containsMatchIn(t)) " “${VoiceMore.SHOW_NUMBERS}”라고 해 보세요." else ""
            return (if (size(first) > MAX + 4) SORRY else first) + tip
        }

        /** 노트북이 보낸 "-어요" 말의 첫 문장을 "-습니다"로. 모르는 꼴은 그대로 둔다. */
        fun formal(msg: String): String {
            val m = Regex("^.*?[.!?](?=\\s|$)").find(msg.replace('\n', ' ').trim())?.value ?: msg.trim()
            var t = m.trimEnd('.', '!', ' ')
            fun end(a: String, b: String): Boolean { if (!t.endsWith(a)) return false; t = t.dropLast(a.length) + b; return true }
            t = t.replace("못 찾았", "찾지 못했").replace("못 했", "하지 못했").replace("하지 못했했", "하지 못했")
            val done = end("이에요", "입니다") || end("예요", "입니다") || end("해요", "합니다") || end("돼요", "됩니다")
            if (!done && (t.endsWith("어요") || t.endsWith("아요")) && t.length > 2) {
                val c = t[t.length - 3]
                if (c in '가'..'힣' && (c - '가') % 28 !in setOf(0, 8)) t = t.dropLast(2) + "습니다"
            }
            return t + if (m.endsWith("?")) "" else "."
        }
    }
}

/**
 * 제 목소리를 시킨 말로 듣지 않기: 말하는 동안에는 마이크를 놓고, 그래도 끝자락이 들어오면 방금 한 말과 견주어 버린다.
 * 시키는 말꼴("열어 줘")은 버리지 않는다. 우리 대답은 늘 "-습니다/-세요"로 끝난다.
 */
class VoiceEcho {
    private var said = ""
    private var at = Long.MIN_VALUE / 2
    fun said(text: String, now: Long) { said = key(text); at = now }
    fun hears(text: String, now: Long): Boolean {
        val k = key(text)
        return k.isNotEmpty() && now - at in 0..WINDOW_MS && said.contains(k) && (k.endsWith("다") || k.endsWith("요") || k == "네")
    }
    private fun key(s: String) = s.filter { it.isLetterOrDigit() }.lowercase()
    companion object { const val WINDOW_MS = 4_000L }
}
