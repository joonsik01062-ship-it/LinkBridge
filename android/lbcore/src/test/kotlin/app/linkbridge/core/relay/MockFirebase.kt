package app.linkbridge.core.relay

import app.linkbridge.core.Json
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** data class의 자동 toString이 아니라 JSON 직렬화 결과. */
fun jtext(j: Json): String = String(j.toBytes(), Charsets.UTF_8)

/** Json 값 <-> 규칙 평가용 Kotlin 트리. */
fun toTree(j: Json?): Any? = when (j) {
    null, Json.Null -> null
    is Json.Bool -> j.v
    is Json.Num -> j.text.toDouble()
    is Json.Str -> j.v
    is Json.Obj -> LinkedHashMap<String, Any?>().also { m -> for ((k, v) in j.map) toTree(v)?.let { m[k] = it } }
    is Json.Arr -> j.items.map { toTree(it) }
}

fun fromTree(t: Any?): Json = when (t) {
    null -> Json.Null
    is Boolean -> Json.Bool(t)
    is Double -> if (t == Math.floor(t) && Math.abs(t) < 9e15) Json.num(t.toLong()) else Json.Num(t.toString())
    is Long -> Json.num(t)
    is String -> Json.Str(t)
    is Map<*, *> -> Json.Obj(LinkedHashMap<String, Json>().also { m -> for ((k, v) in t) m[k as String] = fromTree(v) })
    is List<*> -> Json.Arr(t.map { fromTree(it) })
    else -> error("tree")
}

/**
 * Firebase(Identity Toolkit + securetoken + Realtime Database REST/SSE)를 흉내 내는 로컬 서버. 실제 외부 접속은 하지 않는다.
 * DB 쓰기는 **실제 보안 규칙 파일**을 [RulesEvaluator]로 평가해 거부한다(거부된 쓰기는 [rejected]에 남는다).
 * 시각은 [nowMs]를 쓰므로 가짜 시계 시험과 맞출 수 있다.
 */
class MockFirebase(private val rules: RulesEvaluator, val ownerUid: String, private val nowMs: () -> Long) : AutoCloseable, DbPort {
    class Token(val uid: String, val expiresAt: Long)
    class Stream(val path: List<String>, val queue: LinkedBlockingQueue<String>)
    class Rejected(val method: String, val path: String, val reason: String, val body: String)

    var apiKey = "AIzaSyTESTKEY00000000000000000000000000"
    val accounts = HashMap<String, String>() // email -> password
    var uidOf = ownerUid
    var tokenLifetimeSec = 3600L
    val signIns = AtomicInteger()
    val refreshes = AtomicInteger()
    val rejected = java.util.Collections.synchronizedList(ArrayList<Rejected>())
    val requests = java.util.Collections.synchronizedList(ArrayList<String>()) // "METHOD path" (토큰·키 없음)
    @Volatile var failNext = 0 // 앞으로 N개의 DB 요청을 failStatus로 거절
    @Volatile var failStatus = 503
    @Volatile var identityDelayMs = 0L // 로그인·갱신 응답을 이만큼 늦춘다(느린 서버)
    @Volatile var identityError: String? = null // 로그인 요청에 이 메시지로 400을 돌려준다(예: TOO_MANY_ATTEMPTS_TRY_LATER)
    @Volatile var refreshError: String? = null // 갱신 요청에 이 메시지로 400을 돌려준다
    @Volatile var dropConnections = false // DB 요청에 응답 없이 연결을 끊는다(네트워크 단절 흉내)
    @Volatile var closeStreamAfterSnapshot = false // 스트림을 첫 스냅샷만 주고 바로 끊는다
    val signInTimes = java.util.Collections.synchronizedList(ArrayList<Long>())

    private val idTokens = HashMap<String, Token>()
    private val refreshTokens = HashMap<String, String>() // refresh -> email
    private val seq = AtomicInteger()
    private val streams = ArrayList<Stream>()
    @Volatile var db: Any? = null
        private set
    private val lock = Any()

    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).also { s ->
        s.executor = Executors.newCachedThreadPool { r -> Thread(r, "mock-firebase").apply { isDaemon = true } }
        s.createContext("/identity") { ex -> safe(ex) { identity(ex) } }
        s.createContext("/secure") { ex -> safe(ex) { secure(ex) } }
        s.createContext("/db") { ex -> safe(ex) { database(ex) } }
        s.start()
    }
    val port: Int get() = server.address.port
    val endpoints get() = RelayEndpoints("http://127.0.0.1:$port/identity", "http://127.0.0.1:$port/secure", "http://127.0.0.1:$port/db")

    override fun close() { closeStreams(); server.stop(0) }

    private fun safe(ex: HttpExchange, f: () -> Unit) {
        try { f() } catch (e: java.io.IOException) { /* 클라이언트가 끊음 */ } catch (e: Exception) { runCatching { reply(ex, 500, "{\"error\":\"mock ${e.javaClass.simpleName}\"}") } } finally { runCatching { ex.close() } }
    }

    private fun reply(ex: HttpExchange, code: Int, body: String, extra: Map<String, String> = emptyMap()) {
        val b = body.toByteArray()
        ex.responseHeaders.add("Content-Type", "application/json")
        ex.responseHeaders.add("Date", DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs()), ZoneOffset.UTC)))
        for ((k, v) in extra) ex.responseHeaders.add(k, v)
        ex.sendResponseHeaders(code, if (b.isEmpty()) -1 else b.size.toLong())
        if (b.isNotEmpty()) ex.responseBody.write(b)
    }

    private fun query(ex: HttpExchange): Map<String, String> =
        (ex.requestURI.rawQuery ?: "").split('&').filter { it.contains('=') }.associate {
            val (k, v) = it.split('=', limit = 2); k to java.net.URLDecoder.decode(v, "UTF-8")
        }

    // ───── 로그인 ─────
    private fun issue(email: String): String {
        val id = "id-" + seq.incrementAndGet() + "-" + email.length
        synchronized(lock) { idTokens[id] = Token(uidOf, nowMs() + tokenLifetimeSec * 1000) }
        return id
    }

    private fun identity(ex: HttpExchange) {
        val q = query(ex)
        val body = Json.parseObject(ex.requestBody.readBytes())
        if (identityDelayMs > 0) Thread.sleep(identityDelayMs)
        identityError?.let { m -> signIns.incrementAndGet(); return reply(ex, 400, """{"error":{"code":400,"message":"$m"}}""") }
        if (q["key"] != apiKey) return reply(ex, 400, """{"error":{"code":400,"message":"API key not valid. Please pass a valid API key.","status":"INVALID_ARGUMENT","details":[{"reason":"API_KEY_INVALID"}]}}""")
        val email = (body["email"] as Json.Str).v
        val pw = (body["password"] as Json.Str).v
        signIns.incrementAndGet()
        val real = accounts[email] ?: return reply(ex, 400, """{"error":{"code":400,"message":"EMAIL_NOT_FOUND"}}""")
        if (real != pw) return reply(ex, 400, """{"error":{"code":400,"message":"INVALID_PASSWORD"}}""")
        val id = issue(email)
        val ref = "ref-" + seq.incrementAndGet()
        synchronized(lock) { refreshTokens[ref] = email }
        reply(ex, 200, """{"idToken":"$id","refreshToken":"$ref","expiresIn":"$tokenLifetimeSec","localId":"$uidOf","email":"$email"}""")
    }

    private fun secure(ex: HttpExchange) {
        val q = query(ex)
        if (q["key"] != apiKey) return reply(ex, 400, """{"error":{"code":400,"message":"API key not valid. Please pass a valid API key."}}""")
        if (identityDelayMs > 0) Thread.sleep(identityDelayMs)
        refreshError?.let { m -> refreshes.incrementAndGet(); return reply(ex, 400, """{"error":{"code":400,"message":"$m"}}""") }
        val form = String(ex.requestBody.readBytes()).split('&').associate { val (k, v) = it.split('=', limit = 2); k to java.net.URLDecoder.decode(v, "UTF-8") }
        refreshes.incrementAndGet()
        val email = synchronized(lock) { refreshTokens[form["refresh_token"]] } ?: return reply(ex, 400, """{"error":{"code":400,"message":"TOKEN_EXPIRED"}}""")
        val id = issue(email)
        reply(ex, 200, """{"id_token":"$id","refresh_token":"${form["refresh_token"]}","expires_in":"$tokenLifetimeSec","user_id":"$uidOf"}""")
    }

    /** 비밀번호가 바뀌어 기존 토큰이 모두 무효가 됐다. 열려 있는 수신 연결에는 auth_revoked를 보낸다. */
    fun changePassword(email: String, newPw: String) {
        synchronized(lock) { accounts[email] = newPw; refreshTokens.clear(); idTokens.clear() }
        broadcast("event: auth_revoked\ndata: \"credential is no longer valid\"\n\n")
    }

    /** 모든 idToken이 지금 만료된 것으로 한다(갱신 토큰은 유효). */
    fun expireIdTokens() { synchronized(lock) { idTokens.clear() } }

    // ───── 데이터베이스 ─────
    private fun database(ex: HttpExchange) {
        val q = query(ex)
        val raw = ex.requestURI.path.removePrefix("/db").trim('/')
        val pathStr = raw.removeSuffix(".json")
        val path = pathStr.split('/').filter { it.isNotEmpty() }
        requests.add("${ex.requestMethod} /$pathStr")
        if (dropConnections) { ex.close(); return }
        if (failNext > 0) { failNext--; return reply(ex, failStatus, """{"error":"unavailable"}""") }
        val tok = synchronized(lock) { idTokens[q["auth"]] }
        if (q["auth"] == null || tok == null || tok.expiresAt <= nowMs()) {
            return reply(ex, 401, """{"error":"Auth token is expired"}""")
        }
        val now = nowMs()
        when (ex.requestMethod) {
            "GET" -> {
                val cur = synchronized(lock) { rules.get(db, path) }
                if (!rules.canRead(db, path, tok.uid, now)) return reply(ex, 401, """{"error":"Permission denied"}""")
                if ((ex.requestHeaders.getFirst("Accept") ?: "").contains("text/event-stream")) return stream(ex, path, cur)
                if (q["shallow"] == "true") return reply(ex, 200, jtext(fromTree((cur as? Map<*, *>)?.let { m -> LinkedHashMap<String, Any?>().also { o -> m.keys.forEach { k -> o[k as String] = true } } })))
                val extra = if (ex.requestHeaders.getFirst("X-Firebase-ETag") == "true") mapOf("ETag" to etag(cur)) else emptyMap()
                reply(ex, 200, jtext(fromTree(cur)), extra)
            }
            "PUT", "POST", "DELETE" -> write(ex, path, tok, now)
            else -> reply(ex, 405, "{}")
        }
    }

    private fun etag(v: Any?) = if (v == null) "null_etag" else "etag-" + jtext(fromTree(v)).hashCode()

    private fun resolveSv(t: Any?): Any? = when (t) {
        is Map<*, *> -> if (t[".sv"] == "timestamp") nowMs().toDouble() else LinkedHashMap<String, Any?>().also { m -> for ((k, v) in t) m[k as String] = resolveSv(v) }
        else -> t
    }

    private fun write(ex: HttpExchange, path0: List<String>, tok: Token, now: Long) {
        val bodyBytes = ex.requestBody.readBytes()
        var path = path0
        var tree: Any? = null
        if (ex.requestMethod != "DELETE") tree = resolveSv(toTree(Json.parse(bodyBytes)))
        var respBody: String
        synchronized(lock) {
            var pushKey: String? = null
            if (ex.requestMethod == "POST") {
                pushKey = "-" + "MockPush" + "%011d".format(seq.incrementAndGet())
                path = path + pushKey
            }
            ex.requestHeaders.getFirst("if-match")?.let { m ->
                val cur = rules.get(db, path)
                if (m != etag(cur)) { reply(ex, 412, jtext(fromTree(cur))); return }
            }
            val err = rules.checkWrite(db, path, tree, tok.uid, now)
            if (err != null) {
                rejected.add(Rejected(ex.requestMethod, "/" + path.joinToString("/"), err, String(bodyBytes)))
                reply(ex, 401, """{"error":"Permission denied"}""")
                return
            }
            db = rules.set(db, path, tree)
            respBody = when (ex.requestMethod) {
                "POST" -> """{"name":"$pushKey"}"""
                "DELETE" -> "null"
                else -> jtext(fromTree(tree))
            }
            notify(path, tree)
        }
        reply(ex, 200, respBody)
    }

    /** 쓰기 [w] 뒤 구독자에게 변화를 알린다(구독 경로가 쓴 위치의 아래·같은 위치·위쪽인 경우). */
    private fun notify(w: List<String>, newVal: Any?) {
        for (s in streams) {
            val sp = s.path
            if (w.size >= sp.size && w.take(sp.size) == sp) {
                val rel = w.drop(sp.size)
                s.queue.add(event("put", "/" + rel.joinToString("/"), newVal))
            } else if (sp.size > w.size && sp.take(w.size) == w) {
                s.queue.add(event("put", "/", rules.get(db, sp)))
            }
        }
    }

    private fun event(name: String, path: String, data: Any?): String =
        "event: $name\ndata: " + jtext(Json.Obj(linkedMapOf("path" to Json.Str(path), "data" to fromTree(data)))) + "\n\n"

    private fun broadcast(raw: String) { synchronized(lock) { streams.forEach { it.queue.add(raw) } } }

    private fun stream(ex: HttpExchange, path: List<String>, cur: Any?) {
        val s = Stream(path, LinkedBlockingQueue())
        ex.responseHeaders.add("Content-Type", "text/event-stream")
        ex.sendResponseHeaders(200, 0)
        val out = ex.responseBody
        synchronized(lock) { streams.add(s) }
        streamCount.incrementAndGet()
        try {
            out.write(event("put", "/", cur).toByteArray()); out.flush()
            if (closeStreamAfterSnapshot) return
            while (true) {
                val e = s.queue.poll(300, TimeUnit.MILLISECONDS) ?: run { out.write(": \n\n".toByteArray()); out.flush(); null } ?: continue // 주석 줄: 클라이언트가 끊었는지 알아내는 용도
                if (e == POISON) break
                out.write(e.toByteArray()); out.flush()
            }
        } finally {
            synchronized(lock) { streams.remove(s) }
        }
    }

    val streamCount = AtomicInteger()
    fun openStreams(): Int = synchronized(lock) { streams.size }

    /** 열려 있는 수신 연결을 모두 끊는다(서버 쪽 종료). */
    fun closeStreams() { synchronized(lock) { streams.forEach { it.queue.add(POISON) } } }

    /** 규칙 검사를 거쳐 [path]에 쓴다(상대 기기가 같은 계정으로 쓰는 것을 흉내). */
    override fun put(path: String, value: Json?): String? {
        val p = path.split('/').filter { it.isNotEmpty() }
        val tree = resolveSv(toTree(value))
        synchronized(lock) {
            val err = rules.checkWrite(db, p, tree, ownerUid, nowMs())
            if (err != null) { rejected.add(Rejected("PUT", path, err, value?.let { jtext(it) } ?: "null")); return err }
            db = rules.set(db, p, tree)
            notify(p, tree)
        }
        return null
    }

    /** 규칙 검사 없이 쓴다(시험 준비용: 이미 쌓여 있던 값 등). */
    fun seed(path: String, value: Json?) {
        val p = path.split('/').filter { it.isNotEmpty() }
        synchronized(lock) { db = rules.set(db, p, toTree(value)); notify(p, toTree(value)) }
    }

    override fun get(path: String): Json? = synchronized(lock) { rules.get(db, path.split('/').filter { it.isNotEmpty() }) }?.let { fromTree(it) }

    private companion object { const val POISON = "\u0000poison" }
}
