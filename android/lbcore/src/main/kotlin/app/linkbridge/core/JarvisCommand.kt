package app.linkbridge.core

/**
 * 자비스식 음성 명령: 지휘봉으로 가리킨 창에 한국어 한마디("이거 닫아", "저쪽 모니터로 보내", "확대", "복사해")를 합친다.
 * 이 파일은 **말 → 명령 해석**만 하는 순수 함수다(AI·인터넷 없음). 허용 명령 목록([JarvisCmd])에 없는 말은 거짓으로 추측하지 않고 실패와 예시를 돌려준다.
 *
 * 왜 마우스보다 나은가: 마우스는 "대상을 고르고(클릭) → 메뉴를 찾고 → 누르는" 3단계이지만, 여기서는 가리키며 한마디면 끝난다. 손은 허공에, 눈은 화면에.
 *
 * 안전: 명령은 아래 고정 목록뿐이고 말한 글이 그대로 노트북 명령(셸·키 입력)이 되는 일은 없다(노트북의 글·명령 위험 검사 규칙과는 별개 경로).
 * 위험한 명령([JarvisCmd.danger], 닫기)은 항상 폰에서 한 번 더 확인한다. 한 번에 두 명령이 섞이거나 부정("닫지 마")이면 거절한다.
 */
enum class JarvisCmd(val label: String, val danger: Boolean = false) {
    CLOSE("닫기", danger = true),
    MINIMIZE("최소화"),
    FRONT("앞으로 가져오기"),
    TO_LEFT("왼쪽 모니터로 보내기"),
    TO_RIGHT("오른쪽 모니터로 보내기"),
    TO_OTHER("다른 모니터로 보내기"),
    ZOOM("확대해서 보기"),
    COPY("복사"),
}

sealed class JarvisParse {
    /** [note] 는 하는 일의 한계를 솔직히 알리는 한 줄(예: 폰으로 가져오기는 아직 안 된다). */
    class Ok(val cmd: JarvisCmd, val heard: String, val note: String? = null) : JarvisParse() {
        val needsConfirm: Boolean get() = cmd.danger
    }
    class Unknown(val heard: String) : JarvisParse() { val hint: String get() = "못 알아들었어요. 이렇게 말해 보세요: " + JarvisCommand.EXAMPLES.joinToString(" · ") }
    class Rejected(val heard: String, val why: String) : JarvisParse()
}

object JarvisCommand {
    val EXAMPLES = listOf("이거 닫아", "최소화", "앞으로 가져와", "왼쪽 모니터로 보내", "저쪽 모니터로 보내", "확대", "복사해")

    private fun norm(t: String) = t.lowercase().replace(Regex("[\\s.,!?~…'\"]+"), "")

    private val NEGATION = Regex("지마|지말|하지않|말고|마세요|마라|아니|취소|그만|안해|싫어")
    private val SEND = Regex("보내|옮겨|던져|넘겨|보내줘|이동")
    private val MON = Regex("모니터|디스플레이|쪽|왼|오른|좌측|우측|옆|반대")
    private val LEFT = Regex("왼|좌측")
    private val RIGHT = Regex("오른|우측")
    private val CLOSE = Regex("닫아|닫기|닫고|닫어|종료해|종료|끝내")
    private val MIN = Regex("최소화|내려줘|내려|숨겨|치워")
    private val FRONT = Regex("앞으로|가져와|올려|띄워|맨앞")
    private val ZOOM = Regex("확대|크게|키워|줌|자세히")
    private val COPY = Regex("복사|카피")

    /** 말 한마디 → 명령. 입력은 음성 인식 결과 그대로(띄어쓰기·문장부호는 무시). */
    fun parse(text: String): JarvisParse {
        val heard = text.trim()
        val t = norm(heard)
        if (t.isEmpty()) return JarvisParse.Unknown(heard)
        if (NEGATION.containsMatchIn(t)) return JarvisParse.Rejected(heard, "취소하는 말로 들려서 아무것도 안 했어요.")
        val found = LinkedHashSet<JarvisCmd>()
        var note: String? = null
        // 모니터로 보내기: '보내' 계열 말과 모니터·방향 말이 함께 있을 때만(다른 '보내'와 섞이지 않게)
        if (SEND.containsMatchIn(t) && MON.containsMatchIn(t)) {
            found += when {
                LEFT.containsMatchIn(t) && !RIGHT.containsMatchIn(t) -> JarvisCmd.TO_LEFT
                RIGHT.containsMatchIn(t) && !LEFT.containsMatchIn(t) -> JarvisCmd.TO_RIGHT
                else -> JarvisCmd.TO_OTHER
            }
        }
        if (CLOSE.containsMatchIn(t)) found += JarvisCmd.CLOSE
        if (MIN.containsMatchIn(t)) found += JarvisCmd.MINIMIZE
        if (FRONT.containsMatchIn(t) && JarvisCmd.TO_OTHER !in found && JarvisCmd.TO_LEFT !in found && JarvisCmd.TO_RIGHT !in found) found += JarvisCmd.FRONT
        if (ZOOM.containsMatchIn(t)) found += JarvisCmd.ZOOM
        if (COPY.containsMatchIn(t)) {
            found += JarvisCmd.COPY
            if (t.contains("폰") || t.contains("핸드폰") || t.contains("휴대폰")) note = "노트북에서 복사까지만 해요. 복사한 것을 폰으로 가져오는 기능은 아직 없어요."
        }
        return when (found.size) {
            0 -> JarvisParse.Unknown(heard)
            1 -> JarvisParse.Ok(found.first(), heard, note)
            else -> JarvisParse.Rejected(heard, "한 번에 하나만 말해 주세요(" + found.joinToString(", ") { it.label } + " 이 섞여 들렸어요).")
        }
    }

    /** 짧은 전체 일치만 YES 로 본다: [긍정어] + (요) + (닫아/해/실행 …) 정도까지. 그 밖의 말은 모두 모호 → 취소. */
    private val YES = Regex("^(응|네|넹|예|그래|그래요|맞아|맞아요|맞습니다|확인|실행|좋아|좋아요|오케이|ok|okay|ㅇㅇ|해|해줘|해주세요|닫아|닫아줘|닫아주세요|실행해|실행해줘|확인해|확인해줘)$" +
        "|^(응|네|넹|예|그래|맞아|좋아|오케이|ok)(요)?(닫아|닫아줘|닫아주세요|해|해줘|해주세요|실행|실행해|실행해줘|실행해주세요|확인|확인해|확인해줘|확인해주세요)(요)?$")
    /** 부정어가 말 어디에든 있으면 무조건 NO(‘그래도 하지마’, ‘그래 취소해’ 같은 말이 YES 로 읽히면 안 된다). */
    private val NO_ANY = Regex("하지마|지마|지말|말고|말아|마세요|마라|취소|아니|아냐|아뇨|그만|싫|안해|안돼|안할|못해|못하|거부|멈춰|중지|그냥두|놔둬|nope|stop|cancel|\\bno\\b|않")

    /**
     * 확인 질문에 대한 대답: true = 실행, false = 취소, null = 알아듣지 못함(다시 묻는다).
     * 순서: ① 부정어가 어디에든 있으면 false ② 짧은 전체 일치 목록이면 true ③ 나머지는 null(모호하면 실행하지 않는다).
     */
    fun confirmAnswer(text: String): Boolean? {
        val raw = text.lowercase().trim()
        val t = norm(text)
        if (t.isEmpty()) return null
        if (NO_ANY.containsMatchIn(raw) || NO_ANY.containsMatchIn(t)) return false
        if (raw.split(Regex("\\s+")).any { it == "안" || (it.startsWith("안") && it.length <= 3) || it == "노" }) return false // '안 닫아', '안돼', '노'
        if (YES.matches(t)) return true
        return null
    }
}

/**
 * 자비스 음성 한 번의 흐름(듣기 → 해석 → [위험이면 확인] → 실행)을 화면과 분리한 순수 상태 기계.
 * 화면(JarvisVoice)은 단계([Step])대로 그리기만 한다. 지켜야 할 규칙:
 * - 실행 직전마다 [allowed](잠금·지휘봉 꺼짐·기준 맞추는 중이 아님)를 다시 확인한다. 확인 불필요 명령도 마찬가지.
 * - 확인 대기 중 오류·잠금·취소가 오면 대기를 **지우고** 취소로 끝낸다(확인 버튼이 사라진 채 대기만 남지 않게).
 */
class JarvisFlow {
    sealed class Step {
        class Execute(val cmd: JarvisCmd, val note: String?) : Step()
        class Ask(val cmd: JarvisCmd, val note: String?, val heard: String) : Step()
        class Say(val text: String, val heard: String?) : Step()
        /** 확인 질문에 못 알아들을 대답 → 같은 질문을 다시 보인다. */
        class Reask(val heard: String) : Step()
    }

    var pending: Pair<JarvisCmd, String?>? = null; private set
    val confirming: Boolean get() = pending != null

    fun cancel() { pending = null }

    /** 마이크 권한 승인 뒤 듣기를 시작해도 되는가. */
    fun mayListenAfterPermission(allowed: Boolean): Boolean = allowed

    fun heard(text: String, allowed: Boolean): Step {
        if (!allowed) { pending = null; return Step.Say(LOCKED, text) }
        val p = pending
        if (p != null) {
            return when (JarvisCommand.confirmAnswer(text)) {
                true -> answer(true, allowed)
                false -> answer(false, allowed)
                null -> Step.Reask(text)
            }
        }
        return when (val r = JarvisCommand.parse(text)) {
            is JarvisParse.Ok -> if (r.needsConfirm) { pending = r.cmd to r.note; Step.Ask(r.cmd, r.note, text) } else Step.Execute(r.cmd, r.note)
            is JarvisParse.Unknown -> Step.Say(r.hint, text)
            is JarvisParse.Rejected -> Step.Say(r.why, text)
        }
    }

    /** 버튼·말 대답. 대기를 항상 지운다. */
    fun answer(yes: Boolean, allowed: Boolean): Step {
        val p = pending ?: return Step.Say("", null)
        pending = null
        return when {
            yes && allowed -> Step.Execute(p.first, p.second)
            yes -> Step.Say(LOCKED, null)
            else -> Step.Say("취소했어요.", null)
        }
    }

    /** 인식 오류. 확인 대기 중이었다면 안전하게 취소한다. */
    fun error(message: String): Step {
        val was = pending != null
        pending = null
        return Step.Say(if (was) "$message\n확인을 받지 못해 취소했어요. 닫기는 다시 말해 주세요." else message, null)
    }

    companion object { const val LOCKED = "지금은 잠겨 있거나 꺼져 있어 실행하지 않았어요. 풀린 뒤 다시 말해 주세요." }
}
