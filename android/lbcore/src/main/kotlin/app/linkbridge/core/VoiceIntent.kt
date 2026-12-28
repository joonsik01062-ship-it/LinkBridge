package app.linkbridge.core

import app.linkbridge.core.VoiceWords.Kind
import app.linkbridge.core.VoiceWords.Type
import app.linkbridge.core.VoiceWords.V
import java.util.concurrent.ConcurrentHashMap

/**
 * 해석에 도움이 되는 지금 상태(모두 선택). 모르면 비워 둔다.
 * [front]=맨 앞 프로그램 이름, [tabs]/[windows]=열린 탭·창 이름, [choices]=노트북이 방금 물어본 이름들,
 * [busy]=노트북이 일하는 중이거나 끄기가 예약됨("멈춰"가 취소가 된다),
 * [front]를 모르면 "닫아"처럼 무엇을 닫을지 정해야 하는 말은 하지 않고 되묻는 말을 보여 준다.
 * [last]="한 번 더"에 다시 할 단계들, [light]=끝까지 듣지 못한 말이라 되돌리기 어려운 일은 하지 않는다,
 * [playFirst]="유튜브에서 아이유 틀어 줘"에서 검색 결과의 첫 번째까지 누른다(노트북의 click_n 이 검색 결과를 셀 수 있을 때).
 */
data class VoiceContext(
    val front: String? = null,
    val tabs: List<String> = emptyList(),
    val windows: List<String> = emptyList(),
    val choices: List<String> = emptyList(),
    val busy: Boolean = false,
    val playFirst: Boolean = true,
    val last: List<VoiceStep> = emptyList(),
    val light: Boolean = false,
)

sealed class VoiceResult {
    /** 바로 실행할 단계들. [labels]는 단계마다 보여 줄 쉬운 말(같은 개수). */
    data class Do(val steps: List<VoiceStep>, val labels: List<String>, val heard: String) : VoiceResult()
    /** 시키는 말 같은데 못 알아들음. [suggestions]는 누르면 그대로 되는 명령(0~3개). */
    data class Unknown(val heard: String, val suggestions: List<String>, /** 알아들었지만 할 수 없는 까닭(그대로 보여 준다). */ val say: String? = null) : VoiceResult()
    /** 시키는 말이 아님(혼잣말, 영상 소리, 물음, "닫지 마"). 아무것도 안 한다. */
    data class Ignore(val heard: String) : VoiceResult()
    /** 하던 것과 예약된 끄기를 멈춘다. */
    data class Cancel(val heard: String) : VoiceResult()
    /** 듣기를 끈다. */
    data class StopListening(val heard: String) : VoiceResult()
}

/**
 * 말로 조작: 한국어 한마디 -> 단계 목록(docs/말로조작-설계.md의 op). 순수 함수, AI·인터넷 없음.
 *
 * 묻지 않고 바로 하므로 **말 전체가 맞아떨어질 때만** 실행한다. 남는 낱말이 있으면 짐작하지 않고 [VoiceResult.Unknown]이다.
 * 이어 말하기: 낱말 사이를 잘라 앞 조각이 "-고/-아서/-ㄴ 다음/그리고"로 끝나는 온전한 명령이고 뒤도 온전할 때만 나눈다.
 * 되돌리기 어려운 일([heavy])은 더 엄하다: 인식의 첫 후보일 때만, 부탁·시킴꼴일 때만 한다("종료하세요"·"끄자"·"끝내자"는 영상 소리나 혼잣말로 본다).
 * 그래서 "버스 타고 가는 길 검색"처럼 찾을 말 속의 '-고'는 나뉘지 않는다.
 */
object VoiceIntent {
    private const val MAX_WORDS = 40

    private val cache = ConcurrentHashMap<String, Regex>()
    private fun rx(p: String) = cache.getOrPut(p) { Regex(p) }
    private fun hit(p: String, s: String) = rx(p).matches(s)
    private fun has(p: String, s: String) = rx(p).containsMatchIn(s)

    // ── 들머리 ──

    fun parse(text: String, ctx: VoiceContext = VoiceContext()): VoiceResult = parse(listOf(text), ctx)

    /**
     * [alternatives]는 인식 후보(가장 그럴듯한 것부터). 앞에서부터 온전히 풀리는 첫 후보를 쓴다.
     * 첫 후보가 "닫지 마"나 물음이면 뒤 후보는 보지 않는다. 첫 후보의 이름이 모르는 이름이고 뒤 후보가 같은 일에 아는 이름이면 뒤 것을 쓴다.
     */
    fun parse(alternatives: List<String>, ctx: VoiceContext = VoiceContext()): VoiceResult {
        val alts = alternatives.map { it.trim() }.filter { it.isNotEmpty() }
        val first = alts.firstOrNull() ?: return VoiceResult.Ignore("")
        var weak: VoiceResult.Do? = null
        var miss: VoiceResult? = null
        for ((i, a) in alts.withIndex()) {
            val r = one(a, ctx)
            if (r is VoiceResult.Unknown || r is VoiceResult.Ignore) {
                if (i == 0 && r is VoiceResult.Ignore && refuses(a)) return r
                if (miss == null || miss is VoiceResult.Ignore && r is VoiceResult.Unknown && i == 0) miss = r
                continue
            }
            if (r is VoiceResult.Do && r.steps.any(::heavy)) {
                if (i == 0) return r
                continue // "문 닫아"의 둘째 후보 "창 닫아" 같은 것
            }
            if (r !is VoiceResult.Do) return if (weak != null) weak else r
            if (weak == null) {
                if (!unsure(r)) return r
                weak = r
            } else if (!unsure(r) && r.steps.map { it.op } == weak.steps.map { it.op }) return r
        }
        return weak ?: miss ?: VoiceResult.Ignore(first)
    }

    /** 모르는 이름이 들어 있는가. */
    private fun unsure(r: VoiceResult.Do) = r.steps.any { (it.op == VoiceOp.OPEN || it.op == VoiceOp.WIN_GO || it.op == VoiceOp.TAB_GO || it.op == VoiceOp.WIN_CLOSE) && it.s != null && VoiceWords.known(it.s) == null }

    private fun one(raw: String, ctx: VoiceContext): VoiceResult {
        val question = raw.trimEnd().endsWith("?")
        val words = clean(raw)
        if (words.isEmpty()) return VoiceResult.Ignore(raw)
        val q = words.joinToString("").lowercase()
        if (hit(STOP_LISTEN, q)) return VoiceResult.StopListening(raw)
        if (hit(CANCEL, q) || ctx.busy && hit(HALT, q)) return VoiceResult.Cancel(raw)
        pickChoice(q, ctx)?.let { return done(listOf(it), raw) }
        if (hit(AGAIN, q)) return if (ctx.last.isEmpty()) VoiceResult.Unknown(raw, emptyList(), "다시 할 일이 없어요. 시킬 말을 해 주세요.") else done(ctx.last, raw)
        if (!refuses(raw)) cannot(q)?.let { (what, tips) -> return VoiceResult.Unknown(raw, tips, "아직 못 하는 말이에요: $what") }
        val short = if (words.size <= MAX_WORDS) seq(words, 0, emptyList(), ctx, question) else null
        // "지금 가고 있어요 써 줘": 받아쓸 글의 첫머리는 군말처럼 보여도 떼지 않는다.
        val read = if (short?.first()?.op == VoiceOp.TYPE) clean(raw, whole = true).let { w -> if (w.size in words.size + 1..MAX_WORDS) seq(w, 0, emptyList(), ctx, question)?.takeIf { it.first().op == VoiceOp.TYPE } else null } ?: short else short
        val steps = read?.let { saveFirst(it) ?: return VoiceResult.Unknown(raw, listOf("저장하고 창 닫아"), "저장은 닫기 전에 해야 해요. “저장하고 창 닫아”라고 말해 주세요.") }
        if (steps != null && ctx.light && steps.any(::heavy)) return VoiceResult.Ignore(raw)
        // "노트북 끄고 …" 하다 말이 끊긴 것: 되돌리기 어려운 일은 끝맺은 말일 때만 한다.
        if (steps != null && steps.last().op in HEAVY && tail(q)?.second?.kind == Kind.LINK) return VoiceResult.Unknown(raw, suggest(words, q))
        if (steps != null && steps.size in 1..VoiceMessages.MAX_STEPS && steps.all { VoiceMessages.validStep(it) }) return done(steps, raw)
        if (steps != null && !refuses(raw)) return VoiceResult.Unknown(raw, suggest(words, q)) // 한 번에 할 수 있는 수를 넘었다
        if (refuses(raw)) return VoiceResult.Ignore(raw)
        if (closesWhat(q)) return VoiceResult.Unknown(raw, listOf("탭 닫아", "창 닫아"), "무엇을 닫을지 몰라서 안 했어요. “탭 닫아”나 “창 닫아”라고 말해 주세요.")
        if (!commandish(q, words)) return VoiceResult.Ignore(raw)
        return VoiceResult.Unknown(raw, suggest(words, q))
    }

    private fun done(all: List<VoiceStep>, raw: String): VoiceResult.Do {
        val steps = noBlankTab(all)
        return VoiceResult.Do(steps, steps.map { label(it) }, raw)
    }

    /**
     * "새 탭 열고 네이버 들어가": 노트북은 사이트·검색을 언제나 새 탭에 연다. 앞에서 새 탭을 따로 열면 빈 탭이 하나 남으므로 뺀다.
     * 메모장처럼 탭이 아닌 것을 여는 말이 뒤에 오면 그대로 둔다.
     */
    private fun noBlankTab(s: List<VoiceStep>): List<VoiceStep> = s.filterIndexed { i, x ->
        val next = s.getOrNull(i + 1)
        val ownTab = next != null && (next.op == VoiceOp.URL || next.op in SEARCHES || next.op == VoiceOp.OPEN && VoiceWords.known(next.s ?: "")?.type.let { it == null || it == Type.SITE })
        !(x.op == VoiceOp.TAB_NEW && (x.n ?: 1) == 1 && ownTab)
    }

    /** "메모장 닫고 저장": 닫은 뒤의 저장은 다른 창에 될 수 있어 저장을 먼저 한다. 순서를 바꿀 수 없으면 null. */
    private fun saveFirst(s: List<VoiceStep>): List<VoiceStep>? {
        val out = s.toMutableList()
        var i = 0
        while (i < out.size) {
            if (out[i] == VoiceStep(VoiceOp.EDIT, "save")) {
                val c = (i - 1 downTo 0).firstOrNull { out[it].op in OPENERS || out[it].op == VoiceOp.WIN_CLOSE || out[it].op == VoiceOp.TAB_CLOSE || out[it].op == VoiceOp.TAB_CLOSE_ALL }
                if (c != null && out[c].op !in OPENERS) {
                    if (c != i - 1 || out[c].op != VoiceOp.WIN_CLOSE) return null
                    val close = out[c]
                    out[c] = out[i]; out[i] = close
                    if (close.s != null) { out.add(c, VoiceStep(VoiceOp.WIN_GO, close.s)); i++ }
                }
            }
            i++
        }
        return out
    }

    private const val DOIT = "(?:좀)?(?:해|하기|눌러|시켜)?(?:줘|줘요|주세요|줄래|봐|봐줘)?"
    /** 말은 알아듣지만 노트북에 그런 일이 없는 것: 무엇인지와 대신 할 만한 말. 다른 일로 바꿔 하지 않는다. */
    private val CANNOT: List<Triple<Regex, String, List<String>>> = listOf(
        Triple(Regex("(?:이|지금)?(?:영상|동영상|유튜브|재생)?(?:을|를)?(?:에서)?(?:재생)?(?:속도|배속)?(?:를|을)?(?!(?:1|일|한|1\\.0)배속)(?:[0-9.]+|[영일이삼사오한두반]|[일이삼]쩜?점?[0-9이오칠]*)배속?(?:도)?(?:으로|로)?(?:재생|틀어|바꿔|맞춰|돌려|올려|높여|보여|설정)?$DOIT"), "배속을 숫자로 맞추기. “영상 빠르게”라고 하면 한 칸씩 빨라져요", listOf("영상 빠르게", "영상 느리게", "원래 속도로")),
        Triple(Regex("(?:이탭|지금탭|이거)?(?:빼고|말고)?(?:다른|나머지|다른모든)탭(?:들)?(?:을|를)?(?:모두|다|전부|싹|몽땅)?(?:닫아|닫기|꺼|종료해|종료|끝내)(?:줘|주세요|줄래|봐|버려)?"), "다른 탭만 닫기", listOf("탭 닫아", "다음 탭")),
        Triple(Regex("(?:(?:지금|열린|열려있는|켜진)*창(?:들)?(?:을|를)?(?:모두|다|전부|싹|싹다|몽땅)|(?:모든|전체)(?:창|프로그램|앱)(?:들)?(?:을|를)?(?:다|전부|모두)?|(?:프로그램|앱)(?:들)?(?:을|를)?(?:모두|다|전부|싹))(?:닫아|닫기|꺼|종료해|종료|끝내)(?:줘|주세요|줄래|봐|버려)?"), "창 모두 닫기(저장 안 한 것이 사라질 수 있어요)", listOf("창 닫아", "모든 창 최소화")),
    )
    private fun cannot(q: String): Pair<String, List<String>>? = CANNOT.firstOrNull { it.first.matches(q) }?.let { it.second to it.third }

    /** 닫으라는데 무엇인지 말하지 않았다(맨 앞에 무엇이 있는지도 모를 때 온다). */
    private fun closesWhat(q: String): Boolean {
        val (k, f) = tail(q) ?: return false
        return f.v == V.CLOSE && hit("(?:.+(?:고|서|다음|다음에|뒤에))?(?:이거|이것|여기)?(?:좀|를|을|바로|빨리)*", q.substring(0, k))
    }

    private const val AGAIN = "(?:방금거|방금한거|아까거|같은거|똑같이|그거|이거)?(?:를|을)?(?:한번더|한번만더|다시한번|다시한번더|또한번|한번더다시)(?:해|해줘|해주세요|해봐|해줄래|부탁해|만|요)?|(?:방금거|방금한거|아까거|같은거)(?:를|을)?(?:또|다시)(?:해|해줘|해주세요|해봐)|똑같이(?:또|다시)?(?:해|해줘|해주세요|해봐)|또해줘"

    private const val STOP_LISTEN =
        "(?:이제|음성|말로)?(?:말로(?:조작|하기)|음성(?:명령|인식|조작)|마이크|듣기|듣는거)(?:을|를|은|는)?(?:이제)?(?:그만|꺼|꺼줘|꺼주세요|끄기|꺼라|종료|종료해|종료해줘|끝|끝내|끝내줘|중지|중지해줘|멈춰|멈춰줘|그만해|그만해줘|그만하자|그만할래)" +
            "|(?:이제)?(?:그만들어|그만들어줘|그만듣기|그만들어도돼|듣지마|듣지마세요|듣지말아줘|그만좀들어)"
    private const val CANCEL =
        "(?:아니|아니야|아냐)?(?:취소|취소해|취소해줘|취소해주세요|취소할게|그만|그만해|그만해줘|그만하자|됐어|됐어요|중단|중단해|중단해줘|하던거멈춰|하던거멈춰줘|하던거그만|다취소|전부취소|스탑해)" +
            "|(?:종료|끄기|끄는거|재시작|다시시작|재부팅|시스템종료|컴퓨터종료|노트북종료|컴퓨터끄기|노트북끄기|방금거|방금한거|하던거|명령)(?:를|을)?취소(?:해|해줘|해주세요)?"
    private const val HALT = "(?:잠깐)?(?:멈춰|멈춰줘|멈춰라|멈추기|멈춰주세요|정지|정지해|정지해줘|중지|중지해|중지해줘|스톱|스탑)"

    // ── 다듬기 ──

    private val FILLER_HEAD = setOf("아", "어", "음", "흠", "자", "야", "저기", "저기요", "이제", "그럼", "그러면", "좀", "빨리", "얼른", "일단", "먼저", "우선", "바로", "혹시", "그냥", "네", "응", "그래", "오케이", "노트북에서", "컴퓨터에서", "노트북에", "컴퓨터에", "노트북으로", "컴퓨터로", "지금", "있잖아", "미안한데", "그리고", "그다음에", "그다음", "다음에는")
    /** 받아쓸 글에서도 떼는 부름말. */
    private val ADDRESS = setOf("노트북에서", "컴퓨터에서", "노트북에", "컴퓨터에", "노트북으로", "컴퓨터로")
    private val FILLER_TAIL = setOf("좀", "빨리", "얼른", "지금", "당장", "바로", "제발", "응", "요", "어", "알겠지", "알았지", "오케이", "그냥", "쫌")

    /** 자주 잘못 받아 적히는 꼴을 바로잡고, 문장부호를 떼고, 앞뒤 군말을 뗀 낱말들. */
    private fun clean(raw: String, whole: Boolean = false): List<String> {
        var t = raw.trim().replace(rx("[\"'“”‘’…~!?]+"), " ").replace(rx("[.,](?=\\s|$)"), " ")
        for ((a, b) in TYPO) t = t.replace(a, b)
        var w = t.split(rx("\\s+")).filter { it.isNotEmpty() }
        while (w.size > 1 && w[0] in (if (whole) ADDRESS else FILLER_HEAD) && !w[1].startsWith("감") && !(w[0] == "네" && has("^(?:번|개|칸|시)", w[1]))) w = w.drop(1)
        while (w.size > 1 && w.last() in FILLER_TAIL) w = w.dropLast(1)
        return w
    }

    private val TYPO: List<Pair<Regex, String>> = listOf(
        Regex("(?i)you ?tube") to "유튜브", Regex("유투브|유트브|유튜부|유튭(?!브)|유투부") to "유튜브", Regex("(^|\\s)(새 ?|다음 ?|이전 ?|옆 ?|앞 ?)?(텝|태브|탭브|테브)(?=\\s|$|을|를|으로)") to "$1$2탭",
        Regex("여러 ?(줘|주세요|줄래)") to "열어 $1", Regex("탭 ?(달아|다다|다아)(?=\\s|$)") to "탭 닫아", Regex("창 ?(달아|다다|다아)(?=\\s|$)") to "창 닫아",
        Regex("새로 ?고침|세로 ?고침|새로 ?고치기") to "새로고침", Regex("전채 ?화면|전체 ?하면") to "전체 화면", Regex("캡쳐|켑처|캡쳐") to "캡처", Regex("스크린 ?샷|스크린 ?샵") to "스크린샷",
        Regex("번째 ?(?:꺼|껄|걸|께)(?=\\s|$|를|로)") to "번째 거", Regex("(번|째) 꺼(?=\\s|$|를|로)") to "$1 거", Regex("볼륨|볼룸|보륨") to "볼륨", Regex("컨트럴|콘트롤") to "컨트롤", Regex("줘용|줘여") to "줘",
        Regex("검섹|검색 ?헤") to "검색해",
    )

    /** 띄어쓰기를 뺀 글자 [k]개까지의 원래 글. */
    private fun head(s: String, k: Int): String {
        var c = 0
        for (i in s.indices) { if (c == k) return s.substring(0, i).trim(); if (!s[i].isWhitespace()) c++ }
        return s.trim()
    }

    // ── 이어 말하기 ──

    private val CONJ = setOf("그리고", "그다음", "그다음에", "그런다음", "그런다음에", "그러고", "그러고나서", "그리고나서", "그담에", "이어서", "그다음엔", "그리고는", "또")
    private val NOT_LINK = Regex("^(싶|있|없|계시|말고|나니|난|보니|봤|왔|갔|했|나왔|줘|주세요|줄래|줄 |주고|주라|주시|주실|주겠|줬)")

    /** 낱말 [i]부터 끝까지를 단계로. 다 안 풀리면 null. */
    private fun seq(w: List<String>, i: Int, prev: List<VoiceStep>, ctx: VoiceContext, question: Boolean): List<VoiceStep>? {
        if (prev.size > VoiceMessages.MAX_STEPS) return null
        val rest = w.subList(i, w.size)
        val whole = rest.joinToString(" ")
        // "탭 닫아라고 써": 따옴표 친 말이 통째로 명령이면 나누지 않고 그대로 쓴다.
        val said = quoted(whole)
        if (said != null && prev.isEmpty()) {
            val inner = seq(clean(said), 0, emptyList(), ctx.copy(front = ctx.front ?: "메모장"), false)
            if (inner != null && inner.first().op !in OPENERS) return listOf(VoiceStep(VoiceOp.TYPE, said))
        }
        for (e in 1 until rest.size) {
            var end = e
            var next = i + e
            var linked = false
            // 접속하는 말은 어느 조각에도 넣지 않는다.
            for (len in 1..2) {
                if (next + len < w.size && w.subList(next, next + len).joinToString("") in CONJ) { next += len; linked = true; break }
            }
            if (w.subList(i, i + end).joinToString("") in CONJ) continue
            if (rest[end - 1] in CONJ) continue
            val seg = rest.subList(0, end)
            val sq = seg.joinToString("").lowercase()
            val form = tail(sq)
            val link = linked || form?.second?.kind == Kind.LINK
            val bare = !link && form != null && form.first > 0
            if (!link && !bare) { newTabThen(seg, w[next])?.let { n -> seq(w, next, prev + n, ctx, question)?.let { return it } }; continue }
            if (NOT_LINK.containsMatchIn(w[next])) continue
            val a = clause(seg.joinToString(" "), prev, ctx, false) ?: continue
            val b = seq(w, next, a, ctx, question) ?: continue
            val mine = a.drop(if (merged(prev, a)) prev.size - 1 else prev.size)
            val tail = b.drop(a.size - (if (b.size < a.size || b.subList(0, a.size) != a) 1 else 0))
            if (bare && !linked) {
                // "소리 줄여 전체 화면"처럼 잇는 말이 없으면 자유로운 글이 없을 때만, 또는 아는 것을 연 뒤에만 나눈다.
                val opened = mine.firstOrNull()?.let { it.op == VoiceOp.OPEN && VoiceWords.known(it.s ?: "") != null } == true
                if (!opened && (mine + tail).any { it.op in FREE }) continue
            }
            // "문 열고 나갔다라고 써": 모르는 것을 '열고'는 받아쓸 글로 본다.
            if (said != null && sq.endsWith("고") && mine.any { it.op == VoiceOp.OPEN && VoiceWords.known(it.s ?: "") == null }) continue
            return b
        }
        return clause(whole, prev, ctx, question)
    }

    /** 되돌리기 어려운 단계(끄기·다시 시작·재우기·잠그기·창 닫기·탭 모두 닫기). */
    fun heavy(s: VoiceStep): Boolean = s.op in HEAVY

    /**
     * 되돌리기 어려운 일을 정말 시키는 말인가. 영상·안내 방송의 말투("종료하세요", "종료합니다")와 "끄자·끝내자"는 아니다.
     * 이름을 대고 닫을 때는 "닫아·꺼·종료해"처럼 시켜야 하고, 그 이름이 아는 프로그램이거나 지금 열린 창이어야 한다("숙제 끝내", "경기 종료").
     */
    private fun orders(seg: String, s: List<VoiceStep>, ctx: VoiceContext, prev: List<VoiceStep>): Boolean {
        val q = seg.replace(" ", "").lowercase()
        if (has("(?<!주)세요$|시오$|니다$|자$|끝내[가-힣]*$", q)) return false
        if (q.endsWith("종료") && s.any { it.op == VoiceOp.WIN_CLOSE }) return false // "프로그램 종료"는 안내 글이나 방송에도 나온다
        if (has("(?:종료|닫기)$", q) && s.any { it.op == VoiceOp.TAB_CLOSE_ALL }) return false
        val x = s.firstOrNull { it.op == VoiceOp.WIN_CLOSE && it.s != null }?.s ?: return true
        val k = VoiceWords.key(x)
        return VoiceWords.known(x) != null || k.length >= 2 && ctx.windows.any { VoiceWords.key(it).contains(k) } || prev.any { it.s == x }
    }

    private val HEAVY = setOf(VoiceOp.SHUTDOWN, VoiceOp.RESTART, VoiceOp.SLEEP, VoiceOp.LOCK, VoiceOp.WIN_CLOSE, VoiceOp.TAB_CLOSE_ALL)
    private val OPENERS = setOf(VoiceOp.OPEN, VoiceOp.URL, VoiceOp.WIN_GO, VoiceOp.TAB_NEW, VoiceOp.TAB_GO, VoiceOp.CLICK, VoiceOp.CLICK_N, VoiceOp.WIN_NEW, VoiceOp.WIN_PRIVATE)
    private val FREE = setOf(VoiceOp.SEARCH, VoiceOp.SEARCH_ON, VoiceOp.TYPE, VoiceOp.FIND, VoiceOp.OPEN, VoiceOp.CLICK)

    /** "새 탭에 네이버 열어"의 앞부분. */
    private fun newTabThen(seg: List<String>, next: String): VoiceStep? =
        if (next.lowercase() !in VoiceWords.forms && !hit("(?:${VoiceWords.NATIVE_RE}|\\d+)(?:개|번)?|만들.*|추가.*", next) && hit("새(?:로운)?탭(?:에|에서|에다|에다가|으로)?", seg.joinToString(""))) VoiceStep(VoiceOp.TAB_NEW) else null

    /** 앞에서 연 곳과 검색이 한 단계로 합쳐졌는가. */
    private fun merged(prev: List<VoiceStep>, now: List<VoiceStep>) = prev.isNotEmpty() && (now.size < prev.size || now.subList(0, prev.size) != prev)

    /** [prev] 뒤에 조각 하나를 붙인 전체 단계. */
    private fun clause(seg: String, prev: List<VoiceStep>, ctx: VoiceContext, question: Boolean): List<VoiceStep>? {
        val s = Clause(seg, prev, ctx, question).read().also { if (it != null && it.any(::heavy) && !orders(seg, it, ctx, prev)) return null }
            ?: (if (" 좀 " in seg) Clause(seg.replace(" 좀 ", " "), prev, ctx, question).read() else null) ?: return null
        if (s.isEmpty()) return null
        val open = prev.lastOrNull()
        // 사이트를 열고 바로 검색 = 그 사이트의 검색 결과를 한 번에 연다.
        if (s[0].op == VoiceOp.SEARCH && open?.op == VoiceOp.OPEN) {
            val k = VoiceWords.known(open.s ?: "")
            if (k?.search == true) return prev.dropLast(1) + VoiceStep(VoiceOp.SEARCH_ON, k.name + "\n" + s[0].s) + s.drop(1)
        }
        // "유튜브 켜서 아이유 노래 틀어 줘": 같은 사이트를 두 번 열지 않는다.
        if (s[0].op == VoiceOp.SEARCH_ON && open?.op == VoiceOp.OPEN && s[0].s!!.substringBefore('\n') == open.s) return prev.dropLast(1) + s
        return prev + s
    }

    /** 끝에 붙은 가장 긴 동사 꼴: (앞에 남는 글자 수, 꼴). */
    private fun tail(q: String): Pair<Int, VoiceWords.Form>? {
        for (len in minOf(VoiceWords.maxForm, q.length) downTo 1) VoiceWords.forms[q.substring(q.length - len)]?.let {
            // "소리 다시 켜"의 '시켜'는 시키다가 아니다.
            if (!(q[q.length - len] == '시' && q.getOrNull(q.length - len - 1) == '다')) return (q.length - len) to it
        }
        return null
    }

    private const val WRITE_END = "(?:써|쓰|적|입력|타이핑|타자|쳐|치|받아)"

    /** "…라고 써 줘"의 …(원래 띄어쓰기 그대로). 아니면 null. */
    private fun quoted(seg: String): String? {
        val q = seg.replace(" ", "").lowercase()
        val (k, f) = tail(q) ?: (q.length to null)
        var body = if (f != null && f.v in setOf(V.WRITE, V.INPUT, V.HIT)) q.substring(0, k) else null
        if (body == null) {
            val b = if (f?.v == V.DO) q.substring(0, k) else q
            val m = rx("(?:입력|타이핑|타자|작성)$").find(b) ?: return null
            body = b.substring(0, m.range.first)
        }
        body = body.removeSuffix("좀")
        // "만나자고 써 줘", "좋다고 적어 줘"도 옮겨 적을 말이다.
        val m = rx("(?:이라고|라고|라구|이라구)$|(?<=[가-힣](?:자|다|냐))고$").find(body) ?: return null
        val at = body.length - m.value.length
        if (at == 0) return null
        val withI = m.value.startsWith("이")
        // "안녕이라고"는 안녕, "고양이라고"는 고양이, "오이라고"는 오이.
        val keepI = withI && (!batchim(body[at - 1]) || has("(?:고양|호랑|어린|원숭|지팡|떡볶|늙은|젊은|목걸|손잡|같|많|깊|높|길|넓)$", body.substring(0, at)))
        return head(seg, if (keepI) at + 1 else at).takeIf { it.isNotEmpty() }
    }

    private fun batchim(c: Char) = c in '가'..'힣' && (c - '가') % 28 != 0 || c in '0'..'9' && c in "013678"

    // ── 숫자 꼴 ──

    private val CNT = "(?:(\\d{1,2}|${VoiceWords.NATIVE_RE})(?:번|칸|개|회|장|글자|줄)|(${VoiceWords.SINO_RE})(?:칸|회))(?:만|씩|정도|만큼|더)*"
    private val ORD_IN = "(?:맨처음|맨앞|맨위|제일위|제일앞|가장위|처음|첫번째|첫번|첫째|첫|둘째|셋째|넷째|다섯째|(?:\\d{1,2}|${VoiceWords.NATIVE_RE}|[이삼사오육칠팔구십]{1,3})번째|(?:\\d{1,2}|일|삼|사|오|육|칠|팔|구|십)번)"

    /** "세 번째", "3번", "맨 앞" -> 숫자. 뜻이 둘인 "이번"은 숫자로 안 본다. */
    private fun ordinal(s: String): Int? = when {
        hit("맨처음|맨앞|맨위|제일위|제일앞|가장위|처음|첫번째|첫번|첫째|첫", s) -> 1
        s == "둘째" -> 2
        s == "셋째" -> 3
        s == "넷째" -> 4
        s == "다섯째" -> 5
        s.endsWith("번째") -> VoiceWords.number(s.removeSuffix("번째"))
        s.endsWith("번") -> s.removeSuffix("번").let { if (VoiceWords.native(it) != null) null else VoiceWords.number(it) } // "두 번"은 횟수다
        else -> null
    }?.takeIf { it in 1..20 }

    /** 앞이나 뒤에 붙은 횟수를 뗀다: (남은 글, 횟수). */
    private fun takeCount(b: String): Pair<String, Int>? {
        for (p in listOf("^(.*?)(?:$CNT)$", "^(?:$CNT)(?!째)(.*)$")) {
            val m = rx(p).matchEntire(b) ?: continue
            val g = m.groupValues.drop(1)
            val (rest, num) = if (p.startsWith("^(.*")) g[0] to (g[1] + g[2]) else g[2] to (g[0] + g[1])
            val n = VoiceWords.number(num)?.takeIf { it in 1..20 } ?: continue
            return rest to n
        }
        return null
    }

    // ── 조각 하나 ──

    private const val DET = "(?:이|그|저|현재|지금|보던|여기|이거|열린)?"
    private const val DEV = "(?:컴퓨터|노트북|피시|피씨|pc|시스템|윈도우|윈도우즈)"
    private const val OBJ = "(?:영상|동영상|비디오|음악|노래|곡|뮤직|미디어|트랙)"
    private const val VOLUME = "(?:소리|볼륨|음량|사운드)(?:크기)?"
    private const val LIGHT = "(?:화면|모니터|노트북)?(?:밝기|발기)"
    private const val PCT = "(?:퍼센트|프로|퍼|%)?"
    private val NUM = "(\\d{1,3}|${VoiceWords.NATIVE_RE}|${VoiceWords.SINO_RE})"
    private const val SMALL = "조금만|조금|살짝|약간|쪼금|쬐끔|아주조금|한칸"
    private const val BIG = "많이|확|훨씬|쭉|쭈욱|왕창|크게크게|한참"

    private fun st(op: VoiceOp, s: String? = null, n: Int? = null) = listOf(VoiceStep(op, s, n))

    private class Clause(val seg: String, val prev: List<VoiceStep>, val ctx: VoiceContext, val question: Boolean) {
        private val q = seg.replace(" ", "").lowercase()
        private val starts: Set<Int> = HashSet<Int>().also { set -> var c = 0; for (x in seg.split(" ")) { set += c; c += x.length } }

        fun read(): List<VoiceStep>? {
            if (q.isEmpty()) return null
            info(q)?.let { return it }
            loud(q)?.let { return it }
            val t = tail(q)
            // "유튜브 열어?"는 물음, "열어 줄래?"는 시킴.
            if (question && t?.second?.asks != true) return null
            typing(t)?.let { return it }
            if (quoted(seg) != null) return null
            if (hit(".*(?:더블|두번)클릭하세요", q)) return null // 영상 속 설명
            inNewWindow()?.let { return it }
            // "영상 천천히 틀어 줘"는 찾을 제목이 아니라 빠르기다.
            if (t?.second?.v == V.PLAY) extra(trim(q.substring(0, t.first)), V.PLAY)?.let { return it }
            searching(t)?.let { return it }
            inApp()?.let { return it }
            if (t != null) read(q.substring(0, t.first), t.second.v, t.first)?.let { return it }
            read(q, V.NONE, q.length)?.let { return it }
            // "내려 두 번"처럼 횟수가 맨 뒤에 온 말.
            val c = takeCount(q) ?: return null
            if (c.first.isEmpty() || q.startsWith(c.first).not()) return null
            val t2 = tail(c.first)
            t2?.let { closed(trim(c.first.substring(0, it.first)), it.second.v) }?.let { return times(it, c.second) }
            return closed(trim(c.first), V.NONE)?.let { times(it, c.second) }
        }

        /** [body]+동사. [at]은 동사 앞 글자 수. */
        private fun read(body: String, v: V, at: Int): List<VoiceStep>? {
            val b = if (v == V.WIND) body else trim(body) // "빨리 감기"의 빨리는 군말이 아니다
            for ((x, y, k) in shapes(b, v, at)) {
                val glued = k !in starts && y != V.NONE
                closed(x, y)?.let { return it }
                takeCount(x)?.let { (r, n) -> closed(trim(r), y)?.let { s -> times(s, n)?.let { return it } } }
                named(x, y, x.length, glued)?.let { return it }
            }
            return null
        }

        /** 그대로, 그리고 "크롬 실행 + 해"를 "크롬 + 실행하다"로 바꾼 꼴. 셋째는 동사가 시작하는 자리. */
        private fun shapes(b: String, v: V, at: Int): List<Triple<String, V, Int>> {
            val out = arrayListOf(Triple(b, v, at))
            if (v == V.DO || v == V.NONE) for ((n, nv) in VoiceWords.nounVerbs) {
                if (b.endsWith(n)) { val r = b.removeSuffix(n); out += Triple(trim(r), nv, r.length) }
            }
            return out
        }

        /** 뒤에 붙은 토씨와 군말을 뗀다. */
        private fun trim(b: String): String {
            var s = b
            while (true) {
                val m = rx("(?:좀|한번만|한번|그냥|빨리|얼른|바로|이제|당장|쫌)$").find(s)
                    ?: rx("(?:을|를|은|는)$").find(s)?.takeIf { s.length > 1 && batchim(s[it.range.first - 1]) == (it.value == "을" || it.value == "은") }
                    ?: return s
                if (m.range.first == 0 && m.value != "좀" && m.value != "빨리" && m.value != "한번") return s
                s = s.substring(0, m.range.first)
            }
        }

        private fun times(s: List<VoiceStep>, n: Int): List<VoiceStep>? {
            val one = s.singleOrNull() ?: return null
            if (n == 1 && one.n == null) return s
            if (one.n != null) return null
            if (one.op in NATIVE_N || one.op == VoiceOp.SCROLL && (one.s == "up" || one.s == "down") || one.op == VoiceOp.ZOOM && one.s != "reset") return listOf(one.copy(n = n))
            val again = one.op in setOf(VoiceOp.BACK, VoiceOp.FORWARD, VoiceOp.WIN_NEXT) || one.op == VoiceOp.SPEED && one.s != "reset" || one.op == VoiceOp.EDIT && one.s in setOf("undo", "redo", "paste") || one.op == VoiceOp.MEDIA && one.s in setOf("next", "prev", "seekf", "seekb")
            return if (again && n <= VoiceMessages.MAX_STEPS) List(n) { one } else null
        }

        // ── 받아쓰기 ──

        private fun typing(t: Pair<Int, VoiceWords.Form>?): List<VoiceStep>? {
            val said = quoted(seg)
            if (said != null) return place(said)?.takeIf { !hit("뭐|뭐가|어떻게|이거|그거|저거|다", (it.last().s ?: "").replace(" ", "")) }
            // '라고' 없이: "안녕하세요 입력해". '써'는 앞에서 무언가를 연 뒤에만.
            val f = t?.second
            var k = t?.first ?: q.length
            val sure: Boolean
            when (f?.v) {
                V.INPUT -> sure = true
                V.WRITE -> sure = false
                V.DO, null -> { val m = rx("(?:입력|타이핑)$").find(q.substring(0, k)) ?: return null; k = m.range.first; sure = true }
                else -> return null
            }
            if (k == 0 || k !in starts) return null
            val body = head(seg, k)
            // "안녕하세요 써 줘"처럼 말 한마디로 보이면 그대로 쓴다("모자 써 줘"는 아니다).
            val speech = f?.polite == true && has("(?:요|니다|니까|안녕|사랑해|미안해|고마워|축하해|할게|했어|었어|았어)$", body) && !has("(?:이거|그거|저거|제발|좀)$", body)
            if (!sure && !speech && prev.none { it.op in OPENERS } && place(body)?.let { it.size > 1 || it[0].op != VoiceOp.TYPE } != true) return null
            if (has("비밀번호|패스워드|여기|이거|그거|뭐|이름을|번호를", body)) return null
            val p = place(body) ?: return null
            val last = p.last().s ?: return null
            if (last.length > 1 && has("(?:을|를|에|에다|에다가)$", last) || last.length < 2) return null
            return p
        }

        /** "메모장에 안녕이라고"처럼 쓸 곳이 앞에 있으면 거기를 먼저 연다. */
        private fun place(text: String): List<VoiceStep>? {
            val w = text.split(" ")
            for (i in 1..minOf(3, w.size - 1)) {
                val h = w.take(i).joinToString("")
                val m = rx("^(.+?)(?:에|에다|에다가|에서)$").matchEntire(h) ?: continue
                val rest = w.drop(i).joinToString(" ")
                if (hit("(?:인터넷|브라우저|크롬|엣지)?주소(?:창|칸)", m.groupValues[1])) return address(rest)
                rx("(.+)(?:검색창|검색칸|검색란)").matchEntire(m.groupValues[1])?.let { g -> VoiceWords.known(g.groupValues[1])?.takeIf { it.search }?.let { return st(VoiceOp.SEARCH_ON, it.name + "\n" + query(rest)) } }
                if (hit("검색창|검색칸|입력창|채팅창", m.groupValues[1])) return st(VoiceOp.CLICK, m.groupValues[1]) + VoiceStep(VoiceOp.TYPE, rest)
                val k = VoiceWords.known(m.groupValues[1]) ?: continue
                if (k.type == Type.APP) return st(VoiceOp.OPEN, k.name) + VoiceStep(VoiceOp.TYPE, rest)
            }
            return st(VoiceOp.TYPE, text)
        }

        /** 주소창에 칠 것: 주소·아는 사이트는 열고, 아니면 검색(주소창에 치고 엔터를 누른 것과 같다). */
        private fun address(x: String): List<VoiceStep>? {
            val t = query(x)
            url(t)?.let { return st(VoiceOp.URL, it) }
            VoiceWords.known(t)?.let { if (it.type == Type.SITE) return st(VoiceOp.OPEN, it.name) }
            return if (queryOk(t, true)) st(VoiceOp.SEARCH, t) else null
        }

        // ── 검색 ──

        private fun searching(t: Pair<Int, VoiceWords.Form>?): List<VoiceStep>? {
            val f = t?.second
            var play = false
            var needSite = false
            val k = when (f?.v) {
                V.FIND -> { needSite = !f.polite && !f.asks && f.kind == Kind.END && prev.lastOrNull()?.let { it.op == VoiceOp.OPEN && VoiceWords.known(it.s ?: "")?.search == true } != true; t.first }
                V.PLAY, V.TELL, V.SHOW, V.HIT -> t.first
                else -> {
                    // "검색해서"의 검색, 말끝이 없는 "검색"
                    val b = if (f?.v == V.DO) q.substring(0, t.first) else q
                    val m = rx("(?:검색|서치|재생)$").find(b.removeSuffix("을").removeSuffix("좀")) ?: return null
                    if (m.value == "재생") play = true
                    m.range.first
                }
            }
            if (f?.v == V.PLAY) play = true
            var body = head(seg, k)
            if (body.isEmpty()) return null
            // "검색창에 고양이 쳐 줘", "주소창에 네이버 닷컴 쳐 줘"
            if (f?.v == V.HIT && hit("(?:.*)(?:검색창|검색칸|검색란|주소창|주소칸)(?:에|에다|에다가)", body.split(" ").take(3).let { w -> (1..w.size).map { w.take(it).joinToString("") }.firstOrNull { rx("(?:창|칸|란)(?:에|에다|에다가)$").containsMatchIn(it) } ?: "" })) return place(body)
            if (f?.v == V.SHOW) rx("^(.+?)에서 (.+)$").matchEntire(body)?.let { m ->
                val x = query(m.groupValues[2])
                val y = x.replace(" ", "")
                val k = VoiceWords.known(m.groupValues[1])
                if (k?.search == true && queryOk(x, true) && !hit("(?:$ORD_IN|다음|이전|이|그|저)?(?:거|것|$OBJ)?|.*(?:탭|창|화면|페이지|메뉴|목록|댓글|설명|설정)", y)) return st(VoiceOp.SEARCH_ON, k.name + "\n" + x)
            }
            if (f?.v == V.TELL || f?.v == V.SHOW) {
                return if (has("(?:날씨|환율|주가|뉴스|맛집|순위|뜻|가는 ?길|경기 ?결과|시세)$", body.trimEnd().removeSuffix("좀").trim()) && queryOk(body, false)) st(VoiceOp.SEARCH, query(body)) else null
            }
            // 이 페이지 안에서 찾기
            rx("^(?:이 ?|현재 ?)?(?:페이지|문서|본문|화면|글|여기)(?: ?안)?(?:에서|서) +(.+)$").matchEntire(body)?.let { m ->
                return if (play) null else query(m.groupValues[1]).takeIf { queryOk(it, true) }?.let { st(VoiceOp.FIND, it) }
            }
            site(body, loose = !play && f?.v != V.HIT && f?.v != V.FIND)?.let { (site, rest) ->
                if (play && hit("(?:$ORD_IN)(?:거|것|영상|동영상|노래|곡|결과)?(?:을|를)?", rest.replace(" ", ""))) return null
                if (play && hit("(?:다음|이전)?$OBJ(?:을|를)?|다시|계속|이어서", rest.replace(" ", ""))) return null
                val x = query(rest)
                if (!queryOk(x, true)) return null
                val more = if (play && ctx.playFirst) st(VoiceOp.CLICK_N, n = 1) else emptyList()
                return when {
                    site.search -> st(VoiceOp.SEARCH_ON, site.name + "\n" + x) + more
                    site.type == Type.SITE || site.type == Type.APP -> st(VoiceOp.OPEN, site.name) + VoiceStep(VoiceOp.SEARCH, x) + more
                    else -> null
                }
            }
            if (f?.v == V.HIT || needSite) return null
            if (play) {
                // "아이유 노래 틀어 줘": 영상·노래는 유튜브에서 찾는다. 아는 이름("유튜브 틀어")이나 "노래 틀어"는 여기서 다루지 않는다.
                val x = query(body)
                if (hit("(?:음악|노래)(?:소리)?(?:좀|더|조금)*(?:크게|작게)", x.replace(" ", ""))) return null // 소리를 키우라는 말
                if (VoiceWords.known(x) != null || !has("(?:노래|음악|영상|뮤비|뮤직비디오)$", x) && (f?.v != V.PLAY || !nameOk(x))) return null
                if (hit("(?:이|그|저|다음|이전|다른|아무|지난|첫|$ORD_IN)?(?:거|)$OBJ|(?:다시|계속|이어서)", x.replace(" ", "")) || !queryOk(x, false)) return null
                return st(VoiceOp.SEARCH_ON, "유튜브\n$x") + (if (ctx.playFirst) st(VoiceOp.CLICK_N, n = 1) else emptyList())
            }
            if (f?.v == V.FIND && has("폰|지갑|열쇠|사람|엄마|아빠|답을?$|방법을?$", body)) return null
            body = query(body)
            return if (queryOk(body, false)) st(VoiceOp.SEARCH, body) else null
        }

        /** 앞머리의 사이트: "유튜브에서 …". 토씨 없는 "네이버 날씨"는 [loose]이고 큰 세 곳일 때만. */
        private fun site(body: String, loose: Boolean): Pair<VoiceWords.Known, String>? {
            val w = body.split(" ")
            for (i in minOf(3, w.size - 1) downTo 1) {
                val h = w.take(i).joinToString("").lowercase()
                val rest = w.drop(i).joinToString(" ")
                val m = rx("^(.+?)(?:에서|에다가|에다|에|으로|로|서)$").matchEntire(h)
                if (m != null) VoiceWords.known(m.groupValues[1])?.let { return it to rest }
                if (loose) VoiceWords.known(h)?.let { if (it.name == "구글" || it.name == "네이버" || it.name == "유튜브") return it to rest }
            }
            // "아이유 유튜브에서 틀어 줘"
            for (i in 1..minOf(2, w.size - 1)) {
                val m = rx("^(.+?)에서$").matchEntire(w.takeLast(i).joinToString("").lowercase()) ?: continue
                VoiceWords.known(m.groupValues[1])?.let { return it to w.dropLast(i).joinToString(" ") }
            }
            return null
        }

        private fun query(s: String): String {
            var x = s.trim()
            while (true) {
                val y = x.removeSuffix(" 좀").removeSuffix(" 한번").removeSuffix(" 다시").removeSuffix(" 빨리").trim()
                if (y == x) break
                x = y
            }
            rx("^(.+?)(?:이라고|라고|에 ?대해서?|에 ?관해서?)$").matchEntire(x)?.let { x = it.groupValues[1].trim() }
            if (x.length > 2) {
                val c = x[x.length - 2]
                if (x.endsWith("을") && batchim(c) || x.endsWith("를") && c in '가'..'힣' && !batchim(c)) x = x.dropLast(1)
            }
            return x.trim()
        }

        private fun queryOk(x: String, sited: Boolean): Boolean {
            val k = x.replace(" ", "")
            if (k.isEmpty() || x.length > 60 || x.split(" ").size > 10) return false
            if (hit("(?:뭐|뭘|뭐를|무엇|무엇을|왜|어디|어디서|언제|누구|어떻게|이거|이걸|그거|그걸|저거|이것|그것|이걸로|그걸로|다시|좀|안|못|또|빨리|같이|직접|한번|더|계속|네가|내가|바로|먼저|자동|음성)+", k)) return false
            if (has("지 ?말고|지 ?마(?: |$)|지 ?않", x)) return false
            return sited || !has("^(?:제가|내가|나는|난|저는|전|우리가|우리는|네가|니가|걔가|얘가|여러분|사람들이|어제|아까|그래서|근데|그런데|왜냐|만약|일단|누가)(?: |$)", x)
        }

        // ── "크롬에서 …" ──

        private fun inApp(): List<VoiceStep>? {
            val w = seg.split(" ")
            for (i in 1..minOf(3, w.size - 1)) {
                val m = rx("^(.+?)(?:창|앱)?(?:에서|에다가|에다|에)$").matchEntire(w.take(i).joinToString("").lowercase()) ?: continue
                val k = VoiceWords.known(m.groupValues[1]) ?: continue
                if (k.type != Type.APP && k.type != Type.SITE) return null
                val rest = Clause(w.drop(i).joinToString(" "), prev + VoiceStep(VoiceOp.OPEN, k.name), ctx, question).read() ?: return null
                val op = rest.first().op
                // "네이버에서 메일 열어" = 네이버 메일, "네이버에서 증권 열어" = 네이버를 열고 '증권' 누르기
                if (k.type == Type.SITE && op == VoiceOp.OPEN) rest[0].s?.let { x ->
                    VoiceWords.known(k.name + x)?.let { return st(VoiceOp.OPEN, it.name) + rest.drop(1) }
                    if (VoiceWords.known(x) == null) return st(VoiceOp.OPEN, k.name) + VoiceStep(VoiceOp.CLICK, x) + rest.drop(1)
                }
                if (op == VoiceOp.WIN_CLOSE || op == VoiceOp.SHUTDOWN || op == VoiceOp.RESTART) return null
                val first = when {
                    op == VoiceOp.OPEN || op == VoiceOp.URL || op == VoiceOp.TAB_NEW || op == VoiceOp.EDIT && rest[0].s == "paste" -> VoiceOp.OPEN
                    k.type == Type.SITE -> VoiceOp.TAB_GO
                    else -> VoiceOp.WIN_GO
                }
                return listOf(VoiceStep(first, k.name)) + rest
            }
            return null
        }

        // ── 정해진 말 ──

        private fun info(x: String): List<VoiceStep>? {
            val say = "(?:확인|확인해|확인해줘|알려|알려줘|알려주세요|말해줘|보여줘|체크해줘|궁금해|알려줄래)?"
            return when {
                hit("$DEV?(?:의)?(?:배터리|밧데리|빳데리)(?:가|이|는|은)?(?:지금|현재)?(?:얼마나|얼마|몇(?:퍼센트|프로|퍼|%)|상태|잔량)(?:가|이|는|은)?(?:나)?(?:돼|되|남았어|남았어요|남았나|남았지|남았는지|남아있어|있어|야|이야|이에요|예요|어때|어떻게돼)?$say", x) ||
                    hit("$DEV?(?:배터리|밧데리|빳데리)(?:를|을)?(?:확인|확인해|확인해줘|체크해줘|알려줘|말해줘|남았어)", x) -> st(VoiceOp.INFO, "battery")
                hit("(?:지금|현재)?(?:시간|시각)?(?:이|은)?(?:지금)?몇시(?:야|에요|예요|지|인지|나됐어|됐어|인가|니)?$say", x) || hit("(?:지금|현재)?(?:시간|시각)(?:을|좀)?(?:알려줘|말해줘|알려주세요|확인|확인해줘)", x) -> st(VoiceOp.INFO, "time")
                hit("(?:지금|현재)?(?:무슨|어떤|어느)?(?:와이파이|wifi)(?:가|이|는|은|에)?(?:지금)?(?:이름|상태|연결상태|뭐|어디|무슨|연결|연결은)(?:가|이|을|를)?(?:뭐)?(?:야|이야|에요|예요|됐어|됐나|됐는지|돼있어|되어있어|돼있나|어때|연결됐어|연결돼있어)?$say", x) ||
                    hit("(?:지금)?(?:무슨|어떤|어느)와이파이(?:야|에연결됐어|에연결돼있어|쓰고있어)?", x) || hit("(?:와이파이|wifi)(?:확인해줘|확인|됐어|돼|연결됐어)", x) -> st(VoiceOp.INFO, "wifi")
                hit("(?:지금|현재)?(?:무슨|어떤|뭔)(?:창|프로그램|앱)(?:이|을)?(?:야|이야|떠있어|열려있어|켜져있어|쓰고있어|이지)?$say", x) || hit("(?:지금|현재)?(?:맨)?(?:앞에)?뭐가?(?:떠있어|열려있어|켜져있어|띄워져있어)", x) || hit("(?:현재|지금)?창(?:이름|제목)(?:이뭐야|을|이)?$say", x) -> st(VoiceOp.INFO, "window")
                else -> null
            }
        }

        /** "소리 너무 커": 줄여 달라는 말이다. */
        private fun loud(x: String): List<VoiceStep>? {
            val m = rx("$VOLUME(?:가|이)?(?:너무|좀|왜이렇게|많이|진짜|너무너무)+(?:(커|커요|크다|크네|큰데|큰거같아|시끄러워|시끄러워요|시끄럽다)|작아|작아요|작다|작네|작은데|작은거같아)").matchEntire(x) ?: return null
            if (hit("$VOLUME(?:가|이).*", x)) return null // "소리가 너무 커"는 혼잣말로 본다
            return st(VoiceOp.VOL, if (m.groupValues[1].isNotEmpty()) "down" else "up")
        }

        private fun shortcut(b: String): List<VoiceStep>? {
            val m = rx("(?:컨트롤|ctrl|control)(?:플러스|\\+|키)?(시프트|쉬프트|shift)?(?:플러스|\\+)?(.+?)(?:키)?").matchEntire(b)
            if (m != null) {
                val shift = m.groupValues[1].isNotEmpty()
                return when (m.groupValues[2]) {
                    "씨", "시", "c" -> st(VoiceOp.EDIT, "copy").takeIf { !shift }
                    "브이", "v" -> st(VoiceOp.EDIT, "paste")
                    "엑스", "x" -> st(VoiceOp.EDIT, "cut")
                    "제트", "지", "z", "젯" -> st(VoiceOp.EDIT, if (shift) "redo" else "undo")
                    "와이", "y" -> st(VoiceOp.EDIT, "redo")
                    "에이", "a" -> st(VoiceOp.EDIT, "all")
                    "에스", "s" -> st(VoiceOp.EDIT, "save")
                    "피", "p" -> st(VoiceOp.EDIT, "print")
                    "비", "b" -> st(VoiceOp.EDIT, "bold")
                    "티", "t" -> st(if (shift) VoiceOp.TAB_REOPEN else VoiceOp.TAB_NEW)
                    "더블유", "더블류", "w" -> st(VoiceOp.TAB_CLOSE).takeIf { !shift }
                    "알", "r" -> st(VoiceOp.RELOAD)
                    "탭", "tab" -> st(if (shift) VoiceOp.TAB_PREV else VoiceOp.TAB_NEXT)
                    else -> null
                }
            }
            return when (b) {
                "알트탭", "alttab", "alt탭" -> st(VoiceOp.WIN_NEXT)
                "알트에프포", "알트f4", "altf4" -> st(VoiceOp.WIN_CLOSE)
                "윈도우디", "윈도우d", "윈도우키디" -> st(VoiceOp.DESKTOP)
                "윈도우엘", "윈도우l" -> st(VoiceOp.LOCK)
                "에프십일", "f11", "에프11", "에프일일" -> st(VoiceOp.FULLSCREEN)
                "에프오", "f5", "에프5", "에프파이브" -> st(VoiceOp.RELOAD)
                "프린트스크린" -> st(VoiceOp.SCREENSHOT)
                else -> null
            }
        }

        private fun key(b0: String): String? = when (b0.removeSuffix("버튼").removeSuffix("키")) {
            "엔터", "앤터", "enter", "엔터를", "줄바꿈" -> "enter"
            "이에스씨", "이에스시", "esc", "이스케이프", "에스케이프", "이엔씨" -> "esc"
            "스페이스", "스페이스바", "space", "띄어쓰기" -> "space"
            "백스페이스", "빽스페이스", "backspace" -> "backspace"
            "딜리트", "델리트", "delete", "딜리트키" -> "delete"
            "위쪽화살표", "위화살표", "위방향", "위쪽방향", "위쪽", "윗", "위로가는" -> "up"
            "아래쪽화살표", "아래화살표", "아래방향", "아래쪽방향", "아래쪽" -> "down"
            "왼쪽화살표", "왼쪽방향" -> "left"
            "오른쪽화살표", "오른쪽방향" -> "right"
            "홈" -> if (b0.endsWith("키")) "home" else null
            "엔드" -> if (b0.endsWith("키")) "end" else null
            "탭" -> if (b0.endsWith("키")) "tab" else null
            "왼쪽" -> if (b0.endsWith("키")) "left" else null
            "오른쪽" -> if (b0.endsWith("키")) "right" else null
            else -> null
        }?.takeIf { it != "up" && it != "down" || b0.endsWith("키") || b0.contains("화살표") }

        /** 맨 앞이 브라우저인가(앞에서 사이트나 탭을 열었으면 그렇다). 모르면 null: 브라우저를 통째로 닫지 않게. */
        private fun browser(): Boolean? {
            for (p in prev.asReversed()) when (p.op) {
                VoiceOp.OPEN -> return VoiceWords.known(p.s ?: "")?.let { it.type == Type.SITE || it.name in BROWSERS } == true
                VoiceOp.WIN_GO -> return VoiceWords.known(p.s ?: "")?.name in BROWSERS
                VoiceOp.SEARCH_ON, VoiceOp.SEARCH, VoiceOp.URL, VoiceOp.TAB_NEW, VoiceOp.TAB_GO, VoiceOp.TAB_N, VoiceOp.TAB_NEXT, VoiceOp.TAB_PREV, VoiceOp.TAB_LAST, VoiceOp.TAB_REOPEN, VoiceOp.WIN_NEW, VoiceOp.WIN_PRIVATE -> return true
                else -> {}
            }
            return ctx.front?.let { isBrowser(it) }
        }

        private val move = setOf(V.NONE, V.DO, V.GO, V.CHANGE, V.SHOW, V.OPEN, V.TURN, V.BRING, V.ENTER, V.ON, V.PRESS, V.PICK, V.FETCH, V.RETURN)
        private val doing = setOf(V.NONE, V.DO)

        /** 토씨를 뗀 [b]와 동사 [v]가 정해진 말이면 그 단계. */
        private fun closed(b: String, v: V): List<VoiceStep>? =
            extra(b, v) ?: tabs(b, v) ?: sound(b, v) ?: media(b, v) ?: windows(b, v) ?: page(b, v) ?: edits(b, v) ?: power(b, v) ?: picks(b, v)

        /** 마우스 단추·자막·영상 빠르기·새 창·탭 모두 닫기·슬라이드쇼. */
        private fun extra(b: String, v: V): List<VoiceStep>? {
            // 마우스: 지금 마우스가 있는 자리를 누른다. 이름이 붙으면("로그인 클릭") 글자를 찾아 누르는 쪽이다.
            val at = "(?:(?:마우스|여기|여기서|이거|지금위치|이자리)(?:로|를|을|에서)?)?"
            val press = v == V.PRESS
            val click = v in doing
            fun btn(side: String) = click && hit("$at(?:$side)(?:마우스)?(?:버튼|키)?(?:을|를)?클릭(?:한번)?", b) || press && hit("(?:마우스)?(?:$side)(?:마우스)?버튼(?:을|를)?(?:한번)?", b)
            // "오른쪽 버튼을 클릭하세요"는 영상 속 설명이다. "클릭해 주세요"만 시키는 말로 본다.
            val told = q.endsWith("세요") && !q.endsWith("주세요")
            if (!told) when {
                click && hit("$at(?:더블|따블|두번|두번연속|연속)클릭", b) -> return st(VoiceOp.MOUSE, "double")
                btn("오른쪽|우측|오른|우") -> return st(VoiceOp.MOUSE, "right")
                btn("가운데|중간|휠") || press && hit("(?:마우스)?휠(?:을|를)?", b) -> return st(VoiceOp.MOUSE, "middle")
                btn("왼쪽|좌측|왼|좌") || click && hit("(?:마우스|마우스버튼)(?:로|를|을)?(?:한번)?클릭(?:한번)?", b) || press && hit("마우스(?:버튼)?(?:을|를)?(?:한번)?", b) ||
                    v == V.DO && hit("$at(?:한번)?클릭(?:한번)?", b) -> return st(VoiceOp.MOUSE, "left")
            }
            // 자막(노트북이 유튜브 영상인지 보고 한다)
            val clip = "(?:(?:유튜브|영상|동영상|유튜브영상)(?:에|의|에서)?)?"
            val cap = "$clip(?:한글|한국어)?자막(?:을|를|도)?(?:좀|다시)*"
            if (hit(cap, b)) when (v) {
                V.ON, V.PLAY, V.SHOW, V.BRING, V.OPEN, V.ADD -> return st(VoiceOp.CAPTION, "on")
                V.OFF, V.ERASE, V.HIDE, V.CLOSE, V.FREE, V.STOP -> return st(VoiceOp.CAPTION, "off")
                V.CHANGE -> return st(VoiceOp.CAPTION, "toggle")
                else -> {}
            }
            if (click && hit("$cap(?:나오게|보이게)", b)) return st(VoiceOp.CAPTION, "on")
            if (click && hit("$cap(?:안나오게|안보이게)", b) || v == V.NONE && hit("${cap}없애(?:기|줘|주세요|줄래|봐|버려|고)?", b)) return st(VoiceOp.CAPTION, "off")
            if (click && hit("$cap(?:켜고끄기|껐다켰다|토글)", b) || press && hit("${clip}자막버튼", b)) return st(VoiceOp.CAPTION, "toggle")
            // 영상 빠르기(한 칸씩)
            val rate = "$clip(?:재생)?(?:속도|배속)(?:를|을)?(?:좀|더|조금|한칸|살짝)*"
            val run = v in doing || v in setOf(V.PLAY, V.REPLAY, V.WIND, V.CHANGE, V.SET, V.SHOW)
            val some = "(?:유튜브|영상|동영상|유튜브영상)(?:을|를)?(?:좀|더|조금|한칸|살짝)*"
            if ((v == V.UP || v == V.MORE) && hit(rate, b) || run && hit("(?:$rate|$some)(?:빠르게|빨리)", b)) return st(VoiceOp.SPEED, "up")
            if ((v == V.DOWN || v == V.LESS) && hit(rate, b) || run && hit("(?:$rate|$some)(?:느리게|천천히)", b)) return st(VoiceOp.SPEED, "down")
            if ((run || v == V.REVERT || v == V.RETURN) && hit("(?:$rate)(?:원래|보통|정상|기본|처음)(?:대로|으로|속도로)?|$clip(?:원래|보통|정상|기본)(?:재생)?(?:속도|배속)(?:로|으로)?|$clip(?:1|일|한)배속(?:으로|로)?|$rate(?:해제|취소)", b) || v in setOf(V.OFF, V.FREE, V.REVERT) && hit("$clip(?:재생)?배속", b)) return st(VoiceOp.SPEED, "reset")
            // 브라우저 새 창·비공개 창
            val make = v in setOf(V.OPEN, V.ON, V.MAKE, V.ADD) || click
            rx("(.*?)(?:에서|으로)?(새|새로운|$SECRET)창(?:으로)?(?:하나|한개|하나만)?(?:더)?(?:을)?").matchEntire(b)?.takeIf { make }?.let { return inBrowser(it.groupValues[1], if (hit("새|새로운", it.groupValues[2])) VoiceOp.WIN_NEW else VoiceOp.WIN_PRIVATE) }
            rx("(.*?)(?:에서)?(?:$SECRET)(?:으로|로)?").matchEntire(b)?.takeIf { v in setOf(V.OPEN, V.ON) }?.let { return inBrowser(it.groupValues[1], VoiceOp.WIN_PRIVATE) }
            rx("(.+?)(?:창)?(?:하나|한개)더").matchEntire(b)?.takeIf { v == V.OPEN || v == V.ON }?.let { m -> if (VoiceWords.known(m.groupValues[1])?.name in BROWSERS) return inBrowser(m.groupValues[1], VoiceOp.WIN_NEW) }
            // 탭 모두 닫기 = 앞에 있는 브라우저 창 하나를 닫는다
            if (v == V.CLOSE || v == V.OFF || v == V.END) rx("(.*?)(?:에서|에)?(?:(?:지금|열린|열려있는|켜진)*탭(?:들)?(?:을|를)?(?:모두|다|전부|싹|싹다|몽땅|전체)|(?:모든|전체)탭(?:들)?(?:을|를)?(?:다|전부|모두)?)").matchEntire(b)?.let { m ->
                val name = m.groupValues[1]
                if (name.isEmpty()) return st(VoiceOp.TAB_CLOSE_ALL)
                return VoiceWords.known(name)?.takeIf { it.name in BROWSERS }?.let { st(VoiceOp.WIN_GO, it.name) + VoiceStep(VoiceOp.TAB_CLOSE_ALL) }
            }
            // 파워포인트 슬라이드쇼
            rx("(파워포인트|피피티|ppt|파포)?(?:에서|의|로)?(슬라이드쇼|슬라이드|발표|프레젠테이션|프리젠테이션)(?:를|을)?(?:화면)?(?:처음부터)?").matchEntire(b)?.let { m ->
                val go = if (m.groupValues[1].isNotEmpty()) st(VoiceOp.WIN_GO, "파워포인트") else emptyList()
                val show = m.groupValues[2] == "슬라이드쇼"
                if (v == V.RUN || show && v in setOf(V.ON, V.PLAY, V.OPEN, V.SHOW, V.REPLAY)) return go + VoiceStep(VoiceOp.SLIDE, "start")
                if (show && v in setOf(V.OFF, V.END, V.CLOSE, V.STOP, V.EXIT)) return go + VoiceStep(VoiceOp.SLIDE, "stop")
            }
            if (v == V.EXIT && b == "슬라이드쇼에서" || click && hit("슬라이드쇼그만", b)) return st(VoiceOp.SLIDE, "stop")
            return null
        }

        /** 브라우저 이름이 있으면 그것부터 앞으로. 브라우저가 아니면 null. */
        private fun inBrowser(name: String, op: VoiceOp): List<VoiceStep>? =
            if (name.isEmpty()) st(op) else VoiceWords.known(name)?.takeIf { it.name in BROWSERS }?.let { (if (it.name == "인터넷") emptyList() else st(VoiceOp.OPEN, it.name)) + VoiceStep(op) }

        /** "새 창에서 네이버 열어", "시크릿 모드로 유튜브에서 아이유 검색": 그 창에서 열거나 찾는 말일 때만. */
        private fun inNewWindow(): List<VoiceStep>? {
            val w = seg.split(" ")
            for (i in 1..minOf(4, w.size - 1)) {
                val m = rx("(.*?)(?:에서|으로)?(?:(새|새로운|$SECRET)창|($SECRET))(?:에서|에다가|에다|에|으로|로)").matchEntire(w.take(i).joinToString("").lowercase()) ?: continue
                val a = inBrowser(m.groupValues[1], if (hit("새|새로운", m.groupValues[2])) VoiceOp.WIN_NEW else VoiceOp.WIN_PRIVATE) ?: return null
                val rest = Clause(w.drop(i).joinToString(" "), prev + a, ctx, question).read() ?: return null
                val f = rest.first()
                val web = f.op == VoiceOp.URL || f.op in SEARCHES || f.op == VoiceOp.OPEN && VoiceWords.known(f.s ?: "")?.type == Type.SITE
                return if (web) a + rest else null
            }
            return null
        }

        private fun tabs(b: String, v: V): List<VoiceStep>? {
            if (v == V.CLOSE || v == V.OFF || v == V.END) {
                if (hit("$DET(?:탭|페이지|사이트|웹페이지)(?:하나|한개|하나만)?", b)) return st(VoiceOp.TAB_CLOSE)
                rx("(.+?)(?:에있는)?탭").matchEntire(b)?.let { m -> relTab(m.groupValues[1])?.let { return it + VoiceStep(VoiceOp.TAB_CLOSE) } }
                return null
            }
            if (hit("(?:방금|아까|마지막에|마지막으로|최근에|실수로|전에)?(?:닫은|닫힌|닫았던|닫아버린|꺼진|껐던|끈)(?:거|것|탭|페이지|창|사이트)(?:다시)?", b) &&
                (v in setOf(V.OPEN, V.RESTORE, V.REVERT, V.BRING, V.ON, V.SHOW, V.FETCH) || v in doing && b.endsWith("다시"))) return st(VoiceOp.TAB_REOPEN)
            if (hit("탭(?:닫은거|닫은것)?다시", b) && v in setOf(V.OPEN, V.BRING, V.ON, V.RESTORE) || hit("탭(?:닫은거)?(?:하나)?", b) && v in setOf(V.RESTORE, V.REVERT, V.BRING, V.FETCH)) return st(VoiceOp.TAB_REOPEN)
            val make = v in doing || v in setOf(V.OPEN, V.ON, V.MAKE, V.ADD, V.GO, V.SHOW, V.ENTER, V.BRING)
            if (make && hit("(?:새|새로|새로운|빈)탭(?:하나만|하나|한개만|한개)?(?:더|으로)?|탭(?:새로|하나새로|하나더|한개더|새로하나)|탭추가", b)) return st(VoiceOp.TAB_NEW)
            if (hit("탭(?:하나만|하나|한개)?(?:더)?", b) && v in setOf(V.OPEN, V.ON, V.MAKE, V.ADD)) return st(VoiceOp.TAB_NEW)
            if (v == V.ADD && hit("(?:새)?탭", b)) return st(VoiceOp.TAB_NEW)
            if (v !in move && !(v == V.SEND && b.endsWith("탭으로"))) return null
            rx("(.+?)(?:에있는)?탭(?:으로|로)?").matchEntire(b)?.let { m -> relTab(m.groupValues[1])?.let { return it } }
            rx("탭(?:에서|중에)?(.+?)(?:거|것)?(?:으로|로)?").matchEntire(b)?.let { m ->
                val x = m.groupValues[1]
                (ordinal(x) ?: x.toIntOrNull()?.takeIf { it in 1..20 })?.let { return st(VoiceOp.TAB_N, n = it) }
                if (hit("다음|옆|오른쪽|이전|왼쪽|마지막", x) && (v != V.NONE || b.endsWith("로"))) return relTab(x)
            }
            if (b == "탭" && (v == V.TURN || v == V.CHANGE)) return st(VoiceOp.TAB_NEXT)
            return null
        }

        private fun relTab(x: String): List<VoiceStep>? = when {
            hit("다음|옆|바로옆|오른쪽|뒤|뒤쪽|바로다음|그다음", x) -> st(VoiceOp.TAB_NEXT)
            hit("이전|앞|왼쪽|전|앞쪽|지난|바로앞|바로전", x) -> st(VoiceOp.TAB_PREV)
            hit("마지막|맨끝|끝|맨뒤|제일끝|맨마지막|제일마지막|맨오른쪽|제일오른쪽", x) -> st(VoiceOp.TAB_LAST)
            hit("맨왼쪽|제일왼쪽", x) -> st(VoiceOp.TAB_N, n = 1)
            else -> ordinal(x)?.let { st(VoiceOp.TAB_N, n = it) }
        }

        /** 소리·밝기처럼 0~100 으로 맞추는 것. */
        private fun level(op: VoiceOp, obj: String, b: String, v: V): List<VoiceStep>? {
            val up = v == V.UP || v == V.MORE
            val down = v == V.DOWN || v == V.LESS
            val plain = v in doing || v == V.SET || v == V.CHANGE
            val m = rx("$obj(?:을|를|은|는)?(.*)").matchEntire(b) ?: return null
            val x = m.groupValues[1]
            if (!up && !down && !plain) return null
            rx("$NUM$PCT(만큼|정도|만|씩)?(으로|로|까지|에)?(?:더)?").matchEntire(x)?.let { g ->
                val n = VoiceWords.number(g.groupValues[1])?.takeIf { it in 0..100 } ?: return null
                val by = (up || down) && g.groupValues[3].isEmpty()
                return if (by) st(op, if (up) "up" else "down", n.coerceAtLeast(1)) else st(op, "set", n)
            }
            val fixed = when {
                hit("(?:최대|최대한|끝|맨끝|제일크게|가장크게|제일밝게|가장밝게|맥스)(?:으로|로|까지)?", x) && !down -> 100
                hit("(?:절반|반|중간)(?:정도|만)?(?:으로|로|까지)?", x) -> 50
                hit("(?:최소|최저)(?:로|으로|까지)", x) && !up || hit("(?:최대한|끝까지|제일어둡게)", x) && down -> if (op == VoiceOp.VOL) 0 else 10
                else -> null
            }
            if (fixed != null) return st(op, "set", fixed)
            val y = x.replace(rx("^(?:더|좀)|(?:더|좀)$"), "")
            val n = when { y.isEmpty() -> null; hit("(?:$SMALL)(?:더)?", y) -> 5; hit("(?:$BIG)(?:더)?", y) -> 20; else -> 0 }
            if (up || down) return if (n == 0) null else st(op, if (up) "up" else "down", n)
            val w = rx("(?:더|좀)*(?:($SMALL)|($BIG))?(?:더|좀)*(크게|작게|밝게|어둡게|높게|낮게)").matchEntire(x) ?: return null
            return st(op, if (w.groupValues[3] in setOf("크게", "밝게", "높게")) "up" else "down", if (w.groupValues[1].isNotEmpty()) 5 else if (w.groupValues[2].isNotEmpty()) 20 else null)
        }

        private fun sound(b0: String, v: V): List<VoiceStep>? {
            val b = b0.replace(rx("^(?:노트북|컴퓨터)(?:의)?(?=소리|볼륨|음량|화면)"), "").replace("제로", "0")
            if (hit("음소거(?:해제|취소|풀)|음소거를?해제", b) && v in doing || hit("음소거|뮤트", b) && v in setOf(V.OFF, V.FREE)) return st(VoiceOp.VOL, "unmute")
            if (hit("(?:$DEV|$OBJ|유튜브)?(?:음소거|뮤트|무음|조용히|소리없이|소리안나게)(?:으로|로|모드|모드로)?", b) && (v in doing || v == V.ON || v == V.CHANGE)) return st(VoiceOp.VOL, "mute")
            if (hit("$VOLUME(?:다시)?", b)) when (v) {
                V.OFF, V.STOP -> return st(VoiceOp.VOL, "mute")
                V.ON, V.PLAY, V.FREE -> return st(VoiceOp.VOL, "unmute")
                else -> {}
            }
            if (v in doing || v == V.PLAY) rx("(?:음악|노래)(?:소리)?(?:를|을)?(?:좀|더|조금)*(크게|작게)").matchEntire(b)?.let { return st(VoiceOp.VOL, if (it.groupValues[1] == "크게") "up" else "down") }
            level(VoiceOp.VOL, VOLUME, b, v)?.let { return it }
            level(VoiceOp.BRIGHT, LIGHT, b, v)?.let { return it }
            if (v in doing) rx("화면(?:을)?(?:더|좀)?(?:($SMALL)|$BIG)?(?:더)?(밝게|어둡게)").matchEntire(b)?.let {
                return st(VoiceOp.BRIGHT, if (it.groupValues[2] == "밝게") "up" else "down", if (it.groupValues[1].isNotEmpty()) 5 else null)
            }
            return null
        }

        private fun media(b: String, v: V): List<VoiceStep>? {
            val go = v in doing || v in setOf(V.REPLAY, V.PLAY, V.GO, V.TURN, V.ON, V.SHOW)
            if (go && hit("(?:다음|담)$OBJ(?:으로|로)?", b)) return st(VoiceOp.MEDIA, "next")
            if (go && hit("(?:이전|전|지난|앞)$OBJ(?:으로|로)?", b)) return st(VoiceOp.MEDIA, "prev")
            if (v == V.TURN && hit("$DET$OBJ", b)) return st(VoiceOp.MEDIA, "next")
            if (v == V.STOP && hit("$DET(?:재생|$OBJ|유튜브)?(?:재생)?(?:일시|잠깐|잠시)?", b) || v == V.OFF && hit("$DET$OBJ", b) || v in doing && hit("(?:$DET(?:$OBJ|유튜브)?)?(?:일시정지|스톱|스탑|그만재생|그만)(?:버튼)?", b) && b != "그만" || v == V.PLAY && hit("$OBJ?그만", b))
                return st(VoiceOp.MEDIA, "pause")
            if ((v == V.CLOSE || v == V.END) && hit("$OBJ(?:재생)?", b)) return st(VoiceOp.MEDIA, "stop")
            if (v == V.PRESS && hit("(?:재생|플레이|일시정지|재생멈춤)", b.removeSuffix("버튼"))) return st(VoiceOp.MEDIA, "playpause")
            if (v == V.REPLAY && hit("$DET(?:$OBJ|유튜브)?(?:다시|계속|이어서)?", b) || (v == V.PLAY || v == V.ON) && hit("$DET$OBJ(?:다시|계속|이어서|아무거나|하나|하나만|한곡|한곡만|좀)?|(?:다시|계속|이어서)", b) && b != "이어서" || v == V.PLAY && b.isEmpty())
                // 검색 바로 뒤의 "틀어 줘"는 첫 결과.
                return if (b.isEmpty() && prev.lastOrNull()?.op in SEARCHES) st(VoiceOp.CLICK_N, n = 1) else st(VoiceOp.MEDIA, "play")
            // 영상 앞뒤로 감기. 몇 초인지는 노트북이 정하는 한 칸이다.
            val sec = "(?:(?:\\d{1,3}|${VoiceWords.NATIVE_RE}|${VoiceWords.SINO_RE})초(?:정도|만|만큼)?)"
            val moved = v in doing || v in setOf(V.GO, V.TURN, V.WIND, V.SKIP)
            if (moved) {
                if (hit("$OBJ?${sec}앞으로|$OBJ?앞으로$sec|$OBJ(?:조금|좀)?앞으로", b) || v == V.WIND && hit("$OBJ?(?:앞으로|빨리)(?:조금)?", b) || v == V.SKIP && hit("$OBJ?$sec", b)) return st(VoiceOp.MEDIA, "seekf")
                if (hit("$OBJ?${sec}(?:뒤로|전으로)|$OBJ?뒤로$sec|$OBJ(?:조금|좀)?뒤로", b) || v == V.WIND && hit("$OBJ?(?:뒤로|되)(?:조금)?", b)) return st(VoiceOp.MEDIA, "seekb")
            }
            if (v == V.SKIP && b == "광고") return st(VoiceOp.CLICK, "건너뛰기")
            return null
        }

        private fun windows(b: String, v: V): List<VoiceStep>? {
            val win = "(?:$DET(?:창|윈도우창)(?:하나)?|이거|이것|이프로그램|이앱)"
            val send = v == V.SEND || v == V.PUT
            when {
                (v == V.CLOSE || v == V.OFF) && hit(win, b) && b.contains("창") || v == V.END && hit(win, b) && b.contains("창") || (v == V.CLOSE || v == V.END) && hit("$DET(?:프로그램|앱)", b) -> return st(VoiceOp.WIN_CLOSE)
                v == V.CLOSE && hit("(?:이거|이것|여기)?", b) -> return browser()?.let { st(if (it) VoiceOp.TAB_CLOSE else VoiceOp.WIN_CLOSE) }
                hit("(?:창|윈도우)?(?:을|를)?(?:모두|다|전부|싹|모든창|전체창|창전체)(?:최소화)?", b) && (v == V.DOWN || v == V.HIDE || v in doing && b.endsWith("최소화")) -> return st(VoiceOp.DESKTOP)
                v == V.HIDE && hit("$win?", b) || v == V.DOWN && hit(win, b) || v in doing && hit("(?:$win(?:을|를)?|화면)?(?:최소화|작게내려)", b) -> return st(VoiceOp.WIN_MIN)
                v in doing && hit("(?:$win(?:을|를)?|화면)?최대화|(?:$win)(?:을|를)?(?:더|제일)?크게", b) || v == V.MORE && hit(win, b) -> return st(VoiceOp.WIN_MAX)
                (send || v == V.CHANGE || v in doing && b.endsWith("로")) && hit("(?:$win(?:을|를)?|화면)?$OTHER(?:으로|로|에|에다|에다가)?", b) -> return st(VoiceOp.WIN_OTHER_MON)
                send && hit("(?:$win(?:을|를)?|화면)?(?:왼쪽|좌측)(?:반|절반|편)?(?:으로|로|에|에다|에다가)?", b) || v in doing && hit("$win(?:을|를)?(?:왼쪽|좌측)(?:반|절반)?(?:으로|로|에)|왼쪽(?:반|절반)(?:으로|로|에)", b) -> return st(VoiceOp.WIN_LEFT)
                send && hit("(?:$win(?:을|를)?|화면)?(?:오른쪽|우측)(?:반|절반|편)?(?:으로|로|에|에다|에다가)?", b) || v in doing && hit("$win(?:을|를)?(?:오른쪽|우측)(?:반|절반)?(?:으로|로|에)|오른쪽(?:반|절반)(?:으로|로|에)", b) -> return st(VoiceOp.WIN_RIGHT)
                v in move && hit("(?:다음|다른|옆|이전|전)(?:창|프로그램|앱)(?:으로|로)?|창넘기기|창전환", b) || (v == V.CHANGE || v == V.TURN) && hit("창", b) -> return st(VoiceOp.WIN_NEXT)
                hit("(?:바탕화면|데스크톱|데스크탑)(?:으로|로|에)?", b) && (v in move || v == V.RETURN) -> return st(VoiceOp.DESKTOP)
            }
            return null
        }

        private fun page(b: String, v: V): List<VoiceStep>? {
            val walk = v in doing || v in setOf(V.GO, V.RETURN, V.PRESS, V.TURN, V.SHOW)
            when {
                walk && hit("뒤로|뒤로가기|이전으로|(?:이전|전|앞|바로전|방금)(?:페이지|화면)(?:으로|로)?", b) || v == V.RETURN && b.isEmpty() || v == V.PRESS && b == "뒤로가기버튼" -> return st(VoiceOp.BACK)
                walk && hit("앞으로|앞으로가기|다음(?:페이지|화면)(?:으로|로)?", b) || v == V.PRESS && b == "앞으로가기버튼" -> return st(VoiceOp.FORWARD)
                (v in doing || v == V.PRESS) && hit("(?:페이지|화면|이페이지|사이트)?(?:을|를)?(?:새로고침|리로드|리프레시)(?:버튼)?", b) || v == V.REFRESH && hit("(?:이)?(?:페이지|화면|사이트)?", b) || v == V.BRING && hit("(?:이)?(?:페이지|화면|사이트)(?:를|을)?다시|다시", b) -> return st(VoiceOp.RELOAD)
            }
            val full = "$DET(?:$OBJ|유튜브|화면)?(?:을|를)?(?:전체화면|풀스크린|풀화면|화면전체|큰화면|꽉찬화면)(?:모드)?"
            if (hit("$full(?:으로|로)?", b) && (v in doing || v in setOf(V.ON, V.CHANGE, V.OPEN, V.SHOW, V.PRESS, V.SET, V.MORE, V.ENTER, V.PLAY, V.REPLAY)) ||
                hit("$full(?:에서|을|를)?(?:해제|취소)?", b) && (v in setOf(V.OFF, V.EXIT, V.CLOSE, V.END, V.FREE, V.REVERT, V.LESS) || v in doing) || v in doing && hit("(?:$OBJ|화면)?(?:을|를)?꽉차게", b)) return st(VoiceOp.FULLSCREEN)
            // "영상 크게"는 전체 화면
            val clip = "(?:영상|동영상|비디오|유튜브|유튜브영상)(?:화면)?(?:을|를)?(?:좀|더|아주|제일|최대한)*"
            if ((v in doing || v == V.SHOW || v == V.PLAY) && hit("$clip(?:크게|꽉차게|최대화|최대로)", b) || v == V.MORE && hit(clip, b)) return st(VoiceOp.FULLSCREEN)
            // 스크롤
            val area = "(?:화면|페이지|스크롤|이페이지)?(?:을|를)?"
            val amount = "(?:($SMALL)|($BIG))?"
            fun sc(dir: String, m: MatchResult) = st(VoiceOp.SCROLL, dir, if (m.groupValues[1].isNotEmpty()) 2 else if (m.groupValues[2].isNotEmpty()) 10 else null)
            val top = "(?:맨|제일|가장|젤|완전)(?:위|처음|꼭대기)(?:쪽)?"
            val bottom = "(?:맨|제일|가장|젤|완전)(?:아래|밑|끝|마지막)(?:쪽)?|바닥"
            val roll = v in doing || v in setOf(V.GO, V.SHOW, V.TURN)
            if ((roll || v == V.UP) && hit("$area(?:$top)(?:으로|로|까지)|(?:페이지|글|문서)?처음으로|꼭대기로", b)) return st(VoiceOp.SCROLL, "top")
            if ((roll || v == V.DOWN) && hit("$area(?:$bottom)(?:으로|로|까지)|$area?끝까지|페이지끝으로", b)) return st(VoiceOp.SCROLL, "bottom")
            val more = "(?:더|좀|계속)*$amount(?:더|좀)*"
            val dn = "(?:아래로|밑으로|아래쪽으로|아래|밑)"
            val un = "(?:위로|위쪽으로|위)"
            if (v == V.DOWN) rx("$area$dn?$more$dn?").matchEntire(b)?.let { return sc("down", it) }
            if (v == V.UP) rx("$area$un?$more$un?").matchEntire(b)?.let { return sc("up", it) }
            if (roll) {
                rx("$area(?:아래로|밑으로|아래쪽으로)$more").matchEntire(b)?.let { return sc("down", it) }
                rx("$area${more}(?:아래로|밑으로|아래쪽으로)(?:스크롤)?").matchEntire(b)?.let { return sc("down", it) }
                rx("$area(?:위로|위쪽으로)$more").matchEntire(b)?.let { return sc("up", it) }
                rx("$area${more}(?:위로|위쪽으로)(?:스크롤)?").matchEntire(b)?.let { return sc("up", it) }
                if (hit("페이지다운|스크롤다운", b) || b == "스크롤" && v == V.DO) return st(VoiceOp.SCROLL, "down")
                if (hit("페이지업|스크롤업", b)) return st(VoiceOp.SCROLL, "up")
            }
            // 확대·축소
            val part = "(?:화면|글자|글씨|페이지|이거|사이트|배율|글자크기|글씨크기|화면크기)?(?:을|를)?"
            fun zm(dir: String, m: MatchResult) = st(VoiceOp.ZOOM, dir, if (m.groupValues[2].isNotEmpty() || m.groupValues.getOrElse(4) { "" }.isNotEmpty()) 3 else null)
            if (v in doing || v == V.SHOW) {
                rx("$part$more(?:확대|줌인|크게)$amount").matchEntire(b)?.let { return zm("in", it) }
                rx("$part$more(?:축소|줌아웃|작게)$amount").matchEntire(b)?.let { return zm("out", it) }
                if (hit("${part}줌인", b)) return st(VoiceOp.ZOOM, "in")
            }
            if (v == V.MORE) rx("$part$more").matchEntire(b)?.let { return zm("in", it) }
            if (v == V.LESS && !hit("(?:더|좀|$SMALL|$BIG)*", b)) rx("$part$more").matchEntire(b)?.let { return zm("out", it) }
            if ((v in doing || v in setOf(V.SET, V.CHANGE, V.REVERT)) && hit("$part(?:(?:원래|기본|보통|본래)(?:대로|크기|배율|크기대로|사이즈)(?:으로|로)?|(?:100|백)(?:%|퍼센트|프로)(?:로|으로)?|(?:확대|축소)취소)", b) && !hit("원래대로", b)) return st(VoiceOp.ZOOM, "reset")
            return null
        }

        private fun edits(b: String, v: V): List<VoiceStep>? {
            shortcut(b)?.let { if (v in doing || v == V.PRESS) return it }
            key(b)?.let { if (v in doing || v == V.PRESS || v == V.HIT) return st(VoiceOp.KEY, it) }
            val it0 = "(?:이거|이것|선택한거|선택한것|이글|이부분|여기|이내용|선택한부분)?(?:을|를)?"
            when {
                v == V.PRESS && b == "탭" -> return st(VoiceOp.KEY, "tab")
                v == V.CHANGE && b == "줄" || v in doing && b == "줄바꿈" || v == V.CHANGE && b == "다음줄로" -> return st(VoiceOp.KEY, "enter")
                v in doing && hit("$it0(?:복사|카피)", b) -> return st(VoiceOp.EDIT, "copy")
                v == V.PASTE && hit("${it0}(?:복사한거|복사한것|복사한글)?(?:여기에|여기에다)?", b) || v == V.SEND && b == "" && q.startsWith("붙") -> return st(VoiceOp.EDIT, "paste")
                v == V.CUT && hit(it0, b) || v in doing && hit("${it0}잘라내기", b) -> return st(VoiceOp.EDIT, "cut")
                v in doing && hit("실행취소|되돌리기|방금(?:거|한거)?실행취소", b) || v == V.REVERT && hit("(?:방금거|방금한거|방금|이거|하나|마지막거|원래대로)?(?:다시)?", b) || v == V.ERASE && hit("방금(?:쓴|적은|입력한|친)(?:거|것|글)", b) -> return st(VoiceOp.EDIT, "undo")
                v in doing && hit("다시실행|되돌리기취소|실행취소취소", b) -> return st(VoiceOp.EDIT, "redo")
                v in doing && hit("(?:전체|모두|전부|다|글전체|모든글)선택", b) || v == V.PICK && hit("전체|모두|전부|다|글전체", b) -> return st(VoiceOp.EDIT, "all")
                v in doing && hit("(?:이거|이|현재)?(?:문서|파일|글)?(?:을|를)?(?:저장|세이브)", b) -> return st(VoiceOp.EDIT, "save")
                v in doing && hit("(?:이거|이|현재)?(?:문서|파일|페이지|글)?(?:을|를)?(?:인쇄|프린트|출력)", b) -> return st(VoiceOp.EDIT, "print")
                v in doing && hit("(?:글씨|글자|이거)?(?:을|를)?(?:굵게|볼드|진하게|볼드체로)", b) -> return st(VoiceOp.EDIT, "bold")
                // 파일을 지우는 일이 없게 지우기는 늘 백스페이스다.
                v == V.ERASE && hit("(?:글자|글씨|글자하나|하나)?", b) -> return st(VoiceOp.KEY, "backspace")
                v == V.ERASE && hit("(?:글|쓴거|쓴글|적은거)?(?:을|를)?(?:다|모두|전부|전체|싹|싹다)", b) -> return st(VoiceOp.EDIT, "all") + VoiceStep(VoiceOp.KEY, "backspace")
            }
            return null
        }

        private fun power(b: String, v: V): List<VoiceStep>? = when {
            v in doing && hit("(?:화면|$DEV)?(?:을|를)?잠금", b) || v == V.LOCK && hit("(?:화면|$DEV)?", b) || v in setOf(V.ON, V.CHANGE) && hit("(?:화면)?잠금(?:화면)?(?:으로)?", b) -> st(VoiceOp.LOCK)
            hit("$DEV?(?:을|를)?(?:절전|절전모드|잠자기|잠자기모드|대기모드|슬립모드|슬립)(?:으로|로)?", b) && (v in doing || v in setOf(V.ENTER, V.CHANGE, V.ON, V.GO)) || v == V.SLEEP && hit(DEV, b) -> st(VoiceOp.SLEEP)
            v in doing && hit("(?:이|지금)?(?:화면)?(?:을|를)?(?:스크린샷|캡처|화면사진)", b) || v == V.SHOOT && hit("(?:이|지금)?(?:화면|스크린샷|화면사진|캡처)", b) -> st(VoiceOp.SCREENSHOT)
            v == V.OFF && hit("$DEV(?:전원)?|전원", b) || v == V.END && hit("$DEV(?:전원)?", b) || v in doing && b == "전원끄기" -> st(VoiceOp.SHUTDOWN)
            v in doing && hit("$DEV(?:을|를)?(?:재시작|재부팅|다시시작|리부팅|리부트)|재부팅|리부팅", b) || v == V.RUN && hit("$DEV(?:을|를)?다시", b) || v == V.ON && hit("$DEV(?:을|를)?(?:껐다|껐다가|다시|껐다다시)", b) -> st(VoiceOp.RESTART)
            else -> null
        }

        /** "첫 번째 거 눌러 줘". */
        private fun picks(b: String, v: V): List<VoiceStep>? {
            val use = v in setOf(V.PRESS, V.PICK, V.OPEN, V.PLAY, V.REPLAY, V.SHOW, V.ENTER, V.GO, V.ON)
            val said = v in doing && ctx.choices.isNotEmpty()
            if (!use && !said) return null
            if (b.isEmpty() && prev.lastOrNull()?.op in SEARCHES && v != V.GO) return st(VoiceOp.CLICK_N, n = 1)
            val m = rx("(?:검색결과|결과|목록)?(?:에서|중에|중에서)?($ORD_IN)(?:에)?(?:있는|나온)?(?:거|것|영상|동영상|비디오|링크|결과|항목|버튼|사진|글|기사|노래|곡|상품|검색결과|사이트|파일)?(?:을|를)?(?:으로|로)?").matchEntire(b) ?: return null
            if (b.length <= 1 || (v == V.GO || v == V.ON) && hit(ORD_IN, b)) return null
            return ordinal(m.groupValues[1])?.let { st(VoiceOp.CLICK_N, n = it) }
        }

        // ── 이름이 들어가는 말 ──

        private fun named(b: String, v: V, k: Int, glued: Boolean): List<VoiceStep>? {
            if (b.isEmpty()) return null
            val raw = head(seg, k)
            /** 이름으로 쓸 수 있으면 노트북에 보낼 꼴로. [must]면 아는 이름만. */
            fun name(s: String, must: Boolean = false): String? {
                val t = s.trim()
                VoiceWords.known(t)?.let { return it.name }
                if (t.endsWith("도") || t.endsWith("만")) VoiceWords.known(t.dropLast(1))?.let { return it.name }
                (ctx.tabs + ctx.windows).firstOrNull { t.length >= 2 && VoiceWords.key(it).contains(VoiceWords.key(t)) }?.let { return t }
                return if (must || glued || !nameOk(t)) null else t
            }
            /** 원래 띄어쓰기를 살려 앞부분만. */
            fun cut(suffix: String): String? = rx("^(.+?)(?:$suffix)$").matchEntire(b)?.let { head(raw, it.groupValues[1].length) }

            // 탭·창을 이름으로
            if (v in move || v in setOf(V.CLOSE, V.OFF, V.END)) {
                cut("(?:이|가)?(?:켜져|열려|떠|띄워져)?(?:있는)?탭(?:으로|로)?(?:다시)?")?.let { x ->
                    val n = if (x.replace(" ", "").endsWith("새")) null else name(x)
                    if (n != null) return if (v in setOf(V.CLOSE, V.OFF, V.END)) st(VoiceOp.TAB_GO, n) + VoiceStep(VoiceOp.TAB_CLOSE) else st(VoiceOp.TAB_GO, n)
                }
            }
            if (v !in setOf(V.PRESS, V.PICK)) cut("창(?:을)?(?:맨)?(?:앞)?(?:으로|로)?")?.takeIf { VoiceWords.known(b) == null }?.let { x ->
                val n = name(x)
                if (n != null) when (v) {
                    in move, V.UP -> return st(VoiceOp.WIN_GO, n)
                    V.CLOSE, V.OFF, V.END -> return st(VoiceOp.WIN_CLOSE, n)
                    V.DOWN, V.HIDE -> return st(VoiceOp.WIN_MIN, n)
                    V.MORE -> return st(VoiceOp.WIN_MAX, n)
                    else -> {}
                }
            }
            // "크롬 앞으로 가져와"
            if (v in doing || v in setOf(V.FETCH, V.BRING, V.SEND, V.UP, V.OPEN, V.SHOW)) cut("(?:을|를)?(?:맨|제일)?앞으로")?.let { x -> return name(x, must = v in doing)?.let { st(VoiceOp.WIN_GO, it) } }
            // 창 크기·자리
            if (v in doing) {
                cut("(?:창)?(?:을|를)?최소화")?.let { x -> name(x)?.let { return st(VoiceOp.WIN_MIN, it) } }
                cut("(?:창)?(?:을|를)?최대화")?.let { x -> name(x)?.let { return st(VoiceOp.WIN_MAX, it) } }
            }
            if (v == V.SEND || v == V.PUT || v in doing) {
                val to = "(?:창)?(?:을|를)?"
                cut("$to$OTHER(?:으로|로|에|에다)")?.let { x -> name(x, v in doing)?.let { return st(VoiceOp.WIN_OTHER_MON, it) } }
                cut("$to(?:왼쪽|좌측)(?:반|절반)?(?:으로|로|에|에다)")?.let { x -> name(x, v in doing)?.let { return st(VoiceOp.WIN_LEFT, it) } }
                cut("$to(?:오른쪽|우측)(?:반|절반)?(?:으로|로|에|에다)")?.let { x -> name(x, v in doing)?.let { return st(VoiceOp.WIN_RIGHT, it) } }
            }
            if (v == V.DOWN || v == V.HIDE || v == V.MORE) VoiceWords.known(b)?.let { if (it.type == Type.APP) return st(if (v == V.MORE) VoiceOp.WIN_MAX else VoiceOp.WIN_MIN, it.name) }

            // "메모장에 붙여 넣어"는 inApp 이 다룬다.
            when (v) {
                V.CLOSE, V.END, V.OFF -> {
                    val x = VoiceWords.known(b) ?: VoiceWords.known(b.removeSuffix("앱").removeSuffix("프로그램").removeSuffix("사이트"))
                    if (x != null) return when (x.type) {
                        Type.SITE -> st(VoiceOp.TAB_GO, x.name) + VoiceStep(VoiceOp.TAB_CLOSE)
                        Type.SETTING -> if (v == V.CLOSE) st(VoiceOp.WIN_CLOSE, "설정") else null
                        else -> st(VoiceOp.WIN_CLOSE, x.name)
                    }
                    return if (v == V.OFF) name(raw, must = true)?.let { st(VoiceOp.WIN_CLOSE, it) } else name(raw)?.let { st(VoiceOp.WIN_CLOSE, it) }
                }
                V.OPEN, V.ON, V.RUN, V.ENTER, V.GO, V.PLAY, V.BRING, V.FETCH, V.SHOW, V.CHANGE, V.RETURN -> {
                    val swap = v == V.CHANGE || v == V.RETURN
                    val go = v == V.ENTER || v == V.GO || swap
                    // 여러 개 한꺼번에: "크롬이랑 메모장 열어"
                    if (!go) several(raw)?.let { return it }
                    var x = raw
                    if (go && VoiceWords.known(x) == null) x = cut("(?:으로|로|에)") ?: if (v == V.GO || swap) return null else raw
                    // 말끝의 "새 탭에"
                    if (!go) cut("새탭(?:에|에서|으로)")?.let { y -> return name(y, true)?.let { st(VoiceOp.TAB_NEW) + VoiceStep(VoiceOp.OPEN, it) } }
                    url(x)?.let { return st(VoiceOp.URL, it) }
                    val sq = x.replace(" ", "")
                    val m = rx("^(.+?)(?:앱|프로그램|사이트|홈페이지|웹사이트|페이지)$").matchEntire(sq)
                    if (VoiceWords.known(x) == null && m != null) x = head(x, m.groupValues[1].length)
                    x = x.trim().removeSuffix(" 다시").removeSuffix(" 하나").trim()
                    if (swap) return name(x, true)?.let { st(if (VoiceWords.known(it)?.type == Type.SITE) VoiceOp.TAB_GO else VoiceOp.WIN_GO, it) }
                    if (VoiceWords.known(x) == null) {
                        // 열린 탭·창 이름이면 새로 열지 않고 그리로 간다.
                        val key = VoiceWords.key(x)
                        if (key.length >= 2 && ctx.tabs.any { VoiceWords.key(it).contains(key) }) return st(VoiceOp.TAB_GO, x)
                        if (key.length >= 2 && ctx.windows.any { VoiceWords.key(it).contains(key) }) return st(VoiceOp.WIN_GO, x)
                    }
                    val loose = v == V.OPEN || v == V.ON || v == V.RUN || v == V.ENTER
                    return name(x, must = !loose)?.let { st(VoiceOp.OPEN, it) }
                }
                V.PRESS, V.PICK -> {
                    if (glued || has("골라|고르|고른", q)) return null
                    // 영상에서 흔한 말: "구독과 좋아요 눌러 주세요"
                    if (has("구독.*좋아요|좋아요.*구독|알림설정", b) || has("구독|좋아요", b) && has("주세요|부탁|주시", q)) return null
                    val shown = cut("(?:이)?라고(?:써|적혀|쓰여|되어|돼)(?:있는|진|져있는)(?:거|것|버튼|곳|데|글자)")
                    if (shown != null) return st(VoiceOp.CLICK, shown)
                    var x = raw
                    if (VoiceWords.key(x).length > 2) x = rx("^(.+?) ?(?:버튼|링크|메뉴|아이콘|글자)(?:을|를)?$").matchEntire(x)?.groupValues?.get(1) ?: x
                    x = query(x)
                    return if (nameOk(x.removePrefix("다른 ")) || hit("다음|이전|처음|마지막|홈|메뉴", x)) st(VoiceOp.CLICK, x) else null
                }
                V.NONE -> return null
                else -> return null
            }
        }

        private fun several(raw: String): List<VoiceStep>? {
            val p = raw.split(rx("(?<=\\S)(?:이랑|랑|하고|과|와) +")).map { it.trim() }
            if (p.size !in 2..4) return null
            return p.map { VoiceStep(VoiceOp.OPEN, VoiceWords.known(it)?.name ?: return null) }
        }

        private fun url(s: String): String? {
            val t = s.lowercase().replace(rx("\\s*(?:닷|점|쩜)\\s*"), ".").replace(" ", "").replace(".컴", ".com").replace(".넷", ".net").removePrefix("https://").removePrefix("http://")
            return if (hit("(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\\.)+[a-z]{2,}(?:/[a-z0-9._~/%?=&#-]*)?", t)) "https://$t" else null
        }
    }

    private const val OTHER = "(?:다른|저쪽|옆|옆쪽|왼쪽|오른쪽|반대|반대쪽|반대편|두번째|2번|보조|첫번째|1번|큰|작은|외부)(?:모니터|화면|디스플레이)"
    private const val SECRET = "시크릿모드|시크릿|비공개모드|비공개|사생활보호모드|사생활보호|인프라이빗|인코그니토"
    private val NATIVE_N = setOf(VoiceOp.TAB_NEW, VoiceOp.TAB_CLOSE, VoiceOp.TAB_REOPEN, VoiceOp.TAB_NEXT, VoiceOp.TAB_PREV, VoiceOp.KEY)
    private val SEARCHES = setOf(VoiceOp.SEARCH, VoiceOp.SEARCH_ON)
    private val BROWSERS = setOf("크롬", "엣지", "파이어폭스", "웨일", "인터넷")
    private fun isBrowser(front: String?) = front != null && has("(?i)chrome|크롬|edge|엣지|firefox|파이어폭스|whale|웨일|brave|opera", front)

    /** 이름이 될 수 없는 말(집안일·몸·가리키는 말·물음). 마지막 낱말이 이것이면 열거나 누르지 않는다. */
    private val NOT_NAME = Regex(
        "(?:.*(?:창문|대문|현관문|방문|자동문|뚜껑|냉장고|에어컨|선풍기|히터|난방|난로|라디오|온풍기|보일러|티비|텔레비전|가스|수도|형광등|전등|마음|입|눈|귀|지갑|가방|서랍|상자|자동차|시동|차문|잔치|파티|대회|회의|가게|택배|봉투|밥|물|술)|문|불|등|차|손|책|탭|창|페이지|화면|버튼|링크|메뉴|파일|폴더|프로그램|앱|사이트|거|것|꺼|이거|그거|저거|이것|그것|저것|여기|저기|거기|" +
            "뭐|뭘|왜|어디|언제|누구|어떻게|무엇|어느거|아무거나|다|모두|전부|모든|다른|나머지|새|다시|또|안|못|빨리|같이|먼저|계속|그냥|직접|한번|하나|하나만|한개만|좀|더|이|그|저|나|너|우리|제가|내가|이제|지금|소리|볼륨|밝기|음악|노래|영상|이번|다음|이전|옆|앞|뒤|위|아래|왼쪽|오른쪽|처음|마지막|자기|사람|고개|몸|방아쇠|벨|초인종|경적|한|두|세|네|두번|세번|한번더|여러번|꾹|꼭|살살|세게|구글링|시크릿|비공개|열려|켜져|떠|열린|켜진)",
    )
    private val BAD_WORD = Regex("제가|내가|나는|저는|네가|니가|너는|우리가|우리는|여러분|여러분이|그래서|근데|그런데|그러니까|왜|뭐|뭘|어디|어떻게|누가|누구|언제|무슨|어떤|어느|모든|다른|안|못|말고|만약|아까|어제|내일|절대|아무|이런|그런|저런|먼저|직접|제|네|그|저|이|한|두|잘|또|막|꼭|꾹|및")
    private val BAD_TAIL = Regex(".+(?:은|는|을|를|에서|에게|한테|니까|지만|는데|다가|더니|하고|열고|아서|어서|해서|려고|면서|처럼|부터|이라|라고|고요|네요|어요|습니다|잖아|거든)")

    private fun nameOk(s: String): Boolean {
        val t = s.trim()
        val w = t.split(" ").filter { it.isNotEmpty() }
        val sq = w.joinToString("")
        if (sq.length !in 1..(if (sq.any { it in '가'..'힣' }) 18 else 40) || w.size > 4 || t.any { it == '\n' }) return false
        if (NOT_NAME.matches(sq) || w.last() != "폴더" && NOT_NAME.matches(w.last())) return false
        if (has("(?:번째|번| 개| 칸)$", t)) return false
        if (w.any { BAD_WORD.matches(it) } || w.size > 1 && has("(?:해서|어서|아서|하고|열고|닫고|끄고|켜고|다가|면서|껐다|했다)$", w.last()) || w.dropLast(1).any { BAD_TAIL.matches(it) }) return false
        if (w.size == 1 && sq.length > 3 && has("(?:니까|지만|는데|더니|습니다|지마|지말고|려고)$", sq)) return false
        return !has("지 ?말고|말고 |지 ?마$|지 ?않", t)
    }

    /** 노트북이 물어본 이름을 그대로 말하면 그 번호. */
    private fun pickChoice(q: String, ctx: VoiceContext): VoiceStep? {
        if (ctx.choices.isEmpty()) return null
        val x = q.removeSuffix("요").replace(rx("(?:눌러|눌러줘|선택|선택해줘|거|으로|로)$"), "")
        val hits = ctx.choices.withIndex().filter { VoiceWords.key(it.value) == VoiceWords.key(x) }
        return hits.singleOrNull()?.let { VoiceStep(VoiceOp.CLICK_N, n = it.index + 1) }
    }

    // ── 못 알아들었을 때 ──

    /** "닫지 마", "열지 말고", 물음. 이런 말이면 뒤 인식 후보도 보지 않는다. */
    private fun refuses(raw: String): Boolean {
        val t = raw.trim().trimEnd('.', '!', ' ')
        return has("지 ?(?:마|말|않)|안 ?(?:돼|되)|(?:^| )(?:안|못) |말고(?: |$)|마세요$|싫어", t) || t.endsWith("?") ||
            has("(?:뭐야|뭐지|뭐예요|뭐에요|인가요?|을까요?|ㄹ까요?|할까요?|될까요?|나요|니|냐|는지|는 ?거야|왜|어떻게|어디|언제|누구|했어요?|됐어요?|있어요?|없어요?|었어요?|았어요?|였어요?)$", t) ||
            has("(?:^| )(?:왜|어떻게|무슨|누가|누구|언제) ", t)
    }

    private val HINT = Regex("탭|창|열어|켜|닫|꺼|검색|소리|볼륨|밝기|화면|눌러|클릭|스크롤|내려|올려|새로고침|복사|저장|재생|멈춰|크롬|유튜브|네이버|구글|노트북|컴퓨터|확대|축소|뒤로|써줘|입력|띄워|실행|종료|모니터|캡처|컨트롤|들어가|틀어|찾아|가져와")

    /** 못 알아들었지만 시키는 말로 보이는가. 길거나 시킴꼴이 아니면 혼잣말로 보고 조용히 넘긴다. */
    private fun commandish(q: String, words: List<String>): Boolean {
        if (q.length > 25 || words.size > 7 || !HINT.containsMatchIn(q) && words.none { it != "다음" && VoiceWords.known(it) != null }) return false
        if (words.dropLast(1).any { hit("(?:컴퓨터|노트북|소리|화면|유튜브|크롬|영상|노래|탭|창|버튼|와이파이)(?:가|이)", it) } || q.contains("구독")) return false
        if (has("(?<!주)(?:세요|십시오)$|시오$", q)) return false // 안내하는 말투
        // "숙제 끝내", "경기 종료": 노트북 일이 아니다.
        if (has("종료(?:해|하자|할게|해줘)?$|끝내[가-힣]{0,3}$|끝$", q) && !has("창|탭|프로그램|앱|노트북|컴퓨터|시스템", q) && words.none { VoiceWords.known(it.replace(rx("(?:을|를)$"), "")) != null }) return false
        if (has("(?:습니다|거든요?|네요?|잖아요?|는데요?|어요|아요|해요|예요|이에요|다고|했다|었다|았다|한다|이다|있다|없다|됩니다|보세요|거야|지요?|군요?|구나|까요?|까지|에서|에는|부터|보면|면)$", q)) return false
        if (words.any { BAD_WORD.matches(it) && it !in setOf("다른", "모든", "더", "또", "먼저", "이", "그", "저", "한", "두", "잘", "안", "네") }) return false
        val t = tail(q)
        if (t != null && t.second.v != V.NONE && t.first > 0) {
            // 집안일("불 켜", "문 닫아")은 노트북에 시킨 말이 아니다.
            val b = q.substring(0, t.first).removeSuffix("을").removeSuffix("를").removeSuffix("좀")
            if (hit("(?:.*)(?:창문|대문|문|불|에어컨|선풍기|티비|보일러|냉장고|뚜껑|입|눈|차|밥|물|술|가스)", b)) return false
        }
        return true
    }

    private val SUGGEST: List<Pair<Regex, List<String>>> = listOf(
        Regex("닫은|다시열|되살") to listOf("닫은 탭 다시 열어"),
        Regex("탭.*(?:불러|가져|보여|찾)") to listOf("탭 불러와", "유튜브 탭으로 가", "다음 탭"),
        Regex("탭") to listOf("새 탭 열어", "탭 닫아", "다음 탭"),
        Regex("소리|볼륨|음량") to listOf("소리 올려", "소리 줄여", "소리 30으로"),
        Regex("밝기|어두|밝") to listOf("밝기 올려", "밝기 절반"),
        Regex("모니터") to listOf("창 다른 모니터로 보내"),
        Regex("창|닫|꺼|종료") to listOf("창 닫아", "탭 닫아", "창 내려"),
        Regex("재생|멈춰|영상|노래|음악") to listOf("영상 멈춰", "재생", "다음 곡"),
        Regex("화면") to listOf("전체 화면", "화면 확대", "바탕 화면 보여 줘"),
        Regex("스크롤|내려|올려") to listOf("아래로 내려", "맨 위로", "맨 아래로"),
        Regex("눌러|클릭") to listOf("첫 번째 거 눌러 줘", "엔터"),
        Regex("써|입력") to listOf("안녕하세요라고 써 줘"),
        Regex("검색|찾|틀어") to listOf("유튜브에서 아이유 검색", "구글에서 날씨 검색"),
        Regex("노트북|컴퓨터") to listOf("노트북 꺼", "화면 잠가", "배터리 얼마나 남았어"),
        Regex("열|켜|띄|실행|들어") to listOf("유튜브 열어", "메모장 열어", "다운로드 폴더 열어"),
    )

    private fun suggest(words: List<String>, q: String): List<String> {
        val out = LinkedHashSet<String>()
        // 아는 이름을 말했으면 그것부터.
        for (len in 3 downTo 1) for (i in 0..words.size - len) {
            val x = words.subList(i, i + len).joinToString("").replace(rx("(?:에서|으로|로|을|를|에|이|가)$"), "")
            VoiceWords.known(x)?.let { if (out.size < 2) out += "${it.name} 열어" }
        }
        for ((r, l) in SUGGEST) if (r.containsMatchIn(q)) out += l
        if (out.isEmpty()) out += listOf("유튜브 열어", "새 탭 열어", "소리 줄여")
        return out.take(3)
    }

    // ── 보여 줄 말 ──

    /** 단계를 쉬운 한 줄로. */
    fun label(s: VoiceStep): String {
        val x = s.s ?: ""
        val n = s.n
        val rep = if (n != null && n > 1) " ${n}번" else ""
        fun who(a: String) = if (s.s == null) a else "'$x' $a"
        return when (s.op) {
            VoiceOp.OPEN -> if (VoiceWords.known(x)?.type == Type.SETTING && !x.contains("설정")) "$x 설정 열기" else "$x 열기"
            VoiceOp.URL -> "$x 열기"
            VoiceOp.SEARCH -> "'$x' 검색"
            VoiceOp.SEARCH_ON -> x.split("\n").let { "${it[0]}에서 '${it.getOrElse(1) { "" }}' 검색" }
            VoiceOp.TAB_NEW -> "새 탭 열기$rep"
            VoiceOp.TAB_CLOSE -> "탭 닫기" + (if (n != null && n > 1) " ${n}개" else "")
            VoiceOp.TAB_REOPEN -> "닫은 탭 다시 열기$rep"
            VoiceOp.TAB_NEXT -> "다음 탭$rep"
            VoiceOp.TAB_PREV -> "이전 탭$rep"
            VoiceOp.TAB_LAST -> "마지막 탭"
            VoiceOp.TAB_N -> "${n}번째 탭"
            VoiceOp.TAB_GO -> "'$x' 탭으로 가기"
            VoiceOp.BACK -> "뒤로 가기"
            VoiceOp.FORWARD -> "앞으로 가기"
            VoiceOp.RELOAD -> "새로고침"
            VoiceOp.FULLSCREEN -> "전체 화면 켜기·끄기"
            VoiceOp.FIND -> "이 페이지에서 '$x' 찾기"
            VoiceOp.WIN_GO -> "'$x' 앞으로 가져오기"
            VoiceOp.WIN_CLOSE -> who("창 닫기")
            VoiceOp.WIN_MIN -> who("창 내리기")
            VoiceOp.WIN_MAX -> who("창 크게")
            VoiceOp.WIN_LEFT -> who("창 왼쪽 반으로")
            VoiceOp.WIN_RIGHT -> who("창 오른쪽 반으로")
            VoiceOp.WIN_NEXT -> "다른 창으로"
            VoiceOp.DESKTOP -> "바탕 화면 보기"
            VoiceOp.WIN_OTHER_MON -> who("창 다른 모니터로")
            VoiceOp.CLICK -> "'$x' 누르기"
            VoiceOp.CLICK_N -> "${n}번째 누르기"
            VoiceOp.TYPE -> "'$x' 쓰기"
            VoiceOp.KEY -> (KEY_LABEL[x] ?: x) + rep
            VoiceOp.EDIT -> EDIT_LABEL[x] ?: x
            VoiceOp.SCROLL -> when (x) { "up" -> "위로 올리기"; "down" -> "아래로 내리기"; "top" -> "맨 위로"; else -> "맨 아래로" }
            VoiceOp.ZOOM -> when (x) { "in" -> "크게 보기"; "out" -> "작게 보기"; else -> "원래 크기" }
            VoiceOp.MEDIA -> MEDIA_LABEL[x] ?: x
            VoiceOp.VOL -> when (x) { "up" -> "소리 올리기"; "down" -> "소리 줄이기"; "mute" -> "소리 끄기"; "unmute" -> "소리 켜기"; else -> "소리 $n" }
            VoiceOp.BRIGHT -> when (x) { "up" -> "밝기 올리기"; "down" -> "밝기 줄이기"; else -> "밝기 $n" }
            VoiceOp.LOCK -> "화면 잠그기"
            VoiceOp.SLEEP -> "노트북 재우기"
            VoiceOp.SCREENSHOT -> "화면 캡처"
            VoiceOp.SHUTDOWN -> "10초 뒤 노트북 끄기 ('취소'로 멈춤)"
            VoiceOp.RESTART -> "10초 뒤 다시 시작 ('취소'로 멈춤)"
            VoiceOp.MOUSE -> when (x) { "double" -> "마우스 더블 클릭"; "right" -> "마우스 오른쪽 클릭"; "middle" -> "마우스 가운데 클릭"; else -> "마우스 클릭" }
            VoiceOp.CAPTION -> when (x) { "on" -> "자막 켜기"; "off" -> "자막 끄기"; else -> "자막 바꾸기" }
            VoiceOp.SPEED -> when (x) { "up" -> "영상 한 칸 빠르게"; "down" -> "영상 한 칸 느리게"; else -> "영상 보통 빠르기" }
            VoiceOp.WIN_NEW -> "브라우저 새 창 열기"
            VoiceOp.WIN_PRIVATE -> "비공개 창 열기"
            VoiceOp.TAB_CLOSE_ALL -> "앞 브라우저의 탭 모두 닫기"
            VoiceOp.WIN_CLOSE_ALL -> "창 모두 닫기"
            VoiceOp.SLIDE -> if (x == "stop") "슬라이드쇼 끝내기" else "슬라이드쇼 시작"
            VoiceOp.INFO -> when (x) { "battery" -> "배터리 보기"; "time" -> "시간 보기"; "wifi" -> "와이파이 보기"; else -> "맨 앞 창 이름 보기" }
        }
    }

    private val KEY_LABEL = mapOf("enter" to "엔터", "esc" to "ESC", "tab" to "탭 키", "space" to "스페이스", "backspace" to "지우기", "delete" to "딜리트", "up" to "위 화살표", "down" to "아래 화살표", "left" to "왼쪽 화살표", "right" to "오른쪽 화살표", "home" to "홈 키", "end" to "엔드 키")
    private val EDIT_LABEL = mapOf("copy" to "복사", "paste" to "붙여넣기", "cut" to "잘라내기", "undo" to "되돌리기", "redo" to "다시 실행", "all" to "전체 선택", "save" to "저장", "print" to "인쇄", "bold" to "굵게")
    private val MEDIA_LABEL = mapOf("playpause" to "재생·멈춤", "play" to "재생", "pause" to "영상 멈추기", "next" to "다음 곡", "prev" to "이전 곡", "stop" to "재생 끝내기", "seekf" to "영상 앞으로 조금", "seekb" to "영상 뒤로 조금")

    // ── 도움말 ──

    data class Group(val title: String, val items: List<String>)

    /** 도움말 화면의 예시. 모두 말하면 그대로 되는 말이다(시험이 지킨다). */
    val EXAMPLES: List<Group> = listOf(
        Group("이어서 시키기", listOf("구글 열어서 유튜브 검색", "유튜브 열고 아이유 검색해서 첫 번째 거 눌러 줘", "크롬 앞으로 가져와서 새 탭 열고 네이버 들어가", "메모장 열어서 안녕하세요라고 써 줘", "소리 줄이고 전체 화면", "저장하고 창 닫아")),
        Group("열기", listOf("유튜브 열어", "카카오톡 켜 줘", "다운로드 폴더 열어", "블루투스 설정 열어", "크롬이랑 메모장 열어")),
        Group("검색", listOf("유튜브에서 아이유 틀어 줘", "네이버에서 날씨 검색", "떡볶이 만드는 법 검색해 줘", "이 페이지에서 가격 찾아 줘")),
        Group("탭", listOf("새 탭 열어", "탭 닫아", "탭 불러와", "다음 탭 두 번", "세 번째 탭", "유튜브 탭으로 가")),
        Group("창", listOf("크롬 앞으로 가져와", "창 닫아", "창 내려", "창 최대화", "창 왼쪽으로 보내", "다른 모니터로 보내", "바탕 화면 보여 줘")),
        Group("화면 움직이기", listOf("아래로 내려", "맨 위로", "뒤로 가기", "새로고침", "화면 확대", "전체 화면")),
        Group("누르기·쓰기", listOf("로그인 눌러 줘", "두 번째 거 눌러", "안녕하세요라고 써 줘", "엔터", "복사해", "붙여 넣어", "되돌려")),
        Group("소리·영상", listOf("영상 멈춰", "재생", "다음 곡", "소리 삼십으로", "영상 빠르게", "자막 켜 줘", "소리 꺼", "밝기 절반")),
        Group("노트북", listOf("화면 잠가", "화면 캡처", "배터리 얼마나 남았어", "노트북 절전 모드", "노트북 꺼", "취소")),
        Group("듣기 끄기", listOf("말로 조작 꺼")),
    )

    /** 화면에 둘 예시: 바로 보일 것([now], 없으면 첫 묶음)과 접어 둘 나머지 묶음. 같은 말은 한 번만 나온다. */
    fun exampleLayout(now: List<String>): Pair<List<String>, List<Group>> {
        val top = now.distinct().ifEmpty { EXAMPLES.first().items }
        val seen = top.toMutableSet()
        return top to EXAMPLES.map { g -> Group(g.title, g.items.filter(seen::add)) }.filter { it.items.isNotEmpty() }
    }

    /** 맨 앞 프로그램에 맞는 예시 최대 [max]개. */
    fun examplesFor(front: String?, max: Int = 4): List<String> {
        val f = front?.lowercase() ?: ""
        val l = when {
            has("유튜브|youtube|넷플릭스|netflix", f) -> listOf("영상 멈춰", "전체 화면", "유튜브에서 아이유 틀어 줘", "소리 줄여", "뒤로 가기")
            isBrowser(front) -> listOf("새 탭 열고 네이버 들어가", "다음 탭", "닫은 탭 다시 열어", "아래로 내려", "이 페이지에서 가격 찾아 줘")
            has("메모장|notepad|word|워드|한글|hwp|powerpoint|파워포인트|excel|엑셀|code", f) -> listOf("안녕하세요라고 써 줘", "저장하고 창 닫아", "되돌려", "전체 선택하고 복사해", "인쇄")
            has("탐색기|explorer", f) -> listOf("다운로드 폴더 열어", "뒤로 가기", "창 최대화", "창 닫아")
            else -> listOf("구글 열어서 유튜브 검색", "유튜브 열어", "크롬 앞으로 가져와", "소리 줄이고 전체 화면", "바탕 화면 보여 줘")
        }
        return l.take(max)
    }
}
