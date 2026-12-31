package app.linkbridge.core

/** 노트북에 시키는 말처럼 들리는가. 이런 말에는 AI가 "했다/못 한다"를 말하지 않고 다시 말해 달라고 한다. */
object VoiceCommandish {
    private val WHAT = Regex("마우스|커서|포인터|클릭|스크롤|볼륨|음량|(?<![가-힣])소리|밝기|화면|(?<![가-힣])[창탭](?=$|\\s|[을를이은도에])|(?<![가-힣])앱|페이지|노트북|컴퓨터|크롬|유튜브|영상|자막|타이핑|글자|엔터|키보드|파일|폴더|프로그램")
    /** 화면의 것을 다루는 동작말. 대상 낱말과 함께 있어야 시키는 말로 본다("노트북 추천해 줘"는 대화). */
    private val ACT = Regex("열어|닫아|눌러|움직[여이일]|옮[겨기]|클릭|켜|꺼|올려|내려|줄여|키워|낮춰|높여|스크롤해")
    /** 이 낱말은 부탁하는 말끝만 있으면 조작이다. */
    private val SURE = Regex("마우스|커서|포인터|볼륨|음량|스크롤")
    private val ASK = Regex("(?:줘요?|줘 ?봐|주세요|주라|줄래요?|[죠조]|달라(?:니까|고)?|라니까|하라고|[해어] ?라|해 ?봐|(?:열어|닫아|눌러) ?봐|좀 ?해|움직여|옮겨|눌러|열어|닫아|꺼|켜|올려|내려|줄여|키워|낮춰|높여|[줄할릴일] ?수 ?(?:있[어니나]요?|없[어니나]요?|있습니까))[\\s.!?~]*$")
    private val SHORT = Regex("^(?:마우스|커서|포인터)")
    private val WAY = Regex("위|아래|왼|오른|가운데|중앙|옮|움직|눌|클릭")
    private val TOLD = Regex("[었았했였겠샀봤났됐]|(?:네|다|데|야)[.!?~]*$")
    /** 알려 달라·추천해 달라는 것은 대화다. */
    private val TELL = Regex("(?:알려|설명해|추천해|얘기해|이야기해|말해|가르쳐|골라|도와) ?(?:줘요?|주세요|줄래요?|봐)?[\\s.!?~]*$")

    /** 알려 달라·추천해 달라는 말인가. */
    fun asks(text: String) = TELL.containsMatchIn(text.trim())

    fun looks(text: String): Boolean {
        val t = text.trim()
        if (TELL.containsMatchIn(t)) return false
        if (ASK.containsMatchIn(t) && (SURE.containsMatchIn(t) || WHAT.containsMatchIn(t) && ACT.containsMatchIn(t))) return true
        return SHORT.containsMatchIn(t) && WAY.containsMatchIn(t) && t.split(Regex("\\s+")).size <= 5 && !TOLD.containsMatchIn(t)
    }

    /** 다시 말해 달라며 드는 예. 모두 규칙이 알아듣는 말이다. */
    fun example(text: String) = when {
        Regex("마우스|커서|포인터").containsMatchIn(text) -> "마우스 가운데로 움직여"
        "클릭" in text || "눌" in text -> "두 번째 거 눌러"
        "스크롤" in text || "내려" in text && "소리" !in text -> "아래로 내려"
        Regex("소리|볼륨|음량").containsMatchIn(text) -> "소리 줄여 줘"
        "밝기" in text -> "밝기 올려 줘"
        Regex("닫|창").containsMatchIn(text) -> "창 최대화해 줘"
        Regex("타이핑|글자|써|쳐").containsMatchIn(text) -> "안녕하세요라고 써 줘"
        "영상" in text -> "영상 멈춰 줘"
        "열" in text -> "유튜브 열어 줘"
        else -> "새 탭 열어 줘"
    }

    /** 지우기·보내기·돈 같은 일: 정말 못 하는 것은 그대로 못 한다고 말한다. */
    val CANT = Regex("지워|삭제|결제|송금|비밀번호|메시지|문자")
}
