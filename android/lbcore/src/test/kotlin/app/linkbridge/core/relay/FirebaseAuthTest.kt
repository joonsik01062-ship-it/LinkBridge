package app.linkbridge.core.relay

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** ① 로그인·토큰 갱신(모의 서버). 실패 이유가 쉬운 분류로 나뉘고 비밀이 문자열에 남지 않는지. */
class FirebaseAuthTest {
    private fun env() = RelayEnv()

    private fun cred(e: RelayEnv, pw: String = e.password, key: String = e.mock.apiKey, email: String = e.email) = RelayCredentials(email, pw, key)

    @Test
    fun `로그인 성공과 토큰 갱신`(): Unit = env().use { e ->
        val auth = FirebaseAuth(UrlConnectionHttp(), e.mock.endpoints)
        val r = auth.signIn(cred(e))
        assertTrue(r.ok)
        val t = r.tokens!!
        assertEquals(e.ownerUid, t.uid)
        assertEquals(3600, t.expiresInSec)
        val r2 = auth.refresh(t.refreshToken, e.mock.apiKey)
        assertTrue(r2.ok)
        assertNotNull(r2.tokens)
        assertEquals(1, e.mock.signIns.get()); assertEquals(1, e.mock.refreshes.get())
    }

    @Test
    fun `실패 이유가 쉬운 말로 나뉜다`(): Unit = env().use { e ->
        val auth = FirebaseAuth(UrlConnectionHttp(), e.mock.endpoints)
        assertEquals(LoginFailure.WRONG_PASSWORD, auth.signIn(cred(e, pw = "nope-nope")).failure)
        assertEquals(LoginFailure.NO_ACCOUNT, auth.signIn(cred(e, email = "nobody@example.com")).failure)
        assertEquals(LoginFailure.BAD_KEY, auth.signIn(cred(e, key = "AIzaSyWRONGWRONGWRONGWRONGWRONGWRONGWRO")).failure)
        // 갱신 토큰이 거부되면(비밀번호 변경 등) 다시 로그인이 필요한 분류
        assertEquals(LoginFailure.WRONG_PASSWORD, auth.refresh("ref-unknown", e.mock.apiKey).failure)
        for (f in LoginFailure.entries) assertTrue(f.userMessage.isNotBlank())
    }

    @Test
    fun `서버에 닿지 않으면 네트워크 없음`(): Unit = env().use { e ->
        val dead = RelayEndpoints("http://127.0.0.1:1/identity", "http://127.0.0.1:1/secure", "http://127.0.0.1:1/db")
        val r = FirebaseAuth(UrlConnectionHttp(), dead).signIn(cred(e))
        assertEquals(LoginFailure.NO_NETWORK, r.failure)
        assertFalse(LoginFailure.NO_NETWORK.needsNewInput) // 입력 문제가 아니므로 '다시 로그인' 상태로 만들지 않는다
    }

    @Test
    fun `비밀은 문자열 표현에 남지 않는다`(): Unit = env().use { e ->
        val c = cred(e)
        assertFalse(c.toString().contains(e.password)); assertFalse(c.toString().contains(e.mock.apiKey))
        assertFalse(c.toString().contains(e.email))
        val t = FirebaseAuth(UrlConnectionHttp(), e.mock.endpoints).signIn(c).tokens!!
        assertFalse(t.toString().contains(t.idToken)); assertFalse(t.toString().contains(t.refreshToken))
        val s = RelaySettings(e.email, e.password, e.mock.apiKey, true, 1)
        for (secret in listOf(e.password, e.mock.apiKey, e.email)) assertFalse(s.toString().contains(secret), s.toString())
    }

    @Test
    fun `네트워크 예외 메시지에 주소와 키가 들어가지 않는다`() {
        val secret = "AIzaSyPLEASEDONOTLEAKTHISKEY0000000000000"
        val ex = runCatching {
            UrlConnectionHttp().request("POST", "http://127.0.0.1:1/identity/v1/accounts:signInWithPassword?key=$secret&auth=tok-secret", body = byteArrayOf(1))
        }.exceptionOrNull()
        assertNotNull(ex)
        assertTrue(ex is RelayNetException)
        assertFalse(ex.toString().contains(secret) || ex.message.orEmpty().contains("tok-secret") || ex.message.orEmpty().contains("127.0.0.1"), ex.toString())
        // https가 아니면(로컬 시험 서버 제외) 비밀이 평문으로 나가지 않도록 거부한다
        val bad = runCatching { UrlConnectionHttp().request("GET", "http://example.com/x?key=$secret") }.exceptionOrNull()
        assertNotNull(bad)
        assertFalse(bad.toString().contains(secret), bad.toString())
        assertNull(null)
    }
}
