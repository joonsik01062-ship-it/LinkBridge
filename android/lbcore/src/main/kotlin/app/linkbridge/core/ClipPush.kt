package app.linkbridge.core

/** 노트북에서 복사한 글(`CLIP_PUSH`, 직접 연결 전용, features [FEATURE]). 본문은 `{"text": "..."}` 하나. 내용은 기록하지 않는다. */
object ClipPush {
    const val FEATURE = "clip_push"
    /** 노트북(clip_push.rs)과 같은 한도(UTF-8 바이트). */
    const val MAX_BYTES = 32 * 1024

    /** 클립보드에 넣을 글. 꼴이 다르거나 비었거나 너무 길면 null. */
    fun parse(body: ByteArray): String? {
        val o = runCatching { Json.parse(body) }.getOrNull() as? Json.Obj ?: return null
        val text = (o.map["text"] as? Json.Str)?.v ?: return null
        return text.takeIf { o.map.size == 1 && it.isNotEmpty() && it.toByteArray().size <= MAX_BYTES }
    }
}
