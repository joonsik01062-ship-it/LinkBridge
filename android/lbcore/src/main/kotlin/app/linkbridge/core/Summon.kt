package app.linkbridge.core

import java.security.MessageDigest
import java.util.Base64

/**
 * 잊은 파일 소환(규격 2.35, SUMMON_REQ 0x1431 / SUMMON_RES 0x1432, feature `summon`)의 순수 부분.
 * 서명하는 바이트는 노트북(`lb-net/summon.rs signed_message`)과 한 글자도 다르면 안 된다(같은 시험 값으로 맞춘다).
 * 서명 자체는 안드로이드 Keystore + BiometricPrompt(앱)가 만든다. 여기는 요청·답 모양과 조각 모으기만 한다.
 */
object Summon {
    const val FEATURE = "summon"
    const val MAX_FETCH = 2L * 1024 * 1024

    private fun obj(vararg p: Pair<String, Json>) = Json.Obj(linkedMapOf(*p))
    private fun s(v: String) = Json.Str(v)
    private fun str(o: Json.Obj, k: String) = (o[k] as? Json.Str)?.v
    private fun long(o: Json.Obj, k: String) = (o[k] as? Json.Num)?.asU64()?.toLong()

    fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)
    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    /** `LB-SUMMON-v1\0 req \0 action \0 sha256(target) \0 nonce` */
    fun signedMessage(req: String, action: String, target: String, nonce: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write("LB-SUMMON-v1".toByteArray()); out.write(0)
        out.write(req.toByteArray()); out.write(0)
        out.write(action.toByteArray()); out.write(0)
        out.write(sha256(target.toByteArray())); out.write(0)
        out.write(nonce)
        return out.toByteArray()
    }

    fun newReq(counter: Long): String = "s" + java.lang.Long.toString(counter, 36)

    fun status(req: String) = obj("req" to s(req), "op" to s("status")).toBytes()
    fun enroll(req: String, spki: ByteArray, name: String) = obj("req" to s(req), "op" to s("enroll"), "pub" to s(Base64.getEncoder().encodeToString(spki)), "name" to s(name.take(40))).toBytes()
    fun begin(req: String, action: String, target: String): ByteArray? {
        if (action != "search" && action != "fetch") return null
        if (target.isEmpty() || target.codePointCount(0, target.length) > 300) return null
        return obj("req" to s(req), "op" to s("begin"), "action" to s(action), "target" to s(target)).toBytes()
    }
    fun finish(req: String, sigDer: ByteArray) = obj("req" to s(req), "op" to s("finish"), "sig" to s(Base64.getEncoder().encodeToString(sigDer))).toBytes()
    fun chunk(req: String, xfer: String, i: Int) = obj("req" to s(req), "op" to s("chunk"), "xfer" to s(xfer), "i" to Json.num(i.toLong())).toBytes()

    data class Reply(val status: String, val message: String?, val body: Json.Obj)

    fun parse(b: ByteArray): Reply? = runCatching {
        val o = Json.parseObject(b)
        Reply(str(o, "status") ?: return null, str(o, "message"), o)
    }.getOrNull()

    fun nonceOf(r: Reply): ByteArray? = runCatching { Base64.getDecoder().decode(str(r.body, "nonce")!!).takeIf { it.size == 32 } }.getOrNull()

    data class Item(val id: String, val name: String, val dir: String, val size: Long, val mtimeMs: Long)

    fun items(r: Reply): List<Item> = runCatching {
        (r.body["items"] as Json.Arr).items.map { i ->
            i as Json.Obj
            Item(str(i, "id")!!, str(i, "name")!!, str(i, "dir") ?: "", long(i, "size") ?: 0, long(i, "mtime_ms") ?: 0)
        }
    }.getOrDefault(emptyList())

    data class Fetch(val xfer: String, val name: String, val size: Int, val sha256: String, val chunks: Int)

    fun fetchInfo(r: Reply): Fetch? = runCatching {
        val f = Fetch(str(r.body, "xfer")!!, str(r.body, "name")!!, long(r.body, "size")!!.toInt(), str(r.body, "sha256")!!, long(r.body, "chunks")!!.toInt())
        if (f.size < 0 || f.size > MAX_FETCH || f.chunks !in 1..200) null else f
    }.getOrNull()

    fun chunkData(r: Reply, i: Int): ByteArray? = runCatching {
        if (r.status != "ok" || long(r.body, "i")?.toInt() != i) return null
        Base64.getDecoder().decode(str(r.body, "data")!!)
    }.getOrNull()

    /** 조각을 모아 크기·해시를 확인한다. 어긋나면 null(저장하지 않는다). */
    fun assemble(f: Fetch, parts: List<ByteArray>): ByteArray? {
        val all = java.io.ByteArrayOutputStream().also { o -> parts.forEach { o.write(it) } }.toByteArray()
        if (all.size != f.size || hex(sha256(all)) != f.sha256) return null
        return all
    }

    /** 허용 확장자 안전장치: 폰에 저장할 때 이름을 평탄화한다(경로·제어 문자 제거). */
    fun safeName(n: String): String {
        val t = n.substringAfterLast('/').substringAfterLast('\\').filter { !it.isISOControl() && it != ':' && it != '<' && it != '>' && it != '"' && it != '|' && it != '?' && it != '*' }.trim().trimStart('.')
        return t.take(120).ifEmpty { "summon.bin" }
    }

    fun easy(status: String): String = when (status) {
        "disabled" -> "노트북에서 '잊은 파일 소환'이 꺼져 있어요(기본 꺼짐). 노트북 앱에서 켜 주세요."
        "not_enrolled" -> "이 폰은 아직 노트북에 등록되지 않았어요. 노트북 앱에서 [폰 등록 시작]을 누른 뒤 폰에서 등록해 주세요."
        "enroll_closed" -> "노트북 앱에서 [폰 등록 시작]을 먼저 눌러 주세요(2분 동안만 열려요)."
        "locked" -> "지문 서명 실패가 겹쳐 15분 동안 잠겼어요."
        "rate" -> "너무 자주 요청했어요. 잠시 뒤에 다시 해 주세요."
        "denied" -> "지문 서명이 맞지 않아 거절됐어요."
        "expired" -> "요청이 만료됐어요. 처음부터 다시 해 주세요."
        "too_big" -> "파일이 너무 커요(2 MB 넘음). 같은 Wi-Fi에서 요청해 주세요."
        "blocked" -> "이 종류의 파일은 보내지 않아요."
        "no_roots" -> "노트북에 허용된 폴더가 없어요."
        "missing" -> "파일을 찾지 못했어요."
        "no_answer" -> "노트북이 답하지 않아요. 노트북이 켜져 있고 앱이 실행 중인지 확인해 주세요."
        "cancelled" -> "지문 확인을 취소했어요."
        "no_key" -> "지문 열쇠가 없거나 지문 등록이 바뀌어 쓸 수 없어요. 다시 등록해 주세요."
        else -> "노트북이 받지 못했어요."
    }
}
