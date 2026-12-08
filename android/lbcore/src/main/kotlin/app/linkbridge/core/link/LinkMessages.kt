package app.linkbridge.core.link

import app.linkbridge.core.ErrorCode
import app.linkbridge.core.Fields
import app.linkbridge.core.FrameException
import app.linkbridge.core.Json
import app.linkbridge.core.arr
import app.linkbridge.core.bool
import app.linkbridge.core.malformed
import app.linkbridge.core.str
import app.linkbridge.core.u32
import app.linkbridge.core.u64
import app.linkbridge.core.u64Str
import app.linkbridge.core.uuidOrNull

/**
 * `lb/1` 연결 관리 메시지(규격 2.2, 4.7). Rust `core/src/message.rs`의 Ping/Pong/Unpair/UnpairAck와 같은 모양.
 * 모르는 필드는 무시하고, 형식 오류(1004)가 필드 없음(1006)보다 우선한다.
 */

/** PING의 `nonce`는 16자 이내. */
const val MAX_NONCE_CHARS = 16

class PingMsg(val nonce: String) {
    fun toBytes(): ByteArray = Json.Obj(linkedMapOf("nonce" to Json.Str(nonce))).toBytes()

    companion object {
        fun parse(payload: ByteArray): PingMsg {
            val f = Fields(Json.parseObject(payload))
            val nonce = f.req("nonce")?.str()
            f.opt("ts")?.u64()
            f.done()
            if (nonce!!.length > MAX_NONCE_CHARS) throw malformed()
            return PingMsg(nonce)
        }
    }
}

class PongMsg(val nonce: String, val inReplyTo: ULong) {
    fun toBytes(): ByteArray = Json.Obj(
        linkedMapOf("nonce" to Json.Str(nonce), "in_reply_to" to Json.Str(inReplyTo.toString())),
    ).toBytes()

    companion object {
        fun parse(payload: ByteArray): PongMsg {
            val f = Fields(Json.parseObject(payload))
            // 사전순: in_reply_to, nonce
            val irt = f.req("in_reply_to")?.u64Str()
            val nonce = f.req("nonce")?.str()
            f.opt("ts")?.u64()
            f.done()
            if (nonce!!.length > MAX_NONCE_CHARS) throw malformed()
            return PongMsg(nonce, irt!!)
        }
    }
}

/** UNPAIR(4.7). [keyEpoch]는 JSON 정수(u32), [reason]은 선택. */
class UnpairMsg(val unpairId: String, val keyEpoch: Long, val reason: String? = null) {
    fun toBytes(): ByteArray {
        val m = LinkedHashMap<String, Json>()
        reason?.let { m["reason"] = Json.Str(it) }
        m["unpair_id"] = Json.Str(unpairId)
        m["key_epoch"] = Json.num(keyEpoch)
        return Json.Obj(m).toBytes()
    }

    companion object {
        fun parse(payload: ByteArray): UnpairMsg {
            val f = Fields(Json.parseObject(payload))
            // 사전순: key_epoch, reason, unpair_id
            val epoch = f.req("key_epoch")?.u32()
            val reason = f.opt("reason")?.str()
            val id = f.req("unpair_id")?.str()
            f.opt("ts")?.u64()
            f.done()
            if (uuidOrNull(id!!) == null) throw malformed() // unpair_id는 UUID
            return UnpairMsg(id.lowercase(), epoch!!, reason)
        }
    }
}

/** UNPAIR 응답(ACK): 응답 비트가 켜진 UNPAIR 프레임의 본문. */
class UnpairAckMsg(val unpairId: String, val ok: Boolean, val inReplyTo: ULong) {
    fun toBytes(): ByteArray = Json.Obj(
        linkedMapOf(
            "unpair_id" to Json.Str(unpairId), "ok" to Json.Bool(ok), "in_reply_to" to Json.Str(inReplyTo.toString()),
        ),
    ).toBytes()

    companion object {
        fun parse(payload: ByteArray): UnpairAckMsg {
            val f = Fields(Json.parseObject(payload))
            // 사전순: in_reply_to, ok, unpair_id
            val irt = f.req("in_reply_to")?.u64Str()
            val ok = f.req("ok")?.bool()
            val id = f.req("unpair_id")?.str()
            f.opt("ts")?.u64()
            f.done()
            if (uuidOrNull(id!!) == null) throw malformed()
            return UnpairAckMsg(id.lowercase(), ok!!, irt!!)
        }
    }
}

/** ERROR 본문의 `fatal`(상대가 보낸 것). 못 읽으면 코드의 기본값. */
internal fun peerErrorIsFatal(payload: ByteArray): Boolean {
    val o = runCatching { Json.parseObject(payload) }.getOrNull() ?: return true
    val flag = (o["fatal"] as? Json.Bool)?.v
    if (flag != null) return flag
    val n = (o["code"] as? Json.Num)?.asU64() ?: return true
    return ErrorCode.fromCode(n.toInt().takeIf { n <= 0xFFFFuL } ?: return true)?.fatal ?: true
}

/** BYE 본문의 `reason`(없거나 형식이 틀리면 null). 길이는 64자로 자른다(화면·로그에 길게 남기지 않는다). */
internal fun byeReason(payload: ByteArray): String? {
    val o = runCatching { Json.parseObject(payload) }.getOrNull() ?: return null
    return (o["reason"] as? Json.Str)?.v?.take(64)
}

internal fun frameError(code: ErrorCode) = FrameException(code)
