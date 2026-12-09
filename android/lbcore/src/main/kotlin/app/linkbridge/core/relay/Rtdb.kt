package app.linkbridge.core.relay

import app.linkbridge.core.Json
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** RTDB REST 응답 분류. 본문·URL은 담지 않는다. */
enum class RtdbError { TOKEN, DENIED, PRECONDITION, SERVER, THROTTLED, NETWORK, OTHER }

class RtdbReply(val code: Int, val body: ByteArray, val etag: String?, val error: RtdbError?, val serverDateMs: Long?) {
    val ok: Boolean get() = error == null

    /** 본문이 JSON이면 파싱(비었거나 null이면 [Json.Null]). 형식이 틀리면 null. */
    fun json(): Json? = if (body.isEmpty()) Json.Null else runCatching { Json.parse(body) }.getOrNull()
}

/** 쓰기 규칙 거부·토큰 만료 등을 구별해 돌려주는 Realtime Database REST 호출기. 토큰은 호출할 때마다 넘긴다. */
class Rtdb(private val http: RelayHttp, private val base: String) {
    fun url(path: String, token: String?, extra: String = ""): String {
        val q = buildList {
            if (token != null) add("auth=" + java.net.URLEncoder.encode(token, "UTF-8"))
            if (extra.isNotEmpty()) add(extra)
        }
        return "$base/${path.trim('/')}.json" + if (q.isEmpty()) "" else "?" + q.joinToString("&")
    }

    fun exec(method: String, path: String, token: String?, body: Json? = null, headers: Map<String, String> = emptyMap(), extraQuery: String = ""): RtdbReply {
        val h = HashMap(headers)
        if (body != null) h["Content-Type"] = "application/json"
        val r = try {
            http.request(method, url(path, token, extraQuery), h, body?.toBytes())
        } catch (e: RelayNetException) {
            return RtdbReply(0, ByteArray(0), null, RtdbError.NETWORK, null)
        }
        return RtdbReply(r.code, r.body, r.header("etag"), classify(r), parseDate(r.header("date")))
    }

    companion object {
        fun classify(r: HttpResponse): RtdbError? {
            if (r.code in 200..299) return null
            val t = r.text()
            return when {
                r.code == 412 -> RtdbError.PRECONDITION
                r.code == 429 -> RtdbError.THROTTLED
                r.code >= 500 -> RtdbError.SERVER
                // 만료·형식 오류 토큰은 갱신해서 다시 해 볼 수 있다. 규칙 거부는 갱신해도 같다.
                // 6.9.4: 본문이 'Permission denied'면 보안 규칙의 거부(갱신해도 같다). 401의 그 밖의 본문은 인증 오류라 갱신해 다시 해 본다.
                r.code == 401 && !t.contains("Permission denied", true) -> RtdbError.TOKEN
                r.code == 401 || r.code == 403 || r.code == 400 -> RtdbError.DENIED
                else -> RtdbError.OTHER
            }
        }

        fun parseDate(s: String?): Long? =
            runCatching { ZonedDateTime.parse(s ?: return null, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
    }
}
