package app.linkbridge.core

/**
 * 화면 개편(조종·도구 탭)에서 쓰는 순수 규칙: 기능 카드 머리줄의 "지금 쓸 수 있나" 한 줄과 도구 찾기 상자의 걸러내기.
 * 연결·허용 상태를 읽는 일은 화면 쪽이 하고, 여기서는 읽은 값으로 문구만 고른다(JVM 시험 대상).
 */
object FeatureAvailability {
    enum class Kind { READY, PHONE_ONLY, NO_PAIRED, OFFLINE, RELAY_ONLY, NOT_ADVERTISED }

    data class Result(val kind: Kind, val text: String) {
        /** 눌러서 실제로 시작할 수 있는 상태인가(폰만으로 되는 기능 포함). */
        val ready: Boolean get() = kind == Kind.READY || kind == Kind.PHONE_ONLY
    }

    /**
     * @param needsLaptop 노트북이 필요 없는 기능(폰 안에서만 도는 것)이면 false.
     * @param hasPaired 등록된 노트북이 하나라도 있는가.
     * @param direct 같은 Wi-Fi로 직접 연결된 노트북이 있는가.
     * @param viaRelay 인터넷 중계로만이라도 연결돼 있는가(직접 연결이 없을 때 의미 있다).
     * @param advertised 직접 연결된 노트북이 이 기능을 알리는가(노트북 쪽 스위치가 꺼져 있거나 지원하지 않으면 false).
     * @param needsDirect 인터넷 중계로는 안 되는 기능인가.
     * @param laptopSwitch 노트북 앱에서 켜야 하는 스위치 이름(예: "폰이 화면 보기·조작 허용").
     * @param laptopWhere 그 스위치가 있는 노트북 앱 화면(예: "조종 허용").
     */
    fun evaluate(
        needsLaptop: Boolean = true,
        hasPaired: Boolean,
        direct: Boolean,
        viaRelay: Boolean = false,
        advertised: Boolean = true,
        needsDirect: Boolean = true,
        laptopSwitch: String = "",
        laptopWhere: String = "",
    ): Result {
        if (!needsLaptop) return Result(Kind.PHONE_ONLY, "노트북 없이 폰만으로 쓸 수 있어요.")
        if (!hasPaired) return Result(Kind.NO_PAIRED, "먼저 [연결] 탭에서 노트북을 등록해 주세요.")
        if (!direct && !viaRelay) return Result(Kind.OFFLINE, "노트북과 연결돼 있지 않아요. [연결] 탭에서 상태를 확인해 주세요.")
        if (!direct) {
            return if (needsDirect) Result(Kind.RELAY_ONLY, "같은 Wi-Fi로 직접 연결돼야 해요. 지금은 인터넷으로만 연결돼 있어요.")
            else Result(Kind.READY, "쓸 수 있어요.")
        }
        if (!advertised) return Result(Kind.NOT_ADVERTISED, offText(laptopSwitch, laptopWhere))
        return Result(Kind.READY, "쓸 수 있어요.")
    }

    /** 노트북 쪽 허용이 꺼져 있을 때의 한 줄 안내(어디서 켜는지 포함). */
    fun offText(laptopSwitch: String, laptopWhere: String): String {
        val sw = laptopSwitch.trim()
        val where = laptopWhere.trim()
        return when {
            sw.isEmpty() && where.isEmpty() -> "노트북 앱에서 이 기능이 꺼져 있거나 이 노트북이 지원하지 않아요."
            where.isEmpty() -> "노트북 앱에서 '$sw'을(를) 켜 주세요. 이미 켰다면 연결을 한 번 껐다 켜면 반영돼요."
            sw.isEmpty() -> "노트북 앱 [$where]에서 켜 주세요. 이미 켰다면 연결을 한 번 껐다 켜면 반영돼요."
            else -> "노트북 앱 [$where]에서 '$sw'을(를) 켜 주세요. 이미 켰다면 연결을 한 번 껐다 켜면 반영돼요."
        }
    }

    /** 머리줄에 보일 아주 짧은 상태 이름. */
    fun badge(r: Result): String = when (r.kind) {
        Kind.READY -> "쓸 수 있음"
        Kind.PHONE_ONLY -> "폰만으로 됨"
        Kind.NO_PAIRED -> "노트북 필요"
        Kind.OFFLINE -> "연결 안 됨"
        Kind.RELAY_ONLY -> "같은 Wi-Fi 필요"
        Kind.NOT_ADVERTISED -> "허용 꺼짐"
    }
}

/**
 * 도구·조종 찾기 상자: 공백으로 나눈 낱말이 제목·설명·덧붙인 낱말 어디에든 모두 들어 있으면 보인다(대소문자 무시). 빈 입력은 모두 보인다.
 * 한글 초성(예: "ㅈㅋㅇ"=지킴이)과 자주 쓰는 비슷한 말([ALIASES])로도 찾는다.
 */
object ToolFilter {
    private const val CHO = "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ"

    /** 한글 글자를 초성으로 바꾼 글(다른 글자는 그대로). */
    fun initials(s: String): String = buildString {
        for (c in s) {
            if (c in '\uAC00'..'\uD7A3') append(CHO[(c.code - 0xAC00) / 588]) else append(c)
        }
    }

    private fun isJamoWord(w: String) = w.isNotEmpty() && w.all { it in CHO }

    /** 사람들이 다르게 부르는 말 -> 기능 이름에 있는 말. */
    val ALIASES: Map<String, String> = mapOf(
        "사진" to "카메라 그림 이미지", "스크린샷" to "화면 조준 캡처", "도난" to "지킴이 경보", "배터리" to "전원 충전",
        "느림" to "진단 성능", "백업" to "금고 복원", "음성" to "받아쓰기 마이크 소리", "타이머" to "시간 알림",
        "마우스" to "터치패드 커서", "키보드" to "통합 입력 타자", "보안" to "지문 승인 열쇠", "공유" to "우편함 모둠판",
    )

    fun matches(query: String, vararg texts: String): Boolean {
        val words = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return true
        val raw = texts.joinToString(" ").lowercase()
        val ini = initials(raw)
        return words.all { w ->
            w in raw || (isJamoWord(w) && w in ini) || (ALIASES[w]?.split(' ')?.any { it in raw } == true)
        }
    }
}

/** 자주 쓰는 기능 고르기: 고정한 것 먼저(고정 순서대로), 그다음 많이 연 순서(같으면 이름 순). 모르는 항목은 [known]이 있으면 걸러낸다. */
object FrequentRank {
    fun pick(pinned: List<String>, counts: Map<String, Int>, n: Int, known: Set<String>? = null): List<String> {
        val out = LinkedHashSet<String>()
        for (p in pinned) if (known == null || p in known) out += p
        for ((k, _) in counts.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })) {
            if (known == null || k in known) out += k
        }
        return out.take(n)
    }
}
