package app.linkbridge.core.relay

import app.linkbridge.core.Json

/** 접속 주소. 운영 값은 규격 6.1(프로젝트 `linkbridge-233ce`). 시험에서는 로컬 모의 서버 주소로 바꾼다. */
data class RelayEndpoints(
    val identityBase: String = "https://identitytoolkit.googleapis.com",
    val secureTokenBase: String = "https://securetoken.googleapis.com",
    val dbUrl: String = "https://linkbridge-233ce-default-rtdb.asia-southeast1.firebasedatabase.app",
) {
    val dbBase: String get() = dbUrl.trimEnd('/')
}

/**
 * 사용자가 입력한 접속 정보. **비밀번호와 키를 문자열로 만들지 않도록** [toString]은 값을 가린다.
 * 같은 이유로 data class를 쓰지 않는다(자동 생성 toString·copy 노출 방지).
 */
class RelayCredentials(val email: String, val password: String, val apiKey: String) {
    override fun toString() = "RelayCredentials(email=${maskEmail(email)}, password=***, apiKey=***)"
    override fun equals(other: Any?) = other is RelayCredentials && email == other.email && password == other.password && apiKey == other.apiKey
    override fun hashCode() = email.hashCode() * 31 + apiKey.hashCode()
}

/** 로그에 이메일이 그대로 나가지 않게 앞 한 글자만 남긴다. */
fun maskEmail(e: String): String {
    val at = e.indexOf('@')
    return if (at <= 0) "***" else e.substring(0, 1) + "***" + e.substring(at)
}

/**
 * 암호화 저장소에 들어가는 중계 설정. 화면·로그에는 [toString]만 써도 비밀이 나오지 않는다.
 * [enabled]가 null이면 "아직 정하지 않음"이고 로그인이 확인된 상태에서는 켜짐으로 본다(설정 완료 시 기본 켜짐).
 */
class RelaySettings(
    val email: String = "",
    val password: String = "",
    val apiKey: String = "",
    val enabled: Boolean? = null,
    /** 마지막 로그인 확인이 성공한 시각(없으면 아직 확인 안 함). */
    val verifiedAtMs: Long? = null,
    /** 비밀번호 거부(바뀜 등)가 확인돼 다시 로그인해야 한다. 로그인 확인이 성공하거나 입력이 바뀌면 지운다. */
    val needsRelogin: Boolean = false,
    /** 마지막으로 안 월별 소형 사용량(저장해 둬서 서비스가 꺼져 있어도 화면에 보인다). */
    val usageMonth: String? = null,
    val usageCount: Long = 0,
    val usageBytes: Long = 0,
) {
    val configured: Boolean get() = email.isNotEmpty() && password.isNotEmpty() && apiKey.isNotEmpty()
    val loggedIn: Boolean get() = configured && verifiedAtMs != null && !needsRelogin
    val effectiveEnabled: Boolean get() = configured && verifiedAtMs != null && (enabled ?: true)
    fun credentials() = RelayCredentials(email, password, apiKey)
    fun sameCredentials(o: RelaySettings) = email == o.email && password == o.password && apiKey == o.apiKey

    fun copy(
        email: String = this.email, password: String = this.password, apiKey: String = this.apiKey,
        enabled: Boolean? = this.enabled, verifiedAtMs: Long? = this.verifiedAtMs, needsRelogin: Boolean = this.needsRelogin,
        usageMonth: String? = this.usageMonth, usageCount: Long = this.usageCount, usageBytes: Long = this.usageBytes,
    ) = RelaySettings(email, password, apiKey, enabled, verifiedAtMs, needsRelogin, usageMonth, usageCount, usageBytes)

    override fun toString() =
        "RelaySettings(email=${maskEmail(email)}, configured=$configured, enabled=$enabled, verified=${verifiedAtMs != null}, needsRelogin=$needsRelogin)"

    fun toJson(): Json.Obj {
        val m = LinkedHashMap<String, Json>()
        m["email"] = Json.Str(email); m["password"] = Json.Str(password); m["api_key"] = Json.Str(apiKey)
        enabled?.let { m["enabled"] = Json.Bool(it) }
        verifiedAtMs?.let { m["verified_at"] = Json.num(it) }
        m["needs_relogin"] = Json.Bool(needsRelogin)
        usageMonth?.let { m["usage_month"] = Json.Str(it) }
        m["usage_count"] = Json.num(usageCount); m["usage_bytes"] = Json.num(usageBytes)
        return Json.Obj(m)
    }

    companion object {
        fun fromJson(o: Json.Obj): RelaySettings {
            fun s(k: String) = (o[k] as? Json.Str)?.v ?: ""
            fun l(k: String) = ((o[k] as? Json.Num)?.text)?.toLongOrNull()
            return RelaySettings(
                email = s("email"), password = s("password"), apiKey = s("api_key"),
                enabled = (o["enabled"] as? Json.Bool)?.v, verifiedAtMs = l("verified_at"),
                needsRelogin = (o["needs_relogin"] as? Json.Bool)?.v ?: false,
                usageMonth = (o["usage_month"] as? Json.Str)?.v, usageCount = l("usage_count") ?: 0, usageBytes = l("usage_bytes") ?: 0,
            )
        }
    }
}

/** 입력 검증(화면에서 서버에 묻기 전에 걸러 쉬운 말로 알린다). */
object RelayInputCheck {
    enum class Problem { EMAIL_EMPTY, EMAIL_FORMAT, PASSWORD_SHORT, PASSWORD_LONG, KEY_EMPTY, KEY_FORMAT }

    const val PASSWORD_MAX = 128
    const val KEY_LENGTH = 39

    private val EMAIL = Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")
    private val KEY = Regex("^AIza[0-9A-Za-z_-]{35}$")

    /** 붙여넣기 때 따라오는 앞뒤 공백·줄바꿈·따옴표·쉼표를 지운다(X4, 노트북과 같은 규칙). 가운데는 건드리지 않는다. */
    fun cleanKey(s: String) = s.trim { it.isWhitespace() || it in "\"'`,\u201C\u201D\u2018\u2019" }
    fun cleanEmail(s: String) = s.trim()

    fun email(s: String): Problem? = when {
        s.isBlank() -> Problem.EMAIL_EMPTY
        !EMAIL.matches(s.trim()) -> Problem.EMAIL_FORMAT
        else -> null
    }

    /** Firebase 이메일/비밀번호 계정의 최소 길이는 6자. 앞뒤 공백은 비밀번호의 일부이므로 건드리지 않는다. */
    fun password(s: String): Problem? {
        val n = s.codePointCount(0, s.length) // 글자 수(X4)
        return when { n < 6 -> Problem.PASSWORD_SHORT; n > PASSWORD_MAX -> Problem.PASSWORD_LONG; else -> null }
    }

    fun apiKey(s: String): Problem? = when {
        cleanKey(s).isEmpty() -> Problem.KEY_EMPTY
        !KEY.matches(cleanKey(s)) -> Problem.KEY_FORMAT
        else -> null
    }
}
