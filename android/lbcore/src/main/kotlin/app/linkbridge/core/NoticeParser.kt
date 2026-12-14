package app.linkbridge.core

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime

/**
 * 붙여넣은 공지 글에서 날짜·시간·준비물을 **규칙(정규식)** 으로 뽑아 일정 초안을 만든다(AI 없음, 네트워크 없음).
 * 초안은 화면에서 사용자가 고친 뒤 직접 확정해야 달력(안드로이드 일정 화면)으로 넘어간다. 애매한 것은 [Draft.notes]에 이유를 적고 [Draft.certain]을 false로 한다.
 * 알아보는 날짜: `2026-12-24`·`2026.12.24`·`2026년 12월 24일`, `12월 24일`, `12/24`, 오늘·내일·모레, `이번 주/다음 주 금요일`, 그냥 `금요일`(다음에 오는 그 요일).
 * 알아보는 시간: `오후 3시`·`3시 30분`·`3시 반`·`15:30`, 그리고 `14:00~15:30`·`2시부터 3시까지` 같은 범위.
 */
object NoticeParser {
    data class Draft(
        val title: String,
        val date: LocalDate,
        val start: LocalTime?,
        val end: LocalTime?,
        val items: List<String>,
        /** 날짜·시간을 글에서 분명히 읽었는가(연도 추정·오전/오후 추정·요일만 있는 경우는 false). */
        val certain: Boolean,
        val notes: List<String>,
        /** 어느 줄에서 뽑았는지(화면에 보여 줘 확인하게 한다). */
        val sourceLine: String,
    )

    private val DOW = mapOf("월" to DayOfWeek.MONDAY, "화" to DayOfWeek.TUESDAY, "수" to DayOfWeek.WEDNESDAY, "목" to DayOfWeek.THURSDAY, "금" to DayOfWeek.FRIDAY, "토" to DayOfWeek.SATURDAY, "일" to DayOfWeek.SUNDAY)

    private data class DateHit(val range: IntRange, val date: LocalDate, val certain: Boolean, val notes: List<String>)

    private val RE_YMD = Regex("(20\\d{2})\\s*[.\\-/년]\\s*(\\d{1,2})\\s*[.\\-/월]\\s*(\\d{1,2})\\s*일?")
    private val RE_MD_KO = Regex("(?<![\\d.])(\\d{1,2})\\s*월\\s*(\\d{1,2})\\s*일")
    private val RE_MD_SLASH = Regex("(?<![\\d./\\-])(\\d{1,2})\\s*/\\s*(\\d{1,2})(?![\\d/])")
    private val RE_REL = Regex("(오늘|내일|모레)")
    private val RE_WEEK = Regex("(이번\\s*주|다음\\s*주|담주|차주)\\s*([월화수목금토일])요일")
    private val RE_DOW = Regex("(?<![가-힣])([월화수목금토일])요일")

    private fun mk(y: Int, m: Int, d: Int): LocalDate? = runCatching { LocalDate.of(y, m, d) }.getOrNull()

    private fun yearless(m: Int, d: Int, today: LocalDate): Pair<LocalDate, List<String>>? {
        val thisYear = mk(today.year, m, d) ?: return null
        // 한 달 넘게 지난 날짜는 내년으로 본다(연도가 없으므로 추정이라고 알린다).
        return if (thisYear.isBefore(today.minusDays(30))) {
            (mk(today.year + 1, m, d) ?: return null) to listOf("연도가 없어 ${today.year + 1}년으로 추정했어요.")
        } else thisYear to listOf("연도가 없어 ${today.year}년으로 추정했어요.")
    }

    private fun findDates(line: String, today: LocalDate): List<DateHit> {
        val hits = mutableListOf<DateHit>()
        fun overlaps(r: IntRange) = hits.any { it.range.first <= r.last && r.first <= it.range.last }
        for (m in RE_YMD.findAll(line)) {
            val d = mk(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()) ?: continue
            hits += DateHit(m.range, d, true, emptyList())
        }
        for (m in RE_MD_KO.findAll(line)) {
            if (overlaps(m.range)) continue
            val (d, n) = yearless(m.groupValues[1].toInt(), m.groupValues[2].toInt(), today) ?: continue
            hits += DateHit(m.range, d, false, n)
        }
        for (m in RE_MD_SLASH.findAll(line)) {
            if (overlaps(m.range)) continue
            val (d, n) = yearless(m.groupValues[1].toInt(), m.groupValues[2].toInt(), today) ?: continue
            hits += DateHit(m.range, d, false, n + "'월/일'로 읽었어요. 맞는지 확인해 주세요.")
        }
        for (m in RE_WEEK.findAll(line)) {
            if (overlaps(m.range)) continue
            val target = DOW[m.groupValues[2]] ?: continue
            val monday = today.minusDays((today.dayOfWeek.value - 1).toLong())
            val base = if (m.groupValues[1].startsWith("이번")) monday else monday.plusWeeks(1)
            hits += DateHit(m.range, base.plusDays((target.value - 1).toLong()), true, emptyList())
        }
        for (m in RE_REL.findAll(line)) {
            if (overlaps(m.range)) continue
            val add = when (m.value) { "오늘" -> 0L; "내일" -> 1L; else -> 2L }
            hits += DateHit(m.range, today.plusDays(add), true, emptyList())
        }
        for (m in RE_DOW.findAll(line)) {
            if (overlaps(m.range)) continue
            val target = DOW[m.groupValues[1]] ?: continue
            var diff = (target.value - today.dayOfWeek.value + 7) % 7
            if (diff == 0) diff = 7
            hits += DateHit(m.range, today.plusDays(diff.toLong()), false, listOf("요일만 있어서 다음에 오는 ${m.groupValues[1]}요일로 읽었어요."))
        }
        return hits.sortedBy { it.range.first }
    }

    private data class TimeHit(val range: IntRange, val time: LocalTime, val certain: Boolean, val note: String?)

    private val RE_COLON = Regex("(?<![\\d:])([01]?\\d|2[0-3]):([0-5]\\d)(?![\\d:])")
    private val RE_SI = Regex("(오전|오후|저녁|밤|새벽|아침)?\\s*(\\d{1,2})\\s*시(?:\\s*(?:(\\d{1,2})\\s*분|(반)))?")

    private fun findTimes(line: String): List<TimeHit> {
        val hits = mutableListOf<TimeHit>()
        for (m in RE_COLON.findAll(line)) hits += TimeHit(m.range, LocalTime.of(m.groupValues[1].toInt(), m.groupValues[2].toInt()), true, null)
        for (m in RE_SI.findAll(line)) {
            if (hits.any { it.range.first <= m.range.last && m.range.first <= it.range.last }) continue
            var h = m.groupValues[2].toInt()
            if (h !in 0..24) continue
            val min = when { m.groupValues[4] == "반" -> 30; m.groupValues[3].isNotEmpty() -> m.groupValues[3].toInt(); else -> 0 }
            if (min > 59) continue
            val mer = m.groupValues[1]
            var certain = true
            var note: String? = null
            when {
                mer == "오후" || mer == "저녁" || mer == "밤" -> if (h < 12) h += 12
                mer == "오전" || mer == "새벽" || mer == "아침" -> if (h == 12) h = 0
                h in 1..6 -> { h += 12; certain = false; note = "오전/오후가 없어 오후 ${h - 12}시로 읽었어요." }
                h in 7..11 -> { certain = false; note = "오전/오후가 없어 오전 ${h}시로 읽었어요." }
            }
            if (h == 24) h = 0
            hits += TimeHit(m.range, LocalTime.of(h, min), certain, note)
        }
        return hits.sortedBy { it.range.first }
    }

    private val RE_ITEMS = Regex("(?:준비물|지참물|준비\\s*사항|가져올\\s*것|지참)\\s*[:：]?\\s*(.*)")

    private fun splitItems(s: String): List<String> =
        s.split(Regex("[,，、/·;；]|\\s및\\s|\\s그리고\\s")).map { it.trim().trim('.', '-', '•', '·', '*').trim() }.filter { it.isNotEmpty() && it.length <= 40 }.take(20)

    /** 글에서 준비물을 모은다: `준비물: A, B` 한 줄이거나 `준비물:` 다음 줄들의 목록(글머리 기호·번호). */
    fun parseItems(text: String): List<String> {
        val lines = text.lines()
        val out = mutableListOf<String>()
        var i = 0
        while (i < lines.size) {
            val m = RE_ITEMS.find(lines[i])
            if (m != null) {
                val rest = m.groupValues[1].trim()
                if (rest.isNotEmpty()) out += splitItems(rest)
                else {
                    var j = i + 1
                    while (j < lines.size && lines[j].isNotBlank() && Regex("^\\s*([-•·*]|\\d+[.)])\\s*.+").matches(lines[j])) {
                        out += splitItems(lines[j].trim().replace(Regex("^([-•·*]|\\d+[.)])\\s*"), ""))
                        j++
                    }
                }
            }
            i++
        }
        return out.distinct().take(30)
    }

    /** [text]에서 일정 초안을 만든다. 날짜가 있는 줄마다 하나(같은 날짜·같은 시간은 합친다). 최대 10개. */
    fun parse(text: String, today: LocalDate): List<Draft> {
        val items = parseItems(text)
        val lines = text.lines()
        val drafts = mutableListOf<Draft>()
        for ((idx, raw) in lines.withIndex()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            val dates = findDates(line, today)
            if (dates.isEmpty()) continue
            // 시간은 같은 줄에서 먼저 찾고, 없으면 바로 다음 줄에서 찾는다.
            var times = findTimes(line)
            if (times.isEmpty() && idx + 1 < lines.size && findDates(lines[idx + 1], today).isEmpty()) times = findTimes(lines[idx + 1])
            val d = dates.first()
            val notes = d.notes.toMutableList()
            var certain = d.certain
            var start: LocalTime? = null
            var end: LocalTime? = null
            if (times.isNotEmpty()) {
                start = times[0].time
                times[0].note?.let { notes += it }
                certain = certain && times[0].certain
                if (times.size >= 2 && times[1].time.isAfter(times[0].time)) {
                    end = times[1].time
                    times[1].note?.let { notes += it }
                    certain = certain && times[1].certain
                }
            }
            if (dates.size > 1) notes += "한 줄에 날짜가 여러 개예요. 첫 번째만 초안으로 만들었어요."
            val title = line.replace(Regex("\\s+"), " ").take(40)
            val key = Triple(d.date, start, end)
            if (drafts.any { Triple(it.date, it.start, it.end) == key }) continue
            drafts += Draft(title, d.date, start, end, items, certain, notes.distinct(), line.take(120))
            if (drafts.size >= 10) break
        }
        return drafts
    }
}
