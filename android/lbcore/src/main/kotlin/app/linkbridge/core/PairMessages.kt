package app.linkbridge.core

import java.util.Base64

/**
 * 페어링 제어 메시지(규격 2.3) 중 새 기기(Kotlin) 쪽이 만들거나 읽는 것.
 * Rust `core/src/message.rs`와 같은 규칙: 모르는 필드는 무시하고(`relay_uid` 포함), 형식 오류(1004)가 필드 없음(1006)보다 우선한다.
 * 공개키·nonce·증거·서명·릴레이 키 값은 `toString`에 넣지 않는다(10.2).
 */

private fun b64e(b: ByteArray): String = Base64.getEncoder().encodeToString(b)

/** 길이 제한 없는 표준 Base64(패딩 있음, 정규형). 아니면 1004. */
internal fun b64DecodeAny(s: String): ByteArray {
    val v = try {
        Base64.getDecoder().decode(s)
    } catch (e: IllegalArgumentException) {
        throw malformed()
    }
    if (Base64.getEncoder().encodeToString(v) != s) throw malformed()
    return v
}

/** SPKI를 Base64에서 디코드하고 P-256 모양(91바이트)인지 본다. 빈 값·다른 모양은 1004. */
private fun decodeSpki(s: String): ByteArray {
    val v = b64DecodeAny(s)
    if (!Pairing.isP256Spki(v)) throw malformed()
    return v
}

/** PAIR_REQUEST(새 기기 -> 기존 기기). `relay_uid`는 보내지 않는다. */
class PairRequestMsg(
    val deviceId: String,
    val name: String,
    val platform: Platform,
    val spki: ByteArray,
    val ts: Long? = null,
) {
    fun toBytes(): ByteArray {
        val m = LinkedHashMap<String, Json>()
        m["device_id"] = Json.Str(deviceId)
        m["name"] = Json.Str(name)
        m["platform"] = Json.Str(platform.wire)
        m["public_key"] = Json.Str(b64e(spki))
        m["key_alg"] = Json.Str("p256")
        ts?.let { m["ts"] = Json.num(it) }
        return Json.Obj(m).toBytes()
    }
}

/** PAIR_ACCEPT(기존 기기 -> 새 기기). 공개키가 TLS 인증서 키와 같은지는 호출 측이 [PairBind]로 확인한다. */
class PairAcceptMsg(
    val deviceId: String,
    val name: String,
    val platform: Platform,
    val spki: ByteArray,
    val commitB: ByteArray,
) {
    val deviceIdBytes: ByteArray get() = uuidOrNull(deviceId)!!

    companion object {
        fun parse(payload: ByteArray): PairAcceptMsg {
            val f = Fields(Json.parseObject(payload))
            // 사전순: commit_b, device_id, key_alg, name, platform, public_key (relay_uid, ts는 무시)
            val commit = f.req("commit_b")?.str()?.let { b64DecodeExact(it, 32) }
            val id = f.req("device_id")?.str()
            val alg = f.req("key_alg")?.str()
            val name = f.req("name")?.str()
            val platform = f.req("platform")?.let { Platform.parse(it) }
            val pk = f.req("public_key")?.str()?.let { decodeSpki(it) }
            f.opt("ts")?.u64()
            f.done()
            if (alg != "p256") throw malformed()
            if (uuidOrNull(id!!) == null) throw malformed()
            return PairAcceptMsg(id, PeerName.display(name!!), platform!!, pk!!, commit!!)
        }
    }
}

/** 새 기기 -> 기존 기기 PAIR_REVEAL: `nonce_a`와 `pair_code_proof`. */
fun pairRevealFromNew(nonceA: ByteArray, proof: ByteArray): ByteArray {
    require(nonceA.size == 16 && proof.size == 32)
    return Json.Obj(linkedMapOf("nonce_a" to Json.Str(b64e(nonceA)), "pair_code_proof" to Json.Str(b64e(proof)))).toBytes()
}

/** 기존 기기 -> 새 기기 PAIR_REVEAL을 읽어 nonce_b를 돌려준다. 반대 방향 필드가 있으면 1004, 없으면 1006. */
fun parseRevealFromExisting(payload: ByteArray): ByteArray {
    val o = Json.parseObject(payload)
    if (o["nonce_a"] != null || o["pair_code_proof"] != null) throw malformed()
    val f = Fields(o)
    val b = f.req("nonce_b")?.str()?.let { b64DecodeExact(it, 16) }
    f.opt("ts")?.u64()
    f.done()
    return b!!
}

/** PAIR_CONFIRM: `sas_ok`와 서명(64바이트 r||s). `sas_ok:false`이면 서명은 비워도 된다. */
class PairConfirmMsg(val sasOk: Boolean, val signature: String) {
    fun toBytes(): ByteArray =
        Json.Obj(linkedMapOf("sas_ok" to Json.Bool(sasOk), "signature" to Json.Str(signature))).toBytes()

    companion object {
        fun accepted(sigRs: ByteArray): PairConfirmMsg {
            require(sigRs.size == 64)
            return PairConfirmMsg(true, b64e(sigRs))
        }

        fun rejected() = PairConfirmMsg(false, "")

        fun parse(payload: ByteArray): PairConfirmMsg {
            val f = Fields(Json.parseObject(payload))
            // 사전순: sas_ok, signature (signature는 기본값 "")
            val ok = f.req("sas_ok")?.bool()
            val sig = f.opt("signature")?.str() ?: ""
            f.opt("ts")?.u64()
            f.done()
            return PairConfirmMsg(ok!!, sig)
        }
    }
}

/** RELAY_KEY(기존 기기 -> 새 기기). 값은 로그에 남기지 않는다. */
class RelayKeyMsg(val keyEpoch: Long, val relayKey: ByteArray) {
    override fun toString() = "RelayKeyMsg(key_epoch=$keyEpoch)"

    companion object {
        fun parse(payload: ByteArray): RelayKeyMsg {
            val f = Fields(Json.parseObject(payload))
            // 사전순: key_epoch, relay_key
            val epoch = f.req("key_epoch")?.u32()
            val key = f.req("relay_key")?.str()?.let { b64DecodeExact(it, 32) }
            f.opt("ts")?.u64()
            f.done()
            return RelayKeyMsg(epoch!!, key!!)
        }
    }
}

/** RELAY_KEY 응답: `ok`와 `in_reply_to`(uint64 문자열). */
fun relayKeyAckBody(ok: Boolean, inReplyTo: Long): ByteArray =
    Json.Obj(
        linkedMapOf("ok" to Json.Bool(ok), "in_reply_to" to Json.Str(java.lang.Long.toUnsignedString(inReplyTo))),
    ).toBytes()

/** PAIR_REJECT / BYE 의 `reason`. */
fun reasonBody(reason: String): ByteArray = Json.Obj(linkedMapOf("reason" to Json.Str(reason))).toBytes()

/** ERROR 본문 읽기(상대가 보낸 것). 코드를 모르면 null. 나머지 필드는 보지 않는다. */
fun parseErrorCode(payload: ByteArray): ErrorCode? {
    val o = runCatching { Json.parseObject(payload) }.getOrNull() ?: return null
    val n = (o["code"] as? Json.Num)?.asU64() ?: return null
    return ErrorCode.fromCode(n.toInt().takeIf { n <= 0xFFFFuL } ?: return null)
}

/** 보낼 ERROR 본문(7장 표준 형태). `message`에는 민감정보를 넣지 않는다. */
fun errorBody(code: ErrorCode, inReplyTo: Long, message: String): ByteArray =
    Json.Obj(
        linkedMapOf(
            "code" to Json.num(code.code.toLong()),
            "name" to Json.Str(code.name),
            "message" to Json.Str(message),
            "in_reply_to" to Json.Str(java.lang.Long.toUnsignedString(inReplyTo)),
            "fatal" to Json.Bool(code.fatal),
        ),
    ).toBytes()
