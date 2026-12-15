package app.linkbridge.core

import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong

/**
 * 빠른 전달(규격 2.11)의 청크 전송: 큰 그림(8 MiB까지)·문서 파일(20 MiB까지)을 노트북에 보낸다. 직접 연결만.
 * 흐름: `image_begin`/`file_begin`(크기·청크 수·전체 해시) → `image_chunk` n번(청크마다 해시, 순서대로 하나씩 확인 응답을 받고 다음 것) → `image_end`.
 * 청크는 제어 프레임 64 KiB 안에 base64로 들어가도록 [CHUNK] 바이트다. 노트북이 청크 순서·중복·해시를 검사하고 어긋나면 `missing`+`next`로 알려 준다.
 * 이어받기는 없다: 전체 해시가 어긋나면 처음부터 한 번 더 시도한다. 네트워크·화면 없이 시험하도록 보내는 일은 [run]의 `send`로 받는다.
 */
object QuickTransfer {
    const val CHUNK = 32 * 1024
    const val CHUNK_MIN = 8 * 1024
    const val CHUNK_MAX = 40 * 1024
    const val MAX_IMAGE = 8 * 1024 * 1024
    const val MAX_FILE = 20 * 1024 * 1024
    private const val CHUNK_TRIES = 3
    private const val ATTEMPTS = 2

    /** 노트북이 받는 문서·그림 파일 확장자(노트북도 같은 목록으로 한 번 더 거른다). */
    val FILE_EXTS = setOf("txt", "md", "csv", "rtf", "doc", "docx", "hwp", "hwpx", "pdf", "ppt", "pptx", "xls", "xlsx", "odt", "png", "jpg", "jpeg")

    private val counter = AtomicLong(System.currentTimeMillis() % 1_000_000)
    fun newXfer(): String = "x${counter.incrementAndGet()}"
    private fun req() = QuickMessages.newReq()

    private fun obj(vararg p: Pair<String, Json>) = Json.Obj(linkedMapOf(*p))
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    fun sha256(b: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(b))
    fun chunkCount(size: Int): Int = (size + CHUNK - 1) / CHUNK

    /** 보낼 수 없는 파일이면 이유(쉬운 말), 보낼 수 있으면 null. */
    fun fileProblem(name: String, size: Long): String? {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when {
            size <= 0 -> "빈 파일은 보낼 수 없어요."
            size > MAX_FILE -> "파일이 너무 커요(${MAX_FILE / 1024 / 1024} MB까지)."
            ext !in FILE_EXTS -> "이 종류의 파일은 노트북으로 보내지 않아요(문서·그림 파일만)."
            else -> null
        }
    }

    /** 이미지 바이트가 PNG/JPEG 머리말이고 크기가 한도 안인가(노트북이 한 번 더 본다). */
    fun imageProblem(b: ByteArray): String? = when {
        b.isEmpty() -> "빈 그림이에요."
        b.size > MAX_IMAGE -> "그림이 너무 커요(${MAX_IMAGE / 1024 / 1024} MB까지)."
        !(isPng(b) || isJpeg(b)) -> "PNG나 JPEG 그림만 보낼 수 있어요."
        else -> null
    }

    fun isPng(b: ByteArray) = b.size >= 33 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte()
    fun isJpeg(b: ByteArray) = b.size >= 4 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()

    fun begin(req: String, xfer: String, data: ByteArray, dest: String?, name: String?): ByteArray {
        val o = linkedMapOf<String, Json>(
            "req" to Json.Str(req), "kind" to Json.Str(if (name != null) "file_begin" else "image_begin"), "xfer" to Json.Str(xfer),
            "size" to Json.num(data.size.toLong()), "count" to Json.num(chunkCount(data.size).toLong()), "chunk" to Json.num(CHUNK.toLong()),
            "sha" to Json.Str(sha256(data)),
        )
        if (dest != null) o["dest"] = Json.Str(dest)
        if (name != null) o["name"] = Json.Str(name.take(200))
        return Json.Obj(o).toBytes()
    }

    fun chunk(req: String, xfer: String, idx: Int, data: ByteArray): ByteArray {
        val from = idx * CHUNK
        val part = data.copyOfRange(from, minOf(data.size, from + CHUNK))
        return obj(
            "req" to Json.Str(req), "kind" to Json.Str("image_chunk"), "xfer" to Json.Str(xfer), "idx" to Json.num(idx.toLong()),
            "csha" to Json.Str(sha256(part)), "data" to Json.Str(Base64.getEncoder().encodeToString(part)),
        ).toBytes()
    }

    fun end(req: String, xfer: String, isFile: Boolean): ByteArray =
        obj("req" to Json.Str(req), "kind" to Json.Str(if (isFile) "file_end" else "image_end"), "xfer" to Json.Str(xfer)).toBytes()

    /**
     * 전송 전체를 돌린다. [send]는 본문을 보내고 노트북의 답을 기다려 돌려준다(시간 초과·보내기 실패면 null). **[send]는 블로킹**이므로 메인 스레드에서 부르지 않는다.
     * [dest]는 그림의 목적지(`clip`·`file`), [name]을 주면 문서 파일 전송이다. 결과는 마지막 단계의 응답이거나 폰이 만든 `no_answer`/`cancelled`.
     */
    fun run(
        data: ByteArray, dest: String?, name: String?, send: (ByteArray, String) -> QuickMessages.Result?,
        progress: (done: Int, total: Int) -> Unit = { _, _ -> }, cancelled: () -> Boolean = { false },
    ): QuickMessages.Result {
        val isFile = name != null
        val problem = if (isFile) fileProblem(name!!, data.size.toLong()) else imageProblem(data)
        if (problem != null) return QuickMessages.Result("", "invalid", problem)
        val total = chunkCount(data.size)
        var last = QuickMessages.Result("", "no_answer", null)
        for (attempt in 1..ATTEMPTS) {
            val xfer = newXfer()
            val br = req()
            val b = send(begin(br, xfer, data, dest, name), br) ?: return last
            if (!b.ok) return b
            var idx = 0
            var tries = 0
            progress(0, total)
            while (idx < total) {
                if (cancelled()) return QuickMessages.Result("", "cancelled", "취소했어요.")
                val cr = req()
                val r = send(chunk(cr, xfer, idx, data), cr)
                when {
                    r != null && r.ok -> { idx = (r.next ?: (idx + 1)).coerceIn(idx + 1, total); tries = 0; progress(idx, total) }
                    r != null && r.status == "missing" && r.next != null && r.next in 0 until total && tries < CHUNK_TRIES -> { idx = r.next; tries++ }
                    (r == null || r.status == "bad_hash") && tries < CHUNK_TRIES - 1 -> tries++
                    else -> return r ?: QuickMessages.Result(cr, "no_answer", null)
                }
            }
            // 끝내기 요청은 같은 req로 다시 보내도 노트북이 한 번만 처리한다(응답이 사라졌을 때 대비).
            val er = req()
            var res: QuickMessages.Result? = null
            for (t in 1..CHUNK_TRIES) { res = send(end(er, xfer, isFile), er); if (res != null) break }
            last = res ?: QuickMessages.Result(er, "no_answer", null)
            if (last.status != "bad_hash" && last.status != "missing") return last // 해시가 어긋난 때만 처음부터 한 번 더
        }
        return last
    }
}
