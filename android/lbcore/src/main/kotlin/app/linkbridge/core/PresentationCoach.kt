package app.linkbridge.core

import kotlin.math.abs

/**
 * 발표 코치(완성 라운드)의 순수 로직: 대본 문장 나누기·따라가기(음성 인식 부분 결과와 흐릿한 글자 겹침 비교), 슬라이드별 시간,
 * 연습 기록·비교·요약 내보내기. 음성 인식·진동·화면은 app 모듈이 맡고, 여기는 JVM 시험으로 확인한다.
 * 인식된 글은 메모리에서 비교만 하고 저장하지 않는다(저장하는 것은 시간·숫자 기록뿐).
 */
object ScriptText {
    /** 마침표·물음표·느낌표·줄바꿈에서 나눈다(너무 짧은 조각은 앞 문장에 붙인다). 최대 300문장. */
    fun sentences(script: String): List<String> {
        val raw = script.replace("\r", "").split(Regex("(?<=[.!?。…])\\s+|\\n+")).map { it.trim() }.filter { it.isNotEmpty() }
        val out = ArrayList<String>()
        for (s in raw) {
            if (out.isNotEmpty() && (norm(s).length < 6 || norm(out.last()).length < 6)) out[out.size - 1] = out.last() + " " + s else out += s
        }
        return out.take(300)
    }

    /** 글자와 숫자만, 소문자. 띄어쓰기·문장부호 차이를 없앤다(음성 인식은 띄어쓰기가 자주 달라진다). */
    fun norm(s: String): String = buildString { for (c in s) if (c.isLetterOrDigit()) append(c.lowercaseChar()) }

    internal fun bigrams(n: String): Set<String> = if (n.length < 2) emptySet() else (0 until n.length - 1).map { n.substring(it, it + 2) }.toSet()
}

/** 인식된 말을 따라 대본의 지금 문장을 가리킨다. 앞으로 가는 것은 쉽게, 뒤로 돌아가는 것은 아주 확실할 때만. */
class ScriptFollower(script: String) {
    val sentences: List<String> = ScriptText.sentences(script)
    private val norms = sentences.map { ScriptText.norm(it) }
    private val grams = norms.map { ScriptText.bigrams(it) }

    /** 지금 말하고 있다고 보는 문장(아직 아무것도 못 맞췄으면 -1). */
    var current = -1; private set
    /** 마지막 비교의 확신(0..1). */
    var confidence = 0.0; private set

    fun reset() { current = -1; confidence = 0.0 }

    /** 맞춘 문장 수(처음~현재까지 지나온 것). */
    val reached: Int get() = current + 1

    /** [spoken]은 지금까지 인식된 글(확정+부분). 문장 번호가 바뀌었으면 true. */
    fun onText(spoken: String): Boolean {
        if (sentences.isEmpty()) return false
        val s = ScriptText.norm(spoken)
        if (s.length < 4) return false
        val from = (current - 1).coerceAtLeast(0)
        val to = (current + 3).coerceAtMost(sentences.size - 1)
        var best = -1
        var bestScore = 0.0
        for (i in from..to) {
            val sc = score(s, i)
            if (sc > bestScore + 1e-9 || (abs(sc - bestScore) < 1e-9 && best >= 0 && i >= current && best < current)) { best = i; bestScore = sc }
        }
        val need = when {
            best < 0 -> return false
            best == current -> 0.0
            best < current -> 0.8 // 뒤로 가기는 아주 확실할 때만
            best == current + 1 || current < 0 -> 0.45
            else -> 0.6 // 건너뛰기
        }
        confidence = bestScore
        if (bestScore < 0.35 || bestScore < need || best == current) return false
        current = best
        return true
    }

    /** 말 끝 부분이 문장 i와 얼마나 맞는지(0..1): 문장 글자쌍이 들어 있는 비율과, 방금 한 말 끝이 그 문장에 속하는 정도. */
    private fun score(spoken: String, i: Int): Double {
        val g = grams[i]
        if (g.isEmpty()) return 0.0
        val tail = spoken.takeLast(norms[i].length + 10)
        val tg = ScriptText.bigrams(tail)
        if (tg.isEmpty()) return 0.0
        val recall = g.count { it in tg }.toDouble() / g.size
        val end = ScriptText.bigrams(spoken.takeLast(7))
        val endHit = if (end.isEmpty()) 0.0 else end.count { it in g }.toDouble() / end.size
        return recall * 0.6 + endHit * 0.4
    }
}

/** 슬라이드 넘김 표시(탭·볼륨 키)로 슬라이드별 시간을 잰다. 시각은 밀리초(단조 시계). */
class SlideTimes {
    private var startMs = -1L
    private val marks = ArrayList<Long>()
    val running: Boolean get() = startMs >= 0

    fun start(nowMs: Long) { startMs = nowMs; marks.clear() }

    /** 지금 슬라이드가 끝났다고 표시한다(0.4초 안의 연타는 한 번으로). 표시되면 true. */
    fun mark(nowMs: Long): Boolean {
        if (!running || nowMs < startMs) return false
        if ((marks.lastOrNull() ?: startMs).let { nowMs - it < 400 }) return false
        marks += nowMs
        return true
    }

    /** 지금 몇 번째 슬라이드인가(1부터). */
    val slide: Int get() = marks.size + 1

    /** 지금 슬라이드가 시작된 뒤 지난 시간. */
    fun currentSlideMs(nowMs: Long): Long = if (!running) 0 else nowMs - (marks.lastOrNull() ?: startMs)

    /** 끝낸다: 슬라이드별 시간(마지막 슬라이드 포함). 아무 표시도 안 했으면 전체 한 덩어리. */
    fun finish(nowMs: Long): List<Long> {
        if (!running) return emptyList()
        val all = marks + nowMs.coerceAtLeast(marks.lastOrNull() ?: startMs)
        var prev = startMs
        val out = all.map { val d = it - prev; prev = it; d }
        startMs = -1; marks.clear()
        return out
    }
}

data class Practice(
    val dateMs: Long, val totalMs: Long, val goalMs: Long, val slideMs: List<Long>, val words: Int, val fillers: Int,
    val sentencesReached: Int, val sentencesTotal: Int, val timingOnly: Boolean,
)

object PracticeHistory {
    const val MAX = 20

    fun add(list: List<Practice>, p: Practice): List<Practice> = (list + p).takeLast(MAX)

    fun encode(list: List<Practice>): String = list.joinToString("\n") { p ->
        listOf(p.dateMs, p.totalMs, p.goalMs, p.slideMs.joinToString(","), p.words, p.fillers, p.sentencesReached, p.sentencesTotal, if (p.timingOnly) 1 else 0).joinToString("|")
    }

    fun decode(s: String?): List<Practice> = s.orEmpty().lines().mapNotNull { line ->
        val f = line.split('|')
        if (f.size != 9) return@mapNotNull null
        runCatching {
            Practice(f[0].toLong(), f[1].toLong(), f[2].toLong(), f[3].split(',').filter { it.isNotEmpty() }.map { it.toLong() }, f[4].toInt(), f[5].toInt(), f[6].toInt(), f[7].toInt(), f[8] == "1")
        }.getOrNull()
    }.takeLast(MAX)

    fun fmt(ms: Long): String { val s = (ms / 1000).toInt(); return "%d분 %02d초".format(s / 60, s % 60) }

    /** 지난번과 비교한 줄들(전체 시간·목표·슬라이드별 차이가 큰 곳). */
    fun compare(prev: Practice?, cur: Practice): List<String> {
        prev ?: return emptyList()
        val out = ArrayList<String>()
        val dt = ((cur.totalMs - prev.totalMs) / 1000).toInt()
        out += if (dt == 0) "전체 시간은 지난번과 같아요." else "전체 시간은 지난번보다 ${abs(dt)}초 ${if (dt > 0) "길어졌어요" else "짧아졌어요"}."
        val n = minOf(prev.slideMs.size, cur.slideMs.size)
        if (n >= 2 && prev.slideMs.size == cur.slideMs.size) {
            val diffs = (0 until n).map { it to (cur.slideMs[it] - prev.slideMs[it]) }.sortedByDescending { abs(it.second) }.take(2).filter { abs(it.second) >= 5_000 }
            for ((i, d) in diffs) out += "${i + 1}번 슬라이드가 지난번보다 ${abs(d / 1000)}초 ${if (d > 0) "길었어요" else "짧았어요"}."
        } else if (prev.slideMs.size != cur.slideMs.size) out += "슬라이드 수가 달라(${prev.slideMs.size}장 → ${cur.slideMs.size}장) 슬라이드별 비교는 건너뛰었어요."
        if (!cur.timingOnly && !prev.timingOnly) {
            val df = cur.fillers - prev.fillers
            out += if (df == 0) "군더더기 횟수는 같아요." else "군더더기는 ${abs(df)}번 ${if (df > 0) "늘었어요" else "줄었어요"}."
        }
        return out
    }

    /** 기록 전체의 흐름 한 줄(최근 5번 평균 대비·가장 목표에 가까웠던 연습). */
    fun trend(list: List<Practice>): String? {
        if (list.size < 2) return null
        val withGoal = list.filter { it.goalMs > 0 }
        val best = withGoal.minByOrNull { abs(it.totalMs - it.goalMs) }
        val avg = list.takeLast(5).map { it.totalMs }.average().toLong()
        return "최근 ${minOf(5, list.size)}번 평균 ${fmt(avg)}" + (best?.let { ", 목표에 가장 가까웠던 연습은 ${fmt(it.totalMs)}(목표 ${fmt(it.goalMs)})" } ?: "")
    }

    /** 슬라이드 한 장에 쓴 시간 조언: 가장 긴 장·너무 짧은 장. */
    fun advice(p: Practice): List<String> {
        if (p.slideMs.size < 2) return emptyList()
        val avg = p.slideMs.average()
        val out = ArrayList<String>()
        val (i, longest) = p.slideMs.withIndex().maxByOrNull { it.value }!!
        if (longest > avg * 1.8) out += "${i + 1}번 슬라이드에 ${fmt(longest)}를 썼어요(평균의 ${(longest / avg * 10).toInt() / 10.0}배). 줄일 수 있는지 봐 주세요."
        val short = p.slideMs.withIndex().filter { it.value < avg * 0.3 }.map { it.index + 1 }
        if (short.isNotEmpty()) out += "${short.joinToString(", ")}번 슬라이드는 아주 짧게 지나갔어요."
        return out
    }

    /** 공유용 요약 글(대본 내용·인식된 글은 넣지 않는다). */
    fun export(p: Practice, history: List<Practice>): String = buildString {
        appendLine("발표 연습 요약")
        appendLine("걸린 시간: ${fmt(p.totalMs)}" + if (p.goalMs > 0) " (목표 ${fmt(p.goalMs)})" else "")
        if (p.slideMs.isNotEmpty()) {
            appendLine("슬라이드별 시간:")
            p.slideMs.forEachIndexed { i, ms -> appendLine("  ${i + 1}번  ${fmt(ms)}") }
        }
        if (!p.timingOnly) appendLine("말한 어절 ${p.words}개, 군더더기 ${p.fillers}번")
        if (p.sentencesTotal > 0) appendLine("대본 따라가기: ${p.sentencesReached}/${p.sentencesTotal} 문장")
        advice(p).forEach { appendLine("- $it") }
        compare(history.lastOrNull { it.dateMs != p.dateMs }, p).forEach { appendLine("- $it") }
        trend(history)?.let { appendLine(it) }
    }.trim()
}
