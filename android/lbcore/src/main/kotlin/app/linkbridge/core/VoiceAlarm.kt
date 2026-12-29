package app.linkbridge.core

import java.time.LocalDateTime

/** 폰의 시계 앱에 맞출 것: [seconds]가 있으면 그만큼 뒤, 없으면 다음에 오는 [hour]시 [minute]분. */
data class PhoneAlarm(val hour: Int = 0, val minute: Int = 0, val seconds: Int = 0, val label: String = "") {
    /** "내일 오전 7시" · "1시간 30분 뒤". */
    fun words(now: LocalDateTime): String {
        if (seconds > 0) return listOf(seconds / 3600 to "시간", seconds / 60 % 60 to "분", seconds % 60 to "초").filter { it.first > 0 }.joinToString(" ") { "${it.first}${it.second}" } + " 뒤"
        val today = hour * 60 + minute > now.hour * 60 + now.minute
        return (if (today) "" else "내일 ") + (if (hour < 12) "오전 " else "오후 ") + (if (hour % 12 == 0) 12 else hour % 12) + "시" + if (minute > 0) " ${minute}분" else ""
    }
}

/**
 * 알람 말 읽기. 이름을 안 불러도 받으므로 말 전체가 "언제 + 알람 맞춰 줘"꼴일 때만 알람으로 본다.
 * 시계 앱은 '다음에 오는 그 시각'에만 맞추므로 하루가 넘는 것과 되풀이는 하지 않고 그렇게 말한다.
 */
object VoiceAlarm {
    sealed class Act {
        data class Set(val alarm: PhoneAlarm) : Act()
        /** [asks]=몇 시인지 묻는 말이라 다음 대답을 기다린다. */
        data class Say(val text: String, val asks: Boolean) : Act()
    }

    const val ASK = "몇 시로 맞춰 드릴까요?"
    const val FAR = "알람은 앞으로 하루 안의 시각에 한 번만 맞출 수 있습니다. $ASK"
    const val BAD = "시각을 알아듣지 못했습니다. $ASK"
    const val PAST = "그 시각은 이미 지났습니다. $ASK"
    const val OTHER = "맞춘 알람을 보거나 끄는 것은 시계 앱에서 해 주세요."
    const val OKAY = "네, 알겠습니다."
    private const val DAY = 86_400

    private const val DAYS = "오늘|내일|낼|모레|글피|다음주|매일|날마다|매주|평일|주말|[월화수목금토일]요일|\\d{1,2}일"
    private const val HOUR = "\\d{1,2}|열두|열한|열|한|두|세|네|다섯|여섯|일곱|여덟|아홉"
    private const val NUM = "\\d{1,3}|[일이삼사오육칠팔구십백]+|(?:열|스물|스무)?(?:한|두|세|네|다섯|여섯|일곱|여덟|아홉)|열|스무"
    /** 1=날 2=때 3=시 4=반 5=분 6·7=7:30 8=정오·자정 */
    private const val AT = "(?:($DAYS)(?:에|마다|날)?)?(?:$DAYS)?(오전|오후|아침|새벽|저녁|밤|낮|점심)?(?:에)?(?:($HOUR)시(?:(반)|(\\d{1,2}|[일이삼사오육칠팔구십]+)분)?|(\\d{1,2}):(\\d{2})(?:분)?|(정오|자정))(?:정각)?"
    /** 9=시간 10=반 11=분 12=초 */
    private const val LONG = "(?=[^뒤후]*(?:시간|분|초))(?:($NUM)시간(반)?)?(?:($NUM)분)?(?:($NUM)초)?"
    private const val AFTER = "(?:뒤|후|있다가?|이따가?|지나서?)(?:에)?"
    /** 1~8은 [AT], 9~12는 [LONG], 13="오늘"·"내일"만 말한 것. */
    private const val WHEN = "(?:$AT|$LONG$AFTER|($DAYS)(?:에|마다)?(?:아침|저녁|밤|새벽)?(?:에)?)"
    private const val ME = "(?:그럼|그러면|혹시|나를|나|날|저를|저|좀|꼭|하나|한번|다시|새로)*"
    private const val AT_END = "(?:에|으로|로|쯤에|쯤|정도에|정도|까지)?"
    private const val PLZ = "(?:줘|줘요|줘봐|주세요|주라|줄래|줄래요|줄수있어|줄수있어요|놔줘|놔|둬|둬줘)"
    private const val MAKE = "(?:(?:맞춰|맞추어|맞쳐|마춰|설정해|추가해|예약해|걸어|울려|잡아|넣어|해)$PLZ|맞춰|설정해|부탁해|부탁해요|부탁)"
    private const val ALARM = "(?:알람|모닝콜)(?:을|를|도|좀|하나|한번|꼭|다시)*"
    private fun rx(p: String) = Regex(p)

    private val CLEAR = listOf(rx("$ME$WHEN$AT_END$ME$ALARM$MAKE"), rx("$ME$WHEN$AT_END${ME}깨워$PLZ"))
    private val INSIDE = rx("$ME$ALARM$WHEN$AT_END$ME$MAKE")
    private val TELL = rx("$ME(?:$AT|$LONG$AFTER)$ME(?:알려|울려|불러)$PLZ")
    private val TIMER = listOf(rx("$ME(?:$AT|$LONG(?:짜리)?)타이머(?:를|좀|하나)*$MAKE"), rx("${ME}타이머(?:를|좀|하나)*(?:$AT|$LONG)$AT_END$MAKE"))
    private val NO_TIME = rx("$ME$ALARM$MAKE")
    /** 이름을 불렀을 때만: 끝맺지 않은 말과 무엇을 하라고 알려 달라는 말. */
    private val CALLED = listOf(rx("$ME$WHEN$AT_END$ME(?:알람|모닝콜|깨워)"), rx("$ME$WHEN$AT_END.{1,15}(?:라고|자고)(?:좀)?(?:알려|깨워|알람(?:을)?(?:맞춰|울려|해))$PLZ"))
    private val CALLED_BARE = rx("$ME(?:알람|모닝콜|깨워(?:$PLZ)?)")
    private val LABEL = rx("(?:시|분|반|에|뒤|후|정오|자정)\\s+(\\S.{0,20}?(?:라고|자고))\\s*(?:좀\\s*)?(?:알|깨)")
    private val CHANGE = rx("(?:맞춘|맞춰둔|맞춰놓은)?$ALARM(?:맞춘거|다|전부)*(?:꺼|취소해|지워|삭제해|없애|해제해)$PLZ|$ALARM(?:취소|삭제|해제)|(?:맞춘|맞춰둔)?(?:알람)(?:이|은)?(?:몇개야|몇시야|언제울려|뭐있어|목록(?:보여줘|알려줘)?|확인해$PLZ)")

    private const val SURE = "(?:응|어|웅|네|넵|예|그래요|그래|좋아요|좋아|오케이|오키|ok|콜|그럼|음)"
    private val YES = rx("$SURE*(?:$SURE|맞춰$PLZ|해$PLZ|부탁해요|부탁해|그렇게해$PLZ|그래$PLZ)")
    private val NO = rx("(?:음|어)?(?:아니야|아니요|아니|아뇨|아냐|됐어요|됐어|괜찮아요|괜찮아|싫어|필요없어요|필요없어|안해도돼요|안해도돼|나중에|하지마|맞추지마)+")
    private val TIME = rx("$SURE*$ME(?:$AT|$LONG(?:$AFTER)?)(?:에|으로|로|쯤|정도|이요|요|이야|야)*$ME(?:$ALARM)?(?:$MAKE|깨워(?:$PLZ)?)?")

    private fun squash(t: String) = t.lowercase().filter { !it.isWhitespace() && it !in ".,!?~…\"“”" }

    /** 알람을 맞춰 달라는 말인가. [called]=이름을 불렀다(덜 또렷한 말도 받는다). */
    fun order(text: String, now: LocalDateTime, called: Boolean = false): Act? {
        val q = squash(text)
        if (q.length > 40) return null
        if (CHANGE.matches(q)) return Act.Say(OTHER, false)
        for (r in CLEAR + INSIDE + TELL + TIMER) r.matchEntire(q)?.let { return read(it.groupValues, now, "") }
        if (NO_TIME.matches(q)) return Act.Say(ASK, true)
        if (!called) return null
        for (r in CALLED) r.matchEntire(q)?.let { return read(it.groupValues, now, LABEL.find(text)?.groupValues?.get(1).orEmpty()) }
        return if (CALLED_BARE.matches(q)) Act.Say(ASK, true) else null
    }

    /** "알람 맞춰 드릴까요?"·"몇 시로 맞춰 드릴까요?" 뒤의 대답. 다른 말이면 null. */
    fun answer(text: String, now: LocalDateTime): Act? {
        val q = squash(text)
        if (q.isEmpty() || q.length > 30) return null
        if (NO.matches(q)) return Act.Say(OKAY, false)
        TIME.matchEntire(q)?.let { return read(it.groupValues, now, "") }
        return if (YES.matches(q)) Act.Say(ASK, true) else null
    }

    private fun num(s: String) = if (s.isEmpty()) 0 else VoiceMore.num(s) ?: -1

    private fun read(g: List<String>, now: LocalDateTime, label: String): Act {
        fun x(i: Int) = g.getOrElse(i) { "" }
        val far = listOf(x(1), x(13)).any { it.isNotEmpty() && it !in NEAR }
        if (far) return Act.Say(FAR, true)
        if (x(13).isNotEmpty()) return Act.Say(ASK, true)
        if (x(9).isNotEmpty() || x(11).isNotEmpty() || x(12).isNotEmpty()) {
            val p = listOf(num(x(9)), num(x(11)), num(x(12)))
            if (p.any { it < 0 }) return Act.Say(BAD, true)
            val s = p[0] * 3600 + (if (x(10).isNotEmpty()) 1800 else 0) + p[1] * 60 + p[2]
            return if (s in 1 until DAY) Act.Set(PhoneAlarm(seconds = s, label = label)) else Act.Say(FAR, true)
        }
        return at(x(1), x(2), when { x(8) == "정오" -> 12; x(8) == "자정" -> 0; x(6).isNotEmpty() -> num(x(6)); else -> num(x(3)) }, if (x(4).isNotEmpty()) 30 else num(x(5).ifEmpty { x(7) }), x(8).isNotEmpty(), now, label)
    }
    private val NEAR = setOf("오늘", "내일", "낼")

    private fun at(day: String, part: String, hour: Int, m: Int, sure: Boolean, now: LocalDateTime, label: String): Act {
        if (hour !in 0..24 || m !in 0..59) return Act.Say(BAD, true)
        var h = hour
        var fixed = sure || h > 12 || h == 0
        if (!fixed && part.isNotEmpty()) {
            fixed = true
            h = when (part) {
                "오전", "아침", "새벽" -> h % 12
                "밤" -> if (h == 12 || h < 5) h % 12 else h + 12
                else -> h % 12 + 12
            }
        }
        h %= 24
        fun on(h: Int, plus: Long) = now.toLocalDate().plusDays(plus).atTime(h, m)
        fun next(h: Int) = on(h, 0).let { if (it > now) it else on(h, 1) }
        val am = h % 12; val pm = am + 12
        val t = when {
            fixed -> when (day) { "" -> next(h); "오늘" -> on(h, 0); else -> on(h, 1) }
            day == "오늘" -> on(am, 0).let { if (it > now) it else on(pm, 0) }
            day.isNotEmpty() -> on(if (h in 4..11) am else pm, 1)
            h in 4..11 -> next(am) // 깨울 때 말하는 7시는 아침이다
            else -> minOf(next(am), next(pm))
        }
        if (t <= now) return Act.Say(PAST, true)
        if (t > now.plusDays(1)) return Act.Say(FAR, true)
        return Act.Set(PhoneAlarm(t.hour, t.minute, label = label))
    }

    /** "유튜브 열고 7시에 알람 맞춰 줘"·"7시에 알람 맞추고 유튜브 열어 줘"를 알람과 나머지 말로 나눈다. 나머지가 무엇인지는 [rest]가 본다. */
    fun <T : Any> split(text: String, now: LocalDateTime, rest: (List<String>) -> T?): Pair<Act, T>? {
        val w = text.trim().split(Regex("\\s+"))
        if (w.size !in 3..14) return null
        for (k in 1 until w.size) {
            // 앞말에 있는 날("월요일 회의니까 7시에 …")을 잃으면 다른 날에 울린다.
            val day = Regex(DAYS).find(w.subList(0, k).joinToString(" "))?.value.orEmpty()
            val a = order(day + " " + w.subList(k, w.size).joinToString(" "), now) ?: continue
            return a to (rest(w.subList(0, k)) ?: continue)
        }
        for (k in w.size - 1 downTo 1) {
            val head = w.subList(0, k).joinToString(" ")
            val a = JOIN.replace(head) { (it.groupValues[1].ifEmpty { "맞춰" }) + " 줘" }.takeIf { it != head }?.let { order(it, now) } ?: continue
            return a to (rest(w.subList(k, w.size)) ?: continue)
        }
        return null
    }
    private val JOIN = Regex("(?:맞추고|(맞춰|깨워|설정해|해)\\s*주고)$")
}
