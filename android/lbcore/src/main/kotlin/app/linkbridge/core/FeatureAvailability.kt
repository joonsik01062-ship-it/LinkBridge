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

/** 도구·조종 찾기 상자: 공백으로 나눈 낱말이 제목·설명·덧붙인 낱말 어디에든 모두 들어 있으면 보인다(대소문자 무시). 빈 입력은 모두 보인다. */
object ToolFilter {
    fun matches(query: String, vararg texts: String): Boolean {
        val words = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return true
        val hay = texts.joinToString(" ").lowercase()
        return words.all { it in hay }
    }
}
