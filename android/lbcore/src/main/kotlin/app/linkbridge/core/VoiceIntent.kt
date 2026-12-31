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
    /** 노트북에 끄기·잠그기를 예약해 두었다. */
    val timer: Boolean = false,
    /** 1분 안에 마지막으로 시킨 일(받아쓴 글은 뺀다). */
    val prev: List<VoiceStep> = emptyList(),
    /** 되풀이하면 안 되는 까닭. */
    val noAgain: String? = null,
    /** 10분 안에 마지막으로 찾은 말("네이버에서도"). */
    val searched: String? = null,
    /** "필기할게"로 영상을 멈춰 두었다. */
    val noting: Boolean = false,
    /** 방금 "무엇을 할까요?"라고 물었다. */
    val asked: Boolean = false,
    /** 노트북 화면에 번호표가 떠 있을 만하다: "7번"은 그 번호다. */
    val numbers: Boolean = false,
    /** 10초 뒤 끄기가 걸려 있다: "종료 예약 취소"도 그것을 멈추는 말이다. */
    val power: Boolean = false,
    /** 돋보기를 켜 두었다: "원래대로"는 끄라는 말이다. */
    val magnified: Boolean = false,
)

sealed class VoiceResult {
    /** 바로 실행할 단계들. [labels]는 단계마다 보여 줄 쉬운 말(같은 개수). */
    data class Do(val steps: List<VoiceStep>, val labels: List<String>, val heard: String,
        /** "이지스"를 부르지 않고 한 말이다: 노트북에서 소리가 나면 닫기·끄기를 하지 않는다. */
        val unnamed: Boolean = false) : VoiceResult()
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
    internal fun rx(p: String) = cache.getOrPut(p) { Regex(p) }
    private fun hit(p: String, s: String) = rx(p).matches(s)
    private fun has(p: String, s: String) = rx(p).containsMatchIn(s)

    // ── 들머리 ──

    fun parse(text: String, ctx: VoiceContext = VoiceContext()): VoiceResult = parse(listOf(text), ctx)

    /**
     * [alternatives]는 인식 후보(가장 그럴듯한 것부터). 앞에서부터 온전히 풀리는 첫 후보를 쓴다.
     * 첫 후보가 "닫지 마"나 물음이면 뒤 후보는 보지 않는다. 첫 후보의 이름이 모르는 이름이고 뒤 후보가 같은 일에 아는 이름이면 뒤 것을 쓴다.
     */
    fun parse(alternatives: List<String>, ctx: VoiceContext = VoiceContext()): VoiceResult {
        val r = strict(alternatives, ctx)
        val first = alternatives.firstOrNull { it.isNotBlank() } ?: return r
        return VoiceSense.sure(first, VoiceSense.read(first, r, ctx) ?: r)
    }

    /** 또박또박 시킨 말만. 사람 말투("눈부셔", "A 아니 B")는 [VoiceSense]가 이것으로 못 읽었을 때 본다. */
    internal fun strict(alternatives: List<String>, ctx: VoiceContext): VoiceResult {
        val alts = alternatives.map { it.trim() }.filter { it.isNotEmpty() }
        val first = alts.firstOrNull() ?: return VoiceResult.Ignore("")
        var weak: VoiceResult.Do? = null
        var miss: VoiceResult? = null
        for ((i, a) in alts.withIndex()) {
            val r = one(a, ctx).let { x -> mended(a, x, ctx) ?: x }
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

    /**
     * 받아쓰기가 갈리거나("볼 륨") 소리대로 적힌("트러") 말을 [VoiceSound]로 고쳐 다시 읽는다. 그대로 읽은 것이 멀쩡하면 null.
     * 짐작이라 끄기·닫기·지우기는 하지 않고, 찾을 말과 쓸 글은 말한 그대로일 때만 받는다.
     */
    private fun mended(raw: String, r: VoiceResult, ctx: VoiceContext): VoiceResult? {
        if (r is VoiceResult.Cancel || r is VoiceResult.StopListening || r is VoiceResult.Unknown && r.say != null || raw.length > 60 || refuses(raw)) return null
        val was = (r as? VoiceResult.Do)?.steps
        if (was != null && was.none(::vague)) return null
        val t = VoiceSound.mend(raw, named = was != null) ?: return null
        val y = (one(t, ctx) as? VoiceResult.Do)?.steps ?: return null
        // "스위치 꺼 줘"를 "트위치"로 고쳐 탭을 닫으면 안 된다.
        if (y.any { it.op == VoiceOp.TAB_CLOSE } && y.any { it.op == VoiceOp.TAB_GO }) return null
        if (y.any { heavy(it) || it.op == VoiceOp.KEY && it.s in setOf("delete", "backspace") || it == VoiceStep(VoiceOp.EDIT, "cut") || it.op == VoiceOp.HOTKEY }) return null
        if (y.any { it.op in TEXTS && (it.s ?: "").substringAfter('\n') !in raw || it.op in PLACES && VoiceWords.known(it.s ?: "") == null }) return null
        if (was != null && (y == was || y.count(::vague) >= was.count(::vague))) return null
        return done(y, raw)
    }
    private fun vague(s: VoiceStep) = s.op in GUESSED && VoiceWords.known(s.s ?: "") == null && !(s.op == VoiceOp.CLICK && VoiceSound.knows(s.s ?: ""))
    /** 이름이나 찾을 말로 잘못 들어가기 쉬운 일. */
    private val GUESSED = setOf(VoiceOp.OPEN, VoiceOp.WIN_GO, VoiceOp.TAB_GO, VoiceOp.CLICK, VoiceOp.SEARCH)
    private val PLACES = setOf(VoiceOp.OPEN, VoiceOp.TAB_GO, VoiceOp.WIN_GO)
    private val TEXTS = setOf(VoiceOp.SEARCH, VoiceOp.SEARCH_ON, VoiceOp.TYPE, VoiceOp.FIND, VoiceOp.TRANSLATE, VoiceOp.PRICE)

    /** 모르는 이름이 들어 있는가. */
    private fun unsure(r: VoiceResult.Do) = r.steps.any { (it.op == VoiceOp.OPEN || it.op == VoiceOp.WIN_GO || it.op == VoiceOp.TAB_GO || it.op == VoiceOp.WIN_CLOSE) && it.s != null && VoiceWords.known(it.s) == null }

    private const val NOT_SAVE = "저장(?:은|을)? ?(?:하지 ?(?:마|말|않)|안 ?(?:하|함|해|할))"
    private const val MOUSE_TALK = "마우스.*(?:움직|옮겨|이동|가서|가져)"
    private const val NO_WHERE = "마우스를 어디로 옮길지 말해 주세요. 예: “마우스 움직여서 설정 클릭해”."
    private const val SHUT = "(?:닫아|닫고|꺼|끄고)(?:줘|줘요|주세요)?"
    /** "저장 안 하고 창 닫아": 버리는 것은 되돌릴 수 없으니 말 전체가 이 꼴일 때만이다. */
    private const val SKIP_THEN = "저장(?:은|을)?(?:안하고|안하고서|하지말고|하지않고|없이)(?:그냥)?(.{0,10}?)$SHUT"
    private const val THEN_SKIP = "(.{0,10}?)(?:그냥)?$SHUT(?:저장(?:은|을)?(?:안하고|안하고서|하지말고|하지않고|안함(?:눌러(?:줘)?)?|하지마(?:라|세요)?|안해|안할게))"
    private const val DONT = "저장 안 함"

    /** 동사를 먼저 말한 것("닫아 창")과 앞의 부름말("야 너 …")을 바로 놓는다. */
    private fun reorder(raw: String): String {
        val t = raw.trim()
        rx("^(?:(?:야|너|그 뭐야|그 뭐지|그거 뭐야|있잖아) )+(?=\\S)").find(t)?.let { return t.substring(it.range.last + 1) }
        if (t == "탭 새로고침" || t == "탭 새로 고침") return "새로고침"
        rx("^(닫아|내려|최소화|눌러|열어|켜)(?: 줘)? (.+?)( 저장.*)?$").matchEntire(t)?.let { m ->
            val (verb, x, rest) = m.destructured
            val kind = VoiceWords.known(x)?.type
            if (x in setOf("창", "이 창", "탭", "이 탭") && verb != "눌러" && verb != "열어" && verb != "켜" || (verb == "열어" || verb == "켜") && kind != null || verb == "눌러" && x.endsWith("버튼")) return "$x $verb$rest"
        }
        return raw
    }

    /** 위의 읽기가 단추 이름으로 잘못 넣기 쉬운 말. 해당 없으면 null. */
    private fun special(raw: String, ctx: VoiceContext): VoiceResult? {
        VoiceStudy.read(raw, ctx)?.let { return it }
        VoiceFlow.read(raw, ctx)?.let { return it }
        val c = raw.filter { it.isLetterOrDigit() }
        if (c.isEmpty()) return null
        fun go(vararg x: VoiceStep) = done(x.toList(), raw)
        // "이거 중요해"만으로는 잡담일 수 있어 창·탭·문서나 '중요 표시'라고 해야 한다.
        if (!raw.trim().endsWith("?")) {
            if (hit("(?:지금)?(?:이|여기)?(?:창|탭|문서)(?:은|는)?(?:아주|정말)?(?:중요해|중요해요|중요한거야|중요한창이야|중요표시(?:해(?:줘)?)?)", c)) return go(VoiceStep(VoiceOp.IMPORTANT, "on"))
            if (hit("(?:지금)?(?:이)?(?:(?:창|탭|문서)(?:의)?)?중요표시(?:를)?(?:풀어|해제|해제해|취소|지워|없애)(?:줘|주세요)?|(?:이)?(?:창|탭|문서)(?:은|는)?(?:이제)?안중요해", c)) return go(VoiceStep(VoiceOp.IMPORTANT, "off"))
        }
        if (!raw.trim().endsWith("?")) (rx(SKIP_THEN).matchEntire(c) ?: rx(THEN_SKIP).matchEntire(c))?.let { m ->
            val x = m.groupValues[1].removeSuffix("은").removeSuffix("을").removeSuffix("를")
            val app = VoiceWords.known(x.removeSuffix("창"))?.takeIf { it.type == Type.APP }?.name
            val window = x in setOf("", "창", "이창", "지금창")
            // 대상 없는 "꺼"는 노트북 끄기일 수 있다.
            if ((window || app != null) && !(x.isEmpty() && has("(?:꺼|끄고)", c))) return go(VoiceStep(VoiceOp.WIN_CLOSE, app), VoiceStep(VoiceOp.CLICK, DONT))
        }
        // "작은 화면 최소화해": 크기를 줄여 둔 창들("작은 창 내려"와 같다).
        if (!raw.trim().endsWith("?") && hit("(?:그|이)?작은(?:창|화면)(?:들)?(?:을|를)?(?:좀)?(?:다)?(?:최소화(?:해)?|내려)(?:줘|줘요|주세요)?", c)) return go(VoiceStep(VoiceOp.WIN_MIN, "작은"))
        if (hit("저장안함(?:버튼)?(?:을|를)?(?:눌러|클릭)(?:해)?(?:줘|주세요)?", c)) return go(VoiceStep(VoiceOp.CLICK, DONT))
        if (hit("(?:창|이창)?(?:을|를)?닫아(?:줘)?저장하고(?:나서)?", c)) return VoiceResult.Unknown(raw, listOf("저장하고 창 닫아"), "저장은 닫기 전에 해야 해요. “저장하고 창 닫아”라고 말해 주세요.")
        if (hit("(?:마우스(?:를|로)?)?(?:(?:길게|꾹|오래)(?:눌러|클릭)(?:해)?|끌어|드래그(?:해)?)(?:줘|주세요)?", c)) return VoiceResult.Unknown(raw, emptyList(), "끌기와 길게 누르기는 아직 못 해요.")
        if (!raw.trim().endsWith("?")) pointer(c, raw)?.let { return it }
        if (hit("(?:어+|음+|아+)(?:클릭)(?:해)?(?:줘)?", c)) return go(VoiceStep(VoiceOp.MOUSE, "left"))
        if (hit("마우스(?:를)?(?:화면)?(?:가운데|중앙)(?:으)?(?:로)?(?:가서|옮겨서|이동해서|움직여서)(?:눌러|클릭)(?:해)?(?:줘)?", c)) return go(VoiceStep(VoiceOp.MOUSE_CELL, "20,13"), VoiceStep(VoiceOp.MOUSE, "left"))
        if (hit("마우스(?:를)?(?:옮겨서|움직여서|이동해서|가서)(?:눌러|클릭)(?:해)?(?:줘)?", c)) return VoiceResult.Unknown(raw, emptyList(), NO_WHERE)
        rx("(아래|위)로(?:내리고|올리고)(?:눌러|클릭)(?:해)?(?:줘)?").matchEntire(c)?.let { return go(VoiceStep(VoiceOp.SCROLL, if (it.groupValues[1] == "위") "up" else "down"), VoiceStep(VoiceOp.MOUSE, "left")) }
        // 화면 끝: 노트북은 한 번에 2000점까지라 두 번 보낸다.
        rx("마우스(?:를)?(?:화면)?(?:맨|제일)(위|아래|왼|오른)(?:쪽|끝)?(?:(?:으)?로)?(?:옮겨|움직여|이동|이동해|가|보내|올려|내려)?(?:줘|주세요)?").matchEntire(c)?.let { m ->
            val x = VoiceStep(VoiceOp.MOUSE_MOVE, WAYS.getValue(m.groupValues[1]), 2_000)
            return go(x, x)
        }
        // "칸"은 마우스라고 했거나 방금 마우스를 옮겼을 때만. 그 밖에는 화면 넘기기 그대로다.
        rx("(마우스(?:를)?)?(위|아래|왼|오른)(?:쪽)?(?:(?:으)?로)?(한|두|세|네|다섯|여섯|일곱|여덟|아홉|열|\\d{1,2})칸(?:옮겨|움직여|이동|이동해|가)?(?:줘)?").matchEntire(c)?.let { m ->
            val (mouse, way, many) = m.destructured
            val n = many.toIntOrNull() ?: (COUNTS.indexOf(many) + 1)
            if (n > 0 && (mouse.isNotEmpty() || ctx.last.isNotEmpty() && ctx.last.all { it.op == VoiceOp.MOUSE_MOVE || it.op == VoiceOp.MOUSE_CELL })) return go(VoiceStep(VoiceOp.MOUSE_MOVE, WAYS.getValue(way), (n * CELL).coerceAtMost(2_000)))
        }
        // 영상 소리일 수 있어, 방금 마우스·누르기를 했을 때만 더블클릭으로 듣는다.
        if (!raw.trim().endsWith("?") && ctx.choices.isEmpty() && ctx.last.any { it.op in POINTS } && hit("(?:거기|여기)?(?:를)?(?:두번)(?:눌러|클릭)(?:해)?(?:줘|주세요)?", c)) return go(VoiceStep(VoiceOp.MOUSE, "double"))
        // 다른 말로 읽히기 쉬운 단추 이름.
        rx("(새창|이어서보기|이어보기)(?:버튼|단추)?(?:을|를)?(?:좀|한번)?(?:눌러|클릭)(?:해)?(?:줘|주세요)?").matchEntire(c)?.let { m ->
            return go(VoiceStep(VoiceOp.CLICK, SPACED[m.groupValues[1]] ?: m.groupValues[1]))
        }
        rx("마우스(?:를)?(살짝|조금|많이)?(왼쪽|오른쪽)(위|아래)(?:(?:으)?로)?(?:(?:옮겨|움직여|이동해|이동|가|보내)(?:줘|주세요)?)?").matchEntire(c)?.let { m ->
            val (how, x, y) = m.destructured
            val two = listOf("마우스 $how ${x}으로", "마우스 $how ${y}로").map { (read(it.replace("  ", " "), ctx) as? VoiceResult.Do)?.steps?.singleOrNull() ?: return null }
            return go(*two.toTypedArray())
        }
        rx("마우스(?:를)?(살짝|조금)(위|아래)").matchEntire(c)?.let { return read("마우스 ${it.groupValues[1]} ${it.groupValues[2]}로", ctx) }
        // 방금 한 가벼운 일에 이어 "더", "반대로". 말 전체가 그것뿐일 때만.
        if (ctx.last.isNotEmpty() && ctx.last.all { it.op in NUDGE }) {
            if (hit("(?:조금|좀)?더(?:해(?:줘)?)?", c)) return done(ctx.last, raw)
            if (hit("(?:다시)?(?:반대로|반대쪽으로)(?:해(?:줘)?)?", c) && ctx.last.all { it.s in OPPOSITE }) return done(ctx.last.map { it.copy(s = OPPOSITE.getValue(it.s!!)) }, raw)
        }
        return null
    }
    private const val PTR = "(?:마우스(?:커서|포인터|포인트|표인터|화살표)?|커서|포인터|화살표)(?:를|을|좀|위치)*"
    private const val SPOT = "(?:화면)?(?:의)?(?:((?:정|한)?(?:가운데|가온데|중앙|중간|복판|센터|간))|(왼|오른|좌|우)(?:쪽|측)?(위|아래|상|하)(?:쪽|단)?(?:구석|끝|모서리|귀퉁이))"
    private const val PTR_MOVE = "(?:움직여|옮겨|이동해|이동시켜|이동|위치시켜|가|와|오게해|가게해|보내|놔|놓아|둬|해|갖다놔|갖다놓아|갖다둬|가져가|가져와|가져다놔|가져다놓아|갖고와|끌어와|끌고와|데려와|가져다|옮기라고|옮기라니까|움직일수있어)(?:놔|봐)?(?:줘|줘요|주세요|줄래|줄래요|라|요)?"
    private const val PUT = "(?:(?:으로|로|에다가|에다|에)(?:좀|다시)?(?:$PTR_MOVE)?|(?:좀|다시)?$PTR_MOVE)"

    /** 마우스를 자리로 옮기는 여러 말, 안 보일 때, 어디로인지 없는 말. [c]=띄어쓰기를 뺀 말. */
    private fun pointer(c: String, raw: String): VoiceResult? {
        fun go(vararg x: VoiceStep) = done(x.toList(), raw)
        listOf(PTR + SPOT + PUT, "$SPOT(?:으로|로|에)$PTR(?:$PTR_MOVE)?").firstNotNullOfOrNull { rx(it).matchEntire(c) }?.let { m ->
            val (mid, x, y) = m.destructured
            return go(VoiceStep(VoiceOp.MOUSE_CELL, if (mid.isNotEmpty()) "20,13" else (if (x == "왼" || x == "좌") "1" else "40") + "," + (if (y == "위" || y == "상") "1" else "25")))
        }
        if (hit("(?:마우스|커서)(?:커서|포인터)?(?:가|를)?(?:좀)?(?:어디(?:에)?(?:있어|있어요|갔어|갔지|야)|어딨어|안보여|안보여요|사라졌어|없어졌어|찾아(?:줘|줘요|주세요|줄래|봐)?)", c)) return go(VoiceStep(VoiceOp.MOUSE_CELL, "20,13"))
        if (hit("(?:마우스|커서)(?:커서|포인터)?(?:를)?(?:좀)?(?:움직여|옮겨|흔들어|이동해)(?:봐)?(?:줘|주세요|줄래|줄래요)?", c)) return VoiceResult.Unknown(raw, emptyList(), NO_WHERE)
        if (hit("화면(?:의)?(?:정|한)?(?:가운데|중앙|중간)(?:를|을|에)?(?:눌러|클릭)(?:해)?(?:줘|주세요)?", c)) return go(VoiceStep(VoiceOp.MOUSE_CELL, "20,13"), VoiceStep(VoiceOp.MOUSE, "left"))
        rx("마우스(?:를)?(?:좀)?(조금만|조금|살짝|더|많이)?(?:더)?(올려|내려)(?:줘|주세요)?").matchEntire(c)?.let { m ->
            val far = when (m.groupValues[1]) { "" -> 400; "많이" -> 800; else -> 100 }
            return go(VoiceStep(VoiceOp.MOUSE_MOVE, if (m.groupValues[2] == "올려") "up" else "down", far))
        }
        if (hit("마우스(?:로)(?:눌러|클릭)(?:해)?(?:줘|주세요)?", c)) return go(VoiceStep(VoiceOp.MOUSE, "left"))
        if (hit("마우스(?:커서|포인터)?(?:를)?(?:제자리|원위치)(?:로)?(?:옮겨|보내|해|돌려)?(?:줘|주세요)?", c)) return go(VoiceStep(VoiceOp.MOUSE_CELL, "20,13"))
        rx("마우스(?:로)?(?:휠|스크롤)(?:을|를)?(?:좀)?(올려|내려)(?:줘|주세요)?").matchEntire(c)?.let { return go(VoiceStep(VoiceOp.SCROLL, if (it.groupValues[1] == "올려") "up" else "down")) }
        rx("(?:영상|동영상)(?:을|를)?(?:좀)?(빨리|빠르게|느리게|천천히)(?:해)?(?:줘|주세요)?").matchEntire(c)?.let { return go(VoiceStep(VoiceOp.SPEED, if (it.groupValues[1].startsWith("빠") || it.groupValues[1] == "빨리") "up" else "down")) }
        return null
    }

    private val WAYS = mapOf("위" to "up", "아래" to "down", "왼" to "left", "오른" to "right")
    private val COUNTS = listOf("한", "두", "세", "네", "다섯", "여섯", "일곱", "여덟", "아홉", "열")
    private const val CELL = 40
    private val POINTS = setOf(VoiceOp.MOUSE_MOVE, VoiceOp.MOUSE_CELL, VoiceOp.MOUSE, VoiceOp.CLICK, VoiceOp.CLICK_N, VoiceOp.MARK, VoiceOp.CLICK_NEAR, VoiceOp.CLICK_COLOR)
    private val SPACED = mapOf("새창" to "새 창", "이어서보기" to "이어서 보기")
    private val NUDGE = setOf(VoiceOp.VOL, VoiceOp.BRIGHT, VoiceOp.SCROLL, VoiceOp.SCROLL_LINES, VoiceOp.SCROLL_PAGES, VoiceOp.ZOOM, VoiceOp.SEEK, VoiceOp.SPEED, VoiceOp.MOUSE_MOVE)
    private val OPPOSITE = mapOf("up" to "down", "down" to "up", "left" to "right", "right" to "left", "in" to "out", "out" to "in")

    /** 찾을 말의 첫머리 "그·저·이제"는 제목일 수 있다("그 해 여름"): 말에 있던 대로 둔다. */
    private fun keepSearch(raw: String, r: VoiceResult): VoiceResult {
        if (r !is VoiceResult.Do) return r
        return r.copy(steps = r.steps.map { x ->
            if (x.op != VoiceOp.SEARCH && x.op != VoiceOp.SEARCH_ON) return@map x
            val q = x.s!!.substringAfter('\n')
            val lead = listOf("그 ", "저 ", "이제 ").firstOrNull { raw.contains(it + q) && !q.startsWith(it) && (raw.startsWith(it + q) || raw.contains("에서 $it$q")) } ?: return@map x
            x.copy(s = x.s.dropLast(q.length) + lead + q)
        })
    }

    /** "… 버튼 좀 눌러 줘"에서 …(말한 글자 그대로). */
    private const val PRESSED = "^(?:(?:지금|저기|그|이제|좀) )*(.+?)(?: ?(?:버튼|단추))?(?:을|를)?(?: (?:좀|한번|한 번))? ?(?:눌러|클릭|터치)(?: ?해)?(?: ?(?:줘|줘요|주세요|봐|줄래|줄래요|라|요))?[.!?~ ]*$"
    /** 모두·전체로 시작하는 단추 이름. "전체 화면"은 단추 이름이 아니라 하는 일이라 넣지 않는다. */
    private const val EVERY = "(?:모두|전체|전부|다) ?(?:선택|해제|선택 ?해제|삭제|지우기|복사|저장|닫기|취소|보기|동의|허용|읽음|다운로드|내려받기|추가|적용|비우기|확인|열기|거절|거부|차단)(?:하기)?"

    /**
     * 화면의 단추는 말한 이름 그대로 찾는다. 뜻이 같은 말로 바꾸면("모두 선택" → "전체 선택") 있는 단추를 못 찾고,
     * "모두 지우기 클릭해"를 '모두 골라 지우고 누르기'로 읽으면 글이 지워진다.
     */
    private fun one(raw: String, ctx: VoiceContext): VoiceResult {
        val t = reorder(raw)
        if (t != raw) return one(t, ctx).let { if (it is VoiceResult.Do) it.copy(heard = raw) else it }
        special(raw, ctx)?.let { return it }
        val r = keepSearch(raw, read(raw, ctx))
        if ((r as? VoiceResult.Do)?.steps?.any { it == VoiceStep(VoiceOp.EDIT, "save") } == true && has(NOT_SAVE, raw)) return VoiceResult.Unknown(raw, listOf("저장 안 하고 창 닫아"))
        val steps = (r as? VoiceResult.Do)?.steps ?: return r
        if (steps.any { it.op == VoiceOp.CLICK && MOUSE_TALK.let { p -> has(p, it.s ?: "") } }) return VoiceResult.Unknown(raw, emptyList(), NO_WHERE)
        val name = rx(PRESSED).matchEntire(raw.trim())?.groupValues?.get(1)?.trim() ?: return r
        // 이름 뒤의 "클릭해"를 따로 읽어 다른 일을 하고 지금 자리를 누르는 것.
        val split = steps.size > 1 && steps.last() == VoiceStep(VoiceOp.MOUSE, "left") && "마우스" !in name && !has("(?:고|서|다음|다음에)$", name)
        if (!(hit(EVERY, name) || split)) return r
        return done(listOf(VoiceStep(VoiceOp.CLICK, name)), raw)
    }

    private fun read(raw: String, ctx: VoiceContext): VoiceResult {
        val question = raw.trimEnd().endsWith("?")
        // 띄어쓰기 없이 끝없이 이어진 글은 말이 아니다(풀려고 하면 오래 걸린다).
        if (raw.split(" ").any { it.length > MAX_WORD }) return VoiceResult.Ignore(raw)
        val words = clean(raw)
        if (words.isEmpty()) return VoiceResult.Ignore(raw)
        val q = words.joinToString("").lowercase()
        if (VoiceMore.cancelsTimer(q)) return if (ctx.power) VoiceResult.Cancel(raw) else done(listOf(VoiceStep(VoiceOp.TIMER_CANCEL)), raw)
        if (ctx.timer && VoiceMore.asksLeft(q)) return done(listOf(VoiceStep(VoiceOp.INFO, "timer")), raw)
        VoiceMore.asksWord(raw)?.let { if (VoiceMessages.validStep(it[0])) return done(it, raw) }
        whole(words)?.let { return if (it) VoiceResult.Cancel(raw) else VoiceResult.StopListening(raw) }
        if (hit(STOP_LISTEN, q)) return VoiceResult.StopListening(raw)
        if (hit(CANCEL, q) || ctx.busy && hit(HALT, q)) return VoiceResult.Cancel(raw)
        VoicePrice.read(raw)?.let { return it }
        pickChoice(q, ctx)?.let { return done(listOf(it), raw) }
        // "화면 글자 읽어 줘": 못 하는 일이다. 대화 머리가 화면 캡처를 짐작해 묻지 않게 여기서 말한다.
        if (hit(READ_SCREEN, raw.filter { it.isLetterOrDigit() })) return done(listOf(VoiceStep(VoiceOp.READ_SCREEN)), raw)
        pointed(raw, ctx)?.let { return it }
        if (VoiceMore.badColor(q)) return VoiceResult.Unknown(raw, listOf(VoiceMore.SHOW_NUMBERS), VoiceMore.NO_COLOR)
        if (ctx.numbers && VoiceMore.otherClick(q)) return VoiceResult.Unknown(raw, emptyList(), VoiceMore.ONE_CLICK)
        // "영어로 나 이제 갈게 번역해 줘": 옮길 글의 첫머리는 까닭이나 군말이 아니다.
        if (has("번역(?:해[가-힣]{0,6})?$", q)) clean(raw, whole = true).let { w -> if (w.size <= MAX_WORDS) seq(w, 0, emptyList(), ctx, question)?.let { s -> if (s.size == 1 && s[0].op == VoiceOp.TRANSLATE && VoiceMessages.validStep(s[0])) return done(s, raw) } }
        if (VoiceMore.noText(q)) return VoiceResult.Unknown(raw, emptyList(), VoiceMore.NO_TEXT)
        VoicePoint.read(q, raw, ctx, ctx.front?.let { isBrowser(it) })?.let { return it }
        if (hit(AGAIN, q) || VoicePoint.wantsAgain(q)) return if (ctx.last.isEmpty()) VoiceResult.Unknown(raw, emptyList(), ctx.noAgain ?: "다시 할 일이 없어요. 시킬 말을 해 주세요.") else done(ctx.last, raw)
        // "그거 더", "아까 말한 거 해 줘": 가볍고 되돌리기 쉬운 일만 기억으로 다시 한다(지우기·보내기·닫기·끄기는 아니다).
        if (ctx.last.isNotEmpty() && hit(MORE, raw.filter { it.isLetterOrDigit() })) return if (ctx.last.all { it.op in AGAIN_SOFT }) done(ctx.last, raw) else VoiceResult.Unknown(raw, emptyList(), NOT_FROM_MEMORY)
        val parsed by lazy { if (words.size <= MAX_WORDS) seq(words, 0, emptyList(), ctx, question) else null }
        if (!refuses(raw)) (cannot(q) ?: cannot(VoiceTidy.plain(words.joinToString(" ")).replace(" ", "")) ?: VoiceTidy.loose(words.joinToString(" ")).firstNotNullOfOrNull { cannot(it.replace(" ", "")) })?.let { (what, tips) -> if (parsed?.any(VoiceMore::mine) != true) return VoiceResult.Unknown(raw, tips, "아직 못 하는 말이에요: $what") }
        val short = if (words.size <= MAX_WORDS) parsed?.let { unstuck(words, it, ctx, question) } ?: repaired(words, raw, ctx, question) else null
        // "지금 가고 있어요 써 줘": 받아쓸 글의 첫머리는 군말처럼 보여도 떼지 않는다.
        val read = if (short?.first()?.op == VoiceOp.TYPE || short?.first()?.op == VoiceOp.TRANSLATE) clean(raw, whole = true).let { w -> if (w.size in words.size + 1..MAX_WORDS) seq(w, 0, emptyList(), ctx, question)?.takeIf { it.first().op == short.first().op } else null } ?: short else short
        val steps = read?.let { saveFirst(it) ?: return VoiceResult.Unknown(raw, listOf("저장하고 창 닫아"), "저장은 닫기 전에 해야 해요. “저장하고 창 닫아”라고 말해 주세요.") }
        if (steps != null && steps.any { it.op in NAMED && (DANGLING.containsMatchIn(it.s ?: "") || VoiceWords.known(it.s ?: "") == null && VoiceGist.leftover(it.s ?: "")) } || steps != null && steps.any { it.op == VoiceOp.CLICK || heavy(it) } && has("주십시오[.!]*$", raw.trim())) return VoiceResult.Unknown(raw, suggest(words, q))
        if (steps != null && (TELLS.containsMatchIn(raw.trim()) || !ctx.asked && hit("두번눌러.{0,3}", q))) return VoiceResult.Ignore(raw)
        if (steps != null && ctx.light && steps.any(::heavy)) return VoiceResult.Ignore(raw)
        // "노트북 끄고 …" 하다 말이 끊긴 것: 되돌리기 어려운 일은 끝맺은 말일 때만 한다.
        if (steps != null && heavy(steps.last()) && tail(q)?.second?.kind == Kind.LINK) return VoiceResult.Unknown(raw, suggest(words, q))
        if (steps != null && steps.size in 1..VoiceMessages.MAX_STEPS && steps.all { VoiceMessages.validStep(it) }) return done(steps, raw)
        if (steps != null && !refuses(raw)) return VoiceResult.Unknown(raw, suggest(words, q)) // 한 번에 할 수 있는 수를 넘었다
        if (refuses(raw)) return VoiceResult.Ignore(raw)
        if (closesWhat(q)) return VoiceResult.Unknown(raw, listOf("탭 닫아", "창 닫아"), "무엇을 닫을지 몰라서 안 했어요. “탭 닫아”나 “창 닫아”라고 말해 주세요.")
        if (!commandish(q, words)) return VoiceResult.Ignore(raw)
        return VoiceResult.Unknown(raw, suggest(words, q))
    }

    /** "하는 거 취소해"·"듣기 좀 꺼": 멈추라는 말(true)과 그만 들으라는 말(false). 말끝과 군말이 달라도 알아듣는다. */
    private fun whole(words: List<String>): Boolean? {
        if (words.size > 9) return null
        if (hit("(?:방금|아까|지금)?(?:그거|이거|끄는거|종료하는거|재시작하는거|하는거|.{1,6}는거)?하지(?:마|말고|말고그냥|마그냥)취소.{0,6}", words.joinToString(""))) return true
        if (hit("(?:이제)?(?:나|내가|제가)?(?:하는)?말(?:은)?(?:이제)?그만들어.{0,3}|(?:이제)?(?:그만들어도돼|내말그만들어).?", words.joinToString(""))) return false
        for (x in listOf(words.joinToString(" ")) + VoiceTidy.loose(words.joinToString(" "))) {
            val q = x.replace(" ", "").lowercase()
            val (k, f) = tail(q) ?: (q.length to null)
            val b = q.substring(0, k).removeSuffix("좀").removeSuffix("한번")
            if (f == null || f.v == V.DO) {
                if (hit("(?:아니)?(?:지금|방금|아까)?(?:하는거|하던거|한거|시킨거|말한거|시킨일|하라고한거|하고있는거|$DEV?(?:끄는거|끄기|종료하는거|종료|재시작|재시작하는거|재부팅|재부팅하는거|다시시작|다시시작하는거|꺼지는거|켜는거|다시켜는거)|종료예약|예약종료|예약|명령|전부|다)?(?:를|을)?취소", b)) return true
                if (hit("$HEARING(?:을|를|은)?(?:중지|종료|정지|그만|중단|끝)", b)) return false
            } else if (f.v in setOf(V.OFF, V.STOP, V.CLOSE, V.END) && hit("$HEARING(?:을|를|은|는)?(?:그만|이제)?", b)) return false
        }
        return null
    }
    private const val HEARING = "(?:말로조작|말로하기|음성명령|음성인식|음성조작|음성|듣기|듣는거|말듣는거|듣기모드|마이크)"

    /** 붙여 적힌 말("구글들어가서서울날씨검색")은 통째로 찾을 말이 되기 쉽다. 띄어 보니 아는 곳이 더 드러나면 그쪽을 쓴다. */
    private fun unstuck(words: List<String>, s: List<VoiceStep>, ctx: VoiceContext, question: Boolean): List<VoiceStep> {
        // "엔타 눌러"·"자먹 켜": 이름이 아니라 잘못 적힌 "엔터"·"자막"이다.
        if (s.any { (it.op == VoiceOp.OPEN || it.op == VoiceOp.WIN_GO || it.op == VoiceOp.CLICK) && VoiceWords.known(it.s ?: "") == null })
            VoiceTidy.fuzzy(words.joinToString(" "), only = true)?.let { t -> seq(clean(t), 0, emptyList(), ctx, question)?.let { y -> if (y.none(::heavy) && y.none { it.op in FREE }) return y } }
        if (s.none { it.op in FREE } || words.none { it.length >= 5 }) return s
        fun one(t: VoiceStep): Int = when (t.op) { VoiceOp.SEARCH_ON -> 3; VoiceOp.OPEN, VoiceOp.WIN_GO -> if (VoiceWords.known(t.s ?: "") != null) 2 else -1; VoiceOp.CLICK -> 0; else -> 1 }
        val t = VoiceTidy.spaced(words.joinToString(" ")) ?: return s
        val y = seq(clean(t), 0, emptyList(), ctx, question) ?: return s
        // 찾을 말·쓸 글 속에 "유튜브가서…", "답장좀누르고…"가 붙은 채 들어 있으면 잘못 나눈 것이다.
        fun stuck(l: List<VoiceStep>) = l.count { it.op in FREE && (it.s ?: "").split(" ", "\n").any { x -> x.length >= 6 && VoiceTidy.glued(x) } }
        if (y.none(::heavy) && stuck(y) < stuck(s)) return y
        return if (y.none(::heavy) && y.sumOf(::one) > s.sumOf(::one)) y else s
    }

    /** 그대로는 못 알아들은 말을 고쳐 읽는다(말끝 "죠"→"줘", 붙여 적힌 말 띄우기). 짐작이 섞이므로 되돌리기 어려운 일은 하지 않는다. */
    private fun repaired(words: List<String>, raw: String, ctx: VoiceContext, question: Boolean): List<VoiceStep>? {
        if (refuses(words.joinToString(" "))) return null
        VoiceTidy.spaced(words.joinToString(" "))?.let { t -> seq(clean(t), 0, emptyList(), ctx, question)?.let { return it } }
        for (t in VoiceTidy.repairs(words.joinToString(" "))) {
            val s = seq(clean(t), 0, emptyList(), ctx, question) ?: continue
            return s.takeIf { it.none(::heavy) }
        }
        return null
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
    /** 이름이 아니라 노트북에 아직 없는 일들. 비슷한 다른 일(이름으로 열기·누르기)로 바꿔 하지 않는다. */
    private val NOT_YET: List<Pair<Regex, String>> = listOf(
        Regex(".*[0-9영일이삼사오육칠팔구십백한두세네몇]+(?:초|분|시간)(?:반)?(?:뒤|후|있다|이따|지나)(?:에|가|서)?.*(?:꺼|끄기|종료|재시작|재부팅|절전|잠가|잠금|재워|알려|알람|깨워).{0,6}") to "시간을 맞춰 두고 하기",
        Regex(".*(?:[가-힣]어로|[가-힣]어)번역(?:해|해줘|해주세요|좀)?") to "번역하기",
        Regex(".+강제(?:로)?(?:종료|닫|꺼).*") to "강제로 끝내기",
        Regex(".+관리자(?:권한(?:으로|로)?|으로|로)(?:실행|열|켜|띄).*") to "관리자 권한으로 열기",
        Regex("[0-9일이삼사오육칠팔구](?:번|번째)?(?:데스크톱|데스크탑|바탕화면).{0,8}|(?:데스크톱|데스크탑)[0-9]번?.{0,8}|(?:다크|라이트|어두운|밝은|비행기|집중|성능|고성능|균형|게임|태블릿)모드(?:로|를|좀)?(?:켜|꺼|바꿔|변경|전환|해|해제|실행).{0,4}|(?:핫스팟|방해금지|방해금지모드|야간조명|블루라이트필터|배터리세이버|배터리절약|절전모드설정|셔플|반복재생|자동스크롤|화면보호기|자동회전)(?:를|을|좀)?(?:켜|꺼|실행|시작|멈춰|끝|중지|해제).{0,4}|(?:와이파이|블루투스|무선랜|인터넷연결)(?:를|을|좀)?(?:꺼|끄|끊).{0,4}|(?:화면만|모니터|디스플레이)(?:를|을|좀)?(?:꺼|끄).{0,4}") to "그 설정 바꾸기",
        Regex("(?:화면)?녹화(?:를|좀)?(?:시작|해|중지|멈춰|끝|꺼|켜|종료).{0,4}") to "화면 녹화",
        Regex("바이러스검사.*|(?:휴지통|클립보드|캐시|임시파일)(?:을|를)?(?:비워|비우|지워|정리).{0,4}") to "청소하기",
        Regex("마우스(?:를|가로)?[0-9]+.*|마우스.*[0-9]+(?:열|행|픽셀|칸).*|마우스(?:를)?(?:위|아래|왼쪽|오른쪽)(?:으로|로)[0-9]*(?:옮겨|움직여|이동해)?.{0,3}") to "마우스를 자리로 옮기기",
        Regex("[0-9]+(?:번째|번)?(?:줄|페이지|쪽|행)(?:으로|로)(?:가|이동).{0,4}") to "몇 쪽·몇 줄로 가기",
        Regex("(?:깃|git|도커|docker|얀|yarn|엔피엠|npm|피엔피엠|피아이피|pip|파이썬|노드|카고|브루|쿠버네티스|엘에스|테라폼|그레이들|메이븐)(?:정보|상태|버전|설치|피에스|풀|푸시|커밋|로그|목록|빌드|시작|테스트|업데이트|스테이터스|브랜치|이미지|컴포즈업|런|인스톨|애드|클론|체크아웃|머지|스태시|디프|패치|개발서버).*") to "터미널 명령 실행하기",
        Regex("(?:(?:컨트롤|알트|시프트|쉬프트|윈도우|컨트롤키)(?:플러스|키)?)+(?!탭|에프포|에프4|f4|디|엘|씨|시|브이|엑스|제트|젯|지|와이|에이|에스|피|비|티|더블유|더블류|알|[cvxzyaspbtwrdl]).{1,6}(?:키)?(?:눌러|누르기|쳐|키).{0,3}|(?:에프|f)(?!5|11|오|파이브|십일(?!이)|일일)(?:[0-9]{1,2}|일|이|삼|사|육|칠|팔|구|십|십일|십이)(?:키|번)?(?:을|를)?(?:눌러|누르기)?.{0,3}") to "그 단축키 누르기",
        Regex("(?:지금|현재)?(?:씨피유|cpu|램|메모리|디스크|그래픽카드|지피유|gpu)(?:사용량|온도|용량|상태|점유율|남은공간)?(?:를|을|이|가|은|는|좀)?(?:알려|보여|얼마|몇).*") to "그 정보 알려 주기",
    )
    /** 노트북에 "처음부터 다시"는 없다. */
    private val FROM_START = Regex("(?:노래|음악|영상|동영상|유튜브)?(?:을|를)?처음(?:부터|으로)(?:다시)?(?:틀어|재생|켜|돌려|보여|시작).{0,5}")
    private fun cannot(q: String): Pair<String, List<String>>? = known(q) ?: (if (FROM_START.matches(q)) "영상 처음부터 다시 틀기" to listOf("뒤로 감아") else null) ?: NOT_YET.takeIf { !has("검색|찾아|라고|알아봐|틀어|들려|써|입력|적어|타자|재생해", q) }?.firstOrNull { it.first.matches(q) }?.let { it.second to emptyList() }
    private fun known(q0: String): Pair<String, List<String>>? = listOf(q0, q0.replace("좀", "").replace(ENDING, "$1")).firstNotNullOfOrNull { q -> CANNOT.firstOrNull { it.first.matches(q) } }?.let { it.second to it.third }

    private val ENDING = Regex("(닫아|꺼|종료해|끝내)(?:줄|주|줬|봐|버)[가-힣]*$")

    /** 닫으라는데 무엇인지 말하지 않았다(맨 앞에 무엇이 있는지도 모를 때 온다). */
    private fun closesWhat(q: String): Boolean {
        val (k, f) = tail(q) ?: return false
        return (f.v == V.CLOSE || f.v == V.OFF && q.startsWith("이거")) && hit("(?:.+(?:고|서|다음|다음에|뒤에))?(?:이거|이것|여기)?(?:좀|를|을|바로|빨리)*", q.substring(0, k))
    }

    private const val AGAIN = "(?:방금거|방금한거|아까거|같은거|똑같이|그거|이거)?(?:를|을)?(?:한번더|한번만더|다시한번|다시한번더|또한번|한번더다시)(?:해|해줘|해주세요|해봐|해줄래|부탁해|만|요)?|(?:방금거|방금한거|아까거|같은거)(?:를|을)?(?:또|다시)(?:해|해줘|해주세요|해봐)|똑같이(?:또|다시)?(?:해|해줘|해주세요|해봐)|또해줘"

    private const val MORE = "(?:그거|이거|방금거|아까거)(?:좀|조금)?더(?:해|해줘|해주세요|해봐|해줄래)?|(?:아까|방금)(?:말한|시킨)(?:거|것)(?:를|을)?(?:한번더|다시|또)?(?:해|해줘|해주세요|해봐|해줄래)"
    private val AGAIN_SOFT = setOf(VoiceOp.VOL, VoiceOp.BRIGHT, VoiceOp.SCROLL, VoiceOp.SCROLL_LINES, VoiceOp.SCROLL_PAGES, VoiceOp.ZOOM, VoiceOp.ZOOM_SET, VoiceOp.SEEK, VoiceOp.SPEED, VoiceOp.SPEED_SET, VoiceOp.MOUSE_MOVE)
    const val NOT_FROM_MEMORY = "그 일은 기억만으로 다시 하지 않아요. 무엇을 할지 똑똑히 말해 주세요."

    private const val STOP_LISTEN =
        "(?:이제|음성|말로)?(?:말로(?:조작|하기)|음성(?:명령|인식|조작)|마이크|듣기|듣는거)(?:을|를|은|는)?(?:이제)?(?:그만|꺼|꺼줘|꺼주세요|끄기|꺼라|종료|종료해|종료해줘|끝|끝내|끝내줘|중지|중지해줘|멈춰|멈춰줘|그만해|그만해줘|그만하자|그만할래)" +
            "|(?:이제)?(?:그만들어|그만들어줘|그만듣기|그만들어도돼|듣지마|듣지마세요|듣지말아줘|그만좀들어)"
    private const val CANCEL =
        "(?:아니|아니야|아냐)?(?:취소|취소해|취소해줘|취소해주세요|취소할게|그만|그만해|그만해줘|그만하자|됐어|됐어요|중단|중단해|중단해줘|하던거멈춰|하던거멈춰줘|하던거그만|다취소|전부취소|스탑해)" +
            "|(?:종료|끄기|끄는거|재시작|다시시작|재부팅|시스템종료|컴퓨터종료|노트북종료|컴퓨터끄기|노트북끄기|방금거|방금한거|하던거|명령)(?:를|을)?취소(?:해|해줘|해주세요)?"
    private const val HALT = "(?:잠깐)?(?:멈춰|멈춰줘|멈춰라|멈추기|멈춰주세요|정지|정지해|정지해줘|중지|중지해|중지해줘|스톱|스탑)" +
        "|(?:이제)?(?:그만(?:내려|올려)|스크롤(?:그만|멈춰))(?:줘)?"

    // ── 다듬기 ──

    private val FILLER_HEAD = setOf("아", "어", "음", "흠", "자", "야", "저기", "저기요", "이제", "그럼", "그러면", "좀", "빨리", "얼른", "일단", "먼저", "우선", "바로", "혹시", "그냥", "네", "응", "그래", "오케이", "노트북에서", "컴퓨터에서", "노트북에", "컴퓨터에", "노트북으로", "컴퓨터로", "지금", "있잖아", "미안한데", "그리고", "아니", "있지", "오키", "그니까", "그러니까", "이제는", "얘", "맞다", "잠깐만", "잠깐", "잠시만", "죄송한데", "미안하지만", "죄송하지만", "부탁인데", "여기서", "이번에는", "이번엔", "이번에", "가능하면", "괜찮으면", "되면", "에이", "아이고", "어디", "보자", "좋아", "좋았어", "자자", "뭐냐", "뭐더라", "뭐지", "여보세요", "헤이", "컴퓨터야", "노트북아", "그거", "하나만", "빨랑", "후딱", "어서", "당장", "제발", "참", "글쎄", "거시기", "에", "가만", "저기요", "컴터야", "오케이", "옳지", "됐고", "그건", "근데", "그런데", "그다음에", "그다음", "다음에는")
    /** 뒤에 할 일이 따로 있을 때만 군말인 것: "그거 눌러", "컴퓨터 꺼"에서는 군말이 아니다. */
    private val LEAN = setOf("그거", "하나만", "여기서", "보자", "어디", "좋아", "참", "이번에", "맞다", "잠깐", "그건")
    /** 받아쓸 글에서도 떼는 부름말. */
    private val ADDRESS = setOf("음", "어", "흠", "저기", "저기요", "있잖아", "오케이", "일단", "그러니까", "여보세요", "헤이", "컴퓨터야", "노트북아", "노트북에서", "컴퓨터에서", "노트북에", "컴퓨터에", "노트북으로", "컴퓨터로")
    private val FILLER_TAIL = setOf("좀", "빨리", "얼른", "지금", "당장", "바로", "제발", "응", "요", "어", "알겠지", "알았지", "오케이", "그냥", "쫌", "고마워", "고마워요", "고맙다", "감사합니다", "감사해요", "감사", "땡큐", "부탁이야", "부탁이에요", "알았어", "알겠어", "플리즈", "어서", "이제", "후딱", "빨랑", "그럼", "응응", "됐지", "오키")

    /** 자주 잘못 받아 적히는 꼴을 바로잡고, 문장부호를 떼고, 앞뒤 군말을 뗀 낱말들. */
    private fun clean(raw: String, whole: Boolean = false): List<String> {
        var t = raw.trim().replace(rx("[\"'“”‘’…~!?]+"), " ").replace(rx("[.,](?=\\s|$)"), " ")
        for ((a, b) in TYPO) t = t.replace(a, b)
        var w = t.split(rx("\\s+")).filter { it.isNotEmpty() }
        if (!whole) w = VoiceTidy.unglue(VoiceTidy.unstick(w))
        // "켜 줘 부탁해"의 부탁해. "검색 부탁해"는 시키는 말이다.
        while (w.size > 2 && hit("부탁(?:해|해요|드려요|드립니다|할게)?", w.last()) && has("(?:줘|줘요|주세요|봐|줄래)$", w[w.size - 2])) w = w.dropLast(1)
        val wait = rx("^(?:\\S{1,2} )?가만(?: ?있어)? ?(?:봐|보자|있자)[ ,]+(?=\\S)")
        w.joinToString(" ").let { x -> wait.find(x)?.let { m -> w = x.substring(m.range.last + 1).split(" ") } }
        fun filler(x: String) = x in FILLER_HEAD && (x !in LEAN || w.size > 2 && tail(w[1])?.first != 0)
        while (w.size > 1 && ((if (whole) w[0] in ADDRESS else filler(w[0])) && !w[1].startsWith("감") && !(w[0] == "바로" && has("^가기", w[1])) && !(w[0] == "여기서" && has("찾아|찾기|찾고|검색", w.joinToString(""))) && !(w[0] == "지금" && has("^(?:뜨는|나오는|인기|유행|핫한|잘나가는|상영|방송|방영|몇|뭐|무슨|어떤)", w[1])) && !(w[0] == "네" && has("^(?:번|개|칸|시)", w[1])) || !whole && (w[0] == "그" || w[0] == "저") && !VoiceTidy.pointing(w[1]) && !hit("(?:버튼|단추|아이콘|링크|글|영상|메뉴|칸|그림|게시물|게시글|기사|썸네일)(?:을|를)?", w[1]))) w = w.drop(1).let { if (whole) it else VoiceTidy.unstick(it) }
        // "좀 이따 말고 지금 …"
        if (!whole) rx("^(?:좀 )?(?:이따가?|나중에) 말고 (?:지금 |바로 |당장 )*(?=\\S)").find(w.joinToString(" "))?.let { m -> w = w.joinToString(" ").substring(m.range.last + 1).split(" ") }
        // "크롬 말고 엣지 열어", "이번 곡 말고 다음 거": 앞의 것은 버린다. "열지 말고"는 다르다.
        if (!whole) rx("^(?:\\S+ ){0,2}\\S*?[^지\\s] ?말고 (?=\\S+ \\S)").find(w.joinToString(" "))?.let { m -> if (!has("지 ?말고|좀 ?말고", m.value)) w = w.joinToString(" ").substring(m.range.last + 1).split(" ") }
        while (w.size > 1 && w.last() in FILLER_TAIL) w = w.dropLast(1)
        if (!whole && quoted(w.joinToString(" ")) == null) w = VoiceGist.of(w.joinToString(" ")).split(" ")
        return w
    }

    private val TYPO: List<Pair<Regex, String>> = listOf(
        Regex("(?<=라고) (?:(?:좀|하나|한 줄|한줄|한번|짧게) )+(?=써|적|쳐|입력|타이핑)") to " ", Regex("뒤로 과(?= )") to "뒤로 가", Regex("구롬(?= )") to "크롬",
        Regex("뒤러(?= ?가)") to "뒤로", Regex("나춰|낫춰") to "낮춰", Regex("즐여") to "줄여", Regex("[먐멈]처|먐춰") to "멈춰", Regex("볼름|볼룜|볼름") to "볼륨", Regex("스크로(?= )") to "스크롤", Regex("붙어 ?넣기|붙여 ?넣키") to "붙여넣기", Regex("붙여 ?너어") to "붙여넣어",
        Regex("스크린 ?샤(?=\\s|$)") to "스크린샷", Regex("검색 ?(?:케|캐|헤) ?(?=줘|주)") to "검색해 ", Regex("(?<=해|어|아|려|여|켜|꺼) ?조$") to " 줘", Regex("(크롬|유튜브|네이버|메모장)으(?=\\s|$)") to "$1", Regex("(텝|탭|창) 다자(?= |$)") to "탭 닫아", Regex("(?<=뒤로 가|앞으로 가)죠$") to " 줘",
        Regex("(?:그롬|크럼|크론|크름)(?= ?(?:창|탭|브라우저|시크릿|을|으로|에서|다른|최소|최대|닫|열|켜|꺼|띄))") to "크롬", Regex("크릭|클맄") to "클릭", Regex("홈패이지|홈폐이지") to "홈페이지", Regex("음소꺼") to "음소거",
        Regex("놀러(?= ?(?:줘|주|줄|봐|저|죠))") to "눌러", Regex("네려(?=$|\\s|줘|주|줄|봐)") to "내려", Regex("여러(?= ?(?:줘|주|줄|봐|줬))") to "열어", Regex("(?<=^|\\s)껴(?= ?(?:줘|주|줄|자|봐|놔))") to "켜",
        Regex("(?<=[가-힣]) ?(?:저|죠|조)라(?=$|\\s)") to " 줘라", Regex("(?<=(?:러|려|아|어|해|여|켜|꺼|와|워|가)) (?:저|죠|조)(?= 그리고)") to " 줘",
        Regex("(?<=새로운 |빈 |새 |첫 |번째 |마지막 )탑(?=$|\\s|을|으로)") to "탭", Regex("(?<=^|\\s)탑(?= ?(?:닫|하나|두 |세 |을|으로|좀|꺼|없애))") to "탭",
        Regex("여러서(?=\\s|$)") to "열어서", Regex("(^|\\s)껴(서|고)(?=\\s|$)") to "$1켜$2", Regex("(닫았던|닫은|지금|이|새|다음|이전|옆|모든|보던|보는|있는) ?(?:탑|텝|태브|탭브)(?=\\s|$|을|으로)") to "$1 탭",
        Regex("(?i)you ?tube(?!\\.)") to "유튜브", Regex("유투브|유트브|유튜부|유튭 브|유튭(?!브)|유투부") to "유튜브", Regex("(^|\\s)(새 ?|다음 ?|이전 ?|옆 ?|앞 ?)?(텝|태브|탭브|테브)(?=\\s|$|을|를|으로)") to "$1$2탭",
        Regex("여러 ?(줘|주세요|줄래)") to "열어 $1", Regex("탭 ?(달아|다다|다아)(?=\\s|$)") to "탭 닫아", Regex("창 ?(달아|다다|다아)(?=\\s|$)") to "창 닫아",
        Regex("새로 ?고침|세로 ?고침|새로 ?고치기") to "새로고침", Regex("전채 ?화면|전체 ?하면") to "전체 화면", Regex("캡쳐|켑처|캡쳐") to "캡처", Regex("스크린 ?샷|스크린 ?샵") to "스크린샷",
        Regex("번째 ?(?:꺼|껄|걸|께)(?=\\s|$|를|로)") to "번째 거", Regex("검색 (?=(?:[0-9]{1,2}|첫|두|세|네|다섯) ?번째)") to "검색해서 ",
        // "구글에서 유튜브 검색 1번째": 누르라는 말을 빠뜨렸다. 몇 번째로 말이 끝날 때만이다.
        Regex("(?<=\\S (?:검색해서|검색하고) )((?:[0-9]{1,2}|첫|두|세|네|다섯) ?번째)(?: ?(?:거|것|영상|동영상|결과|링크))?$") to "$1 거 눌러 줘",
        Regex("(째|[0-9]번|첫번|[일이삼사오]번) 꺼(?=\\s|$|를|로)(?! ?(?:줘|주))") to "$1 거", Regex("볼륨|볼룸|보륨") to "볼륨", Regex("컨트럴|콘트롤") to "컨트롤", Regex("줘용|줘여") to "줘",
        Regex("검섹") to "검색", Regex("검색 ?헤") to "검색해",
    )

    /** 띄어쓰기를 뺀 글자 [k]개까지의 원래 글. */
    private fun head(s: String, k: Int): String {
        var c = 0
        for (i in s.indices) { if (c == k) return s.substring(0, i).trim(); if (!s[i].isWhitespace()) c++ }
        return s.trim()
    }

    // ── 이어 말하기 ──

    private val CONJ = setOf("그리고", "그다음", "그다음에", "그런다음", "그런다음에", "그러고", "그러고나서", "그리고나서", "그담에", "이어서", "그다음엔", "그리고는", "또")
    private val NOT_LINK = Regex("^(싶|놓은|놓|둔 |둔$|논 |있|없|계시|말고|나니|난|보니|봤|왔|갔|했|나왔|줘|주세요|줄래|줄 |주고|주라|주시|주실|주겠|줬)")

    /** 낱말 [i]부터 끝까지를 단계로. 다 안 풀리면 null. */
    private fun seq(w: List<String>, i: Int, prev: List<VoiceStep>, ctx: VoiceContext, question: Boolean): List<VoiceStep>? {
        if (prev.size > VoiceMessages.MAX_STEPS) return null
        val rest = w.subList(i, w.size)
        val whole = rest.joinToString(" ")
        // "탭 닫아라고 써": 따옴표 친 말이 통째로 명령이면 나누지 않고 그대로 쓴다.
        val said = quoted(whole)
        if (said != null && prev.isEmpty()) {
            val inner = seq(clean(said), 0, emptyList(), ctx.copy(front = ctx.front ?: "메모장"), false)
            if (inner != null && inner.first().op !in OPENERS && !(inner.size > 1 && inner.first().op == VoiceOp.MOUSE)) return listOf(VoiceStep(VoiceOp.TYPE, said))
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
            // "열고 나서 음 그 …": 앞 명령을 끝맺은 뒤의 군말은 뒤 이름이나 글에 붙이지 않는다.
            if (sq.endsWith("고") && next + 1 < w.size) when {
                w[next] in setOf("나서", "나서는", "나서도", "나면", "나니까") -> { next++; linked = true }
                w[next] == "난" && hit("(?:다음|뒤|후|담)(?:에|에는|엔)?", w[next + 1]) && next + 2 < w.size -> { next += 2; linked = true }
            }
            while (next + 1 < w.size && (w[next] in VoiceTidy.HUM || w[next] in CONJ || w[next] in setOf("저기", "이제", "바로", "얼른", "빨리", "일단", "지금", "곧바로", "좀") && quoted(w.subList(next, w.size).joinToString(" ")) == null || (w[next] == "그" || w[next] == "저") && !VoiceTidy.pointing(w[next + 1]))) next++
            if (next + 1 < w.size && w[next] in setOf("거기서", "거기에서", "거기에다", "거기에다가", "여기서")) next++
            if (NOT_LINK.containsMatchIn(w[next])) continue
            val a = clause(seg.joinToString(" "), prev, ctx, false) ?: continue
            // "검색해서 보여 줘"의 보여 줘는 검색 결과를 말한다.
            if (a.last().op in SEARCHES && hit("(?:결과)?(?:를|좀)?(?:보여|알려|띄워)(?:줘|줘요|줘봐|주세요|줄래|봐|주라)?", w.subList(next, w.size).joinToString(""))) return a
            val b = seq(w, next, a, ctx, question) ?: continue
            val mine = a.drop(if (merged(prev, a)) prev.size - 1 else prev.size)
            val tail = b.drop(a.size - (if (b.size < a.size || b.subList(0, a.size) != a) 1 else 0))
            if (bare && !linked) {
                // "소리 줄여 전체 화면"처럼 잇는 말이 없으면 자유로운 글이 없을 때만, 또는 아는 것을 연 뒤에만 나눈다.
                val opened = mine.firstOrNull()?.let { it.op == VoiceOp.OPEN && VoiceWords.known(it.s ?: "") != null } == true
                // "… 줘"로 분명히 끝맺었으면 뒤에는 찾을 말이 와도 된다.
                val ended = has("(?:줘|주세요|줄래|줘요)$", sq) && mine.none { it.op in FREE }
                if (!opened && !ended && (mine + tail).any { it.op in FREE }) continue
            }
            // "문 열고 나갔다라고 써": 모르는 것을 '열고'는 받아쓸 글로 본다.
            if (said != null && sq.endsWith("고") && mine.any { it.op == VoiceOp.OPEN && VoiceWords.known(it.s ?: "") == null }) continue
            return b
        }
        return clause(whole, prev, ctx, question)
    }

    /** 되돌리기 어려운 단계(끄기·다시 시작·재우기·잠그기·창 닫기·탭 모두 닫기). */
    fun heavy(s: VoiceStep): Boolean = s.op in HEAVY || s.op == VoiceOp.TIMER && s.s != "screen"

    /**
     * 되돌리기 어려운 일을 정말 시키는 말인가. 영상·안내 방송의 말투("종료하세요", "종료합니다")와 "끄자·끝내자"는 아니다.
     * 이름을 대고 닫을 때는 "닫아·꺼·종료해"처럼 시켜야 하고, 그 이름이 아는 프로그램이거나 지금 열린 창이어야 한다("숙제 끝내", "경기 종료").
     */
    private fun orders(seg: String, s: List<VoiceStep>, ctx: VoiceContext, prev: List<VoiceStep>): Boolean {
        val q = seg.replace(" ", "").lowercase()
        if (has("(?<!주)세요$|(?<!주십|주)시오$|(?<!겠습)니다$|자$", q) || has("끝내[가-힣]*$", q) && !(has("끝내(?:줘|줘요|주세요|줄래)$", q) && s.any { it.op == VoiceOp.WIN_CLOSE && it.s != null && VoiceWords.known(it.s)?.type == Type.APP }) || VoiceWords.soft(q)) return false
        if (q.endsWith("종료") && s.any { it.op == VoiceOp.WIN_CLOSE && it.s == null }) return false // "프로그램 종료"는 안내 글이나 방송에도 나온다
        if (has("(?:종료|닫기)$", q) && s.any { it.op == VoiceOp.TAB_CLOSE_ALL }) return false
        val x = s.firstOrNull { it.op == VoiceOp.WIN_CLOSE && it.s != null }?.s ?: return true
        val k = VoiceWords.key(x)
        return VoiceWords.known(x) != null || k.length >= 2 && ctx.windows.any { VoiceWords.key(it).contains(k) } || prev.any { it.s == x }
    }

    private val HEAVY = setOf(VoiceOp.SHUTDOWN, VoiceOp.RESTART, VoiceOp.SLEEP, VoiceOp.LOCK, VoiceOp.WIN_CLOSE, VoiceOp.TAB_CLOSE_ALL)
    private val OPENERS = setOf(VoiceOp.OPEN, VoiceOp.URL, VoiceOp.WIN_GO, VoiceOp.TAB_NEW, VoiceOp.TAB_GO, VoiceOp.CLICK, VoiceOp.CLICK_N, VoiceOp.WIN_NEW, VoiceOp.WIN_PRIVATE, VoiceOp.MARK, VoiceOp.CLICK_NEAR, VoiceOp.CLICK_COLOR)
    private val FREE = setOf(VoiceOp.SEARCH, VoiceOp.SEARCH_ON, VoiceOp.TYPE, VoiceOp.FIND, VoiceOp.OPEN, VoiceOp.CLICK, VoiceOp.CLICK_NEAR, VoiceOp.TRANSLATE)

    /** "새 탭에 네이버 열어"의 앞부분. */
    private fun newTabThen(seg: List<String>, next: String): VoiceStep? =
        if (next.lowercase() !in VoiceWords.forms && next !in setOf("좀", "하나", "한") && !hit("(?:켠|연|만든|띄운|추가한|킨)", next) && !hit("(?:${VoiceWords.NATIVE_RE}|\\d+)(?:개|번)?|만들.*|추가.*", next) && hit("새(?:로운)?탭(?:에|에서|에다|에다가|으로)?", seg.joinToString(""))) VoiceStep(VoiceOp.TAB_NEW) else null

    /** 앞에서 연 곳과 검색이 한 단계로 합쳐졌는가. */
    private fun merged(prev: List<VoiceStep>, now: List<VoiceStep>) = prev.isNotEmpty() && (now.size < prev.size || now.subList(0, prev.size) != prev)

    /** [prev] 뒤에 조각 하나를 붙인 전체 단계. */
    private fun clause(seg0: String, prev: List<VoiceStep>, ctx: VoiceContext, question: Boolean): List<VoiceStep>? {
        val seg = hurry(if (quoted(seg0) != null) seg0 else VoiceGist.of(seg0))
        (more(seg0, prev, ctx, question) ?: if (seg != seg0) more(seg, prev, ctx, question) else null)?.let { return prev + it }
        val s = Clause(if (quoted(seg) != null) seg else VoiceTidy.plain(seg), prev, ctx, question).read().also { if (it != null && it.any(::heavy) && !orders(seg, it, ctx, prev)) return null }
            ?: loosely(seg, prev, ctx, question) ?: return null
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

    /** [VoiceMore]에 있는 일이면 그것. */
    private fun more(seg0: String, prev: List<VoiceStep>, ctx: VoiceContext, question: Boolean): List<VoiceStep>? {
        if (quoted(seg0) != null) return null
        for (seg in listOf(seg0, VoiceTidy.plain(seg0)).distinct()) {
            val q = seg.replace(" ", "").lowercase()
            if (q.isEmpty() || has("(?:시오|세요)$", q) && !has("(?:주|누르)세요$", q)) return null // 설명서 말투
            val t = tail(q)
            if (question && t?.second?.asks != true) VoiceMore.read(q, 0, V.NONE, "", seg, prev, ctx).let { return it } // 물음은 물어보는 일만
            val k = t?.first ?: q.length
            VoiceMore.read(q, k, t?.second?.v ?: V.NONE, head(seg, k), seg, prev, ctx)?.let { return it.takeIf { s -> s.none(::heavy) || orders(seg, s, ctx, prev) } }
        }
        return null
    }

    /** 동사 바로 앞의 군말을 뺀다. 이름씨+해("최소화 해") 앞도 본다. */
    private fun hurry(seg: String): String {
        val w = seg.split(" ").toMutableList()
        if (w.size < 3 || w.none { it in VoiceTidy.HASTE }) return seg
        val q = w.joinToString("").lowercase()
        val (k, f) = tail(q) ?: (q.length to null)
        var c = 0
        var at = w.size
        for (i in w.indices) { if (c + w[i].length > k) { at = i; break }; c += w[i].length }
        if (f == null) at = w.size - 1
        fun drop(i: Int): Boolean {
            if (i < 1 || w[i] !in VoiceTidy.HASTE || (w[i] == "하나" || w[i] == "하나만") && hit(".*(?:창|탭)", w[i - 1]) || w[i] == "빨리" && (f == null || f.v in setOf(V.WIND, V.PLAY, V.REPLAY, V.DO) && !hit("(?:검색|저장|실행|복사|종료|클릭|재시작)", w.getOrElse(i + 1) { "" }.take(3).removeSuffix("해")))) return false
            w.removeAt(i); return true
        }
        while (drop(at - 1)) at--
        if (f?.v == V.DO && at in 2 until w.size && w.take(at).sumOf { it.length } == k) while (w[at - 2] !in setOf("그", "저", "음", "어", "막", "이제", "지금") && drop(at - 2)) at--
        return w.joinToString(" ")
    }

    /** 군말·토씨를 빼고 다시 읽는다. 찾을 말·쓸 글이 든 일은 "좀"만 뺀 꼴까지만 믿는다. */
    private fun loosely(seg: String, prev: List<VoiceStep>, ctx: VoiceContext, question: Boolean): List<VoiceStep>? {
        if (" 좀 " in seg) VoiceTidy.plain(seg.replace(" 좀 ", " ")).let { x -> Clause(x, prev, ctx, question).read()?.let { return it.takeIf { s -> s.none(::heavy) || orders(x, s, ctx, prev) } } }
        if (quoted(seg) != null) return null
        for (x in VoiceTidy.loose(seg, bare = tail(seg.replace(" ", "")) == null)) {
            val s = Clause(x, prev, ctx, question).read() ?: continue
            if (s.any { it.op in FREE && it.op != VoiceOp.CLICK && (it.op != VoiceOp.OPEN || VoiceWords.known(it.s ?: "") == null) }) continue
            if (s.any(::heavy) && !orders(x, s, ctx, prev)) continue
            return s
        }
        return null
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
        body = VoiceTidy.unhurried(body).removeSuffix("좀").replace(rx("(?:타자|타이핑|글자로|글로|키보드로)(?:를|을)?$"), "").removeSuffix("좀")
        // "안녕 이렇게 써 줘"
        if (body.length > 4 && body.endsWith("이렇게")) body = body.removeSuffix("이렇게").let { b -> if (has("(?:라고|라구)$", b)) b else return head(seg, b.length).takeIf { it.isNotEmpty() } }
        // "만나자고 써 줘", "좋다고 적어 줘"도 옮겨 적을 말이다.
        val m = rx("(?:이라고|라고|라구|이라구)$|(?<=[가-힣](?:자|다|냐))고$").find(body) ?: return null
        val at = body.length - m.value.length
        if (at == 0) return null
        val withI = m.value.startsWith("이")
        // "안녕이라고"는 안녕, "고양이라고"는 고양이, "오이라고"는 오이.
        val keepI = withI && (!batchim(body[at - 1]) || has(KEEP_I, body.substring(0, at)))
        return head(seg, if (keepI) at + 1 else at).takeIf { it.isNotEmpty() }
    }

    /** 받침 뒤의 '이'가 낱말의 것인 말. */
    private const val KEEP_I = "(?:고양|호랑|어린|원숭|지팡|떡볶|늙은|젊은|목걸|손잡|같|많|깊|높|넓|계란말|김말|옷걸|책꽂|멍멍|야옹|달팽|올챙|거북|곰탱|꼬맹|쟁|장난꾸러기맹)$"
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
            if (q.isEmpty() || has("(?<!주)십시오$|(?<!주십|주)시오$", q)) return null // 설명서 말투
            info(q)?.let { return it }
            loud(q)?.let { return it }
            val t = tail(q)
            if (t != null && (t.second.v == V.TELL || t.second.v == V.SHOW || t.second.v == V.DO)) trim(q.substring(0, t.first)).removeSuffix("확인").let { b -> (info(b) ?: info(b + "알려줘"))?.let { return it } }
            // "유튜브 열어?"는 물음, "열어 줄래?"는 시킴.
            if (question && t?.second?.asks != true) return null
            typing(t)?.let { return it }
            if (quoted(seg) != null) return null
            if (hit(".*(?:더블|두번)클릭하세요", q)) return null // 영상 속 설명
            inNewWindow()?.let { return it }
            if (t == null || t.second.v == V.DO) trim(if (t == null) q else q.substring(0, t.first)).let { b -> if (has("(?:빠르게|빨리|느리게|천천히)재생$", b)) extra(b.removeSuffix("재생"), V.REPLAY)?.let { return it } }
            // "영상 천천히 틀어 줘"는 찾을 제목이 아니라 빠르기다.
            if (t?.second?.v == V.PLAY) { val b = trim(q.substring(0, t.first)); if (hit("(?:다음|담|이전|전)(?:거|것|걸|걸로|거로)?|이어서", b)) media(b, V.PLAY)?.let { return it } }
            if (t?.second?.v == V.PLAY) extra(trim(q.substring(0, t.first)), V.PLAY)?.let { return it }
            searching(t)?.let { return it }
            inApp()?.let { return it }
            if (t != null) read(q.substring(0, t.first), t.second.v, t.first)?.let { return it }
            read(q, V.NONE, q.length)?.let { return it }
            searchFirst()?.let { return it }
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
                if (m.value == "바로" && VoiceWords.known(s.dropLast(1)) != null) return s // "캔바로 들어가"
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
            val speech = (f?.polite == true || f?.kind == Kind.LINK) && has("(?:요|니다|니까|안녕|사랑해|미안해|고마워|축하해|할게|했어|었어|았어)$", body) && !has("(?:이거|그거|저거|제발|좀)$", body)
            if (!sure && !speech && !hit("숫자 ?[0-9]+", body) && prev.none { it.op in OPENERS } && place(body)?.let { it.size > 1 || it[0].op != VoiceOp.TYPE } != true) return null
            if (has("비밀번호|패스워드|암호|코드|인증|아이디|이름을|번호를|^(?:여기|이거|그거|저거|뭐|뭘)(?:에|에다|를|을|좀)?(?: |$)", body)) return null
            val p = place(body) ?: return null
            val last = p.last().s ?: return null
            if (last.length > 1 && has("(?:을|를|에|에다|에다가)$", last) || last.length < 2) return null
            return p
        }

        /** "메모장에 안녕이라고"처럼 쓸 곳이 앞에 있으면 거기를 먼저 연다. */
        private fun place(text0: String): List<VoiceStep>? {
            // "여기에 …라고 써 줘", "글자로 …라고 써 줘"의 앞말은 쓸 글이 아니다.
            val text = rx("^(?:(?:음|어|아|그|저|자|야|저기|이제|아니|일단|그럼|그러면|지금|빨리|좀|있잖아|오케이|네|저기요|그리고) )*(?:음|어|아|자|야)?(?:(?:여기|거기|요기|이 ?칸|이 ?자리|빈 ?칸|입력 ?칸)(?:에다가|에다|에|다가|다)|글자로|글로|타자로|키보드로) ?(?:좀 |이렇게 )?(?=\\S)").replace(text0, "")
            rx("^(?:숫자|번호) ?([0-9][0-9 .\\-]*)$").matchEntire(text)?.let { return st(VoiceOp.TYPE, it.groupValues[1].trim()) }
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

        /** "검색 강릉 맛집", "검색해 줘 잡채 만드는 법": 시키는 말이 앞에 온 것. */
        private fun searchFirst(): List<VoiceStep>? {
            val m = rx("^(?:(인터넷|구글|네이버|유튜브)(?:에서|에) )?(?:검색|검색해|검색하기|검색해서|찾아)(?: ?(?:좀|줘|줘요|주세요|봐|줄래|주라|죠|저|져))* (\\S.*)$").matchEntire(seg) ?: return null
            val x = query(m.groupValues[2])
            if (tail(x.replace(" ", ""))?.let { it.second.v != V.NONE && it.first == 0 } == true || hit("(?:봤.*|보니.*|봐도|볼까|봐야.*|보면|봤자|창|칸|란|결과|기록|어|엔진|버튼|해|하|안|이|을|를|기능|사이트|할|할수|하는거|하는것|됐어|돼|되|가능|완료|끝|중)(?:을|를|에|에서|로|으로|은|는|이|가)?", x.split(" ")[0]) || !queryOk(x, false)) return null
            val site = m.groupValues[1].takeIf { it.isNotEmpty() && it != "인터넷" }
            return if (site != null) st(VoiceOp.SEARCH_ON, site + "\n" + x) else st(VoiceOp.SEARCH, x)
        }

        private fun searching(t: Pair<Int, VoiceWords.Form>?): List<VoiceStep>? {
            val f = t?.second
            var play = false
            var needSite = false
            val k = when (f?.v) {
                V.FIND -> { needSite = !f.polite && !f.asks && f.kind == Kind.END && head(seg, t.first).trim().split(" ").size < 2 && prev.lastOrNull()?.let { it.op == VoiceOp.OPEN && VoiceWords.known(it.s ?: "")?.search == true } != true; t.first }
                V.PLAY, V.TELL, V.SHOW, V.HIT -> t.first
                else -> {
                    // "검색해서"의 검색, 말끝이 없는 "검색"
                    val b = if (f?.v == V.DO) q.substring(0, t.first) else q
                    val m = rx("(?:검색|서치|재생)$").find(b.replace(rx("(?:을|좀|한번|한번만|바로|빨리)+$"), "")) ?: return null
                    if (m.value == "재생") play = true
                    m.range.first
                }
            }
            if (f?.v == V.PLAY) play = true
            if (play && has("(?:그만|이제그만)$", q.substring(0, k))) return null
            if (f?.v == V.FIND && q.substring(0, k).let { it.endsWith("탭") || it.endsWith("탭을") || it.endsWith("창") }) return null
            var body = head(seg, k)
            if (body.isEmpty()) return null
            if (has("에 ?(?:대해|대해서|관해|관해서)$", body)) needSite = false
            // "검색창에 고양이 쳐 줘", "주소창에 네이버 닷컴 쳐 줘"
            if (f?.v == V.HIT && hit("(?:.*)(?:검색창|검색칸|검색란|주소창|주소칸)(?:에|에다|에다가)", body.split(" ").take(3).let { w -> (1..w.size).map { w.take(it).joinToString("") }.firstOrNull { rx("(?:창|칸|란)(?:에|에다|에다가)$").containsMatchIn(it) } ?: "" })) return place(body)
            if (f?.v == V.SHOW) rx("^(.+?)에서 (.+)$").matchEntire(body)?.let { m ->
                val x = query(m.groupValues[2])
                val y = x.replace(" ", "")
                val k = VoiceWords.known(m.groupValues[1])
                if (k?.type == Type.SITE && queryOk(x, true) && !hit("(?:$ORD_IN|다음|이전|이|그|저)?(?:거|것|$OBJ)?|.*(?:탭|창|화면|페이지|메뉴|목록|댓글|설명|설정)", y)) return onSite(k, x, false)
            }
            // "유튜브 열어서 뉴스 생방송 보여 줘"
            if (f?.v == V.SHOW && f.polite) prev.lastOrNull()?.takeIf { it.op == VoiceOp.OPEN && VoiceWords.known(it.s ?: "")?.search == true }?.let {
                val x = query(body)
                if (queryOk(x, true) && VoiceWords.known(x) == null && !hit("(?:$ORD_IN|다음|이전|이|그|저|맨)?(?:거|것|$OBJ)?|.*(?:탭|창|화면|페이지|메뉴|목록|댓글|설명|설정|자막|위|아래|위로|아래로|결과)", x.replace(" ", ""))) return st(VoiceOp.SEARCH, x)
            }
            if (f?.v == V.TELL || f?.v == V.SHOW) {
                return if (has("(?:날씨|환율|주가|뉴스|맛집|순위|뜻|가는 ?길|경기 ?결과|시세)$", body.trimEnd().removeSuffix("좀").trim()) && queryOk(body, false)) st(VoiceOp.SEARCH, query(body)) else null
            }
            // "네이버 검색창에 … 검색해 줘"
            rx("^(?:(.+?) ?)?(?:검색창|검색칸|검색란|주소창|주소칸)(?:에서|에다가|에다|에) ?(\\S.*)$").matchEntire(body)?.let { m ->
                val x = query(m.groupValues[2])
                if (!queryOk(x, true)) return null
                if (m.groupValues[1].isEmpty()) return st(VoiceOp.SEARCH, x)
                return VoiceWords.heard(m.groupValues[1])?.let { onSite(it, x, play) }
            }
            // 이 페이지 안에서 찾기
            rx("^(?:이 ?|현재 ?|지금 ?)?(?:페이지|문서|화면|글|본문)(?: ?안)?(?:에|에서|서) +(.+?)(?:이|가)? ?있는지$").matchEntire(body)?.let { m -> return query(m.groupValues[1]).takeIf { queryOk(it, true) }?.let { st(VoiceOp.FIND, it) } }
            rx("^(?:이 ?|현재 ?|지금 ?)?(?:페이지|문서|본문|화면|글|여기)(?: ?안)?(?:에서|서) +(.+)$").matchEntire(body)?.let { m ->
                return if (play) null else query(m.groupValues[1]).takeIf { queryOk(it, true) }?.let { st(VoiceOp.FIND, it) }
            }
            site(body, loose = f?.v != V.HIT && prev.lastOrNull()?.let { it.op == VoiceOp.OPEN && VoiceWords.known(it.s ?: "")?.search == true } != true, play)?.let { (site, rest) ->
                if (play && hit("(?:$ORD_IN)(?:거|것|영상|동영상|노래|곡|결과)?(?:을|를)?", rest.replace(" ", ""))) return null
                if (play && hit("(?:다음|이전)?$OBJ(?:을|를)?|다시|계속|이어서", rest.replace(" ", ""))) return null
                val x = query(rest)
                if (!queryOk(x, true)) return null
                return onSite(site, x, play)
            }
            if (f?.v == V.HIT || needSite) return null
            if (play) {
                // "아이유 노래 틀어 줘": 영상·노래는 유튜브에서 찾는다. 아는 이름("유튜브 틀어")이나 "노래 틀어"는 여기서 다루지 않는다.
                val x = query(body)
                VoiceWords.heard(x)?.takeIf { VoiceWords.known(x) == null && it.type == Type.SITE }?.let { return st(VoiceOp.OPEN, it.name) }
                if (hit("(?:음악|노래)(?:소리)?(?:좀|더|조금)*(?:크게|작게)", x.replace(" ", ""))) return null // 소리를 키우라는 말
                if (VoiceWords.known(x) != null || !has("(?:노래|음악|영상|뮤비|뮤직비디오)$", x) && !(f != null && titleOk(x))) return null
                if (has("^(?:이 ?중|여기|위에서|아래에서|$ORD_IN(?:로|에)?(?:있는|나온|뜬|보이는))", x.replace(" ", "")) || hit("(?:이|그|저|다음|이전|다른|아무|지난|첫|마지막|방금|아까|$ORD_IN)?(?:거|)$OBJ|(?:다시|계속|이어서)", x.replace(" ", "")) || !queryOk(x, false)) return null
                return st(VoiceOp.SEARCH_ON, "유튜브\n$x") + (if (ctx.playFirst) st(VoiceOp.CLICK_N, n = 1) else emptyList())
            }
            if (f?.v == V.FIND && has("(?:^|\\s|내)(?:폰|핸드폰|휴대폰|지갑|열쇠|리모컨|양말|가방|안경|사람|엄마|아빠|답|방법)(?:을|를|좀| )*$", body)) return null
            body = query(body)
            return if (queryOk(body, false)) st(VoiceOp.SEARCH, body) else null
        }

        private fun onSite(site: VoiceWords.Known, x: String, play: Boolean): List<VoiceStep>? {
            val more = if (play && ctx.playFirst) st(VoiceOp.CLICK_N, n = 1) else emptyList()
            return when {
                site.search -> st(VoiceOp.SEARCH_ON, site.name + "\n" + x) + more
                site.name == "인터넷" -> st(VoiceOp.SEARCH, x) + more
                site.type == Type.SITE || site.type == Type.APP -> st(VoiceOp.OPEN, site.name) + VoiceStep(VoiceOp.SEARCH, x) + more
                else -> null
            }
        }

        /** 앞머리의 사이트: "유튜브에서 …". 토씨 없는 "네이버 날씨"는 [loose]이고 큰 세 곳일 때만. */
        private fun site(body: String, loose: Boolean, play: Boolean): Pair<VoiceWords.Known, String>? {
            val w = body.split(" ")
            for (i in minOf(3, w.size - 1) downTo 1) {
                val h = w.take(i).joinToString("").lowercase()
                val rest = w.drop(i).joinToString(" ")
                val m = rx("^(.+?)(?:에서|에다가|에다|에|으로|로|서)$").matchEntire(h)
                if (m != null) VoiceWords.known(m.groupValues[1])?.let { return it to rest }
                // "올리브영 가서 립밤", "번개장터 열고 등산화"
                rx("^(.+?)(?:(?:에|으로|로)?(?:들어가서|들어가고|가서)|켜서|열어서|열고|켜고|띄워서|띄우고)$").matchEntire(h)?.let { g -> VoiceWords.heard(g.groupValues[1])?.let { return it to rest } }
                if (m != null) VoiceWords.heard(m.groupValues[1])?.let { return it to rest }
                if (loose) VoiceWords.known(h)?.let { if (h.length >= 2 && (!play || it.name in PLAYERS) && (it.search && it.name !in PLAIN_WORDS && !hit("지도|웹툰", h) || it.name in SHOPS || it.name in MUSIC && has("노래|신곡|앨범|차트|음악|ost|OST|콘서트|가수", rest))) return it to rest }
            }
            // "아이유 유튜브에서 틀어 줘"
            for (i in minOf(2, w.size - 1) downTo 1) {
                val m = rx("^(.+?)(?:에서|에다가|에다|에|으로|로)$").matchEntire(w.takeLast(i).joinToString("").lowercase()) ?: continue
                (VoiceWords.known(m.groupValues[1]) ?: VoiceWords.heard(m.groupValues[1]))?.takeIf { it.type == Type.SITE || it.type == Type.APP }?.let { return it to w.dropLast(i).joinToString(" ") }
            }
            return null
        }

        private fun query(s: String): String {
            var x = s.trim()
            while (true) {
                val y = x.removeSuffix(" 좀").removeSuffix(" 한번").removeSuffix(" 한 번만").removeSuffix(" 한 번").removeSuffix(" 다시").let { z -> z.split(" ").let { if (it.size > 1 && it.last() in VoiceTidy.HASTE) z.substringBeforeLast(" ") else z } }.trim()
                if (y == x) break
                x = y
            }
            if (x.length > 3 && x.endsWith("좀")) x = x.dropLast(1).trim()
            rx("^(.+?)(?:라고|에 ?대해서?|에 ?관해서?)$").matchEntire(x)?.let { m ->
                val y = m.groupValues[1].trim()
                // "조용필이라고"는 조용필, "고양이라고"는 고양이.
                x = if (y.length > 1 && x.endsWith("라고") && y.endsWith("이") && batchim(y[y.length - 2]) && !has(KEEP_I, y.dropLast(1))) y.dropLast(1) else y
            }
            // "샌드위치 칼로리로 검색해 줘"의 '로'. "을지로"·"미로"처럼 이름의 '로'는 둔다.
            if (x.length > 2 && x.endsWith("로") && !x.endsWith("로로") && !ROAD.containsMatchIn(x)) {
                val y = x.dropLast(1)
                fun end(c: Char) = if (c in '가'..'힣') (c - '가') % 28 else if (c.isLetterOrDigit()) 0 else -1
                if (y.endsWith("으") && y.length > 2 && end(y[y.length - 2]) !in setOf(-1, 0, 8)) x = y.dropLast(1)
                else if (!y.endsWith("으") && end(y.last()) in setOf(0, 8)) x = y
            }
            if (x.length > 1) {
                val c = x[x.length - 2]
                if (x.endsWith("을") && batchim(c) || x.endsWith("를") && c in '가'..'힣' && !batchim(c)) x = x.dropLast(1)
            }
            return x.trim()
        }

        private fun queryOk(x: String, sited: Boolean): Boolean {
            val k = x.replace(" ", "")
            if (hit("(?:.* )?(?:안|못|잘|더|또|왜)", x) || k.endsWith("에서") && VoiceWords.known(k.removeSuffix("에서")) != null || has("^(?:내|네|니|제|우리) ?(?:말|얘기|이야기|목소리|소리|고민)(?:을|를|좀|도)?$", x) || hit("얘기|이야기|말", k)) return false
            if (k.isEmpty() || x.length > 60 || x.split(" ").size > 10) return false
            if (hit("(?:줘|줘요|주세요|줄래|줄래요|주라)", k)) return false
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
                if (k.name in PLAIN_WORDS && w.take(i).joinToString("").endsWith("에")) continue // "다음에 하기"
                if (k.type != Type.APP && k.type != Type.SITE) return null
                val rest = Clause(w.drop(i).joinToString(" "), prev + VoiceStep(VoiceOp.OPEN, k.name), ctx, question).read()
                if (rest == null) {
                    // "유튜브에서 콩나물국 만드는 법 켜 줘"
                    val t = tail(q)?.takeIf { it.second.v == V.ON && it.second.polite && k.name in PLAYERS && k.search } ?: return null
                    val x = query(head(seg, t.first).split(" ").drop(i).joinToString(" "))
                    return if (x.isNotEmpty() && titleOk(x)) st(VoiceOp.SEARCH_ON, k.name + "\n" + x) + (if (ctx.playFirst) st(VoiceOp.CLICK_N, n = 1) else emptyList()) else null
                }
                val op = rest.first().op
                // "네이버에서 메일 열어" = 네이버 메일, "네이버에서 증권 열어" = 네이버를 열고 '증권' 누르기
                if (k.type == Type.SITE && op == VoiceOp.OPEN) rest[0].s?.let { x ->
                    VoiceWords.known(k.name + x)?.let { return st(VoiceOp.OPEN, it.name) + rest.drop(1) }
                    // "유튜브에서 아이유 직캠 켜 줘"는 틀어 달라는 말
                    if (VoiceWords.known(x) == null && k.name in PLAYERS && k.search && has("(?:켜|킨|키고|켠)[가-힣]{0,8}$", q)) return st(VoiceOp.SEARCH_ON, k.name + "\n" + x) + (if (ctx.playFirst) st(VoiceOp.CLICK_N, n = 1) else emptyList()) + rest.drop(1)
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
                hit("(?:지금|현재)?(?:무슨|어떤|뭔)(?:창|프로그램|앱)(?:이|을)?(?:지금)?(?:맨)?(?:앞에)?(?:있어|있지|나와있어|실행중이야|실행중|돌아가고있어|보고있어)|(?:지금|현재)?(?:맨)?앞에(?:있는)?(?:거|게|창|프로그램)?(?:뭐|무슨창|무슨프로그램)(?:야|이야|있어)?$say", x) || hit("(?:지금|현재)?(?:무슨|어떤|뭔)(?:창|프로그램|앱)(?:이|을)?(?:야|이야|떠있어|열려있어|켜져있어|쓰고있어|이지)?$say", x) || hit("(?:지금|현재)?(?:맨)?(?:앞에)?뭐가?(?:떠있어|열려있어|켜져있어|띄워져있어)", x) || hit("(?:현재|지금)?창(?:이름|제목)(?:이뭐야|을|이)?$say", x) -> st(VoiceOp.INFO, "window")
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
            VoicePoint.press(b, v, click)?.let { return listOf(it) }
            fun btn(side: String) = click && hit("$at(?:$side)(?:마우스)?(?:버튼|키)?(?:을|를)?클릭(?:한번)?", b) || press && hit("마우스(?:$side)(?:을|를)?", b) || press && hit("(?:여기|여기서)?(?:마우스)?(?:$side)(?:마우스)?버튼(?:으로|을|를)?(?:한번)?", b)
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
            if ((v == V.UP || v == V.MORE) && hit(rate, b) || run && hit("(?:$rate|$some)(?:빠르게|빨리)", b) || (v == V.PLAY || v == V.REPLAY) && hit("(?:좀|더|조금|살짝)*빠르게", b)) return st(VoiceOp.SPEED, "up")
            if ((v == V.DOWN || v == V.LESS) && hit(rate, b) || run && hit("(?:$rate|$some)(?:느리게|천천히)", b) || (v == V.PLAY || v == V.REPLAY) && hit("(?:좀|더|조금|살짝)*(?:느리게|천천히)", b)) return st(VoiceOp.SPEED, "down")
            if ((run || v == V.REVERT || v == V.RETURN) && hit("(?:$rate)(?:원래|보통|정상|기본|처음)(?:대로|으로|속도로)?|$clip(?:원래|보통|정상|기본)(?:재생)?(?:속도|배속)(?:로|으로)?|$clip(?:1|일|한)배속(?:으로|로)?|$rate(?:해제|취소)", b) || v in setOf(V.OFF, V.FREE, V.REVERT) && hit("$clip(?:재생)?배속", b)) return st(VoiceOp.SPEED, "reset")
            // 브라우저 새 창·비공개 창
            val make = v in setOf(V.OPEN, V.ON, V.MAKE, V.ADD) || click
            rx("(.*?)(?:에서|으로)?(새|새로운|$SECRET)창(?:으로)?(?:하나|한개|하나만)?(?:더)?(?:을)?").matchEntire(b)?.takeIf { make }?.let { return inBrowser(it.groupValues[1], if (hit("새|새로운", it.groupValues[2])) VoiceOp.WIN_NEW else VoiceOp.WIN_PRIVATE) }
            rx("(.*?)(?:에서)?(?:$SECRET)(?:으로|로)?").matchEntire(b)?.takeIf { v in setOf(V.OPEN, V.ON, V.ENTER, V.GO, V.CHANGE, V.RUN) }?.let { return inBrowser(it.groupValues[1], VoiceOp.WIN_PRIVATE) }
            rx("(.+?)(?:창)?(?:하나|한개)더").matchEntire(b)?.takeIf { v == V.OPEN || v == V.ON }?.let { m -> if (VoiceWords.known(m.groupValues[1])?.name in BROWSERS) return inBrowser(m.groupValues[1], VoiceOp.WIN_NEW) }
            // 탭 모두 닫기 = 앞에 있는 브라우저 창 하나를 닫는다
            if (v == V.CLOSE || v == V.OFF || v == V.END || v == V.ERASE) rx("(.*?)(?:에서|에)?(?:(?:지금|열린|열려있는|켜진)*탭(?:들)?(?:을|를)?(?:모두|다|전부|싹|싹다|몽땅|전체)|(?:모든|전체)탭(?:들)?(?:을|를)?(?:다|전부|모두)?)").matchEntire(b)?.let { m ->
                val name = m.groupValues[1]
                if (name.isEmpty()) return st(VoiceOp.TAB_CLOSE_ALL)
                return VoiceWords.known(name)?.takeIf { it.name in BROWSERS }?.let { st(VoiceOp.WIN_GO, it.name) + VoiceStep(VoiceOp.TAB_CLOSE_ALL) }
            }
            // 파워포인트 슬라이드쇼
            rx("(파워포인트|피피티|ppt|파포)?(?:에서|의|로)?(슬라이드쇼|슬라이드|발표|프레젠테이션|프리젠테이션)(?:를|을)?(?:화면)?(?:처음부터)?").matchEntire(b)?.let { m ->
                val go = if (m.groupValues[1].isNotEmpty()) st(VoiceOp.WIN_GO, "파워포인트") else emptyList()
                val show = m.groupValues[2] == "슬라이드쇼"
                if (v == V.RUN || show && v in setOf(V.ON, V.PLAY, V.OPEN, V.SHOW, V.REPLAY)) return go + VoiceStep(VoiceOp.SLIDE, "start")
                if ((show || m.groupValues[2].endsWith("발표") || m.groupValues[2].endsWith("젠테이션")) && v in setOf(V.OFF, V.END, V.CLOSE, V.STOP, V.EXIT)) return go + VoiceStep(VoiceOp.SLIDE, "stop")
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
            if ((v == V.ERASE || v == V.HIDE) && hit("${DET}탭(?:하나|한개|하나만)?", b)) return st(VoiceOp.TAB_CLOSE)
            if (v == V.CLOSE || v == V.OFF || v == V.END || v == V.ERASE && b.endsWith("탭")) {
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
            if (v == V.NONE || v == V.DO) { if (hit("업|플러스", x)) return st(op, "up"); if (hit("다운|마이너스", x)) return st(op, "down") }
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
            val go = v in doing || v in setOf(V.REPLAY, V.PLAY, V.GO, V.TURN, V.ON, V.SHOW, V.CHANGE, V.SKIP)
            if ((go || v == V.RETURN) && hit("(?:이전|전|지난|앞)$OBJ(?:으로|로)?", b)) return st(VoiceOp.MEDIA, "prev")
            if ((v == V.PLAY || v == V.REPLAY) && hit("(?:다음|담)(?:거|것|걸|걸로|거로)?", b)) return st(VoiceOp.MEDIA, "next")
            if ((v == V.PLAY || v == V.REPLAY) && hit("(?:이전|전)(?:거|것|걸|걸로|거로)", b)) return st(VoiceOp.MEDIA, "prev")
            if (v == V.PLAY && b == "이어서") return st(VoiceOp.MEDIA, "play")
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
                if (hit("$OBJ?${sec}앞으로|$OBJ?앞으로$sec|$OBJ(?:조금|좀)?앞으로", b) || v == V.WIND && hit("(?:$OBJ|조금|좀|살짝)*(?:앞으로|빨리)(?:조금)?", b) || v == V.SKIP && hit("$OBJ?$sec", b)) return st(VoiceOp.MEDIA, "seekf")
                if (hit("$OBJ?${sec}(?:뒤로|전으로)|$OBJ?뒤로$sec|$OBJ(?:조금|좀)?뒤로", b) || v == V.WIND && hit("(?:$OBJ|조금|좀|살짝)*(?:뒤로|되)(?:조금)?", b)) return st(VoiceOp.MEDIA, "seekb")
            }
            if (v == V.SKIP && b == "광고") return st(VoiceOp.CLICK, "건너뛰기")
            return null
        }

        private fun windows(b: String, v: V): List<VoiceStep>? {
            val win = "(?:$DET(?:창|윈도우창)(?:하나)?|이거|이것|이프로그램|이앱)"
            val send = v == V.SEND || v == V.PUT
            when {
                (v == V.CLOSE || v == V.OFF) && hit(win, b) && b.contains("창") || v == V.END && hit(win, b) && b.contains("창") || v == V.ERASE && hit("${DET}창", b) || (v == V.CLOSE || v == V.END || v == V.OFF) && hit("$DET(?:프로그램|앱)", b) -> return st(VoiceOp.WIN_CLOSE)
                (v == V.CLOSE && hit("(?:지금)?(?:이거|이것|여기|보는거)?", b) || v == V.OFF && hit("(?:지금)?(?:이거|이것|보는거)", b)) -> return browser()?.let { st(if (it) VoiceOp.TAB_CLOSE else VoiceOp.WIN_CLOSE) }
                hit("(?:창|윈도우)?(?:을|를)?(?:모두|다|전부|싹|모든창|전체창|창전체)(?:최소화)?", b) && (v == V.DOWN || v == V.HIDE || v in doing && b.endsWith("최소화")) -> return st(VoiceOp.DESKTOP)
                v == V.HIDE && hit("$win?", b) || v == V.DOWN && hit(win, b) || v in doing && hit("(?:$win(?:을|를)?|화면)?(?:최소화|작게내려)", b) -> return st(VoiceOp.WIN_MIN)
                v in doing && hit("(?:$win(?:을|를)?|화면)?최대화|(?:$win)(?:을|를)?(?:더|제일)?크게", b) || v == V.MORE && hit(win, b) -> return st(VoiceOp.WIN_MAX)
                (send || v == V.CHANGE || v in doing && b.endsWith("로")) && hit("(?:$win(?:을|를)?|화면)?$OTHER(?:으로|로|에|에다|에다가)?", b) -> return st(VoiceOp.WIN_OTHER_MON)
                send && hit("(?:$win(?:을|를)?|화면)?(?:왼쪽|좌측)(?:반|절반|편)?(?:으로|로|에|에다|에다가)?", b) || v in doing && hit("$win(?:을|를)?(?:왼쪽|좌측)(?:반|절반)?(?:으로|로|에)|왼쪽(?:반|절반)(?:으로|로|에)", b) -> return st(VoiceOp.WIN_LEFT)
                send && hit("(?:$win(?:을|를)?|화면)?(?:오른쪽|우측)(?:반|절반|편)?(?:으로|로|에|에다|에다가)?", b) || v in doing && hit("$win(?:을|를)?(?:오른쪽|우측)(?:반|절반)?(?:으로|로|에)|오른쪽(?:반|절반)(?:으로|로|에)", b) -> return st(VoiceOp.WIN_RIGHT)
                v in move && hit("(?:다음|다른|옆|이전|전)(?:창|프로그램|앱)(?:으로|로)?|창넘기기|창전환", b) || (v == V.CHANGE || v == V.TURN) && hit("창", b) -> return st(VoiceOp.WIN_NEXT)
                hit("(?:바탕화면|데스크톱|데스크탑)(?:으로|로|에)?", b) && (v in move || v == V.EXIT) -> return st(VoiceOp.DESKTOP)
                hit("(?:브라우저)?창(?:하나|한개|하나만)(?:더)?|창더", b) && v in setOf(V.OPEN, V.ON, V.MAKE, V.ADD) -> return st(VoiceOp.WIN_NEW)
            }
            return null
        }

        private fun page(b: String, v: V): List<VoiceStep>? {
            val walk = v in doing || v in setOf(V.GO, V.RETURN, V.PRESS, V.TURN, V.SHOW)
            when {
                walk && hit("뒤로|뒤로가기|이전으로|(?:이전|전|앞|바로전|방금)(?:페이지|화면)(?:으로|로)?", b) || v == V.RETURN && b.isEmpty() || v == V.PRESS && b == "뒤로가기버튼" -> return st(VoiceOp.BACK)
                walk && hit("앞으로|앞으로가기|다음(?:페이지|화면)(?:으로|로)?", b) || v == V.PRESS && b == "앞으로가기버튼" -> return st(VoiceOp.FORWARD)
                (v in doing || v == V.PRESS) && hit("(?:페이지|화면|이페이지|사이트)?(?:을|를)?(?:새로고침|리로드|리로딩|리프레시|갱신|다시로드|다시로딩|재로드)(?:버튼)?", b) || v == V.REFRESH && hit("(?:이)?(?:페이지|화면|사이트)?", b) || v == V.BRING && hit("(?:이)?(?:페이지|화면|사이트)(?:를|을)?다시|다시", b) -> return st(VoiceOp.RELOAD)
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
            if (q.startsWith("위로해") && !seg.startsWith("위로 ")) return null // "위로해 줘"는 달래 달라는 말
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
            if ((v in doing || v in setOf(V.SET, V.CHANGE, V.REVERT, V.WIND, V.RETURN)) && hit("$part(?:(?:원래|기본|보통|본래)(?:대로|크기|배율|크기대로|사이즈)(?:으로|로)?|(?:100|백)(?:%|퍼센트|프로)(?:로|으로)?|(?:확대|축소)취소)", b) && !hit("원래대로", b)) return st(VoiceOp.ZOOM, "reset")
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
                v in doing && hit("$it0(?:복사한거|복사한것|복사한글)?(?:여기에|여기에다|여기다)?(?:붙여넣기|붙이기)", b) -> return st(VoiceOp.EDIT, "paste")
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
            v in doing && hit("(?:이|지금|$DEV)?(?:화면)?(?:을|를)?(?:스크린샷|캡처|화면사진)", b) || v == V.SHOOT && hit("(?:이|지금)?(?:화면|스크린샷|화면사진|캡처)", b) -> st(VoiceOp.SCREENSHOT)
            v == V.OFF && hit("$DEV(?:전원)?|전원", b) || v == V.END && hit("$DEV(?:전원)?", b) || v in doing && b == "전원끄기" -> st(VoiceOp.SHUTDOWN)
            v in doing && hit("$DEV(?:을|를)?(?:재시작|재부팅|다시시작|리부팅|리부트)|재부팅|리부팅", b) || v == V.RUN && hit("$DEV(?:을|를)?다시", b) || v == V.ON && hit("$DEV(?:을|를)?(?:껐다|껐다가|다시|껐다다시)", b) -> st(VoiceOp.RESTART)
            else -> null
        }

        /** "첫 번째 거 눌러 줘". */
        private fun picks(b: String, v: V): List<VoiceStep>? {
            val use = v in setOf(V.PRESS, V.PICK, V.OPEN, V.PLAY, V.REPLAY, V.SHOW, V.ENTER, V.GO, V.ON)
            val said = v in doing && (ctx.choices.isNotEmpty() || v == V.DO && hit("$ORD_IN(?:걸로|거로|것으로)", b))
            // "1번째 실행해": 몇 번째인지 말했을 때의 "실행"도 누르기다("다시 실행"은 아니다).
            if (!use && !said && !(v == V.RUN && hit("$ORD_IN.*", b))) return null
            if (b.isEmpty() && prev.lastOrNull()?.op in SEARCHES && v != V.GO) return st(VoiceOp.CLICK_N, n = 1)
            val m = rx("(?:검색결과|결과|목록)?(?:에서|중에|중에서)?($ORD_IN)(?:에)?(?:있는|나온)?(?:거|걸|것|영상|동영상|비디오|링크|결과|물건|제품|항목|버튼|사진|글|기사|노래|곡|상품|검색결과|사이트|파일)?(?:을|를)?(?:으로|로)?").matchEntire(b) ?: return null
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
                if (v !in setOf(V.CLOSE, V.OFF, V.END)) VoiceWords.heard(t)?.let { return it.name }
                if (t.endsWith("도") || t.endsWith("만")) VoiceWords.known(t.dropLast(1))?.let { return it.name }
                (ctx.tabs + ctx.windows).firstOrNull { t.length >= 2 && VoiceWords.key(it).contains(VoiceWords.key(t)) }?.let { return t }
                return if (must || glued || !nameOk(t)) null else t
            }
            /** 원래 띄어쓰기를 살려 앞부분만. */
            fun cut(suffix: String): String? = rx("^(.+?)(?:$suffix)$").matchEntire(b)?.let { head(raw, it.groupValues[1].length) }

            // 탭·창을 이름으로
            if (v in move || v == V.FIND || v == V.SEND || v in setOf(V.CLOSE, V.OFF, V.END)) {
                cut("(?:이|가)?(?:켜져|열려|떠|띄워져)?(?:있는)?탭(?:으로|로)?(?:다시)?")?.let { x ->
                    val n = if (x.replace(" ", "").endsWith("새")) null else name(x)
                    if (n != null) return if (v in setOf(V.CLOSE, V.OFF, V.END)) st(VoiceOp.TAB_GO, n) + VoiceStep(VoiceOp.TAB_CLOSE) else st(VoiceOp.TAB_GO, n)
                }
            }
            if (v !in setOf(V.PRESS, V.PICK)) cut("창(?:을)?(?:맨)?(?:앞)?(?:으로|로)?")?.takeIf { VoiceWords.known(b) == null && (" 창" in raw || VoiceWords.known(it) != null || v != V.NONE) }?.let { x ->
                val n = name(x)
                if (n != null) when (v) {
                    in move, V.UP -> return st(if (VoiceWords.known(n)?.type == Type.SETTING) VoiceOp.OPEN else VoiceOp.WIN_GO, n)
                    V.CLOSE, V.OFF, V.END -> return st(VoiceOp.WIN_CLOSE, n)
                    V.DOWN, V.HIDE -> return st(VoiceOp.WIN_MIN, n)
                    V.MORE -> return st(VoiceOp.WIN_MAX, n)
                    else -> {}
                }
            }
            if (v == V.DOWN || v == V.HIDE) cut("(?:을|를)?(?:아래로|밑으로|작업표시줄로|아래쪽으로)")?.let { x -> name(x, must = true)?.let { return st(VoiceOp.WIN_MIN, it) } }
            // "메모장 창 크게 해 줘", "크롬 최대로 키워"
            if (v in doing || v == V.MORE || v == V.SHOW) cut("(?:창)?(?:을|를)?(?:제일|가장|더|최대한|아주|맨)?(?:크게|최대로|꽉차게)")?.let { x -> VoiceWords.known(x)?.let { if (it.type == Type.APP) return st(VoiceOp.WIN_MAX, it.name) } }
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
                cut("$to(?:왼쪽|좌측)(?:반|절반)?(?:으로|로|에|에다)" + if (v == V.PUT || v == V.SEND) "?" else "")?.let { x -> name(x, v in doing)?.let { return st(VoiceOp.WIN_LEFT, it) } }
                cut("$to(?:오른쪽|우측)(?:반|절반)?(?:으로|로|에|에다)" + if (v == V.PUT || v == V.SEND) "?" else "")?.let { x -> name(x, v in doing)?.let { return st(VoiceOp.WIN_RIGHT, it) } }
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
                    return if (v == V.OFF) name(raw, must = true)?.let { st(VoiceOp.WIN_CLOSE, it) } else if (v == V.END && tail(q)?.second?.polite != true) null else name(raw)?.let { st(VoiceOp.WIN_CLOSE, it) }
                }
                V.OPEN, V.ON, V.RUN, V.ENTER, V.GO, V.PLAY, V.BRING, V.FETCH, V.SHOW, V.CHANGE, V.RETURN -> {
                    val swap = v == V.CHANGE || v == V.RETURN
                    val go = v == V.ENTER || v == V.GO || swap
                    // 여러 개 한꺼번에: "크롬이랑 메모장 열어"
                    if (!go) several(raw.replace(rx(" (?:같이|둘 ?다|모두|다|함께|한꺼번에|동시에)$"), ""))?.let { return it }
                    var x = raw
                    if (go && VoiceWords.known(x) == null) x = cut("(?:으로|로|에)") ?: if (swap || v == V.GO && VoiceWords.known(raw)?.type != Type.SITE) return null else raw
                    // 말끝의 "새 탭에"
                    if (!go) cut("새탭(?:에|에서|으로)")?.let { y -> return name(y, true)?.let { st(VoiceOp.TAB_NEW) + VoiceStep(VoiceOp.OPEN, it) } }
                    url(x.replace(rx("(?:의)? ?(?:주소|사이트|홈페이지)$"), ""))?.let { return st(VoiceOp.URL, it) }
                    if (rx("^(.+?) ?(?:닷컴|점 ?컴|쩜 ?컴)(?: ?(?:주소|사이트|홈페이지))?$").matchEntire(x)?.let { ENGLISH[VoiceWords.known(it.groupValues[1])?.name] }?.let { return st(VoiceOp.URL, "https://$it.com") } != null) return null
                    rx("^다음 ?(?:닷넷|점 ?넷|쩜 ?넷)(?: ?(?:주소|사이트|홈페이지))?$").matchEntire(x)?.let { return st(VoiceOp.URL, "https://daum.net") }
                    val sq = x.replace(" ", "")
                    val m = rx("^(.+?)(?:앱|프로그램|사이트|홈페이지|웹사이트|페이지)$").matchEntire(sq)
                    if (VoiceWords.known(x) == null && m != null) x = head(x, m.groupValues[1].length)
                    x = x.trim().removeSuffix(" 다시").removeSuffix(" 하나").trim()
                    if (swap) return name(x, true)?.let { st(if (VoiceWords.known(it)?.type == Type.SITE) VoiceOp.TAB_GO else VoiceOp.WIN_GO, it) }
                    if (VoiceWords.known(x).let { it == null || it.name in VoiceNames.all }) {
                        // 열린 탭·창 이름이면 새로 열지 않고 그리로 간다.
                        val key = VoiceWords.key(x)
                        if (key.length >= 2 && ctx.tabs.any { VoiceWords.key(it).contains(key) }) return st(VoiceOp.TAB_GO, x)
                        if (key.length >= 2 && ctx.windows.any { VoiceWords.key(it).contains(key) }) return st(VoiceOp.WIN_GO, x)
                    }
                    // "공부 시작", "방어막 가동"은 프로그램 이름이 아니다.
                    val loose = v == V.OPEN || v == V.ON || v == V.RUN && !has("(?:시작|가동|작동|구동)[가-힣]{0,5}$", q) || v == V.ENTER
                    return name(x, must = !loose)?.let { st(VoiceOp.OPEN, it) }
                }
                V.PRESS, V.PICK -> {
                    if (glued || has("골라|고르|고른", q)) return null
                    // 영상에서 흔한 말: "구독과 좋아요 눌러 주세요"
                    if (has("구독.*좋아요|좋아요.*구독|알림설정", b) || has("구독|좋아요", b) && has("주세요|부탁|주시", q)) return null
                    val shown = cut("(?:이)?라고(?:써|적혀|쓰여|되어|돼)(?:있는|진|져있는)(?:거|것|버튼|곳|데|글자)")
                    if (shown != null) return st(VoiceOp.CLICK, shown)
                    var x = raw
                    if (VoiceWords.key(x).length > 2 && !hit("(?:전체|메인|시작|빠른|사용자|주) ?메뉴|바로 ?가기 ?(?:링크|메뉴)?", x)) x = rx("^(.+?) ?(?:버튼|링크|메뉴|아이콘|글자)(?:을|를)?$").matchEntire(x)?.groupValues?.get(1) ?: x
                    x = query(x)
                    return if (nameOk(x.removePrefix("다른 ")) || clickOk(x) || hit("(?:\\S+ )?파일|첨부 ?파일", x) && !has("구독|요$", b) || hit("다음|이전|처음|마지막|홈|메뉴", x)) st(VoiceOp.CLICK, x) else null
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

    /** "유튜브 점 컴"처럼 한글로 말한 주소. */
    private val ENGLISH = mapOf("구글" to "google", "유튜브" to "youtube", "네이버" to "naver", "쿠팡" to "coupang", "넷플릭스" to "netflix", "아마존" to "amazon", "페이스북" to "facebook", "인스타그램" to "instagram", "트위터" to "twitter", "깃허브" to "github", "무신사" to "musinsa", "왓챠" to "watcha", "티스토리" to "tistory", "티빙" to "tving", "노션" to "notion", "스포티파이" to "spotify", "멜론" to "melon", "테무" to "temu", "캔바" to "canva", "틱톡" to "tiktok")
    private const val OTHER = "(?:다른|저쪽|옆|옆쪽|왼쪽|오른쪽|반대|반대쪽|반대편|두번째|2번|보조|첫번째|1번|큰|작은|외부)(?:모니터|화면|디스플레이)"
    /** 보통말이기도 한 사이트: "다음 월드컵 검색"은 다음에서 찾으라는 말이 아닐 때가 많다. */
    private val PLAIN_WORDS = setOf("다음")
    /** "올리브영 립밤 검색"처럼 이름만 대도 거기서 찾으라는 말인 곳. 은행·관공서("국민연금 조회 검색")는 아니다. */
    private val SHOPS = setOf("무신사", "올리브영", "오늘의집", "번개장터", "마켓컬리", "당근", "인스타그램", "핀터레스트", "티빙", "인프런", "예스24", "교보문고", "알리익스프레스", "테무", "틱톡", "레딧", "쿠팡플레이", "디즈니플러스", "지그재그", "에이블리", "중고나라", "카카오페이지", "카카오웹툰", "리디북스", "유데미", "사운드클라우드", "옥션", "스포티파이", "트위터", "페이스북", "네이버 카페", "이베이", "에펨코리아", "디시인사이드")
    /** "넷플릭스 킹덤 틀어"처럼 이름만 대고 틀 수 있는 곳. "디즈니 노래"는 디즈니플러스가 아니다. */
    private val PLAYERS = setOf("유튜브", "유튜브 뮤직", "넷플릭스", "치지직", "트위치", "왓챠", "멜론", "벅스", "지니뮤직", "플로뮤직")
    private val MUSIC = setOf("멜론", "벅스", "지니뮤직", "플로뮤직")
    /** '로'로 끝나는 이름(길 이름·물건·외래어). */
    private val ROAD = Regex("(?:^|\\s)(?:구|미|피|프|제|히어|대|가|세|도|수|진|경|통|항|회|선|화|난|유|튜|바|서|따|새|네이|아폴|멜|종|어디|이|그|저|위|아래|뒤|앞)로$|(?:을지|충무|퇴계|대|고속도|활주|산책|마이크|매크|메트|레트|니트|하이드|모차렐|마르코 ?폴|스스|함부|실제|진짜|자전거도|횡단보도|차도|해안도|지방도|국도|유성우로|탄수화물제|칼로리제)로$")
    private const val SECRET = "시크릿모드|시크릿|비공개모드|비공개|사생활보호모드|사생활보호|인프라이빗|인코그니토"
    private val NATIVE_N = setOf(VoiceOp.TAB_NEW, VoiceOp.TAB_CLOSE, VoiceOp.TAB_REOPEN, VoiceOp.TAB_NEXT, VoiceOp.TAB_PREV, VoiceOp.KEY)
    private val SEARCHES = setOf(VoiceOp.SEARCH, VoiceOp.SEARCH_ON)
    private val BROWSERS = setOf("크롬", "엣지", "파이어폭스", "웨일", "인터넷")
    private fun isBrowser(front: String?) = front != null && has("(?i)chrome|크롬|edge|엣지|firefox|파이어폭스|whale|웨일|brave|opera", front)

    /** 이름이 될 수 없는 말(집안일·몸·가리키는 말·물음). 마지막 낱말이 이것이면 열거나 누르지 않는다. */
    private val NOT_NAME = Regex(
        "(?:.*(?:창문|대문|현관문|방문|자동문|뚜껑|냉장고|에어컨|선풍기|히터|난방|난로|라디오|온풍기|보일러|티비|텔레비전|가스|수도|형광등|전등|마음|지갑|가방|서랍|서랍장|통조림|캔뚜껑|병뚜껑|지퍼|자물쇠|철문|수문|커튼|옷서랍|찬장|필통|사물함|보관함 문|신발장|옷장|장롱|책장|금고|트렁크|우체통|도시락|저금통|밥통|물병|병|캔|봉지|과자|커튼|블라인드|우산|상자|자동차|시동|차문|잔치|파티|대회|회의|가게|택배|봉투)|입|눈|귀|밥|물|술|문|불|등|차|손|책|탭|창|페이지|화면|버튼|링크|메뉴|파일|폴더|프로그램|앱|사이트|거|것|꺼|이거|그거|저거|이것|그것|저것|여기|저기|거기|" +
            "뭐|뭘|왜|어디|언제|누구|어떻게|무엇|어느거|아무거나|다|모두|전부|모든|다른|나머지|새|다시|또|안|못|빨리|같이|먼저|계속|그냥|직접|한번|하나|하나만|한개만|좀|더|이|그|저|나|너|우리|제가|내가|이제|지금|소리|볼륨|밝기|음악|노래|영상|이번|다음|이전|옆|앞|뒤|위|아래|왼쪽|오른쪽|처음|마지막|자기|사람|고개|몸|방아쇠|벨|초인종|경적|한|두|세|네|두번|세번|한번더|여러번|꾹|꼭|살살|세게|구글링|시크릿|비공개|열려|켜져|떠|열린|켜진)",
    )
    private val BAD_WORD = Regex("제가|내가|나는|저는|네가|니가|너는|우리가|우리는|여러분|여러분이|그래서|근데|그런데|그러니까|왜|뭐|뭘|어디|어떻게|누가|누구|언제|무슨|어떤|어느|모든|다른|안|못|말고|만약|아까|어제|내일|절대|아무|이런|그런|저런|먼저|직접|제|네|그|저|이|한|두|잘|또|막|꼭|꾹|및")
    private val BAD_TAIL = Regex(".+(?:은|는|을|를|에서|에게|한테|니까|지만|는데|다가|더니|하고|열고|아서|어서|해서|려고|면서|처럼|부터|이라|라고|고요|네요|어요|습니다|잖아|거든)")

    /** 틀어 달라는 제목이 될 수 있는가. "소주 한 잔", "모든 날 모든 순간"처럼 꾸미는 말이 들어 있어도 된다. */
    private fun titleOk(s: String): Boolean {
        if (nameOk(s)) return true
        val w = s.trim().split(" ").filter { it.isNotEmpty() }
        if (w.size !in 2..8 || NOT_NAME.matches(w.last()) || APPLIANCE.containsMatchIn(s)) return false
        return !has("(?:니까|지만|다가|더니|습니다|려고|거든|잖아|네요|어요|나요|까요)$", w.last()) && w.none { hit("제가|내가|나는|저는|네가|니가|너는|우리가|우리는|여러분|왜|누가|엄마가|아빠가|안|못|말고", it) }
    }

    /** 집에서 켜고 끄는 물건. 노트북 일이 아니다. */
    private val APPLIANCE = Regex("(?:지퍼|단추|우산|텀블러|금고|도시락|청정기|[제가]습기|세탁기|건조기|레인지|장판|청소기|세척기|밥솥|정수기|오븐|인덕션|다리미|믹서기?|드라이기|드라이어|안마기|비데|무드등|조명|전구|스탠드|커튼|냉장고|에어컨|에어콘|선풍기|히터|난로|온풍기|보일러|티비|텔레비전|라디오|환풍기|후드|가스불|가스|수도|현관|도어락|냉방|난방|온수|매트|찜질기|토스터기?|커피머신|에어프라이어|공청기)$")

    /** 화면 글자 이름: "마이 페이지", "받은 편지함", "전체 메뉴"처럼 이름 하나로는 못 쓰는 낱말도 둘째 자리에는 온다. */
    private fun clickOk(s: String): Boolean {
        val w = s.trim().split(" ").filter { it.isNotEmpty() }
        if (w.size !in 2..4 || s.length > 18 || STUFF.containsMatchIn(s.replace(" ", "")) || APPLIANCE.containsMatchIn(s)) return false
        return hit("메뉴|페이지|화면|탭|링크|영상|동영상|노래|음악|사이트|앱|프로그램|폴더|창|처음|마지막|더", w.last()) && w.dropLast(1).none { BAD_WORD.matches(it) || hit("(?:이|그|저|지금|현재|보던|아무|$ORD_IN|다음|이전|새|빈|옆|앞|뒤)", it) || tail(it)?.second?.kind == Kind.LINK } ||
            hit("받은|보낸|지난|최근|저장된|저장한|찜한|담은|본|쓴|좋아요한|구독한|숨긴|삭제된", w[0]) && w.size <= 3 && nameOk(w.drop(1).joinToString(" "))
    }

    private const val MAX_WORD = 80
    /** 설명하거나 바라기만 하는 말끝: "누르면 돼요", "닫아 주시면 됩니다", "열고 싶어". */
    private val TELLS = Regex("면 ?(?:나와|나온다|나옵니다|나오는데|뜬다|뜹니다|돼|됩니다|된다|되죠|되지|되거든)요?[.!~]*$|[열켜틀끄닫보하]고 ?싶(?:어|다|네|은데)요?[.!~]*$")
    private val NAMED = setOf(VoiceOp.OPEN, VoiceOp.CLICK, VoiceOp.TAB_GO, VoiceOp.WIN_GO, VoiceOp.WIN_CLOSE, VoiceOp.WIN_MIN, VoiceOp.WIN_MAX, VoiceOp.WIN_LEFT, VoiceOp.WIN_RIGHT, VoiceOp.WIN_OTHER_MON)
    /** 이름이 토씨 조각이나 자리말로 시작하면 잘못 자른 것이다: "서 블로그", "화면에 라인", "왼". 하지 않고 못 알아들었다고 한다. */
    private val DANGLING = Regex("^(?:서|에|에서|로|으로|을|를|은|는|왼|오른|왼쪽에|오른쪽에|(?:화면|여기|거기|저기)(?:에|에서|에다|에다가|서)|이|그|저|지금|이제|방금|아까)(?: |$)|(?:고|서) \\S*(?:창|탭)$")

    /** 이름에 할 일이 섞여 남은 것: "오토캐드 관리자 권한으로", "메가스터디 왼쪽에", "알트 시프트 티". */
    private val STUFF = Regex("관리자권한|(?:새창|시크릿모드|시크릿창|시크릿|비공개창|비공개)(?:으로|에서|에)|(?:왼쪽|오른쪽|옆|위|아래)(?:창)?(?:에|으로|로)$|강제로?$|^(?:알트|컨트롤|시프트|쉬프트)|^(?:에프|[fF])[0-9]|^마우스.*[0-9]")

    private fun nameOk(s: String): Boolean {
        val t = s.trim()
        val w = t.split(" ").filter { it.isNotEmpty() }
        val sq = w.joinToString("")
        if (sq.length !in 1..(if (sq.any { it in '가'..'힣' }) 18 else 40) || w.size > 4 || t.any { it == '\n' }) return false
        if (APPLIANCE.containsMatchIn(sq) || STUFF.containsMatchIn(sq)) return false
        if (NOT_NAME.matches(sq) || w.last() != "폴더" && NOT_NAME.matches(w.last())) return false
        if (has("(?:번째|번| 개| 칸)$", t)) return false
        if (has(".(?:에서|에다가|에다)$", w.last()) || w.last().endsWith("에") && VoiceWords.known(sq.dropLast(1)) != null) return false
        if (w.any { BAD_WORD.matches(it) } || w.size > 1 && has("(?:해서|어서|아서|하고|열고|닫고|끄고|켜고|다가|면서|껐다|했다)$", w.last()) || w.dropLast(1).any { BAD_TAIL.matches(it) }) return false
        if (w.size == 1 && sq.length > 3 && has("(?:니까|지만|는데|더니|습니다|지마|지말고|려고)$", sq)) return false
        // "삽입 누르고 이미지", "프로그램 끄고 웨일": 이름 하나가 아니라 두 가지 일이다.
        for (i in 1 until w.size) if (tail(w.take(i).joinToString(""))?.let { it.first > 0 && it.second.kind == Kind.LINK && it.second.v != V.NONE } == true) return false
        if (w.size > 1 && has("(?:있다|했다|한다|간다|온다|.고|자|까)$", w.last())) return false
        return !has("지 ?말고|말고 |지 ?마$|지 ?않", t)
    }

    private const val SCREEN = "(?:(?:노트북|컴퓨터|모니터)(?:의)?(?:화면|모니터)?|(?:이|지금|현재)?화면)(?:에|에서|의|속|안에|속에)?"
    private const val TEXT_ON = "(?:(?:있는|보이는|나온|뜬|써(?:져)?있는|적혀(?:져)?있는)?(?:글자|글씨|글|내용|텍스트|문장)(?:들)?(?:을|를)?(?:다|전부|좀|한번)?)"
    private const val READ_SCREEN = "(?:지금|현재|이|그럼|그러면|좀)*$SCREEN(?:$TEXT_ON)?(?:을|를)?(?:다|전부|좀|한번)*(?:읽어(?:(?:서)?(?:줘|줘요|주세요|줄래|줄래요|줄수있어|줄수있니|주라|봐|봐줘|달라|달라고|달라니까|달라니깐|들려줘|알려줘))?|읽을수(?:있어|있니|있지|있겠어|있나)|(?:알려|말해)(?:줘|주세요|줄래))" +
        "|(?:지금|현재|이|그럼|그러면|좀)*$SCREEN(?:지금)?(?:뭐라고|뭐라|뭐|뭔글자가|무슨글자가|무슨말이|무슨내용이)(?:써(?:져)?있|쓰여(?:져)?있|적혀(?:져)?있|돼있|되어있|떠있|있|나와|나왔|떴)(?:어|어요|니|나|나요|는지|지|는데)?(?:(?:읽어|알려|말해)(?:줘|주세요|줄래))?"

    private const val SIDE = "(?:(?:맨 ?)?(?:왼쪽|오른쪽|좌측|우측)(?: ?(?:맨 ?)?(?:위|아래|상단|하단)(?:쪽)?)?|(?:맨 ?)?(?:위|아래|상단|하단)(?:쪽)?(?: ?(?:왼쪽|오른쪽))?|가운데|한가운데|중간)"
    private const val SHOWN = "(?: ?(?:있는|보이는|나온|뜬))?"
    private const val LEAD_IN = "^(?:(?:지금|저기|좀|그|이제) )*"
    private const val MOVE = "(?:움직여|움직이어|옮겨|이동해|이동시켜|이동|가져가|가져 ?다 ?대|갖다 ?대)(?:서|다가|다|고)?"
    private const val MOUSE_WORD = "(?:마우스(?: ?(?:커서|포인터))?|커서)"
    /** 누를 곳을 가리키는 군더더기. 화면·모니터를 붙였거나 "…에 (있는)"일 때만 자리말이다("왼쪽 정렬 눌러"는 이름이다). */
    private val POINTING = listOf(
        "$LEAD_IN$MOUSE_WORD(?:를|을)? ?$MOVE +(?=\\S)" to "",
        "$LEAD_IN${MOUSE_WORD}로 +(?=\\S+ .*(?:눌러|누르|클릭))" to "",
        "$LEAD_IN$MOUSE_WORD(?:를|을)? +(?!(?:$SIDE|여기|거기|저기|위|아래|옆)(?:으로|로|에))(.+?)(?:으로|로|에|쪽으로| 위에| 위로) ?$MOVE +(?=(?:왼쪽 )?(?:눌러|누르|클릭))" to "$1 ",
        "$LEAD_IN(?!(?:$SIDE|여기|거기|저기|위|아래|옆)(?:으로|로|에))(.+?)(?:으로|로|에| 위에| 위로) +$MOUSE_WORD(?:를|을)? ?$MOVE +(?=(?:눌러|누르|클릭))" to "$1 ",
        "$LEAD_IN(?:(?:노트북|컴퓨터) )?(?:화면|모니터)(?:의|에서|에)? ?($SIDE)(?:에서|에)?$SHOWN +(?=\\S)" to "",
        "$LEAD_IN($SIDE)(?:에서|에)$SHOWN +(?=\\S)" to "",
        "$LEAD_IN(?:(?:노트북|컴퓨터) )?(?:화면|모니터)(?:에서|에) ?(?:있는|보이는|나온|뜬) +(?=\\S)" to "",
    )

    /**
     * "화면 왼쪽에 설정 눌러 줘", "마우스를 설정으로 옮겨서 클릭해" → 설정 누르기. 뗀 뒤가 누르기 하나일 때만 쓴다.
     * 말한 쪽은 `at`으로 함께 보낸다(같은 이름이 여럿이면 그쪽 것을 누른다).
     */
    private fun pointed(raw: String, ctx: VoiceContext): VoiceResult? {
        var t = raw.trim()
        var at: String? = null
        for ((p, to) in POINTING) {
            if (to.isEmpty()) rx(p).find(t)?.groups?.let { g -> if (g.size > 1) at = g[1]?.value?.let(::spot) ?: at }
            t = t.replaceFirst(rx(p), to)
        }
        if (t == raw.trim()) return null
        val r = one(t, ctx) as? VoiceResult.Do ?: return null
        val click = r.steps.singleOrNull()?.takeIf { it.op == VoiceOp.CLICK } ?: return null
        return r.copy(steps = listOf(click.copy(at = at)), heard = raw)
    }

    private fun spot(side: String): String? {
        val x = if ("왼" in side || "좌" in side) "left" else if ("오른" in side || "우측" in side) "right" else null
        val y = if ("위" in side || "상단" in side) "top" else if ("아래" in side || "하단" in side) "bottom" else null
        return if (x == null && y == null) "center" else listOfNotNull(y, x).joinToString("-")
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
        if (has("(?<!주)(?:세요|십시오)$|(?<!주십|주)시오$", q)) return false // 안내하는 말투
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
            VoiceOp.READ_SCREEN -> "화면 글 읽기"
            VoiceOp.DESKTOP -> "바탕 화면 보기"
            VoiceOp.IMPORTANT -> if (x == "off") "중요 표시 풀기" else "이 창 중요 표시"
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
            VoiceOp.MAGNIFY -> if (x == "on") "여기 크게 보기 ('원래대로'로 끔)" else "확대 끄기"
            VoiceOp.SCROLL_AUTO -> "천천히 계속 " + (if (x == "up") "올리기" else "내리기") + " ('그만'에 멈춤)"
            VoiceOp.STUDY_SHOT -> "문제 화면 저장"
            VoiceOp.SEND_FILE -> "고른 파일 폰으로 보내기"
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
            VoiceOp.INFO -> when (x) { "battery" -> "배터리 보기"; "time" -> "시간 보기"; "wifi" -> "와이파이 보기"; "cpu" -> "CPU 사용량 보기"; "ram" -> "메모리 사용량 보기"; "disk" -> "남은 저장 공간 보기"; "uptime" -> "켜 둔 시간 보기"; "os" -> "윈도우 버전 보기"; "ip" -> "아이피 주소 보기"; "timer" -> "걸어 둔 예약 보기"; else -> "맨 앞 창 이름 보기" }
            VoiceOp.TIMER -> "${span(n ?: 0)} 뒤 " + when (x) { "restart" -> "다시 시작"; "sleep" -> "노트북 재우기"; "lock" -> "화면 잠그기"; "screen" -> "화면 끄기"; else -> "노트북 끄기" } + " ('예약 취소'로 없앰)"
            VoiceOp.TIMER_CANCEL -> "예약 없애기"
            VoiceOp.SCREEN_OFF -> "화면 끄기"
            VoiceOp.TRANSLATE -> "'${x.substringAfter('\n')}' 번역"
            VoiceOp.SEEK -> "${secs(n ?: 0)} " + if (x == "back") "뒤로" else "앞으로"
            VoiceOp.SPEED_SET -> "${times(n ?: 0)}배속"
            VoiceOp.SCROLL_LINES -> "${n}줄 " + if (x == "up") "위로" else "아래로"
            VoiceOp.SCROLL_PAGES -> "${n}쪽 " + if (x == "up") "위로" else "아래로"
            VoiceOp.ZOOM_SET -> "크기 $n%"
            VoiceOp.SETTINGS -> "설정 화면 열기"
            VoiceOp.MOUSE_MOVE -> "마우스 " + (WAY_LABEL[x] ?: x) + "으로".takeIf { x == "left" || x == "right" }.orEmpty() + "로".takeIf { x == "up" || x == "down" }.orEmpty()
            VoiceOp.MOUSE_CELL -> if (x == "20,13") "마우스 가운데로" else "마우스 가로 ${x.substringBefore(',')}, 세로 ${x.substringAfter(',')}로"
            VoiceOp.WIN_MON -> who("창 ${n}번 모니터로")
            VoiceOp.HOTKEY -> x.split("+").joinToString("+") { HOT_LABEL[it] ?: it.uppercase() } + rep
            VoiceOp.MARKS -> if (x == "hide") "번호 지우기" else "번호 보기"
            VoiceOp.MARK -> "${n}번 누르기"
            VoiceOp.CLICK_NEAR -> "'${x.substringAfter('\n')}' ${WAY_LABEL[x.substringBefore('\n')]} 누르기"
            VoiceOp.CLICK_COLOR -> "${COLOR_LABEL[x]} 버튼 누르기"
            VoiceOp.LOOK -> "단추 그림 보기"
            VoiceOp.PRICE -> "'$x' 최저가 찾기"
        }
    }

    /** "1시간 30분". */
    internal fun span(m: Int) = listOfNotNull("${m / 60}시간".takeIf { m >= 60 }, "${m % 60}분".takeIf { m % 60 > 0 || m < 60 }).joinToString(" ")
    internal fun secs(s: Int) = listOfNotNull("${s / 60}분".takeIf { s >= 60 }, "${s % 60}초".takeIf { s % 60 > 0 || s < 60 }).joinToString(" ")
    /** 150 → "1.5". */
    internal fun times(n: Int) = "${n / 100}" + (if (n % 100 == 0) "" else "." + "%02d".format(n % 100).trimEnd('0'))
    internal val WAY_LABEL = mapOf("left" to "왼쪽", "right" to "오른쪽", "up" to "위", "down" to "아래", "next" to "옆")
    internal val COLOR_LABEL = mapOf("red" to "빨간색", "orange" to "주황색", "yellow" to "노란색", "green" to "초록색", "blue" to "파란색", "purple" to "보라색", "pink" to "분홍색")
    private val HOT_LABEL = mapOf("ctrl" to "컨트롤", "alt" to "알트", "shift" to "시프트", "win" to "윈도우", "left" to "왼쪽", "right" to "오른쪽", "up" to "위", "down" to "아래", "tab" to "탭", "period" to "마침표", "plus" to "플러스", "minus" to "마이너스")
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
        Group("화면 움직이기", listOf("아래로 내려", "맨 위로", "뒤로 가기", "새로고침", "화면 확대", "전체 화면", "계속 내려", "여기 크게 보여 줘")),
        Group("누르기·쓰기", listOf("로그인 눌러 줘", "번호 보여 줘", "두 번째 거 눌러", "안녕하세요라고 써 줘", "엔터", "복사해", "붙여 넣어", "되돌려")),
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
