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

    private val YES = Regex("^(응|네|넹|예|그래|맞아|맞아요|확인|실행|좋아|해|해줘|오케이|ok|ㅇㅇ)")
    private val NO = Regex("^(아니|아냐|아뇨|취소|그만|하지마|안해|싫어|노)")

    /** 확인 질문에 대한 대답: true = 실행, false = 취소, null = 알아듣지 못함(다시 묻는다). */
    fun confirmAnswer(text: String): Boolean? {
        val t = norm(text)
        if (t.isEmpty()) return null
        if (NO.containsMatchIn(t)) return false
        if (YES.containsMatchIn(t)) return true
        return null
    }
}
