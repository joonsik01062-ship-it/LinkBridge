package app.linkbridge.core

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/** 사설 주소 검사(규격 4.3: 10/8, 172.16/12, 192.168/16, 169.254/16, IPv6 ULA·링크로컬). DNS 조회는 하지 않는다. */
object PrivateAddr {
    const val DEFAULT_PORT_HINT = 47810

    /** [host]가 사설 IP 리터럴이면 true. [allowLoopback]은 시험 전용(제품 화면에서는 항상 false). */
    fun isPrivateLiteral(host: String, allowLoopback: Boolean = false): Boolean {
        val a = literal(host) ?: return false
        return when (a) {
            is Inet4Address -> {
                val b = a.address
                val b0 = b[0].toInt() and 0xff
                val b1 = b[1].toInt() and 0xff
                b0 == 10 || (b0 == 172 && b1 in 16..31) || (b0 == 192 && b1 == 168) ||
                    (b0 == 169 && b1 == 254) || (allowLoopback && b0 == 127)
            }
            is Inet6Address -> {
                val b = a.address
                val b0 = b[0].toInt() and 0xff
                val b1 = b[1].toInt() and 0xff
                (b0 and 0xfe) == 0xfc || (b0 == 0xfe && (b1 and 0xc0) == 0x80) || (allowLoopback && a.isLoopbackAddress)
            }
            else -> false
        }
    }

    /** IP 리터럴만 파싱한다(이름 해석 금지). 형식이 아니면 null. */
    private fun literal(host: String): InetAddress? {
        if (host.isEmpty() || host.length > 45) return null
        if (':' in host) {
            // IPv6 리터럴: 16진수·콜론·점만. '%'(zone id)는 받지 않는다.
            if (!host.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) return null
            return try {
                InetAddress.getByName(host)
            } catch (e: Exception) {
                null
            }
        }
        val parts = host.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for ((i, p) in parts.withIndex()) {
            if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' }) return null
            if (p.length > 1 && p[0] == '0') return null // 선행 0(8진수 해석 모호성) 거부
            val v = p.toInt()
            if (v > 255) return null
            bytes[i] = v.toByte()
        }
        return InetAddress.getByAddress(bytes)
    }
}

/** 수동 입력 `IP:포트` 파싱 결과. */
class HostPort(val host: String, val port: Int)

object PairAddress {
    /**
     * `192.168.0.12:47810` 또는 `[fd00::1]:47810`. 포트는 필수(1~65535), 호스트는 사설 IP 리터럴만.
     * 앞뒤 공백은 무시한다. 실패하면 null.
     */
    fun parse(input: String, allowLoopback: Boolean = false): HostPort? {
        val s = input.trim()
        val host: String
        val portText: String
        if (s.startsWith("[")) {
            val end = s.indexOf(']')
            if (end < 0 || end + 1 >= s.length || s[end + 1] != ':') return null
            host = s.substring(1, end)
            portText = s.substring(end + 2)
        } else {
            val i = s.lastIndexOf(':')
            if (i < 0 || s.indexOf(':') != i) return null // IPv6는 대괄호 필수
            host = s.substring(0, i)
            portText = s.substring(i + 1)
        }
        if (portText.isEmpty() || portText.length > 5 || !portText.all { it in '0'..'9' }) return null
        val port = portText.toInt()
        if (port !in 1..65535) return null
        if (!PrivateAddr.isPrivateLiteral(host, allowLoopback)) return null
        return HostPort(host, port)
    }
}

/** QR 읽기 실패 이유(화면 문구는 [message]). */
enum class QrError(val message: String) {
    NOT_LINKBRIDGE("LinkBridge QR이 아니에요. 노트북 앱의 [연결·기기] 탭에서 [폰 등록 시작]을 누르면 나오는 QR을 스캔해 주세요."),
    UNSUPPORTED("이 QR은 이 앱 버전이 모르는 형식이에요. 두 기기의 앱을 모두 최신으로 맞춰 주세요."),
    MALFORMED("QR 내용이 올바르지 않아요. 노트북 앱의 [연결·기기] 탭에서 [폰 등록 시작]을 눌러 새 QR을 스캔해 주세요."),
    EXPIRED("QR이 만료됐어요(코드는 2분 동안만 돼요). 노트북 앱의 [연결·기기] 탭에서 [다시 등록하기]를 눌러 새 QR을 스캔해 주세요."),
    CLOCK_SKEW("두 기기의 시계가 서로 많이 달라요. 날짜·시간을 자동으로 맞추고 다시 시도해 주세요."),
    NOT_PRIVATE_ADDRESS("같은 Wi-Fi가 아닌 주소예요. 폰과 노트북이 같은 Wi-Fi에 연결돼 있는지 확인하고 새 QR을 찍어 주세요."),
    BAD_CODE("QR 안의 코드가 올바르지 않아요. 노트북 앱의 [연결·기기] 탭에서 [폰 등록 시작]을 눌러 새 QR을 스캔해 주세요."),
}

class QrParseException(val reason: QrError) : Exception(reason.name)

/** QR 한 개의 내용(규격 4.3). [code]는 정규화된 16자, [fpHex]는 소문자 64자. */
class PairQrPayload(
    val deviceId: String,
    val fpHex: String,
    val host: String,
    val port: Int,
    val code: String,
    val expSec: Long,
) {
    /** 비밀(코드)을 로그에 남기지 않는다. */
    override fun toString() = "PairQrPayload(host=$host, port=$port, fp=${fpHex.take(8)}...)"
}

object PairQr {
    /** 페어링 모드 코드 사용 시간(4.3). 이보다 훨씬 먼 미래의 exp는 시계 불일치로 본다. */
    const val MODE_SECONDS = 120L
    const val SKEW_SECONDS = 60L
    private const val MAX_TEXT = 2048

    /**
     * QR 문자열(Base64url JSON)을 읽는다. 실패하면 [QrParseException].
     * - exp는 에포크 초. `now > exp + 60`이면 만료, `exp > now + 120 + 60`이면 시계 불일치(QR이 만들어진 시각보다 한참 앞선 시계는 없다).
     * - host는 사설 IP 리터럴만(DNS 조회 없음). fp는 64자 hex 전체.
     */
    fun parse(text: String, nowSec: Long, allowLoopback: Boolean = false): PairQrPayload {
        val t = text.trim()
        if (t.isEmpty() || t.length > MAX_TEXT) throw QrParseException(QrError.NOT_LINKBRIDGE)
        if (!t.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' || it == '=' }) {
            throw QrParseException(QrError.NOT_LINKBRIDGE)
        }
        val raw = try {
            java.util.Base64.getUrlDecoder().decode(t)
        } catch (e: IllegalArgumentException) {
            throw QrParseException(QrError.NOT_LINKBRIDGE)
        }
        val o = try {
            Json.parseObject(raw)
        } catch (e: FrameException) {
            throw QrParseException(QrError.NOT_LINKBRIDGE)
        }
        fun bad(): Nothing = throw QrParseException(QrError.MALFORMED)
        if (o["lb"] == null) throw QrParseException(QrError.NOT_LINKBRIDGE) // lb 필드가 없으면 우리 QR이 아니다
        val lb = (o["lb"] as? Json.Num)?.asU64() ?: bad()
        if (lb != 1uL) throw QrParseException(QrError.UNSUPPORTED)
        val id = (o["id"] as? Json.Str)?.v ?: bad()
        if (uuidOrNull(id) == null) bad()
        val fp = (o["fp"] as? Json.Str)?.v ?: bad()
        if (fp.length != 64 || !fp.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) bad()
        val host = (o["host"] as? Json.Str)?.v ?: bad()
        val port = (o["port"] as? Json.Num)?.asU64() ?: bad()
        if (port !in 1uL..65535uL) bad()
        val codeRaw = (o["code"] as? Json.Str)?.v ?: bad()
        val code = Pairing.normalizeCode(codeRaw) ?: throw QrParseException(QrError.BAD_CODE)
        val exp = (o["exp"] as? Json.Num)?.asU64() ?: bad()
        if (exp > 4_000_000_000uL) bad()
        val expS = exp.toLong()
        if (nowSec > expS + SKEW_SECONDS) throw QrParseException(QrError.EXPIRED)
        if (expS > nowSec + MODE_SECONDS + SKEW_SECONDS) throw QrParseException(QrError.CLOCK_SKEW)
        if (!PrivateAddr.isPrivateLiteral(host, allowLoopback)) throw QrParseException(QrError.NOT_PRIVATE_ADDRESS)
        return PairQrPayload(id.lowercase(), fp.lowercase(), host, port.toInt(), code, expS)
    }

    /** 시험·노트북 쪽 도구용: QR 문자열 만들기(패딩 없는 Base64url). */
    fun encode(p: PairQrPayload): String {
        val m = LinkedHashMap<String, Json>()
        m["lb"] = Json.num(1L)
        m["id"] = Json.Str(p.deviceId)
        m["fp"] = Json.Str(p.fpHex)
        m["host"] = Json.Str(p.host)
        m["port"] = Json.num(p.port.toLong())
        m["code"] = Json.Str(p.code)
        m["exp"] = Json.num(p.expSec)
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(Json.Obj(m).toBytes())
    }
}
