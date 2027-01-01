package app.linkbridge.core

/**
 * 폰 알림 → 노트북 표시(NOTIFICATION 0x0401, 규격 2.6)의 판정과 본문 만들기. 안드로이드 API 없이 시험한다.
 *
 * 규칙(규격·STATE 확정): 인증번호(OTP)와 은행·금융 앱 알림은 **아예 보내지 않고** 막은 건수만 센다. 메신저 앱은 기본으로 앱 이름만 보낸다
 * (`redacted=app_only`; 사용자가 설정에서 켜면 내용도 보낸다). 사용자가 끈 앱·진행 중 알림·그룹 요약·통화 중·미디어 알림은 보내지 않는다. 걸려 온 전화는 "전화가 왔어요"로 알린다.
 */
object NotificationMirror {
    const val MAX_TITLE = 200
    const val MAX_TEXT = 4096
    const val FEATURE = "notification"

    /** 안드로이드 알림에서 뽑은 값. */
    class Raw(
        val key: String, val pkg: String, val appName: String, val title: String?, val text: String?, val postedAt: Long,
        val ongoing: Boolean = false, val groupSummary: Boolean = false, val category: String? = null, val canReply: Boolean = false,
        /** 지금 울리고 있는 걸려 온 전화. */
        val ringing: Boolean = false,
    )

    /** 사용자 설정. */
    class Rules(val disabledApps: Set<String> = emptySet(), val messengerBody: Boolean = false, val ownPackage: String = "")

    enum class Verdict { SEND, SEND_APP_ONLY, SKIP, BLOCKED }

    private val MESSENGERS = setOf(
        "com.kakao.talk", "org.telegram.messenger", "com.whatsapp", "jp.naver.line.android", "com.facebook.orca",
        "com.samsung.android.messaging", "com.google.android.apps.messaging", "com.discord", "com.instagram.android", "org.thoughtcrime.securesms",
    )

    private val BANK_PREFIXES = listOf(
        "com.kbstar", "com.shinhan", "com.wooribank", "com.nh", "com.hanabank", "kr.co.hanabank", "com.kakaobank", "viva.republica.toss",
        "com.kebhana", "com.ibk", "kr.co.citibank", "com.scbank", "com.sc.", "com.epost", "com.knb", "com.busanbank", "com.dgb", "com.suhyup",
        "com.kftc", "com.samsungcard", "com.hyundaicard", "com.lcc", "kr.co.samsungcard", "com.kbcard", "com.nonghyup", "com.bccard",
        "com.nhn.android.payapp", "com.kakaopay", "com.naverfin", "net.ib.android",
    )

    private val OTP_WORDS = listOf("인증번호", "인증 번호", "인증코드", "인증 코드", "verification code", "security code", "one-time", "otp", "승인번호", "비밀번호")
    private val DIGITS = Regex("\\b\\d{4,8}\\b")

    fun isMessenger(pkg: String) = pkg in MESSENGERS
    fun isBank(pkg: String) = BANK_PREFIXES.any { pkg.startsWith(it) }

    private val CODE_WORDS = listOf("code", "코드", "pin", "인증", "otp", "passcode", "승인", "security", "verify", "확인번호", "비밀")

    fun looksLikeOtp(title: String?, text: String?): Boolean {
        val s = ((title ?: "") + " " + (text ?: "")).lowercase()
        if (OTP_WORDS.any { it in s } && DIGITS.containsMatchIn(s)) return true
        // "Your code is 123456", "G-123456", "PIN 1234"처럼 말이 달라도 코드 말과 숫자가 같이 있으면 막는다.
        return CODE_WORDS.any { it in s } && Regex("(?<![\\d])\\d{4,8}(?![\\d])").containsMatchIn(s)
    }

    fun decide(r: Raw, rules: Rules): Verdict {
        if (r.pkg == rules.ownPackage || r.pkg == "android" || r.pkg == "com.android.systemui") return Verdict.SKIP
        if (r.pkg in rules.disabledApps) return Verdict.SKIP
        // 걸려 온 전화는 진행 중 알림이어도 알린다. 이름은 메신저 내용과 같은 스위치를 켰을 때만.
        // 통화 모양 알림은 아무 앱이나 만들 수 있다: 은행·인증번호 막기는 여기서도 한다.
        if (r.ringing && (isBank(r.pkg) || looksLikeOtp(null, r.text))) return Verdict.BLOCKED
        if (r.ringing) return if (rules.messengerBody) Verdict.SEND else Verdict.SEND_APP_ONLY
        if (r.ongoing || r.groupSummary) return Verdict.SKIP
        if (r.category in setOf("call", "transport", "progress", "service", "sys", "navigation", "alarm")) return Verdict.SKIP
        if (isBank(r.pkg) || looksLikeOtp(r.title, r.text)) return Verdict.BLOCKED
        if (r.title.isNullOrBlank() && r.text.isNullOrBlank()) return Verdict.SKIP
        if (isMessenger(r.pkg) && !rules.messengerBody) return Verdict.SEND_APP_ONLY
        return Verdict.SEND
    }

    private fun clean(s: String?, max: Int): String {
        val t = (s ?: "").map { if (it.isISOControl() && it != '\n') ' ' else it }.joinToString("")
        return if (t.length > max) t.substring(0, max) else t
    }

    /** NOTIFICATION 본문. [verdict]가 SEND·SEND_APP_ONLY일 때만 부른다. */
    fun body(r: Raw, appOnly: Boolean): ByteArray {
        val m = LinkedHashMap<String, Json>()
        m["notif_id"] = Json.Str(r.key.take(200))
        m["app_package"] = Json.Str(r.pkg.take(200))
        m["app_name"] = Json.Str(clean(r.appName, 100))
        m["title"] = Json.Str(if (appOnly) "" else clean(r.title, MAX_TITLE))
        m["text"] = Json.Str(if (appOnly) "" else clean(r.text, MAX_TEXT))
        m["redacted"] = Json.Str(if (appOnly) "app_only" else "none")
        // 답장: 글자 답장 동작(RemoteInput)이 있고 사용자가 허용했고 내용을 숨기지 않을 때만(규격 2.6 [검증 필요: 앱마다 다름]).
        m["can_reply"] = Json.Bool(r.canReply && !appOnly)
        m["ts_posted"] = Json.Num(r.postedAt.toString())
        return Json.Obj(m).toBytes()
    }
}
