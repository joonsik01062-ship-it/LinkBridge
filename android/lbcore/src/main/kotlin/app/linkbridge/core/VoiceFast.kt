package app.linkbridge.core

/**
 * 자주 쓰는 말 20개(2027-01 사용자와 고른 목록): 잘못 적히는 꼴을 바로잡고, 헷갈리지 않는 말은 말끝을 기다리지 않고 한다.
 * "앞으로 가"·"계산기 열어"는 안 쓴다고 해서 뺐고(명령은 그대로 된다) "다음 영상"·"창 최소화"를 넣었다.
 */
object VoiceFast {
    val PHRASES = listOf(
        "새 탭", "탭 닫아", "뒤로 가", "새로 고침", "유튜브 켜", "네이버 켜", "메모장 열어", "크롬 열어", "일시 정지", "다시 재생",
        "10초 앞으로", "10초 뒤로", "전체 화면", "소리 키워", "소리 줄여", "음소거", "스크롤 내려", "스크롤 올려", "다음 영상", "창 최소화",
    )

    /**
     * 중간 글이 이만큼(ms) 그대로면 바로 해도 되는 말. 뒤에 말이 이어져 다른 뜻이 될 수 있을수록 길다
     * ("유튜브 켜" → "켜서 검색해", "전체 화면" → "전체 화면 캡처", "일시 정지" → "일시 정지 풀어").
     * "탭 닫아"는 되돌리기 번거로우니 늘 끝까지 듣는다. 뒤에 "해제·끄기·캡처·풀어"가 붙으면 반대 일이 되는
     * "음소거"·"일시 정지"·"전체 화면"·"창 최소화"도 끝까지 듣는다. 여기 없는 말은 지금처럼 말끝을 기다린다.
     */
    private val STILL: Map<String, Long> = buildMap {
        fun add(ms: Long, vararg say: String) = say.forEach { put(key(it), ms) }
        add(300, "새로 고침", "새로 고침 해", "새로 고침 해 줘", "새 탭 열어 줘", "유튜브 켜 줘", "네이버 켜 줘", "메모장 열어 줘", "크롬 열어 줘",
            "소리 키워 줘", "소리 줄여 줘", "스크롤 내려 줘", "스크롤 올려 줘", "뒤로 가 줘", "뒤로 가기", "다시 재생 해 줘", "10초 앞으로 가 줘", "10초 뒤로 가 줘")
        add(500, "새 탭", "새 탭 열어", "뒤로 가", "다시 재생", "10초 앞으로", "10초 뒤로", "10초 앞으로 가", "10초 뒤로 가", "소리 키워", "스크롤 내려", "스크롤 올려",
            "다음 영상")
        add(600, "소리 줄여")
        add(700, "유튜브 켜", "네이버 켜", "메모장 열어", "크롬 열어")
    }

    /** 말 전체가 이 꼴일 때만 바로잡는다: 다른 말 속의 글자는 건드리지 않는다. */
    private val WRONG: Map<String, String> = buildMap {
        fun add(right: String, vararg wrong: String) = wrong.forEach { put(key(it), right) }
        add("새 탭", "세 탭", "새 탑", "세 탑", "새 텝", "세 텝", "새 태", "새 탭이")
        add("탭 닫아", "탭 다다", "텝 닫아", "탑 닫아")
        add("뒤로 가", "뒤로 까", "디로 가", "뒤로 과")
        add("새로 고침", "새로 거침", "새로 고친", "새로 코치", "새 로고 침", "세로 고친")
        add("유튜브 켜", "유튜브 케", "유튭 켜", "유트브 켜", "유투브 켜", "너튜브 켜")
        add("네이버 켜", "네이버 케", "내이버 켜", "네 이버 켜")
        add("메모장 열어", "메모장 여러", "메모 장 열어", "메모짱 열어", "매모장 열어")
        add("크롬 열어", "크럼 열어", "크론 열어", "크롬 여러")
        add("일시 정지", "일시 정", "일시 전지", "일 시 정지", "일시 청지")
        add("다시 재생", "다시 재 생", "다시 재상", "다시 제생")
        add("10초 앞으로", "십초 아프로", "10초 아프로", "10초 압으로")
        add("10초 뒤로", "10초 디로", "십초 디로")
        add("전체 화면", "전채 화면", "전체 하면", "전체 화명")
        add("소리 키워", "소리 키어", "소리 끼워", "소리 키 워")
        add("소리 줄여", "소리 줄려", "소리 주려", "소리 줄 여")
        add("음소거", "음 소거", "음소 거", "음소 개", "음 서거", "음쏘거")
        add("스크롤 내려", "스크롤 네려", "스크롤 래려")
        add("스크롤 올려", "스크롤 놀려", "스크롤 올여")
        add("다음 영상", "다음 연상", "다음 용상", "담 영상", "다음 영 상")
        add("창 최소화", "창 최소 화", "창 채소화", "창 최소와", "장 최소화", "창 최소하")
    }

    private fun key(s: String) = s.replace(" ", "").trimEnd('.', '!', '~', '?', ',')

    /** 이름("이지스")을 뗀 말과, 떼기 전의 앞부분. */
    private fun split(text: String): Pair<String, String> {
        val t = text.trim().trimEnd('.', '!', '~', ',', ' ')
        val rest = VoiceName.strip(t)?.rest ?: return "" to t
        return t.removeSuffix(rest) to rest
    }

    /** 잘못 적힌 자주 쓰는 말을 바로잡는다. 아니면 그대로. */
    fun fix(text: String): String {
        val (name, rest) = split(text)
        val right = WRONG[key(rest)] ?: return text
        return name + right
    }

    /** 중간 글 [partial]로 바로 해도 되면 그대로여야 하는 시간(ms), 끝까지 들어야 하면 null. */
    fun stillMs(partial: String): Long? = if (partial.trim().endsWith("?")) null else STILL[key(split(partial).second)]

    /** 말소리가 이만큼 멈춰 있어야 바로 한다("새 탭 … 열지 마"처럼 이어지는 말을 자르지 않게). */
    const val SILENT_MS = 500L
    private const val POLL_MS = 100L

    /**
     * 바로 할 때를 잰다. [need] = [stillMs], [unchanged] = 글이 그대로인 시간, [silent] = 말소리가 멈춘 시간
     * (모르면 null: 하지 않고 조금 뒤 다시 본다). 0이면 지금 하고, 아니면 그만큼 뒤에 다시 잰다.
     */
    fun recheck(need: Long, unchanged: Long, silent: Long?): Long =
        if (silent == null) POLL_MS else maxOf(need - unchanged, SILENT_MS - silent, 0L)

    private val TAILS = setOf("해", "해줘", "해주세요", "줘", "열어", "열어줘", "켜", "켜줘", "해제", "끄기", "캡처", "풀어")

    /** 바로 한 직후에 따로 들어온 말 꼬리: 새 시킴말로 알지 않는다. */
    fun leftover(text: String): Boolean = key(split(text).second) in TAILS

    /** 연습에서 쓰는 뜻 비교: 들은 말이 바라는 말과 같은 일을 시키는가. */
    fun same(want: String, heard: List<String>): Boolean {
        val w = VoiceIntent.parse(want) as? VoiceResult.Do ?: return false
        val said = heard.map { split(fix(it)).second.ifEmpty { it } }
        val h = VoiceIntent.parse(said) as? VoiceResult.Do ?: return false
        return VoiceSeek.exact(w.steps, want) == VoiceSeek.exact(h.steps, said.first())
    }
}

/** "자주 쓰는 말 연습": 노트북에 아무것도 시키지 않고 맞힌 수만 센다. */
data class VoiceDrill(val tries: Int = 0, val hits: Int = 0, val misses: List<String> = emptyList(), val last: String = "") {
    val want: String get() = VoiceFast.PHRASES[tries % VoiceFast.PHRASES.size]

    fun heard(alternatives: List<String>): VoiceDrill {
        val ok = VoiceFast.same(want, alternatives)
        val said = alternatives.firstOrNull().orEmpty()
        return VoiceDrill(tries + 1, hits + if (ok) 1 else 0, if (ok) misses else (misses + "$want → $said").takeLast(100), (if (ok) "맞았어요" else "틀렸어요") + ": “$said”")
    }

    fun skip() = VoiceDrill(tries + 1, hits, (misses + "$want → (건너뜀)").takeLast(100), "건너뛰었어요(틀린 것으로 셈)")

    fun report(): String = "자주 쓰는 말 연습: $hits/$tries 맞음" + if (misses.isEmpty()) "" else "\n틀린 것(바란 말 → 들은 말)\n" + misses.joinToString("\n")
}
