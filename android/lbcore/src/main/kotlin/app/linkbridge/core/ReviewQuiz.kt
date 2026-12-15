package app.linkbridge.core

import kotlin.random.Random

/**
 * 복습 퀴즈(31): 사용자가 정리한 글에서 규칙으로 빈칸 문제·OX 문제를 만들고, 틀린 문제는 다시 내며, 1·3·7일 뒤 복습 시기를 알려 준다. AI 없음.
 * 문제마다 근거 문장(글 속 원문)을 함께 보여 준다. 정답·해설은 항상 그 근거 문장에서만 만든다(OX의 거짓 문장은 "근거와 다르다"고 밝힌다).
 * 한계: 핵심어는 글 속 단어 빈도로 고르는 규칙이라 어색한 문제가 나올 수 있다 -> [신고]하면 그 문제를 빼고 근거를 보여 준다.
 */
object ReviewQuiz {
    const val MAX_NOTES = 8000
    const val MAX_Q = 20
    const val MAX_DECKS = 10
    val REVIEW_DAYS = listOf(1, 3, 7)
    const val MAX_REASK = 2

    enum class Kind { CLOZE, OX }

    /** [answer]: 빈칸은 정답 낱말, OX는 "O"/"X". [evidence]: 근거 문장. */
    data class Q(val id: Int, val kind: Kind, val prompt: String, val answer: String, val evidence: String)

    private val PARTICLES = listOf("에서는", "으로는", "에게는", "이라는", "으로", "에서", "에게", "까지", "부터", "보다", "처럼", "만큼", "이다", "입니다", "은", "는", "이", "가", "을", "를", "의", "에", "로", "와", "과", "도", "만", "이란", "란")
    private val STOP = setOf("그리고", "하지만", "그러나", "때문", "이것", "그것", "우리", "있다", "없다", "한다", "된다", "하는", "있는", "경우", "때문에", "위해", "대한", "통해", "그래서", "또는", "the", "and", "for", "that", "this", "with", "are", "was", "of", "to", "in", "is")

    /** 낱말 끝의 조사를 뗀다(2글자 이상 남을 때만). */
    fun stem(w: String): String {
        for (p in PARTICLES) if (w.length - p.length >= 2 && w.endsWith(p)) return w.dropLast(p.length)
        return w
    }

    fun sentences(notes: String): List<String> =
        notes.take(MAX_NOTES).split(Regex("(?<=[.!?。])\\s+|\\n+")).map { it.trim().trim('-', '•', '*', '·', ' ') }.filter { it.length in 12..160 }.distinct()

    private val TOKEN = Regex("[가-힣A-Za-z0-9]{2,}")

    /** 글 전체의 핵심어 점수(빈도 + 길이 + 숫자·영문 가산). */
    fun keywords(notes: String): Map<String, Int> {
        val freq = HashMap<String, Int>()
        for (m in TOKEN.findAll(notes.take(MAX_NOTES))) {
            val w = stem(m.value)
            if (w.length < 2 || w.lowercase() in STOP || w.all { it.isDigit() } && w.length < 2) continue
            freq[w] = (freq[w] ?: 0) + 1
        }
        return freq.mapValues { (w, f) -> f * 3 + minOf(w.length, 6) + (if (w.any { it.isDigit() }) 2 else 0) + (if (w.any { it in 'A'..'Z' }) 2 else 0) }
    }

    /**
     * 문제를 만든다. 같은 글·같은 [seed]면 같은 문제(시험·재현용). 문장마다 최대 한 문제, 홀수 번째는 빈칸·짝수 번째는 OX(가능하면).
     */
    fun generate(notes: String, count: Int, seed: Long = 1L): List<Q> {
        val kw = keywords(notes)
        if (kw.isEmpty()) return emptyList()
        val rnd = Random(seed)
        val out = ArrayList<Q>()
        val pool = kw.entries.sortedByDescending { it.value }.map { it.key }
        for (s in sentences(notes)) {
            if (out.size >= count.coerceIn(1, MAX_Q)) break
            // 이 문장 속 가장 점수 높은 핵심어(조사 붙은 원형 포함)
            val cand = TOKEN.findAll(s).map { it.value to stem(it.value) }.filter { (_, st) -> kw.containsKey(st) }.maxByOrNull { kw[it.second] ?: 0 } ?: continue
            val (raw, st) = cand
            if (kw[st] ?: 0 < 6) continue
            val wantOx = out.size % 2 == 1
            if (wantOx) {
                val other = pool.firstOrNull { it != st && !s.contains(it) && it.length >= 2 && rnd.nextBoolean() } ?: pool.firstOrNull { it != st && !s.contains(it) }
                val makeFalse = other != null && rnd.nextBoolean()
                if (makeFalse) {
                    out += Q(out.size + 1, Kind.OX, s.replaceFirst(st, other!!), "X", s)
                } else {
                    out += Q(out.size + 1, Kind.OX, s, "O", s)
                }
            } else {
                out += Q(out.size + 1, Kind.CLOZE, s.replaceFirst(st, "____"), st, s)
            }
            @Suppress("UNUSED_VARIABLE") val unused = raw
        }
        return out
    }

    /** 정답 판정. 빈칸은 조사·공백·대소문자를 무시, OX는 O/X·ㅇ/ㅌ·맞/틀·참/거짓. */
    fun check(q: Q, input: String): Boolean {
        val t = input.trim()
        return when (q.kind) {
            Kind.CLOZE -> stem(t.replace(" ", "")).equals(q.answer.replace(" ", ""), ignoreCase = true) || t.replace(" ", "").equals(q.answer, ignoreCase = true)
            Kind.OX -> when (t.lowercase()) {
                "o", "ㅇ", "맞", "맞다", "맞아", "참", "예", "네", "true" -> q.answer == "O"
                "x", "ㅌ", "틀", "틀리다", "틀려", "거짓", "아니오", "false" -> q.answer == "X"
                else -> false
            }
        }
    }

    /** 해설: 근거 문장을 그대로 보여 준다. */
    fun explain(q: Q, correct: Boolean): String = when (q.kind) {
        Kind.CLOZE -> (if (correct) "정답이에요. " else "정답은 '${q.answer}'예요. ") + "근거: ${q.evidence}"
        Kind.OX -> (if (q.answer == "O") "이 문장은 글에 그대로 있어요(O). " else "이 문장은 글의 내용과 달라요(X): 원래 문장은 → ") + "근거: ${q.evidence}"
    }

    /** 풀이 한 판. 틀린 문제는 줄 뒤에 다시 넣는다(문제당 최대 [MAX_REASK]번). */
    data class Session(val queue: List<Q>, val reasks: Map<Int, Int> = emptyMap(), val firstTryWrong: Set<Int> = emptySet(), val answered: Int = 0, val correctFirst: Int = 0) {
        val current: Q? get() = queue.firstOrNull()
        val done: Boolean get() = queue.isEmpty()
    }

    fun start(qs: List<Q>) = Session(qs)

    /** 현재 문제에 [input]으로 답한다. 새 상태와 정답 여부. */
    fun answer(s: Session, input: String): Pair<Session, Boolean> {
        val q = s.current ?: return s to false
        val ok = check(q, input)
        val rest = s.queue.drop(1)
        val first = q.id !in s.reasks && q.id !in s.firstTryWrong
        return if (ok) {
            s.copy(queue = rest, answered = s.answered + 1, correctFirst = s.correctFirst + if (first) 1 else 0) to true
        } else {
            val n = (s.reasks[q.id] ?: 0) + 1
            val again = if (n <= MAX_REASK) rest + q else rest
            s.copy(queue = again, reasks = s.reasks + (q.id to n), firstTryWrong = s.firstTryWrong + q.id, answered = s.answered + 1) to false
        }
    }

    /** 신고한 문제를 뺀다. */
    fun drop(s: Session, id: Int) = s.copy(queue = s.queue.filter { it.id != id })

    /** 저장한 묶음. [stage]는 끝낸 복습 횟수(0~3). */
    data class Deck(val id: Long, val name: String, val createdMs: Long, val stage: Int, val questions: List<Q>)

    /** 다음 복습 시각(지역 시각 ms). 3번 다 했으면 null. */
    fun dueAt(d: Deck): Long? = REVIEW_DAYS.getOrNull(d.stage)?.let { d.createdMs + it * 86_400_000L }

    fun isDue(d: Deck, nowMs: Long): Boolean = dueAt(d)?.let { nowMs >= it } == true

    fun markReviewed(d: Deck): Deck = d.copy(stage = (d.stage + 1).coerceAtMost(REVIEW_DAYS.size))

    fun addDeck(list: List<Deck>, d: Deck): List<Deck> = (listOf(d) + list).take(MAX_DECKS)

    fun encode(list: List<Deck>): String = Json.Arr(list.take(MAX_DECKS).map { d ->
        Json.Obj(linkedMapOf(
            "i" to Json.Num(d.id.toString()), "n" to Json.Str(d.name), "c" to Json.Num(d.createdMs.toString()), "s" to Json.Num(d.stage.toString()),
            "q" to Json.Arr(d.questions.map { q -> Json.Obj(linkedMapOf("i" to Json.Num(q.id.toString()), "k" to Json.Str(q.kind.name), "p" to Json.Str(q.prompt), "a" to Json.Str(q.answer), "e" to Json.Str(q.evidence))) }),
        ))
    }).toBytes().toString(Charsets.UTF_8)

    fun decode(t: String?): List<Deck> = runCatching {
        if (t.isNullOrEmpty()) return emptyList()
        (Json.parse(t.toByteArray()) as Json.Arr).items.mapNotNull { x ->
            val o = x as? Json.Obj ?: return@mapNotNull null
            fun num(k: String) = (o[k] as? Json.Num)?.text?.toDoubleOrNull()?.toLong()
            val qs = (o["q"] as? Json.Arr)?.items?.mapNotNull { y ->
                val q = y as? Json.Obj ?: return@mapNotNull null
                Q(
                    (q["i"] as? Json.Num)?.text?.toIntOrNull() ?: return@mapNotNull null,
                    runCatching { Kind.valueOf((q["k"] as? Json.Str)?.v ?: "") }.getOrNull() ?: return@mapNotNull null,
                    (q["p"] as? Json.Str)?.v ?: return@mapNotNull null, (q["a"] as? Json.Str)?.v ?: return@mapNotNull null, (q["e"] as? Json.Str)?.v ?: "",
                )
            }?.take(MAX_Q) ?: emptyList()
            Deck(num("i") ?: return@mapNotNull null, (o["n"] as? Json.Str)?.v?.take(30) ?: "", num("c") ?: 0, (num("s") ?: 0).toInt().coerceIn(0, REVIEW_DAYS.size), qs)
        }.take(MAX_DECKS)
    }.getOrDefault(emptyList())
}
