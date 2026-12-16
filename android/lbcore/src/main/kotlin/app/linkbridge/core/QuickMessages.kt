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

    /** 큰 그림·문서 파일 청크 전송([QuickTransfer]). */
    const val FEATURE_IMAGE = "quick_image"

    /** 붙여넣기(Ctrl+V)까지 하기(Windows 노트북, 노트북에서 별도 스위치를 켜야 한다). */
    const val FEATURE_PASTE = "quick_paste"

    /** 노트북이 '놓을 곳 클릭' 십자 커서로 서명 위치를 자동으로 잡는다(Windows만). 규격 2.32. */
    const val FEATURE_PLACE = "quick_place"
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

    /** 서명 PNG를 클립보드에 넣고 노트북에서 3초 카운트다운(취소 가능) 뒤 Ctrl+V. [pos]번째/전체 [of]번. 그림이 한도를 넘으면 null. */
    fun imagePaste(req: String, png: ByteArray, pos: Int, of: Int): ByteArray? {
        if (!validPng(png) || pos !in 1..20 || of !in pos..20) return null
        return obj(
            "req" to Json.Str(req), "kind" to Json.Str("image_paste"), "png" to Json.Str(Base64.getEncoder().encodeToString(png)),
            "pos" to Json.num(pos.toLong()), "of" to Json.num(of.toLong()),
        ).toBytes()
    }

    /** 서명을 [of]곳에 자동 위치로 놓는다: 노트북이 클릭을 기다려(ESC 취소) 3초 카운트다운 뒤 붙이기를 되풀이한다. */
    fun imagePlace(req: String, png: ByteArray, of: Int): ByteArray? {
        if (!validPng(png) || of !in 1..20) return null
        return obj(
            "req" to Json.Str(req), "kind" to Json.Str("image_place"), "png" to Json.Str(Base64.getEncoder().encodeToString(png)),
            "of" to Json.num(of.toLong()),
        ).toBytes()
    }

    fun placeCancel(req: String): ByteArray = obj("req" to Json.Str(req), "kind" to Json.Str("place_cancel")).toBytes()

    /** 끝이 아니라 진행을 알리는 상태. */
    fun isPlaceProgress(status: String) = status == "place_click" || status == "place_count"

    /** 진행 상태를 쉬운 말로(번호는 노트북이 준 `next`, 전체는 우리가 보낸 [of]). */
    fun placeProgressText(r: Result, of: Int): String {
        val pos = (r.next ?: 1).coerceIn(1, of)
        return when (r.status) {
            "place_click" -> "$pos/$of: 노트북 화면에서 서명을 놓을 곳을 클릭하세요(노트북에서 ESC를 누르면 취소)."
            "place_count" -> "$pos/$of: 노트북에서 3초 뒤 붙여넣어요(화면의 [취소]로 멈출 수 있어요)."
            else -> ""
        }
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
    class Result(val req: String, val status: String, val message: String?, val next: Int? = null) {
        val ok get() = status == "ok"
    }

    fun parseResult(body: ByteArray): Result? = runCatching {
        val o = Json.parseObject(body)
        Result((o["req"] as? Json.Str)?.v ?: return null, (o["status"] as? Json.Str)?.v ?: return null, (o["message"] as? Json.Str)?.v, (o["next"] as? Json.Num)?.asU64()?.toLong()?.takeIf { it in 0..1_000_000 }?.toInt())
    }.getOrNull()

    /** 결과를 쉬운 말로. 노트북이 준 글은 길이만 제한해 그대로 쓰지 않고 상태 코드로 정한다. */
    fun easy(status: String): String = when (status) {
        "ok" -> "노트북에 보냈어요."
        "disabled" -> "노트북에서 '폰이 보낸 글·그림 받기'가 꺼져 있어요. 노트북 앱 [도구 허용]에서 켜 주세요."
        "rate" -> "너무 자주 보냈어요. 잠시 뒤에 다시 해 주세요."
        "unsupported" -> "이 노트북은 이 기능을 지원하지 않아요."
        "invalid" -> "보낼 수 없는 내용이에요."
        "failed" -> "노트북이 받지 못했어요."
        "busy" -> "노트북이 지금 다른 일을 하는 중이에요. 잠시 뒤에 다시 해 주세요."
        "cancelled" -> "노트북에서 취소했어요."
        "missing", "unknown", "bad_hash" -> "전송이 중간에 어긋났어요. 다시 보내 주세요."
        "no_link" -> "같은 Wi-Fi로 직접 연결된 노트북이 없어요."
        "send_failed" -> "보내지 못했어요. 연결을 확인해 주세요."
        "no_answer" -> "노트북이 답하지 않아요. 보냈는지 확실하지 않으니 노트북을 확인해 주세요."
        else -> ToolsBMessages.approvalText(status) ?: "알 수 없는 결과예요."
    }
}
