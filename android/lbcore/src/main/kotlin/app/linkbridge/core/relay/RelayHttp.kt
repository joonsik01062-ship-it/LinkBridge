package app.linkbridge.core.relay

import java.io.BufferedReader
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * 중계 서버(Firebase REST) 통신 계층. 외부 라이브러리 없이 [HttpURLConnection]만 쓴다.
 *
 * **비밀 정보 규칙**: URL에는 `?key=<Web API Key>` 또는 `?auth=<idToken>`이 들어 있고, 플랫폼의 예외 메시지(FileNotFoundException 등)는
 * URL을 그대로 담는다. 그래서 이 계층은 어떤 입출력 오류도 [RelayNetException](종류만, 메시지에 URL·본문 없음)으로 바꿔서 던진다.
 */
class HttpResponse(val code: Int, val body: ByteArray, val headers: Map<String, String>) {
    /** 본문을 UTF-8 문자열로(오류 분류용). 화면·로그에 그대로 내보내지 않는다. */
    fun text(): String = String(body, Charsets.UTF_8)
    fun header(name: String): String? = headers[name.lowercase()]
    val ok: Boolean get() = code in 200..299
}

/** 네트워크 계층 오류(연결 실패·시간 초과·EOF). [kind]는 예외 클래스 이름만이고 URL·본문·메시지는 담지 않는다. */
class RelayNetException(val kind: String, val timeout: Boolean = false) : IOException("network error: $kind")

/** 첫 스냅샷이 줄 상한을 넘어 읽기를 포기했다는 뜻의 [RelayNetException.kind]. */
const val LINE_TOO_LONG_KIND = "LineTooLong"

/** SSE 이벤트 하나(`event:`와 `data:`). */
class SseEvent(val name: String, val data: String)

/** 열린 SSE 연결. [readEvent]는 블로킹이고 스트림이 끝나면 null, 읽기 시간 초과·오류는 [RelayNetException]. */
interface SseStream : Closeable {
    fun readEvent(): SseEvent?
}

interface RelayHttp {
    /** 요청 하나. 응답 코드가 4xx/5xx여도 예외가 아니라 [HttpResponse]로 돌려준다. 연결 실패는 [RelayNetException]. */
    fun request(
        method: String, url: String, headers: Map<String, String> = emptyMap(), body: ByteArray? = null, timeoutMs: Int = 15_000,
    ): HttpResponse

    /** `Accept: text/event-stream` GET을 연다. 응답이 2xx가 아니면 [HttpResponse]를 담은 [SseOpenFailure]. */
    fun openStream(url: String, headers: Map<String, String> = emptyMap(), connectTimeoutMs: Int = 15_000, readTimeoutMs: Int = 70_000): SseStream
}

/** SSE를 열었지만 2xx가 아니었다(권한 거부·토큰 만료 등). */
class SseOpenFailure(val response: HttpResponse) : IOException("stream rejected: ${response.code}")

/** 실제 [HttpURLConnection] 구현. 스레드마다 연결을 따로 만들므로 어느 스레드에서나 부를 수 있다(메인 스레드는 금지). */
class UrlConnectionHttp : RelayHttp {
    override fun request(method: String, url: String, headers: Map<String, String>, body: ByteArray?, timeoutMs: Int): HttpResponse {
        var c: HttpURLConnection? = null
        try {
            c = open(url, method, headers, timeoutMs, timeoutMs)
            if (body != null) {
                c.doOutput = true
                // 스트리밍 모드를 쓰지 않는다: 쓰면 401 응답의 본문(권한 거부와 토큰 만료를 가르는 기준)을 읽을 수 없다. 본문은 작다(<=90KB).
                c.outputStream.use { it.write(body) }
            }
            val code = c.responseCode
            val stream = if (code in 200..399) c.inputStream else c.errorStream
            val bytes = stream?.use { readLimited(it, MAX_RESPONSE) } ?: ByteArray(0)
            return HttpResponse(code, bytes, collectHeaders(c))
        } catch (e: RelayNetException) {
            throw e
        } catch (e: java.net.SocketTimeoutException) {
            throw RelayNetException(e.javaClass.simpleName, timeout = true)
        } catch (e: IOException) {
            throw RelayNetException(e.javaClass.simpleName)
        } catch (e: RuntimeException) {
            throw RelayNetException(e.javaClass.simpleName)
        } finally {
            c?.disconnect()
        }
    }

    override fun openStream(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): SseStream {
        var c: HttpURLConnection? = null
        try {
            c = open(url, "GET", headers + ("Accept" to "text/event-stream"), connectTimeoutMs, readTimeoutMs)
            val code = c.responseCode
            if (code !in 200..299) {
                val bytes = c.errorStream?.use { readLimited(it, MAX_RESPONSE) } ?: ByteArray(0)
                val r = HttpResponse(code, bytes, collectHeaders(c))
                c.disconnect()
                throw SseOpenFailure(r)
            }
            val conn = c
            val reader = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8))
            return object : SseStream {
                override fun readEvent(): SseEvent? = try {
                    SseParser.read(reader)
                } catch (e: IOException) {
                    throw RelayNetException(if (e.message == SseParser.LINE_TOO_LONG) LINE_TOO_LONG_KIND else e.javaClass.simpleName, timeout = e is java.net.SocketTimeoutException)
                }

                override fun close() {
                    // disconnect()와 reader.close()는 다른 스레드가 읽기에서 기다리는 동안 그 잠금에 막혀 읽기 시간 초과(70초)까지
                    // 돌아오지 않을 수 있다. 부르는 쪽(정지·네트워크 변경)이 기다리지 않도록 별도 스레드에서 끊는다.
                    Thread({ runCatching { conn.disconnect() }; runCatching { reader.close() } }, "lb-relay-close").also { it.isDaemon = true }.start()
                }
            }
        } catch (e: SseOpenFailure) {
            throw e
        } catch (e: java.net.SocketTimeoutException) {
            c?.disconnect()
            throw RelayNetException(e.javaClass.simpleName, timeout = true)
        } catch (e: IOException) {
            c?.disconnect()
            throw RelayNetException(e.javaClass.simpleName)
        } catch (e: RuntimeException) {
            c?.disconnect()
            throw RelayNetException(e.javaClass.simpleName)
        }
    }

    private fun open(url: String, method: String, headers: Map<String, String>, connectMs: Int, readMs: Int): HttpURLConnection {
        val u = URL(url)
        // 비밀(키·토큰)이 평문으로 나가지 않게: https만. (시험 서버는 127.0.0.1의 http를 쓴다.)
        require(u.protocol == "https" || (u.protocol == "http" && (u.host == "127.0.0.1" || u.host == "localhost"))) { "https only" }
        val c = u.openConnection() as HttpURLConnection
        require(method in setOf("GET", "PUT", "POST", "DELETE")) { "method" } // HttpURLConnection은 PATCH를 모른다. 쓰지 않는다.
        c.requestMethod = method
        c.connectTimeout = connectMs
        c.readTimeout = readMs
        c.useCaches = false
        c.instanceFollowRedirects = true
        for ((k, v) in headers) c.setRequestProperty(k, v)
        return c
    }

    private fun collectHeaders(c: HttpURLConnection): Map<String, String> {
        val m = HashMap<String, String>()
        for ((k, v) in c.headerFields) if (k != null && v.isNotEmpty()) m[k.lowercase()] = v.last()
        return m
    }

    private fun readLimited(s: InputStream, max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = s.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > max) throw RelayNetException("ResponseTooLarge")
        }
        return out.toByteArray()
    }

    private companion object {
        const val MAX_RESPONSE = 4 * 1024 * 1024
    }
}

/** SSE 줄 파서(W3C): 빈 줄이 이벤트 끝, `:`로 시작하는 줄은 주석. keep-alive는 Firebase가 `event: keep-alive`로 보낸다. */
internal object SseParser {
    /** 줄 하나의 상한(비정상 서버가 메모리를 먹지 않게). */
    private const val MAX_LINE = 2 * 1024 * 1024
    const val LINE_TOO_LONG = "line too long"

    fun read(r: BufferedReader): SseEvent? {
        var name = "message"
        val data = StringBuilder()
        var any = false
        while (true) {
            val line = readLine(r) ?: return if (any) SseEvent(name, data.toString()) else null
            if (line.isEmpty()) {
                if (any) return SseEvent(name, data.toString())
                continue
            }
            if (line.startsWith(":")) continue
            val i = line.indexOf(':')
            val field = if (i < 0) line else line.substring(0, i)
            var value = if (i < 0) "" else line.substring(i + 1)
            if (value.startsWith(" ")) value = value.substring(1)
            when (field) {
                "event" -> { name = value; any = true }
                "data" -> { if (data.isNotEmpty()) data.append('\n'); data.append(value); any = true }
            }
        }
    }

    private fun readLine(r: BufferedReader): String? {
        val sb = StringBuilder()
        while (true) {
            val c = r.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().removeSuffix("\r")
            sb.append(c.toChar())
            if (sb.length > MAX_LINE) throw IOException(LINE_TOO_LONG)
        }
    }
}
