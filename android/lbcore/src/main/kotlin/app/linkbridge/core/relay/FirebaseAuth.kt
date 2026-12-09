package app.linkbridge.core.relay

import app.linkbridge.core.Json

/** 로그인 실패 이유(화면에는 [LoginFailure.userMessage]만 쓴다). */
enum class LoginFailure(val userMessage: String, val needsNewInput: Boolean) {
    WRONG_PASSWORD("비밀번호가 맞지 않아요. 비밀번호를 다시 확인해 주세요.", true),
    NO_ACCOUNT("이 이메일로 만든 계정이 없어요. 콘솔 Authentication > 사용자에 있는 이메일과 같은지 확인해 주세요. (이메일 열거 보호가 켜져 있으면 ‘이메일이나 비밀번호가 맞지 않아요’만 나올 수 있어요.)", true),
    WRONG_CREDENTIALS("이메일이나 비밀번호가 맞지 않아요. 콘솔 Authentication > 사용자에 있는 이메일과 같은지, 비밀번호를 바꾸지 않았는지 확인해 주세요.", true),
    BAD_KEY("웹 API 키가 맞지 않아요. Firebase 콘솔 프로젝트 설정에서 ‘웹 API 키’를 다시 복사해 주세요.", true),
    KEY_BLOCKED("이 키는 쓸 수 없게 막혀 있어요. 콘솔에서 새로 복사해 보세요.", true),
    LOGIN_DISABLED("이 프로젝트에서 이메일/비밀번호 로그인이 꺼져 있어요. Firebase 콘솔 Authentication > 로그인 방법에서 켜 주세요.", true),
    ACCOUNT_DISABLED("이 계정이 사용 중지돼 있어요. Firebase 콘솔에서 계정 상태를 확인해 주세요.", true),
    TOO_MANY("시도가 너무 많아요. 몇 분 쉬었다가 다시 해 주세요.", false),
    NO_NETWORK("인터넷에 닿지 않아요. 다른 사이트가 열린다면 이 Wi-Fi(학교·회사)가 Firebase를 막았을 수 있어요. 모바일 데이터나 다른 Wi-Fi로 바꿔서 다시 눌러 보세요. 같은 Wi-Fi 직접 연결에는 영향이 없어요.", false),
    SERVER("로그인 서버가 지금 응답하지 않아요. 잠시 뒤 다시 시도해 주세요.", false),
    OTHER("로그인하지 못했어요. 입력한 내용을 확인하고 다시 시도해 주세요.", false),
    ;

    /** 서버가 이메일·비밀번호(계정 정보) 자체를 거부했다. 이때만 '다시 로그인' 상태로 굳힌다(6.9.2). 키·설정 문제는 백오프로 다시 시도한다. */
    val rejectsCredentials: Boolean get() = this == WRONG_PASSWORD || this == NO_ACCOUNT || this == WRONG_CREDENTIALS || this == ACCOUNT_DISABLED
}

/** 로그인·갱신으로 얻은 토큰. [toString]은 값을 가린다. */
class AuthTokens(val idToken: String, val refreshToken: String, val expiresInSec: Long, val uid: String) {
    override fun toString() = "AuthTokens(***)"
}

class AuthResult private constructor(val tokens: AuthTokens?, val failure: LoginFailure?) {
    val ok: Boolean get() = tokens != null

    companion object {
        fun ok(t: AuthTokens) = AuthResult(t, null)
        fun fail(f: LoginFailure) = AuthResult(null, f)
    }
}

/**
 * Identity Toolkit(이메일/비밀번호 로그인)와 securetoken(토큰 갱신) REST. 비밀(비밀번호·키·토큰)은 이 객체 밖으로 새지 않는다:
 * 실패 결과는 [LoginFailure] 종류만 돌려주고 서버 응답 본문·URL은 어디에도 남기지 않는다.
 */
class FirebaseAuth(private val http: RelayHttp, private val endpoints: RelayEndpoints) {
    fun signIn(c: RelayCredentials): AuthResult {
        val body = Json.Obj(
            linkedMapOf(
                "email" to Json.Str(c.email), "password" to Json.Str(c.password), "returnSecureToken" to Json.Bool(true),
            ),
        ).toBytes()
        val r = try {
            http.request(
                "POST", "${endpoints.identityBase}/v1/accounts:signInWithPassword?key=${enc(c.apiKey)}",
                mapOf("Content-Type" to "application/json"), body,
            )
        } catch (e: RelayNetException) {
            return AuthResult.fail(LoginFailure.NO_NETWORK)
        }
        if (r.ok) return parseTokens(r, "idToken", "refreshToken", "expiresIn", "localId")
        return AuthResult.fail(classify(r, signIn = true))
    }

    /** 갱신 토큰으로 새 idToken을 받는다. 거부되면 [LoginFailure] 중 하나(비밀번호가 바뀌었거나 계정이 사라졌거나 사용 중지). */
    fun refresh(refreshToken: String, apiKey: String): AuthResult {
        val form = "grant_type=refresh_token&refresh_token=${enc(refreshToken)}".toByteArray(Charsets.US_ASCII)
        val r = try {
            http.request(
                "POST", "${endpoints.secureTokenBase}/v1/token?key=${enc(apiKey)}",
                mapOf("Content-Type" to "application/x-www-form-urlencoded"), form,
            )
        } catch (e: RelayNetException) {
            return AuthResult.fail(LoginFailure.NO_NETWORK)
        }
        if (r.ok) return parseTokens(r, "id_token", "refresh_token", "expires_in", "user_id")
        return AuthResult.fail(classify(r, signIn = false))
    }

    private fun parseTokens(r: HttpResponse, idK: String, refK: String, expK: String, uidK: String): AuthResult {
        val o = runCatching { Json.parseObject(r.body) }.getOrNull() ?: return AuthResult.fail(LoginFailure.OTHER)
        val id = (o[idK] as? Json.Str)?.v
        val ref = (o[refK] as? Json.Str)?.v
        val exp = ((o[expK] as? Json.Str)?.v ?: (o[expK] as? Json.Num)?.text)?.toLongOrNull() ?: 3600
        val uid = (o[uidK] as? Json.Str)?.v ?: ""
        if (id.isNullOrEmpty() || ref.isNullOrEmpty()) return AuthResult.fail(LoginFailure.OTHER)
        return AuthResult.ok(AuthTokens(id, ref, exp.coerceIn(60, 86_400), uid))
    }

    /** 서버의 오류 메시지 문자열(예: `EMAIL_NOT_FOUND`, `TOO_MANY_ATTEMPTS_TRY_LATER : ...`)을 쉬운 분류로 바꾼다. */
    private fun classify(r: HttpResponse, signIn: Boolean): LoginFailure {
        if (r.code >= 500) return LoginFailure.SERVER
        val text = r.text()
        val msg = runCatching { ((Json.parseObject(r.body)["error"] as? Json.Obj)?.get("message") as? Json.Str)?.v }.getOrNull().orEmpty()
        val all = "$msg $text"
        return when {
            all.contains("API_KEY_INVALID") || all.contains("API key not valid") || all.contains("API_KEY_NOT_FOUND") -> LoginFailure.BAD_KEY
            all.contains("API_KEY_HTTP_REFERRER_BLOCKED") || all.contains("API_KEY_ANDROID_APP_BLOCKED") ||
                all.contains("API_KEY_SERVICE_BLOCKED") || all.contains("PERMISSION_DENIED") || r.code == 403 -> LoginFailure.KEY_BLOCKED
            msg.startsWith("EMAIL_NOT_FOUND") || msg.startsWith("USER_NOT_FOUND") -> LoginFailure.NO_ACCOUNT
            msg.startsWith("INVALID_PASSWORD") -> LoginFailure.WRONG_PASSWORD
            msg.startsWith("INVALID_LOGIN_CREDENTIALS") || msg.startsWith("INVALID_EMAIL") -> LoginFailure.WRONG_CREDENTIALS
            msg.startsWith("USER_DISABLED") -> LoginFailure.ACCOUNT_DISABLED
            msg.startsWith("OPERATION_NOT_ALLOWED") || msg.startsWith("PASSWORD_LOGIN_DISABLED") -> LoginFailure.LOGIN_DISABLED
            msg.startsWith("TOO_MANY_ATTEMPTS") -> LoginFailure.TOO_MANY
            // 갱신 토큰 거부: 비밀번호 변경·계정 변경 뒤에는 처음부터 다시 로그인해야 한다.
            !signIn && (msg.startsWith("TOKEN_EXPIRED") || msg.startsWith("INVALID_REFRESH_TOKEN") || msg.startsWith("CREDENTIAL_TOO_OLD")) ->
                LoginFailure.WRONG_PASSWORD
            else -> LoginFailure.OTHER
        }
    }

    private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
}
