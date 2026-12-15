package app.linkbridge.core

import java.util.Base64
import java.util.concurrent.atomic.AtomicLong

/**
 * 빠른 전달(규격 2.11, 0x0901 QUICK_SEND / 0x0902 QUICK_RESULT)의 만들기·읽기. 같은 Wi-Fi 직접 연결만(중계 금지).
 * 글 4000자·PNG 48,000바이트는 노트북과 같은 한도다(노트북이 한 번 더 검사한다).
 */
object QuickMessages {
    /** 파일 저장만 되는 노트북도 광고한다. */
    const val FEATURE_FILE = "quick_file"

    /** 클립보드·커서 입력(Windows 노트북). */
    const val FEATURE_CLIP = "quick_clip"
    const val MAX_TEXT = 4000
    const val MAX_PNG_BYTES = 48_000

    private val counter = AtomicLong(System.currentTimeMillis() % 1_000_000)
    fun newReq(): String = "q${counter.incrementAndGet()}"

    enum class Kind(val wire: String) { CLIP_TEXT("clip_text"), TYPE_TEXT("type_text"), IMAGE_CLIP("image_clip"), IMAGE_FILE("image_file") }

    private fun obj(vararg p: Pair<String, Json>) = Json.Obj(linkedMapOf(*p))

    /** 글 보내기. 비었거나 4000자 초과·줄바꿈 외 제어문자가 있으면 null(보내지 않는다). */
    fun text(req: String, kind: Kind, text: String): ByteArray? {
        if (kind != Kind.CLIP_TEXT && kind != Kind.TYPE_TEXT) return null
        if (!validText(text)) return null
        return obj("req" to Json.Str(req), "kind" to Json.Str(kind.wire), "text" to Json.Str(text)).toBytes()
    }

    /** PNG 보내기. 크기·머리말이 맞지 않으면 null. */
    fun image(req: String, kind: Kind, png: ByteArray): ByteArray? {
        if (kind != Kind.IMAGE_CLIP && kind != Kind.IMAGE_FILE) return null
        if (!validPng(png)) return null
        return obj("req" to Json.Str(req), "kind" to Json.Str(kind.wire), "png" to Json.Str(Base64.getEncoder().encodeToString(png))).toBytes()
    }

    fun validText(t: String): Boolean {
        val n = t.codePointCount(0, t.length)
        if (n == 0 || n > MAX_TEXT) return false
        return t.none { (it.isISOControl() && it != '\n') || it in '‪'..'‮' || it in '⁦'..'⁩' }
    }

    private val PNG_SIG = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A)

    fun validPng(b: ByteArray): Boolean {
        if (b.size < 33 || b.size > MAX_PNG_BYTES) return false
        for (i in 0 until 8) if (b[i] != PNG_SIG[i]) return false
        if (String(b, 12, 4, Charsets.ISO_8859_1) != "IHDR") return false
        fun be(o: Int) = ((b[o].toLong() and 0xFF) shl 24) or ((b[o + 1].toLong() and 0xFF) shl 16) or ((b[o + 2].toLong() and 0xFF) shl 8) or (b[o + 3].toLong() and 0xFF)
        return be(16) in 1..4000 && be(20) in 1..4000
    }

    /** [status]가 `ok`면 성공. 그 밖: disabled·rate·unsupported·invalid·failed(그리고 폰이 만드는 no_link·no_answer·send_failed). */
    class Result(val req: String, val status: String, val message: String?) {
        val ok get() = status == "ok"
    }

    fun parseResult(body: ByteArray): Result? = runCatching {
        val o = Json.parseObject(body)
        Result((o["req"] as? Json.Str)?.v ?: return null, (o["status"] as? Json.Str)?.v ?: return null, (o["message"] as? Json.Str)?.v)
    }.getOrNull()

    /** 결과를 쉬운 말로. 노트북이 준 글은 길이만 제한해 그대로 쓰지 않고 상태 코드로 정한다. */
    fun easy(status: String): String = when (status) {
        "ok" -> "노트북에 보냈어요."
        "disabled" -> "노트북에서 '폰이 보낸 글·그림 받기'가 꺼져 있어요. 노트북 앱 [전송·조작]에서 켜 주세요."
        "rate" -> "너무 자주 보냈어요. 잠시 뒤에 다시 해 주세요."
        "unsupported" -> "이 노트북은 이 기능을 지원하지 않아요."
        "invalid" -> "보낼 수 없는 내용이에요."
        "failed" -> "노트북이 받지 못했어요."
        "no_link" -> "같은 Wi-Fi로 직접 연결된 노트북이 없어요."
        "send_failed" -> "보내지 못했어요. 연결을 확인해 주세요."
        "no_answer" -> "노트북이 답하지 않아요. 보냈는지 확실하지 않으니 노트북을 확인해 주세요."
        else -> ToolsBMessages.approvalText(status) ?: "알 수 없는 결과예요."
    }
}
