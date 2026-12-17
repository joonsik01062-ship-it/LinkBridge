package app.linkbridge.core

import java.security.MessageDigest
import java.util.Base64

/**
 * 큰 파일 전송(규격 2.30, features `quick_big`): 빠른 전달·보내기 전 검사·금고의 20 MiB 한도를 없앤 이어받기 청크 전송(2 GiB까지).
 * 폰 -> 노트북: `big_begin`(이름·크기·전송 번호) -> `big_chunk`(32 KiB, 위치 `off`, 노트북이 `next`로 확인) -> `big_end`(전체 SHA-256) 또는 `big_cancel`.
 * 같은 전송 번호로 다시 `big_begin`하면 노트북이 받은 만큼(`next`)부터 이어 받는다. 노트북 -> 폰("폰으로 보내기"): BIG_PUSH 제안을 폰이 수락하면 `pull`로 조각을 당겨 간다.
 * 네트워크 없이 시험하도록 보내는 일은 `send`(본문, req -> 답)로, 파일 읽기·쓰기는 [Source]·[Sink]로 받는다.
 */
object BigTransfer {
    const val FEATURE = "quick_big"
    const val CHUNK = 32 * 1024
    const val MAX = 2L * 1024 * 1024 * 1024
    private const val TRIES = 3
    private const val ATTEMPTS = 2
    private val BAD_EXT = setOf("exe", "dll", "bat", "cmd", "com", "msi", "scr", "ps1", "vbs", "js", "jar", "sh", "apk", "lnk", "reg", "hta", "iso", "py")

    private fun obj(vararg p: Pair<String, Json>) = Json.Obj(linkedMapOf(*p))
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    fun sha256(b: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(b))

    /** 같은 파일이면 같은 번호(이어받기를 위해). 이름·크기·수정 시각으로 만든다. */
    fun xferId(name: String, size: Long, stamp: Long, sourceKey: String = ""): String =
        // 수정 시각을 모르면(0 이하) 같은 이름·크기의 서로 다른 파일이 번호가 겹치지 않게 파일 위치(URI)를 섞는다. 같은 파일을 다시 고르면 위치도 같아 이어 보내진다.
        "b" + sha256((if (stamp > 0) "$name|$size|$stamp" else "$name|$size|0|$sourceKey").toByteArray()).take(24)

    /** 보낼 수 없는 파일이면 이유(쉬운 말). */
    fun problem(name: String, size: Long): String? {
        val parts = name.lowercase().split('.').drop(1)
        return when {
            size <= 0 -> "빈 파일은 보낼 수 없어요."
            size > MAX -> "파일이 너무 커요(2 GB까지)."
            parts.any { it in BAD_EXT } -> "'.${parts.first { it in BAD_EXT }}' 파일은 실행되거나 위험할 수 있어 보내지 않아요. 꼭 필요하면 zip으로 압축해서 보내 주세요."
            else -> null
        }
    }

    /** 노트북이 `quick_big`을 광고하면 큰 경로, 아니면 예전 한도(20 MiB)를 쓴다. */
    fun limitFor(peerFeatures: Collection<String>?): Long = if (peerFeatures?.contains(FEATURE) == true) MAX else QuickTransfer.MAX_FILE.toLong()

    private fun base(req: String, kind: String, vararg p: Pair<String, Json>): ByteArray =
        Json.Obj(linkedMapOf<String, Json>("req" to Json.Str(req), "kind" to Json.Str(kind)).also { m -> p.forEach { m[it.first] = it.second } }).toBytes()

    fun begin(req: String, xfer: String, name: String, size: Long) =
        base(req, "big_begin", "xfer" to Json.Str(xfer), "name" to Json.Str(name.take(200)), "size" to Json.num(size))
    fun chunk(req: String, xfer: String, off: Long, data: ByteArray) =
        base(req, "big_chunk", "xfer" to Json.Str(xfer), "off" to Json.num(off), "csha" to Json.Str(sha256(data)), "data" to Json.Str(Base64.getEncoder().encodeToString(data)))
    fun end(req: String, xfer: String, sha: String) = base(req, "big_end", "xfer" to Json.Str(xfer), "sha" to Json.Str(sha))
    fun cancel(req: String, xfer: String) = base(req, "big_cancel", "xfer" to Json.Str(xfer))
    fun pull(req: String, push: String, off: Long) = base(req, "pull", "push" to Json.Str(push), "off" to Json.num(off))
    fun pushReply(req: String, push: String, accept: Boolean) = base(req, "push_reply", "push" to Json.Str(push), "accept" to Json.Bool(accept))

    class Res(
        val req: String, val status: String, val next: Long? = null, val message: String? = null, val savedAs: String? = null,
        val data: ByteArray? = null, val done: Boolean = false, val size: Long? = null, val sha256: String? = null,
    ) { val ok get() = status == "ok" }

    fun parseRes(body: ByteArray): Res? = runCatching {
        val o = Json.parseObject(body)
        val req = (o["req"] as? Json.Str)?.v ?: return null
        val st = (o["status"] as? Json.Str)?.v ?: return null
        Res(
            req, st, (o["next"] as? Json.Num)?.asU64()?.toLong(), (o["message"] as? Json.Str)?.v, (o["saved_as"] as? Json.Str)?.v,
            (o["data"] as? Json.Str)?.v?.let { Base64.getDecoder().decode(it) }, (o["done"] as? Json.Bool)?.v ?: false,
            (o["size"] as? Json.Num)?.asU64()?.toLong(), (o["sha256"] as? Json.Str)?.v,
        )
    }.getOrNull()

    class Offer(val id: String, val name: String, val size: Long, val sha256: String)

    fun parseOffer(body: ByteArray): Offer? = runCatching {
        val o = Json.parseObject(body)
        val id = (o["push"] as? Json.Str)?.v ?: return null
        val size = (o["size"] as? Json.Num)?.asU64()?.toLong() ?: return null
        val sha = (o["sha256"] as? Json.Str)?.v ?: return null
        if (id.length !in 1..64 || size !in 1..MAX || sha.length != 64) return null
        Offer(id, FindMessages.safeFileName((o["name"] as? Json.Str)?.v ?: "file"), size, sha.lowercase())
    }.getOrNull()

    /** 무작위 접근 읽기(폰의 파일). 끝을 넘으면 짧게 돌려준다. */
    fun interface Source { fun read(off: Long, len: Int): ByteArray }

    private class RunningHash(val src: Source) {
        var md: MessageDigest = MessageDigest.getInstance("SHA-256")
        var at = 0L
        fun upTo(target: Long) {
            if (target < at) { md = MessageDigest.getInstance("SHA-256"); at = 0 }
            while (at < target) {
                val b = src.read(at, minOf(256 * 1024L, target - at).toInt())
                if (b.isEmpty()) error("읽기 실패")
                md.update(b); at += b.size
            }
        }
        fun digest(): String = hex((md.clone() as MessageDigest).digest())
    }

    /**
     * 전송 전체. [send]는 본문을 보내고 노트북의 답을 기다려 돌려준다(시간 초과·보내기 실패는 null). **블로킹**이므로 메인 스레드에서 부르지 않는다.
     * 같은 [xfer]로 다시 부르면 노트북이 알려 주는 `next`부터 이어 보낸다. 결과는 마지막 단계의 응답(성공이면 `saved_as`)이거나 폰이 만든 `no_answer`/`cancelled`.
     */
    fun upload(
        name: String, size: Long, xfer: String, source: Source, send: (ByteArray, String) -> Res?,
        progress: (done: Long, total: Long) -> Unit = { _, _ -> }, cancelled: () -> Boolean = { false }, newReq: () -> String = QuickMessages::newReq,
    ): Res {
        problem(name, size)?.let { return Res("", "invalid", message = it) }
        var id = xfer
        var last = Res("", "no_answer")
        for (attempt in 1..ATTEMPTS) {
            val br = newReq()
            val b = send(begin(br, id, name, size), br) ?: return last
            if (!b.ok) return b
            val hash = RunningHash(source)
            var next = (b.next ?: 0L).coerceIn(0, size)
            progress(next, size)
            var tries = 0
            var stuck = 0
            while (next < size) {
                if (cancelled()) {
                    val cr = newReq()
                    send(cancel(cr, id), cr)
                    return Res("", "cancelled", message = "취소했어요.")
                }
                val data = source.read(next, minOf(CHUNK.toLong(), size - next).toInt())
                if (data.isEmpty()) return Res("", "failed", message = "파일을 읽지 못했어요.")
                val r = newReq().let { rq -> send(chunk(rq, id, next, data), rq) }
                when {
                    r != null && r.ok -> { val n = r.next ?: (next + data.size); if (n <= next) return Res("", "failed", message = "노트북 응답이 이상해요."); next = n.coerceAtMost(size); tries = 0; stuck = 0; progress(next, size) }
                    r != null && r.status == "offset" && r.next != null && r.next in 0..size && stuck < 5 -> { next = r.next; stuck++ }
                    (r == null || r.status == "bad_hash") && tries < TRIES - 1 -> tries++
                    else -> return r ?: Res("", "no_answer")
                }
            }
            hash.upTo(size)
            val er = newReq()
            var res: Res? = null
            for (t in 1..TRIES) { res = send(end(er, id, hash.digest()), er); if (res != null) break }
            last = res ?: Res(er, "no_answer")
            if (last.status == "missing" && last.next != null) continue // 노트북이 덜 받았다고 하면 같은 번호로 이어서
            if (last.status != "bad_hash") return last
            id = xfer + "r$attempt" // 해시가 어긋나면 새 번호로 처음부터 한 번 더
        }
        return last
    }

    /** 폰 쪽 저장 위치(임시 파일). 순서대로 쓰고, 이어받기를 위해 앞부분을 다시 읽을 수 있다. */
    interface Sink {
        val written: Long
        fun write(data: ByteArray)
        fun readBack(upTo: Long, into: MessageDigest)
    }

    /**
     * 노트북이 제안한 파일을 당겨 받는다. [sink]에 이미 받은 만큼(`written`, 32 KiB 배수)이 있으면 거기서부터 이어 받고, 끝에서 전체 SHA-256을 확인한다.
     * 성공이면 `ok`, 아니면 `bad_hash`·`gone`·`no_answer`·`cancelled` 등. 해시 불일치면 호출한 쪽이 임시 파일을 지운다.
     */
    fun download(
        offer: Offer, sink: Sink, send: (ByteArray, String) -> Res?, progress: (Long, Long) -> Unit = { _, _ -> },
        cancelled: () -> Boolean = { false }, newReq: () -> String = QuickMessages::newReq,
    ): Res {
        val md = MessageDigest.getInstance("SHA-256")
        val start = (sink.written / CHUNK) * CHUNK
        if (sink.written != start || start > offer.size) return Res("", "failed", message = "받던 파일이 맞지 않아요. 처음부터 다시 받아 주세요.")
        sink.readBack(start, md)
        var off = start
        var tries = 0
        while (off < offer.size) {
            if (cancelled()) { val cr = newReq(); send(pushReply(cr, offer.id, false), cr); return Res("", "cancelled", message = "취소했어요.") }
            val rq = newReq()
            val r = send(pull(rq, offer.id, off), rq)
            if (r == null || (r.ok && r.data == null)) { if (++tries >= TRIES) return Res(rq, "no_answer"); continue }
            if (!r.ok) return r
            val data = r.data!!
            val expect = minOf(CHUNK.toLong(), offer.size - off).toInt()
            if (data.size != expect || r.size != offer.size) return Res(rq, "failed", message = "조각이 맞지 않아요.")
            md.update(data); sink.write(data); off += data.size; tries = 0
            progress(off, offer.size)
        }
        return if (hex(md.digest()) == offer.sha256) Res("", "ok") else Res("", "bad_hash", message = "받은 파일이 깨졌어요.")
    }
}
