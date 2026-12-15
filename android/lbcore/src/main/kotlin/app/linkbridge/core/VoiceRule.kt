package app.linkbridge.core

/**
 * 말로 규칙 만들기(29): 정해진 문형("충전 80%면 알려 줘")을 조건 예약(㊸) 초안([SchedMessages.Draft])으로 바꾼다. AI·인터넷 없음.
 * 지원 동작은 **알림뿐**이다(삭제·전송·종료 같은 위험한 동작은 말로 만들지 않고 목록 선택을 안내한다). 목록에 없는 말은 거짓으로 추측하지 않고 실패와 예시를 돌려준다.
 * 음성 입력(17 받아쓰기)이 준 글도 같은 규칙으로 읽는다("프로", "퍼센트", "%" 모두 허용; 한글 숫자 읽기는 지원하지 않는다).
 */
object VoiceRule {
    val EXAMPLES = listOf(
        "충전 80%면 알려 줘",
        "배터리가 20% 이하면 알려 줘",
        "충전선 빠지면 알려 줘",
        "CPU 90% 이상 5분 이어지면 알려 줘",
        "오후 6시 30분에 알려 줘",
        "배터리 20% 이하이고 충전선 빠지면 매번 알려 줘",
    )

    sealed class Parsed {
        class Ok(val draft: SchedMessages.Draft, val summary: String) : Parsed()
        class Fail(val reason: String) : Parsed()
    }

    private val DANGER = Regex("삭제|지워|지우|전송|보내|종료|꺼 ?줘|끄|잠가|잠금|닫아|실행|열어|복사|포맷")
    private val NOTIFY = Regex("알려|알림|알려줘|알려 ?주")
    private val SPLIT_AND = Regex("\\s*(?:그리고|이면서|이고|하고|면서)\\s*")
    private val SPLIT_OR = Regex("\\s*(?:또는|거나)\\s*")
    private val PCT = "(\\d{1,3})\\s*(?:%|퍼센트|프로|퍼)"

    private fun norm(t: String) = t.trim().replace(Regex("[.!?~]+$"), "").replace(Regex("\\s+"), " ")

    /** 한 조건 조각을 읽는다. 못 읽으면 null, 모호하면 [Ambiguous]. */
    private class Ambiguous(val msg: String)

    private fun clause(c0: String): Any? {
        val c = c0.trim()
        // 시각
        Regex("(오전|오후|저녁|밤|아침)?\\s*(\\d{1,2})\\s*시\\s*(?:(\\d{1,2})\\s*분)?").find(c)?.let { m ->
            if (!Regex("(이후|되면|에|까지|부터)").containsMatchIn(c.substring(m.range.last + 1)) && !c.endsWith("시") && m.groupValues[3].isEmpty()) return null
            var h = m.groupValues[2].toInt(); val mi = m.groupValues[3].ifEmpty { "0" }.toInt()
            val ap = m.groupValues[1]
            if ((ap == "오후" || ap == "저녁" || ap == "밤") && h < 12) h += 12
            if (ap == "오전" && h == 12) h = 0
            return SchedMessages.Cond.Time(h, mi).takeIf { it.valid() }
        }
        Regex("(\\d{1,2}):(\\d{2})").find(c)?.let { m ->
            return SchedMessages.Cond.Time(m.groupValues[1].toInt(), m.groupValues[2].toInt()).takeIf { it.valid() }
        }
        // CPU
        if (Regex("cpu|씨피유|프로세서", RegexOption.IGNORE_CASE).containsMatchIn(c)) {
            val pct = Regex(PCT).find(c)?.groupValues?.get(1)?.toIntOrNull() ?: return null
            val mins = Regex("(\\d{1,2})\\s*분").find(c)?.groupValues?.get(1)?.toIntOrNull() ?: return Ambiguous("CPU는 몇 분 이어질 때인지 말해 주세요(예: CPU 90% 이상 5분 이어지면).")
            return SchedMessages.Cond.Cpu(pct, mins).takeIf { it.valid() }
        }
        // 충전선
        if (c.contains("충전선") || c.contains("충전기") || c.contains("전원선") || c.contains("전원")) {
            if (Regex("빠지|뽑|분리|끊기|빠졌").containsMatchIn(c)) return SchedMessages.Cond.Unplugged
            if (Regex("꽂|연결|꽂히|꽂으|물리|연결되").containsMatchIn(c)) return SchedMessages.Cond.Plugged
            return Ambiguous("충전선이 '빠지면'인지 '연결되면'인지 말해 주세요.")
        }
        // 배터리·충전 N%
        if (c.contains("배터리") || c.contains("충전") || c.contains("전지")) {
            val pct = Regex(PCT).find(c)?.groupValues?.get(1)?.toIntOrNull() ?: return null
            return when {
                Regex("이하|미만|밑|아래|떨어지|내려가|낮").containsMatchIn(c) -> SchedMessages.Cond.PercentAtMost(pct)
                Regex("이상|넘|초과|올라|높").containsMatchIn(c) -> SchedMessages.Cond.PercentAtLeast(pct)
                c.contains("충전") && !c.contains("배터리") -> SchedMessages.Cond.PercentAtLeast(pct) // "충전 80%면" = 80%까지 찼을 때
                else -> Ambiguous("배터리 $pct%가 '이상'일 때인지 '이하'일 때인지 말해 주세요.")
            }?.takeIf { (it as? SchedMessages.Cond)?.valid() != false }
        }
        return null
    }

    fun parse(input: String): Parsed {
        val t = norm(input)
        if (t.isEmpty()) return Parsed.Fail("말하거나 글을 입력해 주세요.")
        if (DANGER.containsMatchIn(t)) return Parsed.Fail("말로는 '알려 줘' 규칙만 만들 수 있어요. 삭제·전송·종료 같은 동작은 목록에서 직접 고르세요.")
        if (!NOTIFY.containsMatchIn(t)) return Parsed.Fail("끝을 '알려 줘'로 말해 주세요. 예: ${EXAMPLES[0]}")
        val repeat = if (Regex("매번|마다|때마다|계속").containsMatchIn(t)) SchedMessages.Repeat.EVERY else SchedMessages.Repeat.ONCE
        var body = t.replace(Regex("(한 ?번만|매번|때마다|마다|알려 ?줘요?|알려 ?주세요|알려 ?줄래|알림 ?줘|알림)"), " ").replace(Regex("\\s+"), " ").trim()
        val join = if (SPLIT_OR.containsMatchIn(body)) SchedMessages.Join.OR else SchedMessages.Join.AND
        val parts = (if (join == SchedMessages.Join.OR) SPLIT_OR else SPLIT_AND).split(body).map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty() || parts.size > SchedMessages.MAX_CONDS) return Parsed.Fail("조건은 1~${SchedMessages.MAX_CONDS}개까지 말할 수 있어요.")
        val conds = ArrayList<SchedMessages.Cond>()
        for (p in parts) {
            when (val c = clause(p)) {
                is SchedMessages.Cond -> conds += c
                is Ambiguous -> return Parsed.Fail(c.msg)
                else -> return Parsed.Fail("'$p' 부분을 이해하지 못했어요. 아래 목록에서 직접 고르거나 예시처럼 말해 주세요.")
            }
        }
        val d = SchedMessages.Draft(conds, join, repeat)
        if (!d.valid()) return Parsed.Fail("조건이 올바르지 않아요(같은 조건 두 번, 범위 밖의 숫자 등). 목록에서 직접 고르세요.")
        return Parsed.Ok(d, d.label())
    }
}
